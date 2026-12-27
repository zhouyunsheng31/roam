package app.roam.pocket;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pi-owned component updater for an already-installed Linux rootfs.
 *
 * Upgrade policy:
 * - never replace or re-extract the whole Linux rootfs when files/rootfs
 *   already exists; only the Pi-owned components are updated from the
 *   dedicated pi-components archive:
 *     /opt/pi-roam, /opt/pi-roam-cache, bundled dirs under
 *     /opt/roam-extras/plugins/<name>, /opt/roam-payload.json;
 * - everything else (/usr /bin /lib /etc /var /srv /home /tmp /opt/node,
 *   other /opt/* and user content inside /opt/roam-extras, plus /root which is
 *   the persistent home) is preserved untouched;
 * - before any file is overwritten, a changed-files-only backup is written to
 *   persistent home under /root/roam-backups/pi-components/<oldId>/: every old
 *   file this update overwrites or deletes, old bundled-extras plugin dirs and
 *   rollback metadata are copied; unchanged Pi base files (especially the ~32k
 *   node_modules tree) are never copied or hardlinked and stay live under
 *   /opt/pi-roam. User-modified built-in plugin sources remain fully backed up
 *   by the separate legacy plugin backup under roam-backups/pi-roam-plugins/;
 * - upgrades are journalled and idempotent: an interrupted apply is completed
 *   from the retained stage directory on the next start, a retry never repeats
 *   a complete backup, and a broken marker / incompatible base / failed update
 *   never falls back to replacing the old Linux environment.
 *
 * Pure Java (no Android imports) so host JVM tests exercise the same code.
 */
public final class PiComponentUpgrade {
    public static final String STATE_REL = ".roam/pi-layer.json";
    public static final String JOURNAL_REL = ".roam/pi-upgrade.json";
    public static final String ROOTFS_MARKER_REL = ".roam-pi.json";
    public static final String BACKUP_REL = "roam-backups/pi-components";
    public static final String GUEST_BACKUP_ROOT = "/root/roam-backups/pi-components";
    public static final String META_REL = "opt/roam-payload.json";
    public static final String EXTRAS_PREFIX = "opt/roam-extras/plugins/";

    private static final Pattern SHA_FIELD = Pattern.compile(
            "\"archiveSha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"");
    private static final Pattern VERSION_FIELD = Pattern.compile(
            "\"payloadVersion\"\\s*:\\s*\"([^\"]*)\"");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private PiComponentUpgrade() {}

    public static final class FileEntry {
        public final String path;
        public final long bytes;
        public final String sha256;

        public FileEntry(String path, long bytes, String sha256) {
            this.path = path;
            this.bytes = bytes;
            this.sha256 = sha256 == null ? "" : sha256.toLowerCase(Locale.US);
        }
    }

    /** Manifest-side update plan for the bundled Pi components. */
    public static final class Plan {
        public final String payloadVersion;
        public final String archiveSha256;
        public final String compatDistro;
        public final String compatNode;
        public final String compatProot;
        public final String compatPiRoam;
        public final List<FileEntry> files;
        public final List<String> removedPaths;

        public Plan(String payloadVersion, String archiveSha256,
                    String compatDistro, String compatNode, String compatProot, String compatPiRoam,
                    List<FileEntry> files, List<String> removedPaths) {
            this.payloadVersion = payloadVersion == null ? "" : payloadVersion;
            this.archiveSha256 = archiveSha256 == null ? "" : archiveSha256.toLowerCase(Locale.US);
            this.compatDistro = compatDistro == null ? "" : compatDistro;
            this.compatNode = compatNode == null ? "" : compatNode;
            this.compatProot = compatProot == null ? "" : compatProot;
            this.compatPiRoam = compatPiRoam == null ? "" : compatPiRoam;
            this.files = files == null ? new ArrayList<FileEntry>() : new ArrayList<FileEntry>(files);
            this.removedPaths = removedPaths == null ? new ArrayList<String>() : new ArrayList<String>(removedPaths);
        }
    }

    /** Test hook invoked around backup/apply steps; throwing simulates an interrupted upgrade. */
    public interface Hooks {
        void onPhase(String phase, int index, String path) throws IOException;
    }

    public static final Hooks NO_HOOKS = new Hooks() {
        @Override public void onPhase(String phase, int index, String path) {}
    };

    public static final class Result {
        public final boolean ok;
        public final boolean skipped;
        public final boolean updated;
        public final boolean recovered;
        public final boolean rolledBack;
        public final String errorCode;
        public final String detail;
        public final String backupId;
        public final File backupDir;

        private Result(boolean ok, boolean skipped, boolean updated, boolean recovered,
                       boolean rolledBack, String errorCode, String detail,
                       String backupId, File backupDir) {
            this.ok = ok;
            this.skipped = skipped;
            this.updated = updated;
            this.recovered = recovered;
            this.rolledBack = rolledBack;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.detail = detail == null ? "" : detail;
            this.backupId = backupId == null ? "" : backupId;
            this.backupDir = backupDir;
        }

        static Result ok(boolean skipped, boolean updated, boolean recovered, boolean rolledBack,
                         String backupId, File backupDir) {
            return new Result(true, skipped, updated, recovered, rolledBack, "", "", backupId, backupDir);
        }

        static Result fail(String code, String detail) {
            return new Result(false, false, false, false, false, code, detail, "", null);
        }
    }

    // ---------------------------------------------------------------- state helpers

    public static boolean hasExistingRootfs(File rootfsDir) {
        if (rootfsDir == null) return false;
        if (Files.isSymbolicLink(rootfsDir.toPath())) return true;
        if (!rootfsDir.exists()) return false;
        if (!rootfsDir.isDirectory()) return true;
        String[] children = rootfsDir.list();
        if (children != null && children.length > 0) return true;
        return new File(rootfsDir, ".roam-base.json").exists();
    }

    /** Guest-unwritable control directory beside files/rootfs and files/home. */
    public static File controlDir(File rootfsDir, File homeDir) {
        File parent = rootfsDir != null ? rootfsDir.getParentFile() : null;
        if (parent == null && homeDir != null) parent = homeDir.getParentFile();
        String rn = rootfsDir == null ? "rootfs" : rootfsDir.getName().replaceAll("[^A-Za-z0-9._-]", "_");
        String hn = homeDir == null ? "home" : homeDir.getName().replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(parent, ".roam-upgrade-" + rn + "-" + hn);
    }

    public static File journalFile(File rootfsDir, File homeDir) {
        return new File(controlDir(rootfsDir, homeDir), "pi-upgrade.json");
    }

    /** Authoritative Pi-layer state (not writable from PRoot; mirror stays under home/.roam). */
    public static File stateFile(File rootfsDir, File homeDir) {
        return new File(controlDir(rootfsDir, homeDir), "pi-layer.json");
    }

    private static File mirrorStateFile(File homeDir) {
        return new File(homeDir, STATE_REL);
    }

    public static boolean hasPendingJournal(File rootfsDir, File homeDir) {
        if (rootfsDir == null || homeDir == null) return false;
        File j = journalFile(rootfsDir, homeDir);
        return Files.isRegularFile(j.toPath(), LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(j.toPath());
    }

    public static boolean isCurrent(File rootfsDir, File homeDir, Plan plan) {
        if (rootfsDir == null || homeDir == null || plan == null || plan.archiveSha256.isEmpty()) return false;
        if (hasPendingJournal(rootfsDir, homeDir)) return false;
        String state = readTextRegularNoFollow(stateFile(rootfsDir, homeDir), 1024 * 1024);
        if (state == null || !plan.archiveSha256.equalsIgnoreCase(jsonString(state, "archiveSha256"))) return false;
        String marker = readTextRegularNoFollow(new File(rootfsDir, ROOTFS_MARKER_REL), 64 * 1024);
        if (marker == null || !plan.archiveSha256.equalsIgnoreCase(jsonString(marker, "archiveSha256"))) return false;
        String base = readTextRegularNoFollow(new File(rootfsDir, ".roam-base.json"), 64 * 1024);
        if (base == null || !plan.archiveSha256.equalsIgnoreCase(jsonString(base, "archiveSha256"))) return false;
        return new File(rootfsDir, "opt/node/bin/node").isFile()
                && new File(rootfsDir, "opt/pi-roam/package.json").isFile()
                && new File(rootfsDir, "opt/pi-roam/dist/pi-roam.js").isFile();
    }

    /** Read-only check used by the runtime constructor / status before any update runs. */
    public static boolean isCurrentOrFreshPending(File rootfsDir, File homeDir, Plan plan) {
        return isCurrent(rootfsDir, homeDir, plan);
    }

    /** Public read-only marker check for tests/diagnostics. */
    public static String currentStateArchiveSha(File rootfsDir, File homeDir) {
        String state = readTextRegularNoFollow(stateFile(rootfsDir, homeDir), 1024 * 1024);
        return state == null ? "" : jsonString(state, "archiveSha256");
    }

    /** Fresh full-payload extraction just finished: write rootfs + home markers without any backup. */
    public static Result markFreshInstall(File rootfsDir, File homeDir, Plan plan) {
        if (rootfsDir == null || homeDir == null || plan == null || plan.archiveSha256.isEmpty()) {
            return Result.fail("PI_STATE_INVALID", "Pi 组件状态参数缺失");
        }
        try {
            writeMarkers(rootfsDir, homeDir, plan, "fresh", "", "");
            return Result.ok(false, true, false, false, "", null);
        } catch (IOException e) {
            return Result.fail("PI_STATE_FAILED", "写入 Pi 组件安装标记失败");
        }
    }

    /**
     * Legacy 0.2.0 full-replace could be killed after rootfs → rootfs.old but before
     * rootfs.new → rootfs. Restore that old Linux environment instead of full-extracting
     * over it (B3). Never deletes rootfs.old / rootfs.new here.
     */
    public static Result recoverLegacyRootfsOld(File rootfsDir) {
        if (rootfsDir == null) return Result.fail("ROOTFS_RECOVERY_REQUIRED", "rootfs 路径缺失");
        File filesDir = rootfsDir.getParentFile();
        if (filesDir == null) return Result.fail("ROOTFS_RECOVERY_REQUIRED", "rootfs 父目录缺失");
        File old = new File(filesDir, "rootfs.old");
        if (!Files.exists(old.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return Result.ok(true, false, false, false, "", null);
        }
        if (hasExistingRootfs(rootfsDir)) {
            // Current rootfs already exists: preserve the leftover rootfs.old as-is.
            return Result.ok(true, false, false, false, "", null);
        }
        if (Files.isSymbolicLink(old.toPath()) || !Files.isDirectory(old.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return Result.fail("ROOTFS_RECOVERY_REQUIRED", "发现遗留 rootfs.old 但不是普通目录，已保留现场，不做全量替换");
        }
        boolean looksLinux = new File(old, "opt/node/bin/node").isFile()
                || new File(old, "usr/bin/env").exists()
                || new File(old, "bin/sh").exists();
        if (!looksLinux) {
            return Result.fail("ROOTFS_RECOVERY_REQUIRED", "发现遗留 rootfs.old 但无法确认是旧 Linux 环境，已保留现场，不做全量替换");
        }
        if (rootfsDir.exists() || Files.isSymbolicLink(rootfsDir.toPath())) {
            return Result.fail("ROOTFS_RECOVERY_REQUIRED", "恢复 rootfs.old 时目标 rootfs 已存在，已保留现场");
        }
        try {
            Files.move(old.toPath(), rootfsDir.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            try { Files.move(old.toPath(), rootfsDir.toPath()); }
            catch (Exception e2) {
                return Result.fail("ROOTFS_RECOVERY_REQUIRED", "恢复遗留 rootfs.old 失败，已保留现场与旧环境");
            }
        }
        return Result.ok(false, true, true, false, "rootfs.old", null);
    }

    /** Remove app-private orphan files/pi-stage-* directories after recovery/finalize. */
    public static void cleanupOrphanStages(File rootfsDir, File homeDir) {
        if (rootfsDir == null || homeDir == null) return;
        File filesDir = rootfsDir.getParentFile();
        if (filesDir == null || !filesDir.isDirectory()) return;
        File journal = journalFile(rootfsDir, homeDir);
        String activeStage = "";
        if (hasPendingJournal(rootfsDir, homeDir)) {
            try { activeStage = new File(jsonString(readTextRegularNoFollow(journal, 1024 * 1024), "stageDir")).getCanonicalPath(); }
            catch (Exception ignored) {}
        }
        File[] children = filesDir.listFiles();
        if (children == null) return;
        for (File c : children) {
            String name = c.getName();
            if (!name.startsWith("pi-stage-")) continue;
            if (!name.matches("pi-stage-[A-Za-z0-9._-]{1,96}")) continue;
            try {
                if (!activeStage.isEmpty() && c.getCanonicalPath().equals(activeStage)) continue;
                if (Files.isSymbolicLink(c.toPath())
                        || !Files.isDirectory(c.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(c.toPath());
                } else {
                    deleteTreeNoFollow(c);
                }
            } catch (IOException ignored) {}
        }
    }

    // ---------------------------------------------------------------- upgrade entry

    public static Result upgrade(File rootfsDir, File homeDir, File stageDir, Plan plan, Hooks hooks) {
        Hooks h = hooks == null ? NO_HOOKS : hooks;
        if (rootfsDir == null || homeDir == null || plan == null) {
            return Result.fail("PI_UPDATE_INVALID", "Pi 组件更新参数无效");
        }
        if (!hasExistingRootfs(rootfsDir)) {
            return Result.fail("PI_ROOTFS_MISSING", "现有 Linux 环境不存在");
        }
        boolean recovered = false;
        if (hasPendingJournal(rootfsDir, homeDir)) {
            Result rec = recoverInternal(rootfsDir, homeDir, h, false);
            if (!rec.ok) return rec;
            recovered = true;
            if (isCurrent(rootfsDir, homeDir, plan)) {
                return Result.ok(false, rec.updated, true, rec.rolledBack, rec.backupId, rec.backupDir);
            }
        }
        if (isCurrent(rootfsDir, homeDir, plan)) {
            return Result.ok(true, false, recovered, false, "", null);
        }
        if (!isValidStageDir(rootfsDir, stageDir)) {
            return Result.fail("PI_STAGE_INVALID", "缺少合法的 Pi 组件更新包暂存目录（files/pi-stage-*）");
        }

        String baseError = checkBaseAndPaths(rootfsDir, plan);
        if (baseError != null) {
            if (baseError.startsWith("PI_BASE_INCOMPATIBLE|")) {
                return Result.fail("PI_BASE_INCOMPATIBLE", baseError.substring("PI_BASE_INCOMPATIBLE|".length()));
            }
            if (baseError.startsWith("PI_COMPONENT_SYMLINK|")) {
                return Result.fail("PI_COMPONENT_SYMLINK", baseError.substring("PI_COMPONENT_SYMLINK|".length()));
            }
            if (baseError.startsWith("PI_COMPONENT_CONFLICT|")) {
                return Result.fail("PI_COMPONENT_CONFLICT", baseError.substring("PI_COMPONENT_CONFLICT|".length()));
            }
            return Result.fail("PI_BASE_INCOMPATIBLE", baseError);
        }
        String stageError = validateStage(stageDir, plan);
        if (stageError != null) {
            return Result.fail("PI_STAGE_INVALID", stageError);
        }

        // Legacy plugin backup path (in addition to the full Pi component backup).
        // Only when the old marker has a valid sha so its backup id is deterministic;
        // with a broken marker the full component backup below still preserves the old plugins.
        List<String> stale = computeStalePaths(rootfsDir, homeDir, plan);
        String staleErr = checkStalePaths(rootfsDir, stale);
        if (staleErr != null) {
            if (staleErr.startsWith("PI_COMPONENT_SYMLINK|")) {
                return Result.fail("PI_COMPONENT_SYMLINK", staleErr.substring("PI_COMPONENT_SYMLINK|".length()));
            }
            if (staleErr.startsWith("PI_COMPONENT_CONFLICT|")) {
                return Result.fail("PI_COMPONENT_CONFLICT", staleErr.substring("PI_COMPONENT_CONFLICT|".length()));
            }
            return Result.fail("PI_COMPONENT_SYMLINK", staleErr);
        }
        String oldMarkerText = readTextRegularNoFollow(new File(rootfsDir, ".roam-base.json"), 64 * 1024);
        if (oldMarkerText != null && SHA_FIELD.matcher(oldMarkerText).find()) {
            try {
                BuiltinPluginBackup.backupBeforeUpgrade(rootfsDir, homeDir);
            } catch (IOException e) {
                return Result.fail("PLUGIN_BACKUP_FAILED", "升级前备份旧版内置插件失败，旧运行环境已保留");
            }
        }

        String oldId = oldIdentity(rootfsDir, homeDir);
        String oldPayloadVersion = oldPayloadVersion(rootfsDir, homeDir);
        File backupDir;
        try {
            backupDir = ensureBackup(rootfsDir, homeDir, plan, oldId, oldPayloadVersion, stale, h);
        } catch (IOException e) {
            return Result.fail("PI_BACKUP_FAILED", "升级前备份旧版 Pi 目录失败，旧运行环境已保留: " + safeMsg(e));
        }

        try {
            h.onPhase("journal-write", 0, "");
            writeJournal(rootfsDir, homeDir, oldId, oldPayloadVersion, plan, stageDir, backupDir, stale);
        } catch (IOException e) {
            return Result.fail("PI_UPGRADE_FAILED", "写入升级日志失败，旧运行环境已保留");
        }

        List<String> applied = new ArrayList<String>();
        try {
            applyPlan(rootfsDir, stageDir, plan.files, stale, h, "apply-file", applied);
            writeMarkers(rootfsDir, homeDir, plan, oldId,
                    backupDir == null ? "" : BACKUP_REL + "/" + oldId, oldPayloadVersion);
            deleteTreeNoFollow(journalFile(rootfsDir, homeDir));
            cleanupOrphanStages(rootfsDir, homeDir);
            deleteTreeNoFollowSafeStage(rootfsDir, stageDir);
            return Result.ok(false, true, recovered, false, oldId, backupDir);
        } catch (Exception e) {
            boolean committed = journalCommitted(rootfsDir, plan.archiveSha256);
            if (committed) {
                try {
                    writeMarkers(rootfsDir, homeDir, plan, oldId,
                            backupDir == null ? "" : BACKUP_REL + "/" + oldId, oldPayloadVersion);
                    deleteTreeNoFollow(journalFile(rootfsDir, homeDir));
                    deleteTreeNoFollowSafeStage(rootfsDir, stageDir);
                    return Result.ok(false, true, true, false, oldId, backupDir);
                } catch (Exception e2) {
                    return Result.fail("PI_UPGRADE_FAILED", "更新已写入但最终状态保存失败，将在下次启动完成: " + safeMsg(e2));
                }
            }
            boolean rolled = rollbackTouched(rootfsDir, homeDir, backupDir, applied, stale, plan);
            if (rolled) {
                try { deleteTreeNoFollow(journalFile(rootfsDir, homeDir)); } catch (IOException ignored) {}
                return Result.fail("PI_UPGRADE_FAILED", "更新 Pi 组件失败，已回滚旧版本并保留原环境与备份: " + safeMsg(e));
            }
            return Result.fail("PI_UPGRADE_FAILED", "更新 Pi 组件失败，回滚未完成，已保留日志与备份，将在下次启动重试回滚: " + safeMsg(e));
        }
    }

    private static void deleteTreeNoFollowSafeStage(File rootfsDir, File stageDir) {
        if (stageDir == null) return;
        try {
            File filesDir = rootfsDir.getParentFile();
            if (filesDir == null) return;
            if (!stageDir.getParentFile().getCanonicalFile().equals(filesDir.getCanonicalFile())) return;
            if (!stageDir.getName().matches("pi-stage-[A-Za-z0-9._-]{1,96}")) return;
            if (Files.isSymbolicLink(stageDir.toPath())) {
                Files.deleteIfExists(stageDir.toPath());
                return;
            }
            deleteTreeNoFollow(stageDir);
        } catch (IOException ignored) {}
    }

    // ---------------------------------------------------------------- recovery

    public static Result recoverInterrupted(File rootfsDir, File homeDir, Hooks hooks) {
        return recoverInternal(rootfsDir, homeDir, hooks == null ? NO_HOOKS : hooks, true);
    }

    private static boolean journalCommitted(File rootfsDir, String newSha) {
        if (newSha == null || newSha.isEmpty()) return false;
        String marker = readTextRegularNoFollow(new File(rootfsDir, ".roam-base.json"), 64 * 1024);
        return marker != null && newSha.equalsIgnoreCase(jsonString(marker, "archiveSha256"));
    }

    private static boolean safeVersionText(String s) {
        if (s == null || s.length() > 256) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    /** Validate every journal field before any filesystem action (B4). */
    private static String validateJournalFields(File rootfsDir, File homeDir, String oldId,
                                                String newSha, String payloadVersion, String baseVersion,
                                                String stagePath, String backupPath,
                                                List<String> planPaths, List<String> stalePaths) {
        if (oldId == null || !oldId.matches("[A-Za-z0-9._-]{1,128}") || ".".equals(oldId) || "..".equals(oldId)) {
            return "bad oldId";
        }
        if (newSha == null || !newSha.matches("[0-9a-fA-F]{64}")) return "bad newArchiveSha256";
        if (!safeVersionText(payloadVersion) || !safeVersionText(baseVersion)) return "bad version text";
        File filesDir;
        try { filesDir = rootfsDir.getParentFile().getCanonicalFile(); }
        catch (IOException e) { return "bad filesDir"; }
        File stage = new File(stagePath == null ? "" : stagePath);
        String stageName = stage.getName();
        if (!stageName.matches("pi-stage-[A-Za-z0-9._-]{1,96}")) return "bad stageDir name";
        try {
            if (stage.getParentFile() == null
                    || !stage.getParentFile().getCanonicalFile().equals(filesDir)) return "stageDir outside filesDir";
        } catch (IOException e) { return "bad stageDir path"; }
        try {
            if (Files.exists(stage.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && (Files.isSymbolicLink(stage.toPath())
                        || !Files.isDirectory(stage.toPath(), LinkOption.NOFOLLOW_LINKS))) {
                return "stageDir is not a plain directory";
            }
        } catch (Exception e) { return "stageDir stat failed"; }
        File expectedBackup;
        try {
            File homeCanon = homeDir.getCanonicalFile();
            File rb = new File(homeCanon, "roam-backups");
            File pc = new File(rb, "pi-components");
            expectedBackup = new File(pc, oldId);
            for (File part : new File[]{rb, pc, expectedBackup}) {
                if (Files.isSymbolicLink(part.toPath())) return "backup path component is symlink";
            }
            File given = new File(backupPath == null ? "" : backupPath);
            if (!given.getCanonicalFile().equals(expectedBackup.getCanonicalFile())) return "backupDir outside expected backup root";
        } catch (IOException e) { return "bad backupDir path"; }
        if (planPaths == null || planPaths.isEmpty() || planPaths.size() > 20000) return "bad planFiles list";
        Set<String> seen = new HashSet<String>();
        for (String p : planPaths) {
            if (p == null || !validRelPath(p) || !isAllowedTarget(p)) return "unsafe plan file path";
            if (!seen.add(p)) return "duplicate plan file path";
        }
        if (stalePaths == null || stalePaths.size() > 20000) return "bad removePaths list";
        Set<String> staleSeen = new HashSet<String>();
        for (String p : stalePaths) {
            if (p == null || !validRelPath(p) || !isAllowedTarget(p)) return "unsafe remove path";
            if (!staleSeen.add(p)) return "duplicate remove path";
        }
        return null;
    }

    private static Result recoverInternal(File rootfsDir, File homeDir, Hooks h, boolean deleteStage) {
        if (rootfsDir == null || homeDir == null) return Result.fail("PI_RECOVERY_FAILED", "恢复参数无效");
        File control = controlDir(rootfsDir, homeDir);
        File journalFile = journalFile(rootfsDir, homeDir);
        if (!Files.exists(journalFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return Result.ok(true, false, false, false, "", null);
        }
        if (Files.isSymbolicLink(control.toPath()) || Files.isSymbolicLink(journalFile.toPath())
                || !Files.isRegularFile(journalFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return Result.fail("PI_RECOVERY_FAILED", "升级日志路径异常，已保留现场，未执行任何恢复动作");
        }
        String j = readTextRegularNoFollow(journalFile, 1024 * 1024);
        if (j == null) {
            return Result.fail("PI_RECOVERY_FAILED", "升级日志不可读，旧环境与备份已保留");
        }
        String oldId = jsonString(j, "oldId");
        String newSha = jsonString(j, "newArchiveSha256");
        String payloadVersion = jsonString(j, "payloadVersion");
        String baseVersion = jsonString(j, "basePayloadVersion");
        String stagePath = jsonString(j, "stageDir");
        String backupPath = jsonString(j, "backupDir");
        List<String> planPaths = jsonStringArray(j, "planFiles");
        List<String> stalePaths = jsonStringArray(j, "removePaths");
        String verr = validateJournalFields(rootfsDir, homeDir, oldId, newSha, payloadVersion, baseVersion,
                stagePath, backupPath, planPaths, stalePaths);
        if (verr != null) {
            return Result.fail("PI_RECOVERY_FAILED", "升级日志校验失败（" + verr + "），已保留现场，未执行任何恢复动作");
        }
        File stageDir = new File(stagePath);
        File backupDir = new File(backupPath);
        List<FileEntry> entries = new ArrayList<FileEntry>();
        for (String p : planPaths) entries.add(new FileEntry(p, 0, ""));
        Plan plan = new Plan(payloadVersion, newSha, "", "", "", "", entries, stalePaths);

        if (journalCommitted(rootfsDir, newSha)) {
            // Commit marker already points at the new payload: finish state/marker cleanup.
            try {
                writeMarkers(rootfsDir, homeDir, plan, oldId,
                        BACKUP_REL + "/" + oldId, baseVersion);
                deleteTreeNoFollow(journalFile);
                deleteTreeNoFollowSafeStage(rootfsDir, stageDir);
                cleanupOrphanStages(rootfsDir, homeDir);
                return Result.ok(false, true, true, false, oldId, backupDir);
            } catch (Exception e) {
                return Result.fail("PI_RECOVERY_FAILED", "完成已提交升级的收尾失败，旧环境仍可用: " + safeMsg(e));
            }
        }

        // Not committed: roll back EXACTLY the complete plan set persisted in the
        // validated journal (never a partial stage listing) from the complete backup.
        if (!Files.isDirectory(backupDir.toPath(), LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(backupDir.toPath())
                || !isCompleteBackup(backupDir.toPath(), oldId)) {
            return Result.fail("PI_RECOVERY_FAILED", "旧版 Pi 备份不完整，无法安全回滚；已保留现场与升级日志");
        }
        try {
            LinkedHashSet<String> rels = new LinkedHashSet<String>();
            rels.addAll(planPaths);
            rels.addAll(stalePaths);
            for (String rel : rels) restoreExactFromBackup(rootfsDir, backupDir, rel);
            restoreMarkerExact(rootfsDir, homeDir, backupDir, newSha);
            deleteTreeNoFollow(journalFile);
            if (deleteStage) deleteTreeNoFollowSafeStage(rootfsDir, stageDir);
            cleanupOrphanStages(rootfsDir, homeDir);
            return Result.ok(false, false, true, true, oldId, backupDir);
        } catch (Exception e) {
            return Result.fail("PI_RECOVERY_FAILED", "回滚旧版 Pi 组件失败，备份仍可手动找回: " + safeMsg(e));
        }
    }

    private static boolean rollbackTouched(File rootfsDir, File homeDir, File backupDir,
                                           List<String> applied, List<String> stale, Plan plan) {
        if (backupDir == null || !backupDir.isDirectory()) return false;
        try {
            for (int i = applied.size() - 1; i >= 0; i--) {
                restoreExactFromBackup(rootfsDir, backupDir, applied.get(i));
            }
            for (String rel : stale) {
                try { restoreExactFromBackup(rootfsDir, backupDir, rel); }
                catch (IOException unsafe) {
                    // Never touch a stale path whose parent became a symlink/non-dir;
                    // preflight already rejected such paths so nothing was deleted there.
                }
            }
            restoreMarkerExact(rootfsDir, homeDir, backupDir, plan.archiveSha256);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void ensureRootfsReal(File rootfsDir) throws IOException {
        if (rootfsDir == null || Files.isSymbolicLink(rootfsDir.toPath())
                || !Files.isDirectory(rootfsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("rootfs is symlink or not a directory");
        }
    }

    private static void removeTargetNoFollow(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(p)) {
            Files.delete(p); // removes the link itself, never its target
            return;
        }
        if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(p);
            return;
        }
        throw new IOException("refusing to remove directory/special path during rollback: " + p);
    }

    private static void copyFileAtomicNoFollow(File src, File target) throws IOException {
        if (src == null || !Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("restore source missing/not regular: " + src);
        }
        File parent = target.getParentFile();
        ensureDir(parent);
        File tmp = new File(parent, ".roam-restore-" + Long.toHexString(System.nanoTime()) + ".tmp");
        try {
            copyFile(src, tmp);
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try { Files.deleteIfExists(tmp.toPath()); } catch (IOException ignored) {}
        }
    }

    private static void ensureBackupReal(File backupDir) throws IOException {
        if (backupDir == null || Files.isSymbolicLink(backupDir.toPath())
                || !Files.isDirectory(backupDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("backup dir is symlink/missing");
        }
    }

    /** Restore one exact rootfs-relative file (or remove it when it did not exist in the backup). */
    private static void restoreExactFromBackup(File rootfsDir, File backupDir, String rel) throws IOException {
        if (!validRelPath(rel) || !isAllowedTarget(rel)) throw new IOException("unsafe restore path: " + rel);
        ensureRootfsReal(rootfsDir);
        ensureBackupReal(backupDir);
        ensureParentSafe(rootfsDir, rel);
        ensureParentSafe(backupDir, rel); // never read through a symlinked backup parent
        File b = new File(backupDir, rel);
        File t = new File(rootfsDir, rel);
        Path tp = t.toPath();
        if (Files.isSymbolicLink(b.toPath())) {
            removeTargetNoFollow(tp);
            ensureDir(t.getParentFile());
            Files.createSymbolicLink(tp, Files.readSymbolicLink(b.toPath()));
            return;
        }
        if (Files.isRegularFile(b.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            removeTargetNoFollow(tp);
            copyFileAtomicNoFollow(b, t);
            return;
        }
        // Did not exist in the old version: remove the file added by this upgrade.
        removeTargetNoFollow(tp);
        pruneEmptyParents(rootfsDir, rel);
    }

    private static void pruneEmptyParents(File rootfsDir, String rel) {
        String[] parts = rel.split("/");
        // Never remove component roots themselves (e.g. opt/pi-roam, opt/roam-extras/plugins/<name>).
        int minDepth = rel.startsWith("opt/roam-extras/plugins/") ? 3 : 2;
        for (int i = parts.length - 2; i >= minDepth; i--) {
            File dir = rootfsDir;
            for (int j = 0; j <= i; j++) dir = new File(dir, parts[j]);
            try {
                if (Files.isSymbolicLink(dir.toPath())
                        || !Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
                String[] left = dir.list();
                if (left == null || left.length > 0) return;
                Files.delete(dir.toPath());
            } catch (IOException e) {
                return;
            }
        }
    }

    private static void restoreMarkerExact(File rootfsDir, File homeDir, File backupDir, String newSha) throws IOException {
        restoreRootfsMarker(rootfsDir, backupDir, ".roam-base.json", newSha);
        restoreRootfsMarker(rootfsDir, backupDir, ROOTFS_MARKER_REL, newSha);
        restoreStateFiles(rootfsDir, homeDir, backupDir, newSha);
    }

    private static void restoreRootfsMarker(File rootfsDir, File backupDir, String rel, String newSha) throws IOException {
        ensureRootfsReal(rootfsDir);
        ensureBackupReal(backupDir);
        File b = new File(backupDir, rel);
        File t = new File(rootfsDir, rel);
        Path tp = t.toPath();
        if (Files.isRegularFile(b.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            copyFileAtomicNoFollow(b, t);
            return;
        }
        if (Files.isSymbolicLink(b.toPath())) throw new IOException("backup marker is a symlink: " + rel);
        if (!Files.exists(tp, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(tp)) {
            Files.delete(tp); // never follow/read marker symlink target
            return;
        }
        if (Files.isRegularFile(tp, LinkOption.NOFOLLOW_LINKS)) {
            String cur = readTextRegularNoFollow(t, 64 * 1024);
            if (cur != null && newSha.equalsIgnoreCase(jsonString(cur, "archiveSha256"))) {
                Files.delete(tp);
            }
        }
    }

    private static void restoreStateFiles(File rootfsDir, File homeDir, File backupDir, String newSha) throws IOException {
        ensureBackupReal(backupDir);
        ensureParentSafe(backupDir, "state/control-pi-layer.json");
        // Authoritative control state (guest-unwritable).
        File bControl = new File(backupDir, "state/control-pi-layer.json");
        File controlState = stateFile(rootfsDir, homeDir);
        if (Files.isRegularFile(bControl.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            File cd = controlState.getParentFile();
            if (Files.isSymbolicLink(cd.toPath())) throw new IOException("control dir is symlink");
            ensureDir(cd);
            copyFileAtomicNoFollow(bControl, controlState);
        } else {
            if (Files.isSymbolicLink(controlState.toPath())) Files.delete(controlState.toPath());
            else if (Files.isRegularFile(controlState.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                String cur = readTextRegularNoFollow(controlState, 1024 * 1024);
                if (cur != null && newSha.equalsIgnoreCase(jsonString(cur, "archiveSha256"))) {
                    Files.delete(controlState.toPath());
                }
            }
        }
        // Human-readable mirror under home/.roam (never follow symlinked parent/target).
        File bMirror = new File(backupDir, "state/pi-layer.json");
        File mirror = mirrorStateFile(homeDir);
        File roam = new File(homeDir, ".roam");
        if (Files.isSymbolicLink(roam.toPath())) throw new IOException("home/.roam is a symlink");
        if (Files.isRegularFile(bMirror.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            copyFileAtomicNoFollow(bMirror, mirror);
        } else if (Files.exists(mirror.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(mirror.toPath())) Files.delete(mirror.toPath());
            else if (Files.isRegularFile(mirror.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                String cur = readTextRegularNoFollow(mirror, 1024 * 1024);
                if (cur != null && newSha.equalsIgnoreCase(jsonString(cur, "archiveSha256"))) {
                    Files.delete(mirror.toPath());
                }
            }
        }
    }

    private static void ensureParentSafe(File rootfsDir, String rel) throws IOException {
        Path root = rootfsDir.toPath().toAbsolutePath().normalize();
        String[] parts = rel.split("/");
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (cur.length() > 0) cur.append('/');
            cur.append(parts[i]);
            Path p = root.resolve(cur.toString());
            if (Files.isSymbolicLink(p)) throw new IOException("symlink parent: " + cur);
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("non-directory parent: " + cur);
            }
        }
    }

    // ---------------------------------------------------------------- preflight

    private static String checkBaseAndPaths(File rootfsDir, Plan plan) {
        File node = new File(rootfsDir, "opt/node/bin/node");
        File env = new File(rootfsDir, "usr/bin/env");
        File sh = new File(rootfsDir, "bin/sh");
        File pkg = new File(rootfsDir, "opt/pi-roam/package.json");
        File entry = new File(rootfsDir, "opt/pi-roam/dist/pi-roam.js");
        if (!Files.isRegularFile(node.toPath(), LinkOption.NOFOLLOW_LINKS) || !env.exists() || !sh.exists()
                || !Files.isRegularFile(pkg.toPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(entry.toPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(new File(rootfsDir, "opt/pi-roam/dist/main.js").toPath(),
                        LinkOption.NOFOLLOW_LINKS)) {
            return "PI_BASE_INCOMPATIBLE|旧 Linux 环境缺少 Node/Pi 基础文件，已保留原环境，不做全量替换";
        }
        String oldPkgText = readTextRegularNoFollow(pkg, 128 * 1024);
        String oldPkgVer = oldPkgText == null ? "" : jsonString(oldPkgText, "version");
        if (!plan.compatPiRoam.isEmpty() && !plan.compatPiRoam.equals(oldPkgVer)) {
            return "PI_BASE_INCOMPATIBLE|旧 /opt/pi-roam 基础包版本不匹配（" + safeOneLine(oldPkgVer)
                    + " != " + plan.compatPiRoam + "），无法只做 Pi 组件覆盖，已保留原环境";
        }
        File meta = new File(rootfsDir, META_REL);
        if (!meta.isFile() || Files.isSymbolicLink(meta.toPath())) {
            return "PI_BASE_INCOMPATIBLE|旧 Linux 环境缺少 /opt/roam-payload.json，无法确认基础版本，已保留原环境";
        }
        String metaText = readTextRegularNoFollow(meta, 64 * 1024);
        if (metaText == null) {
            return "PI_BASE_INCOMPATIBLE|旧 Linux 环境元数据不可读，已保留原环境";
        }
        String distro = jsonString(metaText, "distro");
        String nodeVer = jsonString(metaText, "node");
        String proot = jsonString(metaText, "proot");
        String piVer = jsonString(metaText, "piRoam");
        if (!plan.compatDistro.isEmpty() && !plan.compatDistro.equals(distro)) {
            return "PI_BASE_INCOMPATIBLE|旧 Linux 环境发行版不匹配（" + safeOneLine(distro) + " != " + plan.compatDistro + "），已保留原环境";
        }
        if (!plan.compatNode.isEmpty() && !plan.compatNode.equals(nodeVer)) {
            return "PI_BASE_INCOMPATIBLE|旧 Linux 环境 Node 不匹配（" + safeOneLine(nodeVer) + " != " + plan.compatNode + "），已保留原环境";
        }
        if (!plan.compatProot.isEmpty() && !plan.compatProot.equals(proot)) {
            return "PI_BASE_INCOMPATIBLE|旧 Linux 环境 PRoot 不匹配，已保留原环境";
        }
        if (!plan.compatPiRoam.isEmpty() && !plan.compatPiRoam.equals(piVer)) {
            return "PI_BASE_INCOMPATIBLE|旧 Pi Roam 基础版本不匹配（" + safeOneLine(piVer) + " != " + plan.compatPiRoam + "），已保留原环境";
        }
        // Validate plan paths and target filesystem objects without touching anything.
        Set<String> seen = new HashSet<String>();
        List<FileEntry> entries = new ArrayList<FileEntry>();
        for (FileEntry f : plan.files) {
            if (f == null || !validRelPath(f.path) || !isAllowedTarget(f.path)) {
                return "PI_STAGE_INVALID|非法 Pi 组件路径: " + (f == null ? "null" : f.path);
            }
            if (!seen.add(f.path)) return "PI_STAGE_INVALID|重复 Pi 组件路径: " + f.path;
            entries.add(f);
        }
        for (String rem : plan.removedPaths) {
            if (rem == null || !validRelPath(rem) || !isAllowedTarget(rem) || seen.contains(rem)) {
                return "PI_STAGE_INVALID|非法移除路径: " + rem;
            }
        }
        String pathError = checkTargetPaths(rootfsDir, entries);
        if (pathError != null) return pathError;
        if (plan.files.isEmpty()) return "PI_STAGE_INVALID|Pi 组件更新清单为空";
        return null;
    }

    private static String checkTargetPaths(File rootfsDir, List<FileEntry> entries) {
        Path root = rootfsDir.toPath().toAbsolutePath().normalize();
        for (FileEntry f : entries) {
            String rel = f.path;
            // Reject any existing symlink component in the parent chain; the final
            // file itself may be a symlink (replaced atomically, never followed).
            String[] parts = rel.split("/");
            StringBuilder cur = new StringBuilder();
            for (int i = 0; i < parts.length - 1; i++) {
                if (cur.length() > 0) cur.append('/');
                cur.append(parts[i]);
                Path p = root.resolve(cur.toString());
                if (Files.isSymbolicLink(p)) {
                    return "PI_COMPONENT_SYMLINK|Pi 组件路径含符号链接，已停止更新并保留原环境: " + cur;
                }
                if (Files.exists(p, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    return "PI_COMPONENT_CONFLICT|Pi 组件父路径被文件占用: " + cur;
                }
            }
            Path target = root.resolve(rel);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    && Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                return "PI_COMPONENT_CONFLICT|Pi 组件目标被目录占用: " + rel;
            }
        }
        return null;
    }

    private static boolean isValidStageDir(File rootfsDir, File stageDir) {
        if (rootfsDir == null || stageDir == null) return false;
        if (!stageDir.getName().matches("pi-stage-[A-Za-z0-9._-]{1,96}")) return false;
        try {
            File filesDir = rootfsDir.getParentFile().getCanonicalFile();
            if (stageDir.getParentFile() == null
                    || !stageDir.getParentFile().getCanonicalFile().equals(filesDir)) return false;
            if (Files.isSymbolicLink(stageDir.toPath())) return false;
            return Files.isDirectory(stageDir.toPath(), LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            return false;
        }
    }

    private static String validateStage(File stageDir, Plan plan) {
        try {
            List<String> actual = new ArrayList<String>();
            List<String> bad = new ArrayList<String>();
            Files.walkFileTree(stageDir.toPath(), new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isSymbolicLink()) {
                        bad.add("symlink");
                        return FileVisitResult.CONTINUE;
                    }
                    if (!attrs.isRegularFile()) {
                        bad.add("special");
                        return FileVisitResult.CONTINUE;
                    }
                    String rel = stageDir.toPath().relativize(file).toString().replace(File.separatorChar, '/');
                    actual.add(rel);
                    return FileVisitResult.CONTINUE;
                }
            });
            if (!bad.isEmpty()) return "更新包含非普通文件";
            Collections.sort(actual);
            Set<String> expected = new LinkedHashSet<String>();
            for (FileEntry f : plan.files) expected.add(f.path);
            List<String> expectedSorted = new ArrayList<String>(expected);
            Collections.sort(expectedSorted);
            if (!actual.equals(expectedSorted)) {
                return "更新包文件清单与 manifest 不一致";
            }
            for (FileEntry f : plan.files) {
                File sf = new File(stageDir, f.path);
                if (!sf.isFile() || sf.length() != f.bytes) {
                    return "更新包文件大小不符: " + f.path;
                }
                if (!sha256File(sf).equalsIgnoreCase(f.sha256)) {
                    return "更新包文件哈希不符: " + f.path;
                }
            }
            return null;
        } catch (IOException e) {
            return "读取更新包失败: " + safeMsg(e);
        }
    }

    // ---------------------------------------------------------------- backup

    private static String oldIdentity(File rootfsDir, File homeDir) {
        String marker = readTextRegularNoFollow(new File(rootfsDir, ".roam-base.json"), 64 * 1024);
        if (marker != null) {
            Matcher m = SHA_FIELD.matcher(marker);
            if (m.find()) return m.group(1).toLowerCase(Locale.US);
        }
        File meta = new File(rootfsDir, META_REL);
        if (meta.isFile() && !Files.isSymbolicLink(meta.toPath())) {
            try {
                return "meta-" + sha256File(meta);
            } catch (IOException ignored) {}
        }
        String state = readTextRegularNoFollow(stateFile(rootfsDir, homeDir), 1024 * 1024);
        if (state != null) {
            String sha = jsonString(state, "archiveSha256");
            if (sha.matches("[0-9a-fA-F]{64}")) return sha.toLowerCase(Locale.US);
        }
        return "unknown";
    }

    private static String oldPayloadVersion(File rootfsDir, File homeDir) {
        String marker = readTextRegularNoFollow(new File(rootfsDir, ".roam-base.json"), 64 * 1024);
        if (marker != null) {
            Matcher m = VERSION_FIELD.matcher(marker);
            if (m.find()) return cleanOneLine(m.group(1));
        }
        String meta = readTextRegularNoFollow(new File(rootfsDir, META_REL), 64 * 1024);
        if (meta != null) return cleanOneLine(jsonString(meta, "payloadVersion"));
        String state = readTextRegularNoFollow(stateFile(rootfsDir, homeDir), 1024 * 1024);
        if (state != null) return cleanOneLine(jsonString(state, "payloadVersion"));
        return "";
    }

    private static final class SnapshotState {
        int files;
        long bytes;
        int copied;
        int symlinks;
        final List<String> symlinkEntries = new ArrayList<String>();
        final List<String> skippedSymlinks = new ArrayList<String>();
        final List<String> skippedSpecial = new ArrayList<String>();
        boolean piRoamPresent;
        boolean cachePresent;
        boolean metaPresent;
        boolean baseMarkerPresent;
        final List<String> extrasBundled = new ArrayList<String>();
    }

    /**
     * Backup only the Pi-owned files that this update will overwrite or delete
     * (plus the small state/marker metadata needed for rollback). Unchanged Pi
     * base files, especially the 32k-file node_modules tree, are never copied or
     * hardlinked here: they are not touched by apply and stay live in /opt/pi-roam.
     * This keeps rollback exact, preserves user-modified built-in plugins via the
     * separate legacy plugin backup, and avoids any dependence on hardlink support.
     */
    private static File ensureBackup(File rootfsDir, File homeDir, Plan plan, String oldId,
                                     String oldPayloadVersion, List<String> stalePaths,
                                     Hooks hooks) throws IOException {
        if (!oldId.matches("[A-Za-z0-9._-]{1,128}") || ".".equals(oldId) || "..".equals(oldId)) {
            throw new IOException("unsafe backup id");
        }
        Path home = homeDir.toPath().toAbsolutePath().normalize();
        Path backupRoot = home.resolve("roam-backups");
        Path root = backupRoot.resolve("pi-components");
        checkAncestors(backupRoot, root);
        Path finalDir = root.resolve(oldId);
        if (Files.isDirectory(finalDir, LinkOption.NOFOLLOW_LINKS) && isCompleteBackup(finalDir, oldId)) {
            return finalDir.toFile();
        }
        if (Files.exists(finalDir, LinkOption.NOFOLLOW_LINKS)) {
            ensureDir(backupRoot);
            ensureDir(root);
            Path quarantine = root.resolve("." + oldId + ".incomplete-" + System.currentTimeMillis());
            moveNoReplace(finalDir, quarantine);
        }
        ensureDir(backupRoot);
        ensureDir(root);
        Path staging = root.resolve("." + oldId + ".staging");
        deleteTreeNoFollow(staging.toFile());
        if (!Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)) ensureDir(staging);

        SnapshotState st = new SnapshotState();
        final int[] counter = {0};
        try {
            hooks.onPhase("backup-start", -1, "");
            File piRoam = new File(rootfsDir, "opt/pi-roam");
            if (Files.isSymbolicLink(piRoam.toPath())) {
                throw new IOException("refusing symlinked /opt/pi-roam");
            }
            st.piRoamPresent = piRoam.isDirectory();
            File cache = new File(rootfsDir, "opt/pi-roam-cache");
            if (Files.isSymbolicLink(cache.toPath())) {
                st.skippedSymlinks.add("opt/pi-roam-cache -> symlink");
            } else if (cache.isDirectory()) {
                st.cachePresent = true;
            }
            // Changed-files-only: every plan target + every stale path that exists,
            // plus the small old bundled-extras plugin directories (user content
            // under /opt/roam-extras outside those names is never snapshotted).
            LinkedHashSet<String> rels = new LinkedHashSet<String>();
            for (FileEntry f : plan.files) rels.add(f.path);
            if (stalePaths != null) rels.addAll(stalePaths);
            Set<String> extrasNames = new LinkedHashSet<String>(bundledExtrasOf(plan));
            extrasNames.addAll(previousBundledExtras(rootfsDir, homeDir));
            for (String name : extrasNames) {
                if (!safeFolderName(name)) continue;
                String relDir = "opt/roam-extras/plugins/" + name;
                File src = new File(rootfsDir, relDir);
                if (Files.isSymbolicLink(src.toPath())) {
                    st.skippedSymlinks.add(relDir + " -> symlink");
                    continue;
                }
                if (src.isDirectory()) {
                    st.extrasBundled.add(name);
                    collectTreeRels(src, relDir, rels);
                }
            }
            for (String rel : rels) {
                backupOnePath(rootfsDir, staging, rel, st, hooks, counter);
            }

            File meta = new File(rootfsDir, META_REL);
            if (Files.isRegularFile(meta.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                st.metaPresent = true;
                Path dst = staging.resolve(META_REL);
                if (!Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
                    ensureDir(staging.resolve("opt").toFile());
                    copyFile(meta, dst.toFile());
                }
            }
            File baseMarker = new File(rootfsDir, ".roam-base.json");
            if (Files.isRegularFile(baseMarker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                copyFile(baseMarker, staging.resolve(".roam-base.json").toFile());
                st.baseMarkerPresent = true;
            }
            File piMarker = new File(rootfsDir, ROOTFS_MARKER_REL);
            if (Files.isRegularFile(piMarker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                copyFile(piMarker, staging.resolve(ROOTFS_MARKER_REL).toFile());
            }
            File controlState = stateFile(rootfsDir, homeDir);
            if (Files.isRegularFile(controlState.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(controlState.toPath())) {
                ensureDir(staging.resolve("state").toFile());
                copyFile(controlState, staging.resolve("state/control-pi-layer.json").toFile());
            }
            File oldState = mirrorStateFile(homeDir);
            if (Files.isRegularFile(oldState.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(oldState.toPath())) {
                ensureDir(staging.resolve("state").toFile());
                copyFile(oldState, staging.resolve("state/pi-layer.json").toFile());
            }
            String createdAt = isoNow();
            String oldSha = oldId.startsWith("meta-") ? "" : oldId;
            writeText(staging.resolve("backup.json").toFile(), buildBackupJson(
                    oldId, oldSha, oldPayloadVersion, createdAt, st));
            writeText(staging.resolve("README.md").toFile(), buildBackupReadme(
                    oldId, oldSha, oldPayloadVersion, createdAt, st));
            writeText(staging.resolve("COMPLETE").toFile(), "complete=true\nid=" + oldId + "\n");
            hooks.onPhase("backup-commit", -1, "");
            if (Files.exists(finalDir, LinkOption.NOFOLLOW_LINKS)) {
                moveNoReplace(finalDir, root.resolve("." + oldId + ".incomplete-" + System.currentTimeMillis()));
            }
            moveNoReplace(staging, finalDir);
            return finalDir.toFile();
        } catch (IOException e) {
            deleteTreeNoFollow(staging.toFile());
            throw e;
        } catch (RuntimeException e) {
            deleteTreeNoFollow(staging.toFile());
            throw new IOException("backup snapshot failed: " + e.getMessage(), e);
        }
    }

    /** Collect every non-directory entry under a small bundled extras directory, never following links. */
    private static void collectTreeRels(File dir, String relDir, Set<String> rels) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) throw new IOException("cannot list " + relDir);
        Arrays.sort(children, (a, b) -> a.getName().compareTo(b.getName()));
        for (File child : children) {
            String rel = relDir + "/" + child.getName();
            if (!validRelPath(rel) || !isAllowedTarget(rel)) continue;
            if (Files.isSymbolicLink(child.toPath())) {
                rels.add(rel);
            } else if (Files.isDirectory(child.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                collectTreeRels(child, rel, rels);
            } else if (Files.exists(child.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                rels.add(rel);
            }
        }
    }

    private static void backupOnePath(File rootfsDir, Path staging, String rel,
                                      SnapshotState st, Hooks hooks, int[] counter) throws IOException {
        if (!validRelPath(rel) || !isAllowedTarget(rel)) {
            throw new IOException("unsafe backup path: " + rel);
        }
        ensureParentSafe(rootfsDir, rel);
        Path src = rootfsDir.toPath().toAbsolutePath().normalize().resolve(rel);
        if (!Files.exists(src, LinkOption.NOFOLLOW_LINKS)) {
            // File added by the new version: rollback removes it; nothing old to keep.
            return;
        }
        hooks.onPhase("backup-file", counter[0]++, rel);
        Path dst = staging.resolve(rel);
        if (Files.isSymbolicLink(src)) {
            Path target = Files.readSymbolicLink(src);
            ensureDir(dst.getParent().toFile());
            Files.createSymbolicLink(dst, target);
            st.symlinks++;
            st.symlinkEntries.add(rel + " -> " + target);
            return;
        }
        if (Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS)) {
            st.skippedSpecial.add(rel + " (directory)");
            return;
        }
        if (!Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS)) {
            st.skippedSpecial.add(rel + " (special)");
            return;
        }
        ensureDir(dst.getParent().toFile());
        copyFile(src.toFile(), dst.toFile());
        st.copied++;
        st.files++;
        st.bytes += Files.size(src);
    }

    private static boolean isCompleteBackup(Path dir, String id) {
        Path complete = dir.resolve("COMPLETE");
        Path readme = dir.resolve("README.md");
        Path manifest = dir.resolve("backup.json");
        if (!Files.isRegularFile(complete, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(readme, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) return false;
        String c = readText(complete.toFile(), 4096);
        return c != null && c.contains("complete=true") && c.contains("id=" + id);
    }

    private static String buildBackupJson(String id, String oldSha, String oldVer,
                                          String createdAt, SnapshotState st) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"schemaVersion\": 2,\n");
        sb.append("  \"complete\": true,\n");
        sb.append("  \"id\": ").append(JsonUtil.escape(id)).append(",\n");
        sb.append("  \"oldArchiveSha256\": ").append(JsonUtil.escape(oldSha)).append(",\n");
        sb.append("  \"oldPayloadVersion\": ").append(JsonUtil.escape(oldVer)).append(",\n");
        sb.append("  \"backupGuestPath\": ").append(JsonUtil.escape(GUEST_BACKUP_ROOT + "/" + id)).append(",\n");
        sb.append("  \"createdAt\": ").append(JsonUtil.escape(createdAt)).append(",\n");
        sb.append("  \"autoRestore\": false,\n");
        sb.append("  \"restorePolicy\": \"manual-only\",\n");
        sb.append("  \"backupStrategy\": \"changed-files-only\",\n");
        sb.append("  \"basePreservedNote\": \"node_modules and unchanged Pi base files are never copied or hardlinked; they stay live under /opt/pi-roam\",\n");
        sb.append("  \"components\": {\n");
        sb.append("    \"piRoamPresent\": ").append(st.piRoamPresent).append(",\n");
        sb.append("    \"piRoamCachePresent\": ").append(st.cachePresent).append(",\n");
        sb.append("    \"metaPresent\": ").append(st.metaPresent).append(",\n");
        sb.append("    \"baseMarkerPresent\": ").append(st.baseMarkerPresent).append(",\n");
        sb.append("    \"extrasBundled\": [");
        for (int i = 0; i < st.extrasBundled.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(JsonUtil.escape(st.extrasBundled.get(i)));
        }
        sb.append("],\n");
        sb.append("    \"files\": ").append(st.files).append(",\n");
        sb.append("    \"bytes\": ").append(st.bytes).append(",\n");
        sb.append("    \"copiedFiles\": ").append(st.copied).append(",\n");
        sb.append("    \"symlinksPreserved\": ").append(st.symlinks).append(",\n");
        sb.append("    \"symlinks\": [");
        for (int i = 0; i < st.symlinkEntries.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(JsonUtil.escape(st.symlinkEntries.get(i)));
        }
        sb.append("],\n");
        sb.append("    \"skippedSymlinks\": [");
        for (int i = 0; i < st.skippedSymlinks.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(JsonUtil.escape(st.skippedSymlinks.get(i)));
        }
        sb.append("],\n");
        sb.append("    \"skippedSpecial\": [");
        for (int i = 0; i < st.skippedSpecial.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(JsonUtil.escape(st.skippedSpecial.get(i)));
        }
        sb.append("]\n  }\n}\n");
        return sb.toString();
    }

    private static String buildBackupReadme(String id, String oldSha, String oldVer,
                                            String createdAt, SnapshotState st) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 旧版 Pi 自有组件备份\n\n");
        sb.append("- 备份 id：`").append(id).append("`\n");
        sb.append("- 旧 payload archiveSha256：`").append(oldSha).append("`\n");
        sb.append("- 旧 payloadVersion：`").append(oldVer).append("`\n");
        sb.append("- 备份时间（UTC）：").append(createdAt).append("\n");
        sb.append("- PRoot 内位置：`").append(GUEST_BACKUP_ROOT).append("/").append(id).append("`\n");
        sb.append("- 备份策略：只备份本次升级会覆盖或删除的 Pi 文件（以及回滚所需的元数据）；本次复制 ")
                .append(st.copied).append(" 个普通文件，").append(st.bytes)
                .append(" 字节，保留符号链接 ").append(st.symlinks).append(" 个。\n");
        sb.append("- 未变动的 `/opt/pi-roam` 基础文件与 `node_modules` **不复制、不硬链接**，仍保留在现役 `/opt/pi-roam` 中（升级不会触碰它们；不依赖手机文件系统是否支持硬链接）。\n\n");
        sb.append("## 包含内容\n\n");
        sb.append("- `opt/pi-roam/`：本次升级会替换或删除的旧 Pi 文件（内置插件源码、`dist/` 入口等）。\n");
        sb.append("- `opt/pi-roam-cache/`：本次升级清单涉及的旧预构建 facet 缓存文件（如存在）。\n");
        sb.append("- `opt/roam-extras/plugins/<内置插件>/`：本次升级会更新的旧自带插件文件。\n");
        sb.append("- `opt/roam-payload.json`、`.roam-base.json`、`.roam-pi.json`、`state/pi-layer.json`：升级前的元数据副本。\n");
        sb.append("- `backup.json`：机器可读清单与统计；`COMPLETE` 为完整标记。\n\n");
        sb.append("## 用户内容说明\n\n");
        sb.append("- `/opt/roam-extras` 里用户自己放的内容（其他插件、文件、链接）**不会**被升级删除或覆盖，也不在本次备份里复制；升级只更新本次清单里的内置插件文件。\n");
        sb.append("- `/usr` `/bin` `/lib` `/etc` `/var` `/srv` `/home` `/opt` 其他目录、`/opt/node` 及 `/root` 用户数据均不被本次升级触碰。\n");
        sb.append("- 用户改过的内置插件由旧内置插件备份另行完整保存在 `/root/roam-backups/pi-roam-plugins/").append(id).append("/`（含用户修改的 `plugins/` 源文件）。\n");
        sb.append("- `node_modules` 固定属于保留的基础环境，升级不会修改也不重建它。\n\n");
        sb.append("## 手动找回（不会自动恢复）\n\n");
        sb.append("本备份不会被自动恢复到新 rootfs，也不在自动加载的插件目录下。需要找回时可手动复制，例如在 PRoot 内：\n\n");
        sb.append("```sh\n");
        sb.append("# 先备份当前版本，再按需覆盖本次被替换的 Pi 文件\n");
        sb.append("cp -a /root/roam-backups/pi-components/").append(id).append("/opt/pi-roam/. /opt/pi-roam/\n");
        sb.append("cp -a /root/roam-backups/pi-components/").append(id).append("/opt/pi-roam-cache/. /opt/pi-roam-cache/\n");
        sb.append("cp -a /root/roam-backups/pi-components/").append(id).append("/opt/roam-extras/plugins/. /opt/roam-extras/plugins/\n");
        sb.append("cp -a /root/roam-backups/pi-roam-plugins/").append(id).append("/plugins/. /opt/pi-roam/plugins/\n");
        sb.append("```\n\n");
        if (!st.symlinkEntries.isEmpty()) {
            sb.append("以下符号链接按链接本身原样保留在备份中，未跟随、未复制其指向目标：\n\n");
            for (String s : st.symlinkEntries) sb.append("- `").append(s).append("`\n");
            sb.append("\n");
        }
        if (!st.skippedSymlinks.isEmpty()) {
            sb.append("以下符号链接位于未整体备份的用户内容区，仅在升级中保持不动（未跟随/复制）：\n\n");
            for (String s : st.skippedSymlinks) sb.append("- `").append(s).append("`\n");
            sb.append("\n");
        }
        if (!st.skippedSpecial.isEmpty()) {
            sb.append("以下特殊/目录条目未被复制：\n\n");
            for (String s : st.skippedSpecial) sb.append("- `").append(s).append("`\n");
            sb.append("\n");
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- apply

    private static List<String> computeStalePaths(File rootfsDir, File homeDir, Plan plan) {
        Set<String> newPaths = new HashSet<String>();
        for (FileEntry f : plan.files) newPaths.add(f.path);
        Set<String> stale = new LinkedHashSet<String>();
        for (String p : plan.removedPaths) {
            if (validRelPath(p) && isAllowedTarget(p) && !newPaths.contains(p)) stale.add(p);
        }
        // Only the guest-unwritable control state is trusted for previously installed files.
        String state = readTextRegularNoFollow(stateFile(rootfsDir, homeDir), 1024 * 1024);
        if (state != null) {
            for (String p : jsonStringArray(state, "ownedFiles")) {
                if (validRelPath(p) && isAllowedTarget(p) && !newPaths.contains(p)) stale.add(p);
            }
        }
        return new ArrayList<String>(stale);
    }

    private static String checkStalePaths(File rootfsDir, List<String> stale) {
        if (stale == null || stale.isEmpty()) return null;
        List<FileEntry> entries = new ArrayList<FileEntry>();
        for (String rel : stale) {
            if (!validRelPath(rel) || !isAllowedTarget(rel)) {
                return "PI_COMPONENT_CONFLICT|非法 stale 路径: " + rel;
            }
            entries.add(new FileEntry(rel, 0, ""));
        }
        return checkTargetPaths(rootfsDir, entries);
    }

    private static void applyPlan(File rootfsDir, File stageDir, List<FileEntry> entries,
                                  List<String> stale, Hooks hooks, String phase,
                                  List<String> applied) throws IOException {
        List<FileEntry> ordered = new ArrayList<FileEntry>(entries);
        Collections.sort(ordered, (a, b) -> a.path.compareTo(b.path));
        Path root = rootfsDir.toPath().toAbsolutePath().normalize();
        int idx = 0;
        for (FileEntry f : ordered) {
            hooks.onPhase(phase, idx++, f.path);
            Path target = root.resolve(f.path);
            Path parent = target.getParent();
            ensureParentNoSymlink(root, f.path);
            ensureDir(parent.toFile());
            File stageFile = new File(stageDir, f.path);
            Path tmp = parent.resolve(".roam-update-" + Long.toHexString(System.nanoTime()) + ".tmp");
            try {
                copyFile(stageFile, tmp.toFile());
                if (stageFile.canExecute()) tmp.toFile().setExecutable(true, true);
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                if (applied != null) applied.add(f.path);
            } finally {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
        for (String rel : stale) {
            if (!validRelPath(rel) || !isAllowedTarget(rel)) continue;
            ensureParentNoSymlink(root, rel);
        }
        for (String rel : stale) {
            if (!validRelPath(rel) || !isAllowedTarget(rel)) continue;
            Path target = root.resolve(rel);
            ensureParentNoSymlink(root, rel);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(target);
            }
        }
    }

    private static void ensureParentNoSymlink(Path root, String rel) throws IOException {
        String[] parts = rel.split("/");
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (cur.length() > 0) cur.append('/');
            cur.append(parts[i]);
            Path p = root.resolve(cur.toString());
            if (Files.isSymbolicLink(p)) throw new IOException("symlink parent: " + cur);
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("non-directory parent: " + cur);
            }
        }
    }

    private static void writeMarkers(File rootfsDir, File homeDir, Plan plan,
                                     String oldId, String backupRel, String baseVersionOverride) throws IOException {
        if (rootfsDir == null || homeDir == null || plan == null) throw new IOException("markers: null args");
        ensureRootfsReal(rootfsDir);
        File baseMarker = new File(rootfsDir, ".roam-base.json");
        String oldMarker = readTextRegularNoFollow(baseMarker, 64 * 1024);
        String updatedAt = isoNow();
        String extractedAt = jsonString(oldMarker, "extractedAt");
        if (extractedAt.isEmpty()) extractedAt = updatedAt;
        long extractedFiles = jsonLong(oldMarker, "files", (long) plan.files.size());
        String baseVer;
        if ("fresh".equals(oldId)) {
            baseVer = plan.payloadVersion;
        } else {
            baseVer = baseVersionOverride == null ? "" : baseVersionOverride;
            if (baseVer.isEmpty()) baseVer = jsonString(oldMarker, "basePayloadVersion");
            if (baseVer.isEmpty()) baseVer = jsonString(oldMarker, "payloadVersion");
            if (baseVer.isEmpty()) baseVer = oldPayloadVersionFromMeta(rootfsDir);
        }
        String mode = "fresh".equals(oldId) ? "fresh" : "app-overlay";

        StringBuilder pb = new StringBuilder();
        pb.append("{\n");
        JsonUtil.appendLongField(pb, true, "schema", 1);
        pb.append(",\n");
        JsonUtil.appendStringField(pb, false, "archiveSha256", plan.archiveSha256);
        pb.append(",\n");
        JsonUtil.appendStringField(pb, false, "payloadVersion", plan.payloadVersion);
        pb.append(",\n");
        JsonUtil.appendStringField(pb, false, "oldId", oldId == null ? "" : oldId);
        pb.append(",\n");
        JsonUtil.appendStringField(pb, false, "updatedAt", updatedAt);
        pb.append("\n}\n");
        writeTextAtomic(new File(rootfsDir, ROOTFS_MARKER_REL), pb.toString());

        StringBuilder rb = new StringBuilder();
        rb.append("{\n");
        JsonUtil.appendStringField(rb, true, "archiveSha256", plan.archiveSha256);
        rb.append(",\n");
        JsonUtil.appendStringField(rb, false, "payloadVersion", plan.payloadVersion);
        rb.append(",\n");
        JsonUtil.appendStringField(rb, false, "extractedAt", extractedAt);
        rb.append(",\n");
        rb.append("\"files\":").append(extractedFiles);
        rb.append(",\n");
        JsonUtil.appendStringField(rb, false, "upgradedAt", updatedAt);
        rb.append(",\n");
        JsonUtil.appendStringField(rb, false, "upgradeMode", mode);
        rb.append(",\n");
        JsonUtil.appendBoolField(rb, false, "basePreserved", true);
        rb.append(",\n");
        JsonUtil.appendStringField(rb, false, "basePayloadVersion", baseVer);
        rb.append("\n}\n");
        writeTextAtomic(baseMarker, rb.toString());

        List<String> owned = new ArrayList<String>();
        for (FileEntry f : plan.files) owned.add(f.path);
        Collections.sort(owned);
        List<String> bundled = new ArrayList<String>(bundledExtrasOf(plan));
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        JsonUtil.appendLongField(sb, true, "schema", 1);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "archiveSha256", plan.archiveSha256);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "payloadVersion", plan.payloadVersion);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "oldId", oldId == null ? "" : oldId);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "backupDir", backupRel == null ? "" : backupRel);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "updatedAt", updatedAt);
        sb.append(",\n\"ownedFiles\":[");
        for (int i = 0; i < owned.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(JsonUtil.escape(owned.get(i)));
        }
        sb.append("],\n\"bundledExtras\":[");
        for (int i = 0; i < bundled.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(JsonUtil.escape(bundled.get(i)));
        }
        sb.append("]\n}\n");
        String stateText = sb.toString();
        // Authoritative guest-unwritable control state.
        File controlState = stateFile(rootfsDir, homeDir);
        File control = controlState.getParentFile();
        if (Files.isSymbolicLink(control.toPath())) throw new IOException("control dir is symlink");
        ensureDir(control);
        writeTextAtomic(controlState, stateText);
        // Human-readable mirror under home/.roam; refuse symlinked parent/target path escape.
        File chatty = new File(homeDir, ".roam");
        if (Files.isSymbolicLink(chatty.toPath())) throw new IOException("home/.roam is a symlink");
        ensureDir(chatty);
        writeTextAtomic(mirrorStateFile(homeDir), stateText);
    }

    private static String oldPayloadVersionFromMeta(File rootfsDir) {
        String meta = readTextRegularNoFollow(new File(rootfsDir, META_REL), 64 * 1024);
        return meta == null ? "" : cleanOneLine(jsonString(meta, "payloadVersion"));
    }

    private static long jsonLong(String text, String key, long def) {
        if (text == null) return def;
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?[0-9]+)");
        Matcher m = p.matcher(text);
        if (!m.find()) return def;
        try { return Long.parseLong(m.group(1)); } catch (Exception e) { return def; }
    }

    private static void writeJournal(File rootfsDir, File homeDir, String oldId, String baseVersion,
                                     Plan plan, File stageDir, File backupDir, List<String> stale) throws IOException {
        File jf = journalFile(rootfsDir, homeDir);
        File cd = jf.getParentFile();
        if (Files.isSymbolicLink(cd.toPath())) throw new IOException("control dir is symlink");
        ensureDir(cd);
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        JsonUtil.appendLongField(sb, true, "schema", 1);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "phase", "apply");
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "txid", Long.toHexString(System.nanoTime()));
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "oldId", oldId);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "newArchiveSha256", plan.archiveSha256);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "payloadVersion", plan.payloadVersion);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "basePayloadVersion", baseVersion == null ? "" : baseVersion);
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "stageDir", stageDir.getCanonicalPath());
        sb.append(",\n");
        JsonUtil.appendStringField(sb, false, "backupDir", backupDir == null ? "" : backupDir.getCanonicalPath());
        sb.append(",\n\"planFiles\":[");
        List<String> planPaths = new ArrayList<String>();
        for (FileEntry f : plan.files) planPaths.add(f.path);
        Collections.sort(planPaths);
        for (int i = 0; i < planPaths.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(JsonUtil.escape(planPaths.get(i)));
        }
        sb.append("],\n\"removePaths\":[");
        for (int i = 0; i < stale.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(JsonUtil.escape(stale.get(i)));
        }
        sb.append("],\n");
        JsonUtil.appendStringField(sb, false, "createdAt", isoNow());
        sb.append("\n}\n");
        writeTextAtomic(jf, sb.toString());
    }

    // ---------------------------------------------------------------- rollback

    // ---------------------------------------------------------------- path / json helpers

    public static List<String> bundledExtrasOf(Plan plan) {
        Set<String> out = new LinkedHashSet<String>();
        if (plan == null) return new ArrayList<String>();
        for (FileEntry f : plan.files) {
            String name = extrasPluginName(f.path);
            if (name != null) out.add(name);
        }
        return new ArrayList<String>(out);
    }

    public static List<String> previousBundledExtras(File rootfsDir, File homeDir) {
        List<String> out = new ArrayList<String>();
        String state = readTextRegularNoFollow(stateFile(rootfsDir, homeDir), 1024 * 1024);
        if (state != null) {
            for (String n : jsonStringArray(state, "bundledExtras")) {
                if (safeFolderName(n) && !out.contains(n)) out.add(n);
            }
        }
        // Legacy shell marker: one bundled plugin folder name per line (e.g. 0.1.x roam.desktop).
        File roamDir = new File(homeDir, ".roam");
        File legacy = new File(roamDir, "extras-plugins.txt");
        if (!Files.isSymbolicLink(roamDir.toPath())
                && Files.isRegularFile(legacy.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            String txt = readTextRegularNoFollow(legacy, 64 * 1024);
            if (txt != null) {
                for (String line : txt.split("\\r?\\n")) {
                    String n = line == null ? "" : line.trim();
                    if (safeFolderName(n) && !out.contains(n)) out.add(n);
                }
            }
        }
        return out;
    }

    private static String extrasPluginName(String rel) {
        if (rel == null || !rel.startsWith(EXTRAS_PREFIX)) return null;
        String rest = rel.substring(EXTRAS_PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash <= 0) return null;
        String name = rest.substring(0, slash);
        return safeFolderName(name) ? name : null;
    }

    private static boolean safeFolderName(String name) {
        if (name == null) return false;
        if (name.isEmpty() || name.length() > 96 || ".".equals(name) || "..".equals(name)) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-')) return false;
        }
        return true;
    }

    private static boolean validRelPath(String p) {
        if (p == null || p.isEmpty() || p.startsWith("/") || p.endsWith("/")
                || p.indexOf('\\') >= 0 || p.indexOf('\0') >= 0) return false;
        String[] parts = p.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        }
        return true;
    }

    private static boolean isAllowedTarget(String rel) {
        if (META_REL.equals(rel)) return true;
        if (rel.startsWith("opt/pi-roam/") || rel.startsWith("opt/pi-roam-cache/")) return true;
        if (rel.startsWith(EXTRAS_PREFIX)) return extrasPluginName(rel) != null;
        return false;
    }

    private static List<String> listStageFiles(File stageDir) {
        List<String> rels = new ArrayList<String>();
        try {
            collectStageRels(stageDir, "", rels);
        } catch (IOException ignored) {}
        return rels;
    }

    private static void collectStageRels(File dir, String prefix, List<String> out) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, (a, b) -> a.getName().compareTo(b.getName()));
        for (File c : children) {
            String rel = prefix.isEmpty() ? c.getName() : prefix + "/" + c.getName();
            if (Files.isSymbolicLink(c.toPath())) throw new IOException("stage contains symlink");
            if (c.isDirectory()) collectStageRels(c, rel, out);
            else if (c.isFile()) out.add(rel);
            else throw new IOException("stage contains special file");
        }
    }

    private static void checkAncestors(Path... paths) throws IOException {
        for (Path p : paths) {
            if (Files.isSymbolicLink(p)) throw new IOException("refusing symlinked backup destination: " + p);
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("backup destination is not a directory: " + p);
            }
        }
    }

    private static void ensureDir(Path dir) throws IOException {
        if (dir != null) ensureDir(dir.toFile());
    }

    private static void ensureDir(File dir) throws IOException {
        if (dir == null) return;
        Path p = dir.toPath();
        if (Files.isSymbolicLink(p)) throw new IOException("refusing symlinked directory: " + p);
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) throw new IOException("not a directory: " + p);
        if (!dir.mkdirs() && !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("cannot create directory: " + p);
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        ensureDir(dst.getParentFile());
        InputStream in = new FileInputStream(src);
        OutputStream out = new FileOutputStream(dst);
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

    private static void moveNoReplace(Path src, Path dst) throws IOException {
        ensureDir(dst.getParent().toFile());
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst);
        }
    }

    private static void deleteTreeNoFollow(File f) throws IOException {
        if (f == null) return;
        Path p = f.toPath();
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(p) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(p);
            return;
        }
        Files.walkFileTree(p, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String readTextRegularNoFollow(File f, long max) {
        if (f == null) return null;
        try {
            Path p = f.toPath();
            if (Files.isSymbolicLink(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return null;
            long len = Files.size(p);
            if (len > max) return null;
            InputStream in = new FileInputStream(f);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(len, 65536));
                byte[] buf = new byte[8192];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > max) return null;
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            } finally { in.close(); }
        } catch (IOException e) {
            return null;
        }
    }

    private static String readText(File f, long max) {
        if (f == null || !f.isFile()) return null;
        try {
            long len = f.length();
            if (len > max) return null;
            InputStream in = new FileInputStream(f);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(len, 65536));
                byte[] buf = new byte[8192];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > max) return null;
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            } finally { in.close(); }
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeText(File f, String s) throws IOException {
        ensureDir(f.getParentFile());
        OutputStream out = new FileOutputStream(f, false);
        try {
            out.write(s.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } finally { out.close(); }
    }

    private static void writeTextAtomic(File target, String text) throws IOException {
        ensureDir(target.getParentFile());
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp-" + Long.toHexString(System.nanoTime()));
        try {
            writeText(tmp, text);
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try { Files.deleteIfExists(tmp.toPath()); } catch (IOException ignored) {}
        }
    }

    private static String sha256File(File f) throws IOException {
        MessageDigest md;
        try { md = MessageDigest.getInstance("SHA-256"); }
        catch (Exception e) { throw new IOException("SHA-256 unavailable"); }
        InputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally { in.close(); }
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder(64);
        for (byte b : d) {
            sb.append(HEX[(b >>> 4) & 0xF]);
            sb.append(HEX[b & 0xF]);
        }
        return sb.toString();
    }

    private static String jsonString(String text, String key) {
        if (text == null) return "";
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher m = p.matcher(text);
        if (!m.find()) return "";
        String s = m.group(1);
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case '"': out.append('"'); break;
                    case '\\': out.append('\\'); break;
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    default: out.append(n); break;
                }
            } else out.append(c);
        }
        return out.toString();
    }

    private static List<String> jsonStringArray(String text, String key) {
        List<String> out = new ArrayList<String>();
        if (text == null) return out;
        int k = text.indexOf("\"" + key + "\"");
        if (k < 0) return out;
        int start = text.indexOf('[', k);
        if (start < 0) return out;
        int i = start + 1;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == ']') break;
            if (c != '"') { i++; continue; }
            StringBuilder sb = new StringBuilder();
            i++;
            while (i < text.length()) {
                char ch = text.charAt(i++);
                if (ch == '"') break;
                if (ch == '\\' && i < text.length()) {
                    char n = text.charAt(i++);
                    switch (n) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        default: sb.append(n); break;
                    }
                } else sb.append(ch);
            }
            out.add(sb.toString());
        }
        return out;
    }

    private static String isoNow() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date());
    }

    private static String cleanOneLine(String s) {
        if (s == null) return "";
        String v = s.replaceAll("\\s+", " ").trim();
        return v.length() > 200 ? v.substring(0, 199) + "…" : v;
    }

    private static String safeOneLine(String s) {
        return cleanOneLine(s);
    }

    private static String safeMsg(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        if (m == null) m = t.getClass().getSimpleName();
        return cleanOneLine(m).replaceAll("https?://\\S+", "[url]");
    }
}
