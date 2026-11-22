package io.xlite.daemon.app.net.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.testing.Loopback;

import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.Socket;

/**
 * Pins bind-time port stepping: a port held by another process is skipped, the listener takes the
 * first candidate it can bind, and a single-candidate listener never moves.
 */
public class JSONRPCServerBindStepTest {

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /** Holds a port the way an unrelated process would: listening, no reuse. */
    private static ServerSocket hold(int port) throws Exception {
        return new ServerSocket(port, 1, Loopback.V4);
    }

    @Test
    public void testSecondCandidateIsUsedWhenTheFirstIsHeld() throws Exception {
        int held = freePort();
        JSONRPCServer server =
                new JSONRPCServer(mock(CoinInstance.class), held, Loopback.HOST_V4, 3);
        try (ServerSocket ignored = hold(held)) {
            server.start();
            assertTrue(server.awaitBound(5000), "listener must step to a free candidate");
            assertNotEquals(held, server.port(), "the held port must not be reported as bound");
            assertTrue(
                    server.port() > held && server.port() <= held + 3,
                    "the bound port comes from the candidate window");
            // The listener must actually be reachable on the reported port.
            try (Socket probe = new Socket()) {
                probe.connect(Loopback.socket(server.port()), 2000);
                assertTrue(probe.isConnected(), "the reported port is reachable");
            }
        } finally {
            server.deinit();
            server.join(5000);
        }
    }

    @Test
    public void testSingleCandidateNeverMoves() throws Exception {
        int held = freePort();
        JSONRPCServer server =
                new JSONRPCServer(
                        mock(CoinInstance.class), held, Loopback.HOST_V4, new int[] {held});
        try (ServerSocket ignored = hold(held)) {
            server.start();
            assertFalse(server.awaitBound(2000), "a single candidate must not be replaced");
            assertEquals(held, server.port(), "reported port must stay the requested one");
        } finally {
            server.deinit();
            server.join(5000);
        }
    }

    @Test
    public void testExhaustedWindowFailsWithoutBinding() throws Exception {
        int held = freePort();
        // Hold the base port plus the whole two-port window.
        try (ServerSocket ignoredFirst = hold(held);
                ServerSocket ignoredSecond = hold(held + 1);
                ServerSocket ignoredThird = hold(held + 2)) {
            JSONRPCServer server =
                    new JSONRPCServer(
                            mock(CoinInstance.class),
                            held,
                            Loopback.HOST_V4,
                            new int[] {held, held + 1, held + 2});
            try {
                server.start();
                assertFalse(server.awaitBound(3000), "no candidate was free");
                String state = server.lifecycleState();
                assertTrue(
                        state.contains("bindFailed=true"),
                        "state must record the failure: " + state);
                assertTrue(
                        state.contains("channel=null"), "no channel may be left behind: " + state);
                assertFalse(
                        state.contains("bound=true"),
                        "a failed listener must not claim to be bound: " + state);
            } finally {
                server.deinit();
                server.join(5000);
            }
        }
    }
}
