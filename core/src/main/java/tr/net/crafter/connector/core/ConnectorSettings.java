package tr.net.crafter.connector.core;

/** Connector settings shared by every game (backend docs/architecture/game-connectors.md section 6). */
public final class ConnectorSettings {
    public static final String DEFAULT_API_URL = "https://api.crafter.net.tr";

    private String apiUrl = DEFAULT_API_URL;
    private String serverToken = "";
    private int pollIntervalSeconds = 10;
    private boolean onlineOnly = true;
    private int commandDelayMs = 250;
    private boolean debug;

    public String apiUrl() {
        return apiUrl;
    }

    public ConnectorSettings apiUrl(String value) {
        apiUrl = value;
        return this;
    }

    public String serverToken() {
        return serverToken;
    }

    public ConnectorSettings serverToken(String value) {
        serverToken = value == null ? "" : value;
        return this;
    }

    public int pollIntervalSeconds() {
        return pollIntervalSeconds;
    }

    public ConnectorSettings pollIntervalSeconds(int value) {
        pollIntervalSeconds = value;
        return this;
    }

    public boolean onlineOnly() {
        return onlineOnly;
    }

    public ConnectorSettings onlineOnly(boolean value) {
        onlineOnly = value;
        return this;
    }

    public int commandDelayMs() {
        return commandDelayMs;
    }

    public ConnectorSettings commandDelayMs(int value) {
        commandDelayMs = value;
        return this;
    }

    public boolean debug() {
        return debug;
    }

    public ConnectorSettings debug(boolean value) {
        debug = value;
        return this;
    }

    /** API base URL without trailing slashes; blank means the default. */
    public String normalizedApiUrl() {
        if (apiUrl == null || apiUrl.isBlank()) return DEFAULT_API_URL;
        String url = apiUrl.strip();
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') end--;
        return url.substring(0, end);
    }

    public int effectivePollSeconds() {
        return Math.max(5, pollIntervalSeconds);
    }

    public int effectiveCommandDelayMs() {
        return Math.max(0, commandDelayMs);
    }

    /** A token pasted in the config wins over the one saved by the connect command. */
    public static String resolveToken(String configured, String saved) {
        if (configured == null || configured.isBlank()) return saved == null ? "" : saved;
        return configured.strip();
    }

    @Override
    public String toString() {
        return "ConnectorSettings[apiUrl=" + normalizedApiUrl() + ", token=" + DeliveryService.tokenPrefix(serverToken)
                + ", pollIntervalSeconds=" + pollIntervalSeconds + ", onlineOnly=" + onlineOnly
                + ", commandDelayMs=" + commandDelayMs + ", debug=" + debug + "]";
    }
}
