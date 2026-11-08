package io.xlite.daemon.app.net.electrumx;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * All discovered providers for one coin, with one primary and warm standbys.
 *
 * <p>The pool owns the probes, chooses the primary, and forwards the primary's connection and
 * notification events to the history engine. Reads go to the primary; a transaction broadcast is
 * sent to every healthy provider so a single dead endpoint cannot swallow a send.
 *
 * <p>Genesis is agreed by provider quorum ({@link GenesisQuorum}). A provider on another chain is
 * never promoted. Weak or unverified sets are served and reported, not hidden.
 */
public final class ProviderPool implements ElectrumApi, ProviderProbe.Listener {

    /** Safety cap: the current network has three clearnet XRouter nodes, not eighty. */
    public static final int DEFAULT_MAX_PROVIDERS = 8;

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private final String ticker;
    private final int maxProviders;
    private final Object lock = new Object();
    private final Map<String, ProviderProbe> probes = new LinkedHashMap<>();

    private volatile ProviderProbe primary;
    private volatile ElectrumClient.Listener listener;
    private volatile boolean closed;
    private volatile boolean primaryNotified;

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
     * known public keys are ignored. It never removes a connected provider, because a live session
     * is better evidence than an ageing ping.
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
                    ProviderProbe probe = new ProviderProbe(endpoint, ticker, this);
                    probes.put(endpoint.pubkeyHex(), probe);
                    LOGGER.info("[provider-" + ticker + "] probing " + endpoint.baseUrl());
                    probe.start();
                } catch (RuntimeException e) {
                    LOGGER.warning(
                            "[provider-"
                                    + ticker
                                    + "] cannot probe "
                                    + endpoint.baseUrl()
                                    + ": "
                                    + e.getMessage());
                }
            }
        }
    }

    @Override
    public void onProbeChanged(ProviderProbe probe) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            recomputeGenesis();
            if (primary != null && !eligible(primary)) {
                notifyDisconnected();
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
                    notifyConnected();
                }
            }
        }
    }

    private void recomputeGenesis() {
        Map<String, String> byPubkey = new LinkedHashMap<>();
        for (ProviderProbe probe : probes.values()) {
            if (probe.status() == ProviderStatus.WS_OK && probe.genesis() != null) {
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
        return probe.status() == ProviderStatus.WS_OK
                && (agreedGenesis == null || agreedGenesis.equals(probe.genesis()));
    }

    private ProviderProbe firstEligible() {
        for (ProviderProbe probe : probes.values()) {
            if (eligible(probe) && probe.isConnected()) {
                return probe;
            }
        }
        return null;
    }

    private void notifyConnected() {
        ElectrumClient.Listener current = listener;
        if (current != null && primary != null) {
            primaryNotified = true;
            current.onConnected();
        }
    }

    private void notifyDisconnected() {
        ElectrumClient.Listener current = listener;
        if (current != null && primaryNotified) {
            primaryNotified = false;
            current.onDisconnected();
        }
    }

    @Override
    public void onNotification(ProviderProbe probe, String method, JsonArray params) {
        ElectrumClient.Listener current = listener;
        if (current != null && probe == primary) {
            current.onNotification(method, params);
        }
    }

    @Override
    public void setListener(ElectrumClient.Listener newListener) {
        synchronized (lock) {
            listener = newListener;
            if (newListener != null && primary != null && primary.isConnected()) {
                // HistoryEngine.start reconciles once when it attaches to a live session; record
                // that so a later disconnect still closes readiness.
                primaryNotified = true;
            }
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
                                probe.isConnected(),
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

    @Override
    public void start() {
        // Probes start when candidates are added, before the history engine attaches.
    }

    @Override
    public boolean isConnected() {
        ProviderProbe current = primary;
        return current != null && current.isConnected();
    }

    @Override
    public CompletableFuture<JsonElement> request(String method, JsonArray params) {
        ProviderProbe current = primary;
        if (current == null) {
            return CompletableFuture.failedFuture(
                    new ElectrumUnavailableException("no provider for " + ticker));
        }
        return current.request(method, params);
    }

    @Override
    public List<CompletableFuture<JsonElement>> batch(List<Call> calls) {
        ProviderProbe current = primary;
        if (current == null) {
            RuntimeException error = new ElectrumUnavailableException("no provider for " + ticker);
            List<CompletableFuture<JsonElement>> failed = new ArrayList<>();
            for (int index = 0; index < calls.size(); index++) {
                failed.add(CompletableFuture.failedFuture(error));
            }
            return failed;
        }
        return current.batch(calls);
    }

    @Override
    public CompletableFuture<JsonElement> broadcast(JsonArray params) {
        List<ProviderProbe> healthy = healthy();
        if (healthy.isEmpty()) {
            return CompletableFuture.failedFuture(
                    new ElectrumUnavailableException("no provider for " + ticker));
        }
        CompletableFuture<JsonElement> first = new CompletableFuture<>();
        AtomicInteger remaining = new AtomicInteger(healthy.size());
        for (ProviderProbe probe : healthy) {
            probe.request("blockchain.transaction.broadcast", params)
                    .whenComplete((value, error) -> {
                        if (error == null) {
                            first.complete(value);
                        } else if (remaining.decrementAndGet() == 0) {
                            first.completeExceptionally(error);
                        }
                    });
        }
        return first;
    }

    private List<ProviderProbe> healthy() {
        synchronized (lock) {
            List<ProviderProbe> out = new ArrayList<>();
            for (ProviderProbe probe : probes.values()) {
                if (eligible(probe) && probe.isConnected()) {
                    out.add(probe);
                }
            }
            return out;
        }
    }

    @Override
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
}
