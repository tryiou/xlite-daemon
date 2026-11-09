package io.xlite.daemon.app.net.api.http.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.subgraph.orchid.encoders.Hex;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.CoinTickerUtils;
import io.xlite.daemon.app.net.xcloud.Account;
import io.xlite.daemon.app.net.xcloud.ProviderPool;
import io.xlite.daemon.app.net.xcloud.XCloudClient;
import io.xlite.daemon.app.net.xcloud.XCloudException;
import io.xlite.daemon.app.util.UTXO;

import org.bitcoinj.core.Address;
import org.bitcoinj.core.NetworkParameters;
import org.bitcoinj.script.Script;
import org.bitcoinj.script.ScriptBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * The remote provider behind the coin's local RPC surface.
 *
 * <p>Every call goes through the coin's {@link ProviderPool} to the {@link XCloudClient} for its
 * primary provider. There is no second transport and no fallback: a coin whose provider is not
 * ready returns {@code null}, which the existing handlers already read as "not ready". The local
 * RPC contract is unchanged; only the source of the data moved.
 */
public class HTTPClient {

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private final ConcurrentHashMap<CoinTicker, Long> lastFetchTimes = new ConcurrentHashMap<>();

    public HTTPClient() {}

    /** Kept for callers that build one per channel; the pool is owned by the coin. */
    public void close() {
        // The provider pool is CoinInstance-owned and outlives every RPC channel.
    }

    // -- UTXOs -------------------------------------------------------------

    /**
     * Returns all unspent outputs for the given addresses, in the local RPC row shape.
     *
     * @param coinTicker Coin to query
     * @param addresses Addresses to query
     * @return rows, or null when the provider is unavailable
     */
    public JsonArray getUtxosUncached(CoinTicker coinTicker, String[] addresses) {
        UtxoBatch batch = fetchUtxos(coinTicker, addresses);
        return batch == null ? null : renderUtxos(coinTicker, batch.utxos());
    }

