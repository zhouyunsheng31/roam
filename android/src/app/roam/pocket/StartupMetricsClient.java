package app.roam.pocket;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Pattern;

/**
 * Anonymous Roam startup performance reporter (wire schema v1).
 *
 * Privacy / consent contract (see startup-metrics/CONTRACT.md):
 *  - Default consent state is "unset" (off): no queue, no disk writes for events, no network.
 *  - Only version, metric, startup kind, result enum and fixed stage timings leave the app.
 *    No chat/files/keys/model/Android version/IP/timestamps/device or install identifiers.
 *  - After explicit consent, events are queued in app-private storage and uploaded on a
 *    single daemon worker thread, never blocking startup or the calling thread.
 *  - While state is "unset" (before the first consent decision), the latest event per
 *    metric for the current process is held in memory only. If the user grants consent
 *    during this process, those current-launch events are queued and uploaded; nothing
 *    is persisted before consent and earlier processes are never reported retroactively.
 *  - setConsent(false) persists "denied" and removes the local queue synchronously.
 *  - Retries reuse the event body (and its random nonce) so the server dedups them.
 *
 * Pure Java 8 (no Android imports) so host JVM tests can exercise it directly.
 */
public final class StartupMetricsClient {
    public static final String CONSENT_UNSET = "unset";
    public static final String CONSENT_GRANTED = "granted";
    public static final String CONSENT_DENIED = "denied";

    public static final String METRIC_STARTUP = "startup";
    public static final String METRIC_INSTANT = "instant";
    public static final String METRIC_PI_HOME = "pi_home";
    public static final String METRIC_CODING_INPUT = "coding_input";
    public static final String METRIC_CODING_SEND = "coding_send";

