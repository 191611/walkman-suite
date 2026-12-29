package com.walkman.roonbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java Roon Extension API client (SOOD discovery + RFC6455 WebSocket + MOO/1 RPC).
 * Provides HD album art, track title/artist/album, real-time seek position, and bidirectional
 * transport/seek control for the paired Walkman zone.
 */
public class RoonExtensionClient {

    private static final String TAG = "RoonExtClient";
    private static final String ROON_SERVICE_ID = "00720724-5143-4a9b-abac-0e50cba674bb";
    private static final String EXTENSION_ID = "com.walkman.roonbridge.display";

    public static class NowPlaying {
        public boolean authorized;
        public String extStatus = "未连接扩展";
        public String zoneId = "";
        public String zoneName = "";
        public String state = "stopped"; // playing / paused / stopped / loading
        public String title = "";
        public String artist = "";
        public String album = "";
        public int lengthSec = 0;
        public int seekSec = 0;
        public String imageKey = "";
        public Bitmap coverBitmap;
    }

    public interface Callback {
        void onExtLog(String msg);
        void onNowPlayingUpdate(NowPlaying np);
    }

    private final Context appContext;
    private final String targetZoneName;
    private final String serverIpHint;
    private final Callback callback;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger reqIdGen = new AtomicInteger(1);
    private final SecureRandom rng = new SecureRandom();
    private final Object wsSendLock = new Object();

    private Thread mainThread;
    private Socket wsSocket;
    private OutputStream wsOut;

    private String connectedHost = "";
    private int connectedHttpPort = 9330;
    private final NowPlaying np = new NowPlaying();
    private final Map<String, JSONObject> zonesById = new HashMap<>();
    private String lastFetchedImageKey = "";
    private final Map<Integer, String> pendingImageReqs = new HashMap<>();

    public RoonExtensionClient(Context context, String serverIpHint, String targetZoneName, Callback callback) {
        this.appContext = context.getApplicationContext();
        this.serverIpHint = (serverIpHint == null) ? "" : serverIpHint.trim();
        this.targetZoneName = (targetZoneName == null || targetZoneName.isEmpty()) ? "Walkman WM1AM3" : targetZoneName;
        this.callback = callback;
    }

    public void start() {
        if (running.getAndSet(true)) return;
        mainThread = new Thread(this::runLoop, "RoonExtMain");
        mainThread.start();
    }

    public void stop() {
        running.set(false);
        closeWs();
        if (mainThread != null) {
            mainThread.interrupt();
            mainThread = null;
        }
    }

    public boolean isAuthorizedAndReady() {
        return np.authorized && !np.zoneId.isEmpty();
    }

