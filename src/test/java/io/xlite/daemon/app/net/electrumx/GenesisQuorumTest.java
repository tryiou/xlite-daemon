package io.xlite.daemon.app.net.electrumx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

class GenesisQuorumTest {

    private static final String A = "aaaa";
    private static final String B = "bbbb";

    @Test
    void noProvidersIsUnverified() {
        GenesisQuorum.Result result = GenesisQuorum.evaluate(Map.of());

        assertEquals(GenesisQuorum.Status.UNVERIFIED, result.status());
        assertNull(result.genesis());
        assertTrue(result.dissenters().isEmpty());
    }

    @Test
    void oneProviderIsUnverified() {
        GenesisQuorum.Result result = GenesisQuorum.evaluate(Map.of("p1", A));

        assertEquals(GenesisQuorum.Status.UNVERIFIED, result.status());
        assertEquals(A, result.genesis());
    }

    @Test
    void twoAgreeingProvidersAreWeak() {
        GenesisQuorum.Result result = GenesisQuorum.evaluate(Map.of("p1", A, "p2", A));

        assertEquals(GenesisQuorum.Status.WEAK, result.status());
        assertEquals(A, result.genesis());
        assertTrue(result.dissenters().isEmpty());
    }

    @Test
    void twoDisagreeingProvidersConflict() {
        GenesisQuorum.Result result = GenesisQuorum.evaluate(Map.of("p1", A, "p2", B));

        assertEquals(GenesisQuorum.Status.CONFLICT, result.status());
        assertNull(result.genesis());
        assertEquals(Set.of("p1", "p2"), result.dissenters());
    }

    @Test
    void twoOfThreeVerifiesAndNamesTheDissenter() {
        GenesisQuorum.Result result = GenesisQuorum.evaluate(Map.of("p1", A, "p2", A, "p3", B));

        assertEquals(GenesisQuorum.Status.VERIFIED, result.status());
        assertEquals(A, result.genesis());
        assertEquals(Set.of("p3"), result.dissenters());
    }

    @Test
    void threeWaySplitConflicts() {
        GenesisQuorum.Result result =
                GenesisQuorum.evaluate(Map.of("p1", A, "p2", B, "p3", "cccc"));

        assertEquals(GenesisQuorum.Status.CONFLICT, result.status());
    }

    @Test
    void threeOfFourVerifies() {
        GenesisQuorum.Result result =
                GenesisQuorum.evaluate(Map.of("p1", A, "p2", A, "p3", A, "p4", B));

        assertEquals(GenesisQuorum.Status.VERIFIED, result.status());
        assertEquals(Set.of("p4"), result.dissenters());
    }

    @Test
    void threeOfFiveIsBelowTwoThirds() {
        GenesisQuorum.Result result =
                GenesisQuorum.evaluate(Map.of("p1", A, "p2", A, "p3", A, "p4", B, "p5", B));

        assertEquals(GenesisQuorum.Status.CONFLICT, result.status());
    }

    @Test
    void fourOfSixVerifies() {
        GenesisQuorum.Result result =
                GenesisQuorum.evaluate(
                        Map.of("p1", A, "p2", A, "p3", A, "p4", A, "p5", B, "p6", B));

        assertEquals(GenesisQuorum.Status.VERIFIED, result.status());
    }
}