    /**
     * Returns the wallet's unspent set, refreshing it from the provider when the cache is stale.
     *
     * @param coinTicker Coin to query
     * @param expiry Time in milliseconds until the fetched set expires
     * @return the local RPC's unspent rows, or null when the provider is unavailable
     */
    public JsonArray getUtxos(CoinTicker coinTicker, int expiry) {
        CoinInstance coin = CoinInstance.getInstance(coinTicker);
        if (coin == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        Long last = lastFetchTimes.get(coinTicker);
        if (last != null && now - last < expiry) {
            return coin.getAllUTXOS();
        }

        if (coin.getAddressKeyPairs().isEmpty()) {
            return coin.getAllUTXOS();
        }

        UtxoBatch batch = fetchWalletUtxos(coin);
        if (batch == null) {
            // An outage must never wipe the wallet's stored rows.
            return null;
        }
        evictOmittedAddresses(coin, batch.addresses());
        lastFetchTimes.put(coinTicker, now);
        coin.processUtxos(batch.utxos());
        return coin.getAllUTXOS();
    }

    /**
     * The wallet's unspent set in two kinds of query: one account answer for the HD wallet, one per
     * imported key.
     *
     * <p>The index expands an xpub itself. Asking per address instead costs one request per address
     * and a large wallet exhausts the provider's rate limit before it finishes, which surfaces as
     * "listunspent not ready" and blocks sending.
     */
    private UtxoBatch fetchWalletUtxos(CoinInstance coin) {
        XCloudClient client = client(coin.getTicker());
        if (client == null || coin.getNetworkParameters() == null) {
            return null;
        }
        String ticker = CoinTickerUtils.tickerToString(coin.getTicker());
        List<XCloudClient.WalletEntry> entries = new ArrayList<>();
        entries.add(
                new XCloudClient.WalletEntry(
                        "xpub",
                        ticker,
                        Account.xpub(coin.getWatchingXpub(), coin.getXpubGap()),
                        0,
                        null,
                        null,
                        false,
                        "always"));
        for (String imported : coin.getImportedAddresses()) {
            entries.add(
                    new XCloudClient.WalletEntry(
                            imported,
                            ticker,
                            Account.address(imported),
                            0,
                            null,
                            null,
                            false,
                            "always"));
        }
        try {
            return trackedBatch(coin, walletUtxos(client, entries));
        } catch (XCloudException | RuntimeException error) {
            logFailure(coin.getTicker(), "wallet", "xpub", error);
            return null;
        }
    }

    /**
     * The rows this wallet can attribute, in the local {@link UTXO} shape.
     *
     * <p>A row whose address is not one this wallet shows is dropped: that is a change-chain output
     * the wallet never displays, not a discrepancy to report.
     */
    private static UtxoBatch trackedBatch(CoinInstance coin, List<XCloudClient.Utxo> rows) {
        Set<String> tracked = new HashSet<>();
        for (var balance : coin.getAddressKeyPairs()) {
            tracked.add(balance.getAddress().toBase58());
        }
        List<UTXO> utxos = new ArrayList<>(rows.size());
        Set<String> returned = new HashSet<>();
        for (XCloudClient.Utxo row : rows) {
            String address = row.address();
            if (address == null || address.isEmpty() || !tracked.contains(address)) {
                continue;
            }
            utxos.add(
                    new UTXO(
                            coin.getTicker(),
                            address,
                            row.txid(),
                            row.vout(),
                            row.height(),
                            row.value()));
            returned.add(address);
        }
        return new UtxoBatch(utxos, returned);
    }

    private UtxoBatch fetchUtxos(CoinTicker coinTicker, String[] addresses) {
        XCloudClient client = client(coinTicker);
        CoinInstance coin = CoinInstance.getInstance(coinTicker);
        if (client == null || coin == null || coin.getNetworkParameters() == null) {
            return null;
        }
        List<XCloudClient.WalletEntry> entries = addressEntries(coinTicker, addresses, coin);
        if (entries == null) {
            return null;
        }
        try {
            return collectAddressUtxos(coinTicker, client.wallet(entries).coins());
        } catch (XCloudException | RuntimeException error) {
            logFailure(coinTicker, "wallet", "addresses", error);
            return null;
        }
    }

    private static List<XCloudClient.WalletEntry> addressEntries(
            CoinTicker coinTicker, String[] addresses, CoinInstance coin) {
        String ticker = CoinTickerUtils.tickerToString(coinTicker);
        List<XCloudClient.WalletEntry> entries = new ArrayList<>();
        for (String address : addresses) {
            if (!isValidAddress(coin, address, coinTicker)) {
                return null;
            }
            entries.add(
                    new XCloudClient.WalletEntry(
                            address,
                            ticker,
                            Account.address(address),
                            0,
                            null,
                            null,
                            false,
                            "always"));
        }
        return entries;
    }

    private static UtxoBatch collectAddressUtxos(
            CoinTicker coinTicker, List<XCloudClient.Coin> answers) throws XCloudException {
        List<UTXO> utxos = new ArrayList<>();
        Set<String> returned = new HashSet<>();
        for (XCloudClient.Coin answer : answers) {
            if (answer.failed()) {
                throw new XCloudException(0, 0, answer.error(), null);
            }
            List<XCloudClient.Utxo> rows = answer.utxos() == null ? List.of() : answer.utxos();
            if (!rows.isEmpty()) {
                returned.add(answer.id());
            }
            for (XCloudClient.Utxo row : rows) {
                utxos.add(
                        new UTXO(
                                coinTicker,
                                answer.id(),
                                row.txid(),
                                row.vout(),
                                row.height(),
                                row.value()));
            }
        }
        return new UtxoBatch(utxos, returned);
    }

    private static List<XCloudClient.Utxo> walletUtxos(
            XCloudClient client, List<XCloudClient.WalletEntry> entries) throws XCloudException {
        List<XCloudClient.Utxo> rows = new ArrayList<>();
        for (XCloudClient.Coin answer : client.wallet(entries).coins()) {
            if (answer.failed()) {
                throw new XCloudException(0, 0, answer.error(), null);
            }
            if (answer.utxos() != null) {
                rows.addAll(answer.utxos());
            }
        }
        return rows;
    }

    private static boolean isValidAddress(
            CoinInstance coin, String address, CoinTicker coinTicker) {
        try {
            Address.fromString(coin.getNetworkParameters(), address);
            return true;
        } catch (RuntimeException error) {
            LOGGER.warning(
                    "[provider] "
                            + CoinTickerUtils.tickerToString(coinTicker)
                            + " cannot parse address "
                            + address
                            + ": "
                            + error.getMessage());
            return false;
        }
    }

    private JsonArray renderUtxos(CoinTicker coinTicker, List<UTXO> utxos) {
        CoinInstance coin = CoinInstance.getInstance(coinTicker);
        NetworkParameters parameters = coin.getNetworkParameters();
        int tip = CoinInstance.getBlockCountByTicker(coinTicker);
        JsonArray rows = new JsonArray();
        for (UTXO utxo : utxos) {
            Script script =
                    ScriptBuilder.createOutputScript(
                            Address.fromString(parameters, utxo.getAddress()));
            JsonObject row = new JsonObject();
            row.addProperty("txid", utxo.getTxid());
            row.addProperty("vout", utxo.getVout());
            row.addProperty("value", utxo.getAmount());
            row.addProperty("spendable", true);
            row.addProperty("address", utxo.getAddress());
            row.addProperty(
                    "scriptPubKey",
                    new String(Hex.encode(script.getProgram()), StandardCharsets.UTF_8));
            int height = utxo.getHeight();
            row.addProperty("confirmations", height == 0 || tip <= 0 ? 0 : tip - height + 1);
            rows.add(row);
        }
        return rows;
    }

    private record UtxoBatch(List<UTXO> utxos, Set<String> addresses) {}

    /**
     * Clears stored UTXO rows for tracked addresses the provider omitted from a successful
     * response.
     *
     * <p>{@code processUtxos} only clears addresses present in the response, so without this an
     * address with no unspent outputs keeps its dead rows forever.
     */
    void evictOmittedAddresses(CoinInstance coinInstance, Set<String> returned) {
        for (var balance : coinInstance.getAddressKeyPairs()) {
            if (returned.contains(balance.getAddress().toBase58())) {
                continue;
            }
            balance.clearUtxos();
            balance.calculateBalance();
        }
    }

    // -- transactions ------------------------------------------------------

    public JsonObject getRawTransaction(CoinTicker coinTicker, String txid, boolean verbose) {
        return transaction(coinTicker, txid, verbose);
    }

    public JsonObject getTransaction(CoinTicker coinTicker, String txid, boolean verbose) {
        return transaction(coinTicker, txid, verbose);
    }

    private JsonObject transaction(CoinTicker coinTicker, String txid, boolean verbose) {
        JsonElement result =
                call(
                        coinTicker,
                        "transaction",
                        client -> {
                            List<JsonObject> transactions = client.transactions(List.of(txid));
                            if (transactions.isEmpty()) {
                                return null;
                            }
                            JsonObject decoded = transactions.get(0);
                            if (verbose) {
                                return decoded;
                            }
                            JsonElement hex = decoded.get("hex");
                            return hex == null || hex.isJsonNull() ? decoded : hex;
                        });
        return result == null ? null : ok(result);
    }

    public JsonObject sendRawTransaction(CoinTicker coinTicker, String rawTx) {
        ProviderPool pool = pool(coinTicker);
        if (pool == null || pool.client() == null) {
            return null;
        }
        try {
            return ok(new JsonPrimitive(pool.broadcast(rawTx)));
        } catch (XCloudException error) {
            LOGGER.warning(
                    "[provider] broadcast failed for "
                            + CoinTickerUtils.tickerToString(coinTicker)
                            + ": "
                            + error.getMessage());
            return error(error.code(), error.getMessage());
        } catch (RuntimeException error) {
            LOGGER.warning(
                    "[provider] broadcast failed for "
                            + CoinTickerUtils.tickerToString(coinTicker)
                            + ": "
                            + error.getMessage());
            return null;
        }
    }

    // -- blocks and mempool ------------------------------------------------

    public JsonObject getBlock(CoinTicker coinTicker, String hash, boolean verbose) {
        JsonElement result =
                call(coinTicker, "getblock", client -> client.block(hash, verbose ? 1 : 0));
        return result == null ? null : ok(result);
    }

    public JsonObject getBlockHash(CoinTicker coinTicker, int height) {
        JsonElement result =
                call(
                        coinTicker,
                        "getblockhash",
                        client -> new JsonPrimitive(client.blockHash(height)));
        return result == null ? null : ok(result);
    }

    public JsonObject getRawMempool(CoinTicker coinTicker, boolean verbose) {
        JsonElement result =
                call(coinTicker, "getrawmempool", client -> client.rawMempool(verbose));
        return result == null ? null : ok(result);
    }

    // -- transport ---------------------------------------------------------

    /** Overridable so a unit test can supply a fake native session. */
    ProviderPool pool(CoinTicker coinTicker) {
        CoinInstance coin = CoinInstance.getInstance(coinTicker);
        return coin == null ? null : coin.getProviderPool();
    }

    /** Overridable so a unit test can supply a fake client directly. */
    XCloudClient client(CoinTicker coinTicker) {
        ProviderPool pool = pool(coinTicker);
        return pool == null ? null : pool.client();
    }

    @FunctionalInterface
    private interface CloudCall {
        JsonElement call(XCloudClient client) throws XCloudException;
    }

    private JsonElement call(CoinTicker coinTicker, String method, CloudCall body) {
        XCloudClient client = client(coinTicker);
        if (client == null) {
            return null;
        }
        try {
            return body.call(client);
        } catch (XCloudException | RuntimeException error) {
            logFailure(coinTicker, method, null, error);
            return null;
        }
    }

    private static void logFailure(
            CoinTicker coinTicker, String method, String address, Exception error) {
        String detail = error.getMessage() == null ? "unavailable" : error.getMessage();
        LOGGER.warning(
                "[provider] "
                        + CoinTickerUtils.tickerToString(coinTicker)
                        + " "
                        + method
                        + (address == null ? "" : " for " + address)
                        + " failed: "
                        + detail);
    }

    private static JsonObject ok(JsonElement result) {
        JsonObject envelope = new JsonObject();
        envelope.add("result", result);
        envelope.add("error", com.google.gson.JsonNull.INSTANCE);
        return envelope;
    }

    private static JsonObject error(int code, String message) {
        JsonObject envelope = new JsonObject();
        envelope.add("result", com.google.gson.JsonNull.INSTANCE);
        JsonObject detail = new JsonObject();
        detail.addProperty("code", code);
        detail.addProperty("message", message == null ? "" : message);
        envelope.add("error", detail);
        return envelope;
    }
}
