package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** In-game account linking (#674) against the fake plugin endpoints. */
class PlayerLinkFlowTest {
    private static final String UUID = "0f8e2c1a-5b7d-4c3e-9a10-2b3c4d5e6f70";

    private final FakeCrafterApi api = new FakeCrafterApi();
    private final FakeGame game = new FakeGame();
    private final ConnectorSettings settings = new ConnectorSettings()
            .apiUrl(api.baseUrl())
            .serverToken(FakeCrafterApi.ISSUED_TOKEN);
    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final DeliveryService service = new DeliveryService(game, () -> settings, CrafterApiClientTest.httpClient());
    private final PlayerLinkFlow flow = new PlayerLinkFlow(service, clock::get);

    @AfterEach
    void tearDown() {
        service.close();
        api.close();
        game.close();
    }

    @Test
    void link_shows_the_code_and_its_expiry() {
        List<String> lines = flow.requestCode(UUID, "PlayerOne");

        assertEquals(List.of(
                "[Crafter] Your link code: " + FakeCrafterApi.LINK_CODE,
                "[Crafter] Enter it on the store website while signed in. It expires in 10 minutes."), lines);
        FakeCrafterApi.RecordedRequest request = api.requestsTo("/plugin/v2/hytale/link-codes").get(0);
        assertEquals("Bearer " + FakeCrafterApi.ISSUED_TOKEN, request.authorization());
        assertEquals(Map.of("uuid", UUID, "username", "PlayerOne"), request.json());
        for (String line : game.logs()) assertFalse(line.contains(FakeCrafterApi.LINK_CODE), "codes are never logged");
    }

    @Test
    void an_already_linked_player_gets_no_code() {
        api.playerAlreadyLinked = true;
        assertEquals(List.of("[Crafter] Your account is already linked to a store account."), flow.requestCode(UUID, "PlayerOne"));
    }

    @Test
    void claiming_a_website_code_links_the_account() {
        List<String> lines = flow.claimCode(" web-234 ", UUID, "PlayerOne");

        assertEquals(List.of("[Crafter] Your account is now linked to the store account example."), lines);
        Map<String, Object> body = api.requestsTo("/plugin/v2/hytale/link-codes/claim").get(0).json();
        assertEquals("web-234", body.get("code"));
        assertEquals(UUID, body.get("uuid"));
        assertEquals("PlayerOne", body.get("username"));
    }

    @Test
    void a_wrong_website_code_is_explained() {
        assertEquals(List.of("[Crafter] That code is not valid or has expired. Get a new code on the store website."),
                flow.claimCode("ZZZZZZ", UUID, "PlayerOne"));
    }

    @Test
    void an_empty_or_huge_code_is_refused_without_a_request() {
        assertEquals(1, flow.claimCode("   ", UUID, "PlayerOne").size());
        assertEquals(1, flow.claimCode("X".repeat(33), UUID, "PlayerOne").size());
        assertTrue(api.requests().isEmpty());
    }

    @Test
    void requests_are_limited_per_player() {
        flow.requestCode(UUID, "PlayerOne");
        assertEquals(List.of("[Crafter] Please wait a few seconds and try again."), flow.requestCode(UUID, "PlayerOne"));
        assertEquals(1, api.requestsTo("/plugin/v2/hytale/link-codes").size());

        clock.addAndGet(PlayerLinkFlow.COOLDOWN_MS);
        flow.requestCode(UUID, "PlayerOne");
        assertEquals(2, api.requestsTo("/plugin/v2/hytale/link-codes").size());
    }

    @Test
    void an_unlinked_server_says_so_without_a_request() {
        settings.serverToken("");
        assertEquals(List.of("[Crafter] This server is not linked to a store yet."), flow.requestCode(UUID, "PlayerOne"));
        assertTrue(api.requests().isEmpty());
    }

    @Test
    void a_revoked_token_and_an_unreachable_store_are_explained() {
        api.validToken = "cct_other";
        assertEquals(List.of("[Crafter] This server is not linked to a store."), flow.requestCode(UUID, "PlayerOne"));

        api.validToken = FakeCrafterApi.ISSUED_TOKEN;
        clock.addAndGet(PlayerLinkFlow.COOLDOWN_MS);
        api.injectNetworkErrors("/plugin/v2/hytale/link-codes", 3);
        assertEquals(List.of("[Crafter] Could not reach the store. Try again later."), flow.requestCode(UUID, "PlayerOne"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "400|{\"type\":\"hytale_player_invalid\"}|[Crafter] Your account could not be read. Rejoin the server and try again.",
        "403|{\"type\":\"hytale_server_not_hytale\"}|[Crafter] This server is not registered for account linking in the store.",
        "409|{\"type\":\"hytale_already_linked\"}|[Crafter] This account is already linked to another store account.",
        "429|{\"type\":\"hytale_link_rate_limited\"}|[Crafter] Too many attempts. Try again in a minute.",
        "503|<html>unavailable</html>|[Crafter] Account linking is not available right now. Try again later.",
    })
    void backend_errors_become_player_messages(int status, String body, String expected) {
        api.inject("/plugin/v2/hytale/link-codes", status, body);
        assertEquals(List.of(expected), flow.requestCode(UUID, "PlayerOne"));
    }

    @Test
    void an_unusable_player_identity_is_refused_locally() {
        assertEquals(List.of("[Crafter] Your account could not be read. Rejoin the server and try again."), flow.requestCode(null, "PlayerOne"));
        assertEquals(List.of("[Crafter] Your account could not be read. Rejoin the server and try again."), flow.requestCode(UUID, " "));
        assertTrue(api.requests().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"600,10 minutes", "60,1 minute", "45,45 seconds", "1,1 second", "150,2 minutes", "0,a few minutes"})
    void expiry_is_written_for_people(int seconds, String expected) {
        assertEquals(expected, PlayerLinkFlow.expiryText(seconds));
    }

    @Test
    void the_api_client_parses_the_link_contract() throws Exception {
        PlayerLinkCode code = service.requestLinkCode(UUID, "PlayerOne");
        assertTrue(code.issued());
        assertEquals(FakeCrafterApi.LINK_CODE, code.code());
        assertEquals("2026-12-01T12:10:00.000Z", code.expiresAt());
        assertEquals(600, code.expiresInSeconds());
        assertFalse(code.toString().contains(FakeCrafterApi.LINK_CODE), "toString never prints the code");

        PlayerLinkResult result = service.claimLinkCode(FakeCrafterApi.WEB_CODE, UUID, "PlayerOne");
        assertTrue(result.linked());
        assertEquals("example", result.storeUsername());
    }
}
