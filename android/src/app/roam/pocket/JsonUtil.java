package app.roam.pocket;

/** Minimal, dependency-free JSON string escaping shared by bridge and runtime files. */
public final class JsonUtil {
    private JsonUtil() {}

    public static String escape(String value) {
        if (value == null) return "null";
        StringBuilder sb = new StringBuilder(value.length() + 16);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20 || c == '<' || c == '>' || c == '&' || c == '\u2028' || c == '\u2029') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /** Collapse whitespace and bound a user-visible text field. */
    public static String clean(String value, int max) {
        if (value == null) return "";
        String s = value.trim().replaceAll("\\s+", " ");
        if (s.length() > max) s = s.substring(0, Math.max(0, max - 1)) + "…";
        return s;
    }

    public static void appendKey(StringBuilder sb, String key) {
        sb.append('"').append(key).append('"').append(':');
    }

    public static void appendStringField(StringBuilder sb, boolean first, String key, String value) {
        if (!first) sb.append(',');
        appendKey(sb, key);
        sb.append(escape(value));
    }

    public static void appendBoolField(StringBuilder sb, boolean first, String key, boolean value) {
        if (!first) sb.append(',');
        appendKey(sb, key);
        sb.append(value);
    }

    public static void appendLongField(StringBuilder sb, boolean first, String key, long value) {
        if (!first) sb.append(',');
        appendKey(sb, key);
        sb.append(value);
    }
}
