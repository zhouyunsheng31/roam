package app.roam.pocket;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read-only view of the local Web app plugin's registry snapshot. Pure Java,
 * no Android imports, so the real Android mapping can be host-tested.
 *
 * Android boots Pi Roam with --dir /root/.pi/roam and binds files/home to
 * guest /root, so the plugin's registry.json written at
 * /root/.pi/roam/web-apps/registry.json is actually on disk at the app's
 * data directory as home/.pi/roam/web-apps/registry.json (see
 * forAndroidFilesDir). Missing, unreadable, oversized, malformed or
 * unknown-version registries fail closed (no app is openable).
 */
public final class LocalWebRegistry {
    private static final String REGISTRY_REL = "home/.pi/roam/web-apps/registry.json";
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_DEPTH = 64;

    private final File registryFile;

    public LocalWebRegistry(File registryFile) {
        this.registryFile = registryFile;
    }

    /** The real Android path: filesDir/home/.pi/roam/web-apps/registry.json. */
    public static LocalWebRegistry forAndroidFilesDir(File filesDir) {
        if (filesDir == null) return new LocalWebRegistry(null);
        return new LocalWebRegistry(new File(filesDir, REGISTRY_REL));
    }

    public File file() {
        return registryFile;
    }

    public boolean isOpenableOrigin(String canonicalOrigin) {
        if (canonicalOrigin == null || !LocalWebPolicy.isCanonicalAppOrigin(canonicalOrigin)) return false;
        return readOpenableOrigins().contains(canonicalOrigin);
    }

    /** All origins currently registered with state=ready and openable=true. Never throws. */
    public Set<String> readOpenableOrigins() {
        Set<String> out = new LinkedHashSet<String>();
        File f = registryFile;
        if (f == null) return out;
        try {
            if (!f.isFile()) return out;
            long len = f.length();
            if (len <= 0 || len > MAX_BYTES) return out;
            byte[] bytes = readBounded(f, MAX_BYTES);
            if (bytes == null) return out;
            String text = decodeUtf8Strict(bytes);
            if (text == null) return out;
            Object root = new JsonParser(text).parseDocument();
            if (!(root instanceof Map)) return out;
            Map<?, ?> obj = (Map<?, ?>) root;
            Object version = obj.get("version");
            if (!(version instanceof Number)) return out;
            double v = ((Number) version).doubleValue();
            if (Double.isNaN(v) || Double.isInfinite(v) || v != 1.0) return out;
            Object appsObj = obj.get("apps");
            if (!(appsObj instanceof List)) return out;
            List<?> apps = (List<?>) appsObj;
            for (Object item : apps) {
                if (!(item instanceof Map)) continue;
                Map<?, ?> app = (Map<?, ?>) item;
                Object originObj = app.get("origin");
                Object stateObj = app.get("state");
                Object openableObj = app.get("openable");
                if (!(originObj instanceof String) || !(stateObj instanceof String)) continue;
                if (!Boolean.TRUE.equals(openableObj)) continue;
                if (!"ready".equals(stateObj)) continue;
                String origin = (String) originObj;
                if (!LocalWebPolicy.isCanonicalAppOrigin(origin)) continue;
                // If host/port are present they must agree with the origin.
                String parsed = LocalWebPolicy.registeredOriginOrNull(origin);
                if (parsed == null) continue;
                int colon = origin.lastIndexOf(':');
                String expectedHost = origin.substring("http://".length(), colon);
                int expectedPort = Integer.parseInt(origin.substring(colon + 1));
                if (app.containsKey("host")) {
                    Object h = app.get("host");
                    if (!(h instanceof String) || !expectedHost.equals(h)) continue;
                }
                if (app.containsKey("port")) {
                    Object p = app.get("port");
                    if (!(p instanceof Number)) continue;
                    double pv = ((Number) p).doubleValue();
                    if (Double.isNaN(pv) || Double.isInfinite(pv) || pv != expectedPort) continue;
                }
                out.add(origin);
            }
        } catch (Throwable ignored) {
            return new LinkedHashSet<String>();
        }
        return out;
    }

