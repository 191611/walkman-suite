package com.walkman.cdplayer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-Java RFC 9639 Lossless FLAC Encoder (44.1kHz, 16-bit, Stereo) with native
 * VORBIS_COMMENT metadata (TITLE, ARTIST, ALBUM, TRACKNUMBER, DISCNUMBER, DATE)
 * and METADATA_BLOCK_PICTURE (embedded Baseline JPEG cover art) for 100% native
 * Sony Walkman W.Music cover & multi-disc display.
 *
 * Uses Fixed LPC predictors (orders 0..4) + Rice entropy coding + automatic CONSTANT/VERBATIM
 * fallback, CRC-8 frame headers, and CRC-16 frame footers. 100% bit-for-bit lossless.
 */
public class FlacEncoder {

    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNELS = 2;
    private static final int BITS_PER_SAMPLE = 16;
    private static final int BLOCK_SIZE = 4096;

    private final OutputStream out;
    private final int[] leftBuf = new int[BLOCK_SIZE];
    private final int[] rightBuf = new int[BLOCK_SIZE];
    private int bufferedSamples = 0;
    private long frameNumber = 0;

    private final int[][] predRes = new int[5][BLOCK_SIZE];
    private final BitWriter bw = new BitWriter();

    public FlacEncoder(OutputStream out, long totalSamplesPerChannel,
                       Map<String, String> tags, byte[] coverJpeg, int coverW, int coverH) throws IOException {
        this.out = out;
        writeHeaders(totalSamplesPerChannel, tags, coverJpeg, coverW, coverH);
    }

    private void writeHeaders(long totalSamples, Map<String, String> tags,
                              byte[] coverJpeg, int coverW, int coverH) throws IOException {
        // 1. "fLaC" magic
        out.write(new byte[]{'f', 'L', 'a', 'C'});

        boolean hasPicture = (coverJpeg != null && coverJpeg.length > 0);
        boolean hasVorbis = (tags != null && !tags.isEmpty());

        // 2. STREAMINFO (type 0, 34 bytes)
        byte[] si = new byte[34];
        // min/max block size = 4096 (0x1000)
        si[0] = (byte) ((BLOCK_SIZE >> 8) & 0xFF);
        si[1] = (byte) (BLOCK_SIZE & 0xFF);
        si[2] = (byte) ((BLOCK_SIZE >> 8) & 0xFF);
        si[3] = (byte) (BLOCK_SIZE & 0xFF);
        // min/max frame size = 0 (bytes 4..9)
        // sample_rate (20 bits) | (channels-1) (3 bits) | (bps-1) (5 bits) | total_samples (36 bits)
        long packed = ((long) SAMPLE_RATE << 44)
                | ((long) (CHANNELS - 1) << 41)
                | ((long) (BITS_PER_SAMPLE - 1) << 36)
                | (totalSamples & 0xFFFFFFFFFL);
        for (int i = 0; i < 8; i++) {
            si[10 + i] = (byte) ((packed >> (56 - i * 8)) & 0xFF);
        }
        // bytes 18..33: MD5 (0 = unset, valid per RFC 9639)
        writeMetadataBlock(0, !hasVorbis && !hasPicture, si);

        // 3. VORBIS_COMMENT (type 4)
        if (hasVorbis) {
            byte[] vc = buildVorbisComment(tags);
            writeMetadataBlock(4, !hasPicture, vc);
        }

        // 4. PICTURE (type 6)
        if (hasPicture) {
            byte[] pic = buildPictureBlock(coverJpeg, coverW, coverH);
            writeMetadataBlock(6, true, pic);
        }
    }

