package tr.net.crafter.connector.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The players the backend was last told about (protocol section 9.7). {@link #reconcile} compares the game's list with
 * it and returns the joins and quits to report; {@link #reset} starts over after a {@code players.snapshot}.
 * Identities are SteamID64 on Steam games and the in-game name otherwise (Hytale). Thread-safe.
 */
public final class PlayerPresence {
    /** One join or quit. */
    public record Change(boolean joined, OnlinePlayer player) {
    }

    private final Object lock = new Object();
    private final Map<String, OnlinePlayer> known = new LinkedHashMap<>();

    /** The identity reported for a player: SteamID64 when the game has one, otherwise the in-game name. */
    public static String identityOf(OnlinePlayer player) {
        return player.steamId64() != null && !player.steamId64().isEmpty() ? player.steamId64() : player.name();
    }

    /** Joins (in the game's order) then quits since the last call. */
    public List<Change> reconcile(List<OnlinePlayer> online) {
        synchronized (lock) {
            Map<String, OnlinePlayer> now = index(online);
            List<Change> changes = new ArrayList<>();
            for (Map.Entry<String, OnlinePlayer> entry : now.entrySet()) {
                if (!known.containsKey(entry.getKey())) changes.add(new Change(true, entry.getValue()));
            }
            for (Map.Entry<String, OnlinePlayer> entry : known.entrySet()) {
                if (!now.containsKey(entry.getKey())) changes.add(new Change(false, entry.getValue()));
            }
            known.clear();
            known.putAll(now);
            return changes;
        }
    }

    /** The backend was sent the full list (snapshot): remember it without reporting changes. */
    public void reset(List<OnlinePlayer> online) {
        synchronized (lock) {
            known.clear();
            known.putAll(index(online));
        }
    }

    private static Map<String, OnlinePlayer> index(List<OnlinePlayer> online) {
        Map<String, OnlinePlayer> map = new LinkedHashMap<>();
        for (OnlinePlayer player : online) {
            String id = identityOf(player);
            if (id != null && !id.isEmpty()) map.putIfAbsent(id, player);
        }
        return map;
    }
}
