package com.jac.cast;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Low-latency raw ADTS AAC-LC TCP push receiver for KitKat (API 19).
 * - Opens a ServerSocket on port 49154 (SO_RCVBUF=32KB, TCP_NODELAY=true, single active client).
 * - Parses ADTS frames (0xFFF sync), builds 2-byte AudioSpecificConfig (csd-0), and decodes via
 *   MediaCodec ("audio/mp4a-latm") using API 19 getInputBuffers()/getOutputBuffers().
 * - Writes decoded 16-bit PCM directly to AudioTrack (STREAM_MUSIC, MODE_STREAM).
 */
public class AudioStreamPlayer {
    private static final String TAG = "JAC_AUDIO";
    public static final int DEFAULT_PORT = 49154;
    private static final int TCP_BUF_BYTES = 32768;
    private static final int STREAM_BUF_BYTES = 64 * 1024;
    private static final int READ_TIMEOUT_MS = 15000;

    private static final int[] SAMPLE_RATES = {
            96000, 88200, 64000, 48000, 44100, 32000, 24000,
            22050, 16000, 12000, 11025, 8000, 7350
    };

    public interface Listener {
        void onListening(int port);
        void onConnected();
        void onError(String message);
        void onStopped();
    }

    private final AtomicInteger session = new AtomicInteger(0);
    private final AtomicInteger clientGen = new AtomicInteger(0);
    private final Object mediaLock = new Object();

    private volatile boolean listening = false;
    private volatile boolean running = false;
    private volatile ServerSocket activeServer;
    private volatile Socket activeClient;
    private volatile Thread acceptThread;
    private volatile Thread decodeThread;
    private volatile MediaCodec activeCodec;
    private volatile AudioTrack activeTrack;

    public boolean isListening() {
        return listening;
    }

    public boolean isRunning() {
        return running;
    }

