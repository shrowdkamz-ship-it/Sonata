package io.github.shrowdkamzshipit.sonata;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor;
import androidx.media3.session.CacheBitmapLoader;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;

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
    private int errorsInARow = 0;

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
                    @Override
                    public boolean onMediaButtonEvent(@NonNull MediaSession s, @NonNull MediaSession.ControllerInfo from, @NonNull Intent intent) {
                        return headsetTap(from, intent);
                    }
                })
                .build();
        instance = this;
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
        main.removeCallbacks(tapsDone);
        if (session != null) session.release();
        if (player != null) player.release();
        session = null;
        player = null;
        super.onDestroy();
    }
}
