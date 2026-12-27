package app.roam.pocket;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Immutable snapshot of the native runtime state.
 *
 * Security boundary: this file MUST NEVER carry an owner sign-in URL, an auth
 * token, raw process output or any log line. Only whitelisted, non-sensitive
 * fields leave the runtime through toBridgeJson() / toRuntimeFileJson().
 */
public final class StatusSnapshot {
    public static final int SCHEMA_VERSION = 1;
    public static final int TTL_MS = 15000;
    public static final String DISTRO = "ubuntu";

    public enum Phase {
        BOOTING("booting"),
        PROOT_STARTING("proot-starting"),
        READY("ready"),
        DEGRADED("degraded"),
        STOPPING("stopping"),
        ERROR("error");

        public final String wire;
        Phase(String wire) { this.wire = wire; }
    }

    public final Phase phase;
    public final String detail;
    public final String errorCode;
    public final String prootState;
    public final String rootfsPath;
    public final String appVersion;
    public final int appVersionCode;
    public final String platformRelease;
    public final String platformManufacturer;
    public final String platformModel;
    public final int platformApiLevel;
    public final List<String> supportedAbis;

    public final boolean payloadReady;
    public final boolean prootInstalled;
    public final boolean prootLoaderInstalled;
    public final boolean rootfsReady;
    public final boolean processAlive;
    public final boolean httpReachable;
    public final boolean ownerLinkCaptured;
    public final int httpStatus;
    public final int port;
    public final int prootPid;
    public final int extractPercent;
    public final long startedAtMs;
    public final long updatedAtMs;
    public final List<String> grantedPermissions;
    public final List<String> deniedPermissions;
    public final List<String> boundaries;
    public final RuntimeDiagnostics diagnostics;
    public final StartupTrace startup;
    public final StartupTrace lastStartup;

    private StatusSnapshot(Builder b) {
        phase = b.phase;
        detail = JsonUtil.clean(b.detail, 160);
        errorCode = b.errorCode == null ? null : JsonUtil.clean(b.errorCode, 64);
        prootState = b.prootState;
        rootfsPath = b.rootfsPath;
        appVersion = b.appVersion;
        appVersionCode = b.appVersionCode;
        platformRelease = JsonUtil.clean(b.platformRelease, 80);
        platformManufacturer = JsonUtil.clean(b.platformManufacturer, 80);
        platformModel = JsonUtil.clean(b.platformModel, 80);
        platformApiLevel = b.platformApiLevel;
        supportedAbis = new ArrayList<String>(b.supportedAbis);
        payloadReady = b.payloadReady;
        prootInstalled = b.prootInstalled;
        prootLoaderInstalled = b.prootLoaderInstalled;
        rootfsReady = b.rootfsReady;
        processAlive = b.processAlive;
        httpReachable = b.httpReachable;
        ownerLinkCaptured = b.ownerLinkCaptured;
        httpStatus = b.httpStatus;
        port = b.port;
        prootPid = b.prootPid;
        extractPercent = Math.max(0, Math.min(100, b.extractPercent));
        startedAtMs = b.startedAtMs;
        updatedAtMs = b.updatedAtMs;
        grantedPermissions = new ArrayList<String>(b.grantedPermissions);
        deniedPermissions = new ArrayList<String>(b.deniedPermissions);
        boundaries = new ArrayList<String>(b.boundaries);
        diagnostics = b.diagnostics == null ? RuntimeDiagnostics.initial() : b.diagnostics;
        startup = b.startup == null ? StartupTrace.initial() : b.startup;
        lastStartup = b.lastStartup;
    }

    public static final class Builder {
        public Phase phase = Phase.BOOTING;
        public String detail = "";
        public String errorCode;
        public String prootState = "stopped";
        public String rootfsPath = "";
        public String appVersion = "";
        public int appVersionCode;
        public String platformRelease = "";
        public String platformManufacturer = "";
        public String platformModel = "";
        public int platformApiLevel;
        public List<String> supportedAbis = new ArrayList<String>();
        public boolean payloadReady;
        public boolean prootInstalled;
        public boolean prootLoaderInstalled;
        public boolean rootfsReady;
        public boolean processAlive;
        public boolean httpReachable;
        public boolean ownerLinkCaptured;
        public int httpStatus;
        public int port;
        public int prootPid;
        public int extractPercent;
        public long startedAtMs;
        public long updatedAtMs;
        public List<String> grantedPermissions = new ArrayList<String>();
        public List<String> deniedPermissions = new ArrayList<String>();
        public List<String> boundaries = new ArrayList<String>();
        public RuntimeDiagnostics diagnostics = RuntimeDiagnostics.initial();
        public StartupTrace startup = StartupTrace.initial();
        public StartupTrace lastStartup;

        public Builder() {}

