package io.github.shrowdkamzshipit.sonata;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor;
import androidx.media3.exoplayer.source.ShuffleOrder;
import androidx.media3.session.CacheBitmapLoader;
import androidx.media3.session.CommandButton;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionResult;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

/**
 * Plays the music. Runs as a media service so playback continues in the background,
 * with the system media notification, lock-screen and headset controls.
 */
public class PlaybackService extends MediaSessionService {

    static PlaybackService instance;
    /** Receives events for the app screen (set by MainActivity while it is open). */
    static Consumer<String> sink;

    ExoPlayer player;
    /** The 3D / 8D effect, applied to everything Sonata plays. */
    final SpaceAudio space = new SpaceAudio();
    private MediaSession session;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** Paused for 5 minutes: put the player to sleep. It lets go of the sound decoder and the audio output
     *  (which stay busy even while paused); the queue and the position stay, and the notification stays.
     *  Pressing Play (notification, lock screen, headphones or the app) wakes it up exactly where it was. */
    private static final long SLEEP_AFTER_MS = 5 * 60 * 1000;
    private final Runnable hibernate = () -> {
        if (player == null || player.getPlayWhenReady() || player.getMediaItemCount() == 0) return;
        if (player.getPlaybackState() == Player.STATE_IDLE) return;
        if (Jam.cur != null || (Cast.cur != null && Cast.cur.casting())) return; // those need the player ready
        player.stop();
    };
    private int errorsInARow = 0;

    // ---------- buttons on the media notification and lock screen ----------
    private static final SessionCommand CMD_SHUFFLE = new SessionCommand("sonata.SHUFFLE", Bundle.EMPTY);
    private static final SessionCommand CMD_REPEAT = new SessionCommand("sonata.REPEAT", Bundle.EMPTY);
    private static final SessionCommand CMD_LIKE = new SessionCommand("sonata.LIKE", Bundle.EMPTY);
    /** The song ids in Favorites, as the app last told us, so the heart is right even with the app closed. */
    private final HashSet<String> liked = new HashSet<>();

    // ---------- shuffle ----------
    /** The order songs play in while shuffle is on (positions in the queue). The song you start always comes first. */
    final ArrayList<Integer> order = new ArrayList<>();
    private final Random random = new Random();

    /** Wired headset button: 1 tap = play/pause, 2 taps = next song, 3 taps = previous song. */
    private static final long TAP_WINDOW_MS = 450;
    private int taps = 0;
    private final Runnable tapsDone = () -> {
        int n = taps;
        taps = 0;
        if (player == null || n == 0) return;
        if (n == 1) {
            if (player.getPlayWhenReady()) {
                player.pause();
            } else {
                if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
                else if (player.getPlaybackState() == Player.STATE_ENDED) player.seekToDefaultPosition(player.getCurrentMediaItemIndex());
                player.play();
            }
        } else if (n == 2) {
            if (player.hasNextMediaItem()) player.seekToNextMediaItem();
        } else {
            if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem();
            else player.seekTo(0);
        }
    };
    private final Runnable sleeper = () -> {
        if (player != null) player.pause();
        send("{\"t\":\"slept\"}");
    };

