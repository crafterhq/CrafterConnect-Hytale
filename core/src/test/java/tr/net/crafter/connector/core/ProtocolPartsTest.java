package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Envelope, welcome, outbox, presence and the command processor (protocol section 9). */
class ProtocolPartsTest {
    private final FakeGame game = new FakeGame();

    @AfterEach
    void tearDown() {
        game.close();
    }

    // Envelope (9.2)

    @Test
    void envelope_round_trips_and_leaves_out_empty_re_and_name() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("online", 3);
        String json = new Envelope("ping", "c1", 1764500025000L, null, null, data).toJson();

        Map<String, Object> raw = Json.parseObject(json);
        assertEquals(3L, raw.get("v"));
        assertFalse(raw.containsKey("re"));
        assertFalse(raw.containsKey("name"));
        Envelope parsed = Envelope.parse(json);
        assertEquals("ping", parsed.type());
        assertEquals("c1", parsed.id());
        assertEquals(1764500025000L, parsed.ts());
        assertEquals(3L, parsed.data().get("online"));
    }

    @Test
    void envelope_ignores_unknown_fields_and_defaults_missing_data() {
        Envelope parsed = Envelope.parse("{\"v\":3,\"type\":\"pong\",\"id\":\"s1\",\"re\":\"c9\",\"extra\":{\"x\":1}}");
        assertEquals("pong", parsed.type());
        assertEquals("c9", parsed.re());
        assertNull(parsed.name());
        assertTrue(parsed.data().isEmpty());
        assertEquals(0L, parsed.ts());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"v\":2,\"type\":\"ping\",\"id\":\"a\"}",
        "{\"type\":\"ping\",\"id\":\"a\"}",
        "{\"v\":3,\"id\":\"a\"}",
        "{\"v\":3,\"type\":\"ping\"}",
        "[1,2]",
        "not json"
    })
    void envelope_rejects_messages_that_are_not_protocol_3(String text) {
        assertThrows(Json.JsonException.class, () -> Envelope.parse(text));
    }

    @Test
    void message_ids_follow_the_protocol_pattern() {
        assertTrue(Envelope.isValidId("c1"));
        assertTrue(Envelope.isValidId("s_01HF8Q2V3T:x.y-z"));
        assertFalse(Envelope.isValidId(""));
        assertFalse(Envelope.isValidId("a b"));
        assertFalse(Envelope.isValidId("x".repeat(65)));
    }

    // Welcome (9.4)

    @Test
    void welcome_reads_capabilities_timers_and_limits() {
        Map<String, Object> data = Json.parseObject("{\"sessionId\":\"ws_1\",\"identityType\":\"hytale\","
                + "\"capabilities\":[\"players\",\"server_status\"],\"heartbeat\":{\"intervalMs\":20000,\"timeoutMs\":60000},"
                + "\"limits\":{\"maxMessageBytes\":32768,\"maxBatch\":50,\"maxInflightCommands\":10,\"ratePerSecond\":5,"
                + "\"burst\":10,\"requestTimeoutMs\":5000}}");
        Welcome welcome = Welcome.fromData(data);

        assertEquals("ws_1", welcome.sessionId());
        assertEquals("hytale", welcome.identityType());
        assertEquals(Set.of("players", "server_status"), welcome.capabilities());
        assertTrue(welcome.accepted("players"));
        assertFalse(welcome.accepted("player_online"));
        assertEquals(20_000, welcome.heartbeatIntervalMs());
        assertEquals(60_000, welcome.heartbeatTimeoutMs());
        assertEquals(32_768, welcome.maxMessageBytes());
        assertEquals(50, welcome.maxBatch());
        assertEquals(5, welcome.ratePerSecond());
        assertEquals(10, welcome.burst());
        assertEquals(5_000, welcome.requestTimeoutMs());
    }

    @Test
    void welcome_falls_back_to_protocol_defaults() {
        Welcome welcome = Welcome.fromData(Json.parseObject("{\"heartbeat\":{\"intervalMs\":-1},\"limits\":{\"maxBatch\":\"x\"}}"));
        assertEquals(25_000, welcome.heartbeatIntervalMs());
        assertEquals(75_000, welcome.heartbeatTimeoutMs());
        assertEquals(65_536, welcome.maxMessageBytes());
        assertEquals(100, welcome.maxBatch());
        assertEquals(20, welcome.ratePerSecond());
        assertEquals(60, welcome.burst());
        assertEquals(10_000, welcome.requestTimeoutMs());
        assertTrue(welcome.capabilities().isEmpty());
    }

    // Outbox (9.5)

    @Test
    void outbox_entries_leave_only_after_confirmation() {
        AckOutbox outbox = new AckOutbox();
        outbox.ack("cmd_1");
        outbox.nack("cmd_2", NackReasons.COMMAND_FAILED);

        AckOutbox.Batch batch = outbox.take(100, 100);
        assertEquals(1, batch.acks().size());
        assertEquals(1, batch.nacks().size());
        assertTrue(outbox.take(100, 100).isEmpty(), "entries in a send are not taken twice");
        assertFalse(outbox.hasUnsent());

        outbox.release(batch);
        assertTrue(outbox.hasUnsent());
        AckOutbox.Batch again = outbox.take(100, 100);
        assertEquals("cmd_1", again.acks().get(0).commandId());
        outbox.confirm(again);
        assertEquals(0, outbox.size());
    }

    @Test
    void outbox_batches_respect_the_limits_and_keep_order() {
        AckOutbox outbox = new AckOutbox();
        for (int i = 1; i <= 250; i++) outbox.ack("cmd_" + i);

        AckOutbox.Batch first = outbox.take(100, 100);
        AckOutbox.Batch second = outbox.take(100, 100);
        AckOutbox.Batch third = outbox.take(100, 100);
        assertEquals(100, first.acks().size());
        assertEquals("cmd_1", first.acks().get(0).commandId());
        assertEquals("cmd_101", second.acks().get(0).commandId());
        assertEquals(50, third.acks().size());
        outbox.confirm(second);
        assertEquals(150, outbox.size());
    }

    @Test
    void the_same_command_acked_twice_is_two_entries() {
        AckOutbox outbox = new AckOutbox();
        outbox.ack("cmd_1");
        AckOutbox.Batch first = outbox.take(100, 100);
        outbox.ack("cmd_1");
        AckOutbox.Batch second = outbox.take(100, 100);
        assertEquals(1, second.acks().size());
        outbox.confirm(first);
        assertEquals(1, outbox.size());
        outbox.confirm(second);
        assertEquals(0, outbox.size());
    }

    // Presence (9.7)

    @Test
    void presence_reports_joins_and_quits_once() {
        PlayerPresence presence = new PlayerPresence();
        OnlinePlayer alice = OnlinePlayer.named("Alice");
        OnlinePlayer bob = OnlinePlayer.named("Bob");

        List<PlayerPresence.Change> first = presence.reconcile(List.of(alice, bob));
        assertEquals(List.of(new PlayerPresence.Change(true, alice), new PlayerPresence.Change(true, bob)), first);
        assertTrue(presence.reconcile(List.of(alice, bob)).isEmpty());
        assertEquals(List.of(new PlayerPresence.Change(false, alice)), presence.reconcile(List.of(bob)));

        presence.reset(List.of(alice));
        assertTrue(presence.reconcile(List.of(alice)).isEmpty());
    }

    @Test
    void presence_uses_steam_ids_when_the_game_has_them() {
        OnlinePlayer player = new OnlinePlayer("76561198000000001", "Alice", "3");
        assertEquals("76561198000000001", PlayerPresence.identityOf(player));
        assertEquals("Alice", PlayerPresence.identityOf(OnlinePlayer.named("Alice")));
    }

    // Command processor (9.5: journal + in-flight set)

    @Test
    void a_command_running_on_one_transport_is_not_started_by_the_other() throws Exception {
        AckOutbox outbox = new AckOutbox();
        CommandProcessor processor = new CommandProcessor(game, new ExecutedJournal(game.dataDirectory()), outbox);
        ConnectorSettings settings = new ConnectorSettings().onlineOnly(false);
        PendingCommand command = new PendingCommand("cmd_1", "say once", null, null, null, null);
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        game.onExecute = line -> {
            running.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
        };
        AtomicReference<CommandProcessor.Result> first = new AtomicReference<>();
        Thread http = new Thread(() -> {
            try {
                first.set(processor.process(command, List.of(), settings));
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
        http.start();
        assertTrue(running.await(5, TimeUnit.SECONDS));

        assertTrue(processor.isInFlight("cmd_1"));
        assertEquals(CommandProcessor.Result.IN_FLIGHT, processor.process(command, List.of(), settings));
        release.countDown();
        http.join(5000);

        assertEquals(CommandProcessor.Result.EXECUTED, first.get());
        assertEquals(CommandProcessor.Result.DUPLICATE, processor.process(command, List.of(), settings));
        assertEquals(List.of("say once"), game.executed());
        assertEquals(2, outbox.size(), "executed + duplicate ack");
    }

    @Test
    void a_held_command_is_kept_once_and_released_when_it_runs() throws Exception {
        CommandProcessor processor = new CommandProcessor(game, new ExecutedJournal(game.dataDirectory()), new AckOutbox());
        ConnectorSettings settings = new ConnectorSettings().onlineOnly(true);
        PendingCommand command = new PendingCommand("cmd_1", "give {player_id} sword", "PlayerOne",
                new CommandIdentity("hytale", "PlayerOne"), null, null);

        assertEquals(CommandProcessor.Result.HELD, processor.process(command, List.of(), settings));
        assertEquals(CommandProcessor.Result.HELD, processor.process(command, List.of(), settings));
        assertEquals(1, processor.held().size());

        assertEquals(CommandProcessor.Result.EXECUTED,
                processor.process(command, List.of(OnlinePlayer.named("PlayerOne")), settings));
        assertTrue(processor.held().isEmpty());
        assertEquals(List.of("give PlayerOne sword"), game.executed());
    }

    @Test
    void a_busy_game_keeps_the_command_for_a_retry() {
        CommandProcessor processor = new CommandProcessor(game, new ExecutedJournal(game.dataDirectory()), new AckOutbox());
        PendingCommand command = new PendingCommand("cmd_1", "say later", null, null, null, null);
        game.busy = true;

        assertThrows(GameBusyException.class, () -> processor.process(command, List.of(), new ConnectorSettings()));
        assertEquals(List.of(command), processor.held());
        assertFalse(processor.isInFlight("cmd_1"));
    }

    // Linked Hytale accounts (#674): identity hytale_uuid, {player_uuid}

    private static final String UUID = "0f8e2c1a-5b7d-4c3e-9a10-2b3c4d5e6f70";

    private CommandProcessor processor(AckOutbox outbox) {
        return new CommandProcessor(game, new ExecutedJournal(game.dataDirectory()), outbox);
    }

    @Test
    void a_linked_buyer_is_matched_by_uuid_and_the_uuid_variable_is_filled() throws Exception {
        PendingCommand command = new PendingCommand("cmd_1", "give {username} sword # {player_uuid} {player_id}", "PlayerOne",
                new CommandIdentity("hytale_uuid", UUID.toUpperCase().replace("-", "")), null, null);
        List<OnlinePlayer> online = List.of(OnlinePlayer.hytale("PlayerOne_Renamed", UUID));

        assertEquals(CommandProcessor.Result.EXECUTED,
                processor(new AckOutbox()).process(command, online, new ConnectorSettings().onlineOnly(true)));
        assertEquals(List.of("give PlayerOne_Renamed sword # " + UUID + " " + UUID.toUpperCase().replace("-", "")),
                game.executed());
    }

    @Test
    void a_linked_buyer_is_not_matched_by_name_when_the_uuid_differs() throws Exception {
        PendingCommand command = new PendingCommand("cmd_1", "give {username} sword", "PlayerOne",
                new CommandIdentity("hytale_uuid", UUID), null, null);
        List<OnlinePlayer> impostor = List.of(OnlinePlayer.hytale("PlayerOne", "11111111-2222-3333-4444-555555555555"));

        assertEquals(CommandProcessor.Result.HELD,
                processor(new AckOutbox()).process(command, impostor, new ConnectorSettings().onlineOnly(true)));
        assertTrue(game.executed().isEmpty());
    }

    @Test
    void a_linked_buyer_offline_with_online_only_off_runs_with_the_stored_username() throws Exception {
        PendingCommand command = new PendingCommand("cmd_1", "perm add {username} vip {player_uuid}", "PlayerOne",
                new CommandIdentity("hytale_uuid", UUID), null, null);

        assertEquals(CommandProcessor.Result.EXECUTED,
                processor(new AckOutbox()).process(command, List.of(), new ConnectorSettings().onlineOnly(false)));
        assertEquals(List.of("perm add PlayerOne vip " + UUID), game.executed());
    }

    @Test
    void the_uuid_of_an_unlinked_buyer_waits_for_the_player() throws Exception {
        CommandProcessor processor = processor(new AckOutbox());
        ConnectorSettings offline = new ConnectorSettings().onlineOnly(false);
        PendingCommand command = new PendingCommand("cmd_1", "whitelist add {player_uuid}", "PlayerOne",
                new CommandIdentity("hytale", "PlayerOne"), null, null);

        assertEquals(CommandProcessor.Result.HELD, processor.process(command, List.of(), offline));
        assertEquals(CommandProcessor.Result.EXECUTED,
                processor.process(command, List.of(OnlinePlayer.hytale("playerone", UUID)), offline));
        assertEquals(List.of("whitelist add " + UUID), game.executed());
    }

    @Test
    void the_uuid_variable_is_unknown_on_games_without_uuids() throws Exception {
        AckOutbox outbox = new AckOutbox();
        PendingCommand command = new PendingCommand("cmd_1", "say {player_uuid}", "76561198000000001",
                new CommandIdentity("steam64", "76561198000000001"), null, null);

        assertEquals(CommandProcessor.Result.NACKED, processor(outbox).process(command,
                List.of(new OnlinePlayer("76561198000000001", "Alice", null)), new ConnectorSettings()));
        assertEquals(NackReasons.UNKNOWN_VARIABLE, outbox.take(10, 10).nacks().get(0).reason());
    }

    @Test
    void uuids_are_normalized() {
        assertEquals(UUID, OnlinePlayer.normalizeUuid(UUID.toUpperCase().replace("-", "")));
        assertEquals(UUID, OnlinePlayer.normalizeUuid(" " + UUID + " "));
        assertNull(OnlinePlayer.normalizeUuid("not-a-uuid"));
        assertNull(OnlinePlayer.normalizeUuid(null));
    }

    // URLs (9.1)

    @Test
    void the_websocket_url_is_derived_from_the_api_url() {
        assertEquals("wss://api.crafter.net.tr/website/plugin/wss?protocol=3",
                DeliveryService.webSocketUrl(new ConnectorSettings()));
        assertEquals("ws://127.0.0.1:8080/website/plugin/wss?protocol=3",
                DeliveryService.webSocketUrl(new ConnectorSettings().apiUrl("http://127.0.0.1:8080/")));
        assertEquals("wss://example.test/ws", DeliveryService.webSocketUrl(new ConnectorSettings().wsUrl(" wss://example.test/ws ")));
    }

    @Test
    void the_transport_setting_accepts_only_auto_and_http() {
        assertEquals("auto", new ConnectorSettings().transport());
        assertEquals("http", new ConnectorSettings().transport(" HTTP ").transport());
        assertEquals("auto", new ConnectorSettings().transport("carrier-pigeon").transport());
        assertEquals("auto", new ConnectorSettings().transport(null).transport());
    }
}
