package app.roam.pocket;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;

/**
 * Pure-Java probe for real hardlink support in an app-private directory.
 * Used only for brand-new Roam environments: existing environments always keep
 * PRoot's --link2symlink compatibility mode because they may already contain
 * emulated hardlinks created by that extension.
 */
public final class HardlinkProbe {
    private HardlinkProbe() {}

    public static boolean supportsHardlinks(File dir) {
        if (dir == null) return false;
        File a = null;
        File b = null;
        try {
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) return false;
            if (!dir.isDirectory()) return false;
            String base = ".roam-hardlink-probe-" + Long.toHexString(System.nanoTime());
            a = new File(dir, base + "-a");
            b = new File(dir, base + "-b");
            if (b.exists() || a.exists()) return false;
            FileOutputStream out = new FileOutputStream(a, false);
            try {
                out.write(1);
            } finally {
                out.close();
            }
            Files.createLink(b.toPath(), a.toPath());
            return Files.isRegularFile(b.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(b.toPath());
        } catch (Throwable t) {
            return false;
        } finally {
            deleteQuietly(b);
            deleteQuietly(a);
        }
    }

    private static void deleteQuietly(File f) {
        if (f == null) return;
        try {
            Files.deleteIfExists(f.toPath());
        } catch (Throwable ignored) {}
    }
}
