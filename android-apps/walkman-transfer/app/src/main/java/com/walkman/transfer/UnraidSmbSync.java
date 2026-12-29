package com.walkman.transfer;

import android.content.Context;
import android.media.MediaScannerConnection;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import jcifs.CIFSContext;
import jcifs.config.PropertyConfiguration;
import jcifs.context.BaseContext;
import jcifs.smb.NtlmPasswordAuthenticator;
import jcifs.smb.SmbFile;

/**
 * Pure-Java SMB2/SMB3 Bidirectional Sync Engine for Unraid NAS (via jcifs-ng).
 * - Zero installation needed on Unraid (uses native Unraid Samba shares)
 * - Incremental Push (Walkman TF/Internal Music -> Unraid Roon library)
 * - Browse & Incremental Pull (Unraid NAS -> Walkman TF Card + auto W.Music MediaStore scan)
 */
public class UnraidSmbSync {

    public static class RemoteItem {
        public final String name;
        public final String relPath;
        public final boolean isDir;
        public final long size;

        public RemoteItem(String name, String relPath, boolean isDir, long size) {
            this.name = name;
            this.relPath = relPath;
            this.isDir = isDir;
            this.size = size;
        }
    }

    public interface ProgressCallback {
        void onProgress(int doneCount, int totalCount, String currentFile, int skipped);
        void onCompleted(int transferred, int skipped, long totalBytes);
        void onError(String err);
    }

    private static CIFSContext createContext(String user, String pass) throws Exception {
        Properties props = new Properties();
        props.setProperty("jcifs.smb.client.minVersion", "SMB202");
        props.setProperty("jcifs.smb.client.maxVersion", "SMB311");
        props.setProperty("jcifs.smb.client.dfs.disabled", "true");
        props.setProperty("jcifs.smb.client.responseTimeout", "15000");
        props.setProperty("jcifs.smb.client.connTimeout", "8000");
        CIFSContext base = new BaseContext(new PropertyConfiguration(props));
        if (user == null || user.trim().isEmpty()) {
            return base.withAnonymousCredentials();
        }
        return base.withCredentials(new NtlmPasswordAuthenticator(null, user.trim(), pass == null ? "" : pass));
    }

    private static String encodeSmbPathSegments(String relPath) {
        if (relPath == null || relPath.isEmpty()) return "";
        String[] segs = relPath.split("/");
        StringBuilder sb = new StringBuilder();
        for (String s : segs) {
            if (s.isEmpty()) continue;
            if (sb.length() > 0) sb.append('/');
            // Escape URL-special chars that jcifs-ng's java.net.URL parser would otherwise misinterpret
            sb.append(s.replace("%", "%25").replace("#", "%23").replace("?", "%3F"));
        }
        return sb.toString();
    }

    private static String buildSmbUrl(String host, String share, String relPath, boolean isDir) {
        String h = (host == null ? "" : host.trim()).replaceFirst("^smb://", "").replaceAll("/+$", "");
        String sh = (share == null ? "" : share.trim()).replaceAll("^/+|/+$", "");
        String rp = (relPath == null ? "" : relPath.trim()).replace('\\', '/').replaceAll("^/+|/+$", "");
        StringBuilder sb = new StringBuilder("smb://").append(h).append('/').append(sh).append('/');
        if (!rp.isEmpty()) {
            sb.append(encodeSmbPathSegments(rp));
            if (isDir) sb.append('/');
        }
        return sb.toString();
    }

    public static String testConnection(String host, String share, String subPath, String user, String pass) throws Exception {
        CIFSContext ctx = createContext(user, pass);
        String url = buildSmbUrl(host, share, subPath, true);
        try (SmbFile dir = new SmbFile(url, ctx)) {
            if (!dir.exists()) {
                throw new Exception("共享路径不存在: " + url);
            }
            SmbFile[] list = dir.listFiles();
            int count = (list != null) ? list.length : 0;
            return "连接成功！Unraid 目录包含 " + count + " 项";
        }
    }

