package com.jac.cast;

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

    private static final Pattern URI_ATTR_PATTERN = Pattern.compile("URI=\"([^\"]+)\"");

    private HlsRewriter() {}

    public static String rewrite(String playlistText, String finalPlaylistUrl, String proxyBaseUrl, String token)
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
        boolean nextLineIsVariant = false;

        for (int i = 0; i < lines.length; i++) {
            String rawLine = lines[i];
            String trimmed = rawLine.trim();

            if (trimmed.isEmpty()) {
                out.append('\n');
                continue;
            }

            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    nextLineIsVariant = true;
                    out.append(trimmed).append('\n');
                } else if (trimmed.startsWith("#EXT-X-KEY") || trimmed.startsWith("#EXT-X-MEDIA")) {
                    boolean asPlaylist = trimmed.startsWith("#EXT-X-MEDIA");
                    out.append(rewriteUriAttribute(trimmed, baseUri, proxyBaseUrl, token, asPlaylist)).append('\n');
                } else {
                    out.append(trimmed).append('\n');
                }
                continue;
            }

            if (!isMaster && isUnsupportedMediaUri(trimmed)) {
                throw new UnsupportedStreamException("fMP4 (.m4s) HLS segment is not supported on Android 4.4.2");
            }

            String resolved = resolveUri(baseUri, trimmed);
            boolean asPlaylist = isMaster && (nextLineIsVariant || looksLikeM3u8(resolved));
            nextLineIsVariant = false;
            out.append(buildProxyUrl(proxyBaseUrl, token, resolved, asPlaylist)).append('\n');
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
            String line, URI baseUri, String proxyBaseUrl, String token, boolean asPlaylist) {
        Matcher m = URI_ATTR_PATTERN.matcher(line);
        if (!m.find()) return line;

        String rawUri = m.group(1);
        String resolved = resolveUri(baseUri, rawUri);
        String proxied = buildProxyUrl(proxyBaseUrl, token, resolved, asPlaylist || looksLikeM3u8(resolved));
        return line.substring(0, m.start(1)) + proxied + line.substring(m.end(1));
    }

    private static String resolveUri(URI baseUri, String ref) {
        try {
            return baseUri.resolve(ref).toString();
        } catch (Exception e) {
            return ref;
        }
    }

    private static String buildProxyUrl(String proxyBaseUrl, String token, String targetUrl, boolean asPlaylist) {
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
}
