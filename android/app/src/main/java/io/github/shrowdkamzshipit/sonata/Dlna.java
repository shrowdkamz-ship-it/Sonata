package io.github.shrowdkamzshipit.sonata;

import android.content.ContentUris;
import android.content.Context;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Play on TV for TVs without Google Cast (most Samsung, LG, Sony, Hisense... TVs): the older DLNA / UPnP way.
 * The phone finds "media renderers" on the Wi-Fi, hands the TV a link to the song (served by the phone) and
 * tells it play / pause / seek / volume. The TV shows its own built-in music screen.
 * Like Google Cast, the phone's own player keeps playing muted as the queue and clock, and follows the TV.
 */
final class Dlna {
    static volatile Dlna cur;
    static volatile String token = null; // only links with this secret are served (/dlna/file/<token>/<id>)

    private static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final String RC = "urn:schemas-upnp-org:service:RenderingControl:1";

    private final Context ctx;
    private final Consumer<String> emit;
    private final Nearby near;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor(); // TV commands, one at a time, in order
    private final Map<String, Dev> devs = new LinkedHashMap<>();

    static final class Dev {
        String id, name, model, avt, rc, location;
        long seen;
    }

    private Dev on; // the TV we're playing on
    private boolean connecting = false;
    private ExoPlayer local;
    private String loadedId = null;
    private long loadedAt = 0, cmdAt = 0, quietSeekUntil = 0, echoUntil = 0;
    private Boolean echoPwr = null;
    private int volume = 30;
    private boolean tvWasPlaying = false;
    private int misses = 0;

    static Dlna init(Context ctx, Consumer<String> emit, Nearby near) {
        cur = new Dlna(ctx, emit, near);
        return cur;
    }

    private Dlna(Context ctx, Consumer<String> emit, Nearby near) {
        this.ctx = ctx.getApplicationContext();
        this.emit = emit;
        this.near = near;
    }

    static boolean on() {
        Dlna d = cur;
        return d != null && d.on != null;
    }

    boolean casting() {
        return on != null;
    }

    // ==================== finding TVs ====================

    private volatile boolean searching = false;
    // what the last search saw (shown small under the TV list, to help when a TV doesn't appear)
    private volatile int diagSent, diagAnswers, diagNotify, diagDescribed, diagFailed;
    private volatile String diagErr = "";

