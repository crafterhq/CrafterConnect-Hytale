package tr.net.crafter.connector.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-memory Crafter API on a local port speaking the plugin protocol v2 (backend docs/architecture/game-connectors.md
 * section 4): connect with a link code, bearer token auth, atomic claiming with an ack timeout, players= filtering,
 * idempotent acks, final nacks, events. Failures can be injected per path. Java twin of the C# FakeCrafterApi.
 */
final class FakeCrafterApi implements AutoCloseable {
    static final String ISSUED_TOKEN = "cct_FAKE0001_secret_part_never_logged";

    enum State { PENDING, CLAIMED, EXECUTED, FAILED }

    static final class FakeCommand {
        String commandId;
        String command;
        String player;
        String identityType;
        Boolean requireOnline;
        Object connector;
        State state = State.PENDING;
        int attempts;
        String nackReason;
    }

    /** A request the fake API received. */
    record RecordedRequest(String method, String path, String rawQuery, String authorization, String userAgent,
                           String contentType, String body) {
        Map<String, Object> json() {
            return body == null || body.isEmpty() ? null : Json.parseObject(body);
        }

        /** Decoded query value, or null when the parameter is absent. */
        String queryValue(String name) {
            if (rawQuery == null) return null;
            for (String part : rawQuery.split("&")) {
                if (part.isEmpty()) continue;
                int eq = part.indexOf('=');
                String key = eq < 0 ? part : part.substring(0, eq);
                if (key.equals(name)) {
                    return eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
                }
            }
            return null;
        }
    }

    record LoggedAck(String commandId, String status) {
    }

    record LoggedNack(String commandId, String reason) {
    }

    record LoggedEvent(String event, Map<String, Object> data) {
    }

    private interface Injected {
        void respond(HttpExchange exchange) throws IOException;
    }

    private final Object lock = new Object();
    private final HttpServer server;
    private final ExecutorService executor = Executors.newFixedThreadPool(4);
    private final Map<String, Queue<Injected>> injected = new HashMap<>();

    /** The token the API accepts; null = every token is rejected with 401. */
    volatile String validToken = ISSUED_TOKEN;
    final Set<String> validCodes = new HashSet<>(Set.of("K7QM-4XPD"));
    final Set<String> expiredCodes = new HashSet<>();
    final List<FakeCommand> commands = new ArrayList<>();
    final List<RecordedRequest> requests = new ArrayList<>();
    final List<LoggedAck> ackLog = new ArrayList<>();
    final List<LoggedNack> nackLog = new ArrayList<>();
    final List<LoggedEvent> events = new ArrayList<>();

    FakeCrafterApi() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    FakeCommand enqueue(String commandId, String command) {
        return enqueue(commandId, command, null, null, null, "steam64");
    }

    FakeCommand enqueue(String commandId, String command, String player) {
        return enqueue(commandId, command, player, null, null, "steam64");
    }

    FakeCommand enqueue(String commandId, String command, String player, Boolean requireOnline, Object connector,
                        String identityType) {
        FakeCommand item = new FakeCommand();
        item.commandId = commandId;
        item.command = command;
        item.player = player;
        item.identityType = player == null ? null : identityType;
        item.requireOnline = requireOnline;
        item.connector = connector;
        synchronized (lock) {
            commands.add(item);
        }
        return item;
    }

    FakeCommand get(String commandId) {
        synchronized (lock) {
            return commands.stream().filter(c -> c.commandId.equals(commandId)).findFirst().orElseThrow();
        }
    }

    State state(String commandId) {
        synchronized (lock) {
            return get(commandId).state;
        }
    }

    void setState(String commandId, State state) {
        synchronized (lock) {
            get(commandId).state = state;
        }
    }

    int attempts(String commandId) {
        synchronized (lock) {
            return get(commandId).attempts;
        }
    }

