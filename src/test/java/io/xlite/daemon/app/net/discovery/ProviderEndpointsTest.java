package io.xlite.daemon.app.net.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.xlite.daemon.app.testing.Loopback;

import org.junit.jupiter.api.Test;

class ProviderEndpointsTest {

    @Test
    void hostAndPortAreAccepted() {
        ProviderEndpoint endpoint = ProviderEndpoints.parse(Loopback.HOST_V4 + ":55744");

        assertEquals(Loopback.HOST_V4, endpoint.host(), "the host is split off");
        assertEquals(55744, endpoint.port(), "the port follows the colon");
        assertEquals("", endpoint.pubkeyHex(), "a bare endpoint carries no pubkey");
    }

    @Test
    void anHttpUrlIsAccepted() {
        ProviderEndpoint endpoint =
                ProviderEndpoints.parse("http://" + Loopback.HOST_V4 + ":55744/");

        assertEquals(Loopback.HOST_V4, endpoint.host(), "the scheme is dropped");
        assertEquals(55744, endpoint.port(), "the trailing slash is dropped");
    }

    @Test
    void tlsIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ProviderEndpoints.parse("https://" + Loopback.HOST_V4 + ":55744"));
    }

    @Test
    void aMissingPortIsRejected() {
        assertThrows(
                IllegalArgumentException.class, () -> ProviderEndpoints.parse(Loopback.HOST_V4));
    }

    @Test
    void anOutOfRangePortIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ProviderEndpoints.parse(Loopback.HOST_V4 + ":70000"));
    }

    @Test
    void aPathIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ProviderEndpoints.parse("http://" + Loopback.HOST_V4 + ":55744/xrs"));
    }

    @Test
    void anotherSchemeIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ProviderEndpoints.parse("ftp://" + Loopback.HOST_V4 + ":55744"));
    }

    @Test
    void anEmptyValueIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> ProviderEndpoints.parse(" "));
    }
}
