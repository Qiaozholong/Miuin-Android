package dev.miuin.app;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.HttpAuthHandler;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.net.http.SslError;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Single-Activity WebView host for Miuin Android 0.9.0-preview03.
 *
 * Security invariants:
 * - Serves bundled assets strictly under https://miuin.local/ via explicit whitelist.
 * - Blocks all external network loads, file://, content://, popups, dialogs, and navigation.
 * - Exposes only window.MiuinHost bridge methods with strict parameter limits.
 * - Delegates all untrusted JS execution to isolated-process SandboxClient.
 * - Requires strict foreground single-use native approval before sending a command to the
 *   optional same-signature Miuin Runtime Binder service; contains no PRoot/rootfs/shell code.
 * - Keeps model API keys in native Android Keystore; WebView never sees endpoint credentials.
 * - Uses Android SAF for UTF-8 file import/export without requesting storage permissions.
 */
public class MainActivity extends Activity {

    static final String ALLOWED_SCHEME = "https";
    static final String ALLOWED_HOST = "miuin.local";
    static final String ENTRY_URL = "https://miuin.local/index.html";
    static final String PORTRAIT_PATH = "/portrait.html";

    static final int MAX_CODE_BYTES = 8 * 1024;
    static final int MAX_INPUT_BYTES = 64 * 1024;
    static final int MAX_OUTPUT_BYTES = 64 * 1024;
    static final int MAX_RESULT_ENVELOPE_BYTES = MAX_OUTPUT_BYTES + 1024;
    static final int MAX_ERROR_MESSAGE_CHARS = 300;
    static final int MAX_PATH_LENGTH = 256;
    static final int MAX_PATH_SEGMENTS = 10;
    static final int MAX_FILENAME_LENGTH = 120;

    private static final int BG_COLOR = 0xFF10182B;
    private static final int REQ_OPEN_DOCUMENT = 1001;
    private static final int REQ_CREATE_DOCUMENT = 1002;
    private static final int REQ_TOOL_IMPORT = 1004;
    private static final int REQ_TOOL_EXPORT = 1005;
    private static final int REQ_POLICY_SETTINGS = 1006;
    private static final long RENDER_CRASH_WINDOW_MS = 10000L;
    private static final long RENDER_CRASH_MAX_BACKOFF_MS = 3000L;

    private static final Pattern ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern SEGMENT_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");

    private static final String[] PICK_MIME_TYPES = new String[] {
            "text/csv",
            "text/comma-separated-values",
            "application/csv",
            "text/plain",
            "application/json",
            "text/json"
    };

    static final class MimeSpec {
        final String mimeType;
        final String encoding;
        final boolean isHtml;

        MimeSpec(String mimeType, String encoding, boolean isHtml) {
            this.mimeType = mimeType;
            this.encoding = encoding;
            this.isHtml = isHtml;
        }
    }

    private static final Map<String, MimeSpec> MIME_WHITELIST;
    static {
        Map<String, MimeSpec> m = new HashMap<String, MimeSpec>();
        m.put("html", new MimeSpec("text/html", "UTF-8", true));
        m.put("mjs", new MimeSpec("text/javascript", "UTF-8", false));
        m.put("js", new MimeSpec("text/javascript", "UTF-8", false));
        m.put("css", new MimeSpec("text/css", "UTF-8", false));
        m.put("json", new MimeSpec("application/json", "UTF-8", false));
        m.put("svg", new MimeSpec("image/svg+xml", "UTF-8", false));
        m.put("txt", new MimeSpec("text/plain", "UTF-8", false));
        m.put("png", new MimeSpec("image/png", null, false));
        m.put("jpg", new MimeSpec("image/jpeg", null, false));
        m.put("jpeg", new MimeSpec("image/jpeg", null, false));
        m.put("webp", new MimeSpec("image/webp", null, false));
        m.put("woff2", new MimeSpec("font/woff2", null, false));
        m.put("wav", new MimeSpec("audio/wav", null, false));
        m.put("mp3", new MimeSpec("audio/mpeg", null, false));
        m.put("ogg", new MimeSpec("audio/ogg", null, false));
        MIME_WHITELIST = Collections.unmodifiableMap(m);
    }

    private static final String CSP_HTML =
            "default-src 'self'; "
            + "script-src 'self' 'unsafe-inline'; "
            + "style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data: blob:; "
            + "media-src 'self' data: blob:; "
            + "font-src 'self' data:; "
            + "connect-src 'self' data:; "
            + "frame-src 'self'; "
            + "frame-ancestors 'self'; "
            + "object-src 'none'; "
            + "base-uri 'self'; "
            + "form-action 'self'";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService historyExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean runtimeBusy =
            new java.util.concurrent.atomic.AtomicBoolean();
    private Runnable deferredImport;
    private final ExecutorService modelExecutor = Executors.newSingleThreadExecutor();
    private final Object modelLock = new Object();

    private FrameLayout rootContainer;
    private WebView webView;
    private SandboxClient sandboxClient;
    private volatile RuntimeClient runtimeClient;
    private ToolRequestController toolController;
    private volatile WebTools webTools;
    private volatile String activeModelId = null;
    private volatile ModelClient.CancelToken activeModelToken = null;

    private boolean destroyed = false;
    private boolean isForeground = false;
    private boolean pendingWebViewRecreate = false;
    private int consecutiveRenderCrashes = 0;
    private long lastRenderCrashMs = 0L;

    // Single in-flight SAF dialog state (accessed on main thread only)
    private String pendingPickId = null;
    private String pendingSaveId = null;
    private byte[] pendingSaveBytes = null;

    // Single in-flight native tool SAF dialog / policy settings state (main thread only)
    private String pendingToolSafId = null;
    private int pendingToolSafKind = 0;
    private byte[] pendingToolSafExportBytes = null;
    private boolean policySettingsOpen = false;

    private final Runnable recreateWebViewTask = new Runnable() {
        @Override
        public void run() {
            pendingWebViewRecreate = false;
            if (destroyed) {
                return;
            }
            attachFreshWebView();
            if (isForeground && webView != null) {
                webView.onResume();
            }
        }
    };

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(BG_COLOR);
        setContentView(rootContainer);
        configureInsets(rootContainer);

