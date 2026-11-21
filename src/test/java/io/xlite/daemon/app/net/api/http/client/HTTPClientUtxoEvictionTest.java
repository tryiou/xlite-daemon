package io.xlite.daemon.app.net.api.http.client;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.xcloud.ChainReader;
import io.xlite.daemon.app.net.xcloud.ScriptHashes;
import io.xlite.daemon.app.net.xcloud.XCloudClient;
import io.xlite.daemon.app.net.xcloud.XCloudException;
import io.xlite.daemon.app.util.AddressBalance;
import io.xlite.daemon.app.util.ConfigHelper;
import io.xlite.daemon.app.util.UTXO;

import org.bitcoinj.core.Address;
import org.bitcoinj.core.ECKey;
import org.bitcoinj.core.LegacyAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Eviction of index-omitted addresses from the UTXO view.
 *
 * <p>{@code processUtxos} only clears addresses present in a response, so an address the index
 * reports as holding nothing must be evicted explicitly. Without that a spent output keeps showing
 * live-looking confirmations forever. A whole-call failure must instead keep the stored rows: an
 * outage must never wipe the wallet.
 */
public class HTTPClientUtxoEvictionTest {

    // Checksum-valid BIP39 test vector; only used to derive wallet addresses.
    private static final String MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"
                    + " abandon about";
    private static final String PASSWORD = "eviction-test-password";
    private static final String TX_A =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String TX_B =
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final long ROW_VALUE = 1000599;

    @TempDir Path tempDir;

    private CoinInstance coin;
    private String addrA;
    private String addrB;
    private FakeXCloudClient api;

    /** One provider client: unspent rows per script hash, no network. */
    static final class FakeXCloudClient extends XCloudClient {
        final Map<String, List<Row>> rows = new LinkedHashMap<>();
        boolean failing;
        final AtomicInteger batches = new AtomicInteger();

        FakeXCloudClient() {
            super("http://127.0.0.1:1", "TEST");
        }

        @Override
        public List<Reply> electrumBatch(List<Call> calls) throws XCloudException {
            if (failing) {
                throw new XCloudException(0, 0, "provider down", null);
            }
            batches.incrementAndGet();
            List<Reply> replies = new ArrayList<>();
            for (Call call : calls) {
                String scripthash = call.params().get(0).getAsString();
                JsonArray answer = new JsonArray();
                for (Row row : rows.getOrDefault(scripthash, List.of())) {
                    JsonObject entry = new JsonObject();
                    entry.addProperty("tx_hash", row.txid());
                    entry.addProperty("tx_pos", row.vout());
                    entry.addProperty("height", 100);
                    entry.addProperty("value", row.value());
                    answer.add(entry);
                }
                replies.add(new Reply(answer, null));
            }
            return replies;
        }
    }

    record Row(String txid, int vout, long value) {}

    static final class FakeHttpClient extends HTTPClient {
        private final FakeXCloudClient client;

        FakeHttpClient(FakeXCloudClient client) {
            this.client = client;
        }

        @Override
        ChainReader reader(CoinTicker ticker) {
            return new ChainReader() {
                @Override
                public <T> T read(Operation<T> operation) throws XCloudException {
                    return operation.run(client);
                }

                @Override
                public boolean hasServing() {
                    return true;
                }
            };
        }
    }

    @BeforeEach
    void setup() {
        ConfigHelper.setConfigDir(tempDir.toString());
        CoinInstance.getCoinInstances().clear();
        CoinInstance.setAddressDiscoveryEnabled(false);
        installCoinConfig();
        coin = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        assertNotNull(coin, "the blocknet wallet is available");
        coin.getConfigHelper().setAddressCount(2);
        startWallet(coin);
        List<AddressBalance> pairs = coin.getAddressKeyPairs();
        assertTrue(pairs.size() >= 2, "two addresses are needed to tell them apart");
        addrA = pairs.get(0).getAddress().toBase58();
        addrB = pairs.get(1).getAddress().toBase58();
        assertNotEquals(addrA, addrB, "the fixture's two addresses are distinct");
        api = new FakeXCloudClient();
    }

