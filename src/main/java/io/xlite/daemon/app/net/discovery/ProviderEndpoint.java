package io.xlite.daemon.app.net.discovery;

/** One service-node endpoint advertised for a coin; the pool probes it before use. */
public record ProviderEndpoint(
        String pubkeyHex, String host, int port, long pingTime, int xrouterVersion) {

    public String baseUrl() {
        return "http://" + host + ":" + port;
    }

    /**
     * Whether discovery learned this endpoint, rather than an operator naming it on the command
     * line.
     */
    public boolean discovered() {
        return pubkeyHex != null && !pubkeyHex.isEmpty();
    }
}
