package com.viitube.proxy;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Mints genuine YouTube BotGuard PO Tokens on Android 4.4.4 using hidden Chromium 30 WebView
 * (for DOM/BotGuard VM only) + Java Conscrypt TLS 1.2 for all network requests.
 */
public final class HoloPoTokenV8 {
    private static final String TAG = "HoloPoTokenV8";
    private static final String BOTGUARD_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36(KHTML, like Gecko)";
    private static final String WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String MAC_SAFARI_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)";
    private static final String IPAD_SAFARI_UA =
            "Mozilla/5.0 (iPad; CPU OS 16_7_10 like Mac OS X) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1,gzip(gfe)";
    private static final String TV_COBALT_UA =
            "Mozilla/5.0 (DirectFB; Linux x86_64) Cobalt/4.13031-qa (unlike Gecko) Starboard/1";
    private static final String VR_UA =
            "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip";
    private static final String REQUEST_KEY = "O43z0dpjhgX20SCx4KAo";
    private static final String JNN_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw";
    private static final String WEB_VERSION = "2.20260907.06.00";

    private static volatile Context appContext;
    private static final Object INIT_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WebView webView;
    private static long expiresAt;
    private static String cachedVisitorData;
    private static long visitorDataAt;

    private static volatile CountDownLatch readyLatch;
    private static volatile CountDownLatch bgLatch;
    private static volatile String bgResponse;
    private static volatile String bgError;

    private static volatile CountDownLatch initDoneLatch;
    private static volatile String initDoneError;

    private static volatile CountDownLatch mintLatch;
    private static volatile String mintU8Result;
    private static volatile String mintError;

    private static final Map<String, String> TOKEN_CACHE = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 128;
        }
    };

    public static final class JsBridge {
        @JavascriptInterface
        public void onReady() {
            if (readyLatch != null) readyLatch.countDown();
        }

        @JavascriptInterface
        public void onBgResult(String response) {
            bgResponse = response;
            if (bgLatch != null) bgLatch.countDown();
        }

        @JavascriptInterface
        public void onBgError(String err) {
            bgError = err;
            if (bgLatch != null) bgLatch.countDown();
        }

        @JavascriptInterface
        public void onInitDone() {
            if (initDoneLatch != null) initDoneLatch.countDown();
        }

        @JavascriptInterface
        public void onInitError(String err) {
            initDoneError = err;
            if (initDoneLatch != null) initDoneLatch.countDown();
        }

        @JavascriptInterface
        public void onToken(String u8Csv) {
            mintU8Result = u8Csv;
            if (mintLatch != null) mintLatch.countDown();
        }

        @JavascriptInterface
        public void onTokenError(String err) {
            mintError = err;
            if (mintLatch != null) mintLatch.countDown();
        }
    }

    private HoloPoTokenV8() {}

    public static void init(Context context) {
        if (context != null && appContext == null) {
            appContext = context.getApplicationContext();
        }
    }

    public static String mint(String identifier) {
        if (identifier == null || identifier.isEmpty() || appContext == null) return "";
        long now = System.currentTimeMillis();
        if (webView != null && now < expiresAt) {
            synchronized (TOKEN_CACHE) {
                String hit = TOKEN_CACHE.get(identifier);
                if (hit != null && !hit.isEmpty()) return hit;
            }
        }
        synchronized (INIT_LOCK) {
            try {
                ensureReady();
                synchronized (TOKEN_CACHE) {
                    String hit = TOKEN_CACHE.get(identifier);
                    if (hit != null && !hit.isEmpty()) return hit;
                }
                String pot = mintInsideWebView(identifier);
                if (pot != null && !pot.isEmpty()) {
                    synchronized (TOKEN_CACHE) {
                        TOKEN_CACHE.put(identifier, pot);
                    }
                    return pot;
                }
            } catch (Throwable t) {
                Log.w(TAG, "mint failed for " + identifier + ": " + t);
                resetWebView();
            }
        }
        return "";
    }

    private static void resetWebView() {
        synchronized (TOKEN_CACHE) {
            TOKEN_CACHE.clear();
        }
        expiresAt = 0L;
        final WebView old = webView;
        webView = null;
        if (old != null) {
            MAIN.post(new Runnable() {
                @Override
                public void run() {
                    try { old.destroy(); } catch (Throwable ignored) {}
                }
            });
        }
    }

    private static void evalJs(final String js) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                WebView wv = webView;
                if (wv == null) return;
                try {
                    wv.evaluateJavascript(js, null);
                } catch (Throwable t) {
                    try { wv.loadUrl("javascript:" + js); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private static void ensureReady() throws Exception {
        long now = System.currentTimeMillis();
        if (webView != null && now < expiresAt) {
            return;
        }
        resetWebView();
        long t0 = System.currentTimeMillis();

        // 1) Fetch BotGuard challenge from /youtubei/v1/att/get using Java Conscrypt TLS 1.2
        String attBody = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\""
                + WEB_VERSION + "\"}},\"engagementType\":\"ENGAGEMENT_TYPE_UNBOUND\"}";
        Map<String, String> attHeaders = new HashMap<String, String>();
        attHeaders.put("Content-Type", "application/json");
        attHeaders.put("User-Agent", BOTGUARD_UA);
        attHeaders.put("Accept", "application/json");
        String attResp = httpPost("https://www.youtube.com/youtubei/v1/att/get?prettyPrint=false", attBody, attHeaders);
        JSONObject attJson = new JSONObject(attResp);
        JSONObject bgc = attJson.getJSONObject("bgChallenge");
        String interpreterHash = bgc.optString("interpreterHash", "");
        String program = bgc.getString("program");
        String globalName = bgc.getString("globalName");
        String stateBlob = bgc.optString("clientExperimentsStateBlob", "");
        String interpUrl = bgc.getJSONObject("interpreterUrl")
                .getString("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue");
        if (interpUrl.startsWith("//")) interpUrl = "https:" + interpUrl;

        String botguardJs = httpGet(interpUrl, BOTGUARD_UA);
        JSONObject challengeData = new JSONObject();
        JSONObject interpJsObj = new JSONObject();
        interpJsObj.put("privateDoNotAccessOrElseSafeScriptWrappedValue", botguardJs);
        interpJsObj.put("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue", interpUrl);
        challengeData.put("interpreterJavascript", interpJsObj);
        challengeData.put("interpreterHash", interpreterHash);
        challengeData.put("program", program);
        challengeData.put("globalName", globalName);
        challengeData.put("clientExperimentsStateBlob", stateBlob);

        final String rawHtml = readAsset("potoken_v8/po_token2.html")
                .replace("</script>", "\nHoloPoBridge.onReady();\n</script>");

        // 2) Create hidden Chromium 30 WebView on main thread and load po_token2.html
        readyLatch = new CountDownLatch(1);
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    WebView wv = new WebView(appContext);
                    WebSettings ws = wv.getSettings();
                    ws.setJavaScriptEnabled(true);
                    ws.setDomStorageEnabled(true);
                    wv.addJavascriptInterface(new JsBridge(), "HoloPoBridge");
                    webView = wv;
                    wv.loadDataWithBaseURL("https://www.youtube.com", rawHtml, "text/html", "utf-8", null);
                } catch (Throwable t) {
                    Log.w(TAG, "WebView init error: " + t);
                    if (readyLatch != null) readyLatch.countDown();
                }
            }
        });

        if (!readyLatch.await(15, TimeUnit.SECONDS) || webView == null) {
            throw new IOException("WebView po_token2.html not ready");
        }

        // 3) Run BotGuard VM inside WebView DOM
        bgResponse = null;
        bgError = null;
        bgLatch = new CountDownLatch(1);
        String runScript =
                "(function(){\n"
                + "  try {\n"
                + "    var data = " + challengeData.toString() + ";\n"
                + "    runBotGuard(data).then(function(res){\n"
                + "      window.webPoSignalOutput = res.webPoSignalOutput;\n"
                + "      if (!res.webPoSignalOutput || !res.webPoSignalOutput.length) {\n"
                + "        HoloPoBridge.onBgError('webPoSignalOutput empty (bgLen=' + (res.botguardResponse ? res.botguardResponse.length : 0) + ')');\n"
                + "        return;\n"
                + "      }\n"
                + "      HoloPoBridge.onBgResult(res.botguardResponse);\n"
                + "    });\n"
                + "  } catch (e) {\n"
                + "    HoloPoBridge.onBgError(String(e) + ' ' + (e && e.stack ? e.stack : ''));\n"
                + "  }\n"
                + "})();";
        evalJs(runScript);

        if (!bgLatch.await(25, TimeUnit.SECONDS)) {
            throw new IOException("WebView BotGuard timed out after 25s");
        }
        if (bgError != null) {
            throw new IOException("WebView BotGuard error: " + bgError);
        }
        if (bgResponse == null || bgResponse.isEmpty()) {
            throw new IOException("Empty WebView BotGuard response");
        }

        // 4) Exchange BotGuard response for Integrity Token via GenerateIT
        Map<String, String> itHeaders = new HashMap<String, String>();
        itHeaders.put("User-Agent", BOTGUARD_UA);
        itHeaders.put("Accept", "application/json");
        itHeaders.put("Content-Type", "application/json+protobuf");
        itHeaders.put("x-goog-api-key", JNN_API_KEY);
        itHeaders.put("x-user-agent", "grpc-web-javascript/0.1");
        itHeaders.put("Origin", "https://www.youtube.com");
        itHeaders.put("Referer", "https://www.youtube.com/");
        String itBody = "[ \"" + REQUEST_KEY + "\", " + JSONObject.quote(bgResponse) + " ]";
        String itResp = httpPost("https://www.youtube.com/api/jnn/v1/GenerateIT", itBody, itHeaders);
        JSONArray itArr = new JSONArray(itResp);
        if (itArr.length() < 2) {
            throw new IOException("Bad GenerateIT response: " + itResp);
        }
        String itB64 = itArr.getString(0);
        long ttlSec = itArr.getLong(1);
        byte[] itBytes = decodeFlexibleBase64(itB64);
        String itU8Js = toUint8ArrayJs(itBytes);

        // 5) Obtain mintCallback from webPoSignalOutput[0](integrityToken) inside WebView
        initDoneError = null;
        initDoneLatch = new CountDownLatch(1);
        String initMintJs =
                "(function(){\n"
                + "  try {\n"
                + "    var getMinter = window.webPoSignalOutput[0];\n"
                + "    window.mintCallback = getMinter(" + itU8Js + ");\n"
                + "    if (typeof window.mintCallback !== 'function') {\n"
                + "      HoloPoBridge.onInitError('mintCallback not a function: ' + typeof window.mintCallback);\n"
                + "      return;\n"
                + "    }\n"
                + "    window.webPoSignalOutput = null;\n"
                + "    HoloPoBridge.onInitDone();\n"
                + "  } catch (e) {\n"
                + "    HoloPoBridge.onInitError(String(e));\n"
                + "  }\n"
                + "})();";
        evalJs(initMintJs);

        if (!initDoneLatch.await(10, TimeUnit.SECONDS)) {
            throw new IOException("mintCallback init timed out");
        }
        if (initDoneError != null) {
            throw new IOException("mintCallback init error: " + initDoneError);
        }

        long validSec = Math.max(600L, ttlSec - 600L);
        expiresAt = System.currentTimeMillis() + validSec * 1000L;
        Log.i(TAG, "BotGuard WebView ready in " + (System.currentTimeMillis() - t0)
                + "ms (ttl=" + ttlSec + "s, itLen=" + itBytes.length + ")");
    }

    private static String mintInsideWebView(String identifier) throws Exception {
        String idU8Js = toUint8ArrayJs(identifier.getBytes("UTF-8"));
        mintU8Result = null;
        mintError = null;
        mintLatch = new CountDownLatch(1);

        String mintJs =
                "(function(){\n"
                + "  try {\n"
                + "    var u8 = obtainPoToken(" + idU8Js + ");\n"
                + "    var out = '';\n"
                + "    for (var i = 0; i < u8.length; i++) {\n"
                + "      if (i > 0) out += ',';\n"
                + "      out += u8[i];\n"
                + "    }\n"
                + "    HoloPoBridge.onToken(out);\n"
                + "  } catch (e) {\n"
                + "    HoloPoBridge.onTokenError(String(e));\n"
                + "  }\n"
                + "})();";
        evalJs(mintJs);

        if (!mintLatch.await(10, TimeUnit.SECONDS)) {
            throw new IOException("obtainPoToken timed out");
        }
        if (mintError != null) {
            throw new IOException("obtainPoToken error: " + mintError);
        }
        if (mintU8Result == null || mintU8Result.isEmpty()) {
            throw new IOException("Empty obtainPoToken result");
        }
        String[] parts = mintU8Result.split(",");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) (Integer.parseInt(parts[i].trim()) & 0xFF);
        }
        String pot = Base64.encodeToString(out, Base64.NO_WRAP).replace('+', '-').replace('/', '_');
        Log.i(TAG, "Minted PoToken (" + pot.length() + " chars) for " + identifier);
        return pot;
    }

    public static synchronized String fetchFreshVisitorData() {
        long now = System.currentTimeMillis();
        if (cachedVisitorData != null && !cachedVisitorData.isEmpty() && now - visitorDataAt < 3L * 3600 * 1000) {
            return cachedVisitorData;
        }
        try {
            String body = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\""
                    + WEB_VERSION + "\",\"hl\":\"ru\",\"gl\":\"RU\"}}}";
            Map<String, String> h = new HashMap<String, String>();
            h.put("Content-Type", "application/json");
            h.put("User-Agent", WEB_UA);
            String resp = httpPost("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false", body, h);
            JSONObject obj = new JSONObject(resp);
            JSONObject rc = obj.optJSONObject("responseContext");
            String vd = rc != null ? rc.optString("visitorData", "") : "";
            if (!vd.isEmpty()) {
                cachedVisitorData = vd;
                visitorDataAt = now;
                Log.i(TAG, "Fetched fresh visitorData (" + vd.length() + " chars)");
                return vd;
            }
        } catch (Throwable t) {
            Log.w(TAG, "fetchFreshVisitorData failed: " + t);
        }
        return "";
    }

    public static void addMuxCandidates(List<JSONObject> out, String videoId, Config cfg) {
        if (appContext == null) return;
        try {
            int maxHeight = 1080;
            if (cfg != null) {
                String mode = cfg.getString("playback_mode", "mux1080");
                if ("mux720".equals(mode)) maxHeight = 720;
            }
            String vd = fetchFreshVisitorData();
            String sts = "";
            try { sts = PlayerLookup.signatureTimestamp(cfg); } catch (Throwable ignored) {}

            // 1) Fast path: TV_DOWNGRADED (TVHTML5 5.20260901, Cobalt 4.13031) - direct 1080p/720p H.264 + AAC, no SABR, no PoToken wait!
            if (tryTvDowngraded(out, videoId, vd, sts, maxHeight, false)) {
                return;
            }
            // 2) Signed-in TV_DOWNGRADED fallback (handles age-restricted / login-gated videos)
            if (YouTubeAuth.signedIn() && tryTvDowngraded(out, videoId, vd, sts, maxHeight, true)) {
                return;
            }
            // 3) PoToken fallback (ANDROID_VR with WebView BotGuard PO Token)
            if (vd.isEmpty()) return;
            String gvsPot = mint(vd);
            if (gvsPot.isEmpty()) return;
            String contentPot = mint(videoId);
            if (contentPot.isEmpty()) contentPot = gvsPot;

            try {
                JSONObject cli = new JSONObject();
                cli.put("clientName", "ANDROID_VR");
                cli.put("clientVersion", "1.65.10");
                cli.put("clientScreen", "WATCH");
                cli.put("userAgent", VR_UA);
                cli.put("osName", "Android");
                cli.put("osVersion", "12");
                cli.put("androidSdkVersion", 32);
                cli.put("deviceMake", "Oculus");
                cli.put("deviceModel", "Quest 3");
                cli.put("hl", HoloCategoriesEndpoint.deviceHl());
                cli.put("gl", HoloCategoriesEndpoint.deviceGl());
                cli.put("visitorData", vd);

                JSONObject body = new JSONObject();
                body.put("context", new JSONObject().put("client", cli));
                body.put("videoId", videoId);
                body.put("contentCheckOk", true);
                body.put("racyCheckOk", true);
                body.put("serviceIntegrityDimensions", new JSONObject().put("poToken", contentPot));

                Map<String, String> h = new HashMap<String, String>();
                h.put("Content-Type", "application/json");
                h.put("User-Agent", VR_UA);
                h.put("X-YouTube-Client-Name", "28");
                h.put("X-YouTube-Client-Version", "1.65.10");
                h.put("X-Goog-Visitor-Id", vd);
                h.put("Origin", "https://www.youtube.com");
                h.put("Referer", "https://www.youtube.com/watch?v=" + videoId);

                String raw = httpPost("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", body.toString(), h);
                JSONObject resp = new JSONObject(raw);
                if (trimAndSolveMuxPair(resp, maxHeight, gvsPot, "ANDROID_VR_POT", videoId)) {
                    out.add(resp);
                }
            } catch (Throwable t) {
                Log.w(TAG, "ANDROID_VR_POT fallback failed for " + videoId + ": " + t);
            }
        } catch (Throwable t) {
            Log.w(TAG, "addMuxCandidates failed for " + videoId + ": " + t);
        }
    }

    private static boolean tryTvDowngraded(
            List<JSONObject> out, String videoId, String vd, String sts, int maxHeight, boolean signedIn) {
        String tagName = signedIn ? "TV_DOWNGRADED_AUTH" : "TV_DOWNGRADED";
        try {
            JSONObject cli = new JSONObject();
            cli.put("clientName", "TVHTML5");
            cli.put("clientVersion", "5.20260901");
            cli.put("clientScreen", "WATCH");
            cli.put("userAgent", TV_COBALT_UA);
            cli.put("hl", HoloCategoriesEndpoint.deviceHl());
            cli.put("gl", HoloCategoriesEndpoint.deviceGl());
            if (vd != null && !vd.isEmpty()) {
                cli.put("visitorData", vd);
            }

            JSONObject body = new JSONObject();
            body.put("context", new JSONObject().put("client", cli));
            body.put("videoId", videoId);
            body.put("contentCheckOk", true);
            body.put("racyCheckOk", true);
            if (sts != null && !sts.isEmpty()) {
                JSONObject cpc = new JSONObject();
                cpc.put("html5Preference", "HTML5_PREF_WANTS");
                try {
                    cpc.put("signatureTimestamp", Integer.parseInt(sts));
                } catch (Exception e) {
                    cpc.put("signatureTimestamp", sts);
                }
                body.put("playbackContext", new JSONObject().put("contentPlaybackContext", cpc));
            }

            Map<String, String> h = new HashMap<String, String>();
            h.put("Content-Type", "application/json");
            h.put("User-Agent", TV_COBALT_UA);
            h.put("X-YouTube-Client-Name", "7");
            h.put("X-YouTube-Client-Version", "5.20260901");
            if (vd != null && !vd.isEmpty()) {
                h.put("X-Goog-Visitor-Id", vd);
            }
            h.put("Origin", "https://www.youtube.com");
            h.put("Referer", "https://www.youtube.com/tv");
            if (signedIn) {
                YouTubeAuth.sign(h, "https://www.youtube.com");
            }

            String raw = httpPost("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", body.toString(), h);
            JSONObject resp = new JSONObject(raw);
            if (trimAndSolveMuxPair(resp, maxHeight, "", tagName, videoId)) {
                out.add(resp);
                return true;
            }
            JSONObject ps = resp.optJSONObject("playabilityStatus");
            Log.w(TAG, tagName + " no mux pair for " + videoId
                    + " status=" + (ps != null ? ps.optString("status") : "null")
                    + " reason=" + (ps != null ? ps.optString("reason") : ""));
        } catch (Throwable t) {
            Log.w(TAG, tagName + " failed for " + videoId + ": " + t);
        }
        return false;
    }

    /**
     * Picks the single best H.264 MP4 video (<= maxHeight) and AAC MP4 audio WITHOUT solving all
     * unused formats in V8, then resolves ONLY those 2 URLs and trims adaptiveFormats to [video, audio].
     */
    private static boolean trimAndSolveMuxPair(
            JSONObject resp, int maxHeight, String gvsPot, String tagName, String videoId) {
        JSONObject sd = resp.optJSONObject("streamingData");
        if (sd == null) return false;
        JSONArray af = sd.optJSONArray("adaptiveFormats");
        if (af == null || af.length() == 0) return false;

        JSONObject bestVideo = null;
        int bestVScore = Integer.MIN_VALUE;
        JSONObject bestAudio = null;
        long bestAScore = Long.MIN_VALUE;

        for (int i = 0; i < af.length(); i++) {
            JSONObject f = af.optJSONObject(i);
            if (f == null) continue;
            if (f.optJSONObject("initRange") == null || f.optJSONObject("indexRange") == null) continue;
            if (!hasPlayableSource(f)) continue;

            String mime = f.optString("mimeType", "").toLowerCase(java.util.Locale.US);
            int semi = mime.indexOf(';');
            String base = semi >= 0 ? mime.substring(0, semi).trim() : mime;

            if ("video/mp4".equals(base) && mime.contains("avc1")) {
                int h = formatHeight(f);
                if (h <= 0 || h > maxHeight) continue;
                int fps = f.optInt("fps", 30);
                // Exynos 5250 MFC hardware decoder is H.264 Level 4.0 (max 1080p30 / 720p60).
                // Feeding 1080p60 (High@L4.2, itag 299) causes 70%+ dropped frames and video freezes while audio continues.
                if (h > 720 && fps > 35) continue;
                int score = h * 10 + (fps > 35 ? 1 : 0);
                if (score > bestVScore) {
                    bestVScore = score;
                    bestVideo = f;
                }
            } else if ("audio/mp4".equals(base)) {
                JSONObject at = f.optJSONObject("audioTrack");
                boolean isDef = (at == null) || at.optBoolean("audioIsDefault", false);
                boolean isDrc = f.optBoolean("isDrc", false);
                long br = f.optInt("averageBitrate", f.optInt("bitrate", 0));
                long score = (isDef ? 2000000000L : 0L) + (isDrc ? 0L : 1000000000L) + br;
                if (score > bestAScore) {
                    bestAScore = score;
                    bestAudio = f;
                }
            }
        }

        if (bestVideo == null || bestAudio == null) return false;

        try {
            if (gvsPot != null && !gvsPot.isEmpty()) {
                bestVideo.put("_holoPot", gvsPot);
                bestAudio.put("_holoPot", gvsPot);
            }
            String vUrl = HoloJsSolver.resolveFormatUrl(bestVideo);
            String aUrl = HoloJsSolver.resolveFormatUrl(bestAudio);
            if (vUrl == null || vUrl.isEmpty() || aUrl == null || aUrl.isEmpty()) return false;

            bestVideo.put("url", vUrl);
            bestVideo.put("_holoSolved", true);
            bestVideo.remove("signatureCipher");
            bestVideo.remove("cipher");
            bestAudio.put("url", aUrl);
            bestAudio.put("_holoSolved", true);
            bestAudio.remove("signatureCipher");
            bestAudio.remove("cipher");

            JSONArray trimmed = new JSONArray();
            trimmed.put(bestVideo);
            trimmed.put(bestAudio);
            sd.put("adaptiveFormats", trimmed);

            Log.i(TAG, tagName + " ready for " + videoId
                    + ": v_itag=" + bestVideo.optInt("itag")
                    + " (" + bestVideo.optInt("width") + "x" + bestVideo.optInt("height")
                    + "@" + bestVideo.optInt("fps") + ")"
                    + " + a_itag=" + bestAudio.optInt("itag"));
            return true;
        } catch (Throwable t) {
            Log.w(TAG, tagName + " solve failed for " + videoId + ": " + t);
            return false;
        }
    }

    private static boolean hasPlayableSource(JSONObject f) {
        return !f.optString("url", "").isEmpty()
                || !f.optString("signatureCipher", "").isEmpty()
                || !f.optString("cipher", "").isEmpty();
    }

    private static int formatHeight(JSONObject f) {
        int w = f.optInt("width", 0);
        int h = f.optInt("height", 0);
        if (w > 0 && h > 0) return Math.min(w, h);
        return h;
    }

    private static void tagPot(JSONArray arr, String pot) {
        if (arr == null || pot == null || pot.isEmpty()) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject f = arr.optJSONObject(i);
            if (f != null) {
                try { f.put("_holoPot", pot); } catch (Throwable ignored) {}
            }
        }
    }

    private static byte[] decodeFlexibleBase64(String b64) {
        String s = b64.replace('-', '+').replace('_', '/').replace('.', '=');
        while (s.length() % 4 != 0) s += "=";
        return Base64.decode(s, Base64.DEFAULT);
    }

    private static String toUint8ArrayJs(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 4 + 20);
        sb.append("new Uint8Array([");
        for (int i = 0; i < bytes.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(bytes[i] & 0xFF);
        }
        sb.append("])");
        return sb.toString();
    }

    private static String httpGet(String url, String ua) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        c.setRequestProperty("User-Agent", ua);
        int rc = c.getResponseCode();
        String s = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (rc < 200 || rc >= 300) throw new IOException("HTTP " + rc + " GET " + url);
        return s;
    }

    private static String httpPost(String url, String body, Map<String, String> headers) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        byte[] data = body.getBytes("UTF-8");
        c.setFixedLengthStreamingMode(data.length);
        OutputStream os = c.getOutputStream();
        try {
            os.write(data);
        } finally {
            os.close();
        }
        int rc = c.getResponseCode();
        String s = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (rc < 200 || rc >= 300) {
            throw new IOException("HTTP " + rc + " POST " + url + ": " + (s.length() > 300 ? s.substring(0, 300) : s));
        }
        return s;
    }

    private static String readAsset(String path) throws IOException {
        InputStream is = appContext.getAssets().open(path);
        return readAll(is);
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        try {
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            try { is.close(); } catch (Throwable ignored) {}
        }
        return new String(out.toByteArray(), "UTF-8");
    }
}
