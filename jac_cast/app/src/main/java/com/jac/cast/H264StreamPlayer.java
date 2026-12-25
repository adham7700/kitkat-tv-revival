package com.jac.cast;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Low-latency raw Annex-B H.264 TCP push receiver for KitKat (API 19).
 * - Opens a ServerSocket on port 49153 (SO_RCVBUF=64KB, TCP_NODELAY=true, single active client).
 * - Uses an incremental O(N) Annex-B scanner with single-compaction per read into a 512 KB buffer.
 * - Splits MediaCodec output draining onto a dedicated JAC-H264-Render thread, joined before stop/release.
 */
public class H264StreamPlayer {
    private static final String TAG = "JAC_H264";
    public static final int DEFAULT_PORT = 49153;
    private static final int STREAM_BUF_BYTES = 512 * 1024;
    private static final int TCP_BUF_BYTES = 64 * 1024;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int SURFACE_WAIT_MS = 3000;

    public interface Listener {
        void onListening(int port);
        void onConnected();
        void onVideoSize(int width, int height);
        void onError(String message);
        void onStopped();
    }

    private final AtomicInteger session = new AtomicInteger(0);
    private final AtomicInteger clientGen = new AtomicInteger(0);
    private final AtomicLong renderedFrames = new AtomicLong(0L);
    private final Object codecLock = new Object();

    private volatile boolean listening = false;
    private volatile boolean running = false;
    private volatile boolean renderRunning = false;
    private volatile ServerSocket activeServer;
    private volatile Socket activeClient;
    private volatile Thread acceptThread;
    private volatile Thread decodeThread;
    private volatile Thread renderThread;
    private volatile MediaCodec activeCodec;

    public boolean isListening() {
        return listening;
    }

    public boolean isRunning() {
        return running;
    }

