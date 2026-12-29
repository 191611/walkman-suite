package com.walkman.roonbridge;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Universal lossless/hi-res HTTP audio decoder for DLNA & QPlay streams.
 * - FLAC streams -> FlacStreamDecoder (bit-exact CRC-16 verified, up to 384kHz/24-bit)
 * - WAV streams  -> Direct zero-overhead PCM header parse + bit-exact PCM_32BIT
 * - MP3/AAC/ALAC/M4A/OGG -> Android native MediaExtractor + MediaCodec -> SonyOffloadPlayer (OFFLOAD)
 */
public class UniversalAudioDecoder {

    private static final String TAG = "UniversalDecoder";

    public interface Callback {
        void onLog(String msg);
        void onStarted(int sampleRate, int bitDepth, int durationSec);
        void onFinished();
    }

    public static void playUrl(String urlStr, SonyOffloadPlayer player, AtomicBoolean stopFlag,
                               long seekStartMs, Callback cb) {
        String lower = urlStr.toLowerCase();
        // Fast path: check if FLAC or WAV by magic header over HTTP
        HttpURLConnection probeConn = null;
        try {
            probeConn = (HttpURLConnection) new URL(urlStr).openConnection();
            probeConn.setConnectTimeout(6000);
            probeConn.setReadTimeout(10000);
            probeConn.setInstanceFollowRedirects(true);
            probeConn.setRequestProperty("User-Agent", "Walkman-DLNA/5.0");
            int code = probeConn.getResponseCode();
            if (code >= 200 && code < 300) {
                String ctype = probeConn.getContentType();
                String ctypeLower = (ctype != null) ? ctype.toLowerCase() : "";
                BufferedInputStream bis = new BufferedInputStream(probeConn.getInputStream(), 128 * 1024);
                bis.mark(64);
                byte[] magic = new byte[12];
                int mRead = readFullyQuiet(bis, magic, 0, 12);
                bis.reset();

                boolean isFlac = (mRead >= 4 && magic[0] == 'f' && magic[1] == 'L' && magic[2] == 'a' && magic[3] == 'C');
                boolean isWav = (mRead >= 12 && magic[0] == 'R' && magic[1] == 'I' && magic[2] == 'F' && magic[3] == 'F'
                        && magic[8] == 'W' && magic[9] == 'A' && magic[10] == 'V' && magic[11] == 'E');

                if (isFlac && seekStartMs <= 0) {
                    cb.onLog("DLNA 直通 FLAC 通道: " + shortUrl(urlStr));
                    boolean ok = FlacStreamDecoder.decodeAndPlay(bis, player, stopFlag, new FlacStreamDecoder.StreamCallback() {
                        @Override
                        public void onStarted(int sr, int bits, int ch) {
                            cb.onStarted(sr, bits, 0);
                        }

                        @Override
                        public void onBytesRead(int count) {
                        }

                        @Override
                        public void onLog(String msg) {
                            cb.onLog(msg);
                        }
                    });
                    if (ok && !stopFlag.get()) cb.onFinished();
                    return;
                }

                if (isWav && seekStartMs <= 0) {
                    cb.onLog("DLNA 直通 WAV 通道: " + shortUrl(urlStr));
                    playWavStream(bis, player, stopFlag, cb);
                    if (!stopFlag.get()) cb.onFinished();
                    return;
                }
            }
        } catch (Throwable t) {
            if (stopFlag.get()) return;
            cb.onLog("流式探测回退 MediaExtractor: " + t.getMessage());
        } finally {
            if (probeConn != null) {
                try {
                    probeConn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }

        if (stopFlag.get()) return;

        // General path: MediaExtractor + MediaCodec (handles MP3, AAC, M4A, ALAC, OGG, and seekable FLAC/WAV!)
        playViaMediaExtractor(urlStr, player, stopFlag, seekStartMs, cb);
    }

    private static void playWavStream(InputStream in, SonyOffloadPlayer player, AtomicBoolean stopFlag, Callback cb) throws IOException {
        byte[] riff = new byte[12];
        if (readFullyQuiet(in, riff, 0, 12) < 12) return;

        int channels = 2, sampleRate = 44100, bits = 16;
        byte[] chunkHdr = new byte[8];
        boolean foundData = false;
        long dataBytes = 0;
        for (int i = 0; i < 16; i++) {
            if (readFullyQuiet(in, chunkHdr, 0, 8) < 8) return;
            String id = new String(chunkHdr, 0, 4, StandardCharsets.US_ASCII);
            long size = ByteBuffer.wrap(chunkHdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
            if ("fmt ".equals(id) && size >= 16) {
                byte[] fmt = new byte[(int) size];
                if (readFullyQuiet(in, fmt, 0, fmt.length) < fmt.length) return;
                ByteBuffer bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN);
                bb.getShort(); // audioFormat
                channels = bb.getShort() & 0xFFFF;
                sampleRate = bb.getInt();
                bb.getInt();
                bb.getShort();
                bits = bb.getShort() & 0xFFFF;
            } else if ("data".equals(id)) {
                dataBytes = size;
                foundData = true;
                break;
            } else {
                long skip = size;
                while (skip > 0 && !stopFlag.get()) {
                    long s = in.skip(skip);
                    if (s <= 0) break;
                    skip -= s;
                }
            }
        }
        if (!foundData) return;

        int durationSec = (sampleRate > 0 && channels > 0 && bits > 0 && dataBytes > 0)
                ? (int) (dataBytes / (sampleRate * channels * (bits / 8L))) : 0;
        if (!player.open(sampleRate, channels, bits)) return;
        cb.onStarted(sampleRate, bits, durationSec);

        int bps = Math.max(1, bits / 8);
        int frameBytes = bps * channels;
        byte[] src = new byte[2048 * frameBytes];
        byte[] dst = new byte[2048 * channels * 4];
        int leftover = 0;
        while (!stopFlag.get()) {
            int n = in.read(src, leftover, src.length - leftover);
            if (n < 0) break;
            int total = leftover + n;
            int frames = total / frameBytes;
            if (frames == 0) {
                leftover = total;
                continue;
            }
            int used = frames * frameBytes;
            int totalSamples = frames * channels;
            int d = 0, s = 0;
            if (bits == 16) {
                for (int i = 0; i < totalSamples; i++) {
                    dst[d++] = 0; dst[d++] = 0;
                    dst[d++] = src[s++]; dst[d++] = src[s++];
                }
            } else if (bits == 24) {
                for (int i = 0; i < totalSamples; i++) {
                    dst[d++] = 0;
                    dst[d++] = src[s++]; dst[d++] = src[s++]; dst[d++] = src[s++];
                }
            } else if (bits == 32) {
                System.arraycopy(src, 0, dst, 0, totalSamples * 4);
                d = totalSamples * 4;
            }
            if (player.writePcm32(dst, 0, d) < 0) break;
            leftover = total - used;
            if (leftover > 0) System.arraycopy(src, used, src, 0, leftover);
        }
    }

    private static void playViaMediaExtractor(String urlStr, SonyOffloadPlayer player, AtomicBoolean stopFlag,
                                              long seekStartMs, Callback cb) {
        MediaExtractor extractor = null;
        MediaCodec codec = null;
        try {
            extractor = new MediaExtractor();
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", "Walkman-DLNA/5.0");
            extractor.setDataSource(urlStr, headers);

            int trackIdx = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIdx = i;
                    format = f;
                    break;
                }
            }
            if (trackIdx < 0 || format == null) {
                cb.onLog("DLNA 未找到音频轨: " + shortUrl(urlStr));
                return;
            }
            extractor.selectTrack(trackIdx);
            if (seekStartMs > 0) {
                extractor.seekTo(seekStartMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            }

            String mime = format.getString(MediaFormat.KEY_MIME);
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            long durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                    ? format.getLong(MediaFormat.KEY_DURATION) : 0L;
            int bitDepth = format.containsKey("bits-per-sample")
                    ? format.getInteger("bits-per-sample") : 16;

            cb.onLog("DLNA 解码 (" + mime + "): " + sampleRate + "Hz / " + bitDepth + "bit / " + channels + "ch");

            if (bitDepth > 16) {
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT);
            }

            codec = MediaCodec.createDecoderByType(mime);
            try {
                codec.configure(format, null, null, 0);
            } catch (Throwable t) {
                format.removeKey(MediaFormat.KEY_PCM_ENCODING);
                codec.configure(format, null, null, 0);
            }
            codec.start();

            if (!player.open(sampleRate, channels, bitDepth)) return;
            cb.onStarted(sampleRate, bitDepth, (int) (durationUs / 1_000_000L));

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int outEncoding = AudioFormat.ENCODING_PCM_16BIT;
            byte[] pcm32Buf = new byte[65536];
            boolean inputDone = false;

            while (!stopFlag.get()) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long pts = extractor.getSampleTime();
                                codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        outEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        int actualSr = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        if (actualSr != sampleRate && actualSr > 0) {
                            sampleRate = actualSr;
                            player.open(sampleRate, channels, bitDepth);
                            cb.onStarted(sampleRate, bitDepth, (int) (durationUs / 1_000_000L));
                        }
                    }
                } else if (outIdx >= 0) {
                    if (info.size > 0) {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            writeConverted(outBuf, info.size, outEncoding, player, pcm32Buf);
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                }
            }

