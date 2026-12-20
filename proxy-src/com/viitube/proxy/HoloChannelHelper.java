package com.viitube.proxy;

import android.util.Log;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

public final class HoloChannelHelper {
    private static final String TAG = "HoloChannelHelper";
    private static final int MAX_CACHE = 2000;

    private static final LinkedHashMap<String, String> NAME_TO_ID =
            new LinkedHashMap<String, String>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_CACHE;
                }
            };

    private static final Pattern COUNT_PATTERN = Pattern.compile(
            "([0-9]+(?:[\\s.,][0-9]+)*)\\s*(млрд|млн|тыс\\.?|[bmk](?![a-z\\u0430-\\u044f\\u0451]))?"
    );

    public static boolean isChannelId(String s) {
        return s != null && s.length() == 24 && s.startsWith("UC");
    }

    private static String unescapeXml(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        return s.replace("&amp;", "&")
                .replace("&apos;", "'")
                .replace("&quot;", "\"")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&#39;", "'");
    }

    public static void remember(String name, String channelId) {
        if (name == null || !isChannelId(channelId)) return;
        String clean = unescapeXml(name).trim();
        if (clean.isEmpty() || isChannelId(clean)) return;
        String key = clean.toLowerCase(Locale.US);
        synchronized (NAME_TO_ID) {
            NAME_TO_ID.put(key, channelId);
        }
    }

    public static String resolve(String raw, Config cfg) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || isChannelId(s)) return s;

        if (s.indexOf('%') >= 0) {
            try {
                s = URLDecoder.decode(s, "UTF-8").trim();
            } catch (Exception ignored) {
            }
        }
        if (isChannelId(s)) return s;

        String key = s.toLowerCase(Locale.US);
        synchronized (NAME_TO_ID) {
            String cached = NAME_TO_ID.get(key);
            if (isChannelId(cached)) {
                return cached;
            }
        }

        // 1) Try @handle resolution if no whitespace
        if (s.indexOf(' ') < 0 && s.indexOf('\t') < 0) {
            try {
                String handle = s.startsWith("@") ? s : ("@" + s);
                JSONObject body = InnertubeEndpoint.context(cfg);
                body.put("url", "https://www.youtube.com/" + URLEncoder.encode(handle, "UTF-8"));
                JSONObject resp = InnertubeEndpoint.request("navigation/resolve_url", body, cfg);
                String uc = findChannelId(resp, false);
                if (isChannelId(uc)) {
                    remember(s, uc);
                    return uc;
                }
            } catch (Exception e) {
                Log.w(TAG, "resolve_url failed for " + s + ": " + e.getMessage());
            }
        }

        // 2) Fallback: Innertube channel search (params=EgIQAg== filters to channels)
        try {
            JSONObject body = InnertubeEndpoint.context(cfg);
            body.put("query", s);
            body.put("params", "EgIQAg==");
            JSONObject resp = InnertubeEndpoint.request("search", body, cfg);
            String uc = findChannelId(resp, true);
            if (!isChannelId(uc)) {
                uc = findChannelId(resp, false);
            }
            if (isChannelId(uc)) {
                Log.i(TAG, "Resolved channel '" + s + "' -> " + uc + " via search");
                remember(s, uc);
                return uc;
            }
        } catch (Exception e) {
            Log.w(TAG, "search fallback failed for " + s + ": " + e.getMessage());
        }

        return s;
    }

    private static String findChannelId(Object node, boolean preferChannelRenderer) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            if (preferChannelRenderer) {
                JSONObject cr = obj.optJSONObject("channelRenderer");
                if (cr != null) {
                    String cid = cr.optString("channelId", "");
                    if (isChannelId(cid)) return cid;
                }
            } else {
                String bid = obj.optString("browseId", "");
                if (isChannelId(bid)) return bid;
                String cid = obj.optString("channelId", "");
                if (isChannelId(cid)) return cid;
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String res = findChannelId(obj.opt(k), preferChannelRenderer);
                if (res != null) return res;
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                String res = findChannelId(arr.opt(i), preferChannelRenderer);
                if (res != null) return res;
            }
        }
        return null;
    }

    public static String parseNumericCount(String raw) {
        if (raw == null) return "0";
        String norm = raw.replace('\u00A0', ' ')
                .replace('\u202F', ' ')
                .trim()
                .toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) return "0";

        Matcher m = COUNT_PATTERN.matcher(norm);
        if (!m.find()) return "0";

        String numStr = m.group(1);
        String suf = m.group(2);
        if (numStr == null || numStr.isEmpty()) return "0";

        try {
            if (suf != null && !suf.isEmpty()) {
                double mult = 1.0;
                if (suf.startsWith("тыс") || "k".equals(suf)) {
                    mult = 1000.0;
                } else if ("млн".equals(suf) || "m".equals(suf)) {
                    mult = 1000000.0;
                } else if ("млрд".equals(suf) || "b".equals(suf)) {
                    mult = 1000000000.0;
                }
                String cleanNum = numStr.replace(" ", "").replace(',', '.');
                double val = Double.parseDouble(cleanNum) * mult;
                return Long.toString(Math.round(val));
            } else {
                String digitsOnly = numStr.replace(" ", "").replace(",", "").replace(".", "");
                if (digitsOnly.isEmpty()) return "0";
                return Long.toString(Long.parseLong(digitsOnly));
            }
        } catch (NumberFormatException e) {
            return "0";
        }
    }

    public static String toHttpThumb(String url) {
        if (url == null || url.isEmpty()) return url;
        String u = url;
        if (u.startsWith("https://")) {
            u = "http://" + u.substring(8);
        }
        int q = u.indexOf('?');
        if (q > 0 && u.contains("i.ytimg.com/vi/")) {
            u = u.substring(0, q);
        }
        return u;
    }

    public static String findBestProgressiveUrl(JSONObject player) {
        if (player == null) return null;
        JSONObject sd = player.optJSONObject("streamingData");
        if (sd == null) return null;
        JSONArray formats = sd.optJSONArray("formats");
        if (formats == null || formats.length() == 0) return null;

        String fallbackUrl = null;
        for (int i = 0; i < formats.length(); i++) {
            JSONObject f = formats.optJSONObject(i);
            if (f == null) continue;
            String mime = f.optString("mimeType", "").toLowerCase(Locale.US);
            if (!mime.startsWith("video/mp4")) continue;
            int itag = f.optInt("itag", 0);
            String u = HoloJsSolver.resolveFormatUrl(f);
            if (u == null || u.isEmpty()) continue;
            if (itag == 18) return u;
            if (fallbackUrl == null) fallbackUrl = u;
        }
        return fallbackUrl;
    }

    private static JSONObject tryPlayerRequest(String videoId, Config cfg, String clientName, String clientVersion, String sts) {
        try {
            JSONObject body = InnertubeEndpoint.context(cfg);
            body.put("videoId", videoId);
            body.put("contentCheckOk", true);
            body.put("racyCheckOk", true);
            JSONObject ctx = body.optJSONObject("context");
            if (ctx != null) {
                JSONObject cli = ctx.optJSONObject("client");
                if (cli != null) {
                    cli.put("clientName", clientName);
                    cli.put("clientVersion", clientVersion);
                    if ("TVHTML5".equals(clientName)) {
                        cli.put("clientScreen", "WATCH");
                        cli.put("osName", "Cobalt");
                        cli.put("osVersion", "");
                        cli.put("platform", "TV");
                    } else if ("TVHTML5_SIMPLY_EMBEDDED_PLAYER".equals(clientName)) {
                        cli.put("clientScreen", "EMBED");
                        ctx.put("thirdParty", new JSONObject().put("embedUrl", "https://www.youtube.com/watch?v=" + videoId));
                    }
                }
            }
            if (sts != null && !sts.isEmpty()) {
                JSONObject cpc = new JSONObject();
                try {
                    cpc.put("signatureTimestamp", Integer.parseInt(sts));
                } catch (Exception e) {
                    cpc.put("signatureTimestamp", sts);
                }
                body.put("playbackContext", new JSONObject().put("contentPlaybackContext", cpc));
            }
            return InnertubeEndpoint.request("player", body, cfg);
        } catch (Throwable t) {
            Log.w(TAG, clientName + " player threw for " + videoId + ": " + t);
            return null;
        }
    }

    private static String describeStreamingData(JSONObject resp) {
        if (resp == null) return "resp=null";
        JSONObject ps = resp.optJSONObject("playabilityStatus");
        String st = ps != null ? ps.optString("status", "") : "null";
        String rs = ps != null ? ps.optString("reason", "") : "";
        JSONObject sd = resp.optJSONObject("streamingData");
        if (sd == null) return "status=" + st + " reason=" + rs + " sd=null";
        JSONArray fmts = sd.optJSONArray("formats");
        JSONArray afmts = sd.optJSONArray("adaptiveFormats");
        StringBuilder sb = new StringBuilder();
        sb.append("status=").append(st)
          .append(" fmts=").append(fmts != null ? fmts.length() : 0)
          .append(" afmts=").append(afmts != null ? afmts.length() : 0);
        if (fmts != null && fmts.length() > 0) {
            sb.append(" [");
            for (int i = 0; i < fmts.length(); i++) {
                JSONObject f = fmts.optJSONObject(i);
                if (f == null) continue;
                if (i > 0) sb.append(",");
                sb.append("itag=").append(f.optInt("itag"))
                  .append("/h=").append(f.optInt("height"))
                  .append("/u=").append(f.has("url") ? 1 : 0)
                  .append("/c=").append((f.has("signatureCipher") || f.has("cipher")) ? 1 : 0);
            }
            sb.append("]");
        }
        return sb.toString();
    }

    public static JSONObject fetchSignedWebPlayer(String videoId, Config cfg, String mode) {
        String sts = "";
        try {
            sts = PlayerLookup.signatureTimestamp(cfg);
        } catch (Throwable ignored) {}

        String[][] clients = {
            {"MWEB", "2.20260722.01.00"},
            {"WEB", "2.20260722.01.00"}
        };
        for (int i = 0; i < clients.length; i++) {
            JSONObject resp = tryPlayerRequest(videoId, cfg, clients[i][0], clients[i][1], sts);
            if (resp != null) {
                String u = PlayerLookup.findModeUrl(resp, mode);
                if (u != null && !u.isEmpty()) {
                    Log.i(TAG, clients[i][0] + "(sts=" + sts + ") succeeded for " + videoId);
                    return resp;
                }
                Log.w(TAG, clients[i][0] + "(sts=" + sts + ") no URL for " + videoId + ": " + describeStreamingData(resp));
            }
        }
        return null;
    }

    public static void addSignedMuxCandidates(java.util.List<JSONObject> out, String videoId, Config cfg) {
        String sts = "";
        try {
            sts = PlayerLookup.signatureTimestamp(cfg);
        } catch (Throwable ignored) {}

        String[][] clients = {
            {"TVHTML5", "7.20260901.15.00"},
            {"TVHTML5_SIMPLY_EMBEDDED_PLAYER", "2.0"}
        };
        for (int i = 0; i < clients.length; i++) {
            JSONObject resp = tryPlayerRequest(videoId, cfg, clients[i][0], clients[i][1], sts);
            if (resp != null) {
                JSONObject[] pair = PlayerLookup.findMuxFormats(resp, 1080);
                if (pair != null && pair.length == 2) {
                    Log.i(TAG, "Mux candidate " + clients[i][0] + " for " + videoId
                            + ": v_itag=" + pair[0].optInt("itag")
                            + " (" + pair[0].optInt("width") + "x" + pair[0].optInt("height") + "@" + pair[0].optInt("fps") + ")"
                            + " + a_itag=" + pair[1].optInt("itag"));
                    out.add(resp);
                } else {
                    Log.w(TAG, "Mux candidate " + clients[i][0] + " no pair for " + videoId + ": " + describeStreamingData(resp));
                }
            }
        }
    }
}
