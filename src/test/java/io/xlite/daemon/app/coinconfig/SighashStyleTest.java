package io.xlite.daemon.app.coinconfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The signing policy is compiled in and only cross-checked against the configuration repository, so
 * the mapping between the two and the supplements they must agree with are pinned here.
 */
class SighashStyleTest {

    @Test
    void mapsTheConfigurationTransactionBuilderToItsSignatureHash() {
        assertEquals(
                SighashStyle.LEGACY, SighashStyle.fromCreateTxMethod("BTC"), "BTC builds legacy");
        assertEquals(
                SighashStyle.FORKID, SighashStyle.fromCreateTxMethod("BCH"), "BCH builds fork-id");
        assertEquals(
                SighashStyle.LEGACY,
                SighashStyle.fromCreateTxMethod("btc"),
                "the builder name is matched ignoring case");
        assertEquals(
                SighashStyle.FORKID,
                SighashStyle.fromCreateTxMethod(" bch "),
                "and ignoring surrounding spaces");
    }

    @Test
    void anUnsupportedBuilderHasNoStyle() {
        assertNull(
                SighashStyle.fromCreateTxMethod("PART"), "a builder with no mapping has no style");
        assertNull(SighashStyle.fromCreateTxMethod(null), "a null builder has no style");
        assertNull(SighashStyle.fromCreateTxMethod(""), "a blank builder has no style");
    }

    @Test
    void aCompiledStyleAgreesOnlyWithItsOwnBuilder() {
        assertTrue(
                SighashStyle.FORKID.matchesCreateTxMethod("BCH"),
                "fork-id matches its own builder");
        assertFalse(SighashStyle.FORKID.matchesCreateTxMethod("BTC"), "fork-id rejects legacy");
        assertFalse(
                SighashStyle.FORKID.matchesCreateTxMethod("PART"),
                "fork-id rejects an unmapped builder");
        assertTrue(
                SighashStyle.LEGACY.matchesCreateTxMethod("BTC"), "legacy matches its own builder");
        assertFalse(SighashStyle.LEGACY.matchesCreateTxMethod("BCH"), "legacy rejects fork-id");
        assertFalse(
                SighashStyle.LEGACY.matchesCreateTxMethod(null), "legacy rejects a null builder");
    }

    @Test
    void bitcoinCashCompilesToForkIdAndBitcoinToLegacy() {
        assertEquals(
                SighashStyle.FORKID,
                CompiledCoinSupplement.forTicker("BCH").sighashStyle(),
                "BCH compiles to fork-id");
        assertEquals(
                SighashStyle.LEGACY,
                CompiledCoinSupplement.forTicker("BTC").sighashStyle(),
                "BTC compiles to legacy");
        assertEquals(
                SighashStyle.LEGACY,
                CompiledCoinSupplement.forTicker("BTX").sighashStyle(),
                "a coin with no entry inherits legacy");
        assertEquals(
                SighashStyle.LEGACY,
                CompiledCoinSupplement.forTicker("XVG").sighashStyle(),
                "so does a second one");
    }
}
