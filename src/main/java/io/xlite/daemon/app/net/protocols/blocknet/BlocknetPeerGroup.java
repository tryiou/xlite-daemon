package io.xlite.daemon.app.net.protocols.blocknet;

import com.google.common.base.Preconditions;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Uninterruptibles;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.CoinTickerUtils;
import io.xlite.daemon.app.net.discovery.DiscoveryPeer;
import io.xlite.daemon.app.net.discovery.ServiceNodePing;
import io.xlite.daemon.app.net.discovery.ServiceNodeRegistry;
import io.xlite.daemon.app.net.protocols.blocknet.listeners.BlocknetPeerConnectedEventListener;
import io.xlite.daemon.app.net.protocols.blocknet.listeners.BlocknetPeerDisconnectedEventListener;
import io.xlite.daemon.app.net.protocols.blocknet.messages.ServiceNodeMessage;
import io.xlite.daemon.app.net.xrouter.XRouterCommandUtils;
import io.xlite.daemon.app.net.xrouter.XRouterInitialMessagesSentListener;
import io.xlite.daemon.app.net.xrouter.XRouterMessage;
import io.xlite.daemon.app.net.xrouter.XRouterPacketManager;
import io.xlite.daemon.app.util.UTXO;
import io.xlite.daemon.app.util.XRouterConfiguration;

import org.bitcoinj.core.BlockChain;
import org.bitcoinj.core.Message;
import org.bitcoinj.core.PeerAddress;
import org.bitcoinj.utils.ContextPropagatingThreadFactory;
import org.bitcoinj.utils.ListenerRegistration;
import org.bitcoinj.utils.Threading;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

public class BlocknetPeerGroup {
    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private final ListeningScheduledExecutorService executor;

    private final CopyOnWriteArrayList<BlocknetPeer> peers;
    private final CopyOnWriteArrayList<BlocknetPeer> pendingPeers;

    private final ReentrantLock lock = Threading.lock("blocknetpeergroup");
    private final BlocknetBlockingClientManager clientManager;

    /** The repeating reconnect tick, held so {@link #stop()} can cancel it. */
    private ScheduledFuture<?> reconnectTask;

    private static final int MAX_RECONNECTS_PER_HOUR = 30;
    private static final long RECONNECT_INTERVAL_SECONDS = 2;

    /**
     * A config request is retried on the reconnect tick, never sooner; it outlasts the node's own
     * window.
     */
    static final int CONFIG_RETRY_INTERVAL_MILLIS = 60_000;

    /**
     * How many times one connection is asked for its config before it is left to the reconnect
     * path.
     */
    static final int MAX_CONFIG_REQUESTS = 3;

    private CoinInstance blocknetInstance;
    private BlocknetNetworkParameters blocknetNetworkParameters;
    private BlockChain blockChain;
    private ArrayList<BlocknetSeed> blocknetSeeds;

    private final ServiceNodeRegistry serviceNodes = new ServiceNodeRegistry();

    /** Peers whose config-reply listener is attached, so a retry reuses it. */
    private final Set<BlocknetPeer> configListeners = ConcurrentHashMap.newKeySet();

    /**
     * When each peer was last asked for its config, so a retry never lands inside the node's
     * window.
     */
    private final Map<BlocknetPeer, Long> lastConfigRequest = new ConcurrentHashMap<>();

    /** How many config requests each connection has had, so a silent node is not asked forever. */
    private final Map<BlocknetPeer, Integer> configRequests = new ConcurrentHashMap<>();

    private final Runnable onServiceNodePing;

    private ExecutorService threadPool;

    private AtomicInteger activeConnectionCount;

