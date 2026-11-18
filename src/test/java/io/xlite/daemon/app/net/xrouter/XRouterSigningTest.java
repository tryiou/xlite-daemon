package io.xlite.daemon.app.net.xrouter;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.google.common.util.concurrent.Futures;

import io.xlite.daemon.app.coinconfig.CoinConfigRegistry;
import io.xlite.daemon.app.crypto.KeyHandler;
import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.discovery.ServiceNodePing;
import io.xlite.daemon.app.net.protocols.blocknet.BlocknetNetworkParameters;
import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;
import io.xlite.daemon.app.testing.CoinFixture;
import io.xlite.daemon.app.testing.TestHelper;
import io.xlite.daemon.app.util.XRouterConfiguration;

import org.bitcoinj.core.ECKey;
import org.bitcoinj.core.PeerAddress;
import org.bitcoinj.core.Sha256Hash;
import org.bitcoinj.net.MessageWriteTarget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The daemon signs the XRouter packets it sends over the Blocknet p2p connection.
 *
 * <p>The service node verifies every packet against the public key carried in its header ({@code
 * XRouterPacket::verify}), so a packet that is not signed, or signed over the wrong bytes, is
 * rejected before the command runs. The signing key and packet builder used to be assigned nowhere,
 * which left every send path throwing a null pointer; this pins that they are built at {@code
 * init()} and that the packet they produce verifies.
 *
 * <p>The verification here is the node's own contract, re-implemented from the wire bytes: strip
 * the compact-size prefix, zero the 64-byte signature field, hash once with SHA-256, and check the
 * compact signature against the header's public key.
 */
class XRouterSigningTest extends TestHelper {

    /**
     * Header fields before the signature: version, command, timestamp, size, reserved, uuid,
     * pubkey.
     */
    private static final int SIGNATURE_OFFSET = 4 + 4 + 4 + 4 + 8 + 36 + 33;

    private static final int SIGNATURE_LENGTH = 64;

    /** Captures what the peer writes, so the test sees the bytes that would reach the node. */
    private static final class CapturingWriteTarget implements MessageWriteTarget {
        private final List<byte[]> writes = new ArrayList<>();

        @Override
        public com.google.common.util.concurrent.ListenableFuture writeBytes(byte[] message)
                throws IOException {
            writes.add(message);
            return Futures.immediateFuture(null);
        }

        @Override
        public void closeConnection() {}
    }

    /**
     * A real peer with a write target, so a send goes through the production serialization path.
     */
    private static final class TestPeer extends BlocknetPeer {
        TestPeer(BlocknetNetworkParameters parameters) {
            super(
                    parameters,
                    null,
                    new PeerAddress(parameters, new InetSocketAddress("127.0.0.1", 41412)),
                    null);
        }

        void attach(MessageWriteTarget target) {
            this.writeTarget = target;
        }
    }

    @BeforeEach
    void loadBlockConfiguration() {
        CoinConfigRegistry.loadForTest(
                Map.of(
                        "BLOCK",
                        CoinFixture.coin("BLOCK", "Blocknet")
                                .prefixes(26, 28, 154)
                                .fees(20L, 10_000L)
                                .port(41414)
                                .build()));
    }

    @AfterEach
    void releaseCoinsAndConfiguration() {
        for (CoinInstance coin : CoinInstance.getCoinInstances()) {
            coin.deinit();
        }
        CoinInstance.getCoinInstances().clear();
        CoinConfigRegistry.resetForTest();
    }

    private CoinInstance initializedBlocknet() {
        CoinInstance coin = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        assertNotNull(coin, "BLOCKNET instance");
        char[] password = getPassword().toCharArray();
        try {
            assertNull(coin.init(password, getMnemonic(), false), "Blocknet must initialise");
        } finally {
            Arrays.fill(password, '\0');
        }
        return coin;
    }

    /** The ping a node delivers, which is the only place its XRouter version is published. */
    private static ServiceNodePing ping(int xrouterVersion) {
        return new ServiceNodePing(
                "02bb85fa7309090b0dd1eefc6335b9b73a3e0e16131bab8d73cc2349b1b53ed813",
                50,
                1794133781L,
                "sn.example.org",
                42114,
                false,
                List.of("BLOCK"),
                1,
                xrouterVersion);
    }

    /** A peer whose config declares the command free, so no wallet is needed to build a packet. */
    private static TestPeer freeCommandPeer(BlocknetNetworkParameters parameters) {
        return freeCommandPeer(parameters, 51);
    }

    private static TestPeer freeCommandPeer(
            BlocknetNetworkParameters parameters, int xrouterVersion) {
        org.bitcoinj.core.Context.propagate(new org.bitcoinj.core.Context(parameters));
        TestPeer peer = new TestPeer(parameters);
        peer.setServiceNode(ping(xrouterVersion));
        XRouterConfiguration config =
                new XRouterConfiguration(
                        """
                        [Main]
                        host=sn.example.org
                        port=42114
                        wallets=BLOCK

                        [xrGetBlockCount]
                        fee=0
                        """);
        config.parseConfig();
        peer.setxRouterConfiguration(config);
        return peer;
    }

    private static void check(boolean condition, String message) {
        org.junit.jupiter.api.Assertions.assertTrue(condition, message);
    }

    @Test
    void initBuildsTheSigningKeyAndPacketBuilder() {
        CoinInstance coin = initializedBlocknet();

        assertNotNull(coin.getKeyHandler(), "the XRouter signing key must be built at init");
        assertNotNull(coin.getXRouterPacketManager(), "the packet builder must be built at init");
        check(coin.hasXRouter(), "Blocknet carries the p2p parameters");
    }

