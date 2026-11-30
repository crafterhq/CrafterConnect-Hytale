package tr.net.crafter.connector.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-process backend for WebSocket protocol 3 (backend docs/architecture/game-connectors.md section 9) on a local
 * port: a minimal RFC 6455 server (upgrade, masked client frames, text / close / ping frames) with the backend's
 * behaviour: token check (4001), hello → welcome, resume acks applied before the replay of unacked commands, pushes in
 * creation order, online-only filtering from player events, ack batches answered with a response, pong, requests in
 * both directions. Shares the command queue and token with {@link FakeCrafterApi}, so HTTP fallback and WebSocket
 * read one queue. Knobs inject refused upgrades, close codes, silence and lost acks.
 */
final class FakeWsBackend implements AutoCloseable {
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    /** A message the fake received, with the connection number (1-based). */
    record Received(int connection, Envelope message) {
    }

    /** One upgraded connection. */
    final class Conn {
        final int number;
        final Socket socket;
        final OutputStream out;
        final String authorization;
        final String query;
        final String userAgent;
        final Set<String> online = ConcurrentHashMap.newKeySet();
        volatile boolean welcomed;
        volatile boolean onlineOnly;
        volatile boolean closed;
        volatile Integer closeCodeReceived;

        Conn(int number, Socket socket, OutputStream out, String authorization, String query, String userAgent) {
            this.number = number;
            this.socket = socket;
            this.out = out;
            this.authorization = authorization;
            this.query = query;
            this.userAgent = userAgent;
        }

        void send(String type, String re, String name, Map<String, Object> data) {
            sendRaw(new Envelope(type, "s" + ids.incrementAndGet(), System.currentTimeMillis(), re, name, data).toJson());
        }

        void sendRaw(String text) {
            writeFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        /** Close frame with {@code code}; the socket is closed after the client answers (or 1 s). */
        void close(int code, String reason) {
            if (closed) return;
            byte[] text = reason.getBytes(StandardCharsets.UTF_8);
            byte[] payload = new byte[2 + text.length];
            payload[0] = (byte) (code >> 8);
            payload[1] = (byte) code;
            System.arraycopy(text, 0, payload, 2, text.length);
            writeFrame(0x8, payload);
            closed = true;
            threads.execute(() -> {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ignored) {
                    // closing anyway
                }
                drop();
            });
        }

        /** TCP close without a close frame (network failure). */
        void drop() {
            closed = true;
            try {
                socket.close();
            } catch (IOException ignored) {
                // already closed
            }
        }

        private void writeFrame(int opcode, byte[] payload) {
            synchronized (out) {
                try {
                    out.write(0x80 | opcode);
                    int length = payload.length;
                    if (length < 126) {
                        out.write(length);
                    } else if (length < 65_536) {
                        out.write(126);
                        out.write(length >> 8);
                        out.write(length & 0xFF);
                    } else {
                        out.write(127);
                        for (int shift = 56; shift >= 0; shift -= 8) out.write((int) (((long) length >> shift) & 0xFF));
                    }
                    out.write(payload);
                    out.flush();
                } catch (IOException gone) {
                    closed = true;
                }
            }
        }
    }

