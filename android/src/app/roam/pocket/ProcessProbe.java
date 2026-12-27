package app.roam.pocket;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs a short diagnostic command with a hard timeout and cancellation.
 * Output is drained and discarded, never retained, logged or returned.
 */
public final class ProcessProbe {
    public static final String EXITED = "exited";
    public static final String TIMEOUT = "timeout";
    public static final String CANCELLED = "cancelled";

    public interface CancelCheck {
        boolean cancelled();
    }

    public static final class Outcome {
        public final String status;
        public final int exitCode; // -1 when no exit status is available
        public final long elapsedMs;

        private Outcome(String status, int exitCode, long elapsedMs) {
            this.status = status;
            this.exitCode = exitCode;
            this.elapsedMs = Math.max(0L, elapsedMs);
        }

        public boolean exited() { return EXITED.equals(status); }
        public boolean timedOut() { return TIMEOUT.equals(status); }
        public boolean cancelled() { return CANCELLED.equals(status); }
    }

    private ProcessProbe() {}

    public static Outcome run(List<String> command, File directory, Map<String, String> env,
                              long timeoutMs, CancelCheck cancelCheck)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        if (directory != null) pb.directory(directory);
        if (env != null && !env.isEmpty()) pb.environment().putAll(env);
        // Android apps are run under a seccomp allow-list; PRoot must never
        // inherit a parent PROOT_NO_SECCOMP (Operit2 removes it in runtime_common.rs).
        // ProcessBuilder's map starts from the parent process, so putAll alone
        // cannot delete an inherited key.
        pb.environment().remove("PROOT_NO_SECCOMP");
        pb.redirectErrorStream(true);

        long started = System.nanoTime();
        Process p = pb.start();
        try { p.getOutputStream().close(); } catch (IOException ignored) {}

        Thread drain = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[1024];
                while (in.read(buf) >= 0) {
                    // Intentionally discard all probe output.
                }
            } catch (IOException ignored) {}
        }, "roam-probe-drain");
        drain.setDaemon(true);
        drain.start();

        long deadline = started + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        try {
            while (true) {
                if (cancelCheck != null && cancelCheck.cancelled()) {
                    terminate(p);
                    return new Outcome(CANCELLED, -1, elapsedMs(started));
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    terminate(p);
                    return new Outcome(TIMEOUT, -1, elapsedMs(started));
                }
                long sliceMs = Math.min(100L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
                if (p.waitFor(sliceMs, TimeUnit.MILLISECONDS)) {
                    int code = -1;
                    try { code = p.exitValue(); } catch (Throwable ignored) {}
                    if (cancelCheck != null && cancelCheck.cancelled()) {
                        return new Outcome(CANCELLED, -1, elapsedMs(started));
                    }
                    return new Outcome(EXITED, code, elapsedMs(started));
                }
            }
        } catch (InterruptedException e) {
            terminate(p);
            throw e;
        } finally {
            if (p.isAlive()) terminate(p);
        }
    }

    private static void terminate(Process p) {
        try { p.destroy(); } catch (Throwable ignored) {}
        try {
            if (p.waitFor(300, TimeUnit.MILLISECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {}
        try { p.destroyForcibly(); } catch (Throwable ignored) {}
        try { p.waitFor(500, TimeUnit.MILLISECONDS); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {}
    }

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
    }
}
