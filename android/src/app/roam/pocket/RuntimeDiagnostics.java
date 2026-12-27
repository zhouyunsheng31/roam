package app.roam.pocket;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Immutable, non-sensitive record of the minimal startup diagnostic ladder:
 * native PRoot binary, guest /bin/sh, guest Node, then the real Pi Roam launch.
 *
 * Only the stage id, status, exit code and a derived signal number/name are
 * stored. Raw process output is never captured or kept here.
 */
public final class RuntimeDiagnostics {
    public static final String STAGE_PROOT = "proot";
    public static final String STAGE_SH = "sh";
    public static final String STAGE_NODE = "node";
    public static final String STAGE_PI = "pi";

    public static final List<String> STAGES = Collections.unmodifiableList(
            Arrays.asList(STAGE_PROOT, STAGE_SH, STAGE_NODE, STAGE_PI));

    public static final String PENDING = "pending";
    public static final String RUNNING = "running";
    public static final String PASSED = "passed";
    public static final String FAILED = "failed";
    public static final String TIMEOUT = "timeout";
    public static final String SKIPPED = "skipped";
    public static final String STOPPED = "stopped";

    public static final class StageResult {
        public final String stage;
        public final String status;
        public final int exitCode; // -1 when no exit status was recorded
        public final int signal;   // 0 when unknown or not signal-like
        public final long elapsedMs;

        private StageResult(String stage, String status, int exitCode, int signal, long elapsedMs) {
            this.stage = stage;
            this.status = status;
            this.exitCode = exitCode;
            this.signal = signal;
            this.elapsedMs = Math.max(0L, elapsedMs);
        }

        public static StageResult pending(String stage) {
            return new StageResult(stage, PENDING, -1, 0, 0);
        }

        public static StageResult running(String stage) {
            return new StageResult(stage, RUNNING, -1, 0, 0);
        }

        public static StageResult passed(String stage, long elapsedMs) {
            return new StageResult(stage, PASSED, 0, 0, elapsedMs);
        }

        public static StageResult failed(String stage, int exitCode, long elapsedMs) {
            return new StageResult(stage, FAILED, exitCode, signalFromExit(exitCode), elapsedMs);
        }

        public static StageResult timeout(String stage, long elapsedMs) {
            return new StageResult(stage, TIMEOUT, -1, 0, elapsedMs);
        }

        public static StageResult skipped(String stage) {
            return new StageResult(stage, SKIPPED, -1, 0, 0);
        }

        public static StageResult stopped(String stage) {
            return new StageResult(stage, STOPPED, -1, 0, 0);
        }

        public boolean hasExitCode() {
            return exitCode >= 0;
        }

        public boolean isProblem() {
            return FAILED.equals(status) || TIMEOUT.equals(status);
        }

        /** Stable compact form, e.g. {@code sh=failed(exit=159,signal=31/SIGSYS)}. */
        public String compact() {
            StringBuilder sb = new StringBuilder();
            sb.append(stage).append('=').append(status);
            if (FAILED.equals(status) && exitCode >= 0) {
                sb.append("(exit=").append(exitCode);
                if (signal > 0) {
                    sb.append(",signal=").append(signal).append('/').append(signalName(signal));
                }
                sb.append(')');
            }
            return sb.toString();
        }
    }

    public final StageResult proot;
    public final StageResult sh;
    public final StageResult node;
    public final StageResult pi;

    private RuntimeDiagnostics(StageResult proot, StageResult sh, StageResult node, StageResult pi) {
        this.proot = proot;
        this.sh = sh;
        this.node = node;
        this.pi = pi;
    }

    public static RuntimeDiagnostics initial() {
        return new RuntimeDiagnostics(
                StageResult.pending(STAGE_PROOT),
                StageResult.pending(STAGE_SH),
                StageResult.pending(STAGE_NODE),
                StageResult.pending(STAGE_PI));
    }

    public StageResult get(String stage) {
        if (STAGE_PROOT.equals(stage)) return proot;
        if (STAGE_SH.equals(stage)) return sh;
        if (STAGE_NODE.equals(stage)) return node;
        if (STAGE_PI.equals(stage)) return pi;
        return null;
    }

    public RuntimeDiagnostics with(String stage, StageResult result) {
        if (stage == null || result == null) return this;
        if (STAGE_PROOT.equals(stage)) return new RuntimeDiagnostics(result, sh, node, pi);
        if (STAGE_SH.equals(stage)) return new RuntimeDiagnostics(proot, result, node, pi);
        if (STAGE_NODE.equals(stage)) return new RuntimeDiagnostics(proot, sh, result, pi);
        if (STAGE_PI.equals(stage)) return new RuntimeDiagnostics(proot, sh, node, result);
        return this;
    }

