package tr.net.crafter.connector.core;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * HTTP client for the plugin endpoints (protocol section 4). Never logs or exposes the token or request headers.
 */
public final class CrafterApiClient {
    /** Commands per poll (protocol: 1–100, default 50). */
    public static final int POLL_LIMIT = 50;
    /** Identities sent in {@code players=} at most. */
    public static final int MAX_PLAYERS = 200;
    /** Long-poll upper bound (protocol: wait 0–25 s). */
    public static final int MAX_WAIT_SECONDS = 25;

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient http;
    private final Supplier<ConnectorSettings> settings;
    private final String userAgent;

    public CrafterApiClient(Supplier<ConnectorSettings> settings, String userAgent) {
        this(settings, userAgent, defaultHttpClient());
    }

    /** Sends requests through {@code http} (tests point it at a fake API). */
    public CrafterApiClient(Supplier<ConnectorSettings> settings, String userAgent, HttpClient http) {
        this.settings = settings;
        this.userAgent = userAgent;
        this.http = http;
    }

    public static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private URI url(String pathAndQuery) {
        return URI.create(settings.get().normalizedApiUrl() + pathAndQuery);
    }

    private HttpRequest.Builder request(String pathAndQuery, Duration timeout) {
        return HttpRequest.newBuilder(url(pathAndQuery))
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "application/json");
    }

    private HttpRequest.Builder authorized(String pathAndQuery, Duration timeout) {
        return request(pathAndQuery, timeout).header("Authorization", "Bearer " + settings.get().serverToken());
    }

    private static HttpRequest.BodyPublisher json(Object body) {
        return HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8);
    }

    private HttpResponse<String> send(HttpRequest request) throws CrafterApiException, InterruptedException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException error) {
            // Only the exception type: messages can carry the URL, never headers, but keep logs minimal
            throw new CrafterApiException("Crafter API request failed (" + error.getClass().getSimpleName() + ")", error);
        }
    }

    private static void ensureOk(HttpResponse<String> response) throws CrafterApiException {
        int status = response.statusCode();
        if (status == 401) throw new TokenRevokedException();
        if (status == 429) throw new RateLimitedException();
        if (status < 200 || status > 299) throw new CrafterApiException("Crafter API returned HTTP " + status);
    }

    /** {@code POST /plugin/v2/connect} with a link code (no token). */
    public ConnectResult connect(String code, String game, String platform, String pluginVersion, ServerInfo server)
            throws ConnectFailedException, CrafterApiException, InterruptedException {
        Map<String, Object> serverJson = new LinkedHashMap<>();
        serverJson.put("name", server.name());
        serverJson.put("host", server.host());
        serverJson.put("port", server.port());
        serverJson.put("gameVersion", server.gameVersion());
        serverJson.put("maxPlayers", server.maxPlayers());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("game", game);
        body.put("platform", platform);
        body.put("pluginVersion", pluginVersion);
        body.put("protocol", 3);
        body.put("transport", "ws");
        body.put("server", serverJson);

        HttpRequest request = request("/plugin/v2/connect", REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(json(body))
                .build();
        HttpResponse<String> response = send(request);
        int status = response.statusCode();
        if (status < 200 || status > 299) {
            String type = null;
            try {
                type = Json.string(Json.parseObject(response.body()), "type");
            } catch (Json.JsonException notJson) {
                // fall through to http_<status>
            }
            throw new ConnectFailedException(type != null ? type : "http_" + status);
        }
        Map<String, Object> parsed;
        try {
            parsed = Json.parseObject(response.body());
        } catch (Json.JsonException notJson) {
            throw new ConnectFailedException("invalid_response");
        }
        String serverId = Json.string(parsed, "serverId");
        String serverToken = Json.string(parsed, "serverToken");
        if (serverId == null || serverToken == null) throw new ConnectFailedException("invalid_response");
        return new ConnectResult(serverId, serverToken, Json.string(parsed, "identityType"),
                Json.string(Json.object(parsed, "store"), "name"));
    }

    /**
     * {@code GET /plugin/v2/commands}. {@code onlinePlayers} null = every pending command; an empty list = nobody
     * online (only player-less commands). {@code waitSeconds} 0 = answer at once; up to 25 = long poll.
     */
    public List<PendingCommand> poll(Collection<String> onlinePlayers, int waitSeconds)
            throws CrafterApiException, InterruptedException {
        int wait = Math.max(0, Math.min(MAX_WAIT_SECONDS, waitSeconds));
        StringBuilder query = new StringBuilder("/plugin/v2/commands?limit=").append(POLL_LIMIT).append("&wait=").append(wait);
        if (onlinePlayers != null) {
            List<String> ids = new ArrayList<>();
            for (String id : onlinePlayers) {
                if (ids.size() >= MAX_PLAYERS) break;
                ids.add(id);
            }
            query.append("&players=").append(escape(String.join(",", ids)));
        }
        HttpRequest request = authorized(query.toString(), REQUEST_TIMEOUT.plusSeconds(wait)).GET().build();
        HttpResponse<String> response = send(request);
        ensureOk(response);
        Map<String, Object> parsed;
        try {
            parsed = Json.parseObject(response.body());
        } catch (Json.JsonException error) {
            throw new CrafterApiException("Crafter API returned an invalid commands payload");
        }
        List<Object> items = Json.array(parsed, "commands");
        List<PendingCommand> commands = new ArrayList<>();
        if (items == null) return commands;
        for (Object item : items) {
            if (item instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) item;
                commands.add(PendingCommand.fromJson(map));
            }
        }
        return commands;
    }

    /** RFC 3986 escaping like .NET Uri.EscapeDataString (space is %20, not +). */
    static String escape(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** {@code POST /plugin/v2/acks}; nothing to send = no request. */
    public void sendAcks(Collection<Ack> acks, Collection<Nack> nacks) throws CrafterApiException, InterruptedException {
        if (acks.isEmpty() && nacks.isEmpty()) return;
        List<Object> ackJson = new ArrayList<>();
        for (Ack ack : acks) ackJson.add(ack.toJson());
        List<Object> nackJson = new ArrayList<>();
        for (Nack nack : nacks) nackJson.add(nack.toJson());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("acks", ackJson);
        body.put("nacks", nackJson);
        HttpRequest request = authorized("/plugin/v2/acks", REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(json(body))
                .build();
        ensureOk(send(request));
    }

    /**
     * {@code POST /plugin/v2/<game>/link-codes} (#674): a code the player types on the store website. A player whose
     * account is already linked in this store gets {@code already_linked} and no code.
     */
    public PlayerLinkCode createPlayerLinkCode(String game, String playerUuid, String username)
            throws PlayerLinkException, CrafterApiException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("uuid", playerUuid);
        body.put("username", username);
        Map<String, Object> parsed = linkCall("/plugin/v2/" + game + "/link-codes", body);
        String status = Json.string(parsed, "status");
        if (status == null) throw new PlayerLinkException("invalid_response");
        Integer seconds = Json.integer(parsed, "expiresInSeconds");
        return new PlayerLinkCode(status, Json.string(parsed, "code"), Json.string(parsed, "expiresAt"),
                seconds == null ? 0 : seconds);
    }

    /** {@code POST /plugin/v2/<game>/link-codes/claim} (#674): the player typed a code shown on the store website. */
    public PlayerLinkResult claimPlayerLinkCode(String game, String code, String playerUuid, String username)
            throws PlayerLinkException, CrafterApiException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("uuid", playerUuid);
        body.put("username", username);
        Map<String, Object> parsed = linkCall("/plugin/v2/" + game + "/link-codes/claim", body);
        String status = Json.string(parsed, "status");
        if (status == null) throw new PlayerLinkException("invalid_response");
        return new PlayerLinkResult(status, Json.string(parsed, "storeUsername"));
    }

    private Map<String, Object> linkCall(String path, Map<String, Object> body)
            throws PlayerLinkException, CrafterApiException, InterruptedException {
        HttpRequest request = authorized(path, REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(json(body))
                .build();
        HttpResponse<String> response = send(request);
        int status = response.statusCode();
        if (status == 401) throw new TokenRevokedException();
        if (status < 200 || status > 299) {
            String type = null;
            try {
                type = Json.string(Json.parseObject(response.body()), "type");
            } catch (Json.JsonException notJson) {
                // fall through to http_<status>
            }
            throw new PlayerLinkException(type != null ? type : "http_" + status);
        }
        try {
            return Json.parseObject(response.body());
        } catch (Json.JsonException notJson) {
            throw new PlayerLinkException("invalid_response");
        }
    }

    /** {@code POST /plugin/v2/events} (hello, heartbeat, player_join, player_left); nothing to send = no request. */
    public void sendEvents(List<ConnectorEvent> events) throws CrafterApiException, InterruptedException {
        if (events.isEmpty()) return;
        List<Object> list = new ArrayList<>();
        for (ConnectorEvent event : events) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("event", event.event());
            item.put("data", event.data());
            list.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("events", list);
        HttpRequest request = authorized("/plugin/v2/events", REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(json(body))
                .build();
        ensureOk(send(request));
    }
}
