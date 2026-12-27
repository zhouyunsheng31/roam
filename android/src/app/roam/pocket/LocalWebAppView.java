package app.roam.pocket;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Independent full-screen WebView for one registered local Web app.
 *
 * Security boundary: this view has no Pi bridge (no WebMessageListener, no
 * JavaScript interface, no evaluateJavascript injection), never loads Pi's
 * owner/sign-in URL, and only allows its own registered origin in the main
 * frame/subresources (plus same-origin WebSocket and inline data/blob). Any
 * other local/loopback address is blocked; ordinary external http(s) links go
 * to the system browser, matching normal WebView link behaviour. Errors and
 * renderer crashes are handled here and never touch MainActivity's Pi state.
 *
 * The view itself is padded by the system-bar safe insets (so arbitrary Web
 * pages cannot be covered by the status bar / navigation bar / cutout); its
 * surface-coloured background fills the system-bar area. The Pi page below is
 * kept alive untouched, and closing this view reveals it again.
 */
public final class LocalWebAppView extends FrameLayout {
    public interface Listener {
        void onClosed(LocalWebAppView view);
    }

    private static final int COLOR_SURFACE = Color.parseColor("#F5F4EC");
    private static final int COLOR_ACCENT = Color.parseColor("#123A2C");
    private static final int COLOR_MUTED = Color.parseColor("#5B6B63");
    private static final int COLOR_SOFT = Color.parseColor("#DCE5E0");

    private final Activity activity;
    private final String origin;
    private final Listener listener;
    private WebView webView;
    private FrameLayout errorLayer;
    private TextView errorDetail;
    private String lastUrl;
    private boolean errorShowing = false;
    private boolean mainFrameFailed = false;
    private boolean closed = false;
    private boolean destroyed = false;
    private int safeLeft;
    private int safeTop;
    private int safeRight;
    private int safeBottom;

    public LocalWebAppView(Activity activity, String canonicalOrigin, Listener listener) {
        super(activity);
        if (activity == null) throw new IllegalArgumentException("activity");
        if (!LocalWebPolicy.isCanonicalAppOrigin(canonicalOrigin)) {
            throw new IllegalArgumentException("origin");
        }
        this.activity = activity;
        this.origin = canonicalOrigin;
        this.listener = listener;
        setBackgroundColor(COLOR_SURFACE);
        setClickable(true);
        setFocusable(true);
        buildErrorLayer();
        createWebView();
    }

    public String origin() {
        return origin;
    }

    public boolean isShowing() {
        return !destroyed && !closed && getParent() != null && getVisibility() == View.VISIBLE;
    }

    public boolean isClosed() {
        return closed || destroyed;
    }

    /** Applies the system-bar safe insets at the edge of this overlay's content. */
    public void setSafeInsets(int left, int top, int right, int bottom) {
        safeLeft = Math.max(0, left);
        safeTop = Math.max(0, top);
        safeRight = Math.max(0, right);
        safeBottom = Math.max(0, bottom);
        setPadding(safeLeft, safeTop, safeRight, safeBottom);
        requestLayout();
    }

    /** Loads an initial or requested app URL; only the registered origin is accepted. */
    public boolean openUrl(String url) {
        if (destroyed || closed) return false;
        if (url == null || !LocalWebPolicy.sameAppOrigin(url, origin)) return false;
        lastUrl = url;
        errorShowing = false;
        mainFrameFailed = false;
        if (errorLayer != null) errorLayer.setVisibility(View.GONE);
        if (webView == null) createWebView();
        if (webView == null) {
            showError("无法打开应用");
            return false;
        }
        webView.setVisibility(View.VISIBLE);
        try {
            webView.loadUrl(url);
        } catch (Throwable t) {
            showError("无法打开应用");
        }
        return true;
    }

    /** Hardware/gesture back: in-app history first, then close back to the Pi page. */
    public boolean handleBack() {
        if (destroyed || closed) return false;
        if (errorShowing) {
            if (webView != null && webView.canGoBack()) {
                hideError();
                try { webView.goBack(); } catch (Throwable ignored) {}
            } else {
                close();
            }
            return true;
        }
        if (webView != null && webView.canGoBack()) {
            try { webView.goBack(); } catch (Throwable ignored) { close(); }
            return true;
        }
        close();
        return true;
    }

