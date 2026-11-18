package io.xlite.daemon.app.net.xrouter;

/** The XRouter protocol version this wallet speaks. */
public final class XRouterProtocol {

    public static final int SUPPORTED_VERSION = 51;

    private XRouterProtocol() {}

    /** Whether a node announcing {@code version} can be read over p2p. */
    public static boolean supports(int version) {
        return version == SUPPORTED_VERSION;
    }
}