    @Override
    public void onCreate() {
        super.onCreate();
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this) {
            @Override
            protected AudioSink buildAudioSink(@NonNull Context context, boolean enableFloatOutput, boolean enableAudioTrackPlaybackParams) {
                return new DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        // "Skip silence" only trims real gaps (1.5 s of near silence, like the gap between
                        // songs). Media3's default trims every quiet 0.1 s inside a song too, which made
                        // songs sound like they kept speeding up and pulled the lyrics out of time.
                        .setAudioProcessorChain(new DefaultAudioSink.DefaultAudioProcessorChain(
                                new AudioProcessor[]{space},
                                new SilenceSkippingAudioProcessor(1_500_000, 0.1f, 400_000, 0, (short) 200),
                                new SonicAudioProcessor()))
                        .build();
            }
        };
        player = new ExoPlayer.Builder(this, renderers)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(), true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build();
        player.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                send("{\"t\":\"err\",\"idx\":" + player.getCurrentMediaItemIndex() + "}");
                errorsInARow++;
                if (errorsInARow < 6 && player.hasNextMediaItem()) {
                    player.seekToNextMediaItem();
                    player.prepare();
                    player.play();
                } else {
                    errorsInARow = 0;
                }
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                if (isPlaying) errorsInARow = 0;
            }

            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                main.removeCallbacks(hibernate);
                if (!playWhenReady) main.postDelayed(hibernate, SLEEP_AFTER_MS);
                // waking up from the 5-minute sleep: get the song ready again, from the same spot
                else if (player.getPlaybackState() == Player.STATE_IDLE && player.getMediaItemCount() > 0) player.prepare();
            }

            @Override
            public void onMediaItemTransition(@Nullable MediaItem item, int reason) {
                updateButtons();
            }

            @Override
            public void onShuffleModeEnabledChanged(boolean on) {
                updateButtons();
            }

            @Override
            public void onRepeatModeChanged(int mode) {
                updateButtons();
            }

            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    // The "stop at the end of this song" sleep timer just fired.
                    player.setPauseAtEndOfMediaItems(false);
                    send("{\"t\":\"slept\"}");
                }
            }
        });

        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        PendingIntent openApp = PendingIntent.getActivity(this, 0,
                open == null ? new Intent(this, MainActivity.class) : open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        // Sonata's own note icon in the status bar and media notification.
        DefaultMediaNotificationProvider notifications = new DefaultMediaNotificationProvider.Builder(this).build();
        notifications.setSmallIcon(R.drawable.ic_stat_sonata);
        setMediaNotificationProvider(notifications);

        session = new MediaSession.Builder(this, player)
                .setSessionActivity(openApp)
                .setBitmapLoader(new CacheBitmapLoader(new Art.Loader(this)))
                .setCallback(new MediaSession.Callback() {
                    @NonNull
                    @Override
                    public MediaSession.ConnectionResult onConnect(@NonNull MediaSession s, @NonNull MediaSession.ControllerInfo c) {
                        SessionCommands cmds = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                                .add(CMD_SHUFFLE).add(CMD_REPEAT).add(CMD_LIKE).build();
                        return new MediaSession.ConnectionResult.AcceptedResultBuilder(s)
                                .setAvailableSessionCommands(cmds).setCustomLayout(buttons()).build();
                    }

                    @NonNull
                    @Override
                    public ListenableFuture<SessionResult> onCustomCommand(@NonNull MediaSession s, @NonNull MediaSession.ControllerInfo c,
                                                                           @NonNull SessionCommand cmd, @NonNull Bundle args) {
                        String a = cmd.customAction;
                        if (a.equals(CMD_SHUFFLE.customAction)) setShuffle(!player.getShuffleModeEnabled());
                        else if (a.equals(CMD_REPEAT.customAction)) {
                            int m = player.getRepeatMode();
                            player.setRepeatMode(m == Player.REPEAT_MODE_OFF ? Player.REPEAT_MODE_ALL
                                    : m == Player.REPEAT_MODE_ALL ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
                        } else if (a.equals(CMD_LIKE.customAction)) toggleLike();
                        return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                    }

                    @Override
                    public boolean onMediaButtonEvent(@NonNull MediaSession s, @NonNull MediaSession.ControllerInfo from, @NonNull Intent intent) {
                        return headsetTap(from, intent);
                    }
                })
                .build();
        instance = this;
        loadLiked();
        updateButtons();
    }

    // ---------- lock-screen buttons ----------

    private CommandButton button(SessionCommand cmd, int icon, String name) {
        return new CommandButton.Builder().setSessionCommand(cmd).setIconResId(icon).setDisplayName(name).build();
    }

    private List<CommandButton> buttons() {
        boolean sh = player != null && player.getShuffleModeEnabled();
        int rp = player == null ? Player.REPEAT_MODE_OFF : player.getRepeatMode();
        boolean like = liked.contains(currentId());
        return Arrays.asList(
                button(CMD_SHUFFLE, sh ? R.drawable.ic_btn_shuffle_on : R.drawable.ic_btn_shuffle_off, sh ? "Shuffle on" : "Shuffle off"),
                button(CMD_REPEAT, rp == Player.REPEAT_MODE_ONE ? R.drawable.ic_btn_repeat_one
                        : rp == Player.REPEAT_MODE_ALL ? R.drawable.ic_btn_repeat_all : R.drawable.ic_btn_repeat_off,
                        rp == Player.REPEAT_MODE_ONE ? "Repeat one" : rp == Player.REPEAT_MODE_ALL ? "Repeat all" : "Repeat off"),
                button(CMD_LIKE, like ? R.drawable.ic_btn_heart_on : R.drawable.ic_btn_heart_off, like ? "Remove from Favorites" : "Add to Favorites"));
    }

    void updateButtons() {
        if (session != null) session.setCustomLayout(buttons());
    }

    private String currentId() {
        if (player == null) return "";
        MediaItem m = player.getCurrentMediaItem();
        return m == null ? "" : m.mediaId;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("sonata", MODE_PRIVATE);
    }

    private void loadLiked() {
        try {
            JSONArray a = new JSONArray(prefs().getString("liked", "[]"));
            liked.clear();
            for (int i = 0; i < a.length(); i++) liked.add(a.getString(i));
        } catch (Exception ignored) {
        }
    }

    /** The app moved songs around in Up next while shuffled: this is the new play order. */
    void setOrder(JSONArray a) {
        if (player == null) return;
        int n = player.getMediaItemCount();
        if (a.length() != n) return;
        ArrayList<Integer> o = new ArrayList<>();
        boolean[] seen = new boolean[n];
        for (int i = 0; i < n; i++) {
            int v = a.optInt(i, -1);
            if (v < 0 || v >= n || seen[v]) return;
            seen[v] = true;
            o.add(v);
        }
        order.clear();
        order.addAll(o);
        applyOrder();
    }

    /** The app tells us which songs are in Favorites. */
    void setLiked(JSONArray ids) {
        liked.clear();
        for (int i = 0; i < ids.length(); i++) liked.add(ids.optString(i));
        prefs().edit().putString("liked", ids.toString()).apply();
        updateButtons();
    }

    /** The heart on the lock screen: changes it straight away and tells the app (or saves it for later). */
    private void toggleLike() {
        String id = currentId();
        if (id.isEmpty()) return;
        boolean on = !liked.contains(id);
        if (on) liked.add(id);
        else liked.remove(id);
        prefs().edit().putString("liked", new JSONArray(liked).toString()).apply();
        try {
            JSONObject pend = new JSONObject(prefs().getString("likesToSync", "{}"));
            pend.put(id, on);
            prefs().edit().putString("likesToSync", pend.toString()).apply();
        } catch (Exception ignored) {
        }
        updateButtons();
        send("{\"t\":\"likes\"}");
    }

    /** Hearts tapped on the lock screen that the app hasn't picked up yet: {"id": true/false}. */
    String takeLikes() {
        String s = prefs().getString("likesToSync", "{}");
        prefs().edit().remove("likesToSync").apply();
        return s;
    }

    // ---------- shuffle order ----------

    /** Turns shuffle on or off. Turning it on starts a fresh order from the song that is playing. */
    void setShuffle(boolean on) {
        if (player == null) return;
        if (on) reshuffle(player.getCurrentMediaItemIndex());
        player.setShuffleModeEnabled(on);
        if (on) applyOrder();
    }

    /** A new random order that starts with {@code first}, so every song in the list gets played. */
    void reshuffle(int first) {
        int n = player == null ? 0 : player.getMediaItemCount();
        order.clear();
        ArrayList<Integer> rest = new ArrayList<>();
        for (int i = 0; i < n; i++) if (i != first) rest.add(i);
        Collections.shuffle(rest, random);
        if (first >= 0 && first < n) order.add(first);
        order.addAll(rest);
    }

    void applyOrder() {
        if (player == null || !player.getShuffleModeEnabled()) return;
        int n = player.getMediaItemCount();
        if (order.size() != n) reshuffle(player.getCurrentMediaItemIndex());
        int[] a = new int[order.size()];
        for (int i = 0; i < a.length; i++) a[i] = order.get(i);
        player.setShuffleOrder(new ShuffleOrder.DefaultShuffleOrder(a, random.nextLong()));
    }

    /** A new queue was set, starting at {@code start}. */
    void queueSet(int start) {
        reshuffle(start);
        applyOrder();
    }

    /** A song was added at {@code at}. "Play next" songs go straight after the one before them; others go last. */
    void inserted(int at, boolean next) {
        for (int i = 0; i < order.size(); i++) if (order.get(i) >= at) order.set(i, order.get(i) + 1);
        int after = next ? order.indexOf(at - 1) : -1;
        if (after >= 0) order.add(after + 1, at);
        else order.add(at);
        applyOrder();
    }

    void removed(int k) {
        order.remove(Integer.valueOf(k));
        for (int i = 0; i < order.size(); i++) if (order.get(i) > k) order.set(i, order.get(i) - 1);
        applyOrder();
    }

    void moved(int from, int to) {
        for (int i = 0; i < order.size(); i++) {
            int v = order.get(i);
            if (v == from) v = to;
            else if (from < to && v > from && v <= to) v--;
            else if (from > to && v >= to && v < from) v++;
            order.set(i, v);
        }
        applyOrder();
    }

    /** Counts quick presses of a headset's single button; other buttons are left to Android. */
    @SuppressWarnings("deprecation")
    private boolean headsetTap(MediaSession.ControllerInfo from, Intent intent) {
        // Buttons in the notification and lock screen come from Android itself and act straight away.
        if (from.getControllerVersion() != MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION) return false;
        KeyEvent key = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class)
                : intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (key == null) return false;
        int code = key.getKeyCode();
        if (code != KeyEvent.KEYCODE_HEADSETHOOK && code != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) return false;
        if (key.getAction() != KeyEvent.ACTION_DOWN) return true;
        if (key.getRepeatCount() > 0) return true; // holding the button down is not a tap
        taps++;
        main.removeCallbacks(tapsDone);
        main.postDelayed(tapsDone, TAP_WINDOW_MS);
        return true;
    }

    static void send(String json) {
        Consumer<String> s = sink;
        if (s != null) s.accept(json);
    }

    /** Pause after {@code ms} milliseconds, or at the end of the current song. */
    void sleep(long ms, boolean endOfSong) {
        main.removeCallbacks(sleeper);
        player.setPauseAtEndOfMediaItems(endOfSong);
        if (ms > 0) main.postDelayed(sleeper, ms);
    }

    @Nullable
    @Override
    public MediaSession onGetSession(@NonNull MediaSession.ControllerInfo controllerInfo) {
        return session;
    }

    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        // Keep playing after the app is swiped away; stop only if nothing is playing.
        if (player == null || !player.getPlayWhenReady() || player.getMediaItemCount() == 0) {
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        instance = null;
        main.removeCallbacks(sleeper);
        main.removeCallbacks(hibernate);
        main.removeCallbacks(tapsDone);
        if (session != null) session.release();
        if (player != null) player.release();
        session = null;
        player = null;
        super.onDestroy();
    }
}
