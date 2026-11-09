package io.xlite.daemon.app.util;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTickerUtils;
import io.xlite.daemon.app.net.xcloud.Account;
import io.xlite.daemon.app.net.xcloud.XCloudClient;
import io.xlite.daemon.app.net.xcloud.XCloudException;

import java.util.List;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * Repairs the number of receive addresses a wallet has issued.
 *
 * <p>Steady-state tracking does not need this: every account query carries a window that covers
 * every issued address, so a used address is always visible. The one thing the local state cannot
 * answer is how far a wallet was used when that state is absent or behind — a restore from mnemonic
 * on a clean data home, or a stale copy of the data directory. One account query with a wide scan
 * window answers it.
 *
 * <p>The scan window is deliberately wider than the steady-state window: on a restore the issued
 * count is zero, so the query has to look past the default gap to find the highest used address. A
 * deeper scan than the default is an explicit choice, capped at the index's own ceiling.
 */
public final class IssuedCountRecovery {
    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    /** Addresses to scan past the known count when nothing local says how far the wallet went. */
    public static final int DEFAULT_SCAN_GAP = 100;

    /** Blockbook's own ceiling for the derivation window. */
    public static final int MAX_SCAN_GAP = 10_000;

    private static final int RECEIVE_CHAIN = 0;

    private final String xpub;
    private final XCloudClient client;
    private final String currencyString;
    private boolean complete;

    public IssuedCountRecovery(CoinInstance coinInstance, XCloudClient client) {
        this.xpub = coinInstance.getWatchingXpub();
        this.client = client;
        this.currencyString = CoinTickerUtils.tickerToString(coinInstance.getTicker());
    }

    /**
     * The issued count a scan supports.
     *
     * @param issued the count local state already claims
     * @return the larger of the local count and the highest used receive index plus one; the local
     *     count is returned unchanged when the provider cannot answer, because a failed scan is not
     *     evidence that addresses disappeared
     */
    public int recover(int issued) {
        int scanGap = Math.min(MAX_SCAN_GAP, Math.max(issued + 1, DEFAULT_SCAN_GAP));
        List<XCloudClient.Utxo> utxos;
        try {
            utxos = client.utxos(Account.xpub(xpub, scanGap));
        } catch (XCloudException error) {
            complete = false;
            LOGGER.warning(getLogPrefix() + " provider refused the account: " + error.getMessage());
            return issued;
        }
        int highest = -1;
        for (XCloudClient.Utxo utxo : utxos) {
            if (utxo.chain() != null && utxo.chain() == RECEIVE_CHAIN && utxo.index() != null) {
                highest = Math.max(highest, utxo.index());
            }
        }
        complete = true;
        return Math.max(issued, highest + 1);
    }

    /** Whether the last run got an answer from the provider. */
    public boolean wasComplete() {
        return complete;
    }

    private String getLogPrefix() {
        return "[recovery-" + currencyString + "]";
    }
}