    /** Simulates the 60 s ack timeout: claimed commands go back to the queue with the same id. */
    void expireClaims() {
        synchronized (lock) {
            for (FakeCommand command : commands) {
                if (command.state == State.CLAIMED) {
                    command.state = command.attempts >= 5 ? State.FAILED : State.PENDING;
                }
            }
        }
    }

    /** The next request to {@code path} gets this response instead of the normal one. */
    void inject(String path, int status, String body) {
        enqueueInjection(path, exchange -> respond(exchange, status, body));
    }

    void inject(String path, int status) {
        inject(path, status, null);
    }

    /** The next request to {@code path} fails at the network level (connection closed without a response). */
    void injectNetworkError(String path) {
        injectNetworkErrors(path, 1);
    }

    /**
     * The next {@code count} requests to {@code path} fail at the network level. HttpClient retries an idempotent GET
     * on a closed connection by itself, so GET tests need more than one.
     */
    void injectNetworkErrors(String path, int count) {
        for (int i = 0; i < count; i++) enqueueInjection(path, HttpExchange::close);
    }

    private void enqueueInjection(String path, Injected response) {
        synchronized (lock) {
            injected.computeIfAbsent(path, p -> new ArrayDeque<>()).add(response);
        }
    }

    List<String> eventNames() {
        synchronized (lock) {
            return events.stream().map(LoggedEvent::event).toList();
        }
    }

    List<LoggedEvent> events() {
        synchronized (lock) {
            return List.copyOf(events);
        }
    }

    List<LoggedAck> ackLog() {
        synchronized (lock) {
            return List.copyOf(ackLog);
        }
    }

    List<LoggedNack> nackLog() {
        synchronized (lock) {
            return List.copyOf(nackLog);
        }
    }

    int requestCount() {
        synchronized (lock) {
            return requests.size();
        }
    }

    List<RecordedRequest> requests() {
        synchronized (lock) {
            return List.copyOf(requests);
        }
    }

    /** Request paths in the order they arrived. */
    List<String> paths() {
        synchronized (lock) {
            return requests.stream().map(RecordedRequest::path).toList();
        }
    }

    List<RecordedRequest> requestsTo(String path) {
        synchronized (lock) {
            return requests.stream().filter(r -> r.path().equals(path)).toList();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType != null && contentType.contains(";")) contentType = contentType.substring(0, contentType.indexOf(';')).strip();
            RecordedRequest recorded = new RecordedRequest(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(),
                    exchange.getRequestURI().getRawQuery(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("User-Agent"),
                    contentType,
                    body.isEmpty() ? null : body);
            Injected injection = null;
            synchronized (lock) {
                requests.add(recorded);
                Queue<Injected> queue = injected.get(recorded.path());
                if (queue != null) injection = queue.poll();
            }
            if (injection != null) {
                injection.respond(exchange);
                return;
            }
            switch (recorded.method() + " " + recorded.path()) {
                case "POST /plugin/v2/connect" -> connect(exchange, recorded);
                case "GET /plugin/v2/commands" -> {
                    if (authorized(exchange, recorded)) poll(exchange, recorded);
                }
                case "POST /plugin/v2/acks" -> {
                    if (authorized(exchange, recorded)) acks(exchange, recorded);
                }
                case "POST /plugin/v2/events" -> {
                    if (authorized(exchange, recorded)) eventsEndpoint(exchange, recorded);
                }
                case "POST /plugin/v2/hytale/link-codes" -> {
                    if (authorized(exchange, recorded)) linkCode(exchange, recorded);
                }
                case "POST /plugin/v2/hytale/link-codes/claim" -> {
                    if (authorized(exchange, recorded)) claimLinkCode(exchange, recorded);
                }
                default -> respond(exchange, 404, error("not_found"));
            }
        } catch (RuntimeException error) {
            respond(exchange, 500, error("fake_failed: " + error));
        }
    }

    private boolean authorized(HttpExchange exchange, RecordedRequest request) throws IOException {
        String token = validToken;
        if (token != null && ("Bearer " + token).equals(request.authorization())) return true;
        respond(exchange, 401, error("server_token_invalid"));
        return false;
    }

