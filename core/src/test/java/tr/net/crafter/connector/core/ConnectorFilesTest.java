package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** config.json / state.json in the plugin data folder. */
class ConnectorFilesTest {
    @TempDir
    Path directory;

    private final List<String> warnings = new ArrayList<>();

    private ConnectorFiles files() {
        return new ConnectorFiles(directory, warnings::add);
    }

    @Test
    void a_missing_config_is_created_with_the_protocol_defaults() throws Exception {
        ConnectorSettings settings = files().loadConfig();

        assertEquals(ConnectorSettings.DEFAULT_API_URL, settings.apiUrl());
        Map<String, Object> written = Json.parseObject(Files.readString(directory.resolve("config.json")));
        assertEquals("https://api.crafter.net.tr", written.get("apiUrl"));
        assertEquals("", written.get("serverToken"));
        assertEquals(10L, written.get("pollIntervalSeconds"));
        assertEquals(true, written.get("onlineOnly"));
        assertEquals(250L, written.get("commandDelayMs"));
        assertEquals(false, written.get("debug"));
        assertTrue(warnings.isEmpty());
    }

    @Test
    void reads_every_key() throws Exception {
        Files.writeString(directory.resolve("config.json"), "{\"apiUrl\":\"https://dev-api.crafter.net.tr\","
                + "\"serverToken\":\"cct_pasted\",\"pollIntervalSeconds\":15,\"onlineOnly\":false,"
                + "\"commandDelayMs\":0,\"debug\":true,\"unknown\":[1,2]}");

        ConnectorSettings settings = files().loadConfig();

        assertEquals("https://dev-api.crafter.net.tr", settings.normalizedApiUrl());
        assertEquals("cct_pasted", settings.serverToken());
        assertEquals(15, settings.pollIntervalSeconds());
        assertFalse(settings.onlineOnly());
        assertEquals(0, settings.commandDelayMs());
        assertTrue(settings.debug());
    }

    @Test
    void missing_or_wrongly_typed_keys_keep_their_defaults() throws Exception {
        Files.writeString(directory.resolve("config.json"), "{\"pollIntervalSeconds\":\"often\",\"debug\":1}");

        ConnectorSettings settings = files().loadConfig();

        assertEquals(10, settings.pollIntervalSeconds());
        assertFalse(settings.debug());
        assertTrue(settings.onlineOnly());
    }

    @Test
    void a_broken_config_is_left_alone_and_the_defaults_are_used() throws Exception {
        Path config = directory.resolve("config.json");
        Files.writeString(config, "{\"apiUrl\": ");

        ConnectorSettings settings = files().loadConfig();

        assertEquals(ConnectorSettings.DEFAULT_API_URL, settings.apiUrl());
        assertEquals("{\"apiUrl\": ", Files.readString(config));
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("config.json"));
    }

    @Test
    void state_round_trips_and_is_owner_only() throws Exception {
        files().saveState(new ConnectorFiles.SavedState("srv_1", "cct_secret_token"));

        ConnectorFiles.SavedState state = files().loadState();
        assertEquals("srv_1", state.serverId());
        assertEquals("cct_secret_token", state.serverToken());
        assertFalse(state.toString().contains("secret"));
        assertFalse(Files.exists(directory.resolve("state.json.tmp")));
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(directory.resolve("state.json"))));
        }
    }

    @Test
    void a_missing_or_broken_state_means_not_linked() throws Exception {
        assertNull(files().loadState().serverToken());
        Files.writeString(directory.resolve("state.json"), "not json", StandardCharsets.UTF_8);
        assertNull(files().loadState().serverToken());
        assertEquals(1, warnings.size());
    }
}
