package app.roam.pocket;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebHistoryItem;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Roam Pocket main activity (0.2.1).
 *
 * A branded, quiet loading screen replaces the old technical status console on
 * the normal path: animated liquid progress + real stage feedback, then the
 * Pi Roam page itself. Only failures show a native recovery view, which keeps
 * the copyable diagnostics report and a retry action.
 *
 * The WebView bridge is only injected for the trusted localhost origin and
 * only replies to the main frame; it exposes sanitized status and the launcher
 * icon choice, never the owner sign-in URL, tokens or logs.
 */
public class MainActivity extends Activity {
    private static final String PREFS = "roam_pocket";
    private static final String PREF_ICON = "icon";
    private static final String PREF_SIGNED_IN = "signed_in_once";
    private static final String DEFAULT_ICON = "roam";
    private static final String[] ICON_NAMES = {"roam", "orange", "blue"};
    private static final String[] ICON_ALIASES = {
            "app.roam.pocket.LauncherRoam",
            "app.roam.pocket.LauncherOrange",
            "app.roam.pocket.LauncherBlue"
    };
    private static final String BRIDGE_OBJECT = "__RoamBridge";
    private static final int REQ_FILE_CHOOSER = 4201;
    private static final int COLOR_SURFACE = Color.parseColor("#F5F4EC");
    private static final int COLOR_ACCENT = Color.parseColor("#123A2C");
    private static final int COLOR_MUTED = Color.parseColor("#5B6B63");
    private static final int COLOR_SOFT = Color.parseColor("#DCE5E0");
    private static final int COLOR_ERROR = Color.parseColor("#9B2C2C");

    private PocketRuntime runtime;
    private Handler main;
    private SharedPreferences prefs;
    private FrameLayout root;
    private FrameLayout loadingLayer;
    private LinearLayout loadingBox;
    private RoamLiquidProgressView liquidProgress;
    private TextView loadingStageText;
    private LinearLayout loadingActions;
    private int pageLoadSeq;
    private static final String[] PAGE_STAGES = {
            "web-empty", "home-rendered", "coding-rendered", "sign-in", "page-content"
    };
    private FrameLayout failureLayer;
    private TextView failureTitle;
    private TextView failureDetail;
    private TextView failureHint;
    private TextView failureCode;
    private Button failureRetryButton;
    private Button failureCopyButton;

    private WebView webView;
    private int webViewPort = 0;
    private boolean webShown = false;
    private boolean webPageReady = false;
    private boolean webLoaded = false;
    private boolean pageSignedOutSeen = false;
    private boolean pageFailed = false;
    private long loadedForStart = 0;
    private long ownerLinkTriedStartedAt = -1;
    private String lastWebError = null;
    private int renderFailureCount = 0;
    private ValueCallback<Uri[]> fileChooserCallback = null;
    private boolean backInFlight = false;
    private boolean desktopInteractiveReported = false;
    private int interactiveProbeSeq = 0;
    private boolean resumedOnce = false;

    private int codingProbeSeq;
    private long metricOriginUptime = 0L;
    private boolean hotResumeStart = false;
    // ---- Startup metrics (anonymous opt-in; default unset, zero network) ----
    private static final String STARTUP_METRICS_ENDPOINT = "https://154.219.117.27:18796/v1/startup-metrics";
    private StartupMetricsClient metricsClient;
    private boolean piHomeMetricRecorded = false;
    private boolean startupMetricRecorded = false;
    private long measurePiHomeMs = -1L;
    private boolean codingInputPending = false;
    private boolean codingSendPending = false;
    private long codingClickAtUptime = -1L;
    private boolean buildChannelPublic = false;
    private View metricsPromptView = null;

    // Plugin-registered local Web apps (no bridge, own origin only) and edge-to-edge state.
    private LocalWebRegistry localWebRegistry;
    private LocalWebAppView localWebApp;
    private int insetSafeLeft = 0;
    private int insetSafeTop = 0;
    private int insetSafeRight = 0;
    private int insetSafeBottom = 0;
    private int insetImeBottom = 0;
    private boolean legacyKeyboardVisible = false;
    private int legacyOverlayImePx = 0;
    private String safeAreaTopCss = "0px";
    private String safeAreaBottomCss = "0px";
    private String safeAreaLeftCss = "0px";
    private String safeAreaRightCss = "0px";
    private boolean piStatusBarsDark = false;
    private boolean piNavBarsDark = false;
    private final ViewTreeObserver.OnGlobalLayoutListener imeLayoutListener =
            this::handleLegacyImeLayout;

