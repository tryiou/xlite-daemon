package io.xlite.daemon.app.net.xrouter;

import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;

import java.util.List;

/** The chain commands one Blocknet peer serves, as the wallet calls them. */
public interface XRouterCommands {

    String getConfig(BlocknetPeer peer) throws XRouterException;

    String getBlockCount(BlocknetPeer peer, String currency) throws XRouterException;

    String getBlockHash(BlocknetPeer peer, String currency, String blockIndex)
            throws XRouterException;

    String getBlock(BlocknetPeer peer, String currency, String blockHash, int verbosity)
            throws XRouterException;

    String getTransaction(BlocknetPeer peer, String currency, String txid) throws XRouterException;

    String getRawMempool(BlocknetPeer peer, String currency, boolean verbose)
            throws XRouterException;

    String getTransactions(BlocknetPeer peer, String currency, List<String> txids)
            throws XRouterException;

    String sendTransaction(BlocknetPeer peer, String currency, String rawTransaction)
            throws XRouterException;

    /**
     * A custom service plugin, e.g. {@code adapter} for the wallet index bridge.
     *
     * @throws XRouterException when the peer has not answered {@code xrGetConfig} yet
     */
    String service(BlocknetPeer peer, String command, List<?> params) throws XRouterException;
}
