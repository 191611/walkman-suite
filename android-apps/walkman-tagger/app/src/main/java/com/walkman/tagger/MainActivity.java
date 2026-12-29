package com.walkman.tagger;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Walkman 整理 v1.1 — Folder-Oriented On-Device Cover Art & Metadata Cleaner.
 * - Browse Internal Storage or TF Card folder-by-folder (familiar directory tree)
 * - Each folder displays its audio count & exact embedded cover resolution (missing / <600px / HD)
 * - Tap any album folder to search Discogs + iTunes + 网易云 + Deezer and embed 800x800 Baseline JPEG
 *   directly into every FLAC (zero audio re-encoding!) + folder.jpg + W.Music MediaScanner refresh
 */
public class MainActivity extends Activity {

    private static final int BG_OBSIDIAN   = Color.parseColor("#090A0E");
    private static final int CARD_SURFACE  = Color.parseColor("#13151C");
    private static final int CARD_BORDER   = Color.parseColor("#232634");
    private static final int GOLD_PRIMARY  = Color.parseColor("#D4AF6A");
    private static final int GOLD_BRIGHT   = Color.parseColor("#F3D598");
    private static final int EMERALD_LIGHT = Color.parseColor("#34D399");
    private static final int TEXT_WHITE    = Color.parseColor("#F4F5F8");
    private static final int TEXT_MUTED    = Color.parseColor("#8A8FA3");
    private static final int TEXT_SUBTLE   = Color.parseColor("#54596B");
    private static final int DANGER_RED    = Color.parseColor("#E05252");

    private static class StorageRoot {
        String label;
        File rootDir;
        StorageRoot(String l, File f) { label = l; rootDir = f; }
    }

    private static class FolderEntry {
        File dir;
        String name;
        int subDirCount;
        List<File> flacFiles = new ArrayList<>();
        List<File> mp3Files = new ArrayList<>();
        List<File> dsfFiles = new ArrayList<>();
        List<File> otherAudioFiles = new ArrayList<>();
        int coverW = 0;
        int coverH = 0;
        Bitmap thumb;

        int totalAudio() { return flacFiles.size() + mp3Files.size() + dsfFiles.size() + otherAudioFiles.size(); }
        int editableAudio() { return flacFiles.size() + mp3Files.size() + dsfFiles.size(); }
        boolean isAlbum() { return totalAudio() > 0; }
        boolean needsFix() { return isAlbum() && (coverW < 600 || coverH < 600); }
    }

    private static class TrackEntry {
        File file;
        String displayName;
        boolean isFlac;
        boolean isMp3;
        boolean isDsf;
        int coverW = 0;
        int coverH = 0;
        long durationMs = 0;
        Bitmap thumb;
        boolean canEmbed() { return isFlac || isMp3 || isDsf; }
        boolean needsFix() { return coverW < 600 || coverH < 600; }
    }

    private SharedPreferences prefs;
    private List<StorageRoot> storageRoots = new ArrayList<>();
    private int currentRootIdx = 0;
    private File currentDir;

    private TextView storageSwitchBtn;
    private TextView pathCrumbText;
    private LinearLayout permBanner;
    private Button fixCurrentDirBtn;
    private Button autoUpgradeBtn;
    private TextView[] filterTabs = new TextView[2];
    private boolean onlyNeedsFix = false;
    private LinearLayout listContainer;

    private final List<FolderEntry> currentEntries = new ArrayList<>();
    private final List<TrackEntry> currentTracks = new ArrayList<>();
    private FolderEntry currentDirSelfEntry;
    private final AtomicInteger loadGen = new AtomicInteger(0);
    private volatile Runnable resumeRetryThumbs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("walkman_tagger_prefs", MODE_PRIVATE);
        if (getIntent() != null && getIntent().hasExtra("set_discogs_token")) {
            String tok = getIntent().getStringExtra("set_discogs_token");
            if (tok != null && !tok.trim().isEmpty()) {
                prefs.edit().putString("discogs_token", tok.trim()).apply();
            }
        }
        CoverSearchEngine.setDiscogsToken(prefs.getString("discogs_token", ""));

        Window w = getWindow();
        w.setStatusBarColor(BG_OBSIDIAN);
        w.setNavigationBarColor(BG_OBSIDIAN);

