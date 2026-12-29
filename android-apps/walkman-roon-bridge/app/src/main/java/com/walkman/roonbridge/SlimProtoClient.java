package com.walkman.roonbridge;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Java SlimProto (Squeezebox) Client tailored for Roon Server + Sony Walkman Offload.
 * Declares PCM up to 384kHz so Roon Server decodes all formats losslessly and streams pure PCM.
 */
public class SlimProtoClient {

    private static final String TAG = "SlimProtoClient";
    private static final int SLIMPROTO_PORT = 3483;

    // Squeezelite standard PCM sample rate table for strm.pcm_sample_rate ('0' .. '>')
    private static final int[] PCM_SAMPLE_RATES = {
            11025, 22050, 32000, 44100, 48000,
            8000, 12000, 16000, 24000, 96000,
            88200, 176400, 192000, 352800, 384000
    };

    public interface Callback {
        void onLog(String msg);
        void onStatusChanged(String status);
        void onFormatChanged(int sampleRate, int bitDepth, boolean offloaded, boolean isDsd);
    }

    private final Callback callback;
    private final SonyOffloadPlayer player;
    private final byte[] mac;
    private String playerName;
    private String manualServerIp;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread mainThread;
    private Socket controlSocket;
    private OutputStream controlOut;
    private final Object sendLock = new Object();

    private Thread streamThread;
    private volatile Socket streamSocket;
    private volatile AtomicBoolean currentStreamStop = new AtomicBoolean(true);
    private volatile long bytesReceived = 0;
    private volatile int lastServerTimestamp = 0;
    private final long bootTimeMs = System.currentTimeMillis();
    private volatile String activeServerIp = "";

    public SlimProtoClient(byte[] mac, String playerName, String manualServerIp, boolean fixedVolume, Callback callback) {
        this.mac = mac;
        this.playerName = (playerName == null || playerName.isEmpty()) ? "Walkman WM1AM3" : playerName;
        this.manualServerIp = (manualServerIp == null) ? "" : manualServerIp.trim();
        this.callback = callback;
        this.player = new SonyOffloadPlayer(new SonyOffloadPlayer.Listener() {
            @Override
            public void onAudioLog(String msg) {
                log(msg);
            }

            @Override
            public void onFormatChanged(int sampleRate, int bitDepth, boolean offloaded, boolean isDsd) {
                if (callback != null) callback.onFormatChanged(sampleRate, bitDepth, offloaded, isDsd);
            }
        });
        this.player.setFixedVolume(fixedVolume);
    }

    // Standard Squeezebox IR remote codes supported by Roon's Squeezebox emulator
    public static final int IR_PLAY_PAUSE = 0x768920df;
    public static final int IR_NEXT       = 0x7689a05f;
    public static final int IR_PREV       = 0x7689c03f;

