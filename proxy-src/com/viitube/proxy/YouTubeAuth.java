package com.viitube.proxy;

import java.util.Map;

final class YouTubeAuth {
    static boolean signedIn() { return false; }
    static void sign(Map<String, String> headers, String origin) {}
    static String cookieHeader() { return ""; }
    static String accountName() { return ""; }
    static String datasyncId() { return ""; }
}
