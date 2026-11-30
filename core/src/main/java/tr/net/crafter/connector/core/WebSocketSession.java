package tr.net.crafter.connector.core;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One protocol 3 WebSocket session (backend docs/architecture/game-connectors.md section 9): {@code hello} with the
 * outbox as {@code resume}, {@code welcome}, {@code ping} / {@code pong} and the dead-socket timer, batched {@code ack}
 * messages that leave the outbox only on {@code response.ok}, requests in both directions, and the outbound rate limit.
 * Game work never runs on the socket thread: commands, requests and events go to the {@link Host}, which hands them to
 * its own executors. Never logs the token or the request headers.
 */
final class WebSocketSession implements WebSocket.Listener {
    /** Inbound messages larger than this are dropped (the backend never sends anything near it). */
    static final int MAX_INBOUND_CHARS = 1 << 20;
    /** Requests outstanding per direction (section 9.9). */
    static final int MAX_PENDING_REQUESTS = 16;

    /** What the session needs from the connector. Called from socket and timer threads: hand game work off. */
    interface Host {
        /** {@code hello.data} without {@code resume}. */
        Map<String, Object> helloData();

        /** {@code welcome} arrived and the resume acks are confirmed. */
        void welcomed(WebSocketSession session, Welcome welcome);

        void commandPushed(WebSocketSession session, PendingCommand command);

        /** Backend → connector request; the result (or a {@link RequestFailedException}) becomes the response. */
        CompletableFuture<Map<String, Object>> requestReceived(WebSocketSession session, String method, Map<String, Object> data);

        void eventReceived(WebSocketSession session, String name, Map<String, Object> data);

        /** {@code ping.data}: {@code online}, {@code maxPlayers}. */
        Map<String, Object> pingData();

        /** Every heartbeat interval after {@code welcome}, on the timer thread. */
        void tick(WebSocketSession session);

        void logInfo(String message);

        void logWarning(String message);

        void logDebug(String message);
    }

    /**
     * How the session ended.
     *
     * @param code         close code from the backend, or {@link ReconnectPolicy#ABNORMAL} for network failures,
     *                     timeouts and refused upgrades
     * @param welcomed     whether it reached {@code welcome}
     * @param uptimeMillis time since {@code welcome} (0 without one)
     */
    record End(int code, String reason, boolean welcomed, long uptimeMillis) {
    }

    private final Host host;
    private final HttpClient http;
    private final URI uri;
    private final String token;
    private final String userAgent;
    private final AckOutbox outbox;
    private final ScheduledExecutorService scheduler;
    private final Timings timings;

    private final CompletableFuture<End> ended = new CompletableFuture<>();
    private final CompletableFuture<Welcome> welcomedFuture = new CompletableFuture<>();
    private final AtomicLong ids = new AtomicLong();
    private final Map<String, AckOutbox.Batch> ackBatches = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Map<String, Object>>> pendingRequests = new ConcurrentHashMap<>();
    private final AtomicInteger inboundRequests = new AtomicInteger();
    private final List<ScheduledFuture<?>> timers = new CopyOnWriteArrayList<>();
    private final AtomicBoolean flushScheduled = new AtomicBoolean();
    private final Object stateLock = new Object();
    private final Object sendLock = new Object();
    /** Only touched by listener callbacks, which the WebSocket calls one at a time. */
    private final StringBuilder inbound = new StringBuilder();
    private boolean discarding;

    private CompletableFuture<?> sendChain = CompletableFuture.completedFuture(null);
    private double tokens = -1;
    private long tokensAt;
    private AckOutbox.Batch resumeBatch;
    private volatile WebSocket socket;
    private volatile Welcome welcome = Welcome.defaults();
    private volatile boolean welcomed;
    private volatile long welcomedAtNanos;
    private volatile long lastInboundNanos = System.nanoTime();

    WebSocketSession(Host host, HttpClient http, URI uri, String token, String userAgent, AckOutbox outbox,
                     ScheduledExecutorService scheduler, Timings timings) {
        this.host = host;
        this.http = http;
        this.uri = uri;
        this.token = token;
        this.userAgent = userAgent;
        this.outbox = outbox;
        this.scheduler = scheduler;
        this.timings = timings;
    }

