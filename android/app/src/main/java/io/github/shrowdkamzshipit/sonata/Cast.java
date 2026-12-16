package io.github.shrowdkamzshipit.sonata;

import android.content.ContentUris;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.mediarouter.media.MediaRouteSelector;
import androidx.mediarouter.media.MediaRouter;

import com.google.android.gms.cast.CastMediaControlIntent;
import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaLoadRequestData;
import com.google.android.gms.cast.MediaMetadata;
import com.google.android.gms.cast.MediaSeekOptions;
import com.google.android.gms.cast.MediaStatus;
import com.google.android.gms.cast.framework.CastContext;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.SessionManager;
import com.google.android.gms.cast.framework.SessionManagerListener;
import com.google.android.gms.cast.framework.media.RemoteMediaClient;
import com.google.android.gms.common.images.WebImage;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Play on TV (Google Cast).
 * The phone stays in charge: its own player keeps the queue, shuffle and lock screen controls and plays
 * silently as the clock, while the TV plays the sound. Songs reach the TV from the phone's small Wi-Fi
 * server (/cast/file/<token>/<id>); the TV page (tv/index.html) shows the cover, colours and lyrics.
 */
final class Cast {
    static final String APP_ID = "A7025AD3";
    static final String NS = "urn:x-cast:io.github.shrowdkamzshipit.sonata";

    /** Secret part of the song links while casting; null when not casting (the links then stop working). */
    static volatile String token = null;
    static Cast cur;

    private final Context ctx;
    private final Consumer<String> emit;
    private final Nearby near;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, JSONObject> extras = new HashMap<>();
    private final MediaRouter router;
    private final MediaRouteSelector selector, anyCast;
    private CastContext cc;
    private CastSession session;
    private RemoteMediaClient rmc;
    private ExoPlayer local;
    private String loadedId = null;
    private long quietUntil = 0; // ignore TV updates right after we told the TV what to do
    // a song the TV says failed is sent again at most twice, and never more than once every 8 seconds
    private String retryId = null;
    private int reloads = 0;
    private long lastReload = 0;
    // play/pause: your tap always goes to the TV (never held back); a change the TV asked for isn't sent back
    private Boolean echoPwr = null;
    private long echoUntil = 0, cmdUntil = 0;
    private boolean wantPlay = true;
    private int retries = 0;
    private Double lead = null; // "Lyrics timing on TV": seconds the TV's lyrics run early (+) or late (-)
    private float nudge = 1f; // the silent phone player's speed while it catches up with the TV
    private int ticks = 0;
    private boolean scanning = false, active = false;
    String phoneName = "";

    static Cast init(Context ctx, Consumer<String> emit, Nearby near) {
        try {
            cur = new Cast(ctx, emit, near);
        } catch (Throwable e) {
            cur = null; // no Google Play services: casting just isn't offered
        }
        return cur;
    }