        initStorageRoots();
        setContentView(buildUi());
        openDirectory(currentDir);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermBanner();
        Runnable retry = resumeRetryThumbs;
        if (retry != null) retry.run();
    }

    @Override
    public void onBackPressed() {
        if (currentDir != null && !storageRoots.isEmpty()) {
            File root = storageRoots.get(currentRootIdx).rootDir;
            if (!currentDir.equals(root) && currentDir.getParentFile() != null) {
                openDirectory(currentDir.getParentFile());
                return;
            }
        }
        super.onBackPressed();
    }

    private void initStorageRoots() {
        storageRoots.clear();
        // Prefer TF Card first if present
        try {
            Set<String> vols = MediaStore.getExternalVolumeNames(this);
            for (String v : vols) {
                if (!MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(v)) {
                    File sd = new File("/storage/" + v.toUpperCase(Locale.US));
                    if (sd.exists()) {
                        storageRoots.add(new StorageRoot("TF 扩展卡 (" + v.toUpperCase(Locale.US) + ")", sd));
                    }
                }
            }
        } catch (Throwable ignored) {}
        storageRoots.add(new StorageRoot("内置存储 (Internal)", Environment.getExternalStorageDirectory()));
        currentRootIdx = 0;
        File music = new File(storageRoots.get(0).rootDir, "Music");
        currentDir = music.exists() ? music : storageRoots.get(0).rootDir;
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_OBSIDIAN);
        final int pad = dp(16);
        root.setPadding(pad, dp(40), pad, dp(12));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(pad + sys.left, dp(14) + sys.top, pad + sys.right, dp(12) + sys.bottom);
            return insets;
        });

        // Header
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        TextView brand = new TextView(this);
        brand.setText("WALKMAN · 封面整理");
        brand.setTextColor(GOLD_PRIMARY);
        brand.setTextSize(11.5f);
        brand.setLetterSpacing(0.14f);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        topBar.addView(brand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button tokenBtn = makeDarkButton(CoverSearchEngine.hasDiscogsToken() ? "✓ Discogs" : "Discogs");
        tokenBtn.setTextSize(11f);
        tokenBtn.setTextColor(CoverSearchEngine.hasDiscogsToken() ? EMERALD_LIGHT : GOLD_PRIMARY);
        tokenBtn.setOnClickListener(v -> showTokenDialog(tokenBtn));
        LinearLayout.LayoutParams tkLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        tkLp.rightMargin = dp(6);
        topBar.addView(tokenBtn, tkLp);

        Button refreshBtn = makeDarkButton("刷新");
        refreshBtn.setTextSize(11f);
        refreshBtn.setOnClickListener(v -> openDirectory(currentDir));
        topBar.addView(refreshBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        root.addView(topBar);

        // Storage selector + Path breadcrumb
        LinearLayout navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams nrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nrLp.topMargin = dp(8);
        nrLp.bottomMargin = dp(6);

        storageSwitchBtn = new TextView(this);
        storageSwitchBtn.setTextColor(GOLD_BRIGHT);
        storageSwitchBtn.setTextSize(12f);
        storageSwitchBtn.setTypeface(Typeface.DEFAULT_BOLD);
        storageSwitchBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        GradientDrawable swBg = new GradientDrawable();
        swBg.setColor(CARD_SURFACE);
        swBg.setCornerRadius(dp(8));
        swBg.setStroke(dp(1), CARD_BORDER);
        storageSwitchBtn.setBackground(swBg);
        storageSwitchBtn.setOnClickListener(v -> showStoragePicker());
        navRow.addView(storageSwitchBtn);

        pathCrumbText = new TextView(this);
        pathCrumbText.setTextColor(TEXT_MUTED);
        pathCrumbText.setTextSize(11.5f);
        pathCrumbText.setSingleLine(true);
        pathCrumbText.setEllipsize(TextUtils.TruncateAt.START);
        pathCrumbText.setPadding(dp(8), 0, 0, 0);
        navRow.addView(pathCrumbText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(navRow, nrLp);
        updateStorageLabel();

        // Storage permission banner
        permBanner = makeCard();
        TextView pt = new TextView(this);
        pt.setText("⚠ 需要「所有文件访问」权限才能直接修改 TF 卡里 FLAC 的内嵌封面");
        pt.setTextColor(GOLD_BRIGHT);
        pt.setTextSize(12f);
        permBanner.addView(pt);
        Button pb = makeGoldButton("一键授予文件访问权限");
        pb.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        });
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
        pblp.topMargin = dp(8);
        permBanner.addView(pb, pblp);
        root.addView(permBanner, makeCardLp());
        refreshPermBanner();

        // Action button shown when current open folder directly contains audio tracks
        fixCurrentDirBtn = makeGoldButton("🖼 为当前文件夹匹配 / 升级高清封面");
        fixCurrentDirBtn.setVisibility(View.GONE);
        fixCurrentDirBtn.setOnClickListener(v -> {
            if (currentDirSelfEntry != null) showFixCoverDialog(currentDirSelfEntry);
        });
        LinearLayout.LayoutParams fcLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        fcLp.bottomMargin = dp(6);
        root.addView(fixCurrentDirBtn, fcLp);

        // One-tap auto-upgrade button: upgrades all items with >=95% visual match to highest-res cover
        autoUpgradeBtn = makeDarkButton("⚡ 一键自动升级（原图相似度 ≥95% 自动换最高清）");
        autoUpgradeBtn.setTextColor(GOLD_BRIGHT);
        autoUpgradeBtn.setVisibility(View.GONE);
        autoUpgradeBtn.setOnClickListener(v -> startBatchAutoUpgrade95());
        LinearLayout.LayoutParams auLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
        auLp.bottomMargin = dp(8);
        root.addView(autoUpgradeBtn, auLp);

        // Filter row: 全部文件夹 | 仅看缺封面 / 低清
        LinearLayout filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] fNames = new String[]{"全部文件夹", "仅看缺封面 / 低清 (<600px)"};
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            TextView tv = new TextView(this);
            tv.setText(fNames[i]);
            tv.setTextSize(12f);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(6), dp(7), dp(6), dp(7));
            tv.setOnClickListener(v -> {
                onlyNeedsFix = (idx == 1);
                refreshFilterUi();
                renderFolderList();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i == 0) lp.rightMargin = dp(6);
            filterRow.addView(tv, lp);
            filterTabs[i] = tv;
        }
        LinearLayout.LayoutParams frLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        frLp.bottomMargin = dp(10);
        root.addView(filterRow, frLp);
        refreshFilterUi();

        // Scrollable folder list
        ScrollView scroll = new ScrollView(this);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return root;
    }

    private void showStoragePicker() {
        String[] labels = new String[storageRoots.size()];
        for (int i = 0; i < storageRoots.size(); i++) labels[i] = storageRoots.get(i).label;
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("切换存储位置")
                .setItems(labels, (d, which) -> {
                    currentRootIdx = which;
                    updateStorageLabel();
                    File music = new File(storageRoots.get(which).rootDir, "Music");
                    openDirectory(music.exists() ? music : storageRoots.get(which).rootDir);
                })
                .show();
    }

    private void updateStorageLabel() {
        if (!storageRoots.isEmpty()) {
            String shortLbl = storageRoots.get(currentRootIdx).label.startsWith("TF") ? "TF 卡 ▾" : "内置存储 ▾";
            storageSwitchBtn.setText(shortLbl);
        }
    }

    private void refreshPermBanner() {
        boolean ok = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
        if (permBanner != null) permBanner.setVisibility(ok ? View.GONE : View.VISIBLE);
    }

    private void refreshFilterUi() {
        for (int i = 0; i < 2; i++) {
            boolean active = (i == (onlyNeedsFix ? 1 : 0));
            filterTabs[i].setTextColor(active ? Color.parseColor("#11100C") : TEXT_MUTED);
            filterTabs[i].setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            GradientDrawable pill = new GradientDrawable();
            pill.setColor(active ? GOLD_PRIMARY : CARD_SURFACE);
            pill.setCornerRadius(dp(8));
            if (!active) pill.setStroke(dp(1), CARD_BORDER);
            filterTabs[i].setBackground(pill);
        }
    }

    private void openDirectory(File dir) {
        if (dir == null || !dir.exists()) return;
        currentDir = dir;
        File root = storageRoots.get(currentRootIdx).rootDir;
        String rel = dir.getAbsolutePath().replace(root.getAbsolutePath(), "");
        if (rel.isEmpty()) rel = "/";
        pathCrumbText.setText(rel);

        final int gen = loadGen.incrementAndGet();
        listContainer.removeAllViews();
        TextView loading = new TextView(this);
        loading.setText("正在读取文件夹与封面分辨率...");
        loading.setTextColor(GOLD_PRIMARY);
        loading.setTextSize(12.5f);
        loading.setPadding(dp(4), dp(16), dp(4), dp(16));
        listContainer.addView(loading);

        new Thread(() -> {
            FolderEntry selfEntry = inspectSingleDir(dir);
            List<FolderEntry> childEntries = new ArrayList<>();
            List<TrackEntry> trackEntries = new ArrayList<>();
            File[] children = dir.listFiles();
            if (children != null) {
                Arrays.sort(children, Comparator.comparing(f -> f.getName().toLowerCase(Locale.US)));
                for (File f : children) {
                    if (f.getName().startsWith(".")) continue;
                    if (f.isDirectory()) {
                        childEntries.add(inspectSingleDir(f));
                    } else {
                        String lower = f.getName().toLowerCase(Locale.US);
                        if (lower.endsWith(".flac") || lower.endsWith(".wav") || lower.endsWith(".mp3")
                                || lower.endsWith(".m4a") || lower.endsWith(".dsf") || lower.endsWith(".dff")) {
                            TrackEntry te = new TrackEntry();
                            te.file = f;
                            te.displayName = f.getName();
                            te.isFlac = lower.endsWith(".flac");
                            te.isMp3 = lower.endsWith(".mp3");
                            te.isDsf = lower.endsWith(".dsf");
                            FlacMetadataRewriter.CoverInfo ci = FlacMetadataRewriter.inspectCover(f);
                            if (ci != null) {
                                te.coverW = ci.width;
                                te.coverH = ci.height;
                                te.thumb = ci.thumb;
                            }
                            trackEntries.add(te);
                        }
                    }
                }
            }

            if (gen != loadGen.get()) return;
            currentDirSelfEntry = selfEntry;
            synchronized (currentEntries) {
                currentEntries.clear();
                currentEntries.addAll(childEntries);
            }
            synchronized (currentTracks) {
                currentTracks.clear();
                currentTracks.addAll(trackEntries);
            }
            runOnUiThread(() -> {
                if (gen != loadGen.get()) return;
                if (selfEntry.isAlbum()) {
                    String covInfo = selfEntry.coverW > 0
                            ? (selfEntry.coverW + "×" + selfEntry.coverH) : "缺封面";
                    fixCurrentDirBtn.setText("🖼 一键批量升级当前整夹封面（" + selfEntry.totalAudio() + " 首 · " + covInfo + "）");
                    fixCurrentDirBtn.setVisibility(View.VISIBLE);
                } else {
                    fixCurrentDirBtn.setVisibility(View.GONE);
                }
                int eligibleAuto = countAutoUpgradeEligible(childEntries, trackEntries);
                if (eligibleAuto > 0) {
                    autoUpgradeBtn.setText("⚡ 一键自动升级当前页 " + eligibleAuto + " 项（原图 ≥95% 换最高清）");
                    autoUpgradeBtn.setVisibility(View.VISIBLE);
                } else {
                    autoUpgradeBtn.setVisibility(View.GONE);
                }
                renderFolderList();
            });
        }, "FolderLoader").start();
    }

    private FolderEntry inspectSingleDir(File dir) {
        FolderEntry fe = new FolderEntry();
        fe.dir = dir;
        fe.name = dir.getName();
        File[] list = dir.listFiles();
        if (list != null) {
            for (File f : list) {
                if (f.getName().startsWith(".")) continue;
                if (f.isDirectory()) {
                    fe.subDirCount++;
                } else {
                    String lower = f.getName().toLowerCase(Locale.US);
                    if (lower.endsWith(".flac")) fe.flacFiles.add(f);
                    else if (lower.endsWith(".mp3")) fe.mp3Files.add(f);
                    else if (lower.endsWith(".dsf")) fe.dsfFiles.add(f);
                    else if (lower.endsWith(".wav") || lower.endsWith(".m4a") || lower.endsWith(".dff")) {
                        fe.otherAudioFiles.add(f);
                    }
                }
            }
        }
        if (fe.isAlbum()) {
            File sample = !fe.flacFiles.isEmpty() ? fe.flacFiles.get(0)
                    : (!fe.mp3Files.isEmpty() ? fe.mp3Files.get(0)
                    : (!fe.dsfFiles.isEmpty() ? fe.dsfFiles.get(0) : fe.otherAudioFiles.get(0)));
            FlacMetadataRewriter.CoverInfo ci = FlacMetadataRewriter.inspectCover(sample);
            if (ci != null) {
                fe.coverW = ci.width;
                fe.coverH = ci.height;
                fe.thumb = ci.thumb;
            }
        }
        return fe;
    }

    private void renderFolderList() {
        listContainer.removeAllViews();

        // Back-to-parent row if not at storage root
        File root = storageRoots.get(currentRootIdx).rootDir;
        if (currentDir != null && !currentDir.equals(root) && currentDir.getParentFile() != null) {
            LinearLayout upRow = new LinearLayout(this);
            upRow.setOrientation(LinearLayout.HORIZONTAL);
            upRow.setGravity(Gravity.CENTER_VERTICAL);
            upRow.setPadding(dp(12), dp(11), dp(12), dp(11));
            GradientDrawable uBg = new GradientDrawable();
            uBg.setColor(Color.parseColor("#181B26"));
            uBg.setCornerRadius(dp(9));
            uBg.setStroke(dp(1), CARD_BORDER);
            upRow.setBackground(uBg);

            TextView upTv = new TextView(this);
            upTv.setText("⬅  返回上一级文件夹");
            upTv.setTextColor(GOLD_BRIGHT);
            upTv.setTextSize(13f);
            upTv.setTypeface(Typeface.DEFAULT_BOLD);
            upRow.addView(upTv);
            upRow.setOnClickListener(v -> openDirectory(currentDir.getParentFile()));

            LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            uLp.bottomMargin = dp(8);
            listContainer.addView(upRow, uLp);
        }

        List<FolderEntry> snap;
        synchronized (currentEntries) { snap = new ArrayList<>(currentEntries); }

        int shown = 0;
        for (FolderEntry fe : snap) {
            if (onlyNeedsFix && fe.isAlbum() && !fe.needsFix()) continue;
            shown++;

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(10), dp(10), dp(10), dp(10));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(CARD_SURFACE);
            bg.setCornerRadius(dp(10));
            bg.setStroke(dp(1), fe.needsFix() ? Color.parseColor("#543E1D") : CARD_BORDER);
            card.setBackground(bg);

            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
            thumb.setBackgroundColor(BG_OBSIDIAN);
            if (fe.thumb != null) thumb.setImageBitmap(fe.thumb);
            else thumb.setImageResource(R.mipmap.ic_launcher);
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(dp(54), dp(54));
            tLp.rightMargin = dp(10);
            card.addView(thumb, tLp);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);

            TextView titleTv = new TextView(this);
            titleTv.setText((fe.isAlbum() ? "" : "📁 ") + fe.name);
            titleTv.setTextColor(TEXT_WHITE);
            titleTv.setTextSize(13.5f);
            titleTv.setTypeface(Typeface.DEFAULT_BOLD);
            titleTv.setMaxLines(2);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(titleTv);

            TextView subTv = new TextView(this);
            if (fe.isAlbum()) {
                List<String> parts = new ArrayList<>();
                if (!fe.flacFiles.isEmpty()) parts.add(fe.flacFiles.size() + " 首 FLAC");
                if (!fe.mp3Files.isEmpty()) parts.add(fe.mp3Files.size() + " 首 MP3");
                if (!fe.dsfFiles.isEmpty()) parts.add(fe.dsfFiles.size() + " 首 DSD");
                if (!fe.otherAudioFiles.isEmpty()) parts.add(fe.otherAudioFiles.size() + " 首其他");
                String fmt = TextUtils.join(" + ", parts);
                if (fe.subDirCount > 0) fmt += " · " + fe.subDirCount + " 个子目录";
                subTv.setText(fmt);
            } else {
                subTv.setText("分类目录 · 包含 " + fe.subDirCount + " 个子文件夹");
            }
            subTv.setTextColor(TEXT_MUTED);
            subTv.setTextSize(11.5f);
            info.addView(subTv);

            if (fe.isAlbum()) {
                TextView badge = new TextView(this);
                if (fe.coverW <= 0) {
                    badge.setText("✗ 缺内嵌封面 · 点此升级高清图");
                    badge.setTextColor(DANGER_RED);
                } else if (fe.needsFix()) {
                    badge.setText("▲ 低清 " + fe.coverW + "×" + fe.coverH + " · 点此升级 800×800");
                    badge.setTextColor(GOLD_BRIGHT);
                } else {
                    badge.setText("✓ 高清内嵌封面 " + fe.coverW + "×" + fe.coverH);
                    badge.setTextColor(EMERALD_LIGHT);
                }
                badge.setTextSize(11f);
                badge.setPadding(0, dp(2), 0, 0);
                info.addView(badge);
            }

            card.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            // Quick "整夹换图" button on album folder cards; tapping card itself enters folder to edit track-by-track!
            if (fe.isAlbum()) {
                Button quickBtn = makeDarkButton("整夹换图");
                quickBtn.setTextSize(11f);
                quickBtn.setTextColor(GOLD_BRIGHT);
                quickBtn.setPadding(dp(8), 0, dp(8), 0);
                quickBtn.setOnClickListener(v -> showFixCoverDialog(fe));
                LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
                qLp.leftMargin = dp(6);
                card.addView(quickBtn, qLp);
            }

            card.setOnClickListener(v -> openDirectory(fe.dir));

            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cLp.bottomMargin = dp(8);
            listContainer.addView(card, cLp);
        }

        // Show individual tracks inside the current folder so the user can fix covers one by one!
        List<TrackEntry> trackSnap;
        synchronized (currentTracks) { trackSnap = new ArrayList<>(currentTracks); }
        if (!trackSnap.isEmpty()) {
            TextView hdr = new TextView(this);
            hdr.setText("当前目录曲目（点击单曲可逐首独立换封面）：");
            hdr.setTextColor(TEXT_MUTED);
            hdr.setTextSize(11.5f);
            hdr.setPadding(dp(2), dp(4), dp(2), dp(8));
            listContainer.addView(hdr);

            for (TrackEntry te : trackSnap) {
                if (onlyNeedsFix && !te.needsFix()) continue;
                shown++;

                LinearLayout tCard = new LinearLayout(this);
                tCard.setOrientation(LinearLayout.HORIZONTAL);
                tCard.setGravity(Gravity.CENTER_VERTICAL);
                tCard.setPadding(dp(10), dp(9), dp(10), dp(9));
                GradientDrawable tBg = new GradientDrawable();
                tBg.setColor(CARD_SURFACE);
                tBg.setCornerRadius(dp(10));
                tBg.setStroke(dp(1), te.needsFix() ? Color.parseColor("#543E1D") : CARD_BORDER);
                tCard.setBackground(tBg);

                ImageView tThumb = new ImageView(this);
                tThumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
                tThumb.setBackgroundColor(BG_OBSIDIAN);
                if (te.thumb != null) tThumb.setImageBitmap(te.thumb);
                else tThumb.setImageResource(R.mipmap.ic_launcher);
                LinearLayout.LayoutParams ttLp = new LinearLayout.LayoutParams(dp(48), dp(48));
                ttLp.rightMargin = dp(10);
                tCard.addView(tThumb, ttLp);

                LinearLayout tInfo = new LinearLayout(this);
                tInfo.setOrientation(LinearLayout.VERTICAL);

                TextView nameTv = new TextView(this);
                nameTv.setText(te.displayName);
                nameTv.setTextColor(TEXT_WHITE);
                nameTv.setTextSize(13f);
                nameTv.setMaxLines(2);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                tInfo.addView(nameTv);

                TextView tBadge = new TextView(this);
                String fmtTag = te.isDsf ? " (DSD 原生)" : (te.isMp3 ? " (MP3)" : "");
                if (!te.canEmbed()) {
                    tBadge.setText((te.coverW > 0 ? (te.coverW + "×" + te.coverH + " · ") : "") + "暂不支持此格式内嵌（支持 FLAC / MP3 / DSF）");
                    tBadge.setTextColor(TEXT_SUBTLE);
                } else if (te.coverW <= 0) {
                    tBadge.setText("✗ 缺内嵌封面 · 点此单独换高清图" + fmtTag);
                    tBadge.setTextColor(DANGER_RED);
                } else if (te.needsFix()) {
                    tBadge.setText("▲ 低清 " + te.coverW + "×" + te.coverH + " · 点此升级高清" + fmtTag);
                    tBadge.setTextColor(GOLD_BRIGHT);
                } else {
                    tBadge.setText("✓ 高清内嵌封面 " + te.coverW + "×" + te.coverH + fmtTag);
                    tBadge.setTextColor(EMERALD_LIGHT);
                }
                tBadge.setTextSize(11f);
                tBadge.setPadding(0, dp(2), 0, 0);
                tInfo.addView(tBadge);

                tCard.addView(tInfo, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                tCard.setOnClickListener(v -> {
                    if (!te.canEmbed()) {
                        Toast.makeText(this, "目前支持 FLAC、MP3、DSF(DSD) 无损内嵌，绝不转码", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    showFixSingleTrackDialog(te);
                });

                LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tcLp.bottomMargin = dp(7);
                listContainer.addView(tCard, tcLp);
            }
        }

        if (shown == 0) {
            TextView empty = new TextView(this);
            empty.setText(onlyNeedsFix ? "当前目录下没有缺封面或低清内容 ✓" : "当前目录为空");
            empty.setTextColor(TEXT_MUTED);
            empty.setTextSize(13f);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(12), dp(28), dp(12), dp(28));
            listContainer.addView(empty);
        }
    }

    private void showFixSingleTrackDialog(TrackEntry te) {
        // Strip leading track numbers ("01 - ", "1-02 - ") & file extension for clean search default
        String cleanQuery = te.displayName
                .replaceFirst("\\.[^.]+$", "")
                .replaceFirst("^(?:\\d+[-.])?\\d+\\s*[-._、]\\s*", "")
                .trim();
        FolderEntry singleWrapper = new FolderEntry();
        singleWrapper.dir = te.file.getParentFile();
        singleWrapper.name = cleanQuery.isEmpty() ? te.displayName : cleanQuery;
        singleWrapper.thumb = te.thumb;
        if (te.isFlac) singleWrapper.flacFiles.add(te.file);
        else if (te.isMp3) singleWrapper.mp3Files.add(te.file);
        else if (te.isDsf) singleWrapper.dsfFiles.add(te.file);
        showFixCoverDialogInternal(singleWrapper, te);
    }

    private void showFixCoverDialog(FolderEntry af) {
        showFixCoverDialogInternal(af, null);
    }

    private void showFixCoverDialogInternal(FolderEntry af, TrackEntry singleTrack) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(12), dp(14), dp(8));
        root.setBackgroundColor(BG_OBSIDIAN);

        GradientDrawable inBg = new GradientDrawable();
        inBg.setColor(CARD_SURFACE);
        inBg.setCornerRadius(dp(8));
        inBg.setStroke(dp(1), CARD_BORDER);

        // Auto-split "A - B" or "A-B" into fields cleanly (search engine automatically handles both 曲名-歌手 and 歌手-曲名!)
        String initTrack = singleTrack != null ? af.name : "";
        String initAlbum = singleTrack == null ? af.name : "";
        String initArtist = "";
        String[] sp = null;
        if (af.name.contains(" - ")) {
            sp = af.name.split(" - ", 2);
        } else if (af.name.contains("-")) {
            int idx = af.name.indexOf('-');
            if (idx > 0 && idx < af.name.length() - 1) {
                sp = new String[]{af.name.substring(0, idx), af.name.substring(idx + 1)};
            }
        }
        if (sp != null) {
            initArtist = sp[0].trim();
            if (singleTrack != null) initTrack = sp[1].trim();
            else initAlbum = sp[1].trim();
        }

        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText qEt = new EditText(this);
        qEt.setText(initTrack);
        qEt.setHint("歌曲名 / 作品名（选填，支持模糊）");
        qEt.setTextColor(TEXT_WHITE);
        qEt.setHintTextColor(TEXT_SUBTLE);
        qEt.setTextSize(12.5f);
        qEt.setSingleLine(true);
        qEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        qEt.setPadding(dp(10), dp(7), dp(10), dp(7));
        qEt.setBackground(inBg);
        searchRow.addView(qEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button goBtn = makeGoldButton("搜索");
        LinearLayout.LayoutParams gbLp = new LinearLayout.LayoutParams(dp(68), dp(36));
        gbLp.leftMargin = dp(8);
        searchRow.addView(goBtn, gbLp);
        root.addView(searchRow);

        EditText albEt = new EditText(this);
        albEt.setText(initAlbum);
        albEt.setHint("专辑名（选填，如 Carnegie Hall / 叶惠美）");
        albEt.setTextColor(TEXT_WHITE);
        albEt.setHintTextColor(TEXT_SUBTLE);
        albEt.setTextSize(12.5f);
        albEt.setSingleLine(true);
        albEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        albEt.setPadding(dp(10), dp(7), dp(10), dp(7));
        albEt.setBackground(inBg);
        LinearLayout.LayoutParams albLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        albLp.topMargin = dp(6);
        root.addView(albEt, albLp);

        EditText artEt = new EditText(this);
        artEt.setText(initArtist);
        artEt.setHint("歌手 / 演奏家 / 指挥家 / 乐团（选填）");
        artEt.setTextColor(TEXT_WHITE);
        artEt.setHintTextColor(TEXT_SUBTLE);
        artEt.setTextSize(12.5f);
        artEt.setSingleLine(true);
        artEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        artEt.setPadding(dp(10), dp(7), dp(10), dp(7));
        artEt.setBackground(inBg);
        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        artLp.topMargin = dp(6);
        root.addView(artEt, artLp);

        TextView statusTv = new TextView(this);
        statusTv.setText("正在多源模糊搜索并按相似度排序...");
        statusTv.setTextColor(GOLD_PRIMARY);
        statusTv.setTextSize(11.5f);
        statusTv.setPadding(0, dp(8), 0, dp(6));
        root.addView(statusTv);

        ScrollView sc = new ScrollView(this);
        LinearLayout resBox = new LinearLayout(this);
        resBox.setOrientation(LinearLayout.VERTICAL);
        sc.addView(resBox);
        root.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(290)));

        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle((singleTrack != null ? "单曲换封面：" : "整夹换封面：") + af.name)
                .setView(root)
                .setNegativeButton("关闭", null)
                .create();

        final AtomicInteger runId = new AtomicInteger(0);
        Runnable doSearch = () -> {
            hideKeyboard(qEt);
            String kwTrack = qEt.getText().toString().trim();
            String kwAlb = albEt.getText().toString().trim();
            String kwArt = artEt.getText().toString().trim();
            if (kwTrack.isEmpty() && kwAlb.isEmpty() && kwArt.isEmpty()) return;
            final int id = runId.incrementAndGet();
            statusTv.setText("正在多源模糊检索并按相似度排序...");
            resBox.removeAllViews();
            new Thread(() -> {
                long localDurMs = 0;
                if (singleTrack != null) {
                    if (singleTrack.durationMs <= 0) {
                        singleTrack.durationMs = FlacMetadataRewriter.readDurationMs(singleTrack.file);
                    }
                    localDurMs = singleTrack.durationMs;
                }
                List<CoverSearchEngine.CoverCandidate> list = CoverSearchEngine.search(
                        kwTrack, kwAlb, kwArt, singleTrack != null, localDurMs);
                runOnUiThread(() -> {
                    if (id != runId.get()) return;
                    if (list.isEmpty()) {
                        statusTv.setText("未找到封面，可尝试只保留核心词（如只填专辑名或演奏家）重试。");
                        return;
                    }
                    statusTv.setText("按相似度排序共 " + list.size() + " 张候选封面（原图同款将自动置顶）：");
                    List<ImageView> ivs = new ArrayList<>();
                    List<TextView> resBadges = new ArrayList<>();
                    List<LinearLayout> rowViews = new ArrayList<>();
                    final AtomicInteger visualMatchCount = new AtomicInteger(0);
                    for (CoverSearchEngine.CoverCandidate c : list) {
                        LinearLayout row = new LinearLayout(this);
                        row.setTag(c);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setPadding(dp(8), dp(8), dp(8), dp(8));
                        GradientDrawable rBg = new GradientDrawable();
                        rBg.setColor(CARD_SURFACE);
                        rBg.setCornerRadius(dp(9));
                        rBg.setStroke(dp(1), CARD_BORDER);
                        row.setBackground(rBg);

                        ImageView iv = new ImageView(this);
                        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        iv.setBackgroundColor(BG_OBSIDIAN);
                        iv.setImageResource(R.mipmap.ic_launcher);
                        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(60), dp(60));
                        ivLp.rightMargin = dp(10);
                        row.addView(iv, ivLp);
                        ivs.add(iv);

                        LinearLayout col = new LinearLayout(this);
                        col.setOrientation(LinearLayout.VERTICAL);
                        TextView t1 = new TextView(this);
                        String dispTitle = c.title;
                        if (!c.album.isEmpty() && !c.album.equalsIgnoreCase(c.title)) {
                            dispTitle = c.title + " · " + c.album;
                        }
                        t1.setText(dispTitle);
                        t1.setTextColor(TEXT_WHITE);
                        t1.setTextSize(13f);
                        t1.setTypeface(Typeface.DEFAULT_BOLD);
                        t1.setMaxLines(2);
                        t1.setEllipsize(TextUtils.TruncateAt.END);
                        col.addView(t1);

                        TextView t2 = new TextView(this);
                        String durStr = "";
                        if (c.durationMs > 0) {
                            long sec = c.durationMs / 1000;
                            durStr = String.format(Locale.US, " · %d:%02d", sec / 60, sec % 60);
                            if (c.durationMatched) durStr += " ⏱时长吻合";
                        }
                        t2.setText((c.artist.isEmpty() ? "未知艺术家" : c.artist)
                                + (c.year.isEmpty() ? "" : (" · " + c.year)) + durStr);
                        t2.setTextColor(c.durationMatched ? EMERALD_LIGHT : TEXT_MUTED);
                        t2.setTextSize(11f);
                        t2.setMaxLines(1);
                        t2.setEllipsize(TextUtils.TruncateAt.END);
                        col.addView(t2);

                        TextView resTv = new TextView(this);
                        resTv.setText(c.source + " · 检测分辨率中...");
                        resTv.setTextColor(GOLD_PRIMARY);
                        resTv.setTextSize(11f);
                        resTv.setPadding(0, dp(2), 0, 0);
                        col.addView(resTv);
                        resBadges.add(resTv);

                        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        row.setOnClickListener(v -> showCoverPreviewDialog(af, singleTrack, c, statusTv, dlg));

                        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        rLp.bottomMargin = dp(7);
                        resBox.addView(row, rLp);
                        rowViews.add(row);
                    }

                    // Stream real cover thumbnails + exact pixel resolutions + visual similarity in parallel (4 workers)!
                    // Automatically retries any failed/unfinished covers when returning from background!
                    final Bitmap refThumb = (singleTrack != null && singleTrack.thumb != null) ? singleTrack.thumb : af.thumb;
                    final java.util.concurrent.atomic.AtomicBoolean loadingThumbs = new java.util.concurrent.atomic.AtomicBoolean(false);
                    Runnable loadMissingThumbs = () -> {
                        if (id != runId.get() || !loadingThumbs.compareAndSet(false, true)) return;
                        new Thread(() -> {
                            try {
                                java.util.concurrent.ExecutorService imgPool = java.util.concurrent.Executors.newFixedThreadPool(4);
                                java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(list.size());
                                for (int i = 0; i < list.size(); i++) {
                                    final CoverSearchEngine.CoverCandidate c = list.get(i);
                                    final ImageView iv = ivs.get(i);
                                    final TextView rTv = resBadges.get(i);
                                    final LinearLayout rowView = rowViews.get(i);
                                    if (c.thumbBitmap != null) {
                                        latch.countDown();
                                        continue;
                                    }
                                    imgPool.execute(() -> {
                                        try {
                                            if (id != runId.get()) return;
                                            runOnUiThread(() -> {
                                                if (id == runId.get() && c.thumbBitmap == null) {
                                                    rTv.setText(c.source + " · 加载中...");
                                                    rTv.setTextColor(GOLD_PRIMARY);
                                                }
                                            });
                                            boolean ok = CoverSearchEngine.fetchCandidateImageAndSize(c);
                                            if (ok && refThumb != null && c.thumbBitmap != null) {
                                                c.visualSim = CoverSearchEngine.computeVisualSimilarity(refThumb, c.thumbBitmap);
                                            }
                                            if (id != runId.get()) return;
                                            runOnUiThread(() -> {
                                                if (id != runId.get()) return;
                                                if (ok && c.thumbBitmap != null) {
                                                    iv.setImageBitmap(c.thumbBitmap);
                                                    boolean hd = (c.hdWidth >= 600 && c.hdHeight >= 600);
                                                    boolean isVisualMatch = (c.visualSim >= 78);
                                                    String simTag = isVisualMatch ? (" · 🎨原图同款 " + c.visualSim + "%") : "";
                                                    rTv.setText(c.source + " · " + c.hdWidth + "×" + c.hdHeight
                                                            + (hd ? " 高清 ✓" : " 低清") + simTag);
                                                    rTv.setTextColor(isVisualMatch ? GOLD_BRIGHT : (hd ? EMERALD_LIGHT : GOLD_BRIGHT));

                                                    if (isVisualMatch) {
                                                        GradientDrawable goldBg = new GradientDrawable();
                                                        goldBg.setColor(Color.parseColor("#1A1710"));
                                                        goldBg.setCornerRadius(dp(9));
                                                        goldBg.setStroke(dp(1), GOLD_PRIMARY);
                                                        rowView.setBackground(goldBg);

                                                        int curIdx = resBox.indexOfChild(rowView);
                                                        if (curIdx >= 0) {
                                                            int targetIdx = 0;
                                                            for (int k = 0; k < resBox.getChildCount(); k++) {
                                                                View child = resBox.getChildAt(k);
                                                                if (child == rowView) continue;
                                                                Object tag = child.getTag();
                                                                if (tag instanceof CoverSearchEngine.CoverCandidate) {
                                                                    CoverSearchEngine.CoverCandidate other = (CoverSearchEngine.CoverCandidate) tag;
                                                                    if (other.visualSim >= 78) {
                                                                        int spOther = CoverSearchEngine.getSourcePriority(other.source);
                                                                        int spCur = CoverSearchEngine.getSourcePriority(c.source);
                                                                        boolean otherAhead = (other.visualSim > c.visualSim + 2)
                                                                                || (Math.abs(other.visualSim - c.visualSim) <= 2
                                                                                && (spOther > spCur || (spOther == spCur && other.hdWidth > c.hdWidth)));
                                                                        if (otherAhead) targetIdx++;
                                                                        else break;
                                                                    } else {
                                                                        break;
                                                                    }
                                                                }
                                                            }
                                                            if (curIdx != targetIdx) {
                                                                ViewGroup.LayoutParams lp = rowView.getLayoutParams();
                                                                resBox.removeView(rowView);
                                                                resBox.addView(rowView, targetIdx, lp);
                                                            }
                                                        }
                                                        int mc = visualMatchCount.incrementAndGet();
                                                        statusTv.setText("🎨 已置顶 " + mc + " 张原图同款 · 共 " + list.size() + " 张候选封面：");
                                                    }
                                                } else {
                                                    rTv.setText(c.source + " · 暂未加载（切回前台自动重试）");
                                                    rTv.setTextColor(TEXT_SUBTLE);
                                                }
                                            });
                                        } finally {
                                            latch.countDown();
                                        }
                                    });
                                }
                                imgPool.shutdown();
                                try { latch.await(45, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                            } finally {
                                loadingThumbs.set(false);
                            }
                        }, "TagThumbs").start();
                    };
                    resumeRetryThumbs = loadMissingThumbs;
                    loadMissingThumbs.run();
                });
            }, "CoverSearch").start();
        };

        TextView.OnEditorActionListener submitListener = (v, actId, ev) -> {
            if (actId == EditorInfo.IME_ACTION_SEARCH || actId == EditorInfo.IME_ACTION_DONE) {
                doSearch.run();
                return true;
            }
            return false;
        };
        qEt.setOnEditorActionListener(submitListener);
        albEt.setOnEditorActionListener(submitListener);
        artEt.setOnEditorActionListener(submitListener);
        goBtn.setOnClickListener(v -> doSearch.run());
        dlg.setOnDismissListener(d -> resumeRetryThumbs = null);
        dlg.show();
        doSearch.run();
    }

    private void showCoverPreviewDialog(FolderEntry af, TrackEntry singleTrack,
                                        CoverSearchEngine.CoverCandidate cand,
                                        TextView parentStatusTv, AlertDialog parentDlg) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(16), dp(14), dp(16), dp(8));
        box.setBackgroundColor(BG_OBSIDIAN);

        // Large frameless FIT_CENTER pure-black cover preview (matching Walkman Roon & Walkman CD)
        ImageView bigIv = new ImageView(this);
        bigIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        bigIv.setBackgroundColor(BG_OBSIDIAN);
        if (cand.thumbBitmap != null) bigIv.setImageBitmap(cand.thumbBitmap);
        else bigIv.setImageResource(R.mipmap.ic_launcher);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(dp(220), dp(220));
        bLp.bottomMargin = dp(12);
        box.addView(bigIv, bLp);

        TextView titleTv = new TextView(this);
        titleTv.setText(cand.title);
        titleTv.setTextColor(TEXT_WHITE);
        titleTv.setTextSize(14f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setGravity(Gravity.CENTER_HORIZONTAL);
        box.addView(titleTv);

        TextView artTv = new TextView(this);
        artTv.setText((cand.artist.isEmpty() ? "" : cand.artist + " · ") + cand.source);
        artTv.setTextColor(TEXT_MUTED);
        artTv.setTextSize(12f);
        artTv.setGravity(Gravity.CENTER_HORIZONTAL);
        artTv.setPadding(0, dp(3), 0, dp(8));
        box.addView(artTv);

        TextView resTv = new TextView(this);
        if (cand.cachedDownload != null) {
            CoverSearchEngine.DownloadedCover dc = cand.cachedDownload;
            resTv.setText("原图 " + dc.origWidth + "×" + dc.origHeight
                    + "  →  写入 " + dc.outWidth + "×" + dc.outHeight + " Baseline JPEG");
            resTv.setTextColor(dc.origWidth >= 600 ? EMERALD_LIGHT : GOLD_BRIGHT);
        } else {
            resTv.setText("正在加载高清原图与分辨率...");
            resTv.setTextColor(GOLD_PRIMARY);
        }
        resTv.setTextSize(12f);
        resTv.setTypeface(Typeface.DEFAULT_BOLD);
        resTv.setGravity(Gravity.CENTER_HORIZONTAL);
        box.addView(resTv);

        if (cand.cachedDownload == null) {
            new Thread(() -> {
                boolean ok = CoverSearchEngine.fetchCandidateImageAndSize(cand);
                runOnUiThread(() -> {
                    if (ok && cand.cachedDownload != null) {
                        CoverSearchEngine.DownloadedCover dc = cand.cachedDownload;
                        bigIv.setImageBitmap(dc.previewBitmap);
                        resTv.setText("原图 " + dc.origWidth + "×" + dc.origHeight
                                + "  →  写入 " + dc.outWidth + "×" + dc.outHeight + " Baseline JPEG");
                        resTv.setTextColor(dc.origWidth >= 600 ? EMERALD_LIGHT : GOLD_BRIGHT);
                    } else {
                        resTv.setText("原图加载失败，建议换一张");
                        resTv.setTextColor(DANGER_RED);
                    }
                });
            }, "PreviewLoad").start();
        }

        // Optional Metadata Completion Panel (pre-filled from matched candidate!)
        android.widget.CheckBox writeMetaCb = new android.widget.CheckBox(this);
        writeMetaCb.setText("同时补齐/修正元数据标签（曲名 / 专辑 / 艺术家 / 年份）");
        writeMetaCb.setTextColor(GOLD_BRIGHT);
        writeMetaCb.setTextSize(12f);
        writeMetaCb.setChecked(false);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cbLp.topMargin = dp(10);
        box.addView(writeMetaCb, cbLp);

        LinearLayout metaBox = new LinearLayout(this);
        metaBox.setOrientation(LinearLayout.VERTICAL);
        metaBox.setVisibility(View.GONE);
        metaBox.setPadding(0, dp(4), 0, 0);

        GradientDrawable mBg = new GradientDrawable();
        mBg.setColor(CARD_SURFACE);
        mBg.setCornerRadius(dp(7));
        mBg.setStroke(dp(1), CARD_BORDER);

        EditText mTitleEt = makeMetaEdit(singleTrack != null ? cand.title : "", "曲名（整夹模式留空以保留各首原曲名）", mBg);
        EditText mAlbumEt = makeMetaEdit(cand.album.isEmpty() ? cand.title : cand.album, "专辑名（ALBUM）", mBg);
        EditText mArtistEt = makeMetaEdit(cand.artist, "艺术家（ARTIST）", mBg);
        EditText mYearEt = makeMetaEdit(cand.year, "发行年份（如 2016，选填）", mBg);
        EditText mTrackEt = makeMetaEdit(singleTrack != null ? cand.trackNumber : "", "曲目号（如 1，选填）", mBg);

        if (singleTrack != null) metaBox.addView(mTitleEt, makeMetaLp());
        metaBox.addView(mAlbumEt, makeMetaLp());
        metaBox.addView(mArtistEt, makeMetaLp());
        metaBox.addView(mYearEt, makeMetaLp());
        if (singleTrack != null) metaBox.addView(mTrackEt, makeMetaLp());

        // Optional file renaming synced with updated metadata (default ON when writing metadata)
        android.widget.CheckBox renameFilesCb = new android.widget.CheckBox(this);
        renameFilesCb.setText("同时按新曲名/曲号同步重命名音频文件");
        renameFilesCb.setTextColor(GOLD_BRIGHT);
        renameFilesCb.setTextSize(11.5f);
        renameFilesCb.setChecked(true);
        metaBox.addView(renameFilesCb, makeMetaLp());

        // Optional outer album folder renaming (default OFF, whole-folder mode only!)
        android.widget.CheckBox renameFolderCb = new android.widget.CheckBox(this);
        renameFolderCb.setText("同时按「艺术家 - 专辑名」重命名最外层文件夹");
        renameFolderCb.setTextColor(GOLD_PRIMARY);
        renameFolderCb.setTextSize(11.5f);
        renameFolderCb.setChecked(false);
        if (singleTrack == null) {
            metaBox.addView(renameFolderCb, makeMetaLp());
        }

        // Optional per-track matching checkbox ONLY for whole-folder mode (default OFF!)
        android.widget.CheckBox matchPerTrackCb = new android.widget.CheckBox(this);
        matchPerTrackCb.setText("进阶：拉取官方曲目表，按时长逐首补齐曲名与曲号（先预览确认）");
        matchPerTrackCb.setTextColor(EMERALD_LIGHT);
        matchPerTrackCb.setTextSize(11.5f);
        matchPerTrackCb.setChecked(false);
        if (singleTrack == null && cand.albumId != null && !cand.albumId.isEmpty()) {
            metaBox.addView(matchPerTrackCb, makeMetaLp());
        }
        box.addView(metaBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        writeMetaCb.setOnCheckedChangeListener((b, chk) -> metaBox.setVisibility(chk ? View.VISIBLE : View.GONE));

        ScrollView previewScroll = new ScrollView(this);
        previewScroll.addView(box);

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("高清封面预览")
                .setView(previewScroll)
                .setNegativeButton("返回换一张", null)
                .setPositiveButton(singleTrack != null ? "确认写入此单曲" : "确认写入整张专辑",
                        (d, w) -> {
                            boolean doMeta = writeMetaCb.isChecked();
                            boolean doRename = doMeta && renameFilesCb.isChecked();
                            boolean doRenameFolder = doMeta && singleTrack == null && renameFolderCb.isChecked();
                            String nTitle = (doMeta && singleTrack != null) ? mTitleEt.getText().toString().trim() : null;
                            String nAlbum = doMeta ? mAlbumEt.getText().toString().trim() : null;
                            String nArtist = doMeta ? mArtistEt.getText().toString().trim() : null;
                            String nYear = doMeta ? mYearEt.getText().toString().trim() : null;
                            String nTrack = (doMeta && singleTrack != null) ? mTrackEt.getText().toString().trim() : null;
                            if (doMeta && singleTrack == null && matchPerTrackCb.isChecked()) {
                                launchAlbumTracklistMatchPreview(af, cand, nAlbum, nArtist, nYear, doRename, doRenameFolder, parentStatusTv, parentDlg);
                            } else {
                                applyCoverToAlbum(af, singleTrack, cand, nTitle, nAlbum, nArtist, nYear, nTrack, doRename, doRenameFolder, null, parentStatusTv, parentDlg);
                            }
                        })
                .show();
    }

    private void launchAlbumTracklistMatchPreview(FolderEntry af, CoverSearchEngine.CoverCandidate cand,
                                                  String nAlbum, String nArtist, String nYear,
                                                  boolean doRename, boolean doRenameFolder,
                                                  TextView parentStatusTv, AlertDialog parentDlg) {
        LinearLayout loadBox = new LinearLayout(this);
        loadBox.setOrientation(LinearLayout.HORIZONTAL);
        loadBox.setGravity(Gravity.CENTER_VERTICAL);
        loadBox.setPadding(dp(18), dp(18), dp(18), dp(16));
        loadBox.setBackgroundColor(BG_OBSIDIAN);

        android.widget.ProgressBar spinner = new android.widget.ProgressBar(this);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(dp(28), dp(28));
        spLp.rightMargin = dp(14);
        loadBox.addView(spinner, spLp);

        TextView loadTv = new TextView(this);
        loadTv.setText("步骤 1/2：正在从 " + cand.source + " 拉取官方曲目表...");
        loadTv.setTextColor(GOLD_BRIGHT);
        loadTv.setTextSize(12.5f);
        loadBox.addView(loadTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        AlertDialog loadingDlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("正在获取专辑元数据")
                .setView(loadBox)
                .setCancelable(false)
                .setNegativeButton("取消", (d, w) -> cancelled.set(true))
                .create();
        loadingDlg.show();

        new Thread(() -> {
            List<CoverSearchEngine.AlbumTrack> remote = CoverSearchEngine.fetchAlbumTracklist(cand);
            if (cancelled.get()) return;

            List<File> allLocal = new ArrayList<>();
            allLocal.addAll(af.flacFiles);
            allLocal.addAll(af.mp3Files);
            allLocal.addAll(af.dsfFiles);
            java.util.Collections.sort(allLocal, Comparator.comparing(f -> f.getName().toLowerCase(Locale.US)));

            if (remote.isEmpty()) {
                runOnUiThread(() -> {
                    if (loadingDlg.isShowing()) loadingDlg.dismiss();
                    if (cancelled.get()) return;
                    new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("未获取到官方曲目表")
                            .setMessage("该来源未返回完整分轨曲目表。是否仅写入高清封面与专辑/艺术家/年份（保留各首原曲名）？")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("仅写封面与专辑信息", (d, w) ->
                                    applyCoverToAlbum(af, null, cand, null, nAlbum, nArtist, nYear, null, false, doRenameFolder, null, parentStatusTv, parentDlg))
                            .show();
                });
                return;
            }

            runOnUiThread(() -> loadTv.setText("步骤 2/2：已拉取 " + remote.size() + " 首官方曲目，正在读取本地 " + allLocal.size() + " 首时长并智能对齐..."));
            List<CoverSearchEngine.TrackMatch> matches = CoverSearchEngine.matchLocalFilesToTracklist(allLocal, remote);
            if (cancelled.get()) return;

            runOnUiThread(() -> {
                if (loadingDlg.isShowing()) loadingDlg.dismiss();
                if (!cancelled.get()) {
                    showAlbumTracklistPreviewDialog(af, cand, nAlbum, nArtist, nYear, doRename, doRenameFolder, remote, matches, parentStatusTv, parentDlg);
                }
            });
        }, "TracklistMatch").start();
    }

    private void showAlbumTracklistPreviewDialog(FolderEntry af, CoverSearchEngine.CoverCandidate cand,
                                                 String nAlbum, String nArtist, String nYear,
                                                 boolean doRename, boolean doRenameFolder,
                                                 List<CoverSearchEngine.AlbumTrack> remoteTracks,
                                                 List<CoverSearchEngine.TrackMatch> matches,
                                                 TextView parentStatusTv, AlertDialog parentDlg) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(10), dp(12), dp(8));
        root.setBackgroundColor(BG_OBSIDIAN);

        TextView hdr = new TextView(this);
        hdr.setTextColor(GOLD_BRIGHT);
        hdr.setTextSize(11.5f);
        hdr.setPadding(dp(2), 0, dp(2), dp(6));
        root.addView(hdr);

        // Compact quick-action bar: "按顺序对应" | "全选 / 全不选"
        LinearLayout quickBar = new LinearLayout(this);
        quickBar.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams qbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qbLp.bottomMargin = dp(8);

        Button seqBtn = makeDarkButton("按顺序一一对应");
        seqBtn.setTextSize(11.5f);
        seqBtn.setTextColor(GOLD_BRIGHT);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, dp(32), 1f);
        sLp.rightMargin = dp(6);
        quickBar.addView(seqBtn, sLp);

        Button toggleAllBtn = makeDarkButton("全选 / 取消全选");
        toggleAllBtn.setTextSize(11.5f);
        quickBar.addView(toggleAllBtn, new LinearLayout.LayoutParams(0, dp(32), 1f));
        root.addView(quickBar, qbLp);

        ScrollView sc = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        sc.addView(box);
        root.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(310)));

        final Runnable[] renderRows = new Runnable[1];
        renderRows[0] = () -> {
            box.removeAllViews();
            int matchedCnt = 0;
            int checkedCnt = 0;
            for (CoverSearchEngine.TrackMatch m : matches) {
                if (m.matched != null) matchedCnt++;
                if (m.applyMeta && m.matched != null) checkedCnt++;
            }
            hdr.setText("官方共 " + remoteTracks.size() + " 首 · 已匹配 " + matchedCnt + "/" + matches.size()
                    + "（已勾选 " + checkedCnt + " 首）。点任意行的「选曲」可手动指定：");

            for (CoverSearchEngine.TrackMatch tm : matches) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(7), dp(7), dp(7), dp(7));
                GradientDrawable rBg = new GradientDrawable();
                rBg.setColor(CARD_SURFACE);
                rBg.setCornerRadius(dp(8));
                rBg.setStroke(dp(1), (tm.applyMeta && tm.matched != null) ? GOLD_PRIMARY : CARD_BORDER);
                row.setBackground(rBg);

                android.widget.CheckBox cb = new android.widget.CheckBox(this);
                cb.setChecked(tm.applyMeta && tm.matched != null);
                cb.setEnabled(tm.matched != null);
                cb.setOnCheckedChangeListener((b, chk) -> {
                    tm.applyMeta = chk;
                    rBg.setStroke(dp(1), chk ? GOLD_PRIMARY : CARD_BORDER);
                });
                row.addView(cb);

                LinearLayout col = new LinearLayout(this);
                col.setOrientation(LinearLayout.VERTICAL);

                TextView fTv = new TextView(this);
                String lDur = tm.localDurationMs > 0
                        ? String.format(Locale.US, " (%d:%02d)", (tm.localDurationMs / 1000) / 60, (tm.localDurationMs / 1000) % 60)
                        : "";
                fTv.setText(tm.file.getName() + lDur);
                fTv.setTextColor(TEXT_MUTED);
                fTv.setTextSize(11f);
                fTv.setMaxLines(1);
                fTv.setEllipsize(TextUtils.TruncateAt.END);
                col.addView(fTv);

                TextView mTv = new TextView(this);
                if (tm.matched != null) {
                    String rDur = tm.matched.durationMs > 0
                            ? String.format(Locale.US, " (%d:%02d)", (tm.matched.durationMs / 1000) / 60, (tm.matched.durationMs / 1000) % 60)
                            : "";
                    mTv.setText("→ #" + String.format(Locale.US, "%02d", tm.matched.trackNum) + " · " + tm.matched.title
                            + rDur + (tm.durationMatched ? " ⏱" : ""));
                    mTv.setTextColor(tm.durationMatched ? EMERALD_LIGHT : TEXT_WHITE);
                } else {
                    mTv.setText("— 未匹配（点右侧「选曲」手动指定）");
                    mTv.setTextColor(GOLD_PRIMARY);
                }
                mTv.setTextSize(11.8f);
                mTv.setTypeface(tm.matched != null ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                mTv.setMaxLines(2);
                mTv.setEllipsize(TextUtils.TruncateAt.END);
                col.addView(mTv);

                col.setOnClickListener(v -> showManualTrackPicker(tm, remoteTracks, matches, renderRows[0]));
                row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                Button pickBtn = makeDarkButton("选曲 ▾");
                pickBtn.setTextSize(10.5f);
                pickBtn.setTextColor(GOLD_BRIGHT);
                pickBtn.setPadding(dp(8), 0, dp(8), 0);
                pickBtn.setOnClickListener(v -> showManualTrackPicker(tm, remoteTracks, matches, renderRows[0]));
                LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30));
                pLp.leftMargin = dp(5);
                row.addView(pickBtn, pLp);

                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = dp(6);
                box.addView(row, lp);
            }
        };

        seqBtn.setOnClickListener(v -> {
            for (int i = 0; i < matches.size(); i++) {
                CoverSearchEngine.TrackMatch tm = matches.get(i);
                if (i < remoteTracks.size()) {
                    tm.matched = remoteTracks.get(i);
                    tm.durationMatched = (tm.localDurationMs > 0 && tm.matched.durationMs > 0
                            && Math.abs(tm.localDurationMs - tm.matched.durationMs) <= 8000);
                    tm.applyMeta = true;
                }
            }
            renderRows[0].run();
        });

        toggleAllBtn.setOnClickListener(v -> {
            boolean anyUnchecked = false;
            for (CoverSearchEngine.TrackMatch tm : matches) {
                if (tm.matched != null && !tm.applyMeta) { anyUnchecked = true; break; }
            }
            for (CoverSearchEngine.TrackMatch tm : matches) {
                if (tm.matched != null) tm.applyMeta = anyUnchecked;
            }
            renderRows[0].run();
        });

        renderRows[0].run();

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("整夹逐首曲目对齐预览")
                .setView(root)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认写入封面与已勾选元数据", (d, w) -> {
                    java.util.Map<String, CoverSearchEngine.TrackMatch> perFileMap = new java.util.HashMap<>();
                    for (CoverSearchEngine.TrackMatch tm : matches) {
                        if (tm.applyMeta && tm.matched != null) {
                            perFileMap.put(tm.file.getAbsolutePath(), tm);
                        }
                    }
                    applyCoverToAlbum(af, null, cand, null, nAlbum, nArtist, nYear, null, doRename, doRenameFolder, perFileMap, parentStatusTv, parentDlg);
                })
                .show();
    }

    private void showManualTrackPicker(CoverSearchEngine.TrackMatch tm,
                                       List<CoverSearchEngine.AlbumTrack> remoteTracks,
                                       List<CoverSearchEngine.TrackMatch> allMatches,
                                       Runnable onUpdated) {
        java.util.Set<CoverSearchEngine.AlbumTrack> usedSet = new java.util.HashSet<>();
        for (CoverSearchEngine.TrackMatch other : allMatches) {
            if (other != tm && other.matched != null) usedSet.add(other.matched);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(10), dp(12), dp(8));
        root.setBackgroundColor(BG_OBSIDIAN);

        ScrollView sc = new ScrollView(this);
        LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        sc.addView(listBox);
        root.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)));

        String lDur = tm.localDurationMs > 0
                ? String.format(Locale.US, " (%d:%02d)", (tm.localDurationMs / 1000) / 60, (tm.localDurationMs / 1000) % 60)
                : "";

        final AlertDialog[] dlgRef = new AlertDialog[1];

        // Row 0: Clear / Keep original
        LinearLayout noneCard = new LinearLayout(this);
        noneCard.setOrientation(LinearLayout.VERTICAL);
        noneCard.setPadding(dp(11), dp(9), dp(11), dp(9));
        GradientDrawable nBg = new GradientDrawable();
        nBg.setColor(Color.parseColor("#181B24"));
        nBg.setCornerRadius(dp(8));
        nBg.setStroke(dp(1), tm.matched == null ? GOLD_PRIMARY : CARD_BORDER);
        noneCard.setBackground(nBg);

        TextView noneTv = new TextView(this);
        noneTv.setText("— 不匹配（保留原曲名与曲号）");
        noneTv.setTextColor(TEXT_MUTED);
        noneTv.setTextSize(12.5f);
        noneCard.addView(noneTv);
        noneCard.setOnClickListener(v -> {
            tm.matched = null;
            tm.durationMatched = false;
            tm.applyMeta = false;
            onUpdated.run();
            if (dlgRef[0] != null) dlgRef[0].dismiss();
        });
        LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nLp.bottomMargin = dp(7);
        listBox.addView(noneCard, nLp);

        // Bordered cards for each official track
        for (CoverSearchEngine.AlbumTrack rt : remoteTracks) {
            boolean isCurrent = (rt == tm.matched);
            boolean durNear = (tm.localDurationMs > 0 && rt.durationMs > 0
                    && Math.abs(tm.localDurationMs - rt.durationMs) <= 8000);
            boolean isUsed = usedSet.contains(rt);

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(11), dp(9), dp(11), dp(9));
            GradientDrawable cBg = new GradientDrawable();
            cBg.setColor(isCurrent ? Color.parseColor("#1E1A11") : CARD_SURFACE);
            cBg.setCornerRadius(dp(8));
            cBg.setStroke(dp(1), isCurrent ? GOLD_PRIMARY : (durNear ? Color.parseColor("#2A5C48") : CARD_BORDER));
            card.setBackground(cBg);

            TextView titleTv = new TextView(this);
            titleTv.setText("#" + String.format(Locale.US, "%02d", rt.trackNum) + "  " + rt.title);
            titleTv.setTextColor(isCurrent ? GOLD_BRIGHT : (isUsed ? TEXT_MUTED : TEXT_WHITE));
            titleTv.setTextSize(12.8f);
            titleTv.setTypeface(Typeface.DEFAULT_BOLD);
            card.addView(titleTv);

            String dur = rt.durationMs > 0
                    ? String.format(Locale.US, "%d:%02d", (rt.durationMs / 1000) / 60, (rt.durationMs / 1000) % 60)
                    : "未知时长";
            List<String> tags = new ArrayList<>();
            tags.add(dur);
            if (isCurrent) tags.add("★ 当前已选");
            if (durNear) tags.add("⏱ 时长吻合");
            if (isUsed) tags.add("已被其他曲目选用");

            TextView subTv = new TextView(this);
            subTv.setText(TextUtils.join("  ·  ", tags));
            subTv.setTextColor(durNear ? EMERALD_LIGHT : (isCurrent ? GOLD_PRIMARY : TEXT_SUBTLE));
            subTv.setTextSize(11f);
            subTv.setPadding(0, dp(3), 0, 0);
            card.addView(subTv);

            card.setOnClickListener(v -> {
                tm.matched = rt;
                tm.durationMatched = durNear;
                tm.applyMeta = true;
                onUpdated.run();
                if (dlgRef[0] != null) dlgRef[0].dismiss();
            });

            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cLp.bottomMargin = dp(7);
            listBox.addView(card, cLp);
        }

        AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("为「" + tm.file.getName() + lDur + "」选曲")
                .setView(root)
                .setNegativeButton("取消", null)
                .create();
        dlgRef[0] = d;
        d.show();
    }

    private EditText makeMetaEdit(String val, String hint, GradientDrawable bg) {
        EditText et = new EditText(this);
        et.setText(val == null ? "" : val);
        et.setHint(hint);
        et.setTextColor(TEXT_WHITE);
        et.setHintTextColor(TEXT_SUBTLE);
        et.setTextSize(12f);
        et.setSingleLine(true);
        et.setPadding(dp(9), dp(6), dp(9), dp(6));
        et.setBackground(bg);
        return et;
    }

    private LinearLayout.LayoutParams makeMetaLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(5);
        return lp;
    }

    private void hideKeyboard(View anchor) {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && anchor != null) {
                imm.hideSoftInputFromWindow(anchor.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {}
    }

    private void applyCoverToAlbum(FolderEntry af, TrackEntry singleTrack,
                                   CoverSearchEngine.CoverCandidate cand,
                                   String newTitle, String newAlbum, String newArtist, String newYear, String newTrack,
                                   boolean renameFiles, boolean renameOuterFolder,
                                   java.util.Map<String, CoverSearchEngine.TrackMatch> perFileMeta,
                                   TextView statusTv, AlertDialog dlg) {
        statusTv.setText("正在无损写入高清封面...");
        new Thread(() -> {
            try {
                CoverSearchEngine.DownloadedCover dc = (cand.cachedDownload != null)
                        ? cand.cachedDownload
                        : CoverSearchEngine.downloadBaseline800(cand.hdUrl, "Discogs".equals(cand.source));
                if (dc == null || dc.baselineJpeg == null) {
                    runOnUiThread(() -> Toast.makeText(this, "封面下载失败，请换一张重试", Toast.LENGTH_SHORT).show());
                    return;
                }

                List<String> toScan = new ArrayList<>();
                if (singleTrack == null) {
                    File folderJpg = new File(af.dir, "folder.jpg");
                    try (FileOutputStream fos = new FileOutputStream(folderJpg)) {
                        fos.write(dc.baselineJpeg);
                    }
                    toScan.add(folderJpg.getAbsolutePath());
                }

                int totalToWrite = af.flacFiles.size() + af.mp3Files.size() + af.dsfFiles.size();
                int updatedFlac = 0;
                int updatedMp3 = 0;
                int updatedDsf = 0;
                int renamedCnt = 0;
                int doneCount = 0;

                for (int i = 0; i < af.flacFiles.size(); i++) {
                    File f = af.flacFiles.get(i);
                    doneCount++;
                    final int idx = doneCount;
                    CoverSearchEngine.TrackMatch pm = (perFileMeta != null) ? perFileMeta.get(f.getAbsolutePath()) : null;
                    String ft = (pm != null && pm.matched != null) ? pm.matched.title : newTitle;
                    String ftr = (pm != null && pm.matched != null && pm.matched.trackNum > 0)
                            ? String.valueOf(pm.matched.trackNum) : newTrack;
                    runOnUiThread(() -> statusTv.setText("正在无损写入 FLAC (" + idx + "/" + totalToWrite + "): " + f.getName()));
                    FlacMetadataRewriter.rewriteFlac(f, ft, newAlbum, newArtist, newYear, ftr,
                            dc.baselineJpeg, dc.outWidth, dc.outHeight);
                    File finalF = renameFiles ? renameAudioFileSafely(f, ft, newArtist, ftr, singleTrack != null) : f;
                    if (!finalF.equals(f)) {
                        af.flacFiles.set(i, finalF);
                        toScan.add(f.getAbsolutePath());
                        renamedCnt++;
                    }
                    toScan.add(finalF.getAbsolutePath());
                    if (singleTrack != null) { singleTrack.file = finalF; singleTrack.displayName = finalF.getName(); }
                    updatedFlac++;
                }
                for (int i = 0; i < af.mp3Files.size(); i++) {
                    File f = af.mp3Files.get(i);
                    doneCount++;
                    final int idx = doneCount;
                    CoverSearchEngine.TrackMatch pm = (perFileMeta != null) ? perFileMeta.get(f.getAbsolutePath()) : null;
                    String ft = (pm != null && pm.matched != null) ? pm.matched.title : newTitle;
                    String ftr = (pm != null && pm.matched != null && pm.matched.trackNum > 0)
                            ? String.valueOf(pm.matched.trackNum) : newTrack;
                    runOnUiThread(() -> statusTv.setText("正在无损写入 MP3 (" + idx + "/" + totalToWrite + "): " + f.getName()));
                    Mp3MetadataRewriter.rewriteMp3(f, ft, newAlbum, newArtist, newYear, ftr, dc.baselineJpeg);
                    File finalF = renameFiles ? renameAudioFileSafely(f, ft, newArtist, ftr, singleTrack != null) : f;
                    if (!finalF.equals(f)) {
                        af.mp3Files.set(i, finalF);
                        toScan.add(f.getAbsolutePath());
                        renamedCnt++;
                    }
                    toScan.add(finalF.getAbsolutePath());
                    if (singleTrack != null) { singleTrack.file = finalF; singleTrack.displayName = finalF.getName(); }
                    updatedMp3++;
                }
                for (int i = 0; i < af.dsfFiles.size(); i++) {
                    File f = af.dsfFiles.get(i);
                    doneCount++;
                    final int idx = doneCount;
                    CoverSearchEngine.TrackMatch pm = (perFileMeta != null) ? perFileMeta.get(f.getAbsolutePath()) : null;
                    String ft = (pm != null && pm.matched != null) ? pm.matched.title : newTitle;
                    String ftr = (pm != null && pm.matched != null && pm.matched.trackNum > 0)
                            ? String.valueOf(pm.matched.trackNum) : newTrack;
                    runOnUiThread(() -> statusTv.setText("正在原生写入 DSD (" + idx + "/" + totalToWrite + "): " + f.getName()));
                    Mp3MetadataRewriter.rewriteDsf(f, ft, newAlbum, newArtist, newYear, ftr, dc.baselineJpeg);
                    File finalF = renameFiles ? renameAudioFileSafely(f, ft, newArtist, ftr, singleTrack != null) : f;
                    if (!finalF.equals(f)) {
                        af.dsfFiles.set(i, finalF);
                        toScan.add(f.getAbsolutePath());
                        renamedCnt++;
                    }
                    toScan.add(finalF.getAbsolutePath());
                    if (singleTrack != null) { singleTrack.file = finalF; singleTrack.displayName = finalF.getName(); }
                    updatedDsf++;
                }

                boolean folderRenamed = false;
                if (singleTrack == null && renameOuterFolder && newAlbum != null && !newAlbum.trim().isEmpty()) {
                    File oldDir = af.dir;
                    File newDir = renameAlbumFolderSafely(oldDir, newArtist, newAlbum);
                    if (newDir != null && !newDir.equals(oldDir)) {
                        folderRenamed = true;
                        af.dir = newDir;
                        af.name = newDir.getName();
                        if (oldDir.equals(currentDir)) currentDir = newDir;
                        // Scan all files under the new folder path so W.Music updates immediately
                        File[] moved = newDir.listFiles();
                        if (moved != null) {
                            for (File mf : moved) {
                                if (mf.isFile()) toScan.add(mf.getAbsolutePath());
                            }
                        }
                    }
                }

                MediaScannerConnection.scanFile(this, toScan.toArray(new String[0]), null, null);

                af.coverW = dc.outWidth;
                af.coverH = dc.outHeight;
                af.thumb = dc.previewBitmap;
                if (singleTrack != null) {
                    singleTrack.coverW = dc.outWidth;
                    singleTrack.coverH = dc.outHeight;
                    singleTrack.thumb = dc.previewBitmap;
                }
                final int finalFlac = updatedFlac;
                final int finalMp3 = updatedMp3;
                final int finalDsf = updatedDsf;
                final int finalRenamed = renamedCnt;
                final boolean finalFolderRenamed = folderRenamed;
                final boolean wroteMeta = (newTitle != null || newAlbum != null || newArtist != null || newYear != null || perFileMeta != null);
                runOnUiThread(() -> {
                    dlg.dismiss();
                    if ((finalRenamed > 0 || finalFolderRenamed) && singleTrack == null) {
                        openDirectory(currentDir);
                    } else {
                        renderFolderList();
                    }
                    List<String> ps = new ArrayList<>();
                    if (finalFlac > 0) ps.add(finalFlac + " 首 FLAC");
                    if (finalMp3 > 0) ps.add(finalMp3 + " 首 MP3");
                    if (finalDsf > 0) ps.add(finalDsf + " 首 DSD");
                    String detail = TextUtils.join(" + ", ps);
                    String metaSuffix = wroteMeta ? " + 元数据已补齐" : "";
                    String renSuffix = finalRenamed > 0 ? (" + 已重命名 " + finalRenamed + " 个文件") : "";
                    String fldSuffix = finalFolderRenamed ? (" + 文件夹已改名为「" + af.name + "」") : "";
                    String msg = (singleTrack != null)
                            ? ("单曲已写入 " + dc.outWidth + "×" + dc.outHeight + " 高清封面" + metaSuffix + renSuffix + "：" + singleTrack.displayName)
                            : ("整夹已写入 " + dc.outWidth + "×" + dc.outHeight + " 高清封面（" + detail + " + folder.jpg" + metaSuffix + renSuffix + fldSuffix + "）");
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                });
            } catch (Throwable t) {
                runOnUiThread(() -> Toast.makeText(this, "写入失败：" + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "ApplyAlbumCover").start();
    }

    private File renameAudioFileSafely(File orig, String title, String artist, String trackNum, boolean singleTrackMode) {
        if (orig == null || !orig.exists() || title == null || title.trim().isEmpty()) return orig;
        String origName = orig.getName();
        int dot = origName.lastIndexOf('.');
        String ext = (dot > 0) ? origName.substring(dot) : "";

        String cleanTitle = sanitizeFileName(title);
        if (cleanTitle.isEmpty()) return orig;

        String base;
        if (!singleTrackMode && trackNum != null && !trackNum.trim().isEmpty()) {
            String numStr = trackNum.trim();
            try {
                int tn = Integer.parseInt(numStr);
                numStr = String.format(Locale.US, "%02d", tn);
            } catch (Throwable ignored) {}
            base = numStr + " - " + cleanTitle;
        } else if (singleTrackMode && artist != null && !artist.trim().isEmpty()) {
            String cleanArt = sanitizeFileName(artist);
            base = cleanArt.isEmpty() ? cleanTitle : (cleanArt + " - " + cleanTitle);
        } else {
            base = cleanTitle;
        }

        if (base.length() > 140) base = base.substring(0, 140).trim();
        String targetName = base + ext;
        if (targetName.equals(origName)) return orig;

        File parent = orig.getParentFile();
        File target = new File(parent, targetName);
        int dup = 2;
        while (target.exists() && !target.equals(orig)) {
            target = new File(parent, base + " (" + dup + ")" + ext);
            dup++;
        }
        return orig.renameTo(target) ? target : orig;
    }

    private File renameAlbumFolderSafely(File origDir, String artist, String album) {
        if (origDir == null || !origDir.exists() || !origDir.isDirectory() || album == null || album.trim().isEmpty()) {
            return origDir;
        }
        String cleanAlb = sanitizeFileName(album);
        String cleanArt = sanitizeFileName(artist);
        if (cleanAlb.isEmpty()) return origDir;

        String targetName;
        if (!cleanArt.isEmpty() && !cleanAlb.toLowerCase(Locale.US).contains(cleanArt.toLowerCase(Locale.US))) {
            targetName = cleanArt + " - " + cleanAlb;
        } else {
            targetName = cleanAlb;
        }
        if (targetName.length() > 120) targetName = targetName.substring(0, 120).trim();
        if (targetName.equals(origDir.getName())) return origDir;

        File parent = origDir.getParentFile();
        if (parent == null) return origDir;
        File target = new File(parent, targetName);
        int dup = 2;
        while (target.exists() && !target.equals(origDir)) {
            target = new File(parent, targetName + " (" + dup + ")");
            dup++;
        }
        return origDir.renameTo(target) ? target : origDir;
    }

    private String sanitizeFileName(String raw) {
        if (raw == null) return "";
        String s = raw.replaceAll("[\\\\/:*?\"<>|]", "_")
                .replaceAll("\\s+", " ")
                .trim();
        while (s.endsWith(".") || s.endsWith(" ")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private int countAutoUpgradeEligible(List<FolderEntry> folders, List<TrackEntry> tracks) {
        int n = 0;
        for (FolderEntry fe : folders) {
            if (fe.isAlbum() && fe.editableAudio() > 0 && fe.thumb != null && (fe.coverW < 1000 || fe.coverH < 1000)) {
                n++;
            }
        }
        for (TrackEntry te : tracks) {
            if (te.canEmbed() && te.thumb != null && (te.coverW < 1000 || te.coverH < 1000)) {
                n++;
            }
        }
        return n;
    }

    private static class AutoTarget {
        FolderEntry folder;
        TrackEntry track;
        String rawName;
        Bitmap refThumb;
        int curW;
        int curH;
        long localDurationMs;
        boolean singleMode;
    }

    private static class PendingUpgrade {
        AutoTarget target;
        CoverSearchEngine.CoverCandidate best;
        boolean selected = true;
    }

    private void startBatchAutoUpgrade95() {
        int lowResCnt = 0;
        int allBelow1000Cnt = 0;
        synchronized (currentEntries) {
            for (FolderEntry fe : currentEntries) {
                if (fe.isAlbum() && fe.editableAudio() > 0 && fe.thumb != null) {
                    if (fe.coverW < 1000 || fe.coverH < 1000) allBelow1000Cnt++;
                    if (fe.coverW < 600 || fe.coverH < 600) lowResCnt++;
                }
            }
        }
        synchronized (currentTracks) {
            for (TrackEntry te : currentTracks) {
                if (te.canEmbed() && te.thumb != null) {
                    if (te.coverW < 1000 || te.coverH < 1000) allBelow1000Cnt++;
                    if (te.coverW < 600 || te.coverH < 600) lowResCnt++;
                }
            }
        }

        if (allBelow1000Cnt == 0) {
            Toast.makeText(this, "当前页没有可自动升级的项目（需要已有旧封面且分辨率 < 1000px）", Toast.LENGTH_SHORT).show();
            return;
        }

        if (lowResCnt > 0 && lowResCnt < allBelow1000Cnt) {
            LinearLayout optRoot = new LinearLayout(this);
            optRoot.setOrientation(LinearLayout.VERTICAL);
            optRoot.setPadding(dp(14), dp(12), dp(14), dp(8));
            optRoot.setBackgroundColor(BG_OBSIDIAN);

            final AlertDialog[] scopeDlg = new AlertDialog[1];

            // Card 1: Low-res (< 600px) — Gold accented recommended card
            LinearLayout c1 = new LinearLayout(this);
            c1.setOrientation(LinearLayout.VERTICAL);
            c1.setPadding(dp(13), dp(11), dp(13), dp(11));
            GradientDrawable bg1 = new GradientDrawable();
            bg1.setColor(Color.parseColor("#1A1710"));
            bg1.setCornerRadius(dp(9));
            bg1.setStroke(dp(1), GOLD_PRIMARY);
            c1.setBackground(bg1);

            TextView t1 = new TextView(this);
            t1.setText("仅升级低清封面（< 600px）");
            t1.setTextColor(GOLD_BRIGHT);
            t1.setTextSize(13.5f);
            t1.setTypeface(Typeface.DEFAULT_BOLD);
            c1.addView(t1);

            TextView s1 = new TextView(this);
            s1.setText("共 " + lowResCnt + " 项 · 跳过已高清曲目，速度最快");
            s1.setTextColor(TEXT_MUTED);
            s1.setTextSize(11.5f);
            s1.setPadding(0, dp(3), 0, 0);
            c1.addView(s1);

            c1.setOnClickListener(v -> {
                if (scopeDlg[0] != null) scopeDlg[0].dismiss();
                runBatchAutoUpgrade95(600);
            });
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp1.bottomMargin = dp(9);
            optRoot.addView(c1, lp1);

            // Card 2: All < 1000px
            LinearLayout c2 = new LinearLayout(this);
            c2.setOrientation(LinearLayout.VERTICAL);
            c2.setPadding(dp(13), dp(11), dp(13), dp(11));
            GradientDrawable bg2 = new GradientDrawable();
            bg2.setColor(CARD_SURFACE);
            bg2.setCornerRadius(dp(9));
            bg2.setStroke(dp(1), CARD_BORDER);
            c2.setBackground(bg2);

            TextView t2 = new TextView(this);
            t2.setText("升级全部 < 1000px 封面");
            t2.setTextColor(TEXT_WHITE);
            t2.setTextSize(13.5f);
            t2.setTypeface(Typeface.DEFAULT_BOLD);
            c2.addView(t2);

            TextView s2 = new TextView(this);
            s2.setText("共 " + allBelow1000Cnt + " 项 · 将 600~800px 封面也一并升级到最高 1000×1000");
            s2.setTextColor(TEXT_MUTED);
            s2.setTextSize(11.5f);
            s2.setPadding(0, dp(3), 0, 0);
            c2.addView(s2);

            c2.setOnClickListener(v -> {
                if (scopeDlg[0] != null) scopeDlg[0].dismiss();
                runBatchAutoUpgrade95(1000);
            });
            optRoot.addView(c2, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("选择批量自动升级范围")
                    .setView(optRoot)
                    .setNegativeButton("取消", null)
                    .create();
            scopeDlg[0] = d;
            d.show();
        } else {
            runBatchAutoUpgrade95(1000);
        }
    }

    private void runBatchAutoUpgrade95(int maxDimThreshold) {
        List<AutoTarget> targets = new ArrayList<>();
        synchronized (currentEntries) {
            for (FolderEntry fe : currentEntries) {
                if (fe.isAlbum() && fe.editableAudio() > 0 && fe.thumb != null
                        && (fe.coverW < maxDimThreshold || fe.coverH < maxDimThreshold)) {
                    AutoTarget t = new AutoTarget();
                    t.folder = fe;
                    t.rawName = fe.name;
                    t.refThumb = fe.thumb;
                    t.curW = fe.coverW;
                    t.curH = fe.coverH;
                    t.singleMode = false;
                    targets.add(t);
                }
            }
        }
        synchronized (currentTracks) {
            for (TrackEntry te : currentTracks) {
                if (te.canEmbed() && te.thumb != null
                        && (te.coverW < maxDimThreshold || te.coverH < maxDimThreshold)) {
                    AutoTarget t = new AutoTarget();
                    t.track = te;
                    t.rawName = te.displayName
                            .replaceFirst("\\.[^.]+$", "")
                            .replaceFirst("^(?:\\d+[-.])?\\d+\\s*[-._、]\\s*", "")
                            .trim();
                    if (t.rawName.isEmpty()) t.rawName = te.displayName;
                    t.refThumb = te.thumb;
                    t.curW = te.coverW;
                    t.curH = te.coverH;
                    t.singleMode = true;
                    targets.add(t);
                }
            }
        }

        if (targets.isEmpty()) {
            Toast.makeText(this, "当前页没有符合条件的可升级项目", Toast.LENGTH_SHORT).show();
            return;
        }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(14), dp(16), dp(10));
        box.setBackgroundColor(BG_OBSIDIAN);

        TextView progTv = new TextView(this);
        progTv.setText("正在扫描匹配 " + targets.size() + " 项（仅检索预览，暂不写入文件）...");
        progTv.setTextColor(GOLD_BRIGHT);
        progTv.setTextSize(12.5f);
        progTv.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(progTv);

        android.widget.ProgressBar bar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(targets.size());
        bar.setProgress(0);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        bLp.topMargin = dp(8);
        bLp.bottomMargin = dp(10);
        box.addView(bar, bLp);

        ScrollView logScroll = new ScrollView(this);
        TextView logTv = new TextView(this);
        logTv.setTextColor(TEXT_MUTED);
        logTv.setTextSize(11.5f);
        logTv.setLineSpacing(dp(2), 1.0f);
        logScroll.addView(logTv);
        box.addView(logScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));

        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        AlertDialog scanDlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("⚡ 扫描原图 ≥95% 高清同款（预览模式）")
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("停止并预览已找到的", (d, w) -> cancelled.set(true))
                .create();
        scanDlg.show();

        new Thread(() -> {
            List<PendingUpgrade> matched = new ArrayList<>();
            int skipped = 0;
            StringBuilder logBuf = new StringBuilder();

            for (int idx = 0; idx < targets.size(); idx++) {
                if (cancelled.get()) break;
                AutoTarget tgt = targets.get(idx);
                final int step = idx + 1;
                runOnUiThread(() -> {
                    bar.setProgress(step);
                    progTv.setText("正在检索 (" + step + "/" + targets.size() + ")：" + tgt.rawName);
                });

                try {
                    // Clean bracketed audio-format noise like [Hi-Res], (FLAC), [24bit-96kHz] before splitting A - B
                    String cleanName = tgt.rawName
                            .replaceAll("[\\[【(（][^\\]】)）]*(?:flac|mp3|dsd|dsf|hi-?res|24bit|16bit|96khz|192khz|mqa|无损|母带)[^\\]】)）]*[\\]】)）]", " ")
                            .replaceAll("\\s+", " ")
                            .trim();
                    if (cleanName.isEmpty()) cleanName = tgt.rawName;

                    String qTrack = tgt.singleMode ? cleanName : "";
                    String qAlbum = tgt.singleMode ? "" : cleanName;
                    String qArtist = "";
                    String[] sp = null;
                    if (cleanName.contains(" - ")) {
                        sp = cleanName.split(" - ", 2);
                    } else if (cleanName.contains("-")) {
                        int hi = cleanName.indexOf('-');
                        if (hi > 0 && hi < cleanName.length() - 1) {
                            sp = new String[]{cleanName.substring(0, hi), cleanName.substring(hi + 1)};
                        }
                    }
                    if (sp != null) {
                        qArtist = sp[0].trim();
                        if (tgt.singleMode) qTrack = sp[1].trim();
                        else qAlbum = sp[1].trim();
                    }

                    if (tgt.singleMode && tgt.track != null) {
                        if (tgt.track.durationMs <= 0) {
                            tgt.track.durationMs = FlacMetadataRewriter.readDurationMs(tgt.track.file);
                        }
                        tgt.localDurationMs = tgt.track.durationMs;
                    }

                    List<CoverSearchEngine.CoverCandidate> cands = CoverSearchEngine.search(
                            qTrack, qAlbum, qArtist, tgt.singleMode, tgt.localDurationMs);

                    // Stage 1: Fast lightweight thumbnail screening across up to 40 candidates (5KB each -> super fast!)
                    int checkLimit = Math.min(40, cands.size());
                    if (checkLimit > 0) {
                        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(6);
                        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(checkLimit);
                        for (int k = 0; k < checkLimit; k++) {
                            final CoverSearchEngine.CoverCandidate c = cands.get(k);
                            pool.execute(() -> {
                                try {
                                    if (!cancelled.get()) {
                                        Bitmap qThumb = CoverSearchEngine.fetchQuickThumb(c);
                                        if (qThumb != null) {
                                            c.visualSim = CoverSearchEngine.computeVisualSimilarity(tgt.refThumb, qThumb);
                                            if (qThumb != c.thumbBitmap) qThumb.recycle();
                                        }
                                    }
                                } catch (Throwable ignored) {
                                } finally {
                                    latch.countDown();
                                }
                            });
                        }
                        try { latch.await(15, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        pool.shutdownNow();
                    }

                    // Stage 2: Collect all >=95% visual matches, sort by preference:
                    //   1) durationMatched (for single tracks)
                    //   2) source priority: Apple iTunes > QQ 音乐 > Discogs > Deezer > 网易云音乐
                    //   3) text similarity score & visualSim
                    // Then download full HD image for top matches and pick the first/best strictly higher-res cover!
                    List<CoverSearchEngine.CoverCandidate> simHits = new ArrayList<>();
                    for (int k = 0; k < checkLimit; k++) {
                        CoverSearchEngine.CoverCandidate c = cands.get(k);
                        if (c.visualSim >= 95) simHits.add(c);
                    }
                    java.util.Collections.sort(simHits, (a, b) -> {
                        if (tgt.singleMode && a.durationMatched != b.durationMatched) {
                            return a.durationMatched ? -1 : 1;
                        }
                        int spCmp = Integer.compare(CoverSearchEngine.getSourcePriority(b.source),
                                CoverSearchEngine.getSourcePriority(a.source));
                        if (spCmp != 0) return spCmp;
                        int scCmp = Integer.compare(b.score, a.score);
                        if (scCmp != 0) return scCmp;
                        return Integer.compare(b.visualSim, a.visualSim);
                    });

                    CoverSearchEngine.CoverCandidate best = null;
                    long curPixels = (long) tgt.curW * tgt.curH;
                    int hdTryLimit = Math.min(8, simHits.size());
                    for (int k = 0; k < hdTryLimit && !cancelled.get(); k++) {
                        CoverSearchEngine.CoverCandidate c = simHits.get(k);
                        if (!CoverSearchEngine.fetchCandidateImageAndSize(c)
                                || c.cachedDownload == null || c.cachedDownload.baselineJpeg == null) {
                            continue;
                        }
                        // Re-verify visualSim on actual HD image
                        c.visualSim = CoverSearchEngine.computeVisualSimilarity(tgt.refThumb, c.cachedDownload.previewBitmap);
                        if (c.visualSim < 95) continue;
                        long outPixels = (long) c.cachedDownload.outWidth * c.cachedDownload.outHeight;
                        if (outPixels <= curPixels) continue;

                        if (best == null) {
                            best = c;
                            // If we already got an HD (>=800px) cover from top-preferred source (Apple iTunes or QQ Music), take it immediately!
                            if (c.cachedDownload.outWidth >= 800 && CoverSearchEngine.getSourcePriority(c.source) >= 4) {
                                break;
                            }
                        } else {
                            long bestPx = (long) best.cachedDownload.outWidth * best.cachedDownload.outHeight;
                            boolean curHd = (c.cachedDownload.outWidth >= 800);
                            boolean bestHd = (best.cachedDownload.outWidth >= 800);
                            if (curHd && !bestHd) {
                                best = c;
                            } else if (curHd == bestHd) {
                                int spCur = CoverSearchEngine.getSourcePriority(c.source);
                                int spBest = CoverSearchEngine.getSourcePriority(best.source);
                                if (spCur > spBest || (spCur == spBest && outPixels > bestPx)) {
                                    best = c;
                                }
                            }
                        }
                    }

                    if (best != null) {
                        PendingUpgrade pu = new PendingUpgrade();
                        pu.target = tgt;
                        pu.best = best;
                        pu.selected = true;
                        matched.add(pu);
                        CoverSearchEngine.DownloadedCover dc = best.cachedDownload;
                        logBuf.append("✓ 匹配：").append(tgt.rawName)
                                .append("\n   ").append(tgt.curW).append("×").append(tgt.curH)
                                .append(" → ").append(dc.outWidth).append("×").append(dc.outHeight)
                                .append(" (同款 ").append(best.visualSim).append("% · ").append(best.source).append(")\n");
                    } else {
                        skipped++;
                        logBuf.append("— 无 ≥95% 更高清原图：").append(tgt.rawName).append("\n");
                    }
                } catch (Throwable t) {
                    skipped++;
                    logBuf.append("✗ 检索异常：").append(tgt.rawName).append("\n");
                }

                final String logSnap = logBuf.toString();
                runOnUiThread(() -> {
                    logTv.setText(logSnap);
                    logScroll.fullScroll(View.FOCUS_DOWN);
                });
            }

            final int finalSkip = skipped;
            runOnUiThread(() -> {
                if (scanDlg.isShowing()) scanDlg.dismiss();
                if (matched.isEmpty()) {
                    new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("扫描完成")
                            .setMessage("共扫描 " + targets.size() + " 项，未找到原图相似度 ≥ 95% 且更高清的封面，未修改任何文件。")
                            .setPositiveButton("确定", null)
                            .show();
                } else {
                    showBatchUpgradePreviewDialog(matched, finalSkip);
                }
            });
        }, "ScanUpgrade95").start();
    }

    private void showBatchUpgradePreviewDialog(List<PendingUpgrade> matched, int skippedCount) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(10), dp(12), dp(8));
        root.setBackgroundColor(BG_OBSIDIAN);

        TextView summaryTv = new TextView(this);
        summaryTv.setText("共找到 " + matched.size() + " 项原图 ≥95% 高清升级（另有 " + skippedCount + " 项已跳过）。\n请对比「旧图 → 新图」预览，勾选确认后再写入：");
        summaryTv.setTextColor(GOLD_BRIGHT);
        summaryTv.setTextSize(12f);
        summaryTv.setPadding(dp(2), 0, dp(2), dp(6));
        root.addView(summaryTv);

        // Optional batch metadata & rename toggles
        boolean hasFolderTarget = false;
        for (PendingUpgrade p : matched) {
            if (!p.target.singleMode && p.target.folder != null) { hasFolderTarget = true; break; }
        }
        LinearLayout optBox = new LinearLayout(this);
        optBox.setOrientation(LinearLayout.VERTICAL);
        optBox.setPadding(dp(8), dp(6), dp(8), dp(6));
        GradientDrawable oBg = new GradientDrawable();
        oBg.setColor(Color.parseColor("#11131A"));
        oBg.setCornerRadius(dp(8));
        oBg.setStroke(dp(1), CARD_BORDER);
        optBox.setBackground(oBg);

        android.widget.CheckBox batchMetaCb = new android.widget.CheckBox(this);
        batchMetaCb.setText("同时补齐元数据（专辑 / 艺术家 / 年份；单曲含曲名与曲号）");
        batchMetaCb.setTextColor(GOLD_BRIGHT);
        batchMetaCb.setTextSize(11.5f);
        batchMetaCb.setChecked(false);
        optBox.addView(batchMetaCb);

        LinearLayout subOptBox = new LinearLayout(this);
        subOptBox.setOrientation(LinearLayout.VERTICAL);
        subOptBox.setVisibility(View.GONE);
        subOptBox.setPadding(dp(12), 0, 0, 0);

        android.widget.CheckBox batchRenameFileCb = new android.widget.CheckBox(this);
        batchRenameFileCb.setText("同时按新曲名同步重命名单曲文件");
        batchRenameFileCb.setTextColor(EMERALD_LIGHT);
        batchRenameFileCb.setTextSize(11f);
        batchRenameFileCb.setChecked(true);
        subOptBox.addView(batchRenameFileCb);

        android.widget.CheckBox batchRenameFolderCb = new android.widget.CheckBox(this);
        batchRenameFolderCb.setText("同时按「艺术家 - 专辑名」重命名专辑文件夹");
        batchRenameFolderCb.setTextColor(GOLD_PRIMARY);
        batchRenameFolderCb.setTextSize(11f);
        batchRenameFolderCb.setChecked(false);
        if (hasFolderTarget) subOptBox.addView(batchRenameFolderCb);

        optBox.addView(subOptBox);
        batchMetaCb.setOnCheckedChangeListener((b, chk) -> subOptBox.setVisibility(chk ? View.VISIBLE : View.GONE));

        LinearLayout.LayoutParams optLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        optLp.bottomMargin = dp(8);
        root.addView(optBox, optLp);

        ScrollView scroll = new ScrollView(this);
        LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listBox);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300)));

        final AlertDialog[] dlgRef = new AlertDialog[1];

        Runnable updateConfirmBtn = () -> {
            if (dlgRef[0] == null) return;
            int cnt = 0;
            for (PendingUpgrade p : matched) if (p.selected) cnt++;
            Button pos = dlgRef[0].getButton(AlertDialog.BUTTON_POSITIVE);
            if (pos != null) {
                pos.setText("确认替换 (" + cnt + " 项)");
                pos.setEnabled(cnt > 0);
            }
        };

        for (PendingUpgrade pu : matched) {
            CoverSearchEngine.DownloadedCover dc = pu.best.cachedDownload;
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(10), dp(9), dp(10), dp(9));
            GradientDrawable cBg = new GradientDrawable();
            cBg.setColor(CARD_SURFACE);
            cBg.setCornerRadius(dp(10));
            cBg.setStroke(dp(1), GOLD_PRIMARY);
            card.setBackground(cBg);

            // Row 1: Checkbox + Name
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            android.widget.CheckBox cb = new android.widget.CheckBox(this);
            cb.setChecked(pu.selected);
            cb.setOnCheckedChangeListener((b, isChecked) -> {
                pu.selected = isChecked;
                cBg.setStroke(dp(1), isChecked ? GOLD_PRIMARY : CARD_BORDER);
                updateConfirmBtn.run();
            });
            topRow.addView(cb);

            TextView nameTv = new TextView(this);
            nameTv.setText(pu.target.rawName);
            nameTv.setTextColor(TEXT_WHITE);
            nameTv.setTextSize(13f);
            nameTv.setTypeface(Typeface.DEFAULT_BOLD);
            nameTv.setMaxLines(2);
            nameTv.setEllipsize(TextUtils.TruncateAt.END);
            topRow.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(topRow);

            // Row 2: Old Thumb -> New HD Thumb + Metadata
            LinearLayout cmpRow = new LinearLayout(this);
            cmpRow.setOrientation(LinearLayout.HORIZONTAL);
            cmpRow.setGravity(Gravity.CENTER_VERTICAL);
            cmpRow.setPadding(dp(4), dp(6), dp(4), 0);

            ImageView oldIv = new ImageView(this);
            oldIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            oldIv.setBackgroundColor(BG_OBSIDIAN);
            oldIv.setImageBitmap(pu.target.refThumb);
            cmpRow.addView(oldIv, new LinearLayout.LayoutParams(dp(58), dp(58)));

            TextView arrowTv = new TextView(this);
            arrowTv.setText("  →  ");
            arrowTv.setTextColor(GOLD_PRIMARY);
            arrowTv.setTextSize(15f);
            arrowTv.setTypeface(Typeface.DEFAULT_BOLD);
            cmpRow.addView(arrowTv);

            ImageView newIv = new ImageView(this);
            newIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            newIv.setBackgroundColor(BG_OBSIDIAN);
            newIv.setImageBitmap(dc.previewBitmap);
            LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(dp(58), dp(58));
            nLp.rightMargin = dp(10);
            cmpRow.addView(newIv, nLp);

            LinearLayout metaCol = new LinearLayout(this);
            metaCol.setOrientation(LinearLayout.VERTICAL);

            TextView resTv = new TextView(this);
            resTv.setText(pu.target.curW + "×" + pu.target.curH + "  →  " + dc.outWidth + "×" + dc.outHeight);
            resTv.setTextColor(EMERALD_LIGHT);
            resTv.setTextSize(12.5f);
            resTv.setTypeface(Typeface.DEFAULT_BOLD);
            metaCol.addView(resTv);

            TextView simTv = new TextView(this);
            simTv.setText("🎨 原图同款 " + pu.best.visualSim + "% · " + pu.best.source);
            simTv.setTextColor(GOLD_BRIGHT);
            simTv.setTextSize(11f);
            simTv.setPadding(0, dp(2), 0, 0);
            metaCol.addView(simTv);

            if (pu.target.singleMode) {
                TextView mpTv = new TextView(this);
                if (pu.best.durationMatched) {
                    long s = pu.best.durationMs / 1000;
                    mpTv.setText(String.format(Locale.US, "⏱ 时长吻合 (%d:%02d) · 曲名：%s", s / 60, s % 60, pu.best.title));
                    mpTv.setTextColor(EMERALD_LIGHT);
                } else {
                    mpTv.setText("⚠ 时长未吻合 · 仅换封面与专辑，保留原曲名与文件名");
                    mpTv.setTextColor(TEXT_MUTED);
                }
                mpTv.setTextSize(10.5f);
                mpTv.setMaxLines(2);
                mpTv.setEllipsize(TextUtils.TruncateAt.END);
                mpTv.setPadding(0, dp(2), 0, 0);
                metaCol.addView(mpTv);
            } else {
                String mPreview = (pu.best.artist.isEmpty() ? "" : (pu.best.artist + " · "))
                        + (pu.best.album.isEmpty() ? pu.best.title : pu.best.album)
                        + (pu.best.year.isEmpty() ? "" : (" (" + pu.best.year + ")"));
                if (!mPreview.trim().isEmpty()) {
                    TextView mpTv = new TextView(this);
                    mpTv.setText("标签：" + mPreview);
                    mpTv.setTextColor(TEXT_MUTED);
                    mpTv.setTextSize(10.5f);
                    mpTv.setMaxLines(1);
                    mpTv.setEllipsize(TextUtils.TruncateAt.END);
                    mpTv.setPadding(0, dp(2), 0, 0);
                    metaCol.addView(mpTv);
                }
            }

            cmpRow.addView(metaCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(cmpRow);

            card.setOnClickListener(v -> cb.setChecked(!cb.isChecked()));

            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cardLp.bottomMargin = dp(8);
            listBox.addView(card, cardLp);
        }

        AlertDialog previewDlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("批量替换预览确认")
                .setView(root)
                .setNegativeButton("取消（不修改）", null)
                .setPositiveButton("确认替换 (" + matched.size() + " 项)", (d, w) -> {
                    List<PendingUpgrade> chosen = new ArrayList<>();
                    for (PendingUpgrade p : matched) if (p.selected) chosen.add(p);
                    boolean doMeta = batchMetaCb.isChecked();
                    boolean doRenFile = doMeta && batchRenameFileCb.isChecked();
                    boolean doRenFolder = doMeta && batchRenameFolderCb.isChecked();
                    if (!chosen.isEmpty()) executeConfirmedBatchUpgrades(chosen, doMeta, doRenFile, doRenFolder);
                })
                .create();
        dlgRef[0] = previewDlg;
        previewDlg.show();
    }

    private void executeConfirmedBatchUpgrades(List<PendingUpgrade> chosen,
                                               boolean writeMeta, boolean renameFiles, boolean renameFolders) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(14), dp(16), dp(10));
        box.setBackgroundColor(BG_OBSIDIAN);

        TextView progTv = new TextView(this);
        progTv.setText("正在无损写入 " + chosen.size() + " 项高清封面" + (writeMeta ? "与元数据..." : "..."));
        progTv.setTextColor(GOLD_BRIGHT);
        progTv.setTextSize(12.5f);
        progTv.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(progTv);

        android.widget.ProgressBar bar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(chosen.size());
        bar.setProgress(0);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        bLp.topMargin = dp(8);
        box.addView(bar, bLp);

        AlertDialog writeDlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(writeMeta ? "正在无损写入封面与元数据" : "正在无损写入封面")
                .setView(box)
                .setCancelable(false)
                .create();
        writeDlg.show();

        new Thread(() -> {
            int okCnt = 0;
            int failCnt = 0;
            int renamedCnt = 0;
            List<String> allScanned = new ArrayList<>();

            for (int i = 0; i < chosen.size(); i++) {
                PendingUpgrade pu = chosen.get(i);
                AutoTarget tgt = pu.target;
                CoverSearchEngine.CoverCandidate best = pu.best;
                CoverSearchEngine.DownloadedCover dc = best.cachedDownload;
                final int step = i + 1;
                runOnUiThread(() -> {
                    bar.setProgress(step);
                    progTv.setText("正在写入 (" + step + "/" + chosen.size() + ")：" + tgt.rawName);
                });

                // SAFETY GUARD: For single tracks, ONLY overwrite TITLE / TRACKNUMBER / filename
                // when duration actually matches (prevents multi-movement classical tracks with identical covers from colliding!)
                boolean safeForTitleAndRename = (writeMeta && tgt.singleMode && best.durationMatched);
                String mTitle = (safeForTitleAndRename && !best.title.isEmpty()) ? best.title : null;
                String mAlbum = writeMeta ? (best.album.isEmpty() ? best.title : best.album) : null;
                String mArtist = (writeMeta && !best.artist.isEmpty()) ? best.artist : null;
                String mYear = (writeMeta && !best.year.isEmpty()) ? best.year : null;
                String mTrack = (safeForTitleAndRename && !best.trackNumber.isEmpty()) ? best.trackNumber : null;

                try {
                    if (tgt.singleMode && tgt.track != null) {
                        File origF = tgt.track.file;
                        if (tgt.track.isFlac) {
                            FlacMetadataRewriter.rewriteFlac(origF, mTitle, mAlbum, mArtist, mYear, mTrack,
                                    dc.baselineJpeg, dc.outWidth, dc.outHeight);
                        } else if (tgt.track.isMp3) {
                            Mp3MetadataRewriter.rewriteMp3(origF, mTitle, mAlbum, mArtist, mYear, mTrack, dc.baselineJpeg);
                        } else if (tgt.track.isDsf) {
                            Mp3MetadataRewriter.rewriteDsf(origF, mTitle, mAlbum, mArtist, mYear, mTrack, dc.baselineJpeg);
                        }
                        File finalF = (renameFiles && safeForTitleAndRename)
                                ? renameAudioFileSafely(origF, mTitle, mArtist, mTrack, true) : origF;
                        if (!finalF.equals(origF)) {
                            allScanned.add(origF.getAbsolutePath());
                            tgt.track.file = finalF;
                            tgt.track.displayName = finalF.getName();
                            renamedCnt++;
                        }
                        allScanned.add(finalF.getAbsolutePath());
                        tgt.track.coverW = dc.outWidth;
                        tgt.track.coverH = dc.outHeight;
                        tgt.track.thumb = dc.previewBitmap;
                    } else if (tgt.folder != null) {
                        File folderJpg = new File(tgt.folder.dir, "folder.jpg");
                        try (FileOutputStream fos = new FileOutputStream(folderJpg)) {
                            fos.write(dc.baselineJpeg);
                        }
                        allScanned.add(folderJpg.getAbsolutePath());
                        for (File f : tgt.folder.flacFiles) {
                            FlacMetadataRewriter.rewriteFlac(f, null, mAlbum, mArtist, mYear, null,
                                    dc.baselineJpeg, dc.outWidth, dc.outHeight);
                            allScanned.add(f.getAbsolutePath());
                        }
                        for (File f : tgt.folder.mp3Files) {
                            Mp3MetadataRewriter.rewriteMp3(f, null, mAlbum, mArtist, mYear, null, dc.baselineJpeg);
                            allScanned.add(f.getAbsolutePath());
                        }
                        for (File f : tgt.folder.dsfFiles) {
                            Mp3MetadataRewriter.rewriteDsf(f, null, mAlbum, mArtist, mYear, null, dc.baselineJpeg);
                            allScanned.add(f.getAbsolutePath());
                        }
                        if (renameFolders && mAlbum != null && !mAlbum.trim().isEmpty()) {
                            File oldDir = tgt.folder.dir;
                            File newDir = renameAlbumFolderSafely(oldDir, mArtist, mAlbum);
                            if (newDir != null && !newDir.equals(oldDir)) {
                                tgt.folder.dir = newDir;
                                tgt.folder.name = newDir.getName();
                                renamedCnt++;
                                File[] moved = newDir.listFiles();
                                if (moved != null) {
                                    for (File mf : moved) if (mf.isFile()) allScanned.add(mf.getAbsolutePath());
                                }
                            }
                        }
                        tgt.folder.coverW = dc.outWidth;
                        tgt.folder.coverH = dc.outHeight;
                        tgt.folder.thumb = dc.previewBitmap;
                    }
                    okCnt++;
                } catch (Throwable ignored) {
                    failCnt++;
                }
            }

            if (!allScanned.isEmpty()) {
                MediaScannerConnection.scanFile(this, allScanned.toArray(new String[0]), null, null);
            }

            final int fOk = okCnt;
            final int fFail = failCnt;
            final int fRen = renamedCnt;
            runOnUiThread(() -> {
                if (writeDlg.isShowing()) writeDlg.dismiss();
                if (fRen > 0) {
                    openDirectory(currentDir);
                } else {
                    renderFolderList();
                }
                int rem = countAutoUpgradeEligible(currentEntries, currentTracks);
                if (rem > 0) {
                    autoUpgradeBtn.setText("⚡ 一键自动升级当前页 " + rem + " 项（原图 ≥95% 换最高清）");
                    autoUpgradeBtn.setVisibility(View.VISIBLE);
                } else {
                    autoUpgradeBtn.setVisibility(View.GONE);
                }
                String extra = (writeMeta ? "（含元数据）" : "") + (fRen > 0 ? (" · 重命名 " + fRen + " 项") : "");
                Toast.makeText(this, "批量替换完成：成功 " + fOk + " 项" + extra
                        + (fFail > 0 ? ("，失败 " + fFail + " 项") : ""), Toast.LENGTH_LONG).show();
            });
        }, "ApplyUpgrade95").start();
    }

    private void showTokenDialog(Button btn) {
        EditText et = new EditText(this);
        et.setHint("粘贴 Discogs Personal Access Token");
        et.setText(prefs.getString("discogs_token", ""));
        et.setTextColor(TEXT_WHITE);
        et.setHintTextColor(TEXT_SUBTLE);
        et.setSingleLine(true);
        et.setPadding(dp(16), dp(14), dp(16), dp(14));

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("配置 Discogs Token（可选）")
                .setView(et)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    String tok = et.getText().toString().trim();
                    prefs.edit().putString("discogs_token", tok).apply();
                    CoverSearchEngine.setDiscogsToken(tok);
                    btn.setText(CoverSearchEngine.hasDiscogsToken() ? "✓ Discogs" : "Discogs");
                    btn.setTextColor(CoverSearchEngine.hasDiscogsToken() ? EMERALD_LIGHT : GOLD_PRIMARY);
                })
                .show();
    }

    private LinearLayout makeCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD_SURFACE);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), CARD_BORDER);
        c.setBackground(bg);
        return c;
    }

    private LinearLayout.LayoutParams makeCardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        return lp;
    }

    private Button makeGoldButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.parseColor("#11100C"));
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT, new int[]{GOLD_BRIGHT, GOLD_PRIMARY});
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
        return b;
    }

    private Button makeDarkButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setTextColor(TEXT_WHITE);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#1D212E"));
        bg.setCornerRadius(dp(8));
        bg.setStroke(dp(1), CARD_BORDER);
        b.setBackground(bg);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
