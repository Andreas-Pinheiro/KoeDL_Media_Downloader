package com.koedl.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebResourceResponse;

import androidx.core.content.FileProvider;

import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import kotlin.Unit;

/** Android port of the KoeDL backend: implements the /api/* routes of the desktop app. */
public class Backend {

    static final String APPVER = "3.20.0";

    static final Map<String, String> MEDIA_EXT = new HashMap<>();
    static {
        MEDIA_EXT.put(".mp3", "audio/mpeg");
        MEDIA_EXT.put(".m4a", "audio/mp4");
        MEDIA_EXT.put(".aac", "audio/aac");
        MEDIA_EXT.put(".opus", "audio/ogg; codecs=opus");
        MEDIA_EXT.put(".ogg", "audio/ogg");
        MEDIA_EXT.put(".flac", "audio/flac");
        MEDIA_EXT.put(".wav", "audio/wav");
        MEDIA_EXT.put(".wma", "audio/x-ms-wma");
        MEDIA_EXT.put(".mp4", "video/mp4");
        MEDIA_EXT.put(".m4v", "video/mp4");
        MEDIA_EXT.put(".webm", "video/webm");
        MEDIA_EXT.put(".mkv", "video/x-matroska");
        MEDIA_EXT.put(".mov", "video/quicktime");
        MEDIA_EXT.put(".avi", "video/x-msvideo");
    }

    final Context ctx;
    final String token = UUID.randomUUID().toString().replace("-", "");
    final File filesDir;
    final Object lock = new Object();

    volatile boolean ready = false;
    volatile boolean running = false;
    volatile boolean stop = false;
    volatile boolean stopped = false;
    volatile String prep = "Starting...";
    volatile String status = "Idle";
    volatile String cur = "", speed = "", eta = "", item = "", browser = "";
    volatile double pct = 0;
    volatile int done = 0, total = 0;
    volatile String ytdlpVer = "", chk = "";
    volatile String updVer = "", updUrl = "";
    volatile boolean plBusy = false, plStop = false;
    volatile String plTitle = "", plErr = "";
    volatile JSONArray plItems = new JSONArray();
    volatile JSONObject infoState = busyState();
    volatile boolean infoStop = false;

    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    final List<String> fails = Collections.synchronizedList(new ArrayList<>());
    final List<String> alts = Collections.synchronizedList(new ArrayList<>());
    final List<String> files = Collections.synchronizedList(new ArrayList<>());
    final java.util.concurrent.ExecutorService exporter = java.util.concurrent.Executors.newSingleThreadExecutor();

    private Runnable quitAction;

    static JSONObject busyState() {
        JSONObject o = new JSONObject();
        try { o.put("busy", false); } catch (Exception ignored) { }
        return o;
    }

    public Backend(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.filesDir = this.ctx.getFilesDir();
    }

    public void setQuitAction(Runnable r) { this.quitAction = r; }

    public void shutdown() {
        stop = true;
        plStop = true;
        keepOff();
        try { exporter.shutdown(); } catch (Throwable ignored) { }
        try { YoutubeDL.getInstance().destroyProcessById("koedl"); } catch (Throwable ignored) { }
        try { YoutubeDL.getInstance().destroyProcessById("koedl-pl"); } catch (Throwable ignored) { }
    }

    // ------------------------------------------------------------------ helpers

    static String str(JSONObject o, String k, String def) {
        if (o == null || !o.has(k) || o.isNull(k)) return def;
        String s = o.optString(k, def);
        return s == null ? def : s;
    }

    static boolean bool(JSONObject o, String k, boolean def) {
        if (o == null || !o.has(k) || o.isNull(k)) return def;
        return o.optBoolean(k, def);
    }

    static int intOf(String v) {
        try { return Integer.parseInt(v.trim()); } catch (Exception e) { return 0; }
    }

    static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (byte x : d) b.append(String.format("%02x", x & 0xff));
            return b.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    static String sanitize(String s) {
        String r = s == null ? "" : s.replaceAll("[\\\\/:*?\"<>|]", "_").replace("%", "%%").trim();
        while (r.endsWith(".")) r = r.substring(0, r.length() - 1);
        return r.isEmpty() ? "Playlist" : r;
    }

    JSONObject readSettings() {
        try {
            File f = new File(filesDir, "settings.json");
            if (!f.exists()) return new JSONObject();
            String t = new String(readAll(f), StandardCharsets.UTF_8);
            return new JSONObject(t);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    String lang() {
        // English is the default on Android.
        return "pt".equals(str(readSettings(), "lang", "en")) ? "pt" : "en";
    }

    String tr(String pt, String en) { return "pt".equals(lang()) ? pt : en; }

    void log(String m) {
        log.add(m);
        while (log.size() > 600) log.remove(0);
    }

    static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            return out.toByteArray();
        }
    }

    void writeText(File f, String text) {
        try {
            File p = f.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            log("write " + f.getName() + ": " + e.getMessage());
        }
    }