    /**
     * Builds a peer group over the built-in seeds and/or the supplied discovery peers.
     *
     * @param extraPeers peers added on the command line or through the environment
     * @param useDefaultSeeds whether the network's built-in seed nodes are dialled as well
     * @param onServiceNodePing callback after an accepted ping, so provider pools can re-read the
     *     registry
     */
    public BlocknetPeerGroup(
            CoinInstance blocknetInstance,
            BlocknetNetworkParameters blocknetNetworkParameters,
            BlockChain chain,
            List<DiscoveryPeer> extraPeers,
            boolean useDefaultSeeds,
            Runnable onServiceNodePing) {
        this.blocknetInstance = blocknetInstance;
        blocknetInstance.attachBlocknetPeerGroup(this);
        this.blocknetNetworkParameters = blocknetNetworkParameters;
        this.blockChain = chain;
        this.onServiceNodePing = onServiceNodePing;

        peers = new CopyOnWriteArrayList<>();
        pendingPeers = new CopyOnWriteArrayList<>();

        blocknetSeeds = new ArrayList<>();

        if (useDefaultSeeds) {
            for (String ipAddr : blocknetNetworkParameters.getDnsSeeds()) {
                blocknetSeeds.add(new BlocknetSeed(ipAddr, blocknetNetworkParameters.getPort()));
            }
        }
        for (DiscoveryPeer peer : extraPeers) {
            blocknetSeeds.add(new BlocknetSeed(peer.host(), peer.port()));
        }

        Collections.shuffle(blocknetSeeds);

        clientManager = new BlocknetBlockingClientManager();
        executor = createPrivateExecutor();

        clientManager.setConnectTimeoutMillis(1000);

        activeConnectionCount = new AtomicInteger(0);
    }

    private CountDownLatch executorStartupLatch = new CountDownLatch(1);

    protected ListeningScheduledExecutorService createPrivateExecutor() {
        ListeningScheduledExecutorService result =
                MoreExecutors.listeningDecorator(
                        new ScheduledThreadPoolExecutor(
                                1,
                                new ContextPropagatingThreadFactory("BlocknetPeerGroup Thread")));

        result.execute(() -> Uninterruptibles.awaitUninterruptibly(executorStartupLatch));
        return result;
    }

    /**
     * Builds a peer from the constructor-supplied network parameters and chain.
     *
     * <p>Deliberately not {@code @GuardedBy("lock")}: it reads only fields fixed by the
     * constructor, so both {@link #startConnections()} and the reconnect tick may call it. The lock
     * in those callers guards the peer collections, not this construction.
     */
    private BlocknetPeer createPeer(
            BlocknetParameters blocknetNetworkParameters,
            BlockChain chain,
            BlocknetSeed blocknetSeed) {
        PeerAddress peerAddress;
        try {
            peerAddress =
                    new PeerAddress(
                            blocknetNetworkParameters,
                            InetAddress.getByName(blocknetSeed.getAddress()),
                            blocknetSeed.getPort());
        } catch (UnknownHostException e) {
            return null;
        }

        return new BlocknetPeer(blocknetNetworkParameters, chain, peerAddress, blocknetSeed) {};
    }

    private void connectTo(InetSocketAddress inetSocketAddress, BlocknetPeer blocknetPeer) {
        lock.lock();
        try {
            blocknetPeer.getBlocknetSeed().setActivePeer(true);

            blocknetPeer.setTimeoutEnabled(true);
            blocknetPeer.setSocketTimeout(1000);

            blocknetPeer.addConnectedEventListener(Threading.SAME_THREAD, startupListener);
            blocknetPeer.addPeerDisconnectedEventListener(startupListener);
            pendingPeers.add(blocknetPeer);

            LOGGER.finer(
                    "[blocknet-peer-group] Attempting to connect to: "
                            + inetSocketAddress.getHostName());

            try {
                ListenableFuture<SocketAddress> future =
                        clientManager.openConnection(inetSocketAddress, blocknetPeer);
                if (future.isDone()) {
                    Uninterruptibles.getUninterruptibly(future);
                }
            } catch (ExecutionException e) {
                LOGGER.warning("[blocknet] Error connecting to peer" + e.getMessage());
                handlePeerDeath(blocknetPeer);
            }
        } finally {
            lock.unlock();
        }
    }