    public void sendIrCode(int irCode) {
        new Thread(() -> {
            try {
                int jiffies = (int) ((System.currentTimeMillis() - bootTimeMs) & 0xFFFFFFFFL);
                ByteBuffer bb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN);
                bb.putInt(jiffies);
                bb.put((byte) 1);  // format = 1 (NEC)
                bb.put((byte) 32); // bits = 32
                bb.putInt(irCode);
                sendPacket("IR  ", bb.array());
                log("已发送播控指令 (IR=0x" + Integer.toHexString(irCode) + ")");
            } catch (Throwable t) {
                log("发送播控指令失败: " + t.getMessage());
            }
        }, "SlimProtoIR").start();
    }

    public long getElapsedMs() {
        return player.getElapsedMs();
    }

    public void setFixedVolume(boolean fixed) {
        player.setFixedVolume(fixed);
    }

    public void start() {
        if (running.getAndSet(true)) return;
        mainThread = new Thread(this::runLoop, "SlimProtoMain");
        mainThread.start();
    }

    public void stop() {
        running.set(false);
        stopStream();
        closeControlSocket();
        if (mainThread != null) {
            mainThread.interrupt();
            mainThread = null;
        }
        player.close();
        setStatus("已停止");
    }

    private void runLoop() {
        while (running.get()) {
            try {
                String targetIp = manualServerIp;
                if (targetIp.isEmpty()) {
                    setStatus("正在局域网搜索 Roon Server...");
                    targetIp = discoverServer();
                    if (targetIp == null) {
                        log("未收到 UDP 广播响应（如 Unraid Docker 为 bridge 模式，请手动填 Unraid IP），3 秒后重试...");
                        sleepQuiet(3000);
                        continue;
                    }
                    log("自动发现服务器: " + targetIp);
                }

                activeServerIp = targetIp;
                setStatus("正在连接 " + targetIp + ":3483 ...");
                Socket sock = new Socket();
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(30000);
                sock.connect(new InetSocketAddress(targetIp, SLIMPROTO_PORT), 5000);
                controlSocket = sock;
                controlOut = sock.getOutputStream();

                log("已连接到 Roon Server (" + targetIp + ":3483)");
                setStatus("已连接 Roon (" + targetIp + ")");

                sendHELO();
                sendSETDName();

                DataInputStream in = new DataInputStream(new BufferedInputStream(sock.getInputStream()));
                while (running.get()) {
                    int len;
                    try {
                        len = in.readUnsignedShort();
                    } catch (java.net.SocketTimeoutException timeout) {
                        // Send keepalive STAT
                        sendSTAT("STMt", 0);
                        continue;
                    }
                    if (len < 4) continue;
                    byte[] payload = new byte[len];
                    in.readFully(payload);
                    String opcode = new String(payload, 0, 4, StandardCharsets.US_ASCII);
                    handleServerCommand(opcode, payload);
                }
            } catch (EOFException eof) {
                log("服务端断开连接，3 秒后重连...");
            } catch (Throwable t) {
                if (running.get()) {
                    log("连接异常: " + t.getMessage() + "，3 秒后重连...");
                }
            } finally {
                stopStream();
                closeControlSocket();
            }
            if (running.get()) {
                setStatus("等待重连...");
                sleepQuiet(3000);
            }
        }
    }

    private String discoverServer() {
        DatagramSocket udp = null;
        try {
            udp = new DatagramSocket();
            udp.setBroadcast(true);
            udp.setSoTimeout(2500);
            // Standard Squeezebox TLV discovery packet: 'e' + IPAD + NAME + JSON
            byte[] req = "eIPAD\0NAME\0JSON\0".getBytes(StandardCharsets.US_ASCII);
            DatagramPacket out = new DatagramPacket(req, req.length, InetAddress.getByName("255.255.255.255"), SLIMPROTO_PORT);
            udp.send(out);

            byte[] buf = new byte[512];
            DatagramPacket in = new DatagramPacket(buf, buf.length);
            udp.receive(in);
            if (in.getLength() > 0 && buf[0] == 'E') {
                return in.getAddress().getHostAddress();
            }
        } catch (Throwable ignored) {
        } finally {
            if (udp != null) udp.close();
        }
        return null;
    }

    private void sendPacket(String opcode, byte[] body) throws IOException {
        synchronized (sendLock) {
            if (controlOut == null) return;
            ByteBuffer bb = ByteBuffer.allocate(8 + body.length).order(ByteOrder.BIG_ENDIAN);
            bb.put(opcode.getBytes(StandardCharsets.US_ASCII), 0, 4);
            bb.putInt(body.length);
            bb.put(body);
            controlOut.write(bb.array());
            controlOut.flush();
        }
    }

    private void sendHELO() throws IOException {
        // Capabilities: declare FLAC and PCM up to 384kHz
        String caps = "Model=squeezelite,AccuratePlayPoints=1,HasDigitalOut=1,MaxSampleRate=384000,flc,pcm";
        byte[] capBytes = caps.getBytes(StandardCharsets.US_ASCII);

        ByteBuffer bb = ByteBuffer.allocate(36 + capBytes.length).order(ByteOrder.BIG_ENDIAN);
        bb.put((byte) 12); // deviceid: 12 = squeezelite
        bb.put((byte) 0);  // revision
        bb.put(mac, 0, 6);
        bb.put(new byte[16]); // uuid (16 zero bytes)
        bb.putShort((short) 0); // wlan_channellist
        bb.putInt(0); // bytes_received_H
        bb.putInt(0); // bytes_received_L
        bb.put((byte) 'E');
        bb.put((byte) 'N');
        bb.put(capBytes);

        sendPacket("HELO", bb.array());
        log("已发送 HELO (" + caps + ")");
    }

    private void sendSETDName() throws IOException {
        byte[] nameBytes = playerName.getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[1 + nameBytes.length];
        body[0] = 0; // id=0 -> player name
        System.arraycopy(nameBytes, 0, body, 1, nameBytes.length);
        sendPacket("SETD", body);
    }

    private void sendSTAT(String eventCode, int serverTs) {
        try {
            long elapsedMs = player.getElapsedMs();
            int elapsedSec = (int) (elapsedMs / 1000L);
            int jiffies = (int) ((System.currentTimeMillis() - bootTimeMs) & 0xFFFFFFFFL);
            int bufSize = 1024 * 1024;
            int outSize = 256 * 1024;
            int fullness = player.isPlaying() ? (bufSize / 2) : 0;

            ByteBuffer bb = ByteBuffer.allocate(53).order(ByteOrder.BIG_ENDIAN);
            bb.put(eventCode.getBytes(StandardCharsets.US_ASCII), 0, 4);
            bb.put((byte) 0); // num_crlf
            bb.put((byte) 0); // mas_initialized
            bb.put((byte) 0); // mas_mode
            bb.putInt(bufSize);
            bb.putInt(fullness);
            bb.putInt((int) (bytesReceived >>> 32));
            bb.putInt((int) (bytesReceived & 0xFFFFFFFFL));
            bb.putShort((short) 0xFFFF); // signal_strength
            bb.putInt(jiffies);
            bb.putInt(outSize);
            bb.putInt(player.isPlaying() ? (outSize / 2) : 0);
            bb.putInt(elapsedSec);
            bb.putShort((short) 0); // voltage
            bb.putInt((int) (elapsedMs & 0xFFFFFFFFL));
            bb.putInt(serverTs != 0 ? serverTs : lastServerTimestamp);
            bb.putShort((short) 0); // error_code

            sendPacket("STAT", bb.array());
        } catch (Throwable ignored) {
        }
    }

    private void handleServerCommand(String opcode, byte[] data) throws IOException {
        switch (opcode) {
            case "strm":
                handleStrm(data);
                break;
            case "audg":
                handleAudg(data);
                break;
            case "setd":
                if (data.length >= 5 && data[4] == 0) {
                    if (data.length > 5) {
                        playerName = new String(data, 5, data.length - 5, StandardCharsets.UTF_8).trim();
                        log("Roon 更新设备名: " + playerName);
                    }
                    sendSETDName();
                }
                break;
            case "aude":
            case "vers":
            case "grfe":
            case "grfd":
            case "visu":
                // Ignore display / enable commands
                break;
            default:
                Log.d(TAG, "Ignored opcode: " + opcode + " len=" + data.length);
                break;
        }
    }

    private void handleAudg(byte[] data) {
        // audg: opcode(4) + old_left(4) + old_right(4) + dvc(1) + preamp(1) + new_left(4) + new_right(4)
        if (data.length >= 22) {
            ByteBuffer bb = ByteBuffer.wrap(data, 4, data.length - 4).order(ByteOrder.BIG_ENDIAN);
            bb.getInt(); // old_left
            bb.getInt(); // old_right
            bb.get();    // dvc
            bb.get();    // preamp
            long newLeft = bb.getInt() & 0xFFFFFFFFL;
            // Fixed-point 16.16 gain (65536 = 1.0)
            float g = (float) newLeft / 65536.0f;
            player.setSoftwareGain(g);
        }
    }

    private void handleStrm(byte[] data) {
        if (data.length < 28) return;
        ByteBuffer bb = ByteBuffer.wrap(data, 4, data.length - 4).order(ByteOrder.BIG_ENDIAN);
        char cmd = (char) (bb.get() & 0xFF);
        byte autostart = bb.get();
        char format = (char) (bb.get() & 0xFF);
        byte pcmSampleSize = bb.get();
        byte pcmSampleRate = bb.get();
        byte pcmChannels = bb.get();
        byte pcmEndian = bb.get();
        bb.get(); // threshold
        bb.get(); // spdif
        bb.get(); // trans_period
        bb.get(); // trans_type
        bb.get(); // flags
        bb.get(); // output_threshold
        bb.get(); // slaves
        int replayGain = bb.getInt();
        int serverPort = bb.getShort() & 0xFFFF;
        int serverIpInt = bb.getInt();

        String httpReq = "";
        if (data.length > 28) {
            httpReq = new String(data, 28, data.length - 28, StandardCharsets.US_ASCII);
        }

        switch (cmd) {
            case 't': // status / timestamp poll
                lastServerTimestamp = replayGain;
                sendSTAT("STMt", replayGain);
                break;
            case 'q': // stop
            case 'f': // flush
                log("Roon 指令: 停止/清空 (" + cmd + ")");
                stopStream();
                player.close();
                sendSTAT("STMf", 0);
                setStatus("已连接 Roon · 空闲");
                break;
            case 'p': // pause
                log("Roon 指令: 暂停");
                player.pause();
                sendSTAT("STMp", 0);
                setStatus("已暂停");
                break;
            case 'u': // unpause
                log("Roon 指令: 继续播放");
                player.resume();
                sendSTAT("STMr", 0);
                setStatus("正在播放 (" + player.getCurrentSampleRate() + "Hz)");
                break;
            case 's': // start stream
                stopStream();
                String streamHost = activeServerIp;
                if (serverIpInt != 0) {
                    streamHost = ((serverIpInt >>> 24) & 0xFF) + "." +
                            ((serverIpInt >>> 16) & 0xFF) + "." +
                            ((serverIpInt >>> 8) & 0xFF) + "." +
                            (serverIpInt & 0xFF);
                }
                int sampleRate = decodeSampleRate(pcmSampleRate);
                int bitDepth = decodeBitDepth(pcmSampleSize);
                int channels = (pcmChannels == '1') ? 1 : 2;
                boolean bigEndian = (pcmEndian == '0'); // SlimProto: '0'=big-endian, '1'=little-endian

                log("Roon 推流: fmt=" + format + " " + sampleRate + "Hz/" + bitDepth + "bit/" + channels + "ch "
                        + (bigEndian ? "BE" : "LE") + " -> " + streamHost + ":" + serverPort);
                startStream(streamHost, serverPort, httpReq, format, sampleRate, bitDepth, channels, bigEndian);
                break;
            default:
                Log.d(TAG, "Unhandled strm cmd: " + cmd);
                break;
        }
    }

    private int decodeSampleRate(byte code) {
        int idx = (code & 0xFF) - '0';
        if (idx >= 0 && idx < PCM_SAMPLE_RATES.length) {
            return PCM_SAMPLE_RATES[idx];
        }
        return 44100;
    }

    private int decodeBitDepth(byte code) {
        switch (code) {
            case '0': return 8;
            case '1': return 16;
            case '2': return 24;
            case '3': return 32;
            default: return 16;
        }
    }

    private void startStream(String host, int port, String httpReq, char format,
                             int sampleRate, int bitDepth, int channels, boolean bigEndian) {
        final AtomicBoolean myStop = new AtomicBoolean(false);
        currentStreamStop = myStop;
        bytesReceived = 0;
        streamThread = new Thread(() -> {
            Socket sock = null;
            try {
                sock = new Socket();
                sock.setReceiveBufferSize(256 * 1024);
                sock.connect(new InetSocketAddress(host, port), 5000);
                if (myStop.get()) {
                    sock.close();
                    return;
                }
                streamSocket = sock;

                sendSTAT("STMc", 0); // connected

                OutputStream out = sock.getOutputStream();
                out.write(httpReq.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), 128 * 1024);

                // Read HTTP response headers until \r\n\r\n
                if (!skipHttpHeaders(in)) {
                    log("HTTP 响应头异常");
                    if (!myStop.get()) sendSTAT("STMn", 0);
                    return;
                }
                sendSTAT("STMh", 0); // headers received

                // Handle FLAC stream ('f') via native MediaCodec lossless decoder
                if (format == 'f') {
                    boolean ok = FlacStreamDecoder.decodeAndPlay(in, player, myStop, new FlacStreamDecoder.StreamCallback() {
                        @Override
                        public void onStarted(int sr, int bits, int ch) {
                            if (myStop.get()) return;
                            sendSTAT("STMs", 0);
                            setStatus((player.isOffloaded() ? "Bit-Perfect 源码直通" : "系统混音") + " · "
                                    + (sr / 1000.0f) + "kHz / " + bits + "bit FLAC");
                        }

                        @Override
                        public void onBytesRead(int count) {
                            bytesReceived += count;
                        }

                        @Override
                        public void onLog(String msg) {
                            log(msg);
                        }
                    });
                    if (!ok) {
                        if (!myStop.get()) sendSTAT("STMn", 0);
                        return;
                    }
                    if (!myStop.get() && running.get()) {
                        sendSTAT("STMd", 0);
                        sendSTAT("STMu", 0);
                    }
                    return;
                }

                // Peek first 12 bytes to check if Roon wrapped PCM in WAV (RIFF) or AIFF (FORM)
                in.mark(64);
                byte[] magic = new byte[12];
                int mRead = readFullyQuiet(in, magic, 0, 12);
                int actualRate = sampleRate;
                int actualBits = bitDepth;
                int actualCh = channels;
                boolean actualBE = bigEndian;

                if (mRead == 12 && magic[0] == 'R' && magic[1] == 'I' && magic[2] == 'F' && magic[3] == 'F'
                        && magic[8] == 'W' && magic[9] == 'A' && magic[10] == 'V' && magic[11] == 'E') {
                    // Parse WAV header chunks until 'data'
                    int[] wavInfo = parseWavChunks(in);
                    if (wavInfo != null) {
                        actualCh = wavInfo[0];
                        actualRate = wavInfo[1];
                        actualBits = wavInfo[2];
                        actualBE = false;
                        log("检测到 WAV 封装头: " + actualRate + "Hz / " + actualBits + "bit / " + actualCh + "ch");
                    }
                } else {
                    in.reset();
                }

                if (myStop.get()) return;
                if (!player.open(actualRate, actualCh, actualBits)) {
                    if (!myStop.get()) sendSTAT("STMn", 0);
                    return;
                }
                sendSTAT("STMs", 0); // track started
                setStatus((player.isOffloaded() ? "Bit-Perfect 源码直通" : "系统混音") + " · "
                        + (actualRate / 1000.0f) + "kHz / " + actualBits + "bit");

                int bytesPerSample = Math.max(1, actualBits / 8);
                int srcFrameBytes = bytesPerSample * actualCh;
                int framesPerChunk = 2048;
                byte[] srcBuf = new byte[framesPerChunk * srcFrameBytes];
                byte[] dstBuf = new byte[framesPerChunk * actualCh * 4]; // PCM_32BIT LE

                int leftover = 0;
                while (!myStop.get() && running.get()) {
                    int n = in.read(srcBuf, leftover, srcBuf.length - leftover);
                    if (n < 0) break;
                    bytesReceived += n;
                    int total = leftover + n;
                    int completeFrames = total / srcFrameBytes;
                    if (completeFrames == 0) {
                        leftover = total;
                        continue;
                    }
                    int usedBytes = completeFrames * srcFrameBytes;
                    int dstBytes = convertToPcm32LE(srcBuf, completeFrames * actualCh, actualBits, actualBE, dstBuf);
                    int written = player.writePcm32(dstBuf, 0, dstBytes);
                    if (written < 0) break;

                    leftover = total - usedBytes;
                    if (leftover > 0) {
                        System.arraycopy(srcBuf, usedBytes, srcBuf, 0, leftover);
                    }
                }

                if (!myStop.get() && running.get()) {
                    sendSTAT("STMd", 0); // decode finished
                    sendSTAT("STMu", 0); // playback finished / underrun -> tells Roon to start next track
                }
            } catch (Throwable t) {
                if (!myStop.get() && running.get()) {
                    log("音频流中断: " + t.getMessage());
                }
            } finally {
                try {
                    if (sock != null) sock.close();
                } catch (Throwable ignored) {
                }
            }
        }, "SlimProtoStream");
        streamThread.start();
    }

    private void stopStream() {
        currentStreamStop.set(true);
        Socket s = streamSocket;
        streamSocket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
        player.close();
        Thread t = streamThread;
        streamThread = null;
        if (t != null) {
            t.interrupt();
            try {
                t.join(300);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private void closeControlSocket() {
        synchronized (sendLock) {
            controlOut = null;
        }
        if (controlSocket != null) {
            try {
                controlSocket.close();
            } catch (Throwable ignored) {
            }
            controlSocket = null;
        }
    }

    private boolean skipHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int prev3 = 0, prev2 = 0, prev1 = 0;
        int b;
        int count = 0;
        while ((b = in.read()) != -1 && count < 8192) {
            baos.write(b);
            count++;
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
                String hdr = baos.toString("US-ASCII");
                return hdr.startsWith("HTTP/");
            }
            prev3 = prev2;
            prev2 = prev1;
            prev1 = b;
        }
        return false;
    }

    private int readFullyQuiet(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, off + total, len - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private int[] parseWavChunks(InputStream in) throws IOException {
        int channels = 2, rate = 44100, bits = 16;
        byte[] chunkHdr = new byte[8];
        for (int i = 0; i < 16; i++) {
            if (readFullyQuiet(in, chunkHdr, 0, 8) < 8) return null;
            String id = new String(chunkHdr, 0, 4, StandardCharsets.US_ASCII);
            int size = ByteBuffer.wrap(chunkHdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if ("fmt ".equals(id) && size >= 16) {
                byte[] fmt = new byte[size];
                if (readFullyQuiet(in, fmt, 0, size) < size) return null;
                ByteBuffer bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN);
                bb.getShort(); // audioFormat
                channels = bb.getShort() & 0xFFFF;
                rate = bb.getInt();
                bb.getInt(); // byteRate
                bb.getShort(); // blockAlign
                bits = bb.getShort() & 0xFFFF;
            } else if ("data".equals(id)) {
                return new int[]{channels, rate, bits};
            } else {
                long skip = size;
                while (skip > 0) {
                    long s = in.skip(skip);
                    if (s <= 0) break;
                    skip -= s;
                }
            }
        }
        return null;
    }

    /**
     * Bit-exact zero-padded conversion to 32-bit signed Little-Endian PCM.
     */
    private int convertToPcm32LE(byte[] src, int totalSamples, int bitDepth, boolean bigEndian, byte[] dst) {
        int sIdx = 0;
        int dIdx = 0;
        if (bitDepth == 16) {
            if (bigEndian) {
                for (int i = 0; i < totalSamples; i++) {
                    dst[dIdx++] = 0;
                    dst[dIdx++] = 0;
                    dst[dIdx++] = src[sIdx + 1];
                    dst[dIdx++] = src[sIdx];
                    sIdx += 2;
                }
            } else {
                for (int i = 0; i < totalSamples; i++) {
                    dst[dIdx++] = 0;
                    dst[dIdx++] = 0;
                    dst[dIdx++] = src[sIdx++];
                    dst[dIdx++] = src[sIdx++];
                }
            }
        } else if (bitDepth == 24) {
            if (bigEndian) {
                for (int i = 0; i < totalSamples; i++) {
                    dst[dIdx++] = 0;
                    dst[dIdx++] = src[sIdx + 2];
                    dst[dIdx++] = src[sIdx + 1];
                    dst[dIdx++] = src[sIdx];
                    sIdx += 3;
                }
            } else {
                for (int i = 0; i < totalSamples; i++) {
                    dst[dIdx++] = 0;
                    dst[dIdx++] = src[sIdx++];
                    dst[dIdx++] = src[sIdx++];
                    dst[dIdx++] = src[sIdx++];
                }
            }
        } else if (bitDepth == 32) {
            if (bigEndian) {
                for (int i = 0; i < totalSamples; i++) {
                    dst[dIdx++] = src[sIdx + 3];
                    dst[dIdx++] = src[sIdx + 2];
                    dst[dIdx++] = src[sIdx + 1];
                    dst[dIdx++] = src[sIdx];
                    sIdx += 4;
                }
            } else {
                System.arraycopy(src, 0, dst, 0, totalSamples * 4);
                dIdx = totalSamples * 4;
            }
        }
        return dIdx;
    }

    private void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        if (callback != null) callback.onLog(msg);
    }

    private void setStatus(String status) {
        if (callback != null) callback.onStatusChanged(status);
    }
}
