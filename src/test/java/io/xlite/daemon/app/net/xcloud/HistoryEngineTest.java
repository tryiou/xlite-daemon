package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import io.xlite.daemon.app.util.AddressBalance;
import io.xlite.daemon.app.util.history.Transaction;

import org.bitcoinj.core.LegacyAddress;
import org.bitcoinj.core.Utils;
import org.bitcoinj.params.MainNetParams;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The address-native pass: one history batch, one unspent batch, bodies fetched only when new.
 *
 * <p>The fake provider answers the index verbs the way ElectrumX does — script hashes in, txids and
 * unspent rows out — and the chain verbs the way the coin daemon does: decoded bodies with their
 * inputs and outputs. Nothing here is resolved on the provider's side, which is the whole point of
 * the bridge.
 */
class HistoryEngineTest {

    private static final byte[] HASH160 = new byte[20];

    static {
        HASH160[0] = 1;
    }

    private static final LegacyAddress ADDRESS =
            LegacyAddress.fromPubKeyHash(MainNetParams.get(), HASH160);

    private final FakeClient client = new FakeClient();
    private final FakeSink sink = new FakeSink();

    private HistoryEngine engine() {
        return new HistoryEngine("TEST", MainNetParams.get(), new FakePool(client), sink, v -> v);
    }

    private HistoryEngine engine(FakePool pool) {
        return new HistoryEngine("TEST", MainNetParams.get(), pool, sink, v -> v);
    }

