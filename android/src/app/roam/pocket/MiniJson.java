package app.roam.pocket;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tiny dependency-free JSON reader/writer used by the instant desktop local
 * persistence and boot injection. Pure Java (no Android imports) so host JVM
 * tests can cover the exact parsing/serialization used on device.
 *
 * Supported: objects (LinkedHashMap, insertion order preserved), arrays
 * (ArrayList), strings (full escapes incl. surrogate pairs), integers (Long),
 * fractions/exponents (Double), booleans and null. Depth and input size are
 * bounded by callers; parse() rejects trailing garbage and malformed input.
 */
public final class MiniJson {
    private MiniJson() {}

    public static Object parse(String text) {
        if (text == null) throw new IllegalArgumentException("null json");
        Parser p = new Parser(text);
        p.skipWs();
        Object value = p.value(0);
        p.skipWs();
        if (!p.eof()) throw new IllegalArgumentException("trailing json data at " + p.pos);
        return value;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        if (!(v instanceof Map)) throw new IllegalArgumentException("not a json object");
        return (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asArray(Object value) {
        return value instanceof List ? (List<Object>) value : null;
    }

    public static String asString(Object value) {
        return value instanceof String ? (String) value : null;
    }

    public static Long asLong(Object value) {
        if (value instanceof Long) return (Long) value;
        if (value instanceof Integer) return ((Integer) value).longValue();
        if (value instanceof Double) {
            double d = (Double) value;
            if (!Double.isNaN(d) && !Double.isInfinite(d)) return (long) d;
        }
        return null;
    }

    public static int intOf(Object value, int fallback) {
        Long l = asLong(value);
        if (l == null) return fallback;
        if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) return fallback;
        return l.intValue();
    }

    public static boolean boolOf(Object value, boolean fallback) {
        return value instanceof Boolean ? (Boolean) value : fallback;
    }

    public static String stringify(Object value) {
        StringBuilder sb = new StringBuilder(128);
        write(sb, value);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String) {
            writeString(sb, (String) v);
        } else if (v instanceof Boolean) {
            sb.append(((Boolean) v) ? "true" : "false");
        } else if (v instanceof Integer || v instanceof Long) {
            sb.append(v.toString());
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) sb.append("null");
            else if (d == Math.rint(d) && Math.abs(d) < 9.0e15) sb.append((long) d);
            else sb.append(Double.toString(d));
        } else if (v instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!(e.getKey() instanceof String)) continue;
                if (!first) sb.append(',');
                first = false;
                writeString(sb, (String) e.getKey());
                sb.append(':');
                write(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object item : (List<?>) v) {
                if (!first) sb.append(',');
                first = false;
                write(sb, item);
            }
            sb.append(']');
        } else {
            writeString(sb, String.valueOf(v));
        }
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append("\\u");
                        String hex = Integer.toHexString(c);
                        for (int k = hex.length(); k < 4; k++) sb.append('0');
                        sb.append(hex);
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    /** JSON text safe to embed inside an inline HTML <script> block. */
    public static String scriptSafe(String json) {
        if (json == null) return "null";
        StringBuilder sb = new StringBuilder(json.length() + 16);
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '<') sb.append("\\u003c");
            else if (c == '>') sb.append("\\u003e");
            else if (c == '&') sb.append("\\u0026");
            else if (c == '\u2028') sb.append("\\u2028");
            else if (c == '\u2029') sb.append("\\u2029");
            else sb.append(c);
        }
        return sb.toString();
    }

    private static final class Parser {
        final String s;
        int pos = 0;
        Parser(String s) { this.s = s; }
        boolean eof() { return pos >= s.length(); }
        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++;
                else break;
            }
        }
        Object value(int depth) {
            if (depth > 64) throw new IllegalArgumentException("json too deep");
            if (eof()) throw new IllegalArgumentException("unexpected end of json");
            char c = s.charAt(pos);
            switch (c) {
                case '{': return object(depth);
                case '[': return array(depth);
                case '"': return string();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) return number();
                    throw new IllegalArgumentException("unexpected json char at " + pos);
            }
        }
        void expect(String word) {
            if (!s.startsWith(word, pos)) throw new IllegalArgumentException("bad json literal at " + pos);
            pos += word.length();
        }
        Map<String, Object> object(int depth) {
            pos++; // {
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            skipWs();
            if (!eof() && s.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                skipWs();
                if (eof() || s.charAt(pos) != '"') throw new IllegalArgumentException("expected key at " + pos);
                String key = string();
                skipWs();
                if (eof() || s.charAt(pos) != ':') throw new IllegalArgumentException("expected : at " + pos);
                pos++;
                skipWs();
                map.put(key, value(depth + 1));
                skipWs();
                if (eof()) throw new IllegalArgumentException("unclosed object");
                char c = s.charAt(pos++);
                if (c == '}') break;
                if (c != ',') throw new IllegalArgumentException("expected , in object at " + (pos - 1));
            }
            return map;
        }
        List<Object> array(int depth) {
            pos++; // [
            List<Object> list = new ArrayList<Object>();
            skipWs();
            if (!eof() && s.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                skipWs();
                list.add(value(depth + 1));
                skipWs();
                if (eof()) throw new IllegalArgumentException("unclosed array");
                char c = s.charAt(pos++);
                if (c == ']') break;
                if (c != ',') throw new IllegalArgumentException("expected , in array at " + (pos - 1));
            }
            return list;
        }
        String string() {
            pos++; // opening quote
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (eof()) throw new IllegalArgumentException("unclosed string");
                char c = s.charAt(pos++);
                if (c == '"') break;
                if (c == '\\') {
                    if (eof()) throw new IllegalArgumentException("bad escape");
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new IllegalArgumentException("bad unicode escape");
                            int cp = 0;
                            for (int i = 0; i < 4; i++) {
                                int d = Character.digit(s.charAt(pos++), 16);
                                if (d < 0) throw new IllegalArgumentException("bad unicode escape");
                                cp = (cp << 4) | d;
                            }
                            sb.append((char) cp);
                            break;
                        default:
                            throw new IllegalArgumentException("bad escape char");
                    }
                } else if (c < 0x20) {
                    throw new IllegalArgumentException("control char in string");
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        Object number() {
            int start = pos;
            if (s.charAt(pos) == '-') pos++;
            if (eof()) throw new IllegalArgumentException("bad number");
            char c = s.charAt(pos);
            if (c == '0') {
                pos++;
            } else if (c >= '1' && c <= '9') {
                while (!eof() && isDigit(s.charAt(pos))) pos++;
            } else {
                throw new IllegalArgumentException("bad number at " + start);
            }
            boolean frac = false;
            if (!eof() && s.charAt(pos) == '.') {
                frac = true;
                pos++;
                int digits = 0;
                while (!eof() && isDigit(s.charAt(pos))) { pos++; digits++; }
                if (digits == 0) throw new IllegalArgumentException("bad fraction at " + start);
            }
            if (!eof() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                frac = true;
                pos++;
                if (!eof() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                int digits = 0;
                while (!eof() && isDigit(s.charAt(pos))) { pos++; digits++; }
                if (digits == 0) throw new IllegalArgumentException("bad exponent at " + start);
            }
            String raw = s.substring(start, pos);
            if (!frac) {
                try { return Long.valueOf(raw); } catch (NumberFormatException ignored) {}
            }
            try { return Double.valueOf(raw); } catch (NumberFormatException ignored) {
                throw new IllegalArgumentException("bad number at " + start);
            }
        }
        static boolean isDigit(char c) { return c >= '0' && c <= '9'; }
    }
}
