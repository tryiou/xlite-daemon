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
public final class XRouterClient {

    private final KeyHandler keys;
    private final XRouterPacketManager packetManager;

    public XRouterClient(KeyHandler keys, XRouterPacketManager packetManager) {
        this.keys = keys;
        this.packetManager = packetManager;
    }

    /** The peer's own configuration; every service call depends on this having answered. */
    public String getConfig(BlocknetPeer peer) throws XRouterException {
        return call(peer, packetManager.getXrGetConfig(request(peer), "self"));
    }

    public String getBlockCount(BlocknetPeer peer, String currency) throws XRouterException {
        return call(peer, packetManager.getXrGetBlockCount(request(peer), currency));
    }

    public String getBlockHash(BlocknetPeer peer, String currency, String blockIndex)
            throws XRouterException {
        return call(peer, packetManager.getXrGetBlockHash(request(peer), currency, blockIndex));
    }

    public String getBlock(BlocknetPeer peer, String currency, String blockHash)
            throws XRouterException {
        return call(peer, packetManager.getXrGetBlock(request(peer), currency, blockHash));
    }

    public String getTransaction(BlocknetPeer peer, String currency, String txid)
            throws XRouterException {
        return call(peer, packetManager.getXrGetTransaction(request(peer), currency, txid));
    }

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
