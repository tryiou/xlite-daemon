package io.xlite.daemon.app.coinconfig;

import java.util.Map;

/**
 * The per-coin values a config-driven parameter set needs that the blockchain-configuration-files
 * repository does not carry: the chain's {@code MAX_MONEY}, wire protocol version, network id
 * string, and the input-time rule for chains whose transaction nTime is bounded by its parents'
 * nTime. The dust threshold is carried by the configuration repository and read from it, never from
 * here.
 *
 * <p>{@code MAX_MONEY} is the largest amount one output may carry, not the emission cap: a chain
 * with no terminal emission still has one. It is a consensus-era constant that essentially never
 * moves — unlike the bcf-carried data (prefixes, fees), which is why it lives here.
 */
public final class CompiledCoinSupplement {

    /** A coin's non-bcf-carried constants. */
    public static final class Supplement {
        /** The chain's {@code MAX_MONEY} in whole coins; see the table's comment. */
        private final long maxMoneyCoins;

        private final int protocolVersion;
        private final String id;
        private final String chainName;

        /**
         * Whether spending an output requires the spending transaction's nTime to be at least every
         * input parent's nTime. BCF's {@code TxWithTimeField} covers only the field's presence, so
         * the input-time rule is recorded here, from the chain's own source.
         */
        private final boolean requiresParentNTime;

        /**
         * The signature hash the chain's verifier accepts. Consensus, not preference: signing a
         * Bitcoin Cash spend with the legacy hash is rejected with MUST_USE_FORKID.
         */
        private final SighashStyle sighashStyle;

        public Supplement(long maxMoneyCoins, int protocolVersion, String id, String chainName) {
            this(maxMoneyCoins, protocolVersion, id, chainName, false, SighashStyle.LEGACY);
        }

        public Supplement(
                long maxMoneyCoins,
                int protocolVersion,
                String id,
                String chainName,
                boolean requiresParentNTime) {
            this(
                    maxMoneyCoins,
                    protocolVersion,
                    id,
                    chainName,
                    requiresParentNTime,
                    SighashStyle.LEGACY);
        }

        public Supplement(
                long maxMoneyCoins,
                int protocolVersion,
                String id,
                String chainName,
                boolean requiresParentNTime,
                SighashStyle sighashStyle) {
            this.maxMoneyCoins = maxMoneyCoins;
            this.protocolVersion = protocolVersion;
            this.id = id;
            this.chainName = chainName;
            this.requiresParentNTime = requiresParentNTime;
            this.sighashStyle = sighashStyle;
        }

        public long maxMoneyCoins() {
            return maxMoneyCoins;
        }

        public int protocolVersion() {
            return protocolVersion;
        }

        public String id() {
            return id;
        }

        public String chainName() {
            return chainName;
        }

        public boolean requiresParentNTime() {
            return requiresParentNTime;
        }

        public SighashStyle sighashStyle() {
            return sighashStyle;
        }
    }

    /**
     * CashAddr HRP for coins whose chain defines that spelling. A connector's C++ counterpart
     * carries the same default in its compiled init (BCH: {@code cashaddrPrefix = "bitcoincash"} in
     * {@code xbridgewalletconnectorbch.cpp}); the configuration repository does not carry it.
     */
    private static final Map<String, String> CASH_ADDR_PREFIX = Map.of("BCH", "bitcoincash");

