package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonObject;

/**
 * One wallet account: an HD xpub or a single address (imported key).
 *
 * <p>The index treats both as first-class accounts, so the wallet never falls back to an address
 * list for HD wallets or a special case for imported keys.
 */
public record Account(Type type, String value) {

    public enum Type {
        XPUB,
        ADDRESS
    }

    public Account {
        if (type == null) {
            throw new IllegalArgumentException("account type is required");
        }
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("account value is required");
        }
    }

    public static Account xpub(String value) {
        return new Account(Type.XPUB, value);
    }

    public static Account address(String value) {
        return new Account(Type.ADDRESS, value);
    }

    public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("type", type == Type.XPUB ? "xpub" : "address");
        json.addProperty("value", value);
        return json;
    }
}
