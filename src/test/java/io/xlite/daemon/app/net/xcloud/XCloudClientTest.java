package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
                "/xrs/wallet",
                "{\"result\":{\"coins\":[{\"id\":\"a\",\"ticker\":\"BLOCK\","
                        + "\"height\":500,\"tiphash\":\"tip-hash\",\"index_height\":498,"
                        + "\"in_sync\":true,\"initial_sync\":false,\"covered_through\":498,"
                        + "\"reorg\":false,\"truncated\":false,"
                        + "\"rows\":[{\"txid\":\"aa\",\"height\":490,\"mempool\":false,"
                        + "\"fees\":100,\"blocktime\":1,\"blockhash\":\"b\",\"confirmations\":2,"
                        + "\"vin\":[{\"txid\":\"p\",\"vout\":0,\"value\":1000,"
                        + "\"addresses\":[\"D-address\"],\"scriptPubKey\":"
                        + "{\"addresses\":[\"D-address\"],\"hex\":\"\"}}],"
                        + "\"vout\":[{\"n\":0,\"value\":900,\"scriptPubKey\":"
                        + "{\"addresses\":[\"D-address\"],\"hex\":\"76a9\"}}]},"
                        + "{\"txid\":\"cc\",\"height\":0,\"mempool\":true,"
                        + "\"fees\":0,\"blocktime\":0,\"blockhash\":\"\",\"confirmations\":0,"
                        + "\"vin\":[],\"vout\":[]}],"
                        + "\"utxos\":[{\"txid\":\"aa\",\"vout\":1,\"height\":400,"
                        + "\"mempool\":false,\"value\":12345,\"address\":\"D-address\"},"
                        + "{\"txid\":\"bb\",\"vout\":0,\"height\":0,\"mempool\":true,"
                        + "\"value\":7,\"address\":\"D-address\"}]}]},\"error\":null}");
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
    void walletParsesCoinsRowsAndUtxos() throws Exception {
        XCloudClient.Wallet wallet = client.wallet(List.of(entry("a", 0)));

        XCloudClient.Coin coin = wallet.coins().get(0);
        assertEquals("a", coin.id());
        assertEquals(500, coin.height());
        assertEquals(498, coin.indexHeight());
        assertEquals(498, coin.coveredThrough());
        assertFalse(coin.reorg());
        assertFalse(coin.truncated());
        assertEquals(2, coin.rows().size());
        assertEquals("aa", coin.rows().get(0).txid());
        assertFalse(coin.rows().get(0).mempool());
        assertEquals(
                1000,
                coin.rows()
                        .get(0)
                        .transaction()
                        .getAsJsonArray("vin")
                        .get(0)
                        .getAsJsonObject()
                        .get("value")
                        .getAsInt());
        assertEquals(
                900,
                coin.rows()
                        .get(0)
                        .transaction()
                        .getAsJsonArray("vout")
                        .get(0)
                        .getAsJsonObject()
                        .get("value")
                        .getAsInt());
        assertTrue(coin.rows().get(1).mempool());
        assertEquals(12_345L, coin.utxos().get(0).value());
        assertEquals(1, coin.utxos().get(0).vout());
        assertTrue(coin.utxos().get(1).mempool());
    }

    @Test
    void walletSendsTheAccountWindowAndCursor() throws Exception {
        client.wallet(List.of(entry("a", 490, 877)));

        JsonArray sent = JsonParser.parseString(provider.bodies().get(0)).getAsJsonArray();
        JsonArray coins = sent.get(0).getAsJsonObject().getAsJsonArray("coins");
        assertEquals(1, coins.size());
        assertEquals("a", coins.get(0).getAsJsonObject().get("id").getAsString());
        assertEquals("BLOCK", coins.get(0).getAsJsonObject().get("ticker").getAsString());
        assertEquals(
                877,
                coins.get(0).getAsJsonObject().getAsJsonObject("account").get("gap").getAsInt());
        assertEquals(490, coins.get(0).getAsJsonObject().get("since_height").getAsInt());
        assertEquals(500, coins.get(0).getAsJsonObject().get("last_height").getAsInt());
        assertEquals("tip-hash", coins.get(0).getAsJsonObject().get("last_tiphash").getAsString());
        assertEquals("auto", coins.get(0).getAsJsonObject().get("want_utxos").getAsString());
    }

    @Test
    void aWalletEntryErrorIsParsed() throws Exception {
        provider.respond(
                "/xrs/wallet",
                "{\"result\":{\"coins\":[{\"id\":\"a\",\"ticker\":\"BLOCK\","
                        + "\"error\":\"upstream down\"}]},\"error\":null}");

        XCloudClient.Coin coin = client.wallet(List.of(entry("a", 0))).coins().get(0);

        assertTrue(coin.failed());
        assertEquals("upstream down", coin.error());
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

    private static XCloudClient.WalletEntry entry(String id, int since) {
        return entry(id, since, null);
    }

    private static XCloudClient.WalletEntry entry(String id, int since, Integer gap) {
        Account account =
                gap == null ? Account.address("D-address") : Account.xpub("xpub-test", gap);
        return new XCloudClient.WalletEntry(
                id, "BLOCK", account, since, since == 0 ? null : 500, "tip-hash", true, "auto");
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
