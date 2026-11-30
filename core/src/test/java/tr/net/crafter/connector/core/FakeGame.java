package tr.net.crafter.connector.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** A game server without a game: online players, a console that records commands, captured logs. */
final class FakeGame implements GameAdapter, AutoCloseable {
    /** Runs before a command is recorded; throw to make the console reject it. */
    interface ExecuteHook {
        void run(String command) throws Exception;
    }

    private final Object lock = new Object();
    private final List<String> executed = new ArrayList<>();
    private final List<String> logs = new ArrayList<>();
    private final List<OnlinePlayer> online = new ArrayList<>();
    private final Path dataDirectory;

    private final String game;
    private final String platform;

    volatile ExecuteHook onExecute;
    /** When set, every game call throws {@link GameBusyException} (server still booting). */
    volatile boolean busy;
    volatile String savedToken;
    volatile String savedServerId;
    volatile ServerInfo info = new ServerInfo("Test server", "203.0.113.10", 5520, "0.7.7", 32);
    /** Protocol 3 capabilities offered (the core answers these three). */
    volatile List<String> capabilities = List.of("players", "player_online", "server_status");

    FakeGame() {
        this("hytale", "hytale");
    }

    FakeGame(String game, String platform) {
        this.game = game;
        this.platform = platform;
        try {
            dataDirectory = Files.createTempDirectory("crafter-connector-tests");
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    @Override
    public String game() {
        return game;
    }

    @Override
    public String platform() {
        return platform;
    }

    @Override
    public String pluginVersion() {
        return "1.0.0";
    }

    @Override
    public Path dataDirectory() {
        return dataDirectory;
    }

    OnlinePlayer join(String steamId, String name) {
        return join(steamId, name, null);
    }

    OnlinePlayer join(String steamId, String name, String userId) {
        OnlinePlayer player = new OnlinePlayer(steamId, name, userId);
        synchronized (lock) {
            online.add(player);
        }
        return player;
    }

    /** A Hytale player: no SteamID, the username is the identity. */
    OnlinePlayer joinNamed(String name) {
        return join(null, name, null);
    }

    void leave(String id) {
        synchronized (lock) {
            online.removeIf(p -> id.equals(p.steamId64()) || id.equals(p.name()));
        }
    }

    List<String> executed() {
        synchronized (lock) {
            return List.copyOf(executed);
        }
    }

    List<String> logs() {
        synchronized (lock) {
            return List.copyOf(logs);
        }
    }

    @Override
    public List<OnlinePlayer> onlinePlayers() throws GameBusyException {
        if (busy) throw new GameBusyException();
        synchronized (lock) {
            return List.copyOf(online);
        }
    }

    @Override
    public void execute(String command) throws Exception {
        if (busy) throw new GameBusyException();
        ExecuteHook hook = onExecute;
        if (hook != null) hook.run(command);
        synchronized (lock) {
            executed.add(command);
        }
    }

    @Override
    public ServerInfo serverInfo() throws GameBusyException {
        if (busy) throw new GameBusyException();
        return info;
    }

    @Override
    public List<String> capabilities() {
        return capabilities;
    }

    @Override
    public void saveToken(String serverToken, String serverId) {
        savedToken = serverToken;
        savedServerId = serverId;
    }

    @Override
    public void logInfo(String message) {
        log("INFO " + message);
    }

    @Override
    public void logWarning(String message) {
        log("WARN " + message);
    }

    @Override
    public void logError(String message) {
        log("ERROR " + message);
    }

    private void log(String line) {
        synchronized (lock) {
            logs.add(line);
        }
    }

    @Override
    public void close() {
        deleteTree(dataDirectory);
    }

    static void deleteTree(Path root) {
        if (!Files.exists(root)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        } catch (IOException ignored) {
            // best effort
        }
    }
}
