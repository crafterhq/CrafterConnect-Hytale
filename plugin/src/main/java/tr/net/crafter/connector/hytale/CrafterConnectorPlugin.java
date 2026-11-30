package tr.net.crafter.connector.hytale;

import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.HytaleServerConfig;
import com.hypixel.hytale.server.core.command.system.CommandManager;
import com.hypixel.hytale.server.core.console.ConsoleSender;
import com.hypixel.hytale.server.core.event.events.player.PlayerConnectEvent;
import com.hypixel.hytale.server.core.event.events.player.PlayerDisconnectEvent;
import com.hypixel.hytale.server.core.io.ServerManager;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.plugin.JavaPluginInit;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import tr.net.crafter.connector.core.ConnectorFiles;
import tr.net.crafter.connector.core.ConnectorSettings;
import tr.net.crafter.connector.core.DeliveryService;
import tr.net.crafter.connector.core.GameAdapter;
import tr.net.crafter.connector.core.GameBusyException;
import tr.net.crafter.connector.core.OnlinePlayer;
import tr.net.crafter.connector.core.PlayerLinkFlow;
import tr.net.crafter.connector.core.ServerInfo;

/**
 * Crafter connector for Hytale servers (game {@code hytale}, platform {@code hytale}, identity {@code hytale} = the
 * buyer's store username). Built against the Hytale server API {@code com.hypixel.hytale:Server} (version pinned in
 * {@code gradle.properties}). Every Hytale call lives in this class and {@link CrafterCommand}; the protocol
 * (WebSocket protocol 3 with HTTP long-poll fallback), delivery, templates, journal and account linking flow are in the
 * game-independent core.
 */
public final class CrafterConnectorPlugin extends JavaPlugin implements GameAdapter {
    public static final String VERSION = "1.1.0";

    /** How long one console command may take before it counts as delivered (it was already dispatched). */
    private static final long COMMAND_TIMEOUT_SECONDS = 30;

    private volatile ConnectorFiles files;
    private volatile ConnectorSettings config = new ConnectorSettings();
    private volatile ConnectorFiles.SavedState state = ConnectorFiles.SavedState.EMPTY;
    private volatile DeliveryService delivery;
    private volatile PlayerLinkFlow linkFlow;
    private volatile ServerInfo lastInfo;

    public CrafterConnectorPlugin(JavaPluginInit init) {
        super(init);
    }

    @Override
    protected void setup() {
        files = new ConnectorFiles(getDataDirectory(), this::logWarning);
        try {
            Files.createDirectories(getDataDirectory());
        } catch (IOException error) {
            logError("[Crafter] Could not create the data folder (" + error.getClass().getSimpleName() + ").");
        }
        config = files.loadConfig();
        state = files.loadState();
        getCommandRegistry().registerCommand(new CrafterCommand(this));
        // Join / quit hints: the core compares the online list shortly after (and every few seconds anyway), so a
        // player who is not listed yet when the event fires is reported on the next comparison
        getEventRegistry().<PlayerDisconnectEvent>register(PlayerDisconnectEvent.class, event -> playersChanged());
        getEventRegistry().<PlayerConnectEvent>registerAsync(PlayerConnectEvent.class,
                future -> future.thenApply(event -> {
                    playersChanged();
                    return event;
                }));
    }

    private void playersChanged() {
        DeliveryService current = delivery;
        if (current != null) current.playersChanged();
    }

    @Override
    protected void start() {
        delivery = new DeliveryService(this, this::currentSettings);
        linkFlow = new PlayerLinkFlow(delivery);
        logInfo("[Crafter] Connector " + VERSION + ", data folder " + getDataDirectory().toAbsolutePath() + ".");
        delivery.start();
    }

    @Override
    protected void shutdown() {
        DeliveryService current = delivery;
        delivery = null;
        linkFlow = null;
        if (current != null) current.close();
    }

    ConnectorSettings currentSettings() {
        ConnectorSettings source = config;
        return new ConnectorSettings()
                .apiUrl(source.apiUrl())
                .serverToken(ConnectorSettings.resolveToken(source.serverToken(), state.serverToken()))
                .pollIntervalSeconds(source.pollIntervalSeconds())
                .onlineOnly(source.onlineOnly())
                .commandDelayMs(source.commandDelayMs())
                .debug(source.debug());
    }

    DeliveryService delivery() {
        return delivery;
    }

    PlayerLinkFlow linkFlow() {
        return linkFlow;
    }

    /** Re-reads config.json and restarts delivery (the {@code /crafter reload} command). */
    void reload() {
        config = files.loadConfig();
        state = files.loadState();
        DeliveryService current = delivery;
        if (current != null) current.start();
    }

    // GameAdapter

    @Override
    public String game() {
        return "hytale";
    }

    @Override
    public String platform() {
        return "hytale";
    }

    @Override
    public String pluginVersion() {
        return VERSION;
    }

    @Override
    public Path dataDirectory() {
        return getDataDirectory();
    }

