package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.xlite.daemon.app.util.AddressBalance;
import io.xlite.daemon.app.util.history.Transaction;

import org.bitcoinj.core.LegacyAddress;
import org.bitcoinj.core.Utils;
import org.bitcoinj.params.MainNetParams;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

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
        return new HistoryEngine(
                "TEST", MainNetParams.get(), new FakePool(client), sink, Function.identity());
    }

    @Test
    void initialSyncPublishesRowsTheTipAndTheUnspentSet() throws Exception {
        client.putHistory(ADDRESS, new XCloudClient.HistoryRow("t1", 10, false));
        client.putHeight(ADDRESS, 100);
        client.putTransaction("t1", receive("t1", 4.0));
        client.putUtxos(ADDRESS, unspent("t1", 0, 10, 400_000_000L));

        HistoryEngine engine = engine();
        engine.start();

        List<Transaction> published = sink.next();
        assertReady(engine);
        assertEquals(1, published.size());
        assertEquals("t1", published.get(0).getTxid());
        assertEquals(4.0, published.get(0).getValue());
        assertEquals(10, published.get(0).getBlockheight());
        assertEquals(100, sink.tip);
        assertEquals(1, sink.unspentsFor(ADDRESS.toBase58()));
        assertEquals(List.of(0), client.historySince);
        engine.close();
    }

    @Test
    void aLaterPollAsksFromTheCoveredHeightAndMergesNewRows() throws Exception {
        client.putHistory(ADDRESS, new XCloudClient.HistoryRow("t1", 10, false));
        client.putHeight(ADDRESS, 100);
        client.putTransaction("t1", receive("t1", 4.0));
        client.putUtxos(ADDRESS, unspent("t1", 0, 10, 400_000_000L));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        client.putHistory(
                ADDRESS,
                new XCloudClient.HistoryRow("t1", 10, false),
                new XCloudClient.HistoryRow("t2", 105, false));
        client.putHeight(ADDRESS, 105);
        client.putTransaction("t2", receive("t2", 5.0));
        client.tip = 105;
        client.tipHash = "hash-105";
        client.historySince.clear();

        engine.pollNow();
        awaitBlockCount(client, 2);
        List<Transaction> updated = sink.next();

        assertTrue(updated.stream().anyMatch(row -> "t2".equals(row.getTxid())));
        assertEquals(List.of(101), client.historySince);
        engine.close();
    }

    @Test
    void aMempoolOnlyChangeRefreshesUnspentsWithoutAdvancingCoverage() throws Exception {
        client.putHistory(ADDRESS, new XCloudClient.HistoryRow("t1", 10, false));
        client.putHeight(ADDRESS, 100);
        client.putTransaction("t1", receive("t1", 4.0));
        client.putUtxos(ADDRESS, unspent("t1", 0, 10, 400_000_000L));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        client.putHistory(
                ADDRESS,
                new XCloudClient.HistoryRow("t1", 10, false),
                new XCloudClient.HistoryRow("mempool", 0, true));
        client.putHeight(ADDRESS, 120);
        client.putTransaction("mempool", receive("mempool", 1.0));
        client.putUtxos(ADDRESS, unspent("t1", 0, 10, 400_000_000L));
        engine.pollNow();
        awaitBlockCount(client, 2);
        sink.next();

        client.historySince.clear();
        engine.pollNow();
        awaitBlockCount(client, 3);

        assertEquals(List.of(101), client.historySince);
        engine.close();
    }

    @Test
    void aReorgRefetchesEveryAddressFromZero() throws Exception {
        client.putHistory(ADDRESS, new XCloudClient.HistoryRow("t1", 10, false));
        client.putHeight(ADDRESS, 100);
        client.putTransaction("t1", receive("t1", 4.0));
        client.putUtxos(ADDRESS, unspent("t1", 0, 10, 400_000_000L));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        client.putHistory(ADDRESS, new XCloudClient.HistoryRow("t9", 9, false));
        client.putHeight(ADDRESS, 99);
        client.putTransaction("t9", receive("t9", 1.5));
        client.putUtxos(ADDRESS, unspent("t9", 0, 9, 150_000_000L));
        client.tip = 99;
        client.tipHash = "hash-99";
        client.historySince.clear();

        engine.pollNow();
        awaitBlockCount(client, 2);
        List<Transaction> updated = sink.next();

        assertEquals(1, updated.size());
        assertEquals("t9", updated.get(0).getTxid());
        assertEquals(List.of(0), client.historySince);
        engine.close();
    }

    @Test
    void aNewAddressIsPickedUpBySyncAddresses() throws Exception {
        client.putHistory(ADDRESS, new XCloudClient.HistoryRow("t1", 10, false));
        client.putHeight(ADDRESS, 100);
        client.putTransaction("t1", receive("t1", 4.0));
        client.putUtxos(ADDRESS, unspent("t1", 0, 10, 400_000_000L));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        LegacyAddress added = address(2);
        sink.addresses.add(new AddressBalance(added, null));
        client.putHistory(added, new XCloudClient.HistoryRow("t2", 20, false));
        client.putHeight(added, 100);
        client.putTransaction("t2", receive("t2", 5.0, added));
        client.putUtxos(
                added, new XCloudClient.Utxo("t2", 0, 20, false, 500_000_000L, added.toBase58()));

        engine.syncAddresses();
        awaitBlockCount(client, 2);
        List<Transaction> updated = sink.next();

        assertTrue(updated.stream().anyMatch(row -> "t2".equals(row.getTxid())));
        assertEquals(2, engine.status().addresses());
        engine.close();
    }

    @Test
    void aFirstSyncFailureLeavesTheEngineNotReadyAndARetryCompletesIt() throws Exception {
        client.failure = new XCloudException(0, 0, "Connection refused", null);
        HistoryEngine engine = engine();
        engine.start();
        awaitBlockCount(client, 1);

        assertFalse(engine.isReady());
        assertTrue(sink.published.isEmpty());

        client.failure = null;
        client.putHistory(ADDRESS, new XCloudClient.HistoryRow("t1", 10, false));
        client.putHeight(ADDRESS, 100);
        client.putTransaction("t1", receive("t1", 4.0));
        client.putUtxos(ADDRESS, unspent("t1", 0, 10, 400_000_000L));

        engine.pollNow();
        sink.next();
        assertReady(engine);
        engine.close();
    }

    @Test
    void aFailureAfterReadinessKeepsTheLastSnapshot() throws Exception {
        client.putHistory(ADDRESS, new XCloudClient.HistoryRow("t1", 10, false));
        client.putHeight(ADDRESS, 100);
        client.putTransaction("t1", receive("t1", 4.0));
        client.putUtxos(ADDRESS, unspent("t1", 0, 10, 400_000_000L));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        client.failure = new XCloudException(0, 0, "Connection refused", null);
        engine.pollNow();
        awaitBlockCount(client, 2);

        assertTrue(engine.isReady());
        assertEquals(1, engine.status().rows());
        assertTrue(sink.published.isEmpty());
        engine.close();
    }

    /** The worker publishes and then marks ready; wait for the mark instead of racing it. */
    private static void assertReady(HistoryEngine engine) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (!engine.isReady() && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        assertTrue(engine.isReady());
    }

    private static void awaitBlockCount(FakeClient client, int expected)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (client.blockCountCalls.get() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        assertTrue(
                client.blockCountCalls.get() >= expected,
                "expected " + expected + " polls, saw " + client.blockCountCalls.get());
    }

    private static JsonObject receive(String txid, double amount) {
        return receive(txid, amount, ADDRESS);
    }

    private static JsonObject receive(String txid, double amount, LegacyAddress address) {
        JsonObject script = new JsonObject();
        script.addProperty("type", "pubkeyhash");
        script.addProperty("hex", scriptHex(address));
        script.addProperty("address", address.toBase58());
        JsonObject output = new JsonObject();
        output.addProperty("value", amount);
        output.addProperty("n", 0);
        output.add("scriptPubKey", script);
        JsonArray vout = new JsonArray();
        vout.add(output);
        JsonObject tx = new JsonObject();
        tx.addProperty("txid", txid);
        tx.add("vin", new JsonArray());
        tx.add("vout", vout);
        tx.addProperty("blockhash", "b".repeat(64));
        tx.addProperty("blocktime", 1000);
        tx.addProperty("confirmations", 5);
        return tx;
    }

    private static XCloudClient.Utxo unspent(String txid, int vout, int height, long value) {
        return new XCloudClient.Utxo(txid, vout, height, false, value, ADDRESS.toBase58());
    }

    private static LegacyAddress address(int tag) {
        byte[] hash = new byte[20];
        hash[0] = (byte) tag;
        return LegacyAddress.fromPubKeyHash(MainNetParams.get(), hash);
    }

    private static String scriptHex() {
        return scriptHex(ADDRESS);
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

        private FakePool(XCloudClient client) {
            super("TEST");
            this.client = client;
        }

        @Override
        public XCloudClient client() {
            return client;
        }

        @Override
        public void setListener(Listener listener) {}
    }

    private static final class FakeClient extends XCloudClient {
        private final Map<String, List<XCloudClient.HistoryRow>> history = new HashMap<>();
        private final Map<String, Integer> heights = new HashMap<>();
        private final Map<String, List<XCloudClient.Utxo>> utxos = new HashMap<>();
        private final Map<String, JsonObject> transactions = new LinkedHashMap<>();
        private final List<Integer> historySince = new ArrayList<>();
        private final AtomicInteger blockCountCalls = new AtomicInteger();

        private volatile XCloudException failure;
        private volatile int tip = 100;
        private volatile String tipHash = "hash-100";

        private FakeClient() {
            super("http://127.0.0.1:1", "TEST");
        }

        private void putHistory(LegacyAddress address, XCloudClient.HistoryRow... rows) {
            history.put(address.toBase58(), List.of(rows));
        }

        private void putHeight(LegacyAddress address, int height) {
            heights.put(address.toBase58(), height);
        }

        private void putTransaction(String txid, JsonObject transaction) {
            transactions.put(txid, transaction);
        }

        private void putUtxos(LegacyAddress address, XCloudClient.Utxo... rows) {
            utxos.put(address.toBase58(), List.of(rows));
        }

        private void maybeFail() throws XCloudException {
            XCloudException current = failure;
            if (current != null) {
                throw current;
            }
        }

        @Override
        public int blockCount() throws XCloudException {
            blockCountCalls.incrementAndGet();
            maybeFail();
            return tip;
        }

        @Override
        public String blockHash(int height) throws XCloudException {
            maybeFail();
            return height == tip ? tipHash : "hash-" + height;
        }

        @Override
        public XCloudClient.History history(Account account, int sinceHeight)
                throws XCloudException {
            maybeFail();
            historySince.add(sinceHeight);
            List<XCloudClient.HistoryRow> returned = new ArrayList<>();
            for (XCloudClient.HistoryRow row : history.getOrDefault(account.value(), List.of())) {
                if (row.mempool() || row.height() >= sinceHeight) {
                    returned.add(row);
                }
            }
            return new History(returned, heights.getOrDefault(account.value(), tip));
        }

        @Override
        public List<XCloudClient.Utxo> utxos(Account account) throws XCloudException {
            maybeFail();
            return utxos.getOrDefault(account.value(), List.of());
        }

        @Override
        public List<JsonObject> transactions(List<String> txids) throws XCloudException {
            maybeFail();
            List<JsonObject> returned = new ArrayList<>();
            for (String txid : txids) {
                JsonObject transaction = transactions.get(txid);
                if (transaction != null) {
                    returned.add(transaction);
                }
            }
            return returned;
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
            for (AddressBalance balance : addresses) {
                if (balance.getAddress().toBase58().equals(address)) {
                    balance.replaceUnspents(List.of());
                }
            }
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
