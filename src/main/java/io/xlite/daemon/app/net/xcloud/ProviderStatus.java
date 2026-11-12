package io.xlite.daemon.app.net.xcloud;

/** What a provider probe learned about one endpoint. */
public enum ProviderStatus {
    /** No answer yet. */
    PROBING,
    /**
     * The {@code /xrs/adapter} probe answered, reported this coin's genesis, and the index is
     * synced.
     */
    READY,
    /** The endpoint is alive but its index is still catching up. */
    SYNCING,
    /** The endpoint exists but has no adapter route (HTTP 404 or method not found). */
    SERVICE_ABSENT,
    /** The proxy is up but its upstream indexer is not (HTTP 5xx). */
    UPSTREAM_DOWN,
    /** The request reached the proxy, which cannot reach the coin's backend. */
    COIN_DOWN,
    /** Dial, timeout or connection loss. */
    UNREACHABLE,
    /** The endpoint serves a different chain than the agreed genesis. */
    WRONG_CHAIN,
    /** The proxy refused the call for exceeding its rate limit; wait before retrying. */
    THROTTLED,
    /** The endpoint was retired. */
    CLOSED
}
