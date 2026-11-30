package tr.net.crafter.connector.core;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Chooses the transport (backend docs/architecture/game-connectors.md sections 9.11 and 9.12). Starts on the
 * WebSocket and reconnects with jittered backoff and the close-code minimums; after 3 failed handshakes in a row (or
 * close {@code 4004}) it falls back to HTTP long-poll and probes the WebSocket every 5 min (30 min after 4004). When a
 * probe reaches {@code welcome}, the long poll in flight finishes and its commands run before HTTP stops. {@code 4001}
 * or HTTP 401 stops everything. Runs on its own thread.
 */
final class TransportManager {
    private final DeliveryService service;
    private final Timings timings;
    private final boolean httpOnly;
    private final AtomicBoolean stop = new AtomicBoolean();
    private final Object wake = new Object();
    private final Thread thread;

    private volatile WebSocketSession current;
    private volatile WebSocketSession probe;
    private volatile String mode = "connecting";
    private int attempt;
    private int handshakeFailures;
    /** HTTP mode state; only the manager thread touches it. */
    private boolean probesEnabled;
    private long nextProbeAt;

    TransportManager(DeliveryService service, Timings timings, boolean httpOnly) {
        this.service = service;
        this.timings = timings;
        this.httpOnly = httpOnly;
        this.thread = new Thread(this::run, "Crafter-Delivery");
        this.thread.setDaemon(true);
    }

    void start() {
        thread.start();
    }

    boolean isAlive() {
        return thread.isAlive();
    }

    String mode() {
        return mode;
    }