    private void installCoinConfig() {
        Map<String, io.xlite.daemon.app.coinconfig.CoinConfig> cfgs = new LinkedHashMap<>();
        Map<String, String> block = new LinkedHashMap<>();
        block.put("AddressPrefix", "26");
        block.put("ScriptPrefix", "28");
        block.put("SecretPrefix", "154");
        block.put("COIN", "100000000");
        block.put("FeePerByte", "20");
        block.put("MinTxFee", "10000");
        block.put("Port", "41414");
        block.put("DustAmount", "0");
        block.put("TxVersion", "1");
        block.put("CreateTxMethod", "BTC");
        block.put("Title", "Blocknet");
        cfgs.put(
                "BLOCK",
                new io.xlite.daemon.app.coinconfig.CoinConfig(
                        "BLOCK", "Blocknet", "blocknet--v4.2.0", block));
        if (!io.xlite.daemon.app.coinconfig.CoinConfigRegistry.isLoaded()) {
            io.xlite.daemon.app.coinconfig.CoinConfigRegistry.loadForTest(cfgs);
        }
    }

    private static void startWallet(CoinInstance coin) {
        char[] password = PASSWORD.toCharArray();
        try {
            assertNull(coin.init(password, MNEMONIC, false), "the fixture wallet initialises");
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    @AfterEach
    void teardown() {
        coin.deinit();
        CoinInstance.getCoinInstances().clear();
    }

    /** Publish the unspent rows for one address, keyed by that address's script hash. */
    private void setRows(String address, String txid, int vout) {
        List<Row> entries = new ArrayList<>();
        if (txid != null) {
            entries.add(new Row(txid, vout, ROW_VALUE));
        }
        api.rows.put(scripthash(address), entries);
    }

    private String scripthash(String address) {
        Address parsed = Address.fromString(coin.getNetworkParameters(), address);
        return ScriptHashes.scripthash(parsed);
    }

    private static double balanceOf(CoinInstance c, String addr) {
        AddressBalance balance = c.getAddressBalance(addr);
        assertNotNull(balance, "the address is known to the wallet");
        return balance.getBalanceProp();
    }

    private static List<String> txidsOf(CoinInstance c, String addr) {
        AddressBalance balance = c.getAddressBalance(addr);
        List<String> out = new ArrayList<>();
        if (balance != null) {
            for (UTXO utxo : balance.getUtxos()) {
                out.add(utxo.getTxid());
            }
        }
        return out;
    }

    @Test
    void omittedAddressRowsAreEvictedOnNextFetch() {
        FakeHttpClient client = new FakeHttpClient(api);
        setRows(addrA, TX_A, 0);
        setRows(addrB, TX_B, 0);
        assertNotNull(client.getUtxos(CoinTicker.BLOCKNET, 0), "the first fetch must succeed");
        assertEquals(List.of(TX_A), txidsOf(coin, addrA), "the first address keeps its row");
        assertEquals(List.of(TX_B), txidsOf(coin, addrB), "the second address keeps its row");

        setRows(addrB, null, 0);
        assertNotNull(client.getUtxos(CoinTicker.BLOCKNET, 0), "the second fetch must succeed");
        assertEquals(
                List.of(TX_A), txidsOf(coin, addrA), "an address still in the reply keeps its row");
        assertTrue(
                txidsOf(coin, addrB).isEmpty(),
                "index-omitted address kept stale rows: " + txidsOf(coin, addrB));
    }

    @Test
    void omittedAddressBalanceFallsToZeroOnNextFetch() {
        FakeHttpClient client = new FakeHttpClient(api);
        setRows(addrA, TX_A, 0);
        setRows(addrB, TX_B, 0);
        assertNotNull(client.getUtxos(CoinTicker.BLOCKNET, 0), "the first fetch must succeed");
        assertEquals(0.01000599, balanceOf(coin, addrA), 1e-9, "balance before the eviction fetch");

        setRows(addrB, null, 0);
        assertNotNull(client.getUtxos(CoinTicker.BLOCKNET, 0), "the second fetch must succeed");
        assertEquals(
                0.01000599, balanceOf(coin, addrA), 1e-9, "the served address keeps its balance");
        assertEquals(0.0, balanceOf(coin, addrB), 1e-9, "the omitted address owes nothing");
    }

    @Test
    void theWholeWalletIsOneIndexBatch() {
        FakeHttpClient client = new FakeHttpClient(api);
        setRows(addrA, TX_A, 0);
        setRows(addrB, TX_B, 0);

        assertNotNull(client.getUtxos(CoinTicker.BLOCKNET, 0), "one batch carries the whole set");

        assertEquals(1, api.batches.get(), "one batch carries the whole address set");
        assertEquals(List.of(TX_A), txidsOf(coin, addrA), "the first address's row");
        assertEquals(List.of(TX_B), txidsOf(coin, addrB), "the second address's row");
    }

    @Test
    void anImportedAddressIsPartOfTheSameBatch() {
        FakeHttpClient client = new FakeHttpClient(api);
        ECKey key = new ECKey();
        String imported = LegacyAddress.fromKey(coin.getNetworkParameters(), key).toBase58();
        coin.importPrivateKey(key.getPrivateKeyEncoded(coin.getNetworkParameters()).toBase58());
        setRows(addrA, TX_A, 0);
        setRows(imported, TX_B, 0);

        assertNotNull(client.getUtxos(CoinTicker.BLOCKNET, 0), "an imported address is fetched");

        assertEquals(1, api.batches.get(), "the imported address shares the batch");
        assertEquals(List.of(TX_B), txidsOf(coin, imported), "and its row is applied");
    }

    @Test
    void wholeCallFailureKeepsStoredRows() {
        FakeHttpClient client = new FakeHttpClient(api);
        setRows(addrA, TX_A, 0);
        assertNotNull(client.getUtxos(CoinTicker.BLOCKNET, 0), "the first fetch must succeed");
        api.failing = true;
        assertNull(
                client.getUtxos(CoinTicker.BLOCKNET, 0),
                "a failed batch yields no rows rather than a partial set");
        assertEquals(List.of(TX_A), txidsOf(coin, addrA), "the stored row survives the failure");
    }

    @Test
    void spentMarkedRowsSurviveEviction() {
        FakeHttpClient client = new FakeHttpClient(api);
        setRows(addrA, TX_A, 0);
        setRows(addrB, TX_B, 0);
        assertNotNull(client.getUtxos(CoinTicker.BLOCKNET, 0), "the first fetch must succeed");
        for (UTXO utxo : coin.getAddressBalance(addrB).getUtxos()) {
            utxo.setSpent(true);
        }
        setRows(addrB, null, 0);
        assertNotNull(client.getUtxos(CoinTicker.BLOCKNET, 0), "the eviction fetch must succeed");
        assertEquals(
                1, coin.getAddressBalance(addrB).getSpentUtxos().size(), "the spent row is kept");
        assertTrue(txidsOf(coin, addrB).isEmpty(), "and it is not counted as unspent any more");
    }

    @Test
    void unspentRowsCarryTheIdentityFields() {
        FakeHttpClient client = new FakeHttpClient(api);
        setRows(addrA, TX_A, 1);
        JsonArray rows = client.getUtxosUncached(CoinTicker.BLOCKNET, new String[] {addrA});
        assertNotNull(rows, "an uncached read must return a reply");
        assertEquals(1, rows.size(), "one row was published");
        JsonObject row = rows.get(0).getAsJsonObject();
        assertEquals(TX_A, row.get("txid").getAsString(), "txid");
        assertEquals(1, row.get("vout").getAsInt(), "vout");
        assertEquals(addrA, row.get("address").getAsString(), "address");
    }

    @Test
    void unspentRowsCarryTheRpcSurfaceFields() {
        FakeHttpClient client = new FakeHttpClient(api);
        setRows(addrA, TX_A, 1);
        JsonArray rows = client.getUtxosUncached(CoinTicker.BLOCKNET, new String[] {addrA});
        assertNotNull(rows, "an uncached read must return a reply");
        JsonObject row = rows.get(0).getAsJsonObject();
        assertEquals(0.01000599, row.get("value").getAsDouble(), 1e-9, "value in whole coins");
        assertTrue(row.get("spendable").getAsBoolean(), "a row the index returned is spendable");
        assertTrue(row.has("scriptPubKey"), "scriptPubKey");
        assertTrue(row.has("confirmations"), "confirmations");
    }
}
