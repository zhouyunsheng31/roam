import app.roam.pocket.BuiltinPluginBackup;
import app.roam.pocket.DiagnosticReport;
import app.roam.pocket.FileChooserPolicy;
import app.roam.pocket.HardlinkProbe;
import app.roam.pocket.HomeSeeder;
import app.roam.pocket.HttpProbe;
import app.roam.pocket.PiScripts;
import app.roam.pocket.StartupLog;
import app.roam.pocket.StartupMetricsClient;
import app.roam.pocket.JsonUtil;
import app.roam.pocket.LocalWebScripts;
import app.roam.pocket.MiniJson;
import app.roam.pocket.Link2SymlinkPolicy;
import app.roam.pocket.PayloadPolicy;
import app.roam.pocket.PiComponentUpgrade;
import app.roam.pocket.ProcessProbe;
import app.roam.pocket.RuntimeDiagnostics;
import app.roam.pocket.StartupTrace;
import app.roam.pocket.StatusSnapshot;
import app.roam.pocket.TarExtractor;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Host JVM tests for the Android app's pure-Java runtime pieces (no device needed). */
public final class RunHostTests {
    private static int passed = 0;
    private static int failed = 0;

    private static void check(boolean cond, String name) {
        if (cond) {
            passed++;
            System.out.println("PASS  " + name);
        } else {
            failed++;
            System.out.println("FAIL  " + name);
        }
    }

