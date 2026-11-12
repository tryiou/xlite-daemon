package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import io.xlite.daemon.app.net.xcloud.XCloudClient.Call;
import io.xlite.daemon.app.net.xcloud.XCloudClient.Reply;
import io.xlite.daemon.app.util.AddressBalance;
import io.xlite.daemon.app.util.history.Transaction;

import org.bitcoinj.core.NetworkParameters;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * The wallet's history, kept in memory and refreshed from the coin's index.
 *
 * <p>The index is the source of chain truth: which scripts changed and at which height. Only the
 * wallet knows which scripts it owns and what an input or output means, so classification lives
 * here, in {@link HistoryMaterialiser}.
 *
 * <p>The index answers with script hashes, never with transactions: {@code get_history} names the
 * transactions that touched a script and {@code listunspent} names the unspent outputs. The bodies
 * are the chain's, fetched from the coin daemon through {@code /xr}, cached for the life of the
 * engine and deduplicated across every address and every pass. A parent transaction is fetched the
 * same way, because an input carries no value or address of its own.
 *
 * <p>One pass per tick: read the tip, ask the index about every address in one batch, fetch only
 * the bodies that are new, classify, publish. A refused address is the index's answer, recorded and
 * reported; a transport failure leaves the last snapshot in place and is retried.
 */
public final class HistoryEngine implements AutoCloseable, ProviderPool.Listener {

    /** Everything the engine needs from the coin, and everything it gives back. */
    public interface Sink {
        List<AddressBalance> addresses();

        /** Tracked addresses that are not derived from the HD account. */
        default Set<String> importedAddresses() {
            return Set.of();
        }

        void publish(List<Transaction> rows);

        void onTip(int height);

        /**
         * Replaces one address's unspent set with the index's answer.
         *
         * @param address the wallet address the rows belong to
         * @param rows {@code blockchain.scripthash.listunspent} entries, possibly empty
         */
        void applyUnspents(String address, JsonArray rows);

        /**
         * The chain is reachable and the first pass completed.
         *
         * <p>Provider-dependent startup work that must not run before the chain is reachable (a
         * wallet's address-count discovery) hangs off this callback.
         */
        default void onReady() {}
    }

    /**
     * Readiness, size and completeness, for the daemon's history status endpoint.
     *
     * <p>{@code ready} means the first pass finished; {@code complete} means every address's
     * history was read. They differ when the index refuses an address — a permanent condition for
     * that address, not a slow sync — and {@code failed} names each one.
     */
    public record Status(
            boolean ready,
            boolean complete,
            int addresses,
            int rows,
            int tip,
            int indexHeight,
            boolean inSync,
            boolean refreshing,
            List<Failure> failed,
            String lastFailure) {
        public Status {
            failed = List.copyOf(failed);
        }
    }

    /** One address whose history the index refused, and what it said. */
    public record Failure(String address, String reason) {}

    /** One request carries every address: the proxy accepts a multi-hundred-KB batch. */
    private static final int BATCH_SIZE = 5000;

    private static final int FETCH_BATCH = 64;
    private static final long RETRY_BASE_SECONDS = 1;
    private static final long RETRY_MAX_SECONDS = 60;

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private final String name;
    private final NetworkParameters parameters;
    private final ProviderPool pool;
    private final Sink sink;
    private final HistoryMaterialiser materialiser;
    private final ExecutorService worker;
    private final ScheduledExecutorService retry;
    private final Object passLock = new Object();
    private final AtomicBoolean passQueued = new AtomicBoolean();

    private final Map<String, AddressState> states = new LinkedHashMap<>();
    private final Map<String, JsonObject> transactions = new HashMap<>();

    private volatile boolean running;
    private volatile boolean ready;
    private volatile int tip = -1;
    private volatile int indexHeight = -1;
    private volatile boolean inSync;
    private volatile int publishedRows;
    private volatile String lastFailure;

    /** The tip the last completed pass read; a pass that finds it unchanged reads nothing. */
    private volatile int classifiedTip = -1;

    /** Consecutive failures, for the backoff ceiling; only touched while the pass lock is held. */
    private int retryAttempt;

