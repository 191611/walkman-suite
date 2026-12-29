package com.walkman.roonbridge;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Parcel;
import android.util.Log;

import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sony Walkman Offload Bit-Perfect Audio Output Engine.
 * - Routes PCM (44.1kHz - 384kHz) directly into Walkman's "sony offload output" (PCM_32BIT).
 * - Automatically detects DoP (DSD over PCM: 0x05/0xFA markers in 176.4k/352.8k 24-bit PCM),
 *   unpacks the raw 1-bit DSD stream, and switches to Walkman's native hardware DSD offload (format=31).
 */
public class SonyOffloadPlayer {

    private static final String TAG = "RoonBridgeAudio";
    private static final int ENCODING_DSD = 31; // AUDIO_FORMAT_DSD (0x1a000000)
    private static final java.util.concurrent.ExecutorService CALLBACK_EXECUTOR =
            Executors.newSingleThreadExecutor();

    public interface Listener {
        void onAudioLog(String msg);
        void onFormatChanged(int sampleRate, int bitDepth, boolean offloaded, boolean isDsd);
    }

    private final Listener listener;
    private final AudioAttributes musicAttrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build();

    private final Object trackLock = new Object();
    private AudioTrack track;
    private DsdMediaPlayerSink dsdSink;
    private int currentSampleRate = 0;
    private int currentChannels = 2;
    private int currentSourceBits = 16;
    private boolean isOffloaded = false;
    private boolean isDsdMode = false;
    private boolean pendingDopCheck = false;
    private boolean fixedVolume = true;
    private float gain = 1.0f;

    private final AtomicBoolean closedFlag = new AtomicBoolean(true);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private volatile long totalFramesWritten = 0;
    private volatile long dsdBytesWritten = 0;
    private byte[] dsdOutBuf = new byte[32768];

    public SonyOffloadPlayer(Listener listener) {
        this.listener = listener;
    }

    public void setFixedVolume(boolean fixed) {
        this.fixedVolume = fixed;
        applyVolume();
    }

    public void setSoftwareGain(float newGain) {
        this.gain = Math.max(0f, Math.min(1f, newGain));
        applyVolume();
    }

