package com.jac.smarthub;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Shader;
import android.view.View;

/**
 * Wallpaper = photo "hero" banner across the top ~46% of the screen, fading into dark navy below.
 * Photo (R.drawable.bg_scene) is decoded once as RGB_565 (~0.8 MB). No animation, no allocations in onDraw.
 */
public class SceneView extends View {
    private static final int BG = 0xFF050B1A;
    private Bitmap bmp;
    private final Rect src = new Rect();
    private final Rect dst = new Rect();
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint p = new Paint();
    private LinearGradient fadeGrad, leftGrad;
    private float bannerH, fadeTop;

    public SceneView(Context ctx) {
        super(ctx);
        setFocusable(false);
        setClickable(false);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (w <= 0 || h <= 0) return;
        bannerH = h * 0.40f;
        fadeTop = bannerH * 0.45f;
        dst.set(0, 0, w, (int) bannerH);
        fadeGrad = new LinearGradient(0, fadeTop, 0, bannerH, 0x00050B1A, BG, Shader.TileMode.CLAMP);
        leftGrad = new LinearGradient(0, 0, w * 0.40f, 0, 0xCC030712, 0x00030712, Shader.TileMode.CLAMP);
        if (bmp == null) bmp = loadPhoto();
        if (bmp != null) {
            // Crop rows (no stretching) so the photo fills the banner exactly
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            int needH = Math.min(bh, Math.round(bw * bannerH / w));
            int top = Math.min(bh - needH, Math.round(bh * 0.15f));
            src.set(0, top, bw, top + needH);
        }
    }

    private Bitmap loadPhoto() {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeResource(getResources(), R.drawable.bg_scene, o);
            if (o.outWidth <= 0) return null;
            int s = 1;
            while (o.outWidth / (s * 2) >= 1000) s *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = s;
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            o.inDither = true;
            o.inScaled = false;
            return BitmapFactory.decodeResource(getResources(), R.drawable.bg_scene, o);
        } catch (Throwable t) { // OOM on a weak TV -> plain dark background
            return null;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (bmp == null && getWidth() > 0) onSizeChanged(getWidth(), getHeight(), 0, 0);
    }

    @Override
    protected void onDraw(Canvas c) {
        c.drawColor(BG);
        if (bmp == null || fadeGrad == null) return;
        c.drawBitmap(bmp, src, dst, bmpPaint);
        p.setShader(leftGrad);
        c.drawRect(0, 0, getWidth() * 0.40f, bannerH, p);
        p.setShader(fadeGrad);
        c.drawRect(0, fadeTop, getWidth(), bannerH, p);
        p.setShader(null);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (bmp != null) {
            bmp.recycle();
            bmp = null;
        }
    }
}
