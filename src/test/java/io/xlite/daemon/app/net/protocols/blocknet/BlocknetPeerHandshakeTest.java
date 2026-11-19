package io.xlite.daemon.app.net.protocols.blocknet;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import io.xlite.daemon.app.coinconfig.CoinConfigRegistry;
import io.xlite.daemon.app.net.protocols.blocknet.messages.ServiceNodeMessage;
import io.xlite.daemon.app.net.protocols.blocknet.messages.VersionMessageImpl;
import io.xlite.daemon.app.testing.CoinFixture;
import io.xlite.daemon.app.testing.Loopback;

import org.bitcoinj.core.Context;
import org.bitcoinj.core.Message;
import org.bitcoinj.core.PeerAddress;
import org.bitcoinj.core.Ping;
import org.bitcoinj.core.ProtocolException;
import org.bitcoinj.core.VersionAck;
import org.bitcoinj.core.VersionMessage;
import org.bitcoinj.net.MessageWriteTarget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

/** The handshake decides whether a message may be processed at all. */
class BlocknetPeerHandshakeTest {

    /** A connection with no socket behind it: the handshake is decided before any bytes move. */
    private static final class TestPeer extends BlocknetPeer {
        TestPeer(BlocknetNetworkParameters parameters) {
            super(parameters, new PeerAddress(parameters, Loopback.socket(41412)), null);
            attach(new SilentTarget());
        }

        private void attach(MessageWriteTarget target) {
            this.writeTarget = target;
        }

        void receive(Message message) {
            processMessage(message);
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

    private BlocknetNetworkParameters params;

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
        params = new BlocknetNetworkParameters();
        Context.propagate(new Context(params));
    }

    @AfterEach
    void release() {
        CoinConfigRegistry.resetForTest();
    }

    /** A peer's version message, as the far side sends it once the socket is open. */
    private VersionMessage theirVersion() {
        VersionMessageImpl version = new VersionMessageImpl(params, 0);
        version.clientVersion = BlocknetPeer.MIN_PROTOCOL_VERSION;
        version.localServices = VersionMessage.NODE_NETWORK;
        version.bestHeight = 1_000;
        return version;
    }

    private void completeHandshake(TestPeer peer) {
        peer.receive(theirVersion());
        peer.receive(new VersionAck());
        peer.receive(new Ping(1L));
    }

    @Test
    void theHandshakeFutureCompletesRatherThanFailing() {
        TestPeer peer = new TestPeer(params);
        completeHandshake(peer);

        assertDoesNotThrow(
                () -> Futures.getDone(peer.handshakeFuture()),
                "a handshake that received all three signals must succeed; a failed future still"
                    + " reports isDone(), so a guard that asks only that accepts early messages");
    }

    @Test
    void allThreeSignalsAreNeeded() {
        TestPeer peer = new TestPeer(params);
        peer.receive(theirVersion());
        peer.receive(new VersionAck());

        assertThrows(
                ProtocolException.class,
                () -> peer.receive(new ServiceNodeMessage(params, "snl", new byte[0])),
                "a version and a verack are not the whole handshake: the ping has not arrived");
    }

    @Test
    void aMessageBeforeTheHandshakeIsRejected() {
        TestPeer peer = new TestPeer(params);

        assertThrows(
                ProtocolException.class,
                () -> peer.receive(new ServiceNodeMessage(params, "snl", new byte[0])),
                "a peer that has not completed its handshake has no business sending this");
    }

    @Test
    void aMessageAfterTheHandshakeIsAccepted() {
        TestPeer peer = new TestPeer(params);
        completeHandshake(peer);

        assertDoesNotThrow(
                () -> peer.receive(new ServiceNodeMessage(params, "snl", new byte[0])),
                "the handshake is complete, so the message is for the listeners");
    }
}
