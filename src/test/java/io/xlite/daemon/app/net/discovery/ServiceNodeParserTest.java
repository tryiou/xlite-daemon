package io.xlite.daemon.app.net.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.subgraph.orchid.encoders.Hex;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

class ServiceNodeParserTest {

    private static byte[] fixture() throws Exception {
        try (InputStream in =
                ServiceNodeParserTest.class.getResourceAsStream("/discovery/local-snlp.hex")) {
            if (in == null) {
                throw new IllegalStateException("missing local-snlp.hex fixture");
            }
            String hex = new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
            return Hex.decode(hex);
        }
    }

    @Test
    void parsesAndVerifiesALivePing() throws Exception {
        ServiceNodePing ping = ServiceNodeParser.parse(fixture());

        assertEquals(
                "02bb85fa7309090b0dd1eefc6335b9b73a3e0e16131bab8d73cc2349b1b53ed813",
                ping.pubkeyHex(),
                "the signer's public key");
        assertEquals(50, ping.tier(), "tier");
        assertEquals(1794133781L, ping.pingTime(), "ping time");
        assertEquals("snodetest02.airdns.org", ping.host(), "advertised host");
        assertEquals(55744, ping.port(), "advertised port");
        assertFalse(ping.tls(), "the endpoint is plain http");
        assertEquals(
                List.of("BLOCK", "SYS", "DGB", "DOGE", "RVN", "UNO", "PKOIN"),
                ping.wallets(),
                "wallets the node will serve");
    }

    @Test
    void aParsedPingAdvertisesItsXRouterSurface() throws Exception {
        ServiceNodePing ping = ServiceNodeParser.parse(fixture());

        assertEquals(13, ping.pluginCount(), "plugin count");
        assertEquals(50, ping.xrouterVersion(), "the ping carries the node's XRouter version");
        assertTrue(ping.speaksXRouter(), "the ping announces XRouter");
        assertTrue(ping.hasXRouterEndpoint(), "the ping carries an XRouter endpoint");
        assertTrue(ping.advertises("BLOCK"), "a wallet the ping lists is advertised");
        assertTrue(ping.advertises("block"), "wallet lookup ignores case");
        assertFalse(ping.advertises("BTC"), "a wallet the ping omits is not advertised");
    }

    @Test
    void rejectsAPingWhoseSignedBytesWereChanged() throws Exception {
        byte[] payload = fixture();
        payload[payload.length / 2] ^= 0x01;

        assertThrows(IllegalArgumentException.class, () -> ServiceNodeParser.parse(payload));
    }

    @Test
    void rejectsATruncatedPing() throws Exception {
        byte[] payload = fixture();
        byte[] truncated = Arrays.copyOf(payload, payload.length / 2);

        assertThrows(IllegalArgumentException.class, () -> ServiceNodeParser.parse(truncated));
    }
}
