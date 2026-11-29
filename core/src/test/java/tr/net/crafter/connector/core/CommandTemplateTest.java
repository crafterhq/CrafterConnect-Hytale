package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** Connector variables (C# CommandTemplateTests, backend section 5). */
class CommandTemplateTest {
    private static final String STEAM = "76561198000000001";

    private static PendingCommand steamCommand(String template) {
        return new PendingCommand("cmd_1", template, STEAM, new CommandIdentity("steam64", STEAM), null, null);
    }

    private static PendingCommand hytaleCommand(String template, String username) {
        return new PendingCommand("cmd_1", template, username, new CommandIdentity("hytale", username), null, null);
    }

    private static CommandTemplate.Rendered render(PendingCommand command, OnlinePlayer online) {
        return CommandTemplate.render(command.command(), CommandTemplate.values(command, online));
    }

    @Test
    void fills_steamid64_and_player_id() {
        CommandTemplate.Rendered rendered = render(steamCommand("css_addvip {steamid64} 30; say {player_id}"), null);
        assertNull(rendered.failure());
        assertEquals("css_addvip " + STEAM + " 30; say " + STEAM, rendered.command());
    }

    @Test
    void leaves_unknown_tokens_and_console_braces_alone() {
        CommandTemplate.Rendered rendered = render(steamCommand("give {steamid64} {item} {\"a\":1} {} {UPPER}"), null);
        assertNull(rendered.failure());
        assertEquals("give " + STEAM + " {item} {\"a\":1} {} {UPPER}", rendered.command());
    }

    @Test
    void replaces_in_one_pass_without_rescanning_values() {
        CommandTemplate.Rendered rendered = render(steamCommand("say {username}"), new OnlinePlayer(STEAM, "{steamid64}", null));
        assertNull(rendered.failure());
        assertEquals("say {steamid64}", rendered.command());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Bad\"Name", "Bad'Name", "x;quit", "back\\slash", "line\nbreak", "carriage\rreturn", "tab\there",
        "nul\0char", "nel\u0085name", "ls name", "ps name", "del\u007fname", "esc\u001bname",
    })
    void rejects_unsafe_values(String name) {
        CommandTemplate.Rendered rendered = render(steamCommand("say {player_name}"), new OnlinePlayer(STEAM, name, null));
        assertNull(rendered.command());
        assertEquals(NackReasons.UNSAFE_VARIABLE, rendered.failure());
    }

    @Test
    void rejects_an_empty_value() {
        CommandTemplate.Rendered rendered = render(steamCommand("say {player_name}"), new OnlinePlayer(STEAM, "", null));
        assertNull(rendered.command());
        assertEquals(NackReasons.UNSAFE_VARIABLE, rendered.failure());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Player One", "Ünal_Çağrı", "[TAG]name-1.2"})
    void accepts_ordinary_names(String name) {
        CommandTemplate.Rendered rendered = render(steamCommand("say {player_name}"), new OnlinePlayer(STEAM, name, null));
        assertNull(rendered.failure());
        assertEquals("say " + name, rendered.command());
    }

    @Test
    void a_variable_without_a_value_on_this_game_is_unknown_variable() {
        // {userid} exists only on CS2 and only for online players
        CommandTemplate.Rendered rendered = render(steamCommand("css_kick #{userid}"), new OnlinePlayer(STEAM, "A", null));
        assertNull(rendered.command());
        assertEquals(NackReasons.UNKNOWN_VARIABLE, rendered.failure());
    }

    @Test
    void steamid64_is_unknown_for_non_steam_identities() {
        PendingCommand command = new PendingCommand("cmd_1", "give {steamid64}", "PlayerOne",
                new CommandIdentity("game_account", "PlayerOne"), null, null);
        CommandTemplate.Rendered rendered = render(command, null);
        assertNull(rendered.command());
        assertEquals(NackReasons.UNKNOWN_VARIABLE, rendered.failure());
    }

    @Test
    void values_use_the_live_name_when_online_and_the_identity_otherwise() {
        PendingCommand command = steamCommand("x");
        Map<String, String> offline = CommandTemplate.values(command, null);
        assertEquals(STEAM, offline.get("player_id"));
        assertEquals(STEAM, offline.get("steamid64"));
        assertEquals(STEAM, offline.get("username"));
        assertNull(offline.get("player_name"));
        assertNull(offline.get("userid"));

        Map<String, String> online = CommandTemplate.values(command, new OnlinePlayer(STEAM, "Live", "7"));
        assertEquals("Live", online.get("username"));
        assertEquals("Live", online.get("player_name"));
        assertEquals("7", online.get("userid"));
    }

    @Test
    void values_fall_back_to_player_when_identity_is_missing() {
        PendingCommand command = new PendingCommand("cmd_1", "x", "PlayerOne", null, null, null);
        Map<String, String> values = CommandTemplate.values(command, null);
        assertEquals("PlayerOne", values.get("player_id"));
        assertNull(values.get("steamid64"));
        assertEquals("PlayerOne", values.get("username"));
    }

    @Test
    void hytale_values_use_the_username_identity() {
        PendingCommand command = hytaleCommand("x", "PlayerOne");
        Map<String, String> offline = CommandTemplate.values(command, null);
        assertEquals("PlayerOne", offline.get("player_id"));
        assertNull(offline.get("steamid64"));
        assertEquals("PlayerOne", offline.get("username"));

        Map<String, String> online = CommandTemplate.values(command, OnlinePlayer.named("playerone"));
        assertEquals("playerone", online.get("player_name"));
        assertNull(online.get("userid"));
    }

    @Test
    void a_hytale_identity_with_a_quote_is_unsafe() {
        CommandTemplate.Rendered rendered = render(hytaleCommand("give {player_id} Sword", "x\" op"), null);
        assertNull(rendered.command());
        assertEquals(NackReasons.UNSAFE_VARIABLE, rendered.failure());
    }

    @ParameterizedTest
    @CsvSource({
        "76561198000000001, true",
        "76561197960287930, true",
        "7656119800000000, false",
        "765611980000000011, false",
        "12345678901234567, false",
        "7656119800000000a, false",
        "' 76561198000000001', false",
    })
    void validates_steamid64(String value, boolean valid) {
        assertEquals(valid, CommandTemplate.isValidSteamId64(value));
    }

    @ParameterizedTest
    @NullAndEmptySource
    void null_and_empty_are_not_steamid64(String value) {
        assertEquals(false, CommandTemplate.isValidSteamId64(value));
    }

    @ParameterizedTest
    @CsvSource({
        "say {player_name}, true",
        "kick #{userid}, true",
        "give {steamid64} {username}, false",
        "say {player_name_x}, false",
        "plain, false",
    })
    void detects_variables_that_need_the_player_online(String template, boolean uses) {
        assertEquals(uses, CommandTemplate.uses(template, CommandTemplate.ONLINE_VARIABLES));
    }

    @Test
    void render_with_no_tokens_returns_the_template() {
        CommandTemplate.Rendered rendered = CommandTemplate.render("status", Map.of());
        assertNull(rendered.failure());
        assertEquals("status", rendered.command());
    }
}