    private void applyVolume() {
        synchronized (trackLock) {
            if (track != null && !isDsdMode) {
                try {
                    track.setVolume(fixedVolume ? 1.0f : gain);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public boolean open(int sampleRate, int channels, int sourceBitDepth) {
        close();
        synchronized (trackLock) {
            if (sampleRate <= 0) sampleRate = 44100;
            if (channels <= 0) channels = 2;
            currentSampleRate = sampleRate;
            currentChannels = channels;
            currentSourceBits = sourceBitDepth;
            totalFramesWritten = 0;
            dsdBytesWritten = 0;
            isDsdMode = false;
            paused.set(false);
            closedFlag.set(false);

            // If 24-bit at 176.4k / 352.8k / 705.6k stereo, defer AudioTrack open until first chunk
            // so we can detect DoP (0x05/0xFA) with zero noise burst!
            if (channels == 2 && sourceBitDepth == 24 &&
                    (sampleRate == 176400 || sampleRate == 352800 || sampleRate == 705600)) {
                pendingDopCheck = true;
                return true;
            }

            pendingDopCheck = false;
            return openPcmTrack(sampleRate, channels, sourceBitDepth);
        }
    }

    private synchronized boolean openPcmTrack(int sampleRate, int channels, int sourceBitDepth) {
        int channelMask = (channels == 1) ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int encoding = AudioFormat.ENCODING_PCM_32BIT;
        int frameBytes = channels * 4;

        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(encoding)
                .setChannelMask(channelMask)
                .build();

        int minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding);
        int targetBuf = Math.max(minBuf * 4, sampleRate * frameBytes / 4); // >= 250ms
        targetBuf = (targetBuf / frameBytes) * frameBytes;

        boolean openedOffload = false;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(musicAttrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(targetBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setOffloadedPlayback(true)
                    .build();
            openedOffload = track.isOffloadedPlayback();
            if (openedOffload) {
                track.registerStreamEventCallback(CALLBACK_EXECUTOR,
                        new AudioTrack.StreamEventCallback() {
                            @Override
                            public void onTearDown(AudioTrack t) {
                                Log.w(TAG, "Offload track tearDown");
                            }
                        });
            }
        } catch (Throwable t) {
            log("Offload 打开失败，回退普通通道: " + t.getMessage());
            try {
                track = new AudioTrack.Builder()
                        .setAudioAttributes(musicAttrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(targetBuf)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setOffloadedPlayback(false)
                        .build();
                openedOffload = false;
            } catch (Throwable t2) {
                log("AudioTrack 初始化彻底失败: " + t2.getMessage());
                return false;
            }
        }

        isOffloaded = openedOffload;
        isDsdMode = false;
        applyVolume();
        track.play();

        String modeStr = isOffloaded ? "Bit-Perfect 源码直通" : "系统混音回退";
        log("音频通道就绪: " + sampleRate + "Hz / " + sourceBitDepth + "→32bit / " + channels + "ch [" + modeStr + "]");
        if (listener != null) {
            listener.onFormatChanged(sampleRate, sourceBitDepth, isOffloaded, false);
        }
        return true;
    }

    /**
     * AudioFormat.Builder.setSampleRate() enforces SAMPLE_RATE_HZ_MAX (384kHz) in Java,
     * rejecting DSD rates like 2822400Hz. Using Parcel round-trip constructs a valid
     * AudioFormat with the exact DSD sample rate cleanly without reflection.
     */
    private AudioFormat createDsdAudioFormat(int dsdSampleRate) {
        final int placeholderRate = 176400;
        AudioFormat base = new AudioFormat.Builder()
                .setSampleRate(placeholderRate)
                .setEncoding(ENCODING_DSD)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();

        Parcel p = Parcel.obtain();
        try {
            base.writeToParcel(p, 0);
            byte[] raw = p.marshall();
            // Replace little-endian 32-bit int placeholderRate with dsdSampleRate
            byte p0 = (byte) (placeholderRate & 0xFF);
            byte p1 = (byte) ((placeholderRate >> 8) & 0xFF);
            byte p2 = (byte) ((placeholderRate >> 16) & 0xFF);
            byte p3 = (byte) ((placeholderRate >> 24) & 0xFF);
            for (int i = 0; i <= raw.length - 4; i += 4) {
                if (raw[i] == p0 && raw[i + 1] == p1 && raw[i + 2] == p2 && raw[i + 3] == p3) {
                    raw[i] = (byte) (dsdSampleRate & 0xFF);
                    raw[i + 1] = (byte) ((dsdSampleRate >> 8) & 0xFF);
                    raw[i + 2] = (byte) ((dsdSampleRate >> 16) & 0xFF);
                    raw[i + 3] = (byte) ((dsdSampleRate >> 24) & 0xFF);
                    break;
                }
            }
            p.unmarshall(raw, 0, raw.length);
            p.setDataPosition(0);
            return AudioFormat.CREATOR.createFromParcel(p);
        } finally {
            p.recycle();
        }
    }

    private synchronized boolean openDsdTrack(int dsdSampleRate) {
        try {
            isOffloaded = true;
            isDsdMode = true;
            currentSampleRate = dsdSampleRate;
            dsdSink = new DsdMediaPlayerSink(dsdSampleRate, this::log);
            dsdSink.start();

            String dsdName = (dsdSampleRate >= 11289600) ? "DSD256"
                    : (dsdSampleRate >= 5644800) ? "DSD128" : "DSD64";
            log("检测到 DoP -> 已切换原生硬件 " + dsdName + " (" + dsdSampleRate + "Hz) [MediaPlayer DFF 直出]");
            if (listener != null) {
                listener.onFormatChanged(dsdSampleRate, 1, true, true);
            }
            return true;
        } catch (Throwable t) {
            log("原生 DSD 通道打开失败: " + t.getMessage());
            return false;
        }
    }

    /**
     * Checks if PCM_32BIT LE stereo buffer contains DoP markers (0x05 / 0xFA alternating in MSB byte[3]).
     */
    private boolean isDopBuffer(byte[] data, int offset, int length) {
        int frames = length / 8; // 2ch * 4bytes
        if (frames < 16) return false;
        int checkFrames = Math.min(frames, 64);
        int expected = data[offset + 3] & 0xFF;
        if (expected != 0x05 && expected != 0xFA) return false;

        for (int i = 0; i < checkFrames; i++) {
            int base = offset + i * 8;
            int mL = data[base + 3] & 0xFF;
            int mR = data[base + 7] & 0xFF;
            if (mL != expected || mR != expected) {
                return false;
            }
            expected = (expected == 0x05) ? 0xFA : 0x05;
        }
        return true;
    }

    /**
     * Write raw PCM_32BIT little-endian bytes to AudioTrack (or unpack DoP to native DSD).
     * Uses WRITE_NON_BLOCKING chunks under trackLock so close()/flush() can NEVER race with
     * native AudioTrack::write() and trigger ClientProxy::releaseBuffer SIGABRT!
     */
    public int writePcm32(byte[] data, int offset, int length) {
        if (closedFlag.get()) return -1;

        if (pendingDopCheck) {
            synchronized (trackLock) {
                if (closedFlag.get()) return -1;
                if (pendingDopCheck) {
                    pendingDopCheck = false;
                    if (isDopBuffer(data, offset, length)) {
                        int dsdRate = currentSampleRate * 16;
                        if (!openDsdTrack(dsdRate)) {
                            return -1;
                        }
                    } else {
                        if (!openPcmTrack(currentSampleRate, currentChannels, currentSourceBits)) {
                            return -1;
                        }
                    }
                }
            }
        }

        boolean dsd;
        DsdMediaPlayerSink sink;
        synchronized (trackLock) {
            dsd = this.isDsdMode;
            sink = this.dsdSink;
        }

        while (paused.get() && !closedFlag.get()) {
            try {
                Thread.sleep(15);
            } catch (InterruptedException e) {
                return -1;
            }
        }
        if (closedFlag.get()) return -1;

        if (dsd) {
            if (sink == null) return -1;
            int frames = length / 8;
            int outLen = frames * 4;
            if (dsdOutBuf.length < outLen) {
                dsdOutBuf = new byte[outLen];
            }
            int d = 0;
            for (int i = 0; i < frames; i++) {
                int base = offset + i * 8;
                dsdOutBuf[d++] = data[base + 2];
                dsdOutBuf[d++] = data[base + 6];
                dsdOutBuf[d++] = data[base + 1];
                dsdOutBuf[d++] = data[base + 5];
            }
            int written = sink.write(dsdOutBuf, 0, outLen);
            if (written > 0) {
                dsdBytesWritten += written;
            }
            return written;
        } else {
            int totalWritten = 0;
            int frameBytes = Math.max(4, currentChannels * 4);
            while (totalWritten < length && !closedFlag.get()) {
                if (paused.get()) {
                    try {
                        Thread.sleep(15);
                    } catch (InterruptedException e) {
                        return -1;
                    }
                    continue;
                }
                int writtenNow;
                synchronized (trackLock) {
                    if (closedFlag.get() || track == null) return -1;
                    int chunk = Math.min(length - totalWritten, 8192);
                    // Keep chunk aligned to frameBytes
                    chunk = (chunk / frameBytes) * frameBytes;
                    if (chunk <= 0) break;
                    writtenNow = track.write(data, offset + totalWritten, chunk, AudioTrack.WRITE_NON_BLOCKING);
                }
                if (writtenNow < 0) {
                    return writtenNow;
                } else if (writtenNow == 0) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        return -1;
                    }
                } else {
                    totalWritten += writtenNow;
                    totalFramesWritten += (writtenNow / frameBytes);
                }
            }
            return closedFlag.get() ? -1 : totalWritten;
        }
    }

    public void pause() {
        paused.set(true);
        synchronized (trackLock) {
            if (dsdSink != null) dsdSink.pause();
            if (track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    track.pause();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public void resume() {
        paused.set(false);
        synchronized (trackLock) {
            if (dsdSink != null) dsdSink.resume();
            if (track != null && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    track.play();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public void close() {
        closedFlag.set(true);
        paused.set(false);
        DsdMediaPlayerSink oldSink;
        synchronized (trackLock) {
            pendingDopCheck = false;
            isDsdMode = false;
            oldSink = dsdSink;
            dsdSink = null;
            if (track != null) {
                try {
                    track.pause();
                    track.flush();
                    track.release();
                } catch (Throwable ignored) {
                }
                track = null;
            }
            totalFramesWritten = 0;
            dsdBytesWritten = 0;
        }
        if (oldSink != null) {
            oldSink.close();
        }
    }

    public long getElapsedMs() {
        synchronized (trackLock) {
            if (isDsdMode && dsdSink != null) {
                long pos = dsdSink.getElapsedMs();
                if (pos > 0) return pos;
                long bytesPerSec = currentSampleRate / 4L;
                if (bytesPerSec > 0) {
                    return (dsdBytesWritten * 1000L) / bytesPerSec;
                }
                return 0;
            }
            if (track == null || currentSampleRate <= 0) return 0;
            try {
                long head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                if (head > 0) {
                    return (head * 1000L) / currentSampleRate;
                }
            } catch (Throwable ignored) {
            }
            if (totalFramesWritten > 0) {
                return (totalFramesWritten * 1000L) / currentSampleRate;
            }
            return 0;
        }
    }

    public boolean isPlaying() {
        return (track != null || dsdSink != null || pendingDopCheck) && !paused.get();
    }

    public int getCurrentSampleRate() {
        return currentSampleRate;
    }

    public boolean isOffloaded() {
        return isOffloaded;
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        if (listener != null) listener.onAudioLog(msg);
    }
}
