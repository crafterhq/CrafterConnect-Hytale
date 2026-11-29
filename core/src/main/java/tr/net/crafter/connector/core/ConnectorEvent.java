package tr.net.crafter.connector.core;

import java.util.Map;

/** One entry for {@code POST /plugin/v2/events} (hello, heartbeat, player_join, player_left). */
public record ConnectorEvent(String event, Map<String, Object> data) {
}
