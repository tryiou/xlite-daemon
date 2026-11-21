package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class ScriptHashesTest {

    private static final String P2PKH_SCRIPT = "76a914111111111111111111111111111111111111111188ac";
    private static final String P2SH_SCRIPT = "a914222222222222222222222222222222222222222287";

    @Test
    void scripthashIsSha256Reversed() {
        assertEquals(
                "0e86768a14a61e71306f240f5b8bb92ced2f1abfb246b82d9356549834c2f6e2",
                ScriptHashes.scripthash(org.bitcoinj.core.Utils.HEX.decode(P2PKH_SCRIPT)),
                "a p2pkh script hashes to its reversed digest");
        assertEquals(
                "fb368a7c183bb0ee53e1a4a4b23a21097ec912175d2c75ae626b08a29259abfa",
                ScriptHashes.scripthash(org.bitcoinj.core.Utils.HEX.decode(P2SH_SCRIPT)),
                "and a p2sh script to its own");
    }

    @Test
    void hashXIsTheFirstElevenBytesInForwardOrder() {
        assertEquals(
                "e2f6c234985456932db846",
                ScriptHashes.hashXFromScriptHex(P2PKH_SCRIPT),
                "hashX is the first eleven bytes in forward order");
        assertNull(ScriptHashes.hashXFromScriptHex("not-hex"), "a non-hex script has no hashX");
        assertNull(ScriptHashes.hashXFromScriptHex(""), "and neither does an empty one");
    }
}
