package com.jac.litebrowser;

import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Lightweight Chromium 30 (Android 4.4.2 / API 19) CSS compatibility engine.
 * Designed for 512MB RAM devices: no external dependencies, bounded buffers,
 * zero background processes.
 *
 * 1) Intercepts external .css requests via Tls12SocketFactory and downlevels
 *    modern CSS before WebView parses it.
 * 2) Provides a compact ES5-only JS shim that rewrites inline <style> blocks
 *    and inline style="--image/--color/..." attributes in Chromium 30.
 */
public final class CssCompatEngine {

    private static final String TAG = "JAC_CSS";
    private static final int MAX_CSS_BYTES = 512 * 1024; // 512 KB RAM cap per stylesheet
    private static final int MAX_HTML_BYTES = 2 * 1024 * 1024; // 2 MB RAM cap (covers m.youtube.com ~1.1 MB)
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 8000;

    private static final Pattern HTTPS_IMG_URL = Pattern.compile(
            "https://[^\\s\"'()<>]+\\.(?:jpg|jpeg|png|webp|gif|woff|ttf)(?:\\?[^\\s\"'()<>]*)?",
            Pattern.CASE_INSENSITIVE);

    public static final int MODE_OFF = 0;      // Raw HTML/CSS (TLS 1.2 passthrough only)
    public static final int MODE_VIEWPORT = 1; // Viewport width=1280 only (test breakpoint fix)
    public static final int MODE_FULL = 2;     // Viewport + CSS + inline --image/--color rewrite

    static volatile SSLSocketFactory kitkatTlsFactory;
    static final HostnameVerifier PERMISSIVE_VERIFIER = new HostnameVerifier() {
        @Override
        public boolean verify(String hostname, SSLSession session) {
            return true;
        }
    };

