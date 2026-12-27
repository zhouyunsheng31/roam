package app.roam.pocket;

/**
 * Pure placement logic for the non-blocking public-build consent prompt:
 * chooses the larger empty wallpaper band between the clock/settings header
 * and the app grid, or between the app grid and the page dots/Dock so the
 * prompt never covers app icons or the Dock. All values are CSS px (== dp in
 * the WebView viewport).
 */
public final class MetricsPromptPosition {
    public static final int MIN_VISIBLE_HEIGHT = 30;
    public static final int NORMAL_HEIGHT = 104;
    public static final int COMPACT_HEIGHT = 36;
    public static final int COMPACT_THRESHOLD = 64;
    public static final int EDGE_GAP = 6;

    public static final class Placement {
        public final boolean visible;
        public final int top;
        public final int height;
        public final boolean compact;
        public final int widthLimit;

        Placement(boolean visible, int top, int height, boolean compact, int widthLimit) {
            this.visible = visible;
            this.top = top;
            this.height = height;
            this.compact = compact;
            this.widthLimit = widthLimit;
        }
    }

    private MetricsPromptPosition() {}

    public static Placement place(int viewportW, int viewportH, int safeTop, int safeBottom,
                                  int headerBottom, int lookBottom, int gridTop, int gridBottom,
                                  int dotsTop, int dockTop) {
        int widthLimit = Math.max(0, viewportW - 24);
        if (viewportW < 160 || viewportH < 200 || gridTop <= 0 || gridBottom <= gridTop || dockTop <= gridBottom) {
            return new Placement(false, 0, 0, true, widthLimit);
        }
        int headerEnd = Math.max(headerBottom, lookBottom) + EDGE_GAP;
        int gridStart = gridTop - EDGE_GAP;
        int belowGridStart = gridBottom + EDGE_GAP;
        int bottomReserved = dockTop - EDGE_GAP;
        if (dotsTop > gridBottom && dotsTop < dockTop) {
            bottomReserved = Math.min(bottomReserved, dotsTop - EDGE_GAP);
        }
        // Never enter the safe areas.
        headerEnd = Math.max(headerEnd, safeTop + EDGE_GAP);
        bottomReserved = Math.min(bottomReserved, viewportH - safeBottom - EDGE_GAP);

        int gap1 = gridStart - headerEnd;              // between header and app grid
        int gap2 = bottomReserved - belowGridStart;    // between app grid and dots/Dock
        boolean useLower = gap2 >= gap1;
        int bandTop = useLower ? belowGridStart : headerEnd;
        int bandBottom = useLower ? bottomReserved : gridStart;
        int avail = bandBottom - bandTop;
        if (avail < MIN_VISIBLE_HEIGHT) {
            return new Placement(false, 0, 0, true, widthLimit);
        }
        boolean compact = avail < COMPACT_THRESHOLD;
        int desired = compact ? COMPACT_HEIGHT : NORMAL_HEIGHT;
        int height = Math.min(desired, avail);
        int top = bandTop + Math.max(0, (avail - height) / 2);
        return new Placement(true, top, height, compact, widthLimit);
    }
}
