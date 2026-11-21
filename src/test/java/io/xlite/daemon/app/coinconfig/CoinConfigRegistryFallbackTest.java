package io.xlite.daemon.app.coinconfig;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Offline-fallback tests for {@link CoinConfigRegistry#loadWithFallback}. Upstream failure is
 * simulated with a closed localhost port (fast refusal, no network dependency).
 */
class CoinConfigRegistryFallbackTest {

    private static final String DEAD_UPSTREAM = "http://127.0.0.1:9/bcf";

    private static final String MANIFEST =
            "[{\"blockchain\":\"Litecoin\",\"ticker\":\"LTC\",\"ver_id\":\"litecoin--v1\",\"xbridge_conf\":\"litecoin--v1.conf\"},"
                + "{\"blockchain\":\"Dogecoin\",\"ticker\":\"DOGE\",\"ver_id\":\"doge--v1\",\"xbridge_conf\":\"doge--v1.conf\"}]";
    private static final String LTC_CONF =
            """
            [LTC]
            Title=Litecoin
            AddressPrefix=48
            ScriptPrefix=50
            SecretPrefix=176
            COIN=100000000
            FeePerByte=10
            MinTxFee=5000
            Port=9332
            DustAmount=5460
            TxVersion=2
            """;
    private static final String DOGE_CONF =
            """
            [DOGE]
            Title=Dogecoin
            AddressPrefix=30
            ScriptPrefix=22
            SecretPrefix=158
            COIN=100000000
            FeePerByte=10
            MinTxFee=1000
            Port=22555
            DustAmount=1000000
            TxVersion=1
            """;

    @BeforeEach
    void reset() {
        CoinConfigRegistry.resetForTest();
    }

    @AfterEach
    void resetAfter() {
        CoinConfigRegistry.resetForTest();
    }

    private static CoinConfigCache warmCache(Path root, String source) {
        CoinConfigCache cache = CoinConfigCache.forSource(root, source);
        cache.storeManifest(MANIFEST);
        cache.storeConf("litecoin--v1.conf", LTC_CONF);
        cache.storeConf("doge--v1.conf", DOGE_CONF);
        return cache;
    }

    @Test
    void testWarmCacheServedWhenUpstreamDead(@TempDir Path root) {
        CoinConfigCache cache = warmCache(root, DEAD_UPSTREAM);
        CoinConfigRegistry.loadWithFallback(DEAD_UPSTREAM, cache);
        Map<String, CoinConfig> all = CoinConfigRegistry.list();
        assertEquals(2, all.size(), "both cached configs are served");
        assertEquals(48, all.get("LTC").addressPrefix(), "with their own values");
        assertEquals(
                cache.dir().toString(),
                CoinConfigRegistry.loadedSource(),
                "and the source is reported as the cache");
    }

    @Test
    void testColdCachePropagatesOriginalFailure(@TempDir Path root) {
        CoinConfigCache cache = CoinConfigCache.forSource(root, DEAD_UPSTREAM);
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> CoinConfigRegistry.loadWithFallback(DEAD_UPSTREAM, cache));
        assertTrue(
                e.getMessage().contains("Cannot fetch"),
                "the failure names the fetch, got: " + e.getMessage());
        assertTrue(CoinConfigRegistry.list().isEmpty(), "and the registry stays empty");
    }

    @Test
    void testNullCachePropagatesFailure(@TempDir Path root) {
        assertThrows(
                IllegalStateException.class,
                () -> CoinConfigRegistry.loadWithFallback(DEAD_UPSTREAM, null));
    }

    @Test
    void testFallbackFailureIsAttachedNotFlattened(@TempDir Path root) {
        // A manifest alone is a warm cache: the fallback attempt runs, then fails on the missing
        // confs. Both failures matter, so the second must survive as a suppressed exception.
        CoinConfigCache cache = CoinConfigCache.forSource(root, DEAD_UPSTREAM);
        cache.storeManifest(MANIFEST);
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> CoinConfigRegistry.loadWithFallback(DEAD_UPSTREAM, cache));
        assertTrue(
                e.getMessage().contains("cache fallback also failed"),
                "the failure names both attempts, got: " + e.getMessage());
        assertEquals(
                1, e.getSuppressed().length, "the fallback failure is attached, not flattened");
        assertNotNull(e.getCause(), "and the upstream failure stays the cause");
    }

    @Test
    void testHealthyLoadNeedsNoFallback(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("xbridge-confs"));
        Files.writeString(dir.resolve("manifest-latest.json"), MANIFEST);
        Files.writeString(dir.resolve("xbridge-confs").resolve("litecoin--v1.conf"), LTC_CONF);
        Files.writeString(dir.resolve("xbridge-confs").resolve("doge--v1.conf"), DOGE_CONF);
        CoinConfigRegistry.loadWithFallback(dir.toString(), null);
        assertEquals(2, CoinConfigRegistry.list().size(), "a healthy source loads both coins");
    }
}