    public void start(final int port, final Listener listener) {
        final int id = session.incrementAndGet();
        stopInternal(false);
        running = true;
        listening = false;

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runServer(id, port, listener);
            }
        }, "JAC-AUDIO-Accept");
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
        listening = false;
        closeActiveClient();
        closeActiveServer();

        if (joinThreads) {
            Thread dt = decodeThread;
            if (dt != null && dt != Thread.currentThread()) {
                try { dt.join(1500); } catch (InterruptedException ignored) {}
            }
            Thread at = acceptThread;
            if (at != null && at != Thread.currentThread()) {
                try { at.join(500); } catch (InterruptedException ignored) {}
            }
            releaseMedia();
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

    private void releaseMedia() {
        synchronized (mediaLock) {
            AudioTrack tr = activeTrack;
            activeTrack = null;
            if (tr != null) {
                try { tr.pause(); } catch (Exception ignored) {}
                try { tr.flush(); } catch (Exception ignored) {}
                try { tr.stop(); } catch (Exception ignored) {}
                try { tr.release(); } catch (Exception ignored) {}
            }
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

    private void runServer(int id, int port, Listener listener) {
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
            Log.i(TAG, "TCP audio server listening on :" + port + " (rcvbuf=" + TCP_BUF_BYTES + ")");
            if (listener != null) listener.onListening(port);

            while (alive(id)) {
                final Socket client;
                try {
                    client = ss.accept();
                } catch (IOException e) {
                    if (!alive(id)) break;
                    Log.w(TAG, "Audio accept error: " + e.getMessage());
                    break;
                }

                if (!alive(id)) {
                    try { client.close(); } catch (Exception ignored) {}
                    break;
                }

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
                Log.i(TAG, "Audio client connected from " + client.getRemoteSocketAddress());

                Thread dt = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        runDecode(id, cId, client, listener);
                    }
                }, "JAC-AUDIO-Decode");
                decodeThread = dt;
                dt.start();
            }
        } catch (Exception e) {
            if (alive(id)) {
                Log.e(TAG, "Audio server bind/accept failed: " + e.getMessage());
                if (listener != null) listener.onError("Audio server error: " + e.getMessage());
            }
        } finally {
            listening = false;
            closeActiveServer();
        }
    }

    private void runDecode(int sessId, int cId, Socket client, Listener listener) {
        byte[] buf = new byte[STREAM_BUF_BYTES];
        byte[] pcmBuf = new byte[8192];
        int len = 0;

        MediaCodec codec = null;
        AudioTrack track = null;
        ByteBuffer[] inBuffers = null;
        ByteBuffer[] outBuffers = null;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        int cfgSampleRate = 0;
        int cfgChannels = 0;
        long startUs = System.nanoTime() / 1000L;
        long inFrames = 0L;
        long outFrames = 0L;
        long writtenBytes = 0L;
        int pcmPeak = 0;
        long statsStartMs = System.currentTimeMillis();
        long lastStatsMs = statsStartMs;
        String err = null;

        try {
            InputStream in = client.getInputStream();

            while (alive(sessId) && clientGen.get() == cId) {
                if (len >= buf.length) {
                    Log.w(TAG, "Audio buffer full without valid ADTS sync, resetting");
                    len = 0;
                }
                int n = in.read(buf, len, buf.length - len);
                if (n < 0) {
                    break;
                }
                if (n == 0) continue;
                len += n;

                int pos = 0;
                while (alive(sessId) && clientGen.get() == cId && pos + 7 <= len) {
                    int b0 = buf[pos] & 0xFF;
                    int b1 = buf[pos + 1] & 0xFF;
                    if (b0 != 0xFF || (b1 & 0xF6) != 0xF0) {
                        pos++;
                        continue;
                    }

                    int hdrLen = ((b1 & 0x01) == 1) ? 7 : 9;
                    int b2 = buf[pos + 2] & 0xFF;
                    int b3 = buf[pos + 3] & 0xFF;
                    int b4 = buf[pos + 4] & 0xFF;
                    int b5 = buf[pos + 5] & 0xFF;

                    int adtsProfile = (b2 >> 6) & 0x03;
                    int freqIdx = (b2 >> 2) & 0x0F;
                    int chanCfg = ((b2 & 0x01) << 2) | ((b3 >> 6) & 0x03);
                    int frameLen = ((b3 & 0x03) << 11) | (b4 << 3) | ((b5 >> 5) & 0x07);

                    if (freqIdx >= SAMPLE_RATES.length || chanCfg == 0 || chanCfg > 6
                            || frameLen < hdrLen || frameLen > 8192) {
                        pos++;
                        continue;
                    }

                    if (pos + frameLen > len) {
                        break; // wait for rest of ADTS frame
                    }

                    int sampleRate = SAMPLE_RATES[freqIdx];
                    int channels = (chanCfg == 1) ? 1 : 2;
                    int payloadLen = frameLen - hdrLen;

                    if (codec == null || sampleRate != cfgSampleRate || channels != cfgChannels) {
                        releaseMedia();
                        codec = null;
                        track = null;

                        int aot = adtsProfile + 1;
                        byte c0 = (byte) ((aot << 3) | ((freqIdx >> 1) & 0x07));
                        byte c1 = (byte) (((freqIdx & 0x01) << 7) | ((chanCfg & 0x0F) << 3));

                        MediaFormat fmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
                        fmt.setInteger(MediaFormat.KEY_IS_ADTS, 0);
                        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[]{c0, c1}));

                        codec = MediaCodec.createDecoderByType("audio/mp4a-latm");
                        codec.configure(fmt, null, null, 0);
                        codec.start();
                        inBuffers = codec.getInputBuffers();
                        outBuffers = codec.getOutputBuffers();

                        track = createAudioTrack(sampleRate, channels);
                        track.play();

                        synchronized (mediaLock) {
                            activeCodec = codec;
                            activeTrack = track;
                        }
                        cfgSampleRate = sampleRate;
                        cfgChannels = channels;
                        statsStartMs = System.currentTimeMillis();
                        lastStatsMs = statsStartMs;

                        Log.i(TAG, String.format(Locale.US,
                                "AAC-LC MediaCodec + AudioTrack started (%d Hz, %d ch, asc=%02X%02X)",
                                sampleRate, channels, c0 & 0xFF, c1 & 0xFF));
                        if (listener != null) listener.onConnected();
                    }

                    if (payloadLen > 0) {
                        int inIdx = codec.dequeueInputBuffer(10000L);
                        if (inIdx < 0) {
                            DrainResult pre = drainAudioFull(codec, outBuffers, track, info, pcmBuf, 5000L);
                            outBuffers = pre.outBuffers;
                            outFrames += pre.outFrames;
                            writtenBytes += pre.writtenBytes;
                            if (pre.pcmPeak > pcmPeak) pcmPeak = pre.pcmPeak;
                            if (pre.recreatedTrack != null) {
                                track = pre.recreatedTrack;
                            }
                            inIdx = codec.dequeueInputBuffer(10000L);
                        }
                        if (inIdx >= 0) {
                            ByteBuffer dst = inBuffers[inIdx];
                            dst.clear();
                            if (payloadLen <= dst.capacity()) {
                                dst.put(buf, pos + hdrLen, payloadLen);
                                long ptsUs = (System.nanoTime() / 1000L) - startUs;
                                codec.queueInputBuffer(inIdx, 0, payloadLen, ptsUs, 0);
                                inFrames++;
                            }
                        }
                        DrainResult dr = drainAudioFull(codec, outBuffers, track, info, pcmBuf, 0L);
                        outBuffers = dr.outBuffers;
                        outFrames += dr.outFrames;
                        writtenBytes += dr.writtenBytes;
                        if (dr.pcmPeak > pcmPeak) pcmPeak = dr.pcmPeak;
                        if (dr.recreatedTrack != null) {
                            track = dr.recreatedTrack;
                        }
                    }

                    pos += frameLen;

                    long now = System.currentTimeMillis();
                    if (now - lastStatsMs >= 2000L) {
                        double elapsed = Math.max(0.001, (now - statsStartMs) / 1000.0);
                        Log.i(TAG, String.format(Locale.US,
                                "Stats: in=%d out=%d pcmBytes=%d peak=%d elapsed=%.1fs",
                                inFrames, outFrames, writtenBytes, pcmPeak, elapsed));
                        lastStatsMs = now;
                    }
                }

                if (pos > 0) {
                    int rem = len - pos;
                    if (rem > 0) {
                        System.arraycopy(buf, pos, buf, 0, rem);
                    }
                    len = rem;
                }
            }
        } catch (Exception e) {
            if (alive(sessId) && clientGen.get() == cId) {
                err = "Audio stream error: " + e.getMessage();
                Log.e(TAG, err);
            }
        } finally {
            releaseMedia();
            double totalSec = Math.max(0.001, (System.currentTimeMillis() - statsStartMs) / 1000.0);
            Log.i(TAG, String.format(Locale.US,
                    "Audio ended: in=%d out=%d pcmBytes=%d peak=%d elapsed=%.2fs",
                    inFrames, outFrames, writtenBytes, pcmPeak, totalSec));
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

    private AudioTrack createAudioTrack(int sampleRate, int channels) {
        int channelMask = (channels == 1) ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(Math.max(minBuf * 2, 0), 16384);
        AudioTrack tr = new AudioTrack(
                AudioManager.STREAM_MUSIC,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
                AudioTrack.MODE_STREAM);
        tr.setStereoVolume(1.0f, 1.0f);
        return tr;
    }

    private static final class DrainResult {
        ByteBuffer[] outBuffers;
        long outFrames;
        long writtenBytes;
        int pcmPeak;
        AudioTrack recreatedTrack;
    }

    private ByteBuffer[] drainAudio(MediaCodec codec, ByteBuffer[] outBuffers, AudioTrack track,
                                    MediaCodec.BufferInfo info, byte[] pcmBuf, long firstTimeoutUs) {
        return drainAudioFull(codec, outBuffers, track, info, pcmBuf, firstTimeoutUs).outBuffers;
    }

    private DrainResult drainAudioFull(MediaCodec codec, ByteBuffer[] outBuffers, AudioTrack track,
                                       MediaCodec.BufferInfo info, byte[] pcmBuf, long firstTimeoutUs) {
        DrainResult res = new DrainResult();
        res.outBuffers = outBuffers;
        long timeout = firstTimeoutUs;
        AudioTrack active = track;

        while (running) {
            int outIdx = codec.dequeueOutputBuffer(info, timeout);
            timeout = 0L;
            if (outIdx >= 0) {
                if (info.size > 0 && active != null) {
                    ByteBuffer outBuf = res.outBuffers[outIdx];
                    outBuf.position(info.offset);
                    outBuf.limit(info.offset + info.size);
                    int remaining = info.size;
                    while (remaining > 0) {
                        int chunk = Math.min(remaining, pcmBuf.length);
                        outBuf.get(pcmBuf, 0, chunk);
                        for (int i = 0; i + 1 < chunk; i += 2) {
                            int s = (short) ((pcmBuf[i] & 0xFF) | (pcmBuf[i + 1] << 8));
                            int a = (s < 0) ? -s : s;
                            if (a > res.pcmPeak) res.pcmPeak = a;
                        }
                        int w = active.write(pcmBuf, 0, chunk);
                        if (w > 0) res.writtenBytes += w;
                        remaining -= chunk;
                    }
                    res.outFrames++;
                }
                codec.releaseOutputBuffer(outIdx, false);
            } else if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                res.outBuffers = codec.getOutputBuffers();
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat ofmt = codec.getOutputFormat();
                Log.i(TAG, "INFO_OUTPUT_FORMAT_CHANGED: " + ofmt);
                try {
                    int sr = ofmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? ofmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 0;
                    int ch = ofmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? ofmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 0;
                    if (sr > 0 && ch > 0 && (active == null || active.getSampleRate() != sr || active.getChannelCount() != ch)) {
                        AudioTrack next = createAudioTrack(sr, ch);
                        next.play();
                        synchronized (mediaLock) {
                            AudioTrack old = activeTrack;
                            activeTrack = next;
                            if (old != null) {
                                try { old.stop(); } catch (Exception ignored) {}
                                try { old.release(); } catch (Exception ignored) {}
                            }
                        }
                        active = next;
                        res.recreatedTrack = next;
                    }
                } catch (Exception ignored) {
                }
            } else {
                break;
            }
        }
        return res;
    }
}
