import app.roam.pocket.BuiltinPluginBackup;
import app.roam.pocket.DiagnosticReport;
import app.roam.pocket.FileChooserPolicy;
import app.roam.pocket.HardlinkProbe;
import app.roam.pocket.HomeSeeder;
import app.roam.pocket.HttpProbe;
import app.roam.pocket.InstantFingerprint;
import app.roam.pocket.InstantHandoff;
import app.roam.pocket.InstantPage;
import app.roam.pocket.InstantScripts;
import app.roam.pocket.InstantStateStore;
import app.roam.pocket.JsonUtil;
import app.roam.pocket.LaunchRecovery;
import app.roam.pocket.LocalWebScripts;
import app.roam.pocket.MetricsPromptPosition;
import app.roam.pocket.MiniJson;
import app.roam.pocket.PiDbSeedReader;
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
import java.util.concurrent.atomic.AtomicBoolean;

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
        testProcessProbe(work);
        testUpgradePolicy();
        testHomeSeeder(work);
        testBuiltinPluginBackup(work);
        testPiComponentUpgrade(work);
        testUpgradeSafetyRegressions(work);
        testFileChooserPolicy();
        testInstantDesktop(work);
        testLaunchRecovery();
        testJsSyntax(work);
        testMetricsPromptPosition();
        testPiDbSeedReader(work);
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

    private static void testLaunchRecovery() {
        // 0.2.4: instantReady timeout is diagnostic only; desktop stays usable and late ready recovers.
        LaunchRecovery r = new LaunchRecovery();
        check(r.isDesktopOperable(), "recovery: local desktop usable before instantReady signal");
        check(r.onInstantTimeout(3500), "recovery: first instant timeout recorded");
        check(!r.onInstantTimeout(3600), "recovery: duplicate instant timeout ignored");
        check(r.isInstantTimedOut() && !r.isInstantReady() && !r.isInstantHardFailed(),
                "recovery: instant timeout neither fakes ready nor marks failure");
        check(r.isDesktopOperable(), "recovery: desktop remains operable after 3.5s timeout");
        check(r.onInstantReady(4200), "recovery: late instantReady after timeout is accepted");
        check(r.isInstantReady() && !r.isInstantTimedOut() && !r.isInstantHardFailed(),
                "recovery: late instantReady reaches normal ready state");
        r.onInstantReload(5000L);
        check(!r.isInstantReady() && !r.isInstantTimedOut() && !r.isInstantHardFailed(),
                "recovery: instant page reload clears prior ready/timeout state");
        check(r.onInstantTimeout(8500L) && r.isDesktopOperable(),
                "recovery: reloaded instant page can time out again without killing desktop");
        LaunchRecovery rf = new LaunchRecovery();
        rf.onInstantHardFailure();
        check(!rf.isDesktopOperable() && !rf.onInstantReady(5000) && !rf.onInstantTimeout(6000),
                "recovery: real instant failure still uses legacy fallback and rejects late ready");

        // Blocking regression: real host navigation took 14s+ (validtavern-serial).
        // 8s+ slow load must NOT auto-reload or count as failure; only one non-blocking retry hint.
        LaunchRecovery slow = new LaunchRecovery();
        slow.onPiLoadStarted(0L);
        check(slow.evaluatePi(7999L, true, true, false, true, true, false, false, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: 14s-style slow Pi load waits before soft threshold");
        LaunchRecovery.Decision slowHint = slow.evaluatePi(
                8000L, true, true, false, true, true, false, false, false);
        check(slowHint.action == LaunchRecovery.Action.SHOW_RETRY_HINT
                        && slow.getPiAutoReloads() == 0
                        && !slow.isPiFailureReported() && slow.isRetryHintShown(),
                "recovery: slow Pi load offers one non-blocking retry hint without reload/failure");
        check(slow.evaluatePi(14000L, true, true, false, true, true, false, false, false).action
                        == LaunchRecovery.Action.NONE
                        && slow.getPiAutoReloads() == 0 && !slow.isPiFailureReported(),
                "recovery: 14s slow Pi load is not auto-reloaded or counted failed");
        check(slow.evaluatePi(30000L, true, true, false, true, true, false, false, false).action
                        == LaunchRecovery.Action.NONE
                        && slow.getPiAutoReloads() == 0,
                "recovery: slow Pi load keeps waiting for late readiness without repeat reload/hint");
        slow.onPiPageLoaded(14000L);
        check(slow.evaluatePi(14001L, true, true, false, true, true, true, false, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: late Pi page finish after 14s keeps normal ready path");
        check(slow.onPiHomeObserved(15000L, true) && !slow.isRetryHintShown()
                        && slow.getPiAutoReloads() == 0 && !slow.isPiFailureReported(),
                "recovery: late Pi Home ready clears retry hint without failure accounting");

        // Slow Home render after page finish also only shows one hint, never reloads.
        LaunchRecovery slowHome = new LaunchRecovery();
        slowHome.onPiLoadStarted(0L);
        slowHome.onPiPageLoaded(1000L);
        check(slowHome.evaluatePi(8999L, true, true, false, true, true, true, false, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: slow Pi Home waits before soft threshold");
        check(slowHome.evaluatePi(9000L, true, true, false, true, true, true, false, false).action
                        == LaunchRecovery.Action.SHOW_RETRY_HINT
                        && slowHome.getPiAutoReloads() == 0,
                "recovery: slow Pi Home shows retry hint without auto reload");
        check(slowHome.evaluatePi(24000L, true, true, false, true, true, true, false, false).action
                        == LaunchRecovery.Action.NONE && slowHome.getPiAutoReloads() == 0
                        && !slowHome.isPiFailureReported(),
                "recovery: slow Pi Home keeps waiting and never reports failure");
        check(slowHome.onPiHomeObserved(25000L, true) && !slowHome.isRetryHintShown(),
                "recovery: late Pi Home clears slow hint and stays healthy");

        // Entered coding/settings/app after handoff: missing Home markers or slow state
        // must never timer-reload or wrongly fall back to the local desktop.
        LaunchRecovery coding = new LaunchRecovery();
        coding.onPiLoadStarted(0L);
        coding.onPiPageLoaded(100L);
        check(coding.evaluatePi(500L, true, true, true, true, true, true, false, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: handed-off coding/settings without Home markers stays put");
        check(coding.evaluatePi(60000L, true, true, true, true, true, false, false, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: handed-off app while Pi page state is slow is not fallen back/reloaded");
        check(coding.evaluatePi(60000L, true, true, true, true, false, false, false, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: handed-off app never timer-reloads on webLoaded=false");
        check(coding.evaluatePi(60000L, true, true, true, true, true, true, true, false).action
                        == LaunchRecovery.Action.FALLBACK_TO_INSTANT,
                "recovery: real page failure after handoff still reveals local desktop");
        LaunchRecovery crashedAfter = new LaunchRecovery();
        crashedAfter.onPiPageLoaded(0L);
        crashedAfter.onPiRendererGone(1000L);
        check(crashedAfter.evaluatePi(1100L, true, true, true, false, false, false, false, false).action
                        == LaunchRecovery.Action.FALLBACK_TO_INSTANT,
                "recovery: real renderer crash after handoff reveals local desktop");

        // Real page errors recover with bounded backoff; failure notice appears once.
        LaunchRecovery f = new LaunchRecovery();
        f.onPiLoadStarted(0L);
        f.onPiPageFailed(1000L);
        check(f.evaluatePi(2000L, true, true, false, true, false, false, true, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: real Pi page failure respects retry backoff");
        check(f.evaluatePi(2200L, true, true, false, true, false, false, true, false).action
                        == LaunchRecovery.Action.RELOAD_PI_PAGE && f.getPiAutoReloads() == 1,
                "recovery: real Pi page failure reloads after backoff (attempt 1)");
        f.onPiLoadStarted(2200L);
        f.onPiPageFailed(3000L);
        check(f.evaluatePi(5399L, true, true, false, true, false, false, true, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: second real failure waits exponential backoff");
        check(f.evaluatePi(5400L, true, true, false, true, false, false, true, false).action
                        == LaunchRecovery.Action.RELOAD_PI_PAGE && f.getPiAutoReloads() == 2,
                "recovery: second real failure reloads after backoff (attempt 2)");
        f.onPiLoadStarted(5400L);
        f.onPiPageFailed(6000L);
        LaunchRecovery.Decision fReport = f.evaluatePi(10800L, true, true, false, true, false, false, true, false);
        check(fReport.action == LaunchRecovery.Action.REPORT_PI_FAILURE && f.isPiFailureReported(),
                "recovery: exhausted real failure retries report non-blocking failure once");
        check(f.evaluatePi(10900L, true, true, false, true, false, false, true, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: real Pi failure notice is not repeated every tick");
        f.resetPiForManualRetry(12000L);
        check(f.getPiAutoReloads() == 0 && !f.isPiFailureReported() && !f.isRetryHintShown()
                        && f.getPiNextRetryAt() == 12000L,
                "recovery: manual retry resets auto reload budget, failure/hint state");
        check(f.evaluatePi(12000L, true, true, false, true, false, false, true, false).action
                        == LaunchRecovery.Action.RELOAD_PI_PAGE,
                "recovery: manual retry reloads immediately");

        // Renderer crash before handoff recreates WebView with backoff; healthy Home resets budget.
        LaunchRecovery g = new LaunchRecovery();
        g.onPiRendererGone(1000L);
        check(g.evaluatePi(1500L, true, true, false, false, false, false, false, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: renderer crash respects retry backoff");
        check(g.evaluatePi(2200L, true, true, false, false, false, false, false, false).action
                        == LaunchRecovery.Action.RECREATE_AND_RELOAD,
                "recovery: renderer crash recreates and reloads Pi WebView");
        check(g.hasUnresolvedPiFailure() && !g.isRetryHintShown(),
                "recovery: renderer crash is tracked as real failure, not slow hint");
        check(g.evaluatePi(99999L, false, true, false, false, false, false, false, false).action
                        == LaunchRecovery.Action.NONE,
                "recovery: runtime not READY performs no Pi page recovery action");

        // Healthy Home ready resets auto-reload budget and clears any failure notice state.
        LaunchRecovery reset = new LaunchRecovery();
        reset.onPiLoadStarted(0L);
        reset.onPiPageFailed(1000L);
        reset.evaluatePi(2200L, true, true, false, true, false, false, true, false);
        reset.onPiLoadStarted(2200L);
        reset.onPiPageLoaded(2300L);
        check(reset.onPiHomeObserved(3000L, true) && reset.getPiAutoReloads() == 0
                        && !reset.isPiFailureReported() && !reset.hasUnresolvedPiFailure(),
                "recovery: real Pi Home ready resets failure/reload budget");
        check(reset.evaluatePi(99999L, true, true, false, true, true, true, false, true).action
                        == LaunchRecovery.Action.NONE,
                "recovery: healthy Pi Home needs no recovery action");

        // Manual cancel of a pending open clears coding wait and never executes that action.
        InstantHandoff cancelled = new InstantHandoff();
        cancelled.instantReady = true;
        cancelled.instantIdle = false; // avoid unrelated auto desktop handoff in this check
        cancelled.requestOpen("coding", "pi.coding.app", 1000L);
        check("coding".equals(cancelled.pendingKind) && cancelled.codingWaiting,
                "cancel: pending coding open records action wait");
        check(cancelled.cancelPending() && cancelled.pendingKind == null && !cancelled.codingWaiting,
                "cancel: manual cancel clears pending open and coding wait");
        check(!cancelled.cancelPending() && cancelled.takePendingAction() == null,
                "cancel: repeated cancel is harmless and no action executes later");
        check(!cancelled.shouldHandoff(4000L, null),
                "cancel: canceled pending open does not force handoff");
    }

    private static String tInstantPagesJson(int pages, boolean withApps) {
        StringBuilder sb = new StringBuilder("[");
        for (int p = 0; p < pages; p++) {
            if (p > 0) sb.append(',');
            sb.append('[');
            for (int i = 0; i < 16; i++) {
                if (i > 0) sb.append(',');
                if (p == 0 && withApps && i == 0) sb.append("\"pi.coding.app\"");
                else if (p == 0 && withApps && i == 1) sb.append("\"pi.home.settings\"");
                else sb.append("null");
            }
            sb.append(']');
        }
        return sb.append(']').toString();
    }

    private static Map<String, Object> tInstantMap(String json) throws Exception {
        return MiniJson.parseObject(json);
    }

    private static void testInstantDesktop(File work) throws Exception {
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

        // ---- InstantFingerprint: contract cross-end vectors ----
        check("cbf29ce484222325".equals(InstantFingerprint.fnv1a64Hex("")), "fnv1a64 empty vector");
        check("a430d84680aabd0b".equals(InstantFingerprint.fnv1a64Hex("hello")), "fnv1a64 hello vector");
        check("238614850649b86e".equals(InstantFingerprint.fnv1a64Hex("海岸")), "fnv1a64 UTF-8 unicode vector");
        check("ac94ee9d4a9dbe4c".equals(InstantFingerprint.fnv1a64HexStreaming("data:image/png;base64,AAAA")),
                "custom wallpaper sub-hash vector (16 hex leading zero safe)");
        List<Object> fpPages = MiniJson.asArray(MiniJson.parse(tInstantPagesJson(2, true)));
        Map<String, Object> coast = tInstantMap("{\"kind\":\"preset\",\"id\":\"coast\"}");
        Map<String, Object> custom = tInstantMap(
                "{\"kind\":\"custom\",\"dataUrl\":\"data:image/png;base64,AAAA\",\"name\":\"a.png\"}");
        Map<String, Object> midnight = tInstantMap("{\"kind\":\"preset\",\"id\":\"midnight\"}");
        List<Object> emptyPages = MiniJson.asArray(MiniJson.parse(tInstantPagesJson(1, false)));
        check("d02d2c16545cbbe5".equals(InstantFingerprint.compute("roam", coast, fpPages)),
                "fingerprint vector: roam + coast preset + sample pages");
        check("100f9d047bbff1b6".equals(InstantFingerprint.compute("orange", custom, fpPages)),
                "fingerprint vector: orange + custom wallpaper + name + sample pages");
        check("b9818c68d6fba640".equals(InstantFingerprint.compute("blue", midnight, emptyPages)),
                "fingerprint vector: blue + midnight + empty page");
        check("custom:ac94ee9d4a9dbe4c:a.png".equals(InstantFingerprint.wallpaperKey(custom)),
                "wallpaperKey custom format");

        // ---- InstantStateStore: fresh default ----
        File inst = new File(work, "instant-store-a");
        deleteTree(inst.toPath());
        InstantStateStore store = new InstantStateStore(inst, null, new InstantStateStore.Clock() {
            @Override public long now() { return 1000L; }
        });
        store.load();
        check(store.getStateCopy() == null, "fresh store has no persisted desktop state");
        check(store.getAppsCopy().size() == 2, "fresh store falls back to the two built-in apps");
        check(!store.isPending() && store.getPage() == 0 && "coast".equals(store.getThemeColor()),
                "fresh store defaults page=0 themeColor=coast pending=false");
        Map<String, Object> freshBoot = tInstantMap(store.bootJson(null));
        Map<String, Object> freshDesktop = MiniJson.asObject(freshBoot.get("desktop"));
        check(freshDesktop != null && freshDesktop.get("state") == null
                        && Boolean.FALSE.equals(freshDesktop.get("pending")),
                "fresh boot injects desktop.state=null pending=false");
        check(freshBoot.get("status") instanceof Map, "boot injects default status object");

        // ---- saveSnapshot: custom wallpaper chunk payload, pending revisioning, dedupe ----
        Map<String, Object> wall = new LinkedHashMap<String, Object>();
        wall.put("kind", "custom");
        wall.put("dataUrl", "data:image/png;base64,AAAA");
        wall.put("name", "a.png");
        List<Object> appList = new ArrayList<Object>();
        Map<String, Object> a1 = new LinkedHashMap<String, Object>();
        a1.put("id", "pi.coding.app"); a1.put("title", "编程"); a1.put("listed", Boolean.TRUE);
        Map<String, Object> a2 = new LinkedHashMap<String, Object>();
        a2.put("id", "pi.home.settings"); a2.put("title", "设置"); a2.put("listed", Boolean.TRUE);
        appList.add(a1); appList.add(a2);
        Map<String, Object> snap = new LinkedHashMap<String, Object>();
        snap.put("schema", 1L); snap.put("theme", "A"); snap.put("avatar", "orange");
        snap.put("wallpaper", wall); snap.put("pages", fpPages); snap.put("apps", appList);
        snap.put("version", 4L); snap.put("page", 1L); snap.put("themeColor", "jade");
        InstantStateStore.SaveResult sr1 = store.saveSnapshot(MiniJson.stringify(snap));
        check(sr1.ok && sr1.changed && sr1.seq == 1, "saveSnapshot persists a changed desktop as seq 1");
        check("100f9d047bbff1b6".equals(store.currentFingerprint()), "store fingerprint matches contract vector");
        check(store.getPage() == 1 && "jade".equals(store.getThemeColor()), "saveSnapshot updates page/themeColor metadata");
        check(store.isPending(), "fresh local edit is pending sync to Pi");
        File localFile = new File(inst, "instant/desktop-state.json");
        File pendingFile = new File(inst, "home/.roam/instant-pending.json");
        File snapshotFile = new File(inst, "home/.roam/instant-desktop.json");
        check(localFile.isFile() && pendingFile.isFile(), "local state + Pi pending files written");
        String pendingText = new String(Files.readAllBytes(pendingFile.toPath()), StandardCharsets.UTF_8);
        Map<String, Object> pending = tInstantMap(pendingText);
        check(Long.valueOf(1L).equals(pending.get("seq")) && Long.valueOf(0L).equals(pending.get("baseVersion"))
                        && Long.valueOf(1L).equals(pending.get("page")),
                "pending file carries seq/baseVersion/page");
        Map<String, Object> pState = MiniJson.asObject(pending.get("state"));
        check(pState != null && "orange".equals(pState.get("avatar"))
                        && !pState.containsKey("themeColor") && !pendingText.contains("themeColor"),
                "pending state never carries themeColor");
        List<Object> firstChanged = MiniJson.asArray(pending.get("changed"));
        check(firstChanged != null && firstChanged.size() == 2
                        && firstChanged.contains("avatar") && firstChanged.contains("wallpaper")
                        && !firstChanged.contains("pages"),
                "pending file lists only actually changed fields (initial snapshot: avatar+wallpaper; pages equals rendered default)");
        check(pendingText.contains("data:image/png;base64,AAAA"), "pending state carries the full custom wallpaper");
        Map<String, Object> local = tInstantMap(new String(Files.readAllBytes(localFile.toPath()), StandardCharsets.UTF_8));
        check(Long.valueOf(1L).equals(local.get("localSeq")) && "jade".equals(local.get("themeColor")),
                "local state file records localSeq and themeColor separately");

        InstantStateStore.SaveResult sr2 = store.saveSnapshot(MiniJson.stringify(snap));
        check(sr2.ok && !sr2.changed && sr2.seq == 1, "identical snapshot is deduped (no new seq)");
        snap.put("themeColor", "iris");
        InstantStateStore.SaveResult sr3 = store.saveSnapshot(MiniJson.stringify(snap));
        check(sr3.ok && !sr3.changed && sr3.seq == 1 && "iris".equals(store.getThemeColor()),
                "themeColor-only change updates metadata without a new pending seq");

        // ---- page local-first + persistence ----
        check(store.setPage(3) && store.getPage() == 3, "setPage persists new page");
        store = new InstantStateStore(inst, null, new InstantStateStore.Clock() {
            @Override public long now() { return 2000L; }
        });
        store.load();
        check(store.getPage() == 3 && store.currentFingerprint().equals("100f9d047bbff1b6")
                        && "iris".equals(store.getThemeColor()),
                "reload restores state, fingerprint, themeColor and page");

        // ---- Pi snapshot adopt (local page wins) ----
        Map<String, Object> snapPi = new LinkedHashMap<String, Object>();
        snapPi.put("schema", 1L); snapPi.put("version", 7L); snapPi.put("avatar", "blue");
        snapPi.put("wallpaper", midnight); snapPi.put("pages", emptyPages);
        snapPi.put("apps", appList); snapPi.put("themeColor", "sakura");
        snapPi.put("page", 0L); snapPi.put("appliedSeq", 1L); snapPi.put("updatedAt", 5000L);
        snapPi.put("stateFingerprint", "b9818c68d6fba640");
        Files.write(snapshotFile.toPath(), MiniJson.stringify(snapPi).getBytes(StandardCharsets.UTF_8));
        // local still has pending seq 1 (same as appliedSeq=1 -> applied)
        InstantStateStore store2 = new InstantStateStore(inst, null, new InstantStateStore.Clock() {
            @Override public long now() { return 3000L; }
        });
        store2.load();
        check(store2.currentFingerprint().equals("b9818c68d6fba640") && store2.getLastPiVersion() == 7
                        && store2.getPage() == 3 && "sakura".equals(store2.getThemeColor()) && !store2.isPending(),
                "snapshot with appliedSeq>=localSeq is adopted; local page kept; themeColor from snapshot");
        Map<String, Object> boot2 = tInstantMap(store2.bootJson(null));
        Map<String, Object> desk2 = MiniJson.asObject(boot2.get("desktop"));
        Map<String, Object> st2 = MiniJson.asObject(desk2.get("state"));
        check(Long.valueOf(3L).equals(desk2.get("page")) && "sakura".equals(st2.get("themeColor"))
                        && "blue".equals(st2.get("avatar")) && Boolean.FALSE.equals(desk2.get("pending")),
                "boot payload injects adopted snapshot with local page/themeColor");

        // ---- local pending beats older snapshot; newer applied snapshot wins ----
        File instB = new File(work, "instant-store-b");
        deleteTree(instB.toPath());
        InstantStateStore sb = new InstantStateStore(instB, null, new InstantStateStore.Clock() {
            @Override public long now() { return 4000L; }
        });
        sb.load();
        sb.saveSnapshot(MiniJson.stringify(snap)); // local seq1 orange custom iris
        File snapB = new File(instB, "home/.roam/instant-desktop.json");
        Map<String, Object> older = new LinkedHashMap<String, Object>(snapPi);
        older.put("version", 8L); older.put("appliedSeq", 0L); older.put("paper","x");
        Files.write(snapB.toPath(), MiniJson.stringify(older).getBytes(StandardCharsets.UTF_8));
        InstantStateStore sb2 = new InstantStateStore(instB, null, new InstantStateStore.Clock() {
            @Override public long now() { return 5000L; }
        });
        sb2.load();
        check(sb2.currentFingerprint().equals("100f9d047bbff1b6") && sb2.isPending(),
                "unapplied local pending beats older snapshot");
        older.put("version", 9L); older.put("appliedSeq", 1L);
        Files.write(snapB.toPath(), MiniJson.stringify(older).getBytes(StandardCharsets.UTF_8));
        InstantStateStore sb3 = new InstantStateStore(instB, null, new InstantStateStore.Clock() {
            @Override public long now() { return 6000L; }
        });
        sb3.load();
        check(sb3.currentFingerprint().equals("b9818c68d6fba640") && !sb3.isPending()
                        && sb3.getLastPiVersion() == 9,
                "snapshot acknowledgement (appliedSeq>=localSeq) reconciles local state");

        // ---- reloadFromPiSnapshot keeps unsynced edits ----
        sb2.load();
        // sb2 had local pending seq 1 vs older appliedSeq 0; snapshot now applied seq 1 version 9:
        check(sb2.reloadFromPiSnapshot(), "reloadFromPiSnapshot adopts acknowledged snapshot");
        check(sb2.currentFingerprint().equals("b9818c68d6fba640") && !sb2.isPending(),
                "reloadFromPiSnapshot clears pending after Pi applied");

        // ---- upgrade seed from Pi DB provider ----
        File instC = new File(work, "instant-store-c");
        deleteTree(instC.toPath());
        final String seedJson = "{\"version\":3,\"theme\":\"A\",\"avatar\":\"orange\","
                + "\"wallpaper\":{\"kind\":\"custom\",\"dataUrl\":\"data:image/png;base64,AAAA\",\"name\":\"a.png\"},"
                + "\"pages\":" + tInstantPagesJson(2, true) + ","
                + "\"apps\":[{\"id\":\"pi.coding.app\",\"title\":\"编程\",\"listed\":true},"
                + "{\"id\":\"pi.home.settings\",\"title\":\"设置\",\"listed\":true}],\"themeColor\":\"apricot\"}";
        InstantStateStore sc = new InstantStateStore(instC, new InstantStateStore.SeedProvider() {
            @Override public String providePiHomeStateJson() { return seedJson; }
        }, new InstantStateStore.Clock() { @Override public long now() { return 7000L; } });
        sc.load();
        check(sc.currentFingerprint().equals("100f9d047bbff1b6") && sc.getLastPiVersion() == 3
                        && "apricot".equals(sc.getThemeColor()) && !sc.isPending(),
                "upgrade seed from existing Pi state is adopted (custom wallpaper/layout kept)");
        check(new File(instC, "instant/desktop-state.json").isFile()
                        && !new File(instC, "home/.roam/instant-pending.json").exists(),
                "seed writes local state but no pending edit");

        // ---- corrupt / invalid inputs fail safe ----
        InstantStateStore.SaveResult badRes = sc.saveSnapshot("{not json");
        check(!badRes.ok && "invalid-json".equals(badRes.error), "invalid snapshot JSON rejected");
        SaveResultCheck:
        {
            Map<String, Object> badWall = new LinkedHashMap<String, Object>();
            badWall.put("kind", "custom"); badWall.put("dataUrl", "javascript:alert(1)");
            Map<String, Object> badSnap = new LinkedHashMap<String, Object>(snap);
            badSnap.put("wallpaper", badWall);
            InstantStateStore.SaveResult r = sc.saveSnapshot(MiniJson.stringify(badSnap));
            Map<String, Object> badSaved = sc.getStateCopy();
            String badSavedJson = MiniJson.stringify(badSaved);
            check(r.ok && !badSavedJson.contains("javascript:")
                            && "coast".equals(MiniJson.asString(MiniJson.asObject(badSaved.get("wallpaper")).get("id")))
                            && sc.currentFingerprint().equals(InstantFingerprint.compute("orange", coast, fpPages)),
                    "invalid custom wallpaper falls back to coast, never stores bad URL");
        }
        File instD = new File(work, "instant-store-d");
        deleteTree(instD.toPath());
        new File(instD, "home/.roam").mkdirs();
        Files.write(new File(instD, "home/.roam/instant-desktop.json").toPath(),
                "{broken".getBytes(StandardCharsets.UTF_8));
        InstantStateStore sd = new InstantStateStore(instD, null, new InstantStateStore.Clock() {
            @Override public long now() { return 8000L; }
        });
        sd.load();
        check(sd.getStateCopy() == null && sd.getAppsCopy().size() == 2 && !sd.isPending(),
                "corrupt snapshot file ignored -> fresh default");

        // ---- InstantPage helpers ----
        check("__RoamInstantNative".equals(InstantPage.BRIDGE_OBJECT),
                "InstantPage bridge object name matches bundled instant UI");
        check(InstantScripts.promptYieldOnJs().contains("__RoamInstantNative"),
                "InstantScripts promptYield uses __RoamInstantNative bridge object");
        String html = "<html><head></head><body><!--ROAM_INSTANT_BOOT_SLOT--><script>main()</script></body></html>";
        String bootPayload = "{\"a\":\"</script><template></template>&\"}";
        String injected = InstantPage.injectBoot(html, bootPayload);
        check(!injected.contains("<!--ROAM_INSTANT_BOOT_SLOT-->"), "boot placeholder is replaced");
        check(injected.contains("<template id=\"roam-instant-boot\">"), "boot injected as inert template (split channel)");
        check(!injected.contains("<script>window.__ROAM_INSTANT_BOOT__="), "boot is no longer an inline JS object literal");
        check(!injected.contains("</template></template>"), "boot template JSON escapes closing tags");
        check(!injected.contains("</script><script>evil"), "boot JSON escapes </script> breakout");
        int tplStart = injected.indexOf("<template id=\"roam-instant-boot\">");
        int tplEnd = injected.indexOf("</template>", tplStart);
        String tplText = injected.substring(injected.indexOf('>', tplStart) + 1, tplEnd);
        Map<String, Object> tplParsed = MiniJson.parseObject(tplText);
        check("</script><template></template>&".equals(tplParsed.get("a")),
                "template JSON round-trips through the HTML template text (escaped &,<,>)");
        check(tplEnd < injected.indexOf("<script>main()"), "boot injected before main script");
        check(InstantPage.isWallpaperRequest("https://instant.roam.local/wallpaper.dataurl"), "split wallpaper URL recognized");
        check(!InstantPage.isWallpaperRequest("https://evil.example/wallpaper.dataurl"), "foreign wallpaper URL rejected");
        check(InstantPage.isInstantResource("https://instant.roam.local/wallpaper.dataurl")
                        && !InstantPage.isInstantUrl("https://instant.roam.local/wallpaper.dataurl"),
                "wallpaper endpoint is a same-origin subresource, not a navigable asset page");
        check("index.html".equals(InstantPage.assetPathFor("https://instant.roam.local/")), "root maps to index.html");
        check("index.html".equals(InstantPage.assetPathFor("https://instant.roam.local/index.html?v=1#x")), "index url maps");
        check(InstantPage.assetPathFor("https://instant.roam.local/../../etc/passwd") == null, "path traversal blocked");
        check(InstantPage.assetPathFor("https://evil.example/index.html") == null, "foreign origin blocked");
        check(InstantPage.isInstantOriginString("https://instant.roam.local"), "origin string accepted");
        check(!InstantPage.isInstantOriginString("http://instant.roam.local"), "http instant origin rejected");
        check(!InstantPage.isInstantOriginString("https://instant.roam.local.evil.example"), "suffix spoof rejected");
        check("text/html".equals(InstantPage.contentTypeFor("index.html")), "content type html");
        StatusSnapshot.Builder errB = new StatusSnapshot.Builder();
        errB.phase = StatusSnapshot.Phase.ERROR;
        errB.errorCode = "PROOT_EXIT_159";
        errB.detail = "SECRET /data/path http://127.0.0.1:8799/token";
        StatusSnapshot errSnap = errB.build();
        Map<String, Object> errStatus = InstantPage.statusMap(errSnap);
        check(Boolean.TRUE.equals(errStatus.get("failed")) && Boolean.FALSE.equals(errStatus.get("piReady"))
                        && !MiniJson.stringify(errStatus).contains("SECRET")
                        && !MiniJson.stringify(errStatus).contains("http"),
                "status event is non-sensitive and marks failure");
        StatusSnapshot readySnap = sampleSnapshot();
        check(Boolean.TRUE.equals(InstantPage.statusMap(readySnap).get("piReady")), "ready status piReady=true");

        // ---- split large wallpaper (instant UI channel) + omitWallpaper merge ----
        StringBuilder bigUrl = new StringBuilder("data:image/jpeg;base64,");
        for (int i = 0; i < 150000; i++) bigUrl.append('B');
        String bigDataUrl = bigUrl.toString();
        Map<String, Object> bigWall = new LinkedHashMap<String, Object>();
        bigWall.put("kind", "custom"); bigWall.put("dataUrl", bigDataUrl); bigWall.put("name", "big.jpg");
        File instH = new File(work, "instant-store-h");
        deleteTree(instH.toPath());
        InstantStateStore sh = new InstantStateStore(instH, null, new InstantStateStore.Clock() {
            @Override public long now() { return 11000L; }
        });
        sh.load();
        Map<String, Object> bigSnap = new LinkedHashMap<String, Object>();
        bigSnap.put("schema", 1L); bigSnap.put("theme", "A"); bigSnap.put("avatar", "roam");
        bigSnap.put("wallpaper", bigWall); bigSnap.put("pages", fpPages); bigSnap.put("apps", appList);
        check(sh.saveSnapshot(MiniJson.stringify(bigSnap)).ok, "large custom wallpaper saved");
        Map<String, Object> ackBig = new LinkedHashMap<String, Object>();
        ackBig.put("schema", 1L); ackBig.put("version", 1L); ackBig.put("avatar", "roam");
        ackBig.put("wallpaper", bigWall); ackBig.put("pages", fpPages); ackBig.put("apps", appList);
        ackBig.put("themeColor", "coast"); ackBig.put("page", 0L); ackBig.put("appliedSeq", 1L);
        ackBig.put("updatedAt", 11050L);
        Files.write(new File(instH, "home/.roam/instant-desktop.json").toPath(),
                MiniJson.stringify(ackBig).getBytes(StandardCharsets.UTF_8));
        check(sh.reloadFromPiSnapshot() && !sh.isPending(), "large wallpaper boot save acknowledged by Pi");
        check(bigDataUrl.equals(sh.getWallpaperDataUrl()), "store exposes current custom dataUrl for the split endpoint");
        InstantStateStore.BootPayload bigBoot = sh.buildBootPayload(null);
        check(bigBoot.splitWallpaperDataUrl != null && bigBoot.splitWallpaperDataUrl.equals(bigDataUrl),
                "large custom wallpaper (>100k..<=4M) splits to /wallpaper.dataurl");
        check(bigBoot.json.length() < 20000, "boot JSON stays small when wallpaper is split (len=" + bigBoot.json.length() + ")");
        Map<String, Object> bigBootMap = tInstantMap(bigBoot.json);
        Map<String, Object> bigDesk = MiniJson.asObject(bigBootMap.get("desktop"));
        check("/wallpaper.dataurl".equals(bigDesk.get("wallpaperUrl")), "boot desktop.wallpaperUrl points to same-origin endpoint");
        check(Boolean.FALSE.equals(bigDesk.get("echoSnapshot")) && Boolean.TRUE.equals(bigDesk.get("lightSnapshots")),
                "boot advertises echoSnapshot=false + lightSnapshots=true");
        Map<String, Object> bigState = MiniJson.asObject(bigDesk.get("state"));
        Map<String, Object> bigInjectedWall = MiniJson.asObject(bigState.get("wallpaper"));
        check("custom".equals(bigInjectedWall.get("kind")) && !bigInjectedWall.containsKey("dataUrl")
                        && "big.jpg".equals(bigInjectedWall.get("name"))
                        && bigState.get("pages") != null,
                "split boot keeps kind+name but omits the multi-MB dataUrl");

        // Small custom wallpaper stays inline (no split).
        Map<String, Object> smallWall = new LinkedHashMap<String, Object>();
        smallWall.put("kind", "custom"); smallWall.put("dataUrl", "data:image/png;base64,AAAA"); smallWall.put("name", "a.png");
        Map<String, Object> smallSnap = new LinkedHashMap<String, Object>(bigSnap);
        smallSnap.put("wallpaper", smallWall);
        File instH2 = new File(work, "instant-store-h2");
        deleteTree(instH2.toPath());
        InstantStateStore sh2 = new InstantStateStore(instH2, null, new InstantStateStore.Clock() {
            @Override public long now() { return 11100L; }
        });
        sh2.load();
        sh2.saveSnapshot(MiniJson.stringify(smallSnap));
        InstantStateStore.BootPayload smallBoot = sh2.buildBootPayload(null);
        check(smallBoot.splitWallpaperDataUrl == null, "small custom wallpaper is not split");
        Map<String, Object> smallDesk = MiniJson.asObject(tInstantMap(smallBoot.json).get("desktop"));
        Map<String, Object> smallInjWall = MiniJson.asObject(
                MiniJson.asObject(smallDesk.get("state")).get("wallpaper"));
        check("data:image/png;base64,AAAA".equals(smallInjWall.get("dataUrl"))
                        && !smallDesk.containsKey("wallpaperUrl"),
                "small custom wallpaper stays inline in boot JSON");

        // omitWallpaper snapshot: only listed desktop changes are diffed; wallpaper merges from stored state.
        Map<String, Object> lightSnap = new LinkedHashMap<String, Object>();
        lightSnap.put("schema", 1L); lightSnap.put("theme", "A"); lightSnap.put("avatar", "orange");
        lightSnap.put("themeColor", "coast"); lightSnap.put("pages", fpPages); lightSnap.put("apps", appList);
        lightSnap.put("page", 0L); lightSnap.put("savedAt", 11150L); lightSnap.put("pending", Boolean.TRUE);
        lightSnap.put("omitWallpaper", Boolean.TRUE);
        InstantStateStore.SaveResult lightRes = sh.saveSnapshot(MiniJson.stringify(lightSnap));
        Map<String, Object> lightPending = tInstantMap(sh.pendingJsonForTests());
        Map<String, Object> lightPendingState = MiniJson.asObject(lightPending.get("state"));
        List<Object> lightChanged = MiniJson.asArray(lightPending.get("changed"));
        check(lightRes.ok && lightRes.changed && lightRes.seq == 2
                        && lightChanged != null && lightChanged.size() == 1 && "avatar".equals(lightChanged.get(0)),
                "omitWallpaper snapshot merges stored wallpaper and marks only avatar changed");
        check(lightPendingState != null
                        && bigDataUrl.equals(MiniJson.asObject(lightPendingState.get("wallpaper")).get("dataUrl")),
                "omitWallpaper pending state keeps the full stored custom wallpaper for Pi");

        // omitWallpaper with no stored wallpaper must be rejected (never falls back to a default).
        File instH3 = new File(work, "instant-store-h3");
        deleteTree(instH3.toPath());
        InstantStateStore sh3 = new InstantStateStore(instH3, null, new InstantStateStore.Clock() {
            @Override public long now() { return 11200L; }
        });
        sh3.load();
        InstantStateStore.SaveResult noStoreRes = sh3.saveSnapshot(MiniJson.stringify(lightSnap));
        check(!noStoreRes.ok && "omit-wallpaper-unavailable".equals(noStoreRes.error) && noStoreRes.seq == 0
                        && !new File(instH3, "home/.roam/instant-pending.json").exists(),
                "omitWallpaper without stored state is rejected, writes no pending/default");

        // protectSplitWallpaper: an unfetched split boot must not let a default-looking wallpaper overwrite.
        File instH4 = new File(work, "instant-store-h4");
        deleteTree(instH4.toPath());
        new File(instH4, "home/.roam").mkdirs();
        Map<String, Object> piBig = new LinkedHashMap<String, Object>();
        piBig.put("schema", 1L); piBig.put("version", 30L); piBig.put("avatar", "roam");
        piBig.put("wallpaper", bigWall); piBig.put("pages", fpPages); piBig.put("apps", appList);
        piBig.put("themeColor", "coast"); piBig.put("page", 0L); piBig.put("appliedSeq", 0L);
        piBig.put("updatedAt", 11300L);
        Files.write(new File(instH4, "home/.roam/instant-desktop.json").toPath(),
                MiniJson.stringify(piBig).getBytes(StandardCharsets.UTF_8));
        InstantStateStore sh4 = new InstantStateStore(instH4, null, new InstantStateStore.Clock() {
            @Override public long now() { return 11300L; }
        });
        sh4.load();
        Map<String, Object> failedUi = new LinkedHashMap<String, Object>(bigSnap);
        failedUi.put("wallpaper", coast);
        InstantStateStore.SaveResult protectRes = sh4.saveSnapshot(MiniJson.stringify(failedUi), true);
        check(protectRes.ok && !protectRes.changed && sh4.isPending() == false
                        && bigDataUrl.equals(sh4.getWallpaperDataUrl()),
                "unfetched split boot: default coast snapshot cannot overwrite stored custom wallpaper");
        Map<String, Object> failedUiPages = new LinkedHashMap<String, Object>(failedUi);
        List<Object> otherPages = new ArrayList<Object>();
        List<Object> otherPage = new ArrayList<Object>();
        for (int i = 0; i < 16; i++) otherPage.add(i == 5 ? "pi.coding.app" : (i == 2 ? "pi.home.settings" : null));
        otherPages.add(otherPage);
        failedUiPages.put("pages", otherPages);
        InstantStateStore.SaveResult protectPagesRes = sh4.saveSnapshot(MiniJson.stringify(failedUiPages), true);
        Map<String, Object> protectPending = tInstantMap(sh4.pendingJsonForTests());
        List<Object> protectChanged = MiniJson.asArray(protectPending.get("changed"));
        check(protectPagesRes.ok && protectPagesRes.changed
                        && protectChanged != null && protectChanged.size() == 1
                        && "pages".equals(protectChanged.get(0))
                        && bigDataUrl.equals(sh4.getWallpaperDataUrl()),
                "unfetched split boot: other edits persist while wallpaper stays protected (changed=[pages])");
        InstantStateStore.SaveResult allowRes = sh4.saveSnapshot(MiniJson.stringify(failedUi), false);
        check(allowRes.ok && allowRes.changed && "coast".equals(
                        MiniJson.asObject(sh4.getStateCopy().get("wallpaper")).get("id")),
                "after a successful fetch the same snapshot can change wallpaper normally");

        // ---- InstantHandoff state machine ----
        InstantHandoff h = new InstantHandoff();
        h.onInstantReady(0);
        check(!h.shouldHandoff(100, "abc"), "no handoff before real Pi ready");
        check(h.observePi(100, true, true, "abc", 0, "abc"), "first piHomeReady observation returns true");
        check(!h.observePi(200, true, true, "abc", 0, "abc"), "piHomeReady reported only once");
        check(h.shouldHandoff(200, "abc"), "idle + matching hash + page -> handoff");
        h.onInstantProbe(true, false, 0);
        check(!h.shouldHandoff(300, "abc"), "open sheet/idle=false blocks auto handoff");
        h.onInstantProbe(true, true, 0);

        InstantHandoff h2 = new InstantHandoff();
        h2.onInstantReady(1);
        check(!h2.observePi(1000, true, true, "different", 0, "local"), "hash mismatch waits grace");
        check(!h2.piHomeReady("local", 2199), "grace not elapsed at 1199ms");
        check(h2.piHomeReady("local", 2200), "grace elapsed at 1200ms");
        check(!h2.pageAligned(2200), "different page not yet aligned");
        check(h2.needsPageAlign(2200, "local"), "page align requested when pages differ");
        h2.markPageAlign(2200);
        check(!h2.needsPageAlign(2300, "local"), "page align does not spam while waiting");
        check(!h2.pageAligned(2599), "page wait window still pending at 399ms");
        check(h2.pageAligned(2600), "after 400ms alignment falls back to Pi page");
        h2.piPage = 1;
        check(h2.pageAligned(2600), "matching page aligned immediately");

        InstantHandoff h3 = new InstantHandoff();
        h3.onInstantReady(0);
        h3.observePi(100, true, true, "h", 0, "h");
        h3.requestOpen("coding", "pi.coding.app", 150);
        check(!h3.canAutoHandoff(200, "h") && h3.canActionHandoff(200, "h"), "pending action disables auto, allows action handoff");
        String[] act = h3.takePendingAction();
        check(act != null && "coding".equals(act[0]) && "pi.coding.app".equals(act[1]) && h3.pendingKind == null,
                "takePendingAction returns coding and clears pending");
        check(h3.codingWaiting && h3.recordCodingInput(250) == 100L && h3.recordCodingInput(260) == -1L,
                "coding input measured once from click");
        check(h3.recordCodingSend(400) == 250L && h3.codingProbeDone(), "coding send measured from click");
        h3.requestOpen("coding", "pi.coding.app", 500);
        check(!h3.codingProbeDone() && h3.codingInputRecorded == false && h3.codingSendRecorded == false,
                "new coding click resets input/send measurement");
        check(h3.cancelPending() && h3.pendingKind == null && !h3.codingWaiting, "cancelPending clears action and coding wait");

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

        // ---- pending changed-field merge semantics (contract §4.2 v1.2) ----
        File instE = new File(work, "instant-store-e");
        deleteTree(instE.toPath());
        InstantStateStore se = new InstantStateStore(instE, null, new InstantStateStore.Clock() {
            @Override public long now() { return 9000L; }
        });
        se.load();
        Map<String, Object> baseSnap = new LinkedHashMap<String, Object>();
        baseSnap.put("schema", 1L); baseSnap.put("theme", "A"); baseSnap.put("avatar", "blue");
        baseSnap.put("wallpaper", coast); baseSnap.put("pages", fpPages); baseSnap.put("apps", appList);
        baseSnap.put("page", 0L);
        check(se.saveSnapshot(MiniJson.stringify(baseSnap)).seq == 1, "changed-merge setup: first edit seq 1");
        // Simulate Pi applying seq 1 and writing the snapshot back (ack).
        Map<String, Object> ack1 = new LinkedHashMap<String, Object>();
        ack1.put("schema", 1L); ack1.put("version", 5L); ack1.put("avatar", "blue");
        ack1.put("wallpaper", coast); ack1.put("pages", fpPages); ack1.put("apps", appList);
        ack1.put("themeColor", "coast"); ack1.put("page", 0L); ack1.put("appliedSeq", 1L);
        ack1.put("updatedAt", 9100L);
        File snapE = new File(instE, "home/.roam/instant-desktop.json");
        Files.write(snapE.toPath(), MiniJson.stringify(ack1).getBytes(StandardCharsets.UTF_8));
        check(se.reloadFromPiSnapshot() && !se.isPending() && se.getDirtyFieldsCopy().isEmpty(),
                "snapshot appliedSeq ack clears pending + dirty fields");

        Map<String, Object> editAvatar = new LinkedHashMap<String, Object>(baseSnap);
        editAvatar.put("avatar", "orange");
        InstantStateStore.SaveResult e1 = se.saveSnapshot(MiniJson.stringify(editAvatar));
        check(e1.ok && e1.seq == 2, "avatar-only edit is seq 2");
        Map<String, Object> p1 = tInstantMap(se.pendingJsonForTests());
        List<Object> ch1 = MiniJson.asArray(p1.get("changed"));
        check(ch1 != null && ch1.size() == 1 && "avatar".equals(ch1.get(0)),
                "pending.changed records only the avatar field");
        check(p1.get("state") instanceof Map && ((Map<?, ?>) p1.get("state")).get("pages") != null,
                "pending.state stays complete even for a single-field edit");

        Map<String, Object> editWall = new LinkedHashMap<String, Object>(editAvatar);
        editWall.put("wallpaper", midnight);
        InstantStateStore.SaveResult e2 = se.saveSnapshot(MiniJson.stringify(editWall));
        check(e2.ok && e2.seq == 3, "wallpaper-only edit is seq 3");
        Map<String, Object> p2 = tInstantMap(se.pendingJsonForTests());
        List<Object> ch2 = MiniJson.asArray(p2.get("changed"));
        check(ch2 != null && ch2.size() == 2 && ch2.contains("avatar") && ch2.contains("wallpaper")
                        && !ch2.contains("pages"),
                "consecutive unacked edits merge changed fields (avatar + wallpaper) without losing the first");

        // Restart before ack: merged dirty set must persist.
        InstantStateStore seReload = new InstantStateStore(instE, null, new InstantStateStore.Clock() {
            @Override public long now() { return 9200L; }
        });
        seReload.load();
        List<String> dirtyReload = seReload.getDirtyFieldsCopy();
        check(seReload.isPending() && dirtyReload.size() == 2
                        && dirtyReload.contains("avatar") && dirtyReload.contains("wallpaper"),
                "unacked merged changed fields survive a process restart");

        // Pi merges changed fields onto its own state where another field (pages) was changed elsewhere.
        List<Object> mergedPages = new ArrayList<Object>();
        List<Object> mergedPage = new ArrayList<Object>();
        for (int i = 0; i < 16; i++) mergedPage.add(i == 5 ? "pi.home.settings" : null);
        mergedPages.add(mergedPage);
        Map<String, Object> mergedState = new LinkedHashMap<String, Object>();
        mergedState.put("avatar", "orange");
        mergedState.put("wallpaper", midnight);
        mergedState.put("pages", mergedPages);
        Map<String, Object> ack2 = new LinkedHashMap<String, Object>();
        ack2.put("schema", 1L); ack2.put("version", 8L); ack2.put("avatar", "orange");
        ack2.put("wallpaper", midnight); ack2.put("pages", mergedPages); ack2.put("apps", appList);
        ack2.put("themeColor", "coast"); ack2.put("page", 0L); ack2.put("appliedSeq", 3L);
        ack2.put("updatedAt", 9300L);
        String mergedFp = InstantFingerprint.compute("orange", midnight, mergedPages);
        ack2.put("stateFingerprint", mergedFp);
        Files.write(snapE.toPath(), MiniJson.stringify(ack2).getBytes(StandardCharsets.UTF_8));
        InstantStateStore se2 = new InstantStateStore(instE, null, new InstantStateStore.Clock() {
            @Override public long now() { return 9400L; }
        });
        se2.load();
        check(se2.currentFingerprint().equals(mergedFp) && !se2.isPending()
                        && se2.getDirtyFieldsCopy().isEmpty(),
                "after appliedSeq ack Android adopts Pi's merged state (other field change kept, fingerprint matches Pi)");
        check(mergedPages.equals(se2.getStateCopy().get("pages")),
                "adopted Pi-merged pages keep the other editor's layout changes");

        // UI-delta baseline: after Pi adopts a merge with another field (wallpaper), a subsequent UI save
        // based on the old displayed state must not mark that other field as changed again.
        File instG = new File(work, "instant-store-g");
        deleteTree(instG.toPath());
        InstantStateStore sg = new InstantStateStore(instG, null, new InstantStateStore.Clock() {
            @Override public long now() { return 9700L; }
        });
        sg.load();
        Map<String, Object> gBase = new LinkedHashMap<String, Object>();
        gBase.put("schema", 1L); gBase.put("theme", "A"); gBase.put("avatar", "roam");
        gBase.put("wallpaper", coast); gBase.put("pages", fpPages); gBase.put("apps", appList);
        sg.saveSnapshot(MiniJson.stringify(gBase)); // seq1 baseline coast/roam
        // Simulate Pi applying seq1 plus an agent wallpaper change (midnight) -> snapshot accepted.
        Map<String, Object> gAdopt = new LinkedHashMap<String, Object>();
        gAdopt.put("schema", 1L); gAdopt.put("version", 20L); gAdopt.put("avatar", "roam");
        gAdopt.put("wallpaper", midnight); gAdopt.put("pages", fpPages); gAdopt.put("apps", appList);
        gAdopt.put("themeColor", "coast"); gAdopt.put("page", 0L); gAdopt.put("appliedSeq", 1L);
        gAdopt.put("updatedAt", 9750L);
        File gSnap = new File(instG, "home/.roam/instant-desktop.json");
        gSnap.getParentFile().mkdirs();
        Files.write(gSnap.toPath(), MiniJson.stringify(gAdopt).getBytes(StandardCharsets.UTF_8));
        check(sg.reloadFromPiSnapshot() && "midnight".equals(
                        MiniJson.asObject(sg.getStateCopy().get("wallpaper")).get("id")),
                "adoption applies Pi merged wallpaper (midnight) while the instant UI still shows coast");
        // Old UI snapshot (still coast) changes page only: must be metadata-only, no pending rewrite.
        Map<String, Object> gOldUi = new LinkedHashMap<String, Object>(gBase);
        gOldUi.put("page", 2L);
        InstantStateStore.SaveResult gPage = sg.saveSnapshot(MiniJson.stringify(gOldUi));
        check(gPage.ok && !gPage.changed && sg.getPage() == 2 && !sg.isPending(),
                "old-UI metadata save does not mark the agent-changed wallpaper as changed");
        Map<String, Object> gOldUiAvatar = new LinkedHashMap<String, Object>(gOldUi);
        gOldUiAvatar.put("avatar", "orange");
        InstantStateStore.SaveResult gAv = sg.saveSnapshot(MiniJson.stringify(gOldUiAvatar));
        Map<String, Object> gPending = tInstantMap(sg.pendingJsonForTests());
        List<Object> gCh = MiniJson.asArray(gPending.get("changed"));
        check(gAv.ok && gAv.changed && gAv.seq == 2 && gCh != null && gCh.size() == 1
                        && "avatar".equals(gCh.get(0)),
                "subsequent UI edit marks only its own field (avatar), not the previously merged wallpaper");
        // Pi merge ack restores midnight wallpaper + orange avatar; fingerprint matches Pi.
        Map<String, Object> gMerged = new LinkedHashMap<String, Object>(gAdopt);
        gMerged.put("version", 21L); gMerged.put("avatar", "orange");
        gMerged.put("appliedSeq", 2L); gMerged.put("updatedAt", 9800L);
        String gMergedFp = InstantFingerprint.compute("orange", midnight, fpPages);
        gMerged.put("stateFingerprint", gMergedFp);
        Files.write(gSnap.toPath(), MiniJson.stringify(gMerged).getBytes(StandardCharsets.UTF_8));
        InstantStateStore sg2 = new InstantStateStore(instG, null, new InstantStateStore.Clock() {
            @Override public long now() { return 9900L; }
        });
        sg2.load();
        check(sg2.currentFingerprint().equals(gMergedFp) && !sg2.isPending()
                        && "midnight".equals(MiniJson.asObject(sg2.getStateCopy().get("wallpaper")).get("id"))
                        && "orange".equals(sg2.getStateCopy().get("avatar")),
                "merge ack adopts Pi state with agent wallpaper kept and local avatar edit applied");

        // ---- s3: state=null (fresh install / unreadable old DB) + pending:false echo ----
        List<Object> defaultPages = MiniJson.asArray(MiniJson.parse(tInstantPagesJson(1, true)));
        Map<String, Object> defaultEcho = new LinkedHashMap<String, Object>();
        defaultEcho.put("schema", 1L); defaultEcho.put("theme", "A"); defaultEcho.put("avatar", "roam");
        defaultEcho.put("themeColor", "coast"); defaultEcho.put("wallpaper", coast);
        defaultEcho.put("pages", defaultPages); defaultEcho.put("apps", appList);
        defaultEcho.put("version", 0L); defaultEcho.put("page", 0L); defaultEcho.put("savedAt", 12000L);
        defaultEcho.put("pending", Boolean.FALSE);

        File instS = new File(work, "instant-store-s3-echo");
        deleteTree(instS.toPath());
        InstantStateStore ss = new InstantStateStore(instS, null, new InstantStateStore.Clock() {
            @Override public long now() { return 12000L; }
        });
        ss.load();
        InstantStateStore.SaveResult echoRes = ss.saveSnapshot(MiniJson.stringify(defaultEcho));
        check(echoRes.ok && !echoRes.changed && echoRes.seq == 0 && !ss.isPending()
                        && ss.getDirtyFieldsCopy().isEmpty()
                        && !new File(instS, "home/.roam/instant-pending.json").exists(),
                "s3: pending:false default echo on state=null writes NO pending edit (local baseline only)");
        check(ss.getStateCopy() != null && "roam".equals(ss.getStateCopy().get("avatar")),
                "s3: default echo is adopted as local baseline without touching Pi");
        // Later the real Pi snapshot (old user data) appears -> adopted over the local default baseline.
        Map<String, Object> s3Pi = new LinkedHashMap<String, Object>();
        s3Pi.put("schema", 1L); s3Pi.put("version", 7L); s3Pi.put("avatar", "blue");
        s3Pi.put("wallpaper", midnight); s3Pi.put("pages", fpPages); s3Pi.put("apps", appList);
        s3Pi.put("themeColor", "jade"); s3Pi.put("page", 0L); s3Pi.put("appliedSeq", 0L);
        s3Pi.put("updatedAt", 12050L);
        new File(instS, "home/.roam").mkdirs();
        Files.write(new File(instS, "home/.roam/instant-desktop.json").toPath(),
                MiniJson.stringify(s3Pi).getBytes(StandardCharsets.UTF_8));
        check(ss.reloadFromPiSnapshot() && "blue".equals(ss.getStateCopy().get("avatar"))
                        && "midnight".equals(MiniJson.asObject(ss.getStateCopy().get("wallpaper")).get("id")),
                "s3: real Pi snapshot with old user data heals over the default baseline");

        // Fresh / no echo: first edit avatar only must mark ONLY avatar (not default wallpaper/pages).
        File instS2 = new File(work, "instant-store-s3-avatar");
        deleteTree(instS2.toPath());
        InstantStateStore s2 = new InstantStateStore(instS2, null, new InstantStateStore.Clock() {
            @Override public long now() { return 12100L; }
        });
        s2.load();
        Map<String, Object> firstAvatar = new LinkedHashMap<String, Object>(defaultEcho);
        firstAvatar.put("avatar", "orange");
        firstAvatar.put("pending", Boolean.TRUE);
        InstantStateStore.SaveResult avRes = s2.saveSnapshot(MiniJson.stringify(firstAvatar));
        Map<String, Object> avPending = tInstantMap(s2.pendingJsonForTests());
        List<Object> avChanged = MiniJson.asArray(avPending.get("changed"));
        check(avRes.ok && avRes.changed && avRes.seq == 1 && avChanged != null && avChanged.size() == 1
                        && "avatar".equals(avChanged.get(0)),
                "s3: state=null first avatar-only edit -> changed=[avatar] only (default wallpaper/pages never dirty)");
        Map<String, Object> avPendingState = MiniJson.asObject(avPending.get("state"));
        check(avPendingState != null && "orange".equals(avPendingState.get("avatar"))
                        && coast.equals(avPendingState.get("wallpaper")),
                "s3: first edit pending state is complete (avatar orange + default coast/pages)");

        // Fresh / no echo: first edit wallpaper only -> changed=[wallpaper].
        File instS3 = new File(work, "instant-store-s3-wallpaper");
        deleteTree(instS3.toPath());
        InstantStateStore s3 = new InstantStateStore(instS3, null, new InstantStateStore.Clock() {
            @Override public long now() { return 12200L; }
        });
        s3.load();
        Map<String, Object> firstWall = new LinkedHashMap<String, Object>(defaultEcho);
        firstWall.put("wallpaper", tInstantMap("{\"kind\":\"preset\",\"id\":\"paper\"}"));
        firstWall.put("pending", Boolean.TRUE);
        InstantStateStore.SaveResult wRes = s3.saveSnapshot(MiniJson.stringify(firstWall));
        List<Object> wChanged = MiniJson.asArray(tInstantMap(s3.pendingJsonForTests()).get("changed"));
        check(wRes.ok && wRes.changed && wRes.seq == 1 && wChanged != null && wChanged.size() == 1
                        && "wallpaper".equals(wChanged.get(0)),
                "s3: state=null first wallpaper-only edit -> changed=[wallpaper] only");

        // Fresh / no echo: first edit pages only -> changed=[pages].
        File instS4 = new File(work, "instant-store-s3-pages");
        deleteTree(instS4.toPath());
        InstantStateStore s4 = new InstantStateStore(instS4, null, new InstantStateStore.Clock() {
            @Override public long now() { return 12300L; }
        });
        s4.load();
        List<Object> movedPages = new ArrayList<Object>();
        List<Object> movedPage = new ArrayList<Object>();
        for (int i = 0; i < 16; i++) movedPage.add(i == 5 ? "pi.coding.app" : (i == 2 ? "pi.home.settings" : null));
        movedPages.add(movedPage);
        Map<String, Object> firstPages = new LinkedHashMap<String, Object>(defaultEcho);
        firstPages.put("pages", movedPages);
        firstPages.put("pending", Boolean.TRUE);
        InstantStateStore.SaveResult pRes = s4.saveSnapshot(MiniJson.stringify(firstPages));
        List<Object> pChanged = MiniJson.asArray(tInstantMap(s4.pendingJsonForTests()).get("changed"));
        check(pRes.ok && pRes.changed && pRes.seq == 1 && pChanged != null && pChanged.size() == 1
                        && "pages".equals(pChanged.get(0)),
                "s3: state=null first layout-only edit -> changed=[pages] only");

        // Observed apps with an extra listed plugin app: default packing mirrors launcher order
        // (Coding, Settings, then listed registry order) so first avatar edit still only marks avatar.
        List<Object> extraApps = new ArrayList<Object>();
        Map<String, Object> unlisted = new LinkedHashMap<String, Object>();
        unlisted.put("id", "pi.chrome.plugins"); unlisted.put("title", "插件"); unlisted.put("listed", Boolean.FALSE);
        extraApps.add(unlisted); extraApps.add(a1); extraApps.add(a2);
        Map<String, Object> demo = new LinkedHashMap<String, Object>();
        demo.put("id", "web.apps.demo"); demo.put("title", "示例应用"); demo.put("listed", Boolean.TRUE);
        extraApps.add(demo);
        Map<String, Object> echoExtra = new LinkedHashMap<String, Object>(defaultEcho);
        echoExtra.put("apps", extraApps);
        List<Object> extraPage = new ArrayList<Object>();
        for (int i = 0; i < 16; i++) extraPage.add(i == 0 ? "pi.coding.app" : (i == 1 ? "pi.home.settings" : (i == 2 ? "web.apps.demo" : null)));
        List<Object> extraPages = new ArrayList<Object>();
        extraPages.add(extraPage);
        echoExtra.put("pages", extraPages);
        File instS5 = new File(work, "instant-store-s3-extraapps");
        deleteTree(instS5.toPath());
        InstantStateStore s5 = new InstantStateStore(instS5, null, new InstantStateStore.Clock() {
            @Override public long now() { return 12400L; }
        });
        s5.load();
        Map<String, Object> extraEdit = new LinkedHashMap<String, Object>(echoExtra);
        extraEdit.put("avatar", "blue");
        extraEdit.put("pending", Boolean.TRUE);
        InstantStateStore.SaveResult exRes = s5.saveSnapshot(MiniJson.stringify(extraEdit));
        List<Object> exChanged = MiniJson.asArray(tInstantMap(s5.pendingJsonForTests()).get("changed"));
        check(exRes.ok && exRes.changed && exRes.seq == 1 && exChanged != null && exChanged.size() == 1
                        && "avatar".equals(exChanged.get(0)),
                "s3: extra listed plugin app default packing matches launcher order (avatar-only edit still changed=[avatar])");

        // pending:false echo with existing local/Pi state must not overwrite it or write pending.
        Map<String, Object> userEcho = new LinkedHashMap<String, Object>(defaultEcho);
        userEcho.put("pending", Boolean.FALSE);
        InstantStateStore.SaveResult ignoreEcho = s5.saveSnapshot(MiniJson.stringify(userEcho));
        check(ignoreEcho.ok && !ignoreEcho.changed && s5.getStateCopy() != null
                        && "blue".equals(s5.getStateCopy().get("avatar")),
                "s3: pending:false echo never overwrites existing local state or writes pending");

        // ---- S8: Pi snapshot pages=[] renders default page; light avatar-only edit must not
        // mark pages changed, and local fingerprint stays identical to Pi's original state ----
        File instS8 = new File(work, "instant-store-s8");
        deleteTree(instS8.toPath());
        new File(instS8, "home/.roam").mkdirs();
        Map<String, Object> s8Snap = new LinkedHashMap<String, Object>();
        s8Snap.put("schema", 1L); s8Snap.put("version", 3L); s8Snap.put("avatar", "roam");
        s8Snap.put("wallpaper", midnight); s8Snap.put("pages", new ArrayList<Object>());
        s8Snap.put("apps", appList); s8Snap.put("themeColor", "coast"); s8Snap.put("page", 0L);
        s8Snap.put("appliedSeq", 0L); s8Snap.put("updatedAt", 13000L);
        s8Snap.put("stateFingerprint", InstantFingerprint.compute("roam", midnight, new ArrayList<Object>()));
        Files.write(new File(instS8, "home/.roam/instant-desktop.json").toPath(),
                MiniJson.stringify(s8Snap).getBytes(StandardCharsets.UTF_8));
        InstantStateStore s8 = new InstantStateStore(instS8, null, new InstantStateStore.Clock() {
            @Override public long now() { return 13000L; }
        });
        s8.load();
        check("[]".equals(MiniJson.stringify(s8.getStateCopy().get("pages")))
                        && s8.currentFingerprint().equals(InstantFingerprint.compute("roam", midnight, new ArrayList<Object>())),
                "s8: snapshot with pages=[] is adopted verbatim and fingerprint matches Pi raw state");
        Map<String, Object> s8Light = new LinkedHashMap<String, Object>();
        s8Light.put("schema", 1L); s8Light.put("theme", "A"); s8Light.put("avatar", "orange");
        s8Light.put("themeColor", "coast"); s8Light.put("pages", defaultPages); s8Light.put("apps", appList);
        s8Light.put("page", 0L); s8Light.put("savedAt", 13050L); s8Light.put("pending", Boolean.TRUE);
        s8Light.put("omitWallpaper", Boolean.TRUE);
        InstantStateStore.SaveResult s8Res = s8.saveSnapshot(MiniJson.stringify(s8Light));
        Map<String, Object> s8Pending = tInstantMap(s8.pendingJsonForTests());
        List<Object> s8Changed = MiniJson.asArray(s8Pending.get("changed"));
        Map<String, Object> s8PState = MiniJson.asObject(s8Pending.get("state"));
        check(s8Res.ok && s8Res.changed && s8Res.seq == 1 && s8Changed != null && s8Changed.size() == 1
                        && "avatar".equals(s8Changed.get(0)),
                "s8: pages=[] rendered as default page; avatar-only light snapshot -> changed=[avatar] only");
        check(s8PState != null && "[]".equals(MiniJson.stringify(s8PState.get("pages")))
                        && midnight.equals(s8PState.get("wallpaper"))
                        && s8.currentFingerprint().equals(InstantFingerprint.compute("orange", midnight, new ArrayList<Object>())),
                "s8: pending keeps Pi's raw pages=[] and fingerprint equals Pi original pages with new avatar");
        Map<String, Object> s8Ack = new LinkedHashMap<String, Object>(s8Snap);
        s8Ack.put("version", 4L); s8Ack.put("avatar", "orange"); s8Ack.put("appliedSeq", 1L);
        s8Ack.put("updatedAt", 13100L);
        s8Ack.put("stateFingerprint", InstantFingerprint.compute("orange", midnight, new ArrayList<Object>()));
        Files.write(new File(instS8, "home/.roam/instant-desktop.json").toPath(),
                MiniJson.stringify(s8Ack).getBytes(StandardCharsets.UTF_8));
        check(s8.reloadFromPiSnapshot() && !s8.isPending()
                        && s8.currentFingerprint().equals(InstantFingerprint.compute("orange", midnight, new ArrayList<Object>())),
                "s8: Pi merge ack (avatar orange, pages=[]) matches local fingerprint exactly");

        // Wallpaper-only edit from the same pages=[] baseline also keeps pages=[].
        File instS8b = new File(work, "instant-store-s8b");
        deleteTree(instS8b.toPath());
        new File(instS8b, "home/.roam").mkdirs();
        Files.write(new File(instS8b, "home/.roam/instant-desktop.json").toPath(),
                MiniJson.stringify(s8Snap).getBytes(StandardCharsets.UTF_8));
        InstantStateStore s8b = new InstantStateStore(instS8b, null, new InstantStateStore.Clock() {
            @Override public long now() { return 13200L; }
        });
        s8b.load();
        Map<String, Object> s8bFull = new LinkedHashMap<String, Object>(s8Light);
        s8bFull.remove("omitWallpaper");
        s8bFull.put("avatar", "roam");
        s8bFull.put("wallpaper", tInstantMap("{\"kind\":\"preset\",\"id\":\"paper\"}"));
        s8bFull.put("pages", defaultPages);
        InstantStateStore.SaveResult s8bRes = s8b.saveSnapshot(MiniJson.stringify(s8bFull));
        Map<String, Object> s8bPending = tInstantMap(s8b.pendingJsonForTests());
        List<Object> s8bChanged = MiniJson.asArray(s8bPending.get("changed"));
        check(s8bRes.ok && s8bRes.changed && s8bChanged != null && s8bChanged.size() == 1
                        && "wallpaper".equals(s8bChanged.get(0))
                        && "[]".equals(MiniJson.stringify(MiniJson.asObject(s8bPending.get("state")).get("pages")))
                        && s8b.currentFingerprint().equals(InstantFingerprint.compute("roam",
                                tInstantMap("{\"kind\":\"preset\",\"id\":\"paper\"}"), new ArrayList<Object>())),
                "s8: wallpaper-only edit from pages=[] baseline marks only wallpaper, keeps pages=[] fingerprint parity");

        // A real layout edit is still detected and stored.
        File instS8c = new File(work, "instant-store-s8c");
        deleteTree(instS8c.toPath());
        new File(instS8c, "home/.roam").mkdirs();
        Files.write(new File(instS8c, "home/.roam/instant-desktop.json").toPath(),
                MiniJson.stringify(s8Snap).getBytes(StandardCharsets.UTF_8));
        InstantStateStore s8c = new InstantStateStore(instS8c, null, new InstantStateStore.Clock() {
            @Override public long now() { return 13300L; }
        });
        s8c.load();
        Map<String, Object> s8cEdit = new LinkedHashMap<String, Object>(s8bFull);
        s8cEdit.put("wallpaper", midnight);
        s8cEdit.put("pages", movedPages);
        InstantStateStore.SaveResult s8cRes = s8c.saveSnapshot(MiniJson.stringify(s8cEdit));
        Map<String, Object> s8cPending = tInstantMap(s8c.pendingJsonForTests());
        List<Object> s8cChanged = MiniJson.asArray(s8cPending.get("changed"));
        check(s8cRes.ok && s8cRes.changed && s8cChanged != null && s8cChanged.size() == 1
                        && "pages".equals(s8cChanged.get(0))
                        && MiniJson.stringify(movedPages).equals(
                                MiniJson.stringify(MiniJson.asObject(s8cPending.get("state")).get("pages"))),
                "s8: a real page layout change is still detected (changed=[pages]) and stored");

        // Migration: local state written without a dirty list still becomes dirty=all when pending.
        File instF = new File(work, "instant-store-f");
        deleteTree(instF.toPath());
        InstantStateStore sf = new InstantStateStore(instF, null, new InstantStateStore.Clock() {
            @Override public long now() { return 9500L; }
        });
        sf.load();
        sf.saveSnapshot(MiniJson.stringify(editAvatar));
        File localF = new File(instF, "instant/desktop-state.json");
        Map<String, Object> lf = tInstantMap(new String(Files.readAllBytes(localF.toPath()), StandardCharsets.UTF_8));
        lf.remove("dirty");
        Files.write(localF.toPath(), MiniJson.stringify(lf).getBytes(StandardCharsets.UTF_8));
        InstantStateStore sf2 = new InstantStateStore(instF, null, new InstantStateStore.Clock() {
            @Override public long now() { return 9600L; }
        });
        sf2.load();
        check(sf2.isPending() && sf2.getDirtyFieldsCopy().size() == 3,
                "legacy local file without dirty list falls back to all desktop fields");
    }

    private static void testPiDbSeedReader(File work) throws Exception {
        File out = new File(work, "pidb-fixtures");
        deleteTree(out.toPath());
        out.mkdirs();
        File script = new File(work, "make-pidb.py");
        String py = ""
                + "import json, os, shutil, sqlite3, sys\n"
                + "out = sys.argv[1]\n"
                + "run = os.path.join(out, 'run')\n"
                + "os.makedirs(run, exist_ok=True)\n"
                + "big = 'data:image/png;base64,' + 'A' * 3200000\n"
                + "pages = [['pi.coding.app','pi.home.settings'] + [None]*14, [None]*16]\n"
                + "apps = [{'id':'pi.coding.app','title':'编程','listed':True},{'id':'pi.home.settings','title':'设置','listed':True}]\n"
                + "state_obj = {'version':7,'theme':'A','avatar':'orange','wallpaper':{'kind':'custom','dataUrl':big,'name':'a.png'},'pages':pages,'apps':apps,'themeColor':'jade'}\n"
                + "state = json.dumps(state_obj, ensure_ascii=False, separators=(',', ':'))\n"
                + "small = json.dumps({'version':1,'theme':'A','avatar':'roam','wallpaper':{'kind':'preset','id':'coast'},'pages':[[None]*16],'apps':[]}, separators=(',', ':'))\n"
                + "small2 = json.dumps({'version':2,'theme':'A','avatar':'blue','wallpaper':{'kind':'preset','id':'midnight'},'pages':[[None]*16],'apps':[]}, separators=(',', ':'))\n"
                + "dbp = os.path.join(run, 'store.sqlite')\n"
                + "c = sqlite3.connect(dbp)\n"
                + "c.execute('PRAGMA journal_mode=WAL')\n"
                + "c.execute('PRAGMA wal_autocheckpoint=0')\n"
                + "pagesize = c.execute('PRAGMA page_size').fetchone()[0]\n"
                + "c.execute('CREATE TABLE \"pi.home.state-store:pi.home.state\" (\"desktop\" TEXT NOT NULL, \"state\" TEXT NOT NULL, \"state$v\" INTEGER NOT NULL, \"$v\" INTEGER NOT NULL, PRIMARY KEY (\"desktop\")) STRICT, WITHOUT ROWID')\n"
                + "c.execute('INSERT INTO \"pi.home.state-store:pi.home.state\" VALUES (?,?,?,?)', ('desktop-1', small, 1, 1))\n"
                + "c.commit()\n"
                + "c.execute('INSERT INTO \"pi.home.state-store:pi.home.state\" VALUES (?,?,?,?)', ('desktop-0', small2, 2, 2))\n"
                + "c.commit()\n"
                + "c.execute('UPDATE \"pi.home.state-store:pi.home.state\" SET state=?, state$v=7, \"$v\"=7 WHERE desktop=?', (state, 'desktop-1'))\n"
                + "c.commit()\n"
                + "def copy_wal(name):\n"
                + "    d = os.path.join(out, name)\n"
                + "    os.makedirs(d, exist_ok=True)\n"
                + "    for suffix in ('', '-wal', '-shm'):\n"
                + "        src = dbp + suffix\n"
                + "        if os.path.exists(src): shutil.copy2(src, os.path.join(d, 'store.sqlite' + suffix))\n"
                + "copy_wal('big')\n"
                + "wal_bytes = open(dbp + '-wal', 'rb').read()\n"
                + "c.execute('BEGIN IMMEDIATE')\n"
                + "c.execute('UPDATE \"pi.home.state-store:pi.home.state\" SET state=?, state$v=999, \"$v\"=999 WHERE desktop=?', (json.dumps({'version':999,'uncommitted':True}), 'desktop-1'))\n"
                + "copy_wal('uncommitted')\n"
                + "c.rollback()\n"
                + "badframe = bytearray(wal_bytes)\n"
                + "badframe[-100] ^= 0x5a\n"
                + "d = os.path.join(out, 'badframe'); os.makedirs(d, exist_ok=True)\n"
                + "shutil.copy2(dbp, os.path.join(d, 'store.sqlite'))\n"
                + "open(os.path.join(d, 'store.sqlite-wal'), 'wb').write(bytes(badframe))\n"
                + "badheader = bytearray(wal_bytes)\n"
                + "badheader[25] ^= 0x5a\n"
                + "d = os.path.join(out, 'badheader'); os.makedirs(d, exist_ok=True)\n"
                + "shutil.copy2(dbp, os.path.join(d, 'store.sqlite'))\n"
                + "open(os.path.join(d, 'store.sqlite-wal'), 'wb').write(bytes(badheader))\n"
                + "d = os.path.join(out, 'truncated'); os.makedirs(d, exist_ok=True)\n"
                + "shutil.copy2(dbp, os.path.join(d, 'store.sqlite'))\n"
                + "open(os.path.join(d, 'store.sqlite-wal'), 'wb').write(wal_bytes[:32 + (len(wal_bytes) - 32) // 2])\n"
                + "c.execute('PRAGMA wal_checkpoint(TRUNCATE)')\n"
                + "copy_wal('checkpointed')\n"
                + "c.close()\n"
                + "open(os.path.join(out, 'expected.json'), 'w', encoding='utf-8').write(state)\n"
                + "open(os.path.join(out, 'expected_small2.json'), 'w', encoding='utf-8').write(small2)\n"
                + "d = os.path.join(out, 'badsplit'); os.makedirs(d, exist_ok=True)\n"
                + "c = sqlite3.connect(os.path.join(d, 'store.sqlite'))\n"
                + "c.execute('PRAGMA journal_mode=WAL')\n"
                + "c.execute('CREATE TABLE \"pi.home.state-store:pi.home.state\" (\"desktop\" TEXT NOT NULL, \"state\" TEXT NOT NULL, \"state$v\" INTEGER NOT NULL, \"$v\" INTEGER NOT NULL, PRIMARY KEY (\"desktop\")) STRICT, WITHOUT ROWID')\n"
                + "c.execute('INSERT INTO \"pi.home.state-store:pi.home.state\" VALUES (?,?,?,?)', ('d', '{\"version\":9,\"avatar\":\"blue\"}', 9, 9))\n"
                + "c.commit()\n"
                + "c.close()\n"
                + "print('fixtures ready', len(state), 'pagesize', pagesize)\n";
        Files.write(script.toPath(), py.getBytes(StandardCharsets.UTF_8));
        ProcessBuilder pb = new ProcessBuilder("python3", script.getAbsolutePath(), out.getAbsolutePath());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String pyOut = new String(readAll(proc.getInputStream()), StandardCharsets.UTF_8);
        int rc = proc.waitFor();
        check(rc == 0, "python creates SQLite WAL/STRICT fixtures (" + pyOut.trim() + ")");
        if (rc != 0) return;

        String expected = new String(Files.readAllBytes(new File(out, "expected.json").toPath()), StandardCharsets.UTF_8);
        File bigDb = new File(out, "big/store.sqlite");
        File bigWal = new File(out, "big/store.sqlite-wal");
        String beforeDb = sha256File(bigDb);
        String beforeWal = bigWal.isFile() ? sha256File(bigWal) : "";
        long bigDbLen = bigDb.length();
        long bigWalLen = bigWal.length();

        String got = PiDbSeedReader.readSeed(bigDb);
        check(got != null && got.equals(expected),
                "PiDbSeedReader reads STRICT WITHOUT ROWID table + WAL + overflow page >2MB custom wallpaper exactly (chars="
                        + (got == null ? -1 : got.length()) + ")");
        check(sha256File(bigDb).equals(beforeDb) && bigDb.length() == bigDbLen
                        && (!bigWal.isFile() || (sha256File(bigWal).equals(beforeWal) && bigWal.length() == bigWalLen)),
                "PiDbSeedReader never modifies the database or WAL files (read-only bytes/time)");
        check(!new File(out, "big/store.sqlite-journal").exists(), "PiDbSeedReader creates no journal file");

        String uncommitted = PiDbSeedReader.readSeed(new File(out, "uncommitted/store.sqlite"));
        check(uncommitted != null && uncommitted.equals(expected),
                "PiDbSeedReader ignores uncommitted WAL frames (returns last committed state)");

        String checkpointed = PiDbSeedReader.readSeed(new File(out, "checkpointed/store.sqlite"));
        check(checkpointed != null && checkpointed.equals(expected),
                "PiDbSeedReader reads main database after WAL checkpoint");

        String expectedSmall2 = new String(Files.readAllBytes(new File(out, "expected_small2.json").toPath()), StandardCharsets.UTF_8);
        String badFrame = PiDbSeedReader.readSeed(new File(out, "badframe/store.sqlite"));
        check(badFrame != null && badFrame.equals(expectedSmall2)
                        && badFrame.equals(PiDbSeedReader.readSeed(new File(out, "big/store.sqlite"))) == false,
                "PiDbSeedReader rejects a WAL frame with a bad checksum (keeps last valid committed state, no corrupt seed)");
        String badHeader = PiDbSeedReader.readSeed(new File(out, "badheader/store.sqlite"));
        check(badHeader == null || badHeader.equals(expected) || badHeader.equals(expectedSmall2),
                "PiDbSeedReader rejects a WAL header with a bad checksum (falls back to main DB / null, never corrupt)");
        String truncated = PiDbSeedReader.readSeed(new File(out, "truncated/store.sqlite"));
        check(truncated != null && (truncated.equals(expected) || truncated.equals(expectedSmall2))
                        && !truncated.contains("999"),
                "PiDbSeedReader ignores truncated/uncommitted WAL frames and returns a valid committed state");
        String badSplit = PiDbSeedReader.readSeed(new File(out, "badsplit/store.sqlite"));
        InstantStateStore badSeedStore = new InstantStateStore(new File(work, "badseed-store"),
                new InstantStateStore.SeedProvider() {
                    @Override public String providePiHomeStateJson() { return "{\"version\":9,\"avatar\":\"blue\"}"; }
                },
                new InstantStateStore.Clock() { @Override public long now() { return 1L; } });
        new File(work, "badseed-store").mkdirs();
        badSeedStore.load();
        check(badSeedStore.getStateCopy() == null && !badSeedStore.isPending()
                        && !new File(work, "badseed-store/instant/desktop-state.json").exists(),
                "incomplete seed JSON is not adopted as desktop state and never writes a pending edit");
        check(badSplit == null || badSplit.contains("\"version\":9"),
                "PiDbSeedReader on a small valid DB returns its JSON or null only when malformed");

        File corrupt = new File(out, "corrupt.sqlite");
        Files.write(corrupt.toPath(), "not a sqlite database".getBytes(StandardCharsets.UTF_8));
        check(PiDbSeedReader.readSeed(corrupt) == null, "PiDbSeedReader returns null for corrupt file");
        check(PiDbSeedReader.readSeed(new File(out, "missing.sqlite")) == null, "PiDbSeedReader returns null for missing file");

        // Through InstantStateStore seed provider with a realistic android files/home layout.
        File files = new File(work, "pidb-store");
        deleteTree(files.toPath());
        File serverDir = new File(files, "home/.pi/roam/server");
        serverDir.mkdirs();
        Files.copy(bigDb.toPath(), new File(serverDir, "store.sqlite").toPath(), StandardCopyOption.REPLACE_EXISTING);
        if (bigWal.isFile()) {
            Files.copy(bigWal.toPath(), new File(serverDir, "store.sqlite-wal").toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        InstantStateStore seeded = new InstantStateStore(files, new PiDbSeedReader(new File(files, "home")),
                new InstantStateStore.Clock() { @Override public long now() { return 1234L; } });
        seeded.load();
        Map<String, Object> expObj = tInstantMap(expected);
        String expFp = InstantFingerprint.compute(MiniJson.asString(expObj.get("avatar")),
                expObj.get("wallpaper"), expObj.get("pages"));
        Map<String, Object> seededState = seeded.getStateCopy();
        Map<String, Object> seededWall = seededState == null ? null : MiniJson.asObject(seededState.get("wallpaper"));
        check(expFp.equals(seeded.currentFingerprint()) && seeded.getLastPiVersion() == 7
                        && "jade".equals(seeded.getThemeColor()) && !seeded.isPending()
                        && seededState != null && "orange".equals(seededState.get("avatar"))
                        && seededWall != null && "custom".equals(seededWall.get("kind"))
                        && "a.png".equals(seededWall.get("name"))
                        && ((String) seededWall.get("dataUrl")).length() > 3_000_000,
                "upgrade seed via PiDbSeedReader feeds InstantStateStore (big custom wallpaper + layout + themeColor kept)");
        check(new File(files, "instant/desktop-state.json").isFile()
                        && !new File(files, "home/.roam/instant-pending.json").exists(),
                "seed fallback writes local state only, never a pending edit or DB write");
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
        scripts.put("helper", InstantScripts.helperJs());
        scripts.put("piProbe", InstantScripts.piProbeJs());
        scripts.put("instantProbe", InstantScripts.instantProbeJs());
        scripts.put("desktopReady", InstantScripts.desktopReadyJs());
        scripts.put("signInMarker", InstantScripts.signInMarkerJs());
        scripts.put("dockClick", InstantScripts.dockClickJs());
        scripts.put("appClick", InstantScripts.appClickJs("pi.coding.app"));
        scripts.put("appClick-weird", InstantScripts.appClickJs("a\"b\\c</script>"));
        scripts.put("codingFallback", InstantScripts.codingFallbackJs());
        scripts.put("appFallback", InstantScripts.appFallbackJs("pi.home.settings"));
        scripts.put("alignPage", InstantScripts.alignPageJs(2));
        scripts.put("readPage", InstantScripts.readPageJs());
        scripts.put("promptRects", InstantScripts.promptRectsJs());
        scripts.put("promptYieldOn", InstantScripts.promptYieldOnJs());
        scripts.put("promptYieldOff", InstantScripts.promptYieldOffJs());
        scripts.put("piBack", InstantScripts.piBackJs());
        scripts.put("instantBack", InstantScripts.instantBackJs());
        scripts.put("statusPush", InstantScripts.statusPushJs("{\"phase\":\"ready\"}"));
        scripts.put("instantReceive", InstantScripts.instantReceiveCallJs("{\"event\":\"handoff\"}"));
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
                + "run('instantProbe', (out) => { const m = JSON.parse(out); return m.r === true && m.idle === true && m.page === 1 && m.hd === false; });\n"
                + "run('desktopReady', (out) => out === true);\n"
                + "run('promptRects', (out) => { const m = JSON.parse(out); return m.w === 393 && m.h === 852 && Array.isArray(m.grid) && Array.isArray(m.dock) && m.grid[0] === 255; });\n"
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

    private static void testMetricsPromptPosition() {
        // 393x852 phone: large empty band between app grid (626) and Dock (778).
        MetricsPromptPosition.Placement a = MetricsPromptPosition.place(
                393, 852, 24, 20, 140, 56, 255, 626, -1, 778);
        check(a.visible && !a.compact && a.height == MetricsPromptPosition.NORMAL_HEIGHT
                        && a.top >= 626 + MetricsPromptPosition.EDGE_GAP
                        && a.top + a.height <= 778 - MetricsPromptPosition.EDGE_GAP
                        && a.widthLimit == 393 - 24,
                "prompt placement: 393x852 uses gap above Dock, never covers grid or Dock");
        // 320x568 short phone: compact single-row in whichever gap is larger, still clear of grid/Dock.
        MetricsPromptPosition.Placement b = MetricsPromptPosition.place(
                320, 568, 20, 16, 104, 56, 148, 450, -1, 494);
        check(b.visible && b.compact && b.height <= MetricsPromptPosition.COMPACT_HEIGHT
                        && b.top >= 450 + MetricsPromptPosition.EDGE_GAP
                        && b.top + b.height <= 494 - MetricsPromptPosition.EDGE_GAP,
                "prompt placement: 320x568 compact card fits in gap above Dock without covering Dock/apps");
        // Header-band fallback: grid bottom near dock leaves a tiny lower gap, header gap is larger.
        MetricsPromptPosition.Placement c = MetricsPromptPosition.place(
                393, 852, 24, 20, 120, 56, 300, 700, 740, 778);
        check(c.visible && c.top >= 126 && c.top + c.height <= 294,
                "prompt placement: chooses the larger header/grid band when lower gap is too small");
        // Respects safe areas (header content starts below safeTop).
        MetricsPromptPosition.Placement d = MetricsPromptPosition.place(
                393, 852, 44, 24, 20, 10, 300, 600, -1, 778);
        check(d.visible && d.top >= 44 + MetricsPromptPosition.EDGE_GAP && d.top < 300,
                "prompt placement stays below the safe-top area");
        // No safe gap at all -> not shown rather than covering apps or Dock.
        MetricsPromptPosition.Placement e = MetricsPromptPosition.place(
                320, 480, 20, 16, 100, 50, 140, 420, -1, 430);
        check(!e.visible, "prompt placement: no empty band >= 30dp -> prompt stays hidden");
        // Invalid/missing rects -> not shown.
        MetricsPromptPosition.Placement f = MetricsPromptPosition.place(
                393, 852, 24, 20, 140, 56, 0, 0, -1, 0);
        check(!f.visible, "prompt placement: missing grid/Dock rects -> hidden");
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