    private final FakeCrafterApi api;
    private final ServerSocket server;
    private final ExecutorService threads = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "FakeWsBackend");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong ids = new AtomicLong();
    private final AtomicInteger connectionCount = new AtomicInteger();
    final List<Conn> connections = new CopyOnWriteArrayList<>();
    final List<Received> received = new CopyOnWriteArrayList<>();
    final Map<String, CompletableFuture<Map<String, Object>>> pendingRequests = new ConcurrentHashMap<>();

    /** The next N connection attempts get HTTP 502 instead of the upgrade (proxy without WebSocket). */
    final AtomicInteger rejectUpgrades = new AtomicInteger();
    /** Close codes sent instead of {@code welcome}, one per hello. */
    final Queue<Integer> closeOnHello = new ConcurrentLinkedQueue<>();
    volatile boolean answerPings = true;
    /** The next {@code ack} drops the connection before it is applied (the ack is lost). */
    volatile boolean dropOnNextAck;
    /** Answer {@code ack} with {@code ok: false}. */
    volatile boolean rejectAcks;
    volatile long heartbeatIntervalMs = 200;
    volatile long heartbeatTimeoutMs = 3000;
    volatile long requestTimeoutMs = 2000;
    volatile String identityType = "hytale";
    private volatile Conn current;

    FakeWsBackend(FakeCrafterApi api) {
        this.api = api;
        try {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
        threads.execute(this::acceptLoop);
    }

    String url() {
        return "ws://127.0.0.1:" + server.getLocalPort() + "/website/plugin/wss?protocol=3";
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException ignored) {
            // best effort
        }
        for (Conn conn : connections) conn.drop();
        threads.shutdownNow();
    }

    /** Connection attempts (including refused upgrades). */
    int attempts() {
        return connectionCount.get();
    }

    /** The last connection that got a welcome. */
    Conn current() {
        return current;
    }

    List<Envelope> messages(String type) {
        List<Envelope> list = new ArrayList<>();
        for (Received item : received) {
            if (item.message().type().equals(type)) list.add(item.message());
        }
        return list;
    }

    List<Envelope> events(String name) {
        List<Envelope> list = new ArrayList<>();
        for (Envelope message : messages("event")) {
            if (name.equals(message.name())) list.add(message);
        }
        return list;
    }

    /** Hello messages in order (one per connection that got that far). */
    List<Envelope> hellos() {
        return messages("hello");
    }

    int welcomedConnections() {
        int count = 0;
        for (Conn conn : connections) if (conn.welcomed) count++;
        return count;
    }

    /** Queues a command and pushes it to the current session (like an order being paid). */
    void enqueueAndPush(String commandId, String command, String player) {
        api.enqueue(commandId, command, player, null, null, player == null ? null : identityType);
        Conn conn = current;
        if (conn != null) push(conn, false);
    }

    /** Pushes a command again with the same id (redelivery while the first one may still run). */
    void pushAgain(String commandId) {
        Conn conn = current;
        if (conn == null) return;
        conn.send("command", null, null, FakeCrafterApi.commandJson(api.get(commandId)));
    }

    /** Backend → connector request on the current session. */
    CompletableFuture<Map<String, Object>> request(String method, Map<String, Object> data) {
        CompletableFuture<Map<String, Object>> result = new CompletableFuture<>();
        Conn conn = current;
        if (conn == null) {
            result.completeExceptionally(new IllegalStateException("no session"));
            return result;
        }
        String id = "s" + ids.incrementAndGet();
        pendingRequests.put(id, result);
        conn.sendRaw(new Envelope("request", id, System.currentTimeMillis(), null, method, data).toJson());
        return result;
    }

    /** Backend ping on the current session. */
    String ping() {
        Conn conn = current;
        String id = "s" + ids.incrementAndGet();
        if (conn != null) conn.sendRaw(new Envelope("ping", id, System.currentTimeMillis(), null, null, new LinkedHashMap<>()).toJson());
        return id;
    }

    // Server side

    private void acceptLoop() {
        while (!server.isClosed()) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException closed) {
                return;
            }
            threads.execute(() -> serve(socket));
        }
    }

    private void serve(Socket socket) {
        int number = connectionCount.incrementAndGet();
        try (socket) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String head = readHead(in);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String target = lines[0].split(" ")[1];
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) headers.put(lines[i].substring(0, colon).strip().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).strip());
            }
            if (rejectUpgrades.get() > 0 && rejectUpgrades.getAndDecrement() > 0) {
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                return;
            }
            String key = headers.get("sec-websocket-key");
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                    + accept(key) + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            int query = target.indexOf('?');
            Conn conn = new Conn(number, socket, out, headers.get("authorization"),
                    query < 0 ? "" : target.substring(query + 1), headers.get("user-agent"));
            connections.add(conn);
            String token = api.validToken;
            if (token == null || !("Bearer " + token).equals(conn.authorization)) {
                Map<String, Object> error = new LinkedHashMap<>();
                error.put("code", "server_token_invalid");
                error.put("message", "Server token is invalid");
                conn.send("error", null, null, error);
                conn.close(4001, "server_token_invalid");
            }
            readFrames(conn, in);
        } catch (IOException | RuntimeException gone) {
            // connection ended
        }
    }

    private void readFrames(Conn conn, InputStream in) throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        while (true) {
            int b0 = in.read();
            if (b0 < 0) return;
            int b1 = in.read();
            if (b1 < 0) return;
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            long length = b1 & 0x7F;
            if (length == 126) {
                length = ((long) in.read() << 8) | in.read();
            } else if (length == 127) {
                length = 0;
                for (int i = 0; i < 8; i++) length = (length << 8) | in.read();
            }
            byte[] mask = (b1 & 0x80) != 0 ? in.readNBytes(4) : null;
            byte[] payload = in.readNBytes((int) length);
            if (mask != null) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
            }
            switch (opcode) {
                case 0x0, 0x1 -> {
                    message.write(payload);
                    if (fin) {
                        String text = message.toString(StandardCharsets.UTF_8);
                        message.reset();
                        handle(conn, text);
                    }
                }
                case 0x8 -> {
                    if (payload.length >= 2) conn.closeCodeReceived = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
                    if (!conn.closed) {
                        conn.writeFrame(0x8, payload.length >= 2 ? new byte[] {payload[0], payload[1]} : new byte[0]);
                    }
                    conn.drop();
                    return;
                }
                case 0x9 -> conn.writeFrame(0xA, payload);
                default -> {
                    // pong / binary: ignored
                }
            }
        }
    }

    private void handle(Conn conn, String text) {
        Envelope message = Envelope.parse(text);
        received.add(new Received(conn.number, message));
        if (conn.closed) return;
        switch (message.type()) {
            case "hello" -> hello(conn, message);
            case "ping" -> {
                if (answerPings) conn.send("pong", message.id(), null, new LinkedHashMap<>());
            }
            case "ack" -> {
                if (dropOnNextAck) {
                    dropOnNextAck = false;
                    received.remove(received.size() - 1); // never arrived as far as the backend knows
                    conn.drop();
                    return;
                }
                Map<String, Object> body = new LinkedHashMap<>();
                if (rejectAcks) {
                    body.put("ok", false);
                    body.put("error", Map.of("code", "failed", "message", "rejected"));
                    conn.send("response", message.id(), null, body);
                    return;
                }
                int accepted = api.applyAcks(message.data());
                body.put("ok", true);
                body.put("result", Map.of("accepted", accepted));
                conn.send("response", message.id(), null, body);
            }
            case "event" -> playerEvent(conn, message);
            case "response" -> {
                CompletableFuture<Map<String, Object>> pending = pendingRequests.remove(message.re());
                if (pending != null) pending.complete(message.data());
            }
            case "request" -> {
                Map<String, Object> body = new LinkedHashMap<>();
                if ("config.get".equals(message.name())) {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("websiteId", "web_1");
                    result.put("serverId", "srv_1");
                    result.put("game", "hytale");
                    result.put("identityType", identityType);
                    result.put("settings", Map.of("allowedCommandPrefixes", List.of()));
                    body.put("ok", true);
                    body.put("result", result);
                } else {
                    body.put("ok", false);
                    body.put("error", Map.of("code", "unknown_method", "message", message.name() + " is not supported"));
                }
                conn.send("response", message.id(), null, body);
            }
            default -> {
                // pong and anything else
            }
        }
    }

    private void hello(Conn conn, Envelope message) {
        Map<String, Object> data = message.data();
        Map<String, Object> resume = Json.object(data, "resume");
        if (resume != null) api.applyAcks(resume);
        Integer closeCode = closeOnHello.poll();
        if (closeCode != null) {
            conn.close(closeCode, "test");
            return;
        }
        conn.onlineOnly = Boolean.TRUE.equals(Json.bool(data, "onlineOnly"));
        List<Object> requested = Json.array(data, "capabilities");
        Set<String> known = Set.of("players", "player_online", "server_status", "console", "player_stats", "connectors", "store");
        List<Object> accepted = new ArrayList<>();
        Set<Object> seen = new HashSet<>();
        for (Object capability : requested == null ? List.of() : requested) {
            if (known.contains(capability) && seen.add(capability)) accepted.add(capability);
        }
        Map<String, Object> heartbeat = new LinkedHashMap<>();
        heartbeat.put("intervalMs", heartbeatIntervalMs);
        heartbeat.put("timeoutMs", heartbeatTimeoutMs);
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("maxMessageBytes", 65_536);
        limits.put("maxBatch", 100);
        limits.put("maxInflightCommands", 100);
        limits.put("ratePerSecond", 20);
        limits.put("burst", 60);
        limits.put("requestTimeoutMs", requestTimeoutMs);
        Map<String, Object> welcome = new LinkedHashMap<>();
        welcome.put("protocol", 3);
        welcome.put("sessionId", "ws_" + conn.number);
        welcome.put("websiteId", "web_1");
        welcome.put("serverId", "srv_1");
        welcome.put("game", "hytale");
        welcome.put("identityType", identityType);
        welcome.put("capabilities", accepted);
        welcome.put("heartbeat", heartbeat);
        welcome.put("limits", limits);
        welcome.put("settings", Map.of("allowedCommandPrefixes", List.of()));
        conn.send("welcome", message.id(), null, welcome);
        conn.welcomed = true;
        current = conn;
        push(conn, true);
    }

    private void playerEvent(Conn conn, Envelope message) {
        Map<String, Object> data = message.data();
        switch (message.name() == null ? "" : message.name()) {
            case "player.join" -> {
                String value = Json.string(Json.object(data, "identity"), "value");
                if (value != null) conn.online.add(value);
            }
            case "player.quit" -> {
                String value = Json.string(Json.object(data, "identity"), "value");
                if (value != null) conn.online.remove(value);
            }
            case "players.snapshot" -> {
                conn.online.clear();
                List<Object> players = Json.array(data, "players");
                for (Object item : players == null ? List.of() : players) {
                    if (!(item instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> player = (Map<String, Object>) item;
                    String value = Json.string(Json.object(player, "identity"), "value");
                    if (value != null) conn.online.add(value);
                }
            }
            default -> {
                return;
            }
        }
        push(conn, false);
    }

    /** Resume (replay unacked, then pending) or push pending; online-only sessions get only online players' commands. */
    private void push(Conn conn, boolean replay) {
        if (!conn.welcomed || conn.closed) return;
        Set<String> filter = conn.onlineOnly ? Set.copyOf(conn.online) : null;
        for (Map<String, Object> command : api.claimForPush(filter, replay)) {
            conn.send("command", null, null, command);
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while (matched < 4) {
            int b = in.read();
            if (b < 0) return null;
            head.write(b);
            matched = b == end[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
            if (head.size() > 16_384) return null;
        }
        String text = head.toString(StandardCharsets.ISO_8859_1);
        return text.substring(0, text.length() - 4);
    }

    private static String accept(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
