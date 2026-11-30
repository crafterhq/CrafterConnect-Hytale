package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tr.net.crafter.connector.core.FakeCrafterApi.LoggedAck;
import tr.net.crafter.connector.core.FakeCrafterApi.LoggedNack;
import tr.net.crafter.connector.core.FakeCrafterApi.State;

/** The shared delivery loop against the fake protocol API (C# DeliveryServiceTests, backend sections 4-5). */
class DeliveryServiceTest {
    private static final String ALICE = "76561198000000001";
    private static final String BOB = "76561198000000002";

    private final FakeCrafterApi api = new FakeCrafterApi();
    private final FakeGame game = new FakeGame();
    private final ConnectorSettings settings = new ConnectorSettings()
            .apiUrl(api.baseUrl())
            .serverToken(FakeCrafterApi.ISSUED_TOKEN)
            .commandDelayMs(0)
            .transport(ConnectorSettings.TRANSPORT_HTTP); // the WebSocket transport is covered by WebSocketTransportTest
    private DeliveryService service = newService();

    @AfterEach
    void tearDown() {
        service.close();
        api.close();
        game.close();
    }

    private DeliveryService newService() {
        return new DeliveryService(game, () -> settings, CrafterApiClientTest.httpClient());
    }

    private void cycle() throws Exception {
        service.cycle();
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("condition not met in time");
            Thread.sleep(20);
        }
    }

    private void assertTokenNeverLogged() {
        for (String line : game.logs()) assertFalse(line.contains(FakeCrafterApi.ISSUED_TOKEN), line);
    }

    private boolean logged(String text) {
        return game.logs().stream().anyMatch(l -> l.contains(text));
    }

    @Test
    void first_cycle_says_hello_with_a_heartbeat_and_later_cycles_do_not_repeat_it() throws Exception {
        game.join(ALICE, "Alice");
        cycle();
        cycle();

        assertEquals(List.of("hello", "heartbeat"), api.eventNames());
        Map<String, Object> hello = api.events().get(0).data();
        assertEquals("hytale", hello.get("platform"));
        assertEquals("1.0.0", hello.get("version"));
        assertEquals(2L, hello.get("protocol"));
        assertEquals("0.7.7", hello.get("gameVersion"));
        assertEquals(List.of(), hello.get("capabilities"));
        Map<String, Object> heartbeat = api.events().get(1).data();
        assertEquals(1L, heartbeat.get("online"));
        assertEquals(32L, heartbeat.get("maxPlayers"));
        assertEquals(2, api.requestsTo("/plugin/v2/commands").size());
    }

    @Test
    void delivers_to_an_online_player_and_acks_it() throws Exception {
        settings.debug(true);
        game.join(ALICE, "Alice");
        api.enqueue("cmd_1", "css_addvip {steamid64} 30", ALICE);

        cycle();

        assertEquals(List.of("css_addvip " + ALICE + " 30"), game.executed());
        assertEquals(State.EXECUTED, api.state("cmd_1"));
        assertEquals(List.of(new LoggedAck("cmd_1", "executed")), api.ackLog());
        assertTrue(api.nackLog().isEmpty());
        assertEquals(ALICE, api.requestsTo("/plugin/v2/commands").get(0).queryValue("players"));
        assertTrue(logged("1 command(s) received"));
        assertTrue(logged("Delivered cmd_1"));
        assertTokenNeverLogged();
    }

    @Test
    void runs_commands_in_creation_order() throws Exception {
        game.join(ALICE, "Alice");
        api.enqueue("cmd_1", "first {steamid64}", ALICE);
        api.enqueue("cmd_2", "second");
        api.enqueue("cmd_3", "third {username}", ALICE);

        cycle();

        assertEquals(List.of("first " + ALICE, "second", "third Alice"), game.executed());
        assertEquals(List.of("cmd_1", "cmd_2", "cmd_3"), api.ackLog().stream().map(LoggedAck::commandId).toList());
    }

    @Test
    void online_only_mode_queues_purchases_until_the_player_joins() throws Exception {
        api.enqueue("cmd_vip", "css_addvip {steamid64} 30", ALICE);
        api.enqueue("cmd_say", "say thanks for the support");

        cycle();

        // Nobody online: players= present but empty, only the player-less command comes back
        assertEquals("", api.requestsTo("/plugin/v2/commands").get(0).queryValue("players"));
        assertEquals(List.of("say thanks for the support"), game.executed());
        assertEquals(State.PENDING, api.state("cmd_vip"));
        assertEquals(0, api.attempts("cmd_vip"));

        game.join(BOB, "Bob");
        cycle();
        assertEquals(1, game.executed().size());

        game.join(ALICE, "Alice");
        cycle();
        assertEquals("css_addvip " + ALICE + " 30", game.executed().get(game.executed().size() - 1));
        assertEquals(State.EXECUTED, api.state("cmd_vip"));
        assertEquals(BOB + "," + ALICE, api.requestsTo("/plugin/v2/commands").get(2).queryValue("players"));
    }

    @Test
    void offline_delivery_runs_commands_for_absent_players_when_online_only_is_off() throws Exception {
        settings.onlineOnly(false);
        api.enqueue("cmd_1", "oxide.usergroup add {steamid64} vip # {username}", ALICE);

        cycle();

        assertNull(api.requestsTo("/plugin/v2/commands").get(0).queryValue("players"));
        assertEquals(List.of("oxide.usergroup add " + ALICE + " vip # " + ALICE), game.executed());
        assertEquals(State.EXECUTED, api.state("cmd_1"));
    }

    @Test
    void require_online_is_held_without_an_ack_and_redelivered_with_the_same_id() throws Exception {
        settings.onlineOnly(false);
        api.enqueue("cmd_1", "kit give {steamid64} starter", ALICE, true, null, "steam64");

        cycle();

        assertTrue(game.executed().isEmpty());
        assertEquals(State.CLAIMED, api.state("cmd_1"));
        assertTrue(api.ackLog().isEmpty());
        assertTrue(api.nackLog().isEmpty());

        game.join(ALICE, "Alice");
        api.expireClaims(); // ack timeout
        cycle();

        assertEquals(List.of("kit give " + ALICE + " starter"), game.executed());
        assertEquals(2, api.attempts("cmd_1"));
        assertEquals(State.EXECUTED, api.state("cmd_1"));
    }

    @Test
    void a_player_name_variable_waits_for_the_player_even_in_offline_mode() throws Exception {
        settings.onlineOnly(false);
        api.enqueue("cmd_1", "say welcome {player_name}", ALICE);

        cycle();
        assertTrue(game.executed().isEmpty());
        assertTrue(api.ackLog().isEmpty());

        game.join(ALICE, "Alice");
        api.expireClaims();
        cycle();
        assertEquals(List.of("say welcome Alice"), game.executed());
    }

    @Test
    void a_lost_ack_is_kept_and_sent_before_the_next_poll() throws Exception {
        game.join(ALICE, "Alice");
        api.enqueue("cmd_1", "css_addvip {steamid64} 30", ALICE);
        api.inject("/plugin/v2/acks", 503);

        assertThrows(CrafterApiException.class, this::cycle);
        assertEquals(1, game.executed().size());
        assertEquals(State.CLAIMED, api.state("cmd_1"));

        int before = api.requestCount();
        cycle();

        List<String> paths = api.paths().subList(before, api.requestCount());
        assertEquals(List.of("/plugin/v2/acks", "/plugin/v2/commands"), paths);
        assertEquals(State.EXECUTED, api.state("cmd_1"));
        assertEquals(1, game.executed().size());
    }

    @Test
    void a_redelivered_command_that_already_ran_is_acked_again_but_never_run_twice() throws Exception {
        game.join(ALICE, "Alice");
        api.enqueue("cmd_1", "css_addvip {steamid64} 30", ALICE);
        api.injectNetworkError("/plugin/v2/acks");

        assertThrows(CrafterApiException.class, this::cycle);
        assertEquals(1, game.executed().size());

        // The server restarts before the ack got through (in-memory acks are lost) and the backend redelivers
        service.close();
        service = newService();
        api.expireClaims();
        cycle();

        assertEquals(1, game.executed().size());
        assertEquals(2, api.attempts("cmd_1"));
        assertEquals(State.EXECUTED, api.state("cmd_1"));
        assertEquals(List.of(new LoggedAck("cmd_1", "executed")), api.ackLog());
    }

    @Test
    void repeated_acks_are_harmless() throws Exception {
        game.join(ALICE, "Alice");
        api.enqueue("cmd_1", "css_addvip {steamid64} 30", ALICE);
        cycle();
        api.setState("cmd_1", State.PENDING); // the backend hands it out once more
        cycle();

        assertEquals(1, game.executed().size());
        assertEquals(2, api.ackLog().size());
        assertEquals(State.EXECUTED, api.state("cmd_1"));
    }

    @Test
    void an_invalid_steam_id_is_nacked_without_running() throws Exception {
        settings.onlineOnly(false);
        api.enqueue("cmd_1", "css_addvip {steamid64} 30", "12345");

        cycle();

        assertTrue(game.executed().isEmpty());
        assertEquals(List.of(new LoggedNack("cmd_1", NackReasons.PLAYER_IDENTITY_INVALID)), api.nackLog());
        assertEquals(State.FAILED, api.state("cmd_1"));
    }

    @Test
    void an_unsafe_name_is_nacked_and_the_command_is_not_logged() throws Exception {
        game.join(ALICE, "Alice\";quit");
        api.enqueue("cmd_1", "say hello {player_name}", ALICE);

        cycle();

        assertTrue(game.executed().isEmpty());
        assertEquals(List.of(new LoggedNack("cmd_1", NackReasons.UNSAFE_VARIABLE)), api.nackLog());
        assertTrue(logged("cmd_1 rejected (unsafe_variable)"));
        assertFalse(game.logs().stream().anyMatch(l -> l.contains("say hello") || l.contains("quit")));
    }

    @Test
    void a_variable_this_game_cannot_fill_is_nacked() throws Exception {
        game.join(ALICE, "Alice"); // no slot id
        api.enqueue("cmd_1", "css_slap #{userid}", ALICE);

        cycle();

        assertTrue(game.executed().isEmpty());
        assertEquals(List.of(new LoggedNack("cmd_1", NackReasons.UNKNOWN_VARIABLE)), api.nackLog());
    }

    @Test
    void the_slot_variable_is_filled_for_online_players_that_have_one() throws Exception {
        game.join(ALICE, "Alice", "3");
        api.enqueue("cmd_1", "css_slap #{userid}", ALICE);

        cycle();

        assertEquals(List.of("css_slap #3"), game.executed());
    }

    @Test
    void bridge_connector_actions_are_nacked_as_unsupported() throws Exception {
        api.enqueue("cmd_1", "", null, null, Map.of("type", "discord_role", "roleId", "1"), "steam64");

        cycle();

        assertTrue(game.executed().isEmpty());
        assertEquals(List.of(new LoggedNack("cmd_1", NackReasons.CONNECTOR_UNSUPPORTED)), api.nackLog());
    }

    @Test
    void a_command_the_console_rejects_is_nacked_as_command_failed() throws Exception {
        game.join(ALICE, "Alice");
        game.onExecute = command -> {
            throw new IllegalStateException("Unknown command");
        };
        api.enqueue("cmd_1", "css_addvip {steamid64} 30", ALICE);
        api.enqueue("cmd_2", "say next");

        cycle();

        assertEquals(List.of(new LoggedNack("cmd_1", NackReasons.COMMAND_FAILED), new LoggedNack("cmd_2", NackReasons.COMMAND_FAILED)),
                api.nackLog());
        assertTrue(logged("cmd_1 failed: IllegalStateException"));
    }

    @Test
    void a_busy_game_is_not_a_failure_and_the_command_runs_later() throws Exception {
        game.join(ALICE, "Alice");
        api.enqueue("cmd_1", "css_addvip {steamid64} 30", ALICE);
        game.onExecute = command -> {
            throw new GameBusyException();
        };

        assertThrows(GameBusyException.class, this::cycle);
        assertTrue(game.executed().isEmpty());
        assertTrue(api.ackLog().isEmpty());
        assertTrue(api.nackLog().isEmpty());

        game.onExecute = null;
        api.expireClaims();
        cycle();

        assertEquals(List.of("css_addvip " + ALICE + " 30"), game.executed());
        assertEquals(List.of(new LoggedAck("cmd_1", "executed")), api.ackLog());
    }

    @Test
    void commands_without_an_id_are_ignored() throws Exception {
        api.enqueue("", "say no id");

        cycle();

        assertTrue(game.executed().isEmpty());
        assertTrue(api.ackLog().isEmpty());
        assertTrue(api.nackLog().isEmpty());
    }

    @Test
    void a_revoked_token_stops_the_loop_after_one_error_line() throws Exception {
        api.validToken = "cct_new_token_after_reconnect";
        service.start();

        waitUntil(() -> !service.isRunning());
        int requests = api.requestCount();
        Thread.sleep(300);

        assertEquals(requests, api.requestCount());
        assertEquals(1, game.logs().stream().filter(l -> l.startsWith("ERROR") && l.contains("revoked")).count());
        assertTokenNeverLogged();
    }

    @Test
    void an_unreachable_api_is_retried_with_backoff() throws Exception {
        settings.pollIntervalSeconds(5);
        api.inject("/plugin/v2/events", 502);
        service.start();

        waitUntil(() -> logged("API unreachable"));

        assertTrue(service.isRunning());
        assertTrue(logged("API unreachable (CrafterApiException); retrying in 5s."));
        assertTokenNeverLogged();
    }

    @Test
    void rate_limiting_is_retried_with_backoff() throws Exception {
        settings.pollIntervalSeconds(5);
        api.inject("/plugin/v2/commands", 429);
        service.start();

        waitUntil(() -> logged("API unreachable"));

        assertTrue(logged("API unreachable (RateLimitedException); retrying in 5s."));
    }

    @Test
    void start_without_a_token_asks_for_a_link_and_does_not_call_the_api() throws Exception {
        settings.serverToken("");
        service.start();
        Thread.sleep(100);

        assertFalse(service.isRunning());
        assertEquals(0, api.requestCount());
        assertTrue(game.logs().stream().anyMatch(l -> l.startsWith("WARN") && l.contains("Not linked yet")));
    }

    @Test
    void stop_ends_the_loop() throws Exception {
        service.start();
        waitUntil(() -> api.requestsTo("/plugin/v2/commands").size() >= 1);
        service.stop();
        assertFalse(service.isRunning());
    }

    @Test
    void connect_saves_the_token_and_starts_delivering() throws Exception {
        api.validToken = null;
        ConnectorSettings linked = new ConnectorSettings().apiUrl(api.baseUrl()).commandDelayMs(0)
                .transport(ConnectorSettings.TRANSPORT_HTTP);
        service.close();
        service = new DeliveryService(game, () -> linked.serverToken(game.savedToken), CrafterApiClientTest.httpClient());
        api.enqueue("cmd_1", "say purchase received");

        ConnectResult result = service.connect("  K7QM-4XPD ");

        assertEquals("srv_1", result.serverId());
        assertEquals(FakeCrafterApi.ISSUED_TOKEN, game.savedToken);
        assertEquals("srv_1", game.savedServerId);
        assertEquals("K7QM-4XPD", api.requestsTo("/plugin/v2/connect").get(0).json().get("code"));
        waitUntil(() -> api.state("cmd_1") == State.EXECUTED);
        assertEquals(List.of("hello", "heartbeat"), api.eventNames());
        assertTrue(logged("Linked to store \"Example Store\" (token cct_FAKE…)"));
        assertTokenNeverLogged();
    }

    @Test
    void a_failed_connect_keeps_the_server_unlinked() {
        settings.serverToken("");
        ConnectFailedException error = assertThrows(ConnectFailedException.class, () -> service.connect("WRNG-CODE"));

        assertEquals("link_code_invalid", error.errorType());
        assertNull(game.savedToken);
        assertFalse(service.isRunning());
    }

    @Test
    void nacks_are_final_and_never_retried_as_executions() throws Exception {
        settings.onlineOnly(false);
        api.enqueue("cmd_1", "give {steamid64}", "PlayerOne", null, null, "game_account");

        cycle();
        cycle();

        assertEquals(List.of(new LoggedNack("cmd_1", NackReasons.UNKNOWN_VARIABLE)), api.nackLog());
        assertEquals(State.FAILED, api.state("cmd_1"));
        assertTrue(game.executed().isEmpty());
    }

    // Hytale: identity type "hytale", the store username is the identity (backend player-identity.ts)

    @Test
    void hytale_online_only_sends_usernames_as_player_identities() throws Exception {
        game.joinNamed("PlayerOne");
        game.joinNamed("bob_2");
        api.enqueue("cmd_1", "give {player_id} Weapon_Sword_Iron", "PlayerOne", null, null, "hytale");

        cycle();

        assertEquals("PlayerOne,bob_2", api.requestsTo("/plugin/v2/commands").get(0).queryValue("players"));
        assertEquals(List.of("give PlayerOne Weapon_Sword_Iron"), game.executed());
        assertEquals(State.EXECUTED, api.state("cmd_1"));
    }

    @Test
    void hytale_online_players_are_matched_case_insensitively() throws Exception {
        settings.onlineOnly(false);
        game.joinNamed("PlayerOne");
        api.enqueue("cmd_1", "say hi {player_name}", "playerone", null, null, "hytale");

        cycle();

        assertEquals(List.of("say hi PlayerOne"), game.executed());
    }

    @Test
    void hytale_username_and_player_name_use_the_live_name() throws Exception {
        settings.onlineOnly(false); // the fake API filters players= case-sensitively
        game.joinNamed("PlayerOne");
        api.enqueue("cmd_1", "say thanks {player_name} / {username}", "playerone", null, null, "hytale");

        cycle();

        assertEquals(List.of("say thanks PlayerOne / PlayerOne"), game.executed());
    }

    @Test
    void hytale_offline_delivery_uses_the_store_username() throws Exception {
        settings.onlineOnly(false);
        api.enqueue("cmd_1", "perm group add {username} vip", "PlayerOne", null, null, "hytale");

        cycle();

        assertNull(api.requestsTo("/plugin/v2/commands").get(0).queryValue("players"));
        assertEquals(List.of("perm group add PlayerOne vip"), game.executed());
    }

    @Test
    void hytale_steamid64_is_an_unknown_variable() throws Exception {
        game.joinNamed("PlayerOne");
        api.enqueue("cmd_1", "give {steamid64}", "PlayerOne", null, null, "hytale");

        cycle();

        assertEquals(List.of(new LoggedNack("cmd_1", NackReasons.UNKNOWN_VARIABLE)), api.nackLog());
        assertTrue(game.executed().isEmpty());
    }

    @Test
    void a_hytale_player_who_logs_off_keeps_the_purchase_queued() throws Exception {
        api.enqueue("cmd_1", "give {player_id} Weapon_Sword_Iron", "PlayerOne", null, null, "hytale");
        game.joinNamed("PlayerOne");
        game.leave("PlayerOne");

        cycle();

        assertTrue(game.executed().isEmpty());
        assertEquals(State.PENDING, api.state("cmd_1"));

        game.joinNamed("PlayerOne");
        cycle();
        assertEquals(List.of("give PlayerOne Weapon_Sword_Iron"), game.executed());
    }

    @Test
    void user_agent_names_the_game_and_platform() throws Exception {
        cycle();
        assertEquals("CrafterConnector/1.0.0 (hytale; hytale)", api.requests().get(0).userAgent());
    }
}
