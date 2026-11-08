package io.xlite.daemon.app.net.discovery;

/** One service-node endpoint advertised for a coin; the pool probes it before use. */
public record ProviderEndpoint(String pubkeyHex, String host, int port, long pingTime) {

    public String baseUrl() {
        return "http://" + host + ":" + port;
    }
}
