package io.xlite.daemon.app.coinconfig;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.Map;

class XBridgeConfParserTest {

    private static final String SAMPLE =
            """
            # top comment
            [LTC]
            Title=Litecoin
              AddressPrefix = 48\s\s
            FeePerByte=10
            ; ini-style comment

            [BLOCK]
            Title=Blocknet
            AddressPrefix=26
            """;

    @Test
    void testSectionsAndKeysParsed() {
        Map<String, Map<String, String>> all = XBridgeConfParser.parse(SAMPLE);
        assertEquals(2, all.size(), "both sections are kept");
        Map<String, String> ltc = all.get("LTC");
        assertEquals("48", ltc.get("AddressPrefix"), "LTC address prefix");
        assertEquals("10", ltc.get("FeePerByte"), "LTC fee per byte");
        assertEquals("Litecoin", ltc.get("Title"), "LTC title");
        assertEquals("26", all.get("BLOCK").get("AddressPrefix"), "BLOCK address prefix");
    }

    @Test
    void testValuesTrimmedCommentsSkipped() {
        Map<String, Map<String, String>> all = XBridgeConfParser.parse(SAMPLE);
        assertFalse(all.get("LTC").containsKey("# top comment"), "a hash comment is not a key");
        assertFalse(
                all.get("LTC").containsKey("; ini-style comment"),
                "an ini-style comment is not a key");
        assertEquals(
                "48",
                all.get("LTC").get("AddressPrefix"),
                "the value's surrounding spaces are trimmed");
    }

    @Test
    void testMalformedLineOutsideSectionThrows() {
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> XBridgeConfParser.parse("Orphan=1\n[A]\nK=V\n"));
        assertTrue(
                e.getMessage().contains("outside any section"),
                "the failure names the orphan line, got: " + e.getMessage());
    }

    @Test
    void testMalformedLineInsideSectionThrows() {
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> XBridgeConfParser.parse("[A]\nJustAK\nK=V\n"));
        assertTrue(
                e.getMessage().contains("in [A]"),
                "the failure names the section, got: " + e.getMessage());
    }

    @Test
    void testNestedBracketHeaderThrows() {
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> XBridgeConfParser.parse("[A][B]\nK=V\n"));
        assertTrue(
                e.getMessage().contains("Malformed section header"),
                "the failure names the malformed header, got: " + e.getMessage());
    }

    @Test
    void testDuplicateKeysLastWins() {
        Map<String, Map<String, String>> all = XBridgeConfParser.parse("[A]\nK=1\nK=2\n");
        assertEquals("2", all.get("A").get("K"), "the last duplicate key wins");
    }

    @Test
    void testDuplicateSectionsMerge() {
        Map<String, Map<String, String>> all = XBridgeConfParser.parse("[A]\nK=1\n[A]\nJ=2\n");
        assertEquals(1, all.size(), "the two A sections are one");
        assertEquals("1", all.get("A").get("K"), "the first section's key survives");
        assertEquals("2", all.get("A").get("J"), "and the second's key is merged in");
    }

    @Test
    void testUtf8BomStrippedBeforeFirstSection() {
        Map<String, Map<String, String>> all =
                XBridgeConfParser.parse("\uFEFF[LTC]\nAddressPrefix=48\n");
        assertEquals(
                "48", all.get("LTC").get("AddressPrefix"), "the BOM is not part of the first key");
    }

    @Test
    void testEmptySectionHeaderThrows() {
        assertThrows(IllegalStateException.class, () -> XBridgeConfParser.parse("[]\nK=V\n"));
    }

    @Test
    void testCrlfHandled() {
        Map<String, Map<String, String>> all = XBridgeConfParser.parse("[X]\r\nA=1\r\n");
        assertEquals("1", all.get("X").get("A"), "a CRLF line ending is accepted");
    }

    @Test
    void testEmptyInputYieldsEmptyMap() {
        assertTrue(XBridgeConfParser.parse("").isEmpty(), "empty input parses to no sections");
    }
}
