package io.xlite.daemon.app.net;

import static org.junit.jupiter.api.Assertions.*;

import io.xlite.daemon.app.coinconfig.CompiledCoinSupplement;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

/**
 * The {@link CoinTicker} enum is the single source of truth for supported coins. Everything else
 * derives: active set, string mappings, compiled chain supplements. Adding/delisting a coin is one
 * enum edit; any hand-maintained parallel list drifting from it fails here.
 */
public class CoinTickerSourceOfTruthTest {

    @Test
    void testActiveTickersMatchEnum() {
        // The full explicit active set: a dropped/added middle coin changes
        // this set and fails here (a purely derived expectation would shrink
        // together with production and pass silently).
        Set<CoinTicker> expected =
                EnumSet.of(
                        CoinTicker.BLOCKNET,
                        CoinTicker.BITCOIN,
                        CoinTicker.BITCOIN_CASH,
                        CoinTicker.LITECOIN,
                        CoinTicker.DASHCOIN,
                        CoinTicker.DOGECOIN,
                        CoinTicker.SYSCOIN,
                        CoinTicker.PIVX,
                        CoinTicker.DIGIBYTE,
                        CoinTicker.RAVENCOIN,
                        CoinTicker.BITCORE,
                        CoinTicker.UNOBTANIUM,
                        CoinTicker.PKOIN,
                        CoinTicker.VERGE);
        Set<CoinTicker> active = new HashSet<>(Arrays.asList(CoinTickerUtils.getActiveTickers()));
        assertEquals(expected, active, "the active ticker set is exactly the pinned one");
        // Spare rows for inactive coins (e.g. the BCH supplement entry, kept
        // for future activation) are intentional and NOT flagged here; only
        // the active set is pinned.
        for (CoinTicker t : CoinTickerUtils.getActiveTickers()) {
            assertTrue(CoinTickerUtils.isActiveTicker(t), t.name() + " is active");
        }
    }

    @Test
    void testEveryActiveTickerResolvesBothWays() {
        for (CoinTicker t : CoinTickerUtils.getActiveTickers()) {
            String s = CoinTickerUtils.tickerToString(t);
            assertNotNull(s, t.name() + " has no string form");
            assertEquals(t, CoinTickerUtils.stringToTicker(s), s + " resolves back to its ticker");
        }
    }

    @Test
    void testEveryActiveCoinHasCompiledSupplement() {
        // Every active coin is configured from the configuration repository,
        // which needs a supplement row for the values that repository does not
        // carry. A coin without one fails wallet init with UNSUPPORTEDCOIN.
        for (CoinTicker t : CoinTickerUtils.getActiveTickers()) {
            assertDoesNotThrow(
                    () -> CompiledCoinSupplement.forTicker(CoinTickerUtils.tickerToString(t)),
                    t.name());
        }
    }
}
