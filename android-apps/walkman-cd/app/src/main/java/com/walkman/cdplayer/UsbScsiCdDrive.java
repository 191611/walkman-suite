package com.walkman.cdplayer;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java USB Mass Storage Bulk-Only Transport (BOT) + SCSI MMC Optical Drive Driver.
 * Talks directly to external USB CD/DVD drives via Android USB Host API (no root required):
 * - INQUIRY (0x12)
 * - TEST UNIT READY (0x00)
 * - READ TOC (0x43) -> full audio CD track list & exact LBA sector ranges
 * - READ CD (0xBE)  -> raw 2352-byte CDDA 44.1kHz/16-bit PCM sectors
 * - START STOP UNIT (0x1B) -> eject disc
 */
public class UsbScsiCdDrive {

    private static final String TAG = "UsbScsiCdDrive";
    public static final int CDDA_SECTOR_BYTES = 2352;
    public static final int SECTORS_PER_SEC = 75;

    private static final int CBW_SIGNATURE = 0x43425355; // "USBC" LE
    private static final int CSW_SIGNATURE = 0x53425355; // "USBS" LE

    public enum DiscState {
        NO_DRIVE,
        NO_DISC,
        SPINNING_UP,
        DISC_CHANGED,
        READY
    }

    public static class CdTrack {
        public int trackNumber;
        public int startLba;
        public int endLba; // exclusive
        public String title;
        public String artist;

        public int sectorCount() {
            return Math.max(0, endLba - startLba);
        }

        public int durationSec() {
            return sectorCount() / SECTORS_PER_SEC;
        }
    }

    public static class CdToc {
        public int firstTrack;
        public int lastTrack;
        public int leadOutLba;
        public List<CdTrack> tracks = new ArrayList<>();
    }

    private final UsbManager usbManager;
    private UsbDevice device;
    private UsbInterface usbInterface;
    private UsbDeviceConnection connection;
    private UsbEndpoint epOut;
    private UsbEndpoint epIn;
    private int tagCounter = 1;
    private String driveModel = "USB CD-ROM";

    public UsbScsiCdDrive(UsbManager usbManager) {
        this.usbManager = usbManager;
    }