    public static List<RemoteItem> listRemoteDir(String host, String share, String relPath, String user, String pass) throws Exception {
        CIFSContext ctx = createContext(user, pass);
        String cleanRel = (relPath == null ? "" : relPath.trim()).replace('\\', '/').replaceAll("^/+|/+$", "");
        String url = buildSmbUrl(host, share, cleanRel, true);
        List<RemoteItem> out = new ArrayList<>();
        try (SmbFile dir = new SmbFile(url, ctx)) {
            SmbFile[] files = dir.listFiles();
            if (files != null) {
                for (SmbFile f : files) {
                    String rawName = f.getName();
                    boolean isD = rawName.endsWith("/") || f.isDirectory();
                    String name = rawName.endsWith("/") ? rawName.substring(0, rawName.length() - 1) : rawName;
                    if (name.startsWith(".") || name.isEmpty()) continue;
                    String childRel = cleanRel.isEmpty() ? name : (cleanRel + "/" + name);
                    long sz = isD ? 0 : f.length();
                    out.add(new RemoteItem(name, childRel, isD, sz));
                }
            }
        }
        Collections.sort(out, Comparator
                .comparing((RemoteItem r) -> !r.isDir)
                .thenComparing(r -> r.name.toLowerCase(Locale.US)));
        return out;
    }

