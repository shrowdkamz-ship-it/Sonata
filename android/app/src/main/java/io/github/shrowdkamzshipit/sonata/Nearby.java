package io.github.shrowdkamzshipit.sonata;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Finding other Sonata phones on the same Wi-Fi, and a tiny web server they can talk to.
 *
 * Each phone that is "visible" announces itself on the Wi-Fi (as a "_sonata._tcp" service, the same way
 * printers and TVs show up), with its friend code, name and colour. Phones looking for people nearby
 * listen for those announcements. The little web server answers "who are you?" and receives
 * "I added you as a friend". The Jam feature will use the same server later.
 */
class Nearby {
    static final String TYPE = "_sonata._tcp.";

    private final Context ctx;
    private volatile Consumer<String> emit;
    /** One Wi-Fi server for the whole app, so it keeps answering while Sonata is in the background (and after a tap). */
    private static Nearby shared;
    /** Friend requests, song offers and Jam invites that arrived while Sonata's screen wasn't open. */
    private final java.util.List<String> pending = new java.util.ArrayList<>();
    private final NsdManager nsd;
    private WifiManager.MulticastLock lock;

    private ServerSocket server;
    private int port = -1;
    /** This phone's profile: {"i": friend code, "n": name, "c": colour}. */
    volatile JSONObject me = new JSONObject();

    private NsdManager.RegistrationListener reg;
    private boolean visible = false;
    /** While hosting a Jam, the Jam's code and name are announced too, so friends nearby can join. */
    private volatile String jamTok, jamName;

    void jamTxt(String tok, String name) {
        jamTok = tok;
        jamName = name;
        // hosting a Jam makes you visible so friends can find it; afterwards your own choice applies again
        setVisible(visible || tok != null, true);
    }
    private NsdManager.DiscoveryListener disc;
    private final Map<String, JSONObject> found = new LinkedHashMap<>();
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    /** Songs this phone has offered to friends: secret token -> the song. */
    private final Map<String, android.net.Uri> offered = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> offerSeen = new java.util.HashMap<>();
    private final Map<String, String> offeredName = new java.util.concurrent.ConcurrentHashMap<>();
    /** The tokens of each batch of songs sent, so a batch can be called off. */
    private final Map<String, java.util.List<String>> batchToks = new java.util.concurrent.ConcurrentHashMap<>();
    /** The song download in progress (so Cancel can stop it). */
    private volatile HttpURLConnection recvConn = null;
    private volatile boolean recvStop = false;
    private boolean resolving = false;

    static synchronized Nearby get(Context c) {
        if (shared == null) shared = new Nearby(c, null);
        return shared;
    }

    void setEmit(Consumer<String> e) {
        emit = e;
    }

    /** Hands over what arrived while Sonata's screen wasn't open (the app asks for it when it starts). */
    synchronized String takePending() {
        JSONArray a = new JSONArray();
        for (String m : pending) {
            try {
                a.put(new JSONObject(m));
            } catch (Exception ignored) {
            }
        }
        pending.clear();
        return a.toString();
    }

    private void send(String m) {
        String t = "";
        try {
            t = new JSONObject(m).optString("t");
        } catch (Exception ignored) {
        }
        boolean ask = t.equals("offer") || t.equals("friendreq") || t.equals("jaminvite");
        Consumer<String> e = emit;
        if (e != null) e.accept(m);
        else if (ask) synchronized (this) {
            pending.add(m);
            while (pending.size() > 12) pending.remove(0);
        }
        if (ask && !MainActivity.resumed) Notify.show(ctx, m);
    }

    Nearby(Context ctx, Consumer<String> emit) {
        this.ctx = ctx.getApplicationContext();
        this.emit = emit;
        this.nsd = (NsdManager) this.ctx.getSystemService(Context.NSD_SERVICE);
    }

    // ---------- the little web server ----------

