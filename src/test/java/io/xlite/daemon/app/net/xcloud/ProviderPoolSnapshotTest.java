package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;
import io.xlite.daemon.app.net.xrouter.UnsupportedVersionException;
import io.xlite.daemon.app.net.xrouter.XRouterProtocol;
import io.xlite.daemon.app.testing.Loopback;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

class ProviderPoolSnapshotTest {

    private static final int OLD_VERSION = 50;

    /** The providers the pool would answer a read from. */
    private static List<String> servingPubkeys(ProviderPool pool) {
        List<String> out = new ArrayList<>();
        for (ProviderState provider : pool.snapshot().providers()) {
            if (provider.serving()) {
                out.add(provider.pubkeyHex());
            }
        }
        return out;
    }

    private static ProviderEndpoint endpoint(String pubkey) {
        return new ProviderEndpoint(
                pubkey, Loopback.HOST_V4, 1234, 0, XRouterProtocol.SUPPORTED_VERSION);
    }

    private static ProviderEndpoint endpointOn(String pubkey, int version) {
        return new ProviderEndpoint(pubkey, Loopback.HOST_V4, 1234, 0, version);
    }

    @Test
    void anEmptyPoolReportsNoProvidersAndUnverified() {
        ProviderPool pool = new ProviderPool("BLOCK");

        ProviderPool.State state = pool.snapshot();

        assertTrue(state.providers().isEmpty(), "an empty pool serves nothing");
        assertEquals("UNVERIFIED", state.genesisStatus(), "no provider was asked yet");
        assertNull(state.genesis(), "so no genesis is known");
        pool.close();
    }

    @Test
    void aReadyProbeJoinsTheServingSetAndNotifiesOnce() {
        MutablePool pool = new MutablePool();
        AtomicInteger ready = new AtomicInteger();
        AtomicInteger lost = new AtomicInteger();
        pool.setListener(
                new ProviderPool.Listener() {
                    @Override
                    public void onReady() {
                        ready.incrementAndGet();
                    }

                    @Override
                    public void onLost() {
                        lost.incrementAndGet();
                    }
                });

        pool.updateCandidates(List.of(endpoint("p1")));

        assertTrue(pool.hasServing(), "the answering probe serves");
        assertEquals("genesis-1", pool.genesis(), "the pool learned the genesis");
        assertEquals(
                GenesisQuorum.Status.UNVERIFIED,
                pool.genesisStatus(),
                "one provider is not a quorum");
        assertEquals(1, ready.get(), "the listener was told once");
        assertEquals(0, lost.get(), "and heard no loss");
        pool.close();
    }

    @Test
    void aListenerAttachedAfterTheProbeStillLearnsTheServingSet() {
        MutablePool pool = new MutablePool();
        pool.updateCandidates(List.of(endpoint("p1")));

        AtomicInteger ready = new AtomicInteger();
        AtomicInteger lost = new AtomicInteger();
        pool.setListener(
                new ProviderPool.Listener() {
                    @Override
                    public void onReady() {
                        ready.incrementAndGet();
                    }

                    @Override
                    public void onLost() {
                        lost.incrementAndGet();
                    }
                });

        assertTrue(pool.hasServing(), "the earlier probe still counts");
        assertEquals(
                1, ready.get(), "a probe that answered before the listener attached is still news");
        assertEquals(0, lost.get(), "and nothing was lost");
        pool.close();
    }

    @Test
    void aServingTransitionIsLoggedEvenWithNoListenerAttached() {
        MutablePool pool = new MutablePool();
        Logger logger = Logger.getLogger(Logger.GLOBAL_LOGGER_NAME);
        Level previous = logger.getLevel();
        List<String> lines = new ArrayList<>();
        Handler handler =
                new Handler() {
                    @Override
                    public void publish(LogRecord record) {
                        lines.add(record.getMessage());
                    }

                    @Override
                    public void flush() {}

                    @Override
                    public void close() {}
                };
        logger.setLevel(Level.INFO);
        logger.addHandler(handler);
        try {
            pool.updateCandidates(List.of(endpoint("p1")));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previous);
        }

