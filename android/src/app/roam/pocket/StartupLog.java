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

    public synchronized String report() {
        StringBuilder out = new StringBuilder("Roam 启动日志\n+0ms runtime-created\n");
        for (String entry : entries) out.append(entry).append('\n');
        return out.append('+').append(elapsed()).append("ms snapshot").toString();
    }
}
