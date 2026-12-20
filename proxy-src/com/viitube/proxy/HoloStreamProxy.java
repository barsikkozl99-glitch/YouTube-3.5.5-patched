package com.viitube.proxy;

import android.util.Log;
import fi.iki.elonen.NanoHTTPD;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;

/**
 * Streams YouTube/googlevideo.com MP4 directly over local HTTP (127.0.0.1:8080)
 * using YouTubeProxy's Conscrypt TLS 1.2 + VPN + HoloJsSolver n-deciphered URLs.
 */
public final class HoloStreamProxy {
    private static final String TAG = "HoloStreamProxy";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private HoloStreamProxy() {}

    public static NanoHTTPD.Response stream(NanoHTTPD.IHTTPSession session, String targetUrl) {
        if (session == null || targetUrl == null || targetUrl.length() == 0) {
            return fallbackRedirect(targetUrl);
        }

        // PlayerLookup.playableFormatUrl already deciphers n= and signatureCipher via HoloJsSolver;
        // NEVER decipher n= a second time or it will corrupt the solved n token!
        String resolvedUrl = targetUrl;

        HttpURLConnection conn = null;
        try {
            boolean isHead = session.getMethod() == NanoHTTPD.Method.HEAD;
            Map<String, String> reqHeaders = session.getHeaders();
            String range = reqHeaders != null ? reqHeaders.get("range") : null;

            String currentUrl = resolvedUrl;
            int code = -1;
            for (int hop = 0; hop < 5; hop++) {
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(25000);
                conn.setRequestMethod(isHead ? "HEAD" : "GET");
                conn.setRequestProperty("User-Agent", UA);
                conn.setRequestProperty("Accept-Encoding", "identity");
                if (range != null && range.length() > 0) {
                    conn.setRequestProperty("Range", range);
                }
                code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (loc == null || loc.length() == 0) break;
                    currentUrl = new URL(new URL(currentUrl), loc).toString();
                    continue;
                }
                break;
            }

            if (conn == null || (code != 200 && code != 206 && code != 416)) {
                Log.w(TAG, "Upstream HTTP " + code + " for " + session.getUri() + ", falling back to 302");
                if (conn != null) conn.disconnect();
                return fallbackRedirect(resolvedUrl);
            }

            String mime = conn.getContentType();
            if (mime == null || mime.length() == 0) {
                mime = "video/mp4";
            } else {
                int semi = mime.indexOf(';');
                if (semi > 0) mime = mime.substring(0, semi).trim();
            }

            long contentLength = -1L;
            String clHeader = conn.getHeaderField("Content-Length");
            if (clHeader != null) {
                try { contentLength = Long.parseLong(clHeader.trim()); } catch (NumberFormatException ignored) {}
            }
            String contentRange = conn.getHeaderField("Content-Range");

            NanoHTTPD.Response.Status status;
            if (code == 206) status = NanoHTTPD.Response.Status.PARTIAL_CONTENT;
            else if (code == 416) status = NanoHTTPD.Response.Status.RANGE_NOT_SATISFIABLE;
            else status = NanoHTTPD.Response.Status.OK;

            Log.i(TAG, session.getMethod() + " " + session.getUri()
                    + " -> HTTP " + code + " len=" + contentLength
                    + (range != null ? " reqRange=" + range : "")
                    + (contentRange != null ? " respRange=" + contentRange : ""));

            NanoHTTPD.Response resp;
            if (isHead || code == 416) {
                conn.disconnect();
                resp = NanoHTTPD.newFixedLengthResponse(
                        status, mime, new ByteArrayInputStream(new byte[0]),
                        contentLength >= 0 ? contentLength : 0L);
            } else {
                InputStream body = new ClosingInputStream(conn.getInputStream(), conn);
                if (contentLength >= 0) {
                    resp = NanoHTTPD.newFixedLengthResponse(status, mime, body, contentLength);
                } else {
                    resp = NanoHTTPD.newChunkedResponse(status, mime, body);
                }
            }

            resp.addHeader("Accept-Ranges", "bytes");
            if (contentRange != null && contentRange.length() > 0) {
                resp.addHeader("Content-Range", contentRange);
            }
            resp.addHeader("Cache-Control", "no-cache, no-store, must-revalidate");
            resp.addHeader("Pragma", "no-cache");
            resp.addHeader("Expires", "0");
            return resp;
        } catch (Throwable t) {
            Log.w(TAG, "Stream proxy failed for " + session.getUri() + ": " + t);
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
            return fallbackRedirect(resolvedUrl);
        }
    }

    private static NanoHTTPD.Response fallbackRedirect(String url) {
        NanoHTTPD.Response resp = NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.FOUND, "text/plain", "");
        if (url != null) resp.addHeader("Location", url);
        resp.addHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        resp.addHeader("Pragma", "no-cache");
        resp.addHeader("Expires", "0");
        return resp;
    }

    private static final class ClosingInputStream extends FilterInputStream {
        private final HttpURLConnection conn;
        private boolean closed;

        ClosingInputStream(InputStream in, HttpURLConnection conn) {
            super(in);
            this.conn = conn;
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try { super.close(); } finally { try { conn.disconnect(); } catch (Throwable ignored) {} }
        }
    }
}