    @Test
    void initialSyncPublishesRowsTheTipAndTheUnspentSet() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));
        client.putUnspents(ADDRESS, unspent("t1", 0, 10));

        try (HistoryEngine engine = engine()) {
            engine.start();

            List<Transaction> published = sink.next();
            assertReady(engine);
            assertEquals(1, published.size(), "one row was published");
            assertEquals("t1", published.get(0).getTxid(), "the transaction the index reported");
            assertEquals(4.0, published.get(0).getValue(), "the received value");
            assertEquals(10, published.get(0).getBlockheight(), "the height history reported");
            assertEquals(100, sink.tip, "the index tip");
            assertEquals(1, sink.unspentsFor(ADDRESS.toBase58()), "the unspent row");
        }
    }

    @Test
    void aSendResolvesItsInputFromTheParentBody() throws Exception {
        // The wallet's own output is spent; the input carries no value or address, so the row can
        // only be right if the parent body was fetched and read.
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("p1", 4.0));
        client.putTransaction(spend(new Spend("t1", "p1", 0, 1.5, "X")));

        try (HistoryEngine engine = engine()) {
            engine.start();
            List<Transaction> published = sink.next();
            assertReady(engine);

            assertEquals(1, published.size(), published.toString());
            assertEquals("send", published.get(0).getCategory(), "a send, not a receive");
            assertEquals("X", published.get(0).getAddress(), "the foreign address it paid");
            assertEquals(-1.5, published.get(0).getValue(), 1e-10, "the foreign output, negative");
            assertEquals(-2.5, published.get(0).getFee(), 1e-10, "4.0 spent in, 1.5 paid out");
        }
    }

    @Test
    void aBodyIsFetchedOnceAndReusedByALaterPass() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);
            int fetches = client.fetchCalls.get();

            // The tip has not moved, so the pass reads nothing at all: no history batch, no body.
            engine.pollNow();

            assertEquals(fetches, client.fetchCalls.get(), "an unchanged pass refetched a body");
            assertTrue(sink.published.isEmpty(), "an unchanged pass published a snapshot");
        }
    }

    @Test
    void aNewTransactionIsFetchedAndTheOldOneIsNot() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);

            client.putHistory(ADDRESS, ref("t1", 10), ref("t2", 11));
            client.putTransaction(receive("t2", 5.0));
            client.advanceTip();
            engine.pollNow();
            List<Transaction> updated = sink.next();

            assertTrue(
                    updated.stream().anyMatch(row -> "t2".equals(row.getTxid())),
                    "the new transaction is absent from the snapshot");
            assertEquals(List.of("t2"), client.lastFetched, "only the new body was fetched");
        }
    }

    @Test
    void aMempoolRowIsPublishedAndDroppedWhenItLeavesTheIndex() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);

            client.putHistory(ADDRESS, ref("t1", 10), ref("m1", 0));
            client.putTransaction(receive("m1", 1.0));
            client.advanceTip();
            engine.pollNow();
            assertTrue(
                    sink.next().stream().anyMatch(row -> "m1".equals(row.getTxid())),
                    "the mempool transaction produced no row");

            client.putHistory(ADDRESS, ref("t1", 10));
            client.advanceTip();
            engine.pollNow();
            List<Transaction> afterDrop = sink.next();

            assertFalse(
                    afterDrop.stream().anyMatch(row -> "m1".equals(row.getTxid())),
                    "the dropped mempool transaction kept its row");
        }
    }

    @Test
    void aReorgReplacesTheRowsFromTheIndexesOwnAnswer() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);

            client.putHistory(ADDRESS, ref("t9", 9));
            client.putTransaction(receive("t9", 1.5));
            client.advanceTip();
            engine.pollNow();
            List<Transaction> updated = sink.next();

            assertEquals(1, updated.size(), "the reorg left one row");
            assertEquals("t9", updated.get(0).getTxid(), "the row the index now reports");
        }
    }

    @Test
    void aNewAddressJoinsThePassAndIsReadOnItsOwn() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);

            LegacyAddress added = address(2);
            sink.addresses.add(new AddressBalance(added, null));
            client.putHistory(added, ref("t2", 11));
            client.putTransaction(receive("t2", 5.0, added));
            client.putUnspents(added, unspent("t2", 0, 11));

            client.advanceTip();
            engine.syncAddresses();
            List<Transaction> updated = sink.next();

            assertTrue(
                    updated.stream().anyMatch(row -> "t2".equals(row.getTxid())),
                    "the new address's transaction is absent");
            assertEquals(2, engine.status().addresses(), "both addresses are read");
            assertEquals(1, sink.unspentsFor(added.toBase58()), "the new address's unspent row");
        }
    }

    @Test
    void aTransactionTouchingNoWalletAddressProducesNoRow() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10), ref("t9", 11));
        client.putTransaction(receive("t1", 4.0));
        client.putTransaction(receive("t9", 1.0, address(9)));

        try (HistoryEngine engine = engine()) {
            engine.start();
            List<Transaction> published = sink.next();
            assertReady(engine);

            assertEquals(1, published.size(), "the unrelated transaction produced no row");
            assertEquals("t1", published.get(0).getTxid(), "the row the wallet owns");
        }
    }

    @Test
    void anUnspentIsAttributedToTheAddressItsScripthashWasAskedFor() throws Exception {
        // An index answers per script hash and never names an address in a row, so the only
        // attribution possible is the one the caller asked about.
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));
        client.putUnspents(ADDRESS, unspent("t1", 0, 10));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);

            assertEquals(
                    1, sink.unspentsFor(ADDRESS.toBase58()), "the address the read asked about");
            assertEquals(
                    -1,
                    sink.unspentsFor(address(7).toBase58()),
                    "an address the read never asked about");
        }
    }

    @Test
    void aRefusedAddressIsReportedAndTheRestIsServed() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));
        LegacyAddress refused = address(5);
        sink.addresses.add(new AddressBalance(refused, null));
        client.refuse(refused);

        try (HistoryEngine engine = engine()) {
            engine.start();
            List<Transaction> published = sink.next();
            assertReady(engine);

            assertEquals(1, published.size(), "the readable address still produced its row");
            assertEquals(2, engine.status().addresses(), "both addresses were read");
            assertFalse(
                    engine.status().complete(),
                    "the pass is not complete while one address failed");
            assertEquals(1, engine.status().failed().size(), "one address is reported failed");
            assertEquals(
                    refused.toBase58(),
                    engine.status().failed().get(0).address(),
                    "the failed address is named");
        }
    }

    @Test
    void aTransportFailureLeavesTheLastSnapshotAndIsRetried() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);

            client.failure = new XCloudException(0, 0, "Connection refused", null);
            engine.pollNow();

            assertTrue(engine.isReady(), "a transport failure leaves the last snapshot serving");
            assertEquals(1, engine.status().rows(), "the last snapshot is still reported");
            assertTrue(sink.published.isEmpty(), "a failed pass published nothing");
            assertNotNull(engine.status().lastFailure(), "the failure is recorded for the retry");
        }
    }

    @Test
    void aFirstSyncFailureLeavesTheEngineNotReadyAndARetryCompletesIt() throws Exception {
        client.failure = new XCloudException(0, 0, "Connection refused", null);
        try (HistoryEngine engine = engine()) {
            engine.start();

            assertFalse(engine.isReady(), "a first pass that failed must not report ready");
            assertTrue(sink.published.isEmpty(), "and must publish nothing");

            client.failure = null;
            client.putHistory(ADDRESS, ref("t1", 10));
            client.putTransaction(receive("t1", 4.0));

            engine.pollNow();
            sink.next();
            assertReady(engine);
        }
    }

    @Test
    void theIndexIsInSyncOnlyWhenItIsWithinTheLagOfTheChain() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);
            assertTrue(engine.status().inSync(), "an index at the tip is serving");

            client.indexHeight.set(50);
            engine.pollNow();
            assertFalse(engine.status().inSync(), "an index 50 blocks behind is not serving");
        }
    }

    @Test
    void anUnchangedTipReadsNoAddresses() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);
            int batches = client.batchCalls.get();

            engine.pollNow();

            assertEquals(batches, client.batchCalls.get(), "an unchanged tip read the addresses");
        }
    }

    @Test
    void aReadyCallbackNeverReadsOnTheCallersThread() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        try (HistoryEngine engine = engine()) {
            engine.start();
            sink.next();
            assertReady(engine);

            client.advanceTip();
            client.readThreads.clear();
            engine.onReady();
            long deadline = System.currentTimeMillis() + 2000;
            while (client.readThreads.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(2);
            }

            assertFalse(client.readThreads.isEmpty(), "the callback asked for no pass");
            assertFalse(
                    client.readThreads.contains(Thread.currentThread()),
                    "the caller owns initialization; a network pass must not run on it");
        }
    }

    @Test
    void aRefusedPassIsRecordedAndRetried() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        FakePool pool = new FakePool(client);
        try (HistoryEngine engine = engine(pool)) {
            engine.start();
            sink.next();
            assertReady(engine);

            client.failure = new XCloudException(0, 429, "HTTP 429: slow down", null, 30);
            client.advanceTip();
            engine.pollNow();

            assertTrue(
                    engine.status().lastFailure().contains("slow down"),
                    "the refusal must be reported, not swallowed");
        }
    }

    @Test
    void thePoolIsAskedToProbeWhenNothingCanServe() throws Exception {
        client.putHistory(ADDRESS, ref("t1", 10));
        client.putTransaction(receive("t1", 4.0));

        FakePool pool = new FakePool(client);
        try (HistoryEngine engine = engine(pool)) {
            engine.start();
            sink.next();
            assertReady(engine);

            pool.available = false;
            engine.pollNow();

            assertTrue(pool.probed, "the pool was not asked to probe");
        }
    }

    private static void assertReady(HistoryEngine engine) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (!engine.isReady() && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        assertTrue(engine.isReady(), "the engine did not become ready within 2s");
    }

    private static TxRef ref(String txid, int height) {
        return new TxRef(txid, height);
    }

    private static JsonObject receive(String txid, double amount) {
        return receive(txid, amount, ADDRESS);
    }

    private static JsonObject receive(String txid, double amount, LegacyAddress address) {
        JsonObject tx = new JsonObject();
        tx.addProperty("txid", txid);
        tx.add("vin", new JsonArray());
        JsonArray vout = new JsonArray();
        vout.add(output(0, amount, address));
        tx.add("vout", vout);
        tx.addProperty("blockhash", "b".repeat(64));
        tx.addProperty("blocktime", 1000);
        tx.addProperty("confirmations", 5);
        return tx;
    }

    /** A transaction spending one parent output and paying a foreign address. */
    private record Spend(String txid, String parent, int parentVout, double amount, String to) {}

    private static JsonObject spend(Spend spend) {
        JsonObject tx = new JsonObject();
        tx.addProperty("txid", spend.txid());
        JsonArray vin = new JsonArray();
        JsonObject input = new JsonObject();
        input.addProperty("txid", spend.parent());
        input.addProperty("vout", spend.parentVout());
        vin.add(input);
        tx.add("vin", vin);
        JsonArray vout = new JsonArray();
        vout.add(foreignOutput(0, spend.amount(), spend.to()));
        tx.add("vout", vout);
        tx.addProperty("blockhash", "b".repeat(64));
        tx.addProperty("blocktime", 1000);
        tx.addProperty("confirmations", 5);
        return tx;
    }

    private static JsonObject output(int n, double amount, LegacyAddress address) {
        JsonObject script = new JsonObject();
        script.addProperty("type", "pubkeyhash");
        script.addProperty("hex", scriptHex(address));
        script.addProperty("address", address.toBase58());
        JsonObject output = new JsonObject();
        output.addProperty("value", amount);
        output.addProperty("n", n);
        output.add("scriptPubKey", script);
        return output;
    }

    private static JsonObject foreignOutput(int n, double amount, String address) {
        JsonObject script = new JsonObject();
        script.addProperty("type", "pubkeyhash");
        script.addProperty("hex", "76a914" + "00".repeat(20) + "88ac");
        script.addProperty("address", address);
        JsonObject output = new JsonObject();
        output.addProperty("value", amount);
        output.addProperty("n", n);
        output.add("scriptPubKey", script);
        return output;
    }

    /** One unspent row as the index reports it: a satoshi value and no address. */
    private record Utxo(String txid, int vout, int height, long value) {}

    private static Utxo unspent(String txid, int vout, int height) {
        return new Utxo(txid, vout, height, 400_000_000L);
    }

    private static LegacyAddress address(int tag) {
        byte[] hash = new byte[20];
        hash[0] = (byte) tag;
        return LegacyAddress.fromPubKeyHash(MainNetParams.get(), hash);
    }

    private static String scriptHex(LegacyAddress address) {
        byte[] raw = new byte[25];
        raw[0] = 0x76;
        raw[1] = (byte) 0xA9;
        raw[2] = 0x14;
        System.arraycopy(address.getHash(), 0, raw, 3, 20);
        raw[23] = (byte) 0x88;
        raw[24] = (byte) 0xAC;
        return Utils.HEX.encode(raw);
    }

    private static final class FakePool extends ProviderPool {
        private final XCloudClient client;
        private volatile boolean available = true;
        private volatile boolean probed;

        private FakePool(XCloudClient client) {
            super("TEST");
            this.client = client;
        }

        @Override
        public <T> T read(Operation<T> operation) throws XCloudException {
            if (!available) {
                throw new XCloudException(0, 0, "no provider", null);
            }
            return operation.run(client);
        }

        @Override
        public boolean hasServing() {
            return available;
        }

        @Override
        public void probeIfNeeded() {
            probed = true;
        }

        @Override
        public void setListener(Listener listener) {}
    }

    /**
     * A provider that answers the index verbs and the chain verbs separately, like the real one.
     *
     * <p>History is keyed by address and answered as {@code (tx_hash, height)}; bodies are keyed by
     * txid and answered as decoded transactions. Nothing is resolved for the engine.
     */
    private static final class FakeClient extends XCloudClient {
        private final Map<String, List<TxRef>> history = new HashMap<>();
        private final Map<String, JsonObject> bodies = new HashMap<>();
        private final Map<String, List<Utxo>> unspents = new HashMap<>();
        private final Set<String> refused = new HashSet<>();

        private volatile XCloudException failure;
        private volatile int tip = 100;
        private final AtomicInteger indexHeight = new AtomicInteger(100);
        private final AtomicInteger fetchCalls = new AtomicInteger();
        private final AtomicInteger batchCalls = new AtomicInteger();
        private final Set<Thread> readThreads = ConcurrentHashMap.newKeySet();
        private volatile List<String> lastFetched = List.of();

        private FakeClient() {
            super("http://127.0.0.1:1", "TEST");
        }

        /** Moves the index tip, which is what makes a pass read the addresses again. */
        private void advanceTip() {
            indexHeight.incrementAndGet();
        }

        private void putHistory(LegacyAddress address, TxRef... refs) {
            history.put(ScriptHashes.scripthash(address), List.of(refs));
        }

        private void putTransaction(JsonObject tx) {
            bodies.put(tx.get("txid").getAsString(), tx);
        }

        private void putUnspents(LegacyAddress address, Utxo... rows) {
            unspents.put(ScriptHashes.scripthash(address), List.of(rows));
        }

        private void refuse(LegacyAddress address) {
            refused.add(ScriptHashes.scripthash(address));
        }

        @Override
        public JsonElement electrum(String method, JsonArray params) throws XCloudException {
            readThreads.add(Thread.currentThread());
            XCloudException current = failure;
            if (current != null) {
                throw current;
            }
            if ("blockchain.headers.subscribe".equals(method)) {
                JsonObject header = new JsonObject();
                header.addProperty("height", indexHeight.get());
                return header;
            }
            throw new XCloudException(0, 0, "unexpected call " + method, null);
        }

        @Override
        public List<Reply> electrumBatch(List<Call> calls) throws XCloudException {
            XCloudException current = failure;
            if (current != null) {
                throw current;
            }
            batchCalls.incrementAndGet();
            List<Reply> replies = new ArrayList<>();
            for (Call call : calls) {
                replies.add(oneReply(call));
            }
            return replies;
        }

        private Reply oneReply(Call call) {
            String scripthash = call.params().get(0).getAsString();
            if (refused.contains(scripthash)) {
                return new Reply(null, new XCloudException(-32600, 200, "history too large", null));
            }
            if ("blockchain.scripthash.get_history".equals(call.method())) {
                return new Reply(historyRows(scripthash), null);
            }
            if ("blockchain.scripthash.listunspent".equals(call.method())) {
                return new Reply(unspentRows(scripthash), null);
            }
            return new Reply(null, new XCloudException(0, 0, "unexpected", null));
        }

        private JsonArray historyRows(String scripthash) {
            JsonArray rows = new JsonArray();
            for (TxRef reference : history.getOrDefault(scripthash, List.of())) {
                JsonObject row = new JsonObject();
                row.addProperty("tx_hash", reference.txid());
                row.addProperty("height", reference.height());
                rows.add(row);
            }
            return rows;
        }

        private JsonArray unspentRows(String scripthash) {
            JsonArray rows = new JsonArray();
            for (Utxo utxo : unspents.getOrDefault(scripthash, List.of())) {
                JsonObject row = new JsonObject();
                row.addProperty("tx_hash", utxo.txid());
                row.addProperty("tx_pos", utxo.vout());
                row.addProperty("height", utxo.height());
                row.addProperty("value", utxo.value());
                rows.add(row);
            }
            return rows;
        }

        @Override
        public int blockCount() {
            return tip;
        }

        @Override
        public List<JsonObject> transactions(List<String> txids) {
            fetchCalls.incrementAndGet();
            lastFetched = List.copyOf(txids);
            List<JsonObject> found = new ArrayList<>();
            for (String txid : txids) {
                JsonObject tx = bodies.get(txid);
                if (tx != null) {
                    found.add(tx);
                }
            }
            return found;
        }
    }

    private static final class FakeSink implements HistoryEngine.Sink {
        private final BlockingQueue<List<Transaction>> published = new LinkedBlockingQueue<>();
        private final List<AddressBalance> addresses = new ArrayList<>();
        private final Map<String, Integer> unspentRows = new HashMap<>();
        private final AtomicInteger readyCalls = new AtomicInteger();
        private volatile int tip;

        private FakeSink() {
            addresses.add(new AddressBalance(ADDRESS, null));
        }

        @Override
        public List<AddressBalance> addresses() {
            return addresses;
        }

        @Override
        public void publish(List<Transaction> rows) {
            published.add(rows);
        }

        @Override
        public void onTip(int height) {
            tip = height;
        }

        @Override
        public void applyUnspents(String address, JsonArray rows) {
            unspentRows.put(address, rows.size());
        }

        @Override
        public void onReady() {
            readyCalls.incrementAndGet();
        }

        private int unspentsFor(String address) {
            return unspentRows.getOrDefault(address, -1);
        }

        private List<Transaction> next() throws InterruptedException {
            List<Transaction> rows = published.poll(2, TimeUnit.SECONDS);
            assertNotNull(rows, "no snapshot was published");
            return rows;
        }
    }
}
