package com.viitube.proxy;

import android.content.Context;
import fi.iki.elonen.NanoHTTPD;

public interface Endpoint {
    NanoHTTPD.Response handle(
            NanoHTTPD.IHTTPSession session,
            String[] params,
            Config config,
            Context context) throws Exception;
}
