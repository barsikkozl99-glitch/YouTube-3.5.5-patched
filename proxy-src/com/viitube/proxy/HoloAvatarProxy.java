package com.viitube.proxy;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;
import fi.iki.elonen.NanoHTTPD;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Proxies YouTube channel/profile avatars (yt3.googleusercontent.com / yt3.ggpht.com)
 * over local HTTP (127.0.0.1:8080/proxy/icon/avatar?u=...) using Conscrypt TLS 1.2 + VPN,
 * upgrading tiny 68/88px icons to crisp 240px and ensuring Android 4.4 JPEG/PNG compatibility.
 */
public final class HoloAvatarProxy {
    private static final String TAG = "HoloAvatarProxy";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Map<String, byte[]> CACHE = new LinkedHashMap<String, byte[]>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > 160;
        }
    };

    private HoloAvatarProxy() {}

    public static NanoHTTPD.Response handle(NanoHTTPD.IHTTPSession session) {
        try {
            Map<String, String> parms = session.getParms();
            String rawUrl = parms != null ? parms.get("u") : null;
            if (rawUrl == null || rawUrl.length() == 0) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "missing u");
            }
            if (rawUrl.startsWith("//")) rawUrl = "https:" + rawUrl;
            if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "bad url");
            }

            // Upgrade small avatar sizes (=s48/=s68/=s88/=s160) to crisp =s240 and drop WebP -rj flag
            String fetchUrl = rawUrl
                    .replace("=s48-", "=s240-")
                    .replace("=s68-", "=s240-")
                    .replace("=s88-", "=s240-")
                    .replace("=s160-", "=s240-")
                    .replace("=s176-", "=s240-")
                    .replace("-no-rj", "-no");

            byte[] data;
            synchronized (CACHE) {
                data = CACHE.get(fetchUrl);
            }
            if (data == null) {
                data = downloadAndNormalize(fetchUrl);
                if (data == null && !fetchUrl.equals(rawUrl)) {
                    data = downloadAndNormalize(rawUrl);
                }
                if (data != null && data.length > 0) {
                    synchronized (CACHE) {
                        CACHE.put(fetchUrl, data);
                    }
                }
            }
            if (data == null || data.length == 0) {
                return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "avatar unavailable");
            }

            String mime = (data.length >= 4 && data[0] == (byte) 0x89 && data[1] == 0x50)
                    ? "image/png" : "image/jpeg";
            NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, mime, new ByteArrayInputStream(data), data.length);
            resp.addHeader("Cache-Control", "max-age=86400");
            return resp;
        } catch (Throwable t) {
            Log.w(TAG, "Avatar proxy failed: " + t);
            return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "error");
        }
    }

    private static byte[] downloadAndNormalize(String u) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(u).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(12000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept", "image/jpeg,image/png,image/*;q=0.8");
            int rc = conn.getResponseCode();
            if (rc < 200 || rc >= 300) {
                conn.disconnect();
                return null;
            }
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
            is.close();
            conn.disconnect();
            byte[] raw = out.toByteArray();
            if (raw.length < 16) return null;

            // If already JPEG (FF D8) or PNG (89 50), return directly; otherwise transcode WebP -> JPEG
            boolean isJpeg = (raw[0] == (byte) 0xFF && raw[1] == (byte) 0xD8);
            boolean isPng = (raw[0] == (byte) 0x89 && raw[1] == 0x50 && raw[2] == 0x4E && raw[3] == 0x47);
            if (isJpeg || isPng) {
                return raw;
            }
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bmp == null) return raw;
            ByteArrayOutputStream jpg = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, jpg);
            bmp.recycle();
            return jpg.toByteArray();
        } catch (Throwable t) {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
            Log.w(TAG, "download failed for " + u + ": " + t);
            return null;
        }
    }
}
