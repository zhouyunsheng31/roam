package app.roam.pocket;

import java.util.List;

/**
 * Builds the short, copyable, non-sensitive diagnostics report shown by the
 * native status page. Whitelisted fields only: no raw process output, no logs,
 * no owner sign-in URL/token and no app-private paths.
 */
public final class DiagnosticReport {
    private DiagnosticReport() {}

    public static String build(StatusSnapshot s) {
        if (s == null) return "Roam Pocket 诊断\nphase=unknown";
        StringBuilder sb = new StringBuilder(512);

        String version = safe(s.appVersion, 24);
        sb.append("Roam Pocket ").append(version.length() == 0 ? "?" : version);
        if (s.appVersionCode > 0) sb.append(" (").append(s.appVersionCode).append(')');
        sb.append(" 诊断\n");

        String manufacturer = safe(s.platformManufacturer, 40);
        String model = safe(s.platformModel, 60);
        String device = (manufacturer.length() > 0 ? manufacturer + " " : "")
                + (model.length() > 0 ? model : "unknown");
        String release = safe(s.platformRelease, 40);
        sb.append("device=").append(device)
                .append(" / Android ").append(release.length() == 0 ? "?" : release)
                .append(" (API ").append(s.platformApiLevel).append(")\n");
        sb.append("abis=").append(joinAbis(s.supportedAbis)).append('\n');

        RuntimeDiagnostics diag = s.diagnostics == null
                ? RuntimeDiagnostics.initial() : s.diagnostics;
        String phase = s.phase == null ? "unknown" : s.phase.wire;
        String error = s.errorCode == null ? "none" : safe(s.errorCode, 64);
        sb.append("phase=").append(phase).append(" error=").append(error).append('\n');
        sb.append("proot=").append(s.prootInstalled ? safe(s.prootState, 16) : "missing")
                .append(" loader=").append(s.prootLoaderInstalled ? "present" : "absent")
                .append(" rootfs=").append(s.rootfsReady ? "ready" : "pending")
                .append(" payload=").append(s.payloadReady ? "ready" : "pending")
                .append(" process=").append(s.processAlive ? "alive" : "stopped")
                .append(" http=").append(s.httpReachable ? "200"
                        : (s.httpStatus > 0 ? String.valueOf(s.httpStatus) : "-"))
                .append('\n');
        sb.append("stages: ").append(diag.stageLine()).append('\n');
        StartupTrace startup = s.startup == null ? StartupTrace.initial() : s.startup;
        sb.append(startup.reportLine());
        return sb.toString();
    }

    private static String joinAbis(List<String> abis) {
        if (abis == null || abis.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String abi : abis) {
            String value = safe(abi, 32);
            if (value.length() == 0) continue;
            if (count >= 8) break;
            if (count > 0) sb.append(',');
            sb.append(value);
            count++;
        }
        return count == 0 ? "-" : sb.toString();
    }

    private static String safe(String value, int max) {
        return JsonUtil.clean(value, max);
    }
}