    File defaultDlDir() {
        File base = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (base == null) base = new File(filesDir, "Download");
        File d = new File(base, "KoeDL");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    File usableDir(String p) {
        if (p == null) return null;
        p = p.trim();
        if (p.isEmpty()) return null;
        try {
            File f = new File(p);
            if (!f.isAbsolute()) return null;
            if (!f.exists() && !f.mkdirs()) return null;
            if (!f.isDirectory() || !f.canWrite()) return null;
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    File getDl() {
        File d = usableDir(str(readSettings(), "dlDir", ""));
        return d != null ? d : defaultDlDir();
    }

    File dirAudio() { return usableDir(str(readSettings(), "dirAudio", "")); }
    File dirVideo() { return usableDir(str(readSettings(), "dirVideo", "")); }

    List<File> baseDirs() {
        List<File> r = new ArrayList<>();
        addDir(r, getDl());
        addDir(r, dirAudio());
        addDir(r, dirVideo());
        return r;
    }

    static void addDir(List<File> r, File f) {
        if (f == null) return;
        for (File x : r) if (x.getAbsolutePath().equals(f.getAbsolutePath())) return;
        r.add(f);
    }

    List<File> libDirs() {
        List<File> out = new ArrayList<>();
        try {
            File f = new File(filesDir, "library.json");
            if (f.exists()) {
                JSONArray a = new JSONArray(new String(readAll(f), StandardCharsets.UTF_8));
                for (int i = 0; i < a.length(); i++) {
                    String p = a.optString(i, "").trim();
                    if (!p.isEmpty()) addDir(out, new File(p));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    List<File> roots() {
        List<File> r = new ArrayList<>();
        for (File f : baseDirs()) addDir(r, f);
        for (File f : libDirs()) addDir(r, f);
        return r;
    }

    boolean inRoots(File f) {
        try {
            String cp = f.getCanonicalPath();
            for (File r : roots()) {
                String rp = r.getCanonicalPath();
                if (cp.startsWith(rp + File.separator)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    static long getLong(JSONObject o, String k, long def) {
        if (o == null || !o.has(k) || o.isNull(k)) return def;
        return o.optLong(k, def);
    }

    static JSONObject parseObject(String s) {
        try {
            return new JSONObject(s == null ? "{}" : s);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    // ------------------------------------------------------------------ startup

    public void startInit() {
        Thread t = new Thread(() -> {
            try {
                cleanConvIn();
                prep = "Preparando o yt-dlp...";
                YoutubeDL.getInstance().init(ctx);
                try {
                    FFmpeg.getInstance().init(ctx);
                } catch (Throwable e) {
                    log("[ffmpeg] " + e.getMessage());
                }
                try {
                    prep = tr("Atualizando o yt-dlp...", "Updating yt-dlp...");
                    YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel._STABLE);
                } catch (Throwable e) {
                    log("[upd] yt-dlp: " + e.getMessage());
                }
                try {
                    ytdlpVer = YoutubeDL.getInstance().version(ctx);
                } catch (Throwable ignored) {
                }
                ready = true;
                prep = "";
                log("KoeDL " + APPVER + " (Android) pronta. yt-dlp " + ytdlpVer);
                new Thread(() -> checkAppUpdate(false), "koedl-updchk").start();
            } catch (Throwable e) {
                prep = tr("ERRO ao preparar: ", "Setup ERROR: ") + e.getMessage();
                log(prep);
            }
        }, "koedl-init");
        t.start();
    }

    void updateYt() {
        try {
            log(tr("Atualizando yt-dlp...", "Updating yt-dlp..."));
            YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel._STABLE);
            ytdlpVer = YoutubeDL.getInstance().version(ctx);
        } catch (Throwable e) {
            log(tr("(falha ao atualizar: ", "(update failed: ") + e.getMessage() + ")");
        }
    }

    // ------------------------------------------------------------------ API bridge

    static String json(String s) { return s; }

    /** Direct bridge entry point used by the WebView (no local HTTP server). */
    public String api(String method, String rawPath, String bodyText) throws Exception {
        String path = rawPath == null ? "" : rawPath;
        int qi = path.indexOf('?');
        if (qi >= 0) path = path.substring(0, qi);
        method = "POST".equalsIgnoreCase(method) ? "POST" : "GET";
        JSONObject body = parseObject(bodyText);
        if (!path.startsWith("/api/")) path = "/api/" + path;
        switch (path) {
            case "/api/status":
                return json(statusJson().toString());
            case "/api/settings": {
                File sf = new File(filesDir, "settings.json");
                if ("POST".equals(method)) {
                    writeText(sf, bodyText);
                    return json("{}");
                }
                if (sf.exists()) return json(new String(readAll(sf), StandardCharsets.UTF_8));
                // First run on Android: start in English with the Android interface.
                return json("{\"lang\":\"en\",\"ui\":\"neon\"}");
            }
            case "/api/start": {
                synchronized (lock) {
                    if (running) return json(new JSONObject().put("error", tr("Ja existe um download em andamento.", "A download is already running.")).toString());
                    if (!ready) return json(new JSONObject().put("error", tr("Ainda preparando o yt-dlp/ffmpeg. Aguarde alguns instantes.", "Still preparing yt-dlp/ffmpeg. Please wait a moment.")).toString());
                    running = true;
                }
                final JSONObject o = body;
                Thread t = new Thread(() -> runJob(o), "koedl-dl");
                t.start();
                return json("{\"ok\":true}");
            }
            case "/api/stop": {
                stop = true;
                plStop = true;
                infoStop = true;
                try { YoutubeDL.getInstance().destroyProcessById("koedl"); } catch (Throwable ignored) { }
                try { YoutubeDL.getInstance().destroyProcessById("koedl-pl"); } catch (Throwable ignored) { }
                return json("{}");
            }
            case "/api/info": {
                final String u = str(body, "url", "").trim();
                if (!u.isEmpty() && !bool(infoState, "busy", false)) {
                    infoStop = false;
                    infoState = new JSONObject().put("busy", true);
                    Thread t = new Thread(() -> runInfo(u), "koedl-info");
                    t.start();
                }
                return json("{}");
            }
            case "/api/infostate":
                return json(infoState.toString());
            case "/api/pl/load": {
                final String u = str(body, "url", "").trim();
                if (!plBusy && !u.isEmpty()) {
                    plBusy = true;
                    plStop = false;
                    plErr = "";
                    plItems = new JSONArray();
                    plTitle = "";
                    Thread t = new Thread(() -> runPlaylist(u), "koedl-pl");
                    t.start();
                }
                return json("{}");
            }
            case "/api/pl": {
                JSONObject r = new JSONObject();
                r.put("items", plItems);
                r.put("total", plItems.length());
                r.put("title", plTitle);
                r.put("busy", plBusy);
                r.put("err", plErr);
                return json(r.toString());
            }
            case "/api/pl/stop": {
                plStop = true;
                try { YoutubeDL.getInstance().destroyProcessById("koedl-pl"); } catch (Throwable ignored) { }
                return json("{}");
            }
            case "/api/history": {
                File hf = new File(filesDir, "history.json");
                if ("POST".equals(method)) {
                    try {
                        JSONArray cur = new JSONArray();
                        if (hf.exists()) {
                            try { cur = new JSONArray(new String(readAll(hf), StandardCharsets.UTF_8)); } catch (Exception ignored) { }
                        }
                        if (bool(body, "clear", false)) {
                            cur = new JSONArray();
                        } else if (body.has("entry")) {
                            JSONArray n = new JSONArray();
                            n.put(body.get("entry"));
                            for (int i = 0; i < cur.length() && i < 299; i++) n.put(cur.get(i));
                            cur = n;
                        }
                        writeText(hf, cur.toString());
                        return json("{\"ok\":true}");
                    } catch (Exception e) {
                        return json(new JSONObject().put("error", tr("Nao consegui salvar o historico.", "Could not save the history.")).toString());
                    }
                }
                if (hf.exists()) return json(new String(readAll(hf), StandardCharsets.UTF_8));
                return json("[]");
            }
            case "/api/queue": {
                File qf = new File(filesDir, "queue.json");
                if ("POST".equals(method)) {
                    if (bodyText.length() > 2000000) return json(new JSONObject().put("error", "fila grande demais").toString());
                    try {
                        new JSONArray(bodyText);
                        writeText(qf, bodyText);
                        return json("{\"ok\":true}");
                    } catch (Exception e) {
                        return json(new JSONObject().put("error", tr("Nao consegui salvar a fila.", "Could not save the queue.")).toString());
                    }
                }
                if (qf.exists()) return json(new String(readAll(qf), StandardCharsets.UTF_8));
                return json("[]");
            }
            case "/api/library":
                return json(libraryJson().toString());
            case "/api/libdirs":
                return libdirs(method, body);
            case "/api/openfile":
                return openfile(body);
            case "/api/openurl": {
                try {
                    String u = str(body, "url", "");
                    if (u.matches("^https://[^\\s\"]+$")) {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(i);
                    }
                } catch (Exception ignored) {
                }
                return json("{}");
            }
            case "/api/pickfolder": {
                JSONObject r = new JSONObject();
                r.put("busy", false);
                r.put("path", getDl().getAbsolutePath());
                return json(r.toString());
            }
            case "/api/clip":
                return json(new JSONObject().put("text", readClip()).toString());
            case "/api/conv":
                return json(convJson().toString());
            case "/api/conv/start":
                return convStart(method, body);
            case "/api/conv/pick":
                return convPick(method);
            case "/api/conv/del":
                return convDel(body);
            case "/api/conv/clear":
                return convClear();
            case "/api/conv/stop":
                convStop();
                return json("{}");
            case "/api/conv/add":
                return json("{}");
            case "/api/chkupd": {
                chk = "run";
                Thread t = new Thread(() -> checkAppUpdate(true), "koedl-chk");
                t.start();
                return json("{}");
            }
            case "/api/update": {
                if (running) return json(new JSONObject().put("error", tr("Espere o download terminar para atualizar.", "Wait for the download to finish before updating.")).toString());
                Thread t = new Thread(this::updateYt, "koedl-upd");
                t.start();
                return json("{}");
            }
            case "/api/deps":
                return json("[]");
            case "/api/notify":
                notifyApp(body);
                return json("{}");
            case "/api/open":
                return openFolder(body);
            case "/api/winsize":
            case "/api/poweroff":
            case "/api/poweroff/cancel":
                return json("{}");
            case "/api/shortcut":
                return shortcut();
            case "/api/applyupd":
                return applyUpdate();
            case "/api/quit": {
                stop = true;
                plStop = true;
                try { YoutubeDL.getInstance().destroyProcessById("koedl"); } catch (Throwable ignored) { }
                if (quitAction != null) new Handler(Looper.getMainLooper()).post(quitAction);
                return json("{}");
            }
            default:
                return json("{}");
        }
    }

    JSONObject statusJson() {
        JSONObject s = new JSONObject();
        try {
            s.put("appver", APPVER);
            s.put("updavail", updVer == null ? "" : updVer);
            s.put("chk", chk);
            s.put("running", running);
            s.put("ready", ready);
            s.put("prep", prep == null ? "" : prep);
            s.put("note", "");
            JSONObject ver = new JSONObject();
            ver.put("ytdlp", ytdlpVer);
            ver.put("ffmpeg", "ok");
            ver.put("deno", "");
            s.put("ver", ver);
            s.put("status", status);
            s.put("pct", pct);
            s.put("speed", speed);
            s.put("eta", eta);
            s.put("item", item);
            s.put("cur", cur);
            s.put("browser", browser);
            s.put("done", done);
            s.put("total", total);
            s.put("stopped", stopped);
            JSONArray fl = new JSONArray();
            synchronized (files) {
                for (int i = 0; i < files.size() && i < 60; i++) fl.put(files.get(i));
            }
            s.put("files", fl);
            s.put("nfiles", files.size());
            JSONArray lg = new JSONArray();
            synchronized (log) {
                int from = Math.max(0, log.size() - 90);
                for (int i = from; i < log.size(); i++) lg.put(log.get(i));
            }
            s.put("log", lg);
            s.put("fails", new JSONArray(fails));
            s.put("alts", new JSONArray(alts));
        } catch (Exception ignored) {
        }
        return s;
    }

    // ------------------------------------------------------------------ info + playlist

    JSONObject dumpJson(String url, String pid, boolean flat) throws Exception {
        YoutubeDLRequest r = new YoutubeDLRequest(url);
        r.addOption("--ignore-config");
        r.addOption("--no-warnings");
        r.addOption("--no-colors");
        r.addOption("--dump-single-json");
        r.addOption("--socket-timeout", "30");
        if (flat) {
            r.addOption("--flat-playlist");
            r.addOption("--playlist-end", "500");
        }
        YoutubeDLResponse resp = YoutubeDL.getInstance().execute(r, pid);
        String out = resp.getOut() == null ? "" : resp.getOut();
        int a = out.indexOf('{');
        int b = out.lastIndexOf('}');
        if (a < 0 || b <= a) {
            String err = resp.getErr() == null ? "" : resp.getErr();
            throw new Exception(err.isEmpty() ? "sem resposta do yt-dlp" : err);
        }
        return new JSONObject(out.substring(a, b + 1));
    }

    void runInfo(String url) {
        JSONObject st = new JSONObject();
        try {
            st.put("busy", true);
            JSONObject root = dumpJson(url, "koedl-info", true);
            JSONArray ent = root.optJSONArray("entries");
            st.put("title", root.optString("title", ""));
            st.put("count", ent != null ? ent.length() : 1);
            st.put("ex", root.optString("extractor_key", root.optString("extractor", "")));
            st.put("error", "");
        } catch (Exception e) {
            try {
                st.put("error", why(e.getMessage()));
            } catch (Exception ignored) {
            }
        } finally {
            try {
                st.put("busy", false);
            } catch (Exception ignored) {
            }
            infoState = st;
        }
    }

    static String formatDur(long sec) {
        if (sec <= 0) return "";
        long h = sec / 3600, m = (sec % 3600) / 60, s = sec % 60;
        if (h > 0) return h + ":" + String.format(Locale.ROOT, "%02d:%02d", m, s);
        return m + ":" + String.format(Locale.ROOT, "%02d", s);
    }

    static String entryUrl(JSONObject e, String fallback) {
        String u = str(e, "webpage_url", "");
        if (u.isEmpty()) u = str(e, "url", "");
        if (u.startsWith("http")) return u;
        String id = str(e, "id", "");
        if (!id.isEmpty() && id.matches("[\\w-]+")) return "https://www.youtube.com/watch?v=" + id;
        return fallback;
    }

    void runPlaylist(String url) {
        try {
            JSONObject root = dumpJson(url, "koedl-pl", true);
            if (plStop) return;
            String title = str(root, "title", "");
            JSONArray entries = root.optJSONArray("entries");
            JSONArray out = new JSONArray();
            if (entries != null && entries.length() > 0) {
                int idx = 0;
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject e = entries.optJSONObject(i);
                    if (e == null) continue;
                    idx++;
                    String ttl = str(e, "title", "");
                    boolean unavail = bool(e, "unavailable", false) || "[Deleted video]".equals(ttl) || "[Private video]".equals(ttl);
                    JSONObject it = new JSONObject();
                    it.put("idx", idx);
                    it.put("title", ttl.isEmpty() ? str(e, "id", "?") : ttl);
                    it.put("uploader", str(e, "uploader", str(e, "channel", "")));
                    it.put("dur", formatDur(getLong(e, "duration", 0)));
                    it.put("url", entryUrl(e, url));
                    it.put("unavail", unavail);
                    out.put(it);
                }
            } else {
                JSONObject it = new JSONObject();
                it.put("idx", 1);
                it.put("title", title.isEmpty() ? url : title);
                it.put("uploader", str(root, "uploader", str(root, "channel", "")));
                it.put("dur", formatDur(getLong(root, "duration", 0)));
                it.put("url", str(root, "webpage_url", url));
                it.put("unavail", false);
                out.put(it);
            }
            plTitle = title;
            plItems = out;
        } catch (Exception e) {
            if (!plStop) plErr = why(e.getMessage());
        } finally {
            plBusy = false;
        }
    }

    String why(String msg) {
        String m = msg == null ? "" : msg;
        String low = m.toLowerCase(Locale.ROOT);
        boolean pt = "pt".equals(lang());
        if (low.contains("unsupported url")) return pt ? "Link nao reconhecido: cole o endereco da pagina do video ou da musica" : "Unrecognized link: paste the address of the video or music page";
        if (low.contains("will not be supported") || low.contains("not supported")) return pt ? "Este site nao permite download pelo KoeDL" : "This site does not allow downloading through KoeDL";
        if (low.contains("sign in") || low.contains("login required") || low.contains("not a bot") || low.contains("cookies")) return pt ? "Exige login (este site pede conta; cookies de navegador nao existem no Android)" : "Login required (this site needs an account; browser cookies are not available on Android)";
        if (low.contains("copyright") || low.contains("claimed")) return pt ? "Bloqueado por direitos autorais" : "Blocked for copyright";
        if (low.contains("private")) return pt ? "Video privado" : "Private video";
        if (low.contains("removed") || low.contains("deleted")) return pt ? "Removido pelo autor" : "Removed by the uploader";
        if (low.contains("drm")) return pt ? "Protegido por DRM (nao e possivel baixar)" : "DRM-protected (cannot be downloaded)";
        if (low.contains("geo") || low.contains("country")) return pt ? "Bloqueado no seu pais" : "Blocked in your country";
        if (low.contains("404")) return pt ? "Nao encontrado (404)" : "Not found (404)";
        if (low.contains("403")) return pt ? "Acesso negado (403)" : "Access denied (403)";
        if (low.contains("unavailable")) return pt ? "Indisponivel" : "Unavailable";
        if (low.contains("network") || low.contains("timed out") || low.contains("resolve host")) return pt ? "Sem conexao com o site" : "Could not reach the site";
        String first = m.split("\\r?\\n")[0];
        return first.length() > 300 ? first.substring(0, 300) : first;
    }

    // ------------------------------------------------------------------ download

    static class Job {
        String url, kind, label, template, arcKey, itemLabel, title, altPre;
        List<String> extra = new ArrayList<>();
    }

    List<Job> buildJobs(JSONObject o) throws Exception {
        List<Job> jobs = new ArrayList<>();
        String plmode = str(o, "plmode", "name");
        String plTitle = str(o, "plTitle", "");
        String stamp = str(o, "stamp", "");
        if (!stamp.matches("[0-9 :\\-]{8,20}")) stamp = new SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.ROOT).format(new Date());
        boolean addId = bool(o, "addId", false);
        String idp = addId ? " [%(id)s]" : "";
        String mode = str(o, "mode", "links");
        if ("pick".equals(mode)) {
            JSONArray items = o.optJSONArray("items");
            if (items == null) items = new JSONArray();
            String folder = "none".equals(plmode) ? "" : sanitize(plTitle) + ("new".equals(plmode) ? " [" + stamp + "]" : "") + "/";
            int maxIdx = intOf(str(o, "maxIdx", "" + items.length()));
            if (maxIdx < 1) maxIdx = Math.max(1, items.length());
            int width = String.valueOf(maxIdx).length();
            boolean splitType = bool(o, "splitType", false);
            boolean num = bool(o, "num", false);
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                Job jb = new Job();
                jb.url = str(it, "url", "");
                if (jb.url.isEmpty()) continue;
                jb.kind = "v".equals(str(it, "type", "a")) ? "v" : "a";
                jb.title = str(it, "title", "");
                jb.label = jb.title;
                String sub = splitType ? ("v".equals(jb.kind) ? "Videos/" : "Musicas/") : "";
                String pre = num ? String.format(Locale.ROOT, "%0" + width + "d - ", intOf(str(it, "idx", "" + (i + 1)))) : "";
                jb.altPre = folder + sub + pre;
                jb.template = jb.altPre + "%(title)s" + idp + ".%(ext)s";
                jb.extra.add("--no-playlist");
                jb.arcKey = str(o, "plUrl", "");
                jb.itemLabel = (i + 1) + "/" + items.length();
                jobs.add(jb);
            }
        } else {
            JSONArray urls = o.optJSONArray("urls");
            if (urls == null) urls = new JSONArray();
            List<String> list = new ArrayList<>();
            for (int i = 0; i < urls.length(); i++) {
                String u = urls.optString(i, "").trim();
                if (!u.isEmpty()) list.add(u);
            }
            String kind = "v".equals(str(o, "kind", "a")) ? "v" : "a";
            String bd = (bool(o, "batch", false) && list.size() > 1) ? "Lote " + stamp + "/" : "";
            String num = bool(o, "num", false) ? "%(playlist_index&{} - |)s" : "";
            boolean noPl = bool(o, "noPl", false);
            List<String> extra = new ArrayList<>();
            extra.add(noPl ? "--no-playlist" : "--yes-playlist");
            int st = intOf(str(o, "st", ""));
            int en = intOf(str(o, "en", ""));
            if (st > 0) { extra.add("--playlist-start"); extra.add("" + st); }
            if (en > 0) { extra.add("--playlist-end"); extra.add("" + en); }
            String fold = "";
            if (!noPl && !"none".equals(plmode)) {
                fold = "new".equals(plmode) ? "%(playlist_title,playlist_id&{} [" + stamp + "] - |)s" : "%(playlist_title,playlist_id&{} - |)s";
            }
            for (String u : list) {
                Job jb = new Job();
                jb.url = u;
                jb.kind = kind;
                jb.label = u;
                jb.altPre = bd + fold;
                jb.template = bd + fold + num + "%(title)s" + idp + ".%(ext)s";
                jb.extra.addAll(extra);
                jb.arcKey = u;
                jb.itemLabel = "";
                jb.title = "";
                jobs.add(jb);
            }
        }
        return jobs;
    }

    void addFmtArgs(YoutubeDLRequest req, Job jb, JSONObject o) {
        String meta = "";
        if ("v".equals(jb.kind)) {
            String h = str(o, "vq", "best");
            boolean mp4 = !"mkv".equals(str(o, "vcont", "mp4"));
            if (mp4) {
                if ("best".equals(h) || h.isEmpty()) req.addOption("-S", "vcodec:h264,res,acodec:m4a");
                else req.addOption("-S", "res:" + h + ",vcodec:h264,acodec:m4a");
                req.addOption("--merge-output-format", "mp4");
            } else {
                if (!"best".equals(h) && !h.isEmpty()) req.addOption("-S", "res:" + h);
                req.addOption("--merge-output-format", "mkv");
            }
            if (bool(o, "meta", true)) {
                req.addOption("--embed-metadata");
                if (mp4) {
                    req.addOption("--embed-thumbnail");
                    req.addOption("--convert-thumbnails", "jpg");
                }
            }
        } else {
            String f = str(o, "afmt", "mp3");
            String q = str(o, "aq", "0");
            req.addOption("-x");
            req.addOption("--audio-format", f);
            req.addOption("-f", "bestaudio/best");
            boolean lossy = "mp3".equals(f) || "m4a".equals(f) || "opus".equals(f);
            if (lossy && !q.isEmpty() && !("0".equals(q) && !"mp3".equals(f))) req.addOption("--audio-quality", q);
            if (bool(o, "meta", true)) {
                req.addOption("--embed-metadata");
                if ("mp3".equals(f) || "m4a".equals(f)) {
                    req.addOption("--embed-thumbnail");
                    req.addOption("--convert-thumbnails", "jpg");
                }
            }
        }
    }

    Map<String, String> snapshot(List<File> dirs) {
        Map<String, String> m = new HashMap<>();
        for (File d : dirs) scanSnap(d, 0, m);
        return m;
    }

    void scanSnap(File dir, int depth, Map<String, String> m) {
        if (dir == null || depth > 6) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                scanSnap(f, depth + 1, m);
            } else {
                String n = f.getName().toLowerCase(Locale.ROOT);
                int dot = n.lastIndexOf('.');
                if (dot < 0) continue;
                if (!MEDIA_EXT.containsKey(n.substring(dot))) continue;
                m.put(f.getAbsolutePath(), f.length() + ":" + f.lastModified());
            }
        }
    }

    void runJob(JSONObject o) {
        try {
            stop = false;
            stopped = false;
            fails.clear();
            alts.clear();
            log.clear();
            files.clear();
            done = 0;
            pct = 0;
            item = "";
            cur = "";
            speed = "";
            eta = "";
            browser = "";
            status = tr("Iniciando", "Starting");
            keepOn(tr("Baixando...", "Downloading..."));
            List<Job> jobs = buildJobs(o);
            total = jobs.size();
            for (Job jb : jobs) {
                if (stop) break;
                item = jb.itemLabel == null ? "" : jb.itemLabel;
                cur = "";
                pct = 0;
                log("=== " + jb.label);
                boolean fin = false;
                boolean updated = false;
                String err = "";
                try {
                    runOne(jb, o);
                    fin = true;
                } catch (Exception e) {
                    err = e.getMessage() == null ? "" : e.getMessage();
                    String low = err.toLowerCase(Locale.ROOT);
                    if (!updated && (low.contains("unable to extract") || low.contains("nsig") || low.contains("failed to extract"))) {
                        updated = true;
                        log(tr("!!! Extrator desatualizado: atualizando o yt-dlp e tentando de novo...", "!!! Outdated extractor: updating yt-dlp and trying again..."));
                        updateYt();
                        try {
                            runOne(jb, o);
                            fin = true;
                        } catch (Exception e2) {
                            err = e2.getMessage() == null ? "" : e2.getMessage();
                        }
                    }
                    if (!fin && !stop) {
                        String w = why(err);
                        fails.add((jb.title == null || jb.title.isEmpty() ? "" : jb.title + " - ") + w + " - " + jb.url);
                        log("[falha] " + w);
                    }
                }
                done++;
            }
            status = stop ? tr("Parado pelo usuario", "Stopped by the user") : tr("Concluido", "Done");
        } catch (Exception e) {
            log(tr("ERRO interno: ", "Internal ERROR: ") + e.getMessage());
            status = tr("Erro", "Error");
        } finally {
            running = false;
            stopped = stop;
            speed = "";
            eta = "";
            if ("Concluido".equals(status) || "Done".equals(status)) pct = 100;
            if (!cvBusy) keepOff();
        }
    }

    void runOne(Job jb, JSONObject o) throws Exception {
        YoutubeDLRequest req = new YoutubeDLRequest(jb.url);
        req.addOption("--ignore-config");
        req.addOption("--no-colors");
        req.addOption("--newline");
        req.addOption("--windows-filenames");
        req.addOption("--trim-filenames", "120");
        req.addOption("--retries", "10");
        req.addOption("--fragment-retries", "10");
        req.addOption("--extractor-retries", "5");
        int frag = intOf(str(o, "frag", "8"));
        if (frag < 1 || frag > 16) frag = 8;
        req.addOption("--concurrent-fragments", "" + frag);
        req.addOption("--no-mtime");
        req.addOption("--socket-timeout", "30");
        req.addOption("--progress-template", "download:YTLP|%(progress._percent_str)s|%(progress._speed_str)s|%(progress._eta_str)s");
        addFmtArgs(req, jb, o);

        File dl = getDl();
        List<File> targets = new ArrayList<>();
        addDir(targets, dl);
        File da = dirAudio(), dv = dirVideo();
        addDir(targets, da);
        addDir(targets, dv);
        req.addOption("-P", dl.getAbsolutePath());
        if ("v".equals(jb.kind) && dv != null) req.addOption("-P", dv.getAbsolutePath());
        if (!"v".equals(jb.kind) && da != null) req.addOption("-P", da.getAbsolutePath());

        req.addOption("-o", jb.template);
        for (String x : jb.extra) req.addOption(x);
        if (bool(o, "safe", true)) {
            req.addOption("--sleep-interval", "1");
            req.addOption("--max-sleep-interval", "2");
        }
        String rate = str(o, "rate", "");
        if (rate.matches("^\\d+[KkMm]$")) req.addOption("--limit-rate", rate);

        String plmode = str(o, "plmode", "name");
        if (!"new".equals(plmode) && jb.arcKey != null && !jb.arcKey.isEmpty()) {
            String fk = "v".equals(jb.kind)
                    ? "v|" + str(o, "vcont", "mp4") + "|" + str(o, "vq", "best")
                    : "a|" + str(o, "afmt", "mp3") + "|" + str(o, "aq", "0");
            File arcDir = new File(filesDir, "archives");
            if (!arcDir.exists()) arcDir.mkdirs();
            File ar = new File(arcDir, md5(jb.arcKey + "|" + fk) + ".txt");
            if (bool(o, "reset", false)) ar.delete();
            req.addOption("--download-archive", ar.getAbsolutePath());
        }

        Map<String, String> before = snapshot(targets);
        status = tr("Baixando", "Downloading");
        try {
            YoutubeDL.getInstance().execute(req, "koedl", (progress, etaInSeconds, line) -> {
                onProgress(progress, etaInSeconds == null ? 0 : etaInSeconds, line);
                return Unit.INSTANCE;
            });
        } finally {
            Map<String, String> after = snapshot(targets);
            for (Map.Entry<String, String> e : after.entrySet()) {
                if (!e.getValue().equals(before.get(e.getKey()))) {
                    if (!files.contains(e.getKey())) {
                        files.add(e.getKey());
                        cur = new File(e.getKey()).getName();
                        log("[ok] " + cur);
                        publishAsync(new File(e.getKey()));
                    }
                }
            }
        }
    }

    /** Copies a finished media file into the public Music/Movies folder without blocking the next download. */
    void publishAsync(final File f) {
        try {
            exporter.submit(() -> publish(f));
        } catch (Throwable e) {
            publish(f);
        }
    }

    /** Copies a finished media file into the public Music/Movies folder (Android 10+). */
    void publish(File f) {
        if (Build.VERSION.SDK_INT < 29 || f == null || !f.isFile()) return;
        try {
            String name = f.getName();
            String low = name.toLowerCase(Locale.ROOT);
            int dot = low.lastIndexOf('.');
            if (dot < 0) return;
            String ext = low.substring(dot);
            String mt = MEDIA_EXT.get(ext);
            if (mt == null) return;
            boolean video = mt.startsWith("video/");
            String rel = (video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_MUSIC) + "/KoeDL";
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mt.split(";")[0].trim());
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri coll = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            Uri uri = ctx.getContentResolver().insert(coll, cv);
            if (uri == null) return;
            try (InputStream in = new FileInputStream(f); OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
                if (out == null) return;
                byte[] b = new byte[65536];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
            }
            cv.clear();
            cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, cv, null, null);
        } catch (Exception e) {
            log("export: " + e.getMessage());
        }
    }

    static final Pattern PCT = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)%");
    static final Pattern SPD = Pattern.compile("([0-9]+(?:\\.[0-9]+)?\\s*[KMG]i?B/s)");
    static final Pattern ETAP = Pattern.compile("ETA\\s+([0-9:]+)");

    void onProgress(Float progress, long etaSec, String line) {
        try {
            if (line != null) {
                if (line.contains("YTLP|")) {
                    String[] p = line.split("\\|", -1);
                    if (p.length >= 4) {
                        String pc = p[1].replace("%", "").trim();
                        try {
                            if (!pc.isEmpty() && !pc.equalsIgnoreCase("NA")) pct = Double.parseDouble(pc);
                        } catch (Exception ignored) { }
                        String sp = p[2].trim();
                        if (!sp.isEmpty() && !"NA".equalsIgnoreCase(sp) && !"Unknown".equalsIgnoreCase(sp)) speed = sp;
                        String et = p[3].trim();
                        if (!et.isEmpty() && !"NA".equalsIgnoreCase(et) && !"Unknown".equalsIgnoreCase(et)) eta = et;
                    }
                } else if (line.startsWith("[download]")) {
                    Matcher m = PCT.matcher(line);
                    if (m.find()) {
                        try { pct = Double.parseDouble(m.group(1)); } catch (Exception ignored) { }
                    }
                    Matcher s = SPD.matcher(line);
                    if (s.find()) speed = s.group(1).replaceAll("\\s+", " ");
                    Matcher e = ETAP.matcher(line);
                    if (e.find()) eta = e.group(1);
                }
                if (line.contains("Destination:")) {
                    String d = line.substring(line.indexOf("Destination:") + 12).trim();
                    d = d.replace("\"", "");
                    cur = new File(d).getName();
                } else if (line.contains("Merging formats into")) {
                    String d = line.substring(line.indexOf("Merging formats into") + 21).trim().replace("\"", "");
                    cur = new File(d).getName();
                } else if (line.contains("has already been downloaded") || line.contains("has already been recorded")) {
                    log("[ok] " + line.trim());
                }
            }
            if (progress != null && progress >= 0) {
                double np = progress > 1.5 ? progress : progress * 100.0;
                if (np >= 0 && np <= 100) pct = np;
            }
            if (etaSec > 0) eta = formatDur(etaSec);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ library + folders

    JSONArray libraryJson() {
        Map<String, JSONObject> seen = new LinkedHashMap<>();
        for (File r : roots()) {
            if (!r.isDirectory()) continue;
            walkLib(r, r, 0, seen);
        }
        List<JSONObject> all = new ArrayList<>(seen.values());
        Collections.sort(all, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                return str(b, "t", "").compareTo(str(a, "t", ""));
            }
        });
        JSONArray out = new JSONArray();
        for (int i = 0; i < all.size() && i < 5000; i++) out.put(all.get(i));
        return out;
    }

    void walkLib(File dir, File root, int depth, Map<String, JSONObject> seen) {
        if (depth > 6) return;
        File[] list;
        try { list = dir.listFiles(); } catch (Exception e) { return; }
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                walkLib(f, root, depth + 1, seen);
                continue;
            }
            String name = f.getName();
            int dot = name.lastIndexOf('.');
            if (dot < 0) continue;
            String ext = name.substring(dot).toLowerCase(Locale.ROOT);
            if (!MEDIA_EXT.containsKey(ext)) continue;
            String p = f.getAbsolutePath();
            if (seen.containsKey(p)) continue;
            try {
                JSONObject it = new JSONObject();
                it.put("p", p);
                it.put("n", name.substring(0, dot));
                it.put("k", ext.equals(".mp3") || ext.equals(".m4a") || ext.equals(".opus") || ext.equals(".ogg") || ext.equals(".flac") || ext.equals(".wav") || ext.equals(".aac") || ext.equals(".wma") ? "a" : "v");
                it.put("s", f.length());
                it.put("t", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).format(new Date(f.lastModified())));
                String dn = dir.getName();
                try {
                    if (dir.getCanonicalPath().equals(root.getCanonicalPath())) dn = "";
                } catch (Exception ignored) { }
                it.put("d", dn);
                seen.put(p, it);
            } catch (Exception ignored) {
            }
        }
    }

