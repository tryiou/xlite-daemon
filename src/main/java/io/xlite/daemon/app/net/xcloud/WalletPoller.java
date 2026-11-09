package io.xlite.daemon.app.net.xcloud;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * One batched wallet poll for every coin.
 *
 * <p>The poller is the only place a wallet request is made. It groups the registered engines by
 * provider URL, sends one {@code /xrs/wallet} request per group, and hands the same answer to every
 * engine in that group. A provider therefore sees one request per wallet per tick, independent of
 * the number of coins; a 429 is a backoff, not a lost pass and not a provider demotion.
 */
final class WalletPoller {

    private static final long POLL_SECONDS = 5;
    private static final long THROTTLE_BACKOFF_MS = 5_000;

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private static final Set<HistoryEngine> ENGINES = new LinkedHashSet<>();
    private static final AtomicBoolean TICKING = new AtomicBoolean();
    private static final AtomicBoolean TICK_QUEUED = new AtomicBoolean();

    private static ScheduledExecutorService executor;
    private static volatile long nextTickAt;

    private WalletPoller() {}

    static synchronized void register(HistoryEngine engine) {
        ENGINES.add(engine);
        if (executor != null) {
            return;
        }
        executor =
                Executors.newSingleThreadScheduledExecutor(
                        runnable -> daemonThread(runnable, "wallet-poller"));
        TICK_QUEUED.set(false);
        executor.execute(WalletPoller::tick);
        executor.scheduleWithFixedDelay(
                WalletPoller::tick, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
    }

    static synchronized void unregister(HistoryEngine engine) {
        ENGINES.remove(engine);
        if (!ENGINES.isEmpty() || executor == null) {
            return;
        }
        executor.shutdownNow();
        executor = null;
        TICK_QUEUED.set(false);
        TICKING.set(false);
    }

    /** Ask the poller thread for a pass without blocking the caller. */
    static void requestTick() {
        synchronized (WalletPoller.class) {
            if (executor != null && TICK_QUEUED.compareAndSet(false, true)) {
                executor.execute(() -> {
                    TICK_QUEUED.set(false);
                    tick();
                });
            }
        }
    }

    /** Test and explicit-resync seam: run one pass now on the calling thread. */
    static void tickNow() {
        tick();
    }

    private static void tick() {
        if (!TICKING.compareAndSet(false, true)) {
            return;
        }
        try {
            if (System.currentTimeMillis() < nextTickAt) {
                return;
            }
            for (Map.Entry<String, List<HistoryEngine>> group : groups().entrySet()) {
                pollGroup(group.getKey(), group.getValue());
            }
        } finally {
            TICKING.set(false);
        }
    }

    private static Map<String, List<HistoryEngine>> groups() {
        List<HistoryEngine> engines;
        synchronized (WalletPoller.class) {
            engines = new ArrayList<>(ENGINES);
        }
        Map<String, List<HistoryEngine>> groups = new LinkedHashMap<>();
        for (HistoryEngine engine : engines) {
            XCloudClient client = engine.provider();
            if (!engine.isRunning() || client == null) {
                continue;
            }
            groups.computeIfAbsent(client.baseUrl(), key -> new ArrayList<>()).add(engine);
        }
        return groups;
    }

    private static void pollGroup(String baseUrl, List<HistoryEngine> engines) {
        XCloudClient client = engines.get(0).provider();
        if (client == null) {
            return;
        }
        List<XCloudClient.WalletEntry> entries = entriesFor(engines);
        if (entries.isEmpty()) {
            return;
        }
        try {
            XCloudClient.Wallet wallet = client.wallet(entries);
            nextTickAt = 0;
            for (HistoryEngine engine : engines) {
                apply(engine, wallet);
            }
        } catch (XCloudException error) {
            fail(baseUrl, engines, error);
        } catch (RuntimeException error) {
            fail(
                    baseUrl,
                    engines,
                    new XCloudException(0, 0, "wallet request failed: " + error, error));
        }
    }

    private static List<XCloudClient.WalletEntry> entriesFor(List<HistoryEngine> engines) {
        List<XCloudClient.WalletEntry> entries = new ArrayList<>();
        for (HistoryEngine engine : engines) {
            try {
                entries.addAll(engine.walletEntries());
            } catch (RuntimeException error) {
                engine.walletFailed(
                        new XCloudException(0, 0, "cannot build wallet request: " + error, error));
            }
        }
        return entries;
    }

    private static void fail(String baseUrl, List<HistoryEngine> engines, XCloudException error) {
        if (error.httpStatus() == 429) {
            nextTickAt = System.currentTimeMillis() + THROTTLE_BACKOFF_MS;
            for (HistoryEngine engine : engines) {
                engine.walletDeferred(error);
            }
            LOGGER.warning("[wallet-poller] " + baseUrl + " throttled; backing off");
            return;
        }
        for (HistoryEngine engine : engines) {
            engine.walletFailed(error);
        }
        LOGGER.warning("[wallet-poller] " + baseUrl + " failed: " + error.getMessage());
    }

    private static void apply(HistoryEngine engine, XCloudClient.Wallet wallet) {
        try {
            engine.applyWallet(wallet.coins());
        } catch (RuntimeException error) {
            engine.walletFailed(
                    new XCloudException(0, 0, "cannot apply wallet response: " + error, error));
        }
    }

    private static Thread daemonThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }
}
