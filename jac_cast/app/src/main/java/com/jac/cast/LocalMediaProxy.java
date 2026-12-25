package com.jac.cast;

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
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.HttpsURLConnection;

/**
 * Lightweight localhost-only (127.0.0.1) HTTP/1.1 proxy that fetches HTTPS/HTTP media
 * over Java TLS 1.2 (Tls12SocketFactory), rewrites HLS playlists, and streams binary
 * media incrementally with a fixed 16 KB buffer.
 */
public final class LocalMediaProxy {

    public interface ErrorCallback {
        void onUnsupportedFormat(String message);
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
        final String userAgent;
        final String referer;
        final String cookie;

        SessionHeaders(String userAgent, String referer, String cookie) {
            this.userAgent = (userAgent != null && !userAgent.trim().isEmpty()) ? userAgent.trim() : DEFAULT_UA;
            this.referer = (referer != null && !referer.trim().isEmpty()) ? referer.trim() : null;
            this.cookie = (cookie != null && !cookie.trim().isEmpty()) ? cookie.trim() : null;
        }
    }

    private final ConcurrentHashMap<String, SessionHeaders> sessions =
            new ConcurrentHashMap<String, SessionHeaders>();

    private final ExecutorService executor = Executors.newFixedThreadPool(4, new ThreadFactory() {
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

    public void setErrorCallback(ErrorCallback cb) {
        this.errorCallback = cb;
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
        sessions.put(token, new SessionHeaders(userAgent, referer, cookie));

        boolean isM3u8 = looksLikePlaylistUrl(targetUrl);
        String route = isM3u8 ? "playlist.m3u8" : "media";
        try {
            return "http://127.0.0.1:" + port + "/proxy/" + token + "/" + route
                    + "?url=" + URLEncoder.encode(targetUrl, "UTF-8");
        } catch (Exception e) {
            return "http://127.0.0.1:" + port + "/proxy/" + token + "/" + route + "?url=" + targetUrl;
        }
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
        InputStream clientIn = null;
        OutputStream clientOut = null;
        HttpURLConnection conn = null;
        InputStream upstreamIn = null;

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

            boolean requestExpectsPlaylist = "playlist.m3u8".equals(route.kind)
                    || looksLikePlaylistUrl(route.targetUrl);
            String forwardRange = requestExpectsPlaylist ? null : rangeHeader;

            UpstreamResult res = openWithRedirects(route.targetUrl, method, hdrs, forwardRange);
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
                String playlistText = new String(rawPlaylist, "UTF-8");
                String rewritten;
                try {
                    rewritten = HlsRewriter.rewrite(
                            playlistText, res.finalUrl, "http://127.0.0.1:" + port, route.token);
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

                if ("GET".equals(method)) {
                    upstreamIn = (status >= 400) ? conn.getErrorStream() : conn.getInputStream();
                    if (upstreamIn != null) {
                        byte[] buf = new byte[BUFFER_SIZE];
                        int read;
                        while ((read = upstreamIn.read(buf)) != -1) {
                            clientOut.write(buf, 0, read);
                        }
                    }
                }
                clientOut.flush();
            }
        } catch (Exception e) {
            if (running) {
                Log.w(TAG, "Proxy request failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        } finally {
            closeQuietly(upstreamIn);
            closeQuietly(clientIn);
            closeQuietly(clientOut);
            closeQuietly(client);
            if (conn != null) {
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
                ((HttpsURLConnection) conn).setSSLSocketFactory(factory);
            }

            int status;
            try {
                status = conn.getResponseCode();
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

        ParsedRoute(String token, String kind, String targetUrl) {
            this.token = token;
            this.kind = kind;
            this.targetUrl = targetUrl;
        }
    }

    private static ParsedRoute parseRoute(String requestTarget) {
        if (requestTarget == null || !requestTarget.startsWith("/proxy/")) return null;
        int q = requestTarget.indexOf('?');
        if (q < 0) return null;

        String path = requestTarget.substring("/proxy/".length(), q);
        int slash = path.indexOf('/');
        if (slash <= 0 || slash >= path.length() - 1) return null;

        String token = path.substring(0, slash);
        String kind = path.substring(slash + 1);
        String query = requestTarget.substring(q + 1);

        String targetUrl = null;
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
        return new ParsedRoute(token, kind, targetUrl);
    }

    public static boolean looksLikePlaylistUrl(String url) {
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

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }
}
