package io.xlite.daemon.app.testing;

import static org.junit.jupiter.api.Assertions.*;

import io.xlite.daemon.app.util.ConfigHelper;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Test class for ConfigHelper functionality. Tests configuration file operations, address count
 * management, and directory handling.
 */
class ConfigHelperTest extends TestHelper {

    private ConfigHelper configHelper;

    @BeforeEach
    void setup() {
        commonSetup();
        configHelper = new ConfigHelper("test");
    }

    @AfterAll
    static void cleanup() {
        commonCleanup();
    }

    @Test
    void testConfigFileCreation() {
        // The config file should be created when ConfigHelper is instantiated
        // We can verify this by checking if the config directory exists and has files
        String localDataDir = ConfigHelper.getLocalDataDirectory();
        File settingsDir = new File(localDataDir, "settings");
        assertTrue(settingsDir.exists(), "the settings directory is created");

        // Check if config file exists by trying to read it
        File configFile = new File(settingsDir, "config-test.json");
        assertTrue(configFile.exists(), "the coin's config file is created");
    }

    @Test
    void testDefaultConfigurationValues() {
        assertFalse(configHelper.isRpcEnabled(), "a fresh config leaves rpc off");
        assertEquals("", configHelper.getRpcUsername(), "username");
        assertEquals("", configHelper.getRpcPassword(), "password");
        assertEquals(-1000, configHelper.getRpcPort(), "an unset port");
        assertEquals(0, configHelper.getAddressCount(), "an unset address count");
    }

    @Test
    void testSetAndGetRpcEnabled() {
        configHelper.setRpcEnabled(true);
        configHelper.writeConfig();

        ConfigHelper reloadedConfig = new ConfigHelper("test");
        org.junit.jupiter.api.Assertions.assertTrue(
                reloadedConfig.isRpcEnabled(), "rpc stays enabled across a reload");
    }

    @Test
    void testSetAndGetRpcCredentials() {
        String username = "testuser";
        String password = "testpass";

        configHelper.setRpcUsername(username);
        configHelper.setRpcPassword(password);
        configHelper.writeConfig();

        ConfigHelper reloadedConfig = new ConfigHelper("test");
        assertEquals(username, reloadedConfig.getRpcUsername(), "username round-trips");
        assertEquals(password, reloadedConfig.getRpcPassword(), "password round-trips");
    }

    @Test
    void testSetAndGetRpcPort() {
        int port = 8080;
        configHelper.setRpcPort(port);
        configHelper.writeConfig();

        ConfigHelper reloadedConfig = new ConfigHelper("test");
        assertEquals(port, reloadedConfig.getRpcPort(), "the port round-trips");
    }

    @Test
    void testSetAndGetAddressCount() {
        int addressCount = 50;
        configHelper.setAddressCount(addressCount);
        configHelper.writeConfig();

        ConfigHelper reloadedConfig = new ConfigHelper("test");
        assertEquals(addressCount, reloadedConfig.getAddressCount(), "the count round-trips");
    }

    @Test
    void testValidAuth() {
        assertFalse(configHelper.validAuth(), "no credentials yet");

        configHelper.setRpcUsername("user");
        configHelper.setRpcPassword("pass");
        configHelper.writeConfig();

        ConfigHelper reloadedConfig = new ConfigHelper("test");
        org.junit.jupiter.api.Assertions.assertTrue(
                reloadedConfig.validAuth(), "both credentials are present");
    }

    @Test
    void testInvalidAuthWithEmptyUsername() {
        configHelper.setRpcUsername("");
        configHelper.setRpcPassword("pass");
        configHelper.writeConfig();

        ConfigHelper reloadedConfig = new ConfigHelper("test");
        assertFalse(reloadedConfig.validAuth(), "an empty username is not valid auth");
    }

    @Test
    void testInvalidAuthWithEmptyPassword() {
        configHelper.setRpcUsername("user");
        configHelper.setRpcPassword("");
        configHelper.writeConfig();

        ConfigHelper reloadedConfig = new ConfigHelper("test");
        assertFalse(reloadedConfig.validAuth(), "an empty password is not valid auth");
    }

    @Test
    void testConfigDirectoryCreation() {
        String localDataDir = ConfigHelper.getLocalDataDirectory();
        assertNotNull(localDataDir, "the data directory resolved");

        File settingsDir = new File(localDataDir, "settings");
        org.junit.jupiter.api.Assertions.assertTrue(
                settingsDir.exists() || settingsDir.mkdirs(), "the settings directory is usable");
    }

