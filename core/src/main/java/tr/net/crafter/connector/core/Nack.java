package tr.net.crafter.connector.core;

import java.util.LinkedHashMap;
import java.util.Map;

/** A final failure for {@code POST /plugin/v2/acks}; reason is one of {@link NackReasons}. */
public record Nack(String commandId, String reason) {
    Map<String, Object> toJson() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("commandId", commandId);
        map.put("reason", reason);
        return map;
    }
}
