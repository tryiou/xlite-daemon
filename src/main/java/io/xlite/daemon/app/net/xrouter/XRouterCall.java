package io.xlite.daemon.app.net.xrouter;

import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;

import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;
import io.xlite.daemon.app.net.protocols.blocknet.listeners.BlocknetOnXRouterMessageReceivedListener;

import org.bitcoinj.utils.Threading;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * One XRouter call over a Blocknet peer connection, answered by the reply whose UUID matches.
 *
 * <p>The request is built and signed by {@link XRouterPacketManager}, sent on the peer, and the
 * caller waits until the matching reply arrives or the deadline passes. The listener is removed on
 * every exit, so a timeout cannot leak a registration into the next call.
 */
public final class XRouterCall {

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    private final BlocknetPeer peer;
    private final int timeoutSeconds;

    public XRouterCall(BlocknetPeer peer) {
        this(peer, DEFAULT_TIMEOUT_SECONDS);
    }

    XRouterCall(BlocknetPeer peer, int timeoutSeconds) {
        this.peer = peer;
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
            // A failed write completes the future exceptionally; without a callback that failure
            // would surface only as a silent timeout.
            Futures.addCallback(
                    peer.sendMessage(message),
                    new FutureCallback<Object>() {
                        @Override
                        public void onSuccess(Object result) {}

                        @Override
                        public void onFailure(Throwable failure) {
                            LOGGER.finer(() ->
                                    "[xrouter-call] write failed for " + uuid + ": " + failure);
                            latch.countDown();
                        }
                    },
                    Threading.SAME_THREAD);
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
}