    /** Connects and says hello; the future completes once, when the session is over. */
    CompletableFuture<End> open() {
        CompletableFuture<WebSocket> connecting;
        try {
            connecting = http.newWebSocketBuilder()
                    .connectTimeout(timings.connectTimeout)
                    .header("Authorization", "Bearer " + token)
                    .header("User-Agent", userAgent)
                    .buildAsync(uri, this);
        } catch (RuntimeException invalid) {
            end(ReconnectPolicy.ABNORMAL, "connect failed (" + invalid.getClass().getSimpleName() + ")", true);
            return ended;
        }
        connecting
                .orTimeout(timings.connectTimeout.toMillis() + 2000, TimeUnit.MILLISECONDS)
                .whenComplete((ws, error) -> {
                    if (error != null) {
                        end(ReconnectPolicy.ABNORMAL, "connect failed (" + describe(error) + ")", true);
                        return;
                    }
                    socket = ws;
                    if (ended.isDone()) {
                        ws.abort();
                        return;
                    }
                    sendHello();
                    timers.add(scheduler.schedule(() -> {
                        if (!welcomed) end(ReconnectPolicy.ABNORMAL, "no welcome in time", true);
                    }, timings.welcomeTimeout.toMillis(), TimeUnit.MILLISECONDS));
                });
        return ended;
    }

    CompletableFuture<End> ended() {
        return ended;
    }

    /** Completes with the {@code welcome}, or exceptionally when the session ends without one. */
    CompletableFuture<Welcome> welcomed() {
        return welcomedFuture;
    }

    boolean isWelcomed() {
        return welcomed && !ended.isDone();
    }

    Welcome welcome() {
        return welcome;
    }

    /** Closes the session normally (shutdown or switch); the end code is 1000. */
    void close() {
        WebSocket ws = socket;
        end(ReconnectPolicy.NORMAL, "closed by the connector", false);
        if (ws == null) return;
        try {
            ws.sendClose(ReconnectPolicy.NORMAL, "")
                    .orTimeout(1, TimeUnit.SECONDS)
                    .whenComplete((ignored, error) -> ws.abort());
        } catch (RuntimeException alreadyClosed) {
            ws.abort();
        }
    }

    /** Drops the connection without a close handshake (dead socket). */
    void abort(String reason) {
        end(ReconnectPolicy.ABNORMAL, reason, true);
    }

    // Sending

    private String nextId() {
        return "c" + ids.incrementAndGet();
    }

    private void sendHello() {
        Map<String, Object> data = new LinkedHashMap<>(host.helloData());
        AckOutbox.Batch batch = outbox.take(Welcome.DEFAULT_MAX_BATCH, Welcome.DEFAULT_MAX_BATCH);
        synchronized (stateLock) {
            resumeBatch = batch;
        }
        data.put("resume", ackBody(batch));
        if (!send(Envelope.of("hello", nextId(), null, null, data))) {
            end(ReconnectPolicy.ABNORMAL, "hello could not be sent", true);
        }
    }

    private static Map<String, Object> ackBody(AckOutbox.Batch batch) {
        List<Object> acks = new ArrayList<>();
        for (Ack ack : batch.acks()) acks.add(ack.toJson());
        List<Object> nacks = new ArrayList<>();
        for (Nack nack : batch.nacks()) nacks.add(nack.toJson());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("acks", acks);
        body.put("nacks", nacks);
        return body;
    }

    /** Sends an event (after {@code welcome}); false when it was not sent. */
    boolean sendEvent(String name, Map<String, Object> data) {
        return send(Envelope.of("event", nextId(), null, name, data));
    }

