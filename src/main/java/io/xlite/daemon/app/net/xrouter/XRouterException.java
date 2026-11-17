package io.xlite.daemon.app.net.xrouter;

/** An XRouter exchange that produced no usable reply. */
public final class XRouterException extends Exception {

    private static final long serialVersionUID = 1L;

    public XRouterException(String message) {
        super(message);
    }

    public XRouterException(String message, Throwable cause) {
        super(message, cause);
    }
}
