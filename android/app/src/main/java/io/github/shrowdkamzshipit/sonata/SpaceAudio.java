package io.github.shrowdkamzshipit.sonata;

import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Sonata's "audio space" effect, made for headphones.
 * <ul>
 *   <li>3D: the music sits around you instead of inside your head (virtual speakers, wider stereo, a soft room).</li>
 *   <li>8D: the music slowly circles your head (moving left/right timing, level and muffling, plus a room).</li>
 * </ul>
 * Switching fades smoothly between modes, so it can be changed while a song plays.
 *
 * The bass (below about 150 Hz) is kept out of the effect: it stays centred and untouched, like real bass,
 * which you can't really place in a room. Only the rest of the sound moves and gets the room. A smooth
 * limiter (turning the volume down for a moment instead of squashing the wave) keeps loud songs clean.
 */
final class SpaceAudio extends BaseAudioProcessor {

    static final int OFF = 0, THREE_D = 1, EIGHT_D = 2;

    private volatile int target = OFF;
    private int mode = OFF;     // the effect currently being faded in or out
    private float mix = 0f;     // 0 = original sound, 1 = full effect
    private float fadeStep;
    private int sampleRate = 44100, inChannels = 2;

    // 8D movement
    private double phase = 0;
    private float panLpL, panLpR;
    // delay lines for the ear timing differences
    private static final int RING = 4096, MASK = RING - 1;
    private final float[] ringM = new float[RING], ringL = new float[RING], ringR = new float[RING];
    private int w = 0;
    // 3D crossfeed filters
    private float xfL, xfR;
    // room
    private final Room room = new Room();
    // bass split (two gentle low-pass steps) and the limiter's volume
    private float bL1, bL2, bR1, bR2, bassA;
    private float lim = 1f, limRelease;

    /** Surround: which part of the room this phone plays (0 = the whole song as normal). */
    static final int SPOT_NONE = 0, FRONT_LEFT = 1, FRONT_RIGHT = 2, BACK_LEFT = 3, BACK_RIGHT = 4, CENTRE = 5, SIDE_LEFT = 6, SIDE_RIGHT = 7;
    private volatile int spot = SPOT_NONE;
    private final float[] spL = new float[RING], spR = new float[RING];

    void setSpot(int s) {
        spot = (s >= 1 && s <= 7) ? s : SPOT_NONE;
    }

    void setMode(int m) {
        target = (m == THREE_D || m == EIGHT_D) ? m : OFF;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat in) {
        if (in.encoding != C.ENCODING_PCM_16BIT || (in.channelCount != 1 && in.channelCount != 2)) {
            return AudioFormat.NOT_SET; // anything unusual plays untouched
        }
        sampleRate = in.sampleRate;
        inChannels = in.channelCount;
        fadeStep = 1f / (0.35f * sampleRate);
        room.setup(sampleRate);
        bassA = (float) (1 - Math.exp(-2 * Math.PI * 150.0 / sampleRate));
        limRelease = (float) (1 - Math.exp(-1.0 / (0.25 * sampleRate)));
        return new AudioFormat(in.sampleRate, 2, C.ENCODING_PCM_16BIT);
    }

