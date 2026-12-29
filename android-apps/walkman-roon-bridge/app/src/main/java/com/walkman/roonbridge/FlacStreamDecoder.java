package com.walkman.roonbridge;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Streaming FLAC decoder using Android's native MediaCodec ("audio/flac").
 * Parses fLaC + STREAMINFO, splits frames cleanly using sync code + CRC-8 verification,
 * decodes losslessly (preserving 24-bit via PCM_FLOAT/PCM_24/PCM_32), and feeds SonyOffloadPlayer.
 */
public class FlacStreamDecoder {

    private static final String TAG = "FlacStreamDecoder";

    public interface StreamCallback {
        void onStarted(int sampleRate, int bitDepth, int channels);
        void onBytesRead(int count);
        void onLog(String msg);
    }

    private static final int[] CRC8_TABLE = new int[256];
    private static final int[] CRC16_TABLE = new int[256];
    static {
        for (int i = 0; i < 256; i++) {
            int crc8 = i;
            for (int b = 0; b < 8; b++) {
                crc8 = ((crc8 & 0x80) != 0) ? ((crc8 << 1) ^ 0x07) & 0xFF : (crc8 << 1) & 0xFF;
            }
            CRC8_TABLE[i] = crc8;

            int crc16 = i << 8;
            for (int b = 0; b < 8; b++) {
                crc16 = ((crc16 & 0x8000) != 0) ? ((crc16 << 1) ^ 0x8005) & 0xFFFF : (crc16 << 1) & 0xFFFF;
            }
            CRC16_TABLE[i] = crc16;
        }
    }

    private static int crc8(byte[] data, int offset, int length) {
        int crc = 0;
        for (int i = 0; i < length; i++) {
            crc = CRC8_TABLE[(crc ^ (data[offset + i] & 0xFF)) & 0xFF];
        }
        return crc;
    }

    private static int crc16(byte[] data, int offset, int length) {
        int crc = 0;
        for (int i = 0; i < length; i++) {
            crc = ((crc << 8) ^ CRC16_TABLE[((crc >>> 8) ^ (data[offset + i] & 0xFF)) & 0xFF]) & 0xFFFF;
        }
        return crc;
    }

