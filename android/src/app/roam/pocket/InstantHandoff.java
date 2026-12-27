package app.roam.pocket;

/**
 * Pure-Java handoff state machine between the instant local desktop and the
 * real Pi Home page. Keeps the conditions testable on the host JVM:
 *  - instant desktop ready/idle/page (from the instant page probe)
 *  - real Pi Home desktop ready/hash/page (from the Pi page probe)
 *  - local state fingerprint match with a 1200 ms grace after Pi Home ready
 *  - one pending user action (open programming / app) executed at handoff
 *  - coding input/send timing after clicking programming
 */
public final class InstantHandoff {
    public static final long GRACE_MS = 1200L;
    public static final long PAGE_ALIGN_WAIT_MS = 400L;

    public boolean instantReady = false;
    public boolean instantIdle = true;
    public int instantPage = 0;

    public boolean piDesktopReady = false;
    public boolean piLauncherReady = false;
    public String piStateHash = "";
    public int piPage = 0;
    public long piFirstReadyAtUptime = -1L;

    public boolean handoffDone = false;

    public String pendingKind = null; // "coding" | "app"
    public String pendingAppId = null;
    public long pendingClickAtUptime = -1L;

    public boolean pageAlignRequested = false;
    public long pageAlignRequestedAtUptime = -1L;

    public boolean codingWaiting = false;
    public long codingClickAtUptime = -1L;
    public boolean codingInputRecorded = false;
    public boolean codingSendRecorded = false;
    public long codingInputMs = -1L;
    public long codingSendMs = -1L;
    public int codingSeq = 0;

    public void resetAll() {
        instantReady = false;
        instantIdle = true;
        instantPage = 0;
        resetPi();
        handoffDone = false;
        pendingKind = null;
        pendingAppId = null;
        pendingClickAtUptime = -1L;
    }

    public void resetPi() {
        piDesktopReady = false;
        piLauncherReady = false;
        piStateHash = "";
        piPage = 0;
        piFirstReadyAtUptime = -1L;
        pageAlignRequested = false;
        pageAlignRequestedAtUptime = -1L;
    }

    public void onInstantReady(int page) {
        instantReady = true;
        instantPage = Math.max(0, page);
    }

    public void onInstantProbe(boolean ready, boolean idle, int page) {
        if (ready) instantReady = true;
        instantIdle = idle;
        instantPage = Math.max(0, page);
    }

    public boolean piHomeReady(String localFingerprint, long nowUptime) {
        if (!piDesktopReady || !piLauncherReady) return false;
        if (localFingerprint != null && localFingerprint.equals(piStateHash)) return true;
        return graceElapsed(nowUptime);
    }

    public boolean graceElapsed(long nowUptime) {
        return piFirstReadyAtUptime >= 0
                && nowUptime - piFirstReadyAtUptime >= GRACE_MS;
    }

    /**
     * Applies a Pi probe. Returns true only the first time the Pi real Home
     * becomes "truly ready" (desktop+launcher rendered and state matched or
     * grace elapsed), so callers can record piHomeMs once.
     */
    public boolean observePi(long nowUptime, boolean desktopReady, boolean launcherReady,
                             String hash, int page, String localFingerprint) {
        piDesktopReady = desktopReady;
        piLauncherReady = launcherReady;
        piStateHash = hash == null ? "" : hash;
        piPage = Math.max(0, page);
        if (desktopReady && launcherReady && piFirstReadyAtUptime < 0) {
            piFirstReadyAtUptime = nowUptime;
        }
        if (!desktopReady || !launcherReady) {
            piFirstReadyAtUptime = -1L;
            return false;
        }
        boolean ready = piHomeReady(localFingerprint, nowUptime);
        if (ready && !piHomeReported) {
            piHomeReported = true;
            return true;
        }
        return false;
    }

    /** Latched after the first true piHomeReady observation. */
    public boolean piHomeReported = false;

    public boolean pageAligned(long nowUptime) {
        if (piPage == instantPage) return true;
        if (pageAlignRequested && pageAlignRequestedAtUptime >= 0
                && nowUptime - pageAlignRequestedAtUptime >= PAGE_ALIGN_WAIT_MS) {
            return true;
        }
        return false;
    }

    public boolean needsPageAlign(long nowUptime, String localFingerprint) {
        if (handoffDone || !instantReady || !piHomeReady(localFingerprint, nowUptime)) return false;
        if (piPage == instantPage) return false;
        if (pageAlignRequested && nowUptime - pageAlignRequestedAtUptime < PAGE_ALIGN_WAIT_MS) return false;
        return true;
    }

    public void markPageAlign(long nowUptime) {
        pageAlignRequested = true;
        pageAlignRequestedAtUptime = nowUptime;
    }

    public boolean canAutoHandoff(long nowUptime, String localFingerprint) {
        return instantReady && piHomeReady(localFingerprint, nowUptime) && !handoffDone
                && pendingKind == null && instantIdle && pageAligned(nowUptime);
    }

    public boolean canActionHandoff(long nowUptime, String localFingerprint) {
        return instantReady && piHomeReady(localFingerprint, nowUptime) && !handoffDone
                && pendingKind != null && pageAligned(nowUptime);
    }

    public boolean shouldHandoff(long nowUptime, String localFingerprint) {
        return canAutoHandoff(nowUptime, localFingerprint) || canActionHandoff(nowUptime, localFingerprint);
    }

    public void requestOpen(String kind, String appId, long clickAtUptime) {
        pendingKind = "coding".equals(kind) ? "coding" : "app";
        pendingAppId = appId;
        pendingClickAtUptime = clickAtUptime;
        pageAlignRequested = false;
        if ("coding".equals(kind)) {
            codingWaiting = true;
            codingClickAtUptime = clickAtUptime;
            codingInputRecorded = false;
            codingSendRecorded = false;
            codingInputMs = -1L;
            codingSendMs = -1L;
            codingSeq++;
        }
    }

    public boolean cancelPending() {
        if (pendingKind == null) return false;
        pendingKind = null;
        pendingAppId = null;
        pendingClickAtUptime = -1L;
        codingWaiting = false;
        return true;
    }

    /** Called at handoff: returns {kind, appId} that must be executed on the Pi page, and clears the request. */
    public String[] takePendingAction() {
        if (pendingKind == null) return null;
        String[] out = new String[]{pendingKind, pendingAppId};
        pendingKind = null;
        pendingAppId = null;
        return out;
    }

    public long recordCodingInput(long nowUptime) {
        if (!codingWaiting || codingInputRecorded || codingClickAtUptime < 0) return -1L;
        long ms = Math.max(0L, nowUptime - codingClickAtUptime);
        codingInputRecorded = true;
        codingInputMs = ms;
        return ms;
    }

    public long recordCodingSend(long nowUptime) {
        if (!codingWaiting || codingSendRecorded || codingClickAtUptime < 0) return -1L;
        long ms = Math.max(0L, nowUptime - codingClickAtUptime);
        codingSendRecorded = true;
        codingSendMs = ms;
        return ms;
    }

    public boolean codingProbeDone() {
        return !codingWaiting || (codingInputRecorded && codingSendRecorded);
    }

    public void markHandoffDone() {
        handoffDone = true;
    }
}
