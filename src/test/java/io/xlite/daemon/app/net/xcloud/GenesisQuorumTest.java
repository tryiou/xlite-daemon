package io.xlite.daemon.app.net.xcloud;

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

        assertEquals(GenesisQuorum.Status.UNVERIFIED, result.status(), "nothing was asked");
        assertNull(result.genesis(), "so no genesis is known");
        assertTrue(result.dissenters().isEmpty(), "and nobody dissented");
    }

    @Test
    void oneProviderIsUnverified() {
        GenesisQuorum.Result result = GenesisQuorum.evaluate(Map.of("p1", A));

        assertEquals(
                GenesisQuorum.Status.UNVERIFIED, result.status(), "one answer is not a quorum");
        assertEquals(A, result.genesis(), "but the answer is reported");
    }

    @Test
    void twoAgreeingProvidersAreWeak() {
        GenesisQuorum.Result result = GenesisQuorum.evaluate(Map.of("p1", A, "p2", A));

        assertEquals(GenesisQuorum.Status.WEAK, result.status(), "two of two is still weak");
        assertEquals(A, result.genesis(), "the agreed genesis is reported");
        assertTrue(result.dissenters().isEmpty(), "nobody dissented");
    }

    @Test
    void twoDisagreeingProvidersConflict() {
        GenesisQuorum.Result result = GenesisQuorum.evaluate(Map.of("p1", A, "p2", B));

        assertEquals(GenesisQuorum.Status.CONFLICT, result.status(), "a split is a conflict");
        assertNull(result.genesis(), "so no genesis is chosen");
        assertEquals(Set.of("p1", "p2"), result.dissenters(), "every provider dissents");
    }

    @Test
    void twoOfThreeVerifiesAndNamesTheDissenter() {
        GenesisQuorum.Result result = GenesisQuorum.evaluate(Map.of("p1", A, "p2", A, "p3", B));

        assertEquals(GenesisQuorum.Status.VERIFIED, result.status(), "two of three verifies");
        assertEquals(A, result.genesis(), "the majority genesis wins");
        assertEquals(Set.of("p3"), result.dissenters(), "the odd one out is named");
    }

    @Test
    void threeWaySplitConflicts() {
        GenesisQuorum.Result result =
                GenesisQuorum.evaluate(Map.of("p1", A, "p2", B, "p3", "cccc"));

        assertEquals(
                GenesisQuorum.Status.CONFLICT,
                result.status(),
                "three different answers are a conflict");
    }

    @Test
    void threeOfFourVerifies() {
        GenesisQuorum.Result result =
                GenesisQuorum.evaluate(Map.of("p1", A, "p2", A, "p3", A, "p4", B));

        assertEquals(GenesisQuorum.Status.VERIFIED, result.status(), "three of four verifies");
        assertEquals(Set.of("p4"), result.dissenters(), "the odd one out is named");
    }

    @Test
    void threeOfFiveIsBelowTwoThirds() {
        GenesisQuorum.Result result =
                GenesisQuorum.evaluate(Map.of("p1", A, "p2", A, "p3", A, "p4", B, "p5", B));

        assertEquals(
                GenesisQuorum.Status.CONFLICT,
                result.status(),
                "three of five is below two thirds");
    }

    @Test
    void fourOfSixVerifies() {
        GenesisQuorum.Result result =
                GenesisQuorum.evaluate(
                        Map.of("p1", A, "p2", A, "p3", A, "p4", A, "p5", B, "p6", B));

        assertEquals(GenesisQuorum.Status.VERIFIED, result.status(), "four of six is two thirds");
    }
}
