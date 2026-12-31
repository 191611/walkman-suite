package com.walkman.transfer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Foreground Service hosting TransferHttpServer so big FLAC/DSD album transfers
 * stay at full Wi-Fi speed even when the Walkman screen turns off.
 */
public class TransferService extends Service {

    private static final String CHANNEL_ID = "walkman_transfer_svc";
    private static final int NOTIF_ID = 3099;

    public interface UiCallback {
        void onStateChanged(boolean running, int files, long bytes, List<String> logs);
    }

    private static TransferService instance;
    private static UiCallback uiCallback;

    private TransferHttpServer server;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private final AtomicInteger activeRequests = new AtomicInteger(0);
    private final Handler powerHandler = new Handler(Looper.getMainLooper());
    private static final long LOCK_RELEASE_DELAY_MS = 30L * 1000L; // Release CPU/Wi-Fi locks 30s after last transfer
    private static final long IDLE_STOP_MS = 15L * 60L * 1000L;    // Auto-stop server after 15 min idle
    private final Runnable releaseLocksTask = () -> {
        if (activeRequests.get() <= 0) releaseLocks();
    };
    private final Runnable idleStopTask = () -> {
        if (activeRequests.get() <= 0) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    };
    private final List<String> logs = new ArrayList<>();
    private int uploadedCount = 0;
    private long uploadedBytes = 0L;

    public static void setUiCallback(UiCallback cb) {
        uiCallback = cb;
        if (cb != null) {
            if (instance != null && instance.server != null && instance.server.isRunning()) {
                cb.onStateChanged(true, instance.uploadedCount, instance.uploadedBytes, new ArrayList<>(instance.logs));
            } else {
                cb.onStateChanged(false, 0, 0, new ArrayList<>());
            }
        }
    }

    public static boolean isRunningNow() {
        return instance != null && instance.server != null && instance.server.isRunning();
    }

    public static void startServer(Context ctx) {
        Intent i = new Intent(ctx, TransferService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stopServer(Context ctx) {
        ctx.stopService(new Intent(ctx, TransferService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        server = new TransferHttpServer(this, new TransferHttpServer.EventListener() {
            @Override
            public void onLog(String msg) {
                synchronized (logs) {
                    logs.add(0, msg);
                    while (logs.size() > 30) logs.remove(logs.size() - 1);
                }
                notifyUi();
            }

            @Override
            public void onStatsChanged(int count, long bytes) {
                uploadedCount = count;
                uploadedBytes = bytes;
                notifyUi();
            }

            @Override
            public void onClientActivity(boolean active) {
                if (active) {
                    activeRequests.incrementAndGet();
                    powerHandler.removeCallbacks(releaseLocksTask);
                    powerHandler.removeCallbacks(idleStopTask);
                    acquireLocks();
                } else {
                    int rem = Math.max(0, activeRequests.decrementAndGet());
                    if (rem == 0) {
                        powerHandler.removeCallbacks(releaseLocksTask);
                        powerHandler.postDelayed(releaseLocksTask, LOCK_RELEASE_DELAY_MS);
                        powerHandler.removeCallbacks(idleStopTask);
                        powerHandler.postDelayed(idleStopTask, IDLE_STOP_MS);
                    }
                }
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureChannel();
        Notification notif = buildNotification("Wi-Fi 传歌服务运行中", "局域网端口 " + TransferHttpServer.PORT);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, notif);
        }

        // Do NOT hold WakeLock/WifiLock while idle! Locks are acquired dynamically only during active transfers.
        server.start();
        powerHandler.removeCallbacks(idleStopTask);
        powerHandler.postDelayed(idleStopTask, IDLE_STOP_MS);
        notifyUi();
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (activeRequests.get() <= 0) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        powerHandler.removeCallbacks(releaseLocksTask);
        powerHandler.removeCallbacks(idleStopTask);
        if (server != null) server.stop();
        releaseLocks();
        instance = null;
        if (uiCallback != null) uiCallback.onStateChanged(false, uploadedCount, uploadedBytes, new ArrayList<>(logs));
        super.onDestroy();
    }

    private void notifyUi() {
        UiCallback cb = uiCallback;
        if (cb != null) {
            List<String> snap;
            synchronized (logs) { snap = new ArrayList<>(logs); }
            cb.onStateChanged(server != null && server.isRunning(), uploadedCount, uploadedBytes, snap);
        }
    }

    private synchronized void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WalkmanTransfer::Wake");
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();

            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "WalkmanTransfer::Wifi");
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Throwable ignored) {}
    }

    private synchronized void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Walkman 无线传歌", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String title, String sub) {
        Intent launch = new Intent(this, MainActivity.class);
        launch.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        return b.setContentTitle(title).setContentText(sub)
                .setSmallIcon(R.mipmap.ic_launcher).setContentIntent(pi).setOngoing(true).build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
