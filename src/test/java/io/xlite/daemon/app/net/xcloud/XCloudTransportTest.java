package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;
import io.xlite.daemon.app.net.xrouter.UnsupportedVersionException;
import io.xlite.daemon.app.net.xrouter.XRouterProtocol;
import io.xlite.daemon.app.testing.Loopback;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The transport is chosen once, from the launch flag, and the flag scopes the whole process. */
class XCloudTransportTest {

    private static final int OLD_VERSION = 50;

    private static final ProviderEndpoint ENDPOINT =
            new ProviderEndpoint(
                    "02bb85fa", Loopback.HOST_V4, 55744, 0, XRouterProtocol.SUPPORTED_VERSION);

    @AfterEach
    void resetTransport() {
        XCloudTransport.useP2p(false);
    }

    @Test
    void httpIsTheDefault() {
        assertFalse(XCloudTransport.isP2p(), "p2p is opt-in");
        assertInstanceOf(
                XCloudClient.class,
                XCloudTransport.factory().create(ENDPOINT, "BLOCK"),
                "the default transport reaches the provider's HTTP surface");
    }

    @Test
    void theFlagSelectsTheP2pTransport() {
        XCloudTransport.useP2p(true);

        assertTrue(XCloudTransport.isP2p(), "the flag selects p2p");
        assertInstanceOf(
                P2pClient.class,
                XCloudTransport.factory().create(ENDPOINT, "BLOCK"),
                "and the factory builds the p2p client");
    }

    @Test
    void aP2pClientWithNoBlocknetSessionNamesThatAsItsReason() {
        XCloudTransport.useP2p(true);
        ChainClient client = XCloudTransport.factory().create(ENDPOINT, "BLOCK");

        XCloudException error = assertThrows(XCloudException.class, () -> client.ping());

        assertEquals(
                "no XRouter connection for BLOCK",
                error.getMessage(),
                "a missing connection is reported as such, not as a probe timeout");
    }

    @Test
    void aDiscoveredNodeOnAnotherProtocolVersionIsRefusedBeforeAnyPacket() {
        XCloudTransport.useP2p(true);
        ProviderEndpoint old =
                new ProviderEndpoint("035c2d04", Loopback.HOST_V4, 42114, 0, OLD_VERSION);

        UnsupportedVersionException error =
                assertThrows(
                        UnsupportedVersionException.class,
                        () -> XCloudTransport.factory().create(old, "BLOCK"));

        assertEquals(
                "speaks XRouter version "
                        + OLD_VERSION
                        + ", not "
                        + XRouterProtocol.SUPPORTED_VERSION,
                error.getMessage(),
                "a node that would answer BAD_VERSION is named as such, not dialled");
    }

    @Test
    void anOperatorNamedEndpointIsUsedAsGivenWhateverVersionItSpeaks() {
        XCloudTransport.useP2p(true);
        ProviderEndpoint fixed = new ProviderEndpoint("", Loopback.HOST_V4, 41412, 0, 0);

        assertInstanceOf(
                P2pClient.class,
                XCloudTransport.factory().create(fixed, "BLOCK"),
                "--provider is an explicit instruction, so it bypasses the version rule");
    }
}
