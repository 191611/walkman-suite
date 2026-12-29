package com.walkman.roonbridge;

import android.media.AudioAttributes;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Feeds raw DSD bytes (unpacked from DoP) as a virtual DSDIFF (.dff) stream into Android's
 * native MediaPlayer (mediaserver C++ QCOM Extractor + NuPlayer), completely bypassing Java
 * AudioTrack's "Bad audio format 31" check and routing straight to Walkman's hardware
 * AUDIO_FORMAT_DSD (0x1a000000) OFFLOAD output!
 */
public class DsdMediaPlayerSink {

    private static final String TAG = "DsdMediaPlayerSink";
    private static final int HEADER_LEN = 130;
    private static final long VIRTUAL_DATA_SIZE = 2_000_000_000L; // ~47 min DSD64
    private static final int RING_SIZE = 512 * 1024;
    private static final int INITIAL_CACHE_SIZE = 64 * 1024;

    public interface Listener {
        void onLog(String msg);
    }

    private final Listener listener;
    private final int dsdSampleRate;
    private final byte[] dffHeader;

    private final byte[] ring = new byte[RING_SIZE];
    private int ringHead = 0; // read pos
    private int ringTail = 0; // write pos
    private int ringCount = 0;

    private final byte[] initialCache = new byte[INITIAL_CACHE_SIZE];
    private int initialCacheLen = 0;

    private long streamCursor = HEADER_LEN;
    private volatile boolean closed = false;
    private volatile boolean eof = false;
    private volatile boolean paused = false;

    private MediaPlayer mediaPlayer;
    private Thread starterThread;

    public DsdMediaPlayerSink(int dsdSampleRate, Listener listener) {
        this.dsdSampleRate = dsdSampleRate;
        this.listener = listener;
        this.dffHeader = buildDffHeader(dsdSampleRate, VIRTUAL_DATA_SIZE);
    }

    /**
     * Builds a standard 130-byte DSDIFF 1.5 (.dff) header for 2-channel uncompressed DSD.
     * Byte layout of DFF DSD payload is stereo byte-interleaved MSB-first: L0, R0, L1, R1...
     */
    private static byte[] buildDffHeader(int sampleRate, long dataSize) {
        ByteBuffer bb = ByteBuffer.allocate(HEADER_LEN).order(ByteOrder.BIG_ENDIAN);
        long propPayloadSize = 74; // SND(4) + FS(16) + CHNL(22) + CMPR(32)
        long frm8PayloadSize = 4 + 16 + (12 + propPayloadSize) + (12 + dataSize);

        // FRM8 chunk (16 bytes)
        bb.put("FRM8".getBytes(StandardCharsets.US_ASCII));
        bb.putLong(frm8PayloadSize);
        bb.put("DSD ".getBytes(StandardCharsets.US_ASCII));

        // FVER chunk (16 bytes): version 1.5.0.0
        bb.put("FVER".getBytes(StandardCharsets.US_ASCII));
        bb.putLong(4L);
        bb.putInt(0x01050000);

        // PROP chunk (12 + 74 = 86 bytes)
        bb.put("PROP".getBytes(StandardCharsets.US_ASCII));
        bb.putLong(propPayloadSize);
        bb.put("SND ".getBytes(StandardCharsets.US_ASCII));

        // FS sub-chunk (16 bytes)
        bb.put("FS  ".getBytes(StandardCharsets.US_ASCII));
        bb.putLong(4L);
        bb.putInt(sampleRate);

        // CHNL sub-chunk (22 bytes)
        bb.put("CHNL".getBytes(StandardCharsets.US_ASCII));
        bb.putLong(10L);
        bb.putShort((short) 2);
        bb.put("SLFT".getBytes(StandardCharsets.US_ASCII));
        bb.put("SRGT".getBytes(StandardCharsets.US_ASCII));

        // CMPR sub-chunk (32 bytes)
        bb.put("CMPR".getBytes(StandardCharsets.US_ASCII));
        bb.putLong(20L);
        bb.put("DSD ".getBytes(StandardCharsets.US_ASCII));
        bb.put((byte) 14);
        bb.put("not compressed".getBytes(StandardCharsets.US_ASCII));
        bb.put((byte) 0); // pad to even

        // DSD data chunk header (12 bytes)
        bb.put("DSD ".getBytes(StandardCharsets.US_ASCII));
        bb.putLong(dataSize);

        return bb.array();
    }

