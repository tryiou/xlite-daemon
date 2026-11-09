package io.xlite.daemon.app.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

class CoinSelectionTest {

    @AfterEach
    void reset() {
        CoinSelection.selectAll();
    }

    @Test
    void blockSelectsTheMasterWallet() {
        CoinSelection.select(List.of("block"));

        assertTrue(CoinSelection.isSelected(CoinTicker.BLOCKNET));
        assertFalse(CoinSelection.isSelected(CoinTicker.BITCOIN));
        assertEquals(List.of(CoinTicker.BLOCKNET), CoinSelection.coins());
    }

    @Test
    void severalTickersKeepTheEnumOrder() {
        CoinSelection.select(List.of("DOGE", "BLOCK"));

        assertEquals(List.of(CoinTicker.BLOCKNET, CoinTicker.DOGECOIN), CoinSelection.coins());
    }

    @Test
    void anUnknownTickerIsRejected() {
        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> CoinSelection.select(List.of("NOPE")));

        assertTrue(error.getMessage().contains("NOPE"));
        assertTrue(error.getMessage().contains("BLOCK"));
    }

    @Test
    void anEmptySelectionMeansEveryCoin() {
        assertEquals(CoinTicker.coins().size(), CoinSelection.coins().size());
    }
}