    public void sendControl(String control) {
        String zId = np.zoneId;
        if (zId.isEmpty() || wsOut == null) return;
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("zone_or_output_id", zId);
                body.put("control", control); // "playpause", "next", "previous"
                sendMooRequest("com.roonlabs.transport:2/control", body);
            } catch (Throwable t) {
                log("Roon 控制指令失败: " + t.getMessage());
            }
        }, "RoonExtCtrl").start();
    }

    public void sendSeek(int seconds) {
        String zId = np.zoneId;
        if (zId.isEmpty() || wsOut == null) return;
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("zone_or_output_id", zId);
                body.put("how", "absolute");
                body.put("seconds", Math.max(0, seconds));
                sendMooRequest("com.roonlabs.transport:2/seek", body);
            } catch (Throwable t) {
                log("Roon 进度拖动失败: " + t.getMessage());
            }
        }, "RoonExtSeek").start();
    }

    private void runLoop() {
        while (running.get()) {
            try {
                np.authorized = false;
                np.extStatus = "正在发现 Roon 扩展端口...";
                notifyUpdate();

                HostPort target = discoverRoonCore();
                if (target == null) {
                    np.extStatus = "未找到 Roon 扩展端口，5 秒后重试";
                    notifyUpdate();
                    sleepQuiet(5000);
                    continue;
                }

                connectedHost = target.host;
                connectedHttpPort = target.port;
                log("连接 Roon Extension API: ws://" + connectedHost + ":" + connectedHttpPort + "/api");

                connectWebSocket(connectedHost, connectedHttpPort);
                sendRegister();

                DataInputStream in = new DataInputStream(new BufferedInputStream(wsSocket.getInputStream(), 65536));
                while (running.get()) {
                    WsFrame frame = readWsFrame(in);
                    if (frame == null) break;
                    if (frame.opcode == 0x08) { // close
                        break;
                    } else if (frame.opcode == 0x09) { // ping
                        sendWsFrame(0x0A, frame.payload); // pong
                    } else if (frame.opcode == 0x01 || frame.opcode == 0x02) { // text or binary MOO
                        handleMooMessage(frame.payload);
                    }
                }
            } catch (EOFException eof) {
                if (running.get()) log("Roon 扩展连接断开，4 秒后重连...");
            } catch (Throwable t) {
                if (running.get()) log("Roon 扩展异常: " + t.getMessage() + "，4 秒后重连...");
            } finally {
                closeWs();
            }
            if (running.get()) {
                sleepQuiet(4000);
            }
        }
    }

    private static class HostPort {
        String host;
        int port;
        HostPort(String h, int p) { host = h; port = p; }
    }

    private HostPort discoverRoonCore() {
        // 1. Try SOOD UDP discovery (unicast to known serverIpHint + broadcast)
        DatagramSocket udp = null;
        try {
            udp = new DatagramSocket();
            udp.setBroadcast(true);
            udp.setSoTimeout(2000);

            byte[] query = buildSoodQuery();
            if (!serverIpHint.isEmpty()) {
                try {
                    udp.send(new DatagramPacket(query, query.length, InetAddress.getByName(serverIpHint), 9003));
                } catch (Throwable ignored) {
                }
            }
            try {
                udp.send(new DatagramPacket(query, query.length, InetAddress.getByName("255.255.255.255"), 9003));
            } catch (Throwable ignored) {
            }

            byte[] buf = new byte[1024];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            udp.receive(resp);
            Map<String, String> props = parseSoodResponse(buf, resp.getLength());
            if (props != null && props.containsKey("http_port")) {
                int port = Integer.parseInt(props.get("http_port"));
                String host = resp.getAddress().getHostAddress();
                log("SOOD 发现 Roon Core: " + host + ":" + port);
                return new HostPort(host, port);
            }
        } catch (Throwable ignored) {
        } finally {
            if (udp != null) udp.close();
        }

        // 2. Fallback: probe standard Roon Core API ports directly on serverIpHint
        if (!serverIpHint.isEmpty()) {
            int[] ports = {9330, 9100, 9300};
            for (int p : ports) {
                try (Socket probe = new Socket()) {
                    probe.connect(new InetSocketAddress(serverIpHint, p), 1200);
                    log("端口探测命中 Roon Core: " + serverIpHint + ":" + p);
                    return new HostPort(serverIpHint, p);
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private byte[] buildSoodQuery() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            out.write("SOOD".getBytes(StandardCharsets.US_ASCII));
            out.write(0x02);
            out.write('Q');
            writeSoodKv(out, "query_service_id", ROON_SERVICE_ID);
            writeSoodKv(out, "_tid", UUID.randomUUID().toString());
        } catch (IOException ignored) {
        }
        return out.toByteArray();
    }

    private void writeSoodKv(ByteArrayOutputStream out, String k, String v) throws IOException {
        byte[] kb = k.getBytes(StandardCharsets.UTF_8);
        byte[] vb = v.getBytes(StandardCharsets.UTF_8);
        out.write(kb.length & 0xFF);
        out.write(kb);
        out.write((vb.length >> 8) & 0xFF);
        out.write(vb.length & 0xFF);
        out.write(vb);
    }

    private Map<String, String> parseSoodResponse(byte[] buf, int len) {
        if (len < 6 || buf[0] != 'S' || buf[1] != 'O' || buf[2] != 'O' || buf[3] != 'D' || buf[5] != 'R') {
            return null;
        }
        Map<String, String> map = new HashMap<>();
        int pos = 6;
        while (pos < len) {
            int kLen = buf[pos++] & 0xFF;
            if (pos + kLen + 2 > len) break;
            String k = new String(buf, pos, kLen, StandardCharsets.UTF_8);
            pos += kLen;
            int vLen = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
            pos += 2;
            if (vLen == 0xFFFF) continue;
            if (pos + vLen > len) break;
            String v = new String(buf, pos, vLen, StandardCharsets.UTF_8);
            pos += vLen;
            map.put(k, v);
        }
        return map;
    }

    // --- Minimal RFC 6455 WebSocket Client ---

    private void connectWebSocket(String host, int port) throws IOException {
        Socket sock = new Socket();
        sock.setTcpNoDelay(true);
        sock.setSoTimeout(90000);
        sock.connect(new InetSocketAddress(host, port), 5000);
        wsSocket = sock;
        wsOut = sock.getOutputStream();

        byte[] keyBytes = new byte[16];
        rng.nextBytes(keyBytes);
        String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);

        String req = "GET /api HTTP/1.1\r\n" +
                "Host: " + host + ":" + port + "\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: " + wsKey + "\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n";
        wsOut.write(req.getBytes(StandardCharsets.US_ASCII));
        wsOut.flush();

        // Read HTTP 101 Switching Protocols response
        InputStream in = sock.getInputStream();
        ByteArrayOutputStream hdrBuf = new ByteArrayOutputStream();
        int p3 = 0, p2 = 0, p1 = 0, b;
        while ((b = in.read()) != -1) {
            hdrBuf.write(b);
            if (p3 == '\r' && p2 == '\n' && p1 == '\r' && b == '\n') break;
            p3 = p2; p2 = p1; p1 = b;
        }
        String resp = hdrBuf.toString("US-ASCII");
        if (!resp.contains("101")) {
            throw new IOException("WebSocket 握手失败: " + resp.split("\r\n")[0]);
        }
    }

    private void sendWsFrame(int opcode, byte[] payload) throws IOException {
        synchronized (wsSendLock) {
            if (wsOut == null) return;
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write(0x80 | (opcode & 0x0F)); // FIN=1
            int len = payload.length;
            if (len < 126) {
                frame.write(0x80 | len); // MASK=1
            } else if (len < 65536) {
                frame.write(0x80 | 126);
                frame.write((len >> 8) & 0xFF);
                frame.write(len & 0xFF);
            } else {
                frame.write(0x80 | 127);
                ByteBuffer bb = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(len);
                frame.write(bb.array());
            }
            byte[] mask = new byte[4];
            rng.nextBytes(mask);
            frame.write(mask);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            frame.write(masked);
            wsOut.write(frame.toByteArray());
            wsOut.flush();
        }
    }

    private static class WsFrame {
        int opcode;
        byte[] payload;
    }

    private WsFrame readWsFrame(DataInputStream in) throws IOException {
        ByteArrayOutputStream assembled = null;
        int firstOpcode = 0;
        while (true) {
            int b0 = in.readUnsignedByte();
            int b1 = in.readUnsignedByte();
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                len = in.readUnsignedShort();
            } else if (len == 127) {
                len = in.readLong();
            }
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                in.readFully(mask);
            }
            byte[] chunk = new byte[(int) len];
            in.readFully(chunk);
            if (masked) {
                for (int i = 0; i < chunk.length; i++) {
                    chunk[i] ^= mask[i & 3];
                }
            }
            if (opcode != 0) firstOpcode = opcode;
            if (fin && assembled == null) {
                WsFrame f = new WsFrame();
                f.opcode = firstOpcode;
                f.payload = chunk;
                return f;
            }
            if (assembled == null) assembled = new ByteArrayOutputStream();
            assembled.write(chunk);
            if (fin) {
                WsFrame f = new WsFrame();
                f.opcode = firstOpcode;
                f.payload = assembled.toByteArray();
                return f;
            }
        }
    }

    // --- MOO/1 RPC Protocol ---

    private int sendMooRequest(String servicePath, JSONObject jsonBody) throws IOException {
        int id = reqIdGen.getAndIncrement();
        byte[] bodyBytes = (jsonBody != null) ? jsonBody.toString().getBytes(StandardCharsets.UTF_8) : new byte[0];
        StringBuilder hdr = new StringBuilder();
        hdr.append("MOO/1 REQUEST ").append(servicePath).append("\n");
        hdr.append("Request-Id: ").append(id).append("\n");
        if (bodyBytes.length > 0) {
            hdr.append("Content-Type: application/json\n");
            hdr.append("Content-Length: ").append(bodyBytes.length).append("\n");
        }
        hdr.append("\n");
        byte[] hdrBytes = hdr.toString().getBytes(StandardCharsets.UTF_8);
        byte[] msg = new byte[hdrBytes.length + bodyBytes.length];
        System.arraycopy(hdrBytes, 0, msg, 0, hdrBytes.length);
        System.arraycopy(bodyBytes, 0, msg, hdrBytes.length, bodyBytes.length);
        sendWsFrame(0x02, msg);
        return id;
    }

    private void sendMooComplete(String requestId, String name) throws IOException {
        String msg = "MOO/1 COMPLETE " + name + "\nRequest-Id: " + requestId + "\n\n";
        sendWsFrame(0x02, msg.getBytes(StandardCharsets.UTF_8));
    }

    private void sendRegister() throws Exception {
        SharedPreferences prefs = appContext.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE);
        String savedToken = prefs.getString("roon_ext_token", null);

        JSONObject body = new JSONObject();
        body.put("extension_id", EXTENSION_ID);
        body.put("display_name", "Walkman Roon Display");
        body.put("display_version", "3.0");
        body.put("publisher", "Walkman Bridge");
        body.put("email", "walkman@local");
        body.put("required_services", new JSONArray()
                .put("com.roonlabs.transport:2")
                .put("com.roonlabs.image:1"));
        body.put("optional_services", new JSONArray());
        body.put("provided_services", new JSONArray().put("com.roonlabs.ping:1"));
        if (savedToken != null && !savedToken.isEmpty()) {
            body.put("token", savedToken);
        }

        np.extStatus = (savedToken == null)
                ? "请在 Roon「设置 → 扩展」中点击启用"
                : "正在验证 Roon 扩展授权...";
        notifyUpdate();
        sendMooRequest("com.roonlabs.registry:1/register", body);
        log("已向 Roon 发起扩展注册（请到 Roon「设置 → 扩展」启用 Walkman Roon Display）");
    }

    private void handleMooMessage(byte[] raw) {
        // Split headers and body at \n\n
        int split = -1;
        for (int i = 0; i < raw.length - 1; i++) {
            if (raw[i] == '\n' && raw[i + 1] == '\n') {
                split = i;
                break;
            }
        }
        String headerPart = (split >= 0)
                ? new String(raw, 0, split, StandardCharsets.UTF_8)
                : new String(raw, StandardCharsets.UTF_8);
        int bodyStart = (split >= 0) ? split + 2 : raw.length;
        int bodyLen = raw.length - bodyStart;

        String[] lines = headerPart.split("\n");
        if (lines.length == 0) return;
        String firstLine = lines[0].trim(); // e.g. MOO/1 CONTINUE Registered
        String[] parts = firstLine.split(" ", 3);
        if (parts.length < 3) return;

        String verb = parts[1];
        String name = parts[2];
        String reqIdStr = "";
        String contentType = "";
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                String k = lines[i].substring(0, colon).trim().toLowerCase();
                String v = lines[i].substring(colon + 1).trim();
                if (k.equals("request-id")) reqIdStr = v;
                else if (k.equals("content-type")) contentType = v;
            }
        }

        // Respond to Roon keepalive ping immediately
        if ("REQUEST".equals(verb) && name.contains("ping")) {
            try {
                sendMooComplete(reqIdStr, "Success");
            } catch (IOException ignored) {
            }
            return;
        }

        // Handle image binary response from com.roonlabs.image:1/get_image
        if (!reqIdStr.isEmpty() && contentType.startsWith("image/") && bodyLen > 0) {
            try {
                int rId = Integer.parseInt(reqIdStr);
                String imgKey = pendingImageReqs.remove(rId);
                if (imgKey != null && imgKey.equals(np.imageKey)) {
                    Bitmap bmp = BitmapFactory.decodeByteArray(raw, bodyStart, bodyLen);
                    if (bmp != null) {
                        np.coverBitmap = bmp;
                        notifyUpdate();
                    }
                }
            } catch (Throwable ignored) {
            }
            return;
        }

        if (bodyLen <= 0) return;
        String jsonStr = new String(raw, bodyStart, bodyLen, StandardCharsets.UTF_8);
        try {
            JSONObject obj = new JSONObject(jsonStr);

            if ("Registered".equals(name)) {
                String token = obj.optString("token", "");
                if (!token.isEmpty()) {
                    appContext.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
                            .edit().putString("roon_ext_token", token).apply();
                }
                np.authorized = true;
                np.extStatus = "扩展已授权 · 实时同步封面与进度";
                log("Roon 扩展授权成功！正在订阅音频区域...");
                notifyUpdate();

                JSONObject sub = new JSONObject();
                sub.put("subscription_key", "zones");
                sendMooRequest("com.roonlabs.transport:2/subscribe_zones", sub);
            } else if ("Subscribed".equals(name) || "Changed".equals(name)) {
                handleZonesUpdate(obj);
            }
        } catch (Throwable t) {
            Log.d(TAG, "MOO JSON parse note: " + t.getMessage());
        }
    }

    private void handleZonesUpdate(JSONObject obj) {
        boolean hasZoneData = false;
        if (obj.has("zones")) {
            hasZoneData = true;
            zonesById.clear();
            JSONArray arr = obj.optJSONArray("zones");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject z = arr.optJSONObject(i);
                    if (z != null) zonesById.put(z.optString("zone_id"), z);
                }
            }
        }
        if (obj.has("zones_added")) {
            hasZoneData = true;
            JSONArray arr = obj.optJSONArray("zones_added");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject z = arr.optJSONObject(i);
                    if (z != null) zonesById.put(z.optString("zone_id"), z);
                }
            }
        }
        if (obj.has("zones_changed")) {
            hasZoneData = true;
            JSONArray arr = obj.optJSONArray("zones_changed");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject z = arr.optJSONObject(i);
                    if (z != null) zonesById.put(z.optString("zone_id"), z);
                }
            }
        }
        if (obj.has("zones_removed")) {
            hasZoneData = true;
            JSONArray arr = obj.optJSONArray("zones_removed");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    zonesById.remove(arr.optString(i));
                }
            }
        }
        if (obj.has("zones_seek_changed")) {
            JSONArray arr = obj.optJSONArray("zones_seek_changed");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject sc = arr.optJSONObject(i);
                    if (sc != null && sc.optString("zone_id").equals(np.zoneId)) {
                        np.seekSec = sc.optInt("seek_position", np.seekSec);
                    }
                }
            }
            if (!hasZoneData) {
                notifyUpdate();
                return;
            }
        }

        // Select matching Walkman zone
        JSONObject matched = findMatchingZone();
        if (matched == null) return;

        np.zoneId = matched.optString("zone_id", "");
        np.zoneName = matched.optString("display_name", "");
        np.state = matched.optString("state", "stopped");

        JSONObject playing = matched.optJSONObject("now_playing");
        if (playing != null) {
            JSONObject three = playing.optJSONObject("three_line");
            if (three != null) {
                np.title = three.optString("line1", "");
                np.artist = three.optString("line2", "");
                np.album = three.optString("line3", "");
            } else {
                JSONObject two = playing.optJSONObject("two_line");
                if (two != null) {
                    np.title = two.optString("line1", "");
                    np.artist = two.optString("line2", "");
                    np.album = "";
                }
            }
            np.lengthSec = playing.optInt("length", 0);
            np.seekSec = playing.optInt("seek_position", 0);
            String newImageKey = playing.optString("image_key", "");
            if (!newImageKey.equals(np.imageKey)) {
                np.imageKey = newImageKey;
                if (newImageKey.isEmpty()) {
                    np.coverBitmap = null;
                } else {
                    fetchCoverArt(newImageKey);
                }
            }
        } else {
            np.title = "";
            np.artist = "";
            np.album = "";
            np.lengthSec = 0;
            np.seekSec = 0;
            np.imageKey = "";
            np.coverBitmap = null;
        }
        notifyUpdate();
    }

    private JSONObject findMatchingZone() {
        String targetLower = targetZoneName.toLowerCase();
        JSONObject fallbackWalkman = null;
        JSONObject fallbackPlaying = null;
        for (JSONObject z : zonesById.values()) {
            String dName = z.optString("display_name", "").toLowerCase();
            if (dName.equals(targetLower) || dName.contains(targetLower)) {
                return z;
            }
            if (dName.contains("walkman") || dName.contains("wm1am3") || dName.contains("squeeze")) {
                fallbackWalkman = z;
            }
            if ("playing".equals(z.optString("state"))) {
                fallbackPlaying = z;
            }
        }
        return (fallbackWalkman != null) ? fallbackWalkman : fallbackPlaying;
    }

    private void fetchCoverArt(String imageKey) {
        if (imageKey.equals(lastFetchedImageKey) && np.coverBitmap != null) return;
        lastFetchedImageKey = imageKey;

        // First try direct HTTP GET /api/image/<key> (fast), fallback to MOO image:1/get_image
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                String urlStr = "http://" + connectedHost + ":" + connectedHttpPort
                        + "/api/image/" + imageKey + "?scale=fit&width=800&height=800&format=image/jpeg";
                conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(4000);
                if (conn.getResponseCode() == 200) {
                    try (InputStream is = conn.getInputStream()) {
                        Bitmap bmp = BitmapFactory.decodeStream(is);
                        if (bmp != null && imageKey.equals(np.imageKey)) {
                            np.coverBitmap = bmp;
                            notifyUpdate();
                            return;
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }

            // Fallback via MOO RPC com.roonlabs.image:1/get_image
            try {
                JSONObject req = new JSONObject();
                req.put("image_key", imageKey);
                req.put("scale", "fit");
                req.put("width", 800);
                req.put("height", 800);
                req.put("format", "image/jpeg");
                int id = sendMooRequest("com.roonlabs.image:1/get_image", req);
                pendingImageReqs.put(id, imageKey);
            } catch (Throwable ignored) {
            }
        }, "RoonCoverFetch").start();
    }

    private void closeWs() {
        pendingImageReqs.clear();
        synchronized (wsSendLock) {
            wsOut = null;
        }
        if (wsSocket != null) {
            try {
                wsSocket.close();
            } catch (Throwable ignored) {
            }
            wsSocket = null;
        }
    }

    private void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        if (callback != null) callback.onExtLog(msg);
    }

    private void notifyUpdate() {
        if (callback != null) {
            NowPlaying snap = new NowPlaying();
            snap.authorized = np.authorized;
            snap.extStatus = np.extStatus;
            snap.zoneId = np.zoneId;
            snap.zoneName = np.zoneName;
            snap.state = np.state;
            snap.title = np.title;
            snap.artist = np.artist;
            snap.album = np.album;
            snap.lengthSec = np.lengthSec;
            snap.seekSec = np.seekSec;
            snap.imageKey = np.imageKey;
            snap.coverBitmap = np.coverBitmap;
            callback.onNowPlayingUpdate(snap);
        }
    }
}
