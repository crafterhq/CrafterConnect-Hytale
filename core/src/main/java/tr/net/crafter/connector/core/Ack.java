package tr.net.crafter.connector.core;

import java.util.LinkedHashMap;
import java.util.Map;

/** An ack for {@code POST /plugin/v2/acks}; status is {@code executed}. */
public record Ack(String commandId, String status) {
    public static Ack executed(String commandId) {
        return new Ack(commandId, "executed");
    }

    Map<String, Object> toJson() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("commandId", commandId);
        map.put("status", status);
        return map;
    }
}
