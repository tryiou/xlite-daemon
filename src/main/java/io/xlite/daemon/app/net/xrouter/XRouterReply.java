package io.xlite.daemon.app.net.xrouter;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

/**
 * The reply payload of one XRouter command, decoded from the string the service node sent.
 *
 * <p>The node unwraps the coin daemon's JSON-RPC envelope before it replies, so the payload is the
 * bare result as text: a number for a block count, a hash, or JSON for a block or a transaction. A
 * failure is an object carrying {@code error} and {@code code}. A payload that is not JSON at all
 * is a plain string.
 */
public final class XRouterReply {

    private final String raw;
    private final JsonElement parsed;

    private XRouterReply(String raw, JsonElement parsed) {
        this.raw = raw;
        this.parsed = parsed;
    }

    /** Parses a reply payload; a payload that is not JSON is kept as a plain string. */
    public static XRouterReply of(String payload) {
        if (payload == null || payload.isEmpty()) {
            return new XRouterReply(payload, null);
        }
        try {
            return new XRouterReply(payload, JsonParser.parseString(payload));
        } catch (JsonSyntaxException e) {
            return new XRouterReply(payload, null);
        }
    }

    /** Whether the payload is the node's own failure envelope. */
    public boolean isError() {
        return parsed != null
                && parsed.isJsonObject()
                && parsed.getAsJsonObject().has("error")
                && !parsed.getAsJsonObject().get("error").isJsonNull();
    }

    /** The error message of a failure envelope, or the raw payload when it carries none. */
    public String errorMessage() {
        if (!isError()) {
            return raw;
        }
        JsonObject envelope = parsed.getAsJsonObject();
        JsonElement error = envelope.get("error");
        return error.isJsonPrimitive() ? error.getAsString() : error.toString();
    }

    /** The node's error code, or 0 when the payload is not a failure envelope. */
    public int errorCode() {
        if (!isError()) {
            return 0;
        }
        JsonElement code = parsed.getAsJsonObject().get("code");
        return code != null && code.isJsonPrimitive() ? code.getAsInt() : 0;
    }

    /**
     * The reply as a block count.
     *
     * @throws XRouterException when the payload is a failure or is not a number
     */
    public int asInt() throws XRouterException {
        throwIfError();
        if (parsed == null || !parsed.isJsonPrimitive()) {
            throw new XRouterException("expected a number, got: " + raw);
        }
        try {
            return parsed.getAsInt();
        } catch (NumberFormatException e) {
            throw new XRouterException("expected a number, got: " + raw, e);
        }
    }

    /**
     * The reply as a string: a JSON string is unwrapped, anything else is the raw payload.
     *
     * <p>A bare value is returned verbatim, never re-rendered through JSON. A block hash that
     * happens to be all digits would otherwise be parsed as a number and lose precision.
     *
     * @throws XRouterException when the payload is a failure
     */
    public String asString() throws XRouterException {
        throwIfError();
        if (parsed != null && parsed.isJsonPrimitive() && parsed.getAsJsonPrimitive().isString()) {
            return parsed.getAsString();
        }
        return raw;
    }

    /**
     * The reply as a JSON value, for a block, a transaction or a service response.
     *
     * @throws XRouterException when the payload is a failure or is not JSON
     */
    public JsonElement asJson() throws XRouterException {
        throwIfError();
        if (parsed == null) {
            throw new XRouterException("expected JSON, got: " + raw);
        }
        return parsed;
    }

    /** The raw payload, exactly as the node sent it. */
    public String raw() {
        return raw;
    }

    private void throwIfError() throws XRouterException {
        if (isError()) {
            throw new XRouterException(errorCode() + ": " + errorMessage());
        }
    }
}
