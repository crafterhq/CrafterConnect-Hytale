package tr.net.crafter.connector.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Connector-side variables (protocol section 5): {player_id}, {steamid64}, {username}, {player_name}, {userid},
 * {player_uuid} (Hytale profile UUID, #674).
 * One pass, unknown tokens are left as they are, unsafe values are rejected.
 */
public final class CommandTemplate {
    private static final Pattern TOKEN = Pattern.compile("\\{([a-z0-9_]+)\\}");
    private static final Pattern STEAM_ID_64 = Pattern.compile("^7656119\\d{10}$");

    /** Variables that need the player to be online on this server. */
    public static final List<String> ONLINE_VARIABLES = List.of("player_name", "userid");

    /** Needs the player online unless the command carries a {@code hytale_uuid} identity. */
    public static final List<String> UUID_VARIABLES = List.of("player_uuid");

    /** Result of {@link #render}: the command, or null with a nack reason in {@code failure}. */
    public record Rendered(String command, String failure) {
        public boolean ok() {
            return command != null;
        }
    }

    private CommandTemplate() {
    }

    public static boolean isValidSteamId64(String value) {
        return value != null && STEAM_ID_64.matcher(value).matches();
    }

    /** Whether the template uses any of the given variables. */
    public static boolean uses(String template, List<String> names) {
        Matcher matcher = TOKEN.matcher(template);
        while (matcher.find()) {
            if (names.contains(matcher.group(1))) return true;
        }
        return false;
    }

    /** A value may not change the command's structure. */
    public static boolean isSafeValue(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '"' || ch == '\'' || ch == ';' || ch == '\\' || Character.isISOControl(ch)) return false;
            if (ch == ' ' || ch == ' ' || ch == '\u0085') return false; // Unicode line breaks
        }
        return true;
    }

    /**
     * Fills the variables. A variable whose value is null (for example {userid} on a game without slots) is
     * unknown_variable; an empty or unsafe value is unsafe_variable.
     */
    public static Rendered render(String template, Map<String, String> values) {
        StringBuilder output = new StringBuilder(template.length() + 32);
        int last = 0;
        Matcher matcher = TOKEN.matcher(template);
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!values.containsKey(name)) continue; // not ours: keep the braces
            String value = values.get(name);
            if (value == null) return new Rendered(null, NackReasons.UNKNOWN_VARIABLE);
            if (value.isEmpty() || !isSafeValue(value)) return new Rendered(null, NackReasons.UNSAFE_VARIABLE);
            output.append(template, last, matcher.start()).append(value);
            last = matcher.end();
        }
        output.append(template, last, template.length());
        return new Rendered(output.toString(), null);
    }

    /** The value set for one command (protocol section 5 table). {@code online} is null when the player is offline. */
    public static Map<String, String> values(PendingCommand command, OnlinePlayer online) {
        String id = command.playerId();
        boolean isSteam = command.identity() != null && "steam64".equals(command.identity().type());
        Map<String, String> values = new HashMap<>();
        values.put("player_id", id);
        values.put("steamid64", isSteam ? id : null);
        values.put("username", online != null ? online.name() : command.player());
        values.put("player_name", online != null ? online.name() : null);
        values.put("userid", online != null ? online.userId() : null);
        boolean linked = command.identity() != null && "hytale_uuid".equals(command.identity().type());
        String uuid = linked ? OnlinePlayer.normalizeUuid(command.identity().value())
                : online != null ? OnlinePlayer.normalizeUuid(online.uuid()) : null;
        values.put("player_uuid", uuid);
        return values;
    }
}
