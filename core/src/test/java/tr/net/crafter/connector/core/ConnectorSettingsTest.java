package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** C# ConnectorSettingsTests. */
class ConnectorSettingsTest {
    @ParameterizedTest
    @CsvSource(value = {
        "https://api.crafter.net.tr|https://api.crafter.net.tr",
        "https://dev-api.example.test/|https://dev-api.example.test",
        "'  https://dev-api.example.test//  '|https://dev-api.example.test",
        "''|https://api.crafter.net.tr",
        "'   '|https://api.crafter.net.tr",
    }, delimiter = '|')
    void normalizes_the_api_url(String configured, String expected) {
        assertEquals(expected, new ConnectorSettings().apiUrl(configured).normalizedApiUrl());
    }

    @org.junit.jupiter.api.Test
    void a_null_api_url_is_the_default() {
        assertEquals(ConnectorSettings.DEFAULT_API_URL, new ConnectorSettings().apiUrl(null).normalizedApiUrl());
    }

    @ParameterizedTest
    @CsvSource({"0,5", "4,5", "5,5", "10,10", "-3,5"})
    void poll_interval_has_a_five_second_minimum(int configured, int expected) {
        assertEquals(expected, new ConnectorSettings().pollIntervalSeconds(configured).effectivePollSeconds());
    }

    @ParameterizedTest
    @CsvSource({"-1,0", "0,0", "250,250"})
    void command_delay_is_never_negative(int configured, int expected) {
        assertEquals(expected, new ConnectorSettings().commandDelayMs(configured).effectiveCommandDelayMs());
    }

    @Test
    void defaults_match_the_protocol() {
        ConnectorSettings settings = new ConnectorSettings();
        assertEquals("https://api.crafter.net.tr", settings.apiUrl());
        assertEquals("", settings.serverToken());
        assertEquals(10, settings.pollIntervalSeconds());
        assertTrue(settings.onlineOnly());
        assertEquals(250, settings.commandDelayMs());
        assertFalse(settings.debug());
    }

    @ParameterizedTest
    @CsvSource(value = {
        "NULL|NULL|''",
        "NULL|cct_saved|cct_saved",
        "''|cct_saved|cct_saved",
        "'   '|cct_saved|cct_saved",
        "' cct_pasted '|cct_saved|cct_pasted",
        "cct_pasted|NULL|cct_pasted",
    }, delimiter = '|', nullValues = "NULL")
    void a_pasted_token_wins_over_the_saved_one(String configured, String saved, String expected) {
        assertEquals(expected, ConnectorSettings.resolveToken(configured, saved));
    }

    @ParameterizedTest
    @CsvSource(value = {
        "NULL|(none)",
        "''|(none)",
        "cct_|cct_…",
        "cct_Ab12CDEFsecret|cct_Ab12…",
    }, delimiter = '|', nullValues = "NULL")
    void only_the_first_eight_token_characters_are_shown(String token, String expected) {
        assertEquals(expected, DeliveryService.tokenPrefix(token));
    }

    @Test
    void settings_never_print_the_token() {
        String text = new ConnectorSettings().serverToken("cct_Ab12CDEFsecret").toString();
        assertFalse(text.contains("secret"));
        assertTrue(text.contains("cct_Ab12…"));
    }

    @Test
    void backoff_starts_at_five_seconds_doubles_and_caps_at_five_minutes() {
        long[] expected = {5, 10, 20, 40, 80, 160, 300, 300};
        Duration backoff = Duration.ZERO;
        for (long seconds : expected) {
            backoff = DeliveryService.nextBackoff(backoff);
            assertEquals(Duration.ofSeconds(seconds), backoff);
        }
    }
}
