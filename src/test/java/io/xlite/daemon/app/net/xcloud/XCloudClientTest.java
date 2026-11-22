package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The transport: one POST to the bridge carries a whole batch, one POST to {@code /xr} carries a
 * chain call, and each batch item keeps its own outcome.
 */
class XCloudClientTest {

    private FakeProvider provider;
    private XCloudClient client;

    @BeforeEach
    void start() throws IOException {
        provider = new FakeProvider();
        client = new XCloudClient("http://127.0.0.1:" + provider.port() + "/", "block");
    }

    @AfterEach
    void stop() {
        provider.close();
    }

    @Test
    void pingReadsTheGenesisFromFeaturesAndTheTipFromTheChain() throws Exception {
        provider.bridge(
                "[{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"genesis_hash\":\"genesis-hash\"}},"
                    + "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"height\":498,\"hex\":\"00\"}}]");
        provider.get("/xr/BLOCK/xrgetblockcount", "500");

        ChainClient.Ping ping = client.ping();

        assertEquals("BLOCK", ping.ticker(), "the ping names the coin");
        assertEquals("genesis-hash", ping.genesis(), "genesis comes from server.features");
        assertEquals(500, ping.height(), "the height comes from the chain call");
        assertEquals(498, ping.indexHeight(), "the index height comes from the adapter");
        assertTrue(ping.inSync(), "a two-block lag is in sync");
    }

    @Test
    void anIndexFurtherBehindThanTheLagIsNotInSync() throws Exception {
        provider.bridge(
                "[{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"genesis_hash\":\"genesis-hash\"}},"
                    + "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"height\":900,\"hex\":\"00\"}}]");
        provider.get("/xr/BLOCK/xrgetblockcount", "1000");

        assertFalse(client.ping().inSync(), "a hundred-block lag is out of sync");
    }

