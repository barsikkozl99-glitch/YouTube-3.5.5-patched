package com.viitube.proxy;

import android.content.Context;
import fi.iki.elonen.NanoHTTPD;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serves GData 2.0 /schemas/2007/categories.cat (<app:categories>) for YouTube 3.5.5
 * phone Browse ("Обзор") tab & tablet Categories menu, AND wraps LiveEventsEndpoint
 * feeds into GData 2.0 inline LiveEvent entries (<yt:status>, <yt:when>, yt:format='28')
 * so "Прямой эфир" (LiveActivity) works cleanly with zero 404 errors.
 */
public final class HoloCategoriesEndpoint implements Endpoint {
    private static final String ALL_REGIONS =
            "AR AU BR CA CZ FR DE GB HK IN IE IL IT JP MX NL NZ PL RU ZA KR ES SE TW US";
    private static final Pattern PAT_VID = Pattern.compile(
            "(?:yt:videoid[^>]*>|/feeds/api/videos/)([A-Za-z0-9_-]{11})");

    // { gdataTerm, ruLabel, enLabel }
    private static final String[][] CATS = {
        {"Film",          "\u0424\u0438\u043B\u044C\u043C\u044B \u0438 \u0430\u043D\u0438\u043C\u0430\u0446\u0438\u044F", "Film & Animation"},
        {"Autos",         "\u0422\u0440\u0430\u043D\u0441\u043F\u043E\u0440\u0442", "Autos & Vehicles"},
        {"Music",         "\u041C\u0443\u0437\u044B\u043A\u0430", "Music"},
        {"Animals",       "\u0416\u0438\u0432\u043E\u0442\u043D\u044B\u0435", "Pets & Animals"},
        {"Sports",        "\u0421\u043F\u043E\u0440\u0442", "Sports"},
        {"Travel",        "\u041F\u0443\u0442\u0435\u0448\u0435\u0441\u0442\u0432\u0438\u044F", "Travel & Events"},
        {"Games",         "\u0418\u0433\u0440\u044B", "Gaming"},
        {"People",        "\u041B\u044E\u0434\u0438 \u0438 \u0431\u043B\u043E\u0433\u0438", "People & Blogs"},
        {"Comedy",        "\u042E\u043C\u043E\u0440", "Comedy"},
        {"Entertainment", "\u0420\u0430\u0437\u0432\u043B\u0435\u0447\u0435\u043D\u0438\u044F", "Entertainment"},
        {"News",          "\u041D\u043E\u0432\u043E\u0441\u0442\u0438 \u0438 \u043F\u043E\u043B\u0438\u0442\u0438\u043A\u0430", "News & Politics"},
        {"Howto",         "\u0425\u043E\u0431\u0431\u0438 \u0438 \u0441\u0442\u0438\u043B\u044C", "Howto & Style"},
        {"Education",     "\u041E\u0431\u0440\u0430\u0437\u043E\u0432\u0430\u043D\u0438\u0435", "Education"},
        {"Tech",          "\u041D\u0430\u0443\u043A\u0430 \u0438 \u0442\u0435\u0445\u043D\u0438\u043A\u0430", "Science & Technology"},
        {"Nonprofit",     "\u041E\u0431\u0449\u0435\u0441\u0442\u0432\u0435\u043D\u043D\u0430\u044F \u0434\u0435\u044F\u0442\u0435\u043B\u044C\u043D\u043E\u0441\u0442\u044C", "Nonprofits & Activism"}
    };

