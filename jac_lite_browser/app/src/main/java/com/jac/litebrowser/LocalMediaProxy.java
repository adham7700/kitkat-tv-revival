package com.jac.litebrowser;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;

/**
 * Lightweight localhost-only (127.0.0.1) HTTP/1.1 proxy that fetches HTTPS/HTTP media
 * over Java TLS 1.2 (Tls12SocketFactory), rewrites HLS playlists, and streams binary
 * media incrementally with a fixed 16 KB buffer.
 */
public final class LocalMediaProxy {

    public interface ErrorCallback {
        void onUnsupportedFormat(String message);
    }

    public interface QualityCallback {
        void onQualitiesDetected(java.util.List<FetchVSniffer.QualityVariant> variants);
    }

    private static final String TAG = "JAC_PROXY";
    private static final int BUFFER_SIZE = 16384;
    private static final int MAX_PLAYLIST_BYTES = 512 * 1024;
    private static final int MAX_HEADER_BYTES = 16384;
    private static final int MAX_REDIRECTS = 5;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 4.4.2) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/30.0.1599.82 Safari/537.36";

    private static final class SessionHeaders {
        final String initialTargetUrl;
        final String userAgent;
        final String referer;
        final String cookie;
        final java.util.ArrayList<String> indexedUrls = new java.util.ArrayList<String>(256);
        final ConcurrentHashMap<Integer, byte[]> segCache = new ConcurrentHashMap<Integer, byte[]>();

        SessionHeaders(String initialTargetUrl, String userAgent, String referer, String cookie) {
            this.initialTargetUrl = initialTargetUrl;
            this.userAgent = (userAgent != null && !userAgent.trim().isEmpty()) ? userAgent.trim() : DEFAULT_UA;
            this.referer = (referer != null && !referer.trim().isEmpty()) ? referer.trim() : null;
            this.cookie = (cookie != null && !cookie.trim().isEmpty()) ? cookie.trim() : null;
        }

        synchronized int addUrl(String u) {
            int idx = indexedUrls.size();
            indexedUrls.add(u);
            return idx;
        }

        synchronized String getUrl(int idx) {
            if (idx < 0 || idx >= indexedUrls.size()) return null;
            return indexedUrls.get(idx);
        }
    }

    private final ConcurrentHashMap<String, SessionHeaders> sessions =
            new ConcurrentHashMap<String, SessionHeaders>();
    private final Set<String> httpFallbackHosts =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

        private static final int GV_CHUNK_SIZE = 524288;
    private static final int GV_WINDOW = 3;
    private final ExecutorService chunkExecutor = Executors.newFixedThreadPool(3, new ThreadFactory() {
        private final AtomicInteger c = new AtomicInteger(1);
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "JAC-GVChunk-" + c.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    private final ExecutorService executor = Executors.newFixedThreadPool(8, new ThreadFactory() {
        private final AtomicInteger count = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "JAC-Proxy-" + count.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private int port = -1;
    private volatile ErrorCallback errorCallback;
    private volatile QualityCallback qualityCallback;

    public void setErrorCallback(ErrorCallback cb) {
        this.errorCallback = cb;
    }

    public void setQualityCallback(QualityCallback cb) {
        this.qualityCallback = cb;
    }

    public synchronized int start() throws IOException {
        if (running && port > 0) return port;
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        serverSocket = new ServerSocket(0, 16, loopback);
        port = serverSocket.getLocalPort();
        running = true;

        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "JAC-Proxy-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.d(TAG, "Started on 127.0.0.1:" + port);
        return port;
    }

    public String registerSession(String targetUrl, String userAgent, String referer, String cookie) {
        if (!running || port <= 0) {
            throw new IllegalStateException("LocalMediaProxy not started");
        }
        String token = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        sessions.put(token, new SessionHeaders(targetUrl, userAgent, referer, cookie));

        boolean isM3u8 = looksLikePlaylistUrl(targetUrl);
        String route = isM3u8 ? "playlist.m3u8" : "media.mp4";
        return "http://127.0.0.1:" + port + "/proxy/" + token + "/" + route;
    }

    public synchronized void stop() {
        running = false;
        sessions.clear();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        executor.shutdownNow();
        chunkExecutor.shutdownNow();
        Log.d(TAG, "Stopped");
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket client = serverSocket.accept();
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleClient(client);
                    }
                });
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "Accept error: " + e.getMessage());
                }
                break;
            } catch (Exception e) {
                if (running) {
                    Log.w(TAG, "Accept dispatch error: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(Socket client) {
        long reqStartMs = android.os.SystemClock.elapsedRealtime();
        String dbgMethod = "?";
        String dbgKind = "?";
        String dbgTarget = "?";
        InputStream clientIn = null;
        OutputStream clientOut = null;
        HttpURLConnection conn = null;
        InputStream upstreamIn = null;
        boolean reachedEof = false;

        try {
            client.setSoTimeout(READ_TIMEOUT_MS);
            clientIn = new BufferedInputStream(client.getInputStream(), 4096);
            clientOut = client.getOutputStream();

            String requestBlock = readHttpHeaders(clientIn);
            if (requestBlock == null || requestBlock.isEmpty()) return;

            String[] headerLines = requestBlock.split("\r\n");
            String[] reqParts = headerLines[0].split(" ");
            if (reqParts.length < 2) {
                sendSimpleError(clientOut, 400, "Bad Request");
                return;
            }

            String method = reqParts[0].toUpperCase(Locale.US);
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                sendSimpleError(clientOut, 405, "Method Not Allowed");
                return;
            }

            String requestTarget = reqParts[1];
            ParsedRoute route = parseRoute(requestTarget);
            if (route == null) {
                sendSimpleError(clientOut, 404, "Not Found");
                return;
            }

            SessionHeaders hdrs = sessions.get(route.token);
            if (hdrs == null) {
                sendSimpleError(clientOut, 403, "Invalid Session");
                return;
            }

            String targetUrl;
            if (route.urlIndex >= 0) {
                targetUrl = hdrs.getUrl(route.urlIndex);
            } else {
                targetUrl = (route.targetUrl != null) ? route.targetUrl : hdrs.initialTargetUrl;
            }
            if (targetUrl == null || (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://"))) {
                sendSimpleError(clientOut, 404, "Not Found");
                return;
            }

            String rangeHeader = null;
            for (int i = 1; i < headerLines.length; i++) {
                String line = headerLines[i];
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    if ("range".equals(name)) {
                        rangeHeader = line.substring(colon + 1).trim();
                    }
                }
            }

            dbgMethod = method;
            dbgKind = route.kind;
            dbgTarget = targetUrl;
            boolean requestExpectsPlaylist = "playlist.m3u8".equals(route.kind)
                    || looksLikePlaylistUrl(targetUrl);
            if (!requestExpectsPlaylist && targetUrl != null && targetUrl.contains("googlevideo.com/videoplayback")) {
                streamGoogleVideoParallel(targetUrl, method, hdrs, rangeHeader, clientOut, reqStartMs);
                return;
            }
            String forwardRange = rangeHeader;

            if (!requestExpectsPlaylist && route.urlIndex >= 0 && rangeHeader == null) {
                byte[] cachedSeg = hdrs.segCache.get(route.urlIndex);
                if (cachedSeg != null) {
                    String mime = inferMediaMime(targetUrl);
                    String resp = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: " + mime + "\r\n"
                            + "Content-Length: " + cachedSeg.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    clientOut.write(resp.getBytes("US-ASCII"));
                    if ("GET".equals(method)) {
                        clientOut.write(cachedSeg);
                    }
                    clientOut.flush();
                    long totalMs = android.os.SystemClock.elapsedRealtime() - reqStartMs;
                    Log.d(TAG, "REQ_CACHE_HIT " + method + " idx=" + route.urlIndex + " total=" + totalMs
                            + "ms bytes=" + cachedSeg.length + " url=" + shortUrl(targetUrl));
                    return;
                }
            }

            long tOpen0 = android.os.SystemClock.elapsedRealtime();
            UpstreamResult res = openWithRedirects(targetUrl, method, hdrs, forwardRange);
            long openMs = android.os.SystemClock.elapsedRealtime() - tOpen0;
            conn = res.conn;
            int status = res.status;
            String contentType = conn.getContentType();
            boolean isPlaylist = requestExpectsPlaylist || isMpegUrlContentType(contentType);

            if (isPlaylist) {
                if (status >= 400) {
                    Log.w(TAG, "Upstream playlist HTTP " + status + " url=" + res.finalUrl);
                    sendSimpleError(clientOut, status, "Upstream Error");
                    return;
                }
                if ("HEAD".equals(method)) {
                    String headResp = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/vnd.apple.mpegurl\r\n"
                            + "Connection: close\r\n\r\n";
                    clientOut.write(headResp.getBytes("US-ASCII"));
                    clientOut.flush();
                    return;
                }
                upstreamIn = conn.getInputStream();
                byte[] rawPlaylist = readBounded(upstreamIn, MAX_PLAYLIST_BYTES);
                if (rawPlaylist == null) {
                    sendSimpleError(clientOut, 502, "Playlist Exceeds 512KB Limit");
                    return;
                }
                reachedEof = true;
                String playlistText = new String(rawPlaylist, "UTF-8");
                if (playlistText.contains("#EXT-X-STREAM-INF")) {
                    java.util.List<FetchVSniffer.QualityVariant> variants =
                            FetchVSniffer.parseHlsQualities(playlistText, res.finalUrl);
                    QualityCallback qcb = qualityCallback;
                    if (variants.size() > 1 && qcb != null) {
                        qcb.onQualitiesDetected(variants);
                    }
                }
                String rewritten;
                final int[] prefetchIds = new int[]{-1, -1, -1};
                final int[] prefetchCount = new int[]{0};
                try {
                    final SessionHeaders sessionRef = hdrs;
                    rewritten = HlsRewriter.rewrite(
                            playlistText, res.finalUrl, "http://127.0.0.1:" + port, route.token,
                            new HlsRewriter.UrlShortener() {
                                @Override
                                public String shorten(String u, boolean asPlaylist) {
                                    int idx = sessionRef.addUrl(u);
                                    if (!asPlaylist && prefetchCount[0] < 3) {
                                        prefetchIds[prefetchCount[0]++] = idx;
                                    }
                                    return asPlaylist ? ("p" + idx + ".m3u8") : ("s" + idx + ".ts");
                                }
                            });
                } catch (HlsRewriter.UnsupportedStreamException use) {
                    Log.w(TAG, "Unsupported HLS stream: " + use.getMessage());
                    ErrorCallback cb = errorCallback;
                    if (cb != null) cb.onUnsupportedFormat(use.getMessage());
                    sendSimpleError(clientOut, 415, "Unsupported Media Type");
                    return;
                }

                byte[] outBytes = rewritten.getBytes("UTF-8");
                StringBuilder resp = new StringBuilder();
                resp.append("HTTP/1.1 200 OK\r\n");
                resp.append("Content-Type: application/vnd.apple.mpegurl\r\n");
                resp.append("Content-Length: ").append(outBytes.length).append("\r\n");
                resp.append("Connection: close\r\n\r\n");
                clientOut.write(resp.toString().getBytes("US-ASCII"));
                if ("GET".equals(method)) {
                    clientOut.write(outBytes);
                }
                clientOut.flush();
                long totalMs = android.os.SystemClock.elapsedRealtime() - reqStartMs;
                Log.d(TAG, "REQ_PL " + method + " " + status + " open=" + openMs + "ms total=" + totalMs
                        + "ms raw=" + rawPlaylist.length + "B out=" + outBytes.length + "B url=" + shortUrl(res.finalUrl));
                if (prefetchCount[0] > 0 && !hdrs.segCache.isEmpty()) {
                    hdrs.segCache.clear();
                }
                for (int pi = 0; pi < prefetchCount[0]; pi++) {
                    final int segIdx = prefetchIds[pi];
                    final SessionHeaders sessionRef = hdrs;
                    if (segIdx >= 0 && !sessionRef.segCache.containsKey(segIdx)) {
                        executor.execute(new Runnable() {
                            @Override
                            public void run() {
                                // prefetchSegment disabled to prevent Wi-Fi/TLS contention during HLS playback
                            }
                        });
                    }
                }
            } else {
                String statusMsg = conn.getResponseMessage();
                if (statusMsg == null || statusMsg.isEmpty()) statusMsg = "OK";
                if (contentType == null || contentType.isEmpty()
                        || "application/octet-stream".equalsIgnoreCase(contentType)) {
                    contentType = inferMediaMime(res.finalUrl);
                }

                StringBuilder resp = new StringBuilder();
                resp.append("HTTP/1.1 ").append(status).append(' ').append(statusMsg).append("\r\n");
                resp.append("Content-Type: ").append(contentType).append("\r\n");

                String contentLength = conn.getHeaderField("Content-Length");
                if (contentLength != null && !contentLength.isEmpty()) {
                    resp.append("Content-Length: ").append(contentLength).append("\r\n");
                }
                String contentRange = conn.getHeaderField("Content-Range");
                if (contentRange != null && !contentRange.isEmpty()) {
                    resp.append("Content-Range: ").append(contentRange).append("\r\n");
                }
                String acceptRanges = conn.getHeaderField("Accept-Ranges");
                if (acceptRanges != null && !acceptRanges.isEmpty()) {
                    resp.append("Accept-Ranges: ").append(acceptRanges).append("\r\n");
                }
                resp.append("Connection: close\r\n\r\n");
                clientOut.write(resp.toString().getBytes("US-ASCII"));

                long streamedBytes = 0;
                if ("HEAD".equals(method)) {
                    reachedEof = (status >= 200 && status < 300);
                } else if ("GET".equals(method)) {
                    InputStream rawIn = (status >= 400) ? conn.getErrorStream() : conn.getInputStream();
                    if (rawIn != null) {
                        upstreamIn = new BufferedInputStream(rawIn, 32768);
                        byte[] buf = new byte[BUFFER_SIZE];
                        int read;
                        while ((read = upstreamIn.read(buf)) != -1) {
                            clientOut.write(buf, 0, read);
                            streamedBytes += read;
                        }
                        reachedEof = (status >= 200 && status < 300);
                    } else {
                        reachedEof = (status == 204 || status == 304);
                    }
                }
                clientOut.flush();
                if (route.urlIndex >= 0 && !hdrs.segCache.isEmpty()) {
                    for (Integer cachedKey : hdrs.segCache.keySet()) {
                        if (cachedKey < route.urlIndex - 1) {
                            hdrs.segCache.remove(cachedKey);
                        }
                    }
                }
                long totalMs = android.os.SystemClock.elapsedRealtime() - reqStartMs;
                Log.d(TAG, "REQ_BIN " + method + " " + status + " open=" + openMs + "ms total=" + totalMs
                        + "ms bytes=" + streamedBytes + " cache=" + hdrs.segCache.size()
                        + " range=" + rangeHeader + " url=" + shortUrl(res.finalUrl));
            }
        } catch (Exception e) {
            if (running) {
                long failMs = android.os.SystemClock.elapsedRealtime() - reqStartMs;
                Log.w(TAG, "Proxy request failed (" + failMs + "ms " + dbgMethod + " " + dbgKind + " " + shortUrl(dbgTarget) + "): "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        } finally {
            closeQuietly(upstreamIn);
            closeQuietly(clientIn);
            closeQuietly(clientOut);
            closeQuietly(client);
            if (conn != null && !reachedEof) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static final class UpstreamResult {
        final HttpURLConnection conn;
        final int status;
        final String finalUrl;

        UpstreamResult(HttpURLConnection conn, int status, String finalUrl) {
            this.conn = conn;
            this.status = status;
            this.finalUrl = finalUrl;
        }
    }

    private UpstreamResult openWithRedirects(
            String initialUrl, String method, SessionHeaders hdrs, String rangeHeader) throws IOException {
        String currentUrl = initialUrl;
        String currentMethod = method;

        for (int hops = 0; hops <= MAX_REDIRECTS; hops++) {
            URL url = new URL(currentUrl);
            String hostLower = (url.getHost() != null) ? url.getHost().toLowerCase(Locale.US) : "";
            if (currentUrl.startsWith("https://") && (httpFallbackHosts.contains(hostLower) || hostLower.endsWith(".cdn-video.xyz"))) {
                currentUrl = "http://" + currentUrl.substring(8);
                url = new URL(currentUrl);
            }
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod(currentMethod);
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("User-Agent", hdrs.userAgent);
            if (hdrs.referer != null) {
                conn.setRequestProperty("Referer", hdrs.referer);
            }
            if (hdrs.cookie != null) {
                conn.setRequestProperty("Cookie", hdrs.cookie);
            }
            if (rangeHeader != null) {
                conn.setRequestProperty("Range", rangeHeader);
            }

            if (conn instanceof HttpsURLConnection) {
                Tls12SocketFactory factory = Tls12SocketFactory.getInstance();
                factory.setCurrentHost(url.getHost());
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(factory);
                hconn.setHostnameVerifier(Tls12SocketFactory.PERMISSIVE_VERIFIER);
            }

            int status;
            try {
                status = conn.getResponseCode();
            } catch (SSLException sslEx) {
                if (currentUrl.startsWith("https://") && !hostLower.isEmpty() && !httpFallbackHosts.contains(hostLower)) {
                    Log.w(TAG, "TLS failed for " + hostLower + ", retrying over HTTP: " + sslEx.getMessage());
                    httpFallbackHosts.add(hostLower);
                    conn.disconnect();
                    currentUrl = "http://" + currentUrl.substring(8);
                    hops--;
                    continue;
                }
                throw sslEx;
            } finally {
                Tls12SocketFactory.getInstance().clearCurrentHost();
            }

            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Redirect " + status + " missing Location");
                }
                try {
                    currentUrl = new URI(currentUrl).resolve(location).toString();
                } catch (Exception e) {
                    currentUrl = new URL(url, location).toString();
                }
                if (status == 303 && !"HEAD".equals(currentMethod)) {
                    currentMethod = "GET";
                }
                continue;
            }

            return new UpstreamResult(conn, status, currentUrl);
        }

        throw new IOException("Too many redirects (>" + MAX_REDIRECTS + ")");
    }

    private static String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        int state = 0;
        int total = 0;
        while (total < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b == -1) break;
            baos.write(b);
            total++;
            if ((state == 0 && b == '\r') || (state == 2 && b == '\r')) {
                state++;
            } else if ((state == 1 && b == '\n') || (state == 3 && b == '\n')) {
                state++;
                if (state == 4) {
                    return new String(baos.toByteArray(), "US-ASCII");
                }
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        return null;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) return null;
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static final class ParsedRoute {
        final String token;
        final String kind;
        final String targetUrl;
        final int urlIndex;

        ParsedRoute(String token, String kind, String targetUrl, int urlIndex) {
            this.token = token;
            this.kind = kind;
            this.targetUrl = targetUrl;
            this.urlIndex = urlIndex;
        }
    }

    private static ParsedRoute parseRoute(String requestTarget) {
        if (requestTarget == null || !requestTarget.startsWith("/proxy/")) return null;
        int q = requestTarget.indexOf('?');

        String path = (q >= 0)
                ? requestTarget.substring("/proxy/".length(), q)
                : requestTarget.substring("/proxy/".length());
        int slash = path.indexOf('/');
        if (slash <= 0 || slash >= path.length() - 1) return null;

        String token = path.substring(0, slash);
        String kind = path.substring(slash + 1);
        if ((kind.startsWith("p") && kind.endsWith(".m3u8") && kind.length() > 6 && Character.isDigit(kind.charAt(1)))
                || (kind.startsWith("s") && kind.endsWith(".ts") && kind.length() > 4 && Character.isDigit(kind.charAt(1)))) {
            boolean isPl = kind.startsWith("p");
            int dot = kind.indexOf('.');
            String numStr = kind.substring(1, dot);
            try {
                int idx = Integer.parseInt(numStr);
                return new ParsedRoute(token, isPl ? "playlist.m3u8" : "media", null, idx);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        String targetUrl = null;
        if (q >= 0) {
            String query = requestTarget.substring(q + 1);
            for (String param : query.split("&")) {
                int eq = param.indexOf('=');
                if (eq > 0 && "url".equals(param.substring(0, eq))) {
                    try {
                        targetUrl = URLDecoder.decode(param.substring(eq + 1), "UTF-8");
                    } catch (Exception e) {
                        return null;
                    }
                    break;
                }
            }
            if (targetUrl == null || (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://"))) {
                return null;
            }
        }
        return new ParsedRoute(token, kind, targetUrl, -1);
    }

    private static boolean looksLikePlaylistUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        int q = lower.indexOf('?');
        String path = (q >= 0) ? lower.substring(0, q) : lower;
        return path.endsWith(".m3u8") || lower.contains(".m3u8?");
    }

    private static boolean isMpegUrlContentType(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.toLowerCase(Locale.US);
        return lower.contains("mpegurl");
    }

    private static String inferMediaMime(String url) {
        String lower = (url != null) ? url.toLowerCase(Locale.US) : "";
        if (lower.contains(".ts")) return "video/MP2T";
        if (lower.contains(".mp4") || lower.contains(".m4v")) return "video/mp4";
        return "application/octet-stream";
    }

    private static void sendSimpleError(OutputStream out, int code, String reason) throws IOException {
        String resp = "HTTP/1.1 " + code + " " + reason
                + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(resp.getBytes("US-ASCII"));
        out.flush();
    }

    private static void closeQuietly(InputStream s) {
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private static void closeQuietly(OutputStream s) {
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private void prefetchSegment(SessionHeaders hdrs, int segIdx) {
        String url = hdrs.getUrl(segIdx);
        if (url == null || hdrs.segCache.containsKey(segIdx)) return;
        HttpURLConnection conn = null;
        InputStream in = null;
        long t0 = android.os.SystemClock.elapsedRealtime();
        try {
            UpstreamResult res = openWithRedirects(url, "GET", hdrs, null);
            conn = res.conn;
            if (res.status >= 200 && res.status < 300) {
                in = conn.getInputStream();
                byte[] data = readBounded(in, 2 * 1024 * 1024);
                if (data != null && data.length > 0) {
                    hdrs.segCache.put(segIdx, data);
                    long dt = android.os.SystemClock.elapsedRealtime() - t0;
                    Log.d(TAG, "PREFETCH_OK idx=" + segIdx + " bytes=" + data.length + " in " + dt + "ms");
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "PREFETCH_FAIL idx=" + segIdx + ": " + e.getMessage());
        } finally {
            closeQuietly(in);
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private static String shortUrl(String url) {
        if (url == null) return "null";
        int q = url.indexOf('?');
        String noQ = (q >= 0) ? url.substring(0, q) : url;
        return (noQ.length() > 90) ? noQ.substring(noQ.length() - 90) : noQ;
    }

    private void streamGoogleVideoParallel(
            String targetUrl, String method, SessionHeaders hdrs, String rangeHeader,
            OutputStream clientOut, long reqStartMs) throws IOException {
        long totalLen = extractQueryLong(targetUrl, "clen");
        if (totalLen <= 0) {
            UpstreamResult probe = openWithRedirects(targetUrl, "GET", hdrs, "bytes=0-0");
            try {
                String cr = probe.conn.getHeaderField("Content-Range");
                if (cr != null && cr.contains("/")) {
                    totalLen = Long.parseLong(cr.substring(cr.indexOf('/') + 1).trim());
                } else {
                    String cl = probe.conn.getHeaderField("Content-Length");
                    if (cl != null) totalLen = Long.parseLong(cl.trim());
                }
            } catch (Exception ignored) {
            } finally {
                try { probe.conn.disconnect(); } catch (Exception ignored) {}
            }
        }
        if (totalLen <= 0) {
            sendSimpleError(clientOut, 502, "Unknown Content Length");
            return;
        }

        long start = 0;
        long end = totalLen - 1;
        boolean isPartial = false;
        if (rangeHeader != null && rangeHeader.toLowerCase(Locale.US).startsWith("bytes=")) {
            isPartial = true;
            String spec = rangeHeader.substring(6).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) spec = spec.substring(0, comma).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String sPart = spec.substring(0, dash).trim();
                String ePart = spec.substring(dash + 1).trim();
                try {
                    if (sPart.isEmpty() && !ePart.isEmpty()) {
                        long suffix = Long.parseLong(ePart);
                        start = Math.max(0, totalLen - suffix);
                    } else {
                        start = Long.parseLong(sPart);
                        if (!ePart.isEmpty()) {
                            end = Math.min(totalLen - 1, Long.parseLong(ePart));
                        }
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        if (start < 0 || start > end || start >= totalLen) {
            sendSimpleError(clientOut, 416, "Range Not Satisfiable");
            return;
        }

        long contentLen = (end - start) + 1;
        StringBuilder resp = new StringBuilder();
        resp.append(isPartial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        resp.append("Content-Type: video/mp4\r\n");
        resp.append("Accept-Ranges: bytes\r\n");
        resp.append("Content-Length: ").append(contentLen).append("\r\n");
        if (isPartial) {
            resp.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(totalLen).append("\r\n");
        }
        resp.append("Connection: close\r\n\r\n");
        clientOut.write(resp.toString().getBytes("US-ASCII"));
        clientOut.flush();
        if ("HEAD".equals(method)) return;

        final String cleanBase = stripRangeQuery(targetUrl);
        Queue<Future<byte[]>> window = new ArrayDeque<Future<byte[]>>(GV_WINDOW);
        long nextSubmit = start;
        long streamed = 0;

        try {
            while (nextSubmit <= end && window.size() < GV_WINDOW) {
                final long cStart = nextSubmit;
                long step = (cStart == start) ? 65536 : GV_CHUNK_SIZE;
                final long cEnd = Math.min(end, cStart + step - 1);
                nextSubmit = cEnd + 1;
                window.add(submitGvChunk(cleanBase, hdrs, cStart, cEnd));
            }
            while (!window.isEmpty()) {
                Future<byte[]> f = window.poll();
                byte[] chunk = f.get();
                if (chunk == null || chunk.length == 0) break;
                clientOut.write(chunk);
                streamed += chunk.length;
                if (nextSubmit <= end) {
                    final long cStart = nextSubmit;
                    final long cEnd = Math.min(end, cStart + GV_CHUNK_SIZE - 1);
                    nextSubmit = cEnd + 1;
                    window.add(submitGvChunk(cleanBase, hdrs, cStart, cEnd));
                }
            }
            clientOut.flush();
            long dt = Math.max(1L, android.os.SystemClock.elapsedRealtime() - reqStartMs);
            long kbps = (streamed / 1024L) * 1000L / dt;
            Log.d(TAG, "GV_PARALLEL OK bytes=" + streamed + " in " + dt + "ms (" + kbps + " KB/s) range=" + start + "-" + end);
        } catch (IOException sockEx) {
            long dt = Math.max(1L, android.os.SystemClock.elapsedRealtime() - reqStartMs);
            Log.d(TAG, "GV_PARALLEL client closed after " + streamed + "B in " + dt + "ms (" + sockEx.getMessage() + ")");
        } catch (Exception e) {
            Log.w(TAG, "GV_PARALLEL err after " + streamed + "B: " + e.getMessage());
        } finally {
            for (Future<byte[]> rem : window) {
                rem.cancel(false);
            }
        }
    }

    private Future<byte[]> submitGvChunk(final String baseUrl, final SessionHeaders hdrs, final long cStart, final long cEnd) {
        return chunkExecutor.submit(new Callable<byte[]>() {
            @Override
            public byte[] call() throws Exception {
                String sep = baseUrl.contains("?") ? "&" : "?";
                String chunkUrl = baseUrl + sep + "range=" + cStart + "-" + cEnd;
                IOException lastEx = null;
                for (int attempt = 0; attempt < 2; attempt++) {
                    HttpURLConnection c = null;
                    InputStream in = null;
                    try {
                        UpstreamResult r = openWithRedirects(chunkUrl, "GET", hdrs, null);
                        c = r.conn;
                        if (r.status >= 200 && r.status < 300) {
                            in = c.getInputStream();
                            int expected = (int) (cEnd - cStart + 1);
                            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(4096, expected));
                            byte[] buf = new byte[32768];
                            int n;
                            while ((n = in.read(buf)) != -1) {
                                baos.write(buf, 0, n);
                            }
                            return baos.toByteArray();
                        }
                        lastEx = new IOException("HTTP " + r.status);
                    } catch (IOException e) {
                        lastEx = e;
                    } finally {
                        closeQuietly(in);
                        if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
                    }
                }
                if (lastEx != null) throw lastEx;
                return new byte[0];
            }
        });
    }

    private static long extractQueryLong(String url, String key) {
        if (url == null) return -1;
        String needle = key + "=";
        int idx = url.indexOf("?" + needle);
        if (idx < 0) idx = url.indexOf("&" + needle);
        if (idx < 0) return -1;
        int s = idx + 1 + needle.length();
        int e = url.indexOf('&', s);
        String val = (e >= 0) ? url.substring(s, e) : url.substring(s);
        try { return Long.parseLong(val); } catch (Exception ex) { return -1; }
    }

    private static String stripRangeQuery(String url) {
        return url.replaceAll("([?&])range=[^&]*&?", "$1").replaceAll("[?&]$", "");
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }
}
