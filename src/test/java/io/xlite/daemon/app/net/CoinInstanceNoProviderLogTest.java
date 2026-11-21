package io.xlite.daemon.app.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.xlite.daemon.app.coinconfig.CoinConfig;
import io.xlite.daemon.app.coinconfig.CoinConfigRegistry;
import io.xlite.daemon.app.net.discovery.DiscoveryService;
import io.xlite.daemon.app.util.ConfigHelper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * A coin with no discovered candidate logs its wait once, not once per ping.
 *
 * <p>Discovery notifies every coin on each accepted ping, so a coin whose ticker no service node
 * advertises used to emit one line per ping for the life of the process. The state is per coin and
 * re-arms when a candidate appears.
 */
class CoinInstanceNoProviderLogTest {

    private static final String MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"
                    + " abandon about";
    private static final String PASSWORD = "no-provider-log-test";

    @TempDir Path tempDir;

    /** Captures the global logger's records so the assertion is on the emitted line, not a flag. */
    private static final class CapturingHandler extends Handler {
        private final List<LogRecord> records = new ArrayList<>();

        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}

        long count(String needle) {
            return records.stream()
                    .map(LogRecord::getMessage)
                    .filter(message -> message != null && message.contains(needle))
                    .count();
        }
    }

    private final CapturingHandler handler = new CapturingHandler();
    private final Logger logger = Logger.getLogger(Logger.GLOBAL_LOGGER_NAME);
    private Level previousLevel;

    @BeforeEach
    void setUp() {
        ConfigHelper.setConfigDir(tempDir.toString());
        CoinInstance.getCoinInstances().clear();
        CoinInstance.setAddressDiscoveryEnabled(false);
        installCoinConfig();
        previousLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        logger.addHandler(handler);
    }

    @AfterEach
    void tearDown() {
        logger.removeHandler(handler);
        logger.setLevel(previousLevel);
        DiscoveryService.getInstance().stop();
        CoinInstance.getCoinInstances().clear();
    }

    private static void installCoinConfig() {
        Map<String, String> block = new LinkedHashMap<>();
        block.put("AddressPrefix", "26");
        block.put("ScriptPrefix", "28");
        block.put("SecretPrefix", "154");
        block.put("COIN", "100000000");
        block.put("FeePerByte", "20");
        block.put("MinTxFee", "10000");
        block.put("Port", "41414");
        block.put("DustAmount", "0");
        block.put("TxVersion", "1");
        block.put("CreateTxMethod", "BTC");
        block.put("Title", "Blocknet");
        Map<String, CoinConfig> cfgs = new LinkedHashMap<>();
        cfgs.put("BLOCK", new CoinConfig("BLOCK", "Blocknet", "blocknet--v4.2.0", block));
        if (!CoinConfigRegistry.isLoaded()) {
            CoinConfigRegistry.loadForTest(cfgs);
        }
    }

    @Test
    void aCoinWithNoCandidateLogsOncePerRun() {
        CoinInstance coin = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        assertNotNull(coin, "the blocknet instance is built");
        char[] password = PASSWORD.toCharArray();
        try {
            assertNull(coin.init(password, MNEMONIC, false), "a valid mnemonic inits cleanly");
        } finally {
            java.util.Arrays.fill(password, '\0');
        }

        // Each init starts one session; a discovery change starts another. Only the first logs.
        for (int i = 0; i < 50; i++) {
            coin.onDiscoveryChangedForTest();
        }

        assertEquals(
                1,
                handler.count("waiting for discovery for BLOCK"),
                "a no-candidate coin must log its wait once, not once per ping");
    }
}