        WebView.setWebContentsDebuggingEnabled(false);
        sandboxClient = new SandboxClient(getApplicationContext());
        runtimeClient = new RuntimeClient(getApplicationContext());
        webTools = new WebTools(this, runtimeClient, new WebTools.Callback() {
            @Override public void success(String id, String jsonObject) {
                mainHandler.post(() -> new AndroidToolHost().deliverSuccess(id, jsonObject));
            }
            @Override public void error(String id, String safeMessage) {
                mainHandler.post(() -> deliverErrorResult(id, safeMessage));
            }
        });
        toolController = new ToolRequestController(
                new AndroidToolHost(),
                new AndroidWorkspaceTransport(),
                new AndroidLegacyBackend(),
                new ToolRequestController.Repository() {
                    @Override
                    public ToolPolicy load() {
                        return PolicyStore.load(MainActivity.this);
                    }

                    @Override
                    public void save(ToolPolicy policy) {
                        PolicyStore.save(MainActivity.this, policy);
                    }
                });
        attachFreshWebView();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!destroyed && webView != null) {
            webView.resumeTimers();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (destroyed) {
            return;
        }
        isForeground = true;
        Runnable pendingImport = deferredImport;
        deferredImport = null;
        if (pendingImport != null) {
            pendingImport.run();
        }
        if (webView == null && !pendingWebViewRecreate) {
            attachFreshWebView();
        }
        if (toolController != null) {
            toolController.onHostResumed();
        }
        if (webView != null) {
            webView.resumeTimers();
            webView.onResume();
            try {
                webView.evaluateJavascript(
                        "(function(){if(typeof window.onMiuinHostResume==='function'){window.onMiuinHostResume();}})();",
                        null);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onPause() {
        if (webTools != null) webTools.pause();
        isForeground = false;
        if (toolController != null) {
            toolController.onActivityPaused();
        }
        if (webView != null) {
            webView.onPause();
        }
        super.onPause();
    }

    @Override
    public void onTopResumedActivityChanged(boolean isTopResumedActivity) {
        if (Build.VERSION.SDK_INT >= 29) {
            super.onTopResumedActivityChanged(isTopResumedActivity);
        }
        if (!isTopResumedActivity && toolController != null) {
            toolController.onActivityPaused();
        }
    }

    @Override
    protected void onStop() {
        isForeground = false;
        if (toolController != null) {
            toolController.onActivityPaused();
        }
        if (webView != null) {
            webView.pauseTimers();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (webTools != null) {
            webTools.close();
            webTools = null;
        }
        destroyed = true;
        isForeground = false;
        pendingWebViewRecreate = false;
        pendingPickId = null;
        pendingSaveId = null;
        pendingSaveBytes = null;
        pendingToolSafId = null;
        pendingToolSafKind = 0;
        pendingToolSafExportBytes = null;
        policySettingsOpen = false;

        if (toolController != null) {
            try {
                toolController.onActivityDestroyed();
            } catch (Throwable ignored) {
            }
            toolController = null;
        }

        mainHandler.removeCallbacksAndMessages(null);
        ioExecutor.shutdownNow();
        historyExecutor.shutdownNow();
        toolExecutor.shutdownNow();
        ModelClient.CancelToken token = activeModelToken;
        if (token != null) {
            try {
                token.cancel();
            } catch (Throwable ignored) {
            }
        }
        activeModelToken = null;
        activeModelId = null;
        modelExecutor.shutdownNow();
        RuntimeClient rc = runtimeClient;
        runtimeClient = null;
        if (rc != null) {
            try {
                rc.close();
            } catch (Throwable ignored) {
            }
        }

        if (sandboxClient != null) {
            try {
                sandboxClient.close();
            } catch (Throwable ignored) {
            }
            sandboxClient = null;
        }

        detachAndDestroyWebView(webView);
        webView = null;
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void configureInsets(View target) {
        if (Build.VERSION.SDK_INT >= 30) {
            // AppTheme controls bar icons. Some devices require an installed DecorView.
            getWindow().setDecorFitsSystemWindows(false);
            target.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    Insets sys = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    Insets ime = insets.getInsets(WindowInsets.Type.ime());
                    int bottom = Math.max(sys.bottom, ime.bottom);
                    v.setPadding(sys.left, sys.top, sys.right, bottom);
                    return WindowInsets.CONSUMED;
                }
            });
            target.requestApplyInsets();
        } else {
            target.setFitsSystemWindows(true);
        }
    }

    // -------------------------------------------------------------------------
    // WebView Setup & Offline Hardening
    // -------------------------------------------------------------------------

    @SuppressWarnings("deprecation")
    private void attachFreshWebView() {
        if (destroyed || rootContainer == null) {
            return;
        }
        resetToolSession();
        detachAndDestroyWebView(webView);
        webView = null;

        final WebView next = new WebView(this);
        next.setBackgroundColor(BG_COLOR);
        next.setOverScrollMode(View.OVER_SCROLL_NEVER);

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(false);
        cookieManager.setAcceptThirdPartyCookies(next, false);

        WebSettings settings = next.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setBlockNetworkLoads(true);
        settings.setLoadsImagesAutomatically(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setDomStorageEnabled(false);
        settings.setDatabaseEnabled(false);
        settings.setGeolocationEnabled(false);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSafeBrowsingEnabled(false);
        settings.setSaveFormData(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);

        next.addJavascriptInterface(new MiuinHostBridge(), "MiuinHost");

        next.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                // Blocked: all exports must use MiuinHost.save via SAF.
            }
        });

        next.setWebChromeClient(new StrictWebChromeClient());
        next.setWebViewClient(new StrictWebViewClient());

        rootContainer.removeAllViews();
        rootContainer.addView(
                next,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
        webView = next;
        next.loadUrl(ENTRY_URL);
    }

    private void resetToolSession() {
        if (webTools != null) webTools.pause();
        policySettingsOpen = false;
        deferredImport = null;
        if (toolController != null) {
            toolController.onPageNavigationOrReset();
        }
        String pickId = pendingPickId;
        pendingPickId = null;
        String saveId = pendingSaveId;
        pendingSaveId = null;
        pendingSaveBytes = null;
        if (pickId != null) {
            deliverErrorResult(pickId, "页面已重置，已取消文件操作。");
        }
        if (saveId != null) {
            deliverErrorResult(saveId, "页面已重置，已取消文件操作。");
        }
        pendingToolSafId = null;
        pendingToolSafKind = 0;
        pendingToolSafExportBytes = null;
    }

    private void detachAndDestroyWebView(WebView target) {
        if (target == null) {
            return;
        }
        try {
            target.stopLoading();
        } catch (Throwable ignored) {
        }
        try {
            target.removeJavascriptInterface("MiuinHost");
        } catch (Throwable ignored) {
        }
        try {
            target.setWebChromeClient(new WebChromeClient());
        } catch (Throwable ignored) {
        }
        try {
            target.setWebViewClient(new WebViewClient());
        } catch (Throwable ignored) {
        }
        try {
            ViewParent parent = target.getParent();
            if (parent instanceof ViewGroup) {
                ((ViewGroup) parent).removeView(target);
            }
        } catch (Throwable ignored) {
        }
        try {
            target.destroy();
        } catch (Throwable ignored) {
        }
    }

    private void handleRenderProcessGone(WebView crashedView) {
        if (crashedView == webView) {
            webView = null;
            resetToolSession();
        }
        detachAndDestroyWebView(crashedView);
        if (destroyed) {
            return;
        }

        long now = SystemClock.elapsedRealtime();
        if (lastRenderCrashMs > 0L && (now - lastRenderCrashMs) < RENDER_CRASH_WINDOW_MS) {
            consecutiveRenderCrashes++;
        } else {
            consecutiveRenderCrashes = 1;
        }
        lastRenderCrashMs = now;

        long delayMs = consecutiveRenderCrashes <= 1
                ? 0L
                : Math.min(RENDER_CRASH_MAX_BACKOFF_MS, (long) consecutiveRenderCrashes * 300L);

        mainHandler.removeCallbacks(recreateWebViewTask);
        pendingWebViewRecreate = true;
        if (delayMs > 0L) {
            mainHandler.postDelayed(recreateWebViewTask, delayMs);
        } else {
            mainHandler.post(recreateWebViewTask);
        }
    }

    private final class StrictWebChromeClient extends WebChromeClient {
        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture,
                                      android.os.Message resultMsg) {
            return false;
        }

        @Override
        public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
            if (result != null) {
                result.cancel();
            }
            return true;
        }

        @Override
        public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
            if (result != null) {
                result.cancel();
            }
            return true;
        }

        @Override
        public boolean onJsPrompt(WebView view, String url, String message, String defaultValue,
                                  JsPromptResult result) {
            if (result != null) {
                result.cancel();
            }
            return true;
        }

        @Override
        public boolean onJsBeforeUnload(WebView view, String url, String message, JsResult result) {
            if (result != null) {
                result.cancel();
            }
            return true;
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            if (request != null) {
                request.deny();
            }
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(
                String origin, GeolocationPermissions.Callback callback) {
            if (callback != null) {
                callback.invoke(origin, false, false);
            }
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback,
                                         FileChooserParams fileChooserParams) {
            return false;
        }
    }

    private final class StrictWebViewClient extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (request != null && !request.isForMainFrame()) {
                Uri uri = request.getUrl();
                if (uri != null && isAllowedPortraitSubframe(
                        uri.getScheme(),
                        uri.getUserInfo(),
                        uri.getHost(),
                        uri.getPort(),
                        uri.getEncodedPath())) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (request == null || request.getUrl() == null) {
                return buildEmptyResponse(403, "Forbidden");
            }
            String method = request.getMethod();
            if (method == null
                    || (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method))) {
                return buildEmptyResponse(403, "Forbidden");
            }

            Uri uri = request.getUrl();
            String assetPath = resolveWhitelistedAssetPath(
                    uri.getScheme(),
                    uri.getUserInfo(),
                    uri.getHost(),
                    uri.getPort(),
                    uri.getEncodedPath());
            if (assetPath == null) {
                return buildEmptyResponse(403, "Forbidden");
            }

            MimeSpec mime = mimeForAssetPath(assetPath);
            if (mime == null) {
                return buildEmptyResponse(403, "Forbidden");
            }

            try {
                InputStream stream = getAssets().open(assetPath);
                Map<String, String> headers = buildResponseHeaders(mime.isHtml);
                if ("HEAD".equalsIgnoreCase(method)) {
                    closeQuietly(stream);
                    return new WebResourceResponse(
                            mime.mimeType,
                            mime.encoding,
                            200,
                            "OK",
                            headers,
                            new ByteArrayInputStream(new byte[0]));
                }
                return new WebResourceResponse(
                        mime.mimeType,
                        mime.encoding,
                        200,
                        "OK",
                        headers,
                        stream);
            } catch (IOException e) {
                return buildEmptyResponse(404, "Not Found");
            }
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            if (destroyed || view != webView) {
                return;
            }
            resetToolSession();
            if (url == null || !url.startsWith("https://miuin.local/")) {
                view.stopLoading();
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (!destroyed && view == webView) {
                consecutiveRenderCrashes = 0;
            }
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
            if (handler != null) {
                handler.cancel();
            }
        }

        @Override
        public void onReceivedHttpAuthRequest(WebView view, HttpAuthHandler handler,
                                              String host, String realm) {
            if (handler != null) {
                handler.cancel();
            }
        }

        @Override
        public void onReceivedClientCertRequest(WebView view,
                                                android.webkit.ClientCertRequest request) {
            if (request != null) {
                request.cancel();
            }
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            if (destroyed || view != webView) {
                detachAndDestroyWebView(view);
                return true;
            }
            handleRenderProcessGone(view);
            return true;
        }
    }

    private static Map<String, String> buildResponseHeaders(boolean isHtml) {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Cache-Control", "no-store");
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Referrer-Policy", "no-referrer");
        headers.put("Cross-Origin-Resource-Policy", "same-origin");
        headers.put("X-Frame-Options", "SAMEORIGIN");
        if (isHtml) {
            headers.put("Content-Security-Policy", CSP_HTML);
        }
        return headers;
    }

    private static WebResourceResponse buildEmptyResponse(int statusCode, String reasonPhrase) {
        return new WebResourceResponse(
                "text/plain",
                "UTF-8",
                statusCode,
                reasonPhrase,
                buildResponseHeaders(false),
                new ByteArrayInputStream(new byte[0]));
    }

    // -------------------------------------------------------------------------
    // window.MiuinHost JS Bridge (5 async void String-only methods)
    // -------------------------------------------------------------------------

    void evaluateWebSettingsChange() {
        if (!destroyed && webView != null) {
            webView.evaluateJavascript("if(typeof window.onMiuinHostResume==='function')window.onMiuinHostResume()", null);
        }
    }

    private void preferencesIO(final String id, final String json, final boolean save) {
        if (!isValidId(id) || !id.startsWith("prefs-") || destroyed) return;
        historyExecutor.execute(() -> {
            try {
                String value;
                if (save) {
                    HistoryStore.PREFERENCES.write(this, json);
                    value = "true";
                } else {
                    value = MiniJson.quote(HistoryStore.PREFERENCES.read(this));
                }
                final String payload = value;
                mainHandler.post(() -> new AndroidToolHost().deliverSuccess(id, payload));
            } catch (Exception e) {
                mainHandler.post(() -> deliverErrorResult(id, save ? "保存助手设置失败。" : "读取助手设置失败。"));
            }
        });
    }

    private final class MiuinHostBridge {
        @JavascriptInterface public void preferencesLoad(String id) {
            preferencesIO(id, null, false);
        }

        @JavascriptInterface public void preferencesSave(String id, String json) {
            preferencesIO(id, json, true);
        }

        @JavascriptInterface public boolean webEnabled() {
            WebTools tools = webTools;
            return tools != null && tools.enabled();
        }

        @JavascriptInterface public String webState() {
            WebTools tools = webTools;
            return tools == null ? "{}" : tools.state().json();
        }

        @JavascriptInterface public void toggleWeb() {
            mainHandler.post(() -> {
                if (webTools != null && activeModelId == null && new AndroidToolHost().isForegroundForNewApproval()) {
                    webTools.toggle();
                }
            });
        }

        @JavascriptInterface public void openWebSettings() {
            mainHandler.post(() -> {
                if (webTools != null && activeModelId == null && new AndroidToolHost().isForegroundForNewApproval()) {
                    webTools.settings();
                }
            });
        }

        @JavascriptInterface public void openSource(String url) {
            if (url == null || url.length() > 4096) return;
            mainHandler.post(() -> {
                if (!new AndroidToolHost().isForegroundForNewApproval()) return;
                try {
                    java.net.URI uri = new java.net.URI(url);
                    if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                            || uri.getRawUserInfo() != null) return;
                    String target = uri.toASCIIString();
                    new android.app.AlertDialog.Builder(MainActivity.this)
                            .setTitle("在外部浏览器打开来源？")
                            .setMessage(target)
                            .setNegativeButton("取消", null)
                            .setPositiveButton("打开", (dialog, which) -> {
                                if (!isForeground || destroyed) return;
                                try {
                                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(target))
                                            .addCategory(Intent.CATEGORY_BROWSABLE));
                                } catch (RuntimeException e) {
                                    notifyHostNotice("无法打开来源链接。");
                                }
                            }).show();
                } catch (java.net.URISyntaxException ignored) {
                    notifyHostNotice("来源链接无效。");
                }
            });
        }


        @JavascriptInterface
        public void run(final String id, final String code, final String inputJson) {
            if (!isValidId(id)) {
                return;
            }
            if (code == null || code.trim().isEmpty()) {
                postErrorResult(id, "脚本代码不能为空。");
                return;
            }
            if (exceedsUtf8Bytes(code, MAX_CODE_BYTES)) {
                postErrorResult(id, "脚本代码超过 8 KiB UTF-8 限制。");
                return;
            }
            if (inputJson == null || inputJson.trim().isEmpty()) {
                postErrorResult(id, "输入 JSON 不能为空。");
                return;
            }
            if (exceedsUtf8Bytes(inputJson, MAX_INPUT_BYTES)) {
                postErrorResult(id, "输入 JSON 超过 64 KiB UTF-8 限制。");
                return;
            }

            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    final SandboxClient client = sandboxClient;
                    if (client == null) {
                        deliverErrorResult(id, "沙盒服务尚未就绪，请稍后重试。");
                        return;
                    }

                    final AtomicBoolean delivered = new AtomicBoolean(false);
                    try {
                        client.run(id, code, inputJson, new ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String rawResultJson) {
                                if (!delivered.compareAndSet(false, true)) {
                                    return;
                                }
                                final String safeJson = sanitizeSandboxResultJson(rawResultJson);
                                postValidatedResult(id, safeJson);
                            }
                        });
                    } catch (Throwable t) {
                        if (delivered.compareAndSet(false, true)) {
                            deliverErrorResult(id, "调用受限沙盒失败，请重试。");
                        }
                    }
                }
            });
        }

        @JavascriptInterface
        public void linux(final String id, final String command) {
            if (!isValidId(id)) {
                return;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    ToolRequestController controller = toolController;
                    if (controller == null) {
                        deliverErrorResult(id, "工具权限模块尚未就绪，请稍后重试。");
                        return;
                    }
                    controller.handleLegacyLinux(id, command);
                }
            });
        }

        @JavascriptInterface
        public void toolRequest(final String id, final String sessionId, final String tool,
                                final String argsJson) {
            if (!isValidId(id)) {
                return;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    ToolRequestController controller = toolController;
                    if (controller == null) {
                        deliverErrorResult(id, "工具权限模块尚未就绪，请稍后重试。");
                        return;
                    }
                    if ("web_search".equals(tool) || "web_fetch".equals(tool)
                            || "download_file".equals(tool)) {
                        if (!ToolCatalog.isValidToolId(id) || !ToolCatalog.isValidSessionId(sessionId)
                                || argsJson == null || exceedsUtf8Bytes(argsJson, 16384)
                                || webTools == null || !new AndroidToolHost().isForegroundForNewApproval()) {
                            deliverErrorResult(id, "联网工具请求无效或当前不可用。");
                            return;
                        }
                        webTools.request(id, sessionId, tool, argsJson);
                        return;
                    }
                    if (ToolCatalog.SESSION_CHANGED.equals(tool) && webTools != null) webTools.pause();
                    controller.handleToolRequest(id, sessionId, tool, argsJson);
                }
            });
        }

        @JavascriptInterface
        public void cancel(final String id) {
            if (!isValidId(id)) {
                return;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    if (ToolCatalog.isValidToolId(id)
                            || LinuxApprovalPolicy.isValidLinuxId(id)) {
                        ToolRequestController controller = toolController;
                        if (controller != null) {
                            if (webTools != null) webTools.cancel(id);
                            controller.handleCancel(id);
                        }
                        return;
                    }
                    if (id.startsWith("model-")) {
                        cancelModelInternal(id);
                        return;
                    }
                    if (sandboxClient == null) {
                        return;
                    }
                    try {
                        sandboxClient.cancel(id);
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void pick(final String id) {
            if (!isValidId(id)) {
                return;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    startPickDocument(id);
                }
            });
        }

        @JavascriptInterface
        public void save(final String id, final String name, final String text) {
            if (!isValidId(id)) {
                return;
            }
            final String safeName = sanitizeFileName(name, "");
            if (safeName.isEmpty()) {
                postErrorResult(id, "导出文件名无效。");
                return;
            }
            if (text == null) {
                postErrorResult(id, "导出内容不能为空。");
                return;
            }
            if (exceedsUtf8Bytes(text, MAX_INPUT_BYTES)) {
                postErrorResult(id, "导出文本超过 64 KiB UTF-8 限制。");
                return;
            }
            final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    startCreateDocument(id, safeName, bytes);
                }
            });
        }

        @JavascriptInterface
        public void runtimeStatus(final String id) {
            if (!isValidId(id)) {
                return;
            }
            final RuntimeClient client = runtimeClient;
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    RuntimeClient.RuntimeStatus status;
                    if (client == null) {
                        status = new RuntimeClient.RuntimeStatus(
                                "error", "Miuin Runtime 客户端尚未就绪。",
                                false, false, false, false, "", 0, 0, 0, "");
                    } else {
                        try {
                            status = client.probe();
                        } catch (Throwable t) {
                            status = new RuntimeClient.RuntimeStatus(
                                    "error", "检测 Miuin Runtime 状态失败，请重新检测。",
                                    true, true, false, false, "", 0, 0, 0, "");
                        }
                    }
                    try {
                        JSONObject result = new JSONObject();
                        result.put("ok", true);
                        result.put("value", status.toJson());
                        postValidatedResult(id, result.toString());
                    } catch (JSONException e) {
                        postErrorResult(id, "构造 Runtime 状态结果失败。");
                    }
                }
            });
        }

        @JavascriptInterface
        public void modelStatus(final String id) {
            if (!isValidId(id)) {
                return;
            }
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        ModelConfigStore.Config c = ModelConfigStore.load(MainActivity.this);
                        boolean ready = ModelConfigStore.isReady(MainActivity.this);
                        JSONObject value = new JSONObject();
                        value.put("ready", ready);
                        value.put("enabled", c.enabled);
                        value.put("hasKey", c.hasKey);
                        value.put("model", c.model);
                        value.put("maxTokens", c.maxTokens);
                        String host = "";
                        if (!c.baseUrl.isEmpty()) {
                            try {
                                java.net.URI uri = new java.net.URI(
                                        ModelEndpoint.normalizeBaseUrl(c.baseUrl));
                                host = uri.getHost() == null ? "" : uri.getHost();
                            } catch (Throwable ignored) {
                            }
                        }
                        value.put("host", host);
                        JSONObject result = new JSONObject();
                        result.put("ok", true);
                        result.put("value", value);
                        postValidatedResult(id, result.toString());
                    } catch (Throwable t) {
                        postErrorResult(id, "读取模型设置状态失败。");
                    }
                }
            });
        }

        @JavascriptInterface
        public void openSettings() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (!new AndroidToolHost().isForegroundForNewApproval() || runtimeBusy.get()) {
                        return;
                    }
                    try {
                        Intent intent = new Intent(MainActivity.this, SettingsActivity.class);
                        ToolRequestController controller = toolController;
                        intent.putExtra(SettingsActivity.EXTRA_SESSION_GRANTS_JSON,
                                controller != null ? controller.sessionGrantsJson() : "{}");
                        policySettingsOpen = true;
                        startActivityForResult(intent, REQ_POLICY_SETTINGS);
                    } catch (Throwable t) {
                        policySettingsOpen = false;
                        notifyHostNotice("无法打开模型设置页，请稍后重试。");
                    }
                }
            });
        }

        @JavascriptInterface
        public void openRuntime() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    try {
                        Intent intent = new Intent();
                        intent.setClassName(
                                RuntimeProtocol.RUNTIME_PACKAGE,
                                RuntimeProtocol.RUNTIME_ACTIVITY_CLASS);
                        startActivity(intent);
                    } catch (Throwable t) {
                        notifyHostNotice("未能打开 Miuin Runtime，请确认已安装同源 Runtime 后重新检测。");
                    }
                }
            });
        }

        @JavascriptInterface
        public void modelAsk(final String id, final String requestJson) {
            submitModel(id, requestJson, null);
        }

        @JavascriptInterface
        public void summaryAsk(final String id, final String requestJson) {
            mainHandler.post(() -> {
                if (!isValidId(id) || !id.startsWith("model-")) return;
                if (!new AndroidToolHost().isForegroundForNewApproval()) {
                    deliverModelError(id, "请返回前台后再尝试。");
                    return;
                }
                ModelConfigStore.Config cfg = ModelConfigStore.summaryConfig(MainActivity.this);
                if (cfg == null) cfg = ModelConfigStore.load(MainActivity.this);
                final ModelConfigStore.Config chosen = cfg;
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("生成模型摘要？")
                        .setMessage("将向 " + chosen.baseUrl + " 的 " + chosen.model
                                + " 发送所选对话，可能产生费用。")
                        .setPositiveButton("发送", (dialog, which) -> {
                            if (!isForeground || destroyed) {
                                deliverModelError(id, "已取消摘要。");
                                return;
                            }
                            submitModel(id, requestJson, chosen);
                        })
                        .setNegativeButton("取消", (dialog, which) -> deliverModelError(id, "已取消摘要。"))
                        .setOnCancelListener(dialog -> deliverModelError(id, "已取消摘要。")).show();
            });
        }

        private void submitModel(final String id, final String requestJson, final ModelConfigStore.Config summary) {
            if (!isValidId(id) || !id.startsWith("model-")) {
                return;
            }
            if (requestJson == null || exceedsUtf8Bytes(requestJson, ModelClient.MAX_REQUEST_JSON_BYTES)) {
                deliverModelError(id, "模型请求内容无效或超过 256 KiB 限制。");
                return;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    if (!ModelConfigStore.isReady(MainActivity.this)) {
                        deliverModelError(id,
                                "尚未启用或未配置模型服务，当前为离线 Mock。请打开「模型设置」配置 HTTPS 服务与密钥。");
                        return;
                    }
                    synchronized (modelLock) {
                        if (activeModelId != null) {
                            deliverModelError(id, "已有模型请求正在进行，请稍候或先取消。");
                            return;
                        }
                        activeModelId = id;
                        activeModelToken = new ModelClient.CancelToken();
                    }
                    final ModelClient.CancelToken token = activeModelToken;
                    modelExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                ModelConfigStore.Config cfg = summary != null ? summary : ModelConfigStore.load(MainActivity.this);
                                String apiKey = cfg.enabled ? ModelConfigStore.keyFor(MainActivity.this, cfg) : null;
                                if (apiKey == null || apiKey.isEmpty()) {
                                    deliverModelError(id, "读取已保存的 API Key 失败，请在设置中重新保存。");
                                    return;
                                }
                                boolean nativeWeb = summary == null && WebTools.state(MainActivity.this, cfg).nativeWeb;
                                ModelClient.Config mc = new ModelClient.Config(
                                        cfg.baseUrl, cfg.model, cfg.maxTokens, cfg.profile, nativeWeb);
                                ModelClient client = new ModelClient();
                                ModelClient.Response resp = client.request(
                                        mc, requestJson, apiKey,
                                        new ModelClient.Listener() {
                                            @Override
                                            public void onReasoning(String text) {
                                                deliverModelEvent(id, "{\"type\":\"reasoning\",\"text\":" + MiniJson.quote(text) + "}");
                                            }
                                            @Override
                                            public void onDelta(String text) {
                                                deliverModelEvent(id,
                                                        "{\"type\":\"delta\",\"text\":"
                                                                + MiniJson.quote(text) + "}");
                                            }
                                        },
                                        token);
                                ProfileStore.account(MainActivity.this, cfg.profile, resp);
                                deliverModelEvent(id,
                                        "{\"type\":\"done\",\"response\":" + resp.toJsJson() + "}");
                            } catch (ModelClient.CancelledException e) {
                                deliverModelEvent(id,
                                        "{\"type\":\"cancelled\",\"error\":"
                                                + MiniJson.quote("已取消本次模型请求。") + "}");
                            } catch (ModelClient.ModelException e) {
                                if (token != null && token.isCancelled()) {
                                    deliverModelEvent(id,
                                            "{\"type\":\"cancelled\",\"error\":"
                                                    + MiniJson.quote("已取消本次模型请求。") + "}");
                                } else {
                                    deliverModelError(id, e.userMessage);
                                }
                            } catch (Throwable t) {
                                if (token != null && token.isCancelled()) {
                                    deliverModelEvent(id,
                                            "{\"type\":\"cancelled\",\"error\":"
                                                    + MiniJson.quote("已取消本次模型请求。") + "}");
                                } else {
                                    deliverModelError(id, "模型请求失败，请稍后重试。");
                                }
                            } finally {
                                synchronized (modelLock) {
                                    if (id.equals(activeModelId)) {
                                        activeModelId = null;
                                        activeModelToken = null;
                                    }
                                }
                            }
                        }
                    });
                }
            });
        }

        @JavascriptInterface
        public void modelCancel(final String id) {
            if (!isValidId(id) || !id.startsWith("model-")) {
                return;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    cancelModelInternal(id);
                }
            });
        }

        @JavascriptInterface
        public void historyLoad(final String id) {
            if (!HistoryCodec.isValidId(id)) {
                return;
            }
            historyExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    try {
                        String value = HistoryStore.load(MainActivity.this);
                        JSONObject result = new JSONObject();
                        result.put("ok", true);
                        result.put("value", value == null ? "" : value);
                        deliverHistoryResult(id, result.toString());
                    } catch (Throwable t) {
                        deliverHistoryResult(id, buildErrorResultJson("读取历史记录失败，请重试。"));
                    }
                }
            });
        }

        @JavascriptInterface
        public void historySave(final String id, final String jsonString) {
            if (!HistoryCodec.isValidId(id)) {
                return;
            }
            if (jsonString == null || jsonString.isEmpty()) {
                deliverHistoryResult(id, buildErrorResultJson("历史记录内容不能为空。"));
                return;
            }
            try {
                HistoryCodec.validate(jsonString);
            } catch (IllegalArgumentException e) {
                String message = e.getMessage() == null || e.getMessage().trim().isEmpty()
                        ? "历史记录格式无效。" : e.getMessage();
                deliverHistoryResult(id, buildErrorResultJson(message));
                return;
            }
            historyExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    try {
                        HistoryStore.save(MainActivity.this, jsonString);
                        JSONObject result = new JSONObject();
                        result.put("ok", true);
                        result.put("value", true);
                        deliverHistoryResult(id, result.toString());
                    } catch (Throwable t) {
                        deliverHistoryResult(id, buildErrorResultJson("保存历史记录失败，请重试。"));
                    }
                }
            });
        }
    }

    private void cancelModelInternal(String id) {
        synchronized (modelLock) {
            if (id != null && id.equals(activeModelId) && activeModelToken != null) {
                try {
                    activeModelToken.cancel();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void deliverModelError(String id, String message) {
        String safe = (message == null || message.trim().isEmpty())
                ? "模型请求失败，请稍后重试。" : message.trim();
        if (safe.length() > MAX_ERROR_MESSAGE_CHARS) {
            safe = safe.substring(0, MAX_ERROR_MESSAGE_CHARS);
        }
        deliverModelEvent(id, "{\"type\":\"error\",\"error\":" + MiniJson.quote(safe) + "}");
    }

    private void deliverModelEvent(final String id, final String eventJson) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed || webView == null || !isValidId(id) || eventJson == null) {
                    return;
                }
                String script = "(function(){if(typeof window.onMiuinModelEvent==='function'){"
                        + "window.onMiuinModelEvent("
                        + escapeJsString(id) + ",JSON.parse(" + escapeJsString(eventJson)
                        + "));}})();";
                try {
                    webView.evaluateJavascript(script, null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void deliverHistoryResult(final String id, final String resultJson) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed || webView == null || !HistoryCodec.isValidId(id)
                        || resultJson == null) {
                    return;
                }
                String script = buildHistoryCallbackScript(id, resultJson);
                if (script == null) {
                    return;
                }
                try {
                    webView.evaluateJavascript(script, null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void notifyHostNotice(final String message) {
        final String safe = message == null ? "" : message;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed || webView == null) {
                    return;
                }
                String eventJson = "{\"type\":\"notice\",\"message\":" + MiniJson.quote(safe) + "}";
                String script = "(function(){if(typeof window.onMiuinHostNotice==='function'){"
                        + "window.onMiuinHostNotice(JSON.parse(" + escapeJsString(eventJson)
                        + "));}})();";
                try {
                    webView.evaluateJavascript(script, null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    // -------------------------------------------------------------------------
    // SAF File Import & Export (No Storage Permissions)
    // -------------------------------------------------------------------------

    @SuppressWarnings("deprecation")
    private void startPickDocument(String id) {
        if (destroyed) {
            return;
        }
        if (pendingPickId != null || pendingSaveId != null || pendingToolSafId != null) {
            deliverErrorResult(id, "已有文件操作正在进行，请先完成当前操作。");
            return;
        }

        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, PICK_MIME_TYPES);

        pendingPickId = id;
        try {
            startActivityForResult(intent, REQ_OPEN_DOCUMENT);
        } catch (ActivityNotFoundException e) {
            pendingPickId = null;
            deliverErrorResult(id, "当前设备未找到系统文件选择器。");
        } catch (Throwable t) {
            pendingPickId = null;
            deliverErrorResult(id, "无法打开系统文件选择器。");
        }
    }

    @SuppressWarnings("deprecation")
    private void startCreateDocument(String id, String safeName, byte[] utf8Bytes) {
        if (destroyed) {
            return;
        }
        if (pendingPickId != null || pendingSaveId != null || pendingToolSafId != null) {
            deliverErrorResult(id, "已有文件操作正在进行，请先完成当前操作。");
            return;
        }

        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(exportMimeForFileName(safeName));
        intent.putExtra(Intent.EXTRA_TITLE, safeName);

        pendingSaveId = id;
        pendingSaveBytes = utf8Bytes;
        try {
            startActivityForResult(intent, REQ_CREATE_DOCUMENT);
        } catch (ActivityNotFoundException e) {
            pendingSaveId = null;
            pendingSaveBytes = null;
            deliverErrorResult(id, "当前设备未找到系统文件导出面板。");
        } catch (Throwable t) {
            pendingSaveId = null;
            pendingSaveBytes = null;
            deliverErrorResult(id, "无法打开系统文件导出面板。");
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (destroyed) {
            return;
        }

        if (requestCode == REQ_OPEN_DOCUMENT) {
            final String id = pendingPickId;
            pendingPickId = null;
            if (id == null) {
                return;
            }
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                deliverErrorResult(id, "已取消选择文件。");
                return;
            }
            final Uri uri = data.getData();
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    handlePickedUriOnIo(id, uri);
                }
            });
            return;
        }

        if (requestCode == REQ_CREATE_DOCUMENT) {
            final String id = pendingSaveId;
            final byte[] bytes = pendingSaveBytes;
            pendingSaveId = null;
            pendingSaveBytes = null;
            if (id == null) {
                return;
            }
            if (resultCode != RESULT_OK || data == null || data.getData() == null || bytes == null) {
                deliverErrorResult(id, "已取消导出文件。");
                return;
            }
            final Uri uri = data.getData();
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    handleSaveUriOnIo(id, uri, bytes);
                }
            });
            return;
        }

        if (requestCode == REQ_POLICY_SETTINGS) {
            policySettingsOpen = false;
            String revoked = data != null
                    ? data.getStringExtra(SettingsActivity.EXTRA_REVOKED_SESSION_TOOLS) : "";
            boolean clearAll = data != null
                    && data.getBooleanExtra(SettingsActivity.EXTRA_CLEAR_SESSION_GRANTS, false);
            ToolRequestController controller = toolController;
            if (controller != null) {
                controller.onPolicySettingsClosed(revoked, clearAll);
            }
            return;
        }

        if (requestCode == REQ_TOOL_IMPORT) {
            final String id = pendingToolSafId;
            pendingToolSafId = null;
            pendingToolSafKind = 0;
            if (id == null) {
                return;
            }
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                ToolRequestController controller = toolController;
                if (controller != null) {
                    controller.onSafCancelled(id, "已取消选择文件。");
                }
                return;
            }
            final Uri uri = data.getData();
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    handleToolImportUriOnIo(id, uri);
                }
            });
            return;
        }

        if (requestCode == REQ_TOOL_EXPORT) {
            final String id = pendingToolSafId;
            final byte[] bytes = pendingToolSafExportBytes;
            pendingToolSafId = null;
            pendingToolSafKind = 0;
            pendingToolSafExportBytes = null;
            if (id == null) {
                return;
            }
            if (resultCode != RESULT_OK || data == null || data.getData() == null
                    || bytes == null) {
                ToolRequestController controller = toolController;
                if (controller != null) {
                    controller.onSafCancelled(id, "已取消导出文件。");
                }
                return;
            }
            final Uri uri = data.getData();
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    handleToolExportUriOnIo(id, uri, bytes);
                }
            });
        }
    }

    private void handlePickedUriOnIo(String id, Uri uri) {
        if (destroyed) {
            return;
        }
        ContentResolver resolver = getContentResolver();
        String rawName = null;
        long reportedSize = -1L;

        Cursor cursor = null;
        try {
            cursor = resolver.query(
                    uri,
                    new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE },
                    null,
                    null,
                    null);
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    rawName = cursor.getString(nameIdx);
                }
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    reportedSize = cursor.getLong(sizeIdx);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(cursor);
        }

        String displayName = sanitizeFileName(rawName, "imported.txt");
        String mimeType = null;
        try {
            mimeType = resolver.getType(uri);
        } catch (Throwable ignored) {
        }

        if (!isAllowedImportFileName(displayName, mimeType)) {
            postErrorResult(id, "仅支持导入 UTF-8 编码的 CSV、TXT 或 JSON 文件。");
            return;
        }

        if (reportedSize > MAX_INPUT_BYTES) {
            postErrorResult(id, "所选文件超过 64 KiB UTF-8 限制。");
            return;
        }

        byte[] data;
        InputStream in = null;
        try {
            in = resolver.openInputStream(uri);
            if (in == null) {
                postErrorResult(id, "无法读取所选文件。");
                return;
            }
            data = readStreamBounded(in, MAX_INPUT_BYTES);
            if (data == null) {
                postErrorResult(id, "所选文件超过 64 KiB UTF-8 限制。");
                return;
            }
        } catch (Throwable t) {
            postErrorResult(id, "读取所选文件失败，请重试。");
            return;
        } finally {
            closeQuietly(in);
        }

        String text;
        try {
            text = decodeStrictUtf8(data);
        } catch (CharacterCodingException e) {
            postErrorResult(id, "所选文件不是有效的 UTF-8 文本。");
            return;
        }

        try {
            JSONObject value = new JSONObject();
            value.put("name", displayName);
            value.put("text", text);
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("value", value);
            postValidatedResult(id, result.toString());
        } catch (JSONException e) {
            postErrorResult(id, "打包文件内容失败，请重试。");
        }
    }

    private void handleSaveUriOnIo(String id, Uri uri, byte[] bytes) {
        if (destroyed) {
            return;
        }
        ContentResolver resolver = getContentResolver();
        OutputStream out = null;
        try {
            try {
                out = resolver.openOutputStream(uri, "wt");
            } catch (IllegalArgumentException ignored) {
                out = resolver.openOutputStream(uri);
            }
            if (out == null) {
                postErrorResult(id, "无法写入导出文件。");
                return;
            }
            out.write(bytes);
            out.flush();
        } catch (Throwable t) {
            postErrorResult(id, "写入导出文件失败，请重试。");
            return;
        } finally {
            closeQuietly(out);
        }

        try {
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("value", true);
            postValidatedResult(id, result.toString());
        } catch (JSONException e) {
            postErrorResult(id, "构造导出结果失败。");
        }
    }

    private void handleToolImportUriOnIo(final String id, Uri uri) {
        if (destroyed) {
            return;
        }
        ContentResolver resolver = getContentResolver();
        String rawName = null;
        long reportedSize = -1L;
        Cursor cursor = null;
        try {
            cursor = resolver.query(
                    uri,
                    new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE },
                    null,
                    null,
                    null);
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    rawName = cursor.getString(nameIdx);
                }
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    reportedSize = cursor.getLong(sizeIdx);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(cursor);
        }
        if (reportedSize > MAX_INPUT_BYTES) {
            postSafCancelled(id, "所选文件超过 64 KiB UTF-8 限制。");
            return;
        }
        byte[] data;
        InputStream in = null;
        try {
            in = resolver.openInputStream(uri);
            if (in == null) {
                postSafCancelled(id, "无法读取所选文件。");
                return;
            }
            data = readStreamBounded(in, MAX_INPUT_BYTES);
            if (data == null) {
                postSafCancelled(id, "所选文件超过 64 KiB UTF-8 限制。");
                return;
            }
        } catch (Throwable t) {
            postSafCancelled(id, "读取所选文件失败，请重试。");
            return;
        } finally {
            closeQuietly(in);
        }
        final String text;
        try {
            text = decodeStrictUtf8(data);
        } catch (CharacterCodingException e) {
            postSafCancelled(id, "所选文件不是有效的 UTF-8 文本。");
            return;
        }
        final String displayName = sanitizeFileName(rawName, "imported.txt");
        if (displayName.isEmpty()
                || !ToolArgumentValidator.isValidPath(displayName, false)) {
            postSafCancelled(id, "导入文件名无效。");
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                ToolRequestController controller = toolController;
                if (controller != null) {
                    if (!isForeground) {
                        deferredImport = () -> controller.onImportPicked(id, displayName, text);
                    } else {
                        controller.onImportPicked(id, displayName, text);
                    }
                }
            }
        });
    }

    private void handleToolExportUriOnIo(final String id, Uri uri, byte[] bytes) {
        if (destroyed) {
            return;
        }
        ContentResolver resolver = getContentResolver();
        OutputStream out = null;
        try {
            try {
                out = resolver.openOutputStream(uri, "wt");
            } catch (IllegalArgumentException ignored) {
                out = resolver.openOutputStream(uri);
            }
            if (out == null) {
                postExportSafFinished(id, false, "无法写入导出文件。");
                return;
            }
            out.write(bytes);
            out.flush();
        } catch (Throwable t) {
            postExportSafFinished(id, false, "写入导出文件失败，请重试。");
            return;
        } finally {
            closeQuietly(out);
        }
        postExportSafFinished(id, true, null);
    }

    private void postSafCancelled(final String id, final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                ToolRequestController controller = toolController;
                if (controller != null) {
                    controller.onSafCancelled(id, message);
                }
            }
        });
    }

    private void postExportSafFinished(final String id, final boolean ok,
                                       final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                ToolRequestController controller = toolController;
                if (controller != null) {
                    controller.onExportSafFinished(id, ok, message);
                }
            }
        });
    }

    private final class AndroidToolHost implements ToolRequestController.HostBridge {
        @Override
        public boolean isForegroundForNewApproval() {
            return !destroyed
                    && isForeground
                    && !isFinishing()
                    && !isDestroyed()
                    && webView != null
                    && pendingPickId == null
                    && pendingSaveId == null
                    && pendingToolSafId == null
                    && !policySettingsOpen
                    && hasWindowFocus();
        }

        @Override
        public boolean isForegroundForActiveDialog() {
            return !destroyed
                    && isForeground
                    && !isFinishing()
                    && !isDestroyed()
                    && webView != null;
        }

        @Override
        public ToolRequestController.DialogHandle showApprovalDialog(
                ToolApprovalPresenter.ApprovalContent content,
                Runnable onOnce,
                Runnable onSession,
                Runnable onPermanent,
                Runnable onReject,
                Runnable onCancel) {
            return ToolApprovalDialog.show(
                    MainActivity.this, content, onOnce, onSession, onPermanent,
                    onReject, onCancel);
        }

        @Override
        public ToolRequestController.DialogHandle showAskUserDialog(
                String question, List<String> options,
                ToolRequestController.AskUserCallback callback) {
            return AskUserDialog.show(MainActivity.this, question, options, callback);
        }

        @Override
        public String launchSafImport(String requestId) {
            if (destroyed) {
                return "页面已关闭。";
            }
            if (pendingPickId != null || pendingSaveId != null || pendingToolSafId != null) {
                return "已有文件操作正在进行，请先完成当前操作。";
            }
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            pendingToolSafId = requestId;
            pendingToolSafKind = 1;
            try {
                startActivityForResult(intent, REQ_TOOL_IMPORT);
            } catch (ActivityNotFoundException e) {
                pendingToolSafId = null;
                pendingToolSafKind = 0;
                return "当前设备未找到系统文件选择器。";
            } catch (Throwable t) {
                pendingToolSafId = null;
                pendingToolSafKind = 0;
                return "无法打开系统文件选择器。";
            }
            return null;
        }

        @Override
        public String launchSafExport(String requestId, String suggestedName, String text) {
            if (destroyed) {
                return "页面已关闭。";
            }
            if (pendingPickId != null || pendingSaveId != null || pendingToolSafId != null) {
                return "已有文件操作正在进行，请先完成当前操作。";
            }
            String safeName = sanitizeFileName(suggestedName, "export.txt");
            if (safeName.isEmpty()) {
                safeName = "export.txt";
            }
            byte[] bytes = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_INPUT_BYTES) {
                return "导出内容超过 64 KiB UTF-8 限制。";
            }
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(exportMimeForFileName(safeName));
            intent.putExtra(Intent.EXTRA_TITLE, safeName);
            pendingToolSafId = requestId;
            pendingToolSafKind = 2;
            pendingToolSafExportBytes = bytes;
            try {
                startActivityForResult(intent, REQ_TOOL_EXPORT);
            } catch (ActivityNotFoundException e) {
                pendingToolSafId = null;
                pendingToolSafKind = 0;
                pendingToolSafExportBytes = null;
                return "当前设备未找到系统文件导出面板。";
            } catch (Throwable t) {
                pendingToolSafId = null;
                pendingToolSafKind = 0;
                pendingToolSafExportBytes = null;
                return "无法打开系统文件导出面板。";
            }
            return null;
        }

        @Override
        public String openPolicySettings(String sessionGrantsJson) {
            if (destroyed) {
                return "页面已关闭。";
            }
            if (pendingPickId != null || pendingSaveId != null || pendingToolSafId != null
                    || policySettingsOpen) {
                return "已有文件操作或设置正在进行，请先完成当前操作。";
            }
            try {
                Intent intent = new Intent(MainActivity.this, SettingsActivity.class);
                intent.putExtra(SettingsActivity.EXTRA_FOCUS_POLICY, true);
                intent.putExtra(SettingsActivity.EXTRA_SESSION_GRANTS_JSON,
                        sessionGrantsJson == null ? "{}" : sessionGrantsJson);
                policySettingsOpen = true;
                startActivityForResult(intent, REQ_POLICY_SETTINGS);
            } catch (Throwable t) {
                policySettingsOpen = false;
                return "无法打开原生设置页。";
            }
            return null;
        }

        @Override
        public boolean isRuntimeReady() {
            RuntimeClient client = runtimeClient;
            return client != null && client.quickUnavailableMessage() == null;
        }

        @Override
        public String runtimeUnavailableMessage() {
            RuntimeClient client = runtimeClient;
            if (client == null) {
                return "Miuin Runtime 客户端尚未就绪，请稍后重试。";
            }
            return client.quickUnavailableMessage();
        }

        @Override
        public void deliverSuccess(String id, String valueJson) {
            String value = valueJson == null ? "{}" : valueJson;
            deliverValidatedResult(id, "{\"ok\":true,\"value\":" + value + "}");
        }

        @Override
        public void deliverError(String id, String message) {
            deliverErrorResult(id, message);
        }

        @Override
        public void postToMain(Runnable task) {
            if (!destroyed && task != null) {
                mainHandler.post(task);
            }
        }

        @Override
        public void executeBackground(Runnable task) {
            if (!destroyed && task != null) {
                if (!runtimeBusy.compareAndSet(false, true)) {
                    throw new java.util.concurrent.RejectedExecutionException();
                }
                try {
                    toolExecutor.execute(() -> {
                        try {
                            task.run();
                        } finally {
                            runtimeBusy.set(false);
                        }
                    });
                } catch (RuntimeException e) {
                    runtimeBusy.set(false);
                    throw e;
                }
            }
        }

        @Override
        public ToolRequestController.Cancelable schedule(long delayMs, final Runnable task) {
            final Runnable wrapper = new Runnable() {
                @Override
                public void run() {
                    if (!destroyed && task != null) {
                        task.run();
                    }
                }
            };
            mainHandler.postDelayed(wrapper, delayMs);
            return new ToolRequestController.Cancelable() {
                @Override
                public void cancel() {
                    mainHandler.removeCallbacks(wrapper);
                }
            };
        }
    }

    private final class AndroidWorkspaceTransport
            implements ToolRequestController.WorkspaceTransport {
        @Override
        public String workspace(String id, String tool, String argsJson, int timeoutSeconds)
                throws IOException {
            RuntimeClient client = runtimeClient;
            if (client == null) {
                throw new RuntimeRemoteException("UNAVAILABLE",
                        "Miuin Runtime 客户端尚未就绪，请稍后重试。");
            }
            return client.workspace(id, tool, argsJson, timeoutSeconds);
        }

        @Override
        public void cancelWorkspace(String id) {
            RuntimeClient client = runtimeClient;
            if (client != null) {
                try {
                    client.cancelWorkspace(id);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private final class AndroidLegacyBackend implements ToolRequestController.LegacyLinuxBackend {
        @Override
        public String quickUnavailableMessage() {
            RuntimeClient client = runtimeClient;
            if (client == null) {
                return "Miuin Runtime 客户端尚未就绪，请稍后重试。";
            }
            return client.quickUnavailableMessage();
        }

        @Override
        public void ensureEnvironment() throws IOException {
            RuntimeClient client = runtimeClient;
            if (client == null) {
                throw new RuntimeRemoteException("UNAVAILABLE",
                        "Miuin Runtime 客户端尚未就绪，请稍后重试。");
            }
            client.ensureReadyForExecution();
        }

        @Override
        public String runCommand(String command, int timeoutSeconds) throws IOException {
            RuntimeClient client = runtimeClient;
            if (client == null) {
                throw new RuntimeRemoteException("UNAVAILABLE",
                        "Miuin Runtime 客户端尚未就绪，请稍后重试。");
            }
            return client.runCommand(command, timeoutSeconds);
        }

        @Override
        public void cancelActiveCommand() {
            RuntimeClient client = runtimeClient;
            if (client != null) {
                try {
                    client.cancelActiveCommand();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Safe Callback Delivery
    // -------------------------------------------------------------------------

    private void postErrorResult(final String id, final String message) {
        postValidatedResult(id, buildErrorResultJson(message));
    }

    private void postValidatedResult(final String id, final String validatedResultJson) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                deliverValidatedResult(id, validatedResultJson);
            }
        });
    }

    private void deliverErrorResult(String id, String message) {
        deliverValidatedResult(id, buildErrorResultJson(message));
    }

    private void deliverValidatedResult(String id, String validatedResultJson) {
        if (destroyed || webView == null || !isValidId(id) || validatedResultJson == null) {
            return;
        }
        String script = buildCallbackScript(id, validatedResultJson);
        if (script == null) {
            return;
        }
        try {
            webView.evaluateJavascript(script, null);
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Pure Static Validation, Whitelist, and Encoding Helpers
    // -------------------------------------------------------------------------

    static boolean isValidId(String id) {
        return id != null && ID_PATTERN.matcher(id).matches();
    }

    static int utf8ByteLength(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }

    static boolean exceedsUtf8Bytes(String text, int maxBytes) {
        if (text == null) {
            return false;
        }
        int len = text.length();
        if (len / 2 > maxBytes) {
            return true;
        }
        int bytes = 0;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c)
                    && i + 1 < len
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
            if (bytes > maxBytes) {
                return true;
            }
        }
        return false;
    }

    static boolean isAllowedPortraitSubframe(String scheme, String userInfo, String host,
                                             int port, String encodedPath) {
        if (scheme == null || !ALLOWED_SCHEME.equalsIgnoreCase(scheme)) {
            return false;
        }
        if (userInfo != null && !userInfo.isEmpty()) {
            return false;
        }
        if (host == null || !ALLOWED_HOST.equalsIgnoreCase(host)) {
            return false;
        }
        if (port != -1 && port != 443) {
            return false;
        }
        return PORTRAIT_PATH.equals(encodedPath);
    }

    static String resolveWhitelistedAssetPath(String scheme, String userInfo, String host,
                                              int port, String encodedPath) {
        if (scheme == null || !ALLOWED_SCHEME.equalsIgnoreCase(scheme)) {
            return null;
        }
        if (userInfo != null && !userInfo.isEmpty()) {
            return null;
        }
        if (host == null || !ALLOWED_HOST.equalsIgnoreCase(host)) {
            return null;
        }
        if (port != -1 && port != 443) {
            return null;
        }
        if (encodedPath == null || encodedPath.isEmpty() || encodedPath.length() > MAX_PATH_LENGTH) {
            return null;
        }
        if (encodedPath.charAt(0) != '/') {
            return null;
        }
        for (int i = 0; i < encodedPath.length(); i++) {
            char c = encodedPath.charAt(i);
            if (c < 0x20 || c >= 0x7F || c == '\\' || c == '%' || c == '?' || c == '#') {
                return null;
            }
        }
        if ("/".equals(encodedPath)) {
            return "index.html";
        }
        if (encodedPath.endsWith("/")) {
            return null;
        }

        String rel = encodedPath.substring(1);
        String[] segments = rel.split("/", -1);
        if (segments.length == 0 || segments.length > MAX_PATH_SEGMENTS) {
            return null;
        }
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg) || seg.startsWith(".")) {
                return null;
            }
            if (!SEGMENT_PATTERN.matcher(seg).matches()) {
                return null;
            }
        }
        String top = segments[0].toLowerCase(Locale.ROOT);
        if ("webkit".equals(top) || "kioskmode".equals(top)) {
            return null;
        }
        if (mimeForAssetPath(rel) == null) {
            return null;
        }
        return rel;
    }

    static MimeSpec mimeForAssetPath(String assetPath) {
        if (assetPath == null || assetPath.isEmpty()) {
            return null;
        }
        int lastSlash = assetPath.lastIndexOf('/');
        String fileName = lastSlash >= 0 ? assetPath.substring(lastSlash + 1) : assetPath;
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            return null;
        }
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        return MIME_WHITELIST.get(ext);
    }

    static String sanitizeFileName(String rawName, String fallback) {
        if (rawName == null) {
            return fallback;
        }
        String s = rawName.trim();
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '/' || c == '\\' || c == ':' || c == '*'
                    || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().trim();
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1).trim();
        }
        if (cleaned.isEmpty()) {
            return fallback;
        }
        if (cleaned.length() > MAX_FILENAME_LENGTH) {
            int dot = cleaned.lastIndexOf('.');
            if (dot > 0 && cleaned.length() - dot <= 12) {
                String ext = cleaned.substring(dot);
                cleaned = cleaned.substring(0, MAX_FILENAME_LENGTH - ext.length()) + ext;
            } else {
                cleaned = cleaned.substring(0, MAX_FILENAME_LENGTH);
            }
        }
        return cleaned;
    }

    static boolean isAllowedImportFileName(String fileName, String mimeType) {
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot > 0 && dot < fileName.length() - 1) {
                String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
                return "csv".equals(ext) || "txt".equals(ext) || "json".equals(ext);
            }
        }
        if (mimeType != null) {
            String lower = mimeType.toLowerCase(Locale.ROOT);
            int semi = lower.indexOf(';');
            if (semi >= 0) {
                lower = lower.substring(0, semi).trim();
            }
            for (int i = 0; i < PICK_MIME_TYPES.length; i++) {
                if (PICK_MIME_TYPES[i].equals(lower)) {
                    return true;
                }
            }
        }
        return false;
    }

    static String exportMimeForFileName(String fileName) {
        if (fileName != null) {
            String lower = fileName.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".json")) {
                return "application/json";
            }
            if (lower.endsWith(".csv")) {
                return "text/csv";
            }
        }
        return "text/plain";
    }

    static byte[] readStreamBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static String decodeStrictUtf8(byte[] data) throws CharacterCodingException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer chars = decoder.decode(ByteBuffer.wrap(data));
        String text = chars.toString();
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            return text.substring(1);
        }
        return text;
    }

    static String buildErrorResultJson(String message) {
        String safe = (message == null || message.trim().isEmpty())
                ? "宿主操作未完成，请稍后重试。"
                : message.trim();
        if (safe.length() > MAX_ERROR_MESSAGE_CHARS) {
            safe = safe.substring(0, MAX_ERROR_MESSAGE_CHARS);
        }
        try {
            JSONObject obj = new JSONObject();
            obj.put("ok", false);
            obj.put("error", safe);
            return obj.toString();
        } catch (JSONException e) {
            return "{\"ok\":false,\"error\":\"宿主操作未完成，请稍后重试。\"}";
        }
    }

    static String sanitizeSandboxResultJson(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return buildErrorResultJson("沙盒未返回有效结果。");
        }
        if (exceedsUtf8Bytes(rawJson, MAX_RESULT_ENVELOPE_BYTES)) {
            return buildErrorResultJson("脚本输出结果超过 64 KiB 限制。");
        }
        try {
            JSONObject parsed = new JSONObject(rawJson);
            Object okObj = parsed.opt("ok");
            if (!(okObj instanceof Boolean)) {
                return buildErrorResultJson("沙盒返回的结果格式无效。");
            }
            boolean ok = ((Boolean) okObj).booleanValue();
            if (ok) {
                if (!parsed.has("value")) {
                    return buildErrorResultJson("沙盒返回结果缺少输出值。");
                }
                JSONObject clean = new JSONObject();
                clean.put("ok", true);
                clean.put("value", parsed.get("value"));
                String serialized = clean.toString();
                // Envelope {"ok":true,"value":} is 20 ASCII bytes; ensure value JSON <= 64 KiB.
                if (utf8ByteLength(serialized) - 20 > MAX_OUTPUT_BYTES) {
                    return buildErrorResultJson("脚本输出结果超过 64 KiB 限制。");
                }
                return serialized;
            }
            String err = parsed.optString("error", "");
            return buildErrorResultJson(err.isEmpty() ? "脚本执行失败。" : err);
        } catch (JSONException e) {
            return buildErrorResultJson("沙盒返回的结果格式无效。");
        }
    }

    static String escapeJsString(String input) {
        if (input == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(input.length() + 16);
        sb.append('"');
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case '"':
                    sb.append("\\\"");
                    break;
                case '\'':
                    sb.append("\\u0027");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '<':
                    sb.append("\\u003c");
                    break;
                case '>':
                    sb.append("\\u003e");
                    break;
                case '&':
                    sb.append("\\u0026");
                    break;
                case '\u2028':
                    sb.append("\\u2028");
                    break;
                case '\u2029':
                    sb.append("\\u2029");
                    break;
                default:
                    if (c < 0x20 || (c >= 0x7F && c <= 0x9F)) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    static String buildCallbackScript(String id, String validatedResultJson) {
        if (!isValidId(id) || validatedResultJson == null) {
            return null;
        }
        return "(function(){if(typeof window.onMiuinResult==='function'){"
                + "window.onMiuinResult("
                + escapeJsString(id)
                + ",JSON.parse("
                + escapeJsString(validatedResultJson)
                + "));}})();";
    }

    static String buildHistoryCallbackScript(String id, String validatedResultJson) {
        if (!HistoryCodec.isValidId(id) || validatedResultJson == null) {
            return null;
        }
        return "(function(){if(typeof window.onMiuinHistory==='function'){"
                + "window.onMiuinHistory("
                + escapeJsString(id)
                + ",JSON.parse("
                + escapeJsString(validatedResultJson)
                + "));}})();";
    }

    private static void closeQuietly(InputStream s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void closeQuietly(OutputStream s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void closeQuietly(Cursor c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
