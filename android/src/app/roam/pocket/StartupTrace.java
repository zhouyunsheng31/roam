package app.roam.pocket;

/**
 * Monotonic startup timing snapshot for the native shell.
 *
 * Pure Java (no Android imports) so host JVM tests can cover classification
 * and report formatting. All durations are computed from System.nanoTime()
 * checkpoints in PocketRuntime/MainActivity; wall-clock changes never affect
 * them. Contains only stable stage kinds, booleans and millisecond durations:
 * no paths, URLs, tokens, logs or user data.
 */
public final class StartupTrace {
    public static final String KIND_UNKNOWN = "unknown";
    public static final String KIND_FIRST_INSTALL = "first_install";
    public static final String KIND_UPDATE = "update";
    public static final String KIND_COLD_REUSE = "cold_reuse";
    public static final String KIND_HOT_RESUME = "hot_resume";

    /** Marker for a stage that did not run or has not finished yet. */
    public static final long UNMEASURED = -1L;

    public final String kind;
    public final boolean appUpdated;
    public final boolean payloadUpdated;
    public final boolean extracted;
    public final boolean interactive;
    public final long totalMs;
    public final long preflightMs;
    public final long extractMs;
    public final long cleanupMs;
    public final long envSyncMs;
    public final long spawnMs;
    public final long httpMs;
    public final long webMs;
    public final long interactiveMs;
    public final long piExtractMs;
    public final long piBackupMs;
    public final long piApplyMs;
    /** Process start -> local instant desktop first painted interactive frame (deep link shell). */
    public final long instantMs;
    /** Process start -> real Pi Home rendered and state matching local (truly ready). */
    public final long piHomeMs;
    /** Process start -> real Pi Home actually visible (instant desktop hidden). */
    public final long handoffMs;
    /** Last click on programming -> real Pi Coding composer editable (input possible). */
    public final long codingInputMs;
    /** Last click on programming -> real Pi Coding send-ready (composer + send + model ready). */
    public final long codingSendMs;

    private StartupTrace(Builder b) {
        kind = safeKind(b.kind);
        appUpdated = b.appUpdated;
        payloadUpdated = b.payloadUpdated;
        extracted = b.extracted;
        interactive = b.interactive;
        totalMs = cleanMs(b.totalMs);
        preflightMs = cleanMs(b.preflightMs);
        extractMs = cleanMs(b.extractMs);
        cleanupMs = cleanMs(b.cleanupMs);
        envSyncMs = cleanMs(b.envSyncMs);
        spawnMs = cleanMs(b.spawnMs);
        httpMs = cleanMs(b.httpMs);
        webMs = cleanMs(b.webMs);
        interactiveMs = cleanMs(b.interactiveMs);
        piExtractMs = cleanMs(b.piExtractMs);
        piBackupMs = cleanMs(b.piBackupMs);
        piApplyMs = cleanMs(b.piApplyMs);
        instantMs = cleanMs(b.instantMs);
        piHomeMs = cleanMs(b.piHomeMs);
        handoffMs = cleanMs(b.handoffMs);
        codingInputMs = cleanMs(b.codingInputMs);
        codingSendMs = cleanMs(b.codingSendMs);
    }

    public static final class Builder {
        public String kind = KIND_UNKNOWN;
        public boolean appUpdated;
        public boolean payloadUpdated;
        public boolean extracted;
        public boolean interactive;
        public long totalMs = UNMEASURED;
        public long preflightMs = UNMEASURED;
        public long extractMs = UNMEASURED;
        public long cleanupMs = UNMEASURED;
        public long envSyncMs = UNMEASURED;
        public long spawnMs = UNMEASURED;
        public long httpMs = UNMEASURED;
        public long webMs = UNMEASURED;
        public long interactiveMs = UNMEASURED;
        public long piExtractMs = UNMEASURED;
        public long piBackupMs = UNMEASURED;
        public long piApplyMs = UNMEASURED;
        public long instantMs = UNMEASURED;
        public long piHomeMs = UNMEASURED;
        public long handoffMs = UNMEASURED;
        public long codingInputMs = UNMEASURED;
        public long codingSendMs = UNMEASURED;

        public Builder() {}

        public Builder(StartupTrace t) {
            if (t == null) return;
            kind = t.kind;
            appUpdated = t.appUpdated;
            payloadUpdated = t.payloadUpdated;
            extracted = t.extracted;
            interactive = t.interactive;
            totalMs = t.totalMs;
            preflightMs = t.preflightMs;
            extractMs = t.extractMs;
            cleanupMs = t.cleanupMs;
            envSyncMs = t.envSyncMs;
            spawnMs = t.spawnMs;
            httpMs = t.httpMs;
            webMs = t.webMs;
            interactiveMs = t.interactiveMs;
            piExtractMs = t.piExtractMs;
            piBackupMs = t.piBackupMs;
            piApplyMs = t.piApplyMs;
            instantMs = t.instantMs;
            piHomeMs = t.piHomeMs;
            handoffMs = t.handoffMs;
            codingInputMs = t.codingInputMs;
            codingSendMs = t.codingSendMs;
        }

        public StartupTrace build() { return new StartupTrace(this); }
    }

    public static StartupTrace initial() { return new Builder().build(); }

