package com.jac.cast;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.view.SurfaceHolder;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Low-GC HTTP MJPEG receiver for KitKat.
 *  - Session id per start(): an old worker can never stop, error or hide a newer stream.
 *  - One reusable frame buffer + one reusable RGB_565 bitmap (inBitmap).
 *  - If the decoder falls behind, frames are skipped so latency does not grow.
 *  - 20 s read timeout (senders may pause while the screen is static).
 */
public class MjpegReceiver {
    public interface Listener {
        void onConnected();
        void onError(String message);
        void onStopped();
    }

    private static final int INITIAL_BUF = 128 * 1024;
    private static final int MAX_FRAME_BYTES = 1500 * 1024;
    private static final int LAG_SKIP_BYTES = 32 * 1024;
    private static final int TIMEOUT_MS = 20000;
    private static final int MAX_TIMEOUTS = 2;

    private final AtomicInteger session = new AtomicInteger(0);
    private final Rect dst = new Rect();
    private volatile HttpURLConnection activeConn;
    private volatile boolean running = false;

    public boolean isRunning() {
        return running;
    }

    public void start(final String streamUrl, final SurfaceHolder holder, final Listener listener) {
        final int id = session.incrementAndGet();
        closeActive();
        running = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                runStream(id, streamUrl, holder, listener);
            }
        }, "JAC-MJPEG").start();
    }

    public void stop() {
        session.incrementAndGet();
        running = false;
        closeActive();
    }

    private void closeActive() {
        HttpURLConnection c = activeConn;
        activeConn = null;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    private boolean alive(int id) {
        return session.get() == id;
    }

    private void runStream(int id, String streamUrl, SurfaceHolder holder, Listener listener) {
        byte[] frameBuf = new byte[INITIAL_BUF];
        int frameLen = 0;
        Bitmap bmp = null;
        HttpURLConnection conn = null;
        String err = null;
        boolean connected = false;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        opts.inMutable = true;
        opts.inSampleSize = 1;
        opts.inDither = false;

        try {
            conn = (HttpURLConnection) new URL(streamUrl).openConnection();
            activeConn = conn;
            if (!alive(id)) return;
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "JACCast/1.0");
            int code = conn.getResponseCode();
            if (code != 200) {
                err = "MJPEG HTTP " + code;
                return;
            }

            InputStream in = new BufferedInputStream(conn.getInputStream(), 16384);
            byte[] chunk = new byte[8192];
            boolean inFrame = false;
            int prev = -1;
            int timeouts = 0;

            while (alive(id)) {
                int n;
                try {
                    n = in.read(chunk);
                    timeouts = 0;
                } catch (java.net.SocketTimeoutException ste) {
                    timeouts++;
                    if (timeouts <= MAX_TIMEOUTS && alive(id)) continue;
                    throw ste;
                }
                if (n < 0) {
                    if (alive(id)) err = "Stream ended";
                    break;
                }
                for (int i = 0; i < n; i++) {
                    int b = chunk[i] & 0xFF;
                    if (!inFrame) {
                        if (prev == 0xFF && b == 0xD8) {
                            frameBuf[0] = (byte) 0xFF;
                            frameBuf[1] = (byte) 0xD8;
                            frameLen = 2;
                            inFrame = true;
                        }
                    } else {
                        if (frameLen >= frameBuf.length) {
                            int next = Math.min(MAX_FRAME_BYTES, frameBuf.length * 2);
                            if (next > frameBuf.length) {
                                frameBuf = Arrays.copyOf(frameBuf, next);
                            } else {
                                inFrame = false;   // oversized frame: drop it
                                frameLen = 0;
                                prev = b;
                                continue;
                            }
                        }
                        frameBuf[frameLen++] = (byte) b;
                        if (prev == 0xFF && b == 0xD9) {
                            inFrame = false;
                            boolean lagging = in.available() > LAG_SKIP_BYTES;
                            if (!lagging && alive(id)) {
                                Bitmap decoded = decodeReuse(frameBuf, frameLen, opts, bmp);
                                if (decoded != null) {
                                    if (bmp != null && bmp != decoded) bmp.recycle();
                                    bmp = decoded;
                                    if (!connected) {
                                        connected = true;
                                        listener.onConnected();
                                    }
                                    drawFit(holder, bmp);
                                }
                            }
                            frameLen = 0;
                        }
                    }
                    prev = b;
                }
            }
        } catch (Exception e) {
            if (alive(id)) err = "MJPEG error: " + e.getMessage();
        } finally {
            if (bmp != null) bmp.recycle();
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
            if (alive(id)) {            // only the newest session may report back
                running = false;
                activeConn = null;
                if (err != null) {
                    listener.onError(err);
                } else {
                    listener.onStopped();
                }
            }
        }
    }

    private Bitmap decodeReuse(byte[] data, int len, BitmapFactory.Options opts, Bitmap reusable) {
        if (reusable != null && !reusable.isRecycled()) {
            opts.inBitmap = reusable;
            try {
                return BitmapFactory.decodeByteArray(data, 0, len, opts);
            } catch (IllegalArgumentException ignored) {
                // frame size changed (e.g. phone rotated): decode into a fresh bitmap
            }
        }
        opts.inBitmap = null;
        return BitmapFactory.decodeByteArray(data, 0, len, opts);
    }

    private void drawFit(SurfaceHolder holder, Bitmap bmp) {
        Canvas canvas = null;
        try {
            canvas = holder.lockCanvas();
            if (canvas == null) return;
            int cw = canvas.getWidth();
            int ch = canvas.getHeight();
            int bw = bmp.getWidth();
            int bh = bmp.getHeight();
            canvas.drawColor(Color.BLACK);
            float scale = Math.min((float) cw / bw, (float) ch / bh);
            int dw = Math.round(bw * scale);
            int dh = Math.round(bh * scale);
            int left = (cw - dw) / 2;
            int top = (ch - dh) / 2;
            dst.set(left, top, left + dw, top + dh);
            canvas.drawBitmap(bmp, null, dst, null);
        } catch (Exception ignored) {
        } finally {
            if (canvas != null) {
                try {
                    holder.unlockCanvasAndPost(canvas);
                } catch (Exception ignored) {
                }
            }
        }
    }
}
