package com.jac.litebrowser;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public final class AdBlock {

    private static final Set<String> BLOCKED_DOMAINS = new HashSet<>(Arrays.asList(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "google-analytics.com", "googletagmanager.com", "googletagservices.com",
            "facebook.net", "connect.facebook.net", "adnxs.com", "adsrvr.org",
            "popads.net", "popcash.net", "propellerads.com", "exoclick.com",
            "juicyads.com", "trafficjunky.net", "mgid.com", "taboola.com",
            "outbrain.com", "revcontent.com", "adsterra.com", "highperformanceformat.com",
            "profitablegate.com", "onclickalgo.com", "acscdn.com", "histats.com",
            "mc.yandex.ru", "hotjar.com", "criteo.com", "rubiconproject.com",
            "pubmatic.com", "openx.net", "amazon-adsystem.com", "scorecardresearch.com",
            "quantserve.com", "zedo.com", "bidvertiser.com", "hilltopads.net",
            "clickadu.com", "monetag.com", "pushame.com", "notifpush.com",
            "quitschemed.com", "accountantflowerrespiration.com", "niobefrogeye.com", "llvpn.com", "aarems.org"
    ));

    private static final String[] EXTRA_PORTAL_AD_HOSTS = new String[] {
            "popads.net", "popcash.net", "propellerads.com", "adsterra.com",
            "exoclick.com", "juicyads.com", "clickadu.com", "hilltopads.net",
            "trafficjunky.net", "doubleclick.net", "googlesyndication.com",
            "googletagmanager.com", "google-analytics.com", "connect.facebook.net",
            "mc.yandex.ru", "histats.com", "cloudflareinsights.com",
            "acscdn.com", "onclickalgo.com", "monetag.com", "realsrv.com",
            "quitschemed.com", "accountantflowerrespiration.com", "niobefrogeye.com", "llvpn.com", "aarems.org"
    };

    private static final String[] BLOCKED_KEYWORDS = {
            "/ads/", "/adserver/", "pagead", "popunder", "popup.js",
            "banner_ad", "doubleclick", "googlesyndication", "prebid", "analytics.js",
            "dnsads.js"
    };

    private static boolean initialized = false;

    private AdBlock() {}

    public static void init(Context ctx) {
        if (initialized) return;
        initialized = true;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(ctx.getAssets().open("adservers.txt")))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim().toLowerCase(Locale.US);
                if (line.isEmpty() || line.startsWith("#")) continue;
                // Handle hosts format ("127.0.0.1 domain.com") or plain hostname list
                int sp = line.lastIndexOf(' ');
                if (sp >= 0) line = line.substring(sp + 1).trim();
                if (!line.isEmpty() && line.contains(".")) {
                    BLOCKED_DOMAINS.add(line);
                }
            }
        } catch (Exception ignored) {
            // Falls back to built-in domains if assets/adservers.txt is missing
        }
    }

    public static int getDomainCount() {
        return BLOCKED_DOMAINS.size();
    }

    // Host-only check: true if the URL belongs to a known ad/tracker domain.
    public static boolean isAdHost(String url) {
        if (url == null) return false;
        String host = Uri.parse(url.toLowerCase(Locale.US)).getHost();
        if (host == null) return false;
        for (String bad : EXTRA_PORTAL_AD_HOSTS) {
            if (host.equals(bad) || host.endsWith("." + bad)) return true;
        }
        String cur = host;
        while (cur.contains(".")) {
            if (BLOCKED_DOMAINS.contains(cur)) return true;
            cur = cur.substring(cur.indexOf('.') + 1);
        }
        return false;
    }

    public static boolean isBlocked(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);

        // 1. Ad domains FIRST (so ad .mp4 videos are blocked, not sniffed)
        if (isAdHost(lower)) return true;

        // 2. Ad URL keywords (unless it's a non-ad video stream)
        if (!isVideoStream(lower)) {
            for (String kw : BLOCKED_KEYWORDS) {
                if (lower.contains(kw)) return true;
            }
        }
        return false;
    }

    public static boolean isVideoStream(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        if (lower.contains(".ts?") || lower.endsWith(".ts")) return false;
        return lower.contains(".m3u8")
                || lower.contains(".mp4")
                || lower.contains(".mpd")
                || lower.contains(".m4v")
                || lower.contains("/manifest.m3u8")
                || lower.contains("mime=video");
    }
}
