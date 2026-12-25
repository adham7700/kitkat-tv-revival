package com.jac.litebrowser;

import android.net.Uri;
import android.util.Log;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.HttpsURLConnection;

/**
 * Samsung 2022 Tizen YouTube TV RTL (Arabic) engine for Android 4.4.2 KitKat (512 MB RAM).
 * - Renders authentic Samsung BU8500 YouTube Cobalt RTL layout (dir="rtl", 1280x720)
 * - Serves real ytInitialData shelves & Shorts via /jac-yt-api?tab=...
 * - Resolves direct MP4/HLS streams via InnerTube ANDROID + ANDROID_VR + IOS
 */
public final class YouTubeEngine {

    private static final String TAG = "JAC_YT";
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final String ANDROID_UA =
            "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip";
    private static final String VR_UA =
            "com.google.android.apps.youtube.vr.oculus/1.60.19 "
            + "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip";
    private static final String IOS_UA =
            "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";

    private static volatile String cachedVisitorData = null;
    private static final int MAX_VIDEOS_PER_SHELF = 12;

    public static final class VideoItem {
        public final String videoId;
        public final String title;
        public final String channel;
        public final String views;
        public final String published;
        public final String duration;

        VideoItem(String videoId, String title, String channel, String views, String published, String duration) {
            this.videoId = videoId;
            this.title = title;
            this.channel = channel;
            this.views = views;
            this.published = published;
            this.duration = duration;
        }
    }

    public static final class Shelf {
        public final String title;
        public final boolean isShorts;
        public final List<VideoItem> items;

        Shelf(String title, boolean isShorts, List<VideoItem> items) {
            this.title = title;
            this.isShorts = isShorts;
            this.items = items;
        }
    }

    public static final class ResolvedStream {
        public final String url;
        public String audioUrl;
        public final String userAgent;
        public final String format;
        public final List<FetchVSniffer.QualityVariant> qualities;

        ResolvedStream(String url, String userAgent, String format) {
            this(url, userAgent, format, null);
        }

        ResolvedStream(String url, String userAgent, String format, List<FetchVSniffer.QualityVariant> qualities) {
            this.url = url;
            this.userAgent = userAgent;
            this.format = format;
            this.qualities = (qualities != null) ? qualities : new ArrayList<FetchVSniffer.QualityVariant>();
        }
    }

    private YouTubeEngine() {}

