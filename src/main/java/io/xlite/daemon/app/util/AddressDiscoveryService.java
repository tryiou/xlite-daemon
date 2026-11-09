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
 * Finds how many of the wallet's derived addresses have been used.
 *
 * <p>One account query answers it: the index expands the watching key, derives addresses until the
 * gap is exhausted, and reports the derivation coordinates of every unspent output. The highest
 * receive-chain index plus one is the address count.
 *
 * <p>Only the receive chain counts. Change outputs have always been paid to an address the wallet
 * already shows, so a change index says nothing about how many addresses a user was given.
 */
public final class AddressDiscoveryService {
    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private static final int RECEIVE_CHAIN = 0;

    private final CoinInstance coinInstance;
    private final XCloudClient client;
    private final String currencyString;
    private boolean complete;

    public AddressDiscoveryService(CoinInstance coinInstance, XCloudClient client) {
        this.coinInstance = coinInstance;
        this.client = client;
        this.currencyString = CoinTickerUtils.tickerToString(coinInstance.getTicker());
    }

    /**
     * The receive-chain address count the index reports.
     *
     * @return the highest used receive index plus one, or 0 when the account holds no unspent
     *     output or the provider cannot answer
     */
    public int discoverAddressCount() {
        String xpub =
                coinInstance
                        .getWallet()
                        .getWatchingKey()
                        .serializePubB58(coinInstance.getNetworkParameters());
        List<XCloudClient.Utxo> utxos;
        try {
            utxos = client.utxos(Account.xpub(xpub));
        } catch (XCloudException error) {
            complete = false;
            LOGGER.warning(getLogPrefix() + " provider refused the account: " + error.getMessage());
            return 0;
        }
        int highest = -1;
        for (XCloudClient.Utxo utxo : utxos) {
            if (utxo.chain() != null && utxo.chain() == RECEIVE_CHAIN && utxo.index() != null) {
                highest = Math.max(highest, utxo.index());
            }
        }
        complete = true;
        return highest + 1;
    }

    /** Whether the last run got an answer from the provider. */
    public boolean wasComplete() {
        return complete;
    }

    private String getLogPrefix() {
        return "[discovery-" + currencyString + "]";
    }
}
