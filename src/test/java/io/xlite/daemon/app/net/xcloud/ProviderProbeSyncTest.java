package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;

import org.junit.jupiter.api.Test;

class ProviderProbeSyncTest {

    private static XCloudClient client(boolean inSync) {
        return new XCloudClient("http://127.0.0.1:1", "BLOCK") {
            @Override
            public Ping ping() {
                return new Ping("BLOCK", "genesis", 10, "tip", 10, inSync);
            }
        };
    }

    private static ProviderProbe probe(boolean inSync) throws Exception {
        ProviderProbe probe =
                new ProviderProbe(
                        new ProviderEndpoint("pub", "127.0.0.1", 1, 0),
                        client(inSync),
                        ignored -> {});
        probe.start();
        long deadline = System.currentTimeMillis() + 2_000;
        while (probe.status() == ProviderStatus.PROBING && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        return probe;
    }

    @Test
    void aSyncedIndexIsReady() throws Exception {
        ProviderProbe probe = probe(true);
        try {
            assertEquals(ProviderStatus.READY, probe.status());
            assertTrue(probe.isReady());
        } finally {
            probe.close();
        }
    }

    @Test
    void aCatchingUpIndexIsNotReady() throws Exception {
        ProviderProbe probe = probe(false);
        try {
            assertEquals(ProviderStatus.SYNCING, probe.status());
            assertFalse(probe.isReady());
        } finally {
            probe.close();
        }
    }
}
