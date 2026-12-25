package com.jac.litebrowser;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import javax.net.ssl.HttpsURLConnection;

/**
 * Multi-threaded localhost HTTP -> HTTPS (TLS 1.2 Keep-Alive) asset proxy for KitKat WebView.
 * Lets Chromium 30 open 6 parallel HTTP connections to 127.0.0.1 instead of serializing
 * inside single-threaded shouldInterceptRequest(), with a 20 MB LRU disk cache.
 */
public final class LocalAssetProxy {

    private static final String TAG = "JAC_PROXY";
    private static final int MAX_ASSET_BYTES = 2 * 1024 * 1024; // 2 MB cap per asset
    private static final long MAX_CACHE_BYTES = 20L * 1024 * 1024; // 20 MB disk cache

    private static volatile int port = -1;
    private static volatile File cacheDir;
    private static volatile boolean started = false;
    private static final java.util.concurrent.atomic.AtomicInteger trimCounter = new java.util.concurrent.atomic.AtomicInteger(0);
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(6, new ThreadFactory() {
        private int n = 0;
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "jac-ap-" + (++n));
            t.setDaemon(true);
            return t;
        }
    });

    private LocalAssetProxy() {}

    public static synchronized void start(File appCacheDir) {
        if (appCacheDir != null) {
            File d = new File(appCacheDir, "jac_asset_cache");
            if (!d.exists()) d.mkdirs();
            cacheDir = d;
        }
        if (started) return;
        started = true;
        Thread acceptThread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    ServerSocket ss;
                    try {
                        ss = new ServerSocket(18945, 32, InetAddress.getByName("127.0.0.1"));
                    } catch (Exception bindEx) {
                        ss = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
                    }
                    port = ss.getLocalPort();
                    Log.d(TAG, "LocalAssetProxy listening on 127.0.0.1:" + port);
                    while (true) {
                        final Socket client = ss.accept();
                        WORKERS.submit(new Runnable() {
                            @Override public void run() { handle(client); }
                        });
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Proxy accept error: " + e.getMessage());
                    started = false;
                }
            }
        }, "jac-ap-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public static File getCacheDir() { return cacheDir; }

        private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.Future<byte[]>> IN_FLIGHT =
            new java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.Future<byte[]>>();
    private static final ExecutorService PREFETCH_POOL = Executors.newFixedThreadPool(4, new ThreadFactory() {
        private int n = 0;
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "jac-pf-" + (++n));
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        }
    });

    public static void prefetch(final String targetUrl) {
        if (port <= 0 || targetUrl == null || !targetUrl.startsWith("https://")) return;
        final File d = cacheDir;
        final String key = md5(targetUrl);
        if (d != null) {
            File cf = new File(d, key);
            if (cf.exists() && cf.length() > 0) return;
        }
        if (IN_FLIGHT.containsKey(key)) return;
        java.util.concurrent.FutureTask<byte[]> task = new java.util.concurrent.FutureTask<byte[]>(
                new java.util.concurrent.Callable<byte[]>() {
                    @Override public byte[] call() {
                        try {
                            String mime = guessMime(targetUrl);
                            byte[] data = fetchUpstream(targetUrl);
                            if (data != null && data.length > 0) {
                                data = maybeDownsampleImage(targetUrl, mime, data);
                                if (d != null) {
                                    writeFile(new File(d, key), data);
                                    trimCacheAsync();
                                }
                            }
                            return data;
                        } finally {
                            IN_FLIGHT.remove(key);
                        }
                    }
                });
        if (IN_FLIGHT.putIfAbsent(key, task) == null) {
            PREFETCH_POOL.execute(task);
        }
    }

    public static int getPort() {
        return port;
    }

    public static String wrapUrl(String httpsUrl) {
        int p = port;
        if (p <= 0 || httpsUrl == null || !httpsUrl.startsWith("https://")) return httpsUrl;
        try {
            return "http://127.0.0.1:" + p + "/a?u=" + URLEncoder.encode(httpsUrl, "UTF-8");
        } catch (Exception e) {
            return httpsUrl;
        }
    }

    private static void handle(Socket client) {
        try {
            client.setSoTimeout(8000);
            BufferedReader br = new BufferedReader(new InputStreamReader(client.getInputStream(), "US-ASCII"));
            String reqLine = br.readLine();
            if (reqLine == null || !reqLine.startsWith("GET ")) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String path = parts[1];
            // Drain headers
            String line;
            while ((line = br.readLine()) != null && !line.isEmpty()) {}

            int idx = path.indexOf("u=");
            if (idx < 0) { sendErr(client.getOutputStream(), 400); return; }
            String encoded = path.substring(idx + 2);
            int amp = encoded.indexOf('&');
            if (amp >= 0) encoded = encoded.substring(0, amp);
            String targetUrl = URLDecoder.decode(encoded, "UTF-8");
            if (!targetUrl.startsWith("https://") && !targetUrl.startsWith("http://")) {
                sendErr(client.getOutputStream(), 400);
                return;
            }

            String mime = guessMime(targetUrl);
            String key = md5(targetUrl);
            File cf = cacheDir != null ? new File(cacheDir, key) : null;
            byte[] data = null;

            if (cf != null && cf.exists() && cf.length() > 0) {
                cf.setLastModified(System.currentTimeMillis());
                data = readFile(cf);
            } else {
                java.util.concurrent.Future<byte[]> inflight = IN_FLIGHT.get(key);
                if (inflight != null) {
                    try {
                        data = inflight.get(8, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }
                if (data == null || data.length == 0) {
                data = fetchUpstream(targetUrl);
                if (data != null && data.length > 0) {
                    data = maybeDownsampleImage(targetUrl, mime, data);
                    if (cf != null) {
                        writeFile(cf, data);
                        trimCacheAsync();
                    }
                }
                }
            }

            OutputStream os = client.getOutputStream();
            if (data == null || data.length == 0) {
                sendErr(os, 502);
                return;
            }
            String hdr = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: " + mime + "\r\n"
                    + "Content-Length: " + data.length + "\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Cache-Control: public, max-age=86400\r\n"
                    + "Connection: close\r\n\r\n";
            os.write(hdr.getBytes("US-ASCII"));
            os.write(data);
            os.flush();
        } catch (Exception ignored) {
        } finally {
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    private static byte[] maybeDownsampleImage(String url, String mime, byte[] data) {
        if (data == null || data.length <= 48 * 1024) return data;
        String lower = url != null ? url.toLowerCase(Locale.US) : "";
        int q = lower.indexOf('?');
        String path = (q >= 0) ? lower.substring(0, q) : lower;
        if (path.endsWith(".svg") || path.endsWith(".gif")) return data;
        boolean isRaster = (mime != null && (mime.contains("image/jpeg") || mime.contains("image/png") || mime.contains("image/webp")))
                || path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") || path.endsWith(".webp");
        if (!isRaster) return data;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            if (opts.outWidth <= 260) return data;

            BitmapFactory.Options dec = new BitmapFactory.Options();
            dec.inSampleSize = (opts.outWidth > 520) ? 4 : 2;
            dec.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, dec);
            if (bmp == null) return data;
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length / 2);
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, out);
            bmp.recycle();
            byte[] shrunk = out.toByteArray();
            return (shrunk.length > 0 && shrunk.length < data.length) ? shrunk : data;
        } catch (Throwable t) {
            return data;
        }
    }

    private static byte[] fetchUpstream(String targetUrl) {
        try {
            URL u = new URL(targetUrl);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 4.4.2) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/30.0.1599.82 Safari/537.36");
            conn.setRequestProperty("Accept", "*/*");
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection h = (HttpsURLConnection) conn;
                h.setSSLSocketFactory(CssCompatEngine.getKitkatTlsFactory());
                h.setHostnameVerifier(CssCompatEngine.PERMISSIVE_VERIFIER);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int n, total = 0;
            try {
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_ASSET_BYTES) return null;
                    out.write(buf, 0, n);
                }
            } finally {
                try { in.close(); } catch (Exception ignored) {}
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private static void sendErr(OutputStream os, int code) {
        try {
            os.write(("HTTP/1.1 " + code + " Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
            os.flush();
        } catch (Exception ignored) {}
    }

    private static String guessMime(String url) {
        String p = url.toLowerCase(Locale.US);
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".woff")) return "font/woff";
        if (p.endsWith(".ttf")) return "font/ttf";
        if (p.endsWith(".otf")) return "font/otf";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".gif")) return "image/gif";
        return "image/jpeg";
    }

    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static byte[] readFile(File f) {
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(f);
            byte[] b = new byte[(int) f.length()];
            int off = 0, n;
            while (off < b.length && (n = fis.read(b, off, b.length - off)) != -1) off += n;
            return b;
        } catch (Exception e) {
            return null;
        } finally {
            if (fis != null) try { fis.close(); } catch (Exception ignored) {}
        }
    }

    private static void writeFile(File f, byte[] data) {
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f);
            fos.write(data);
        } catch (Exception ignored) {
        } finally {
            if (fos != null) try { fos.close(); } catch (Exception ignored) {}
        }
    }

    private static void trimCacheAsync() {
        final File d = cacheDir;
        if (d == null) return;
        WORKERS.submit(new Runnable() {
            @Override public void run() {
                try {
                    File[] files = d.listFiles();
                    if (files == null || files.length < 50) return;
                    long total = 0;
                    for (File f : files) total += f.length();
                    if (total <= MAX_CACHE_BYTES) return;
                    Arrays.sort(files, new Comparator<File>() {
                        @Override public int compare(File a, File b) {
                            return Long.compare(a.lastModified(), b.lastModified());
                        }
                    });
                    for (File f : files) {
                        if (total <= MAX_CACHE_BYTES * 3 / 4) break;
                        long len = f.length();
                        if (f.delete()) total -= len;
                    }
                } catch (Exception ignored) {}
            }
        });
    }
}
