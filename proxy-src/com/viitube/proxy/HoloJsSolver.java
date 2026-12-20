package com.viitube.proxy;

import android.content.Context;
import android.util.Log;
import com.eclipsesource.v8.V8;
import com.eclipsesource.v8.V8Value;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local J2V8 + yt-dlp ejs solver for YouTube's n-parameter and signatureCipher challenges.
 * Runs all V8 operations on a single dedicated thread so V8 thread-ownership is never violated.
 */
public final class HoloJsSolver {
    private static final String TAG = "HoloJsSolver";
    private static final String WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Pattern PLAYER_HASH =
            Pattern.compile("player\\\\?/([a-zA-Z0-9_-]{6,})\\\\?/");
    private static final Pattern N_PARAM =
            Pattern.compile("([?&]n=)([^&]+)");

    private static final String SOLVE_FN_JS =
            "var webSolveLoaded = function (requests) {\n"
            + "  var solvers = { n: null, sig: null };\n"
            + "  webSolverFactory(solvers);\n"
            + "  var responses = requests.map(function (request) {\n"
            + "    if (request.type !== 'n' && request.type !== 'sig') {\n"
            + "      return { type: 'error', error: 'Unknown type: ' + request.type };\n"
            + "    }\n"
            + "    var solver = solvers[request.type];\n"
            + "    if (!solver) {\n"
            + "      return { type: 'error', error: 'No solver for ' + request.type };\n"
            + "    }\n"
            + "    try {\n"
            + "      var data = {};\n"
            + "      for (var i = 0; i < request.challenges.length; i++) {\n"
            + "        data[request.challenges[i]] = solver(request.challenges[i]);\n"
            + "      }\n"
            + "      return { type: 'result', data: data };\n"
            + "    } catch (e) {\n"
            + "      return { type: 'error', error: '' + e };\n"
            + "    }\n"
            + "  });\n"
            + "  return { type: 'result', responses: responses };\n"
            + "};\n";

    private static volatile Context appContext;
    private static V8 v8Runtime;
    private static String loadedHash;
    private static String discoveredHash;
    private static long discoveredAt;