    public RuntimeDiagnostics withRunning(String stage) {
        return with(stage, StageResult.running(stage));
    }

    /** Mark stages that were never reached after a failed stage as skipped. */
    public RuntimeDiagnostics skipAfter(String stage) {
        int index = STAGES.indexOf(stage);
        if (index < 0) return this;
        StageResult[] all = {proot, sh, node, pi};
        boolean changed = false;
        for (int i = index + 1; i < all.length; i++) {
            if (PENDING.equals(all[i].status) || RUNNING.equals(all[i].status)) {
                all[i] = StageResult.skipped(all[i].stage);
                changed = true;
            }
        }
        return changed ? new RuntimeDiagnostics(all[0], all[1], all[2], all[3]) : this;
    }

    /** A user stop during a diagnostic/probe stage marks that running stage stopped. */
    public RuntimeDiagnostics stopRunning() {
        StageResult[] all = {proot, sh, node, pi};
        boolean changed = false;
        for (int i = 0; i < all.length; i++) {
            if (RUNNING.equals(all[i].status)) {
                all[i] = StageResult.stopped(all[i].stage);
                changed = true;
            }
        }
        return changed ? new RuntimeDiagnostics(all[0], all[1], all[2], all[3]) : this;
    }

    /** True while any stage is still running (failure diagnostics still collecting). */
    public boolean anyRunning() {
        for (StageResult r : new StageResult[]{proot, sh, node, pi}) {
            if (RUNNING.equals(r.status)) return true;
        }
        return false;
    }

    /** An unexpected error while a stage is running marks it failed without an exit code. */
    public RuntimeDiagnostics abortRunning() {
        StageResult[] all = {proot, sh, node, pi};
        boolean changed = false;
        for (int i = 0; i < all.length; i++) {
            if (RUNNING.equals(all[i].status)) {
                all[i] = StageResult.failed(all[i].stage, -1, all[i].elapsedMs);
                changed = true;
            }
        }
        return changed ? new RuntimeDiagnostics(all[0], all[1], all[2], all[3]) : this;
    }

    public StageResult firstProblem() {
        for (StageResult r : new StageResult[]{proot, sh, node, pi}) {
            if (r.isProblem()) return r;
        }
        return null;
    }

    public String stageLine() {
        return proot.compact() + " " + sh.compact() + " " + node.compact() + " " + pi.compact();
    }

    /**
     * Android/Java reports a signal-terminated child as 128 + signal number.
     * Values outside the signal range are treated as ordinary exit codes.
     */
    public static int signalFromExit(int exitCode) {
        if (exitCode >= 129 && exitCode <= 192) return exitCode - 128;
        return 0;
    }

    public static String signalName(int signal) {
        switch (signal) {
            case 1: return "SIGHUP";
            case 2: return "SIGINT";
            case 3: return "SIGQUIT";
            case 4: return "SIGILL";
            case 5: return "SIGTRAP";
            case 6: return "SIGABRT";
            case 7: return "SIGBUS";
            case 8: return "SIGFPE";
            case 9: return "SIGKILL";
            case 10: return "SIGUSR1";
            case 11: return "SIGSEGV";
            case 12: return "SIGUSR2";
            case 13: return "SIGPIPE";
            case 14: return "SIGALRM";
            case 15: return "SIGTERM";
            case 16: return "SIGSTKFLT";
            case 17: return "SIGCHLD";
            case 18: return "SIGCONT";
            case 19: return "SIGSTOP";
            case 20: return "SIGTSTP";
            case 21: return "SIGTTIN";
            case 22: return "SIGTTOU";
            case 23: return "SIGURG";
            case 24: return "SIGXCPU";
            case 25: return "SIGXFSZ";
            case 26: return "SIGVTALRM";
            case 27: return "SIGPROF";
            case 28: return "SIGWINCH";
            case 29: return "SIGIO";
            case 30: return "SIGPWR";
            case 31: return "SIGSYS";
            default: return signal > 0 ? "SIG" + signal : "none";
        }
    }

    /** Human-readable exit description used in static status messages. */
    public static String describeExit(int exitCode) {
        int signal = signalFromExit(exitCode);
        if (signal > 0) {
            return "退出码 " + exitCode + " · 信号 " + signal + " " + signalName(signal);
        }
        return "退出码 " + exitCode;
    }

    public List<String> stageNames() {
        return new ArrayList<String>(STAGES);
    }
}
