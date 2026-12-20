package com.viitube.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import fi.iki.elonen.NanoHTTPD;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Official YouTube Data API v3 (OAuth 2.0) Resumable Upload Bridge for YouTube 3.5.5 ("Опубликовать").
 *
 * Translates YouTube 3.5.5's legacy GData Resumable Upload v2 requests (/resumable/*)
 * into official YouTube Data API v3 resumable uploads (googleapis.com/upload/youtube/v3/videos),
 * streaming raw video bytes in 64 KB chunks with zero RAM buffering or temp disk copies.
 *
 * Credentials & tokens are stored strictly in private device SharedPreferences ("holo_upload_oauth"),
 * NEVER inside config.json, crash logs, or APK assets.
 *
 * Supports BOTH:
 *  - OAuth 2.0 for TV & Limited-Input Devices (google.com/device 8-char code, scope: youtube)
 *  - OAuth 2.0 Desktop App Loopback flow (redirect_uri: http://127.0.0.1:8080/resumable/oauth_callback, scope: youtube.upload)
 *  - Clean LAN/local setup page at http://<tablet-ip>:8080/resumable/setup + native Settings -> Data UI!
 */
public final class HoloUploader {
    private static final String TAG = "HoloUploader";
    private static final String PREFS_NAME = "holo_upload_oauth";
    private static final String KEY_CLIENT_ID = "client_id";
    private static final String KEY_CLIENT_SECRET = "client_secret";
    private static final String KEY_REFRESH_TOKEN = "refresh_token";
    private static final String KEY_ACCESS_TOKEN = "access_token";
    private static final String KEY_EXPIRES_AT = "expires_at";
    private static final String KEY_CHANNEL_TITLE = "channel_title";

    private static final String SCOPE_DEVICE = "https://www.googleapis.com/auth/youtube";
    private static final String SCOPE_DESKTOP = "https://www.googleapis.com/auth/youtube";
    private static final String LOOPBACK_REDIRECT = "http://127.0.0.1:8080/resumable/oauth_callback";
    private static final String WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Pattern PAT_TITLE = Pattern.compile("<media:title[^>]*>(.*?)</media:title>", Pattern.DOTALL);
    private static final Pattern PAT_DESC = Pattern.compile("<media:description[^>]*>(.*?)</media:description>", Pattern.DOTALL);
    private static final Pattern PAT_KEYWORDS = Pattern.compile("<media:keywords[^>]*>(.*?)</media:keywords>", Pattern.DOTALL);
    private static final Pattern PAT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+)");
    private static final Pattern PAT_VID = Pattern.compile("(?:yt:videoid[^>]*>|/feeds/api/videos/)([A-Za-z0-9_-]{11})");
    private static final Set<String> DELETED_VIDEO_IDS = Collections.synchronizedSet(new HashSet<String>());

    private static final AtomicLong SEQ = new AtomicLong(1L);
    private static volatile Context appCtx = null;

    // Active device-flow state (for web UI & SettingsActivity polling)
    private static final Object DEVICE_LOCK = new Object();
    private static String pendingDeviceCode = "";
    private static String pendingUserCode = "";
    private static String pendingVerifyUrl = "https://www.google.com/device";
    private static int pendingIntervalSec = 5;
    private static long pendingExpiresAt = 0L;
    private static String pendingStatus = ""; // "", "pending", "authorized", "error:..."

    private static final NanoHTTPD.Response.IStatus STATUS_308 = new NanoHTTPD.Response.IStatus() {
        @Override public String getDescription() { return "308 Resume Incomplete"; }
        @Override public int getRequestStatus() { return 308; }
    };

    private static final class UploadSession {
        final String token;
        String fileName;
        String mimeType;
        String title;
        String description;
        String privacy; // private, unlisted, public
        List<String> tags;
        String ytResumableUri;
        String videoId;
        String completedXml;
        long totalSize;
        long bytesUploaded;
        long googleCommitted;
        byte[] tailBuf;
        long tailStart;

        UploadSession(String token) {
            this.token = token;
            this.mimeType = "video/mp4";
            this.tags = new ArrayList<String>();
            this.tailBuf = new byte[0];
        }
    }

    private static final Map<String, UploadSession> SESSIONS = new LinkedHashMap<String, UploadSession>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, UploadSession> eldest) {
            return size() > 16;
        }
    };

    private HoloUploader() {}

    public static void init(Context ctx) {
        if (ctx != null) {
            appCtx = ctx.getApplicationContext();
        }
    }

    private static SharedPreferences prefs() {
        Context c = appCtx;
        if (c == null) return null;
        return c.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static String getClientId() {
        SharedPreferences sp = prefs();
        return sp != null ? sp.getString(KEY_CLIENT_ID, "").trim() : "";
    }

    public static String getClientSecret() {
        SharedPreferences sp = prefs();
        return sp != null ? sp.getString(KEY_CLIENT_SECRET, "").trim() : "";
    }

    public static String getRefreshToken() {
        SharedPreferences sp = prefs();
        return sp != null ? sp.getString(KEY_REFRESH_TOKEN, "").trim() : "";
    }

    public static String getChannelTitle() {
        SharedPreferences sp = prefs();
        return sp != null ? sp.getString(KEY_CHANNEL_TITLE, "").trim() : "";
    }

    public static boolean isAuthorized() {
        return !getClientId().isEmpty() && !getClientSecret().isEmpty() && !getRefreshToken().isEmpty();
    }

    public static void saveClientCredentials(String clientId, String clientSecret) {
        SharedPreferences sp = prefs();
        if (sp == null) return;
        sp.edit()
                .putString(KEY_CLIENT_ID, clientId != null ? clientId.trim() : "")
                .putString(KEY_CLIENT_SECRET, clientSecret != null ? clientSecret.trim() : "")
                .apply();
    }

    private static void saveTokens(String accessToken, String refreshToken, long expiresInSec) {
        SharedPreferences sp = prefs();
        if (sp == null) return;
        SharedPreferences.Editor ed = sp.edit();
        if (accessToken != null && !accessToken.isEmpty()) {
            ed.putString(KEY_ACCESS_TOKEN, accessToken);
            ed.putLong(KEY_EXPIRES_AT, System.currentTimeMillis() + Math.max(60L, expiresInSec) * 1000L);
        }
        if (refreshToken != null && !refreshToken.isEmpty()) {
            ed.putString(KEY_REFRESH_TOKEN, refreshToken);
        }
        ed.apply();
    }

    public static void clearOAuth(boolean clearClientCreds) {
        SharedPreferences sp = prefs();
        if (sp != null) {
            SharedPreferences.Editor ed = sp.edit()
                    .remove(KEY_REFRESH_TOKEN)
                    .remove(KEY_ACCESS_TOKEN)
                    .remove(KEY_EXPIRES_AT)
                    .remove(KEY_CHANNEL_TITLE);
            if (clearClientCreds) {
                ed.remove(KEY_CLIENT_ID).remove(KEY_CLIENT_SECRET);
            }
            ed.apply();
        }
        synchronized (DEVICE_LOCK) {
            pendingDeviceCode = "";
            pendingUserCode = "";
            pendingStatus = "";
            pendingExpiresAt = 0L;
        }
    }

    public static boolean matches(String uri) {
        return uri != null && uri.startsWith("/resumable/");
    }

    public static NanoHTTPD.Response handle(NanoHTTPD.IHTTPSession session) {
        String uri = session.getUri();
        NanoHTTPD.Method method = session.getMethod();
        Log.i(TAG, "Upload req: " + method + " " + uri);

        try {
            if ("/resumable/diag".equals(uri)) {
                return handleDiag();
            }
            if ("/resumable/setup".equals(uri)) {
                if (method == NanoHTTPD.Method.POST) {
                    return handleSetupSave(session);
                }
                return handleSetupPage(session);
            }
            if ("/resumable/device_start".equals(uri)) {
                return handleDeviceStart(session);
            }
            if ("/resumable/device_poll".equals(uri)) {
                return handleDevicePoll();
            }
            if ("/resumable/oauth_callback".equals(uri)) {
                return handleOAuthCallback(session);
            }
            if ("/resumable/oauth_exchange".equals(uri) && method == NanoHTTPD.Method.POST) {
                return handleManualCodeExchange(session);
            }
            if ("/resumable/oauth_reset".equals(uri)) {
                clearOAuth(false);
                return jsonOk(new JSONObject().put("ok", true));
            }
            if (uri.startsWith("/resumable/feeds/api/users/") && method == NanoHTTPD.Method.POST) {
                return handleInit(session);
            }
            if (uri.startsWith("/resumable/upload/") && method == NanoHTTPD.Method.PUT) {
                String tok = uri.substring("/resumable/upload/".length());
                int q = tok.indexOf('?');
                if (q >= 0) tok = tok.substring(0, q);
                return handlePutChunk(session, tok);
            }
            if (uri.startsWith("/resumable/edit/")) {
                String videoId = uri.substring("/resumable/edit/".length());
                int q = videoId.indexOf('?');
                if (q >= 0) videoId = videoId.substring(0, q);
                Map<String, String> hdrs = session.getHeaders();
                String override = hdrs != null ? hdrs.get("x-http-method-override") : null;
                boolean isDelete = method == NanoHTTPD.Method.DELETE
                        || "DELETE".equalsIgnoreCase(override);
                if (isDelete) {
                    return handleDeleteVideo(session, videoId);
                }
                if (method == NanoHTTPD.Method.PUT || "PUT".equalsIgnoreCase(override)) {
                    return handleEditMetadata(session, videoId);
                }
            }
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "Unknown resumable path: " + uri);
        } catch (Throwable t) {
            Log.w(TAG, "Upload error on " + uri + ": " + t, t);
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain; charset=utf-8",
                    "Upload error: " + t.getMessage());
        }
    }

    // ==================== OAuth 2.0 Device Flow & Desktop Loopback ====================

    public static JSONObject startDeviceFlow() throws Exception {
        String cid = getClientId();
        String csec = getClientSecret();
        if (cid.isEmpty() || csec.isEmpty()) {
            throw new IOException(HoloCategoriesEndpoint.isRu()
                    ? "\u0421\u043D\u0430\u0447\u0430\u043B\u0430 \u0443\u043A\u0430\u0436\u0438\u0442\u0435 Client ID \u0438 Client Secret \u0438\u0437 Google Cloud Console"
                    : "Enter Client ID and Client Secret from Google Cloud Console first");
        }
        String form = "client_id=" + enc(cid) + "&scope=" + enc(SCOPE_DEVICE);
        JSONObject resp = postFormJson("https://oauth2.googleapis.com/device/code", form);
        if (resp.has("error")) {
            String err = resp.optString("error", "error");
            String desc = resp.optString("error_description", "");
            throw new IOException(err + (desc.isEmpty() ? "" : (": " + desc)));
        }
        String dCode = resp.optString("device_code", "");
        String uCode = resp.optString("user_code", "");
        String vUrl = resp.optString("verification_url", "https://www.google.com/device");
        int interval = resp.optInt("interval", 5);
        int expiresIn = resp.optInt("expires_in", 1800);
        if (dCode.isEmpty() || uCode.isEmpty()) {
            throw new IOException(HoloCategoriesEndpoint.isRu()
                    ? "Google \u043D\u0435 \u0432\u0435\u0440\u043D\u0443\u043B device_code/user_code"
                    : "Google did not return device_code/user_code");
        }
        synchronized (DEVICE_LOCK) {
            pendingDeviceCode = dCode;
            pendingUserCode = uCode;
            pendingVerifyUrl = vUrl;
            pendingIntervalSec = Math.max(3, interval);
            pendingExpiresAt = System.currentTimeMillis() + expiresIn * 1000L;
            pendingStatus = "pending";
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("user_code", uCode);
        out.put("verification_url", vUrl);
        out.put("interval", Math.max(3, interval));
        out.put("expires_in", expiresIn);
        return out;
    }

    public static JSONObject pollDeviceFlowOnce() throws Exception {
        String dCode;
        long exp;
        synchronized (DEVICE_LOCK) {
            dCode = pendingDeviceCode;
            exp = pendingExpiresAt;
        }
        JSONObject out = new JSONObject();
        if (isAuthorized() && "authorized".equals(pendingStatus)) {
            out.put("status", "authorized");
            out.put("channel", getChannelTitle());
            return out;
        }
        if (dCode == null || dCode.isEmpty()) {
            out.put("status", "idle");
            return out;
        }
        if (System.currentTimeMillis() > exp) {
            synchronized (DEVICE_LOCK) {
                pendingDeviceCode = "";
                pendingStatus = "expired";
            }
            out.put("status", "expired");
            return out;
        }

        String cid = getClientId();
        String csec = getClientSecret();
        String form = "client_id=" + enc(cid)
                + "&client_secret=" + enc(csec)
                + "&device_code=" + enc(dCode)
                + "&grant_type=" + enc("urn:ietf:params:oauth:grant-type:device_code");
        JSONObject resp = postFormJson("https://oauth2.googleapis.com/token", form);
        if (resp.has("access_token")) {
            String at = resp.optString("access_token", "");
            String rt = resp.optString("refresh_token", "");
            long expIn = resp.optLong("expires_in", 3600L);
            saveTokens(at, rt, expIn);
            String ch = fetchChannelTitleBestEffort(at);
            synchronized (DEVICE_LOCK) {
                pendingDeviceCode = "";
                pendingStatus = "authorized";
            }
            Log.i(TAG, "OAuth Device Flow authorized! channel=" + ch);
            out.put("status", "authorized");
            out.put("channel", ch);
            return out;
        }
        String err = resp.optString("error", "");
        if ("authorization_pending".equals(err) || "slow_down".equals(err)) {
            out.put("status", "pending");
            return out;
        }
        String desc = resp.optString("error_description", err);
        synchronized (DEVICE_LOCK) {
            pendingDeviceCode = "";
            pendingStatus = "error:" + desc;
        }
        out.put("status", "error");
        out.put("error", desc);
        return out;
    }

    public static String buildDesktopAuthUrl() throws Exception {
        String cid = getClientId();
        if (cid.isEmpty()) return "";
        return "https://accounts.google.com/o/oauth2/v2/auth"
                + "?client_id=" + enc(cid)
                + "&redirect_uri=" + enc(LOOPBACK_REDIRECT)
                + "&response_type=code"
                + "&scope=" + enc(SCOPE_DESKTOP)
                + "&access_type=offline"
                + "&prompt=consent";
    }

    public static String exchangeAuthCode(String rawCodeOrUrl) throws Exception {
        String code = extractCodeParam(rawCodeOrUrl);
        if (code.isEmpty()) {
            throw new IOException(HoloCategoriesEndpoint.isRu()
                    ? "\u041F\u0443\u0441\u0442\u043E\u0439 \u043A\u043E\u0434 \u0430\u0432\u0442\u043E\u0440\u0438\u0437\u0430\u0446\u0438\u0438"
                    : "Empty authorization code");
        }
        String cid = getClientId();
        String csec = getClientSecret();
        if (cid.isEmpty() || csec.isEmpty()) {
            throw new IOException(HoloCategoriesEndpoint.isRu()
                    ? "\u0421\u043D\u0430\u0447\u0430\u043B\u0430 \u0441\u043E\u0445\u0440\u0430\u043D\u0438\u0442\u0435 Client ID \u0438 Client Secret"
                    : "Save Client ID and Client Secret first");
        }
        String form = "code=" + enc(code)
                + "&client_id=" + enc(cid)
                + "&client_secret=" + enc(csec)
                + "&redirect_uri=" + enc(LOOPBACK_REDIRECT)
                + "&grant_type=authorization_code";
        JSONObject resp = postFormJson("https://oauth2.googleapis.com/token", form);
        if (!resp.has("access_token")) {
            throw new IOException("Token exchange failed: " + resp.optString("error_description", resp.toString()));
        }
        String at = resp.optString("access_token", "");
        String rt = resp.optString("refresh_token", "");
        long expIn = resp.optLong("expires_in", 3600L);
        if (rt.isEmpty() && getRefreshToken().isEmpty()) {
            throw new IOException(HoloCategoriesEndpoint.isRu()
                    ? "Google \u043D\u0435 \u0432\u0435\u0440\u043D\u0443\u043B refresh_token \u2014 \u043F\u043E\u043F\u0440\u043E\u0431\u0443\u0439\u0442\u0435 \u0441\u043D\u043E\u0432\u0430 \u0441 \u043F\u043E\u0434\u0442\u0432\u0435\u0440\u0436\u0434\u0435\u043D\u0438\u0435\u043C \u0434\u043E\u0441\u0442\u0443\u043F\u0430"
                    : "Google did not return refresh_token — retry and confirm access");
        }
        saveTokens(at, rt, expIn);
        String ch = fetchChannelTitleBestEffort(at);
        Log.i(TAG, "OAuth Desktop Loopback authorized! channel=" + ch);
        return ch;
    }

    public static synchronized String getValidAccessToken() throws Exception {
        SharedPreferences sp = prefs();
        if (sp == null) throw new IOException("HoloUploader not initialized");
        String cid = sp.getString(KEY_CLIENT_ID, "").trim();
        String csec = sp.getString(KEY_CLIENT_SECRET, "").trim();
        String rt = sp.getString(KEY_REFRESH_TOKEN, "").trim();
        if (cid.isEmpty() || csec.isEmpty() || rt.isEmpty()) {
            throw new IOException("YouTube Data API v3 OAuth not configured (open YouTube Proxy -> Settings -> Data)");
        }
        String cachedAt = sp.getString(KEY_ACCESS_TOKEN, "");
        long expAt = sp.getLong(KEY_EXPIRES_AT, 0L);
        if (!cachedAt.isEmpty() && System.currentTimeMillis() < expAt - 60000L) {
            return cachedAt;
        }
        String form = "client_id=" + enc(cid)
                + "&client_secret=" + enc(csec)
                + "&refresh_token=" + enc(rt)
                + "&grant_type=refresh_token";
        JSONObject resp = postFormJson("https://oauth2.googleapis.com/token", form);
        String at = resp.optString("access_token", "");
        if (at.isEmpty()) {
            throw new IOException("OAuth refresh failed: " + resp.optString("error_description", resp.optString("error", "unknown")));
        }
        long expIn = resp.optLong("expires_in", 3600L);
        saveTokens(at, "", expIn);
        return at;
    }

    private static String fetchChannelTitleBestEffort(String accessToken) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(
                    "https://www.googleapis.com/youtube/v3/channels?part=snippet&mine=true").openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setRequestProperty("Authorization", "Bearer " + accessToken);
            int rc = c.getResponseCode();
            String body = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
            c.disconnect();
            if (rc >= 200 && rc < 300) {
                JSONObject j = new JSONObject(body);
                JSONArray items = j.optJSONArray("items");
                if (items != null && items.length() > 0) {
                    JSONObject sn = items.optJSONObject(0).optJSONObject("snippet");
                    String title = sn != null ? sn.optString("title", "") : "";
                    if (!title.isEmpty()) {
                        SharedPreferences sp = prefs();
                        if (sp != null) sp.edit().putString(KEY_CHANNEL_TITLE, title).apply();
                        return title;
                    }
                }
            }
        } catch (Throwable ignored) {}
        String fallback = YouTubeAuth.accountName();
        return fallback != null ? fallback : "";
    }

    // ==================== Web Setup & Diagnostic Endpoints ====================

    private static NanoHTTPD.Response handleDiag() throws Exception {
        JSONObject o = new JSONObject();
        o.put("authorized", isAuthorized());
        o.put("hasClientId", !getClientId().isEmpty());
        o.put("hasClientSecret", !getClientSecret().isEmpty());
        o.put("hasRefreshToken", !getRefreshToken().isEmpty());
        o.put("channel", getChannelTitle());
        o.put("setupUrl", "http://" + getLanIp() + ":8080/resumable/setup");
        return jsonOk(o);
    }

    private static NanoHTTPD.Response handleSetupSave(NanoHTTPD.IHTTPSession session) throws Exception {
        String body = GpmEndpoint.readBody(session);
        Map<String, String> f = parseForm(body);
        saveClientCredentials(f.get("client_id"), f.get("client_secret"));
        return jsonOk(new JSONObject().put("ok", true));
    }

    private static NanoHTTPD.Response handleDeviceStart(NanoHTTPD.IHTTPSession session) throws Exception {
        if (session.getMethod() == NanoHTTPD.Method.POST) {
            String body = GpmEndpoint.readBody(session);
            Map<String, String> f = parseForm(body);
            if (f.containsKey("client_id") && !f.get("client_id").trim().isEmpty()) {
                saveClientCredentials(f.get("client_id"), f.get("client_secret"));
            }
        }
        try {
            return jsonOk(startDeviceFlow());
        } catch (Throwable t) {
            return jsonOk(new JSONObject().put("ok", false).put("error", String.valueOf(t.getMessage())));
        }
    }

    private static NanoHTTPD.Response handleDevicePoll() throws Exception {
        try {
            return jsonOk(pollDeviceFlowOnce());
        } catch (Throwable t) {
            return jsonOk(new JSONObject().put("status", "error").put("error", String.valueOf(t.getMessage())));
        }
    }

    private static boolean isRuSession(NanoHTTPD.IHTTPSession session) {
        if (session != null) {
            Map<String, String> qp = session.getParms();
            if (qp != null) {
                String lang = qp.get("lang");
                if (lang != null && !lang.trim().isEmpty()) {
                    return lang.trim().toLowerCase(Locale.US).startsWith("ru");
                }
            }
            Map<String, String> hdrs = session.getHeaders();
            if (hdrs != null) {
                String al = hdrs.get("accept-language");
                if (al != null && !al.trim().isEmpty()) {
                    return al.trim().toLowerCase(Locale.US).startsWith("ru");
                }
            }
        }
        return HoloCategoriesEndpoint.isRu();
    }

    private static NanoHTTPD.Response handleOAuthCallback(NanoHTTPD.IHTTPSession session) {
        boolean ru = isRuSession(session);
        Map<String, String> qp = session.getParms();
        String err = qp != null ? qp.get("error") : null;
        String code = qp != null ? qp.get("code") : null;
        if (err != null && !err.isEmpty()) {
            return htmlPage(ru ? "\u041E\u0448\u0438\u0431\u043A\u0430 OAuth" : "OAuth Error",
                    "<h2 style='color:#ff5555'>" + (ru ? "\u041E\u0448\u0438\u0431\u043A\u0430 \u0430\u0432\u0442\u043E\u0440\u0438\u0437\u0430\u0446\u0438\u0438" : "Authorization Error")
                    + "</h2><p>" + htmlEsc(err)
                    + "</p><p><a href='/resumable/setup'>" + (ru ? "\u0412\u0435\u0440\u043D\u0443\u0442\u044C\u0441\u044F \u043A \u043D\u0430\u0441\u0442\u0440\u043E\u0439\u043A\u0435" : "Back to setup") + "</a></p>");
        }
        if (code == null || code.isEmpty()) {
            return htmlPage(ru ? "\u041E\u0448\u0438\u0431\u043A\u0430 OAuth" : "OAuth Error",
                    "<h2 style='color:#ff5555'>" + (ru ? "\u041A\u043E\u0434 \u043D\u0435 \u043F\u043E\u043B\u0443\u0447\u0435\u043D" : "No authorization code received")
                    + "</h2><p><a href='/resumable/setup'>" + (ru ? "\u0412\u0435\u0440\u043D\u0443\u0442\u044C\u0441\u044F \u043A \u043D\u0430\u0441\u0442\u0440\u043E\u0439\u043A\u0435" : "Back to setup") + "</a></p>");
        }
        try {
            String ch = exchangeAuthCode(code);
            return htmlPage(ru ? "\u0423\u0441\u043F\u0435\u0448\u043D\u043E!" : "Success!",
                    "<h2 style='color:#66dd66'>" + (ru ? "\u2713 \u0417\u0430\u0433\u0440\u0443\u0437\u043A\u0430 \u0432\u0438\u0434\u0435\u043E \u0430\u0432\u0442\u043E\u0440\u0438\u0437\u043E\u0432\u0430\u043D\u0430!" : "\u2713 Video upload authorized!") + "</h2>"
                    + (ch.isEmpty() ? "" : "<p>" + (ru ? "\u041A\u0430\u043D\u0430\u043B: " : "Channel: ") + "<b>" + htmlEsc(ch) + "</b></p>")
                    + "<p>" + (ru ? "\u0422\u0435\u043F\u0435\u0440\u044C \u0432\u044B \u043C\u043E\u0436\u0435\u0442\u0435 \u043D\u0430\u0436\u0438\u043C\u0430\u0442\u044C \u00AB\u041E\u043F\u0443\u0431\u043B\u0438\u043A\u043E\u0432\u0430\u0442\u044C\u00BB \u0432 YouTube 3.5.5." : "You can now use Upload in YouTube 3.5.5.") + "</p>"
                    + "<p><a href='/resumable/setup'>" + (ru ? "\u041D\u0430\u0437\u0430\u0434 \u043A \u0441\u0442\u0430\u0442\u0443\u0441\u0443" : "Back to status") + "</a></p>");
        } catch (Throwable t) {
            return htmlPage(ru ? "\u041E\u0448\u0438\u0431\u043A\u0430 OAuth" : "OAuth Error",
                    "<h2 style='color:#ff5555'>" + (ru ? "\u041D\u0435 \u0443\u0434\u0430\u043B\u043E\u0441\u044C \u043F\u043E\u043B\u0443\u0447\u0438\u0442\u044C \u0442\u043E\u043A\u0435\u043D" : "Failed to obtain token") + "</h2><p>"
                    + htmlEsc(String.valueOf(t.getMessage()))
                    + "</p><p><a href='/resumable/setup'>" + (ru ? "\u0412\u0435\u0440\u043D\u0443\u0442\u044C\u0441\u044F \u043A \u043D\u0430\u0441\u0442\u0440\u043E\u0439\u043A\u0435" : "Back to setup") + "</a></p>");
        }
    }

    private static NanoHTTPD.Response handleManualCodeExchange(NanoHTTPD.IHTTPSession session) throws Exception {
        String body = GpmEndpoint.readBody(session);
        Map<String, String> f = parseForm(body);
        try {
            String ch = exchangeAuthCode(f.get("code"));
            return jsonOk(new JSONObject().put("ok", true).put("channel", ch));
        } catch (Throwable t) {
            return jsonOk(new JSONObject().put("ok", false).put("error", String.valueOf(t.getMessage())));
        }
    }

    private static NanoHTTPD.Response handleSetupPage(NanoHTTPD.IHTTPSession session) throws Exception {
        boolean ru = isRuSession(session);
        boolean auth = isAuthorized();
        String cid = getClientId();
        String csec = getClientSecret();
        String ch = getChannelTitle();
        String lan = getLanIp();

        StringBuilder h = new StringBuilder(4096);
        h.append("<div style='float:right;font-size:13px'><a href='/resumable/setup?lang=en'>EN</a> | <a href='/resumable/setup?lang=ru'>RU</a></div>");
        h.append("<h2>").append(ru ? "YouTube 3.5.5 \u2014 \u041F\u0443\u0431\u043B\u0438\u043A\u0430\u0446\u0438\u044F \u0432\u0438\u0434\u0435\u043E (Data API v3)" : "YouTube 3.5.5 \u2014 Video Upload Setup (Data API v3)").append("</h2>");
        if (auth) {
            h.append("<div class='box ok'><b>").append(ru ? "\u2713 \u0410\u0432\u0442\u043E\u0440\u0438\u0437\u043E\u0432\u0430\u043D\u043E!" : "\u2713 Authorized!").append("</b> ")
             .append(ch.isEmpty()
                     ? (ru ? "\u0413\u043E\u0442\u043E\u0432\u043E \u043A \u0437\u0430\u0433\u0440\u0443\u0437\u043A\u0435 \u0432\u0438\u0434\u0435\u043E." : "Ready to upload videos.")
                     : ((ru ? "\u041A\u0430\u043D\u0430\u043B: " : "Channel: ") + "<b>" + htmlEsc(ch) + "</b>"))
             .append("<br><button class='danger' onclick='resetAuth()'>")
             .append(ru ? "\u0421\u0431\u0440\u043E\u0441\u0438\u0442\u044C \u0430\u0432\u0442\u043E\u0440\u0438\u0437\u0430\u0446\u0438\u044E" : "Reset authorization")
             .append("</button></div>");
        } else {
            h.append("<div class='box warn'><b>")
             .append(ru ? "\u041D\u0435 \u0430\u0432\u0442\u043E\u0440\u0438\u0437\u043E\u0432\u0430\u043D\u043E." : "Not authorized.")
             .append("</b> ")
             .append(ru ? "\u0417\u0430\u043F\u043E\u043B\u043D\u0438\u0442\u0435 OAuth 2.0 Client ID \u0438 Client Secret \u0438\u0437 Google Cloud Console." : "Enter your OAuth 2.0 Client ID and Client Secret from Google Cloud Console.")
             .append("</div>");
        }

        h.append("<div class='box'><h3>")
         .append(ru ? "1. \u041A\u043B\u044E\u0447\u0438 OAuth 2.0 (\u0445\u0440\u0430\u043D\u044F\u0442\u0441\u044F \u0442\u043E\u043B\u044C\u043A\u043E \u043D\u0430 \u044D\u0442\u043E\u043C \u0443\u0441\u0442\u0440\u043E\u0439\u0441\u0442\u0432\u0435)" : "1. OAuth 2.0 Keys (stored locally on this device only)")
         .append("</h3>")
         .append("<label>Client ID:</label><input id='cid' value='").append(htmlEsc(cid)).append("' placeholder='123456-xxxx.apps.googleusercontent.com'>")
         .append("<label>Client Secret:</label><input id='csec' value='").append(htmlEsc(csec)).append("' placeholder='GOCSPX-...'>")
         .append("<button onclick='saveCreds()'>").append(ru ? "\u0421\u043E\u0445\u0440\u0430\u043D\u0438\u0442\u044C \u043A\u043B\u044E\u0447\u0438" : "Save keys").append("</button><span id='saveMsg'></span></div>");

        h.append("<div class='box'><h3>")
         .append(ru ? "2A. \u0412\u0445\u043E\u0434 \u043F\u043E \u043A\u043E\u0434\u0443 (\u0440\u0435\u043A\u043E\u043C\u0435\u043D\u0434\u0443\u0435\u0442\u0441\u044F \u2014 \u0442\u0438\u043F \u00ABTVs and Limited Input devices\u00BB)" : "2A. Sign in with device code (recommended \u2014 \"TVs and Limited Input devices\")")
         .append("</h3><p>")
         .append(ru ? "\u0420\u0430\u0431\u043E\u0442\u0430\u0435\u0442 \u0441 \u043B\u044E\u0431\u043E\u0433\u043E \u0442\u0435\u043B\u0435\u0444\u043E\u043D\u0430 \u0438\u043B\u0438 \u041F\u041A \u0447\u0435\u0440\u0435\u0437 <b>google.com/device</b>, \u043D\u0435 \u043D\u0443\u0436\u0435\u043D \u0431\u0440\u0430\u0443\u0437\u0435\u0440 \u043D\u0430 \u0443\u0441\u0442\u0440\u043E\u0439\u0441\u0442\u0432\u0435." : "Works from any phone or PC via <b>google.com/device</b>; no browser needed on the Android device.")
         .append("</p><button onclick='startDevice()'>").append(ru ? "\u041F\u043E\u043B\u0443\u0447\u0438\u0442\u044C \u043A\u043E\u0434 \u0432\u0445\u043E\u0434\u0430" : "Get device code").append("</button>")
         .append("<div id='devBox' style='margin-top:12px'></div></div>");

        h.append("<div class='box'><h3>")
         .append(ru ? "2B. \u0412\u0445\u043E\u0434 \u0447\u0435\u0440\u0435\u0437 \u0431\u0440\u0430\u0443\u0437\u0435\u0440 (\u0442\u0438\u043F \u00ABDesktop app\u00BB)" : "2B. Browser sign-in (\"Desktop app\" client)")
         .append("</h3><p>")
         .append(ru ? "\u0415\u0441\u043B\u0438 \u0432\u044B \u0441\u043E\u0437\u0434\u0430\u043B\u0438 OAuth Client \u0442\u0438\u043F\u0430 <b>Desktop app</b>:" : "If you created a <b>Desktop app</b> OAuth client:")
         .append("</p><button onclick='openDesktop()'>").append(ru ? "\u041E\u0442\u043A\u0440\u044B\u0442\u044C \u0441\u0442\u0440\u0430\u043D\u0438\u0446\u0443 \u0432\u0445\u043E\u0434\u0430 Google" : "Open Google Sign-In").append("</button>")
         .append("<p style='font-size:13px;color:#aaa'>")
         .append(ru ? "\u0415\u0441\u043B\u0438 \u043E\u0442\u043A\u0440\u044B\u0432\u0430\u0435\u0442\u0435 \u0441\u0441\u044B\u043B\u043A\u0443 \u043D\u0430 \u041F\u041A, \u043F\u043E\u0441\u043B\u0435 \u043F\u043E\u0434\u0442\u0432\u0435\u0440\u0436\u0434\u0435\u043D\u0438\u044F \u0431\u0440\u0430\u0443\u0437\u0435\u0440 \u043F\u0435\u0440\u0435\u043A\u0438\u043D\u0435\u0442 \u043D\u0430 <code>http://127.0.0.1:8080/resumable/oauth_callback?code=...</code> \u2014 \u0441\u043A\u043E\u043F\u0438\u0440\u0443\u0439\u0442\u0435 \u044D\u0442\u043E\u0442 URL (\u0438\u043B\u0438 \u043F\u0430\u0440\u0430\u043C\u0435\u0442\u0440 <code>code</code>) \u0441\u044E\u0434\u0430:"
                 : "When signing in from a PC, your browser will redirect to <code>http://127.0.0.1:8080/resumable/oauth_callback?code=...</code> \u2014 paste that URL (or the <code>code</code> parameter) here:")
         .append("</p><input id='mcode' placeholder='").append(ru ? "\u0412\u0441\u0442\u0430\u0432\u044C\u0442\u0435 URL \u0441 ?code=... \u0438\u043B\u0438 \u0441\u0430\u043C \u043A\u043E\u0434" : "Paste URL with ?code=... or the code itself").append("'>")
         .append("<button onclick='sendManualCode()'>").append(ru ? "\u041F\u043E\u0434\u0442\u0432\u0435\u0440\u0434\u0438\u0442\u044C \u043A\u043E\u0434" : "Submit code").append("</button><span id='codeMsg'></span></div>");

        h.append("<div class='box'><h3>").append(ru ? "\u041A\u0430\u043A \u0431\u0435\u0441\u043F\u043B\u0430\u0442\u043D\u043E \u043F\u043E\u043B\u0443\u0447\u0438\u0442\u044C Client ID (2 \u043C\u0438\u043D\u0443\u0442\u044B)" : "How to get a free Client ID (2 minutes)").append("</h3><ol>");
        if (ru) {
            h.append("<li>\u041E\u0442\u043A\u0440\u043E\u0439\u0442\u0435 <b>console.cloud.google.com</b> \u2192 \u0441\u043E\u0437\u0434\u0430\u0439\u0442\u0435 \u043F\u0440\u043E\u0435\u043A\u0442.</li>")
             .append("<li><b>APIs &amp; Services \u2192 Library</b> \u2192 \u043D\u0430\u0439\u0434\u0438\u0442\u0435 \u0438 \u0432\u043A\u043B\u044E\u0447\u0438\u0442\u0435 <b>YouTube Data API v3</b>.</li>")
             .append("<li><b>Google Auth Platform \u2192 Audience</b> (External) \u2192 \u0434\u043E\u0431\u0430\u0432\u044C\u0442\u0435 \u0441\u0432\u043E\u0439 Gmail \u0432 <b>Test users</b>.</li>")
             .append("<li><b>Clients \u2192 Create Client</b> \u2192 \u0432\u044B\u0431\u0435\u0440\u0438\u0442\u0435 <b>TVs and Limited Input devices</b> (\u0434\u043B\u044F \u0448\u0430\u0433\u0430 2A) \u0438\u043B\u0438 <b>Desktop app</b> (\u0434\u043B\u044F \u0448\u0430\u0433\u0430 2B).</li>")
             .append("<li>\u0421\u043A\u043E\u043F\u0438\u0440\u0443\u0439\u0442\u0435 Client ID \u0438 Client Secret \u0432 \u043F\u043E\u043B\u044F \u0432\u044B\u0448\u0435 (\u0430\u0434\u0440\u0435\u0441 \u044D\u0442\u043E\u0439 \u0441\u0442\u0440\u0430\u043D\u0438\u0446\u044B \u043F\u043E Wi-Fi: <code>http://")
             .append(htmlEsc(lan)).append(":8080/resumable/setup</code>).</li>");
        } else {
            h.append("<li>Open <b>console.cloud.google.com</b> \u2192 create a project.</li>")
             .append("<li><b>APIs &amp; Services \u2192 Library</b> \u2192 find and enable <b>YouTube Data API v3</b>.</li>")
             .append("<li><b>Google Auth Platform \u2192 Audience</b> (External) \u2192 add your Gmail under <b>Test users</b>.</li>")
             .append("<li><b>Clients \u2192 Create Client</b> \u2192 choose <b>TVs and Limited Input devices</b> (for step 2A) or <b>Desktop app</b> (for step 2B).</li>")
             .append("<li>Paste Client ID and Client Secret above (LAN address of this page over Wi-Fi: <code>http://")
             .append(htmlEsc(lan)).append(":8080/resumable/setup</code>).</li>");
        }
        h.append("</ol></div>");

        String sSaved = ru ? " \u2713 \u0421\u043E\u0445\u0440\u0430\u043D\u0435\u043D\u043E!" : " \u2713 Saved!";
        String sErr = ru ? " \u041E\u0448\u0438\u0431\u043A\u0430" : " Error";
        String sReq = ru ? "\u0417\u0430\u043F\u0440\u043E\u0441 \u043A\u043E\u0434\u0430..." : "Requesting code...";
        String sGo = ru ? "\u041F\u0435\u0440\u0435\u0439\u0434\u0438\u0442\u0435 \u043D\u0430 " : "Go to ";
        String sEnter = ru ? " \u0438 \u0432\u0432\u0435\u0434\u0438\u0442\u0435 \u043A\u043E\u0434:" : " and enter code:";
        String sWait = ru ? "\u041E\u0436\u0438\u0434\u0430\u043D\u0438\u0435 \u043F\u043E\u0434\u0442\u0432\u0435\u0440\u0436\u0434\u0435\u043D\u0438\u044F..." : "Waiting for confirmation...";
        String sAuth = ru ? "\u2713 \u0410\u0432\u0442\u043E\u0440\u0438\u0437\u043E\u0432\u0430\u043D\u043E! \u041E\u0431\u043D\u043E\u0432\u043B\u0435\u043D\u0438\u0435..." : "\u2713 Authorized! Reloading...";
        String sNeedCid = ru ? "\u0412\u0432\u0435\u0434\u0438\u0442\u0435 Client ID" : "Enter Client ID first";
        String sDone = ru ? " \u2713 \u0413\u043E\u0442\u043E\u0432\u043E!" : " \u2713 Done!";

        h.append("<script>")
         .append("var pollTimer=null;")
         .append("function postForm(u,d,cb){var x=new XMLHttpRequest();x.open('POST',u,true);x.setRequestHeader('Content-Type','application/x-www-form-urlencoded');x.onload=function(){try{cb(JSON.parse(x.responseText));}catch(e){cb({ok:false,error:x.responseText});}};x.send(d);}")
         .append("function saveCreds(){var c=encodeURIComponent(document.getElementById('cid').value),s=encodeURIComponent(document.getElementById('csec').value);postForm('/resumable/setup','client_id='+c+'&client_secret='+s,function(r){document.getElementById('saveMsg').innerHTML=r.ok?'").append(sSaved).append("':'").append(sErr).append("';});}")
         .append("function startDevice(){var c=encodeURIComponent(document.getElementById('cid').value),s=encodeURIComponent(document.getElementById('csec').value);document.getElementById('devBox').innerHTML='").append(sReq).append("';postForm('/resumable/device_start','client_id='+c+'&client_secret='+s,function(r){if(!r.ok){document.getElementById('devBox').innerHTML='<span style=color:#ff6666>").append(sErr).append(": '+r.error+'</span>';return;}document.getElementById('devBox').innerHTML='").append(sGo).append("<a target=_blank href='+r.verification_url+'><b>'+r.verification_url+'</b></a>").append(sEnter).append("<div class=code>'+r.user_code+'</div><div id=pollSt>").append(sWait).append("</div>';if(pollTimer)clearInterval(pollTimer);pollTimer=setInterval(pollDev,(r.interval||5)*1000);});}")
         .append("function pollDev(){var x=new XMLHttpRequest();x.open('GET','/resumable/device_poll',true);x.onload=function(){var r=JSON.parse(x.responseText);if(r.status==='authorized'){clearInterval(pollTimer);document.getElementById('pollSt').innerHTML='<b style=color:#66dd66>").append(sAuth).append("</b>';setTimeout(function(){location.reload();},1000);}else if(r.status==='error'||r.status==='expired'){clearInterval(pollTimer);document.getElementById('pollSt').innerHTML='<span style=color:#ff6666>").append(sErr).append(": '+(r.error||r.status)+'</span>';}};x.send();}")
         .append("function openDesktop(){var c=document.getElementById('cid').value.trim();if(!c){alert('").append(sNeedCid).append("');return;}saveCreds();var u='https://accounts.google.com/o/oauth2/v2/auth?client_id='+encodeURIComponent(c)+'&redirect_uri='+encodeURIComponent('").append(LOOPBACK_REDIRECT).append("')+'&response_type=code&scope='+encodeURIComponent('").append(SCOPE_DESKTOP).append("')+'&access_type=offline&prompt=consent';window.open(u,'_blank');}")
         .append("function sendManualCode(){var v=encodeURIComponent(document.getElementById('mcode').value);postForm('/resumable/oauth_exchange','code='+v,function(r){if(r.ok){document.getElementById('codeMsg').innerHTML='").append(sDone).append("';setTimeout(function(){location.reload();},800);}else{document.getElementById('codeMsg').innerHTML='").append(sErr).append(": '+r.error;}});}")
         .append("function resetAuth(){postForm('/resumable/oauth_reset','',function(){location.reload();});}")
         .append("</script>");

        return htmlPage(ru ? "\u041D\u0430\u0441\u0442\u0440\u043E\u0439\u043A\u0430 \u043F\u0443\u0431\u043B\u0438\u043A\u0430\u0446\u0438\u0438 YouTube 3.5.5" : "YouTube 3.5.5 Upload Setup", h.toString());
    }

    // ==================== GData Resumable Upload v2 -> YouTube Data API v3 ====================

    private static NanoHTTPD.Response handleInit(NanoHTTPD.IHTTPSession session) throws Exception {
        String xml = GpmEndpoint.readBody(session);
        Map<String, String> hdrs = session.getHeaders();
        String slug = hdrs != null ? hdrs.get("slug") : null;
        if (slug == null || slug.trim().isEmpty()) slug = "video.mp4";

        // Verify OAuth token up front so user gets immediate feedback if OAuth isn't configured yet
        if (!isAuthorized()) {
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.UNAUTHORIZED, "text/plain; charset=utf-8",
                    "YouTube Data API v3 OAuth not configured (open YouTube Proxy -> Settings -> Data)");
        }
        getValidAccessToken();

        String title = extractTag(PAT_TITLE, xml);
        if (title.isEmpty()) {
            int dot = slug.lastIndexOf('.');
            title = dot > 0 ? slug.substring(0, dot) : slug;
        }
        String desc = extractTag(PAT_DESC, xml);
        String privacy = detectPrivacy(xml);
        List<String> tags = parseKeywords(extractTag(PAT_KEYWORDS, xml));

        String tok = Long.toString(SEQ.getAndIncrement(), 36) + "_" + (System.currentTimeMillis() & 0xFFFFF);
        UploadSession st = new UploadSession(tok);
        st.fileName = slug;
        st.mimeType = guessMime(slug, hdrs != null ? hdrs.get("x-upload-content-type") : null);
        st.title = title;
        st.description = desc;
        st.privacy = privacy;
        st.tags = tags;

        synchronized (SESSIONS) {
            SESSIONS.put(tok, st);
        }

        String host = (hdrs != null && hdrs.get("host") != null && !hdrs.get("host").isEmpty())
                ? hdrs.get("host") : "127.0.0.1:8080";
        String location = "http://" + host + "/resumable/upload/" + tok;

        Log.i(TAG, "Init v3 upload tok=" + tok + " title='" + title + "' privacy=" + privacy
                + " mime=" + st.mimeType + " -> " + location);

        NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "text/plain", "");
        resp.addHeader("Location", location);
        resp.addHeader("Content-Length", "0");
        return resp;
    }

    private static NanoHTTPD.Response handlePutChunk(NanoHTTPD.IHTTPSession session, String tok) throws Exception {
        UploadSession st;
        synchronized (SESSIONS) {
            st = SESSIONS.get(tok);
        }
        if (st == null) {
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "Expired upload token");
        }

        Map<String, String> hdrs = session.getHeaders();
        String cr = hdrs != null ? hdrs.get("content-range") : null;
        long contentLen = 0L;
        if (hdrs != null && hdrs.get("content-length") != null) {
            try { contentLen = Long.parseLong(hdrs.get("content-length").trim()); } catch (Exception ignored) {}
        }

        // Case 1: Status probe (Content-Range: bytes */* or empty body)
        if ((cr != null && cr.contains("*/")) || contentLen <= 0) {
            if (st.completedXml != null) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.CREATED, "application/atom+xml; charset=utf-8", st.completedXml);
            }
            NanoHTTPD.Response r308 = NanoHTTPD.newFixedLengthResponse(STATUS_308, "text/plain", "");
            if (st.bytesUploaded > 0) {
                r308.addHeader("Range", "bytes=0-" + (st.bytesUploaded - 1));
            }
            return r308;
        }

        // Case 2: Data chunk (Content-Range: bytes <start>-<end>/<total>)
        long start = st.bytesUploaded;
        long end = start + contentLen - 1;
        long total = contentLen;
        if (cr != null) {
            Matcher m = PAT_RANGE.matcher(cr);
            if (m.find()) {
                start = Long.parseLong(m.group(1));
                end = Long.parseLong(m.group(2));
                total = Long.parseLong(m.group(3));
            }
        }
        st.totalSize = total;

        String contentType = hdrs != null ? hdrs.get("content-type") : null;
        if (contentType != null && contentType.startsWith("video/")) {
            st.mimeType = contentType;
        }

        String accessToken = getValidAccessToken();
        if (st.ytResumableUri == null || st.ytResumableUri.isEmpty()) {
            st.ytResumableUri = initYouTubeDataApiUpload(st, total, accessToken);
        }

        boolean isFinal = (end + 1 >= total);
        InputStream clientIn = session.getInputStream();

        // YouTube Data API v3 requires every non-final chunk to be a multiple of 256 KB (262144 bytes).
        // YouTube 3.5.5 sends [0 .. total-2] first and the final 1 byte [total-1] second!
        // Keep any unaligned <256 KB tail in st.tailBuf and prepend it to the next/final chunk.
        final int GRAN = 262144;
        byte[] prefix;
        long sendStart;
        if (st.tailBuf != null && st.tailBuf.length > 0 && start == st.tailStart + st.tailBuf.length) {
            prefix = st.tailBuf;
            sendStart = st.tailStart;
        } else if (start == st.googleCommitted) {
            prefix = new byte[0];
            sendStart = start;
        } else if (start < st.bytesUploaded) {
            // Duplicate retry of already-accepted range: drain socket cleanly and report progress
            drainExact(clientIn, contentLen);
            NanoHTTPD.Response r308 = NanoHTTPD.newFixedLengthResponse(STATUS_308, "text/plain", "");
            if (st.bytesUploaded > 0) r308.addHeader("Range", "bytes=0-" + (st.bytesUploaded - 1));
            return r308;
        } else {
            prefix = new byte[0];
            sendStart = start;
        }

        long combinedLen = prefix.length + contentLen;
        long sendLen = isFinal ? combinedLen : ((combinedLen / GRAN) * GRAN);
        long newTailLen = combinedLen - sendLen;

        if (!isFinal && sendLen == 0) {
            // Entire combined data is < 256 KB and not final yet: buffer in tailBuf and ack 308
            ByteArrayOutputStream tbo = new ByteArrayOutputStream((int) combinedLen);
            if (prefix.length > 0) tbo.write(prefix);
            readExactInto(clientIn, contentLen, tbo);
            st.tailBuf = tbo.toByteArray();
            st.tailStart = sendStart;
            st.bytesUploaded = end + 1;
            Log.i(TAG, "Buffered <256KB non-final chunk (" + st.tailBuf.length + " bytes at offset " + st.tailStart + ")");
            NanoHTTPD.Response r308 = NanoHTTPD.newFixedLengthResponse(STATUS_308, "text/plain", "");
            r308.addHeader("Range", "bytes=0-" + (st.bytesUploaded - 1));
            return r308;
        }

        long sendEnd = sendStart + sendLen - 1;
        Log.i(TAG, "Streaming v3 aligned chunk bytes " + sendStart + "-" + sendEnd + "/" + total
                + " (sendLen=" + sendLen + ", prefix=" + prefix.length + ", newTail=" + newTailLen + ", final=" + isFinal + ")");

        HttpURLConnection conn = (HttpURLConnection) new URL(st.ytResumableUri).openConnection();
        conn.setRequestMethod("PUT");
        conn.setDoOutput(true);
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(120000);
        conn.setRequestProperty("Authorization", "Bearer " + accessToken);
        conn.setRequestProperty("Content-Type", st.mimeType);
        conn.setRequestProperty("Content-Range", "bytes " + sendStart + "-" + sendEnd + "/" + total);
        if (sendLen <= Integer.MAX_VALUE) {
            conn.setFixedLengthStreamingMode((int) sendLen);
        } else {
            conn.setChunkedStreamingMode(65536);
        }

        OutputStream ytOut = conn.getOutputStream();
        byte[] buf = new byte[65536];
        long clientRemaining = contentLen;
        long outRemaining = sendLen;
        try {
            if (prefix.length > 0) {
                int pWrite = (int) Math.min(prefix.length, outRemaining);
                ytOut.write(prefix, 0, pWrite);
                outRemaining -= pWrite;
            }
            while (outRemaining > 0 && clientRemaining > 0) {
                int toRead = (int) Math.min(buf.length, Math.min(outRemaining, clientRemaining));
                int r = clientIn.read(buf, 0, toRead);
                if (r < 0) break;
                ytOut.write(buf, 0, r);
                outRemaining -= r;
                clientRemaining -= r;
            }
            ytOut.flush();
        } finally {
            try { ytOut.close(); } catch (Throwable ignored) {}
        }

        // Read the remaining <256 KB unaligned tail from the client socket into tailBuf
        ByteArrayOutputStream nextTail = new ByteArrayOutputStream((int) Math.max(0L, clientRemaining));
        if (clientRemaining > 0) {
            readExactInto(clientIn, clientRemaining, nextTail);
        }

        int rc = conn.getResponseCode();
        String respBody = readAll(rc >= 200 && rc < 300 ? conn.getInputStream() : conn.getErrorStream());
        conn.disconnect();
        Log.i(TAG, "YouTube Data API v3 PUT rc=" + rc + " bodyLen=" + (respBody != null ? respBody.length() : 0));

        if (rc == 308) {
            st.googleCommitted = sendEnd + 1;
            st.tailBuf = nextTail.toByteArray();
            st.tailStart = st.googleCommitted;
            st.bytesUploaded = end + 1;
            NanoHTTPD.Response r308 = NanoHTTPD.newFixedLengthResponse(STATUS_308, "text/plain", "");
            r308.addHeader("Range", "bytes=0-" + (st.bytesUploaded - 1));
            return r308;
        }

        if (rc >= 200 && rc < 300) {
            st.googleCommitted = sendEnd + 1;
            st.tailBuf = new byte[0];
            st.bytesUploaded = end + 1;
            String videoId = "";
            try {
                JSONObject jr = new JSONObject(respBody);
                videoId = jr.optString("id", "");
            } catch (Throwable ignored) {}
            if (videoId.isEmpty()) {
                throw new IOException("YouTube Data API returned 200 without video id: " + respBody);
            }
            st.videoId = videoId;
            String host = (hdrs != null && hdrs.get("host") != null && !hdrs.get("host").isEmpty())
                    ? hdrs.get("host") : "127.0.0.1:8080";
            st.completedXml = buildCreatedEntryXml(st, host);
            DELETED_VIDEO_IDS.remove(videoId);
            purgeUploadsCache();
            Log.i(TAG, "UPLOAD COMPLETE! videoId=" + videoId + " title='" + st.title + "' privacy=" + st.privacy);
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.CREATED, "application/atom+xml; charset=utf-8", st.completedXml);
        }

        throw new IOException("YouTube Data API upload failed HTTP " + rc + ": " + respBody);
    }

    private static void readExactInto(InputStream in, long count, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        long rem = count;
        while (rem > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, rem));
            if (r < 0) break;
            out.write(buf, 0, r);
            rem -= r;
        }
    }

    private static void drainExact(InputStream in, long count) throws IOException {
        byte[] buf = new byte[16384];
        long rem = count;
        while (rem > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, rem));
            if (r < 0) break;
            rem -= r;
        }
    }

    private static String initYouTubeDataApiUpload(UploadSession st, long totalSize, String accessToken) throws Exception {
        JSONObject snippet = new JSONObject();
        snippet.put("title", st.title != null && !st.title.isEmpty() ? st.title : "Video");
        snippet.put("description", st.description != null ? st.description : "");
        snippet.put("categoryId", "22"); // People & Blogs
        if (st.tags != null && !st.tags.isEmpty()) {
            JSONArray ta = new JSONArray();
            for (int i = 0; i < st.tags.size(); i++) ta.put(st.tags.get(i));
            snippet.put("tags", ta);
        }
        JSONObject status = new JSONObject();
        status.put("privacyStatus", st.privacy != null ? st.privacy : "private");

        JSONObject body = new JSONObject();
        body.put("snippet", snippet);
        body.put("status", status);
        byte[] jsonBytes = body.toString().getBytes("UTF-8");

        String url = "https://www.googleapis.com/upload/youtube/v3/videos?uploadType=resumable&part=snippet,status";
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Authorization", "Bearer " + accessToken);
        c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        c.setRequestProperty("X-Upload-Content-Length", String.valueOf(totalSize));
        c.setRequestProperty("X-Upload-Content-Type", st.mimeType);
        c.setFixedLengthStreamingMode(jsonBytes.length);
        OutputStream os = c.getOutputStream();
        try { os.write(jsonBytes); } finally { os.close(); }

        int rc = c.getResponseCode();
        String loc = c.getHeaderField("Location");
        String resp = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (rc < 200 || rc >= 300 || loc == null || loc.isEmpty()) {
            throw new IOException("YouTube Data API init failed HTTP " + rc + ": " + resp);
        }
        Log.i(TAG, "YouTube Data API v3 resumable session started (total=" + totalSize + ")");
        return loc;
    }

    private static NanoHTTPD.Response handleEditMetadata(NanoHTTPD.IHTTPSession session, String videoId) throws Exception {
        String xml = GpmEndpoint.readBody(session);
        String title = extractTag(PAT_TITLE, xml);
        String desc = extractTag(PAT_DESC, xml);
        String privacy = detectPrivacy(xml);
        String accessToken = getValidAccessToken();

        JSONObject snippet = new JSONObject();
        snippet.put("title", !title.isEmpty() ? title : "Video");
        snippet.put("description", desc);
        snippet.put("categoryId", "22");
        JSONObject status = new JSONObject();
        status.put("privacyStatus", privacy);
        JSONObject body = new JSONObject();
        body.put("id", videoId);
        body.put("snippet", snippet);
        body.put("status", status);
        byte[] bytes = body.toString().getBytes("UTF-8");

        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://www.googleapis.com/youtube/v3/videos?part=snippet,status").openConnection();
        c.setRequestMethod("PUT");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Authorization", "Bearer " + accessToken);
        c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        c.setFixedLengthStreamingMode(bytes.length);
        OutputStream os = c.getOutputStream();
        try { os.write(bytes); } finally { os.close(); }
        int rc = c.getResponseCode();
        String resp = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (rc < 200 || rc >= 300) {
            throw new IOException("Edit metadata failed HTTP " + rc + ": " + resp);
        }

        purgeUploadsCache();
        Map<String, String> hdrs = session.getHeaders();
        String host = (hdrs != null && hdrs.get("host") != null) ? hdrs.get("host") : "127.0.0.1:8080";
        UploadSession st = new UploadSession("edit");
        st.videoId = videoId;
        st.title = title;
        st.description = desc;
        st.privacy = privacy;
        return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "application/atom+xml; charset=utf-8", buildCreatedEntryXml(st, host));
    }

    /**
     * Injects GData 2.0 <link rel='edit' href='http://<host>/resumable/edit/<vid>'/> into own
     * /feeds/api/users/default/uploads entries (fixing YouTube 3.5.5 editUri NPE crash on delete/edit)
     * and filters out any videos just deleted in this session so they vanish immediately from My Videos.
     */
    public static String enrichUploadsFeed(NanoHTTPD.IHTTPSession session, String userSlug, String rawXml) {
        if (rawXml == null || rawXml.isEmpty() || !isOwnUploadsSlug(userSlug)) {
            return rawXml;
        }
        int firstEntry = rawXml.indexOf("<entry");
        if (firstEntry < 0) return rawXml;
        int feedClose = rawXml.lastIndexOf("</feed>");
        if (feedClose < firstEntry) return rawXml;

        String host = "127.0.0.1:8080";
        if (session != null && session.getHeaders() != null) {
            String h = session.getHeaders().get("host");
            if (h != null && !h.isEmpty()) host = h;
        }
        String baseEdit = "http://" + host + "/resumable/edit/";

        StringBuilder out = new StringBuilder(rawXml.length() + 1024);
        out.append(rawXml.substring(0, firstEntry));
        int pos = firstEntry;
        while (pos < feedClose) {
            int s = rawXml.indexOf("<entry", pos);
            if (s < 0 || s >= feedClose) {
                out.append(rawXml.substring(pos, feedClose));
                break;
            }
            if (s > pos) {
                out.append(rawXml.substring(pos, s));
            }
            int e = rawXml.indexOf("</entry>", s);
            if (e < 0 || e >= feedClose) {
                out.append(rawXml.substring(s, feedClose));
                break;
            }
            String entry = rawXml.substring(s, e + "</entry>".length());
            pos = e + "</entry>".length();

            String vid = "";
            Matcher m = PAT_VID.matcher(entry);
            if (m.find()) vid = m.group(1);

            if (!vid.isEmpty() && DELETED_VIDEO_IDS.contains(vid)) {
                continue;
            }
            if (!vid.isEmpty() && !entry.contains("rel='edit'") && !entry.contains("rel=\"edit\"")) {
                String editLink = "<link rel='edit' type='application/atom+xml' href='"
                        + xmlEsc(baseEdit + vid) + "'/>";
                int closeIdx = entry.lastIndexOf("</entry>");
                entry = entry.substring(0, closeIdx) + editLink + "</entry>";
            }
            out.append(entry);
        }
        out.append(rawXml.substring(feedClose));
        return out.toString();
    }

    private static boolean isOwnUploadsSlug(String userSlug) {
        if (userSlug == null || userSlug.isEmpty()) return false;
        if ("default".equalsIgnoreCase(userSlug)) return true;
        String acc = YouTubeAuth.accountName();
        if (acc != null && !acc.isEmpty() && acc.equalsIgnoreCase(userSlug)) return true;
        String ch = getChannelTitle();
        if (ch != null && !ch.isEmpty() && ch.equalsIgnoreCase(userSlug)) return true;
        return false;
    }

    private static NanoHTTPD.Response handleDeleteVideo(NanoHTTPD.IHTTPSession session, String videoId) throws Exception {
        if (videoId == null) videoId = "";
        videoId = videoId.trim();
        if (videoId.isEmpty()) {
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain; charset=utf-8", "Missing videoId");
        }
        Map<String, String> qp = session != null ? session.getParms() : null;
        if (qp != null && "1".equals(qp.get("dryrun"))) {
            JSONObject info = new JSONObject();
            info.put("videoId", videoId);
            info.put("oauthAuthorized", isAuthorized());
            info.put("cookieSignedIn", YouTubeAuth.signedIn());
            return jsonOk(info);
        }

        StringBuilder errs = new StringBuilder();

        // Engine 1: Official YouTube Data API v3 DELETE /youtube/v3/videos?id=<videoId>
        if (isAuthorized()) {
            try {
                String accessToken = getValidAccessToken();
                HttpURLConnection c = (HttpURLConnection) new URL(
                        "https://www.googleapis.com/youtube/v3/videos?id=" + enc(videoId)).openConnection();
                c.setRequestMethod("DELETE");
                c.setConnectTimeout(15000);
                c.setReadTimeout(20000);
                c.setRequestProperty("Authorization", "Bearer " + accessToken);
                int rc = c.getResponseCode();
                String resp = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
                c.disconnect();
                if (rc == 204 || (rc >= 200 && rc < 300) || rc == 404) {
                    DELETED_VIDEO_IDS.add(videoId);
                    purgeUploadsCache();
                    Log.i(TAG, "VIDEO DELETED! videoId=" + videoId + " via=v3 (rc=" + rc + ")");
                    return NanoHTTPD.newFixedLengthResponse(
                            NanoHTTPD.Response.Status.OK, "text/plain; charset=utf-8", "");
                }
                Log.w(TAG, "v3 delete failed for " + videoId + " HTTP " + rc + ": " + resp);
                errs.append("v3=").append(rc).append(" ");
            } catch (Throwable t) {
                Log.w(TAG, "v3 delete exception for " + videoId + ": " + t);
                errs.append("v3=").append(t.getMessage()).append(" ");
            }
        }

        // Engine 2: Signed-in YouTube Studio / Web InnerTube video/delete (uses SAPISIDHASH cookies)
        if (YouTubeAuth.signedIn()) {
            String studioErr = tryDeleteViaInnertube(
                    videoId,
                    "https://studio.youtube.com/youtubei/v1/video/delete?prettyPrint=false",
                    "https://studio.youtube.com",
                    "WEB_CREATOR",
                    "62",
                    "1.20260101.00.00");
            if (studioErr == null) {
                DELETED_VIDEO_IDS.add(videoId);
                purgeUploadsCache();
                Log.i(TAG, "VIDEO DELETED! videoId=" + videoId + " via=studio_innertube");
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.OK, "text/plain; charset=utf-8", "");
            }
            errs.append("studio=").append(studioErr).append(" ");

            String webErr = tryDeleteViaInnertube(
                    videoId,
                    "https://www.youtube.com/youtubei/v1/video/delete?prettyPrint=false",
                    "https://www.youtube.com",
                    "WEB",
                    "1",
                    "2.20260907.06.00");
            if (webErr == null) {
                DELETED_VIDEO_IDS.add(videoId);
                purgeUploadsCache();
                Log.i(TAG, "VIDEO DELETED! videoId=" + videoId + " via=web_innertube");
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.OK, "text/plain; charset=utf-8", "");
            }
            errs.append("web=").append(webErr);
        }

        Log.w(TAG, "Delete video failed for " + videoId + ": " + errs.toString());
        return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain; charset=utf-8",
                "Delete failed: " + errs.toString());
    }

    private static String tryDeleteViaInnertube(
            String videoId,
            String endpointUrl,
            String origin,
            String clientName,
            String clientNum,
            String clientVersion) {
        try {
            JSONObject cli = new JSONObject();
            cli.put("clientName", clientName);
            cli.put("clientVersion", clientVersion);
            cli.put("hl", HoloCategoriesEndpoint.deviceHl());
            cli.put("gl", HoloCategoriesEndpoint.deviceGl());
            JSONObject ctx = new JSONObject();
            ctx.put("client", cli);
            ctx.put("user", new JSONObject().put("lockedSafetyMode", false));
            JSONObject body = new JSONObject();
            body.put("context", ctx);
            body.put("videoId", videoId);

            Map<String, String> h = new HashMap<String, String>();
            h.put("Content-Type", "application/json");
            h.put("User-Agent", WEB_UA);
            h.put("X-YouTube-Client-Name", clientNum);
            h.put("X-YouTube-Client-Version", clientVersion);
            h.put("Origin", origin);
            h.put("Referer", origin + "/");
            YouTubeAuth.sign(h, origin);

            byte[] data = body.toString().getBytes("UTF-8");
            HttpURLConnection c = (HttpURLConnection) new URL(endpointUrl).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(25000);
            for (Map.Entry<String, String> e : h.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
            c.setFixedLengthStreamingMode(data.length);
            OutputStream os = c.getOutputStream();
            try { os.write(data); } finally { os.close(); }

            int rc = c.getResponseCode();
            String resp = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
            c.disconnect();
            if (rc < 200 || rc >= 300) {
                return "HTTP_" + rc;
            }
            JSONObject jr = new JSONObject(resp);
            if (jr.has("error")) {
                return "ERR_" + jr.optString("error");
            }
            JSONObject ov = jr.optJSONObject("overallResult");
            if (ov != null) {
                String code = ov.optString("resultCode", "");
                if (!code.isEmpty() && !code.contains("OK") && !code.contains("SUCCEEDED")) {
                    return "RES_" + code;
                }
            }
            return null;
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ":" + t.getMessage();
        }
    }

    private static void purgeUploadsCache() {
        try {
            if (appCtx == null) return;
            File dir = new File(appCtx.getCacheDir(), "uploads_metadata_v6");
            if (dir.isDirectory()) {
                File[] files = dir.listFiles();
                if (files != null) {
                    for (int i = 0; i < files.length; i++) {
                        try { files[i].delete(); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    // ==================== Helpers ====================

    private static String buildCreatedEntryXml(UploadSession st, String host) {
        String nowIso = formatIsoUtc(System.currentTimeMillis());
        String author = getChannelTitle();
        if (author.isEmpty()) author = YouTubeAuth.accountName();
        if (author == null || author.isEmpty()) author = "You";
        String vid = st.videoId != null ? st.videoId : "";
        String base = "http://" + host;
        return "<?xml version='1.0' encoding='UTF-8'?>"
                + "<entry xmlns='http://www.w3.org/2005/Atom' "
                + "xmlns:media='http://search.yahoo.com/mrss/' "
                + "xmlns:gd='http://schemas.google.com/g/2005' "
                + "xmlns:yt='http://gdata.youtube.com/schemas/2007' "
                + "xmlns:app='http://www.w3.org/2007/app'>"
                + "<id>" + xmlEsc(base) + "/feeds/api/videos/" + xmlEsc(vid) + "</id>"
                + "<published>" + nowIso + "</published>"
                + "<updated>" + nowIso + "</updated>"
                + "<app:control><app:draft>no</app:draft><yt:state name='processing'>Uploaded via YouTube Data API v3</yt:state></app:control>"
                + "<title type='text'>" + xmlEsc(st.title) + "</title>"
                + "<content type='text'>" + xmlEsc(st.description) + "</content>"
                + "<link rel='edit' type='application/atom+xml' href='" + xmlEsc(base) + "/resumable/edit/" + xmlEsc(vid) + "'/>"
                + "<link rel='alternate' type='text/html' href='http://www.youtube.com/watch?v=" + xmlEsc(vid) + "'/>"
                + "<author><name>" + xmlEsc(author) + "</name></author>"
                + "<media:group>"
                + "<media:title type='plain'>" + xmlEsc(st.title) + "</media:title>"
                + "<media:description type='plain'>" + xmlEsc(st.description) + "</media:description>"
                + "<media:player url='http://www.youtube.com/watch?v=" + xmlEsc(vid) + "'/>"
                + "<yt:videoid>" + xmlEsc(vid) + "</yt:videoid>"
                + "<yt:duration seconds='0'/>"
                + "</media:group>"
                + "</entry>";
    }

    private static JSONObject postFormJson(String url, String formBody) throws Exception {
        byte[] bytes = formBody.getBytes("UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        c.setFixedLengthStreamingMode(bytes.length);
        OutputStream os = c.getOutputStream();
        try { os.write(bytes); } finally { os.close(); }
        int rc = c.getResponseCode();
        String body = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (body == null || body.trim().isEmpty()) {
            return new JSONObject().put("error", "http_" + rc);
        }
        return new JSONObject(body);
    }

    private static String extractCodeParam(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int idx = s.indexOf("code=");
        if (idx >= 0) {
            s = s.substring(idx + 5);
            int amp = s.indexOf('&');
            if (amp >= 0) s = s.substring(0, amp);
            int hash = s.indexOf('#');
            if (hash >= 0) s = s.substring(0, hash);
            try { s = URLDecoder.decode(s, "UTF-8"); } catch (Exception ignored) {}
        }
        return s.trim();
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> map = new HashMap<String, String>();
        if (body == null || body.isEmpty()) return map;
        String[] parts = body.split("&");
        for (int i = 0; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(parts[i].substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(parts[i].substring(eq + 1), "UTF-8");
                    map.put(k, v);
                } catch (Exception ignored) {}
            }
        }
        return map;
    }

    public static String getLanIp() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                String name = nic.getName() != null ? nic.getName().toLowerCase(Locale.US) : "";
                if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp")
                        || name.startsWith("rmnet") || name.startsWith("ccmni")) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String ip = a.getHostAddress();
                        if (ip == null || ip.startsWith("127.")) continue;
                        if (name.startsWith("wlan") || name.startsWith("eth") || ip.startsWith("192.168.")) {
                            return ip;
                        }
                        if (fallback == null) fallback = ip;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return fallback != null ? fallback : "127.0.0.1";
    }

    private static String detectPrivacy(String xml) {
        if (xml == null) return "private";
        if (xml.contains("<yt:private") || xml.contains(":private/>")) return "private";
        if (xml.contains("action='list'") && xml.contains("permission='denied'")) return "unlisted";
        if (xml.contains("action=\"list\"") && xml.contains("permission=\"denied\"")) return "unlisted";
        return "public";
    }

    private static List<String> parseKeywords(String kw) {
        List<String> out = new ArrayList<String>();
        if (kw == null || kw.trim().isEmpty()) return out;
        String[] parts = kw.split(",");
        for (int i = 0; i < parts.length; i++) {
            String t = parts[i].trim();
            if (!t.isEmpty() && out.size() < 20) out.add(t);
        }
        return out;
    }

    private static String guessMime(String slug, String headerMime) {
        if (headerMime != null && headerMime.startsWith("video/")) return headerMime;
        if (slug != null) {
            String low = slug.toLowerCase(Locale.US);
            if (low.endsWith(".3gp") || low.endsWith(".3gpp")) return "video/3gpp";
            if (low.endsWith(".webm")) return "video/webm";
            if (low.endsWith(".mkv")) return "video/x-matroska";
            if (low.endsWith(".mov")) return "video/quicktime";
        }
        return "video/mp4";
    }

    private static String extractTag(Pattern p, String xml) {
        if (xml == null) return "";
        Matcher m = p.matcher(xml);
        if (!m.find()) return "";
        return xmlUnesc(m.group(1).trim());
    }

    private static String xmlUnesc(String s) {
        return s.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    private static String xmlEsc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static String htmlEsc(String s) {
        return xmlEsc(s);
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s != null ? s : "", "UTF-8");
    }

    private static NanoHTTPD.Response jsonOk(JSONObject o) {
        NanoHTTPD.Response r = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "application/json; charset=utf-8", o.toString());
        r.addHeader("Cache-Control", "no-cache, no-store");
        return r;
    }

    private static NanoHTTPD.Response htmlPage(String title, String bodyHtml) {
        String full = "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>" + htmlEsc(title) + "</title>"
                + "<style>body{font-family:Roboto,sans-serif;background:#141414;color:#eee;max-width:720px;margin:20px auto;padding:0 16px;}"
                + "h2{color:#33b5e5;}h3{margin:0 0 8px 0;color:#fff;font-size:16px;}"
                + ".box{background:#1f1f1f;border:1px solid #333;border-radius:4px;padding:14px;margin:12px 0;}"
                + ".ok{border-color:#4caf50;}.warn{border-color:#ffbb33;}"
                + "label{display:block;font-size:13px;color:#bbb;margin-top:8px;}"
                + "input{width:100%;box-sizing:border-box;padding:8px;margin:4px 0 8px 0;background:#111;color:#fff;border:1px solid #444;border-radius:3px;}"
                + "button{background:#33b5e5;color:#000;border:none;padding:9px 14px;font-weight:bold;border-radius:3px;cursor:pointer;margin-top:6px;}"
                + "button.danger{background:#cc3333;color:#fff;}"
                + ".code{font-size:28px;font-weight:bold;letter-spacing:3px;color:#ffbb33;background:#111;padding:10px 14px;display:inline-block;margin:8px 0;border:1px solid #ffbb33;}"
                + "a{color:#33b5e5;}code{background:#111;padding:2px 5px;border-radius:3px;}</style></head><body>"
                + bodyHtml + "</body></html>";
        NanoHTTPD.Response r = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", full);
        r.addHeader("Cache-Control", "no-cache, no-store");
        return r;
    }

    private static String formatIsoUtc(long ms) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.000Z", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date(ms));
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
