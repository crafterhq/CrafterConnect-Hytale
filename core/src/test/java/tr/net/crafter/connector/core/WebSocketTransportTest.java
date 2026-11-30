package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tr.net.crafter.connector.core.FakeCrafterApi.State;

/**
 * WebSocket protocol 3 against the in-process fake backend (backend docs/architecture/game-connectors.md sections 9
 * and 10): handshake, pushes, ack batches, resume and replay, heartbeat, close codes, HTTP fallback and return,
 * online-only, requests in both directions.
 */
class WebSocketTransportTest {
    private static final String TOKEN = FakeCrafterApi.ISSUED_TOKEN;

    private final FakeCrafterApi api = new FakeCrafterApi();
    private final FakeWsBackend ws = new FakeWsBackend(api);
    private final FakeGame game = new FakeGame();
    private final ConnectorSettings settings = new ConnectorSettings()
            .apiUrl(api.baseUrl())
            .wsUrl(ws.url())
            .serverToken(TOKEN)
            .commandDelayMs(0);
    private final Timings timings = fast();
    private DeliveryService service;

    @AfterEach
    void tearDown() {
        if (service != null) service.close();
        ws.close();
        api.close();
        game.close();
    }

    /** Protocol timers shortened for tests; jitter fixed at 1.0. */
    static Timings fast() {
        Timings timings = new Timings();
        timings.connectTimeout = Duration.ofSeconds(3);
        timings.welcomeTimeout = Duration.ofSeconds(3);
        timings.backoffBase = Duration.ofMillis(20);
        timings.backoffMax = Duration.ofMillis(200);
        timings.storeUnavailableDelay = Duration.ofMillis(400);
        timings.rateLimitedDelay = Duration.ofMillis(300);
        timings.replacedDelay = Duration.ofMillis(400);
        timings.tooManySessionsDelay = Duration.ofMillis(300);
        timings.conflictDelay = Duration.ofMillis(100);
        timings.probeInterval = Duration.ofMillis(300);
        timings.unsupportedRetry = Duration.ofMillis(500);
        timings.ackBatchDelay = Duration.ofMillis(20);
        timings.presenceInterval = Duration.ofMillis(100);
        timings.presenceNudgeDelay = Duration.ofMillis(20);
        timings.longPollWaitSeconds = 0;
        timings.idlePollDelay = Duration.ofMillis(50);
        timings.jitter = () -> 1.0;
        return timings;
    }

