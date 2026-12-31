package com.walkman.roonbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Foreground Service keeping SlimProto (Sony Offload Audio) and Roon Extension API alive,
 * with full Android MediaStyle notification (cover art + controls + seek) and bidirectional AudioFocus.
 */
public class BridgeService extends Service {

    public static final String ACTION_START = "com.walkman.roonbridge.START";
    public static final String ACTION_STOP = "com.walkman.roonbridge.STOP";
    public static final String ACTION_UPDATE_FIXED_VOL = "com.walkman.roonbridge.FIXED_VOL";
    public static final String ACTION_PLAY_PAUSE = "com.walkman.roonbridge.PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.walkman.roonbridge.NEXT";
    public static final String ACTION_PREV = "com.walkman.roonbridge.PREV";
    public static final String ACTION_SEEK = "com.walkman.roonbridge.SEEK";

    public static final String EXTRA_NAME = "player_name";
    public static final String EXTRA_SERVER_IP = "server_ip";
    public static final String EXTRA_FIXED_VOL = "fixed_vol";
    public static final String EXTRA_ENABLE_ROON = "enable_roon";
    public static final String EXTRA_ENABLE_DLNA = "enable_dlna";
    public static final String EXTRA_SEEK_SECONDS = "seek_seconds";

    private static final String CHANNEL_ID = "walkman_roon_media";
    private static final int NOTIF_ID = 1001;

    public static class AudioState {
        public boolean running;
        public boolean connected;
        public boolean playing;
        public String activeSource; // "ROON" or "DLNA"
        public String statusText;
        public int sampleRate;
        public int bitDepth;
        public boolean offloaded;
        public boolean isDsd;
        public RoonExtensionClient.NowPlaying nowPlaying;
        public List<String> logs;
    }

    public interface UiListener {
        void onStateUpdate(AudioState state);
    }

