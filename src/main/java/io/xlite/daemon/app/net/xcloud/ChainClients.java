package io.xlite.daemon.app.net.xcloud;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.discovery.ProviderEndpoint;
import io.xlite.daemon.app.net.xrouter.UnsupportedVersionException;
import io.xlite.daemon.app.net.xrouter.XRouterClient;
import io.xlite.daemon.app.net.xrouter.XRouterCommands;
import io.xlite.daemon.app.net.xrouter.XRouterProtocol;

/** Builds the client that reads one provider, over the transport the session was started with. */
public final class ChainClients {

    private ChainClients() {}

    /**
     * The HTTP client for {@code endpoint}: the service node's chain routes and its index bridge.
     *
     * <p>It is the default transport and needs nothing from the wallet.
     */
    public static ChainClient http(ProviderEndpoint endpoint, String ticker) {
        return new XCloudClient(endpoint.baseUrl(), ticker);
    }

    /**
     * The XRouter client for {@code endpoint}, over the node's own connection.
     *
     * <p>Both the connection and the signer are resolved per call: a reconnect replaces the peer
     * and the wallet creates its key only once it is unlocked, so a client that captured either
     * would answer for a session that no longer exists.
     *
     * <p>A discovered node is only reachable when it announced the protocol version this wallet
     * speaks, because a node answers a packet stamped with anything else with {@code BAD_VERSION}.
     * An endpoint named on the command line is used as given.
     */
    public static ChainClient p2p(ProviderEndpoint endpoint, String ticker) {
        requireVersion(endpoint);
        CoinInstance blocknet = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        return new P2pClient(
                ticker,
                () -> blocknet == null ? null : blocknet.getBlocknetPeer(endpoint.pubkeyHex()),
                () -> signer(blocknet));
    }

    private static void requireVersion(ProviderEndpoint endpoint) {
        if (!endpoint.discovered() || XRouterProtocol.supports(endpoint.xrouterVersion())) {
            return;
        }
        throw new UnsupportedVersionException(
                "speaks XRouter version "
                        + endpoint.xrouterVersion()
                        + ", not "
                        + XRouterProtocol.SUPPORTED_VERSION);
    }

    private static XRouterCommands signer(CoinInstance blocknet) {
        if (blocknet == null || blocknet.getKeyHandler() == null) {
            return null;
        }
        XRouterCommands cached = blocknet.getXRouterClient();
        if (cached != null) {
            return cached;
        }
        XRouterClient client =
                new XRouterClient(blocknet.getKeyHandler(), blocknet.getXRouterPacketManager());
        blocknet.cacheXRouterClient(client);
        return client;
    }
}
