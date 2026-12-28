package app.roam.pocket;

import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.system.StructTimespec;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Iterator;
import org.json.JSONObject;

/** One launch, one read-only scan of packaged inputs, in parallel with Node boot.
 * Never invents cache hits: exports current stat tuples, not expected tuples or hashes.
 * No user-home entries. Missing or late results simply take the normal guest path. */
final class StartupIndex {
    static String name() { return "roam-start-" + java.util.UUID.randomUUID(); }
    private static long ns(StructTimespec t) { return t.tv_sec * 1000000000L + t.tv_nsec; }
    static void start(File root, File home, String name, Process owner) {
        Thread t = new Thread(() -> scan(root, home, name, owner), "roam-stat");
        t.setDaemon(true);
        t.start();
    }
    private static void scan(File root, File home, String name, Process owner) {
        File cache = new File(home, ".pi/roam/cache");
        File state = new File(cache, "fast23-state.json");
        File temp = new File(cache, name + ".part");
        try {
            if (!state.isFile() || state.length() > 4194304 || !state.getCanonicalFile().equals(state)) return;
            JSONObject saved = new JSONObject(new String(Files.readAllBytes(state.toPath()), StandardCharsets.UTF_8));
            if (saved.optInt("schema") != 1) return;
            StringBuilder out = new StringBuilder(512 * 1024);
            for (String group : new String[]{"files", "dirs"}) {
                Iterator<String> keys = saved.getJSONObject(group).keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    if (!key.startsWith("/opt/pi-roam/") || key.length() > 1024 || key.contains("/../")
                            || key.indexOf('\n') >= 0 || key.indexOf('\t') >= 0 || key.indexOf('\r') >= 0) continue;
                    if (out.length() > 2097152) return;
                    try {
                        StructStat s = Os.lstat(root.getPath() + key);
                        if (group.equals("files") ? !OsConstants.S_ISREG(s.st_mode) : !OsConstants.S_ISDIR(s.st_mode)) continue;
                        out.append(key).append('\t').append(s.st_dev).append(':').append(s.st_ino).append(':')
                           .append(s.st_size).append(':').append(ns(s.st_mtim)).append(':').append(ns(s.st_ctim)).append('\n');
                    } catch (android.system.ErrnoException ignored) { /* guest handles miss */ }
                }
            }
            if (!owner.isAlive() || !temp.createNewFile()) return;
            Files.write(temp.toPath(), out.toString().getBytes(StandardCharsets.UTF_8));
            if (owner.isAlive()) Os.rename(temp.getPath(), new File(cache, name).getPath());
            long keepAfter = System.currentTimeMillis() - 60000L;
            File[] old = cache.listFiles();
            if (old != null) for (File f : old) {
                String n = f.getName();
                if (n.startsWith("roam-start-") && !n.equals(name) && f.lastModified() < keepAfter) f.delete();
            }
        } catch (Exception ignored) { /* No acceleration is required for correctness. */ }
        finally { temp.delete(); }
    }
}
