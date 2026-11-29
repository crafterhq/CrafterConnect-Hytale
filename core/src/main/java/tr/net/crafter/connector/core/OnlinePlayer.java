package tr.net.crafter.connector.core;

/**
 * A player currently on the game server.
 *
 * @param steamId64 SteamID64 on Steam games, otherwise null
 * @param name      live in-game name (on Hytale: the account username)
 * @param userId    game-specific slot / user id (CS2 #userid), otherwise null
 */
public record OnlinePlayer(String steamId64, String name, String userId) {
    public OnlinePlayer {
        if (name == null) name = "";
    }

    /** A player on a game without Steam ids or slots (Hytale). */
    public static OnlinePlayer named(String name) {
        return new OnlinePlayer(null, name, null);
    }
}
