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

    private static List<Integer> used(Integer... values) {
        return Arrays.asList(values);
    }

    /** A client that answers with these highest-used indexes, one per call, last one repeats. */
    private static final class FakeClient extends XCloudClient {
        private final List<Integer> highest;
        private final int derived;
        private final XCloudException failure;
        private final List<XCloudClient.WalletEntry> asked = new ArrayList<>();
        private int calls;

        FakeClient(List<Integer> highest, int derived, XCloudException failure) {
            super("http://127.0.0.1:1", "BLOCK");
            this.highest = highest;
            this.derived = derived;
            this.failure = failure;
        }

        @Override
        public Wallet wallet(List<WalletEntry> entries) throws XCloudException {
            asked.addAll(entries);
            if (failure != null) {
                throw failure;
            }
            int at = Math.min(calls++, highest.size() - 1);
            Integer usedIndex = highest.get(at);
            List<Coin> coins = new ArrayList<>();
            for (WalletEntry entry : entries) {
                coins.add(
                        new Coin(
                                entry.id(),
                                entry.ticker(),
                                0,
                                "",
                                0,
                                true,
                                false,
                                0,
                                false,
                                false,
                                List.of(),
                                null,
                                usedIndex,
                                derived,
                                null));
            }
            return new Wallet(coins);
        }
    }

    private IssuedCountRecovery recovery(FakeClient client) {
        return new IssuedCountRecovery(coinInstance, client);
    }

    @Test
    void theHighestUsedReceiveIndexPlusOneWins() {
        IssuedCountRecovery recovery = recovery(new FakeClient(used(9), 10, null));

        assertEquals(10, recovery.recover(2));
        assertTrue(recovery.wasComplete());
    }

    @Test
    void theLocalCountIsNeverLowered() {
        IssuedCountRecovery recovery = recovery(new FakeClient(used(1), 2, null));

        assertEquals(876, recovery.recover(876));
    }

    @Test
    void aCleanRestoreWidensUntilItFindsAUsedAddress() {
        FakeClient client = new FakeClient(used(null, 1500), 2000, null);
        IssuedCountRecovery recovery = recovery(client);

        assertEquals(1501, recovery.recover(0));
        assertTrue(recovery.wasComplete());
        assertEquals(IssuedCountRecovery.DEFAULT_SCAN_GAP, client.asked.get(0).account().gap());
        assertEquals(IssuedCountRecovery.DEFAULT_SCAN_GAP * 2, client.asked.get(1).account().gap());
    }

    @Test
    void aCleanRestoreThatFindsNothingIsNotComplete() {
        FakeClient client = new FakeClient(used((Integer) null), 0, null);
        IssuedCountRecovery recovery = recovery(client);

        assertEquals(0, recovery.recover(0));
        assertFalse(recovery.wasComplete());
        assertEquals(5, client.asked.size());
        assertEquals(
                IssuedCountRecovery.MAX_SCAN_GAP,
                client.asked.get(client.asked.size() - 1).account().gap());
    }

    @Test
    void aLocalCountIsTrustedWhenNoUsedAddressIsFound() {
        IssuedCountRecovery recovery = recovery(new FakeClient(used((Integer) null), 0, null));

        assertEquals(7, recovery.recover(7));
        assertTrue(recovery.wasComplete());
    }

    @Test
    void aLocalCountSetsTheInitialWindow() {
        FakeClient client = new FakeClient(used((Integer) null), 0, null);
        IssuedCountRecovery recovery = recovery(client);

        recovery.recover(5_000);

        assertEquals(1, client.asked.size());
        assertEquals(5_001, client.asked.get(0).account().gap());
    }

    @Test
    void aRecoveryRequestAsksForTheUsedIndexAndNothingElse() {
        FakeClient client = new FakeClient(used(4), 5, null);
        IssuedCountRecovery recovery = recovery(client);

        recovery.recover(0);

        XCloudClient.WalletEntry entry = client.asked.get(0);
        assertTrue(entry.wantUsed());
        assertFalse(entry.wantHistory());
        assertEquals("never", entry.wantUtxos());
        assertEquals(Account.Type.XPUB, entry.account().type());
    }

    @Test
    void aProviderFailureKeepsTheLocalCountAndIsNotComplete() {
        IssuedCountRecovery recovery =
                recovery(new FakeClient(used(0), 0, new XCloudException(0, 0, "refused", null)));

        assertEquals(12, recovery.recover(12));
        assertFalse(recovery.wasComplete());
    }
}
