package io.xlite.daemon.app.net.discovery;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Parses a provider endpoint supplied on the command line.
 *
 * <p>It exists for runs that must talk to one known service node instead of the discovered network:
 * a rig testing a single node, or an operator checking a node before it is advertised. The shape is
 * the one the proxy publishes, {@code host:port}, optionally prefixed with {@code http://}.
 *
 * <p>TLS is rejected rather than silently downgraded: the wallet does not verify provider
 * certificates yet, so an {@code https://} endpoint would either fail or give false assurance.
 */
public final class ProviderEndpoints {

    private ProviderEndpoints() {}

    /**
     * Parses one {@code host:port} endpoint.
     *
     * @param value {@code host:port} or {@code http://host:port}
     * @return an endpoint with no service-node identity, since none was discovered
     * @throws IllegalArgumentException when the value is not a usable HTTP endpoint
     */
    public static ProviderEndpoint parse(String value) {
        String text = normalize(value);
        URI uri = toUri(text, value);
        requireHttp(uri);
        String host = requireHost(uri);
        int port = requirePort(uri, value);
        requireNoPath(uri, value);
        return new ProviderEndpoint("", host, port, 0, 0);
    }

    private static String normalize(String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("endpoint is empty");
        }
        String text = value.trim();
        if (text.regionMatches(true, 0, "https://", 0, "https://".length())) {
            throw new IllegalArgumentException("TLS endpoints are not supported");
        }
        return text.contains("://") ? text : "http://" + text;
    }

    private static void requireHttp(URI uri) {
        if (!"http".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("unsupported scheme " + uri.getScheme());
        }
    }

    private static String requireHost(URI uri) {
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("missing host in " + uri);
        }
        return host;
    }

    private static int requirePort(URI uri, String value) {
        int port = uri.getPort();
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("missing or invalid port in " + value);
        }
        return port;
    }

    private static void requireNoPath(URI uri, String value) {
        String path = uri.getPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            throw new IllegalArgumentException("a provider endpoint carries no path: " + value);
        }
    }

    private static URI toUri(String text, String original) {
        try {
            return new URI(text);
        } catch (URISyntaxException error) {
            throw new IllegalArgumentException("malformed endpoint " + original, error);
        }
    }
}