    public static String safeKind(String kind) {
        if (KIND_FIRST_INSTALL.equals(kind) || KIND_UPDATE.equals(kind)
                || KIND_COLD_REUSE.equals(kind) || KIND_HOT_RESUME.equals(kind)) {
            return kind;
        }
        return KIND_UNKNOWN;
    }

    /**
     * Classifies how this launch starts.
     *
     * @param rootfsReusable  current payload archive hash already matches the extracted rootfs
     * @param priorMarker     a previous rootfs marker exists (even if for another payload)
     * @param priorHomeState  previous persistent app data / runtime version metadata exists
     * @param appUpdated      the Android app versionCode changed since the previous launch
     */
    public static String classify(boolean rootfsReusable, boolean priorMarker,
                                  boolean priorHomeState, boolean appUpdated) {
        if (rootfsReusable) return appUpdated ? KIND_UPDATE : KIND_COLD_REUSE;
        return (priorMarker || priorHomeState) ? KIND_UPDATE : KIND_FIRST_INSTALL;
    }

    /**
     * Single-line, non-sensitive diagnostic representation. Every duration is
     * a segment measured with System.nanoTime(); "-" means the stage did not
     * run or had not completed when the snapshot was taken.
     */
    public String reportLine() {
        StringBuilder sb = new StringBuilder(220);
        sb.append("startup: kind=").append(kind)
                .append(" appUpdated=").append(appUpdated)
                .append(" payloadChanged=").append(payloadUpdated)
                .append(" extracted=").append(extracted)
                .append(" interactive=").append(interactive)
                .append(" total=").append(ms(totalMs))
                .append(" preflight=").append(ms(preflightMs))
                .append(" extract=").append(ms(extractMs))
                .append(" cleanup=").append(ms(cleanupMs))
                .append(" env=").append(ms(envSyncMs))
                .append(" spawn=").append(ms(spawnMs))
                .append(" http=").append(ms(httpMs))
                .append(" web=").append(ms(webMs))
                .append(" ui=").append(ms(interactiveMs))
                .append(" piExtract=").append(ms(piExtractMs))
                .append(" piBackup=").append(ms(piBackupMs))
                .append(" piApply=").append(ms(piApplyMs))
                .append(" instant=").append(ms(instantMs))
                .append(" piHome=").append(ms(piHomeMs))
                .append(" handoff=").append(ms(handoffMs))
                .append(" codingInput=").append(ms(codingInputMs))
                .append(" codingSend=").append(ms(codingSendMs))
                .append(" clock=monotonic");
        return sb.toString();
    }

    /**
     * Sanitized persisted JSON for the latest complete (non-hot-resume) startup.
     * Fixed fields only: no paths, URLs, logs, tokens or user data.
     */
    public String toPersistedJson(String completedAtIso, String appVersion) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n");
        sb.append("  \"schema\": 1,\n");
        sb.append("  \"completedAt\": ").append(JsonUtil.escape(completedAtIso)).append(",\n");
        sb.append("  \"appVersion\": ").append(JsonUtil.escape(appVersion)).append(",\n");
        sb.append("  \"clock\": \"monotonic\",\n");
        sb.append("  \"kind\": ").append(JsonUtil.escape(kind)).append(",\n");
        JsonUtil.appendBoolField(sb, true, "appUpdated", appUpdated);
        JsonUtil.appendBoolField(sb, false, "payloadUpdated", payloadUpdated);
        JsonUtil.appendBoolField(sb, false, "extracted", extracted);
        JsonUtil.appendBoolField(sb, false, "interactive", interactive);
        JsonUtil.appendLongField(sb, false, "totalMs", totalMs);
        JsonUtil.appendLongField(sb, false, "preflightMs", preflightMs);
        JsonUtil.appendLongField(sb, false, "extractMs", extractMs);
        JsonUtil.appendLongField(sb, false, "cleanupMs", cleanupMs);
        JsonUtil.appendLongField(sb, false, "envSyncMs", envSyncMs);
        JsonUtil.appendLongField(sb, false, "spawnMs", spawnMs);
        JsonUtil.appendLongField(sb, false, "httpMs", httpMs);
        JsonUtil.appendLongField(sb, false, "webMs", webMs);
        JsonUtil.appendLongField(sb, false, "interactiveMs", interactiveMs);
        JsonUtil.appendLongField(sb, false, "piExtractMs", piExtractMs);
        JsonUtil.appendLongField(sb, false, "piBackupMs", piBackupMs);
        JsonUtil.appendLongField(sb, false, "piApplyMs", piApplyMs);
        JsonUtil.appendLongField(sb, false, "instantMs", instantMs);
        JsonUtil.appendLongField(sb, false, "piHomeMs", piHomeMs);
        JsonUtil.appendLongField(sb, false, "handoffMs", handoffMs);
        JsonUtil.appendLongField(sb, false, "codingInputMs", codingInputMs);
        JsonUtil.appendLongField(sb, false, "codingSendMs", codingSendMs);
        sb.append("\n}\n");
        return sb.toString();
    }

    private static long cleanMs(long value) {
        return value < 0 ? UNMEASURED : value;
    }

    private static String ms(long value) {
        return value < 0 ? "-" : (value + "ms");
    }
}
