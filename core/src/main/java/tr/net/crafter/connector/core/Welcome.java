package tr.net.crafter.connector.core;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The backend's {@code welcome} (protocol section 9.4): accepted capabilities, timers and limits the connector must
 * honour. Missing values fall back to the protocol defaults.
 */
public record Welcome(
        String sessionId,
        String identityType,
        Set<String> capabilities,
        long heartbeatIntervalMs,
        long heartbeatTimeoutMs,
        int maxMessageBytes,
        int maxBatch,
        int maxInflightCommands,
        int ratePerSecond,
        int burst,
        long requestTimeoutMs) {

    public static final long DEFAULT_HEARTBEAT_INTERVAL_MS = 25_000;
    public static final long DEFAULT_HEARTBEAT_TIMEOUT_MS = 75_000;
    public static final int DEFAULT_MAX_MESSAGE_BYTES = 65_536;
    public static final int DEFAULT_MAX_BATCH = 100;
    public static final int DEFAULT_MAX_INFLIGHT = 100;
    public static final int DEFAULT_RATE_PER_SECOND = 20;
    public static final int DEFAULT_BURST = 60;
    public static final long DEFAULT_REQUEST_TIMEOUT_MS = 10_000;

    /** Values used before {@code welcome} arrives. */
    public static Welcome defaults() {
        return new Welcome(null, null, Set.of(), DEFAULT_HEARTBEAT_INTERVAL_MS, DEFAULT_HEARTBEAT_TIMEOUT_MS,
                DEFAULT_MAX_MESSAGE_BYTES, DEFAULT_MAX_BATCH, DEFAULT_MAX_INFLIGHT, DEFAULT_RATE_PER_SECOND,
                DEFAULT_BURST, DEFAULT_REQUEST_TIMEOUT_MS);
    }

    public static Welcome fromData(Map<String, Object> data) {
        Set<String> capabilities = new LinkedHashSet<>();
        List<Object> list = Json.array(data, "capabilities");
        if (list != null) {
            for (Object item : list) {
                if (item instanceof String) capabilities.add((String) item);
            }
        }
        Map<String, Object> heartbeat = Json.object(data, "heartbeat");
        Map<String, Object> limits = Json.object(data, "limits");
        return new Welcome(
                Json.string(data, "sessionId"),
                Json.string(data, "identityType"),
                Set.copyOf(capabilities),
                positive(heartbeat, "intervalMs", DEFAULT_HEARTBEAT_INTERVAL_MS),
                positive(heartbeat, "timeoutMs", DEFAULT_HEARTBEAT_TIMEOUT_MS),
                (int) positive(limits, "maxMessageBytes", DEFAULT_MAX_MESSAGE_BYTES),
                (int) positive(limits, "maxBatch", DEFAULT_MAX_BATCH),
                (int) positive(limits, "maxInflightCommands", DEFAULT_MAX_INFLIGHT),
                (int) positive(limits, "ratePerSecond", DEFAULT_RATE_PER_SECOND),
                (int) positive(limits, "burst", DEFAULT_BURST),
                positive(limits, "requestTimeoutMs", DEFAULT_REQUEST_TIMEOUT_MS));
    }

    private static long positive(Map<String, Object> map, String key, long fallback) {
        if (map == null) return fallback;
        Object value = map.get(key);
        if (value instanceof Long && (Long) value > 0 && (Long) value <= Integer.MAX_VALUE) return (Long) value;
        if (value instanceof Double && (Double) value > 0 && (Double) value <= Integer.MAX_VALUE) {
            return ((Double) value).longValue();
        }
        return fallback;
    }

    public boolean accepted(String capability) {
        return capabilities.contains(capability);
    }
}