    public HistoryEngine(
            String name,
            NetworkParameters parameters,
            ProviderPool pool,
            Sink sink,
            Function<String, String> displayAddress) {
        this.name = name;
        this.parameters = parameters;
        this.pool = pool;
        this.sink = sink;
        this.materialiser = new HistoryMaterialiser(parameters, transactions::get, displayAddress);
        this.worker =
                Executors.newSingleThreadExecutor(
                        runnable -> daemonThread(runnable, "history-" + name));
        this.retry =
                Executors.newSingleThreadScheduledExecutor(
                        runnable -> daemonThread(runnable, "history-retry-" + name));
    }

    /**
     * Starts polling.
     *
     * <p>The first pass runs on the engine's own thread, never on the caller's: the caller is the
     * coin's initialization path, and a pass reaches the network. A coin whose provider is slow to
     * answer must not hold up the wallet, the RPC listener or another coin.
     */
    public void start() {
        running = true;
        pool.setListener(this);
        worker.execute(this::pollNow);
    }

    public boolean isReady() {
        return ready;
    }

    /** Pick up addresses generated, imported or reloaded by the coin. */
    public void syncAddresses() {
        requestRefresh();
    }

    /**
     * Asks for one revalidation without blocking the caller.
     *
     * <p>A read serves the current snapshot and calls this; the pass itself runs on the engine's
     * own thread. At most one pass is queued at a time, so every reader in a poll collapses into a
     * single pass. The pass reads the tip first and stops when it has not moved, so a read on a
     * quiet chain costs one tip read and nothing else.
     */
    public void requestRefresh() {
        if (!running || !passQueued.compareAndSet(false, true)) {
            return;
        }
        worker.execute(() -> {
            try {
                pollNow();
            } finally {
                passQueued.set(false);
            }
        });
    }

    public Status status() {
        List<AddressState> snapshot = snapshotStates();
        List<Failure> failed = new ArrayList<>();
        for (AddressState state : snapshot) {
            if (state.failure != null) {
                failed.add(new Failure(state.address, state.failure));
            }
        }
        return new Status(
                ready,
                failed.isEmpty() && initialized(snapshot),
                snapshot.size(),
                publishedRows,
                tip,
                indexHeight,
                inSync,
                passQueued.get(),
                failed,
                lastFailure);
    }

    @Override
    public void close() {
        running = false;
        pool.setListener(null);
        worker.shutdownNow();
        retry.shutdownNow();
    }

    // --- listener callbacks ------------------------------------------------

    @Override
    public void onReady() {
        pollNow();
    }

    @Override
    public void onLost() {
        LOGGER.info("[history-" + name + "] provider primary lost; keeping the last snapshot");
    }

    // --- pass --------------------------------------------------------------

    /**
     * Runs one pass, serialized against every other pass for this coin.
     *
     * <p>A pass mutates the shared address and transaction state, so two of them must never
     * interleave: a retry firing while the first pass is still fetching would classify against a
     * half-updated cache. The lock is held only for this coin's own passes, so coins never block
     * one another.
     */
    void pollNow() {
        synchronized (passLock) {
            if (!running) {
                return;
            }
            XCloudClient client = pool.client();
            if (client == null) {
                // No provider is ready. Probe, and keep a retry pending: a probe
                // that fails elects nothing, so without this the engine would
                // wait for a reader that is itself gated on the provider.
                LOGGER.fine("[history-" + name + "] no provider ready; probing");
                pool.probeIfNeeded();
                scheduleRetry(0);
                return;
            }
            long startedAt = System.currentTimeMillis();
            try {
                reconcile(client);
                retryAttempt = 0;
            } catch (TransientFailure failure) {
                lastFailure = failure.getMessage();
                LOGGER.warning(
                        "[history-"
                                + name
                                + "] pass deferred after "
                                + (System.currentTimeMillis() - startedAt)
                                + "ms: "
                                + failure.getMessage());
                scheduleRetry(failure.retryAfterSeconds());
            } catch (RuntimeException failure) {
                lastFailure = failure.getMessage();
                LOGGER.log(Level.WARNING, "[history-" + name + "] pass failed", failure);
                scheduleRetry(0);
            }
        }
    }

