package io.xlite.daemon.app.net.xcloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.xlite.daemon.app.util.history.Transaction;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

class HistoryMaterialiserTest {

    private static final String WALLET = "Bs8CAHhLFpStESjXqnRF4cTPKbD1ehGu2Y";
    private static final byte[] WALLET_SCRIPT = script("11");
    private static final String WALLET_HASH_X = ScriptHashes.hashX(WALLET_SCRIPT);
    private static final Map<String, JsonObject> PARENTS = new HashMap<>();

    private final Map<String, JsonObject> transactions = new HashMap<>();

    @BeforeEach
    void clearParents() {
        PARENTS.clear();
    }

    private HistoryMaterialiser materialiser() {
        return new HistoryMaterialiser(null, transactions::get);
    }

    private List<Transaction> rows(String historyTxid, int height) {
        return materialiser().rows(WALLET, WALLET_HASH_X, List.of(new TxRef(historyTxid, height)));
    }

    @Test
    void receiveIsPositiveAndFeeFree() {
        transactions.put("p1", tx("p1", List.of(), List.of(output(500.0, 0, script("21"), "F"))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(output(500.0, 0, WALLET_SCRIPT, WALLET))));

        List<Transaction> rows = rows("t1", 1);

        assertEquals(1, rows.size(), "one output was received");
        assertEquals("receive", rows.get(0).getCategory(), "category");
        assertEquals(WALLET, rows.get(0).getAddress(), "the wallet's own address");
        assertEquals(500.0, rows.get(0).getValue(), "the full output, positive");
        assertEquals(0.0, rows.get(0).getFee(), "a receive pays no fee");
        assertEquals(1, rows.get(0).getBlockheight(), "the height the history reported");
        assertEquals(1000, rows.get(0).getTime(), "the block time");
    }

