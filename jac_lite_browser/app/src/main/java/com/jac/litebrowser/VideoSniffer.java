package com.jac.litebrowser;

import android.net.Uri;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

public final class VideoSniffer {

    public static final int MAX_STREAMS = 20;

    public static final class StreamEntry {
        public final String url;
        public final String format;
        public final String source;
        public final String pageUrl;
        public final String detectedTime;

        StreamEntry(String url, String format, String source, String pageUrl, String detectedTime) {
            this.url = url;
            this.format = format;
            this.source = source;
            this.pageUrl = pageUrl;
            this.detectedTime = detectedTime;
        }

        public String getReferer() {
            return pageUrl;
        }
    }

    private static final LinkedHashMap<String, StreamEntry> streams =
            new LinkedHashMap<String, StreamEntry>();

    private VideoSniffer() {}

    // Returns a format label, or null if this is not a playable stream URL.
    public static String getFormat(String rawUrl) {
        if (rawUrl == null || rawUrl.length() == 0) return null;

        String url = rawUrl.trim();
        String lower = url.toLowerCase(Locale.US);

        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return null;
        }

        String path;
        try {
            path = Uri.parse(url).getPath();
        } catch (Exception e) {
            path = lower;
        }
        if (path == null) path = lower;
        path = path.toLowerCase(Locale.US);

        // Exclude individual .ts segments
        if (path.endsWith(".ts") || lower.contains(".ts?")) {
            return null;
        }

        if (path.endsWith(".m3u8") || lower.contains(".m3u8?")) return "HLS";
        if (path.endsWith(".mp4") || path.endsWith(".m4v")
                || lower.contains(".mp4?") || lower.contains(".m4v?")) return "MP4";
        if (path.endsWith(".mkv") || lower.contains(".mkv?")) return "MKV";
        if (path.endsWith(".webm") || lower.contains(".webm?")) return "WEBM";
        if (path.endsWith(".mpd") || lower.contains(".mpd?")) return "DASH";

        // Query-parameter hidden extensions / MIME types
        if (lower.contains("format=m3u8") || lower.contains("format=hls") || lower.contains("ext=.m3u8")) {
            return "HLS";
        }
        if (lower.contains("format=mp4") || lower.contains("ext=.mp4")) {
            return "MP4";
        }
        if (lower.contains("mime=video") || lower.contains("type=video")) {
            return "VIDEO";
        }

        return null;
    }

    public static synchronized boolean add(String rawUrl, String source, String pageUrl) {
        if (rawUrl == null) return false;
        String url = rawUrl.trim();
        String format = getFormat(url);
        if (format == null) return false;

        if (streams.containsKey(url)) return false;

        while (streams.size() >= MAX_STREAMS) {
            String first = streams.keySet().iterator().next();
            streams.remove(first);
        }

        String timeStr = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String srcLabel = (source != null && !source.isEmpty()) ? source : "Network";
        streams.put(url, new StreamEntry(url, format, srcLabel, pageUrl, timeStr));
        return true;
    }

    public static synchronized List<StreamEntry> getEntries() {
        return new ArrayList<StreamEntry>(streams.values());
    }

    public static synchronized List<String> getLabels() {
        List<String> result = new ArrayList<String>();
        for (StreamEntry e : streams.values()) {
            result.add("[" + e.format + "] (" + e.source + " " + e.detectedTime + ")  " + shorten(e.url));
        }
        return result;
    }

    public static synchronized StreamEntry get(String url) {
        return streams.get(url);
    }

    public static synchronized int size() {
        return streams.size();
    }

    public static synchronized void clear() {
        streams.clear();
    }

    private static String shorten(String url) {
        if (url == null) return "";
        if (url.length() <= 62) return url;
        return url.substring(0, 59) + "...";
    }
}