    public void close() {
        if (closed || destroyed) return;
        closed = true;
        Listener l = listener;
        if (l != null) l.onClosed(this);
    }

    public void destroy() {
        if (destroyed) return;
        destroyed = true;
        closed = true;
        if (webView != null) {
            WebView wv = webView;
            webView = null;
            try { wv.stopLoading(); } catch (Throwable ignored) {}
            try { wv.setWebChromeClient(null); } catch (Throwable ignored) {}
            try { wv.setWebViewClient(new WebViewClient()); } catch (Throwable ignored) {}
            try { removeView(wv); } catch (Throwable ignored) {}
            try { wv.destroy(); } catch (Throwable ignored) {}
        }
        try { CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
        removeAllViews();
    }

    private void createWebView() {
        if (destroyed || webView != null) return;
        WebView wv = new WebView(activity);
        wv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wv.setBackgroundColor(Color.WHITE);
        wv.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(false);
        s.setAllowFileAccess(false);
        // Unlike the Pi page (which needs the system image picker), an
        // arbitrary local web app gets no content:// or file:// access.
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setGeolocationEnabled(false);
        s.setSaveFormData(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= 29) {
            try { s.setForceDark(WebSettings.FORCE_DARK_OFF); } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 33) {
            try { s.setAlgorithmicDarkeningAllowed(false); } catch (Throwable ignored) {}
        }
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(wv, false);

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                if (request != null) request.deny();
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin,
                                                           GeolocationPermissions.Callback callback) {
                if (callback != null) callback.invoke(origin, false, false);
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                // File chooser is Pi-only and explicitly denied for local web apps.
                if (filePathCallback != null) {
                    try { filePathCallback.onReceiveValue(null); } catch (Throwable ignored) {}
                }
                return true;
            }
        });

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request == null ? null : request.getUrl();
                if (uri == null) return true;
                String scheme = uri.getScheme();
                if ("about".equalsIgnoreCase(scheme)) return false;
                if (LocalWebPolicy.sameAppOrigin(uri.toString(), origin)) return false;
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    String host = uri.getHost();
                    // Never let an app navigate to Pi or another local service.
                    if (host == null || LocalWebPolicy.isLocalHost(host)) return true;
                    openExternal(uri);
                    return true;
                }
                // Block arbitrary schemes (file/content/javascript/intent/mailto/tel/...).
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request == null ? null : request.getUrl();
                if (uri == null) return blockedResponse();
                String scheme = uri.getScheme();
                if ("http".equalsIgnoreCase(scheme)) {
                    if (LocalWebPolicy.sameAppOrigin(uri.toString(), origin)) return null;
                    return blockedResponse();
                }
                if ("ws".equalsIgnoreCase(scheme) || "wss".equalsIgnoreCase(scheme)) {
                    // Same application gateway only; never Pi or another app/port.
                    if (LocalWebPolicy.sameAppWebSocket(uri.toString(), origin)) return null;
                    return blockedResponse();
                }
                if ("data".equalsIgnoreCase(scheme) || "blob".equalsIgnoreCase(scheme)
                        || "about".equalsIgnoreCase(scheme)) {
                    return null;
                }
                // content://, file:// and every other scheme are blocked.
                return blockedResponse();
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (view != webView || url == null) return;
                if (LocalWebPolicy.sameAppOrigin(url, origin)) {
                    lastUrl = url;
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (view != webView || url == null) return;
                if (LocalWebPolicy.sameAppOrigin(url, origin) && !mainFrameFailed) {
                    if (errorShowing) hideError();
                    view.setVisibility(View.VISIBLE);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (view != webView || request == null || !request.isForMainFrame()) return;
                int code = 0;
                try { code = error == null ? 0 : error.getErrorCode(); } catch (Throwable ignored) {}
                if (code == -3) return; // net::ERR_ABORTED: navigation cancelled, not a page failure
                Uri failed = request.getUrl();
                if (failed != null && LocalWebPolicy.sameAppOrigin(failed.toString(), origin)) {
                    lastUrl = failed.toString();
                }
                mainFrameFailed = true;
                showError("无法打开应用（错误 " + code + "）");
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                            WebResourceResponse response) {
                if (view != webView || request == null || !request.isForMainFrame()) return;
                int status = response == null ? 0 : response.getStatusCode();
                if (status < 400) return;
                Uri failed = request.getUrl();
                if (failed != null && LocalWebPolicy.sameAppOrigin(failed.toString(), origin)) {
                    lastUrl = failed.toString();
                }
                mainFrameFailed = true;
                showError("应用返回 HTTP " + status);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view != webView) return true;
                try {
                    removeView(view);
                    view.destroy();
                } catch (Throwable ignored) {}
                webView = null;
                mainFrameFailed = true;
                showError("应用页面渲染进程异常");
                return true;
            }
        });

        // The error layer sits above the WebView; adding the WebView at index
        // 0 keeps it below the already-added error overlay.
        addView(wv, 0);
        webView = wv;
    }

    private void buildErrorLayer() {
        errorLayer = new FrameLayout(activity);
        errorLayer.setBackgroundColor(COLOR_SURFACE);
        errorLayer.setClickable(true);
        errorLayer.setVisibility(View.GONE);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(28), dp(24), dp(28), dp(24));
        FrameLayout.LayoutParams boxLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        boxLp.gravity = Gravity.CENTER;
        box.setLayoutParams(boxLp);

        TextView title = new TextView(activity);
        title.setText("应用页面没能打开");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(COLOR_ACCENT);
        title.setGravity(Gravity.CENTER);
        box.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        errorDetail = new TextView(activity);
        errorDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        errorDetail.setTextColor(COLOR_MUTED);
        errorDetail.setGravity(Gravity.CENTER);
        errorDetail.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailLp.topMargin = dp(10);
        box.addView(errorDetail, detailLp);

        Button retry = makeButton("重试", COLOR_ACCENT, Color.WHITE);
        retry.setOnClickListener(v -> retryLoad());
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        retryLp.topMargin = dp(18);
        box.addView(retry, retryLp);

        Button back = makeButton("返回 Roam", COLOR_SOFT, COLOR_ACCENT);
        back.setOnClickListener(v -> close());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        backLp.topMargin = dp(10);
        box.addView(back, backLp);

        errorLayer.addView(box);
        addView(errorLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private Button makeButton(String text, int bg, int fg) {
        Button b = new Button(activity);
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

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }

    private void showError(String message) {
        if (destroyed || closed) return;
        errorShowing = true;
        if (errorDetail != null) {
            errorDetail.setText(TextUtils.isEmpty(message) ? "应用页面加载失败" : message);
        }
        if (webView != null) webView.setVisibility(View.GONE);
        if (errorLayer != null) {
            errorLayer.setVisibility(View.VISIBLE);
            errorLayer.bringToFront();
        }
    }

    private void hideError() {
        errorShowing = false;
        mainFrameFailed = false;
        if (errorLayer != null) errorLayer.setVisibility(View.GONE);
        if (webView != null) webView.setVisibility(View.VISIBLE);
    }

    private void retryLoad() {
        if (destroyed || closed) return;
        String target = lastUrl;
        if (target == null || !LocalWebPolicy.sameAppOrigin(target, origin)) return;
        mainFrameFailed = false;
        errorShowing = false;
        if (errorLayer != null) errorLayer.setVisibility(View.GONE);
        if (webView == null) createWebView();
        if (webView == null) {
            showError("无法重试打开应用");
            return;
        }
        webView.setVisibility(View.VISIBLE);
        try {
            webView.loadUrl(target);
        } catch (Throwable t) {
            showError("无法重试打开应用");
        }
    }

    private void openExternal(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            activity.startActivity(intent);
        } catch (Throwable ignored) {
            // No browser available: stay on the app page.
        }
    }

    private static WebResourceResponse blockedResponse() {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked", headers,
                new ByteArrayInputStream(new byte[0]));
    }
}
