package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tr.net.crafter.connector.core.ReconnectPolicy.Action;
import tr.net.crafter.connector.core.ReconnectPolicy.Decision;

/** Close codes and backoff with the protocol's real timers (backend game-connectors.md sections 9.11 and 9.12). */
class ReconnectPolicyTest {
    private static Timings protocolTimings(double jitter) {
        Timings timings = Timings.defaults();
        timings.jitter = () -> jitter;
        return timings;
    }

    private static Decision afterClose(int code, boolean welcomed, int attempt) {
        return ReconnectPolicy.afterClose(code, welcomed, attempt, protocolTimings(1.0));
    }

    @ParameterizedTest
    @CsvSource({"1,1000", "2,2000", "3,4000", "4,8000", "5,16000", "6,32000", "7,60000", "8,60000", "40,60000"})
    void backoff_doubles_from_one_second_up_to_sixty(int attempt, long expectedMs) {
        assertEquals(Duration.ofMillis(expectedMs), protocolTimings(1.0).backoff(attempt));
    }

    @Test
    void jitter_scales_the_backoff_between_half_and_full() {
        assertEquals(Duration.ofMillis(2000), protocolTimings(0.5).backoff(3));
        assertEquals(Duration.ofMillis(3000), protocolTimings(0.75).backoff(3));
        // Out-of-range jitter is clamped to [0.5, 1.0]
        assertEquals(Duration.ofMillis(2000), protocolTimings(0.1).backoff(3));
        assertEquals(Duration.ofMillis(4000), protocolTimings(3.0).backoff(3));
    }

    @Test
    void the_default_jitter_stays_in_range() {
        Timings timings = Timings.defaults();
        for (int i = 0; i < 200; i++) {
            long ms = timings.backoff(1).toMillis();
            assertTrue(ms >= 500 && ms <= 1000, String.valueOf(ms));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1000, 1001, 1006, 1009, 1011, 4000, 4002, 4010, 4999})
    void ordinary_closes_reconnect_with_backoff(int code) {
        Decision afterWelcome = afterClose(code, true, 3);
        assertEquals(Action.RECONNECT, afterWelcome.action());
        assertEquals(Duration.ofSeconds(4), afterWelcome.delay());
        assertFalse(afterWelcome.handshakeFailure());

        Decision beforeWelcome = afterClose(code, false, 1);
        assertEquals(Action.RECONNECT, beforeWelcome.action());
        assertTrue(beforeWelcome.handshakeFailure(), "a session without welcome counts toward the HTTP fallback");
    }

    @Test
    void close_4001_stops_everything() {
        Decision decision = afterClose(4001, true, 1);
        assertEquals(Action.STOP, decision.action());
        assertFalse(decision.handshakeFailure());
        assertEquals(Action.STOP, afterClose(4001, false, 1).action());
    }

    @Test
    void close_4003_reconnects_after_five_minutes_without_http() {
        Decision decision = afterClose(4003, false, 1);
        assertEquals(Action.RECONNECT, decision.action());
        assertEquals(Duration.ofMinutes(5), decision.delay());
        assertFalse(decision.handshakeFailure(), "no HTTP fallback for 4003");
    }

    @Test
    void close_4004_switches_to_http_and_retries_after_thirty_minutes() {
        Decision decision = afterClose(4004, false, 1);
        assertEquals(Action.HTTP_FALLBACK, decision.action());
        assertEquals(Duration.ofMinutes(30), decision.delay());
    }

    @ParameterizedTest
    @CsvSource({"4008,30", "4009,60", "4013,60", "4029,5"})
    void close_codes_with_a_minimum_wait(int code, long minimumSeconds) {
        Decision early = afterClose(code, true, 1);
        assertEquals(Action.RECONNECT, early.action());
        assertEquals(Duration.ofSeconds(minimumSeconds), early.delay());
        assertFalse(early.handshakeFailure());
        assertFalse(afterClose(code, false, 1).handshakeFailure());
        // The backoff wins once it is longer than the minimum
        assertEquals(Duration.ofSeconds(60), afterClose(code, true, 9).delay());
    }
}
