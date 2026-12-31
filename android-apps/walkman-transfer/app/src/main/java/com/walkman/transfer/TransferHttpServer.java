package com.walkman.transfer;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Zero-dependency, high-speed streaming Wi-Fi HTTP/1.1 File Server for Sony Walkman.
 * - Supports Internal Storage + External TF Card (/storage/<UUID>)
 * - PUT /api/upload streams directly to disk in 64KB chunks (handles 10GB+ DSD/FLAC with <1MB RAM)
 * - Auto-triggers MediaScannerConnection on uploaded audio files so Sony W.Music shows them immediately
 * - Serves a Black & Gold drag-and-drop Web UI (supports dragging entire album folders from Mac/PC)
 */
public class TransferHttpServer {

    private static final String TAG = "WalkmanTransfer";
    public static final int PORT = 8899;

    public interface EventListener {
        void onLog(String msg);
        void onStatsChanged(int uploadedCount, long uploadedBytes);
        default void onClientActivity(boolean active) {}
    }

    private final Context ctx;
    private final EventListener listener;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService pool;
    private volatile boolean running = false;
    private int uploadedFiles = 0;
    private long uploadedBytes = 0L;

    public TransferHttpServer(Context ctx, EventListener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public synchronized boolean start() {
        if (running) return true;
        try {
            serverSocket = new ServerSocket(PORT);
            serverSocket.setReuseAddress(true);
            pool = Executors.newCachedThreadPool();
            running = true;
            acceptThread = new Thread(this::acceptLoop, "TransferAccept");
            acceptThread.start();
            log("Wi-Fi 传歌服务已启动，监听端口 " + PORT);
            return true;
        } catch (IOException e) {
            log("启动失败: " + e.getMessage());
            stop();
            return false;
        }
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Throwable ignored) {}
            serverSocket = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
        log("Wi-Fi 传歌服务已停止");
    }