    public void start(final int port, final SurfaceHolder holder, final Listener listener) {
        final int id = session.incrementAndGet();
        stopInternal(false);
        running = true;
        listening = false;

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runServer(id, port, holder, listener);
            }
        }, "JAC-H264-Accept");
        acceptThread = t;
        t.start();
    }

    public void stop() {
        session.incrementAndGet();
        clientGen.incrementAndGet();
        stopInternal(true);
    }

    private void stopInternal(boolean joinThreads) {
        running = false;
        renderRunning = false;
        listening = false;
        closeActiveClient();
        closeActiveServer();

        if (joinThreads) {
            Thread dt = decodeThread;
            if (dt != null && dt != Thread.currentThread()) {
                try { dt.join(1500); } catch (InterruptedException ignored) {}
            }
            joinRenderThread();
            Thread at = acceptThread;
            if (at != null && at != Thread.currentThread()) {
                try { at.join(500); } catch (InterruptedException ignored) {}
            }
            releaseActiveCodec();
        }
    }

    private void joinRenderThread() {
        renderRunning = false;
        Thread rt = renderThread;
        renderThread = null;
        if (rt != null && rt != Thread.currentThread()) {
            try { rt.join(1000); } catch (InterruptedException ignored) {}
        }
    }

    private void closeActiveServer() {
        ServerSocket ss = activeServer;
        activeServer = null;
        if (ss != null) {
            try { ss.close(); } catch (Exception ignored) {}
        }
    }

    private void closeActiveClient() {
        Socket s = activeClient;
        activeClient = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private void releaseActiveCodec() {
        joinRenderThread();
        synchronized (codecLock) {
            MediaCodec c = activeCodec;
            activeCodec = null;
            if (c != null) {
                try { c.stop(); } catch (Exception ignored) {}
                try { c.release(); } catch (Exception ignored) {}
            }
        }
    }

    private boolean alive(int id) {
        return running && session.get() == id;
    }

    private void runServer(int id, int port, SurfaceHolder holder, Listener listener) {
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.setReceiveBufferSize(TCP_BUF_BYTES);
            ss.bind(new InetSocketAddress(port), 2);
            activeServer = ss;
            if (!alive(id)) {
                closeActiveServer();
                return;
            }
            listening = true;
            Log.i(TAG, "TCP server listening on :" + port + " (rcvbuf=" + TCP_BUF_BYTES + ")");
            if (listener != null) listener.onListening(port);

            while (alive(id)) {
                final Socket client;
                try {
                    client = ss.accept();
                } catch (IOException e) {
                    if (!alive(id)) break;
                    Log.w(TAG, "Accept error: " + e.getMessage());
                    break;
                }

                if (!alive(id)) {
                    try { client.close(); } catch (Exception ignored) {}
                    break;
                }

                // Single active client: cleanly replace any stale connection
                final int cId = clientGen.incrementAndGet();
                closeActiveClient();
                Thread prevDecode = decodeThread;
                if (prevDecode != null) {
                    try { prevDecode.join(1500); } catch (InterruptedException ignored) {}
                }

                try {
                    client.setTcpNoDelay(true);
                    client.setReceiveBufferSize(TCP_BUF_BYTES);
                    client.setSoTimeout(READ_TIMEOUT_MS);
                } catch (Exception ignored) {}
                activeClient = client;
                Log.i(TAG, "Client connected from " + client.getRemoteSocketAddress());

                Thread dt = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        runDecode(id, cId, client, holder, listener);
                    }
                }, "JAC-H264-Decode");
                decodeThread = dt;
                dt.start();
            }
        } catch (Exception e) {
            if (alive(id)) {
                Log.e(TAG, "Server bind/accept failed: " + e.getMessage());
                if (listener != null) listener.onError("H264 server error: " + e.getMessage());
            }
        } finally {
            listening = false;
            closeActiveServer();
        }
    }

    private void startRenderThread(final int sessId, final int cId, final MediaCodec codec, final ByteBuffer[] initialOut) {
        joinRenderThread();
        renderedFrames.set(0L);
        renderRunning = true;
        Thread rt = new Thread(new Runnable() {
            @Override
            public void run() {
                ByteBuffer[] outBuffers = initialOut;
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                while (renderRunning && alive(sessId) && clientGen.get() == cId) {
                    int outIdx;
                    try {
                        outIdx = codec.dequeueOutputBuffer(info, 10000L);
                    } catch (Exception e) {
                        if (renderRunning && alive(sessId)) {
                            Log.w(TAG, "Render dequeueOutputBuffer stopped: " + e.getMessage());
                        }
                        break;
                    }
                    if (outIdx >= 0) {
                        boolean doRender = (info.size > 0);
                        try {
                            codec.releaseOutputBuffer(outIdx, doRender);
                        } catch (Exception e) {
                            break;
                        }
                        if (doRender) {
                            renderedFrames.incrementAndGet();
                        }
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break;
                        }
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                        try {
                            outBuffers = codec.getOutputBuffers();
                        } catch (Exception ignored) {
                            break;
                        }
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        try {
                            MediaFormat ofmt = codec.getOutputFormat();
                            Log.i(TAG, "INFO_OUTPUT_FORMAT_CHANGED: " + ofmt);
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }, "JAC-H264-Render");
        renderThread = rt;
        rt.start();
    }

    private void runDecode(int sessId, int cId, Socket client, SurfaceHolder holder, Listener listener) {
        byte[] streamBuf = new byte[STREAM_BUF_BYTES];
        int nalStart = -1;
        int readPos = 0;
        int scanPos = 0;

        byte[] sps = null;
        byte[] pps = null;
        int videoW = 1280;
        int videoH = 720;

        MediaCodec codec = null;
        ByteBuffer[] inBuffers = null;

        boolean notifiedConnected = false;
        long startUs = System.nanoTime() / 1000L;
        long inputFrames = 0L;
        long statsStartMs = System.currentTimeMillis();
        long lastStatsMs = statsStartMs;
        String err = null;

        try {
            InputStream in = client.getInputStream();

            while (alive(sessId) && clientGen.get() == cId) {
                if (readPos >= streamBuf.length) {
                    Log.w(TAG, "Stream buffer full without start code, resetting");
                    nalStart = -1;
                    readPos = 0;
                    scanPos = 0;
                }
                int n = in.read(streamBuf, readPos, streamBuf.length - readPos);
                if (n < 0) {
                    break;
                }
                if (n == 0) continue;
                readPos += n;

                if (nalStart < 0) {
                    int firstSc = findStartCode(streamBuf, Math.max(0, scanPos - 3), readPos);
                    if (firstSc < 0) {
                        if (readPos > 3) {
                            System.arraycopy(streamBuf, readPos - 3, streamBuf, 0, 3);
                            readPos = 3;
                        }
                        scanPos = readPos;
                        continue;
                    }
                    nalStart = firstSc;
                    int scLen = (streamBuf[nalStart + 2] == 1) ? 3 : 4;
                    scanPos = nalStart + scLen;
                }

                while (nalStart >= 0 && alive(sessId) && clientGen.get() == cId) {
                    int scLen = (streamBuf[nalStart + 2] == 1) ? 3 : 4;
                    int searchFrom = Math.max(nalStart + scLen, scanPos - 3);
                    int nextSc = findStartCode(streamBuf, searchFrom, readPos);
                    if (nextSc < 0) {
                        scanPos = readPos;
                        break;
                    }

                    int nalLen = nextSc - nalStart;
                    if (nalLen > scLen) {
                        int nalType = streamBuf[nalStart + scLen] & 0x1F;
                        if (nalType == 7) {
                            byte[] newSps = normalizeAnnexB(streamBuf, nalStart, scLen, nextSc);
                            boolean changed = (sps == null || !Arrays.equals(sps, newSps));
                            sps = newSps;
                            int[] dims = parseSpsDimensions(sps, 4, sps.length);
                            videoW = dims[0];
                            videoH = dims[1];
                            if (codec != null && changed) {
                                Log.i(TAG, "SPS changed (" + videoW + "x" + videoH + "), reconfiguring");
                                releaseActiveCodec();
                                codec = null;
                                inBuffers = null;
                            }
                        } else if (nalType == 8) {
                            byte[] newPps = normalizeAnnexB(streamBuf, nalStart, scLen, nextSc);
                            boolean changed = (pps == null || !Arrays.equals(pps, newPps));
                            pps = newPps;
                            if (codec != null && changed) {
                                Log.i(TAG, "PPS changed, reconfiguring");
                                releaseActiveCodec();
                                codec = null;
                                inBuffers = null;
                            }
                        }

                        if (codec == null && sps != null && pps != null) {
                            Surface surf = waitForValidSurface(sessId, cId, holder);
                            if (surf == null) {
                                throw new IOException("Surface unavailable");
                            }
                            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", videoW, videoH);
                            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps));

                            codec = MediaCodec.createDecoderByType("video/avc");
                            synchronized (codecLock) {
                                activeCodec = codec;
                            }
                            codec.configure(fmt, surf, null, 0);
                            codec.start();
                            inBuffers = codec.getInputBuffers();
                            ByteBuffer[] outBuffers = codec.getOutputBuffers();
                            startRenderThread(sessId, cId, codec, outBuffers);

                            Log.i(TAG, "MediaCodec started (" + videoW + "x" + videoH
                                    + ", csd0=" + sps.length + "B, csd1=" + pps.length + "B)");
                            if (listener != null) {
                                listener.onVideoSize(videoW, videoH);
                                if (!notifiedConnected) {
                                    notifiedConnected = true;
                                    listener.onConnected();
                                }
                            }
                            statsStartMs = System.currentTimeMillis();
                            lastStatsMs = statsStartMs;
                        }

                        if (codec != null && (nalType == 1 || nalType == 5)) {
                            while (alive(sessId) && clientGen.get() == cId) {
                                int inIdx = codec.dequeueInputBuffer(10000L);
                                if (inIdx >= 0) {
                                    ByteBuffer dst = inBuffers[inIdx];
                                    dst.clear();
                                    if (nalLen <= dst.capacity()) {
                                        dst.put(streamBuf, nalStart, nalLen);
                                        long ptsUs = (System.nanoTime() / 1000L) - startUs;
                                        codec.queueInputBuffer(inIdx, 0, nalLen, ptsUs, 0);
                                        inputFrames++;
                                    } else {
                                        Log.w(TAG, "NAL exceeds input buffer: " + nalLen + " > " + dst.capacity());
                                    }
                                    break;
                                }
                            }

                            long now = System.currentTimeMillis();
                            if (now - lastStatsMs >= 2000L) {
                                double elapsed = Math.max(0.001, (now - statsStartMs) / 1000.0);
                                long rend = renderedFrames.get();
                                Log.i(TAG, String.format(Locale.US, "Stats: in=%d rendered=%d avgFps=%.1f",
                                        inputFrames, rend, rend / elapsed));
                                lastStatsMs = now;
                            }
                        }
                    }

                    nalStart = nextSc;
                    int nextScLen = (streamBuf[nalStart + 2] == 1) ? 3 : 4;
                    scanPos = nalStart + nextScLen;
                }

                // Compact at most once per socket read()
                if (nalStart > 0) {
                    int rem = readPos - nalStart;
                    if (rem > 0) {
                        System.arraycopy(streamBuf, nalStart, streamBuf, 0, rem);
                    }
                    readPos = rem;
                    scanPos -= nalStart;
                    nalStart = 0;
                }
            }

            // Flush final trailing NAL on clean EOF
            if (codec != null && nalStart >= 0 && alive(sessId) && clientGen.get() == cId) {
                int remLen = readPos - nalStart;
                if (remLen >= 4) {
                    int scLen = (streamBuf[nalStart + 2] == 1) ? 3 : 4;
                    if (remLen > scLen) {
                        int nalType = streamBuf[nalStart + scLen] & 0x1F;
                        if (nalType == 1 || nalType == 5) {
                            int inIdx = codec.dequeueInputBuffer(20000L);
                            if (inIdx >= 0) {
                                ByteBuffer dst = inBuffers[inIdx];
                                dst.clear();
                                if (remLen <= dst.capacity()) {
                                    dst.put(streamBuf, nalStart, remLen);
                                    long ptsUs = (System.nanoTime() / 1000L) - startUs;
                                    codec.queueInputBuffer(inIdx, 0, remLen, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    inputFrames++;
                                }
                            }
                        }
                    }
                }
                Thread rt = renderThread;
                if (rt != null) {
                    try { rt.join(120); } catch (InterruptedException ignored) {}
                }
            }
        } catch (Exception e) {
            if (alive(sessId) && clientGen.get() == cId) {
                err = "H264 stream error: " + e.getMessage();
                Log.e(TAG, err);
            }
        } finally {
            releaseActiveCodec();
            double totalSec = Math.max(0.001, (System.currentTimeMillis() - statsStartMs) / 1000.0);
            long rend = renderedFrames.get();
            Log.i(TAG, String.format(Locale.US, "Decode ended: in=%d rendered=%d elapsed=%.2fs avgFps=%.1f",
                    inputFrames, rend, totalSec, rend / totalSec));
            try { client.close(); } catch (Exception ignored) {}
            if (activeClient == client) activeClient = null;

            if (alive(sessId) && clientGen.get() == cId) {
                running = false;
                listening = false;
                closeActiveServer();
                if (listener != null) {
                    if (err != null) {
                        listener.onError(err);
                    } else {
                        listener.onStopped();
                    }
                }
            }
        }
    }

    private Surface waitForValidSurface(int sessId, int cId, SurfaceHolder holder) {
        long deadline = System.currentTimeMillis() + SURFACE_WAIT_MS;
        while (alive(sessId) && clientGen.get() == cId && System.currentTimeMillis() < deadline) {
            Surface s = holder.getSurface();
            if (s != null && s.isValid()) {
                return s;
            }
            try { Thread.sleep(20); } catch (InterruptedException e) { return null; }
        }
        Surface s = holder.getSurface();
        return (s != null && s.isValid()) ? s : null;
    }

    private static int findStartCode(byte[] buf, int from, int end) {
        for (int i = from; i <= end - 3; i++) {
            if (buf[i] == 0 && buf[i + 1] == 0) {
                if (buf[i + 2] == 1) {
                    return i;
                }
                if (i <= end - 4 && buf[i + 2] == 0 && buf[i + 3] == 1) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static byte[] normalizeAnnexB(byte[] buf, int scPos, int scLen, int nalEnd) {
        int payloadLen = nalEnd - (scPos + scLen);
        byte[] out = new byte[4 + payloadLen];
        out[0] = 0;
        out[1] = 0;
        out[2] = 0;
        out[3] = 1;
        System.arraycopy(buf, scPos + scLen, out, 4, payloadLen);
        return out;
    }

    /** Minimal SPS width/height parser (Baseline/Main/High) with 1280x720 fallback. */
    private static int[] parseSpsDimensions(byte[] buf, int start, int end) {
        try {
            byte[] rbsp = new byte[end - start];
            int rLen = 0;
            int zeros = 0;
            for (int i = start + 1; i < end; i++) {
                int b = buf[i] & 0xFF;
                if (zeros == 2 && b == 0x03) {
                    zeros = 0;
                    continue;
                }
                rbsp[rLen++] = (byte) b;
                zeros = (b == 0) ? (zeros + 1) : 0;
            }
            BitReader br = new BitReader(rbsp, rLen);
            int profileIdc = br.readBits(8);
            br.readBits(8);
            br.readBits(8);
            br.readUe();

            int chromaFormatIdc = 1;
            if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244
                    || profileIdc == 44 || profileIdc == 83 || profileIdc == 86
                    || profileIdc == 118 || profileIdc == 128 || profileIdc == 138
                    || profileIdc == 139 || profileIdc == 134) {
                chromaFormatIdc = br.readUe();
                if (chromaFormatIdc == 3) br.readBits(1);
                br.readUe();
                br.readUe();
                br.readBits(1);
                if (br.readBits(1) != 0) {
                    int count = (chromaFormatIdc != 3) ? 8 : 12;
                    for (int i = 0; i < count; i++) {
                        if (br.readBits(1) != 0) {
                            skipScalingList(br, i < 6 ? 16 : 64);
                        }
                    }
                }
            }

            br.readUe();
            int pocType = br.readUe();
            if (pocType == 0) {
                br.readUe();
            } else if (pocType == 1) {
                br.readBits(1);
                br.readSe();
                br.readSe();
                int n = br.readUe();
                for (int i = 0; i < n; i++) br.readSe();
            }
            br.readUe();
            br.readBits(1);
            int picWidthInMbsMinus1 = br.readUe();
            int picHeightInMapUnitsMinus1 = br.readUe();
            int frameMbsOnly = br.readBits(1);
            if (frameMbsOnly == 0) br.readBits(1);
            br.readBits(1);

            int cropLeft = 0, cropRight = 0, cropTop = 0, cropBottom = 0;
            if (br.readBits(1) != 0) {
                cropLeft = br.readUe();
                cropRight = br.readUe();
                cropTop = br.readUe();
                cropBottom = br.readUe();
            }

            int subW = (chromaFormatIdc == 1 || chromaFormatIdc == 2) ? 2 : 1;
            int subH = (chromaFormatIdc == 1) ? 2 : 1;
            int w = (picWidthInMbsMinus1 + 1) * 16 - (cropLeft + cropRight) * subW;
            int h = (2 - frameMbsOnly) * (picHeightInMapUnitsMinus1 + 1) * 16 - (cropTop + cropBottom) * subH * (2 - frameMbsOnly);
            if (w >= 64 && w <= 4096 && h >= 64 && h <= 2160) {
                return new int[]{w, h};
            }
        } catch (Exception ignored) {
        }
        return new int[]{1280, 720};
    }

    private static void skipScalingList(BitReader br, int size) {
        int lastScale = 8, nextScale = 8;
        for (int j = 0; j < size; j++) {
            if (nextScale != 0) {
                int delta = br.readSe();
                nextScale = (lastScale + delta + 256) % 256;
            }
            lastScale = (nextScale == 0) ? lastScale : nextScale;
        }
    }

    private static final class BitReader {
        private final byte[] data;
        private final int totalBits;
        private int bitPos = 0;

        BitReader(byte[] data, int len) {
            this.data = data;
            this.totalBits = len * 8;
        }

        int readBits(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                if (bitPos >= totalBits) return v;
                int b = (data[bitPos >> 3] >> (7 - (bitPos & 7))) & 1;
                v = (v << 1) | b;
                bitPos++;
            }
            return v;
        }

        int readUe() {
            int zeros = 0;
            while (bitPos < totalBits && readBits(1) == 0) {
                zeros++;
                if (zeros > 31) return 0;
            }
            return ((1 << zeros) - 1) + readBits(zeros);
        }

        int readSe() {
            int u = readUe();
            int sign = ((u & 1) == 0) ? -1 : 1;
            return sign * ((u + 1) >> 1);
        }
    }
}
