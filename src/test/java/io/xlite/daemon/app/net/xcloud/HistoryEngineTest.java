package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.xlite.daemon.app.util.AddressBalance;
import io.xlite.daemon.app.util.Sats;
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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class HistoryEngineTest {

    private static final String XPUB = "xpub-test-account";
    private static final long COIN_FACTOR = 100_000_000L;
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
                "TEST",
                MainNetParams.get(),
                new FakePool(client),
                sink,
                XPUB,
                COIN_FACTOR,
                value -> value);
    }

    @Test
    void initialSyncPublishesRowsTheTipAndTheUnspentSet() throws Exception {
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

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
        assertEquals(List.of(0), client.sinceHeights());
        engine.close();
    }

    @Test
    void theAccountQueryCarriesTheSinkGap() throws Exception {
        sink.gap = 877;
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        assertEquals(877, client.requests.get(0).account().gap());
        engine.close();
    }

    @Test
    void aWiderGapForcesAFullAccountPass() throws Exception {
        sink.gap = 1;
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);
        assertEquals(List.of(0), client.sinceHeights());

        client.clearRequests();
        sink.gap = 881;
        engine.pollNow();
        sink.next();

        assertEquals(List.of(0), client.sinceHeights());
        assertEquals(881, client.requests.get(0).account().gap());
        engine.close();
    }

    @Test
    void aLaterPollAsksFromTheCoveredHeightAndMergesNewRows() throws Exception {
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        client.putAccountHistory(
                row("t1", 10, receive("t1", 4.0)), row("t2", 105, receive("t2", 5.0)));
        client.tip = 105;
        client.tipHash = "hash-105";
        client.indexHeight = 105;
        client.clearRequests();

        engine.pollNow();
        List<Transaction> updated = sink.next();

        assertTrue(updated.stream().anyMatch(row -> "t2".equals(row.getTxid())));
        assertEquals(List.of(101), client.sinceHeights());
        engine.close();
    }

    @Test
    void aMempoolRowIsPublishedAndDroppedWithoutLeavingTheView() throws Exception {
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        client.putAccountHistory(
                row("t1", 10, receive("t1", 4.0)), row("m1", 0, receive("m1", 1.0)));
        engine.pollNow();
        assertTrue(sink.next().stream().anyMatch(row -> "m1".equals(row.getTxid())));

        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        engine.pollNow();
        List<Transaction> afterDrop = sink.next();

        assertFalse(afterDrop.stream().anyMatch(row -> "m1".equals(row.getTxid())));
        engine.close();
    }

    @Test
    void aReorgRescansFromZeroAndReplacesTheRows() throws Exception {
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        client.reorg = true;
        client.clearRequests();
        engine.pollNow();
        awaitRequests(client, 1);
        assertNull(sink.published.poll(200, TimeUnit.MILLISECONDS));

        client.reorg = false;
        client.putAccountHistory(row("t9", 9, receive("t9", 1.5)));
        client.putAccountUtxos(unspent("t9", 0, 9, ADDRESS));
        client.tip = 99;
        client.tipHash = "hash-99";
        client.indexHeight = 99;
        client.clearRequests();

        engine.pollNow();
        List<Transaction> updated = sink.next();

        assertEquals(1, updated.size());
        assertEquals("t9", updated.get(0).getTxid());
        assertEquals(List.of(0), client.sinceHeights());
        engine.close();
    }

    @Test
    void aNewHdAddressJoinsTheAccountView() throws Exception {
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        LegacyAddress added = address(2);
        sink.addresses.add(new AddressBalance(added, null));
        client.putAccountHistory(
                row("t1", 10, receive("t1", 4.0)), row("t2", 105, receive("t2", 5.0, added)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS), unspent("t2", 0, 105, added));
        client.tip = 105;
        client.tipHash = "hash-105";
        client.indexHeight = 105;

        engine.syncAddresses();
        List<Transaction> updated = sink.next();

        assertTrue(updated.stream().anyMatch(row -> "t2".equals(row.getTxid())));
        assertEquals(2, engine.status().addresses());
        assertEquals(1, sink.unspentsFor(added.toBase58()));
        engine.close();
    }

    @Test
    void aNewUnusedHdAddressIsInitializedByTheAccountPass() throws Exception {
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        LegacyAddress added = address(4);
        sink.addresses.add(new AddressBalance(added, null));
        engine.syncAddresses();

        long deadline = System.currentTimeMillis() + 2000;
        while (engine.status().addresses() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        assertEquals(2, engine.status().addresses());
        assertTrue(engine.status().complete(), engine.status().toString());
        engine.close();
    }

    @Test
    void anImportedAddressIsReadAsItsOwnAccount() throws Exception {
        LegacyAddress imported = address(3);
        sink.addresses.add(new AddressBalance(imported, null));
        sink.imported.add(imported.toBase58());

        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));
        client.putHistory(imported.toBase58(), row("t2", 20, receive("t2", 5.0, imported)));
        client.putUtxos(imported.toBase58(), unspent("t2", 0, 20, imported));

        HistoryEngine engine = engine();
        engine.start();
        List<Transaction> published = sink.next();
        assertReady(engine);

        assertEquals(2, published.size());
        assertTrue(published.stream().anyMatch(row -> "t1".equals(row.getTxid())));
        assertTrue(published.stream().anyMatch(row -> "t2".equals(row.getTxid())));
        assertEquals(1, sink.unspentsFor(imported.toBase58()));
        assertEquals(2, engine.status().addresses());
        engine.close();
    }

    @Test
    void aTransactionTouchingNoWalletAddressProducesNoRow() throws Exception {
        client.putAccountHistory(
                row("t1", 10, receive("t1", 4.0)), row("t9", 11, receive("t9", 1.0, address(9))));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        List<Transaction> published = sink.next();
        assertReady(engine);

        assertEquals(1, published.size());
        assertEquals("t1", published.get(0).getTxid());
        engine.close();
    }

    @Test
    void anUnspentOnAnUnwatchedAddressIsNotApplied() throws Exception {
        LegacyAddress other = address(7);
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, other));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        assertEquals(0, sink.unspentsFor(ADDRESS.toBase58()));
        assertEquals(-1, sink.unspentsFor(other.toBase58()));
        engine.close();
    }

    @Test
    void aFirstSyncFailureLeavesTheEngineNotReadyAndARetryCompletesIt() throws Exception {
        client.failure = new XCloudException(0, 0, "Connection refused", null);
        HistoryEngine engine = engine();
        engine.start();
        awaitRequests(client, 1);

        assertFalse(engine.isReady());
        assertTrue(sink.published.isEmpty());

        client.failure = null;
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        engine.pollNow();
        sink.next();
        assertReady(engine);
        engine.close();
    }

    @Test
    void aFailureAfterReadinessKeepsTheLastSnapshot() throws Exception {
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        client.failure = new XCloudException(0, 0, "Connection refused", null);
        engine.pollNow();
        awaitRequests(client, 2);

        assertTrue(engine.isReady());
        assertEquals(1, engine.status().rows());
        assertFalse(engine.status().complete());
        assertTrue(sink.published.isEmpty());
        engine.close();
    }

    @Test
    void aTruncatedResponseDoesNotCommitOrAdvanceCoverage() throws Exception {
        client.putAccountHistory(row("t1", 10, receive("t1", 4.0)));
        client.putAccountUtxos(unspent("t1", 0, 10, ADDRESS));

        HistoryEngine engine = engine();
        engine.start();
        sink.next();
        assertReady(engine);

        client.truncated = true;
        client.putAccountHistory(
                row("t1", 10, receive("t1", 4.0)), row("t2", 105, receive("t2", 5.0)));
        client.clearRequests();
        engine.pollNow();
        awaitRequests(client, 1);
        assertNull(sink.published.poll(200, TimeUnit.MILLISECONDS));
        assertFalse(engine.status().complete());

        client.truncated = false;
        engine.pollNow();
        List<Transaction> updated = sink.next();
        assertTrue(updated.stream().anyMatch(row -> "t2".equals(row.getTxid())));
        engine.close();
    }

    private static void assertReady(HistoryEngine engine) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (!engine.isReady() && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        assertTrue(engine.isReady());
    }

    private static void awaitRequests(FakeClient client, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (client.requests.size() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        assertTrue(
                client.requests.size() >= expected,
                "expected " + expected + " requests, saw " + client.requests.size());
    }

    private static XCloudClient.HistoryRow row(String txid, int height, JsonObject transaction) {
        return new XCloudClient.HistoryRow(txid, height, height <= 0, transaction);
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
        output.addProperty("value", Sats.fromWholeCoins(amount, COIN_FACTOR));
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

    private static XCloudClient.Utxo unspent(
            String txid, int vout, int height, LegacyAddress address) {
        return new XCloudClient.Utxo(txid, vout, height, false, 400_000_000L, address.toBase58());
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
        private final Map<String, List<XCloudClient.Utxo>> utxos = new HashMap<>();
        private final List<XCloudClient.WalletEntry> requests = new ArrayList<>();

        private volatile XCloudException failure;
        private volatile int tip = 100;
        private volatile String tipHash = "hash-100";
        private volatile int indexHeight = 100;
        private volatile boolean truncated;
        private volatile boolean reorg;

        private FakeClient() {
            super("http://127.0.0.1:1", "TEST");
        }

        private void putAccountHistory(XCloudClient.HistoryRow... rows) {
            history.put(XPUB, List.of(rows));
        }

        private void putAccountUtxos(XCloudClient.Utxo... rows) {
            utxos.put(XPUB, List.of(rows));
        }

        private void putHistory(String account, XCloudClient.HistoryRow... rows) {
            history.put(account, List.of(rows));
        }

        private void putUtxos(String account, XCloudClient.Utxo... rows) {
            utxos.put(account, List.of(rows));
        }

        private void clearRequests() {
            requests.clear();
        }

        private List<Integer> sinceHeights() {
            return requests.stream().map(XCloudClient.WalletEntry::sinceHeight).toList();
        }

        @Override
        public Wallet wallet(List<WalletEntry> entries) throws XCloudException {
            requests.addAll(entries);
            XCloudException current = failure;
            if (current != null) {
                throw current;
            }
            List<Coin> coins = new ArrayList<>();
            for (WalletEntry entry : entries) {
                List<HistoryRow> all = history.getOrDefault(entry.account().value(), List.of());
                List<HistoryRow> rows = new ArrayList<>();
                for (HistoryRow row : all) {
                    if (row.mempool() || row.height() >= entry.sinceHeight()) {
                        rows.add(row);
                    }
                }
                List<Utxo> unspents = null;
                if ("always".equals(entry.wantUtxos())
                        || ("auto".equals(entry.wantUtxos())
                                && (entry.sinceHeight() == 0 || !rows.isEmpty()))) {
                    unspents = utxos.getOrDefault(entry.account().value(), List.of());
                }
                coins.add(
                        new Coin(
                                entry.id(),
                                entry.ticker(),
                                tip,
                                tipHash,
                                indexHeight,
                                true,
                                false,
                                indexHeight,
                                reorg,
                                truncated,
                                rows,
                                unspents,
                                null));
            }
            return new Wallet(coins);
        }
    }

    private static final class FakeSink implements HistoryEngine.Sink {
        private final BlockingQueue<List<Transaction>> published = new LinkedBlockingQueue<>();
        private final List<AddressBalance> addresses = new ArrayList<>();
        private final Set<String> imported = new HashSet<>();
        private final Map<String, Integer> unspentRows = new HashMap<>();
        private final AtomicInteger readyCalls = new AtomicInteger();
        private volatile int tip;
        private int gap = 1;

        private FakeSink() {
            addresses.add(new AddressBalance(ADDRESS, null));
        }

        @Override
        public List<AddressBalance> addresses() {
            return addresses;
        }

        @Override
        public Set<String> importedAddresses() {
            return imported;
        }

        @Override
        public int xpubGap() {
            return gap;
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
