package tr.net.crafter.connector.core;

import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The connector shared by every game (backend docs/architecture/game-connectors.md): WebSocket protocol 3 with
 * automatic HTTP long-poll fallback ({@link TransportManager}), commands run at most once ({@link CommandProcessor}:
 * journal + in-flight set), acks kept in one outbox until the backend confirms them, player join / quit reporting and
 * the backend's requests ({@code players.list}, {@code player.online}, {@code server.status}). {@link #cycle()} is one
 * HTTP round (hello / heartbeat, acks, poll, run, acks), the same as the C# {@code Crafter.Connectors.Core}.
 */
public final class DeliveryService implements AutoCloseable {
    static final Duration HEARTBEAT_EVERY = Duration.ofSeconds(30);
    static final Duration FIRST_BACKOFF = Duration.ofSeconds(5);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(5);
    private static final int MAX_ACKS_PER_CALL = 200;
    /** Events per {@code POST /plugin/v2/events} (protocol: 50). */
    static final int MAX_EVENTS_PER_CALL = 50;
    /** Player events kept while no transport can take them. */
    static final int MAX_QUEUED_PLAYER_EVENTS = 500;
    /** Players per {@code players.snapshot} / {@code players.list}. */
    static final int MAX_SNAPSHOT_PLAYERS = 1000;
    /** WebSocket path (protocol section 9.1). */
    public static final String WS_PATH = "/website/plugin/wss?protocol=3";

    public static final String CAPABILITY_PLAYERS = "players";
    public static final String CAPABILITY_PLAYER_ONLINE = "player_online";
    public static final String CAPABILITY_SERVER_STATUS = "server_status";
    /** Capabilities the core answers for any game from {@link GameAdapter#onlinePlayers()} / {@link GameAdapter#serverInfo()}. */
    public static final List<String> CORE_CAPABILITIES = List.of(CAPABILITY_PLAYERS, CAPABILITY_PLAYER_ONLINE, CAPABILITY_SERVER_STATUS);

    private final GameAdapter game;
    private final Supplier<ConnectorSettings> settings;
    private final CrafterApiClient api;
    private final HttpClient http;
    private final Timings timings;
    private final String userAgent;
    private final ExecutedJournal journal;
    private final AckOutbox outbox = new AckOutbox();
    private final CommandProcessor processor;
    private final PlayerPresence presence = new PlayerPresence();
    private final SessionHost host = new SessionHost();
    private final List<ConnectorEvent> queuedPlayerEvents = new ArrayList<>();
    private final Object lifecycleLock = new Object();

    private volatile TransportManager manager;
    private volatile ScheduledExecutorService scheduler;
    private volatile ExecutorService commandExecutor;
    private volatile ExecutorService requestExecutor;
    private volatile WebSocketSession activeSession;
    private volatile Welcome lastWelcome;
    private final AtomicBoolean nudgeScheduled = new AtomicBoolean();
    private long lastHeartbeatNanos;
    private boolean helloSent;
    private volatile boolean revoked;

    public DeliveryService(GameAdapter game, Supplier<ConnectorSettings> settings) {
        this(game, settings, CrafterApiClient.defaultHttpClient());
    }

    /** Sends API requests through {@code http} (tests point it at a fake API). */
    public DeliveryService(GameAdapter game, Supplier<ConnectorSettings> settings, HttpClient http) {
        this(game, settings, http, Timings.defaults());
    }

    /** With custom transport timers (tests shorten them). */
    public DeliveryService(GameAdapter game, Supplier<ConnectorSettings> settings, HttpClient http, Timings timings) {
        this.game = game;
        this.settings = settings;
        this.http = http;
        this.timings = timings;
        this.userAgent = userAgent(game);
        this.api = new CrafterApiClient(settings, userAgent, http);
        this.journal = new ExecutedJournal(game.dataDirectory());
        this.processor = new CommandProcessor(game, journal, outbox);
        outbox.onAdded(() -> {
            WebSocketSession session = activeSession;
            if (session != null) session.scheduleFlush(timings.ackBatchDelay.toMillis());
        });
    }

