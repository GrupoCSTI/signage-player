package com.signage.player;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.VideoView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Reproductor de señalización nativo.
 *  - Descarga TODO el contenido por adelantado y lo guarda en la memoria del equipo.
 *  - Guarda la última lista recibida: si no hay red (o se reinicia el equipo) sigue reproduciendo.
 *  - Solo reproduce archivos completos y verificados por tamaño.
 */
public class MainActivity extends Activity {

    private static final boolean MUTE = true;                 // false = con sonido
    private static final String BASE = BuildConfig.SERVER_URL;
    private static final String UA = "SignagePlayer/2.0 (Android " + Build.VERSION.RELEASE + "; " + Build.MODEL + ")";
    private static final long ORPHAN_MS = 3L * 24 * 3600 * 1000; // borra archivos sin uso tras 3 días

    static class Item { String id, type, url, file; int duration; }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private File mediaDir, stateFile;
    private String deviceId;
    private volatile boolean running = true;

    // Pantalla
    private VideoView video;
    private ImageView image;
    private LinearLayout pairBox;
    private TextView pCode, msg, status;

    // Reproducción (solo hilo de interfaz)
    private List<Item> playlist = new ArrayList<Item>();
    private String listSig = "";
    private int idx = -1, stall = 0, lastPos = -1;
    private Item current;

    // Compartido con los hilos de red
    private volatile String vCur;
    private volatile boolean vErr, vVisible = true, offline;
    private volatile List<Item> dlList = new ArrayList<Item>();
    private volatile long pollMs = 60000;
    private volatile String dlText = "";
    private final Object dlLock = new Object(), syncLock = new Object();
    private boolean dlWake;

    // ------------------------------------------------------------ ciclo de vida
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        installCrashRestart();

        mediaDir = new File(getFilesDir(), "media");
        mediaDir.mkdirs();
        stateFile = new File(getFilesDir(), "state.json");
        SharedPreferences sp = getSharedPreferences("p", MODE_PRIVATE);
        deviceId = sp.getString("deviceId", null);
        if (deviceId == null) {
            deviceId = UUID.randomUUID().toString();
            sp.edit().putString("deviceId", deviceId).apply();
        }

        buildUi();
        showMsg("Conectando con el servidor...");
        loadSavedState();

