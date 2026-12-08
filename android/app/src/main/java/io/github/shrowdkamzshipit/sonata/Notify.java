package io.github.shrowdkamzshipit.sonata;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONObject;

/**
 * "Kenzo wants to send you a song", "…invited you to a Jam", "You tapped phones with…":
 * a notification when Sonata isn't on screen, so the other phone knows something is waiting.
 * Tapping it opens Sonata, which then shows the request.
 */
final class Notify {
    private static final String CH = "connect";

    static void show(Context c, String json) {
        try {
            JSONObject o = new JSONObject(json);
            String t = o.optString("t");
            JSONObject p = o.optJSONObject("p");
            String who = p == null ? "A friend" : clip(p.optString("n", "A friend"), 24);
            String title, text;
            int id;
            switch (t) {
                case "offer": {
                    JSONObject s = p == null ? null : p.optJSONObject("song");
                    org.json.JSONArray all = p == null ? null : p.optJSONArray("songs");
                    int n = all == null ? 1 : Math.max(1, all.length());
                    String song = s == null ? "a song" : clip(s.optString("t", s.optString("n", "a song")), 60);
                    title = n > 1 ? who + " wants to send you " + n + " songs" : who + " wants to send you a song";
                    text = (n > 1 ? "“" + song + "” and " + (n - 1) + " more" : "“" + song + "”") + " · Tap to open Sonata and accept";
                    id = 7101;
                    break;
                }
                case "friendreq":
                    title = who + " wants to add you as a friend";
                    text = "Tap to open Sonata";
                    id = 7102;
                    break;
                case "jaminvite":
                    title = who + " invited you to a Jam";
                    text = "Tap to open Sonata and join";
                    id = 7103;
                    break;
                case "tap":
                    title = "You tapped phones with " + who;
                    text = "Tap to open Sonata";
                    id = 7104;
                    break;
                default:
                    return;
            }
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
                NotificationChannel ch = new NotificationChannel(CH, "Friends and songs", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Songs friends send you, friend requests and Jam invites");
                nm.createNotificationChannel(ch);
            }
            Intent i = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(c, id, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH) : new Notification.Builder(c);
            b.setSmallIcon(R.drawable.ic_stat_sonata)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setCategory(Notification.CATEGORY_SOCIAL);
            if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH);
            nm.notify(id, b.build());
        } catch (Exception ignored) {
            // no notification permission, or anything else: the request still waits inside Sonata
        }
    }

    static void clear(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) for (int id = 7101; id <= 7104; id++) nm.cancel(id);
        } catch (Exception ignored) {
        }
    }

    private static String clip(String s, int n) {
        s = s == null ? "" : s.trim();
        return s.length() > n ? s.substring(0, n) + "…" : s;
    }
}
