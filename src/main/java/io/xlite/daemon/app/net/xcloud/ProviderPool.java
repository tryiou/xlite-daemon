package io.xlite.daemon.app.net.xcloud;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;
import io.xlite.daemon.app.net.xrouter.UnsupportedVersionException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * Every discovered provider for one coin, and the set of them that may serve its data.
 *
 * <p>A provider serves when its probe is ready, its genesis matches the quorum's, and its index tip
 * is within {@link #SYNC_LAG_BLOCKS} of the highest reported. Reads rotate across that set.
 */
public class ProviderPool implements ProviderProbe.Listener, ChainReader {

    /** Called when the serving set becomes non-empty, or empty again. */
    public interface Listener {
        void onReady();

        void onLost();
    }

    /** Safety cap: the current network has three clearnet XRouter nodes, not eighty. */
    public static final int DEFAULT_MAX_PROVIDERS = 8;

    /** How far an index may trail the highest reported tip and still serve. */
    public static final int SYNC_LAG_BLOCKS = ChainClient.SYNC_LAG_BLOCKS;

    /** A failed read asks its provider to re-probe, but never more often than this. */
    static final long MIN_RECHECK_MILLIS = 5_000;

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    /** Builds the client a probe reads a provider through. */
    @FunctionalInterface
    public interface ClientFactory {
        ChainClient create(ProviderEndpoint endpoint, String ticker);
    }

    private final String ticker;
    private final int maxProviders;
    private final ClientFactory clients;
    private final Object lock = new Object();
    private final Map<String, ProviderProbe> probes = new LinkedHashMap<>();
    private final AtomicInteger rotation = new AtomicInteger();
    private final Map<String, Integer> refusedVersions = new LinkedHashMap<>();
    private volatile Listener listener;
    private volatile boolean closed;
    private volatile boolean servingState;

    private volatile String agreedGenesis;
    private volatile int agreedHeight;
    private volatile GenesisQuorum.Status genesisStatus = GenesisQuorum.Status.UNVERIFIED;

    public ProviderPool(String ticker) {
        this(ticker, DEFAULT_MAX_PROVIDERS, ChainClients::http);
    }

    public ProviderPool(String ticker, ClientFactory clients) {
        this(ticker, DEFAULT_MAX_PROVIDERS, clients);
    }

    ProviderPool(String ticker, int maxProviders) {
        this(ticker, maxProviders, ChainClients::http);
    }

    ProviderPool(String ticker, int maxProviders, ClientFactory clients) {
        this.ticker = ticker;
        this.maxProviders = maxProviders;
        this.clients = clients;
    }

    /**
     * Adds candidates to the pool and starts probing them. Safe to call on every discovery update;
     * known public keys are ignored. It never removes a live provider, because a live session is
     * better evidence than an ageing ping.
     */
    public void updateCandidates(List<ProviderEndpoint> candidates) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            for (ProviderEndpoint endpoint : candidates) {
                if (probes.size() >= maxProviders) {
                    break;
                }
                if (probes.containsKey(endpoint.pubkeyHex()) || refused(endpoint)) {
                    continue;
                }
                try {
                    ProviderProbe probe = createProbe(endpoint);
                    probes.put(endpoint.pubkeyHex(), probe);
                    LOGGER.info(() -> "[provider-" + ticker + "] probing " + endpoint.baseUrl());
                    probe.start();
                } catch (UnsupportedVersionException error) {
                    refusedVersions.put(endpoint.pubkeyHex(), endpoint.xrouterVersion());
                    LOGGER.info(() ->
                            "[provider-"
                                    + ticker
                                    + "] skipping "
                                    + endpoint.baseUrl()
                                    + ": "
                                    + error.getMessage());
                } catch (RuntimeException error) {
                    LOGGER.warning(() ->
                            "[provider-"
                                    + ticker
                                    + "] cannot probe "
                                    + endpoint.baseUrl()
                                    + ": "
                                    + error.getMessage());
                }
            }
        }
    }

    /** Test seam: a pool test supplies a probe that answers without a socket. */
    ProviderProbe createProbe(ProviderEndpoint endpoint) {
        return new ProviderProbe(endpoint, ticker, clients, this);
    }

    /** Whether this node already announced a protocol version it cannot be read over. */
    private boolean refused(ProviderEndpoint endpoint) {
        Integer refused = refusedVersions.get(endpoint.pubkeyHex());
        return refused != null && refused == endpoint.xrouterVersion();
    }

    @Override
    public void onProbeChanged(ProviderProbe probe) {
        Notification notification;
        synchronized (lock) {
            if (closed) {
                return;
            }
            recomputeGenesis();
            recomputeHeights();
            notification = weigh();
        }
        if (notification.lost() != null) {
            notification.lost().onLost();
        }
        if (notification.ready() != null) {
            notification.ready().onReady();
        }
    }

    private record Notification(Listener lost, Listener ready) {}

    /** Reports the serving set gaining or losing its last member. */
    private Notification weigh() {
        boolean serving = !serving().isEmpty();
        if (servingState == serving) {
            return new Notification(null, null);
        }
        servingState = serving;
        Listener current = listener;
        if (!serving) {
            return new Notification(current, null);
        }
        LOGGER.info(() ->
                "[provider-"
                        + ticker
                        + "] serving "
                        + serving().size()
                        + " of "
                        + probes.size()
                        + " provider(s) at height "
                        + agreedHeight
                        + " ("
                        + genesisStatus
                        + ")");
        return new Notification(null, current);
    }

    /** The highest index tip among the providers that agree on the coin's genesis. */
    private void recomputeHeights() {
        int highest = 0;
        for (ProviderProbe probe : probes.values()) {
            if (agreesOnGenesis(probe) && probe.indexHeight() > highest) {
                highest = probe.indexHeight();
            }
        }
        agreedHeight = highest;
    }

    private void recomputeGenesis() {
        Map<String, String> byPubkey = new LinkedHashMap<>();
        for (ProviderProbe probe : probes.values()) {
            if (probe.status() == ProviderStatus.READY && probe.genesis() != null) {
                byPubkey.put(probe.endpoint().pubkeyHex(), probe.genesis());
            }
        }
        GenesisQuorum.Result result = GenesisQuorum.evaluate(byPubkey);
        agreedGenesis = result.genesis();
        if (genesisStatus != result.status()) {
            genesisStatus = result.status();
            if (result.status() == GenesisQuorum.Status.CONFLICT) {
                LOGGER.warning(() ->
                        "[provider-"
                                + ticker
                                + "] providers do not agree on a genesis hash;"
                                + " serving the running set unverified");
            } else {
                LOGGER.info(() -> "[provider-" + ticker + "] genesis " + result.status());
            }
        }
        for (String pubkey : result.dissenters()) {
            ProviderProbe dissenter = probes.get(pubkey);
            if (dissenter != null && dissenter.status() == ProviderStatus.READY) {
                dissenter.disagree();
                LOGGER.warning(() ->
                        "[provider-"
                                + ticker
                                + "] "
                                + dissenter.endpoint().baseUrl()
                                + " serves another chain; excluded");
            }
        }
    }

    private boolean agreesOnGenesis(ProviderProbe probe) {
        return probe.status() == ProviderStatus.READY
                && (agreedGenesis == null || agreedGenesis.equals(probe.genesis()));
    }

    /** Whether this provider's index is close enough to the highest tip to serve reads. */
    private boolean serves(ProviderProbe probe) {
        if (!agreesOnGenesis(probe)) {
            return false;
        }
        return agreedHeight <= 0 || probe.indexHeight() >= agreedHeight - SYNC_LAG_BLOCKS;
    }

    /** The providers a read may go to, in probe order. */
    private List<ProviderProbe> serving() {
        List<ProviderProbe> out = new ArrayList<>();
        for (ProviderProbe probe : probes.values()) {
            if (serves(probe)) {
                out.add(probe);
            }
        }
        return out;
    }

    /** Whether any provider may serve a read right now. */
    @Override
    public boolean hasServing() {
        synchronized (lock) {
            for (ProviderProbe probe : probes.values()) {
                if (serves(probe)) {
                    return true;
                }
            }
            return false;
        }
    }

    private void recheckProbes() {
        List<ProviderProbe> current;
        synchronized (lock) {
            if (closed) {
                return;
            }
            current = new ArrayList<>(probes.values());
        }
        for (ProviderProbe probe : current) {
            if (serves(probe)) {
                continue;
            }
            try {
                probe.start();
            } catch (RuntimeException error) {
                LOGGER.fine(() ->
                        "[provider-"
                                + ticker
                                + "] recheck failed for "
                                + probe.endpoint().baseUrl()
                                + ": "
                                + error.getMessage());
            }
        }
    }

    /** Probes every provider that may not serve, when a reader needs one. */
    public void probeIfNeeded() {
        if (closed || hasServing()) {
            return;
        }
        recheckProbes();
    }

    /** Attaches the listener, replaying a serving set it already missed. */
    public void setListener(Listener newListener) {
        boolean replay;
        synchronized (lock) {
            listener = newListener;
            replay = newListener != null && servingState;
        }
        if (replay) {
            newListener.onReady();
        }
    }

    public String genesis() {
        return agreedGenesis;
    }

    public GenesisQuorum.Status genesisStatus() {
        return genesisStatus;
    }

    /** Secret-free snapshot for the master RPC. */
    public State snapshot() {
        synchronized (lock) {
            List<ProviderState> providers = new ArrayList<>();
            for (ProviderProbe probe : probes.values()) {
                providers.add(
                        new ProviderState(
                                probe.endpoint().pubkeyHex(),
                                probe.endpoint().host(),
                                probe.endpoint().port(),
                                probe.status().name(),
                                probe.isReady(),
                                probe.genesis(),
                                probe.indexHeight(),
                                serves(probe),
                                probe.detail()));
            }
            return new State(agreedGenesis, genesisStatus.name(), agreedHeight, providers);
        }
    }

    /** The pool-wide genesis decision and every probed provider. */
    public record State(
            String genesis, String genesisStatus, int height, List<ProviderState> providers) {
        public State {
            providers = List.copyOf(providers);
        }
    }

    /**
     * Runs {@code operation} against one serving provider, moving on when it fails.
     *
     * <p>The rotation advances on every read, so consecutive reads land on different providers. A
     * refusal that named a window keeps the provider out until that window resets; any other
     * failure asks the provider to answer for itself, because one timeout is not evidence a node is
     * down. The read is retried on the next provider rather than failing.
     */
    @Override
    public <T> T read(Operation<T> operation) throws XCloudException {
        List<ProviderProbe> candidates = rotationOrder();
        if (candidates.isEmpty()) {
            probeIfNeeded();
            throw new XCloudException(
                    0, 0, "no provider for " + ticker + " can serve a read right now", null);
        }
        XCloudException failure = null;
        for (ProviderProbe probe : candidates) {
            try {
                return operation.run(probe.client());
            } catch (XCloudException error) {
                failure = error;
                LOGGER.info(() ->
                        "[provider-"
                                + ticker
                                + "] "
                                + probe.endpoint().baseUrl()
                                + " failed a read: "
                                + error.getMessage());
                recheckAfterFailure(probe, error);
            }
        }
        throw failure;
    }

    /**
     * Lets the probe decide what a failed read means, keeping the provider in service meanwhile.
     */
    private static void recheckAfterFailure(ProviderProbe probe, XCloudException error) {
        if (error.isThrottled()) {
            probe.throttle(error.getMessage());
            return;
        }
        probe.start();
    }

    /** The serving providers, starting at the rotation cursor. */
    private List<ProviderProbe> rotationOrder() {
        synchronized (lock) {
            recomputeGenesis();
            recomputeHeights();
            List<ProviderProbe> candidates = serving();
            if (candidates.isEmpty()) {
                return candidates;
            }
            int start = Math.floorMod(rotation.getAndIncrement(), candidates.size());
            List<ProviderProbe> ordered = new ArrayList<>(candidates.size());
            for (int index = 0; index < candidates.size(); index++) {
                ordered.add(candidates.get((start + index) % candidates.size()));
            }
            return ordered;
        }
    }

    /**
     * Broadcasts a raw transaction through one serving provider.
     *
     * @return the provider's answer
     * @throws XCloudException when no provider accepted it
     */
    public String broadcast(String hex) throws XCloudException {
        return read(client -> client.sendTransaction(hex));
    }

    public void close() {
        List<ProviderProbe> current;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            current = new ArrayList<>(probes.values());
            probes.clear();
            listener = null;
        }
        for (ProviderProbe probe : current) {
            probe.close();
        }
    }
}
