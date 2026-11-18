package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.Map;

/** The JSON-RPC envelopes the adapter bridge carries, read the one way for both transports. */
final class AdapterEnvelope {

    private AdapterEnvelope() {}

    /** Whether the provider answered with its own failure rather than an index answer. */
    static boolean isProviderFailure(JsonElement response) {
        return response.isJsonObject()
                && response.getAsJsonObject().has("code")
                && !response.getAsJsonObject().get("code").isJsonNull();
    }

    /** The provider's failure message, from a response {@link #isProviderFailure} accepted. */
    static String providerFailureMessage(JsonElement response) {
        JsonElement error = response.getAsJsonObject().get("error");
        return error == null || error.isJsonNull() ? "provider unavailable" : errorMessage(error);
    }

    /** Turns the bridge's answer into one reply per request id it carries. */
    static Map<Long, ChainClient.Reply> repliesById(JsonElement response) {
        Map<Long, ChainClient.Reply> byId = new HashMap<>();
        if (response.isJsonArray()) {
            for (JsonElement element : response.getAsJsonArray()) {
                addReply(byId, element);
            }
        } else {
            addReply(byId, response);
        }
        return byId;
    }

    /** One JSON-RPC request object for {@code call}. */
    static JsonObject request(long id, ChainClient.Call call) {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", id);
        request.addProperty("method", call.method());
        request.add("params", call.params());
        return request;
    }

    /** The failure a provider's own error envelope describes. */
    static XCloudException envelopeFailure(JsonObject envelope, JsonElement error) {
        return new XCloudException(errorCode(envelope, error), 200, errorMessage(error), null);
    }

    /** The value of a reply that must be an object, or a failure naming the method. */
    static JsonObject objectOf(ChainClient.Reply reply, String method) throws XCloudException {
        if (!reply.ok()) {
            throw reply.error();
        }
        if (reply.value() == null || !reply.value().isJsonObject()) {
            throw new XCloudException(0, 0, method + " returned no object", null);
        }
        return reply.value().getAsJsonObject();
    }

    static Integer integerOrNull(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value == null || value.isJsonNull() ? null : value.getAsInt();
    }

    static int integerOrZero(JsonObject object, String name) {
        Integer value = integerOrNull(object, name);
        return value == null ? 0 : value;
    }

    static String stringOrEmpty(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static void addReply(Map<Long, ChainClient.Reply> byId, JsonElement element) {
        if (!element.isJsonObject()) {
            return;
        }
        JsonObject object = element.getAsJsonObject();
        JsonElement id = object.get("id");
        if (id == null || id.isJsonNull() || !id.isJsonPrimitive()) {
            return;
        }
        JsonElement error = object.get("error");
        if (error != null && !error.isJsonNull()) {
            byId.put(
                    id.getAsLong(),
                    ChainClient.Reply.failure(errorCode(object, error), errorMessage(error)));
            return;
        }
        byId.put(id.getAsLong(), ChainClient.Reply.answer(object.get("result")));
    }

    private static int errorCode(JsonObject envelope, JsonElement error) {
        JsonElement code = envelope.get("code");
        if (code == null && error.isJsonObject()) {
            code = error.getAsJsonObject().get("code");
        }
        return code != null && code.isJsonPrimitive() ? code.getAsInt() : 0;
    }

    private static String errorMessage(JsonElement error) {
        if (error.isJsonPrimitive()) {
            return error.getAsString();
        }
        if (error.isJsonObject() && error.getAsJsonObject().has("message")) {
            return error.getAsJsonObject().get("message").getAsString();
        }
        return error.toString();
    }
}
