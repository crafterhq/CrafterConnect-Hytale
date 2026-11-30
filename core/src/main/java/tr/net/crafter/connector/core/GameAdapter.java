package tr.net.crafter.connector.core;

import java.nio.file.Path;
import java.util.List;

/** What a game platform provides to the shared delivery loop. Methods are called from the delivery thread. */
public interface GameAdapter {
    /** Catalog game id (hytale, …). */
    String game();

    /** Catalog platform id. */
    String platform();

    String pluginVersion();

    /** Folder for the executed-command journal and the saved token. */
    Path dataDirectory();

    /** Players online now. */
    List<OnlinePlayer> onlinePlayers() throws GameBusyException;

    /**
     * Runs one console command and returns once the game has run it. Throws {@link GameBusyException} when the
     * command was not started (it is retried later) and any other exception when the game rejected it (nacked).
     */
    void execute(String command) throws Exception;

    ServerInfo serverInfo() throws GameBusyException;

    /**
     * Protocol 3 capabilities this game offers (section 9.10). The core answers {@code players},
     * {@code player_online} and {@code server_status} from {@link #onlinePlayers()} and {@link #serverInfo()} and
     * declares only those of them listed here; anything else is ignored. Default: none.
     */
    default List<String> capabilities() {
        return List.of();
    }

    /** Stores a new token (and server id) so it survives restarts. */
    void saveToken(String serverToken, String serverId);

    void logInfo(String message);

    void logWarning(String message);

    void logError(String message);
}
