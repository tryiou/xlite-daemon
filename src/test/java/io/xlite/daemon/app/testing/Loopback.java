package io.xlite.daemon.app.testing;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;

/**
 * The IPv4 loopback, named by address instead of by hostname.
 *
 * <p>The daemon's bind gate names {@code 127.0.0.1} and resolves it with {@link
 * InetAddress#getByName}, so a test listener must be on that same address. {@code
 * InetAddress.getLoopbackAddress()} is not equivalent: it follows {@code
 * java.net.preferIPv6Addresses} and can return {@code ::1}, which would leave the IPv4 port free
 * and turn a "the port is held" test into a false pass. {@code getByAddress} resolves nothing, so
 * the literal here and the literal the daemon resolves always agree.
 */
public final class Loopback {

    /** The address the daemon's configuration uses. */
    public static final String ADDRESS = "127.0.0.1";

    /** {@link #ADDRESS} as an address, with no name service involved. */
    public static final InetAddress V4 = v4();

    private Loopback() {}

    /** A socket address on {@link #ADDRESS}, for clients that dial a test listener. */
    public static InetSocketAddress socket(int port) {
        return new InetSocketAddress(V4, port);
    }

    private static InetAddress v4() {
        try {
            return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        } catch (UnknownHostException e) {
            // Unreachable: a four-byte literal is always a valid IPv4 address.
            throw new IllegalStateException("127.0.0.1 is not a valid IPv4 literal", e);
        }
    }
}