    private static byte[] readBounded(File f, int max) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(tmp)) > 0) {
                total += n;
                if (total > max) return null;
                buf.write(tmp, 0, n);
            }
            return buf.toByteArray();
        } catch (IOException e) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) {}
            }
        }
    }

    private static String decodeUtf8Strict(byte[] bytes) {
        try {
            CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return dec.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Minimal strict JSON parser: rejects comments, trailing commas, non-finite numbers and trailing data. */
    static final class JsonParser {
        private final String s;
        private int i = 0;
        private int depth = 0;

        JsonParser(String s) {
            this.s = s;
        }

        Object parseDocument() {
            skipWs();
            Object v = parseValue();
            skipWs();
            if (i != s.length()) throw new IllegalArgumentException("trailing data");
            return v;
        }

        private Object parseValue() {
            skipWs();
            if (i >= s.length()) throw new IllegalArgumentException("eof");
            char c = s.charAt(i);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't') { expect("true"); return Boolean.TRUE; }
            if (c == 'f') { expect("false"); return Boolean.FALSE; }
            if (c == 'n') { expect("null"); return null; }
            if (c == '-' || (c >= '0' && c <= '9')) return parseNumber();
            throw new IllegalArgumentException("bad value");
        }

        private Map<String, Object> parseObject() {
            enter();
            i++; // {
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            skipWs();
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
                leave();
                return map;
            }
            while (true) {
                skipWs();
                if (i >= s.length() || s.charAt(i) != '"') throw new IllegalArgumentException("key");
                String key = parseString();
                skipWs();
                if (i >= s.length() || s.charAt(i) != ':') throw new IllegalArgumentException("colon");
                i++;
                Object value = parseValue();
                map.put(key, value);
                skipWs();
                if (i >= s.length()) throw new IllegalArgumentException("eof");
                char c = s.charAt(i++);
                if (c == '}') {
                    leave();
                    return map;
                }
                if (c != ',') throw new IllegalArgumentException("comma");
            }
        }

        private List<Object> parseArray() {
            enter();
            i++; // [
            List<Object> list = new ArrayList<Object>();
            skipWs();
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
                leave();
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (i >= s.length()) throw new IllegalArgumentException("eof");
                char c = s.charAt(i++);
                if (c == ']') {
                    leave();
                    return list;
                }
                if (c != ',') throw new IllegalArgumentException("comma");
            }
        }

        private String parseString() {
            i++; // opening quote
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (i >= s.length()) throw new IllegalArgumentException("escape");
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u': {
                            if (i + 4 > s.length()) throw new IllegalArgumentException("unicode");
                            int cp = 0;
                            for (int k = 0; k < 4; k++) {
                                int d = Character.digit(s.charAt(i++), 16);
                                if (d < 0) throw new IllegalArgumentException("unicode");
                                cp = (cp << 4) | d;
                            }
                            sb.append((char) cp);
                            break;
                        }
                        default:
                            throw new IllegalArgumentException("escape");
                    }
                } else {
                    if (c < 0x20) throw new IllegalArgumentException("control");
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Object parseNumber() {
            int start = i;
            if (s.charAt(i) == '-') i++;
            if (i >= s.length()) throw new IllegalArgumentException("number");
            if (s.charAt(i) == '0') {
                i++;
            } else if (s.charAt(i) >= '1' && s.charAt(i) <= '9') {
                while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            } else {
                throw new IllegalArgumentException("number");
            }
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                int frac = i;
                while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
                if (i == frac) throw new IllegalArgumentException("number");
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                int exp = i;
                while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
                if (i == exp) throw new IllegalArgumentException("number");
            }
            String text = s.substring(start, i);
            try {
                double d = Double.parseDouble(text);
                if (Double.isNaN(d) || Double.isInfinite(d)) throw new IllegalArgumentException("number");
                return Double.valueOf(d);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("number");
            }
        }

        private void expect(String word) {
            if (!s.startsWith(word, i)) throw new IllegalArgumentException("literal");
            i += word.length();
        }

        private void enter() {
            if (++depth > MAX_DEPTH) throw new IllegalArgumentException("depth");
        }

        private void leave() {
            depth--;
        }

        private void skipWs() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                    i++;
                } else {
                    break;
                }
            }
        }
    }
}
