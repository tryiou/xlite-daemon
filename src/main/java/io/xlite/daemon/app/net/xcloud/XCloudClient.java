package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * HTTP client for one provider endpoint: the {@code /xrs} wallet surface and the {@code /xr} chain
 * surface on the same service node.
 *
 * <p>The wallet surface takes one batched request and answers status, self-contained history rows
 * and optional unspents per account. The chain surface answers the bare result. Every failure is
 * surfaced as {@link XCloudException} so the poller and the RPC callers can classify it.
 */
public class XCloudClient {

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 60_000;

    private final String baseUrl;
    private final String ticker;

    public XCloudClient(String baseUrl, String ticker) {
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.ticker = ticker.toUpperCase(Locale.ROOT);
    }

    public String baseUrl() {
        return baseUrl;
    }

    public record Ping(
            String ticker,
            String genesis,
            int height,
            String tipHash,
            int indexHeight,
            boolean inSync) {}

    /**
     * One account in a wallet request.
     *
     * <p>{@code id} is chosen by the caller and echoed by the provider: one request can carry the
     * HD account and every imported address without the provider guessing which is which.
     */
    public record WalletEntry(
            String id,
            String ticker,
            Account account,
            int sinceHeight,
            Integer lastHeight,
            String lastTipHash,
            boolean wantHistory,
            String wantUtxos,
            boolean wantUsed) {

        /** A normal poll: the recovery index is not requested. */
        public WalletEntry(
                String id,
                String ticker,
                Account account,
                int sinceHeight,
                Integer lastHeight,
                String lastTipHash,
                boolean wantHistory,
                String wantUtxos) {
            this(
                    id,
                    ticker,
                    account,
                    sinceHeight,
                    lastHeight,
                    lastTipHash,
                    wantHistory,
                    wantUtxos,
                    false);
        }

        public JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("id", id);
            json.addProperty("ticker", ticker.toUpperCase(Locale.ROOT));
            json.add("account", account.toJson());
            json.addProperty("since_height", sinceHeight);
            if (lastHeight != null) {
                json.addProperty("last_height", lastHeight);
            }
            if (lastTipHash != null) {
                json.addProperty("last_tiphash", lastTipHash);
            }
            json.addProperty("want_history", wantHistory);
            json.addProperty("want_utxos", wantUtxos);
            json.addProperty("want_used", wantUsed);
            return json;
        }
    }

    /**
     * One history row, with the transaction body that produced it.
     *
     * <p>The body is the provider's canonical projection: input value and address, output value and
     * script, fee, block time. The wallet never fetches a transaction or a parent separately.
     */
    public record HistoryRow(String txid, int height, boolean mempool, JsonObject transaction) {}

    /** One unspent output. {@code chain}/{@code index} exist only for an xpub account. */
    public record Utxo(
            String txid,
            int vout,
            int height,
            boolean mempool,
            long value,
            String address,
            Integer chain,
            Integer index) {

        public Utxo(
                String txid, int vout, int height, boolean mempool, long value, String address) {
            this(txid, vout, height, mempool, value, address, null, null);
        }
    }

    /** One account's answer inside a wallet response. */
    public record Coin(
            String id,
            String ticker,
            int height,
            String tipHash,
            int indexHeight,
            boolean inSync,
            boolean initialSync,
            int coveredThrough,
            boolean reorg,
            boolean truncated,
            List<HistoryRow> rows,
            List<Utxo> utxos,
            Integer highestUsedIndex,
            Integer derivedCount,
            String error) {

        /** An answer that did not ask for the recovery index. */
        public Coin(
                String id,
                String ticker,
                int height,
                String tipHash,
                int indexHeight,
                boolean inSync,
                boolean initialSync,
                int coveredThrough,
                boolean reorg,
                boolean truncated,
                List<HistoryRow> rows,
                List<Utxo> utxos,
                String error) {
            this(
                    id,
                    ticker,
                    height,
                    tipHash,
                    indexHeight,
                    inSync,
                    initialSync,
                    coveredThrough,
                    reorg,
                    truncated,
                    rows,
                    utxos,
                    null,
                    null,
                    error);
        }

        public Coin {
            rows = List.copyOf(rows);
            utxos = utxos == null ? null : List.copyOf(utxos);
        }

        public boolean failed() {
            return error != null;
        }
    }

    public record Wallet(List<Coin> coins) {
        public Wallet {
            coins = List.copyOf(coins);
        }
    }

    public Ping ping() throws XCloudException {
        JsonObject result = post("/xrs/ping", params(ticker)).getAsJsonObject();
        // in_sync is part of the /xrs/ping contract. A provider that does not report
        // it cannot be proven to be synced, so it is not used.
        JsonElement sync = result.get("in_sync");
        boolean inSync = sync != null && !sync.isJsonNull() && sync.getAsBoolean();
        return new Ping(
                result.get("ticker").getAsString(),
                result.get("genesis").getAsString(),
                result.get("height").getAsInt(),
                stringOrEmpty(result, "tiphash"),
                result.get("index_height").getAsInt(),
                inSync);
    }

    public Wallet wallet(List<WalletEntry> entries) throws XCloudException {
        JsonObject request = new JsonObject();
        JsonArray coins = new JsonArray();
        for (WalletEntry entry : entries) {
            coins.add(entry.toJson());
        }
        request.add("coins", coins);
        JsonObject result = post("/xrs/wallet", params(request)).getAsJsonObject();
        List<Coin> answers = new ArrayList<>();
        for (JsonElement element : result.getAsJsonArray("coins")) {
            answers.add(parseCoin(element.getAsJsonObject()));
        }
        return new Wallet(answers);
    }

    public int blockCount() throws XCloudException {
        return post("/xr/" + ticker + "/xrgetblockcount", new JsonArray()).getAsInt();
    }

    public String blockHash(int height) throws XCloudException {
        return post("/xr/" + ticker + "/xrgetblockhash", params(height)).getAsString();
    }

    public JsonElement block(String hash, int verbosity) throws XCloudException {
        return post("/xr/" + ticker + "/xrgetblock", params(hash, verbosity));
    }

    public JsonElement rawMempool(boolean verbose) throws XCloudException {
        return post("/xr/" + ticker + "/xrgetrawmempool", params(verbose));
    }

    public List<JsonObject> transactions(List<String> txids) throws XCloudException {
        JsonArray arguments = new JsonArray();
        for (String txid : txids) {
            arguments.add(txid);
        }
        List<JsonObject> transactions = new ArrayList<>();
        for (JsonElement element :
                post("/xr/" + ticker + "/xrgettransactions", arguments).getAsJsonArray()) {
            transactions.add(element.getAsJsonObject());
        }
        return transactions;
    }

    public String sendTransaction(String hex) throws XCloudException {
        return post("/xr/" + ticker + "/xrsendtransaction", params(hex)).getAsString();
    }

    private static Coin parseCoin(JsonObject coin) {
        List<HistoryRow> rows = new ArrayList<>();
        JsonElement rowsElement = coin.get("rows");
        if (rowsElement != null && rowsElement.isJsonArray()) {
            for (JsonElement element : rowsElement.getAsJsonArray()) {
                JsonObject row = element.getAsJsonObject();
                rows.add(
                        new HistoryRow(
                                row.get("txid").getAsString(),
                                row.get("height").getAsInt(),
                                row.get("mempool").getAsBoolean(),
                                row));
            }
        }
        List<Utxo> utxos = null;
        JsonElement utxosElement = coin.get("utxos");
        if (utxosElement != null && utxosElement.isJsonArray()) {
            utxos = new ArrayList<>();
            for (JsonElement element : utxosElement.getAsJsonArray()) {
                utxos.add(parseUtxo(element.getAsJsonObject()));
            }
        }
        return new Coin(
                stringOrEmpty(coin, "id"),
                stringOrEmpty(coin, "ticker"),
                integerOrZero(coin, "height"),
                stringOrNull(coin, "tiphash"),
                integerOrZero(coin, "index_height"),
                booleanOrFalse(coin, "in_sync"),
                booleanOrFalse(coin, "initial_sync"),
                integerOrZero(coin, "covered_through"),
                booleanOrFalse(coin, "reorg"),
                booleanOrFalse(coin, "truncated"),
                rows,
                utxos,
                integerOrNull(coin, "highest_used_index"),
                integerOrNull(coin, "derived_count"),
                stringOrNull(coin, "error"));
    }

    private static Utxo parseUtxo(JsonObject utxo) {
        return new Utxo(
                utxo.get("txid").getAsString(),
                utxo.get("vout").getAsInt(),
                utxo.get("height").getAsInt(),
                utxo.get("mempool").getAsBoolean(),
                utxo.get("value").getAsLong(),
                stringOrEmpty(utxo, "address"),
                integerOrNull(utxo, "chain"),
                integerOrNull(utxo, "index"));
    }

    private JsonElement post(String path, JsonArray arguments) throws XCloudException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(baseUrl + path).toURL().openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(arguments.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            InputStream stream =
                    status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String body = read(stream);
            if (status != HttpURLConnection.HTTP_OK) {
                throw XCloudException.http(status, body);
            }
            return unwrap(body);
        } catch (IOException error) {
            throw new XCloudException(0, 0, error.getMessage(), error);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static JsonElement unwrap(String body) throws XCloudException {
        JsonElement parsed = JsonParser.parseString(body);
        if (!parsed.isJsonObject()) {
            return parsed;
        }
        JsonObject envelope = parsed.getAsJsonObject();
        JsonElement error = envelope.get("error");
        if (error != null && !error.isJsonNull()) {
            throw new XCloudException(errorCode(envelope, error), 200, errorMessage(error), null);
        }
        JsonElement result = envelope.get("result");
        return result == null || result instanceof JsonNull ? envelope : result;
    }

    private static int errorCode(JsonObject envelope, JsonElement error) {
        JsonElement code = envelope.get("code");
        if (code == null && error.isJsonObject()) {
            code = error.getAsJsonObject().get("code");
        }
        return code != null && code.isJsonPrimitive() ? code.getAsInt() : 0;
    }

    private static String errorMessage(JsonElement error) {
        if (error.isJsonPrimitive()) {
            return error.getAsString();
        }
        if (error.isJsonObject() && error.getAsJsonObject().has("message")) {
            return error.getAsJsonObject().get("message").getAsString();
        }
        return error.toString();
    }

    private static String read(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        try (InputStream in = stream) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static JsonArray params(Object... values) {
        JsonArray array = new JsonArray();
        for (Object value : values) {
            if (value instanceof JsonElement element) {
                array.add(element);
            } else if (value instanceof Number number) {
                array.add(number);
            } else if (value instanceof Boolean bool) {
                array.add(bool);
            } else {
                array.add(String.valueOf(value));
            }
        }
        return array;
    }

    private static Integer integerOrNull(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value == null || value.isJsonNull() ? null : value.getAsInt();
    }

    private static int integerOrZero(JsonObject object, String name) {
        Integer value = integerOrNull(object, name);
        return value == null ? 0 : value;
    }

    private static boolean booleanOrFalse(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value != null && !value.isJsonNull() && value.getAsBoolean();
    }

    private static String stringOrEmpty(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static String stringOrNull(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    private static String trimTrailingSlash(String value) {
        String text = value.trim();
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }
}