    @Test
    void testConfigFilePersistence() {
        configHelper.setRpcEnabled(true);
        configHelper.setAddressCount(100);
        configHelper.writeConfig();

        ConfigHelper newConfig = new ConfigHelper("test");
        org.junit.jupiter.api.Assertions.assertTrue(
                newConfig.isRpcEnabled(), "rpc stays enabled across a reload");
        assertEquals(100, newConfig.getAddressCount(), "the address count round-trips");
    }

    @Test
    void testLoadConfigFromFile() {
        String configContent =
                """
                {
                    "rpcEnabled": true,
                    "rpcUsername": "testuser",
                    "rpcPassword": "testpass",
                    "rpcPort": 9000,
                    "addressCount": 25
                }
                """;

        String localDataDir = ConfigHelper.getLocalDataDirectory();
        File settingsDir = new File(localDataDir, "settings");
        File configFile = new File(settingsDir, "config-test.json");

        try {
            Files.write(configFile.toPath(), configContent.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            fail("Failed to write config file", e);
        }

        ConfigHelper loadedConfig = new ConfigHelper("test");

        org.junit.jupiter.api.Assertions.assertTrue(
                loadedConfig.isRpcEnabled(), "rpc enabled as the file said");
        assertEquals("testuser", loadedConfig.getRpcUsername(), "username");
        assertEquals("testpass", loadedConfig.getRpcPassword(), "password");
        assertEquals(9000, loadedConfig.getRpcPort(), "port");
        assertEquals(25, loadedConfig.getAddressCount(), "address count");
    }

    @Test
    void testLegacyFeeKeysRemovedOnLoad() throws IOException {
        String content =
                "{\"rpcEnabled\":true,\"rpcUsername\":\"u\",\"rpcPassword\":\"p\","
                        + "\"rpcPort\":9001,\"feeperbyte\":60,\"mintxfee\":12000,"
                        + "\"addressCount\":7}";
        File configFile =
                new File(
                        new File(ConfigHelper.getLocalDataDirectory(), "settings"),
                        "config-test.json");
        Files.write(configFile.toPath(), content.getBytes(StandardCharsets.UTF_8));

        ConfigHelper loaded = new ConfigHelper("test");
        String rewritten = Files.readString(configFile.toPath());

        assertFalse(rewritten.contains("feeperbyte"), "the legacy fee key was dropped");
        assertFalse(rewritten.contains("mintxfee"), "the legacy min-fee key was dropped");
        org.junit.jupiter.api.Assertions.assertTrue(
                loaded.isRpcEnabled(), "the rest of the settings survived");
        assertEquals("u", loaded.getRpcUsername(), "username");
        assertEquals("p", loaded.getRpcPassword(), "password");
        assertEquals(9001, loaded.getRpcPort(), "port");
        assertEquals(7, loaded.getAddressCount(), "address count");
    }

    @Test
    void testMasterAndBlockAlwaysEnabled() throws IOException {
        ConfigHelper master = new ConfigHelper(ConfigHelper.MASTER_TICKER);
        ConfigHelper block = new ConfigHelper("BLOCK");
        assertTrue(master.isRpcEnabled(), "the master endpoint is always enabled");
        assertTrue(block.isRpcEnabled(), "and so is blocknet");

        File settingsDir = new File(ConfigHelper.getLocalDataDirectory(), "settings");
        File masterFile = new File(settingsDir, "config-master.json");
        File blockFile = new File(settingsDir, "config-BLOCK.json");
        Files.writeString(masterFile.toPath(), "{\"rpcEnabled\":false}");
        Files.writeString(blockFile.toPath(), "{\"rpcEnabled\":false}");

        org.junit.jupiter.api.Assertions.assertTrue(
                new ConfigHelper(ConfigHelper.MASTER_TICKER).isRpcEnabled(),
                "a stored false cannot disable the master endpoint");
        org.junit.jupiter.api.Assertions.assertTrue(
                new ConfigHelper("BLOCK").isRpcEnabled(), "a stored false cannot disable blocknet");
        assertTrue(
                Files.readString(masterFile.toPath()).contains("\"rpcEnabled\": true"),
                "the master config is rewritten as enabled");
        assertTrue(
                Files.readString(blockFile.toPath()).contains("\"rpcEnabled\": true"),
                "and so is the block config");
    }

    @Test
    void testMigration_movesLegacyCloudChainsToXliteDaemon(@TempDir Path tmp) throws IOException {
        // Arrange: create legacy CloudChains directory with a settings file
        String originalConfigDir = ConfigHelper.getConfigDir();
        try {
            ConfigHelper.setConfigDir(tmp.toString());
            Path oldDir = tmp.resolve("CloudChains");
            Path newDir = tmp.resolve("xlite-daemon");
            org.junit.jupiter.api.Assertions.assertFalse(
                    Files.exists(newDir), "new dir must not exist before migration");
            Files.createDirectories(oldDir.resolve("settings"));
            Path legacyFile = oldDir.resolve("settings").resolve("config-legacy.json");
            String content = "{\"feeperbyte\":1}";
            Files.write(legacyFile, content.getBytes(StandardCharsets.UTF_8));

            // Act: trigger migration via getLocalDataDirectory
            String returned = ConfigHelper.getLocalDataDirectory();
            org.junit.jupiter.api.Assertions.assertTrue(
                    returned.endsWith("xlite-daemon" + File.separator),
                    "the resolved data dir names the new home, got: " + returned);

            // Assert: legacy content migrated to new location
            Path migratedFile = newDir.resolve("settings").resolve("config-legacy.json");
            org.junit.jupiter.api.Assertions.assertTrue(
                    Files.exists(newDir), "xlite-daemon dir must exist after migration");
            org.junit.jupiter.api.Assertions.assertTrue(
                    Files.exists(migratedFile), "legacy file must be migrated to new dir");
            assertEquals(
                    content,
                    new String(Files.readAllBytes(migratedFile), StandardCharsets.UTF_8),
                    "the legacy bytes were carried over unchanged");
            org.junit.jupiter.api.Assertions.assertFalse(
                    Files.exists(oldDir), "old CloudChains dir must be moved (not remain)");
        } finally {
            ConfigHelper.setConfigDir(originalConfigDir);
            // Cleanup temp-data dirs created via CONFIG_DIR override so commonCleanup().deleteDir
            // on the default "." path still succeeds; remove any leftover tmp subdirs eagerly.
            // JUnit @TempDir will delete tmp itself, but ensure CONFIG_DIR restored.
        }
    }

    @Test
    void testMigration_doesNotOverwriteExistingNewDir(@TempDir Path tmp) throws IOException {
        String originalConfigDir = ConfigHelper.getConfigDir();
        try {
            ConfigHelper.setConfigDir(tmp.toString());
            Path oldDir = tmp.resolve("CloudChains");
            Path newDir = tmp.resolve("xlite-daemon");
            Files.createDirectories(oldDir.resolve("settings"));
            Files.createDirectories(newDir.resolve("settings"));
            Path oldFile = oldDir.resolve("settings").resolve("config-old.json");
            Path newFile = newDir.resolve("settings").resolve("config-new.json");
            Files.write(oldFile, "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
            Files.write(newFile, "{\"b\":2}".getBytes(StandardCharsets.UTF_8));

            ConfigHelper.getLocalDataDirectory();

            // Fail-closed merge: disjoint legacy files are merged in, never
            // orphaned, and the legacy dir is archived (not left live).
            Path mergedFile = newDir.resolve("settings").resolve("config-old.json");
            org.junit.jupiter.api.Assertions.assertTrue(
                    Files.exists(mergedFile), "disjoint legacy file must be merged into new dir");
            assertEquals(
                    "{\"a\":1}",
                    new String(Files.readAllBytes(mergedFile), StandardCharsets.UTF_8),
                    "the merged file keeps its own bytes");
            org.junit.jupiter.api.Assertions.assertTrue(
                    Files.exists(newFile), "existing new file must be kept");
            org.junit.jupiter.api.Assertions.assertFalse(
                    Files.exists(oldDir), "legacy dir must be archived, not left live");
            org.junit.jupiter.api.Assertions.assertTrue(
                    Files.exists(tmp.resolve("CloudChains.bak")),
                    "legacy dir must be preserved as backup");
        } finally {
            ConfigHelper.setConfigDir(originalConfigDir);
        }
    }

    @Test
    void testMigration_resumesPartialNewDir(@TempDir Path tmp) throws IOException {
        String originalConfigDir = ConfigHelper.getConfigDir();
        try {
            ConfigHelper.setConfigDir(tmp.toString());
            Path oldDir = tmp.resolve("CloudChains");
            Path newDir = tmp.resolve("xlite-daemon");
            Files.createDirectories(oldDir.resolve("settings"));
            Files.write(
                    oldDir.resolve("settings").resolve("config-a.json"),
                    "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
            Files.write(
                    oldDir.resolve("settings").resolve("config-b.json"),
                    "{\"b\":2}".getBytes(StandardCharsets.UTF_8));
            // Simulate an interrupted migration: only one file made it over.
            Files.createDirectories(newDir.resolve("settings"));
            Files.write(
                    newDir.resolve("settings").resolve("config-a.json"),
                    "{\"a\":1}".getBytes(StandardCharsets.UTF_8));

            ConfigHelper.getLocalDataDirectory();

            // Must complete the migration, never boot on the partial dir.
            Path resumed = newDir.resolve("settings").resolve("config-b.json");
            org.junit.jupiter.api.Assertions.assertTrue(
                    Files.exists(resumed), "interrupted migration must resume and complete");
            assertEquals(
                    "{\"b\":2}",
                    new String(Files.readAllBytes(resumed), StandardCharsets.UTF_8),
                    "the resumed file carries the legacy bytes");
            org.junit.jupiter.api.Assertions.assertFalse(
                    Files.exists(oldDir), "legacy dir must be archived after resume");
        } finally {
            ConfigHelper.setConfigDir(originalConfigDir);
        }
    }

    @Test
    void testMigration_conflictingFilesThrowFailClosed(@TempDir Path tmp) throws IOException {
        String originalConfigDir = ConfigHelper.getConfigDir();
        try {
            ConfigHelper.setConfigDir(tmp.toString());
            Path oldDir = tmp.resolve("CloudChains");
            Path newDir = tmp.resolve("xlite-daemon");
            Files.createDirectories(oldDir.resolve("settings"));
            Files.createDirectories(newDir.resolve("settings"));
            // Same relative path, different bytes: no safe automatic choice
            // (either side could be the real wallet), so refuse to boot.
            Files.write(
                    oldDir.resolve("settings").resolve("config-c.json"),
                    "{\"c\":1}".getBytes(StandardCharsets.UTF_8));
            Files.write(
                    newDir.resolve("settings").resolve("config-c.json"),
                    "{\"c\":2}".getBytes(StandardCharsets.UTF_8));
            // Plus a disjoint file: refusal must be side-effect-free, so even
            // mergeable files must NOT be copied before the throw.
            Files.write(
                    oldDir.resolve("settings").resolve("config-d.json"),
                    "{\"d\":1}".getBytes(StandardCharsets.UTF_8));

            assertThrows(IllegalStateException.class, ConfigHelper::getLocalDataDirectory);
            org.junit.jupiter.api.Assertions.assertFalse(
                    Files.exists(newDir.resolve("settings").resolve("config-d.json")),
                    "refusal must leave the live dir untouched");
        } finally {
            ConfigHelper.setConfigDir(originalConfigDir);
        }
    }

    @Test
    void testMigration_uncreatableDataDirThrowsFailClosed(@TempDir Path tmp) throws IOException {
        String originalConfigDir = ConfigHelper.getConfigDir();
        try {
            // Base is a regular file: no directory can ever be created beneath it.
            Path blocker = tmp.resolve("blocker");
            Files.write(blocker, "x".getBytes(StandardCharsets.UTF_8));
            ConfigHelper.setConfigDir(blocker.toString());

            // Must fail loudly, never return a bogus path and boot empty.
            assertThrows(IllegalStateException.class, ConfigHelper::getLocalDataDirectory);
        } finally {
            ConfigHelper.setConfigDir(originalConfigDir);
        }
    }

    @Test
    void testMigration_blankBaseDirThrowsFailClosed(@TempDir Path tmp) {
        String originalConfigDir = ConfigHelper.getConfigDir();
        try {
            // Whitespace-only override must fail fast. (A null CONFIG_DIR is
            // treated exactly like the default empty string and resolves via
            // App.getUserConfigDir, so it cannot be asserted hermetically.)
            ConfigHelper.setConfigDir("   ");

            assertThrows(IllegalStateException.class, ConfigHelper::getLocalDataDirectory);
        } finally {
            ConfigHelper.setConfigDir(originalConfigDir);
        }
    }

    @Test
    void testMigration_existingBackupRefusesToBoot(@TempDir Path tmp) throws IOException {
        String originalConfigDir = ConfigHelper.getConfigDir();
        try {
            ConfigHelper.setConfigDir(tmp.toString());
            Path oldDir = tmp.resolve("CloudChains");
            Path newDir = tmp.resolve("xlite-daemon");
            Files.createDirectories(oldDir.resolve("settings"));
            Files.createDirectories(newDir.resolve("settings"));
            Files.write(
                    oldDir.resolve("settings").resolve("config-old.json"),
                    "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
            Files.write(
                    newDir.resolve("settings").resolve("config-new.json"),
                    "{\"b\":2}".getBytes(StandardCharsets.UTF_8));
            // A previous archival already parked a backup here: archiving
            // again would destroy rollback data, so refuse instead.
            Files.createDirectories(tmp.resolve("CloudChains.bak"));

            assertThrows(IllegalStateException.class, ConfigHelper::getLocalDataDirectory);
            // Nothing was archived over or deleted, and the refused merge
            // copied nothing: the legacy source is intact for manual recovery.
            org.junit.jupiter.api.Assertions.assertTrue(
                    Files.exists(oldDir), "the legacy source is left intact for recovery");
            org.junit.jupiter.api.Assertions.assertFalse(
                    Files.exists(newDir.resolve("settings").resolve("config-old.json")),
                    "refusal must leave the live dir untouched");
        } finally {
            ConfigHelper.setConfigDir(originalConfigDir);
        }
    }

    @Test
    void testMigration_stagingLeftoverIsRedone(@TempDir Path tmp) throws IOException {
        String originalConfigDir = ConfigHelper.getConfigDir();
        try {
            ConfigHelper.setConfigDir(tmp.toString());
            Path oldDir = tmp.resolve("CloudChains");
            Path newDir = tmp.resolve("xlite-daemon");
            Path staging = tmp.resolve("xlite-daemon.migrating");
            Files.createDirectories(oldDir.resolve("settings"));
            Files.write(
                    oldDir.resolve("settings").resolve("config-a.json"),
                    "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
            // Leftover of an interrupted copy-verify-rename: stale junk only.
            Files.createDirectories(staging);
            Files.write(staging.resolve("junk.tmp"), "stale".getBytes(StandardCharsets.UTF_8));

            ConfigHelper.getLocalDataDirectory();

            // Redone from the intact source: junk gone, content verified.
            org.junit.jupiter.api.Assertions.assertFalse(
                    Files.exists(staging.resolve("junk.tmp")),
                    "stale staging content must not leak into the data dir");
            Path migrated = newDir.resolve("settings").resolve("config-a.json");
            org.junit.jupiter.api.Assertions.assertTrue(
                    Files.exists(migrated), "the source file was migrated after the redo");
            assertEquals(
                    "{\"a\":1}",
                    new String(Files.readAllBytes(migrated), StandardCharsets.UTF_8),
                    "the migrated file carries the legacy bytes");
            org.junit.jupiter.api.Assertions.assertFalse(
                    Files.exists(oldDir), "legacy dir must be archived after redo");
        } finally {
            ConfigHelper.setConfigDir(originalConfigDir);
        }
    }

    @Test
    void testSettingsAsFileFailsClosed(@TempDir Path tmp) throws IOException {
        String originalConfigDir = ConfigHelper.getConfigDir();
        try {
            ConfigHelper.setConfigDir(tmp.toString());
            // Poison the settings path with a regular file: every config
            // write below it would fail, so construction must refuse.
            Path dataDir = tmp.resolve("xlite-daemon");
            Files.createDirectories(dataDir);
            Files.write(dataDir.resolve("settings"), "not-a-dir".getBytes(StandardCharsets.UTF_8));

            IllegalStateException e =
                    assertThrows(IllegalStateException.class, () -> new ConfigHelper("test"));
            org.junit.jupiter.api.Assertions.assertTrue(
                    e.getMessage().contains("data directory unusable"),
                    "message must name the failure, got: " + e.getMessage());
        } finally {
            ConfigHelper.setConfigDir(originalConfigDir);
        }
    }
}
