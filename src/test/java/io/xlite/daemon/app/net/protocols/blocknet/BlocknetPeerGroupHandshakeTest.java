package io.xlite.daemon.app.net.protocols.blocknet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import io.xlite.daemon.app.coinconfig.CoinConfigRegistry;
import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.discovery.ServiceNodePing;
import io.xlite.daemon.app.net.xrouter.XRouterCommandUtils;
import io.xlite.daemon.app.net.xrouter.XRouterMessage;
import io.xlite.daemon.app.net.xrouter.XRouterPacer;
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
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The config handshake must be retried: a peer that never answered is not a peer that cannot.
 *
 * <p>A node answers {@code xrGetConfig} once per request. A reply that never arrives, or one that
 * carries no configuration, used to end the handshake for the life of the connection, because the
 * single attempt was recorded and never revisited. Discovery had found the node; the wallet then
 * behaved as if it had not.
 */
class BlocknetPeerGroupHandshakeTest extends TestHelper {

    /** A connection with no socket behind it: the handshake is decided before any bytes move. */
    private static final class TestPeer extends BlocknetPeer {
        TestPeer(BlocknetNetworkParameters parameters) {
            super(parameters, new PeerAddress(parameters, Loopback.socket(41412)), null);
        }

        void attach(MessageWriteTarget target) {
            this.writeTarget = target;
        }
    }

    /** A target that accepts the bytes: nothing here depends on them. */
    private static final class SilentTarget implements MessageWriteTarget {
        @Override
        public ListenableFuture writeBytes(byte[] message) throws IOException {
            return Futures.immediateFuture(null);
        }

        @Override
        public void closeConnection() {}
    }

    /** A clock the handshake test drives, so the config interval costs no wall time. */
    private static final class FakeClock implements XRouterPacer.Clock {
        private long now;

        @Override
        public long millis() {
            return now;
        }

        @Override
        public void sleep(long millis) {
            now += millis;
        }
    }

    private BlocknetNetworkParameters params;
    private BlocknetPeerGroup group;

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
        CoinInstance coin = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        assertNotNull(coin, "the blocknet instance is built");
        char[] password = getPassword().toCharArray();
        try {
            assertNull(coin.init(password, getMnemonic(), false), "a valid mnemonic inits cleanly");
        } finally {
            Arrays.fill(password, '\0');
        }
        Context.propagate(new Context(coin.getBlocknetNetworkParameters()));
        params = coin.getBlocknetNetworkParameters();
        group = new BlocknetPeerGroup(coin, params, List.of(), false, null);
    }

    @AfterEach
    void release() {
        group.stop();
        for (CoinInstance coin : CoinInstance.getCoinInstances()) {
            coin.deinit();
        }
        CoinInstance.getCoinInstances().clear();
        CoinConfigRegistry.resetForTest();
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

    private TestPeer peer() {
        return peerWith(ping());
    }

    private TestPeer peerWith(ServiceNodePing ping) {
        TestPeer peer = new TestPeer(params);
        peer.setServiceNode(ping);
        peer.attach(new SilentTarget());
        peer.usePacer(new XRouterPacer(new FakeClock()));
        peer.setxRouterConfiguration(new XRouterConfiguration("[Main]\nwallets=BLOCK\n"));
        return peer;
    }

    private static int configRequests(BlocknetPeer peer) {
        int count = 0;
        for (XRouterMessage message : peer.getMessagesPendingReply()) {
            if ("xrGetConfig"
                    .equals(
                            XRouterCommandUtils.commandIdToString(
                                    message.getXRouterHeader().getCommand()))) {
                count++;
            }
        }
        return count;
    }

    @Test
    void aPeerWhoseConfigNeverArrivedIsAskedAgainOnALaterTick() {
        TestPeer peer = peer();

        group.retryConfigHandshakes(List.of(peer), 0L);
        assertEquals(1, configRequests(peer), "the first tick must ask once");

        group.retryConfigHandshakes(List.of(peer), BlocknetPeerGroup.CONFIG_RETRY_INTERVAL_MILLIS);
        assertEquals(
                2,
                configRequests(peer),
                "a peer that answered nothing must be asked again, not written off for the life"
                        + " of the connection");
    }

    @Test
    void aHandshakeStillInFlightIsNotAskedTwiceWithinItsInterval() {
        TestPeer peer = peer();

        group.retryConfigHandshakes(List.of(peer), 0L);
        group.retryConfigHandshakes(List.of(peer), 1_000L);

        assertEquals(
                1,
                configRequests(peer),
                "the node scores a second config request inside its window as misbehaviour");
    }

    @Test
    void aPeerThatAnsweredItsConfigIsNeverAskedAgain() {
        TestPeer peer = peer();
        peer.setHaveConfig(true);

        group.retryConfigHandshakes(List.of(peer), 0L);
        group.retryConfigHandshakes(List.of(peer), BlocknetPeerGroup.CONFIG_RETRY_INTERVAL_MILLIS);

        assertEquals(0, configRequests(peer), "a peer with a config is done, not retried forever");
    }

    @Test
    void aSilentPeerIsAskedAtMostTheBoundAndThenLeftToTheReconnectPath() {
        TestPeer peer = peer();
        long step = BlocknetPeerGroup.CONFIG_RETRY_INTERVAL_MILLIS;
        for (int tick = 0; tick <= BlocknetPeerGroup.MAX_CONFIG_REQUESTS; tick++) {
            group.retryConfigHandshakes(List.of(peer), tick * step);
        }

        assertEquals(
                BlocknetPeerGroup.MAX_CONFIG_REQUESTS,
                configRequests(peer),
                "a node that never answers must not be asked on every tick for the life of the"
                        + " connection");
    }

    @Test
    void aPeerThatNeverAdvertisedXRouterIsNotAskedAtAll() {
        TestPeer peer =
                peerWith(
                        new ServiceNodePing(
                                "03bb85fa7309090b0dd1eefc6335b9b73a3e0e16131bab8d73cc2349b1b53ed813",
                                50,
                                1794133781L,
                                "sn.example.org",
                                42114,
                                false,
                                List.of("BLOCK"),
                                1,
                                0));

        group.retryConfigHandshakes(List.of(peer), 0L);

        assertEquals(0, configRequests(peer), "a node without XRouter has nothing to hand over");
        assertFalse(peer.getHaveConfig().get(), "the peer's config flag stays unset");
        assertTrue(peer.getMessagesPendingReply().isEmpty(), "and no reply is left pending");
    }
}