        startThread("sync", new Runnable() { public void run() { syncLoop(); } });
        startThread("download", new Runnable() { public void run() { dlLoop(); } });
        ui.postDelayed(tick, 2000);
    }

    private void startThread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    @Override protected void onResume() {
        super.onResume();
        vVisible = true;
        ui.post(kick);
    }

    @Override protected void onPause() {
        vVisible = false;
        stopPlayback();
        super.onPause();
    }

    @Override protected void onDestroy() {
        running = false;
        ui.removeCallbacksAndMessages(null);
        synchronized (dlLock) { dlWake = true; dlLock.notifyAll(); }
        synchronized (syncLock) { syncLock.notifyAll(); }
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() { /* modo kiosco */ }

    @Override public boolean onKeyDown(int keyCode, KeyEvent e) {
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            synchronized (syncLock) { syncLock.notifyAll(); }   // Enter = sincronizar ya
            return true;
        }
        return super.onKeyDown(keyCode, e);
    }

    /** Si la app se cierra por un error, se abre sola a los 3 segundos. */
    private void installCrashRestart() {
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    Context c = getApplicationContext();
                    Intent i = new Intent(c, MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    PendingIntent pi = PendingIntent.getActivity(c, 1, i,
                            PendingIntent.FLAG_CANCEL_CURRENT | 67108864 /* FLAG_IMMUTABLE */);
                    ((AlarmManager) c.getSystemService(Context.ALARM_SERVICE))
                            .set(AlarmManager.RTC, System.currentTimeMillis() + 3000, pi);
                } catch (Exception ignored) { }
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            }
        });
    }

    // ------------------------------------------------------------ interfaz
    private TextView tv(int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        video = new VideoView(this);
        root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setBackgroundColor(Color.BLACK);
        image.setVisibility(View.GONE);
        root.addView(image, new FrameLayout.LayoutParams(-1, -1));

        pairBox = new LinearLayout(this);
        pairBox.setOrientation(LinearLayout.VERTICAL);
        pairBox.setGravity(Gravity.CENTER);
        pairBox.setBackgroundColor(Color.BLACK);
        pairBox.setVisibility(View.GONE);
        TextView pTitle = tv(26, Color.LTGRAY, false);
        pTitle.setText("Código de emparejamiento");
        pairBox.addView(pTitle);
        pCode = tv(84, Color.WHITE, true);
        pCode.setLetterSpacing(0.15f);
        pairBox.addView(pCode);
        TextView hint = tv(22, Color.LTGRAY, false);
        hint.setText("Ingresa este código en la consola de administración");
        pairBox.addView(hint);
        root.addView(pairBox, new FrameLayout.LayoutParams(-1, -1));

        msg = tv(28, Color.LTGRAY, false);
        msg.setBackgroundColor(Color.BLACK);
        msg.setVisibility(View.GONE);
        root.addView(msg, new FrameLayout.LayoutParams(-1, -1));

        status = tv(13, 0xFF777777, false);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        lp.setMargins(0, 0, 24, 16);
        root.addView(status, lp);

        setContentView(root);
    }

    private void showPair(String code) {
        stopPlayback();
        pCode.setText(code);
        msg.setVisibility(View.GONE);
        pairBox.setVisibility(View.VISIBLE);
    }

    private void showMsg(String s) {
        msg.setText(s);
        pairBox.setVisibility(View.GONE);
        msg.setVisibility(View.VISIBLE);
    }

    private void hideMsg() {
        msg.setVisibility(View.GONE);
        pairBox.setVisibility(View.GONE);
    }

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

    // ------------------------------------------------------------ estado recibido del servidor
    private void loadSavedState() {
        try {
            if (!stateFile.exists()) return;
            FileInputStream in = new FileInputStream(stateFile);
            JSONObject d = new JSONObject(new String(readAll(in), "UTF-8"));
            applyState(d);
        } catch (Exception ignored) { }
    }

    private void saveState(JSONObject d) {
        try {
            File tmp = new File(getFilesDir(), "state.tmp");
            FileOutputStream o = new FileOutputStream(tmp);
            o.write(d.toString().getBytes("UTF-8"));
            o.close();
            tmp.renameTo(stateFile);
        } catch (Exception ignored) { }
    }

    private void applyState(JSONObject d) {
        try {
            if (d.optBoolean("blocked")) {
                listSig = ""; playlist = new ArrayList<Item>();
                stopPlayback();
                showMsg("Acceso bloqueado.");
                return;
            }
            if (!d.optBoolean("paired")) {
                listSig = ""; playlist = new ArrayList<Item>();
                showPair(d.optString("code", "------"));
                return;
            }
            List<Item> list = parse(d.optJSONArray("playlist"));
            dlList = list;
            wakeDownloader();
            String sig = signature(list);
            if (sig.equals(listSig)) return;       // sin cambios: no reiniciar la reproducción
            listSig = sig;
            playlist = list;
            idx = -1;
            if (list.isEmpty()) {
                stopPlayback();
                showMsg("Pantalla emparejada.\nSin contenido asignado todavía.");
            } else {
                playNext();
            }
        } catch (Exception ignored) { }
    }

    private List<Item> parse(JSONArray a) {
        List<Item> l = new ArrayList<Item>();
        if (a == null) return l;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("url");
            String path = u;
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            String file = android.net.Uri.decode(path.substring(path.lastIndexOf('/') + 1));
            if (file.length() == 0 || file.contains("/") || file.contains("..")) continue;
            Item it = new Item();
            it.id = o.optString("id");
            it.type = o.optString("type");
            it.duration = o.optInt("duration", 10);
            it.url = u.startsWith("http") ? u : BASE + u;
            it.file = file;
            l.add(it);
        }
        return l;
    }

    private String signature(List<Item> l) {
        StringBuilder s = new StringBuilder();
        for (Item it : l) s.append(it.id).append('|').append(it.file).append('|').append(it.type)
                .append('|').append(it.duration).append(';');
        return s.toString();
    }

    private File fileOf(Item it) { return new File(mediaDir, it.file); }

    // ------------------------------------------------------------ reproducción
    private final Runnable nextRunnable = new Runnable() { public void run() { playNext(); } };

    /** Revisa cada 2 s: arranca si hay algo listo, vigila que el video avance y muestra el estado. */
    private final Runnable tick = new Runnable() {
        public void run() {
            if (!running) return;
            try {
                if (current == null) {
                    if (!playlist.isEmpty() && vVisible) playNext();
                } else if ("video".equals(current.type) && !vErr) {
                    int pos = video.getCurrentPosition();
                    stall = (pos == lastPos) ? stall + 1 : 0;
                    lastPos = pos;
                    if (stall >= 8) { stall = 0; fail(); }      // 16 s sin avanzar
                }
                String s = (offline ? "sin conexión  " : "") + dlText;
                status.setText(s);
            } catch (Exception ignored) { }
            ui.postDelayed(this, 2000);
        }
    };

    private final Runnable kick = new Runnable() {
        public void run() { if (current == null && !playlist.isEmpty() && vVisible) playNext(); }
    };

    private void stopMedia() {
        ui.removeCallbacks(nextRunnable);
        try { video.stopPlayback(); } catch (Exception ignored) { }
    }

    private void stopPlayback() {
        stopMedia();
        current = null;
        vCur = null;
        vErr = false;
        image.setVisibility(View.GONE);
    }

    private void fail() {
        vErr = true;
        stopMedia();
        current = null;                     // vCur queda con el archivo que falló (se informa a la consola)
        ui.postDelayed(nextRunnable, 2000);
    }

    private void playNext() {
        stopMedia();
        current = null;
        int n = playlist.size();
        if (n == 0 || !vVisible) return;
        Item pick = null;
        for (int k = 1; k <= n; k++) {
            int i = ((idx + k) % n + n) % n;
            if (fileOf(playlist.get(i)).exists()) { pick = playlist.get(i); idx = i; break; }
        }
        if (pick == null) {                 // todavía se está descargando
            showMsg("Descargando contenido...");
            ui.postDelayed(nextRunnable, 3000);
            return;
        }
        show(pick);
    }

    private void show(Item it) {
        current = it;
        vCur = it.id;
        stall = 0;
        lastPos = -1;
        hideMsg();
        File f = fileOf(it);
        f.setLastModified(System.currentTimeMillis());

        if ("image".equals(it.type)) {
            Bitmap bm = decode(f);
            if (bm == null) { fail(); return; }
            video.setVisibility(View.INVISIBLE);
            image.setImageBitmap(bm);
            image.setVisibility(View.VISIBLE);
            vErr = false;
            if (playlist.size() > 1) ui.postDelayed(nextRunnable, Math.max(1, it.duration) * 1000L);
            return;
        }

        image.setVisibility(View.GONE);
        video.setVisibility(View.VISIBLE);
        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer mp) {
                try {
                    if (MUTE) mp.setVolume(0f, 0f);
                    mp.setLooping(playlist.size() == 1);
                } catch (Exception ignored) { }
                vErr = false;
            }
        });
        video.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer mp) { playNext(); }
        });
        video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) { fail(); return true; }
        });
        video.setVideoPath(f.getAbsolutePath());
        video.start();
    }

    private Bitmap decode(File f) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int s = 1;
            while (o.outWidth / (s * 2) >= 2048 || o.outHeight / (s * 2) >= 2048) s *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = s;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------ red: sincronización
    private HttpURLConnection open(String url, String method) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestMethod(method);
        c.setRequestProperty("ngrok-skip-browser-warning", "1");
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept-Encoding", "identity");
        return c;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private JSONObject postSync() throws Exception {
        String cur = vCur;
        JSONObject body = new JSONObject();
        body.put("deviceId", deviceId);
        body.put("userAgent", UA);
        body.put("nowPlaying", cur == null ? JSONObject.NULL : cur);
        body.put("state", !vVisible ? "closed" : vErr ? "error" : cur != null ? "playing" : "idle");
        byte[] out = body.toString().getBytes("UTF-8");

        HttpURLConnection c = open(BASE + "/api/player/sync", "POST");
        c.setRequestProperty("Content-Type", "application/json");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(out.length);
        OutputStream os = c.getOutputStream();
        os.write(out);
        os.close();
        int code = c.getResponseCode();
        if (code != 200) { c.disconnect(); return null; }
        String s = new String(readAll(c.getInputStream()), "UTF-8");
        c.disconnect();
        return new JSONObject(s);
    }

    private void syncLoop() {
        while (running) {
            long wait;
            try {
                final JSONObject d = postSync();
                offline = false;
                if (d != null) {
                    pollMs = Math.max(15, Math.min(600, d.optInt("poll", 60))) * 1000L;
                    if (d.optBoolean("paired") && !d.optBoolean("blocked")) saveState(d);
                    ui.post(new Runnable() { public void run() { applyState(d); } });
                }
                wait = pollMs;
            } catch (Exception e) {
                offline = true;
                wait = 20000;
            }
            synchronized (syncLock) {
                try { syncLock.wait(wait); } catch (InterruptedException ignored) { }
            }
        }
    }

    // ------------------------------------------------------------ red: descargas
    private void wakeDownloader() {
        synchronized (dlLock) { dlWake = true; dlLock.notifyAll(); }
    }

    private void dlLoop() {
        while (running) {
            boolean failed = false;
            List<Item> list = dlList;
            int total = list.size(), done = 0;
            for (Item it : list) if (fileOf(it).exists()) done++;
            for (Item it : list) {
                if (!running) break;
                if (fileOf(it).exists()) continue;
                if (download(it, done, total)) {
                    done++;
                    ui.post(kick);
                } else {
                    failed = true;
                }
            }
            dlText = failed ? "descarga pendiente" : "";
            if (!failed) cleanOrphans(list);
            synchronized (dlLock) {
                if (!dlWake) {
                    try { dlLock.wait(failed ? 30000 : 3600000); } catch (InterruptedException ignored) { }
                }
                dlWake = false;
            }
        }
    }

    /** Descarga con reanudación; solo se guarda el archivo si el tamaño coincide con el del servidor. */
    private boolean download(Item it, int done, int total) {
        File dest = fileOf(it);
        File part = new File(mediaDir, it.file + ".part");
        String label = "descargando " + (done + 1) + "/" + total;
        for (int attempt = 0; attempt < 3 && running; attempt++) {
            HttpURLConnection c = null;
            try {
                long have = part.exists() ? part.length() : 0;
                c = open(it.url, "GET");
                if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
                int code = c.getResponseCode();
                long expected = -1;
                boolean append = false;
                if (code == 206) {
                    String cr = c.getHeaderField("Content-Range");          // bytes a-b/total
                    if (cr != null && cr.indexOf('/') > 0) expected = Long.parseLong(cr.substring(cr.indexOf('/') + 1).trim());
                    append = true;
                } else if (code == 200) {
                    have = 0;
                    String cl = c.getHeaderField("Content-Length");
                    if (cl != null) expected = Long.parseLong(cl.trim());
                } else if (code == 416) {
                    part.delete();
                    c.disconnect();
                    continue;
                } else {
                    c.disconnect();
                    return false;
                }
                if (expected <= 0) { part.delete(); c.disconnect(); continue; }
                if (mediaDir.getUsableSpace() < expected - have + 50L * 1024 * 1024) {
                    dlText = "sin espacio";
                    c.disconnect();
                    return false;
                }
                long written = have, lastUi = 0;
                InputStream in = c.getInputStream();
                OutputStream out = new FileOutputStream(part, append);
                try {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while (running && (n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        written += n;
                        long now = System.currentTimeMillis();
                        if (now - lastUi > 1000) { lastUi = now; dlText = label + " " + (written * 100 / expected) + "%"; }
                    }
                } finally {
                    try { in.close(); } catch (Exception ignored) { }
                    try { out.close(); } catch (Exception ignored) { }
                }
                c.disconnect();
                if (written > expected) { part.delete(); continue; }
                if (written == expected && part.length() == expected) return part.renameTo(dest);
                // incompleto: el siguiente intento continúa donde se quedó
            } catch (Exception e) {
                if (c != null) c.disconnect();
                try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
            }
        }
        return false;
    }

    private void cleanOrphans(List<Item> list) {
        Set<String> keep = new HashSet<String>();
        for (Item it : list) { keep.add(it.file); keep.add(it.file + ".part"); }
        File[] fs = mediaDir.listFiles();
        if (fs == null) return;
        long now = System.currentTimeMillis();
        for (File f : fs) {
            if (keep.contains(f.getName())) continue;
            if (now - f.lastModified() > ORPHAN_MS) f.delete();
        }
    }
}
