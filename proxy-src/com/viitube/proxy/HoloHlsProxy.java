package com.viitube.proxy;

import android.content.Context;
import android.util.Log;
import fi.iki.elonen.NanoHTTPD;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local HTTP HLS (.m3u8 + MPEG-TS) proxy for live YouTube streams inside YouTube 3.5.5
 * on Android 4.4.4 (NuPlayer / HTTPLiveSource).
 *
 * Fetches upstream HTTPS HLS manifests and .ts segments via Java Conscrypt TLS 1.2 + VPN,
 * filters out hardware-unsupported 1080p60 / separate-audio variants for Exynos 5250,
 * and serves local HTTP playlists + video/mp2t segments.
 */
public final class HoloHlsProxy {
    private static final String TAG = "HoloHlsProxy";
    private static final String IOS_UA =
            "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";
    private static final String VISIONOS_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/26.0 Safari/605.1.15";
    private static final String TV_COBALT_UA =
            "Mozilla/5.0 (DirectFB; Linux x86_64) Cobalt/4.13031-qa (unlike Gecko) Starboard/1";

    private static final String MAC_SAFARI_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)";
    private static volatile String lastDiag = "";
    private static final Pattern RES_PAT = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
    private static final Pattern FPS_PAT = Pattern.compile("FRAME-RATE=([0-9.]+)");
    private static final Pattern BW_PAT = Pattern.compile("BANDWIDTH=(\\d+)");
    private static final Pattern AUDIO_ATTR_PAT = Pattern.compile("AUDIO=\"([^\"]+)\"");
    private static final Pattern GROUP_ID_PAT = Pattern.compile("GROUP-ID=\"([^\"]+)\"");
    private static final Pattern URI_ATTR_PAT = Pattern.compile("URI=\"([^\"]+)\"");

    private static final AtomicLong SEQ = new AtomicLong(1L);

    private static final class UrlPair {
        final String videoUrl;
        final String audioUrl;
        final String key;
        UrlPair(String videoUrl, String audioUrl) {
            this.videoUrl = videoUrl;
            this.audioUrl = audioUrl;
            this.key = audioUrl == null ? videoUrl : (videoUrl + "\n" + audioUrl);
        }
    }

    private static final Map<String, UrlPair> MEDIA_BY_TOKEN = new LinkedHashMap<String, UrlPair>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, UrlPair> eldest) {
            return size() > 64;
        }
    };
    private static final Map<String, String> TOKEN_BY_MEDIA = new LinkedHashMap<String, String>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 64;
        }
    };
    private static final Map<String, UrlPair> URL_BY_TOKEN = new LinkedHashMap<String, UrlPair>(512, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, UrlPair> eldest) {
            return size() > 2048;
        }
    };
    private static final Map<String, String> TOKEN_BY_URL = new LinkedHashMap<String, String>(512, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 2048;
        }
    };

    private static final class CachedHls {
        final String url;
        final long time;
        CachedHls(String url, long time) { this.url = url; this.time = time; }
    }

    private static final Map<String, CachedHls> LIVE_MANIFESTS = new LinkedHashMap<String, CachedHls>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedHls> eldest) {
            return size() > 64;
        }
    };

    private static final Map<String, Long> KNOWN_LIVE_IDS = new LinkedHashMap<String, Long>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > 128;
        }
    };

    public static void markKnownLive(String videoId) {
        if (videoId == null || videoId.isEmpty()) return;
        synchronized (KNOWN_LIVE_IDS) {
            KNOWN_LIVE_IDS.put(videoId, System.currentTimeMillis());
        }
    }

    public static void unmarkLive(String videoId) {
        if (videoId == null || videoId.isEmpty()) return;
        synchronized (KNOWN_LIVE_IDS) {
            KNOWN_LIVE_IDS.remove(videoId);
        }
        synchronized (LIVE_MANIFESTS) {
            LIVE_MANIFESTS.remove(videoId);
        }
        try {
            HoloLiveChat.clearVideo(videoId);
        } catch (Throwable ignored) {}
    }

    public static boolean isKnownLive(String videoId) {
        if (videoId == null || videoId.isEmpty()) return false;
        synchronized (KNOWN_LIVE_IDS) {
            Long t = KNOWN_LIVE_IDS.get(videoId);
            if (t != null && System.currentTimeMillis() - t < 180000L) return true;
        }
        synchronized (LIVE_MANIFESTS) {
            CachedHls hit = LIVE_MANIFESTS.get(videoId);
            return hit != null && System.currentTimeMillis() - hit.time < 120000L;
        }
    }

    /**
     * Returns true ONLY for finished VOD metadata (lengthSeconds > 0 and not live).
     * Prevents PlayerLookup from caching live/upcoming streams for 24h in video_metadata_v1!
     */
    public static boolean isCacheableMetadata(JSONObject meta) {
        if (meta == null) return false;
        JSONObject vd = meta.optJSONObject("videoDetails");
        if (vd == null) return false;
        if (vd.optBoolean("isLive", false)) return false;
        int len = vd.optInt("lengthSeconds", 0);
        if (len <= 0) return false;
        JSONObject mf = meta.optJSONObject("microformat");
        if (mf != null) {
            JSONObject pmr = mf.optJSONObject("playerMicroformatRenderer");
            if (pmr != null) {
                JSONObject lbd = pmr.optJSONObject("liveBroadcastDetails");
                if (lbd != null && lbd.optBoolean("isLiveNow", false)) return false;
            }
        }
        return true;
    }

    /**
     * One-time startup sweep deleting stale lengthSeconds=0 entries from cache/video_metadata_v1
     * so ended streams immediately update to their real VOD durations.
     */
    public static void purgeZeroDurationCache(final Context ctx) {
        if (ctx == null) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File dir = new File(ctx.getCacheDir(), "video_metadata_v1");
                    if (!dir.isDirectory()) return;
                    File[] files = dir.listFiles();
                    if (files == null) return;
                    int removed = 0;
                    byte[] buf = new byte[4096];
                    for (int i = 0; i < files.length; i++) {
                        File f = files[i];
                        if (!f.isFile() || !f.getName().endsWith(".json")) continue;
                        try {
                            FileInputStream fis = new FileInputStream(f);
                            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(f.length(), 16384));
                            int n;
                            while ((n = fis.read(buf)) > 0) out.write(buf, 0, n);
                            fis.close();
                            String s = new String(out.toByteArray(), "UTF-8");
                            if (s.contains("\"lengthSeconds\":\"0\"") || s.contains("\"lengthSeconds\":0")
                                    || s.contains("\"isLive\":true")) {
                                if (f.delete()) removed++;
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (removed > 0) {
                        Log.i(TAG, "Purged " + removed + " stale live/zero-duration files from video_metadata_v1");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "purgeZeroDurationCache error: " + t);
                }
            }
        }, "HoloMetaPurge").start();
    }

    /**
     * Prevents applyPlayerMetadata from overwriting a valid feed VOD duration with "0".
     */
    public static String mergeDuration(String existingDur, String incomingDur) {
        if (incomingDur == null || incomingDur.trim().isEmpty()) {
            return existingDur != null ? existingDur : "";
        }
        int incSec = InnertubeEndpoint.durationSecondsPublic(incomingDur);
        if (incSec > 0) return incomingDur;
        if (existingDur != null && !existingDur.trim().isEmpty()) {
            int exSec = InnertubeEndpoint.durationSecondsPublic(existingDur);
            if (exSec > 0) return existingDur;
        }
        return incomingDur;
    }

    /**
     * Distinguishes truly LIVE cards ("0") from UPCOMING ("-1") and ENDED-without-duration ("-2")
     * inside Innertube feed renderers (videoRenderer / gridVideoRenderer / compactVideoRenderer / lockupViewModel).
     */
    public static String normalizeFeedDuration(JSONObject renderer, String curDur) {
        if (curDur != null && !curDur.trim().isEmpty()) {
            int sec = InnertubeEndpoint.durationSecondsPublic(curDur);
            if (sec > 0) return curDur;
        }
        if (renderer == null) return curDur != null ? curDur : "";

        // 1. Explicit upcomingEventData => scheduled stream, NOT live yet
        if (renderer.has("upcomingEventData")) {
            return "-1";
        }

        boolean sawLive = false;
        boolean sawUpcoming = false;

        // 2. Classic videoRenderer / gridVideoRenderer / compactVideoRenderer thumbnailOverlays
        JSONArray overlays = renderer.optJSONArray("thumbnailOverlays");
        if (overlays != null) {
            for (int i = 0; i < overlays.length(); i++) {
                JSONObject ov = overlays.optJSONObject(i);
                if (ov == null) continue;
                JSONObject tsr = ov.optJSONObject("thumbnailOverlayTimeStatusRenderer");
                if (tsr != null) {
                    String st = tsr.optString("style", "");
                    if ("LIVE".equalsIgnoreCase(st)) sawLive = true;
                    else if ("UPCOMING".equalsIgnoreCase(st)) sawUpcoming = true;
                }
            }
        }

        // 3. Classic badges array (BADGE_STYLE_TYPE_LIVE_NOW)
        JSONArray badges = renderer.optJSONArray("badges");
        if (badges != null) {
            for (int i = 0; i < badges.length(); i++) {
                JSONObject b = badges.optJSONObject(i);
                if (b == null) continue;
                JSONObject mbr = b.optJSONObject("metadataBadgeRenderer");
                if (mbr != null) {
                    String st = mbr.optString("style", "");
                    if ("BADGE_STYLE_TYPE_LIVE_NOW".equals(st)) sawLive = true;
                }
            }
        }

        // 4. Modern lockupViewModel thumbnail badges
        JSONObject ci = renderer.optJSONObject("contentImage");
        if (ci != null) {
            JSONObject tvm = ci.optJSONObject("thumbnailViewModel");
            if (tvm != null) {
                JSONArray lov = tvm.optJSONArray("overlays");
                if (lov != null) {
                    for (int i = 0; i < lov.length(); i++) {
                        JSONObject ov = lov.optJSONObject(i);
                        if (ov == null) continue;
                        JSONObject bvm = ov.optJSONObject("thumbnailOverlayBadgeViewModel");
                        if (bvm != null) {
                            JSONArray tb = bvm.optJSONArray("thumbnailBadges");
                            if (tb != null) {
                                for (int j = 0; j < tb.length(); j++) {
                                    JSONObject item = tb.optJSONObject(j);
                                    JSONObject badge = item != null ? item.optJSONObject("thumbnailBadgeViewModel") : null;
                                    if (badge != null) {
                                        String bs = badge.optString("badgeStyle", "");
                                        String bt = badge.optString("text", "").toUpperCase(Locale.US);
                                        if (bs.contains("LIVE")) sawLive = true;
                                        else if (bt.contains("UPCOMING") || bt.contains("PREMIERE")
                                                || bt.contains("\u0421\u041A\u041E\u0420\u041E")
                                                || bt.contains("\u041F\u0420\u0415\u041C\u042C\u0415\u0420")) {
                                            sawUpcoming = true;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (sawLive) return "0";
        if (sawUpcoming) return "-1";

        if (curDur != null) {
            String u = curDur.trim().toUpperCase(Locale.US);
            if (u.equals("LIVE") || u.equals("\u042D\u0424\u0418\u0420") || u.equals("\u0412 \u042D\u0424\u0418\u0420\u0415")) {
                return "0";
            }
            if (u.contains("UPCOMING") || u.contains("PREMIERE")
                    || u.contains("\u0421\u041A\u041E\u0420\u041E")
                    || u.contains("\u041F\u0420\u0415\u041C\u042C\u0415\u0420")) {
                return "-1";
            }
        }

        // If publishedTimeText exists ("Streamed X ago" / "2 days ago") and no LIVE badge -> ended stream!
        if (renderer.has("publishedTimeText")) {
            return "-2";
        }
        return curDur != null ? curDur : "";
    }

    public static String normalizeLockupDuration(String curDur, String published) {
        if (curDur != null && !curDur.trim().isEmpty()) {
            int sec = InnertubeEndpoint.durationSecondsPublic(curDur);
            if (sec > 0) return curDur;
            String u = curDur.trim().toUpperCase(Locale.US);
            if (u.equals("LIVE") || u.equals("\u042D\u0424\u0418\u0420") || u.equals("\u0412 \u042D\u0424\u0418\u0420\u0415")) {
                return "0";
            }
            if (u.contains("UPCOMING") || u.contains("PREMIERE")
                    || u.contains("\u0421\u041A\u041E\u0420\u041E")
                    || u.contains("\u041F\u0420\u0415\u041C\u042C\u0415\u0420")) {
                return "-1";
            }
        }
        if (published != null && !published.trim().isEmpty()) {
            return "-2";
        }
        return curDur != null ? curDur : "";
    }

    private HoloHlsProxy() {}

    /**
     * Checks if a YouTube player JSON response represents a CURRENTLY LIVE stream
     * (strictly rejecting ended VODs, offline/upcoming streams, and unplayable archives,
     * while respecting authoritative isLiveNow/isLive even when PlayerLookup's non-HLS client
     * reports UNPLAYABLE for a live broadcast).
     */
    public static boolean isLivePlayer(JSONObject player) {
        if (player == null) return false;
        JSONObject ps = player.optJSONObject("playabilityStatus");
        String status = ps != null ? ps.optString("status", "") : "";

        // 1. Authoritative microformat liveBroadcastDetails
        JSONObject mf = player.optJSONObject("microformat");
        JSONObject lbd = null;
        if (mf != null) {
            JSONObject pmr = mf.optJSONObject("playerMicroformatRenderer");
            if (pmr != null) {
                lbd = pmr.optJSONObject("liveBroadcastDetails");
                if (lbd != null) {
                    if (lbd.optBoolean("isLiveNow", false)) return true;
                    String endTs = lbd.optString("endTimestamp", "");
                    if (!endTs.isEmpty()) return false;
                }
            }
        }

        // 2. Explicit scheduled/offline live stream
        if ("LIVE_STREAM_OFFLINE".equals(status)) {
            return false;
        }

        // 3. Authoritative videoDetails flags
        JSONObject vd = player.optJSONObject("videoDetails");
        if (vd != null) {
            if (vd.optBoolean("isLive", false)) return true;
            int len = vd.optInt("lengthSeconds", -1);
            if (len > 0) return false;
            if (vd.optBoolean("isLiveContent", false) && len == 0 && "OK".equals(status)) {
                if (lbd != null && !lbd.optBoolean("isLiveNow", false)
                        && !lbd.optString("startTimestamp", "").isEmpty()) {
                    return false;
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Used by InnertubeEndpoint when building feed card <media:content url='...'> XML:
     * returns /proxy/icon/hls_<id>.m3u8 ONLY for truly live streams (durationSec == 0).
     * Negative durationSec (-1 upcoming, -2 ended-offline) and VOD (>0) use /video/<id>.
     */
    public static String mediaPathForFeed(String videoId, int durationSec) {
        if (videoId == null || videoId.isEmpty()) return "/video/";
        if (durationSec == 0) {
            markKnownLive(videoId);
            return "/proxy/icon/hls_" + videoId + ".m3u8";
        }
        unmarkLive(videoId);
        return "/video/" + videoId;
    }

    /**
     * Called from VideoInfoEndpoint after videoEntry() XML is built:
     * - If player is truly LIVE: rewrites /video/<id> -> /proxy/icon/hls_<id>.m3u8.
     * - If player is NOT live (ended VOD, upcoming, or unplayable): unmarks live,
     *   restores /video/<id>, and replaces duration=0 with -1 (upcoming) or -2 (ended).
     */
    public static String patchLiveEntryXml(String xml, String videoId, JSONObject player) {
        if (xml == null || videoId == null) return xml;
        if (isLivePlayer(player)) {
            markKnownLive(videoId);
            JSONObject sd = player.optJSONObject("streamingData");
            if (sd != null) {
                String hls = sd.optString("hlsManifestUrl", "");
                if (!hls.isEmpty()) remember(videoId, hls);
            }
            String from = "/video/" + videoId;
            String to = "/proxy/icon/hls_" + videoId + ".m3u8";
            if (xml.contains(from)) {
                Log.i(TAG, "Rewrote live stream entry XML for " + videoId + " -> " + to);
                return xml.replace(from, to);
            }
            return xml;
        }
        // Stream is NOT live (ended VOD / upcoming / unplayable)
        unmarkLive(videoId);
        String hlsPath = "/proxy/icon/hls_" + videoId + ".m3u8";
        String vodPath = "/video/" + videoId;
        if (xml.contains(hlsPath)) {
            xml = xml.replace(hlsPath, vodPath);
        }
        if (xml.contains("duration='0'") || xml.contains("<yt:duration seconds='0'/>")) {
            String status = "";
            if (player != null) {
                JSONObject ps = player.optJSONObject("playabilityStatus");
                if (ps != null) status = ps.optString("status", "");
            }
            String sentinel = "LIVE_STREAM_OFFLINE".equals(status) ? "-1" : "-2";
            xml = xml.replace("duration='0'", "duration='" + sentinel + "'")
                     .replace("<yt:duration seconds='0'/>", "<yt:duration seconds='" + sentinel + "'/>");
            Log.i(TAG, "Unmarked non-live stream " + videoId + " (status=" + status + ", sentinel=" + sentinel + ")");
        }
        return xml;
    }

    public static void remember(String videoId, String hlsUrl) {
        if (videoId == null || videoId.isEmpty() || hlsUrl == null || hlsUrl.isEmpty()) return;
        markKnownLive(videoId);
        synchronized (LIVE_MANIFESTS) {
            LIVE_MANIFESTS.put(videoId, new CachedHls(hlsUrl, System.currentTimeMillis()));
        }
    }

    /**
     * Fallback called from VideoRedirectEndpoint when no VOD MP4/mux format was found for /video/<id>.
     */
    public static NanoHTTPD.Response tryLiveRedirect(
            NanoHTTPD.IHTTPSession session, String videoId, Config cfg) {
        if (videoId == null || videoId.isEmpty()) return null;
        String hls = resolveHlsManifestUrl(videoId, cfg);
        if (hls == null || hls.isEmpty()) return null;
        String base = baseUrl(session);
        String target = base + "/proxy/icon/hls_" + videoId + ".m3u8";
        Log.i(TAG, "Redirecting live /video/" + videoId + " -> " + target);
        NanoHTTPD.Response r = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.FOUND, "text/plain", "");
        r.addHeader("Location", target);
        r.addHeader("Cache-Control", "no-cache, no-store");
        return r;
    }

    /**
     * Handles /proxy/icon/hls_<videoId>.m3u8, /proxy/icon/hls_media_<tok>.m3u8,
     * and /proxy/icon/hls_seg_<tok>.ts.
     */
    public static NanoHTTPD.Response handle(NanoHTTPD.IHTTPSession session, Config cfg) {
        String uri = session.getUri();
        if (uri == null) return notFound("bad hls uri");
        int slash = uri.lastIndexOf('/');
        String name = slash >= 0 ? uri.substring(slash + 1) : uri;
        String base = baseUrl(session);

        try {
            if (name.startsWith("hls_seg_") && name.endsWith(".ts")) {
                String tok = name.substring("hls_seg_".length(), name.length() - 3);
                UrlPair target = lookupToken(tok);
                if (target == null) return notFound("expired hls segment");
                return target.audioUrl != null
                        ? streamMuxedSegment(session, target.videoUrl, target.audioUrl)
                        : streamSegment(session, target.videoUrl);
            }
            if (name.startsWith("hls_media_") && name.endsWith(".m3u8")) {
                String tok = name.substring("hls_media_".length(), name.length() - 5);
                UrlPair target = lookupMediaToken(tok);
                if (target == null) return notFound("expired hls media playlist");
                return serveMediaPlaylist(target, base);
            }
            if (name.startsWith("hls_") && name.endsWith(".m3u8")) {
                String videoId = name.substring("hls_".length(), name.length() - 5);
                return serveMasterPlaylist(videoId, base, cfg);
            }
        } catch (Throwable t) {
            Log.w(TAG, "HLS proxy error for " + uri + ": " + t);
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "text/plain", "hls error: " + t.getMessage());
        }
        return notFound("unknown hls path");
    }

    private static NanoHTTPD.Response serveMasterPlaylist(String videoId, String base, Config cfg) throws Exception {
        String hlsUrl = resolveHlsManifestUrl(videoId, cfg);
        if ("__VOD__".equals(hlsUrl)) {
            unmarkLive(videoId);
            String target = base + "/video/" + videoId;
            Log.i(TAG, "Stream " + videoId + " ended -> VOD, redirecting HLS -> " + target);
            NanoHTTPD.Response r = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.FOUND, "text/plain", "");
            r.addHeader("Location", target);
            r.addHeader("Cache-Control", "no-cache, no-store");
            return r;
        }
        if (hlsUrl == null || hlsUrl.isEmpty()) {
            unmarkLive(videoId);
            return notFound("no live hls manifest for " + videoId + " | " + lastDiag);
        }
        markKnownLive(videoId);
        String text = httpGetText(hlsUrl);
        if (text == null || !text.contains("#EXTM3U")) {
            return notFound("invalid master m3u8");
        }

        // If upstream is already a media playlist (no EXT-X-STREAM-INF), rewrite directly
        if (!text.contains("#EXT-X-STREAM-INF")) {
            return buildRewrittenMediaResponse(text, hlsUrl, base);
        }

        int maxHeight = 1080;
        if (cfg != null) {
            String mode = cfg.getString("playback_mode", "mux1080");
            if ("mux720".equals(mode)) maxHeight = 720;
            else if ("360p".equals(mode)) maxHeight = 360;
        }

        String[] lines = text.split("\\r?\\n");
        List<AudioMedia> audioTracks = new ArrayList<AudioMedia>();
        List<Variant> variants = new ArrayList<Variant>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO")) {
                AudioMedia am = parseAudioMedia(line, hlsUrl);
                if (am != null && am.uri != null && !am.uri.isEmpty()) {
                    audioTracks.add(am);
                }
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                String nextUrl = null;
                for (int j = i + 1; j < lines.length; j++) {
                    String cand = lines[j].trim();
                    if (cand.isEmpty()) continue;
                    if (!cand.startsWith("#")) {
                        nextUrl = resolveRelative(hlsUrl, cand);
                        i = j;
                    }
                    break;
                }
                if (nextUrl != null) {
                    variants.add(parseVariant(line, nextUrl));
                }
            }
        }

        if (variants.isEmpty()) {
            return notFound("no variants in live m3u8");
        }

        // Pick best variant compatible with Exynos 5250 Level 4.0 (<=1080p30 or <=720p60)
        Variant best = pickBestVariant(variants, maxHeight);
        if (best == null) best = variants.get(0);

        AudioMedia matchedAudio = null;
        if (best.hasSeparateAudio && !audioTracks.isEmpty()) {
            matchedAudio = pickAudioForGroup(audioTracks, best.audioGroupId);
        }

        Log.i(TAG, "Live HLS " + videoId + ": selected " + best.width + "x" + best.height
                + "@" + best.fps + " bw=" + best.bandwidth + " muxed=" + (!best.hasSeparateAudio)
                + " audioGroup=" + best.audioGroupId + " matchedAudio=" + (matchedAudio != null)
                + " (variants=" + variants.size() + ", audioTracks=" + audioTracks.size() + ")");

        // Always serve a single muxed-style master variant (no EXT-X-MEDIA separate-audio tag)
        // because Android 4.4.4 KitKat NuPlayer stalls video when using separate ID3+ADTS audio playlists.
        // Instead, HoloTsMuxer muxes each paired video TS + audio ADTS segment into one valid muxed TS!
        String audioMediaUrl = matchedAudio != null ? matchedAudio.uri : null;
        String tok = registerMediaToken(new UrlPair(best.url, audioMediaUrl));
        String mediaProxyUrl = base + "/proxy/icon/hls_media_" + tok + ".m3u8";
        StringBuilder out = new StringBuilder();
        out.append("#EXTM3U\n");
        out.append("#EXT-X-VERSION:3\n");
        out.append(stripSeparateAudio(best.infLine)).append("\n");
        out.append(mediaProxyUrl).append("\n");

        NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "application/vnd.apple.mpegurl", out.toString());
        resp.addHeader("Cache-Control", "no-cache, no-store");
        return resp;
    }

    private static final class ParsedMedia {
        int targetDuration = 5;
        long mediaSeq = 0L;
        boolean hasEndList = false;
        final List<String> segExtinf = new ArrayList<String>();
        final List<String> segUrls = new ArrayList<String>();
    }

    private static ParsedMedia parseMediaPlaylist(String text, String upstreamUrl) {
        ParsedMedia pm = new ParsedMedia();
        String[] lines = text.split("\\r?\\n");
        String pendingExtinf = "#EXTINF:5.0,";
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                try { pm.targetDuration = Integer.parseInt(line.substring("#EXT-X-TARGETDURATION:".length()).trim()); }
                catch (Exception ignored) {}
            } else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try { pm.mediaSeq = Long.parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim()); }
                catch (Exception ignored) {}
            } else if (line.startsWith("#EXT-X-ENDLIST")) {
                pm.hasEndList = true;
            } else if (line.startsWith("#EXTINF:")) {
                pendingExtinf = line;
            } else if (line.startsWith("#")) {
                continue;
            } else {
                pm.segExtinf.add(pendingExtinf);
                pm.segUrls.add(resolveRelative(upstreamUrl, line));
                pendingExtinf = "#EXTINF:" + pm.targetDuration + ".0,";
            }
        }
        return pm;
    }

    private static NanoHTTPD.Response serveMediaPlaylist(final UrlPair pair, String base) throws Exception {
        if (pair.audioUrl == null) {
            String text = httpGetText(pair.videoUrl);
            if (text == null || !text.contains("#EXTM3U")) {
                return notFound("bad media playlist");
            }
            return buildRewrittenMediaResponse(text, pair.videoUrl, base);
        }

        // Fetch video and audio media playlists in parallel
        final String[] audioHolder = new String[1];
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try { audioHolder[0] = httpGetText(pair.audioUrl); }
                catch (Throwable e) { Log.w(TAG, "Audio media playlist fetch failed: " + e); }
            }
        });
        t.start();
        String videoText = httpGetText(pair.videoUrl);
        try { t.join(15000); } catch (InterruptedException ignored) {}

        if (videoText == null || !videoText.contains("#EXTM3U")) {
            return notFound("bad video media playlist");
        }
        String audioText = audioHolder[0];
        if (audioText == null || !audioText.contains("#EXTM3U")) {
            return buildRewrittenMediaResponse(videoText, pair.videoUrl, base);
        }

        ParsedMedia vm = parseMediaPlaylist(videoText, pair.videoUrl);
        ParsedMedia am = parseMediaPlaylist(audioText, pair.audioUrl);

        Map<Long, String> audioBySeq = new HashMap<Long, String>();
        int aTotal = am.segUrls.size();
        for (int i = Math.max(0, aTotal - 32); i < aTotal; i++) {
            audioBySeq.put(am.mediaSeq + i, am.segUrls.get(i));
        }

        int vTotal = vm.segUrls.size();
        int startIdx = (!vm.hasEndList && vTotal > 12) ? (vTotal - 12) : 0;

        // Build contiguous matched live-edge window
        List<String> outExtinf = new ArrayList<String>();
        List<UrlPair> outPairs = new ArrayList<UrlPair>();
        long firstSeq = -1L;

        for (int i = startIdx; i < vTotal; i++) {
            long seq = vm.mediaSeq + i;
            String aSeg = audioBySeq.get(seq);
            if (aSeg == null) {
                // If video published the newest tail segment 50ms before audio, stop cleanly at the last matched pair
                if (!outPairs.isEmpty()) break;
                continue;
            }
            if (firstSeq < 0) firstSeq = seq;
            outExtinf.add(vm.segExtinf.get(i));
            outPairs.add(new UrlPair(vm.segUrls.get(i), aSeg));
        }

        // Fallback if sequence numbers ever differed between video & audio playlists: pair by tail offset
        if (outPairs.isEmpty() && vTotal > 0 && aTotal > 0) {
            int keep = Math.min(10, Math.min(vTotal, aTotal));
            firstSeq = vm.mediaSeq + (vTotal - keep);
            for (int k = 0; k < keep; k++) {
                int vi = vTotal - keep + k;
                int ai = aTotal - keep + k;
                outExtinf.add(vm.segExtinf.get(vi));
                outPairs.add(new UrlPair(vm.segUrls.get(vi), am.segUrls.get(ai)));
            }
        }

        StringBuilder out = new StringBuilder(1024);
        out.append("#EXTM3U\n");
        out.append("#EXT-X-VERSION:3\n");
        out.append("#EXT-X-TARGETDURATION:").append(vm.targetDuration).append("\n");
        out.append("#EXT-X-MEDIA-SEQUENCE:").append(firstSeq >= 0 ? firstSeq : vm.mediaSeq).append("\n");
        for (int i = 0; i < outPairs.size(); i++) {
            String tok = registerToken(outPairs.get(i));
            out.append(outExtinf.get(i)).append("\n");
            out.append(base).append("/proxy/icon/hls_seg_").append(tok).append(".ts\n");
        }
        if (vm.hasEndList) {
            out.append("#EXT-X-ENDLIST\n");
        }

        NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "application/vnd.apple.mpegurl", out.toString());
        resp.addHeader("Cache-Control", "no-cache, no-store");
        return resp;
    }

    private static NanoHTTPD.Response buildRewrittenMediaResponse(String text, String upstreamUrl, String base) {
        ParsedMedia pm = parseMediaPlaylist(text, upstreamUrl);
        int total = pm.segUrls.size();
        int keep = (!pm.hasEndList && total > 12) ? 12 : total;
        int startIdx = total - keep;
        long adjustedSeq = pm.mediaSeq + startIdx;

        StringBuilder out = new StringBuilder(1024);
        out.append("#EXTM3U\n");
        out.append("#EXT-X-VERSION:3\n");
        out.append("#EXT-X-TARGETDURATION:").append(pm.targetDuration).append("\n");
        out.append("#EXT-X-MEDIA-SEQUENCE:").append(adjustedSeq).append("\n");
        for (int i = startIdx; i < total; i++) {
            String tok = registerToken(new UrlPair(pm.segUrls.get(i), null));
            out.append(pm.segExtinf.get(i)).append("\n");
            out.append(base).append("/proxy/icon/hls_seg_").append(tok).append(".ts\n");
        }
        if (pm.hasEndList) {
            out.append("#EXT-X-ENDLIST\n");
        }

        NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "application/vnd.apple.mpegurl", out.toString());
        resp.addHeader("Cache-Control", "no-cache, no-store");
        return resp;
    }

    private static NanoHTTPD.Response streamMuxedSegment(
            NanoHTTPD.IHTTPSession session, String videoUrl, final String audioUrl) {
        try {
            if (session.getMethod() == NanoHTTPD.Method.HEAD) {
                return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "video/mp2t", "");
            }
            final byte[][] audioHolder = new byte[1][];
            Thread at = new Thread(new Runnable() {
                @Override
                public void run() {
                    try { audioHolder[0] = httpGetBytes(audioUrl); }
                    catch (Throwable e) { Log.w(TAG, "Audio seg download failed: " + e); }
                }
            });
            at.start();
            byte[] videoBytes = httpGetBytes(videoUrl);
            try { at.join(10000); } catch (InterruptedException ignored) {}

            if (videoBytes == null || videoBytes.length == 0) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "text/plain", "video seg empty");
            }
            byte[] muxed = (audioHolder[0] != null && audioHolder[0].length > 0)
                    ? HoloTsMuxer.mux(videoBytes, audioHolder[0])
                    : videoBytes;

            NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK,
                    "video/mp2t",
                    new ByteArrayInputStream(muxed),
                    muxed.length);
            resp.addHeader("Cache-Control", "no-cache");
            return resp;
        } catch (Throwable t) {
            Log.w(TAG, "streamMuxedSegment failed: " + t);
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "text/plain", "mux seg err");
        }
    }

    private static byte[] httpGetBytes(String targetUrl) throws IOException {
        HttpURLConnection conn = null;
        try {
            String cur = targetUrl;
            int code = -1;
            for (int hop = 0; hop < 4; hop++) {
                conn = (HttpURLConnection) new URL(cur).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(7000);
                conn.setReadTimeout(10000);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", IOS_UA);
                conn.setRequestProperty("Accept-Encoding", "identity");
                code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (loc == null || loc.isEmpty()) break;
                    cur = resolveRelative(cur, loc);
                    continue;
                }
                break;
            }
            if (conn == null || code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + " GET " + cur);
            }
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(262144);
            byte[] buf = new byte[16384];
            int n;
            try {
                while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                try { is.close(); } catch (Throwable ignored) {}
            }
            return out.toByteArray();
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static NanoHTTPD.Response streamSegment(NanoHTTPD.IHTTPSession session, String targetUrl) {
        HttpURLConnection conn = null;
        try {
            boolean isHead = session.getMethod() == NanoHTTPD.Method.HEAD;
            String cur = targetUrl;
            int code = -1;
            for (int hop = 0; hop < 4; hop++) {
                conn = (HttpURLConnection) new URL(cur).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(7000);
                conn.setReadTimeout(10000);
                conn.setRequestMethod(isHead ? "HEAD" : "GET");
                conn.setRequestProperty("User-Agent", IOS_UA);
                conn.setRequestProperty("Accept-Encoding", "identity");
                code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (loc == null || loc.isEmpty()) break;
                    cur = resolveRelative(cur, loc);
                    continue;
                }
                break;
            }
            if (conn == null || code < 200 || code >= 300) {
                if (conn != null) conn.disconnect();
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "text/plain", "seg HTTP " + code);
            }
            long cl = -1L;
            String clh = conn.getHeaderField("Content-Length");
            if (clh != null) {
                try { cl = Long.parseLong(clh.trim()); } catch (NumberFormatException ignored) {}
            }
            if (isHead) {
                conn.disconnect();
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.OK, "video/mp2t", "");
            }
            InputStream in = new ClosingInputStream(conn.getInputStream(), conn);
            NanoHTTPD.Response resp = (cl >= 0)
                    ? NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "video/mp2t", in, cl)
                    : NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, "video/mp2t", in);
            resp.addHeader("Cache-Control", "no-cache");
            return resp;
        } catch (Throwable t) {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
            Log.w(TAG, "streamSegment failed: " + t);
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "text/plain", "seg err");
        }
    }

    private static final class AudioMedia {
        String groupId;
        String uri;
        boolean isDefault;
        boolean autoSelect;
    }

    private static AudioMedia parseAudioMedia(String line, String baseUrl) {
        AudioMedia am = new AudioMedia();
        Matcher gm = GROUP_ID_PAT.matcher(line);
        if (gm.find()) am.groupId = gm.group(1);
        Matcher um = URI_ATTR_PAT.matcher(line);
        if (um.find()) am.uri = resolveRelative(baseUrl, um.group(1));
        am.isDefault = line.contains("DEFAULT=YES");
        am.autoSelect = line.contains("AUTOSELECT=YES");
        return am;
    }

    private static AudioMedia pickAudioForGroup(List<AudioMedia> tracks, String groupId) {
        AudioMedia best = null;
        int bestScore = -1;
        for (int i = 0; i < tracks.size(); i++) {
            AudioMedia am = tracks.get(i);
            int score = 0;
            if (groupId != null && groupId.equals(am.groupId)) score += 100;
            if (am.isDefault) score += 20;
            if (am.autoSelect) score += 10;
            if (score > bestScore) {
                bestScore = score;
                best = am;
            }
        }
        return best;
    }

    private static final class Variant {
        String infLine;
        String url;
        int width;
        int height;
        double fps;
        long bandwidth;
        boolean hasSeparateAudio;
        String audioGroupId;
        boolean isAvc;
    }

    private static Variant parseVariant(String inf, String url) {
        Variant v = new Variant();
        v.infLine = inf;
        v.url = url;
        Matcher m = RES_PAT.matcher(inf);
        if (m.find()) {
            v.width = Integer.parseInt(m.group(1));
            v.height = Integer.parseInt(m.group(2));
        }
        m = FPS_PAT.matcher(inf);
        if (m.find()) {
            try { v.fps = Double.parseDouble(m.group(1)); } catch (Exception ignored) { v.fps = 30.0; }
        } else {
            v.fps = url.contains("/itag/301/") || url.contains("/itag/300/") ? 60.0 : 30.0;
        }
        m = BW_PAT.matcher(inf);
        if (m.find()) {
            try { v.bandwidth = Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }
        Matcher am = AUDIO_ATTR_PAT.matcher(inf);
        if (am.find()) {
            v.hasSeparateAudio = true;
            v.audioGroupId = am.group(1);
        }
        String low = inf.toLowerCase(Locale.US);
        v.isAvc = !low.contains("codecs=") || low.contains("avc1");
        return v;
    }

    private static Variant pickBestVariant(List<Variant> list, int maxHeight) {
        boolean anyMuxed = false;
        for (int i = 0; i < list.size(); i++) {
            if (!list.get(i).hasSeparateAudio) { anyMuxed = true; break; }
        }
        Variant best = null;
        long bestScore = Long.MIN_VALUE;
        for (int i = 0; i < list.size(); i++) {
            Variant v = list.get(i);
            if (anyMuxed && v.hasSeparateAudio) continue;
            if (!v.isAvc) continue;
            int h = v.height > 0 ? v.height : 360;
            if (h > maxHeight) continue;
            // Exynos 5250 Level 4.0 ceiling: skip 1080p60 (itag 301)
            if (h > 720 && v.fps > 35.0) continue;
            long score = (long) h * 10000L + (v.fps > 35.0 ? 5000L : 0L) + (v.bandwidth / 10000L);
            if (score > bestScore) {
                bestScore = score;
                best = v;
            }
        }
        return best;
    }

    private static String stripSeparateAudio(String inf) {
        return inf.replaceAll(",AUDIO=\"[^\"]+\"", "").replaceAll("AUDIO=\"[^\"]+\",?", "");
    }

    public static String resolveHlsManifestUrl(String videoId, Config cfg) {
        long now = System.currentTimeMillis();
        synchronized (LIVE_MANIFESTS) {
            CachedHls hit = LIVE_MANIFESTS.get(videoId);
            if (hit != null && now - hit.time < 120000L) {
                return hit.url;
            }
        }
        String vd = HoloPoTokenV8.fetchFreshVisitorData();
        String sts = "";
        try { sts = PlayerLookup.signatureTimestamp(cfg); } catch (Throwable ignored) {}
        StringBuilder diag = new StringBuilder();
        String[] modes = {
            "VISIONOS",
            "IOS",
            "TV_DOWNGRADED",
            "TV_DOWNGRADED_AUTH",
            "WEB_SAFARI_AUTH"
        };
        for (int i = 0; i < modes.length; i++) {
            String hls = fetchHlsFromClient(videoId, modes[i], vd, sts, diag);
            if ("__VOD__".equals(hls)) {
                unmarkLive(videoId);
                lastDiag = diag.toString();
                Log.i(TAG, "Detected ended VOD via " + modes[i] + " for " + videoId);
                return "__VOD__";
            }
            if (!hls.isEmpty()) {
                remember(videoId, hls);
                lastDiag = diag.toString();
                Log.i(TAG, "Resolved live hlsManifestUrl via " + modes[i] + " for " + videoId);
                return hls;
            }
        }
        lastDiag = diag.toString();
        return "";
    }

    private static String fetchHlsFromClient(
            String videoId, String mode, String vd, String sts, StringBuilder diag) {
        try {
            boolean signedIn = mode.endsWith("_AUTH");
            if (signedIn && !YouTubeAuth.signedIn()) return "";

            JSONObject cli = new JSONObject();
            String ua;
            String cId;
            String cVer;
            String referer = "https://www.youtube.com/watch?v=" + videoId;
            if ("IOS".equals(mode)) {
                cVer = "21.26.4";
                cId = "5";
                ua = IOS_UA;
                cli.put("clientName", "IOS");
                cli.put("clientVersion", cVer);
                cli.put("deviceMake", "Apple");
                cli.put("deviceModel", "iPhone16,2");
                cli.put("osName", "iPhone");
                cli.put("osVersion", "18.3.2.22D82");
                cli.put("userAgent", ua);
            } else if ("VISIONOS".equals(mode)) {
                cVer = "1.02";
                cId = "101";
                ua = VISIONOS_UA;
                cli.put("clientName", "VISIONOS");
                cli.put("clientVersion", cVer);
                cli.put("deviceMake", "Apple");
                cli.put("deviceModel", "RealityDevice17,1");
                cli.put("osName", "visionOS");
                cli.put("osVersion", "26.5.23O471");
                cli.put("userAgent", ua);
            } else if (mode.startsWith("WEB_SAFARI")) {
                cVer = "2.20260907.06.00";
                cId = "1";
                ua = MAC_SAFARI_UA;
                cli.put("clientName", "WEB");
                cli.put("clientVersion", cVer);
                cli.put("clientScreen", "WATCH");
                cli.put("browserName", "Safari");
                cli.put("browserVersion", "15.5");
                cli.put("userAgent", ua);
            } else {
                cVer = "5.20260901";
                cId = "7";
                ua = TV_COBALT_UA;
                referer = "https://www.youtube.com/tv";
                cli.put("clientName", "TVHTML5");
                cli.put("clientVersion", cVer);
                cli.put("clientScreen", "WATCH");
                cli.put("userAgent", ua);
            }
            cli.put("hl", HoloCategoriesEndpoint.deviceHl());
            cli.put("gl", HoloCategoriesEndpoint.deviceGl());
            if (vd != null && !vd.isEmpty()) cli.put("visitorData", vd);

            JSONObject body = new JSONObject();
            body.put("context", new JSONObject().put("client", cli));
            body.put("videoId", videoId);
            body.put("contentCheckOk", true);
            body.put("racyCheckOk", true);
            if (sts != null && !sts.isEmpty() && (mode.startsWith("TV_") || mode.startsWith("WEB_"))) {
                JSONObject cpc = new JSONObject();
                cpc.put("html5Preference", "HTML5_PREF_WANTS");
                try { cpc.put("signatureTimestamp", Integer.parseInt(sts)); }
                catch (Exception e) { cpc.put("signatureTimestamp", sts); }
                body.put("playbackContext", new JSONObject().put("contentPlaybackContext", cpc));
            }

            Map<String, String> h = new HashMap<String, String>();
            h.put("Content-Type", "application/json");
            h.put("User-Agent", ua);
            h.put("X-YouTube-Client-Name", cId);
            h.put("X-YouTube-Client-Version", cVer);
            if (vd != null && !vd.isEmpty()) h.put("X-Goog-Visitor-Id", vd);
            h.put("Origin", "https://www.youtube.com");
            h.put("Referer", referer);
            if (signedIn) {
                YouTubeAuth.sign(h, "https://www.youtube.com");
            }

            String raw = httpPost("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", body.toString(), h);
            JSONObject resp = new JSONObject(raw);
            JSONObject ps = resp.optJSONObject("playabilityStatus");
            JSONObject sd = resp.optJSONObject("streamingData");
            JSONObject vdObj = resp.optJSONObject("videoDetails");
            String status = ps != null ? ps.optString("status", "") : "null";
            String hls = sd != null ? sd.optString("hlsManifestUrl", "") : "";
            String dash = sd != null ? sd.optString("dashManifestUrl", "") : "";
            boolean liveNow = isLivePlayer(resp);
            int lenSec = vdObj != null ? vdObj.optInt("lengthSeconds", 0) : 0;
            diag.append(mode).append("=").append(status)
                .append("(live=").append(liveNow)
                .append(",len=").append(lenSec)
                .append(",hls=").append(!hls.isEmpty())
                .append(",dash=").append(!dash.isEmpty())
                .append("); ");
            if ("OK".equals(status) && !liveNow && lenSec > 0) {
                return "__VOD__";
            }
            if (liveNow && !hls.isEmpty()) return hls;
        } catch (Throwable t) {
            diag.append(mode).append("=ERR(").append(t.getMessage()).append("); ");
            Log.w(TAG, "fetchHlsFromClient(" + mode + ") failed for " + videoId + ": " + t);
        }
        return "";
    }

    private static String registerMediaToken(UrlPair pair) {
        synchronized (MEDIA_BY_TOKEN) {
            String existing = TOKEN_BY_MEDIA.get(pair.key);
            if (existing != null) return existing;
            String tok = Long.toString(SEQ.getAndIncrement(), 36);
            MEDIA_BY_TOKEN.put(tok, pair);
            TOKEN_BY_MEDIA.put(pair.key, tok);
            return tok;
        }
    }

    private static UrlPair lookupMediaToken(String tok) {
        synchronized (MEDIA_BY_TOKEN) {
            return MEDIA_BY_TOKEN.get(tok);
        }
    }

    private static String registerToken(UrlPair pair) {
        synchronized (URL_BY_TOKEN) {
            String existing = TOKEN_BY_URL.get(pair.key);
            if (existing != null) return existing;
            String tok = Long.toString(SEQ.getAndIncrement(), 36);
            URL_BY_TOKEN.put(tok, pair);
            TOKEN_BY_URL.put(pair.key, tok);
            return tok;
        }
    }

    private static UrlPair lookupToken(String tok) {
        synchronized (URL_BY_TOKEN) {
            return URL_BY_TOKEN.get(tok);
        }
    }

    private static String baseUrl(NanoHTTPD.IHTTPSession session) {
        Map<String, String> headers = session != null ? session.getHeaders() : null;
        String host = headers != null ? headers.get("host") : null;
        if (host == null || host.isEmpty()) host = "127.0.0.1:8080";
        return "http://" + host;
    }

    private static String resolveRelative(String base, String rel) {
        try {
            return new URL(new URL(base), rel).toString();
        } catch (Exception e) {
            return rel;
        }
    }

    private static NanoHTTPD.Response notFound(String msg) {
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", msg);
    }

    private static String httpGetText(String u) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", IOS_UA);
        int rc = c.getResponseCode();
        String s = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (rc < 200 || rc >= 300) throw new IOException("HTTP " + rc + " GET " + u);
        return s;
    }

    private static String httpPost(String url, String body, Map<String, String> headers) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        for (Map.Entry<String, String> e : headers.entrySet()) {
            c.setRequestProperty(e.getKey(), e.getValue());
        }
        byte[] data = body.getBytes("UTF-8");
        c.setFixedLengthStreamingMode(data.length);
        OutputStream os = c.getOutputStream();
        try { os.write(data); } finally { os.close(); }
        int rc = c.getResponseCode();
        String s = readAll(rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (rc < 200 || rc >= 300) throw new IOException("HTTP " + rc + " POST " + url);
        return s;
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

    private static final class ClosingInputStream extends FilterInputStream {
        private final HttpURLConnection conn;
        private boolean closed;
        ClosingInputStream(InputStream in, HttpURLConnection conn) { super(in); this.conn = conn; }
        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try { super.close(); } finally { try { conn.disconnect(); } catch (Throwable ignored) {} }
        }
    }
}
