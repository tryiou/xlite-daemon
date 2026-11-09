package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import io.xlite.daemon.app.util.AddressBalance;
import io.xlite.daemon.app.util.history.Transaction;

import org.bitcoinj.core.NetworkParameters;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * The wallet's history, kept in memory and refreshed by polling the xCloud index.
 *
 * <p>The index is the source of chain truth: which transactions touched an address and at which
 * height. This engine owns everything that is a wallet question: the address set, script ownership,
 * row classification, fees, confirmations, the immutable transaction cache and the snapshot served
 * to {@code listtransactions}.
 *
 * <p>Work runs on one worker thread per coin. A scheduled poll asks the primary provider for the
 * chain tip and for each address's history since the height already materialised. There are no
 * subscriptions: a mempool-only change is noticed because the history call always includes mempool
 * rows, and a reorg is noticed from the tip hash and answered with a full refetch.
 */
public final class HistoryEngine implements AutoCloseable, ProviderPool.Listener {

    /** Everything the engine needs from the coin, and everything it gives back. */
    public interface Sink {
        List<AddressBalance> addresses();

        /**
         * Tracked addresses that are not derived from the HD account, so their history has to be
         * read as its own account.
         */
        default Set<String> importedAddresses() {
            return Set.of();
        }

        /** The derivation window to ask the index for, covering every issued address. */
        default int xpubGap() {
            return 1;
        }

        void publish(List<Transaction> rows);

        void onTip(int height);

        /**
         * Replaces one address's unspent set with the provider's answer.
         *
         * @param address the wallet address the rows belong to
         * @param rows ElectrumX-shaped entries: {@code tx_hash}, {@code tx_pos}, {@code height} and
         *     integer-satoshi {@code value}
         */
        void applyUnspents(String address, JsonArray rows);

        /**
         * The session is up and the first reconcile completed.
         *
         * <p>Provider-dependent startup work that must not run before the chain is reachable (a
         * wallet's address-count discovery) hangs off this callback, so it happens exactly when a
         * coin becomes usable.
         */
        default void onReady() {}
    }

    /**
     * Readiness, size and completeness, for the daemon's history status endpoint.
     *
     * <p>{@code ready} means the first reconcile finished; {@code complete} means every address's
     * history was read. They differ when a provider refuses an address — a permanent condition for
     * that address, not a slow sync — and {@code failed} names each one.
     */
    public record Status(
            boolean ready,
            boolean complete,
            int addresses,
            int rows,
            int tip,
            List<Failure> failed) {
        public Status {
            failed = List.copyOf(failed);
        }
    }

    /** One address whose history the provider could not read, and what it said. */
    public record Failure(String address, String reason) {}

    private static final int FETCH_BATCH = 64;
    private static final long POLL_SECONDS = 5;
    private static final long MEMPOOL_POLL_MS = 30_000;

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private final String name;
    private final ProviderPool pool;
    private final Sink sink;
    private final String xpub;
    private final HistoryMaterialiser materialiser;
    private final ExecutorService worker;
    private final ScheduledExecutorService poller;
    private final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private final Map<String, AddressState> states = new LinkedHashMap<>();
    private final Map<String, JsonObject> transactions = new HashMap<>();
    private final Map<String, Integer> accountHistory = new LinkedHashMap<>();

    private volatile boolean running;
    private volatile boolean ready;
    private volatile boolean everPublished;
    private volatile int tip = -1;
    private volatile int publishedRows;
    private volatile int lastTip = -1;
    private volatile String lastTipHash;
    private volatile long lastMempoolPoll;
    private volatile boolean forced;
    private int accountCoveredHeight;
    private boolean accountInitialized;
    private String accountFailure;

    public HistoryEngine(
            String name,
            NetworkParameters parameters,
            ProviderPool pool,
            Sink sink,
            String xpub,
            Function<String, String> displayAddress) {
        this.name = name;
        this.pool = pool;
        this.sink = sink;
        this.xpub = xpub;
        this.materialiser = new HistoryMaterialiser(parameters, transactions::get, displayAddress);
        this.worker =
                Executors.newSingleThreadExecutor(
                        runnable -> daemonThread(runnable, "history-" + name));
        this.poller =
                Executors.newSingleThreadScheduledExecutor(
                        runnable -> daemonThread(runnable, "history-poll-" + name));
    }

