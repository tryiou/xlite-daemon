package io.xlite.daemon.app.net.xrouter;

/**
 * A discovered node speaks an XRouter protocol version this wallet does not.
 *
 * <p>It is not a failure to retry: a node answers a packet stamped with anything but its own
 * version with {@code BAD_VERSION}, so only an upgrade on that node can make it eligible.
 */
public class UnsupportedVersionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public UnsupportedVersionException(String message) {
        super(message);
    }
}
