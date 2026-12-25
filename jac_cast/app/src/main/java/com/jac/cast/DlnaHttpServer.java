package com.jac.cast;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class DlnaHttpServer {
    public interface Listener {
        void onLog(String msg);
    }

    private static final int MAX_BODY_BYTES = 65536;
    private static final int MAX_SUBS = 16;

    private static final String SINK_PROTOCOLS =
            "http-get:*:video/mp4:*,http-get:*:video/x-matroska:*,http-get:*:video/avi:*,"
            + "http-get:*:video/webm:*,http-get:*:video/mpeg:*,http-get:*:video/*:*,"
            + "http-get:*:audio/mpeg:*,http-get:*:audio/aac:*,http-get:*:audio/flac:*,http-get:*:audio/*:*,"
            + "http-get:*:application/x-mpegURL:*,http-get:*:application/vnd.apple.mpegurl:*";

    private static final class Sub {
        final String sid, callback;
        final int service; // 0=AVT 1=RCS 2=CM
        volatile long expiresAt;
        int seq = 0;

        Sub(String sid, String cb, int svc) {
            this.sid = sid;
            this.callback = cb;
            this.service = svc;
        }
    }

    private final int preferredPort;
    private final String udn;
    private final String deviceName;
    private final PlaybackController playback;
    private final Listener listener;

    private volatile boolean running = false;
    private volatile int boundPort;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private final ConcurrentHashMap<String, Sub> subs = new ConcurrentHashMap<String, Sub>();

    public DlnaHttpServer(int preferredPort, String udn, String deviceName, PlaybackController playback, Listener listener) {
        this.preferredPort = preferredPort;
        this.udn = udn;
        this.deviceName = deviceName;
        this.playback = playback;
        this.listener = listener;
        this.boundPort = preferredPort;
    }

    public int getBoundPort() {
        return boundPort;
    }

    public void start() throws IOException {
        if (running) return;
        ServerSocket ss = null;
        for (int p = preferredPort; p < preferredPort + 16; p++) {
            try {
                ss = new ServerSocket(p);
                boundPort = p;
                break;
            } catch (IOException ignored) {
            }
        }
        if (ss == null) throw new IOException("No free port starting at " + preferredPort);
        serverSocket = ss;
        running = true;

        ThreadPoolExecutor tpe = new ThreadPoolExecutor(
                2, 6, 20L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(12));
        tpe.allowCoreThreadTimeOut(true);
        pool = tpe;

        new Thread(new Runnable() {
            @Override
            public void run() {
                listener.onLog("HTTP/DLNA listening on :" + boundPort);
                while (running) {
                    try {
                        final Socket client = serverSocket.accept();
                        try {
                            pool.execute(new Runnable() {
                                @Override
                                public void run() {
                                    handleClient(client);
                                }
                            });
                        } catch (RejectedExecutionException rej) {
                            try { client.close(); } catch (Exception ignored) {}
                        }
                    } catch (Exception e) {
                        if (running) {
                            listener.onLog("Accept error: " + e.getMessage());
                            try { Thread.sleep(100); } catch (InterruptedException ie) { break; }
                        }
                    }
                }
            }
        }, "DLNA-Accept").start();
    }

    public void stop() {
        running = false;
        subs.clear();
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private void handleClient(Socket sock) {
        try {
            sock.setSoTimeout(5000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.trim().isEmpty()) {
                sock.close();
                return;
            }
            String[] parts = reqLine.split(" ");
            String method = parts.length > 0 ? parts[0].toUpperCase(Locale.US) : "GET";
            String rawPath = parts.length > 1 ? parts[1] : "/";
            int qIdx = rawPath.indexOf('?');
            String path = (qIdx >= 0) ? rawPath.substring(0, qIdx) : rawPath;

            Map<String, String> headers = new HashMap<String, String>();
            int contentLength = 0;
            boolean chunked = false;
            boolean expectContinue = false;
            String line;
            int hdrCount = 0;
            while (hdrCount < 64 && (line = readLine(in)) != null && line.length() > 0) {
                hdrCount++;
                int idx = line.indexOf(':');
                if (idx > 0) {
                    String k = line.substring(0, idx).trim().toLowerCase(Locale.US);
                    String v = line.substring(idx + 1).trim();
                    headers.put(k, v);
                    if ("content-length".equals(k)) {
                        try { contentLength = Integer.parseInt(v); } catch (Exception ignored) {}
                    } else if ("transfer-encoding".equals(k) && v.toLowerCase(Locale.US).contains("chunked")) {
                        chunked = true;
                    } else if ("expect".equals(k) && v.toLowerCase(Locale.US).contains("100-continue")) {
                        expectContinue = true;
                    }
                }
            }

            if (contentLength > MAX_BODY_BYTES) {
                sendRawHeaders(out, 413, "Payload Too Large", "Content-Length: 0\r\n");
                sock.close();
                return;
            }

            if (expectContinue) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("UTF-8"));
                out.flush();
            }

            String body = "";
            if (chunked) {
                byte[] b = readChunkedBody(in, MAX_BODY_BYTES);
                if (b == null) {
                    sendRawHeaders(out, 413, "Payload Too Large", "Content-Length: 0\r\n");
                    sock.close();
                    return;
                }
                body = new String(b, "UTF-8");
            } else if (contentLength > 0) {
                byte[] b = new byte[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = in.read(b, read, contentLength - read);
                    if (n <= 0) break;
                    read += n;
                }
                body = new String(b, 0, read, "UTF-8");
            }

            if ("SUBSCRIBE".equals(method)) {
                handleSubscribe(out, path, headers);
            } else if ("UNSUBSCRIBE".equals(method)) {
                String sid = headers.get("sid");
                if (sid != null) subs.remove(sid);
                sendRawHeaders(out, 200, "OK", "Content-Length: 0\r\n");
            } else if ("/description.xml".equals(path)) {
                sendXml(out, buildDescriptionXml());
            } else if ("/avtransport.xml".equals(path)) {
                sendXml(out, AVT_SCPD);
            } else if ("/connmgr.xml".equals(path)) {
                sendXml(out, CM_SCPD);
            } else if ("/rendering.xml".equals(path)) {
                sendXml(out, RC_SCPD);
            } else if ("/upnp/control/avtransport".equals(path)) {
                String sa = headers.containsKey("soapaction") ? headers.get("soapaction").replace("\"", "") : "";
                handleAvTransport(out, sa, body);
            } else if ("/upnp/control/connmgr".equals(path)) {
                String sa = headers.containsKey("soapaction") ? headers.get("soapaction").replace("\"", "") : "";
                handleConnMgr(out, sa);
            } else if ("/upnp/control/rendering".equals(path)) {
                String sa = headers.containsKey("soapaction") ? headers.get("soapaction").replace("\"", "") : "";
                handleRendering(out, sa, body);
            } else if ("POST".equals(method) && "/cast".equals(path)) {
                String url = extractFormParam(body, "url");
                if (url != null && !url.trim().isEmpty()) {
                    playback.startMedia(url.trim(), "", "Web Cast");
                    listener.onLog("Web Cast: " + url.trim());
                }
                sendRedirect303(out, "/");
            } else if ("POST".equals(method) && "/mirror".equals(path)) {
                String url = extractFormParam(body, "url");
                if (url != null && !url.trim().isEmpty()) {
                    playback.startMirror(url.trim(), "Web Mirror");
                    listener.onLog("Web Mirror: " + url.trim());
                }
                sendRedirect303(out, "/");
            } else if ("POST".equals(method) && "/mirror_h264".equals(path)) {
                playback.startMirrorH264("PC H264 Push");
                listener.onLog("H264 Mirror requested (:" + H264StreamPlayer.DEFAULT_PORT + ")");
                long waitUntil = System.currentTimeMillis() + 1800L;
                while (!playback.isH264Listening() && System.currentTimeMillis() < waitUntil) {
                    try { Thread.sleep(25); } catch (InterruptedException ignored) { break; }
                }
                sendResponse(out, 200, "OK", "text/plain",
                        playback.isH264Listening()
                                ? "LISTENING:" + H264StreamPlayer.DEFAULT_PORT + "," + AudioStreamPlayer.DEFAULT_PORT
                                : "STARTING");
            } else if ("POST".equals(method) && "/stop".equals(path)) {
                playback.stopAll();
                listener.onLog("Web Stop");
                sendRedirect303(out, "/");
            } else if ("/".equals(path)) {
                sendHtml(out, buildWebUi());
            } else {
                sendResponse(out, 404, "Not Found", "text/plain", "Not Found");
            }
            sock.close();
        } catch (Exception ignored) {
            try { sock.close(); } catch (Exception ignored2) {}
        }
    }

    private byte[] readChunkedBody(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            sizeLine = sizeLine.trim();
            if (sizeLine.isEmpty()) continue;
            int chunkLen;
            try {
                chunkLen = Integer.parseInt(sizeLine, 16);
            } catch (NumberFormatException e) {
                break;
            }
            if (chunkLen == 0) {
                readLine(in); // trailing CRLF
                break;
            }
            if (baos.size() + chunkLen > maxBytes) return null;
            byte[] buf = new byte[chunkLen];
            int r = 0;
            while (r < chunkLen) {
                int n = in.read(buf, r, chunkLen - r);
                if (n <= 0) break;
                r += n;
            }
            baos.write(buf, 0, r);
            readLine(in); // chunk CRLF
        }
        return baos.toByteArray();
    }

    private void handleAvTransport(OutputStream out, String action, String body) throws IOException {
        String ns = "urn:schemas-upnp-org:service:AVTransport:1";
        if (action.endsWith("#SetAVTransportURI")) {
            String uri = extractXmlTag(body, "CurrentURI");
            String meta = extractXmlTag(body, "CurrentURIMetaData");
            playback.setPendingMedia(uri != null ? uri : "", meta != null ? meta : "", "DLNA");
            listener.onLog("DLNA SetURI: " + (uri != null ? uri : ""));
            sendSoap(out, ns, "SetAVTransportURI", "");
        } else if (action.endsWith("#Play")) {
            playback.resumeOrPlay("DLNA");
            sendSoap(out, ns, "Play", "");
        } else if (action.endsWith("#Stop")) {
            playback.stopAll();
            sendSoap(out, ns, "Stop", "");
        } else if (action.endsWith("#Pause")) {
            playback.pause();
            sendSoap(out, ns, "Pause", "");
        } else if (action.endsWith("#Seek")) {
            String unit = extractXmlTag(body, "Unit");
            String target = extractXmlTag(body, "Target");
            if ("REL_TIME".equalsIgnoreCase(unit) || unit == null || unit.isEmpty()) {
                playback.seekToMs(PlaybackController.parseTimeToMs(target));
            }
            sendSoap(out, ns, "Seek", "");
        } else if (action.endsWith("#GetTransportInfo")) {
            String inner = "<CurrentTransportState>" + playback.getUpnpTransportState() + "</CurrentTransportState>"
                    + "<CurrentTransportStatus>" + playback.getTransportStatus() + "</CurrentTransportStatus>"
                    + "<CurrentSpeed>1</CurrentSpeed>";
            sendSoap(out, ns, "GetTransportInfo", inner);
        } else if (action.endsWith("#GetPositionInfo")) {
            String pos = PlaybackController.formatTime(playback.getPositionMs());
            String dur = PlaybackController.formatTime(playback.getDurationMs());
            String inner = "<Track>1</Track><TrackDuration>" + dur + "</TrackDuration>"
                    + "<TrackMetaData></TrackMetaData><TrackURI>" + escapeXml(playback.getCurrentUrl()) + "</TrackURI>"
                    + "<RelTime>" + pos + "</RelTime><AbsTime>" + pos + "</AbsTime>"
                    + "<RelCount>0</RelCount><AbsCount>0</AbsCount>";
            sendSoap(out, ns, "GetPositionInfo", inner);
        } else if (action.endsWith("#GetMediaInfo")) {
            String dur = PlaybackController.formatTime(playback.getDurationMs());
            String inner = "<NrTracks>1</NrTracks><MediaDuration>" + dur + "</MediaDuration>"
                    + "<CurrentURI>" + escapeXml(playback.getCurrentUrl()) + "</CurrentURI>"
                    + "<CurrentURIMetaData></CurrentURIMetaData>"
                    + "<NextURI></NextURI><NextURIMetaData></NextURIMetaData>"
                    + "<PlayMedium>NETWORK</PlayMedium><RecordMedium>NOT_IMPLEMENTED</RecordMedium>"
                    + "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>";
            sendSoap(out, ns, "GetMediaInfo", inner);
        } else if (action.endsWith("#GetCurrentTransportActions")) {
            String actions = (playback.getState() == PlaybackController.State.PLAYING_BUILTIN
                    || playback.getState() == PlaybackController.State.PAUSED_BUILTIN)
                    ? "Play,Pause,Stop,Seek" : "Play,Stop";
            sendSoap(out, ns, "GetCurrentTransportActions", "<Actions>" + actions + "</Actions>");
        } else if (action.endsWith("#GetDeviceCapabilities")) {
            sendSoap(out, ns, "GetDeviceCapabilities",
                    "<PlayMedia>NETWORK</PlayMedia><RecMedia>NOT_IMPLEMENTED</RecMedia><RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>");
        } else {
            sendSoapFault(out, 401, "Invalid Action");
        }
    }

    private void handleConnMgr(OutputStream out, String action) throws IOException {
        String ns = "urn:schemas-upnp-org:service:ConnectionManager:1";
        if (action.endsWith("#GetProtocolInfo")) {
            sendSoap(out, ns, "GetProtocolInfo",
                    "<Source></Source><Sink>" + SINK_PROTOCOLS + "</Sink>");
        } else if (action.endsWith("#GetCurrentConnectionIDs")) {
            sendSoap(out, ns, "GetCurrentConnectionIDs", "<ConnectionIDs>0</ConnectionIDs>");
        } else if (action.endsWith("#GetCurrentConnectionInfo")) {
            sendSoap(out, ns, "GetCurrentConnectionInfo",
                    "<RcsID>0</RcsID><AVTransportID>0</AVTransportID><ProtocolInfo></ProtocolInfo>"
                    + "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>"
                    + "<Direction>Input</Direction><Status>OK</Status>");
        } else {
            sendSoapFault(out, 401, "Invalid Action");
        }
    }

    private void handleRendering(OutputStream out, String action, String body) throws IOException {
        String ns = "urn:schemas-upnp-org:service:RenderingControl:1";
        if (action.endsWith("#GetVolume")) {
            sendSoap(out, ns, "GetVolume", "<CurrentVolume>" + playback.getVolumePercent() + "</CurrentVolume>");
        } else if (action.endsWith("#SetVolume")) {
            String val = extractXmlTag(body, "DesiredVolume");
            if (val != null) {
                try { playback.setVolumePercent(Integer.parseInt(val)); } catch (Exception ignored) {}
            }
            sendSoap(out, ns, "SetVolume", "");
            fireRcsEvent();
        } else if (action.endsWith("#GetMute")) {
            sendSoap(out, ns, "GetMute", "<CurrentMute>" + (playback.isMuted() ? "1" : "0") + "</CurrentMute>");
        } else if (action.endsWith("#SetMute")) {
            String val = extractXmlTag(body, "DesiredMute");
            if (val != null) {
                boolean m = "1".equals(val) || "true".equalsIgnoreCase(val);
                playback.setMute(m);
            }
            sendSoap(out, ns, "SetMute", "");
            fireRcsEvent();
        } else {
            sendSoapFault(out, 401, "Invalid Action");
        }
    }

    // ----------------------------------------------------------------- GENA eventing

    private static int serviceOf(String path) {
        if (path.contains("avtransport")) return 0;
        if (path.contains("rendering")) return 1;
        return 2;
    }

    private void handleSubscribe(OutputStream out, String path, Map<String, String> h) throws IOException {
        String sid = h.get("sid");
        String cb = h.get("callback");
        long expires = System.currentTimeMillis() + 1800000L;
        Sub fresh = null;
        if (sid != null && !sid.isEmpty()) {
            Sub s = subs.get(sid);
            if (s == null) {
                sendRawHeaders(out, 412, "Precondition Failed", "Content-Length: 0\r\n");
                return;
            }
            s.expiresAt = expires;
        } else {
            String url = (cb != null) ? extractCallbackUrl(cb) : null;
            if (url == null) {
                sendRawHeaders(out, 412, "Precondition Failed", "Content-Length: 0\r\n");
                return;
            }
            if (subs.size() >= MAX_SUBS) {
                long oldest = Long.MAX_VALUE;
                String oldKey = null;
                for (Map.Entry<String, Sub> e : subs.entrySet()) {
                    if (e.getValue().expiresAt < oldest) {
                        oldest = e.getValue().expiresAt;
                        oldKey = e.getKey();
                    }
                }
                if (oldKey != null) subs.remove(oldKey);
            }
            sid = "uuid:" + UUID.randomUUID().toString();
            fresh = new Sub(sid, url, serviceOf(path));
            fresh.expiresAt = expires;
            subs.put(sid, fresh);
        }
        sendRawHeaders(out, 200, "OK", "DATE: " + SsdpResponder.httpDate() + "\r\n"
                + "SERVER: Linux/3.7 UPnP/1.1 JACCast/1.0\r\n"
                + "SID: " + sid + "\r\nTIMEOUT: Second-1800\r\nContent-Length: 0\r\n");
        if (fresh != null) sendEvent(fresh);
    }

    private String extractCallbackUrl(String header) {
        int s = header.indexOf('<'), e = header.indexOf('>', s + 1);
        return (s >= 0 && e > s) ? header.substring(s + 1, e).trim() : null;
    }

    public void fireAvtEvent() {
        fire(0);
    }

    public void fireRcsEvent() {
        fire(1);
    }

    private void fire(int service) {
        long now = System.currentTimeMillis();
        for (Sub s : subs.values()) {
            if (s.expiresAt < now) {
                subs.remove(s.sid);
                continue;
            }
            if (s.service == service) sendEvent(s);
        }
    }

    private void sendEvent(final Sub s) {
        ExecutorService p = pool;
        if (p == null || p.isShutdown()) return;
        final String xml = buildEventXml(s.service);
        try {
            p.execute(new Runnable() {
                @Override
                public void run() {
                    deliver(s, xml);
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void deliver(Sub s, String xml) {
        Socket sock = new Socket();
        try {
            URL u = new URL(s.callback);
            int port = u.getPort() > 0 ? u.getPort() : 80;
            try {
                sock.connect(new InetSocketAddress(u.getHost(), port), 2000);
            } catch (IOException dead) {
                subs.remove(s.sid);
                return;
            }
            sock.setSoTimeout(2000);
            byte[] body = xml.getBytes("UTF-8");
            int seq;
            synchronized (s) {
                seq = s.seq++;
            }
            String file = (u.getFile() == null || u.getFile().isEmpty()) ? "/" : u.getFile();
            String req = "NOTIFY " + file + " HTTP/1.1\r\nHOST: " + u.getHost() + ":" + port + "\r\n"
                    + "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nCONTENT-LENGTH: " + body.length + "\r\n"
                    + "NT: upnp:event\r\nNTS: upnp:propchange\r\nSID: " + s.sid + "\r\nSEQ: " + seq + "\r\n"
                    + "CONNECTION: close\r\n\r\n";
            OutputStream os = sock.getOutputStream();
            os.write(req.getBytes("UTF-8"));
            os.write(body);
            os.flush();
            try { sock.getInputStream().read(); } catch (IOException ignored) {}
        } catch (Exception ignored) {
        } finally {
            try { sock.close(); } catch (Exception ignored) {}
        }
    }

    private String buildEventXml(int svc) {
        String props;
        if (svc == 0) {
            String url = escapeXml(playback.getCurrentUrl());
            String actions = (playback.getState() == PlaybackController.State.PLAYING_BUILTIN
                    || playback.getState() == PlaybackController.State.PAUSED_BUILTIN)
                    ? "Play,Pause,Stop,Seek" : "Play,Stop";
            String inner = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\"><InstanceID val=\"0\">"
                    + "<TransportState val=\"" + playback.getUpnpTransportState() + "\"/>"
                    + "<TransportStatus val=\"" + playback.getTransportStatus() + "\"/>"
                    + "<CurrentTransportActions val=\"" + actions + "\"/>"
                    + "<AVTransportURI val=\"" + url + "\"/><CurrentTrackURI val=\"" + url + "\"/>"
                    + "<CurrentTrackDuration val=\"" + PlaybackController.formatTime(playback.getDurationMs()) + "\"/>"
                    + "</InstanceID></Event>";
            props = "<e:property><LastChange>" + escapeXml(inner) + "</LastChange></e:property>";
        } else if (svc == 1) {
            String inner = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\"><InstanceID val=\"0\">"
                    + "<Volume channel=\"Master\" val=\"" + playback.getVolumePercent() + "\"/>"
                    + "<Mute channel=\"Master\" val=\"" + (playback.isMuted() ? "1" : "0") + "\"/>"
                    + "</InstanceID></Event>";
            props = "<e:property><LastChange>" + escapeXml(inner) + "</LastChange></e:property>";
        } else {
            props = "<e:property><SourceProtocolInfo></SourceProtocolInfo></e:property>"
                    + "<e:property><SinkProtocolInfo>" + SINK_PROTOCOLS + "</SinkProtocolInfo></e:property>"
                    + "<e:property><CurrentConnectionIDs>0</CurrentConnectionIDs></e:property>";
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" + props + "</e:propertyset>";
    }

    // ----------------------------------------------------------------- HTTP helpers

    private void sendSoap(OutputStream out, String ns, String action, String inner) throws IOException {
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + "Response xmlns:u=\"" + ns + "\">"
                + inner
                + "</u:" + action + "Response></s:Body></s:Envelope>";
        byte[] data = xml.getBytes("UTF-8");
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/xml; charset=\"utf-8\"\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "EXT:\r\n"
                + "SERVER: Linux/3.7 UPnP/1.1 JACCast/1.0\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }

    private void sendSoapFault(OutputStream out, int code, String desc) throws IOException {
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>"
                + "<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">"
                + "<errorCode>" + code + "</errorCode><errorDescription>" + escapeXml(desc) + "</errorDescription>"
                + "</UPnPError></detail></s:Fault></s:Body></s:Envelope>";
        sendResponse(out, 500, "Internal Server Error", "text/xml; charset=\"utf-8\"", xml);
    }

    private void sendXml(OutputStream out, String xml) throws IOException {
        sendResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", xml);
    }

    private void sendHtml(OutputStream out, String html) throws IOException {
        sendResponse(out, 200, "OK", "text/html; charset=utf-8", html);
    }

    private void sendRedirect303(OutputStream out, String loc) throws IOException {
        sendRawHeaders(out, 303, "See Other", "Location: " + loc + "\r\nContent-Length: 0\r\n");
    }

    private void sendRawHeaders(OutputStream out, int code, String reason, String extraHeaders) throws IOException {
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + extraHeaders
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        out.flush();
    }

    private void sendResponse(OutputStream out, int code, String reason, String ctype, String body) throws IOException {
        byte[] data = body.getBytes("UTF-8");
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + ctype + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }

    private String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), "UTF-8");
    }

    private String extractXmlTag(String xml, String targetTag) {
        try {
            XmlPullParser p = Xml.newPullParser();
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
            p.setInput(new StringReader(xml));
            int ev = p.getEventType();
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && targetTag.equals(p.getName())) {
                    return p.nextText().trim();
                }
                ev = p.next();
            }
        } catch (Exception ignored) {
        }
        String open = "<" + targetTag + ">";
        String close = "</" + targetTag + ">";
        int s = xml.indexOf(open);
        if (s < 0) return null;
        int e = xml.indexOf(close, s + open.length());
        if (e < 0) return null;
        return unescapeXml(xml.substring(s + open.length(), e).trim());
    }

    private String extractFormParam(String body, String key) {
        for (String pair : body.split("&")) {
            int i = pair.indexOf('=');
            if (i > 0 && pair.substring(0, i).equals(key)) {
                try {
                    return URLDecoder.decode(pair.substring(i + 1), "UTF-8");
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private static String unescapeXml(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private String buildWebUi() {
        String st = escapeXml(playback.getUpnpTransportState());
        String cur = escapeXml(playback.getCurrentUrl());
        return "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>JAC Cast</title><style>body{background:#0b1220;color:#e6f1ff;font-family:sans-serif;padding:24px;max-width:520px;margin:auto}"
                + ".card{background:#121d33;border:1px solid #223a5e;border-radius:12px;padding:16px;margin-bottom:16px}"
                + "input{width:100%;padding:12px;font-size:15px;border-radius:8px;border:1px solid #2b3f66;background:#0d1729;color:#fff;box-sizing:border-box}"
                + "button{margin-top:10px;width:100%;padding:12px;font-size:16px;font-weight:bold;border:0;border-radius:8px;background:#00d4ff;color:#06101c;cursor:pointer}"
                + ".stop{background:#ff5252;color:#fff}</style></head><body>"
                + "<h2>" + escapeXml(deviceName) + " — Web Cast</h2>"
                + "<div class='card'><b>State:</b> " + st + (cur.isEmpty() ? "" : "<br><small>" + cur + "</small>") + "</div>"
                + "<div class='card'><form method='POST' action='/cast'>"
                + "<b>Cast Video / Audio URL</b><br><br>"
                + "<input name='url' placeholder='http://... (.mp4, .m3u8, .mkv)' required />"
                + "<button type='submit'>Cast Media</button></form></div>"
                + "<div class='card'><form method='POST' action='/mirror'>"
                + "<b>MJPEG Screen Mirror URL</b><br><br>"
                + "<input name='url' placeholder='http://192.168.1.x:8090/stream.mjpeg' required />"
                + "<button type='submit'>Start Screen Mirror</button></form></div>"
                + "<form method='POST' action='/stop'><button class='stop' type='submit'>Stop Playback</button></form>"
                + "</body></html>";
    }

    private String buildDescriptionXml() {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>"
                + "<device>"
                + "<deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>"
                + "<friendlyName>" + escapeXml(deviceName) + "</friendlyName>"
                + "<manufacturer>JAC</manufacturer>"
                + "<modelName>JAC Cast KitKat</modelName>"
                + "<dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>"
                + "<UDN>uuid:" + escapeXml(udn) + "</UDN>"
                + "<serviceList>"
                + "<service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>"
                + "<serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>"
                + "<SCPDURL>/avtransport.xml</SCPDURL>"
                + "<controlURL>/upnp/control/avtransport</controlURL>"
                + "<eventSubURL>/upnp/event/avtransport</eventSubURL></service>"
                + "<service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>"
                + "<serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>"
                + "<SCPDURL>/connmgr.xml</SCPDURL>"
                + "<controlURL>/upnp/control/connmgr</controlURL>"
                + "<eventSubURL>/upnp/event/connmgr</eventSubURL></service>"
                + "<service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>"
                + "<serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>"
                + "<SCPDURL>/rendering.xml</SCPDURL>"
                + "<controlURL>/upnp/control/rendering</controlURL>"
                + "<eventSubURL>/upnp/event/rendering</eventSubURL></service>"
                + "</serviceList></device></root>";
    }

    private static final String AVT_SCPD = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>"
            + "<actionList>"
            + "<action><name>SetAVTransportURI</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>CurrentURI</name><direction>in</direction><relatedStateVariable>AVTransportURI</relatedStateVariable></argument>"
            + "<argument><name>CurrentURIMetaData</name><direction>in</direction><relatedStateVariable>AVTransportURIMetaData</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>Play</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>Speed</name><direction>in</direction><relatedStateVariable>TransportPlaySpeed</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>Pause</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>Stop</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>Seek</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>Unit</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekMode</relatedStateVariable></argument>"
            + "<argument><name>Target</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekTarget</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>GetTransportInfo</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>CurrentTransportState</name><direction>out</direction><relatedStateVariable>TransportState</relatedStateVariable></argument>"
            + "<argument><name>CurrentTransportStatus</name><direction>out</direction><relatedStateVariable>TransportStatus</relatedStateVariable></argument>"
            + "<argument><name>CurrentSpeed</name><direction>out</direction><relatedStateVariable>TransportPlaySpeed</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>GetPositionInfo</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>Track</name><direction>out</direction><relatedStateVariable>CurrentTrack</relatedStateVariable></argument>"
            + "<argument><name>TrackDuration</name><direction>out</direction><relatedStateVariable>CurrentTrackDuration</relatedStateVariable></argument>"
            + "<argument><name>TrackMetaData</name><direction>out</direction><relatedStateVariable>CurrentTrackMetaData</relatedStateVariable></argument>"
            + "<argument><name>TrackURI</name><direction>out</direction><relatedStateVariable>CurrentTrackURI</relatedStateVariable></argument>"
            + "<argument><name>RelTime</name><direction>out</direction><relatedStateVariable>RelativeTimePosition</relatedStateVariable></argument>"
            + "<argument><name>AbsTime</name><direction>out</direction><relatedStateVariable>AbsoluteTimePosition</relatedStateVariable></argument>"
            + "<argument><name>RelCount</name><direction>out</direction><relatedStateVariable>RelativeCounterPosition</relatedStateVariable></argument>"
            + "<argument><name>AbsCount</name><direction>out</direction><relatedStateVariable>AbsoluteCounterPosition</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>GetMediaInfo</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>NrTracks</name><direction>out</direction><relatedStateVariable>NumberOfTracks</relatedStateVariable></argument>"
            + "<argument><name>MediaDuration</name><direction>out</direction><relatedStateVariable>CurrentMediaDuration</relatedStateVariable></argument>"
            + "<argument><name>CurrentURI</name><direction>out</direction><relatedStateVariable>AVTransportURI</relatedStateVariable></argument>"
            + "<argument><name>CurrentURIMetaData</name><direction>out</direction><relatedStateVariable>AVTransportURIMetaData</relatedStateVariable></argument>"
            + "<argument><name>NextURI</name><direction>out</direction><relatedStateVariable>NextAVTransportURI</relatedStateVariable></argument>"
            + "<argument><name>NextURIMetaData</name><direction>out</direction><relatedStateVariable>NextAVTransportURIMetaData</relatedStateVariable></argument>"
            + "<argument><name>PlayMedium</name><direction>out</direction><relatedStateVariable>PlaybackStorageMedium</relatedStateVariable></argument>"
            + "<argument><name>RecordMedium</name><direction>out</direction><relatedStateVariable>RecordStorageMedium</relatedStateVariable></argument>"
            + "<argument><name>WriteStatus</name><direction>out</direction><relatedStateVariable>RecordMediumWriteStatus</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>GetCurrentTransportActions</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>Actions</name><direction>out</direction><relatedStateVariable>CurrentTransportActions</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>GetDeviceCapabilities</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>PlayMedia</name><direction>out</direction><relatedStateVariable>PossiblePlaybackStorageMedia</relatedStateVariable></argument>"
            + "<argument><name>RecMedia</name><direction>out</direction><relatedStateVariable>PossibleRecordStorageMedia</relatedStateVariable></argument>"
            + "<argument><name>RecQualityModes</name><direction>out</direction><relatedStateVariable>PossibleRecordQualityModes</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "</actionList>"
            + "<serviceStateTable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_SeekMode</name><dataType>string</dataType><allowedValueList><allowedValue>REL_TIME</allowedValue><allowedValue>TRACK_NR</allowedValue></allowedValueList></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_SeekTarget</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>TransportState</name><dataType>string</dataType><allowedValueList><allowedValue>STOPPED</allowedValue><allowedValue>PLAYING</allowedValue><allowedValue>PAUSED_PLAYBACK</allowedValue><allowedValue>TRANSITIONING</allowedValue><allowedValue>NO_MEDIA_PRESENT</allowedValue></allowedValueList></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>TransportStatus</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>TransportPlaySpeed</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>AVTransportURI</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>AVTransportURIMetaData</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>NextAVTransportURI</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>NextAVTransportURIMetaData</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>CurrentTrack</name><dataType>ui4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>CurrentTrackDuration</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>CurrentTrackMetaData</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>CurrentTrackURI</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>CurrentMediaDuration</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>RelativeTimePosition</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>AbsoluteTimePosition</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>RelativeCounterPosition</name><dataType>i4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>AbsoluteCounterPosition</name><dataType>i4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>NumberOfTracks</name><dataType>ui4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>PlaybackStorageMedium</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>RecordStorageMedium</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>RecordMediumWriteStatus</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>PossiblePlaybackStorageMedia</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>PossibleRecordStorageMedia</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>PossibleRecordQualityModes</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>CurrentTransportActions</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"yes\"><name>LastChange</name><dataType>string</dataType></stateVariable>"
            + "</serviceStateTable></scpd>";

    private static final String CM_SCPD = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>"
            + "<actionList>"
            + "<action><name>GetProtocolInfo</name><argumentList>"
            + "<argument><name>Source</name><direction>out</direction><relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument>"
            + "<argument><name>Sink</name><direction>out</direction><relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>GetCurrentConnectionIDs</name><argumentList>"
            + "<argument><name>ConnectionIDs</name><direction>out</direction><relatedStateVariable>CurrentConnectionIDs</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>GetCurrentConnectionInfo</name><argumentList>"
            + "<argument><name>ConnectionID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>"
            + "<argument><name>RcsID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_RcsID</relatedStateVariable></argument>"
            + "<argument><name>AVTransportID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_AVTransportID</relatedStateVariable></argument>"
            + "<argument><name>ProtocolInfo</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ProtocolInfo</relatedStateVariable></argument>"
            + "<argument><name>PeerConnectionManager</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionManager</relatedStateVariable></argument>"
            + "<argument><name>PeerConnectionID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>"
            + "<argument><name>Direction</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Direction</relatedStateVariable></argument>"
            + "<argument><name>Status</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionStatus</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "</actionList>"
            + "<serviceStateTable>"
            + "<stateVariable sendEvents=\"yes\"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"yes\"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"yes\"><name>CurrentConnectionIDs</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionID</name><dataType>i4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_RcsID</name><dataType>i4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_AVTransportID</name><dataType>i4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ProtocolInfo</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionManager</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Direction</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionStatus</name><dataType>string</dataType></stateVariable>"
            + "</serviceStateTable></scpd>";

    private static final String RC_SCPD = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>"
            + "<actionList>"
            + "<action><name>GetVolume</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>"
            + "<argument><name>CurrentVolume</name><direction>out</direction><relatedStateVariable>Volume</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>SetVolume</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>"
            + "<argument><name>DesiredVolume</name><direction>in</direction><relatedStateVariable>Volume</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>GetMute</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>"
            + "<argument><name>CurrentMute</name><direction>out</direction><relatedStateVariable>Mute</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "<action><name>SetMute</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>"
            + "<argument><name>DesiredMute</name><direction>in</direction><relatedStateVariable>Mute</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + "</actionList>"
            + "<serviceStateTable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Channel</name><dataType>string</dataType><allowedValueList><allowedValue>Master</allowedValue></allowedValueList></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>Volume</name><dataType>ui2</dataType><allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>Mute</name><dataType>boolean</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"yes\"><name>LastChange</name><dataType>string</dataType></stateVariable>"
            + "</serviceStateTable></scpd>";
}
