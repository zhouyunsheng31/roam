package app.roam.pocket;

import java.util.ArrayDeque;

/** In-memory timeline. Callers pass only native event names and numeric codes,
 * never process output, console messages, document text or URLs. */
public final class StartupLog {
    private final long origin = System.nanoTime();
    private final ArrayDeque<String> entries = new ArrayDeque<>();
    private String previous;

    private long elapsed() {
        return (System.nanoTime() - origin) / 1_000_000L;
    }

    public synchronized void record(String event) {
        if (event.equals(previous) || !event.matches("[a-z0-9_ =-]{1,96}")) return;
        previous = event;
        if (entries.size() == 120) entries.removeFirst();
        entries.addLast("+" + elapsed() + "ms " + event);
    }

    // Only constant categories leave this method; the message may contain page data or credentials.
    public void browserError(int line, String message) {
        String m = message == null ? "" : message;
        String kind = m.contains("SyntaxError") || m.contains("Unexpected token") ? "syntax"
                : m.contains("is not a function") ? "missing-method"
                : m.contains("ReferenceError") ? "reference"
                : m.contains("TypeError") ? "type"
                : m.contains("Content Security Policy") ? "csp"
                : m.contains("Failed to load module") ? "module"
                : m.contains("Failed to load resource") ? "resource"
                : m.contains("WebSocket") ? "socket" : "other";
        record("js-error line=" + line + " kind=" + kind);
    }

    public synchronized String report() {
        StringBuilder out = new StringBuilder("Roam 启动日志\n+0ms runtime-created\n");
        for (String entry : entries) out.append(entry).append('\n');
        return out.append('+').append(elapsed()).append("ms snapshot").toString();
    }
}
