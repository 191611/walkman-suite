package com.walkman.transfer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Walkman 传歌 v2.0 — 2-Tab Black & Gold Flagship Transfer Console:
 * - Tab 0: Wi-Fi 传歌 (Zero-client browser drag-and-drop server)
 * - Tab 1: Unraid 同步 (Direct SMB2/SMB3 bidirectional sync with Unraid NAS — zero Unraid setup!)
 */
public class MainActivity extends Activity implements TransferService.UiCallback {

    private static final int BG_OBSIDIAN   = Color.parseColor("#090A0E");
    private static final int CARD_SURFACE  = Color.parseColor("#13151C");
    private static final int CARD_BORDER   = Color.parseColor("#232634");
    private static final int GOLD_PRIMARY  = Color.parseColor("#D4AF6A");
    private static final int GOLD_BRIGHT   = Color.parseColor("#F3D598");
    private static final int EMERALD_LIGHT = Color.parseColor("#34D399");
    private static final int EMERALD_BG    = Color.parseColor("#122B24");
    private static final int TEXT_WHITE    = Color.parseColor("#F4F5F8");
    private static final int TEXT_MUTED    = Color.parseColor("#8A8FA3");
    private static final int TEXT_SUBTLE   = Color.parseColor("#54596B");
    private static final int DANGER_RED    = Color.parseColor("#E05252");

    private SharedPreferences prefs;
    private TextView tabWifi, tabUnraid;
    private View wifiPane, unraidPane;

    // Tab 0: Wi-Fi Transfer
    private TextView statusBadge;
    private TextView urlText;
    private TextView statsText;
    private TextView permStatusText;
    private Button permBtn;
    private Button toggleBtn;
    private TextView logText;

    // Tab 1: Unraid SMB Sync
    private EditText smbHostEt, smbShareEt, smbSubEt, smbUserEt, smbPassEt;
    private TextView smbStatusText;
    private LinearLayout smbProgBox;
    private TextView smbProgText;
    private ProgressBar smbProgBar;
    private final AtomicBoolean smbCancelFlag = new AtomicBoolean(false);
    private volatile boolean smbBusy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("walkman_transfer_prefs", MODE_PRIVATE);

        Window w = getWindow();
        w.setStatusBarColor(BG_OBSIDIAN);
        w.setNavigationBarColor(BG_OBSIDIAN);

        setContentView(buildUi());
        TransferService.setUiCallback(this);

        if (!TransferService.isRunningNow()) {
            TransferService.startServer(this);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermUi();
        urlText.setText("http://" + getLocalIp() + ":" + TransferHttpServer.PORT);
    }

