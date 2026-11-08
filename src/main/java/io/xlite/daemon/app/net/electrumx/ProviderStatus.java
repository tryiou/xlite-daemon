package io.xlite.daemon.app.net.electrumx;

/** What a provider probe learned about one endpoint. */
public enum ProviderStatus {
    /** No answer yet. */
    PROBING,
    /** Handshake completed and the chain matches the agreed genesis. */
    WS_OK,
    /** The endpoint exists but has no native wallet route (HTTP 404). */
    WS_ABSENT,
    /** The proxy is up but its upstream indexer is not (HTTP 5xx). */
    UPSTREAM_DOWN,
    /** The handshake reached the proxy, which cannot reach the coin's backend. */
    COIN_DOWN,
    /** Dial, timeout or connection loss. */
    UNREACHABLE,
    /** The endpoint serves a different chain than the agreed genesis. */
    WRONG_CHAIN,
    /** The endpoint was retired. */
    CLOSED
}
