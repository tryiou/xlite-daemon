package io.xlite.daemon.app.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.xcloud.Account;
import io.xlite.daemon.app.net.xcloud.XCloudClient;
import io.xlite.daemon.app.net.xcloud.XCloudException;
import io.xlite.daemon.app.util.IssuedCountRecovery;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

class IssuedCountRecoveryTest extends TestHelper {

    private CoinInstance coinInstance;

    @BeforeEach
    void setup() {
        commonSetup();

        coinInstance = CoinInstance.getInstance(CoinTicker.BLOCKNET);
        assertNotNull(coinInstance);
        char[] pw = getPassword().toCharArray();
        try {
            assertNull(coinInstance.init(pw, getMnemonic(), false));
        } finally {
            Arrays.fill(pw, '\0');
        }
    }

    @AfterAll
    static void cleanup() {
        commonCleanup();
    }

    private static XCloudClient.Utxo receive(int index, String address) {
        return new XCloudClient.Utxo("tx-" + index, 0, 10, false, 1000L, address, 0, index);
    }

    private static XCloudClient.Utxo change(int index, String address) {
        return new XCloudClient.Utxo("tx-c" + index, 0, 10, false, 1000L, address, 1, index);
    }

    /** A client that answers with these rows and records the account it was asked about. */
    private static final class FakeClient extends XCloudClient {
        private final List<XCloudClient.Utxo> rows;
        private final XCloudException failure;
        private final List<Account> asked = new ArrayList<>();

        FakeClient(List<XCloudClient.Utxo> rows, XCloudException failure) {
            super("http://127.0.0.1:1", "BLOCK");
            this.rows = rows;
            this.failure = failure;
        }

        @Override
        public List<Utxo> utxos(Account account) throws XCloudException {
            asked.add(account);
            if (failure != null) {
                throw failure;
            }
            return rows;
        }
    }

    private IssuedCountRecovery recovery(FakeClient client) {
        return new IssuedCountRecovery(coinInstance, client);
    }

    @Test
    void theHighestUsedReceiveIndexPlusOneWins() {
        IssuedCountRecovery recovery =
                recovery(
                        new FakeClient(
                                List.of(receive(0, "a"), receive(4, "b"), receive(9, "c")), null));

        assertEquals(10, recovery.recover(2));
        assertTrue(recovery.wasComplete());
    }

    @Test
    void theLocalCountIsNeverLowered() {
        IssuedCountRecovery recovery = recovery(new FakeClient(List.of(receive(1, "a")), null));

        assertEquals(876, recovery.recover(876));
    }

    @Test
    void changeIndicesDoNotCount() {
        IssuedCountRecovery recovery =
                recovery(
                        new FakeClient(
                                List.of(receive(1, "a"), change(2, "b"), change(40, "c")), null));

        assertEquals(2, recovery.recover(0));
    }

    @Test
    void theScanIsWiderThanTheSteadyStateWindow() {
        FakeClient client = new FakeClient(List.of(), null);
        IssuedCountRecovery recovery = recovery(client);

        recovery.recover(0);
        recovery.recover(300);

        assertEquals(IssuedCountRecovery.DEFAULT_SCAN_GAP, client.asked.get(0).gap());
        assertEquals(301, client.asked.get(1).gap());
    }

    @Test
    void anAccountWithoutUnspentOutputsKeepsTheLocalCount() {
        IssuedCountRecovery recovery = recovery(new FakeClient(List.of(), null));

        assertEquals(7, recovery.recover(7));
        assertTrue(recovery.wasComplete());
    }

    @Test
    void rowsWithoutCoordinatesAreIgnored() {
        IssuedCountRecovery recovery =
                recovery(
                        new FakeClient(
                                List.of(
                                        new XCloudClient.Utxo("t", 0, 10, false, 1000L, "a"),
                                        receive(3, "b")),
                                null));

        assertEquals(4, recovery.recover(0));
    }

    @Test
    void aProviderFailureKeepsTheLocalCountAndIsNotComplete() {
        IssuedCountRecovery recovery =
                recovery(new FakeClient(List.of(), new XCloudException(0, 0, "refused", null)));

        assertEquals(12, recovery.recover(12));
        assertFalse(recovery.wasComplete());
    }
}
