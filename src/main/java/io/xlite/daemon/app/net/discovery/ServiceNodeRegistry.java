package io.xlite.daemon.app.net.discovery;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * The service nodes learned from signed P2P pings.
 *
 * <p>A ping is stored only when it is newer than the record already held for that public key. The
 * network keeps pings for nodes that have been offline for months, so consumers must ask for {@link
 * #running(long, long)} rather than treating every stored record as live.
 */
public final class ServiceNodeRegistry {

    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    public static final long RUNNING_WINDOW_SECONDS = 300;

    private final Map<String, ServiceNodePing> pings = new ConcurrentHashMap<>();

    /**
     * Parses, verifies and stores a ping.
     *
     * @return the newest record held for that public key, or null when the payload is not a valid
     *     ping
     */
    public ServiceNodePing accept(byte[] payload) {
        ServiceNodePing ping;
        try {
            ping = ServiceNodeParser.parse(payload);
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "[discovery] rejected service-node ping", e);
            return null;
        }
        ServiceNodePing previous = pings.get(ping.pubkeyHex());
        if (previous != null && previous.pingTime() >= ping.pingTime()) {
            return previous;
        }
        pings.put(ping.pubkeyHex(), ping);
        return ping;
    }

    public ServiceNodePing get(String pubkeyHex) {
        return pings.get(pubkeyHex);
    }

    public Collection<ServiceNodePing> snapshot() {
        return Collections.unmodifiableCollection(pings.values());
    }

    public List<ServiceNodePing> running(long nowSeconds, long windowSeconds) {
        List<ServiceNodePing> out = new ArrayList<>();
        for (ServiceNodePing ping : pings.values()) {
            if (ping.ageSeconds(nowSeconds) <= windowSeconds) {
                out.add(ping);
            }
        }
        return out;
    }
}
