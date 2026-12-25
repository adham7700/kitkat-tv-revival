package com.jac.cast;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.net.URLDecoder;

/**
 * Light UI: 3 views only (VideoView, SurfaceView, OsdView). No dashboard widget tree.
 * - Detaches from PlaybackController when not visible, so casts re-launch/bring the activity to front.
 * - Position/duration are cached on the UI thread (HTTP threads never touch VideoView).
 * - Prepare watchdog, VLC fallback, remote-control keys (OK, arrows, media keys, BACK).
 */
public class MainActivity extends Activity implements CastService.UiListener, PlaybackController.BuiltinSink {
    public static final String EXTRA_ACTION = "jac_action";
    public static final String EXTRA_URL = "jac_url";
    public static final String EXTRA_META = "jac_meta";
    public static final String ACTION_PLAY_MEDIA = "play_media";
    public static final String ACTION_PLAY_MIRROR = "play_mirror";
    public static final String ACTION_PLAY_MIRROR_H264 = "play_mirror_h264";

    private static final int TICK_MS = 500;
    private static final int OSD_HIDE_MS = 4000;
    private static final int VOLUME_HIDE_MS = 2000;
    private static final int PREPARE_TIMEOUT_MS = 20000;
    private static final int IDLE_HIDE_MS = 90000;
    private static final int SEEK_STEP_MS = 10000;

    private final Handler ui = new Handler();
    private final MjpegReceiver mjpeg = new MjpegReceiver();
    private final H264StreamPlayer h264 = new H264StreamPlayer();
    private final AudioStreamPlayer audioPlayer = new AudioStreamPlayer();
    private LocalMediaProxy mediaProxy;

    private CastService castService;
    private boolean bound = false;
    private Intent pendingIntent;

    private FrameLayout rootFrame;
    private SurfaceView videoSurface;
    private SurfaceHolder videoHolder;
    private MediaPlayer mediaPlayer;
    private SurfaceView mirrorSurface;
    private OsdView osd;