    @Test
    void sendWithChangeReportsOneNegativeRowAndTheFee() {
        byte[] external = script("31");
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(
                                output(10.0, 0, external, "X"),
                                output(900.0, 1, WALLET_SCRIPT, WALLET))));

        List<Transaction> rows = rows("t1", 1);

        assertEquals(1, rows.size(), rows.toString());
        assertEquals("send", rows.get(0).getCategory(), "a send, not a receive");
        assertEquals("X", rows.get(0).getAddress(), "the foreign address it paid");
        assertEquals(-10.0, rows.get(0).getValue(), "the foreign output, negative");
        assertEquals(-90.0, rows.get(0).getFee(), 1e-10, "the change is not the fee");
    }

    @Test
    void foreignSendConsumesTheWholeInput() {
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "t1",
                tx("t1", List.of(input("p1", 0)), List.of(output(10.0, 0, script("41"), "X"))));

        List<Transaction> rows = rows("t1", 1);

        assertEquals(1, rows.size(), "one foreign output, one row");
        assertEquals(-10.0, rows.get(0).getValue(), "the foreign output, negative");
        assertEquals(-990.0, rows.get(0).getFee(), 1e-10, "everything else the input carried");
    }

    @Test
    void twoForeignOutputsAreTwoSendsAndTheFeeGoesToTheLargest() {
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(
                                output(400.0, 0, script("51"), "B"),
                                output(500.0, 1, WALLET_SCRIPT, WALLET),
                                output(90.0, 2, script("61"), "X"))));

        List<Transaction> rows = rows("t1", 1);

        assertEquals(2, rows.size(), rows.toString());
        Transaction toB = find(rows, "B");
        Transaction toX = find(rows, "X");
        assertEquals(-400.0, toB.getValue(), "the larger foreign output");
        assertEquals(-10.0, toB.getFee(), 1e-10, "the fee lands on the larger row");
        assertEquals(-90.0, toX.getValue(), "the smaller foreign output");
        assertEquals(0.0, toX.getFee(), "and carries no fee of its own");
    }

    @Test
    void duplicateHistoryEntriesProduceOneRow() {
        transactions.put("p1", tx("p1", List.of(), List.of(output(100.0, 0, script("71"), "F"))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(output(100.0, 0, WALLET_SCRIPT, WALLET))));

        List<Transaction> rows =
                materialiser()
                        .rows(
                                WALLET,
                                WALLET_HASH_X,
                                List.of(new TxRef("t1", 1), new TxRef("t1", 1)));

        assertEquals(1, rows.size(), "the duplicate entry was merged");
    }

    @Test
    void aMalformedTransactionIsSkippedAndEarlierRowsKept() {
        transactions.put("p1", tx("p1", List.of(), List.of(output(100.0, 0, script("81"), "F"))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(output(100.0, 0, WALLET_SCRIPT, WALLET))));
        JsonObject bad =
                tx("bad", List.of(input("p1", 99)), List.of(output(1.0, 0, WALLET_SCRIPT, WALLET)));
        bad.getAsJsonArray("vout").get(0).getAsJsonObject().remove("n");
        transactions.put("bad", bad);

        List<Transaction> rows =
                materialiser()
                        .rows(
                                WALLET,
                                WALLET_HASH_X,
                                List.of(new TxRef("t1", 1), new TxRef("bad", 2)));

        assertEquals(1, rows.size(), "the readable transaction still produced its row");
        assertEquals("t1", rows.get(0).getTxid(), "and it is the readable one");
    }

    @Test
    void mempoolRowHasZeroHeightAndAUsableTime() {
        JsonObject pending = tx("m1", List.of(), List.of(output(2.0, 0, WALLET_SCRIPT, WALLET)));
        pending.addProperty("time", 1_700_000_000);
        pending.remove("blockhash");
        pending.remove("blocktime");
        pending.remove("confirmations");
        transactions.put("m1", pending);

        List<Transaction> rows = rows("m1", 0);

        assertEquals(1, rows.size(), "a mempool transaction is still a row");
        assertEquals(0, rows.get(0).getBlockheight(), "it has no height yet");
        assertEquals(0, rows.get(0).getConfirmations(), "and no confirmations");
        assertEquals(1_700_000_000, rows.get(0).getTime(), "the node's own time is used");
        assertNull(rows.get(0).getBlockhash(), "and it names no block");
    }

    /**
     * A wallet that only moves its own coins still moved them, and paid a miner fee doing it.
     *
     * <p>No value left the wallet, so the row reports zero; the fee is the whole story, and without
     * the row the transaction is absent from a history whose other rows then cannot account for the
     * coins it consumed.
     */
    @Test
    void aPureSelfTransferIsOneZeroValuedSendCarryingTheFee() {
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(output(999.5, 0, WALLET_SCRIPT, WALLET))));

        List<Transaction> rows = rows("t1", 1);

        assertEquals(1, rows.size(), rows.toString());
        assertEquals("send", rows.get(0).getCategory(), "a spend, not a receive");
        assertEquals(WALLET, rows.get(0).getAddress(), "the wallet's own address");
        assertEquals(0.0, rows.get(0).getValue(), "no value left the wallet");
        assertEquals(-0.5, rows.get(0).getFee(), "the fee is the whole story");
        assertEquals(0, rows.get(0).getVout(), "the output it names");
    }

    /** The row names the largest own output, so a reader can follow it on chain. */
    @Test
    void aSelfTransferNamesTheLargestOwnOutput() {
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(
                                output(100.0, 0, WALLET_SCRIPT, WALLET),
                                output(899.0, 1, WALLET_SCRIPT, WALLET))));

        List<Transaction> rows = rows("t1", 1);

        assertEquals(1, rows.size(), rows.toString());
        assertEquals(1, rows.get(0).getVout(), "the 899.0 output, not the 100.0 one");
        assertEquals(-1.0, rows.get(0).getFee(), "1000.0 in, 999.0 out");
    }

    /** One transaction, one row: a wallet spending from several addresses reports it once. */
    @Test
    void aSelfTransferFromTwoWalletAddressesIsStillOneRow() {
        byte[] otherScript = script("91");
        String otherHashX = ScriptHashes.hashX(otherScript);
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(600.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "p2", tx("p2", List.of(), List.of(output(400.0, 0, otherScript, "OTHER"))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0), input("p2", 0)),
                        List.of(output(999.0, 0, WALLET_SCRIPT, WALLET))));

        Set<String> wallet = Set.of(WALLET_HASH_X, otherHashX);
        List<Transaction> first =
                materialiser().rows(WALLET, WALLET_HASH_X, wallet, List.of(new TxRef("t1", 1)));
        List<Transaction> second =
                materialiser().rows("OTHER", otherHashX, wallet, List.of(new TxRef("t1", 1)));

        // Exactly one of the two passes owns the row, so the merged snapshot holds one.
        assertEquals(1, first.size() + second.size(), first + " / " + second);
        List<Transaction> owning = first.isEmpty() ? second : first;
        assertEquals(0.0, owning.get(0).getValue(), "no value left the wallet");
        assertEquals(-1.0, owning.get(0).getFee(), "the fee the two inputs paid");
    }

    /** A transaction that pays someone else is not a self-transfer and gets no zero row. */
    @Test
    void aSendToAForeignOutputGetsNoSelfTransferRow() {
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(
                                output(10.0, 0, script("A1"), "X"),
                                output(989.0, 1, WALLET_SCRIPT, WALLET))));

        List<Transaction> rows = rows("t1", 1);

        assertEquals(1, rows.size(), rows.toString());
        assertEquals(-10.0, rows.get(0).getValue(), "the foreign output, negative");
        assertEquals(-1.0, rows.get(0).getFee(), "no zero row was added");
    }

    @Test
    void ownershipUsesTheScriptNotTheReportedAddressSpelling() {
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(),
                        List.of(output(1.5, 0, WALLET_SCRIPT, "bitcoincash:qpwrongspelling"))));

        List<Transaction> rows = rows("t1", 1);

        assertEquals(1, rows.size(), "the output was matched to the wallet");
        assertEquals("receive", rows.get(0).getCategory(), "category");
        assertEquals(WALLET, rows.get(0).getAddress(), "the wallet's own spelling, not the peer's");
    }

    @Test
    void changeToAnotherWalletAddressIsNotASend() {
        byte[] otherWalletScript = script("91");
        String otherHashX = ScriptHashes.hashX(otherWalletScript);
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(
                                output(10.0, 0, script("A1"), "X"),
                                output(900.0, 1, otherWalletScript, "OTHER"))));

        List<Transaction> rows =
                materialiser()
                        .rows(
                                WALLET,
                                WALLET_HASH_X,
                                Set.of(WALLET_HASH_X, otherHashX),
                                List.of(new TxRef("t1", 1)));

        assertEquals(1, rows.size(), rows.toString());
        assertEquals("send", rows.get(0).getCategory(), "a spend to a foreign address");
        assertEquals("X", rows.get(0).getAddress(), "the foreign address it paid");
        assertEquals(-10.0, rows.get(0).getValue(), "the foreign output, negative");
    }

    @Test
    void changeToAnotherWalletAddressIsNotAReceiveEither() {
        byte[] otherWalletScript = script("92");
        String otherWallet = "OTHER";
        String otherHashX = ScriptHashes.hashX(otherWalletScript);
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(
                                output(10.0, 0, script("A2"), "X"),
                                output(900.0, 1, otherWalletScript, otherWallet))));

        List<Transaction> rows =
                materialiser()
                        .rows(
                                otherWallet,
                                otherHashX,
                                Set.of(WALLET_HASH_X, otherHashX),
                                List.of(new TxRef("t1", 1)));

        assertEquals(List.of(), rows, "change is not income");
    }

    @Test
    void aSpendFromTwoWalletAddressesReportsTheWholeForeignOutput() {
        byte[] otherWalletScript = script("93");
        String otherWallet = "OTHER2";
        String otherHashX = ScriptHashes.hashX(otherWalletScript);
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "p2",
                tx("p2", List.of(), List.of(output(500.0, 0, otherWalletScript, otherWallet))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0), input("p2", 0)),
                        List.of(
                                output(10.0, 0, script("A4"), "X"),
                                output(1485.0, 1, WALLET_SCRIPT, WALLET))));

        Set<String> wallet = Set.of(WALLET_HASH_X, otherHashX);
        List<Transaction> first =
                materialiser().rows(WALLET, WALLET_HASH_X, wallet, List.of(new TxRef("t1", 1)));
        List<Transaction> second =
                materialiser().rows(otherWallet, otherHashX, wallet, List.of(new TxRef("t1", 1)));

        Map<String, Transaction> merged = new HashMap<>();
        first.forEach(row -> merged.put(row.uid(), row));
        second.forEach(row -> merged.put(row.uid(), row));

        assertEquals(1, merged.size(), merged.toString());
        Transaction send = merged.values().iterator().next();
        assertEquals("send", send.getCategory(), "one send row");
        assertEquals(-10.0, send.getValue(), "the whole foreign output");
        assertEquals(-5.0, send.getFee(), 1e-10, "the fee of both inputs");
    }

    @Test
    void foreignOutputIsShownInTheWalletSpelling() {
        transactions.put(
                "p1", tx("p1", List.of(), List.of(output(1000.0, 0, WALLET_SCRIPT, WALLET))));
        transactions.put(
                "t1",
                tx(
                        "t1",
                        List.of(input("p1", 0)),
                        List.of(output(10.0, 0, script("A3"), "bitcoincash:qpforeign"))));

        HistoryMaterialiser materialiser =
                new HistoryMaterialiser(
                        null,
                        transactions::get,
                        address ->
                                address.startsWith("bitcoincash:") ? "1LegacySpelling" : address);
        List<Transaction> rows =
                materialiser.rows(WALLET, WALLET_HASH_X, List.of(new TxRef("t1", 1)));

        assertEquals(1, rows.size(), rows.toString());
        assertEquals("1LegacySpelling", rows.get(0).getAddress(), "the wallet's spelling");
    }

    private Transaction find(List<Transaction> rows, String address) {
        assertTrue(
                rows.stream().anyMatch(row -> address.equals(row.getAddress())),
                "no row for " + address + " in " + rows);
        return rows.stream()
                .filter(row -> address.equals(row.getAddress()))
                .findFirst()
                .orElseThrow();
    }

    private static byte[] script(String tag) {
        byte[] raw = new byte[25];
        raw[0] = 0x76;
        raw[1] = (byte) 0xA9;
        raw[2] = 0x14;
        for (int index = 0; index < 20; index++) {
            raw[3 + index] = (byte) (tag.charAt(0) + index);
        }
        raw[23] = (byte) 0x88;
        raw[24] = (byte) 0xAC;
        return raw;
    }

    private static JsonObject output(double value, int n, byte[] script, String address) {
        JsonObject scriptPubKey = new JsonObject();
        scriptPubKey.addProperty("type", "pubkeyhash");
        scriptPubKey.addProperty("hex", org.bitcoinj.core.Utils.HEX.encode(script));
        scriptPubKey.addProperty("address", address);
        JsonObject output = new JsonObject();
        output.addProperty("value", value);
        output.addProperty("n", n);
        output.add("scriptPubKey", scriptPubKey);
        return output;
    }

    private static JsonObject input(String txid, int vout) {
        JsonObject input = new JsonObject();
        input.addProperty("txid", txid);
        input.addProperty("vout", vout);
        JsonObject parent = PARENTS.get(txid + ":" + vout);
        if (parent != null) {
            input.addProperty("value", parent.get("value").getAsLong());
            JsonObject parentScript = parent.getAsJsonObject("scriptPubKey");
            JsonArray addresses = new JsonArray();
            if (parentScript.has("address")) {
                addresses.add(parentScript.get("address").getAsString());
            }
            input.add("addresses", addresses);
            JsonObject script = new JsonObject();
            script.add("addresses", addresses);
            script.addProperty("hex", parentScript.get("hex").getAsString());
            input.add("scriptPubKey", script);
        }
        return input;
    }

    private static JsonObject tx(String txid, List<JsonObject> inputs, List<JsonObject> outputs) {
        JsonObject tx = new JsonObject();
        tx.addProperty("txid", txid);
        JsonArray vin = new JsonArray();
        inputs.forEach(vin::add);
        tx.add("vin", vin);
        JsonArray vout = new JsonArray();
        outputs.forEach(vout::add);
        tx.add("vout", vout);
        for (JsonObject output : outputs) {
            PARENTS.put(txid + ":" + output.get("n").getAsInt(), output);
        }
        tx.addProperty("blockhash", "b".repeat(64));
        tx.addProperty("blocktime", 1000);
        tx.addProperty("confirmations", 10);
        return tx;
    }
}
