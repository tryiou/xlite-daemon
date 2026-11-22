package io.xlite.daemon.app.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.testing.Loopback;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * rpcBindAddress validation and config round-trip.
 *
 * <p>A wallet RPC must bind one specific interface. Wildcards, blanks and unresolvable names fail
 * validation so the server refuses to start loudly instead of listening on every interface. Missing
 * keys migrate silently to loopback, keeping existing datadirs and the GUI working.
 */
public class ConfigBindAddressTest {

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
    void testAcceptMatrix() {
        assertTrue(ConfigHelper.isBindAddressValid(Loopback.HOST_V4), "v4 loopback");
        assertTrue(ConfigHelper.isBindAddressValid("::1"), "v6 loopback");
        assertTrue(ConfigHelper.isBindAddressValid("localhost"), "a resolvable name");
        assertTrue(ConfigHelper.isBindAddressValid("192.168.1.10"), "a specific private address");
    }

    @Test
    void testRejectMatrix() {
        assertFalse(ConfigHelper.isBindAddressValid("0.0.0.0"), "the v4 wildcard");
        assertFalse(ConfigHelper.isBindAddressValid("::"), "the v6 wildcard");
        assertFalse(ConfigHelper.isBindAddressValid(""), "an empty address");
        assertFalse(ConfigHelper.isBindAddressValid("   "), "a blank address");
        assertFalse(ConfigHelper.isBindAddressValid(null), "a null address");
        assertFalse(
                ConfigHelper.isBindAddressValid("no.such.host.invalid"),
                "a name that does not resolve");
    }

    @Test
    void testMissingKeyMigratesToLoopback() throws Exception {
        File f = settingsFile("BINDMIGRATE");
        Files.writeString(f.toPath(), "{\"rpcPort\": 41419}");

        ConfigHelper helper = new ConfigHelper("BINDMIGRATE");
        assertEquals(
                ConfigHelper.DEFAULT_RPC_BIND_ADDRESS,
                helper.getRpcBindAddress(),
                "a missing key migrates to the loopback default");
        assertTrue(helper.validBindAddress(), "and the result is a valid address");
        assertTrue(
                Files.readString(f.toPath()).contains("\"rpcBindAddress\""),
                "the key is written back to the settings file");
    }

    @Test
    void testWildcardKeptButInvalid() throws Exception {
        File f = settingsFile("BINDWILD");
        Files.writeString(f.toPath(), "{\"rpcPort\": 41419, \"rpcBindAddress\": \"0.0.0.0\"}");

        ConfigHelper helper = new ConfigHelper("BINDWILD");
        assertEquals("0.0.0.0", helper.getRpcBindAddress(), "the wildcard is kept as written");
        assertFalse(helper.validBindAddress(), "but it is refused at the bind gate");
    }

    @Test
    void testExplicitAddressKeptAndValid() throws Exception {
        File f = settingsFile("BINDEXPL");
        Files.writeString(f.toPath(), "{\"rpcPort\": 41419, \"rpcBindAddress\": \"192.168.1.10\"}");

        ConfigHelper helper = new ConfigHelper("BINDEXPL");
        assertEquals("192.168.1.10", helper.getRpcBindAddress(), "the explicit address is kept");
        assertTrue(helper.validBindAddress(), "and it is accepted");
    }

    @Test
    void testPaddedAddressNormalizedOnRead() throws Exception {
        File f = settingsFile("BINDPAD");
        Files.writeString(
                f.toPath(),
                "{\"rpcPort\": 41419, \"rpcBindAddress\": \"  " + Loopback.HOST_V4 + "  \"}");

        ConfigHelper helper = new ConfigHelper("BINDPAD");
        assertEquals(
                Loopback.HOST_V4, helper.getRpcBindAddress(), "the padding is trimmed on read");
        assertTrue(helper.validBindAddress(), "and the trimmed address is valid");
    }
}
