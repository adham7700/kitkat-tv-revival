package com.jac.litebrowser;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.util.List;

public class MainActivity extends Activity {

    private static final String DEFAULT_ARABSEED_URL = "https://arabseed.repair/home/";
    private static final String DEFAULT_MYCIMA_URL = "https://cima.my-cima.net/new-movies-mycima.php";
    private static final String DEFAULT_TOPCINEMA_URL = "https://topcineema.com/";
    private static final String DEFAULT_YOUTUBE_URL = "https://www.youtube.com/";
    private static final String ACTION_EXIT_BROWSER = "com.jac.litebrowser.ACTION_EXIT";
    private static final String PREFS_CIMA = "jac_cima_prefs";
    private static final String KEY_ARABSEED_BASE_URL = "arabseed_base_url";
    private static final String KEY_MYCIMA_BASE_URL = "mycima_base_url";
    private static final String KEY_TOPCINEMA_BASE_URL = "topcinema_base_url";
    private static final int PROFILE_ARABSEED = 0;
    private static final int PROFILE_TOPCINEMA = 1;
    private static final int PROFILE_YOUTUBE = 2;
    private static final int PROFILE_MYCIMA = 3;
    private static final String[] RIVAL_YT_PKGS = new String[]{
            "org.smarttube.stable",
            "com.teamsmart.videomanager.tv",
            "org.smarttube.beta",
            "com.liskovsoft.smarttubetv.beta",
            "org.schabi.newpipe",
            "org.schabi.newpipelegacy",
            "org.schabi.newpipe.debug"
    };