    private void reconcile(XCloudClient client) {
        syncAddressesOnWorker();
        readTip(client);
        List<AddressState> snapshot = snapshotStates();
        if (snapshot.isEmpty()) {
            markReady();
            return;
        }
        // The tip is the freshness signal: a pass that finds it unchanged has nothing new to read,
        // so it costs one tip read and stops. The first pass always runs.
        if (ready && tip == classifiedTip) {
            LOGGER.fine("[history-" + name + "] tip unchanged at " + tip + "; nothing to read");
            return;
        }

        Pass pass = collectHistory(client, snapshot);
        // The bodies, and their parents, before anything is classified: an input carries no value
        // or address, so a transaction cannot be read without the output it spends.
        warm(pass.changed());
        boolean deferred = pass.deferred();
        deferred |= !applyUnspents(client, pass.changed());
        classify(pass.changed());
        publish();
        if (deferred) {
            LOGGER.warning(
                    "[history-" + name + "] pass at tip " + tip + " only partly served; retrying");
            scheduleRetry(0);
            return;
        }
        classifiedTip = tip;
        lastFailure = null;
        markReady();
        LOGGER.fine(
                "[history-" + name + "] refreshed at tip " + tip + ": " + publishedRows + " rows");
    }

    /** One pass's changed addresses, and whether any answer was a transport failure. */
    private record Pass(List<AddressState> changed, boolean deferred) {}

    /**
     * Reads every address's history in one batch.
     *
     * <p>A refusal is the index's own verdict about one script: it is recorded on that address and
     * the rest of the wallet still loads. A transport failure defers the pass instead.
     */
    private Pass collectHistory(XCloudClient client, List<AddressState> snapshot) {
        List<Reply> histories = ask(client, snapshot, "blockchain.scripthash.get_history");
        List<AddressState> changed = new ArrayList<>();
        boolean deferred = false;
        for (int index = 0; index < snapshot.size(); index++) {
            AddressState state = snapshot.get(index);
            Reply reply = histories.get(index);
            if (reply.ok()) {
                state.history = parseHistory(reply.value(), state.scripthash);
                changed.add(state);
            } else if (isRefusal(reply.error())) {
                markRefused(state, reply.error().getMessage());
            } else {
                deferred = true;
            }
        }
        return new Pass(changed, deferred);
    }

    /** Applies each address's unspent set; false when a transport failure deferred the pass. */
    private boolean applyUnspents(XCloudClient client, List<AddressState> changed) {
        List<Reply> unspents = ask(client, changed, "blockchain.scripthash.listunspent");
        boolean answered = true;
        for (int index = 0; index < changed.size(); index++) {
            Reply reply = unspents.get(index);
            if (reply.ok() && reply.value() != null && reply.value().isJsonArray()) {
                sink.applyUnspents(changed.get(index).address, reply.value().getAsJsonArray());
            } else if (!reply.ok() && !isRefusal(reply.error())) {
                answered = false;
            }
        }
        return answered;
    }

    private void classify(List<AddressState> changed) {
        Set<String> wallet = walletHashX();
        for (AddressState state : changed) {
            state.rows =
                    materialiser.rows(state.address, state.addressHashX, wallet, state.history);
            state.failure = null;
            // The index answered for this address, so its history is now read. Completeness is
            // "every address read", not "every address non-empty": an empty wallet is complete.
            state.initialized = true;
        }
    }

    /** One batched index call per address, or null when the transport itself failed. */
    private List<Reply> ask(XCloudClient client, List<AddressState> states, String method) {
        List<Call> calls = new ArrayList<>(states.size());
        for (AddressState state : states) {
            JsonArray params = new JsonArray();
            params.add(state.scripthash);
            calls.add(new Call(method, params));
        }
        List<Reply> replies = new ArrayList<>(calls.size());
        try {
            for (int start = 0; start < calls.size(); start += BATCH_SIZE) {
                List<Call> chunk = calls.subList(start, Math.min(start + BATCH_SIZE, calls.size()));
                replies.addAll(client.electrumBatch(chunk));
            }
        } catch (XCloudException error) {
            LOGGER.fine("[history-" + name + "] " + method + " failed: " + error.getMessage());
            throw retriable(error);
        }
        return replies;
    }

