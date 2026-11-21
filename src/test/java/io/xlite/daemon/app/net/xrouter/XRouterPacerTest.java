package io.xlite.daemon.app.net.xrouter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.util.XRouterConfiguration;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The outbound spacing: the node scores a call that lands inside its published window as
 * misbehaviour while still answering it, so a burst must be impossible before it leaves here.
 */
class XRouterPacerTest {

    /** A clock the test drives itself, so spacing is asserted in numbers, not in wall time. */
    private static final class FakeClock implements XRouterPacer.Clock {
        private long now;
        private final List<Long> sleeps = Collections.synchronizedList(new ArrayList<>());

        @Override
        public long millis() {
            return now;
        }

        @Override
        public void sleep(long millis) {
            sleeps.add(millis);
            now += millis;
        }
    }

    @Test
    void consecutiveSendsOnOneKeyAreNeverCloserThanTheNodesWindow() throws IOException {
        FakeClock clock = new FakeClock();
        XRouterPacer pacer = new XRouterPacer(clock);
        List<Long> sent = new ArrayList<>();

        for (int i = 0; i < 20; i++) {
            sent.add(pacer.send("BLOCK::xrGetBlockHash", 50, clock::millis));
        }

        for (int i = 1; i < sent.size(); i++) {
            assertTrue(
                    sent.get(i) - sent.get(i - 1) >= 50,
                    "send "
                            + i
                            + " landed "
                            + (sent.get(i) - sent.get(i - 1))
                            + "ms after the one before it, inside the node's 50ms window");
        }
    }

    @Test
    void concurrentSendersOnOneKeyGetDistinctSlotsInOrder() throws Exception {
        FakeClock clock = new FakeClock();
        XRouterPacer pacer = new XRouterPacer(clock);
        int senders = 8;
        ExecutorService pool = Executors.newFixedThreadPool(senders);
        CountDownLatch ready = new CountDownLatch(senders);
        CountDownLatch go = new CountDownLatch(1);
        List<Long> slots = Collections.synchronizedList(new ArrayList<>());
        try {
            for (int i = 0; i < senders; i++) {
                pool.execute(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        slots.add(pacer.send("BLOCK::xrGetBlockCount", 100, clock::millis));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS), "every sender must be waiting");
            go.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "every sender must finish");
        } finally {
            pool.shutdownNow();
        }

        List<Long> ordered = new ArrayList<>(slots);
        Collections.sort(ordered);
        assertEquals(senders, ordered.size(), "every sender landed a slot");
        for (int i = 1; i < ordered.size(); i++) {
            assertTrue(
                    ordered.get(i) - ordered.get(i - 1) >= 100,
                    "two senders landed "
                            + (ordered.get(i) - ordered.get(i - 1))
                            + "ms apart, inside the node's window");
        }
    }

    @Test
    void differentKeysAreNotHeldBackByEachOther() throws IOException {
        FakeClock clock = new FakeClock();
        XRouterPacer pacer = new XRouterPacer(clock);

        pacer.send("BLOCK::xrGetBlockCount", 5_000, clock::millis);
        long other = pacer.send("xrs::adapter", 5_000, clock::millis);

        assertEquals(0, other, "an unrelated command must not wait on another command's window");
        assertTrue(clock.sleeps.isEmpty(), "nothing had to be delayed");
    }

    @Test
    void anUndeclaredLimitDelaysNothing() throws IOException {
        FakeClock clock = new FakeClock();
        XRouterPacer pacer = new XRouterPacer(clock);

        long first =
                pacer.send(
                        "xrGetConfig",
                        XRouterConfiguration.UNDECLARED_CLIENT_REQUEST_LIMIT,
                        clock::millis);
        long second =
                pacer.send(
                        "xrGetConfig",
                        XRouterConfiguration.UNDECLARED_CLIENT_REQUEST_LIMIT,
                        clock::millis);

        assertEquals(first, second, "an undeclared limit leaves the second send immediate");
        assertTrue(clock.sleeps.isEmpty(), "a node that declared no limit is not paced");
    }

    @Test
    void aWalletCommandIsKeyedTheWayTheNodeKeysIt() {
        XRouterPacer.Key key = XRouterPacer.of("xrGetBlockCount", Map.of("currency", "BLOCK"));

        assertEquals(
                "BLOCK::xrGetBlockCount", key.fq(), "currency and command, as the node keys it");
        assertNull(key.plugin(), "a wallet command is not a plugin call");
    }

    @Test
    void aPluginCallIsKeyedByNameAndCarriesTheNameForResolution() {
        XRouterPacer.Key key = XRouterPacer.of("xrService", Map.of("command", "adapter"));

        assertEquals("xrs::adapter", key.fq(), "a plugin call is keyed by the plugin name");
        assertEquals("adapter", key.plugin(), "and keeps the name for resolution");
    }

    @Test
    void aCommandWithNoCurrencyOrPluginIsKeyedOnItsOwnName() {
        assertEquals(
                "xrGetConfig",
                XRouterPacer.of("xrGetConfig", Map.of("addr", "self")).fq(),
                "a call with neither currency nor plugin is keyed on its own name");
    }
}
