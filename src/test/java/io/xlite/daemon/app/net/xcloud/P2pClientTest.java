package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;
import io.xlite.daemon.app.net.xrouter.XRouterCommands;
import io.xlite.daemon.app.net.xrouter.XRouterException;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Every wallet read reaches the service node over its own XRouter connection.
 *
 * <p>The chain commands are the node's native calls and the index is its {@code adapter} plugin, so
 * each method maps to exactly one command carrying exactly the parameters the node's reader
 * expects. This pins that mapping without a socket.
 */
class P2pClientTest {

    /** Records each exchange and answers it from a canned payload. */
    private static final class FakeCommands implements XRouterCommands {
        private final List<String> calls = new ArrayList<>();
        private final List<List<?>> arguments = new ArrayList<>();
        private final List<String> currencies = new ArrayList<>();
        private String payload = "1";
        private XRouterException failure;

        void answer(String value) {
            payload = value;
        }

        void failWith(String message) {
            failure = new XRouterException(message);
        }

        private String record(String call, String currency, List<?> params)
                throws XRouterException {
            calls.add(call);
            currencies.add(currency);
            arguments.add(params);
            if (failure != null) {
                throw failure;
            }
            return payload;
        }

        @Override
        public String getBlockCount(BlocknetPeer peer, String currency) throws XRouterException {
            return record("xrGetBlockCount", currency, List.of());
        }

        @Override
        public String getBlockHash(BlocknetPeer peer, String currency, String blockIndex)
                throws XRouterException {
            return record("xrGetBlockHash", currency, List.of(blockIndex));
        }

        @Override
        public String getBlock(BlocknetPeer peer, String currency, String blockHash, int verbosity)
                throws XRouterException {
            return record("xrGetBlock", currency, List.of(blockHash, String.valueOf(verbosity)));
        }

        @Override
        public String getTransaction(BlocknetPeer peer, String currency, String txid)
                throws XRouterException {
            return record("xrGetTransaction", currency, List.of(txid));
        }

        @Override
        public String getRawMempool(BlocknetPeer peer, String currency, boolean verbose)
                throws XRouterException {
            return record("xrGetRawMempool", currency, List.of(String.valueOf(verbose)));
        }

        @Override
        public String getTransactions(BlocknetPeer peer, String currency, List<String> txids)
                throws XRouterException {
            return record("xrGetTransactions", currency, txids);
        }

        @Override
        public String sendTransaction(BlocknetPeer peer, String currency, String rawTransaction)
                throws XRouterException {
            return record("xrSendTransaction", currency, List.of(rawTransaction));
        }

        @Override
        public String service(BlocknetPeer peer, String command, List<?> params)
                throws XRouterException {
            return record("adapter", command, params);
        }
    }

    private static BlocknetPeer peer() {
        return org.mockito.Mockito.mock(BlocknetPeer.class);
    }

    private static P2pClient client(FakeCommands commands, BlocknetPeer peer) {
        return new P2pClient("BLOCK", () -> peer, () -> commands);
    }

    @Test
    void theBlockCountIsTheNodesOwnChainCall() throws Exception {
        FakeCommands commands = new FakeCommands();
        commands.answer("4868485");

        assertEquals(
                "4868485", String.valueOf(client(commands, peer()).blockCount()), "block count");
        assertEquals(List.of("xrGetBlockCount"), commands.calls, "one chain call");
        assertEquals(List.of("BLOCK"), commands.currencies, "for the wallet's own coin");
    }

    @Test
    void theBlockHashIsTheNodesOwnChainCall() throws Exception {
        FakeCommands commands = new FakeCommands();
        commands.answer("00000000000000000062c1e3d3e0b0");

        String hash = client(commands, peer()).blockHash(0);

        assertEquals("00000000000000000062c1e3d3e0b0", hash, "the hash the node answered");
        assertEquals(List.of("xrGetBlockHash"), commands.calls, "one chain call");
        assertEquals(List.of("0"), commands.arguments.get(0), "the height as a string");
    }

    @Test
    void aBlockCarriesTheVerbosityTheCallerAskedFor() throws Exception {
        FakeCommands commands = new FakeCommands();
        commands.answer("{\"hash\":\"aa\"}");

        JsonElement block = client(commands, peer()).block("aa", 0);

        assertEquals("xrGetBlock", commands.calls.get(0), "the chain call");
        assertEquals(List.of("aa", "0"), commands.arguments.get(0), "hash and verbosity");
        assertEquals(
                "aa", block.getAsJsonObject().get("hash").getAsString(), "the body is returned");
    }

    @Test
    void theMempoolCarriesTheVerboseFlag() throws Exception {
        FakeCommands commands = new FakeCommands();
        commands.answer("{}");

        client(commands, peer()).rawMempool(true);

        assertEquals(List.of("xrGetRawMempool"), commands.calls, "one chain call");
        assertEquals(List.of("true"), commands.arguments.get(0), "the verbose flag as a string");
    }

    @Test
    void aTransactionSetIsOneCallAndKeepsTheBodiesWithATxid() throws Exception {
        FakeCommands commands = new FakeCommands();
        commands.answer("[{\"txid\":\"aa\"},{\"error\":\"no such\"},{\"txid\":\"bb\"}]");

        List<JsonObject> bodies = client(commands, peer()).transactions(List.of("aa", "cc", "bb"));

        assertEquals(List.of("xrGetTransactions"), commands.calls, "one call for the whole set");
        assertEquals(
                List.of("aa", "cc", "bb"), commands.arguments.get(0), "the txids as asked for");
        assertEquals(2, bodies.size(), "the error entry is not a body");
        assertEquals("aa", bodies.get(0).get("txid").getAsString(), "the first body");
        assertEquals("bb", bodies.get(1).get("txid").getAsString(), "the second body");
    }