    @Override
    public NanoHTTPD.Response handle(
            NanoHTTPD.IHTTPSession session,
            String[] params,
            Config config,
            Context context) {
        String hl = "";
        if (session != null && session.getParms() != null) {
            String qhl = session.getParms().get("hl");
            if (qhl != null && !qhl.trim().isEmpty()) hl = qhl.trim();
        }
        if (hl.isEmpty() && config != null) {
            String chl = config.getString("hl", "");
            if (chl != null) hl = chl.trim();
        }
        if (hl.isEmpty() || "auto".equalsIgnoreCase(hl)) {
            hl = deviceHl();
        }
        boolean useRu = hl.toLowerCase(Locale.US).startsWith("ru");
        String langAttr = useRu ? "ru-RU" : "en-US";

        StringBuilder sb = new StringBuilder(2048);
        sb.append("<?xml version='1.0' encoding='UTF-8'?>");
        sb.append("<app:categories xmlns:app='http://www.w3.org/2007/app' ")
          .append("xmlns:atom='http://www.w3.org/2005/Atom' ")
          .append("xmlns:yt='http://gdata.youtube.com/schemas/2007' ")
          .append("fixed='yes' scheme='http://gdata.youtube.com/schemas/2007/categories.cat'>");

        for (int i = 0; i < CATS.length; i++) {
            String term = CATS[i][0];
            String label = esc(useRu ? CATS[i][1] : CATS[i][2]);
            sb.append("<atom:category term='").append(term)
              .append("' label='").append(label)
              .append("' xml:lang='").append(langAttr).append("'>")
              .append("<yt:assignable/>")
              .append("<yt:browsable regions='").append(ALL_REGIONS).append("'/>")
              .append("</atom:category>");
        }
        sb.append("</app:categories>");

        NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK,
                "application/atomcat+xml; charset=utf-8",
                sb.toString());
        resp.addHeader("Cache-Control", "max-age=86400");
        return resp;
    }

    /**
     * Fast empty 200 Atom feed for upcoming/recently_broadcasted live event tabs
     * so YouTube 3.5.5 LiveActivity shows a clean empty state instead of 404.
     */
    public static NanoHTTPD.Response maybeEmptyLiveTab(NanoHTTPD.IHTTPSession session) {
        if (session == null) return null;
        String uri = session.getUri();
        if (uri == null) return null;
        if (!uri.endsWith("/upcoming") && !uri.endsWith("/recently_broadcasted")) {
            return null;
        }
        String host = "127.0.0.1:8080";
        Map<String, String> hdrs = session.getHeaders();
        if (hdrs != null && hdrs.get("host") != null && !hdrs.get("host").isEmpty()) {
            host = hdrs.get("host");
        }
        String nowIso = isoUtc(System.currentTimeMillis());
        String xml = "<?xml version='1.0' encoding='UTF-8'?>"
                + "<feed xmlns='http://www.w3.org/2005/Atom' "
                + "xmlns:openSearch='http://a9.com/-/spec/opensearch/1.1/' "
                + "xmlns:media='http://search.yahoo.com/mrss/' "
                + "xmlns:gd='http://schemas.google.com/g/2005' "
                + "xmlns:yt='http://gdata.youtube.com/schemas/2007'>"
                + "<id>http://" + esc(host) + esc(uri) + "</id>"
                + "<updated>" + nowIso + "</updated>"
                + "<title type='text'>Live events</title>"
                + "<openSearch:totalResults>0</openSearch:totalResults>"
                + "<openSearch:startIndex>1</openSearch:startIndex>"
                + "<openSearch:itemsPerPage>0</openSearch:itemsPerPage>"
                + "</feed>";
        return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "application/atom+xml; charset=utf-8", xml);
    }

    /**
     * Wraps plain video <entry> blocks from LiveEventsEndpoint into GData 2.0 inline
     * LiveEvent entries (<yt:status>active</yt:status>, <yt:when start=.../>,
     * <link rel='self' .../>, <content type='application/atom+xml;type=entry'><entry>...</entry></content>,
     * and yt:format='28' HLS stream tag) whenever ?inline=true is requested by YouTube 3.5.5.
     */
    public static String wrapLiveEvents(NanoHTTPD.IHTTPSession session, String rawXml) {
        if (session == null || rawXml == null || rawXml.isEmpty()) return rawXml;
        Map<String, String> qp = session.getParms();
        String inline = qp != null ? qp.get("inline") : null;
        if (!"true".equalsIgnoreCase(inline)) {
            return rawXml.replace("https://i.ytimg.com/", "http://i.ytimg.com/");
        }

        String host = "127.0.0.1:8080";
        Map<String, String> hdrs = session.getHeaders();
        if (hdrs != null && hdrs.get("host") != null && !hdrs.get("host").isEmpty()) {
            host = hdrs.get("host");
        }
        String baseUrl = "http://" + host;
        String fixed = rawXml.replace("https://i.ytimg.com/", "http://i.ytimg.com/");
        int firstEntry = fixed.indexOf("<entry>");
        if (firstEntry < 0) return fixed;
        int feedClose = fixed.lastIndexOf("</feed>");
        if (feedClose < firstEntry) return fixed;

        String nowIso = isoUtc(System.currentTimeMillis());
        String startIso = isoUtc(System.currentTimeMillis() - 600000L);
        StringBuilder out = new StringBuilder(fixed.length() + 4096);
        out.append(fixed.substring(0, firstEntry));

        int pos = firstEntry;
        while (pos < feedClose) {
            int s = fixed.indexOf("<entry>", pos);
            if (s < 0 || s >= feedClose) break;
            int e = fixed.indexOf("</entry>", s);
            if (e < 0 || e >= feedClose) break;
            String innerEntry = fixed.substring(s, e + "</entry>".length());
            pos = e + "</entry>".length();

            String vid = "";
            Matcher m = PAT_VID.matcher(innerEntry);
            if (m.find()) vid = m.group(1);
            if (vid.isEmpty()) continue;

            // Ensure yt:format='28' (HLS live stream format required by YouTube 3.5.5 LiveEvent filter!)
            if (!innerEntry.contains("yt:format='28'") && !innerEntry.contains("yt:format=\"28\"")) {
                String hlsTag = "<media:content url='" + esc(baseUrl) + "/proxy/icon/hls_" + esc(vid)
                        + ".m3u8' type='application/vnd.apple.mpegurl' medium='video' expression='full' "
                        + "duration='0' yt:format='28'/>";
                int mg = innerEntry.indexOf("<media:group>");
                if (mg >= 0) {
                    int ins = mg + "<media:group>".length();
                    innerEntry = innerEntry.substring(0, ins) + hlsTag + innerEntry.substring(ins);
                }
            }

            String selfHref = esc(baseUrl) + "/feeds/api/charts/live/events/live_now/" + esc(vid);
            out.append("<entry>")
               .append("<id>").append(selfHref).append("</id>")
               .append("<published>").append(startIso).append("</published>")
               .append("<updated>").append(nowIso).append("</updated>")
               .append("<link rel='self' type='application/atom+xml' href='").append(selfHref).append("'/>")
               .append("<yt:status>active</yt:status>")
               .append("<yt:when start='").append(startIso).append("'/>")
               .append("<content type='application/atom+xml;type=entry'>")
               .append(innerEntry)
               .append("</content>")
               .append("</entry>");
        }

        out.append("</feed>");
        return out.toString();
    }

    public static boolean isRu() {
        String lang = Locale.getDefault().getLanguage();
        return lang != null && lang.toLowerCase(Locale.US).startsWith("ru");
    }

    public static String deviceHl() {
        String lang = Locale.getDefault().getLanguage();
        if (lang == null || lang.trim().isEmpty()) return "en";
        lang = lang.trim().toLowerCase(Locale.US);
        return lang.length() >= 2 ? lang.substring(0, 2) : "en";
    }

    public static String deviceGl() {
        String c = Locale.getDefault().getCountry();
        if (c != null && c.trim().length() == 2) return c.trim().toUpperCase(Locale.US);
        return isRu() ? "RU" : "US";
    }

    public static String acceptLanguage() {
        String hl = deviceHl();
        String gl = deviceGl();
        if ("en".equals(hl)) return "en-US,en;q=0.9";
        return hl + "-" + gl + "," + hl + ";q=0.9,en;q=0.8";
    }

    public static void applyAutoLocale(JSONObject data) {
        if (data == null) return;
        try {
            String hl = data.optString("hl", "");
            if (hl.isEmpty() || "auto".equalsIgnoreCase(hl)) {
                data.put("hl", deviceHl());
            }
            String gl = data.optString("gl", "");
            if (gl.isEmpty() || "auto".equalsIgnoreCase(gl)) {
                data.put("gl", deviceGl());
            }
        } catch (Throwable ignored) {}
    }

    private static String isoUtc(long ms) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.000Z", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date(ms));
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("'", "&apos;")
                .replace("\"", "&quot;");
    }
}