    @Test
    void aBatchKeepsEachItemsOwnOutcome() throws Exception {
        provider.bridge(
                "[{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":[{\"tx_hash\":\"aa\",\"height\":1}]},"
                        + "{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":"
                        + "{\"code\":-32600,\"message\":\"history too large\"}}]");

        List<ChainClient.Reply> replies =
                client.electrumBatch(
                        List.of(
                                new ChainClient.Call(
                                        "blockchain.scripthash.get_history", args("aa")),
                                new ChainClient.Call(
                                        "blockchain.scripthash.get_history", args("bb"))));

        assertTrue(replies.get(0).ok(), "the answered item succeeded");
        assertEquals(1, replies.get(0).value().getAsJsonArray().size(), "and carries its result");
        assertFalse(replies.get(1).ok(), "the refused item failed");
        assertEquals(-32600, replies.get(1).error().code(), "with its own error code");
    }

    @Test
    void aProxyFailureIsATransportFailureNotAnItemAnswer() {
        provider.bridge("{\"code\":1031,\"error\":\"Unsupported call adapter\"}");

        XCloudException error =
                assertThrows(
                        XCloudException.class,
                        () ->
                                client.electrumBatch(
                                        List.of(
                                                new ChainClient.Call(
                                                        "server.ping", new JsonArray()))));
        assertTrue(
                error.getMessage().contains("Unsupported call"),
                "the proxy's own message is carried, got: " + error.getMessage());
    }

    @Test
    void theBridgeCarriesTheTickerAndTheEnvelope() throws Exception {
        provider.bridge("[{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":null}]");

        client.electrum("server.ping", new JsonArray());

        assertEquals(
                "BLOCK", provider.bridgeBody().get(0).getAsString(), "the ticker leads the body");
        assertTrue(provider.bridgeBody().get(1).isJsonArray(), "and the envelope follows it");
    }

    @Test
    void xpubUsedReadsThePinnedResult() throws Exception {
        provider.bridge(
                "[{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":"
                        + "{\"highest_used_index\":3,\"derived_count\":1000}}]");

        ChainClient.Used used = client.xpubUsed("xpub-test", 1000);

        assertEquals(3, used.highestUsedIndex(), "the highest used index is read");
        assertEquals(1000, used.derivedCount(), "the derived count is read");
    }

    @Test
    void transactionsSkipAnItemTheDaemonCouldNotDecode() throws Exception {
        provider.get(
                "/xr/BLOCK/xrgettransactions",
                "[{\"txid\":\"aa\"},{\"error\":{\"code\":-5,\"message\":\"No such\"}}]");

        List<JsonObject> found = client.transactions(List.of("aa", "bb"));

        assertEquals(1, found.size(), "the undecodable item is skipped");
        assertEquals("aa", found.get(0).get("txid").getAsString(), "the decodable one is returned");
    }

    @Test
    void aChainErrorIsSurfacedAsAnException() {
        provider.get("/xr/BLOCK/xrgetblockcount", "{\"error\":{\"code\":-1,\"message\":\"nope\"}}");

        XCloudException error = assertThrows(XCloudException.class, () -> client.blockCount());
        assertEquals(-1, error.code(), "the chain's own error code is carried");
    }

    private static JsonArray args(String value) {
        JsonArray array = new JsonArray();
        array.add(value);
        return array;
    }

    /** A one-endpoint HTTP server that answers the routes this test declares. */
    private static final class FakeProvider implements AutoCloseable {
        private final ServerSocket server;
        private final ExecutorService threads = Executors.newCachedThreadPool();
        private volatile String bridgeResponse = "[]";
        private volatile String blockCount = "0";
        private volatile String transactions = "[]";
        private volatile JsonArray lastBridgeBody;
        private final List<String> received = new CopyOnWriteArrayList<>();

        private FakeProvider() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            threads.execute(this::serve);
        }

        private int port() {
            return server.getLocalPort();
        }

        private void bridge(String body) {
            this.bridgeResponse = body;
        }

        private void get(String path, String body) {
            if (path.endsWith("xrgetblockcount")) {
                blockCount = body;
            } else if (path.endsWith("xrgettransactions")) {
                transactions = body;
            }
            received.add(path);
        }

        private JsonArray bridgeBody() {
            return lastBridgeBody;
        }

        private void serve() {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    handle(socket);
                } catch (IOException error) {
                    return;
                }
            }
        }

        private void handle(Socket socket) throws IOException {
            String request = readRequest(socket.getInputStream());
            String requestLine = request.lines().findFirst().orElse("");
            String[] parts = requestLine.split(" ", 3);
            String path = parts.length > 1 ? parts[1] : "";
            String body = "";
            int split = request.indexOf("\r\n\r\n");
            if (split >= 0) {
                body = request.substring(split + 4);
            }
            if (path.endsWith("/xrs/adapter")) {
                lastBridgeBody = com.google.gson.JsonParser.parseString(body).getAsJsonArray();
            }
            String response =
                    path.endsWith("/xrs/adapter")
                            ? bridgeResponse
                            : path.endsWith("xrgetblockcount")
                                    ? blockCount
                                    : path.endsWith("xrgettransactions") ? transactions : "null";
            write(socket.getOutputStream(), response);
        }

        private static String readRequest(InputStream in) throws IOException {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            while (true) {
                int read = in.read(chunk);
                if (read <= 0) {
                    break;
                }
                buffer.write(chunk, 0, read);
                String text = buffer.toString(StandardCharsets.UTF_8);
                int headerEnd = text.indexOf("\r\n\r\n");
                if (headerEnd >= 0) {
                    int length = contentLength(text);
                    if (text.length() - (headerEnd + 4) >= length) {
                        break;
                    }
                }
            }
            return buffer.toString(StandardCharsets.UTF_8);
        }

        private static int contentLength(String request) {
            for (String line : request.lines().toList()) {
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    return Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                }
            }
            return 0;
        }

        private static void write(OutputStream out, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                                    + bytes.length
                                    + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.UTF_8));
            out.write(bytes);
            out.flush();
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException ignored) {
                // The helper socket may already be closed; that is not a test failure.
            }
            threads.shutdownNow();
        }
    }
}
