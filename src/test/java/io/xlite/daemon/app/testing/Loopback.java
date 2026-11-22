package io.xlite.daemon.app.testing;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;

/**
 * The IPv4 loopback the daemon binds, by literal rather than by hostname.
 *
 * <p>{@code getLoopbackAddress()} can return {@code ::1}, leaving the IPv4 port free, so a test
 * holding a port would pass while holding nothing.
 */
public final class Loopback {

    public static final InetAddress V4 = v4();

    /** The same address as text, for the APIs that take a bind address instead of an address. */
    public static final String HOST_V4 = V4.getHostAddress();

    private Loopback() {}

    public static InetSocketAddress socket(int port) {
        return new InetSocketAddress(V4, port);
    }

    private static InetAddress v4() {
        try {
            return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        } catch (UnknownHostException e) {
            throw new IllegalStateException("127.0.0.1 is not a valid IPv4 literal", e);
        }
    }
}
