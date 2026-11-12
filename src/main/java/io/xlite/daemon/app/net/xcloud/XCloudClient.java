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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HTTP client for one provider endpoint: the chain surface ({@code /xr}) and the index bridge
 * ({@code /xrs/adapter}).
 *
 * <p>The chain surface answers the bare result: blocks, decoded transactions, mempool and broadcast
 * come straight from the coin daemon. The index surface is ElectrumX itself, muxed per coin: a
 * request or a batch is forwarded verbatim and the response is returned as the indexer wrote it,
 * one outcome per item.
 *
 * <p>Every failure is surfaced as {@link XCloudException}. A batch keeps each item's own outcome,
 * because one refused script must not speak for its neighbours.
 */
public class XCloudClient {

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 60_000;

    /**
     * How far the index may trail the chain and still be served.
     *
     * <p>ElectrumX has no sync flag of its own: it reports the height it has indexed, and the chain
     * reports its tip, so the daemon is the only party that can compare them. A block landing while
     * an indexer processes the previous one must not flap a provider out of service, hence the
     * slack.
     */
    public static final int SYNC_LAG_BLOCKS = 6;

    private final String baseUrl;
    private final String ticker;
    private final AtomicLong nextId = new AtomicLong();

    public XCloudClient(String baseUrl, String ticker) {
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.ticker = ticker.toUpperCase(Locale.ROOT);
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String ticker() {
        return ticker;
    }

    /** One ElectrumX request as it crosses the bridge. */
    public record Call(String method, JsonArray params) {}

    /** One item's outcome from a batch: its answer, or the failure that stood in for it. */
    public record Reply(JsonElement value, XCloudException error) {
        public boolean ok() {
            return error == null;
        }
    }

    /** A provider's identity and how far its index has come. */
    public record Ping(
            String ticker, String genesis, int height, int indexHeight, boolean inSync) {}

    /** What a restore scan found: the highest used receive index and the window it derived. */
    public record Used(Integer highestUsedIndex, int derivedCount) {}

    public Ping ping() throws XCloudException {
        List<Reply> replies =
                electrumBatch(
                        List.of(
                                new Call("server.features", new JsonArray()),
                                new Call("blockchain.headers.subscribe", new JsonArray())));
        JsonObject features = objectOf(replies.get(0), "server.features");
        JsonObject header = objectOf(replies.get(1), "blockchain.headers.subscribe");
        int indexHeight = integerOrZero(header, "height");
        int height = blockCount();
        boolean inSync = indexHeight > 0 && height > 0 && indexHeight >= height - SYNC_LAG_BLOCKS;
        return new Ping(
                ticker, stringOrEmpty(features, "genesis_hash"), height, indexHeight, inSync);
    }

    /** Forwards one request to the coin's index and returns its result. */
    public JsonElement electrum(String method, JsonArray params) throws XCloudException {
        Reply reply = electrumBatch(List.of(new Call(method, params))).get(0);
        if (!reply.ok()) {
            throw reply.error();
        }
        return reply.value();
    }

    /**
     * Forwards a batch to the coin's index in one request.
     *
     * <p>The transport failing throws; an item the indexer refused is returned as that item's
     * {@link Reply#error()}, so a caller can answer "this one address" without discarding the rest.
     */
    public List<Reply> electrumBatch(List<Call> calls) throws XCloudException {
        if (calls.isEmpty()) {
            return List.of();
        }
        JsonArray requests = new JsonArray();
        List<Long> ids = new ArrayList<>(calls.size());
        for (Call call : calls) {
            long id = nextId.incrementAndGet();
            ids.add(id);
            requests.add(request(id, call));
        }
        Map<Long, Reply> byId = repliesById(bridge(requests));
        List<Reply> replies = new ArrayList<>(calls.size());
        for (int index = 0; index < calls.size(); index++) {
            replies.add(
                    byId.getOrDefault(
                            ids.get(index),
                            new Reply(
                                    null,
                                    new XCloudException(
                                            0, 0, "the provider omitted a batch item", null))));
        }
        return replies;
    }

    /** Runs the restore scan: the highest used receive index and how many were derived. */
    public Used xpubUsed(String xpub, int gap) throws XCloudException {
        JsonArray params = new JsonArray();
        params.add(xpub);
        params.add(gap);
        JsonObject result =
                objectOf(
                        electrumBatch(List.of(new Call("adapter.xpub_used", params))).get(0),
                        "adapter.xpub_used");
        return new Used(
                integerOrNull(result, "highest_used_index"),
                integerOrZero(result, "derived_count"));
    }

    // -- chain surface -----------------------------------------------------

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

    /**
     * Decoded transaction bodies, in the order they were asked for.
     *
     * <p>One request carries the whole set. A txid the coin daemon cannot answer for comes back as
     * a JSON-RPC error object rather than a body, so it is skipped here and the caller treats a
     * missing body as one it can retry, exactly as it does for a parent it has not fetched yet.
     */
    public List<JsonObject> transactions(List<String> txids) throws XCloudException {
        JsonArray arguments = new JsonArray();
        for (String txid : txids) {
            arguments.add(txid);
        }
        List<JsonObject> transactions = new ArrayList<>();
        for (JsonElement element :
                post("/xr/" + ticker + "/xrgettransactions", arguments).getAsJsonArray()) {
            if (element.isJsonObject() && element.getAsJsonObject().has("txid")) {
                transactions.add(element.getAsJsonObject());
            }
        }
        return transactions;
    }

    public String sendTransaction(String hex) throws XCloudException {
        return post("/xr/" + ticker + "/xrsendtransaction", params(hex)).getAsString();
    }

    // -- transport ---------------------------------------------------------

    /** Posts to the coin's index bridge and returns the JSON-RPC response(s) it wrote. */
    private JsonElement bridge(JsonElement payload) throws XCloudException {
        JsonArray body = new JsonArray();
        body.add(ticker);
        body.add(payload);
        JsonElement response = postRaw("/xrs/adapter", body);
        if (response.isJsonObject() && response.getAsJsonObject().has("code")) {
            // The service-node proxy answers its own failure as {code, error}; the indexer never
            // does, so it is a transport failure, not an index answer.
            String message = stringOrEmpty(response.getAsJsonObject(), "error");
            throw new XCloudException(
                    -32000, 0, message.isEmpty() ? "provider unavailable" : message, null);
        }
        return response;
    }

    private JsonElement post(String path, JsonArray arguments) throws XCloudException {
        return unwrap(postRaw(path, arguments));
    }

    private JsonElement postRaw(String path, JsonElement body) throws XCloudException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(baseUrl + path).toURL().openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            InputStream stream =
                    status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String text = read(stream);
            if (status != HttpURLConnection.HTTP_OK) {
                throw XCloudException.http(status, text, retryAfterSeconds(connection));
            }
            return JsonParser.parseString(text);
        } catch (IOException error) {
            throw new XCloudException(0, 0, error.getMessage(), error);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    /** The server's {@code Retry-After}, in seconds, or 0 when it did not send one. */
    private static long retryAfterSeconds(HttpURLConnection connection) {
        String header = connection.getHeaderField("Retry-After");
        if (header == null) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(header.trim()));
        } catch (NumberFormatException error) {
            // An HTTP-date form is not a number; the caller falls back to its own backoff.
            return 0;
        }
    }

    private static JsonElement unwrap(JsonElement body) throws XCloudException {
        if (!body.isJsonObject()) {
            return body;
        }
        JsonObject envelope = body.getAsJsonObject();
        JsonElement error = envelope.get("error");
        if (error != null && !error.isJsonNull()) {
            throw new XCloudException(errorCode(envelope, error), 200, errorMessage(error), null);
        }
        JsonElement result = envelope.get("result");
        return result == null || result instanceof JsonNull ? envelope : result;
    }

    private static JsonObject request(long id, Call call) {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", id);
        request.addProperty("method", call.method());
        request.add("params", call.params() == null ? new JsonArray() : call.params());
        return request;
    }

    private static Map<Long, Reply> repliesById(JsonElement response) {
        Map<Long, Reply> byId = new HashMap<>();
        if (response.isJsonArray()) {
            for (JsonElement element : response.getAsJsonArray()) {
                addReply(byId, element);
            }
        } else {
            addReply(byId, response);
        }
        return byId;
    }

    private static void addReply(Map<Long, Reply> byId, JsonElement element) {
        if (!element.isJsonObject()) {
            return;
        }
        JsonObject object = element.getAsJsonObject();
        JsonElement id = object.get("id");
        if (id == null || id.isJsonNull() || !id.isJsonPrimitive()) {
            return;
        }
        JsonElement error = object.get("error");
        if (error != null && !error.isJsonNull()) {
            byId.put(
                    id.getAsLong(),
                    new Reply(
                            null,
                            new XCloudException(
                                    errorCode(object, error), 200, errorMessage(error), null)));
            return;
        }
        byId.put(id.getAsLong(), new Reply(object.get("result"), null));
    }

    private static JsonObject objectOf(Reply reply, String method) throws XCloudException {
        if (!reply.ok()) {
            throw reply.error();
        }
        if (reply.value() == null || !reply.value().isJsonObject()) {
            throw new XCloudException(0, 0, method + " returned no object", null);
        }
        return reply.value().getAsJsonObject();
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
