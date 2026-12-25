package com.jac.litebrowser;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone fullscreen hardware-accelerated video player using android.media.MediaPlayer
 * and SurfaceView with a lightweight programmatic overlay.
 */
public class VideoActivity extends Activity implements
        SurfaceHolder.Callback,
        MediaPlayer.OnPreparedListener,
        MediaPlayer.OnCompletionListener,
        MediaPlayer.OnErrorListener,
        MediaPlayer.OnInfoListener,
        MediaPlayer.OnVideoSizeChangedListener,
        MediaPlayer.OnBufferingUpdateListener,
        MediaPlayer.OnSeekCompleteListener {

    public static final String TAG = "JAC_PLAYER";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_AUDIO_URL = "audioUrl";
    public static final String EXTRA_USER_AGENT = "userAgent";
    public static final String EXTRA_REFERER = "referer";
    public static final String EXTRA_COOKIES = "cookies";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_THUMB_URL = "thumbUrl";
    public static final String EXTRA_QUALITY_LABELS = "qualityLabels";
    public static final String EXTRA_QUALITY_URLS = "qualityUrls";
    public static final String EXTRA_SHORTS_IDS = "shortsIds";
    public static final String EXTRA_SHORTS_INDEX = "shortsIndex";

    private static final int OVERLAY_HIDE_DELAY_MS = 4000;
    private static final int OVERLAY_FADE_MS = 200;
    private static final int CENTER_ICON_DELAY_MS = 800;
    private static final int SEEK_LABEL_DURATION_MS = 1000;
    private static final int TOGGLE_DEBOUNCE_MS = 300;
    private static final int PROGRESS_TICK_MS = 500;
    private static final int SEEK_DEBOUNCE_MS = 300;
    private static final int SEEK_STEP_MS = 10000;

    private static final int MSG_HIDE_OVERLAY = 1;
    private static final int MSG_TICK_PROGRESS = 2;
    private static final int MSG_COMMIT_SEEK = 3;
    private static final int MSG_HIDE_SEEK_LABEL = 4;
    private static final int MSG_FADE_CENTER_ICON = 5;
    private static final int MSG_COMMIT_BAR_SEEK = 6;

    private FrameLayout rootLayout;
    private SurfaceView surfaceView;
    private SurfaceHolder surfaceHolder;
    private ImageView posterView;
    private String thumbUrl;
    private ProgressBar bufferingBar;
    private LinearLayout topOverlay;
    private TextView titleText;
    private LinearLayout overlayBar;
    private TextView seekDeltaText;
    private TextView statusText;
    private TextView qualityBtn;
    private final java.util.List<FetchVSniffer.QualityVariant> qualityVariants = new java.util.ArrayList<FetchVSniffer.QualityVariant>();
    private String activeQualityLabel = "Auto";
    private int pendingResumePosMs = -1;
    private int lastKnownPosMs = 0;
    private int autoRetryCount = 0;
    private long lastRetryMs = 0L;
    private String activeStreamUrl = null;
    private String lastGoodStreamUrl = null;
    private String lastGoodQualityLabel = null;
    private boolean isSwitchingQuality = false;
    private Bitmap cachedPosterBitmap = null;
    private TextView timeText;
    private YtProgressBarView progressBarView;
    private CenterIconView centerIconView;
    private String videoTitle;
    private String[] shortsIds;
    private int shortsIndex = -1;
    private int consecutiveShortErrors = 0;
    private volatile boolean loadingMoreShorts = false;
    private volatile boolean pendingNextShortAfterLoad = false;
    private boolean overlayVisible = false;
    private boolean isPaused = false;
    private boolean touchScrubbing = false;
    private long lastToggleMs = 0L;
    private float uiDensity = 1.0f;
    private final AtomicInteger playGen = new AtomicInteger(0);
    private final java.util.concurrent.ExecutorService mpExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "jac-mp-worker");
                    t.setDaemon(true);
                    return t;
                }
            });

    private MediaPlayer mediaPlayer;
    private MediaPlayer audioPlayer;
    private volatile boolean audioPrepared = false;
    private LocalMediaProxy mediaProxy;
    private final PlayerHandler handler = new PlayerHandler(this);

    private String sourceUrl;
    private String audioSourceUrl;
    private String audioPlaybackUri;
    private String userAgent;
    private String referer;
    private String cookies;
    private String playbackUri;
    private boolean surfaceReady = false;
    private boolean isPrepared = false;
    private boolean isReleased = false;
    private int pendingSeekDeltaMs = 0;
    private int seekPreviewBaseMs = -1;
    private volatile int cachedDurationMs = 0;
    private int pendingBarSeekMs = -1;
    private int videoWidth = 0;
    private int videoHeight = 0;
    private long prepareStartMs = 0L;

    private static final class PlayerHandler extends Handler {
        private final WeakReference<VideoActivity> activityRef;

        PlayerHandler(VideoActivity activity) {
            super(Looper.getMainLooper());
            this.activityRef = new WeakReference<VideoActivity>(activity);
        }

        @Override
        public void handleMessage(Message msg) {
            VideoActivity act = activityRef.get();
            if (act == null || act.isFinishing() || act.isReleased) return;

            switch (msg.what) {
                case MSG_HIDE_OVERLAY:
                    if (!act.isPaused) {
                        act.hideOverlay();
                    }
                    break;
                case MSG_TICK_PROGRESS:
                    act.updateProgressUi();
                    sendEmptyMessageDelayed(MSG_TICK_PROGRESS, act.overlayVisible ? PROGRESS_TICK_MS : 2000);
                    break;
                case MSG_COMMIT_SEEK:
                    act.commitPendingSeek();
                    break;
                case MSG_COMMIT_BAR_SEEK:
                    act.commitBarSeek();
                    break;
                case MSG_HIDE_SEEK_LABEL:
                    act.hideSeekLabel();
                    break;
                case MSG_FADE_CENTER_ICON:
                    act.fadeOutCenterIcon();
                    break;
                default:
                    break;
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        Intent intent = getIntent();
        sourceUrl = (intent != null) ? intent.getStringExtra(EXTRA_URL) : null;
        if (sourceUrl == null || sourceUrl.trim().isEmpty()) {
            Log.e(TAG, "Missing url extra");
            Toast.makeText(this, "No video URL provided", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        sourceUrl = sourceUrl.trim();
        activeStreamUrl = sourceUrl;
        lastGoodStreamUrl = sourceUrl;
        audioSourceUrl = intent.getStringExtra(EXTRA_AUDIO_URL);
        userAgent = intent.getStringExtra(EXTRA_USER_AGENT);
        referer = intent.getStringExtra(EXTRA_REFERER);
        cookies = intent.getStringExtra(EXTRA_COOKIES);
        videoTitle = intent.getStringExtra(EXTRA_TITLE);
        thumbUrl = intent.getStringExtra(EXTRA_THUMB_URL);
        String[] initQLabels = intent.getStringArrayExtra(EXTRA_QUALITY_LABELS);
        String[] initQUrls = intent.getStringArrayExtra(EXTRA_QUALITY_URLS);
        if (initQLabels != null && initQUrls != null && initQLabels.length == initQUrls.length) {
            for (int i = 0; i < initQLabels.length; i++) {
                qualityVariants.add(new FetchVSniffer.QualityVariant(initQLabels[i], initQUrls[i], 0));
            }
            if (!qualityVariants.isEmpty()) {
                activeQualityLabel = qualityVariants.get(0).label;
                for (FetchVSniffer.QualityVariant qv : qualityVariants) {
                    if (qv.url != null && qv.url.equals(sourceUrl)) {
                        activeQualityLabel = qv.label;
                        break;
                    }
                }
            }
        }
        shortsIds = intent.getStringArrayExtra(EXTRA_SHORTS_IDS);
        shortsIndex = intent.getIntExtra(EXTRA_SHORTS_INDEX, -1);

        if (sourceUrl.startsWith("http://") || sourceUrl.startsWith("https://")) {
            try {
                mediaProxy = new LocalMediaProxy();
                mediaProxy.setErrorCallback(new LocalMediaProxy.ErrorCallback() {
                    @Override
                    public void onUnsupportedFormat(final String message) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!isReleased) {
                                    failAndExit(message);
                                }
                            }
                        });
                    }
                });
                mediaProxy.setQualityCallback(new LocalMediaProxy.QualityCallback() {
                    @Override
                    public void onQualitiesDetected(final java.util.List<FetchVSniffer.QualityVariant> variants) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (isReleased || variants == null || variants.isEmpty()) return;
                                qualityVariants.clear();
                                qualityVariants.add(new FetchVSniffer.QualityVariant("Auto", sourceUrl, 0));
                                qualityVariants.addAll(variants);
                                updateQualityButtonLabel();
                                StringBuilder qsb = new StringBuilder();
                                for (int qi = 0; qi < variants.size(); qi++) {
                                    if (qi > 0) qsb.append(", ");
                                    qsb.append(variants.get(qi).label);
                                }
                                Log.d(TAG, "HLS qualities detected (" + variants.size() + "): " + qsb.toString());
                            }
                        });
                    }
                });
                mediaProxy.start();
                playbackUri = mediaProxy.registerSession(sourceUrl, userAgent, referer, cookies);
                if (audioSourceUrl != null && (audioSourceUrl.startsWith("http://") || audioSourceUrl.startsWith("https://"))) {
                    audioPlaybackUri = mediaProxy.registerSession(audioSourceUrl, userAgent, referer, cookies);
                }
                Log.d(TAG, "Proxying via " + playbackUri);
            } catch (Exception e) {
                Log.e(TAG, "Failed to start LocalMediaProxy", e);
                Toast.makeText(this, "Proxy error: " + e.getMessage(), Toast.LENGTH_LONG).show();
                finish();
                return;
            }
        } else {
            playbackUri = sourceUrl;
        }

        buildUi();
        setContentView(rootLayout);
    }

    private void buildUi() {
        float dp = getResources().getDisplayMetrics().density;
        uiDensity = dp;

        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(Color.BLACK);
        rootLayout.setFocusable(false);
        rootLayout.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                togglePlayPause();
            }
        });

        surfaceView = new SurfaceView(this);
        surfaceView.setKeepScreenOn(true);
        surfaceView.setFocusable(false);
        surfaceView.setClickable(false);
        FrameLayout.LayoutParams svLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        svLp.gravity = Gravity.CENTER;
        rootLayout.addView(surfaceView, svLp);

        surfaceHolder = surfaceView.getHolder();
        surfaceHolder.addCallback(this);

        posterView = new ImageView(this);
        posterView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        posterView.setBackgroundColor(Color.BLACK);
        posterView.setColorFilter(0x55000000);
        posterView.setImageDrawable(null);
        posterView.setAlpha(1f);
        posterView.setVisibility(View.VISIBLE);
        rootLayout.addView(posterView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        loadPosterAsync(thumbUrl);

        bufferingBar = new ProgressBar(this, null, android.R.attr.progressBarStyleLarge);
        FrameLayout.LayoutParams pbLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbLp.gravity = Gravity.CENTER;
        rootLayout.addView(bufferingBar, pbLp);

        // Center play/pause flash indicator (about 80px icon inside semi-transparent dark circle)
        centerIconView = new CenterIconView(this, dp);
        centerIconView.setVisibility(View.GONE);
        centerIconView.setAlpha(0f);
        int ciSize = Math.round(112 * dp);
        FrameLayout.LayoutParams ciLp = new FrameLayout.LayoutParams(ciSize, ciSize);
        ciLp.gravity = Gravity.CENTER;
        rootLayout.addView(centerIconView, ciLp);

        // Top dark gradient with 28px single-line video title (ellipsis)
        topOverlay = new LinearLayout(this);
        topOverlay.setOrientation(LinearLayout.VERTICAL);
        topOverlay.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xCC000000, 0x00000000}));
        topOverlay.setPadding(Math.round(48 * dp), Math.round(28 * dp), Math.round(48 * dp), Math.round(32 * dp));
        topOverlay.setAlpha(0f);
        topOverlay.setVisibility(View.GONE);
        topOverlay.setClickable(true);

        titleText = new TextView(this);
        titleText.setTextColor(Color.WHITE);
        titleText.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28f * dp);
        titleText.setTypeface(Typeface.DEFAULT_BOLD);
        titleText.setSingleLine(true);
        titleText.setEllipsize(TextUtils.TruncateAt.END);
        String initTitle = (videoTitle != null && !videoTitle.trim().isEmpty()) ? videoTitle.trim() : "Playing";
        titleText.setText(initTitle);
        topOverlay.addView(titleText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP;
        rootLayout.addView(topOverlay, topLp);

        // Bottom dark gradient inside 48px safe L/R margin and ~40px bottom edge
        overlayBar = new LinearLayout(this);
        overlayBar.setOrientation(LinearLayout.VERTICAL);
        overlayBar.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0xD9000000, 0x00000000}));
        overlayBar.setPadding(Math.round(48 * dp), Math.round(32 * dp), Math.round(48 * dp), Math.round(40 * dp));
        overlayBar.setAlpha(0f);
        overlayBar.setVisibility(View.GONE);
        overlayBar.setClickable(true);

        seekDeltaText = new TextView(this);
        seekDeltaText.setTextColor(Color.WHITE);
        seekDeltaText.setTextSize(TypedValue.COMPLEX_UNIT_PX, 20f * dp);
        seekDeltaText.setTypeface(Typeface.DEFAULT_BOLD);
        seekDeltaText.setVisibility(View.GONE);
        LinearLayout.LayoutParams sdLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sdLp.bottomMargin = Math.round(4 * dp);
        overlayBar.addView(seekDeltaText, sdLp);

        LinearLayout infoRow = new LinearLayout(this);
        infoRow.setOrientation(LinearLayout.HORIZONTAL);
        infoRow.setGravity(Gravity.CENTER_VERTICAL);

        timeText = new TextView(this);
        timeText.setTextSize(TypedValue.COMPLEX_UNIT_PX, 20f * dp);
        updateTimeLabel(0, 0);
        infoRow.addView(timeText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusText = new TextView(this);
        statusText.setTextColor(0xB3FFFFFF);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16f * dp);
        statusText.setGravity(Gravity.END);
        statusText.setSingleLine(true);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        statusText.setText("Loading...");
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        stLp.leftMargin = Math.round(16 * dp);
        infoRow.addView(statusText, stLp);

        qualityBtn = new TextView(this);
        qualityBtn.setTextColor(Color.WHITE);
        qualityBtn.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16f * dp);
        qualityBtn.setTypeface(Typeface.DEFAULT_BOLD);
        qualityBtn.setPadding(Math.round(14 * dp), Math.round(6 * dp), Math.round(14 * dp), Math.round(6 * dp));
        qualityBtn.setFocusable(true);
        qualityBtn.setFocusableInTouchMode(false);
        qualityBtn.setClickable(true);
        updateQualityButtonStyle(false);
        updateQualityButtonLabel();
        qualityBtn.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                updateQualityButtonStyle(hasFocus);
                if (hasFocus) showOverlay();
            }
        });
        qualityBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showQualityDialog();
            }
        });
        LinearLayout.LayoutParams qbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qbLp.leftMargin = Math.round(14 * dp);
        infoRow.addView(qualityBtn, qbLp);

        LinearLayout.LayoutParams irLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        irLp.bottomMargin = Math.round(6 * dp);
        overlayBar.addView(infoRow, irLp);

        progressBarView = new YtProgressBarView(this, dp);
        progressBarView.setFocusable(true);
        progressBarView.setFocusableInTouchMode(false);
        progressBarView.setClickable(true);
        progressBarView.setBackground(null);
        progressBarView.setSeekListener(new YtProgressBarView.SeekListener() {
            @Override
            public void onSeekPreview(float fraction) {
                showOverlay();
                int dur = cachedDurationMs;
                if (!isPrepared || mediaPlayer == null || dur <= 0) return;
                touchScrubbing = true;
                int target = Math.max(0, Math.min(dur, Math.round(dur * fraction)));
                updateTimeLabel(target, dur);
                if (seekDeltaText != null) {
                    seekDeltaText.setText(formatMs(target));
                    seekDeltaText.setVisibility(View.VISIBLE);
                }
                handler.removeMessages(MSG_HIDE_SEEK_LABEL);
            }

            @Override
            public void onSeekCommit(float fraction) {
                touchScrubbing = false;
                showOverlay();
                int dur = cachedDurationMs;
                if (!isPrepared || mediaPlayer == null || dur <= 0) {
                    hideSeekLabel();
                    return;
                }
                int target = Math.max(0, Math.min(dur, Math.round(dur * fraction)));
                pendingBarSeekMs = target;
                updateTimeLabel(target, dur);
                if (seekDeltaText != null) {
                    seekDeltaText.setText(formatMs(target));
                    seekDeltaText.setVisibility(View.VISIBLE);
                }
                handler.removeMessages(MSG_HIDE_SEEK_LABEL);
                handler.sendEmptyMessageDelayed(MSG_HIDE_SEEK_LABEL, SEEK_LABEL_DURATION_MS);
                handler.removeMessages(MSG_COMMIT_BAR_SEEK);
                handler.sendEmptyMessageDelayed(MSG_COMMIT_BAR_SEEK, 250);
            }
        });
        overlayBar.addView(progressBarView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(28 * dp)));

        FrameLayout.LayoutParams ovLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ovLp.gravity = Gravity.BOTTOM;
        rootLayout.addView(overlayBar, ovLp);
    }

    @Override
    protected void onResume() {
        super.onResume();
        isReleased = false;
        showOverlay();
    }

    @Override
    protected void onPause() {
        super.onPause();
        releasePlayerAndResources();
        if (!isFinishing()) {
            finish();
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Log.d(TAG, "surfaceCreated");
        surfaceReady = true;
        if (!isReleased && mediaPlayer == null && playbackUri != null) {
            startPlayback(playbackUri);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        applyAspectRatio();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.d(TAG, "surfaceDestroyed");
        surfaceReady = false;
        final MediaPlayer mp = mediaPlayer;
        if (mp != null) {
            try { mp.setDisplay(null); } catch (Exception ignored) {}
        }
    }

    private void startPlayback(final String uriStr) {
        if (!surfaceReady || isReleased || uriStr == null) return;
        releaseMediaPlayerOnly();

        final int gen = playGen.incrementAndGet();
        isPrepared = false;
        bufferingBar.setVisibility(View.VISIBLE);
        statusText.setText("Buffering...");
        prepareStartMs = System.currentTimeMillis();

        mpExecutor.execute(new Runnable() {
            @Override
            public void run() {
                MediaPlayer mp = null;
                try {
                    if (isReleased || gen != playGen.get()) return;
                    mp = new MediaPlayer();
                    boolean rtkMode = (audioPlaybackUri == null) && isRtkPlayerServiceAlive()
                            && tryInvoke(mp, "setPlayerType", new Class<?>[]{int.class}, 6);
                    Log.d(TAG, "MediaPlayer rtkMode=" + rtkMode);
                    mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                    mp.setScreenOnWhilePlaying(true);
                    mp.setOnPreparedListener(VideoActivity.this);
                    mp.setOnCompletionListener(VideoActivity.this);
                    mp.setOnErrorListener(VideoActivity.this);
                    mp.setOnInfoListener(VideoActivity.this);
                    mp.setOnVideoSizeChangedListener(VideoActivity.this);
                    mp.setOnBufferingUpdateListener(VideoActivity.this);
                    mp.setOnSeekCompleteListener(VideoActivity.this);

                    Log.d(TAG, "setDataSource uri=" + uriStr);
                    if (uriStr.startsWith("/")) {
                        mp.setDataSource(uriStr);
                    } else {
                        mp.setDataSource(VideoActivity.this, Uri.parse(uriStr));
                    }
                    if (rtkMode) {
                        tryInvoke(mp, "setParameter", new Class<?>[]{int.class, int.class}, 1400, 1);
                        tryInvoke(mp, "setParameter", new Class<?>[]{int.class, int.class}, 1500, 1);
                        if (!tryInvoke(mp, "setDisplay", new Class<?>[]{SurfaceHolder.class, boolean.class}, surfaceHolder, true)) {
                            mp.setDisplay(surfaceHolder);
                        }
                    } else {
                        mp.setDisplay(surfaceHolder);
                    }
                    if (isReleased || gen != playGen.get() || !surfaceReady) {
                        try { mp.setDisplay(null); } catch (Exception ignored) {}
                        try { mp.release(); } catch (Exception ignored) {}
                        return;
                    }
                    mediaPlayer = mp;
                    mp.prepareAsync();
                    if (audioPlaybackUri != null) {
                        try {
                            audioPrepared = false;
                            MediaPlayer ap = new MediaPlayer();
                            ap.setAudioStreamType(AudioManager.STREAM_MUSIC);
                            ap.setDataSource(VideoActivity.this, Uri.parse(audioPlaybackUri));
                            ap.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                                @Override
                                public void onPrepared(MediaPlayer amp) {
                                    if (isReleased || amp != audioPlayer) return;
                                    audioPrepared = true;
                                    Log.d(TAG, "AudioPlayer onPrepared");
                                    if (isPrepared && mediaPlayer != null && !isPaused) {
                                        try {
                                            if (!mediaPlayer.isPlaying()) mediaPlayer.start();
                                            int pos = mediaPlayer.getCurrentPosition();
                                            if (pos > 150) amp.seekTo(pos);
                                            amp.start();
                                            Log.d(TAG, "AudioPlayer synced start pos=" + pos);
                                        } catch (Exception ignored) {}
                                    }
                                }
                            });
                            ap.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                                @Override
                                public boolean onError(MediaPlayer amp, int what, int extra) {
                                    Log.w(TAG, "AudioPlayer error what=" + what + " extra=" + extra);
                                    audioPrepared = false;
                                    return true;
                                }
                            });
                            audioPlayer = ap;
                            ap.prepareAsync();
                        } catch (Exception ae) {
                            Log.w(TAG, "AudioPlayer init failed: " + ae.getMessage());
                        }
                    }
                } catch (final Exception e) {
                    if (mp != null) {
                        try { mp.setDisplay(null); } catch (Exception ignored) {}
                        try { mp.release(); } catch (Exception ignored) {}
                    }
                    Log.e(TAG, "Failed to initialize MediaPlayer", e);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (!isReleased && gen == playGen.get()) {
                                failAndExit("Playback init failed: " + e.getMessage());
                            }
                        }
                    });
                }
            }
        });
    }

    private static boolean isRtkPlayerServiceAlive() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            java.lang.reflect.Method check = sm.getMethod("checkService", String.class);
            return check.invoke(null, "media.rtkplayer") != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private void enableRealtekTvAudio() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Object tv = getSystemService("tv");
                    if (tv == null) return;
                    tryInvoke(tv, "setSource", new Class<?>[]{int.class}, 24);
                    tryInvoke(tv, "setAndroidMode", new Class<?>[]{int.class}, 0);
                    tryInvoke(tv, "setMute", new Class<?>[]{boolean.class}, false);
                } catch (Throwable t) {
                    Log.w(TAG, "TvManager init skipped: " + t.getMessage());
                }
            }
        }, "jac-tv-audio");
        t.setDaemon(true);
        t.start();
    }

    private static boolean tryInvoke(Object target, String name, Class<?>[] types, Object... args) {
        try {
            java.lang.reflect.Method m = target.getClass().getMethod(name, types);
            m.invoke(target, args);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Reflect " + name + " skipped: " + t.getMessage());
            return false;
        }
    }

    @Override
    public void onPrepared(MediaPlayer mp) {
        if (isReleased || mp != mediaPlayer) return;
        isPrepared = true;
        consecutiveShortErrors = 0;
        long elapsed = System.currentTimeMillis() - prepareStartMs;
        int dur = 0;
        try {
            dur = mp.getDuration();
            videoWidth = mp.getVideoWidth();
            videoHeight = mp.getVideoHeight();
        } catch (Exception ignored) {
        }
        Log.d(TAG, "onPrepared in " + elapsed + "ms size=" + videoWidth + "x" + videoHeight + " dur=" + dur + "ms");

        cachedDurationMs = dur;
        isPaused = false;
        applyAspectRatio();
        bufferingBar.setVisibility(View.GONE);
        if (titleText != null) titleText.setText(playingLabel());
        statusText.setText(playingLabel());
        isSwitchingQuality = false;
        if (activeStreamUrl != null) {
            lastGoodStreamUrl = activeStreamUrl;
            lastGoodQualityLabel = activeQualityLabel;
        }
        if ("Auto".equals(activeQualityLabel) && videoHeight > 0) {
            activeQualityLabel = videoHeight + "p";
            updateQualityButtonLabel();
        }
        if (audioPlaybackUri == null || audioPrepared) {
            mp.start();
        } else {
            // JAC_AVSYNC_TIMEOUT: do not wait forever for audio
            final MediaPlayer fmp = mp;
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (!isFinishing() && !isPaused && !fmp.isPlaying()) {
                            Log.w(TAG, "Audio not ready after 3s - starting video anyway");
                            fmp.start();
                        }
                    } catch (Exception ignored) {}
                }
            }, 3000);
        }
        if (audioPlayer != null && audioPrepared && !isPaused) {
            try {
                int apos = mp.getCurrentPosition();
                if (apos > 0) audioPlayer.seekTo(apos);
                audioPlayer.start();
                Log.d(TAG, "AudioPlayer started from video onPrepared pos=" + apos);
            } catch (Exception ignored) {}
        }
        final int resumeTarget = pendingResumePosMs;
        pendingResumePosMs = -1;
        if (resumeTarget >= 12000 && dur > 0 && resumeTarget < dur - 1500) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!isReleased && isPrepared && mediaPlayer != null) {
                        try { mediaPlayer.seekTo(resumeTarget); } catch (Exception ignored) {}
                    }
                }
            }, 250);
        }
        handler.postDelayed(new Runnable() { @Override public void run() { hidePoster(); } }, 2500);
        updateProgressUi();

        handler.removeMessages(MSG_TICK_PROGRESS);
        handler.sendEmptyMessage(MSG_TICK_PROGRESS);
        showOverlay();
    }

    @Override
    public void onVideoSizeChanged(MediaPlayer mp, int width, int height) {
        Log.d(TAG, "onVideoSizeChanged " + width + "x" + height);
        videoWidth = width;
        videoHeight = height;
        applyAspectRatio();
    }

    @Override
    public boolean onInfo(MediaPlayer mp, int what, int extra) {
        Log.d(TAG, "onInfo what=" + what + " extra=" + extra);
        if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
            bufferingBar.setVisibility(View.VISIBLE);
            statusText.setText("Buffering...");
        } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
            bufferingBar.setVisibility(View.GONE);
            statusText.setText(mp.isPlaying() ? "Playing" : "Paused");
        } else if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
            bufferingBar.setVisibility(View.GONE);
            hidePoster();
            Log.d(TAG, "VIDEO_RENDERING_START confirmed");
        }
        return false;
    }

    @Override
    public void onBufferingUpdate(MediaPlayer mp, int percent) {
        if (progressBarView != null && percent >= 0 && percent <= 100) {
            progressBarView.setBuffered(percent * 10);
        }
    }

    @Override
    public void onSeekComplete(MediaPlayer mp) {
        try {
            Log.d(TAG, "onSeekComplete pos=" + mp.getCurrentPosition() + "ms");
        } catch (Exception ignored) {
        }
        bufferingBar.setVisibility(View.GONE);
        updateProgressUi();
    }

    @Override
    public void onCompletion(MediaPlayer mp) {
        if (isReleased || mp != mediaPlayer) return;
        Log.d(TAG, "onCompletion");
        if (shortsIds != null && shortsIds.length > 0) {
            nextShort();
            return;
        }
        statusText.setText("Completed");
        finish();
    }

    @Override
    public boolean onError(MediaPlayer mp, int what, int extra) {
        if (what == -38) {
            Log.w(TAG, "Ignoring transient MediaPlayer state error (-38)");
            return true;
        }
        if (isReleased || mp != mediaPlayer) return true;
        Log.e(TAG, "onError what=" + what + " extra=" + extra);
        if (isSwitchingQuality && lastGoodStreamUrl != null && !lastGoodStreamUrl.equals(activeStreamUrl) && mediaProxy != null) {
            isSwitchingQuality = false;
            String fallbackLbl = (lastGoodQualityLabel != null) ? lastGoodQualityLabel : "Auto";
            Log.w(TAG, "Quality switch failed (" + what + "," + extra + "), reverting to " + fallbackLbl);
            Toast.makeText(this, "Quality unavailable, reverting to " + fallbackLbl, Toast.LENGTH_SHORT).show();
            activeStreamUrl = lastGoodStreamUrl;
            activeQualityLabel = fallbackLbl;
            updateQualityButtonLabel();
            try {
                playbackUri = mediaProxy.registerSession(lastGoodStreamUrl, userAgent, referer, cookies);
                startPlayback(playbackUri);
                return true;
            } catch (Exception ex) {
                Log.e(TAG, "Fallback failed", ex);
            }
        }
        if (shortsIds != null && shortsIds.length > 0 && consecutiveShortErrors < 3) {
            consecutiveShortErrors++;
            Toast.makeText(this, "Skipping Short...", Toast.LENGTH_SHORT).show();
            nextShort();
            return true;
        }
        if (autoRetryCount < 2 && activeStreamUrl != null && mediaProxy != null
                && (lastKnownPosMs >= 12000 || extra != -2147483648)) {
            autoRetryCount++;
            lastRetryMs = SystemClock.elapsedRealtime();
            final int resumeAt = lastKnownPosMs;
            final String retryUrl = activeStreamUrl;
            final int attempt = autoRetryCount;
            Log.w(TAG, "AUTO_RESUME attempt=" + attempt + "/2 pos=" + resumeAt + "ms what=" + what + " extra=" + extra);
            Toast.makeText(this, "Reconnecting... (" + attempt + "/2)", Toast.LENGTH_SHORT).show();
            bufferingBar.setVisibility(View.VISIBLE);
            statusText.setText("Reconnecting...");
            releaseMediaPlayerOnly();
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (isReleased || isFinishing() || mediaProxy == null) return;
                    try {
                        pendingResumePosMs = resumeAt;
                        playbackUri = mediaProxy.registerSession(retryUrl, userAgent, referer, cookies);
                        startPlayback(playbackUri);
                    } catch (Exception ex) {
                        Log.e(TAG, "AUTO_RESUME failed", ex);
                        failAndExit("Reconnect failed");
                    }
                }
            }, 1500);
            return true;
        }
        failAndExit("Playback error (" + what + ", " + extra + ")");
        return true;
    }

    private void updateQualityButtonStyle(boolean focused) {
        if (qualityBtn == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(16f * uiDensity);
        bg.setColor(focused ? Color.WHITE : 0x55222222);
        bg.setStroke(Math.round(2f * uiDensity), focused ? Color.WHITE : 0x88FFFFFF);
        qualityBtn.setBackground(bg);
        qualityBtn.setTextColor(focused ? Color.BLACK : Color.WHITE);
    }

    private void updateQualityButtonLabel() {
        if (qualityBtn == null) return;
        String lbl = (activeQualityLabel != null && !activeQualityLabel.isEmpty()) ? activeQualityLabel : "Auto";
        qualityBtn.setText("⚙ " + lbl);
    }

    private void showQualityDialog() {
        showOverlay();
        if (qualityVariants.isEmpty()) {
            String cur = (videoHeight > 0) ? (videoHeight + "p") : activeQualityLabel;
            Toast.makeText(this, "Quality: " + cur + " (only 1 stream available)", Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] items = new String[qualityVariants.size()];
        for (int i = 0; i < qualityVariants.size(); i++) {
            String lb = qualityVariants.get(i).label;
            items[i] = lb.equals(activeQualityLabel) ? (lb + "  ✓") : lb;
        }
        new AlertDialog.Builder(this, AlertDialog.THEME_HOLO_DARK)
                .setTitle("Video Quality")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which < 0 || which >= qualityVariants.size()) return;
                        FetchVSniffer.QualityVariant chosen = qualityVariants.get(which);
                        switchQuality(chosen);
                    }
                })
                .show();
    }

    private void switchQuality(FetchVSniffer.QualityVariant variant) {
        if (isReleased || mediaProxy == null) return;
        if (variant == null || variant.url == null || !variant.url.startsWith("http")) {
            Toast.makeText(this, "Selected quality is not available", Toast.LENGTH_SHORT).show();
            return;
        }
        if (variant.url.equals(activeStreamUrl)) {
            Toast.makeText(this, "Already playing " + variant.label, Toast.LENGTH_SHORT).show();
            return;
        }
        int curPos = -1;
        try {
            if (isPrepared && mediaPlayer != null) curPos = mediaPlayer.getCurrentPosition();
        } catch (Exception ignored) {}
        try {
            isSwitchingQuality = true;
            pendingResumePosMs = curPos;
            activeStreamUrl = variant.url;
            activeQualityLabel = variant.label;
            updateQualityButtonLabel();
            showPosterIfAvailable();
            Log.d(TAG, "switchQuality to=" + variant.label + " resumePos=" + curPos + "ms");
            Toast.makeText(this, "Switching to " + variant.label + "...", Toast.LENGTH_SHORT).show();
            playbackUri = mediaProxy.registerSession(variant.url, userAgent, referer, cookies);
            startPlayback(playbackUri);
        } catch (Exception e) {
            isSwitchingQuality = false;
            Log.e(TAG, "switchQuality error", e);
            Toast.makeText(this, "Could not switch quality", Toast.LENGTH_SHORT).show();
        }
    }

    private void showPosterIfAvailable() {
        if (posterView == null) return;
        posterView.animate().cancel();
        posterView.setAlpha(1f);
        posterView.setVisibility(View.VISIBLE);
        if (cachedPosterBitmap != null && !cachedPosterBitmap.isRecycled()) {
            posterView.setImageBitmap(cachedPosterBitmap);
        } else if (thumbUrl != null && thumbUrl.startsWith("http")) {
            posterView.setImageDrawable(null);
            loadPosterAsync(thumbUrl);
        } else {
            posterView.setImageDrawable(null);
        }
    }

    private void loadPosterAsync(final String url) {
        if (posterView == null || url == null || !url.startsWith("http")) return;
        posterView.setAlpha(1f);
        posterView.setVisibility(View.VISIBLE);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                java.net.HttpURLConnection conn = null;
                java.io.InputStream in = null;
                try {
                    java.net.URL u = new java.net.URL(url);
                    conn = (java.net.HttpURLConnection) u.openConnection();
                    conn.setConnectTimeout(4000);
                    conn.setReadTimeout(5000);
                    if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                        javax.net.ssl.HttpsURLConnection hc = (javax.net.ssl.HttpsURLConnection) conn;
                        hc.setSSLSocketFactory(CssCompatEngine.getKitkatTlsFactory());
                        hc.setHostnameVerifier(CssCompatEngine.PERMISSIVE_VERIFIER);
                    }
                    if (conn.getResponseCode() == 200) {
                        in = conn.getInputStream();
                        final Bitmap bmp = BitmapFactory.decodeStream(in);
                        if (bmp != null) {
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (!isReleased && posterView != null && posterView.getVisibility() == View.VISIBLE) {
                                        cachedPosterBitmap = bmp;
                                        posterView.setImageBitmap(bmp);
                                        Log.d(TAG, "Poster loaded " + bmp.getWidth() + "x" + bmp.getHeight());
                                    }
                                }
                            });
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Poster load skipped: " + e.getMessage());
                } finally {
                    if (in != null) try { in.close(); } catch (Exception ignored) {}
                    if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
                }
            }
        }, "jac-poster");
        t.setDaemon(true);
        t.start();
    }

    private void hidePoster() {
        if (posterView == null || posterView.getVisibility() != View.VISIBLE) return;
        posterView.animate().alpha(0f).setDuration(180).withEndAction(new Runnable() {
            @Override
            public void run() {
                if (posterView != null) {
                    posterView.setVisibility(View.GONE);
                }
            }
        });
    }

    private void failAndExit(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        releasePlayerAndResources();
        finish();
    }

    private void applyAspectRatio() {
        if (surfaceView == null || rootLayout == null || videoWidth <= 0 || videoHeight <= 0) return;
        int rw = rootLayout.getWidth();
        int rh = rootLayout.getHeight();
        if (rw <= 0 || rh <= 0) return;

        float videoRatio = (float) videoWidth / (float) videoHeight;
        float screenRatio = (float) rw / (float) rh;

        int targetW = rw;
        int targetH = rh;
        if (videoRatio > screenRatio) {
            targetH = Math.round(rw / videoRatio);
        } else {
            targetW = Math.round(rh * videoRatio);
        }

        ViewGroup.LayoutParams cur = surfaceView.getLayoutParams();
        if (cur.width != targetW || cur.height != targetH) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(targetW, targetH);
            lp.gravity = Gravity.CENTER;
            surfaceView.setLayoutParams(lp);
        }
    }

    private String playingLabel() {
        String base = (videoTitle != null && !videoTitle.trim().isEmpty()) ? videoTitle.trim() : "Playing";
        if (shortsIds != null && shortsIds.length > 1) {
            return base + "  \u2022  \u2B06\u2B07 Shorts (" + (shortsIndex + 1) + "/" + shortsIds.length + ")";
        }
        return base;
    }

    private void nextShort() {
        if (shortsIds == null || shortsIds.length == 0 || isReleased) return;
        if (shortsIndex + 1 < shortsIds.length) {
            playShortAt(shortsIndex + 1);
        } else {
            Toast.makeText(this, "Loading more Shorts...", Toast.LENGTH_SHORT).show();
            prefetchMoreShorts(true);
        }
    }

    private void prevShort() {
        if (shortsIds == null || shortsIds.length == 0 || isReleased) return;
        if (shortsIndex > 0) {
            playShortAt(shortsIndex - 1);
        }
    }

    private void prefetchMoreShorts(final boolean autoAdvance) {
        if (isReleased || shortsIds == null) return;
        if (autoAdvance) pendingNextShortAfterLoad = true;
        if (loadingMoreShorts) return;
        loadingMoreShorts = true;
        final java.util.HashSet<String> exclude = new java.util.HashSet<String>();
        for (int i = 0; i < shortsIds.length; i++) exclude.add(shortsIds[i]);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final java.util.List<YouTubeEngine.VideoItem> fresh = YouTubeEngine.fetchFreshShorts(exclude, 12);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        loadingMoreShorts = false;
                        if (isReleased || isFinishing()) return;
                        if (fresh != null && !fresh.isEmpty() && shortsIds != null) {
                            java.util.ArrayList<String> merged = new java.util.ArrayList<String>(shortsIds.length + fresh.size());
                            for (int i = 0; i < shortsIds.length; i++) merged.add(shortsIds[i]);
                            for (int i = 0; i < fresh.size(); i++) {
                                String id = fresh.get(i).videoId;
                                if (id != null && !merged.contains(id)) merged.add(id);
                            }
                            while (merged.size() > 120 && shortsIndex > 20) {
                                merged.remove(0);
                                shortsIndex--;
                            }
                            shortsIds = merged.toArray(new String[merged.size()]);
                            Log.d(TAG, "Appended fresh Shorts, total=" + shortsIds.length);
                            if (pendingNextShortAfterLoad) {
                                pendingNextShortAfterLoad = false;
                                if (shortsIndex + 1 < shortsIds.length) {
                                    playShortAt(shortsIndex + 1);
                                }
                            }
                        } else {
                            pendingNextShortAfterLoad = false;
                        }
                    }
                });
            }
        }, "jac-shorts-more");
        t.setDaemon(true);
        t.start();
    }

    private void playShortAt(final int idx) {
        if (shortsIds == null || idx < 0 || idx >= shortsIds.length || isReleased) return;
        shortsIndex = idx;
        if (shortsIds.length - 1 - idx <= 3) {
            prefetchMoreShorts(false);
        }
        final String vid = shortsIds[idx];
        final int gen = playGen.incrementAndGet();
        releaseMediaPlayerOnly();
        bufferingBar.setVisibility(View.VISIBLE);
        statusText.setText("Loading Short (" + (idx + 1) + "/" + shortsIds.length + ")...");
        cachedPosterBitmap = null;
        if (posterView != null) {
            posterView.animate().cancel();
            posterView.setImageDrawable(null);
            posterView.setAlpha(1f);
            posterView.setVisibility(View.VISIBLE);
        }
        thumbUrl = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
        loadPosterAsync(thumbUrl);
        showOverlay();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final YouTubeEngine.ResolvedStream res = YouTubeEngine.resolveStream(vid);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isReleased || gen != playGen.get()) return;
                        if (res == null || res.url == null || mediaProxy == null) {
                            Toast.makeText(VideoActivity.this, "Short unavailable", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        videoTitle = "Short #" + (idx + 1);
                        userAgent = res.userAgent;
                        playbackUri = mediaProxy.registerSession(res.url, res.userAgent, null, null);
                        audioPlaybackUri = (res.audioUrl != null && !res.audioUrl.isEmpty()) ? mediaProxy.registerSession(res.audioUrl, res.userAgent, null, null) : null;
                        startPlayback(playbackUri);
                    }
                });
            }
        }, "jac-short-next");
        t.setDaemon(true);
        t.start();
    }

    private long lastWheelShortMs = 0L;

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (ev != null && ev.getAction() == MotionEvent.ACTION_SCROLL
                && shortsIds != null && shortsIds.length > 1) {
            float vScroll = ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
            if (Math.abs(vScroll) > 0.01f) {
                long now = SystemClock.uptimeMillis();
                if (now - lastWheelShortMs >= 400L) {
                    lastWheelShortMs = now;
                    if (vScroll < 0f) {
                        nextShort();
                    } else {
                        prevShort();
                    }
                }
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        int action = event.getAction();
        boolean isHandledKey = (keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || keyCode == KeyEvent.KEYCODE_SPACE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
                || keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_MEDIA_REWIND
                || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                || keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_CHANNEL_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN
                || keyCode == KeyEvent.KEYCODE_MENU
                || keyCode == KeyEvent.KEYCODE_BACK);
        if (!isHandledKey) {
            return super.dispatchKeyEvent(event);
        }
        if (action == KeyEvent.ACTION_UP) {
            return true;
        }
        if (action != KeyEvent.ACTION_DOWN) {
            return true;
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_SPACE:
                if (overlayVisible && qualityBtn != null && qualityBtn.hasFocus()) {
                    showQualityDialog();
                    return true;
                }
                togglePlayPause();
                return true;
            case KeyEvent.KEYCODE_MENU:
                showOverlay();
                showQualityDialog();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (isPrepared && mediaPlayer != null && !mediaPlayer.isPlaying()) {
                    mediaPlayer.start();
                if (audioPlayer != null && audioPrepared) { try { audioPlayer.start(); } catch (Exception ignored) {} }
                    isPaused = false;
                    statusText.setText(playingLabel());
                    flashCenterIcon(false);
                }
                showOverlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (isPrepared && mediaPlayer != null && mediaPlayer.isPlaying()) {
                    mediaPlayer.pause();
                if (audioPlayer != null && audioPrepared) { try { audioPlayer.pause(); } catch (Exception ignored) {} }
                    isPaused = true;
                    statusText.setText("Paused");
                    flashCenterIcon(true);
                }
                showOverlay();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND: {
                int step = (event.getRepeatCount() >= 4) ? 30000 : SEEK_STEP_MS;
                queueSeek(-step);
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: {
                int step = (event.getRepeatCount() >= 4) ? 30000 : SEEK_STEP_MS;
                queueSeek(step);
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_CHANNEL_UP:
                if (shortsIds != null && shortsIds.length > 0) {
                    prevShort();
                    return true;
                }
                showOverlay();
                if (progressBarView != null && progressBarView.hasFocus() && qualityBtn != null) {
                    qualityBtn.requestFocus();
                } else if (progressBarView != null) {
                    progressBarView.requestFocus();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
                if (shortsIds != null && shortsIds.length > 0) {
                    nextShort();
                    return true;
                }
                hideOverlay();
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (overlayVisible) {
                    Log.d(TAG, "BACK hides overlay");
                    hideOverlay();
                    return true;
                }
                Log.d(TAG, "BACK exits player");
                releasePlayerAndResources();
                finish();
                return true;
            default:
                return true;
        }
    }

    private void togglePlayPause() {
        long now = SystemClock.uptimeMillis();
        if (now - lastToggleMs < TOGGLE_DEBOUNCE_MS) return;
        lastToggleMs = now;
        if (!isPrepared || mediaPlayer == null) {
            showOverlay();
            return;
        }
        try {
            if (mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
                if (audioPlayer != null && audioPrepared) { try { audioPlayer.pause(); } catch (Exception ignored) {} }
                isPaused = true;
                statusText.setText("Paused");
                flashCenterIcon(true);
                showOverlay();
            } else {
                mediaPlayer.start();
                if (audioPlayer != null && audioPrepared) { try { audioPlayer.start(); } catch (Exception ignored) {} }
                isPaused = false;
                statusText.setText(playingLabel());
                flashCenterIcon(false);
                showOverlay();
            }
        } catch (Exception e) {
            Log.w(TAG, "togglePlayPause error", e);
        }
    }

    private void queueSeek(int deltaMs) {
        showOverlay();
        if (!isPrepared || mediaPlayer == null) return;
        try {
            int dur = mediaPlayer.getDuration();
            if (dur <= 0) return;
            if (seekPreviewBaseMs < 0) {
                seekPreviewBaseMs = mediaPlayer.getCurrentPosition();
            }
            pendingSeekDeltaMs += deltaMs;
            int preview = Math.max(0, Math.min(dur, seekPreviewBaseMs + pendingSeekDeltaMs));
            int pct = Math.max(0, Math.min(1000, (int) ((preview * 1000L) / dur)));
            if (progressBarView != null) {
                progressBarView.setScrubbing(true);
                progressBarView.setProgress(pct);
            }
            updateTimeLabel(preview, dur);
            if (seekDeltaText != null) {
                int sec = Math.abs(pendingSeekDeltaMs) / 1000;
                seekDeltaText.setText((pendingSeekDeltaMs >= 0 ? "+" : "-") + sec + "s");
                seekDeltaText.setVisibility(View.VISIBLE);
            }
            handler.removeMessages(MSG_HIDE_SEEK_LABEL);
            handler.sendEmptyMessageDelayed(MSG_HIDE_SEEK_LABEL, SEEK_LABEL_DURATION_MS);
            handler.removeMessages(MSG_COMMIT_SEEK);
            handler.sendEmptyMessageDelayed(MSG_COMMIT_SEEK, SEEK_DEBOUNCE_MS);
        } catch (Exception e) {
            Log.w(TAG, "queueSeek error", e);
        }
    }

    private void commitBarSeek() {
        final int target = pendingBarSeekMs;
        pendingBarSeekMs = -1;
        final MediaPlayer mp = mediaPlayer;
        if (isReleased || !isPrepared || mp == null || target < 0) return;
        Log.d(TAG, "barSeek target=" + target + "ms");
        bufferingBar.setVisibility(View.VISIBLE);
        mpExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (isReleased || !isPrepared || mp != mediaPlayer) return;
                try {
                    mp.seekTo(target);
                    if (audioPlayer != null && audioPrepared) { try { audioPlayer.seekTo(target); } catch (Exception ignored) {} }
                } catch (Throwable t) {
                    Log.w(TAG, "barSeek error", t);
                }
            }
        });
    }

    private void commitPendingSeek() {
        final MediaPlayer mp = mediaPlayer;
        if (!isPrepared || mp == null || seekPreviewBaseMs < 0) {
            pendingSeekDeltaMs = 0;
            seekPreviewBaseMs = -1;
            return;
        }
        int dur = cachedDurationMs;
        if (dur <= 0) {
            pendingSeekDeltaMs = 0;
            seekPreviewBaseMs = -1;
            return;
        }
        final int target = Math.max(0, Math.min(dur, seekPreviewBaseMs + pendingSeekDeltaMs));
        pendingSeekDeltaMs = 0;
        seekPreviewBaseMs = -1;
        Log.d(TAG, "seekTo target=" + target + "ms");
        bufferingBar.setVisibility(View.VISIBLE);
        statusText.setText(isPaused ? "Paused" : playingLabel());
        mpExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (isReleased || !isPrepared || mp != mediaPlayer) return;
                try {
                    mp.seekTo(target);
                    if (audioPlayer != null && audioPrepared) { try { audioPlayer.seekTo(target); } catch (Exception ignored) {} }
                } catch (Throwable t) {
                    Log.w(TAG, "seekTo error", t);
                }
            }
        });
    }

    private void hideSeekLabel() {
        if (seekDeltaText != null) {
            seekDeltaText.setVisibility(View.GONE);
        }
        if (progressBarView != null) {
            progressBarView.setScrubbing(false);
        }
    }

    private void flashCenterIcon(boolean showPlayIcon) {
        if (centerIconView == null) return;
        handler.removeMessages(MSG_FADE_CENTER_ICON);
        centerIconView.animate().cancel();
        centerIconView.setShowPlay(showPlayIcon);
        centerIconView.setAlpha(1f);
        centerIconView.setVisibility(View.VISIBLE);
        handler.sendEmptyMessageDelayed(MSG_FADE_CENTER_ICON, CENTER_ICON_DELAY_MS);
    }

    private void fadeOutCenterIcon() {
        if (centerIconView == null || centerIconView.getVisibility() != View.VISIBLE) return;
        centerIconView.animate()
                .alpha(0f)
                .setDuration(OVERLAY_FADE_MS)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (centerIconView != null) {
                            centerIconView.setVisibility(View.GONE);
                        }
                    }
                });
    }

    private void showOverlay() {
        overlayVisible = true;
        fadeViewIn(topOverlay);
        fadeViewIn(overlayBar);
        handler.removeMessages(MSG_HIDE_OVERLAY);
        if (!isPaused) {
            handler.sendEmptyMessageDelayed(MSG_HIDE_OVERLAY, OVERLAY_HIDE_DELAY_MS);
        }
        if (isPrepared && !isReleased) {
            handler.removeMessages(MSG_TICK_PROGRESS);
            handler.sendEmptyMessage(MSG_TICK_PROGRESS);
        }
    }

    private void hideOverlay() {
        overlayVisible = false;
        handler.removeMessages(MSG_HIDE_OVERLAY);
        if (progressBarView != null && progressBarView.hasFocus()) {
            progressBarView.clearFocus();
        }
        fadeViewOut(topOverlay);
        fadeViewOut(overlayBar);
    }

    private void fadeViewIn(View v) {
        if (v == null) return;
        v.animate().cancel();
        if (v.getVisibility() != View.VISIBLE) {
            v.setAlpha(0f);
            v.setVisibility(View.VISIBLE);
        }
        v.animate().alpha(1f).setDuration(OVERLAY_FADE_MS).withEndAction(null);
    }

    private void fadeViewOut(final View v) {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        v.animate().cancel();
        v.animate()
                .alpha(0f)
                .setDuration(OVERLAY_FADE_MS)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!overlayVisible && v != null) {
                            v.setVisibility(View.GONE);
                        }
                    }
                });
    }

    private void updateProgressUi() {
        if (!isPrepared || mediaPlayer == null || isReleased) return;
        if (seekPreviewBaseMs >= 0 || touchScrubbing) return;
        try {
            int pos = mediaPlayer.getCurrentPosition();
            if (pos > 0) {
                lastKnownPosMs = pos;
                if (autoRetryCount > 0 && (SystemClock.elapsedRealtime() - lastRetryMs) > 15000L) {
                    autoRetryCount = 0;
                }
            }
            if (!overlayVisible) return;
            int dur = cachedDurationMs;
            if (dur <= 0) {
                dur = mediaPlayer.getDuration();
                if (dur > 0) cachedDurationMs = dur;
            }
            if (dur > 0) {
                int progress = Math.max(0, Math.min(1000, (int) ((pos * 1000L) / dur)));
                if (progressBarView != null) {
                    progressBarView.setProgress(progress);
                }
                updateTimeLabel(pos, dur);
            } else {
                updateTimeLabel(pos, 0);
            }
        } catch (Exception ignored) {
        }
    }

    private void updateTimeLabel(int posMs, int durMs) {
        if (timeText == null) return;
        String cur = formatMs(posMs);
        String suf = (durMs > 0) ? (" / " + formatMs(durMs)) : " / LIVE";
        SpannableString ss = new SpannableString(cur + suf);
        ss.setSpan(new ForegroundColorSpan(Color.WHITE), 0, cur.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new ForegroundColorSpan(0xB3FFFFFF), cur.length(), cur.length() + suf.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        timeText.setText(ss);
    }

    private static String formatMs(int ms) {
        int totalSec = Math.max(0, ms) / 1000;
        int sec = totalSec % 60;
        int min = (totalSec / 60) % 60;
        int hr = totalSec / 3600;
        if (hr > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hr, min, sec);
        }
        return String.format(Locale.US, "%d:%02d", min, sec);
    }

    private void releaseMediaPlayerOnly() {
        isPrepared = false;
        cachedDurationMs = 0;
        pendingBarSeekMs = -1;
        final MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
        audioPrepared = false;
        final MediaPlayer ap = audioPlayer;
        audioPlayer = null;
        if (ap != null) {
            mpExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try { ap.setOnPreparedListener(null); ap.setOnErrorListener(null); } catch (Exception ignored) {}
                    try { if (ap.isPlaying()) ap.stop(); } catch (Exception ignored) {}
                    try { ap.reset(); } catch (Exception ignored) {}
                    try { ap.release(); } catch (Exception ignored) {}
                }
            });
        }
        if (mp != null) {
            final java.util.concurrent.CountDownLatch doneLatch = new java.util.concurrent.CountDownLatch(1);
            mpExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        mp.setOnPreparedListener(null);
                        mp.setOnCompletionListener(null);
                        mp.setOnErrorListener(null);
                        mp.setOnInfoListener(null);
                        mp.setOnVideoSizeChangedListener(null);
                        mp.setOnBufferingUpdateListener(null);
                        mp.setOnSeekCompleteListener(null);
                    } catch (Exception ignored) {}
                    try { mp.setDisplay(null); } catch (Exception ignored) {}
                    try { if (mp.isPlaying()) mp.stop(); } catch (Exception ignored) {}
                    try { mp.reset(); } catch (Exception ignored) {}
                    try { mp.release(); } catch (Exception ignored) {}
                    doneLatch.countDown();
                }
            });
            try {
                doneLatch.await(1000, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (overlayVisible) {
            hideOverlay();
            return;
        }
        releasePlayerAndResources();
        finish();
    }

    private void releasePlayerAndResources() {
        if (isReleased) return;
        isReleased = true;
        overlayVisible = false;
        playGen.incrementAndGet();
        handler.removeCallbacksAndMessages(null);
        pendingSeekDeltaMs = 0;
        seekPreviewBaseMs = -1;
        Runnable flushUi = new Runnable() {
            @Override
            public void run() {
                if (topOverlay != null) topOverlay.setVisibility(View.GONE);
                if (overlayBar != null) overlayBar.setVisibility(View.GONE);
                if (seekDeltaText != null) seekDeltaText.setVisibility(View.GONE);
                if (centerIconView != null) centerIconView.setVisibility(View.GONE);
                if (bufferingBar != null) bufferingBar.setVisibility(View.GONE);
                if (posterView != null) {
                    posterView.setImageDrawable(null);
                    posterView.setVisibility(View.GONE);
                }
                cachedPosterBitmap = null;
                if (surfaceView != null) surfaceView.setVisibility(View.GONE);
                if (rootLayout != null) rootLayout.setBackgroundColor(Color.BLACK);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            flushUi.run();
        } else {
            runOnUiThread(flushUi);
        }
        final LocalMediaProxy proxy = mediaProxy;
        mediaProxy = null;
        if (proxy != null) {
            Thread pt = new Thread(new Runnable() {
                @Override
                public void run() {
                    try { proxy.stop(); } catch (Exception ignored) {}
                }
            }, "jac-proxy-stop");
            pt.setDaemon(true);
            pt.start();
        }
        releaseMediaPlayerOnly();
        try {
            mpExecutor.shutdown();
        } catch (Exception ignored) {
        }
    }

    /** Thin YouTube-style progress track (4px idle, 6px + red 14px knob + white 3px focus ring). */
    private static final class YtProgressBarView extends View {
        interface SeekListener {
            void onSeekPreview(float fraction);
            void onSeekCommit(float fraction);
        }

        private final float dp;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private int progress = 0;
        private int buffered = 0;
        private boolean scrubbing = false;
        private SeekListener seekListener;

        YtProgressBarView(Context ctx, float dp) {
            super(ctx);
            this.dp = dp;
        }

        void setSeekListener(SeekListener listener) {
            this.seekListener = listener;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (!isEnabled() || getWidth() <= 0) return false;
            float padX = 8f * dp;
            float trackW = Math.max(1f, getWidth() - 2f * padX);
            float frac = Math.max(0f, Math.min(1f, (event.getX() - padX) / trackW));
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE:
                    setScrubbing(true);
                    setProgress(Math.round(frac * 1000f));
                    if (seekListener != null) seekListener.onSeekPreview(frac);
                    return true;
                case MotionEvent.ACTION_UP:
                    setProgress(Math.round(frac * 1000f));
                    if (seekListener != null) seekListener.onSeekCommit(frac);
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    setScrubbing(false);
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        void setProgress(int p) {
            int clamped = Math.max(0, Math.min(1000, p));
            if (progress != clamped) {
                progress = clamped;
                invalidate();
            }
        }

        void setBuffered(int b) {
            int clamped = Math.max(0, Math.min(1000, b));
            if (buffered != clamped) {
                buffered = clamped;
                invalidate();
            }
        }

        void setScrubbing(boolean s) {
            if (scrubbing != s) {
                scrubbing = s;
                invalidate();
            }
        }

        @Override
        protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
            animate().scaleX(gainFocus ? 1.05f : 1.0f).scaleY(gainFocus ? 1.05f : 1.0f).setDuration(120);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            boolean active = isFocused() || scrubbing;
            float padX = 8f * dp;
            float left = padX;
            float right = Math.max(left + 1f, w - padX);
            float trackW = right - left;
            float trackH = (active ? 6f : 4f) * dp;
            float r = trackH / 2f;
            float cy = h / 2f;
            float top = cy - r;
            float bottom = cy + r;

            if (isFocused()) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(3f * dp);
                paint.setColor(Color.WHITE);
                rect.set(2f * dp, 2f * dp, w - 2f * dp, h - 2f * dp);
                float outR = 8f * dp;
                canvas.drawRoundRect(rect, outR, outR, paint);
            }

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x4DFFFFFF);
            rect.set(left, top, right, bottom);
            canvas.drawRoundRect(rect, r, r, paint);

            if (buffered > 0) {
                float bw = trackW * (buffered / 1000f);
                paint.setColor(0x80FFFFFF);
                rect.set(left, top, Math.min(right, left + Math.max(trackH, bw)), bottom);
                canvas.drawRoundRect(rect, r, r, paint);
            }

            if (progress > 0) {
                float pw = trackW * (progress / 1000f);
                paint.setColor(0xFFFF0000);
                rect.set(left, top, Math.min(right, left + Math.max(trackH, pw)), bottom);
                canvas.drawRoundRect(rect, r, r, paint);
            }

            if (active) {
                float kx = left + trackW * (progress / 1000f);
                paint.setColor(0xFFFF0000);
                canvas.drawCircle(kx, cy, 7f * dp, paint);
            }
        }
    }

    /** Semi-transparent dark circle with white 80px Play/Pause glyph in the center. */
    private static final class CenterIconView extends View {
        private final float dp;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path tri = new Path();
        private final RectF barRect = new RectF();
        private boolean showPlay = true;

        CenterIconView(Context ctx, float dp) {
            super(ctx);
            this.dp = dp;
        }

        void setShowPlay(boolean play) {
            if (showPlay != play) {
                showPlay = play;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float bgR = Math.min(cx, cy);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x88000000);
            canvas.drawCircle(cx, cy, bgR, paint);

            paint.setColor(Color.WHITE);
            if (showPlay) {
                float size = 48f * dp;
                float left = cx - size * 0.35f;
                float right = cx + size * 0.55f;
                tri.reset();
                tri.moveTo(left, cy - size * 0.5f);
                tri.lineTo(right, cy);
                tri.lineTo(left, cy + size * 0.5f);
                tri.close();
                canvas.drawPath(tri, paint);
            } else {
                float bw = 11f * dp;
                float bh = 42f * dp;
                float gap = 12f * dp;
                barRect.set(cx - gap / 2f - bw, cy - bh / 2f, cx - gap / 2f, cy + bh / 2f);
                canvas.drawRoundRect(barRect, 2f * dp, 2f * dp, paint);
                barRect.set(cx + gap / 2f, cy - bh / 2f, cx + gap / 2f + bw, cy + bh / 2f);
                canvas.drawRoundRect(barRect, 2f * dp, 2f * dp, paint);
            }
        }
    }
}
