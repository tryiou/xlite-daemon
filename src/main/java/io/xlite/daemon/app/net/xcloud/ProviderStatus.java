package io.xlite.daemon.app.net.xcloud;

/** What a provider probe learned about one endpoint. */
public enum ProviderStatus {
    /** No answer yet. */
    PROBING,
    /** The {@code /xrs/ping} route answered and reported this coin's genesis. */
    READY,
    /** The endpoint exists but has no wallet route (HTTP 404 or method not found). */
    SERVICE_ABSENT,
    /** The proxy is up but its upstream indexer is not (HTTP 5xx). */
    UPSTREAM_DOWN,
    /** The request reached the proxy, which cannot reach the coin's backend. */
    COIN_DOWN,
    /** Dial, timeout or connection loss. */
    UNREACHABLE,
    /** The endpoint serves a different chain than the agreed genesis. */
    WRONG_CHAIN,
    /** The endpoint was retired. */
    CLOSED
}
