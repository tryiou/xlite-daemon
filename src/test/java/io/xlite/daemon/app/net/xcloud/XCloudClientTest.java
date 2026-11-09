package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

class XCloudClientTest {

    private FakeProvider provider;
    private XCloudClient client;

    @BeforeEach
    void start() throws IOException {
        provider = new FakeProvider();
        provider.respond(
                "/xrs/ping",
                "{\"result\":{\"ticker\":\"BLOCK\",\"genesis\":\"genesis-hash\","
                        + "\"height\":500,\"tiphash\":\"tip-hash\",\"index_height\":498,"
                        + "\"in_sync\":true},\"error\":null}");
        provider.respond(
                "/xrs/gethistory",
                "{\"result\":{\"rows\":[{\"txid\":\"aa\",\"height\":490,\"mempool\":false},"
                    + "{\"txid\":\"cc\",\"height\":0,\"mempool\":true}],\"height\":498},\"error\":null}");
        provider.respond(
                "/xrs/getutxos",
                "{\"result\":{\"utxos\":["
                        + "{\"txid\":\"aa\",\"vout\":1,\"height\":400,\"mempool\":false,"
                        + "\"value\":12345,\"address\":\"D-address\"},"
                        + "{\"txid\":\"bb\",\"vout\":0,\"height\":0,\"mempool\":true,"
                        + "\"value\":7,\"address\":\"D-address\"}]},\"error\":null}");
        provider.respond("/xr/BLOCK/xrgetblockcount", "42");
        provider.respond("/xr/BLOCK/xrgetblockhash", "\"hash\"");
        provider.respond("/xr/BLOCK/xrgetblock", "{\"hash\":\"block-hash\"}");
        provider.respond("/xr/BLOCK/xrgetrawmempool", "[\"aa\"]");
        provider.respond("/xr/BLOCK/xrgettransactions", "[{\"txid\":\"bb\"}]");
        provider.respond("/xr/BLOCK/xrsendtransaction", "\"txid\"");
        client = new XCloudClient("http://127.0.0.1:" + provider.port() + "/", "block");
    }

    @AfterEach
    void stop() {
        provider.close();
    }

    @Test
    void pingParsesIdentity() throws Exception {
        XCloudClient.Ping ping = client.ping();

        assertEquals("BLOCK", ping.ticker());
        assertEquals("genesis-hash", ping.genesis());
        assertEquals(500, ping.height());
        assertEquals("tip-hash", ping.tipHash());
        assertEquals(498, ping.indexHeight());
        assertTrue(ping.inSync());
        assertEquals(List.of("[\"BLOCK\"]"), provider.bodies());
    }

    @Test
    void pingWithoutSyncStateIsNotSynced() throws Exception {
        provider.respond(
                "/xrs/ping",
                "{\"result\":{\"ticker\":\"BLOCK\",\"genesis\":\"genesis-hash\","
                        + "\"height\":500,\"tiphash\":\"tip-hash\",\"index_height\":498},"
                        + "\"error\":null}");

        assertFalse(client.ping().inSync());
    }

    @Test
    void historyParsesRowsAndAccount() throws Exception {
        XCloudClient.History history = client.history(Account.xpub("xpub-test"), 490);

        assertEquals(498, history.height());
        assertEquals(2, history.rows().size());
        assertEquals("aa", history.rows().get(0).txid());
        assertFalse(history.rows().get(0).mempool());
        assertTrue(history.rows().get(1).mempool());

        JsonArray sent = JsonParser.parseString(provider.bodies().get(0)).getAsJsonArray();
        assertEquals("BLOCK", sent.get(0).getAsString());
        assertEquals("xpub", sent.get(1).getAsJsonObject().get("type").getAsString());
        assertEquals(490, sent.get(2).getAsInt());
    }

    @Test
    void utxosParseIntegerSatoshi() throws Exception {
        List<XCloudClient.Utxo> utxos = client.utxos(Account.address("D-address"));

        assertEquals(2, utxos.size());
        assertEquals(12_345L, utxos.get(0).value());
        assertEquals(1, utxos.get(0).vout());
        assertFalse(utxos.get(0).mempool());
        assertTrue(utxos.get(1).mempool());
    }

    @Test
    void utxosCarryDerivationCoordinates() throws Exception {
        provider.respond(
                "/xrs/getutxos",
                "{\"result\":{\"utxos\":[{\"txid\":\"aa\",\"vout\":0,\"height\":10,"
                        + "\"mempool\":false,\"value\":1,\"address\":\"D\","
                        + "\"chain\":0,\"index\":7}]},\"error\":null}");

        XCloudClient.Utxo utxo = client.utxos(Account.xpub("xpub-test")).get(0);

        assertEquals(0, utxo.chain());
        assertEquals(7, utxo.index());
    }

