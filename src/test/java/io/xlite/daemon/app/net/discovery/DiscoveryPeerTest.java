package io.xlite.daemon.app.net.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class DiscoveryPeerTest {

    @Test
    void aBareHostUsesTheBlocknetPort() {
        DiscoveryPeer peer = DiscoveryPeer.parse("127.0.0.1");

        assertEquals("127.0.0.1", peer.host());
        assertEquals(41412, peer.port());
    }

    @Test
    void hostAndPortAreBothAccepted() {
        DiscoveryPeer peer = DiscoveryPeer.parse("seed.example.org:42114");

        assertEquals("seed.example.org", peer.host());
        assertEquals(42114, peer.port());
    }

    @Test
    void aBracketedIpv6AddressCarriesAPort() {
        DiscoveryPeer peer = DiscoveryPeer.parse("[2001:db8::1]:41412");

        assertEquals("2001:db8::1", peer.host());
        assertEquals(41412, peer.port());
    }

    @Test
    void aBareIpv6AddressUsesTheDefaultPort() {
        DiscoveryPeer peer = DiscoveryPeer.parse("2001:db8::1");

        assertEquals("2001:db8::1", peer.host());
        assertEquals(41412, peer.port());
    }

    @Test
    void surroundingWhitespaceIsTrimmed() {
        DiscoveryPeer peer = DiscoveryPeer.parse("  seed.example.org:42114  ");

        assertEquals("seed.example.org", peer.host());
        assertEquals(42114, peer.port());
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
        assertEquals("[2001:db8::1]:41412", new DiscoveryPeer("2001:db8::1", 41412).toString());
        assertEquals("host:41412", new DiscoveryPeer("host", 41412).toString());
    }
}