    void stop() {
        stop.set(true);
        WebSocketSession session = current;
        if (session != null) session.close();
        WebSocketSession probing = probe;
        if (probing != null) probing.close();
        wakeUp();
        thread.interrupt();
        if (Thread.currentThread() == thread) return;
        try {
            thread.join(5000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean stopped() {
        return stop.get() || service.isRevoked() || Thread.currentThread().isInterrupted();
    }

    private void wakeUp() {
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    private void run() {
        try {
            if (httpOnly) {
                runHttp(null);
                return;
            }
            WebSocketSession adopted = null;
            while (!stopped()) {
                WebSocketSession session;
                if (adopted != null) {
                    session = adopted;
                    adopted = null;
                } else {
                    mode = "connecting";
                    try {
                        session = service.newSession();
                    } catch (RuntimeException invalidUrl) {
                        service.game().logError("[Crafter] Invalid WebSocket URL (check apiUrl); using HTTP.");
                        runHttp(null);
                        return;
                    }
                    current = session;
                    session.open();
                }
                current = session;
                if (session.isWelcomed()) mode = "websocket";
                session.welcomed().thenRun(() -> mode = "websocket");
                WebSocketSession.End end = await(session);
                service.sessionEnded(session);
                current = null;
                if (end == null || stopped()) return;

                if (end.welcomed()) {
                    handshakeFailures = 0;
                    if (end.uptimeMillis() >= timings.backoffResetUptime.toMillis()) attempt = 0;
                }
                ReconnectPolicy.Decision decision = ReconnectPolicy.afterClose(end.code(), end.welcomed(), attempt + 1, timings);
                switch (decision.action()) {
                    case STOP -> {
                        service.revokedByBackend();
                        return;
                    }
                    case HTTP_FALLBACK -> {
                        service.game().logWarning("[Crafter] Crafter does not support this protocol version (close "
                                + end.code() + "); using HTTP and retrying the WebSocket in " + seconds(decision.delay()) + ".");
                        handshakeFailures = 0;
                        attempt = 0;
                        adopted = runHttp(decision.delay());
                        if (adopted == null) return;
                    }
                    case RECONNECT -> {
                        if (decision.handshakeFailure()) handshakeFailures++;
                        if (handshakeFailures >= timings.handshakeFailuresBeforeFallback) {
                            service.game().logWarning("[Crafter] WebSocket unavailable after " + handshakeFailures
                                    + " attempts (" + end.reason() + "); using HTTP long-poll and retrying the WebSocket every "
                                    + seconds(timings.probeInterval) + ".");
                            handshakeFailures = 0;
                            attempt = 0;
                            adopted = runHttp(timings.probeInterval);
                            if (adopted == null) return;
                            continue;
                        }
                        attempt++;
                        logReconnect(end, decision.delay());
                        if (!sleep(decision.delay())) return;
                    }
                }
            }
        } finally {
            mode = "stopped";
            current = null;
            WebSocketSession probing = probe;
            probe = null;
            if (probing != null) probing.close();
        }
    }

    private void logReconnect(WebSocketSession.End end, Duration delay) {
        int code = end.code();
        String wait = seconds(delay);
        switch (code) {
            case ReconnectPolicy.REPLACED -> service.game().logWarning("[Crafter] Another connection with this server's token replaced this one (close 4009). Two processes may be using the same token; reconnecting in " + wait + ".");
            case ReconnectPolicy.STORE_UNAVAILABLE -> service.game().logWarning("[Crafter] The store is unavailable (close 4003); retrying in " + wait + ".");
            case ReconnectPolicy.RATE_LIMITED -> service.game().logWarning("[Crafter] Too many messages (close 4008); reconnecting in " + wait + ".");
            case ReconnectPolicy.TOO_MANY_SESSIONS -> service.game().logWarning("[Crafter] Too many connections for this store (close 4013); reconnecting in " + wait + ".");
            case ReconnectPolicy.TOO_BIG -> service.game().logWarning("[Crafter] Crafter closed the connection: a message was too big (close 1009); reconnecting in " + wait + ".");
            case ReconnectPolicy.PROTOCOL_ERROR -> service.game().logWarning("[Crafter] Protocol error reported by Crafter (close 4000); reconnecting in " + wait + ".");
            default -> {
                if (end.welcomed()) {
                    service.game().logWarning("[Crafter] WebSocket closed (code " + code + "); reconnecting in " + wait + ".");
                } else {
                    service.game().logWarning("[Crafter] WebSocket connection failed (" + end.reason() + ", code " + code
                            + "); retrying in " + wait + ".");
                }
            }
        }
    }

    /**
     * HTTP mode (sections 4.3-4.5): long-poll loop with a WebSocket probe every {@code probeDelay} (none when null).
     * Returns the welcomed probe session, or null when stopping. A probe that reaches {@code welcome} during a long
     * poll takes over only after that poll returned and its commands ran.
     */
    private WebSocketSession runHttp(Duration probeDelay) {
        mode = "http";
        service.httpStarting();
        probesEnabled = probeDelay != null;
        nextProbeAt = probesEnabled ? System.nanoTime() + probeDelay.toNanos() : Long.MAX_VALUE;
        Duration backoff = Duration.ZERO;
        try {
            while (!stopped()) {
                WebSocketSession ready = checkProbe();
                if (ready != null || stopped()) return ready;
                maybeStartProbe();

                long delayMs = 0;
                long started = System.nanoTime();
                try {
                    int received = service.httpCycle(timings.longPollWaitSeconds);
                    backoff = Duration.ZERO;
                    boolean quick = System.nanoTime() - started < timings.quickPoll.toNanos();
                    if (received == 0 && quick) delayMs = idleDelayMs();
                } catch (InterruptedException interrupted) {
                    return null;
                } catch (TokenRevokedException tokenRevoked) {
                    service.revokedByBackend();
                    return null;
                } catch (CrafterApiException unreachable) {
                    backoff = DeliveryService.nextBackoff(backoff);
                    delayMs = Math.max(service.settings().effectivePollSeconds() * 1000L, backoff.toMillis());
                    service.game().logWarning("[Crafter] API unreachable (" + unreachable.getClass().getSimpleName()
                            + "); retrying in " + (delayMs / 1000) + "s.");
                } catch (GameBusyException busy) {
                    // Acks collected before the game stalled are sent on the next cycle
                    service.logDebug("[Crafter] Game server busy; trying again next cycle.");
                    delayMs = idleDelayMs();
                } catch (RuntimeException error) {
                    service.game().logError("[Crafter] Delivery cycle failed: " + error.getClass().getSimpleName() + ": " + error.getMessage());
                    delayMs = idleDelayMs();
                }

                ready = checkProbe();
                if (ready != null || stopped()) return ready;
                if (delayMs > 0 && !sleepInHttpMode(delayMs)) return null;
            }
            return null;
        } finally {
            probesEnabled = false;
        }
    }

    /** The probe reached welcome (returned), failed (next probe scheduled; 4001 revokes) or is still running (null). */
    private WebSocketSession checkProbe() {
        WebSocketSession probing = probe;
        if (probing == null) return null;
        if (probing.isWelcomed()) {
            probe = null;
            service.game().logInfo("[Crafter] WebSocket is back; leaving HTTP mode.");
            return probing;
        }
        if (!probing.ended().isDone()) return null;
        probe = null;
        WebSocketSession.End end = probing.ended().getNow(null);
        int code = end == null ? ReconnectPolicy.ABNORMAL : end.code();
        if (code == ReconnectPolicy.TOKEN_INVALID) {
            service.revokedByBackend();
            return null;
        }
        Duration next = code == ReconnectPolicy.PROTOCOL_UNSUPPORTED ? timings.unsupportedRetry : timings.probeInterval;
        nextProbeAt = System.nanoTime() + next.toNanos();
        service.logDebug("[Crafter] WebSocket probe failed (code " + code + "); next try in " + seconds(next) + ".");
        return null;
    }

    private void maybeStartProbe() {
        if (probesEnabled && probe == null && System.nanoTime() - nextProbeAt >= 0) startProbe();
    }

    private void startProbe() {
        WebSocketSession session;
        try {
            session = service.newSession();
        } catch (RuntimeException invalidUrl) {
            return;
        }
        probe = session;
        session.welcomed().whenComplete((welcome, error) -> wakeUp());
        session.ended().whenComplete((end, error) -> wakeUp());
        session.open();
    }

    private long idleDelayMs() {
        Duration idle = timings.idlePollDelay;
        return idle != null ? idle.toMillis() : service.settings().effectivePollSeconds() * 1000L;
    }

    /** Waits until the session ends; null when stopping. */
    private WebSocketSession.End await(WebSocketSession session) {
        try {
            return session.ended().get();
        } catch (InterruptedException interrupted) {
            session.close();
            return null;
        } catch (ExecutionException impossible) {
            return new WebSocketSession.End(ReconnectPolicy.ABNORMAL, "failed", false, 0);
        }
    }

    private boolean sleep(Duration delay) {
        long deadline = System.nanoTime() + delay.toNanos();
        synchronized (wake) {
            while (!stopped()) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return true;
                try {
                    wake.wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException interrupted) {
                    return false;
                }
            }
        }
        return false;
    }

    /** Sleeps between HTTP polls; starts a due probe and wakes early when it reached {@code welcome} or ended. */
    private boolean sleepInHttpMode(long delayMs) {
        long deadline = System.nanoTime() + delayMs * 1_000_000;
        while (!stopped()) {
            maybeStartProbe();
            WebSocketSession probing = probe;
            if (probing != null && (probing.isWelcomed() || probing.ended().isDone())) return true;
            long left = deadline - System.nanoTime();
            if (left <= 0) return true;
            long waitMs = Math.max(1, Math.min(left / 1_000_000, 100));
            if (probesEnabled && probe == null) {
                waitMs = Math.max(1, Math.min(waitMs, (nextProbeAt - System.nanoTime()) / 1_000_000));
            }
            synchronized (wake) {
                try {
                    wake.wait(waitMs);
                } catch (InterruptedException interrupted) {
                    return false;
                }
            }
        }
        return false;
    }

    private static String seconds(Duration duration) {
        long ms = duration.toMillis();
        if (ms >= 60_000 && ms % 60_000 == 0) return (ms / 60_000) + " min";
        if (ms >= 1000) return (ms / 1000) + "s";
        return ms + "ms";
    }
}
