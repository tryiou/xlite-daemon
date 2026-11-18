package io.xlite.daemon.app.net.xrouter;

import java.util.HashMap;
import java.util.Map;

public final class XRouterCommandUtils {
    private XRouterCommandUtils() {}

    private static final Map<String, Integer> COMMANDS = new HashMap<>();
    private static final Map<Integer, String> COMMAND_IDS = new HashMap<>();

    static {
        register("xrInvalid", 0);
        register("xrReply", 1);
        register("xrGetReply", 2);
        register("xrGetConfig", 3);
        register("xrConfigReply", 4);
        register("xrGetBlockCount", 20);
        register("xrGetBlockHash", 21);
        register("xrGetBlock", 22);
        register("xrGetTransaction", 23);
        register("xrSendTransaction", 24);
        register("xrGetRawMempool", 25);
        register("xrGetTxOut", 26);
        register("xrGetTxBloomFilter", 40);
        register("xrGenerateBloomFilter", 41);
        register("xrGetBlocks", 50);
        register("xrGetTransactions", 51);
        register("xrGetBlockAtTime", 52);
        register("xrDecodeRawTransaction", 53);
        register("xrGetBalance", 60);
        register("xrGetBalanceUpdate", 61);
        register("xrService", 1000);
    }

    private static void register(String command, int commandId) {
        COMMANDS.put(command, commandId);
        COMMAND_IDS.put(commandId, command);
    }

    public static int commandStringToInt(String command) {
        Integer commandId = COMMANDS.get(command);
        if (commandId == null) {
            throw new IllegalArgumentException("unknown XRouter command: " + command);
        }
        return commandId;
    }

    public static String commandIdToString(int commandId) {
        return COMMAND_IDS.getOrDefault(commandId, "xrInvalid");
    }
}