    private void startConnections() {
        lock.lock();
        try {
            for (BlocknetSeed blocknetSeed : blocknetSeeds) {
                BlocknetPeer blocknetPeer =
                        createPeer(blocknetNetworkParameters, blockChain, blocknetSeed);

                if (blocknetPeer == null) {
                    continue;
                }

                LOGGER.finer(
                        "[blocknet-peer-group] Connecting to "
                                + blocknetPeer.getBlocknetSeed().getAddress()
                                + ":"
                                + blocknetPeer.getBlocknetSeed().getPort());
                connectTo(
                        new InetSocketAddress(
                                blocknetPeer.getBlocknetSeed().getAddress(),
                                blocknetPeer.getBlocknetSeed().getPort()),
                        blocknetPeer);
            }
        } finally {
            lock.unlock();
        }
    }

    // Dormant path: start() is unreachable today (its only call site is
    // commented out in CoinInstance). If ever revived, this must NOT
    // submit a second BackgroundTimerThread — ConsoleMenu already runs
    // the sole timer anchor; a duplicate would double-keepalive and
    // double-schedule log rotation. Daemon factory keeps it from becoming
    // an unplanned liveness anchor.
    private void startBackgroundThreads() {
        threadPool =
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "blocknet-peer-group-bg");
                    t.setDaemon(true);
                    return t;
                });
    }

    private ListenableFuture<Void> startAsync() {
        executorStartupLatch.countDown();

        return executor.submit(() -> {
            try {
                clientManager.startAsync();
                clientManager.awaitRunning();
                startConnections();
                startBackgroundThreads();
                scheduleReconnects();
            } catch (Throwable e) {
                LOGGER.log(Level.WARNING, "[blocknet] Error starting connections", e);
            }
            return null;
        });
    }

    public void start() {
        Futures.getUnchecked(startAsync());
    }

    public void stop() {
        try {
            clientManager.stopAsync();
            // Bounded: this runs from the JVM shutdown hook, so a wedged peer must not be able to
            // hold the process open.
            clientManager.awaitTerminated(10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            LOGGER.warning("[blocknet] peer group did not stop within 10s");
        } catch (Exception e) {
            LOGGER.warning("[blocknet] Error stopping peer group: " + e.getMessage());
        } finally {
            if (reconnectTask != null) {
                reconnectTask.cancel(false);
            }
            if (threadPool != null) {
                threadPool.shutdownNow();
            }
        }
    }

    public void sendMessage(BlocknetPeer blocknetPeer, Message message) {
        if (blocknetPeer == null) {
            LOGGER.finer("[blocknet-peer-group] BlocknetPeer is null!");
            return;
        }

        // The send returns a future; a write that fails asynchronously must not disappear, so it
        // is logged here rather than left to be collected.
        Futures.addCallback(
                blocknetPeer.sendMessage(message),
                new FutureCallback<Object>() {
                    @Override
                    public void onSuccess(Object result) {}

                    @Override
                    public void onFailure(Throwable failure) {
                        LOGGER.fine(
                                "[blocknet-peer-group] send failed to "
                                        + blocknetPeer.getAddress()
                                        + ": "
                                        + failure);
                    }
                },
                Threading.SAME_THREAD);
    }

    private BlocknetPeer getBestConnectedPeer(String currency) {
        return getConnectedPeers().stream()
                .filter(peer -> advertises(peer, currency))
                .min(Comparator.comparing(peer -> peer.getMessagesPendingReply().size()))
                .orElse(null);
    }

    private BlocknetPeer getBestPendingPeer(String currency) {
        return getPendingPeers().stream()
                .filter(peer -> advertises(peer, currency))
                .min(Comparator.comparing(peer -> peer.getMessagesPendingReply().size()))
                .orElse(null);
    }

    /** Whether the node behind {@code peer} advertised this coin in the ping it delivered. */
    private static boolean advertises(BlocknetPeer peer, String currency) {
        if (currency == null || !peer.getHaveConfig().get()) {
            return false;
        }
        ServiceNodePing ping = peer.getServiceNode();
        return ping != null && ping.advertises(currency);
    }

    public BlocknetPeer getBestBlocknetPeer(String currency) {
        BlocknetPeer bestConnectedPeer = getBestConnectedPeer(currency);

        if (bestConnectedPeer == null) {
            return getBestPendingPeer(currency);
        }

        return bestConnectedPeer;
    }

    /** The live connection whose node delivered the ping for {@code pubkeyHex}, or null. */
    public BlocknetPeer getPeerByPubkey(String pubkeyHex) {
        if (pubkeyHex == null) {
            return null;
        }
        BlocknetPeer found = findByPubkey(getConnectedPeers(), pubkeyHex);
        return found != null ? found : findByPubkey(getPendingPeers(), pubkeyHex);
    }

    private static BlocknetPeer findByPubkey(List<BlocknetPeer> candidates, String pubkeyHex) {
        for (BlocknetPeer peer : candidates) {
            ServiceNodePing ping = peer.getServiceNode();
            if (ping != null && pubkeyHex.equalsIgnoreCase(ping.pubkeyHex())) {
                return peer;
            }
        }
        return null;
    }

    public List<BlocknetPeer> getConnectedPeers() {
        lock.lock();
        try {
            return new ArrayList<>(peers);
        } finally {
            lock.unlock();
        }
    }

    private List<BlocknetPeer> getPendingPeers() {
        lock.lock();
        try {
            return new ArrayList<>(pendingPeers);
        } finally {
            lock.unlock();
        }
    }

    private boolean handleServiceNodeMessage(BlocknetPeer peer, ServiceNodeMessage message) {
        String command = message.getCommand().toLowerCase(Locale.ROOT);
        if (!"snr".equals(command) && !"snp".equals(command) && !"snlp".equals(command)) {
            return false;
        }
        ServiceNodePing ping = serviceNodes.accept(message.getPayload());
        if (ping == null) {
            return true;
        }
        peer.setServiceNode(ping);
        LOGGER.fine(
                "[discovery] ping from "
                        + ping.pubkeyHex()
                        + " host="
                        + ping.host()
                        + ":"
                        + ping.port()
                        + " xrouterversion="
                        + ping.xrouterVersion());
        if (onServiceNodePing != null) {
            onServiceNodePing.run();
        }
        // The ping is the only source of the peer's XRouter version, so the config handshake
        // starts here rather than at version completion.
        sendInitialXRouterMessages(peer);
        return true;
    }

    private void sendServiceNodeListRequest(BlocknetPeer peer) {
        try {
            Futures.addCallback(
                    peer.sendCommand("snl", new byte[0]),
                    new FutureCallback<Object>() {
                        @Override
                        public void onSuccess(Object result) {}

                        @Override
                        public void onFailure(Throwable failure) {
                            LOGGER.fine("[discovery] service-node list request failed: " + failure);
                        }
                    },
                    Threading.SAME_THREAD);
            LOGGER.finer("[discovery] requested service-node list from " + peer.getAddress());
        } catch (Exception e) {
            LOGGER.fine("[discovery] could not request service-node list: " + e.getMessage());
        }
    }

    private void sendInitialXRouterMessages(BlocknetPeer peer) {
        requestConfig(peer, System.currentTimeMillis());
    }

    /**
     * Asks the peers that have not answered {@code xrGetConfig} again, on the reconnect tick.
     *
     * <p>A ping starts the handshake once, but a reply can be lost and a node can answer without a
     * configuration. Neither is evidence the node cannot serve, so the request is repeated at an
     * interval longer than the node's own window, and stops at a bound that leaves the rest to the
     * reconnect path rather than pestering a silent node forever.
     *
     * @param candidates the peers worth asking
     * @param nowMillis the instant this tick runs at
     */
    void retryConfigHandshakes(List<BlocknetPeer> candidates, long nowMillis) {
        for (BlocknetPeer peer : candidates) {
            requestConfig(peer, nowMillis);
        }
    }

    private void requestConfig(BlocknetPeer peer, long nowMillis) {
        ServiceNodePing ping = peer.getServiceNode();
        if (peer.getHaveConfig().get() || ping == null || !ping.speaksXRouter()) {
            return;
        }
        Long last = lastConfigRequest.get(peer);
        if (last != null && nowMillis - last < CONFIG_RETRY_INTERVAL_MILLIS) {
            return;
        }
        int asked = configRequests.merge(peer, 1, Integer::sum);
        if (asked > MAX_CONFIG_REQUESTS) {
            LOGGER.info(
                    "[blocknet] peer "
                            + peer.getAddress()
                            + " still has no XRouter config after "
                            + MAX_CONFIG_REQUESTS
                            + " request(s); leaving it to the reconnect path");
            return;
        }
        lastConfigRequest.put(peer, nowMillis);

        CoinInstance activeBlocknetNetwork = blocknetInstance;
        XRouterPacketManager.XRouterRequest request =
                new XRouterPacketManager.XRouterRequest(
                        peer,
                        UUID.randomUUID().toString(),
                        activeBlocknetNetwork.getKeyHandler().getBaseECKey(),
                        activeBlocknetNetwork.getKeyHandler().getPublicKey());
        XRouterMessage configMessage =
                activeBlocknetNetwork.getXRouterPacketManager().getXrGetConfig(request, "self");

        if (configListeners.add(peer)) {
            peer.addXRouterMessageReceivedEventListener((message, original) ->
                    handleInitialXRouterReply(peer, activeBlocknetNetwork, message, original));
        }

        sendMessage(peer, configMessage);
    }

    /** One reply to the initial message burst, dispatched by the command that caused it. */
    private void handleInitialXRouterReply(
            BlocknetPeer peer,
            CoinInstance activeBlocknetNetwork,
            XRouterMessage message,
            XRouterMessage original) {
        Preconditions.checkNotNull(message);
        if (original == null) {
            return;
        }
        int originalCommand = original.getXRouterHeader().getCommand();
        String reply = (String) message.getParsedData().get("reply");

        switch (XRouterCommandUtils.commandIdToString(originalCommand)) {
            case "xrGetConfig":
                applyXRouterConfig(peer, activeBlocknetNetwork, reply);
                return;
            case "xrGetBlockCount":
                applyBlockCount(activeBlocknetNetwork, original, reply);
                return;
            case "xrService":
                applyServiceReply(original, reply);
                return;
            default:
                LOGGER.finer(
                        "[xrouter] WARNING: Core received reply to unexpected packet type."
                                + " This is probably not a bug. Original command: "
                                + XRouterCommandUtils.commandIdToString(originalCommand));
        }
    }

    private void applyXRouterConfig(
            BlocknetPeer peer, CoinInstance activeBlocknetNetwork, String reply) {
        try {
            JSONObject replyJson = new JSONObject(reply);
            if (!replyJson.has("config")) {
                // The peer answered without a configuration: it is not usable, and the
                // readiness marker below must not be set.
                return;
            }
            setXRouterConfig(peer, replyJson);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "[blocknet] unreadable XRouter config from peer", e);
            return;
        }
        markConfigReceived(peer, activeBlocknetNetwork);
    }

    private static void setXRouterConfig(BlocknetPeer peer, JSONObject replyJson) {
        XRouterConfiguration xRouterConfiguration =
                new XRouterConfiguration(replyJson.getString("config"));
        xRouterConfiguration.parseConfig();

        peer.setxRouterConfiguration(xRouterConfiguration);

        if (replyJson.has("plugins")) {
            peer.parsePlugins(replyJson.getJSONObject("plugins"));
        }

        if (peer.getPluginConfig("xrmgetutxos") == null) {
            LOGGER.finer(
                    "[xrouter] ERROR: Node missing required configuration..."
                            + " Falling back to HTTP if no available nodes. ");
            peer.setHasRequiredPlugins(false);
        }
    }

    private static void markConfigReceived(BlocknetPeer peer, CoinInstance activeBlocknetNetwork) {
        if (peer.getHaveConfig().get()) {
            return;
        }
        peer.setHaveConfig(true);
        peer.setPastConnectionSuccess(true);

        for (ListenerRegistration<XRouterInitialMessagesSentListener> registration :
                peer.getInitialMessagesSentListeners()) {
            if (registration.executor == Threading.SAME_THREAD) {
                registration.listener.initialMessagesSent(activeBlocknetNetwork);
            }
        }
    }

    private static void applyBlockCount(
            CoinInstance activeBlocknetNetwork, XRouterMessage original, String reply) {
        try {
            String originalTicker = (String) original.getParsedData().get("currency");
            int blockCount = Integer.parseInt(reply);
            activeBlocknetNetwork.addBlockCount(
                    CoinTickerUtils.stringToTicker(originalTicker), blockCount);
            LOGGER.finer("Blocks for currency " + originalTicker + ": " + reply);
        } catch (RuntimeException e) {
            LOGGER.finer(
                    "[xrouter] ERROR: Error while parsing XRouter reply to xrGetBlockCount!"
                            + " Dumping reply and stack trace.");
            LOGGER.finer(reply);
        }
    }

    private static void applyServiceReply(XRouterMessage original, String reply) {
        String originalCustomCmd = (String) original.getParsedData().get("command");
        try {
            JSONObject replyJson = new JSONObject(reply);
            switch (originalCustomCmd) {
                case "xrmgetutxos":
                    applyUtxosReply(original, replyJson);
                    return;
                case "xrmgetbalance":
                    LOGGER.finer("[xrouter] ERROR: xrmgetbalance is not implemented yet!");
                    return;
                case "xrmgetrawtransaction":
                case "xrmgetrawmempool":
                    return;
                default:
                    LOGGER.finer(
                            "[xrouter] ERROR: Received reply for command we don't recognize!"
                                    + " Original custom command: "
                                    + originalCustomCmd
                                    + ". Dumping reply.");
                    LOGGER.finer(reply);
            }
        } catch (RuntimeException e) {
            LOGGER.finer(
                    "[xrouter] ERROR: Error while parsing XRouter reply to xrService! Original"
                            + " custom command: "
                            + originalCustomCmd
                            + ". Dumping reply and stack trace.");
            LOGGER.finer(reply);
        }
    }

    private static void applyUtxosReply(XRouterMessage original, JSONObject replyJson) {
        if (replyJson.has("error")) {
            LOGGER.finer("[utxo-parser] ERROR: Error while retrieving UTXOs!");
            LOGGER.finer(replyJson.getString("error"));
            return;
        }
        if (!replyJson.has("utxos")) {
            return;
        }
        List<?> originalParams = (List<?>) original.getParsedData().get("params");
        String originalTicker = (String) originalParams.get(0);
        LOGGER.finer(originalTicker);
        CoinTicker coinTicker =
                CoinTickerUtils.stringToTicker(originalTicker.toUpperCase(Locale.ROOT));
        CoinInstance instance = CoinInstance.getInstance(coinTicker);

        JSONArray utxosJson = replyJson.getJSONArray("utxos");
        List<UTXO> utxoList = new ArrayList<>();
        for (int i = 0; i < utxosJson.length(); i++) {
            JSONObject utxoJson = utxosJson.getJSONObject(i);
            LOGGER.finer("[utxo-parser] UTXO " + i + ": " + utxoJson.toString());
            utxoList.add(
                    new UTXO(
                            coinTicker,
                            utxoJson.getString("address"),
                            utxoJson.getString("txhash"),
                            utxoJson.getInt("vout"),
                            utxoJson.getInt("block_number"),
                            UTXO.baseUnitsForTicker(coinTicker, utxoJson.getDouble("value"))));
        }
        instance.processUtxos(utxoList);
    }

    private final class PeerStartupListener
            implements BlocknetPeerConnectedEventListener, BlocknetPeerDisconnectedEventListener {
        @Override
        public void onPeerConnected(BlocknetPeer peer, int peerCount) {
            handleNewPeer(peer, peerCount);
        }

        @Override
        public void onPeerDisconnected(BlocknetPeer peer, int peerCount) {
            handlePeerDeath(peer);
        }
    }

    private final PeerStartupListener startupListener = new PeerStartupListener();

    private void handleNewPeer(final BlocknetPeer peer, int peerCount) {
        lock.lock();
        try {
            pendingPeers.remove(peer);
            peers.add(peer);

            peer.addPreMessageReceivedEventListener((thisPeer, message) -> {
                LOGGER.finer("[blocknet-peer] Message received from peer: " + peer.getAddress());
                if (message instanceof ServiceNodeMessage serviceNodeMessage
                        && handleServiceNodeMessage(peer, serviceNodeMessage)) {
                    return null;
                }
                if (message instanceof XRouterMessage) {
                    LOGGER.finer("[blocknet-peer] XRouter message received.");
                }
                return message;
            });

            sendServiceNodeListRequest(peer);

            LOGGER.finer(
                    "[peer] Peer "
                            + peer.getAddress().toString()
                            + " connected, version handshake done. peerCount = "
                            + peerCount);

            if (!blocknetInstance.hasXRouter()) {
                LOGGER.finer(
                        "[xrouter] WARNING: This network ("
                                + blocknetInstance.getTicker().toString()
                                + ") does not support XRouter. Will attempt to send XRouter"
                                + " messages over active Blocknet network.");
                return;
            }

            peer.addInitialMessagesSentListener(
                    new XRouterInitialMessagesSentListener() {
                        @Override
                        public void initialMessagesSent(CoinInstance instance) {
                            if (instance != blocknetInstance) {
                                return;
                            }

                            peer.removeInitialMessagesSentListener(this);
                        }
                    });

            peer.getBlocknetSeed().resetCounters();
            setActiveConnectionCount(peers.size());
        } finally {
            lock.unlock();
        }
    }

    private void handlePeerDeath(final BlocknetPeer peer) {
        lock.lock();
        try {
            peers.remove(peer);

            if (peer.getHaveConfig().get() || peer.pastConnectionSuccess()) {
                pendingPeers.add(peer);
                LOGGER.finer("[testing ] Peer saved.");
            }

            peer.setHaveConfig(false);
            configListeners.remove(peer);
            lastConfigRequest.remove(peer);
            configRequests.remove(peer);

            BlocknetSeed blocknetSeed = peer.getBlocknetSeed();
            blocknetSeed.incrementFailCounter();
            blocknetSeed.setActivePeer(false);

            LOGGER.finer("[blocknet-peer-group] Peer died: " + blocknetSeed.getAddress());

            setActiveConnectionCount(peers.size());
        } finally {
            lock.unlock();
        }

        peer.close();
    }

    private Runnable attemptReconnects(boolean forceReconnect) {
        return () -> {
            LOGGER.finer(
                    "[blocknet-peer-group] Checking if we can reconnect to any disconnected"
                            + " peers...");

            try {
                retryConfigHandshakes(getConnectedPeers(), System.currentTimeMillis());
                for (BlocknetSeed blocknetSeed : blocknetSeeds) {
                    if (blocknetSeed.isActivePeer()) {
                        continue;
                    }

                    if (blocknetSeed.getLastFailTimeDiff() >= 60) {
                        blocknetSeed.resetCounters();
                    }

                    boolean attemptReconnect =
                            blocknetSeed.getFailCount() <= MAX_RECONNECTS_PER_HOUR
                                    && blocknetSeed.getLastFailTimeDiff()
                                            >= RECONNECT_INTERVAL_SECONDS;

                    if (attemptReconnect || forceReconnect) {
                        LOGGER.finer(
                                "[blocknet-peer-group] Reconnecting to peer: "
                                        + blocknetSeed.getAddress());
                        BlocknetPeer blocknetPeer =
                                createPeer(blocknetNetworkParameters, blockChain, blocknetSeed);

                        if (blocknetPeer == null) {
                            continue;
                        }

                        connectTo(
                                new InetSocketAddress(
                                        blocknetSeed.getAddress(), blocknetSeed.getPort()),
                                blocknetPeer);
                    }
                }
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "[blocknet] peer reconnect cycle failed", e);
            }
        };
    }

    private void scheduleReconnects() {
        reconnectTask =
                executor.scheduleWithFixedDelay(attemptReconnects(false), 0, 60, TimeUnit.SECONDS);
    }

    private void setActiveConnectionCount(int connectionCount) {
        activeConnectionCount.set(connectionCount);
    }

    public AtomicInteger getActiveConnectionProperty() {
        return activeConnectionCount;
    }

    public int getActiveConnectionCount() {
        return activeConnectionCount.get();
    }

    public ServiceNodeRegistry getServiceNodeRegistry() {
        return serviceNodes;
    }
}