    @Override
    protected void onDestroy() {
        TransferService.setUiCallback(null);
        super.onDestroy();
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_OBSIDIAN);
        final int pad = dp(16);
        root.setPadding(pad, dp(40), pad, dp(14));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(pad + sys.left, dp(14) + sys.top, pad + sys.right, dp(14) + sys.bottom);
            return insets;
        });

        // Header Bar with 2 Tabs (Wi-Fi 传歌 · Unraid 同步)
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(0, 0, 0, dp(10));

        TextView brand = new TextView(this);
        brand.setText("WALKMAN · TRANSFER");
        brand.setTextColor(GOLD_PRIMARY);
        brand.setTextSize(11f);
        brand.setLetterSpacing(0.14f);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        topBar.addView(brand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tabWifi = makeTab("Wi-Fi 传歌", 0);
        tabUnraid = makeTab("Unraid 同步", 1);
        topBar.addView(tabWifi);
        topBar.addView(tabUnraid);
        root.addView(topBar);

        wifiPane = buildWifiPane();
        unraidPane = buildUnraidPane();
        unraidPane.setVisibility(View.GONE);

        root.addView(wifiPane, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(unraidPane, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        switchTab(0);
        refreshPermUi();
        return root;
    }

    private TextView makeTab(String label, int idx) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12.5f);
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        tv.setOnClickListener(v -> switchTab(idx));
        return tv;
    }

    private void switchTab(int idx) {
        wifiPane.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        unraidPane.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        tabWifi.setTextColor(idx == 0 ? GOLD_BRIGHT : TEXT_SUBTLE);
        tabWifi.setTypeface(idx == 0 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tabUnraid.setTextColor(idx == 1 ? GOLD_BRIGHT : TEXT_SUBTLE);
        tabUnraid.setTypeface(idx == 1 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    // --- TAB 0: WI-FI TRANSFER ---

    private View buildWifiPane() {
        LinearLayout pane = new LinearLayout(this);
        pane.setOrientation(LinearLayout.VERTICAL);

        statusBadge = makeBadge("○ 正在启动服务...", TEXT_MUTED, CARD_SURFACE);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.bottomMargin = dp(12);
        pane.addView(statusBadge, sbLp);

        LinearLayout urlCard = makeCard();
        TextView urlHint = new TextView(this);
        urlHint.setText("在 Mac / 电脑 / 手机浏览器打开此地址，直接拖入文件或专辑文件夹：");
        urlHint.setTextColor(TEXT_MUTED);
        urlHint.setTextSize(12f);
        urlCard.addView(urlHint);

        urlText = new TextView(this);
        urlText.setText("http://" + getLocalIp() + ":" + TransferHttpServer.PORT);
        urlText.setTextColor(GOLD_BRIGHT);
        urlText.setTextSize(18f);
        urlText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        urlText.setPadding(0, dp(10), 0, dp(8));
        urlCard.addView(urlText);

        statsText = new TextView(this);
        statsText.setText("传完自动通知 W.Music 扫描 · 支持 TF 卡与内置存储");
        statsText.setTextColor(TEXT_SUBTLE);
        statsText.setTextSize(11.5f);
        urlCard.addView(statsText);
        pane.addView(urlCard, makeCardLp());

        LinearLayout permCard = makeCard();
        permStatusText = new TextView(this);
        permStatusText.setTextSize(12.5f);
        permCard.addView(permStatusText);

        permBtn = makeGoldButton("授予「所有文件访问」权限（写入 TF 卡必需）");
        permBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        });
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        pbLp.topMargin = dp(10);
        permCard.addView(permBtn, pbLp);
        pane.addView(permCard, makeCardLp());

        toggleBtn = new Button(this);
        toggleBtn.setAllCaps(false);
        toggleBtn.setTextSize(14f);
        toggleBtn.setTypeface(Typeface.DEFAULT_BOLD);
        toggleBtn.setOnClickListener(v -> {
            if (TransferService.isRunningNow()) TransferService.stopServer(this);
            else TransferService.startServer(this);
        });
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        tbLp.bottomMargin = dp(12);
        pane.addView(toggleBtn, tbLp);

        LinearLayout logCard = makeCard();
        TextView logHdr = new TextView(this);
        logHdr.setText("传输记录");
        logHdr.setTextColor(GOLD_PRIMARY);
        logHdr.setTextSize(12f);
        logHdr.setTypeface(Typeface.DEFAULT_BOLD);
        logHdr.setPadding(0, 0, 0, dp(6));
        logCard.addView(logHdr);

        ScrollView sc = new ScrollView(this);
        logText = new TextView(this);
        logText.setText("等待浏览器连接...");
        logText.setTextColor(TEXT_MUTED);
        logText.setTextSize(11.5f);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setLineSpacing(dp(3), 1.0f);
        sc.addView(logText);
        logCard.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        pane.addView(logCard, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return pane;
    }

    // --- TAB 1: UNRAID SMB2/SMB3 BIDIRECTIONAL SYNC ---

    private View buildUnraidPane() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout pane = new LinearLayout(this);
        pane.setOrientation(LinearLayout.VERTICAL);

        // Card 1: Unraid SMB Connection Settings
        LinearLayout cfgCard = makeCard();
        TextView hdr = new TextView(this);
        hdr.setText("Unraid NAS 直连配置（SMB2 / SMB3，Unraid 端零安装）");
        hdr.setTextColor(GOLD_PRIMARY);
        hdr.setTextSize(12.5f);
        hdr.setTypeface(Typeface.DEFAULT_BOLD);
        hdr.setPadding(0, 0, 0, dp(8));
        cfgCard.addView(hdr);

        smbHostEt = makeFieldInput("Unraid IP（如 192.168.123.100）", prefs.getString("smb_host", ""));
        smbShareEt = makeFieldInput("共享名（如 music / Media）", prefs.getString("smb_share", "music"));
        smbSubEt = makeFieldInput("子目录（选填，如 Roon/WalkmanCD）", prefs.getString("smb_sub", ""));
        smbUserEt = makeFieldInput("SMB 用户名（公开共享可留空）", prefs.getString("smb_user", ""));
        smbPassEt = makeFieldInput("SMB 密码（公开共享可留空）", prefs.getString("smb_pass", ""));
        smbPassEt.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);

        cfgCard.addView(smbHostEt, makeInputLp());
        cfgCard.addView(smbShareEt, makeInputLp());
        cfgCard.addView(smbSubEt, makeInputLp());
        cfgCard.addView(smbUserEt, makeInputLp());
        cfgCard.addView(smbPassEt, makeInputLp());

        smbStatusText = new TextView(this);
        smbStatusText.setText("填好 Unraid IP 和共享名后点击「保存并测试连接」");
        smbStatusText.setTextColor(TEXT_MUTED);
        smbStatusText.setTextSize(11.5f);
        smbStatusText.setPadding(0, dp(4), 0, dp(8));
        cfgCard.addView(smbStatusText);

        Button testBtn = makeDarkButton("保存并测试 Unraid 连接");
        testBtn.setOnClickListener(v -> testUnraidConnection());
        cfgCard.addView(testBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));
        pane.addView(cfgCard, makeCardLp());

        // Card 2: Bidirectional Sync Actions
        LinearLayout actCard = makeCard();
        TextView actHdr = new TextView(this);
        actHdr.setText("双向增量同步（自动跳过已有文件）");
        actHdr.setTextColor(GOLD_PRIMARY);
        actHdr.setTextSize(12.5f);
        actHdr.setTypeface(Typeface.DEFAULT_BOLD);
        actHdr.setPadding(0, 0, 0, dp(10));
        actCard.addView(actHdr);

        Button pushCdBtn = makeGoldButton("⬆ 把黑砖抓轨目录（WalkmanCD）推送到 Unraid");
        pushCdBtn.setOnClickListener(v -> startPushToUnraid("WalkmanCD"));
        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        b1Lp.bottomMargin = dp(8);
        actCard.addView(pushCdBtn, b1Lp);

        Button pushAllBtn = makeDarkButton("⬆ 把黑砖整个 Music 目录增量推送到 Unraid");
        pushAllBtn.setOnClickListener(v -> startPushToUnraid(""));
        LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        b2Lp.bottomMargin = dp(8);
        actCard.addView(pushAllBtn, b2Lp);

        Button pullBtn = makeDarkButton("⬇ 浏览 Unraid 音乐目录并拉取到黑砖 TF 卡");
        pullBtn.setTextColor(GOLD_BRIGHT);
        pullBtn.setOnClickListener(v -> openUnraidBrowserDialog(prefs.getString("smb_sub", "")));
        actCard.addView(pullBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)));

        // Progress box
        smbProgBox = new LinearLayout(this);
        smbProgBox.setOrientation(LinearLayout.VERTICAL);
        smbProgBox.setVisibility(View.GONE);
        smbProgBox.setPadding(0, dp(12), 0, 0);

        smbProgText = new TextView(this);
        smbProgText.setTextColor(GOLD_BRIGHT);
        smbProgText.setTextSize(12f);
        smbProgBox.addView(smbProgText);

        smbProgBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        smbProgBar.setMax(100);
        smbProgBar.setProgressTintList(ColorStateList.valueOf(EMERALD_LIGHT));
        LinearLayout.LayoutParams spbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        spbLp.topMargin = dp(6);
        spbLp.bottomMargin = dp(8);
        smbProgBox.addView(smbProgBar, spbLp);

        Button cancelBtn = makeDarkButton("取消同步");
        cancelBtn.setTextColor(DANGER_RED);
        cancelBtn.setOnClickListener(v -> smbCancelFlag.set(true));
        smbProgBox.addView(cancelBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));

        actCard.addView(smbProgBox);
        pane.addView(actCard, makeCardLp());

        scroll.addView(pane);
        return scroll;
    }

    private void saveSmbPrefs() {
        prefs.edit()
                .putString("smb_host", smbHostEt.getText().toString().trim())
                .putString("smb_share", smbShareEt.getText().toString().trim())
                .putString("smb_sub", smbSubEt.getText().toString().trim())
                .putString("smb_user", smbUserEt.getText().toString().trim())
                .putString("smb_pass", smbPassEt.getText().toString())
                .apply();
    }

    private void testUnraidConnection() {
        saveSmbPrefs();
        String host = prefs.getString("smb_host", "");
        String share = prefs.getString("smb_share", "");
        String sub = prefs.getString("smb_sub", "");
        String user = prefs.getString("smb_user", "");
        String pass = prefs.getString("smb_pass", "");
        if (host.isEmpty() || share.isEmpty()) {
            Toast.makeText(this, "请先填写 Unraid IP 和共享名", Toast.LENGTH_SHORT).show();
            return;
        }
        smbStatusText.setText("○ 正在连接 Unraid SMB (" + host + "/" + share + ")...");
        smbStatusText.setTextColor(GOLD_PRIMARY);
        new Thread(() -> {
            try {
                String msg = UnraidSmbSync.testConnection(host, share, sub, user, pass);
                runOnUiThread(() -> {
                    smbStatusText.setText("● " + msg);
                    smbStatusText.setTextColor(EMERALD_LIGHT);
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    smbStatusText.setText("✗ 连接失败：" + t.getMessage());
                    smbStatusText.setTextColor(DANGER_RED);
                });
            }
        }, "SmbTest").start();
    }

    private File getBestWalkmanMusicDir() {
        // Prefer TF Card Music/ if present, else Internal Music/
        try {
            Set<String> vols = MediaStore.getExternalVolumeNames(this);
            for (String v : vols) {
                if (!MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(v)) {
                    File sdMusic = new File("/storage/" + v.toUpperCase(Locale.US) + "/Music");
                    if (sdMusic.exists() || sdMusic.mkdirs()) return sdMusic;
                }
            }
        } catch (Throwable ignored) {}
        File internal = new File(Environment.getExternalStorageDirectory(), "Music");
        if (!internal.exists()) internal.mkdirs();
        return internal;
    }

    private List<File> getAllWalkmanMusicDirs() {
        List<File> dirs = new ArrayList<>();
        // 1. Internal storage Music/ (where Walkman CD defaults to ripping)
        File internal = new File(Environment.getExternalStorageDirectory(), "Music");
        if (internal.exists()) dirs.add(internal);
        // 2. TF Card Music/ (if present)
        try {
            Set<String> vols = MediaStore.getExternalVolumeNames(this);
            for (String v : vols) {
                if (!MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(v)) {
                    File sdMusic = new File("/storage/" + v.toUpperCase(Locale.US) + "/Music");
                    if (sdMusic.exists()) dirs.add(sdMusic);
                }
            }
        } catch (Throwable ignored) {}
        return dirs;
    }

    private void startPushToUnraid(String localSubfolder) {
        if (smbBusy) return;
        saveSmbPrefs();
        String host = prefs.getString("smb_host", "");
        String share = prefs.getString("smb_share", "");
        String sub = prefs.getString("smb_sub", "");
        String user = prefs.getString("smb_user", "");
        String pass = prefs.getString("smb_pass", "");
        if (host.isEmpty() || share.isEmpty()) {
            Toast.makeText(this, "请先填写 Unraid IP 和共享名", Toast.LENGTH_SHORT).show();
            return;
        }

        List<File> srcDirs = new ArrayList<>();
        for (File mDir : getAllWalkmanMusicDirs()) {
            File cand = localSubfolder.isEmpty() ? mDir : new File(mDir, localSubfolder);
            if (cand.exists()) srcDirs.add(cand);
        }
        if (srcDirs.isEmpty()) {
            Toast.makeText(this, "未找到本地目录：" + localSubfolder, Toast.LENGTH_SHORT).show();
            return;
        }

        String targetSub = sub;
        if (!localSubfolder.isEmpty()) {
            targetSub = sub.isEmpty() ? localSubfolder : (sub + "/" + localSubfolder);
        }

        smbBusy = true;
        smbCancelFlag.set(false);
        smbProgBox.setVisibility(View.VISIBLE);
        smbProgBar.setProgress(0);
        smbProgText.setText("正在扫描内置存储与 TF 卡中的 " + (localSubfolder.isEmpty() ? "Music" : localSubfolder) + " ...");

        final String finalTargetSub = targetSub;
        new Thread(() -> {
            UnraidSmbSync.pushDirectoriesToUnraid(srcDirs, host, share, finalTargetSub, user, pass, smbCancelFlag,
                    new UnraidSmbSync.ProgressCallback() {
                        @Override
                        public void onProgress(int done, int total, String cur, int skipped) {
                            runOnUiThread(() -> {
                                smbProgBar.setProgress(Math.min(100, (done * 100) / Math.max(1, total)));
                                smbProgText.setText("正在推送 " + done + "/" + total + " (已跳过 " + skipped + ")\n" + cur);
                            });
                        }

                        @Override
                        public void onCompleted(int transferred, int skipped, long totalBytes) {
                            smbBusy = false;
                            runOnUiThread(() -> {
                                smbProgBox.setVisibility(View.GONE);
                                new AlertDialog.Builder(MainActivity.this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                        .setTitle("推送 Unraid 完成")
                                        .setMessage("新增推送：" + transferred + " 个文件 (" + TransferHttpServer.formatBytes(totalBytes)
                                                + ")\n已跳过重复：" + skipped + " 个文件\n\nUnraid Roon Core 会自动扫描入库！")
                                        .setPositiveButton("确定", null)
                                        .show();
                            });
                        }

                        @Override
                        public void onError(String err) {
                            smbBusy = false;
                            runOnUiThread(() -> {
                                smbProgBox.setVisibility(View.GONE);
                                Toast.makeText(MainActivity.this, err, Toast.LENGTH_LONG).show();
                            });
                        }
                    });
        }, "SmbPush").start();
    }

    private void openUnraidBrowserDialog(String startRelPath) {
        saveSmbPrefs();
        String host = prefs.getString("smb_host", "");
        String share = prefs.getString("smb_share", "");
        String user = prefs.getString("smb_user", "");
        String pass = prefs.getString("smb_pass", "");
        if (host.isEmpty() || share.isEmpty()) {
            Toast.makeText(this, "请先填写 Unraid IP 和共享名", Toast.LENGTH_SHORT).show();
            return;
        }
        String cleanPath = (startRelPath == null ? "" : startRelPath.trim()).replaceAll("^/+|/+$", "");
        Toast.makeText(this, "正在读取 Unraid 目录...", Toast.LENGTH_SHORT).show();

        new Thread(() -> {
            try {
                List<UnraidSmbSync.RemoteItem> items = UnraidSmbSync.listRemoteDir(host, share, cleanPath, user, pass);
                runOnUiThread(() -> showUnraidDirList(cleanPath, items));
            } catch (Throwable t) {
                runOnUiThread(() -> Toast.makeText(this, "读取失败：" + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "SmbList").start();
    }

    private void showUnraidDirList(String curRel, List<UnraidSmbSync.RemoteItem> items) {
        int extra = curRel.isEmpty() ? 0 : 1;
        String[] labels = new String[items.size() + extra];
        if (extra == 1) labels[0] = "⬅ 返回上一级";
        for (int i = 0; i < items.size(); i++) {
            UnraidSmbSync.RemoteItem it = items.get(i);
            labels[i + extra] = (it.isDir ? "📁 " : "🎵 ") + it.name
                    + (it.isDir ? "" : (" (" + TransferHttpServer.formatBytes(it.size) + ")"));
        }

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Unraid: /" + curRel)
                .setItems(labels, (d, which) -> {
                    if (extra == 1 && which == 0) {
                        String up = curRel.contains("/") ? curRel.substring(0, curRel.lastIndexOf('/')) : "";
                        openUnraidBrowserDialog(up);
                        return;
                    }
                    UnraidSmbSync.RemoteItem chosen = items.get(which - extra);
                    if (chosen.isDir) {
                        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle(chosen.name)
                                .setItems(new String[]{"📂 打开查看里面的内容", "⬇ 拉取整个文件夹到黑砖 TF 卡"}, (d2, w2) -> {
                                    if (w2 == 0) openUnraidBrowserDialog(chosen.relPath);
                                    else startPullFromUnraid(chosen);
                                })
                                .show();
                    } else {
                        startPullFromUnraid(chosen);
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void startPullFromUnraid(UnraidSmbSync.RemoteItem item) {
        if (smbBusy) return;
        String host = prefs.getString("smb_host", "");
        String share = prefs.getString("smb_share", "");
        String user = prefs.getString("smb_user", "");
        String pass = prefs.getString("smb_pass", "");
        File destMusic = getBestWalkmanMusicDir();

        smbBusy = true;
        smbCancelFlag.set(false);
        smbProgBox.setVisibility(View.VISIBLE);
        smbProgBar.setProgress(0);
        smbProgText.setText("正在从 Unraid 拉取：" + item.name + "...");

        new Thread(() -> {
            UnraidSmbSync.pullFromUnraid(this, host, share, item.relPath, item.isDir, destMusic, user, pass, smbCancelFlag,
                    new UnraidSmbSync.ProgressCallback() {
                        @Override
                        public void onProgress(int done, int total, String cur, int skipped) {
                            runOnUiThread(() -> {
                                smbProgBar.setProgress(Math.min(100, (done * 100) / Math.max(1, total)));
                                smbProgText.setText("正在拉取 " + done + "/" + total + " (跳过 " + skipped + ")\n" + cur);
                            });
                        }

                        @Override
                        public void onCompleted(int transferred, int skipped, long totalBytes) {
                            smbBusy = false;
                            runOnUiThread(() -> {
                                smbProgBox.setVisibility(View.GONE);
                                new AlertDialog.Builder(MainActivity.this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                        .setTitle("从 Unraid 拉取完成")
                                        .setMessage("已保存到：" + destMusic.getAbsolutePath()
                                                + "\n新增下载：" + transferred + " 个文件 (" + TransferHttpServer.formatBytes(totalBytes)
                                                + ")\n跳过已有：" + skipped + " 个文件\n\n已自动通知索尼 W.Music 刷新！")
                                        .setPositiveButton("确定", null)
                                        .show();
                            });
                        }

                        @Override
                        public void onError(String err) {
                            smbBusy = false;
                            runOnUiThread(() -> {
                                smbProgBox.setVisibility(View.GONE);
                                Toast.makeText(MainActivity.this, err, Toast.LENGTH_LONG).show();
                            });
                        }
                    });
        }, "SmbPull").start();
    }

    // --- Helpers ---

    private void refreshPermUi() {
        boolean ok = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
        if (ok) {
            permStatusText.setText("● 已获得完整存储权限（支持内置存储与 TF 扩展卡）");
            permStatusText.setTextColor(EMERALD_LIGHT);
            permBtn.setVisibility(View.GONE);
        } else {
            permStatusText.setText("⚠ 尚未授予完整存储权限，点击下方开启后即可直接向 TF 卡传歌");
            permStatusText.setTextColor(GOLD_BRIGHT);
            permBtn.setVisibility(View.VISIBLE);
        }
    }

    @Override
    public void onStateChanged(boolean running, int files, long bytes, List<String> logs) {
        runOnUiThread(() -> {
            if (running) {
                styleBadge(statusBadge, "● Wi-Fi 传歌服务运行中", EMERALD_LIGHT, EMERALD_BG);
                toggleBtn.setText("停止 Wi-Fi 传歌服务（不用时关闭省电）");
                toggleBtn.setTextColor(DANGER_RED);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(Color.parseColor("#1D161A"));
                bg.setCornerRadius(dp(10));
                bg.setStroke(dp(1), Color.parseColor("#4A2229"));
                toggleBtn.setBackground(bg);
            } else {
                styleBadge(statusBadge, "○ 服务已停止", TEXT_MUTED, CARD_SURFACE);
                toggleBtn.setText("启动 Wi-Fi 传歌服务");
                toggleBtn.setTextColor(Color.parseColor("#11100C"));
                GradientDrawable bg = new GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT, new int[]{GOLD_BRIGHT, GOLD_PRIMARY});
                bg.setCornerRadius(dp(10));
                toggleBtn.setBackground(bg);
            }
            if (files > 0) {
                statsText.setText("本次已接收 " + files + " 个文件 · 共 " + TransferHttpServer.formatBytes(bytes));
                statsText.setTextColor(EMERALD_LIGHT);
            }
            if (logs != null && !logs.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String l : logs) sb.append(l).append('\n');
                logText.setText(sb.toString().trim());
            }
        });
    }

    private EditText makeFieldInput(String hint, String val) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(val);
        et.setHintTextColor(TEXT_SUBTLE);
        et.setTextColor(TEXT_WHITE);
        et.setTextSize(13f);
        et.setSingleLine(true);
        et.setPadding(dp(11), dp(8), dp(11), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#0D0F14"));
        bg.setCornerRadius(dp(8));
        bg.setStroke(dp(1), CARD_BORDER);
        et.setBackground(bg);
        return et;
    }

    private LinearLayout.LayoutParams makeInputLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(7);
        return lp;
    }

    private Button makeGoldButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.parseColor("#11100C"));
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT, new int[]{GOLD_BRIGHT, GOLD_PRIMARY});
        bg.setCornerRadius(dp(9));
        b.setBackground(bg);
        return b;
    }

    private Button makeDarkButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12.5f);
        b.setTextColor(TEXT_WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#1D212E"));
        bg.setCornerRadius(dp(9));
        bg.setStroke(dp(1), CARD_BORDER);
        b.setBackground(bg);
        return b;
    }

    private String getLocalIp() {
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            while (nifs.hasMoreElements()) {
                NetworkInterface nif = nifs.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "127.0.0.1";
    }

    private LinearLayout makeCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(14), dp(14), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD_SURFACE);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), CARD_BORDER);
        c.setBackground(bg);
        return c;
    }

    private LinearLayout.LayoutParams makeCardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        return lp;
    }

    private TextView makeBadge(String text, int fg, int bg) {
        TextView tv = new TextView(this);
        tv.setTextSize(11f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        styleBadge(tv, text, fg, bg);
        return tv;
    }

    private void styleBadge(TextView tv, String text, int fg, int bg) {
        tv.setText(text);
        tv.setTextColor(fg);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(6));
        gd.setStroke(dp(1), Color.argb(65, Color.red(fg), Color.green(fg), Color.blue(fg)));
        tv.setBackground(gd);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