    private void writeMetadataBlock(int type, boolean isLast, byte[] data) throws IOException {
        int headerByte = (isLast ? 0x80 : 0x00) | (type & 0x7F);
        int len = data.length;
        out.write(headerByte);
        out.write((len >> 16) & 0xFF);
        out.write((len >> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(data);
    }

    private byte[] buildVorbisComment(Map<String, String> tags) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] vendor = "WalkmanCD FLAC".getBytes(StandardCharsets.UTF_8);
        writeLeInt(baos, vendor.length);
        baos.write(vendor);

        Map<String, String> clean = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : tags.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                clean.put(e.getKey(), e.getValue());
            }
        }
        writeLeInt(baos, clean.size());
        for (Map.Entry<String, String> e : clean.entrySet()) {
            byte[] kv = (e.getKey() + "=" + e.getValue()).getBytes(StandardCharsets.UTF_8);
            writeLeInt(baos, kv.length);
            baos.write(kv);
        }
        return baos.toByteArray();
    }

    private byte[] buildPictureBlock(byte[] jpeg, int width, int height) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64 + jpeg.length);
        byte[] mime = "image/jpeg".getBytes(StandardCharsets.US_ASCII);
        writeBeInt(baos, 3); // Cover (front)
        writeBeInt(baos, mime.length);
        baos.write(mime);
        writeBeInt(baos, 0); // empty description
        writeBeInt(baos, Math.max(0, width));
        writeBeInt(baos, Math.max(0, height));
        writeBeInt(baos, 24); // color depth
        writeBeInt(baos, 0);  // non-indexed
        writeBeInt(baos, jpeg.length);
        baos.write(jpeg);
        return baos.toByteArray();
    }

    /**
     * Feeds raw CDDA 16-bit signed little-endian stereo PCM bytes (must be a multiple of 4 bytes).
     */
    public void writePcm16(byte[] pcm, int offset, int length) throws IOException {
        int end = offset + (length & ~3);
        int pos = offset;
        while (pos < end) {
            int l = (pcm[pos] & 0xFF) | (pcm[pos + 1] << 8);
            int r = (pcm[pos + 2] & 0xFF) | (pcm[pos + 3] << 8);
            pos += 4;
            leftBuf[bufferedSamples] = l;
            rightBuf[bufferedSamples] = r;
            bufferedSamples++;
            if (bufferedSamples == BLOCK_SIZE) {
                encodeFrame(BLOCK_SIZE);
                bufferedSamples = 0;
            }
        }
    }

    public void finish() throws IOException {
        if (bufferedSamples > 0) {
            encodeFrame(bufferedSamples);
            bufferedSamples = 0;
        }
        out.flush();
    }

    private void encodeFrame(int bs) throws IOException {
        bw.reset();

        // 1. Frame header
        bw.writeBits(0xFFF8, 16); // sync (14b) + reserved(0) + fixed blocksize(0)
        int bsCode = (bs == 4096) ? 12 : 7; // 12 => 4096, 7 => 16-bit (bs-1) at end of header
        int srCode = 9; // 44.1 kHz
        bw.writeBits((bsCode << 4) | srCode, 8);
        bw.writeBits(0x18, 8); // independent stereo (1 << 4) | 16-bit (4 << 1) | reserved (0)
        writeUtf8Long(bw, frameNumber++);
        if (bsCode == 7) {
            bw.writeBits(bs - 1, 16);
        }
        int crc8 = computeCrc8(bw.buf, 0, bw.bytePos);
        bw.writeBits(crc8, 8);

        // 2. Subframes (Left, Right)
        encodeSubframe(leftBuf, bs);
        encodeSubframe(rightBuf, bs);

        // 3. Zero-pad to byte boundary + CRC-16
        bw.alignToByte();
        int crc16 = computeCrc16(bw.buf, 0, bw.bytePos);
        bw.writeBits(crc16, 16);

        out.write(bw.buf, 0, bw.bytePos);
    }

    private void encodeSubframe(int[] samples, int bs) {
        // Check CONSTANT subframe (e.g. digital silence)
        boolean allSame = true;
        int first = samples[0];
        for (int i = 1; i < bs; i++) {
            if (samples[i] != first) {
                allSame = false;
                break;
            }
        }
        if (allSame) {
            bw.writeBits(0x00, 8); // pad(0) + CONSTANT(000000) + no wasted(0)
            bw.writeBits(first & 0xFFFF, 16);
            return;
        }

        // For tiny trailing blocks, use VERBATIM directly
        if (bs <= 8) {
            writeVerbatimSubframe(samples, bs);
            return;
        }

        // Evaluate Fixed LPC predictor orders 0..4
        int bestOrder = 0;
        long bestAbsSum = Long.MAX_VALUE;
        for (int order = 0; order <= 4; order++) {
            int[] res = predRes[order];
            long absSum = 0;
            for (int i = order; i < bs; i++) {
                int r;
                switch (order) {
                    case 0:
                        r = samples[i];
                        break;
                    case 1:
                        r = samples[i] - samples[i - 1];
                        break;
                    case 2:
                        r = samples[i] - 2 * samples[i - 1] + samples[i - 2];
                        break;
                    case 3:
                        r = samples[i] - 3 * samples[i - 1] + 3 * samples[i - 2] - samples[i - 3];
                        break;
                    default:
                        r = samples[i] - 4 * samples[i - 1] + 6 * samples[i - 2] - 4 * samples[i - 3] + samples[i - 4];
                        break;
                }
                res[i] = r;
                absSum += (r >= 0) ? r : -(long) r;
            }
            if (absSum < bestAbsSum) {
                bestAbsSum = absSum;
                bestOrder = order;
            }
        }

        int[] res = predRes[bestOrder];
        int resCount = bs - bestOrder;
        int bestP = 0;
        long bestBits = Long.MAX_VALUE;

        // Find optimal 4-bit Rice parameter p in [0..14]
        for (int p = 0; p <= 14; p++) {
            long bits = (long) bestOrder * 16 + 2 + 4 + 4; // warm-up + method + partOrder + riceParam
            boolean overflow = false;
            for (int i = bestOrder; i < bs; i++) {
                int r = res[i];
                long u = (r >= 0) ? ((long) r << 1) : ((((long) -r) << 1) - 1L);
                long q = u >>> p;
                if (q > 4096) { // guard against pathological unary length
                    overflow = true;
                    break;
                }
                bits += q + 1 + p;
            }
            if (!overflow && bits < bestBits) {
                bestBits = bits;
                bestP = p;
            }
        }

        // If Rice-coded FIXED is not smaller than VERBATIM, emit VERBATIM
        if (bestBits >= (long) bs * 16) {
            writeVerbatimSubframe(samples, bs);
            return;
        }

        // Emit FIXED subframe header: pad(0) + (001000 | order) (6b) + no wasted(0)
        int sfHeader = ((0x08 | bestOrder) << 1);
        bw.writeBits(sfHeader, 8);
        for (int i = 0; i < bestOrder; i++) {
            bw.writeBits(samples[i] & 0xFFFF, 16);
        }

        // Residual coding: method 00 (4-bit Rice), partition order 0000 (1 partition), Rice param (4b)
        bw.writeBits(0, 2);
        bw.writeBits(0, 4);
        bw.writeBits(bestP, 4);

        int mask = (1 << bestP) - 1;
        for (int i = bestOrder; i < bs; i++) {
            int r = res[i];
            long u = (r >= 0) ? ((long) r << 1) : ((((long) -r) << 1) - 1L);
            int q = (int) (u >>> bestP);
            bw.writeUnary(q);
            if (bestP > 0) {
                bw.writeBits((int) (u & mask), bestP);
            }
        }
    }

    private void writeVerbatimSubframe(int[] samples, int bs) {
        bw.writeBits(0x02, 8); // pad(0) + VERBATIM(000001) + no wasted(0)
        for (int i = 0; i < bs; i++) {
            bw.writeBits(samples[i] & 0xFFFF, 16);
        }
    }

    private static void writeUtf8Long(BitWriter bw, long v) {
        if (v < 0x80) {
            bw.writeBits((int) v, 8);
        } else if (v < 0x800) {
            bw.writeBits((int) (0xC0 | (v >> 6)), 8);
            bw.writeBits((int) (0x80 | (v & 0x3F)), 8);
        } else if (v < 0x10000) {
            bw.writeBits((int) (0xE0 | (v >> 12)), 8);
            bw.writeBits((int) (0x80 | ((v >> 6) & 0x3F)), 8);
            bw.writeBits((int) (0x80 | (v & 0x3F)), 8);
        } else {
            bw.writeBits((int) (0xF0 | (v >> 18)), 8);
            bw.writeBits((int) (0x80 | ((v >> 12) & 0x3F)), 8);
            bw.writeBits((int) (0x80 | ((v >> 6) & 0x3F)), 8);
            bw.writeBits((int) (0x80 | (v & 0x3F)), 8);
        }
    }

    private static int computeCrc8(byte[] data, int off, int len) {
        int crc = 0;
        for (int i = off; i < off + len; i++) {
            crc ^= (data[i] & 0xFF);
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x80) != 0) ? ((crc << 1) ^ 0x07) : (crc << 1);
                crc &= 0xFF;
            }
        }
        return crc;
    }

    private static int computeCrc16(byte[] data, int off, int len) {
        int crc = 0;
        for (int i = off; i < off + len; i++) {
            crc ^= ((data[i] & 0xFF) << 8);
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x8000) != 0) ? ((crc << 1) ^ 0x8005) : (crc << 1);
                crc &= 0xFFFF;
            }
        }
        return crc;
    }

    private static void writeLeInt(OutputStream out, int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }

    private static void writeBeInt(OutputStream out, int v) throws IOException {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static class BitWriter {
        byte[] buf = new byte[BLOCK_SIZE * 6];
        int bytePos = 0;
        int curByte = 0;
        int bitCount = 0;

        void reset() {
            bytePos = 0;
            curByte = 0;
            bitCount = 0;
        }

        private void ensureCapacity(int extraBytes) {
            if (bytePos + extraBytes >= buf.length) {
                byte[] next = new byte[Math.max(buf.length * 2, bytePos + extraBytes + 1024)];
                System.arraycopy(buf, 0, next, 0, bytePos);
                buf = next;
            }
        }

        void writeBits(int val, int nBits) {
            ensureCapacity(8);
            for (int i = nBits - 1; i >= 0; i--) {
                curByte = (curByte << 1) | ((val >>> i) & 1);
                bitCount++;
                if (bitCount == 8) {
                    buf[bytePos++] = (byte) curByte;
                    curByte = 0;
                    bitCount = 0;
                }
            }
        }

        void writeUnary(int zeros) {
            ensureCapacity((zeros / 8) + 4);
            while (zeros > 0) {
                int space = 8 - bitCount;
                if (zeros >= space) {
                    curByte <<= space;
                    buf[bytePos++] = (byte) curByte;
                    curByte = 0;
                    bitCount = 0;
                    zeros -= space;
                } else {
                    curByte <<= zeros;
                    bitCount += zeros;
                    zeros = 0;
                }
            }
            // Terminating '1' bit
            curByte = (curByte << 1) | 1;
            bitCount++;
            if (bitCount == 8) {
                buf[bytePos++] = (byte) curByte;
                curByte = 0;
                bitCount = 0;
            }
        }

        void alignToByte() {
            if (bitCount > 0) {
                ensureCapacity(2);
                curByte <<= (8 - bitCount);
                buf[bytePos++] = (byte) curByte;
                curByte = 0;
                bitCount = 0;
            }
        }
    }
}