    /**
     * Queues one message. Only {@code hello} goes out before {@code welcome}. Messages above the backend's size limit
     * are not sent. Sends are serialized (one outstanding send at a time) and paced by the welcome's rate limit.
     */
    boolean send(Envelope message) {
        if (ended.isDone()) return false;
        if (!welcomed && !"hello".equals(message.type())) return false;
        WebSocket ws = socket;
        if (ws == null) return false;
        String json = message.toJson();
        int bytes = json.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > welcome.maxMessageBytes()) {
            host.logWarning("[Crafter] A " + message.type() + " message is too big (" + bytes + " bytes); not sent.");
            return false;
        }
        synchronized (sendLock) {
            final long notBefore = System.nanoTime() + reserveSendSlot();
            sendChain = sendChain
                    .handle((ignored, previousError) -> null)
                    .thenCompose(ignored -> {
                        long waitNanos = notBefore - System.nanoTime();
                        if (waitNanos <= 0) return ws.sendText(json, true);
                        return CompletableFuture.runAsync(() -> {
                                }, CompletableFuture.delayedExecutor(waitNanos, TimeUnit.NANOSECONDS))
                                .thenCompose(nothing -> ws.sendText(json, true));
                    })
                    .whenComplete((ignored, error) -> {
                        if (error != null) end(ReconnectPolicy.ABNORMAL, "send failed (" + describe(error) + ")", true);
                    });
        }
        return true;
    }

    /** Token bucket (rate per second, burst) from {@code welcome}: nanoseconds this message has to wait. */
    private long reserveSendSlot() {
        double rate = Math.max(1, welcome.ratePerSecond());
        double burst = Math.max(1, welcome.burst());
        long now = System.nanoTime();
        if (tokens < -0.5 && tokensAt == 0) {
            tokens = burst;
        } else {
            tokens = Math.min(burst, tokens + (now - tokensAt) / 1e9 * rate);
        }
        tokensAt = now;
        tokens -= 1;
        if (tokens >= 0) return 0;
        return (long) Math.ceil(-tokens / rate * 1e9);
    }

    // Acks

    /** Sends the outbox in {@code ack} batches after {@code delayMillis} (acks ready within the window go together). */
    void scheduleFlush(long delayMillis) {
        if (!isWelcomed()) return;
        if (!flushScheduled.compareAndSet(false, true)) return;
        try {
            scheduler.schedule(() -> {
                flushScheduled.set(false);
                flushAcks();
            }, Math.max(0, delayMillis), TimeUnit.MILLISECONDS);
        } catch (RuntimeException shuttingDown) {
            flushScheduled.set(false);
        }
    }

    private void flushAcks() {
        while (isWelcomed()) {
            int max = welcome.maxBatch();
            AckOutbox.Batch batch = outbox.take(max, max);
            if (batch.isEmpty()) return;
            String id = nextId();
            ackBatches.put(id, batch);
            if (!send(Envelope.of("ack", id, null, null, ackBody(batch)))) {
                ackBatches.remove(id);
                outbox.release(batch);
                return;
            }
        }
    }

    // Requests

    /** Connector → backend request (section 9.9); fails with {@link RequestFailedException}. */
    CompletableFuture<Map<String, Object>> request(String method, Map<String, Object> data) {
        CompletableFuture<Map<String, Object>> result = new CompletableFuture<>();
        if (!isWelcomed()) {
            result.completeExceptionally(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
            return result;
        }
        if (pendingRequests.size() >= MAX_PENDING_REQUESTS) {
            result.completeExceptionally(new RequestFailedException(RequestFailedException.BUSY, null));
            return result;
        }
        String id = nextId();
        pendingRequests.put(id, result);
        if (!send(Envelope.of("request", id, null, method, data == null ? new LinkedHashMap<>() : data))) {
            pendingRequests.remove(id);
            result.completeExceptionally(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
            return result;
        }
        try {
            scheduler.schedule(() -> {
                if (pendingRequests.remove(id, result)) {
                    result.completeExceptionally(new RequestFailedException(RequestFailedException.TIMEOUT, null));
                }
            }, welcome.requestTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (RuntimeException shuttingDown) {
            pendingRequests.remove(id);
            result.completeExceptionally(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
        }
        return result;
    }

    private void answer(Envelope request) {
        if (inboundRequests.incrementAndGet() > MAX_PENDING_REQUESTS) {
            inboundRequests.decrementAndGet();
            respondError(request.id(), RequestFailedException.BUSY, "Too many requests");
            return;
        }
        CompletableFuture<Map<String, Object>> result;
        try {
            result = host.requestReceived(this, request.name(), request.data());
        } catch (RuntimeException error) {
            result = CompletableFuture.failedFuture(error);
        }
        AtomicBoolean answered = new AtomicBoolean();
        result.orTimeout(welcome.requestTimeoutMs(), TimeUnit.MILLISECONDS).whenComplete((value, error) -> {
            if (!answered.compareAndSet(false, true)) return;
            inboundRequests.decrementAndGet();
            if (error == null) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("ok", true);
                body.put("result", value == null ? new LinkedHashMap<>() : value);
                send(Envelope.of("response", nextId(), request.id(), null, body));
                return;
            }
            Throwable cause = unwrap(error);
            if (cause instanceof RequestFailedException failed) {
                respondError(request.id(), failed.code(), null);
            } else if (cause instanceof TimeoutException) {
                respondError(request.id(), RequestFailedException.TIMEOUT, null);
            } else {
                respondError(request.id(), "failed", cause.getClass().getSimpleName());
            }
        });
    }

    private void respondError(String re, String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message == null ? code : message);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", false);
        body.put("error", error);
        send(Envelope.of("response", nextId(), re, null, body));
    }

    // Heartbeat

    private void startHeartbeat(Welcome current) {
        long interval = current.heartbeatIntervalMs();
        long check = Math.max(20, Math.min(1000, current.heartbeatTimeoutMs() / 10));
        try {
            timers.add(scheduler.scheduleAtFixedRate(this::heartbeat, interval, interval, TimeUnit.MILLISECONDS));
            timers.add(scheduler.scheduleAtFixedRate(this::checkAlive, check, check, TimeUnit.MILLISECONDS));
        } catch (RuntimeException shuttingDown) {
            end(ReconnectPolicy.ABNORMAL, "timer unavailable", true);
        }
    }

    private void heartbeat() {
        if (!isWelcomed()) return;
        Map<String, Object> data;
        try {
            data = host.pingData();
        } catch (RuntimeException error) {
            data = new LinkedHashMap<>();
        }
        send(Envelope.of("ping", nextId(), null, null, data));
        try {
            host.tick(this);
        } catch (RuntimeException error) {
            host.logDebug("[Crafter] Tick failed: " + error.getClass().getSimpleName());
        }
        if (outbox.hasUnsent()) scheduleFlush(0);
    }

    private void checkAlive() {
        long silentMs = (System.nanoTime() - lastInboundNanos) / 1_000_000;
        if (silentMs > welcome.heartbeatTimeoutMs()) {
            host.logWarning("[Crafter] Nothing received from Crafter for " + (silentMs / 1000) + "s; reconnecting.");
            end(ReconnectPolicy.ABNORMAL, "heartbeat timeout", true);
        }
    }

    // Listener

    @Override
    public void onOpen(WebSocket webSocket) {
        socket = webSocket;
        lastInboundNanos = System.nanoTime();
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        lastInboundNanos = System.nanoTime();
        if (!discarding) {
            inbound.append(data);
            if (inbound.length() > MAX_INBOUND_CHARS) {
                inbound.setLength(0);
                discarding = true;
                host.logWarning("[Crafter] Dropped an oversized message from Crafter.");
            }
        }
        if (last) {
            String text = discarding ? null : inbound.toString();
            inbound.setLength(0);
            discarding = false;
            if (text != null) {
                try {
                    handle(text);
                } catch (RuntimeException error) {
                    host.logDebug("[Crafter] Could not handle a message: " + error.getClass().getSimpleName());
                }
            }
        }
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
        lastInboundNanos = System.nanoTime();
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
        // The WebSocket answers protocol pings with a pong by itself
        lastInboundNanos = System.nanoTime();
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
        lastInboundNanos = System.nanoTime();
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        // Returning null lets the WebSocket answer the close and shut the connection
        end(statusCode, reason, false);
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        end(ReconnectPolicy.ABNORMAL, "connection error (" + describe(error) + ")", true);
    }

    private void handle(String text) {
        Envelope message;
        try {
            message = Envelope.parse(text);
        } catch (Json.JsonException invalid) {
            host.logDebug("[Crafter] Ignored a message that is not protocol 3.");
            return;
        }
        if (!welcomed) {
            if ("welcome".equals(message.type())) onWelcome(message);
            else if ("error".equals(message.type())) onError(message);
            else host.logDebug("[Crafter] Ignored " + message.type() + " before welcome.");
            return;
        }
        switch (message.type()) {
            case "ping" -> send(Envelope.of("pong", nextId(), message.id(), null, new LinkedHashMap<>()));
            case "pong", "welcome" -> {
                // liveness only / duplicate welcome
            }
            case "command" -> host.commandPushed(this, PendingCommand.fromJson(message.data()));
            case "response" -> onResponse(message);
            case "request" -> {
                if (message.name() == null || message.name().isEmpty()) {
                    respondError(message.id(), "invalid_params", "Request without a method name");
                } else {
                    answer(message);
                }
            }
            case "event" -> {
                if (message.name() != null) host.eventReceived(this, message.name(), message.data());
            }
            case "error" -> onError(message);
            default -> host.logDebug("[Crafter] Ignored unknown message type " + message.type() + ".");
        }
    }

    private void onWelcome(Envelope message) {
        Welcome received = Welcome.fromData(message.data());
        synchronized (stateLock) {
            if (ended.isDone()) return;
            welcome = received;
            welcomedAtNanos = System.nanoTime();
            welcomed = true;
            // Resume acks were applied before the welcome
            outbox.confirm(resumeBatch);
            resumeBatch = null;
        }
        startHeartbeat(received);
        host.welcomed(this, received);
        welcomedFuture.complete(received);
        scheduleFlush(0);
    }

    private void onResponse(Envelope message) {
        String re = message.re();
        if (re == null) return;
        Map<String, Object> data = message.data();
        boolean ok = Boolean.TRUE.equals(Json.bool(data, "ok"));
        AckOutbox.Batch batch = ackBatches.remove(re);
        if (batch != null) {
            if (ok) {
                outbox.confirm(batch);
            } else {
                outbox.release(batch); // retried on the next heartbeat
                host.logWarning("[Crafter] Crafter did not accept an ack batch (" + errorCode(data) + "); retrying later.");
            }
            return;
        }
        CompletableFuture<Map<String, Object>> pending = pendingRequests.remove(re);
        if (pending == null) return;
        if (ok) {
            Map<String, Object> result = Json.object(data, "result");
            pending.complete(result == null ? new LinkedHashMap<>() : result);
        } else {
            Map<String, Object> error = Json.object(data, "error");
            pending.completeExceptionally(new RequestFailedException(errorCode(data), Json.string(error, "message")));
        }
    }

    private void onError(Envelope message) {
        String code = Json.string(message.data(), "code");
        if (code == null) code = "unknown";
        if ("server_token_invalid".equals(code)) {
            host.logDebug("[Crafter] Crafter rejected the server token.");
        } else {
            host.logWarning("[Crafter] Crafter rejected a message (" + code + ").");
        }
        String re = message.re();
        if (re == null) return;
        AckOutbox.Batch batch = ackBatches.remove(re);
        if (batch != null) outbox.release(batch);
        CompletableFuture<Map<String, Object>> pending = pendingRequests.remove(re);
        if (pending != null) pending.completeExceptionally(new RequestFailedException(code, Json.string(message.data(), "message")));
    }

    private static String errorCode(Map<String, Object> data) {
        String code = Json.string(Json.object(data, "error"), "code");
        return code == null ? "failed" : code;
    }

    // Ending

    private void end(int code, String reason, boolean abort) {
        End end;
        AckOutbox.Batch resume;
        synchronized (stateLock) {
            if (ended.isDone()) return;
            long uptime = welcomed ? (System.nanoTime() - welcomedAtNanos) / 1_000_000 : 0;
            end = new End(code, reason == null ? "" : reason, welcomed, uptime);
            ended.complete(end);
            resume = resumeBatch;
            resumeBatch = null;
        }
        for (ScheduledFuture<?> timer : timers) timer.cancel(false);
        timers.clear();
        // Unconfirmed acks stay in the outbox for the next hello.resume (or HTTP)
        if (resume != null) outbox.release(resume);
        for (String id : List.copyOf(ackBatches.keySet())) {
            AckOutbox.Batch batch = ackBatches.remove(id);
            if (batch != null) outbox.release(batch);
        }
        for (String id : List.copyOf(pendingRequests.keySet())) {
            CompletableFuture<Map<String, Object>> pending = pendingRequests.remove(id);
            if (pending != null) {
                pending.completeExceptionally(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
            }
        }
        welcomedFuture.completeExceptionally(new RequestFailedException(RequestFailedException.NOT_CONNECTED, end.reason()));
        WebSocket ws = socket;
        if (abort && ws != null) ws.abort();
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Exception type only: messages may carry the URL, never headers, but logs stay minimal. */
    private static String describe(Throwable error) {
        Throwable cause = unwrap(error);
        return cause.getClass().getSimpleName();
    }
}
