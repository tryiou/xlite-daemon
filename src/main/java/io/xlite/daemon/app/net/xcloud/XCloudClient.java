package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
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
 * HTTP client for one provider endpoint: the {@code /xrs} index surface and the {@code /xr} chain
 * surface on the same service node.
 *
 * <p>Both surfaces take a JSON array of parameters as the request body. The index surface answers
 * the xCloud {@code {result, error}} envelope; the chain surface answers the bare result. Every
 * failure is surfaced as {@link XCloudException} so the probe and the engine can classify it.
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

    public record Ping(
            String ticker,
            String genesis,
            int height,
            String tipHash,
            int indexHeight,
            boolean inSync) {}

    public record HistoryRow(String txid, int height, boolean mempool) {}

    public record History(List<HistoryRow> rows, int height) {
        public History {
            rows = List.copyOf(rows);
        }
    }

    /**
     * One unspent output.
     *
     * <p>{@code chain} and {@code index} are the derivation coordinates the index reports for an
     * xpub account: 0 is the receive chain, 1 the change chain. They are null for an address
     * account, which the index does not expand.
     */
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

    public History history(Account account, int sinceHeight) throws XCloudException {
        JsonObject result =
                post("/xrs/gethistory", params(ticker, account.toJson(), sinceHeight))
                        .getAsJsonObject();
        List<HistoryRow> rows = new ArrayList<>();
        for (JsonElement element : result.getAsJsonArray("rows")) {
            JsonObject row = element.getAsJsonObject();
            rows.add(
                    new HistoryRow(
                            row.get("txid").getAsString(),
                            row.get("height").getAsInt(),
                            row.get("mempool").getAsBoolean()));
        }
        return new History(rows, result.get("height").getAsInt());
    }

    public List<Utxo> utxos(Account account) throws XCloudException {
        JsonObject result =
                post("/xrs/getutxos", params(ticker, account.toJson())).getAsJsonObject();
        List<Utxo> utxos = new ArrayList<>();
        for (JsonElement element : result.getAsJsonArray("utxos")) {
            utxos.add(parseUtxo(element.getAsJsonObject()));
        }
        return utxos;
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

    private Utxo parseUtxo(JsonObject utxo) {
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
        return result == null ? envelope : result;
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

    private static String stringOrEmpty(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static String trimTrailingSlash(String value) {
        String text = value.trim();
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }
}