        assertTrue(pool.hasServing(), "the transition is reported without a listener");
        assertTrue(
                lines.stream()
                        .anyMatch(
                                line -> line != null && line.startsWith("[provider-TEST] serving")),
                "a finished probe must report the serving set whatever the listener is doing: "
                        + lines);
        pool.close();
    }

    @Test
    void aLostProviderLeavesTheServingSetAndReturnsWhenItRecovers() {
        MutablePool pool = new MutablePool();
        AtomicInteger ready = new AtomicInteger();
        AtomicInteger lost = new AtomicInteger();
        pool.setListener(
                new ProviderPool.Listener() {
                    @Override
                    public void onReady() {
                        ready.incrementAndGet();
                    }

                    @Override
                    public void onLost() {
                        lost.incrementAndGet();
                    }
                });
        pool.updateCandidates(List.of(endpoint("p1")));
        FakeProbe probe = pool.probe("p1");

        probe.lose();
        pool.onProbeChanged(probe);
        assertFalse(pool.hasServing(), "a lost provider no longer serves");
        assertEquals(1, lost.get(), "the listener heard the loss");

        probe.gain();
        pool.onProbeChanged(probe);
        assertTrue(pool.hasServing(), "a recovered provider serves again");
        assertEquals(2, ready.get(), "and counts as a second ready transition");
        pool.close();
    }

    @Test
    void readsRotateAcrossEveryServingProvider() throws Exception {
        MutablePool pool = new MutablePool();
        pool.clientFor("p1", new FakeClient("one"));
        pool.clientFor("p2", new FakeClient("two"));
        pool.updateCandidates(List.of(endpoint("p1"), endpoint("p2")));

        List<String> seen = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            seen.add(pool.read(client -> ((FakeClient) client).name));
        }

        assertEquals(List.of("one", "two", "one", "two"), seen, "reads must take turns");
        pool.close();
    }

    @Test
    void aFailedReadMovesToTheNextProviderAndKeepsItInService() throws Exception {
        MutablePool pool = new MutablePool();
        FakeClient refusing = new FakeClient("one");
        refusing.refuseReads = true;
        FakeClient answering = new FakeClient("two");
        pool.clientFor("p1", refusing);
        pool.clientFor("p2", answering);
        pool.updateCandidates(List.of(endpoint("p1"), endpoint("p2")));

        assertEquals(
                "two",
                pool.read(client -> {
                    client.blockCount();
                    return ((FakeClient) client).name;
                }),
                "the next provider answered");
        assertTrue(
                servingPubkeys(pool).contains("p1"),
                "one failed read is not evidence a provider is down; its probe decides");
        pool.close();
    }

    @Test
    void aThrottledReadKeepsTheProviderOutUntilItsWindowResets() throws Exception {
        MutablePool pool = new MutablePool();
        FakeClient throttled = new FakeClient("one");
        throttled.throttleReads = true;
        FakeClient answering = new FakeClient("two");
        pool.clientFor("p1", throttled);
        pool.clientFor("p2", answering);
        pool.updateCandidates(List.of(endpoint("p1"), endpoint("p2")));

        assertEquals(
                "two",
                pool.read(client -> {
                    client.blockCount();
                    return ((FakeClient) client).name;
                }),
                "the next provider answered");
        assertFalse(
                servingPubkeys(pool).contains("p1"),
                "a provider that named a rate-limit window must not be sent to until it resets");
        pool.close();
    }

    @Test
    void aReadWithNoServingProviderProbesAndReportsWhy() {
        MutablePool pool = new MutablePool();

        XCloudException error =
                assertThrows(XCloudException.class, () -> pool.read(ChainClient::blockCount));

        assertTrue(
                error.getMessage().contains("no provider for TEST"),
                "the failure says no provider serves, got: " + error.getMessage());
        pool.close();
    }

    @Test
    void aProviderBehindTheAgreedHeightIsNotServed() {
        MutablePool pool = new MutablePool();
        pool.heightFor("p1", 100);
        pool.heightFor("p2", 100 - ProviderPool.SYNC_LAG_BLOCKS);

        pool.updateCandidates(List.of(endpoint("p1"), endpoint("p2")));

        assertEquals(
                List.of("p1", "p2"),
                servingPubkeys(pool),
                "both providers are within the lag window, so both serve");
        pool.close();
    }

    @Test
    void aProviderTooFarBehindTheHighestTipIsNotServed() {
        MutablePool pool = new MutablePool();
        pool.heightFor("p1", 100);
        pool.heightFor("p2", 100 - ProviderPool.SYNC_LAG_BLOCKS - 1);

        pool.updateCandidates(List.of(endpoint("p1"), endpoint("p2")));

        assertEquals(
                List.of("p1"),
                servingPubkeys(pool),
                "an index that trails the agreed height must not answer reads");
        assertEquals(100, pool.snapshot().height(), "the snapshot reports the agreed height");
        pool.close();
    }

    @Test
    void aProviderOnAnotherChainIsNotServed() {
        MutablePool pool = new MutablePool();
        pool.genesisFor("p1", "genesis-1");
        pool.genesisFor("p2", "genesis-1");
        pool.genesisFor("p3", "genesis-other");

        pool.updateCandidates(List.of(endpoint("p1"), endpoint("p2"), endpoint("p3")));

        assertEquals(List.of("p1", "p2"), servingPubkeys(pool), "another chain must not serve");
        assertEquals(
                ProviderStatus.WRONG_CHAIN,
                pool.probe("p3").status(),
                "the probe reports the other chain");
        pool.close();
    }

    @Test
    void aSnapshotNamesEveryProviderAndWhetherItServes() {
        MutablePool pool = new MutablePool();
        pool.updateCandidates(List.of(endpoint("p1")));

        ProviderPool.State state = pool.snapshot();

        assertEquals(1, state.providers().size(), "the snapshot names the one provider");
        ProviderState provider = state.providers().get(0);
        assertEquals("p1", provider.pubkeyHex(), "pubkey");
        assertTrue(provider.serving(), "it answered, so it serves");
        assertTrue(provider.ready(), "and it is ready");
        pool.close();
    }

    @Test
    void aBroadcastGoesToTheProviderTheRotationPickedAndKeepsItsAnswer() throws Exception {
        MutablePool pool = new MutablePool();
        FakeClient first = new FakeClient("first");
        FakeClient second = new FakeClient("second");
        pool.clientFor("p1", first);
        pool.clientFor("p2", second);

        pool.updateCandidates(List.of(endpoint("p1"), endpoint("p2")));

        assertEquals(
                "txid first", pool.broadcast("00"), "the chosen provider's answer is returned");
        assertEquals(List.of("00"), first.broadcasts, "the first provider was sent to");
        assertTrue(second.broadcasts.isEmpty(), "one broadcast goes to one provider");
        pool.close();
    }

    @Test
    void aBroadcastWithNoServingProviderFails() {
        ProviderPool pool = new ProviderPool("BLOCK");

        assertThrows(XCloudException.class, () -> pool.broadcast("00"));
        pool.close();
    }

    @Test
    void aBroadcastThatTheProviderRefusesFails() {
        MutablePool pool = new MutablePool();
        FakeClient refusing = new FakeClient("one");
        refusing.refuse = true;
        pool.clientFor("p1", refusing);

        pool.updateCandidates(List.of(endpoint("p1")));

        assertThrows(XCloudException.class, () -> pool.broadcast("00"));
        pool.close();
    }

    @Test
    void aNodeOnAnotherProtocolVersionIsNotRetriedOnEveryDiscoveryUpdate() {
        MutablePool pool = new MutablePool();

        pool.updateCandidates(List.of(endpointOn("p1", OLD_VERSION)));
        pool.updateCandidates(List.of(endpointOn("p1", OLD_VERSION)));

        assertTrue(
                pool.snapshot().providers().isEmpty(),
                "a node that would answer BAD_VERSION never becomes a provider");
        assertEquals(1, pool.attempts, "the refusal is remembered, not re-attempted every update");
        pool.close();
    }

    @Test
    void aNodeThatUpgradedIsPickedUpOnTheNextDiscoveryUpdate() {
        MutablePool pool = new MutablePool();
        pool.updateCandidates(List.of(endpointOn("p1", OLD_VERSION)));

        pool.updateCandidates(List.of(endpointOn("p1", XRouterProtocol.SUPPORTED_VERSION)));

        assertEquals(
                List.of("p1"),
                servingPubkeys(pool),
                "the refusal is remembered against the version, not the node");
        assertEquals(2, pool.attempts, "a new version is a new claim and is probed again");
        pool.close();
    }

    /** A pool whose probes answer without a socket. */
    private static final class MutablePool extends ProviderPool {
        private final Map<String, FakeClient> clients = new HashMap<>();
        private final Map<String, FakeProbe> probes = new LinkedHashMap<>();
        private final Map<String, String> genesis = new HashMap<>();
        private final Map<String, Integer> heights = new HashMap<>();
        private int attempts;

        private MutablePool() {
            super("TEST");
        }

        private void clientFor(String pubkey, FakeClient client) {
            clients.put(pubkey, client);
        }

        private void genesisFor(String pubkey, String value) {
            genesis.put(pubkey, value);
        }

        private void heightFor(String pubkey, int value) {
            heights.put(pubkey, value);
        }

        private FakeProbe probe(String pubkey) {
            return probes.get(pubkey);
        }

        @Override
        ProviderProbe createProbe(ProviderEndpoint endpoint) {
            attempts++;
            if (endpoint.xrouterVersion() != XRouterProtocol.SUPPORTED_VERSION) {
                throw new UnsupportedVersionException(
                        "speaks XRouter version "
                                + endpoint.xrouterVersion()
                                + ", not "
                                + XRouterProtocol.SUPPORTED_VERSION);
            }
            String pubkey = endpoint.pubkeyHex();
            FakeClient client = clients.getOrDefault(pubkey, new FakeClient(pubkey));
            FakeProbe probe =
                    new FakeProbe(
                            endpoint,
                            client,
                            genesis.getOrDefault(pubkey, "genesis-1"),
                            heights.getOrDefault(pubkey, 100),
                            this);
            probes.put(pubkey, probe);
            return probe;
        }
    }

    private static final class FakeProbe extends ProviderProbe {
        private final FakeClient client;
        private final String genesis;
        private final int height;
        private final ProviderPool pool;
        private boolean ready = true;
        private boolean wrongChain;

        private FakeProbe(
                ProviderEndpoint endpoint,
                FakeClient client,
                String genesis,
                int height,
                ProviderPool pool) {
            super(endpoint, client, pool);
            this.client = client;
            this.genesis = genesis;
            this.height = height;
            this.pool = pool;
        }

        @Override
        void start() {
            pool.onProbeChanged(this);
        }

        @Override
        ChainClient client() {
            return client;
        }

        @Override
        ProviderStatus status() {
            if (wrongChain) {
                return ProviderStatus.WRONG_CHAIN;
            }
            return ready ? ProviderStatus.READY : ProviderStatus.UNREACHABLE;
        }

        @Override
        void disagree() {
            wrongChain = true;
        }

        @Override
        String genesis() {
            return ready ? genesis : null;
        }

        @Override
        int indexHeight() {
            return height;
        }

        @Override
        boolean isReady() {
            return ready;
        }

        @Override
        void throttle(String reason) {
            ready = false;
            wrongChain = false;
        }

        @Override
        void close() {
            ready = false;
        }

        private void lose() {
            ready = false;
        }

        private void gain() {
            ready = true;
        }
    }

    private static final class FakeClient extends XCloudClient {
        private final String name;
        private final List<String> broadcasts = new ArrayList<>();
        private boolean refuse;
        private boolean refuseReads;
        private boolean throttleReads;

        private FakeClient(String name) {
            super("http://127.0.0.1:1", "TEST");
            this.name = name;
        }

        @Override
        public int blockCount() throws XCloudException {
            if (throttleReads) {
                throw new XCloudException(0, 429, "HTTP 429: slow down", null, 30);
            }
            if (refuseReads) {
                throw new XCloudException(0, 0, "refused", null);
            }
            return 100;
        }

        @Override
        public String sendTransaction(String hex) throws XCloudException {
            broadcasts.add(hex);
            if (refuse) {
                throw new XCloudException(0, 0, "refused", null);
            }
            return "txid " + name;
        }
    }
}
