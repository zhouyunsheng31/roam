package app.roam.pocket;

import java.util.Locale;

/**
 * Pure policy for plugin-registered local Web apps. No Android imports so the
 * host JVM tests can exercise every rule.
 *
 * A registered app is an independent loopback origin:
 *   http://127.0.0.2..254:1024..65535
 * The origin must be spelled canonically (no userinfo, no leading zeros, no
 * domain/localhost/other IP) and match an entry in the plugin's registry. This
 * class only parses/accepts origins; trust is granted solely by
 * LocalWebRegistry reading the plugin's registry.json.
 */
public final class LocalWebPolicy {
    public static final int MIN_PORT = 1024;
    public static final int MAX_PORT = 65535;
    private static final int MAX_URL_LENGTH = 16384;

    private LocalWebPolicy() {}

    /**
     * Returns the canonical origin ("http://127.0.0.x:port") for a URL that
     * addresses the registered-app space, or null. Path, query and fragment are
     * allowed but never part of the returned origin.
     */
    public static String registeredOriginOrNull(String rawUrl) {
        if (rawUrl == null) return null;
        int len = rawUrl.length();
        if (len < 7 + 9 + 2 || len > MAX_URL_LENGTH) return null;
        if (!rawUrl.regionMatches(true, 0, "http://", 0, 7)) return null;
        int authStart = 7;
        int authEnd = len;
        for (int i = authStart; i < len; i++) {
            char c = rawUrl.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                authEnd = i;
                break;
            }
            if (c <= 0x20 || c == 0x7f || c == '\\' || c == '@') return null;
        }
        if (authEnd <= authStart) return null;
        String authority = rawUrl.substring(authStart, authEnd);
        int colon = authority.indexOf(':');
        if (colon <= 0 || colon != authority.lastIndexOf(':')) return null;
        String host = authority.substring(0, colon);
        String portText = authority.substring(colon + 1);
        if (!isCanonicalAppHost(host)) return null;
        if (!isCanonicalPort(portText)) return null;
        int port = Integer.parseInt(portText);
        if (port < MIN_PORT || port > MAX_PORT) return null;
        return "http://" + host + ":" + port;
    }

    /** True only for the exact canonical origin string (no path/query/fragment). */
    public static boolean isCanonicalAppOrigin(String origin) {
        if (origin == null || origin.length() > 64) return false;
        String parsed = registeredOriginOrNull(origin);
        return parsed != null && parsed.equals(origin);
    }

    /** True when rawUrl has the same app origin as canonicalOrigin (http only). */
    public static boolean sameAppOrigin(String rawUrl, String canonicalOrigin) {
        if (canonicalOrigin == null) return false;
        String parsed = registeredOriginOrNull(rawUrl);
        return parsed != null && parsed.equals(canonicalOrigin);
    }

    /** True for ws:// or wss:// on the app's own host+port (same gateway). */
    public static boolean sameAppWebSocket(String rawUrl, String canonicalOrigin) {
        if (rawUrl == null || canonicalOrigin == null || !isCanonicalAppOrigin(canonicalOrigin)) return false;
        int skip;
        if (rawUrl.regionMatches(true, 0, "ws://", 0, 5)) {
            skip = 5;
        } else if (rawUrl.regionMatches(true, 0, "wss://", 0, 6)) {
            skip = 6;
        } else {
            return false;
        }
        String asHttp = "http://" + rawUrl.substring(skip);
        String parsed = registeredOriginOrNull(asHttp);
        return parsed != null && parsed.equals(canonicalOrigin);
    }

    /**
     * Local/loopback host test used to keep a local app's WebView away from Pi
     * and other local loopback services. Hostname must already be normalized by
     * the caller (for Android, Uri.getHost()).
     */
    public static boolean isLocalHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.US);
        if (h.length() == 0) return false;
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.length() >= 2 && h.charAt(0) == '[' && h.charAt(h.length() - 1) == ']') {
            h = h.substring(1, h.length() - 1);
        }
        if (h.length() == 0) return false;
        if ("localhost".equals(h) || h.endsWith(".localhost")
                || "0.0.0.0".equals(h) || "::".equals(h) || "::1".equals(h)
                || "0:0:0:0:0:0:0:1".equals(h)) {
            return true;
        }
        if (h.startsWith("0x") || h.startsWith("::ffff:")) return true;
        if (isAllDigits(h)) return true; // integer host forms (e.g. 2130706433) are local addresses
        String[] parts = h.split("\\.", -1);
        if (parts.length >= 1 && parts.length <= 4) {
            long first = parseNumericPart(parts[0]);
            if (first == 127L || first == 0L) {
                boolean allNumeric = true;
                for (int i = 1; i < parts.length; i++) {
                    if (parseNumericPart(parts[i]) < 0) { allNumeric = false; break; }
                }
                if (allNumeric) return true;
            }
        }
        return false;
    }

    private static boolean isAllDigits(String s) {
        if (s.length() == 0) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /** Decimal, 0x hex or leading-zero octal IPv4 component; -1 if not numeric. */
    private static long parseNumericPart(String s) {
        if (s == null || s.length() == 0 || s.length() > 16) return -1;
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) {
                if (s.length() == 2) return -1;
                return Long.parseLong(s.substring(2), 16);
            }
            if (s.length() > 1 && s.charAt(0) == '0') {
                for (int i = 1; i < s.length(); i++) {
                    char c = s.charAt(i);
                    if (c < '0' || c > '7') return -1;
                }
                return Long.parseLong(s, 8);
            }
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < '0' || c > '9') return -1;
            }
            return Long.parseLong(s, 10);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isCanonicalAppHost(String host) {
        if (host == null) return false;
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        if (!"127".equals(parts[0]) || !"0".equals(parts[1]) || !"0".equals(parts[2])) return false;
        int last = parseCanonicalOctet(parts[3]);
        return last >= 2 && last <= 254;
    }

    private static int parseCanonicalOctet(String s) {
        if (s == null || s.length() == 0 || s.length() > 3) return -1;
        if (s.length() > 1 && s.charAt(0) == '0') return -1;
        int value = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            value = value * 10 + (c - '0');
        }
        return value;
    }

    private static boolean isCanonicalPort(String s) {
        if (s == null || s.length() == 0 || s.length() > 5) return false;
        if (s.charAt(0) == '0') return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }
}
