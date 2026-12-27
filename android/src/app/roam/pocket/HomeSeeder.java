package app.roam.pocket;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java seeding of the persistent app home from the payload's bundled
 * plugins. Kept free of Android imports so host tests can exercise the exact
 * upgrade path used by PocketRuntime.
 *
 * Invariants:
 * - only files under files/home/.pi/roam/plugins/<bundled-name> and the two
 *   shell markers are touched; model config, sessions, Pi stores, secrets and
 *   user plugins stay untouched;
 * - bundled plugins are refreshed when the payload hash changes (or a bundled
 *   plugin is missing);
 * - plugins this shell bundled before but the new payload no longer ships are
 *   removed (migrating e.g. old roam.desktop to native Home), without touching
 *   user-installed plugins or Pi's own pi.json switches.
 */
public final class HomeSeeder {
    private static final String EXTRAS_ID = ".roam/extras-id";
    private static final String EXTRAS_PLUGINS = ".roam/extras-plugins.txt";

    public static final class Result {
        public final List<String> bundled = new ArrayList<String>();
        public final List<String> removed = new ArrayList<String>();
        public final boolean copied;
        public final boolean needsCopy;

        Result(List<String> bundled, List<String> removed, boolean copied, boolean needsCopy) {
            this.bundled.addAll(bundled);
            this.removed.addAll(removed);
            this.copied = copied;
            this.needsCopy = needsCopy;
        }
    }

    private HomeSeeder() {}

    public static Result seed(File rootfsDir, File homeDir, String archiveSha256,
                              List<String> capturedPreviousBundled) {
        homeDir.mkdirs();
        new File(homeDir, ".roam").mkdirs();
        File pluginsDir = new File(homeDir, ".pi/roam/plugins");
        pluginsDir.mkdirs();
        new File(homeDir, ".config/pi").mkdirs();
        new File(homeDir, ".local/state/roam").mkdirs();
        new File(homeDir, ".local/share").mkdirs();
        new File(homeDir, ".local/bin").mkdirs();

        File extras = new File(rootfsDir, "opt/roam-extras/plugins");
        File idMarker = new File(homeDir, EXTRAS_ID);
        File listMarker = new File(homeDir, EXTRAS_PLUGINS);

        List<String> bundled = new ArrayList<String>();
        PayloadPolicy.collectBundledNames(extras, bundled);
        List<String> previous = PayloadPolicy.parsePluginList(readText(listMarker));
        if (capturedPreviousBundled != null) {
            for (String name : capturedPreviousBundled) {
                if (PayloadPolicy.validPluginFolderName(name) && !previous.contains(name)) {
                    previous.add(name);
                }
            }
        }

        List<String> obsolete = PayloadPolicy.pluginsToRemove(previous, bundled);
        for (String name : obsolete) {
            deleteRecursively(new File(pluginsDir, name));
        }

        boolean needCopy = PayloadPolicy.extrasNeedCopy(archiveSha256, readText(idMarker), bundled,
                name -> new File(new File(pluginsDir, name), "plugin.json").isFile());
        boolean copied = false;
        if (needCopy) {
            File[] children = extras.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!child.isDirectory() || !new File(child, "plugin.json").isFile()) continue;
                    String name = child.getName();
                    if (!PayloadPolicy.validPluginFolderName(name)) continue;
                    File target = new File(pluginsDir, name);
                    deleteRecursively(target);
                    try {
                        copyDir(child, target);
                        copied = true;
                    } catch (IOException ignored) {}
                }
            }
            try {
                writeTextAtomic(idMarker, archiveSha256 == null ? "" : archiveSha256);
            } catch (IOException ignored) {}
        }
        try {
            writeTextAtomic(listMarker, PayloadPolicy.formatPluginList(bundled));
        } catch (IOException ignored) {}
        return new Result(bundled, obsolete, copied, needCopy);
    }

    private static void copyDir(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) throw new IOException("mkdirs failed");
            File[] children = src.listFiles();
            if (children == null) return;
            for (File c : children) copyDir(c, new File(dst, c.getName()));
        } else {
            File parent = dst.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("mkdirs failed");
            FileInputStream in = new FileInputStream(src);
            FileOutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                try { in.close(); } catch (IOException ignored) {}
                try { out.close(); } catch (IOException ignored) {}
            }
            if (src.canExecute()) dst.setExecutable(true, true);
        }
    }

    private static String readText(File file) {
        if (!file.isFile()) return null;
        try {
            FileInputStream in = new FileInputStream(file);
            byte[] buf = new byte[8192];
            int n = in.read(buf);
            in.close();
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeTextAtomic(File target, String text) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("mkdirs failed");
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp, false);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } finally {
            out.close();
        }
        try {
            Files.move(tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null) return;
        try {
            if (!Files.exists(f.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
            if (Files.isSymbolicLink(f.toPath()) || !f.isDirectory()) {
                Files.deleteIfExists(f.toPath());
                return;
            }
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursively(c);
            }
            Files.deleteIfExists(f.toPath());
        } catch (IOException ignored) {}
    }
}
