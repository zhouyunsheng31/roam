package app.roam.pocket;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-Java helpers for the bundled instant desktop page: fixed local origin,
 * boot injection, allowed asset paths and the non-sensitive status payload
 * pushed to the instant WebView. No Android imports so host JVM tests cover it.
 */
public final class InstantPage {
    public static final String ORIGIN = "https://instant.roam.local";
    public static final String ORIGINS = ORIGIN;
    public static final String URL = ORIGIN + "/index.html";
    public static final String PLACEHOLDER = "<!--ROAM_INSTANT_BOOT_SLOT-->";
    /** Must match the JS object the bundled instant UI calls (window.__RoamInstantNative). */
    public static final String BRIDGE_OBJECT = "__RoamInstantNative";
    public static final String WALLPAPER_PATH = "/wallpaper.dataurl";
    public static final int SPLIT_WALLPAPER_MIN_CHARS = 100_000;
    public static final int SPLIT_WALLPAPER_MAX_CHARS = 4_000_000;

    private InstantPage() {}

    public static boolean isInstantOriginString(String value) {
        if (value == null) return false;
        String v = value.trim();
        return v.equals(ORIGIN) || v.startsWith(ORIGIN + "/");
    }

    public static boolean isInstantResource(String url) {
        return isInstantUrl(url) || isWallpaperRequest(url);
    }

    public static boolean isWallpaperRequest(String url) {
        if (url == null) return false;
        int cut = url.indexOf('#');
        if (cut >= 0) url = url.substring(0, cut);
        cut = url.indexOf('?');
        if (cut >= 0) url = url.substring(0, cut);
        return url.equals(ORIGIN + WALLPAPER_PATH);
    }

    public static boolean isInstantUrl(String url) {
        if (url == null) return false;
        int cut = url.indexOf('#');
        if (cut >= 0) url = url.substring(0, cut);
        cut = url.indexOf('?');
        if (cut >= 0) url = url.substring(0, cut);
        if (!url.startsWith(ORIGIN + "/")) return false;
        String path = url.substring(ORIGIN.length() + 1);
        return path.isEmpty() || path.equals("index.html") || path.equals("manifest.json");
    }

    /** Allowed packaged asset path inside assets/instant/ for a local URL, or null (blocked). */
    public static String assetPathFor(String url) {
        if (url == null) return null;
        int cut = url.indexOf('#');
        if (cut >= 0) url = url.substring(0, cut);
        cut = url.indexOf('?');
        if (cut >= 0) url = url.substring(0, cut);
        if (!url.startsWith(ORIGIN + "/")) return null;
        String path = url.substring(ORIGIN.length() + 1);
        if (path.isEmpty() || path.equals("index.html")) return "index.html";
        if (path.equals("manifest.json")) return "manifest.json";
        return null;
    }

    public static String contentTypeFor(String assetPath) {
        if ("index.html".equals(assetPath)) return "text/html";
        if ("manifest.json".equals(assetPath)) return "application/json";
        return "application/octet-stream";
    }

    /** Inject the boot payload before the main inline script; never loses the placeholder contract. */
    public static String injectBoot(String html, String bootJson) {
        if (html == null) return null;
        String safe;
        if (bootJson == null || bootJson.isEmpty()) {
            safe = "null";
        } else {
            // The caller builds bootJson via MiniJson.stringify; do not parse+reserialize
            // multi-MB custom wallpapers here (main-thread cost). Escaping '<' makes the
            // JSON safe inside an inline <script> block.
            safe = MiniJson.scriptSafe(bootJson);
        }
        // Inert template boot channel: <template id="roam-instant-boot">JSON</template>
        // parsed with JSON.parse (no multi-MB JS object literal); escaping &,<,> keeps JSON
        // semantics through the HTML template parser and prevents any tag breakout.
        String tag = "<template id=\"roam-instant-boot\">" + safe + "</template>";
        int idx = html.indexOf(PLACEHOLDER);
        if (idx >= 0) {
            return html.substring(0, idx) + tag + html.substring(idx + PLACEHOLDER.length());
        }
        int head = html.indexOf("<head>");
        if (head >= 0) {
            int after = head + "<head>".length();
            return html.substring(0, after) + tag + html.substring(after);
        }
        return tag + html;
    }

    public static String statusMessage(StatusSnapshot s) {
        if (s == null) return "正在准备 Roam…";
        switch (s.phase) {
            case BOOTING:
                if (!s.payloadReady && s.extractPercent > 0) {
                    return "正在准备 Roam 的运行环境 · " + s.extractPercent + "%";
                }
                return "正在准备 Roam 的运行环境…";
            case PROOT_STARTING:
                return "正在启动 Roam…";
            case READY:
                return "正在打开 Roam 桌面…";
            case STOPPING:
                return "正在暂停 Roam…";
            case ERROR:
                return "Roam 暂时没能启动";
            case DEGRADED:
                return s.errorCode != null ? "Roam 需要重启" : "Roam 已暂停";
            default:
                return "正在准备 Roam…";
        }
    }

    /** Non-sensitive status payload for the instant page bridge/boot (no paths, URLs, logs, secrets). */
    public static Map<String, Object> statusMap(StatusSnapshot s) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (s == null) {
            out.put("phase", "BOOTING");
            out.put("piReady", Boolean.FALSE);
            out.put("failed", Boolean.FALSE);
            out.put("extractPercent", 0L);
            out.put("message", "正在准备 Roam…");
            return out;
        }
        boolean failed = s.phase == StatusSnapshot.Phase.ERROR
                || (s.phase == StatusSnapshot.Phase.DEGRADED && s.errorCode != null);
        out.put("phase", s.phase.wire);
        out.put("piReady", Boolean.valueOf(s.phase == StatusSnapshot.Phase.READY));
        out.put("failed", Boolean.valueOf(failed));
        out.put("extractPercent", (long) s.extractPercent);
        out.put("message", statusMessage(s));
        return out;
    }

    public static String statusJson(StatusSnapshot s) {
        return MiniJson.stringify(statusMap(s));
    }

    /** Event JSON for window.__roamInstantReceive: {"event":"status","status":{...}}. */
    public static String statusEventJson(StatusSnapshot s) {
        Map<String, Object> ev = new LinkedHashMap<String, Object>();
        ev.put("event", "status");
        ev.put("status", statusMap(s));
        return MiniJson.stringify(ev);
    }

    public static String simpleEventJson(String event) {
        Map<String, Object> ev = new LinkedHashMap<String, Object>();
        ev.put("event", event);
        return MiniJson.stringify(ev);
    }
}
