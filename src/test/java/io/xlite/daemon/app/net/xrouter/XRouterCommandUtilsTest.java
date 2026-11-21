package io.xlite.daemon.app.net.xrouter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * The command ids the wallet writes into a packet must be the ones the node dispatches on.
 *
 * <p>A command the table does not know used to be sent as {@code xrInvalid}, which the node answers
 * with nothing at all: the caller then waits for a reply that never comes. Every command the wallet
 * can issue is therefore pinned to the node's own enum value here.
 */
class XRouterCommandUtilsTest {

    @Test
    void everySingleObjectReadCarriesTheNodesOwnId() {
        assertEquals(3, XRouterCommandUtils.commandStringToInt("xrGetConfig"), "xrGetConfig");
        assertEquals(
                20, XRouterCommandUtils.commandStringToInt("xrGetBlockCount"), "xrGetBlockCount");
        assertEquals(
                21, XRouterCommandUtils.commandStringToInt("xrGetBlockHash"), "xrGetBlockHash");
        assertEquals(22, XRouterCommandUtils.commandStringToInt("xrGetBlock"), "xrGetBlock");
        assertEquals(
                23, XRouterCommandUtils.commandStringToInt("xrGetTransaction"), "xrGetTransaction");
        assertEquals(26, XRouterCommandUtils.commandStringToInt("xrGetTxOut"), "xrGetTxOut");
    }

    @Test
    void everyWriteAndBatchCommandCarriesTheNodesOwnId() {
        assertEquals(
                24,
                XRouterCommandUtils.commandStringToInt("xrSendTransaction"),
                "xrSendTransaction");
        assertEquals(
                25, XRouterCommandUtils.commandStringToInt("xrGetRawMempool"), "xrGetRawMempool");
        assertEquals(50, XRouterCommandUtils.commandStringToInt("xrGetBlocks"), "xrGetBlocks");
        assertEquals(
                51,
                XRouterCommandUtils.commandStringToInt("xrGetTransactions"),
                "xrGetTransactions");
        assertEquals(1000, XRouterCommandUtils.commandStringToInt("xrService"), "xrService");
    }

    @Test
    void aCommandTheNodeDoesNotKnowIsRefusedRatherThanSentAsInvalid() {
        assertThrows(
                IllegalArgumentException.class,
                () -> XRouterCommandUtils.commandStringToInt("xrNotACommand"));
    }

    @Test
    void anIdTheNodeDoesNotKnowDecodesToInvalid() {
        assertEquals(
                "xrInvalid",
                XRouterCommandUtils.commandIdToString(9999),
                "an unknown id decodes to the invalid command");
    }
}
