package io.xlite.daemon.app.net.discovery;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.protocols.blocknet.BlocknetNetworkParameters;
import io.xlite.daemon.app.net.protocols.blocknet.BlocknetPeerGroup;

import org.bitcoinj.core.Context;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/** Owns the Blocknet P2P discovery session used to learn the service-node set. */
public final class DiscoveryService {

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private static final DiscoveryService INSTANCE = new DiscoveryService();
    private static final ServiceNodeRegistry EMPTY = new ServiceNodeRegistry();

    private volatile BlocknetPeerGroup peerGroup;
    private volatile boolean started;

    private final List<DiscoveryPeer> extraPeers = new ArrayList<>();
    private boolean useDefaultSeeds = true;
    private volatile List<ProviderEndpoint> fixedProviders;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    private DiscoveryService() {}

    public static DiscoveryService getInstance() {
        return INSTANCE;
    }

    /**
     * Adds a P2P peer used by the next discovery start.
     *
     * <p>It is an addition, not a replacement: {@link #setUseDefaultSeeds(boolean)} controls the
     * built-in list. Adding a peer while discovery runs takes effect on the next start.
     */
    public synchronized void addPeer(DiscoveryPeer peer) {
        if (peer == null) {
            throw new IllegalArgumentException("peer is null");
        }
        extraPeers.add(peer);
        if (started) {
            LOGGER.warning(
                    () -> "[discovery] added peer " + peer + " applies after the next restart");
        }
    }

    /** Whether discovery also dials the network's built-in seed nodes. */
    public synchronized void setUseDefaultSeeds(boolean value) {
        useDefaultSeeds = value;
    }

    /**
     * Uses exactly these endpoints instead of the discovered network.
     *
     * <p>This is a run mode, not an additional source: P2P discovery is never started, so a run
     * pinned to one node cannot pick up the rest of the network by gossip. An empty list returns
     * the process to normal discovery.
     *
     * @param endpoints endpoints given on the command line
     */
    public synchronized void setFixedProviders(List<ProviderEndpoint> endpoints) {
        if (endpoints == null || endpoints.isEmpty()) {
            fixedProviders = null;
            return;
        }
        fixedProviders = List.copyOf(endpoints);
        LOGGER.info(() ->
                "[discovery] fixed providers: "
                        + fixedProviders.size()
                        + " endpoint(s), P2P discovery disabled");
    }

    /** Whether the process runs against fixed endpoints instead of discovered service nodes. */
    public boolean hasFixedProviders() {
        return fixedProviders != null;
    }

    /** The peers added through the command line and environment, in the order supplied. */
    public synchronized List<DiscoveryPeer> peers() {
        return List.copyOf(extraPeers);
    }

    /** Registers a callback for every accepted service-node ping. */
    public void addListener(Runnable listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private void notifyListeners() {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "[discovery] provider listener failed", e);
            }
        }
    }

    /** Starts discovery once the Blocknet coin is configured. Repeated calls are no-ops. */
    public synchronized void start() {
        if (started) {
            return;
        }
        if (fixedProviders != null) {
            started = true;
            LOGGER.info("[discovery] fixed providers in use; P2P discovery not started");
            return;
        }

        CoinInstance block = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        BlocknetNetworkParameters params =
                block == null ? null : block.getBlocknetNetworkParameters();
        if (params == null) {
            LOGGER.warning("[discovery] Blocknet parameters are not loaded; discovery is idle");
            return;
        }
        if (!useDefaultSeeds && extraPeers.isEmpty()) {
            LOGGER.severe(
                    "[discovery] --noseed is set but no --addnode peer is configured;"
                            + " discovery is idle");
            return;
        }

        BlocknetPeerGroup group = null;
        try {
            Context.propagate(new Context(params));
            group =
                    new BlocknetPeerGroup(
                            block, params, peers(), useDefaultSeeds, this::notifyListeners);
            group.start();
            peerGroup = group;
            started = true;
            LOGGER.info("[discovery] service-node discovery started");
        } catch (RuntimeException e) {
            if (group != null) {
                group.stop();
            }
            LOGGER.log(Level.SEVERE, "[discovery] cannot start service-node discovery", e);
        }
    }

    public synchronized void stop() {
        BlocknetPeerGroup group = peerGroup;
        if (group != null) {
            group.stop();
            peerGroup = null;
        }
        started = false;
    }

    public ServiceNodeRegistry registry() {
        BlocknetPeerGroup group = peerGroup;
        return group == null ? EMPTY : group.getServiceNodeRegistry();
    }

    public Collection<ServiceNodePing> snapshot() {
        return registry().snapshot();
    }

    /**
     * Running service nodes that advertise a wallet endpoint for {@code ticker}. The claim is a
     * hint: the pool still has to answer {@code /xrs/adapter}. TLS-only nodes are excluded until
     * the wallet can verify their certificates.
     */
    public List<ProviderEndpoint> providersFor(String ticker) {
        List<ProviderEndpoint> fixed = fixedProviders;
        if (fixed != null) {
            return fixed;
        }
        long nowSeconds = System.currentTimeMillis() / 1000L;
        List<ProviderEndpoint> out = new ArrayList<>();
        for (ServiceNodePing ping :
                registry().running(nowSeconds, ServiceNodeRegistry.RUNNING_WINDOW_SECONDS)) {
            if (!ping.hasXRouterEndpoint() || ping.tls() || !ping.advertises(ticker)) {
                continue;
            }
            out.add(
                    new ProviderEndpoint(
                            ping.pubkeyHex(),
                            ping.host(),
                            ping.port(),
                            ping.pingTime(),
                            ping.xrouterVersion()));
        }
        out.sort(
                Comparator.comparingLong(ProviderEndpoint::pingTime)
                        .reversed()
                        .thenComparing(ProviderEndpoint::pubkeyHex));
        return out;
    }
}
