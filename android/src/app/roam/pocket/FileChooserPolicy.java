package app.roam.pocket;

/**
 * Pure policy for the trusted-local WebView file chooser (wallpapers and
 * the original Roam composer attachments). No Android imports so host tests can cover it.
 */
public final class FileChooserPolicy {
    public static final long MAX_PICKED_BYTES = 25L * 1024L * 1024L;
    private static final String[] IMAGE_EXTENSIONS = {
            ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".heic", ".heif", ".avif"
    };

    private FileChooserPolicy() {}

    public static boolean isTrustedLocalUrl(String url, int port) {
        if (url == null || port <= 0) return false;
        try {
            java.net.URI uri = new java.net.URI(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            int p = uri.getPort();
            if (!"http".equalsIgnoreCase(scheme)) return false;
            if (!"127.0.0.1".equals(host) && !"localhost".equals(host)) return false;
            return p == port;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Accepts image MIME types (image/* or image/png) and common image extensions. */
    public static boolean isImageAccept(String accept) {
        if (accept == null) return false;
        String a = accept.trim().toLowerCase(java.util.Locale.US);
        if (a.length() == 0) return false;
        if (a.startsWith("image/")) {
            String rest = a.substring("image/".length());
            if (rest.length() == 0 || rest.equals("*")) return true;
            for (int i = 0; i < rest.length(); i++) {
                char c = rest.charAt(i);
                if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '+' || c == '.' || c == '-')) {
                    return false;
                }
            }
            return true;
        }
        for (String ext : IMAGE_EXTENSIONS) {
            if (a.equals(ext)) return true;
        }
        return false;
    }

    /** Wallpaper requests keep the stricter image policy, unlike the attachment picker. */
    public static boolean isImageOnlyRequest(String[] acceptTypes) {
        if (acceptTypes == null || acceptTypes.length == 0) return false;
        boolean saw = false;
        for (String raw : acceptTypes) {
            if (raw == null) continue;
            String[] parts = raw.split(",");
            for (String part : parts) {
                String p = part == null ? "" : part.trim();
                if (p.length() == 0) continue;
                if (!isImageAccept(p)) return false;
                saw = true;
            }
        }
        return saw;
    }

    /** MIME type handed to the system picker for an image-only request. */
    public static String pickerMimeType(String[] acceptTypes) {
        if (!isImageOnlyRequest(acceptTypes)) return "*/*";
        String common = null;
        for (String raw : acceptTypes) {
            if (raw == null) continue;
            String[] parts = raw.split(",");
            for (String part : parts) {
                String p = part == null ? "" : part.trim().toLowerCase(java.util.Locale.US);
                if (p.length() == 0 || !p.startsWith("image/")) continue;
                if (p.endsWith("/*")) return "image/*";
                if (common == null) common = p;
                else if (!common.equals(p)) return "image/*";
            }
        }
        return common == null ? "image/*" : common;
    }

    public static boolean allowChooser(String pageUrl, int port, String[] acceptTypes,
                                       boolean captureEnabled, int mode) {
        if (!isTrustedLocalUrl(pageUrl, port)) return false;
        if (captureEnabled) return false;
        // FileChooserParams.MODE_OPEN = 0, MODE_OPEN_MULTIPLE = 1, MODE_SAVE = 2.
        if (mode != 0 && mode != 1) return false;
        return true;
    }

    /** General attachments are chosen by the user, not subject to wallpaper MIME/size rules. */
    public static boolean allowAttachment(String scheme) {
        return "content".equalsIgnoreCase(scheme);
    }

    public static boolean allowPickedUri(String scheme, String mimeType, long sizeBytes) {
        return allowPickedUri(scheme, mimeType, sizeBytes, null);
    }

    public static boolean allowPickedUri(String scheme, String mimeType, long sizeBytes, String displayName) {
        if (!"content".equalsIgnoreCase(scheme)) return false;
        boolean imageMime = false;
        if (mimeType != null) {
            String m = mimeType.trim().toLowerCase(java.util.Locale.US);
            if (m.startsWith("image/")) imageMime = true;
            else if (!(m.length() == 0 || "application/octet-stream".equals(m))) return false;
        }
        boolean imageName = false;
        if (displayName != null) {
            String n = displayName.trim().toLowerCase(java.util.Locale.US);
            for (String ext : IMAGE_EXTENSIONS) {
                if (n.endsWith(ext)) { imageName = true; break; }
            }
        }
        if (!imageMime && !imageName) return false;
        if (sizeBytes > MAX_PICKED_BYTES) return false;
        // Unknown size (-1) is allowed; the page still receives the URI.
        return true;
    }
}