    @Test
    void aBroadcastSendsTheRawTransaction() throws Exception {
        FakeCommands commands = new FakeCommands();
        commands.answer("txid");

        assertEquals("txid", client(commands, peer()).sendTransaction("0100"), "the node's answer");

        assertEquals(List.of("xrSendTransaction"), commands.calls, "one chain call");
        assertEquals(List.of("0100"), commands.arguments.get(0), "the raw transaction");
    }

    @Test
    void anIndexRequestIsOneAdapterServiceCallCarryingTheTickerAndThePayload() throws Exception {
        FakeCommands commands = new FakeCommands();
        commands.answer("[{\"id\":1,\"result\":[\"row\"]}]");
        JsonArray params = new JsonArray();
        params.add("hash");
        List<ChainClient.Call> calls =
                List.of(new ChainClient.Call("blockchain.scripthash.listunspent", params));

        List<ChainClient.Reply> replies = client(commands, peer()).electrumBatch(calls);

        assertEquals(List.of("adapter"), commands.calls, "one adapter call for the batch");
        assertEquals("adapter", commands.currencies.get(0), "the adapter service");
        List<?> arguments = commands.arguments.get(0);
        assertEquals("BLOCK", arguments.get(0), "the coin the index serves");
        JsonArray forwarded = JsonParser.parseString((String) arguments.get(1)).getAsJsonArray();
        assertEquals(
                "blockchain.scripthash.listunspent",
                forwarded.get(0).getAsJsonObject().get("method").getAsString(),
                "the verb, forwarded untouched");
        assertEquals(1, replies.size(), "one reply for one call");
        assertTrue(replies.get(0).ok(), "and it succeeded");
    }

    @Test
    void aBatchKeepsEachItemsOwnOutcome() throws Exception {
        FakeCommands commands = new FakeCommands();
        commands.answer(
                "[{\"id\":1,\"result\":null},{\"id\":2,\"error\":{\"code\":-32600,\"message\":\"history"
                    + " too large\"}}]");
        List<ChainClient.Call> calls =
                List.of(
                        new ChainClient.Call("blockchain.scripthash.get_history", new JsonArray()),
                        new ChainClient.Call("blockchain.scripthash.get_history", new JsonArray()));

        List<ChainClient.Reply> replies = client(commands, peer()).electrumBatch(calls);

        assertTrue(replies.get(0).ok(), "the first item answered");
        assertTrue(replies.get(1).error() != null, "the second item carries its own refusal");
        assertEquals(-32600, replies.get(1).error().code(), "the refusal's own code");
    }

    @Test
    void aSingleIndexRequestUnwrapsItsResult() throws Exception {
        FakeCommands commands = new FakeCommands();
        commands.answer("{\"id\":1,\"result\":{\"height\":42}}");

        JsonElement answer =
                client(commands, peer()).electrum("blockchain.headers.subscribe", new JsonArray());

        assertEquals(
                42, answer.getAsJsonObject().get("height").getAsInt(), "the result is unwrapped");
    }

    @Test
    void aProviderFailureBecomesTheWalletsFailureType() {
        FakeCommands commands = new FakeCommands();
        commands.failWith("no reply for the uuid within 30s");

        XCloudException error =
                assertThrows(XCloudException.class, () -> client(commands, peer()).blockCount());

        assertTrue(
                error.getMessage().contains("xrGetBlockCount"),
                "the failure names the command, got: " + error.getMessage());
        assertTrue(
                error.getMessage().contains("no reply"),
                "and carries the node's reason, got: " + error.getMessage());
    }

    @Test
    void aNodeErrorEnvelopeBecomesTheWalletsFailureType() {
        FakeCommands commands = new FakeCommands();
        commands.answer(
                "{\"error\":\"Internal Server Error: No connector for BLOCK\",\"code\":-1}");

        XCloudException error =
                assertThrows(XCloudException.class, () -> client(commands, peer()).blockCount());

        assertEquals(-1, error.code(), "the node's own code");
        assertTrue(
                error.getMessage().contains("No connector"),
                "the node's message is carried, got: " + error.getMessage());
    }

    @Test
    void anUnlockedWalletWithNoConnectionSaysSoInsteadOfHanging() {
        XCloudException error =
                assertThrows(
                        XCloudException.class,
                        () -> new P2pClient("BLOCK", () -> null, () -> null).blockCount());

        assertTrue(
                error.getMessage().contains("no XRouter connection"),
                "an unlocked wallet with no connection says so, got: " + error.getMessage());
    }

    @Test
    void aWalletWithoutASignerSaysSoInsteadOfHanging() {
        XCloudException error =
                assertThrows(
                        XCloudException.class,
                        () -> new P2pClient("BLOCK", P2pClientTest::peer, () -> null).blockCount());

        assertTrue(
                error.getMessage().contains("not unlocked"),
                "a wallet with no signer says so, got: " + error.getMessage());
    }

    @Test
    void anUnconnectedProviderDescribesItselfWithoutAnEndpoint() {
        assertEquals(
                "p2p:BLOCK (no connection)",
                new P2pClient("BLOCK", () -> null, () -> null).describe(),
                "an unconnected provider still describes itself");
    }
}
