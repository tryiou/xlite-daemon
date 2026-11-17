package io.xlite.daemon.app.net.xrouter;

import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;
import io.xlite.daemon.app.net.protocols.blocknet.listeners.BlocknetOnXRouterMessageReceivedListener;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One XRouter call over a Blocknet peer connection, answered by the reply whose UUID matches.
 *
 * <p>The request is built and signed by {@link XRouterPacketManager}, sent on the peer, and the
 * caller waits until the matching reply arrives or the deadline passes. The listener is removed on
 * every exit, so a timeout cannot leak a registration into the next call.
 */
public final class XRouterCall {

    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    private final BlocknetPeer peer;
    private final XRouterPacketManager packetManager;
    private final int timeoutSeconds;

    public XRouterCall(BlocknetPeer peer, XRouterPacketManager packetManager) {
        this(peer, packetManager, DEFAULT_TIMEOUT_SECONDS);
    }

    XRouterCall(BlocknetPeer peer, XRouterPacketManager packetManager, int timeoutSeconds) {
        this.peer = peer;
        this.packetManager = packetManager;
        this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * Sends {@code message} and waits for the reply that carries its UUID.
     *
     * @return the reply payload
     * @throws XRouterException when the send fails, the deadline passes, or the reply is empty
     */
    public String exchange(XRouterMessage message) throws XRouterException {
        if (message == null) {
            throw new XRouterException("no request message");
        }
        String uuid = message.getXRouterHeader().getUUID();
        AtomicReference<String> reply = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        BlocknetOnXRouterMessageReceivedListener listener = peer.getListener(uuid, reply, latch);
        peer.addXRouterMessageReceivedEventListener(listener);
        try {
            peer.sendMessage(message);
            if (!latch.await(timeoutSeconds, TimeUnit.SECONDS)) {
                throw new XRouterException(
                        "no reply for " + uuid + " within " + timeoutSeconds + "s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new XRouterException("interrupted waiting for " + uuid, e);
        } catch (RuntimeException e) {
            throw new XRouterException("cannot send the request: " + e.getMessage(), e);
        } finally {
            peer.removeXRouterMessageReceivedEventListener(listener);
        }
        String answer = reply.get();
        if (answer == null) {
            throw new XRouterException("empty reply for " + uuid);
        }
        return answer;
    }

    public XRouterPacketManager packetManager() {
        return packetManager;
    }
}