    /**
     * Asks the Wi-Fi "any TVs that can play music?" (SSDP) and reads each answer's description.
     * The question goes out over the Wi-Fi itself (not mobile data), three ways, several times over 8 seconds,
     * and we also listen for TVs announcing themselves.
     */
    void scan() {
        if (searching) return;
        searching = true;
        diagSent = diagAnswers = diagNotify = diagDescribed = diagFailed = 0;
        diagErr = "";
        new Thread(() -> {
            WifiManager.MulticastLock lock = null;
            try {
                WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    lock = wm.createMulticastLock("sonata:dlna");
                    lock.setReferenceCounted(false);
                    lock.acquire();
                }
            } catch (Exception e) {
                diagErr = "lock";
            }
            android.net.Network wifi = wifiNetwork();
            java.net.NetworkInterface nif = wifiInterface();
            Thread listen = new Thread(() -> listenNotify(nif), "dlna-notify");
            listen.setDaemon(true);
            listen.start();
            java.net.MulticastSocket s = null;
            try {
                s = new java.net.MulticastSocket(null);
                s.setReuseAddress(true);
                String ip = near.host();
                s.bind(ip.isEmpty() ? new java.net.InetSocketAddress(0) : new java.net.InetSocketAddress(InetAddress.getByName(ip), 0));
                if (wifi != null) try {
                    wifi.bindSocket(s); // send over the Wi-Fi, even if mobile data is on
                } catch (Exception ignored) {
                }
                if (nif != null) try {
                    s.setNetworkInterface(nif);
                } catch (Exception ignored) {
                }
                s.setTimeToLive(4);
                s.setSoTimeout(500);
                InetAddress group = InetAddress.getByName("239.255.255.250");
                String[] targets = {"urn:schemas-upnp-org:device:MediaRenderer:1", AVT, "upnp:rootdevice"};
                long start = System.currentTimeMillis(), until = start + 8000;
                long[] at = {0, 700, 2000, 4500};
                int next = 0;
                while (System.currentTimeMillis() < until) {
                    if (next < at.length && System.currentTimeMillis() - start >= at[next]) {
                        for (String st : targets) {
                            byte[] q = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: " + st + "\r\nUSER-AGENT: Android/1 UPnP/1.1 Sonata/1\r\n\r\n").getBytes(StandardCharsets.UTF_8);
                            try {
                                s.send(new DatagramPacket(q, q.length, group, 1900));
                                diagSent++;
                            } catch (Exception e) {
                                diagErr = "send: " + e.getClass().getSimpleName();
                            }
                        }
                        next++;
                    }
                    try {
                        byte[] buf = new byte[2048];
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        s.receive(p);
                        diagAnswers++;
                        String loc = header(new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8), "location");
                        if (loc != null && onLan(loc)) describeLater(loc);
                    } catch (SocketTimeoutException ignored) {
                    }
                }
            } catch (Exception e) {
                diagErr = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            } finally {
                if (s != null) s.close();
                try {
                    Thread.sleep(1500); // let the last descriptions arrive
                } catch (Exception ignored) {
                }
                if (lock != null) try {
                    lock.release();
                } catch (Exception ignored) {
                }
                searching = false;
                devicesChanged();
            }
        }, "dlna-scan").start();
    }

    /** TVs also announce themselves now and then ("NOTIFY ... ssdp:alive"): catch those while searching. */
    private void listenNotify(java.net.NetworkInterface nif) {
        java.net.MulticastSocket m = null;
        try {
            m = new java.net.MulticastSocket(null);
            m.setReuseAddress(true);
            m.bind(new java.net.InetSocketAddress(1900));
            InetAddress group = InetAddress.getByName("239.255.255.250");
            if (nif != null) m.joinGroup(new java.net.InetSocketAddress(group, 1900), nif);
            else m.joinGroup(group);
            m.setSoTimeout(500);
            long until = System.currentTimeMillis() + 8000;
            while (System.currentTimeMillis() < until) {
                try {
                    byte[] buf = new byte[2048];
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    m.receive(p);
                    String r = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    if (!r.startsWith("NOTIFY")) continue;
                    diagNotify++;
                    String loc = header(r, "location");
                    if (loc != null && onLan(loc)) describeLater(loc);
                } catch (SocketTimeoutException ignored) {
                }
            }
        } catch (Exception e) {
            if (diagErr.isEmpty()) diagErr = "listen: " + e.getClass().getSimpleName();
        } finally {
            if (m != null) m.close();
        }
    }

    private final ExecutorService describers = Executors.newFixedThreadPool(3);

    private void describeLater(String loc) {
        describers.execute(() -> describe(loc));
    }

    private android.net.Network wifiNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c != null && c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return n;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private java.net.NetworkInterface wifiInterface() {
        try {
            String ip = near.host();
            if (!ip.isEmpty()) {
                java.net.NetworkInterface n = java.net.NetworkInterface.getByInetAddress(InetAddress.getByName(ip));
                if (n != null) return n;
            }
            return java.net.NetworkInterface.getByName("wlan0");
        } catch (Exception e) {
            return null;
        }
    }

    /** A short line about the last search, for the TV list. */
    String diag() {
        int playable;
        synchronized (devs) {
            playable = devs.size();
        }
        return "Other TVs: asked " + diagSent + "×, " + diagAnswers + " answers, " + diagNotify + " announcements, "
                + diagDescribed + " devices read" + (diagFailed > 0 ? " (" + diagFailed + " unreadable)" : "") + ", " + playable + " can play music"
                + (diagErr.isEmpty() ? "" : " · " + diagErr);
    }

    private final Map<String, Long> described = java.util.Collections.synchronizedMap(new LinkedHashMap<>());

    /** Reads a TV's description: its name and where to send play / pause / volume. */
    private void describe(String loc) {
        Long t = described.get(loc);
        long now = System.currentTimeMillis();
        if (t != null && now - t < 60_000) {
            synchronized (devs) {
                for (Dev d : devs.values()) if (loc.equals(d.location)) d.seen = now;
            }
            return;
        }
        described.put(loc, now);
        try {
            String x = httpGet(loc, 3000);
            if (x == null) {
                diagFailed++;
                described.remove(loc); // try again next search
                return;
            }
            diagDescribed++;
            if (!x.contains("MediaRenderer") && !x.contains("AVTransport")) return;
            String udn = tag(x, "UDN");
            String name = tag(x, "friendlyName");
            String avt = null, rc = null;
            Matcher m = Pattern.compile("<service>(.*?)</service>", Pattern.DOTALL).matcher(x);
            while (m.find()) {
                String sv = m.group(1);
                String type = tag(sv, "serviceType"), ctl = tag(sv, "controlURL");
                if (type == null || ctl == null) continue;
                if (type.startsWith("urn:schemas-upnp-org:service:AVTransport:")) avt = resolve(loc, x, ctl);
                if (type.startsWith("urn:schemas-upnp-org:service:RenderingControl:")) rc = resolve(loc, x, ctl);
            }
            if (avt == null) return;
            Dev d = new Dev();
            d.id = "dlna:" + (udn == null ? loc : udn.replaceAll("[^A-Za-z0-9:-]", ""));
            d.name = unxml(name == null ? "TV" : name).replaceFirst("^\\[(TV|Tv|tv)\\]\\s*", "").trim(); // Samsung puts "[TV]" in front
            String man = tag(x, "manufacturer"), model = tag(x, "modelName");
            d.model = unxml(((man == null ? "" : man) + " " + (model == null ? "" : model)).trim());
            d.avt = avt;
            d.rc = rc;
            d.location = loc;
            d.seen = now;
            synchronized (devs) {
                devs.put(d.id, d);
            }
            devicesChanged();
        } catch (Exception ignored) {
        }
    }

    /** The TVs found in the last few minutes, for the Play on TV list (added to the Google Cast ones). */
    void addTo(JSONArray a) {
        long now = System.currentTimeMillis();
        synchronized (devs) {
            for (Dev d : devs.values()) {
                if (now - d.seen > 5 * 60_000 && (on == null || !on.id.equals(d.id))) continue;
                try {
                    a.put(new JSONObject().put("id", d.id).put("n", d.name).put("d", d.model).put("on", on != null && on.id.equals(d.id))
                            .put("ready", true).put("kind", "dlna"));
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void devicesChanged() {
        main.post(() -> {
            Cast c = Cast.cur;
            if (c != null) c.sendDevices();
            else {
                JSONArray a = new JSONArray();
                addTo(a);
                try {
                    emit.accept(new JSONObject().put("t", "castdevs").put("list", a).toString());
                } catch (Exception ignored) {
                }
            }
        });
    }

    // ==================== playing on a TV ====================

    void select(String id) {
        Dev d;
        synchronized (devs) {
            d = devs.get(id);
        }
        if (d == null) {
            state("fail", "");
            return;
        }
        if (on != null && on.id.equals(id)) {
            state("on", d.name);
            return;
        }
        if (on != null) stop();
        byte[] b = new byte[12];
        new SecureRandom().nextBytes(b);
        StringBuilder t = new StringBuilder();
        for (byte x : b) t.append(String.format("%02x", x));
        token = t.toString();
        near.port(); // make sure the phone's Wi-Fi server is running
        connecting = true;
        state("connecting", d.name);
        net.execute(() -> {
            // Say hello: if the TV answers about its state, it's reachable and willing
            String r = soap(d.avt, AVT, "GetTransportInfo", "<InstanceID>0</InstanceID>");
            if (r == null) {
                main.post(() -> {
                    connecting = false;
                    token = null;
                    state("fail", d.name);
                });
                return;
            }
            if (d.rc != null) {
                String v = soap(d.rc, RC, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>");
                String cv = v == null ? null : tag(v, "CurrentVolume");
                try {
                    if (cv != null) volume = Integer.parseInt(cv.trim());
                } catch (Exception ignored) {
                }
            }
            main.post(() -> {
                connecting = false;
                on = d;
                loadedId = null;
                tvWasPlaying = false;
                misses = 0;
                Jam.keepAwake(ctx, true);
                state("on", d.name);
                bindLocal();
                main.removeCallbacks(tick);
                main.postDelayed(tick, 2500);
            });
        });
    }

    /** Stop playing on the TV and go back to the phone. The phone's player only takes orders on the main thread,
     *  and the Stop button calls from another one: so hop over first (doing it here crashed halfway before). */
    void stop() {
        main.post(() -> {
            Dev d = on;
            if (d == null) return;
            net.execute(() -> soap(d.avt, AVT, "Stop", "<InstanceID>0</InstanceID>"));
            try {
                detach();
            } catch (Exception e) {
                on = null;
                token = null;
                loadedId = null;
            }
            state("off", d.name);
        });
    }

    void volume(double v) {
        Dev d = on;
        if (d == null || d.rc == null) return;
        volume = (int) Math.round(Math.max(0, Math.min(1, v)) * 100);
        int vol = volume;
        net.execute(() -> soap(d.rc, RC, "SetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>" + vol + "</DesiredVolume>"));
    }

    /** The phone's volume buttons change the TV's volume. */
    boolean volumeKey(boolean up) {
        if (on == null) return false;
        volume(Math.max(0, Math.min(100, volume + (up ? 4 : -4))) / 100.0);
        state("on", on.name);
        return true;
    }

    String stateJson() {
        try {
            return new JSONObject().put("st", on != null ? "on" : "off").put("n", on == null ? "" : on.name).put("vol", volume / 100.0).put("kind", "dlna").toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private void state(String st, String name) {
        try {
            emit.accept(new JSONObject().put("t", "cast").put("st", st).put("n", name == null ? "" : name).put("vol", volume / 100.0).put("kind", "dlna").toString());
        } catch (Exception ignored) {
        }
    }

    /** Hook into the phone's player and mute it: the TV plays the sound now. */
    void bindLocal() {
        main.post(() -> {
            if (on == null) return;
            PlaybackService svc = PlaybackService.instance;
            ExoPlayer x = svc == null ? null : svc.player;
            if (x == null || x == local) {
                if (x == local && x != null) loadCurrent();
                return;
            }
            if (local != null) local.removeListener(follow);
            local = x;
            x.addListener(follow);
            x.setVolume(0f);
            x.setPlaybackParameters(PlaybackParameters.DEFAULT);
            loadCurrent();
        });
    }

    private void detach() {
        main.removeCallbacks(tick);
        if (local != null) {
            local.removeListener(follow);
            local.setVolume(1f);
            local = null;
        }
        on = null;
        token = null;
        loadedId = null;
        if (Jam.cur == null) Jam.keepAwake(ctx, false);
    }

    private final Player.Listener follow = new Player.Listener() {
        @Override public void onMediaItemTransition(MediaItem item, int reason) { loadCurrent(); }

        @Override public void onPlayWhenReadyChanged(boolean pwr, int reason) {
            Dev d = on;
            if (d == null || loadedId == null) return;
            if (echoPwr != null && echoPwr == pwr && System.currentTimeMillis() < echoUntil) {
                echoPwr = null; // the phone only did this because the TV did
                return;
            }
            echoPwr = null;
            cmdAt = System.currentTimeMillis();
            net.execute(() -> soap(d.avt, AVT, pwr ? "Play" : "Pause", pwr ? "<InstanceID>0</InstanceID><Speed>1</Speed>" : "<InstanceID>0</InstanceID>"));
        }

        @Override public void onPositionDiscontinuity(Player.PositionInfo o, Player.PositionInfo n, int reason) {
            Dev d = on;
            if (reason != Player.DISCONTINUITY_REASON_SEEK || d == null || local == null) return;
            if (o.mediaItemIndex != n.mediaItemIndex || System.currentTimeMillis() < quietSeekUntil) return;
            cmdAt = System.currentTimeMillis();
            String to = hms(local.getCurrentPosition());
            net.execute(() -> soap(d.avt, AVT, "Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>" + to + "</Target>"));
        }

        @Override public void onPlaybackStateChanged(int st) {
            Dev d = on;
            if (st == Player.STATE_IDLE && local != null && local.getMediaItemCount() == 0 && d != null) {
                net.execute(() -> soap(d.avt, AVT, "Stop", "<InstanceID>0</InstanceID>"));
                loadedId = null;
            }
        }
    };

    /** Hands the TV the song that's playing on the phone (with its name, artist and cover). */
    private void loadCurrent() {
        Dev d = on;
        if (d == null || local == null) return;
        MediaItem mi = local.getCurrentMediaItem();
        if (mi == null || mi.mediaId == null || !mi.mediaId.matches("\\d+")) return;
        String id = mi.mediaId;
        if (id.equals(loadedId)) return;
        String host = near.host();
        int port = near.port();
        if (host.isEmpty() || port <= 0 || token == null) {
            state("nowifi", "");
            return;
        }
        Uri u = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
        String mime = null;
        try {
            mime = ctx.getContentResolver().getType(u);
        } catch (Exception ignored) {
        }
        if (mime == null) mime = "audio/mpeg";
        String base = "http://" + host + ":" + port + "/dlna/";
        String file = base + "file/" + token + "/" + id, art = base + "art/" + token + "/" + id;
        androidx.media3.common.MediaMetadata m = mi.mediaMetadata;
        String title = m.title == null ? "Song" : m.title.toString(), artist = m.artist == null ? "" : m.artist.toString(), album = m.albumTitle == null ? "" : m.albumTitle.toString();
        long dur = local.getDuration();
        String didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">"
                + "<item id=\"" + id + "\" parentID=\"0\" restricted=\"1\"><dc:title>" + xml(title) + "</dc:title><dc:creator>" + xml(artist) + "</dc:creator>"
                + "<upnp:artist>" + xml(artist) + "</upnp:artist><upnp:album>" + xml(album) + "</upnp:album><upnp:class>object.item.audioItem.musicTrack</upnp:class>"
                + "<upnp:albumArtURI dlna:profileID=\"JPEG_TN\">" + xml(art) + "</upnp:albumArtURI>"
                + "<res protocolInfo=\"http-get:*:" + mime + ":" + features(mime) + "\"" + (dur > 0 ? " duration=\"" + hms(dur) + ".000\"" : "") + ">" + xml(file) + "</res></item></DIDL-Lite>";
        boolean play = local.getPlayWhenReady();
        long startAt = Math.max(0, local.getCurrentPosition());
        loadedId = id;
        loadedAt = System.currentTimeMillis();
        cmdAt = loadedAt;
        tvWasPlaying = false;
        net.execute(() -> {
            String args = "<InstanceID>0</InstanceID><CurrentURI>" + xml(file) + "</CurrentURI><CurrentURIMetaData>" + xml(didl) + "</CurrentURIMetaData>";
            String r = soap(d.avt, AVT, "SetAVTransportURI", args);
            if (r == null) {
                // some TVs only take a new song once stopped
                soap(d.avt, AVT, "Stop", "<InstanceID>0</InstanceID>");
                r = soap(d.avt, AVT, "SetAVTransportURI", args);
            }
            if (r == null) {
                main.post(() -> state("songfail", title));
                return;
            }
            if (play) soap(d.avt, AVT, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>");
            if (startAt > 3000) soap(d.avt, AVT, "Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>" + hms(startAt) + "</Target>");
        });
    }

    /**
     * Once a second: where is the TV? The phone (muted) follows it, so the songs change at the same moment,
     * and play / pause pressed on the TV's own remote shows up on the phone too.
     */
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            Dev d = on;
            if (d == null) return;
            net.execute(() -> {
                String ti = soap(d.avt, AVT, "GetTransportInfo", "<InstanceID>0</InstanceID>");
                String pi = ti == null ? null : soap(d.avt, AVT, "GetPositionInfo", "<InstanceID>0</InstanceID>");
                String stTv = ti == null ? null : tag(ti, "CurrentTransportState");
                long pos = pi == null ? -1 : parseHms(tag(pi, "RelTime"));
                main.post(() -> follow(stTv, pos));
            });
            main.postDelayed(this, 1000);
        }
    };

    private void follow(String st, long pos) {
        if (on == null || local == null) return;
        if (st == null) {
            if (++misses >= 12) { // about 12 seconds without an answer: the TV is gone (off, or left the Wi-Fi)
                String n = on.name;
                detach();
                state("lost", n);
            }
            return;
        }
        misses = 0;
        long now = System.currentTimeMillis();
        boolean recent = now - cmdAt < 3000 || now - loadedAt < 4000; // we just told the TV something: give it time
        boolean playing = "PLAYING".equals(st), paused = "PAUSED_PLAYBACK".equals(st);
        if (playing) tvWasPlaying = true;
        if (recent) return;
        if (playing && !local.getPlayWhenReady()) {
            echoPwr = true;
            echoUntil = now + 2000;
            local.play(); // play pressed on the TV's remote
        } else if (paused && local.getPlayWhenReady()) {
            echoPwr = false;
            echoUntil = now + 2000;
            local.pause(); // pause pressed on the TV's remote
        }
        if (playing && pos >= 0) {
            long drift = local.getCurrentPosition() - pos;
            if (Math.abs(drift) > 2000) {
                quietSeekUntil = now + 1500;
                local.seekTo(pos); // the phone follows the TV
            }
        }
        if ("STOPPED".equals(st) && tvWasPlaying && local.getPlayWhenReady()) {
            long dur = local.getDuration();
            if (dur > 0 && local.getCurrentPosition() < dur - 4000) {
                // stopped on the TV mid-song (its own remote): stop here too
                echoPwr = false;
                echoUntil = now + 2000;
                local.pause();
            }
            tvWasPlaying = false;
        }
    }

    // ==================== serving the song and cover ====================

    /** The DLNA "what this file is" note the TV wants beside the link and in the reply. */
    static String features(String mime) {
        String pn = "audio/mpeg".equals(mime) ? "DLNA.ORG_PN=MP3;" : ("audio/mp4".equals(mime) || "audio/x-m4a".equals(mime) || "audio/aac".equals(mime)) ? "DLNA.ORG_PN=AAC_ISO_320;" : "";
        return pn + "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";
    }

    // ==================== small helpers ====================

    /** A SOAP command to the TV. Returns its answer, or null if it failed. Runs on the network thread. */
    private static String soap(String url, String service, String action, String args) {
        try {
            String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                    + "<u:" + action + " xmlns:u=\"" + service + "\">" + args + "</u:" + action + "></s:Body></s:Envelope>";
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(4000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            c.setRequestProperty("SOAPACTION", "\"" + service + "#" + action + "\"");
            c.setRequestProperty("Connection", "close");
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(b.length);
            try (OutputStream o = c.getOutputStream()) {
                o.write(b);
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String r = in == null ? "" : read(in);
            c.disconnect();
            return code >= 200 && code < 300 ? r : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String httpGet(String url, int timeout) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            String r = c.getResponseCode() == 200 ? read(c.getInputStream()) : null;
            c.disconnect();
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    private static String read(InputStream in) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0 && o.size() < 512 * 1024) o.write(buf, 0, n);
        in.close();
        return o.toString("UTF-8");
    }

    private static String header(String resp, String name) {
        for (String line : resp.split("\r?\n")) {
            int i = line.indexOf(':');
            if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase(name)) return line.substring(i + 1).trim();
        }
        return null;
    }

    /** The text inside <name>...</name> (any namespace prefix). */
    static String tag(String x, String name) {
        Matcher m = Pattern.compile("<(?:[A-Za-z0-9]+:)?" + name + "(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9]+:)?" + name + ">", Pattern.DOTALL).matcher(x);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String resolve(String loc, String xml, String ctl) {
        try {
            if (ctl.startsWith("http://")) return ctl;
            String base = tag(xml, "URLBase");
            URL b = new URL(base != null && base.startsWith("http") ? base : loc);
            return new URL(b, ctl.startsWith("/") ? ctl : "/" + ctl).toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Only talk to devices on the local network. */
    private static boolean onLan(String url) {
        try {
            String h = new URL(url).getHost();
            InetAddress a = InetAddress.getByName(h);
            return a.isSiteLocalAddress() || a.isLinkLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }

    static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static String unxml(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }

    static String hms(long ms) {
        long s = Math.max(0, ms) / 1000;
        return String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
    }

    static long parseHms(String t) {
        if (t == null || !t.matches("\\d+:\\d{1,2}:\\d{1,2}(\\.\\d+)?")) return -1;
        String[] p = t.split(":");
        double sec = Double.parseDouble(p[2]);
        return (Long.parseLong(p[0]) * 3600 + Long.parseLong(p[1]) * 60) * 1000 + Math.round(sec * 1000);
    }
}
