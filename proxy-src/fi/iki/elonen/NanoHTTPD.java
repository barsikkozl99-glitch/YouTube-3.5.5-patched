package fi.iki.elonen;

import java.io.InputStream;
import java.util.Map;

public class NanoHTTPD {
    public enum Method { GET, HEAD, POST, PUT, DELETE }
    public interface IHTTPSession {
        Map<String, String> getHeaders();
        Map<String, String> getParms();
        Method getMethod();
        String getUri();
        InputStream getInputStream();
    }
    public static class Response {
        public interface IStatus {
            String getDescription();
            int getRequestStatus();
        }
        public enum Status implements IStatus {
            OK, CREATED, PARTIAL_CONTENT, FOUND, RANGE_NOT_SATISFIABLE, BAD_REQUEST, UNAUTHORIZED, NOT_FOUND, INTERNAL_ERROR, SERVICE_UNAVAILABLE;
            @Override public String getDescription() { return ""; }
            @Override public int getRequestStatus() { return 200; }
        }
        public void addHeader(String name, String value) {}
    }
    public static Response newFixedLengthResponse(Response.IStatus status, String mimeType, InputStream data, long totalBytes) {
        return null;
    }
    public static Response newFixedLengthResponse(Response.IStatus status, String mimeType, String txt) {
        return null;
    }
    public static Response newChunkedResponse(Response.IStatus status, String mimeType, InputStream data) {
        return null;
    }
}
