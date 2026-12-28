package app.roam.pocket;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Owns the bundled Linux rootfs and the PRoot + Node + Pi Roam process.
 *
 * Real state only: payload/rootfs checks, the real PRoot process liveness and
 * an HTTP probe of 127.0.0.1:<port>. It also keeps the non-sensitive
 * ROAM_RUNTIME_FILE heartbeat (15s TTL, <=5s refresh) in sync.
 *
 * The owner sign-in URL is held transiently in memory for the local WebView
 * only. It is never written to a snapshot, the runtime file, a bridge reply
 * or any persistent log.
 */
public final class PocketRuntime {
    private static final String TAG = "PocketRuntime";
    private static final String ASSET_MANIFEST = "payload/manifest.json";
    private static final String ASSET_ARCHIVE = "payload/roam-linux-arm64.tar.gz";
    private static final String PROOT_LIB_NAME = "libproot.so";
    private static final String PROOT_LOADER_NAME = "libproot_loader.so";
    private static final String RUNTIME_REL = ".roam/runtime.json";
    private static final String RUNTIME_DEFAULT_REL = ".local/state/roam/runtime.json";
    private static final String GUEST_RUNTIME_FILE = "/root/.roam/runtime.json";
    private static final int PREFERRED_PORT = 8799;
    private static final int PORT_ATTEMPTS = 20;
    // Normal startup runs no extra PRoot/guest probes. Only after a failure
    // does a bounded diagnostic ladder run, with generous cold-device timeouts.
    private static final int STARTUP_TIMEOUT_MS = 300000;
    private static final int FIRST_STARTUP_TIMEOUT_MS = 600000;
    private static final String LAST_STARTUP_REL = ".roam/last-startup.json";
    private static final long PROOT_PROBE_TIMEOUT_MS = 15000;
    private static final long SH_PROBE_TIMEOUT_MS = 45000;
    private static final long NODE_PROBE_TIMEOUT_MS = 90000;
    private static final String APP_VERSION = "0.2.4";
    private static final String META_PREFS = "roam_runtime_meta";
    private static final String KEY_LAST_VERSION_CODE = "last_version_code";
    private static final Pattern OWNER_LINK = Pattern.compile(
            "(http://(?:127\\.0\\.0\\.1|localhost):(\\d+)/_pi-roam/sign-in/owner/#[A-Za-z0-9_\\-]+)");

    private static PocketRuntime instance;

    public interface Listener {
        void onStatus(StatusSnapshot snapshot);
    }

    public static synchronized PocketRuntime get(Context context) {
        if (instance == null) {
            instance = new PocketRuntime(context.getApplicationContext());
        }
        return instance;
    }

    private final Context context;
    private final File filesDir;
    private final File rootfsDir;
    private final File homeDir;
    private final File cacheTmpDir;
    private final File runtimeFilePrimary;
    private final File runtimeFileDefault;
    private final File lastStartupFile;
    private final String nativeLibDir;
    private final String prootLoaderPath;
    private final List<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    private final Object lock = new Object();
    private final ScheduledExecutorService heartbeatExecutor;
    private final java.util.concurrent.ExecutorService bgExecutor;

    private volatile StatusSnapshot current;
    private volatile Process process;
    private volatile long runToken = 0;
    private volatile boolean stopRequested = false;
    private volatile boolean bootingInFlight = false;
    private volatile boolean stopping = false;
    private volatile int port = 0;
    private volatile String ownerUrl = null; // transient memory only
    private volatile boolean ownerLinkUsed = false;
    private volatile List<String> capturedPreviousBundled = new ArrayList<String>();
    private volatile long failureDiagnosisToken = -1;
    private volatile boolean restartPending = false;

    // Monotonic startup checkpoints (System.nanoTime; same process clock as MainActivity).
    private final Object extractLock = new Object();
    final StartupLog startupLog = new StartupLog();
    private final long createdNanos = System.nanoTime();
    private volatile long launchStartNanos = -1L;
    private volatile long preflightEndNanos = -1L;
    private volatile long extractStartNanos = -1L;
    private volatile long extractEndNanos = -1L;
    private volatile long cleanupStartNanos = -1L;
    private volatile long cleanupEndNanos = -1L;
    private volatile long envStartNanos = -1L;
    private volatile long envEndNanos = -1L;
    private volatile long spawnStartNanos = -1L;
    private volatile long spawnEndNanos = -1L;
    private volatile long httpReadyNanos = -1L;
    private volatile long webShownNanos = -1L;
    private volatile long interactiveNanos = -1L;
    private volatile String startupKind = StartupTrace.KIND_UNKNOWN;
    private volatile boolean startupAppUpdated = false;
    private volatile boolean startupPayloadUpdated = false;
    private volatile boolean startupExtracted = false;
    private volatile long piExtractStartNanos = -1L;
    private volatile long piExtractEndNanos = -1L;
    private volatile long piBackupStartNanos = -1L;
    private volatile long piBackupEndNanos = -1L;
    private volatile long piApplyStartNanos = -1L;
    private volatile long piApplyEndNanos = -1L;
    private volatile long instantMs = -1L;
    private volatile long piHomeMs = -1L;
    private volatile long handoffMs = -1L;
    private volatile long codingInputMs = -1L;
    private volatile long codingSendMs = -1L;
    private volatile boolean useLink2Symlink = true;
    private volatile StartupTrace lastCompleteStartup = null;
    private volatile Thread cleanupThread = null;
    private boolean everStarted = false;

