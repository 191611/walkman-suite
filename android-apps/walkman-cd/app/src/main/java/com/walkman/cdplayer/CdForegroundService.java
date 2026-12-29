package com.walkman.cdplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Lightweight Foreground Service (mediaPlayback) that keeps CD playback and ripping
 * at foreground priority when the screen turns off or the app moves to the background,
 * preventing Android 16 CPU throttling / audio stutters.
 */
public class CdForegroundService extends Service {

    private static final String CHANNEL_ID = "walkman_cd_playback";
    private static final int NOTIF_ID = 2026;
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_SUB = "sub";

    public static void startOrUpdate(Context ctx, String title, String sub) {
        try {
            Intent intent = new Intent(ctx, CdForegroundService.class);
            intent.putExtra(EXTRA_TITLE, title != null ? title : "Walkman CD");
            intent.putExtra(EXTRA_SUB, sub != null ? sub : "44.1 kHz / 16-bit · 源码直通");
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, CdForegroundService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String title = (intent != null && intent.hasExtra(EXTRA_TITLE))
                ? intent.getStringExtra(EXTRA_TITLE) : "Walkman CD";
        String sub = (intent != null && intent.hasExtra(EXTRA_SUB))
                ? intent.getStringExtra(EXTRA_SUB) : "44.1 kHz / 16-bit · 源码直通";

        ensureChannel();
        Notification notif = buildNotification(title, sub);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, notif);
        }
        return START_NOT_STICKY;
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Walkman CD 播放与抓轨", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String title, String sub) {
        Intent launch = new Intent(this, MainActivity.class);
        launch.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle(title)
                .setContentText(sub)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