    public void start() {
        starterThread = new Thread(() -> {
            try {
                MediaPlayer mp = new MediaPlayer();
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build());
                mp.setOnErrorListener((p, what, extra) -> {
                    log("DSD MediaPlayer 错误: what=" + what + ", extra=" + extra);
                    return true;
                });
                mp.setDataSource(new DffDataSource());
                synchronized (this) {
                    if (closed) {
                        mp.release();
                        return;
                    }
                    this.mediaPlayer = mp;
                }
                log("正在通过原生 MediaPlayer 启动 DSD (" + dsdSampleRate + "Hz)...");
                mp.prepare();
                if (!closed && !paused) {
                    mp.start();
                    log("原生 DSD 硬件播放已启动! (" + dsdSampleRate + "Hz)");
                }
            } catch (Throwable t) {
                if (!closed) {
                    log("DSD MediaPlayer 启动失败: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                }
            }
        }, "DsdPlayerStarter");
        starterThread.start();
    }

    public int write(byte[] data, int offset, int length) {
        int written = 0;
        while (written < length && !closed) {
            synchronized (this) {
                while (ringCount == RING_SIZE && !closed) {
                    try {
                        wait(50);
                    } catch (InterruptedException e) {
                        return -1;
                    }
                }
                if (closed) return -1;

                int space = RING_SIZE - ringCount;
                int toCopy = Math.min(space, length - written);

                // Cache first 64KB in case QCOM Extractor probes and rewinds to byte 130
                if (initialCacheLen < INITIAL_CACHE_SIZE) {
                    int cacheCopy = Math.min(INITIAL_CACHE_SIZE - initialCacheLen, toCopy);
                    System.arraycopy(data, offset + written, initialCache, initialCacheLen, cacheCopy);
                    initialCacheLen += cacheCopy;
                }

                int firstPart = Math.min(toCopy, RING_SIZE - ringTail);
                System.arraycopy(data, offset + written, ring, ringTail, firstPart);
                if (toCopy > firstPart) {
                    System.arraycopy(data, offset + written + firstPart, ring, 0, toCopy - firstPart);
                }
                ringTail = (ringTail + toCopy) % RING_SIZE;
                ringCount += toCopy;
                written += toCopy;
                notifyAll();
            }
        }
        return written;
    }

    public synchronized void pause() {
        paused = true;
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.pause();
            } catch (Throwable ignored) {
            }
        }
    }

    public synchronized void resume() {
        paused = false;
        if (mediaPlayer != null) {
            try {
                mediaPlayer.start();
            } catch (Throwable ignored) {
            }
        }
    }

    public long getElapsedMs() {
        MediaPlayer mp;
        synchronized (this) {
            mp = this.mediaPlayer;
        }
        if (mp != null) {
            try {
                int pos = mp.getCurrentPosition();
                if (pos >= 0) return pos;
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    public void close() {
        MediaPlayer mp;
        synchronized (this) {
            closed = true;
            eof = true;
            mp = this.mediaPlayer;
            this.mediaPlayer = null;
            notifyAll();
        }
        if (mp != null) {
            try {
                mp.stop();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        }
        if (starterThread != null) {
            starterThread.interrupt();
            starterThread = null;
        }
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        if (listener != null) listener.onLog(msg);
    }

    private class DffDataSource extends MediaDataSource {
        @Override
        public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            if (closed || size <= 0) return -1;

            // 1. Reads within 130-byte DFF header
            if (position < HEADER_LEN) {
                int avail = (int) Math.min(size, HEADER_LEN - position);
                System.arraycopy(dffHeader, (int) position, buffer, offset, avail);
                return avail;
            }

            // 2. Handle reads in DSD audio payload
            synchronized (DsdMediaPlayerSink.this) {
                // Only treat far-end probes (e.g., ID3 tag probe near end of virtual file) as EOF
                if (position > HEADER_LEN + (VIRTUAL_DATA_SIZE / 2)) {
                    return -1;
                }

                long dataOffset = position - HEADER_LEN;

                // Small probe/rewind within initial 64KB cache
                if (position < streamCursor && dataOffset < initialCacheLen) {
                    int avail = (int) Math.min(size, initialCacheLen - dataOffset);
                    System.arraycopy(initialCache, (int) dataOffset, buffer, offset, avail);
                    return avail;
                }

                // Wait for data in ring buffer
                while (ringCount == 0 && !closed && !eof) {
                    try {
                        DsdMediaPlayerSink.this.wait(50);
                    } catch (InterruptedException e) {
                        return -1;
                    }
                }
                if (ringCount == 0) return -1;

                // If extractor jumped slightly ahead of streamCursor, advance cursor smoothly
                if (position > streamCursor) {
                    long skip = Math.min(position - streamCursor, ringCount);
                    ringHead = (int) ((ringHead + skip) % RING_SIZE);
                    ringCount -= (int) skip;
                    streamCursor += skip;
                    DsdMediaPlayerSink.this.notifyAll();
                    if (ringCount == 0) {
                        while (ringCount == 0 && !closed && !eof) {
                            try {
                                DsdMediaPlayerSink.this.wait(50);
                            } catch (InterruptedException e) {
                                return -1;
                            }
                        }
                        if (ringCount == 0) return -1;
                    }
                }

                int toRead = Math.min(size, ringCount);
                int firstPart = Math.min(toRead, RING_SIZE - ringHead);
                System.arraycopy(ring, ringHead, buffer, offset, firstPart);
                if (toRead > firstPart) {
                    System.arraycopy(ring, 0, buffer, offset + firstPart, toRead - firstPart);
                }
                ringHead = (ringHead + toRead) % RING_SIZE;
                ringCount -= toRead;
                streamCursor += toRead;
                DsdMediaPlayerSink.this.notifyAll();
                return toRead;
            }
        }

        @Override
        public long getSize() {
            return HEADER_LEN + VIRTUAL_DATA_SIZE;
        }

        @Override
        public void close() {
            // Managed by DsdMediaPlayerSink.close()
        }
    }
}
