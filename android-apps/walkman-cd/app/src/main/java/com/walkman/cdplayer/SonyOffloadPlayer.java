package com.walkman.cdplayer;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reused Sony Walkman Bit-Perfect OFFLOAD Output Engine (44.1kHz / 16->32bit PCM_32BIT).
 * Uses WRITE_NON_BLOCKING chunks under trackLock to guarantee zero concurrency crashes.
 */
public class SonyOffloadPlayer {

    private static final String TAG = "WalkmanCdAudio";
    private static final ExecutorService CALLBACK_EXECUTOR = Executors.newSingleThreadExecutor();

    private final AudioAttributes musicAttrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build();

    private final Object trackLock = new Object();
    private AudioTrack track;
    private boolean isOffloaded = false;
    private final AtomicBoolean closedFlag = new AtomicBoolean(true);
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private byte[] pcm32Buf = new byte[128 * 1024];

    public boolean open44100() {
        close();
        synchronized (trackLock) {
            int sampleRate = 44100;
            int channelMask = AudioFormat.CHANNEL_OUT_STEREO;
            int encoding = AudioFormat.ENCODING_PCM_32BIT;
            int frameBytes = 8;

            AudioFormat format = new AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(encoding)
                    .setChannelMask(channelMask)
                    .build();

            int minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding);
            // ~1.0 second hardware/offload buffer to prevent background/spin-up underruns
            int targetBuf = Math.max(minBuf * 4, sampleRate * frameBytes);
            targetBuf = (targetBuf / frameBytes) * frameBytes;

            try {
                track = new AudioTrack.Builder()
                        .setAudioAttributes(musicAttrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(targetBuf)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setOffloadedPlayback(true)
                        .build();
                isOffloaded = track.isOffloadedPlayback();
                if (isOffloaded) {
                    track.registerStreamEventCallback(CALLBACK_EXECUTOR, new AudioTrack.StreamEventCallback() {});
                }
            } catch (Throwable t) {
                Log.w(TAG, "Offload open fallback: " + t.getMessage());
                track = new AudioTrack.Builder()
                        .setAudioAttributes(musicAttrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(targetBuf)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setOffloadedPlayback(false)
                        .build();
                isOffloaded = false;
            }
            paused.set(false);
            closedFlag.set(false);
            track.play();
            return true;
        }
    }

    public boolean isOffloaded() {
        return isOffloaded;
    }

    /**
     * Bit-exact zero-padded write of raw CDDA 16-bit LE stereo PCM into PCM_32BIT OFFLOAD track.
     */
    public int writePcm16(byte[] pcm16, int offset, int length) {
        if (closedFlag.get()) return -1;
        int samples = length / 2;
        int outLen = samples * 4;
        if (pcm32Buf.length < outLen) {
            pcm32Buf = new byte[outLen];
        }
        int d = 0;
        int s = offset;
        for (int i = 0; i < samples; i++) {
            pcm32Buf[d++] = 0;
            pcm32Buf[d++] = 0;
            pcm32Buf[d++] = pcm16[s++];
            pcm32Buf[d++] = pcm16[s++];
        }

        int totalWritten = 0;
        while (totalWritten < outLen && !closedFlag.get()) {
            if (paused.get()) {
                try { Thread.sleep(15); } catch (InterruptedException e) { return -1; }
                continue;
            }
            int writtenNow;
            synchronized (trackLock) {
                if (closedFlag.get() || track == null) return -1;
                int chunk = Math.min(outLen - totalWritten, 8192);
                chunk = (chunk / 8) * 8;
                if (chunk <= 0) break;
                writtenNow = track.write(pcm32Buf, totalWritten, chunk, AudioTrack.WRITE_NON_BLOCKING);
            }
            if (writtenNow < 0) return writtenNow;
            if (writtenNow == 0) {
                try { Thread.sleep(5); } catch (InterruptedException e) { return -1; }
            } else {
                totalWritten += writtenNow;
            }
        }
        return closedFlag.get() ? -1 : totalWritten;
    }

    public void pause() {
        paused.set(true);
        synchronized (trackLock) {
            if (track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                try { track.pause(); } catch (Throwable ignored) {}
            }
        }
    }

    public void resume() {
        paused.set(false);
        synchronized (trackLock) {
            if (track != null && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                try { track.play(); } catch (Throwable ignored) {}
            }
        }
    }

    public void close() {
        closedFlag.set(true);
        paused.set(false);
        synchronized (trackLock) {
            if (track != null) {
                try {
                    track.pause();
                    track.flush();
                    track.release();
                } catch (Throwable ignored) {}
                track = null;
            }
        }
    }
}
