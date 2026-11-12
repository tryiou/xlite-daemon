package io.xlite.daemon.app.net.xcloud;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * All discovered providers for one coin, with one primary and warm standbys.
 *
 * <p>The pool owns the probes and chooses the primary from the endpoints that answered {@code
 * /xrs/adapter} and agree on genesis. Reads go to the primary's {@link XCloudClient}; a transaction
 * broadcast is sent to every healthy provider so a single dead endpoint cannot swallow a send.
 *
 * <p>Genesis is agreed by provider quorum ({@link GenesisQuorum}). A provider on another chain is
 * never promoted. Weak or unverified sets are served and reported, not hidden.
 *
 * <p>There is no probe timer. A probe runs when a reader needs a primary and none is ready, and a
 * failed read demotes the primary. A healthy primary is therefore never re-probed, and an idle
 * wallet costs nothing.
 */
public class ProviderPool implements ProviderProbe.Listener {

    /** Called when the primary appears, disappears or changes. */
    public interface Listener {
        void onReady();

        void onLost();
    }

    /** Safety cap: the current network has three clearnet XRouter nodes, not eighty. */
    public static final int DEFAULT_MAX_PROVIDERS = 8;

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private final String ticker;
    private final int maxProviders;
    private final Object lock = new Object();
    private final Map<String, ProviderProbe> probes = new LinkedHashMap<>();

    private volatile ProviderProbe primary;
    private volatile Listener listener;
    private volatile boolean closed;

    private volatile String agreedGenesis;
    private volatile GenesisQuorum.Status genesisStatus = GenesisQuorum.Status.UNVERIFIED;

    public ProviderPool(String ticker) {
        this(ticker, DEFAULT_MAX_PROVIDERS);
    }

    ProviderPool(String ticker, int maxProviders) {
        this.ticker = ticker;
        this.maxProviders = maxProviders;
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
                if (probes.containsKey(endpoint.pubkeyHex())) {
                    continue;
                }
                try {
                    ProviderProbe probe = createProbe(endpoint);
                    probes.put(endpoint.pubkeyHex(), probe);
                    LOGGER.info("[provider-" + ticker + "] probing " + endpoint.baseUrl());
                    probe.start();
                } catch (RuntimeException error) {
                    LOGGER.warning(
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
        return new ProviderProbe(endpoint, ticker, this);
    }

    @Override
    public void onProbeChanged(ProviderProbe probe) {
        Notification notification;
        synchronized (lock) {
            if (closed) {
                return;
            }
            notification = elect();
        }
        if (notification.lost() != null) {
            notification.lost().onLost();
        }
        if (notification.ready() != null) {
            notification.ready().onReady();
        }
    }

    private record Notification(Listener lost, Listener ready) {}

    /** Recomputes the primary and says which listener events the change requires. */
    private Notification elect() {
        recomputeGenesis();
        ProviderProbe previous = primary;
        if (primary != null && !eligible(primary)) {
            primary = null;
        }
        if (primary == null) {
            ProviderProbe next = firstEligible();
            if (next != null) {
                primary = next;
                LOGGER.info(
                        "[provider-"
                                + ticker
                                + "] primary "
                                + next.endpoint().baseUrl()
                                + " ("
                                + genesisStatus
                                + ")");
            }
        }
        Listener current = listener;
        if (previous == primary || current == null) {
            return new Notification(null, null);
        }
        return new Notification(
                previous == null ? null : current, primary == null ? null : current);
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
                LOGGER.warning(
                        "[provider-"
                                + ticker
                                + "] providers do not agree on a genesis hash;"
                                + " serving the running set unverified");
            } else {
                LOGGER.info("[provider-" + ticker + "] genesis " + result.status());
            }
        }
    }

    private boolean eligible(ProviderProbe probe) {
        return probe.status() == ProviderStatus.READY
                && (agreedGenesis == null || agreedGenesis.equals(probe.genesis()));
    }

    private ProviderProbe firstEligible() {
        for (ProviderProbe probe : probes.values()) {
            if (eligible(probe)) {
                return probe;
            }
        }
        return null;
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
            try {
                probe.start();
            } catch (RuntimeException error) {
                LOGGER.fine(
                        "[provider-"
                                + ticker
                                + "] recheck failed for "
                                + probe.endpoint().baseUrl()
                                + ": "
                                + error.getMessage());
            }
        }
    }

    /**
     * Probes the candidates when no primary is ready.
     *
     * <p>This is the only probe path: a healthy primary is never re-probed, so an idle wallet sends
     * nothing. A probe runs on the probe's own thread, so the caller is not blocked; the primary is
     * elected when an answer arrives.
     */
    public void probeIfNeeded() {
        if (closed || primary != null) {
            return;
        }
        recheckProbes();
    }

    public void setListener(Listener newListener) {
        synchronized (lock) {
            listener = newListener;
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
                                probe == primary,
                                probe.isReady(),
                                probe.genesis(),
                                probe.detail()));
            }
            return new State(agreedGenesis, genesisStatus.name(), providers);
        }
    }

    /** The pool-wide genesis decision and every probed provider. */
    public record State(String genesis, String genesisStatus, List<ProviderState> providers) {
        public State {
            providers = List.copyOf(providers);
        }
    }

    /** The primary's HTTP client, or null while no provider is ready on the agreed chain. */
    public XCloudClient client() {
        ProviderProbe current = primary;
        return current == null ? null : current.client();
    }

    /**
     * Marks the current primary unavailable after a wallet request failed.
     *
     * <p>The next eligible standby is elected immediately; the probe path is the recovery path, not
     * the failure path.
     */
    public void markPrimaryFailed(String reason) {
        ProviderProbe current;
        synchronized (lock) {
            current = primary;
        }
        if (current != null) {
            current.fail(reason);
        }
    }

    /**
     * Marks the current primary throttled: alive, but not to be sent to until the window resets.
     */
    public void markPrimaryThrottled(String reason) {
        ProviderProbe current;
        synchronized (lock) {
            current = primary;
        }
        if (current != null) {
            current.throttle(reason);
        }
    }

    /**
     * Sends a raw transaction to every ready provider on the agreed chain.
     *
     * @return the first successful answer
     * @throws XCloudException when every provider refused or was unreachable
     */
    public String broadcast(String hex) throws XCloudException {
        List<ProviderProbe> healthy = healthy();
        if (healthy.isEmpty()) {
            throw new XCloudException(0, 0, "no provider for " + ticker, null);
        }
        String success = null;
        XCloudException failure = null;
        for (ProviderProbe probe : healthy) {
            try {
                String answer = probe.client().sendTransaction(hex);
                if (success == null) {
                    success = answer;
                }
            } catch (XCloudException error) {
                failure = error;
            }
        }
        if (success != null) {
            return success;
        }
        throw failure == null
                ? new XCloudException(0, 0, "broadcast failed for " + ticker, null)
                : failure;
    }

    private List<ProviderProbe> healthy() {
        synchronized (lock) {
            List<ProviderProbe> out = new ArrayList<>();
            for (ProviderProbe probe : probes.values()) {
                if (eligible(probe)) {
                    out.add(probe);
                }
            }
            return out;
        }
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
            primary = null;
            listener = null;
        }
        for (ProviderProbe probe : current) {
            probe.close();
        }
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }
}
