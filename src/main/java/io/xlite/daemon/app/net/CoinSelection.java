package io.xlite.daemon.app.net;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The coins this process starts.
 *
 * <p>Unset means every supported coin, which is what a normal wallet run wants. A run that names
 * its coins (a rig testing one service node, for instance) starts only those: no instance, no RPC
 * listener and no provider pool exists for the rest.
 */
public final class CoinSelection {

    private static volatile Set<CoinTicker> selected;

    private CoinSelection() {}

    /**
     * Limits the process to the named tickers.
     *
     * @param names display tickers, case-insensitive ({@code BLOCK}, not {@code BLOCKNET});
     *     repeated or duplicate names are allowed
     * @throws IllegalArgumentException when a name is not a supported ticker
     */
    public static synchronized void select(List<String> names) {
        if (names == null || names.isEmpty()) {
            throw new IllegalArgumentException("no ticker given");
        }
        EnumSet<CoinTicker> chosen = EnumSet.noneOf(CoinTicker.class);
        for (String name : names) {
            String text = name == null ? "" : name.trim().toUpperCase(Locale.ROOT);
            CoinTicker ticker = CoinTickerUtils.stringToTicker(text);
            if (ticker == null) {
                throw new IllegalArgumentException(
                        "unknown ticker '" + text + "' (accepted: " + supported() + ")");
            }
            chosen.add(ticker);
        }
        selected = chosen;
    }

    /** Starts every supported coin again. */
    public static synchronized void selectAll() {
        selected = null;
    }

    public static boolean isSelected(CoinTicker ticker) {
        Set<CoinTicker> current = selected;
        return current == null || current.contains(ticker);
    }

    /** The coins this process starts, in the enum's own order. */
    public static List<CoinTicker> coins() {
        List<CoinTicker> out = new ArrayList<>();
        for (CoinTicker ticker : CoinTicker.coins()) {
            if (isSelected(ticker)) {
                out.add(ticker);
            }
        }
        return out;
    }

    /** The accepted ticker names, for a startup error message. */
    public static String supported() {
        StringBuilder names = new StringBuilder();
        for (CoinTicker ticker : CoinTicker.coins()) {
            if (names.length() > 0) {
                names.append(", ");
            }
            names.append(CoinTickerUtils.tickerToString(ticker));
        }
        return names.toString();
    }
}