        public Builder(StatusSnapshot s) {
            phase = s.phase;
            detail = s.detail;
            errorCode = s.errorCode;
            prootState = s.prootState;
            rootfsPath = s.rootfsPath;
            appVersion = s.appVersion;
            appVersionCode = s.appVersionCode;
            platformRelease = s.platformRelease;
            platformManufacturer = s.platformManufacturer;
            platformModel = s.platformModel;
            platformApiLevel = s.platformApiLevel;
            supportedAbis = new ArrayList<String>(s.supportedAbis);
            payloadReady = s.payloadReady;
            prootInstalled = s.prootInstalled;
            prootLoaderInstalled = s.prootLoaderInstalled;
            rootfsReady = s.rootfsReady;
            processAlive = s.processAlive;
            httpReachable = s.httpReachable;
            ownerLinkCaptured = s.ownerLinkCaptured;
            httpStatus = s.httpStatus;
            port = s.port;
            prootPid = s.prootPid;
            extractPercent = s.extractPercent;
            startedAtMs = s.startedAtMs;
            updatedAtMs = s.updatedAtMs;
            grantedPermissions = new ArrayList<String>(s.grantedPermissions);
            deniedPermissions = new ArrayList<String>(s.deniedPermissions);
            boundaries = new ArrayList<String>(s.boundaries);
            diagnostics = s.diagnostics;
            startup = s.startup;
            lastStartup = s.lastStartup;
        }

        public StatusSnapshot build() { return new StatusSnapshot(this); }
    }

