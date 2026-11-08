package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ProviderProbeClassifyTest {

    private static XCloudException error(
            int code, int httpStatus, String message, Throwable cause) {
        return new XCloudException(code, httpStatus, message, cause);
    }

    @Test
    void aMissingWalletRouteIsAbsent() {
        assertEquals(
                ProviderStatus.SERVICE_ABSENT,
                ProviderProbe.classify(error(-32601, 200, "Method not found", null)));
        assertEquals(
                ProviderStatus.SERVICE_ABSENT,
                ProviderProbe.classify(error(0, 404, "HTTP 404: no route", null)));
    }

    @Test
    void aProxyFailureIsItsUpstream() {
        assertEquals(
                ProviderStatus.UPSTREAM_DOWN,
                ProviderProbe.classify(error(0, 502, "HTTP 502: bad gateway", null)));
        assertEquals(
                ProviderStatus.UPSTREAM_DOWN,
                ProviderProbe.classify(error(0, 503, "HTTP 503: unavailable", null)));
        assertEquals(
                ProviderStatus.UPSTREAM_DOWN,
                ProviderProbe.classify(error(0, 504, "HTTP 504: timeout", null)));
    }

    @Test
    void aRefusedConnectionIsTheCoinBehindTheProxy() {
        assertEquals(
                ProviderStatus.COIN_DOWN,
                ProviderProbe.classify(error(0, 0, "Connection refused", null)));
        assertEquals(
                ProviderStatus.COIN_DOWN,
                ProviderProbe.classify(error(0, 0, "Connect timed out", null)));
    }

    @Test
    void anythingElseIsUnreachable() {
        assertEquals(
                ProviderStatus.UNREACHABLE,
                ProviderProbe.classify(error(0, 0, "unexpected end of stream", null)));
        assertEquals(ProviderStatus.UNREACHABLE, ProviderProbe.classify(null));
    }
}
