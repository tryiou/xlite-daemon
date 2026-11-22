package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;
import io.xlite.daemon.app.testing.Loopback;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

class ProviderProbeSyncTest {

    private static XCloudClient client(boolean inSync) {
        return new XCloudClient("http://" + Loopback.HOST_V4 + ":1", "BLOCK") {
            @Override
            public Ping ping() {
                return new Ping("BLOCK", "genesis", 10, 10, inSync);
            }
        };
    }

    private static ProviderProbe probe(boolean inSync) throws Exception {
        ProviderProbe probe =
                new ProviderProbe(
                        new ProviderEndpoint("pub", Loopback.HOST_V4, 1, 0, 51),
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
            assertEquals(ProviderStatus.READY, probe.status(), "a synced index is ready");
            assertTrue(probe.isReady(), "and reports itself usable");
        } finally {
            probe.close();
        }
    }

    @Test
    void aThrottledProbeIsNotReady() throws Exception {
        XCloudClient client =
                new XCloudClient("http://" + Loopback.HOST_V4 + ":1", "BLOCK") {
                    @Override
                    public Ping ping() throws XCloudException {
                        throw new XCloudException(0, 429, "HTTP 429: slow down", null, 30);
                    }
                };
        ProviderProbe probe =
                new ProviderProbe(
                        new ProviderEndpoint("pub", Loopback.HOST_V4, 1, 0, 51),
                        client,
                        ignored -> {});
        try {
            probe.start();
            awaitStatus(probe, ProviderStatus.THROTTLED);
            assertFalse(probe.isReady(), "a throttled probe is not ready");
        } finally {
            probe.close();
        }
    }

    private static void awaitStatus(ProviderProbe probe, ProviderStatus expected)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000;
        while (probe.status() != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, probe.status(), "the probe settled on the awaited status");
    }

    @Test
    void aCatchingUpIndexIsNotReady() throws Exception {
        ProviderProbe probe = probe(false);
        try {
            assertEquals(ProviderStatus.SYNCING, probe.status(), "a catching-up index is syncing");
            assertFalse(probe.isReady(), "and is not ready");
        } finally {
            probe.close();
        }
    }

    @Test
    void aRecheckInsideTheFloorDoesNotProbeAgain() throws Exception {
        AtomicInteger pings = new AtomicInteger();
        XCloudClient client =
                new XCloudClient("http://" + Loopback.HOST_V4 + ":1", "BLOCK") {
                    @Override
                    public Ping ping() {
                        pings.incrementAndGet();
                        return new Ping("BLOCK", "genesis", 10, 10, true);
                    }
                };
        ProviderProbe probe =
                new ProviderProbe(
                        new ProviderEndpoint("pub", Loopback.HOST_V4, 1, 0, 51),
                        client,
                        ignored -> {});
        try {
            probe.start();
            awaitStatus(probe, ProviderStatus.READY);
            long deadline = System.currentTimeMillis() + 300;
            while (System.currentTimeMillis() < deadline) {
                probe.start();
                Thread.sleep(1);
            }
            assertEquals(
                    1,
                    pings.get(),
                    "a failed read must not re-ask the node over and over inside the floor");
        } finally {
            probe.close();
        }
    }
}