    private final PocketRuntime.Listener runtimeListener = snapshot ->
            main.post(() -> applyStatus(snapshot));

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        main = new Handler(Looper.getMainLooper());
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        localWebRegistry = LocalWebRegistry.forAndroidFilesDir(getFilesDir());
        runtime = PocketRuntime.get(this);
        runtime.startupLog.record("activity-create");
        StatusSnapshot initialStatus = runtime.getStatus();
        boolean hotReadyOnCreate = initialStatus != null
                && initialStatus.phase == StatusSnapshot.Phase.READY
                && initialStatus.processAlive;
        if (hotReadyOnCreate) runtime.beginHotResume();
        hotResumeStart = hotReadyOnCreate;
        metricOriginUptime = hotReadyOnCreate ? SystemClock.uptimeMillis() : processStartUptime();
        // Service callbacks run on this same main thread, after onCreate. Queue
        // preflight on the runtime executor now, overlapping Chromium startup.
        startRuntimeService();
        if (initialStatus.phase == StatusSnapshot.Phase.BOOTING) runtime.start();
        File filesDir = getFilesDir();
        buildChannelPublic = "public".equals(loadBuildChannel());
        try {
            String vn = "0.2.4";
            int vc = 7;
            try {
                android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                if (pi.versionName != null && !pi.versionName.isEmpty()) vn = pi.versionName;
                vc = pi.versionCode;
            } catch (Throwable ignored) {}
            metricsClient = new StartupMetricsClient(new File(filesDir, "startup-metrics"),
                    STARTUP_METRICS_ENDPOINT, vn, vc);
            if (metricsClient.isConsentGranted()) metricsClient.flushAsync();
        } catch (Throwable ignored) {}
        configureWindow();
        setContentView(buildUi());
        installWindowInsets();
        applyIcon(prefs.getString(PREF_ICON, DEFAULT_ICON), false);
        runtime.addListener(runtimeListener);
        applyStatus(runtime.getStatus());
        applyCurrentSystemBars();
    }

    private String loadBuildChannel() {
        try {
            byte[] raw = readAssetBytes("build-meta.json");
            Map<String, Object> m = MiniJson.parseObject(new String(raw, StandardCharsets.UTF_8));
            String c = MiniJson.asString(m.get("channel"));
            return c == null ? "internal" : c;
        } catch (Throwable ignored) {
            return "internal";
        }
    }

    private Runnable metricsPromptRetry = null;
    private int metricsPromptSeq = 0;
    private boolean promptShowing = false;
    private void cancelMetricsPromptRetry() {
        if (metricsPromptRetry != null) {
            try { main.removeCallbacks(metricsPromptRetry); } catch (Throwable ignored) {}
            metricsPromptRetry = null;
        }
    }

    private void removeMetricsPromptView() {
        if (metricsPromptView != null) {
            try { root.removeView(metricsPromptView); } catch (Throwable ignored) {}
            metricsPromptView = null;
        }
        if (promptShowing) {
            promptShowing = false;
            if (webView != null) {
                try { webView.evaluateJavascript(PiScripts.promptYieldOffJs(), null); } catch (Throwable ignored) {}
            }
        }
    }

    /** Hide the prompt without deciding consent (yield for a gesture or app switch). */
    private void hideMetricsPrompt() {
        removeMetricsPromptView();
    }

    /** Hide and stop any scheduled re-show (local app, decision, destroy). */
    private void dismissMetricsPromptAndCancel() {
        metricsPromptSeq++;
        cancelMetricsPromptRetry();
        removeMetricsPromptView();
    }

    private void scheduleMetricsPromptRetry(long delayMs) {
        if (!buildChannelPublic || metricsClient == null || !metricsClient.needsConsentPrompt()) return;
        cancelMetricsPromptRetry();
        final int seq = metricsPromptSeq;
        metricsPromptRetry = () -> {
            metricsPromptRetry = null;
            if (seq != metricsPromptSeq) return;
            maybeShowMetricsConsentPrompt();
        };
        main.postDelayed(metricsPromptRetry, Math.max(0L, delayMs));
    }

    /** JS pointerdown asks the prompt to yield while the person interacts with the desktop. */
    private void onPromptYield() {
        if (metricsPromptView == null) return;
        hideMetricsPrompt();
        scheduleMetricsPromptRetry(4500L);
    }

    private static double numOf(Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        return 0.0;
    }

    private static double[] rectOf(Object v) {
        java.util.List<Object> list = MiniJson.asArray(v);
        if (list == null || list.size() < 4) return null;
        return new double[]{numOf(list.get(0)), numOf(list.get(1)), numOf(list.get(2)), numOf(list.get(3))};
    }

    /**
     * Public builds only: non-blocking first-run consent card shown only after
     * Pi Home is ready, placed in an empty wallpaper band that does
     * not cover app icons or the Dock. Internal builds stay unset/off; once a
     * choice was made in settings (or here) it never shows again.
     */
    private void maybeShowMetricsConsentPrompt() {
        if (!buildChannelPublic || metricsClient == null || root == null) return;
        if (metricsPromptView != null || !metricsClient.needsConsentPrompt()) return;
        if (!webShown || webView == null || localWebApp != null) return;
        if (root.getWidth() <= 0) { scheduleMetricsPromptRetry(250L); return; }
        final int seq = ++metricsPromptSeq;
        try {
            webView.evaluateJavascript(PiScripts.promptRectsJs(), value -> main.post(() -> {
                if (seq != metricsPromptSeq) return;
                if (!buildChannelPublic || metricsClient == null || !metricsClient.needsConsentPrompt()) return;
                if (!webShown || webView == null || localWebApp != null) return;
                Map<String, Object> m = null;
                Object parsed = parseInnerJson(value);
                if (parsed instanceof Map) {
                    try { m = MiniJson.asObject(parsed); } catch (Throwable ignored) {}
                }
                if (m == null) return;
                double[] head = rectOf(m.get("head"));
                double[] look = rectOf(m.get("look"));
                double[] grid = rectOf(m.get("grid"));
                double[] dots = rectOf(m.get("dots"));
                double[] dock = rectOf(m.get("dock"));
                if (grid == null || dock == null) return;
                int vw = (int) Math.round(numOf(m.get("w")));
                int vh = (int) Math.round(numOf(m.get("h")));
                int headerBottom = head == null ? 0 : (int) Math.round(head[1]);
                int lookBottom = look == null ? 0 : (int) Math.round(look[1]);
                int safeTopCss = Math.max(0, Math.round(insetSafeTop / Math.max(0.01f, getResources().getDisplayMetrics().density)));
                int safeBottomCss = Math.max(0, Math.round(insetSafeBottom / Math.max(0.01f, getResources().getDisplayMetrics().density)));
                MetricsPromptPosition.Placement p = MetricsPromptPosition.place(
                        vw, vh, safeTopCss, safeBottomCss,
                        headerBottom, lookBottom,
                        (int) Math.round(grid[0]), (int) Math.round(grid[1]),
                        dots == null ? -1 : (int) Math.round(dots[0]),
                        (int) Math.round(dock[0]));
                if (!p.visible) return;
                showMetricsPromptCard(p, seq);
            }));
        } catch (Throwable ignored) {}
    }

    private void showMetricsPromptCard(MetricsPromptPosition.Placement p, int seq) {
        try {
            if (metricsPromptView != null || seq != metricsPromptSeq) return;
            final LinearLayout card = new LinearLayout(this);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.WHITE);
            bg.setCornerRadius(dp(p.compact ? 14 : 18));
            bg.setStroke(dp(1), Color.parseColor("#E3E5E1"));
            card.setBackground(bg);
            card.setClickable(false);
            card.setFocusable(false);

            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(Gravity.CENTER_VERTICAL);

            Button no = new Button(this);
            no.setText("暂不");
            no.setAllCaps(false);
            no.setTextColor(COLOR_MUTED);
            no.setBackgroundColor(Color.TRANSPARENT);
            no.setPadding(0, 0, 0, 0);
            no.setOnClickListener(v -> resolveMetricsConsent(false));

            Button yes = new Button(this);
            yes.setText("同意");
            yes.setAllCaps(false);
            yes.setTextColor(Color.WHITE);
            GradientDrawable ybg = new GradientDrawable();
            ybg.setColor(COLOR_ACCENT);
            ybg.setCornerRadius(dp(11));
            yes.setBackground(ybg);
            yes.setPadding(0, 0, 0, 0);
            yes.setOnClickListener(v -> resolveMetricsConsent(true));

            if (p.compact) {
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(dp(10), dp(3), dp(5), dp(3));
                TextView msg = new TextView(this);
                msg.setText("匿名启动耗时（仅版本/耗时/结果，不含内容/标识，可在设置关闭）");
                msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                msg.setTextColor(COLOR_ACCENT);
                msg.setMaxLines(2);
                msg.setLineSpacing(0f, 0.95f);
                LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                card.addView(msg, msgLp);
                no.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                yes.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                btnRow.addView(no, new LinearLayout.LayoutParams(dp(46), dp(30)));
                LinearLayout.LayoutParams yesLp = new LinearLayout.LayoutParams(dp(52), dp(30));
                yesLp.leftMargin = dp(2);
                btnRow.addView(yes, yesLp);
                card.addView(btnRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)));
            } else {
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(dp(14), dp(8), dp(14), dp(6));
                TextView title = new TextView(this);
                title.setText("允许自动上传匿名启动耗时？");
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                title.setTextColor(COLOR_ACCENT);
                title.setTypeface(Typeface.DEFAULT_BOLD);
                card.addView(title, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                TextView msg = new TextView(this);
                msg.setText("仅上传 Roam 版本、启动类型、各阶段耗时与结果；不含聊天、文件、密钥或设备标识。同意后自动上传，可随时在设置中关闭并清空待上传记录。");
                msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                msg.setTextColor(COLOR_MUTED);
                msg.setLineSpacing(dp(1), 1f);
                msg.setMaxLines(3);
                LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                msgLp.topMargin = dp(2);
                card.addView(msg, msgLp);
                btnRow.setGravity(Gravity.END);
                no.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                yes.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                btnRow.addView(no, new LinearLayout.LayoutParams(dp(56), dp(30)));
                LinearLayout.LayoutParams yesLp = new LinearLayout.LayoutParams(dp(64), dp(30));
                yesLp.leftMargin = dp(6);
                btnRow.addView(yes, yesLp);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(30));
                rowLp.topMargin = dp(2);
                card.addView(btnRow, rowLp);
            }

            float density = getResources().getDisplayMetrics().density;
            if (density <= 0f) density = 1f;
            int rootW = root.getWidth();
            int widthPx = Math.min(rootW - dp(12), dp(p.widthLimit));
            int leftMargin = Math.max(0, (rootW - widthPx) / 2);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(widthPx, dp(p.height));
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.leftMargin = leftMargin;
            lp.topMargin = dp(p.top);
            card.setLayoutParams(lp);
            // No elevation/shadow: flat modern card.
            root.addView(card, lp);
            card.bringToFront();
            metricsPromptView = card;
            promptShowing = true;
            try { webView.evaluateJavascript(PiScripts.promptYieldOnJs(), null); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    private void resolveMetricsConsent(boolean enabled) {
        try { if (metricsClient != null) metricsClient.setConsent(enabled); } catch (Throwable ignored) {}
        dismissMetricsPromptAndCancel();
    }

    private long nowUptime() {
        return SystemClock.uptimeMillis();
    }

    private long processStartUptime() {
        try { return android.os.Process.getStartUptimeMillis(); }
        catch (Throwable ignored) { return SystemClock.uptimeMillis(); }
    }

    private long metricSinceOrigin() {
        long d = nowUptime() - metricOriginUptime;
        return d < 0 ? 0L : d;
    }

    private void configureWindow() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 28) {
            try { window.setNavigationBarDividerColor(Color.TRANSPARENT); } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                window.setStatusBarContrastEnforced(false);
                window.setNavigationBarContrastEnforced(false);
            } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try { Api30Edge.setDecorFitsSystemWindows(getWindow()); } catch (Throwable ignored) {}
        } else {
            View decor = window.getDecorView();
            if (decor != null) {
                decor.setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
        }
    }

    private void installWindowInsets() {
        if (root == null) return;
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            applyWindowInsets(insets);
            // The shell applies all real insets itself; do not let child
            // views (WebView/overlays) apply them a second time.
            if (Build.VERSION.SDK_INT >= 30) return Api30Edge.consumed();
            return insets.consumeSystemWindowInsets();
        });
        if (Build.VERSION.SDK_INT < 30) {
            try {
                root.getViewTreeObserver().addOnGlobalLayoutListener(imeLayoutListener);
            } catch (Throwable ignored) {}
        }
        root.requestApplyInsets();
    }

    private void applyWindowInsets(WindowInsets insets) {
        if (root == null || insets == null) return;
        int left;
        int top;
        int right;
        int bottom;
        int ime = 0;
        if (Build.VERSION.SDK_INT >= 30) {
            int[] values = Api30Edge.readInsets(insets);
            left = values[0];
            top = values[1];
            right = values[2];
            bottom = values[3];
            ime = values[4];
        } else {
            left = insets.getSystemWindowInsetLeft();
            top = insets.getSystemWindowInsetTop();
            right = insets.getSystemWindowInsetRight();
            bottom = Math.max(0, insets.getStableInsetBottom());
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    int[] cutout = Api28Cutout.readSafeInsets(insets);
                    if (cutout != null) {
                        left = Math.max(left, cutout[0]);
                        top = Math.max(top, cutout[1]);
                        right = Math.max(right, cutout[2]);
                        bottom = Math.max(bottom, cutout[3]);
                    }
                } catch (Throwable ignored) {}
            }
            ime = legacyKeyboardVisible ? legacyOverlayImePx : 0;
        }
        insetSafeLeft = Math.max(0, left);
        insetSafeTop = Math.max(0, top);
        insetSafeRight = Math.max(0, right);
        insetSafeBottom = Math.max(0, bottom);
        insetImeBottom = Math.max(0, ime);
        updateInsetsForViews();
    }

    private void handleLegacyImeLayout() {
        if (Build.VERSION.SDK_INT >= 30 || root == null) return;
        try {
            Rect visible = new Rect();
            root.getWindowVisibleDisplayFrame(visible);
            int screenHeight = getResources().getDisplayMetrics().heightPixels;
            int rootHeight = root.getRootView().getHeight();
            int visibleDiff = Math.max(0, rootHeight - visible.bottom);
            int screenDiff = Math.max(0, screenHeight - root.getHeight());
            int threshold = Math.max(120, (int) (screenHeight * 0.15f));
            int heightDiff = Math.max(visibleDiff, screenDiff);
            boolean keyboardVisible = heightDiff > threshold;
            boolean windowResized = screenDiff > threshold;
            int overlay = 0;
            if (keyboardVisible && !windowResized) {
                overlay = Math.max(0, visibleDiff - insetSafeBottom);
            }
            if (keyboardVisible != legacyKeyboardVisible || overlay != legacyOverlayImePx) {
                legacyKeyboardVisible = keyboardVisible;
                legacyOverlayImePx = overlay;
                updateInsetsForViews();
            }
        } catch (Throwable ignored) {}
    }

    private void updateInsetsForViews() {
        if (root == null) return;
        boolean imeVisible;
        int rootBottomPadding;
        if (Build.VERSION.SDK_INT >= 30) {
            imeVisible = insetImeBottom > 0;
            rootBottomPadding = insetImeBottom;
        } else {
            imeVisible = legacyKeyboardVisible;
            rootBottomPadding = legacyOverlayImePx;
        }
        int childBottom = imeVisible ? 0 : insetSafeBottom;
        String nextTop = pxToCss(insetSafeTop);
        String nextBottom = pxToCss(imeVisible ? 0 : insetSafeBottom);
        String nextLeft = pxToCss(insetSafeLeft);
        String nextRight = pxToCss(insetSafeRight);
        boolean cssChanged = !safeAreaTopCss.equals(nextTop)
                || !safeAreaBottomCss.equals(nextBottom)
                || !safeAreaLeftCss.equals(nextLeft)
                || !safeAreaRightCss.equals(nextRight);
        safeAreaTopCss = nextTop;
        safeAreaBottomCss = nextBottom;
        safeAreaLeftCss = nextLeft;
        safeAreaRightCss = nextRight;
        int padBottom = Math.max(0, rootBottomPadding);
        if (root.getPaddingBottom() != padBottom) {
            root.setPadding(0, 0, 0, padBottom);
        }
        if (loadingLayer != null) {
            loadingLayer.setPadding(insetSafeLeft, insetSafeTop, insetSafeRight, childBottom);
        }
        if (failureLayer != null) {
            failureLayer.setPadding(insetSafeLeft, insetSafeTop, insetSafeRight, childBottom);
        }
        if (localWebApp != null) {
            localWebApp.setSafeInsets(insetSafeLeft, insetSafeTop, insetSafeRight, childBottom);
        }
        if (cssChanged) applySafeAreaToPage();
    }

    private String pxToCss(int px) {
        if (px <= 0) return "0px";
        float density = getResources().getDisplayMetrics().density;
        if (density <= 0f) density = 1f;
        return String.format(Locale.US, "%.2fpx", px / density);
    }

    private void applySafeAreaToPage() {
        String js = LocalWebScripts.safeAreaJs(
                safeAreaTopCss, safeAreaBottomCss, safeAreaLeftCss, safeAreaRightCss);
        WebView wv = webView;
        if (wv == null) return;
        try {
            String current = wv.getUrl();
            if (current == null) return;
            if (!isPiOrigin(Uri.parse(current))) return;
            wv.evaluateJavascript(js, null);
        } catch (Throwable ignored) {}
    }

    private void applyCurrentSystemBars() {
        boolean overlayVisible = (loadingLayer != null && loadingLayer.getVisibility() == View.VISIBLE)
                || (failureLayer != null && failureLayer.getVisibility() == View.VISIBLE);
        boolean appVisible = localWebApp != null && localWebApp.isShowing();
        boolean statusDarkBackground;
        boolean navDarkBackground;
        if (overlayVisible || appVisible) {
            // Loading/failure pages and the independent app frame use the light surface background.
            statusDarkBackground = false;
            navDarkBackground = false;
        } else {
            statusDarkBackground = piStatusBarsDark;
            navDarkBackground = piNavBarsDark;
        }
        applySystemBarsAppearance(statusDarkBackground, navDarkBackground);
    }

    private void applySystemBarsAppearance(boolean darkStatusBackground, boolean darkNavBackground) {
        Window window = getWindow();
        if (window == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            try { Api30Edge.applyBars(window, darkStatusBackground, darkNavBackground); } catch (Throwable ignored) {}
        } else {
            View decor = window.getDecorView();
            if (decor == null) return;
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (!darkStatusBackground) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (!darkNavBackground) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            decor.setSystemUiVisibility(flags);
        }
    }

    /** API 30+ edge-to-edge helpers, only loaded on those releases. */
    private static final class Api30Edge {
        static void setDecorFitsSystemWindows(Window window) {
            window.setDecorFitsSystemWindows(false);
        }

        static WindowInsets consumed() {
            return WindowInsets.CONSUMED;
        }

        /** {left, top, right, bottom, imeBottom}. */
        static int[] readInsets(WindowInsets insets) {
            android.graphics.Insets sys = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int ime = 0;
            try {
                if (insets.isVisible(WindowInsets.Type.ime())) {
                    ime = Math.max(0, insets.getInsets(WindowInsets.Type.ime()).bottom);
                }
            } catch (Throwable ignored) {}
            return new int[]{sys.left, sys.top, sys.right, sys.bottom, ime};
        }

        static void applyBars(Window window, boolean darkStatusBackground, boolean darkNavBackground) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller == null) return;
            int statusMask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
            int navMask = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            int appearance = (darkStatusBackground ? 0 : statusMask)
                    | (darkNavBackground ? 0 : navMask);
            controller.setSystemBarsAppearance(appearance, statusMask | navMask);
        }
    }

    /** API 28+ display cutout helper, only loaded on those releases. */
    private static final class Api28Cutout {
        static int[] readSafeInsets(WindowInsets insets) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout == null) return null;
            return new int[]{cutout.getSafeInsetLeft(), cutout.getSafeInsetTop(),
                    cutout.getSafeInsetRight(), cutout.getSafeInsetBottom()};
        }
    }

    private byte[] readAssetBytes(String path) throws Exception {
        InputStream in = getAssets().open(path);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(65536);
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) >= 0) out.write(buf, 0, r);
            return out.toByteArray();
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private void onPiCodingClickFromBridge() {
        metricsOnCodingClick(nowUptime());
        probeCoding(++codingProbeSeq);
    }

    // Observe the actual editor for metrics only. Never gate navigation on a probe.
    private void probeCoding(int seq) {
        WebView view = webView;
        if (seq != codingProbeSeq || view == null || !webShown) return;
        if (nowUptime() - codingClickAtUptime >= 30000L) {
            abortCodingMetrics("timeout");
            return;
        }
        view.evaluateJavascript(PiScripts.piProbeJs(), value -> main.post(() -> {
            if (seq != codingProbeSeq || view != webView) return;
            Object parsed = parseInnerJson(value);
            long elapsed = Math.max(0, nowUptime() - codingClickAtUptime);
            if (parsed instanceof Map) {
                Map<String, Object> m = MiniJson.asObject(parsed);
                if (codingInputPending && MiniJson.boolOf(m.get("inp"), false)) {
                    runtime.noteCodingInput(elapsed);
                    metricsOnCodingInput(elapsed, elapsed);
                }
                if (codingSendPending && MiniJson.boolOf(m.get("send"), false)) {
                    runtime.noteCodingSend(elapsed);
                    metricsOnCodingSend(elapsed);
                }
            }
            if (codingInputPending || codingSendPending) {
                main.postDelayed(() -> probeCoding(seq), 150L);
            }
        }));
    }

    // ---- parse helpers ----

    private static Object parseInnerJson(String raw) {
        if (raw == null || raw.isEmpty() || "null".equals(raw)) return null;
        try {
            Object outer = MiniJson.parse(raw);
            if (outer instanceof String) {
                String inner = (String) outer;
                if (inner.isEmpty()) return null;
                return MiniJson.parse(inner);
            }
            if (outer instanceof Map) return outer;
        } catch (Throwable ignored) {}
        return null;
    }

    // ---- startup metrics (anonymous, opt-in via consent; default unset = zero network) ----

    private String metricKind() {
        try {
            String k = runtime.currentStartupKind();
            if (k != null && !StartupTrace.KIND_UNKNOWN.equals(k)) return k;
        } catch (Throwable ignored) {}
        return hotResumeStart ? StartupTrace.KIND_HOT_RESUME : StartupTrace.KIND_UNKNOWN;
    }

    private StartupMetricsClient.Stages baseMetricStages() {
        StartupMetricsClient.Stages st = new StartupMetricsClient.Stages();
        try {
            StartupTrace t = runtime.snapshotStartupTrace();
            st.preflightMs = t.preflightMs;
            st.extractMs = t.extractMs;
            st.cleanupMs = t.cleanupMs;
            st.envSyncMs = t.envSyncMs;
            st.spawnMs = t.spawnMs;
            st.httpMs = t.httpMs;
            st.webMs = t.webMs;
            st.piExtractMs = t.piExtractMs;
            st.piBackupMs = t.piBackupMs;
            st.piApplyMs = t.piApplyMs;
        } catch (Throwable ignored) {}
        return st;
    }

    private void metricsOnPiHomeReady(long piHomeMs) {
        measurePiHomeMs = piHomeMs;
        recordLegacyStartupMetric("interactive");
    }

    private void recordPiHomeOkMetric() {
        if (metricsClient == null || piHomeMetricRecorded || measurePiHomeMs < 0) return;
        piHomeMetricRecorded = true;
        StartupMetricsClient.Stages st = baseMetricStages();
        st.piHomeMs = measurePiHomeMs;
        st.handoffMs = -1L;
        st.waitedMs = measurePiHomeMs;
        try { metricsClient.recordEventAsync(StartupMetricsClient.METRIC_PI_HOME, metricKind(), "ok", st); }
        catch (Throwable ignored) {}
    }

    private void metricsOnPiFailure(StatusSnapshot s) {
        if (metricsClient == null) return;
        boolean failed = s.phase == StatusSnapshot.Phase.ERROR
                || (s.phase == StatusSnapshot.Phase.DEGRADED && s.errorCode != null);
        boolean stopped = s.phase == StatusSnapshot.Phase.DEGRADED && s.errorCode == null;
        if (!failed && !stopped) return;
        String result = stopped ? "stopped"
                : ("STARTUP_TIMEOUT".equals(s.errorCode) ? "timeout" : "failed");
        if (!piHomeMetricRecorded && measurePiHomeMs < 0) {
            piHomeMetricRecorded = true;
            StartupMetricsClient.Stages st = baseMetricStages();
            st.piHomeMs = -1L;
            st.handoffMs = -1L;
            st.waitedMs = metricSinceOrigin();
            try { metricsClient.recordEventNow(StartupMetricsClient.METRIC_PI_HOME, metricKind(), result, st); }
            catch (Throwable ignored) {}
        }
        if ("failed".equals(result) || "timeout".equals(result)) {
            abortCodingMetrics(result);
            recordLegacyStartupMetric(result);
        } else {
            abortCodingMetrics("stopped");
            recordLegacyStartupMetric("stopped");
        }
    }

    private void recordLegacyStartupMetric(String result) {
        if (metricsClient == null || startupMetricRecorded) return;
        startupMetricRecorded = true;
        try { metricsClient.recordStartupAsync(runtime.snapshotStartupTrace(), result); }
        catch (Throwable ignored) {}
    }

    private void metricsOnCodingClick(long clickAtUptime) {
        if (codingInputPending || codingSendPending) {
            long w = codingClickAtUptime < 0 ? 0L : Math.max(0L, nowUptime() - codingClickAtUptime);
            if (codingInputPending) recordCodingEventNow(false, "incomplete", w);
            if (codingSendPending) recordCodingEventNow(true, "incomplete", w);
        }
        codingInputPending = true;
        codingSendPending = true;
        codingClickAtUptime = clickAtUptime;
    }

    private void metricsOnCodingInput(long inputMs, long waitedMs) {
        if (metricsClient == null || !codingInputPending) return;
        codingInputPending = false;
        StartupMetricsClient.Stages st = new StartupMetricsClient.Stages();
        st.codingInputMs = inputMs;
        st.waitedMs = Math.max(inputMs, waitedMs);
        try { metricsClient.recordEventAsync(StartupMetricsClient.METRIC_CODING_INPUT, metricKind(), "ok", st); }
        catch (Throwable ignored) {}
    }

    private void metricsOnCodingSend(long sendMs) {
        if (metricsClient == null || !codingSendPending) return;
        codingSendPending = false;
        StartupMetricsClient.Stages st = new StartupMetricsClient.Stages();
        st.codingSendMs = sendMs;
        st.waitedMs = sendMs;
        try { metricsClient.recordEventAsync(StartupMetricsClient.METRIC_CODING_SEND, metricKind(), "ok", st); }
        catch (Throwable ignored) {}
    }

    private void recordCodingEventNow(boolean send, String result, long waitedMs) {
        if (metricsClient == null) return;
        if (send) codingSendPending = false; else codingInputPending = false;
        StartupMetricsClient.Stages st = new StartupMetricsClient.Stages();
        if (send) st.codingSendMs = -1L; else st.codingInputMs = -1L;
        st.waitedMs = Math.max(0L, waitedMs);
        try {
            metricsClient.recordEventNow(send ? StartupMetricsClient.METRIC_CODING_SEND
                    : StartupMetricsClient.METRIC_CODING_INPUT, metricKind(),
                    "ok".equals(result) ? "incomplete" : result, st);
        } catch (Throwable ignored) {}
    }

    private void abortCodingMetrics(String result) {
        long w = codingClickAtUptime < 0 ? 0L : Math.max(0L, nowUptime() - codingClickAtUptime);
        if (codingInputPending) recordCodingEventNow(false, result, w);
        if (codingSendPending) recordCodingEventNow(true, result, w);
    }

    private void onStopMetricsHooks() {
        if (metricsClient == null) return;
        try {
            long waited = metricSinceOrigin();
            if (!piHomeMetricRecorded && measurePiHomeMs >= 0) {
                recordPiHomeOkMetric();
            } else if (!piHomeMetricRecorded) {
                piHomeMetricRecorded = true;
                StartupMetricsClient.Stages st = baseMetricStages();
                st.piHomeMs = -1L;
                st.handoffMs = -1L;
                st.waitedMs = waited;
                metricsClient.recordEventNow(StartupMetricsClient.METRIC_PI_HOME, metricKind(), "incomplete", st);
            }
            if (!startupMetricRecorded && measurePiHomeMs < 0) {
                recordLegacyStartupMetric("stopped");
            }
            long w = codingClickAtUptime < 0 ? 0L : Math.max(0L, nowUptime() - codingClickAtUptime);
            if (codingInputPending) recordCodingEventNow(false, "stopped", w);
            if (codingSendPending) recordCodingEventNow(true, "stopped", w);
        } catch (Throwable ignored) {}
    }

    private void onDestroyMetricsHooks() {
        onStopMetricsHooks();
        try { if (metricsClient != null) metricsClient.close(); } catch (Throwable ignored) {}
    }

    private void startRuntimeService() {
        Intent service = new Intent(this, PocketService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(service);
        } else {
            startService(service);
        }
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }

    private View buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(COLOR_SURFACE);
        root.addView(buildLoadingLayer());
        root.addView(buildFailureLayer());
        return root;
    }

    private View buildLoadingLayer() {
        loadingLayer = new FrameLayout(this);
        loadingLayer.setBackgroundColor(COLOR_SURFACE);
        loadingLayer.setClickable(true); // Pi renders underneath; never pass a tap through the splash.
        loadingLayer.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        loadingBox = new LinearLayout(this);
        loadingBox.setOrientation(LinearLayout.VERTICAL);
        loadingBox.setGravity(Gravity.CENTER_HORIZONTAL);
        loadingBox.setPadding(dp(32), dp(24), dp(32), dp(24));
        FrameLayout.LayoutParams boxLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        boxLp.gravity = Gravity.CENTER;
        loadingBox.setLayoutParams(boxLp);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_fg_roam);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(116), dp(116));
        logo.setLayoutParams(logoLp);
        loadingBox.addView(logo);

        TextView title = new TextView(this);
        title.setText("Roam");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 36);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(COLOR_ACCENT);
        title.setLetterSpacing(0.04f);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = dp(2);
        loadingBox.addView(title, titleLp);

        TextView tagline = new TextView(this);
        tagline.setText("本地运行 · 你的第二台手机");
        tagline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tagline.setTextColor(COLOR_MUTED);
        tagline.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.topMargin = dp(4);
        loadingBox.addView(tagline, tagLp);

        liquidProgress = new RoamLiquidProgressView(this);
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(dp(184), dp(14));
        progLp.topMargin = dp(32);
        loadingBox.addView(liquidProgress, progLp);

        loadingStageText = new TextView(this);
        loadingStageText.setText("正在准备 Roam…");
        loadingStageText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        loadingStageText.setTypeface(Typeface.DEFAULT_BOLD);
        loadingStageText.setTextColor(COLOR_MUTED);
        loadingStageText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stageLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stageLp.topMargin = dp(12);
        loadingBox.addView(loadingStageText, stageLp);

        Button copy = makeButton("复制日志", COLOR_SOFT, COLOR_ACCENT);
        copy.setOnClickListener(v -> copyDiagnosticReport());
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(dp(148), dp(48));
        copyLp.topMargin = dp(16);
        loadingBox.addView(copy, copyLp);

        loadingActions = new LinearLayout(this);
        loadingActions.setGravity(Gravity.CENTER);
        loadingActions.setVisibility(View.GONE);
        Button retry = makeButton("重新加载", COLOR_SOFT, COLOR_ACCENT);
        retry.setOnClickListener(v -> onRetryPressed());
        loadingActions.addView(retry);
        Button coding = makeButton("直接进入编程", COLOR_ACCENT, Color.WHITE);
        coding.setOnClickListener(v -> {
            if (webView == null || runtime.getStatus().phase != StatusSnapshot.Phase.READY) return;
            runtime.startupLog.record("open-coding");
            preparePageLoad();
            webView.loadUrl("http://127.0.0.1:" + webViewPort + "/?app=pi.coding.app");
        });
        LinearLayout.LayoutParams codingLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        codingLp.leftMargin = dp(10);
        loadingActions.addView(coding, codingLp);
        loadingBox.addView(loadingActions);
        loadingLayer.addView(loadingBox);
        loadingBox.setAlpha(0f);
        loadingBox.setScaleX(0.94f);
        loadingBox.setScaleY(0.94f);
        loadingBox.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(620)
                .setInterpolator(new DecelerateInterpolator())
                .start();
        return loadingLayer;
    }

    private View buildFailureLayer() {
        failureLayer = new FrameLayout(this);
        failureLayer.setBackgroundColor(COLOR_SURFACE);
        failureLayer.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        failureLayer.setVisibility(View.GONE);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(28), dp(24), dp(28), dp(24));
        FrameLayout.LayoutParams boxLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        boxLp.gravity = Gravity.CENTER;
        box.setLayoutParams(boxLp);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_fg_roam);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        box.addView(logo, new LinearLayout.LayoutParams(dp(84), dp(84)));

        failureTitle = new TextView(this);
        failureTitle.setText("Roam 暂时没能启动");
        failureTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        failureTitle.setTypeface(Typeface.DEFAULT_BOLD);
        failureTitle.setTextColor(COLOR_ACCENT);
        failureTitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = dp(14);
        box.addView(failureTitle, titleLp);

        failureDetail = new TextView(this);
        failureDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        failureDetail.setTextColor(COLOR_MUTED);
        failureDetail.setGravity(Gravity.CENTER);
        failureDetail.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailLp.topMargin = dp(10);
        box.addView(failureDetail, detailLp);

        failureCode = new TextView(this);
        failureCode.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        failureCode.setTextColor(COLOR_MUTED);
        failureCode.setAlpha(0.7f);
        failureCode.setGravity(Gravity.CENTER);
        failureCode.setSingleLine(true);
        failureCode.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams codeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        codeLp.topMargin = dp(8);
        box.addView(failureCode, codeLp);

        failureHint = new TextView(this);
        failureHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        failureHint.setTextColor(COLOR_MUTED);
        failureHint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(18);
        box.addView(failureHint, hintLp);

        failureRetryButton = makeButton("重试", COLOR_ACCENT, Color.WHITE);
        failureRetryButton.setOnClickListener(v -> onRetryPressed());
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        retryLp.topMargin = dp(18);
        box.addView(failureRetryButton, retryLp);

        failureCopyButton = makeButton("复制日志", COLOR_SOFT, COLOR_ACCENT);
        failureCopyButton.setOnClickListener(v -> copyDiagnosticReport());
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        copyLp.topMargin = dp(10);
        box.addView(failureCopyButton, copyLp);

        failureLayer.addView(box);
        return failureLayer;
    }

    private Button makeButton(String text, int bg, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTextColor(fg);
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(14));
        b.setBackground(d);
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private void copyDiagnosticReport() {
        try {
            String report = runtime.startupLog.report() + "\n\n" + DiagnosticReport.build(runtime.getStatus());
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                Toast.makeText(this, "无法访问剪贴板", Toast.LENGTH_SHORT).show();
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText("Roam 启动日志", report));
            Toast.makeText(this, "启动日志已复制", Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
            Toast.makeText(this, "复制失败", Toast.LENGTH_SHORT).show();
        }
    }

    private String loadingStageFor(StatusSnapshot s) {
        if (s.phase == StatusSnapshot.Phase.BOOTING) {
            if (!s.payloadReady && s.extractPercent > 0) {
                return "正在准备 Roam 的运行环境 · " + s.extractPercent + "%";
            }
            return "正在准备 Roam 的运行环境…";
        }
        if (s.phase == StatusSnapshot.Phase.PROOT_STARTING) {
            if (s.detail != null && s.detail.contains("等待")) {
                return "正在等待 Roam 就绪…";
            }
            return "正在启动 Roam…";
        }
        if (s.phase == StatusSnapshot.Phase.READY) {
            return "正在打开 Roam 桌面…";
        }
        if (s.phase == StatusSnapshot.Phase.STOPPING) {
            return "正在暂停 Roam…";
        }
        return "正在准备 Roam…";
    }

    private void showLoading(StatusSnapshot s) {
        failureLayer.setVisibility(View.GONE);
        loadingLayer.setVisibility(View.VISIBLE);
        if (webView != null) webView.setVisibility(webLoaded ? View.VISIBLE : View.INVISIBLE);
        if (!webLoaded) loadingActions.setVisibility(View.GONE);
        webShown = false;
        liquidProgress.setActive(true);
        boolean extracting = s.phase == StatusSnapshot.Phase.BOOTING
                && !s.payloadReady && s.extractPercent > 0;
        liquidProgress.setIndeterminate(!extracting);
        if (extracting) liquidProgress.setProgress(s.extractPercent / 100f);
        loadingStageText.setText(loadingStageFor(s));
        applyCurrentSystemBars();
    }

    private void showFailure(String title, String detail, String retryLabel, StatusSnapshot s) {
        pageLoadSeq++;
        runtime.startupLog.record("failure-screen");
        loadingLayer.setVisibility(View.GONE);
        failureLayer.setVisibility(View.VISIBLE);
        if (webView != null) webView.setVisibility(View.INVISIBLE);
        webShown = false;
        failureTitle.setText(title);
        failureDetail.setText(detail == null || detail.length() == 0 ? "请稍后重试" : detail);
        String code = s == null || s.errorCode == null ? "" : s.errorCode;
        failureCode.setText(code);
        failureCode.setVisibility(code.length() == 0 ? View.GONE : View.VISIBLE);
        failureRetryButton.setText(retryLabel);
        RuntimeDiagnostics diag = s == null || s.diagnostics == null
                ? RuntimeDiagnostics.initial() : s.diagnostics;
        failureHint.setText(diag.anyRunning()
                ? "正在收集诊断信息…也可先复制日志"
                : "可复制日志，发送给开发者排查");
        applyCurrentSystemBars();
    }

    private void applyStatus(StatusSnapshot s) {
        if (s == null) return;
        if (s.phase == StatusSnapshot.Phase.ERROR || s.phase == StatusSnapshot.Phase.DEGRADED) metricsOnPiFailure(s);
        if (s.phase == StatusSnapshot.Phase.READY) {
            boolean newStart = s.startedAtMs != loadedForStart;
            if (newStart) {
                webPageReady = false;
                pageSignedOutSeen = false;
                renderFailureCount = 0;
                lastWebError = null;
                pageFailed = false;
            }
            if (pageFailed) {
                showFailure("Roam 页面没能打开",
                        lastWebError == null ? "页面加载失败" : lastWebError,
                        "重新打开", s);
                return;
            }
            ensureWebView(s.port);
            if (webView == null) {
                showFailure("Roam 页面没能打开", "无法创建页面视图", "重试", s);
                return;
            }
            String owner = runtime.getOwnerUrlInternal();
            boolean signedInOnce = prefs.getBoolean(PREF_SIGNED_IN, false);
            boolean canUseOwner = owner != null && ownerLinkTriedStartedAt != s.startedAtMs
                    && (!signedInOnce || pageSignedOutSeen);
            if (!webLoaded || newStart || canUseOwner) {
                loadPiRoamPage();
            }
            if (webPageReady) {
                showWeb();
            } else {
                showLoading(s);
                loadingStageText.setText("正在打开 Roam 桌面…");
                liquidProgress.setIndeterminate(true);
            }
            return;
        }

        webLoaded = false;
        webPageReady = false;
        webShown = false;
        if (webView != null) webView.setVisibility(View.INVISIBLE);

        if (s.phase == StatusSnapshot.Phase.ERROR || s.phase == StatusSnapshot.Phase.DEGRADED) {
            if (s.phase == StatusSnapshot.Phase.ERROR) {
                showFailure("Roam 暂时没能启动",
                        s.detail == null || s.detail.length() == 0 ? "启动遇到问题" : s.detail,
                        "重试", s);
            } else if (s.errorCode != null) {
                showFailure("Roam 需要重启",
                        s.detail == null || s.detail.length() == 0 ? "本地服务暂时无响应" : s.detail,
                        "重试", s);
            } else {
                showFailure("Roam 已暂停", "本地服务已停止", "启动 Roam", s);
            }
            return;
        }
        if (s.phase == StatusSnapshot.Phase.PROOT_STARTING && s.port > 0
                && (webView == null || webViewPort != s.port)) {
            // Warm up Chromium/webview while PRoot + Node + Pi Roam are still
            // starting; it stays INVISIBLE behind the loading layer until page ready.
            ensureWebView(s.port);
            if (webView != null) webView.setVisibility(View.INVISIBLE);
        }
        showLoading(s);
        }

    private void onRetryPressed() {
        runtime.startupLog.record("retry");
        StatusSnapshot s = runtime.getStatus();
        pageFailed = false;
        lastWebError = null;
        if (s.phase == StatusSnapshot.Phase.READY) {
            runtime.beginHotResume();
            webLoaded = false;
            webPageReady = false;
            ensureWebView(s.port);
            loadPiRoamPage();
            applyStatus(runtime.getStatus());
            return;
        }
        webLoaded = false;
        webPageReady = false;
        runtime.restart();
        applyStatus(runtime.getStatus());
    }

    private void showWeb() {
        if (webView == null) return;
        failureLayer.setVisibility(View.GONE);
        loadingLayer.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        webShown = true;
        applyCurrentSystemBars();
        pushStatusToWeb();
    }

    private void showPageFailure(String message) {
        pageFailed = true;
        lastWebError = message;
        webPageReady = false;
        webShown = false;
        showFailure("Roam 页面没能打开",
                message == null ? "页面加载失败" : message, "重新打开", runtime.getStatus());
    }

    /** Pi's own origin only: 127.0.0.1:<runtimePort> or localhost:<runtimePort> (http). */
    private boolean isPiOrigin(Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme)) return false;
        String host = uri.getHost();
        if (!"127.0.0.1".equals(host) && !"localhost".equals(host)) return false;
        int port = runtime.getPort();
        return port > 0 && uri.getPort() == port;
    }

    /**
     * True only for an exact canonical app origin present in the plugin's
     * registry with state=ready and openable=true. Never grants bridge,
     * owner recovery, sign-in, file-chooser or Pi history privileges.
     */
    private boolean isRegisteredOpenableApp(Uri uri) {
        if (uri == null || localWebRegistry == null) return false;
        String origin = LocalWebPolicy.registeredOriginOrNull(uri.toString());
        return origin != null && localWebRegistry.isOpenableOrigin(origin);
    }

    private boolean isCurrentPiPage(WebView view) {
        if (view == null) return false;
        try {
            String current = view.getUrl();
            return current != null && isPiOrigin(Uri.parse(current));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void openLocalWebApp(Uri uri) {
        if (uri == null || !webShown || webView == null) return;
        dismissMetricsPromptAndCancel();
        String origin = LocalWebPolicy.registeredOriginOrNull(uri.toString());
        if (origin == null || localWebRegistry == null
                || !localWebRegistry.isOpenableOrigin(origin)) {
            return;
        }
        if (localWebApp != null) {
            LocalWebAppView old = localWebApp;
            localWebApp = null;
            try { root.removeView(old); } catch (Throwable ignored) {}
            old.destroy();
        }
        LocalWebAppView app = new LocalWebAppView(this, origin, view -> {
            if (localWebApp == view) {
                localWebApp = null;
                try { root.removeView(view); } catch (Throwable ignored) {}
                view.destroy();
                applyCurrentSystemBars();
            }
        });
        localWebApp = app;
        root.addView(app, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        boolean imeVisible = Build.VERSION.SDK_INT >= 30
                ? insetImeBottom > 0 : legacyKeyboardVisible;
        app.setSafeInsets(insetSafeLeft, insetSafeTop, insetSafeRight,
                imeVisible ? 0 : insetSafeBottom);
        app.openUrl(uri.toString());
        app.bringToFront();
        applyCurrentSystemBars();
    }

    private void ensureWebView(int port) {
        if (port <= 0) return;
        if (webView != null && webViewPort == port) return;
        if (webView != null) {
            try {
                root.removeView(webView);
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
        final int currentPort = port;
        webViewPort = port;
        webLoaded = false;
        webPageReady = false;
        pageSignedOutSeen = false;
        webShown = false;
        pageFailed = false;
        fileChooserCallback = null;
        desktopInteractiveReported = false;
        interactiveProbeSeq++;

        WebView wv = new WebView(this);
        try {
            android.content.pm.PackageInfo engine = WebView.getCurrentWebViewPackage();
            if (engine != null && engine.versionName != null) {
                String major = engine.versionName.split("[.]", 2)[0];
                if (major.matches("[0-9]{1,4}")) runtime.startupLog.record("webview major=" + major);
            }
        } catch (RuntimeException ignored) {}
        wv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wv.setBackgroundColor(COLOR_SURFACE);
        wv.setVisibility(View.INVISIBLE);
        // In-page pull-to-return gestures must get raw vertical drags at scroll
        // edges; the WebView itself adds no touch listener and no overscroll.
        wv.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings settings = wv.getSettings();
        settings.setJavaScriptEnabled(true);
        // Never let Android/WebView auto-darken or dim the page (and wallpaper)
        // in system dark mode; the page's own theme/wallpaper is authoritative.
        if (Build.VERSION.SDK_INT >= 29) {
            try { settings.setForceDark(WebSettings.FORCE_DARK_OFF); } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 33) {
            try { settings.setAlgorithmicDarkeningAllowed(false); } catch (Throwable ignored) {}
        }
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(false);
        settings.setAllowFileAccess(false);
        // Enables the system picker's content:// URI to be read for an
        // <input type=file accept="image/*"> upload (local wallpaper). Direct
        // page loads of content:// and file:// URLs are blocked below.
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setGeolocationEnabled(false);
        settings.setSaveFormData(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(wv, false);

        wv.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage message) {
                if (!webShown && message.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                    runtime.startupLog.browserError(message.lineNumber(), message.message());
                }
                return true;
            }

            @Override
            public void onPermissionRequest(android.webkit.PermissionRequest request) {
                if (request != null) request.deny();
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin,
                                                           android.webkit.GeolocationPermissions.Callback callback) {
                if (callback != null) callback.invoke(origin, false, false);
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                return handleShowFileChooser(view, filePathCallback, fileChooserParams);
            }
        });

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request == null ? null : request.getUrl();
                if (uri == null) return true;
                if ("about".equalsIgnoreCase(uri.getScheme())) return false;
                if (isPiOrigin(uri)) return false;
                if (isRegisteredOpenableApp(uri)) {
                    // Only a top-level navigation initiated while the real Pi
                    // page is the current document opens the independent app
                    // WebView; iframes/subframes and non-Pi pages never do.
                    if (request.isForMainFrame() && isCurrentPiPage(view)) {
                        openLocalWebApp(uri);
                    }
                    return true;
                }
                String scheme = uri.getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Throwable ignored) {}
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request == null ? null : request.getUrl();
                if (uri == null) return blockedResponse();
                String scheme = uri.getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    // Pi's own requests stay strictly Pi-only; registered apps
                    // are never allowed as Pi page subresources/iframes.
                    if (isPiOrigin(uri)) return null;
                    return blockedResponse();
                }
                if ("content".equalsIgnoreCase(scheme) || "file".equalsIgnoreCase(scheme)) {
                    return blockedResponse();
                }
                return null;
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                if (view == webView) runtime.startupLog.record("web-commit");
                if (view == webView && url != null) {
                    try {
                        if (isPiOrigin(Uri.parse(url))) {
                            applySafeAreaToPage();
                            view.evaluateJavascript(LocalWebScripts.BARS_PROBE_JS, null);
                        }
                    } catch (Throwable ignored) {}
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                handlePageFinished(view, url);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request != null && request.isForMainFrame()) {
                    int code = 0;
                    try { code = error.getErrorCode(); } catch (Throwable ignored) {}
                    runtime.startupLog.record("web-error code=" + code);
                    showPageFailure("页面加载失败（错误 " + code + "）");
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
                if (request != null && request.isForMainFrame() && response != null
                        && response.getStatusCode() >= 400) {
                    runtime.startupLog.record("web-http-error code=" + response.getStatusCode());
                    showPageFailure("页面返回 HTTP " + response.getStatusCode());
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                if (webView == view) {
                    try {
                        root.removeView(view);
                        view.destroy();
                    } catch (Throwable ignored) {}
                    webView = null;
                    webViewPort = 0;
                }
                webLoaded = false;
                webPageReady = false;
                webShown = false;
                runtime.startupLog.record("renderer-gone");
                pageLoadSeq++;
                renderFailureCount++;
                if (renderFailureCount <= 2) {
                    main.postDelayed(() -> {
                        StatusSnapshot cur = runtime.getStatus();
                        if (cur.phase == StatusSnapshot.Phase.READY) {
                            pageFailed = false;
                            lastWebError = null;
                            applyStatus(cur);
                        }
                    }, 350);
                } else {
                    showPageFailure("页面渲染进程多次异常，请重新打开");
                }
                return true;
            }
        });

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            try {
                Set<String> origins = new HashSet<String>(Arrays.asList(
                        "http://127.0.0.1:" + currentPort,
                        "http://localhost:" + currentPort));
                WebViewCompat.addWebMessageListener(wv, BRIDGE_OBJECT, origins,
                        new WebViewCompat.WebMessageListener() {
                            @Override
                            public void onPostMessage(WebView webView, WebMessageCompat message, Uri sourceOrigin,
                                                      boolean isMainFrame, JavaScriptReplyProxy replyProxy) {
                                handleBridgeMessage(webView, message, sourceOrigin, isMainFrame, replyProxy, currentPort);
                            }
                        });
            } catch (Throwable ignored) {}
        }

        root.addView(wv, 0);
        webView = wv;
        if (localWebApp != null) {
            try { localWebApp.bringToFront(); } catch (Throwable ignored) {}
        }
    }

    private boolean handleShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback,
                                          WebChromeClient.FileChooserParams params) {
        if (fileChooserCallback != null) {
            try { fileChooserCallback.onReceiveValue(null); } catch (Throwable ignored) {}
            fileChooserCallback = null;
        }
        String[] accept = params == null ? null : params.getAcceptTypes();
        boolean capture = params != null && params.isCaptureEnabled();
        int mode = params == null ? 0 : params.getMode();
        String pageUrl = view == null ? null : view.getUrl();
        boolean allowed = view == webView
                && FileChooserPolicy.allowChooser(pageUrl, runtime.getPort(), accept, capture, mode);
        if (!allowed) {
            if (filePathCallback != null) {
                try { filePathCallback.onReceiveValue(null); } catch (Throwable ignored) {}
            }
            return true;
        }
        fileChooserCallback = filePathCallback;
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(FileChooserPolicy.pickerMimeType(accept));
            intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
            if (mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            startActivityForResult(intent, REQ_FILE_CHOOSER);
        } catch (Throwable t) {
            fileChooserCallback = null;
            if (filePathCallback != null) {
                try { filePathCallback.onReceiveValue(null); } catch (Throwable ignored) {}
            }
            Toast.makeText(this, "无法打开图片选择器", Toast.LENGTH_SHORT).show();
        }
        return true;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER) {
            ValueCallback<Uri[]> cb = fileChooserCallback;
            fileChooserCallback = null;
            if (cb == null) return;
            Uri[] result = null;
            try {
                if (resultCode == RESULT_OK && data != null) {
                    Uri[] raw = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                    if (raw != null) {
                        List<Uri> good = new ArrayList<Uri>();
                        ContentResolver cr = getContentResolver();
                        for (Uri uri : raw) {
                            if (uri == null) continue;
                            String mime = null;
                            String name = null;
                            long size = -1;
                            try { mime = cr.getType(uri); } catch (Throwable ignored) {}
                            try (Cursor c = cr.query(uri,
                                    new String[]{OpenableColumns.SIZE, OpenableColumns.DISPLAY_NAME},
                                    null, null, null)) {
                                if (c != null && c.moveToFirst()) {
                                    int sizeIdx = c.getColumnIndex(OpenableColumns.SIZE);
                                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx);
                                    int nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                                    if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx);
                                }
                            } catch (Throwable ignored) {}
                            if (FileChooserPolicy.allowPickedUri(uri.getScheme(), mime, size, name)) {
                                good.add(uri);
                            }
                        }
                        if (!good.isEmpty()) result = good.toArray(new Uri[0]);
                    }
                }
            } catch (Throwable ignored) {
                result = null;
            }
            cb.onReceiveValue(result);
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void handlePageFinished(WebView view, String url) {
        if (view != webView || pageFailed || !webLoaded || url == null) return;
        runtime.startupLog.record("web-finished");
        Uri uri = Uri.parse(url);
        if (!isPiOrigin(uri)) return;
        applySafeAreaToPage();
        String appParam = uri.getQueryParameter("app");
        String path = uri.getPath() == null ? "/" : uri.getPath();
        boolean signInPath = path.startsWith("/_pi-roam/sign-in/");
        if (appParam != null) {
            pageSignedOutSeen = false;
            runtime.markOwnerLinkUsed();
            prefs.edit().putBoolean(PREF_SIGNED_IN, true).apply();
        }
        if (signInPath) {
            // Normally the owner sign-in page replaces itself right away; if
            // it stalls (expired link, offline), still show it so the person
            // sees the real page instead of a forever-loading screen.
            view.postDelayed(() -> {
                if (view != webView) return;
                String current = view.getUrl();
                Uri cur = current == null ? null : Uri.parse(current);
                if (cur != null && isPiOrigin(cur)) {
                    String p = cur.getPath() == null ? "/" : cur.getPath();
                    if (p.startsWith("/_pi-roam/sign-in/") && !webShown) {
                        finishWebPageLoad(view);
                    }
                }
            }, 2500);
            return;
        }
        if (appParam != null) {
            finishWebPageLoad(view);
            return;
        }
        // No ?app= parameter: signed-in home or signed-out landing page. Use
        // Pi's own localStorage sign-in marker to avoid reloading the owner
        // link on every already-signed-in launch.
        view.evaluateJavascript(
                PiScripts.signInMarkerJs(),
                value -> main.post(() -> {
                    if (view != webView) return;
                    boolean signedIn = "true".equals(value) || "\"true\"".equals(value);
                    if (!signedIn) {
                        pageSignedOutSeen = true;
                        String owner = runtime.getOwnerUrlInternal();
                        long startedAt = runtime.getStatus().startedAtMs;
                        if (owner != null && ownerLinkTriedStartedAt != startedAt) {
                            ownerLinkTriedStartedAt = startedAt;
                            runtime.startupLog.record("sign-in-redirect");
                            preparePageLoad();
                            view.loadUrl(owner);
                            return;
                        }
                    } else {
                        pageSignedOutSeen = false;
                    }
                    finishWebPageLoad(view);
                }));
    }

    private void preparePageLoad() {
        int seq = ++pageLoadSeq;
        webPageReady = false;
        loadingActions.setVisibility(View.GONE);
        showLoading(runtime.getStatus());
        main.postDelayed(() -> {
            if (seq != pageLoadSeq || !webLoaded || webShown || pageFailed || webView == null) return;
            runtime.startupLog.record("web-wait-5s");
            loadingActions.setVisibility(View.VISIBLE);
        }, 5000);
    }

    // onPageFinished only means the document loaded. Keep the native controls
    // usable until the active app has rendered.
    private void finishWebPageLoad(WebView view) {
        if (view != webView || pageFailed || !webLoaded) return;
        if (webShown) {
            revealPage(view);
            return;
        }
        observeFirstPage(view, pageLoadSeq, nowUptime());
    }

    private void observeFirstPage(WebView view, int seq, long since) {
        if (seq != pageLoadSeq || view != webView || !webLoaded || webShown || pageFailed) return;
        view.evaluateJavascript(PiScripts.startupStageJs(), result -> {
            if (seq != pageLoadSeq || view != webView || !webLoaded || webShown || pageFailed) return;
            int stage;
            try { stage = Integer.parseInt(result); } catch (NumberFormatException invalid) { stage = 0; }
            if (stage < 0 || stage >= PAGE_STAGES.length) stage = 0;
            runtime.startupLog.record(PAGE_STAGES[stage]);
            long elapsed = nowUptime() - since;
            // Non-Home routes (login, errors, settings) do not carry a launcher marker.
            if ((stage >= 1 && stage <= 3) || (stage == 4 && elapsed >= 1000)) {
                revealPage(view);
                return;
            }
            main.postDelayed(() -> observeFirstPage(view, seq, since), elapsed < 5000 ? 200 : 1000);
        });
    }

    private void revealPage(WebView view) {
        pageLoadSeq++;
        pageFailed = false;
        lastWebError = null;
        renderFailureCount = 0;
        webPageReady = true;
        applySafeAreaToPage();
        runtime.noteWebShown();
        injectHelperAndPush();
        view.postDelayed(() -> {
            if (webView == view && webShown) injectHelperAndPush();
        }, 900);
        showWeb();
        beginDesktopProbe();
    }


    /** Observe when the loaded local page really shows the native desktop. */
    private void beginDesktopProbe() {
        desktopInteractiveReported = false;
        final int seq = ++interactiveProbeSeq;
        final long[] delays = {0L, 150L, 400L, 800L, 1500L, 2500L, 4000L};
        for (long delay : delays) {
            main.postDelayed(() -> probeDesktopInteractive(seq), delay);
        }
    }

    private void probeDesktopInteractive(final int seq) {
        if (seq != interactiveProbeSeq || desktopInteractiveReported) return;
        final WebView view = webView;
        if (view == null || !webShown) return;
        try {
            view.evaluateJavascript(PiScripts.desktopReadyJs(), value -> main.post(() -> {
                if (seq != interactiveProbeSeq || view != webView || !webShown
                        || desktopInteractiveReported) return;
                if ("true".equals(value) || "\"true\"".equals(value)) {
                    desktopInteractiveReported = true;
                    runtime.noteDesktopInteractive();
                    if (measurePiHomeMs < 0) {
                        long ms = metricSinceOrigin();
                        runtime.notePiHomeReady(ms);
                        metricsOnPiHomeReady(ms);
                        recordPiHomeOkMetric();
                        maybeShowMetricsConsentPrompt();
                    }
                }
            }));
        } catch (Throwable ignored) {}
    }

    private WebResourceResponse blockedResponse() {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked", headers,
                new ByteArrayInputStream(new byte[0]));
    }

    private void handleBridgeMessage(WebView webView, WebMessageCompat message, Uri sourceOrigin,
                                     boolean isMainFrame, JavaScriptReplyProxy replyProxy, int port) {
        try {
            if (!isMainFrame || message == null || replyProxy == null) return;
            if (message.getType() != WebMessageCompat.TYPE_STRING) return;
            if (sourceOrigin == null) return;
            String sScheme = sourceOrigin.getScheme();
            String sHost = sourceOrigin.getHost();
            int sPort = sourceOrigin.getPort();
            boolean originOk = "http".equalsIgnoreCase(sScheme) && sPort == port
                    && ("127.0.0.1".equals(sHost) || "localhost".equals(sHost));
            if (!originOk) return;
            String data = message.getData();
            if (data == null || data.length() > 8192) return;
            JSONObject req = new JSONObject(data);
            String id = req.optString("id", "");
            String method = req.optString("method", "");
            if ("getStatus".equals(method)) {
                String reply = "{\"id\":" + JsonUtil.escape(id) + ",\"ok\":true,\"status\":"
                        + runtime.getStatus().toBridgeJson() + "}";
                replyProxy.postMessage(reply);
            } else if ("setIcon".equals(method)) {
                JSONObject params = req.optJSONObject("params");
                String name = params == null ? "" : params.optString("name", "");
                if ("roam".equals(name) || "orange".equals(name) || "blue".equals(name)) {
                    main.post(() -> applyIcon(name, true));
                    replyProxy.postMessage("{\"id\":" + JsonUtil.escape(id)
                            + ",\"ok\":true,\"icon\":" + JsonUtil.escape(name) + "}");
                } else {
                    replyProxy.postMessage("{\"id\":" + JsonUtil.escape(id)
                            + ",\"ok\":false,\"error\":\"invalid-icon\"}");
                }
            } else if ("copyStartupLog".equals(method)) {
                if (webView != this.webView || !webShown || !isCurrentPiPage(webView)) return;
                copyDiagnosticReport();
                replyProxy.postMessage("{\"id\":" + JsonUtil.escape(id) + ",\"ok\":true}");
            } else if ("getStartupMetricsSettings".equals(method)) {
                String consent = metricsClient == null ? StartupMetricsClient.CONSENT_UNSET
                        : metricsClient.getConsentState();
                boolean enabled = metricsClient != null && metricsClient.isConsentGranted();
                int pending = metricsClient == null ? 0 : metricsClient.pendingCount();
                replyProxy.postMessage("{\"id\":" + JsonUtil.escape(id) + ",\"ok\":true,\"enabled\":"
                        + enabled + ",\"consent\":\"" + consent + "\",\"pending\":" + pending + "}");
            } else if ("setStartupMetricsConsent".equals(method)) {
                JSONObject params = req.optJSONObject("params");
                boolean enabled = params != null && params.optBoolean("enabled", false);
                boolean ok = metricsClient != null && metricsClient.setConsent(enabled);
                dismissMetricsPromptAndCancel();
                String consent = metricsClient == null ? StartupMetricsClient.CONSENT_UNSET
                        : metricsClient.getConsentState();
                int pending = metricsClient == null ? 0 : metricsClient.pendingCount();
                replyProxy.postMessage("{\"id\":" + JsonUtil.escape(id) + ",\"ok\":"
                        + (ok && enabled == metricsClient.isConsentGranted()) + ",\"enabled\":"
                        + (metricsClient != null && metricsClient.isConsentGranted())
                        + ",\"consent\":\"" + consent + "\",\"pending\":" + pending + "}");
            } else if ("promptYield".equals(method)) {
                onPromptYield();
            } else if ("codingClick".equals(method)) {
                main.post(this::onPiCodingClickFromBridge);
                replyProxy.postMessage("{\"id\":" + JsonUtil.escape(id) + ",\"ok\":true}");
            } else if ("setSystemBars".equals(method)) {
                // Readability hint from the trusted Pi page only (origin and
                // main frame were already checked above). Never grants any
                // app/bridge authority to a local Web app.
                JSONObject params = req.optJSONObject("params");
                if (params == null) {
                    replyProxy.postMessage("{\"id\":" + JsonUtil.escape(id)
                            + ",\"ok\":false,\"error\":\"invalid-params\"}");
                } else {
                    boolean darkBoth = params.optBoolean("dark", false);
                    boolean statusDark = params.optBoolean("statusDark", darkBoth);
                    boolean navDark = params.optBoolean("navDark", darkBoth);
                    main.post(() -> {
                        piStatusBarsDark = statusDark;
                        piNavBarsDark = navDark;
                        applyCurrentSystemBars();
                    });
                    replyProxy.postMessage("{\"id\":" + JsonUtil.escape(id) + ",\"ok\":true}");
                }
            } else {
                replyProxy.postMessage("{\"id\":" + JsonUtil.escape(id)
                        + ",\"ok\":false,\"error\":\"unknown-method\"}");
            }
        } catch (Throwable ignored) {
            // Malformed bridge messages are ignored; never log their contents.
        }
    }

    private void injectHelperAndPush() {
        if (webView == null) return;
        if (!isCurrentPiPage(webView)) return;
        applySafeAreaToPage();
        try { webView.evaluateJavascript(PiScripts.helperJs(), null); } catch (Throwable ignored) {}
        try { webView.evaluateJavascript(LocalWebScripts.BARS_PROBE_JS, null); } catch (Throwable ignored) {}
        pushStatusToWeb();
    }

    private void pushStatusToWeb() {
        if (webView == null || !webShown) return;
        if (!isCurrentPiPage(webView)) return;
        String json = runtime.getStatus().toBridgeJson();
        try {
            webView.evaluateJavascript(PiScripts.statusPushJs(json), null);
        } catch (Throwable ignored) {}
    }

    private void loadPiRoamPage() {
        if (webView == null) return;
        int port = runtime.getPort();
        if (port <= 0) return;
        long startedAt = runtime.getStatus().startedAtMs;
        if (loadedForStart != startedAt) pageSignedOutSeen = false;
        String owner = runtime.getOwnerUrlInternal();
        boolean signedInOnce = prefs.getBoolean(PREF_SIGNED_IN, false);
        boolean useOwner = owner != null && ownerLinkTriedStartedAt != startedAt
                && (!signedInOnce || pageSignedOutSeen);
        String url = useOwner ? owner : ("http://127.0.0.1:" + port + "/");
        if (useOwner) ownerLinkTriedStartedAt = startedAt;
        loadedForStart = startedAt;
        webLoaded = true;
        webPageReady = false;
        pageFailed = false;
        lastWebError = null;
        desktopInteractiveReported = false;
        interactiveProbeSeq++;
        runtime.startupLog.record(useOwner ? "web-load-sign-in" : "web-load-home");
        preparePageLoad();
        webView.loadUrl(url);
    }

    private void applyIcon(String name, boolean persist) {
        int index = 0;
        for (int i = 0; i < ICON_NAMES.length; i++) {
            if (ICON_NAMES[i].equals(name)) { index = i; break; }
        }
        try {
            PackageManager pm = getPackageManager();
            ComponentName chosen = new ComponentName(this, ICON_ALIASES[index]);
            pm.setComponentEnabledSetting(chosen, PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            for (int i = 0; i < ICON_ALIASES.length; i++) {
                if (i == index) continue;
                pm.setComponentEnabledSetting(new ComponentName(this, ICON_ALIASES[i]),
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
            }
            if (persist) {
                prefs.edit().putString(PREF_ICON, ICON_NAMES[index]).apply();
            }
        } catch (Throwable ignored) {}
    }

    private boolean canWebGoBack() {
        if (webView == null) return false;
        try {
            if (!webView.canGoBack()) return false;
            WebBackForwardList list = webView.copyBackForwardList();
            if (list == null) return false;
            int idx = list.getCurrentIndex();
            if (idx <= 0) return false;
            WebHistoryItem item = list.getItemAtIndex(idx - 1);
            if (item == null || item.getUrl() == null) return false;
            Uri prev = Uri.parse(item.getUrl());
            if (!isPiOrigin(prev)) return false;
            String path = prev.getPath() == null ? "/" : prev.getPath();
            return !path.startsWith("/_pi-roam/sign-in/");
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public void onBackPressed() {
        if (localWebApp != null) {
            // Back stays inside the independent local app first (its own
            // history), then closes it and reveals the preserved Pi page.
            localWebApp.handleBack();
            return;
        }
        if (!webShown || webView == null) {
            moveTaskToBack(true);
            return;
        }
        if (backInFlight) return;
        backInFlight = true;
        final boolean[] done = {false};
        final Runnable fallback = () -> {
            if (done[0]) return;
            done[0] = true;
            backInFlight = false;
            if (localWebApp != null) {
                localWebApp.handleBack();
            } else if (webView == null) {
                moveTaskToBack(true);
            } else if (canWebGoBack()) {
                webView.goBack();
            } else {
                moveTaskToBack(true);
            }
        };
        main.postDelayed(fallback, 600);
        try {
            webView.evaluateJavascript(
                    PiScripts.piBackJs(),
                    value -> main.post(() -> {
                        if (done[0]) return;
                        done[0] = true;
                        backInFlight = false;
                        boolean handled = "true".equals(value) || "\"true\"".equals(value);
                        if (handled) return;
                        if (localWebApp != null) {
                            localWebApp.handleBack();
                        } else if (webView == null) {
                            moveTaskToBack(true);
                        } else if (canWebGoBack()) {
                            webView.goBack();
                        } else {
                            moveTaskToBack(true);
                        }
                    }));
        } catch (Throwable ignored) {
            main.post(fallback);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        runtime.startupLog.record("activity-reopen");
        setIntent(intent);
        // singleTask reopen: never reload the WebView or restart a healthy
        // runtime; the foreground service is kept alive and the page stays as-is.
        StatusSnapshot cur = runtime.getStatus();
        boolean hotReady = cur != null && cur.phase == StatusSnapshot.Phase.READY && cur.processAlive;
        if (hotReady) runtime.beginHotResume();
        startRuntimeService();
        applyStatus(runtime.getStatus());
        if (hotReady && webShown && webPageReady && webView != null) {
            runtime.noteWebShown();
            beginDesktopProbe();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyCurrentSystemBars();
        if (root != null) root.requestApplyInsets();
        if (!resumedOnce) {
            resumedOnce = true;
            return;
        }
        // Background -> foreground with the live runtime: no reload/restart,
        // just re-confirm the already rendered desktop is interactive.
        StatusSnapshot s = runtime.getStatus();
        if (s != null && s.phase == StatusSnapshot.Phase.READY && s.processAlive
                && webShown && webPageReady && webView != null) {
            runtime.beginHotResume();
            runtime.noteWebShown();
            beginDesktopProbe();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Flush cookies (Pi sign-in and local app sessions) so login state
        // survives background/restart.
        try { CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
    }

    @Override
    protected void onStop() {
        super.onStop();
        codingProbeSeq++;
        onStopMetricsHooks();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyCurrentSystemBars();
            if (root != null) root.requestApplyInsets();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (root != null) root.requestApplyInsets();
        applyCurrentSystemBars();
        if (metricsPromptView != null) {
            hideMetricsPrompt();
            scheduleMetricsPromptRetry(400L);
        }
    }

    @Override
    protected void onDestroy() {
        pageLoadSeq++;
        if (fileChooserCallback != null) {
            try { fileChooserCallback.onReceiveValue(null); } catch (Throwable ignored) {}
            fileChooserCallback = null;
        }
        runtime.removeListener(runtimeListener);
        if (root != null) {
            try { root.getViewTreeObserver().removeOnGlobalLayoutListener(imeLayoutListener); } catch (Throwable ignored) {}
        }
        if (localWebApp != null) {
            LocalWebAppView app = localWebApp;
            localWebApp = null;
            try { root.removeView(app); } catch (Throwable ignored) {}
            try { app.destroy(); } catch (Throwable ignored) {}
        }
        if (webView != null) {
            try {
                root.removeView(webView);
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
        dismissMetricsPromptAndCancel();
        onDestroyMetricsHooks();
        try { CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
