package app.roam.pocket;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Desktop state fingerprint shared with Pi's native Home (home-app.tsx).
 * Algorithm (contract instant-start/CONTRACT.md §4.3):
 *   fnv1a64 over UTF-8 bytes, 16 lowercase hex digits zero padded;
 *   wallpaperKey = preset:&lt;id&gt; | custom:&lt;fnv(dataUrl)&gt;:&lt;name&gt; | theme;
 *   pagesKey = pages.map(page =&gt; page.map(c =&gt; c ?? "").join("\u001f")).join("\u001e");
 *   input = "roam-desktop-fingerprint-v1\n" + avatar + "\n" + wallpaperKey + "\n" + pagesKey.
 * Only avatar/wallpaper/pages take part (themeColor is not a Launcher visual). Pure Java for host tests.
 */
public final class InstantFingerprint {
    private static final BigInteger FNV_OFFSET = new BigInteger("14695981039346656037");
    private static final BigInteger FNV_PRIME = new BigInteger("1099511628211");
    private static final BigInteger MASK64 = new BigInteger("FFFFFFFFFFFFFFFF", 16);
    private static final char SEP_CELL = '\u001f';
    private static final char SEP_PAGE = '\u001e';

    private InstantFingerprint() {}

    public static String fnv1a64Hex(String text) {
        if (text == null) text = "";
        return fnv1a64Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String fnv1a64Hex(byte[] bytes) {
        // Use two 32-bit halves indirectly via BigInteger for clarity; inputs are small strings
        // (custom data URLs up to ~4 MB: caller may use streaming variant for perf).
        BigInteger h = FNV_OFFSET;
        BigInteger prime = FNV_PRIME;
        for (int i = 0; i < bytes.length; i++) {
            h = h.xor(BigInteger.valueOf(bytes[i] & 0xffL));
            h = h.multiply(prime).and(MASK64);
        }
        return hex16(h);
    }

    /** Streaming FNV-1a over a String's UTF-8 bytes without copying (for multi-MB data URLs). */
    public static String fnv1a64HexStreaming(String text) {
        long h = 0xcbf29ce484222325L;
        if (text == null) return hex16Long(h);
        // Encode code point by code point to UTF-8 to avoid allocating a 4 MB array.
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            int cp;
            if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(text.charAt(i + 1))) {
                cp = Character.toCodePoint(c, text.charAt(i + 1));
                i += 2;
            } else {
                cp = c;
                i++;
            }
            if (cp < 0x80) {
                h = (h ^ (cp & 0xff)) * 0x100000001b3L;
            } else if (cp < 0x800) {
                h = (h ^ (0xC0 | (cp >> 6))) * 0x100000001b3L;
                h = (h ^ (0x80 | (cp & 0x3F))) * 0x100000001b3L;
            } else if (cp < 0x10000) {
                h = (h ^ (0xE0 | (cp >> 12))) * 0x100000001b3L;
                h = (h ^ (0x80 | ((cp >> 6) & 0x3F))) * 0x100000001b3L;
                h = (h ^ (0x80 | (cp & 0x3F))) * 0x100000001b3L;
            } else {
                h = (h ^ (0xF0 | (cp >> 18))) * 0x100000001b3L;
                h = (h ^ (0x80 | ((cp >> 12) & 0x3F))) * 0x100000001b3L;
                h = (h ^ (0x80 | ((cp >> 6) & 0x3F))) * 0x100000001b3L;
                h = (h ^ (0x80 | (cp & 0x3F))) * 0x100000001b3L;
            }
        }
        return hex16Long(h);
    }

    private static String hex16(BigInteger h) {
        String s = h.toString(16);
        StringBuilder sb = new StringBuilder(16);
        for (int i = s.length(); i < 16; i++) sb.append('0');
        sb.append(s);
        return sb.toString();
    }

    private static String hex16Long(long h) {
        String s = Long.toHexString(h);
        StringBuilder sb = new StringBuilder(16);
        for (int i = s.length(); i < 16; i++) sb.append('0');
        sb.append(s);
        return sb.toString();
    }

    /** Canonical wallpaper key; accepts a normalized wallpaper map. */
    public static String wallpaperKey(Object wallpaperValue) {
        Map<String, Object> w = MiniJson.asObject(wallpaperValue);
        if (w == null) return "preset:coast";
        String kind = MiniJson.asString(w.get("kind"));
        if ("preset".equals(kind)) {
            String id = MiniJson.asString(w.get("id"));
            return "preset:" + (id == null ? "coast" : id);
        }
        if ("custom".equals(kind)) {
            String dataUrl = MiniJson.asString(w.get("dataUrl"));
            if (dataUrl == null) dataUrl = "";
            String name = MiniJson.asString(w.get("name"));
            if (name == null) name = "";
            return "custom:" + fnv1a64HexStreaming(dataUrl) + ":" + name;
        }
        return "theme";
    }

    public static String pagesKey(Object pagesValue) {
        List<Object> pages = MiniJson.asArray(pagesValue);
        if (pages == null) return "";
        StringBuilder sb = new StringBuilder(256);
        boolean firstPage = true;
        for (Object pageValue : pages) {
            if (!firstPage) sb.append(SEP_PAGE);
            firstPage = false;
            List<Object> page = MiniJson.asArray(pageValue);
            if (page == null) continue;
            boolean firstCell = true;
            for (Object cellValue : page) {
                if (!firstCell) sb.append(SEP_CELL);
                firstCell = false;
                String cell = MiniJson.asString(cellValue);
                if (cell != null) sb.append(cell);
            }
        }
        return sb.toString();
    }

    /** Compute the final 16-hex fingerprint from raw launcher fields. */
    public static String compute(String avatar, Object wallpaper, Object pages) {
        String av = avatar == null ? "roam" : avatar;
        String input = "roam-desktop-fingerprint-v1\n" + av + "\n"
                + wallpaperKey(wallpaper) + "\n" + pagesKey(pages);
        return fnv1a64HexStreaming(input);
    }

    public static String compute(Map<String, Object> state) {
        if (state == null) return compute("roam", null, null);
        return compute(MiniJson.asString(state.get("avatar")), state.get("wallpaper"), state.get("pages"));
    }
}