    public static String userAgent(GameAdapter game) {
        return "CrafterConnector/" + game.pluginVersion() + " (" + game.game() + "; " + game.platform() + ")";
    }

    /** Retry delay after a failed HTTP cycle: 5 s, doubling, at most 5 min (protocol section 4.5). */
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

    /** {@code wsUrl} from the settings, else {@code apiUrl} with https → wss (http → ws) plus {@link #WS_PATH}. */
    public static String webSocketUrl(ConnectorSettings settings) {
        String configured = settings.wsUrl();
        if (configured != null && !configured.isBlank()) return configured.strip();
        String api = settings.normalizedApiUrl();
        if (api.regionMatches(true, 0, "https://", 0, 8)) return "wss://" + api.substring(8) + WS_PATH;
        if (api.regionMatches(true, 0, "http://", 0, 7)) return "ws://" + api.substring(7) + WS_PATH;
        return api + WS_PATH;
    }

    public boolean isRunning() {
        TransportManager current = manager;
        return current != null && current.isAlive();
    }

    /** {@code websocket}, {@code http} (fallback), {@code connecting} or {@code stopped}. */
    public String transportMode() {
        TransportManager current = manager;
        return current == null || !current.isAlive() ? "stopped" : current.mode();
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
            synchronized (this) {
                helloSent = false;
            }
            scheduler = newScheduler();
            commandExecutor = Executors.newSingleThreadExecutor(daemon("Crafter-Commands"));
            requestExecutor = Executors.newFixedThreadPool(2, daemon("Crafter-Requests"));
            long presenceMs = Math.max(10, timings.presenceInterval.toMillis());
            scheduler.scheduleWithFixedDelay(this::presenceTick, presenceMs, presenceMs, TimeUnit.MILLISECONDS);
            boolean httpOnly = ConnectorSettings.TRANSPORT_HTTP.equals(current.transport());
            TransportManager created = new TransportManager(this, timings, httpOnly);
            manager = created;
            created.start();
            game.logInfo("[Crafter] Delivery started (token " + tokenPrefix(current.serverToken()) + ", transport "
                    + (httpOnly ? "http" : "websocket") + ", online-only " + current.onlineOnly() + ").");
        }
    }

    public void stop() {
        synchronized (lifecycleLock) {
            TransportManager current = manager;
            manager = null;
            if (current != null) current.stop();
            activeSession = null;
            shutdownExecutors();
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

    /**
     * The game saw a player join or leave: compare the online list soon (the game may list the player a moment
     * later). Cheap and non-blocking; safe from any thread, including the game thread.
     */
    public void playersChanged() {
        ScheduledExecutorService current = scheduler;
        if (current == null || !nudgeScheduled.compareAndSet(false, true)) return;
        try {
            current.schedule(() -> {
                nudgeScheduled.set(false);
                presenceTick();
            }, timings.presenceNudgeDelay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RuntimeException shuttingDown) {
            nudgeScheduled.set(false);
        }
    }

    /** Connector → backend request over the WebSocket (section 9.9); fails with {@link RequestFailedException}. */
    public CompletableFuture<Map<String, Object>> request(String method, Map<String, Object> data) {
        WebSocketSession session = activeSession;
        if (session == null || !session.isWelcomed()) {
            return CompletableFuture.failedFuture(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
        }
        return session.request(method, data);
    }

    /**
     * In-game account linking (#674): a code the player types on the store website, bound to this server's store and
     * the player's account id + name. Blocking HTTP call: never call it on the game thread.
     */
    public PlayerLinkCode requestLinkCode(String playerUuid, String username)
            throws PlayerLinkException, CrafterApiException, InterruptedException {
        return api.createPlayerLinkCode(game.game(), playerUuid, username);
    }

    /** In-game account linking (#674): the player typed a code shown on the store website. Blocking HTTP call. */
    public PlayerLinkResult claimLinkCode(String code, String playerUuid, String username)
            throws PlayerLinkException, CrafterApiException, InterruptedException {
        return api.claimPlayerLinkCode(game.game(), code, playerUuid, username);
    }

    // HTTP transport (sections 4.3-4.5)

    /** One HTTP round without long poll. Public so tests can drive it step by step. */
    public void cycle() throws CrafterApiException, GameBusyException, InterruptedException {
        httpCycle(0);
    }

    /** One HTTP round: events, pending acks, poll (long poll up to {@code waitSeconds}), run, acks. Returns commands received. */
    int httpCycle(int waitSeconds) throws CrafterApiException, GameBusyException, InterruptedException {
        ConnectorSettings current = settings.get();
        List<OnlinePlayer> online = game.onlinePlayers();

        List<ConnectorEvent> events = new ArrayList<>();
        long now = System.nanoTime();
        boolean sayHello;
        synchronized (this) {
            sayHello = !helloSent;
            if (sayHello || now - lastHeartbeatNanos >= HEARTBEAT_EVERY.toNanos()) {
                ServerInfo info = game.serverInfo();
                if (sayHello) {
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
            }
        }
        List<ConnectorEvent> playerEvents = takeQueuedPlayerEvents(MAX_EVENTS_PER_CALL - events.size());
        events.addAll(playerEvents);
        if (!events.isEmpty()) {
            try {
                api.sendEvents(events);
            } catch (CrafterApiException | InterruptedException failed) {
                requeuePlayerEvents(playerEvents);
                throw failed;
            }
            if (events.size() > playerEvents.size()) {
                synchronized (this) {
                    helloSent = true;
                    lastHeartbeatNanos = now;
                }
            }
        }

        // Acks from the previous cycle that could not be sent go first
        flushAcksHttp();

        List<String> filter = null;
        if (current.onlineOnly()) {
            filter = new ArrayList<>();
            for (OnlinePlayer player : online) {
                String id = PlayerPresence.identityOf(player);
                if (id != null && !id.isEmpty()) filter.add(id);
            }
        }
        List<PendingCommand> commands = api.poll(filter, waitSeconds);
        if (commands.isEmpty()) return 0;
        if (current.debug()) game.logInfo("[Crafter] " + commands.size() + " command(s) received.");
        if (waitSeconds > 0) online = game.onlinePlayers(); // a long poll may have taken a while

        for (PendingCommand command : commands) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            CommandProcessor.Result result = processor.process(command, online, current);
            int delay = current.effectiveCommandDelayMs();
            if (result == CommandProcessor.Result.EXECUTED && delay > 0) Thread.sleep(delay);
        }
        flushAcksHttp();
        return commands.size();
    }

    /** HTTP mode begins (fallback or forced): say hello again on the first cycle. */
    void httpStarting() {
        synchronized (this) {
            helloSent = false;
        }
    }

    private void flushAcksHttp() throws CrafterApiException, InterruptedException {
        while (true) {
            AckOutbox.Batch batch = outbox.take(MAX_ACKS_PER_CALL, MAX_ACKS_PER_CALL);
            if (batch.isEmpty()) return;
            try {
                api.sendAcks(batch.acks(), batch.nacks());
            } catch (CrafterApiException | InterruptedException | RuntimeException failed) {
                outbox.release(batch);
                throw failed;
            }
            outbox.confirm(batch);
        }
    }

    private List<ConnectorEvent> takeQueuedPlayerEvents(int max) {
        synchronized (queuedPlayerEvents) {
            int count = Math.max(0, Math.min(max, queuedPlayerEvents.size()));
            List<ConnectorEvent> taken = new ArrayList<>(queuedPlayerEvents.subList(0, count));
            queuedPlayerEvents.subList(0, count).clear();
            return taken;
        }
    }

    private void requeuePlayerEvents(List<ConnectorEvent> events) {
        if (events.isEmpty()) return;
        synchronized (queuedPlayerEvents) {
            queuedPlayerEvents.addAll(0, events);
            trimQueuedPlayerEvents();
        }
    }

    private void trimQueuedPlayerEvents() {
        while (queuedPlayerEvents.size() > MAX_QUEUED_PLAYER_EVENTS) queuedPlayerEvents.remove(0);
    }

    // WebSocket transport (section 9)

    WebSocketSession newSession() {
        ConnectorSettings current = settings.get();
        return new WebSocketSession(host, http, URI.create(webSocketUrl(current)), current.serverToken(), userAgent,
                outbox, scheduler, timings);
    }

    /** The manager stopped waiting on {@code session}. */
    void sessionEnded(WebSocketSession session) {
        if (activeSession == session) activeSession = null;
    }

    /** {@code 4001} on the socket or {@code 401} on HTTP: stop until the connect command runs again. */
    void revokedByBackend() {
        if (revoked) return;
        revoked = true;
        activeSession = null;
        game.logError("[Crafter] The server token was revoked (server removed or reconnected). Run the connect command with a new link code.");
    }

    /** Acks / nacks not yet confirmed by the backend (tests). */
    int pendingAcks() {
        return outbox.size();
    }

    boolean isRevoked() {
        return revoked;
    }

    ConnectorSettings settings() {
        return settings.get();
    }

    GameAdapter game() {
        return game;
    }

    void logDebug(String message) {
        if (settings.get().debug()) game.logInfo(message);
    }

    /** Capabilities this connector declares: what the game offers that the core can answer. */
    List<String> declaredCapabilities() {
        List<String> declared = new ArrayList<>();
        List<String> offered;
        try {
            offered = game.capabilities();
        } catch (RuntimeException error) {
            offered = List.of();
        }
        for (String capability : CORE_CAPABILITIES) {
            if (offered != null && offered.contains(capability)) declared.add(capability);
        }
        return declared;
    }

    /** {@code identity.type} for this server: from {@code welcome}, else SteamID64 when present, else the game id. */
    private String identityType(OnlinePlayer player) {
        Welcome welcome = lastWelcome;
        if (welcome != null && welcome.identityType() != null) return welcome.identityType();
        return player.steamId64() != null && !player.steamId64().isEmpty() ? "steam64" : game.game();
    }

    private Map<String, Object> playerJson(OnlinePlayer player) {
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("type", identityType(player));
        identity.put("value", PlayerPresence.identityOf(player));
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("identity", identity);
        json.put("name", player.name());
        return json;
    }

    private Map<String, Object> playersBody(List<OnlinePlayer> online) {
        List<Object> players = new ArrayList<>();
        for (OnlinePlayer player : online) {
            if (players.size() >= MAX_SNAPSHOT_PLAYERS) break;
            String id = PlayerPresence.identityOf(player);
            if (id != null && !id.isEmpty()) players.add(playerJson(player));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("players", players);
        body.put("maxPlayers", maxPlayers());
        return body;
    }

    private int maxPlayers() {
        try {
            return game.serverInfo().maxPlayers();
        } catch (GameBusyException | RuntimeException busy) {
            return 0;
        }
    }

    /** Joins and quits since the last report, sent on the socket or queued for HTTP. Runs on the timer thread. */
    private void presenceTick() {
        List<OnlinePlayer> online;
        try {
            online = game.onlinePlayers();
        } catch (GameBusyException | RuntimeException busy) {
            return;
        }
        List<PlayerPresence.Change> changes = presence.reconcile(online);
        if (changes.isEmpty()) return;
        WebSocketSession session = activeSession;
        boolean socket = session != null && session.isWelcomed();
        boolean anyJoin = false;
        for (PlayerPresence.Change change : changes) {
            if (change.joined()) anyJoin = true;
            if (socket) {
                if (session.welcome().accepted(CAPABILITY_PLAYERS)) {
                    session.sendEvent(change.joined() ? "player.join" : "player.quit", playerJson(change.player()));
                }
            } else {
                Map<String, Object> data = new LinkedHashMap<>();
                OnlinePlayer player = change.player();
                if (player.steamId64() != null && !player.steamId64().isEmpty()) data.put("steamId", player.steamId64());
                data.put("username", player.name());
                synchronized (queuedPlayerEvents) {
                    queuedPlayerEvents.add(new ConnectorEvent(change.joined() ? "player_join" : "player_left", data));
                    trimQueuedPlayerEvents();
                }
            }
        }
        if (anyJoin) submitCommandWork(this::retryHeld);
    }

    /** After {@code welcome}: full player list (backend derives joins / quits from it). Runs on the timer thread. */
    private void sendSnapshot(WebSocketSession session, Welcome welcome) {
        if (!welcome.accepted(CAPABILITY_PLAYERS) || !session.isWelcomed()) return;
        List<OnlinePlayer> online;
        try {
            online = game.onlinePlayers();
        } catch (GameBusyException | RuntimeException busy) {
            online = List.of();
        }
        presence.reset(online);
        synchronized (queuedPlayerEvents) {
            queuedPlayerEvents.clear(); // the snapshot replaces them
        }
        session.sendEvent("players.snapshot", playersBody(online));
    }

    /** Commands waiting for their player or for the game: try again. Runs on the command thread. */
    private void retryHeld() {
        for (PendingCommand command : processor.held()) {
            if (!runPushed(command)) return;
        }
    }

    /** Runs one command on the command thread; false when the thread is stopping or the game is busy. */
    private boolean runPushed(PendingCommand command) {
        ConnectorSettings current = settings.get();
        try {
            List<OnlinePlayer> online = game.onlinePlayers();
            CommandProcessor.Result result = processor.process(command, online, current);
            int delay = current.effectiveCommandDelayMs();
            if (result == CommandProcessor.Result.EXECUTED && delay > 0) Thread.sleep(delay);
            return true;
        } catch (GameBusyException busy) {
            processor.keep(command);
            logDebug("[Crafter] Game server busy; " + command.commandId() + " runs later.");
            return false;
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException error) {
            game.logError("[Crafter] Command " + command.commandId() + " failed to process: " + error.getClass().getSimpleName());
            return true;
        }
    }

    private void submitCommandWork(Runnable work) {
        ExecutorService executor = commandExecutor;
        if (executor == null) return;
        try {
            executor.execute(work);
        } catch (RuntimeException shuttingDown) {
            // stopping
        }
    }

    /** Backend → connector requests (section 9.9). Runs on a request thread. */
    Map<String, Object> answerRequest(String method, Map<String, Object> data, Welcome welcome) {
        String capability = switch (method) {
            case "players.list" -> CAPABILITY_PLAYERS;
            case "player.online" -> CAPABILITY_PLAYER_ONLINE;
            case "server.status" -> CAPABILITY_SERVER_STATUS;
            default -> null;
        };
        if (capability == null) throw failure("unknown_method", method + " is not supported");
        if (!declaredCapabilities().contains(capability) || (welcome != null && !welcome.accepted(capability))) {
            throw failure("capability_missing", capability);
        }
        try {
            if (CAPABILITY_PLAYERS.equals(capability)) return playersBody(game.onlinePlayers());
            if (CAPABILITY_PLAYER_ONLINE.equals(capability)) {
                Map<String, Object> identity = Json.object(data, "identity");
                String value = Json.string(identity, "value");
                if (value == null || value.isEmpty()) throw failure("invalid_params", "identity.value is required");
                List<OnlinePlayer> players = game.onlinePlayers();
                OnlinePlayer player = CommandProcessor.HYTALE_UUID.equals(Json.string(identity, "type"))
                        ? CommandProcessor.findByUuid(value, null, players)
                        : CommandProcessor.findOnline(value, players);
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("online", player != null);
                if (player != null) result.put("name", player.name());
                return result;
            }
            ServerInfo info = game.serverInfo();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("online", game.onlinePlayers().size());
            result.put("maxPlayers", info.maxPlayers());
            if (info.gameVersion() != null) result.put("gameVersion", info.gameVersion());
            result.put("uptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
            return result;
        } catch (GameBusyException busy) {
            throw failure(RequestFailedException.BUSY, "Game server busy");
        }
    }

    private static CompletionException failure(String code, String message) {
        return new CompletionException(new RequestFailedException(code, message));
    }

    private final class SessionHost implements WebSocketSession.Host {
        @Override
        public Map<String, Object> helloData() {
            ConnectorSettings current = settings.get();
            Map<String, Object> protocol = new LinkedHashMap<>();
            protocol.put("min", 3);
            protocol.put("max", 3);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("protocol", protocol);
            data.put("game", game.game());
            data.put("platform", game.platform());
            data.put("pluginVersion", game.pluginVersion());
            try {
                ServerInfo info = game.serverInfo();
                if (info.gameVersion() != null) data.put("gameVersion", info.gameVersion());
                data.put("maxPlayers", info.maxPlayers());
            } catch (GameBusyException | RuntimeException booting) {
                // optional fields
            }
            data.put("capabilities", declaredCapabilities());
            data.put("onlineOnly", current.onlineOnly());
            return data;
        }

        @Override
        public void welcomed(WebSocketSession session, Welcome welcome) {
            lastWelcome = welcome;
            activeSession = session;
            game.logInfo("[Crafter] Connected over WebSocket (capabilities " + welcome.capabilities() + ").");
            ScheduledExecutorService timer = scheduler;
            if (timer != null) {
                try {
                    timer.execute(() -> sendSnapshot(session, welcome));
                } catch (RuntimeException shuttingDown) {
                    // stopping
                }
            }
            submitCommandWork(DeliveryService.this::retryHeld);
        }

        @Override
        public void commandPushed(WebSocketSession session, PendingCommand command) {
            submitCommandWork(() -> runPushed(command));
        }

        @Override
        public CompletableFuture<Map<String, Object>> requestReceived(WebSocketSession session, String method,
                                                                      Map<String, Object> data) {
            ExecutorService executor = requestExecutor;
            if (executor == null) return CompletableFuture.failedFuture(new RequestFailedException(RequestFailedException.BUSY, null));
            try {
                return CompletableFuture.supplyAsync(() -> answerRequest(method, data, session.welcome()), executor);
            } catch (RuntimeException shuttingDown) {
                return CompletableFuture.failedFuture(new RequestFailedException(RequestFailedException.BUSY, null));
            }
        }

        @Override
        public void eventReceived(WebSocketSession session, String name, Map<String, Object> data) {
            // connectors.config needs the connectors capability (not declared); settings.updated is reserved
            logDebug("[Crafter] Event " + name + " from Crafter ignored.");
        }

        @Override
        public Map<String, Object> pingData() {
            Map<String, Object> data = new LinkedHashMap<>();
            try {
                data.put("online", game.onlinePlayers().size());
                data.put("maxPlayers", game.serverInfo().maxPlayers());
            } catch (GameBusyException | RuntimeException busy) {
                data.clear(); // optional
            }
            return data;
        }

        @Override
        public void tick(WebSocketSession session) {
            if (!processor.held().isEmpty()) submitCommandWork(DeliveryService.this::retryHeld);
        }

        @Override
        public void logInfo(String message) {
            game.logInfo(message);
        }

        @Override
        public void logWarning(String message) {
            game.logWarning(message);
        }

        @Override
        public void logDebug(String message) {
            DeliveryService.this.logDebug(message);
        }
    }

    // Threads

    private static ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    private static ScheduledExecutorService newScheduler() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, daemon("Crafter-Timer"));
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return executor;
    }

    private void shutdownExecutors() {
        ScheduledExecutorService timer = scheduler;
        ExecutorService commands = commandExecutor;
        ExecutorService requests = requestExecutor;
        scheduler = null;
        commandExecutor = null;
        requestExecutor = null;
        if (timer != null) timer.shutdownNow();
        if (requests != null) requests.shutdownNow();
        if (commands != null) {
            commands.shutdownNow();
            try {
                commands.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
