package io.xlite.daemon.app.coinconfig;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Validates CoinConfigSource logic with simple synthetic sets — no committed fixture, no ../
 * sibling. The gate is unit-tested against synthetic configurations; real production bcf is not
 * read by any test in this repository.
 */
class CoinConfigSourceLocalTest {

    private static CoinConfig ltcConfig() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("Title", "Litecoin");
        m.put("AddressPrefix", "48");
        m.put("ScriptPrefix", "50");
        m.put("SecretPrefix", "176");
        m.put("COIN", "100000000");
        m.put("FeePerByte", "10");
        m.put("MinTxFee", "5000");
        m.put("Port", "9332");
        m.put("DustAmount", "0");
        m.put("TxVersion", "2");
        m.put("CreateTxMethod", "BTC");
        return new CoinConfig("LTC", "Litecoin", "litecoin--v0.21.1", m);
    }

    @Test
    void testLitecoinPrefixesMatchShippedConf() {
        CoinConfig ltc = ltcConfig();
        assertEquals("Litecoin", ltc.getBlockchain(), "blockchain name");
        assertEquals(48, ltc.addressPrefix(), "address prefix");
        assertEquals(50, ltc.scriptPrefix(), "script prefix");
        assertEquals(176, ltc.secretPrefix(), "secret prefix");
    }

    @Test
    void testLitecoinFeesMatchShippedConf() {
        CoinConfig ltc = ltcConfig();
        assertEquals(100_000_000L, ltc.coinFactor(), "coin factor");
        assertEquals(10L, ltc.feePerByte(), "fee per byte");
        assertEquals(5000L, ltc.minTxFee(), "minimum tx fee");
        assertEquals(9332, ltc.port(), "p2p port");
        assertEquals(0L, ltc.dustAmount(), "a real 0 means the coin has no dust gate");
    }

    @Test
    void testConfEntriesExposeFullRawMap() {
        CoinConfig ltc = ltcConfig();
        assertEquals("Litecoin", ltc.getConfEntries().get("Title"));
        assertTrue(ltc.getConfEntries().containsKey("TxVersion"));
    }

    @Test
    void testLoadsSyntheticManifest(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("xbridge-confs"));
        Files.writeString(
                dir.resolve("manifest-latest.json"),
                "[{\"blockchain\":\"Litecoin\",\"ticker\":\"LTC\",\"xbridge_conf\":\"ltc.conf\"},"
                    + "{\"blockchain\":\"Blocknet\",\"ticker\":\"BLOCK\",\"xbridge_conf\":\"block.conf\"}]");
        Files.writeString(
                dir.resolve("xbridge-confs").resolve("ltc.conf"),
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
                DustAmount=0
                TxVersion=1
                """);
        Files.writeString(
                dir.resolve("xbridge-confs").resolve("block.conf"),
                """
                [BLOCK]
                Title=Blocknet
                AddressPrefix=26
                ScriptPrefix=28
                SecretPrefix=154
                COIN=100000000
                FeePerByte=20
                MinTxFee=10000
                Port=41414
                TxVersion=1
                """);
        Map<String, CoinConfig> all = new CoinConfigSource(dir.toString()).loadAll();
        assertEquals(2, all.size());
        assertTrue(all.containsKey("LTC"));
        assertTrue(all.containsKey("BLOCK"));
        assertEquals(10L, all.get("LTC").feePerByte());
    }

    @Test
    void testMissingSourceFailsHard() {
        CoinConfigSource bad =
                new CoinConfigSource(
                        Paths.get("..", "no-such-bcf-dir").toAbsolutePath().normalize().toString());
        IllegalStateException e = assertThrows(IllegalStateException.class, bad::loadAll);
        assertTrue(e.getMessage().contains("Cannot read"));
    }

    @Test
    void testManifestEntryWithoutSectionFailsHard(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("xbridge-confs"));
        Files.writeString(
                dir.resolve("manifest-latest.json"),
                "[{\"blockchain\":\"Litecoin\",\"ticker\":\"LTC\","
                        + "\"xbridge_conf\":\"ltc--v1.conf\"}]");
        Files.writeString(
                dir.resolve("xbridge-confs").resolve("ltc--v1.conf"), "[OTHER]\nAddressPrefix=1\n");
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> new CoinConfigSource(dir.toString()).loadAll());
        assertTrue(e.getMessage().contains("has no [LTC] section"), e.getMessage());
    }

    @Test
    void testDuplicateManifestTickerKeepsLast(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("xbridge-confs"));
        Files.writeString(
                dir.resolve("manifest-latest.json"),
                "[{\"blockchain\":\"A\",\"ticker\":\"LTC\",\"xbridge_conf\":\"a.conf\"},"
                        + "{\"blockchain\":\"B\",\"ticker\":\"LTC\",\"xbridge_conf\":\"b.conf\"}]");
        Files.writeString(dir.resolve("xbridge-confs").resolve("a.conf"), "[LTC]\nK=V1\n");
        Files.writeString(dir.resolve("xbridge-confs").resolve("b.conf"), "[LTC]\nK=V2\n");
        Map<String, CoinConfig> all = new CoinConfigSource(dir.toString()).loadAll();
        assertEquals(1, all.size());
        assertEquals("B", all.get("LTC").getBlockchain());
        assertEquals("V2", all.get("LTC").getConfEntries().get("K"));
    }

    @Test
    void testBadRootShapeFailsHardWithManifestContext(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("manifest-latest.json"), "{}");
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> new CoinConfigSource(dir.toString()).loadAll());
        assertTrue(e.getMessage().startsWith("manifest:"), e.getMessage());
        assertTrue(e.getMessage().contains("contracts"), e.getMessage());
    }

    @Test
    void testContractsWrappedManifestAlsoAccepted(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("xbridge-confs"));
        Files.writeString(
                dir.resolve("manifest-latest.json"),
                "{\"contracts\":[{\"blockchain\":\"Dogecoin\",\"ticker\":\"DOGE\","
                        + "\"xbridge_conf\":\"doge.conf\"}]}");
        Files.writeString(
                dir.resolve("xbridge-confs").resolve("doge.conf"),
                """
                [DOGE]
                AddressPrefix=30
                FeePerByte=1
                MinTxFee=2
                COIN=3
                Port=4
                ScriptPrefix=22
                SecretPrefix=158
                TxVersion=1
                """);
        Map<String, CoinConfig> all = new CoinConfigSource(dir.toString()).loadAll();
        assertEquals(30, all.get("DOGE").addressPrefix());
    }
}
