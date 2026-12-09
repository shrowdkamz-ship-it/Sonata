package io.github.shrowdkamzshipit.sonata;

import android.content.ContentUris;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Jam: friends on the same Wi-Fi listening to the same song at the same time, each on their own phone.
 *
 * One phone hosts. Its player decides what plays and when. The other phones ("guests") ask the host about
 * twice a second where it is, work out the difference between the two phones' clocks, and keep their own
 * player in step: a big gap means jumping to the right spot, a small one means playing a tiny bit faster
 * or slower until they line up (so you don't hear a jump).
 *
 * Songs come straight from whichever phone has them: the host's own songs from the host, a guest's song
 * from that guest. Everything is protected by the Jam's secret code, which only the people in it know.
 */
final class Jam {
    static volatile Jam cur;

    final boolean host;
    final String token;
    private final Context ctx;
    private final Nearby near;
    private final Consumer<String> emit;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final JSONObject me;

    // the Jam (the host decides; guests keep the last copy they got)
    private final List<JSONObject> items = new ArrayList<>();
    private final LinkedHashMap<String, JSONObject> members = new LinkedHashMap<>();
    private final Set<String> votes = new HashSet<>();
    private String voteKey = "";
    private final ArrayList<JSONObject> reactions = new ArrayList<>();
    private int reactSeq = 0, seq = 0;
    private boolean duet = false;
    private String name;

    // where the host's player is (updated on the main thread, read by the web server)
    private volatile long snapAt, snapPos;
    private volatile boolean snapPlaying;
    private volatile int snapIdx = -1;

    // guest
    private volatile String hostAddr;
    private volatile int hostPort;
    // after handing the Jam to someone else: where it went (told to friends who still ask us)
    private volatile String movedH;
    private volatile int movedP;
    private volatile long offset;
    private long bestRtt = 1_000_000L; // "no good answer yet" (big, but adding to it can't overflow)
    private volatile JSONObject state;
    private String loadedKey = "";
    volatile boolean localPause = false;
    private volatile boolean running = true;
    private int fails = 0;
    private float speedNow = 1f;
    private long lastSeek = 0, seekLead = 300;
    private boolean afterSeek = false;
    // staying in time: the middle of the last few readings (one shaky reading can't set it off), a pause to settle after a
    // jump, at most a few jumps a while, and small gaps closed by playing a touch faster or slower instead of jumping
    private final long[] driftWin = new long[5];
    private int driftN = 0, seekCount = 0;
    private long settleUntil = 0, seekWindowStart = 0;
    private boolean fixing = false;

    private Jam(Context ctx, Nearby near, Consumer<String> emit, JSONObject me, boolean host, String token) {
        this.ctx = ctx.getApplicationContext();
        this.near = near;
        this.emit = emit;
        this.me = me;
        this.host = host;
        this.token = token;
    }

    // While in a Jam, the phone's Wi-Fi stays fully awake (even with Sonata in the background and the music paused):
    // otherwise Android lets it nap, the Jam loses touch with the host and stops.
    private static android.net.wifi.WifiManager.WifiLock wifiLock;

    @SuppressWarnings("deprecation")
    static synchronized void keepAwake(Context ctx, boolean on) {
        try {
            if (on) {
                if (wifiLock == null) {
                    android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        wifiLock = wm.createWifiLock(Build.VERSION.SDK_INT >= 29 ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                                : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "sonata:jam");
                        wifiLock.setReferenceCounted(false);
                    }
                }
                if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
            } else if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        try {
            ExoPlayer p = player();
            if (p != null) p.setWakeMode(on ? C.WAKE_MODE_NETWORK : C.WAKE_MODE_LOCAL);
        } catch (Exception ignored) {
        }
    }

    private static ExoPlayer player() {
        PlaybackService s = PlaybackService.instance;
        return s == null ? null : s.player;
    }

    static boolean guest() {
        Jam j = cur;
        return j != null && !j.host;
    }

    static boolean hosting() {
        Jam j = cur;
        return j != null && j.host;
    }

    // ==================== hosting ====================

    /** Starts a Jam with these songs (from the host's queue), at this song and position. Main thread. */
    static Jam startHost(Context ctx, Nearby near, Consumer<String> emit, JSONObject me, JSONArray songs, int idx, long pos, boolean play) {
        stopAny();
        byte[] r = new byte[8];
        new java.security.SecureRandom().nextBytes(r);
        StringBuilder t = new StringBuilder();
        for (byte b : r) t.append(String.format("%02x", b));
        Jam j = new Jam(ctx, near, emit, me, true, t.toString());
        j.name = me.optString("n", "Someone");
        try {
            JSONObject m = new JSONObject(me.toString());
            m.put("seen", SystemClock.elapsedRealtime());
            m.put("host", true);
            j.members.put(me.optString("i"), m);
            for (int i = 0; i < songs.length(); i++) {
                JSONObject s = songs.getJSONObject(i);
                j.items.add(j.ownItem(s));
            }
        } catch (Exception ignored) {
        }
        cur = j;
        keepAwake(ctx, true);
        ExoPlayer p = player();
        if (p != null) {
            List<MediaItem> list = new ArrayList<>();
            for (JSONObject it : j.items) list.add(j.mediaItem(it));
            p.setShuffleModeEnabled(false);
            p.setSkipSilenceEnabled(false);
            p.setPlaybackParameters(new PlaybackParameters(1f));
            if (!list.isEmpty()) {
                p.setMediaItems(list, Math.max(0, Math.min(idx, list.size() - 1)), Math.max(0, pos));
                p.prepare();
                p.setPlayWhenReady(play);
            }
        }
        near.jamTxt(j.token, j.name);
        j.main.post(j.hostTick);
        return j;
    }

    private int keySeq = 0;

    /** A song from this phone, ready for the Jam's list. */
    private JSONObject ownItem(JSONObject s) throws Exception {
        JSONObject it = new JSONObject();
        it.put("k", me.optString("i") + "-" + (++keySeq) + "-" + SystemClock.elapsedRealtime() % 100000);
        it.put("id", s.optString("id"));
        it.put("t", s.optString("t"));
        it.put("a", s.optString("a"));
        it.put("al", s.optString("al"));
        it.put("d", s.optLong("d"));
        it.put("ly", s.optString("ly", ""));
        it.put("by", me.optString("i"));
        it.put("oh", near.host());
        it.put("op", near.port());
        if (s.optBoolean("sh")) it.put("sh", true); // from a shelf the host played: friends' songs go before these
        return it;
    }

    /** What to give the player for a song in the Jam: our own file, or the address of the phone that has it. */
    private MediaItem mediaItem(JSONObject it) {
        boolean mine = it.optString("by").equals(me.optString("i"));
        String id = it.optString("id");
        MediaMetadata.Builder meta = new MediaMetadata.Builder().setTitle(it.optString("t")).setArtist(it.optString("a"))
                .setAlbumTitle(it.optString("al"));
        Uri uri;
        if (mine) {
            uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
            meta.setArtworkUri(Art.uriFor(id));
        } else {
            String base = "http://" + it.optString("oh") + ":" + it.optInt("op") + "/jam/";
            uri = Uri.parse(base + "file/" + token + "/" + id);
            meta.setArtworkUri(Uri.parse(base + "art/" + token + "/" + id));
        }
        return new MediaItem.Builder().setMediaId("jam:" + it.optString("k")).setUri(uri).setMediaMetadata(meta.build()).build();
    }

    private final Runnable hostTick = new Runnable() {
        int n = 0;

        @Override
        public void run() {
            if (cur != Jam.this || !running) return;
            ExoPlayer p = player();
            if (p != null) {
                snapAt = SystemClock.elapsedRealtime();
                snapPos = p.getCurrentPosition();
                snapPlaying = p.isPlaying() || (p.getPlayWhenReady() && p.getPlaybackState() == Player.STATE_BUFFERING);
                int idx = p.getCurrentMediaItemIndex();
                synchronized (Jam.this) {
                    if (idx != snapIdx) {
                        snapIdx = idx;
                        votes.clear();
                        seq++;
                    }
                    // friends who stopped asking (left the Wi-Fi, closed the app) drop out after a while
                    Iterator<JSONObject> it = members.values().iterator();
                    while (it.hasNext()) {
                        JSONObject m = it.next();
                        if (!m.optBoolean("host") && snapAt - m.optLong("seen") > 15000) {
                            it.remove();
                            seq++;
                        }
                    }
                }
            }
            if (++n % 3 == 0) emit.accept("{\"t\":\"jam\",\"role\":\"host\",\"st\":" + stateJson() + "}");
            main.postDelayed(this, 200);
        }
    };

    private String curKey() {
        int i = snapIdx;
        synchronized (this) {
            return i >= 0 && i < items.size() ? items.get(i).optString("k") : "";
        }
    }

    /** Everything a phone in the Jam needs to know right now. */
    synchronized String stateJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("now", SystemClock.elapsedRealtime());
            o.put("at", snapAt);
            o.put("pos", snapPos);
            o.put("playing", snapPlaying);
            o.put("idx", snapIdx);
            o.put("tok", token);
            o.put("name", name);
            o.put("host", me.optString("i"));
            o.put("seq", seq);
            o.put("duet", duet);
            JSONArray a = new JSONArray();
            String ly = "";
            for (int i = 0; i < items.size(); i++) {
                JSONObject it = new JSONObject(items.get(i).toString());
                if (i == snapIdx) ly = it.optString("ly");
                it.remove("ly");
                a.put(it);
            }
            o.put("items", a);
            o.put("ly", ly);
            o.put("key", snapIdx >= 0 && snapIdx < items.size() ? items.get(snapIdx).optString("k") : "");
            JSONArray ms = new JSONArray();
            for (JSONObject m : members.values()) ms.put(m);
            o.put("members", ms);
            o.put("votes", votes.size());
            o.put("need", members.size() / 2 + 1);
            JSONArray rs = new JSONArray();
            long now = SystemClock.elapsedRealtime();
            for (JSONObject r : reactions) if (now - r.optLong("at") < 8000) rs.put(r);
            o.put("react", rs);
            return o.toString();
        } catch (Exception e) {
            return "{\"ok\":false}";
        }
    }

    // ----- things anyone in the Jam can do (the host does them directly, guests ask the host) -----

    void add(String by, String byHost, int byPort, JSONObject song, boolean next) {
        if (!host) {
            post("add", obj("item", song, "next", next));
            return;
        }
        main.post(() -> {
            try {
                JSONObject it;
                if (by.equals(me.optString("i"))) it = ownItem(song);
                else {
                    it = new JSONObject();
                    it.put("k", by + "-" + (++keySeq) + "-" + SystemClock.elapsedRealtime() % 100000);
                    it.put("id", song.optString("id").replaceAll("[^0-9]", ""));
                    it.put("t", song.optString("t"));
                    it.put("a", song.optString("a"));
                    it.put("al", song.optString("al"));
                    it.put("d", song.optLong("d"));
                    it.put("ly", song.optString("ly", ""));
                    it.put("by", by);
                    it.put("oh", byHost);
                    it.put("op", byPort);
                }
                ExoPlayer p = player();
                if (p == null) return;
                int at;
                // only the host can put a song next; everyone else's songs line up in the order they were added,
                // ahead of the shelf songs the host played
                boolean nextOk = next && by.equals(me.optString("i"));
                synchronized (this) {
                    if (nextOk) {
                        // after the song playing and any other "play next" songs already waiting
                        at = Math.max(0, p.getCurrentMediaItemIndex() + 1);
                        while (at < items.size() && items.get(at).optBoolean("nx")) at++;
                        it.put("nx", true);
                    } else {
                        at = Math.max(0, p.getCurrentMediaItemIndex() + 1);
                        while (at < items.size() && !items.get(at).optBoolean("sh")) at++;
                    }
                    items.add(at, it);
                    seq++;
                }
                p.addMediaItem(at, mediaItem(it));
                if (p.getPlaybackState() == Player.STATE_IDLE || p.getPlaybackState() == Player.STATE_ENDED) {
                    p.prepare();
                    if (p.getPlaybackState() == Player.STATE_ENDED) p.seekTo(at, 0);
                    p.play();
                }
            } catch (Exception ignored) {
            }
        });
    }

    /**
     * Host only: songs from a shelf the host played or shuffled. With replace, the shelf songs still waiting
     * make way for these (songs friends added stay); without, they go on the end ("Load more").
     */
    void shelf(JSONArray songs, boolean replace) {
        if (!host) return;
        main.post(() -> {
            ExoPlayer p = player();
            if (p == null) return;
            try {
                List<JSONObject> add = new ArrayList<>();
                for (int i = 0; i < songs.length(); i++) {
                    JSONObject s = songs.getJSONObject(i);
                    s.put("sh", true);
                    add.add(ownItem(s));
                }
                int at;
                synchronized (this) {
                    int ci = p.getCurrentMediaItemIndex();
                    if (replace) for (int i = items.size() - 1; i > ci; i--) {
                        if (!items.get(i).optBoolean("sh")) continue;
                        items.remove(i);
                        p.removeMediaItem(i);
                    }
                    at = items.size();
                    items.addAll(add);
                    seq++;
                }
                List<MediaItem> mi = new ArrayList<>();
                for (JSONObject it : add) mi.add(mediaItem(it));
                p.addMediaItems(at, mi);
                if (p.getPlaybackState() == Player.STATE_IDLE || p.getPlaybackState() == Player.STATE_ENDED) {
                    p.prepare();
                    if (p.getPlaybackState() == Player.STATE_ENDED || p.getMediaItemCount() == mi.size()) p.seekTo(at, 0);
                    p.play();
                }
            } catch (Exception ignored) {
            }
        });
    }

    void remove(String by, String key) {
        if (!host) {
            post("remove", obj("k", key));
            return;
        }
        main.post(() -> {
            ExoPlayer p = player();
            if (p == null) return;
            synchronized (this) {
                for (int i = 0; i < items.size(); i++) {
                    JSONObject it = items.get(i);
                    if (!it.optString("k").equals(key)) continue;
                    if (i == p.getCurrentMediaItemIndex()) return;
                    if (!by.equals(me.optString("i")) && !by.equals(it.optString("by"))) return;
                    items.remove(i);
                    p.removeMediaItem(i);
                    seq++;
                    return;
                }
            }
        });
    }

    /** Host only: drag a song to another place in Up next. */
    void move(int from, int to) {
        if (!host) return;
        main.post(() -> {
            ExoPlayer p = player();
            if (p == null) return;
            synchronized (this) {
                int n = items.size();
                if (from < 0 || to < 0 || from >= n || to >= n || from == to) return;
                items.add(to, items.remove(from));
                p.moveMediaItem(from, to);
                seq++;
            }
        });
    }

    void vote(String by) {
        if (!host) {
            post("vote", new JSONObject());
            return;
        }
        boolean skip;
        synchronized (this) {
            String k = curKey();
            if (!k.equals(voteKey)) {
                voteKey = k;
                votes.clear();
            }
            votes.add(by);
            skip = votes.size() >= members.size() / 2 + 1;
            seq++;
        }
        if (skip) main.post(() -> {
            ExoPlayer p = player();
            if (p != null && p.hasNextMediaItem()) p.seekToNextMediaItem();
        });
    }

    void react(String by, String e, int line) {
        if (!host) {
            post("react", obj("e", e, "line", line));
            return;
        }
        if (!e.matches("heart|fire|star|note")) return;
        synchronized (this) {
            JSONObject r = obj("id", ++reactSeq, "by", by, "e", e, "line", line, "at", SystemClock.elapsedRealtime());
            reactions.add(r);
            while (reactions.size() > 30) reactions.remove(0);
            seq++;
        }
    }

    /** Where this phone stands for Surround (0 = normal). */
    void spot(String by, int spot) {
        if (!host) {
            post("spot", obj("spot", spot));
            return;
        }
        synchronized (this) {
            JSONObject m = members.get(by);
            if (m != null) try {
                m.put("spot", Math.max(0, Math.min(7, spot)));
            } catch (Exception ignored) {
            }
            seq++;
        }
    }

    synchronized void setDuet(boolean on) {
        if (!host) return;
        duet = on;
        seq++;
    }

    /** Sends an invitation to a phone on the Wi-Fi. */
    void invite(String toHost, int toPort) {
        new Thread(() -> {
            try {
                JSONObject p = obj("tok", token, "h", near.host(), "port", near.port(), "name", name, "i", me.optString("i"),
                        "n", me.optString("n"), "c", me.optString("c"));
                boolean ok = false;
                for (int k = 0; k < 2 && !ok; k++) {
                    try {
                        ok = new JSONObject(httpPost("http://" + toHost + ":" + toPort + "/jam/invite", p.toString())).optBoolean("ok");
                    } catch (Exception e) {
                        SystemClock.sleep(400);
                    }
                }
                emit.accept("{\"t\":\"jaminv\",\"ok\":" + ok + ",\"h\":" + JSONObject.quote(toHost) + ",\"port\":" + toPort + "}");
            } catch (Exception ignored) {
            }
        }).start();
    }

    // ----- handing the Jam to someone else -----

    /** Host only: makes a friend in the Jam the host. Nothing else changes: same songs, same order, same people. Main thread. */
    void promote(String mid) {
        if (!host || !running) return;
        JSONObject m;
        synchronized (this) {
            m = members.get(mid);
        }
        if (m == null || m.optBoolean("host") || m.optString("h").isEmpty() || m.optInt("port") <= 0) {
            emit.accept("{\"t\":\"jampromote\",\"ok\":false}");
            return;
        }
        String h = m.optString("h");
        int port = m.optInt("port");
        JSONObject b;
        try {
            ExoPlayer p = player();
            synchronized (this) {
                b = obj("tok", token, "i", me.optString("i"), "port", near.port(), "duet", duet,
                        "idx", p == null ? snapIdx : p.getCurrentMediaItemIndex(),
                        "pos", p == null ? snapPos : p.getCurrentPosition(),
                        "playing", p != null && p.getPlayWhenReady());
                JSONArray a = new JSONArray();
                for (JSONObject it : items) a.put(new JSONObject(it.toString()));
                b.put("items", a);
                JSONArray ms = new JSONArray();
                for (JSONObject x : members.values()) ms.put(new JSONObject(x.toString()));
                b.put("members", ms);
            }
        } catch (Exception e) {
            emit.accept("{\"t\":\"jampromote\",\"ok\":false}");
            return;
        }
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = new JSONObject(httpPost("http://" + h + ":" + port + "/jam/takeover", b.toString())).optBoolean("ok");
            } catch (Exception ignored) {
            }
            boolean done = ok;
            main.post(() -> {
                if (done) becomeGuest(h, port);
                emit.accept("{\"t\":\"jampromote\",\"ok\":" + done + ",\"n\":" + JSONObject.quote(m.optString("n")) + "}");
            });
        }).start();
    }

    /** The old host carries on as a guest of the new one, without a gap in the music. Main thread. */
    private void becomeGuest(String h, int port) {
        if (cur != this || !running) return;
        running = false;
        main.removeCallbacks(hostTick);
        near.jamTxt(null, null);
        Jam j = new Jam(ctx, near, emit, me, false, token);
        j.hostAddr = h;
        j.hostPort = port;
        j.name = name;
        j.movedH = h;
        j.movedP = port;
        ExoPlayer p = player();
        if (p != null) {
            int ci = p.getCurrentMediaItemIndex(), n = p.getMediaItemCount();
            MediaItem now = p.getCurrentMediaItem();
            if (now != null && ci >= 0 && ci < n && now.mediaId.startsWith("jam:")) {
                // keep the song that's playing; a guest only holds the current song
                if (ci + 1 < n) p.removeMediaItems(ci + 1, n);
                if (ci > 0) p.removeMediaItems(0, ci);
                j.loadedKey = now.mediaId.substring(4);
            }
        }
        cur = j;
        j.main.postDelayed(j.correct, 300);
        Thread poll = new Thread(j::pollLoop, "jam-poll");
        poll.setDaemon(true);
        poll.start();
    }

    /** This phone was a guest and is now the host: it takes the list, the people and the place in the song. Main thread. */
    private void becomeHost(JSONObject b, String from) {
        if (cur != this || !running || host) return;
        Jam j = new Jam(ctx, near, emit, me, true, token);
        j.name = me.optString("n", "Someone");
        j.duet = b.optBoolean("duet");
        j.keySeq = 5000;
        String myId = me.optString("i"), oldId = b.optString("i");
        try {
            JSONArray a = b.getJSONArray("items");
            for (int i = 0; i < a.length(); i++) j.items.add(a.getJSONObject(i));
            JSONArray ms = b.optJSONArray("members");
            long now = SystemClock.elapsedRealtime();
            if (ms != null) for (int i = 0; i < ms.length(); i++) {
                JSONObject m = ms.getJSONObject(i);
                String id = m.optString("i");
                if (id.isEmpty()) continue;
                m.put("seen", now);
                if (id.equals(myId)) {
                    m.put("host", true);
                    m.remove("h");
                } else {
                    m.remove("host");
                    if (id.equals(oldId)) {
                        m.put("h", from);
                        m.put("port", b.optInt("port"));
                    }
                }
                j.members.put(id, m);
            }
            if (!j.members.containsKey(myId)) {
                JSONObject m = new JSONObject(me.toString());
                m.put("seen", now);
                m.put("host", true);
                j.members.put(myId, m);
            }
        } catch (Exception e) {
            return; // stay a guest
        }
        running = false;
        main.removeCallbacks(correct);
        int idx = Math.max(0, Math.min(b.optInt("idx"), j.items.size() - 1));
        boolean playing = b.optBoolean("playing");
        long pos = Math.max(0, b.optLong("pos") + (playing ? 200 : 0));
        cur = j;
        ExoPlayer p = player();
        if (p != null) {
            p.setPlaybackParameters(new PlaybackParameters(1f));
            if (!j.items.isEmpty()) {
                MediaItem now = p.getCurrentMediaItem();
                String want = "jam:" + j.items.get(idx).optString("k");
                if (p.getMediaItemCount() == 1 && now != null && want.equals(now.mediaId)) {
                    // the song is already playing here: just put the rest of the list around it
                    List<MediaItem> before = new ArrayList<>(), after = new ArrayList<>();
                    for (int i = 0; i < j.items.size(); i++) {
                        if (i < idx) before.add(j.mediaItem(j.items.get(i)));
                        else if (i > idx) after.add(j.mediaItem(j.items.get(i)));
                    }
                    if (!before.isEmpty()) p.addMediaItems(0, before);
                    if (!after.isEmpty()) p.addMediaItems(after);
                } else {
                    List<MediaItem> list = new ArrayList<>();
                    for (JSONObject it : j.items) list.add(j.mediaItem(it));
                    p.setMediaItems(list, idx, pos);
                    p.prepare();
                }
                p.setPlayWhenReady(playing);
            }
        }
        near.jamTxt(j.token, j.name);
        j.main.post(j.hostTick);
    }

    // ----- the host's web server side -----

    /** Answers a guest's request. Runs on the server thread. */
    String http(String method, String path, String query, String body, String from) {
        try {
            String tok = param(query, "tok");
            JSONObject b = body == null || body.isEmpty() ? new JSONObject() : new JSONObject(body);
            if (tok.isEmpty()) tok = b.optString("tok");
            if (!token.equals(tok)) return "{\"ok\":false,\"ended\":true}";
            if (!host) {
                // the host is handing the Jam to this phone (only the real host can)
                if (path.startsWith("/jam/takeover") && running && from.equals(hostAddr)) {
                    JSONObject hb = b;
                    main.post(() -> becomeHost(hb, from));
                    return "{\"ok\":true}";
                }
                if (movedH != null) return obj("ok", false, "moved", obj("h", movedH, "port", movedP)).toString();
                return "{\"ok\":false,\"ended\":true}";
            }
            String mid = param(query, "m");
            if (mid.isEmpty()) mid = b.optString("i");
            if (path.startsWith("/jam/join")) {
                JSONObject m = obj("i", b.optString("i"), "n", b.optString("n"), "c", b.optString("c"), "h", from,
                        "port", b.optInt("port"), "seen", SystemClock.elapsedRealtime(), "spot", 0);
                synchronized (this) {
                    members.put(b.optString("i"), m);
                    seq++;
                }
                return stateJson();
            }
            JSONObject m;
            synchronized (this) {
                m = members.get(mid);
                if (m != null) m.put("seen", SystemClock.elapsedRealtime());
            }
            if (m == null) return "{\"ok\":false,\"ended\":true}";
            if (path.startsWith("/jam/state")) return stateJson();
            if (path.startsWith("/jam/leave")) {
                synchronized (this) {
                    members.remove(mid);
                    seq++;
                }
            } else if (path.startsWith("/jam/add")) add(mid, from, m.optInt("port"), b.getJSONObject("item"), b.optBoolean("next"));
            else if (path.startsWith("/jam/remove")) remove(mid, b.optString("k"));
            else if (path.startsWith("/jam/vote")) vote(mid);
            else if (path.startsWith("/jam/react")) react(mid, b.optString("e"), b.optInt("line", -1));
            else if (path.startsWith("/jam/spot")) spot(mid, b.optInt("spot"));
            return "{\"ok\":true}";
        } catch (Exception e) {
            return "{\"ok\":false}";
        }
    }

    // ==================== joining as a guest ====================

    /** Joins the Jam at host:port with its secret code. Runs the asking in the background. */
    static void join(Context ctx, Nearby near, Consumer<String> emit, JSONObject me, String host, int port, String tok) {
        new Thread(() -> {
            try {
                JSONObject b = new JSONObject(me.toString());
                b.put("tok", tok);
                b.put("port", near.port());
                long t0 = SystemClock.elapsedRealtime();
                String r = httpPost("http://" + host + ":" + port + "/jam/join", b.toString());
                long t1 = SystemClock.elapsedRealtime();
                JSONObject st = new JSONObject(r);
                JSONObject mv = st.optJSONObject("moved");
                if (mv != null && !mv.optString("h").isEmpty() && !(mv.optString("h").equals(host) && mv.optInt("port") == port)) {
                    join(ctx, near, emit, me, mv.optString("h"), mv.optInt("port"), tok); // the Jam has a new host
                    return;
                }
                if (!st.optBoolean("ok")) {
                    emit.accept("{\"t\":\"jamfail\",\"why\":\"ended\"}");
                    return;
                }
                new Handler(Looper.getMainLooper()).post(() -> {
                    stopAny();
                    Jam j = new Jam(ctx, near, emit, me, false, tok);
                    j.hostAddr = host;
                    j.hostPort = port;
                    j.name = st.optString("name");
                    j.offset = st.optLong("now") - (t0 + t1) / 2;
                    j.bestRtt = t1 - t0;
                    cur = j;
                    keepAwake(ctx, true);
                    ExoPlayer p = player();
                    if (p != null) {
                        p.setShuffleModeEnabled(false);
                        p.setSkipSilenceEnabled(false);
                        p.setRepeatMode(Player.REPEAT_MODE_OFF);
                    }
                    j.applyState(st);
                    j.main.postDelayed(j.correct, 300);
                    Thread poll = new Thread(j::pollLoop, "jam-poll");
                    poll.setDaemon(true);
                    poll.start();
                });
            } catch (Exception e) {
                emit.accept("{\"t\":\"jamfail\",\"why\":\"reach\"}");
            }
        }).start();
    }

    private void pollLoop() {
        while (running && cur == this) {
            try {
                long t0 = SystemClock.elapsedRealtime();
                String r = httpGet("http://" + hostAddr + ":" + hostPort + "/jam/state?tok=" + token + "&m=" + me.optString("i") + "&t=" + t0);
                long t1 = SystemClock.elapsedRealtime();
                JSONObject st = new JSONObject(r);
                JSONObject mv = st.optJSONObject("moved");
                if (mv != null && !mv.optString("h").isEmpty()) {
                    // someone else is the host now: ask them from here on
                    hostAddr = mv.optString("h");
                    hostPort = mv.optInt("port");
                    bestRtt = 1_000_000L;
                    fails = 0;
                    SystemClock.sleep(150);
                    continue;
                }
                if (!st.optBoolean("ok")) {
                    main.post(() -> end("ended"));
                    return;
                }
                // the clocks: trust the quickest answers most (a slow answer makes the guess less exact)
                long rtt = t1 - t0, sample = st.optLong("now") - (t0 + t1) / 2;
                bestRtt += 2;
                if (rtt <= bestRtt) {
                    bestRtt = rtt;
                    offset = sample;
                } else if (rtt < bestRtt * 2) offset += (sample - offset) / 8;
                fails = 0;
                main.post(() -> applyState(st));
            } catch (Exception e) {
                if (++fails >= 8) {
                    main.post(() -> end("lost"));
                    return;
                }
            }
            SystemClock.sleep(500);
        }
    }

    /** A new copy of the Jam from the host: load a new song if it changed, and tell the app. Main thread. */
    private void applyState(JSONObject st) {
        if (cur != this) return;
        state = st;
        try {
            String key = st.optString("key");
            JSONArray a = st.optJSONArray("items");
            JSONObject curItem = null;
            if (a != null) for (int i = 0; i < a.length(); i++) if (a.getJSONObject(i).optString("k").equals(key)) curItem = a.getJSONObject(i);
            ExoPlayer p = player();
            if (p != null && curItem != null && !key.equals(loadedKey)) {
                loadedKey = key;
                driftN = 0; // a new song: start the readings fresh, after it settles
                settleUntil = SystemClock.elapsedRealtime() + 1000;
                p.setMediaItem(mediaItem(curItem), Math.max(0, target(st) + 250));
                p.prepare();
                p.setPlayWhenReady(st.optBoolean("playing") && !localPause);
            }
            emit.accept("{\"t\":\"jam\",\"role\":\"guest\",\"st\":" + st + "}");
        } catch (Exception ignored) {
        }
    }

    /** Where the host's song is right now, as best we can tell. */
    private long target(JSONObject st) {
        long pos = st.optLong("pos");
        if (st.optBoolean("playing")) pos += SystemClock.elapsedRealtime() + offset - st.optLong("at");
        return pos;
    }

    /** Keeps this phone's player in step with the host, several times a second. */
    private final Runnable correct = new Runnable() {
        @Override
        public void run() {
            if (cur != Jam.this || !running) return;
            JSONObject st = state;
            ExoPlayer p = player();
            if (st != null && p != null && !loadedKey.isEmpty()) {
                boolean playing = st.optBoolean("playing");
                if (localPause || !playing) {
                    if (p.getPlayWhenReady()) p.pause();
                    setSpeed(p, 1f);
                } else {
                    if (!p.getPlayWhenReady()) p.play();
                    if (p.getPlaybackState() == Player.STATE_READY && p.isPlaying()) {
                        long now = SystemClock.elapsedRealtime();
                        if (now >= settleUntil) {
                            driftWin[driftN % driftWin.length] = p.getCurrentPosition() - target(st);
                            driftN++;
                            if (driftN >= 3) {
                                int n = Math.min(driftN, driftWin.length);
                                long[] w = java.util.Arrays.copyOf(driftWin, n);
                                java.util.Arrays.sort(w);
                                long drift = w[n / 2];
                                if (afterSeek) {
                                    // the first settled look after a jump: learn how far ahead to aim next time (gently)
                                    afterSeek = false;
                                    seekLead = Math.max(0, Math.min(3000, seekLead - drift * 7 / 10));
                                }
                                if (now - seekWindowStart > 30_000) {
                                    seekWindowStart = now;
                                    seekCount = 0;
                                }
                                if (Math.abs(drift) > 1500 && seekCount < 3) {
                                    p.seekTo(Math.max(0, target(st) + seekLead));
                                    setSpeed(p, 1f);
                                    seekCount++;
                                    lastSeek = now;
                                    afterSeek = true;
                                    fixing = false;
                                    driftN = 0;
                                    settleUntil = now + 1500;
                                } else {
                                    // start fixing past 60 ms, stop once within 15 ms (so it doesn't flutter around the line)
                                    if (Math.abs(drift) > 60) fixing = true;
                                    else if (Math.abs(drift) < 15) fixing = false;
                                    // in steps of 1% (not a new speed 5 times a second: some phones stumble each time the speed changes)
                                    setSpeed(p, fixing ? 1f - Math.round(Math.max(-0.05f, Math.min(0.05f, drift / 1500f)) * 100f) / 100f : 1f);
                                }
                            }
                        }
                    }
                }
            }
            main.postDelayed(this, 200);
        }
    };

    private void setSpeed(ExoPlayer p, float s) {
        if (Math.abs(s - speedNow) < 0.002f) return;
        speedNow = s;
        p.setPlaybackParameters(new PlaybackParameters(s));
    }

    // ==================== leaving ====================

    /** Leaves (guest) or ends (host) the Jam. Main thread. */
    void end(String why) {
        if (!running) return;
        running = false;
        if (cur == this) {
            cur = null;
            keepAwake(ctx, false);
        }
        main.removeCallbacks(hostTick);
        main.removeCallbacks(correct);
        ExoPlayer p = player();
        if (p != null) p.setPlaybackParameters(new PlaybackParameters(1f));
        if (host) near.jamTxt(null, null);
        else {
            if (p != null) {
                p.stop();
                p.clearMediaItems();
            }
            if (!"ended".equals(why) && !"lost".equals(why)) post("leave", new JSONObject());
        }
        emit.accept("{\"t\":\"jamend\",\"why\":\"" + why + "\",\"host\":" + host + "}");
    }

    static void stopAny() {
        Jam j = cur;
        if (j != null) j.end("left");
    }

    // ==================== sharing song files with the Jam ====================

    /** Sends one of this phone's songs (or its cover) to a phone in the Jam. Supports jumping ahead (Range). */
    static void serveFile(Context ctx, Socket sock, String path, String range, boolean head) throws Exception {
        OutputStream o = sock.getOutputStream();
        Jam j = cur;
        String[] parts = path.split("/"); // "", "jam"|"cast"|"dlna", "file"|"art", token, id
        String castTok = Cast.token, dlnaTok = Dlna.token;
        boolean dlna = parts.length >= 2 && parts[1].equals("dlna");
        boolean ok = parts.length >= 5 && (parts[1].equals("cast") ? castTok != null && castTok.equals(parts[3])
                : dlna ? dlnaTok != null && dlnaTok.equals(parts[3]) : j != null && j.token.equals(parts[3]));
        if (!ok) {
            o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        long id = Long.parseLong(parts[4].replaceAll("[^0-9]", ""));
        if (parts[2].equals("art")) {
            byte[] b = Art.jpeg(ctx, id);
            if (b == null) {
                o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                return;
            }
            o.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " + b.length + "\r\n"
                    + (dlna ? "transferMode.dlna.org: Interactive\r\ncontentFeatures.dlna.org: DLNA.ORG_PN=JPEG_TN;DLNA.ORG_OP=00;DLNA.ORG_CI=1\r\n" : "")
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            if (!head) o.write(b);
            return;
        }
        Uri u = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
        long size = -1;
        try (android.database.Cursor c = ctx.getContentResolver().query(u, new String[]{MediaStore.Audio.Media.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) size = c.getLong(0);
        }
        String mime = ctx.getContentResolver().getType(u);
        long start = 0, end = size - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && size > 0) {
            String[] r = range.substring(6).split("-", 2);
            try {
                if (!r[0].isEmpty()) start = Long.parseLong(r[0].trim());
                if (r.length > 1 && !r[1].trim().isEmpty()) end = Math.min(size - 1, Long.parseLong(r[1].trim()));
                partial = true;
            } catch (Exception ignored) {
            }
        }
        if (size > 0 && start >= size) {
            o.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + size + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            return;
        }
        long len = size > 0 ? end - start + 1 : -1;
        StringBuilder h = new StringBuilder(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: ").append(mime == null ? "audio/mpeg" : mime).append("\r\nAccept-Ranges: bytes\r\n");
        if (len >= 0) h.append("Content-Length: ").append(len).append("\r\n");
        if (partial) h.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(size).append("\r\n");
        // TVs playing over DLNA want to be told how the file can be played (streamed, with jumping ahead)
        if (dlna) h.append("transferMode.dlna.org: Streaming\r\ncontentFeatures.dlna.org: ").append(Dlna.features(mime == null ? "audio/mpeg" : mime)).append("\r\n");
        h.append("Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n");
        o.write(h.toString().getBytes(StandardCharsets.UTF_8));
        if (head) {
            o.flush();
            return;
        }
        try (InputStream in = ctx.getContentResolver().openInputStream(u)) {
            if (in == null) return;
            long skipped = 0;
            while (skipped < start) {
                long s = in.skip(start - skipped);
                if (s <= 0) break;
                skipped += s;
            }
            byte[] buf = new byte[64 * 1024];
            long left = len < 0 ? Long.MAX_VALUE : len;
            int n;
            while (left > 0 && (n = in.read(buf, 0, (int) Math.min(buf.length, left))) > 0) {
                o.write(buf, 0, n);
                left -= n;
            }
            o.flush();
        }
    }

    // ==================== small helpers ====================

    private void post(String what, JSONObject b) {
        new Thread(() -> {
            try {
                b.put("tok", token);
                b.put("i", me.optString("i"));
                httpPost("http://" + hostAddr + ":" + hostPort + "/jam/" + what, b.toString());
            } catch (Exception ignored) {
            }
        }).start();
    }

    static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static String param(String query, String k) {
        if (query == null) return "";
        for (String p : query.split("&")) {
            int e = p.indexOf('=');
            if (e > 0 && p.substring(0, e).equals(k)) return p.substring(e + 1);
        }
        return "";
    }

    static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(2500);
        c.setReadTimeout(2500);
        try (InputStream in = c.getInputStream()) {
            return read(in);
        } finally {
            c.disconnect();
        }
    }

    static String httpPost(String url, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(4000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        try (InputStream in = c.getInputStream()) {
            return read(in);
        } finally {
            c.disconnect();
        }
    }

    /** Fetches a small file (a cover) from a phone in the Jam; null if it isn't there. */
    static byte[] httpBytes(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0 && b.size() < 4_000_000) b.write(buf, 0, n);
                return b.toByteArray();
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static String read(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0 && b.size() < 2_000_000) b.write(buf, 0, n);
        return b.toString("UTF-8");
    }
}