    public static UsbDevice findOpticalDevice(UsbManager manager) {
        for (UsbDevice dev : manager.getDeviceList().values()) {
            for (int i = 0; i < dev.getInterfaceCount(); i++) {
                UsbInterface intf = dev.getInterface(i);
                // Class 8 (Mass Storage), Protocol 0x50 (Bulk-Only Transport)
                if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE
                        && intf.getInterfaceProtocol() == 0x50) {
                    return dev;
                }
            }
        }
        return null;
    }

    public synchronized boolean open(UsbDevice dev) {
        close();
        UsbInterface foundIntf = null;
        UsbEndpoint outEp = null;
        UsbEndpoint inEp = null;

        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface intf = dev.getInterface(i);
            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE
                    && intf.getInterfaceProtocol() == 0x50) {
                for (int e = 0; e < intf.getEndpointCount(); e++) {
                    UsbEndpoint ep = intf.getEndpoint(e);
                    if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.getDirection() == UsbConstants.USB_DIR_OUT) outEp = ep;
                        else if (ep.getDirection() == UsbConstants.USB_DIR_IN) inEp = ep;
                    }
                }
                if (outEp != null && inEp != null) {
                    foundIntf = intf;
                    break;
                }
            }
        }
        if (foundIntf == null) return false;

        UsbDeviceConnection conn = usbManager.openDevice(dev);
        if (conn == null) return false;
        if (!conn.claimInterface(foundIntf, true)) {
            conn.close();
            return false;
        }

        this.device = dev;
        this.usbInterface = foundIntf;
        this.connection = conn;
        this.epOut = outEp;
        this.epIn = inEp;

        try {
            queryInquiry();
        } catch (Throwable t) {
            Log.w(TAG, "INQUIRY note: " + t.getMessage());
        }
        return true;
    }

    public synchronized boolean isOpen() {
        return connection != null && epOut != null && epIn != null;
    }

    public String getDriveModel() {
        return driveModel;
    }

    public synchronized void close() {
        if (connection != null) {
            try {
                if (usbInterface != null) connection.releaseInterface(usbInterface);
            } catch (Throwable ignored) {}
            try {
                connection.close();
            } catch (Throwable ignored) {}
        }
        connection = null;
        usbInterface = null;
        epOut = null;
        epIn = null;
        device = null;
    }

    private void queryInquiry() throws IOException {
        byte[] cdb = new byte[6];
        cdb[0] = 0x12; // INQUIRY
        cdb[4] = 36;
        byte[] resp = new byte[36];
        scsiCommandIn(cdb, resp, 36, 3000);
        String vendor = new String(resp, 8, 8, StandardCharsets.US_ASCII).trim();
        String product = new String(resp, 16, 16, StandardCharsets.US_ASCII).trim();
        if (!vendor.isEmpty() || !product.isEmpty()) {
            driveModel = (vendor + " " + product).trim();
        }
    }

    /**
     * Polls optical drive media state via TEST UNIT READY + REQUEST SENSE (0x03).
     * Detects tray open / no disc, disc spinning up, and physical disc swap (Unit Attention 0x06/0x28).
     */
    public synchronized DiscState pollDiscState() {
        if (!isOpen()) return DiscState.NO_DRIVE;
        byte[] cdb = new byte[6];
        cdb[0] = 0x00; // TEST UNIT READY
        try {
            int status = scsiCommandNoData(cdb, 2000);
            if (status == 0) return DiscState.READY;

            byte[] sense = requestSenseBytes();
            if (sense != null && sense.length >= 14) {
                int senseKey = sense[2] & 0x0F;
                int asc = sense[12] & 0xFF;
                int ascq = sense[13] & 0xFF;
                if (senseKey == 0x06 && asc == 0x28) {
                    // Unit Attention: Not Ready to Ready Transition (new disc inserted!)
                    return DiscState.DISC_CHANGED;
                }
                if (senseKey == 0x02 && asc == 0x04 && ascq == 0x01) {
                    // Logical unit in process of becoming ready (disc spinning up)
                    return DiscState.SPINNING_UP;
                }
                if (senseKey == 0x02 && asc == 0x3A) {
                    // Medium not present (tray open or empty)
                    return DiscState.NO_DISC;
                }
                if (senseKey == 0x06) {
                    // Other Unit Attention (e.g. reset / media changed) -> re-check once
                    int s2 = scsiCommandNoData(cdb, 2000);
                    return s2 == 0 ? DiscState.DISC_CHANGED : DiscState.NO_DISC;
                }
            }
            return DiscState.NO_DISC;
        } catch (Throwable t) {
            return DiscState.NO_DISC;
        }
    }

    public synchronized boolean testUnitReady() {
        byte[] cdb = new byte[6];
        cdb[0] = 0x00; // TEST UNIT READY
        try {
            int status = scsiCommandNoData(cdb, 3000);
            if (status != 0) {
                requestSense(); // clear Unit Attention (disc changed)
                status = scsiCommandNoData(cdb, 3000);
            }
            return status == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private byte[] requestSenseBytes() {
        byte[] cdb = new byte[6];
        cdb[0] = 0x03; // REQUEST SENSE
        cdb[4] = 18;
        byte[] sense = new byte[18];
        try {
            int n = scsiCommandIn(cdb, sense, 18, 2000);
            return n >= 14 ? sense : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void requestSense() {
        requestSenseBytes();
    }

    public synchronized CdToc readToc() throws IOException {
        // Wake up / clear Unit Attention if disc was just inserted
        testUnitReady();

        byte[] cdb = new byte[10];
        cdb[0] = 0x43; // READ TOC/PMA/ATIP
        cdb[1] = 0x00; // LBA format (MSF=0)
        cdb[2] = 0x00; // Format 0 = TOC
        cdb[6] = 0x01; // Starting track 1
        cdb[7] = 0x03; // Alloc len high (804 bytes = 0x0324)
        cdb[8] = 0x24; // Alloc len low

        byte[] buf = new byte[804];
        int n = scsiCommandIn(cdb, buf, buf.length, 6000);
        if (n < 4) throw new IOException("READ TOC 返回数据不足");

        int dataLen = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
        int firstTrack = buf[2] & 0xFF;
        int lastTrack = buf[3] & 0xFF;

        CdToc toc = new CdToc();
        toc.firstTrack = firstTrack;
        toc.lastTrack = lastTrack;

        int totalBytes = Math.min(n, dataLen + 2);
        List<int[]> rawEntries = new ArrayList<>(); // [trackNum, adrCtrl, lba]
        for (int pos = 4; pos + 8 <= totalBytes; pos += 8) {
            int adrCtrl = buf[pos + 1] & 0xFF;
            int trackNum = buf[pos + 2] & 0xFF;
            int lba = ((buf[pos + 4] & 0xFF) << 24)
                    | ((buf[pos + 5] & 0xFF) << 16)
                    | ((buf[pos + 6] & 0xFF) << 8)
                    | (buf[pos + 7] & 0xFF);
            if (trackNum == 0xAA) {
                toc.leadOutLba = lba;
            } else {
                rawEntries.add(new int[]{trackNum, adrCtrl, lba});
            }
        }

        for (int i = 0; i < rawEntries.size(); i++) {
            int[] cur = rawEntries.get(i);
            boolean isDataTrack = (cur[1] & 0x04) != 0;
            if (isDataTrack) continue; // skip data tracks on mixed-mode CDs

            int endLba = (i + 1 < rawEntries.size()) ? rawEntries.get(i + 1)[2] : toc.leadOutLba;
            CdTrack tr = new CdTrack();
            tr.trackNumber = cur[0];
            tr.startLba = cur[2];
            tr.endLba = endLba;
            tr.title = String.format("Track %02d", tr.trackNumber);
            tr.artist = "";
            toc.tracks.add(tr);
        }

        if (toc.tracks.isEmpty()) {
            throw new IOException("未检测到音频轨（请确认放入的是音乐 CD）");
        }
        return toc;
    }

    /**
     * Reads `sectorCount` raw CDDA audio sectors starting at `lba` via SCSI READ CD (0xBE).
     * Each sector is 2352 bytes (44.1kHz, 16-bit signed LE, stereo PCM).
     */
    public synchronized int readAudioSectors(int lba, int sectorCount, byte[] outBuf) throws IOException {
        int byteLen = sectorCount * CDDA_SECTOR_BYTES;
        byte[] cdb = new byte[12];
        cdb[0] = (byte) 0xBE; // READ CD
        cdb[1] = 0x04;        // Expected Sector Type: CD-DA (0x01 << 2)
        cdb[2] = (byte) ((lba >> 24) & 0xFF);
        cdb[3] = (byte) ((lba >> 16) & 0xFF);
        cdb[4] = (byte) ((lba >> 8) & 0xFF);
        cdb[5] = (byte) (lba & 0xFF);
        cdb[6] = (byte) ((sectorCount >> 16) & 0xFF);
        cdb[7] = (byte) ((sectorCount >> 8) & 0xFF);
        cdb[8] = (byte) (sectorCount & 0xFF);
        cdb[9] = 0x10;        // Main channel user data (2352 bytes per CDDA sector)
        cdb[10] = 0x00;
        cdb[11] = 0x00;

        return scsiCommandIn(cdb, outBuf, byteLen, 8000);
    }

    public synchronized void eject() throws IOException {
        byte[] cdb = new byte[6];
        cdb[0] = 0x1B; // START STOP UNIT
        cdb[4] = 0x02; // LoEj=1, Start=0 -> Eject tray
        scsiCommandNoData(cdb, 5000);
    }

    // --- USB Mass Storage Bulk-Only Transport (CBW -> Data -> CSW) ---

    private int scsiCommandNoData(byte[] cdb, int timeoutMs) throws IOException {
        if (!isOpen()) throw new IOException("光驱未连接");
        int tag = tagCounter++;
        sendCbw(tag, 0, (byte) 0x00, cdb);
        return readCsw(tag, timeoutMs);
    }

    private int scsiCommandIn(byte[] cdb, byte[] dataBuf, int expectedLen, int timeoutMs) throws IOException {
        if (!isOpen()) throw new IOException("光驱未连接");
        int tag = tagCounter++;
        sendCbw(tag, expectedLen, (byte) 0x80, cdb);

        int totalRead = 0;
        // Read data phase in chunks up to 16384 bytes (Android UsbDeviceConnection.bulkTransfer limit safe)
        while (totalRead < expectedLen) {
            int toRead = Math.min(expectedLen - totalRead, 16384);
            int n = connection.bulkTransfer(epIn, dataBuf, totalRead, toRead, timeoutMs);
            if (n < 0) {
                clearEndpointHalt(epIn);
                break;
            }
            if (n == 0) break;
            totalRead += n;
            if (n < toRead) break; // short packet ends data phase
        }

        int status = readCsw(tag, timeoutMs);
        if (status != 0) {
            requestSense();
            throw new IOException("SCSI 命令失败 (op=0x" + Integer.toHexString(cdb[0] & 0xFF) + ", status=" + status + ")");
        }
        return totalRead;
    }

    private void sendCbw(int tag, int dataLen, byte flags, byte[] cdb) throws IOException {
        ByteBuffer cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN);
        cbw.putInt(CBW_SIGNATURE);
        cbw.putInt(tag);
        cbw.putInt(dataLen);
        cbw.put(flags);
        cbw.put((byte) 0); // LUN 0
        cbw.put((byte) cdb.length);
        cbw.put(cdb);
        while (cbw.position() < 31) cbw.put((byte) 0);

        byte[] raw = cbw.array();
        int sent = connection.bulkTransfer(epOut, raw, 31, 3000);
        if (sent != 31) {
            clearEndpointHalt(epOut);
            throw new IOException("CBW 发送失败 (" + sent + ")");
        }
    }

    private int readCsw(int expectedTag, int timeoutMs) throws IOException {
        byte[] csw = new byte[13];
        int n = connection.bulkTransfer(epIn, csw, 13, timeoutMs);
        if (n < 0) {
            clearEndpointHalt(epIn);
            n = connection.bulkTransfer(epIn, csw, 13, timeoutMs);
        }
        if (n != 13) {
            throw new IOException("CSW 读取失败 (" + n + ")");
        }
        ByteBuffer bb = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN);
        int sig = bb.getInt();
        int tag = bb.getInt();
        bb.getInt(); // residue
        int status = bb.get() & 0xFF;
        if (sig != CSW_SIGNATURE || tag != expectedTag) {
            throw new IOException("CSW 校验不匹配");
        }
        return status;
    }

    private void clearEndpointHalt(UsbEndpoint ep) {
        try {
            connection.controlTransfer(0x02, 0x01, 0x00, ep.getAddress(), null, 0, 1000);
        } catch (Throwable ignored) {
        }
    }
}