    public void start() {
        running = true;
        pool.setListener(this);
        worker.execute(this::loop);
        submit(this::poll);
        poller.scheduleWithFixedDelay(this::pollNow, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
    }

    public boolean isReady() {
        return ready;
    }

    /** Pick up addresses generated, imported or reloaded by the coin. */
    public void syncAddresses() {
        forced = true;
        submit(this::poll);
    }

    public Status status() {
        List<AddressState> snapshot = snapshotStates();
        List<Failure> failed = new ArrayList<>();
        for (AddressState state : snapshot) {
            if (state.failure != null) {
                failed.add(new Failure(state.address, state.failure));
            }
        }
        if (accountFailure != null) {
            failed.add(new Failure("xpub", accountFailure));
        }
        return new Status(ready, failed.isEmpty(), snapshot.size(), publishedRows, tip, failed);
    }

    @Override
    public void close() {
        running = false;
        pool.setListener(null);
        worker.shutdownNow();
        poller.shutdownNow();
        pool.close();
    }

    // --- listener callbacks ------------------------------------------------

    @Override
    public void onReady() {
        submit(this::poll);
    }

    @Override
    public void onLost() {
        LOGGER.info("[history-" + name + "] provider primary lost; keeping the last snapshot");
    }

    // --- worker ------------------------------------------------------------

    private void loop() {
        while (running) {
            try {
                tasks.take().run();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException error) {
                LOGGER.log(Level.WARNING, "[history-" + name + "] task failed", error);
            }
        }
    }

    private void submit(Runnable task) {
        if (running) {
            tasks.add(task);
        }
    }

    /** Test seam: run one forced polling pass on the worker without waiting for the timer. */
    void pollNow() {
        forced = true;
        submit(this::poll);
    }

    private void poll() {
        if (!running) {
            return;
        }
        XCloudClient client = pool.client();
        if (client == null) {
            LOGGER.fine("[history-" + name + "] waiting for a ready provider");
            return;
        }
        try {
            reconcile(client);
        } catch (XCloudException error) {
            // A failed pass leaves the last snapshot and the last readiness in place. The next
            // poll asks again; nothing is thrown out of the worker.
            LOGGER.fine("[history-" + name + "] poll failed: " + error.getMessage());
        }
    }

    private void reconcile(XCloudClient client) throws XCloudException {
        int chainTip = client.blockCount();
        String tipHash = client.blockHash(chainTip);
        boolean reorg = reorgDetected(client, chainTip, tipHash);
        boolean tipChanged = reorg || !Objects.equals(tipHash, lastTipHash);
        if (!shouldPoll(tipChanged)) {
            return;
        }
        rememberTip(chainTip, tipHash);
        if (reorg) {
            resetAll();
        }
        syncAddressesOnWorker();
        List<AddressState> snapshot = snapshotStates();
        Pass pass = reconcileAll(client, snapshot, tipChanged);
        tip = chainTip;
        sink.onTip(chainTip);
        if (pass.dirty() || !everPublished) {
            publish();
            everPublished = true;
        }
        if (!pass.failed() && allInitialized(snapshot)) {
            markReady();
        }
    }

    private boolean reorgDetected(XCloudClient client, int chainTip, String tipHash)
            throws XCloudException {
        if (lastTip < 0) {
            return false;
        }
        if (chainTip < lastTip) {
            return true;
        }
        if (lastTipHash == null) {
            return false;
        }
        if (chainTip == lastTip) {
            return !lastTipHash.equals(tipHash);
        }
        // The tip advanced: yesterday's tip is only canonical if it is still the block at that
        // height. A replacement at the same height means the history we materialised is orphaned.
        return !lastTipHash.equals(client.blockHash(lastTip));
    }

    private void rememberTip(int chainTip, String tipHash) {
        lastTip = chainTip;
        lastTipHash = tipHash;
    }

    /**
     * Whether this poll needs per-address work.
     *
     * <p>Tip checks are two cheap calls; per-address history is not. Work happens on a tip change,
     * when the mempool window elapses, or when the wallet asked for a resync; otherwise the poll
     * stops after the tip check.
     */
    private boolean shouldPoll(boolean tipChanged) {
        long now = System.currentTimeMillis();
        boolean mempoolDue = now - lastMempoolPoll >= MEMPOOL_POLL_MS;
        boolean force = forced;
        if (everPublished && !tipChanged && !mempoolDue && !force) {
            return false;
        }
        forced = false;
        lastMempoolPoll = now;
        return true;
    }

    private void resetAll() {
        LOGGER.info("[history-" + name + "] chain reorg; refetching every address from 0");
        accountHistory.clear();
        accountCoveredHeight = 0;
        accountInitialized = false;
        accountFailure = null;
        for (AddressState state : snapshotStates()) {
            state.history = new ArrayList<>();
            state.rows = List.of();
            state.coveredHeight = 0;
            state.initialized = false;
            state.unspentsLoaded = false;
            state.failure = null;
        }
        transactions.clear();
    }

    /** One polling pass over every known address. */
    private record Pass(boolean dirty, boolean failed) {}

    private Pass reconcileAll(
            XCloudClient client, List<AddressState> snapshot, boolean tipChanged) {
        boolean dirty = false;
        boolean failed = false;
        if (xpub != null) {
            try {
                dirty |= reconcileAccount(client, tipChanged);
                accountFailure = null;
            } catch (XCloudException error) {
                failed = true;
                accountFailure = reasonOf(error);
                LOGGER.fine("[history-" + name + "] account cannot be read: " + accountFailure);
            }
        }
        for (AddressState state : snapshot) {
            if (state.hd) {
                continue;
            }
            try {
                state.failure = null;
                dirty |= reconcileAddress(client, state, tipChanged);
            } catch (XCloudException error) {
                failed = true;
                recordFailure(state, error);
            }
        }
        return new Pass(dirty, failed);
    }

    /**
     * One pass over the HD account: history since the account's covered height, then the unspent
     * set, both keyed by the watching key instead of by address.
     */
    private boolean reconcileAccount(XCloudClient client, boolean tipChanged)
            throws XCloudException {
        int since = accountInitialized ? accountCoveredHeight + 1 : 0;
        XCloudClient.History history = client.history(Account.xpub(xpub, sink.xpubGap()), since);
        AccountDelta delta = mergeAccount(history.rows());
        boolean dirty = !delta.isEmpty();
        if (dirty) {
            fetch(client, new ArrayList<>(delta.changed().keySet()));
            distribute(client, delta);
        }
        // A new HD address joins an account already synced: it has no history of its own to read,
        // so the account pass is what makes it initialized.
        markHdInitialised();
        dirty |= !accountInitialized;
        accountInitialized = true;
        if (!onlyMempool(history.rows())) {
            accountCoveredHeight = Math.max(accountCoveredHeight, coverageThrough(history));
        }
        boolean refresh = dirty || tipChanged || !hdUnspentsLoaded();
        if (refresh) {
            refreshAccountUnspents(client);
        }
        return dirty || refresh;
    }

    /** Rows the account did not have, rows whose height changed, and dropped mempool rows. */
    private record AccountDelta(Map<String, Integer> changed, Set<String> removed) {
        private boolean isEmpty() {
            return changed.isEmpty() && removed.isEmpty();
        }
    }

    private AccountDelta mergeAccount(List<XCloudClient.HistoryRow> rows) {
        Map<String, Integer> changed = new LinkedHashMap<>();
        Set<String> removed = new HashSet<>();
        Set<String> returnedMempool = new HashSet<>();
        for (XCloudClient.HistoryRow row : rows) {
            int height = row.mempool() || row.height() <= 0 ? 0 : row.height();
            if (height == 0) {
                returnedMempool.add(row.txid());
            }
            Integer previous = accountHistory.put(row.txid(), height);
            if (previous == null || previous != height) {
                changed.put(row.txid(), height);
            }
        }
        Iterator<Map.Entry<String, Integer>> iterator = accountHistory.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Integer> entry = iterator.next();
            if (entry.getValue() == 0 && !returnedMempool.contains(entry.getKey())) {
                iterator.remove();
                removed.add(entry.getKey());
            }
        }
        return new AccountDelta(changed, removed);
    }

