package io.xlite.daemon.app.net.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.testing.Loopback;

import org.junit.jupiter.api.Test;

import java.net.ServerSocket;

public class JSONRPCServerPortGateTest {

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    public void testPortBindable_TrueOnFreePort() throws Exception {
        int port = freePort();
        assertTrue(JSONRPCServer.portBindable(Loopback.HOST_V4, port), "a free port is bindable");
    }

    @Test
    public void testPortBindable_FalseWhileHeld() throws Exception {
        int port = freePort();
        try (ServerSocket ignoredHolder = new ServerSocket(port, 1, Loopback.V4)) {
            // A plain listener without SO_REUSEADDR must make the gated
            // probe report the port as not bindable.
            assertFalse(
                    JSONRPCServer.portBindable(Loopback.HOST_V4, port),
                    "a held port is not bindable");
        }
        assertTrue(
                JSONRPCServer.portBindable(Loopback.HOST_V4, port),
                "and is bindable once the holder closes");
    }

    @Test
    public void testAwaitPortBindable_TimesOutWhileHeld() throws Exception {
        int port = freePort();
        try (ServerSocket ignoredHolder = new ServerSocket(port, 1, Loopback.V4)) {
            long t0 = System.currentTimeMillis();
            assertFalse(
                    JSONRPCServer.awaitPortBindable(Loopback.HOST_V4, port, 400),
                    "the wait times out while the port is held");
            assertTrue(
                    System.currentTimeMillis() - t0 >= 350,
                    "and it uses its whole budget rather than giving up early");
        }
    }

    @Test
    public void testAwaitPortBindable_ReturnsOnceReleased() throws Exception {
        int port = freePort();
        try (ServerSocket holder = new ServerSocket(port, 1, Loopback.V4)) {
            // Release after a short delay.
            new Thread(
                            () -> {
                                try {
                                    Thread.sleep(250);
                                    holder.close();
                                } catch (Exception ignored) {
                                    // The holder is closed either way; nothing to report.
                                }
                            })
                    .start();
            long t0 = System.currentTimeMillis();
            assertTrue(
                    JSONRPCServer.awaitPortBindable(Loopback.HOST_V4, port, 3000),
                    "the wait returns once the port is released");
            // Prompt-return proof: success lands well under 2s once released,
            // while a gate that misses the release rides to its 3s deadline.
            assertTrue(
                    System.currentTimeMillis() - t0 < 2000,
                    "and it returns promptly rather than riding to the deadline");
        }
    }

    @Test
    public void testWildcardBindAddress_RefusesWithoutListening() throws Exception {
        // The security property, end to end at the bind site: a wildcard
        // address never becomes a listener, regardless of caller gates.
        int port = freePort();
        JSONRPCServer server = new JSONRPCServer(mock(CoinInstance.class), port, "0.0.0.0");
        server.start();
        long t0 = System.currentTimeMillis();
        assertFalse(server.awaitBound(3000), "a wildcard bind never becomes a listener");
        assertTrue(
                System.currentTimeMillis() - t0 < 2500,
                "and it is refused without waiting for the timeout");
        server.join(5000);
        assertFalse(server.isAlive(), "the refused server is not left running");
        // Nothing listening: the port is still fully bindable.
        assertTrue(
                JSONRPCServer.portBindable(Loopback.HOST_V4, port),
                "nothing took the port, so it is still bindable");
    }

    @Test
    public void testAwaitBound_PromptReturnWhenStopping() throws Exception {
        // A stop request is a terminal state for the wait: burning the full
        // budget and stamping a bind failure on a benign shutdown race is
        // neither prompt nor truthful.
        JSONRPCServer server =
                new JSONRPCServer(mock(CoinInstance.class), freePort(), Loopback.HOST_V4);
        server.deinit();
        long t0 = System.currentTimeMillis();
        assertFalse(server.awaitBound(5000), "a stopped server never reports a bound listener");
        assertTrue(
                System.currentTimeMillis() - t0 < 1000,
                "and the stop is noticed without burning the budget");
    }

    @Test
    public void testAwaitBound_RidesToDeadlineWhilePending() throws Exception {
        // While no terminal state is reached, the wait must keep its budget
        // so a slow but successful rebind is not misread as a failure.
        JSONRPCServer server =
                new JSONRPCServer(mock(CoinInstance.class), freePort(), Loopback.HOST_V4);
        long t0 = System.currentTimeMillis();
        assertFalse(server.awaitBound(400), "a pending server reports no bind before its deadline");
        assertTrue(
                System.currentTimeMillis() - t0 >= 350,
                "and the wait keeps its whole budget instead of failing early");
    }
}
