package io.xlite.daemon.app.net.xcloud;

/** A failed xCloud call: transport failure, HTTP status or service error envelope. */
public final class XCloudException extends Exception {

    private static final long serialVersionUID = 1L;

    private final int code;
    private final int httpStatus;

    public XCloudException(int code, int httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.httpStatus = httpStatus;
    }

    public static XCloudException http(int status, String body) {
        return new XCloudException(0, status, "HTTP " + status + ": " + body, null);
    }

    public int code() {
        return code;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