    /** Only a fresh READY heartbeat permits automatic recovery after an APK update. */
    public static boolean hasLiveHeartbeat(String json, long nowMs) {
        if (json == null) return false;
        try {
            java.util.Map<String, Object> data = MiniJson.parseObject(json);
            if (!Phase.READY.wire.equals(data.get("phase"))) return false;
            long observed = java.time.Instant.parse(MiniJson.asString(data.get("observedAt"))).toEpochMilli();
            return observed <= nowMs && observed > nowMs - TTL_MS;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    public static String iso(long epochMs) {
        if (epochMs <= 0) return null;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(epochMs));
    }

    /**
     * Sanitized bridge payload for the trusted local WebView main frame.
     * Deliberately omits owner URL, tokens and logs.
     */
    public String toBridgeJson() {
        long now = updatedAtMs > 0 ? updatedAtMs : System.currentTimeMillis();
        String observed = iso(now);
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        JsonUtil.appendLongField(sb, true, "schemaVersion", SCHEMA_VERSION);
        JsonUtil.appendStringField(sb, false, "observedAt", observed);
        JsonUtil.appendStringField(sb, false, "phase", phase.wire);
        JsonUtil.appendStringField(sb, false, "detail", detail);
        if (errorCode == null) {
            sb.append(",\"errorCode\":null");
        } else {
            JsonUtil.appendStringField(sb, false, "errorCode", errorCode);
        }
        JsonUtil.appendStringField(sb, false, "prootState", prootState);
        JsonUtil.appendBoolField(sb, false, "payloadReady", payloadReady);
        JsonUtil.appendBoolField(sb, false, "prootInstalled", prootInstalled);
        JsonUtil.appendBoolField(sb, false, "rootfsReady", rootfsReady);
        JsonUtil.appendBoolField(sb, false, "processAlive", processAlive);
        JsonUtil.appendBoolField(sb, false, "httpReachable", httpReachable);
        JsonUtil.appendBoolField(sb, false, "ownerLinkCaptured", ownerLinkCaptured);
        JsonUtil.appendLongField(sb, false, "httpStatus", httpStatus);
        JsonUtil.appendLongField(sb, false, "port", port);
        JsonUtil.appendLongField(sb, false, "prootPid", prootPid);
        JsonUtil.appendLongField(sb, false, "extractPercent", extractPercent);
        if (startedAtMs > 0) {
            JsonUtil.appendStringField(sb, false, "startedAt", iso(startedAtMs));
        } else {
            sb.append(",\"startedAt\":null");
        }
        JsonUtil.appendStringField(sb, false, "updatedAt", observed);
        sb.append(",\"startup\":");
        appendStartupObject(sb, startup);
        sb.append(",\"lastStartup\":");
        appendStartupObject(sb, lastStartup);
        sb.append('}');
        return sb.toString();
    }

    /** Monotonic startup trace object; fixed non-sensitive fields only. */
    private static void appendStartupObject(StringBuilder sb, StartupTrace st) {
        if (st == null) {
            sb.append("null");
            return;
        }
        sb.append('{');
        JsonUtil.appendStringField(sb, true, "kind", st.kind);
        JsonUtil.appendBoolField(sb, false, "appUpdated", st.appUpdated);
        JsonUtil.appendBoolField(sb, false, "payloadUpdated", st.payloadUpdated);
        JsonUtil.appendBoolField(sb, false, "extracted", st.extracted);
        JsonUtil.appendBoolField(sb, false, "interactive", st.interactive);
        JsonUtil.appendLongField(sb, false, "totalMs", st.totalMs);
        JsonUtil.appendLongField(sb, false, "preflightMs", st.preflightMs);
        JsonUtil.appendLongField(sb, false, "extractMs", st.extractMs);
        JsonUtil.appendLongField(sb, false, "cleanupMs", st.cleanupMs);
        JsonUtil.appendLongField(sb, false, "envSyncMs", st.envSyncMs);
        JsonUtil.appendLongField(sb, false, "spawnMs", st.spawnMs);
        JsonUtil.appendLongField(sb, false, "httpMs", st.httpMs);
        JsonUtil.appendLongField(sb, false, "webMs", st.webMs);
        JsonUtil.appendLongField(sb, false, "interactiveMs", st.interactiveMs);
        JsonUtil.appendLongField(sb, false, "piExtractMs", st.piExtractMs);
        JsonUtil.appendLongField(sb, false, "piBackupMs", st.piBackupMs);
        JsonUtil.appendLongField(sb, false, "piApplyMs", st.piApplyMs);
        JsonUtil.appendLongField(sb, false, "instantMs", st.instantMs);
        JsonUtil.appendLongField(sb, false, "piHomeMs", st.piHomeMs);
        JsonUtil.appendLongField(sb, false, "handoffMs", st.handoffMs);
        JsonUtil.appendLongField(sb, false, "codingInputMs", st.codingInputMs);
        JsonUtil.appendLongField(sb, false, "codingSendMs", st.codingSendMs);
        sb.append('}');
    }

    /**
     * ROAM_RUNTIME_FILE payload for the roam.environment runtime contract v1.
     * Strict whitelist: no ownerUrl, tokens, raw logs or command output.
     */
    public String toRuntimeFileJson() {
        String observed = iso(System.currentTimeMillis());
        StringBuilder sb = new StringBuilder(2048);
        sb.append('{');
        JsonUtil.appendLongField(sb, true, "schemaVersion", SCHEMA_VERSION);
        JsonUtil.appendStringField(sb, false, "observedAt", observed);
        JsonUtil.appendLongField(sb, false, "ttlMs", TTL_MS);

        sb.append(",\"platform\":{");
        JsonUtil.appendStringField(sb, true, "os", "android");
        JsonUtil.appendLongField(sb, false, "apiLevel", platformApiLevel);
        JsonUtil.appendStringField(sb, false, "release", platformRelease);
        JsonUtil.appendStringField(sb, false, "manufacturer", platformManufacturer);
        JsonUtil.appendStringField(sb, false, "model", platformModel);
        JsonUtil.appendStringField(sb, false, "appVersion", appVersion);
        sb.append('}');

        JsonUtil.appendStringField(sb, false, "phase", phase.wire);

        sb.append(",\"proot\":{");
        JsonUtil.appendStringField(sb, true, "state", safeProotState());
        JsonUtil.appendStringField(sb, false, "distro", DISTRO);
        JsonUtil.appendStringField(sb, false, "rootfs", JsonUtil.clean(rootfsPath, 256));
        if (prootPid > 0) {
            JsonUtil.appendLongField(sb, false, "pid", prootPid);
        }
        sb.append('}');

        JsonUtil.appendStringField(sb, false, "cwd", "/root");

        boolean shellReady = payloadReady && rootfsReady;
        boolean serverReady = phase == Phase.READY && httpReachable;
        sb.append(",\"capabilities\":[");
        appendCap(sb, true, "shell", shellReady, "PRoot 内 bash（Ubuntu 24.04）");
        appendCap(sb, false, "node", shellReady, "Node.js v26.15.1");
        appendCap(sb, false, "pi-roam", serverReady, "本机 Pi Roam 服务（127.0.0.1）");
        appendCap(sb, false, "android-ui", false, "未授权系统界面控制");
        appendCap(sb, false, "termux-api", false, "未集成 Termux:API");
        sb.append(']');

        sb.append(",\"permissions\":{\"granted\":[");
        appendStringArray(sb, grantedPermissions);
        sb.append("],\"denied\":[");
        appendStringArray(sb, deniedPermissions);
        sb.append("],\"boundaries\":[");
        appendStringArray(sb, boundaries);
        sb.append("]}");

        sb.append('}');
        return sb.toString();
    }

    private String safeProotState() {
        if ("starting".equals(prootState) || "running".equals(prootState)
                || "stopped".equals(prootState) || "error".equals(prootState)) {
            return prootState;
        }
        return "stopped";
    }

    private static void appendCap(StringBuilder sb, boolean first, String id, boolean available, String detail) {
        if (!first) sb.append(',');
        sb.append('{');
        JsonUtil.appendStringField(sb, true, "id", id);
        JsonUtil.appendBoolField(sb, false, "available", available);
        JsonUtil.appendStringField(sb, false, "detail", detail);
        sb.append('}');
    }

    private static void appendStringArray(StringBuilder sb, List<String> items) {
        boolean first = true;
        for (String item : items) {
            if (!first) sb.append(',');
            sb.append(JsonUtil.escape(JsonUtil.clean(item, 200)));
            first = false;
        }
    }
}