    /**
     * Incrementally pushes all files from one or more local root directories (e.g. BOTH Internal & TF WalkmanCD)
     * to Unraid `smb://host/share/remoteBase/`. Skips files already on Unraid with identical byte size.
     */
    public static void pushDirectoriesToUnraid(List<File> localRootDirs, String host, String share, String remoteBase,
                                               String user, String pass, AtomicBoolean cancelFlag,
                                               ProgressCallback cb) {
        try {
            List<File[]> entries = new ArrayList<>(); // [rootDir, file]
            if (localRootDirs != null) {
                for (File rootDir : localRootDirs) {
                    if (rootDir == null || !rootDir.exists()) continue;
                    List<File> found = new ArrayList<>();
                    collectLocalFiles(rootDir, found);
                    for (File f : found) entries.add(new File[]{rootDir, f});
                }
            }
            if (entries.isEmpty()) {
                cb.onError("本地目录为空，没有可推送的文件");
                return;
            }

            CIFSContext smbCtx = createContext(user, pass);
            String baseClean = (remoteBase == null ? "" : remoteBase.trim()).replace('\\', '/').replaceAll("^/+|/+$", "");

            int transferred = 0;
            int skipped = 0;
            long totalBytes = 0;
            byte[] buf = new byte[65536];

            for (int i = 0; i < entries.size(); i++) {
                if (cancelFlag.get()) break;
                File rootDir = entries.get(i)[0];
                File lf = entries.get(i)[1];
                String rootPath = rootDir.getAbsolutePath();
                String rel = lf.getAbsolutePath().substring(rootPath.length()).replace('\\', '/').replaceAll("^/+", "");
                String fullRel = baseClean.isEmpty() ? rel : (baseClean + "/" + rel);
                cb.onProgress(i + 1, entries.size(), rel, skipped);

                // Ensure remote parent dirs exist
                int lastSlash = fullRel.lastIndexOf('/');
                if (lastSlash > 0) {
                    ensureRemoteDirs(smbCtx, host, share, fullRel.substring(0, lastSlash));
                }

                String fileUrl = buildSmbUrl(host, share, fullRel, false);
                try (SmbFile rf = new SmbFile(fileUrl, smbCtx)) {
                    if (rf.exists() && rf.length() == lf.length()) {
                        skipped++;
                        continue;
                    }
                    try (InputStream in = new FileInputStream(lf);
                         OutputStream out = rf.getOutputStream()) {
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if (cancelFlag.get()) break;
                            out.write(buf, 0, n);
                            totalBytes += n;
                        }
                        out.flush();
                    }
                    transferred++;
                }
            }
            cb.onCompleted(transferred, skipped, totalBytes);
        } catch (Throwable t) {
            cb.onError("推送到 Unraid 失败: " + t.getMessage());
        }
    }

    public static void pushDirectoryToUnraid(File localRootDir, String host, String share, String remoteBase,
                                             String user, String pass, AtomicBoolean cancelFlag,
                                             ProgressCallback cb) {
        List<File> one = new ArrayList<>();
        if (localRootDir != null) one.add(localRootDir);
        pushDirectoriesToUnraid(one, host, share, remoteBase, user, pass, cancelFlag, cb);
    }

    /**
     * Incrementally pulls a remote file or entire album folder from Unraid to Walkman `localDestDir`.
     * Triggers Android MediaScannerConnection so Sony W.Music sees the new music immediately!
     */
    public static void pullFromUnraid(Context androidCtx, String host, String share, String remoteRelPath,
                                      boolean isDir, File localDestDir, String user, String pass,
                                      AtomicBoolean cancelFlag, ProgressCallback cb) {
        try {
            CIFSContext smbCtx = createContext(user, pass);
            String cleanRel = (remoteRelPath == null ? "" : remoteRelPath.trim()).replace('\\', '/').replaceAll("^/+|/+$", "");
            List<String[]> queue = new ArrayList<>(); // [remoteRel, localSubRel]

            if (isDir) {
                String folderName = cleanRel.contains("/") ? cleanRel.substring(cleanRel.lastIndexOf('/') + 1) : cleanRel;
                collectRemoteFiles(smbCtx, host, share, cleanRel, folderName, queue);
            } else {
                String fname = cleanRel.contains("/") ? cleanRel.substring(cleanRel.lastIndexOf('/') + 1) : cleanRel;
                queue.add(new String[]{cleanRel, fname});
            }

            if (queue.isEmpty()) {
                cb.onError("所选 Unraid 目录中没有文件");
                return;
            }

            int transferred = 0;
            int skipped = 0;
            long totalBytes = 0;
            byte[] buf = new byte[65536];
            List<String> scannedPaths = new ArrayList<>();

            for (int i = 0; i < queue.size(); i++) {
                if (cancelFlag.get()) break;
                String rRel = queue.get(i)[0];
                String lRel = queue.get(i)[1];
                cb.onProgress(i + 1, queue.size(), lRel, skipped);

                File destFile = new File(localDestDir, lRel);
                File parent = destFile.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();

                String fileUrl = buildSmbUrl(host, share, rRel, false);
                try (SmbFile rf = new SmbFile(fileUrl, smbCtx)) {
                    long rLen = rf.length();
                    if (destFile.exists() && destFile.length() == rLen) {
                        skipped++;
                        continue;
                    }
                    try (InputStream in = rf.getInputStream();
                         OutputStream out = new FileOutputStream(destFile)) {
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if (cancelFlag.get()) break;
                            out.write(buf, 0, n);
                            totalBytes += n;
                        }
                        out.flush();
                    }
                    transferred++;
                    scannedPaths.add(destFile.getAbsolutePath());
                }
            }

            if (!scannedPaths.isEmpty() && androidCtx != null) {
                MediaScannerConnection.scanFile(androidCtx, scannedPaths.toArray(new String[0]), null, null);
            }
            cb.onCompleted(transferred, skipped, totalBytes);
        } catch (Throwable t) {
            cb.onError("从 Unraid 拉取失败: " + t.getMessage());
        }
    }

    private static void ensureRemoteDirs(CIFSContext ctx, String host, String share, String dirRel) throws Exception {
        String[] parts = dirRel.split("/");
        StringBuilder acc = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (acc.length() > 0) acc.append('/');
            acc.append(p);
            try (SmbFile d = new SmbFile(buildSmbUrl(host, share, acc.toString(), true), ctx)) {
                if (!d.exists()) d.mkdir();
            }
        }
    }

    private static void collectLocalFiles(File dir, List<File> out) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.getName().startsWith(".")) continue;
            if (f.isDirectory()) collectLocalFiles(f, out);
            else out.add(f);
        }
    }

    private static void collectRemoteFiles(CIFSContext ctx, String host, String share,
                                           String remoteRel, String localPrefix, List<String[]> out) throws Exception {
        try (SmbFile d = new SmbFile(buildSmbUrl(host, share, remoteRel, true), ctx)) {
            SmbFile[] list = d.listFiles();
            if (list == null) return;
            for (SmbFile f : list) {
                String raw = f.getName();
                boolean isD = raw.endsWith("/") || f.isDirectory();
                String name = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
                if (name.startsWith(".") || name.isEmpty()) continue;
                String childRemote = remoteRel.isEmpty() ? name : (remoteRel + "/" + name);
                String childLocal = localPrefix.isEmpty() ? name : (localPrefix + "/" + name);
                if (isD) {
                    collectRemoteFiles(ctx, host, share, childRemote, childLocal, out);
                } else {
                    out.add(new String[]{childRemote, childLocal});
                }
            }
        }
    }
}
