package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;
import io.xlite.daemon.app.net.xrouter.XRouterCommands;
import io.xlite.daemon.app.net.xrouter.XRouterException;
import io.xlite.daemon.app.net.xrouter.XRouterReply;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * One provider reached over the node's own XRouter connection instead of its HTTP surface.
 *
 * <p>The chain commands are the node's native {@code xr*} calls; the index is the node's {@code
 * adapter} plugin, which forwards the request to the same ElectrumX session the {@code
 * /xrs/adapter} route serves. Nothing is inferred: a fee, a plugin parameter list and a reply shape
 * all come from the config that node sent.
 */
public final class P2pClient implements ChainClient {

    private final String ticker;
    private final Supplier<BlocknetPeer> peers;
    private final Supplier<XRouterCommands> signer;
    private final AtomicLong nextId = new AtomicLong();

    /**
     * @param peers resolves the live connection for this provider on each call, because a reconnect
     *     replaces the peer object and a client must never hold a dead one
     * @param signer resolves the packet signer, which the wallet creates only once it is unlocked
     */
    public P2pClient(
            String ticker, Supplier<BlocknetPeer> peers, Supplier<XRouterCommands> signer) {
        this.ticker = ticker.toUpperCase(Locale.ROOT);
        this.peers = peers;
        this.signer = signer;
    }

    @Override
    public String describe() {
        BlocknetPeer peer = peers.get();
        return peer == null ? "p2p:" + ticker + " (no connection)" : "p2p:" + peer.getAddress();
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
        Map<Long, Reply> byId = AdapterEnvelope.repliesById(adapter(requests));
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

    @Override
    public int blockCount() throws XCloudException {
        BlocknetPeer peer = peer();
        return answer("xrGetBlockCount", () -> client().getBlockCount(peer, ticker)).asInt();
    }

    @Override
    public String blockHash(int height) throws XCloudException {
        BlocknetPeer peer = peer();
        return answer(
                        "xrGetBlockHash",
                        () -> client().getBlockHash(peer, ticker, String.valueOf(height)))
                .asString();
    }

    @Override
    public JsonElement block(String hash, int verbosity) throws XCloudException {
        BlocknetPeer peer = peer();
        return answer("xrGetBlock", () -> client().getBlock(peer, ticker, hash, verbosity))
                .asJson();
    }

    @Override
    public JsonElement rawMempool(boolean verbose) throws XCloudException {
        BlocknetPeer peer = peer();
        return answer("xrGetRawMempool", () -> client().getRawMempool(peer, ticker, verbose))
                .asJson();
    }

    @Override
    public List<JsonObject> transactions(List<String> txids) throws XCloudException {
        BlocknetPeer peer = peer();
        JsonElement body =
                answer("xrGetTransactions", () -> client().getTransactions(peer, ticker, txids))
                        .asJson();
        List<JsonObject> transactions = new ArrayList<>();
        if (!body.isJsonArray()) {
            return transactions;
        }
        for (JsonElement element : body.getAsJsonArray()) {
            if (element.isJsonObject() && element.getAsJsonObject().has("txid")) {
                transactions.add(element.getAsJsonObject());
            }
        }
        return transactions;
    }

    @Override
    public String sendTransaction(String hex) throws XCloudException {
        BlocknetPeer peer = peer();
        return answer("xrSendTransaction", () -> client().sendTransaction(peer, ticker, hex))
                .asString();
    }

    /** The index bridge: one {@code adapter} service call carrying the ElectrumX payload. */
    private JsonElement adapter(JsonElement payload) throws XCloudException {
        BlocknetPeer peer = peer();
        return answer(
                        "adapter",
                        () ->
                                client().service(
                                                peer,
                                                "adapter",
                                                List.of(ticker, payload.toString())))
                .asJson();
    }

    private XRouterCommands client() throws XCloudException {
        XRouterCommands client = signer.get();
        if (client == null) {
            throw new XCloudException(0, 0, "the wallet is not unlocked for XRouter signing", null);
        }
        return client;
    }

    private BlocknetPeer peer() throws XCloudException {
        BlocknetPeer peer = peers.get();
        if (peer == null) {
            throw new XCloudException(0, 0, "no XRouter connection for " + ticker, null);
        }
        return peer;
    }

    /** Runs one exchange and decodes its payload, the node's own error envelope included. */
    private static Payload answer(String command, Exchange exchange) throws XCloudException {
        String payload;
        try {
            payload = exchange.send();
        } catch (XRouterException error) {
            throw new XCloudException(0, 0, command + ": " + error.getMessage(), error);
        }
        XRouterReply decoded = XRouterReply.of(payload);
        if (decoded.isError()) {
            throw new XCloudException(
                    decoded.errorCode(), 0, command + ": " + decoded.errorMessage(), null);
        }
        return new Payload(command, decoded);
    }

    /** One decoded reply, whose accessors speak the wallet's failure type. */
    private record Payload(String command, XRouterReply reply) {

        int asInt() throws XCloudException {
            try {
                return reply.asInt();
            } catch (XRouterException error) {
                throw failed(error);
            }
        }

        String asString() throws XCloudException {
            try {
                return reply.asString();
            } catch (XRouterException error) {
                throw failed(error);
            }
        }

        JsonElement asJson() throws XCloudException {
            try {
                return reply.asJson();
            } catch (XRouterException error) {
                throw failed(error);
            }
        }

        private XCloudException failed(XRouterException error) {
            return new XCloudException(0, 0, command + ": " + error.getMessage(), error);
        }
    }

    /** One exchange over the peer connection, so a failure names the command that failed. */
    @FunctionalInterface
    private interface Exchange {
        String send() throws XRouterException, XCloudException;
    }
}