    private int activeProfile = PROFILE_ARABSEED;
    private String arabSeedBaseUrl = DEFAULT_ARABSEED_URL;
    private String myCimaBaseUrl = DEFAULT_MYCIMA_URL;
    private String topCinemaBaseUrl = DEFAULT_TOPCINEMA_URL;
    private final java.util.Set<String> probedEmbeds =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private boolean exitReceiverRegistered = false;
    private final BroadcastReceiver exitReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_EXIT_BROWSER.equals(intent != null ? intent.getAction() : null)) {
                if (webView != null) {
                    webView.stopLoading();
                    webContainer.removeAllViews();
                    webView.destroy();
                    webView = null;
                }
                finish();
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }
    };

    private LinearLayout mainColumn;
    private FrameLayout webContainer;
    private FrameLayout fullscreenContainer;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;

    private WebView webView;
    private EditText urlInput;
    private Button btnVlc, btnPlayerMode, btnImg, btnAdBlock, btnCss, btnRam;
    private ProgressBar progressBar;

    private boolean adBlockEnabled = true;
    private int cssCompatMode = CssCompatEngine.MODE_FULL; // 0=OFF, 1=VP(width=1280), 2=FULL
    private boolean imagesEnabled = true;
    private boolean internalPlayerEnabled = true;
    private volatile String activeUserAgent = "";
    private volatile String currentPageUrl = "";
    private volatile int navGeneration = 0;
    private boolean webViewSuspendedForPlayer = false;
    private String suspendedPageUrl = null;
    private int lastLoggedProgress = -1;
    private boolean probeInjectedForGen = false;
    private final android.os.Handler loadWatchdog = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable loadStallRunnable;
    private int blockedCount = 0;
    private int uaMode = 0; // 0 = default KitKat, 1 = mobile, 2 = desktop
    private static final String UA_MOBILE =
            "Mozilla/5.0 (Linux; Android 4.4.2; Nexus 5 Build/KOT49H) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/30.0.1599.82 Mobile Safari/537.36";
    private static final String UA_DESKTOP =
            "Mozilla/5.0 (Windows NT 6.1) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/30.0.1599.101 Safari/537.36";
    private Button btnUa;
    private LinearLayout topToolBar;
    private float dp;

    private class PageVideoBridge {
        @JavascriptInterface
        public void found(final String url, final int gen, final String pageUrl) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (gen != navGeneration) {
                        Log.d("JAC_DBG", "VIDEO_IGNORED_STALE gen=" + gen + " cur=" + navGeneration + " url=" + url);
                        return;
                    }
                    addDetectedStream(url, "HTML5", pageUrl != null ? pageUrl : currentPageUrl, gen);
                }
            });
        }

        @JavascriptInterface
        public void foundEmbed(final String url, final int gen) {
            if (url == null || gen != navGeneration || !probedEmbeds.add(url)) return;
            Log.d("JAC_DBG", "EMBED_FOUND url=" + url);
            FetchVSniffer.setActiveEmbedUrl(url);
            final String pageRef = currentPageUrl;
            final String ua = activeUserAgent;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    String stream = CssCompatEngine.extractStreamFromEmbed(url, ua, pageRef);
                    if (stream != null && gen == navGeneration) {
                        addDetectedStream(stream, "Embed", url, gen);
                    }
                }
            }, "jac-embed-unpack");
            t.setDaemon(true);
            t.start();
        }

        @JavascriptInterface
        public void playLatest() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    List<VideoSniffer.StreamEntry> entries = VideoSniffer.getEntries();
                    if (!entries.isEmpty()) {
                        launchInternalPlayer(entries.get(entries.size() - 1));
                    } else {
                        Toast.makeText(MainActivity.this, "No video stream ready yet", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public void playYouTube(final String videoId, final String title) {
            launchYouTubeVideo(videoId, title, null, -1);
        }

        @JavascriptInterface
        public void playYouTubeShort(final String videoId, final String title, final String idsCsv, final int idx) {
            String[] ids = (idsCsv != null && !idsCsv.isEmpty()) ? idsCsv.split(",") : null;
            launchYouTubeVideo(videoId, title, ids, idx);
        }
    }

    private void launchYouTubeVideo(final String videoId, final String title, final String[] shortsIds, final int shortsIdx) {
        if (videoId == null || videoId.length() != 11 || isFinishing()) return;
        final int gen = navGeneration;
        runOnUiThread(() -> {
            if (isFinishing()) return;
            Toast.makeText(MainActivity.this,
                    "\u062C\u0627\u0631\u064A \u0627\u0644\u062A\u0634\u063A\u064A\u0644...", Toast.LENGTH_SHORT).show();
        });
        Thread t = new Thread(() -> {
            final YouTubeEngine.ResolvedStream res = YouTubeEngine.resolveStream(videoId);
            runOnUiThread(() -> {
                if (isFinishing() || gen != navGeneration) return;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed()) return;
                if (res == null || res.url == null) {
                    Toast.makeText(MainActivity.this, "Unable to play video", Toast.LENGTH_SHORT).show();
                    return;
                }
                suspendWebViewForPlayer();
                try {
                    Intent intent = new Intent(MainActivity.this, VideoActivity.class);
                    intent.putExtra(VideoActivity.EXTRA_URL, res.url);
                    intent.putExtra(VideoActivity.EXTRA_USER_AGENT, res.userAgent);
                    if (res.audioUrl != null && !res.audioUrl.isEmpty()) {
                        intent.putExtra(VideoActivity.EXTRA_AUDIO_URL, res.audioUrl);
                    }
                    if (title != null && !title.isEmpty()) intent.putExtra(VideoActivity.EXTRA_TITLE, title);
                    if (shortsIds != null && shortsIds.length > 0) {
                        intent.putExtra(VideoActivity.EXTRA_SHORTS_IDS, shortsIds);
                        intent.putExtra(VideoActivity.EXTRA_SHORTS_INDEX, shortsIdx);
                    }
                    intent.putExtra(VideoActivity.EXTRA_THUMB_URL, "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg");
                    if (res.qualities != null && !res.qualities.isEmpty()) {
                        String[] qLabels = new String[res.qualities.size()];
                        String[] qUrls = new String[res.qualities.size()];
                        for (int qi = 0; qi < res.qualities.size(); qi++) {
                            qLabels[qi] = res.qualities.get(qi).label;
                            qUrls[qi] = res.qualities.get(qi).url;
                        }
                        intent.putExtra(VideoActivity.EXTRA_QUALITY_LABELS, qLabels);
                        intent.putExtra(VideoActivity.EXTRA_QUALITY_URLS, qUrls);
                    }
                    Log.d("JAC_DBG", "PLAYER_LAUNCH youtube fmt=" + res.format + " vid=" + videoId
                            + (shortsIds != null ? (" shorts=" + shortsIds.length) : ""));
                    startActivity(intent);
                } catch (Exception e) {
                    Log.e("JAC_DBG", "PLAYER_ERROR youtube vid=" + videoId, e);
                    restoreWebViewIfSuspended();
                    Toast.makeText(MainActivity.this, "Unable to launch player", Toast.LENGTH_SHORT).show();
                }
            });
        }, "jac-yt-resolve");
        t.setDaemon(true);
        t.start();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        dp = getResources().getDisplayMetrics().density;
        AdBlock.init(this);
        LocalAssetProxy.start(getCacheDir());
        SharedPreferences prefs = getSharedPreferences(PREFS_CIMA, MODE_PRIVATE);
        arabSeedBaseUrl = prefs.getString(KEY_ARABSEED_BASE_URL, DEFAULT_ARABSEED_URL);
        myCimaBaseUrl = prefs.getString(KEY_MYCIMA_BASE_URL, DEFAULT_MYCIMA_URL);
        topCinemaBaseUrl = prefs.getString(KEY_TOPCINEMA_BASE_URL, DEFAULT_TOPCINEMA_URL);
        if (!exitReceiverRegistered) {
            registerReceiver(exitReceiver, new IntentFilter(ACTION_EXIT_BROWSER));
            exitReceiverRegistered = true;
        }
        killRivalApps();

        FrameLayout outerRoot = new FrameLayout(this);
        outerRoot.setBackgroundColor(0xFF070E1E);

        mainColumn = new LinearLayout(this);
        mainColumn.setOrientation(LinearLayout.VERTICAL);
        outerRoot.addView(mainColumn, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // TOP TOOLBAR
        LinearLayout bar = new LinearLayout(this);
        topToolBar = bar;
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF0D172B);
        bar.setPadding(dp(6), dp(5), dp(6), dp(5));
        mainColumn.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

        addToolBtn(bar, "◄ رجوع", 0xFF1E293B, v -> {
            if (webView != null && webView.canGoBack()) {
                navGeneration++;
                clearSniffedVideo();
                webView.goBack();
            }
        });
        addToolBtn(bar, "↻", 0xFF1E293B, v -> {
            probeInjectedForGen = false;
            navGeneration++;
            clearSniffedVideo();
            if (webView != null) webView.reload();
        });
        addToolBtn(bar, "⌂ الرئيسية", 0xFF1E293B, v -> navigateTo(activeHomeUrl()));

        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setTextColor(Color.WHITE);
        urlInput.setHintTextColor(0xFF94A3B8);
        urlInput.setHint("ابحث في ArabSeed...");
        urlInput.setTextSize(13);
        urlInput.setFocusableInTouchMode(true);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setPadding(dp(8), dp(4), dp(8), dp(4));
        urlInput.setBackground(makeButtonBg(0xFF111C33));
        urlInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO ||
                    (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                navigateTo(urlInput.getText().toString());
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        urlLp.leftMargin = dp(4);
        urlLp.rightMargin = dp(5);
        bar.addView(urlInput, urlLp);

        addToolBtn(bar, "بحث", 0xFF0284C7, v -> navigateTo(urlInput.getText().toString()));

        btnVlc = addToolBtn(bar, "▶ VIDEO", 0xFF334155, v -> openInExternalPlayer(false));
        btnVlc.setOnLongClickListener(v -> {
            openInExternalPlayer(true); // Long-press to choose MX Player / other player
            return true;
        });
        btnVlc.setEnabled(false);

        addToolBtn(bar, "🌐", 0xFF1E293B, v -> showDomainDialog());

        btnRam = addToolBtn(bar, "♻ --MB", 0xFF1E293B, v -> resetWebViewRam());

        // PROGRESS BAR
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        mainColumn.addView(progressBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        // WEBVIEW CONTAINER
        webContainer = new FrameLayout(this);
        mainColumn.addView(webContainer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // HTML5 FULLSCREEN VIDEO OVERLAY (HIDDEN BY DEFAULT)
        fullscreenContainer = new FrameLayout(this);
        fullscreenContainer.setBackgroundColor(Color.BLACK);
        fullscreenContainer.setVisibility(View.GONE);
        outerRoot.addView(fullscreenContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(outerRoot);
        initWebView();
        updateRamLabel();

        FetchVSniffer.setStreamListener(new FetchVSniffer.StreamListener() {
            @Override
            public void onStreamDetected(final String url, final String format, final String source, final String referer) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        addDetectedStream(url, source, referer, navGeneration);
                    }
                });
            }
        });

        Intent intent = getIntent();
        applyAppProfile(resolveProfileFromIntent(intent), false);
        if (intent != null && intent.getDataString() != null) {
            navigateTo(intent.getDataString());
        } else {
            loadStartPage();
        }
    }

    private void initWebView() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        webView = new WebView(this);
        webView.addJavascriptInterface(new PageVideoBridge(), "JACVideoSniffer");
        // White canvas ensures external pages with default black text remain readable
        webView.setBackgroundColor(Color.WHITE);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(false);
        s.setGeolocationEnabled(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setBlockNetworkImage(!imagesEnabled);
        applyUserAgent();

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (newProgress == 100 || newProgress - lastLoggedProgress >= 20 || lastLoggedProgress < 0) {
                    lastLoggedProgress = newProgress;
                    Log.d("JAC_DBG", "PROGRESS " + newProgress + "% url=" + view.getUrl());
                }
                if (newProgress >= 65 && !probeInjectedForGen) {
                    String u = view.getUrl();
                    if (u != null && VideoSniffer.getFormat(u) == null) {
                        probeInjectedForGen = true;
                        injectCssCompat();
                        injectVideoProbe();
                    }
                }
                if (newProgress < 100) {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(newProgress);
                } else {
                    progressBar.setVisibility(View.GONE);
                    cancelLoadWatchdog();
                    updateRamLabel();
                }
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                if (consoleMessage != null) {
                    Log.d("JAC_DBG", "CONSOLE [" + consoleMessage.messageLevel() + "] "
                            + consoleMessage.sourceId() + ":" + consoleMessage.lineNumber()
                            + " -> " + consoleMessage.message());
                }
                return super.onConsoleMessage(consoleMessage);
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView = view;
                customViewCallback = callback;
                mainColumn.setVisibility(View.GONE);
                fullscreenContainer.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                fullscreenContainer.setVisibility(View.VISIBLE);
                fullscreenContainer.requestFocus();
            }

            @Override
            public void onHideCustomView() {
                exitFullscreen();
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url == null) return true;
                String lower = url.toLowerCase(java.util.Locale.US);
                if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
                    Log.d("JAC_DBG", "BLOCK_SCHEME url=" + url);
                    return true;
                }
                if (adBlockEnabled && AdBlock.isBlocked(url)) {
                    blockedCount++;
                    Log.d("JAC_DBG", "BLOCK_REDIRECT url=" + url);
                    return true;
                }
                if (VideoSniffer.getFormat(url) != null) {
                    addDetectedStream(url, "Network", currentPageUrl, navGeneration);
                    return true;
                }
                clearSniffedVideo();
                currentPageUrl = url;
                urlInput.setText(url);
                navGeneration++;
                progressBar.setVisibility(View.VISIBLE);
                progressBar.setProgress(15);
                Toast.makeText(MainActivity.this, "جاري الفتح...", Toast.LENGTH_SHORT).show();
                startLoadWatchdog(url, navGeneration);
                return false;
            }

            @Override
            @SuppressWarnings("deprecation")
            public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
                final int reqGen = navGeneration;
                final String reqPageUrl = currentPageUrl;
                // Ad-host videos (pre-roll ads) are blocked BEFORE sniffing
                if (adBlockEnabled && AdBlock.isAdHost(url)) {
                    blockedCount++;
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
                if (FetchVSniffer.isEmbedUrl(url)) {
                    FetchVSniffer.setActiveEmbedUrl(url);
                }
                if (VideoSniffer.getFormat(url) != null) {
                    String activeRef = FetchVSniffer.getActiveEmbedUrl();
                    String refToUse = (activeRef != null && activeRef.startsWith("http")) ? activeRef : reqPageUrl;
                    addDetectedStream(url, "Network", refToUse, reqGen);
                } else if (adBlockEnabled && AdBlock.isBlocked(url)) {
                    blockedCount++;
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
                if (CssCompatEngine.isPassiveAuthIframe(url)) {
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
                if (YouTubeEngine.isApiUrl(url)) {
                    WebResourceResponse apiResp = YouTubeEngine.handleApiResponse(url);
                    if (apiResp != null) return apiResp;
                }
                if (YouTubeEngine.isYouTubePageUrl(url)) {
                    WebResourceResponse ytResp = YouTubeEngine.renderPageResponse(url);
                    if (ytResp != null) return ytResp;
                }
                if (CssCompatEngine.isNativeFastPathHost(url)) {
                    return super.shouldInterceptRequest(view, url);
                }
                if (cssCompatMode == CssCompatEngine.MODE_FULL && CssCompatEngine.isStylesheetUrl(url)) {
                    WebResourceResponse cssResp = CssCompatEngine.fetchAndRewriteCss(url, activeUserAgent, reqPageUrl);
                    if (cssResp != null) return cssResp;
                }
                if (cssCompatMode == CssCompatEngine.MODE_FULL && CssCompatEngine.isThemeScriptUrl(url)) {
                    WebResourceResponse jsResp = CssCompatEngine.fetchAndRewriteJs(url, activeUserAgent, reqPageUrl);
                    if (jsResp != null) return jsResp;
                }
                if (cssCompatMode != CssCompatEngine.MODE_OFF && CssCompatEngine.isHtmlDocumentUrl(url)) {
                    WebResourceResponse htmlResp = CssCompatEngine.fetchAndRewriteHtml(url, activeUserAgent, reqPageUrl, cssCompatMode);
                    if (htmlResp != null) return htmlResp;
                }
                return super.shouldInterceptRequest(view, url);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                Log.d("JAC_DBG", "PAGE_STARTED url=" + url);
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))
                        && VideoSniffer.getFormat(url) == null
                        && !url.equals(currentPageUrl)) {
                    navGeneration++;
                    clearSniffedVideo();
                    currentPageUrl = url;
                    urlInput.setText(url);
                    startLoadWatchdog(url, navGeneration);
                }
                super.onPageStarted(view, url, favicon);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                Log.d("JAC_DBG", "PAGE_FINISHED url=" + url);
                cancelLoadWatchdog();
                if (url != null && !url.startsWith("about:")) {
                    currentPageUrl = url;
                    urlInput.setText(url);
                }
                if (VideoSniffer.getFormat(url) == null) {
                    injectCssCompat();
                    if (!probeInjectedForGen) {
                        probeInjectedForGen = true;
                        injectVideoProbe();
                    }
                }
                updateRamLabel();
            }

            @Override
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                cancelLoadWatchdog();
                Log.e("JAC_DBG", "WEB_ERR code=" + errorCode + " desc=" + description + " url=" + failingUrl);
                Toast.makeText(MainActivity.this,
                        "Load error (" + errorCode + "): " + description,
                        Toast.LENGTH_LONG).show();
                super.onReceivedError(view, errorCode, description, failingUrl);
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                Log.d("JAC_DBG", "SSL_ERR url=" + (error != null ? error.getUrl() : "null")
                        + " err=" + (error != null ? error.getPrimaryError() : -1));
                handler.proceed();
            }
        });

        webContainer.removeAllViews();
        webContainer.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private String uaLabel() {
        return uaMode == 1 ? "mobile" : (uaMode == 2 ? "desktop" : "default");
    }

    private void applyUserAgent() {
        if (webView != null) {
            String ua = uaMode == 1 ? UA_MOBILE : (uaMode == 2 ? UA_DESKTOP : null);
            webView.getSettings().setUserAgentString(ua); // null = restore default
            String resolved = webView.getSettings().getUserAgentString();
            activeUserAgent = resolved != null ? resolved : "";
        }
        if (btnUa != null) {
            btnUa.setText(uaMode == 1 ? "UA:mob" : (uaMode == 2 ? "UA:pc" : "UA:def"));
        }
        Log.d("JAC_DBG", "UA_MODE " + uaLabel());
    }

    // Referer/UA headers (MX Player and similar read these; VLC ignores them)
    private void putHeaders(Intent intent, String streamUrl) {
        VideoSniffer.StreamEntry e = VideoSniffer.get(streamUrl);
        String ref = (e != null && e.pageUrl != null && e.pageUrl.startsWith("http")) ? e.pageUrl : "";
        if (ref.isEmpty()) return;
        String ua = (webView != null) ? webView.getSettings().getUserAgentString() : "";
        intent.putExtra("headers", new String[]{"Referer", ref, "User-Agent", ua});
        intent.putExtra("Referer", ref);
    }

    private void exitFullscreen() {
        if (customView == null) return;
        fullscreenContainer.removeView(customView);
        fullscreenContainer.setVisibility(View.GONE);
        customView = null;
        if (customViewCallback != null) {
            customViewCallback.onCustomViewHidden();
            customViewCallback = null;
        }
        mainColumn.setVisibility(View.VISIBLE);
        if (webView != null) webView.requestFocus();
    }

    private void toggleImages() {
        imagesEnabled = !imagesEnabled;
        if (webView != null) {
            webView.getSettings().setBlockNetworkImage(!imagesEnabled);
            navGeneration++;
            clearSniffedVideo();
            webView.reload();
        }
        if (btnImg != null) {
            btnImg.setBackground(makeButtonBg(imagesEnabled ? 0xFF15803D : 0xFF7F1D1D));
        }
        Toast.makeText(this, imagesEnabled ? "Images ON" : "Images OFF (RAM saver)", Toast.LENGTH_SHORT).show();
    }

    private void addDetectedStream(final String url, final String source, final String pageUrl, final int gen) {
        if (gen != navGeneration) return;
        if (!VideoSniffer.add(url, source, pageUrl)) return;

        final VideoSniffer.StreamEntry entry = VideoSniffer.get(url);
        if (entry != null) {
            Log.d("JAC_DBG", "VIDEO_FOUND [" + entry.format + "] src=" + entry.source + " url=" + entry.url);
        }

        runOnUiThread(() -> {
            if (gen != navGeneration) return;
            if (btnVlc != null) {
                btnVlc.setEnabled(true);
                btnVlc.setText("▶ VIDEO (" + VideoSniffer.size() + ")");
                btnVlc.setBackground(makeButtonBg(0xFFEA580C));
            }
            injectPlayOverlay(entry != null ? entry.format : "VIDEO", VideoSniffer.size());
        });
    }

    private void injectPlayOverlay(String fmt, int count) {
        if (webView == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT) return;
        String safeFmt = fmt != null ? fmt.replace("'", "") : "VIDEO";
        String js =
            "(function(){" +
            "try{" +
            "  var box=document.querySelector('.player--iframe,.WatchServersEmbed,.WatchPlayer,.embed-responsive,#player');" +
            "  if(!box){" +
            "    var iframes=document.getElementsByTagName('iframe');" +
            "    for(var i=0;i<iframes.length;i++){" +
            "      var s=(iframes[i].src||iframes[i].getAttribute('data-src')||'').toLowerCase();" +
            "      if(s.indexOf('embed')!==-1||s.indexOf('/e/')!==-1||s.indexOf('vid')!==-1||s.indexOf('player')!==-1){box=iframes[i].parentElement;break;}" +
            "    }" +
            "  }" +
            "  if(!box)return;" +
            "  if(getComputedStyle(box).position==='static'){box.style.position='relative';}" +
            "  var ov=document.getElementById('jacPlayOverlay');" +
            "  if(!ov){" +
            "    ov=document.createElement('div');" +
            "    ov.id='jacPlayOverlay';" +
            "    ov.style.cssText='position:absolute;top:0;left:0;right:0;bottom:0;z-index:9999;background:rgba(15,23,42,0.92);display:-webkit-flex;display:flex;-webkit-flex-direction:column;flex-direction:column;-webkit-align-items:center;align-items:center;-webkit-justify-content:center;justify-content:center;text-align:center;';" +
            "    var btn=document.createElement('button');" +
            "    btn.id='jacPlayBtn';" +
            "    btn.type='button';" +
            "    btn.style.cssText='padding:22px 44px;font-size:26px;font-weight:bold;color:#ffffff;background:#ea580c;border:3px solid #fdba74;border-radius:12px;cursor:pointer;';" +
            "    btn.onclick=function(){if(window.JACVideoSniffer&&window.JACVideoSniffer.playLatest){window.JACVideoSniffer.playLatest();}};" +
            "    var sub=document.createElement('div');" +
            "    sub.id='jacPlaySub';" +
            "    sub.style.cssText='color:#cbd5e1;font-size:15px;margin-top:12px;';" +
            "    ov.appendChild(btn);" +
            "    ov.appendChild(sub);" +
            "    box.appendChild(ov);" +
            "  }" +
            "  var f=box.querySelector('iframe');" +
            "  if(f&&f.src!=='about:blank'){f.src='about:blank';}" +
            "  var b=document.getElementById('jacPlayBtn');" +
            "  var sb=document.getElementById('jacPlaySub');" +
            "  if(b)b.textContent='\\u25B6 \\u062A\\u0634\\u063A\\u064A\\u0644 \\u0627\\u0644\\u0641\\u064A\\u0644\\u0645  |  PLAY MOVIE (" + safeFmt + ")';" +
            "  if(sb)sb.textContent='TV Player Ready \\u2022 " + count + " stream(s) detected (switch server on the right if needed)';" +
            "}catch(e){}" +
            "})();";
        webView.evaluateJavascript(js, null);
    }

    private void injectCssCompat() {
        if (webView == null || cssCompatMode != CssCompatEngine.MODE_FULL) return;
        if (CssCompatEngine.isNativeFastPathHost(currentPageUrl)) return;
        String js = CssCompatEngine.getInlineCompatJs();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            webView.evaluateJavascript(js, null);
        } else {
            webView.loadUrl("javascript:" + js);
        }
    }

    private void injectVideoProbe() {
        if (webView == null) return;
        final int gen = navGeneration;

        String script =
            "(function() {" +
            "  var jacGen = " + gen + ";" +
            "  if (!window.__jacXhrHooked && window.XMLHttpRequest) {" +
            "    window.__jacXhrHooked = true;" +
            "    var origOpen = XMLHttpRequest.prototype.open;" +
            "    XMLHttpRequest.prototype.open = function(method, url) {" +
            "      try {" +
            "        if (url && typeof url === 'string' && url.indexOf('http') === 0 && url.indexOf('blob:') !== 0) {" +
            "          var lu = url.toLowerCase();" +
            "          if (lu.indexOf('.m3u8') !== -1 || lu.indexOf('.mp4') !== -1 || lu.indexOf('.mpd') !== -1) {" +
            "            if (window.JACVideoSniffer) window.JACVideoSniffer.found(url, jacGen, window.location.href);" +
            "          }" +
            "        }" +
            "      } catch(e) {}" +
            "      return origOpen.apply(this, arguments);" +
            "    };" +
            "  }" +
            "  function jacScan() {" +
            "    try {" +
            "      var elements = document.querySelectorAll('video, audio, source');" +
            "      for (var i = 0; i < elements.length; i++) {" +
            "        var el = elements[i];" +
            "        var urls = [el.currentSrc, el.src, el.getAttribute('src')];" +
            "        for (var j = 0; j < urls.length; j++) {" +
            "          var u = urls[j];" +
            "          if (u && u.indexOf('http') === 0 && window.JACVideoSniffer) {" +
            "            window.JACVideoSniffer.found(u, jacGen, window.location.href);" +
            "          }" +
            "        }" +
            "      }" +
            "      var iframes = document.getElementsByTagName('iframe');" +
            "      for (var k = 0; k < iframes.length; k++) {" +
            "        var fsrc = iframes[k].src || iframes[k].getAttribute('data-src') || iframes[k].getAttribute('src');" +
            "        if (fsrc && fsrc.indexOf('http') === 0) {" +
            "          var fs = fsrc.toLowerCase();" +
            "          if (fs.indexOf('embed') !== -1 || fs.indexOf('player') !== -1 ||" +
            "              fs.indexOf('watch') !== -1 || fs.indexOf('vid') !== -1 ||" +
            "              fs.indexOf('stream') !== -1 || fs.indexOf('uqload') !== -1 ||" +
            "              fs.indexOf('dood') !== -1 || fs.indexOf('ok.ru') !== -1 ||" +
            "              fs.indexOf('vk.com') !== -1 || fs.indexOf('mp4upload') !== -1 ||" +
            "              fs.indexOf('upbam') !== -1 || fs.indexOf('govid') !== -1 ||" +
            "              fs.indexOf('vadbam') !== -1 || fs.indexOf('vidshare') !== -1 ||" +
            "              fs.indexOf('vidsharing') !== -1 || fs.indexOf('earnvids') !== -1 ||" +
            "              fs.indexOf('fastved') !== -1 || fs.indexOf('vinovo') !== -1 ||" +
            "              fs.indexOf('m1xdrop') !== -1 || fs.indexOf('rpmvip') !== -1 ||" +
            "              fs.indexOf('upshare') !== -1 || fs.indexOf('seekplayer') !== -1 ||" +
            "              fs.indexOf('luluvdoo') !== -1 || fs.indexOf('vidaraa') !== -1 ||" +
            "              fs.indexOf('updown') !== -1 || fs.indexOf('reviewrate') !== -1 ||" +
            "              fs.indexOf('seeeed') !== -1 || fs.indexOf('filemoon') !== -1) {" +
            "            if (window.JACVideoSniffer && window.JACVideoSniffer.foundEmbed) {" +
            "              window.JACVideoSniffer.foundEmbed(fsrc, jacGen);" +
            "            }" +
            "          }" +
            "        }" +
            "      }" +
            "    } catch(e) {}" +
            "  }" +
            "  jacScan();" +
            "  if (!window.__jacVideoObserver && window.MutationObserver && document.documentElement) {" +
            "    window.__jacVideoObserver = new MutationObserver(function() {" +
            "      jacScan();" +
            "    });" +
            "    window.__jacVideoObserver.observe(document.documentElement, {" +
            "      childList: true, subtree: true, attributes: true" +
            "    });" +
            "  }" +
            "})();";

        if (android.os.Build.VERSION.SDK_INT >= 19) {
            webView.evaluateJavascript(script, null);
        } else {
            webView.loadUrl("javascript:" + script);
        }
    }

    private void clearSniffedVideo() {
        probedEmbeds.clear();
        VideoSniffer.clear();
        runOnUiThread(() -> {
            btnVlc.setEnabled(false);
            btnVlc.setText("▶ VIDEO");
            btnVlc.setBackground(makeButtonBg(0xFF334155));
        });
    }

    private void openInExternalPlayer(boolean forceChooser) {
        final List<VideoSniffer.StreamEntry> entries = VideoSniffer.getEntries();
        final List<String> labels = VideoSniffer.getLabels();

        if (entries.isEmpty()) {
            Toast.makeText(this, "No video stream detected yet", Toast.LENGTH_SHORT).show();
            return;
        }

        if (!forceChooser && internalPlayerEnabled) {
            if (entries.size() == 1) {
                launchInternalPlayer(entries.get(0));
                return;
            }
            final int[] selectedIndex = {0};
            String[] items = labels.toArray(new String[labels.size()]);
            new AlertDialog.Builder(this)
                    .setTitle("Play Stream (" + entries.size() + ")")
                    .setSingleChoiceItems(items, 0, (dialog, which) -> selectedIndex[0] = which)
                    .setPositiveButton("Play", (dialog, which) -> {
                        int idx = selectedIndex[0];
                        if (idx >= 0 && idx < entries.size()) {
                            launchInternalPlayer(entries.get(idx));
                        }
                    })
                    .setNegativeButton("Clear", (dialog, which) -> {
                        clearSniffedVideo();
                        Toast.makeText(this, "Cleared detected streams", Toast.LENGTH_SHORT).show();
                    })
                    .setNeutralButton("Cancel", null)
                    .show();
            return;
        }

        if (forceChooser) {
            if (entries.size() == 1) {
                playWithChooser(entries.get(0).url);
                return;
            }
            String[] items = labels.toArray(new String[labels.size()]);
            new AlertDialog.Builder(this)
                    .setTitle("Choose Stream (" + entries.size() + ")")
                    .setItems(items, (dialog, which) -> {
                        if (which >= 0 && which < entries.size()) {
                            playWithChooser(entries.get(which).url);
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }

        final int[] selectedIndex = {0};
        String[] items = labels.toArray(new String[labels.size()]);
        new AlertDialog.Builder(this)
                .setTitle("Detected Streams (" + entries.size() + ")")
                .setSingleChoiceItems(items, 0, (dialog, which) -> selectedIndex[0] = which)
                .setPositiveButton("Play with VLC", (dialog, which) -> {
                    int idx = selectedIndex[0];
                    if (idx >= 0 && idx < entries.size()) {
                        launchExplicitPlayer(entries.get(idx).url, "org.videolan.vlc", "VLC");
                    }
                })
                .setNeutralButton("Play with TV Player", (dialog, which) -> {
                    int idx = selectedIndex[0];
                    if (idx >= 0 && idx < entries.size()) {
                        launchExplicitPlayer(entries.get(idx).url, "com.rtk.mediabrowser", "TV Player");
                    }
                })
                .setNegativeButton("Clear", (dialog, which) -> {
                    clearSniffedVideo();
                    Toast.makeText(this, "Cleared detected streams", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private boolean isInternalFormatSupported(VideoSniffer.StreamEntry entry) {
        if (entry == null || entry.url == null) return false;
        String lower = entry.url.toLowerCase(java.util.Locale.US);
        int q = lower.indexOf('?');
        String path = (q >= 0) ? lower.substring(0, q) : lower;
        if (path.endsWith(".m4s") || path.endsWith(".mpd")
                || path.endsWith(".mkv") || path.endsWith(".webm")) {
            return false;
        }
        return "HLS".equals(entry.format) || "MP4".equals(entry.format) || "VIDEO".equals(entry.format);
    }

    private void launchInternalPlayer(VideoSniffer.StreamEntry entry) {
        if (!isInternalFormatSupported(entry)) {
            Log.d("JAC_DBG", "INTERNAL_UNSUPPORTED fmt=" + (entry != null ? entry.format : "null")
                    + " url=" + (entry != null ? entry.url : "null"));
            Toast.makeText(this, "Format not supported by built-in player", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            String ua = (webView != null) ? webView.getSettings().getUserAgentString() : "";
            String ref = (entry.pageUrl != null && entry.pageUrl.startsWith("http"))
                    ? entry.pageUrl : currentPageUrl;
            CookieManager cm = CookieManager.getInstance();
            String cookies = cm.getCookie(entry.url);
            if ((cookies == null || cookies.isEmpty()) && ref != null && ref.startsWith("http")) {
                cookies = cm.getCookie(ref);
            }

            suspendWebViewForPlayer();

            Intent intent = new Intent(this, VideoActivity.class);
            intent.putExtra(VideoActivity.EXTRA_URL, entry.url);
            if (ua != null && !ua.isEmpty()) intent.putExtra(VideoActivity.EXTRA_USER_AGENT, ua);
            if (ref != null && !ref.isEmpty()) intent.putExtra(VideoActivity.EXTRA_REFERER, ref);
            if (cookies != null && !cookies.isEmpty()) intent.putExtra(VideoActivity.EXTRA_COOKIES, cookies);
            Log.d("JAC_DBG", "PLAYER_LAUNCH internal fmt=" + entry.format + " url=" + entry.url);
            startActivity(intent);
        } catch (Exception e) {
            Log.e("JAC_DBG", "PLAYER_ERROR internal", e);
            restoreWebViewIfSuspended();
            Toast.makeText(this, "Built-in player failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private boolean isPackageInstalled(String packageName) {
        try {
            getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void launchExplicitPlayer(String url, String packageName, String playerLabel) {
        if (!isPackageInstalled(packageName)) {
            Log.d("JAC_DBG", "PLAYER_MISSING pkg=" + packageName);
            Toast.makeText(this, playerLabel + " is not installed", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(Uri.parse(url), "video/*");
            intent.setPackage(packageName);
            putHeaders(intent, url);
            if ("com.rtk.mediabrowser".equals(packageName)) {
                intent.putExtra("isanywhere", true);
                intent.putExtra("initPos", 0);
                intent.putExtra("len", 1);
                intent.putExtra("net_video", true);
                intent.putExtra("filelist", new String[]{url});
            }
            if (intent.resolveActivity(getPackageManager()) == null) {
                Log.d("JAC_DBG", "PLAYER_NO_HANDLER pkg=" + packageName + " url=" + url);
                Toast.makeText(this, playerLabel + " cannot handle this stream", Toast.LENGTH_LONG).show();
                return;
            }
            Log.d("JAC_DBG", "PLAYER_LAUNCH pkg=" + packageName + " url=" + url);
            startActivity(intent);
        } catch (Exception e) {
            Log.e("JAC_DBG", "PLAYER_ERROR pkg=" + packageName, e);
            Toast.makeText(this, playerLabel + " failed to launch: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void playWithChooser(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(Uri.parse(url), "video/*");
            putHeaders(intent, url);
            startActivity(Intent.createChooser(intent, "Play stream with"));
        } catch (Exception e) {
            Log.e("JAC_DBG", "PLAYER_ERROR chooser", e);
            Toast.makeText(this, "No compatible video player found", Toast.LENGTH_LONG).show();
        }
    }

    private void suspendWebViewForPlayer() {
        exitFullscreen();
        String urlToSave = (webView != null && webView.getUrl() != null && webView.getUrl().startsWith("http"))
                ? webView.getUrl() : currentPageUrl;
        if (urlToSave != null && urlToSave.startsWith("http")) {
            suspendedPageUrl = urlToSave;
        }
        webViewSuspendedForPlayer = true;
        if (webView != null) {
            try {
                webView.stopLoading();
                webView.loadUrl("about:blank");
                webView.clearHistory();
                webView.clearCache(false);
                webView.onPause();
                webView.pauseTimers();
                webContainer.removeView(webView);
                webView.destroy();
            } catch (Exception ignored) {}
            webView = null;
        }
        System.gc();
        Log.d("JAC_DBG", "WEBVIEW_SUSPENDED_RAM url=" + suspendedPageUrl);
    }

    private void restoreWebViewIfSuspended() {
        if (!webViewSuspendedForPlayer && webView != null) return;
        webViewSuspendedForPlayer = false;
        String target = (suspendedPageUrl != null && suspendedPageUrl.startsWith("http"))
                ? suspendedPageUrl : activeHomeUrl();
        suspendedPageUrl = null;
        if (webView == null) {
            initWebView();
        }
        Log.d("JAC_DBG", "WEBVIEW_RESTORED url=" + target);
        navigateTo(target);
    }

    private void resetWebViewRam() {
        exitFullscreen();
        String currentUrl = (webView != null) ? webView.getUrl() : null;
        if (webView != null) {
            webView.stopLoading();
            webView.clearCache(true);
            webView.clearHistory();
            webContainer.removeView(webView);
            webView.destroy();
            webView = null;
        }
        clearSniffedVideo();
        System.gc();
        initWebView();
        if (currentUrl != null && currentUrl.startsWith("http")) {
            webView.loadUrl(currentUrl);
        } else {
            loadStartPage();
        }
        updateRamLabel();
        Toast.makeText(this, "RAM reset (blocked " + blockedCount + " ads)", Toast.LENGTH_SHORT).show();
    }

    private String extractOrigin(String rawUrl) {
        try {
            java.net.URL u = new java.net.URL(rawUrl);
            return u.getProtocol() + "://" + u.getHost() + "/";
        } catch (Exception e) {
            return rawUrl.endsWith("/") ? rawUrl : (rawUrl + "/");
        }
    }

    private void navigateTo(String raw) {
        if (raw == null) return;
        String q = raw.trim();
        if (q.isEmpty()) return;

        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(urlInput.getWindowToken(), 0);

        String target;
        if (q.startsWith("http://") || q.startsWith("https://")) {
            target = q;
        } else if (q.contains(".") && !q.contains(" ")) {
            target = "https://" + q;
        } else {
            String curLower = currentPageUrl.toLowerCase(java.util.Locale.US);
            if (activeProfile == PROFILE_YOUTUBE || curLower.contains("youtube.com")) {
                target = "https://www.youtube.com/results?search_query=" + Uri.encode(q);
            } else if (activeProfile == PROFILE_TOPCINEMA || curLower.contains("topcinema")) {
                String base = extractOrigin(topCinemaBaseUrl);
                target = base + "search/?query=" + Uri.encode(q) + "&type=all";
            } else if (activeProfile == PROFILE_MYCIMA || curLower.contains("my-cima") || curLower.contains("mycima")) {
                String base = extractOrigin(myCimaBaseUrl);
                target = base + "search.php?keywords=" + Uri.encode(q);
            } else {
                String base = extractOrigin(arabSeedBaseUrl);
                target = base + "find/?find=" + Uri.encode(q);
            }
        }

        navGeneration++;
        clearSniffedVideo();
        currentPageUrl = target;
        urlInput.setText(target);
        urlInput.clearFocus();
        startLoadWatchdog(target, navGeneration);
        if (webView != null) {
            Log.d("JAC_DBG", "NAVIGATE url=" + target);
            webView.loadUrl(target);
            webView.requestFocus();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        int newProf = resolveProfileFromIntent(intent);
        boolean switched = (newProf != activeProfile);
        applyAppProfile(newProf, switched);
        if (webView == null) {
            webViewSuspendedForPlayer = false;
            suspendedPageUrl = null;
            initWebView();
        }
        if (intent != null && intent.getDataString() != null) {
            navigateTo(intent.getDataString());
        } else if (switched || (intent != null && Intent.ACTION_MAIN.equals(intent.getAction()))) {
            navigateTo(activeHomeUrl());
        }
    }

    private String activeHomeUrl() {
        if (activeProfile == PROFILE_YOUTUBE) return DEFAULT_YOUTUBE_URL;
        if (activeProfile == PROFILE_TOPCINEMA) return topCinemaBaseUrl;
        if (activeProfile == PROFILE_MYCIMA) return myCimaBaseUrl;
        return arabSeedBaseUrl;
    }

    private int resolveProfileFromIntent(Intent intent) {
        if (intent != null) {
            if (intent.getComponent() != null) {
                String cls = intent.getComponent().getClassName();
                if (cls != null && cls.endsWith("YouTubeLauncher")) return PROFILE_YOUTUBE;
                if (cls != null && cls.endsWith("TopCinemaLauncher")) return PROFILE_TOPCINEMA;
                if (cls != null && cls.endsWith("MyCimaLauncher")) return PROFILE_MYCIMA;
                if (cls != null && (cls.endsWith("ArabSeedLauncher") || cls.endsWith("Cima4uLauncher"))) return PROFILE_ARABSEED;
            }
            String data = intent.getDataString();
            if (data != null) {
                String lower = data.toLowerCase(java.util.Locale.US);
                if (lower.contains("youtube.com") || lower.contains("youtu.be")) return PROFILE_YOUTUBE;
                if (lower.contains("topcinema")) return PROFILE_TOPCINEMA;
                if (lower.contains("my-cima") || lower.contains("mycima")) return PROFILE_MYCIMA;
                if (lower.contains("arabseed")) return PROFILE_ARABSEED;
            }
        }
        return activeProfile;
    }

    private void applyAppProfile(int newProfile, boolean switchingWhileOpen) {
        activeProfile = newProfile;
        if (topToolBar != null) {
            topToolBar.setVisibility(activeProfile == PROFILE_YOUTUBE ? View.GONE : View.VISIBLE);
        }
        if (urlInput != null) {
            if (activeProfile == PROFILE_YOUTUBE) {
                urlInput.setHint("Search YouTube...");
            } else if (activeProfile == PROFILE_TOPCINEMA) {
                urlInput.setHint("ابحث في TopCinema...");
            } else if (activeProfile == PROFILE_MYCIMA) {
                urlInput.setHint("ابحث في MyCima...");
            } else {
                urlInput.setHint("ابحث في ArabSeed...");
            }
        }
        if (switchingWhileOpen && webView != null) {
            webView.stopLoading();
            clearSniffedVideo();
            webView.clearCache(false);
            webView.clearHistory();
        }
    }

    private void loadStartPage() {
        navigateTo(activeHomeUrl());
    }

    private void killRivalApps() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            for (String pkg : RIVAL_YT_PKGS) {
                am.killBackgroundProcesses(pkg);
            }
        } catch (Exception ignored) {}
    }

    private void scheduleKillRivalApps() {
        killRivalApps();
        loadWatchdog.postDelayed(() -> killRivalApps(), 1500);
        loadWatchdog.postDelayed(() -> killRivalApps(), 4000);
    }

    private void showDomainDialog() {
        final int prof = activeProfile;
        final String cur = (prof == PROFILE_TOPCINEMA) ? topCinemaBaseUrl
                : (prof == PROFILE_MYCIMA) ? myCimaBaseUrl : arabSeedBaseUrl;
        final String title = (prof == PROFILE_TOPCINEMA) ? "TopCinema Domain"
                : (prof == PROFILE_MYCIMA) ? "MyCima URL" : "ArabSeed URL";
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(cur);
        input.setSelection(cur.length());
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(input)
                .setPositiveButton("Save & Open", (d, w) -> {
                    String raw = input.getText().toString().trim();
                    if (raw.isEmpty()) return;
                    if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
                        raw = "https://" + raw;
                    }
                    if (!raw.endsWith("/") && !raw.endsWith(".php")) raw = raw + "/";
                    SharedPreferences.Editor ed = getSharedPreferences(PREFS_CIMA, MODE_PRIVATE).edit();
                    if (prof == PROFILE_TOPCINEMA) {
                        topCinemaBaseUrl = raw;
                        ed.putString(KEY_TOPCINEMA_BASE_URL, raw).apply();
                    } else if (prof == PROFILE_MYCIMA) {
                        myCimaBaseUrl = raw;
                        ed.putString(KEY_MYCIMA_BASE_URL, raw).apply();
                    } else {
                        arabSeedBaseUrl = raw;
                        ed.putString(KEY_ARABSEED_BASE_URL, raw).apply();
                    }
                    navigateTo(raw);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void updateRamLabel() {
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        if (am != null) {
            am.getMemoryInfo(mi);
            long freeMb = mi.availMem / (1024 * 1024);
            btnRam.setText("♻ " + freeMb + "MB");
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW && webView != null) {
            webView.clearCache(false);
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (webView != null) webView.clearCache(false);
    }

    @Override
    public void onBackPressed() {
        if (customView != null) {
            exitFullscreen();
        } else if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("Exit")
                    .setMessage("Are you sure you want to exit?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Exit", (d, w) -> flushAndExitApp())
                    .show();
        }
    }

    private void flushAndExitApp() {
        cancelLoadWatchdog();
        clearSniffedVideo();
        exitFullscreen();
        if (webView != null) {
            try {
                webView.stopLoading();
                webView.loadUrl("about:blank");
                webView.clearHistory();
                webView.clearCache(false);
                webView.onPause();
                webView.pauseTimers();
                webContainer.removeAllViews();
                webView.destroy();
            } catch (Exception ignored) {}
            webView = null;
        }
        finish();
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() ->
                android.os.Process.killProcess(android.os.Process.myPid()), 150);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) {
            webView.onPause();
            webView.pauseTimers();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        scheduleKillRivalApps();
        if (webViewSuspendedForPlayer || webView == null) {
            restoreWebViewIfSuspended();
        } else {
            webView.onResume();
            webView.resumeTimers();
        }
        updateRamLabel();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            killRivalApps();
        }
    }

    @Override
    protected void onDestroy() {
        cancelLoadWatchdog();
        if (exitReceiverRegistered) {
            try { unregisterReceiver(exitReceiver); } catch (Exception ignored) {}
            exitReceiverRegistered = false;
        }
        exitFullscreen();
        if (webView != null) {
            webView.clearCache(false);
            webContainer.removeAllViews();
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private Button addToolBtn(LinearLayout parent, String text, int color, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(11);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setBackground(makeButtonBg(color));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        lp.rightMargin = dp(4);
        parent.addView(b, lp);
        return b;
    }

    private StateListDrawable makeButtonBg(int baseColor) {
        StateListDrawable sld = new StateListDrawable();
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(baseColor);
        focused.setCornerRadius(dp(7));
        focused.setStroke(dp(2), 0xFF38BDF8);

        GradientDrawable normal = new GradientDrawable();
        normal.setColor(baseColor);
        normal.setCornerRadius(dp(7));
        normal.setStroke(dp(1), 0x33476999);

        sld.addState(new int[]{android.R.attr.state_focused}, focused);
        sld.addState(new int[]{android.R.attr.state_pressed}, focused);
        sld.addState(new int[]{}, normal);
        return sld;
    }

    private void startLoadWatchdog(final String targetUrl, final int gen) {
        cancelLoadWatchdog();
        lastLoggedProgress = -1;
        probeInjectedForGen = false;
        loadStallRunnable = new Runnable() {
            @Override
            public void run() {
                if (gen != navGeneration) return;
                Log.w("JAC_DBG", "LOAD_STALL progress=" + lastLoggedProgress + " url=" + targetUrl);
                if (lastLoggedProgress < 25) {
                    Toast.makeText(MainActivity.this,
                            "Site slow or blocked by KitKat TLS/Cloudflare (" + lastLoggedProgress + "%)",
                            Toast.LENGTH_LONG).show();
                }
            }
        };
        loadWatchdog.postDelayed(loadStallRunnable, 15000);
    }

    private void cancelLoadWatchdog() {
        if (loadStallRunnable != null) {
            loadWatchdog.removeCallbacks(loadStallRunnable);
            loadStallRunnable = null;
        }
    }

    private int dp(int v) {
        return Math.round(v * dp);
    }
}
