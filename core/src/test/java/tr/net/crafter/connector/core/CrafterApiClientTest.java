package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The protocol client against the fake API (C# CrafterApiClientTests). */
class CrafterApiClientTest {
    private static final String USER_AGENT = "CrafterConnector/1.0.0 (hytale; hytale)";
    private static final ServerInfo SERVER = new ServerInfo("Main", "203.0.113.10", 5520, "0.7.7", 32);

    private final FakeCrafterApi api = new FakeCrafterApi();
    private final ConnectorSettings settings = new ConnectorSettings()
            .apiUrl(api.baseUrl() + "/")
            .serverToken(FakeCrafterApi.ISSUED_TOKEN);
    private final CrafterApiClient client = new CrafterApiClient(() -> settings, USER_AGENT, httpClient());

    static HttpClient httpClient() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    @AfterEach
    void tearDown() {
        api.close();
    }

    private ConnectResult connect(String code) throws Exception {
        return client.connect(code, "hytale", "hytale", "1.0.0", SERVER);
    }

    private static List<Ack> oneAck() {
        return List.of(Ack.executed("cmd_1"));
    }

    @Test
    void connect_sends_the_registration_body_without_a_token() throws Exception {
        ConnectResult result = connect("K7QM-4XPD");

        assertEquals("srv_1", result.serverId());
        assertEquals(FakeCrafterApi.ISSUED_TOKEN, result.serverToken());
        assertEquals("hytale", result.identityType());
        assertEquals("Example Store", result.storeName());
        assertFalse(result.toString().contains(FakeCrafterApi.ISSUED_TOKEN));

        List<FakeCrafterApi.RecordedRequest> requests = api.requestsTo("/plugin/v2/connect");
        assertEquals(1, requests.size());
        FakeCrafterApi.RecordedRequest request = requests.get(0);
        assertEquals("POST", request.method());
        assertNull(request.authorization());
        assertEquals("application/json", request.contentType());
        Map<String, Object> body = request.json();
        assertEquals("K7QM-4XPD", body.get("code"));
        assertEquals("hytale", body.get("game"));
        assertEquals("hytale", body.get("platform"));
        assertEquals("1.0.0", body.get("pluginVersion"));
        assertEquals(2L, body.get("protocol"));
        assertEquals("http_poll", body.get("transport"));
        Map<String, Object> server = Json.object(body, "server");
        assertEquals("Main", server.get("name"));
        assertEquals("203.0.113.10", server.get("host"));
        assertEquals(5520L, server.get("port"));
        assertEquals("0.7.7", server.get("gameVersion"));
        assertEquals(32L, server.get("maxPlayers"));
    }

    @Test
    void connect_reports_the_api_error_type() {
        api.expiredCodes.add("OLD0-CODE");
        ConnectFailedException invalid = assertThrows(ConnectFailedException.class, () -> connect("NOPE-NOPE"));
        assertEquals("link_code_invalid", invalid.errorType());
        ConnectFailedException expired = assertThrows(ConnectFailedException.class, () -> connect("OLD0-CODE"));
        assertEquals("link_code_expired", expired.errorType());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "403|{\"type\":\"plan_limit_reached\"}|plan_limit_reached",
        "422|{\"type\":\"game_not_supported\"}|game_not_supported",
        "426|{\"type\":\"plugin_protocol_unsupported\",\"details\":{\"minVersion\":\"1.1.0\"}}|plugin_protocol_unsupported",
        "429|{}|http_429",
        "502|<html>bad gateway</html>|http_502",
    })
    void connect_maps_error_responses(int status, String body, String expected) {
        api.inject("/plugin/v2/connect", status, body);
        ConnectFailedException error = assertThrows(ConnectFailedException.class, () -> connect("K7QM-4XPD"));
        assertEquals(expected, error.errorType());
    }

    @Test
    void connect_rejects_a_response_without_a_token() {
        api.inject("/plugin/v2/connect", 200, "{\"serverId\":\"srv_1\"}");
        ConnectFailedException error = assertThrows(ConnectFailedException.class, () -> connect("K7QM-4XPD"));
        assertEquals("invalid_response", error.errorType());
    }

    @Test
    void every_other_call_sends_the_bearer_token_and_user_agent() throws Exception {
        client.poll(null, 0);
        client.sendAcks(oneAck(), List.of());
        client.sendEvents(List.of(new ConnectorEvent("heartbeat", Map.of("online", 0))));

        List<FakeCrafterApi.RecordedRequest> requests = api.requests();
        assertEquals(3, requests.size());
        for (FakeCrafterApi.RecordedRequest request : requests) {
            assertEquals("Bearer " + FakeCrafterApi.ISSUED_TOKEN, request.authorization());
            assertEquals(USER_AGENT, request.userAgent());
        }
    }

    @Test
    void poll_without_a_filter_omits_players() throws Exception {
        client.poll(null, 0);
        FakeCrafterApi.RecordedRequest request = api.requests().get(0);
        assertEquals("/plugin/v2/commands", request.path());
        assertEquals("50", request.queryValue("limit"));
        assertEquals("0", request.queryValue("wait"));
        assertNull(request.queryValue("players"));
    }

    @Test
    void poll_with_nobody_online_sends_an_empty_players_parameter() throws Exception {
        client.poll(List.of(), 0);
        assertEquals("", api.requests().get(0).queryValue("players"));
    }

    @Test
    void poll_sends_up_to_200_escaped_identities() throws Exception {
        List<String> players = new ArrayList<>();
        for (int i = 0; i < 250; i++) players.add(Long.toString(76561198000000000L + i));
        players.set(0, "Name With,Comma&Amp");
        client.poll(players, 0);
        FakeCrafterApi.RecordedRequest request = api.requests().get(0);
        assertFalse(request.rawQuery().contains("&Amp"));
        assertFalse(request.rawQuery().contains("+"), "spaces are %20 like .NET EscapeDataString");
        String[] sent = request.queryValue("players").split(",");
        // The comma inside a name splits it in two on the backend too
        assertEquals(201, sent.length);
        assertEquals("Name With", sent[0]);
        assertEquals("76561198000000199", sent[sent.length - 1]);
    }

    @Test
    void poll_sends_hytale_usernames_as_identities() throws Exception {
        client.poll(List.of("Alice_01", "bob"), 0);
        assertEquals("Alice_01,bob", api.requests().get(0).queryValue("players"));
    }

    @ParameterizedTest
    @CsvSource({"0,0", "10,10", "25,25", "60,25", "-3,0"})
    void poll_clamps_the_long_poll_wait(int requested, String sent) throws Exception {
        client.poll(null, requested);
        assertEquals(sent, api.requests().get(0).queryValue("wait"));
    }

    @Test
    void poll_parses_commands_from_the_protocol_payload() throws Exception {
        api.inject("/plugin/v2/commands", 200,
                "{\"commands\":[{\"commandId\":\"cmd_3f6c\",\"command\":\"give PlayerOne Weapon_Sword_Iron\","
                        + "\"player\":\"PlayerOne\",\"identity\":{\"type\":\"hytale\",\"value\":\"PlayerOne\"},"
                        + "\"requireOnline\":true,\"connector\":{\"type\":\"discord\"},\"extra\":1}],\"nextPollMs\":0}");

        List<PendingCommand> commands = client.poll(null, 0);
        assertEquals(1, commands.size());
        PendingCommand command = commands.get(0);
        assertEquals("cmd_3f6c", command.commandId());
        assertEquals("give PlayerOne Weapon_Sword_Iron", command.command());
        assertEquals("PlayerOne", command.player());
        assertEquals("hytale", command.identity().type());
        assertEquals("PlayerOne", command.identity().value());
        assertEquals(Boolean.TRUE, command.requireOnline());
        assertNotNull(command.connector());
    }

    @Test
    void poll_treats_a_null_connector_and_missing_flags_as_absent() throws Exception {
        api.inject("/plugin/v2/commands", 200,
                "{\"commands\":[{\"commandId\":\"cmd_1\",\"command\":\"say hi\",\"player\":null,\"identity\":null,\"connector\":null}]}");
        PendingCommand command = client.poll(null, 0).get(0);
        assertNull(command.connector());
        assertNull(command.identity());
        assertNull(command.requireOnline());
        assertNull(command.playerId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"commands\":null}", "{\"commands\":[]}"})
    void poll_treats_a_missing_list_as_empty(String body) throws Exception {
        api.inject("/plugin/v2/commands", 200, body);
        assertTrue(client.poll(null, 0).isEmpty());
    }

    @Test
    void unauthorized_means_the_token_was_revoked() {
        api.validToken = "cct_some_other_token";
        assertThrows(TokenRevokedException.class, () -> client.poll(null, 0));
        assertThrows(TokenRevokedException.class, () -> client.sendAcks(oneAck(), List.of()));
    }

    @Test
    void too_many_requests_is_rate_limited() {
        api.inject("/plugin/v2/commands", 429, "{\"type\":\"rate_limited\"}");
        assertThrows(RateLimitedException.class, () -> client.poll(null, 0));
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 502, 503, 404})
    void other_failures_are_api_errors_without_the_token(int status) {
        api.inject("/plugin/v2/acks", status, "oops");
        CrafterApiException error = assertThrows(CrafterApiException.class, () -> client.sendAcks(oneAck(), List.of()));
        assertFalse(error instanceof TokenRevokedException);
        assertTrue(error.getMessage().contains(Integer.toString(status)));
        assertFalse(error.getMessage().contains(FakeCrafterApi.ISSUED_TOKEN));
    }

    @Test
    void acks_and_nacks_use_the_protocol_shape() throws Exception {
        client.sendAcks(oneAck(), List.of(new Nack("cmd_2", NackReasons.UNSAFE_VARIABLE)));

        Map<String, Object> body = api.requestsTo("/plugin/v2/acks").get(0).json();
        @SuppressWarnings("unchecked")
        Map<String, Object> ack = (Map<String, Object>) Json.array(body, "acks").get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> nack = (Map<String, Object>) Json.array(body, "nacks").get(0);
        assertEquals("cmd_1", ack.get("commandId"));
        assertEquals("executed", ack.get("status"));
        assertEquals("cmd_2", nack.get("commandId"));
        assertEquals("unsafe_variable", nack.get("reason"));
    }

    @Test
    void nothing_to_ack_sends_nothing() throws Exception {
        client.sendAcks(List.of(), List.of());
        client.sendEvents(List.of());
        assertEquals(0, api.requestCount());
    }

    @Test
    void events_use_the_protocol_shape() throws Exception {
        client.sendEvents(List.of(
                new ConnectorEvent("hello", Map.of("protocol", 2)),
                new ConnectorEvent("heartbeat", Map.of("online", 3, "maxPlayers", 32))));

        assertEquals(List.of("hello", "heartbeat"), api.eventNames());
        assertEquals(2L, api.events().get(0).data().get("protocol"));
        assertEquals(3L, api.events().get(1).data().get("online"));
        assertEquals(32L, api.events().get(1).data().get("maxPlayers"));
    }

    @Test
    void network_failures_surface_as_api_errors() {
        api.injectNetworkErrors("/plugin/v2/commands", 10);
        CrafterApiException error = assertThrows(CrafterApiException.class, () -> client.poll(null, 0));
        assertFalse(error instanceof TokenRevokedException);
        assertFalse(error.getMessage().contains(FakeCrafterApi.ISSUED_TOKEN));
    }

    @Test
    void an_unreachable_host_is_an_api_error() {
        ConnectorSettings closed = new ConnectorSettings().apiUrl("http://127.0.0.1:1").serverToken("cct_x");
        CrafterApiClient offline = new CrafterApiClient(() -> closed, USER_AGENT, httpClient());
        assertThrows(CrafterApiException.class, () -> offline.poll(null, 0));
    }
}
