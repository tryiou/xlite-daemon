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

    private DiscoveryService() {}

    public static DiscoveryService getInstance() {
        return INSTANCE;
    }

    /** Starts discovery once the Blocknet coin is configured. Repeated calls are no-ops. */
    public synchronized void start() {
        if (started) {
            return;
        }

        CoinInstance block = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        BlocknetNetworkParameters params =
                block == null ? null : block.getBlocknetNetworkParameters();
        if (params == null) {
            LOGGER.warning("[discovery] Blocknet parameters are not loaded; discovery is idle");
            return;
        }

        BlocknetPeerGroup group = null;
        try {
            Context.propagate(new Context(params));
            group = new BlocknetPeerGroup(block, params, null);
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
     * hint: the pool still has to complete the {@code /ws/<ticker>} handshake. TLS-only nodes are
     * excluded until the wallet can verify their certificates.
     */
    public List<ProviderEndpoint> providersFor(String ticker) {
        long nowSeconds = System.currentTimeMillis() / 1000L;
        List<ProviderEndpoint> out = new ArrayList<>();
        for (ServiceNodePing ping :
                registry().running(nowSeconds, ServiceNodeRegistry.RUNNING_WINDOW_SECONDS)) {
            if (!ping.hasXRouterEndpoint() || ping.tls() || !ping.advertises(ticker)) {
                continue;
            }
            out.add(
                    new ProviderEndpoint(
                            ping.pubkeyHex(), ping.host(), ping.port(), ping.pingTime()));
        }
        out.sort(
                Comparator.comparingLong(ProviderEndpoint::pingTime)
                        .reversed()
                        .thenComparing(ProviderEndpoint::pubkeyHex));
        return out;
    }
}
