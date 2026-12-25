package com.jac.smarthub;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

/**
 * Same public API as before (constructor, setSubtitle, setActiveTab, setColors, ICON_* / STYLE_*).
 * Changes: content scales with tile height, bottom depth shade, focus "grow" + white/cyan ring,
 * badge-style featured icons, better clapper icon, text auto-fit. No bitmaps, no per-frame allocations.
 */
public class HubTileView extends View {
    public static final int STYLE_SIDEBAR = 0;
    public static final int STYLE_APP = 1;
    public static final int STYLE_FEATURED = 2;
    public static final int STYLE_QUICK = 3;
    public static final int STYLE_ICON = 4;

    public static final int ICON_HOME = 1, ICON_APPS = 2, ICON_MOVIES = 3, ICON_CAST = 4, ICON_GEAR = 5;
    public static final int ICON_YOUTUBE = 6, ICON_CLAPPER = 7, ICON_VLC = 8, ICON_GLOBE = 9;
    public static final int ICON_HDMI = 10, ICON_USB = 11, ICON_RAM = 12, ICON_WIFI = 13, ICON_VOLUME = 14;

    private final int style;
    private final int iconType;
    private int colorStart, colorEnd;
    private String title;
    private String subtitle;
    private int subtitleColor = 0xFF94A3B8;
    private boolean activeTab = false;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final RectF inner = new RectF();
    private final RectF arcRect = new RectF();
    private final Path path = new Path();
    private LinearGradient bgGrad;
    private LinearGradient sidebarActiveGrad;
    private LinearGradient topSheenGrad;
    private LinearGradient shadeGrad;
    private LinearGradient artScrimGrad;
    private int artRes;
    private Bitmap artBmp;
    private BitmapShader artShader;
    private final Matrix artMatrix = new Matrix();
    private final float dp;

    public HubTileView(Context ctx, int style, int iconType, String title, String subtitle, int colorStart, int colorEnd) {
        super(ctx);
        this.style = style;
        this.iconType = iconType;
        this.title = title;
        this.subtitle = subtitle;
        this.colorStart = colorStart;
        this.colorEnd = colorEnd;
        this.dp = ctx.getResources().getDisplayMetrics().density;
        paint.setDither(true);

        setFocusable(true);
        setFocusableInTouchMode(false); // Works smoothly for both remote D-pad & USB mouse
        setClickable(true);
    }

    public void setSubtitle(String sub, int color) {
        this.subtitle = sub;
        this.subtitleColor = color;
        invalidate();
    }

    public void setActiveTab(boolean active) {
        this.activeTab = active;
        invalidate();
    }

    public void setColors(int c1, int c2) {
        this.colorStart = c1;
        this.colorEnd = c2;
        buildShaders(getWidth(), getHeight());
        invalidate();
    }

