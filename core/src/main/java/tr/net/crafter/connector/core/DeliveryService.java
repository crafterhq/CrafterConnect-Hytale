package tr.net.crafter.connector.core;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The protocol loop shared by connectors: hello, heartbeat every 30 s, poll every N seconds, run commands with
 * {variables}, ack / nack with a local journal for exactly-once execution (backend
 * docs/architecture/game-connectors.md). Same behaviour as the C# {@code Crafter.Connectors.Core.DeliveryService}.
 */
public final class DeliveryService implements AutoCloseable {
    static final Duration HEARTBEAT_EVERY = Duration.ofSeconds(30);
    static final Duration FIRST_BACKOFF = Duration.ofSeconds(5);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(5);
    private static final int MAX_ACKS_PER_CALL = 200;

    private final GameAdapter game;
    private final Supplier<ConnectorSettings> settings;
    private final CrafterApiClient api;
    private final ExecutedJournal journal;
    private final List<Ack> pendingAcks = new ArrayList<>();
    private final List<Nack> pendingNacks = new ArrayList<>();
    private final Object ackLock = new Object();
    private final Object lifecycleLock = new Object();

    private Thread loop;
    private AtomicBoolean loopStop;
    private long lastHeartbeatNanos;
    private boolean helloSent;
    private Duration backoff = Duration.ZERO;
    private volatile boolean revoked;

    public DeliveryService(GameAdapter game, Supplier<ConnectorSettings> settings) {
        this(game, settings, CrafterApiClient.defaultHttpClient());
    }

    /** Sends API requests through {@code http} (tests point it at a fake API). */
    public DeliveryService(GameAdapter game, Supplier<ConnectorSettings> settings, HttpClient http) {
        this.game = game;
        this.settings = settings;
        this.api = new CrafterApiClient(settings, userAgent(game), http);
        this.journal = new ExecutedJournal(game.dataDirectory());
    }

    public static String userAgent(GameAdapter game) {
        return "CrafterConnector/" + game.pluginVersion() + " (" + game.game() + "; " + game.platform() + ")";
    }

    /** Retry delay after a failed cycle: 5 s, doubling, at most 5 min (protocol section 4.5). */
    public static Duration nextBackoff(Duration current) {
        if (current == null || current.isZero() || current.isNegative()) return FIRST_BACKOFF;
        Duration doubled = current.multipliedBy(2);
        return doubled.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : doubled;
    }

    /** First 8 characters of the token, the only part that may be logged. */
    public static String tokenPrefix(String token) {
        if (token == null || token.isEmpty()) return "(none)";
        return token.substring(0, Math.min(8, token.length())) + "…";
    }

    public boolean isRunning() {
        Thread current = loop;
        return current != null && current.isAlive();
    }

    public void start() {
        synchronized (lifecycleLock) {
            stop();
            ConnectorSettings current = settings.get();
            if (current.serverToken() == null || current.serverToken().isBlank()) {
                game.logWarning("[Crafter] Not linked yet. Create a link code in the Crafter panel and run the connect command.");
                return;
            }
            revoked = false;
            helloSent = false;
            AtomicBoolean stop = new AtomicBoolean();
            Thread thread = new Thread(() -> run(stop), "Crafter-Delivery");
            thread.setDaemon(true);
            loopStop = stop;
            loop = thread;
            thread.start();
            game.logInfo("[Crafter] Delivery started (token " + tokenPrefix(current.serverToken()) + ", poll every "
                    + current.effectivePollSeconds() + "s, online-only " + current.onlineOnly() + ").");
        }
    }