    public static boolean decodeAndPlay(InputStream in, SonyOffloadPlayer player,
                                        AtomicBoolean stopFlag, StreamCallback cb) throws IOException {
        // 1. Verify "fLaC" magic
        byte[] magic = new byte[4];
        if (readFully(in, magic, 0, 4) < 4 ||
                magic[0] != 'f' || magic[1] != 'L' || magic[2] != 'a' || magic[3] != 'C') {
            cb.onLog("FLAC 魔数校验失败");
            return false;
        }
        cb.onBytesRead(4);

        // 2. Read metadata blocks until isLast == 1
        byte[] streamInfo = null;
        boolean isLast = false;
        byte[] hdr = new byte[4];
        while (!isLast && !stopFlag.get()) {
            if (readFully(in, hdr, 0, 4) < 4) return false;
            cb.onBytesRead(4);
            isLast = (hdr[0] & 0x80) != 0;
            int blockType = hdr[0] & 0x7F;
            int blockLen = ((hdr[1] & 0xFF) << 16) | ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
            byte[] block = new byte[blockLen];
            if (readFully(in, block, 0, blockLen) < blockLen) return false;
            cb.onBytesRead(blockLen);
            if (blockType == 0 && blockLen >= 34) {
                streamInfo = block;
            }
        }

        if (streamInfo == null) {
            cb.onLog("未找到 FLAC STREAMINFO");
            return false;
        }

        // Parse STREAMINFO (bytes 10..17 contain sampleRate(20b), channels-1(3b), bps-1(5b), totalSamples(36b))
        int b10 = streamInfo[10] & 0xFF;
        int b11 = streamInfo[11] & 0xFF;
        int b12 = streamInfo[12] & 0xFF;
        int b13 = streamInfo[13] & 0xFF;
        int sampleRate = (b10 << 12) | (b11 << 4) | ((b12 >> 4) & 0x0F);
        int channels = ((b12 >> 1) & 0x07) + 1;
        int bitsPerSample = (((b12 & 0x01) << 4) | ((b13 >> 4) & 0x0F)) + 1;
        int maxFrameSize = ((streamInfo[7] & 0xFF) << 16) | ((streamInfo[8] & 0xFF) << 8) | (streamInfo[9] & 0xFF);

        cb.onLog("FLAC 解析: " + sampleRate + "Hz / " + bitsPerSample + "bit / " + channels + "ch");

        // Build csd-0 = "fLaC" + last STREAMINFO header (0x80, 0x00, 0x00, 0x22) + 34-byte STREAMINFO
        byte[] csd0 = new byte[42];
        csd0[0] = 'f'; csd0[1] = 'L'; csd0[2] = 'a'; csd0[3] = 'C';
        csd0[4] = (byte) 0x80; csd0[5] = 0x00; csd0[6] = 0x00; csd0[7] = 0x22;
        System.arraycopy(streamInfo, 0, csd0, 8, 34);

        // 3. Configure MediaCodec audio/flac
        MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC);
        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, sampleRate, channels);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(maxFrameSize * 2, 128 * 1024));
        if (bitsPerSample > 16) {
            // Request 32-bit float output so 24-bit FLAC is preserved bit-exact without 16-bit truncation
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT);
        }

        try {
            codec.configure(format, null, null, 0);
        } catch (Throwable t) {
            // Fallback without explicit KEY_PCM_ENCODING
            format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, sampleRate, channels);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0));
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(maxFrameSize * 2, 128 * 1024));
            codec.configure(format, null, null, 0);
        }
        codec.start();

        if (!player.open(sampleRate, channels, bitsPerSample)) {
            codec.stop();
            codec.release();
            return false;
        }
        cb.onStarted(sampleRate, bitsPerSample, channels);

        int outEncoding = AudioFormat.ENCODING_PCM_16BIT;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] pcm32Buf = new byte[65536];

        // 4. Streaming frame buffer (accumulate bytes, find next valid FLAC frame header, feed frame to codec)
        byte[] ring = new byte[512 * 1024];
        int ringLen = 0;
        boolean eof = false;
        boolean needMoreData = false;

        try {
            while (!stopFlag.get()) {
                // Fill ring buffer when below half OR explicitly needing more bytes to complete a large frame
                if (!eof && ringLen < ring.length && (ringLen < ring.length / 2 || needMoreData)) {
                    needMoreData = false;
                    int n = in.read(ring, ringLen, ring.length - ringLen);
                    if (n < 0) {
                        eof = true;
                    } else if (n > 0) {
                        ringLen += n;
                        cb.onBytesRead(n);
                    }
                }

                if (ringLen == 0 && eof) {
                    // Queue EOS
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    }
                    drainCodec(codec, info, player, outEncoding, pcm32Buf, true, stopFlag);
                    break;
                }

                // Locate next FLAC frame boundary starting after byte 2
                int frameEnd = findNextFlacFrame(ring, 2, ringLen);
                if (frameEnd < 0) {
                    if (eof) {
                        frameEnd = ringLen; // last frame
                    } else if (ringLen >= ring.length) {
                        frameEnd = ringLen; // safety flush
                    } else {
                        needMoreData = true;
                        continue; // must read more bytes on next iteration
                    }
                }

                // Feed [0 .. frameEnd) to MediaCodec
                int inIdx = codec.dequeueInputBuffer(20000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                    if (inBuf != null) {
                        inBuf.clear();
                        int toPut = Math.min(frameEnd, inBuf.capacity());
                        inBuf.put(ring, 0, toPut);
                        codec.queueInputBuffer(inIdx, 0, toPut, 0, 0);
                        int rem = ringLen - toPut;
                        if (rem > 0) {
                            System.arraycopy(ring, toPut, ring, 0, rem);
                        }
                        ringLen = rem;
                    }
                }

                // Drain decoded PCM output
                int updatedEnc = drainCodec(codec, info, player, outEncoding, pcm32Buf, false, stopFlag);
                if (updatedEnc != -1) {
                    if (updatedEnc != outEncoding) {
                        outEncoding = updatedEnc;
                        cb.onLog("FLAC 解码输出格式: encoding=" + encodingName(outEncoding));
                    }
                }
            }
        } finally {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
        }
        return true;
    }

    /**
     * Drains available output buffers from MediaCodec and writes PCM_32BIT LE into SonyOffloadPlayer.
     * Returns updated output encoding (or -1 if unchanged).
     */
    private static int drainCodec(MediaCodec codec, MediaCodec.BufferInfo info, SonyOffloadPlayer player,
                                  int currentEncoding, byte[] pcm32Buf, boolean waitEos, AtomicBoolean stopFlag) {
        int outEncoding = currentEncoding;
        while (!stopFlag.get()) {
            int outIdx = codec.dequeueOutputBuffer(info, waitEos ? 20000 : 0);
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat outFmt = codec.getOutputFormat();
                if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    outEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                } else {
                    outEncoding = AudioFormat.ENCODING_PCM_16BIT;
                }
                continue;
            } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!waitEos) break;
                break;
            } else if (outIdx >= 0) {
                if (info.size > 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        writeConvertedToPlayer(outBuf, info.size, outEncoding, player, pcm32Buf);
                    }
                }
                codec.releaseOutputBuffer(outIdx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }
        return outEncoding;
    }

    private static void writeConvertedToPlayer(ByteBuffer src, int size, int encoding,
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
                dst[d++] = 0;
                dst[d++] = 0;
                dst[d++] = lo;
                dst[d++] = hi;
            }
            player.writePcm32(dst, 0, outBytes);
        } else if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            int samples = size / 4;
            int outBytes = samples * 4;
            byte[] dst = (outBytes <= pcm32Buf.length) ? pcm32Buf : new byte[outBytes];
            ByteBuffer dstBB = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < samples; i++) {
                float f = src.getFloat();
                // Exact 24-bit integer recovery (c2.android.flac.decoder normalizes by 2^23 = 8388608.0)
                // Preserves DoP 0x05/0xFA markers and 16-bit DSD payloads bit-for-bit!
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
                dst[d++] = src.get();
                dst[d++] = src.get();
                dst[d++] = src.get();
            }
            player.writePcm32(dst, 0, outBytes);
        }
    }

    /**
     * Finds the next valid FLAC frame boundary in [start .. len) using:
     * 1) Sync code (0xFFF8 / 0xFFF9) matching first frame's blocking strategy
     * 2) Full header syntax check + header CRC-8 verification
     * 3) Preceding frame's 16-bit CRC-16 verification (poly 0x8005) at buf[i-2..i-1]
     * Eliminates false sync-code collisions inside high-bitrate audio payloads!
     */
    private static int findNextFlacFrame(byte[] buf, int start, int len) {
        int limit = len - 16;
        int firstSync1 = buf[1] & 0xFF;
        // Incremental CRC-16 over preceding frame bytes [0 .. i-2)
        int runningCrc16 = 0;
        int crcPos = 0;

        for (int i = start; i < limit; i++) {
            if ((buf[i] & 0xFF) == 0xFF && (buf[i + 1] & 0xFF) == firstSync1) {
                int b2 = buf[i + 2] & 0xFF;
                int b3 = buf[i + 3] & 0xFF;
                int bsCode = (b2 >> 4) & 0x0F;
                int srCode = b2 & 0x0F;
                int chCode = (b3 >> 4) & 0x0F;
                int ssCode = (b3 >> 1) & 0x07;
                int reserved = b3 & 0x01;
                if (bsCode == 0 || srCode == 0x0F || chCode > 10 || ssCode == 3 || ssCode == 7 || reserved != 0) {
                    continue;
                }
                // Parse UTF-8 coded frame/sample number starting at i + 4
                int pos = i + 4;
                int first = buf[pos] & 0xFF;
                int utfLen;
                if ((first & 0x80) == 0) utfLen = 1;
                else if ((first & 0xE0) == 0xC0) utfLen = 2;
                else if ((first & 0xF0) == 0xE0) utfLen = 3;
                else if ((first & 0xF8) == 0xF0) utfLen = 4;
                else if ((first & 0xFC) == 0xF8) utfLen = 5;
                else if ((first & 0xFE) == 0xFC) utfLen = 6;
                else if (first == 0xFE) utfLen = 7;
                else continue;

                pos += utfLen;
                if (bsCode == 6) pos += 1;
                else if (bsCode == 7) pos += 2;
                if (srCode == 12) pos += 1;
                else if (srCode == 13 || srCode == 14) pos += 2;

                if (pos >= len) return -1; // incomplete header, need more data
                int expectedCrc8 = buf[pos] & 0xFF;
                if (crc8(buf, i, pos - i) == expectedCrc8) {
                    // Advance running CRC-16 up to i - 2 and verify preceding frame's CRC-16 footer!
                    int targetCrcEnd = i - 2;
                    if (targetCrcEnd >= 6) {
                        while (crcPos < targetCrcEnd) {
                            runningCrc16 = ((runningCrc16 << 8) ^ CRC16_TABLE[((runningCrc16 >>> 8) ^ (buf[crcPos] & 0xFF)) & 0xFF]) & 0xFFFF;
                            crcPos++;
                        }
                        int footerCrc16 = ((buf[i - 2] & 0xFF) << 8) | (buf[i - 1] & 0xFF);
                        if (runningCrc16 == footerCrc16) {
                            return i;
                        }
                    }
                }
            }
        }
        return -1;
    }

    private static int readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, off + total, len - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static String encodingName(int enc) {
        switch (enc) {
            case AudioFormat.ENCODING_PCM_16BIT: return "PCM_16BIT";
            case AudioFormat.ENCODING_PCM_24BIT_PACKED: return "PCM_24BIT";
            case AudioFormat.ENCODING_PCM_32BIT: return "PCM_32BIT";
            case AudioFormat.ENCODING_PCM_FLOAT: return "PCM_FLOAT";
            default: return String.valueOf(enc);
        }
    }
}