    private Cast(Context ctx, Consumer<String> emit, Nearby near) {
        this.ctx = ctx.getApplicationContext();
        this.emit = emit;
        this.near = near;
        cc = CastContext.getSharedInstance(this.ctx);
        router = MediaRouter.getInstance(this.ctx);
        selector = new MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(APP_ID)).build();
        // Any Cast TV at all (Google's basic player works on every one): shows TVs that aren't ready for Sonata yet,
        // so the app can tell "can't see the TV" apart from "the TV isn't registered/approved yet".
        anyCast = new MediaRouteSelector.Builder()
                .addControlCategory(CastMediaControlIntent.categoryForCast(APP_ID))
                .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
                .build();
        cc.getSessionManager().addSessionManagerListener(sessions, CastSession.class);
        CastSession s = cc.getSessionManager().getCurrentCastSession();
        if (s != null && s.isConnected()) main.post(() -> attach(s));
    }

    // ---------- finding TVs ----------

    private final MediaRouter.Callback routes = new MediaRouter.Callback() {
        @Override public void onRouteAdded(MediaRouter r, MediaRouter.RouteInfo i) { sendDevices(); }
        @Override public void onRouteRemoved(MediaRouter r, MediaRouter.RouteInfo i) { sendDevices(); }
        @Override public void onRouteChanged(MediaRouter r, MediaRouter.RouteInfo i) { sendDevices(); }
    };

    /** Look for TVs: lightly while the app is open, harder while the TV list is showing. */
    void scan(boolean hard) {
        main.post(() -> {
            router.removeCallback(routes);
            router.addCallback(hard ? anyCast : selector, routes, hard
                    ? MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN | MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY
                    : MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY);
            scanning = true;
            sendDevices();
        });
    }

    void stopScan() {
        main.post(() -> {
            router.removeCallback(routes);
            scanning = false;
        });
    }

    void sendDevices() {
        try {
            JSONArray a = new JSONArray();
            Dlna d = Dlna.cur;
            if (d != null) d.addTo(a); // TVs without Google Cast (they play in their own music player)
            for (MediaRouter.RouteInfo r : router.getRoutes()) {
                if (r.isDefaultOrBluetooth() || !r.isEnabled() || !r.matchesSelector(anyCast)) continue;
                a.put(new JSONObject().put("id", r.getId()).put("n", r.getName()).put("d", r.getDescription() == null ? "" : r.getDescription())
                        .put("on", r.isSelected()).put("ready", r.matchesSelector(selector)));
            }
            emit.accept(new JSONObject().put("t", "castdevs").put("list", a).toString());
        } catch (Exception ignored) {
        }
    }

    void select(String id) {
        main.post(() -> {
            for (MediaRouter.RouteInfo r : router.getRoutes()) {
                if (r.getId().equals(id)) {
                    if (active && r.isSelected()) {
                        state("on", r.getName());
                        return;
                    }
                    state("connecting", r.getName());
                    router.selectRoute(r);
                    return;
                }
            }
            state("fail", "");
        });
    }

    void stop() {
        main.post(() -> {
            try {
                cc.getSessionManager().endCurrentSession(true);
            } catch (Exception ignored) {
            }
        });
    }

    void volume(double v) {
        main.post(() -> {
            try {
                if (session != null) session.setVolume(Math.max(0, Math.min(1, v)));
            } catch (Exception ignored) {
            }
        });
    }

    /** The volume buttons change the TV's volume while casting. */
    boolean volumeKey(boolean up) {
        if (session == null || !session.isConnected()) return false;
        try {
            double v = session.getVolume() + (up ? 0.05 : -0.05);
            session.setVolume(Math.max(0, Math.min(1, v)));
            state("on", session.getCastDevice() == null ? "" : session.getCastDevice().getFriendlyName());
        } catch (Exception ignored) {
        }
        return true;
    }

    boolean casting() {
        return active;
    }

    String stateJson() {
        try {
            String n = session != null && session.getCastDevice() != null ? session.getCastDevice().getFriendlyName() : "";
            return new JSONObject().put("st", active ? "on" : "off").put("n", n).put("vol", session != null ? session.getVolume() : 0).toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private void state(String st, String name) {
        try {
            JSONObject o = new JSONObject().put("t", "cast").put("st", st).put("n", name == null ? "" : name);
            if (session != null) o.put("vol", session.getVolume());
            emit.accept(o.toString());
        } catch (Exception ignored) {
        }
    }

    // ---------- the cast session ----------

    private final SessionManagerListener<CastSession> sessions = new SessionManagerListener<CastSession>() {
        @Override public void onSessionStarting(CastSession s) { if (!active) state("connecting", name(s)); }
        @Override public void onSessionStarted(CastSession s, String id) { attach(s); }
        @Override public void onSessionResumed(CastSession s, boolean b) { attach(s); }
        @Override public void onSessionStartFailed(CastSession s, int e) { detach(); state("fail", name(s)); }
        @Override public void onSessionResumeFailed(CastSession s, int e) { detach(); state("off", ""); }
        @Override public void onSessionEnded(CastSession s, int e) { detach(); state("off", name(s)); }
        @Override public void onSessionSuspended(CastSession s, int r) { }
        @Override public void onSessionEnding(CastSession s) { }
        @Override public void onSessionResuming(CastSession s, String id) { }
    };

    private static String name(CastSession s) {
        return s != null && s.getCastDevice() != null ? s.getCastDevice().getFriendlyName() : "";
    }

    private void attach(CastSession s) {
        session = s;
        rmc = s.getRemoteMediaClient();
        if (rmc == null) return;
        byte[] b = new byte[12];
        new SecureRandom().nextBytes(b);
        StringBuilder t = new StringBuilder();
        for (byte x : b) t.append(String.format("%02x", x));
        token = t.toString();
        near.port(); // make sure the phone's Wi-Fi server is running
        rmc.registerCallback(remote);
        try {
            // the TV page tells us its screen size; the app shows it in the TV controls
            s.setMessageReceivedCallbacks(NS, (dev, ns, msg) -> {
                try {
                    JSONObject o = new JSONObject(msg);
                    if ("tvinfo".equals(o.optString("t"))) {
                        o.put("t", "castinfo");
                        emit.accept(o.toString());
                    }
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
        active = true;
        loadedId = null;
        state("on", name(s));
        bindLocal();
        main.removeCallbacks(tick);
        main.postDelayed(tick, 3000);
    }

    /** Hook into the phone's player (once it exists) and mute it: the TV plays the sound now. */
    void bindLocal() {
        main.post(() -> {
            if (!active) return;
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
        main.removeCallbacks(confirm);
        if (local != null && nudge != 1f) {
            nudge = 1f;
            try {
                local.setPlaybackParameters(PlaybackParameters.DEFAULT);
            } catch (Exception ignored) {
            }
        }
        if (rmc != null) {
            try {
                rmc.unregisterCallback(remote);
            } catch (Exception ignored) {
            }
        }
        if (local != null) {
            local.removeListener(follow);
            local.setVolume(1f);
            local = null;
        }
        rmc = null;
        session = null;
        token = null;
        active = false;
        loadedId = null;
    }

    // ---------- the TV follows the phone ----------

    /** Tells the TV to play or pause, then checks a moment later that it did (and asks again if not). */
    private void sendPlayPause() {
        if (rmc == null || loadedId == null) return;
        cmdUntil = System.currentTimeMillis() + 1800;
        if (wantPlay) rmc.play();
        else rmc.pause();
        main.removeCallbacks(confirm);
        main.postDelayed(confirm, 1600);
    }

    private final Runnable confirm = new Runnable() {
        @Override public void run() {
            if (rmc == null || loadedId == null || local == null) return;
            MediaStatus ms = rmc.getMediaStatus();
            if (ms == null) return;
            int st = ms.getPlayerState();
            boolean tvPlays = st == MediaStatus.PLAYER_STATE_PLAYING || st == MediaStatus.PLAYER_STATE_BUFFERING;
            if (local.getPlayWhenReady() != wantPlay) return; // you changed your mind since
            if (tvPlays != wantPlay && st != MediaStatus.PLAYER_STATE_IDLE && retries++ < 3) {
                rmc.requestStatus();
                sendPlayPause();
            }
        }
    };

    private final Player.Listener follow = new Player.Listener() {
        @Override public void onMediaItemTransition(MediaItem item, int reason) { loadCurrent(); }

        // "Play next", reordering, removing songs, shuffle or repeat: the TV's "Up next" box follows
        @Override public void onTimelineChanged(androidx.media3.common.Timeline t, int reason) { sendNext(); }
        @Override public void onShuffleModeEnabledChanged(boolean on) { sendNext(); }
        @Override public void onRepeatModeChanged(int mode) { sendNext(); }

        @Override public void onPlayWhenReadyChanged(boolean pwr, int reason) {
            if (rmc == null || loadedId == null) return;
            long now = System.currentTimeMillis();
            // the phone only paused/played because the TV did: nothing to send
            if (echoPwr != null && echoPwr == pwr && now < echoUntil) {
                echoPwr = null;
                return;
            }
            echoPwr = null;
            wantPlay = pwr;
            retries = 0;
            sendPlayPause();
        }

        @Override public void onPositionDiscontinuity(Player.PositionInfo o, Player.PositionInfo n, int reason) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK || rmc == null || local == null) return;
            if (System.currentTimeMillis() < quietUntil) return;
            if (o.mediaItemIndex != n.mediaItemIndex) return; // a new song: loadCurrent handles it
            quietUntil = System.currentTimeMillis() + 1500;
            rmc.seek(new MediaSeekOptions.Builder().setPosition(local.getCurrentPosition()).build());
        }

        @Override public void onPlaybackStateChanged(int st) {
            if (st == Player.STATE_IDLE && local != null && local.getMediaItemCount() == 0 && rmc != null) {
                rmc.stop();
                loadedId = null;
            }
        }
    };

    private void loadCurrent() {
        if (rmc == null || local == null) return;
        MediaItem mi = local.getCurrentMediaItem();
        if (mi == null || mi.mediaId == null || !mi.mediaId.matches("\\d+")) return;
        String id = mi.mediaId;
        String host = near.host();
        int port = near.port();
        if (host.isEmpty() || port <= 0 || token == null) {
            state("nowifi", "");
            return;
        }
        String base = "http://" + host + ":" + port + "/cast/";
        Uri u = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
        String mime = null;
        try {
            mime = ctx.getContentResolver().getType(u);
        } catch (Exception ignored) {
        }
        MediaMetadata md = new MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK);
        androidx.media3.common.MediaMetadata m = mi.mediaMetadata;
        if (m.title != null) md.putString(MediaMetadata.KEY_TITLE, m.title.toString());
        if (m.artist != null) md.putString(MediaMetadata.KEY_ARTIST, m.artist.toString());
        if (m.albumTitle != null) md.putString(MediaMetadata.KEY_ALBUM_TITLE, m.albumTitle.toString());
        md.addImage(new WebImage(Uri.parse(base + "art/" + token + "/" + id)));
        JSONObject cd = new JSONObject();
        String nextId = null;
        sentNext = "";
        try {
            cd.put("phone", phoneName);
            JSONObject ex = extras.get(id);
            if (ex != null && ex.has("colors")) cd.put("colors", ex.getJSONArray("colors"));
            int ni = local.getNextMediaItemIndex();
            if (ni != -1) {
                MediaItem nmi = local.getMediaItemAt(ni);
                if (nmi.mediaId != null && nmi.mediaId.matches("\\d+")) nextId = nmi.mediaId;
                sentNext = nmi.mediaId == null ? "" : nmi.mediaId;
                androidx.media3.common.MediaMetadata nm = nmi.mediaMetadata;
                cd.put("next", new JSONObject().put("title", nm.title == null ? "" : nm.title.toString()).put("artist", nm.artist == null ? "" : nm.artist.toString()));
            }
        } catch (Exception ignored) {
        }
        MediaInfo info = new MediaInfo.Builder(base + "file/" + token + "/" + id)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(mime == null ? "audio/mpeg" : mime)
                .setMetadata(md)
                .setCustomData(cd)
                .build();
        MediaLoadRequestData req = new MediaLoadRequestData.Builder()
                .setMediaInfo(info)
                .setAutoplay(local.getPlayWhenReady())
                .setCurrentTime(Math.max(0, local.getCurrentPosition()))
                .build();
        loadedId = id;
        if (!id.equals(retryId)) {
            retryId = id;
            reloads = 0;
        }
        quietUntil = System.currentTimeMillis() + 2500;
        final String title = m.title == null ? "" : m.title.toString();
        final String nid = nextId;
        rmc.load(req).setResultCallback(r -> {
            if (r.getStatus().isSuccess()) {
                sendArt(id);
                sendLyrics(id);
                sendNextArt(id, nid);
                return;
            }
            // Some TVs report a problem even though the song plays fine. Look again a moment later,
            // and only say it failed if the TV really isn't playing it.
            main.postDelayed(() -> {
                if (rmc == null || !id.equals(loadedId)) return;
                if (tvHasSong()) {
                    sendArt(id);
                    sendLyrics(id);
                    sendNextArt(id, nid);
                } else state("songfail", title);
            }, 2500);
        });
    }

    /** Colours and lyrics for a song, from the app (they aren't in the phone's player). */
    void extra(String id, String json) {
        main.post(() -> {
            try {
                JSONObject o = new JSONObject(json);
                // a message for the TV page itself (3D/8D on the TV)
                if (o.has("tv")) {
                    send(o.getJSONObject("tv"));
                    if (o.length() == 1) return;
                }
                if (o.has("lead")) {
                    lead = Math.max(-2, Math.min(2, o.optDouble("lead", 0)));
                    send(new JSONObject().put("t", "lead").put("o", lead));
                    if (o.length() == 1) return;
                }
                extras.put(id, o);
                if (extras.size() > 60) extras.remove(extras.keySet().iterator().next());
                if (id.equals(loadedId)) {
                    if (o.has("colors")) send(new JSONObject().put("t", "colors").put("colors", o.getJSONArray("colors")));
                    sendLyrics(id);
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void sendLyrics(String id) {
        try {
            JSONObject ex = extras.get(id);
            Object ly = ex == null ? null : ex.opt("ly");
            JSONObject msg = new JSONObject().put("t", "lyrics").put("lyrics", ly == null ? JSONObject.NULL : ly);
            if (msg.toString().length() < 60000) send(msg);
            if (lead != null) send(new JSONObject().put("t", "lead").put("o", lead));
        } catch (Exception ignored) {
        }
    }

    /** The cover goes to the TV inside a message (small JPEG), so the secure TV page can always show it. */
    private void sendArt(String id) {
        new Thread(() -> {
            try {
                byte[] b = Art.jpeg(ctx, Long.parseLong(id));
                String data = null;
                if (b != null) {
                    Bitmap bm = BitmapFactory.decodeByteArray(b, 0, b.length);
                    if (bm != null) {
                        int w = Math.min(360, bm.getWidth());
                        Bitmap sm = Bitmap.createScaledBitmap(bm, w, Math.max(1, bm.getHeight() * w / bm.getWidth()), true);
                        for (int q = 82; q >= 40 && data == null; q -= 14) {
                            ByteArrayOutputStream out = new ByteArrayOutputStream();
                            sm.compress(Bitmap.CompressFormat.JPEG, q, out);
                            String s = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                            if (s.length() < 55000) data = s;
                        }
                    }
                }
                JSONObject msg = new JSONObject().put("t", "art").put("data", data == null ? "" : data);
                main.post(() -> {
                    if (id.equals(loadedId)) send(msg);
                });
                // then the sharp one: up to 900 pixels, in pieces (one message to the TV can't be bigger than 64 KB)
                if (b != null) {
                    Bitmap bm = BitmapFactory.decodeByteArray(b, 0, b.length);
                    if (bm != null && bm.getWidth() > 360) {
                        int w = Math.min(900, bm.getWidth());
                        Bitmap big = Bitmap.createScaledBitmap(bm, w, Math.max(1, bm.getHeight() * w / bm.getWidth()), true);
                        String full = null;
                        for (int q = 88; q >= 60 && full == null; q -= 10) {
                            ByteArrayOutputStream out = new ByteArrayOutputStream();
                            big.compress(Bitmap.CompressFormat.JPEG, q, out);
                            String s2 = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                            if (s2.length() < 400000) full = s2;
                        }
                        if (full != null) {
                            final String f = full;
                            final int n = (f.length() + 49999) / 50000;
                            main.post(() -> {
                                if (!id.equals(loadedId)) return;
                                try {
                                    for (int i = 0; i < n; i++)
                                        send(new JSONObject().put("t", "artp").put("k", id).put("i", i).put("n", n).put("d", f.substring(i * 50000, Math.min(f.length(), (i + 1) * 50000))));
                                } catch (Exception ignored) {
                                }
                            });
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }).start();
    }

    /** Tells the TV which song plays next, when that changes while a song is playing. */
    private String sentNext = "";
    private void sendNext() {
        if (rmc == null || local == null || loadedId == null) return;
        MediaItem mi = local.getCurrentMediaItem();
        if (mi == null || !loadedId.equals(mi.mediaId)) return; // a new song is loading: it carries its own "next"
        try {
            int ni = local.getNextMediaItemIndex();
            String nid = null;
            JSONObject nx = null;
            if (ni != -1) {
                MediaItem nmi = local.getMediaItemAt(ni);
                nid = nmi.mediaId;
                androidx.media3.common.MediaMetadata nm = nmi.mediaMetadata;
                nx = new JSONObject().put("title", nm.title == null ? "" : nm.title.toString()).put("artist", nm.artist == null ? "" : nm.artist.toString());
            }
            String key = nid == null ? "" : nid;
            if (key.equals(sentNext)) return;
            sentNext = key;
            send(new JSONObject().put("t", "next").put("next", nx == null ? JSONObject.NULL : nx));
            if (nid != null && nid.matches("\\d+")) sendNextArt(loadedId, nid);
        } catch (Exception ignored) {
        }
    }

    /** A small cover of the song that plays next, for the TV's "Up next" pill (the TV only had its title before). */
    private void sendNextArt(String forId, String nextId) {
        if (nextId == null) return;
        new Thread(() -> {
            try {
                byte[] b = Art.jpeg(ctx, Long.parseLong(nextId));
                if (b == null) return;
                Bitmap bm = BitmapFactory.decodeByteArray(b, 0, b.length);
                if (bm == null) return;
                int w = Math.min(160, bm.getWidth());
                Bitmap sm = Bitmap.createScaledBitmap(bm, w, Math.max(1, bm.getHeight() * w / bm.getWidth()), true);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                sm.compress(Bitmap.CompressFormat.JPEG, 80, out);
                String data = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                if (data.length() > 55000) return;
                JSONObject msg = new JSONObject().put("t", "nextart").put("data", data);
                main.post(() -> {
                    if (forId.equals(loadedId)) send(msg);
                });
            } catch (Exception ignored) {
            }
        }).start();
    }

    private void send(JSONObject o) {
        try {
            if (session != null && session.isConnected()) session.sendMessage(NS, o.toString());
        } catch (Exception ignored) {
        }
    }

    /** True if the TV is playing (or getting ready to play) a song right now. */
    private boolean tvHasSong() {
        try {
            MediaStatus ms = rmc == null ? null : rmc.getMediaStatus();
            if (ms == null) return false;
            int st = ms.getPlayerState();
            return st == MediaStatus.PLAYER_STATE_PLAYING || st == MediaStatus.PLAYER_STATE_BUFFERING || st == MediaStatus.PLAYER_STATE_PAUSED;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- the phone follows the TV (TV remote, Google Home, drift) ----------

    private final RemoteMediaClient.Callback remote = new RemoteMediaClient.Callback() {
        @Override public void onStatusUpdated() {
            if (rmc == null || local == null || loadedId == null) return;
            long now = System.currentTimeMillis();
            // right after you pressed play/pause the TV may still report the old state: wait for it
            if (now < quietUntil || now < cmdUntil) return;
            MediaStatus ms = rmc.getMediaStatus();
            if (ms == null) return;
            int st = ms.getPlayerState();
            // someone used the TV's own remote: the phone follows (and doesn't send it back)
            if (st == MediaStatus.PLAYER_STATE_PAUSED && local.getPlayWhenReady()) {
                echoPwr = false;
                echoUntil = now + 1500;
                wantPlay = false;
                local.pause();
            } else if (st == MediaStatus.PLAYER_STATE_PLAYING && !local.getPlayWhenReady()) {
                echoPwr = true;
                echoUntil = now + 1500;
                wantPlay = true;
                local.play();
            }
        }
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!active) return;
            try {
                if (local == null) bindLocal();
                else if (rmc != null && loadedId != null && System.currentTimeMillis() > quietUntil) {
                    MediaStatus ms = rmc.getMediaStatus();
                    MediaItem mi = local.getCurrentMediaItem();
                    // ask the TV where it is every few seconds, so its position stays fresh between its own updates
                    if (++ticks % 3 == 0) rmc.requestStatus();
                    if (ms != null && mi != null && loadedId.equals(mi.mediaId) && ms.getPlayerState() == MediaStatus.PLAYER_STATE_PLAYING && local.isPlaying()) {
                        long d = rmc.getApproximateStreamPosition() - local.getCurrentPosition();
                        // keep the phone's clock (lyrics, progress bar) in step with what you hear from the TV:
                        // a big gap jumps, a small one is closed smoothly by playing the silent phone a little faster or slower
                        float want;
                        // (the phone is silent while casting, so a big speed change can't be heard)
                        if (Math.abs(d) > 500) {
                            quietUntil = System.currentTimeMillis() + 900;
                            local.seekTo(rmc.getApproximateStreamPosition() + 150);
                            want = 1f;
                        } else if (Math.abs(d) > 150) want = d > 0 ? 1.25f : 0.8f;
                        else if (Math.abs(d) > 60) want = d > 0 ? 1.08f : 0.92f;
                        else want = 1f;
                        if (want != nudge) {
                            nudge = want;
                            local.setPlaybackParameters(new PlaybackParameters(want));
                        }
                    } else if (ms != null && ms.getPlayerState() == MediaStatus.PLAYER_STATE_IDLE && ms.getIdleReason() == MediaStatus.IDLE_REASON_ERROR
                            && mi != null && loadedId.equals(mi.mediaId) && reloads < 2 && System.currentTimeMillis() - lastReload > 8000) {
                        // the TV stopped with an error: try the song once or twice more, never in a quick loop
                        reloads++;
                        lastReload = System.currentTimeMillis();
                        loadCurrent();
                    }
                    if (local.getVolume() != 0f) local.setVolume(0f);
                }
            } catch (Exception ignored) {
            }
            main.postDelayed(this, 1000);
        }
    };
}
