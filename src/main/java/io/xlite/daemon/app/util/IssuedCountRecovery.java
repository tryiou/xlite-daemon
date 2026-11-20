package io.xlite.daemon.app.util;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTickerUtils;
import io.xlite.daemon.app.net.xcloud.ChainClient;
import io.xlite.daemon.app.net.xcloud.ChainReader;
import io.xlite.daemon.app.net.xcloud.XCloudException;

import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * Repairs the number of receive addresses a wallet has issued.
 *
 * <p>Steady-state tracking does not need this: the wallet reads the history of every address it
 * holds, so a used address is always visible. The one thing the local state cannot answer is how
 * far a wallet was used when that state is absent or behind — a restore from mnemonic on a clean
 * data home, or a stale copy of the data directory.
 *
 * <p>The index cannot expand an xpub either: it indexes scripts. The hub therefore derives the
 * receive chain itself and reports the highest index that carries any history. That is deliberately
 * not the unspent set: an address that received and spent everything has no UTXO, but it still has
 * history, and a clean restore has to find it.
 *
 * <p>A restore has no local count to start from, so the window is widened until a scan finds a used
 * address. The ceiling is the index's own derivation limit, not an arbitrary client constant.
 */
public final class IssuedCountRecovery {
    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    /** Addresses to scan before widening. */
    public static final int DEFAULT_SCAN_GAP = 1_000;

    /** The index's own ceiling for the derivation window. */
    public static final int MAX_SCAN_GAP = 10_000;

    private final String xpub;
    private final ChainReader reader;
    private final String currencyString;
    private boolean complete;

    public IssuedCountRecovery(CoinInstance coinInstance, ChainReader reader) {
        this.xpub = coinInstance.getWatchingXpub();
        this.reader = reader;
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
        int gap = Math.min(MAX_SCAN_GAP, Math.max(issued + 1, DEFAULT_SCAN_GAP));
        // A clean restore has nothing to trust, so it widens until it finds the end. A local
        // count is authoritative: one wide scan is a safety net, not a reason to walk to 10k.
        boolean mayWiden = issued == 0;
        while (true) {
            ChainClient.Used used;
            int scanGap = gap;
            try {
                used = reader.read(c -> c.xpubUsed(xpub, scanGap));
            } catch (XCloudException error) {
                complete = false;
                LOGGER.warning(() ->
                        getLogPrefix() + " provider refused the account: " + error.getMessage());
                return issued;
            }
            if (used.highestUsedIndex() != null) {
                complete = true;
                return Math.max(issued, used.highestUsedIndex() + 1);
            }
            if (!mayWiden || gap >= MAX_SCAN_GAP) {
                if (issued > 0) {
                    complete = true;
                    return issued;
                }
                complete = false;
                LOGGER.warning(() ->
                        getLogPrefix()
                                + " scanned "
                                + used.derivedCount()
                                + " derived addresses without finding a used one; cannot prove"
                                + " the wallet is empty");
                return issued;
            }
            gap = Math.min(MAX_SCAN_GAP, gap * 2);
        }
    }

    /** Whether the last run found the end of the wallet (or could trust the local count). */
    public boolean wasComplete() {
        return complete;
    }

    private String getLogPrefix() {
        return "[recovery-" + currencyString + "]";
    }
}
