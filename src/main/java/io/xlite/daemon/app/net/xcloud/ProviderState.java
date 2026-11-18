package io.xlite.daemon.app.net.xcloud;

/** Secret-free view of one provider, served by the master RPC. */
public record ProviderState(
        String pubkeyHex,
        String host,
        int port,
        String status,
        boolean ready,
        String genesis,
        int indexHeight,
        boolean serving,
        String detail) {}
