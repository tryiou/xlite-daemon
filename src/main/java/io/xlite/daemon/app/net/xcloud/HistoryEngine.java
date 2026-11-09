package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonArray;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * The wallet's history, kept in memory and refreshed by one batched wallet request.
 *
 * <p>The index is the source of chain truth: which transactions touched an account and at which
 * height, with enough transaction detail to classify them. This engine owns everything that is a
 * wallet question: the address set, script ownership, row classification, fees, confirmations and
 * the snapshot served to {@code listtransactions}.
 *
 * <p>There is no per-coin timer, no per-address request and no transaction-body fetch. A shared
 * {@link WalletPoller} sends one request for every coin and account and hands each engine its own
 * answers. A failed or truncated answer changes nothing; coverage advances only after the rows it
 * covers have been materialised.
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
     * <p>{@code ready} means the first reconcile finished. {@code complete} means every account's
     * rows through {@code coveredHeight} are materialised. They differ while a provider is
     * throttled or refuses an account, and {@code failed} names each one.
     */
    public record Status(
            boolean ready,
            boolean complete,
            int addresses,
            int rows,
            int tip,
            int coveredHeight,
            int indexHeight,
            boolean inSync,
            boolean initialSync,
            List<Failure> failed,
            String lastFailure) {
        public Status {
            failed = List.copyOf(failed);
        }
    }

    /** One account whose history the provider could not read, and what it said. */
    public record Failure(String address, String reason) {}

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private final String name;
    private final ProviderPool pool;
    private final Sink sink;
    private final String xpub;
    private final HistoryMaterialiser materialiser;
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
    private volatile int indexHeight = -1;
    private volatile boolean inSync;
    private volatile boolean initialSync;
    private volatile String accountFailure;
    private volatile String lastFailure;
    private String lastLoggedFailure;

    private volatile int accountCoveredHeight;
    private volatile boolean accountInitialized;
    private volatile boolean rebuildPending;

    /** The derivation window the last account pass used; a change invalidates coverage. */
    private volatile int accountGap = -1;

    public HistoryEngine(
            String name,
            NetworkParameters parameters,
            ProviderPool pool,
            Sink sink,
            String xpub,
            long coinFactor,
            Function<String, String> displayAddress) {
        this.name = name;
        this.pool = pool;
        this.sink = sink;
        this.xpub = xpub;
        this.materialiser =
                new HistoryMaterialiser(parameters, transactions::get, displayAddress, coinFactor);
    }

    public void start() {
        running = true;
        pool.setListener(this);
        WalletPoller.register(this);
    }

    public boolean isReady() {
        return ready;
    }

    /** Pick up addresses generated, imported or reloaded by the coin. */
    public void syncAddresses() {
        WalletPoller.requestTick();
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
        return new Status(
                ready,
                failed.isEmpty() && initialized(snapshot) && accountInitialized(),
                snapshot.size(),
                publishedRows,
                tip,
                accountCoveredHeight,
                indexHeight,
                inSync,
                initialSync,
                failed,
                lastFailure);
    }

    @Override
    public void close() {
        running = false;
        pool.setListener(null);
        WalletPoller.unregister(this);
        pool.close();
    }

    // --- listener callbacks ------------------------------------------------

    @Override
    public void onReady() {
        WalletPoller.requestTick();
    }

    @Override
    public void onLost() {
        LOGGER.info("[history-" + name + "] provider primary lost; keeping the last snapshot");
    }

    // --- wallet poller -----------------------------------------------------

    /** Test and explicit-resync seam: run one batched pass now. */
    void pollNow() {
        WalletPoller.tickNow();
    }

    String name() {
        return name;
    }

    boolean isRunning() {
        return running;
    }

    XCloudClient provider() {
        return pool.client();
    }

    String accountId() {
        return name + ":xpub";
    }

    String addressId(String address) {
        return name + ":addr:" + address;
    }

    List<XCloudClient.WalletEntry> walletEntries() {
        syncAddressesOnWorker();
        Integer lastHeight = lastTip < 0 ? null : lastTip;
        List<XCloudClient.WalletEntry> entries = new ArrayList<>();
        if (xpub != null) {
            entries.add(accountEntry(lastHeight));
        }
        entries.addAll(addressEntries(lastHeight));
        return entries;
    }

    private XCloudClient.WalletEntry accountEntry(Integer lastHeight) {
        int gap = sink.xpubGap();
        if (gap != accountGap) {
            // A different window reaches addresses the previous pass could not
            // see, so coverage from that pass says nothing about them. This is
            // the restore case: the first pass runs before discovery knows how
            // many addresses were issued, and only the wider pass is complete.
            rebuildPending = true;
            accountGap = gap;
        }
        int since = since(rebuildPending || !accountInitialized, accountCoveredHeight, lastHeight);
        return new XCloudClient.WalletEntry(
                accountId(),
                name,
                Account.xpub(xpub, gap),
                since,
                since == 0 ? null : lastHeight,
                since == 0 ? null : lastTipHash,
                true,
                "auto");
    }

    private List<XCloudClient.WalletEntry> addressEntries(Integer lastHeight) {
        List<XCloudClient.WalletEntry> entries = new ArrayList<>();
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (state.hd) {
                    continue;
                }
                int since =
                        since(
                                rebuildPending || !state.initialized,
                                state.coveredHeight,
                                lastHeight);
                entries.add(
                        new XCloudClient.WalletEntry(
                                addressId(state.address),
                                name,
                                Account.address(state.address),
                                since,
                                since == 0 ? null : lastHeight,
                                since == 0 ? null : lastTipHash,
                                true,
                                "auto"));
            }
        }
        return entries;
    }

    private static int since(boolean fresh, int covered, Integer lastHeight) {
        if (fresh || lastHeight == null) {
            return 0;
        }
        return covered + 1;
    }

    void applyWallet(List<XCloudClient.Coin> coins) {
        Map<String, XCloudClient.Coin> byId = new HashMap<>();
        for (XCloudClient.Coin coin : coins) {
            byId.put(coin.id(), coin);
        }
        XCloudClient.Coin accountCoin = xpub == null ? null : byId.get(accountId());
        if (xpub != null && accountCoin == null) {
            walletFailed(new XCloudException(0, 0, "wallet response omitted " + accountId(), null));
            return;
        }
        if (accountCoin != null && accountCoin.reorg()) {
            requestRebuild();
            return;
        }
        boolean dirty = applyAccount(accountCoin) | applyAddresses(byId);
        finishPass(dirty);
    }

    private boolean applyAccount(XCloudClient.Coin coin) {
        if (coin == null || !usable(coin, "xpub")) {
            return false;
        }
        boolean dirty = applyAccountCoin(coin);
        remember(coin);
        return dirty;
    }

    private boolean applyAddresses(Map<String, XCloudClient.Coin> byId) {
        List<AddressState> imported = new ArrayList<>();
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (!state.hd) {
                    imported.add(state);
                }
            }
        }
        boolean dirty = false;
        for (AddressState state : imported) {
            dirty |= applyAddress(state, byId.get(addressId(state.address)));
        }
        return dirty;
    }

    private boolean applyAddress(AddressState state, XCloudClient.Coin coin) {
        if (coin == null) {
            recordFailure(state, "wallet response omitted this address");
            return false;
        }
        if (!usable(coin, state.address)) {
            return false;
        }
        boolean dirty = applyAddressCoin(state, coin);
        remember(coin);
        return dirty;
    }

    private void finishPass(boolean dirty) {
        if (dirty || !everPublished) {
            publish();
            everPublished = true;
        }
        pruneTransactions();
        if (initialized(snapshotStates()) && accountFailure == null && accountInitialized()) {
            lastFailure = null;
            lastLoggedFailure = null;
            markReady();
        }
    }

    private boolean usable(XCloudClient.Coin coin, String label) {
        if (coin.failed()) {
            recordFailure(label, coin.error());
            return false;
        }
        if (coin.truncated()) {
            recordFailure(label, "history truncated by the index");
            return false;
        }
        return true;
    }

    private void remember(XCloudClient.Coin coin) {
        indexHeight = coin.indexHeight();
        inSync = coin.inSync();
        initialSync = coin.initialSync();
        if (coin.height() > 0) {
            tip = coin.height();
            lastTip = coin.height();
            lastTipHash = coin.tipHash();
            sink.onTip(coin.height());
        }
    }

    // --- account -----------------------------------------------------------

    private boolean applyAccountCoin(XCloudClient.Coin coin) {
        boolean rebuild = rebuildPending || !accountInitialized;
        AccountDelta delta = mergeAccountRows(coin, rebuild);
        Map<String, List<TxRef>> staged =
                stageAccountHistories(rebuild, delta.changed(), delta.removed());
        Map<String, List<Transaction>> rows = materialise(staged);
        commitAccount(delta.next(), staged, rows);
        markHdInitialised();
        accountCoveredHeight =
                rebuild
                        ? coin.coveredThrough()
                        : Math.max(accountCoveredHeight, coin.coveredThrough());
        accountInitialized = true;
        rebuildPending = false;
        accountFailure = null;
        lastFailure = null;
        if (coin.utxos() != null) {
            applyAccountUnspents(coin.utxos());
        }
        return rebuild
                || !delta.changed().isEmpty()
                || !delta.removed().isEmpty()
                || coin.utxos() != null;
    }

    private record AccountDelta(
            Map<String, Integer> next, Map<String, Integer> changed, Set<String> removed) {}

    private AccountDelta mergeAccountRows(XCloudClient.Coin coin, boolean rebuild) {
        Map<String, Integer> next = new LinkedHashMap<>();
        if (!rebuild) {
            next.putAll(accountHistory);
        }
        Set<String> returnedMempool = new HashSet<>();
        Map<String, Integer> changed = new LinkedHashMap<>();
        for (XCloudClient.HistoryRow row : coin.rows()) {
            int height = row.mempool() || row.height() <= 0 ? 0 : row.height();
            if (height == 0) {
                returnedMempool.add(row.txid());
            }
            Integer previous = next.put(row.txid(), height);
            transactions.put(row.txid(), row.transaction());
            if (rebuild || previous == null || previous != height) {
                changed.put(row.txid(), height);
            }
        }
        return new AccountDelta(next, changed, removals(rebuild, next, returnedMempool));
    }

    private Set<String> removals(
            boolean rebuild, Map<String, Integer> next, Set<String> returnedMempool) {
        Set<String> removed = new HashSet<>();
        if (rebuild) {
            for (String txid : accountHistory.keySet()) {
                if (!next.containsKey(txid)) {
                    removed.add(txid);
                }
            }
            return removed;
        }
        return pruneMempool(next, returnedMempool);
    }

    private static Set<String> pruneMempool(
            Map<String, Integer> rows, Set<String> returnedMempool) {
        Set<String> removed = new HashSet<>();
        Iterator<Map.Entry<String, Integer>> iterator = rows.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Integer> entry = iterator.next();
            if (entry.getValue() == 0 && !returnedMempool.contains(entry.getKey())) {
                iterator.remove();
                removed.add(entry.getKey());
            }
        }
        return removed;
    }

    private Map<String, List<TxRef>> stageAccountHistories(
            boolean rebuild, Map<String, Integer> changed, Set<String> removed) {
        Map<String, String> addressByHashX = hdAddressByHashX();
        Map<String, Map<String, Integer>> added = collectAdded(changed, addressByHashX);
        Map<String, List<TxRef>> staged = new LinkedHashMap<>();
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (!state.hd || (!rebuild && !affected(state, added, removed))) {
                    continue;
                }
                Map<String, Integer> merged = new LinkedHashMap<>();
                if (!rebuild) {
                    for (TxRef reference : state.history) {
                        merged.put(reference.txid(), reference.height());
                    }
                }
                for (String txid : removed) {
                    merged.remove(txid);
                }
                Map<String, Integer> add = added.get(state.address);
                if (add != null) {
                    merged.putAll(add);
                }
                staged.put(state.address, sorted(merged));
            }
        }
        return staged;
    }

    private static boolean affected(
            AddressState state, Map<String, Map<String, Integer>> added, Set<String> removed) {
        if (added.containsKey(state.address)) {
            return true;
        }
        for (TxRef reference : state.history) {
            if (removed.contains(reference.txid())) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Map<String, Integer>> collectAdded(
            Map<String, Integer> changed, Map<String, String> addressByHashX) {
        Map<String, Map<String, Integer>> added = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : changed.entrySet()) {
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

    private Map<String, List<Transaction>> materialise(Map<String, List<TxRef>> staged) {
        Map<String, List<Transaction>> rows = new LinkedHashMap<>();
        Set<String> walletHashX = walletHashX();
        for (Map.Entry<String, List<TxRef>> entry : staged.entrySet()) {
            AddressState state = stateFor(entry.getKey());
            if (state == null) {
                continue;
            }
            for (TxRef reference : entry.getValue()) {
                if (!transactions.containsKey(reference.txid())) {
                    throw new IllegalStateException(
                            "transaction " + reference.txid() + " is unavailable");
                }
            }
            rows.put(
                    entry.getKey(),
                    materialiser.rows(
                            state.address, state.addressHashX, walletHashX, entry.getValue()));
        }
        return rows;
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

    private void commitAccount(
            Map<String, Integer> next,
            Map<String, List<TxRef>> staged,
            Map<String, List<Transaction>> rows) {
        accountHistory.clear();
        accountHistory.putAll(next);
        synchronized (states) {
            for (Map.Entry<String, List<TxRef>> entry : staged.entrySet()) {
                AddressState state = states.get(entry.getKey());
                if (state == null) {
                    continue;
                }
                state.history = entry.getValue();
                state.rows = rows.getOrDefault(entry.getKey(), List.of());
                state.initialized = true;
                state.failure = null;
            }
        }
    }

    private void applyAccountUnspents(List<XCloudClient.Utxo> utxos) {
        Map<String, JsonArray> byAddress = new LinkedHashMap<>();
        synchronized (states) {
            for (AddressState state : states.values()) {
                if (state.hd) {
                    byAddress.put(state.address, new JsonArray());
                }
            }
        }
        for (XCloudClient.Utxo utxo : utxos) {
            JsonArray rows = byAddress.get(utxo.address());
            if (rows != null) {
                rows.add(unspentRow(utxo));
            }
        }
        for (Map.Entry<String, JsonArray> entry : byAddress.entrySet()) {
            sink.applyUnspents(entry.getKey(), entry.getValue());
        }
    }

    // --- imported address --------------------------------------------------

    private boolean applyAddressCoin(AddressState state, XCloudClient.Coin coin) {
        boolean rebuild = rebuildPending || !state.initialized;
        AddressDelta delta = mergeAddressRows(state, coin, rebuild);
        List<TxRef> staged = sorted(delta.next());
        List<Transaction> rows =
                materialiser.rows(state.address, state.addressHashX, walletHashX(), staged);
        state.history = staged;
        state.rows = rows;
        state.coveredHeight =
                rebuild
                        ? coin.coveredThrough()
                        : Math.max(state.coveredHeight, coin.coveredThrough());
        state.initialized = true;
        state.failure = null;
        if (coin.utxos() != null) {
            applyAddressUnspents(state, coin.utxos());
        }
        return rebuild || delta.changed() || !delta.removed().isEmpty() || coin.utxos() != null;
    }

    private record AddressDelta(Map<String, Integer> next, boolean changed, Set<String> removed) {}

    private AddressDelta mergeAddressRows(
            AddressState state, XCloudClient.Coin coin, boolean rebuild) {
        Map<String, Integer> next = new LinkedHashMap<>();
        if (!rebuild) {
            for (TxRef reference : state.history) {
                next.put(reference.txid(), reference.height());
            }
        }
        Set<String> returnedMempool = new HashSet<>();
        boolean changed = false;
        for (XCloudClient.HistoryRow row : coin.rows()) {
            int height = row.mempool() || row.height() <= 0 ? 0 : row.height();
            if (height == 0) {
                returnedMempool.add(row.txid());
            }
            Integer previous = next.put(row.txid(), height);
            transactions.put(row.txid(), row.transaction());
            changed |= previous == null || previous != height;
        }
        Set<String> removed = pruneMempool(next, returnedMempool);
        return new AddressDelta(next, changed, removed);
    }

    private void applyAddressUnspents(AddressState state, List<XCloudClient.Utxo> utxos) {
        JsonArray unspents = new JsonArray();
        for (XCloudClient.Utxo utxo : utxos) {
            if (state.address.equals(utxo.address())) {
                unspents.add(unspentRow(utxo));
            }
        }
        sink.applyUnspents(state.address, unspents);
    }

    // --- failures and rebuild ---------------------------------------------

    void walletFailed(XCloudException error) {
        String reason = reasonOf(error);
        accountFailure = reason;
        lastFailure = reason;
        logFailure(reason);
        if (pool != null && error.httpStatus() != 429) {
            pool.markPrimaryFailed(reason);
        }
    }

    void walletDeferred(XCloudException error) {
        String reason = "throttled: " + reasonOf(error);
        accountFailure = reason;
        lastFailure = reason;
        logFailure(reason);
    }

    private void recordFailure(String label, String reason) {
        accountFailure = reason;
        lastFailure = reason;
        logFailure(reason);
    }

    private void recordFailure(AddressState state, String reason) {
        if (state != null) {
            state.failure = reason;
            lastFailure = state.address + ": " + reason;
            logFailure(state.address + ": " + reason);
        }
    }

    private void logFailure(String reason) {
        if (!reason.equals(lastLoggedFailure)) {
            LOGGER.warning("[history-" + name + "] " + reason);
            lastLoggedFailure = reason;
        }
    }

    private void requestRebuild() {
        rebuildPending = true;
        accountCoveredHeight = 0;
        accountInitialized = false;
        lastTip = -1;
        lastTipHash = null;
        synchronized (states) {
            for (AddressState state : states.values()) {
                state.initialized = false;
                state.coveredHeight = 0;
            }
        }
        LOGGER.info("[history-" + name + "] chain reorg; rescanning every account from 0");
    }

    // --- state -------------------------------------------------------------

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

    private void pruneTransactions() {
        Set<String> referenced = new HashSet<>();
        synchronized (states) {
            for (AddressState state : states.values()) {
                for (TxRef reference : state.history) {
                    referenced.add(reference.txid());
                }
            }
        }
        transactions.keySet().retainAll(referenced);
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

    private static boolean initialized(List<AddressState> snapshot) {
        for (AddressState state : snapshot) {
            if (!state.initialized) {
                return false;
            }
        }
        return true;
    }

    private boolean accountInitialized() {
        return xpub == null || accountInitialized;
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

    private AddressState stateFor(String address) {
        synchronized (states) {
            return states.get(address);
        }
    }

    private List<AddressState> snapshotStates() {
        synchronized (states) {
            return new ArrayList<>(states.values());
        }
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

    private static JsonObject unspentRow(XCloudClient.Utxo utxo) {
        JsonObject row = new JsonObject();
        row.addProperty("tx_hash", utxo.txid());
        row.addProperty("tx_pos", utxo.vout());
        row.addProperty("height", utxo.height());
        row.addProperty("value", utxo.value());
        return row;
    }

    private static String reasonOf(XCloudException error) {
        return error.getMessage() == null ? "unavailable" : error.getMessage();
    }

    private static final class AddressState {
        private final String address;
        private final String addressHashX;
        private final boolean hd;
        private List<TxRef> history = new ArrayList<>();
        private List<Transaction> rows = List.of();
        private int coveredHeight;
        private boolean initialized;

        /** Why the provider could not answer for this address, or null when it did. */
        private volatile String failure;

        private AddressState(String address, String addressHashX, boolean hd) {
            this.address = address;
            this.addressHashX = addressHashX;
            this.hd = hd;
        }
    }
}