    private PocketRuntime(Context ctx) {
        this.context = ctx;
        this.filesDir = ctx.getFilesDir();
        this.rootfsDir = new File(filesDir, "rootfs");
        this.homeDir = new File(filesDir, "home");
        this.cacheTmpDir = new File(ctx.getCacheDir(), "proot-tmp");
        this.runtimeFilePrimary = new File(homeDir, RUNTIME_REL);
        this.runtimeFileDefault = new File(homeDir, RUNTIME_DEFAULT_REL);
        this.lastStartupFile = new File(homeDir, LAST_STARTUP_REL);
        String libDir = "";
        try {
            libDir = ctx.getApplicationInfo().nativeLibraryDir;
        } catch (Exception ignored) {}
        this.nativeLibDir = libDir == null ? "" : libDir;
        this.prootLoaderPath = this.nativeLibDir.length() == 0 ? ""
                : new File(this.nativeLibDir, PROOT_LOADER_NAME).getAbsolutePath();
        this.heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "roam-heartbeat");
            t.setDaemon(true);
            return t;
        });
        this.bgExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "roam-runtime");
            t.setDaemon(true);
            return t;
        });

        boolean prootOk = checkProotLib();
        boolean loaderOk = checkProotLoader();
        // Lightweight presence check only: full manifest/marker validation runs in start()
        // on the background runtime thread so the loading UI is not delayed on the main thread.
        boolean rootfsOk = rootfsFilesPresent();
        this.lastCompleteStartup = loadLastCompleteStartup();
        StatusSnapshot.Builder b = new StatusSnapshot.Builder();
        fillPlatform(b);
        fillPermissions(b);
        b.phase = StatusSnapshot.Phase.BOOTING;
        b.prootState = "stopped";
        b.detail = "准备中";
        b.rootfsPath = rootfsDir.getAbsolutePath();
        b.payloadReady = false;
        b.prootInstalled = prootOk;
        b.prootLoaderInstalled = loaderOk;
        b.rootfsReady = rootfsOk;
        b.updatedAtMs = System.currentTimeMillis();
        b.lastStartup = this.lastCompleteStartup;
        this.current = b.build();

        // Ensure the initial heartbeat file exists immediately, then every 5s
        // (contract TTL is 15s, so refresh must be <= 7.5s).
        writeRuntimeFiles(this.current);
        heartbeatExecutor.scheduleAtFixedRate(() -> {
            try {
                writeRuntimeFiles(current);
            } catch (Throwable ignored) {}
        }, 5, 5, TimeUnit.SECONDS);
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    private void resetStartupMarksLocked(long launchStart) {
        launchStartNanos = launchStart;
        preflightEndNanos = -1L;
        extractStartNanos = -1L;
        extractEndNanos = -1L;
        cleanupStartNanos = -1L;
        cleanupEndNanos = -1L;
        envStartNanos = -1L;
        envEndNanos = -1L;
        spawnStartNanos = -1L;
        spawnEndNanos = -1L;
        httpReadyNanos = -1L;
        webShownNanos = -1L;
        interactiveNanos = -1L;
        startupKind = StartupTrace.KIND_UNKNOWN;
        startupAppUpdated = false;
        startupPayloadUpdated = false;
        startupExtracted = false;
        piExtractStartNanos = -1L;
        piExtractEndNanos = -1L;
        piBackupStartNanos = -1L;
        piBackupEndNanos = -1L;
        piApplyStartNanos = -1L;
        piApplyEndNanos = -1L;
        instantMs = -1L;
        piHomeMs = -1L;
        handoffMs = -1L;
        codingInputMs = -1L;
        codingSendMs = -1L;
    }

    private static long segmentMs(long startNanos, long endNanos) {
        if (startNanos < 0 || endNanos < 0 || endNanos < startNanos) return -1L;
        return (endNanos - startNanos) / 1000000L;
    }

    private StartupTrace buildStartupTrace(long nowNanos) {
        StartupTrace.Builder b = new StartupTrace.Builder();
        b.kind = startupKind;
        b.appUpdated = startupAppUpdated;
        b.payloadUpdated = startupPayloadUpdated;
        b.extracted = startupExtracted;
        b.interactive = interactiveNanos > 0;
        if (launchStartNanos > 0) {
            long end = interactiveNanos > 0 ? interactiveNanos : nowNanos;
            b.totalMs = segmentMs(launchStartNanos, end);
            if (preflightEndNanos > 0) {
                b.preflightMs = segmentMs(launchStartNanos, preflightEndNanos);
            }
            if (extractStartNanos > 0) {
                long extractEnd = extractEndNanos > 0 ? extractEndNanos : nowNanos;
                b.extractMs = segmentMs(extractStartNanos, extractEnd);
            }
            if (cleanupStartNanos > 0 && cleanupEndNanos > 0) {
                b.cleanupMs = segmentMs(cleanupStartNanos, cleanupEndNanos);
            }
            if (envStartNanos > 0) {
                long envEnd = envEndNanos > 0 ? envEndNanos : nowNanos;
                b.envSyncMs = segmentMs(envStartNanos, envEnd);
            }
            if (spawnStartNanos > 0) {
                long spawnEnd = spawnEndNanos > 0 ? spawnEndNanos : nowNanos;
                b.spawnMs = segmentMs(spawnStartNanos, spawnEnd);
            }
            if (spawnEndNanos > 0 && httpReadyNanos > 0) {
                b.httpMs = segmentMs(spawnEndNanos, httpReadyNanos);
            }
            if (httpReadyNanos > 0 && webShownNanos > 0) {
                b.webMs = segmentMs(httpReadyNanos, webShownNanos);
            }
            if (webShownNanos > 0 && interactiveNanos > 0) {
                b.interactiveMs = segmentMs(webShownNanos, interactiveNanos);
            }
            if (piExtractStartNanos > 0 && piExtractEndNanos > 0) {
                b.piExtractMs = segmentMs(piExtractStartNanos, piExtractEndNanos);
            }
            if (piExtractEndNanos > 0 && piBackupEndNanos > 0) {
                b.piBackupMs = segmentMs(piExtractEndNanos, piBackupEndNanos);
            }
            if (piApplyStartNanos > 0 && piApplyEndNanos > 0) {
                b.piApplyMs = segmentMs(piApplyStartNanos, piApplyEndNanos);
            }
            b.instantMs = instantMs;
            b.piHomeMs = piHomeMs;
            b.handoffMs = handoffMs;
            b.codingInputMs = codingInputMs;
            b.codingSendMs = codingSendMs;
        }
        return b.build();
    }

    /** Activity onCreate with a live runtime and WebView: only the page is reattached/loaded. */
    void beginHotResume() {
        long now = System.nanoTime();
        synchronized (lock) {
            resetStartupMarksLocked(now);
            startupKind = StartupTrace.KIND_HOT_RESUME;
            httpReadyNanos = now;
        }
        mutate("hot-resume", b -> {});
    }

    /** Called by MainActivity when the WebView page has finished loading and is visible. */
    void noteWebShown() {
        long now = System.nanoTime();
        synchronized (lock) {
            if (webShownNanos < 0) webShownNanos = now;
        }
        mutate("web-shown", b -> {});
    }

    /** Called once the real desktop ready marker is observed in the loaded page. */
    void noteDesktopInteractive() {
        long now = System.nanoTime();
        boolean changed = false;
        boolean completed = false;
        synchronized (lock) {
            if (interactiveNanos < 0) {
                interactiveNanos = now;
                changed = true;
                if (!StartupTrace.KIND_HOT_RESUME.equals(startupKind)
                        && !StartupTrace.KIND_UNKNOWN.equals(startupKind)) {
                    lastCompleteStartup = buildStartupTrace(now);
                    completed = true;
                }
            }
        }
        if (completed) persistLastStartup(lastCompleteStartup);
        if (changed) mutate("web-interactive", b -> {});
    }

    /** Process start -> local instant desktop first interactive frame (measured by MainActivity). */
    void noteInstantReady(long processToInstantMs) {
        boolean changed = false;
        synchronized (lock) {
            if (processToInstantMs >= 0 && instantMs < 0) {
                instantMs = processToInstantMs;
                changed = true;
            }
        }
        if (changed) mutate("instant-ready", b -> {});
    }

    /** Process start -> real Pi Home rendered and state matching local (truly ready). */
    void notePiHomeReady(long processToPiHomeMs) {
        boolean changed = false;
        synchronized (lock) {
            if (processToPiHomeMs >= 0 && piHomeMs < 0) {
                piHomeMs = processToPiHomeMs;
                changed = true;
            }
        }
        if (changed) mutate("pi-home-ready", b -> {});
    }

    /** Process start -> real Pi Home actually shown (instant desktop hidden). */
    void noteHandoff(long processToHandoffMs) {
        boolean changed = false;
        synchronized (lock) {
            if (processToHandoffMs >= 0 && handoffMs < 0) {
                handoffMs = processToHandoffMs;
                changed = true;
            }
        }
        if (changed) mutate("handoff", b -> {});
    }

    /** Click programming -> real Pi Coding composer editable. */
    void noteCodingInput(long durationMs) {
        if (durationMs < 0) return;
        boolean changed = false;
        synchronized (lock) {
            if (codingInputMs != durationMs) {
                codingInputMs = durationMs;
                changed = true;
                if (lastCompleteStartup != null) {
                    StartupTrace.Builder b = new StartupTrace.Builder(lastCompleteStartup);
                    b.codingInputMs = durationMs;
                    lastCompleteStartup = b.build();
                }
            }
        }
        if (changed) {
            StartupTrace lc = lastCompleteStartup;
            if (lc != null) persistLastStartup(lc);
            mutate("coding-input", b -> {});
        }
    }

    /** Click programming -> real Pi Coding send-ready (composer + send + model ready). */
    void noteCodingSend(long durationMs) {
        if (durationMs < 0) return;
        boolean changed = false;
        synchronized (lock) {
            if (codingSendMs != durationMs) {
                codingSendMs = durationMs;
                changed = true;
                if (lastCompleteStartup != null) {
                    StartupTrace.Builder b = new StartupTrace.Builder(lastCompleteStartup);
                    b.codingSendMs = durationMs;
                    lastCompleteStartup = b.build();
                }
            }
        }
        if (changed) {
            StartupTrace lc = lastCompleteStartup;
            if (lc != null) persistLastStartup(lc);
            mutate("coding-send", b -> {});
        }
    }

    /** Frozen startup snapshot accessor for status/metrics consumers. */
    StartupTrace getLastCompleteStartup() { return lastCompleteStartup; }

    /** Current live startup trace snapshot (monotonic; no I/O). */
    StartupTrace snapshotStartupTrace() {
        synchronized (lock) { return buildStartupTrace(System.nanoTime()); }
    }

    String currentStartupKind() { return startupKind; }

    private StartupTrace loadLastCompleteStartup() {
        try {
            Path p = lastStartupFile.toPath();
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(p)) return null;
            String text = readSmallText(lastStartupFile);
            if (text == null || text.isEmpty()) return null;
            JSONObject o = new JSONObject(text);
            if (o.optInt("schema", -1) != 1) return null;
            if (!o.optBoolean("interactive", false)) return null;
            String kind = StartupTrace.safeKind(o.optString("kind", ""));
            if (StartupTrace.KIND_UNKNOWN.equals(kind) || StartupTrace.KIND_HOT_RESUME.equals(kind)) return null;
            StartupTrace.Builder b = new StartupTrace.Builder();
            b.kind = kind;
            b.appUpdated = o.optBoolean("appUpdated", false);
            b.payloadUpdated = o.optBoolean("payloadUpdated", false);
            b.extracted = o.optBoolean("extracted", false);
            b.interactive = true;
            b.totalMs = o.optLong("totalMs", StartupTrace.UNMEASURED);
            b.preflightMs = o.optLong("preflightMs", StartupTrace.UNMEASURED);
            b.extractMs = o.optLong("extractMs", StartupTrace.UNMEASURED);
            b.cleanupMs = o.optLong("cleanupMs", StartupTrace.UNMEASURED);
            b.envSyncMs = o.optLong("envSyncMs", StartupTrace.UNMEASURED);
            b.spawnMs = o.optLong("spawnMs", StartupTrace.UNMEASURED);
            b.httpMs = o.optLong("httpMs", StartupTrace.UNMEASURED);
            b.webMs = o.optLong("webMs", StartupTrace.UNMEASURED);
            b.interactiveMs = o.optLong("interactiveMs", StartupTrace.UNMEASURED);
            b.piExtractMs = o.optLong("piExtractMs", StartupTrace.UNMEASURED);
            b.piBackupMs = o.optLong("piBackupMs", StartupTrace.UNMEASURED);
            b.piApplyMs = o.optLong("piApplyMs", StartupTrace.UNMEASURED);
            b.instantMs = o.optLong("instantMs", StartupTrace.UNMEASURED);
            b.piHomeMs = o.optLong("piHomeMs", StartupTrace.UNMEASURED);
            b.handoffMs = o.optLong("handoffMs", StartupTrace.UNMEASURED);
            b.codingInputMs = o.optLong("codingInputMs", StartupTrace.UNMEASURED);
            b.codingSendMs = o.optLong("codingSendMs", StartupTrace.UNMEASURED);
            return b.build();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Persist the latest complete (non-hot-resume) startup trace; non-sensitive fields only. */
    private void persistLastStartup(StartupTrace t) {
        if (t == null) return;
        try {
            File parent = lastStartupFile.getParentFile();
            if (parent == null) return;
            if (Files.isSymbolicLink(parent.toPath())) return;
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory()) return;
            if (Files.isSymbolicLink(lastStartupFile.toPath())) return;
            String json = t.toPersistedJson(StatusSnapshot.iso(System.currentTimeMillis()), APP_VERSION);
            writeTextAtomic(lastStartupFile, json);
        } catch (Throwable ignored) {}
    }

    static boolean wasReadyBeforeUpdate(Context context) {
        // Read before get(): the constructor publishes a new BOOTING heartbeat.
        File home = new File(context.getFilesDir(), "home");
        File heartbeat = new File(home, RUNTIME_REL);
        if (!new File(context.getFilesDir(), "rootfs/opt/node/bin/node").isFile()
                || !java.nio.file.Files.isRegularFile(heartbeat.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
        return StatusSnapshot.hasLiveHeartbeat(readSmallText(heartbeat), System.currentTimeMillis());
    }

    private static String readSmallText(File file) {
        if (file == null || !file.isFile()) return null;
        try {
            FileInputStream in = new FileInputStream(file);
            try {
                byte[] buf = new byte[4096];
                int n = 0;
                while (n < buf.length) {
                    int r = in.read(buf, n, buf.length - n);
                    if (r < 0) break;
                    n += r;
                }
                return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
            } finally {
                try { in.close(); } catch (IOException ignored) {}
            }
        } catch (IOException e) {
            return null;
        }
    }


    public StatusSnapshot getStatus() {
        return current;
    }

    /** For the local WebView only. Never serialize or log this value. */
    String getOwnerUrlInternal() {
        return ownerLinkUsed ? null : ownerUrl;
    }

    /** Called after the one-time owner link has actually signed the WebView in. */
    void markOwnerLinkUsed() {
        ownerLinkUsed = true;
    }

    public int getPort() {
        return port;
    }

    private void fillPlatform(StatusSnapshot.Builder b) {
        b.platformApiLevel = Build.VERSION.SDK_INT;
        b.platformRelease = Build.VERSION.RELEASE;
        b.platformManufacturer = Build.MANUFACTURER;
        b.platformModel = Build.MODEL;
        b.appVersion = APP_VERSION;
        b.appVersionCode = readVersionCode();
        b.supportedAbis = new ArrayList<String>();
        try {
            if (Build.SUPPORTED_ABIS != null) {
                for (String abi : Build.SUPPORTED_ABIS) {
                    if (abi != null && abi.length() > 0 && abi.length() <= 32) {
                        b.supportedAbis.add(abi);
                    }
                }
            }
        } catch (Throwable ignored) {}
        b.rootfsPath = rootfsDir.getAbsolutePath();
    }

    private int readVersionCode() {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).versionCode;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void fillPermissions(StatusSnapshot.Builder b) {
        b.grantedPermissions = new ArrayList<String>();
        if (context.checkSelfPermission("android.permission.INTERNET") == PackageManager.PERMISSION_GRANTED) {
            b.grantedPermissions.add("internet");
        }
        if (context.checkSelfPermission("android.permission.ACCESS_NETWORK_STATE") == PackageManager.PERMISSION_GRANTED) {
            b.grantedPermissions.add("network_state");
        }
        if (context.checkSelfPermission("android.permission.FOREGROUND_SERVICE") == PackageManager.PERMISSION_GRANTED) {
            b.grantedPermissions.add("foreground_service");
        }
        b.deniedPermissions = new ArrayList<String>(Arrays.asList(
                "notifications", "sms", "location", "camera", "microphone", "storage"));
        b.boundaries = new ArrayList<String>(Arrays.asList(
                "命令只在 PRoot rootfs 内执行",
                "不直接访问 Android 系统界面",
                "不读取短信、定位、相机、麦克风或外部存储",
                "不把登录链接、令牌或原始日志写入状态文件"));
    }

    private boolean checkProotLoader() {
        if (prootLoaderPath == null || prootLoaderPath.length() == 0) return false;
        File loader = new File(prootLoaderPath);
        if (!loader.isFile() || loader.length() < 512) return false;
        return isElfAarch64(loader);
    }

    private boolean checkProotLib() {
        if (nativeLibDir == null || nativeLibDir.length() == 0) return false;
        File lib = new File(nativeLibDir, PROOT_LIB_NAME);
        if (!lib.isFile() || lib.length() < 4096) return false;
        return isElfAarch64(lib);
    }

    private static boolean isElfAarch64(File lib) {
        try {
            byte[] head = new byte[20];
            FileInputStream in = new FileInputStream(lib);
            try {
                int off = 0;
                while (off < head.length) {
                    int n = in.read(head, off, head.length - off);
                    if (n < 0) return false;
                    off += n;
                }
            } finally {
                in.close();
            }
            // ELF, 64-bit, little-endian, e_machine == EM_AARCH64 (183)
            return head[0] == 0x7F && head[1] == 'E' && head[2] == 'L' && head[3] == 'F'
                    && head[4] == 2 && head[5] == 1 && (head[18] & 0xFF) == 0xB7 && (head[19] & 0xFF) == 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static final class ManifestInfo {
        String archiveSha256 = "";
        long archiveBytes;
        long uncompressedTarBytes;
        long fileCount;
        String payloadVersion = "";
        String distro = "";
        String node = "";
        String piRoam = "";
        String proot = "";
        boolean hasPiUpdate = false;
        long piUpdateUncompressedBytes;
        final List<PiComponentUpgrade.FileEntry> piUpdateFiles = new ArrayList<PiComponentUpgrade.FileEntry>();
        final List<String> piUpdateRemoved = new ArrayList<String>();

        PiComponentUpgrade.Plan toPlan() {
            return new PiComponentUpgrade.Plan(payloadVersion, archiveSha256, distro, node,
                    proot, piRoam, piUpdateFiles, piUpdateRemoved);
        }
    }

    private ManifestInfo loadManifest() throws Exception {
        InputStream in = context.getAssets().open(ASSET_MANIFEST);
        try {
            // 0.2.2 manifests carry overlay source/final files, prewarm cache, hot-apply and base-cache ledgers (~0.2 MiB).
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(chunk)) > 0) {
                total += n;
                if (total > 2 * 1024 * 1024) throw new IOException("manifest too large");
                buf.write(chunk, 0, n);
            }
            if (total == 0) throw new IOException("empty manifest");
            String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            JSONObject o = new JSONObject(text);
            ManifestInfo m = new ManifestInfo();
            m.archiveSha256 = o.getString("archiveSha256");
            m.archiveBytes = o.optLong("archiveBytes");
            m.uncompressedTarBytes = o.optLong("uncompressedTarBytes");
            m.fileCount = o.optLong("fileCount");
            m.payloadVersion = o.optString("payloadVersion", "");
            m.distro = o.optString("distro", "");
            m.node = o.optString("node", "");
            m.piRoam = o.optString("piRoam", "");
            m.proot = o.optString("proot", "");
            JSONObject pu = o.optJSONObject("piUpdate");
            if (pu != null) {
                m.hasPiUpdate = true;
                m.piUpdateUncompressedBytes = pu.optLong("uncompressedBytes", 0);
                JSONArray files = pu.optJSONArray("files");
                if (files != null) {
                    for (int i = 0; i < files.length(); i++) {
                        JSONObject f = files.optJSONObject(i);
                        if (f != null) {
                            m.piUpdateFiles.add(new PiComponentUpgrade.FileEntry(
                                    f.optString("path", ""), f.optLong("bytes", -1),
                                    f.optString("sha256", "")));
                        }
                    }
                }
                JSONArray rem = pu.optJSONArray("removedPaths");
                if (rem != null) {
                    for (int i = 0; i < rem.length(); i++) {
                        String rp = rem.optString(i, "");
                        if (!rp.isEmpty()) m.piUpdateRemoved.add(rp);
                    }
                }
            }
            return m;
        } finally {
            in.close();
        }
    }

    private boolean rootfsFilesPresent() {
        return new File(rootfsDir, "opt/node/bin/node").isFile()
                && new File(rootfsDir, "opt/pi-roam/dist/pi-roam.js").isFile()
                && new File(rootfsDir, "usr/bin/env").exists()
                && new File(rootfsDir, "bin/sh").exists();
    }

    private boolean checkRootfsReady() {
        if (!rootfsFilesPresent()) return false;
        try {
            ManifestInfo m = loadManifest();
            return PiComponentUpgrade.isCurrentOrFreshPending(rootfsDir, homeDir, m.toPlan());
        } catch (Exception e) {
            return false;
        }
    }

    /** Start the payload extraction and Pi Roam server. Idempotent while active. */
    public void start() {
        long token;
        synchronized (lock) {
            if (stopping) return;
            StatusSnapshot s = current;
            if (bootingInFlight || (s != null && (s.phase == StatusSnapshot.Phase.BOOTING
                    || s.phase == StatusSnapshot.Phase.PROOT_STARTING
                    || s.phase == StatusSnapshot.Phase.READY) && (process != null && process.isAlive()
                    || s.phase == StatusSnapshot.Phase.BOOTING))) {
                // Already running or extracting.
                if (process != null && process.isAlive()) return;
                if (bootingInFlight) return;
            }
            if (process != null && process.isAlive()) return;
            token = ++runToken;
            stopRequested = false;
            bootingInFlight = true;
            long base = everStarted ? System.nanoTime() : createdNanos;
            everStarted = true;
            resetStartupMarksLocked(base);
        }
        ownerUrl = null;
        ownerLinkUsed = false;
        capturedPreviousBundled = new ArrayList<String>();
        failureDiagnosisToken = -1;
        mutate("start-requested", b -> {
            b.phase = StatusSnapshot.Phase.BOOTING;
            b.prootState = "stopped";
            b.errorCode = null;
            b.detail = "准备启动…";
            b.processAlive = false;
            b.httpReachable = false;
            b.httpStatus = 0;
            b.prootPid = 0;
            b.extractPercent = 0;
            b.startedAtMs = 0;
            b.ownerLinkCaptured = false;
            b.diagnostics = RuntimeDiagnostics.initial();
        });
        bgExecutor.execute(() -> runStart(token));
    }

    private void runStart(long token) {
        try {
            if (token != runToken) return;

            // Preflight 1: real device ABI.
            boolean arm64 = false;
            if (Build.SUPPORTED_ABIS != null) {
                for (String abi : Build.SUPPORTED_ABIS) {
                    if ("arm64-v8a".equals(abi)) { arm64 = true; break; }
                }
            }
            if (!arm64) {
                failStart(token, "UNSUPPORTED_ABI", "此安装包仅支持 arm64 设备");
                return;
            }

            // Preflight 2: native PRoot library extracted into nativeLibraryDir.
            if (!checkProotLib()) {
                failStart(token, "PROOT_LIB_MISSING", "找不到可执行的 PRoot 原生库");
                return;
            }
            mutate("proot-lib", b -> {
                b.prootInstalled = true;
                b.prootLoaderInstalled = checkProotLoader();
            });

            // Preflight 3: payload manifest.
            ManifestInfo manifest;
            try {
                manifest = loadManifest();
            } catch (Exception e) {
                failStart(token, "PAYLOAD_MANIFEST_MISSING", "安装包缺少 payload 清单");
                return;
            }

            cacheTmpDir.mkdirs();
            if (!cacheTmpDir.isDirectory()) {
                failStart(token, "CACHE_UNWRITABLE", "无法创建 PRoot 临时目录");
                return;
            }

            // Upgrade policy: once files/rootfs exists it is the user's
            // persistent Linux environment and is never replaced automatically.
            // Fresh installs extract the full payload once; existing installs
            // only update Pi-owned components from the small pi-components archive.
            boolean existingRootfs = PiComponentUpgrade.hasExistingRootfs(rootfsDir);
            if (!existingRootfs) {
                // B3: a legacy 0.2.0 full-replace crash can leave the only old Linux
                // environment in files/rootfs.old with files/rootfs missing. Restore it
                // instead of fresh-extracting over/deleting it; never delete user data.
                PiComponentUpgrade.Result legacyOld = PiComponentUpgrade.recoverLegacyRootfsOld(rootfsDir);
                if (!legacyOld.ok) {
                    failStart(token, legacyOld.errorCode.isEmpty() ? "ROOTFS_RECOVERY_REQUIRED" : legacyOld.errorCode,
                            legacyOld.detail.isEmpty() ? "发现遗留 rootfs.old，已保留现场" : legacyOld.detail);
                    return;
                }
                if (legacyOld.updated) existingRootfs = true;
            }
            if (existingRootfs) chooseLinkPolicyForExisting();
            PiComponentUpgrade.Plan piPlan = manifest.toPlan();
            boolean piCurrent = false;
            if (existingRootfs) {
                PiComponentUpgrade.Result rec = PiComponentUpgrade.recoverInterrupted(rootfsDir, homeDir, null);
                if (!rec.ok) {
                    failStart(token, "PI_RECOVERY_FAILED", rec.detail.isEmpty()
                            ? "上次 Pi 组件升级回滚失败，旧环境与备份已保留" : rec.detail);
                    return;
                }
                PiComponentUpgrade.cleanupOrphanStages(rootfsDir, homeDir);
                if (!manifest.hasPiUpdate || piPlan.archiveSha256.isEmpty() || piPlan.files.isEmpty()) {
                    failStart(token, "PI_UPDATE_MISSING", "安装包缺少 Pi 组件更新清单，已保留现有 Linux 环境");
                    return;
                }
                piCurrent = PiComponentUpgrade.isCurrentOrFreshPending(rootfsDir, homeDir, piPlan);
                if (!piCurrent && !rootfsFilesPresent()) {
                    failStart(token, "PI_BASE_INCOMPATIBLE", "现有 Linux 环境缺少基础文件，已保留原环境，不做全量替换");
                    return;
                }
            }
            int currentVersionCode = readVersionCode();
            int previousVersionCode = 0;
            try {
                previousVersionCode = context.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
                        .getInt(KEY_LAST_VERSION_CODE, 0);
            } catch (Throwable ignored) {}
            boolean packageUpdateHistory = false;
            try {
                PackageInfo pi = context.getPackageManager()
                        .getPackageInfo(context.getPackageName(), 0);
                packageUpdateHistory = pi != null
                        && pi.lastUpdateTime > pi.firstInstallTime + 1000L;
            } catch (Throwable ignored) {}
            boolean appUpdated = previousVersionCode > 0
                    ? previousVersionCode != currentVersionCode
                    : packageUpdateHistory;
            boolean priorMarker = new File(rootfsDir, ".roam-base.json").isFile();
            boolean priorHomeState = new File(homeDir, ".pi").isDirectory()
                    || new File(homeDir, ".roam/extras-id").isFile()
                    || previousVersionCode > 0;
            boolean rootfsReusable = existingRootfs && piCurrent;
            String kind = StartupTrace.classify(rootfsReusable, priorMarker || existingRootfs, priorHomeState, appUpdated);
            boolean payloadUpdated = existingRootfs && !piCurrent;
            synchronized (lock) {
                startupKind = kind;
                startupAppUpdated = appUpdated;
                startupPayloadUpdated = payloadUpdated;
                preflightEndNanos = System.nanoTime();
            }
            try {
                context.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
                        .edit().putInt(KEY_LAST_VERSION_CODE, currentVersionCode).apply();
            } catch (Throwable ignored) {}
            final boolean piCurrentForUi = piCurrent;
            final boolean existingRootfsForUi = existingRootfs;
            mutate("rootfs-check", b -> {
                b.payloadReady = rootfsReusable;
                b.rootfsReady = rootfsReusable;
                if (!existingRootfsForUi) b.detail = "正在准备 Roam 的运行环境…";
                else if (!piCurrentForUi) b.detail = "正在更新 Pi 组件…";
            });

            if (!existingRootfs) {
                if (!extractPayload(token, manifest)) return;
                if (!piPlan.archiveSha256.isEmpty()) {
                    PiComponentUpgrade.Result fresh = PiComponentUpgrade.markFreshInstall(rootfsDir, homeDir, piPlan);
                    if (!fresh.ok) {
                        failStart(token, "PI_STATE_FAILED", "写入 Pi 组件安装标记失败");
                        return;
                    }
                }
                PiComponentUpgrade.cleanupOrphanStages(rootfsDir, homeDir);
                chooseLinkPolicyForFresh();
            } else if (!piCurrent) {
                if (!updatePiComponents(token, manifest, piPlan)) return;
            } else {
                mutate("rootfs-ready", b -> {
                    b.payloadReady = true;
                    b.rootfsReady = true;
                });
                spawnStaleRootfsCleanup(token);
            }

            if (token != runToken) return;

            // Prepare persistent home, extras and DNS.
            synchronized (lock) {
                envStartNanos = System.nanoTime();
                envEndNanos = -1L;
            }
            File homeRoam = new File(homeDir, ".roam");
            if (!homeRoam.mkdirs() && !homeRoam.isDirectory()) {
                failStart(token, "HOME_UNWRITABLE", "无法创建应用数据目录");
                return;
            }
            // PRoot glue creates missing guest mount points, but keeping
            // /dev/pts present avoids relying on that behavior.
            new File(rootfsDir, "dev/pts").mkdirs();
            seedHome(token, manifest);
            writeResolvConf();
            synchronized (lock) {
                envEndNanos = System.nanoTime();
            }

            if (token != runToken) return;

            int chosenPort = findFreePort();
            if (chosenPort <= 0) {
                failStart(token, "NO_LOCAL_PORT", "找不到可用的本机端口");
                return;
            }
            port = chosenPort;
            cacheTmpDir.mkdirs();
            if (!cacheTmpDir.isDirectory()) {
                failStart(token, "CACHE_UNWRITABLE", "无法创建 PRoot 临时目录");
                return;
            }

            String indexName = StartupIndex.name();
            List<String> cmd = buildCommand(chosenPort, useLink2Symlink, indexName);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(filesDir);
            pb.redirectErrorStream(true);
            applyProotEnv(pb.environment());

            if (token != runToken) return;
            mutate("launching", b -> {
                b.phase = StatusSnapshot.Phase.PROOT_STARTING;
                b.prootState = "starting";
                b.errorCode = null;
                b.detail = "正在启动 Roam…";
                b.startedAtMs = System.currentTimeMillis();
                b.port = chosenPort;
                b.diagnostics = b.diagnostics.withRunning(RuntimeDiagnostics.STAGE_PI);
            });

            Process p;
            synchronized (lock) {
                spawnStartNanos = System.nanoTime();
                spawnEndNanos = -1L;
            }
            try {
                p = pb.start();
                synchronized (lock) {
                    spawnEndNanos = System.nanoTime();
                }
            } catch (IOException e) {
                synchronized (lock) {
                    spawnEndNanos = System.nanoTime();
                }
                mutate("pi-start-failed", b -> b.diagnostics = b.diagnostics.with(
                        RuntimeDiagnostics.STAGE_PI,
                        RuntimeDiagnostics.StageResult.failed(RuntimeDiagnostics.STAGE_PI, -1, 0)));
                failStart(token, "START_PROCESS_FAILED", "无法启动本地服务（" + e.getClass().getSimpleName() + "）");
                return;
            }
            synchronized (lock) {
                if (token != runToken) {
                    try { p.destroyForcibly(); } catch (Exception ignored) {}
                    return;
                }
                process = p;
                bootingInFlight = false;
            }
            int pid = processPid(p);
            mutate("process-started", b -> {
                b.phase = StatusSnapshot.Phase.PROOT_STARTING;
                b.prootState = "running";
                b.processAlive = true;
                b.prootPid = pid;
                b.port = chosenPort;
                b.detail = "正在等待 Roam 就绪…";
            });

            StartupIndex.start(rootfsDir, homeDir, indexName, p);
            Thread outThread = new Thread(() -> readOutput(p, token), "roam-output");
            outThread.setDaemon(true);
            outThread.start();
            Thread monThread = new Thread(() -> monitorProcess(p, token), "roam-monitor");
            monThread.setDaemon(true);
            monThread.start();
        } catch (Throwable t) {
            if (token == runToken) {
                failStart(token, "INTERNAL_START_ERROR", "启动过程出错");
            }
        }
    }

    private void failStart(long token, String code, String detail) {
        synchronized (lock) {
            if (token != runToken) return;
            bootingInFlight = false;
            process = null;
        }
        mutate("failed", b -> {
            b.phase = StatusSnapshot.Phase.ERROR;
            b.prootState = "error";
            b.errorCode = code;
            b.detail = detail;
            b.processAlive = false;
            b.httpReachable = false;
            b.httpStatus = 0;
            b.prootPid = 0;
            b.diagnostics = b.diagnostics.abortRunning();
        });
        if (token == runToken && checkProotLib() && rootfsFilesPresent()) {
            scheduleFailureDiagnosis(token);
        }
    }

    private Map<String, String> probeEnv() {
        return applyProotEnv(new HashMap<String, String>());
    }

    private Map<String, String> applyProotEnv(Map<String, String> env) {
        env.remove("PROOT_NO_SECCOMP");
        env.put("PROOT_TMP_DIR", cacheTmpDir.getAbsolutePath());
        env.put("HOME", homeDir.getAbsolutePath());
        env.put("TMPDIR", cacheTmpDir.getAbsolutePath());
        env.put("LD_LIBRARY_PATH", "");
        if (checkProotLoader()) {
            env.put("PROOT_LOADER", prootLoaderPath);
        }
        return env;
    }

    private File link2SymlinkMarker() {
        return new File(PiComponentUpgrade.controlDir(rootfsDir, homeDir),
                Link2SymlinkPolicy.MARKER_NAME);
    }

    /**
     * Existing environments always keep --link2symlink unless they were freshly
     * created by this build with the marker "off" and native hardlinks still work.
     * Pre-0.2.2 environments may contain emulated hardlinks from link2symlink,
     * so they never change mode implicitly.
     */
    private void chooseLinkPolicyForExisting() {
        String mode = null;
        try { mode = readText(link2SymlinkMarker()); } catch (Throwable ignored) {}
        boolean nativeOk = false;
        try {
            if (mode != null && "off".equals(mode.trim())) {
                nativeOk = HardlinkProbe.supportsHardlinks(filesDir);
            }
        } catch (Throwable ignored) {}
        useLink2Symlink = Link2SymlinkPolicy.useLink2Symlink(true, mode, nativeOk);
    }

    /** Brand-new environment: use real hardlinks when the app filesystem supports them. */
    private void chooseLinkPolicyForFresh() {
        boolean nativeOk = HardlinkProbe.supportsHardlinks(filesDir);
        useLink2Symlink = Link2SymlinkPolicy.useLink2Symlink(false, null, nativeOk);
        try {
            File marker = link2SymlinkMarker();
            File dir = marker.getParentFile();
            if (dir == null || Files.isSymbolicLink(dir.toPath())) return;
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) return;
            writeTextAtomic(marker, Link2SymlinkPolicy.markerText(useLink2Symlink));
        } catch (Throwable ignored) {}
    }

    /**
     * Failure-only bounded diagnostics: classify a failed start into native
     * PRoot, guest /bin/sh, guest Node or the Pi Roam process. These probes
     * never run on the normal startup path; their output is discarded and they
     * never overwrite the original failure code/detail.
     */
    private void scheduleFailureDiagnosis(final long token) {
        if (token != runToken) return;
        synchronized (lock) {
            if (failureDiagnosisToken == token) return;
            failureDiagnosisToken = token;
        }
        try {
            bgExecutor.execute(() -> runFailureDiagnosis(token));
        } catch (Throwable ignored) {}
    }

    private void runFailureDiagnosis(long token) {
        if (token != runToken || !checkProotLib()) return;
        if (!runDiagnosticProbe(token, RuntimeDiagnostics.STAGE_PROOT,
                buildProotProbeCommand(), PROOT_PROBE_TIMEOUT_MS)) {
            return;
        }
        if (token != runToken) return;
        if (!rootfsFilesPresent()) {
            markStagesSkipped(token, RuntimeDiagnostics.STAGE_PROOT);
            return;
        }
        if (!runDiagnosticProbe(token, RuntimeDiagnostics.STAGE_SH,
                buildGuestShellProbeCommand(), SH_PROBE_TIMEOUT_MS)) {
            return;
        }
        if (token != runToken) return;
        runDiagnosticProbe(token, RuntimeDiagnostics.STAGE_NODE,
                buildGuestNodeProbeCommand(), NODE_PROBE_TIMEOUT_MS);
    }

    private boolean runDiagnosticProbe(final long token, final String stage,
                                       List<String> command, long timeoutMs) {
        if (token != runToken) return false;
        mutate("diag-" + stage + "-run", b ->
                b.diagnostics = b.diagnostics.withRunning(stage));
        ProcessProbe.Outcome outcome;
        try {
            outcome = ProcessProbe.run(command, filesDir, probeEnv(), timeoutMs,
                    () -> token != runToken);
        } catch (IOException e) {
            recordDiagnosticProblem(token, stage,
                    RuntimeDiagnostics.StageResult.failed(stage, -1, 0));
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (token != runToken || outcome.cancelled()) return false;
        if (outcome.timedOut()) {
            reapOrphans();
            if (token != runToken) return false;
            recordDiagnosticProblem(token, stage,
                    RuntimeDiagnostics.StageResult.timeout(stage, outcome.elapsedMs));
            return false;
        }
        if (!outcome.exited() || outcome.exitCode != 0) {
            int code = outcome.exited() ? outcome.exitCode : -1;
            reapOrphans();
            if (token != runToken) return false;
            recordDiagnosticProblem(token, stage,
                    RuntimeDiagnostics.StageResult.failed(stage, code, outcome.elapsedMs));
            return false;
        }
        mutate("diag-" + stage + "-ok", b ->
                b.diagnostics = b.diagnostics.with(stage,
                        RuntimeDiagnostics.StageResult.passed(stage, outcome.elapsedMs)));
        return true;
    }

    private void recordDiagnosticProblem(long token, String stage,
                                         RuntimeDiagnostics.StageResult result) {
        if (token != runToken) return;
        mutate("diag-" + stage + "-problem", b ->
                b.diagnostics = b.diagnostics.with(stage, result).skipAfter(stage));
    }

    private void markStagesSkipped(long token, String afterStage) {
        if (token != runToken) return;
        mutate("diag-skip-after-" + afterStage, b ->
                b.diagnostics = b.diagnostics.skipAfter(afterStage));
    }

    private List<String> buildProotProbeCommand() {
        List<String> cmd = new ArrayList<String>();
        cmd.add(new File(nativeLibDir, PROOT_LIB_NAME).getAbsolutePath());
        cmd.add("--version");
        return cmd;
    }

    private List<String> buildGuestProbeBase() {
        List<String> cmd = new ArrayList<String>();
        cmd.add(new File(nativeLibDir, PROOT_LIB_NAME).getAbsolutePath());
        cmd.add("-0");
        cmd.add("--link2symlink");
        cmd.add("--kill-on-exit");
        cmd.add("-r");
        cmd.add(rootfsDir.getAbsolutePath());
        cmd.add("-b");
        cmd.add("/dev");
        cmd.add("-b");
        cmd.add("/proc");
        cmd.add("-b");
        cmd.add("/sys");
        cmd.add("-b");
        cmd.add("/dev/pts");
        cmd.add("-b");
        cmd.add("/dev/urandom:/dev/random");
        cmd.add("-w");
        cmd.add("/root");
        return cmd;
    }

    private List<String> buildGuestShellProbeCommand() {
        List<String> cmd = buildGuestProbeBase();
        cmd.add("/bin/sh");
        cmd.add("-c");
        cmd.add("exit 0");
        return cmd;
    }

    private List<String> buildGuestNodeProbeCommand() {
        List<String> cmd = buildGuestProbeBase();
        cmd.add("/usr/bin/env");
        cmd.add("-i");
        cmd.add("HOME=/root");
        cmd.add("PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        cmd.add("TERM=dumb");
        cmd.add("LANG=C.UTF-8");
        cmd.add("LC_ALL=C.UTF-8");
        cmd.add("USER=root");
        cmd.add("LOGNAME=root");
        cmd.add("TMPDIR=/tmp");
        cmd.add("XDG_CONFIG_HOME=/root/.config");
        cmd.add("XDG_DATA_HOME=/root/.local/share");
        cmd.add("XDG_STATE_HOME=/root/.local/state");
        cmd.add("XDG_CACHE_HOME=/root/.cache");
        cmd.add("ROAM_RUNTIME_FILE=" + GUEST_RUNTIME_FILE);
        cmd.add("/opt/node/bin/node");
        cmd.add("-e");
        cmd.add("process.exit(0)");
        return cmd;
    }

    private boolean extractPayload(long token, ManifestInfo manifest) {
        synchronized (extractLock) {
            if (token != runToken) return false;
            joinCleanupThread(15000);
            if (token != runToken) return false;
            synchronized (lock) {
                startupExtracted = true;
                extractStartNanos = System.nanoTime();
                extractEndNanos = -1L;
                cleanupStartNanos = -1L;
                cleanupEndNanos = -1L;
            }
            File legacyOld = new File(filesDir, "rootfs.old");
            if (legacyOld.exists() || Files.isSymbolicLink(legacyOld.toPath())) {
                failStart(token, "ROOTFS_RECOVERY_REQUIRED", "发现遗留 rootfs.old，已保留现场，不执行全新解压");
                return false;
            }
            File tmp = new File(filesDir, "rootfs.new");
            deleteRecursively(tmp);
            List<String> oldBundled = new ArrayList<String>();
            if (rootfsDir.isDirectory()) {
                PayloadPolicy.collectBundledNames(new File(rootfsDir, "opt/roam-extras/plugins"), oldBundled);
            }
            capturedPreviousBundled = oldBundled;
            mutate("extract-start", b -> {
                b.phase = StatusSnapshot.Phase.BOOTING;
                b.prootState = "stopped";
                b.errorCode = null;
                b.detail = "正在准备 Roam 的运行环境…";
                b.extractPercent = 0;
                b.payloadReady = false;
                b.rootfsReady = false;
            });
            long total = Math.max(1, manifest.uncompressedTarBytes);
            final long[] lastPublish = {0L};
            final int[] lastPercent = {-1};
            try {
                InputStream in = context.getAssets().open(ASSET_ARCHIVE);
                TarExtractor.ExtractResult result;
                try {
                    result = TarExtractor.extractGzip(in, tmp, (bytesRead, files) -> {
                        int pct = (int) Math.min(99, (bytesRead * 100L) / total);
                        long now = System.currentTimeMillis();
                        if (pct != lastPercent[0] && (now - lastPublish[0] >= 400 || pct >= lastPercent[0] + 5)) {
                            lastPercent[0] = pct;
                            lastPublish[0] = now;
                            if (token == runToken) {
                                mutate("extract-progress", b -> {
                                    b.extractPercent = pct;
                                    b.detail = "正在解压 Roam 运行环境… " + pct + "%";
                                });
                            }
                        }
                    }, () -> token != runToken);
                } finally {
                    try { in.close(); } catch (IOException ignored) {}
                }
                if (token != runToken) {
                    deleteRecursively(tmp);
                    return false;
                }
                if (!new File(tmp, "opt/node/bin/node").isFile()
                        || !new File(tmp, "opt/pi-roam/dist/pi-roam.js").isFile()
                        || !new File(tmp, "usr/bin/env").exists()
                        || !new File(tmp, "bin/sh").exists()) {
                    throw new IOException("payload missing required files");
                }
                JSONObject marker = new JSONObject();
                marker.put("archiveSha256", manifest.archiveSha256);
                marker.put("payloadVersion", manifest.payloadVersion);
                marker.put("extractedAt", StatusSnapshot.iso(System.currentTimeMillis()));
                marker.put("files", result.files);
                writeTextAtomic(new File(tmp, ".roam-base.json"), marker.toString());

                File oldDir = new File(filesDir, "rootfs.old");
                if (oldDir.exists() || Files.isSymbolicLink(oldDir.toPath())) {
                    throw new IOException("legacy rootfs.old exists; refusing fresh extraction over preserved old Linux");
                }
                long swapAt = System.nanoTime();
                synchronized (lock) {
                    extractEndNanos = swapAt;
                    cleanupStartNanos = swapAt;
                    cleanupEndNanos = -1L;
                }
                boolean movedOldEmptyDir = false;
                if (rootfsDir.exists()) {
                    // Fresh path only runs when rootfs is missing/empty. Move only an
                    // empty directory aside; never recursively delete an old rootfs.
                    String[] oldChildren = rootfsDir.list();
                    if (oldChildren == null || oldChildren.length > 0) {
                        throw new IOException("existing rootfs is not empty; refusing full replacement");
                    }
                    if (!rootfsDir.renameTo(oldDir)) {
                        throw new IOException("cannot move empty old rootfs aside");
                    }
                    movedOldEmptyDir = true;
                }
                if (!tmp.renameTo(rootfsDir)) {
                    if (movedOldEmptyDir) {
                        try { oldDir.renameTo(rootfsDir); } catch (Throwable ignored) {}
                    }
                    throw new IOException("cannot move extracted rootfs into place");
                }
                if (movedOldEmptyDir) {
                    // oldDir is an empty directory from the fresh-install placeholder; File.delete
                    // only removes it when empty (no recursive delete ever).
                    try { oldDir.delete(); } catch (Throwable ignored) {}
                }
                mutate("extract-done", b -> {
                    b.payloadReady = true;
                    b.rootfsReady = true;
                    b.extractPercent = 100;
                    b.detail = "运行环境已就绪";
                });
                synchronized (lock) {
                    cleanupEndNanos = System.nanoTime();
                }
                return true;
            } catch (IOException e) {
                deleteRecursively(tmp);
                boolean cancelled = "extract-cancelled".equals(e.getMessage());
                if (token == runToken && !cancelled) {
                    String code = "EXTRACT_FAILED";
                    String msg = "解压 Roam 运行环境失败";
                    if (e.getMessage() != null && e.getMessage().contains("ENOSPC")) {
                        code = "OUT_OF_SPACE";
                        msg = "存储空间不足，无法准备 Roam 的运行环境";
                    }
                    failStart(token, code, msg);
                }
                return false;
            } catch (Exception e) {
                deleteRecursively(tmp);
                if (token == runToken) {
                    failStart(token, "EXTRACT_FAILED", "解压 Roam 运行环境失败");
                }
                return false;
            }
        }
    }

    /** Extract + apply the Pi-owned component update files onto an existing Linux rootfs. */
    private boolean updatePiComponents(long token, ManifestInfo manifest, PiComponentUpgrade.Plan plan) {
        synchronized (lock) {
            startupExtracted = true;
            extractStartNanos = System.nanoTime();
            extractEndNanos = -1L;
            cleanupStartNanos = -1L;
            cleanupEndNanos = -1L;
            piExtractStartNanos = extractStartNanos;
            piExtractEndNanos = -1L;
            piBackupStartNanos = -1L;
            piBackupEndNanos = -1L;
            piApplyStartNanos = -1L;
            piApplyEndNanos = -1L;
        }
        File stage = new File(filesDir, "pi-stage-" + Long.toHexString(System.nanoTime()));
        mutate("pi-update-start", b -> {
            b.phase = StatusSnapshot.Phase.BOOTING;
            b.prootState = "stopped";
            b.errorCode = null;
            b.detail = "正在更新 Pi 组件…";
            b.extractPercent = 0;
            b.payloadReady = false;
            b.rootfsReady = false;
        });
        try {
            deleteRecursively(stage);
            if (!stage.mkdirs()) throw new IOException("cannot create pi update stage");
            final java.util.Set<String> wanted = new java.util.HashSet<String>();
            long expectedBytes = 0;
            for (PiComponentUpgrade.FileEntry f : plan.files) {
                wanted.add(f.path);
                expectedBytes += Math.max(0, f.bytes);
            }
            if (wanted.isEmpty()) throw new IOException("empty pi update plan");
            final long total = Math.max(1, manifest.piUpdateUncompressedBytes > 0
                    ? manifest.piUpdateUncompressedBytes : expectedBytes);
            final long[] lastPublish = {0L};
            final int[] lastPercent = {-1};
            InputStream in = context.getAssets().open(ASSET_ARCHIVE);
            TarExtractor.ExtractResult res;
            try {
                res = TarExtractor.extractSelectedGzip(in, stage, wanted, (bytesRead, files) -> {
                    int pct = (int) Math.min(94, (bytesRead * 100L) / total);
                    long now = System.currentTimeMillis();
                    if (pct != lastPercent[0] && (now - lastPublish[0] >= 400 || pct >= lastPercent[0] + 5)) {
                        lastPercent[0] = pct;
                        lastPublish[0] = now;
                        if (token == runToken) {
                            mutate("pi-update-extract", b -> {
                                b.extractPercent = pct;
                                b.detail = "正在准备 Pi 组件更新… " + pct + "%";
                            });
                        }
                    }
                }, () -> token != runToken);
            } finally {
                try { in.close(); } catch (IOException ignored) {}
            }
            if (res.files != wanted.size()) {
                throw new IOException("selected pi files missing: " + res.files + "/" + wanted.size());
            }
            synchronized (lock) {
                long now = System.nanoTime();
                piExtractEndNanos = now;
                piBackupStartNanos = now;
            }
            if (token != runToken) {
                deleteRecursively(stage);
                return false;
            }
            mutate("pi-update-apply", b -> {
                b.detail = "正在应用 Pi 组件更新…";
                b.extractPercent = 95;
            });
            capturedPreviousBundled = PiComponentUpgrade.previousBundledExtras(rootfsDir, homeDir);
            PiComponentUpgrade.Hooks timingHooks = new PiComponentUpgrade.Hooks() {
                @Override public void onPhase(String phase, int index, String path) {
                    long now = System.nanoTime();
                    synchronized (lock) {
                        if ("backup-commit".equals(phase)) {
                            piBackupEndNanos = now;
                        } else if ("apply-file".equals(phase)) {
                            if (piApplyStartNanos < 0) piApplyStartNanos = now;
                            piApplyEndNanos = now;
                        }
                    }
                }
            };
            PiComponentUpgrade.Result r;
            try {
                r = PiComponentUpgrade.upgrade(rootfsDir, homeDir, stage, plan, timingHooks);
            } finally {
                synchronized (lock) {
                    if (piApplyStartNanos > 0 && piApplyEndNanos < 0) {
                        piApplyEndNanos = System.nanoTime();
                    }
                }
            }
            if (!r.ok) {
                if (!PiComponentUpgrade.hasPendingJournal(rootfsDir, homeDir)) deleteRecursively(stage);
                failStart(token, r.errorCode.isEmpty() ? "PI_UPGRADE_FAILED" : r.errorCode,
                        r.detail.isEmpty() ? "更新 Pi 组件失败，已保留现有 Linux 环境" : r.detail);
                return false;
            }
            if (stage.exists()) deleteRecursively(stage);
            synchronized (lock) {
                extractEndNanos = System.nanoTime();
            }
            mutate("rootfs-ready", b -> {
                b.payloadReady = true;
                b.rootfsReady = true;
                b.extractPercent = 100;
                b.detail = "Pi 组件已更新";
                b.errorCode = null;
            });
            return true;
        } catch (Throwable e) {
            if (!PiComponentUpgrade.hasPendingJournal(rootfsDir, homeDir)) deleteRecursively(stage);
            failStart(token, "PI_UPDATE_ARCHIVE_INVALID", "Pi 组件更新文件提取/校验失败，已保留现有 Linux 环境");
            return false;
        }
    }

    private void joinCleanupThread(long timeoutMs) {
        Thread t;
        synchronized (lock) { t = cleanupThread; }
        if (t != null && t.isAlive()) {
            try {
                t.join(timeoutMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void startBackgroundCleanup(final long token, final File dir) {
        Thread t = new Thread(() -> {
            long end;
            try {
                deleteRecursively(dir);
            } finally {
                end = System.nanoTime();
                boolean current;
                synchronized (lock) {
                    current = token == runToken;
                    if (current) cleanupEndNanos = end;
                }
                if (current) mutate("cleanup-done", b -> {});
            }
        }, "roam-rootfs-cleanup");
        t.setDaemon(true);
        synchronized (lock) { cleanupThread = t; }
        t.start();
    }

    /** Remove only an unfinished rootfs.new; rootfs.old is never auto-deleted (user Linux). */
    private void spawnStaleRootfsCleanup(final long token) {
        File staleNew = new File(filesDir, "rootfs.new");
        if (!staleNew.exists()) return;
        Thread existing;
        synchronized (lock) { existing = cleanupThread; }
        if (existing != null && existing.isAlive()) return;
        synchronized (lock) {
            cleanupStartNanos = System.nanoTime();
            cleanupEndNanos = -1L;
        }
        Thread t = new Thread(() -> {
            long end;
            try {
                deleteRecursively(staleNew);
            } finally {
                end = System.nanoTime();
                boolean current;
                synchronized (lock) {
                    current = token == runToken;
                    if (current) cleanupEndNanos = end;
                }
                if (current) mutate("cleanup-done", b -> {});
            }
        }, "roam-rootfs-stale-cleanup");
        t.setDaemon(true);
        synchronized (lock) { cleanupThread = t; }
        t.start();
    }

    private void seedHome(long token, ManifestInfo manifest) {
        HomeSeeder.seed(rootfsDir, homeDir, manifest.archiveSha256, capturedPreviousBundled);
        if (token != runToken) return;
    }

    private void writeResolvConf() {
        List<String> servers = new ArrayList<String>();
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network network = cm.getActiveNetwork();
                if (network != null) {
                    LinkProperties lp = cm.getLinkProperties(network);
                    if (lp != null) {
                        List<InetAddress> dns = lp.getDnsServers();
                        if (dns != null) {
                            for (InetAddress addr : dns) {
                                String host = addr.getHostAddress();
                                if (host != null && host.length() > 0 && !servers.contains(host)) {
                                    servers.add(host);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (servers.isEmpty()) {
            servers.add("1.1.1.1");
            servers.add("8.8.8.8");
        }
        StringBuilder sb = new StringBuilder();
        for (String s : servers) sb.append("nameserver ").append(s).append('\n');
        sb.append("options timeout:2 attempts:2\n");
        try {
            writeTextAtomic(new File(rootfsDir, "etc/resolv.conf"), sb.toString());
        } catch (IOException ignored) {}
    }

    private int findFreePort() {
        for (int i = 0; i < PORT_ATTEMPTS; i++) {
            int candidate = PREFERRED_PORT + i;
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(false);
                ss.bind(new InetSocketAddress("127.0.0.1", candidate));
                return candidate;
            } catch (IOException ignored) {
            } finally {
                if (ss != null) {
                    try { ss.close(); } catch (IOException ignored) {}
                }
            }
        }
        ServerSocket ss = null;
        try {
            ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            return ss.getLocalPort();
        } catch (IOException e) {
            return 0;
        } finally {
            if (ss != null) {
                try { ss.close(); } catch (IOException ignored) {}
            }
        }
    }

    private List<String> buildCommand(int chosenPort, boolean link2symlink, String indexName) {
        List<String> cmd = new ArrayList<String>();
        cmd.add(new File(nativeLibDir, PROOT_LIB_NAME).getAbsolutePath());
        cmd.add("-0");
        if (link2symlink) cmd.add("--link2symlink");
        cmd.add("--kill-on-exit");
        cmd.add("-r");
        cmd.add(rootfsDir.getAbsolutePath());
        cmd.add("-b");
        cmd.add("/dev");
        cmd.add("-b");
        cmd.add("/proc");
        cmd.add("-b");
        cmd.add("/sys");
        cmd.add("-b");
        cmd.add("/dev/pts");
        cmd.add("-b");
        cmd.add("/dev/urandom:/dev/random");
        cmd.add("-b");
        cmd.add(homeDir.getAbsolutePath() + ":/root");
        cmd.add("-w");
        cmd.add("/root");
        cmd.add("/usr/bin/env");
        cmd.add("-i");
        cmd.add("HOME=/root");
        cmd.add("PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        cmd.add("TERM=dumb");
        cmd.add("LANG=C.UTF-8");
        cmd.add("LC_ALL=C.UTF-8");
        cmd.add("USER=root");
        cmd.add("LOGNAME=root");
        cmd.add("TMPDIR=/tmp");
        cmd.add("XDG_CONFIG_HOME=/root/.config");
        cmd.add("XDG_DATA_HOME=/root/.local/share");
        cmd.add("XDG_STATE_HOME=/root/.local/state");
        cmd.add("XDG_CACHE_HOME=/root/.cache");
        cmd.add("ROAM_RUNTIME_FILE=" + GUEST_RUNTIME_FILE);
        cmd.add("ROAM_LAUNCH_INDEX=" + indexName);
        cmd.add("/opt/node/bin/node");
        cmd.add("/opt/pi-roam/dist/pi-roam.js");
        cmd.add("--dir");
        cmd.add("/root/.pi/roam");
        cmd.add("--port");
        cmd.add(String.valueOf(chosenPort));
        cmd.add("server");
        return cmd;
    }

    private void readOutput(Process p, long token) {
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 8192);
            String line;
            while ((line = reader.readLine()) != null) {
                if (token != runToken) {
                    // Still drain until the process exits.
                }
                if (line.length() > 8192) line = line.substring(0, 8192);
                if (line.contains("/_pi-roam/sign-in/owner/#")) {
                    Matcher m = OWNER_LINK.matcher(line);
                    if (m.find() && token == runToken) {
                        ownerUrl = m.group(1);
                        if (!current.ownerLinkCaptured) {
                            mutate("owner-link", b -> b.ownerLinkCaptured = true);
                        }
                    }
                }
                // All other stdout/stderr lines are intentionally discarded:
                // raw logs never reach snapshots, files or the bridge.
            }
            try { reader.close(); } catch (IOException ignored) {}
        } catch (IOException ignored) {}
    }

    private long startupTimeoutMs() {
        String kind = startupKind;
        if (StartupTrace.KIND_FIRST_INSTALL.equals(kind) || StartupTrace.KIND_UPDATE.equals(kind)) {
            return FIRST_STARTUP_TIMEOUT_MS;
        }
        return STARTUP_TIMEOUT_MS;
    }

    private void monitorProcess(final Process p, final long token) {
        final long launchAt = System.currentTimeMillis();
        final java.util.concurrent.atomic.AtomicBoolean readySeen =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final int probePort = port;
        Thread probeThread = new Thread(
                () -> probeLoop(p, token, probePort, readySeen), "roam-http-probe");
        probeThread.setDaemon(true);
        probeThread.start();
        try {
            while (true) {
                if (token != runToken) return;
                boolean alive;
                try { alive = p.isAlive(); } catch (Throwable t) { alive = false; }
                if (!alive) {
                    int exit = -1;
                    try { exit = p.exitValue(); } catch (Throwable ignored) {}
                    synchronized (lock) {
                        if (token != runToken) return;
                        process = null;
                    }
                    if (stopRequested) {
                        mutate("process-exited-stop", b -> {
                            b.phase = StatusSnapshot.Phase.DEGRADED;
                            b.prootState = "stopped";
                            b.processAlive = false;
                            b.httpReachable = false;
                            b.httpStatus = 0;
                            b.prootPid = 0;
                            b.detail = "本地服务已停止";
                            b.diagnostics = b.diagnostics.stopRunning();
                        });
                    } else {
                        final int code = exit;
                        final boolean wasReadyAtExit = readySeen.get();
                        final String exitDetail = (wasReadyAtExit
                                ? "本地服务运行中退出（" : "本地服务启动时退出（")
                                + RuntimeDiagnostics.describeExit(code) + "）";
                        mutate("process-exited-error", b -> {
                            b.phase = StatusSnapshot.Phase.ERROR;
                            b.prootState = "error";
                            b.processAlive = false;
                            b.httpReachable = false;
                            b.httpStatus = 0;
                            b.prootPid = 0;
                            b.errorCode = "PROOT_EXIT_" + code;
                            b.detail = exitDetail;
                            b.diagnostics = b.diagnostics.with(RuntimeDiagnostics.STAGE_PI,
                                    RuntimeDiagnostics.StageResult.failed(
                                            RuntimeDiagnostics.STAGE_PI, code, 0));
                        });
                        if (token == runToken) scheduleFailureDiagnosis(token);
                    }
                    return;
                }
                if (!readySeen.get()) {
                    long elapsed = System.currentTimeMillis() - launchAt;
                    if (elapsed > startupTimeoutMs() && current.phase != StatusSnapshot.Phase.DEGRADED) {
                        mutate("startup-timeout", b -> {
                            b.phase = StatusSnapshot.Phase.DEGRADED;
                            b.errorCode = "STARTUP_TIMEOUT";
                            b.detail = "启动时间较长，Roam 仍在等待就绪";
                            b.diagnostics = b.diagnostics.with(RuntimeDiagnostics.STAGE_PI,
                                    RuntimeDiagnostics.StageResult.timeout(
                                            RuntimeDiagnostics.STAGE_PI, elapsed));
                        });
                        if (token == runToken) scheduleFailureDiagnosis(token);
                    }
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
            }
        } catch (Throwable t) {
            if (token == runToken) {
                mutate("monitor-error", b -> {
                    b.phase = StatusSnapshot.Phase.DEGRADED;
                    b.errorCode = "MONITOR_ERROR";
                    b.detail = "状态监测异常";
                });
            }
        }
    }

    /**
     * Single long-lived HTTP readiness probe: before the real Pi page answers,
     * one GET / is kept in flight (server-side page builds are shared promises),
     * so the page build starts as soon as the port listens and READY is seen
     * immediately when that response arrives. After READY it switches to the
     * normal 3s health probe cadence. Only a real 200 + Pi Roam title counts.
     */
    private void probeLoop(final Process p, final long token, final int probePort,
                           final java.util.concurrent.atomic.AtomicBoolean readySeen) {
        boolean wasReady = false;
        int failStreak = 0;
        try {
            while (token == runToken && p.isAlive()) {
                HttpProbe.Result probe = wasReady
                        ? HttpProbe.probe("127.0.0.1", probePort, 800, 1500)
                        : HttpProbe.probe("127.0.0.1", probePort, 400, 12000);
                if (token != runToken || !p.isAlive()) return;
                boolean ready = probe.piRoam && probe.status == 200;
                if (ready) {
                    failStreak = 0;
                    if (!wasReady || current.phase != StatusSnapshot.Phase.READY) {
                        wasReady = true;
                        readySeen.set(true);
                        synchronized (lock) {
                            if (httpReadyNanos < 0) httpReadyNanos = System.nanoTime();
                        }
                        mutate("ready", b -> {
                            b.phase = StatusSnapshot.Phase.READY;
                            b.prootState = "running";
                            b.processAlive = true;
                            b.httpReachable = true;
                            b.httpStatus = 200;
                            b.errorCode = null;
                            b.detail = "Roam 已就绪";
                            b.diagnostics = b.diagnostics.with(RuntimeDiagnostics.STAGE_PI,
                                    RuntimeDiagnostics.StageResult.passed(RuntimeDiagnostics.STAGE_PI, 0));
                        });
                    } else if (!current.httpReachable || current.httpStatus != 200) {
                        mutate("probe-ok", b -> {
                            b.httpReachable = true;
                            b.httpStatus = 200;
                            b.detail = "Roam 已就绪";
                        });
                    }
                } else if (wasReady) {
                    failStreak++;
                    if (current.httpReachable) {
                        mutate("probe-lost", b -> {
                            b.httpReachable = false;
                            b.httpStatus = probe.status;
                        });
                    }
                    if (failStreak >= 3 && current.phase != StatusSnapshot.Phase.DEGRADED) {
                        mutate("probe-degraded", b -> {
                            b.phase = StatusSnapshot.Phase.DEGRADED;
                            b.errorCode = "HTTP_PROBE_FAILED";
                            b.detail = "本地服务无响应";
                        });
                        if (token == runToken) scheduleFailureDiagnosis(token);
                    }
                }
                try {
                    Thread.sleep(ready ? 3000 : (probe.reachable ? 200 : 120));
                } catch (InterruptedException e) {
                    return;
                }
            }
        } catch (Throwable ignored) {
            // Liveness/timeout stays with monitorProcess; a probe error must
            // never be reported as readiness.
        }
    }

    /** Stop the current run if any, then start a clean one (retry action). */
    public void restart() {
        synchronized (lock) {
            if (restartPending) return;
            restartPending = true;
        }
        Thread t = new Thread(() -> {
            try {
                Process p;
                synchronized (lock) { p = process; }
                if (p != null) stop();
                long deadline = System.currentTimeMillis() + 8000;
                while (System.currentTimeMillis() < deadline) {
                    boolean busy;
                    synchronized (lock) {
                        busy = stopping || (process != null && process.isAlive());
                    }
                    if (!busy) break;
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                synchronized (lock) { restartPending = false; }
                start();
            } catch (Throwable ignored) {
                synchronized (lock) { restartPending = false; }
            }
        }, "roam-restart");
        t.setDaemon(true);
        t.start();
    }

    /** Stop the PRoot process (and any orphaned Pi Roam children). Idempotent. */
    public void stop() {
        Process p;
        synchronized (lock) {
            runToken++;
            stopRequested = true;
            p = process;
            if (p == null) {
                bootingInFlight = false;
                stopping = false;
                // Drop to stopped state and keep heartbeating non-sensitive state.
                mutate("stop-idle", b -> {
                    b.phase = StatusSnapshot.Phase.DEGRADED;
                    b.prootState = "stopped";
                    b.errorCode = null;
                    b.detail = "本地服务已停止";
                    b.processAlive = false;
                    b.httpReachable = false;
                    b.httpStatus = 0;
                    b.prootPid = 0;
                    b.diagnostics = b.diagnostics.stopRunning();
                });
                return;
            }
            stopping = true;
        }
        mutate("stopping", b -> {
            b.phase = StatusSnapshot.Phase.STOPPING;
            b.detail = "正在停止本地服务…";
            b.httpReachable = false;
        });
        bgExecutor.execute(() -> {
            try {
                try { p.destroy(); } catch (Throwable ignored) {}
                boolean exited = waitFor(p, 3000);
                if (!exited) {
                    try { p.destroyForcibly(); } catch (Throwable ignored) {}
                    waitFor(p, 2000);
                }
                reapOrphans();
            } finally {
                synchronized (lock) {
                    if (process == p) process = null;
                    stopping = false;
                }
                mutate("stopped", b -> {
                    b.phase = StatusSnapshot.Phase.DEGRADED;
                    b.prootState = "stopped";
                    b.errorCode = null;
                    b.detail = "本地服务已停止";
                    b.processAlive = false;
                    b.httpReachable = false;
                    b.httpStatus = 0;
                    b.prootPid = 0;
                    b.diagnostics = b.diagnostics.stopRunning();
                });
            }
        });
    }

    private static boolean waitFor(Process p, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (p.isAlive()) {
                    Thread.sleep(100);
                } else {
                    return true;
                }
            } catch (InterruptedException e) {
                return !p.isAlive();
            } catch (Throwable t) {
                return false;
            }
        }
        try { return !p.isAlive(); } catch (Throwable t) { return false; }
    }

    private void reapOrphans() {
        int myUid = android.os.Process.myUid();
        int myPid = android.os.Process.myPid();
        String rootfsAbs = rootfsDir.getAbsolutePath();
        List<Integer> victims = new ArrayList<Integer>();
        File proc = new File("/proc");
        File[] entries = proc.listFiles();
        if (entries == null) return;
        for (File e : entries) {
            String name = e.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            int pid;
            try { pid = Integer.parseInt(name); } catch (NumberFormatException ex) { continue; }
            if (pid == myPid || pid <= 1) continue;
            try {
                if (!uidMatches(pid, myUid)) continue;
                String cmd = readCmdline(pid);
                if (cmd == null) continue;
                boolean ours = cmd.contains("/opt/pi-roam/")
                        || cmd.contains("--dir /root/.pi/roam")
                        || cmd.contains("libproot.so")
                        || cmd.contains("libproot_loader.so")
                        || (rootfsAbs.length() > 0 && cmd.contains(rootfsAbs));
                if (ours) victims.add(pid);
            } catch (Throwable ignored) {}
        }
        if (victims.isEmpty()) return;
        for (int pid : victims) {
            try { Os.kill(pid, OsConstants.SIGTERM); } catch (ErrnoException ignored) {}
        }
        try { Thread.sleep(400); } catch (InterruptedException ignored) {}
        for (int pid : victims) {
            try {
                if (uidMatches(pid, myUid)) Os.kill(pid, OsConstants.SIGKILL);
            } catch (Throwable ignored) {}
        }
    }

    private static boolean uidMatches(int pid, int myUid) {
        try {
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(new FileInputStream("/proc/" + pid + "/status"), StandardCharsets.US_ASCII));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("Uid:")) {
                        String[] parts = line.substring(4).trim().split("\\s+");
                        if (parts.length > 0) return Integer.parseInt(parts[0]) == myUid;
                    }
                }
            } finally {
                r.close();
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String readCmdline(int pid) {
        try {
            FileInputStream in = new FileInputStream("/proc/" + pid + "/cmdline");
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            in.close();
            if (n <= 0) return null;
            for (int i = 0; i < n; i++) if (buf[i] == 0) buf[i] = ' ';
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int processPid(Process p) {
        try {
            return ((Integer) Process.class.getMethod("pid").invoke(p)).intValue();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private interface Mutator {
        void apply(StatusSnapshot.Builder b);
    }

    private void mutate(String reason, Mutator mutator) {
        StatusSnapshot snap;
        synchronized (lock) {
            long nowNanos = System.nanoTime();
            StatusSnapshot.Builder b = new StatusSnapshot.Builder(current);
            b.updatedAtMs = System.currentTimeMillis();
            b.startup = buildStartupTrace(nowNanos);
            b.lastStartup = lastCompleteStartup;
            mutator.apply(b);
            snap = b.build();
            current = snap;
            startupLog.record(reason + " phase=" + snap.phase.wire);
        }
        try {
            writeRuntimeFiles(snap);
        } catch (Throwable ignored) {}
        for (Listener l : listeners) {
            try { l.onStatus(snap); } catch (Throwable ignored) {}
        }
    }

    private void writeRuntimeFiles(StatusSnapshot snap) {
        try {
            String json = snap.toRuntimeFileJson();
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            writeBytesAtomic(runtimeFilePrimary, bytes);
            writeBytesAtomic(runtimeFileDefault, bytes);
        } catch (Throwable ignored) {}
    }

    private static void writeBytesAtomic(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("mkdirs failed");
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp, false);
        try {
            out.write(data);
            out.flush();
        } finally {
            out.close();
        }
        try {
            Files.move(tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        target.setReadable(true, true);
    }

    private static void writeTextAtomic(File target, String text) throws IOException {
        writeBytesAtomic(target, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String readText(File file) {
        if (!file.isFile()) return null;
        try {
            FileInputStream in = new FileInputStream(file);
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            in.close();
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return null;
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists() && !Files.isSymbolicLink(f.toPath())) return;
        try {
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
