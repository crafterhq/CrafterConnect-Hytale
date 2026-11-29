package tr.net.crafter.connector.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The connector's files in its data folder: {@code config.json} (protocol section 6 keys, edited by the admin) and
 * {@code state.json} (server id + token written by the connect command, never logged).
 */
public final class ConnectorFiles {
    public static final String CONFIG_FILE = "config.json";
    public static final String STATE_FILE = "state.json";

    /** What the connect command saved. Both fields may be null. */
    public record SavedState(String serverId, String serverToken) {
        public static final SavedState EMPTY = new SavedState(null, null);

        @Override
        public String toString() {
            return "SavedState[serverId=" + serverId + ", token=" + DeliveryService.tokenPrefix(serverToken) + "]";
        }
    }

    private final Path directory;
    private final Consumer<String> warn;

    public ConnectorFiles(Path directory, Consumer<String> warn) {
        this.directory = directory;
        this.warn = warn;
    }

    public Path configPath() {
        return directory.resolve(CONFIG_FILE);
    }

    public Path statePath() {
        return directory.resolve(STATE_FILE);
    }

    /**
     * Reads {@code config.json}. A missing file is created with the defaults; a broken file is left alone (the admin
     * may be editing it) and the defaults are used with a warning.
     */
    public ConnectorSettings loadConfig() {
        ConnectorSettings defaults = new ConnectorSettings();
        Path path = configPath();
        if (!Files.exists(path)) {
            try {
                writeAtomically(path, prettyConfig(defaults), false);
            } catch (IOException error) {
                warn.accept("[Crafter] Could not create " + CONFIG_FILE + " (" + error.getClass().getSimpleName() + "); using defaults.");
            }
            return defaults;
        }
        Map<String, Object> json;
        try {
            json = Json.parseObject(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException | Json.JsonException error) {
            warn.accept("[Crafter] Could not read " + CONFIG_FILE + " (" + error.getClass().getSimpleName() + "); using defaults.");
            return defaults;
        }
        ConnectorSettings settings = new ConnectorSettings();
        String apiUrl = Json.string(json, "apiUrl");
        if (apiUrl != null) settings.apiUrl(apiUrl);
        String token = Json.string(json, "serverToken");
        if (token != null) settings.serverToken(token);
        Integer poll = Json.integer(json, "pollIntervalSeconds");
        if (poll != null) settings.pollIntervalSeconds(poll);
        Boolean onlineOnly = Json.bool(json, "onlineOnly");
        if (onlineOnly != null) settings.onlineOnly(onlineOnly);
        Integer delay = Json.integer(json, "commandDelayMs");
        if (delay != null) settings.commandDelayMs(delay);
        Boolean debug = Json.bool(json, "debug");
        if (debug != null) settings.debug(debug);
        return settings;
    }

    /** Reads {@code state.json}; missing or broken = not linked. */
    public SavedState loadState() {
        Path path = statePath();
        if (!Files.exists(path)) return SavedState.EMPTY;
        try {
            Map<String, Object> json = Json.parseObject(Files.readString(path, StandardCharsets.UTF_8));
            return new SavedState(Json.string(json, "serverId"), Json.string(json, "serverToken"));
        } catch (IOException | Json.JsonException error) {
            warn.accept("[Crafter] Could not read " + STATE_FILE + " (" + error.getClass().getSimpleName() + "); link the server again.");
            return SavedState.EMPTY;
        }
    }

    /** Writes {@code state.json} (owner-only permissions where the file system supports them). */
    public void saveState(SavedState state) throws IOException {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("serverId", state.serverId());
        json.put("serverToken", state.serverToken());
        writeAtomically(statePath(), Json.write(json) + "\n", true);
    }

    static String prettyConfig(ConnectorSettings settings) {
        return "{\n"
                + "  \"apiUrl\": " + Json.write(settings.apiUrl()) + ",\n"
                + "  \"serverToken\": " + Json.write(settings.serverToken()) + ",\n"
                + "  \"pollIntervalSeconds\": " + settings.pollIntervalSeconds() + ",\n"
                + "  \"onlineOnly\": " + settings.onlineOnly() + ",\n"
                + "  \"commandDelayMs\": " + settings.commandDelayMs() + ",\n"
                + "  \"debug\": " + settings.debug() + "\n"
                + "}\n";
    }

    private void writeAtomically(Path path, String text, boolean ownerOnly) throws IOException {
        Files.createDirectories(directory);
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(temp, text, StandardCharsets.UTF_8);
        if (ownerOnly) {
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException notPosix) {
                // Windows: the folder's ACL applies
            }
        }
        try {
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
