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
import io.xlite.daemon.app.util.AddressDiscoveryService;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

class AddressDiscoveryServiceTest extends TestHelper {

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

    private static XCloudClient clientReturning(
            List<XCloudClient.Utxo> utxos, XCloudException failure) {
        return new XCloudClient("http://127.0.0.1:1", "BLOCK") {
            @Override
            public List<Utxo> utxos(Account account) throws XCloudException {
                if (failure != null) {
                    throw failure;
                }
                return utxos;
            }
        };
    }

    private AddressDiscoveryService service(List<XCloudClient.Utxo> utxos) {
        return new AddressDiscoveryService(coinInstance, clientReturning(utxos, null));
    }

    @Test
    void theHighestReceiveIndexPlusOneIsTheCount() {
        AddressDiscoveryService discovery =
                service(List.of(receive(0, "a"), receive(4, "b"), receive(9, "c")));

        assertEquals(10, discovery.discoverAddressCount());
        assertTrue(discovery.wasComplete());
    }

    @Test
    void changeIndicesDoNotCount() {
        AddressDiscoveryService discovery =
                service(List.of(receive(1, "a"), change(2, "b"), change(40, "c")));

        assertEquals(2, discovery.discoverAddressCount());
    }

    @Test
    void anAccountWithoutUnspentOutputsReportsZero() {
        AddressDiscoveryService discovery = service(List.of());

        assertEquals(0, discovery.discoverAddressCount());
        assertTrue(discovery.wasComplete());
    }

    @Test
    void rowsWithoutCoordinatesAreIgnored() {
        AddressDiscoveryService discovery =
                service(
                        List.of(
                                new XCloudClient.Utxo("t", 0, 10, false, 1000L, "a"),
                                receive(3, "b")));

        assertEquals(4, discovery.discoverAddressCount());
    }

    @Test
    void aProviderFailureIsNotComplete() {
        AddressDiscoveryService discovery =
                new AddressDiscoveryService(
                        coinInstance,
                        clientReturning(List.of(), new XCloudException(0, 0, "refused", null)));

        assertEquals(0, discovery.discoverAddressCount());
        assertFalse(discovery.wasComplete());
    }
}