    private void buildShaders(int w, int h) {
        if (w <= 0 || h <= 0) return;
        bgGrad = new LinearGradient(0, 0, w, h, colorStart, colorEnd, Shader.TileMode.CLAMP);
        sidebarActiveGrad = new LinearGradient(0, 0, 0, h, 0xEE1D6BFF, 0xDD0F2F7F, Shader.TileMode.CLAMP);
        topSheenGrad = new LinearGradient(0, 0, 0, h * 0.5f, 0x30FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        artScrimGrad = new LinearGradient(0, 0, 0, h, 0x14000000, 0xCC000000, Shader.TileMode.CLAMP);
        shadeGrad = new LinearGradient(0, h * 0.45f, 0, h, 0x00000000, 0x66000000, Shader.TileMode.CLAMP);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        buildShaders(w, h);
        loadArt();
    }

    /** Optional photo background (res/drawable-nodpi). Rounded, center-cropped, darkened at the bottom. 0 = none. */
    public void setArtwork(int resId) {
        artRes = resId;
        artBmp = null;
        artShader = null;
        loadArt();
        invalidate();
    }

    private void loadArt() {
        if (artRes == 0 || getWidth() <= 0 || getHeight() <= 0) return;
        try {
            if (artBmp == null) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeResource(getResources(), artRes, o);
                if (o.outWidth <= 0) return;
                int sample = 1;
                while (o.outWidth / (sample * 2) >= getWidth() && o.outHeight / (sample * 2) >= getHeight()) sample *= 2;
                o = new BitmapFactory.Options();
                o.inSampleSize = sample;
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                o.inScaled = false;
                artBmp = BitmapFactory.decodeResource(getResources(), artRes, o);
                if (artBmp == null) return;
                artShader = new BitmapShader(artBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            }
            float p0 = 3.6f * dp, rw = getWidth() - 2 * p0, rh = getHeight() - 2 * p0;
            float sc = Math.max(rw / artBmp.getWidth(), rh / artBmp.getHeight());
            artMatrix.setScale(sc, sc);
            artMatrix.postTranslate(p0 + (rw - artBmp.getWidth() * sc) / 2f, p0 + (rh - artBmp.getHeight() * sc) / 2f);
            artShader.setLocalMatrix(artMatrix);
        } catch (Throwable t) {
            artBmp = null;
            artShader = null;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (artRes != 0 && artBmp == null) loadArt();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        artBmp = null; // each tile owns its bitmap; let GC free it (no recycle, nothing shared)
        artShader = null;
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        invalidate();
    }

    /** Draws text, shrinking the size if it would be wider than maxW. Uses current align/color/typeface. */
    private void drawFit(Canvas c, String t, float x, float y, float size, float maxW) {
        textPaint.setTextSize(size);
        float tw = textPaint.measureText(t);
        if (tw > maxW && maxW > 0) textPaint.setTextSize(size * maxW / tw);
        c.drawText(t, x, y, textPaint);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        boolean focused = isFocused();
        boolean big = (style == STYLE_APP || style == STYLE_FEATURED);

        // Content scale: bigger tiles get bigger icons/text (1.0 at the old 104dp height)
        float s = big ? Math.max(1f, Math.min(1.5f, h / (104 * dp))) : 1f;

        // Focused tile "grows" by using less padding (stays inside the view bounds, so the glow is never clipped)
        float pad = (focused ? 3.6f : 5f) * dp;
        float rad = (style == STYLE_QUICK || style == STYLE_ICON ? 10 : 16) * dp;
        rect.set(pad, pad, w - pad, h - pad);

        // ---------- Background ----------
        paint.setStyle(Paint.Style.FILL);
        if (style == STYLE_SIDEBAR) {
            if (focused || activeTab) {
                paint.setShader(sidebarActiveGrad);
                c.drawRoundRect(rect, rad, rad, paint);
                paint.setShader(null);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.5f * dp);
                paint.setColor(focused ? 0x00000000 : 0x884DA3FF);
                if (!focused) c.drawRoundRect(rect, rad, rad, paint);
            }
        } else {
            paint.setShader(bgGrad);
            c.drawRoundRect(rect, rad, rad, paint);
            if (artShader != null) {
                paint.setShader(artShader);
                c.drawRoundRect(rect, rad, rad, paint);
                paint.setShader(artScrimGrad);
                c.drawRoundRect(rect, rad, rad, paint);
            }

            if (style == STYLE_APP && topSheenGrad != null) {
                paint.setShader(topSheenGrad);
                c.drawRoundRect(rect, rad, rad, paint);
            }
            if (big && shadeGrad != null) {
                paint.setShader(shadeGrad);
                c.drawRoundRect(rect, rad, rad, paint);
            }
            paint.setShader(null);

            if (!focused) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1 * dp);
                paint.setColor(style == STYLE_APP ? 0x44FFFFFF : 0x44476999);
                c.drawRoundRect(rect, rad, rad, paint);
            }
        }