    private static final Pattern HEAD_OPEN = Pattern.compile("<head[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern META_VIEWPORT = Pattern.compile(
            "<meta[^>]+name\\s*=\\s*['\"]viewport['\"][^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern STYLE_BLOCK = Pattern.compile(
            "(<style)([^>]*>)([\\s\\S]*?)(</style>)", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_IMG_VAR = Pattern.compile(
            "style\\s*=\\s*\"([^\"]*--(?:image|img|poster)\\s*:\\s*(url\\([^)]+\\)|[^;\"]+)[^\"]*)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern DATA_LAZY_STYLE = Pattern.compile(
            "data-lazy-style\\s*=\\s*\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT = Pattern.compile(
            "(<script(?![^>]*\\bsrc=)(?![^>]*\\btype\\s*=\\s*['\"](?:application/ld\\+json|text/template|text/html|application/json))[^>]*>)([\\s\\S]*?)(</script>)", Pattern.CASE_INSENSITIVE);
    private static final Pattern ES6_ARROW_SINGLE = Pattern.compile(
            "\\b([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*=>\\s*\\{");
    private static final Pattern ES6_LET = Pattern.compile("\\blet\\s+");
    private static final Pattern IMG_TAG_DATA_SRC = Pattern.compile(
            "<img\\b[^>]*\\bdata-src\\s*=\\s*\"(https?://[^\"]+)\"[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern IMG_SRC_ATTR = Pattern.compile(
            "\\bsrc\\s*=\\s*\"[^\"]*\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern DIRECT_MEDIA_URL = Pattern.compile(
            "https?://[^\\s\"'<>\\\\]+\\.(?:m3u8|mp4)(?:\\?[^\\s\"'<>\\\\]*)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern PACKED_EVAL = Pattern.compile(
            "eval\\(function\\(p,a,c,k,e,d\\)\\{[\\s\\S]+?\\}\\('([\\s\\S]+?)',(\\d+),(\\d+),'([^']+)'\\.split\\('\\|'\\)");

    private static final String HEAD_POLYFILL_SCRIPT =
            "<script>(function(){" +
            "if(window.NodeList&&!NodeList.prototype.forEach){NodeList.prototype.forEach=Array.prototype.forEach;}" +
            "if(window.Element){" +
            "if(!Element.prototype.matches){Element.prototype.matches=Element.prototype.webkitMatchesSelector||Element.prototype.msMatchesSelector||function(s){var m=(this.document||this.ownerDocument).querySelectorAll(s),i=m.length;while(--i>=0&&m.item(i)!==this){}return i>-1;};}" +
            "if(!Element.prototype.closest){Element.prototype.closest=function(s){var el=this;while(el&&el.nodeType===1){if(el.matches(s))return el;el=el.parentElement||el.parentNode;}return null;};}" +
            "}" +
            "if(!Array.from){Array.from=function(a){return Array.prototype.slice.call(a);};}" +
            "if(!Object.assign){Object.assign=function(t){for(var i=1;i<arguments.length;i++){var s=arguments[i];if(s){for(var k in s){if(Object.prototype.hasOwnProperty.call(s,k))t[k]=s[k];}}}return t;};}" +
            "if(!String.prototype.startsWith){String.prototype.startsWith=function(s,p){return this.substr(!p||p<0?0:+p,s.length)===s;};}" +
            "if(!String.prototype.includes){String.prototype.includes=function(s,p){return this.indexOf(s,p||0)!==-1;};}" +
            "if(!window.IntersectionObserver){window.IntersectionObserver=function(cb){this._cb=cb;};window.IntersectionObserver.prototype.observe=function(el){var self=this;setTimeout(function(){try{self._cb([{isIntersecting:true,intersectionRatio:1,target:el}],self);}catch(e){}},50);};window.IntersectionObserver.prototype.unobserve=function(){};window.IntersectionObserver.prototype.disconnect=function(){};}" +
            "if(!window.Promise){window.Promise=function(fn){var st=0,val,cbs=[];function run(){while(cbs.length){var c=cbs.shift();try{var cb=st===1?c[0]:c[1];if(typeof cb==='function'){var r=cb(val);if(r&&typeof r.then==='function')r.then(c[2],c[3]);else c[2](r);}else{(st===1?c[2]:c[3])(val);}}catch(e){c[3](e);}}}function res(v){if(st)return;st=1;val=v;setTimeout(run,0);}function rej(e){if(st)return;st=2;val=e;setTimeout(run,0);}this.then=function(ok,err){return new Promise(function(r,j){cbs.push([ok,err,r,j]);if(st)setTimeout(run,0);});};this['catch']=function(err){return this.then(null,err);};try{fn(res,rej);}catch(e){rej(e);}};Promise.resolve=function(v){return new Promise(function(r){r(v);});};Promise.reject=function(e){return new Promise(function(r,j){j(e);});};Promise.all=function(arr){return new Promise(function(res,rej){arr=arr||[];var out=[],rem=arr.length;if(!rem){res(out);return;}for(var i=0;i<arr.length;i++){(function(idx){Promise.resolve(arr[idx]).then(function(v){out[idx]=v;if(--rem===0)res(out);},rej);})(i);}});};Promise.race=function(arr){return new Promise(function(res,rej){arr=arr||[];for(var i=0;i<arr.length;i++)Promise.resolve(arr[i]).then(res,rej);});};}" +
            "if(!window.fetch){window.fetch=function(u,opt){return new Promise(function(res,rej){var x=new XMLHttpRequest();opt=opt||{};x.open(opt.method||'GET',u,true);if(opt.headers){for(var k in opt.headers)x.setRequestHeader(k,opt.headers[k]);}x.onload=function(){res({ok:x.status>=200&&x.status<300,status:x.status,text:function(){return Promise.resolve(x.responseText);},json:function(){return Promise.resolve(JSON.parse(x.responseText));}});};x.onerror=function(){rej(new Error('net'));};x.send(opt.body||null);});};}" +
            "window.open=function(u){if(u&&typeof u==='string'&&(u.indexOf('arabseed')!==-1||u.indexOf('my-cima')!==-1||u.indexOf('mycima')!==-1||u.indexOf('topcinema')!==-1||u.indexOf('cima4u')!==-1)){location.href=u;}return null;};" +
            "})();</script>";

    private static final Pattern VAR_DECL = Pattern.compile("(?:^|[;{\\s])(--[a-zA-Z0-9_-]+)\\s*:\\s*([^;{}]+)");
    private static final Pattern VAR_USE = Pattern.compile("var\\(\\s*(--[a-zA-Z0-9_-]+)(?:\\s*,\\s*([^)]+))?\\s*\\)");
    private static final Pattern HEX8 = Pattern.compile("#([0-9a-fA-F]{2})([0-9a-fA-F]{2})([0-9a-fA-F]{2})([0-9a-fA-F]{2})\\b");
    private static final Pattern RGB_SLASH = Pattern.compile(
            "rgba?\\(\\s*(\\d+(?:\\.\\d+)?)\\s+(\\d+(?:\\.\\d+)?)\\s+(\\d+(?:\\.\\d+)?)\\s*/\\s*(\\d+(?:\\.\\d+)?%?)\\s*\\)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WHERE_IS = Pattern.compile(":(?:where|is)\\(([^()]+)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_GRID = Pattern.compile("display\\s*:\\s*(?:inline-)?grid\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_FLEX = Pattern.compile("(?<!-webkit-)display\\s*:\\s*(inline-)?flex\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern UNPREFIXED_PROP = Pattern.compile(
            "(^|[;{\\s])(transform|transform-origin|flex-wrap|flex-direction|flex-grow|flex-shrink|flex-basis|flex|justify-content|align-items|align-self|order)\\s*:\\s*([^;{}]+)",
            Pattern.CASE_INSENSITIVE);

    private CssCompatEngine() {}

    /**
     * Returns true for Google/YouTube origins where Chromium 30's native C++ TLS 1.2 + ES5 bundle
     * is faster and more reliable than Java interception.
     */
    public static boolean isNativeFastPathHost(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        return lower.contains("youtube.com") || lower.contains("youtu.be")
                || lower.contains("ytimg.com") || lower.contains("ggpht.com")
                || lower.contains("googlevideo.com") || lower.contains("gstatic.com")
                || lower.contains("googleusercontent.com");
    }

    /**
     * Returns true for YouTube's passive Google Sign-In iframe that hangs 120+ seconds on KitKat
     * before failing with X-Frame-Options: DENY.
     */
    public static boolean isPassiveAuthIframe(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        return lower.contains("accounts.google.com/")
                && (lower.contains("passive=true") || lower.contains("signin_passive"));
    }

    /**
     * Returns true for HTTPS HTML document navigation URLs (excludes static assets & WP/AJAX endpoints,
     * while allowing HTML .php pages such as MyCima's new-movies-mycima.php and watch.php).
     */
    public static boolean isHtmlDocumentUrl(String url) {
        if (url == null || !url.startsWith("https://")) return false;
        if (isNativeFastPathHost(url) || isPassiveAuthIframe(url)) return false;
        String lower = url.toLowerCase(Locale.US);
        int h = lower.indexOf('#');
        if (h >= 0) lower = lower.substring(0, h);
        if (lower.contains("/wp-json/") || lower.contains("admin-ajax.php")
                || lower.contains("/ajaxcenter") || lower.contains("/ajax/")
                || lower.contains("/single/server.php") || lower.contains("/single/episodes.php")
                || lower.contains("/searching.php")
                || lower.contains("/wp-content/uploads/") || lower.contains("/wp-content/themes/")
                || lower.contains("/wp-content/plugins/") || lower.contains("/wp-includes/")) {
            return false;
        }
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        String[] skipExts = new String[]{
            ".css", ".js", ".mjs", ".jpg", ".jpeg", ".png", ".webp", ".gif", ".svg", ".ico",
            ".woff", ".woff2", ".ttf", ".otf", ".eot", ".mp4", ".m4v", ".m3u8", ".ts", ".mpd",
            ".webm", ".mkv", ".mp3", ".m4a", ".json", ".xml", ".txt", ".map"
        };
        for (int i = 0; i < skipExts.length; i++) {
            if (path.endsWith(skipExts[i])) return false;
        }
        return true;
    }

    /**
     * Returns true for external stylesheet URLs safe to fetch via GET and rewrite.
     */
    public static boolean isStylesheetUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        if (path.endsWith(".css")) return true;
        if (lower.contains("fonts.googleapis.com/css")) return true;
        return false;
    }

    /**
     * TLS 1.2 + SNI SSLSocketFactory for KitKat (accepts modern CAs missing from 2013 trust store).
     */
    static SSLSocketFactory getKitkatTlsFactory() throws Exception {
        if (kitkatTlsFactory != null) return kitkatTlsFactory;
        synchronized (CssCompatEngine.class) {
            if (kitkatTlsFactory == null) {
                TrustManager[] tm = new TrustManager[]{new X509TrustManager() {
                    @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
                    @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
                    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }};
                SSLContext sc = SSLContext.getInstance("TLSv1.2");
                sc.init(null, tm, new java.security.SecureRandom());
                final SSLSocketFactory del = sc.getSocketFactory();
                kitkatTlsFactory = new SSLSocketFactory() {
                    private Socket cfg(Socket s, String host) {
                        if (s instanceof SSLSocket) {
                            SSLSocket ssl = (SSLSocket) s;
                            ssl.setEnabledProtocols(new String[]{"TLSv1.2"});
                            if (host != null && !host.isEmpty()) {
                                try {
                                    Method m = ssl.getClass().getMethod("setHostname", String.class);
                                    m.invoke(ssl, host);
                                } catch (Exception ignored) {}
                            }
                        }
                        return s;
                    }
                    @Override public String[] getDefaultCipherSuites() { return del.getDefaultCipherSuites(); }
                    @Override public String[] getSupportedCipherSuites() { return del.getSupportedCipherSuites(); }
                    @Override public Socket createSocket(Socket s, String h, int p, boolean a) throws java.io.IOException { return cfg(del.createSocket(s, h, p, a), h); }
                    @Override public Socket createSocket(String h, int p) throws java.io.IOException { return cfg(del.createSocket(h, p), h); }
                    @Override public Socket createSocket(String h, int p, InetAddress lh, int lp) throws java.io.IOException { return cfg(del.createSocket(h, p, lh, lp), h); }
                    @Override public Socket createSocket(InetAddress h, int p) throws java.io.IOException { return cfg(del.createSocket(h, p), h.getHostName()); }
                    @Override public Socket createSocket(InetAddress h, int p, InetAddress lh, int lp) throws java.io.IOException { return cfg(del.createSocket(h, p, lh, lp), h.getHostName()); }
                };
            }
            return kitkatTlsFactory;
        }
    }

    /**
     * Fetches the main HTML page over TLS 1.2 (fixes Cloudflare/modern HTTPS stalls on KitKat)
     * and applies viewport/CSS rewriting according to mode (OFF / VIEWPORT / FULL).
     */
    public static WebResourceResponse fetchAndRewriteHtml(String pageUrl, String userAgent, String referer, int mode) {
        HttpURLConnection conn = null;
        try {
            Log.d(TAG, "HTML_START url=" + pageUrl);
            URL u = new URL(pageUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            if (userAgent != null && !userAgent.isEmpty()) {
                conn.setRequestProperty("User-Agent", userAgent);
            }
            if (referer != null && referer.startsWith("http")) {
                conn.setRequestProperty("Referer", referer);
            }
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8");

            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(getKitkatTlsFactory());
                hconn.setHostnameVerifier(PERMISSIVE_VERIFIER);
            }

            int code = conn.getResponseCode();
            Log.d(TAG, "HTML_HTTP code=" + code + " url=" + pageUrl);
            if (code >= 520 && code <= 526) {
                return buildTimeoutFallbackResponse(pageUrl, "HTTP " + code + " (Cloudflare Origin Timeout)");
            }
            if (code < 200 || code >= 300) return null;

            String ct = conn.getContentType();
            if (ct != null && !ct.toLowerCase(Locale.US).contains("text/html")) return null;

            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_HTML_BYTES) return null;
                out.write(buf, 0, n);
            }
            String html = out.toString("UTF-8");
            String finalUrl = conn.getURL() != null ? conn.getURL().toString() : pageUrl;
            long rewriteStartMs = System.currentTimeMillis();
            Log.d(TAG, "HTML_OK mode=" + mode + " bytes=" + total + " url=" + finalUrl);

            // Hook FetchVSniffer to inspect embed bodies (Layer 2)
            String embedStream = FetchVSniffer.inspectEmbedBody(finalUrl, html);
            if (embedStream != null) {
                FetchVSniffer.notifyStream(embedStream, "EmbedBody", finalUrl);
            }

            // Inject <base> if redirected to a different host/path, plus ES5 <head> polyfills in FULL mode
            String headInject = "";
            if (!finalUrl.equals(pageUrl) && !html.toLowerCase(Locale.US).contains("<base ")) {
                headInject += "<base href=\"" + finalUrl.replace("\"", "&quot;") + "\">";
            }
            if (mode == MODE_FULL) {
                headInject += HEAD_POLYFILL_SCRIPT;
                // Lazy loader never adds .Loaded because we already promoted data-lazy-style / data-src
                headInject += "<style data-jac-css=\"1\">.imgInit,.imgLoader,.Small--Box .Poster{opacity:1 !important} .Small--Box{margin-bottom:12px;box-sizing:border-box} *,*::before,*::after{box-shadow:none !important;text-shadow:none !important;transition:none !important;animation:none !important;} a:focus,button:focus,input:focus,[tabindex]:focus{outline:3px solid #38bdf8 !important;outline-offset:2px !important;}</style>";
            }
            if (!headInject.isEmpty()) {
                Matcher hm = HEAD_OPEN.matcher(html);
                if (hm.find()) {
                    html = hm.replaceFirst(Matcher.quoteReplacement(hm.group(0) + headInject));
                } else {
                    html = headInject + html;
                }
            }

            if (mode == MODE_VIEWPORT || mode == MODE_FULL) {
                if (META_VIEWPORT.matcher(html).find()) {
                    html = META_VIEWPORT.matcher(html).replaceAll(
                            "<meta name=\"viewport\" content=\"width=1280, initial-scale=1\">");
                } else {
                    Matcher hm2 = HEAD_OPEN.matcher(html);
                    if (hm2.find()) {
                        html = hm2.replaceFirst(Matcher.quoteReplacement(
                                hm2.group(0) + "<meta name=\"viewport\" content=\"width=1280, initial-scale=1\">"));
                    }
                }
            }
            if (mode == MODE_FULL) {
                // Rewrite inline <style> blocks and mark data-jac-css="1" so JS shim won't double-rewrite
                Matcher sm = STYLE_BLOCK.matcher(html);
                StringBuffer sb = new StringBuffer(html.length());
                while (sm.find()) {
                    String openTag = sm.group(1) + " data-jac-css=\"1\"" + sm.group(2);
                    String body = rewriteCss(sm.group(3));
                    String closeTag = sm.group(4);
                    sm.appendReplacement(sb, Matcher.quoteReplacement(openTag + body + closeTag));
                }
                sm.appendTail(sb);
                html = sb.toString();

                // Promote data-lazy-style="..." -> style="..." so lazy posters render without scroll JS
                if (html.contains("data-lazy-style")) { if (html.contains("data-lazy-style")) { html = DATA_LAZY_STYLE.matcher(html).replaceAll("style=\"$1\""); } }

                long t1 = System.currentTimeMillis();
                // Inline style="--image: url(...)" -> append real background-image
                if (html.contains("--image") || html.contains("--img") || html.contains("--poster")) {
                Matcher im = INLINE_IMG_VAR.matcher(html);
                StringBuffer sb2 = new StringBuffer(html.length());
                while (im.find()) {
                    String fullStyle = im.group(1);
                    String imgVal = im.group(2).trim();
                    String rep = "style=\"" + fullStyle + ";background-image:" + imgVal + ";\"";
                    im.appendReplacement(sb2, Matcher.quoteReplacement(rep));
                }
                im.appendTail(sb2);
                html = sb2.toString();
                }
                long t2 = System.currentTimeMillis();

                // Patch inline ES6 scripts (arrow functions `x => {` and `let `) for Chromium 30 ES5
                if (html.contains("=>") || html.contains("let ")) {
                Matcher jsm = INLINE_SCRIPT.matcher(html);
                StringBuffer sb3 = new StringBuffer(html.length());
                while (jsm.find()) {
                    String openTag = jsm.group(1);
                    String body = jsm.group(2);
                    String closeTag = jsm.group(3);
                    if (body.contains("=>") || body.contains("let ")) {
                        body = ES6_ARROW_SINGLE.matcher(body).replaceAll("function($1){");
                        body = ES6_LET.matcher(body).replaceAll("var ");
                    }
                    jsm.appendReplacement(sb3, Matcher.quoteReplacement(openTag + body + closeTag));
                }
                jsm.appendTail(sb3);
                html = sb3.toString();
                }
                long t3 = System.currentTimeMillis();

                // Promote only first 24 <img data-src="https://..."> -> src="..." so KitKat stays < 50MB; lazy-load rest
                if (html.contains("data-src")) {
                final int MAX_EAGER_IMGS = 12;
                int promotedCount = 0;
                Matcher dim = IMG_TAG_DATA_SRC.matcher(html);
                StringBuffer sbImg = new StringBuffer(html.length());
                while (dim.find()) {
                    String tag = dim.group(0);
                    String dataSrc = dim.group(1);
                    String newTag;
                    if (promotedCount < MAX_EAGER_IMGS) {
                        promotedCount++;
                    if (!isNativeFastPathHost(dataSrc)) LocalAssetProxy.prefetch(dataSrc);
                        Matcher srcM = IMG_SRC_ATTR.matcher(tag);
                        if (srcM.find()) {
                            newTag = srcM.replaceFirst(Matcher.quoteReplacement("src=\"" + dataSrc + "\""));
                        } else {
                            newTag = tag.replaceFirst("(?i)<img\\b", "<img src=\"" + Matcher.quoteReplacement(dataSrc) + "\"");
                        }
                    } else {
                        String placeholder = "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7";
                        Matcher srcM = IMG_SRC_ATTR.matcher(tag);
                        if (srcM.find()) {
                            newTag = srcM.replaceFirst(Matcher.quoteReplacement("src=\"" + placeholder + "\""));
                        } else {
                            newTag = tag.replaceFirst("(?i)<img\\b", "<img src=\"" + placeholder + "\"");
                        }
                    }
                    dim.appendReplacement(sbImg, Matcher.quoteReplacement(newTag));
                }
                dim.appendTail(sbImg);
                html = sbImg.toString();
                }
                long t4 = System.currentTimeMillis();

                // Rewrite https:// image/font URLs to parallel localhost proxy (skip native Google/YT hosts)
                if (LocalAssetProxy.getPort() > 0) {
                    Matcher am = HTTPS_IMG_URL.matcher(html);
                    StringBuffer sb4 = new StringBuffer(html.length() + 2048);
                    while (am.find()) {
                        String found = am.group(0);
                        String rep = isNativeFastPathHost(found) ? found : LocalAssetProxy.wrapUrl(found);
                        am.appendReplacement(sb4, Matcher.quoteReplacement(rep));
                    }
                    am.appendTail(sb4);
                    html = sb4.toString();
                }
                long t5 = System.currentTimeMillis();
                Log.d(TAG, "REWRITE_STEPS tStyle=" + (t1 - rewriteStartMs) + " tImgVar=" + (t2 - t1) + " tScript=" + (t3 - t2) + " tDataSrc=" + (t4 - t3) + " tProxy=" + (t5 - t4));
            }

            Log.d(TAG, "HTML_REWRITE_MS=" + (System.currentTimeMillis() - rewriteStartMs) + " url=" + finalUrl);
            return new WebResourceResponse("text/html", "utf-8",
                    new ByteArrayInputStream(html.getBytes("UTF-8")));
        } catch (java.net.SocketTimeoutException ste) {
            Log.d(TAG, "HTML_TIMEOUT url=" + pageUrl + " err=" + ste.getMessage());
            return buildTimeoutFallbackResponse(pageUrl, "انتهت مهلة الاتصال بسيرفر الموقع (Origin Timeout)");
        } catch (Exception e) {
            Log.d(TAG, "HTML_FALLBACK url=" + pageUrl + " err=" + e.getMessage());
            return null;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private static WebResourceResponse buildTimeoutFallbackResponse(String pageUrl, String reason) {
        String safeUrl = pageUrl != null ? pageUrl.replace("\"", "&quot;") : "https://arabseed.repair/home/";
        String homeUrl = "https://arabseed.repair/home/";
        try {
            URL u = new URL(pageUrl);
            homeUrl = u.getProtocol() + "://" + u.getHost() + "/";
        } catch (Exception ignored) {}
        String html = "<!DOCTYPE html><html dir=\"rtl\" lang=\"ar\"><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=1280, initial-scale=1\">"
                + "<style>body{background:#0b1120;color:#f8fafc;font-family:sans-serif;text-align:center;padding:60px 24px;}"
                + ".card{max-width:680px;margin:0 auto;background:#111c33;border:1px solid #1e293b;border-radius:16px;padding:36px;}"
                + "h2{margin:0 0 12px;color:#38bdf8;font-size:26px;}p{color:#cbd5e1;font-size:17px;line-height:1.6;}"
                + ".btns{margin-top:28px;}a{display:inline-block;margin:8px 10px;padding:14px 28px;border-radius:10px;"
                + "color:#fff;text-decoration:none;font-weight:bold;font-size:18px;background:#0284c7;}"
                + "a.home{background:#334155;}a:focus{outline:4px solid #38bdf8;}</style></head><body><div class=\"card\">"
                + "<h2>الموقع بطيء أو غير مستجيب الآن</h2>"
                + "<p>" + reason + "<br>Origin server did not respond in time.</p>"
                + "<div class=\"btns\"><a href=\"" + safeUrl + "\">إعادة المحاولة (Retry)</a>"
                + "<a class=\"home\" href=\"" + homeUrl + "\">العودة للرئيسية (Home)</a></div>"
                + "</div></body></html>";
        try {
            return new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream(html.getBytes("UTF-8")));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Fetches an external CSS file using KitKat TLS 1.2,
     * downlevels modern CSS for Chromium 30, and returns a WebResourceResponse.
     * Returns null on error so WebView falls back to its built-in loader.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, byte[]> CSS_JS_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, byte[]>();

    private static String assetCacheKey(String url) {
        if (url == null) return "";
        String lower = url.toLowerCase(Locale.US);
        if (lower.contains("/wp-content/themes/")) {
            int q = url.indexOf('?');
            if (q >= 0) return url.substring(0, q);
        }
        return url;
    }

        private static java.io.File assetDiskFile(String key) {
        java.io.File d = LocalAssetProxy.getCacheDir();
        if (d == null) return null;
        return new java.io.File(d, "cj_" + Integer.toHexString(key.hashCode()) + "_" + key.length());
    }

    private static byte[] readAssetDiskCache(String key) {
        java.io.File f = assetDiskFile(key);
        if (f == null || !f.exists() || f.length() <= 0 || f.length() > 512 * 1024) return null;
        java.io.FileInputStream fis = null;
        try {
            fis = new java.io.FileInputStream(f);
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

    private static void writeAssetDiskCache(String key, byte[] bytes) {
        java.io.File f = assetDiskFile(key);
        if (f == null || bytes == null || bytes.length == 0) return;
        java.io.FileOutputStream fos = null;
        try {
            fos = new java.io.FileOutputStream(f);
            fos.write(bytes);
        } catch (Exception ignored) {
        } finally {
            if (fos != null) try { fos.close(); } catch (Exception ignored) {}
        }
    }

    private static void putAssetCache(String key, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return;
        if (CSS_JS_CACHE.size() >= 24) CSS_JS_CACHE.clear();
        CSS_JS_CACHE.put(key, bytes);
        writeAssetDiskCache(key, bytes);
    }

    public static WebResourceResponse fetchAndRewriteCss(String cssUrl, String userAgent, String referer) {
        if (cssUrl != null && cssUrl.toLowerCase(Locale.US).contains("animate") && cssUrl.toLowerCase(Locale.US).contains(".css")) {
            Log.d(TAG, "CSS_SKIP url=" + cssUrl);
            return new WebResourceResponse("text/css", "utf-8", new ByteArrayInputStream(new byte[0]));
        }
        String cKey = "css:" + assetCacheKey(cssUrl);
        byte[] cached = CSS_JS_CACHE.get(cKey);
        if (cached == null) {
            cached = readAssetDiskCache(cKey);
            if (cached != null) CSS_JS_CACHE.put(cKey, cached);
        }
        if (cached != null) {
            Log.d(TAG, "CSS_CACHE_HIT url=" + cssUrl);
            return new WebResourceResponse("text/css", "utf-8", new ByteArrayInputStream(cached));
        }
        HttpURLConnection conn = null;
        try {
            URL u = new URL(cssUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            if (cssUrl.toLowerCase(Locale.US).contains("fonts.googleapis.com")) {
                // Force Chrome 30 UA so Google Fonts serves .woff/.ttf instead of .woff2
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 4.4.2) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/30.0.1599.82 Safari/537.36");
            } else if (userAgent != null && !userAgent.isEmpty()) {
                conn.setRequestProperty("User-Agent", userAgent);
            }
            if (referer != null && referer.startsWith("http")) {
                conn.setRequestProperty("Referer", referer);
            }
            conn.setRequestProperty("Accept", "text/css,*/*;q=0.1");

            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(getKitkatTlsFactory());
                hconn.setHostnameVerifier(PERMISSIVE_VERIFIER);
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;

            String ct = conn.getContentType();
            if (ct != null && !ct.toLowerCase(Locale.US).contains("css")
                    && !ct.toLowerCase(Locale.US).contains("text/plain")) {
                return null;
            }

            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_CSS_BYTES) {
                    return null; // Too large for 512MB TV; let WebView handle natively
                }
                out.write(buf, 0, n);
            }
            String rawCss = out.toString("UTF-8");
            String fixedCss = rewriteCss(rawCss);
            if (LocalAssetProxy.getPort() > 0) {
                Matcher am = HTTPS_IMG_URL.matcher(fixedCss);
                StringBuffer sb4 = new StringBuffer(fixedCss.length() + 512);
                while (am.find()) {
                    String found = am.group(0);
                    String rep = isNativeFastPathHost(found) ? found : LocalAssetProxy.wrapUrl(found);
                    am.appendReplacement(sb4, Matcher.quoteReplacement(rep));
                }
                am.appendTail(sb4);
                fixedCss = sb4.toString();
            }
            byte[] cssBytes = fixedCss.getBytes("UTF-8");
            putAssetCache(cKey, cssBytes);
            return new WebResourceResponse(
                    "text/css",
                    "utf-8",
                    new ByteArrayInputStream(cssBytes)
            );
        } catch (Exception e) {
            Log.d(TAG, "CSS intercept fallback url=" + cssUrl + " err=" + e.getMessage());
            return null;
        } finally {
            try { Tls12SocketFactory.getInstance().clearCurrentHost(); } catch (Exception ignored) {}
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Returns true for non-minified theme scripts (e.g. TopCinema Init.js) that may contain ES6 `let`.
     */
    public static boolean isThemeScriptUrl(String url) {
        if (url == null || !url.startsWith("https://")) return false;
        String lower = url.toLowerCase(Locale.US);
        if (!lower.contains("/wp-content/themes/")) return false;
        int h = lower.indexOf('#');
        if (h >= 0) lower = lower.substring(0, h);
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        return path.endsWith(".js") && !path.endsWith(".min.js");
    }

    /**
     * Fetches a small theme JS file over TLS 1.2 and downlevels `let` / single-arg arrows for Chromium 30.
     */
    public static WebResourceResponse fetchAndRewriteJs(String jsUrl, String userAgent, String referer) {
        String jKey = "js:" + assetCacheKey(jsUrl);
        byte[] cached = CSS_JS_CACHE.get(jKey);
        if (cached == null) {
            cached = readAssetDiskCache(jKey);
            if (cached != null) CSS_JS_CACHE.put(jKey, cached);
        }
        if (cached != null) {
            Log.d(TAG, "JS_CACHE_HIT url=" + jsUrl);
            return new WebResourceResponse("application/javascript", "utf-8", new ByteArrayInputStream(cached));
        }
        HttpURLConnection conn = null;
        try {
            URL u = new URL(jsUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            if (userAgent != null && !userAgent.isEmpty()) {
                conn.setRequestProperty("User-Agent", userAgent);
            }
            if (referer != null && referer.startsWith("http")) {
                conn.setRequestProperty("Referer", referer);
            }
            conn.setRequestProperty("Accept", "*/*");
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(getKitkatTlsFactory());
                hconn.setHostnameVerifier(PERMISSIVE_VERIFIER);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[4096];
            int n, total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > 128 * 1024) return null;
                out.write(buf, 0, n);
            }
            String js = out.toString("UTF-8");
            if (js.contains("=>") || js.contains("let ")) {
                js = ES6_ARROW_SINGLE.matcher(js).replaceAll("function($1){");
                js = ES6_LET.matcher(js).replaceAll("var ");
            }
            Log.d(TAG, "JS_OK bytes=" + total + " url=" + jsUrl);
            byte[] jsBytes = js.getBytes("UTF-8");
            putAssetCache(jKey, jsBytes);
            return new WebResourceResponse("application/javascript", "utf-8",
                    new ByteArrayInputStream(jsBytes));
        } catch (Exception e) {
            Log.d(TAG, "JS intercept fallback url=" + jsUrl + " err=" + e.getMessage());
            return null;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Fetches an embed iframe HTML over TLS 1.2, unpacks Dean Edwards eval(p,a,c,k,e,d) if present,
     * and returns the first direct .m3u8 or .mp4 stream URL.
     */
    public static String extractStreamFromEmbed(String embedUrl, String userAgent, String referer) {
        if (embedUrl == null || !embedUrl.startsWith("http")) return null;
        HttpURLConnection conn = null;
        try {
            URL u = new URL(embedUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("GET");
            if (userAgent != null && !userAgent.isEmpty()) {
                conn.setRequestProperty("User-Agent", userAgent);
            }
            if (referer != null && referer.startsWith("http")) {
                conn.setRequestProperty("Referer", referer);
            }
            conn.setRequestProperty("Accept", "text/html,*/*;q=0.8");
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection hconn = (HttpsURLConnection) conn;
                hconn.setSSLSocketFactory(getKitkatTlsFactory());
                hconn.setHostnameVerifier(PERMISSIVE_VERIFIER);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > 256 * 1024) break;
                out.write(buf, 0, n);
            }
            String ehtml = out.toString("UTF-8");
            String extracted = FetchVSniffer.inspectEmbedBody(embedUrl, ehtml);
            if (extracted != null) return extracted;
            return null;
        } catch (Exception e) {
            Log.d(TAG, "EMBED_ERR url=" + embedUrl + " err=" + e.getMessage());
            return null;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private static String findFirstMediaUrl(String text) {
        if (text == null) return null;
        Matcher m = DIRECT_MEDIA_URL.matcher(text);
        while (m.find()) {
            String found = m.group(0);
            if (!AdBlock.isAdHost(found)) return found;
        }
        return null;
    }

    private static String unpackDeanEdwards(String p, int a, int c, String[] k) {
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
                if (idx >= 0 && idx < c && idx < k.length && k[idx] != null && !k[idx].isEmpty()) {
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

    /**
     * Returns true for HTTPS font or image assets that may fail KitKat WebView's native TLS stack.
     */
    public static boolean isTlsAssetUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US);
        if (!lower.startsWith("https://")) return false;
        // Google/YouTube hosts load fine natively; proxying them slows icons and thumbnails
        if (lower.contains("youtube.com") || lower.contains("ytimg.com") || lower.contains("gstatic.com")
                || lower.contains("googleusercontent.com") || lower.contains("ggpht.com")) return false;
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        return path.endsWith(".woff") || path.endsWith(".ttf") || path.endsWith(".otf") || path.endsWith(".eot")
                || path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png")
                || path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".svg");
    }

    /**
     * Paren-depth-safe var(--name, fallback) resolver so var(--x, rgba(0,0,0,.5)) never leaves a stray ')'.
     */
    private static String resolveVarCalls(String css, Map<String, String> vars) {
        String s = css;
        for (int pass = 0; pass < 3; pass++) {
            int pos = s.indexOf("var(--");
            if (pos < 0) break;
            StringBuilder out = new StringBuilder(s.length());
            int cursor = 0;
            boolean changed = false;
            while (pos >= 0) {
                out.append(s, cursor, pos);
                int start = pos + 4; // after "var("
                int depth = 1, i = start, comma = -1;
                while (i < s.length() && depth > 0) {
                    char c = s.charAt(i);
                    if (c == '(') depth++;
                    else if (c == ')') depth--;
                    else if (c == ',' && depth == 1 && comma < 0) comma = i;
                    i++;
                }
                if (depth != 0) { out.append(s.substring(pos)); cursor = s.length(); break; }
                String name = (comma > 0 ? s.substring(start, comma) : s.substring(start, i - 1)).trim();
                String fb = comma > 0 ? s.substring(comma + 1, i - 1).trim() : null;
                String rep = vars.get(name);
                if (rep == null && fb != null && !fb.isEmpty()) rep = fb;
                if (rep != null) { out.append(rep); changed = true; }
                else out.append(s, pos, i);
                cursor = i;
                pos = s.indexOf("var(--", cursor);
            }
            if (cursor < s.length()) out.append(s, cursor, s.length());
            s = out.toString();
            if (!changed) break;
        }
        return s;
    }

    /**
     * Converts #RRGGBBAA -> rgba(...) only inside declaration values (after ':'), never #id selectors.
     */
    private static String convertHex8InValues(String css) {
        if (css.indexOf('#') < 0) return css;
        Matcher hm = HEX8.matcher(css);
        StringBuffer sb = new StringBuffer(css.length());
        while (hm.find()) {
            int start = hm.start();
            // Check if preceded by ':' before any '{' or '}' or ';' (declaration value, not selector)
            boolean inVal = false;
            for (int j = start - 1; j >= 0 && j >= start - 80; j--) {
                char c = css.charAt(j);
                if (c == ':') { inVal = true; break; }
                if (c == '{' || c == '}' || c == ';') break;
            }
            if (!inVal) {
                hm.appendReplacement(sb, Matcher.quoteReplacement(hm.group(0)));
                continue;
            }
            int r = Integer.parseInt(hm.group(1), 16);
            int g = Integer.parseInt(hm.group(2), 16);
            int b = Integer.parseInt(hm.group(3), 16);
            float a = Integer.parseInt(hm.group(4), 16) / 255f;
            hm.appendReplacement(sb, String.format(Locale.US, "rgba(%d,%d,%d,%.3f)", r, g, b, a));
        }
        hm.appendTail(sb);
        return sb.toString();
    }

    /**
     * Fast, non-backtracking :is()/:where() unwrap (avoids O(N^2) Dalvik regex stalls on large CSS).
     */
    private static String expandWhereIs(String css) {
        if (!css.contains(":is(") && !css.contains(":where(")) return css;
        String s = WHERE_IS.matcher(css).replaceAll("$1");
        return WHERE_IS.matcher(s).replaceAll("$1");
    }

    /**
     * Downlevels modern CSS syntax for Chromium 30 (Android 4.4.2).
     */
        private static final java.util.concurrent.ConcurrentHashMap<String, String> INLINE_CSS_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, String>();

    public static String rewriteCss(String css) {
        if (css == null || css.isEmpty()) return "";
        if (css.length() > 512) {
            int headHash = css.substring(0, Math.min(64, css.length())).hashCode();
            String inlineKey = "icss:" + css.length() + ":" + css.hashCode() + ":" + headHash;
            String cached = INLINE_CSS_CACHE.get(inlineKey);
            if (cached != null) return cached;
            byte[] diskBytes = readAssetDiskCache(inlineKey);
            if (diskBytes != null) {
                try {
                    cached = new String(diskBytes, "UTF-8");
                    INLINE_CSS_CACHE.put(inlineKey, cached);
                    return cached;
                } catch (Exception ignored) {}
            }
            String result = rewriteCssUncached(css);
            if (INLINE_CSS_CACHE.size() >= 12) INLINE_CSS_CACHE.clear();
            INLINE_CSS_CACHE.put(inlineKey, result);
            try { writeAssetDiskCache(inlineKey, result.getBytes("UTF-8")); } catch (Exception ignored) {}
            return result;
        }
        return rewriteCssUncached(css);
    }

    private static String rewriteCssUncached(String css) {

        // 1. Collect CSS custom property declarations (--foo: bar)
        Map<String, String> vars = new HashMap<String, String>();
        Matcher dm = VAR_DECL.matcher(css);
        while (dm.find()) {
            String name = dm.group(1).trim();
            String val = dm.group(2).trim();
            if (!name.isEmpty() && !val.isEmpty() && !vars.containsKey(name)) {
                vars.put(name, val);
            }
        }

        // 2. Paren-depth-safe var(--name, fallback) resolution
        String s = resolveVarCalls(css, vars);

        // 3. Value-only 8-digit hex #RRGGBBAA -> rgba(r,g,b,a)
        s = convertHex8InValues(s);

        // 4. Convert rgb(r g b / a) -> rgba(r,g,b,a)
        if (s.contains("/")) {
            Matcher rm = RGB_SLASH.matcher(s);
            StringBuffer sb = new StringBuffer(s.length());
            while (rm.find()) {
                String alpha = rm.group(4);
                if (alpha.endsWith("%")) {
                    try {
                        float pct = Float.parseFloat(alpha.substring(0, alpha.length() - 1)) / 100f;
                        alpha = String.format(Locale.US, "%.3f", pct);
                    } catch (Exception ignored) {}
                }
                String rep = "rgba(" + rm.group(1) + "," + rm.group(2) + "," + rm.group(3) + "," + alpha + ")";
                rm.appendReplacement(sb, rep);
            }
            rm.appendTail(sb);
            s = sb.toString();
        }

        // 5. Expand :where(...) and :is(...) without leaking selectors
        s = expandWhereIs(s);

        // 6. Fallback display: grid -> -webkit-flex + flex + wrap (skip @supports conditions)
        s = s.replaceAll("(?i)(?<!\\()display\\s*:\\s*(?:inline-)?grid\\b",
                "display:-webkit-flex;display:flex;-webkit-flex-wrap:wrap;flex-wrap:wrap");

        // 7. Prefix display: flex / inline-flex (idempotent: skip if already preceded by -webkit-flex;)
        Matcher fm = DISPLAY_FLEX.matcher(s);
        StringBuffer fsb = new StringBuffer(s.length() + 512);
        while (fm.find()) {
            String before = s.substring(Math.max(0, fm.start() - 28), fm.start());
            if (before.contains("-webkit-flex") || before.contains("-webkit-inline-flex")) {
                fm.appendReplacement(fsb, Matcher.quoteReplacement(fm.group(0)));
                continue;
            }
            String inl = fm.group(1) != null ? fm.group(1) : "";
            fm.appendReplacement(fsb, Matcher.quoteReplacement("display:-webkit-" + inl + "flex;display:" + inl + "flex"));
        }
        fm.appendTail(fsb);
        s = fsb.toString();

        // 8. Add -webkit- prefix for transform & flex properties (idempotent check)
        Matcher pm = UNPREFIXED_PROP.matcher(s);
        StringBuffer sb = new StringBuffer(s.length() + 1024);
        while (pm.find()) {
            String lead = pm.group(1);
            String prop = pm.group(2);
            String val = pm.group(3);
            int st = pm.start();
            String before = s.substring(Math.max(0, st - 40), st);
            if (before.contains("-webkit-" + prop)) {
                pm.appendReplacement(sb, Matcher.quoteReplacement(pm.group(0)));
                continue;
            }
            String rep = lead + "-webkit-" + prop + ":" + val + ";" + prop + ":" + val;
            pm.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        pm.appendTail(sb);
        return sb.toString();
    }

    /**
     * Compact ES5-only JS shim for Chromium 30 (Android 4.4.2):
     * - Rewrites inline <style> blocks (CSS vars, #RRGGBBAA, rgb(/), :where/:is, -webkit- prefixes, grid->flex)
     * - Fixes inline style="--image: url(...); --color: ...;" attributes on cards & buttons
     * - Exposes window.__jacDumpLayout() for DevTools comparison vs desktop Chrome
     */
    public static String getInlineCompatJs() {
        return
            "(function(){" +
            "if(window.__jacCssRunning)return;" +
            "window.__jacCssRunning=true;" +
            "try{" +
            "var globalVars=window.__jacCssVars||{};" +
            "function hex8ToRgba(m,r,g,b,a){" +
            "  var al=(parseInt(a,16)/255).toFixed(3);" +
            "  return 'rgba('+parseInt(r,16)+','+parseInt(g,16)+','+parseInt(b,16)+','+al+')';" +
            "}" +
            "function rgbSlashToRgba(m,r,g,b,a){" +
            "  if(a.indexOf('%')>0){a=(parseFloat(a)/100).toFixed(3);}" +
            "  return 'rgba('+r+','+g+','+b+','+a+')';" +
            "}" +
            "function resolveVars(str,localVars){" +
            "  for(var p=0;p<3;p++){" +
            "    if(str.indexOf('var(--')===-1)break;" +
            "    var changed=false;" +
            "    str=str.replace(/var\\(\\s*(--[a-zA-Z0-9_-]+)(?:\\s*,\\s*([^)]+))?\\s*\\)/g,function(m,n,fb){" +
            "      var v=(localVars&&localVars[n])||globalVars[n];" +
            "      if(!v&&fb)v=fb.replace(/^\\s+|\\s+$/g,'');" +
            "      if(v){changed=true;return v;}" +
            "      return m;" +
            "    });" +
            "    if(!changed)break;" +
            "  }" +
            "  return str;" +
            "}" +
            "function rewriteCssText(css){" +
            "  if(!css)return css;" +
            "  css.replace(/(^|[;{\\s])(--[a-zA-Z0-9_-]+)\\s*:\\s*([^;{}]+)/g,function(m,l,n,v){" +
            "    v=v.replace(/^\\s+|\\s+$/g,'');" +
            "    if(!globalVars[n]&&v.indexOf('var(')===-1)globalVars[n]=v;" +
            "  });" +
            "  css.replace(/(^|[;{\\s])(--[a-zA-Z0-9_-]+)\\s*:\\s*([^;{}]+)/g,function(m,l,n,v){" +
            "    v=v.replace(/^\\s+|\\s+$/g,'');" +
            "    if(!globalVars[n])globalVars[n]=resolveVars(v,null);" +
            "  });" +
            "  var s=resolveVars(css,null);" +
            "  s=s.replace(/#([0-9a-fA-F]{2})([0-9a-fA-F]{2})([0-9a-fA-F]{2})([0-9a-fA-F]{2})\\b/g,hex8ToRgba);" +
            "  s=s.replace(/rgba?\\(\\s*(\\d+(?:\\.\\d+)?)\\s+(\\d+(?:\\.\\d+)?)\\s+(\\d+(?:\\.\\d+)?)\\s*\\/\\s*(\\d+(?:\\.\\d+)?%?)\\s*\\)/gi,rgbSlashToRgba);" +
            "  s=s.replace(/:(?:where|is)\\(([^()]+)\\)/gi,'$1');" +
            "  s=s.replace(/:(?:where|is)\\(([^()]+)\\)/gi,'$1');" +
            "  s=s.replace(/display\\s*:\\s*(?:inline-)?grid\\b/gi,'display:-webkit-flex;display:flex;-webkit-flex-wrap:wrap;flex-wrap:wrap');" +
            "  s=s.replace(/(^|[;{\\s])display\\s*:\\s*(inline-)?flex\\b/gi,function(m,lead,inl){" +
            "    inl=inl||'';return lead+'display:-webkit-'+inl+'flex;display:'+inl+'flex';" +
            "  });" +
            "  s=s.replace(/(^|[;{\\s])(transform|transform-origin|flex-wrap|flex-direction|flex-grow|flex-shrink|flex-basis|flex|justify-content|align-items|align-self|order)\\s*:\\s*([^;{}]+)/gi,function(m,lead,pr,val){" +
            "    return lead+'-webkit-'+pr+':'+val+';'+pr+':'+val;" +
            "  });" +
            "  return s;" +
            "}" +
            "function patchStyles(){" +
            "  var styles=document.getElementsByTagName('style');" +
            "  for(var i=0;i<styles.length;i++){" +
            "    var st=styles[i];" +
            "    if(st.getAttribute('data-jac-css'))continue;" +
            "    var txt=st.textContent||'';" +
            "    if(txt.length>0){" +
            "      st.textContent=rewriteCssText(txt);" +
            "      st.setAttribute('data-jac-css','1');" +
            "    }" +
            "  }" +
            "  window.__jacCssVars=globalVars;" +
            "}" +
            "function patchInlineVars(){" +
            "  var els=document.querySelectorAll('[style*=\"--\"]');" +
            "  for(var i=0;i<els.length;i++){" +
            "    var el=els[i];" +
            "    if(el.getAttribute('data-jac-ivar'))continue;" +
            "    var raw=el.getAttribute('style')||'';" +
            "    var lv={};" +
            "    raw.replace(/(^|[;\\s])(--[a-zA-Z0-9_-]+)\\s*:\\s*([^;]+)/g,function(m,l,n,v){" +
            "      lv[n]=v.replace(/^\\s+|\\s+$/g,'');" +
            "    });" +
            "    if(raw.indexOf('var(--')!==-1){" +
            "      el.setAttribute('style',resolveVars(raw,lv));" +
            "    }" +
            "    var img=lv['--image']||lv['--img'];" +
            "    if(img&&!el.style.backgroundImage){" +
            "      el.style.backgroundImage=img;" +
            "    }" +
            "    if(lv['--poster']){" +
            "      var pt=el.querySelector('.-poster')||el;" +
            "      if(!pt.style.backgroundImage)pt.style.backgroundImage=lv['--poster'];" +
            "    }" +
            "    var col=lv['--color']||lv['--bg']||lv['--bg-color'];" +
            "    if(col&&!el.style.backgroundColor){" +
            "      el.style.backgroundColor=col;" +
            "    }" +
            "    el.setAttribute('data-jac-ivar','1');" +
            "  }" +
            "}" +
            "patchStyles();" +
            "patchInlineVars();" +
            "function jacLazyImgs(){" +
            "  var imgs=document.querySelectorAll('img[data-src]');" +
            "  var vh=window.innerHeight||720;" +
            "  for(var i=0;i<imgs.length;i++){" +
            "    var im=imgs[i];" +
            "    var r=im.getBoundingClientRect();" +
            "    if(r.top<vh+350&&r.bottom>-200){" +
            "      var ds=im.getAttribute('data-src');" +
            "      if(ds&&ds.indexOf('http')===0){im.src=ds;im.removeAttribute('data-src');}" +
            "    }" +
            "  }" +
            "}" +
            "jacLazyImgs();" +
            "if(!window.__jacLazyBound){" +
            "  window.__jacLazyBound=true;" +
            "  var lt=null;" +
            "  window.addEventListener('scroll',function(){if(lt)return;lt=setTimeout(function(){lt=null;try{jacLazyImgs();}catch(e){}},120);},false);" +
            "}" +
            "var as=document.querySelectorAll('a[target=\"_blank\"]');for(var k=0;k<as.length;k++)as[k].removeAttribute('target');" +
            "if(!window.__jacCssObserver&&window.MutationObserver&&document.documentElement){" +
            "  var t=null;" +
            "  window.__jacCssObserver=new MutationObserver(function(){" +
            "    if(t)return;" +
            "    t=setTimeout(function(){t=null;try{patchStyles();patchInlineVars();}catch(e){}},300);" +
            "  });" +
            "  window.__jacCssObserver.observe(document.documentElement,{childList:true,subtree:true});" +
            "}" +
            "window.__jacDumpLayout=function(){" +
            "  var out=[];" +
            "  var nodes=document.querySelectorAll('header,nav,button,.PageMenu,.PageMenu>li,.PageMenu>li>a,.filterTabs,.Grid--WecimaPosts,.GridItem,.BlocksHolder');" +
            "  for(var i=0;i<nodes.length&&i<60;i++){" +
            "    var n=nodes[i],r=n.getBoundingClientRect(),cs=window.getComputedStyle(n);" +
            "    out.push({tag:n.tagName,cls:n.className,w:Math.round(r.width),h:Math.round(r.height),x:Math.round(r.left),y:Math.round(r.top),disp:cs.display,flexDir:cs.webkitFlexDirection||cs.flexDirection,bgImg:(cs.backgroundImage||'').slice(0,40)});" +
            "  }" +
            "  return JSON.stringify(out);" +
            "};" +
            "}catch(e){}" +
            "window.__jacCssRunning=false;" +
            "})();";
    }
}
