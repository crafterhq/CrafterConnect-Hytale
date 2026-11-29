package tr.net.crafter.connector.core;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON reader / writer for the protocol payloads, so the connector ships without third-party libraries that
 * could clash with the game server's own copies. Objects are {@link LinkedHashMap}, arrays {@link ArrayList}, numbers
 * {@link Long} when integral and {@link Double} otherwise, JSON null is Java null.
 */
public final class Json {
    private Json() {
    }

    /** Thrown for malformed input. */
    public static final class JsonException extends RuntimeException {
        public JsonException(String message) {
            super(message);
        }
    }

    public static Object parse(String text) {
        if (text == null) throw new JsonException("No JSON input");
        Reader reader = new Reader(text);
        reader.skipWhitespace();
        Object value = reader.readValue(0);
        reader.skipWhitespace();
        if (!reader.atEnd()) throw new JsonException("Unexpected data after the JSON value at " + reader.pos);
        return value;
    }

    /** Parses an object; anything else (array, string, malformed) is a {@link JsonException}. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object value = parse(text);
        if (!(value instanceof Map)) throw new JsonException("Expected a JSON object");
        return (Map<String, Object>) value;
    }

    public static String write(Object value) {
        StringBuilder out = new StringBuilder();
        writeValue(out, value);
        return out.toString();
    }

    /** {@code map.get(key)} when it is a string, otherwise null. */
    public static String string(Map<String, Object> map, String key) {
        if (map == null) return null;
        Object value = map.get(key);
        return value instanceof String ? (String) value : null;
    }

    /** {@code map.get(key)} when it is an object, otherwise null. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(Map<String, Object> map, String key) {
        if (map == null) return null;
        Object value = map.get(key);
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    /** {@code map.get(key)} when it is an array, otherwise null. */
    @SuppressWarnings("unchecked")
    public static List<Object> array(Map<String, Object> map, String key) {
        if (map == null) return null;
        Object value = map.get(key);
        return value instanceof List ? (List<Object>) value : null;
    }

    /** {@code map.get(key)} when it is a boolean, otherwise null. */
    public static Boolean bool(Map<String, Object> map, String key) {
        if (map == null) return null;
        Object value = map.get(key);
        return value instanceof Boolean ? (Boolean) value : null;
    }

    /** {@code map.get(key)} when it is an integral number in int range, otherwise null. */
    public static Integer integer(Map<String, Object> map, String key) {
        if (map == null) return null;
        Object value = map.get(key);
        if (value instanceof Long && (Long) value >= Integer.MIN_VALUE && (Long) value <= Integer.MAX_VALUE) {
            return ((Long) value).intValue();
        }
        return null;
    }

