package io.xlite.daemon.app.net.xrouter;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Holds every send to one service node back to the spacing that node publishes per command. */
public final class XRouterPacer {

    /** The name the node's own config reply uses for a configuration request. */
    public static final String GET_CONFIG = "xrGetConfig";

    private static final String PLUGIN_COMMAND = "xrService";
    private static final String PLUGIN_NAMESPACE = "xrs::";
    private static final String WALLET_DELIMITER = "::";

    /** The key the node throttles a command under, and the plugin name when it is a plugin's. */
    public record Key(String fq, String plugin) {}

    /** The clock the pacer reads and the sleep it performs, so spacing is testable unchecked. */
    public interface Clock {
        long millis();

        void sleep(long millis) throws InterruptedException;
    }

    /** One write, performed while its key's gate is held. */
    @FunctionalInterface
    public interface Send<T> {
        T send() throws IOException;
    }

    /** One key's gate: the instant of its last write, and whether there has been one yet. */
    private static final class Gate {
        private long lastSendMillis;
        private boolean sent;
    }

    private final Clock clock;
    private final Map<String, Gate> gates = new HashMap<>();

    public XRouterPacer() {
        this(new SystemClock());
    }

    public XRouterPacer(Clock clock) {
        this.clock = clock;
    }

    /** The key this message is throttled under, as the node builds it. */
    public static Key keyOf(XRouterMessage message) {
        return of(
                XRouterCommandUtils.commandIdToString(message.getXRouterHeader().getCommand()),
                message.getParsedData());
    }

    static Key of(String command, Map<String, Object> body) {
        if (PLUGIN_COMMAND.equals(command)) {
            Object plugin = body.get("command");
            String name = plugin == null ? "" : plugin.toString();
            return new Key(PLUGIN_NAMESPACE + name, name);
        }
        Object currency = body.get("currency");
        String ticker = currency == null ? "" : currency.toString();
        return ticker.isEmpty()
                ? new Key(command, null)
                : new Key(ticker + WALLET_DELIMITER + command, null);
    }

    /**
     * Waits out the previous send's window, then performs {@code action} and records when it
     * finished.
     */
    public <T> T send(String key, int limitMillis, Send<T> action) throws IOException {
        Gate gate = gate(key);
        synchronized (gate) {
            if (limitMillis > 0 && gate.sent) {
                long wait = gate.lastSendMillis + limitMillis - clock.millis();
                while (wait > 0) {
                    sleep(wait);
                    wait = gate.lastSendMillis + limitMillis - clock.millis();
                }
            }
            T result = action.send();
            gate.lastSendMillis = clock.millis();
            gate.sent = true;
            return result;
        }
    }

    private Gate gate(String key) {
        synchronized (gates) {
            return gates.computeIfAbsent(key, ignored -> new Gate());
        }
    }

    private void sleep(long millis) {
        try {
            clock.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class SystemClock implements Clock {

        @Override
        public long millis() {
            return System.currentTimeMillis();
        }

        @Override
        public void sleep(long millis) throws InterruptedException {
            Thread.sleep(millis);
        }
    }
}
