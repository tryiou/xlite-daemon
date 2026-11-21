package io.xlite.daemon.app.coinconfig;

import static org.junit.jupiter.api.Assertions.*;

import io.xlite.daemon.app.net.xcloud.ScriptHashes;
import io.xlite.daemon.app.testing.CoinFixture;

import org.bitcoinj.core.Address;
import org.bitcoinj.core.Context;
import org.bitcoinj.core.NetworkParameters;
import org.bitcoinj.crypto.ChildNumber;
import org.bitcoinj.crypto.DeterministicKey;
import org.bitcoinj.crypto.HDKeyDerivation;
import org.bitcoinj.script.Script.ScriptType;
import org.bitcoinj.wallet.DeterministicSeed;
import org.bitcoinj.wallet.UnreadableWalletException;
import org.bitcoinj.wallet.Wallet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Pins the derivation the index hub must reproduce.
 *
 * <p>The hub expands the wallet's xpub itself, so its derivation has to agree with the daemon's
 * byte for byte: a different account path, script type or address prefix would silently index the
 * wrong scripts and the wallet would see an empty history. This test pins the daemon's own output
 * for one fixed public seed, and the hub's test pins the same values, so either side drifting fails
 * on its own terms.
 *
 * <p>The account key is {@code m/0'}: {@code KeyChainGroupStructure.DEFAULT} maps P2PKH to {@code
 * ACCOUNT_ZERO_PATH}. Receive is {@code m/0'/0/i}, change {@code m/0'/1/i}. The extended-key
 * version is BIP32's own ({@code 0x0488B21E}), so the xpub is the same string for every coin; only
 * the address prefix differs.
 *
 * <p>The seed is a fixed public test mnemonic, never a wallet's.
 */
@DisplayName("Pins the wallet derivation vector the index hub must match")
class DerivationVectorTest {

    private static final String MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"
                    + " abandon about";

    /** The account xpub, identical for every coin because the version bytes are BIP32's own. */
    private static final String XPUB =
            "xpub68jrRzQopSUQm76hJ6TNtiJMJfhj38u1X12xCzExrw388hcN443UVnYpswdUkV7vPJ3KayiCdp3Q5E23s4wvkucohVTh7eSstJdBFyn2DMx";

    /** One coin's prefixes and the addresses the daemon derives from the fixed seed. */
    private record Vector(
            int addressPrefix,
            int scriptPrefix,
            String receive0,
            String receive1,
            String change0) {}

    private static final Map<String, Vector> VECTORS =
            Map.ofEntries(
                    Map.entry(
                            "BLOCK",
                            new Vector(
                                    26,
                                    28,
                                    "BZunc4biJKhhbixkpBkobzZ4NM1nguN2RT",
                                    "BdrfP54Ug5tiBAXFK9fPLsgxe5d9m5QxWQ",
                                    "BpfL64vzoSeAuXz5P5XsJSzC5ttMZ6YwYB")),
                    Map.entry(
                            "BTC",
                            new Vector(
                                    0,
                                    5,
                                    "17871ErDqdevLTLWBH6WzjUc1EKGDQzCMA",
                                    "1B4ynFJzDPqvuttzgF16jccWGxvdJwHSWr",
                                    "1MseVFBWLkbPeGMpkAsahBujinBq3QjGo4")),
                    Map.entry(
                            "BTX",
                            new Vector(
                                    3,
                                    125,
                                    "2K8uxZk5yB3YnkkmFY6UT7Hxtk66HgVSgW",
                                    "2P5njaCrLwEZNCKFkW14BzRsAUhTSDgu26",
                                    "2ZtTSa5NUHz26Zn5pRsY9Zj6cHxf94KZ2P")),
                    Map.entry(
                            "LTC",
                            new Vector(
                                    48,
                                    50,
                                    "LRM4GTA3vHtybG2fMR5pGkYNDSgYKiWhGw",
                                    "LVHw3TcpJ45zAhb9rNzQ1dgGVBHuQpLvcg",
                                    "Lg6bkTVLRQqSu53yvJrsyCyVvzZ78jmmRj")),
                    Map.entry(
                            "DASH",
                            new Vector(
                                    76,
                                    16,
                                    "XgowqVW7oLsWVPw63AQjrGAPqZtx9z1brs",
                                    "XkkpcVxtB74X4qVaY8KKb9JJ7JWKNWJx4x",
                                    "XwZVKVqQJToyoCxQc4BoYibXZ7mX49SVq2")),
                    Map.entry(
                            "DGB",
                            new Vector(
                                    30,
                                    63,
                                    "DBGCYVns93ZCsTX6us65YVeCtN3ZWtFkBm",
                                    "DFD5KWFdWokDSu5bQpzfHNn7A6evdPbQYj",
                                    "DS1k2W89eAVgBGYRUks9Ex5Lbuv8J6PGHx")),
                    Map.entry(
                            "DOGE",
                            new Vector(
                                    30,
                                    22,
                                    "DBGCYVns93ZCsTX6us65YVeCtN3ZWtFkBm",
                                    "DFD5KWFdWokDSu5bQpzfHNn7A6evdPbQYj",
                                    "DS1k2W89eAVgBGYRUks9Ex5Lbuv8J6PGHx")),
                    Map.entry(
                            "SYS",
                            new Vector(
                                    63,
                                    5,
                                    "STR735dNZzr7rm7xii5bYddAf1YgxBVyAv",
                                    "SXMyp668wm38SCgTDfzBHWm4vkA44wpfeb",
                                    "SiAeX5xf57nbAa9HHbrfF64JNZRFqLQGGm")),
                    Map.entry(
                            "PIVX",
                            new Vector(
                                    30,
                                    13,
                                    "DBGCYVns93ZCsTX6us65YVeCtN3ZWtFkBm",
                                    "DFD5KWFdWokDSu5bQpzfHNn7A6evdPbQYj",
                                    "DS1k2W89eAVgBGYRUks9Ex5Lbuv8J6PGHx")),
                    Map.entry(
                            "UNO",
                            new Vector(
                                    130,
                                    30,
                                    "uR4X1Mbg95tpeoTmMpPx32rspootaoEMZy",
                                    "uV1PnN4SWr5qEF2FrnJXmuzn6YRFiUx9jm",
                                    "ufp4VMvxeCqHxcV5viB1jVJ1YMgTVAkLsY")),
                    Map.entry(
                            "PKOIN",
                            new Vector(
                                    55,
                                    80,
                                    "PEiHADF4tZ97KJ1GXMR3fdSscyV9Kf2KZA",
                                    "PJf9wDhqGKL7tjZm2KKdQWamti6WRWmn1C",
                                    "PVTpeDaMPg5ad72b6FC7N5t1LXMi9FiXBF")),
                    Map.entry(
                            "RVN",
                            new Vector(
                                    60,
                                    122,
                                    "RFQJ5kjWSTTVQThheT5e6FoomVmrpioz7o",
                                    "RKMArmCGpDeVyuGC9QzDq8wi3EPDy9WwFv",
                                    "RW9qZm4nwaPxiGj2DLrhniEwV3eRdpD4RQ")),
                    Map.entry(
                            "XVG",
                            new Vector(
                                    30,
                                    33,
                                    "DBGCYVns93ZCsTX6us65YVeCtN3ZWtFkBm",
                                    "DFD5KWFdWokDSu5bQpzfHNn7A6evdPbQYj",
                                    "DS1k2W89eAVgBGYRUks9Ex5Lbuv8J6PGHx")));

