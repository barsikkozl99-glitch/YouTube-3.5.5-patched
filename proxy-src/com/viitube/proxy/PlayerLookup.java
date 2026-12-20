package com.viitube.proxy;

import android.content.Context;
import org.json.JSONObject;

public class PlayerLookup {
    static String signatureTimestamp(Config config) { return ""; }
    public static JSONObject fetch(String videoId, Config config, Context ctx) throws Exception { return null; }
    public static String findModeUrl(JSONObject player, String mode) { return null; }
    public static String playableFormatUrl(JSONObject format) { return ""; }
    public static JSONObject[] findMuxFormats(JSONObject player, int maxHeight) { return null; }
}
