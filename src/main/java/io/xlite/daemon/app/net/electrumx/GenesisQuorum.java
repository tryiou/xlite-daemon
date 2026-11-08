package io.xlite.daemon.app.net.electrumx;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Decides which genesis hash a coin's providers agree on.
 *
 * <p>Three or more providers need a two-thirds majority. One provider is {@link Status#UNVERIFIED},
 * two are {@link Status#WEAK}, and a split with no majority is {@link Status#CONFLICT}. The caller
 * decides whether to serve a weak or conflicting set; this class only reports the arithmetic.
 */
final class GenesisQuorum {

    enum Status {
        VERIFIED,
        WEAK,
        UNVERIFIED,
        CONFLICT
    }

    record Result(Status status, String genesis, Set<String> dissenters) {}

    private record Vote(String genesis, int count, boolean tie) {}

    private GenesisQuorum() {}

    /**
     * @param genesisByPubkey genesis reported by each WS_OK provider, keyed by its public key
     */
    static Result evaluate(Map<String, String> genesisByPubkey) {
        Map<String, Integer> counts = count(genesisByPubkey);
        int total = counts.values().stream().mapToInt(Integer::intValue).sum();
        if (total == 0) {
            return new Result(Status.UNVERIFIED, null, Set.of());
        }
        Vote vote = vote(counts);
        if (vote.tie()) {
            return conflict(genesisByPubkey);
        }
        Set<String> dissenters = dissenters(genesisByPubkey, vote.genesis());
        if (total == 1) {
            return new Result(Status.UNVERIFIED, vote.genesis(), dissenters);
        }
        if (total == 2) {
            return new Result(Status.WEAK, vote.genesis(), dissenters);
        }
        int required = (2 * total + 2) / 3;
        if (vote.count() >= required) {
            return new Result(Status.VERIFIED, vote.genesis(), dissenters);
        }
        return conflict(genesisByPubkey);
    }

    private static Map<String, Integer> count(Map<String, String> genesisByPubkey) {
        Map<String, Integer> counts = new HashMap<>();
        for (String genesis : genesisByPubkey.values()) {
            if (genesis != null && !genesis.isBlank()) {
                counts.merge(genesis, 1, Integer::sum);
            }
        }
        return counts;
    }

    private static Vote vote(Map<String, Integer> counts) {
        String winner = null;
        int winnerCount = 0;
        boolean tie = false;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > winnerCount) {
                winner = entry.getKey();
                winnerCount = entry.getValue();
                tie = false;
            } else if (entry.getValue() == winnerCount) {
                tie = true;
            }
        }
        return new Vote(winner, winnerCount, tie);
    }

    private static Set<String> dissenters(Map<String, String> genesisByPubkey, String winner) {
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, String> entry : genesisByPubkey.entrySet()) {
            if (!winner.equals(entry.getValue())) {
                out.add(entry.getKey());
            }
        }
        return out;
    }

    private static Result conflict(Map<String, String> genesisByPubkey) {
        return new Result(Status.CONFLICT, null, new HashSet<>(genesisByPubkey.keySet()));
    }
}