    private static volatile UiListener uiListener;
    private static volatile boolean isRunning = false;
    private static volatile boolean isConnected = false;
    private static volatile boolean isPlaying = false;
    private static volatile String activeSource = "ROON";
    private static volatile String currentStatus = "待机中";
    private static volatile int currentSampleRate = 0;
    private static volatile int currentBitDepth = 0;
    private static volatile boolean currentOffloaded = false;
    private static volatile boolean currentIsDsd = false;
    private static volatile RoonExtensionClient.NowPlaying currentNowPlaying = new RoonExtensionClient.NowPlaying();
    private static final List<String> logHistory = new ArrayList<>();
    private static final SimpleDateFormat TIME_FMT = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private SlimProtoClient client;
    private RoonExtensionClient extClient;
    private DlnaRendererServer dlnaServer;
    private MediaSession mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private boolean hasAudioFocus = false;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;
    private final Handler powerHandler = new Handler(Looper.getMainLooper());
    private static final long IDLE_STOP_MS = 15L * 60L * 1000L; // 15 min idle auto-stop
    private static final long DISCOVERY_MCAST_MS = 12L * 1000L; // 12s multicast discovery burst
    private final Runnable releaseMcastTask = this::releaseMulticastLock;
    private final Runnable idleStopTask = () -> {
        if (isRunning && !isPlaying) {
            appendLog("空闲超过 15 分钟，自动停止后台服务以省电");
            stopBridge();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    };

    private static volatile SlimProtoClient activeClientRef;
    private static volatile DlnaRendererServer activeDlnaRef;

    private final AudioManager.OnAudioFocusChangeListener focusChangeListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS
                || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            hasAudioFocus = false;
            if (isPlaying) {
                appendLog("检测到其他应用开始播放，自动暂停当前输出");
                if ("DLNA".equals(activeSource) && dlnaServer != null) {
                    dlnaServer.stopPlayback();
                } else {
                    pauseRoonFromFocusLoss();
                }
            }
        }
    };

    public static long getCurrentElapsedMs() {
        if ("DLNA".equals(activeSource)) {
            DlnaRendererServer d = activeDlnaRef;
            return (d != null) ? (d.getCurrentPositionSec() * 1000L) : 0L;
        }
        SlimProtoClient c = activeClientRef;
        return (c != null) ? c.getElapsedMs() : 0L;
    }

    public static void setUiListener(UiListener listener) {
        uiListener = listener;
        notifyUi();
    }

    public static boolean isBridgeRunning() {
        return isRunning;
    }

    private static void appendLog(String msg) {
        synchronized (logHistory) {
            logHistory.add("[" + TIME_FMT.format(new Date()) + "] " + msg);
            if (logHistory.size() > 150) {
                logHistory.remove(0);
            }
        }
        notifyUi();
    }

    private static void notifyUi() {
        UiListener l = uiListener;
        if (l != null) {
            AudioState st = new AudioState();
            st.running = isRunning;
            st.connected = isConnected;
            st.playing = isPlaying;
            st.activeSource = activeSource;
            st.statusText = currentStatus;
            st.sampleRate = currentSampleRate;
            st.bitDepth = currentBitDepth;
            st.offloaded = currentOffloaded;
            st.isDsd = currentIsDsd;
            st.nowPlaying = currentNowPlaying;
            synchronized (logHistory) {
                st.logs = new ArrayList<>(logHistory);
            }
            l.onStateUpdate(st);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopBridge();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_UPDATE_FIXED_VOL.equals(action)) {
            boolean fixed = intent.getBooleanExtra(EXTRA_FIXED_VOL, true);
            if (client != null) client.setFixedVolume(fixed);
            if (dlnaServer != null) dlnaServer.setFixedVolume(fixed);
            return START_NOT_STICKY;
        }
        if (ACTION_PLAY_PAUSE.equals(action)) {
            if (!isPlaying) requestAudioFocus();
            if ("DLNA".equals(activeSource) && dlnaServer != null) {
                dlnaServer.togglePlayPause();
            } else {
                doTransportControl("playpause", SlimProtoClient.IR_PLAY_PAUSE);
            }
            return START_NOT_STICKY;
        }
        if (ACTION_NEXT.equals(action)) {
            doTransportControl("next", SlimProtoClient.IR_NEXT);
            return START_NOT_STICKY;
        }
        if (ACTION_PREV.equals(action)) {
            doTransportControl("previous", SlimProtoClient.IR_PREV);
            return START_NOT_STICKY;
        }
        if (ACTION_SEEK.equals(action)) {
            int sec = intent.getIntExtra(EXTRA_SEEK_SECONDS, 0);
            if ("DLNA".equals(activeSource) && dlnaServer != null) {
                dlnaServer.seekToSeconds(sec);
            } else if (extClient != null && extClient.isAuthorizedAndReady()) {
                extClient.sendSeek(sec);
            }
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            String name = intent.getStringExtra(EXTRA_NAME);
            String ip = intent.getStringExtra(EXTRA_SERVER_IP);
            boolean fixed = intent.getBooleanExtra(EXTRA_FIXED_VOL, true);
            boolean enableRoon = intent.getBooleanExtra(EXTRA_ENABLE_ROON, true);
            boolean enableDlna = intent.getBooleanExtra(EXTRA_ENABLE_DLNA, true);
            startBridge(name, ip, fixed, enableRoon, enableDlna);
        }
        return START_NOT_STICKY;
    }

    private void requestAudioFocus() {
        if (audioManager != null && audioFocusRequest != null) {
            int res = audioManager.requestAudioFocus(audioFocusRequest);
            hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        }
    }

    private void abandonAudioFocus() {
        if (audioManager != null && audioFocusRequest != null && hasAudioFocus) {
            audioManager.abandonAudioFocusRequest(audioFocusRequest);
            hasAudioFocus = false;
        }
    }

    private void pauseRoonFromFocusLoss() {
        if (extClient != null && extClient.isAuthorizedAndReady()) {
            extClient.sendControl("pause");
        } else if (client != null) {
            client.sendIrCode(SlimProtoClient.IR_PLAY_PAUSE);
        }
    }

    private void doTransportControl(String roonCtrl, int fallbackIr) {
        if (extClient != null && extClient.isAuthorizedAndReady()) {
            extClient.sendControl(roonCtrl);
        } else if (client != null) {
            client.sendIrCode(fallbackIr);
        }
    }

    private void startBridge(String name, String serverIp, boolean fixedVolume,
                             boolean enableRoon, boolean enableDlna) {
        stopBridge();
        isRunning = true;
        isConnected = enableDlna;
        isPlaying = false;
        activeSource = enableRoon ? "ROON" : "DLNA";
        currentSampleRate = 0;
        currentBitDepth = 0;
        currentNowPlaying = new RoonExtensionClient.NowPlaying();
        currentStatus = enableRoon ? "正在搜索 Roon Server..." : "DLNA 接收已就绪";

        setupMediaSession();
        Notification notif = buildMediaNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, notif);
        }

        // Only hold multicast briefly during discovery; CPU & High-Perf Wi-Fi locks are acquired ONLY while playing!
        acquireDiscoveryMulticastBriefly();
        scheduleIdleStop();

        byte[] mac = getOrCreatePersistentMac();
        String macHex = formatMacHex(mac);
        appendLog("启动网播服务 (" + name + ", Roon=" + enableRoon + ", DLNA=" + enableDlna + ")");

        if (enableRoon) {
            client = new SlimProtoClient(mac, name, serverIp, fixedVolume, new SlimProtoClient.Callback() {
                @Override
                public void onLog(String msg) {
                    appendLog(msg);
                }

                @Override
                public void onStatusChanged(String status) {
                    if ("DLNA".equals(activeSource) && dlnaServer != null && dlnaServer.isPlaying()) return;
                    currentStatus = status;
                    if (status.contains("已连接") || status.contains("源码直通") || status.contains("混音") || status.contains("播放")) {
                        isConnected = true;
                    } else if (status.contains("等待重连") || status.contains("搜索") || status.contains("已停止")) {
                        isConnected = enableDlna;
                        isPlaying = false;
                    }
                    if (status.contains("空闲") || status.contains("已暂停") || status.contains("已停止")) {
                        isPlaying = false;
                        updatePowerState(false);
                        updateMediaSessionState(PlaybackState.STATE_PAUSED);
                        if (status.contains("空闲") || status.contains("已停止")) {
                            abandonAudioFocus();
                        }
                    } else if (status.contains("正在播放")) {
                        if (dlnaServer != null && dlnaServer.isPlaying()) dlnaServer.stopPlayback();
                        activeSource = "ROON";
                        isPlaying = true;
                        updatePowerState(true);
                        requestAudioFocus();
                        updateMediaSessionState(PlaybackState.STATE_PLAYING);
                    }
                    refreshNotification();
                    notifyUi();
                }

                @Override
                public void onFormatChanged(int sampleRate, int bitDepth, boolean offloaded, boolean isDsd) {
                    if (dlnaServer != null && dlnaServer.isPlaying()) dlnaServer.stopPlayback();
                    activeSource = "ROON";
                    isConnected = true;
                    isPlaying = true;
                    currentSampleRate = sampleRate;
                    currentBitDepth = bitDepth;
                    currentOffloaded = offloaded;
                    currentIsDsd = isDsd;
                    currentStatus = isDsd ? "正在播放 · DSD"
                            : (offloaded ? "正在播放 · Bit-Perfect 源码直通" : "正在播放 · 系统混音");
                    requestAudioFocus();
                    updateMediaSessionState(PlaybackState.STATE_PLAYING);
                    refreshNotification();
                    notifyUi();
                }
            });
            client.start();
            activeClientRef = client;

            extClient = new RoonExtensionClient(this, serverIp, name, new RoonExtensionClient.Callback() {
                @Override
                public void onExtLog(String msg) {
                    appendLog("[扩展] " + msg);
                }

                @Override
                public void onNowPlayingUpdate(RoonExtensionClient.NowPlaying np) {
                    if ("DLNA".equals(activeSource) && dlnaServer != null && dlnaServer.isPlaying()) return;
                    currentNowPlaying = np;
                    updateMediaSessionMetadata(np);
                    updateMediaSessionState(isPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);
                    refreshNotification();
                    notifyUi();
                }
            });
            extClient.start();
        }

        if (enableDlna) {
            dlnaServer = new DlnaRendererServer(name, macHex, fixedVolume, new DlnaRendererServer.Callback() {
                @Override
                public void onDlnaLog(String msg) {
                    appendLog("[DLNA] " + msg);
                }

                @Override
                public void onDlnaWillPlay() {
                    if ("ROON".equals(activeSource) && isPlaying) {
                        pauseRoonFromFocusLoss();
                    }
                    activeSource = "DLNA";
                    requestAudioFocus();
                }

                @Override
                public void onDlnaStateChanged(boolean playing, String title, String artist, String album,
                                               android.graphics.Bitmap cover, int durationSec, int positionSec) {
                    if (!"DLNA".equals(activeSource) && !playing) return;
                    activeSource = "DLNA";
                    isConnected = true;
                    isPlaying = playing;
                    updatePowerState(playing);

                    RoonExtensionClient.NowPlaying np = new RoonExtensionClient.NowPlaying();
                    np.authorized = true;
                    np.state = playing ? "playing" : "paused";
                    np.title = (title != null && !title.isEmpty()) ? title : "DLNA 音频流";
                    np.artist = (artist != null) ? artist : "";
                    np.album = (album != null) ? album : "";
                    np.coverBitmap = cover;
                    np.lengthSec = durationSec;
                    np.seekSec = positionSec;
                    currentNowPlaying = np;

                    updateMediaSessionMetadata(np);
                    updateMediaSessionState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);
                    refreshNotification();
                    notifyUi();
                }

                @Override
                public void onDlnaFormatChanged(int sampleRate, int bitDepth, boolean offloaded) {
                    activeSource = "DLNA";
                    isConnected = true;
                    isPlaying = true;
                    updatePowerState(true);
                    currentSampleRate = sampleRate;
                    currentBitDepth = bitDepth;
                    currentOffloaded = offloaded;
                    currentIsDsd = false;
                    currentStatus = offloaded ? "DLNA · Bit-Perfect 源码直通" : "DLNA · 系统混音";
                    updateMediaSessionState(PlaybackState.STATE_PLAYING);
                    refreshNotification();
                    notifyUi();
                }
            });
            dlnaServer.start();
            activeDlnaRef = dlnaServer;
        }

        notifyUi();
    }

    private String formatMacHex(byte[] mac) {
        StringBuilder sb = new StringBuilder();
        for (byte b : mac) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return sb.toString();
    }

    private void setupMediaSession() {
        releaseMediaSession();
        mediaSession = new MediaSession(this, "WalkmanRoonBridge");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                requestAudioFocus();
                doTransportControl("play", SlimProtoClient.IR_PLAY_PAUSE);
            }

            @Override
            public void onPause() {
                doTransportControl("pause", SlimProtoClient.IR_PLAY_PAUSE);
            }

            @Override
            public void onSkipToNext() {
                doTransportControl("next", SlimProtoClient.IR_NEXT);
            }

            @Override
            public void onSkipToPrevious() {
                doTransportControl("previous", SlimProtoClient.IR_PREV);
            }

            @Override
            public void onSeekTo(long pos) {
                if (extClient != null && extClient.isAuthorizedAndReady()) {
                    extClient.sendSeek((int) (pos / 1000L));
                }
            }
        });
        updateMediaSessionState(PlaybackState.STATE_PAUSED);
        mediaSession.setActive(true);
    }

    private String lastMetaSignature = "";

    private void updateMediaSessionMetadata(RoonExtensionClient.NowPlaying np) {
        if (mediaSession == null || np == null) return;
        String sig = (np.title != null ? np.title : "") + "|" + (np.artist != null ? np.artist : "")
                + "|" + (np.imageKey != null ? np.imageKey : "") + "|" + (np.coverBitmap != null ? "1" : "0")
                + "|" + np.lengthSec;
        if (sig.equals(lastMetaSignature)) return;
        lastMetaSignature = sig;
        try {
            MediaMetadata.Builder b = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE,
                            (np.title != null && !np.title.isEmpty()) ? np.title : "Walkman Roon Bridge")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,
                            (np.artist != null && !np.artist.isEmpty()) ? np.artist : currentStatus)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, np.album != null ? np.album : "")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, np.lengthSec * 1000L);
            if (np.coverBitmap != null) {
                b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, np.coverBitmap);
            }
            mediaSession.setMetadata(b.build());
        } catch (Throwable ignored) {
        }
    }

    private void updateMediaSessionState(int state) {
        if (mediaSession == null) return;
        long posMs = (currentNowPlaying != null && currentNowPlaying.lengthSec > 0)
                ? (currentNowPlaying.seekSec * 1000L)
                : getCurrentElapsedMs();
        float speed = (state == PlaybackState.STATE_PLAYING) ? 1.0f : 0.0f;
        PlaybackState ps = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SEEK_TO)
                .setState(state, posMs, speed)
                .build();
        mediaSession.setPlaybackState(ps);
    }

    private void releaseMediaSession() {
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Throwable ignored) {
            }
            mediaSession = null;
        }
    }

    private void stopBridge() {
        activeClientRef = null;
        activeDlnaRef = null;
        if (dlnaServer != null) {
            dlnaServer.stop();
            dlnaServer = null;
        }
        if (extClient != null) {
            extClient.stop();
            extClient = null;
        }
        if (client != null) {
            client.stop();
            client = null;
        }
        abandonAudioFocus();
        releaseMediaSession();
        releaseLocks();
        isRunning = false;
        isConnected = false;
        isPlaying = false;
        currentSampleRate = 0;
        currentBitDepth = 0;
        currentNowPlaying = new RoonExtensionClient.NowPlaying();
        currentStatus = "待机中";
        notifyUi();
    }

    private void updatePowerState(boolean playingNow) {
        if (playingNow) {
            powerHandler.removeCallbacks(idleStopTask);
            acquirePlaybackLocks();
        } else {
            releasePlaybackLocks();
            scheduleIdleStop();
        }
    }

    private void scheduleIdleStop() {
        powerHandler.removeCallbacks(idleStopTask);
        if (isRunning && !isPlaying) {
            powerHandler.postDelayed(idleStopTask, IDLE_STOP_MS);
        }
    }

    private synchronized void acquireDiscoveryMulticastBriefly() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && multicastLock == null) {
                multicastLock = wm.createMulticastLock("WalkmanRoonBridge::SSDP");
                multicastLock.setReferenceCounted(false);
            }
            if (multicastLock != null && !multicastLock.isHeld()) {
                multicastLock.acquire();
            }
            powerHandler.removeCallbacks(releaseMcastTask);
            powerHandler.postDelayed(releaseMcastTask, DISCOVERY_MCAST_MS);
        } catch (Throwable ignored) {
        }
    }

    private synchronized void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Throwable ignored) {
        }
        multicastLock = null;
    }

    private synchronized void acquirePlaybackLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WalkmanRoonBridge::Audio");
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable ignored) {
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "WalkmanRoonBridge::Wifi");
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Throwable ignored) {
        }
    }

    private synchronized void releasePlaybackLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {
        }
        wakeLock = null;
        wifiLock = null;
    }

    private synchronized void releaseLocks() {
        powerHandler.removeCallbacks(idleStopTask);
        powerHandler.removeCallbacks(releaseMcastTask);
        releasePlaybackLocks();
        releaseMulticastLock();
    }

    private byte[] getOrCreatePersistentMac() {
        SharedPreferences prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE);
        String saved = prefs.getString("mac_hex", null);
        if (saved != null && saved.length() == 12) {
            byte[] mac = new byte[6];
            for (int i = 0; i < 6; i++) {
                mac[i] = (byte) Integer.parseInt(saved.substring(i * 2, i * 2 + 2), 16);
            }
            return mac;
        }
        byte[] mac = new byte[6];
        new Random().nextBytes(mac);
        mac[0] = (byte) ((mac[0] & 0xFE) | 0x02);
        StringBuilder sb = new StringBuilder();
        for (byte b : mac) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        prefs.edit().putString("mac_hex", sb.toString()).apply();
        return mac;
    }

    private String formatMac(byte[] mac) {
        return String.format(Locale.US, "%02x:%02x:%02x:%02x:%02x:%02x",
                mac[0] & 0xFF, mac[1] & 0xFF, mac[2] & 0xFF, mac[3] & 0xFF, mac[4] & 0xFF, mac[5] & 0xFF);
    }

    private void createNotificationChannel() {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Walkman Roon 播放控制", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(ch);
    }

    private PendingIntent serviceActionIntent(String action, int reqCode) {
        Intent i = new Intent(this, BridgeService.class);
        i.setAction(action);
        return PendingIntent.getService(this, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildMediaNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        RoonExtensionClient.NowPlaying np = currentNowPlaying;
        String title = (np != null && np.title != null && !np.title.isEmpty())
                ? np.title : "Walkman Roon Bridge";
        String sub;
        if (np != null && np.artist != null && !np.artist.isEmpty()) {
            sub = np.artist;
        } else if (isPlaying && currentSampleRate > 0) {
            String rateKhz = (currentSampleRate % 1000 == 0)
                    ? (currentSampleRate / 1000) + " kHz"
                    : String.format(Locale.US, "%.1f kHz", currentSampleRate / 1000.0);
            sub = (currentOffloaded ? "Bit-Perfect 源码直通 · " : "系统混音 · ") + rateKhz + " / " + currentBitDepth + "-bit";
        } else {
            sub = currentStatus;
        }

        Notification.Action prevAction = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_previous),
                "上一曲", serviceActionIntent(ACTION_PREV, 1)).build();
        Notification.Action playPauseAction = new Notification.Action.Builder(
                Icon.createWithResource(this, isPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play),
                isPlaying ? "暂停" : "播放", serviceActionIntent(ACTION_PLAY_PAUSE, 2)).build();
        Notification.Action nextAction = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_next),
                "下一曲", serviceActionIntent(ACTION_NEXT, 3)).build();

        Notification.Builder nb = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(sub)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(contentPi)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(isPlaying)
                .addAction(prevAction)
                .addAction(playPauseAction)
                .addAction(nextAction);

        if (np != null && np.coverBitmap != null) {
            nb.setLargeIcon(np.coverBitmap);
        }

        if (mediaSession != null) {
            nb.setStyle(new Notification.MediaStyle()
                    .setMediaSession(mediaSession.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2));
        }

        return nb.build();
    }

    private void refreshNotification() {
        if (!isRunning) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildMediaNotification());
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!isPlaying) {
            stopBridge();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        stopBridge();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
