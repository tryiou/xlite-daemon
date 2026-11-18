package io.xlite.daemon.app.net.xrouter;

import io.xlite.daemon.app.crypto.KeyHandler;
import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;

import java.util.List;
import java.util.UUID;

/**
 * The chain commands one Blocknet peer serves, each answered by its matching reply.
 *
 * <p>A call is built and signed by {@link XRouterPacketManager}, sent over the peer connection, and
 * answered by {@link XRouterCall}. A peer serves a service call only after it has answered {@code
 * xrGetConfig}: the packet builder reads the plugin's declared parameters from that configuration,
 * so {@link #getConfig} is the gate and {@link #service} refuses a peer that has not passed it.
 */
public final class XRouterClient implements XRouterCommands {

    private final KeyHandler keys;
    private final XRouterPacketManager packetManager;

    public XRouterClient(KeyHandler keys, XRouterPacketManager packetManager) {
        this.keys = keys;
        this.packetManager = packetManager;
    }

    /** The peer's own configuration; every service call depends on this having answered. */
    @Override
    public String getConfig(BlocknetPeer peer) throws XRouterException {
        return call(peer, packetManager.getXrGetConfig(request(peer), "self"));
    }

    @Override
    public String getBlockCount(BlocknetPeer peer, String currency) throws XRouterException {
        return call(peer, packetManager.getXrGetBlockCount(request(peer), currency));
    }

    @Override
    public String getBlockHash(BlocknetPeer peer, String currency, String blockIndex)
            throws XRouterException {
        return call(peer, packetManager.getXrGetBlockHash(request(peer), currency, blockIndex));
    }

    @Override
    public String getBlock(BlocknetPeer peer, String currency, String blockHash, int verbosity)
            throws XRouterException {
        return call(
                peer, packetManager.getXrGetBlock(request(peer), currency, blockHash, verbosity));
    }

    @Override
    public String getRawMempool(BlocknetPeer peer, String currency, boolean verbose)
            throws XRouterException {
        return call(peer, packetManager.getXrGetRawMempool(request(peer), currency, verbose));
    }

    /** Decoded transaction bodies for a set of hashes, in one request. */
    @Override
    public String getTransactions(BlocknetPeer peer, String currency, List<String> txids)
            throws XRouterException {
        return call(peer, packetManager.getXrGetTransactions(request(peer), currency, txids));
    }

    @Override
    public String getTransaction(BlocknetPeer peer, String currency, String txid)
            throws XRouterException {
        return call(peer, packetManager.getXrGetTransaction(request(peer), currency, txid));
    }

    @Override
    public String sendTransaction(BlocknetPeer peer, String currency, String rawTransaction)
            throws XRouterException {
        return call(
                peer, packetManager.getXrSendTransaction(request(peer), currency, rawTransaction));
    }

    /**
     * A custom service plugin, e.g. {@code adapter} for the wallet index bridge.
     *
     * @throws XRouterException when the peer has not answered {@code xrGetConfig} yet, because the
     *     packet builder cannot read the plugin's parameters without it
     */
    @Override
    public String service(BlocknetPeer peer, String command, List<?> params)
            throws XRouterException {
        if (!peer.getHaveConfig().get()) {
            throw new XRouterException("peer has no XRouter config yet: " + peer.getAddress());
        }
        return call(peer, packetManager.getXrService(request(peer), command, params));
    }

    private String call(BlocknetPeer peer, XRouterMessage message) throws XRouterException {
        return new XRouterCall(peer).exchange(message);
    }

    private XRouterPacketManager.XRouterRequest request(BlocknetPeer peer) {
        return new XRouterPacketManager.XRouterRequest(
                peer, UUID.randomUUID().toString(), keys.getBaseECKey(), keys.getPublicKey());
    }
}
