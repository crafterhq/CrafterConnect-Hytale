package tr.net.crafter.connector.core;

import java.util.Locale;

/**
 * A player currently on the game server.
 *
 * @param steamId64 SteamID64 on Steam games, otherwise null
 * @param name      live in-game name (on Hytale: the account username)
 * @param userId    game-specific slot / user id (CS2 #userid), otherwise null
 * @param uuid      account UUID on games that have one (Hytale profile UUID), otherwise null
 */
public record OnlinePlayer(String steamId64, String name, String userId, String uuid) {
    public OnlinePlayer {
        if (name == null) name = "";
    }

    public OnlinePlayer(String steamId64, String name, String userId) {
        this(steamId64, name, userId, null);
    }

    /** A player on a game without Steam ids or slots. */
    public static OnlinePlayer named(String name) {
        return new OnlinePlayer(null, name, null, null);
    }

    /** A Hytale player: username plus profile UUID. */
    public static OnlinePlayer hytale(String name, String uuid) {
        return new OnlinePlayer(null, name, null, uuid);
    }

    /** Dashed lower-case UUID, or null when {@code value} is not a UUID (dashes optional). */
    public static String normalizeUuid(String value) {
        if (value == null) return null;
        String hex = value.strip().replace("-", "").toLowerCase(Locale.ROOT);
        if (hex.length() != 32) return null;
        for (int i = 0; i < hex.length(); i++) {
            char ch = hex.charAt(i);
            if (!((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f'))) return null;
        }
        return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16) + "-"
                + hex.substring(16, 20) + "-" + hex.substring(20);
    }
}
