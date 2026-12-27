package app.roam.pocket;

/**
 * Pure-Java recovery policy for MainActivity's instant desktop + Pi Home shell.
 *
 * 0.2.4 fixes startup dead ends without faking readiness or resetting data:
 *  - The 3.5s instantReady timer is only a diagnostic timeout. A missing/late
 *    instantReady signal must never destroy the local desktop or fall back to the
 *    old full-screen loading page; late instantReady is still accepted.
 *  - A slow (but not failed) Pi page load / Home render is never interrupted by a
 *    timer. The local desktop stays usable, one non-blocking manual-retry hint is
 *    offered after the soft threshold, and late readiness is still accepted.
 *  - A handed-off Pi app (coding / settings / other app) is never auto-reloaded
 *    or fallen back merely because it is slow or its Home markers are gone. Only
 *    a real page error or renderer crash triggers recovery there.
 *  - Real Pi page errors / renderer crashes recover with bounded reload backoff
 *    (at most PI_MAX_AUTO_RELOADS automatic attempts), then one failure notice.
 *    Handoff state is never allowed to leave a blank screen, and no persistent
 *    desktop data is touched.
 *
 * No Android imports so host JVM tests cover the exact decision logic.
 */
public final class LaunchRecovery {
    public static final long INSTANT_READY_TIMEOUT_MS = 3500L;
    public static final long PI_RECOVERY_TICK_MS = 500L;
    /**
     * Soft slow threshold: offer one manual retry hint. Never auto-reloads or
     * counts as a failure; a 14s+ successful navigation must complete normally.
     */
    public static final long PI_PAGE_LOAD_STALL_MS = 8000L;
    /** Pi page loaded but real Home ready markers still absent: same soft hint only. */
    public static final long PI_HOME_STALL_MS = 8000L;
    public static final long PI_RETRY_DELAY_MS = 1200L;
    public static final int PI_MAX_AUTO_RELOADS = 2;

    public enum Action {
        NONE,
        FALLBACK_TO_INSTANT,
        RELOAD_PI_PAGE,
        RECREATE_AND_RELOAD,
        REPORT_PI_FAILURE,
        /** Non-destructive: keep waiting, keep desktop usable, show one manual retry prompt. */
        SHOW_RETRY_HINT
    }

    public static final class Decision {
        public final Action action;

        Decision(Action action) {
            this.action = action == null ? Action.NONE : action;
        }
    }

    private static final Decision NO_ACTION = new Decision(Action.NONE);

    // ---- instant desktop readiness timeout ----
    private boolean instantReady = false;
    private boolean instantTimedOut = false;
    private boolean instantHardFailed = false;

    // ---- Pi page load / Home readiness watchdog ----
    private long piLoadStartedAt = -1L;
    private long piPageReadyAt = -1L;
    private long piFailedAt = -1L;
    private long piNextRetryAt = -1L;
    private int piAutoReloads = 0;
    private boolean piFailureReported = false;
    private boolean piViewRecreateNeeded = false;
    private boolean piHomeWasReady = false;
    private boolean piRetryHintShown = false;

    // ------------------------------------------------------------------ instant

    /**
     * The 3.5s ready-signal timer fired. Returns true only the first time.
     * Deliberately does not mark readiness or failure: the desktop stays usable
     * and a late instantReady can still complete the normal ready transition.
     */
    public boolean onInstantTimeout(long now) {
        if (instantHardFailed || instantReady || instantTimedOut) return false;
        instantTimedOut = true;
        return true;
    }

    /** Fresh instant page load: previous ready/timeout state must not carry over. */
    public void onInstantReload(long now) {
        instantReady = false;
        instantTimedOut = false;
        instantHardFailed = false;
    }

    /** Accept instantReady at any time; returns true if it arrived after the timeout. */
    public boolean onInstantReady(long now) {
        if (instantHardFailed) return false;
        boolean late = instantTimedOut;
        instantReady = true;
        instantTimedOut = false;
        return late;
    }

    /** Only real unrecoverable instant page failures (load error / renderer crash) call this. */
    public void onInstantHardFailure() {
        instantHardFailed = true;
        instantReady = false;
        instantTimedOut = false;
    }

    public boolean isInstantReady() { return instantReady; }
    public boolean isInstantTimedOut() { return instantTimedOut; }
    public boolean isInstantHardFailed() { return instantHardFailed; }
    /** While the bundled page is alive it stays visible/operable even before instantReady. */
    public boolean isDesktopOperable() { return !instantHardFailed; }

    // -------------------------------------------------------------- Pi page

    public void resetPiForNewRuntime(long now) {
        piLoadStartedAt = -1L;
        piPageReadyAt = -1L;
        piFailedAt = -1L;
        piNextRetryAt = -1L;
        piAutoReloads = 0;
        piFailureReported = false;
        piViewRecreateNeeded = false;
        piHomeWasReady = false;
        piRetryHintShown = false;
    }

    /** Manual retry resets the auto-reload budget and schedules an immediate page reload. */
    public void resetPiForManualRetry(long now) {
        piAutoReloads = 0;
        piFailureReported = false;
        piViewRecreateNeeded = false;
        piRetryHintShown = false;
        piFailedAt = -1L;
        piNextRetryAt = now;
    }

