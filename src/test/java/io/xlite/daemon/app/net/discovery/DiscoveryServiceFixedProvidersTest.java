package io.xlite.daemon.app.net.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.testing.Loopback;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

class DiscoveryServiceFixedProvidersTest {

    @AfterEach
    void reset() {
        DiscoveryService.getInstance().setFixedProviders(List.of());
    }

    @Test
    void fixedEndpointsReplaceTheDiscoveredSet() {
        ProviderEndpoint endpoint = new ProviderEndpoint("", Loopback.HOST_V4, 55744, 0, 0);

        DiscoveryService.getInstance().setFixedProviders(List.of(endpoint));

        assertTrue(DiscoveryService.getInstance().hasFixedProviders(), "the fixed set is in use");
        assertEquals(
                List.of(endpoint),
                DiscoveryService.getInstance().providersFor("BLOCK"),
                "a fixed endpoint serves every coin");
        assertEquals(
                List.of(endpoint),
                DiscoveryService.getInstance().providersFor("DOGE"),
                "including one it was not listed for");
    }

    @Test
    void clearingThemRestoresDiscovery() {
        DiscoveryService.getInstance()
                .setFixedProviders(
                        List.of(new ProviderEndpoint("", Loopback.HOST_V4, 55744, 0, 0)));

        DiscoveryService.getInstance().setFixedProviders(List.of());

        assertFalse(
                DiscoveryService.getInstance().hasFixedProviders(), "discovery is back in charge");
        assertTrue(
                DiscoveryService.getInstance().providersFor("BLOCK").isEmpty(),
                "and no fixed endpoint is served");
    }
}