    private static final Map<String, String> N_CACHE = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 256;
        }
    };
    private static final Map<String, String> SIG_CACHE = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 256;
        }
    };

    private static final ExecutorService V8_EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "HoloV8Solver");
            t.setDaemon(true);
            return t;
        }
    });

    private HoloJsSolver() {}

    public static void init(Context context) {
        if (context != null && appContext == null) {
            appContext = context.getApplicationContext();
        }
        HoloPoTokenV8.init(context);
    }

    private static String attachPot(String url, JSONObject format) {
        if (url == null || url.isEmpty() || format == null) return url;
        String pot = format.optString("_holoPot", "");
        if (pot.isEmpty() || url.contains("&pot=") || url.contains("?pot=")) return url;
        try {
            String joiner = url.indexOf('?') >= 0 ? "&" : "?";
            return url + joiner + "pot=" + URLEncoder.encode(pot, "UTF-8");
        } catch (Throwable ignored) {
            return url;
        }
    }

    /**
     * Replacement for PlayerLookup.playableFormatUrl(JSONObject):
     * resolves both plain `url` (solving n=) and `signatureCipher` (solving s= and n=).
     */
    public static String resolveFormatUrl(JSONObject format) {
        if (format == null) return "";
        if (format.optBoolean("_holoSolved", false)) {
            return format.optString("url", "");
        }
        String url = format.optString("url", "");
        if (url.length() > 0) {
            return attachPot(decipherNParam(url), format);
        }

        String cipher = format.optString("signatureCipher", format.optString("cipher", ""));
        if (cipher.length() == 0) return "";
        try {
            String cipherUrl = null;
            String rawS = null;
            String plainSig = null;
            String sp = "signature";
            String[] pairs = cipher.split("&");
            for (int i = 0; i < pairs.length; i++) {
                String pair = pairs[i];
                int sep = pair.indexOf('=');
                if (sep < 0) continue;
                String k = URLDecoder.decode(pair.substring(0, sep), "UTF-8");
                String v = URLDecoder.decode(pair.substring(sep + 1), "UTF-8");
                if ("url".equals(k)) cipherUrl = v;
                else if ("s".equals(k)) rawS = v;
                else if ("sig".equals(k) || "signature".equals(k)) plainSig = v;
                else if ("sp".equals(k)) sp = v;
            }
            if (cipherUrl == null || cipherUrl.length() == 0) return "";

            String finalSig = plainSig;
            if (finalSig == null && rawS != null && rawS.length() > 0) {
                finalSig = solveSingle("sig", rawS);
            }
            if (finalSig == null || finalSig.length() == 0) return "";

            String joiner = cipherUrl.indexOf('?') >= 0 ? "&" : "?";
            String withSig = cipherUrl + joiner + URLEncoder.encode(sp, "UTF-8")
                    + "=" + URLEncoder.encode(finalSig, "UTF-8");
            return attachPot(decipherNParam(withSig), format);
        } catch (Throwable t) {
            Log.w(TAG, "resolveFormatUrl cipher failed: " + t);
            return "";
        }
    }

    public static String decipherNParam(String url) {
        if (url == null || url.length() == 0) return url;
        Matcher m = N_PARAM.matcher(url);
        if (!m.find()) return url;
        try {
            String rawEncoded = m.group(2);
            String rawN = URLDecoder.decode(rawEncoded, "UTF-8");
            String solvedN = solveSingle("n", rawN);
            if (solvedN == null || solvedN.length() == 0 || solvedN.equals(rawN)) {
                return url;
            }
            String repl = m.group(1) + URLEncoder.encode(solvedN, "UTF-8");
            return url.substring(0, m.start()) + repl + url.substring(m.end());
        } catch (Throwable t) {
            Log.w(TAG, "decipherNParam failed: " + t);
            return url;
        }
    }

    private static String solveSingle(final String type, final String challenge) {
        if (challenge == null || challenge.length() == 0) return null;
        final Map<String, String> cache = "sig".equals(type) ? SIG_CACHE : N_CACHE;
        synchronized (cache) {
            String hit = cache.get(challenge);
            if (hit != null) return hit;
        }
        if (appContext == null) {
            Log.w(TAG, "No Context yet; skipping V8 solve for " + type);
            return null;
        }
        try {
            String solved = V8_EXEC.submit(new Callable<String>() {
                @Override
                public String call() throws Exception {
                    return solveOnV8Thread(type, challenge);
                }
            }).get();
            if (solved != null && solved.length() > 0) {
                synchronized (cache) {
                    cache.put(challenge, solved);
                }
            }
            return solved;
        } catch (Throwable t) {
            Log.w(TAG, "V8 solve failed (" + type + "): " + t);
            return null;
        }
    }

    private static String solveOnV8Thread(String type, String challenge) throws Exception {
        long t0 = System.currentTimeMillis();
        String hash = discoverPlayerHash();
        if (hash == null || hash.length() == 0) {
            throw new IOException("Could not discover YouTube player hash");
        }
        ensurePlayerLoaded(hash);

        JSONArray reqs = new JSONArray().put(
                new JSONObject()
                        .put("type", type)
                        .put("challenges", new JSONArray().put(challenge))
        );
        String outStr = v8Runtime.executeStringScript(
                "JSON.stringify(webSolveLoaded(" + reqs.toString() + "));");
        if (outStr == null || outStr.length() == 0) {
            throw new IOException("Empty V8 solve output");
        }
        JSONObject out = new JSONObject(outStr);
        JSONArray responses = out.optJSONArray("responses");
        if (responses == null || responses.length() == 0) {
            throw new IOException("Missing responses in V8 output: " + outStr);
        }
        JSONObject first = responses.getJSONObject(0);
        if (!"result".equals(first.optString("type"))) {
            throw new IOException("Solver error (" + type + "): " + first.optString("error"));
        }
        String solved = first.getJSONObject("data").optString(challenge, "");
        Log.i(TAG, "Solved " + type + " in " + (System.currentTimeMillis() - t0)
                + "ms (hash=" + hash + ", len=" + solved.length() + ")");
        return solved;
    }

    private static void ensurePlayerLoaded(String hash) throws Exception {
        if (v8Runtime != null && hash.equals(loadedHash)) {
            return;
        }
        if (v8Runtime != null) {
            try { v8Runtime.release(false); } catch (Throwable ignored) {}
            v8Runtime = null;
            loadedHash = null;
        }

        long t0 = System.currentTimeMillis();
        V8 rt = V8.createV8Runtime();
        try {
            // Load polyfill + meriyah + astring + yt.solver.core.js from APK assets
            String[] assets = {
                "nsigsolver/polyfill.js",
                "nsigsolver/meriyah-6.1.4.min.js",
                "nsigsolver/astring-1.9.0.min.js",
                "nsigsolver/yt.solver.core.js"
            };
            StringBuilder boot = new StringBuilder();
            for (int i = 0; i < assets.length; i++) {
                boot.append(readAsset(assets[i])).append("\n");
            }
            rt.executeVoidScript(boot.toString());

            // Check disk cache for preprocessed player script
            File cacheFile = new File(appContext.getCacheDir(), "holo_v8_player_" + hash + ".js");
            String preprocessed = null;
            if (cacheFile.exists() && cacheFile.length() > 100) {
                try {
                    preprocessed = readFileUtf8(cacheFile);
                } catch (Throwable ignored) {}
            }

            if (preprocessed == null || preprocessed.length() < 100) {
                long tDl = System.currentTimeMillis();
                String playerUrl = "https://www.youtube.com/s/player/" + hash + "/player_ias.vflset/en_US/base.js";
                String baseJs = httpGet(playerUrl);
                Log.i(TAG, "Downloaded base.js (" + hash + ", " + (baseJs.length() / 1024)
                        + " KB) in " + (System.currentTimeMillis() - tDl) + "ms");

                long tPre = System.currentTimeMillis();
                rt.add("webPlayerSource", baseJs);
                try {
                    rt.executeStringScript(
                            "var webPreprocessedPlayer;\n"
                            + "(function(){\n"
                            + "  var o = jsc({type:'player', player:webPlayerSource, requests:[], output_preprocessed:true});\n"
                            + "  webPreprocessedPlayer = o.preprocessed_player;\n"
                            + "  delete o.preprocessed_player;\n"
                            + "  return JSON.stringify(o);\n"
                            + "})();");
                } finally {
                    rt.addUndefined("webPlayerSource");
                }

                if (rt.getType("webPreprocessedPlayer") == V8Value.STRING) {
                    preprocessed = rt.getString("webPreprocessedPlayer");
                }
                rt.addUndefined("webPreprocessedPlayer");
                if (preprocessed == null || preprocessed.length() < 100) {
                    throw new IOException("jsc produced empty preprocessed_player");
                }
                Log.i(TAG, "Preprocessed player (" + hash + ", " + (preprocessed.length() / 1024)
                        + " KB) in " + (System.currentTimeMillis() - tPre) + "ms");
                try { writeFileUtf8(cacheFile, preprocessed); } catch (Throwable ignored) {}
            }

            rt.add("webPreprocessedPlayer", preprocessed);
            try {
                rt.executeVoidScript("var webSolverFactory = new Function('_result', webPreprocessedPlayer);\n" + SOLVE_FN_JS);
            } finally {
                rt.addUndefined("webPreprocessedPlayer");
            }

            v8Runtime = rt;
            loadedHash = hash;
            Log.i(TAG, "V8 solver ready (hash=" + hash + ") in " + (System.currentTimeMillis() - t0) + "ms");
        } catch (Throwable t) {
            try { rt.release(false); } catch (Throwable ignored) {}
            if (t instanceof Exception) throw (Exception) t;
            throw new IOException(t);
        }
    }

    private static synchronized String discoverPlayerHash() throws IOException {
        long now = System.currentTimeMillis();
        if (discoveredHash != null && now - discoveredAt < 6L * 3600 * 1000) {
            return discoveredHash;
        }
        String iframeApi = httpGet("https://www.youtube.com/iframe_api");
        Matcher m = PLAYER_HASH.matcher(iframeApi);
        if (m.find()) {
            discoveredHash = m.group(1);
            discoveredAt = now;
            return discoveredHash;
        }
        return discoveredHash;
    }

    private static String httpGet(String u) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        c.setRequestProperty("User-Agent", WEB_UA);
        int rc = c.getResponseCode();
        InputStream is = rc >= 200 && rc < 300 ? c.getInputStream() : c.getErrorStream();
        String s = readAll(is);
        c.disconnect();
        if (rc < 200 || rc >= 300) throw new IOException("HTTP " + rc + " for " + u);
        return s;
    }

    private static String readAsset(String path) throws IOException {
        InputStream is = appContext.getAssets().open(path);
        return readAll(is);
    }

    private static String readFileUtf8(File f) throws IOException {
        return readAll(new FileInputStream(f));
    }

    private static void writeFileUtf8(File f, String content) throws IOException {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(content.getBytes("UTF-8"));
        } finally {
            fos.close();
        }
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
