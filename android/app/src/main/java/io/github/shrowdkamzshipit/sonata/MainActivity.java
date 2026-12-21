package io.github.shrowdkamzshipit.sonata;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.pm.ActivityInfo;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.LruCache;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.annotation.NonNull;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;
import androidx.webkit.WebViewAssetLoader;

import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.IsoDep;
import android.provider.Settings;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;

/**
 * Shows the Sonata screens (bundled in the app, no internet needed) and connects them
 * to Android: the music library, the background player, sharing and deleting.
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final int REQ_PERMISSION = 1, REQ_DELETE = 2, REQ_FILE = 3, REQ_WRITE = 4, REQ_TAG = 5, REQ_TAGPERM = 6, REQ_RECVPERM = 7;
    private volatile boolean recvAsked = false;
    private volatile String[] pendRecv = null;
    private static final int BG = 0xFF0F1014;

    private WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ListenableFuture<MediaController> controllerFuture;
    private ExoPlayer player;
    private final List<Runnable> pending = new ArrayList<>();
    private ValueCallback<Uri[]> fileCallback;
    private volatile String lastState = "{}";
    private boolean askedOnce = false;
    /** A song or playlist file opened from another app (Files, a download...), waiting for the screens. */
    private volatile Uri openUri;
    private volatile String openType;
    /** Finding friends on the Wi-Fi (and the little server they talk to). */
    private Nearby near;
    /** Battery saver on, or battery low: the app stops its moving backgrounds. */
    private final android.content.BroadcastReceiver powerWatch = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context c, Intent i) {
            emit("{\"t\":\"power\",\"calm\":" + calmNow() + "}");
        }
    };
    /** Tapping phones: on while the tap screen is open. Reading switches on and off so the other phone can answer too. */
    private boolean tapping = false;
    private final java.util.Random rnd = new java.util.Random();
    private final Runnable tapCycle = new Runnable() {
        boolean reading = false;

        @Override
        public void run() {
            if (!tapping) {
                readerOff();
                reading = false;
                return;
            }
            reading = !reading;
            if (reading) readerOn();
            else readerOff();
            // About half the time reading, half answering (a bit longer: the chip needs a moment to switch over),
            // at random, so two phones on this screen soon land on opposite roles and find each other
            main.postDelayed(this, reading ? 500 + rnd.nextInt(400) : 650 + rnd.nextInt(500));
        }
    };

    private final LruCache<Long, byte[]> artCache = new LruCache<Long, byte[]>(12 * 1024 * 1024) {
        @Override
        protected int sizeOf(Long key, byte[] value) {
            return value.length + 64;
        }
    };

    private final Player.Listener listener = new Player.Listener() {
        @Override
        public void onEvents(@NonNull Player p, @NonNull Player.Events events) {
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) rebuildIds();
            pushState();
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (player != null && player.isPlaying()) pushState();
            main.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        web = new WebView(this);
        web.setBackgroundColor(BG);
        setContentView(web);

        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .addPathHandler("/art/", this::art)
                .addPathHandler("/rart/", this::remoteArt)
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (HOST.equals(u.getHost())) return false;
                openExternal(u);
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    String[] types = params.getAcceptTypes();
                    boolean image = types != null && types.length > 0 && types[0] != null && types[0].startsWith("image");
                    i.setType(image ? "image/*" : "*/*");
                    if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(i, REQ_FILE);
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
            }
        });

        web.addJavascriptInterface(new Bridge(), "SonataNative");
        PlaybackService.sink = this::emit;
        web.loadUrl("https://" + HOST + "/assets/web/index.html");
        connectPlayer();
        handleOpen(getIntent());
        near = Nearby.get(this);
        near.setEmit(this::emit);
        near.port(); // start listening for friends right away
        Notify.clear(this);
        Cast.init(this, this::emit, near);
        Dlna.init(this, this::emit, near); // TVs without Google Cast
        android.content.IntentFilter pf = new android.content.IntentFilter();
        pf.addAction(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        pf.addAction(Intent.ACTION_BATTERY_LOW);
        pf.addAction(Intent.ACTION_BATTERY_OKAY);
        try {
            registerReceiver(powerWatch, pf);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleOpen(intent);
    }

    // ---------- opening songs and playlists from other apps ----------

    private void handleOpen(Intent i) {
        if (i == null || !Intent.ACTION_VIEW.equals(i.getAction()) || i.getData() == null) return;
        openUri = i.getData();
        openType = i.getType();
        setIntent(new Intent(this, MainActivity.class));
        emit("{\"t\":\"open\"}");
    }

    private static boolean isPlaylist(String type, String name) {
        String n = name == null ? "" : name.toLowerCase();
        return (type != null && type.toLowerCase().contains("mpegurl")) || n.endsWith(".m3u") || n.endsWith(".m3u8");
    }

    private String displayName(Uri u) {
        if ("file".equals(u.getScheme())) return u.getLastPathSegment();
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Exception ignored) {
        }
        String last = u.getLastPathSegment();
        return last == null ? "" : last.substring(last.lastIndexOf('/') + 1);
    }

    /** Works out what was opened. Runs on the bridge thread, so it may take a moment (reading, scanning). */
    private String takeOpenNow() {
        Uri u = openUri;
        String type = openType;
        openUri = null;
        if (u == null) return "";
        try {
            if (type == null) type = getContentResolver().getType(u);
            String name = displayName(u);
            JSONObject o = new JSONObject();
            if (isPlaylist(type, name)) {
                o.put("kind", "pl");
                o.put("name", name);
                o.put("text", readText(u));
                return o.toString();
            }
            o.put("kind", "song");
            o.put("name", name);
            long id = findSong(u, name);
            if (id >= 0) o.put("id", String.valueOf(id));
            return o.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private String readText(Uri u) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) return "";
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0 && b.size() < 4_000_000) b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }

    /** Finds the opened file in the phone's music library (asking Android to add it if it's new). */
    private long findSong(Uri u, String name) {
        if (MediaStore.AUTHORITY.equals(u.getAuthority())) {
            try {
                return ContentUris.parseId(u);
            } catch (Exception ignored) {
            }
        }
        long size = -1;
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) size = c.getLong(0);
        } catch (Exception ignored) {
        }
        long id = byName(name, size);
        if (id >= 0) return id;
        String path = filePath(u);
        if (path != null) {
            final long[] found = {-1};
            CountDownLatch done = new CountDownLatch(1);
            MediaScannerConnection.scanFile(this, new String[]{path}, null, (p, scanned) -> {
                try {
                    if (scanned != null) found[0] = ContentUris.parseId(scanned);
                } catch (Exception ignored) {
                }
                done.countDown();
            });
            try {
                done.await(6, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            if (found[0] >= 0) return found[0];
            return byName(name, size);
        }
        return -1;
    }

    private long byName(String name, long size) {
        if (name == null || name.isEmpty() || !hasAudioAccess()) return -1;
        String where = MediaStore.Audio.Media.DISPLAY_NAME + "=?" + (size > 0 ? " AND " + MediaStore.Audio.Media.SIZE + "=?" : "");
        String[] args = size > 0 ? new String[]{name, String.valueOf(size)} : new String[]{name};
        try (Cursor c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Audio.Media._ID}, where, args, null)) {
            if (c != null && c.moveToFirst()) return c.getLong(0);
        } catch (Exception ignored) {
        }
        return -1;
    }

    /** The real file path for files opened from the phone's own storage (Files app), when it can be known. */
    @SuppressWarnings("deprecation")
    private String filePath(Uri u) {
        if ("file".equals(u.getScheme())) return u.getPath();
        try {
            if ("com.android.externalstorage.documents".equals(u.getAuthority()) && DocumentsContract.isDocumentUri(this, u)) {
                String[] parts = DocumentsContract.getDocumentId(u).split(":", 2);
                if (parts.length == 2 && "primary".equalsIgnoreCase(parts[0]))
                    return Environment.getExternalStorageDirectory().getAbsolutePath() + "/" + parts[1];
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ---------- saving exported playlists to Download/Sonata ----------

    @SuppressWarnings("deprecation")
    private String saveText(String name, String mime, String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        String folder = Environment.DIRECTORY_DOWNLOADS + "/Sonata";
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                Uri target = null;
                // Exporting again replaces Sonata's earlier copy instead of making "name (1)".
                try (Cursor c = getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, new String[]{MediaStore.Downloads._ID},
                        MediaStore.Downloads.DISPLAY_NAME + "=? AND " + MediaStore.Downloads.RELATIVE_PATH + "=?",
                        new String[]{name, folder + "/"}, null)) {
                    if (c != null && c.moveToFirst()) target = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
                } catch (Exception ignored) {
                }
                if (target == null) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    v.put(MediaStore.Downloads.MIME_TYPE, mime);
                    v.put(MediaStore.Downloads.RELATIVE_PATH, folder);
                    target = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                }
                if (target == null) return "err";
                try (OutputStream out = getContentResolver().openOutputStream(target, "wt")) {
                    if (out == null) return "err";
                    out.write(data);
                }
                return "ok";
            }
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                main.post(() -> requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE));
                return "perm";
            }
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Sonata");
            if (!dir.exists() && !dir.mkdirs()) return "err";
            File f = new File(dir, name);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(data);
            }
            MediaScannerConnection.scanFile(this, new String[]{f.getAbsolutePath()}, null, null);
            return "ok";
        } catch (Exception e) {
            return "err";
        }
    }

    // ---------- Connect: friends nearby, tapping phones, QR codes ----------

    /** Keeps our friend card up to date (name, colour, and where to reach us on the Wi-Fi). */
    private void saveCard() {
        try {
            JSONObject c = new JSONObject(near.me.toString());
            c.put("h", near.host());
            c.put("port", near.port());
            getSharedPreferences("sonata", MODE_PRIVATE).edit().putString("card", c.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private void readerOn() {
        NfcAdapter a = NfcAdapter.getDefaultAdapter(this);
        if (a == null || !a.isEnabled()) return;
        Bundle opts = new Bundle();
        opts.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250);
        try {
            a.enableReaderMode(this, this::onTag, NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B
                    | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK | NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS, opts);
        } catch (Exception ignored) {
        }
    }

    private void readerOff() {
        NfcAdapter a = NfcAdapter.getDefaultAdapter(this);
        if (a == null) return;
        try {
            a.disableReaderMode(this);
        } catch (Exception ignored) {
        }
    }

    /** Another phone touched ours while we were reading: swap cards with it. */
    private void onTag(Tag tag) {
        IsoDep iso = IsoDep.get(tag);
        if (iso == null) return;
        try {
            iso.connect();
            iso.setTimeout(3000);
            byte[] sel = new byte[6 + SonataHce.AID.length];
            sel[0] = 0x00; sel[1] = (byte) 0xA4; sel[2] = 0x04; sel[3] = 0x00; sel[4] = (byte) SonataHce.AID.length;
            System.arraycopy(SonataHce.AID, 0, sel, 5, SonataHce.AID.length);
            byte[] r = iso.transceive(sel);
            if (r.length < 2 || r[r.length - 2] != (byte) 0x90) return;
            String theirs = new String(r, 0, r.length - 2, java.nio.charset.StandardCharsets.UTF_8);
            JSONObject p = new JSONObject(theirs);
            byte[] mine = SonataHce.card(this).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (mine.length <= 250) {
                byte[] cmd = new byte[5 + mine.length];
                cmd[0] = (byte) 0x80; cmd[1] = 0x10; cmd[2] = 0; cmd[3] = 0; cmd[4] = (byte) mine.length;
                System.arraycopy(mine, 0, cmd, 5, mine.length);
                iso.transceive(cmd);
            }
            emit("{\"t\":\"tap\",\"p\":" + p + "}");
        } catch (Exception ignored) {
        } finally {
            try {
                iso.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** True when Battery saver is on or the battery is low (15% or less and not charging). */
    private boolean calmNow() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isPowerSaveMode()) return true;
            android.os.BatteryManager bm = (android.os.BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm != null) {
                int level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
                boolean charging = Build.VERSION.SDK_INT >= 23 && bm.isCharging();
                return level > 0 && level <= 15 && !charging;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private String cardId() {
        try {
            return new JSONObject(SonataHce.card(this)).optString("i");
        } catch (Exception e) {
            return "";
        }
    }

    /** Covers of Jam songs that live on a friend's phone, fetched for the app's screens. */
    private final LruCache<String, byte[]> remoteArt = new LruCache<String, byte[]>(4 * 1024 * 1024) {
        @Override
        protected int sizeOf(String k, byte[] v) {
            return v.length + 1;
        }
    };

    /** https://appassets.androidplatform.net/rart/<address>/<port>/<code>/<song id> */
    private WebResourceResponse remoteArt(@NonNull String path) {
        String[] p = path.replaceAll("^/+", "").split("/");
        if (p.length < 4 || !p[0].matches("[0-9a-fA-F.:]+") || !p[1].matches("\\d+") || !p[2].matches("[0-9a-f]+") || !p[3].matches("\\d+"))
            return notFound();
        String k = String.join("/", p);
        byte[] b = remoteArt.get(k);
        if (b == null) {
            b = Jam.httpBytes("http://" + p[0] + ":" + p[1] + "/jam/art/" + p[2] + "/" + p[3]);
            if (b == null) b = new byte[0];
            remoteArt.put(k, b);
        }
        if (b.length == 0) return notFound();
        return new WebResourceResponse("image/jpeg", null, new ByteArrayInputStream(b));
    }

    // ---------- full-screen player ----------

    @SuppressWarnings("deprecation")
    private void fullscreen(boolean on) {
        setRequestedOrientation(on ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c == null) return;
            if (on) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.systemBars());
            } else c.show(WindowInsets.Type.systemBars());
        } else {
            View d = getWindow().getDecorView();
            d.setSystemUiVisibility(on ? View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE : 0);
        }
    }

    // ---------- player connection ----------

    private void connectPlayer() {
        SessionToken token = new SessionToken(this, new ComponentName(this, PlaybackService.class));
        controllerFuture = new MediaController.Builder(this, token).buildAsync();
        controllerFuture.addListener(() -> {
            PlaybackService service = PlaybackService.instance;
            if (service == null || service.player == null) return;
            player = service.player;
            player.addListener(listener);
            rebuildIds();
            for (Runnable r : pending) r.run();
            pending.clear();
            pushState();
        }, main::post);
    }

    /** Runs an action on the player, on the main thread, once the player is ready. */
    private void onPlayer(Consumer<ExoPlayer> action) {
        main.post(() -> {
            if (player != null) action.accept(player);
            else pending.add(() -> action.accept(player));
        });
    }

    /** The queue's song ids, rebuilt only when the queue changes so skipping stays quick. */
    private String idsJson = "[]";
    private int queueHash = "[]".hashCode();

    private void rebuildIds() {
        if (player == null) return;
        JSONArray ids = new JSONArray();
        int n = player.getMediaItemCount();
        for (int i = 0; i < n; i++) ids.put(player.getMediaItemAt(i).mediaId);
        idsJson = ids.toString();
        // The screens compare this with their own copy of the queue to spot when they fall out of step.
        queueHash = idsJson.hashCode();
    }

    private void pushState() {
        if (player == null) return;
        try {
            int n = player.getMediaItemCount();
            long d = player.getDuration();
            JSONObject o = new JSONObject();
            o.put("t", "st");
            o.put("playing", player.isPlaying());
            o.put("pwr", player.getPlayWhenReady());
            o.put("idx", n > 0 ? player.getCurrentMediaItemIndex() : -1);
            o.put("pos", player.getCurrentPosition());
            o.put("dur", d == C.TIME_UNSET ? -1 : d);
            o.put("n", n);
            o.put("qh", queueHash);
            o.put("sh", player.getShuffleModeEnabled());
            o.put("rp", player.getRepeatMode() == Player.REPEAT_MODE_ONE ? 2 : player.getRepeatMode() == Player.REPEAT_MODE_ALL ? 1 : 0);
            PlaybackService svc = PlaybackService.instance;
            o.put("oh", svc == null || !player.getShuffleModeEnabled() ? 0 : svc.order.hashCode());
            String json = o.toString();
            lastState = json.substring(0, json.length() - 1) + ",\"ids\":" + idsJson + "}";
            emit(json);
        } catch (Exception ignored) {
        }
    }

    private void emit(String json) {
        main.post(() -> {
            if (web != null) web.evaluateJavascript("window.__nat&&__nat(" + json + ")", null);
        });
    }

    // ---------- music library ----------

    private String audioPermission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasAudioAccess() {
        return checkSelfPermission(audioPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    private Uri songUri(String id) {
        return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
    }

    @SuppressWarnings("deprecation")
    private void rescanFolders() {
        String[] names = {Environment.DIRECTORY_MUSIC, Environment.DIRECTORY_DOWNLOADS, Environment.DIRECTORY_DOCUMENTS,
                Environment.DIRECTORY_PODCASTS, Build.VERSION.SDK_INT >= 31 ? Environment.DIRECTORY_RECORDINGS : null};
        List<String> paths = new ArrayList<>();
        for (String n : names) {
            if (n == null) continue;
            File f = Environment.getExternalStoragePublicDirectory(n);
            if (f != null && f.exists()) paths.add(f.getAbsolutePath());
        }
        final boolean[] done = {false};
        Runnable finish = () -> {
            if (done[0]) return;
            done[0] = true;
            emit("{\"t\":\"rescanned\"}");
        };
        if (paths.isEmpty()) {
            finish.run();
            return;
        }
        final int[] left = {paths.size()};
        main.postDelayed(finish, 15000); // never leave the button waiting
        MediaScannerConnection.scanFile(this, paths.toArray(new String[0]), null, (path, uri) -> main.post(() -> {
            if (--left[0] <= 0) {
                main.removeCallbacks(finish);
                finish.run();
            }
        }));
    }

    private String scanLibrary() {
        JSONArray out = new JSONArray();
        if (!hasAudioAccess()) return "[]";
        boolean modern = Build.VERSION.SDK_INT >= 29;
        String location = modern ? MediaStore.Audio.Media.RELATIVE_PATH : MediaStore.Audio.Media.DATA;
        String[] columns = {
                MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.MIME_TYPE,
                location, MediaStore.Audio.Media.DATE_ADDED
        };
        try (Cursor c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, columns,
                MediaStore.Audio.Media.IS_MUSIC + " != 0", null, null)) {
            if (c == null) return "[]";
            while (c.moveToNext()) {
                long duration = c.getLong(5);
                if (duration > 0 && duration < 5000) continue; // skip tiny clips and sounds
                String name = c.getString(6);
                if (name == null) continue;
                String where = c.getString(9);
                String path;
                if (modern) {
                    path = (where == null ? "" : where) + name;
                } else {
                    path = where == null ? name : where;
                    String root = "/storage/emulated/0/";
                    if (path.startsWith(root)) path = path.substring(root.length());
                }
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(0));
                o.put("t", c.getString(1));
                o.put("a", c.getString(2));
                o.put("al", c.getString(3));
                o.put("ai", c.getLong(4));
                o.put("d", duration);
                o.put("p", path);
                o.put("sz", c.getLong(7));
                o.put("m", c.getString(8));
                o.put("da", c.getLong(10)); // when the song arrived on the phone (seconds)
                out.put(o);
            }
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    /** Serves a song's cover picture at https://appassets.androidplatform.net/art/<song id>. */
    private WebResourceResponse art(@NonNull String path) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|/)(\\d+)").matcher(path);
            if (!m.find()) return notFound();
            long id = Long.parseLong(m.group(1));
            byte[] data = artCache.get(id);
            if (data == null) {
                data = Art.jpeg(this, id);
                if (data == null) data = new byte[0];
                artCache.put(id, data);
            }
            if (data.length == 0) return notFound();
            return new WebResourceResponse("image/jpeg", null, new ByteArrayInputStream(data));
        } catch (Exception e) {
            return notFound();
        }
    }

    private WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    private List<MediaItem> parseItems(String json) {
        List<MediaItem> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                String id = o.getString("id");
                MediaMetadata.Builder meta = new MediaMetadata.Builder()
                        .setTitle(o.optString("t"))
                        .setArtist(o.optString("a"))
                        .setAlbumTitle(o.optString("al"));
                // Covers for the lock screen and notification are read straight from the song file.
                meta.setArtworkUri(Art.uriFor(id));
                out.add(new MediaItem.Builder()
                        .setMediaId(id)
                        .setUri(songUri(id))
                        .setMediaMetadata(meta.build())
                        .build());
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    // ---------- actions ----------

    private void openExternal(Uri u) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u));
        } catch (Exception ignored) {
        }
    }

    private void deleteSong(String id) {
        try {
            Uri u = songUri(id);
            if (Build.VERSION.SDK_INT >= 30) {
                PendingIntent request = MediaStore.createDeleteRequest(getContentResolver(), Collections.singletonList(u));
                startIntentSenderForResult(request.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
            } else {
                emitDeleted(getContentResolver().delete(u, null, null) > 0);
            }
        } catch (Exception e) {
            emitDeleted(false);
        }
    }

    private void deleteSongs(String idsJson) {
        try {
            JSONArray a = new JSONArray(idsJson);
            List<Uri> uris = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) uris.add(songUri(a.getString(i)));
            if (uris.isEmpty()) {
                emitDeleted(false);
                return;
            }
            if (Build.VERSION.SDK_INT >= 30) {
                PendingIntent request = MediaStore.createDeleteRequest(getContentResolver(), uris);
                startIntentSenderForResult(request.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
            } else {
                int n = 0;
                for (Uri u : uris) n += getContentResolver().delete(u, null, null);
                emitDeleted(n > 0);
            }
        } catch (Exception e) {
            emitDeleted(false);
        }
    }

    // ---------- writing a new title into the song file ----------
    private String[] pendTag;
    private final java.util.concurrent.ExecutorService tagExec = java.util.concurrent.Executors.newSingleThreadExecutor();

    private void tagTitle(String id, String title) {
        pendTag = new String[]{id, title};
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_TAGPERM);
            return;
        }
        tagExec.execute(() -> doTag(id, title, true));
    }

    private void emitTag(String id, boolean ok, String why) {
        emit("{\"t\":\"tag\",\"id\":" + JSONObject.quote(id) + ",\"ok\":" + ok + ",\"why\":" + JSONObject.quote(why) + "}");
    }

    private void doTag(String id, String title, boolean mayAsk) {
        final Uri u;
        try { u = songUri(id); } catch (Exception e) { emitTag(id, false, "err"); return; }
        String res;
        try (android.os.ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(u, "rw")) {
            if (pfd == null) { emitTag(id, false, "err"); return; }
            // Only pfd closes the file; the streams just borrow it (closing them too would close it twice).
            java.io.FileInputStream in = new java.io.FileInputStream(pfd.getFileDescriptor());
            FileOutputStream out = new FileOutputStream(pfd.getFileDescriptor());
            res = Id3.setTitle(in.getChannel(), out.getChannel(), title, getCacheDir());
        } catch (SecurityException se) {
            if (!mayAsk) { emitTag(id, false, "denied"); return; }
            main.post(() -> askTagAccess(u, se));
            return;
        } catch (Exception e) {
            emitTag(id, false, "err");
            return;
        }
        if (!"ok".equals(res)) { emitTag(id, false, "type"); return; }
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Audio.Media.TITLE, title);
            getContentResolver().update(u, v, null, null);
        } catch (Exception ignored) {
        }
        emitTag(id, true, "");
    }

    private void askTagAccess(Uri u, SecurityException se) {
        String id = pendTag != null ? pendTag[0] : "";
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                PendingIntent request = MediaStore.createWriteRequest(getContentResolver(), Collections.singletonList(u));
                startIntentSenderForResult(request.getIntentSender(), REQ_TAG, null, 0, 0, 0);
            } else if (Build.VERSION.SDK_INT >= 29 && se instanceof android.app.RecoverableSecurityException) {
                startIntentSenderForResult(((android.app.RecoverableSecurityException) se).getUserAction().getActionIntent().getIntentSender(), REQ_TAG, null, 0, 0, 0);
            } else emitTag(id, false, "denied");
        } catch (Exception e) {
            emitTag(id, false, "denied");
        }
    }

    private void emitDeleted(boolean ok) {
        emit("{\"t\":\"del\",\"ok\":" + ok + "}");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_DELETE) {
            emitDeleted(resultCode == RESULT_OK);
        } else if (requestCode == REQ_TAG && pendTag != null) {
            String[] pt = pendTag;
            if (resultCode == RESULT_OK) tagExec.execute(() -> doTag(pt[0], pt[1], false));
            else emitTag(pt[0], false, "denied");
        } else if (requestCode == REQ_FILE && fileCallback != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                    int n = data.getClipData().getItemCount();
                    result = new Uri[n];
                    for (int k = 0; k < n; k++) result[k] = data.getClipData().getItemAt(k).getUri();
                } else if (data.getData() != null) result = new Uri[]{data.getData()};
            }
            fileCallback.onReceiveValue(result);
            fileCallback = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_TAGPERM && pendTag != null) {
            String[] pt = pendTag;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) tagExec.execute(() -> doTag(pt[0], pt[1], false));
            else emitTag(pt[0], false, "denied");
            return;
        }
        if (requestCode == REQ_RECVPERM) {
            String[] p = pendRecv;
            pendRecv = null;
            if (p != null && near != null) near.receiveSong(p[0], p[1], p[2]); // saved either way: Music/Sonata if allowed, else Sonata's own folder
            return;
        }
        if (requestCode == REQ_WRITE) {
            boolean w = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            emit("{\"t\":\"wperm\",\"ok\":" + w + "}");
            return;
        }
        if (requestCode != REQ_PERMISSION) return;
        boolean ok = hasAudioAccess();
        if (!ok && askedOnce && !shouldShowRequestPermissionRationale(audioPermission())) {
            // Android won't ask again: open Sonata's settings page so access can be turned on there.
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
            } catch (Exception ignored) {
            }
        }
        askedOnce = true;
        emit("{\"t\":\"perm\",\"ok\":" + ok + "}");
    }

    // ---------- lifecycle ----------

    /** Whether Sonata is on screen (otherwise requests also show a notification). */
    static volatile boolean resumed = false;

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        Notify.clear(this);
        main.removeCallbacks(tick);
        main.post(tick);
        if (web != null) {
            web.onResume();
            web.evaluateJavascript("window.__resume&&__resume()", null);
        }
        SonataHce.onTap = card -> emit("{\"t\":\"tap\",\"p\":" + card + "}");
        if (tapping) main.post(tapCycle);
    }

    // While casting, the volume buttons change the TV's volume.
    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        int k = e.getKeyCode();
        if ((k == android.view.KeyEvent.KEYCODE_VOLUME_UP || k == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) && Dlna.on()) {
            if (e.getAction() == android.view.KeyEvent.ACTION_DOWN) Dlna.cur.volumeKey(k == android.view.KeyEvent.KEYCODE_VOLUME_UP);
            return true;
        }
        if ((k == android.view.KeyEvent.KEYCODE_VOLUME_UP || k == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) && Cast.cur != null && Cast.cur.casting()) {
            if (e.getAction() == android.view.KeyEvent.ACTION_DOWN) Cast.cur.volumeKey(k == android.view.KeyEvent.KEYCODE_VOLUME_UP);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(tick);
        SonataHce.onTap = null;
        main.removeCallbacks(tapCycle);
        readerOff();
        if (near != null) near.stopLooking();
        if (Cast.cur != null && !Cast.cur.casting()) Cast.cur.stopScan();
        // tell the page Sonata is in the background: its animations stop (the music plays on natively)
        if (web != null) {
            web.evaluateJavascript("window.__pause&&__pause()", null);
            web.onPause();
        }
        super.onPause();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("(window.__back&&__back())?'y':'n'", value -> {
            if (value == null || !value.contains("y")) moveTaskToBack(true);
        });
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(tick);
        if (near != null) {
            near.stopLooking();
            near.setEmit(null); // keep the Wi-Fi server running while the app is alive in the background
        }
        try {
            unregisterReceiver(powerWatch);
        } catch (Exception ignored) {
        }
        if (player != null) player.removeListener(listener);
        PlaybackService.sink = null;
        if (controllerFuture != null) MediaController.releaseFuture(controllerFuture);
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    // ---------- what the screens can call ----------

    public class Bridge {
        @JavascriptInterface public boolean hasAccess() { return hasAudioAccess(); }

        @JavascriptInterface public void requestAccess() {
            main.post(() -> {
                List<String> p = new ArrayList<>();
                p.add(audioPermission());
                if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
                requestPermissions(p.toArray(new String[0]), REQ_PERMISSION);
            });
        }

        @JavascriptInterface public String scan() { return scanLibrary(); }

        /** The song or playlist file opened from another app, once (empty when there is none). */
        @JavascriptInterface public String takeOpen() { return takeOpenNow(); }

        /** Saves a text file (an exported playlist) in Download/Sonata. Returns "ok", "perm" or "err". */
        @JavascriptInterface public String saveFile(String name, String mime, String text) { return saveText(name, mime, text); }

        /** Asks Android to re-read the usual music folders (new downloads it hasn't noticed yet), then tells the screens. */
        @JavascriptInterface public void rescan() { main.post(() -> rescanFolders()); }

        @JavascriptInterface public String state() { return lastState; }

        @JavascriptInterface public String version() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "1.0.0";
            }
        }

        @JavascriptInterface public void setQueue(String json, int start, long positionMs, boolean play) {
            if (Jam.cur != null) return; // during a Jam the Jam decides what plays
            List<MediaItem> items = parseItems(json);
            onPlayer(p -> {
                if (items.isEmpty()) {
                    p.stop();
                    p.clearMediaItems();
                    return;
                }
                int first = Math.max(0, Math.min(start, items.size() - 1));
                p.setMediaItems(items, first, Math.max(0, positionMs));
                PlaybackService svc = PlaybackService.instance;
                if (svc != null) svc.queueSet(first);
                p.prepare();
                p.setPlayWhenReady(play);
                if (Cast.cur != null && Cast.cur.casting()) Cast.cur.bindLocal();
                if (Dlna.on()) Dlna.cur.bindLocal();
            });
        }

        // ---------- Play on TV ----------
        @JavascriptInterface public boolean castAvailable() { return Cast.cur != null || Dlna.cur != null; }
        @JavascriptInterface public void castScan(boolean hard) {
            if (Cast.cur != null) Cast.cur.scan(hard);
            if (hard && Dlna.cur != null) Dlna.cur.scan(); // DLNA TVs: only while the TV list is open
        }
        @JavascriptInterface public void castScanStop() { if (Cast.cur != null && !Cast.cur.casting()) Cast.cur.stopScan(); }
        @JavascriptInterface public void castSelect(String id, String phoneName) {
            if (Jam.cur != null) {
                emit("{\"t\":\"cast\",\"st\":\"jam\"}");
                return;
            }
            if (id != null && id.startsWith("dlna:")) {
                if (Cast.cur != null && Cast.cur.casting()) Cast.cur.stop();
                if (Dlna.cur != null) Dlna.cur.select(id);
                return;
            }
            if (Dlna.on()) Dlna.cur.stop();
            Cast c = Cast.cur;
            if (c == null) return;
            c.phoneName = phoneName == null ? "" : phoneName;
            c.select(id);
        }
        @JavascriptInterface public void castStop() {
            if (Dlna.on()) Dlna.cur.stop();
            if (Cast.cur != null) Cast.cur.stop();
        }
        @JavascriptInterface public void castVolume(double v) {
            if (Dlna.on()) Dlna.cur.volume(v);
            else if (Cast.cur != null) Cast.cur.volume(v);
        }
        @JavascriptInterface public void castExtra(String id, String json) { if (Cast.cur != null && id != null) Cast.cur.extra(id, json); }
        @JavascriptInterface public String dlnaDiag() { return Dlna.cur == null ? "" : Dlna.cur.diag(); }
        /** Battery right now, for the "Measure on this phone" tool: current flowing (µA; some phones give mA),
         *  charge left (%), how much charge the battery holds (µAh) and whether it's plugged in. */
        @JavascriptInterface public String battery() {
            try {
                android.os.BatteryManager bm = (android.os.BatteryManager) getSystemService(android.content.Context.BATTERY_SERVICE);
                long now = bm.getLongProperty(android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                long cnt = bm.getLongProperty(android.os.BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
                int pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
                android.content.Intent i = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
                int plug = i == null ? 0 : i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0);
                return new org.json.JSONObject().put("now", now).put("cnt", cnt).put("pct", pct).put("plug", plug).toString();
            } catch (Exception e) {
                return "{}";
            }
        }
        @JavascriptInterface public String castState() { return Dlna.on() ? Dlna.cur.stateJson() : Cast.cur == null ? "{}" : Cast.cur.stateJson(); }

        @JavascriptInterface public void skipTo(int index) {
            if (Jam.guest()) return; // during a Jam the Jam decides what plays
            onPlayer(p -> {
                if (index < 0 || index >= p.getMediaItemCount()) return;
                p.seekToDefaultPosition(index);
                if (p.getPlaybackState() == Player.STATE_IDLE) p.prepare();
            });
        }

        @JavascriptInterface public void play() {
            Jam jg = Jam.cur;
            if (jg != null && !jg.host) {
                jg.localPause = false; // back in step with the Jam on the next check
                return;
            }
            onPlayer(p -> {
                if (p.getPlaybackState() == Player.STATE_IDLE) p.prepare();
                else if (p.getPlaybackState() == Player.STATE_ENDED) p.seekToDefaultPosition(p.getCurrentMediaItemIndex());
                p.play();
            });
        }

        @JavascriptInterface public void pause() {
            Jam j = Jam.cur;
            if (j != null && !j.host) j.localPause = true; // a guest pausing only quiets their own phone
            onPlayer(p -> p.pause());
        }

        @JavascriptInterface public void next() {
            if (Jam.guest()) return; // during a Jam the Jam decides what plays
            onPlayer(p -> {
                if (p.hasNextMediaItem()) p.seekToNextMediaItem();
            });
        }

        @JavascriptInterface public void prev() {
            if (Jam.guest()) return; // during a Jam the Jam decides what plays
            onPlayer(p -> {
                if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem();
                else p.seekTo(0);
            });
        }

        @JavascriptInterface public void seek(long ms) {
            if (Jam.guest()) return;
            onPlayer(p -> p.seekTo(Math.max(0, ms)));
        }

        @JavascriptInterface public void insert(int index, String itemJson) {
            if (Jam.cur != null) return; // during a Jam the Jam decides what plays
            List<MediaItem> items = parseItems("[" + itemJson + "]");
            onPlayer(p -> {
                if (!items.isEmpty()) p.addMediaItem(Math.max(0, Math.min(index, p.getMediaItemCount())), items.get(0));
            });
        }

        /** Like insert(), and says whether it should play next (so shuffle plays it next too). */
        @JavascriptInterface public void insertAt(int index, String itemJson, boolean next) {
            if (Jam.cur != null) return; // during a Jam the Jam decides what plays
            List<MediaItem> items = parseItems("[" + itemJson + "]");
            onPlayer(p -> {
                if (items.isEmpty()) return;
                int at = Math.max(0, Math.min(index, p.getMediaItemCount()));
                p.addMediaItem(at, items.get(0));
                PlaybackService svc = PlaybackService.instance;
                if (svc != null) svc.inserted(at, next);
            });
        }

        @JavascriptInterface public void remove(int index) {
            if (Jam.cur != null) return; // during a Jam the Jam decides what plays
            onPlayer(p -> {
                if (index >= 0 && index < p.getMediaItemCount()) {
                    p.removeMediaItem(index);
                    PlaybackService svc = PlaybackService.instance;
                    if (svc != null) svc.removed(index);
                }
            });
        }

        @JavascriptInterface public void move(int from, int to) {
            if (Jam.cur != null) return; // during a Jam the Jam decides what plays
            onPlayer(p -> {
                int n = p.getMediaItemCount();
                if (from >= 0 && from < n && to >= 0 && to < n) {
                    p.moveMediaItem(from, to);
                    PlaybackService svc = PlaybackService.instance;
                    if (svc != null) svc.moved(from, to);
                }
            });
        }

        @JavascriptInterface public void setRepeat(int mode) {
            onPlayer(p -> p.setRepeatMode(mode == 1 ? Player.REPEAT_MODE_ALL : mode == 2 ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF));
        }

        @JavascriptInterface public void setShuffle(boolean on) {
            if (Jam.cur != null) return; // during a Jam the Jam decides what plays
            onPlayer(p -> {
                PlaybackService svc = PlaybackService.instance;
                if (svc != null) svc.setShuffle(on);
                else p.setShuffleModeEnabled(on);
            });
        }

        /** The order songs play in while shuffled (positions in the queue), or [] when shuffle is off. */
        @JavascriptInterface public String order() {
            PlaybackService svc = PlaybackService.instance;
            if (svc == null || player == null) return "[]";
            final String[] out = {"[]"};
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            main.post(() -> {
                if (player != null && player.getShuffleModeEnabled()) out[0] = new JSONArray(svc.order).toString();
                done.countDown();
            });
            try {
                done.await(1, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            return out[0];
        }

        /** The ids of the songs in Favorites, so the lock-screen heart shows the right state. */
        @JavascriptInterface public void setLiked(String idsJson) {
            main.post(() -> {
                PlaybackService svc = PlaybackService.instance;
                if (svc == null) return;
                try {
                    svc.setLiked(new JSONArray(idsJson));
                } catch (Exception ignored) {
                }
            });
        }

        /** Hearts tapped on the lock screen since the app last asked: {"id": true/false}. */
        @JavascriptInterface public String takeLikes() {
            PlaybackService svc = PlaybackService.instance;
            return svc == null ? getSharedPreferences("sonata", MODE_PRIVATE).getString("likesToSync", "{}") : svc.takeLikes();
        }

        /** Our profile for Connect: {"i": friend code, "n": name, "c": colour}. */
        @JavascriptInterface public void setProfile(String json) {
            main.post(() -> {
                try {
                    near.me = new JSONObject(json);
                    saveCard();
                } catch (Exception ignored) {
                }
            });
        }

        /** Show up for people nearby on the same Wi-Fi (or hide). */
        @JavascriptInterface public void setVisible(boolean on) { main.post(() -> { saveCard(); near.setVisible(on); }); }

        /** Start or stop looking for Sonata phones on the same Wi-Fi ("near" events list them). */
        @JavascriptInterface public void nearStart() { main.post(() -> near.startLooking()); }
        @JavascriptInterface public void nearStop() { main.post(() -> near.stopLooking()); }

        /** Tell a phone on the Wi-Fi that we added it as a friend. */
        @JavascriptInterface public void sendFriend(String host, int port) { if (near != null) near.sendFriend(host, port); }

        /** "none" (no NFC chip), "off" (switched off) or "on". */
        @JavascriptInterface public String nfcState() {
            NfcAdapter a = NfcAdapter.getDefaultAdapter(MainActivity.this);
            return a == null ? "none" : a.isEnabled() ? "on" : "off";
        }

        @JavascriptInterface public void nfcSettings() {
            main.post(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_NFC_SETTINGS));
                } catch (Exception e) {
                    startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
                }
            });
        }

        /** The tap screen is open: start (or stop) swapping cards with any Sonata phone that touches ours. */
        @JavascriptInterface public void nfcTap(boolean on) {
            main.post(() -> {
                saveCard();
                tapping = on;
                main.removeCallbacks(tapCycle);
                if (on) main.post(tapCycle);
                else readerOff();
            });
        }

        /** Our friend card, with where to reach us on the Wi-Fi (for the QR code). */
        @JavascriptInterface public String card() {
            saveCard();
            return SonataHce.card(MainActivity.this);
        }

        /** Offers a song to a friend on the same Wi-Fi ("offered" event says whether they got the offer). */
        /** Sends several songs at once: one request on their phone ("offered" reports whether it arrived). */
        @JavascriptInterface public void sendSongs(String idsJson, String host, int port, String metasJson, String batch) {
            try {
                JSONArray ids = new JSONArray(idsJson);
                List<Uri> us = new ArrayList<>();
                for (int k = 0; k < ids.length(); k++)
                    us.add(ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Long.parseLong(ids.getString(k))));
                if (us.isEmpty()) throw new Exception("none");
                near.offerSongs(us, new JSONArray(metasJson), host, port, batch);
            } catch (Exception e) {
                emit("{\"t\":\"offered\",\"ok\":false}");
            }
        }

        @JavascriptInterface public void sendSong(String songId, String host, int port, String metaJson) {
            try {
                Uri u = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Long.parseLong(songId));
                near.offerSong(u, new JSONObject(metaJson), host, port);
            } catch (Exception e) {
                emit("{\"t\":\"offered\",\"ok\":false}");
            }
        }

        /** Send lyrics and their timing (no songs) to a friend or your other device. */
        @JavascriptInterface public void sendLyrics(String host, int port, String json, String batch) {
            if (host == null || json == null || port <= 0) return;
            near.sendLyrics(host, port, json, batch == null ? "" : batch);
        }

        /** Cancel while sending: the friend can't fetch the rest, and is told. */
        @JavascriptInterface public void cancelSend(String batch, String host, int port) {
            near.cancelSend(batch == null ? "" : batch, host == null ? "" : host, port);
        }

        /** Cancel while receiving: stops the download (the unfinished song is deleted), and tells the sender. */
        @JavascriptInterface public void cancelReceive(String host, int port, String batch) {
            near.cancelReceive(host == null ? "" : host, port, batch == null ? "" : batch);
        }

        /** Accepts a song a friend sent: downloads it into Music/Sonata ("recv" events report progress). */
        @JavascriptInterface public void receiveSong(String url, String name, String mime) {
            if (url == null || !url.startsWith("http://")) return;
            // Android 9 and older need the storage permission to save into Music/Sonata: ask once, then go on
            // either way (without it the song is saved in Sonata's own folder instead)
            if (Build.VERSION.SDK_INT < 29 && !recvAsked && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                recvAsked = true;
                pendRecv = new String[]{url, name, mime};
                main.post(() -> requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_RECVPERM));
                return;
            }
            near.receiveSong(url, name, mime);
        }

        /** The new play order while shuffled (positions in the queue), after dragging in Up next. */
        @JavascriptInterface public void setOrder(String json) {
            main.post(() -> {
                PlaybackService svc = PlaybackService.instance;
                if (svc == null) return;
                try {
                    svc.setOrder(new JSONArray(json));
                } catch (Exception ignored) {
                }
            });
        }

        /** Your own cover for a song: JPEG as base64, "none" for no cover, or "" to go back to the original. */
        @JavascriptInterface public void setCover(String songId, String data) {
            try {
                long id = Long.parseLong(songId);
                java.io.File jpg = Art.custom(MainActivity.this, id, false), none = Art.custom(MainActivity.this, id, true);
                jpg.delete();
                none.delete();
                if ("none".equals(data)) none.createNewFile();
                else if (data != null && !data.isEmpty()) {
                    byte[] b = android.util.Base64.decode(data, android.util.Base64.DEFAULT);
                    try (FileOutputStream out = new FileOutputStream(jpg)) {
                        out.write(b);
                    }
                }
                artCache.remove(id);
            } catch (Exception ignored) {
            }
        }

        /** True when Battery saver is on or the battery is low. */
        @JavascriptInterface public boolean calm() { return calmNow(); }

        /** Full screen: keep the screen on (true) or let it turn off normally (false). */
        @JavascriptInterface public void keepOn(boolean on) {
            main.post(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        /** Full screen: turn the brightness right down (true) or back to normal (false). */
        @JavascriptInterface public void setDim(boolean on) {
            main.post(() -> {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.screenBrightness = on ? 0.04f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                getWindow().setAttributes(lp);
            });
        }

        // ---------- Jam ----------

        /** Starts hosting a Jam: {"songs":[{id,t,a,al,d,ly}], "idx", "pos", "play"}. */
        @JavascriptInterface public void jamStart(String json) {
            if (near.host().isEmpty()) {
                emit("{\"t\":\"jamfail\",\"why\":\"wifi\"}");
                return;
            }
            // wait until the music player is running, so the Jam has something to play on
            onPlayer(p -> {
                try {
                    JSONObject o = new JSONObject(json);
                    saveCard();
                    Jam.startHost(MainActivity.this, near, MainActivity.this::emit, new JSONObject(SonataHce.card(MainActivity.this)),
                            o.getJSONArray("songs"), o.optInt("idx"), o.optLong("pos"), o.optBoolean("play", true));
                } catch (Exception e) {
                    emit("{\"t\":\"jamfail\",\"why\":\"start\"}");
                }
            });
        }

        /** Joins a friend's Jam: {"h", "port", "tok"}. */
        @JavascriptInterface public void jamJoin(String json) {
            if (near.host().isEmpty()) {
                emit("{\"t\":\"jamfail\",\"why\":\"wifi\"}");
                return;
            }
            onPlayer(p -> {
                try {
                    JSONObject o = new JSONObject(json);
                    saveCard();
                    Jam.join(MainActivity.this, near, MainActivity.this::emit, new JSONObject(SonataHce.card(MainActivity.this)),
                            o.getString("h"), o.getInt("port"), o.getString("tok"));
                } catch (Exception e) {
                    emit("{\"t\":\"jamfail\",\"why\":\"reach\"}");
                }
            });
        }

        /** Leaves the Jam (guest) or ends it for everyone (host). */
        @JavascriptInterface public void jamLeave() { main.post(Jam::stopAny); }

        @JavascriptInterface public void jamAdd(String songJson, boolean next) {
            Jam j = Jam.cur;
            if (j == null) return;
            try {
                j.add(cardId(), near.host(), near.port(), new JSONObject(songJson), next);
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface public void jamRemove(String key) { Jam j = Jam.cur; if (j != null) j.remove(cardId(), key); }
        @JavascriptInterface public void jamMove(int from, int to) { Jam j = Jam.cur; if (j != null) j.move(from, to); }
        @JavascriptInterface public void jamShelf(String songsJson, boolean replace) {
            Jam j = Jam.cur;
            if (j == null) return;
            try {
                j.shelf(new org.json.JSONArray(songsJson), replace);
            } catch (Exception ignored) {
            }
        }
        @JavascriptInterface public void jamPromote(String memberId) {
            runOnUiThread(() -> { Jam j = Jam.cur; if (j != null) j.promote(memberId); });
        }
        @JavascriptInterface public void jamVote() { Jam j = Jam.cur; if (j != null) j.vote(cardId()); }
        @JavascriptInterface public void jamReact(String e, int line) { Jam j = Jam.cur; if (j != null) j.react(cardId(), e, line); }
        @JavascriptInterface public void jamDuet(boolean on) { Jam j = Jam.cur; if (j != null) j.setDuet(on); }
        @JavascriptInterface public void jamInvite(String host, int port) {
            Jam j = Jam.cur;
            if (j != null && j.host) j.invite(host, port);
            else emit("{\"t\":\"jaminv\",\"ok\":false,\"h\":" + JSONObject.quote(host) + ",\"port\":" + port + "}");
        }

        /** Surround: which part of the room this phone plays (0 = whole song). */
        @JavascriptInterface public void jamSpot(int spot) {
            PlaybackService svc = PlaybackService.instance;
            if (svc != null) svc.space.setSpot(spot);
            Jam j = Jam.cur;
            if (j != null) j.spot(cardId(), spot);
        }

        /** Song offers, friend requests and Jam invites that came in while Sonata's screen wasn't open. */
        @JavascriptInterface public String takePending() { return near == null ? "[]" : near.takePending(); }

        /** Cards from phones that touched ours while Sonata was closed. */
        @JavascriptInterface public String takeTaps() {
            android.content.SharedPreferences sp = getSharedPreferences("sonata", MODE_PRIVATE);
            String s = sp.getString("taps", "[]");
            sp.edit().remove("taps").apply();
            return s;
        }

        /** Opens Google's QR scanner; the result comes back as a "qr" event. */
        @JavascriptInterface public void scanQr() {
            main.post(() -> {
                try {
                    GmsBarcodeScanning.getClient(MainActivity.this).startScan()
                            .addOnSuccessListener(b -> {
                                try {
                                    emit(new JSONObject().put("t", "qr").put("text", b.getRawValue() == null ? "" : b.getRawValue()).toString());
                                } catch (Exception ignored) {
                                }
                            })
                            .addOnFailureListener(e -> emit("{\"t\":\"qr\",\"err\":true}"));
                } catch (Exception e) {
                    emit("{\"t\":\"qr\",\"err\":true}");
                }
            });
        }

        /** Full screen: the phone may turn sideways, the status and navigation bars hide, and the screen stays on. */
        @JavascriptInterface public void setFullscreen(boolean on) { main.post(() -> fullscreen(on)); }

        @JavascriptInterface public void setSpeed(float speed) {
            // during a Jam the Jam sets the speed (to keep phones in step); on a TV it stays normal
            if (Jam.cur != null || (Cast.cur != null && Cast.cur.casting()) || Dlna.on()) return;
            onPlayer(p -> p.setPlaybackSpeed(Math.max(0.25f, Math.min(4f, speed))));
        }

        /** 0 = off, 1 = 3D, 2 = 8D. */
        @JavascriptInterface public void setSpace(int mode) {
            onPlayer(p -> {
                PlaybackService s = PlaybackService.instance;
                if (s != null) s.space.setMode(mode);
            });
        }

        /** Asks Android once to delete several songs (one confirmation for all of them). */
        @JavascriptInterface public void delMany(String idsJson) { main.post(() -> deleteSongs(idsJson)); }

        @JavascriptInterface public void setSkipSilence(boolean on) {
            // during a Jam (or while playing on a TV) skipping silence would put this phone out of step
            boolean off = Jam.cur != null || (Cast.cur != null && Cast.cur.casting()) || Dlna.on();
            onPlayer(p -> p.setSkipSilenceEnabled(on && !off));
        }

        @JavascriptInterface public void sleep(long ms, boolean endOfSong) {
            onPlayer(p -> {
                PlaybackService s = PlaybackService.instance;
                if (s != null) s.sleep(ms, endOfSong);
            });
        }

        @JavascriptInterface public void share(String id, String title) {
            main.post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType("audio/*");
                    i.putExtra(Intent.EXTRA_STREAM, songUri(id));
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, title));
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface public void del(String id) { main.post(() -> deleteSong(id)); }

        @JavascriptInterface public void tagTitle(String id, String title) { main.post(() -> MainActivity.this.tagTitle(id, title)); }

        @JavascriptInterface public void openUrl(String url) { main.post(() -> openExternal(Uri.parse(url))); }
    }
}
