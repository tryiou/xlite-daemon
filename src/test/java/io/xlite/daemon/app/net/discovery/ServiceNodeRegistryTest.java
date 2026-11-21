package io.xlite.daemon.app.net.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.subgraph.orchid.encoders.Hex;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

class ServiceNodeRegistryTest {

    private static byte[] fixture() throws Exception {
        try (InputStream in =
                ServiceNodeRegistryTest.class.getResourceAsStream("/discovery/local-snlp.hex")) {
            if (in == null) {
                throw new IllegalStateException("missing local-snlp.hex fixture");
            }
            return Hex.decode(new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim());
        }
    }

    @Test
    void keepsOnlyPingsInsideTheRunningWindow() throws Exception {
        ServiceNodeRegistry registry = new ServiceNodeRegistry();
        ServiceNodePing ping = registry.accept(fixture());

        assertEquals(
                1,
                registry.running(ping.pingTime() + 10, 300).size(),
                "a ping inside the window is running");
        assertTrue(
                registry.running(ping.pingTime() + 400, 300).isEmpty(),
                "one outside the window is not");
    }

    @Test
    void anOlderPingDoesNotReplaceANewerOne() throws Exception {
        ServiceNodeRegistry registry = new ServiceNodeRegistry();
        ServiceNodePing first = registry.accept(fixture());
        ServiceNodePing duplicate = registry.accept(fixture());

        assertNull(duplicate, "a ping that is not newer is not a discovery event");
        List<ServiceNodePing> running = registry.running(first.pingTime() + 1, 300);
        assertEquals(1, running.size(), "only the newer ping is kept");
        assertEquals(first.pingTime(), running.get(0).pingTime(), "and it is the original one");
    }
}
