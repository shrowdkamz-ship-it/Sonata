package io.github.shrowdkamzshipit.sonata;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/**
 * Changes the song title stored inside an MP3 file (its ID3 tag).
 * Everything else in the tag (artist, album, cover...) is kept exactly as it was.
 * If the new title fits in the space the old tag already uses, only the start of the file is rewritten.
 */
final class Id3 {
    private Id3() {}

    static final int PAD = 2048;

    /** ch reads the file, w writes it (they can be the same channel). Returns "ok" when the title was written, or "unsupported" for tags this can't safely edit. */
    static String setTitle(FileChannel ch, FileChannel w, String title, File tmpDir) throws IOException {
        long len = ch.size();
        byte[] h = read(ch, 0, (int) Math.min(10, len));
        int ver = 3, oldTotal = 0, oldBody = 0;
        byte[] frames = new byte[0];
        boolean inPlaceOk = false;
        if (h.length == 10 && h[0] == 'I' && h[1] == 'D' && h[2] == '3') {
            ver = h[3];
            int flags = h[5] & 0xff;
            if (ver != 3 && ver != 4) return "unsupported";      // very old (v2.2) tags
            if ((flags & 0x80) != 0 && ver == 3) return "unsupported"; // whole-tag unsynchronisation
            oldBody = syncsafe(h, 6);
            oldTotal = 10 + oldBody + ((flags & 0x10) != 0 ? 10 : 0);
            if (oldTotal > len) return "unsupported";
            byte[] body = read(ch, 10, oldBody);
            int p = 0;
            if ((flags & 0x40) != 0) { // extended header: optional, dropped
                int es = ver == 4 ? syncsafe(body, 0) : int32(body, 0) + 4;
                if (es < 0 || es > body.length) return "unsupported";
                p = es;
            }
            ByteArrayOutputStream keep = new ByteArrayOutputStream();
            while (p + 10 <= body.length) {
                if (body[p] == 0) break; // padding
                String id = new String(body, p, 4, StandardCharsets.ISO_8859_1);
                int fs = ver == 4 ? syncsafe(body, p + 4) : int32(body, p + 4);
                if (fs < 0 || p + 10 + fs > body.length || !id.matches("[A-Z0-9]{4}")) break;
                if (!id.equals("TIT2")) keep.write(body, p, 10 + fs);
                p += 10 + fs;
            }
            frames = keep.toByteArray();
            inPlaceOk = (flags & 0x10) == 0;
        }
        byte[] tit = titleFrame(title, ver);
        int need = tit.length + frames.length;
        int bodySize;
        boolean inPlace = inPlaceOk && oldTotal > 0 && need <= oldBody;
        bodySize = inPlace ? oldBody : need + PAD;
        ByteBuffer tag = ByteBuffer.allocate(10 + bodySize);
        tag.put(new byte[]{'I', 'D', '3', (byte) ver, 0, 0});
        tag.put(syncsafeBytes(bodySize));
        tag.put(tit).put(frames);
        tag.position(0);

        if (inPlace) {
            writeAll(w, tag, 0);
        } else {
            // Move the music part after a bigger tag: copy it aside, then write tag + music back.
            File tmp = File.createTempFile("id3", ".part", tmpDir);
            try (RandomAccessFile t = new RandomAccessFile(tmp, "rw"); FileChannel tc = t.getChannel()) {
                long n = len - oldTotal, done = 0;
                while (done < n) done += ch.transferTo(oldTotal + done, n - done, tc);
                writeAll(w, tag, 0);
                long at = 10 + bodySize; done = 0;
                while (done < n) done += tc.transferTo(done, n - done, w.position(at + done));
                w.truncate(at + n);
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
        // The old-style tag at the very end (ID3v1), if there is one
        long sz = ch.size();
        if (sz >= 128) {
            byte[] v1 = read(ch, sz - 128, 3);
            if (v1[0] == 'T' && v1[1] == 'A' && v1[2] == 'G') {
                byte[] t = new byte[30];
                byte[] s = title.getBytes(StandardCharsets.ISO_8859_1);
                System.arraycopy(s, 0, t, 0, Math.min(30, s.length));
                writeAll(w, ByteBuffer.wrap(t), sz - 125);
            }
        }
        return "ok";
    }

    private static byte[] titleFrame(String title, int ver) {
        byte[] text;
        byte enc;
        if (ver == 4) {
            enc = 3; text = title.getBytes(StandardCharsets.UTF_8);
        } else {
            enc = 1; byte[] u = title.getBytes(StandardCharsets.UTF_16LE);
            text = new byte[u.length + 2]; text[0] = (byte) 0xFF; text[1] = (byte) 0xFE;
            System.arraycopy(u, 0, text, 2, u.length);
        }
        int size = 1 + text.length;
        ByteBuffer b = ByteBuffer.allocate(10 + size);
        b.put(new byte[]{'T', 'I', 'T', '2'});
        if (ver == 4) b.put(syncsafeBytes(size)); else b.putInt(size);
        b.put(new byte[]{0, 0}).put(enc).put(text);
        return b.array();
    }

    private static byte[] read(FileChannel ch, long pos, int n) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(n);
        while (b.hasRemaining()) { int r = ch.read(b, pos + b.position()); if (r < 0) break; }
        return b.array();
    }

    private static void writeAll(FileChannel ch, ByteBuffer b, long pos) throws IOException {
        while (b.hasRemaining()) ch.write(b, pos + b.position());
    }

    private static int syncsafe(byte[] b, int o) {
        return ((b[o] & 0x7f) << 21) | ((b[o + 1] & 0x7f) << 14) | ((b[o + 2] & 0x7f) << 7) | (b[o + 3] & 0x7f);
    }

    private static int int32(byte[] b, int o) {
        return ((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16) | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff);
    }

    private static byte[] syncsafeBytes(int n) {
        return new byte[]{(byte) ((n >> 21) & 0x7f), (byte) ((n >> 14) & 0x7f), (byte) ((n >> 7) & 0x7f), (byte) (n & 0x7f)};
    }
}