    synchronized int port() {
        if (server != null) return port;
        try {
            for (int p = 47331; p < 47341 && server == null; p++) {
                try {
                    ServerSocket ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new java.net.InetSocketAddress(p));
                    server = ss;
                    port = p;
                } catch (Exception ignored) {
                }
            }
            if (server == null) {
                server = new ServerSocket(0);
                port = server.getLocalPort();
            }
            Thread t = new Thread(this::serve, "sonata-server");
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            port = -1;
        }
        return port;
    }

    private void serve() {
        while (server != null && !server.isClosed()) {
            try {
                Socket s = server.accept();
                new Thread(() -> handle(s)).start();
            } catch (Exception e) {
                return;
            }
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(8000);
            InputStream in = sock.getInputStream();
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String first = r.readLine();
            if (first == null) return;
            int len = 0;
            String line, range = null;
            while ((line = r.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("content-length:")) len = Integer.parseInt(line.substring(15).trim());
                if (line.toLowerCase().startsWith("range:")) range = line.substring(6).trim();
            }
            // Content-Length counts bytes, but we read letters: é, “ ” or an emoji are several bytes each.
            // Count the bytes as they come, or we'd sit waiting for bytes that were already read.
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            long bytes = 0;
            while (bytes < len && sb.length() < 2_000_000) {
                int n = r.read(buf, 0, buf.length);
                if (n < 0) break;
                sb.append(buf, 0, n);
                for (int k = 0; k < n; k++) {
                    char ch = buf[k];
                    if (ch < 0x80) bytes += 1;
                    else if (ch < 0x800) bytes += 2;
                    else if (Character.isHighSurrogate(ch)) bytes += 4;
                    else if (Character.isLowSurrogate(ch)) bytes += 0;
                    else bytes += 3;
                }
            }
            char[] body = sb.toString().toCharArray();
            int got = body.length;
            String path = first.split(" ").length > 1 ? first.split(" ")[1] : "/";
            if (path.startsWith("/song/")) {
                sendSongFile(sock, path.substring(6));
                return;
            }
            if (path.startsWith("/cover/")) {
                sendCover(sock, path.substring(7));
                return;
            }
            if (path.startsWith("/jam/file/") || path.startsWith("/jam/art/") || path.startsWith("/cast/file/") || path.startsWith("/cast/art/")
                    || path.startsWith("/dlna/file/") || path.startsWith("/dlna/art/")) {
                Jam.serveFile(ctx, sock, path.split("\\?")[0], range, first.startsWith("HEAD"));
                return;
            }
            String out = "{}";
            String bodyStr = new String(body, 0, got), q = path.contains("?") ? path.substring(path.indexOf('?') + 1) : "";
            if (path.startsWith("/jam/invite") && first.startsWith("POST")) {
                JSONObject p = new JSONObject(bodyStr);
                p.put("h", sock.getInetAddress().getHostAddress());
                send(new JSONObject().put("t", "jaminvite").put("p", p).toString());
                out = "{\"ok\":true}";
            } else if (path.startsWith("/jam/")) {
                Jam j = Jam.cur;
                out = j == null ? "{\"ok\":false,\"ended\":true}" : j.http(first.split(" ")[0], path, q, bodyStr, sock.getInetAddress().getHostAddress());
            } else if (path.startsWith("/hello")) out = me.toString();
            else if (path.startsWith("/friend") && first.startsWith("POST")) {
                // someone added this phone as a friend: tell the app (it asks whether to add them back)
                JSONObject p = new JSONObject(new String(body, 0, got));
                p.put("h", sock.getInetAddress().getHostAddress());
                send(new JSONObject().put("t", "friendreq").put("p", p).toString());
                out = me.toString();
            } else if (path.startsWith("/xcancel") && first.startsWith("POST")) {
                // the friend you're sending to (or receiving from) pressed Cancel
                JSONObject p = new JSONObject(bodyStr);
                p.put("h", sock.getInetAddress().getHostAddress());
                send(new JSONObject().put("t", "xcancel").put("p", p).toString());
            } else if (path.startsWith("/lyrics") && first.startsWith("POST")) {
                // a friend (or your own other device) sent lyrics and timing only: the app matches them to songs here
                JSONObject p = new JSONObject(bodyStr);
                p.put("h", sock.getInetAddress().getHostAddress());
                send(new JSONObject().put("t", "lyrics").put("p", p).toString());
            } else if (path.startsWith("/offer") && first.startsWith("POST")) {
                // a friend wants to send us a song: the app asks whether to accept
                JSONObject p = new JSONObject(new String(body, 0, got));
                p.put("h", sock.getInetAddress().getHostAddress());
                // if they reached us over a long IPv6 address, download from the plain Wi-Fi address they sent instead
                String ip4 = p.optString("ip");
                if (p.optString("h").contains(":") && ip4.matches("\\d{1,3}(\\.\\d{1,3}){3}")) p.put("h", ip4);
                // the sender retries when it can't hear back; only ask once per batch of songs
                String batch = p.optString("batch");
                JSONObject first1 = p.optJSONObject("song");
                String key = p.optString("i", p.optString("h")) + "|" + (batch.isEmpty() ? (first1 == null ? "" : first1.optString("n")) : batch);
                long now = System.currentTimeMillis(), keep = batch.isEmpty() ? 90_000 : 600_000;
                Long seen;
                synchronized (offerSeen) {
                    seen = offerSeen.get(key);
                    if (seen == null || now - seen > keep) offerSeen.put(key, now);
                }
                if (seen == null || now - seen > keep) send(new JSONObject().put("t", "offer").put("p", p).toString());
            }
            byte[] b = out.getBytes(StandardCharsets.UTF_8);
            OutputStream o = sock.getOutputStream();
            o.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + b.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            o.write(b);
            o.flush();
        } catch (Exception ignored) {
        }
    }

    /** Tells another phone "I added you" (runs in the background). */
    void sendFriend(String host, int toPort) {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + toPort + "/friend").openConnection();
                c.setConnectTimeout(4000);
                c.setReadTimeout(4000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                JSONObject p = new JSONObject(me.toString());
                p.put("port", port());
                byte[] b = p.toString().getBytes(StandardCharsets.UTF_8);
                c.setRequestProperty("Content-Type", "application/json");
                c.getOutputStream().write(b);
                c.getResponseCode();
                c.disconnect();
            } catch (Exception ignored) {
            }
        }).start();
    }

    /** Streams an offered song to the friend who accepted it. */
    /** The cover of a song we offered, sent on its own: covers you set yourself aren't inside the song file. */
    private void sendCover(Socket sock, String token) throws Exception {
        android.net.Uri u = offered.get(token.replaceAll("[^A-Za-z0-9]", ""));
        byte[] pic = null;
        try {
            if (u != null) pic = Art.jpeg(ctx, android.content.ContentUris.parseId(u));
        } catch (Exception ignored) {
        }
        OutputStream o = sock.getOutputStream();
        if (pic == null || pic.length == 0) {
            o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        } else {
            o.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " + pic.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            o.write(pic);
        }
        o.flush();
    }

    /** After a song arrives: if the file has no cover inside it, use the one the sender showed (if any). */
    private void takeCover(String songUrl, android.net.Uri target) {
        try {
            long id = android.content.ContentUris.parseId(target);
            if (Art.jpeg(ctx, id) != null) return; // it has its own
            byte[] pic = Jam.httpBytes(songUrl.replace("/song/", "/cover/"));
            if (pic == null || pic.length == 0 || pic.length > 3_000_000) return;
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(Art.custom(ctx, id, false))) {
                out.write(pic);
            }
        } catch (Exception ignored) {
        }
    }

    private void sendSongFile(Socket sock, String token) throws Exception {
        android.net.Uri u = offered.get(token.replaceAll("[^A-Za-z0-9]", ""));
        OutputStream o = sock.getOutputStream();
        if (u == null) {
            o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        long size = -1;
        try (android.database.Cursor c = ctx.getContentResolver().query(u, new String[]{android.provider.OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) size = c.getLong(0);
        } catch (Exception ignored) {
        }
        xferHold(3 * 60_000);
        String name = offeredName.get(token);
        send(new JSONObject().put("t", "sending").put("tok", token).put("name", name == null ? "" : name).put("pct", 0).toString());
        try (InputStream in = ctx.getContentResolver().openInputStream(u)) {
            if (in == null) throw new java.io.IOException("missing");
            o.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" + (size >= 0 ? "Content-Length: " + size + "\r\n" : "")
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            byte[] buf = new byte[64 * 1024];
            int n;
            long sent = 0, lastReport = 0;
            String key = token.replaceAll("[^A-Za-z0-9]", "");
            while ((n = in.read(buf)) > 0) {
                if (!offered.containsKey(key)) throw new java.io.IOException("cancelled"); // you pressed Cancel
                o.write(buf, 0, n);
                sent += n;
                if (size > 0 && sent - lastReport > 256 * 1024) {
                    lastReport = sent;
                    send(new JSONObject().put("t", "sending").put("tok", token).put("pct", (int) (sent * 100 / size)).toString());
                }
            }
            o.flush();
            send(new JSONObject().put("t", "sending").put("tok", token).put("pct", 100).put("done", true).toString());
        }
    }

    /** While a friend may still be downloading from this phone (or this phone is downloading), the Wi-Fi stays fully
     *  awake and the phone doesn't doze off, even if the screen turns off. Before, a phone whose screen went off after
     *  pressing Send could stop answering, and the songs "didn't come through". Lets go by itself after a few minutes. */
    private android.net.wifi.WifiManager.WifiLock xferWifi;
    private android.os.PowerManager.WakeLock xferWake;
    private final android.os.Handler xferH = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable xferLet = this::xferRelease;

    @SuppressWarnings("deprecation")
    synchronized void xferHold(long ms) {
        try {
            if (xferWifi == null) {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    xferWifi = wm.createWifiLock(Build.VERSION.SDK_INT >= 29 ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "sonata:send");
                    xferWifi.setReferenceCounted(false);
                }
            }
            if (xferWifi != null && !xferWifi.isHeld()) xferWifi.acquire();
            if (xferWake == null) {
                android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    xferWake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "sonata:send");
                    xferWake.setReferenceCounted(false);
                }
            }
            if (xferWake != null) xferWake.acquire(ms + 5000);
        } catch (Exception ignored) {
        }
        xferH.removeCallbacks(xferLet);
        xferH.postDelayed(xferLet, ms);
    }

    synchronized void xferRelease() {
        try {
            if (xferWifi != null && xferWifi.isHeld()) xferWifi.release();
        } catch (Exception ignored) {
        }
        try {
            if (xferWake != null && xferWake.isHeld()) xferWake.release();
        } catch (Exception ignored) {
        }
    }

    /** Offers several songs at once (one request on their phone). Retries reuse the same batch id,
     *  so their phone can tell a repeat from a new offer and doesn't ask twice. */
    void offerSongs(java.util.List<android.net.Uri> songs, JSONArray metas, String host, int toPort, String batch) {
        new Thread(() -> {
            boolean ok = false;
            try {
                xferHold(5 * 60_000); // they have a few minutes to accept and download
                JSONArray list = new JSONArray();
                for (int k = 0; k < songs.size(); k++) {
                    String token = java.util.UUID.randomUUID().toString().replace("-", "");
                    JSONObject m = new JSONObject(metas.getJSONObject(k).toString());
                    offered.put(token, songs.get(k));
                    offeredName.put(token, m.optString("t"));
                    if (batch != null && !batch.isEmpty()) batchToks.computeIfAbsent(batch, b -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(token);
                    m.put("tok", token);
                    list.put(m);
                }
                JSONObject p = new JSONObject(me.toString());
                p.put("port", port());
                p.put("batch", batch == null ? "" : batch);
                p.put("ip", host());
                p.put("songs", list);
                // older Sonata versions read just one song
                p.put("song", list.getJSONObject(0));
                p.put("tok", list.getJSONObject(0).getString("tok"));
                HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + toPort + "/offer").openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(8000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.getOutputStream().write(p.toString().getBytes(StandardCharsets.UTF_8));
                ok = c.getResponseCode() == 200;
                c.disconnect();
            } catch (Exception ignored) {
            }
            try {
                send(new JSONObject().put("t", "offered").put("ok", ok).put("batch", batch == null ? "" : batch).toString());
            } catch (Exception ignored) {
            }
        }).start();
    }

    /** Offers a song to a friend on the Wi-Fi. They accept it in their app, then download it from us. */
    void offerSong(android.net.Uri song, JSONObject meta, String host, int toPort) {
        new Thread(() -> {
            boolean ok = false;
            try {
                xferHold(5 * 60_000);
                String token = java.util.UUID.randomUUID().toString().replace("-", "");
                offered.put(token, song);
                offeredName.put(token, meta.optString("t"));
                JSONObject p = new JSONObject(me.toString());
                p.put("port", port());
                p.put("tok", token);
                p.put("song", meta);
                HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + toPort + "/offer").openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.getOutputStream().write(p.toString().getBytes(StandardCharsets.UTF_8));
                ok = c.getResponseCode() == 200;
                c.disconnect();
            } catch (Exception ignored) {
            }
            try {
                send(new JSONObject().put("t", "offered").put("ok", ok).toString());
            } catch (Exception ignored) {
            }
        }).start();
    }

    /** Sends lyrics (with their timing) to a friend's Sonata; no audio. Reports a "lysent" event. */
    void sendLyrics(String host, int toPort, String json, String batch) {
        new Thread(() -> {
            boolean ok = false;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + toPort + "/lyrics").openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(15000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.getOutputStream().write(json.getBytes(StandardCharsets.UTF_8));
                ok = c.getResponseCode() == 200;
                c.disconnect();
            } catch (Exception ignored) {
            }
            try {
                send(new JSONObject().put("t", "lysent").put("ok", ok).put("batch", batch).toString());
            } catch (Exception ignored) {
            }
        }).start();
    }

    /** Cancel on the sending side: the songs of that batch can't be fetched any more (one on its way stops), and the friend is told. */
    void cancelSend(String batch, String host, int toPort) {
        java.util.List<String> L = batchToks.remove(batch);
        if (L != null) for (String t : L) {
            offered.remove(t);
            offeredName.remove(t);
        }
        if (!host.isEmpty() && toPort > 0) tellCancel(host, toPort, batch, "send");
    }

    /** Cancel on the receiving side: the download stops (the half-downloaded song is deleted), and the sender is told. */
    void cancelReceive(String host, int toPort, String batch) {
        recvStop = true;
        HttpURLConnection c = recvConn;
        if (c != null) new Thread(() -> {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }).start();
        if (!host.isEmpty() && toPort > 0) tellCancel(host, toPort, batch, "recv");
    }

    private void tellCancel(String host, int toPort, String batch, String by) {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + toPort + "/xcancel").openConnection();
                c.setConnectTimeout(4000);
                c.setReadTimeout(4000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                JSONObject p = new JSONObject().put("batch", batch).put("by", by).put("i", me.optString("i")).put("n", me.optString("n"));
                c.setRequestProperty("Content-Type", "application/json");
                c.getOutputStream().write(p.toString().getBytes(StandardCharsets.UTF_8));
                c.getResponseCode();
                c.disconnect();
            } catch (Exception ignored) {
            }
        }).start();
    }

    /** Downloads a song a friend sent into Music/Sonata, reporting progress as "recv" events. */
    void receiveSong(String url, String fileName, String mime) {
        new Thread(() -> {
            String name = fileName.replaceAll("[\\\\/:*?\"<>|]", "_");
            android.net.Uri target = null;
            java.io.File partFile = null;
            recvStop = false;
            try {
                xferHold(3 * 60_000);
                // the sending phone may be slow to answer (its Wi-Fi napping with the screen off): knock up to 4 times
                HttpURLConnection c = null;
                for (int a = 0; a < 4 && c == null; a++) {
                    if (recvStop) throw new java.io.IOException("cancelled");
                    if (a > 0) {
                        send(new JSONObject().put("t", "recv").put("pct", 0).put("retry", a).toString());
                        Thread.sleep(1500L * a);
                    }
                    HttpURLConnection t = null;
                    int rc = -1;
                    try {
                        t = (HttpURLConnection) new URL(url).openConnection();
                        recvConn = t;
                        t.setConnectTimeout(8000);
                        t.setReadTimeout(20000);
                        rc = t.getResponseCode();
                    } catch (java.io.IOException e) {
                        if (t != null) t.disconnect();
                        continue;
                    }
                    if (rc == 200) c = t;
                    else {
                        t.disconnect();
                        if (rc == 404) throw new java.io.IOException("no longer offered"); // they cancelled, or Sonata restarted there
                    }
                }
                if (c == null) throw new java.io.IOException("unreachable");
                recvConn = c;
                long total = c.getContentLengthLong();
                OutputStream out;
                java.io.File file = null;
                if (Build.VERSION.SDK_INT >= 29) {
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put(android.provider.MediaStore.Audio.Media.DISPLAY_NAME, name);
                    v.put(android.provider.MediaStore.Audio.Media.MIME_TYPE, mime == null || mime.isEmpty() ? "audio/mpeg" : mime);
                    v.put(android.provider.MediaStore.Audio.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_MUSIC + "/Sonata");
                    v.put(android.provider.MediaStore.Audio.Media.IS_PENDING, 1);
                    target = ctx.getContentResolver().insert(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
                    if (target == null) throw new java.io.IOException("no space");
                    out = ctx.getContentResolver().openOutputStream(target);
                } else {
                    // Android 9 and older: Music/Sonata needs the storage permission; without it (or if that folder
                    // can't be made) the song goes to Sonata's own music folder, which never needs a permission
                    @SuppressWarnings("deprecation")
                    java.io.File dir = new java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC), "Sonata");
                    boolean canPublic = ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    if (!canPublic || (!dir.exists() && !dir.mkdirs())) {
                        java.io.File own = ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC);
                        if (own == null) own = new java.io.File(ctx.getFilesDir(), "Music");
                        dir = new java.io.File(own, "Sonata");
                    }
                    if (!dir.exists()) dir.mkdirs();
                    file = new java.io.File(dir, name);
                    partFile = file;
                    out = new java.io.FileOutputStream(file);
                }
                long got = 0, lastReport = 0;
                try (InputStream in = c.getInputStream(); OutputStream o = out) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (recvStop) throw new java.io.IOException("cancelled"); // you pressed Cancel
                        o.write(buf, 0, n);
                        got += n;
                        if (got - lastReport > 256 * 1024 && total > 0) {
                            lastReport = got;
                            send(new JSONObject().put("t", "recv").put("pct", (int) (got * 100 / total)).toString());
                        }
                    }
                }
                if (total > 0 && got < total) throw new java.io.IOException("cut off");
                if (Build.VERSION.SDK_INT >= 29) {
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put(android.provider.MediaStore.Audio.Media.IS_PENDING, 0);
                    ctx.getContentResolver().update(target, v, null, null);
                    takeCover(url, target);
                } else {
                    android.media.MediaScannerConnection.scanFile(ctx, new String[]{file.getAbsolutePath()}, null, null);
                }
                recvConn = null;
                send(new JSONObject().put("t", "recv").put("done", true).put("ok", true).put("name", name).toString());
            } catch (Exception e) {
                recvConn = null;
                if (partFile != null) partFile.delete();
                if (target != null) {
                    try {
                        ctx.getContentResolver().delete(target, null, null);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    send(new JSONObject().put("t", "recv").put("done", true).put("ok", false).put("cancelled", recvStop).toString());
                } catch (Exception ignored) {
                }
            }
        }).start();
    }

    /** This phone's address on the Wi-Fi, for friend cards ("" when not on Wi-Fi). */
    @SuppressWarnings("deprecation")
    String host() {
        try {
            WifiManager w = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            int ip = w.getConnectionInfo().getIpAddress();
            if (ip != 0) return (ip & 255) + "." + ((ip >> 8) & 255) + "." + ((ip >> 16) & 255) + "." + ((ip >> 24) & 255);
        } catch (Exception ignored) {
        }
        // no Wi-Fi connection: this phone may be sharing its own hotspot
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName();
                if (!(n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan"))) continue;
                for (java.net.InetAddress a : java.util.Collections.list(ni.getInetAddresses()))
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    // ---------- being visible ----------

    void setVisible(boolean on) {
        visible = on;
        setVisible(on || jamTok != null, true);
    }

    private void setVisible(boolean on, boolean internal) {
        if (reg != null) {
            try {
                nsd.unregisterService(reg);
            } catch (Exception ignored) {
            }
            reg = null;
        }
        if (!on || port() < 0) return;
        String id = me.optString("i", "");
        if (id.isEmpty()) return;
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName("Sonata-" + id);
        info.setServiceType(TYPE);
        info.setPort(port);
        info.setAttribute("i", id);
        info.setAttribute("n", me.optString("n", "Someone"));
        info.setAttribute("c", me.optString("c", "#c9c2ff"));
        if (jamTok != null) {
            info.setAttribute("j", jamTok);
            info.setAttribute("jn", jamName == null ? "" : jamName);
        }
        reg = new NsdManager.RegistrationListener() {
            @Override public void onRegistrationFailed(NsdServiceInfo s, int e) { }
            @Override public void onUnregistrationFailed(NsdServiceInfo s, int e) { }
            @Override public void onServiceRegistered(NsdServiceInfo s) { }
            @Override public void onServiceUnregistered(NsdServiceInfo s) { }
        };
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg);
        } catch (Exception e) {
            reg = null;
        }
    }

    // ---------- looking for people ----------

    void startLooking() {
        if (disc != null) return;
        try {
            WifiManager w = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            lock = w.createMulticastLock("sonata-nearby");
            lock.setReferenceCounted(false);
            lock.acquire();
        } catch (Exception ignored) {
        }
        disc = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { disc = null; }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }

            @Override public void onServiceFound(NsdServiceInfo s) {
                if (s.getServiceName().equals("Sonata-" + me.optString("i"))) return; // that's us
                synchronized (Nearby.this) {
                    toResolve.add(s);
                }
                resolveNext();
            }

            @Override public void onServiceLost(NsdServiceInfo s) {
                synchronized (Nearby.this) {
                    found.remove(s.getServiceName());
                }
                report();
            }
        };
        try {
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, disc);
        } catch (Exception e) {
            disc = null;
        }
    }

    void stopLooking() {
        if (disc != null) {
            try {
                nsd.stopServiceDiscovery(disc);
            } catch (Exception ignored) {
            }
            disc = null;
        }
        if (lock != null) {
            try {
                lock.release();
            } catch (Exception ignored) {
            }
            lock = null;
        }
        synchronized (this) {
            found.clear();
            toResolve.clear();
        }
    }

    /** Older Android can only look up one phone at a time, so they wait in a line. */
    @SuppressWarnings("deprecation")
    private void resolveNext() {
        NsdServiceInfo next;
        synchronized (this) {
            if (resolving || toResolve.isEmpty()) return;
            resolving = true;
            next = toResolve.poll();
        }
        try {
            nsd.resolveService(next, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo s, int e) { done(); }

                @Override public void onServiceResolved(NsdServiceInfo s) {
                    try {
                        JSONObject p = new JSONObject();
                        Map<String, byte[]> a = s.getAttributes();
                        p.put("i", str(a.get("i")));
                        p.put("n", str(a.get("n")));
                        p.put("c", str(a.get("c")));
                        p.put("j", str(a.get("j")));
                        p.put("jn", str(a.get("jn")));
                        InetAddress h = s.getHost();
                        if (Build.VERSION.SDK_INT >= 34 && !s.getHostAddresses().isEmpty()) {
                            h = s.getHostAddresses().get(0);
                            for (InetAddress x : s.getHostAddresses()) if (x instanceof java.net.Inet4Address) { h = x; break; } // plain Wi-Fi address first
                        }
                        p.put("h", h == null ? "" : h.getHostAddress());
                        p.put("port", s.getPort());
                        if (!p.optString("i").isEmpty()) {
                            synchronized (Nearby.this) {
                                found.put(s.getServiceName(), p);
                            }
                            report();
                        }
                    } catch (Exception ignored) {
                    }
                    done();
                }

                private void done() {
                    synchronized (Nearby.this) {
                        resolving = false;
                    }
                    resolveNext();
                }
            });
        } catch (Exception e) {
            synchronized (this) {
                resolving = false;
            }
        }
    }

    private static String str(byte[] b) {
        return b == null ? "" : new String(b, StandardCharsets.UTF_8);
    }

    private void report() {
        JSONArray a = new JSONArray();
        synchronized (this) {
            for (JSONObject p : found.values()) a.put(p);
        }
        try {
            send(new JSONObject().put("t", "near").put("list", a).toString());
        } catch (Exception ignored) {
        }
    }

    void close() {
        setVisible(false);
        stopLooking();
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        server = null;
    }
}