    /**
     * Turns a transport failure into a retriable one and tells the pool what happened.
     *
     * <p>A refused call means the endpoint is alive but must not be sent to until its window
     * resets; any other failure means it cannot serve and the next standby should take over. Both
     * are the pool's decision, not this engine's.
     */
    private TransientFailure retriable(XCloudException error) {
        if (error.isThrottled()) {
            pool.markPrimaryThrottled(error.getMessage());
            return new TransientFailure(error.getMessage(), error.retryAfterSeconds());
        }
        pool.markPrimaryFailed(error.getMessage());
        return new TransientFailure(error.getMessage());
    }

    private void readTip(XCloudClient client) {
        try {
            JsonElement header = client.electrum("blockchain.headers.subscribe", new JsonArray());
            if (header != null && header.isJsonObject() && header.getAsJsonObject().has("height")) {
                tip = header.getAsJsonObject().get("height").getAsInt();
                sink.onTip(tip);
            }
            indexHeight = tip;
            int chainTip = client.blockCount();
            inSync = tip > 0 && chainTip > 0 && tip >= chainTip - XCloudClient.SYNC_LAG_BLOCKS;
        } catch (XCloudException error) {
            throw retriable(error);
        }
    }

    // --- transaction bodies ------------------------------------------------

    /**
     * Fetches the bodies of the given history's transactions and of every output they spend.
     *
     * <p>Two passes, because a parent is only known once its child's body is in hand. Both are
     * deduplicated against the cache, so a steady-state tick fetches nothing.
     */
    private void warm(List<AddressState> states) {
        Set<String> missing = new HashSet<>();
        for (AddressState state : states) {
            for (TxRef reference : state.history) {
                if (!transactions.containsKey(reference.txid())) {
                    missing.add(reference.txid());
                }
            }
        }
        fetch(missing);

        Set<String> parents = new HashSet<>();
        for (AddressState state : states) {
            for (TxRef reference : state.history) {
                JsonObject tx = transactions.get(reference.txid());
                if (tx == null) {
                    continue;
                }
                for (JsonElement element : array(tx, "vin")) {
                    JsonObject input = element.getAsJsonObject();
                    String parent = string(input, "txid");
                    if (parent != null && !transactions.containsKey(parent)) {
                        parents.add(parent);
                    }
                }
            }
        }
        fetch(parents);
    }

    private void fetch(Set<String> txids) {
        if (txids.isEmpty()) {
            return;
        }
        XCloudClient client = pool.client();
        if (client == null) {
            throw new TransientFailure("no provider to fetch transactions from");
        }
        List<String> ordered = new ArrayList<>(txids);
        for (int start = 0; start < ordered.size(); start += FETCH_BATCH) {
            List<String> chunk =
                    ordered.subList(start, Math.min(start + FETCH_BATCH, ordered.size()));
            try {
                for (JsonObject tx : client.transactions(chunk)) {
                    String txid = string(tx, "txid");
                    if (txid != null) {
                        transactions.put(txid, tx);
                    }
                }
            } catch (XCloudException error) {
                throw retriable(error);
            }
        }
    }

    // --- state -------------------------------------------------------------

    private void syncAddressesOnWorker() {
        synchronized (states) {
            for (AddressBalance balance : sink.addresses()) {
                String text = balance.getAddress().toBase58();
                if (states.containsKey(text)) {
                    continue;
                }
                states.put(
                        text,
                        new AddressState(
                                text,
                                ScriptHashes.scripthash(balance.getAddress()),
                                ScriptHashes.hashX(balance.getAddress())));
            }
        }
    }

    private void publish() {
        Map<String, Transaction> merged = new LinkedHashMap<>();
        synchronized (states) {
            for (AddressState state : states.values()) {
                for (Transaction row : state.rows) {
                    merged.put(row.uid(), row);
                }
            }
        }
        publishedRows = merged.size();
        sink.publish(new ArrayList<>(merged.values()));
    }

    private void markRefused(AddressState state, String reason) {
        String detail = reason == null ? "refused" : reason;
        if (!detail.equals(state.failure)) {
            LOGGER.warning(
                    "[history-" + name + "] " + state.address + " cannot be read: " + detail);
        }
        state.failure = detail;
        state.rows = List.of();
        state.history = List.of();
        lastFailure = state.address + ": " + detail;
    }