    private static NetworkParameters parameters(String ticker, Vector vector) {
        // The secret byte has to differ from the address byte for the config gate.
        int secret = vector.addressPrefix() == 128 ? 239 : 128;
        return ConfigurableNetworkParameters.from(
                CoinFixture.coin(ticker, ticker)
                        .prefixes(vector.addressPrefix(), vector.scriptPrefix(), secret)
                        .build());
    }

    private static DeterministicKey account(NetworkParameters params)
            throws UnreadableWalletException {
        // bitcoinj consults the thread's Context for wallet creation and
        // address encoding; the daemon propagates one per coin before it
        // builds a wallet, and this vector must run the same path.
        Context.propagate(new Context(params));
        DeterministicSeed seed = new DeterministicSeed(MNEMONIC, null, "", 0L);
        Wallet wallet = Wallet.fromSeed(params, seed, ScriptType.P2PKH);
        return wallet.getWatchingKey();
    }

    /** The wallet's receive (branch 0) or change (branch 1) address at {@code index}. */
    private static String address(NetworkParameters params, int branch, int index)
            throws UnreadableWalletException {
        DeterministicKey chain =
                HDKeyDerivation.deriveChildKey(account(params), new ChildNumber(branch));
        DeterministicKey child = HDKeyDerivation.deriveChildKey(chain, new ChildNumber(index));
        return Address.fromKey(params, child, ScriptType.P2PKH).toString();
    }

    @Test
    @DisplayName("Every coin derives the pinned receive and change addresses")
    void testDerivationMatchesThePinnedVector() throws UnreadableWalletException {
        List<String> tickers = VECTORS.keySet().stream().sorted().toList();
        for (String ticker : tickers) {
            Vector vector = VECTORS.get(ticker);
            NetworkParameters params = parameters(ticker, vector);
            assertEquals(vector.receive0(), address(params, 0, 0), ticker + " receive 0");
            assertEquals(vector.receive1(), address(params, 0, 1), ticker + " receive 1");
            assertEquals(vector.change0(), address(params, 1, 0), ticker + " change 0");
        }
    }

    @Test
    @DisplayName("The account key is one BIP32 xpub, the same for every coin")
    void testAccountKeyIsTheStandardBip32Xpub() throws UnreadableWalletException {
        for (Map.Entry<String, Vector> entry : VECTORS.entrySet()) {
            NetworkParameters params = parameters(entry.getKey(), entry.getValue());
            assertEquals(
                    XPUB, account(params).serializePubB58(params), entry.getKey() + " account key");
        }
    }

    @Test
    @DisplayName("The receive-0 script hash is the pinned Electrum script hash")
    void testScriptHashMatchesThePinnedVector() throws UnreadableWalletException {
        Vector vector = VECTORS.get("BLOCK");
        NetworkParameters params = parameters("BLOCK", vector);
        assertEquals(
                "f7b10586b0254195c2c4eac22bfa1690089d3f733303e5959328f6093ef03bce",
                ScriptHashes.scripthash(Address.fromString(params, vector.receive0())),
                "the receive-0 script hash matches the pinned Electrum vector");
    }
}
