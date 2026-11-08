package io.xlite.daemon.app.net.electrumx;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ProviderProbeClassifyTest {

    @Test
    void classifiesTheTransportFailuresDiscoveryCanSee() {
        assertEquals(ProviderStatus.WS_ABSENT, ProviderProbe.classify("HTTP 404"));
        assertEquals(ProviderStatus.UPSTREAM_DOWN, ProviderProbe.classify("HTTP 502"));
        assertEquals(ProviderStatus.UPSTREAM_DOWN, ProviderProbe.classify("HTTP 503"));
        assertEquals(ProviderStatus.UPSTREAM_DOWN, ProviderProbe.classify("HTTP 504"));
        assertEquals(
                ProviderStatus.COIN_DOWN,
                ProviderProbe.classify(
                        "handshake failed: electrum error -32000: cannot reach SYS:"
                                + " [Errno 111] Connect call failed ('172.31.4.17', 9000)"));
        assertEquals(ProviderStatus.UNREACHABLE, ProviderProbe.classify("connection refused"));
        assertEquals(ProviderStatus.UNREACHABLE, ProviderProbe.classify(null));
    }
}
