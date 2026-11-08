package io.xlite.daemon.app.net.electrumx;

/** Secret-free view of one provider, served by the master RPC. */
public record ProviderState(
        String pubkeyHex,
        String host,
        int port,
        String status,
        boolean primary,
        boolean connected,
        String genesis,
        String detail) {}