    @Override
    public void queueInput(ByteBuffer input) {
        int frames = input.remaining() / (2 * inChannels);
        if (frames == 0) return;
        ByteBuffer out = replaceOutputBuffer(frames * 4);
        out.order(ByteOrder.nativeOrder());
        input.order(ByteOrder.nativeOrder());

        final double turn = 2 * Math.PI * 0.11 / sampleRate; // one circle about every 9 seconds
        final float maxItd = 0.00066f * sampleRate;          // up to ~0.66 ms between the ears
        float aFar = 1f, aNear = 1f;

        for (int f = 0; f < frames; f++) {
            float l = input.getShort() / 32768f;
            float r = inChannels == 2 ? input.getShort() / 32768f : l;

            // fade: out of the old mode, then into the new one
            int t = target;
            if (t != mode) {
                mix -= fadeStep;
                if (mix <= 0f) {
                    mix = 0f;
                    mode = t;
                }
            } else if (mode != OFF && mix < 1f) {
                mix = Math.min(1f, mix + fadeStep);
            }

            // split off the bass: lowL/lowR stay as they are, hl/hr go through the effect
            bL1 += bassA * (l - bL1);
            bL2 += bassA * (bL1 - bL2);
            bR1 += bassA * (r - bR1);
            bR2 += bassA * (bR1 - bR2);
            float lowL = bL2, lowR = bR2, hl = l - lowL, hr = r - lowR;
            ringL[w] = hl;
            ringR[w] = hr;
            float m = 0.5f * (hl + hr), s = 0.5f * (hl - hr);
            ringM[w] = m;

            float ol = l, or = r;
            if (mode != OFF && mix > 0f) {
                float el, er;
                if (mode == EIGHT_D) {
                    phase += turn;
                    if (phase > 2 * Math.PI) phase -= 2 * Math.PI;
                    if ((f & 31) == 0) {
                        // the ear facing away hears the sound later and more muffled
                        float side = (float) Math.abs(Math.sin(phase));
                        aFar = coef(19000f - 15500f * side);
                        aNear = coef(19000f);
                    }
                    float pan = (float) Math.sin(phase);   // -1 left ... +1 right
                    float front = (float) Math.cos(phase); // behind you is a little duller and quieter
                    float delayed = read(ringM, maxItd * Math.abs(pan));
                    float gl = (float) Math.cos((pan + 1) * Math.PI / 4) * 1.18f;
                    float gr = (float) Math.sin((pan + 1) * Math.PI / 4) * 1.18f;
                    float back = 1f - 0.18f * Math.max(0f, -front);
                    float leftIn = pan > 0 ? delayed : m, rightIn = pan > 0 ? m : delayed;
                    panLpL += (pan > 0 ? aFar : aNear) * (leftIn - panLpL);
                    panLpR += (pan > 0 ? aNear : aFar) * (rightIn - panLpR);
                    el = (panLpL * gl + 0.3f * s) * back;
                    er = (panLpR * gr - 0.3f * s) * back;
                    room.process(m);
                    el += 0.22f * room.l + lowL;
                    er += 0.22f * room.r + lowR;
                } else {
                    // virtual speakers: each ear also hears the other side, slightly later and softer
                    float dl = read(ringL, 0.00028f * sampleRate), dr = read(ringR, 0.00028f * sampleRate);
                    float a = coef(3800f);
                    xfL += a * (dr - xfL);
                    xfR += a * (dl - xfR);
                    float cl = hl + 0.32f * xfL, cr = hr + 0.32f * xfR;
                    float cm = 0.5f * (cl + cr), cs = 0.5f * (cl - cr) * 1.45f;
                    room.process(m);
                    el = (cm + cs) * 0.84f + 0.16f * room.l + lowL;
                    er = (cm - cs) * 0.84f + 0.16f * room.r + lowR;
                }
                ol = l + (el - l) * mix;
                or = r + (er - r) * mix;
            }
            // Surround: this phone is one speaker in the room, so it plays just its part (the same in both ears)
            int sp = spot;
            spL[w] = l;
            spR[w] = r;
            if (sp != SPOT_NONE) {
                float x;
                if (sp == FRONT_LEFT) x = l;
                else if (sp == FRONT_RIGHT) x = r;
                else if (sp == CENTRE) x = 0.5f * (l + r);
                else if (sp == SIDE_LEFT || sp == SIDE_RIGHT) {
                    // at your side: mostly its own side, plus some of the recording's "space", between the front and the back
                    int d = (int) (0.012f * sampleRate);
                    float dl = spL[(w - d) & MASK], dr = spR[(w - d) & MASK];
                    x = sp == SIDE_LEFT ? 0.7f * l + 0.45f * (dl - dr) : 0.7f * r + 0.45f * (dr - dl);
                } else {
                    // behind you: mostly the "space" in the recording (left minus right), a little later and softer
                    int d = (int) (0.012f * sampleRate);
                    float dl = spL[(w - d) & MASK], dr = spR[(w - d) & MASK];
                    float amb = sp == BACK_LEFT ? dl - dr : dr - dl;
                    x = 0.75f * amb + 0.35f * (sp == BACK_LEFT ? dl : dr);
                }
                ol = or = x;
            }
            // smooth limiter: only while the effect is on (or still letting go)
            if (mode != OFF || spot != SPOT_NONE || lim < 1f) {
                float peak = Math.max(Math.abs(ol), Math.abs(or));
                if (peak * lim > 0.97f) lim = 0.97f / peak;
                else lim += limRelease * (1f - lim);
                ol *= lim;
                or *= lim;
            }
            w = (w + 1) & MASK;
            out.putShort(toPcm(ol));
            out.putShort(toPcm(or));
        }
        input.position(input.limit());
        out.flip();
    }

