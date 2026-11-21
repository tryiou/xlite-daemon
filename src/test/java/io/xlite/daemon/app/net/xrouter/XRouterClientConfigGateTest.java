package io.xlite.daemon.app.net.xrouter;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeer;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A service call depends on the peer's XRouter configuration, so it is refused until that
 * configuration has arrived; the chain calls are not gated on it, because the packet manager
 * handles a missing config itself.
 */
class XRouterClientConfigGateTest {

    private static BlocknetPeer peerWithConfig(boolean haveConfig) {
        BlocknetPeer peer = mock(BlocknetPeer.class);
        when(peer.getHaveConfig()).thenReturn(new AtomicBoolean(haveConfig));
        when(peer.getAddress()).thenReturn(null);
        return peer;
    }

    /** A KeyHandler whose keys are mocked ECKeys, so no wallet is needed. */
    private static io.xlite.daemon.app.crypto.KeyHandler keys() {
        io.xlite.daemon.app.crypto.KeyHandler keys =
                mock(io.xlite.daemon.app.crypto.KeyHandler.class);
        when(keys.getBaseECKey()).thenReturn(mock(org.bitcoinj.core.ECKey.class));
        when(keys.getPublicKey()).thenReturn(mock(org.bitcoinj.core.ECKey.class));
        return keys;
    }

    /** A packet manager that returns null, so a call that passes the gate fails a known way. */
    private static XRouterPacketManager nullPackets() {
        XRouterPacketManager packets = mock(XRouterPacketManager.class);
        when(packets.getXrService(any(), anyString(), any())).thenReturn(null);
        when(packets.getXrGetBlockCount(any(), anyString())).thenReturn(null);
        return packets;
    }

    @Test
    void aServiceCallWithoutConfigIsRefusedBeforeAnyPacketIsBuilt() {
        XRouterClient client = new XRouterClient(keys(), nullPackets());

        XRouterException error =
                assertThrows(
                        XRouterException.class,
                        () -> client.service(peerWithConfig(false), "adapter", List.of()));

        assertTrue(
                error.getMessage().contains("no XRouter config"),
                "the failure names the missing config, got: " + error.getMessage());
    }

    @Test
    void aServiceCallWithConfigReachesTheSend() {
        XRouterClient client = new XRouterClient(keys(), nullPackets());

        XRouterException error =
                assertThrows(
                        XRouterException.class,
                        () -> client.service(peerWithConfig(true), "adapter", List.of()));

        // It passed the gate; null means the packet manager built nothing to send.
        assertTrue(
                error.getMessage().contains("no request message"),
                "the config gate was passed, got: " + error.getMessage());
    }

    @Test
    void aChainCallIsNotGatedOnConfig() {
        XRouterClient client = new XRouterClient(keys(), nullPackets());

        XRouterException error =
                assertThrows(
                        XRouterException.class,
                        () -> client.getBlockCount(peerWithConfig(false), "BLOCK"));

        assertTrue(
                error.getMessage().contains("no request message"),
                "a chain call is not gated on XRouter config, got: " + error.getMessage());
    }
}