    private static final int SCHEMA = 1;
    private static final int MAX_BODY_BYTES = 2048;
    private static final long MAX_MS = 3600000L;
    private static final int MAX_QUEUE = 12;
    private static final long MAX_AGE_MS = 7L * 24L * 3600L * 1000L;
    private static final int MAX_STAGED = 8;
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 4000;
    private static final long FLUSH_BUDGET_MS = 15000L;
    private static final int MAX_QUEUE_FILE_BYTES = 4096;
    private static final Pattern APP_VERSION_RE = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){1,3}$");
    private static final Pattern QUEUE_FILE_RE = Pattern.compile("^q-(\\d{13})-([0-9a-f]{16})\\.json$");
    private static final Pattern CONSENT_RE = Pattern.compile("\"consent\"\\s*:\\s*\"(unset|granted|denied)\"");
    private static final Pattern SCHEMA_RE = Pattern.compile("\"schema\"\\s*:\\s*1(?!\\d)");

    private static final String[] STARTUP_STAGES = {
            "totalMs", "preflightMs", "extractMs", "cleanupMs", "envSyncMs", "spawnMs",
            "httpMs", "webMs", "interactiveMs", "piExtractMs", "piBackupMs", "piApplyMs",
    };
    private static final String[] INSTANT_STAGES = {"instantMs", "waitedMs"};
    private static final String[] PI_HOME_STAGES = {
            "piHomeMs", "handoffMs", "waitedMs", "preflightMs", "extractMs", "cleanupMs",
            "envSyncMs", "spawnMs", "httpMs", "webMs", "piExtractMs", "piBackupMs", "piApplyMs",
    };
    private static final String[] CODING_INPUT_STAGES = {"codingInputMs", "waitedMs"};
    private static final String[] CODING_SEND_STAGES = {"codingSendMs", "waitedMs"};

    private static final Set<String> KINDS = new HashSet<String>(Arrays.asList(
            "first_install", "update", "cold_reuse", "hot_resume", "unknown"));
    private static final Set<String> LEGACY_RESULTS = new HashSet<String>(Arrays.asList(
            "interactive", "ready", "failed", "timeout", "stopped", "incomplete", "unknown"));
    private static final Set<String> NEW_RESULTS = new HashSet<String>(Arrays.asList(
            "ok", "failed", "timeout", "stopped", "incomplete", "unknown"));
    private static final Set<String> METRICS = new HashSet<String>(Arrays.asList(
            METRIC_STARTUP, METRIC_INSTANT, METRIC_PI_HOME, METRIC_CODING_INPUT, METRIC_CODING_SEND));

    /** All possible stage values. Unused stages stay -1 (unmeasured). */
    public static final class Stages {
        public long totalMs = -1L;
        public long preflightMs = -1L;
        public long extractMs = -1L;
        public long cleanupMs = -1L;
        public long envSyncMs = -1L;
        public long spawnMs = -1L;
        public long httpMs = -1L;
        public long webMs = -1L;
        public long interactiveMs = -1L;
        public long piExtractMs = -1L;
        public long piBackupMs = -1L;
        public long piApplyMs = -1L;
        public long instantMs = -1L;
        public long piHomeMs = -1L;
        public long handoffMs = -1L;
        public long waitedMs = -1L;
        public long codingInputMs = -1L;
        public long codingSendMs = -1L;

        public Stages() {}

        public Stages copy() {
            Stages s = new Stages();
            s.totalMs = totalMs;
            s.preflightMs = preflightMs;
            s.extractMs = extractMs;
            s.cleanupMs = cleanupMs;
            s.envSyncMs = envSyncMs;
            s.spawnMs = spawnMs;
            s.httpMs = httpMs;
            s.webMs = webMs;
            s.interactiveMs = interactiveMs;
            s.piExtractMs = piExtractMs;
            s.piBackupMs = piBackupMs;
            s.piApplyMs = piApplyMs;
            s.instantMs = instantMs;
            s.piHomeMs = piHomeMs;
            s.handoffMs = handoffMs;
            s.waitedMs = waitedMs;
            s.codingInputMs = codingInputMs;
            s.codingSendMs = codingSendMs;
            return s;
        }

        long value(String key) {
            if ("totalMs".equals(key)) return totalMs;
            if ("preflightMs".equals(key)) return preflightMs;
            if ("extractMs".equals(key)) return extractMs;
            if ("cleanupMs".equals(key)) return cleanupMs;
            if ("envSyncMs".equals(key)) return envSyncMs;
            if ("spawnMs".equals(key)) return spawnMs;
            if ("httpMs".equals(key)) return httpMs;
            if ("webMs".equals(key)) return webMs;
            if ("interactiveMs".equals(key)) return interactiveMs;
            if ("piExtractMs".equals(key)) return piExtractMs;
            if ("piBackupMs".equals(key)) return piBackupMs;
            if ("piApplyMs".equals(key)) return piApplyMs;
            if ("instantMs".equals(key)) return instantMs;
            if ("piHomeMs".equals(key)) return piHomeMs;
            if ("handoffMs".equals(key)) return handoffMs;
            if ("waitedMs".equals(key)) return waitedMs;
            if ("codingInputMs".equals(key)) return codingInputMs;
            if ("codingSendMs".equals(key)) return codingSendMs;
            return -1L;
        }
    }

    /** Outcome of one queue/upload pass. */
    public static final class UploadResult {
        public final int sent;
        public final int dropped;
        public final int failed;
        public final int pending;
        public final boolean skipped;
        public final String code;

        public UploadResult(int sent, int dropped, int failed, int pending, boolean skipped, String code) {
            this.sent = sent;
            this.dropped = dropped;
            this.failed = failed;
            this.pending = pending;
            this.skipped = skipped;
            this.code = code == null ? "unknown" : code;
        }

        public static UploadResult skipped(String code) {
            return new UploadResult(0, 0, 0, 0, true, code);
        }

        @Override
        public String toString() {
            return "UploadResult{sent=" + sent + ",dropped=" + dropped + ",failed=" + failed
                    + ",pending=" + pending + ",skipped=" + skipped + ",code=" + code + "}";
        }
    }

    /** Transport seam for tests; production uses the default HttpURLConnection transport. */
    public interface Transport {
        Response send(String url, byte[] body, String appVersion) throws IOException;

        final class Response {
            public final int status;
            public Response(int status) { this.status = status; }
        }
    }

    private final File dir;
    private final File stateFile;
    private final File queueDir;
    private final String endpointUrl;
    private final String appVersion;
    private final int versionCode;
    private final Transport transport;
    private final SecureRandom random = new SecureRandom();
    private final Object lock = new Object();
    private final ExecutorService executor;

    private boolean loaded = false;
    private String consent = CONSENT_UNSET;
    private long consentGeneration = 0L;
    private final List<File> queueFiles = new ArrayList<File>();
    private final Map<String, StagedEvent> staged = new HashMap<String, StagedEvent>();

    private static final class StagedEvent {
        final String metric;
        final String kind;
        final String result;
        final Stages stages;
        final long createdAtMs;

        StagedEvent(String metric, String kind, String result, Stages stages, long createdAtMs) {
            this.metric = metric;
            this.kind = kind;
            this.result = result;
            this.stages = stages.copy();
            this.createdAtMs = createdAtMs;
        }
    }

    private static final class EventDraft {
        final String metric;
        final String kind;
        final String result;
        final Stages stages;

        EventDraft(String metric, String kind, String result, Stages stages) {
            this.metric = metric;
            this.kind = kind;
            this.result = result;
            this.stages = stages == null ? new Stages() : stages.copy();
        }
    }

    public StartupMetricsClient(File dir, String endpointUrl, String appVersion, int versionCode) {
        this(dir, endpointUrl, appVersion, versionCode, null);
    }

    public StartupMetricsClient(File dir, String endpointUrl, String appVersion, int versionCode,
                                Transport transport) {
        if (dir == null) throw new IllegalArgumentException("dir required");
        if (appVersion == null || !APP_VERSION_RE.matcher(appVersion).matches()) {
            throw new IllegalArgumentException("invalid appVersion");
        }
        if (versionCode < 1 || versionCode > 999999) {
            throw new IllegalArgumentException("invalid versionCode");
        }
        validateEndpoint(endpointUrl);
        this.dir = dir;
        this.stateFile = new File(dir, "state.json");
        this.queueDir = new File(dir, "queue");
        this.endpointUrl = endpointUrl;
        this.appVersion = appVersion;
        this.versionCode = versionCode;
        this.transport = transport != null ? transport : new HttpUrlTransport();
        this.executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "roam-startup-metrics");
                t.setDaemon(true);
                return t;
            }
        });
    }

    private static void validateEndpoint(String endpointUrl) {
        if (endpointUrl == null) throw new IllegalArgumentException("endpoint required");
        URI uri;
        try {
            uri = new URI(endpointUrl);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid endpoint");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        String host = uri.getHost();
        if (host == null || host.length() == 0) throw new IllegalArgumentException("invalid endpoint host");
        if (uri.getUserInfo() != null) throw new IllegalArgumentException("endpoint must not contain credentials");
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("endpoint must not contain query or fragment");
        }
        boolean loopback = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)
                || "[::1]".equals(host) || "::1".equals(host);
        if ("https".equals(scheme)) return;
        if ("http".equals(scheme) && loopback) return;
        throw new IllegalArgumentException("endpoint must use https (loopback http allowed for tests)");
    }

    // ---- consent & queue management ----

    public String getConsentState() {
        synchronized (lock) {
            ensureLoadedLocked();
            return consent;
        }
    }

    public boolean isConsentGranted() {
        return CONSENT_GRANTED.equals(getConsentState());
    }

    public boolean needsConsentPrompt() {
        return CONSENT_UNSET.equals(getConsentState());
    }

    public int pendingCount() {
        synchronized (lock) {
            ensureLoadedLocked();
            return queueFiles.size();
        }
    }

    /**
     * Grant or deny/revoke consent. Persists state synchronously. Granting moves any
     * current-process staged (pre-consent) events into the queue and starts a
     * background flush; revoking deletes the queue synchronously and prevents
     * further uploads. Network work always happens on the worker thread.
     */
    public boolean setConsent(boolean enabled) {
        boolean shouldFlush = false;
        boolean ok;
        synchronized (lock) {
            ensureLoadedLocked();
            if (enabled) {
                if (CONSENT_GRANTED.equals(consent)) {
                    shouldFlush = true;
                    return true;
                }
                ok = writeStateLocked(CONSENT_GRANTED);
                if (!ok) return false;
                consent = CONSENT_GRANTED;
                consentGeneration++;
                // Current-process events recorded before the first decision become eligible now;
                // nothing from earlier processes is ever persisted or reported retroactively.
                moveStagedToQueueLocked();
                shouldFlush = true;
            } else {
                ok = writeStateLocked(CONSENT_DENIED);
                consent = CONSENT_DENIED;
                consentGeneration++;
                clearQueueLocked();
                staged.clear();
            }
        }
        if (shouldFlush) submitUploadTask();
        return ok;
    }

    public void clearPending() {
        synchronized (lock) {
            ensureLoadedLocked();
            clearQueueLocked();
            staged.clear();
            consentGeneration++;
        }
    }

    // ---- recording API ----

    /** Legacy full-startup event (StartupTrace -> metric "startup"). Non-blocking. */
    public Future<UploadResult> recordStartupAsync(StartupTrace trace, String result) {
        if (trace == null) return completed(UploadResult.skipped("invalid"));
        String kind = validKindOrUnknown(trace.kind);
        String res = LEGACY_RESULTS.contains(result) ? result : normalizeResult(result);
        Stages s = new Stages();
        s.totalMs = trace.totalMs;
        s.preflightMs = trace.preflightMs;
        s.extractMs = trace.extractMs;
        s.cleanupMs = trace.cleanupMs;
        s.envSyncMs = trace.envSyncMs;
        s.spawnMs = trace.spawnMs;
        s.httpMs = trace.httpMs;
        s.webMs = trace.webMs;
        s.interactiveMs = trace.interactiveMs;
        s.piExtractMs = trace.piExtractMs;
        s.piBackupMs = trace.piBackupMs;
        s.piApplyMs = trace.piApplyMs;
        return recordEventAsync(METRIC_STARTUP, kind, res, s);
    }

    /**
     * Record one metric event asynchronously: validate + local queue write + background
     * upload happen on the worker thread; never blocks the caller and never throws.
     */
    public Future<UploadResult> recordEventAsync(String metric, String kind, String result, Stages stages) {
        final EventDraft draft = validateDraft(metric, kind, result, stages);
        if (draft == null) return completed(UploadResult.skipped("invalid"));
        try {
            return executor.submit(new Callable<UploadResult>() {
                @Override
                public UploadResult call() {
                    return enqueueAndMaybeUpload(draft, true);
                }
            });
        } catch (RuntimeException e) {
            return completed(UploadResult.skipped("closed"));
        }
    }

    /**
     * Record one metric event with synchronous local queue write only (no network on
     * the caller thread; a background flush is scheduled). Use from onStop/onDestroy
     * or other exit hooks where the process might be killed right after returning.
     */
    public void recordEventNow(String metric, String kind, String result, Stages stages) {
        try {
            EventDraft draft = validateDraft(metric, kind, result, stages);
            if (draft == null) return;
            UploadResult r = enqueueOnly(draft);
            if ("enqueued".equals(r.code) || "staged".equals(r.code)) {
                // staged means unset; no network until consent.
                if ("enqueued".equals(r.code)) submitUploadTask();
            }
        } catch (Throwable ignored) {
            // Never break app lifecycle callbacks because of metrics.
        }
    }

    /** Flush pending queue if consent is granted; non-blocking. */
    public Future<UploadResult> flushAsync() {
        try {
            return executor.submit(new Callable<UploadResult>() {
                @Override
                public UploadResult call() {
                    return uploadPass();
                }
            });
        } catch (RuntimeException e) {
            return completed(UploadResult.skipped("closed"));
        }
    }

    public void close() {
        try {
            executor.shutdownNow();
        } catch (Throwable ignored) {}
    }

    public static String normalizeResult(String raw) {
        return LEGACY_RESULTS.contains(raw) ? raw : "unknown";
    }

    // ---- internals ----

    private static Future<UploadResult> completed(final UploadResult value) {
        FutureTask<UploadResult> task = new FutureTask<UploadResult>(new Callable<UploadResult>() {
            @Override
            public UploadResult call() {
                return value;
            }
        });
        task.run();
        return task;
    }

    private void submitUploadTask() {
        try {
            executor.submit(new Callable<UploadResult>() {
                @Override
                public UploadResult call() {
                    return uploadPass();
                }
            });
        } catch (RuntimeException ignored) {}
    }

    private static String validKindOrUnknown(String kind) {
        return KINDS.contains(kind) ? kind : "unknown";
    }

    private static boolean resultAllowed(String metric, String result) {
        if (result == null) return false;
        if (METRIC_STARTUP.equals(metric)) return LEGACY_RESULTS.contains(result);
        return NEW_RESULTS.contains(result);
    }

    private static String[] stageKeysForMetric(String metric) {
        if (METRIC_STARTUP.equals(metric)) return STARTUP_STAGES;
        if (METRIC_INSTANT.equals(metric)) return INSTANT_STAGES;
        if (METRIC_PI_HOME.equals(metric)) return PI_HOME_STAGES;
        if (METRIC_CODING_INPUT.equals(metric)) return CODING_INPUT_STAGES;
        if (METRIC_CODING_SEND.equals(metric)) return CODING_SEND_STAGES;
        return null;
    }

    private static EventDraft validateDraft(String metric, String kind, String result, Stages stages) {
        if (!METRICS.contains(metric)) return null;
        String k = validKindOrUnknown(kind);
        if (!resultAllowed(metric, result)) return null;
        return new EventDraft(metric, k, result, stages == null ? new Stages() : stages);
    }

    private static long sanitizeMs(long value) {
        if (value < 0) return -1L;
        return Math.min(value, MAX_MS);
    }

    private String nextNonce() {
        byte[] bytes = new byte[8];
        random.nextBytes(bytes);
        char[] hex = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(16);
        for (byte b : bytes) {
            int v = b & 0xff;
            sb.append(hex[v >>> 4]).append(hex[v & 0x0f]);
        }
        return sb.toString();
    }

    private String buildEventJson(EventDraft draft, String nonce) {
        String[] stageKeys = stageKeysForMetric(draft.metric);
        if (stageKeys == null) return null;
        StringBuilder sb = new StringBuilder(320);
        sb.append("{\"schema\":").append(SCHEMA);
        sb.append(",\"metric\":\"").append(draft.metric).append('"');
        sb.append(",\"appVersion\":\"").append(appVersion).append('"');
        sb.append(",\"versionCode\":").append(versionCode);
        sb.append(",\"kind\":\"").append(draft.kind).append('"');
        sb.append(",\"result\":\"").append(draft.result).append('"');
        sb.append(",\"stages\":{");
        for (int i = 0; i < stageKeys.length; i++) {
            if (i > 0) sb.append(',');
            String key = stageKeys[i];
            sb.append('"').append(key).append("\":").append(sanitizeMs(draft.stages.value(key)));
        }
        sb.append("},\"nonce\":\"").append(nonce).append("\"}");
        return sb.toString();
    }

    private void ensureLoadedLocked() {
        if (loaded) return;
        loaded = true;
        String loadedConsent = CONSENT_UNSET;
        try {
            if (stateFile.isFile() && stateFile.length() <= 512) {
                byte[] raw = readSmall(stateFile);
                if (raw != null) {
                    String text = new String(raw, StandardCharsets.UTF_8);
                    java.util.regex.Matcher m = CONSENT_RE.matcher(text);
                    if (SCHEMA_RE.matcher(text).find() && m.find()) {
                        String value = m.group(1);
                        if (CONSENT_GRANTED.equals(value) || CONSENT_DENIED.equals(value)
                                || CONSENT_UNSET.equals(value)) {
                            loadedConsent = value;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            loadedConsent = CONSENT_UNSET;
        }
        consent = loadedConsent;
        queueFiles.clear();
        if (CONSENT_GRANTED.equals(consent)) {
            loadQueueLocked();
        } else {
            clearQueueLocked();
        }
    }

    private void loadQueueLocked() {
        File[] files;
        try {
            files = queueDir.listFiles();
        } catch (Throwable ignored) {
            files = null;
        }
        if (files == null) return;
        long nowMs = System.currentTimeMillis();
        List<File> valid = new ArrayList<File>();
        for (File f : files) {
            String name = f.getName();
            if (name.startsWith(".tmp-")) {
                try { f.delete(); } catch (Throwable ignored) {}
                continue;
            }
            java.util.regex.Matcher m = QUEUE_FILE_RE.matcher(name);
            if (!m.matches()) continue;
            if (!f.isFile()) continue;
            long queuedAt;
            try {
                queuedAt = Long.parseLong(m.group(1));
            } catch (NumberFormatException e) {
                try { f.delete(); } catch (Throwable ignored) {}
                continue;
            }
            if (queuedAt > nowMs + 24L * 3600L * 1000L || nowMs - queuedAt > MAX_AGE_MS
                    || f.length() > MAX_QUEUE_FILE_BYTES) {
                try { f.delete(); } catch (Throwable ignored) {}
                continue;
            }
            valid.add(f);
        }
        Collections.sort(valid, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        while (valid.size() > MAX_QUEUE) {
            File oldest = valid.remove(0);
            try { oldest.delete(); } catch (Throwable ignored) {}
        }
        queueFiles.addAll(valid);
    }

    private boolean writeStateLocked(String value) {
        try {
            ensureDir(dir);
            String json = "{\"schema\":1,\"consent\":\"" + value + "\"}\n";
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            File tmp = new File(dir, ".state.tmp-" + nextNonce());
            writeFile(tmp, bytes);
            moveAtomic(tmp, stateFile);
            restrictPermissions(stateFile);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void moveStagedToQueueLocked() {
        if (staged.isEmpty()) return;
        List<StagedEvent> events = new ArrayList<StagedEvent>(staged.values());
        Collections.sort(events, new Comparator<StagedEvent>() {
            @Override
            public int compare(StagedEvent a, StagedEvent b) {
                return a.createdAtMs < b.createdAtMs ? -1 : (a.createdAtMs > b.createdAtMs ? 1 : 0);
            }
        });
        staged.clear();
        for (StagedEvent ev : events) {
            EventDraft draft = new EventDraft(ev.metric, ev.kind, ev.result, ev.stages);
            writeQueueEventLocked(draft, ev.createdAtMs);
        }
    }

    private boolean writeQueueEventLocked(EventDraft draft, long queuedAtMs) {
        try {
            String nonce = nextNonce();
            String body = buildEventJson(draft, nonce);
            if (body == null) return false;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_BODY_BYTES) return false;
            ensureDir(dir);
            ensureDir(queueDir);
            long ts = Math.max(1L, queuedAtMs);
            String name = String.format(java.util.Locale.US, "q-%013d-%s.json", ts, nonce);
            File target = new File(queueDir, name);
            File tmp = new File(queueDir, ".tmp-" + nonce);
            writeFile(tmp, bytes);
            moveAtomic(tmp, target);
            restrictPermissions(target);
            queueFiles.add(target);
            Collections.sort(queueFiles, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareTo(b.getName());
                }
            });
            while (queueFiles.size() > MAX_QUEUE) {
                File oldest = queueFiles.remove(0);
                try { oldest.delete(); } catch (Throwable ignored) {}
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private UploadResult enqueueOnly(EventDraft draft) {
        synchronized (lock) {
            ensureLoadedLocked();
            if (CONSENT_DENIED.equals(consent)) {
                return UploadResult.skipped("consent_off");
            }
            if (CONSENT_UNSET.equals(consent)) {
                if (staged.size() >= MAX_STAGED && !staged.containsKey(draft.metric)) {
                    return UploadResult.skipped("staged_full");
                }
                staged.put(draft.metric, new StagedEvent(draft.metric, draft.kind, draft.result,
                        draft.stages, System.currentTimeMillis()));
                return new UploadResult(0, 0, 0, 0, true, "staged");
            }
            boolean ok = writeQueueEventLocked(draft, System.currentTimeMillis());
            if (!ok) return new UploadResult(0, 0, 0, queueFiles.size(), true, "io_error");
            return new UploadResult(0, 0, 0, queueFiles.size(), false, "enqueued");
        }
    }

    private UploadResult enqueueAndMaybeUpload(EventDraft draft, boolean upload) {
        UploadResult enqueued = enqueueOnly(draft);
        if (!upload) return enqueued;
        if ("enqueued".equals(enqueued.code)) {
            UploadResult pass = uploadPass();
            // Preserve whether the local enqueue succeeded; pass carries counts/pending.
            return new UploadResult(pass.sent, pass.dropped, pass.failed, pass.pending,
                    pass.skipped && enqueued.skipped, pass.code);
        }
        if ("staged".equals(enqueued.code)) {
            return new UploadResult(0, 0, 0, 0, true, "staged");
        }
        return enqueued;
    }

    private UploadResult uploadPass() {
        long gen;
        List<File> snapshot;
        synchronized (lock) {
            ensureLoadedLocked();
            if (!CONSENT_GRANTED.equals(consent)) {
                return UploadResult.skipped(CONSENT_UNSET.equals(consent) ? "consent_unset" : "consent_off");
            }
            gen = consentGeneration;
            if (queueFiles.isEmpty()) return new UploadResult(0, 0, 0, 0, true, "empty");
            snapshot = new ArrayList<File>(queueFiles);
        }
        long deadline = System.currentTimeMillis() + FLUSH_BUDGET_MS;
        int sent = 0, dropped = 0, failed = 0;
        String code = "ok";
        for (File f : snapshot) {
            if (System.currentTimeMillis() > deadline) {
                code = "budget";
                break;
            }
            synchronized (lock) {
                if (!CONSENT_GRANTED.equals(consent) || consentGeneration != gen) {
                    return new UploadResult(sent, dropped, failed, queueFiles.size(), false, "stopped");
                }
                if (!queueFiles.contains(f)) continue;
            }
            byte[] body;
            try {
                if (f.length() > MAX_QUEUE_FILE_BYTES || f.length() <= 0) {
                    removeQueueFile(f, gen);
                    dropped++;
                    continue;
                }
                body = readSmall(f);
                if (body == null || body.length > MAX_BODY_BYTES) {
                    removeQueueFile(f, gen);
                    dropped++;
                    continue;
                }
            } catch (Throwable e) {
                removeQueueFile(f, gen);
                dropped++;
                continue;
            }
            synchronized (lock) {
                if (!CONSENT_GRANTED.equals(consent) || consentGeneration != gen) {
                    return new UploadResult(sent, dropped, failed, queueFiles.size(), false, "stopped");
                }
            }
            int status;
            try {
                Transport.Response response = transport.send(endpointUrl, body, appVersion);
                status = response == null ? 0 : response.status;
            } catch (Throwable e) {
                failed++;
                code = "network_error";
                break;
            }
            synchronized (lock) {
                if (!CONSENT_GRANTED.equals(consent) || consentGeneration != gen) {
                    return new UploadResult(sent, dropped, failed, queueFiles.size(), false, "stopped");
                }
                if (status >= 200 && status < 300) {
                    deleteQueueFileLocked(f);
                    sent++;
                } else if (status == 408 || status == 429 || status >= 500 || status < 400) {
                    failed++;
                    code = "http_" + status;
                    break;
                } else {
                    // Other 4xx: permanent rejection, drop so it never retries forever.
                    deleteQueueFileLocked(f);
                    dropped++;
                }
            }
        }
        int pending;
        synchronized (lock) {
            pending = queueFiles.size();
        }
        return new UploadResult(sent, dropped, failed, pending, false, code);
    }

    private boolean removeQueueFile(File f, long gen) {
        synchronized (lock) {
            if (consentGeneration != gen) return false;
            deleteQueueFileLocked(f);
            return true;
        }
    }

    private void deleteQueueFileLocked(File f) {
        queueFiles.remove(f);
        try { f.delete(); } catch (Throwable ignored) {}
    }

    private void clearQueueLocked() {
        for (File f : new ArrayList<File>(queueFiles)) {
            try { f.delete(); } catch (Throwable ignored) {}
        }
        queueFiles.clear();
        try {
            File[] files = queueDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    String name = f.getName();
                    if (QUEUE_FILE_RE.matcher(name).matches() || name.startsWith(".tmp-")) {
                        try { f.delete(); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            File[] leftovers = dir.listFiles();
            if (leftovers != null) {
                for (File f : leftovers) {
                    if (f.getName().startsWith(".state.tmp-")) {
                        try { f.delete(); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void ensureDir(File d) throws IOException {
        if (!d.exists() && !d.mkdirs() && !d.isDirectory()) throw new IOException("mkdir failed");
        if (!d.isDirectory()) throw new IOException("not directory");
        try {
            d.setReadable(true, true);
            d.setWritable(true, true);
            d.setExecutable(true, true);
        } catch (Throwable ignored) {}
    }

    private static void writeFile(File file, byte[] bytes) throws IOException {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(bytes);
            out.flush();
        } finally {
            try { out.close(); } catch (IOException ignored) {}
        }
    }

    private static void moveAtomic(File from, File to) throws IOException {
        try {
            Files.move(from.toPath(), to.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // Fallback for filesystems that reject ATOMIC_MOVE with another IOException.
            if (from.renameTo(to)) return;
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void restrictPermissions(File file) {
        try {
            file.setReadable(true, true);
            file.setWritable(true, true);
            file.setExecutable(false, false);
        } catch (Throwable ignored) {}
    }

    private static byte[] readSmall(File file) {
        if (file == null || !file.isFile()) return null;
        FileInputStream in = null;
        try {
            long len = file.length();
            if (len <= 0 || len > MAX_QUEUE_FILE_BYTES) return null;
            in = new FileInputStream(file);
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) len);
            byte[] buf = new byte[512];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > MAX_QUEUE_FILE_BYTES) return null;
            }
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) {}
            }
        }
    }

    /** Default Android/Java HTTPS transport; sends only the allowlisted JSON body. */
    static final class HttpUrlTransport implements Transport {
        @Override
        public Response send(String url, byte[] body, String appVersion) throws IOException {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setDoInput(true);
                conn.setUseCaches(false);
                conn.setInstanceFollowRedirects(false);
                conn.setFixedLengthStreamingMode(body.length);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("Cache-Control", "no-store");
                conn.setRequestProperty("User-Agent", "RoamPocket/" + appVersion);
                OutputStream out = conn.getOutputStream();
                try {
                    out.write(body);
                    out.flush();
                } finally {
                    try { out.close(); } catch (IOException ignored) {}
                }
                int status = conn.getResponseCode();
                InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (in != null) {
                    try {
                        byte[] buf = new byte[128];
                        int total = 0;
                        int n;
                        while (total < 512 && (n = in.read(buf, 0, Math.min(buf.length, 512 - total))) > 0) {
                            total += n;
                        }
                    } finally {
                        try { in.close(); } catch (IOException ignored) {}
                    }
                }
                return new Response(status);
            } finally {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
    }
}
