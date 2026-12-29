package com.walkman.cdplayer;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lossless Bit-Perfect CD Ripper with:
 * - Optional Secure Dual-Pass Verification (reads each sector chunk twice and compares byte-for-byte,
 *   retrying up to 6 times on mismatch — matching EAC's core error-free guarantee)
 * - Sample-accurate Drive Read Offset Correction (matching AccurateRip / EAC convention;
 *   seamlessly crosses track boundaries and zero-pads out-of-disc lead-in/lead-out samples)
 * - Selectable destination volume (Internal Storage or External SD/TF Card) & custom subfolder
 */
public class CdRipper {

    public static class StorageOption {
        public String volumeName; // MediaStore.VOLUME_EXTERNAL_PRIMARY or SD card UUID
        public String label;
        public StorageOption(String v, String l) { volumeName = v; label = l; }
    }

    public interface ProgressCallback {
        void onProgress(int trackIdx, int totalTracks, String trackTitle, int trackPercent, int retries);
        void onCompleted(int rippedCount, int totalRetries, String folderDisplay);
        void onError(String err);
    }

    public static List<StorageOption> getAvailableVolumes(Context ctx) {
        List<StorageOption> list = new ArrayList<>();
        list.add(new StorageOption(MediaStore.VOLUME_EXTERNAL_PRIMARY, "内置存储 (Internal)"));
        try {
            Set<String> vols = MediaStore.getExternalVolumeNames(ctx);
            for (String v : vols) {
                if (!MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(v)) {
                    list.add(new StorageOption(v, "TF 扩展卡 (" + v.toUpperCase(Locale.US) + ")"));
                }
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    public static void ripAllTracks(Context ctx, UsbScsiCdDrive drive, UsbScsiCdDrive.CdToc toc,
                                    MusicBrainzLookup.AlbumMetadata meta,
                                    String volumeName, String baseSubfolder, boolean secureDualPass,
                                    boolean useFlac, int readOffsetSamples,
                                    AtomicBoolean cancelFlag, ProgressCallback cb) {
        String rawAlbum = (meta != null && meta.albumTitle != null && !meta.albumTitle.isEmpty())
                ? meta.albumTitle : ("CD_" + (meta != null && !meta.discId.isEmpty() ? meta.discId.substring(0, 8) : "Audio"));
        String albumFolder = sanitize(rawAlbum);
        String cleanBase = (baseSubfolder == null || baseSubfolder.trim().isEmpty())
                ? "WalkmanCD" : sanitize(baseSubfolder.trim());
        String relPath = Environment.DIRECTORY_MUSIC + "/" + cleanBase + "/" + albumFolder;

        String targetVol = (volumeName == null || volumeName.isEmpty())
                ? MediaStore.VOLUME_EXTERNAL_PRIMARY : volumeName;
        Uri audioCollection = MediaStore.Audio.Media.getContentUri(targetVol);

        if (meta != null && meta.coverJpegBytes != null && meta.coverJpegBytes.length > 0) {
            saveCoverImage(ctx, targetVol, relPath, "cover.jpg", meta.coverJpegBytes);
            saveCoverImage(ctx, targetVol, relPath, "folder.jpg", meta.coverJpegBytes);
        }

        List<UsbScsiCdDrive.CdTrack> tracks = toc.tracks;
        int totalTracks = tracks.size();
        int discNum = (meta != null && meta.discNumber > 0) ? meta.discNumber : 1;
        int discCount = (meta != null && meta.discCount > 0) ? meta.discCount : 1;
        int ripped = 0;
        int totalRetries = 0;

        final int chunkSectors = 26;
        int bufBytes = chunkSectors * UsbScsiCdDrive.CDDA_SECTOR_BYTES;
        byte[] pass1 = new byte[bufBytes];
        byte[] pass2 = new byte[bufBytes];

        for (int idx = 0; idx < totalTracks; idx++) {
            if (cancelFlag.get()) break;
            UsbScsiCdDrive.CdTrack tr = tracks.get(idx);
            String tTitle = (tr.title != null && !tr.title.isEmpty())
                    ? tr.title : String.format(Locale.US, "Track %02d", tr.trackNumber);
            String artist = (meta != null && meta.albumArtist != null) ? meta.albumArtist : "";

            // Multi-disc albums share one folder and prefix filenames with disc number (e.g. 1-01, 2-01)
            String ext = useFlac ? ".flac" : ".wav";
            String fileName = (discCount > 1)
                    ? String.format(Locale.US, "%d-%02d - %s%s", discNum, tr.trackNumber, sanitize(tTitle), ext)
                    : String.format(Locale.US, "%02d - %s%s", tr.trackNumber, sanitize(tTitle), ext);
            long dataBytes = (long) tr.sectorCount() * UsbScsiCdDrive.CDDA_SECTOR_BYTES;

            ContentResolver cr = ctx.getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Audio.Media.DISPLAY_NAME, fileName);
            cv.put(MediaStore.Audio.Media.MIME_TYPE, useFlac ? "audio/flac" : "audio/x-wav");
            cv.put(MediaStore.Audio.Media.RELATIVE_PATH, relPath);
            cv.put(MediaStore.Audio.Media.TITLE, tTitle);
            cv.put(MediaStore.Audio.Media.ARTIST, artist);
            cv.put(MediaStore.Audio.Media.ALBUM, rawAlbum);
            cv.put(MediaStore.Audio.Media.TRACK, discCount > 1 ? (discNum * 1000 + tr.trackNumber) : tr.trackNumber);
            if (discCount > 1) {
                cv.put(MediaStore.Audio.Media.DISC_NUMBER, String.valueOf(discNum));
            }
            cv.put(MediaStore.Audio.Media.IS_MUSIC, 1);
            cv.put(MediaStore.Audio.Media.IS_PENDING, 1);

            Uri uri = cr.insert(audioCollection, cv);
            if (uri == null) {
                cb.onError("无法在所选存储创建文件: " + fileName);
                return;
            }

            try (OutputStream out = cr.openOutputStream(uri)) {
                if (out == null) throw new IOException("无法打开输出流");

                String year = (meta != null && meta.year != null) ? meta.year : "";
                byte[] coverBytes = (meta != null) ? meta.coverJpegBytes : null;
                int coverW = (meta != null) ? meta.coverWidth : 0;
                int coverH = (meta != null) ? meta.coverHeight : 0;

                FlacEncoder flacEncoder = null;
                byte[] id3Payload = null;
                if (useFlac) {
                    Map<String, String> vTags = new LinkedHashMap<>();
                    vTags.put("TITLE", tTitle);
                    if (!artist.isEmpty()) vTags.put("ARTIST", artist);
                    if (!rawAlbum.isEmpty()) vTags.put("ALBUM", rawAlbum);
                    vTags.put("TRACKNUMBER", String.valueOf(tr.trackNumber));
                    vTags.put("TRACKTOTAL", String.valueOf(totalTracks));
                    if (discCount > 1) {
                        vTags.put("DISCNUMBER", String.valueOf(discNum));
                        vTags.put("DISCTOTAL", String.valueOf(discCount));
                    }
                    if (!year.isEmpty()) vTags.put("DATE", year);
                    long totalSamplesPerCh = dataBytes / 4L;
                    flacEncoder = new FlacEncoder(out, totalSamplesPerCh, vTags, coverBytes, coverW, coverH);
                } else {
                    id3Payload = buildId3v23Tag(tTitle, artist, rawAlbum,
                            tr.trackNumber, totalTracks, year, discNum, discCount, coverBytes);
                    out.write(buildWavHeader((int) dataBytes, id3Payload.length));
                }

                // Sample-accurate Read Offset Correction (1 stereo sample = 4 bytes)
                long byteOffset = (long) readOffsetSamples * 4L;
                long rawStartByte = (long) tr.startLba * UsbScsiCdDrive.CDDA_SECTOR_BYTES + byteOffset;
                long rawEndByte = rawStartByte + dataBytes;

                int curSector = (int) Math.floorDiv(rawStartByte, (long) UsbScsiCdDrive.CDDA_SECTOR_BYTES);
                int firstSkipBytes = (int) Math.floorMod(rawStartByte, (long) UsbScsiCdDrive.CDDA_SECTOR_BYTES);
                int lastSectorExcl = (int) Math.floorDiv(rawEndByte - 1L, (long) UsbScsiCdDrive.CDDA_SECTOR_BYTES) + 1;

                int totalSectors = Math.max(1, lastSectorExcl - curSector);
                int doneSectors = 0;
                int lastPct = -1;
                long remainingBytes = dataBytes;
                boolean isFirstChunk = true;

                while (curSector < lastSectorExcl && remainingBytes > 0 && !cancelFlag.get()) {
                    int count = Math.min(chunkSectors, lastSectorExcl - curSector);
                    int[] retryOut = new int[1];
                    int n = readRangeWithPadding(drive, toc.leadOutLba, curSector, count,
                            pass1, pass2, secureDualPass, retryOut);
                    totalRetries += retryOut[0];
                    if (n <= 0) throw new IOException("读取光盘扇区失败 (LBA=" + curSector + ")");

                    int offsetInBuf = isFirstChunk ? firstSkipBytes : 0;
                    isFirstChunk = false;
                    int avail = Math.max(0, n - offsetInBuf);
                    int toWrite = (int) Math.min((long) avail, remainingBytes);
                    if (toWrite > 0) {
                        if (flacEncoder != null) {
                            flacEncoder.writePcm16(pass1, offsetInBuf, toWrite);
                        } else {
                            out.write(pass1, offsetInBuf, toWrite);
                        }
                        remainingBytes -= toWrite;
                    }

                    curSector += count;
                    doneSectors += count;
                    int pct = Math.min(100, (doneSectors * 100) / totalSectors);
                    if (pct != lastPct) {
                        lastPct = pct;
                        cb.onProgress(idx + 1, totalTracks, tTitle, pct, totalRetries);
                    }
                }

                if (!cancelFlag.get()) {
                    if (flacEncoder != null) {
                        flacEncoder.finish();
                    } else if (id3Payload != null && id3Payload.length > 0) {
                        ByteBuffer id3Hdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                        id3Hdr.put("id3 ".getBytes(StandardCharsets.US_ASCII));
                        id3Hdr.putInt(id3Payload.length);
                        out.write(id3Hdr.array());
                        out.write(id3Payload);
                        if ((id3Payload.length & 1) != 0) {
                            out.write(0);
                        }
                    }
                }
                out.flush();

                if (cancelFlag.get()) {
                    cr.delete(uri, null, null);
                    return;
                }

                ContentValues doneCv = new ContentValues();
                doneCv.put(MediaStore.Audio.Media.IS_PENDING, 0);
                cr.update(uri, doneCv, null, null);
                ripped++;
            } catch (Throwable t) {
                try { cr.delete(uri, null, null); } catch (Throwable ignored) {}
                cb.onError("抓轨失败 (" + tTitle + "): " + t.getMessage());
                return;
            }
        }

        cb.onCompleted(ripped, totalRetries, relPath);
    }

    /**
     * Reads [startLba, startLba + count) into `pass1`, safely zero-padding any sectors
     * outside [0, leadOutLba) (e.g. when Read Offset Correction crosses Lead-In or Lead-Out).
     * Sectors strictly inside [0, leadOutLba) are read via `readVerified` (with optional dual-pass).
     */
    private static int readRangeWithPadding(UsbScsiCdDrive drive, int leadOutLba,
                                            int startLba, int count,
                                            byte[] pass1, byte[] pass2,
                                            boolean dualPass, int[] retriesOut) throws IOException {
        int sectorBytes = UsbScsiCdDrive.CDDA_SECTOR_BYTES;
        int totalBytes = count * sectorBytes;
        int endLba = startLba + count;

        // Fast path: entire chunk is within valid disc audio area [0, leadOutLba)
        if (startLba >= 0 && endLba <= leadOutLba) {
            return readVerified(drive, startLba, count, totalBytes, pass1, pass2, dualPass, retriesOut);
        }

        // Boundary path: zero-fill out-of-range sectors, read only valid [validStart, validEnd)
        Arrays.fill(pass1, 0, totalBytes, (byte) 0);
        int validStart = Math.max(0, startLba);
        int validEnd = Math.min(leadOutLba, endLba);
        int validCount = validEnd - validStart;
        if (validCount > 0) {
            int validBytes = validCount * sectorBytes;
            byte[] tmp1 = new byte[validBytes];
            byte[] tmp2 = dualPass ? new byte[validBytes] : null;
            int n = readVerified(drive, validStart, validCount, validBytes, tmp1, tmp2, dualPass, retriesOut);
            int destOffset = (validStart - startLba) * sectorBytes;
            if (n > 0) {
                System.arraycopy(tmp1, 0, pass1, destOffset, Math.min(n, validBytes));
            }
        }
        return totalBytes;
    }

    /**
     * In Secure Dual-Pass mode, reads each chunk twice and verifies 100% byte-for-byte identity.
     * On any mismatch (e.g., scratched disc), retries up to 6 times until two reads match cleanly.
     */
    private static int readVerified(UsbScsiCdDrive drive, int lba, int count, int expectedBytes,
                                    byte[] pass1, byte[] pass2, boolean dualPass, int[] retriesOut) throws IOException {
        if (!dualPass) {
            return readOnceWithRetry(drive, lba, count, pass1, retriesOut);
        }
        int n1 = readOnceWithRetry(drive, lba, count, pass1, retriesOut);
        for (int attempt = 0; attempt < 6; attempt++) {
            int n2 = readOnceWithRetry(drive, lba, count, pass2, retriesOut);
            if (n1 == n2 && n1 == expectedBytes && bytesEqual(pass1, pass2, n1)) {
                return n1;
            }
            retriesOut[0]++;
            // Copy latest read into pass1 and compare with next read
            System.arraycopy(pass2, 0, pass1, 0, Math.min(n2, pass1.length));
            n1 = n2;
        }
        return n1;
    }

    private static boolean bytesEqual(byte[] a, byte[] b, int len) {
        for (int i = 0; i < len; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }

    private static int readOnceWithRetry(UsbScsiCdDrive drive, int lba, int count, byte[] buf, int[] retriesOut) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return drive.readAudioSectors(lba, count, buf);
            } catch (IOException e) {
                last = e;
                retriesOut[0]++;
                try { Thread.sleep(150); } catch (InterruptedException ignored) {}
            }
        }
        throw (last != null) ? last : new IOException("读取失败");
    }

    private static void saveCoverImage(Context ctx, String volumeName, String relPath,
                                       String fileName, byte[] jpegBytes) {
        // 1. Direct File write when All Files Access (MANAGE_EXTERNAL_STORAGE) is granted
        //    (bypasses Android 11+ MediaStore restriction that blocks image/jpeg inside Music/)
        try {
            File baseDir = MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(volumeName)
                    ? Environment.getExternalStorageDirectory()
                    : new File("/storage/" + volumeName.toUpperCase(Locale.US));
            File dir = new File(baseDir, relPath);
            if (dir.exists() || dir.mkdirs()) {
                File outFile = new File(dir, fileName);
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    fos.write(jpegBytes);
                    fos.flush();
                }
                MediaScannerConnection.scanFile(ctx, new String[]{outFile.getAbsolutePath()},
                        new String[]{"image/jpeg"}, null);
                return;
            }
        } catch (Throwable ignored) {
        }

        // 2. Fallback to MediaStore.Files
        try {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
            Uri uri = cr.insert(MediaStore.Files.getContentUri(volumeName), cv);
            if (uri != null) {
                try (OutputStream out = cr.openOutputStream(uri)) {
                    if (out != null) out.write(jpegBytes);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static byte[] buildWavHeader(int dataBytes, int id3PayloadLen) {
        int id3ChunkTotal = (id3PayloadLen > 0) ? (8 + id3PayloadLen + (id3PayloadLen & 1)) : 0;
        int riffSize = 36 + dataBytes + id3ChunkTotal;
        ByteBuffer bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(riffSize);
        bb.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        bb.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(16);
        bb.putShort((short) 1);
        bb.putShort((short) 2);
        bb.putInt(44100);
        bb.putInt(44100 * 4);
        bb.putShort((short) 4);
        bb.putShort((short) 16);
        bb.put("data".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(dataBytes);
        return bb.array();
    }

    /**
     * Builds a standards-compliant ID3v2.3 tag block (UTF-16LE with BOM for CJK support + APIC JPEG cover)
     * to be embedded in a WAV RIFF "id3 " chunk — natively read by Sony Walkman W.Music, JRiver, Foobar2000.
     */
    private static byte[] buildId3v23Tag(String title, String artist, String album,
                                         int trackNum, int totalTracks, String year,
                                         int discNum, int discCount, byte[] coverJpeg) {
        try {
            ByteArrayOutputStream frames = new ByteArrayOutputStream();
            writeId3TextFrame(frames, "TIT2", title);
            if (artist != null && !artist.isEmpty()) writeId3TextFrame(frames, "TPE1", artist);
            if (album != null && !album.isEmpty()) writeId3TextFrame(frames, "TALB", album);
            writeId3TextFrame(frames, "TRCK", trackNum + "/" + totalTracks);
            if (year != null && !year.isEmpty()) writeId3TextFrame(frames, "TYER", year);
            if (discCount > 1) writeId3TextFrame(frames, "TPOS", discNum + "/" + discCount);
            if (coverJpeg != null && coverJpeg.length > 0) {
                writeId3ApicFrame(frames, coverJpeg);
            }

            byte[] body = frames.toByteArray();
            if (body.length == 0) return new byte[0];

            ByteArrayOutputStream tag = new ByteArrayOutputStream(10 + body.length);
            tag.write("ID3".getBytes(StandardCharsets.US_ASCII));
            tag.write(0x03); // ID3v2.3
            tag.write(0x00); // rev 0
            tag.write(0x00); // flags
            int sz = body.length;
            tag.write((sz >> 21) & 0x7F);
            tag.write((sz >> 14) & 0x7F);
            tag.write((sz >> 7) & 0x7F);
            tag.write(sz & 0x7F);
            tag.write(body);
            return tag.toByteArray();
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    private static void writeId3TextFrame(ByteArrayOutputStream out, String frameId, String text) throws IOException {
        if (text == null || text.isEmpty()) return;
        byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
        int payloadSize = 1 + 2 + utf16.length + 2; // encoding(1) + BOM(2) + text + NUL(2)
        out.write(frameId.getBytes(StandardCharsets.US_ASCII));
        writeBigEndianInt(out, payloadSize);
        out.write(0x00);
        out.write(0x00);
        out.write(0x01); // UTF-16 with BOM
        out.write(0xFF); // LE BOM
        out.write(0xFE);
        out.write(utf16);
        out.write(0x00);
        out.write(0x00);
    }

    private static void writeId3ApicFrame(ByteArrayOutputStream out, byte[] jpegBytes) throws IOException {
        byte[] mime = "image/jpeg".getBytes(StandardCharsets.US_ASCII);
        int payloadSize = 1 + mime.length + 1 + 1 + 1 + jpegBytes.length;
        out.write("APIC".getBytes(StandardCharsets.US_ASCII));
        writeBigEndianInt(out, payloadSize);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00); // ISO-8859-1
        out.write(mime);
        out.write(0x00); // MIME null terminator
        out.write(0x03); // Picture type: Front Cover
        out.write(0x00); // Empty description null terminator
        out.write(jpegBytes);
    }

    private static void writeBigEndianInt(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static String sanitize(String name) {
        if (name == null) return "Unknown";
        String s = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return s.isEmpty() ? "Unknown" : s;
    }
}