    private float coef(float hz) {
        return (float) (1 - Math.exp(-2 * Math.PI * Math.min(hz, sampleRate * 0.45f) / sampleRate));
    }

    /** Reads a delay line {@code d} samples back, between samples when needed. */
    private float read(float[] ring, float d) {
        int i = (int) d;
        float frac = d - i;
        float a = ring[(w - i) & MASK], b = ring[(w - i - 1) & MASK];
        return a + (b - a) * frac;
    }

    private static short toPcm(float x) {
        return (short) Math.max(-32768, Math.min(32767, Math.round(x * 32767f)));
    }

    @Override
    protected void onFlush() {
        java.util.Arrays.fill(ringM, 0);
        java.util.Arrays.fill(ringL, 0);
        java.util.Arrays.fill(ringR, 0);
        panLpL = panLpR = xfL = xfR = 0;
        bL1 = bL2 = bR1 = bR2 = 0;
        lim = 1f;
        room.clear();
    }

    /** A small, soft room (a light Freeverb-style reverb). */
    private static final class Room {
        private static final int[] COMBS = {1116, 1188, 1277, 1356}, PASSES = {556, 441};
        private float[][] cl, cr, al, ar;
        private int[] ci, ai;
        private final float[] storeL = new float[4], storeR = new float[4];
        float l, r;

        void setup(int rate) {
            float k = rate / 44100f;
            cl = new float[4][];
            cr = new float[4][];
            for (int i = 0; i < 4; i++) {
                cl[i] = new float[Math.max(1, Math.round(COMBS[i] * k))];
                cr[i] = new float[Math.max(1, Math.round((COMBS[i] + 23) * k))];
            }
            al = new float[2][];
            ar = new float[2][];
            for (int i = 0; i < 2; i++) {
                al[i] = new float[Math.max(1, Math.round(PASSES[i] * k))];
                ar[i] = new float[Math.max(1, Math.round((PASSES[i] + 23) * k))];
            }
            ci = new int[8];
            ai = new int[4];
        }

        void clear() {
            if (cl == null) return;
            for (float[] b : cl) java.util.Arrays.fill(b, 0);
            for (float[] b : cr) java.util.Arrays.fill(b, 0);
            for (float[] b : al) java.util.Arrays.fill(b, 0);
            for (float[] b : ar) java.util.Arrays.fill(b, 0);
            java.util.Arrays.fill(storeL, 0);
            java.util.Arrays.fill(storeR, 0);
            l = r = 0;
        }

        void process(float in) {
            float x = in * 0.3f, sl = 0, sr = 0;
            for (int i = 0; i < 4; i++) {
                sl += comb(cl[i], i, storeL, x);
                sr += comb(cr[i], i + 4, storeR, x);
            }
            for (int i = 0; i < 2; i++) {
                sl = pass(al[i], i, sl);
                sr = pass(ar[i], i + 2, sr);
            }
            l = sl;
            r = sr;
        }

        private float comb(float[] buf, int k, float[] store, float x) {
            int idx = ci[k];
            float y = buf[idx];
            int s = k & 3;
            store[s] = y * 0.7f + store[s] * 0.3f; // damping
            buf[idx] = x + store[s] * 0.8f;          // room size
            ci[k] = (idx + 1) % buf.length;
            return y;
        }

        private float pass(float[] buf, int k, float x) {
            int idx = ai[k];
            float b = buf[idx];
            buf[idx] = x + b * 0.5f;
            ai[k] = (idx + 1) % buf.length;
            return b - x;
        }
    }
}
