package tr.net.crafter.connector.core;

import java.time.Duration;

/**
 * What the connector does after a WebSocket session ends (backend docs/architecture/game-connectors.md sections 9.11
 * and 9.12). Pure: the transport manager applies the decision.
 */
public final class ReconnectPolicy {
    public static final int NORMAL = 1000;
    public static final int GOING_AWAY = 1001;
    /** Abnormal close (network); also used locally for failed connects and dead sockets. */
    public static final int ABNORMAL = 1006;
    public static final int TOO_BIG = 1009;
    public static final int INTERNAL_ERROR = 1011;
    public static final int PROTOCOL_ERROR = 4000;
    public static final int TOKEN_INVALID = 4001;
    public static final int HELLO_TIMEOUT = 4002;
    public static final int STORE_UNAVAILABLE = 4003;
    public static final int PROTOCOL_UNSUPPORTED = 4004;
    public static final int RATE_LIMITED = 4008;
    public static final int REPLACED = 4009;
    public static final int HEARTBEAT_TIMEOUT = 4010;
    public static final int TOO_MANY_SESSIONS = 4013;
    public static final int CONFLICT = 4029;

    public enum Action {
        /** Reconnect the WebSocket after {@link Decision#delay()}. */
        RECONNECT,
        /** Token revoked: no WebSocket, no HTTP until the connect command runs again. */
        STOP,
        /** Switch to HTTP long-poll; retry the WebSocket after {@link Decision#delay()}. */
        HTTP_FALLBACK
    }

    /**
     * @param action          what to do
     * @param delay           wait before the next WebSocket attempt (backoff, close-code minimum, or the fallback
     *                        retry time)
     * @param handshakeFailure whether this counts toward the HTTP fallback (a failed attempt that never reached
     *                        {@code welcome} for a transport reason)
     */
    public record Decision(Action action, Duration delay, boolean handshakeFailure) {
    }

    private ReconnectPolicy() {
    }

    /**
     * Decision for a session that ended with {@code code}.
     *
     * @param welcomed whether the session reached {@code welcome}
     * @param attempt  reconnect attempt number this delay is for (1-based; the caller resets it after a long session)
     */
    public static Decision afterClose(int code, boolean welcomed, int attempt, Timings timings) {
        Duration backoff = timings.backoff(attempt);
        return switch (code) {
            case TOKEN_INVALID -> new Decision(Action.STOP, Duration.ZERO, false);
            case PROTOCOL_UNSUPPORTED -> new Decision(Action.HTTP_FALLBACK, timings.unsupportedRetry, false);
            // No HTTP fallback: it fails the same way
            case STORE_UNAVAILABLE -> new Decision(Action.RECONNECT, timings.storeUnavailableDelay, false);
            case RATE_LIMITED -> new Decision(Action.RECONNECT, max(backoff, timings.rateLimitedDelay), false);
            case REPLACED -> new Decision(Action.RECONNECT, max(backoff, timings.replacedDelay), false);
            case TOO_MANY_SESSIONS -> new Decision(Action.RECONNECT, max(backoff, timings.tooManySessionsDelay), false);
            case CONFLICT -> new Decision(Action.RECONNECT, max(backoff, timings.conflictDelay), false);
            // 1000, 1001, 1006, 1009, 1011, 4000, 4002, 4010 and unknown codes: backoff. Only a session that never got
            // a welcome counts toward the fallback (refused, timeout, non-101 upgrade, TLS error, proxy).
            default -> new Decision(Action.RECONNECT, backoff, !welcomed);
        };
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }
}
