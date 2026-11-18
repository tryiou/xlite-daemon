package io.xlite.daemon.app.net.xcloud;

/**
 * Reads a coin's data from whichever provider is free to serve it.
 *
 * <p>The pool owns the choice: a reader names the work, never the endpoint. That is what lets a
 * failed read move to the next provider, and what keeps the set of providers a single decision made
 * from what the probes reported.
 */
public interface ChainReader {

    /** One read against a provider, retried by the reader on another one when it fails. */
    @FunctionalInterface
    interface Operation<T> {
        T run(ChainClient client) throws XCloudException;
    }

    /**
     * Runs {@code operation} against a serving provider.
     *
     * @throws XCloudException when every provider that could serve refused or could not be reached
     */
    <T> T read(Operation<T> operation) throws XCloudException;

    /** Whether any provider may serve a read right now. */
    boolean hasServing();
}
