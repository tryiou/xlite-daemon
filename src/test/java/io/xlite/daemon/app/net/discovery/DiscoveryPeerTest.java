package io.xlite.daemon.app.net.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.xlite.daemon.app.testing.Loopback;

import org.junit.jupiter.api.Test;

class DiscoveryPeerTest {

    @Test
    void aBareHostUsesTheBlocknetPort() {
        DiscoveryPeer peer = DiscoveryPeer.parse(Loopback.HOST_V4);

        assertEquals(Loopback.HOST_V4, peer.host(), "the bare host");
        assertEquals(41412, peer.port(), "the blocknet default port");
    }

    @Test
    void hostAndPortAreBothAccepted() {
        DiscoveryPeer peer = DiscoveryPeer.parse("seed.example.org:42114");

        assertEquals("seed.example.org", peer.host(), "the host part");
        assertEquals(42114, peer.port(), "the port part");
    }

    @Test
    void aBracketedIpv6AddressCarriesAPort() {
        DiscoveryPeer peer = DiscoveryPeer.parse("[2001:db8::1]:41412");

        assertEquals("2001:db8::1", peer.host(), "the brackets are stripped");
        assertEquals(41412, peer.port(), "the port after the bracket");
    }

    @Test
    void aBareIpv6AddressUsesTheDefaultPort() {
        DiscoveryPeer peer = DiscoveryPeer.parse("2001:db8::1");

        assertEquals("2001:db8::1", peer.host(), "an unbracketed IPv6 host");
        assertEquals(41412, peer.port(), "with the default port");
    }

    @Test
    void surroundingWhitespaceIsTrimmed() {
        DiscoveryPeer peer = DiscoveryPeer.parse("  seed.example.org:42114  ");

        assertEquals("seed.example.org", peer.host(), "the surrounding spaces are trimmed");
        assertEquals(42114, peer.port(), "the port survives the trim");
    }

    @Test
    void malformedSpecsAreRejected() {
        for (String spec :
                new String[] {null, "", "   ", "host:", "host:0", "host:70000", "host:x"}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> DiscoveryPeer.parse(spec),
                    "should reject: " + spec);
        }
    }

    @Test
    void ipv6RendersInBrackets() {
        assertEquals(
                "[2001:db8::1]:41412",
                new DiscoveryPeer("2001:db8::1", 41412).toString(),
                "an IPv6 host is rendered in brackets");
        assertEquals(
                "host:41412",
                new DiscoveryPeer("host", 41412).toString(),
                "a name host is rendered bare");
    }
}
