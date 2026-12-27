package app.roam.pocket;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pre-upgrade backup of the old built-in Pi Roam plugin sources.
 *
 * The payload replaces files/rootfs wholesale on an upgrade, so edits a user
 * made under /opt/pi-roam/plugins would otherwise be lost. This class copies
 * the old directory into persistent home (visible in PRoot as
 * /root/roam-backups/pi-roam-plugins/<old-archive-sha>/):
 *
 *   <backup>/plugins/<relative path under /opt/pi-roam/plugins>
 *   <backup>/README.md   human explanation + manual restore instructions
 *   <backup>/backup.json machine-readable file hashes and skipped entries
 *   <backup>/COMPLETE    written last, inside staging before the atomic rename
 *
 * Invariants:
 * - only reads the old rootfs plugin directory; never writes new rootfs code
 *   and never auto-restores an old backup over a newer payload;
 * - a backup directory already complete for the same old archive hash is
 *   reused (no duplicate backup on retries);
 * - staging is built beside the destination and renamed into place only after
 *   every file, README, manifest and COMPLETE marker is written; any failure
 *   deletes staging and throws so the caller can abort before rootfs swap;
 * - symlinked path components are never followed; in-root relative symlinks
 *   are recreated as links, out-of-root/absolute links and special files are
 *   skipped and recorded in backup.json + README instead of being traversed;
 * - pure Java (no Android imports) so host tests run the exact same code.
 */
public final class BuiltinPluginBackup {
    public static final String SOURCE_REL = "opt/pi-roam/plugins";
    public static final String BACKUP_REL = "roam-backups/pi-roam-plugins";
    public static final String GUEST_BACKUP_ROOT = "/root/roam-backups/pi-roam-plugins";

