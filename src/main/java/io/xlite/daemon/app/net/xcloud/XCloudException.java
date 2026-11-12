package io.xlite.daemon.app.net.xcloud;

/** A failed xCloud call: transport failure, HTTP status or service error envelope. */
public final class XCloudException extends Exception {

    private static final long serialVersionUID = 1L;

    private final int code;
    private final int httpStatus;
    private final long retryAfterSeconds;

    public XCloudException(int code, int httpStatus, String message, Throwable cause) {
        this(code, httpStatus, message, cause, 0);
    }

    public XCloudException(
            int code, int httpStatus, String message, Throwable cause, long retryAfterSeconds) {
        super(message, cause);
        this.code = code;
        this.httpStatus = httpStatus;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public static XCloudException http(int status, String body) {
        return new XCloudException(0, status, "HTTP " + status + ": " + body, null);
    }

    /** An HTTP failure that carries the server's own {@code Retry-After}, when it sent one. */
    public static XCloudException http(int status, String body, long retryAfterSeconds) {
        return new XCloudException(
                0, status, "HTTP " + status + ": " + body, null, retryAfterSeconds);
    }

    public int code() {
        return code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    /** Seconds the server asked the caller to wait, or 0 when it did not say. */
    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    /** Whether the server refused the call for exceeding its rate limit. */
    public boolean isThrottled() {
        return httpStatus == 429;
    }
}
