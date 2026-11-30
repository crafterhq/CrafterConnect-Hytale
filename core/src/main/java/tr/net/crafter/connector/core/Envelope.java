package tr.net.crafter.connector.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One protocol 3 message (backend docs/architecture/game-connectors.md section 9.2):
 * {@code {v: 3, type, id, ts, re?, name?, data}}. Unknown fields are ignored.
 *
 * @param type message type (hello, welcome, ping, pong, command, ack, event, request, response, error)
 * @param id   unique per sender per session
 * @param ts   sender clock, Unix milliseconds (informational)
 * @param re   the answered message id on response / pong / error, otherwise null
 * @param name event or method name on event / request, otherwise null
 * @param data message body, never null
 */
public record Envelope(String type, String id, long ts, String re, String name, Map<String, Object> data) {
    public static final int VERSION = 3;
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9_.:-]{1,64}$");

    public Envelope {
        if (data == null) data = new LinkedHashMap<>();
    }

    /** A message stamped with the current time. */
    public static Envelope of(String type, String id, String re, String name, Map<String, Object> data) {
        return new Envelope(type, id, System.currentTimeMillis(), re, name, data);
    }

    /** Whether {@code id} is a valid message id (1–64 characters {@code [A-Za-z0-9_.:-]}). */
    public static boolean isValidId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    /**
     * Parses one text frame. Throws {@link Json.JsonException} when it is not a protocol 3 message (not a JSON
     * object, wrong {@code v}, no {@code type} or {@code id}).
     */
    public static Envelope parse(String text) {
        Map<String, Object> json = Json.parseObject(text);
        Object version = json.get("v");
        if (!(version instanceof Long) || (Long) version != VERSION) throw new Json.JsonException("Not a protocol 3 message");
        String type = Json.string(json, "type");
        String id = Json.string(json, "id");
        if (type == null || type.isEmpty() || id == null || id.isEmpty()) throw new Json.JsonException("Message without type or id");
        Object ts = json.get("ts");
        Map<String, Object> data = Json.object(json, "data");
        return new Envelope(type, id, ts instanceof Long ? (Long) ts : 0L, Json.string(json, "re"),
                Json.string(json, "name"), data);
    }

    /** JSON text of this message; {@code re} and {@code name} are left out when null. */
    public String toJson() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("v", VERSION);
        json.put("type", type);
        json.put("id", id);
        json.put("ts", ts);
        if (re != null) json.put("re", re);
        if (name != null) json.put("name", name);
        json.put("data", data);
        return Json.write(json);
    }
}
