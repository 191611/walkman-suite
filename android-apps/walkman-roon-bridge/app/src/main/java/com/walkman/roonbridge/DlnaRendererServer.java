package com.walkman.roonbridge;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java UPnP / DLNA Digital Media Renderer (DMR) with QQ Music QPlay:2 compatibility.
 * - SSDP discovery on 239.255.255.250:1900 (supports standard DLNA + QPlay:2)
 * - HTTP/SOAP control server on TCP 49152 (AVTransport, RenderingControl, ConnectionManager, QPlay)
 * - Parses DIDL-Lite metadata (Title, Artist, Album, HD Cover Art)
 * - Routes decoded audio directly into SonyOffloadPlayer (Bit-Perfect OFFLOAD)
 */
public class DlnaRendererServer {

    private static final String TAG = "DlnaRenderer";
    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final int HTTP_PORT = 49152;

    public interface Callback {
        void onDlnaLog(String msg);
        void onDlnaWillPlay(); // lets BridgeService pause Roon before DLNA takes over
        void onDlnaStateChanged(boolean playing, String title, String artist, String album,
                                Bitmap cover, int durationSec, int positionSec);
        void onDlnaFormatChanged(int sampleRate, int bitDepth, boolean offloaded);
    }

    private final String deviceName;
    private final String udn;
    private final Callback callback;
    private final SonyOffloadPlayer player;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread ssdpThread;
    private Thread httpThread;
    private MulticastSocket ssdpSocket;
    private ServerSocket httpServer;

    private volatile String currentUri = "";
    private volatile String currentMetadata = "";
    private volatile String nextUri = "";
    private volatile String nextMetadata = "";
    private volatile String transportState = "STOPPED"; // STOPPED, PLAYING, PAUSED_PLAYBACK, TRANSITIONING

    private volatile String trackTitle = "";
    private volatile String trackArtist = "";
    private volatile String trackAlbum = "";
    private volatile String trackArtUrl = "";
    private volatile Bitmap trackCover = null;
    private volatile int trackDurationSec = 0;
    private volatile long seekBaseMs = 0;
    private volatile int volumePercent = 100;

    private Thread playThread;
    private volatile AtomicBoolean currentPlayStop = new AtomicBoolean(true);

    public DlnaRendererServer(String deviceName, String macHex, boolean fixedVolume, Callback callback) {
        this.deviceName = (deviceName == null || deviceName.isEmpty()) ? "Walkman WM1AM3" : deviceName;
        this.udn = "uuid:4d696e69-444c-164e-9d41-" + (macHex != null && macHex.length() == 12 ? macHex : "aabbccddeeff");
        this.callback = callback;
        this.player = new SonyOffloadPlayer(new SonyOffloadPlayer.Listener() {
            @Override
            public void onAudioLog(String msg) {
                log(msg);
            }

            @Override
            public void onFormatChanged(int sampleRate, int bitDepth, boolean offloaded, boolean isDsd) {
                if (callback != null) callback.onDlnaFormatChanged(sampleRate, bitDepth, offloaded);
            }
        });
        this.player.setFixedVolume(fixedVolume);
    }

    public void setFixedVolume(boolean fixed) {
        player.setFixedVolume(fixed);
    }

    public void start() {
        if (running.getAndSet(true)) return;
        httpThread = new Thread(this::runHttpServer, "DlnaHttp");
        httpThread.start();
        ssdpThread = new Thread(this::runSsdpServer, "DlnaSsdp");
        ssdpThread.start();
    }

    public void stop() {
        running.set(false);
        stopPlaybackInternal();
        try { if (ssdpSocket != null) ssdpSocket.close(); } catch (Throwable ignored) {}
        try { if (httpServer != null) httpServer.close(); } catch (Throwable ignored) {}
        if (ssdpThread != null) ssdpThread.interrupt();
        if (httpThread != null) httpThread.interrupt();
    }

    public void stopPlayback() {
        stopPlaybackInternal();
        transportState = "STOPPED";
        notifyState();
    }

