package io.github.shrowdkamzshipit.sonata;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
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
    private MediaSession session;
    private final Handler main = new Handler(Looper.getMainLooper());
    private int errorsInARow = 0;
    private final Runnable sleeper = () -> {
        if (player != null) player.pause();
        send("{\"t\":\"slept\"}");
    };

    @Override
    public void onCreate() {
        super.onCreate();
        player = new ExoPlayer.Builder(this)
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
        session = new MediaSession.Builder(this, player).setSessionActivity(openApp).build();
        instance = this;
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
        if (session != null) session.release();
        if (player != null) player.release();
        session = null;
        player = null;
        super.onDestroy();
    }
}
