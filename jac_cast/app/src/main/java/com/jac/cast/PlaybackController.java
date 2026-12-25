package com.jac.cast;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.media.AudioManager;
import android.net.Uri;

import java.util.Locale;

public class PlaybackController {
    public enum State {
        STOPPED,
        TRANSITIONING,
        PLAYING_BUILTIN,
        PAUSED_BUILTIN,
        PLAYING_VLC,
        MIRRORING_MJPEG,
        MIRRORING_H264,
        ERROR
    }

    public interface BuiltinSink {
        void loadAndPlay(String url, String metaData);
        void resumePlayback();
        void pausePlayback();
        void seekPlayback(int msec);
        void stopPlayback();
        void startMirror(String url);
        void startMirrorH264();
        boolean isH264Listening();
        void stopMirror();
        int getPositionMs();
        int getDurationMs();
    }

    private final Context ctx;
    private final AudioManager audio;
    private final int maxVol;
    private final boolean vlcInstalled;
    private final String vlcVersion;

    private volatile BuiltinSink sink;
    private volatile Runnable stateListener;
    private volatile State state = State.STOPPED;
    private volatile String currentUrl = "";
    private volatile String currentMeta = "";
    private volatile String lastSource = "";
    private volatile String lastError = "";
    private volatile boolean pendingStart = false;
    private volatile boolean muted = false;

    public PlaybackController(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.audio = (AudioManager) this.ctx.getSystemService(Context.AUDIO_SERVICE);
        int m = (audio != null) ? audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 15;
        this.maxVol = Math.max(1, m);

        String ver = "";
        boolean hasVlc = false;
        try {
            PackageInfo pi = this.ctx.getPackageManager().getPackageInfo("org.videolan.vlc", 0);
            hasVlc = true;
            ver = pi.versionName != null ? pi.versionName : "";
        } catch (Exception ignored) {
        }
        this.vlcInstalled = hasVlc;
        this.vlcVersion = ver;
    }

    public void setStateListener(Runnable r) {
        stateListener = r;
    }

    private void setState(State s) {
        if (state != s) {
            state = s;
            Runnable r = stateListener;
            if (r != null) r.run();
        }
    }

    public void attachSink(BuiltinSink s) {
        this.sink = s;
    }

    public void detachSink(BuiltinSink s) {
        if (this.sink == s) {
            this.sink = null;
            if (state == State.PLAYING_BUILTIN || state == State.PAUSED_BUILTIN
                    || state == State.MIRRORING_MJPEG || state == State.MIRRORING_H264
                    || state == State.TRANSITIONING) {
                setState(State.STOPPED);
            }
        }
    }

    public synchronized void setPendingMedia(String url, String meta, String source) {
        BuiltinSink s = sink;
        if (s != null && (state == State.PLAYING_BUILTIN || state == State.PAUSED_BUILTIN)) {
            s.stopPlayback();
            setState(State.STOPPED);
        }
        currentUrl = (url != null) ? url.trim() : "";
        currentMeta = (meta != null) ? meta : "";
        lastSource = source;
        lastError = "";
        pendingStart = true;
    }

    public synchronized boolean startMedia(String url, String meta, String source) {
        if (url == null || url.trim().isEmpty()) {
            markError("Empty media URL");
            return false;
        }
        pendingStart = false;
        currentUrl = url.trim();
        currentMeta = (meta != null) ? meta : "";
        lastSource = source;
        lastError = "";
        setState(State.TRANSITIONING);

        BuiltinSink s = sink;
        if (s != null) {
            s.loadAndPlay(currentUrl, currentMeta);
        } else {
            launchActivity(MainActivity.ACTION_PLAY_MEDIA, currentUrl, currentMeta);
        }
        return true;
    }

    public synchronized boolean startMirror(String url, String source) {
        if (url == null || url.trim().isEmpty()) {
            markError("Empty mirror URL");
            return false;
        }
        pendingStart = false;
        currentUrl = url.trim();
        currentMeta = "";
        lastSource = source;
        lastError = "";
        setState(State.MIRRORING_MJPEG);

        BuiltinSink s = sink;
        if (s != null) {
            s.startMirror(currentUrl);
        } else {
            launchActivity(MainActivity.ACTION_PLAY_MIRROR, currentUrl, "");
        }
        return true;
    }

    public synchronized boolean startMirrorH264(String source) {
        pendingStart = false;
        currentUrl = "tcp://:" + H264StreamPlayer.DEFAULT_PORT;
        currentMeta = "";
        lastSource = (source != null) ? source : "H264 Push";
        lastError = "";
        setState(State.MIRRORING_H264);

        BuiltinSink s = sink;
        if (s != null) {
            s.startMirrorH264();
        } else {
            launchActivity(MainActivity.ACTION_PLAY_MIRROR_H264, currentUrl, "");
        }
        return true;
    }

    public boolean isH264Listening() {
        BuiltinSink s = sink;
        return s != null && s.isH264Listening();
    }

