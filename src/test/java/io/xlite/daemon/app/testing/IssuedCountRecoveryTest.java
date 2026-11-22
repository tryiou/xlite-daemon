package io.xlite.daemon.app.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.xlite.daemon.app.net.CoinInstance;
import io.xlite.daemon.app.net.CoinTicker;
import io.xlite.daemon.app.net.xcloud.ChainReader;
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
        assertNotNull(coinInstance, "the blocknet wallet is available");
        char[] pw = getPassword().toCharArray();
        try {
            assertNull(
                    coinInstance.init(pw, getMnemonic(), false), "the fixture wallet initialises");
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
        private final List<Integer> askedGaps = new ArrayList<>();
        private int calls;

        FakeClient(List<Integer> highest, int derived, XCloudException failure) {
            super("http://127.0.0.1:1", "BLOCK");
            this.highest = highest;
            this.derived = derived;
            this.failure = failure;
        }

        @Override
        public Used xpubUsed(String xpub, int gap) throws XCloudException {
            askedGaps.add(gap);
            if (failure != null) {
                throw failure;
            }
            int at = Math.min(calls, highest.size() - 1);
            calls++;
            return new Used(highest.get(at), derived);
        }
    }

    private IssuedCountRecovery recovery(FakeClient client) {
        return new IssuedCountRecovery(coinInstance, new FakeReader(client));
    }

    /** A reader that answers every operation from the one provider client. */
    private static final class FakeReader implements ChainReader {
        private final FakeClient client;

        private FakeReader(FakeClient client) {
            this.client = client;
        }

        @Override
        public <T> T read(Operation<T> operation) throws XCloudException {
            return operation.run(client);
        }

        @Override
        public boolean hasServing() {
            return true;
        }
    }

    @Test
    void theHighestUsedReceiveIndexPlusOneWins() {
        IssuedCountRecovery recovery = recovery(new FakeClient(used(9), 10, null));

        assertEquals(10, recovery.recover(2), "the highest used index plus one wins");
        assertTrue(recovery.wasComplete(), "a used address was found");
    }

    @Test
    void theLocalCountIsNeverLowered() {
        IssuedCountRecovery recovery = recovery(new FakeClient(used(1), 2, null));

        assertEquals(876, recovery.recover(876), "a local count above the chain is kept");
    }

    @Test
    void aCleanRestoreWidensUntilItFindsAUsedAddress() {
        FakeClient client = new FakeClient(used(null, 1500), 2000, null);
        IssuedCountRecovery recovery = recovery(client);

        assertEquals(1501, recovery.recover(0), "the first used index plus one");
        assertTrue(recovery.wasComplete(), "the scan reached a used address");
        assertEquals(
                IssuedCountRecovery.DEFAULT_SCAN_GAP,
                client.askedGaps.get(0),
                "the first window is the default gap");
        assertEquals(
                IssuedCountRecovery.DEFAULT_SCAN_GAP * 2,
                client.askedGaps.get(1),
                "and it doubles when nothing is found");
    }

    @Test
    void aCleanRestoreThatFindsNothingIsNotComplete() {
        FakeClient client = new FakeClient(used((Integer) null), 0, null);
        IssuedCountRecovery recovery = recovery(client);

        assertEquals(0, recovery.recover(0), "nothing was found, so nothing is derived");
        assertFalse(recovery.wasComplete(), "a scan that found nothing is not complete");
        assertEquals(
                5, client.askedGaps.size(), "the scan stops after the capped number of windows");
        assertEquals(
                IssuedCountRecovery.MAX_SCAN_GAP,
                client.askedGaps.get(client.askedGaps.size() - 1),
                "and the last window is capped");
    }

    @Test
    void aLocalCountIsTrustedWhenNoUsedAddressIsFound() {
        IssuedCountRecovery recovery = recovery(new FakeClient(used((Integer) null), 0, null));

        assertEquals(7, recovery.recover(7), "with no used address the local count stands");
        assertTrue(recovery.wasComplete(), "a complete scan that found nothing is still complete");
    }

    @Test
    void aLocalCountSetsTheInitialWindow() {
        FakeClient client = new FakeClient(used((Integer) null), 0, null);
        IssuedCountRecovery recovery = recovery(client);

        recovery.recover(5_000);

        assertEquals(1, client.askedGaps.size(), "only one window is asked for");
        assertEquals(5_001, client.askedGaps.get(0), "the local count sets the window size");
    }

    @Test
    void aProviderFailureKeepsTheLocalCountAndIsNotComplete() {
        IssuedCountRecovery recovery =
                recovery(new FakeClient(used(0), 0, new XCloudException(0, 0, "refused", null)));

        assertEquals(12, recovery.recover(12), "a provider failure keeps the local count");
        assertFalse(recovery.wasComplete(), "and the recovery is not complete");
    }
}