    String libdirs(String method, JSONObject body) throws Exception {
        File lf = new File(filesDir, "library.json");
        if ("POST".equals(method)) {
            JSONArray in = body.optJSONArray("dirs");
            JSONArray ok = new JSONArray();
            JSONArray bad = new JSONArray();
            if (in != null) {
                for (int i = 0; i < in.length(); i++) {
                    String d = in.optString(i, "").trim();
                    if (d.isEmpty()) continue;
                    try {
                        File f = new File(d);
                        if (!f.isAbsolute() || !f.isDirectory()) { bad.put(d); continue; }
                        String cp = f.getCanonicalPath();
                        if (cp.equals("/")) { bad.put(d); continue; }
                        boolean dup = false;
                        for (int k = 0; k < ok.length(); k++) if (ok.optString(k, "").equalsIgnoreCase(cp)) dup = true;
                        if (!dup) ok.put(cp);
                    } catch (Exception e) {
                        bad.put(d);
                    }
                }
            }
            writeText(lf, ok.toString());
            JSONObject r = new JSONObject();
            r.put("ok", true);
            r.put("dirs", ok);
            r.put("bad", bad);
            return json(r.toString());
        }
        JSONArray dirs = new JSONArray();
        for (File f : libDirs()) {
            JSONObject o = new JSONObject();
            o.put("p", f.getAbsolutePath());
            o.put("ok", f.isDirectory());
            dirs.put(o);
        }
        JSONArray base = new JSONArray();
        base.put(getDl().getAbsolutePath());
        File da = dirAudio(), dv = dirVideo();
        if (da != null) base.put(da.getAbsolutePath());
        if (dv != null) base.put(dv.getAbsolutePath());
        JSONObject r = new JSONObject();
        r.put("dirs", dirs);
        r.put("base", base);
        return json(r.toString());
    }