    public boolean isRunning() {
        return running;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                client.setSoTimeout(60000);
                ExecutorService p = pool;
                if (p != null && !p.isShutdown()) {
                    p.execute(() -> handleClient(client));
                } else {
                    client.close();
                }
            } catch (IOException e) {
                if (running) Log.w(TAG, "Accept error: " + e.getMessage());
            }
        }
    }

    private void handleClient(Socket socket) {
        if (listener != null) listener.onClientActivity(true);
        try (Socket s = socket) {
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 65536);
            BufferedOutputStream out = new BufferedOutputStream(s.getOutputStream(), 65536);

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.US);
            String fullTarget = parts[1];

            Map<String, String> headers = new HashMap<>();
            String hLine;
            while ((hLine = readLine(in)) != null && !hLine.isEmpty()) {
                int colon = hLine.indexOf(':');
                if (colon > 0) {
                    headers.put(hLine.substring(0, colon).trim().toLowerCase(Locale.US),
                            hLine.substring(colon + 1).trim());
                }
            }

            long contentLength = 0;
            if (headers.containsKey("content-length")) {
                try { contentLength = Long.parseLong(headers.get("content-length")); } catch (NumberFormatException ignored) {}
            }

            String path = fullTarget;
            Map<String, String> query = new HashMap<>();
            int qIdx = fullTarget.indexOf('?');
            if (qIdx >= 0) {
                path = fullTarget.substring(0, qIdx);
                parseQuery(fullTarget.substring(qIdx + 1), query);
            }

            if ("OPTIONS".equals(method)) {
                sendText(out, 204, "text/plain", "");
                return;
            }

            if ("GET".equals(method) && "/".equals(path)) {
                sendBytes(out, 200, "text/html; charset=utf-8", WEB_UI_HTML.getBytes(StandardCharsets.UTF_8));
            } else if ("GET".equals(method) && "/api/volumes".equals(path)) {
                handleVolumes(out);
            } else if ("GET".equals(method) && "/api/list".equals(path)) {
                handleList(out, query.get("vol"), query.get("dir"));
            } else if ("PUT".equals(method) && "/api/upload".equals(path)) {
                handleUpload(in, out, query.get("vol"), query.get("path"), contentLength);
            } else if ("POST".equals(method) && "/api/mkdir".equals(path)) {
                handleMkdir(out, query.get("vol"), query.get("path"));
            } else if ("POST".equals(method) && "/api/delete".equals(path)) {
                handleDelete(out, query.get("vol"), query.get("path"));
            } else if ("GET".equals(method) && "/api/download".equals(path)) {
                handleDownload(out, query.get("vol"), query.get("path"));
            } else {
                sendText(out, 404, "text/plain; charset=utf-8", "Not Found");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Client note: " + t.getMessage());
        } finally {
            if (listener != null) listener.onClientActivity(false);
        }
    }

    private File resolveVolumeRoot(String vol) {
        if (vol == null || vol.isEmpty() || "internal".equals(vol)) {
            return Environment.getExternalStorageDirectory();
        }
        String safeVol = vol.replaceAll("[^A-Za-z0-9\\-]", "");
        File f = new File("/storage/" + safeVol);
        return f.exists() ? f : Environment.getExternalStorageDirectory();
    }

    private File resolveSafePath(String vol, String relPath) throws IOException {
        File root = resolveVolumeRoot(vol).getCanonicalFile();
        String clean = (relPath == null) ? "" : relPath.replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        File target = clean.isEmpty() ? root : new File(root, clean).getCanonicalFile();
        String rootPath = root.getPath();
        String targetPath = target.getPath();
        if (!targetPath.equals(rootPath) && !targetPath.startsWith(rootPath + File.separator)) {
            throw new IOException("非法路径访问");
        }
        return target;
    }

    private void handleVolumes(OutputStream out) throws Exception {
        JSONArray arr = new JSONArray();
        // 1. Internal storage
        File internal = Environment.getExternalStorageDirectory();
        arr.put(makeVolumeJson("internal", "黑砖内置存储 (Internal)", internal));

        // 2. External TF cards
        try {
            Set<String> vols = MediaStore.getExternalVolumeNames(ctx);
            for (String v : vols) {
                if (!MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(v)) {
                    String upper = v.toUpperCase(Locale.US);
                    File sd = new File("/storage/" + upper);
                    if (sd.exists()) {
                        arr.put(makeVolumeJson(upper, "TF 扩展卡 (" + upper + ")", sd));
                    }
                }
            }
        } catch (Throwable ignored) {}

        JSONObject resp = new JSONObject();
        resp.put("volumes", arr);
        resp.put("hasAllFiles", Environment.isExternalStorageManager());
        sendText(out, 200, "application/json; charset=utf-8", resp.toString());
    }

    private JSONObject makeVolumeJson(String id, String label, File root) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("label", label);
        try {
            StatFs sf = new StatFs(root.getAbsolutePath());
            o.put("freeBytes", sf.getAvailableBytes());
            o.put("totalBytes", sf.getTotalBytes());
        } catch (Throwable ignored) {
            o.put("freeBytes", 0);
            o.put("totalBytes", 0);
        }
        return o;
    }

    private void handleList(OutputStream out, String vol, String dir) throws Exception {
        File target = resolveSafePath(vol, dir);
        if (!target.exists() && (dir != null && dir.equals("Music"))) {
            target.mkdirs();
        }
        JSONArray items = new JSONArray();
        File[] files = target.listFiles();
        if (files != null) {
            Arrays.sort(files, Comparator
                    .comparing((File f) -> !f.isDirectory())
                    .thenComparing(f -> f.getName().toLowerCase(Locale.US)));
            for (File f : files) {
                if (f.getName().startsWith(".")) continue;
                JSONObject o = new JSONObject();
                o.put("name", f.getName());
                o.put("isDir", f.isDirectory());
                o.put("size", f.isDirectory() ? 0 : f.length());
                o.put("mtime", f.lastModified());
                items.put(o);
            }
        }
        JSONObject resp = new JSONObject();
        resp.put("dir", dir == null ? "" : dir);
        resp.put("items", items);
        sendText(out, 200, "application/json; charset=utf-8", resp.toString());
    }

    private void handleUpload(InputStream in, OutputStream out, String vol, String relPath, long contentLength) throws Exception {
        if (relPath == null || relPath.trim().isEmpty()) {
            sendText(out, 400, "text/plain; charset=utf-8", "缺少文件路径");
            return;
        }
        File target = resolveSafePath(vol, relPath);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }

        byte[] buf = new byte[65536];
        long remaining = contentLength;
        long written = 0;
        try (FileOutputStream fos = new FileOutputStream(target)) {
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int n = in.read(buf, 0, toRead);
                if (n < 0) break;
                fos.write(buf, 0, n);
                remaining -= n;
                written += n;
            }
            fos.flush();
        }

        // Trigger Android MediaStore scan so Sony W.Music immediately sees new FLAC/DSD/WAV & covers!
        MediaScannerConnection.scanFile(ctx, new String[]{target.getAbsolutePath()}, null, null);

        synchronized (this) {
            uploadedFiles++;
            uploadedBytes += written;
            if (listener != null) {
                listener.onStatsChanged(uploadedFiles, uploadedBytes);
            }
        }
        log("已接收：" + target.getName() + " (" + formatBytes(written) + ")");

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("bytes", written);
        resp.put("name", target.getName());
        sendText(out, 200, "application/json; charset=utf-8", resp.toString());
    }

    private void handleMkdir(OutputStream out, String vol, String relPath) throws Exception {
        File target = resolveSafePath(vol, relPath);
        boolean ok = target.exists() || target.mkdirs();
        sendText(out, ok ? 200 : 500, "application/json; charset=utf-8", "{\"ok\":" + ok + "}");
    }

    private void handleDelete(OutputStream out, String vol, String relPath) throws Exception {
        File target = resolveSafePath(vol, relPath);
        if (target.equals(resolveVolumeRoot(vol).getCanonicalFile())) {
            sendText(out, 400, "text/plain; charset=utf-8", "禁止删除根目录");
            return;
        }
        boolean ok = deleteRecursive(target);
        log("已删除：" + target.getName());
        sendText(out, ok ? 200 : 500, "application/json; charset=utf-8", "{\"ok\":" + ok + "}");
    }

    private boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        return f.delete();
    }

    private void handleDownload(OutputStream out, String vol, String relPath) throws Exception {
        File target = resolveSafePath(vol, relPath);
        if (!target.exists() || target.isDirectory()) {
            sendText(out, 404, "text/plain; charset=utf-8", "文件不存在");
            return;
        }
        long len = target.length();
        String safeName = target.getName().replace("\"", "_");
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + len + "\r\n"
                + "Content-Disposition: attachment; filename=\"" + safeName + "\"\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        byte[] buf = new byte[65536];
        try (FileInputStream fis = new FileInputStream(target)) {
            int n;
            while ((n = fis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        out.flush();
    }

    private void sendText(OutputStream out, int code, String mime, String text) throws IOException {
        sendBytes(out, code, mime, text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendBytes(OutputStream out, int code, String mime, byte[] data) throws IOException {
        String status = (code == 200) ? "OK" : (code == 204 ? "No Content" : (code == 400 ? "Bad Request" : (code == 404 ? "Not Found" : "Error")));
        String hdr = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        if (data.length > 0) out.write(data);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void parseQuery(String qs, Map<String, String> out) {
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    out.put(k, v);
                } catch (Exception ignored) {}
            }
        }
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        if (listener != null) listener.onLog(msg);
    }

    public static String formatBytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0));
    }

    // Embedded Black & Gold Web UI (supports drag-and-drop files AND entire album folders!)
    private static final String WEB_UI_HTML =
            "<!DOCTYPE html><html lang='zh-CN'><head><meta charset='UTF-8'/>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'/>"
            + "<title>Walkman 无线传歌</title><style>"
            + ":root{--bg:#090A0E;--card:#141722;--bd:#242838;--gold:#D4AF6A;--gold2:#F3D598;--em:#34D399;--tx:#F4F5F8;--mt:#8A8FA3;--rd:#E05252}"
            + "*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--tx);font-family:-apple-system,BlinkMacSystemFont,'PingFang SC',sans-serif;padding:24px;max-width:980px;margin:0 auto}"
            + ".top{display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:12px;margin-bottom:18px}"
            + ".brand{font-size:13px;letter-spacing:.18em;color:var(--gold);font-weight:700}"
            + ".sub{font-size:20px;font-weight:700;margin-top:4px}"
            + ".card{background:var(--card);border:1px solid var(--bd);border-radius:14px;padding:18px;margin-bottom:16px}"
            + ".row{display:flex;gap:10px;align-items:center;flex-wrap:wrap}"
            + "select,input{background:#0B0D14;border:1px solid var(--bd);color:var(--tx);padding:9px 12px;border-radius:8px;font-size:13px}"
            + ".btn{padding:9px 14px;border-radius:8px;border:1px solid var(--bd);background:#1D2231;color:var(--tx);font-size:13px;cursor:pointer}"
            + ".btn:hover{border-color:var(--gold)}"
            + ".btn-gold{background:linear-gradient(90deg,var(--gold2),var(--gold));color:#11100C;border:none;font-weight:700}"
            + ".drop{border:2px dashed rgba(212,175,106,.65);border-radius:16px;padding:44px 20px;text-align:center;cursor:pointer;transition:.15s;background:linear-gradient(180deg,#111420,#0B0D14)}"
            + ".drop.over{border-color:var(--em);background:#0F241D;box-shadow:0 0 0 4px rgba(52,211,153,.18);transform:scale(1.01)}"
            + ".full-overlay{position:fixed;inset:0;background:rgba(9,10,14,.84);border:3px dashed var(--em);display:none;align-items:center;justify-content:center;z-index:999;pointer-events:none;font-size:22px;font-weight:700;color:var(--em)}"
            + ".prog{height:8px;background:#1E2232;border-radius:99px;overflow:hidden;margin:10px 0}"
            + ".bar{height:100%;width:0%;background:linear-gradient(90deg,var(--gold),var(--em));transition:width .15s}"
            + "table{width:100%;border-collapse:collapse;font-size:13px}"
            + "th{text-align:left;color:var(--mt);padding:8px;border-bottom:1px solid var(--bd);font-size:12px}"
            + "td{padding:10px 8px;border-bottom:1px solid rgba(36,40,56,.6)}"
            + "tr:hover td{background:rgba(255,255,255,.02)}"
            + ".link{color:var(--gold2);cursor:pointer;text-decoration:none;font-weight:600}"
            + ".crumb{font-size:13px;color:var(--mt);margin-bottom:10px}"
            + ".crumb span{color:var(--gold2);cursor:pointer}"
            + "</style></head><body>"
            + "<div id='fullOverlay' class='full-overlay'>⬇ 松开鼠标，立即上传到黑砖当前目录</div>"
            + "<div class='top'><div><div class='brand'>WALKMAN · WI-FI TRANSFER</div><div class='sub'>黑砖无线传歌与文件管理</div></div>"
            + "<div class='row'><select id='volSel' onchange='onVolChange()'></select>"
            + "<button class='btn' onclick='goMusic()'>🎵 快速进入 Music</button>"
            + "<button class='btn' onclick='newFolder()'>📁 新建文件夹</button></div></div>"
            + "<div id='permWarn' class='card' style='display:none;border-color:var(--rd);color:var(--gold2)'>⚠ 黑砖尚未授予「所有文件访问权限」，可能无法向 TF 卡写入文件，请在黑砖 App 页面点击授权按钮。</div>"
            + "<div class='card'><div id='dropZone' class='drop'>"
            + "<div style='font-size:34px;margin-bottom:8px'>📥</div>"
            + "<div style='font-size:18px;font-weight:700;color:var(--gold2);margin-bottom:6px'>把文件或整个专辑文件夹直接拉到这里即可上传</div>"
            + "<div style='font-size:12.5px;color:var(--mt);margin-bottom:16px'>支持 FLAC / DSD / WAV / MP3 / 封面图 · 拖到页面任意位置均可自动上传</div>"
            + "<div class='row' style='justify-content:center'>"
            + "<button class='btn btn-gold' onclick='event.stopPropagation();document.getElementById(\"filePick\").click()'>选择文件</button>"
            + "<button class='btn' onclick='event.stopPropagation();document.getElementById(\"dirPick\").click()'>选择整个文件夹</button>"
            + "</div>"
            + "<input id='filePick' type='file' multiple style='display:none' onchange='handleFileList(this.files);this.value=\"\"'/>"
            + "<input id='dirPick' type='file' webkitdirectory multiple style='display:none' onchange='handleFileList(this.files);this.value=\"\"'/>"
            + "</div>"
            + "<div id='upBox' style='display:none;margin-top:12px'>"
            + "<div id='upMsg' style='font-size:13px;color:var(--gold2)'>准备上传...</div>"
            + "<div class='prog'><div id='upBar' class='bar'></div></div></div></div>"
            + "<div class='card'><div class='crumb' id='crumb'></div>"
            + "<table><thead><tr><th>名称</th><th style='width:110px'>大小</th><th style='width:140px'>操作</th></tr></thead>"
            + "<tbody id='listBody'></tbody></table></div>"
            + "<script>"
            + "let curVol='internal', curDir='Music', volumes=[];"
            + "function fmt(b){if(!b)return'-';if(b<1024)return b+' B';if(b<1048576)return(b/1024).toFixed(1)+' KB';if(b<1073741824)return(b/1048576).toFixed(1)+' MB';return(b/1073741824).toFixed(2)+' GB';}"
            + "function esc(s){return String(s||'').replace(/[&<>\"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','\"':'&quot;'}[c]));}"
            + "async function init(){const d=await fetch('/api/volumes').then(r=>r.json());volumes=d.volumes||[];"
            + "document.getElementById('permWarn').style.display=d.hasAllFiles?'none':'block';"
            + "const sel=document.getElementById('volSel');sel.innerHTML=volumes.map(v=>`<option value='${v.id}'>${esc(v.label)} (剩余 ${fmt(v.freeBytes)})</option>`).join('');"
            + "if(volumes.length>1){curVol=volumes[1].id;sel.value=curVol;}loadDir();}"
            + "function onVolChange(){curVol=document.getElementById('volSel').value;curDir='Music';loadDir();}"
            + "function goMusic(){curDir='Music';loadDir();}"
            + "async function loadDir(){renderCrumb();const d=await fetch(`/api/list?vol=${encodeURIComponent(curVol)}&dir=${encodeURIComponent(curDir)}`).then(r=>r.json());"
            + "const tb=document.getElementById('listBody');let html='';"
            + "if(curDir){const up=curDir.includes('/')?curDir.slice(0,curDir.lastIndexOf('/')):'';html+=`<tr><td colspan='3'><span class='link' onclick=\"openDir('${esc(up)}')\">⬅ 返回上一级</span></td></tr>`;}"
            + "for(const it of (d.items||[])){const p=curDir?(curDir+'/'+it.name):it.name;"
            + "if(it.isDir){html+=`<tr><td>📁 <span class='link' onclick=\"openDir('${esc(p).replace(/'/g,\"\\\\'\")}')\">${esc(it.name)}</span></td><td>文件夹</td><td><button class='btn' style='padding:4px 8px;color:var(--rd)' onclick=\"delItem('${esc(p).replace(/'/g,\"\\\\'\")}')\">删除</button></td></tr>`;}"
            + "else{html+=`<tr><td>🎵 ${esc(it.name)}</td><td>${fmt(it.size)}</td><td><a class='btn' style='padding:4px 8px;text-decoration:none;margin-right:6px' href='/api/download?vol=${encodeURIComponent(curVol)}&path=${encodeURIComponent(p)}'>下载</a><button class='btn' style='padding:4px 8px;color:var(--rd)' onclick=\"delItem('${esc(p).replace(/'/g,\"\\\\'\")}')\">删除</button></td></tr>`;}}"
            + "if(!html)html=`<tr><td colspan='3' style='color:var(--mt);text-align:center;padding:24px'>当前目录为空，直接把音乐文件或文件夹拉进来即可上传</td></tr>`;tb.innerHTML=html;}"
            + "function openDir(d){curDir=d;loadDir();}"
            + "function renderCrumb(){const parts=curDir?curDir.split('/'):[];let h=`当前路径：<span onclick=\"openDir('')\">根目录</span>`;let acc='';for(const p of parts){acc=acc?(acc+'/'+p):p;h+=` / <span onclick=\"openDir('${esc(acc).replace(/'/g,\"\\\\'\")}')\">${esc(p)}</span>`;}document.getElementById('crumb').innerHTML=h;}"
            + "async function newFolder(){const n=prompt('输入新建文件夹名称：');if(!n||!n.trim())return;const p=curDir?(curDir+'/'+n.trim()):n.trim();await fetch(`/api/mkdir?vol=${encodeURIComponent(curVol)}&path=${encodeURIComponent(p)}`,{method:'POST'});loadDir();}"
            + "async function delItem(p){if(!confirm('确认删除：'+p+' ?'))return;await fetch(`/api/delete?vol=${encodeURIComponent(curVol)}&path=${encodeURIComponent(p)}`,{method:'POST'});loadDir();}"
            + "const dz=document.getElementById('dropZone'), ov=document.getElementById('fullOverlay');"
            + "let dragDepth=0;"
            + "window.addEventListener('dragenter',e=>{e.preventDefault();dragDepth++;dz.classList.add('over');ov.style.display='flex';});"
            + "window.addEventListener('dragover',e=>{e.preventDefault();e.dataTransfer.dropEffect='copy';});"
            + "window.addEventListener('dragleave',e=>{e.preventDefault();dragDepth=Math.max(0,dragDepth-1);if(dragDepth===0){dz.classList.remove('over');ov.style.display='none';}});"
            + "window.addEventListener('drop',async e=>{e.preventDefault();dragDepth=0;dz.classList.remove('over');ov.style.display='none';"
            + "const entries=[];const fallbackFiles=e.dataTransfer.files?Array.from(e.dataTransfer.files):[];"
            + "if(e.dataTransfer.items){for(let i=0;i<e.dataTransfer.items.length;i++){const it=e.dataTransfer.items[i];const en=it.webkitGetAsEntry?it.webkitGetAsEntry():null;if(en)entries.push(en);}}"
            + "const queue=[];"
            + "async function walk(entry,prefix){if(entry.isFile){await new Promise(res=>entry.file(f=>{queue.push({file:f,rel:prefix+f.name});res();},()=>res()));}"
            + "else if(entry.isDirectory){const r=entry.createReader();let ents=[];while(true){const batch=await new Promise(res=>r.readEntries(res,()=>res([])));if(!batch.length)break;ents=ents.concat(batch);}for(const en of ents)await walk(en,prefix+entry.name+'/');}}"
            + "if(entries.length){for(const en of entries)await walk(en,'');}"
            + "else{for(const f of fallbackFiles)queue.push({file:f,rel:f.name});}"
            + "uploadQueue(queue);});"
            + "dz.addEventListener('click',()=>document.getElementById('filePick').click());"
            + "function handleFileList(fl){const q=[];for(const f of fl){q.push({file:f,rel:f.webkitRelativePath||f.name});}uploadQueue(q);}"
            + "async function uploadQueue(queue){if(!queue.length)return;const box=document.getElementById('upBox'),msg=document.getElementById('upMsg'),bar=document.getElementById('upBar');box.style.display='block';"
            + "let totalBytes=queue.reduce((a,b)=>a+b.file.size,0),doneBytes=0,startTs=Date.now();"
            + "for(let i=0;i<queue.length;i++){const it=queue[i];const targetPath=(curDir?(curDir+'/'):'')+it.rel;"
            + "await new Promise((resolve)=>{const xhr=new XMLHttpRequest();xhr.open('PUT',`/api/upload?vol=${encodeURIComponent(curVol)}&path=${encodeURIComponent(targetPath)}`);"
            + "xhr.upload.onprogress=e=>{const cur=doneBytes+e.loaded;const pct=totalBytes?Math.min(100,Math.round(cur*100/totalBytes)):100;const spd=cur/Math.max(0.1,(Date.now()-startTs)/1000);"
            + "bar.style.width=pct+'%';msg.textContent=`正在上传 (${i+1}/${queue.length}) ${pct}% · ${fmt(spd)}/s · ${it.rel}`;};"
            + "xhr.onload=()=>{doneBytes+=it.file.size;resolve();};xhr.onerror=()=>resolve();xhr.send(it.file);});}"
            + "bar.style.width='100%';msg.textContent=`✅ 全部上传完成（共 ${queue.length} 个文件，${fmt(totalBytes)}），已自动通知黑砖 W.Music 刷新媒体库！`;loadDir();}"
            + "init();</script></body></html>";
}