    // MAX_MONEY comes from each coin's src/amount.h or src/consensus/amount.h;
    // PROTOCOL_VERSION from its src/version.h. The two rows that differ from that
    // pattern say so.
    private static final Map<String, Supplement> BY_TICKER =
            Map.ofEntries(
                    // XVG src/consensus/tx_verify.cpp rejects a spend whose nTime is
                    // older than an input's origin time, so its parents must be read.
                    Map.entry("XVG", new Supplement(16_555_000_000L, 90_009, "XVG", "main", true)),
                    Map.entry("BLOCK", new Supplement(21_000_000L, 70_713, "BLOCK", "main")),
                    Map.entry(
                            "BTC",
                            new Supplement(21_000_000L, 70_016, "org.bitcoin.production", "main")),
                    // BCHN v29 rejects the legacy preimage with MUST_USE_FORKID
                    // (src/script/sigencoding.cpp), so the signature hash is ForkID.
                    Map.entry(
                            "BCH",
                            new Supplement(
                                    21_000_000L,
                                    70_016,
                                    "BCH",
                                    "main",
                                    false,
                                    SighashStyle.FORKID)),
                    Map.entry("BTX", new Supplement(84_000_000L, 80_008, "BTX", "main")),
                    Map.entry("DASH", new Supplement(21_000_000L, 70_240, "DASH", "main")),
                    Map.entry("DGB", new Supplement(21_000_000_000L, 70_019, "DGB", "main")),
                    Map.entry("DOGE", new Supplement(10_000_000_000L, 70_015, "DOGE", "main")),
                    Map.entry("LTC", new Supplement(84_000_000L, 70_017, "LTC", "main")),
                    // MAX_MONEY is consensus.nMaxMoneyOut (src/chainparams.cpp:235).
                    Map.entry("PIVX", new Supplement(21_000_000L, 70_927, "PIVX", "main")),
                    Map.entry("PKOIN", new Supplement(21_000_000L, 70_016, "PKOIN", "main")),
                    Map.entry("RVN", new Supplement(21_000_000_000L, 70_028, "RVN", "main")),
                    // MAX_MONEY is 1e18-1 base units (src/consensus/amount.h:28), not a
                    // whole-coin multiple. Rounded up by one base unit rather than
                    // down by 0.99999999 coins.
                    Map.entry("SYS", new Supplement(10_000_000_000L, 70_017, "SYS", "main")),
                    Map.entry("UNO", new Supplement(250_000L, 70_002, "UNO", "main")));

    /**
     * Test seam: supplements registered here shadow the compiled table, so a test can construct a
     * coin whose COIN factor is not 1e8. Without it the money math is only reachable for 8-decimal
     * coins, where a hardcoded 1e8 divisor is indistinguishable from the configured one.
     *
     * <p>Held per-thread so a parallel test run cannot have one class's overrides observed by
     * another, and so the value is unreachable once the owning thread dies. It is <em>not</em>
     * self-clearing: surefire reuses one thread across classes, so a test that registers an
     * override and does not call {@link #resetSupplementsForTest()} does carry it into the next
     * class on that thread. The reset in {@code CoinInstanceDivisorTest}'s {@code @AfterEach} is
     * what clears it. Nothing in the daemon sets it.
     */
    private static final ThreadLocal<Map<String, Supplement>> TEST_OVERRIDES =
            ThreadLocal.withInitial(Map::of);

    /**
     * Registers supplements that shadow the compiled table.
     *
     * @param overrides ticker to supplement; replaces the compiled entry
     */
    public static void loadSupplementsForTest(Map<String, Supplement> overrides) {
        TEST_OVERRIDES.set(Map.copyOf(overrides));
    }

    /** Visible for tests only. */
    public static void resetSupplementsForTest() {
        TEST_OVERRIDES.remove();
    }

    /**
     * Returns the compiled constants for one coin.
     *
     * @param ticker manifest ticker (case-sensitive, e.g. {@code LTC})
     * @throws IllegalArgumentException for tickers with no compiled entry
     */
    public static Supplement forTicker(String ticker) {
        Supplement s = TEST_OVERRIDES.get().getOrDefault(ticker, BY_TICKER.get(ticker));
        if (s == null) {
            throw new IllegalArgumentException(
                    "no compiled supplement for ticker '"
                            + ticker
                            + "' — the coin cannot run without its non-config constants");
        }
        return s;
    }

    /** The coin's CashAddr HRP, or an empty string when the chain has no such spelling. */
    public static String cashAddrPrefix(String ticker) {
        return CASH_ADDR_PREFIX.getOrDefault(ticker, "");
    }

    public static boolean supports(String ticker) {
        return TEST_OVERRIDES.get().containsKey(ticker) || BY_TICKER.containsKey(ticker);
    }

    private CompiledCoinSupplement() {}
}
