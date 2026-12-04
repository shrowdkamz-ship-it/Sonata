package io.github.shrowdkamzshipit.sonata;

import android.content.ContentUris;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.MediaStore;

import androidx.annotation.Nullable;
import androidx.media3.common.util.BitmapLoader;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.Executors;

/** Reads a song's cover picture, for the app screens and for the lock screen and notification. */
final class Art {

    /** Covers are handed to Android as sonata-art://song/<song id>. */
    static final String SCHEME = "sonata-art";

    private Art() {
    }

    static Uri uriFor(String songId) {
        return Uri.parse(SCHEME + "://song/" + songId);
    }

    /** Where your own covers are kept: covers/<song id>.jpg, or covers/<song id>.none for "no cover". */
    static java.io.File custom(Context ctx, long id, boolean none) {
        java.io.File d = new java.io.File(ctx.getFilesDir(), "covers");
        if (!d.exists()) d.mkdirs();
        return new java.io.File(d, id + (none ? ".none" : ".jpg"));
    }

    /**
     * The cover as JPEG bytes, or null if the song has none.
     *
     * Only the picture stored inside the song file is used. (Android's quick "thumbnail" for a song without
     * one grabs the biggest photo in the same folder, which is how people's own photos ended up as covers.)
     */
    @Nullable
    static byte[] jpeg(Context ctx, long id) {
        try {
            if (custom(ctx, id, true).exists()) return null;
            java.io.File f = custom(ctx, id, false);
            if (f.exists()) {
                byte[] b = new byte[(int) f.length()];
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                    int got = 0;
                    while (got < b.length) {
                        int n = in.read(b, got, b.length - got);
                        if (n < 0) break;
                        got += n;
                    }
                }
                return b;
            }
        } catch (Exception ignored) {
        }
        Uri u = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        byte[] pic;
        try {
            r.setDataSource(ctx, u);
            pic = r.getEmbeddedPicture();
        } catch (Exception e) {
            return null;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
        if (pic == null || pic.length == 0) return null;
        if (pic.length < 160_000) return pic;
        // big pictures are shrunk to 512 px so lists stay quick
        try {
            Bitmap b = Loader.decode(pic);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.JPEG, 88, bytes);
            return bytes.toByteArray();
        } catch (Exception e) {
            return pic;
        }
    }

    /** Loads covers for the media notification and lock screen, off the main thread. */
    static final class Loader implements BitmapLoader {
        private final Context ctx;
        private final ListeningExecutorService work =
                MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor());

        Loader(Context ctx) {
            this.ctx = ctx.getApplicationContext();
        }

        @Override
        public boolean supportsMimeType(String mimeType) {
            return mimeType != null && mimeType.startsWith("image/");
        }

        @Override
        public ListenableFuture<Bitmap> decodeBitmap(byte[] data) {
            return work.submit(() -> decode(data));
        }

        @Override
        public ListenableFuture<Bitmap> loadBitmap(Uri uri) {
            return work.submit(() -> {
                if ("http".equals(uri.getScheme())) {
                    // a Jam song's cover, from the friend's phone that has it
                    byte[] data = Jam.httpBytes(uri.toString());
                    if (data == null || data.length == 0) throw new IllegalStateException("No cover");
                    return decode(data);
                }
                if (!SCHEME.equals(uri.getScheme())) throw new IllegalArgumentException("Unknown cover " + uri);
                byte[] data = jpeg(ctx, Long.parseLong(uri.getLastPathSegment()));
                if (data == null) throw new IllegalStateException("This song has no cover");
                return decode(data);
            });
        }

        static Bitmap decode(byte[] data) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int scale = 1;
            while (o.outWidth / (scale * 2) >= 512 && o.outHeight / (scale * 2) >= 512) scale *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = scale;
            Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (b == null) throw new IllegalArgumentException("Could not read the cover");
            return b;
        }
    }
}