    public void onPiLoadStarted(long now) {
        piLoadStartedAt = now;
        piPageReadyAt = -1L;
        piFailedAt = -1L;
        piNextRetryAt = -1L;
        piViewRecreateNeeded = false;
        piHomeWasReady = false;
        piRetryHintShown = false;
    }

    public void onPiPageLoaded(long now) {
        piPageReadyAt = now;
        piFailedAt = -1L;
        piNextRetryAt = -1L;
    }

    public boolean onPiHomeObserved(long now, boolean observed) {
        if (observed) {
            boolean wasReady = piHomeWasReady;
            piHomeWasReady = true;
            piRetryHintShown = false;
            piViewRecreateNeeded = false;
            piAutoReloads = 0;
            piFailureReported = false;
            piFailedAt = -1L;
            piNextRetryAt = -1L;
            if (!wasReady) piPageReadyAt = now;
            return true;
        }
        if (piHomeWasReady) {
            // It regressed after previously being ready: give a fresh stall window
            // and allow a fresh non-blocking hint after that window.
            piPageReadyAt = now;
            piRetryHintShown = false;
        }
        piHomeWasReady = false;
        return false;
    }

    public void onPiPageFailed(long now) {
        piLoadStartedAt = -1L;
        piPageReadyAt = -1L;
        piHomeWasReady = false;
        piRetryHintShown = false;
        piFailedAt = now;
        piNextRetryAt = now + retryDelay(piAutoReloads);
    }

    public void onPiRendererGone(long now) {
        piViewRecreateNeeded = true;
        onPiPageFailed(now);
    }

    public boolean isPiViewRecreateNeeded() { return piViewRecreateNeeded; }
    public int getPiAutoReloads() { return piAutoReloads; }
    public long getPiNextRetryAt() { return piNextRetryAt; }
    public boolean isPiFailureReported() { return piFailureReported; }
    public boolean isRetryHintShown() { return piRetryHintShown; }
    /** True while a real error/crash recovery (not a slow-load hint) is pending. */
    public boolean hasUnresolvedPiFailure() { return piFailedAt >= 0 || piViewRecreateNeeded; }

    private static long retryDelay(int completedReloads) {
        int shift = Math.max(0, Math.min(3, completedReloads));
        return PI_RETRY_DELAY_MS * (1L << shift);
    }

    private boolean canAutoReload() {
        return piAutoReloads < PI_MAX_AUTO_RELOADS;
    }

    private Decision reportFailure() {
        if (piFailureReported) return NO_ACTION;
        piFailureReported = true;
        return new Decision(Action.REPORT_PI_FAILURE);
    }

    /**
     * Evaluate the Pi Home page recovery state. Pure inputs mirror MainActivity's
     * real flags; the returned action never fabricates readiness or edits data.
     */
    public Decision evaluatePi(long now, boolean runtimeReady, boolean instantAvailable,
                               boolean handoffDone, boolean webViewPresent,
                               boolean webLoaded, boolean webPageReady,
                               boolean pageFailed, boolean piHomeObserved) {
        if (!runtimeReady || !instantAvailable) return NO_ACTION;

        if (handoffDone) {
            // Once the real Pi page has taken over (coding / settings / any app),
            // missing Home markers or a slow document are normal navigation; never
            // timer-reload or fall back to the local desktop on those alone.
            boolean realProblem = !webViewPresent || pageFailed
                    || piViewRecreateNeeded || piFailedAt >= 0;
            return realProblem ? new Decision(Action.FALLBACK_TO_INSTANT) : NO_ACTION;
        }

        // Real renderer crash / missing view: recreate with bounded backoff.
        if (!webViewPresent || piViewRecreateNeeded) {
            if (piFailedAt >= 0 && now < piNextRetryAt) return NO_ACTION;
            if (canAutoReload()) {
                piAutoReloads++;
                return new Decision(Action.RECREATE_AND_RELOAD);
            }
            return reportFailure();
        }

        // Real load error (HTTP/network/main-frame failure): bounded reload backoff.
        if (pageFailed || piFailedAt >= 0) {
            if (piFailedAt >= 0 && now < piNextRetryAt) return NO_ACTION;
            if (canAutoReload()) {
                piAutoReloads++;
                return new Decision(Action.RELOAD_PI_PAGE);
            }
            return reportFailure();
        }

        // Slow but not failed: never timer-reload, never mark failed, keep waiting
        // for late readiness; offer one non-blocking manual retry hint.
        if (!webLoaded) return NO_ACTION;
        if (!webPageReady) {
            if (!piRetryHintShown && piLoadStartedAt >= 0
                    && now - piLoadStartedAt >= PI_PAGE_LOAD_STALL_MS) {
                piRetryHintShown = true;
                return new Decision(Action.SHOW_RETRY_HINT);
            }
            return NO_ACTION;
        }

        if (!piHomeObserved) {
            if (!piRetryHintShown && piPageReadyAt >= 0
                    && now - piPageReadyAt >= PI_HOME_STALL_MS) {
                piRetryHintShown = true;
                return new Decision(Action.SHOW_RETRY_HINT);
            }
        }
        return NO_ACTION;
    }
}