    public synchronized boolean resumeOrPlay(String source) {
        if (!pendingStart) {
            if (state == State.PAUSED_BUILTIN && sink != null) {
                sink.resumePlayback();
                setState(State.PLAYING_BUILTIN);
                return true;
            }
            if (state == State.PLAYING_BUILTIN || state == State.TRANSITIONING) return true;
        }
        if (!currentUrl.isEmpty()) return startMedia(currentUrl, currentMeta, source);
        markError("No media URI set");
        return false;
    }

    public synchronized void pause() {
        if (state == State.PLAYING_BUILTIN && sink != null) {
            sink.pausePlayback();
            setState(State.PAUSED_BUILTIN);
        }
    }

    public synchronized void stopAll() {
        pendingStart = false;
        BuiltinSink s = sink;
        if (s != null) {
            if (state == State.MIRRORING_MJPEG || state == State.MIRRORING_H264) {
                s.stopMirror();
            } else {
                s.stopPlayback();
            }
        }
        setState(State.STOPPED);
    }

    public synchronized void seekToMs(int msec) {
        if ((state == State.PLAYING_BUILTIN || state == State.PAUSED_BUILTIN) && sink != null) {
            sink.seekPlayback(Math.max(0, msec));
        }
    }

    public synchronized void markBuiltinPlaying() {
        lastError = "";
        setState(State.PLAYING_BUILTIN);
    }

    public synchronized void markBuiltinCompleted() {
        setState(State.STOPPED);
    }

    public synchronized boolean fallbackToVlc(String url, String reason) {
        if (!vlcInstalled || url == null || url.isEmpty()) {
            markError(reason);
            return false;
        }
        try {
            Intent vlc = new Intent(Intent.ACTION_VIEW);
            vlc.setPackage("org.videolan.vlc");
            vlc.setDataAndType(Uri.parse(url), "video/*");
            vlc.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(vlc);
            lastError = "";
            setState(State.PLAYING_VLC);
            return true;
        } catch (Exception e) {
            markError(reason + " (VLC failed)");
            return false;
        }
    }

    public synchronized void markError(String reason) {
        lastError = (reason != null) ? reason : "Playback error";
        setState(State.ERROR);
    }

    private void launchActivity(String action, String url, String meta) {
        Intent i = new Intent(ctx, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra(MainActivity.EXTRA_ACTION, action);
        i.putExtra(MainActivity.EXTRA_URL, url);
        i.putExtra(MainActivity.EXTRA_META, meta);
        ctx.startActivity(i);
    }

    public int getVolumePercent() {
        if (audio == null) return 80;
        int cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        return Math.round(cur * 100f / maxVol);
    }

    public void setVolumePercent(int pct) {
        if (audio == null) return;
        int clamped = Math.max(0, Math.min(100, pct));
        int target = Math.round(clamped * maxVol / 100f);
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
        if (clamped > 0 && muted) {
            muted = false;
            audio.setStreamMute(AudioManager.STREAM_MUSIC, false);
        }
    }

    public boolean isMuted() {
        return muted || getVolumePercent() == 0;
    }

    public void setMute(boolean mute) {
        if (audio == null) return;
        muted = mute;
        audio.setStreamMute(AudioManager.STREAM_MUSIC, mute);
    }

    public int getPositionMs() {
        BuiltinSink s = sink;
        return (s != null) ? s.getPositionMs() : 0;
    }

    public int getDurationMs() {
        BuiltinSink s = sink;
        return (s != null) ? s.getDurationMs() : 0;
    }

    public State getState() {
        return state;
    }

    public String getCurrentUrl() {
        return currentUrl;
    }

    public String getLastError() {
        return lastError;
    }

    public boolean isVlcInstalled() {
        return vlcInstalled;
    }

    public String getVlcVersion() {
        return vlcVersion;
    }

    public String getUpnpTransportState() {
        switch (state) {
            case PLAYING_BUILTIN:
            case PLAYING_VLC:
            case MIRRORING_MJPEG:
            case MIRRORING_H264:
                return "PLAYING";
            case PAUSED_BUILTIN:
                return "PAUSED_PLAYBACK";
            case TRANSITIONING:
                return "TRANSITIONING";
            default:
                return "STOPPED";
        }
    }

    public String getTransportStatus() {
        return state == State.ERROR ? "ERROR_OCCURRED" : "OK";
    }

    public static String formatTime(int ms) {
        int total = Math.max(0, ms) / 1000;
        int sec = total % 60;
        int min = (total / 60) % 60;
        int hr = total / 3600;
        return String.format(Locale.US, "%02d:%02d:%02d", hr, min, sec);
    }

    public static int parseTimeToMs(String hms) {
        if (hms == null) return 0;
        String[] p = hms.trim().split(":");
        if (p.length != 3) return 0;
        try {
            int h = Integer.parseInt(p[0]);
            int m = Integer.parseInt(p[1]);
            int s = Integer.parseInt(p[2].split("\\.")[0]);
            return (h * 3600 + m * 60 + s) * 1000;
        } catch (Exception e) {
            return 0;
        }
    }
}
