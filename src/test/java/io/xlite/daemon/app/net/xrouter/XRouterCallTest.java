package io.xlite.daemon.app.net.xrouter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;

import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;
import io.xlite.daemon.app.net.protocols.blocknet.listeners.BlocknetOnXRouterMessageReceivedListener;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The request/response correlation: a call resolves on the reply whose UUID matches, fails when no
 * matching reply arrives, and never leaves its listener behind.
 *
 * <p>The peer is mocked and answers synchronously from {@code sendMessage}, so the test needs no
 * socket and no threads.
 */
class XRouterCallTest {

    /** A mocked peer that answers the armed reply as soon as the request is sent. */
    private static final class FakePeer {
        private final BlocknetPeer peer = mock(BlocknetPeer.class);
        private final List<BlocknetOnXRouterMessageReceivedListener> listeners =
                new CopyOnWriteArrayList<>();
        private String replyUuid;
        private String replyPayload;
        private RuntimeException writeFailure;

        FakePeer() {
            doAnswer(
                            invocation -> {
                                listeners.add(invocation.getArgument(0));
                                return null;
                            })
                    .when(peer)
                    .addXRouterMessageReceivedEventListener(
                            any(BlocknetOnXRouterMessageReceivedListener.class));
            doAnswer(
                            invocation -> {
                                listeners.remove(invocation.getArgument(0));
                                return null;
                            })
                    .when(peer)
                    .removeXRouterMessageReceivedEventListener(
                            any(BlocknetOnXRouterMessageReceivedListener.class));
            when(peer.getListener(any(), any(), any()))
                    .thenAnswer(invocation -> {
                        String uuid = invocation.getArgument(0);
                        AtomicReference<String> response = invocation.getArgument(1);
                        CountDownLatch latch = invocation.getArgument(2);
                        return new BlocknetOnXRouterMessageReceivedListener() {
                            @Override
                            public void onXRouterMessageReceived(
                                    XRouterMessage message, XRouterMessage original) {
                                if (message.getXRouterHeader().getUUID().equals(uuid)) {
                                    response.set((String) message.getParsedData().get("reply"));
                                    latch.countDown();
                                    listeners.remove(this);
                                }
                            }
                        };
                    });
            when(peer.sendMessage(any()))
                    .thenAnswer(invocation -> {
                        if (writeFailure != null) {
                            return Futures.immediateFailedFuture(writeFailure);
                        }
                        if (replyUuid != null) {
                            deliver(replyUuid, replyPayload);
                        }
                        return Futures.immediateFuture(null);
                    });
        }

        void arm(String uuid, String payload) {
            this.replyUuid = uuid;
            this.replyPayload = payload;
        }

        /** Makes the next send fail at the transport, as a closed socket would. */
        void failTheWrite() {
            this.writeFailure = new RuntimeException("socket closed");
        }

        private void deliver(String uuid, String payload) {
            XRouterMessage reply = mock(XRouterMessage.class);
            XRouterPacketHeader header = mock(XRouterPacketHeader.class);
            when(reply.getXRouterHeader()).thenReturn(header);
            when(header.getUUID()).thenReturn(uuid);
            Map<String, Object> data = new HashMap<>();
            data.put("reply", payload);
            when(reply.getParsedData()).thenReturn(data);
            for (BlocknetOnXRouterMessageReceivedListener listener : listeners) {
                listener.onXRouterMessageReceived(reply, null);
            }
        }

        BlocknetPeer peer() {
            return peer;
        }

        int listenerCount() {
            return listeners.size();
        }
    }

    @Test
    void aReplyWithTheMatchingUuidResolvesTheCall() throws Exception {
        FakePeer peer = new FakePeer();
        peer.arm("uuid-1", "4110826");

        String reply = new XRouterCall(peer.peer(), 5).exchange(request("uuid-1"));

        assertEquals("4110826", reply, "the reply body is handed back");
        assertEquals(0, peer.listenerCount(), "the listener must be removed after the reply");
    }

    @Test
    void noMatchingReplyTimesOutAndLeavesNoListener() {
        FakePeer peer = new FakePeer();
        peer.arm("other-uuid", "4110826");

        assertThrows(
                XRouterException.class,
                () -> new XRouterCall(peer.peer(), 1).exchange(request("uuid-1")));
        assertEquals(0, peer.listenerCount(), "a timeout must not leak the listener");
    }

    @Test
    void aNullReplyIsRejected() {
        FakePeer peer = new FakePeer();
        peer.arm("uuid-1", null);

        XRouterException error =
                assertThrows(
                        XRouterException.class,
                        () -> new XRouterCall(peer.peer(), 5).exchange(request("uuid-1")));

        assertTrue(
                error.getMessage().contains("empty reply"),
                "the failure names the empty reply, got: " + error.getMessage());
    }

    /**
     * A write that fails at the transport must end the call at once, not park the caller for the
     * whole timeout with no reply coming.
     */
    @Test
    void aFailedWriteEndsTheCallWithoutWaitingForTheDeadline() {
        FakePeer peer = new FakePeer();
        peer.failTheWrite();

        long start = System.nanoTime();
        assertThrows(
                XRouterException.class,
                () -> new XRouterCall(peer.peer(), 30).exchange(request("uuid-1")));
        long elapsedSeconds = (System.nanoTime() - start) / 1_000_000_000L;

        assertTrue(elapsedSeconds < 5, "a failed write must not wait out the 30s deadline");
        assertEquals(0, peer.listenerCount(), "a failed write must not leak the listener");
    }

    private static XRouterMessage request(String uuid) {
        XRouterMessage message = mock(XRouterMessage.class);
        XRouterPacketHeader header = mock(XRouterPacketHeader.class);
        when(message.getXRouterHeader()).thenReturn(header);
        when(header.getUUID()).thenReturn(uuid);
        return message;
    }
}
