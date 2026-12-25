package com.koedl.app;

import android.webkit.JavascriptInterface;

import org.json.JSONObject;

/** Direct JavaScript bridge between the WebView UI and the Java backend. */
public class Bridge {

    private final Backend backend;
    private final MainActivity activity;

    public Bridge(Backend backend, MainActivity activity) {
        this.backend = backend;
        this.activity = activity;
    }

    /** Lets the page tell the app which theme it shows, so the system bars match. */
    @JavascriptInterface
    public void setTheme(final String mode) {
        try {
            if (activity != null) activity.runOnUiThread(() -> activity.applyChosenTheme(mode));
        } catch (Throwable ignored) {
        }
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
