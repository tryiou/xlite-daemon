package io.xlite.daemon.app.net.discovery;

import java.util.List;

/**
 * One verified service-node ping, reduced to the fields discovery needs.
 *
 * <p>The signature proves which node emitted the ping; the {@code wallets} list is only that node's
 * advertisement. A coin is known to be served only after the {@code /xrs/adapter} probe succeeds,
 * which is the provider pool's job.
 *
 * <p>{@code xrouterVersion} is the node's own XRouter protocol version, taken from the ping because
 * the node refuses a packet stamped with anything else.
 */
public record ServiceNodePing(
        String pubkeyHex,
        int tier,
        long pingTime,
        String host,
        int port,
        boolean tls,
        List<String> wallets,
        int pluginCount,
        int xrouterVersion) {

    public ServiceNodePing {
        wallets = List.copyOf(wallets);
    }

    public boolean hasXRouterEndpoint() {
        return host != null && !host.isBlank() && port > 0;
    }

    /** Whether this node speaks an XRouter version at all. */
    public boolean speaksXRouter() {
        return xrouterVersion > 0;
    }

    /** Whether the node advertises {@code ticker}; this is a candidate hint, not proof. */
    public boolean advertises(String ticker) {
        for (String wallet : wallets) {
            if (wallet.equalsIgnoreCase(ticker)) {
                return true;
            }
        }
        return false;
    }

    /** Seconds since the ping was emitted; a future timestamp counts as just emitted. */
    public long ageSeconds(long nowSeconds) {
        return Math.max(0, nowSeconds - pingTime);
    }
}