    @Test
    void aPacketBuiltByTheDaemonVerifiesAgainstItsOwnPublicKey() {
        CoinInstance coin = initializedBlocknet();
        KeyHandler keys = coin.getKeyHandler();
        XRouterPacketManager packets = coin.getXRouterPacketManager();
        TestPeer peer = freeCommandPeer(coin.getBlocknetNetworkParameters());

        XRouterMessage message =
                packets.getXrGetBlockCount(
                        new XRouterPacketManager.XRouterRequest(
                                peer,
                                "00000000-0000-0000-0000-000000000001",
                                keys.getBaseECKey(),
                                keys.getPublicKey()),
                        "BLOCK");

        assertNotNull(message, "the packet manager must build a request");
        check(
                verifies(message.bitcoinSerialize(), keys.getPublicKey()),
                "the node rejects a packet whose signature does not verify against its header key");
    }

    @Test
    void thePacketCarriesTheVersionTheNodeAnnounced() {
        CoinInstance coin = initializedBlocknet();
        KeyHandler keys = coin.getKeyHandler();
        XRouterPacketManager packets = coin.getXRouterPacketManager();
        TestPeer peer = freeCommandPeer(coin.getBlocknetNetworkParameters(), 51);

        XRouterMessage message =
                packets.getXrGetBlockCount(
                        new XRouterPacketManager.XRouterRequest(
                                peer,
                                "00000000-0000-0000-0000-000000000003",
                                keys.getBaseECKey(),
                                keys.getPublicKey()),
                        "BLOCK");

        byte[] packet = message.bitcoinSerialize();
        int cursor = compactSizeLength(packet[0] & 0xff);
        assertEquals(
                51, littleEndianInt(packet, cursor), "the packet must carry the peer's version");
    }

    @Test
    void aPeerThatAnnouncedNoVersionIsNotSentAPacket() {
        CoinInstance coin = initializedBlocknet();
        KeyHandler keys = coin.getKeyHandler();
        XRouterPacketManager packets = coin.getXRouterPacketManager();
        TestPeer peer = freeCommandPeer(coin.getBlocknetNetworkParameters(), 0);

        XRouterPacketManager.XRouterRequest request =
                new XRouterPacketManager.XRouterRequest(
                        peer,
                        "00000000-0000-0000-0000-000000000004",
                        keys.getBaseECKey(),
                        keys.getPublicKey());

        check(
                throwsPacketVersionFailure(() -> packets.getXrGetBlockCount(request, "BLOCK")),
                "a peer that announced no version must not be sent a packet that would be"
                        + " rejected");
    }

    private static boolean throwsPacketVersionFailure(Runnable build) {
        try {
            build.run();
            return false;
        } catch (IllegalStateException error) {
            return error.getMessage().contains("no XRouter version");
        }
    }

    private static int littleEndianInt(byte[] bytes, int offset) {
        return (bytes[offset] & 0xff)
                | (bytes[offset + 1] & 0xff) << 8
                | (bytes[offset + 2] & 0xff) << 16
                | (bytes[offset + 3] & 0xff) << 24;
    }

    @Test
    void theSignedPacketReachesThePeersWriteTarget() {
        CoinInstance coin = initializedBlocknet();
        KeyHandler keys = coin.getKeyHandler();
        XRouterPacketManager packets = coin.getXRouterPacketManager();
        TestPeer peer = freeCommandPeer(coin.getBlocknetNetworkParameters());
        CapturingWriteTarget target = new CapturingWriteTarget();
        peer.attach(target);

        XRouterMessage message =
                packets.getXrGetBlockCount(
                        new XRouterPacketManager.XRouterRequest(
                                peer,
                                "00000000-0000-0000-0000-000000000002",
                                keys.getBaseECKey(),
                                keys.getPublicKey()),
                        "BLOCK");
        peer.sendMessage(message);

        assertEquals(1, target.writes.size(), "the request must be written once");
        byte[] wire = target.writes.get(0);
        byte[] framing =
                Arrays.copyOfRange(wire, 0, wire.length - message.bitcoinSerialize().length);
        assertArrayEquals(
                message.bitcoinSerialize(),
                Arrays.copyOfRange(wire, framing.length, wire.length),
                "the bytes on the wire must be the serialized packet after the framing header");
        check(
                containsCommand(framing, "xrouter"),
                "the framing header must name the xrouter command");
    }

    /**
     * The node's verification: hash the packet with the signature zeroed, check the compact sig.
     */
    private static boolean verifies(byte[] packet, ECKey publicKey) {
        int prefixLength = compactSizeLength(packet[0] & 0xff);
        byte[] signed = Arrays.copyOfRange(packet, prefixLength, packet.length);
        byte[] signature =
                Arrays.copyOfRange(signed, SIGNATURE_OFFSET, SIGNATURE_OFFSET + SIGNATURE_LENGTH);
        Arrays.fill(signed, SIGNATURE_OFFSET, SIGNATURE_OFFSET + SIGNATURE_LENGTH, (byte) 0);

        Sha256Hash hash = Sha256Hash.wrap(Sha256Hash.hash(signed));
        BigInteger r = new BigInteger(1, Arrays.copyOfRange(signature, 0, 32));
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(signature, 32, 64));
        return publicKey.verify(hash, new ECKey.ECDSASignature(r, s));
    }

    private static int compactSizeLength(int firstByte) {
        if (firstByte < 253) {
            return 1;
        }
        return firstByte == 253 ? 3 : firstByte == 254 ? 5 : 9;
    }

    /** The wire header's command field is the 12 bytes after the 4-byte magic. */
    private static boolean containsCommand(byte[] wire, String command) {
        byte[] needle = command.getBytes(StandardCharsets.US_ASCII);
        for (int i = 4; i <= 4 + 12 - needle.length; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length; j++) {
                if (wire[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }
}
