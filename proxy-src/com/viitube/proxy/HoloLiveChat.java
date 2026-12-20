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
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Real-time YouTube Live Chat backend for YouTube 3.5.5:
 * - Bootstraps from https://www.youtube.com/live_chat?is_popout=1&v=<id> (gets live messages,
 *   exact current INNERTUBE_CLIENT_VERSION, INNERTUBE_API_KEY, continuation, and sendParams in 1 request!)
 * - Polls incremental updates via youtubei/v1/live_chat/get_live_chat
 * - Maintains per-stream deduplicated message ring buffer (newest first)
 * - Serves GData Atom XML on GET /feeds/api/videos/<id>/comments for live streams
 * - Serves lightweight JSON on GET /proxy/icon/chat_<id>.json (or ?chat_poll=1) for smooth auto-polling
 * - Sends live chat messages via signed-in live_chat/send_message on POST /feeds/api/videos/<id>/comments
 */
public final class HoloLiveChat {
    private static final String TAG = "HoloLiveChat";
    private static final String WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String DEFAULT_WEB_VER = "2.20251201.00.00";
    private static final Pattern PAT_API_KEY = Pattern.compile("\"INNERTUBE_API_KEY\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern PAT_CLI_VER = Pattern.compile("\"INNERTUBE_CLIENT_VERSION\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern PAT_VISITOR = Pattern.compile("\"VISITOR_DATA\"\\s*:\\s*\"([^\"]+)\"");
    private static final int MAX_MESSAGES = 80;
    private static final long MIN_POLL_INTERVAL_MS = 2500L;
    private static final long LEADERBOARD_REFRESH_MS = 15000L;
    private static final AtomicLong MSG_SEQ = new AtomicLong(1L);

    private static volatile String cachedApiKey = "";
    private static volatile String cachedClientVer = DEFAULT_WEB_VER;
    private static volatile String cachedVisitorData = "";

    private static final class LeaderboardEntry {
        final int rank;
        final String name;
        final String xp;
        final boolean crown;

        LeaderboardEntry(int rank, String name, String xp, boolean crown) {
            this.rank = rank;
            this.name = name;
            this.xp = xp;
            this.crown = crown;
        }
    }

    private static final class ChatMsg {
        final String id;
        final String rolePrefix;
        final String rawAuthor;
        final String crownTag; // e.g. "#1", "#2", "#3" from beforeContentButtons
        final String text;
        final long tsMs;

        ChatMsg(String id, String rolePrefix, String rawAuthor, String crownTag, String text, long tsMs) {
            this.id = id;
            this.rolePrefix = rolePrefix != null ? rolePrefix : "";
            this.rawAuthor = rawAuthor != null ? rawAuthor : "";
            this.crownTag = crownTag != null ? crownTag : "";
            this.text = text != null ? text : "";
            this.tsMs = tsMs;
        }
    }

