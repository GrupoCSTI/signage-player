package com.signage.player;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Reproductor de señalización: carga el player.html de tu servidor y guarda los
 * videos/imágenes en el almacenamiento del TV box. Cada archivo se descarga UNA vez
 * (ngrok) y las siguientes reproducciones salen del disco local.
 */
public class MainActivity extends Activity {

    private static final long MAX_AGE_MS = 30L * 24 * 3600 * 1000; // borra archivos sin uso en 30 días

    private WebView web;
    private File mediaDir, playerCache;
    private String host, playerUrl;
    private final Object lock = new Object();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable retry = new Runnable() {
        @Override public void run() { web.loadUrl(playerUrl); }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        playerUrl = BuildConfig.SERVER_URL + "/player.html";
        host = Uri.parse(BuildConfig.SERVER_URL).getHost();
        mediaDir = new File(getFilesDir(), "media");
        mediaDir.mkdirs();
        playerCache = new File(getFilesDir(), "player.html");
        cleanOld();

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return handle(r);
            }
            @Override
            public void onReceivedError(WebView v, int code, String desc, String failingUrl) {
                if (failingUrl != null && failingUrl.startsWith(BuildConfig.SERVER_URL)) scheduleRetry();
            }
            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, android.webkit.WebResourceError e) {
                if (r.isForMainFrame()) scheduleRetry();
            }
        });
        web.loadUrl(playerUrl);
    }

    private void scheduleRetry() {
        ui.removeCallbacks(retry);
        ui.postDelayed(retry, 10000);
    }

    // ---------- Intercepta las peticiones al servidor ----------
    private WebResourceResponse handle(WebResourceRequest r) {
        Uri u = r.getUrl();
        if (!"GET".equals(r.getMethod()) || u.getHost() == null || !u.getHost().equals(host)) return null;
        String p = u.getPath() == null ? "" : u.getPath();
        try {
            if (p.startsWith("/uploads/")) return media(u, r);
            if (p.equals("/player.html")) return page(u);
        } catch (Exception e) { /* si algo falla, WebView hace la petición normal */ }
        return null;
    }

    /** player.html: se pide con el encabezado que evita el aviso de ngrok; si no hay red, usa la última copia. */
    private WebResourceResponse page(Uri u) throws Exception {
        byte[] data = null;
        try {
            HttpURLConnection c = open(u.toString());
            if (c.getResponseCode() == 200) {
                data = readAll(c.getInputStream());
                try (FileOutputStream o = new FileOutputStream(playerCache)) { o.write(data); }
            }
        } catch (Exception e) { /* sin red */ }
        if (data == null && playerCache.exists()) {
            try (FileInputStream in = new FileInputStream(playerCache)) { data = readAll(in); }
        }
        if (data == null) return null;
        return new WebResourceResponse("text/html", "UTF-8", new ByteArrayInputStream(data));
    }

    /** Videos e imágenes: descarga una vez, sirve desde disco (con soporte de Range para el video). */
    private WebResourceResponse media(Uri u, WebResourceRequest r) throws Exception {
        String name = u.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains("..")) return null;
        File f = ensureCached(u.toString(), name);
        if (f == null) return null;
        String range = null;
        for (Map.Entry<String, String> h : r.getRequestHeaders().entrySet()) {
            if ("range".equalsIgnoreCase(h.getKey())) range = h.getValue();
        }
        return serve(f, mime(name), range);
    }

    private File ensureCached(String url, String name) {
        File f = new File(mediaDir, name);
        if (f.exists() && f.length() > 0) { f.setLastModified(System.currentTimeMillis()); return f; }
        synchronized (lock) {
            if (f.exists() && f.length() > 0) return f;
            File tmp = new File(mediaDir, name + ".part");
            try {
                HttpURLConnection c = open(url);
                if (c.getResponseCode() != 200) return null;
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                return tmp.renameTo(f) ? f : null;
            } catch (Exception e) {
                tmp.delete();
                return null;
            }
        }
    }

    private WebResourceResponse serve(File f, String mime, String range) throws Exception {
        long len = f.length();
        Map<String, String> h = new HashMap<>();
        h.put("Accept-Ranges", "bytes");
        h.put("Access-Control-Allow-Origin", "*");
        if (range != null && range.startsWith("bytes=")) {
            String[] p = range.substring(6).split("-", 2);
            long start, end;
            if (p[0].isEmpty()) {                       // bytes=-N (últimos N)
                long n = Long.parseLong(p[1]);
                start = Math.max(0, len - n);
                end = len - 1;
            } else {
                start = Long.parseLong(p[0]);
                end = (p.length > 1 && !p[1].isEmpty()) ? Long.parseLong(p[1]) : len - 1;
            }
            if (end >= len) end = len - 1;
            if (start > end) {
                h.put("Content-Range", "bytes */" + len);
                return new WebResourceResponse(mime, null, 416, "Range Not Satisfiable", h,
                        new ByteArrayInputStream(new byte[0]));
            }
            h.put("Content-Range", "bytes " + start + "-" + end + "/" + len);
            h.put("Content-Length", String.valueOf(end - start + 1));
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            raf.seek(start);
            return new WebResourceResponse(mime, null, 206, "Partial Content", h,
                    new RangeStream(raf, end - start + 1));
        }
        h.put("Content-Length", String.valueOf(len));
        return new WebResourceResponse(mime, null, 200, "OK", h, new FileInputStream(f));
    }

    private static class RangeStream extends InputStream {
        private final RandomAccessFile raf;
        private long left;
        RangeStream(RandomAccessFile raf, long left) { this.raf = raf; this.left = left; }
        @Override public int read() throws java.io.IOException {
            if (left <= 0) return -1;
            int b = raf.read();
            if (b >= 0) left--;
            return b;
        }
        @Override public int read(byte[] buf, int off, int len) throws java.io.IOException {
            if (left <= 0) return -1;
            int n = raf.read(buf, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
        @Override public void close() throws java.io.IOException { raf.close(); }
    }

    // ---------- Utilidades ----------
    private HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("ngrok-skip-browser-warning", "1");
        return c;
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private static String mime(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }

    private void cleanOld() {
        File[] files = mediaDir.listFiles();
        if (files == null) return;
        long limit = System.currentTimeMillis() - MAX_AGE_MS;
        for (File f : files) {
            if (f.getName().endsWith(".part") || f.lastModified() < limit) f.delete();
        }
    }

    // ---------- Pantalla completa ----------
    @SuppressWarnings("deprecation")
    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) immersive();
    }

    @Override protected void onResume() { super.onResume(); web.onResume(); }
    @Override protected void onPause() { web.onPause(); super.onPause(); }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() { /* modo kiosco: Atrás no cierra el reproductor */ }
}
