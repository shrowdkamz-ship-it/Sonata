package io.github.shrowdkamzshipit.sonata;

import android.content.SharedPreferences;
import android.nfc.cardemulation.HostApduService;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The "answering" side of tapping phones together.
 *
 * When another Sonata phone touches this one, it asks (over NFC) "who are you?". This service answers with
 * our friend card, and the other phone sends its own card back, which we hand to the app (or keep until the
 * app opens). That way both phones learn about each other from one touch.
 */
public class SonataHce extends HostApduService {
    /** The Sonata "address" for NFC: F0 + "SONATA" + 01. */
    static final byte[] AID = {(byte) 0xF0, 0x53, 0x4F, 0x4E, 0x41, 0x54, 0x41, 0x01};
    static final byte[] OK = {(byte) 0x90, 0x00};
    static final byte[] NO = {0x6A, (byte) 0x82};
    /** Called with the other phone's card when the app is open. */
    static volatile java.util.function.Consumer<String> onTap;

    @Override
    public byte[] processCommandApdu(byte[] apdu, Bundle extras) {
        try {
            if (apdu.length >= 5 && apdu[0] == 0x00 && apdu[1] == (byte) 0xA4) {
                // "select Sonata": answer with our card
                int len = apdu[4] & 0xFF;
                byte[] aid = Arrays.copyOfRange(apdu, 5, 5 + len);
                if (!Arrays.equals(aid, AID)) return NO;
                return withOk(card(this).getBytes(StandardCharsets.UTF_8));
            }
            if (apdu.length >= 5 && apdu[0] == (byte) 0x80 && apdu[1] == 0x10) {
                // the other phone's card
                int len = apdu[4] & 0xFF;
                String theirs = new String(apdu, 5, Math.min(len, apdu.length - 5), StandardCharsets.UTF_8);
                JSONObject p = new JSONObject(theirs);
                java.util.function.Consumer<String> cb = onTap;
                if (cb != null) cb.accept(p.toString());
                else {
                    SharedPreferences sp = getSharedPreferences("sonata", MODE_PRIVATE);
                    JSONArray a = new JSONArray(sp.getString("taps", "[]"));
                    a.put(p);
                    sp.edit().putString("taps", a.toString()).apply();
                }
                return OK;
            }
        } catch (Exception ignored) {
        }
        return NO;
    }

    @Override
    public void onDeactivated(int reason) {
    }

    /** Our short friend card: {"i": code, "n": name, "c": colour, "h": Wi-Fi address, "port": server port}. */
    static String card(android.content.Context c) {
        return c.getSharedPreferences("sonata", MODE_PRIVATE).getString("card", "{}");
    }

    static byte[] withOk(byte[] b) {
        byte[] out = Arrays.copyOf(b, b.length + 2);
        out[b.length] = (byte) 0x90;
        out[b.length + 1] = 0x00;
        return out;
    }
}
