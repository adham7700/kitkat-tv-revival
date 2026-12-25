package com.jac.smarthub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioManager;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.PopupWindow;

/** Vertical volume bar popup. D-pad UP/DOWN = louder/quieter, OK/Back = close. Touch/mouse drag works too. Auto-hides after 4 s. */
public final class VolumePopup {
    private VolumePopup() {}

    public static void show(Context ctx, View anchor) {
        float dp = ctx.getResources().getDisplayMetrics().density;
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        Bar bar = new Bar(ctx, am, dp);
        int w = Math.round(64 * dp);
        PopupWindow pw = new PopupWindow(bar, w, Math.round(240 * dp), true);
        pw.setBackgroundDrawable(new ColorDrawable(0));
        pw.setOutsideTouchable(true);
        bar.pw = pw;
        pw.showAsDropDown(anchor, (anchor.getWidth() - w) / 2, Math.round(6 * dp));
        bar.requestFocus();
    }

    private static final class Bar extends View {
        final AudioManager am;
        final float dp;
        final int max;
        int cur;
        PopupWindow pw;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        final Runnable hide = new Runnable() {
            @Override public void run() { if (pw != null) pw.dismiss(); }
        };

        Bar(Context c, AudioManager am, float dp) {
            super(c);
            this.am = am;
            this.dp = dp;
            max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        void set(int v) {
            v = Math.max(0, Math.min(max, v));
            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0); } catch (Exception ignored) {}
            cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            invalidate();
            kick();
        }

        void kick() {
            removeCallbacks(hide);
            postDelayed(hide, 4000);
        }

        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); kick(); }
        @Override protected void onDetachedFromWindow() { removeCallbacks(hide); super.onDetachedFromWindow(); }

        @Override
        public boolean onKeyDown(int k, KeyEvent e) {
            if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_VOLUME_UP) { set(cur + 1); return true; }
            if (k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_VOLUME_DOWN) { set(cur - 1); return true; }
            if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_BACK) {
                if (pw != null) pw.dismiss();
                return true;
            }
            return super.onKeyDown(k, e);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float top = 46 * dp, bottom = getHeight() - 22 * dp;
            float f = 1f - (e.getY() - top) / (bottom - top);
            set(Math.round(Math.max(0f, Math.min(1f, f)) * max));
            return true;
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            r.set(1.5f * dp, 1.5f * dp, w - 1.5f * dp, h - 1.5f * dp);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xF00A1224);
            c.drawRoundRect(r, 16 * dp, 16 * dp, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.5f * dp);
            p.setColor(0xFF38BDF8);
            c.drawRoundRect(r, 16 * dp, 16 * dp, p);

            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFFFFFFF);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextSize(15 * dp);
            c.drawText((cur * 100 / max) + "", w / 2, 30 * dp, p);

            float top = 46 * dp, bottom = h - 22 * dp, cx = w / 2, tw = 6 * dp;
            float y = bottom - (bottom - top) * cur / max;
            r.set(cx - tw, top, cx + tw, bottom);
            p.setColor(0xFF1E293B);
            c.drawRoundRect(r, tw, tw, p);
            r.set(cx - tw, y, cx + tw, bottom);
            p.setColor(0xFF38BDF8);
            c.drawRoundRect(r, tw, tw, p);
            p.setColor(0xFFFFFFFF);
            c.drawCircle(cx, y, 11 * dp, p);
            p.setColor(0xFF38BDF8);
            c.drawCircle(cx, y, 5 * dp, p);
        }
    }
}