    /**
     * Sorts the account delta into the address views it touches.
     *
     * <p>A transaction is classified once against the wallet's script set, and only the addresses
     * it touches are re-materialised. A transaction that touches none of them (someone else's
     * coins, or an output on a chain this wallet does not show) needs no row here.
     */
    private void distribute(XCloudClient client, AccountDelta delta) throws XCloudException {
        Map<String, String> addressByHashX = hdAddressByHashX();
        Map<String, Map<String, Integer>> added = collectAdded(delta, addressByHashX);
        Set<String> affected = new HashSet<>(added.keySet());
        affected.addAll(applyRemovals(delta.removed()));
        applyAdditions(added);
        materialiseAll(client, affected);
    }

    private Map<String, String> hdAddressByHashX() {
        Map<String, String> addressByHashX = new HashMap<>();
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (state.hd && state.addressHashX != null) {
                    addressByHashX.put(state.addressHashX, state.address);
                }
            }
        }
        return addressByHashX;
    }

    private Map<String, Map<String, Integer>> collectAdded(
            AccountDelta delta, Map<String, String> addressByHashX) {
        Map<String, Map<String, Integer>> added = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : delta.changed().entrySet()) {
            JsonObject transaction = transactions.get(entry.getKey());
            if (transaction == null) {
                continue;
            }
            for (String hashX : materialiser.touchedHashX(transaction, addressByHashX.keySet())) {
                String address = addressByHashX.get(hashX);
                if (address == null) {
                    continue;
                }
                added.computeIfAbsent(address, key -> new LinkedHashMap<>())
                        .put(entry.getKey(), entry.getValue());
            }
        }
        return added;
    }

    private Set<String> applyRemovals(Set<String> removed) {
        Set<String> affected = new HashSet<>();
        if (removed.isEmpty()) {
            return affected;
        }
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (!state.hd) {
                    continue;
                }
                int before = state.history.size();
                state.history.removeIf(ref -> removed.contains(ref.txid()));
                if (state.history.size() != before) {
                    affected.add(state.address);
                }
            }
        }
        return affected;
    }

    private void applyAdditions(Map<String, Map<String, Integer>> added) {
        for (Map.Entry<String, Map<String, Integer>> entry : added.entrySet()) {
            AddressState state = stateFor(entry.getKey());
            if (state == null) {
                continue;
            }
            Map<String, Integer> merged = new LinkedHashMap<>();
            for (TxRef ref : state.history) {
                merged.put(ref.txid(), ref.height());
            }
            merged.putAll(entry.getValue());
            state.history = sorted(merged);
        }
    }

    private void materialiseAll(XCloudClient client, Set<String> addresses) throws XCloudException {
        for (String address : addresses) {
            AddressState state = stateFor(address);
            if (state != null) {
                materialise(client, state);
            }
        }
    }

    private void markHdInitialised() {
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (state.hd) {
                    state.initialized = true;
                }
            }
        }
    }

    private boolean hdUnspentsLoaded() {
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (state.hd && !state.unspentsLoaded) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Applies the account's unspent set to every HD address.
     *
     * <p>The provider answers for the whole account, and an output missing from that answer is
     * spent. Every address therefore receives a set, including the empty one; an output whose
     * address is not one this wallet shows is dropped by the caller's chain policy.
     */
    private void refreshAccountUnspents(XCloudClient client) throws XCloudException {
        Map<String, JsonArray> byAddress = new LinkedHashMap<>();
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (state.hd) {
                    byAddress.put(state.address, new JsonArray());
                }
            }
        }
        for (XCloudClient.Utxo utxo : client.utxos(Account.xpub(xpub, sink.xpubGap()))) {
            JsonArray rows = byAddress.get(utxo.address());
            if (rows != null) {
                rows.add(unspentRow(utxo));
            }
        }
        for (Map.Entry<String, JsonArray> entry : byAddress.entrySet()) {
            sink.applyUnspents(entry.getKey(), entry.getValue());
            AddressState state = stateFor(entry.getKey());
            if (state != null) {
                state.unspentsLoaded = true;
            }
        }
    }

    private AddressState stateFor(String address) {
        synchronized (states) {
            return states.get(address);
        }
    }

    private boolean reconcileAddress(XCloudClient client, AddressState state, boolean tipChanged)
            throws XCloudException {
        int since = state.initialized ? state.coveredHeight + 1 : 0;
        XCloudClient.History history = client.history(Account.address(state.address), since);
        boolean gained = merge(state, history.rows());
        if (!state.initialized) {
            materialise(client, state);
            state.coveredHeight = coverageThrough(history);
            state.initialized = true;
            refreshUnspents(client, state);
            return true;
        }
        boolean dirty = gained;
        if (gained) {
            materialise(client, state);
            if (!onlyMempool(history.rows())) {
                state.coveredHeight = Math.max(state.coveredHeight, coverageThrough(history));
            }
        }
        if (gained || tipChanged || !state.unspentsLoaded) {
            refreshUnspents(client, state);
            dirty = true;
        }
        return dirty;
    }

    private static boolean onlyMempool(List<XCloudClient.HistoryRow> rows) {
        if (rows.isEmpty()) {
            return false;
        }
        for (XCloudClient.HistoryRow row : rows) {
            if (!row.mempool() && row.height() > 0) {
                return false;
            }
        }
        return true;
    }

    private static int coverageThrough(XCloudClient.History history) {
        int covered = Math.max(0, history.height());
        for (XCloudClient.HistoryRow row : history.rows()) {
            if (!row.mempool() && row.height() > 0) {
                covered = Math.max(covered, row.height());
            }
        }
        return covered;
    }

    /**
     * Merges this poll's rows into the address's history.
     *
     * <p>The history call always includes mempool rows, so the returned mempool set is
     * authoritative: a transaction that was dropped from the mempool disappears from the wallet's
     * history instead of lingering as an unconfirmed row.
     */
    private boolean merge(AddressState state, List<XCloudClient.HistoryRow> rows) {
        Map<String, Integer> merged = new LinkedHashMap<>();
        for (TxRef reference : state.history) {
            merged.put(reference.txid(), reference.height());
        }
        boolean changed = false;
        Set<String> returnedMempool = new HashSet<>();
        for (XCloudClient.HistoryRow row : rows) {
            int height = row.mempool() || row.height() <= 0 ? 0 : row.height();
            if (height == 0) {
                returnedMempool.add(row.txid());
            }
            Integer previous = merged.put(row.txid(), height);
            if (previous == null || previous != height) {
                changed = true;
            }
        }
        changed |= pruneDroppedMempool(merged, returnedMempool);
        state.history = sorted(merged);
        return changed;
    }

    private static boolean pruneDroppedMempool(
            Map<String, Integer> merged, Set<String> returnedMempool) {
        boolean removed = false;
        Iterator<Map.Entry<String, Integer>> iterator = merged.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Integer> entry = iterator.next();
            if (entry.getValue() == 0 && !returnedMempool.contains(entry.getKey())) {
                iterator.remove();
                removed = true;
            }
        }
        return removed;
    }

    private static List<TxRef> sorted(Map<String, Integer> merged) {
        List<TxRef> history = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : merged.entrySet()) {
            history.add(new TxRef(entry.getKey(), entry.getValue()));
        }
        history.sort(Comparator.comparingInt(HistoryEngine::sortHeight).thenComparing(TxRef::txid));
        return history;
    }

    private static int sortHeight(TxRef reference) {
        return reference.height() == 0 ? Integer.MAX_VALUE : reference.height();
    }

    private void materialise(XCloudClient client, AddressState state) throws XCloudException {
        fetchMissing(client, state.history);
        fetchMissingInputs(client, state.history);
        state.rows =
                materialiser.rows(state.address, state.addressHashX, walletHashX(), state.history);
    }

    private void refreshUnspents(XCloudClient client, AddressState state) throws XCloudException {
        JsonArray rows = new JsonArray();
        for (XCloudClient.Utxo utxo : client.utxos(Account.address(state.address))) {
            rows.add(unspentRow(utxo));
        }
        sink.applyUnspents(state.address, rows);
        state.unspentsLoaded = true;
    }

    private static JsonObject unspentRow(XCloudClient.Utxo utxo) {
        JsonObject row = new JsonObject();
        row.addProperty("tx_hash", utxo.txid());
        row.addProperty("tx_pos", utxo.vout());
        row.addProperty("height", utxo.height());
        row.addProperty("value", utxo.value());
        return row;
    }

    private void fetchMissing(XCloudClient client, List<TxRef> history) throws XCloudException {
        List<String> missing = new ArrayList<>();
        for (TxRef reference : history) {
            if (!transactions.containsKey(reference.txid())) {
                missing.add(reference.txid());
            }
        }
        fetch(client, missing);
    }

    private void fetchMissingInputs(XCloudClient client, List<TxRef> history)
            throws XCloudException {
        Set<String> missing = new LinkedHashSet<>();
        for (TxRef reference : history) {
            JsonObject transaction = transactions.get(reference.txid());
            if (transaction == null) {
                continue;
            }
            JsonElement inputs = transaction.get("vin");
            if (inputs == null || !inputs.isJsonArray()) {
                continue;
            }
            for (JsonElement element : inputs.getAsJsonArray()) {
                JsonObject input = element.getAsJsonObject();
                JsonElement parent = input.get("txid");
                if (parent == null || parent.isJsonNull()) {
                    continue;
                }
                String txid = parent.getAsString();
                if (!transactions.containsKey(txid)) {
                    missing.add(txid);
                }
            }
        }
        fetch(client, new ArrayList<>(missing));
    }

    private void fetch(XCloudClient client, List<String> txids) throws XCloudException {
        for (int start = 0; start < txids.size(); start += FETCH_BATCH) {
            List<String> batch = txids.subList(start, Math.min(start + FETCH_BATCH, txids.size()));
            for (JsonObject transaction : client.transactions(batch)) {
                JsonElement txid = transaction.get("txid");
                if (txid != null && !txid.isJsonNull()) {
                    transactions.put(txid.getAsString(), transaction);
                }
            }
        }
    }

    private static String reasonOf(XCloudException error) {
        return error.getMessage() == null ? "unavailable" : error.getMessage();
    }

    private void recordFailure(AddressState state, XCloudException error) {
        String reason = reasonOf(error);
        if (!reason.equals(state.failure)) {
            LOGGER.fine("[history-" + name + "] " + state.address + " cannot be read: " + reason);
        }
        state.failure = reason;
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
                        + " rows");
        sink.onReady();
        ready = true;
    }

    private static boolean allInitialized(List<AddressState> snapshot) {
        for (AddressState state : snapshot) {
            if (!state.initialized) {
                return false;
            }
        }
        return true;
    }

    private Set<String> walletHashX() {
        Set<String> owned = new HashSet<>();
        for (AddressState state : states.values()) {
            if (state.addressHashX != null) {
                owned.add(state.addressHashX);
            }
        }
        return owned;
    }

    private void syncAddressesOnWorker() {
        Set<String> imported = sink.importedAddresses();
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
                                ScriptHashes.hashX(balance.getAddress()),
                                !imported.contains(text)));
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

    private List<AddressState> snapshotStates() {
        synchronized (states) {
            return new ArrayList<>(states.values());
        }
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    private static final class AddressState {
        private final String address;
        private final String addressHashX;
        private final boolean hd;
        private List<TxRef> history = new ArrayList<>();
        private List<Transaction> rows = List.of();
        private int coveredHeight;
        private boolean initialized;
        private boolean unspentsLoaded;

        /** Why the provider could not answer for this address, or null when it did. */
        private String failure;

        private AddressState(String address, String addressHashX, boolean hd) {
            this.address = address;
            this.addressHashX = addressHashX;
            this.hd = hd;
        }
    }
}
