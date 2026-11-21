package io.xlite.daemon.app.util;

import static org.junit.jupiter.api.Assertions.*;

import io.xlite.daemon.app.net.CoinTicker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

/**
 * Missing/corrupt coin-config self-healing. The load-bearing guarantees: a missing coin gets a
 * first-run-style enabled config, and a configured coin (even explicitly disabled) is never
 * modified — byte-identical.
 */
class CoinConfigEnsurerTest {

    @TempDir Path tmp;

    private String savedConfigDir;

    @BeforeEach
    void setup() {
        savedConfigDir = ConfigHelper.getConfigDir();
        ConfigHelper.setConfigDir(tmp.toString());
    }

    @AfterEach
    void restore() {
        ConfigHelper.setConfigDir(savedConfigDir);
    }

    private File settingsFile(String ticker) {
        File dir = new File(new File(tmp.toFile(), ConfigHelper.DATA_DIR_NAME), "settings");
        dir.mkdirs();
        return new File(dir, "config-" + ticker + ".json");
    }

    @Test
    void testMissingCreatedAndConfiguredUntouched() throws Exception {
        String configured =
                "{\"rpcEnabled\":false,\"rpcUsername\":\"keep\",\"rpcPassword\":\"keep\","
                    + "\"rpcPort\":9332,\"feeperbyte\":10,\"mintxfee\":5000,\"addressCount\":3}";
        Files.write(settingsFile("LTC").toPath(), configured.getBytes(StandardCharsets.UTF_8));

        Map<CoinTicker, CoinConfigEnsurer.Outcome> report =
                CoinConfigEnsurer.ensureMissing(
                        Arrays.asList(CoinTicker.LITECOIN, CoinTicker.VERGE));

        assertEquals(
                CoinConfigEnsurer.Outcome.CREATED, report.get(CoinTicker.VERGE), "VERGE is new");
        assertEquals(
                CoinConfigEnsurer.Outcome.PRESENT_UNTOUCHED,
                report.get(CoinTicker.LITECOIN),
                "LTC already had a config");
        // Explicitly-disabled configured coin: byte-identical, still disabled
        assertEquals(
                configured,
                new String(
                        Files.readAllBytes(settingsFile("LTC").toPath()), StandardCharsets.UTF_8),
                "an existing config is left byte-identical");
        // Fresh coin: enabled with generated credentials
        String fresh =
                new String(
                        Files.readAllBytes(settingsFile("XVG").toPath()), StandardCharsets.UTF_8);
        assertTrue(
                fresh.contains("\"rpcEnabled\": true") || fresh.contains("\"rpcEnabled\":true"),
                "a new config is enabled, got: " + fresh);
        assertTrue(fresh.contains("rpcUsername"), "and carries generated credentials");
    }

    @Test
    void testCorruptQuarantinedAndRecreated() throws Exception {
        byte[] garbage = "not-json{{{".getBytes(StandardCharsets.UTF_8);
        Files.write(settingsFile("DOGE").toPath(), garbage);

        Map<CoinTicker, CoinConfigEnsurer.Outcome> report =
                CoinConfigEnsurer.ensureMissing(Arrays.asList(CoinTicker.DOGECOIN));

        assertEquals(
                CoinConfigEnsurer.Outcome.CORRUPT_QUARANTINED,
                report.get(CoinTicker.DOGECOIN),
                "a corrupt config is quarantined");
        File dir = settingsFile("DOGE").getParentFile();
        File[] quarantined = dir.listFiles((d, n) -> n.startsWith("config-DOGE.json.corrupt-"));
        assertNotNull(quarantined, "the settings directory is listable");
        assertEquals(1, quarantined.length, "exactly one file was quarantined");
        assertArrayEquals(
                garbage,
                Files.readAllBytes(quarantined[0].toPath()),
                "the quarantined file keeps the original bytes");
        String fresh =
                new String(
                        Files.readAllBytes(settingsFile("DOGE").toPath()), StandardCharsets.UTF_8);
        assertTrue(fresh.contains("rpcEnabled"), "and a new config replaces it");
    }

    @Test
    void testEnabledAndPartialConfigsUntouched() throws Exception {
        String enabled =
                "{\"rpcEnabled\":true,\"rpcUsername\":\"u\",\"rpcPassword\":\"p\","
                    + "\"rpcPort\":22555,\"feeperbyte\":10,\"mintxfee\":5000,\"addressCount\":1}";
        Files.write(settingsFile("DOGE").toPath(), enabled.getBytes(StandardCharsets.UTF_8));
        // Valid JSON but missing keys: undecidable intent, must not touch
        String partial = "{\"rpcUsername\":\"partial\"}";
        Files.write(settingsFile("DGB").toPath(), partial.getBytes(StandardCharsets.UTF_8));

        Map<CoinTicker, CoinConfigEnsurer.Outcome> report =
                CoinConfigEnsurer.ensureMissing(
                        Arrays.asList(CoinTicker.DOGECOIN, CoinTicker.DIGIBYTE));

        assertEquals(
                CoinConfigEnsurer.Outcome.PRESENT_UNTOUCHED,
                report.get(CoinTicker.DOGECOIN),
                "an enabled config is left alone");
        assertEquals(
                CoinConfigEnsurer.Outcome.PRESENT_UNTOUCHED,
                report.get(CoinTicker.DIGIBYTE),
                "so is a partial one, whose intent is unknown");
        assertEquals(
                enabled,
                new String(
                        Files.readAllBytes(settingsFile("DOGE").toPath()), StandardCharsets.UTF_8),
                "the enabled config is byte-identical");
        assertEquals(
                partial,
                new String(
                        Files.readAllBytes(settingsFile("DGB").toPath()), StandardCharsets.UTF_8),
                "and so is the partial one");
    }

    @Test
    void testEmptyFileRecreated() throws Exception {
        Files.write(settingsFile("RVN").toPath(), "   \n".getBytes(StandardCharsets.UTF_8));

        Map<CoinTicker, CoinConfigEnsurer.Outcome> report =
                CoinConfigEnsurer.ensureMissing(Arrays.asList(CoinTicker.RAVENCOIN));

        assertEquals(
                CoinConfigEnsurer.Outcome.CREATED,
                report.get(CoinTicker.RAVENCOIN),
                "a whitespace-only file is no config, so it is recreated");
        String fresh =
                new String(
                        Files.readAllBytes(settingsFile("RVN").toPath()), StandardCharsets.UTF_8);
        assertTrue(fresh.contains("rpcEnabled"), "and the new config is enabled");
    }

    @Test
    void testUnwritableSkippedWithoutThrow() throws Exception {
        // CONFIG_DIR pointing at a regular file: no settings dir can exist
        File blocker = File.createTempFile("ensurer-blocker", ".tmp", tmp.toFile());
        ConfigHelper.setConfigDir(blocker.getAbsolutePath());

        Map<CoinTicker, CoinConfigEnsurer.Outcome> report =
                CoinConfigEnsurer.ensureMissing(Arrays.asList(CoinTicker.VERGE));

        assertEquals(
                CoinConfigEnsurer.Outcome.SKIPPED,
                report.get(CoinTicker.VERGE),
                "an unwritable directory is skipped rather than thrown");
    }
}
