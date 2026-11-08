package io.xlite.daemon.app.net;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

public final class CoinTickerUtils {
    private CoinTickerUtils() {}

    private static final Map<CoinTicker, String> TICKERS = new EnumMap<>(CoinTicker.class);
    private static final Map<String, CoinTicker> TICKERS_BY_NAME = new HashMap<>();

    static {
        register(CoinTicker.BLOCKNET, "BLOCK");
        register(CoinTicker.BITCOIN, "BTC");
        register(CoinTicker.LITECOIN, "LTC");
        register(CoinTicker.DASHCOIN, "DASH");
        register(CoinTicker.DOGECOIN, "DOGE");
        register(CoinTicker.SYSCOIN, "SYS");
        register(CoinTicker.PIVX, "PIVX");
        register(CoinTicker.DIGIBYTE, "DGB");
        register(CoinTicker.BITCOIN_CASH, "BCH");
        register(CoinTicker.RAVENCOIN, "RVN");
        register(CoinTicker.BITCORE, "BTX");
        register(CoinTicker.UNOBTANIUM, "UNO");
        register(CoinTicker.PKOIN, "PKOIN");
        register(CoinTicker.VERGE, "XVG");
    }

    private static void register(CoinTicker ticker, String name) {
        TICKERS.put(ticker, name);
        TICKERS_BY_NAME.put(name, ticker);
    }

    public static String tickerToString(CoinTicker ticker) {
        return TICKERS.get(ticker);
    }

    public static CoinTicker stringToTicker(String string) {
        return TICKERS_BY_NAME.get(string);
    }

    /**
     * Active (mainnet, wallet-capable) tickers: the canonical supported list {@link
     * CoinTicker#coins()}. There are no testnet variants; a delisted coin is excluded from {@code
     * coins()} while its enum variant may linger. (Re-)adding one means the {@code coins()} entry,
     * this string mapping, the mainnet display name, the compiled supplement and the signed-message
     * header together; the source-of-truth test pins the set, mapping and supplement.
     */
    public static CoinTicker[] getActiveTickers() {
        return CoinTicker.coins().toArray(new CoinTicker[0]);
    }

    public static boolean tickerExists(String string) {
        return TICKERS_BY_NAME.containsKey(string);
    }

    public static boolean isActiveTicker(CoinTicker ticker) {
        for (CoinTicker t : getActiveTickers()) {
            if (ticker == t) {
                return true;
            }
        }
        return false;
    }
}