    @Test
    void addressUtxosHaveNoDerivationCoordinates() throws Exception {
        XCloudClient.Utxo utxo = client.utxos(Account.address("D-address")).get(0);

        assertNull(utxo.chain());
        assertNull(utxo.index());
    }

    @Test
    void anXpubGapIsSentWithTheAccount() throws Exception {
        client.utxos(Account.xpub("xpub-test", 877));

        JsonArray sent = JsonParser.parseString(provider.bodies().get(0)).getAsJsonArray();
        assertEquals(877, sent.get(1).getAsJsonObject().get("gap").getAsInt());
    }

    @Test
    void anAccountWithoutAGapSendsNone() throws Exception {
        client.utxos(Account.address("D-address"));

        JsonArray sent = JsonParser.parseString(provider.bodies().get(0)).getAsJsonArray();
        assertFalse(sent.get(1).getAsJsonObject().has("gap"));
    }

    @Test
    void chainCallsUseBareResults() throws Exception {
        assertEquals(42, client.blockCount());
        assertEquals("hash", client.blockHash(7));
        assertEquals("bb", client.transactions(List.of("bb")).get(0).get("txid").getAsString());
        assertEquals("txid", client.sendTransaction("00"));
    }

    @Test
    void blockAndMempoolReadTheChainSurface() throws Exception {
        assertEquals(
                "block-hash",
                client.block("block-hash", 1).getAsJsonObject().get("hash").getAsString());
        assertTrue(client.rawMempool(false).isJsonArray());
    }

    @Test
    void errorEnvelopeBecomesException() {
        provider.fail();

        XCloudException error = assertThrows(XCloudException.class, () -> client.ping());

        assertEquals(-32000, error.code());
        assertEquals("upstream down", error.getMessage());
    }

    /** Minimal HTTP/1.1 provider: one request per connection, canned JSON per path. */
    private static final class FakeProvider {

        private static final byte[] HEADER_END = {'\r', '\n', '\r', '\n'};

        private final ServerSocket socket;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Map<String, String> responses = new ConcurrentHashMap<>();
        private final List<String> bodies = new CopyOnWriteArrayList<>();
        private volatile boolean fail;

        FakeProvider() throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            executor.submit(this::serve);
        }

        int port() {
            return socket.getLocalPort();
        }

        void respond(String path, String body) {
            responses.put(path, body);
        }

        void fail() {
            fail = true;
        }

        List<String> bodies() {
            return bodies;
        }

        void close() {
            executor.shutdownNow();
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing the listener is the shutdown signal
            }
        }

        private void serve() {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    handle(client);
                } catch (IOException stopped) {
                    return;
                }
            }
        }

        private void handle(Socket client) throws IOException {
            Request request = read(client.getInputStream());
            bodies.add(request.body());
            String body =
                    fail
                            ? "{\"result\":null,\"error\":{\"code\":-32000,\"message\":\"upstream"
                                    + " down\"}}"
                            : responses.getOrDefault(
                                    request.path(), "{\"result\":null,\"error\":\"no route\"}");
            write(client.getOutputStream(), body);
        }

        private static Request read(InputStream in) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            while (!endsWithHeader(head)) {
                int next = in.read();
                if (next < 0) {
                    throw new EOFException("connection closed before headers");
                }
                head.write(next);
            }
            String[] lines = head.toString(StandardCharsets.US_ASCII).split("\r\n");
            String path = lines[0].split(" ")[1];
            int length = contentLength(lines);
            return new Request(path, new String(in.readNBytes(length), StandardCharsets.UTF_8));
        }

        private static boolean endsWithHeader(ByteArrayOutputStream head) {
            byte[] bytes = head.toByteArray();
            if (bytes.length < HEADER_END.length) {
                return false;
            }
            for (int index = 0; index < HEADER_END.length; index++) {
                if (bytes[bytes.length - HEADER_END.length + index] != HEADER_END[index]) {
                    return false;
                }
            }
            return true;
        }

        private static int contentLength(String[] lines) {
            for (String line : lines) {
                if (line.regionMatches(true, 0, "Content-Length:", 0, "Content-Length:".length())) {
                    return Integer.parseInt(line.substring("Content-Length:".length()).trim());
                }
            }
            return 0;
        }

        private static void write(OutputStream out, String body) throws IOException {
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            String headers =
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                            + "Content-Length: "
                            + payload.length
                            + "\r\nConnection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(payload);
            out.flush();
        }

        private record Request(String path, String body) {}
    }
}
