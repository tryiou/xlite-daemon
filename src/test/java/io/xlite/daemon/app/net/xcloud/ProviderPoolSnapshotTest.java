package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

class ProviderPoolSnapshotTest {

    private static ProviderEndpoint endpoint(String pubkey) {
        return new ProviderEndpoint(pubkey, "127.0.0.1", 1234, 0, 0);
    }

    @Test
    void anEmptyPoolReportsNoProvidersAndUnverified() {
        ProviderPool pool = new ProviderPool("BLOCK");

        ProviderPool.State state = pool.snapshot();

        assertTrue(state.providers().isEmpty());
        assertEquals("UNVERIFIED", state.genesisStatus());
        assertNull(state.genesis());
        pool.close();
    }

    @Test
    void aReadyProbeBecomesThePrimaryAndNotifiesOnce() {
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

        assertNotNull(pool.client());
        assertEquals("genesis-1", pool.genesis());
        assertEquals(GenesisQuorum.Status.UNVERIFIED, pool.genesisStatus());
        assertEquals(1, ready.get());
        assertEquals(0, lost.get());
        pool.close();
    }

    @Test
    void aLostPrimaryClosesThePoolAndReplacesItWhenItReturns() {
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
        assertNull(pool.client());
        assertEquals(1, lost.get());

        probe.gain();
        pool.onProbeChanged(probe);
        assertNotNull(pool.client());
        assertEquals(2, ready.get());
        pool.close();
    }

    @Test
    void aBroadcastGoesToEveryReadyProviderAndUsesTheFirstAnswer() throws Exception {
        MutablePool pool = new MutablePool();
        FakeClient refused = new FakeClient();
        refused.refuse = true;
        FakeClient accepted = new FakeClient();
        pool.clientFor("p1", refused);
        pool.clientFor("p2", accepted);

        pool.updateCandidates(List.of(endpoint("p1"), endpoint("p2")));

        assertEquals("txid", pool.broadcast("00"));
        assertEquals(List.of("00"), refused.broadcasts);
        assertEquals(List.of("00"), accepted.broadcasts);
        pool.close();
    }

    @Test
    void aBroadcastWithNoHealthyProviderFails() {
        ProviderPool pool = new ProviderPool("BLOCK");

        assertThrows(XCloudException.class, () -> pool.broadcast("00"));
        pool.close();
    }

    @Test
    void aBroadcastThatEveryProviderRefusesFails() {
        MutablePool pool = new MutablePool();
        FakeClient first = new FakeClient();
        first.refuse = true;
        FakeClient second = new FakeClient();
        second.refuse = true;
        pool.clientFor("p1", first);
        pool.clientFor("p2", second);

        pool.updateCandidates(List.of(endpoint("p1"), endpoint("p2")));

        assertThrows(XCloudException.class, () -> pool.broadcast("00"));
        pool.close();
    }

    /** A pool whose probes answer without a socket. */
    private static final class MutablePool extends ProviderPool {
        private final Map<String, FakeClient> clients = new HashMap<>();
        private final Map<String, FakeProbe> probes = new LinkedHashMap<>();

        private MutablePool() {
            super("TEST");
        }

        private void clientFor(String pubkey, FakeClient client) {
            clients.put(pubkey, client);
        }

        private FakeProbe probe(String pubkey) {
            return probes.get(pubkey);
        }

        @Override
        ProviderProbe createProbe(ProviderEndpoint endpoint) {
            FakeClient client = clients.getOrDefault(endpoint.pubkeyHex(), new FakeClient());
            FakeProbe probe = new FakeProbe(endpoint, client, "genesis-1", this);
            probes.put(endpoint.pubkeyHex(), probe);
            return probe;
        }
    }

    private static final class FakeProbe extends ProviderProbe {
        private final FakeClient client;
        private final String genesis;
        private final ProviderPool pool;
        private boolean ready = true;

        private FakeProbe(
                ProviderEndpoint endpoint, FakeClient client, String genesis, ProviderPool pool) {
            super(endpoint, client, pool);
            this.client = client;
            this.genesis = genesis;
            this.pool = pool;
        }

        @Override
        void start() {
            pool.onProbeChanged(this);
        }

        @Override
        XCloudClient client() {
            return client;
        }

        @Override
        ProviderStatus status() {
            return ready ? ProviderStatus.READY : ProviderStatus.UNREACHABLE;
        }

        @Override
        String genesis() {
            return ready ? genesis : null;
        }

        @Override
        boolean isReady() {
            return ready;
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
        private final List<String> broadcasts = new ArrayList<>();
        private boolean refuse;

        private FakeClient() {
            super("http://127.0.0.1:1", "TEST");
        }

        @Override
        public String sendTransaction(String hex) throws XCloudException {
            broadcasts.add(hex);
            if (refuse) {
                throw new XCloudException(0, 0, "refused", null);
            }
            return "txid";
        }
    }
}