    private void connect(HttpExchange exchange, RecordedRequest request) throws IOException {
        Map<String, Object> body = request.json();
        String code = Json.string(body, "code");
        if (code == null) code = "";
        Integer protocol = Json.integer(body, "protocol");
        if (protocol == null || protocol < 2 || protocol > 3) {
            respond(exchange, 426, error("plugin_protocol_unsupported"));
            return;
        }
        synchronized (lock) {
            if (expiredCodes.contains(code)) {
                respond(exchange, 410, error("link_code_expired"));
                return;
            }
            if (!validCodes.contains(code)) {
                respond(exchange, 400, error("link_code_invalid"));
                return;
            }
            validCodes.remove(code); // single use
            validToken = ISSUED_TOKEN; // from now on only the issued token is accepted
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("websiteId", "web_1");
        response.put("serverId", "srv_1");
        response.put("serverToken", ISSUED_TOKEN);
        response.put("identityType", "hytale");
        response.put("wsUrl", "wss://api.test.crafter.local/website/plugin/wss?protocol=3");
        response.put("pollUrl", baseUrl() + "/plugin/v2/commands");
        response.put("store", Map.of("name", "Example Store"));
        respond(exchange, 200, Json.write(response));
    }

    private void poll(HttpExchange exchange, RecordedRequest request) throws IOException {
        int limit = 50;
        try {
            String raw = request.queryValue("limit");
            if (raw != null) limit = Math.max(1, Math.min(100, Integer.parseInt(raw)));
        } catch (NumberFormatException ignored) {
            // default
        }
        String players = request.queryValue("players");
        Set<String> filter = null;
        if (players != null) {
            filter = new HashSet<>();
            for (String id : players.split(",")) if (!id.isEmpty()) filter.add(id);
        }
        List<Object> handedOut = new ArrayList<>();
        synchronized (lock) {
            for (FakeCommand command : commands) {
                if (handedOut.size() >= limit) break;
                if (command.state != State.PENDING) continue;
                if (filter != null && command.player != null && !filter.contains(command.player)) continue;
                command.state = State.CLAIMED;
                command.attempts++;
                handedOut.add(commandJson(command));
            }
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("commands", handedOut);
        response.put("nextPollMs", 0);
        respond(exchange, 200, Json.write(response));
    }

    private void acks(HttpExchange exchange, RecordedRequest request) throws IOException {
        int accepted = applyAcks(request.json());
        respond(exchange, 200, Json.write(Map.of("accepted", accepted)));
    }

    /** Applies an ack body (HTTP acks, WebSocket ack message, hello.resume); returns the accepted count. */
    int applyAcks(Map<String, Object> body) {
        int accepted = 0;
        synchronized (lock) {
            List<Object> acks = Json.array(body, "acks");
            for (Object item : acks == null ? List.of() : acks) {
                @SuppressWarnings("unchecked")
                Map<String, Object> ack = (Map<String, Object>) item;
                String id = Json.string(ack, "commandId");
                String status = Json.string(ack, "status");
                ackLog.add(new LoggedAck(id, status));
                for (FakeCommand command : commands) {
                    // Idempotent: a repeated ack is harmless; a failed command stays failed
                    if (command.commandId.equals(id) && command.state != State.FAILED && "executed".equals(status)) {
                        command.state = State.EXECUTED;
                    }
                }
                accepted++;
            }
            List<Object> nacks = Json.array(body, "nacks");
            for (Object item : nacks == null ? List.of() : nacks) {
                @SuppressWarnings("unchecked")
                Map<String, Object> nack = (Map<String, Object>) item;
                String id = Json.string(nack, "commandId");
                String reason = Json.string(nack, "reason");
                nackLog.add(new LoggedNack(id, reason));
                for (FakeCommand command : commands) {
                    if (command.commandId.equals(id) && command.state != State.EXECUTED) {
                        command.state = State.FAILED;
                        command.nackReason = reason;
                    }
                }
                accepted++;
            }
        }
        return accepted;
    }

    static Map<String, Object> commandJson(FakeCommand command) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("commandId", command.commandId);
        item.put("command", command.command);
        item.put("player", command.player);
        if (command.player == null) {
            item.put("identity", null);
        } else {
            Map<String, Object> identity = new LinkedHashMap<>();
            identity.put("type", command.identityType);
            identity.put("value", command.player);
            item.put("identity", identity);
        }
        if (command.requireOnline != null) item.put("requireOnline", command.requireOnline);
        if (command.connector != null) item.put("connector", command.connector);
        return item;
    }

    /**
     * Claims commands for a WebSocket push (section 9.4/9.5): with {@code replay}, first every claimed (sent, unacked)
     * command, then pending ones. {@code online} null = every player; otherwise only commands for those identities
     * plus player-less ones.
     */
    List<Map<String, Object>> claimForPush(Set<String> online, boolean replay) {
        List<Map<String, Object>> pushed = new ArrayList<>();
        synchronized (lock) {
            if (replay) {
                for (FakeCommand command : commands) {
                    if (command.state != State.CLAIMED) continue;
                    command.attempts++;
                    pushed.add(commandJson(command));
                }
            }
            for (FakeCommand command : commands) {
                if (command.state != State.PENDING) continue;
                if (online != null && command.player != null && !online.contains(command.player)) continue;
                command.state = State.CLAIMED;
                command.attempts++;
                pushed.add(commandJson(command));
            }
        }
        return pushed;
    }

    // Account linking (#674)

    static final String LINK_CODE = "K7QM4X";
    static final String WEB_CODE = "WEB234";
    /** The next link-code request answers already_linked. */
    volatile boolean playerAlreadyLinked;

    private void linkCode(HttpExchange exchange, RecordedRequest request) throws IOException {
        Map<String, Object> body = request.json();
        String uuid = Json.string(body, "uuid");
        String username = Json.string(body, "username");
        if (uuid == null || uuid.isEmpty() || username == null || username.isEmpty()) {
            respond(exchange, 400, error("hytale_player_invalid"));
            return;
        }
        Map<String, Object> response = new LinkedHashMap<>();
        if (playerAlreadyLinked) {
            response.put("status", "already_linked");
            response.put("code", null);
        } else {
            response.put("status", "code_issued");
            response.put("code", LINK_CODE);
            response.put("expiresAt", "2026-12-01T12:10:00.000Z");
            response.put("expiresInSeconds", 600);
        }
        respond(exchange, 200, Json.write(response));
    }

    private void claimLinkCode(HttpExchange exchange, RecordedRequest request) throws IOException {
        Map<String, Object> body = request.json();
        String code = Json.string(body, "code");
        if (code == null || !WEB_CODE.equals(code.toUpperCase().replace("-", "").replace(" ", ""))) {
            respond(exchange, 400, error("hytale_link_code_invalid"));
            return;
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "linked");
        response.put("storeUsername", "example");
        respond(exchange, 200, Json.write(response));
    }

    private void eventsEndpoint(HttpExchange exchange, RecordedRequest request) throws IOException {
        List<Object> list = Json.array(request.json(), "events");
        if (list == null) list = List.of();
        if (list.size() > 50) {
            respond(exchange, 400, error("validation_error"));
            return;
        }
        synchronized (lock) {
            for (Object item : list) {
                @SuppressWarnings("unchecked")
                Map<String, Object> event = (Map<String, Object>) item;
                events.add(new LoggedEvent(Json.string(event, "event"), Json.object(event, "data")));
            }
        }
        respond(exchange, 200, Json.write(Map.of("accepted", list.size())));
    }

    private static String error(String type) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", type);
        body.put("message", type);
        return Json.write(body);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            if (bytes.length > 0) out.write(bytes);
        }
    }

    static List<String> split(String value) {
        return Arrays.asList(value.split(",", -1));
    }
}
