package com.koedl.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final String BASE = "https://appassets.local/";
    private static final int REQ_PICK = 9;

    private WebView web;
    private Backend backend;
    private String pendingShare = null;
    private boolean pageReady = false;
    private boolean darkTheme = false;

    /** Follows the phone/tablet dark mode so the app matches the standard system UI. */
    private void applySystemBars() {
        try {
            int bg = darkTheme ? 0xFF131218 : 0xFFF7F5FA;
            Window w = getWindow();
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
            int flags = w.getDecorView().getSystemUiVisibility();
            if (Build.VERSION.SDK_INT >= 23) {
                if (darkTheme) flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                else flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                if (darkTheme) flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                else flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            w.getDecorView().setSystemUiVisibility(flags);
        } catch (Exception ignored) {
        }
    }

    /** Called from the page when the user picks a theme in Settings. */
    void applyChosenTheme(String mode) {
        boolean dark = "dark".equals(mode);
        if (dark == darkTheme) return;
        darkTheme = dark;
        applySystemBars();
        if (web != null) web.setBackgroundColor(dark ? 0xFF131218 : 0xFFF7F5FA);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        darkTheme = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        applySystemBars();
        backend = new Backend(this);
        backend.setQuitAction(this::finish);
        backend.setPickAction(this::pickConvFiles);
        backend.startInit();
        handleShareIntent(getIntent());

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        // Follow the system font size (accessibility setting), within safe limits.
        int zoom = Math.round(getResources().getConfiguration().fontScale * 100f);
        s.setTextZoom(Math.max(85, Math.min(140, zoom)));
        web.setBackgroundColor(darkTheme ? 0xFF131218 : 0xFFF7F5FA);
        web.addJavascriptInterface(new Bridge(backend, this), "KoeBridge");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                applyShare();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (u != null && "appassets.local".equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                try {
                    Uri u = request.getUrl();
                    if (u != null && "appassets.local".equals(u.getHost()) && "/api/media".equals(u.getPath())) {
                        String range = null;
                        Map<String, String> h = request.getRequestHeaders();
                        if (h != null) {
                            for (Map.Entry<String, String> e : h.entrySet()) {
                                if (e.getKey() != null && "range".equalsIgnoreCase(e.getKey())) {
                                    range = e.getValue();
                                    break;
                                }
                            }
                        }
                        return backend.mediaWeb(u.getQueryParameter("p"), range);
                    }
                } catch (Exception ignored) {
                }
                return null;
            }
        });
        setContentView(web);
        loadUi();
        askPermissions();
    }

    private void loadUi() {
        new Thread(() -> {
            try {
                // Android has a single interface: the KoeDL Neon layout adapted for phones.
                String html;
                try (InputStream in = getAssets().open("index-android.html")) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] b = new byte[65536];
                    int n;
                    while ((n = in.read(b)) > 0) out.write(b, 0, n);
                    html = new String(out.toByteArray(), StandardCharsets.UTF_8);
                }
                html = html.replace("__TOK__", "android");
                html = html.replace("<body class=\"android\"", "<body class=\"android " + (darkTheme ? "theme-dark" : "theme-light") + "\"");
                final String page = html;
                web.post(() -> web.loadDataWithBaseURL(BASE, page, "text/html", "utf-8", null));
            } catch (Exception e) {
                final String msg = "KoeDL: " + e.getMessage();
                web.post(() -> web.loadDataWithBaseURL(BASE, "<html><body style='background:#050722;color:#fff;font-family:sans-serif'><p>" + msg + "</p></body></html>", "text/html", "utf-8", null));
            }
        }, "koedl-ui").start();
    }

    private void handleShareIntent(Intent it) {
        try {
            if (it == null || !Intent.ACTION_SEND.equals(it.getAction())) return;
            String txt = it.getStringExtra(Intent.EXTRA_TEXT);
            if (txt == null) return;
            Matcher m = Pattern.compile("https?://\\S+").matcher(txt);
            if (m.find()) pendingShare = m.group();
        } catch (Exception ignored) {
        }
    }

    /** Puts a link received from another app (Share) into the URL box. */
    private void applyShare() {
        if (!pageReady || pendingShare == null || web == null) return;
        final String u = pendingShare;
        pendingShare = null;
        final String js = "(function(){try{var u=" + org.json.JSONObject.quote(u)
                + ";if(typeof tab==='function')tab('links');var ta=document.getElementById('urls');if(ta){ta.value=u;if(typeof plAuto==='function')plAuto();}}catch(e){}})()";
        web.post(() -> {
            try {
                web.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
        applyShare();
    }

    private void pickConvFiles() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "audio/*"});
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            backend.convPickCancel(backend.tr("Seletor de arquivos indisponivel.", "File picker is not available."));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_PICK) {
            if (resultCode != RESULT_OK || data == null) {
                backend.convPickCancel(null);
                return;
            }
            final List<Uri> uris = new ArrayList<>();
            try {
                if (data.getData() != null) uris.add(data.getData());
                ClipData cd = data.getClipData();
                if (cd != null) {
                    for (int i = 0; i < cd.getItemCount(); i++) {
                        Uri u = cd.getItemAt(i).getUri();
                        if (u != null) uris.add(u);
                    }
                }
            } catch (Exception ignored) {
            }
            if (uris.isEmpty()) {
                backend.convPickCancel(null);
                return;
            }
            new Thread(() -> backend.addConvUris(uris), "koedl-pick").start();
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void askPermissions() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.POST_NOTIFICATIONS);
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.READ_MEDIA_AUDIO);
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.READ_MEDIA_VIDEO);
        } else if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 7);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (backend != null) backend.shutdown();
        if (web != null) {
            try {
                web.loadUrl("about:blank");
                web.destroy();
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }
}
