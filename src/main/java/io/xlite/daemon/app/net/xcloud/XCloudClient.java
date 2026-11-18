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
public class XCloudClient implements ChainClient {

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 60_000;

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

    @Override
    public String describe() {
        return baseUrl;
    }

    @Override
    public Ping ping() throws XCloudException {
        List<Reply> replies =
                electrumBatch(
                        List.of(
                                new Call("server.features", new JsonArray()),
                                new Call("blockchain.headers.subscribe", new JsonArray())));
        JsonObject features = AdapterEnvelope.objectOf(replies.get(0), "server.features");
        JsonObject header =
                AdapterEnvelope.objectOf(replies.get(1), "blockchain.headers.subscribe");
        int indexHeight = AdapterEnvelope.integerOrZero(header, "height");
        int height = blockCount();
        boolean inSync = indexHeight > 0 && height > 0 && indexHeight >= height - SYNC_LAG_BLOCKS;
        return new Ping(
                ticker,
                AdapterEnvelope.stringOrEmpty(features, "genesis_hash"),
                height,
                indexHeight,
                inSync);
    }

    @Override
    public JsonElement electrum(String method, JsonArray params) throws XCloudException {
        Reply reply = electrumBatch(List.of(new Call(method, params))).get(0);
        if (!reply.ok()) {
            throw reply.error();
        }
        return reply.value();
    }

    @Override
    public List<Reply> electrumBatch(List<Call> calls) throws XCloudException {
        if (calls.isEmpty()) {
            return List.of();
        }
        JsonArray requests = new JsonArray();
        List<Long> ids = new ArrayList<>(calls.size());
        for (Call call : calls) {
            long id = nextId.incrementAndGet();
            ids.add(id);
            requests.add(AdapterEnvelope.request(id, call));
        }
        Map<Long, Reply> byId = AdapterEnvelope.repliesById(bridge(requests));
        List<Reply> replies = new ArrayList<>(calls.size());
        for (int index = 0; index < calls.size(); index++) {
            replies.add(
                    byId.getOrDefault(
                            ids.get(index), Reply.failure(0, "the provider omitted a batch item")));
        }
        return replies;
    }

    @Override
    public Used xpubUsed(String xpub, int gap) throws XCloudException {
        JsonArray params = new JsonArray();
        params.add(xpub);
        params.add(gap);
        JsonObject result =
                AdapterEnvelope.objectOf(
                        electrumBatch(List.of(new Call("adapter.xpub_used", params))).get(0),
                        "adapter.xpub_used");
        return new Used(
                AdapterEnvelope.integerOrNull(result, "highest_used_index"),
                AdapterEnvelope.integerOrZero(result, "derived_count"));
    }

    // -- chain surface -----------------------------------------------------

    @Override
    public int blockCount() throws XCloudException {
        return post("/xr/" + ticker + "/xrgetblockcount", new JsonArray()).getAsInt();
    }

    @Override
    public String blockHash(int height) throws XCloudException {
        return post("/xr/" + ticker + "/xrgetblockhash", params(height)).getAsString();
    }

    @Override
    public JsonElement block(String hash, int verbosity) throws XCloudException {
        return post("/xr/" + ticker + "/xrgetblock", params(hash, verbosity));
    }

    @Override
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
    @Override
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

    @Override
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
        if (AdapterEnvelope.isProviderFailure(response)) {
            throw new XCloudException(
                    -32000, 0, AdapterEnvelope.providerFailureMessage(response), null);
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
            throw AdapterEnvelope.envelopeFailure(envelope, error);
        }
        JsonElement result = envelope.get("result");
        return result == null || result instanceof JsonNull ? envelope : result;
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

    private static String read(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        try (InputStream in = stream) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String trimTrailingSlash(String value) {
        String text = value.trim();
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }
}