    private boolean videoActive = false;
    private boolean videoSurfaceReady = false;
    private String pendingPlaybackUrl;
    private boolean mirrorActive = false;
    private boolean prepared = false;
    private long prepareStartMs = 0L;
    private volatile int cachedPos = 0;
    private volatile int cachedDur = 0;
    private SurfaceHolder.Callback pendingSurfaceCb;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!videoActive) return;
            if (prepared && mediaPlayer != null) {
                try {
                    cachedPos = mediaPlayer.getCurrentPosition();
                    cachedDur = mediaPlayer.getDuration();
                } catch (Exception ignored) {
                }
            }
            osd.setProgress(cachedPos, cachedDur);
            ui.postDelayed(this, TICK_MS);
        }
    };

    private final Runnable hideOsd = new Runnable() {
        @Override
        public void run() {
            if (videoActive || mirrorActive) {
                osd.setMode(OsdView.MODE_NONE);
            }
        }
    };

    private final Runnable hideVolume = new Runnable() {
        @Override
        public void run() {
            osd.setVolumeVisible(false);
        }
    };

    private final Runnable idleHide = new Runnable() {
        @Override
        public void run() {
            if (!videoActive && !mirrorActive) finish();
        }
    };

    private final Runnable prepareTimeout = new Runnable() {
        @Override
        public void run() {
            if (videoActive && !prepared) handlePlayerFailure("Timed out opening the stream");
        }
    };

    private final Runnable volumeRefresh = new Runnable() {
        @Override
        public void run() {
            if (castService != null) {
                PlaybackController pc = castService.getPlayback();
                osd.setVolume(pc.getVolumePercent(), pc.isMuted());
                osd.setVolumeVisible(true);
                ui.removeCallbacks(hideVolume);
                ui.postDelayed(hideVolume, VOLUME_HIDE_MS);
                castService.fireRcsEvent();
            }
        }
    };

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            castService = ((CastService.LocalBinder) service).getService();
            bound = true;
            castService.setUiListener(MainActivity.this);
            castService.getPlayback().attachSink(MainActivity.this);
            refreshUi();
            if (pendingIntent != null) {
                Intent i = pendingIntent;
                pendingIntent = null;
                handleActionIntent(i);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            castService = null;
        }
    };

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(Color.TRANSPARENT);

        videoSurface = new SurfaceView(this);
        videoSurface.setFocusable(false);
        videoSurface.setFocusableInTouchMode(false);
        videoSurface.setVisibility(View.GONE);
        FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        vlp.gravity = Gravity.CENTER;
        rootFrame.addView(videoSurface, vlp);

        videoHolder = videoSurface.getHolder();
        videoHolder.addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                videoSurfaceReady = true;
                if (videoActive && pendingPlaybackUrl != null && mediaPlayer == null) {
                    String u = pendingPlaybackUrl;
                    pendingPlaybackUrl = null;
                    startMediaPlayer(u);
                }
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (mediaPlayer != null && prepared) {
                    try {
                        applyVideoAspectRatio(mediaPlayer.getVideoWidth(), mediaPlayer.getVideoHeight());
                    } catch (Exception ignored) {
                    }
                }
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                videoSurfaceReady = false;
            }
        });

        mirrorSurface = new SurfaceView(this);
        mirrorSurface.setVisibility(View.GONE);
        rootFrame.addView(mirrorSurface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        osd = new OsdView(this);
        osd.setOnButtonClickListener(new OsdView.OnButtonClickListener() {
            @Override
            public void onButtonClick(int index) {
                scheduleIdleHide();
                activateButton(index);
            }
        });
        rootFrame.addView(osd, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        setContentView(rootFrame);

        pendingIntent = getIntent();
        Intent svc = new Intent(this, CastService.class);
        startService(svc);
        bindService(svc, conn, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (bound && castService != null) {
            castService.getPlayback().attachSink(this);
        }
        if (!videoActive && !mirrorActive) scheduleIdleHide();
    }

    @Override
    protected void onPause() {
        stopMediaProxy();
        h264.stop();
        audioPlayer.stop();
        super.onPause();
    }

    @Override
    protected void onStop() {
        // Not visible: the video surface is gone anyway. Stop honestly and detach,
        // so the next cast re-launches this activity instead of playing "invisibly".
        if (videoActive || mirrorActive) {
            if (castService != null) castService.getPlayback().stopAll();
            leaveToIdle();
        }
        ui.removeCallbacks(idleHide);
        if (bound && castService != null) {
            castService.getPlayback().detachSink(this);
        }
        super.onStop();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (bound && castService != null) {
            handleActionIntent(intent);
        } else {
            pendingIntent = intent;
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        stopMediaProxy();
        mjpeg.stop();
        h264.stop();
        audioPlayer.stop();
        releaseMediaPlayerOnly();
        if (bound && castService != null) {
            castService.setUiListener(null);
            castService.getPlayback().detachSink(this);
            unbindService(conn);
            bound = false;
        }
        super.onDestroy();
    }

    private void handleActionIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getStringExtra(EXTRA_ACTION);
        String url = intent.getStringExtra(EXTRA_URL);
        // consume so a recreated activity never replays old media
        intent.removeExtra(EXTRA_ACTION);
        if (ACTION_PLAY_MEDIA.equals(action) && url != null) {
            loadAndPlay(url, intent.getStringExtra(EXTRA_META));
        } else if (ACTION_PLAY_MIRROR.equals(action) && url != null) {
            startMirror(url);
        } else if (ACTION_PLAY_MIRROR_H264.equals(action)) {
            startMirrorH264();
        }
    }

    // ------------------------------------------------------------ MediaPlayer helpers

    private void startMediaPlayer(String playbackUrl) {
        if (!videoActive || !videoSurfaceReady) return;
        releaseMediaPlayerOnly();
        prepared = false;
        prepareStartMs = System.currentTimeMillis();
        if (castService != null) castService.onLog("MediaPlayer setDataSource: " + playbackUrl);

        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDisplay(videoHolder);
            mp.setScreenOnWhilePlaying(true);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer m) {
                    if (!videoActive || m != mediaPlayer) return;
                    prepared = true;
                    ui.removeCallbacks(prepareTimeout);
                    long prepMs = (prepareStartMs > 0L) ? (System.currentTimeMillis() - prepareStartMs) : -1L;
                    int vw = 0, vh = 0;
                    try {
                        cachedPos = m.getCurrentPosition();
                        cachedDur = m.getDuration();
                        vw = m.getVideoWidth();
                        vh = m.getVideoHeight();
                    } catch (Exception ignored) {
                    }
                    applyVideoAspectRatio(vw, vh);
                    m.start();
                    if (castService != null) {
                        castService.getPlayback().markBuiltinPlaying();
                        castService.onLog("onPrepared in " + prepMs + "ms (" + vw + "x" + vh + ", dur=" + cachedDur + "ms)");
                    }
                    osd.setPlaying(true);
                    flashOsd();
                }
            });
            mp.setOnInfoListener(new MediaPlayer.OnInfoListener() {
                @Override
                public boolean onInfo(MediaPlayer m, int what, int extra) {
                    if (castService != null) {
                        castService.onLog("MediaPlayer onInfo what=" + what + " extra=" + extra);
                    }
                    return false;
                }
            });
            mp.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                @Override
                public void onVideoSizeChanged(MediaPlayer m, int width, int height) {
                    if (castService != null) {
                        castService.onLog("VideoSizeChanged " + width + "x" + height);
                    }
                    applyVideoAspectRatio(width, height);
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer m) {
                    if (castService != null) {
                        castService.getPlayback().markBuiltinCompleted();
                        castService.onLog("Playback finished");
                    }
                    leaveToIdle();
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer m, int what, int extra) {
                    handlePlayerFailure("MediaPlayer error (" + what + "/" + extra + ")");
                    return true;
                }
            });
            mp.setDataSource(this, Uri.parse(playbackUrl));
            mediaPlayer = mp;
            mp.prepareAsync();
        } catch (Exception e) {
            handlePlayerFailure("MediaPlayer init failed: " + e.getMessage());
        }
    }

    private void applyVideoAspectRatio(int vw, int vh) {
        if (vw <= 0 || vh <= 0) return;
        int sw = rootFrame.getWidth();
        int sh = rootFrame.getHeight();
        if (sw <= 0 || sh <= 0) return;
        float videoRatio = (float) vw / (float) vh;
        float screenRatio = (float) sw / (float) sh;
        int tw = sw;
        int th = sh;
        if (videoRatio > screenRatio) {
            th = Math.round(sw / videoRatio);
        } else if (videoRatio < screenRatio) {
            tw = Math.round(sh * videoRatio);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) videoSurface.getLayoutParams();
        if (lp != null && (lp.width != tw || lp.height != th)) {
            lp.width = tw;
            lp.height = th;
            lp.gravity = Gravity.CENTER;
            videoSurface.setLayoutParams(lp);
        }
    }

    private void releaseMediaPlayerOnly() {
        MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
        if (mp != null) {
            try { mp.setOnPreparedListener(null); } catch (Exception ignored) {}
            try { mp.setOnCompletionListener(null); } catch (Exception ignored) {}
            try { mp.setOnErrorListener(null); } catch (Exception ignored) {}
            try { mp.setOnInfoListener(null); } catch (Exception ignored) {}
            try { mp.setOnVideoSizeChangedListener(null); } catch (Exception ignored) {}
            try { mp.reset(); } catch (Exception ignored) {}
            try { mp.release(); } catch (Exception ignored) {}
        }
    }

    private void handlePlayerFailure(String reason) {
        stopLocal();
        if (castService != null) {
            PlaybackController pc = castService.getPlayback();
            boolean ok = pc.fallbackToVlc(pc.getCurrentUrl(), reason);
            castService.onLog(reason + (ok ? " -> VLC fallback" : " -> no fallback"));
        }
        leaveToIdle();
    }

    // ------------------------------------------------------------ state helpers

    private void stopMediaProxy() {
        if (mediaProxy != null) {
            try {
                mediaProxy.stop();
            } catch (Exception ignored) {
            }
            mediaProxy = null;
        }
    }

    /** Stops local playback/mirroring without touching the UI mode. */
    private void stopLocal() {
        ui.removeCallbacks(tick);
        ui.removeCallbacks(prepareTimeout);
        stopMediaProxy();
        pendingPlaybackUrl = null;
        releaseMediaPlayerOnly();
        if (videoSurface.getVisibility() == View.VISIBLE) {
            videoSurface.setVisibility(View.GONE);
        }
        mjpeg.stop();
        h264.stop();
        audioPlayer.stop();
        if (pendingSurfaceCb != null) {
            mirrorSurface.getHolder().removeCallback(pendingSurfaceCb);
            pendingSurfaceCb = null;
        }
        FrameLayout.LayoutParams resetMirrorLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        resetMirrorLp.gravity = Gravity.CENTER;
        mirrorSurface.setLayoutParams(resetMirrorLp);
        mirrorSurface.setVisibility(View.GONE);
        videoActive = false;
        mirrorActive = false;
        prepared = false;
        cachedPos = 0;
        cachedDur = 0;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void leaveToIdle() {
        stopLocal();
        rootFrame.setBackgroundColor(Color.TRANSPARENT);
        ui.removeCallbacks(hideOsd);
        osd.setPlaying(false);
        osd.setMirror(false);
        osd.setProgress(0, 0);
        osd.setMode(OsdView.MODE_IDLE);
        refreshUi();
        scheduleIdleHide();
    }

    private void scheduleIdleHide() {
        ui.removeCallbacks(idleHide);
        ui.postDelayed(idleHide, IDLE_HIDE_MS);
    }

    private void flashOsd() {
        osd.setMode(OsdView.MODE_OSD);
        ui.removeCallbacks(hideOsd);
        ui.postDelayed(hideOsd, OSD_HIDE_MS);
    }

    private static String titleFromUrl(String url) {
        try {
            String s = url;
            int q = s.indexOf('?');
            if (q > 0) s = s.substring(0, q);
            int slash = s.lastIndexOf('/');
            if (slash >= 0 && slash < s.length() - 1) s = s.substring(slash + 1);
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return url;
        }
    }

    // ------------------------------------------------------------ UI refresh

    private void refreshUi() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (castService == null) return;
                PlaybackController pc = castService.getPlayback();
                String ip = castService.getActiveIp();
                int port = castService.getBoundPort();

                String status;
                int color = OsdView.COLOR_GOOD;
                if (pc.getState() == PlaybackController.State.ERROR) {
                    status = "Error: " + pc.getLastError();
                    color = OsdView.COLOR_BAD;
                } else if (!castService.isServerOnline()) {
                    status = "Offline - waiting for network";
                    color = OsdView.COLOR_WARN;
                } else {
                    switch (pc.getState()) {
                        case TRANSITIONING:
                            status = "Loading...";
                            break;
                        case PLAYING_BUILTIN:
                            status = "Playing";
                            break;
                        case PAUSED_BUILTIN:
                            status = "Paused";
                            break;
                        case PLAYING_VLC:
                            status = "Playing in VLC (no remote control)";
                            color = OsdView.COLOR_WARN;
                            break;
                        case MIRRORING_MJPEG:
                            status = "Mirroring";
                            break;
                        case MIRRORING_H264:
                            status = "Mirroring (H.264)";
                            break;
                        default:
                            status = "Ready to cast";
                            break;
                    }
                }
                osd.setStatus(status, color);

                String net = ip.isEmpty() ? "No network" : (ip + ":" + port + "  (" + castService.getActiveIface() + ")");
                String dlna = castService.isServerOnline() ? "Active" : "Offline";
                String miracast = "AirScreen (wfd=1)";
                String url = pc.getCurrentUrl();
                osd.setInfo(castService.getDeviceName(), net, dlna, miracast,
                        url.isEmpty() ? "" : url);
                osd.setLogs(castService.getRecentLogsText());
                osd.setVolume(pc.getVolumePercent(), pc.isMuted());
            }
        });
    }

    @Override
    public void onServiceUpdated() {
        refreshUi();
    }

    // ------------------------------------------------------------ PlaybackController.BuiltinSink

    @Override
    public void loadAndPlay(final String url, final String metaData) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                stopLocal();
                ui.removeCallbacks(idleHide);
                videoActive = true;
                prepared = false;
                rootFrame.setBackgroundColor(Color.BLACK);
                FrameLayout.LayoutParams resetLp = new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
                resetLp.gravity = Gravity.CENTER;
                videoSurface.setLayoutParams(resetLp);
                videoSurface.setVisibility(View.VISIBLE);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                osd.setMirror(false);
                osd.setTitle(titleFromUrl(url));
                osd.setPlaying(false);
                osd.setProgress(0, 0);
                flashOsd();
                String playbackUrl = url;
                String lower = url.toLowerCase(java.util.Locale.US);
                if (lower.startsWith("https://") || (lower.startsWith("http://") && LocalMediaProxy.looksLikePlaylistUrl(url))) {
                    try {
                        mediaProxy = new LocalMediaProxy();
                        mediaProxy.setErrorCallback(new LocalMediaProxy.ErrorCallback() {
                            @Override
                            public void onUnsupportedFormat(final String message) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        handlePlayerFailure(message);
                                    }
                                });
                            }
                        });
                        mediaProxy.start();
                        playbackUrl = mediaProxy.registerSession(url, null, null, null);
                        if (castService != null) castService.onLog("Proxying via " + playbackUrl);
                    } catch (Exception e) {
                        handlePlayerFailure("Proxy init failed: " + e.getMessage());
                        return;
                    }
                }
                if (videoSurfaceReady && videoHolder.getSurface() != null && videoHolder.getSurface().isValid()) {
                    startMediaPlayer(playbackUrl);
                } else {
                    pendingPlaybackUrl = playbackUrl;
                }
                ui.postDelayed(prepareTimeout, PREPARE_TIMEOUT_MS);
                ui.post(tick);
                refreshUi();
            }
        });
    }

    @Override
    public void resumePlayback() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (videoActive && prepared && mediaPlayer != null) {
                    mediaPlayer.start();
                    osd.setPlaying(true);
                    flashOsd();
                    refreshUi();
                }
            }
        });
    }

    @Override
    public void pausePlayback() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (videoActive && prepared && mediaPlayer != null && mediaPlayer.isPlaying()) {
                    mediaPlayer.pause();
                    osd.setPlaying(false);
                    osd.setMode(OsdView.MODE_OSD);   // stay visible while paused
                    ui.removeCallbacks(hideOsd);
                    refreshUi();
                }
            }
        });
    }

    @Override
    public void seekPlayback(final int msec) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (videoActive && prepared && mediaPlayer != null) {
                    mediaPlayer.seekTo(msec);
                    cachedPos = msec;
                    osd.setProgress(msec, cachedDur);
                    flashOsd();
                }
            }
        });
    }

    @Override
    public void stopPlayback() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (videoActive) leaveToIdle();
            }
        });
    }

    @Override
    public void startMirror(final String url) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                stopLocal();
                ui.removeCallbacks(idleHide);
                mirrorActive = true;
                rootFrame.setBackgroundColor(Color.BLACK);
                mirrorSurface.setVisibility(View.VISIBLE);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                osd.setMirror(true);
                flashOsd();
                startMirrorWhenSurfaceReady(url);
            }
        });
    }

    private void startMirrorWhenSurfaceReady(final String url) {
        final SurfaceHolder holder = mirrorSurface.getHolder();
        if (holder.getSurface() != null && holder.getSurface().isValid()) {
            beginMirror(url, holder);
            return;
        }
        pendingSurfaceCb = new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder h) {
                holder.removeCallback(this);
                if (pendingSurfaceCb == this) pendingSurfaceCb = null;
                if (mirrorActive) beginMirror(url, h);
            }

            @Override
            public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder h) {
            }
        };
        holder.addCallback(pendingSurfaceCb);
    }

    private void beginMirror(final String url, SurfaceHolder holder) {
        mjpeg.start(url, holder, new MjpegReceiver.Listener() {
            @Override
            public void onConnected() {
                if (castService != null) castService.onLog("Mirror connected");
            }

            @Override
            public void onError(final String message) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (castService != null) {
                            castService.getPlayback().markError(message);
                            castService.onLog(message);
                        }
                        leaveToIdle();
                    }
                });
            }

            @Override
            public void onStopped() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (castService != null) castService.getPlayback().stopAll();
                        leaveToIdle();
                    }
                });
            }
        });
    }

    @Override
    public void startMirrorH264() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                stopLocal();
                ui.removeCallbacks(idleHide);
                mirrorActive = true;
                rootFrame.setBackgroundColor(Color.BLACK);
                mirrorSurface.setVisibility(View.VISIBLE);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                osd.setMirror(true);
                flashOsd();

                h264.start(H264StreamPlayer.DEFAULT_PORT, mirrorSurface.getHolder(), new H264StreamPlayer.Listener() {
                    @Override
                    public void onListening(int port) {
                        if (castService != null) castService.onLog("H264 listening on :" + port);
                    }

                    @Override
                    public void onConnected() {
                        if (castService != null) castService.onLog("H264 mirror connected");
                    }

                    @Override
                    public void onVideoSize(final int width, final int height) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (mirrorActive) applyMirrorAspectRatio(width, height);
                            }
                        });
                    }

                    @Override
                    public void onError(final String message) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (castService != null) {
                                    castService.getPlayback().markError(message);
                                    castService.onLog(message);
                                }
                                leaveToIdle();
                            }
                        });
                    }

                    @Override
                    public void onStopped() {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (castService != null) castService.getPlayback().stopAll();
                                leaveToIdle();
                            }
                        });
                    }
                });

                audioPlayer.start(AudioStreamPlayer.DEFAULT_PORT, new AudioStreamPlayer.Listener() {
                    @Override
                    public void onListening(int port) {
                        if (castService != null) castService.onLog("Audio listening on :" + port);
                    }

                    @Override
                    public void onConnected() {
                        if (castService != null) castService.onLog("Audio mirror connected");
                    }

                    @Override
                    public void onError(String message) {
                        if (castService != null) castService.onLog(message);
                    }

                    @Override
                    public void onStopped() {
                        if (castService != null) castService.onLog("Audio mirror stopped");
                    }
                });
            }
        });
    }

    @Override
    public boolean isH264Listening() {
        return h264.isListening() && audioPlayer.isListening();
    }

    private void applyMirrorAspectRatio(int vw, int vh) {
        if (vw <= 0 || vh <= 0) return;
        int sw = rootFrame.getWidth();
        int sh = rootFrame.getHeight();
        if (sw <= 0 || sh <= 0) return;
        float videoRatio = (float) vw / (float) vh;
        float screenRatio = (float) sw / (float) sh;
        int tw = sw;
        int th = sh;
        if (videoRatio > screenRatio) {
            th = Math.round(sw / videoRatio);
        } else if (videoRatio < screenRatio) {
            tw = Math.round(sh * videoRatio);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mirrorSurface.getLayoutParams();
        if (lp != null && (lp.width != tw || lp.height != th)) {
            lp.width = tw;
            lp.height = th;
            lp.gravity = Gravity.CENTER;
            mirrorSurface.setLayoutParams(lp);
        }
    }

    @Override
    public void stopMirror() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mirrorActive) leaveToIdle();
            }
        });
    }

    @Override
    public int getPositionMs() {
        return cachedPos;
    }

    @Override
    public int getDurationMs() {
        return cachedDur;
    }

    // ------------------------------------------------------------ remote control

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        PlaybackController pc = (castService != null) ? castService.getPlayback() : null;

        if (videoActive) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_MEDIA_STOP:
                    if (pc != null) pc.stopAll();
                    leaveToIdle();
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                    if (pc != null) {
                        if (pc.getState() == PlaybackController.State.PAUSED_BUILTIN) {
                            pc.resumeOrPlay("Remote");
                            flashOsd();
                        } else {
                            pc.pause();
                        }
                    } else {
                        flashOsd();
                    }
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                    if (pc != null) pc.resumeOrPlay("Remote");
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PAUSE:
                    if (pc != null) pc.pause();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_MEDIA_REWIND:
                    seekRelative(pc, -SEEK_STEP_MS);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                    seekRelative(pc, SEEK_STEP_MS);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    flashOsd();
                    return true;
                case KeyEvent.KEYCODE_VOLUME_UP:
                case KeyEvent.KEYCODE_VOLUME_DOWN:
                case KeyEvent.KEYCODE_VOLUME_MUTE:
                    ui.postDelayed(volumeRefresh, 80);   // let the system change volume first
                    return super.onKeyDown(keyCode, event);
                default:
                    return super.onKeyDown(keyCode, event);
            }
        }

        if (mirrorActive) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
                if (pc != null) pc.stopAll();
                leaveToIdle();
                return true;
            }
            flashOsd();
            return super.onKeyDown(keyCode, event);
        }

        // idle dashboard
        scheduleIdleHide();
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                osd.moveFocus(-1);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                osd.moveFocus(1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                activateButton(osd.getFocusIndex());
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }

    private void seekRelative(PlaybackController pc, int delta) {
        if (pc == null) return;
        int max = cachedDur > 0 ? cachedDur : Integer.MAX_VALUE;
        int target = Math.max(0, Math.min(max, cachedPos + delta));
        pc.seekToMs(target);
    }

    private void activateButton(int index) {
        switch (index) {
            case 0:
                if (castService != null) castService.getPlayback().stopAll();
                refreshUi();
                break;
            case 1:
                finish();
                break;
            default:
                Intent stop = new Intent(this, CastService.class);
                stop.setAction(CastService.ACTION_STOP_SERVICE);
                startService(stop);
                finish();
                break;
        }
    }
}
