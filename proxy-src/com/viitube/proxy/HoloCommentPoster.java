package com.viitube.proxy;

import android.util.Log;
import fi.iki.elonen.NanoHTTPD;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Handles real comment posting from YouTube 3.5.5 (POST /feeds/api/videos/<id>/comments)
 * via signed-in YouTube Innertube next -> createCommentParams -> comment/create_comment.
 */
public final class HoloCommentPoster {
    private static final String TAG = "HoloCommentPoster";
    private static final String WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String WEB_VER = "2.20260907.06.00";
    private static final Pattern CONTENT_TAG = Pattern.compile("<content[^>]*>(.*?)</content>", Pattern.DOTALL);

    private HoloCommentPoster() {}

    public static boolean isPost(NanoHTTPD.IHTTPSession session) {
        return session != null && session.getMethod() == NanoHTTPD.Method.POST;
    }

    public static NanoHTTPD.Response handlePost(String videoId, NanoHTTPD.IHTTPSession session, Config cfg) {
        if (!YouTubeAuth.signedIn()) {
            Log.w(TAG, "POST comment rejected: not signed into YouTubeProxy");
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.UNAUTHORIZED, "text/plain; charset=utf-8", "Sign in to YouTube Proxy first");
        }
        try {
            String rawBody = GpmEndpoint.readBody(session);
            String commentText = extractContent(rawBody);
            if (commentText.isEmpty()) {
                Log.w(TAG, "POST comment empty text for " + videoId + " raw=" + rawBody);
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain; charset=utf-8", "Empty comment");
            }
            Log.i(TAG, "Posting comment on " + videoId + " (" + commentText.length() + " chars)");

            Map<String, String> qp = session.getParms();
            boolean dryRun = qp != null && "1".equals(qp.get("dryrun"));

            // If this video is a live stream with live chat, route POST to YouTube Live Chat send_message!
            NanoHTTPD.Response chatResp = HoloLiveChat.tryHandlePost(videoId, commentText, dryRun);
            if (chatResp != null) {
                return chatResp;
            }

            String params = fetchCreateCommentParams(videoId);
            if (params == null || params.isEmpty()) {
                Log.w(TAG, "Could not obtain createCommentParams for " + videoId);
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain; charset=utf-8",
                        "Comments disabled or createCommentParams missing");
            }
            if (dryRun) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.OK, "text/plain; charset=utf-8",
                        "DRYRUN_OK createCommentParams_len=" + params.length() + " text=" + commentText);
            }

            String createdId = submitComment(videoId, params, commentText);
            if (createdId == null) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain; charset=utf-8",
                        "YouTube rejected comment submission");
            }

            Log.i(TAG, "Comment posted on " + videoId + " id=" + createdId);
            String author = YouTubeAuth.accountName();
            if (author == null || author.isEmpty()) author = "You";
            String nowIso = nowIsoUtc();
            String xml = "<?xml version='1.0' encoding='UTF-8'?>"
                    + "<entry xmlns='http://www.w3.org/2005/Atom' xmlns:yt='http://gdata.youtube.com/schemas/2007'>"
                    + "<id>tag:youtube.com,2008:comment:" + xmlEsc(videoId) + ":" + xmlEsc(createdId) + "</id>"
                    + "<published>" + nowIso + "</published>"
                    + "<updated>" + nowIso + "</updated>"
                    + "<title type='text'>Comment by " + xmlEsc(author) + "</title>"
                    + "<content type='text'>" + xmlEsc(commentText) + "</content>"
                    + "<author><name>" + xmlEsc(author) + "</name>"
                    + "<uri>http://gdata.youtube.com/feeds/api/users/" + xmlEsc(author) + "</uri></author>"
                    + "</entry>";

            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.CREATED, "application/atom+xml; charset=utf-8", xml);
        } catch (Throwable t) {
            Log.w(TAG, "POST comment failed for " + videoId + ": " + t);
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain; charset=utf-8",
                    "Comment failed: " + t.getMessage());
        }
    }

    /**
     * Fetches createCommentParams for a video via signed-in WEB next -> comments continuation.
     */
    public static String fetchCreateCommentParams(String videoId) throws Exception {
        JSONObject body1 = new JSONObject();
        body1.put("context", webContext("https://www.youtube.com/watch?v=" + videoId));
        body1.put("videoId", videoId);

        JSONObject next1 = signedWebPost("next", body1, "https://www.youtube.com/watch?v=" + videoId);
        String direct = findStringKey(next1, "createCommentParams");
        if (direct != null && !direct.isEmpty()) return direct;

        // Find comments continuation token (itemSectionRenderer with targetId=comments-section or engagement panel)
        String cont = findCommentsContinuation(next1);
        if (cont == null || cont.isEmpty()) {
            Log.w(TAG, "No comments continuation token found in next(" + videoId + ")");
            return null;
        }
        JSONObject body2 = new JSONObject();
        body2.put("context", webContext("https://www.youtube.com/watch?v=" + videoId));
        body2.put("continuation", cont);
        JSONObject next2 = signedWebPost("next", body2, "https://www.youtube.com/watch?v=" + videoId);
        return findStringKey(next2, "createCommentParams");
    }

    private static String submitComment(String videoId, String createParams, String commentText) throws Exception {
        JSONObject body = new JSONObject();
        body.put("context", webContext("https://www.youtube.com/watch?v=" + videoId));
        body.put("createCommentParams", createParams);
        body.put("commentText", commentText);

        JSONObject resp = signedWebPost("comment/create_comment", body, "https://www.youtube.com/watch?v=" + videoId);
        if (resp.has("error")) {
            Log.w(TAG, "create_comment error: " + resp.opt("error"));
            return null;
        }
        String cid = findStringKey(resp, "commentId");
        if (cid != null && !cid.isEmpty()) return cid;

        // Also check actionResults status
        JSONArray results = resp.optJSONArray("actionResults");
        if (results != null && results.length() > 0) {
            JSONObject r0 = results.optJSONObject(0);
            String st = r0 != null ? r0.optString("status", "") : "";
            if ("STATUS_SUCCEEDED".equals(st)) {
                return "holo_" + System.currentTimeMillis();
            }
            Log.w(TAG, "create_comment status=" + st + " resp=" + resp.toString().substring(0, Math.min(300, resp.toString().length())));
            return null;
        }
        if (resp.has("actions") || resp.has("frameworkUpdates")) {
            return "holo_" + System.currentTimeMillis();
        }
        Log.w(TAG, "create_comment unexpected resp: " + resp.toString().substring(0, Math.min(300, resp.toString().length())));
        return null;
    }

    private static JSONObject webContext(String originalUrl) throws Exception {
        JSONObject cli = new JSONObject();
        cli.put("clientName", "WEB");
        cli.put("clientVersion", WEB_VER);
        cli.put("hl", HoloCategoriesEndpoint.deviceHl());
        cli.put("gl", HoloCategoriesEndpoint.deviceGl());
        cli.put("originalUrl", originalUrl);
        return new JSONObject().put("client", cli);
    }

    private static JSONObject signedWebPost(String endpoint, JSONObject body, String referer) throws Exception {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Content-Type", "application/json");
        h.put("User-Agent", WEB_UA);
        h.put("X-YouTube-Client-Name", "1");
        h.put("X-YouTube-Client-Version", WEB_VER);
        h.put("Origin", "https://www.youtube.com");
        h.put("Referer", referer);
        YouTubeAuth.sign(h, "https://www.youtube.com");

        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://www.youtube.com/youtubei/v1/" + endpoint + "?prettyPrint=false").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        for (Map.Entry<String, String> e : h.entrySet()) {
            c.setRequestProperty(e.getKey(), e.getValue());
        }
        byte[] data = body.toString().getBytes("UTF-8");
        c.setFixedLengthStreamingMode(data.length);
        OutputStream os = c.getOutputStream();
        try { os.write(data); } finally { os.close(); }
        int rc = c.getResponseCode();
        String s = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (rc < 200 || rc >= 300) {
            throw new IOException("HTTP " + rc + " " + endpoint + ": " + (s.length() > 250 ? s.substring(0, 250) : s));
        }
        return new JSONObject(s);
    }

    private static String findCommentsContinuation(Object node) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            String tid = o.optString("targetId", "");
            if ("comments-section".equals(tid) || "engagement-panel-comments-section".equals(tid)) {
                String tok = findStringKey(o, "token");
                if (tok != null && !tok.isEmpty()) return tok;
            }
            if ("comment-item-section".equals(o.optString("sectionIdentifier", ""))) {
                String tok = findStringKey(o, "token");
                if (tok != null && !tok.isEmpty()) return tok;
            }
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String res = findCommentsContinuation(o.opt(it.next()));
                if (res != null && !res.isEmpty()) return res;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String res = findCommentsContinuation(arr.opt(i));
                if (res != null && !res.isEmpty()) return res;
            }
        }
        return null;
    }

    private static String findStringKey(Object node, String key) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            String v = o.optString(key, "");
            if (!v.isEmpty()) return v;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String res = findStringKey(o.opt(it.next()), key);
                if (res != null && !res.isEmpty()) return res;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String res = findStringKey(arr.opt(i), key);
                if (res != null && !res.isEmpty()) return res;
            }
        }
        return null;
    }

    private static String extractContent(String xml) {
        if (xml == null || xml.isEmpty()) return "";
        Matcher m = CONTENT_TAG.matcher(xml);
        if (!m.find()) return "";
        String raw = m.group(1);
        raw = raw.replace("&lt;", "<")
                 .replace("&gt;", ">")
                 .replace("&quot;", "\"")
                 .replace("&apos;", "'")
                 .replace("&#39;", "'")
                 .replace("&amp;", "&");
        return raw.trim();
    }

    private static String xmlEsc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static String nowIsoUtc() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.000Z", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date());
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