    public static boolean isApiUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        return lower.contains("youtube.com/jac-yt-api");
    }

    public static boolean isYouTubePageUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.US);
            if (!host.equals("youtube.com") && !host.equals("www.youtube.com")
                    && !host.equals("m.youtube.com") && !host.equals("youtu.be")) {
                return false;
            }
            String path = uri.getPath();
            if (path == null) path = "/";
            path = path.toLowerCase(Locale.US);
            if (path.startsWith("/jac-yt-api") || path.startsWith("/youtubei/")
                    || path.startsWith("/s/") || path.startsWith("/api/")
                    || path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".png")
                    || path.endsWith(".jpg") || path.endsWith(".webp") || path.endsWith(".ico")) {
                return false;
            }
            return path.equals("") || path.equals("/") || path.startsWith("/results")
                    || path.startsWith("/feed") || path.startsWith("/watch")
                    || path.startsWith("/shorts") || path.startsWith("/channel") || path.startsWith("/@");
        } catch (Exception e) {
            return false;
        }
    }

    public static WebResourceResponse handleApiResponse(String url) {
        String tab = "home";
        String query = "";
        int page = 0;
        try {
            Uri uri = Uri.parse(url);
            String t = uri.getQueryParameter("tab");
            if (t != null && !t.trim().isEmpty()) tab = t.trim().toLowerCase(Locale.US);
            String q = uri.getQueryParameter("q");
            if (q != null) query = q.trim();
            String p = uri.getQueryParameter("page");
            if (p != null && !p.trim().isEmpty()) page = Math.max(0, Integer.parseInt(p.trim()));
        } catch (Exception ignored) {}

        String json = buildShelvesJson(tab, query, page);
        try {
            return new WebResourceResponse("application/json", "utf-8",
                    new ByteArrayInputStream(json.getBytes("UTF-8")));
        } catch (Exception e) {
            return null;
        }
    }

    public static WebResourceResponse renderPageResponse(String requestUrl) {
        String initialQuery = "";
        String initialTab = "home";
        String autoWatchVid = null;
        try {
            Uri uri = Uri.parse(requestUrl);
            String q = uri.getQueryParameter("search_query");
            if (q == null) q = uri.getQueryParameter("q");
            if (q != null && !q.trim().isEmpty()) {
                initialQuery = q.trim();
                initialTab = "search";
            }
            String v = uri.getQueryParameter("v");
            if (v != null && v.length() == 11) {
                autoWatchVid = v;
            }
        } catch (Exception ignored) {}

        String initJson = buildShelvesJson(initialTab, initialQuery);
        String html = buildSamsungTvHtml(initJson, initialTab, initialQuery, autoWatchVid);
        try {
            return new WebResourceResponse("text/html", "utf-8",
                    new ByteArrayInputStream(html.getBytes("UTF-8")));
        } catch (Exception e) {
            return null;
        }
    }

    private static String buildShelvesJson(String tab, String query) {
        return buildShelvesJson(tab, query, 0);
    }

    private static void buildMoreShelves(String tab, String query, int page, List<Shelf> shelves) {
        int idx = Math.max(0, page - 1);
        if ("library".equals(tab) || "history".equals(tab)) {
            return;
        }
        if ("search".equals(tab) && query != null && !query.isEmpty()) {
            String[] mods = new String[]{"2026", "\u062C\u062F\u064A\u062F", "\u0643\u0627\u0645\u0644", "\u0645\u0644\u062E\u0635", "\u0645\u0631\u0627\u062C\u0639\u0629", "hd"};
            String mod = mods[idx % mods.length];
            shelves.add(new Shelf("\u0627\u0644\u0645\u0632\u064A\u062F: " + query + " (" + mod + ")", false, fetchVideos(query + " " + mod, 12, false)));
            return;
        }
        if ("shorts".equals(tab)) {
            String[][] qs = new String[][]{
                {"\u0645\u0642\u0627\u0637\u0639 \u0645\u0636\u062D\u0643\u0629 shorts", "\u0645\u0642\u0627\u0637\u0639 \u0645\u0636\u062D\u0643\u0629 Shorts"},
                {"\u0643\u0631\u0629 \u0642\u062F\u0645 shorts", "\u0643\u0631\u0629 \u0642\u062F\u0645 Shorts"},
                {"\u062A\u0642\u0646\u064A\u0629 \u0648\u0645\u0639\u0644\u0648\u0645\u0627\u062A shorts", "\u062A\u0642\u0646\u064A\u0629 \u0648\u0645\u0639\u0644\u0648\u0645\u0627\u062A Shorts"},
                {"\u0623\u0641\u0644\u0627\u0645 \u0648\u0645\u0633\u0644\u0633\u0644\u0627\u062A shorts", "\u0623\u0641\u0644\u0627\u0645 \u0648\u0645\u0633\u0644\u0633\u0644\u0627\u062A Shorts"},
                {"gaming shorts highlights", "\u0623\u0644\u0639\u0627\u0628 Shorts"},
                {"amazing moments shorts", "\u0644\u062D\u0638\u0627\u062A \u0645\u0645\u064A\u0632\u0629 Shorts"}
            };
            String[] pick = qs[idx % qs.length];
            shelves.add(new Shelf(pick[1], true, fetchVideos(pick[0], 12, true)));
            return;
        }
        String[][] pool;
        if ("music".equals(tab)) {
            pool = new String[][]{
                {"egyptian songs 2026", "\u0623\u063A\u0627\u0646\u064A \u0645\u0635\u0631\u064A\u0629"},
                {"arabic chill acoustic music", "\u0645\u0648\u0633\u064A\u0642\u0649 \u0647\u0627\u062F\u0626\u0629"},
                {"top pop hits 2026", "\u0623\u063A\u0627\u0646\u064A \u0623\u062C\u0646\u0628\u064A\u0629"},
                {"arabic classic songs", "\u0637\u0631\u0628 \u0648\u0643\u0644\u0627\u0633\u064A\u0643\u064A\u0627\u062A"}
            };
        } else if ("sports".equals(tab)) {
            pool = new String[][]{
                {"premier league highlights 2026", "\u0627\u0644\u062F\u0648\u0631\u064A \u0627\u0644\u0625\u0646\u062C\u0644\u064A\u0632\u064A"},
                {"egyptian league football highlights", "\u0627\u0644\u062F\u0648\u0631\u064A \u0627\u0644\u0645\u0635\u0631\u064A"},
                {"la liga goals highlights", "\u0627\u0644\u062F\u0648\u0631\u064A \u0627\u0644\u0625\u0633\u0628\u0627\u0646\u064A"},
                {"football skills goals 2026", "\u0645\u0647\u0627\u0631\u0627\u062A \u0648\u0623\u0647\u062F\u0627\u0641"}
            };
        } else if ("gaming".equals(tab)) {
            pool = new String[][]{
                {"arabic pc gaming reviews 2026", "\u0645\u0631\u0627\u062C\u0639\u0627\u062A \u0623\u0644\u0639\u0627\u0628"},
                {"playstation 5 gameplay arabic", "\u0623\u0644\u0639\u0627\u0628 \u0628\u0644\u0627\u064A\u0633\u062A\u064A\u0634\u0646"},
                {"fc 26 gameplay arabic", "\u0623\u0644\u0639\u0627\u0628 \u0643\u0631\u0629 \u0642\u062F\u0645"},
                {"open world games walkthrough", "\u0623\u0644\u0639\u0627\u0628 \u0639\u0627\u0644\u0645 \u0645\u0641\u062A\u0648\u062D"}
            };
        } else if ("movies".equals(tab)) {
            pool = new String[][]{
                {"\u0645\u0644\u062E\u0635 \u0641\u064A\u0644\u0645 \u0623\u0643\u0634\u0646 2026", "\u0645\u0644\u062E\u0635\u0627\u062A \u0623\u0641\u0644\u0627\u0645 \u0623\u0643\u0634\u0646"},
                {"\u0645\u0644\u062E\u0635 \u0641\u064A\u0644\u0645 \u062E\u064A\u0627\u0644 \u0639\u0644\u0645\u064A", "\u0623\u0641\u0644\u0627\u0645 \u062E\u064A\u0627\u0644 \u0639\u0644\u0645\u064A"},
                {"anime recaps arabic", "\u0645\u0644\u062E\u0635\u0627\u062A \u0623\u0646\u0645\u064A"},
                {"new movie trailers 2026", "\u0625\u0639\u0644\u0627\u0646\u0627\u062A \u0623\u0641\u0644\u0627\u0645 \u062C\u062F\u064A\u062F\u0629"}
            };
        } else if ("news".equals(tab)) {
            pool = new String[][]{
                {"\u062A\u0642\u0627\u0631\u064A\u0631 \u0627\u0642\u062A\u0635\u0627\u062F\u064A\u0629 \u0648\u0639\u0627\u0644\u0645\u064A\u0629", "\u0627\u0642\u062A\u0635\u0627\u062F \u0648\u0623\u062E\u0628\u0627\u0631"},
                {"\u0648\u062B\u0627\u0626\u0642\u064A \u0627\u0644\u062C\u0632\u064A\u0631\u0629 \u0623\u0648 \u0627\u0644\u0639\u0631\u0628\u064A\u0629", "\u0623\u0641\u0644\u0627\u0645 \u0648\u062B\u0627\u0626\u0642\u064A\u0629"}
            };
        } else if ("live".equals(tab)) {
            pool = new String[][]{
                {"live stream arabic sports news", "\u0628\u062B \u0645\u0628\u0627\u0634\u0631 \u0645\u062A\u0646\u0648\u0639"},
                {"lofi hip hop live radio", "\u0631\u0627\u062F\u064A\u0648 \u0648\u0645\u0648\u0633\u064A\u0642\u0649 \u0645\u0628\u0627\u0634\u0631\u0629"}
            };
        } else {
            pool = new String[][]{
                {"\u062A\u0642\u0646\u064A\u0629 \u0648\u0645\u0631\u0627\u062C\u0639\u0627\u062A \u0639\u0631\u0628\u064A 2026", "\u062A\u0642\u0646\u064A\u0629 \u0648\u0645\u0631\u0627\u062C\u0639\u0627\u062A"},
                {"\u0648\u062B\u0627\u0626\u0642\u064A \u0639\u0644\u0648\u0645 \u0648\u062A\u0627\u0631\u064A\u062E", "\u0639\u0644\u0648\u0645 \u0648\u062A\u0627\u0631\u064A\u062E"},
                {"\u0645\u0644\u062E\u0635\u0627\u062A \u0623\u0641\u0644\u0627\u0645 \u0648\u0623\u0646\u0645\u064A 2026", "\u0645\u0644\u062E\u0635\u0627\u062A \u0623\u0641\u0644\u0627\u0645 \u0648\u0623\u0646\u0645\u064A"},
                {"\u0645\u0644\u062E\u0635\u0627\u062A \u0643\u0631\u0629 \u0627\u0644\u0642\u062F\u0645 \u0648\u0627\u0644\u0623\u0647\u062F\u0627\u0641", "\u0631\u064A\u0627\u0636\u0629 \u0648\u0643\u0631\u0629 \u0642\u062F\u0645"},
                {"\u0628\u0648\u062F\u0643\u0627\u0633\u062A \u0645\u0635\u0631\u064A \u0648\u0639\u0631\u0628\u064A", "\u0628\u0648\u062F\u0643\u0627\u0633\u062A \u0648\u062D\u0648\u0627\u0631\u0627\u062A"},
                {"\u0623\u0644\u0639\u0627\u0628 \u0648\u062A\u0631\u0641\u064A\u0647 \u0639\u0631\u0628\u064A 2026", "\u0623\u0644\u0639\u0627\u0628 \u0648\u062A\u0631\u0641\u064A\u0647"},
                {"\u0637\u0628\u062E \u0648\u0633\u0641\u0631 \u0648\u0641\u0644\u0648\u062C\u0627\u062A \u0639\u0631\u0628\u064A", "\u0633\u0641\u0631 \u0648\u0641\u0644\u0648\u062C\u0627\u062A"},
                {"\u0633\u064A\u0627\u0631\u0627\u062A \u0648\u0645\u0631\u0627\u062C\u0639\u0627\u062A \u0639\u0631\u0628\u064A", "\u0633\u064A\u0627\u0631\u0627\u062A \u0648\u0645\u062D\u0631\u0643\u0627\u062A"}
            };
        }
        final String[] p1 = pool[(idx * 2) % pool.length];
        final String[] p2 = pool[(idx * 2 + 1) % pool.length];
        final List<VideoItem> v1 = new ArrayList<VideoItem>();
        final List<VideoItem> v2 = new ArrayList<VideoItem>();
        Thread t1 = new Thread(() -> v1.addAll(fetchVideos(p1[0], 10, false)));
        Thread t2 = new Thread(() -> v2.addAll(fetchVideos(p2[0], 10, false)));
        t1.start(); t2.start();
        try { t1.join(8000); } catch (InterruptedException ignored) {}
        try { t2.join(8000); } catch (InterruptedException ignored) {}
        if (!v1.isEmpty()) shelves.add(new Shelf(p1[1], false, v1));
        if (!v2.isEmpty()) shelves.add(new Shelf(p2[1], false, v2));
    }

    private static String buildShelvesJson(String tab, String query, int page) {
        List<Shelf> shelves = new ArrayList<Shelf>();
        if (page > 0) {
            buildMoreShelves(tab, query, page, shelves);
        } else if ("search".equals(tab) && query != null && !query.isEmpty()) {
            List<VideoItem> list = fetchVideos(query, 16, false);
            shelves.add(new Shelf("نتائج البحث: " + query, false, list));
        } else if ("shorts".equals(tab)) {
            List<VideoItem> s1 = fetchFreshShorts(null, 14);
            Set<String> s1Ids = new HashSet<String>();
            for (int si = 0; si < s1.size(); si++) s1Ids.add(s1.get(si).videoId);
            List<VideoItem> s2 = fetchFreshShorts(s1Ids, 14);
            shelves.add(new Shelf("Shorts", true, s1));
            shelves.add(new Shelf("المزيد من Shorts", true, s2));
        } else if ("music".equals(tab)) {
            shelves.add(new Shelf("موسيقى وأغاني عربية", false, fetchVideos("arabic music hits 2026", 10, false)));
            shelves.add(new Shelf("أشهر الأغاني العالمية", false, fetchVideos("top global music hits", 10, false)));
        } else if ("live".equals(tab)) {
            shelves.add(new Shelf("بث مباشر الآن", false, fetchVideos("arabic live news stream", 10, false)));
            shelves.add(new Shelf("قنوات وأحداث مباشرة", false, fetchVideos("live stream music gaming", 10, false)));
        } else if ("gaming".equals(tab)) {
            shelves.add(new Shelf("ألعاب الفيديو", false, fetchVideos("arabic gaming gameplay 2026", 10, false)));
            shelves.add(new Shelf("أشهر مقاطع الألعاب", false, fetchVideos("top gaming highlights", 10, false)));
        } else if ("sports".equals(tab)) {
            shelves.add(new Shelf("ملخصات كرة القدم والرياضة", false, fetchVideos("football highlights 2026 arabic", 10, false)));
            shelves.add(new Shelf("أهداف ومباريات", false, fetchVideos("champions league highlights", 10, false)));
        } else if ("news".equals(tab)) {
            shelves.add(new Shelf("الأخبار العاجلة", false, fetchVideos("arabic world news", 10, false)));
            shelves.add(new Shelf("وثائقيات وتقارير", false, fetchVideos("arabic documentary 2026", 10, false)));
        } else if ("movies".equals(tab)) {
            shelves.add(new Shelf("أفلام ومقاطع سينمائية", false, fetchVideos("full movies arabic sub", 10, false)));
            shelves.add(new Shelf("مراجعات وإعلانات أفلام", false, fetchVideos("movie trailers 2026", 10, false)));
        } else if ("subs".equals(tab)) {
            List<VideoItem> subVids = fetchSignedInBrowse("FEsubscriptions", 18, false);
            if (!subVids.isEmpty()) {
                shelves.add(new Shelf("\u0627\u0644\u0627\u0634\u062A\u0631\u0627\u0643\u0627\u062A", false, subVids));
            } else {
                shelves.add(new Shelf("\u0627\u0644\u0627\u0634\u062A\u0631\u0627\u0643\u0627\u062A (\u064A\u0631\u062C\u0649 \u062A\u062D\u062F\u064A\u062B \u0627\u0644\u0643\u0648\u0643\u064A\u0632)", false, fetchVideos("arabic trending 2026", 12, false)));
            }
        } else if ("library".equals(tab) || "history".equals(tab)) {
            List<VideoItem> histVids = fetchSignedInBrowse("FEhistory", 18, false);
            if (!histVids.isEmpty()) {
                shelves.add(new Shelf("\u0633\u062C\u0644 \u0627\u0644\u0645\u0634\u0627\u0647\u062F\u0629", false, histVids));
            }
        } else {
            List<VideoItem> signedHome = fetchSignedInBrowse("FEwhat_to_watch", 14, false);
            if (!signedHome.isEmpty()) {
                shelves.add(new Shelf("\u0627\u0644\u0635\u0641\u062D\u0629 \u0627\u0644\u0631\u0626\u064A\u0633\u064A\u0629", false, signedHome));
                List<VideoItem> shortVids = fetchFreshShorts(null, 14);
                if (!shortVids.isEmpty()) shelves.add(new Shelf("Shorts", true, shortVids));
            } else {
            final List<VideoItem> homeVids = new ArrayList<VideoItem>();
            final List<VideoItem> shortVids = new ArrayList<VideoItem>();
            final List<VideoItem> musicVids = new ArrayList<VideoItem>();
            Thread t1 = new Thread(() -> homeVids.addAll(fetchVideos("\u0628\u0648\u062F\u0643\u0627\u0633\u062A \u0648\u0645\u062D\u062A\u0648\u0649 \u0639\u0631\u0628\u064A \u0645\u062A\u0646\u0648\u0639 2026", 8, false)));
            Thread t2 = new Thread(() -> shortVids.addAll(fetchFreshShorts(null, 14)));
            Thread t3 = new Thread(() -> musicVids.addAll(fetchVideos("arabic songs clips", 8, false)));
            t1.start(); t2.start(); t3.start();
            try { t1.join(8000); } catch (InterruptedException ignored) {}
            try { t2.join(8000); } catch (InterruptedException ignored) {}
            try { t3.join(8000); } catch (InterruptedException ignored) {}
            shelves.add(new Shelf("المقترحات لك", false, homeVids));
            shelves.add(new Shelf("Shorts", true, shortVids));
            shelves.add(new Shelf("موسيقى ومنوعات", false, musicVids));
            }
        }

        try {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < shelves.size(); i++) {
                Shelf s = shelves.get(i);
                if (s.items.isEmpty()) continue;
                JSONObject sj = new JSONObject();
                sj.put("title", s.title);
                sj.put("shorts", s.isShorts);
                JSONArray itemsArr = new JSONArray();
                for (int j = 0; j < s.items.size(); j++) {
                    VideoItem v = s.items.get(j);
                    JSONObject vj = new JSONObject();
                    vj.put("id", v.videoId);
                    vj.put("title", v.title);
                    vj.put("channel", v.channel);
                    vj.put("views", v.views);
                    vj.put("published", v.published);
                    vj.put("duration", v.duration);
                    itemsArr.put(vj);
                }
                sj.put("items", itemsArr);
                arr.put(sj);
            }
            JSONObject root = new JSONObject();
            root.put("shelves", arr);
            return root.toString();
        } catch (Exception e) {
            return "{\"shelves\":[]}";
        }
    }

    public static List<VideoItem> fetchVideos(String query) {
        return fetchVideos(query, MAX_VIDEOS_PER_SHELF, false);
    }

    private static final java.util.Set<String> RECENT_SHORTS_SEEN =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());
    private static final String[] SHORTS_QUERY_POOL = new String[] {
            "\u0645\u0642\u0627\u0637\u0639 \u0645\u0636\u062D\u0643\u0629 shorts",
            "\u0645\u0639\u0644\u0648\u0645\u0627\u062A \u063A\u0631\u064A\u0628\u0629 shorts",
            "\u0643\u0631\u0629 \u0642\u062F\u0645 \u0645\u0647\u0627\u0631\u0627\u062A shorts",
            "\u062A\u0642\u0646\u064A\u0629 \u0648\u0645\u0648\u0628\u0627\u064A\u0644 shorts",
            "\u0623\u0641\u0644\u0627\u0645 \u0648\u0645\u0633\u0644\u0633\u0644\u0627\u062A shorts",
            "\u0623\u0646\u0645\u064A shorts",
            "\u0623\u0644\u0639\u0627\u0628 \u0641\u064A\u062F\u064A\u0648 shorts",
            "\u0633\u064A\u0627\u0631\u0627\u062A \u0648\u0645\u062D\u0631\u0643\u0627\u062A shorts",
            "\u0633\u0641\u0631 \u0648\u0637\u0628\u064A\u0639\u0629 shorts",
            "\u0645\u0648\u0627\u0642\u0641 \u0648\u0645\u0642\u0627\u0644\u0628 \u0639\u0631\u0628\u064A shorts",
            "viral funny shorts 2026",
            "amazing science moments shorts",
            "gaming highlights shorts 2026",
            "trending arabic shorts 2026"
    };

    public static List<VideoItem> fetchFreshShorts(Set<String> excludeIds, int count) {
        List<VideoItem> out = new ArrayList<VideoItem>();
        Set<String> skip = new HashSet<String>();
        if (excludeIds != null) skip.addAll(excludeIds);
        synchronized (RECENT_SHORTS_SEEN) {
            if (RECENT_SHORTS_SEEN.size() > 180) {
                RECENT_SHORTS_SEEN.clear();
            }
            skip.addAll(RECENT_SHORTS_SEEN);
        }
        int start = new java.util.Random().nextInt(SHORTS_QUERY_POOL.length);
        for (int attempt = 0; attempt < 4 && out.size() < count; attempt++) {
            String q = SHORTS_QUERY_POOL[(start + attempt * 3) % SHORTS_QUERY_POOL.length];
            String sp = (attempt < 2) ? "EgIIAw%3D%3D" : null;
            List<VideoItem> batch = fetchVideos(q, 16, true, sp);
            if (batch.size() < 4 && sp != null) {
                batch = fetchVideos(q, 16, true, null);
            }
            java.util.Collections.shuffle(batch);
            for (int i = 0; i < batch.size() && out.size() < count; i++) {
                VideoItem v = batch.get(i);
                if (v != null && v.videoId != null && skip.add(v.videoId)) {
                    out.add(v);
                    RECENT_SHORTS_SEEN.add(v.videoId);
                }
            }
        }
        java.util.Collections.shuffle(out);
        Log.d(TAG, "fetchFreshShorts returned=" + out.size());
        return out;
    }

    public static List<VideoItem> fetchVideos(String query, int limit, boolean shortsOnly) {
        return fetchVideos(query, limit, shortsOnly, null);
    }

    public static List<VideoItem> fetchVideos(String query, int limit, boolean shortsOnly, String spParam) {
        List<VideoItem> results = new ArrayList<VideoItem>();
        HttpURLConnection conn = null;
        try {
            String encoded = URLEncoder.encode(query != null && !query.isEmpty() ? query : "trending", "UTF-8");
            String url = "https://www.youtube.com/results?search_query=" + encoded
                    + ((spParam != null && !spParam.isEmpty()) ? ("&sp=" + spParam) : "");
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(9000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", DESKTOP_UA);
            conn.setRequestProperty("Accept-Language", "ar,en-US;q=0.9,en;q=0.8");
            conn.setRequestProperty("Cookie", "CONSENT=YES+cb.20210328-17-p0.en+FX+678; SOCS=CAI");
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(CssCompatEngine.getKitkatTlsFactory());
                hconn.setHostnameVerifier(CssCompatEngine.PERMISSIVE_VERIFIER);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "fetchVideos HTTP " + code);
                return results;
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(65536);
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > 2 * 1024 * 1024) break;
                out.write(buf, 0, n);
            }
            String html = out.toString("UTF-8");
            updateVisitorDataFromHtml(html);
            String jsonStr = extractYtInitialData(html);
            if (jsonStr == null) {
                Log.w(TAG, "ytInitialData missing len=" + html.length());
                return results;
            }
            JSONObject root = new JSONObject(jsonStr);
            Set<String> seen = new HashSet<String>();
            collectVideoRenderers(root, results, seen, limit, shortsOnly);
            Log.d(TAG, "fetchVideos query=" + query + " shorts=" + shortsOnly + " count=" + results.size());
        } catch (Exception e) {
            Log.e(TAG, "fetchVideos error", e);
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
        return results;
    }

    private static void updateVisitorDataFromHtml(String html) {
        if (html == null) return;
        String[] keys = new String[] { "\"VISITOR_DATA\":\"", "\"visitorData\":\"" };
        for (int k = 0; k < keys.length; k++) {
            int pos = 0;
            while (pos < html.length()) {
                int idx = html.indexOf(keys[k], pos);
                if (idx == -1) break;
                int s = idx + keys[k].length();
                int e = html.indexOf('"', s);
                if (e > s + 5 && e - s < 600) {
                    String cand = html.substring(s, e);
                    if (!cand.contains("\\")) {
                        cachedVisitorData = cand;
                        Log.d(TAG, "visitorData len=" + cand.length());
                        return;
                    }
                }
                pos = (e > s) ? e + 1 : s + 1;
            }
        }
    }

    private static String extractYtInitialData(String html) {
        String[] markers = new String[] {
                "var ytInitialData = ",
                "window[\"ytInitialData\"] = ",
                "ytInitialData = "
        };
        int start = -1;
        for (int i = 0; i < markers.length; i++) {
            int idx = html.indexOf(markers[i]);
            if (idx != -1) {
                start = html.indexOf('{', idx + markers[i].length() - 1);
                break;
            }
        }
        if (start == -1) return null;
        int end = html.indexOf(";</script>", start);
        if (end == -1) {
            end = html.indexOf("</script>", start);
            if (end > start) {
                while (end > start && (html.charAt(end - 1) == ';' || Character.isWhitespace(html.charAt(end - 1)))) {
                    end--;
                }
            }
        }
        if (end <= start) return null;
        return html.substring(start, end);
    }

    private static void collectVideoRenderers(Object node, List<VideoItem> out, Set<String> seen, int limit, boolean shortsOnly) {
        if (node == null || out.size() >= limit) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            if (!shortsOnly && (obj.has("videoRenderer") || obj.has("gridVideoRenderer"))) {
                JSONObject vr = obj.has("videoRenderer") ? obj.optJSONObject("videoRenderer") : obj.optJSONObject("gridVideoRenderer");
                VideoItem item = parseVideoRenderer(vr);
                if (item != null && seen.add(item.videoId)) {
                    out.add(item);
                    if (out.size() >= limit) return;
                }
            } else if (!shortsOnly && obj.has("lockupViewModel")) {
                VideoItem item = parseLockupModel(obj.optJSONObject("lockupViewModel"));
                if (item != null && seen.add(item.videoId)) {
                    out.add(item);
                    if (out.size() >= limit) return;
                }
            } else if (false && obj.has("videoRenderer")) {
                JSONObject vr = obj.optJSONObject("videoRenderer");
                VideoItem item = parseVideoRenderer(vr);
                if (item != null && seen.add(item.videoId)) {
                    out.add(item);
                    if (out.size() >= limit) return;
                }
            } else if (shortsOnly && obj.has("shortsLockupViewModel")) {
                JSONObject sl = obj.optJSONObject("shortsLockupViewModel");
                VideoItem item = parseShortsModel(sl);
                if (item != null && seen.add(item.videoId)) {
                    out.add(item);
                    if (out.size() >= limit) return;
                }
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if ("videoRenderer".equals(k) || "shortsLockupViewModel".equals(k)) continue;
                collectVideoRenderers(obj.opt(k), out, seen, limit, shortsOnly);
                if (out.size() >= limit) return;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                collectVideoRenderers(arr.opt(i), out, seen, limit, shortsOnly);
                if (out.size() >= limit) return;
            }
        }
    }

    private static volatile String cachedCookieStr = null;
    private static volatile long cachedCookieMtime = -1L;
    private static final String[] COOKIE_PATHS = new String[] {
            "/data/data/com.jac.litebrowser/files/yt_cookies.txt",
            "/sdcard/yt_cookies.txt"
    };

    private static String loadUserCookies() {
        for (int i = 0; i < COOKIE_PATHS.length; i++) {
            File f = new File(COOKIE_PATHS[i]);
            if (f.exists() && f.isFile() && f.length() > 20) {
                long mt = f.lastModified();
                if (cachedCookieStr != null && mt == cachedCookieMtime) return cachedCookieStr;
                FileInputStream fis = null;
                try {
                    fis = new FileInputStream(f);
                    ByteArrayOutputStream baos = new ByteArrayOutputStream((int) f.length());
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
                    String raw = baos.toString("UTF-8").replace("\r", "").replace("\n", "").trim();
                    if (!raw.isEmpty()) {
                        cachedCookieStr = raw;
                        cachedCookieMtime = mt;
                        Log.d(TAG, "Loaded yt_cookies.txt from " + COOKIE_PATHS[i] + " len=" + raw.length());
                        return raw;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Cookie read failed: " + e.getMessage());
                } finally {
                    if (fis != null) try { fis.close(); } catch (Exception ignored) {}
                }
            }
        }
        return null;
    }

    private static String extractCookieVal(String cookies, String name) {
        if (cookies == null) return null;
        String[] parts = cookies.split(";");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            int eq = p.indexOf('=');
            if (eq > 0 && p.substring(0, eq).trim().equals(name)) return p.substring(eq + 1).trim();
        }
        return null;
    }

    private static String buildSapisidAuth(String cookies) {
        String sapisid = extractCookieVal(cookies, "SAPISID");
        if (sapisid == null || sapisid.isEmpty()) sapisid = extractCookieVal(cookies, "__Secure-3PAPISID");
        if (sapisid == null || sapisid.isEmpty()) return null;
        try {
            long ts = System.currentTimeMillis() / 1000L;
            String input = ts + " " + sapisid + " https://www.youtube.com";
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(input.getBytes("UTF-8"));
            StringBuilder hex = new StringBuilder(40);
            for (int i = 0; i < digest.length; i++) hex.append(String.format(Locale.US, "%02x", digest[i] & 0xff));
            String h = hex.toString();
            return "SAPISIDHASH " + ts + "_" + h + " SAPISID1PHASH " + ts + "_" + h + " SAPISID3PHASH " + ts + "_" + h;
        } catch (Exception e) {
            return null;
        }
    }

    private static volatile String cachedAccountName = null;
    private static volatile String cachedAccountAvatar = null;
    private static volatile long cachedProfileMtime = -2L;

    private static void ensureAccountProfile() {
        String cookies = loadUserCookies();
        if (cookies == null) {
            cachedAccountName = null;
            cachedAccountAvatar = null;
            cachedProfileMtime = -1L;
            return;
        }
        if (cachedProfileMtime == cachedCookieMtime && cachedAccountName != null) return;
        String auth = buildSapisidAuth(cookies);
        if (auth == null) return;
        HttpURLConnection conn = null;
        try {
            URL u = new URL("https://www.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false");
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(7000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("User-Agent", DESKTOP_UA);
            conn.setRequestProperty("X-YouTube-Client-Name", "1");
            conn.setRequestProperty("X-YouTube-Client-Version", "2.20260301.00.00");
            conn.setRequestProperty("X-Goog-AuthUser", "0");
            conn.setRequestProperty("Origin", "https://www.youtube.com");
            conn.setRequestProperty("Referer", "https://www.youtube.com/");
            conn.setRequestProperty("Cookie", cookies);
            conn.setRequestProperty("Authorization", auth);
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(CssCompatEngine.getKitkatTlsFactory());
                hconn.setHostnameVerifier(CssCompatEngine.PERMISSIVE_VERIFIER);
            }
            byte[] body = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20260301.00.00\",\"hl\":\"ar\",\"gl\":\"EG\"}}}".getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(body.length);
            OutputStream os = conn.getOutputStream();
            os.write(body);
            os.flush();
            os.close();
            if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                InputStream in = conn.getInputStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                String resp = out.toString("UTF-8");
                String nm = extractSimpleJsonField(resp, "\"accountName\":{\"simpleText\":\"");
                String av = extractSimpleJsonField(resp, "\"accountPhoto\":{\"thumbnails\":[{\"url\":\"");
                if (nm != null && !nm.isEmpty()) {
                    cachedAccountName = nm;
                    cachedAccountAvatar = av;
                    cachedProfileMtime = cachedCookieMtime;
                    Log.d(TAG, "Profile loaded: " + nm);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Profile fetch error: " + e.getMessage());
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        }
    }

    private static String extractSimpleJsonField(String src, String marker) {
        int i = src.indexOf(marker);
        if (i < 0) return null;
        int s = i + marker.length();
        int e = src.indexOf('"', s);
        return (e > s) ? src.substring(s, e) : null;
    }

    private static String buildProfileHtml() {
        ensureAccountProfile();
        String name = (cachedAccountName != null && !cachedAccountName.isEmpty())
                ? cachedAccountName.replace("<", "").replace(">", "")
                : "\u062A\u0633\u062C\u064A\u0644 \u0627\u0644\u062F\u062E\u0648\u0644";
        String avHtml;
        if (cachedAccountAvatar != null && cachedAccountAvatar.startsWith("http")) {
            avHtml = "<img class=\"yt-prof-img\" src=\"" + cachedAccountAvatar + "\">";
        } else {
            avHtml = "<svg class=\"yt-prof-svg\" viewBox=\"0 0 24 24\"><path d=\"M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm0 4c1.93 0 3.5 1.57 3.5 3.5S13.93 13 12 13s-3.5-1.57-3.5-3.5S10.07 6 12 6zm0 14c-2.67 0-5.03-1.35-6.44-3.4.04-2.13 4.29-3.3 6.44-3.3 2.14 0 6.4 1.17 6.44 3.3C17.03 18.65 14.67 20 12 20z\"/></svg>";
        }
        String dot = (cachedAccountName != null) ? "<span class=\"yt-prof-dot\"></span>" : "";
        return "<div class=\"yt-prof\"><div class=\"yt-prof-av\">" + avHtml + dot + "</div><span class=\"lb\">" + name + "</span></div>";
    }

    private static List<VideoItem> fetchSignedInBrowse(String browseId, int limit, boolean shortsOnly) {
        List<VideoItem> results = new ArrayList<VideoItem>();
        String cookies = loadUserCookies();
        if (cookies == null) return results;
        String auth = buildSapisidAuth(cookies);
        if (auth == null) return results;
        HttpURLConnection conn = null;
        try {
            URL u = new URL("https://www.youtube.com/youtubei/v1/browse?prettyPrint=false");
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(9000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("User-Agent", DESKTOP_UA);
            conn.setRequestProperty("X-YouTube-Client-Name", "1");
            conn.setRequestProperty("X-YouTube-Client-Version", "2.20260301.00.00");
            conn.setRequestProperty("X-Goog-AuthUser", "0");
            conn.setRequestProperty("Origin", "https://www.youtube.com");
            conn.setRequestProperty("Referer", "https://www.youtube.com/");
            conn.setRequestProperty("Cookie", cookies);
            conn.setRequestProperty("Authorization", auth);
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(CssCompatEngine.getKitkatTlsFactory());
                hconn.setHostnameVerifier(CssCompatEngine.PERMISSIVE_VERIFIER);
            }
            String payload = "{\"browseId\":\"" + browseId + "\",\"context\":{\"client\":{"
                    + "\"clientName\":\"WEB\",\"clientVersion\":\"2.20260301.00.00\",\"hl\":\"ar\",\"gl\":\"EG\"}}}";
            byte[] body = payload.getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(body.length);
            OutputStream os = conn.getOutputStream();
            os.write(body);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "SignedInBrowse " + browseId + " HTTP " + code);
                return results;
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(65536);
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > 2 * 1024 * 1024) break;
                out.write(buf, 0, n);
            }
            String respStr = out.toString("UTF-8");
            boolean loggedOut = respStr.contains("\"loggedOut\"");
            JSONObject root = new JSONObject(respStr);
            Set<String> seen = new HashSet<String>();
            collectVideoRenderers(root, results, seen, limit, shortsOnly);
            Log.d(TAG, "SignedInBrowse " + browseId + " loggedOut=" + loggedOut + " count=" + results.size());
        } catch (Exception e) {
            Log.e(TAG, "SignedInBrowse " + browseId + " error", e);
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        }
        return results;
    }

    private static VideoItem parseLockupModel(JSONObject lm) {
        if (lm == null) return null;
        String vid = lm.optString("contentId", "");
        if (vid.length() != 11) return null;
        String title = "", channel = "", views = "";
        JSONObject meta = lm.optJSONObject("metadata");
        if (meta != null) {
            JSONObject lmv = meta.optJSONObject("lockupMetadataViewModel");
            if (lmv != null) {
                JSONObject tObj = lmv.optJSONObject("title");
                if (tObj != null) title = tObj.optString("content", "");
                JSONObject mObj = lmv.optJSONObject("metadata");
                if (mObj != null) {
                    JSONObject cmv = mObj.optJSONObject("contentMetadataViewModel");
                    if (cmv != null) {
                        JSONArray rows = cmv.optJSONArray("metadataRows");
                        if (rows != null && rows.length() > 0) {
                            JSONObject r0 = rows.optJSONObject(0);
                            if (r0 != null) {
                                JSONArray parts = r0.optJSONArray("metadataParts");
                                if (parts != null && parts.length() > 0 && parts.optJSONObject(0) != null && parts.optJSONObject(0).optJSONObject("text") != null)
                                    channel = parts.optJSONObject(0).optJSONObject("text").optString("content", "");
                            }
                            if (rows.length() > 1) {
                                JSONObject r1 = rows.optJSONObject(1);
                                if (r1 != null) {
                                    JSONArray parts = r1.optJSONArray("metadataParts");
                                    if (parts != null && parts.length() > 0 && parts.optJSONObject(0) != null && parts.optJSONObject(0).optJSONObject("text") != null)
                                        views = parts.optJSONObject(0).optJSONObject("text").optString("content", "");
                                }
                            }
                        }
                    }
                }
            }
        }
        if (title.isEmpty()) return null;
        return new VideoItem(vid, title, channel, views, "", "");
    }

    private static VideoItem parseShortsModel(JSONObject sl) {
        if (sl == null) return null;
        String vid = "";
        JSONObject onTap = sl.optJSONObject("onTap");
        if (onTap != null) {
            JSONObject cmd = onTap.optJSONObject("innertubeCommand");
            if (cmd != null) {
                JSONObject rwe = cmd.optJSONObject("reelWatchEndpoint");
                if (rwe != null) vid = rwe.optString("videoId", "");
            }
        }
        if (vid.length() != 11) {
            String eid = sl.optString("entityId", "");
            if (eid.startsWith("shorts-shelf-item-") && eid.length() >= 29) {
                vid = eid.substring("shorts-shelf-item-".length(), "shorts-shelf-item-".length() + 11);
            }
        }
        if (vid.length() != 11) return null;
        String title = "";
        JSONObject om = sl.optJSONObject("overlayMetadata");
        if (om != null) {
            JSONObject pt = om.optJSONObject("primaryText");
            if (pt != null) title = pt.optString("content", "");
        }
        String acc = sl.optString("accessibilityText", "");
        if (title.isEmpty() && !acc.isEmpty()) {
            int comma = acc.indexOf(',');
            title = (comma > 0) ? acc.substring(0, comma).trim() : acc;
        }
        if (title.isEmpty()) title = "YouTube Short";
        return new VideoItem(vid, title, "Shorts", "", "", "SHORTS");
    }

    private static VideoItem parseVideoRenderer(JSONObject vr) {
        if (vr == null) return null;
        String vid = vr.optString("videoId", "");
        if (vid.length() != 11) return null;
        String title = readYtText(vr.optJSONObject("title"));
        if (title.isEmpty()) return null;
        String channel = readYtText(vr.optJSONObject("ownerText"));
        if (channel.isEmpty()) channel = readYtText(vr.optJSONObject("longBylineText"));
        String views = readYtText(vr.optJSONObject("shortViewCountText"));
        String published = readYtText(vr.optJSONObject("publishedTimeText"));
        String duration = readYtText(vr.optJSONObject("lengthText"));
        if (duration.isEmpty()) duration = "LIVE";
        return new VideoItem(vid, title, channel, views, published, duration);
    }

    private static String readYtText(JSONObject obj) {
        if (obj == null) return "";
        String simple = obj.optString("simpleText", "");
        if (!simple.isEmpty()) return simple;
        JSONArray runs = obj.optJSONArray("runs");
        if (runs != null && runs.length() > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < runs.length(); i++) {
                JSONObject r = runs.optJSONObject(i);
                if (r != null) sb.append(r.optString("text", ""));
            }
            return sb.toString();
        }
        return "";
    }

    private static String ensureVisitorData(boolean forceRefresh) {
        if (!forceRefresh && cachedVisitorData != null && !cachedVisitorData.isEmpty()) {
            return cachedVisitorData;
        }
        HttpURLConnection conn = null;
        try {
            URL u = new URL("https://www.youtube.com/");
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("User-Agent", DESKTOP_UA);
            conn.setRequestProperty("Cookie", "CONSENT=YES+cb.20210328-17-p0.en+FX+678; SOCS=CAI");
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(CssCompatEngine.getKitkatTlsFactory());
                hconn.setHostnameVerifier(CssCompatEngine.PERMISSIVE_VERIFIER);
            }
            if (conn.getResponseCode() == 200) {
                InputStream in = conn.getInputStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
                byte[] buf = new byte[8192];
                int n, tot = 0;
                while ((n = in.read(buf)) != -1) {
                    tot += n;
                    out.write(buf, 0, n);
                    if (tot > 512 * 1024) break;
                }
                updateVisitorDataFromHtml(out.toString("UTF-8"));
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        }
        return cachedVisitorData;
    }

    public static ResolvedStream resolveStream(String videoId) {
        if (videoId == null || videoId.length() != 11) return null;
        String vd = ensureVisitorData(false);

        ResolvedStream visionStream = queryInnerTube(videoId, vd, "VISIONOS", "0.1", "101",
                "com.google.ios.youtube/0.1 (Apple Vision Pro; U; CPU iOS 2_0 like Mac OS X; en_US)",
                "\"deviceMake\":\"Apple\",\"deviceModel\":\"RealityDevice14,1\",\"osName\":\"visionOS\",\"osVersion\":\"1.3.21O771\"");
        if (visionStream != null) return visionStream;

        ResolvedStream androidStream = queryInnerTube(videoId, vd, "ANDROID", "20.10.38", "3", ANDROID_UA,
                "\"osName\":\"Android\",\"osVersion\":\"14\",\"androidSdkVersion\":34");
        if (androidStream != null) return androidStream;

        // Refresh visitorData up to 3 times if bucket returned fmts=0
        for (int attempt = 0; attempt < 3; attempt++) {
            vd = ensureVisitorData(true);
            androidStream = queryInnerTube(videoId, vd, "ANDROID", "20.10.38", "3", ANDROID_UA,
                    "\"osName\":\"Android\",\"osVersion\":\"14\",\"androidSdkVersion\":34");
            if (androidStream != null) return androidStream;
        }

        ResolvedStream vrStream = queryInnerTube(videoId, vd, "ANDROID_VR", "1.60.19", "28", VR_UA,
                "\"deviceMake\":\"Oculus\",\"deviceModel\":\"Quest 3\",\"osName\":\"Android\",\"osVersion\":\"12L\",\"androidSdkVersion\":32");
        if (vrStream != null) return vrStream;

        return queryInnerTube(videoId, vd, "IOS", "20.10.4", "5", IOS_UA,
                "\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\",\"osName\":\"iPhone\",\"osVersion\":\"18.3.2.22D82\"");
    }

    private static ResolvedStream queryInnerTube(
            String videoId, String visitorData, String clientName, String clientVersion, String clientId, String ua, String extraFields) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false");
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("User-Agent", ua);
            conn.setRequestProperty("X-YouTube-Client-Name", clientId);
            conn.setRequestProperty("X-YouTube-Client-Version", clientVersion);
            if (visitorData != null && !visitorData.isEmpty()) {
                conn.setRequestProperty("X-Goog-Visitor-Id", visitorData);
            }
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(CssCompatEngine.getKitkatTlsFactory());
                hconn.setHostnameVerifier(CssCompatEngine.PERMISSIVE_VERIFIER);
            }

            String vdPart = (visitorData != null && !visitorData.isEmpty())
                    ? "\"visitorData\":\"" + visitorData.replace("\"", "") + "\"," : "";
            String payload = "{\"videoId\":\"" + videoId + "\",\"context\":{\"client\":{"
                    + "\"clientName\":\"" + clientName + "\",\"clientVersion\":\"" + clientVersion + "\","
                    + "\"hl\":\"en\",\"gl\":\"US\"," + vdPart + extraFields
                    + "}},\"contentCheckOk\":true,\"racyCheckOk\":true}";
            byte[] body = payload.getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(body.length);
            OutputStream os = conn.getOutputStream();
            os.write(body);
            os.flush();
            os.close();

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "InnerTube " + clientName + " HTTP " + code);
                return null;
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            JSONObject json = new JSONObject(out.toString("UTF-8"));
            JSONObject sd = json.optJSONObject("streamingData");
            if (sd == null) {
                Log.w(TAG, "InnerTube " + clientName + " missing streamingData status="
                        + json.optJSONObject("playabilityStatus"));
                return null;
            }

            JSONArray fmts = sd.optJSONArray("formats");
            int fmtCount = (fmts != null) ? fmts.length() : 0;
            Log.d(TAG, "InnerTube " + clientName + " status="
                    + (json.optJSONObject("playabilityStatus") != null ? json.optJSONObject("playabilityStatus").optString("status") : "?")
                    + " fmts=" + fmtCount + " hasHls=" + sd.has("hlsManifestUrl"));
            if (fmts != null) {
                String bestUrl = null;
                int bestHeight = -1;
                List<FetchVSniffer.QualityVariant> qList = new ArrayList<FetchVSniffer.QualityVariant>();
                for (int i = 0; i < fmts.length(); i++) {
                    JSONObject f = fmts.optJSONObject(i);
                    if (f == null) continue;
                    String furl = f.optString("url", "");
                    if (!furl.startsWith("http")) continue;
                    int h = f.optInt("height", 0);
                    int br = f.optInt("bitrate", h * 1000);
                    String ql = f.optString("qualityLabel", h > 0 ? (h + "p") : "Auto");
                    qList.add(new FetchVSniffer.QualityVariant(ql, furl, br));
                    if (h > bestHeight) {
                        bestHeight = h;
                        bestUrl = furl;
                    }
                }
                if (bestUrl != null) {
                    Log.d(TAG, "Resolved MP4 via " + clientName + " height=" + bestHeight + " qCount=" + qList.size());
                    return new ResolvedStream(bestUrl, ua, "MP4", qList);
                }
            }

            String hls = sd.optString("hlsManifestUrl", "");
            if (hls.startsWith("http") && !hls.contains("/demuxed/1/")) {
                Log.d(TAG, "Resolved HLS via " + clientName);
                return new ResolvedStream(hls, ua, "HLS");
            }

            JSONArray adp = sd.optJSONArray("adaptiveFormats");
            if (adp != null && adp.length() > 0) {
                String bestVid = null;
                java.util.TreeMap<Integer, String> vidByHeight = new java.util.TreeMap<Integer, String>(java.util.Collections.reverseOrder());
                int bestH = -1;
                String bestAud = null;
                int bestAbr = -1;
                for (int i = 0; i < adp.length(); i++) {
                    JSONObject f = adp.optJSONObject(i);
                    if (f == null) continue;
                    String furl = f.optString("url", "");
                    if (!furl.startsWith("http")) continue;
                    String mime = f.optString("mimeType", "").toLowerCase(Locale.US);
                    if (mime.startsWith("video/mp4") && mime.contains("avc1")) {
                        int h = f.optInt("height", 0);
                        if (h > 0) {
                            if (!vidByHeight.containsKey(h)) vidByHeight.put(h, furl);
                            if (h <= 720 && h > bestH) {
                                bestH = h;
                                bestVid = furl;
                            }
                        }
                    } else if (mime.startsWith("audio/mp4")) {
                        int br = f.optInt("bitrate", 0);
                        if (br > bestAbr) {
                            bestAbr = br;
                            bestAud = furl;
                        }
                    }
                }
                if (bestVid != null && bestAud != null) {
                    List<FetchVSniffer.QualityVariant> qList = new ArrayList<FetchVSniffer.QualityVariant>();
                    for (java.util.Map.Entry<Integer, String> entry : vidByHeight.entrySet()) {
                        int qh = entry.getKey();
                        String qLabel = (qh >= 2160) ? "4K" : (qh >= 1440) ? "2K" : (qh + "p");
                        qList.add(new FetchVSniffer.QualityVariant(qLabel, entry.getValue(), qh));
                    }
                    Log.d(TAG, "Resolved ADAPTIVE via " + clientName + " height=" + bestH + "p + audio qualities=" + qList.size());
                    ResolvedStream rs = new ResolvedStream(bestVid, ua, "ADAPTIVE_" + bestH + "p", qList);
                    rs.audioUrl = bestAud;
                    return rs;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "InnerTube " + clientName + " failed", e);
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private static String buildSamsungTvHtml(String initJson, String initTab, String initQuery, String autoWatchVid) {
        String safeJson = initJson.replace("</", "<\\/");
        String safeTab = escJs(initTab);
        String safeQuery = escJs(initQuery);
        String safeWatch = (autoWatchVid != null && autoWatchVid.length() == 11) ? autoWatchVid : "";

        return "<!DOCTYPE html><html dir=\"rtl\" lang=\"ar\"><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=1280, initial-scale=1\">"
            + "<title>YouTube</title><style>"
            + "*{box-sizing:border-box;margin:0;padding:0;-webkit-tap-highlight-color:transparent}"
            + "html,body{width:1280px;height:720px;overflow:hidden;background:#121212;color:#f1f1f1;font-family:Arial,sans-serif;direction:rtl}"
            // Top bar: category pills + YouTube logo
            + ".yt-top{position:fixed;top:0;right:104px;left:44px;height:80px;padding-top:16px;background:rgba(18,18,18,0.96);z-index:50;display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;-webkit-justify-content:space-between;justify-content:space-between;-webkit-transition:-webkit-transform 180ms ease-out;transition:transform 180ms ease-out}"
            + ".yt-top.hide{-webkit-transform:translate3d(0,-88px,0);transform:translate3d(0,-88px,0)}"
            + ".yt-cats{display:-webkit-flex;display:flex;-webkit-flex-direction:row;flex-direction:row;-webkit-align-items:center;align-items:center}"
            + ".yt-cat{padding:8px 18px;margin-left:12px;border-radius:20px;background:#242424;color:#cccccc;font-size:16px;font-weight:bold;border:3px solid transparent;cursor:pointer;white-space:nowrap;-webkit-transition:-webkit-transform 140ms ease-out,background-color 140ms ease-out;transition:transform 140ms ease-out,background-color 140ms ease-out}"
            + ".yt-cat.act{background:#f1f1f1;color:#0f0f0f}"
            + ".yt-cat.foc{border:3px solid #ffffff;color:#ffffff;background:#353535;-webkit-transform:scale(1.06);transform:scale(1.06)}"
            + ".yt-cat.act.foc{background:#ffffff;color:#0f0f0f}"
            + ".yt-brand{display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;direction:ltr;flex-shrink:0;-webkit-flex-shrink:0}"
            + ".yt-play-ic{width:36px;height:25px;border-radius:7px;background:#ff0000;color:#fff;font-size:13px;text-align:center;line-height:25px;margin-right:8px}"
            + ".yt-word{font-size:23px;font-weight:bold;letter-spacing:-0.6px;color:#ffffff}"
            // Seamless Right Navigation Rail (collapsed 84px -> expanded 232px on focus)
            + ".yt-side{position:fixed;top:0;right:0;bottom:0;width:84px;background:#121212;z-index:200;padding:48px 0;display:-webkit-flex;display:flex;-webkit-flex-direction:column;flex-direction:column;-webkit-justify-content:center;justify-content:center;-webkit-transition:width 150ms ease-out;transition:width 150ms ease-out}"
            + ".yt-side.exp{width:232px;background:rgba(18,18,18,0.98);box-shadow:-14px 0 36px rgba(0,0,0,0.8)}"
            + ".yt-nav-item{display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;height:52px;margin:6px 14px;padding:0 15px;border-radius:26px;color:#8e8e8e;cursor:pointer;white-space:nowrap;overflow:hidden;border:2px solid transparent;-webkit-transition:background-color 140ms ease-out,color 140ms ease-out;transition:background-color 140ms ease-out,color 140ms ease-out}"
            + ".yt-nav-item svg{width:26px;height:26px;fill:currentColor;flex-shrink:0;-webkit-flex-shrink:0}"
            + ".yt-nav-item .lb{font-size:17px;margin-right:16px;display:none}"
            + ".yt-side.exp .yt-nav-item .lb{display:inline-block}"
            + ".yt-nav-item.act{color:#ffffff;background:#242424;font-weight:bold}"
            + ".yt-nav-item.foc{background:#f1f1f1;color:#0f0f0f;font-weight:bold;border-color:#ffffff}"
            + ".yt-prof{position:absolute;top:20px;left:14px;right:14px;height:48px;display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;padding:0 11px;color:#f1f1f1;white-space:nowrap;overflow:hidden}"
            + ".yt-prof-av{position:relative;width:34px;height:34px;flex-shrink:0;-webkit-flex-shrink:0}"
            + ".yt-prof-img{width:34px;height:34px;border-radius:50%;display:block;border:2px solid #ffffff}"
            + ".yt-prof-svg{width:34px;height:34px;fill:#aaaaaa;display:block}"
            + ".yt-prof-dot{position:absolute;bottom:0;left:0;width:10px;height:10px;border-radius:50%;background:#22c55e;border:2px solid #121212}"
            + ".yt-prof .lb{font-size:16px;font-weight:bold;margin-right:12px;display:none;overflow:hidden;text-overflow:ellipsis}"
            + ".yt-side.exp .yt-prof .lb{display:inline-block}"
            // Search panel
            + ".yt-spanel{display:none;margin:6px 12px 22px 12px}"
            + ".yt-spanel.open{display:block}"
            + ".yt-sbar{display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;margin-bottom:14px}"
            + ".yt-sinput{width:540px;height:48px;border-radius:24px;background:#202020;color:#ffffff;border:3px solid #444444;padding:0 20px;font-size:17px;outline:none;text-align:right}"
            + ".yt-sinput:focus{border-color:#ffffff}"
            + ".yt-sgo{margin-right:12px;height:48px;padding:0 24px;border-radius:24px;background:#f1f1f1;color:#0f0f0f;font-size:16px;font-weight:bold;border:none;cursor:pointer}"
            + ".yt-chips{display:-webkit-flex;display:flex;-webkit-flex-wrap:wrap;flex-wrap:wrap}"
            + ".yt-chip{padding:8px 16px;margin-left:10px;margin-bottom:8px;border-radius:18px;background:#242424;color:#e5e5e5;font-size:14px;cursor:pointer}"
            // Stage: hidden scrollbar, generous padding so scaled focus ring never clips
            + ".yt-stage{position:fixed;top:0;right:104px;left:44px;bottom:14px;overflow-y:auto;overflow-x:hidden;direction:ltr;z-index:10}"
            + ".yt-stage::-webkit-scrollbar{display:none;width:0;height:0}"
            + ".yt-shelves{width:100%;direction:rtl;padding:10px 14px 44px 14px}"
            + ".yt-shelf{width:100%;overflow:visible;margin-bottom:20px}"
            + ".yt-stitle{display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;font-size:20px;font-weight:bold;color:#f1f1f1;margin-bottom:12px;letter-spacing:-0.2px}"
            + ".yt-stitle svg{width:20px;height:20px;fill:#f1f1f1;margin-left:8px;flex-shrink:0;-webkit-flex-shrink:0}"
            + ".yt-row{display:-webkit-flex;display:flex;-webkit-flex-direction:row;flex-direction:row;-webkit-transition:-webkit-transform 160ms ease-out;transition:transform 160ms ease-out}"
            // 16:9 Recommendation Card (336x194 outer -> 324x182 exact 16:9 inner, 3.1 visible)
            + ".yt-card{width:336px;margin-left:24px;flex-shrink:0;-webkit-flex-shrink:0;cursor:pointer;-webkit-user-select:none;user-select:none;opacity:0.82;-webkit-transition:opacity 140ms ease-out;transition:opacity 140ms ease-out}"
            + ".yt-card.foc{opacity:1}"
            + ".yt-tbox{width:336px;height:194px;padding:3px;border-radius:15px;border:3px solid transparent;-webkit-transition:-webkit-transform 140ms ease-out,border-color 140ms ease-out;transition:transform 140ms ease-out,border-color 140ms ease-out}"
            + ".yt-tinner{position:relative;width:100%;height:100%;border-radius:10px;overflow:hidden;background:#1e1e1e}"
            + ".yt-tinner img{width:100%;height:100%;display:block;object-fit:cover;-webkit-user-drag:none;pointer-events:none}"
            + ".yt-card.foc .yt-tbox{border-color:#ffffff;-webkit-transform:scale(1.04);transform:scale(1.04);box-shadow:0 8px 22px rgba(0,0,0,0.65)}"
            + ".yt-dur{position:absolute;right:8px;bottom:8px;background:rgba(0,0,0,0.88);color:#ffffff;font-size:13px;font-weight:bold;padding:3px 7px;border-radius:5px}"
            + ".yt-meta{padding:10px 6px 0 6px}"
            + ".yt-ctitle{font-size:17px;font-weight:bold;line-height:23px;max-height:46px;overflow:hidden;color:#dcdcdc;margin-bottom:4px}"
            + ".yt-card.foc .yt-ctitle{color:#ffffff}"
            + ".yt-csub{font-size:13px;color:#9a9a9a;line-height:18px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}"
            + ".yt-card.foc .yt-csub{color:#cccccc}"
            // Wider 9:16 Shorts Card (196x266 -> ~5 across, matching reference photo)
            + ".yt-scard{width:196px;margin-left:20px;flex-shrink:0;-webkit-flex-shrink:0;cursor:pointer;-webkit-user-select:none;user-select:none;opacity:0.84;-webkit-transition:opacity 140ms ease-out;transition:opacity 140ms ease-out}"
            + ".yt-scard.foc{opacity:1}"
            + ".yt-scard .yt-tbox{width:196px;height:266px;border-radius:15px}"
            + ".yt-scard.foc .yt-tbox{border-color:#ffffff;-webkit-transform:scale(1.04);transform:scale(1.04);box-shadow:0 8px 22px rgba(0,0,0,0.65)}"
            + ".yt-sthumb{width:100%;height:100%;background-color:#1e1e1e;background-size:cover;background-position:center center;background-repeat:no-repeat}"
            + ".yt-sover{position:absolute;left:0;right:0;bottom:0;padding:36px 12px 12px 12px;background:-webkit-linear-gradient(top,rgba(0,0,0,0) 0%,rgba(0,0,0,0.75) 55%,rgba(0,0,0,0.95) 100%);background:linear-gradient(to bottom,rgba(0,0,0,0) 0%,rgba(0,0,0,0.75) 55%,rgba(0,0,0,0.95) 100%)}"
            + ".yt-sover .yt-ctitle{font-size:15px;line-height:20px;max-height:40px;margin-bottom:3px;color:#ffffff}"
            + ".yt-sviews{font-size:12px;color:#cccccc;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}"
            + ".yt-shead{display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;-webkit-justify-content:space-between;justify-content:space-between;margin-bottom:12px}"
            + ".yt-shead .yt-stitle{margin-bottom:0}"
            + ".yt-rbtns{display:-webkit-flex;display:flex;-webkit-align-items:center;align-items:center;flex-shrink:0;-webkit-flex-shrink:0}"
            + ".yt-rbtn{width:38px;height:38px;margin-right:8px;border-radius:19px;background:#262626;color:#f1f1f1;border:2px solid #444444;font-size:22px;line-height:32px;text-align:center;cursor:pointer;-webkit-user-select:none;user-select:none}"
            + ".yt-rbtn:hover,.yt-rbtn:active{background:#f1f1f1;color:#0f0f0f;border-color:#ffffff}"
            + ".yt-more-wrap{text-align:center;padding:18px 0 36px 0}"
            + ".yt-more-btn{display:inline-block;padding:12px 32px;border-radius:24px;background:#262626;color:#f1f1f1;font-size:16px;font-weight:bold;border:2px solid #555555;cursor:pointer}"
            + ".yt-more-btn:hover,.yt-more-btn:active{background:#f1f1f1;color:#0f0f0f;border-color:#ffffff}"
            + ".yt-msg{padding:36px 8px;font-size:18px;color:#aaaaaa}"
            + "</style></head><body>"
            + "<aside id=\"ytSide\" class=\"yt-side\">" + buildProfileHtml() + "<div id=\"ytNav\"></div></aside>"
            + "<header id=\"ytTop\" class=\"yt-top\">"
            + "  <div id=\"ytCats\" class=\"yt-cats\"></div>"
            + "  <div class=\"yt-brand\"><span class=\"yt-play-ic\">&#9654;</span><span class=\"yt-word\">YouTube</span></div>"
            + "</header>"
            + "<main id=\"ytStage\" class=\"yt-stage\"><div style=\"height:84px\"></div>"
            + "  <div id=\"ytSearchPanel\" class=\"yt-spanel\">"
            + "    <div class=\"yt-sbar\">"
            + "      <input id=\"ytSearchIn\" class=\"yt-sinput\" type=\"text\" placeholder=\"\u0627\u0628\u062D\u062B \u0641\u064A \u064A\u0648\u062A\u064A\u0648\u0628...\" value=\"\">"
            + "      <button id=\"ytSearchGo\" class=\"yt-sgo\" type=\"button\">\u0628\u062D\u062B</button>"
            + "    </div>"
            + "    <div id=\"ytSugg\" class=\"yt-chips\"></div>"
            + "  </div>"
            + "  <div id=\"ytShelves\" class=\"yt-shelves\"></div>"
            + "</main>"
            + "<script>"
            + "window.__INIT_DATA=" + safeJson + ";"
            + "window.__INIT_TAB='" + safeTab + "';"
            + "window.__INIT_Q='" + safeQuery + "';"
            + "window.__AUTO_VID='" + safeWatch + "';"
            + "(function(){"
            + "var SVG_SEARCH='<svg viewBox=\"0 0 24 24\"><path d=\"M15.5 14h-.79l-.28-.27A6.47 6.47 0 0016 9.5 6.5 6.5 0 109.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zm-6 0C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z\"/></svg>';"
            + "var SVG_HOME='<svg viewBox=\"0 0 24 24\"><path d=\"M10 20v-6h4v6h5v-8h3L12 3 2 12h3v8z\"/></svg>';"
            + "var SVG_SHORTS='<svg viewBox=\"0 0 24 24\"><path d=\"M17.77 10.32l-1.2-.5L18 9.06c1.84-.96 2.53-3.23 1.56-5.06s-3.24-2.53-5.07-1.56L6 6.94c-1.29.68-2.07 2.04-2 3.49.07 1.42.93 2.67 2.22 3.25.03.01 1.2.5 1.2.5L6 14.93c-1.83.97-2.53 3.24-1.56 5.07.97 1.83 3.24 2.53 5.07 1.56l8.5-4.5c1.29-.68 2.06-2.04 1.99-3.49-.07-1.42-.94-2.68-2.23-3.25zM10 14.65v-5.3L15 12l-5 2.65z\"/></svg>';"
            + "var SVG_SUBS='<svg viewBox=\"0 0 24 24\"><path d=\"M20 8H4V6h16v2zm-2-6H6v2h12V2zm4 10v8c0 1.1-.9 2-2 2H4c-1.1 0-2-.9-2-2v-8c0-1.1.9-2 2-2h16c1.1 0 2 .9 2 2zm-6 4l-6-3.27v6.53L16 16z\"/></svg>';"
            + "var SVG_LIB='<svg viewBox=\"0 0 24 24\"><path d=\"M4 6H2v14c0 1.1.9 2 2 2h14v-2H4V6zm16-4H8c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm-8 12.5v-9l6 4.5-6 4.5z\"/></svg>';"
            + "var TABS=["
            + "  {id:'search',ic:SVG_SEARCH,lb:'\u0627\u0644\u0628\u062D\u062B'},"
            + "  {id:'home',ic:SVG_HOME,lb:'\u0627\u0644\u0631\u0626\u064A\u0633\u064A\u0629'},"
            + "  {id:'shorts',ic:SVG_SHORTS,lb:'Shorts'},"
            + "  {id:'subs',ic:SVG_SUBS,lb:'\u0627\u0644\u0627\u0634\u062A\u0631\u0627\u0643\u0627\u062A'},"
            + "  {id:'library',ic:SVG_LIB,lb:'\u0627\u0644\u0645\u0643\u062A\u0628\u0629'}"
            + "];"
            + "var CATS=["
            + "  {id:'home',lb:'\u0627\u0644\u0643\u0644'},"
            + "  {id:'music',lb:'\u0645\u0648\u0633\u064A\u0642\u0649'},"
            + "  {id:'live',lb:'\u0645\u0628\u0627\u0634\u0631'},"
            + "  {id:'gaming',lb:'\u0623\u0644\u0639\u0627\u0628'},"
            + "  {id:'sports',lb:'\u0631\u064A\u0627\u0636\u0629'},"
            + "  {id:'news',lb:'\u0623\u062E\u0628\u0627\u0631'},"
            + "  {id:'movies',lb:'\u0623\u0641\u0644\u0627\u0645'}"
            + "];"
            + "var SEARCH_SUGG=['\u0623\u063A\u0627\u0646\u064A \u0639\u0631\u0628\u064A\u0629','\u0645\u0644\u062E\u0635\u0627\u062A \u0643\u0631\u0629 \u0627\u0644\u0642\u062F\u0645','\u0642\u0631\u0622\u0646 \u0643\u0631\u064A\u0645','\u0623\u0641\u0644\u0627\u0645 \u0648\u062B\u0627\u0626\u0642\u064A\u0629','\u0643\u0631\u062A\u0648\u0646 \u0623\u0637\u0641\u0627\u0644'];"
            + "var activeTab=window.__INIT_TAB||'home';"
            + "var shelves=(window.__INIT_DATA&&window.__INIT_DATA.shelves)||[];"
            + "var zone='grid',sideIdx=1,catIdx=0,sIdx=0,cIdx=0,colMem={},rowOffsets={},curPage=0,MAX_PAGES=6,loadingMore=false,hasMore=true,seenIds={},lastScrollY=0,topHidden=false,recTimer=null;"
            + "var BLANK_IMG='data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7';"
            + "var topEl=document.getElementById('ytTop');"
            + "var sideEl=document.getElementById('ytSide');var navEl=document.getElementById('ytNav')||sideEl;"
            + "var catsEl=document.getElementById('ytCats');"
            + "var stageEl=document.getElementById('ytStage');"
            + "var shelvesEl=document.getElementById('ytShelves');"
            + "var searchPanel=document.getElementById('ytSearchPanel');"
            + "var searchIn=document.getElementById('ytSearchIn');"
            + "var searchGo=document.getElementById('ytSearchGo');"
            + "var suggEl=document.getElementById('ytSugg');"
            + "if(window.__INIT_Q)searchIn.value=window.__INIT_Q;"
            + "function lsGet(k){try{var v=localStorage.getItem(k);return v?JSON.parse(v):[];}catch(e){return [];}}"
            + "function lsSet(k,arr){try{localStorage.setItem(k,JSON.stringify(arr));}catch(e){}}"
            + "function saveHistory(item){"
            + "  var h=lsGet('jac_yt_hist').filter(function(x){return x.id!==item.id;});"
            + "  h.unshift(item);if(h.length>24)h.length=24;lsSet('jac_yt_hist',h);"
            + "  if(item.channel&&item.channel!=='Shorts'){var sb=lsGet('jac_yt_subs').filter(function(c){return c!==item.channel;});sb.unshift(item.channel);if(sb.length>15)sb.length=15;lsSet('jac_yt_subs',sb);}"
            + "}"
            + "function buildSideOnce(){"
            + "  navEl.innerHTML='';"
            + "  for(var i=0;i<TABS.length;i++){"
            + "    var t=TABS[i];"
            + "    var d=document.createElement('div');"
            + "    d.className='yt-nav-item';"
            + "    d.innerHTML=t.ic+'<span class=\"lb\">'+t.lb+'</span>';"
            + "    d.onclick=(function(idx,tid){return function(){sideIdx=idx;selectTab(tid);};})(i,t.id);"
            + "    navEl.appendChild(d);"
            + "  }"
            + "}"
            + "function syncSide(){"
            + "  if(navEl.children.length!==TABS.length)buildSideOnce();"
            + "  for(var i=0;i<TABS.length;i++){"
            + "    navEl.children[i].className='yt-nav-item'+(activeTab===TABS[i].id?' act':'')+(zone==='side'&&sideIdx===i?' foc':'');"
            + "  }"
            + "  sideEl.className=(zone==='side')?'yt-side exp':'yt-side';"
            + "}"
            + "function buildCatsOnce(){"
            + "  catsEl.innerHTML='';"
            + "  for(var i=0;i<CATS.length;i++){"
            + "    var c=CATS[i];"
            + "    var el=document.createElement('div');"
            + "    el.className='yt-cat';"
            + "    el.textContent=c.lb;"
            + "    el.onclick=(function(idx,cid){return function(){catIdx=idx;activeTab=cid;zone='grid';fetchApi('https://www.youtube.com/jac-yt-api?tab='+encodeURIComponent(cid));syncCats();};})(i,c.id);"
            + "    catsEl.appendChild(el);"
            + "  }"
            + "}"
            + "function syncCats(){"
            + "  if(catsEl.children.length!==CATS.length)buildCatsOnce();"
            + "  for(var i=0;i<CATS.length;i++){"
            + "    catsEl.children[i].className='yt-cat'+(activeTab===CATS[i].id?' act':'')+(zone==='cats'&&catIdx===i?' foc':'');"
            + "  }"
            + "}"
            + "function renderSearchPanel(){"
            + "  searchPanel.className=(activeTab==='search')?'yt-spanel open':'yt-spanel';"
            + "  if(activeTab!=='search')return;"
            + "  suggEl.innerHTML='';"
            + "  for(var q=0;q<SEARCH_SUGG.length;q++){"
            + "    var ch=document.createElement('div');ch.className='yt-chip';ch.textContent=SEARCH_SUGG[q];"
            + "    ch.onclick=(function(txt){return function(){searchIn.value=txt;loadSearch(txt);};})(SEARCH_SUGG[q]);"
            + "    suggEl.appendChild(ch);"
            + "  }"
            + "}"
            + "function syncTopBar(forceShow){"
            + "  if(!topEl||!stageEl)return;"
            + "  var st=stageEl.scrollTop;"
            + "  var hide=topHidden;"
            + "  if(forceShow||zone==='cats'||st<=40){hide=false;}"
            + "  else if(st>lastScrollY+6){hide=true;}"
            + "  else if(st<lastScrollY-14){hide=false;}"
            + "  lastScrollY=st;"
            + "  if(hide!==topHidden){topHidden=hide;topEl.className=hide?'yt-top hide':'yt-top';}"
            + "}"
            + "function recycleOffscreenImages(){"
            + "  if(!shelvesEl)return;"
            + "  var secs=shelvesEl.querySelectorAll('.yt-shelf');"
            + "  for(var i=0;i<secs.length;i++){"
            + "    var sec=secs[i],r=sec.getBoundingClientRect();"
            + "    var off=(r.bottom<-360||r.top>1080);"
            + "    var wasOff=(sec.getAttribute('data-unloaded')==='1');"
            + "    if(off&&!wasOff){"
            + "      sec.setAttribute('data-unloaded','1');"
            + "      var imgs=sec.getElementsByTagName('img');"
            + "      for(var j=0;j<imgs.length;j++){if(imgs[j].getAttribute('data-src'))imgs[j].src=BLANK_IMG;}"
            + "      var ths=sec.querySelectorAll('.yt-sthumb');"
            + "      for(var k=0;k<ths.length;k++){ths[k].style.backgroundImage='none';}"
            + "    }else if(!off&&wasOff){"
            + "      sec.removeAttribute('data-unloaded');"
            + "      var imgs2=sec.getElementsByTagName('img');"
            + "      for(var j2=0;j2<imgs2.length;j2++){var ds=imgs2[j2].getAttribute('data-src');if(ds)imgs2[j2].src=ds;}"
            + "      var ths2=sec.querySelectorAll('.yt-sthumb');"
            + "      for(var k2=0;k2<ths2.length;k2++){var db=ths2[k2].getAttribute('data-bg');if(db)ths2[k2].style.backgroundImage=db;}"
            + "    }"
            + "  }"
            + "}"
            + "function scheduleRecycle(){"
            + "  if(recTimer)return;"
            + "  recTimer=setTimeout(function(){recTimer=null;recycleOffscreenImages();},140);"
            + "}"
            + "function applyRowShift(si,px){"
            + "  var sh=shelves[si];if(!sh)return;"
            + "  var row=document.getElementById('ytRow_'+si);if(!row)return;"
            + "  var step=sh.shorts?216:360;"
            + "  var maxVis=sh.shorts?5:3;"
            + "  var maxShift=Math.max(0,(sh.items.length-maxVis)*step);"
            + "  var cl=Math.max(0,Math.min(maxShift,px));"
            + "  rowOffsets[si]=cl;"
            + "  row.style.webkitTransform='translate3d('+cl+'px,0,0)';"
            + "  row.style.transform='translate3d('+cl+'px,0,0)';"
            + "}"
            + "function scrollRowBy(si,deltaCards){"
            + "  var sh=shelves[si];if(!sh)return;"
            + "  var step=sh.shorts?216:360;"
            + "  applyRowShift(si,(rowOffsets[si]||0)+deltaCards*step);"
            + "}"
            + "function buildShelfDom(sh,si){"
            + "  var sec=document.createElement('div');sec.className='yt-shelf';sec.setAttribute('data-si',String(si));"
            + "  var head=document.createElement('div');head.className='yt-shead';"
            + "  var st=document.createElement('div');st.className='yt-stitle';"
            + "  if(sh.shorts){st.innerHTML=SVG_SHORTS+'<span></span>';st.querySelector('span').textContent=sh.title;}else{st.textContent=sh.title;}"
            + "  head.appendChild(st);"
            + "  var rbtns=document.createElement('div');rbtns.className='yt-rbtns';"
            + "  var bPrev=document.createElement('button');bPrev.type='button';bPrev.className='yt-rbtn';bPrev.innerHTML='&#8250;';"
            + "  bPrev.onclick=(function(idx){return function(ev){ev.stopPropagation();scrollRowBy(idx,-2);};})(si);"
            + "  var bNext=document.createElement('button');bNext.type='button';bNext.className='yt-rbtn';bNext.innerHTML='&#8249;';"
            + "  bNext.onclick=(function(idx){return function(ev){ev.stopPropagation();scrollRowBy(idx,2);};})(si);"
            + "  rbtns.appendChild(bPrev);rbtns.appendChild(bNext);head.appendChild(rbtns);sec.appendChild(head);"
            + "  var row=document.createElement('div');row.className='yt-row';row.id='ytRow_'+si;row.setAttribute('data-si',String(si));"
            + "  for(var ci=0;ci<sh.items.length;ci++){"
            + "    var it=sh.items[ci];seenIds[it.id]=1;"
            + "    var card=document.createElement('div');"
            + "    card.className=(sh.shorts?'yt-scard':'yt-card');"
            + "    card.id='ytCard_'+si+'_'+ci;"
            + "    card.setAttribute('data-vid',it.id);"
            + "    if(sh.shorts){"
            + "      var bg='url(https://i.ytimg.com/vi/'+it.id+'/oar2.jpg),url(https://i.ytimg.com/vi/'+it.id+'/mqdefault.jpg)';"
            + "      card.innerHTML='<div class=\"yt-tbox\"><div class=\"yt-tinner\"><div class=\"yt-sthumb\" data-bg=\"'+bg+'\" style=\"background-image:'+bg+'\"></div><div class=\"yt-sover\"><div class=\"yt-ctitle\"></div><div class=\"yt-sviews\"></div></div></div></div>';"
            + "      card.querySelector('.yt-ctitle').textContent=it.title;"
            + "      card.querySelector('.yt-sviews').textContent=it.views||'';"
            + "    }else{"
            + "      var thumb='https://i.ytimg.com/vi/'+it.id+'/mqdefault.jpg';"
            + "      card.innerHTML='<div class=\"yt-tbox\"><div class=\"yt-tinner\"><img data-src=\"'+thumb+'\" src=\"'+thumb+'\"><span class=\"yt-dur\"></span></div></div><div class=\"yt-meta\"><div class=\"yt-ctitle\"></div><div class=\"yt-csub\"></div></div>';"
            + "      card.querySelector('.yt-dur').textContent=it.duration||'';"
            + "      card.querySelector('.yt-ctitle').textContent=it.title;"
            + "      var sub=it.channel||'';"
            + "      if(it.views)sub+=(sub?' \u2022 ':'')+it.views;"
            + "      if(it.published)sub+=(sub?' \u2022 ':'')+it.published;"
            + "      card.querySelector('.yt-csub').textContent=sub;"
            + "    }"
            + "    card.onclick=(function(shelfIdx,cardIdx){return function(){if(window.__ytDragged){window.__ytDragged=false;return;}sIdx=shelfIdx;cIdx=cardIdx;colMem[shelfIdx]=cardIdx;zone='grid';updateFocus();playCurrent(shelfIdx,cardIdx);};})(si,ci);"
            + "    row.appendChild(card);"
            + "  }"
            + "  sec.appendChild(row);"
            + "  return sec;"
            + "}"
            + "function ensureMoreBtn(){"
            + "  var old=document.getElementById('ytMoreWrap');if(old&&old.parentNode)old.parentNode.removeChild(old);"
            + "  if(!hasMore||curPage>=MAX_PAGES||activeTab==='library'||!shelves||shelves.length===0)return;"
            + "  var w=document.createElement('div');w.id='ytMoreWrap';w.className='yt-more-wrap';"
            + "  var b=document.createElement('button');b.id='ytMoreBtn';b.type='button';b.className='yt-more-btn';"
            + "  b.textContent=loadingMore?'\u062C\u0627\u0631\u064A \u062A\u062D\u0645\u064A\u0644 \u0627\u0644\u0645\u0632\u064A\u062F...':'\u062A\u062D\u0645\u064A\u0644 \u0627\u0644\u0645\u0632\u064A\u062F \u0645\u0646 \u0627\u0644\u0641\u064A\u062F\u064A\u0648\u0647\u0627\u062A';"
            + "  b.onclick=function(){loadMoreShelves();};"
            + "  w.appendChild(b);shelvesEl.appendChild(w);"
            + "}"
            + "function loadMoreShelves(){"
            + "  if(loadingMore||!hasMore||curPage>=MAX_PAGES||activeTab==='library')return;"
            + "  loadingMore=true;"
            + "  var mb=document.getElementById('ytMoreBtn');if(mb)mb.textContent='\u062C\u0627\u0631\u064A \u062A\u062D\u0645\u064A\u0644 \u0627\u0644\u0645\u0632\u064A\u062F...';"
            + "  var nextPage=curPage+1;"
            + "  var url='https://www.youtube.com/jac-yt-api?tab='+encodeURIComponent(activeTab)+'&page='+nextPage;"
            + "  if(activeTab==='search'&&searchIn&&searchIn.value){url+='&q='+encodeURIComponent(searchIn.value.replace(/^\\s+|\\s+$/g,''));}"
            + "  var x=new XMLHttpRequest();"
            + "  x.open('GET',url,true);"
            + "  x.onreadystatechange=function(){"
            + "    if(x.readyState===4){"
            + "      loadingMore=false;"
            + "      if(x.status>=200&&x.status<300){"
            + "        try{"
            + "          var d=JSON.parse(x.responseText);"
            + "          var ns=(d&&d.shelves)||[];"
            + "          var added=0;"
            + "          var wrap=document.getElementById('ytMoreWrap');"
            + "          for(var i=0;i<ns.length;i++){"
            + "            var fresh=[];"
            + "            for(var j=0;j<ns[i].items.length;j++){if(!seenIds[ns[i].items[j].id])fresh.push(ns[i].items[j]);}"
            + "            if(fresh.length>0){"
            + "              ns[i].items=fresh;"
            + "              var newSi=shelves.length;"
            + "              shelves.push(ns[i]);"
            + "              var dom=buildShelfDom(ns[i],newSi);"
            + "              if(wrap&&wrap.parentNode){shelvesEl.insertBefore(dom,wrap);}else{shelvesEl.appendChild(dom);}"
            + "              added++;"
            + "            }"
            + "          }"
            + "          if(added>0){curPage=nextPage;if(curPage>=MAX_PAGES)hasMore=false;}else{hasMore=false;}"
            + "        }catch(e){}"
            + "      }"
            + "      ensureMoreBtn();scheduleRecycle();"
            + "    }"
            + "  };"
            + "  x.send();"
            + "}"
            + "function checkAutoLoadMore(){"
            + "  if(!stageEl||loadingMore||!hasMore||curPage>=MAX_PAGES||activeTab==='library'||!shelves||shelves.length===0)return;"
            + "  if(stageEl.scrollTop+stageEl.clientHeight>=stageEl.scrollHeight-260){loadMoreShelves();}"
            + "}"
            + "function renderShelves(){"
            + "  renderSearchPanel();"
            + "  shelvesEl.innerHTML='';"
            + "  colMem={};rowOffsets={};seenIds={};lastScrollY=0;"
            + "  if(stageEl)stageEl.scrollTop=0;"
            + "  syncTopBar(true);"
            + "  if(!shelves||shelves.length===0){"
            + "    var m=document.createElement('div');m.className='yt-msg';"
            + "    m.textContent=activeTab==='library'?'\u0633\u062C\u0644 \u0627\u0644\u0645\u0634\u0627\u0647\u062F\u0629 \u0641\u0627\u0631\u063A \u062D\u0627\u0644\u064A\u0627\u064B':'\u062C\u0627\u0631\u064A \u062A\u062D\u0645\u064A\u0644 \u0627\u0644\u0641\u064A\u062F\u064A\u0648\u0647\u0627\u062A...';"
            + "    shelvesEl.appendChild(m);updateFocus();return;"
            + "  }"
            + "  for(var si=0;si<shelves.length;si++){"
            + "    shelvesEl.appendChild(buildShelfDom(shelves[si],si));"
            + "  }"
            + "  ensureMoreBtn();"
            + "  updateFocus();"
            + "  scheduleRecycle();"
            + "}"
            + "function updateFocus(){"
            + "  syncSide();"
            + "  syncCats();"
            + "  var allF=document.querySelectorAll('.yt-card.foc,.yt-scard.foc');"
            + "  for(var i=0;i<allF.length;i++){allF[i].className=allF[i].className.replace(' foc','');}"
            + "  if(zone==='cats'){syncTopBar(true);}"
            + "  if(zone==='grid'&&shelves.length>0){"
            + "    if(sIdx>=shelves.length)sIdx=shelves.length-1;"
            + "    if(sIdx<0)sIdx=0;"
            + "    var items=shelves[sIdx].items;"
            + "    if(cIdx>=items.length)cIdx=items.length-1;"
            + "    if(cIdx<0)cIdx=0;"
            + "    colMem[sIdx]=cIdx;"
            + "    var el=document.getElementById('ytCard_'+sIdx+'_'+cIdx);"
            + "    if(el){el.className+=' foc';}"
            + "    var step=shelves[sIdx].shorts?216:360;"
            + "    var maxVisible=shelves[sIdx].shorts?5:3;"
            + "    var shift=cIdx>maxVisible-1?(cIdx-(maxVisible-1))*step:0;"
            + "    applyRowShift(sIdx,shift);"
            + "    var topShift=0;"
            + "    var secs=shelvesEl.querySelectorAll('.yt-shelf');"
            + "    for(var k=0;k<sIdx&&k<secs.length;k++){topShift+=secs[k].offsetHeight+20;}"
            + "    if(stageEl){stageEl.scrollTop=(sIdx>0?topShift+70:0);}"
            + "    syncTopBar(sIdx===0);"
            + "    scheduleRecycle();"
            + "    if(sIdx>=shelves.length-1){loadMoreShelves();}"
            + "  }"
            + "}"
            + "function playCurrent(si,ci){"
            + "  var sh=shelves[si];if(!sh||!sh.items[ci])return;"
            + "  var it=sh.items[ci];saveHistory(it);"
            + "  if(sh.shorts&&window.JACVideoSniffer&&window.JACVideoSniffer.playYouTubeShort){"
            + "    var ids=[];for(var i=0;i<sh.items.length;i++)ids.push(sh.items[i].id);"
            + "    window.JACVideoSniffer.playYouTubeShort(it.id,it.title,ids.join(','),ci);"
            + "  }else if(window.JACVideoSniffer&&window.JACVideoSniffer.playYouTube){"
            + "    window.JACVideoSniffer.playYouTube(it.id,it.title);"
            + "  }"
            + "}"
            + "function fetchApi(url){"
            + "  curPage=0;loadingMore=false;hasMore=(activeTab!=='library');shelves=[];renderShelves();"
            + "  var x=new XMLHttpRequest();"
            + "  x.open('GET',url,true);"
            + "  x.onreadystatechange=function(){"
            + "    if(x.readyState===4&&x.status>=200&&x.status<300){"
            + "      try{var d=JSON.parse(x.responseText);shelves=d.shelves||[];sIdx=0;cIdx=0;renderShelves();}catch(e){}"
            + "    }"
            + "  };"
            + "  x.send();"
            + "}"
            + "function loadSearch(q){"
            + "  if(!q)return;activeTab='search';zone='grid';"
            + "  fetchApi('https://www.youtube.com/jac-yt-api?tab=search&q='+encodeURIComponent(q));"
            + "}"
            + "function selectTab(tid){"
            + "  activeTab=tid;sIdx=0;cIdx=0;"
            + "  if(tid==='search'){zone='search';renderShelves();searchIn.focus();return;}"
            + "  zone='grid';"
            + "  if(tid==='library'||tid==='subs'){fetchApi('https://www.youtube.com/jac-yt-api?tab='+encodeURIComponent(tid));return;}"
            + "  fetchApi('https://www.youtube.com/jac-yt-api?tab='+encodeURIComponent(tid));"
            + "}"
            + "searchGo.onclick=function(){loadSearch(searchIn.value.replace(/^\\s+|\\s+$/g,''));};"
            + "searchIn.onkeydown=function(e){if(e.keyCode===13){e.preventDefault();loadSearch(searchIn.value.replace(/^\\s+|\\s+$/g,''));searchIn.blur();}};"
            + "document.addEventListener('keydown',function(e){"
            + "  var k=e.keyCode;"
            + "  if(document.activeElement===searchIn){"
            + "    if(k===40){e.preventDefault();searchIn.blur();zone='grid';updateFocus();}"
            + "    else if(k===27||k===8){if(!searchIn.value){searchIn.blur();zone='grid';updateFocus();}}"
            + "    return;"
            + "  }"
            + "  if(k===39){"
            + "    e.preventDefault();"
            + "    if(zone==='grid'){if(cIdx>0){cIdx--;}else{zone='side';}}"
            + "    else if(zone==='cats'){if(catIdx>0){catIdx--;}else{zone='side';}}"
            + "    updateFocus();"
            + "  }else if(k===37){"
            + "    e.preventDefault();"
            + "    if(zone==='side'){zone='grid';}"
            + "    else if(zone==='cats'&&catIdx<CATS.length-1){catIdx++;}"
            + "    else if(zone==='grid'&&shelves[sIdx]&&cIdx<shelves[sIdx].items.length-1){cIdx++;}"
            + "    updateFocus();"
            + "  }else if(k===40){"
            + "    e.preventDefault();"
            + "    if(zone==='side'){if(sideIdx<TABS.length-1)sideIdx++;}"
            + "    else if(zone==='cats'){zone='grid';}"
            + "    else if(zone==='grid'){if(sIdx<shelves.length-1){colMem[sIdx]=cIdx;sIdx++;cIdx=(typeof colMem[sIdx]==='number')?colMem[sIdx]:0;}else{loadMoreShelves();}}"
            + "    updateFocus();"
            + "  }else if(k===38){"
            + "    e.preventDefault();"
            + "    if(zone==='side'){if(sideIdx>0)sideIdx--;}"
            + "    else if(zone==='grid'){if(sIdx>0){colMem[sIdx]=cIdx;sIdx--;cIdx=(typeof colMem[sIdx]==='number')?colMem[sIdx]:0;}else{zone='cats';}}"
            + "    updateFocus();"
            + "  }else if(k===13){"
            + "    e.preventDefault();"
            + "    if(zone==='side'){selectTab(TABS[sideIdx].id);}"
            + "    else if(zone==='cats'){activeTab=CATS[catIdx].id;zone='grid';fetchApi('https://www.youtube.com/jac-yt-api?tab='+encodeURIComponent(activeTab));}"
            + "    else if(zone==='grid'){playCurrent(sIdx,cIdx);}"
            + "  }else if(k===27||k===8){"
            + "    if(zone==='side'){e.preventDefault();zone='grid';updateFocus();}"
            + "    else if(sIdx>0||cIdx>0){e.preventDefault();sIdx=0;cIdx=0;updateFocus();}"
            + "  }"
            + "},false);"
            + "if(stageEl){"
            + "  var dragging=false,dragAxis='',dragStartX=0,dragStartY=0,dragStartScroll=0,dragShelfIdx=-1,dragStartRowX=0;window.__ytDragged=false;"
            + "  function findShelfIdx(el){while(el&&el!==document){if(el.getAttribute&&el.getAttribute('data-si')!==null){return parseInt(el.getAttribute('data-si'),10);}el=el.parentNode;}return -1;}"
            + "  function beginDrag(x,y,target){dragging=true;dragAxis='';window.__ytDragged=false;dragStartX=x;dragStartY=y;dragStartScroll=stageEl.scrollTop;dragShelfIdx=findShelfIdx(target);dragStartRowX=(dragShelfIdx>=0?(rowOffsets[dragShelfIdx]||0):0);}"
            + "  function moveDrag(x,y){if(!dragging)return;var dx=x-dragStartX,dy=y-dragStartY;if(!dragAxis&&(Math.abs(dx)>8||Math.abs(dy)>8)){dragAxis=(dragShelfIdx>=0&&Math.abs(dx)>Math.abs(dy))?'x':'y';window.__ytDragged=true;}if(dragAxis==='x'&&dragShelfIdx>=0){applyRowShift(dragShelfIdx,dragStartRowX+dx);}else if(dragAxis==='y'){stageEl.scrollTop=dragStartScroll-dy;syncTopBar(false);scheduleRecycle();checkAutoLoadMore();}}"
            + "  function endDrag(){dragging=false;dragAxis='';syncTopBar(false);scheduleRecycle();checkAutoLoadMore();}"
            + "  stageEl.addEventListener('scroll',function(){syncTopBar(false);scheduleRecycle();checkAutoLoadMore();},false);"
            + "  stageEl.addEventListener('dragstart',function(e){e.preventDefault();},false);"
            + "  stageEl.addEventListener('mousedown',function(e){if(e.button!==0)return;if(e.target&&(e.target.tagName==='INPUT'||e.target.tagName==='BUTTON'))return;e.preventDefault();beginDrag(e.clientX,e.clientY,e.target);},false);"
            + "  document.addEventListener('mousemove',function(e){moveDrag(e.clientX,e.clientY);},false);"
            + "  document.addEventListener('mouseup',endDrag,false);"
            + "  stageEl.addEventListener('mouseleave',endDrag,false);"
            + "  stageEl.addEventListener('touchstart',function(e){if(e.touches&&e.touches.length===1){beginDrag(e.touches[0].clientX,e.touches[0].clientY,e.target);}},false);"
            + "  stageEl.addEventListener('touchmove',function(e){if(e.touches&&e.touches.length===1){e.preventDefault();moveDrag(e.touches[0].clientX,e.touches[0].clientY);}},false);"
            + "  stageEl.addEventListener('touchend',endDrag,false);"
            + "  var hasMW=false;function onWheel(e){if(e.type==='mousewheel'){hasMW=true;}else if(e.type==='wheel'&&hasMW){return;}e.preventDefault();var d=0;if(e.wheelDelta){d=-e.wheelDelta;}else if(e.deltaY){d=e.deltaY;}else if(e.detail){d=e.detail*40;}var si=findShelfIdx(e.target);if(e.shiftKey&&si>=0&&d!==0){scrollRowBy(si,d>0?1:-1);return;}if(d!==0){var allS=shelves.length>0;for(var q=0;q<shelves.length;q++){if(!shelves[q].shorts){allS=false;break;}}if(allS){var now=new Date().getTime();if(now-(window.__ytWT||0)<110){return;}window.__ytWT=now;zone='grid';var n=shelves[sIdx]?shelves[sIdx].items.length:0;if(d>0){if(cIdx<n-1){cIdx++;}else if(sIdx<shelves.length-1){sIdx++;cIdx=0;}else{loadMoreShelves();}}else{if(cIdx>0){cIdx--;}else if(sIdx>0){sIdx--;cIdx=0;}}updateFocus();}else{stageEl.scrollTop+=d;syncTopBar(false);scheduleRecycle();checkAutoLoadMore();}}}document.addEventListener('mousewheel',onWheel,false);document.addEventListener('wheel',onWheel,false);document.addEventListener('DOMMouseScroll',onWheel,false);"
            + "}"
            + "buildSideOnce();buildCatsOnce();renderShelves();"
            + "if(window.__AUTO_VID&&window.JACVideoSniffer&&window.JACVideoSniffer.playYouTube){"
            + "  setTimeout(function(){window.JACVideoSniffer.playYouTube(window.__AUTO_VID,'YouTube Video');},250);"
            + "}"
            + "})();"
            + "</script></body></html>";
    }

    private static String escJs(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("'", "\\'")
                .replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}