    private void markReady() {
        if (ready) {
            return;
        }
        Status snapshot = status();
        LOGGER.info(
                "[history-"
                        + name
                        + "] initial sync complete: "
                        + snapshot.addresses()
                        + " addresses, "
                        + snapshot.rows()
                        + " rows, tip "
                        + snapshot.tip()
                        + (snapshot.inSync() ? "" : " (index behind the chain)"));
        sink.onReady();
        ready = true;
    }

    /**
     * Schedules the next pass after a failure.
     *
     * <p>Exponential backoff with full jitter, never shorter than the server's own {@code
     * Retry-After}. A flat retry would walk straight back into the refusal that caused it.
     */
    private void scheduleRetry(long retryAfterSeconds) {
        if (!running) {
            return;
        }
        retryAttempt++;
        long ceiling = Math.min(RETRY_MAX_SECONDS, RETRY_BASE_SECONDS << Math.min(retryAttempt, 6));
        long jittered = 1 + ThreadLocalRandom.current().nextLong(Math.max(1, ceiling));
        long delay = Math.max(retryAfterSeconds, jittered);
        LOGGER.fine(
                "[history-"
                        + name
                        + "] retry "
                        + retryAttempt
                        + " in "
                        + delay
                        + "s"
                        + (retryAfterSeconds > 0
                                ? " (server asked " + retryAfterSeconds + "s)"
                                : ""));
        retry.schedule(this::pollNow, delay, TimeUnit.SECONDS);
    }

    private List<AddressState> snapshotStates() {
        synchronized (states) {
            return new ArrayList<>(states.values());
        }
    }

    private Set<String> walletHashX() {
        Set<String> owned = new HashSet<>();
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (state.addressHashX != null) {
                    owned.add(state.addressHashX);
                }
            }
        }
        return owned;
    }

    private static boolean initialized(List<AddressState> snapshot) {
        for (AddressState state : snapshot) {
            if (!state.initialized) {
                return false;
            }
        }
        return true;
    }

    /** A refusal is the indexer's own verdict about one script, not a lost connection. */
    private static boolean isRefusal(XCloudException error) {
        return error != null && error.httpStatus() == 200 && error.code() != 0;
    }

    private static List<TxRef> parseHistory(JsonElement result, String scripthash) {
        if (result == null || !result.isJsonArray()) {
            throw new TransientFailure("malformed history for " + scripthash);
        }
        List<TxRef> history = new ArrayList<>();
        for (JsonElement element : result.getAsJsonArray()) {
            JsonObject entry = element.getAsJsonObject();
            history.add(
                    new TxRef(
                            entry.get("tx_hash").getAsString(),
                            entry.has("height") ? entry.get("height").getAsInt() : 0));
        }
        history.sort(
                java.util.Comparator.comparingInt(HistoryEngine::sortHeight)
                        .thenComparing(TxRef::txid));
        return history;
    }

    private static int sortHeight(TxRef reference) {
        return reference.height() == 0 ? Integer.MAX_VALUE : reference.height();
    }

    private static JsonArray array(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (element == null || !element.isJsonArray()) {
            return new JsonArray();
        }
        return element.getAsJsonArray();
    }

    private static String string(JsonObject object, String name) {
        JsonElement element = object.get(name);
        return element == null || element.isJsonNull() ? null : element.getAsString();
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private static final class AddressState {
        private final String address;
        private final String scripthash;
        private final String addressHashX;
        private List<TxRef> history = new ArrayList<>();
        private List<Transaction> rows = List.of();
        private boolean initialized;

        /** Why the indexer would not answer for this address, or null when it did. */
        private volatile String failure;

        private AddressState(String address, String scripthash, String addressHashX) {
            this.address = address;
            this.scripthash = scripthash;
            this.addressHashX = addressHashX;
        }
    }

    /** A failure that leaves the snapshot usable and is worth retrying. */
    private static final class TransientFailure extends RuntimeException {
        private final long retryAfterSeconds;

        private TransientFailure(String message) {
            this(message, 0);
        }

        private TransientFailure(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = retryAfterSeconds;
        }

        long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
