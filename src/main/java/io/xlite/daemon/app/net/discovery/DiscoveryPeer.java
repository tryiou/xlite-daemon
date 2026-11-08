package io.xlite.daemon.app.net.discovery;

/**
 * One P2P peer supplied for discovery, in addition to (or instead of) the built-in seeds.
 *
 * <p>The address is kept unresolved: {@code BlocknetPeerGroup} dials it through the same path as
 * every other seed, so an added peer yields the same signed pings as a seed node.
 */
public record DiscoveryPeer(String host, int port) {

    /** Blocknet mainnet P2P port, used when a spec omits the port. */
    public static final int DEFAULT_PORT = 41412;

    public DiscoveryPeer {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host is empty");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port " + port + " is outside 1-65535");
        }
        host = host.trim();
    }

    /**
     * Parses {@code host}, {@code host:port}, or {@code [ipv6]:port}.
     *
     * @throws IllegalArgumentException when the host is empty or the port is not a valid number
     */
    public static DiscoveryPeer parse(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new IllegalArgumentException("empty address");
        }
        String value = spec.trim();

        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close < 0) {
                throw new IllegalArgumentException("unclosed IPv6 bracket");
            }
            String host = value.substring(1, close);
            String rest = value.substring(close + 1);
            if (rest.isEmpty()) {
                return new DiscoveryPeer(host, DEFAULT_PORT);
            }
            if (!rest.startsWith(":")) {
                throw new IllegalArgumentException("expected [ipv6]:port");
            }
            return new DiscoveryPeer(host, parsePort(rest.substring(1)));
        }

        int firstColon = value.indexOf(':');
        if (firstColon < 0) {
            return new DiscoveryPeer(value, DEFAULT_PORT);
        }
        if (value.indexOf(':', firstColon + 1) >= 0) {
            // A bare IPv6 address; the port has to be given in brackets to be unambiguous.
            return new DiscoveryPeer(value, DEFAULT_PORT);
        }
        return new DiscoveryPeer(
                value.substring(0, firstColon), parsePort(value.substring(firstColon + 1)));
    }

    private static int parsePort(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("port '" + value + "' is not a number", e);
        }
    }

    @Override
    public String toString() {
        return host.indexOf(':') >= 0 ? "[" + host + "]:" + port : host + ":" + port;
    }
}
