package io.xlite.daemon.app.net.xcloud;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;

import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * One provider endpoint, probed over the {@code /xrs} HTTP surface.
 *
 * <p>The probe asks {@code /xrs/adapter} for the coin's identity and the index tip and keeps the
 * answer as the provider's status. It never retries on its own: the pool schedules the next probe,
 * so a provider that comes back is picked up by the same path that discovered it.
 */
class ProviderProbe {

    @FunctionalInterface
    interface Listener {
        void onProbeChanged(ProviderProbe probe);
    }

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private static final int PUBKEY_PREVIEW = 8;

    private final ProviderEndpoint endpoint;
    private final ChainClient client;
    private final Listener listener;
    private final ExecutorService executor;
    private final AtomicBoolean probing = new AtomicBoolean();

    private volatile ProviderStatus status = ProviderStatus.PROBING;
    private volatile String genesis;
    private volatile int indexHeight;
    private volatile String detail;
    private volatile boolean closed;
    private volatile long lastStartMillis;

    ProviderProbe(
            ProviderEndpoint endpoint,
            String ticker,
            ProviderPool.ClientFactory clients,
            Listener listener) {
        this(endpoint, clients.create(endpoint, ticker), listener);
    }

    /** Test seam: probe an already constructed client without touching the network. */
    ProviderProbe(ProviderEndpoint endpoint, ChainClient client, Listener listener) {
        this.endpoint = endpoint;
        this.client = client;
        this.listener = listener;
        this.executor =
                Executors.newSingleThreadExecutor(
                        runnable -> daemonThread(runnable, "probe-" + endpoint.pubkeyHex()));
    }

    void start() {
        if (closed || !probing.compareAndSet(false, true)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastStartMillis < ProviderPool.MIN_RECHECK_MILLIS && lastStartMillis != 0) {
            probing.set(false);
            return;
        }
        lastStartMillis = now;
        executor.execute(() -> {
            try {
                probe();
            } finally {
                probing.set(false);
            }
        });
    }

    private void probe() {
        ProviderStatus previousStatus = status;
        String previousGenesis = genesis;
        int previousHeight = indexHeight;
        try {
            ChainClient.Ping ping = client.ping();
            genesis = ping.genesis();
            indexHeight = ping.indexHeight();
            status = ping.inSync() ? ProviderStatus.READY : ProviderStatus.SYNCING;
            detail = ping.inSync() ? null : "index not in sync";
        } catch (XCloudException error) {
            status = classify(error);
            detail = error.getMessage();
        } catch (RuntimeException error) {
            status = ProviderStatus.UNREACHABLE;
            detail = error.getMessage();
        }
        if (closed) {
            status = ProviderStatus.CLOSED;
            return;
        }
        if (status != previousStatus
                || !Objects.equals(genesis, previousGenesis)
                || indexHeight != previousHeight) {
            log(previousStatus);
            listener.onProbeChanged(this);
        }
    }

    private void log(ProviderStatus previousStatus) {
        String message =
                "[provider] "
                        + preview()
                        + " "
                        + endpoint.baseUrl()
                        + " "
                        + previousStatus
                        + " -> "
                        + status;
        if (status == ProviderStatus.READY) {
            LOGGER.fine(message);
        } else {
            LOGGER.info(() -> message + (detail == null ? "" : " (" + detail + ")"));
        }
    }

    private String preview() {
        String pubkey = endpoint.pubkeyHex();
        if (pubkey == null) {
            return "?";
        }
        return pubkey.length() <= PUBKEY_PREVIEW
                ? pubkey
                : pubkey.substring(0, PUBKEY_PREVIEW) + "…";
    }

    ProviderEndpoint endpoint() {
        return endpoint;
    }

    ChainClient client() {
        return client;
    }

    ProviderStatus status() {
        return status;
    }

    String genesis() {
        return genesis;
    }

    /** The index height this provider last reported; 0 before its first answer. */
    int indexHeight() {
        return indexHeight;
    }

    String detail() {
        return detail;
    }

    boolean isReady() {
        return status == ProviderStatus.READY;
    }

    void close() {
        closed = true;
        status = ProviderStatus.CLOSED;
        executor.shutdownNow();
    }

    /** A refused call: the endpoint is alive but must not be sent to until the window resets. */
    void throttle(String reason) {
        if (closed) {
            return;
        }
        ProviderStatus previous = status;
        status = ProviderStatus.THROTTLED;
        detail = reason;
        if (status != previous) {
            listener.onProbeChanged(this);
        }
    }

    /** The provider answered, but for another chain; it stays out until a probe hears otherwise. */
    void disagree() {
        if (closed || status == ProviderStatus.WRONG_CHAIN) {
            return;
        }
        status = ProviderStatus.WRONG_CHAIN;
        detail = "serves another chain";
    }

    /**
     * Maps a failed ping to the reason the endpoint cannot serve the coin.
     *
     * <p>A missing route is a service that does not fit xCloud; a proxy 5xx is its upstream
     * indexer; a refused connection is the coin backend behind the proxy. Everything else is merely
     * unreachable.
     */
    static ProviderStatus classify(XCloudException error) {
        if (error == null) {
            return ProviderStatus.UNREACHABLE;
        }
        if (error.isThrottled()) {
            return ProviderStatus.THROTTLED;
        }
        if (isServiceAbsent(error)) {
            return ProviderStatus.SERVICE_ABSENT;
        }
        if (isUpstreamDown(error)) {
            return ProviderStatus.UPSTREAM_DOWN;
        }
        if (isCoinDown(error)) {
            return ProviderStatus.COIN_DOWN;
        }
        return ProviderStatus.UNREACHABLE;
    }

    private static boolean isServiceAbsent(XCloudException error) {
        return error.code() == -32601 || error.httpStatus() == 404;
    }

    private static boolean isUpstreamDown(XCloudException error) {
        return error.httpStatus() == 502 || error.httpStatus() == 503 || error.httpStatus() == 504;
    }

    private static boolean isCoinDown(XCloudException error) {
        String message = error.getMessage() == null ? "" : error.getMessage();
        return error.httpStatus() == 0
                && (message.contains("Connection refused") || message.contains("Connect"));
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }
}
