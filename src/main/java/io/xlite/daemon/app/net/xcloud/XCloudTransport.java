package io.xlite.daemon.app.net.xcloud;

/**
 * Which transport the wallet reads providers over.
 *
 * <p>HTTP is the default: it reaches a service node without needing an XRouter session. The p2p
 * transport is opt-in through {@code --xcloud-p2p}, because it depends on the Blocknet discovery
 * session and on an unlocked wallet to sign its packets.
 */
public final class XCloudTransport {

    private static volatile boolean p2p;

    private XCloudTransport() {}

    /** Whether providers are read over the node's own XRouter connection. */
    public static boolean isP2p() {
        return p2p;
    }

    /** Selects the transport; the flag scopes the whole process. */
    public static void useP2p(boolean value) {
        p2p = value;
    }

    /** The factory the given transport builds provider clients with. */
    public static ProviderPool.ClientFactory factory() {
        return p2p ? ChainClients::p2p : ChainClients::http;
    }
}
