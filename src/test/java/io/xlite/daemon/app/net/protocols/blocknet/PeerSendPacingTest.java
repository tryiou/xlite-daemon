package io.xlite.daemon.app.net.protocols.blocknet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.google.common.util.concurrent.Futures;

import io.xlite.daemon.app.coinconfig.CoinConfigRegistry;
import io.xlite.daemon.app.crypto.KeyHandler;
import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.discovery.ServiceNodePing;
import io.xlite.daemon.app.net.xrouter.XRouterMessage;
import io.xlite.daemon.app.net.xrouter.XRouterPacketManager;
import io.xlite.daemon.app.testing.CoinFixture;
import io.xlite.daemon.app.testing.Loopback;
import io.xlite.daemon.app.testing.TestHelper;
import io.xlite.daemon.app.util.XRouterConfiguration;

import org.bitcoinj.core.Context;
import org.bitcoinj.core.PeerAddress;
import org.bitcoinj.net.MessageWriteTarget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Every XRouter packet leaves through the peer's own send, so the spacing the node publishes must
 * be applied there and nowhere else.
 *
 * <p>A node scores a call that arrives inside its window as misbehaviour and answers it anyway, so
 * a wallet that bursts is banned without ever seeing an error.
 */
class PeerSendPacingTest extends TestHelper {

    private static final int LIMIT_MILLIS = 120;

    /** Records the instant each packet reaches the wire. */
    private static final class TimedWriteTarget implements MessageWriteTarget {
        private final List<Long> writtenAt = new ArrayList<>();

        @Override
        public com.google.common.util.concurrent.ListenableFuture writeBytes(byte[] message)
                throws IOException {
            writtenAt.add(System.currentTimeMillis());
            return Futures.immediateFuture(null);
        }

        @Override
        public void closeConnection() {}
    }

    private static final class TestPeer extends BlocknetPeer {
        TestPeer(BlocknetNetworkParameters parameters) {
            super(parameters, null, new PeerAddress(parameters, Loopback.socket(41412)), null);
        }

        void attach(MessageWriteTarget target) {
            this.writeTarget = target;
        }
    }

    @BeforeEach
    void loadConfiguration() {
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
    void release() {
        for (CoinInstance coin : CoinInstance.getCoinInstances()) {
            coin.deinit();
        }
        CoinInstance.getCoinInstances().clear();
        CoinConfigRegistry.resetForTest();
    }

    private static XRouterConfiguration config(int limit) {
        XRouterConfiguration config =
                new XRouterConfiguration(
                        "[Main]\nhost=sn.example.org\nwallets=BLOCK\nclientrequestlimit="
                                + limit
                                + "\n");
        config.parseConfig();
        return config;
    }

    private static ServiceNodePing ping() {
        return new ServiceNodePing(
                "02bb85fa7309090b0dd1eefc6335b9b73a3e0e16131bab8d73cc2349b1b53ed813",
                50,
                1794133781L,
                "sn.example.org",
                42114,
                false,
                List.of("BLOCK"),
                1,
                51);
    }

    @Test
    void twoSendsOnOneCommandReachTheWireApartByTheNodesWindow() throws Exception {
        CoinInstance coin = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        assertNotNull(coin, "BLOCKNET instance");
        char[] password = getPassword().toCharArray();
        try {
            assertNull(coin.init(password, getMnemonic(), false), "Blocknet must initialise");
        } finally {
            Arrays.fill(password, '\0');
        }
        Context.propagate(new Context(coin.getBlocknetNetworkParameters()));

        TestPeer peer = new TestPeer(coin.getBlocknetNetworkParameters());
        peer.setServiceNode(ping());
        peer.setxRouterConfiguration(config(LIMIT_MILLIS));
        TimedWriteTarget target = new TimedWriteTarget();
        peer.attach(target);

        KeyHandler keys = coin.getKeyHandler();
        XRouterPacketManager packets = coin.getXRouterPacketManager();
        for (int i = 0; i < 3; i++) {
            XRouterMessage message =
                    packets.getXrGetBlockCount(
                            new XRouterPacketManager.XRouterRequest(
                                    peer,
                                    UUID.randomUUID().toString(),
                                    keys.getBaseECKey(),
                                    keys.getPublicKey()),
                            "BLOCK");
            Futures.getUnchecked(peer.sendMessage(message));
        }

        assertEquals(3, target.writtenAt.size(), "every packet must reach the wire");
        for (int i = 1; i < target.writtenAt.size(); i++) {
            long gap = target.writtenAt.get(i) - target.writtenAt.get(i - 1);
            org.junit.jupiter.api.Assertions.assertTrue(
                    gap >= 2 * LIMIT_MILLIS,
                    "packet "
                            + i
                            + " left "
                            + gap
                            + "ms after the one before it; the node measures arrival on its"
                            + " own clock, so the published "
                            + LIMIT_MILLIS
                            + "ms window is not enough");
        }
    }

    @Test
    void aNodeThatPublishedNoSpacingDoesNotHoldItsSendsBack() throws Exception {
        CoinInstance coin = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        assertNotNull(coin, "BLOCKNET instance");
        char[] password = getPassword().toCharArray();
        try {
            assertNull(coin.init(password, getMnemonic(), false), "Blocknet must initialise");
        } finally {
            Arrays.fill(password, '\0');
        }
        Context.propagate(new Context(coin.getBlocknetNetworkParameters()));

        TestPeer peer = new TestPeer(coin.getBlocknetNetworkParameters());
        peer.setServiceNode(ping());
        XRouterConfiguration config =
                new XRouterConfiguration("[Main]\nhost=sn.example.org\nwallets=BLOCK\n");
        config.parseConfig();
        peer.setxRouterConfiguration(config);
        TimedWriteTarget target = new TimedWriteTarget();
        peer.attach(target);

        KeyHandler keys = coin.getKeyHandler();
        XRouterPacketManager packets = coin.getXRouterPacketManager();
        for (int i = 0; i < 3; i++) {
            Futures.getUnchecked(
                    peer.sendMessage(
                            packets.getXrGetBlockCount(
                                    new XRouterPacketManager.XRouterRequest(
                                            peer,
                                            UUID.randomUUID().toString(),
                                            keys.getBaseECKey(),
                                            keys.getPublicKey()),
                                    "BLOCK")));
        }

        long span = target.writtenAt.get(target.writtenAt.size() - 1) - target.writtenAt.get(0);
        org.junit.jupiter.api.Assertions.assertTrue(
                span < LIMIT_MILLIS,
                "a node that published no limit is not paced, but the sends were held back by "
                        + span
                        + "ms");
    }
}