    // ------------------------------------------------------------------ converter (FFmpeg)

    volatile boolean cvBusy = false, cvStop = false, cvPickBusy = false;
    volatile String cvCur = "", cvErr = "";
    volatile int cvPct = 0, cvN = 0;
    final List<JSONObject> cvItems = Collections.synchronizedList(new ArrayList<JSONObject>());
    volatile Process cvProc;
    private Runnable pickAction;

    public void setPickAction(Runnable r) { this.pickAction = r; }

    File convInDir() {
        File d = new File(filesDir, "conv_in");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    void cleanConvIn() {
        try {
            File[] l = convInDir().listFiles();
            if (l != null) for (File f : l) if (f.isFile()) f.delete();
        } catch (Exception ignored) { }
    }

    JSONObject convJson() {
        JSONObject r = new JSONObject();
        try {
            r.put("busy", cvBusy);
            r.put("err", cvErr);
            r.put("cur", cvCur);
            r.put("pct", cvPct);
            r.put("n", cvN);
            r.put("pick", cvPickBusy);
            JSONArray a = new JSONArray();
            synchronized (cvItems) {
                for (int i = 0; i < cvItems.size(); i++) {
                    JSONObject it = cvItems.get(i);
                    JSONObject c = new JSONObject();
                    for (String k : new String[]{"name", "dir", "path", "dur", "size", "status", "pct", "out", "msg"}) {
                        if (it.has(k)) c.put(k, it.get(k));
                    }
                    a.put(c);
                }
            }
            r.put("items", a);
        } catch (Exception ignored) { }
        return r;
    }

    String convPick(String method) {
        try {
            if (!"POST".equals(method)) return json(new JSONObject().put("busy", cvPickBusy).toString());
            if (cvPickBusy) return json(new JSONObject().put("busy", true).toString());
            if (pickAction == null) return json(new JSONObject().put("error", tr("Seletor de arquivos indisponivel.", "File picker unavailable.")).toString());
            cvPickBusy = true;
            cvErr = "";
            new Handler(Looper.getMainLooper()).post(pickAction);
            return json(new JSONObject().put("busy", true).toString());
        } catch (Exception e) {
            return json("{\"busy\":false}");
        }
    }

    /** Called by MainActivity with the URIs picked in the system file picker. */
    public void addConvUris(List<Uri> uris) {
        try {
            for (Uri u : uris) {
                if (u == null) continue;
                String name = "audio";
                try {
                    android.database.Cursor c = ctx.getContentResolver().query(u, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null);
                    if (c != null) {
                        if (c.moveToFirst()) {
                            int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                            if (idx >= 0) {
                                String n = c.getString(idx);
                                if (n != null && !n.trim().isEmpty()) name = n.trim();
                            }
                        }
                        c.close();
                    }
                } catch (Exception ignored) { }
                name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
                if (name.isEmpty()) name = "audio";
                boolean dup = false;
                synchronized (cvItems) {
                    for (JSONObject it : cvItems) if (name.equals(it.optString("name", ""))) { dup = true; break; }
                }
                if (dup) continue;
                int dot = name.lastIndexOf('.');
                File dest = new File(convInDir(), UUID.randomUUID().toString().replace("-", "") + (dot > 0 ? name.substring(dot) : ""));
                InputStream in = null;
                FileOutputStream out = null;
                try {
                    in = ctx.getContentResolver().openInputStream(u);
                    if (in == null) continue;
                    out = new FileOutputStream(dest);
                    byte[] b = new byte[65536];
                    int n;
                    while ((n = in.read(b)) > 0) out.write(b, 0, n);
                } catch (Exception e) {
                    dest.delete();
                    cvErr = String.valueOf(e.getMessage());
                    continue;
                } finally {
                    try { if (in != null) in.close(); } catch (Exception ignored) { }
                    try { if (out != null) out.close(); } catch (Exception ignored) { }
                }
                try { FFmpeg.getInstance().init(ctx); } catch (Throwable ignored) { }
                double dur = probeDur(dest);
                JSONObject it = new JSONObject();
                it.put("name", name);
                it.put("dir", "");
                it.put("path", dest.getAbsolutePath());
                it.put("dur", dur);
                it.put("size", dest.length());
                it.put("status", "wait");
                it.put("pct", 0);
                it.put("out", "");
                it.put("msg", "");
                cvItems.add(it);
            }
        } catch (Exception e) {
            cvErr = String.valueOf(e.getMessage());
        } finally {
            cvPickBusy = false;
        }
    }

    public void convPickCancel(String msg) {
        if (msg != null && !msg.isEmpty()) cvErr = msg;
        cvPickBusy = false;
    }

    String ffBin(boolean probe) {
        File dir = new File(ctx.getApplicationInfo().nativeLibraryDir);
        File f = new File(dir, probe ? "libffprobe.so" : "libffmpeg.so");
        return f.getAbsolutePath();
    }

    ProcessBuilder ffProcess(List<String> args) {
        ProcessBuilder pb = new ProcessBuilder(args);
        Map<String, String> env = pb.environment();
        String libDir = new File(ctx.getNoBackupFilesDir(), "youtubedl-android/packages/ffmpeg/usr/lib").getAbsolutePath();
        String old = env.get("LD_LIBRARY_PATH");
        env.put("LD_LIBRARY_PATH", libDir + (old != null && !old.isEmpty() ? ":" + old : ""));
        return pb;
    }

    double probeDur(File f) {
        try {
            List<String> a = new ArrayList<>();
            a.add(ffBin(true));
            a.add("-v"); a.add("error");
            a.add("-show_entries"); a.add("format=duration");
            a.add("-of"); a.add("default=nw=1:nk=1");
            a.add(f.getAbsolutePath());
            Process p = ffProcess(a).redirectErrorStream(true).start();
            String out = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8).trim();
            p.waitFor();
            double d = Double.parseDouble(out.split("\\s+")[0]);
            return d > 0 ? d : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        return out.toByteArray();
    }

    String convStart(String method, JSONObject body) throws Exception {
        if (!"POST".equals(method)) return json("{}");
        if (cvBusy) return json(new JSONObject().put("error", tr("Ja existe uma conversao em andamento.", "A conversion is already running.")).toString());
        int waiting = 0;
        synchronized (cvItems) { for (JSONObject it : cvItems) if ("wait".equals(it.optString("status", ""))) waiting++; }
        if (waiting == 0) return json(new JSONObject().put("error", tr("Escolha pelo menos um video/audio para converter.", "Pick at least one video/audio file to convert.")).toString());
        String fmt = str(body, "fmt", "mp3");
        if (!fmt.matches("mp3|m4a|opus|flac|wav")) fmt = "mp3";
        String q = str(body, "q", "192");
        if (!q.matches("128|192|256|320")) q = "192";
        File dest = usableDir(str(body, "dest", ""));
        if (dest == null) dest = getDl();
        final String fFmt = fmt, fQ = q;
        final File fDest = dest;
        final boolean del = bool(body, "del", false);
        cvBusy = true;
        cvStop = false;
        cvErr = "";
        cvPct = 0;
        Thread t = new Thread(() -> runConvert(fFmt, fQ, fDest, del), "koedl-conv");
        t.start();
        return json("{\"ok\":true}");
    }

    void runConvert(String fmt, String q, File dest, boolean del) {
        try {
            try { FFmpeg.getInstance().init(ctx); } catch (Throwable ignored) { }
            List<JSONObject> todo = new ArrayList<>();
            synchronized (cvItems) {
                for (JSONObject it : cvItems) if ("wait".equals(it.optString("status", ""))) todo.add(it);
            }
            cvN = todo.size();
            keepOn(tr("Convertendo...", "Converting..."));
            for (JSONObject it : todo) {
                if (cvStop) break;
                String name = it.optString("name", "audio");
                String srcPath = it.optString("path", "");
                try {
                    it.put("status", "run");
                    it.put("pct", 0);
                    it.put("msg", "");
                    cvCur = name;
                    cvPct = 0;
                    File src = new File(srcPath);
                    if (!src.isFile()) {
                        it.put("status", "err");
                        it.put("msg", tr("arquivo nao encontrado", "file not found"));
                        continue;
                    }
                    if (!dest.exists()) dest.mkdirs();
                    String base = name;
                    int dot = base.lastIndexOf('.');
                    if (dot > 0) base = base.substring(0, dot);
                    if (base.trim().isEmpty()) base = "audio";
                    File outF = freeFile(dest, base, fmt);
                    it.put("out", outF.getAbsolutePath());
                    double dur = it.optDouble("dur", 0);
                    if (dur <= 0) {
                        dur = probeDur(src);
                        it.put("dur", dur);
                    }
                    List<String> a = new ArrayList<>();
                    a.add(ffBin(false));
                    a.add("-hide_banner"); a.add("-nostdin"); a.add("-y"); a.add("-loglevel"); a.add("error");
                    a.add("-progress"); a.add("pipe:1");
                    a.add("-i"); a.add(src.getAbsolutePath());
                    a.add("-vn"); a.add("-map"); a.add("0:a:0");
                    switch (fmt) {
                        case "m4a":
                            a.add("-c:a"); a.add("aac"); a.add("-b:a"); a.add(q + "k"); a.add("-movflags"); a.add("+faststart"); a.add("-map_metadata"); a.add("0");
                            break;
                        case "opus":
                            a.add("-c:a"); a.add("libopus"); a.add("-b:a"); a.add(q + "k"); a.add("-map_metadata"); a.add("0");
                            break;
                        case "flac":
                            a.add("-c:a"); a.add("flac"); a.add("-compression_level"); a.add("5"); a.add("-map_metadata"); a.add("0");
                            break;
                        case "wav":
                            a.add("-c:a"); a.add("pcm_s16le");
                            break;
                        default:
                            a.add("-c:a"); a.add("libmp3lame"); a.add("-b:a"); a.add(q + "k"); a.add("-id3v2_version"); a.add("3"); a.add("-map_metadata"); a.add("0");
                            break;
                    }
                    a.add(outF.getAbsolutePath());
                    ProcessBuilder pb = ffProcess(a);
                    pb.redirectErrorStream(false);
                    final Process p = pb.start();
                    cvProc = p;
                    final StringBuilder errBuf = new StringBuilder();
                    Thread errT = new Thread(() -> {
                        try (InputStream es = p.getErrorStream()) {
                            byte[] b = new byte[4096];
                            int n;
                            while ((n = es.read(b)) > 0) {
                                if (errBuf.length() < 8000) errBuf.append(new String(b, 0, n, StandardCharsets.UTF_8));
                            }
                        } catch (Exception ignored) { }
                    }, "koedl-conv-err");
                    errT.start();
                    final double fdur = dur;
                    try (InputStream is = p.getInputStream()) {
                        StringBuilder line = new StringBuilder();
                        int ch;
                        while ((ch = is.read()) >= 0) {
                            if (ch == '\n' || ch == '\r') {
                                String ln = line.toString();
                                line.setLength(0);
                                if (ln.startsWith("out_time_us=")) {
                                    try {
                                        long us = Long.parseLong(ln.substring(12).trim());
                                        if (fdur > 0) {
                                            int pc = (int) Math.min(99, Math.round(us / 1000000.0 / fdur * 100));
                                            if (pc > cvPct) { cvPct = pc; it.put("pct", pc); }
                                        }
                                    } catch (Exception ignored) { }
                                }
                            } else if (line.length() < 512) {
                                line.append((char) ch);
                            }
                        }
                    } catch (Exception ignored) { }
                    try { p.waitFor(); } catch (Exception ignored) { }
                    errT.join(2000);
                    cvProc = null;
                    cvPct = 0;
                    if (cvStop) {
                        outF.delete();
                        it.put("status", "wait");
                        it.put("pct", 0);
                        break;
                    }
                    if (outF.isFile() && outF.length() > 0) {
                        it.put("status", "done");
                        it.put("pct", 100);
                        it.put("size", outF.length());
                        if (del && inConvIn(src)) src.delete();
                        log("[conv] " + name + " -> " + outF.getName());
                        publish(outF);
                    } else {
                        it.put("status", "err");
                        String em = errBuf.toString().trim();
                        if (em.isEmpty()) em = tr("falha ao converter", "conversion failed");
                        else {
                            String[] lines = em.split("\\r?\\n");
                            em = lines[lines.length - 1].trim();
                        }
                        it.put("msg", em);
                    }
                } catch (Exception e) {
                    it.put("status", "err");
                    it.put("msg", String.valueOf(e.getMessage()));
                }
            }
        } catch (Throwable e) {
            cvErr = String.valueOf(e.getMessage());
        } finally {
            cvProc = null;
            cvBusy = false;
            cvCur = "";
            cvPct = 0;
            cvStop = false;
            if (!running) keepOff();
        }
    }

    boolean inConvIn(File f) {
        try {
            String p = f.getCanonicalPath();
            String d = convInDir().getCanonicalPath();
            return p.startsWith(d + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    static File freeFile(File dir, String base, String ext) {
        File f = new File(dir, base + "." + ext);
        int n = 1;
        while (f.exists()) { n++; f = new File(dir, base + " (" + n + ")." + ext); }
        return f;
    }

    String convDel(JSONObject body) {
        try {
            int i = intOf(str(body, "i", "-1"));
            synchronized (cvItems) {
                if (i >= 0 && i < cvItems.size()) {
                    JSONObject it = cvItems.get(i);
                    if (!"run".equals(it.optString("status", ""))) {
                        cvItems.remove(i);
                        File f = new File(it.optString("path", ""));
                        if (inConvIn(f)) f.delete();
                    }
                }
            }
        } catch (Exception ignored) { }
        return json("{\"ok\":true}");
    }

    String convClear() {
        try {
            synchronized (cvItems) {
                List<JSONObject> rm = new ArrayList<>();
                for (JSONObject it : cvItems) {
                    String st = it.optString("status", "");
                    if ("done".equals(st) || "err".equals(st)) rm.add(it);
                }
                for (JSONObject it : rm) {
                    cvItems.remove(it);
                    File f = new File(it.optString("path", ""));
                    if (inConvIn(f)) f.delete();
                }
            }
        } catch (Exception ignored) { }
        return json("{\"ok\":true}");
    }

    void convStop() {
        cvStop = true;
        Process p = cvProc;
        if (p != null) {
            try { p.destroy(); } catch (Throwable ignored) { }
            try { p.destroyForcibly(); } catch (Throwable ignored) { }
        }
    }

    // ------------------------------------------------------------------ media + open

    static String sniff(File f) {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            byte[] b = new byte[16];
            int n = raf.read(b);
            if (n < 4) return "";
            String s = new String(b, 0, n, StandardCharsets.ISO_8859_1);
            if (s.startsWith("ID3")) return "audio/mpeg";
            if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0) return "audio/mpeg";
            if (s.startsWith("fLaC")) return "audio/flac";
            if (s.startsWith("OggS")) return "audio/ogg";
            if (s.startsWith("RIFF") && n >= 12 && s.substring(8, 12).equals("WAVE")) return "audio/wav";
        } catch (Exception ignored) {
        }
        return "";
    }

    /** Streams a library file to the WebView media player (Range supported). */
    public WebResourceResponse mediaWeb(String p, String rng) {
        try {
            if (p == null || p.isEmpty()) return webStatus(404, "Not Found", null);
            File f = new File(p);
            if (!f.isFile() || !inRoots(f)) return webStatus(404, "Not Found", null);
            String name = f.getName().toLowerCase(Locale.ROOT);
            int dot = name.lastIndexOf('.');
            if (dot < 0) return webStatus(404, "Not Found", null);
            String ext = name.substring(dot);
            String mt = MEDIA_EXT.get(ext);
            if (mt == null) return webStatus(404, "Not Found", null);
            String sn = sniff(f);
            if (!sn.isEmpty()) mt = sn;
            mt = mt.split(";")[0].trim();
            long len = f.length();
            long st = 0, en = len - 1;
            boolean part = false;
            String rg = rng;
            if (rg != null) {
                Matcher m = Pattern.compile("^bytes=(\\d*)-(\\d*)$").matcher(rg.trim());
                if (m.matches()) {
                    part = true;
                    if (!m.group(1).isEmpty()) {
                        st = Long.parseLong(m.group(1));
                        if (!m.group(2).isEmpty()) en = Long.parseLong(m.group(2));
                    } else if (!m.group(2).isEmpty()) {
                        long suffix = Long.parseLong(m.group(2));
                        st = Math.max(0, len - suffix);
                    }
                }
            }
            if (en >= len) en = len - 1;
            if (len == 0 || st >= len || st > en) {
                Map<String, String> h = new HashMap<>();
                h.put("Content-Range", "bytes */" + len);
                return new WebResourceResponse("text/plain", null, 416, "Range Not Satisfiable", h, new ByteArrayInputStream(new byte[0]));
            }
            Map<String, String> h = new HashMap<>();
            h.put("Accept-Ranges", "bytes");
            h.put("Content-Length", String.valueOf(en - st + 1));
            h.put("Cache-Control", "no-store");
            int status = 200;
            String reason = "OK";
            if (part) {
                status = 206;
                reason = "Partial Content";
                h.put("Content-Range", "bytes " + st + "-" + en + "/" + len);
            }
            return new WebResourceResponse(mt, null, status, reason, h, new RangeStream(f, st, en - st + 1));
        } catch (Exception e) {
            return webStatus(404, "Not Found", null);
        }
    }

    static WebResourceResponse webStatus(int code, String reason, Map<String, String> headers) {
        if (headers == null) headers = new HashMap<>();
        return new WebResourceResponse("text/plain", null, code, reason, headers, new ByteArrayInputStream(new byte[0]));
    }

    static class RangeStream extends InputStream {
        private final RandomAccessFile raf;
        private long left;

        RangeStream(File f, long offset, long length) throws IOException {
            this.raf = new RandomAccessFile(f, "r");
            this.raf.seek(offset);
            this.left = length;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int b = raf.read();
            if (b >= 0) left--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = raf.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }

        @Override
        public void close() throws IOException { raf.close(); }
    }

    // ------------------------------------------------------------------ android extras

    /** Keeps the download/conversion running while the app is in the background. */
    void keepOn(String text) {
        try {
            Intent i = new Intent(ctx, KeepService.class);
            i.putExtra("text", text == null ? "" : text);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
        } catch (Throwable ignored) { }
    }

    void keepOff() {
        try { ctx.stopService(new Intent(ctx, KeepService.class)); } catch (Throwable ignored) { }
    }

    String readClip() {
        final String[] out = {""};
        try {
            Runnable r = () -> {
                try {
                    ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null && cm.hasPrimaryClip()) {
                        ClipData cd = cm.getPrimaryClip();
                        if (cd != null && cd.getItemCount() > 0) {
                            CharSequence cs = cd.getItemAt(0).coerceToText(ctx);
                            String s = cs == null ? "" : cs.toString().trim();
                            if (s.matches("^https?://\\S+$") && s.length() < 2000) out[0] = s;
                        }
                    }
                } catch (Throwable ignored) { }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                r.run();
            } else {
                CountDownLatch l = new CountDownLatch(1);
                new Handler(Looper.getMainLooper()).post(() -> { r.run(); l.countDown(); });
                l.await(1500, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable ignored) { }
        return out[0];
    }

    void notifyApp(JSONObject b) {
        try {
            String title = str(b, "title", "KoeDL");
            String text = str(b, "text", "");
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            String ch = "koedl";
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(ch, "KoeDL", NotificationManager.IMPORTANCE_DEFAULT));
            }
            Intent i = new Intent(ctx, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) fl |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(ctx, 1, i, fl);
            Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(ctx, ch) : new Notification.Builder(ctx);
            nb.setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            nm.notify(1001, nb.build());
        } catch (Throwable e) {
            log("notify: " + e.getMessage());
        }
    }

    String shortcut() {
        try {
            if (Build.VERSION.SDK_INT < 26) {
                return json(new JSONObject().put("msg", tr("Atalho na tela inicial nao e suportado nesta versao do Android.", "Home screen shortcuts are not supported on this Android version.")).toString());
            }
            ShortcutManager sm = (ShortcutManager) ctx.getSystemService(Context.SHORTCUT_SERVICE);
            if (sm == null || !sm.isRequestPinShortcutSupported()) {
                return json(new JSONObject().put("msg", tr("Seu launcher nao permite criar atalhos. O icone do KoeDL ja esta na lista de apps.", "Your launcher does not allow pinning shortcuts. The KoeDL icon is already in the app list.")).toString());
            }
            Intent i = new Intent(ctx, MainActivity.class);
            i.setAction(Intent.ACTION_MAIN);
            ShortcutInfo si = new ShortcutInfo.Builder(ctx, "koedl-pin")
                    .setShortLabel(ctx.getString(R.string.app_name))
                    .setIcon(Icon.createWithResource(ctx, ctx.getApplicationInfo().icon))
                    .setIntent(i)
                    .build();
            Intent pin = sm.createShortcutResultIntent(si);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) fl |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent ok = PendingIntent.getBroadcast(ctx, 0, pin != null ? pin : new Intent(), fl);
            boolean r = sm.requestPinShortcut(si, ok.getIntentSender());
            return json(new JSONObject().put("msg", r
                    ? tr("Atalho do KoeDL enviado para a tela inicial (confirme no aviso do Android).", "KoeDL shortcut sent to the home screen (confirm in the Android prompt).")
                    : tr("Nao foi possivel criar o atalho.", "Could not create the shortcut.")).toString());
        } catch (Throwable e) {
            return "{\"msg\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    String openFolder(JSONObject body) throws Exception {
        try {
            File d = "bin".equals(str(body, "what", "")) ? filesDir : getDl();
            final Uri uri = FileProvider.getUriForFile(ctx, "com.koedl.app.files", d);
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, "resource/folder");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                } catch (Throwable ignored) { }
            });
        } catch (Throwable ignored) { }
        return json("{\"ok\":true}");
    }

    static int cmpVer(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? intOf(x[i]) : 0;
            int q = i < y.length ? intOf(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    /** Checks the GitHub release for a newer APK of the app. */
    void checkAppUpdate(boolean forced) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("https://api.github.com/repos/Andreas-Pinheiro/KoeDL_Media_Downloader/releases/latest").openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "KoeDL");
            c.setRequestProperty("Accept", "application/vnd.github+json");
            int code = c.getResponseCode();
            String body = code == 200 ? new String(readAll(c.getInputStream()), StandardCharsets.UTF_8) : "";
            c.disconnect();
            JSONObject rel = new JSONObject(body);
            String tag = rel.optString("tag_name", "").trim().replaceFirst("^[vV]", "");
            String url = "";
            JSONArray assets = rel.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a == null) continue;
                    String n = a.optString("name", "");
                    if (n.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                        url = a.optString("browser_download_url", "");
                        break;
                    }
                }
            }
            if (tag.matches("\\d+(\\.\\d+){1,3}") && cmpVer(tag, APPVER) > 0 && !url.isEmpty()) {
                updVer = tag;
                updUrl = url;
                chk = "new";
                log(tr("Ha uma versao nova do KoeDL: " + tag + " (voce usa a " + APPVER + ").", "A new KoeDL version is available: " + tag + " (you have " + APPVER + ")."));
            } else {
                updVer = "";
                updUrl = "";
                chk = forced ? "same" : "";
            }
        } catch (Throwable e) {
            log("[upd] " + e.getMessage());
            chk = forced ? "err" : ("new".equals(chk) ? "new" : "");
        }
    }

    volatile boolean updBusy = false;

    String applyUpdate() throws Exception {
        String url = updUrl == null ? "" : updUrl.trim();
        if (url.isEmpty()) {
            return json(new JSONObject().put("error", tr("Nao ha atualizacao pronta. Verifique atualizacoes primeiro.", "No update is ready. Check for updates first.")).toString());
        }
        if (updBusy) return json("{\"ok\":true}");
        updBusy = true;
        final String u = url;
        final String ver = updVer == null || updVer.isEmpty() ? "new" : updVer;
        // Download runs in the background so the interface does not freeze while the APK arrives.
        new Thread(() -> {
            try {
                File dir = new File(ctx.getCacheDir(), "upd");
                if (!dir.exists()) dir.mkdirs();
                File apk = new File(dir, "KoeDL-" + ver + ".apk");
                if (!apk.isFile() || apk.length() == 0) {
                    HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(120000);
                    c.setInstanceFollowRedirects(true);
                    c.setRequestProperty("User-Agent", "KoeDL");
                    if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
                    File part = new File(apk.getAbsolutePath() + ".part");
                    try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                        byte[] b = new byte[65536];
                        int n;
                        while ((n = in.read(b)) > 0) out.write(b, 0, n);
                    }
                    c.disconnect();
                    if (!part.renameTo(apk)) throw new Exception(tr("falha ao salvar o arquivo", "failed to save the file"));
                }
                final Uri uri = FileProvider.getUriForFile(ctx, "com.koedl.app.files", apk);
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW);
                        i.setDataAndType(uri, "application/vnd.android.package-archive");
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(i);
                    } catch (Throwable e) {
                        log("[upd] instalador: " + e.getMessage());
                    }
                });
            } catch (Throwable e) {
                log(tr("Nao consegui baixar a atualizacao: ", "Could not download the update: ") + String.valueOf(e.getMessage()));
                chk = "err";
            } finally {
                updBusy = false;
            }
        }, "koedl-apk").start();
        return json("{\"ok\":true}");
    }

    String openfile(JSONObject body) throws Exception {
        String p = str(body, "path", "");
        String md = str(body, "mode", "open");
        File f = new File(p);
        if (!inRoots(f)) return json(new JSONObject().put("error", tr("O arquivo nao esta nas pastas de download nem nas da biblioteca.", "The file is not inside the download or library folders.")).toString());
        if (!f.isFile()) return json(new JSONObject().put("error", tr("Arquivo nao encontrado (foi movido ou apagado?).", "File not found (moved or deleted?).")).toString());
        String name = f.getName().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot) : "";
        String mt = MEDIA_EXT.get(ext);
        if (!"open".equals(md)) return json("{\"ok\":true}");
        if (mt == null) return json(new JSONObject().put("error", tr("Tipo de arquivo nao permitido.", "File type not allowed.")).toString());
        try {
            final Uri uri = FileProvider.getUriForFile(ctx, "com.koedl.app.files", f);
            final String mime = mt.split(";")[0].trim();
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, mime);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                } catch (Exception ignored) {
                }
            });
            return json("{\"ok\":true}");
        } catch (Exception e) {
            return json(new JSONObject().put("error", tr("Nao consegui abrir o arquivo.", "Could not open the file.")).toString());
        }
    }
}