    private static final Pattern SHA_FIELD = Pattern.compile(
            "\"archiveSha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"");
    private static final Pattern VERSION_FIELD = Pattern.compile(
            "\"payloadVersion\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static final class Result {
        public final boolean sourcePresent;
        public final boolean created;
        public final boolean deduped;
        public final String id;
        public final File backupDir;
        public final int fileCount;
        public final long totalBytes;

        private Result(boolean sourcePresent, boolean created, boolean deduped,
                       String id, File backupDir, int fileCount, long totalBytes) {
            this.sourcePresent = sourcePresent;
            this.created = created;
            this.deduped = deduped;
            this.id = id;
            this.backupDir = backupDir;
            this.fileCount = fileCount;
            this.totalBytes = totalBytes;
        }
    }

    private static final class FileEntry {
        final String path;
        final long bytes;
        final String sha256;

        FileEntry(String path, long bytes, String sha256) {
            this.path = path;
            this.bytes = bytes;
            this.sha256 = sha256;
        }
    }

    private static final class LinkEntry {
        final String path;
        final String target;
        final String reason;

        LinkEntry(String path, String target, String reason) {
            this.path = path;
            this.target = target;
            this.reason = reason;
        }
    }

    private static final class State {
        final List<FileEntry> files = new ArrayList<FileEntry>();
        final List<LinkEntry> symlinks = new ArrayList<LinkEntry>();
        final List<LinkEntry> skippedSymlinks = new ArrayList<LinkEntry>();
        final List<String> skippedSpecial = new ArrayList<String>();
        long totalBytes = 0;
        byte[] copyBuffer = new byte[64 * 1024];
        MessageDigest md;
    }

    private BuiltinPluginBackup() {}

    /** True when the old rootfs has a plugins path (including a symlink that must be refused). */
    public static boolean hasSource(File rootfsDir) {
        if (rootfsDir == null) return false;
        Path plugins = rootfsDir.toPath().resolve("opt").resolve("pi-roam").resolve("plugins");
        return Files.isSymbolicLink(plugins)
                || Files.exists(plugins, LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Backup the old built-in plugin directory before extracting a new payload.
     * Returns a skipped result if there is no old plugins directory (fresh
     * install). Throws IOException on any failure; callers must abort the
     * upgrade and keep the old rootfs intact.
     */
    public static Result backupBeforeUpgrade(File rootfsDir, File homeDir) throws IOException {
        if (rootfsDir == null || homeDir == null) {
            throw new IOException("rootfsDir/homeDir is null");
        }
        Path rootfs = rootfsDir.toPath().toAbsolutePath().normalize();
        Path opt = rootfs.resolve("opt");
        Path piRoam = opt.resolve("pi-roam");
        Path plugins = piRoam.resolve("plugins");
        for (Path part : new Path[]{opt, piRoam, plugins}) {
            if (Files.isSymbolicLink(part)) {
                throw new IOException("refusing symlinked old plugins path: " + part);
            }
        }
        if (!Files.exists(plugins, LinkOption.NOFOLLOW_LINKS)) {
            return new Result(false, false, false, null, null, 0, 0);
        }
        if (!Files.isDirectory(plugins, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("old plugins source is not a directory: " + plugins);
        }

        String archiveSha = null;
        String payloadVersion = "";
        Path marker = rootfs.resolve(".roam-base.json");
        if (Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            String markerText = readText(marker, 64 * 1024);
            if (markerText != null) {
                Matcher sha = SHA_FIELD.matcher(markerText);
                if (sha.find()) archiveSha = sha.group(1).toLowerCase(Locale.US);
                Matcher ver = VERSION_FIELD.matcher(markerText);
                if (ver.find()) payloadVersion = cleanOneLine(ver.group(1), 200);
            }
        }
        String id = archiveSha != null ? archiveSha : "unknown-"
                + Long.toHexString(plugins.toFile().lastModified());
        if (!SAFE_ID.matcher(id).matches() || ".".equals(id) || "..".equals(id)) {
            throw new IOException("unsafe backup id: " + id);
        }

        Path home = homeDir.toPath().toAbsolutePath().normalize();
        Path backupRoot = home.resolve("roam-backups");
        Path backupsRoot = backupRoot.resolve("pi-roam-plugins");
        checkDestinationAncestors(backupRoot, backupsRoot);
        Path finalDir = backupsRoot.resolve(id);

        if (Files.exists(finalDir, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isDirectory(finalDir, LinkOption.NOFOLLOW_LINKS)
                    && isComplete(finalDir, id)) {
                return new Result(true, false, true, id, finalDir.toFile(), 0, 0);
            }
            ensureDir(backupRoot);
            ensureDir(backupsRoot);
            Path quarantine = backupsRoot.resolve("." + id + ".incomplete-"
                    + System.currentTimeMillis());
            movePath(finalDir, quarantine);
        }

        ensureDir(backupRoot);
        ensureDir(backupsRoot);
        if (Files.isSymbolicLink(backupRoot) || Files.isSymbolicLink(backupsRoot)) {
            throw new IOException("backup destination became a symlink");
        }

        Path staging = backupsRoot.resolve("." + id + ".staging");
        deleteTreeNoFollow(staging);
        if (!staging.toFile().mkdirs()) {
            throw new IOException("cannot create backup staging directory");
        }
        Path stagingPlugins = staging.resolve("plugins");
        if (!stagingPlugins.toFile().mkdirs()) {
            deleteTreeNoFollow(staging);
            throw new IOException("cannot create backup plugins directory");
        }

        State state = new State();
        try {
            state.md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            deleteTreeNoFollow(staging);
            throw new IOException("SHA-256 unavailable", e);
        }
        try {
            copyDir(plugins, plugins, staging, state);
            String createdAt = isoNow();
            writeString(staging.resolve("backup.json"),
                    buildJson(id, archiveSha, payloadVersion, createdAt, state));
            writeString(staging.resolve("README.md"),
                    buildReadme(id, archiveSha, payloadVersion, createdAt, state));
            writeString(staging.resolve("COMPLETE"), "complete=true\nid=" + id + "\n");
            movePath(staging, finalDir);
        } catch (IOException e) {
            deleteTreeNoFollow(staging);
            throw e;
        } catch (RuntimeException e) {
            deleteTreeNoFollow(staging);
            throw new IOException("plugin backup failed: " + e.getMessage(), e);
        }
        return new Result(true, true, false, id, finalDir.toFile(),
                state.files.size(), state.totalBytes);
    }

    private static void checkDestinationAncestors(Path... paths) throws IOException {
        for (Path p : paths) {
            if (Files.isSymbolicLink(p)) {
                throw new IOException("refusing symlinked backup destination: " + p);
            }
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("backup destination is not a directory: " + p);
            }
        }
    }

    private static void ensureDir(Path dir) throws IOException {
        if (Files.isSymbolicLink(dir)) {
            throw new IOException("refusing symlinked backup destination: " + dir);
        }
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("backup destination is not a directory: " + dir);
        }
        if (!dir.toFile().mkdirs() && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("cannot create backup directory: " + dir);
        }
    }

    private static boolean isComplete(Path dir, String id) {
        Path complete = dir.resolve("COMPLETE");
        Path readme = dir.resolve("README.md");
        Path manifest = dir.resolve("backup.json");
        if (!Files.isRegularFile(complete, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(readme, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            if (Files.size(manifest) <= 0) return false;
            String text = readText(complete, 1024);
            return text != null && text.contains("complete=true") && text.contains("id=" + id);
        } catch (IOException e) {
            return false;
        }
    }

    private static void copyDir(Path srcRoot, Path srcDir, Path stagingRoot, State state)
            throws IOException {
        File[] children = srcDir.toFile().listFiles();
        if (children == null) {
            throw new IOException("cannot list old plugins directory: "
                    + srcRoot.relativize(srcDir));
        }
        Arrays.sort(children, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (File child : children) {
            Path p = child.toPath();
            String rel = srcRoot.relativize(p).toString().replace(File.separatorChar, '/');
            Path d = stagingRoot.resolve("plugins").resolve(rel).normalize();
            if (!d.startsWith(stagingRoot.normalize())) {
                throw new IOException("backup path escapes staging: " + rel);
            }
            if (Files.isSymbolicLink(p)) {
                String target = Files.readSymbolicLink(p).toString();
                if (isInternalRelativeLink(srcRoot, p, target)) {
                    ensureParent(d);
                    Files.createSymbolicLink(d, Paths.get(target));
                    state.symlinks.add(new LinkEntry(rel, cleanOneLine(target, 512), "internal"));
                } else {
                    state.skippedSymlinks.add(new LinkEntry(rel, cleanOneLine(target, 512),
                            "outside-or-absolute"));
                }
                continue;
            }
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(p, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e) {
                throw new IOException("cannot stat old plugin entry: " + rel, e);
            }
            if (attrs.isDirectory()) {
                if (!d.toFile().mkdirs() && !Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("cannot create backup directory: " + rel);
                }
                copyDir(srcRoot, p, stagingRoot, state);
            } else if (attrs.isRegularFile()) {
                copyFile(p, d, rel, state, attrs.lastModifiedTime().toMillis());
            } else {
                state.skippedSpecial.add(rel);
            }
        }
    }

    private static boolean isInternalRelativeLink(Path srcRoot, Path link, String target) {
        if (target == null || target.length() == 0) return false;
        Path targetPath;
        try {
            targetPath = Paths.get(target);
        } catch (RuntimeException e) {
            return false;
        }
        if (targetPath.isAbsolute()) return false;
        Path normalized = link.getParent().resolve(targetPath).normalize();
        return normalized.startsWith(srcRoot.toAbsolutePath().normalize());
    }

    private static void ensureParent(Path dest) throws IOException {
        Path parent = dest.getParent();
        if (parent == null) return;
        if (!parent.toFile().exists() && !parent.toFile().mkdirs()
                && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("cannot create backup parent directory: " + parent);
        }
    }

    private static void copyFile(Path src, Path dst, String rel, State state, long mtime) throws IOException {
        MessageDigest md = state.md;
        md.reset();
        byte[] buf = state.copyBuffer;
        long bytes = 0;
        InputStream in = new FileInputStream(src.toFile());
        OutputStream out = null;
        try {
            out = new FileOutputStream(dst.toFile());
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
                bytes += n;
            }
            out.flush();
        } finally {
            try { in.close(); } catch (IOException ignored) {}
            if (out != null) try { out.close(); } catch (IOException ignored) {}
        }
        if (src.toFile().canExecute()) dst.toFile().setExecutable(true, true);
        try {
            if (mtime > 0) dst.toFile().setLastModified(mtime);
        } catch (RuntimeException ignored) {}
        state.files.add(new FileEntry(rel, bytes, hex(md.digest())));
        state.totalBytes += bytes;
    }

    private static String buildJson(String id, String archiveSha, String payloadVersion,
                                    String createdAt, State state) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"schemaVersion\": 1,\n");
        sb.append("  \"complete\": true,\n");
        sb.append("  \"autoRestore\": false,\n");
        sb.append("  \"restorePolicy\": \"manual-only\",\n");
        field(sb, "id", id, true);
        field(sb, "createdAt", createdAt, true);
        field(sb, "sourceGuestPath", "/" + SOURCE_REL, true);
        field(sb, "backupGuestPath", GUEST_BACKUP_ROOT + "/" + id, true);
        field(sb, "archiveSha256", archiveSha == null ? "" : archiveSha, true);
        field(sb, "payloadVersion", payloadVersion == null ? "" : payloadVersion, true);
        sb.append("  \"fileCount\": ").append(state.files.size()).append(",\n");
        sb.append("  \"totalBytes\": ").append(state.totalBytes).append(",\n");
        sb.append("  \"files\": [");
        for (int i = 0; i < state.files.size(); i++) {
            FileEntry f = state.files.get(i);
            sb.append(i == 0 ? "\n" : ",\n");
            sb.append("    {\"path\":").append(JsonUtil.escape(f.path))
                    .append(",\"bytes\":").append(f.bytes)
                    .append(",\"sha256\":").append(JsonUtil.escape(f.sha256)).append("}");
        }
        sb.append(state.files.isEmpty() ? "],\n" : "\n  ],\n");
        sb.append("  \"preservedSymlinks\": [");
        for (int i = 0; i < state.symlinks.size(); i++) {
            LinkEntry l = state.symlinks.get(i);
            sb.append(i == 0 ? "\n" : ",\n");
            sb.append("    {\"path\":").append(JsonUtil.escape(l.path))
                    .append(",\"target\":").append(JsonUtil.escape(l.target)).append("}");
        }
        sb.append(state.symlinks.isEmpty() ? "],\n" : "\n  ],\n");
        sb.append("  \"skippedSymlinks\": [");
        for (int i = 0; i < state.skippedSymlinks.size(); i++) {
            LinkEntry l = state.skippedSymlinks.get(i);
            sb.append(i == 0 ? "\n" : ",\n");
            sb.append("    {\"path\":").append(JsonUtil.escape(l.path))
                    .append(",\"target\":").append(JsonUtil.escape(l.target))
                    .append(",\"reason\":").append(JsonUtil.escape(l.reason)).append("}");
        }
        sb.append(state.skippedSymlinks.isEmpty() ? "],\n" : "\n  ],\n");
        sb.append("  \"skippedSpecial\": [");
        for (int i = 0; i < state.skippedSpecial.size(); i++) {
            sb.append(i == 0 ? "\n    " : ",\n    ")
                    .append(JsonUtil.escape(state.skippedSpecial.get(i)));
        }
        sb.append(state.skippedSpecial.isEmpty() ? "]\n" : "\n  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static void field(StringBuilder sb, String key, String value, boolean comma) {
        sb.append("  \"").append(key).append("\": ").append(JsonUtil.escape(value));
        sb.append(comma ? ",\n" : "\n");
    }

    private static String buildReadme(String id, String archiveSha, String payloadVersion,
                                      String createdAt, State state) {
        String guestPath = GUEST_BACKUP_ROOT + "/" + id;
        StringBuilder sb = new StringBuilder();
        sb.append("# Roam 内置插件升级前备份说明\n\n");
        sb.append("- 备份 ID：`").append(id).append("`\n");
        sb.append("- 备份时间（UTC）：").append(createdAt).append("\n");
        sb.append("- 旧版 payload archiveSha256：`")
                .append(archiveSha == null ? "(未找到旧 marker)" : archiveSha).append("`\n");
        sb.append("- 旧版 payloadVersion：`")
                .append(payloadVersion == null || payloadVersion.length() == 0 ? "(unknown)" : payloadVersion)
                .append("`\n");
        sb.append("- 来源（旧运行环境内）：`/").append(SOURCE_REL).append("`\n");
        sb.append("- 手机持久化目录（PRoot 内可访问）：`").append(guestPath).append("/`\n");
        sb.append("- 普通文件数：").append(state.files.size())
                .append("，总字节数：").append(state.totalBytes).append("\n\n");
        sb.append("## 文件对应关系\n\n");
        sb.append("本目录的 `plugins/` 保留旧版 `/opt/pi-roam/plugins` 下的原始相对路径和文件内容。\n");
        sb.append("例如旧文件 `/opt/pi-roam/plugins/home/server.ts` 对应本目录的 `plugins/home/server.ts`。\n");
        sb.append("`backup.json` 是机器可读清单（每个文件大小和 SHA-256、保留/跳过的链接、跳过项）；\n");
        sb.append("`COMPLETE` 是备份完整标记（在原子改名之前最后写入）。\n\n");
        sb.append("## 重要说明\n\n");
        sb.append("- 本目录位于 `/root/roam-backups/pi-roam-plugins/`，不在 `/root/.pi/roam/plugins`，")
                .append("不会被 Pi Roam 当作插件自动加载。\n");
        sb.append("- **升级不会自动把备份覆盖回新版代码**；新版 `/opt/pi-roam/plugins` 保持新版内容。\n");
        sb.append("- 需要旧修改时请手动对比/复制需要的单个文件，例如：\n");
        sb.append("  `cp -a ").append(guestPath)
                .append("/plugins/home/<file> /opt/pi-roam/plugins/home/<file>`\n");
        sb.append("- 每次升级都会替换整个 `/opt/pi-roam`；长期自定义建议放入 `/root/pi-plugins/...` ")
                .append("用户插件，避免下次升级再次丢失内置源码修改。\n");
        sb.append("- 只原样保留指向 `/opt/pi-roam/plugins` 内部的相对符号链接；绝对/越界符号链接不会被跟随，")
                .append("也不会被复制；特殊文件不会复制。跳过项全部列在下方和 `backup.json`。\n");
        if (!state.skippedSymlinks.isEmpty() || !state.skippedSpecial.isEmpty()) {
            sb.append("\n## 本次未备份的链接/特殊文件\n\n");
            for (LinkEntry l : state.skippedSymlinks) {
                sb.append("- 链接 `").append(l.path).append("` -> `").append(l.target)
                        .append("`（越界或绝对链接，未跟随）\n");
            }
            for (String s : state.skippedSpecial) {
                sb.append("- 特殊文件 `").append(s).append("`（未复制）\n");
            }
        }
        return sb.toString();
    }

    private static void writeString(Path path, String text) throws IOException {
        FileOutputStream out = new FileOutputStream(path.toFile());
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } finally {
            try { out.close(); } catch (IOException ignored) {}
        }
    }

    private static String readText(Path path, int limit) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(path.toFile());
            byte[] buf = new byte[limit];
            int total = 0;
            while (total < limit) {
                int n = in.read(buf, total, limit - total);
                if (n <= 0) break;
                total += n;
            }
            return total > 0 ? new String(buf, 0, total, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) {}
        }
    }

    private static void movePath(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst);
        }
    }

    private static String isoNow() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date());
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    private static String cleanOneLine(String s, int max) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < max; i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') sb.append(' ');
            else if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    private static void deleteTreeNoFollow(Path p) {
        if (p == null) return;
        try {
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
            if (Files.isSymbolicLink(p) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(p);
                return;
            }
            File[] children = p.toFile().listFiles();
            if (children != null) {
                for (File child : children) deleteTreeNoFollow(child.toPath());
            }
            Files.deleteIfExists(p);
        } catch (IOException ignored) {}
    }
}