    public void togglePlayPause() {
        if ("PLAYING".equals(transportState)) {
            player.pause();
            transportState = "PAUSED_PLAYBACK";
            notifyState();
        } else if ("PAUSED_PLAYBACK".equals(transportState)) {
            player.resume();
            transportState = "PLAYING";
            notifyState();
        }
    }

    public void seekToSeconds(int sec) {
        if (currentUri.isEmpty()) return;
        startPlayback(currentUri, sec * 1000L);
    }

    public int getCurrentPositionSec() {
        if ("STOPPED".equals(transportState)) return 0;
        return (int) ((seekBaseMs + player.getElapsedMs()) / 1000L);
    }

    public boolean isPlaying() {
        return "PLAYING".equals(transportState);
    }

    // --- SSDP Discovery (Standard DLNA + QPlay:2) ---

    private void runSsdpServer() {
        try {
            ssdpSocket = new MulticastSocket(null);
            ssdpSocket.setReuseAddress(true);
            ssdpSocket.bind(new InetSocketAddress(SSDP_PORT));
            InetAddress group = InetAddress.getByName(SSDP_ADDR);
            ssdpSocket.joinGroup(group);
            ssdpSocket.setSoTimeout(5000);

            log("DLNA / QPlay 渲染器已启动 (" + getLocalIp() + ":" + HTTP_PORT + ")");
            sendSsdpAlive();

            byte[] buf = new byte[2048];
            long lastAlive = System.currentTimeMillis();
            while (running.get()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    ssdpSocket.receive(pkt);
                    String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.US_ASCII);
                    if (msg.startsWith("M-SEARCH")) {
                        handleMSearch(msg, pkt.getAddress(), pkt.getPort());
                    }
                } catch (java.net.SocketTimeoutException ignored) {
                }
                if (System.currentTimeMillis() - lastAlive > 25000) {
                    sendSsdpAlive();
                    lastAlive = System.currentTimeMillis();
                }
            }
        } catch (Throwable t) {
            if (running.get()) log("DLNA SSDP 异常: " + t.getMessage());
        }
    }

    private void sendSsdpAlive() {
        String ip = getLocalIp();
        if (ip.isEmpty()) return;
        String[] nts = {
                "upnp:rootdevice",
                udn,
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1",
                "urn:schemas-upnp-org:service:RenderingControl:1",
                "urn:schemas-upnp-org:service:ConnectionManager:1"
        };
        try {
            InetAddress group = InetAddress.getByName(SSDP_ADDR);
            for (String nt : nts) {
                String usn = nt.equals(udn) ? udn : (udn + "::" + nt);
                String notify = "NOTIFY * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "CACHE-CONTROL: max-age=1800\r\n" +
                        "LOCATION: http://" + ip + ":" + HTTP_PORT + "/description.xml\r\n" +
                        "NT: " + nt + "\r\n" +
                        "NTS: ssdp:alive\r\n" +
                        "SERVER: Linux/5.15 UPnP/1.0 WalkmanBridge/5.0\r\n" +
                        "USN: " + usn + "\r\n\r\n";
                byte[] b = notify.getBytes(StandardCharsets.US_ASCII);
                ssdpSocket.send(new DatagramPacket(b, b.length, group, SSDP_PORT));
            }
        } catch (Throwable ignored) {
        }
    }

    private void handleMSearch(String msg, InetAddress addr, int port) {
        String st = extractHeader(msg, "ST");
        if (st == null) return;
        String ip = getLocalIp();
        if (ip.isEmpty()) return;

        String[] targets;
        if ("ssdp:all".equalsIgnoreCase(st)) {
            targets = new String[]{
                    "upnp:rootdevice",
                    "urn:schemas-upnp-org:device:MediaRenderer:1",
                    "urn:schemas-upnp-org:service:AVTransport:1"
            };
        } else if (st.contains("MediaRenderer") || st.contains("AVTransport")
                || st.contains("RenderingControl") || st.contains("ConnectionManager")
                || st.equalsIgnoreCase("upnp:rootdevice")
                || st.equalsIgnoreCase(udn)) {
            targets = new String[]{st};
        } else {
            return;
        }

        try {
            for (String t : targets) {
                String usn = t.equals(udn) ? udn : (udn + "::" + t);
                String resp = "HTTP/1.1 200 OK\r\n" +
                        "CACHE-CONTROL: max-age=1800\r\n" +
                        "EXT:\r\n" +
                        "LOCATION: http://" + ip + ":" + HTTP_PORT + "/description.xml\r\n" +
                        "SERVER: Linux/5.15 UPnP/1.0 WalkmanBridge/5.0\r\n" +
                        "ST: " + t + "\r\n" +
                        "USN: " + usn + "\r\n\r\n";
                byte[] b = resp.getBytes(StandardCharsets.US_ASCII);
                ssdpSocket.send(new DatagramPacket(b, b.length, addr, port));
            }
        } catch (Throwable ignored) {
        }
    }

    // --- Built-in Lightweight HTTP / SOAP Server ---

    private void runHttpServer() {
        try {
            httpServer = new ServerSocket();
            httpServer.setReuseAddress(true);
            httpServer.bind(new InetSocketAddress(HTTP_PORT));
            while (running.get()) {
                Socket client = httpServer.accept();
                new Thread(() -> handleHttpClient(client), "DlnaHttpReq").start();
            }
        } catch (Throwable t) {
            if (running.get()) log("DLNA HTTP 服务异常: " + t.getMessage());
        }
    }

    private void handleHttpClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(5000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            ByteArrayOutputStream hdrOut = new ByteArrayOutputStream();
            int p3 = 0, p2 = 0, p1 = 0, b;
            while ((b = in.read()) != -1 && hdrOut.size() < 16384) {
                hdrOut.write(b);
                if (p3 == '\r' && p2 == '\n' && p1 == '\r' && b == '\n') break;
                p3 = p2; p2 = p1; p1 = b;
            }
            String headers = hdrOut.toString("UTF-8");
            String[] lines = headers.split("\r\n");
            if (lines.length == 0) return;
            String[] reqParts = lines[0].split(" ");
            if (reqParts.length < 2) return;
            String method = reqParts[0];
            String path = reqParts[1];

            int contentLen = 0;
            String clStr = extractHeader(headers, "Content-Length");
            if (clStr != null) {
                try { contentLen = Integer.parseInt(clStr.trim()); } catch (Throwable ignored) {}
            }
            String body = "";
            if (contentLen > 0 && contentLen < 512 * 1024) {
                byte[] bodyBytes = new byte[contentLen];
                int read = 0;
                while (read < contentLen) {
                    int n = in.read(bodyBytes, read, contentLen - read);
                    if (n < 0) break;
                    read += n;
                }
                body = new String(bodyBytes, 0, read, StandardCharsets.UTF_8);
            }

            OutputStream out = s.getOutputStream();
            if ("GET".equalsIgnoreCase(method)) {
                if (path.startsWith("/description.xml")) {
                    sendHttpXml(out, buildDescriptionXml());
                } else if (path.startsWith("/scpd_avt.xml")) {
                    sendHttpXml(out, SCPD_AVT);
                } else if (path.startsWith("/scpd_rc.xml")) {
                    sendHttpXml(out, SCPD_RC);
                } else if (path.startsWith("/scpd_cm.xml")) {
                    sendHttpXml(out, SCPD_CM);
                } else if (path.startsWith("/scpd_qplay.xml")) {
                    sendHttpXml(out, SCPD_QPLAY);
                } else {
                    sendHttp404(out);
                }
            } else if ("POST".equalsIgnoreCase(method)) {
                String soapAction = extractHeader(headers, "SOAPACTION");
                if (soapAction == null) soapAction = "";
                soapAction = soapAction.replace("\"", "");
                handleSoapAction(path, soapAction, body, out);
            } else if ("SUBSCRIBE".equalsIgnoreCase(method)) {
                String resp = "HTTP/1.1 200 OK\r\n" +
                        "SID: uuid:sub-walkman-1\r\n" +
                        "TIMEOUT: Second-1800\r\n" +
                        "Content-Length: 0\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } else {
                sendHttp404(out);
            }
        } catch (Throwable ignored) {
        }
    }

    private void handleSoapAction(String path, String soapAction, String body, OutputStream out) throws IOException {
        int hash = soapAction.indexOf('#');
        String action = (hash >= 0) ? soapAction.substring(hash + 1) : soapAction;

        if (path.contains("ctrl_avt")) {
            switch (action) {
                case "SetAVTransportURI": {
                    String uri = unescapeXml(extractXmlTag(body, "CurrentURI"));
                    String meta = unescapeXml(extractXmlTag(body, "CurrentURIMetaData"));
                    currentUri = (uri != null) ? uri.trim() : "";
                    currentMetadata = (meta != null) ? meta : "";
                    parseDidlMetadata(currentMetadata);
                    log("DLNA 收到曲目: " + (trackTitle.isEmpty() ? currentUri : trackTitle));
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", "SetAVTransportURI", "");
                    break;
                }
                case "SetNextAVTransportURI": {
                    String uri = unescapeXml(extractXmlTag(body, "NextURI"));
                    String meta = unescapeXml(extractXmlTag(body, "NextURIMetaData"));
                    nextUri = (uri != null) ? uri.trim() : "";
                    nextMetadata = (meta != null) ? meta : "";
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", "SetNextAVTransportURI", "");
                    break;
                }
                case "Play": {
                    if ("PAUSED_PLAYBACK".equals(transportState) && player.getCurrentSampleRate() > 0) {
                        player.resume();
                        transportState = "PLAYING";
                        notifyState();
                    } else if (!currentUri.isEmpty()) {
                        startPlayback(currentUri, 0);
                    }
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", "Play", "");
                    break;
                }
                case "Pause": {
                    player.pause();
                    transportState = "PAUSED_PLAYBACK";
                    notifyState();
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", "Pause", "");
                    break;
                }
                case "Stop": {
                    stopPlaybackInternal();
                    transportState = "STOPPED";
                    notifyState();
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", "Stop", "");
                    break;
                }
                case "Seek": {
                    String target = extractXmlTag(body, "Target");
                    int sec = parseHmsToSec(target);
                    if (!currentUri.isEmpty() && sec >= 0) {
                        startPlayback(currentUri, sec * 1000L);
                    }
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", "Seek", "");
                    break;
                }
                case "GetTransportInfo": {
                    String inner = "<CurrentTransportState>" + transportState + "</CurrentTransportState>" +
                            "<CurrentTransportStatus>OK</CurrentTransportStatus>" +
                            "<CurrentSpeed>1</CurrentSpeed>";
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", "GetTransportInfo", inner);
                    break;
                }
                case "GetPositionInfo": {
                    String dur = formatHms(trackDurationSec);
                    String rel = formatHms(getCurrentPositionSec());
                    String inner = "<Track>1</Track>" +
                            "<TrackDuration>" + dur + "</TrackDuration>" +
                            "<TrackMetaData>" + escapeXml(currentMetadata) + "</TrackMetaData>" +
                            "<TrackURI>" + escapeXml(currentUri) + "</TrackURI>" +
                            "<RelTime>" + rel + "</RelTime>" +
                            "<AbsTime>" + rel + "</AbsTime>" +
                            "<RelCount>2147483647</RelCount><AbsCount>2147483647</AbsCount>";
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", "GetPositionInfo", inner);
                    break;
                }
                case "GetMediaInfo": {
                    String dur = formatHms(trackDurationSec);
                    String inner = "<NrTracks>1</NrTracks>" +
                            "<MediaDuration>" + dur + "</MediaDuration>" +
                            "<CurrentURI>" + escapeXml(currentUri) + "</CurrentURI>" +
                            "<CurrentURIMetaData>" + escapeXml(currentMetadata) + "</CurrentURIMetaData>" +
                            "<NextURI>" + escapeXml(nextUri) + "</NextURI>" +
                            "<NextURIMetaData>" + escapeXml(nextMetadata) + "</NextURIMetaData>" +
                            "<PlayMedium>NETWORK</PlayMedium><RecordMedium>NOT_IMPLEMENTED</RecordMedium>" +
                            "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>";
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", "GetMediaInfo", inner);
                    break;
                }
                default:
                    sendSoapOk(out, "urn:schemas-upnp-org:service:AVTransport:1", action, "");
                    break;
            }
        } else if (path.contains("ctrl_rc")) {
            if ("GetVolume".equals(action)) {
                sendSoapOk(out, "urn:schemas-upnp-org:service:RenderingControl:1", "GetVolume",
                        "<CurrentVolume>" + volumePercent + "</CurrentVolume>");
            } else if ("SetVolume".equals(action)) {
                String v = extractXmlTag(body, "DesiredVolume");
                try {
                    volumePercent = Math.max(0, Math.min(100, Integer.parseInt(v.trim())));
                    player.setSoftwareGain(volumePercent / 100.0f);
                } catch (Throwable ignored) {}
                sendSoapOk(out, "urn:schemas-upnp-org:service:RenderingControl:1", "SetVolume", "");
            } else if ("GetMute".equals(action)) {
                sendSoapOk(out, "urn:schemas-upnp-org:service:RenderingControl:1", "GetMute",
                        "<CurrentMute>0</CurrentMute>");
            } else {
                sendSoapOk(out, "urn:schemas-upnp-org:service:RenderingControl:1", action, "");
            }
        } else if (path.contains("ctrl_cm")) {
            String sink = "http-get:*:audio/flac:*,http-get:*:audio/x-flac:*,http-get:*:audio/wav:*," +
                    "http-get:*:audio/x-wav:*,http-get:*:audio/mpeg:*,http-get:*:audio/mp4:*," +
                    "http-get:*:audio/aac:*,http-get:*:audio/alac:*,http-get:*:audio/L16:*";
            sendSoapOk(out, "urn:schemas-upnp-org:service:ConnectionManager:1", "GetProtocolInfo",
                    "<Source></Source><Sink>" + sink + "</Sink>");
        } else if (path.contains("ctrl_qplay")) {
            if ("GetMaxTracks".equals(action)) {
                sendSoapOk(out, "urn:schemas-tencent-com:service:QPlay:2", action, "<MaxTracks>20</MaxTracks>");
            } else if ("QPlayAuth".equals(action)) {
                sendSoapOk(out, "urn:schemas-tencent-com:service:QPlay:2", action,
                        "<Code>0</Code><MID>" + udn + "</MID><DID>" + udn + "</DID>");
            } else {
                sendSoapOk(out, "urn:schemas-tencent-com:service:QPlay:2", action, "");
            }
        } else {
            sendHttp404(out);
        }
    }

    private void startPlayback(String url, long seekMs) {
        stopPlaybackInternal();
        if (callback != null) callback.onDlnaWillPlay();

        final AtomicBoolean myStop = new AtomicBoolean(false);
        currentPlayStop = myStop;
        seekBaseMs = seekMs;
        transportState = "TRANSITIONING";
        notifyState();

        playThread = new Thread(() -> {
            UniversalAudioDecoder.playUrl(url, player, myStop, seekMs, new UniversalAudioDecoder.Callback() {
                @Override
                public void onLog(String msg) {
                    log(msg);
                }

                @Override
                public void onStarted(int sampleRate, int bitDepth, int durationSec) {
                    if (myStop.get()) return;
                    if (durationSec > 0 && trackDurationSec <= 0) {
                        trackDurationSec = durationSec;
                    }
                    transportState = "PLAYING";
                    notifyState();
                }

                @Override
                public void onFinished() {
                    if (myStop.get()) return;
                    if (nextUri != null && !nextUri.isEmpty()) {
                        String nUri = nextUri;
                        String nMeta = nextMetadata;
                        nextUri = "";
                        nextMetadata = "";
                        currentUri = nUri;
                        currentMetadata = nMeta;
                        parseDidlMetadata(currentMetadata);
                        startPlayback(currentUri, 0);
                    } else {
                        transportState = "STOPPED";
                        notifyState();
                    }
                }
            });
        }, "DlnaAudioPlay");
        playThread.start();
    }

    private void stopPlaybackInternal() {
        currentPlayStop.set(true);
        player.close();
        Thread t = playThread;
        playThread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(250); } catch (InterruptedException ignored) {}
        }
    }

    private void parseDidlMetadata(String didl) {
        if (didl == null || didl.isEmpty()) return;
        String t = unescapeXml(extractXmlTag(didl, "dc:title"));
        String a = unescapeXml(extractXmlTag(didl, "upnp:artist"));
        if (a == null || a.isEmpty()) a = unescapeXml(extractXmlTag(didl, "dc:creator"));
        String alb = unescapeXml(extractXmlTag(didl, "upnp:album"));
        String art = unescapeXml(extractXmlTag(didl, "upnp:albumArtURI"));

        trackTitle = (t != null) ? t.trim() : "";
        trackArtist = (a != null) ? a.trim() : "";
        trackAlbum = (alb != null) ? alb.trim() : "";

        // Parse duration attribute on <res duration="0:04:15">
        Matcher dm = Pattern.compile("duration=\"([^\"]+)\"").matcher(didl);
        if (dm.find()) {
            trackDurationSec = parseHmsToSec(dm.group(1));
        } else {
            trackDurationSec = 0;
        }

        String newArt = (art != null) ? art.trim() : "";
        if (!newArt.equals(trackArtUrl)) {
            trackArtUrl = newArt;
            trackCover = null;
            if (!newArt.isEmpty()) {
                fetchCoverAsync(newArt);
            }
        }
        notifyState();
    }

    private void fetchCoverAsync(String urlStr) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(4000);
                if (conn.getResponseCode() == 200) {
                    try (InputStream is = conn.getInputStream()) {
                        Bitmap bmp = BitmapFactory.decodeStream(is);
                        if (bmp != null && urlStr.equals(trackArtUrl)) {
                            trackCover = bmp;
                            notifyState();
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "DlnaCover").start();
    }

    private void notifyState() {
        if (callback != null) {
            callback.onDlnaStateChanged(
                    "PLAYING".equals(transportState),
                    trackTitle, trackArtist, trackAlbum, trackCover,
                    trackDurationSec, getCurrentPositionSec());
        }
    }

    // --- XML / Network Helpers ---

    private String buildDescriptionXml() {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">\n" +
                "  <specVersion><major>1</major><minor>0</minor></specVersion>\n" +
                "  <device>\n" +
                "    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>\n" +
                "    <friendlyName>" + escapeXml(deviceName) + "</friendlyName>\n" +
                "    <manufacturer>Sony Walkman Bridge</manufacturer>\n" +
                "    <modelName>NW-WM1AM3</modelName>\n" +
                "    <modelNumber>5.1</modelNumber>\n" +
                "    <UDN>" + udn + "</UDN>\n" +
                "    <dlna:X_DLNADOC xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">DMR-1.50</dlna:X_DLNADOC>\n" +
                "    <serviceList>\n" +
                "      <service>\n" +
                "        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>\n" +
                "        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>\n" +
                "        <SCPDURL>/scpd_avt.xml</SCPDURL>\n" +
                "        <controlURL>/ctrl_avt</controlURL>\n" +
                "        <eventSubURL>/evt_avt</eventSubURL>\n" +
                "      </service>\n" +
                "      <service>\n" +
                "        <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>\n" +
                "        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>\n" +
                "        <SCPDURL>/scpd_rc.xml</SCPDURL>\n" +
                "        <controlURL>/ctrl_rc</controlURL>\n" +
                "        <eventSubURL>/evt_rc</eventSubURL>\n" +
                "      </service>\n" +
                "      <service>\n" +
                "        <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>\n" +
                "        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>\n" +
                "        <SCPDURL>/scpd_cm.xml</SCPDURL>\n" +
                "        <controlURL>/ctrl_cm</controlURL>\n" +
                "        <eventSubURL>/evt_cm</eventSubURL>\n" +
                "      </service>\n" +
                "    </serviceList>\n" +
                "  </device>\n" +
                "</root>";
    }

    private void sendHttpXml(OutputStream out, String xml) throws IOException {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/xml; charset=\"utf-8\"\r\n" +
                "Content-Length: " + b.length + "\r\n" +
                "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private void sendSoapOk(OutputStream out, String serviceType, String action, String innerXml) throws IOException {
        String soap = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:" + action + "Response xmlns:u=\"" + serviceType + "\">" +
                innerXml +
                "</u:" + action + "Response></s:Body></s:Envelope>";
        sendHttpXml(out, soap);
    }

    private void sendHttp404(OutputStream out) throws IOException {
        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private String getLocalIp() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String extractHeader(String headers, String key) {
        String lowerKey = key.toLowerCase() + ":";
        for (String line : headers.split("\r\n")) {
            if (line.toLowerCase().startsWith(lowerKey)) {
                return line.substring(lowerKey.length()).trim();
            }
        }
        return null;
    }

    private static String extractXmlTag(String xml, String tag) {
        if (xml == null) return null;
        Pattern p = Pattern.compile("<(?:[a-zA-Z0-9_-]+:)?" + Pattern.quote(tag) + "(?:\\s[^>]*)?>([\\s\\S]*?)</(?:[a-zA-Z0-9_-]+:)?" + Pattern.quote(tag) + ">");
        Matcher m = p.matcher(xml);
        if (m.find()) return m.group(1);
        // Also try exact tag with prefix
        Pattern p2 = Pattern.compile("<" + Pattern.quote(tag) + "(?:\\s[^>]*)?>([\\s\\S]*?)</" + Pattern.quote(tag) + ">");
        Matcher m2 = p2.matcher(xml);
        return m2.find() ? m2.group(1) : null;
    }

    private static String unescapeXml(String s) {
        if (s == null) return null;
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'");
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static int parseHmsToSec(String hms) {
        if (hms == null || hms.isEmpty()) return 0;
        try {
            String clean = hms.trim().split("\\.")[0];
            String[] p = clean.split(":");
            if (p.length == 3) {
                return Integer.parseInt(p[0]) * 3600 + Integer.parseInt(p[1]) * 60 + Integer.parseInt(p[2]);
            } else if (p.length == 2) {
                return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static String formatHms(int sec) {
        if (sec < 0) sec = 0;
        int h = sec / 3600;
        int m = (sec % 3600) / 60;
        int s = sec % 60;
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s);
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        if (callback != null) callback.onDlnaLog(msg);
    }

    private static final String SCPD_AVT = "<?xml version=\"1.0\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>" +
            "<action><name>SetAVTransportURI</name></action><action><name>SetNextAVTransportURI</name></action>" +
            "<action><name>Play</name></action><action><name>Pause</name></action><action><name>Stop</name></action>" +
            "<action><name>Seek</name></action><action><name>GetTransportInfo</name></action>" +
            "<action><name>GetPositionInfo</name></action><action><name>GetMediaInfo</name></action>" +
            "</actionList><serviceStateTable/></scpd>";

    private static final String SCPD_RC = "<?xml version=\"1.0\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>" +
            "<action><name>GetVolume</name></action><action><name>SetVolume</name></action>" +
            "<action><name>GetMute</name></action><action><name>SetMute</name></action>" +
            "</actionList><serviceStateTable/></scpd>";

    private static final String SCPD_CM = "<?xml version=\"1.0\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>" +
            "<action><name>GetProtocolInfo</name></action></actionList><serviceStateTable/></scpd>";

    private static final String SCPD_QPLAY = "<?xml version=\"1.0\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>" +
            "<action><name>QPlayAuth</name></action><action><name>GetMaxTracks</name></action>" +
            "<action><name>SetTracksInfo</name></action><action><name>SetTracksCount</name></action>" +
            "</actionList><serviceStateTable/></scpd>";
}