    /** {@link Universe#getPlayers()} is backed by a concurrent map, so it is safe to read from the delivery thread. */
    @Override
    public List<OnlinePlayer> onlinePlayers() throws GameBusyException {
        Universe universe = Universe.get();
        if (universe == null) throw new GameBusyException();
        List<OnlinePlayer> players = new ArrayList<>();
        for (PlayerRef player : universe.getPlayers()) {
            String username = player.getUsername();
            if (username == null || username.isEmpty()) continue;
            java.util.UUID uuid = player.getUuid();
            players.add(OnlinePlayer.hytale(username, uuid == null ? null : uuid.toString()));
        }
        return players;
    }

    /**
     * Runs a console command the way the server console does ({@code CommandManager.handleCommand} with
     * {@link ConsoleSender#INSTANCE}; the command manager runs it on its own executor and world-bound commands hop to
     * their world thread). An unknown command is rejected before dispatch. Once dispatched, the command is never
     * reported as "not started": waiting is not interruptible and a slow command counts as delivered.
     */
    @Override
    public void execute(String command) throws Exception {
        HytaleServer server = HytaleServer.get();
        CommandManager commands = CommandManager.get();
        if (server == null || commands == null || !server.isBooted() || server.isShuttingDown()) {
            throw new GameBusyException();
        }
        String line = command.strip();
        if (line.startsWith("/")) line = line.substring(1);
        int space = line.indexOf(' ');
        String name = (space < 0 ? line : line.substring(0, space)).toLowerCase(Locale.ROOT);
        if (name.isEmpty() || commands.resolveCommand(name) == null) {
            throw new UnknownCommandException();
        }

        CompletableFuture<Void> done = commands.handleCommand(ConsoleSender.INSTANCE, line);
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(COMMAND_TIMEOUT_SECONDS);
        try {
            while (true) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    logWarning("[Crafter] A command is still running after " + COMMAND_TIMEOUT_SECONDS + "s; counted as delivered.");
                    return;
                }
                try {
                    done.get(left, TimeUnit.NANOSECONDS);
                    return;
                } catch (InterruptedException stopping) {
                    interrupted = true; // finish waiting: the command is already running
                } catch (TimeoutException slow) {
                    // loop: the deadline check logs and returns
                } catch (ExecutionException failed) {
                    throw new CommandFailedException(failed.getCause());
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    @Override
    public ServerInfo serverInfo() throws GameBusyException {
        try {
            HytaleServer server = HytaleServer.get();
            HytaleServerConfig serverConfig = server == null ? null : server.getConfig();
            String host = null;
            int port = HytaleServer.DEFAULT_PORT;
            try {
                InetSocketAddress address = ServerManager.get() == null ? null : ServerManager.get().getLocalOrPublicAddress();
                if (address != null) {
                    host = address.getHostString();
                    port = address.getPort();
                }
            } catch (RuntimeException | java.net.SocketException notBound) {
                // not bound yet or no usable interface: keep the defaults
            }
            lastInfo = new ServerInfo(
                    serverConfig == null ? null : serverConfig.getServerName(),
                    host,
                    port,
                    HytaleServer.class.getPackage() == null ? null : HytaleServer.class.getPackage().getImplementationVersion(),
                    serverConfig == null ? 0 : serverConfig.getMaxPlayers());
            return lastInfo;
        } catch (RuntimeException booting) {
            ServerInfo known = lastInfo;
            if (known != null) return known;
            throw new GameBusyException();
        }
    }

    /** Answered by the core from {@link #onlinePlayers()} and {@link #serverInfo()}. No console capability. */
    @Override
    public List<String> capabilities() {
        return DeliveryService.CORE_CAPABILITIES;
    }

    @Override
    public void saveToken(String serverToken, String serverId) {
        ConnectorFiles.SavedState saved = new ConnectorFiles.SavedState(serverId, serverToken);
        try {
            files.saveState(saved);
        } catch (IOException error) {
            logError("[Crafter] Could not write " + ConnectorFiles.STATE_FILE + " (" + error.getClass().getSimpleName()
                    + "); the link lasts until the server restarts.");
        }
        state = saved;
        if (config.serverToken() != null && !config.serverToken().isBlank()) {
            logWarning("[Crafter] serverToken in config.json overrides the new link; clear it there.");
        }
    }

    @Override
    public void logInfo(String message) {
        getLogger().at(Level.INFO).log(message);
    }

    @Override
    public void logWarning(String message) {
        getLogger().at(Level.WARNING).log(message);
    }

    @Override
    public void logError(String message) {
        getLogger().at(Level.SEVERE).log(message);
    }

    /** The console has no command with that name. */
    static final class UnknownCommandException extends Exception {
        UnknownCommandException() {
            super("Unknown command");
        }
    }

    /** The command threw while running. */
    static final class CommandFailedException extends Exception {
        CommandFailedException(Throwable cause) {
            super("Command failed", cause);
        }
    }
}
