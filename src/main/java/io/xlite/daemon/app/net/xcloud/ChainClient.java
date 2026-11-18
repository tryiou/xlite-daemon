package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * What the wallet needs from a provider, independent of how it is reached.
 *
 * <p>One implementation answers over the service node's HTTP surface, another over the node's own
 * XRouter connection. The pool, the probe, the history engine and the RPC facade take this type, so
 * the transport is chosen once, when the session starts, and nowhere else.
 */
public interface ChainClient {

    /** How far the index may trail the chain and still be served. */
    int SYNC_LAG_BLOCKS = 6;

    /** One ElectrumX request as it crosses the bridge; the parameter list is copied in and out. */
    record Call(String method, JsonArray params) {
        public Call {
            params = params == null ? new JsonArray() : params.deepCopy();
        }

        @Override
        public JsonArray params() {
            return params.deepCopy();
        }
    }

    /**
     * One item's outcome from a batch: the answer it carries, or the failure that stood in for it.
     */
    record Reply(JsonElement value, int errorCode, String errorMessage) {
        public Reply {
            value = value == null ? null : value.deepCopy();
        }

        public Reply(JsonElement value, XCloudException error) {
            this(
                    value,
                    error == null ? 0 : error.code(),
                    error == null ? null : error.getMessage());
        }

        public static Reply answer(JsonElement value) {
            return new Reply(value, 0, null);
        }

        public static Reply failure(int code, String message) {
            return new Reply(null, code, message);
        }

        @Override
        public JsonElement value() {
            return value == null ? null : value.deepCopy();
        }

        public boolean ok() {
            return errorMessage == null;
        }

        /** The failure this reply stands for, or null when it carries an answer. */
        public XCloudException error() {
            return ok() ? null : new XCloudException(errorCode, 200, errorMessage, null);
        }
    }

    /** A provider's identity and how far its index has come. */
    record Ping(String ticker, String genesis, int height, int indexHeight, boolean inSync) {}

    /** What a restore scan found: the highest used receive index and the window it derived. */
    record Used(Integer highestUsedIndex, int derivedCount) {}

    Ping ping() throws XCloudException;

    JsonElement electrum(String method, JsonArray params) throws XCloudException;

    List<Reply> electrumBatch(List<Call> calls) throws XCloudException;

    Used xpubUsed(String xpub, int gap) throws XCloudException;

    int blockCount() throws XCloudException;

    String blockHash(int height) throws XCloudException;

    JsonElement block(String hash, int verbosity) throws XCloudException;

    JsonElement rawMempool(boolean verbose) throws XCloudException;

    /** Decoded transaction bodies, in the order they were asked for. */
    List<JsonObject> transactions(List<String> txids) throws XCloudException;

    String sendTransaction(String hex) throws XCloudException;

    /** The endpoint this client speaks to, for a log line or a refusal message. */
    String describe();
}
