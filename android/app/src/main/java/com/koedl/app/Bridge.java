package com.koedl.app;

import android.webkit.JavascriptInterface;

import org.json.JSONObject;

/** Direct JavaScript bridge between the WebView UI and the Java backend. */
public class Bridge {

    private final Backend backend;

    public Bridge(Backend backend) {
        this.backend = backend;
    }

    @JavascriptInterface
    public String api(String method, String path, String body) {
        try {
            return backend.api(method, path, body);
        } catch (Throwable e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            return "{\"error\":" + JSONObject.quote(msg) + "}";
        }
    }
}