        // ---------- Focus ring: cyan glow + crisp white edge (API-19 safe) ----------
        if (focused) {
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0x3338BDF8);
            paint.setStrokeWidth(6.4f * dp);
            c.drawRoundRect(rect, rad, rad, paint);
            paint.setColor(0x8838BDF8);
            paint.setStrokeWidth(3.6f * dp);
            c.drawRoundRect(rect, rad, rad, paint);
            paint.setColor(0xFFFFFFFF);
            paint.setStrokeWidth(2 * dp);
            c.drawRoundRect(rect, rad, rad, paint);
        }

        // ---------- Content ----------
        int saved = -1;
        if (focused && big) {
            saved = c.save();
            c.scale(1.04f, 1.04f, w * 0.5f, h * 0.5f);
        }

        if (style == STYLE_SIDEBAR) {
            if ((focused || activeTab) && iconType == ICON_HOME) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xFFFFFFFF);
                c.drawCircle(w * 0.5f, h * 0.40f, 20 * dp, paint);
                drawIcon(c, w * 0.5f, h * 0.40f, 13 * dp, 0xFF1D4ED8);
            } else {
                drawIcon(c, w * 0.5f, h * 0.40f, 16f * dp, (focused || activeTab) ? 0xFFFFFFFF : 0xFF94A3B8);
            }
            textPaint.setColor((focused || activeTab) ? 0xFFFFFFFF : 0xFF94A3B8);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTypeface(focused || activeTab ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            drawFit(c, title, w * 0.5f, h * 0.83f, 14 * dp, w - 8 * dp);

        } else if (style == STYLE_APP) {
            drawIcon(c, w * 0.5f, h * 0.40f, (iconType == ICON_YOUTUBE ? 27 : 22) * dp * s, 0xFFFFFFFF);
            textPaint.setColor(0xFFFFFFFF);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
            drawFit(c, title, w * 0.5f, h * 0.82f, 15f * dp * s, w - 20 * dp);

            // Small status chip (e.g. Screen Mirroring ON / OFF)
            if (subtitle != null) {
                textPaint.setTypeface(Typeface.DEFAULT_BOLD);
                textPaint.setTextAlign(Paint.Align.CENTER);
                textPaint.setTextSize(10 * dp * s);
                float tw = textPaint.measureText(subtitle);
                float cw = tw + 14 * dp * s, ch = 17 * dp * s;
                float cx0 = w - pad - 8 * dp - cw, cy0 = pad + 8 * dp;
                inner.set(cx0, cy0, cx0 + cw, cy0 + ch);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x55000000);
                c.drawRoundRect(inner, ch / 2, ch / 2, paint);
                textPaint.setColor(subtitleColor);
                c.drawText(subtitle, cx0 + cw / 2, cy0 + ch * 0.72f, textPaint);
            }

        } else if (style == STYLE_FEATURED) {
            // Icon in a soft rounded badge
            float bs = 36 * dp * s;
            float bx0 = 16 * dp, by0 = h * 0.10f;
            inner.set(bx0, by0, bx0 + bs, by0 + bs);
            paint.setShader(null);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x26FFFFFF);
            c.drawRoundRect(inner, 9 * dp * s, 9 * dp * s, paint);
            drawIcon(c, bx0 + bs / 2, by0 + bs / 2, 13f * dp * s, 0xFF7DD3FC);

            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setColor(0xFFFFFFFF);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
            drawFit(c, title, 16 * dp, h * 0.66f, 17 * dp * s, w - 32 * dp);

            if (subtitle != null) {
                textPaint.setColor(subtitleColor);
                textPaint.setTypeface(Typeface.DEFAULT);
                drawFit(c, subtitle, 16 * dp, h * 0.84f, 13.5f * dp * s, w * 0.6f);

                float bx = w - 24 * dp;
                float by = h * 0.79f;
                float br = 10.5f * dp * s;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x33FFFFFF);
                c.drawCircle(bx, by, br, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.7f * dp);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setColor(0xFFFFFFFF);
                c.drawLine(bx - 1.5f * dp, by - 3.2f * dp * s, bx + 2 * dp, by, paint);
                c.drawLine(bx + 2 * dp, by, bx - 1.5f * dp, by + 3.2f * dp * s, paint);
            }

        } else if (style == STYLE_ICON) {
            drawIcon(c, w * 0.5f, h * 0.5f, Math.min(w, h) * 0.27f, 0xFFFFFFFF);

        } else if (style == STYLE_QUICK) {
            drawIcon(c, 26 * dp, h * 0.5f, 14 * dp, 0xFFE2E8F0);
            float tx = 50 * dp;
            float maxW = w - tx - 6 * dp;
            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setColor(0xFFFFFFFF);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
            drawFit(c, title, tx, h * 0.42f, 14 * dp, maxW);

            if (subtitle != null) {
                textPaint.setColor(subtitleColor);
                textPaint.setTypeface(Typeface.DEFAULT);
                drawFit(c, subtitle, tx, h * 0.74f, 12.5f * dp, maxW);
            }
        }

        if (saved != -1) c.restoreToCount(saved);
    }

    private void drawIcon(Canvas c, float cx, float cy, float r, int color) {
        paint.setShader(null);
        paint.setColor(color);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        float sw = Math.max(2 * dp, r * 0.11f); // stroke grows a little with big icons

        switch (iconType) {
            case ICON_HOME:
                paint.setStyle(Paint.Style.FILL);
                path.reset();
                path.moveTo(cx, cy - r);
                path.lineTo(cx + r, cy - r * 0.05f);
                path.lineTo(cx + r * 0.7f, cy - r * 0.05f);
                path.lineTo(cx + r * 0.7f, cy + r * 0.9f);
                path.lineTo(cx - r * 0.7f, cy + r * 0.9f);
                path.lineTo(cx - r * 0.7f, cy - r * 0.05f);
                path.lineTo(cx - r, cy - r * 0.05f);
                path.close();
                c.drawPath(path, paint);
                break;

            case ICON_APPS:
                paint.setStyle(Paint.Style.FILL);
                float g = r * 0.62f, sz = r * 0.22f;
                for (int row = -1; row <= 1; row++) {
                    for (int col = -1; col <= 1; col++) {
                        inner.set(cx + col * g - sz, cy + row * g - sz, cx + col * g + sz, cy + row * g + sz);
                        c.drawRoundRect(inner, 2 * dp, 2 * dp, paint);
                    }
                }
                break;

            case ICON_YOUTUBE:
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xFFEF4444);
                inner.set(cx - r * 1.15f, cy - r * 0.78f, cx + r * 1.15f, cy + r * 0.78f);
                c.drawRoundRect(inner, r * 0.38f, r * 0.38f, paint);
                paint.setColor(0xFFFFFFFF);
                path.reset();
                path.moveTo(cx - r * 0.25f, cy - r * 0.38f);
                path.lineTo(cx + r * 0.47f, cy);
                path.lineTo(cx - r * 0.25f, cy + r * 0.38f);
                path.close();
                c.drawPath(path, paint);
                break;

            case ICON_MOVIES:
            case ICON_CLAPPER:
                // Clapperboard: body + tilted striped arm + play triangle
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw);
                inner.set(cx - r * 0.9f, cy - r * 0.1f, cx + r * 0.9f, cy + r * 0.85f);
                c.drawRoundRect(inner, 3 * dp, 3 * dp, paint);
                c.save();
                c.rotate(-12f, cx - r * 0.9f, cy - r * 0.1f);
                paint.setStyle(Paint.Style.FILL);
                inner.set(cx - r * 0.9f, cy - r * 0.62f, cx + r * 0.9f, cy - r * 0.18f);
                c.drawRoundRect(inner, 2 * dp, 2 * dp, paint);
                // stripes cut into the arm
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw * 0.9f);
                paint.setColor(0x66000000);
                for (int i = 0; i < 3; i++) {
                    float x0 = cx - r * 0.5f + i * r * 0.5f;
                    c.drawLine(x0, cy - r * 0.18f, x0 + r * 0.2f, cy - r * 0.62f, paint);
                }
                c.restore();
                paint.setColor(color);
                paint.setStyle(Paint.Style.FILL);
                path.reset();
                path.moveTo(cx - r * 0.2f, cy + r * 0.2f);
                path.lineTo(cx + r * 0.33f, cy + r * 0.47f);
                path.lineTo(cx - r * 0.2f, cy + r * 0.74f);
                path.close();
                c.drawPath(path, paint);
                break;

            case ICON_CAST:
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw);
                inner.set(cx - r * 0.95f, cy - r * 0.72f, cx + r * 0.95f, cy + r * 0.72f);
                c.drawRoundRect(inner, 3 * dp, 3 * dp, paint);
                arcRect.set(cx - r * 1.4f, cy + r * 0.1f, cx - r * 0.2f, cy + r * 1.3f);
                c.drawArc(arcRect, 270, 90, false, paint);
                arcRect.set(cx - r * 1.15f, cy + r * 0.35f, cx - r * 0.45f, cy + r * 1.05f);
                c.drawArc(arcRect, 270, 90, false, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawCircle(cx - r * 0.74f, cy + r * 0.7f, r * 0.09f, paint);
                break;

            case ICON_VLC:
                paint.setStyle(Paint.Style.FILL);
                path.reset();
                path.moveTo(cx, cy - r * 0.95f);
                path.lineTo(cx + r * 0.75f, cy + r * 0.8f);
                path.lineTo(cx - r * 0.75f, cy + r * 0.8f);
                path.close();
                c.drawPath(path, paint);
                paint.setColor(0xFFF57C00);
                c.drawRect(cx - r * 0.42f, cy - r * 0.15f, cx + r * 0.42f, cy + r * 0.15f, paint);
                break;

            case ICON_GLOBE:
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw);
                c.drawCircle(cx, cy, r * 0.88f, paint);
                inner.set(cx - r * 0.42f, cy - r * 0.88f, cx + r * 0.42f, cy + r * 0.88f);
                c.drawOval(inner, paint);
                c.drawLine(cx - r * 0.88f, cy, cx + r * 0.88f, cy, paint);
                c.drawLine(cx, cy - r * 0.88f, cx, cy + r * 0.88f, paint);
                break;

            case ICON_HDMI:
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw);
                inner.set(cx - r, cy - r * 0.65f, cx + r, cy + r * 0.55f);
                c.drawRoundRect(inner, 3 * dp, 3 * dp, paint);
                c.drawLine(cx - r * 0.45f, cy + r * 0.85f, cx + r * 0.45f, cy + r * 0.85f, paint);
                break;

            case ICON_USB:
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw);
                inner.set(cx - r * 0.85f, cy - r * 0.6f, cx + r * 0.85f, cy + r * 0.7f);
                c.drawRoundRect(inner, 3 * dp, 3 * dp, paint);
                c.drawLine(cx - r * 0.85f, cy - r * 0.2f, cx + r * 0.85f, cy - r * 0.2f, paint);
                break;

            case ICON_RAM:
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw);
                inner.set(cx - r * 0.65f, cy - r * 0.65f, cx + r * 0.65f, cy + r * 0.65f);
                c.drawRoundRect(inner, 2 * dp, 2 * dp, paint);
                for (int i = -1; i <= 1; i++) {
                    float o = i * r * 0.35f;
                    c.drawLine(cx + o, cy - r * 0.95f, cx + o, cy - r * 0.65f, paint);
                    c.drawLine(cx + o, cy + r * 0.65f, cx + o, cy + r * 0.95f, paint);
                }
                break;

            case ICON_WIFI:
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw);
                arcRect.set(cx - r, cy - r * 0.5f, cx + r, cy + r * 1.4f);
                c.drawArc(arcRect, 225, 90, false, paint);
                arcRect.set(cx - r * 0.62f, cy - r * 0.1f, cx + r * 0.62f, cy + r * 1.1f);
                c.drawArc(arcRect, 225, 90, false, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawCircle(cx, cy + r * 0.55f, r * 0.18f, paint);
                break;

            case ICON_VOLUME:
                paint.setStyle(Paint.Style.FILL);
                path.reset();
                path.moveTo(cx - r, cy - r * 0.35f);
                path.lineTo(cx - r * 0.45f, cy - r * 0.35f);
                path.lineTo(cx + r * 0.15f, cy - r * 0.85f);
                path.lineTo(cx + r * 0.15f, cy + r * 0.85f);
                path.lineTo(cx - r * 0.45f, cy + r * 0.35f);
                path.lineTo(cx - r, cy + r * 0.35f);
                path.close();
                c.drawPath(path, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw);
                arcRect.set(cx - r * 0.35f, cy - r * 0.5f, cx + r * 0.65f, cy + r * 0.5f);
                c.drawArc(arcRect, -45, 90, false, paint);
                arcRect.set(cx - r * 0.8f, cy - r * 0.95f, cx + r * 1.1f, cy + r * 0.95f);
                c.drawArc(arcRect, -45, 90, false, paint);
                break;

            case ICON_GEAR:
            default:
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw * 1.1f);
                c.drawCircle(cx, cy, r * 0.42f, paint);
                for (int a = 0; a < 360; a += 45) {
                    double radA = Math.toRadians(a);
                    c.drawLine(
                            cx + (float) Math.cos(radA) * r * 0.55f,
                            cy + (float) Math.sin(radA) * r * 0.55f,
                            cx + (float) Math.cos(radA) * r * 0.88f,
                            cy + (float) Math.sin(radA) * r * 0.88f, paint);
                }
                break;
        }
    }
}


