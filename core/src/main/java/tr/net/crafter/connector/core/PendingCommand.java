package tr.net.crafter.connector.core;

import java.util.Map;

/**
 * One queued delivery from {@code GET /plugin/v2/commands}.
 *
 * @param commandId     stable id, the same on every redelivery
 * @param command       console command with {@code {variables}}
 * @param player        the buyer's identity value, or null for player-less commands
 * @param identity      typed identity, or null
 * @param requireOnline true when the command must wait for the player (apps API); null when absent
 * @param connector     bridge connector action (#412), not supported by this connector; null when absent
 */
public record PendingCommand(
        String commandId,
        String command,
        String player,
        CommandIdentity identity,
        Boolean requireOnline,
        Object connector) {

    public PendingCommand {
        if (commandId == null) commandId = "";
        if (command == null) command = "";
    }

    /** {@code identity.value}, else {@code player}. */
    public String playerId() {
        return identity != null && identity.value() != null ? identity.value() : player;
    }

    static PendingCommand fromJson(Map<String, Object> item) {
        Map<String, Object> identity = Json.object(item, "identity");
        return new PendingCommand(
                Json.string(item, "commandId"),
                Json.string(item, "command"),
                Json.string(item, "player"),
                identity == null ? null : new CommandIdentity(Json.string(identity, "type"), Json.string(identity, "value")),
                Json.bool(item, "requireOnline"),
                item.get("connector"));
    }
}