            if (!stopFlag.get()) cb.onFinished();
        } catch (Throwable t) {
            if (!stopFlag.get()) {
                cb.onLog("DLNA 播放失败: " + t.getMessage());
            }
        } finally {
            try {
                if (codec != null) { codec.stop(); codec.release(); }
            } catch (Throwable ignored) {
            }
            try {
                if (extractor != null) extractor.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeConverted(ByteBuffer src, int size, int encoding,
                                       SonyOffloadPlayer player, byte[] pcm32Buf) {
        src.order(ByteOrder.LITTLE_ENDIAN);
        if (encoding == AudioFormat.ENCODING_PCM_32BIT) {
            byte[] tmp = (size <= pcm32Buf.length) ? pcm32Buf : new byte[size];
            src.get(tmp, 0, size);
            player.writePcm32(tmp, 0, size);
        } else if (encoding == AudioFormat.ENCODING_PCM_16BIT) {
            int samples = size / 2;
            int outBytes = samples * 4;
            byte[] dst = (outBytes <= pcm32Buf.length) ? pcm32Buf : new byte[outBytes];
            int d = 0;
            for (int i = 0; i < samples; i++) {
                byte lo = src.get();
                byte hi = src.get();
                dst[d++] = 0; dst[d++] = 0; dst[d++] = lo; dst[d++] = hi;
            }
            player.writePcm32(dst, 0, outBytes);
        } else if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            int samples = size / 4;
            int outBytes = samples * 4;
            byte[] dst = (outBytes <= pcm32Buf.length) ? pcm32Buf : new byte[outBytes];
            ByteBuffer dstBB = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < samples; i++) {
                float f = src.getFloat();
                long s24 = Math.round((double) f * 8388608.0);
                if (s24 > 8388607L) s24 = 8388607L;
                else if (s24 < -8388608L) s24 = -8388608L;
                dstBB.putInt((int) (s24 << 8));
            }
            player.writePcm32(dst, 0, outBytes);
        } else if (encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
            int samples = size / 3;
            int outBytes = samples * 4;
            byte[] dst = (outBytes <= pcm32Buf.length) ? pcm32Buf : new byte[outBytes];
            int d = 0;
            for (int i = 0; i < samples; i++) {
                dst[d++] = 0;
                dst[d++] = src.get(); dst[d++] = src.get(); dst[d++] = src.get();
            }
            player.writePcm32(dst, 0, outBytes);
        }
    }

    private static int readFullyQuiet(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, off + total, len - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static String shortUrl(String u) {
        if (u == null) return "";
        return (u.length() > 70) ? (u.substring(0, 70) + "...") : u;
    }
}
