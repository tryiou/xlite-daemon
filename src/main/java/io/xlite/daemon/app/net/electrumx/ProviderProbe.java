package io.xlite.daemon.app.net.electrumx;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;

import io.xlite.daemon.app.net.discovery.ProviderEndpoint;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * One provider endpoint, probed and then kept as a session.
 *
 * <p>The probe reads {@code server.features} so the pool can compare genesis hashes. The client
 * keeps reconnecting on its own; the probe only reports what the state means.
 */
final class ProviderProbe implements ElectrumClient.Listener {

    interface Listener {
        void onProbeChanged(ProviderProbe probe);

        void onNotification(ProviderProbe probe, String method, JsonArray params);
    }

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    private final ProviderEndpoint endpoint;
    private final ElectrumClient client;
    private final Listener listener;

    private volatile ProviderStatus status = ProviderStatus.PROBING;
    private volatile String detail;

    ProviderProbe(ProviderEndpoint endpoint, String ticker, Listener listener) {
        this.endpoint = endpoint;
        this.listener = listener;
        URI uri = ElectrumEndpoints.websocket(endpoint.baseUrl(), ticker);
        this.client = new ElectrumClient(uri);
        this.client.setListener(this);
    }

    void start() {
        client.start();
    }

    ProviderEndpoint endpoint() {
        return endpoint;
    }

    ProviderStatus status() {
        return status;
    }

    String detail() {
        return detail;
    }

    String genesis() {
        return client.getGenesisHash();
    }

    boolean isConnected() {
        return status == ProviderStatus.WS_OK && client.isConnected();
    }

    CompletableFuture<JsonElement> request(String method, JsonArray params) {
        return client.request(method, params);
    }

    List<CompletableFuture<JsonElement>> batch(List<ElectrumApi.Call> calls) {
        return client.batch(calls);
    }

    void close() {
        status = ProviderStatus.CLOSED;
        client.close();
    }

    @Override
    public void onConnected() {
        String genesis = client.getGenesisHash();
        if (genesis == null || genesis.isBlank()) {
            status = ProviderStatus.WRONG_CHAIN;
            detail = "server.features has no genesis_hash";
        } else {
            status = ProviderStatus.WS_OK;
            detail = null;
        }
        LOGGER.info(
                "[provider] "
                        + endpoint.pubkeyHex().substring(0, 8)
                        + "… "
                        + endpoint.baseUrl()
                        + " -> "
                        + status);
        listener.onProbeChanged(this);
    }

    @Override
    public void onConnectFailed(String failure) {
        detail = failure;
        status = classify(failure);
        LOGGER.fine(
                "[provider] "
                        + endpoint.pubkeyHex().substring(0, 8)
                        + "… "
                        + endpoint.baseUrl()
                        + " -> "
                        + status
                        + " ("
                        + failure
                        + ")");
        listener.onProbeChanged(this);
    }

    @Override
    public void onDisconnected() {
        if (status == ProviderStatus.WS_OK) {
            status = ProviderStatus.UNREACHABLE;
            detail = "connection lost";
        }
        listener.onProbeChanged(this);
    }

    @Override
    public void onNotification(String method, JsonArray params) {
        listener.onNotification(this, method, params);
    }

    /** Maps the transport's failure text to the reason the endpoint is unusable. */
    static ProviderStatus classify(String failure) {
        if (failure == null) {
            return ProviderStatus.UNREACHABLE;
        }
        String lower = failure.toLowerCase(Locale.ROOT);
        if (lower.contains("http 404")) {
            return ProviderStatus.WS_ABSENT;
        }
        if (lower.contains("http 502")
                || lower.contains("http 503")
                || lower.contains("http 504")) {
            return ProviderStatus.UPSTREAM_DOWN;
        }
        if (lower.contains("cannot reach ")) {
            return ProviderStatus.COIN_DOWN;
        }
        return ProviderStatus.UNREACHABLE;
    }
}
