package com.jac.cast;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;

/**
 * ONE custom View that draws the whole JAC Cast UI (idle dashboard + playback OSD).
 *  - No child views, no layout inflation, no bitmaps, no drawables.
 *  - Draws in a 1920x1080 design space scaled to any TV resolution.
 *  - Zero allocations per frame (paints, rects, path reused). Redraws only when data changes.
 */
public class OsdView extends View {
    public static final int MODE_NONE = 0;   // fully transparent (video visible, OSD hidden)
    public static final int MODE_IDLE = 1;   // opaque dashboard
    public static final int MODE_OSD = 2;    // transparent overlay with progress bar

    public static final int COLOR_GOOD = 0xFF00E676;
    public static final int COLOR_WARN = 0xFFFFB74D;
    public static final int COLOR_BAD = 0xFFFF6E6E;

    private static final int BG = 0xFF0B1220;
    private static final int PANEL = 0xFF121D33;
    private static final int PANEL_EDGE = 0xFF223A5E;
    private static final int ACCENT = 0xFF00D4FF;
    private static final int TEXT = 0xFFE6F1FF;
    private static final int MUTED = 0xFF8FA9CC;

    private static final String[] BTN_LABELS = {"Stop", "Hide (Keep On)", "Turn Off"};

    public interface OnButtonClickListener {
        void onButtonClick(int index);
    }

    private final TextPaint txt = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrim = new Paint();
    private final RectF r = new RectF();
    private final RectF popupRect = new RectF();
    private final RectF[] btnRects = {new RectF(), new RectF(), new RectF()};
    private final Path tri = new Path();
    private final StringBuilder sb = new StringBuilder(24);
    private OnButtonClickListener buttonClickListener;

    private int mode = MODE_IDLE;
    private int focus = 1;

    // idle data
    private String device = "JAC TV";
    private String status = "Starting...";
    private int statusColor = COLOR_GOOD;
    private String network = "";
    private String dlnaStatus = "Active";
    private String miracastStatus = "AirScreen / wfd=1";
    private String last = "";
    private final String[] logLines = {"", "", ""};

    // osd data
    private boolean mirror = false;
    private boolean playing = false;
    private int posMs = 0;
    private int durMs = 0;
    private int volume = 0;
    private boolean muted = false;
    private boolean volumeVisible = false;
    private String title = "";

    private float scrimTop = -1f;

    public OsdView(Context ctx) {
        super(ctx);
        stroke.setStyle(Paint.Style.STROKE);
        setFocusable(false);
    }

    // ----------------------------------------------------------------- setters

    public void setMode(int m) {
        if (mode != m) {
            mode = m;
            invalidate();
        }
    }

    public int getMode() {
        return mode;
    }

    public void moveFocus(int delta) {
        focus = (focus + delta + BTN_LABELS.length) % BTN_LABELS.length;
        invalidate();
    }

    public int getFocusIndex() {
        return focus;
    }

    public void setStatus(String text, int color) {
        status = text == null ? "" : text;
        statusColor = color;
        invalidate();
    }

    public void setInfo(String deviceName, String net, String dlna, String miracast, String lastStream) {
        device = deviceName == null ? "" : deviceName;
        network = net == null ? "" : net;
        dlnaStatus = dlna == null ? "" : dlna;
        miracastStatus = miracast == null ? "" : miracast;
        last = lastStream == null ? "" : lastStream;
        invalidate();
    }

    /** Keeps only the last 3 lines. */
    public void setLogs(String multiLine) {
        logLines[0] = "";
        logLines[1] = "";
        logLines[2] = "";
        if (multiLine != null && multiLine.length() > 0) {
            String[] all = multiLine.split("\n");
            int n = Math.min(3, all.length);
            for (int i = 0; i < n; i++) {
                logLines[i] = all[all.length - n + i];
            }
        }
        invalidate();
    }

    public void setMirror(boolean m) {
        mirror = m;
        invalidate();
    }