    private DeliveryService start() {
        service = new DeliveryService(game, () -> settings, CrafterApiClientTest.httpClient(), timings);
        service.start();
        return service;
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("condition not met in time");
            Thread.sleep(10);
        }
    }

    private void awaitWelcomes(int count) throws InterruptedException {
        waitUntil(() -> ws.welcomedConnections() >= count);
    }

    private boolean logged(String text) {
        return game.logs().stream().anyMatch(line -> line.contains(text));
    }

    private void assertTokenNeverLogged() {
        for (String line : game.logs()) assertFalse(line.contains(TOKEN), line);
    }

    private static List<Object> acksIn(Envelope message, String key) {
        List<Object> list = Json.array(message.data(), key);
        return list == null ? List.of() : list;
    }

    private static Map<String, Object> resultOf(Map<String, Object> response) {
        assertEquals(Boolean.TRUE, response.get("ok"), String.valueOf(response));
        return Json.object(response, "result");
    }

    private static String errorCodeOf(Map<String, Object> response) {
        assertEquals(Boolean.FALSE, response.get("ok"), String.valueOf(response));
        return Json.string(Json.object(response, "error"), "code");
    }

    // Handshake

    @Test
    void connects_with_the_bearer_token_and_says_hello_first() throws Exception {
        start();
        awaitWelcomes(1);
        waitUntil(() -> "websocket".equals(service.transportMode()));

        FakeWsBackend.Conn conn = ws.current();
        assertEquals("Bearer " + TOKEN, conn.authorization);
        assertEquals("protocol=3", conn.query);
        assertEquals("CrafterConnector/1.0.0 (hytale; hytale)", conn.userAgent);
        assertEquals("hello", ws.received.get(0).message().type());

        Map<String, Object> hello = ws.hellos().get(0).data();
        assertEquals(Map.of("min", 3L, "max", 3L), hello.get("protocol"));
        assertEquals("hytale", hello.get("game"));
        assertEquals("hytale", hello.get("platform"));
        assertEquals("1.0.0", hello.get("pluginVersion"));
        assertEquals("0.7.7", hello.get("gameVersion"));
        assertEquals(32L, hello.get("maxPlayers"));
        assertEquals(List.of("players", "player_online", "server_status"), hello.get("capabilities"));
        assertEquals(Boolean.TRUE, hello.get("onlineOnly"));
        Map<String, Object> resume = Json.object(hello, "resume");
        assertEquals(List.of(), resume.get("acks"));
        assertEquals(List.of(), resume.get("nacks"));
        assertTrue(api.requests().isEmpty(), "no HTTP while the WebSocket works");
        assertTokenNeverLogged();
    }

    @Test
    void every_message_uses_the_protocol_3_envelope_with_unique_ids() throws Exception {
        settings.onlineOnly(false);
        start();
        awaitWelcomes(1);
        ws.enqueueAndPush("cmd_1", "say one", null);
        waitUntil(() -> api.state("cmd_1") == State.EXECUTED && ws.messages("ping").size() >= 2);

        java.util.Set<String> ids = new java.util.HashSet<>();
        for (FakeWsBackend.Received item : ws.received) {
            Envelope message = item.message();
            assertTrue(Envelope.isValidId(message.id()), message.id());
            assertTrue(message.ts() > 0);
            assertTrue(ids.add(item.connection() + "/" + message.id()), "duplicate id " + message.id());
        }
    }

    @Test
    void an_invalid_token_is_closed_with_4001_and_everything_stops() throws Exception {
        api.validToken = "cct_other_token";
        start();

        waitUntil(() -> !service.isRunning());
        Thread.sleep(300);

        assertEquals(1, ws.attempts());
        assertTrue(api.requests().isEmpty(), "no HTTP fallback after 4001");
        assertEquals(1, game.logs().stream().filter(l -> l.startsWith("ERROR") && l.contains("revoked")).count());
        assertTokenNeverLogged();
    }

    // Commands and acks

    @Test
    void commands_queued_before_the_session_are_pushed_after_welcome() throws Exception {
        settings.onlineOnly(false);
        api.enqueue("cmd_1", "say first", null);
        api.enqueue("cmd_2", "say second", null);
        start();

        waitUntil(() -> api.state("cmd_2") == State.EXECUTED);

        assertEquals(List.of("say first", "say second"), game.executed());
        waitUntil(() -> service.pendingAcks() == 0);
    }

    @Test
    void pushed_commands_run_in_order_and_acks_ready_together_go_in_one_batch() throws Exception {
        settings.onlineOnly(false);
        timings.ackBatchDelay = Duration.ofMillis(400);
        ws.heartbeatIntervalMs = 5000;
        start();
        awaitWelcomes(1);

        api.enqueue("cmd_1", "say one", null);
        api.enqueue("cmd_2", "say two", null);
        api.enqueue("cmd_3", "say three", null);
        ws.enqueueAndPush("cmd_4", "say four", null);

        waitUntil(() -> api.state("cmd_4") == State.EXECUTED);
        waitUntil(() -> service.pendingAcks() == 0);

        assertEquals(List.of("say one", "say two", "say three", "say four"), game.executed());
        List<Envelope> acks = ws.messages("ack");
        assertEquals(1, acks.size());
        assertEquals(4, acksIn(acks.get(0), "acks").size());
        assertEquals(List.of(), acksIn(acks.get(0), "nacks"));
    }

    @Test
    void final_failures_are_sent_as_nacks() throws Exception {
        settings.onlineOnly(false);
        start();
        awaitWelcomes(1);

        ws.enqueueAndPush("cmd_1", "give {steamid64} sword", "PlayerOne");

        waitUntil(() -> api.state("cmd_1") == State.FAILED);
        assertEquals(List.of(new FakeCrafterApi.LoggedNack("cmd_1", NackReasons.UNKNOWN_VARIABLE)), api.nackLog());
        assertTrue(game.executed().isEmpty());
    }

    @Test
    void an_ack_batch_the_backend_rejects_stays_in_the_outbox_and_is_retried() throws Exception {
        settings.onlineOnly(false);
        ws.rejectAcks = true;
        start();
        awaitWelcomes(1);

        ws.enqueueAndPush("cmd_1", "say hi", null);
        waitUntil(() -> logged("did not accept an ack batch"));
        assertEquals(1, service.pendingAcks());
        assertEquals(State.CLAIMED, api.state("cmd_1"));

        ws.rejectAcks = false;
        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        waitUntil(() -> service.pendingAcks() == 0);
        assertEquals(1, game.executed().size());
    }

    @Test
    void a_lost_ack_goes_in_hello_resume_and_the_command_never_runs_twice() throws Exception {
        settings.onlineOnly(false);
        ws.dropOnNextAck = true;
        start();
        awaitWelcomes(1);

        ws.enqueueAndPush("cmd_1", "say once", null);

        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        waitUntil(() -> service.pendingAcks() == 0);
        assertEquals(List.of("say once"), game.executed());
        List<Envelope> hellos = ws.hellos();
        assertTrue(hellos.size() >= 2);
        List<Object> resumed = Json.array(Json.object(hellos.get(1).data(), "resume"), "acks");
        assertEquals(1, resumed.size());
        assertEquals("cmd_1", Json.string(asMap(resumed.get(0)), "commandId"));
        assertEquals("executed", Json.string(asMap(resumed.get(0)), "status"));
    }

    @Test
    void unacked_commands_replayed_on_a_new_session_are_acked_again_without_running() throws Exception {
        settings.onlineOnly(false);
        api.enqueue("cmd_1", "say once", null);
        start();
        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        waitUntil(() -> service.pendingAcks() == 0);
        service.close();

        // The backend lost the ack: the command is still "sent" and is replayed on the next session
        api.setState("cmd_1", State.CLAIMED);
        start();

        waitUntil(() -> api.state("cmd_1") == State.EXECUTED && api.ackLog().size() >= 2);
        assertEquals(List.of("say once"), game.executed());
        assertEquals(2, api.attempts("cmd_1"));
    }

    @Test
    void a_command_pushed_again_while_it_runs_is_executed_once() throws Exception {
        settings.onlineOnly(false);
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        game.onExecute = command -> {
            running.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
        };
        start();
        awaitWelcomes(1);

        ws.enqueueAndPush("cmd_1", "say slow", null);
        assertTrue(running.await(5, TimeUnit.SECONDS));
        ws.pushAgain("cmd_1");
        Thread.sleep(100);
        release.countDown();

        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        Thread.sleep(200);
        assertEquals(List.of("say slow"), game.executed());
    }

    // Heartbeat

    @Test
    void pings_carry_player_counts_and_backend_pings_get_a_pong() throws Exception {
        game.joinNamed("PlayerOne");
        start();
        awaitWelcomes(1);

        waitUntil(() -> ws.messages("ping").size() >= 2);
        Map<String, Object> ping = ws.messages("ping").get(0).data();
        assertEquals(1L, ping.get("online"));
        assertEquals(32L, ping.get("maxPlayers"));

        String id = ws.ping();
        waitUntil(() -> ws.messages("pong").stream().anyMatch(m -> id.equals(m.re())));
    }

    @Test
    void a_silent_backend_counts_as_dead_and_the_connector_reconnects() throws Exception {
        ws.answerPings = false;
        ws.heartbeatIntervalMs = 100;
        ws.heartbeatTimeoutMs = 500;
        start();

        awaitWelcomes(2);
        assertTrue(logged("Nothing received from Crafter"));
    }

    // Close codes (the pure decisions for every code are in ReconnectPolicyTest)

    @Test
    void close_4001_after_welcome_stops_the_websocket_and_http() throws Exception {
        start();
        awaitWelcomes(1);

        ws.current().close(4001, "server_token_invalid");

        waitUntil(() -> !service.isRunning());
        Thread.sleep(300);
        assertEquals(1, ws.attempts());
        assertTrue(api.requests().isEmpty());
        assertEquals("stopped", service.transportMode());
        assertEquals(1, game.logs().stream().filter(l -> l.startsWith("ERROR") && l.contains("revoked")).count());
    }

    @Test
    void close_4009_warns_about_a_second_process_and_waits_before_reconnecting() throws Exception {
        start();
        awaitWelcomes(1);

        long closedAt = System.nanoTime();
        ws.current().close(4009, "replaced");
        awaitWelcomes(2);

        assertTrue((System.nanoTime() - closedAt) / 1_000_000 >= 400);
        assertTrue(logged("close 4009"));
        assertTrue(logged("Two processes may be using the same token"));
    }

    @Test
    void close_4003_reconnects_after_the_store_unavailable_delay_without_http() throws Exception {
        start();
        awaitWelcomes(1);

        long closedAt = System.nanoTime();
        ws.current().close(4003, "store_unavailable");
        awaitWelcomes(2);

        assertTrue((System.nanoTime() - closedAt) / 1_000_000 >= 400);
        assertTrue(logged("close 4003"));
        assertTrue(api.requests().isEmpty());
    }

    @Test
    void close_4013_and_4008_wait_their_minimum_before_reconnecting() throws Exception {
        start();
        awaitWelcomes(1);

        long closedAt = System.nanoTime();
        ws.current().close(4013, "too_many_sessions");
        awaitWelcomes(2);
        assertTrue((System.nanoTime() - closedAt) / 1_000_000 >= 300);

        closedAt = System.nanoTime();
        ws.current().close(4008, "rate_limited");
        awaitWelcomes(3);
        assertTrue((System.nanoTime() - closedAt) / 1_000_000 >= 300);
        assertTrue(logged("close 4013"));
        assertTrue(logged("close 4008"));
    }

    @Test
    void a_normal_close_reconnects_with_backoff_and_resumes() throws Exception {
        settings.onlineOnly(false);
        start();
        awaitWelcomes(1);

        ws.current().close(1001, "restarting");
        awaitWelcomes(2);
        ws.enqueueAndPush("cmd_1", "say after restart", null);

        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        assertTrue(api.requests().isEmpty(), "a close after welcome is no reason for HTTP");
    }

    @Test
    void close_4004_switches_to_http_and_retries_the_websocket_later() throws Exception {
        settings.onlineOnly(false);
        ws.closeOnHello.add(4004);
        api.enqueue("cmd_1", "say via http", null);
        start();

        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        assertFalse(api.requestsTo("/plugin/v2/commands").isEmpty());
        assertTrue(api.eventNames().contains("hello"));
        assertTrue(logged("close 4004"));

        awaitWelcomes(1);
        waitUntil(() -> "websocket".equals(service.transportMode()));
        int polls = api.requestsTo("/plugin/v2/commands").size();
        Thread.sleep(300);
        assertEquals(polls, api.requestsTo("/plugin/v2/commands").size(), "HTTP stops once the WebSocket is back");
        assertEquals(List.of("say via http"), game.executed());
    }

    // Fallback

    @Test
    void three_failed_handshakes_fall_back_to_http_and_a_probe_switches_back() throws Exception {
        settings.onlineOnly(false);
        ws.rejectUpgrades.set(3);
        timings.probeInterval = Duration.ofMillis(600);
        api.enqueue("cmd_1", "say via http", null);
        start();

        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        assertTrue(logged("WebSocket unavailable after 3 attempts"));
        assertEquals(0, ws.welcomedConnections());

        awaitWelcomes(1);
        waitUntil(() -> "websocket".equals(service.transportMode()));
        int polls = api.requestsTo("/plugin/v2/commands").size();
        Thread.sleep(300);
        assertEquals(polls, api.requestsTo("/plugin/v2/commands").size(), "HTTP stops once the WebSocket is back");

        ws.enqueueAndPush("cmd_2", "say via websocket", null);
        waitUntil(() -> api.state("cmd_2") == State.EXECUTED);
        assertEquals(List.of("say via http", "say via websocket"), game.executed());
    }

    @Test
    void two_failed_handshakes_stay_on_the_websocket() throws Exception {
        ws.rejectUpgrades.set(2);
        start();

        awaitWelcomes(1);
        Thread.sleep(200);
        assertEquals(3, ws.attempts());
        assertTrue(api.requests().isEmpty());
        assertEquals("websocket", service.transportMode());
    }

    @Test
    void acks_from_http_mode_go_in_hello_resume_when_http_acks_fail() throws Exception {
        settings.onlineOnly(false);
        ws.rejectUpgrades.set(3);
        api.enqueue("cmd_1", "say once", null);
        for (int i = 0; i < 20; i++) api.inject("/plugin/v2/acks", 503);
        start();

        waitUntil(() -> game.executed().size() == 1);
        awaitWelcomes(1);
        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        waitUntil(() -> service.pendingAcks() == 0);
        assertEquals(List.of("say once"), game.executed());
    }

    @Test
    void the_http_transport_setting_never_opens_a_websocket() throws Exception {
        settings.transport(ConnectorSettings.TRANSPORT_HTTP);
        start();

        waitUntil(() -> !api.requestsTo("/plugin/v2/commands").isEmpty());
        Thread.sleep(200);
        assertEquals(0, ws.attempts());
        assertEquals("http", service.transportMode());
    }

    // Players and online-only

    @Test
    void the_snapshot_after_welcome_lists_the_players_online() throws Exception {
        game.joinNamed("PlayerOne");
        game.joinNamed("bob_2");
        start();

        waitUntil(() -> ws.events("players.snapshot").size() == 1);
        Map<String, Object> snapshot = ws.events("players.snapshot").get(0).data();
        assertEquals(32L, snapshot.get("maxPlayers"));
        List<Object> players = Json.array(snapshot, "players");
        assertEquals(2, players.size());
        Map<String, Object> first = asMap(players.get(0));
        assertEquals(Map.of("type", "hytale", "value", "PlayerOne"), first.get("identity"));
        assertEquals("PlayerOne", first.get("name"));
    }

    @Test
    void online_only_pushes_a_players_command_after_the_join_event() throws Exception {
        start();
        awaitWelcomes(1);
        waitUntil(() -> ws.events("players.snapshot").size() == 1);

        ws.enqueueAndPush("cmd_1", "give {player_id} Weapon_Sword_Iron", "PlayerOne");
        Thread.sleep(200);
        assertTrue(game.executed().isEmpty());
        assertEquals(State.PENDING, api.state("cmd_1"));

        game.joinNamed("PlayerOne");
        service.playersChanged();

        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        assertEquals(List.of("give PlayerOne Weapon_Sword_Iron"), game.executed());
        Envelope join = ws.events("player.join").get(0);
        assertEquals(Map.of("type", "hytale", "value", "PlayerOne"), join.data().get("identity"));
        assertEquals("PlayerOne", join.data().get("name"));

        game.leave("PlayerOne");
        service.playersChanged();
        waitUntil(() -> ws.events("player.quit").size() == 1);
    }

    @Test
    void without_online_only_an_offline_players_command_is_held_unacked_until_the_player_joins() throws Exception {
        settings.onlineOnly(false);
        api.enqueue("cmd_1", "kit give {player_id} starter", "PlayerOne", true, null, "hytale");
        start();
        awaitWelcomes(1);

        Thread.sleep(300);
        assertTrue(game.executed().isEmpty());
        assertTrue(ws.messages("ack").isEmpty());
        assertEquals(Boolean.FALSE, ws.hellos().get(0).data().get("onlineOnly"));

        game.joinNamed("PlayerOne");
        service.playersChanged();

        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        assertEquals(List.of("kit give PlayerOne starter"), game.executed());
    }

    // Requests

    @Test
    void backend_requests_are_answered_for_declared_capabilities() throws Exception {
        game.joinNamed("PlayerOne");
        start();
        awaitWelcomes(1);

        Map<String, Object> list = resultOf(ws.request("players.list", Map.of()).get(5, TimeUnit.SECONDS));
        assertEquals(1, Json.array(list, "players").size());
        assertEquals(32L, list.get("maxPlayers"));

        Map<String, Object> online = resultOf(ws.request("player.online",
                Map.of("identity", Map.of("type", "hytale", "value", "playerone"))).get(5, TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE, online.get("online"));
        assertEquals("PlayerOne", online.get("name"));

        Map<String, Object> offline = resultOf(ws.request("player.online",
                Map.of("identity", Map.of("type", "hytale", "value", "Nobody"))).get(5, TimeUnit.SECONDS));
        assertEquals(Boolean.FALSE, offline.get("online"));

        Map<String, Object> status = resultOf(ws.request("server.status", Map.of()).get(5, TimeUnit.SECONDS));
        assertEquals(1L, status.get("online"));
        assertEquals(32L, status.get("maxPlayers"));
        assertEquals("0.7.7", status.get("gameVersion"));
        assertNotNull(status.get("uptimeSeconds"));

        assertEquals("unknown_method", errorCodeOf(ws.request("console.exec", Map.of("command", "status")).get(5, TimeUnit.SECONDS)));
        assertEquals("invalid_params", errorCodeOf(ws.request("player.online", Map.of()).get(5, TimeUnit.SECONDS)));
    }

    @Test
    void capabilities_the_game_does_not_offer_are_neither_declared_nor_answered() throws Exception {
        game.capabilities = List.of();
        start();
        awaitWelcomes(1);

        assertEquals(List.of(), ws.hellos().get(0).data().get("capabilities"));
        assertEquals("capability_missing", errorCodeOf(ws.request("players.list", Map.of()).get(5, TimeUnit.SECONDS)));
        Thread.sleep(200);
        assertTrue(ws.events("players.snapshot").isEmpty());
    }

    @Test
    void connector_requests_return_the_backend_result_or_its_error() throws Exception {
        start();
        awaitWelcomes(1);
        waitUntil(() -> "websocket".equals(service.transportMode()));

        Map<String, Object> config = service.request("config.get", Map.of()).get(5, TimeUnit.SECONDS);
        assertEquals("hytale", config.get("identityType"));

        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> service.request("store.nothing", Map.of()).get(5, TimeUnit.SECONDS));
        RequestFailedException cause = assertInstanceOf(RequestFailedException.class, failed.getCause());
        assertEquals("unknown_method", cause.code());
    }

    @Test
    void a_request_without_a_session_fails_with_not_connected() {
        service = new DeliveryService(game, () -> settings, CrafterApiClientTest.httpClient(), timings);
        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> service.request("config.get", Map.of()).get(5, TimeUnit.SECONDS));
        assertEquals(RequestFailedException.NOT_CONNECTED, ((RequestFailedException) failed.getCause()).code());
    }

    @Test
    void unknown_message_types_and_events_are_ignored() throws Exception {
        settings.onlineOnly(false);
        start();
        awaitWelcomes(1);

        ws.current().sendRaw("{\"v\":3,\"type\":\"bogus\",\"id\":\"s_x1\",\"ts\":1,\"data\":{},\"extra\":true}");
        ws.current().sendRaw("{\"v\":2,\"type\":\"command\",\"id\":\"s_x2\",\"ts\":1,\"data\":{\"commandId\":\"cmd_v2\",\"command\":\"say no\"}}");
        ws.current().send("event", null, "connectors.config", Map.of("connectors", List.of()));
        ws.current().sendRaw("not json");
        ws.enqueueAndPush("cmd_1", "say still here", null);

        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        assertEquals(List.of("say still here"), game.executed());
        assertEquals(1, ws.attempts());
    }

    @Test
    void stop_closes_the_socket_normally() throws Exception {
        start();
        awaitWelcomes(1);
        FakeWsBackend.Conn conn = ws.current();

        service.stop();

        assertFalse(service.isRunning());
        waitUntil(() -> conn.closeCodeReceived != null);
        assertEquals(1000, conn.closeCodeReceived);
        Thread.sleep(200);
        assertEquals(1, ws.attempts());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }
}
