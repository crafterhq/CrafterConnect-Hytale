package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The bundled JSON reader / writer. */
class JsonTest {
    @Test
    void parses_the_protocol_value_types() {
        Map<String, Object> value = Json.parseObject(
                " {\"s\":\"a\\\"b\\\\c\\n\\u00e9\\/\",\"i\":42,\"n\":-7,\"d\":1.5,\"e\":2e3,\"t\":true,\"f\":false,"
                        + "\"z\":null,\"a\":[1,\"x\",{}],\"o\":{\"k\":[]}} ");
        assertEquals("a\"b\\c\né/", value.get("s"));
        assertEquals(42L, value.get("i"));
        assertEquals(-7L, value.get("n"));
        assertEquals(1.5, value.get("d"));
        assertEquals(2000.0, value.get("e"));
        assertEquals(true, value.get("t"));
        assertEquals(false, value.get("f"));
        assertNull(value.get("z"));
        assertEquals(Arrays.asList(1L, "x", Map.of()), value.get("a"));
        assertEquals(Map.of("k", List.of()), value.get("o"));
    }

    @Test
    void writes_and_reads_back() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("text", "quote\" slash\\ newline\n tab\t ctrl\u0001 ls\u2028 ünicode");
        map.put("int", 5);
        map.put("long", 76561198000000001L);
        map.put("double", 0.25);
        map.put("bool", true);
        map.put("null", null);
        map.put("list", List.of(1, "two"));
        String json = Json.write(map);
        assertEquals(map.get("text"), Json.parseObject(json).get("text"));
        assertEquals(76561198000000001L, Json.parseObject(json).get("long"));
        assertEquals(0.25, Json.parseObject(json).get("double"));
        assertNull(Json.parseObject(json).get("null"));
    }

    @Test
    void writes_compact_objects_in_insertion_order() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("b", 1);
        map.put("a", List.of());
        assertEquals("{\"b\":1,\"a\":[]}", Json.write(map));
    }

    @Test
    void typed_getters_ignore_other_types() {
        Map<String, Object> map = Json.parseObject("{\"s\":1,\"b\":\"true\",\"i\":1.5,\"big\":99999999999}");
        assertNull(Json.string(map, "s"));
        assertNull(Json.bool(map, "b"));
        assertNull(Json.integer(map, "i"));
        assertNull(Json.integer(map, "big"));
        assertNull(Json.object(map, "s"));
        assertNull(Json.array(map, "s"));
        assertNull(Json.string(null, "s"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "{\"a\"}", "{\"a\":}", "[1,]", "{\"a\":1}x", "\"unterminated", "tru", "-", "<html>",
        "{\"a\":\"\\x\"}", "[\"\\u12\"]"})
    void rejects_malformed_input(String text) {
        assertThrows(Json.JsonException.class, () -> Json.parse(text));
    }

    @Test
    void parse_object_rejects_other_values() {
        assertThrows(Json.JsonException.class, () -> Json.parseObject("[]"));
        assertThrows(Json.JsonException.class, () -> Json.parseObject(null));
    }

    @Test
    void rejects_deep_nesting() {
        String deep = "[".repeat(100) + "]".repeat(100);
        assertThrows(Json.JsonException.class, () -> Json.parse(deep));
    }
}