    public void setTitle(String t) {
        title = t == null ? "" : t;
        invalidate();
    }

    public void setPlaying(boolean p) {
        playing = p;
        invalidate();
    }

    public void setProgress(int pos, int dur) {
        if (pos != posMs || dur != durMs) {
            posMs = pos;
            durMs = dur;
            if (mode == MODE_OSD) invalidate();
        }
    }

    public void setVolume(int pct, boolean isMuted) {
        volume = pct;
        muted = isMuted;
        if (volumeVisible) invalidate();
    }

    public void setVolumeVisible(boolean v) {
        if (volumeVisible != v) {
            volumeVisible = v;
            invalidate();
        }
    }

    // ----------------------------------------------------------------- drawing

    public void setOnButtonClickListener(OnButtonClickListener l) {
        buttonClickListener = l;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mode != MODE_IDLE || buttonClickListener == null) return super.onTouchEvent(event);
        float u = Math.min(getWidth() / 1920f, getHeight() / 1080f);
        if (u <= 0f) return super.onTouchEvent(event);
        float x = event.getX() / u;
        float y = event.getY() / u;
        int act = event.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            for (int i = 0; i < btnRects.length; i++) {
                if (btnRects[i].contains(x, y)) {
                    focus = i;
                    invalidate();
                    return true;
                }
            }
        } else if (act == MotionEvent.ACTION_UP) {
            for (int i = 0; i < btnRects.length; i++) {
                if (btnRects[i].contains(x, y)) {
                    focus = i;
                    invalidate();
                    buttonClickListener.onButtonClick(i);
                    return true;
                }
            }
            if (!popupRect.contains(x, y)) {
                buttonClickListener.onButtonClick(1); // Hide (Keep On)
                return true;
            }
        }
        return super.onTouchEvent(event);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (mode == MODE_NONE && !volumeVisible) return;
        float u = Math.min(getWidth() / 1920f, getHeight() / 1080f);
        if (u <= 0f) return;
        float w = getWidth() / u;
        float h = getHeight() / u;
        c.save();
        c.scale(u, u);
        if (mode == MODE_IDLE) {
            drawIdle(c, w, h);
        } else if (mode == MODE_OSD) {
            drawOsd(c, w, h);
        } else if (volumeVisible) {
            drawVolume(c, w);
        }
        c.restore();
    }

    private void drawIdle(Canvas c, float w, float h) {
        c.drawColor(0xA6000000);

        float pw = 960f;
        float ph = 520f;
        float px = (w - pw) / 2f;
        float py = (h - ph) / 2f;
        popupRect.set(px, py, px + pw, py + ph);

        // Floating popup card
        fill.setColor(BG);
        c.drawRoundRect(popupRect, 28, 28, fill);
        stroke.setColor(0xFF2B4C7E);
        stroke.setStrokeWidth(3f);
        c.drawRoundRect(popupRect, 28, 28, stroke);

        // Top accent bar inside card
        fill.setColor(ACCENT);
        r.set(px + 28, py + 12, px + pw - 28, py + 18);
        c.drawRoundRect(r, 3, 3, fill);

        // Header: JAC Cast + live status pill
        text(c, "JAC Cast", px + 48, py + 84, 38, ACCENT, Typeface.DEFAULT_BOLD, Paint.Align.LEFT);

        String st = fit(status, 24, Typeface.DEFAULT_BOLD, 420f);
        float pillW = measure(st, 24, Typeface.DEFAULT_BOLD) + 74;
        r.set(px + pw - 48 - pillW, py + 44, px + pw - 48, py + 94);
        fill.setColor(PANEL);
        c.drawRoundRect(r, 25, 25, fill);
        stroke.setColor(statusColor);
        stroke.setStrokeWidth(2f);
        c.drawRoundRect(r, 25, 25, stroke);
        fill.setColor(statusColor);
        c.drawCircle(r.left + 26, py + 69, 8, fill);
        text(c, st, r.left + 46, py + 78, 24, TEXT, Typeface.DEFAULT_BOLD, Paint.Align.LEFT);

        // TV Name + IP:Port
        text(c, fit(device, 68, Typeface.DEFAULT_BOLD, pw - 96), px + 48, py + 186, 68, TEXT,
                Typeface.DEFAULT_BOLD, Paint.Align.LEFT);
        text(c, fit(network, 28, Typeface.DEFAULT, pw - 96), px + 48, py + 230, 28, MUTED,
                Typeface.DEFAULT, Paint.Align.LEFT);

        // Status rows card
        r.set(px + 48, py + 260, px + pw - 48, py + 372);
        fill.setColor(PANEL);
        c.drawRoundRect(r, 18, 18, fill);
        stroke.setColor(PANEL_EDGE);
        stroke.setStrokeWidth(1.5f);
        c.drawRoundRect(r, 18, 18, stroke);

        text(c, "DLNA / Windows Cast", px + 72, py + 305, 26, MUTED, Typeface.DEFAULT, Paint.Align.LEFT);
        text(c, fit(dlnaStatus, 26, Typeface.DEFAULT_BOLD, 420f), px + pw - 72, py + 305, 26,
                "Active".equals(dlnaStatus) ? COLOR_GOOD : COLOR_WARN, Typeface.DEFAULT_BOLD, Paint.Align.RIGHT);

        text(c, "Miracast (Win+K / Phone)", px + 72, py + 349, 26, MUTED, Typeface.DEFAULT, Paint.Align.LEFT);
        text(c, fit(miracastStatus, 26, Typeface.DEFAULT_BOLD, 420f), px + pw - 72, py + 349, 26,
                ACCENT, Typeface.DEFAULT_BOLD, Paint.Align.RIGHT);

        if (last.length() > 0) {
            text(c, fit("Last: " + last, 21, Typeface.DEFAULT, pw - 96), px + 48, py + 402, 21, MUTED,
                    Typeface.DEFAULT, Paint.Align.LEFT);
        }

        // 3 centered action buttons
        float gap = 24f;
        float bw = (pw - 96f - gap * 2f) / 3f;
        float bx = px + 48f;
        float by = py + ph - 98f;
        for (int i = 0; i < BTN_LABELS.length; i++) {
            r.set(bx, by, bx + bw, by + 64f);
            btnRects[i].set(r);
            boolean f = (i == focus);
            fill.setColor(f ? 0xFF0E486E : 0xFF182E4E);
            c.drawRoundRect(r, 14, 14, fill);
            stroke.setColor(f ? ACCENT : 0xFF2C4E7A);
            stroke.setStrokeWidth(f ? 5f : 2f);
            c.drawRoundRect(r, 14, 14, stroke);
            text(c, BTN_LABELS[i], bx + bw / 2f, by + 42f, 26, TEXT, Typeface.DEFAULT_BOLD, Paint.Align.CENTER);
            bx += bw + gap;
        }
    }

    private void drawOsd(Canvas c, float w, float h) {
        float top = h - 340;
        if (scrimTop != top) {
            scrimTop = top;
            scrim.setShader(new LinearGradient(0, top, 0, h, 0x00000000, 0xE6000000, Shader.TileMode.CLAMP));
        }
        r.set(0, top, w, h);
        c.drawRect(r, scrim);

        String shownTitle = mirror ? "Screen mirror" : title;
        text(c, fit(shownTitle, 44, Typeface.DEFAULT_BOLD, w - 180), 90, h - 205, 44, TEXT,
                Typeface.DEFAULT_BOLD, Paint.Align.LEFT);

        if (!mirror) {
            // state glyph: triangle = playing, two bars = paused
            fill.setColor(TEXT);
            if (playing) {
                tri.reset();
                tri.moveTo(90, h - 160);
                tri.lineTo(90, h - 108);
                tri.lineTo(136, h - 134);
                tri.close();
                c.drawPath(tri, fill);
            } else {
                r.set(90, h - 160, 106, h - 108);
                c.drawRect(r, fill);
                r.set(120, h - 160, 136, h - 108);
                c.drawRect(r, fill);
            }

            float x0 = 180;
            float x1 = w - 340;
            float cy = h - 134;
            fill.setColor(0x66FFFFFF);
            r.set(x0, cy - 5, x1, cy + 5);
            c.drawRoundRect(r, 5, 5, fill);
            if (durMs > 0) {
                float ratio = Math.max(0f, Math.min(1f, posMs / (float) durMs));
                float px = x0 + (x1 - x0) * ratio;
                fill.setColor(ACCENT);
                r.set(x0, cy - 5, px, cy + 5);
                c.drawRoundRect(r, 5, 5, fill);
                fill.setColor(0xFFFFFFFF);
                c.drawCircle(px, cy, 15, fill);
            }

            sb.setLength(0);
            appendTime(sb, posMs);
            if (durMs > 0) {
                sb.append(" / ");
                appendTime(sb, durMs);
            }
            txt.setTextSize(32);
            txt.setTypeface(Typeface.DEFAULT);
            txt.setTextAlign(Paint.Align.RIGHT);
            txt.setColor(TEXT);
            c.drawText(sb, 0, sb.length(), w - 90, h - 122, txt);
        }

        text(c, mirror ? "BACK = stop mirroring"
                        : "OK = play / pause      LEFT / RIGHT = seek 10 s      BACK = stop",
                90, h - 55, 25, MUTED, Typeface.DEFAULT, Paint.Align.LEFT);

        if (volumeVisible) {
            drawVolume(c, w);
        }
    }

    private void drawVolume(Canvas c, float w) {
        r.set(w - 560, 56, w - 80, 128);
        fill.setColor(0xCC121D33);
        c.drawRoundRect(r, 36, 36, fill);
        sb.setLength(0);
        if (muted) {
            sb.append("MUTE");
        } else {
            sb.append("VOL ").append(volume);
        }
        txt.setTextSize(30);
        txt.setTypeface(Typeface.DEFAULT_BOLD);
        txt.setTextAlign(Paint.Align.LEFT);
        txt.setColor(TEXT);
        c.drawText(sb, 0, sb.length(), w - 530, 103, txt);
        float bx0 = w - 400;
        float bx1 = w - 110;
        fill.setColor(0x55FFFFFF);
        r.set(bx0, 87, bx1, 97);
        c.drawRoundRect(r, 5, 5, fill);
        if (!muted) {
            fill.setColor(ACCENT);
            r.set(bx0, 87, bx0 + (bx1 - bx0) * Math.max(0, Math.min(100, volume)) / 100f, 97);
            c.drawRoundRect(r, 5, 5, fill);
        }
    }

    // ----------------------------------------------------------------- helpers

    private void text(Canvas c, String s, float x, float y, float size, int color, Typeface tf, Paint.Align a) {
        txt.setTextSize(size);
        txt.setTypeface(tf);
        txt.setTextAlign(a);
        txt.setColor(color);
        c.drawText(s, x, y, txt);
    }

    private float measure(String s, float size, Typeface tf) {
        txt.setTextSize(size);
        txt.setTypeface(tf);
        return txt.measureText(s);
    }

    private String fit(String s, float size, Typeface tf, float maxW) {
        if (s == null || s.length() == 0) return "";
        txt.setTextSize(size);
        txt.setTypeface(tf);
        if (txt.measureText(s) <= maxW) return s;
        return TextUtils.ellipsize(s, txt, maxW, TextUtils.TruncateAt.END).toString();
    }

    private static void appendTime(StringBuilder b, int ms) {
        int total = Math.max(0, ms) / 1000;
        int s = total % 60;
        int m = (total / 60) % 60;
        int hr = total / 3600;
        if (hr > 0) {
            b.append(hr).append(':');
            if (m < 10) b.append('0');
        }
        b.append(m).append(':');
        if (s < 10) b.append('0');
        b.append(s);
    }
}