    public void stop() {
        synchronized (lifecycleLock) {
            Thread thread = loop;
            AtomicBoolean stop = loopStop;
            loop = null;
            loopStop = null;
            if (thread == null) return;
            stop.set(true);
            thread.interrupt();
            try {
                thread.join(5000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        stop();
    }

    /** Registers this server with a link code and starts delivering. */
    public ConnectResult connect(String code)
            throws ConnectFailedException, CrafterApiException, GameBusyException, InterruptedException {
        ServerInfo info = game.serverInfo();
        ConnectResult result = api.connect(code.strip(), game.game(), game.platform(), game.pluginVersion(), info);
        game.saveToken(result.serverToken(), result.serverId());
        game.logInfo("[Crafter] Linked to store \"" + (result.storeName() != null ? result.storeName() : "?")
                + "\" (token " + tokenPrefix(result.serverToken()) + ").");
        start();
        return result;
    }

    private void run(AtomicBoolean stop) {
        while (!stop.get() && !revoked) {
            long delayMs = settings.get().effectivePollSeconds() * 1000L;
            try {
                cycle();
                backoff = Duration.ZERO;
            } catch (InterruptedException interrupted) {
                return;
            } catch (TokenRevokedException tokenRevoked) {
                revoked = true;
                game.logError("[Crafter] The server token was revoked (server removed or reconnected). Run the connect command with a new link code.");
                return;
            } catch (CrafterApiException unreachable) {
                backoff = nextBackoff(backoff);
                delayMs = Math.max(delayMs, backoff.toMillis());
                game.logWarning("[Crafter] API unreachable (" + unreachable.getClass().getSimpleName() + "); retrying in "
                        + (delayMs / 1000) + "s.");
            } catch (GameBusyException busy) {
                // Acks collected before the game stalled are sent on the next cycle
                if (settings.get().debug()) game.logInfo("[Crafter] Game server busy; trying again next cycle.");
            } catch (RuntimeException error) {
                game.logError("[Crafter] Delivery cycle failed: " + error.getClass().getSimpleName() + ": " + error.getMessage());
            }
            if (stop.get()) return;
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException interrupted) {
                return;
            }
        }
    }

    /** One delivery cycle: events, pending acks, poll, run, ack. Public so tests can drive it step by step. */
    public void cycle() throws CrafterApiException, GameBusyException, InterruptedException {
        ConnectorSettings current = settings.get();
        List<OnlinePlayer> online = game.onlinePlayers();

        long now = System.nanoTime();
        if (!helloSent || now - lastHeartbeatNanos >= HEARTBEAT_EVERY.toNanos()) {
            ServerInfo info = game.serverInfo();
            List<ConnectorEvent> events = new ArrayList<>();
            if (!helloSent) {
                Map<String, Object> hello = new LinkedHashMap<>();
                hello.put("platform", game.platform());
                hello.put("version", game.pluginVersion());
                hello.put("protocol", 2);
                hello.put("gameVersion", info.gameVersion());
                hello.put("capabilities", List.of());
                events.add(new ConnectorEvent("hello", hello));
            }
            Map<String, Object> heartbeat = new LinkedHashMap<>();
            heartbeat.put("online", online.size());
            heartbeat.put("maxPlayers", info.maxPlayers());
            events.add(new ConnectorEvent("heartbeat", heartbeat));
            api.sendEvents(events);
            helloSent = true;
            lastHeartbeatNanos = now;
        }

        // Acks from the previous cycle that could not be sent go first
        flushAcks();

        List<String> filter = null;
        if (current.onlineOnly()) {
            filter = new ArrayList<>();
            for (OnlinePlayer player : online) {
                String id = identityOf(player);
                if (id != null && !id.isEmpty()) filter.add(id);
            }
        }
        List<PendingCommand> commands = api.poll(filter, 0);
        if (commands.isEmpty()) return;
        if (current.debug()) game.logInfo("[Crafter] " + commands.size() + " command(s) received.");

        for (PendingCommand command : commands) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            handle(command, online, current);
        }
        flushAcks();
    }

    /** The identity sent in players=: SteamID64 on Steam games, otherwise the in-game name (Hytale username). */
    private static String identityOf(OnlinePlayer player) {
        return player.steamId64() != null && !player.steamId64().isEmpty() ? player.steamId64() : player.name();
    }

    private static OnlinePlayer findOnline(PendingCommand command, List<OnlinePlayer> online) {
        String id = command.playerId();
        if (id == null || id.isEmpty()) return null;
        for (OnlinePlayer player : online) {
            if (id.equals(player.steamId64())) return player;
        }
        for (OnlinePlayer player : online) {
            if (player.name().equalsIgnoreCase(id)) return player;
        }
        return null;
    }

    private void handle(PendingCommand command, List<OnlinePlayer> online, ConnectorSettings current)
            throws GameBusyException, InterruptedException {
        String commandId = command.commandId();
        if (commandId.isEmpty()) return;
        if (command.connector() != null) {
            nack(commandId, NackReasons.CONNECTOR_UNSUPPORTED);
            return;
        }
        if (journal.contains(commandId)) {
            // Ran before but the ack was lost: ack again, never run twice
            ack(commandId);
            return;
        }
        if (command.identity() != null && "steam64".equals(command.identity().type())
                && !CommandTemplate.isValidSteamId64(command.identity().value())) {
            nack(commandId, NackReasons.PLAYER_IDENTITY_INVALID);
            return;
        }

        OnlinePlayer player = findOnline(command, online);
        String playerId = command.playerId();
        boolean hasPlayer = playerId != null && !playerId.isEmpty();
        boolean needsOnline = hasPlayer && (Boolean.TRUE.equals(command.requireOnline()) || current.onlineOnly()
                || CommandTemplate.uses(command.command(), CommandTemplate.ONLINE_VARIABLES));
        if (needsOnline && player == null) {
            // Not an error: no ack, the backend hands it out again after the ack timeout
            if (current.debug()) game.logInfo("[Crafter] " + commandId + " waits for the player to come online.");
            return;
        }

        CommandTemplate.Rendered rendered = CommandTemplate.render(command.command(), CommandTemplate.values(command, player));
        if (!rendered.ok()) {
            String reason = rendered.failure() != null ? rendered.failure() : NackReasons.UNSAFE_VARIABLE;
            nack(commandId, reason);
            game.logWarning("[Crafter] " + commandId + " rejected (" + reason + ").");
            return;
        }

        try {
            game.execute(rendered.command());
        } catch (GameBusyException | InterruptedException notStarted) {
            throw notStarted;
        } catch (Exception error) {
            nack(commandId, NackReasons.COMMAND_FAILED);
            game.logWarning("[Crafter] " + commandId + " failed: " + error.getClass().getSimpleName() + ".");
            return;
        }
        journal.add(commandId);
        ack(commandId);
        game.logInfo("[Crafter] Delivered " + commandId + ".");
        int delay = current.effectiveCommandDelayMs();
        if (delay > 0) Thread.sleep(delay);
    }

    private void ack(String commandId) {
        synchronized (ackLock) {
            pendingAcks.add(Ack.executed(commandId));
        }
    }

    private void nack(String commandId, String reason) {
        synchronized (ackLock) {
            pendingNacks.add(new Nack(commandId, reason));
        }
    }

    private void flushAcks() throws CrafterApiException, InterruptedException {
        List<Ack> acks;
        List<Nack> nacks;
        synchronized (ackLock) {
            acks = new ArrayList<>(pendingAcks.subList(0, Math.min(MAX_ACKS_PER_CALL, pendingAcks.size())));
            nacks = new ArrayList<>(pendingNacks.subList(0, Math.min(MAX_ACKS_PER_CALL, pendingNacks.size())));
        }
        if (acks.isEmpty() && nacks.isEmpty()) return;
        api.sendAcks(acks, nacks);
        synchronized (ackLock) {
            pendingAcks.subList(0, acks.size()).clear();
            pendingNacks.subList(0, nacks.size()).clear();
        }
    }
}
