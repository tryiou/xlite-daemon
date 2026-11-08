package io.xlite.daemon.app.net.electrumx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ProviderPoolSnapshotTest {

    @Test
    void anEmptyPoolReportsNoProvidersAndUnverified() {
        ProviderPool pool = new ProviderPool("BLOCK");

        ProviderPool.State state = pool.snapshot();

        assertTrue(state.providers().isEmpty());
        assertEquals("UNVERIFIED", state.genesisStatus());
        assertNull(state.genesis());
        pool.close();
    }
}