    private static void writeValue(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String) {
            writeString(out, (String) value);
        } else if (value instanceof Boolean) {
            out.append(value);
        } else if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            if (Double.isNaN(number) || Double.isInfinite(number)) throw new JsonException("Not a finite number");
            if (number == Math.rint(number) && Math.abs(number) < 1e15) out.append((long) number);
            else out.append(number);
        } else if (value instanceof Number) {
            out.append(value);
        } else if (value instanceof Map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (!first) out.append(',');
                first = false;
                writeString(out, String.valueOf(entry.getKey()));
                out.append(':');
                writeValue(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof Iterable) {
            out.append('[');
            boolean first = true;
            for (Object item : (Iterable<?>) value) {
                if (!first) out.append(',');
                first = false;
                writeValue(out, item);
            }
            out.append(']');
        } else if (value instanceof Object[]) {
            writeValue(out, List.of((Object[]) value));
        } else {
            throw new JsonException("Cannot write " + value.getClass().getName() + " as JSON");
        }
    }

    private static void writeString(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (ch < 0x20 || ch == ' ' || ch == ' ') {
                        out.append(String.format("\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        out.append('"');
    }

    private static final class Reader {
        private static final int MAX_DEPTH = 64;

        private final String text;
        private int pos;

        Reader(String text) {
            this.text = text;
        }

        boolean atEnd() {
            return pos >= text.length();
        }

        void skipWhitespace() {
            while (pos < text.length()) {
                char ch = text.charAt(pos);
                if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') pos++;
                else break;
            }
        }

        Object readValue(int depth) {
            if (depth > MAX_DEPTH) throw new JsonException("JSON nested too deeply");
            if (atEnd()) throw new JsonException("Unexpected end of JSON");
            char ch = text.charAt(pos);
            switch (ch) {
                case '{':
                    return readObject(depth);
                case '[':
                    return readArray(depth);
                case '"':
                    return readString();
                case 't':
                    expectWord("true");
                    return Boolean.TRUE;
                case 'f':
                    expectWord("false");
                    return Boolean.FALSE;
                case 'n':
                    expectWord("null");
                    return null;
                default:
                    if (ch == '-' || (ch >= '0' && ch <= '9')) return readNumber();
                    throw new JsonException("Unexpected character at " + pos);
            }
        }

        private void expectWord(String word) {
            if (!text.startsWith(word, pos)) throw new JsonException("Unexpected token at " + pos);
            pos += word.length();
        }

        private Map<String, Object> readObject(int depth) {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // {
            skipWhitespace();
            if (!atEnd() && text.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (atEnd() || text.charAt(pos) != '"') throw new JsonException("Expected a key at " + pos);
                String key = readString();
                skipWhitespace();
                if (atEnd() || text.charAt(pos) != ':') throw new JsonException("Expected ':' at " + pos);
                pos++;
                skipWhitespace();
                map.put(key, readValue(depth + 1));
                skipWhitespace();
                if (atEnd()) throw new JsonException("Unterminated object");
                char ch = text.charAt(pos++);
                if (ch == '}') return map;
                if (ch != ',') throw new JsonException("Expected ',' or '}' at " + (pos - 1));
            }
        }

        private List<Object> readArray(int depth) {
            List<Object> list = new ArrayList<>();
            pos++; // [
            skipWhitespace();
            if (!atEnd() && text.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                skipWhitespace();
                list.add(readValue(depth + 1));
                skipWhitespace();
                if (atEnd()) throw new JsonException("Unterminated array");
                char ch = text.charAt(pos++);
                if (ch == ']') return list;
                if (ch != ',') throw new JsonException("Expected ',' or ']' at " + (pos - 1));
            }
        }

        private String readString() {
            pos++; // opening quote
            StringBuilder out = new StringBuilder();
            while (true) {
                if (atEnd()) throw new JsonException("Unterminated string");
                char ch = text.charAt(pos++);
                if (ch == '"') return out.toString();
                if (ch == '\\') {
                    if (atEnd()) throw new JsonException("Unterminated escape");
                    char escape = text.charAt(pos++);
                    switch (escape) {
                        case '"' -> out.append('"');
                        case '\\' -> out.append('\\');
                        case '/' -> out.append('/');
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> {
                            if (pos + 4 > text.length()) throw new JsonException("Bad unicode escape");
                            try {
                                out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                            } catch (NumberFormatException error) {
                                throw new JsonException("Bad unicode escape");
                            }
                            pos += 4;
                        }
                        default -> throw new JsonException("Bad escape at " + (pos - 1));
                    }
                } else if (ch < 0x20) {
                    throw new JsonException("Control character in string at " + (pos - 1));
                } else {
                    out.append(ch);
                }
            }
        }

        private Object readNumber() {
            int start = pos;
            if (text.charAt(pos) == '-') pos++;
            boolean integral = true;
            while (pos < text.length()) {
                char ch = text.charAt(pos);
                if (ch >= '0' && ch <= '9') {
                    pos++;
                } else if (ch == '.' || ch == 'e' || ch == 'E' || ch == '+' || ch == '-') {
                    integral = false;
                    pos++;
                } else {
                    break;
                }
            }
            String number = text.substring(start, pos);
            try {
                if (integral) {
                    try {
                        return Long.parseLong(number);
                    } catch (NumberFormatException tooBig) {
                        return new BigDecimal(number).doubleValue();
                    }
                }
                return Double.parseDouble(number);
            } catch (NumberFormatException error) {
                throw new JsonException("Bad number at " + start);
            }
        }
    }
}
