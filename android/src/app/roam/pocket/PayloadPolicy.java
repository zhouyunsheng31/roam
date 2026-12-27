package app.roam.pocket;

import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure upgrade/seed decisions for the bundled payload, kept free of Android
 * imports so host tests can cover fresh install, same-version second start and
 * payload/plugin upgrade paths.
 */
public final class PayloadPolicy {
    private static final Pattern SHA = Pattern.compile("\"archiveSha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"");

    private PayloadPolicy() {}

    public static String markerArchiveSha(String markerText) {
        if (markerText == null) return null;
        Matcher m = SHA.matcher(markerText);
        return m.find() ? m.group(1) : null;
    }

    /** Rootfs is reusable only when its marker matches this payload and key files exist. */
    public static boolean rootfsMatches(String expectedArchiveSha, String markerText, boolean requiredFilesPresent) {
        if (expectedArchiveSha == null || expectedArchiveSha.length() == 0 || !requiredFilesPresent) return false;
        String got = markerArchiveSha(markerText);
        return expectedArchiveSha.equals(got);
    }

    /**
     * Bundled plugins must be (re)copied when the payload changed, when no marker
     * was written yet, or when any expected bundled plugin is missing from home.
     * The marker is the full payload archive hash, so any plugin/rootfs change in
     * a new APK changes it and cannot be skipped as "same marker".
     */
    public static boolean extrasNeedCopy(String expectedArchiveSha, String extrasMarkerText,
                                         List<String> bundledNames, Predicate<String> pluginPresent) {
        String have = extrasMarkerText == null ? "" : extrasMarkerText.trim();
        if (expectedArchiveSha == null || !expectedArchiveSha.equals(have)) return true;
        if (bundledNames != null) {
            for (String name : bundledNames) {
                if (pluginPresent != null && !pluginPresent.test(name)) return true;
            }
        }
        return false;
    }

    /** Folder names are simple path segments, never paths. */
    public static boolean validPluginFolderName(String name) {
        if (name == null) return false;
        String n = name.trim();
        if (n.length() == 0 || n.length() > 96) return false;
        if (".".equals(n) || "..".equals(n)) return false;
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    /** Parses the persisted newline-separated bundled plugin folder list. */
    public static java.util.List<String> parsePluginList(String text) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (text == null) return out;
        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            String name = line == null ? "" : line.trim();
            if (validPluginFolderName(name) && !out.contains(name)) out.add(name);
        }
        return out;
    }

    public static String formatPluginList(java.util.List<String> names) {
        StringBuilder sb = new StringBuilder();
        if (names != null) {
            for (String name : names) {
                if (validPluginFolderName(name)) sb.append(name.trim()).append('\n');
            }
        }
        return sb.toString();
    }

    /** Old shell-bundled plugins that a new payload no longer ships. */
    public static java.util.List<String> pluginsToRemove(java.util.List<String> previousBundled,
                                                         java.util.List<String> currentBundled) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (previousBundled == null) return out;
        for (String name : previousBundled) {
            if (!validPluginFolderName(name)) continue;
            boolean present = false;
            if (currentBundled != null) {
                for (String cur : currentBundled) {
                    if (name.equals(cur)) { present = true; break; }
                }
            }
            if (!present && !out.contains(name)) out.add(name);
        }
        return out;
    }

    /** Names of bundled plugin dirs that contain a plugin.json manifest. */
    public static void collectBundledNames(java.io.File extrasDir, List<String> out) {
        if (extrasDir == null || !extrasDir.isDirectory()) return;
        java.io.File[] children = extrasDir.listFiles();
        if (children == null) return;
        for (java.io.File child : children) {
            if (child.isDirectory() && new java.io.File(child, "plugin.json").isFile()) {
                out.add(child.getName());
            }
        }
    }
}
