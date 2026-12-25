package com.jac.litebrowser;

import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class FetchVSniffer {

    private static final String TAG = "FetchVSniffer";
    private static volatile String activeEmbedUrl = null;

    public interface StreamListener {
        void onStreamDetected(String url, String format, String source, String referer);
    }

    private static volatile StreamListener streamListener = null;

    private FetchVSniffer() {}

    public static void setStreamListener(StreamListener listener) {
        streamListener = listener;
    }

    public static void setActiveEmbedUrl(String url) {
        if (url != null && isEmbedUrl(url)) {
            activeEmbedUrl = url;
            Log.d(TAG, "Active embed referer set: " + url);
        }
    }

    public static String getActiveEmbedUrl() {
        return activeEmbedUrl;
    }

    public static boolean isEmbedUrl(String url) {
        if (url == null || !url.startsWith("http")) return false;
        String lower = url.toLowerCase(Locale.US);
        int q = lower.indexOf('?');
        String path = (q >= 0) ? lower.substring(0, q) : lower;
        if (path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".json")
                || path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg")
                || path.endsWith(".gif") || path.endsWith(".webp") || path.endsWith(".svg")
                || path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ttf")
                || path.endsWith(".ico") || path.endsWith(".m3u8") || path.endsWith(".ts")) {
            return false;
        }
        return lower.contains("/embed") || lower.contains("/e/") || lower.contains("player")
                || lower.contains("embed-") || lower.contains("vidtube") || lower.contains("stream")
                || lower.contains("uqload") || lower.contains("dood") || lower.contains("ok.ru")
                || lower.contains("mp4upload") || lower.contains("upbam") || lower.contains("govid")
                || lower.contains("vidsharing") || lower.contains("earnvids") || lower.contains("fastved")
                || lower.contains("vinovo") || lower.contains("m1xdrop") || lower.contains("rpmvip")
                || lower.contains("upshare") || lower.contains("seekplayer") || lower.contains("luluvdoo")
                || lower.contains("vidaraa") || lower.contains("reviewrate") || lower.contains("seeeed")
                || lower.contains("filemoon") || lower.contains("vidhide") || lower.contains("updown");
    }

    public static void notifyStream(String url, String source, String referer) {
        if (url == null || url.length() == 0) return;
        String format = VideoSniffer.getFormat(url);
        if (format == null) format = "HLS";
        String ref = (referer != null && referer.startsWith("http")) ? referer : activeEmbedUrl;
        Log.d(TAG, "STREAM_NOTIFIED format=" + format + " src=" + source + " ref=" + ref + " url=" + url);
        if (streamListener != null) {
            streamListener.onStreamDetected(url, format, source, ref);
        }
    }

    public static String inspectEmbedBody(String pageUrl, String html) {
        if (html == null || html.length() == 0) return null;
        if (pageUrl != null) setActiveEmbedUrl(pageUrl);

        // 1. Check for direct .m3u8 or .mp4 URL in HTML
        String direct = findDirectMedia(html);
        if (direct != null) {
            Log.d(TAG, "Direct media found in HTML: " + direct);
            return direct;
        }

        // 2. Unpack Dean Edwards eval(...) using safe index-based parser
        String unpacked = extractFromPackedEval(html);
        if (unpacked != null) {
            Log.d(TAG, "Media extracted from packed eval: " + unpacked);
            return unpacked;
        }

        return null;
    }

    public static String findDirectMedia(String text) {
        if (text == null) return null;
        int len = text.length();
        int idx = 0;
        while (idx < len) {
            int httpIdx = text.indexOf("http", idx);
            if (httpIdx == -1) break;
            if (httpIdx > 0 && Character.isLetterOrDigit(text.charAt(httpIdx - 1))) {
                idx = httpIdx + 4;
                continue;
            }

            int endIdx = httpIdx;
            while (endIdx < len) {
                char c = text.charAt(endIdx);
                if (c == '"' || c == '\'' || c == '\\' || c == ' ' || c == '\n' || c == '\r' || c == '<' || c == '>') {
                    break;
                }
                endIdx++;
            }

            String candidate = text.substring(httpIdx, endIdx);
            String lower = candidate.toLowerCase(Locale.US);
            if ((lower.endsWith(".m3u8") || lower.contains(".m3u8?") || lower.endsWith(".mp4") || lower.contains(".mp4?"))
                    && !AdBlock.isAdHost(candidate)) {
                return candidate;
            }

            idx = endIdx + 1;
        }
        return null;
    }

    /**
     * Index-based Dean Edwards eval(function(p,a,c,k,e,d)...) unpacker.
     * Guaranteed O(N) execution with NO regex backtracking (safe against Dalvik StackOverflow).
     */
    public static String extractFromPackedEval(String html) {
        if (html == null || html.length() == 0) return null;
        int searchIdx = 0;
        while (true) {
            int evalIdx = html.indexOf("eval(function(p,a,c,k,e,", searchIdx);
            if (evalIdx == -1) {
                evalIdx = html.indexOf("eval(function(p,a,c,k,e,d)", searchIdx);
            }
            if (evalIdx == -1) break;

            int splitIdx = html.indexOf(".split('|')", evalIdx);
            if (splitIdx == -1) {
                splitIdx = html.indexOf(".split(\"|\")", evalIdx);
            }
            if (splitIdx == -1) {
                searchIdx = evalIdx + 20;
                continue;
            }

            char quote = html.charAt(splitIdx - 1);
            if (quote != '\'' && quote != '"') {
                searchIdx = splitIdx + 10;
                continue;
            }

            int kStart = -1;
            for (int i = splitIdx - 2; i > evalIdx; i--) {
                if (html.charAt(i) == quote && html.charAt(i - 1) != '\\') {
                    kStart = i + 1;
                    break;
                }
            }
            if (kStart == -1) {
                searchIdx = splitIdx + 10;
                continue;
            }
            String kStr = html.substring(kStart, splitIdx - 1);
            String[] k = kStr.split("\\|", -1);

            int comma2 = -1;
            for (int i = kStart - 2; i > evalIdx; i--) {
                if (html.charAt(i) == ',') {
                    comma2 = i;
                    break;
                }
            }
            if (comma2 == -1) {
                searchIdx = splitIdx + 10;
                continue;
            }

            int comma1 = -1;
            for (int i = comma2 - 1; i > evalIdx; i--) {
                if (html.charAt(i) == ',') {
                    comma1 = i;
                    break;
                }
            }
            if (comma1 == -1) {
                searchIdx = splitIdx + 10;
                continue;
            }

            int comma0 = -1;
            for (int i = comma1 - 1; i > evalIdx; i--) {
                if (html.charAt(i) == ',') {
                    comma0 = i;
                    break;
                }
            }
            if (comma0 == -1) {
                searchIdx = splitIdx + 10;
                continue;
            }

            try {
                int c = Integer.parseInt(html.substring(comma1 + 1, comma2).trim());
                int a = Integer.parseInt(html.substring(comma0 + 1, comma1).trim());

                int pEndQuote = comma0 - 1;
                while (pEndQuote > evalIdx && Character.isWhitespace(html.charAt(pEndQuote))) pEndQuote--;
                char pQuote = html.charAt(pEndQuote);
                if (pQuote == '\'' || pQuote == '"') {
                    int pStart = -1;
                    for (int i = pEndQuote - 1; i > evalIdx; i--) {
                        if (html.charAt(i) == pQuote && html.charAt(i - 1) != '\\') {
                            int paren = i - 1;
                            while (paren > evalIdx && Character.isWhitespace(html.charAt(paren))) paren--;
                            if (paren > evalIdx && html.charAt(paren) == '(') {
                                pStart = i + 1;
                                break;
                            }
                        }
                    }
                    if (pStart != -1 && pEndQuote > pStart) {
                        String p = html.substring(pStart, pEndQuote);
                        String unpacked = unpackDeanEdwards(p, a, c, k);
                        String media = findDirectMedia(unpacked);
                        if (media != null) return media;
                    }
                }
            } catch (Exception e) {
                Log.d(TAG, "Packed eval parse fail: " + e.getMessage());
            }

            searchIdx = splitIdx + 10;
        }
        return null;
    }

    public static String unpackDeanEdwards(String p, int a, int c, String[] k) {
        StringBuilder out = new StringBuilder(p.length() * 2);
        int len = p.length();
        int i = 0;
        while (i < len) {
            char ch = p.charAt(i);
            if (isBase62Char(ch)) {
                int start = i;
                while (i < len && isBase62Char(p.charAt(i))) i++;
                String tok = p.substring(start, i);
                int idx = parseBaseN(tok, a);
                if (idx >= 0 && idx < c && idx < k.length && k[idx] != null && k[idx].length() > 0) {
                    out.append(k[idx]);
                } else {
                    out.append(tok);
                }
            } else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }

    private static boolean isBase62Char(char ch) {
        return (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
    }

    private static int parseBaseN(String tok, int base) {
        int val = 0;
        for (int i = 0; i < tok.length(); i++) {
            char ch = tok.charAt(i);
            int d;
            if (ch >= '0' && ch <= '9') d = ch - '0';
            else if (ch >= 'a' && ch <= 'z') d = 10 + (ch - 'a');
            else if (ch >= 'A' && ch <= 'Z') d = 36 + (ch - 'A');
            else return -1;
            if (d >= base) return -1;
            val = val * base + d;
        }
        return val;
    }

    public static final class QualityVariant {
        public final String label;
        public final String url;
        public final int bandwidth;

        public QualityVariant(String label, String url, int bandwidth) {
            this.label = label;
            this.url = url;
            this.bandwidth = bandwidth;
        }
    }

    public static List<QualityVariant> parseHlsQualities(String masterPlaylistText, String masterUrl) {
        List<QualityVariant> list = new ArrayList<QualityVariant>();
        if (masterPlaylistText == null || !masterPlaylistText.contains("#EXT-X-STREAM-INF")) return list;

        String[] lines = masterPlaylistText.split("\r?\n");
        int lastBandwidth = 0;
        String lastRes = null;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                lastBandwidth = 0;
                lastRes = null;
                String attrs = line.substring("#EXT-X-STREAM-INF:".length());
                String[] parts = attrs.split(",");
                for (String p : parts) {
                    p = p.trim();
                    if (p.startsWith("BANDWIDTH=")) {
                        try { lastBandwidth = Integer.parseInt(p.substring(10)); } catch (Exception ignored) {}
                    } else if (p.startsWith("RESOLUTION=")) {
                        lastRes = p.substring(11);
                    }
                }
            } else if (!line.startsWith("#") && line.length() > 0 && (lastBandwidth > 0 || lastRes != null)) {
                String subUrl = resolveUrl(masterUrl, line);
                String label = formatQualityLabel(lastRes, lastBandwidth);
                list.add(new QualityVariant(label, subUrl, lastBandwidth));
                lastBandwidth = 0;
                lastRes = null;
            }
        }
        java.util.Collections.sort(list, new java.util.Comparator<QualityVariant>() {
            @Override
            public int compare(QualityVariant a, QualityVariant b) {
                return Integer.compare(b.bandwidth, a.bandwidth);
            }
        });
        java.util.List<QualityVariant> dedup = new java.util.ArrayList<QualityVariant>();
        java.util.HashSet<String> seenLabels = new java.util.HashSet<String>();
        for (int i = 0; i < list.size(); i++) {
            QualityVariant qv = list.get(i);
            if (seenLabels.add(qv.label)) {
                dedup.add(qv);
            }
        }
        return dedup;
    }

    public static String formatQualityLabel(String res, int bandwidth) {
        int w = 0, h = 0;
        if (res != null) {
            String clean = res.trim().toLowerCase(java.util.Locale.US);
            int x = clean.indexOf('x');
            if (x > 0) {
                try { w = Integer.parseInt(clean.substring(0, x).replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
                try { h = Integer.parseInt(clean.substring(x + 1).replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
            } else {
                try { h = Integer.parseInt(clean.replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
            }
        }
        if (h <= 0 && bandwidth > 0) {
            if (bandwidth >= 12000000) h = 2160;
            else if (bandwidth >= 6000000) h = 1440;
            else if (bandwidth >= 2800000) h = 1080;
            else if (bandwidth >= 1400000) h = 720;
            else if (bandwidth >= 750000) h = 480;
            else if (bandwidth >= 400000) h = 360;
            else if (bandwidth >= 200000) h = 240;
            else h = 144;
        }
        if (h >= 2000 || w >= 3800) return "4K";
        if (h >= 1350 || w >= 2400) return "2K";
        if (h >= 900  || w >= 1800) return "1080p";
        if (h >= 600  || w >= 1200) return "720p";
        if (h >= 420  || w >= 800)  return "480p";
        if (h >= 300  || w >= 600)  return "360p";
        if (h >= 200  || w >= 400)  return "240p";
        return "144p";
    }

    private static String resolveUrl(String baseUrl, String relativeOrAbsolute) {
        if (relativeOrAbsolute.startsWith("http://") || relativeOrAbsolute.startsWith("https://")) {
            return relativeOrAbsolute;
        }
        try {
            java.net.URL base = new java.net.URL(baseUrl);
            return new java.net.URL(base, relativeOrAbsolute).toString();
        } catch (Exception e) {
            return relativeOrAbsolute;
        }
    }
}
