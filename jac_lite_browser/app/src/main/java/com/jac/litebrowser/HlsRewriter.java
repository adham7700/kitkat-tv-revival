package com.jac.litebrowser;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structured HLS (.m3u8) playlist parser and localhost-proxy rewriter for Android 4.4.2.
 * Supports master playlists and TS-based media playlists; rejects fMP4 (.m4s / #EXT-X-MAP)
 * and unplayable audio-only/non-TS playlists cleanly.
 */
public final class HlsRewriter {

    public static final class UnsupportedStreamException extends Exception {
        public UnsupportedStreamException(String message) {
            super(message);
        }
    }

    public interface UrlShortener {
        String shorten(String targetUrl, boolean asPlaylist);
    }

    private static final Pattern URI_ATTR_PATTERN = Pattern.compile("URI=\"([^\"]+)\"");

    private HlsRewriter() {}

    public static String rewrite(String playlistText, String finalPlaylistUrl, String proxyBaseUrl, String token)
            throws UnsupportedStreamException {
        return rewrite(playlistText, finalPlaylistUrl, proxyBaseUrl, token, null);
    }

    public static String rewrite(String playlistText, String finalPlaylistUrl, String proxyBaseUrl, String token,
            UrlShortener shortener)
            throws UnsupportedStreamException {
        if (playlistText == null || playlistText.trim().isEmpty()) {
            throw new UnsupportedStreamException("Empty HLS playlist");
        }

        URI baseUri;
        try {
            baseUri = new URI(finalPlaylistUrl);
        } catch (URISyntaxException e) {
            throw new UnsupportedStreamException("Invalid playlist URL: " + finalPlaylistUrl);
        }
        String baseDir = extractBaseDir(finalPlaylistUrl);

        String normalized = playlistText.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n");

        boolean isMaster = false;
        int playableVariants = 0;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                isMaster = true;
                String nextUri = findNextUriLine(lines, i + 1);
                if (nextUri != null && !isUnsupportedMediaUri(nextUri)) {
                    playableVariants++;
                }
            } else if (trimmed.startsWith("#EXT-X-MAP")) {
                throw new UnsupportedStreamException("fMP4 (#EXT-X-MAP) HLS is not supported on Android 4.4.2");
            }
        }

        if (isMaster && playableVariants == 0) {
            throw new UnsupportedStreamException("No playable muxed TS variant found in master playlist");
        }

        StringBuilder out = new StringBuilder(normalized.length() + 1024);
        boolean hasLe720p = false;
        if (isMaster) {
            for (int i = 0; i < lines.length; i++) {
                String t = lines[i].trim();
                if (t.startsWith("#EXT-X-STREAM-INF") && !isOver720pStreamInf(t)) {
                    hasLe720p = true;
                    break;
                }
            }
        }
        java.util.List<String[]> masterVariants = isMaster ? new java.util.ArrayList<String[]>() : null;
        String pendingVariantInf = null;
        boolean skipNextVariantUri = false;

        for (int i = 0; i < lines.length; i++) {
            String rawLine = lines[i];
            String trimmed = rawLine.trim();

            if (trimmed.isEmpty()) {
                if (!isMaster) out.append('\n');
                continue;
            }

            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    if (hasLe720p && isOver720pStreamInf(trimmed)) {
                        skipNextVariantUri = true;
                        pendingVariantInf = null;
                    } else {
                        skipNextVariantUri = false;
                        pendingVariantInf = trimmed;
                    }
                } else if (trimmed.startsWith("#EXT-X-KEY") || trimmed.startsWith("#EXT-X-MEDIA")) {
                    boolean asPlaylist = trimmed.startsWith("#EXT-X-MEDIA");
                    out.append(rewriteUriAttribute(trimmed, baseUri, proxyBaseUrl, token, asPlaylist, shortener)).append('\n');
                } else {
                    out.append(trimmed).append('\n');
                }
                continue;
            }

            if (!isMaster && isUnsupportedMediaUri(trimmed)) {
                throw new UnsupportedStreamException("fMP4 (.m4s) HLS segment is not supported on Android 4.4.2");
            }

            if (skipNextVariantUri) {
                skipNextVariantUri = false;
                continue;
            }

            String resolved = resolveUriFast(baseUri, baseDir, trimmed);
            boolean asPlaylist = isMaster && (pendingVariantInf != null || looksLikeM3u8(resolved));
            String proxied = buildProxyUrl(proxyBaseUrl, token, resolved, asPlaylist, shortener);
            if (isMaster && pendingVariantInf != null) {
                masterVariants.add(new String[]{pendingVariantInf, proxied, String.valueOf(extractVariantScore(pendingVariantInf))});
                pendingVariantInf = null;
            } else {
                out.append(proxied).append('\n');
            }
        }

        if (isMaster && masterVariants != null) {
            java.util.Collections.sort(masterVariants, new java.util.Comparator<String[]>() {
                @Override
                public int compare(String[] a, String[] b) {
                    return Long.compare(Long.parseLong(b[2]), Long.parseLong(a[2]));
                }
            });
            for (int i = 0; i < masterVariants.size(); i++) {
                String[] v = masterVariants.get(i);
                out.append(v[0]).append('\n').append(v[1]).append('\n');
            }
        }

        return out.toString();
    }

    private static String findNextUriLine(String[] lines, int startIndex) {
        for (int i = startIndex; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            return t;
        }
        return null;
    }

    private static String rewriteUriAttribute(
            String line, URI baseUri, String proxyBaseUrl, String token, boolean asPlaylist, UrlShortener shortener) {
        Matcher m = URI_ATTR_PATTERN.matcher(line);
        if (!m.find()) return line;

        String rawUri = m.group(1);
        String resolved = resolveUri(baseUri, rawUri);
        String proxied = buildProxyUrl(proxyBaseUrl, token, resolved, asPlaylist || looksLikeM3u8(resolved), shortener);
        return line.substring(0, m.start(1)) + proxied + line.substring(m.end(1));
    }

    private static String extractBaseDir(String url) {
        int q = url.indexOf('?');
        String noQ = (q >= 0) ? url.substring(0, q) : url;
        int lastSlash = noQ.lastIndexOf('/');
        return (lastSlash >= 0) ? noQ.substring(0, lastSlash + 1) : noQ;
    }

    private static String resolveUriFast(URI baseUri, String baseDir, String ref) {
        if (ref.startsWith("http://") || ref.startsWith("https://")) {
            return ref;
        }
        if (baseDir != null && !ref.startsWith("/") && !ref.startsWith(".")) {
            return baseDir + ref;
        }
        return resolveUri(baseUri, ref);
    }

    private static String resolveUri(URI baseUri, String ref) {
        try {
            return baseUri.resolve(ref).toString();
        } catch (Exception e) {
            return ref;
        }
    }

    private static String buildProxyUrl(
            String proxyBaseUrl, String token, String targetUrl, boolean asPlaylist, UrlShortener shortener) {
        if (shortener != null) {
            return shortener.shorten(targetUrl, asPlaylist);
        }
        String route = asPlaylist ? "playlist.m3u8" : "media";
        try {
            return proxyBaseUrl + "/proxy/" + token + "/" + route
                    + "?url=" + URLEncoder.encode(targetUrl, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return proxyBaseUrl + "/proxy/" + token + "/" + route + "?url=" + targetUrl;
        }
    }

    private static boolean isUnsupportedMediaUri(String uri) {
        String lower = uri.toLowerCase(Locale.US);
        int q = lower.indexOf('?');
        String path = (q >= 0) ? lower.substring(0, q) : lower;
        return path.endsWith(".m4s") || path.endsWith(".mpd");
    }

    private static boolean looksLikeM3u8(String uri) {
        String lower = uri.toLowerCase(Locale.US);
        int q = lower.indexOf('?');
        String path = (q >= 0) ? lower.substring(0, q) : lower;
        return path.endsWith(".m3u8");
    }

    private static long extractVariantScore(String line) {
        String upper = line.toUpperCase(Locale.US);
        long score = 0L;
        int rIdx = upper.indexOf("RESOLUTION=");
        if (rIdx >= 0) {
            String rest = upper.substring(rIdx + 11);
            int comma = rest.indexOf(',');
            if (comma >= 0) rest = rest.substring(0, comma);
            int x = rest.indexOf('X');
            if (x > 0) {
                try {
                    int h = Integer.parseInt(rest.substring(x + 1).replaceAll("[^0-9]", ""));
                    score += (long) h * 100000L;
                } catch (Exception ignored) {}
            }
        }
        int bIdx = upper.indexOf("BANDWIDTH=");
        if (bIdx >= 0) {
            String rest = upper.substring(bIdx + 10);
            int comma = rest.indexOf(',');
            if (comma >= 0) rest = rest.substring(0, comma);
            try {
                long bw = Long.parseLong(rest.replaceAll("[^0-9]", ""));
                score += bw / 100L;
            } catch (Exception ignored) {}
        }
        return score;
    }

    private static boolean isOver720pStreamInf(String line) {
        String upper = line.toUpperCase(Locale.US);
        int rIdx = upper.indexOf("RESOLUTION=");
        if (rIdx >= 0) {
            String rest = upper.substring(rIdx + 11);
            int comma = rest.indexOf(',');
            if (comma >= 0) rest = rest.substring(0, comma);
            int x = rest.indexOf('X');
            if (x > 0) {
                try {
                    int w = Integer.parseInt(rest.substring(0, x).replaceAll("[^0-9]", ""));
                    int h = Integer.parseInt(rest.substring(x + 1).replaceAll("[^0-9]", ""));
                    return h > 760 || w > 1360;
                } catch (Exception ignored) {}
            }
        }
        int bIdx = upper.indexOf("BANDWIDTH=");
        if (bIdx >= 0) {
            String rest = upper.substring(bIdx + 10);
            int comma = rest.indexOf(',');
            if (comma >= 0) rest = rest.substring(0, comma);
            try {
                int bw = Integer.parseInt(rest.replaceAll("[^0-9]", ""));
                return bw >= 2800000;
            } catch (Exception ignored) {}
        }
        return false;
    }
}