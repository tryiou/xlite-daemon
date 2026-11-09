package io.xlite.daemon.app.net.xcloud;

import com.google.gson.JsonObject;

/**
 * One wallet account: an HD xpub or a single address (imported key).
 *
 * <p>The index treats both as first-class accounts, so the wallet never falls back to an address
 * list for HD wallets or a special case for imported keys.
 */
public record Account(Type type, String value, Integer gap) {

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
        return new Account(Type.XPUB, value, null);
    }

    /**
     * An HD account with the derivation window the wallet needs.
     *
     * <p>The window is the number of unused addresses the index scans past the last used one. It
     * has to cover every address the wallet has issued, because an issued address can be paid at
     * any time and outside the window it is invisible.
     */
    public static Account xpub(String value, int gap) {
        if (gap < 1) {
            throw new IllegalArgumentException("gap must be positive");
        }
        return new Account(Type.XPUB, value, gap);
    }

    public static Account address(String value) {
        return new Account(Type.ADDRESS, value, null);
    }

    public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("type", type == Type.XPUB ? "xpub" : "address");
        json.addProperty("value", value);
        if (gap != null) {
            json.addProperty("gap", gap);
        }
        return json;
    }
}
