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
                ProviderProbe.classify(error(-32601, 200, "Method not found", null)),
                "method not found means the wallet route is not served");
        assertEquals(
                ProviderStatus.SERVICE_ABSENT,
                ProviderProbe.classify(error(0, 404, "HTTP 404: no route", null)),
                "a 404 from the proxy means the same");
    }

    @Test
    void aProxyFailureIsItsUpstream() {
        assertEquals(
                ProviderStatus.UPSTREAM_DOWN,
                ProviderProbe.classify(error(0, 502, "HTTP 502: bad gateway", null)),
                "502");
        assertEquals(
                ProviderStatus.UPSTREAM_DOWN,
                ProviderProbe.classify(error(0, 503, "HTTP 503: unavailable", null)),
                "503");
        assertEquals(
                ProviderStatus.UPSTREAM_DOWN,
                ProviderProbe.classify(error(0, 504, "HTTP 504: timeout", null)),
                "504");
    }

    @Test
    void aRefusedConnectionIsTheCoinBehindTheProxy() {
        assertEquals(
                ProviderStatus.COIN_DOWN,
                ProviderProbe.classify(error(0, 0, "Connection refused", null)),
                "a refused connection is the coin");
        assertEquals(
                ProviderStatus.COIN_DOWN,
                ProviderProbe.classify(error(0, 0, "Connect timed out", null)),
                "so is a connect timeout");
    }

    @Test
    void anythingElseIsUnreachable() {
        assertEquals(
                ProviderStatus.UNREACHABLE,
                ProviderProbe.classify(error(0, 0, "unexpected end of stream", null)),
                "an unclassified failure is unreachable");
        assertEquals(
                ProviderStatus.UNREACHABLE,
                ProviderProbe.classify(null),
                "a probe that got nothing at all is unreachable");
    }
}