    private static final class ChatState {
        String continuation;
        String sendParams;
        String restrictReason = "";
        String leaderboardParams;
        boolean hasChat;
        boolean checkedBoot;
        long lastPollMs;
        long lastBootMs;
        long lastLeaderboardMs;
        final List<LeaderboardEntry> leaderboard = new ArrayList<LeaderboardEntry>();
        final Map<String, LeaderboardEntry> lbByName = new HashMap<String, LeaderboardEntry>();
        final LinkedHashMap<String, ChatMsg> messages = new LinkedHashMap<String, ChatMsg>(128, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, ChatMsg> eldest) {
                return size() > MAX_MESSAGES;
            }
        };
    }

    private static final Map<String, ChatState> STATES = new LinkedHashMap<String, ChatState>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ChatState> eldest) {
            return size() > 16;
        }
    };

    private HoloLiveChat() {}

    private static ChatState getState(String videoId) {
        synchronized (STATES) {
            ChatState st = STATES.get(videoId);
            if (st == null) {
                st = new ChatState();
                STATES.put(videoId, st);
            }
            return st;
        }
    }

    public static void clearVideo(String videoId) {
        if (videoId == null || videoId.isEmpty()) return;
        synchronized (STATES) {
            STATES.remove(videoId);
        }
    }

    public static boolean isKnownLiveChat(String videoId) {
        if (videoId == null || videoId.isEmpty()) return false;
        if (HoloHlsProxy.isKnownLive(videoId)) return true;
        synchronized (STATES) {
            ChatState st = STATES.get(videoId);
            return st != null && st.hasChat;
        }
    }

    public static NanoHTTPD.Response handleJsonPoll(NanoHTTPD.IHTTPSession session) {
        String uri = session != null ? session.getUri() : null;
        if (uri == null) return jsonError("bad chat uri");
        int slash = uri.lastIndexOf('/');
        String name = slash >= 0 ? uri.substring(slash + 1) : uri;
        if (!name.startsWith("chat_") || !name.endsWith(".json")) {
            return jsonError("bad chat path");
        }
        String videoId = name.substring("chat_".length(), name.length() - 5);
        return buildJsonResponse(videoId);
    }

    public static NanoHTTPD.Response tryHandleGet(String videoId, NanoHTTPD.IHTTPSession session, Config cfg) {
        if (videoId == null || videoId.isEmpty()) return null;
        Map<String, String> qp = session != null ? session.getParms() : null;
        boolean forceJson = qp != null && "1".equals(qp.get("chat_poll"));
        boolean forceLive = forceJson || (qp != null && "1".equals(qp.get("livechat")));
        if (!forceLive && !isKnownLiveChat(videoId)) {
            return null;
        }
        if (forceJson) {
            return buildJsonResponse(videoId);
        }

        int startIndex = 1;
        if (qp != null && qp.get("start-index") != null) {
            try { startIndex = Integer.parseInt(qp.get("start-index")); } catch (Exception ignored) {}
        }
        if (startIndex > 1) {
            return buildAtomResponse(videoId, session, new ArrayList<ChatMsg>(), startIndex);
        }

        List<ChatMsg> msgs = pollChat(videoId);
        return buildAtomResponse(videoId, session, msgs, 1);
    }

    public static NanoHTTPD.Response tryHandlePost(String videoId, String messageText, boolean dryRun) {
        if (videoId == null || videoId.isEmpty() || !isKnownLiveChat(videoId)) {
            return null;
        }
        if (!YouTubeAuth.signedIn()) {
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.UNAUTHORIZED, "text/plain; charset=utf-8",
                    "Sign in to YouTube Proxy first");
        }
        try {
            ChatState st = getState(videoId);
            boolean needRefresh;
            synchronized (st) {
                needRefresh = (st.sendParams == null || st.sendParams.isEmpty());
                if (needRefresh) {
                    st.continuation = null;
                    st.lastPollMs = 0L;
                    st.checkedBoot = false;
                }
            }
            if (needRefresh) {
                pollChat(videoId);
            }
            String sendParams;
            String reason;
            synchronized (st) {
                sendParams = st.sendParams;
                reason = st.restrictReason;
            }
            if (sendParams == null || sendParams.isEmpty()) {
                Log.w(TAG, "No sendLiveChatMessageEndpoint params for " + videoId
                        + (reason != null && !reason.isEmpty() ? (" (" + reason + ")") : ""));
                String errMsg = (reason != null && !reason.isEmpty())
                        ? reason : "Live chat send unavailable for this stream";
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain; charset=utf-8",
                        errMsg);
            }
            if (dryRun) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.OK, "text/plain; charset=utf-8",
                        "LIVECHAT_DRYRUN_OK sendParams_len=" + sendParams.length() + " text=" + messageText);
            }

            String clientMsgId = "holo_" + System.currentTimeMillis() + "_" + MSG_SEQ.getAndIncrement();
            JSONObject seg = new JSONObject().put("text", messageText);
            JSONObject rich = new JSONObject().put("textSegments", new JSONArray().put(seg));
            JSONObject body = new JSONObject();
            body.put("context", webContext("https://www.youtube.com/live_chat?is_popout=1&v=" + videoId));
            body.put("params", sendParams);
            body.put("clientMessageId", clientMsgId);
            body.put("richMessage", rich);

            JSONObject resp = webPost("live_chat/send_message", body,
                    "https://www.youtube.com/live_chat?is_popout=1&v=" + videoId, true);
            if (resp.has("error")) {
                Log.w(TAG, "live_chat/send_message error: " + resp.opt("error"));
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain; charset=utf-8",
                        "YouTube rejected live chat message");
            }

            String sentId = findStringKey(resp, "id");
            if (sentId == null || sentId.isEmpty()) sentId = clientMsgId;
            String author = YouTubeAuth.accountName();
            if (author == null || author.isEmpty()) author = "You";
            long now = System.currentTimeMillis();

            synchronized (st) {
                st.messages.put(sentId, new ChatMsg(sentId, "", author, "", messageText, now));
            }
            Log.i(TAG, "Live chat message sent on " + videoId + " id=" + sentId);

            String nowIso = formatIsoUtc(now);
            String xml = "<?xml version='1.0' encoding='UTF-8'?>"
                    + "<entry xmlns='http://www.w3.org/2005/Atom' xmlns:yt='http://gdata.youtube.com/schemas/2007'>"
                    + "<id>tag:youtube.com,2008:comment:" + xmlEsc(videoId) + ":" + xmlEsc(sentId) + "</id>"
                    + "<published>" + nowIso + "</published>"
                    + "<updated>" + nowIso + "</updated>"
                    + "<title type='text'>Chat by " + xmlEsc(author) + "</title>"
                    + "<content type='text'>" + xmlEsc(messageText) + "</content>"
                    + "<author><name>" + xmlEsc(author) + "</name>"
                    + "<uri>http://gdata.youtube.com/feeds/api/users/" + xmlEsc(author) + "</uri></author>"
                    + "</entry>";
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.CREATED, "application/atom+xml; charset=utf-8", xml);
        } catch (Throwable t) {
            Log.w(TAG, "send_message failed for " + videoId + ": " + t);
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain; charset=utf-8",
                    "Live chat send failed: " + t.getMessage());
        }
    }

    private static List<ChatMsg> pollChat(String videoId) {
        ChatState st = getState(videoId);
        synchronized (st) {
            long now = System.currentTimeMillis();
            if (st.lastPollMs > 0 && now - st.lastPollMs < MIN_POLL_INTERVAL_MS && !st.messages.isEmpty()) {
                return snapshotNewestFirst(st);
            }
            try {
                // Step 1: Bootstrap via popout live_chat HTML (gets initial messages + live continuation + sendParams + clientVersion)
                if (st.continuation == null || st.continuation.isEmpty()) {
                    if (st.checkedBoot && !st.hasChat && now - st.lastBootMs < 30000L) {
                        return snapshotNewestFirst(st);
                    }
                    st.checkedBoot = true;
                    st.lastBootMs = now;
                    boolean ok = bootstrapFromPopoutHtml(videoId, st);
                    st.lastPollMs = System.currentTimeMillis();
                    if (ok) {
                        maybeRefreshLeaderboardLocked(videoId, st, true);
                        return snapshotNewestFirst(st);
                    }
                    return snapshotNewestFirst(st);
                }

                // Step 2: Incremental poll via live_chat/get_live_chat using exact clientVersion + API key + continuation
                JSONObject body = new JSONObject();
                body.put("context", webContext("https://www.youtube.com/live_chat?is_popout=1&v=" + videoId));
                body.put("continuation", st.continuation);

                JSONObject resp = webPost("live_chat/get_live_chat", body,
                        "https://www.youtube.com/live_chat?is_popout=1&v=" + videoId, YouTubeAuth.signedIn());
                int added = ingestLiveChatPayload(st, resp);
                maybeRefreshLeaderboardLocked(videoId, st, false);
                st.lastPollMs = System.currentTimeMillis();
                Log.i(TAG, "LiveChat poll " + videoId + ": +" + added + " msgs (buf=" + st.messages.size()
                        + ", lb=" + st.leaderboard.size() + ", canSend=" + (st.sendParams != null) + ")");
            } catch (Throwable t) {
                Log.w(TAG, "LiveChat poll failed for " + videoId + ": " + t);
                st.continuation = null;
            }
            return snapshotNewestFirst(st);
        }
    }

    private static boolean bootstrapFromPopoutHtml(String videoId, ChatState st) throws Exception {
        String url = "https://www.youtube.com/live_chat?is_popout=1&v=" + URLEncoder.encode(videoId, "UTF-8");
        Map<String, String> h = new HashMap<String, String>();
        h.put("User-Agent", WEB_UA);
        h.put("Accept-Language", HoloCategoriesEndpoint.acceptLanguage());
        h.put("Referer", "https://www.youtube.com/watch?v=" + videoId);
        if (YouTubeAuth.signedIn()) {
            YouTubeAuth.sign(h, "https://www.youtube.com");
        }
        String html = httpGetText(url, h);
        if (html == null || html.isEmpty()) return false;

        Matcher mk = PAT_API_KEY.matcher(html);
        if (mk.find()) cachedApiKey = mk.group(1);
        Matcher mv = PAT_CLI_VER.matcher(html);
        if (mv.find()) cachedClientVer = mv.group(1);
        Matcher mvd = PAT_VISITOR.matcher(html);
        if (mvd.find()) cachedVisitorData = mvd.group(1);

        String jsonStr = extractJsonAfterMarker(html, "window[\"ytInitialData\"] = ");
        if (jsonStr == null) jsonStr = extractJsonAfterMarker(html, "var ytInitialData = ");
        if (jsonStr == null) {
            Log.w(TAG, "ytInitialData not found in live_chat HTML for " + videoId + " (len=" + html.length() + ")");
            return false;
        }

        JSONObject initData = new JSONObject(jsonStr);
        int added = ingestLiveChatPayload(st, initData);
        st.hasChat = (st.continuation != null && !st.continuation.isEmpty()) || !st.messages.isEmpty();
        Log.i(TAG, "LiveChat boot " + videoId + ": +" + added + " msgs, ver=" + cachedClientVer
                + ", key=" + (!cachedApiKey.isEmpty()) + ", hasCont=" + (st.continuation != null)
                + ", canSend=" + (st.sendParams != null));
        return st.hasChat;
    }

    private static int ingestLiveChatPayload(ChatState st, JSONObject root) {
        if (root == null) return 0;
        JSONObject lcc = null;
        JSONObject cc = root.optJSONObject("continuationContents");
        if (cc != null) lcc = cc.optJSONObject("liveChatContinuation");
        if (lcc == null) {
            JSONObject contents = root.optJSONObject("contents");
            if (contents != null) lcc = contents.optJSONObject("liveChatRenderer");
        }
        if (lcc == null) {
            lcc = findObjectKey(root, "liveChatRenderer");
        }
        if (lcc == null) {
            Log.w(TAG, "No liveChatContinuation/liveChatRenderer in payload keys=" + root.names());
            st.continuation = null;
            return 0;
        }
        String nextCont = extractNextContinuation(lcc.optJSONArray("continuations"));
        if (nextCont != null && !nextCont.isEmpty()) {
            st.continuation = nextCont;
        }
        JSONObject ap = lcc.optJSONObject("actionPanel");
        String sp = findSendMessageParams(ap != null ? ap : lcc);
        if (sp != null && !sp.isEmpty()) {
            st.sendParams = sp;
            st.restrictReason = "";
        } else if (ap != null) {
            String reason = extractRestrictReason(ap);
            if (reason != null && !reason.isEmpty()) {
                st.restrictReason = reason;
            }
            Log.i(TAG, "LiveChat actionPanel no sendParams: keys=" + ap.names() + " reason=" + st.restrictReason);
        }
        if (st.leaderboardParams == null || st.leaderboardParams.isEmpty()) {
            String lp = extractLeaderboardParams(lcc);
            if (lp != null && !lp.isEmpty()) {
                st.leaderboardParams = lp;
            }
        }
        JSONArray actions = lcc.optJSONArray("actions");
        int added = 0;
        if (actions != null) {
            for (int i = 0; i < actions.length(); i++) {
                JSONObject act = actions.optJSONObject(i);
                if (st.leaderboardParams == null || st.leaderboardParams.isEmpty()) {
                    String lp = extractLeaderboardParams(act);
                    if (lp != null && !lp.isEmpty()) {
                        st.leaderboardParams = lp;
                    }
                }
                ChatMsg m = parseChatAction(act);
                if (m != null && !m.text.isEmpty()) {
                    if (!st.messages.containsKey(m.id)) {
                        st.messages.put(m.id, m);
                        added++;
                    }
                }
            }
        }
        return added;
    }

    private static String extractLeaderboardParams(Object node) {
        if (node == null) return null;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject ep = o.optJSONObject("showEngagementPanelEndpoint");
            if (ep != null) {
                JSONObject idObj = ep.optJSONObject("identifier");
                if (idObj != null && "PAlive_viewer_leaderboard".equals(idObj.optString("tag", ""))) {
                    JSONObject gc = ep.optJSONObject("globalConfiguration");
                    if (gc != null) {
                        String raw = gc.optString("params", "");
                        if (!raw.isEmpty()) {
                            try { return URLDecoder.decode(raw, "UTF-8"); } catch (Exception e) { return raw; }
                        }
                    }
                }
            }
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                String res = extractLeaderboardParams(o.opt(k));
                if (res != null && !res.isEmpty()) return res;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String res = extractLeaderboardParams(arr.opt(i));
                if (res != null && !res.isEmpty()) return res;
            }
        }
        return null;
    }

    private static void maybeRefreshLeaderboardLocked(String videoId, ChatState st, boolean force) {
        if (st.leaderboardParams == null || st.leaderboardParams.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (!force && st.lastLeaderboardMs > 0 && now - st.lastLeaderboardMs < LEADERBOARD_REFRESH_MS) {
            return;
        }
        st.lastLeaderboardMs = now;
        try {
            JSONObject body = new JSONObject();
            body.put("context", webContext("https://www.youtube.com/live_chat?is_popout=1&v=" + videoId));
            body.put("panelId", "PAlive_viewer_leaderboard");
            body.put("params", st.leaderboardParams);

            JSONObject resp = webPost("get_panel", body,
                    "https://www.youtube.com/live_chat?is_popout=1&v=" + videoId, YouTubeAuth.signedIn());
            List<LeaderboardEntry> parsed = new ArrayList<LeaderboardEntry>();
            collectLeaderboardItems(resp, parsed);
            if (!parsed.isEmpty()) {
                st.leaderboard.clear();
                st.leaderboard.addAll(parsed);
                st.lbByName.clear();
                for (int i = 0; i < parsed.size(); i++) {
                    LeaderboardEntry e = parsed.get(i);
                    String k1 = normalizeHandleKey(e.name);
                    if (!k1.isEmpty()) st.lbByName.put(k1, e);
                }
                Log.i(TAG, "Leaderboard " + videoId + ": " + parsed.size() + " viewers (top1="
                        + parsed.get(0).name + " " + parsed.get(0).xp + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Leaderboard fetch failed for " + videoId + ": " + t.getMessage());
        }
    }

    private static void collectLeaderboardItems(Object node, List<LeaderboardEntry> out) {
        if (node == null || out.size() >= 50) return;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject vm = o.optJSONObject("liveLeaderboardItemViewModel");
            if (vm != null) {
                String rankStr = "";
                JSONObject ro = vm.optJSONObject("rank");
                if (ro != null) rankStr = ro.optString("content", "");
                int rank = out.size() + 1;
                try { if (!rankStr.isEmpty()) rank = Integer.parseInt(rankStr.trim()); } catch (Exception ignored) {}
                String xp = "";
                JSONObject po = vm.optJSONObject("points");
                if (po != null) xp = po.optString("content", "").trim();
                String name = "";
                boolean crown = false;
                JSONObject content = vm.optJSONObject("content");
                if (content != null) {
                    JSONObject cc = content.optJSONObject("liveLeaderboardItemChannelContentViewModel");
                    if (cc != null) {
                        JSONObject dn = cc.optJSONObject("displayName");
                        if (dn != null) name = dn.optString("content", "").trim();
                        if (cc.has("badge")) crown = true;
                    }
                }
                if (!name.isEmpty() && !xp.isEmpty()) {
                    out.add(new LeaderboardEntry(rank, name, xp, crown || rank <= 3));
                }
                return;
            }
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                collectLeaderboardItems(o.opt(it.next()), out);
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                collectLeaderboardItems(arr.opt(i), out);
            }
        }
    }

    private static String normalizeHandleKey(String name) {
        if (name == null) return "";
        String s = name.trim();
        if (s.startsWith("@")) s = s.substring(1);
        return s.toLowerCase(Locale.US);
    }

    private static String formatAuthorWithXp(ChatMsg m, ChatState st) {
        StringBuilder sb = new StringBuilder();
        if (m.rolePrefix != null && !m.rolePrefix.isEmpty()) {
            sb.append(m.rolePrefix);
        }
        LeaderboardEntry lb = null;
        if (st != null && m.rawAuthor != null && !m.rawAuthor.isEmpty()) {
            lb = st.lbByName.get(normalizeHandleKey(m.rawAuthor));
        }
        if (lb != null) {
            if (lb.rank <= 3 || lb.crown) {
                sb.append("[#").append(lb.rank).append(" \u2022 ").append(lb.xp).append("] ");
            } else {
                sb.append("[").append(lb.xp).append("] ");
            }
        } else if (m.crownTag != null && !m.crownTag.isEmpty()) {
            sb.append("[").append(m.crownTag).append("] ");
        }
        sb.append(m.rawAuthor);
        return sb.toString();
    }

    private static String extractJsonAfterMarker(String html, String marker) {
        int idx = html.indexOf(marker);
        if (idx < 0) return null;
        int start = html.indexOf('{', idx + marker.length());
        if (start < 0) return null;
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        int len = html.length();
        for (int i = start; i < len; i++) {
            char c = html.charAt(i);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
            } else {
                if (c == '"') {
                    inStr = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return html.substring(start, i + 1);
                    }
                }
            }
        }
        return null;
    }

    private static List<ChatMsg> snapshotNewestFirst(ChatState st) {
        List<ChatMsg> ordered = new ArrayList<ChatMsg>(st.messages.values());
        List<ChatMsg> rev = new ArrayList<ChatMsg>(ordered.size());
        for (int i = ordered.size() - 1; i >= 0; i--) {
            rev.add(ordered.get(i));
        }
        return rev;
    }

    private static String extractNextContinuation(JSONArray arr) {
        if (arr == null) return null;
        String[] keys = {
                "invalidationContinuationData",
                "timedContinuationData",
                "reloadContinuationData",
                "liveChatReplayContinuationData"
        };
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            for (int k = 0; k < keys.length; k++) {
                JSONObject sub = o.optJSONObject(keys[k]);
                if (sub != null) {
                    String c = sub.optString("continuation", "");
                    if (!c.isEmpty()) return c;
                }
            }
        }
        return null;
    }

    private static ChatMsg parseChatAction(JSONObject action) {
        if (action == null) return null;
        JSONObject add = action.optJSONObject("addChatItemAction");
        if (add == null) return null;
        JSONObject item = add.optJSONObject("item");
        if (item == null) return null;

        JSONObject r = item.optJSONObject("liveChatTextMessageRenderer");
        if (r != null) {
            String id = r.optString("id", "");
            String author = readSimpleOrRuns(r.optJSONObject("authorName"));
            String badge = formatBadges(r.optJSONArray("authorBadges"));
            String crownTag = extractCrownTag(r.optJSONArray("beforeContentButtons"));
            String msg = readMessageRuns(r.optJSONObject("message"));
            long ts = parseTimestampUsec(r.optString("timestampUsec", ""));
            if (id.isEmpty()) id = "txt_" + ts + "_" + author.hashCode() + "_" + msg.hashCode();
            if (author.isEmpty()) author = HoloCategoriesEndpoint.isRu() ? "\u0417\u0440\u0438\u0442\u0435\u043B\u044C" : "Viewer";
            return new ChatMsg(id, badge, author, crownTag, msg, ts);
        }

        r = item.optJSONObject("liveChatPaidMessageRenderer");
        if (r != null) {
            String id = r.optString("id", "");
            String author = readSimpleOrRuns(r.optJSONObject("authorName"));
            String amount = readSimpleOrRuns(r.optJSONObject("purchaseAmountText"));
            String msg = readMessageRuns(r.optJSONObject("message"));
            long ts = parseTimestampUsec(r.optString("timestampUsec", ""));
            if (id.isEmpty()) id = "sc_" + ts + "_" + author.hashCode();
            if (author.isEmpty()) author = "SuperChat";
            String fullText = amount.isEmpty() ? msg : ("[" + amount + "] " + msg);
            return new ChatMsg(id, "★ ", author, "", fullText.trim(), ts);
        }

        r = item.optJSONObject("liveChatMembershipItemRenderer");
        if (r != null) {
            String id = r.optString("id", "");
            String author = readSimpleOrRuns(r.optJSONObject("authorName"));
            String sub = readSimpleOrRuns(r.optJSONObject("headerSubtext"));
            if (sub.isEmpty()) sub = readSimpleOrRuns(r.optJSONObject("headerPrimaryText"));
            long ts = parseTimestampUsec(r.optString("timestampUsec", ""));
            if (id.isEmpty()) id = "mem_" + ts + "_" + author.hashCode();
            if (author.isEmpty()) author = HoloCategoriesEndpoint.isRu() ? "\u0421\u043F\u043E\u043D\u0441\u043E\u0440" : "Member";
            String defSub = HoloCategoriesEndpoint.isRu()
                    ? "\u0421\u0442\u0430\u043B \u0441\u043F\u043E\u043D\u0441\u043E\u0440\u043E\u043C \u043A\u0430\u043D\u0430\u043B\u0430"
                    : "Became a channel member";
            return new ChatMsg(id, "\u2605 ", author, "", sub.isEmpty() ? defSub : sub, ts);
        }

        return null;
    }

    private static String extractCrownTag(JSONArray beforeBtns) {
        if (beforeBtns == null) return "";
        for (int i = 0; i < beforeBtns.length(); i++) {
            JSONObject b = beforeBtns.optJSONObject(i);
            JSONObject vm = b != null ? b.optJSONObject("buttonViewModel") : null;
            if (vm == null) continue;
            String icon = vm.optString("iconName", "");
            String title = vm.optString("title", "").trim();
            if (icon.contains("CROWN") && !title.isEmpty()) {
                return title;
            }
        }
        return "";
    }

    private static String formatBadges(JSONArray badges) {
        if (badges == null || badges.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < badges.length(); i++) {
            JSONObject b = badges.optJSONObject(i);
            JSONObject br = b != null ? b.optJSONObject("liveChatAuthorBadgeRenderer") : null;
            if (br == null) continue;
            JSONObject ic = br.optJSONObject("icon");
            String type = ic != null ? ic.optString("iconType", "") : "";
            if ("OWNER".equals(type)) sb.append(HoloCategoriesEndpoint.isRu() ? "[\u0410\u0432\u0442\u043E\u0440] " : "[Owner] ");
            else if ("MODERATOR".equals(type)) sb.append(HoloCategoriesEndpoint.isRu() ? "[\u041C\u043E\u0434] " : "[Mod] ");
            else if ("VERIFIED".equals(type)) sb.append("✓ ");
            else if (br.has("customThumbnail")) sb.append("★ ");
        }
        return sb.toString();
    }

    private static String readSimpleOrRuns(JSONObject obj) {
        if (obj == null) return "";
        String s = obj.optString("simpleText", "");
        if (!s.isEmpty()) return s;
        return readMessageRuns(obj);
    }

    private static String readMessageRuns(JSONObject obj) {
        if (obj == null) return "";
        JSONArray runs = obj.optJSONArray("runs");
        if (runs == null) return obj.optString("simpleText", "");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run == null) continue;
            String t = run.optString("text", "");
            if (!t.isEmpty()) {
                sb.append(t);
                continue;
            }
            JSONObject emoji = run.optJSONObject("emoji");
            if (emoji != null) {
                if (!emoji.optBoolean("isCustomEmoji", false)) {
                    String eid = emoji.optString("emojiId", "");
                    if (!eid.isEmpty()) { sb.append(eid); continue; }
                }
                JSONArray sc = emoji.optJSONArray("shortcuts");
                if (sc != null && sc.length() > 0) {
                    sb.append(sc.optString(0, ""));
                } else {
                    String eid = emoji.optString("emojiId", "");
                    if (!eid.isEmpty()) sb.append(eid);
                }
            }
        }
        return sb.toString().trim();
    }

    private static long parseTimestampUsec(String usec) {
        if (usec != null && !usec.isEmpty()) {
            try { return Long.parseLong(usec) / 1000L; } catch (Exception ignored) {}
        }
        return System.currentTimeMillis();
    }

    private static NanoHTTPD.Response buildJsonResponse(String videoId) {
        try {
            List<ChatMsg> msgs = pollChat(videoId);
            ChatState st = getState(videoId);
            JSONObject root = new JSONObject();
            synchronized (st) {
                root.put("live", st.hasChat || isKnownLiveChat(videoId));
                root.put("canSend", st.sendParams != null && !st.sendParams.isEmpty());
                root.put("restrictReason", st.restrictReason != null ? st.restrictReason : "");
                JSONArray lbArr = new JSONArray();
                for (int i = 0; i < st.leaderboard.size(); i++) {
                    LeaderboardEntry e = st.leaderboard.get(i);
                    JSONObject lo = new JSONObject();
                    lo.put("rank", e.rank);
                    lo.put("name", e.name);
                    lo.put("xp", e.xp);
                    lo.put("crown", e.crown);
                    lbArr.put(lo);
                }
                root.put("leaderboard", lbArr);
                JSONArray arr = new JSONArray();
                for (int i = 0; i < msgs.size(); i++) {
                    ChatMsg m = msgs.get(i);
                    JSONObject o = new JSONObject();
                    o.put("id", m.id);
                    o.put("author", formatAuthorWithXp(m, st));
                    o.put("text", m.text);
                    o.put("ts", m.tsMs);
                    arr.put(o);
                }
                root.put("messages", arr);
            }
            NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "application/json; charset=utf-8", root.toString());
            resp.addHeader("Cache-Control", "no-cache, no-store");
            return resp;
        } catch (Throwable t) {
            return jsonError(t.getMessage());
        }
    }

    private static NanoHTTPD.Response buildAtomResponse(
            String videoId, NanoHTTPD.IHTTPSession session, List<ChatMsg> msgs, int startIndex) {
        String host = "127.0.0.1:8080";
        Map<String, String> hdrs = session != null ? session.getHeaders() : null;
        if (hdrs != null && hdrs.get("host") != null && !hdrs.get("host").isEmpty()) {
            host = hdrs.get("host");
        }
        String feedBase = "http://" + host + "/feeds/api/videos/" + videoId;
        String nowIso = formatIsoUtc(System.currentTimeMillis());
        ChatState st = getState(videoId);

        StringBuilder sb = new StringBuilder(4096);
        sb.append("<?xml version='1.0' encoding='UTF-8'?>");
        sb.append("<feed xmlns='http://www.w3.org/2005/Atom' xmlns:yt='http://gdata.youtube.com/schemas/2007' ")
          .append("xmlns:gd='http://schemas.google.com/g/2005' xmlns:openSearch='http://a9.com/-/spec/opensearch/1.1/'>");
        sb.append("<id>").append(xmlEsc(feedBase)).append("/comments</id>");
        sb.append("<updated>").append(nowIso).append("</updated>");
        sb.append("<title type='text'>Live Chat</title>");
        sb.append("<openSearch:totalResults>").append(msgs.size()).append("</openSearch:totalResults>");
        sb.append("<openSearch:startIndex>").append(startIndex).append("</openSearch:startIndex>");
        sb.append("<openSearch:itemsPerPage>").append(Math.max(msgs.size(), 25)).append("</openSearch:itemsPerPage>");

        synchronized (st) {
            for (int i = 0; i < msgs.size(); i++) {
                ChatMsg m = msgs.get(i);
                String iso = formatIsoUtc(m.tsMs);
                String authorStr = formatAuthorWithXp(m, st);
                sb.append("<entry>");
                sb.append("<id>tag:youtube.com,2008:comment:").append(xmlEsc(videoId)).append(":").append(xmlEsc(m.id)).append("</id>");
                sb.append("<published>").append(iso).append("</published>");
                sb.append("<updated>").append(iso).append("</updated>");
                sb.append("<title type='text'>").append(xmlEsc(authorStr)).append("</title>");
                sb.append("<content type='text'>").append(xmlEsc(m.text)).append("</content>");
                sb.append("<author><name>").append(xmlEsc(authorStr)).append("</name>")
                  .append("<uri>http://gdata.youtube.com/feeds/api/users/live</uri></author>");
                sb.append("</entry>");
            }
        }
        sb.append("</feed>");

        NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "application/atom+xml; charset=utf-8", sb.toString());
        resp.addHeader("Cache-Control", "no-cache, no-store");
        return resp;
    }

    private static String extractRestrictReason(JSONObject ap) {
        if (ap == null) return "";
        JSONObject rp = ap.optJSONObject("liveChatRestrictedParticipationRenderer");
        if (rp != null) {
            String msg = readSimpleOrRuns(rp.optJSONObject("message"));
            if (!msg.isEmpty()) return msg;
            JSONObject btn = rp.optJSONObject("button");
            if (btn != null) {
                JSONObject br = btn.optJSONObject("buttonRenderer");
                if (br != null) {
                    String bt = readSimpleOrRuns(br.optJSONObject("text"));
                    if (!bt.isEmpty()) return bt;
                }
            }
        }
        JSONObject msgObj = findObjectKey(ap, "message");
        if (msgObj != null) {
            String msg = readSimpleOrRuns(msgObj);
            if (!msg.isEmpty()) return msg;
        }
        return "";
    }

    private static String findSendMessageParams(Object node) {
        JSONObject ep = findObjectKey(node, "sendLiveChatMessageEndpoint");
        if (ep != null) {
            String p = ep.optString("params", "");
            if (!p.isEmpty()) return p;
        }
        return null;
    }

    private static JSONObject findObjectKey(Object node, String key) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject direct = o.optJSONObject(key);
            if (direct != null) return direct;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                JSONObject res = findObjectKey(o.opt(it.next()), key);
                if (res != null) return res;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject res = findObjectKey(arr.opt(i), key);
                if (res != null) return res;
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

    private static JSONObject webContext(String originalUrl) throws Exception {
        JSONObject cli = new JSONObject();
        cli.put("clientName", "WEB");
        cli.put("clientVersion", cachedClientVer);
        cli.put("hl", HoloCategoriesEndpoint.deviceHl());
        cli.put("gl", HoloCategoriesEndpoint.deviceGl());
        cli.put("originalUrl", originalUrl);
        if (cachedVisitorData != null && !cachedVisitorData.isEmpty()) {
            cli.put("visitorData", cachedVisitorData);
        }
        return new JSONObject().put("client", cli);
    }

    private static String httpGetText(String url, Map<String, String> headers) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("GET");
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        for (Map.Entry<String, String> e : headers.entrySet()) {
            c.setRequestProperty(e.getKey(), e.getValue());
        }
        int rc = c.getResponseCode();
        String s = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (rc < 200 || rc >= 300) throw new IOException("HTTP " + rc + " GET " + url);
        return s;
    }

    private static JSONObject webPost(String endpoint, JSONObject body, String referer, boolean sign) throws Exception {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Content-Type", "application/json");
        h.put("User-Agent", WEB_UA);
        h.put("X-YouTube-Client-Name", "1");
        h.put("X-YouTube-Client-Version", cachedClientVer);
        h.put("Origin", "https://www.youtube.com");
        h.put("Referer", referer);
        if (sign) {
            YouTubeAuth.sign(h, "https://www.youtube.com");
        }
        if (cachedVisitorData != null && !cachedVisitorData.isEmpty()) {
            h.put("X-Goog-Visitor-Id", cachedVisitorData);
        }

        String url = "https://www.youtube.com/youtubei/v1/" + endpoint + "?prettyPrint=false";
        if (cachedApiKey != null && !cachedApiKey.isEmpty()) {
            url += "&key=" + URLEncoder.encode(cachedApiKey, "UTF-8");
        }

        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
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
            String snippet = s == null ? "" : (s.length() > 400 ? s.substring(0, 400) : s);
            throw new IOException("HTTP " + rc + " " + endpoint + " body=" + snippet);
        }
        return new JSONObject(s);
    }

    private static NanoHTTPD.Response jsonError(String msg) {
        return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "application/json; charset=utf-8",
                "{\"live\":false,\"messages\":[],\"error\":\"" + (msg == null ? "" : msg.replace("\"", "'")) + "\"}");
    }

    private static String xmlEsc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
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