    public static void main(String[] args) throws Exception {
        String workDir = args.length > 0 ? args[0] : "/tmp/roam-host-tests";
        String payloadGz = args.length > 1 ? args[1] : "";
        File work = new File(workDir);
        workDirForBridge = new File(work, "bridge.json").getAbsolutePath();
        if (work.exists()) deleteTree(work.toPath());
        if (!work.mkdirs()) throw new IOException("cannot create test dir");

        testJsonUtil();
        testHardlinkProbe(work);
        testRuntimeContractJson(work);
        testBridgeJson();
        testHttpProbe();
        testDiagnosticsSignals();
        testDiagnosticsStages();
        testStartupTrace();
        testDiagnosticReport();
        StartupLog log = new StartupLog();
        log.record("activity-create");
        log.record("web-empty");
        log.record("web-empty");
        log.record("http://127.0.0.1/owner/#SECRET");
        String waiting = log.report();
        check(waiting.contains("activity-create") && waiting.contains("web-empty")
                && waiting.indexOf("web-empty") == waiting.lastIndexOf("web-empty")
                && !waiting.contains("SECRET"), "copy during startup: fixed events without URLs or repeated polls");
        log.browserError(42, "SyntaxError: Unexpected token SECRET http://127.0.0.1/");
        log.browserError(9, "SECRET is not a function");
        log.browserError(0, null);
        check(log.report().contains("line=42 kind=syntax") && log.report().contains("line=9 kind=missing-method")
                && !log.report().contains("SECRET"), "only fixed browser error codes are copied");
        log.record("web-error code=-2");
        log.record("retry");
        log.record("home-rendered");
        check(log.report().contains("web-error code=-2") && log.report().contains("home-rendered"),
                "failure and subsequent success are both retained");
        testProcessProbe(work);
        testUpgradePolicy();
        testHomeSeeder(work);
        testBuiltinPluginBackup(work);
        testPiComponentUpgrade(work);
        testUpgradeSafetyRegressions(work);
        testFileChooserPolicy();
        testJsonAndStartupFields();
        testJsSyntax(work);
        testStartupMetricsConsentPaths(work);
        testTarExtractorFixtures(work);
        if (!payloadGz.isEmpty()) testRealPayload(payloadGz, work);

        System.out.println("HOST TESTS: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    private static void testJsonUtil() {
        String s = JsonUtil.escape("a\"b\\c\nd<e>&\u2028");
        check(s.startsWith("\"") && s.endsWith("\""), "JsonUtil.escape wraps string");
        check(s.contains("\\\"") && s.contains("\\\\") && s.contains("\\n"), "JsonUtil.escape special chars");
        check(!s.contains("<") && !s.contains(">") && !s.contains("&"), "JsonUtil.escape escapes HTML-sensitive chars");
        check(JsonUtil.clean("  a \n b  ", 80).equals("a b"), "JsonUtil.clean collapses whitespace");
        check(JsonUtil.clean("abcdefghij", 5).endsWith("…"), "JsonUtil.clean truncates with ellipsis");
    }

    private static StatusSnapshot sampleSnapshot() {
        StatusSnapshot.Builder b = new StatusSnapshot.Builder();
        b.phase = StatusSnapshot.Phase.READY;
        b.detail = "Pi Roam 已就绪 · 127.0.0.1:8799";
        b.prootState = "running";
        b.rootfsPath = "/data/user/0/app.roam.pocket/files/rootfs";
        b.appVersion = "0.1.0";
        b.platformApiLevel = 35;
        b.platformRelease = "15";
        b.platformManufacturer = "Google";
        b.platformModel = "Pixel 8";
        b.payloadReady = true;
        b.prootInstalled = true;
        b.rootfsReady = true;
        b.processAlive = true;
        b.httpReachable = true;
        b.httpStatus = 200;
        b.port = 8799;
        b.prootPid = 4321;
        b.extractPercent = 100;
        b.startedAtMs = 1798296000000L;
        b.updatedAtMs = 1798296060000L;
        b.grantedPermissions = new ArrayList<String>(Arrays.asList("internet", "network_state", "foreground_service"));
        b.deniedPermissions = new ArrayList<String>(Arrays.asList("notifications", "sms", "location"));
        b.boundaries = new ArrayList<String>(Arrays.asList("命令只在 PRoot rootfs 内执行", "不读取短信"));
        return b.build();
    }

    private static void testHardlinkProbe(File work) {
        File dir = new File(work, "hardlink-probe");
        check(HardlinkProbe.supportsHardlinks(dir) && dir.isDirectory(),
                "hardlink probe succeeds on a writable local filesystem");
        String[] left = dir.list();
        check(left != null && left.length == 0,
                "hardlink probe leaves no temp files behind");
        check(!HardlinkProbe.supportsHardlinks(new File("/proc/roam-no-such-dir")),
                "hardlink probe reports failure on an unwritable/nonexistent path");
        check(!HardlinkProbe.supportsHardlinks(null),
                "hardlink probe rejects null directory");
        check(Link2SymlinkPolicy.useLink2Symlink(true, null, true),
                "link policy: existing env without marker keeps --link2symlink (compat)");
        check(Link2SymlinkPolicy.useLink2Symlink(true, null, false),
                "link policy: existing env without marker keeps --link2symlink even without native links");
        check(Link2SymlinkPolicy.useLink2Symlink(true, "on\n", true),
                "link policy: existing env marked on keeps --link2symlink");
        check(!Link2SymlinkPolicy.useLink2Symlink(true, "off\n", true),
                "link policy: fresh-created env marked off reuses native hardlinks while probe passes");
        check(Link2SymlinkPolicy.useLink2Symlink(true, "off\n", false),
                "link policy: marked-off env falls back to --link2symlink when probe fails");
        check(!Link2SymlinkPolicy.useLink2Symlink(false, null, true)
                        && "off\n".equals(Link2SymlinkPolicy.markerText(false)),
                "link policy: fresh env uses native hardlinks when probed ok and records off");
        check(Link2SymlinkPolicy.useLink2Symlink(false, null, false)
                        && "on\n".equals(Link2SymlinkPolicy.markerText(true)),
                "link policy: fresh env without native hardlinks enables --link2symlink and records on");
    }

    private static void testRuntimeContractJson(File work) throws Exception {
        StatusSnapshot snap = sampleSnapshot();
        String json = snap.toRuntimeFileJson();
        long now = System.currentTimeMillis();
        check(StatusSnapshot.hasLiveHeartbeat(json, now), "update resumes a recently ready runtime");
        check(!StatusSnapshot.hasLiveHeartbeat(json, now + StatusSnapshot.TTL_MS), "expired runtime stays stopped");
        check(!StatusSnapshot.hasLiveHeartbeat(null, now) && !StatusSnapshot.hasLiveHeartbeat("{", now),
                "missing or incomplete heartbeat never starts a server");
        check(json.length() < 64 * 1024, "runtime JSON is under 64 KiB");
        check(json.contains("\"schemaVersion\":1"), "runtime JSON schemaVersion=1");
        check(json.contains("\"ttlMs\":15000"), "runtime JSON ttlMs=15000");
        check(json.contains("\"observedAt\":\"20"), "runtime JSON has ISO observedAt");
        check(json.contains("\"os\":\"android\""), "runtime JSON platform.os=android");
        check(json.contains("\"phase\":\"ready\""), "runtime JSON phase=ready");
        check(json.contains("\"state\":\"running\"") && json.contains("\"pid\":4321"), "runtime JSON proot state+pid");
        check(json.contains("\"cwd\":\"/root\""), "runtime JSON cwd=/root");
        check(json.contains("\"id\":\"shell\"") && json.contains("\"id\":\"pi-roam\""), "runtime JSON capabilities");
        check(json.contains("\"granted\":[\"internet\""), "runtime JSON permissions granted");
        check(!json.contains("ownerUrl") && !json.contains("sign-in") && !json.contains("token")
                && !json.contains("logTail") && !json.contains("http://"), "runtime JSON has no owner URL/token/log");
        Files.write(new File(work, "runtime.json").toPath(), json.getBytes(StandardCharsets.UTF_8));

        StatusSnapshot.Builder b = new StatusSnapshot.Builder(snap);
        b.phase = StatusSnapshot.Phase.DEGRADED;
        b.prootState = "stopped";
        b.processAlive = false;
        b.httpReachable = false;
        b.httpStatus = 0;
        b.prootPid = 0;
        b.errorCode = "HTTP_PROBE_FAILED";
        b.detail = "secret? http://127.0.0.1:8799/_pi-roam/sign-in/owner/#SHOULD_NOT_APPEAR";
        String degraded = b.build().toRuntimeFileJson();
        check(!StatusSnapshot.hasLiveHeartbeat(degraded, System.currentTimeMillis()), "update respects a stopped server");
        check(degraded.contains("\"phase\":\"degraded\""), "degraded runtime JSON phase");
        check(degraded.contains("\"state\":\"stopped\""), "degraded runtime JSON proot stopped");
        // detail is never part of the runtime contract file
        check(!degraded.contains("SHOULD_NOT_APPEAR") && !degraded.contains("errorCode"), "runtime JSON excludes detail/errorCode");
        Files.write(new File(work, "runtime-degraded.json").toPath(), degraded.getBytes(StandardCharsets.UTF_8));
    }

    private static String workDirForBridge = "/tmp/roam-host-tests";

    private static void testBridgeJson() throws Exception {
        StatusSnapshot snap = sampleSnapshot();
        StatusSnapshot.Builder b = new StatusSnapshot.Builder(snap);
        b.ownerLinkCaptured = true;
        StartupTrace.Builder sb = new StartupTrace.Builder();
        sb.kind = StartupTrace.KIND_COLD_REUSE;
        sb.totalMs = 4321;
        sb.extractMs = StartupTrace.UNMEASURED;
        sb.cleanupMs = 12;
        b.startup = sb.build();
        String json = b.build().toBridgeJson();
        check(json.contains("\"ownerLinkCaptured\":true"), "bridge JSON exposes only ownerLinkCaptured boolean");
        check(json.contains("\"phase\":\"ready\"") && json.contains("\"httpStatus\":200"), "bridge JSON has real fields");
        check(json.contains("\"startup\":{\"kind\":\"cold_reuse\"")
                        && json.contains("\"totalMs\":4321")
                        && json.contains("\"extractMs\":-1")
                        && json.contains("\"cleanupMs\":12"),
                "bridge JSON carries compact monotonic startup trace");
        check(!json.contains("ownerUrl") && !json.contains("sign-in/owner") && !json.contains("logTail")
                && !json.contains("http://"), "bridge JSON has no owner URL/log/URL");
        check(json.contains("\"lastStartup\":null"), "bridge JSON has null lastStartup before any complete startup");
        StartupTrace.Builder lb = new StartupTrace.Builder();
        lb.kind = StartupTrace.KIND_FIRST_INSTALL;
        lb.appUpdated = false;
        lb.payloadUpdated = true;
        lb.extracted = true;
        lb.interactive = true;
        lb.totalMs = 8765;
        lb.preflightMs = 3;
        lb.extractMs = 7000;
        lb.envSyncMs = 4;
        lb.spawnMs = 5;
        lb.httpMs = 600;
        lb.webMs = 90;
        lb.interactiveMs = 7;
        lb.piExtractMs = 11;
        lb.piBackupMs = 12;
        lb.piApplyMs = 13;
        StatusSnapshot.Builder withLast = new StatusSnapshot.Builder(snap);
        withLast.ownerLinkCaptured = true;
        withLast.startup = sb.build();
        withLast.lastStartup = lb.build();
        String lastJson = withLast.build().toBridgeJson();
        check(lastJson.contains("\"lastStartup\":{\"kind\":\"first_install\"")
                        && lastJson.contains("\"extractMs\":7000")
                        && lastJson.contains("\"piExtractMs\":11")
                        && lastJson.contains("\"piBackupMs\":12")
                        && lastJson.contains("\"piApplyMs\":13")
                        && lastJson.contains("\"interactive\":true"),
                "bridge JSON exposes persisted last complete startup trace with update sub-stages");
        check(!lastJson.contains("ownerUrl") && !lastJson.contains("http://")
                        && !lastJson.contains("sign-in"), "last startup trace carries no credentials/URLs");
        String persisted = lb.build().toPersistedJson("2026-12-27T00:00:00.000Z", "0.2.1");
        check(persisted.contains("\"schema\": 1") && persisted.contains("\"kind\": \"first_install\"")
                        && persisted.contains("\"piBackupMs\":12") && persisted.contains("\"interactive\":true"),
                "persisted last-startup JSON carries complete trace fields");
        check(!persisted.contains("/root") && !persisted.contains("/data")
                        && !persisted.contains("http://") && !persisted.contains("https://")
                        && !persisted.contains("sign-in"),
                "persisted last-startup JSON has no paths/URLs/credentials");
        File persistedFile = new File(new File(workDirForBridge).getParentFile(), "last-startup.json");
        Files.write(persistedFile.toPath(), persisted.getBytes(StandardCharsets.UTF_8));
        Files.write(new File(workDirForBridge).toPath(), lastJson.getBytes(StandardCharsets.UTF_8));
        // Ensure a token-like detail cannot leak through the bridge either; runtime detail is static, but test escaping.
        StatusSnapshot.Builder evil = new StatusSnapshot.Builder(snap);
        evil.detail = "</script><script>alert(1)</script>";
        String evilJson = evil.build().toBridgeJson();
        check(!evilJson.contains("</script>"), "bridge JSON escapes closing script tags");
    }

    private static void testHttpProbe() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new HttpHandler() {
            @Override public void handle(HttpExchange ex) throws IOException {
                byte[] body = "<!doctype html><title>Pi Roam</title>".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/html");
                ex.sendResponseHeaders(200, body.length);
                OutputStream os = ex.getResponseBody();
                os.write(body);
                os.close();
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        try {
            HttpProbe.Result r = HttpProbe.probe("127.0.0.1", port, 1000, 1000);
            check(r.reachable && r.status == 200 && r.piRoam, "HttpProbe detects Pi Roam title");
        } finally {
            server.stop(0);
        }
        HttpProbe.Result dead = HttpProbe.probe("127.0.0.1", port, 300, 300);
        check(!dead.reachable && dead.status == 0, "HttpProbe reports closed port unreachable");

        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        other.createContext("/", ex -> {
            byte[] body = "<html><title>Not Pi</title></html>".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            OutputStream os = ex.getResponseBody(); os.write(body); os.close();
        });
        other.start();
        try {
            HttpProbe.Result r = HttpProbe.probe("127.0.0.1", other.getAddress().getPort(), 1000, 1000);
            check(r.reachable && r.status == 200 && !r.piRoam, "HttpProbe rejects non-Pi-Roam page");
        } finally {
            other.stop(0);
        }
    }

    private static void testDiagnosticsSignals() {
        check(RuntimeDiagnostics.signalFromExit(159) == 31, "159 derives signal 31");
        check("SIGSYS".equals(RuntimeDiagnostics.signalName(31)), "signal 31 is SIGSYS");
        check(RuntimeDiagnostics.signalFromExit(143) == 15, "143 derives SIGTERM");
        check(RuntimeDiagnostics.signalFromExit(137) == 9, "137 derives SIGKILL");
        check(RuntimeDiagnostics.signalFromExit(139) == 11, "139 derives SIGSEGV");
        check(RuntimeDiagnostics.signalFromExit(0) == 0, "exit 0 is not a signal");
        check(RuntimeDiagnostics.signalFromExit(1) == 0, "exit 1 is not a signal");
        check(RuntimeDiagnostics.signalFromExit(128) == 0, "exit 128 is not a signal");
        check(RuntimeDiagnostics.signalFromExit(193) == 0, "exit 193 is out of signal range");
        check(RuntimeDiagnostics.signalFromExit(-1) == 0, "negative exit is not a signal");
        String d = RuntimeDiagnostics.describeExit(159);
        check(d.contains("159") && d.contains("31") && d.contains("SIGSYS"), "describeExit names signal");
    }

    private static void testDiagnosticsStages() {
        RuntimeDiagnostics d = RuntimeDiagnostics.initial();
        check(RuntimeDiagnostics.PENDING.equals(d.proot.status)
                && RuntimeDiagnostics.PENDING.equals(d.pi.status), "diagnostics start pending");
        d = d.withRunning(RuntimeDiagnostics.STAGE_PROOT);
        check(RuntimeDiagnostics.RUNNING.equals(d.proot.status), "stage running");
        d = d.with(RuntimeDiagnostics.STAGE_PROOT,
                RuntimeDiagnostics.StageResult.passed(RuntimeDiagnostics.STAGE_PROOT, 12));
        d = d.withRunning(RuntimeDiagnostics.STAGE_SH);
        d = d.with(RuntimeDiagnostics.STAGE_SH,
                RuntimeDiagnostics.StageResult.failed(RuntimeDiagnostics.STAGE_SH, 159, 30));
        check(d.sh.exitCode == 159 && d.sh.signal == 31, "failed stage records exit+signal");
        d = d.skipAfter(RuntimeDiagnostics.STAGE_SH);
        check(RuntimeDiagnostics.SKIPPED.equals(d.node.status)
                && RuntimeDiagnostics.SKIPPED.equals(d.pi.status), "later stages marked skipped");
        check(d.firstProblem() == d.sh, "first problem stage is sh");
        check(d.stageLine().equals(
                "proot=passed sh=failed(exit=159,signal=31/SIGSYS) node=skipped pi=skipped"),
                "stage line compact and ordered");

        RuntimeDiagnostics timeout = RuntimeDiagnostics.initial()
                .with(RuntimeDiagnostics.STAGE_PROOT,
                        RuntimeDiagnostics.StageResult.timeout(RuntimeDiagnostics.STAGE_PROOT, 500))
                .skipAfter(RuntimeDiagnostics.STAGE_PROOT);
        check(timeout.stageLine().startsWith("proot=timeout sh=skipped"), "timeout stage line");
        check(timeout.firstProblem() != null && RuntimeDiagnostics.TIMEOUT.equals(timeout.firstProblem().status),
                "timeout counts as problem");

        RuntimeDiagnostics stopped = RuntimeDiagnostics.initial()
                .withRunning(RuntimeDiagnostics.STAGE_NODE).stopRunning();
        check(RuntimeDiagnostics.STOPPED.equals(stopped.node.status), "stopRunning marks running stopped");
        RuntimeDiagnostics aborted = RuntimeDiagnostics.initial()
                .withRunning(RuntimeDiagnostics.STAGE_PI).abortRunning();
        check(RuntimeDiagnostics.FAILED.equals(aborted.pi.status) && aborted.pi.exitCode == -1,
                "abortRunning marks running failed without exit");
    }


    private static void testStartupTrace() {
        check(StartupTrace.KIND_COLD_REUSE.equals(
                        StartupTrace.classify(true, true, true, false)),
                "startup classify: matching rootfs + same version is cold_reuse");
        check(StartupTrace.KIND_UPDATE.equals(
                        StartupTrace.classify(true, true, true, true)),
                "startup classify: matching rootfs + app update is UI-only update/reuse");
        check(StartupTrace.KIND_UPDATE.equals(
                        StartupTrace.classify(false, true, true, false)),
                "startup classify: changed rootfs marker is payload update");
        check(StartupTrace.KIND_FIRST_INSTALL.equals(
                        StartupTrace.classify(false, false, false, false)),
                "startup classify: no prior marker/home is first_install");
        check(StartupTrace.KIND_UNKNOWN.equals(StartupTrace.safeKind("http://evil")),
                "startup kind rejects arbitrary text");

        StartupTrace.Builder b = new StartupTrace.Builder();
        b.kind = StartupTrace.KIND_UPDATE;
        b.appUpdated = true;
        b.payloadUpdated = true;
        b.extracted = true;
        b.interactive = true;
        b.totalMs = 1234;
        b.preflightMs = 12;
        b.extractMs = 900;
        b.cleanupMs = 40;
        b.envSyncMs = 30;
        b.spawnMs = 5;
        b.httpMs = 200;
        b.webMs = 40;
        b.interactiveMs = 7;
        b.piExtractMs = 21;
        b.piBackupMs = 22;
        b.piApplyMs = 23;
        StartupTrace t = b.build();
        String line = t.reportLine();
        check(line.startsWith("startup: kind=update appUpdated=true payloadChanged=true extracted=true interactive=true"),
                "startup report line has kind and flags");
        check(line.contains("total=1234ms preflight=12ms extract=900ms cleanup=40ms env=30ms spawn=5ms http=200ms web=40ms ui=7ms"),
                "startup report line has every monotonic segment");
        check(line.contains("piExtract=21ms piBackup=22ms piApply=23ms"),
                "startup report line has Pi update sub-stages");
        check(line.endsWith("clock=monotonic"), "startup report line states monotonic clock");
        check(!line.contains("/") && !line.contains("http://") && !line.contains("token"),
                "startup report line has no paths/URLs/secrets");

        StartupTrace partial = new StartupTrace.Builder().build();
        String partialLine = partial.reportLine();
        check(partialLine.contains("kind=unknown") && partialLine.contains("total=-")
                        && partialLine.contains("extract=-") && partialLine.contains("ui=-"),
                "unmeasured startup stages render as '-'");
    }

    private static void testDiagnosticReport() {
        StatusSnapshot.Builder b = new StatusSnapshot.Builder(sampleSnapshot());
        b.appVersion = "0.1.1";
        b.appVersionCode = 2;
        b.platformManufacturer = "Xiaomi";
        b.platformModel = "23127PN0CC";
        b.platformRelease = "15";
        b.platformApiLevel = 35;
        b.supportedAbis = new ArrayList<String>(Arrays.asList("arm64-v8a", "armeabi-v7a", "armeabi"));
        b.phase = StatusSnapshot.Phase.ERROR;
        b.errorCode = "STAGE_SH_EXIT_159";
        b.detail = "SECRET http://127.0.0.1:8799/_pi-roam/sign-in/owner/#TOKEN123";
        b.httpReachable = false;
        b.httpStatus = 0;
        b.processAlive = false;
        b.prootLoaderInstalled = true;
        b.diagnostics = RuntimeDiagnostics.initial()
                .with(RuntimeDiagnostics.STAGE_PROOT,
                        RuntimeDiagnostics.StageResult.passed(RuntimeDiagnostics.STAGE_PROOT, 10))
                .with(RuntimeDiagnostics.STAGE_SH,
                        RuntimeDiagnostics.StageResult.failed(RuntimeDiagnostics.STAGE_SH, 159, 20))
                .skipAfter(RuntimeDiagnostics.STAGE_SH);
        StartupTrace.Builder sb = new StartupTrace.Builder();
        sb.kind = StartupTrace.KIND_UPDATE;
        sb.appUpdated = true;
        sb.payloadUpdated = true;
        sb.extracted = true;
        sb.interactive = false;
        sb.totalMs = 5000;
        sb.preflightMs = 20;
        sb.extractMs = 4200;
        sb.cleanupMs = 50;
        sb.envSyncMs = 60;
        sb.spawnMs = 10;
        sb.httpMs = 650;
        b.startup = sb.build();
        String report = DiagnosticReport.build(b.build());
        check(report.contains("startup: kind=update appUpdated=true payloadChanged=true extracted=true interactive=false"),
                "report includes startup kind/flags");
        check(report.contains("total=5000ms preflight=20ms extract=4200ms cleanup=50ms env=60ms spawn=10ms http=650ms web=- ui=-"),
                "report includes monotonic startup segments and unmeasured web/ui");
        check(report.contains("Roam Pocket 0.1.1 (2)"), "report has app version+code");
        check(report.contains("Xiaomi 23127PN0CC / Android 15 (API 35)"), "report has device version");
        check(report.contains("abis=arm64-v8a,armeabi-v7a,armeabi"), "report has ABIs");
        check(report.contains("phase=error error=STAGE_SH_EXIT_159"), "report has phase+error");
        check(report.contains("loader=present"), "report has separate loader status");
        check(report.contains("stages: proot=passed sh=failed(exit=159,signal=31/SIGSYS) node=skipped pi=skipped"),
                "report has stage results and signal");
        check(report.length() < 1200, "report stays concise (" + report.length() + " chars)");
        check(!report.contains("SECRET") && !report.contains("TOKEN123"), "report excludes detail/token");
        check(!report.contains("http://") && !report.contains("https://")
                && !report.contains("sign-in") && !report.contains("127.0.0.1")
                && !report.contains("owner") && !report.contains("/data/"),
                "report excludes URLs, owner link, raw output and paths");

        StatusSnapshot.Builder ready = new StatusSnapshot.Builder(b.build());
        ready.phase = StatusSnapshot.Phase.READY;
        ready.errorCode = null;
        ready.detail = "secret detail";
        ready.httpReachable = true;
        ready.httpStatus = 200;
        ready.processAlive = true;
        ready.diagnostics = RuntimeDiagnostics.initial()
                .with(RuntimeDiagnostics.STAGE_PROOT,
                        RuntimeDiagnostics.StageResult.passed(RuntimeDiagnostics.STAGE_PROOT, 8))
                .with(RuntimeDiagnostics.STAGE_SH,
                        RuntimeDiagnostics.StageResult.passed(RuntimeDiagnostics.STAGE_SH, 9))
                .with(RuntimeDiagnostics.STAGE_NODE,
                        RuntimeDiagnostics.StageResult.passed(RuntimeDiagnostics.STAGE_NODE, 10))
                .with(RuntimeDiagnostics.STAGE_PI,
                        RuntimeDiagnostics.StageResult.passed(RuntimeDiagnostics.STAGE_PI, 11));
        String readyReport = DiagnosticReport.build(ready.build());
        check(readyReport.contains("phase=ready error=none") && readyReport.contains("http=200"),
                "ready report shows phase/http");
        check(readyReport.contains("pi=passed") && !readyReport.contains("secret detail"),
                "ready report shows pi passed and no detail");

        // Contract files intentionally keep their strict whitelists.
        String runtime = ready.build().toRuntimeFileJson();
        String bridge = ready.build().toBridgeJson();
        check(!runtime.contains("stages") && !runtime.contains("SIGSYS")
                && !runtime.contains("signal") && !runtime.contains("arm64-v8a")
                && !runtime.contains("loader"),
                "runtime contract JSON excludes diagnostics/ABI/loader");
        check(!bridge.contains("stages") && !bridge.contains("SIGSYS")
                && !bridge.contains("signal") && !bridge.contains("arm64-v8a")
                && !bridge.contains("loader"),
                "bridge JSON excludes diagnostics/ABI/loader");
    }

    private static void testProcessProbe(File work) {
        File dir = new File(work, "probe");
        dir.mkdirs();
        Map<String, String> env = new HashMap<String, String>();
        env.put("ROAM_PROBE_TEST", "1");
        try {
            ProcessProbe.Outcome ok = ProcessProbe.run(
                    Arrays.asList("/bin/sh", "-c", "echo SENSITIVE_PROBE_OUTPUT; exit 0"),
                    dir, env, 3000, null);
            check(ok.exited() && ok.exitCode == 0, "ProcessProbe exit 0 and discards output");
            Map<String, String> polluted = new HashMap<String, String>();
            polluted.put("PROOT_NO_SECCOMP", "1");
            polluted.put("ROAM_PROBE_TEST", "1");
            ProcessProbe.Outcome cleaned = ProcessProbe.run(
                    Arrays.asList("/bin/sh", "-c", "test -z \"$PROOT_NO_SECCOMP\""),
                    dir, polluted, 3000, null);
            check(cleaned.exited() && cleaned.exitCode == 0,
                    "ProcessProbe removes inherited/overridden PROOT_NO_SECCOMP");
            ProcessProbe.Outcome kept = ProcessProbe.run(
                    Arrays.asList("/bin/sh", "-c", "test \"$ROAM_PROBE_TEST\" = 1"),
                    dir, polluted, 3000, null);
            check(kept.exited() && kept.exitCode == 0, "ProcessProbe keeps other explicit probe env");
            ProcessProbe.Outcome seven = ProcessProbe.run(
                    Arrays.asList("/bin/sh", "-c", "exit 7"), dir, env, 3000, null);
            check(seven.exited() && seven.exitCode == 7, "ProcessProbe records exit code");
            ProcessProbe.Outcome sig = ProcessProbe.run(
                    Arrays.asList("/bin/sh", "-c", "kill -SYS $$"), dir, env, 3000, null);
            check(sig.exited() && sig.exitCode == 159
                    && RuntimeDiagnostics.signalFromExit(sig.exitCode) == 31,
                    "ProcessProbe reports signal-killed child as 159/SIGSYS");

            long t0 = System.currentTimeMillis();
            ProcessProbe.Outcome slow = ProcessProbe.run(
                    Arrays.asList("/bin/sh", "-c", "exec sleep 5"), dir, env, 250, null);
            long elapsed = System.currentTimeMillis() - t0;
            check(slow.timedOut() && slow.exitCode == -1 && elapsed < 2500,
                    "ProcessProbe times out boundedly (" + elapsed + "ms)");

            AtomicBoolean cancelled = new AtomicBoolean(false);
            Thread canceller = new Thread(() -> {
                try { Thread.sleep(120); } catch (InterruptedException ignored) {}
                cancelled.set(true);
            });
            canceller.setDaemon(true);
            canceller.start();
            t0 = System.currentTimeMillis();
            ProcessProbe.Outcome stopped = ProcessProbe.run(
                    Arrays.asList("/bin/sh", "-c", "exec sleep 5"), dir, env, 5000,
                    cancelled::get);
            elapsed = System.currentTimeMillis() - t0;
            canceller.interrupt();
            check(stopped.cancelled() && elapsed < 2500,
                    "ProcessProbe cancels boundedly (" + elapsed + "ms)");
        } catch (Exception e) {
            check(false, "ProcessProbe threw " + e);
        }
    }

    private static void testUpgradePolicy() {
        String oldSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String newSha = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        String oldMarker = "{\"archiveSha256\":\"" + oldSha + "\"}";
        String newMarker = "{\"archiveSha256\":\"" + newSha + "\"}";
        check(newSha.equals(PayloadPolicy.markerArchiveSha(newMarker)), "policy parses marker sha");
        check(!PayloadPolicy.rootfsMatches(newSha, oldMarker, true), "upgrade: old rootfs marker rejected even if files exist");
        check(PayloadPolicy.rootfsMatches(newSha, newMarker, true), "second start: matching marker + files accepted");
        check(!PayloadPolicy.rootfsMatches(newSha, newMarker, false), "second start: missing key files rejected");
        check(!PayloadPolicy.rootfsMatches(newSha, null, true), "second start: missing marker rejected");
        java.util.List<String> bundled = Arrays.asList("roam.environment", "roam.desktop");
        check(PayloadPolicy.extrasNeedCopy(newSha, oldSha, bundled, n -> true), "upgrade: old extras marker forces plugin copy");
        check(PayloadPolicy.extrasNeedCopy(newSha, newSha, bundled, n -> true) == false, "second start: new extras marker skips copy");
        check(PayloadPolicy.extrasNeedCopy(newSha, newSha, bundled, n -> n.equals("roam.environment")), "second start: missing bundled plugin forces copy");
        check(PayloadPolicy.extrasNeedCopy(newSha, null, bundled, n -> true), "first install: no extras marker forces copy");
        check(PayloadPolicy.validPluginFolderName("roam.desktop")
                && PayloadPolicy.validPluginFolderName("roam-environment_2")
                && !PayloadPolicy.validPluginFolderName("../evil")
                && !PayloadPolicy.validPluginFolderName("a/b")
                && !PayloadPolicy.validPluginFolderName("..")
                && !PayloadPolicy.validPluginFolderName("")
                && !PayloadPolicy.validPluginFolderName("has space"),
                "plugin folder names reject paths/traversal");
        java.util.List<String> parsed = PayloadPolicy.parsePluginList("roam.desktop\n../bad\nroam.environment\nroam.desktop\n");
        check(parsed.size() == 2 && parsed.get(0).equals("roam.desktop")
                && parsed.get(1).equals("roam.environment"),
                "plugin list parses valid unique names only");
        check(PayloadPolicy.formatPluginList(parsed).equals("roam.desktop\nroam.environment\n"),
                "plugin list formats newline list");
        java.util.List<String> oldList = Arrays.asList("roam.environment", "roam.desktop");
        java.util.List<String> newList = Arrays.asList("roam.environment", "roam.native-home");
        java.util.List<String> remove = PayloadPolicy.pluginsToRemove(oldList, newList);
        check(remove.size() == 1 && remove.get(0).equals("roam.desktop"),
                "upgrade removes only old shell-bundled plugins no longer shipped");
        check(PayloadPolicy.pluginsToRemove(oldList, oldList).isEmpty(),
                "upgrade keeps still-shipped bundled plugins");
        check(PayloadPolicy.pluginsToRemove(Arrays.asList("../x"), newList).isEmpty(),
                "upgrade never removes invalid names");
    }

    private static void testHomeSeeder(File work) throws Exception {
        File rootfs = new File(work, "seeder-rootfs");
        File extras = new File(rootfs, "opt/roam-extras/plugins");
        writeFixturePlugin(new File(extras, "roam.environment"), "roam.environment", "0.2.0");
        writeFixturePlugin(new File(extras, "roam.home-compat"), "roam.home-compat", "0.2.0");
        File home = new File(work, "seeder-home");
        File plugins = new File(home, ".pi/roam/plugins");
        writeFixturePlugin(new File(plugins, "roam.environment"), "roam.environment", "0.1.0");
        writeFixturePlugin(new File(plugins, "roam.desktop"), "roam.desktop", "0.1.0");
        writeFixturePlugin(new File(plugins, "user-plugin"), "user-plugin", "9.9.9");
        File marker = new File(home, ".roam/extras-id");
        marker.getParentFile().mkdirs();
        Files.write(marker.toPath(), "old-payload-hash".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(new File(home, ".pi/roam/server").toPath());
        Files.write(new File(home, ".pi/roam/server/store.sqlite").toPath(),
                "synthetic-user-data".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(new File(home, ".pi/roam").toPath());
        Files.write(new File(home, ".pi/roam/models.json").toPath(),
                "{\"providers\":{}}".getBytes(StandardCharsets.UTF_8));
        File secretKey = new File(home, ".pi/.roam.secrets-key-test/key");
        Files.createDirectories(secretKey.getParentFile().toPath());
        Files.write(secretKey.toPath(), "synthetic-secret-key-material".getBytes(StandardCharsets.UTF_8));
        File secretSibling = new File(home, ".pi/roam/.session-secret");
        Files.write(secretSibling.toPath(), "user-extra-file".getBytes(StandardCharsets.UTF_8));
        HomeSeeder.Result r = HomeSeeder.seed(rootfs, home, "new-payload-hash",
                java.util.Collections.singletonList("roam.desktop"));
        check(r.copied && r.needsCopy, "home seeder copies bundled plugins on payload change");
        check(r.removed.size() == 1 && r.removed.get(0).equals("roam.desktop"),
                "home seeder removes obsolete shell-bundled plugin");
        check(!new File(plugins, "roam.desktop").exists(), "obsolete bundled plugin directory removed");
        check(new File(plugins, "roam.environment/plugin.json").isFile(), "bundled plugin present after seed");
        check(Files.readAllBytes(new File(plugins, "roam.environment/plugin.json").toPath()) != null
                && new String(Files.readAllBytes(new File(plugins, "roam.environment/plugin.json").toPath()), StandardCharsets.UTF_8).contains("0.2.0"),
                "bundled plugin updated to new version");
        check(new File(plugins, "user-plugin/plugin.json").isFile(), "user-installed plugin untouched");
        check(new File(home, ".pi/roam/models.json").isFile()
                && new String(Files.readAllBytes(new File(home, ".pi/roam/models.json").toPath()), StandardCharsets.UTF_8).contains("providers"),
                "model config preserved");
        check(new File(home, ".pi/roam/server/store.sqlite").isFile()
                && new String(Files.readAllBytes(new File(home, ".pi/roam/server/store.sqlite").toPath()), StandardCharsets.UTF_8).equals("synthetic-user-data"),
                "Pi data preserved");
        check(secretKey.isFile()
                && new String(Files.readAllBytes(secretKey.toPath()), StandardCharsets.UTF_8).equals("synthetic-secret-key-material"),
                "secret key directory/files preserved");
        check(secretSibling.isFile()
                && new String(Files.readAllBytes(secretSibling.toPath()), StandardCharsets.UTF_8).equals("user-extra-file"),
                "unrelated files under .pi/roam preserved");
        // Second start with same payload must be a no-op copy and keep markers.
        HomeSeeder.Result second = HomeSeeder.seed(rootfs, home, "new-payload-hash", null);
        check(!second.needsCopy && !second.copied && second.removed.isEmpty(),
                "same-payload second start skips plugin copy/removal");
        // A later payload that drops all bundled plugins removes old bundled but keeps user plugin.
        File emptyExtras = new File(work, "seeder-empty-rootfs");
        emptyExtras.mkdirs();
        HomeSeeder.Result third = HomeSeeder.seed(emptyExtras, home, "next-payload-hash", null);
        check(third.removed.contains("roam.environment") && !new File(plugins, "roam.environment").exists()
                && new File(plugins, "user-plugin/plugin.json").isFile(),
                "later upgrade removes old bundled plugins but not user plugin");
    }

    private static void writeFixturePlugin(File dir, String name, String version) throws Exception {
        Files.createDirectories(dir.toPath());
        Files.write(new File(dir, "plugin.json").toPath(),
                ("{\"name\":\"" + name + "\",\"version\":\"" + version + "\"}").getBytes(StandardCharsets.UTF_8));
    }

    private static void testBuiltinPluginBackup(File work) throws Exception {
        String oldSha = "1111111111111111111111111111111111111111111111111111111111111111";
        String newSha = "2222222222222222222222222222222222222222222222222222222222222222";
        File rootfs = new File(work, "backup-rootfs");
        File oldPlugins = new File(rootfs, "opt/pi-roam/plugins");
        writeTextFile(new File(oldPlugins, "home/server.ts"), "OLD-USER-MODIFIED-CODE\n");
        writeTextFile(new File(oldPlugins, "shared/util.ts"), "shared-util\n");
        File oldRun = new File(oldPlugins, "home/run.sh");
        writeTextFile(oldRun, "#!/bin/sh\necho old\n");
        oldRun.setExecutable(true, false);
        File outsideFile = new File(work, "outside-secret.txt");
        writeTextFile(outsideFile, "OUTSIDE-SECRET-DO-NOT-COPY\n");
        File outsideDir = new File(work, "outside-dir");
        writeTextFile(new File(outsideDir, "secret-dir-file.txt"), "OUTSIDE-DIR-SECRET\n");
        Files.createDirectories(new File(oldPlugins, "home").toPath());
        Files.createSymbolicLink(new File(oldPlugins, "home/alias.ts").toPath(),
                Paths.get("../shared/util.ts"));
        Files.createSymbolicLink(new File(oldPlugins, "home/escape.ts").toPath(),
                Paths.get("../../../outside-secret.txt"));
        Files.createSymbolicLink(new File(oldPlugins, "home/abs.ts").toPath(),
                outsideFile.toPath().toAbsolutePath());
        Files.createSymbolicLink(new File(oldPlugins, "home/outdir").toPath(),
                outsideDir.toPath().toAbsolutePath());
        writeTextFile(new File(rootfs, ".roam-base.json"),
                "{\"archiveSha256\":\"" + oldSha + "\",\"payloadVersion\":\"roam-pocket-0.2.0-test\"}");

        File home = new File(work, "backup-home");
        String rootUserPlugin = "{\"name\":\"local.wallpaper-scrim\",\"version\":\"1.0.0\",\"keep\":\"root-user-plugin\"}";
        String piUserPlugin = "{\"name\":\"local.wallpaper-scrim\",\"version\":\"1.1.0\",\"keep\":\"roam-plugins\"}";
        writeTextFile(new File(home, "pi-plugins/local.wallpaper-scrim/plugin.json"), rootUserPlugin);
        writeTextFile(new File(home, "pi-plugins/local.wallpaper-scrim/index.js"), "// keep root user plugin\n");
        writeTextFile(new File(home, ".pi/roam/plugins/local.wallpaper-scrim/plugin.json"), piUserPlugin);
        writeTextFile(new File(home, ".pi/roam/models.json"), "{\"providers\":{\"keep\":true}}\n");
        writeTextFile(new File(home, ".roam/extras-id"), oldSha);
        writeTextFile(new File(home, "notes.md"), "user-notes-keep\n");

        BuiltinPluginBackup.Result r1 = BuiltinPluginBackup.backupBeforeUpgrade(rootfs, home);
        check(r1.sourcePresent && r1.created && !r1.deduped && oldSha.equals(r1.id),
                "backup creates complete pre-upgrade copy keyed by old archive sha");
        File backupDir = r1.backupDir;
        check(backupDir != null && backupDir.isDirectory()
                        && backupDir.getPath().contains("roam-backups/pi-roam-plugins"),
                "backup lives under persistent home roam-backups directory");
        File backupOld = new File(backupDir, "plugins/home/server.ts");
        check(backupOld.isFile()
                        && readTextFile(backupOld).equals("OLD-USER-MODIFIED-CODE\n"),
                "backup preserves user-modified built-in plugin content and relative path");
        check(new File(backupDir, "plugins/home/run.sh").canExecute(),
                "backup preserves executable permission");
        check(new File(backupDir, "plugins/shared/util.ts").isFile(),
                "backup preserves sibling plugin files");
        Path alias = new File(backupDir, "plugins/home/alias.ts").toPath();
        check(Files.isSymbolicLink(alias)
                        && Files.readSymbolicLink(alias).toString().equals("../shared/util.ts"),
                "backup preserves internal relative symlink without following it");
        check(!Files.exists(new File(backupDir, "plugins/home/escape.ts").toPath(),
                        LinkOption.NOFOLLOW_LINKS)
                        && !Files.exists(new File(backupDir, "plugins/home/abs.ts").toPath(),
                        LinkOption.NOFOLLOW_LINKS)
                        && !Files.exists(new File(backupDir, "plugins/home/outdir").toPath(),
                        LinkOption.NOFOLLOW_LINKS),
                "backup skips escaping/absolute symlinks without traversing outside");
        check(!new File(backupDir, "plugins/home/outdir/secret-dir-file.txt").exists()
                        && !new File(backupDir, "plugins/outside-secret.txt").exists(),
                "out-of-bound symlink targets are not copied into backup");
        String readme = readTextFile(new File(backupDir, "README.md"));
        check(readme.contains("不会被 Pi Roam 当作插件自动加载")
                        && readme.contains("升级不会自动把备份覆盖回新版代码")
                        && readme.contains("cp -a /root/roam-backups/pi-roam-plugins/" + oldSha)
                        && readme.contains("home/escape.ts"),
                "backup README explains location, no auto-restore/load, manual restore and skips");
        String manifest = readTextFile(new File(backupDir, "backup.json"));
        check(manifest.contains("\"complete\": true")
                        && manifest.contains("\"autoRestore\": false")
                        && manifest.contains("\"restorePolicy\": \"manual-only\"")
                        && manifest.contains(oldSha)
                        && manifest.contains("\"path\":\"home/server.ts\"")
                        && manifest.contains("\"sha256\":\"")
                        && manifest.contains("\"skippedSymlinks\"")
                        && manifest.contains("\"home/escape.ts\""),
                "backup manifest records complete hash/list/skipped links");
        check(new File(backupDir, "COMPLETE").isFile(), "backup COMPLETE marker exists");
        Files.write(new File(work, "backup-manifest-sample.json").toPath(),
                manifest.getBytes(StandardCharsets.UTF_8));
        Files.write(new File(work, "backup-README-sample.md").toPath(),
                readme.getBytes(StandardCharsets.UTF_8));
        File[] backupEntries = new File(home, "roam-backups/pi-roam-plugins").listFiles();
        boolean stagingLeft = false;
        if (backupEntries != null) {
            for (File f : backupEntries) {
                if (f.getName().contains(".staging")) stagingLeft = true;
            }
        }
        check(!stagingLeft, "backup staging removed by atomic rename");
        check(readTextFile(new File(home, "pi-plugins/local.wallpaper-scrim/plugin.json"))
                        .equals(rootUserPlugin)
                        && readTextFile(new File(home, ".pi/roam/plugins/local.wallpaper-scrim/plugin.json"))
                        .equals(piUserPlugin)
                        && readTextFile(new File(home, ".pi/roam/models.json")).contains("keep"),
                "backup leaves root user plugin, Pi plugin and user config untouched");
        check(!backupDir.getAbsolutePath().startsWith(
                        new File(home, ".pi/roam/plugins").getAbsolutePath()),
                "backup directory is outside Pi Roam's auto-loaded plugin root");

        BuiltinPluginBackup.Result r2 = BuiltinPluginBackup.backupBeforeUpgrade(rootfs, home);
        check(r2.deduped && !r2.created && oldSha.equals(r2.id),
                "repeated backup for same old payload is deduped");
        check(readTextFile(new File(backupDir, "backup.json")).equals(manifest),
                "dedupe leaves existing complete backup byte-identical");

        // Existing incomplete directory must never be silently overwritten.
        File homeIncomplete = new File(work, "backup-home-incomplete");
        File partialDir = new File(homeIncomplete,
                "roam-backups/pi-roam-plugins/" + oldSha);
        writeTextFile(new File(partialDir, "partial.txt"), "half-backup-preserve\n");
        BuiltinPluginBackup.Result rInc = BuiltinPluginBackup.backupBeforeUpgrade(rootfs, homeIncomplete);
        File quarantine = null;
        File[] incEntries = new File(homeIncomplete, "roam-backups/pi-roam-plugins").listFiles();
        if (incEntries != null) {
            for (File f : incEntries) {
                if (f.getName().startsWith("." + oldSha + ".incomplete-")) quarantine = f;
            }
        }
        check(rInc.created && quarantine != null
                        && readTextFile(new File(quarantine, "partial.txt"))
                        .equals("half-backup-preserve\n")
                        && new File(rInc.backupDir, "COMPLETE").isFile()
                        && new File(rInc.backupDir, "plugins/home/server.ts").isFile(),
                "incomplete prior backup is quarantined and replaced by complete fresh backup");

        // Full upgrade simulation: replace rootfs with new code, seed home, keep user plugins.
        deleteTree(rootfs.toPath());
        File newRootfs = rootfs;
        File newPlugins = new File(newRootfs, "opt/pi-roam/plugins");
        writeTextFile(new File(newPlugins, "home/server.ts"), "NEW-UPGRADE-CODE\n");
        writeTextFile(new File(newRootfs, ".roam-base.json"),
                "{\"archiveSha256\":\"" + newSha + "\",\"payloadVersion\":\"roam-pocket-0.2.1-test\"}");
        writeTextFile(new File(newRootfs,
                        "opt/roam-extras/plugins/roam.environment/plugin.json"),
                "{\"name\":\"roam.environment\",\"version\":\"0.2.1\"}\n");
        HomeSeeder.Result seeded = HomeSeeder.seed(newRootfs, home, newSha,
                Arrays.asList("roam.desktop"));
        check(seeded.copied, "upgrade seeder copies new bundled plugin");
        check(readTextFile(new File(newPlugins, "home/server.ts")).equals("NEW-UPGRADE-CODE\n"),
                "new rootfs code is never auto-overwritten by the old backup");
        check(readTextFile(backupOld).equals("OLD-USER-MODIFIED-CODE\n"),
                "old built-in plugin backup still available after upgrade");
        check(readTextFile(new File(home, "pi-plugins/local.wallpaper-scrim/plugin.json"))
                        .equals(rootUserPlugin)
                        && readTextFile(new File(home, ".pi/roam/plugins/local.wallpaper-scrim/plugin.json"))
                        .equals(piUserPlugin)
                        && readTextFile(new File(home, ".pi/roam/models.json")).contains("keep")
                        && readTextFile(new File(home, "notes.md")).equals("user-notes-keep\n"),
                "upgrade + seeder preserve /root user plugin local.wallpaper-scrim and user files");
        File manualRestore = new File(work, "manual-restore-server.ts");
        Files.copy(backupOld.toPath(), manualRestore.toPath(),
                StandardCopyOption.REPLACE_EXISTING);
        check(readTextFile(manualRestore).equals("OLD-USER-MODIFIED-CODE\n"),
                "manual restore from backup remains readable");
        String markerText = readTextFile(new File(newRootfs, ".roam-base.json"));
        check(PayloadPolicy.rootfsMatches(newSha, markerText, true),
                "new payload marker matches -> cold start skips extract/backup path");
        File freshRootfs = new File(work, "fresh-rootfs");
        File freshHome = new File(work, "fresh-home");
        BuiltinPluginBackup.Result fresh = BuiltinPluginBackup.backupBeforeUpgrade(freshRootfs, freshHome);
        check(!fresh.sourcePresent && !fresh.created && !fresh.deduped && !freshHome.exists(),
                "no old plugins source does no backup work and creates no home dirs");

        // Anomalies must fail loudly, never follow links or touch source.
        File symRootfs = new File(work, "backup-rootfs-symlink");
        Files.createDirectories(new File(symRootfs, "opt/pi-roam").toPath());
        writeTextFile(new File(outsideDir, "plugin.json"), "{\"name\":\"evil\"}\n");
        Files.createSymbolicLink(new File(symRootfs, "opt/pi-roam/plugins").toPath(),
                outsideDir.toPath().toAbsolutePath());
        File symHome = new File(work, "backup-home-symlink");
        boolean symThrew = false;
        try {
            BuiltinPluginBackup.backupBeforeUpgrade(symRootfs, symHome);
        } catch (IOException e) {
            symThrew = true;
        }
        check(symThrew && !new File(symHome, "roam-backups").exists()
                        && new File(outsideDir, "plugin.json").isFile(),
                "symlinked old plugins root fails loudly without following or creating backup");
        File failHome = new File(work, "backup-home-fail");
        writeTextFile(new File(failHome, "roam-backups"), "not-a-directory\n");
        boolean failThrew = false;
        try {
            BuiltinPluginBackup.backupBeforeUpgrade(newRootfs, failHome);
        } catch (IOException e) {
            failThrew = true;
        }
        check(failThrew
                        && readTextFile(new File(newPlugins, "home/server.ts"))
                        .equals("NEW-UPGRADE-CODE\n"),
                "backup destination failure propagates and leaves old rootfs source untouched");
    }

    private static void writeTextFile(File file, String text) throws Exception {
        File parent = file.getParentFile();
        if (parent != null) Files.createDirectories(parent.toPath());
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static String readTextFile(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void testFileChooserPolicy() {
        check(FileChooserPolicy.isTrustedLocalUrl("http://127.0.0.1:8799/", 8799)
                && FileChooserPolicy.isTrustedLocalUrl("http://localhost:8799/?app=pi.home.app", 8799),
                "file chooser accepts trusted local origin");
        check(!FileChooserPolicy.isTrustedLocalUrl("https://127.0.0.1:8799/", 8799)
                && !FileChooserPolicy.isTrustedLocalUrl("http://127.0.0.1:8800/", 8799)
                && !FileChooserPolicy.isTrustedLocalUrl("http://evil.example:8799/", 8799)
                && !FileChooserPolicy.isTrustedLocalUrl(null, 8799),
                "file chooser rejects other origins/ports/schemes");
        check(FileChooserPolicy.isImageOnlyRequest(new String[]{"image/*"})
                && FileChooserPolicy.isImageOnlyRequest(new String[]{"image/png", "image/jpeg"})
                && FileChooserPolicy.isImageOnlyRequest(new String[]{".jpg"}),
                "file chooser allows image-only accept types");
        check(!FileChooserPolicy.isImageOnlyRequest(new String[]{})
                && !FileChooserPolicy.isImageOnlyRequest(new String[]{"*/*"})
                && !FileChooserPolicy.isImageOnlyRequest(new String[]{"image/*", "application/pdf"})
                && !FileChooserPolicy.isImageOnlyRequest(new String[]{"text/plain"}),
                "file chooser rejects empty/mixed/non-image accept types");
        check("image/*".equals(FileChooserPolicy.pickerMimeType(new String[]{"image/*"}))
                && "image/png".equals(FileChooserPolicy.pickerMimeType(new String[]{"image/png"}))
                && "image/*".equals(FileChooserPolicy.pickerMimeType(new String[]{"image/png", "image/jpeg"})),
                "file chooser picks correct picker MIME type");
        check(FileChooserPolicy.allowChooser("http://127.0.0.1:8799/", 8799,
                        new String[]{"image/*"}, false, 0)
                && FileChooserPolicy.allowChooser("http://127.0.0.1:8799/", 8799,
                        new String[]{"image/*"}, false, 1),
                "file chooser allows trusted image open");
        check(!FileChooserPolicy.allowChooser("http://127.0.0.1:8799/", 8799,
                        new String[]{"image/*"}, true, 0)
                && !FileChooserPolicy.allowChooser("http://127.0.0.1:8799/", 8799,
                        new String[]{"image/*"}, false, 2)
                && !FileChooserPolicy.allowChooser("http://evil.example:8799/", 8799,
                        new String[]{"image/*"}, false, 0),
                "file chooser refuses capture/save/untrusted");
        String local = "http://127.0.0.1:8799/?app=pi.coding.app";
        for (String[] accept : new String[][]{null, {}, {""}, {"*/*"}, {"image/*", "application/pdf"}}) {
            check(FileChooserPolicy.allowChooser(local, 8799, accept, false, 1)
                    && "*/*".equals(FileChooserPolicy.pickerMimeType(accept)), "original Composer.Attach multiple");
        }
        check(FileChooserPolicy.allowAttachment("content") && !FileChooserPolicy.allowAttachment("file")
                && !FileChooserPolicy.allowAttachment("https") && !FileChooserPolicy.allowAttachment(null),
                "Android user-selected content only");
        check(!FileChooserPolicy.allowChooser("https://example.org", 8799, null, false, 1)
                && !FileChooserPolicy.allowChooser(local, 8799, null, true, 1)
                && !FileChooserPolicy.allowChooser(local, 8799, null, false, 2), "no remote, capture, save");
        check(FileChooserPolicy.allowPickedUri("content", "image/jpeg", 1024)
                && FileChooserPolicy.allowPickedUri("content", "image/*", -1)
                && FileChooserPolicy.allowPickedUri("content", null, -1, "wallpaper.JPG")
                && FileChooserPolicy.allowPickedUri("content", "application/octet-stream", 1024, "photo.webp"),
                "picked image URI allowed (including image filename fallback)");
        check(!FileChooserPolicy.allowPickedUri("file", "image/jpeg", 1024)
                && !FileChooserPolicy.allowPickedUri("content", "application/pdf", 1024)
                && !FileChooserPolicy.allowPickedUri("content", null, 1024)
                && !FileChooserPolicy.allowPickedUri("content", "image/jpeg", FileChooserPolicy.MAX_PICKED_BYTES + 1),
                "picked URI refuses file://, non-image, unknown MIME and oversized files");
    }

    private static void testTarExtractorFixtures(File work) throws Exception {
        File fixtures = new File(work, "fixtures");
        File extract = new File(work, "extract");
        ProcessBuilder pb = new ProcessBuilder("python3", "-", fixtures.getAbsolutePath());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String script =
                "import io, os, sys, tarfile\n" +
                "out = sys.argv[1]; os.makedirs(out, exist_ok=True)\n" +
                "def add(tf, name, typ, data=b'', link='', mode=0o644):\n" +
                "    ti = tarfile.TarInfo(name); ti.type = typ; ti.mode = mode; ti.linkname = link; ti.size = len(data)\n" +
                "    tf.addfile(ti, io.BytesIO(data) if data else None)\n" +
                "with tarfile.open(os.path.join(out,'good.tar.gz'),'w:gz',format=tarfile.PAX_FORMAT) as tf:\n" +
                "    add(tf,'dir',tarfile.DIRTYPE,mode=0o755)\n" +
                "    add(tf,'dir/run.sh',tarfile.REGTYPE,b'#!/bin/sh\\necho hi\\n',mode=0o755)\n" +
                "    add(tf,'dir/link-target',tarfile.REGTYPE,b'target-data',mode=0o644)\n" +
                "    add(tf,'dir/link',tarfile.SYMTYPE,link='link-target',mode=0o777)\n" +
                "    add(tf,'dir/abs-link',tarfile.SYMTYPE,link='/usr/bin/env',mode=0o777)\n" +
                "    add(tf,'dir/hard',tarfile.LNKTYPE,link='dir/link-target')\n" +
                "with tarfile.open(os.path.join(out,'bad.tar.gz'),'w:gz') as tf:\n" +
                "    add(tf,'../escape.txt',tarfile.REGTYPE,b'evil',mode=0o644)\n" +
                "    add(tf,'safe/ok.txt',tarfile.REGTYPE,b'ok',mode=0o644)\n" +
                "with tarfile.open(os.path.join(out,'ordered.tar.gz'),'w:gz') as tf:\n" +
                "    add(tf,'sel/a.txt',tarfile.REGTYPE,b'sel-a',mode=0o644)\n" +
                "    add(tf,'sel/b.txt',tarfile.REGTYPE,b'sel-b',mode=0o644)\n" +
                "    add(tf,'other/c.txt',tarfile.REGTYPE,b'other-c',mode=0o644)\n";
        OutputStream os = p.getOutputStream();
        os.write(script.getBytes(StandardCharsets.UTF_8)); os.close();
        check(p.waitFor() == 0, "python creates tar fixtures");

        InputStream good = new FileInputStream(new File(fixtures, "good.tar.gz") .getPath());
        TarExtractor.ExtractResult res;
        try {
            res = TarExtractor.extractGzip(good, extract, null, null);
        } finally { good.close(); }
        check(res.files >= 6, "real tar extracted files count=" + res.files);
        File run = new File(extract, "dir/run.sh");
        check(run.isFile() && run.canExecute(), "tar preserves executable bit");
        check(new String(Files.readAllBytes(run.toPath()), StandardCharsets.UTF_8).contains("echo hi"), "tar preserves content");
        Path link = new File(extract, "dir/link").toPath();
        check(Files.isSymbolicLink(link) && Files.readSymbolicLink(link).toString().equals("link-target"), "tar creates relative symlink");
        Path abs = new File(extract, "dir/abs-link").toPath();
        check(Files.isSymbolicLink(abs) && Files.readSymbolicLink(abs).toString().equals("/usr/bin/env"), "tar creates absolute symlink");
        File hard = new File(extract, "dir/hard");
        check(hard.isFile() && new String(Files.readAllBytes(hard.toPath()), StandardCharsets.UTF_8).equals("target-data"), "tar resolves hardlink to target content");

        check(new File(extract, "dir").isDirectory()
                && new File(extract, "dir").canRead()
                && new File(extract, "dir").canWrite()
                && new File(extract, "dir").canExecute()
                && run.canRead() && run.canWrite(),
                "tar dir/file owner read/write/execute permissions applied");

        // Fast path requires a new/empty directory; pre-existing content or a
        // symlink destination must be refused without touching existing files.
        File nonEmpty = new File(work, "extract-nonempty");
        nonEmpty.mkdirs();
        tWrite(new File(nonEmpty, "keep.txt"), "KEEP\n", false);
        boolean nonEmptyRefused = false;
        InputStream good2 = new FileInputStream(new File(fixtures, "good.tar.gz"));
        try {
            TarExtractor.extractGzip(good2, nonEmpty, null, null);
        } catch (IOException expected) {
            nonEmptyRefused = true;
        } finally { good2.close(); }
        check(nonEmptyRefused && tText(new File(nonEmpty, "keep.txt"), "KEEP\n")
                && !new File(nonEmpty, "dir").exists(),
                "tar refuses non-empty destination and leaves existing files untouched");
        File realDir = new File(work, "extract-symlink-target");
        realDir.mkdirs();
        File linkDest = new File(work, "extract-symlink-dest");
        Files.createSymbolicLink(linkDest.toPath(), realDir.toPath());
        boolean symDestRefused = false;
        InputStream good3 = new FileInputStream(new File(fixtures, "good.tar.gz"));
        try {
            TarExtractor.extractGzip(good3, linkDest, null, null);
        } catch (IOException expected) {
            symDestRefused = true;
        } finally { good3.close(); }
        String[] realLeft = realDir.list();
        check(symDestRefused && realLeft != null && realLeft.length == 0,
                "tar refuses symlink destination without writing through it");

        File badOut = new File(work, "extract-bad");
        InputStream bad = new FileInputStream(new File(fixtures, "bad.tar.gz"));
        try {
            TarExtractor.extractGzip(bad, badOut, null, null);
        } finally { bad.close(); }
        File escaped = new File(work, "escape.txt");
        check(!escaped.exists(), "tar refuses path traversal outside destination");
        check(new File(badOut, "safe/ok.txt").isFile(), "tar extracts safe entry after refused entry");

        // Selected-prefix extraction: extracts only wanted entries and stops after them.
        File selOut = new File(work, "extract-selected");
        InputStream selIn = new FileInputStream(new File(fixtures, "ordered.tar.gz"));
        TarExtractor.ExtractResult selRes;
        try {
            selRes = TarExtractor.extractSelectedGzip(selIn, selOut,
                    new java.util.HashSet<String>(Arrays.asList("sel/a.txt", "sel/b.txt")), null, null);
        } finally { selIn.close(); }
        check(selRes.files == 2 && tText(new File(selOut, "sel/a.txt"), "sel-a")
                && tText(new File(selOut, "sel/b.txt"), "sel-b")
                && !new File(selOut, "other/c.txt").exists(),
                "tar selective extraction writes only wanted files and stops early");
    }

    private static void testRealPayload(String payloadGz, File work) throws Exception {
        File target = new File(work, "real-rootfs");
        long t0 = System.currentTimeMillis();
        InputStream in = new FileInputStream(payloadGz);
        TarExtractor.ExtractResult res;
        try {
            res = TarExtractor.extractGzip(in, target, null, null);
        } finally { in.close(); }
        long ms = System.currentTimeMillis() - t0;
        check(res.files > 10000, "real payload extracted entries=" + res.files + " in " + ms + "ms");
        File node = new File(target, "opt/node/bin/node");
        check(node.isFile() && node.canExecute(), "real payload has executable Node");
        check(new File(target, "opt/pi-roam/dist/pi-roam.js").isFile(), "real payload has Pi Roam entry");
        check(new File(target, "opt/pi-roam/node_modules/@esbuild/linux-arm64/bin/esbuild").isFile(), "real payload has arm64 esbuild");
        check(new File(target, "opt/roam-extras/plugins/roam.environment/plugin.json").isFile(), "real payload has agent plugin");
        check(!new File(target, "opt/roam-extras/plugins/roam.desktop").exists(), "real payload excludes legacy desktop plugin");
        check(new File(target, "opt/pi-roam/plugins/home/launcher/Launcher.tsx").isFile(), "real payload has native Home launcher");
        try {
            String pkg = new String(Files.readAllBytes(new File(target, "opt/pi-roam/package.json").toPath()), StandardCharsets.UTF_8);
            check(pkg.contains("\"version\"") && pkg.contains("1.12.0"), "real payload Pi Roam version is 1.12.0");
            String agent = new String(Files.readAllBytes(new File(target, "opt/roam-extras/plugins/roam.environment/plugin.json").toPath()), StandardCharsets.UTF_8);
            check(agent.contains("\"version\"") && agent.contains("0.2.0"), "real payload agent plugin is 0.2.0");
            String store = new String(Files.readAllBytes(new File(target, "opt/pi-roam/dist/src/things/store.js").toPath()), StandardCharsets.UTF_8);
            String order = new String(Files.readAllBytes(new File(target, "opt/pi-roam/dist/src/things/app-order.js").toPath()), StandardCharsets.UTF_8);
            check(store.contains("roam.desktop.app") && store.contains("offerDefaultApp")
                    && order.contains("pi.home.app"), "real payload has legacy Start App migration + Home fallback patches");
        } catch (IOException e) {
            check(false, "real payload metadata readable: " + e);
        }
        File sh = new File(target, "usr/bin/env");
        check(sh.isFile() && sh.canExecute(), "real payload has env executable");
        check(inspectElfAarch64(node), "real payload Node is aarch64 ELF");
        File sessionFrame = new File(target, "opt/pi-roam/plugins/coding/session-frame.tsx");
        String expectSessionSha = System.getenv("ROAM_EXPECT_SESSION_FRAME_SHA");
        if (expectSessionSha != null && expectSessionSha.length() == 64) {
            check(sessionFrame.isFile() && tSha(sessionFrame).equalsIgnoreCase(expectSessionSha),
                    "fresh install session-frame.tsx matches restored base original sha");
        } else {
            check(sessionFrame.isFile() && sessionFrame.length() > 1000,
                    "fresh install payload includes coding session-frame.tsx");
        }
        deleteTree(target.toPath());
    }

    // ---------------------------------------------------------------- Pi component upgrade

    private static final String PI_OLD_SHA = "a72e3b072f3d4c4185f36bba7cb631f5d5a7f363c29c2548a1a5c47459f846d8";
    private static final String PI_NEW_SHA = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String PI_OLD_VER = "roam-pocket-0.2.0-ubuntu24.04.3-node26.15.1-piroam1.12.0";
    private static final String PI_NEW_VER = "roam-pocket-0.2.1-ubuntu24.04.3-node26.15.1-piroam1.12.0";

    private static void tWrite(File f, String content, boolean exec) throws Exception {
        File p = f.getParentFile();
        if (p != null && !p.isDirectory() && !p.mkdirs()) throw new IOException("mkdir " + p);
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        if (exec) f.setExecutable(true, true);
    }

    private static String tSha(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        InputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally { in.close(); }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static PiComponentUpgrade.Plan tStage(File stage, String ver, String sha,
                                                   LinkedHashMap<String, String> files,
                                                   Map<String, Boolean> execs) throws Exception {
        if (stage.exists()) deleteTree(stage.toPath());
        List<PiComponentUpgrade.FileEntry> entries = new ArrayList<PiComponentUpgrade.FileEntry>();
        for (Map.Entry<String, String> e : files.entrySet()) {
            File f = new File(stage, e.getKey());
            tWrite(f, e.getValue(), execs != null && Boolean.TRUE.equals(execs.get(e.getKey())));
            entries.add(new PiComponentUpgrade.FileEntry(e.getKey(), f.length(), tSha(f)));
        }
        return new PiComponentUpgrade.Plan(ver, sha, "ubuntu-24.04.3", "v26.15.1",
                "operit2-v2.0.0-rc.3/termux-proot-5.1.107.78-bionic", "1.12.0",
                entries, new ArrayList<String>());
    }

    private static LinkedHashMap<String, String> tNewFiles(String ver) {
        LinkedHashMap<String, String> m = new LinkedHashMap<String, String>();
        m.put("opt/pi-roam/dist/main.js", "NEW_MAIN_JS " + ver + "\n");
        m.put("opt/pi-roam/dist/pi-roam.js", "NEW_PI_ENTRY\n");
        m.put("opt/pi-roam/package.json", "{\n \"name\": \"@earendil-works/pi-roam\", \"version\": \"1.12.0\"\n}\n");
        m.put("opt/pi-roam/plugins/home/server.ts", "NEW_SERVER\n");
        m.put("opt/pi-roam/plugins/home/new-file.ts", "NEW_ADDED_FILE\n");
        m.put("opt/pi-roam/plugins/home/newtool.sh", "#!/bin/sh\necho newtool\n");
        m.put("opt/pi-roam/plugins/home/swap-link.ts", "NEW_REPLACED_LINK_TARGET\n");
        m.put("opt/pi-roam-cache/facets/new.json", "{\"newCache\":true}\n");
        m.put("opt/pi-roam-cache/facet-cache-opt.mjs", "export const optimized = true;\n");
        m.put("opt/pi-roam-cache/base/manifest.json", "{\"schema\":1,\"outputs\":[]}\n");
        m.put("opt/pi-roam-cache/base/loader.mjs", "export async function loadBase(){ return undefined; }\n");
        m.put("opt/pi-roam-cache/base/files/_chord/web/base.test.js", "BASE_TEST_OUTPUT\n");
        m.put("opt/roam-extras/plugins/roam.environment/plugin.json",
                "{\n \"name\": \"roam.environment\", \"version\": \"0.2.1\"\n}\n");
        m.put("opt/roam-extras/plugins/roam.environment/prompt.ts", "NEW_ENV_PROMPT\n");
        m.put("opt/roam-payload.json", "{\n \"schema\": 1,\n \"payloadVersion\": \"" + ver
                + "\",\n \"distro\": \"ubuntu-24.04.3\",\n \"node\": \"v26.15.1\",\n"
                + " \"piRoam\": \"1.12.0\",\n \"proot\": \"operit2-v2.0.0-rc.3/termux-proot-5.1.107.78-bionic\"\n}\n");
        return m;
    }

    private static void tOldRootfs(File rootfs, File home, String oldSha, String oldVer) throws Exception {
        if (rootfs.exists()) deleteTree(rootfs.toPath());
        if (home.exists()) deleteTree(home.toPath());
        tWrite(new File(rootfs, "usr/bin/env"), "ENV_BIN\n", true);
        tWrite(new File(rootfs, "bin/sh"), "SH_BIN\n", true);
        tWrite(new File(rootfs, "opt/node/bin/node"), "NODE_BIN\n", true);
        tWrite(new File(rootfs, "opt/node/lib/node_modules/user-global/cli.js"), "USER_GLOBAL_PACKAGE\n", false);
        tWrite(new File(rootfs, "opt/pi-roam/package.json"),
                "{\n \"name\": \"@earendil-works/pi-roam\", \"version\": \"1.12.0\"\n}\n", false);
        tWrite(new File(rootfs, "opt/pi-roam/dist/pi-roam.js"), "OLD_PI_ENTRY\n", false);
        tWrite(new File(rootfs, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n", false);
        tWrite(new File(rootfs, "opt/pi-roam/dist/src/things/store.js"), "OLD_NON_OVERLAY_BASE_FILE\n", false);
        tWrite(new File(rootfs, "opt/pi-roam/plugins/home/server.ts"), "OLD_SERVER_USER_EDIT\n", false);
        tWrite(new File(rootfs, "opt/pi-roam/plugins/home/user-kept.ts"), "OLD_USER_KEPT\n", false);
        tWrite(new File(rootfs, "opt/pi-roam/node_modules/pkg/index.js"), "MODULE_OLD\n", false);
        tWrite(new File(rootfs, "opt/pi-roam-cache/facets/old.json"), "OLD_CACHE\n", false);
        tWrite(new File(rootfs, "opt/roam-extras/plugins/roam.environment/plugin.json"),
                "{\n \"name\": \"roam.environment\", \"version\": \"0.2.0\"\n}\n", false);
        tWrite(new File(rootfs, "opt/roam-extras/plugins/roam.environment/prompt.ts"), "OLD_ENV_PROMPT\n", false);
        tWrite(new File(rootfs, "opt/roam-extras/plugins/roam.environment/user-note.txt"), "USER EXTRAS NOTE\n", false);
        tWrite(new File(rootfs, "opt/roam-extras/plugins/user-custom/plugin.json"), "USER PLUGIN\n", false);
        tWrite(new File(rootfs, "opt/roam-extras/note.txt"), "EXTRAS ROOT NOTE\n", false);
        tWrite(new File(rootfs, "opt/roam-extras/userdir/keep.txt"), "EXTRAS USER DIR\n", false);
        // User-installed services/data outside Pi components, including /opt/node global packages.
        tWrite(new File(rootfs, "opt/SillyTavern/server.js"), "USER_SERVICE_OPT\n", false);
        tWrite(new File(rootfs, "opt/SillyTavern/data/settings.json"), "{\"user\":true}\n", false);
        tWrite(new File(rootfs, "usr/local/bin/mytool"), "#!/bin/sh\necho user\n", true);
        tWrite(new File(rootfs, "usr/local/lib/foo.txt"), "USR_LOCAL_LIB\n", false);
        tWrite(new File(rootfs, "etc/custom.conf"), "ETC_CUSTOM\n", false);
        tWrite(new File(rootfs, "etc/nginx/sites-enabled/site.conf"), "SERVER_WEB\n", false);
        tWrite(new File(rootfs, "var/lib/dpkg/status"), "DPKG_STATUS\n", false);
        tWrite(new File(rootfs, "var/lib/website/db.sqlite"), "SQLITE_DATA\n", false);
        tWrite(new File(rootfs, "var/www/html/index.html"), "WEB_ROOT\n", false);
        tWrite(new File(rootfs, "srv/web/app.py"), "SRV_APP\n", false);
        tWrite(new File(rootfs, "home/otheruser/file.txt"), "HOME_OTHER\n", false);
        tWrite(new File(rootfs, "root/rootfs-only.txt"), "ROOTFS_ROOT_PLACEHOLDER\n", false);
        tWrite(new File(rootfs, "opt/roam-payload.json"),
                "{\n \"schema\": 1,\n \"payloadVersion\": \"" + oldVer + "\",\n"
                + " \"distro\": \"ubuntu-24.04.3\",\n \"node\": \"v26.15.1\",\n"
                + " \"piRoam\": \"1.12.0\",\n \"proot\": \"operit2-v2.0.0-rc.3/termux-proot-5.1.107.78-bionic\"\n}\n", false);
        tWrite(new File(rootfs, ".roam-base.json"),
                "{\"archiveSha256\":\"" + oldSha + "\",\"payloadVersion\":\"" + oldVer
                + "\",\"extractedAt\":\"2026-12-26T00:00:00Z\",\"files\":41175}\n", false);
        // Symlinks: in-tree relative symlink + absolute link inside Pi dir, and user symlinks.
        Files.createSymbolicLink(new File(rootfs, "opt/pi-roam/plugins/home/link.ts").toPath(),
                Paths.get("server.ts"));
        Files.createSymbolicLink(new File(rootfs, "opt/pi-roam/plugins/home/escape.ts").toPath(),
                Paths.get("/etc/passwd"));
        Files.createSymbolicLink(new File(rootfs, "opt/pi-roam/plugins/home/swap-link.ts").toPath(),
                Paths.get("/srv/web/app.py"));
        Files.createSymbolicLink(new File(rootfs, "srv/current").toPath(), Paths.get("web"));
        Files.createSymbolicLink(new File(rootfs, "etc/absolute-link").toPath(), Paths.get("/srv/web"));
        Files.createSymbolicLink(new File(rootfs, "usr/local/bin/link-tool").toPath(), Paths.get("mytool"));
        Files.createSymbolicLink(new File(rootfs, "opt/roam-extras/user-link").toPath(), Paths.get("userdir"));
        // Persistent home (/root in PRoot).
        tWrite(new File(home, ".roam/extras-id"), oldSha, false);
        tWrite(new File(home, ".pi/roam/models.json"), "{\"models\":\"user\"}\n", false);
        tWrite(new File(home, ".pi/roam/server/store.sqlite"), "PI_SESSION_DATA\n", false);
        tWrite(new File(home, "pi-plugins/local.wallpaper-scrim/plugin.json"), "USER PLUGIN HOME\n", false);
        tWrite(new File(home, "projects/site/index.html"), "USER_PROJECT_HOME\n", false);
        Files.createSymbolicLink(new File(home, "projects/current").toPath(), Paths.get("site"));
    }

    private static boolean tText(File f, String want) {
        try {
            return f.isFile() && new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).equals(want);
        } catch (Exception e) { return false; }
    }

    private static boolean tLink(File f, String target) {
        try {
            return Files.isSymbolicLink(f.toPath()) && Files.readSymbolicLink(f.toPath()).toString().equals(target);
        } catch (Exception e) { return false; }
    }

    private static void tCheckUserData(File rootfs, File home, String label) {
        check(tText(new File(rootfs, "opt/node/lib/node_modules/user-global/cli.js"), "USER_GLOBAL_PACKAGE\n"),
                label + ": /opt/node user global package preserved");
        check(tText(new File(rootfs, "opt/SillyTavern/server.js"), "USER_SERVICE_OPT\n")
                && tText(new File(rootfs, "opt/SillyTavern/data/settings.json"), "{\"user\":true}\n"),
                label + ": /opt user service data preserved");
        check(tText(new File(rootfs, "usr/local/bin/mytool"), "#!/bin/sh\necho user\n")
                && new File(rootfs, "usr/local/bin/mytool").canExecute()
                && tText(new File(rootfs, "usr/local/lib/foo.txt"), "USR_LOCAL_LIB\n"),
                label + ": /usr/local files + exec bit preserved");
        check(tText(new File(rootfs, "etc/custom.conf"), "ETC_CUSTOM\n")
                && tText(new File(rootfs, "etc/nginx/sites-enabled/site.conf"), "SERVER_WEB\n"),
                label + ": /etc user configs preserved");
        check(tText(new File(rootfs, "var/lib/dpkg/status"), "DPKG_STATUS\n")
                && tText(new File(rootfs, "var/lib/website/db.sqlite"), "SQLITE_DATA\n")
                && tText(new File(rootfs, "var/www/html/index.html"), "WEB_ROOT\n"),
                label + ": /var data preserved");
        check(tText(new File(rootfs, "srv/web/app.py"), "SRV_APP\n"),
                label + ": /srv web data preserved");
        check(tText(new File(rootfs, "home/otheruser/file.txt"), "HOME_OTHER\n"),
                label + ": /home data preserved");
        check(tText(new File(rootfs, "root/rootfs-only.txt"), "ROOTFS_ROOT_PLACEHOLDER\n"),
                label + ": rootfs /root entry untouched (files/home is bind)");
        check(tLink(new File(rootfs, "srv/current"), "web")
                && tLink(new File(rootfs, "etc/absolute-link"), "/srv/web")
                && tLink(new File(rootfs, "usr/local/bin/link-tool"), "mytool")
                && tLink(new File(rootfs, "opt/roam-extras/user-link"), "userdir"),
                label + ": user symlinks preserved");
        check(tText(new File(rootfs, "opt/roam-extras/plugins/roam.environment/user-note.txt"), "USER EXTRAS NOTE\n")
                && tText(new File(rootfs, "opt/roam-extras/plugins/user-custom/plugin.json"), "USER PLUGIN\n")
                && tText(new File(rootfs, "opt/roam-extras/note.txt"), "EXTRAS ROOT NOTE\n")
                && tText(new File(rootfs, "opt/roam-extras/userdir/keep.txt"), "EXTRAS USER DIR\n"),
                label + ": user content inside /opt/roam-extras preserved");
        check(tText(new File(rootfs, "opt/pi-roam/dist/src/things/store.js"), "OLD_NON_OVERLAY_BASE_FILE\n"),
                label + ": non-overlay Pi base files preserved");
        check(tText(new File(rootfs, "opt/pi-roam/plugins/home/user-kept.ts"), "OLD_USER_KEPT\n")
                && tLink(new File(rootfs, "opt/pi-roam/plugins/home/link.ts"), "server.ts")
                && tLink(new File(rootfs, "opt/pi-roam/plugins/home/escape.ts"), "/etc/passwd"),
                label + ": non-overwritten Pi user files and symlinks preserved");
        check(tText(new File(home, "projects/site/index.html"), "USER_PROJECT_HOME\n")
                && tLink(new File(home, "projects/current"), "site")
                && tText(new File(home, ".pi/roam/server/store.sqlite"), "PI_SESSION_DATA\n")
                && tText(new File(home, ".pi/roam/models.json"), "{\"models\":\"user\"}\n")
                && tText(new File(home, "pi-plugins/local.wallpaper-scrim/plugin.json"), "USER PLUGIN HOME\n"),
                label + ": /root (files/home) user data preserved");
    }

    private static void testPiComponentUpgrade(File work) throws Exception {
        File root = new File(work, "pi-upgrade");
        root.mkdirs();
        String oldSha = PI_OLD_SHA, newSha = PI_NEW_SHA, oldVer = PI_OLD_VER, newVer = PI_NEW_VER;
        LinkedHashMap<String, String> newFiles = tNewFiles(newVer);
        Map<String, Boolean> execs = new HashMap<String, Boolean>();
        execs.put("opt/pi-roam/plugins/home/newtool.sh", Boolean.TRUE);

        // 1) Fresh detection + fresh markers (no backup).
        File missing = new File(root, "missing-rootfs");
        File empty = new File(root, "empty-rootfs"); empty.mkdirs();
        check(!PiComponentUpgrade.hasExistingRootfs(missing), "fresh: missing rootfs is not existing");
        check(!PiComponentUpgrade.hasExistingRootfs(empty), "fresh: empty dir is not existing Linux");
        File freshRoot = new File(root, "fresh-root"); File freshHome = new File(root, "fresh-home");
        tOldRootfs(freshRoot, freshHome, newSha, newVer);
        tWrite(new File(freshRoot, ".roam-base.json"),
                "{\"archiveSha256\":\"" + newSha + "\",\"payloadVersion\":\"" + newVer + "\"}\n", false);
        File freshStage = new File(root, "pi-stage-fresh");
        PiComponentUpgrade.Plan freshPlan = tStage(freshStage, newVer, newSha, newFiles, execs);
        check(!PiComponentUpgrade.isCurrent(freshRoot, freshHome, freshPlan), "fresh: not current before markers");
        check(!PiComponentUpgrade.isCurrentOrFreshPending(freshRoot, freshHome, freshPlan),
                "fresh: matching base marker alone is NOT treated as current/fresh-adopt");
        PiComponentUpgrade.Result fr = PiComponentUpgrade.markFreshInstall(freshRoot, freshHome, freshPlan);
        check(fr.ok && PiComponentUpgrade.isCurrent(freshRoot, freshHome, freshPlan),
                "fresh: markFreshInstall writes authoritative state + rootfs markers");
        check(!new File(freshHome, "roam-backups/pi-components").exists(), "fresh: no backup created on fresh install");
        PiComponentUpgrade.Result fr2 = PiComponentUpgrade.upgrade(freshRoot, freshHome, freshStage, freshPlan, PiComponentUpgrade.NO_HOOKS);
        check(fr2.ok && fr2.skipped && !fr2.updated, "fresh: second start skips update/backup");

        // 2) Base incompatibility fails explicitly and preserves the old Linux environment.
        File badRoot = new File(root, "bad-root"); File badHome = new File(root, "bad-home");
        tOldRootfs(badRoot, badHome, oldSha, oldVer);
        tWrite(new File(badRoot, "opt/roam-payload.json"),
                "{\"payloadVersion\":\"" + oldVer + "\",\"distro\":\"ubuntu-24.04.3\","
                + "\"node\":\"v20.0.0\",\"piRoam\":\"1.12.0\",\"proot\":\"p\"}\n", false);
        File badStage = new File(root, "pi-stage-bad");
        PiComponentUpgrade.Plan badPlan = tStage(badStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result br = PiComponentUpgrade.upgrade(badRoot, badHome, badStage, badPlan, PiComponentUpgrade.NO_HOOKS);
        check(!br.ok && "PI_BASE_INCOMPATIBLE".equals(br.errorCode), "base incompatible: explicit PI_BASE_INCOMPATIBLE");
        check(tText(new File(badRoot, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && tText(new File(badRoot, "opt/pi-roam/plugins/home/server.ts"), "OLD_SERVER_USER_EDIT\n")
                && tText(new File(badRoot, "opt/pi-roam/package.json"), "{\n \"name\": \"@earendil-works/pi-roam\", \"version\": \"1.12.0\"\n}\n")
                && !PiComponentUpgrade.hasPendingJournal(badRoot, badHome)
                && !new File(badHome, "roam-backups/pi-components").exists(),
                "base incompatible: no files changed, no journal, no backup");
        tCheckUserData(badRoot, badHome, "base incompatible");
        // Old Pi package base version mismatch also fails explicitly (not replaced with overlay only).
        File pkgRoot = new File(root, "pkg-root"); File pkgHome = new File(root, "pkg-home");
        tOldRootfs(pkgRoot, pkgHome, oldSha, oldVer);
        tWrite(new File(pkgRoot, "opt/pi-roam/package.json"),
                "{\"name\":\"@earendil-works/pi-roam\",\"version\":\"1.11.0\"}\n", false);
        PiComponentUpgrade.Result pr = PiComponentUpgrade.upgrade(pkgRoot, pkgHome, badStage, badPlan, PiComponentUpgrade.NO_HOOKS);
        check(!pr.ok && "PI_BASE_INCOMPATIBLE".equals(pr.errorCode)
                && tText(new File(pkgRoot, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n"),
                "old Pi package version mismatch: explicit stop without replacing /opt/pi-roam");

        // 3) Corrupt/missing marker must not trigger full replace; base meta allows targeted update.
        File corruptRoot = new File(root, "corrupt-root"); File corruptHome = new File(root, "corrupt-home");
        tOldRootfs(corruptRoot, corruptHome, oldSha, oldVer);
        tWrite(new File(corruptRoot, ".roam-base.json"), "not-json-broken-marker\n", false);
        File corruptStage = new File(root, "pi-stage-corrupt");
        PiComponentUpgrade.Plan corruptPlan = tStage(corruptStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result cr = PiComponentUpgrade.upgrade(corruptRoot, corruptHome, corruptStage, corruptPlan, PiComponentUpgrade.NO_HOOKS);
        check(cr.ok && cr.updated && cr.backupId.startsWith("meta-"), "marker anomaly: targeted update proceeds, oldId from meta, no full replace");
        check(PiComponentUpgrade.isCurrent(corruptRoot, corruptHome, corruptPlan), "marker anomaly: new markers written");
        check(readTextFile(new File(corruptRoot, ".roam-base.json")).contains("\"basePayloadVersion\":\"" + oldVer + "\""),
                "marker anomaly: basePayloadVersion records the OLD base version (captured before meta overwrite)");
        tCheckUserData(corruptRoot, corruptHome, "marker anomaly");

        // 4) Full 0.2.0 -> 0.2.1 scenario: preservation, backup, symlink, permissions, cold start.
        File mainRoot = new File(root, "main-root"); File mainHome = new File(root, "main-home");
        tOldRootfs(mainRoot, mainHome, oldSha, oldVer);
        for (int i = 0; i < 80; i++) {
            tWrite(new File(mainRoot, "opt/pi-roam/node_modules/bigmod/file" + i + ".js"),
                    "MODULE_" + i + "\n", false);
        }
        File mainStage = new File(root, "pi-stage-main");
        PiComponentUpgrade.Plan plan = tStage(mainStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result r = PiComponentUpgrade.upgrade(mainRoot, mainHome, mainStage, plan, PiComponentUpgrade.NO_HOOKS);
        check(r.ok && r.updated && oldSha.equals(r.backupId) && r.backupDir != null,
                "0.2.0->0.2.1: targeted upgrade succeeds with old-id backup dir");
        check(tText(new File(mainRoot, "opt/pi-roam/dist/main.js"), newFiles.get("opt/pi-roam/dist/main.js"))
                && tText(new File(mainRoot, "opt/pi-roam/plugins/home/server.ts"), "NEW_SERVER\n")
                && tText(new File(mainRoot, "opt/pi-roam/plugins/home/new-file.ts"), "NEW_ADDED_FILE\n")
                && tText(new File(mainRoot, "opt/pi-roam/plugins/home/swap-link.ts"), "NEW_REPLACED_LINK_TARGET\n")
                && tText(new File(mainRoot, "opt/pi-roam-cache/facets/new.json"), "{\"newCache\":true}\n")
                && tText(new File(mainRoot, "opt/pi-roam-cache/facet-cache-opt.mjs"), "export const optimized = true;\n")
                && tText(new File(mainRoot, "opt/pi-roam-cache/base/manifest.json"), "{\"schema\":1,\"outputs\":[]}\n")
                && tText(new File(mainRoot, "opt/pi-roam-cache/base/loader.mjs"),
                        "export async function loadBase(){ return undefined; }\n")
                && tText(new File(mainRoot, "opt/pi-roam-cache/base/files/_chord/web/base.test.js"), "BASE_TEST_OUTPUT\n")
                && tText(new File(mainRoot, "opt/roam-extras/plugins/roam.environment/plugin.json"),
                        "{\n \"name\": \"roam.environment\", \"version\": \"0.2.1\"\n}\n")
                && tText(new File(mainRoot, "opt/roam-payload.json"), newFiles.get("opt/roam-payload.json")),
                "0.2.0->0.2.1: new Pi component files applied");
        check(new File(mainRoot, "opt/pi-roam/plugins/home/newtool.sh").canExecute(),
                "0.2.0->0.2.1: executable bit preserved from update stage");
        check(tText(new File(mainRoot, "srv/web/app.py"), "SRV_APP\n")
                && !Files.isSymbolicLink(new File(mainRoot, "opt/pi-roam/plugins/home/swap-link.ts").toPath()),
                "0.2.0->0.2.1: replacing a symlink writes a regular file and never follows outside target");
        tCheckUserData(mainRoot, mainHome, "0.2.0->0.2.1");
        File baseMarker = new File(mainRoot, ".roam-base.json");
        String bm = readTextFile(baseMarker);
        check(bm.contains("\"archiveSha256\":\"" + newSha + "\"")
                && bm.contains("\"payloadVersion\":\"" + newVer + "\"")
                && bm.contains("\"upgradeMode\":\"app-overlay\"")
                && bm.contains("\"basePreserved\":true")
                && bm.contains("\"basePayloadVersion\":\"" + oldVer + "\"")
                && bm.contains("\"files\":41175"),
                "0.2.0->0.2.1: .roam-base.json commit marker updated with overlay provenance");
        check(PiComponentUpgrade.isCurrent(mainRoot, mainHome, plan)
                && !PiComponentUpgrade.hasPendingJournal(mainRoot, mainHome)
                && !mainStage.exists(),
                "0.2.0->0.2.1: state current, journal cleaned, stage removed");
        // Backup contents: complete old Pi dir/cache/extras/meta, symlink policy, hardlink space policy.
        File backup = r.backupDir;
        check(backup != null && backup.isDirectory()
                && backup.getPath().replace('\\', '/').endsWith("roam-backups/pi-components/" + oldSha)
                && tText(new File(backup, "COMPLETE"), "complete=true\nid=" + oldSha + "\n"),
                "backup: path keyed by old archiveSha + COMPLETE marker");
        check(tText(new File(backup, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && tText(new File(backup, "opt/pi-roam/dist/pi-roam.js"), "OLD_PI_ENTRY\n")
                && tText(new File(backup, "opt/pi-roam/package.json"),
                        "{\n \"name\": \"@earendil-works/pi-roam\", \"version\": \"1.12.0\"\n}\n")
                && tText(new File(backup, "opt/pi-roam/plugins/home/server.ts"), "OLD_SERVER_USER_EDIT\n")
                && tText(new File(backup, "opt/roam-extras/plugins/roam.environment/plugin.json"),
                        "{\n \"name\": \"roam.environment\", \"version\": \"0.2.0\"\n}\n")
                && tText(new File(backup, "opt/roam-extras/plugins/roam.environment/prompt.ts"), "OLD_ENV_PROMPT\n")
                && readTextFile(new File(backup, "opt/roam-payload.json")).contains(oldVer)
                && new File(backup, ".roam-base.json").isFile()
                && tLink(new File(backup, "opt/pi-roam/plugins/home/swap-link.ts"), "/srv/web/app.py"),
                "backup: old versions of changed Pi files + bundled extras + meta preserved");
        check(!new File(backup, "opt/pi-roam/node_modules/pkg/index.js").exists()
                && !new File(backup, "opt/pi-roam/node_modules/bigmod").exists()
                && !new File(backup, "opt/pi-roam-cache/base").exists()
                && !new File(backup, "opt/pi-roam-cache/facet-cache-opt.mjs").exists()
                && !new File(backup, "opt/pi-roam/dist/src/things/store.js").exists()
                && !new File(backup, "opt/pi-roam/plugins/home/user-kept.ts").exists()
                && new File(mainRoot, "opt/pi-roam/node_modules/pkg/index.js").isFile()
                && tText(new File(mainRoot, "opt/pi-roam/node_modules/pkg/index.js"), "MODULE_OLD\n")
                && new File(mainRoot, "opt/pi-roam/node_modules/bigmod/file79.js").isFile()
                && new File(mainRoot, "opt/pi-roam/plugins/home/user-kept.ts").isFile(),
                "backup: unchanged Pi base/node_modules/user plugins never copied or hardlinked (80-file tree stays live)");
        check(new File(backup, "opt/pi-roam/dist/main.js").isFile()
                && !Files.isSameFile(new File(mainRoot, "opt/pi-roam/dist/main.js").toPath(),
                        new File(backup, "opt/pi-roam/dist/main.js").toPath()),
                "backup: old overwritten file is a separate copy (new live differs)");
        tWrite(new File(mainRoot, "opt/roam-extras/plugins/roam.environment/user-note.txt"), "LIVE_EXTRAS_EDIT\n", false);
        check(tText(new File(backup, "opt/roam-extras/plugins/roam.environment/user-note.txt"), "USER EXTRAS NOTE\n")
                && !new File(backup, "opt/roam-extras/plugins/user-custom").exists(),
                "backup: bundled extras copied (not live-mutated); user-custom extras preserved live and not owned");
        check(!new File(backup, "opt/pi-roam/plugins/home/link.ts").exists()
                && !new File(backup, "opt/pi-roam/plugins/home/escape.ts").exists()
                && !new File(backup, "etc/passwd").exists(),
                "backup: non-overwritten Pi user symlinks are not copied; targets never followed");
        String bj = readTextFile(new File(backup, "backup.json"));
        String rd = readTextFile(new File(backup, "README.md"));
        check(bj.contains("\"complete\": true") && bj.contains("\"autoRestore\": false")
                && bj.contains("\"restorePolicy\": \"manual-only\"")
                && bj.contains("\"backupStrategy\": \"changed-files-only\"")
                && bj.contains("plugins/home/swap-link.ts -\\u003e /srv/web/app.py")
                && bj.contains("\"copiedFiles\": ") && bj.contains("\"symlinks\": [")
                && bj.contains("\"extrasBundled\": [") && bj.contains("\"piRoamCachePresent\": true"),
                "backup: backup.json records changed-files-only strategy, manual-only policy, symlinks, extras");
        check(rd.contains("/root/roam-backups/pi-components/" + oldSha)
                && rd.contains("不复制、不硬链接") && rd.contains("roam-backups/pi-roam-plugins/")
                && rd.contains("用户自己放的内容") && rd.contains("/opt/node") && rd.contains("手动找回"),
                "backup: README explains changed-files-only policy, guest path, user boundary and manual restore");
        check(new File(mainHome, "roam-backups/pi-roam-plugins/" + oldSha + "/COMPLETE").isFile(),
                "legacy plugin backup still produced");
        // Cold start after success must not repeat backup or extraction.
        String stateBefore = readTextFile(new File(mainHome, ".roam/pi-layer.json"));
        String bReadBefore = readTextFile(new File(backup, "README.md"));
        long bMtime = new File(backup, "README.md").lastModified();
        PiComponentUpgrade.Result again = PiComponentUpgrade.upgrade(mainRoot, mainHome,
                new File(root, "no-such-stage"), plan, PiComponentUpgrade.NO_HOOKS);
        check(again.ok && again.skipped && !again.updated
                && stateBefore.equals(readTextFile(new File(mainHome, ".roam/pi-layer.json")))
                && bReadBefore.equals(readTextFile(new File(backup, "README.md")))
                && bMtime == new File(backup, "README.md").lastModified(),
                "cold start: same payload skips update and does not repeat/modify backup");

        // 5) Stale owned files from the previous state are removed but kept in backup; user extras untouched.
        File staleRoot = new File(root, "stale-root"); File staleHome = new File(root, "stale-home");
        tOldRootfs(staleRoot, staleHome, oldSha, oldVer);
        tWrite(new File(staleRoot, "opt/pi-roam/plugins/home/removed-in-new.ts"), "STALE_OWNED\n", false);
        tWrite(new File(staleRoot, "opt/pi-roam-cache/facets/old-only.json"), "STALE_CACHE\n", false);
        tWrite(new File(staleRoot, "opt/roam-extras/plugins/roam.desktop/plugin.json"), "OLD_LEGACY_BUNDLED\n", false);
        tWrite(new File(staleHome, ".roam/extras-plugins.txt"), "roam.environment\nroam.desktop\n", false);
        tWrite(PiComponentUpgrade.stateFile(staleRoot, staleHome),
                "{\"schema\":1,\"archiveSha256\":\"" + oldSha + "\",\"ownedFiles\":["
                + "\"opt/pi-roam/plugins/home/removed-in-new.ts\","
                + "\"opt/pi-roam-cache/facets/old-only.json\"],\"bundledExtras\":[\"roam.environment\"]}\n", false);
        File staleStage = new File(root, "pi-stage-stale");
        PiComponentUpgrade.Plan stalePlan = tStage(staleStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result sr = PiComponentUpgrade.upgrade(staleRoot, staleHome, staleStage, stalePlan, PiComponentUpgrade.NO_HOOKS);
        check(sr.ok && !new File(staleRoot, "opt/pi-roam/plugins/home/removed-in-new.ts").exists()
                && !new File(staleRoot, "opt/pi-roam-cache/facets/old-only.json").exists()
                && tText(new File(sr.backupDir, "opt/pi-roam/plugins/home/removed-in-new.ts"), "STALE_OWNED\n")
                && tText(new File(sr.backupDir, "opt/pi-roam-cache/facets/old-only.json"), "STALE_CACHE\n")
                && tText(new File(sr.backupDir, "opt/roam-extras/plugins/roam.desktop/plugin.json"), "OLD_LEGACY_BUNDLED\n")
                && tText(new File(staleRoot, "opt/roam-extras/plugins/user-custom/plugin.json"), "USER PLUGIN\n"),
                "stale owned files deleted from live, preserved in backup; legacy bundled extras backed up; user extras untouched");

        // 6) Symlink parent in a Pi-owned path fails safely (no traversal, no modification).
        File symRoot = new File(root, "sym-root"); File symHome = new File(root, "sym-home");
        tOldRootfs(symRoot, symHome, oldSha, oldVer);
        deleteTree(new File(symRoot, "opt/pi-roam/plugins").toPath());
        Files.createSymbolicLink(new File(symRoot, "opt/pi-roam/plugins").toPath(), Paths.get("../../srv/web"));
        File symStage = new File(root, "pi-stage-sym");
        PiComponentUpgrade.Plan symPlan = tStage(symStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result syr = PiComponentUpgrade.upgrade(symRoot, symHome, symStage, symPlan, PiComponentUpgrade.NO_HOOKS);
        check(!syr.ok && ("PI_COMPONENT_SYMLINK".equals(syr.errorCode) || "PLUGIN_BACKUP_FAILED".equals(syr.errorCode))
                && Files.isSymbolicLink(new File(symRoot, "opt/pi-roam/plugins").toPath())
                && tText(new File(symRoot, "srv/web/app.py"), "SRV_APP\n")
                && !PiComponentUpgrade.hasPendingJournal(symRoot, symHome),
                "symlink parent in Pi component path: refused safely, outside files untouched");

        // 7) Preflight failure (bad stage hash) -> no live change, retry after fixing stage succeeds.
        File pfRoot = new File(root, "pf-root"); File pfHome = new File(root, "pf-home");
        tOldRootfs(pfRoot, pfHome, oldSha, oldVer);
        File pfStage = new File(root, "pi-stage-pf");
        PiComponentUpgrade.Plan pfPlan = tStage(pfStage, newVer, newSha, newFiles, execs);
        tWrite(new File(pfStage, "opt/pi-roam/dist/main.js"), "TAMPERED_STAGE\n", false);
        PiComponentUpgrade.Result pfr = PiComponentUpgrade.upgrade(pfRoot, pfHome, pfStage, pfPlan, PiComponentUpgrade.NO_HOOKS);
        check(!pfr.ok && "PI_STAGE_INVALID".equals(pfr.errorCode)
                && tText(new File(pfRoot, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && !new File(pfHome, "roam-backups/pi-components").exists()
                && !PiComponentUpgrade.hasPendingJournal(pfRoot, pfHome),
                "failure retry (preflight): bad stage rejected, live untouched, no backup/journal");
        File pfStage2 = new File(root, "pi-stage-pf2");
        PiComponentUpgrade.Plan pfPlan2 = tStage(pfStage2, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result pfr2 = PiComponentUpgrade.upgrade(pfRoot, pfHome, pfStage2, pfPlan2, PiComponentUpgrade.NO_HOOKS);
        check(pfr2.ok && pfr2.updated && PiComponentUpgrade.isCurrent(pfRoot, pfHome, pfPlan2),
                "failure retry (preflight): retry succeeds with fixed stage");

        // 8) Failure during backup: live untouched; retry creates one complete backup.
        File bfRoot = new File(root, "bf-root"); File bfHome = new File(root, "bf-home");
        tOldRootfs(bfRoot, bfHome, oldSha, oldVer);
        File bfStage = new File(root, "pi-stage-bf");
        PiComponentUpgrade.Plan bfPlan = tStage(bfStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Hooks backupFail = new PiComponentUpgrade.Hooks() {
            @Override public void onPhase(String phase, int index, String path) throws IOException {
                if ("backup-file".equals(phase) && index == 1) throw new IOException("injected backup failure");
            }
        };
        PiComponentUpgrade.Result bfr = PiComponentUpgrade.upgrade(bfRoot, bfHome, bfStage, bfPlan, backupFail);
        check(!bfr.ok && "PI_BACKUP_FAILED".equals(bfr.errorCode)
                && tText(new File(bfRoot, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && !PiComponentUpgrade.hasPendingJournal(bfRoot, bfHome)
                && !new File(bfHome, "roam-backups/pi-components/" + oldSha + "/COMPLETE").exists(),
                "failure retry (backup): live untouched, no journal/complete backup");
        PiComponentUpgrade.Result bfr2 = PiComponentUpgrade.upgrade(bfRoot, bfHome, bfStage, bfPlan, PiComponentUpgrade.NO_HOOKS);
        check(bfr2.ok && bfr2.updated && new File(bfHome, "roam-backups/pi-components/" + oldSha + "/COMPLETE").isFile(),
                "failure retry (backup): retry succeeds and writes complete backup");

        // 8b) Backup retry then apply failure: the retried complete backup must support exact rollback,
        // and a third attempt must reuse that backup without rebuilding it.
        File bbrRoot = new File(root, "bbr-root"); File bbrHome = new File(root, "bbr-home");
        tOldRootfs(bbrRoot, bbrHome, oldSha, oldVer);
        File bbrStage = new File(root, "pi-stage-bbr");
        PiComponentUpgrade.Plan bbrPlan = tStage(bbrStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Hooks backupFailOnce = new PiComponentUpgrade.Hooks() {
            @Override public void onPhase(String phase, int index, String path) throws IOException {
                if ("backup-file".equals(phase) && index == 1) throw new IOException("injected first backup failure");
            }
        };
        PiComponentUpgrade.Result bbr1 = PiComponentUpgrade.upgrade(bbrRoot, bbrHome, bbrStage, bbrPlan, backupFailOnce);
        File bbrBackup = new File(bbrHome, "roam-backups/pi-components/" + oldSha);
        check(!bbr1.ok && "PI_BACKUP_FAILED".equals(bbr1.errorCode)
                && !new File(bbrBackup, "COMPLETE").exists()
                && tText(new File(bbrRoot, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && !PiComponentUpgrade.hasPendingJournal(bbrRoot, bbrHome),
                "backup retry rollback: failed backup leaves no complete backup/journal and old files intact");
        PiComponentUpgrade.Hooks applyFailAfterBackup = new PiComponentUpgrade.Hooks() {
            @Override public void onPhase(String phase, int index, String path) throws IOException {
                if ("apply-file".equals(phase) && path != null && path.endsWith("roam.environment/prompt.ts"))
                    throw new IOException("injected apply failure after retried backup");
            }
        };
        PiComponentUpgrade.Result bbr2 = PiComponentUpgrade.upgrade(bbrRoot, bbrHome, bbrStage, bbrPlan, applyFailAfterBackup);
        check(!bbr2.ok && "PI_UPGRADE_FAILED".equals(bbr2.errorCode) && bbr2.detail.contains("回滚")
                && new File(bbrBackup, "COMPLETE").isFile()
                && !PiComponentUpgrade.hasPendingJournal(bbrRoot, bbrHome)
                && tText(new File(bbrRoot, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && tText(new File(bbrRoot, "opt/pi-roam/plugins/home/server.ts"), "OLD_SERVER_USER_EDIT\n")
                && tLink(new File(bbrRoot, "opt/pi-roam/plugins/home/swap-link.ts"), "/srv/web/app.py")
                && readTextFile(new File(bbrRoot, ".roam-base.json")).contains(oldSha)
                && !new File(bbrRoot, "opt/pi-roam/plugins/home/new-file.ts").exists()
                && !PiComponentUpgrade.isCurrent(bbrRoot, bbrHome, bbrPlan),
                "backup retry rollback: retried complete backup rolls back old files, symlink and marker on apply failure");
        String bbrReadBefore = readTextFile(new File(bbrBackup, "README.md"));
        long bbrMtime = new File(bbrBackup, "README.md").lastModified();
        PiComponentUpgrade.Result bbr3 = PiComponentUpgrade.upgrade(bbrRoot, bbrHome, bbrStage, bbrPlan, PiComponentUpgrade.NO_HOOKS);
        check(bbr3.ok && bbr3.updated && PiComponentUpgrade.isCurrent(bbrRoot, bbrHome, bbrPlan)
                && tText(new File(bbrRoot, "opt/pi-roam/dist/main.js"), newFiles.get("opt/pi-roam/dist/main.js"))
                && bbrReadBefore.equals(readTextFile(new File(bbrBackup, "README.md")))
                && bbrMtime == new File(bbrBackup, "README.md").lastModified(),
                "backup retry rollback: third attempt succeeds reusing the retried backup without rebuilding it");

        // 9) Failure during apply rolls back immediately (old version restored) and retry succeeds without new backup.
        File afRoot = new File(root, "af-root"); File afHome = new File(root, "af-home");
        tOldRootfs(afRoot, afHome, oldSha, oldVer);
        File afStage = new File(root, "pi-stage-af");
        PiComponentUpgrade.Plan afPlan = tStage(afStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Hooks applyFail = new PiComponentUpgrade.Hooks() {
            @Override public void onPhase(String phase, int index, String path) throws IOException {
                if ("apply-file".equals(phase) && path != null && path.endsWith("roam.environment/prompt.ts"))
                    throw new IOException("injected apply failure");
            }
        };
        PiComponentUpgrade.Result afr = PiComponentUpgrade.upgrade(afRoot, afHome, afStage, afPlan, applyFail);
        check(!afr.ok && "PI_UPGRADE_FAILED".equals(afr.errorCode) && afr.detail.contains("回滚")
                && tText(new File(afRoot, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && tText(new File(afRoot, "opt/pi-roam/plugins/home/server.ts"), "OLD_SERVER_USER_EDIT\n")
                && tLink(new File(afRoot, "opt/pi-roam/plugins/home/swap-link.ts"), "/srv/web/app.py")
                && tText(new File(afRoot, "srv/web/app.py"), "SRV_APP\n")
                && tText(new File(afRoot, "opt/roam-extras/plugins/roam.environment/prompt.ts"), "OLD_ENV_PROMPT\n")
                && !new File(afRoot, "opt/pi-roam/plugins/home/new-file.ts").exists()
                && !new File(afRoot, "opt/pi-roam-cache/base").exists()
                && !new File(afRoot, "opt/pi-roam-cache/facet-cache-opt.mjs").exists()
                && !PiComponentUpgrade.hasPendingJournal(afRoot, afHome)
                && !PiComponentUpgrade.isCurrent(afRoot, afHome, afPlan),
                "failure retry (apply): injected failure rolls back old Pi files + old symlink immediately");
        tCheckUserData(afRoot, afHome, "apply rollback");
        File afBackup = new File(afHome, "roam-backups/pi-components/" + oldSha);
        String afReadme = readTextFile(new File(afBackup, "README.md"));
        long afMtime = new File(afBackup, "README.md").lastModified();
        PiComponentUpgrade.Result afr2 = PiComponentUpgrade.upgrade(afRoot, afHome, afStage, afPlan, PiComponentUpgrade.NO_HOOKS);
        check(afr2.ok && afr2.updated && PiComponentUpgrade.isCurrent(afRoot, afHome, afPlan)
                && afReadme.equals(readTextFile(new File(afBackup, "README.md")))
                && afMtime == new File(afBackup, "README.md").lastModified(),
                "failure retry (apply): retry succeeds without repeating backup");
        // Ensure no duplicate backup dirs for the same old id.
        File[] backupIds = new File(afHome, "roam-backups/pi-components").listFiles();
        check(backupIds != null && backupIds.length == 1 && backupIds[0].getName().equals(oldSha),
                "failure retry: exactly one backup dir for old id");

        // 10) Simulated crash (uncaught Error mid-apply) leaves journal; next start rolls back and retry succeeds.
        File crRoot = new File(root, "cr-root"); File crHome = new File(root, "cr-home");
        tOldRootfs(crRoot, crHome, oldSha, oldVer);
        File crStage = new File(root, "pi-stage-cr");
        PiComponentUpgrade.Plan crPlan = tStage(crStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Hooks crash = new PiComponentUpgrade.Hooks() {
            @Override public void onPhase(String phase, int index, String path) throws IOException {
                if ("apply-file".equals(phase) && index == 2) throw new AssertionError("simulated process crash");
            }
        };
        boolean crashed = false;
        try {
            PiComponentUpgrade.upgrade(crRoot, crHome, crStage, crPlan, crash);
        } catch (AssertionError expected) { crashed = true; }
        check(crashed && PiComponentUpgrade.hasPendingJournal(crRoot, crHome)
                && PiComponentUpgrade.journalFile(crRoot, crHome).isFile()
                && crStage.isDirectory(),
                "interrupted upgrade: journal + stage remain for recovery");
        PiComponentUpgrade.Result rec = PiComponentUpgrade.recoverInterrupted(crRoot, crHome, PiComponentUpgrade.NO_HOOKS);
        check(rec.ok && rec.recovered && rec.rolledBack
                && !PiComponentUpgrade.hasPendingJournal(crRoot, crHome)
                && !PiComponentUpgrade.isCurrent(crRoot, crHome, crPlan)
                && tText(new File(crRoot, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && tText(new File(crRoot, "opt/pi-roam/plugins/home/server.ts"), "OLD_SERVER_USER_EDIT\n")
                && !new File(crRoot, "opt/pi-roam/plugins/home/new-file.ts").exists()
                && readTextFile(new File(crRoot, ".roam-base.json")).contains(oldSha)
                && tText(new File(crHome, "roam-backups/pi-components/" + oldSha + "/opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n"),
                "interrupted upgrade: recovery rolls back old Pi files + marker, backup intact");
        tCheckUserData(crRoot, crHome, "crash rollback");
        File crStage2 = new File(root, "pi-stage-cr2");
        PiComponentUpgrade.Plan crPlan2 = tStage(crStage2, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result cr2 = PiComponentUpgrade.upgrade(crRoot, crHome, crStage2, crPlan2, PiComponentUpgrade.NO_HOOKS);
        check(cr2.ok && cr2.updated && PiComponentUpgrade.isCurrent(crRoot, crHome, crPlan2)
                && tText(new File(crRoot, "opt/pi-roam/dist/main.js"), newFiles.get("opt/pi-roam/dist/main.js")),
                "interrupted upgrade: retry after rollback completes successfully");

        // 10b) Crash with lost stage directory: recovery falls back to full restore from backup.
        File fsRoot = new File(root, "fs-root"); File fsHome = new File(root, "fs-home");
        tOldRootfs(fsRoot, fsHome, oldSha, oldVer);
        File fsStage = new File(root, "pi-stage-fs");
        PiComponentUpgrade.Plan fsPlan = tStage(fsStage, newVer, newSha, newFiles, execs);
        boolean fsCrashed = false;
        try {
            PiComponentUpgrade.upgrade(fsRoot, fsHome, fsStage, fsPlan, crash);
        } catch (AssertionError expected) { fsCrashed = true; }
        deleteTree(fsStage.toPath());
        PiComponentUpgrade.Result fsRec = PiComponentUpgrade.recoverInterrupted(fsRoot, fsHome, PiComponentUpgrade.NO_HOOKS);
        check(fsCrashed && fsRec.ok && fsRec.recovered && fsRec.rolledBack
                && !PiComponentUpgrade.hasPendingJournal(fsRoot, fsHome)
                && tText(new File(fsRoot, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && tText(new File(fsRoot, "opt/pi-roam/dist/pi-roam.js"), "OLD_PI_ENTRY\n")
                && tText(new File(fsRoot, "opt/pi-roam-cache/facets/old.json"), "OLD_CACHE\n")
                && readTextFile(new File(fsRoot, ".roam-base.json")).contains(oldSha)
                && !new File(fsRoot, "opt/pi-roam/plugins/home/new-file.ts").exists()
                && tLink(new File(fsRoot, "opt/pi-roam/plugins/home/swap-link.ts"), "/srv/web/app.py"),
                "interrupted upgrade (stage lost): full restore from backup rolls back old Pi tree + marker");
        tCheckUserData(fsRoot, fsHome, "stage-lost rollback");
        File fsStage2 = new File(root, "pi-stage-fs2");
        PiComponentUpgrade.Plan fsPlan2 = tStage(fsStage2, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result fsRetry = PiComponentUpgrade.upgrade(fsRoot, fsHome, fsStage2, fsPlan2, PiComponentUpgrade.NO_HOOKS);
        check(fsRetry.ok && fsRetry.updated && PiComponentUpgrade.isCurrent(fsRoot, fsHome, fsPlan2),
                "interrupted upgrade (stage lost): retry succeeds after full rollback");

        // 11) Crash after commit marker but before state cleanup: recovery completes commit, no rollback.
        File cmRoot = new File(root, "cm-root"); File cmHome = new File(root, "cm-home");
        tOldRootfs(cmRoot, cmHome, oldSha, oldVer);
        File cmStage = new File(root, "pi-stage-cm");
        PiComponentUpgrade.Plan cmPlan = tStage(cmStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result cmr = PiComponentUpgrade.upgrade(cmRoot, cmHome, cmStage, cmPlan, PiComponentUpgrade.NO_HOOKS);
        check(cmr.ok, "commit recovery: initial upgrade succeeds");
        Files.deleteIfExists(new File(cmHome, ".roam/pi-layer.json").toPath());
        Files.deleteIfExists(PiComponentUpgrade.stateFile(cmRoot, cmHome).toPath());
        File cmStage2 = new File(root, "pi-stage-cm2");
        tStage(cmStage2, newVer, newSha, newFiles, execs);
        StringBuilder cmPlanFiles = new StringBuilder();
        for (String k : newFiles.keySet()) {
            if (cmPlanFiles.length() > 0) cmPlanFiles.append(',');
            cmPlanFiles.append('"').append(k).append('"');
        }
        tWrite(PiComponentUpgrade.journalFile(cmRoot, cmHome),
                "{\"phase\":\"apply\",\"oldId\":\"" + oldSha + "\",\"newArchiveSha256\":\"" + newSha
                + "\",\"payloadVersion\":\"" + newVer + "\",\"basePayloadVersion\":\"" + oldVer
                + "\",\"stageDir\":\""
                + cmStage2.getCanonicalPath().replace("\\", "\\\\") + "\",\"backupDir\":\""
                + cmr.backupDir.getCanonicalPath().replace("\\", "\\\\") + "\",\"planFiles\":["
                + cmPlanFiles + "],\"removePaths\":[]}\n", false);
        PiComponentUpgrade.Result cmRec = PiComponentUpgrade.recoverInterrupted(cmRoot, cmHome, PiComponentUpgrade.NO_HOOKS);
        check(cmRec.ok && cmRec.recovered && !cmRec.rolledBack
                && PiComponentUpgrade.isCurrent(cmRoot, cmHome, cmPlan)
                && !PiComponentUpgrade.hasPendingJournal(cmRoot, cmHome)
                && tText(new File(cmRoot, "opt/pi-roam/dist/main.js"), newFiles.get("opt/pi-roam/dist/main.js")),
                "commit recovery: committed marker completes state cleanup without rolling back");
    }

    private static void testUpgradeSafetyRegressions(File work) throws Exception {
        File root = new File(work, "pi-upgrade");
        String oldSha = PI_OLD_SHA, newSha = PI_NEW_SHA, oldVer = PI_OLD_VER, newVer = PI_NEW_VER;
        LinkedHashMap<String, String> newFiles = tNewFiles(newVer);
        Map<String, Boolean> execs = new HashMap<String, Boolean>();
        execs.put("opt/pi-roam/plugins/home/newtool.sh", Boolean.TRUE);

        // B1: stale path whose parent is a symlink must never delete/write the external target.
        File b1Root = new File(root, "b1-root"); File b1Home = new File(root, "b1-home");
        tOldRootfs(b1Root, b1Home, oldSha, oldVer);
        tWrite(new File(b1Root, "srv/web/foo.txt"), "USER_TARGET_DATA\n", false);
        Files.createSymbolicLink(new File(b1Root, "opt/pi-roam/oldlink").toPath(),
                Paths.get("../../srv/web"));
        tWrite(PiComponentUpgrade.stateFile(b1Root, b1Home),
                "{\"schema\":1,\"archiveSha256\":\"" + oldSha + "\",\"ownedFiles\":["
                + "\"opt/pi-roam/oldlink/foo.txt\"],\"bundledExtras\":[\"roam.environment\"]}\n", false);
        File b1Stage = new File(root, "pi-stage-b1");
        PiComponentUpgrade.Plan b1Plan = tStage(b1Stage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result b1r = PiComponentUpgrade.upgrade(b1Root, b1Home, b1Stage, b1Plan, PiComponentUpgrade.NO_HOOKS);
        check(!b1r.ok && "PI_COMPONENT_SYMLINK".equals(b1r.errorCode)
                && tText(new File(b1Root, "srv/web/foo.txt"), "USER_TARGET_DATA\n")
                && tLink(new File(b1Root, "opt/pi-roam/oldlink"), "../../srv/web")
                && tText(new File(b1Root, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && !PiComponentUpgrade.hasPendingJournal(b1Root, b1Home),
                "B1: stale path under symlink parent refused before backup/apply; external target untouched");

        // B1b: during rollback, a marker path replaced by a symlink must not overwrite its external target.
        File b1mRoot = new File(root, "b1m-root"); File b1mHome = new File(root, "b1m-home");
        tOldRootfs(b1mRoot, b1mHome, oldSha, oldVer);
        final File outsider = new File(root, "marker-outsider.txt");
        tWrite(outsider, "OUTSIDE_MARKER_MUST_NOT_CHANGE\n", false);
        File b1mStage = new File(root, "pi-stage-b1m");
        PiComponentUpgrade.Plan b1mPlan = tStage(b1mStage, newVer, newSha, newFiles, execs);
        final File b1mRootF = b1mRoot;
        final File b1mOutsider = outsider;
        PiComponentUpgrade.Hooks markerSymlinkFail = new PiComponentUpgrade.Hooks() {
            @Override public void onPhase(String phase, int index, String path) throws IOException {
                if ("apply-file".equals(phase) && path != null && path.endsWith("roam.environment/prompt.ts")) {
                    try {
                        Path marker = new File(b1mRootF, ".roam-base.json").toPath();
                        Files.deleteIfExists(marker);
                        // relative link escaping rootfs to the sibling host fixture file
                        Files.createSymbolicLink(marker, Paths.get("../marker-outsider.txt"));
                    } catch (IOException e) { throw e; }
                    throw new IOException("injected fail after marker symlink swap");
                }
            }
        };
        PiComponentUpgrade.Result b1mr = PiComponentUpgrade.upgrade(b1mRoot, b1mHome, b1mStage, b1mPlan, markerSymlinkFail);
        // The hook fires as a normal failure during apply; rollback must restore the real marker atomically without following symlink.
        check(!b1mr.ok, "B1b: injected apply failure returns failure");
        check(tText(b1mOutsider, "OUTSIDE_MARKER_MUST_NOT_CHANGE\n")
                && new File(b1mRoot, ".roam-base.json").isFile()
                && !Files.isSymbolicLink(new File(b1mRoot, ".roam-base.json").toPath())
                && readTextFile(new File(b1mRoot, ".roam-base.json")).contains(oldSha),
                "B1b: rollback replaces marker symlink atomically; external target untouched and old marker restored");

        // B2: crash recovery must restore complete journal plan even when stage files are partially missing.
        File b2Root = new File(root, "b2-root"); File b2Home = new File(root, "b2-home");
        tOldRootfs(b2Root, b2Home, oldSha, oldVer);
        File b2Stage = new File(root, "pi-stage-b2");
        PiComponentUpgrade.Plan b2Plan = tStage(b2Stage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Hooks crashAtServer = new PiComponentUpgrade.Hooks() {
            @Override public void onPhase(String phase, int index, String path) throws IOException {
                if ("apply-file".equals(phase) && path != null && path.endsWith("plugins/home/server.ts"))
                    throw new AssertionError("simulated crash mid-apply");
            }
        };
        boolean b2Crashed = false;
        try { PiComponentUpgrade.upgrade(b2Root, b2Home, b2Stage, b2Plan, crashAtServer); }
        catch (AssertionError expected) { b2Crashed = true; }
        check(b2Crashed && PiComponentUpgrade.hasPendingJournal(b2Root, b2Home)
                && tText(new File(b2Root, "opt/pi-roam/dist/main.js"), newFiles.get("opt/pi-roam/dist/main.js")),
                "B2: crash left new main.js applied + journal");
        // Damage the stage: remove files that were already applied (and one not yet).
        Files.deleteIfExists(new File(b2Stage, "opt/pi-roam/dist/main.js").toPath());
        Files.deleteIfExists(new File(b2Stage, "opt/pi-roam/plugins/home/new-file.ts").toPath());
        PiComponentUpgrade.Result b2Rec = PiComponentUpgrade.recoverInterrupted(b2Root, b2Home, PiComponentUpgrade.NO_HOOKS);
        check(b2Rec.ok && b2Rec.recovered && b2Rec.rolledBack
                && tText(new File(b2Root, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                && tText(new File(b2Root, "opt/pi-roam/plugins/home/server.ts"), "OLD_SERVER_USER_EDIT\n")
                && !new File(b2Root, "opt/pi-roam/plugins/home/new-file.ts").exists()
                && !new File(b2Root, "opt/pi-roam/plugins/home/newtool.sh").exists()
                && tText(new File(b2Root, "opt/pi-roam-cache/facets/old.json"), "OLD_CACHE\n")
                && !new File(b2Root, "opt/pi-roam-cache/facets/new.json").exists()
                && readTextFile(new File(b2Root, ".roam-base.json")).contains(oldSha)
                && !PiComponentUpgrade.isCurrent(b2Root, b2Home, b2Plan),
                "B2: partial stage cannot shrink rollback scope; all journal plan files restored/deleted safely");

        // B3: legacy rootfs.old recovery rules (never delete/drop the only old Linux copy).
        File legA = new File(root, "legacy-a");
        File legAOld = new File(legA, "rootfs.old");
        tWrite(new File(legAOld, "opt/node/bin/node"), "NODE\n", false);
        tWrite(new File(legAOld, "usr/bin/env"), "ENV\n", false);
        tWrite(new File(legAOld, "bin/sh"), "SH\n", false);
        tWrite(new File(legAOld, "srv/web/data.txt"), "OLD_LINUX_DATA\n", false);
        File legARoot = new File(legA, "rootfs");
        PiComponentUpgrade.Result legAr = PiComponentUpgrade.recoverLegacyRootfsOld(legARoot);
        check(legAr.ok && legAr.updated && legARoot.isDirectory() && !legAOld.exists()
                && tText(new File(legARoot, "srv/web/data.txt"), "OLD_LINUX_DATA\n"),
                "B3: orphan rootfs.old with old Linux restored to rootfs, user data preserved");
        File legB = new File(root, "legacy-b");
        File legBTarget = new File(legB, "outside");
        tWrite(new File(legBTarget, "keep.txt"), "KEEP\n", false);
        Files.createDirectories(legB.toPath());
        Files.createSymbolicLink(new File(legB, "rootfs.old").toPath(), Paths.get("outside"));
        PiComponentUpgrade.Result legBr = PiComponentUpgrade.recoverLegacyRootfsOld(new File(legB, "rootfs"));
        check(!legBr.ok && "ROOTFS_RECOVERY_REQUIRED".equals(legBr.errorCode)
                && Files.isSymbolicLink(new File(legB, "rootfs.old").toPath())
                && tText(new File(legBTarget, "keep.txt"), "KEEP\n")
                && !new File(legB, "rootfs").exists(),
                "B3: symlinked rootfs.old rejected, link/target/rootfs untouched");
        File legC = new File(root, "legacy-c");
        File legCOld = new File(legC, "rootfs.old"); legCOld.mkdirs();
        tWrite(new File(legCOld, "notes.txt"), "NOT_LINUX\n", false);
        PiComponentUpgrade.Result legCr = PiComponentUpgrade.recoverLegacyRootfsOld(new File(legC, "rootfs"));
        check(!legCr.ok && "ROOTFS_RECOVERY_REQUIRED".equals(legCr.errorCode)
                && tText(new File(legCOld, "notes.txt"), "NOT_LINUX\n")
                && !new File(legC, "rootfs").exists(),
                "B3: unrecognisable rootfs.old preserved with explicit error (no fresh overwrite)");
        File legD = new File(root, "legacy-d");
        tWrite(new File(legD, "rootfs/keep.txt"), "CUR\n", false);
        tWrite(new File(legD, "rootfs.old/old.txt"), "OLD\n", false);
        PiComponentUpgrade.Result legDr = PiComponentUpgrade.recoverLegacyRootfsOld(new File(legD, "rootfs"));
        check(legDr.ok && legDr.skipped && tText(new File(legD, "rootfs/keep.txt"), "CUR\n")
                && tText(new File(legD, "rootfs.old/old.txt"), "OLD\n"),
                "B3: existing rootfs present -> rootfs.old left untouched");

        // B4: untrusted/forged journal paths must be rejected without any deletion/overwrite.
        File b4Root = new File(root, "b4-root"); File b4Home = new File(root, "b4-home");
        tOldRootfs(b4Root, b4Home, oldSha, oldVer);
        tWrite(new File(b4Root, "srv/web/keep.txt"), "USER_KEEP\n", false);
        File b4Journal = PiComponentUpgrade.journalFile(b4Root, b4Home);
        String[][] badJournals = new String[][]{
                {"{\"phase\":\"apply\",\"oldId\":\"" + oldSha + "\",\"newArchiveSha256\":\"" + newSha
                        + "\",\"payloadVersion\":\"" + newVer + "\",\"stageDir\":\""
                        + b4Root.getCanonicalPath().replace("\\", "\\\\") + "\",\"backupDir\":\""
                        + new File(b4Home, "roam-backups/pi-components/" + oldSha).getCanonicalPath().replace("\\", "\\\\")
                        + "\",\"planFiles\":[\"opt/pi-roam/dist/main.js\"],\"removePaths\":[]}",
                        "stageDir outside pi-stage pattern"},
                {"{\"phase\":\"apply\",\"oldId\":\"" + oldSha + "\",\"newArchiveSha256\":\"" + newSha
                        + "\",\"payloadVersion\":\"" + newVer + "\",\"stageDir\":\""
                        + new File(root, "pi-stage-b4").getCanonicalPath().replace("\\", "\\\\")
                        + "\",\"backupDir\":\"/tmp/not-a-backup\",\"planFiles\":[\"opt/pi-roam/dist/main.js\"],\"removePaths\":[]}",
                        "backupDir outside expected backup root"},
                {"{\"phase\":\"apply\",\"oldId\":\"" + oldSha + "\",\"newArchiveSha256\":\"" + newSha
                        + "\",\"payloadVersion\":\"" + newVer + "\",\"stageDir\":\""
                        + new File(root, "pi-stage-b4").getCanonicalPath().replace("\\", "\\\\")
                        + "\",\"backupDir\":\""
                        + new File(b4Home, "roam-backups/pi-components/" + oldSha).getCanonicalPath().replace("\\", "\\\\")
                        + "\",\"planFiles\":[\"opt/pi-roam/../../srv/web/keep.txt\"],\"removePaths\":[]}",
                        "planFiles traversal path"},
                {"{\"phase\":\"apply\",\"oldId\":\"../bad\",\"newArchiveSha256\":\"" + newSha
                        + "\",\"payloadVersion\":\"" + newVer + "\",\"stageDir\":\""
                        + new File(root, "pi-stage-b4").getCanonicalPath().replace("\\", "\\\\")
                        + "\",\"backupDir\":\""
                        + new File(b4Home, "roam-backups/pi-components/../bad").getCanonicalPath().replace("\\", "\\\\")
                        + "\",\"planFiles\":[\"opt/pi-roam/dist/main.js\"],\"removePaths\":[]}",
                        "bad oldId"},
        };
        boolean b4AllRejected = true;
        for (String[] bj : badJournals) {
            tWrite(b4Journal, bj[0] + "\n", false);
            PiComponentUpgrade.Result b4r = PiComponentUpgrade.recoverInterrupted(b4Root, b4Home, PiComponentUpgrade.NO_HOOKS);
            boolean ok = !b4r.ok && "PI_RECOVERY_FAILED".equals(b4r.errorCode)
                    && tText(new File(b4Root, "srv/web/keep.txt"), "USER_KEEP\n")
                    && tText(new File(b4Root, "opt/pi-roam/dist/main.js"), "OLD_MAIN_JS\n")
                    && b4Journal.isFile();
            if (!ok) {
                b4AllRejected = false;
                System.out.println("  (forged journal accepted/mutated: " + bj[1] + " code=" + b4r.errorCode + ")");
            }
        }
        check(b4AllRejected, "B4: forged journal stage/backup/plan/oldId variants rejected without mutation");
        // Symlinked journal file itself must be refused, external target untouched.
        Files.deleteIfExists(b4Journal.toPath());
        File b4Outside = new File(root, "b4-journal-outsider.txt");
        tWrite(b4Outside, "JOURNAL_OUTSIDE\n", false);
        Files.createSymbolicLink(b4Journal.toPath(), Paths.get("../b4-journal-outsider.txt"));
        PiComponentUpgrade.Result b4sr = PiComponentUpgrade.recoverInterrupted(b4Root, b4Home, PiComponentUpgrade.NO_HOOKS);
        check(!b4sr.ok && "PI_RECOVERY_FAILED".equals(b4sr.errorCode)
                && tText(b4Outside, "JOURNAL_OUTSIDE\n")
                && tText(new File(b4Root, "srv/web/keep.txt"), "USER_KEEP\n")
                && Files.isSymbolicLink(b4Journal.toPath()),
                "B4: symlinked journal rejected; external target and rootfs untouched");
        Files.deleteIfExists(b4Journal.toPath());

        // Minor: guest-writable home mirror state cannot drive destructive stale deletion.
        File mirRoot = new File(root, "mir-root"); File mirHome = new File(root, "mir-home");
        tOldRootfs(mirRoot, mirHome, oldSha, oldVer);
        tWrite(new File(mirHome, ".roam/pi-layer.json"),
                "{\"schema\":1,\"archiveSha256\":\"" + oldSha + "\",\"ownedFiles\":["
                + "\"opt/pi-roam/plugins/home/user-kept.ts\"],\"bundledExtras\":[\"roam.environment\"]}\n", false);
        File mirStage = new File(root, "pi-stage-mir");
        PiComponentUpgrade.Plan mirPlan = tStage(mirStage, newVer, newSha, newFiles, execs);
        PiComponentUpgrade.Result mirr = PiComponentUpgrade.upgrade(mirRoot, mirHome, mirStage, mirPlan, PiComponentUpgrade.NO_HOOKS);
        check(mirr.ok && mirr.updated && tText(new File(mirRoot, "opt/pi-roam/plugins/home/user-kept.ts"), "OLD_USER_KEPT\n"),
                "minor: guest-writable mirror ownedFiles ignored; non-owned user file not stale-deleted");

        // Minor: a miswritten base marker with the new sha must not skip update/fresh-adopt.
        File misRoot = new File(root, "mis-root"); File misHome = new File(root, "mis-home");
        tOldRootfs(misRoot, misHome, oldSha, oldVer);
        tWrite(new File(misRoot, ".roam-base.json"),
                "{\"archiveSha256\":\"" + newSha + "\",\"payloadVersion\":\"" + newVer + "\"}\n", false);
        File misStage = new File(root, "pi-stage-mis");
        PiComponentUpgrade.Plan misPlan = tStage(misStage, newVer, newSha, newFiles, execs);
        check(!PiComponentUpgrade.isCurrentOrFreshPending(misRoot, misHome, misPlan),
                "minor: new-sha base marker alone is not current/pending");
        PiComponentUpgrade.Result misr = PiComponentUpgrade.upgrade(misRoot, misHome, misStage, misPlan, PiComponentUpgrade.NO_HOOKS);
        check(misr.ok && misr.updated && !misr.skipped
                && tText(new File(misRoot, "opt/pi-roam/dist/main.js"), newFiles.get("opt/pi-roam/dist/main.js")),
                "minor: miswritten marker does not skip update; Pi files actually updated");

        // Minor: orphan pi-stage-* directory cleanup (no journal active).
        File orphan = new File(root, "pi-stage-orphan");
        tWrite(new File(orphan, "junk.txt"), "JUNK\n", false);
        PiComponentUpgrade.cleanupOrphanStages(b2Root, b2Home);
        check(!orphan.exists(), "minor: orphan pi-stage-* directory cleaned");

        // Minor: partial-stage rollback also restores a previous authoritative state snapshot.
        // (Fresh old rootfs has no control state; rollback must remove any new state + preserve old marker.)
        check(!PiComponentUpgrade.isCurrent(b2Root, b2Home, b2Plan),
                "minor: rollback leaves no new authoritative state claiming the new payload");
    }

    private static void testJsonAndStartupFields() throws Exception {
        // ---- MiniJson ----
        Map<String, Object> parsed = MiniJson.parseObject(
                "{\"a\":\"x\\n\\u6d77\\u5cb8\",\"b\":[1,2.5,true,null],\"c\":{\"d\":\"</script>\"}}");
        check("x\n海岸".equals(parsed.get("a")), "MiniJson decodes escapes and unicode");
        check(MiniJson.stringify(parsed).contains("</script>"), "MiniJson stringify keeps literal string content");
        check("\\u003ca\\u003e".equals(MiniJson.scriptSafe("<a>")), "MiniJson scriptSafe escapes angle brackets");
        boolean badJson = false;
        try { MiniJson.parse("{\"a\":1}x"); } catch (Throwable t) { badJson = true; }
        check(badJson, "MiniJson rejects trailing garbage");
        check(Long.valueOf(42L).equals(MiniJson.parseObject("{\"n\":42}").get("n")), "MiniJson parses integers as Long");

        // ---- StartupTrace new independent fields ----
        StartupTrace.Builder tb = new StartupTrace.Builder();
        tb.kind = StartupTrace.KIND_COLD_REUSE;
        tb.instantMs = 11; tb.piHomeMs = 22; tb.handoffMs = 33; tb.codingInputMs = 44; tb.codingSendMs = 55;
        StartupTrace tt = tb.build();
        String line = tt.reportLine();
        check(line.contains("instant=11ms piHome=22ms handoff=33ms codingInput=44ms codingSend=55ms"),
                "startup report line carries independent instant/piHome/handoff/coding fields");
        String persisted = tt.toPersistedJson("2026-12-27T00:00:00.000Z", "0.2.3");
        check(persisted.contains("\"instantMs\":11") && persisted.contains("\"piHomeMs\":22")
                        && persisted.contains("\"handoffMs\":33") && persisted.contains("\"codingInputMs\":44")
                        && persisted.contains("\"codingSendMs\":55"),
                "persisted last-startup JSON carries the new fields");

    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) >= 0) out.write(buf, 0, r);
        in.close();
        return out.toByteArray();
    }

    private static String sha256File(File f) throws Exception {
        if (f == null || !f.isFile()) return "";
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        InputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) >= 0) md.update(buf, 0, r);
        } finally { in.close(); }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static void testJsSyntax(File work) throws Exception {
        File dir = new File(work, "js-scripts");
        deleteTree(dir.toPath());
        dir.mkdirs();
        Map<String, String> scripts = new LinkedHashMap<String, String>();
        scripts.put("helper", PiScripts.helperJs());
        scripts.put("piProbe", PiScripts.piProbeJs());
        scripts.put("startupStage", PiScripts.startupStageJs());
        scripts.put("desktopReady", PiScripts.desktopReadyJs());
        scripts.put("signInMarker", PiScripts.signInMarkerJs());
        scripts.put("piBack", PiScripts.piBackJs());
        scripts.put("statusPush", PiScripts.statusPushJs("{\"phase\":\"ready\"}"));
        scripts.put("safeArea", LocalWebScripts.safeAreaJs("12px", "0px", "0px", "6px"));
        scripts.put("barsProbe", LocalWebScripts.BARS_PROBE_JS);
        for (Map.Entry<String, String> e : scripts.entrySet()) {
            Files.write(new File(dir, e.getKey() + ".js").toPath(), e.getValue().getBytes(StandardCharsets.UTF_8));
        }
        String checkJs = ""
                + "import fs from 'node:fs';\n"
                + "import path from 'node:path';\n"
                + "import vm from 'node:vm';\n"
                + "const dir = process.argv[2];\n"
                + "let bad = 0; let count = 0;\n"
                + "for (const f of fs.readdirSync(dir).filter(n => n.endsWith('.js')).sort()) {\n"
                + "  count++;\n"
                + "  const code = fs.readFileSync(path.join(dir, f), 'utf8');\n"
                + "  try { new vm.Script(code, { filename: f }); }\n"
                + "  catch (e) { bad++; console.log('SYNTAX FAIL ' + f + ': ' + e.message); }\n"
                + "}\n"
                + "function env() {\n"
                + "  const attrs = { 'data-roam-desktop': 'ready', 'data-roam-version': '12', 'data-roam-state-hash': 'abc',\n"
                + "    'data-roam-coding-send-ready': 'true', 'data-roam-instant-idle': 'true', 'data-roam-current-page': '1', 'data-ready': 'true' };\n"
                + "  const launcher = { getAttribute: (k) => attrs[k] ?? null, getBoundingClientRect: () => ({ top: 255, bottom: 626, left: 20, right: 373, width: 353, height: 371 }) };\n"
                + "  const editable = { getBoundingClientRect: () => ({ width: 200, height: 40, top: 500, bottom: 540 }), isContentEditable: true,\n"
                + "    getAttribute: (k) => k === 'contenteditable' ? 'true' : (k === 'aria-disabled' ? null : null) };\n"
                + "  const rect = (t, b) => ({ getBoundingClientRect: () => ({ top: t, bottom: b, left: 20, right: 373, width: 353, height: b - t }) });\n"
                + "  const elems = { '[data-roam-launcher]': launcher, '[data-coding-app]:not([hidden])': {},\n"
                + "    '[data-coding-start] [contenteditable=\"true\"],[data-composer-field] [contenteditable=\"true\"]': editable,\n"
                + "    '[data-roam-launcher] .rl-head-a': rect(24, 140), '[data-roam-launcher] .rl-look': rect(20, 56),\n"
                + "    '[data-roam-launcher] .rl-grid': rect(255, 626), '[data-roam-launcher] .rl-page.is-current .rl-grid': rect(255, 626),\n"
                + "    '[data-roam-launcher] .rl-dots': rect(750, 762), '[data-roam-dock]': rect(778, 836) };\n"
                + "  const document = { documentElement: { getAttribute: (k) => attrs[k] ?? null, style: { setProperty() {} } },\n"
                + "    querySelector: (s) => elems[s] ?? null, querySelectorAll: () => [], addEventListener() {}, removeEventListener() {},\n"
                + "    createElement: () => ({}), body: { appendChild() {} } };\n"
                + "  const window = { innerWidth: 393, innerHeight: 852, __ROAM_STATUS__: null,\n"
                + "    RoamDesktop: { getState: () => ({ aiStatus: { kind: 'working' } }) }, dispatchEvent() {}, addEventListener() {} };\n"
                + "  const ctx = { window, document, getComputedStyle: () => ({ visibility: 'visible', display: 'block' }),\n"
                + "    setTimeout: () => 0, setInterval: () => 0, clearTimeout() {}, console, Promise, Date, JSON, Math, Error };\n"
                + "  ctx.globalThis = ctx;\n"
                + "  window.document = document;\n"
                + "  vm.createContext(ctx);\n"
                + "  return ctx;\n"
                + "}\n"
                + "function run(name, check) {\n"
                + "  try {\n"
                + "    const code = fs.readFileSync(path.join(dir, name + '.js'), 'utf8');\n"
                + "    const out = new vm.Script(code, { filename: name + '.js' }).runInContext(env());\n"
                + "    if (!check(out)) { bad++; console.log('STUB FAIL ' + name + ': ' + String(out)); }\n"
                + "  } catch (e) { bad++; console.log('STUB ERROR ' + name + ': ' + e.message); }\n"
                + "}\n"
                + "run('piProbe', (out) => { const m = JSON.parse(out); return m.d === true && m.p === true && m.v === '12' && m.h === 'abc' && m.pg === 1 && m.ai === 'working' && m.c === true && m.inp === true && m.send === true; });\n"
                + "const probe = new vm.Script(fs.readFileSync(path.join(dir,'startupStage.js'),'utf8'));\n"
                + "for (const [marker,expected] of [['home',1],['coding',2],['empty',0],['shell',0]]) {\n"
                + "  const ctx=env(); ctx.location={pathname:'/'}; ctx.document.body.innerText='';\n"
                + "  ctx.document.querySelector=s=>s.includes('[data-roam-launcher][data-ready=')&&marker==='home'||s.includes('[data-roam-home-app]')&&marker==='shell'||s==='[data-coding-app]'&&marker==='coding';\n"
                + "  if(probe.runInContext(ctx)!==expected)throw new Error('startup stage '+marker);\n"
                + "}\n"
                + "run('desktopReady', (out) => out === true);\n"
                + "run('signInMarker', (out) => out === false);\n"
                + "console.log('JS CHECK ' + count + ' scripts, ' + bad + ' problems');\n"
                + "process.exit(bad ? 1 : 0);\n";
        File checkFile = new File(work, "js-check.mjs");
        Files.write(checkFile.toPath(), checkJs.getBytes(StandardCharsets.UTF_8));
        String nodeBin = System.getenv("NODE26") != null ? System.getenv("NODE26") : "node";
        Process p = new ProcessBuilder(nodeBin, checkFile.getAbsolutePath(), dir.getAbsolutePath())
                .redirectErrorStream(true).start();
        String out = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        check(rc == 0, "JS syntax + DOM stub checks pass for all injected shell scripts ("
                + out.trim().replace("\n", "; ") + ")");
    }

    private static void testStartupMetricsConsentPaths(File work) throws Exception {
        File base = new File(work, "startup-metrics");
        if (base.exists()) deleteTree(base.toPath());
        base.mkdirs();
        final AtomicInteger calls = new AtomicInteger();
        StartupMetricsClient.Transport okTransport = (url, body, appVersion) -> {
            calls.incrementAndGet();
            return new StartupMetricsClient.Transport.Response(200);
        };
        StartupMetricsClient.Stages st = new StartupMetricsClient.Stages();
        st.instantMs = 12;
        st.waitedMs = 3;

        // Fresh install (unset): no prompt side effects, no network, no queue/state writes.
        File unsetDir = new File(base, "unset");
        calls.set(0);
        StartupMetricsClient unset = new StartupMetricsClient(unsetDir,
                "http://127.0.0.1:1/v1/startup-metrics", "0.2.4", 10, okTransport);
        check("unset".equals(unset.getConsentState()) && !unset.isConsentGranted(),
                "startup metrics default is unset/off");
        unset.recordEventNow(StartupMetricsClient.METRIC_INSTANT, "cold_reuse", "ok", st);
        unset.recordEventAsync(StartupMetricsClient.METRIC_INSTANT, "cold_reuse", "ok", st).get(5, TimeUnit.SECONDS);
        unset.flushAsync().get(5, TimeUnit.SECONDS);
        check(calls.get() == 0 && unset.pendingCount() == 0
                        && !new File(unsetDir, "state.json").exists()
                        && !new File(unsetDir, "queue").exists(),
                "unset consent: no upload, no persisted queue/state, no consent choice written");
        unset.close();

        // Existing denied choice survives: remains denied, never uploads.
        File deniedDir = new File(base, "denied");
        deniedDir.mkdirs();
        File deniedState = new File(deniedDir, "state.json");
        Files.write(deniedState.toPath(), "{\"schema\":1,\"consent\":\"denied\"}\n".getBytes(StandardCharsets.UTF_8));
        calls.set(0);
        StartupMetricsClient denied = new StartupMetricsClient(deniedDir,
                "http://127.0.0.1:1/v1/startup-metrics", "0.2.4", 10, okTransport);
        check("denied".equals(denied.getConsentState()) && !denied.isConsentGranted(),
                "existing denied choice is preserved across upgrade");
        denied.recordEventNow(StartupMetricsClient.METRIC_PI_HOME, "update", "ok", st);
        denied.recordEventAsync(StartupMetricsClient.METRIC_PI_HOME, "update", "ok", st).get(5, TimeUnit.SECONDS);
        denied.flushAsync().get(5, TimeUnit.SECONDS);
        check(calls.get() == 0 && denied.pendingCount() == 0
                        && !new File(deniedDir, "queue").exists()
                        && new String(Files.readAllBytes(deniedState.toPath()), StandardCharsets.UTF_8).contains("\"denied\""),
                "denied consent: no upload, no queue, stored denied state unchanged");
        denied.close();

        // Existing granted choice survives: still uploads without any prompt/decision.
        File grantedDir = new File(base, "granted");
        grantedDir.mkdirs();
        File grantedState = new File(grantedDir, "state.json");
        Files.write(grantedState.toPath(), "{\"schema\":1,\"consent\":\"granted\"}\n".getBytes(StandardCharsets.UTF_8));
        calls.set(0);
        StartupMetricsClient granted = new StartupMetricsClient(grantedDir,
                "http://127.0.0.1:1/v1/startup-metrics", "0.2.4", 10, okTransport);
        check("granted".equals(granted.getConsentState()) && granted.isConsentGranted(),
                "existing granted choice is preserved across upgrade");
        granted.recordEventAsync(StartupMetricsClient.METRIC_CODING_INPUT, "hot_resume", "ok", st).get(5, TimeUnit.SECONDS);
        check(calls.get() == 1 && granted.pendingCount() == 0
                        && new String(Files.readAllBytes(grantedState.toPath()), StandardCharsets.UTF_8).contains("\"granted\""),
                "granted consent: uploads normally and keeps granted state");
        granted.close();
    }

    private static boolean inspectElfAarch64(File f) throws IOException {
        byte[] head = new byte[20];
        InputStream in = new FileInputStream(f);
        try {
            int off = 0;
            while (off < 20) {
                int n = in.read(head, off, 20 - off);
                if (n < 0) return false;
                off += n;
            }
        } finally { in.close(); }
        return head[0] == 0x7F && head[1] == 'E' && head[2] == 'L' && head[3] == 'F'
                && head[4] == 2 && head[5] == 1 && (head[18] & 0xFF) == 0xB7 && (head[19] & 0xFF) == 0;
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(p) || !Files.isDirectory(p)) {
            Files.deleteIfExists(p);
            return;
        }
        try (java.util.stream.Stream<Path> st = Files.list(p)) {
            for (Path c : (Iterable<Path>) st::iterator) deleteTree(c);
        }
        Files.deleteIfExists(p);
    }
}
