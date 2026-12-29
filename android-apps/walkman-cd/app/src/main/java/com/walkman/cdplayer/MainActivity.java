package com.walkman.cdplayer;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Walkman CD v2.0 — 3-Page Swipeable Black & Gold Flagship UI:
 * - Page 0 (Left):   Track List (tap any track to play & slide to center)
 * - Page 1 (Center): Frameless HD Cover Art + Golden-Ratio Typography + Wide SeekBar + Vector Controls
 * - Page 2 (Right):  Lossless Ripper (Internal / TF Card + Secure Dual-Pass Mode) + Manual/Auto Metadata & Eject
 */
public class MainActivity extends Activity {

    private static final String ACTION_USB_PERMISSION = "com.walkman.cdplayer.USB_PERMISSION";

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
    private UsbManager usbManager;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private UsbScsiCdDrive cdDrive;
    private SonyOffloadPlayer audioPlayer;
    private PowerManager.WakeLock wakeLock;

    private volatile UsbScsiCdDrive.CdToc currentToc;
    private volatile MusicBrainzLookup.AlbumMetadata albumMeta;

    private int currentTrackIndex = 0;
    private volatile boolean isPlaying = false;
    private volatile boolean isPaused = false;
    private volatile boolean isRipping = false;
    private volatile boolean isLoadingDisc = false;
    private volatile boolean monitorRunning = false;
    private volatile int seekTargetLba = -1;
    private final AtomicBoolean playStopFlag = new AtomicBoolean(true);
    private final AtomicBoolean ripCancelFlag = new AtomicBoolean(false);
    private final AtomicInteger discGeneration = new AtomicInteger(0);
    private final AtomicLong playSessionId = new AtomicLong(0);
    private Thread playThread;
    private Thread readerThread;
    private Thread discMonitorThread;

    // Pager & Top Tabs (4 pages: 曲目 · 播放 · 抓轨 · 搜碟)
    private int screenW;
    private int coverSizePx;
    private SnapHorizontalPager pager;
    private TextView tabTracks, tabPlayer, tabRip, tabSearch;
    private TextView specBadge, statusBadge;

    // Page 0: Track List
    private TextView listAlbumHeader;
    private LinearLayout trackListContainer;

    // Page 1: Center Player
    private ImageView coverArtView;
    private TextView trackTitleView;
    private TextView trackSubView;
    private SeekBar seekBar;
    private TextView seekCurrentText;
    private TextView seekTotalText;
    private ImageView playPauseBtn;
    private boolean userDraggingSeek = false;

    // Page 2: Rip & Drive Management
    private TextView ripDriveInfoText;
    private TextView storageSelectorText;
    private TextView formatSelectorText;
    private EditText subfolderInput;
    private TextView ripFullPathPreviewText;
    private TextView offsetSelectorText;
    private CheckBox secureModeCheck;
    private Button ripStartBtn;
    private LinearLayout ripProgressBox;
    private TextView ripProgressText;
    private ProgressBar ripProgressBar;
    private List<CdRipper.StorageOption> storageOptions;
    private int selectedStorageIdx = 0;
    private boolean ripUseFlac = true;
    private DriveOffsetDb.OffsetResult currentDriveOffset = new DriveOffsetDb.OffsetResult(0, "未连接光驱 (默认 0)", false);

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String act = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(act)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && dev != null) {
                    openDriveAndLoadDisc(dev);
                } else {
                    setStatusBadge("○ 未授予 USB 权限", TEXT_MUTED, CARD_SURFACE);
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(act)) {
                scanAndConnectDrive();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(act)) {
                discGeneration.incrementAndGet();
                stopPlayback();
                cdDrive.close();
                currentToc = null;
                albumMeta = null;
                currentDriveOffset = new DriveOffsetDb.OffsetResult(0, "未连接光驱 (默认 0)", false);
                runOnUiThread(() -> coverArtView.setImageResource(R.drawable.ic_launcher));
                setStatusBadge("○ 光驱已断开", TEXT_MUTED, CARD_SURFACE);
                rebuildTrackListUi();
                updateOffsetSelectorText();
                updateRipPageInfo();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("walkman_cd_prefs", MODE_PRIVATE);
        MusicBrainzLookup.setDiscogsToken(prefs.getString("discogs_token", ""));

        Window w = getWindow();
        w.setStatusBarColor(BG_OBSIDIAN);
        w.setNavigationBarColor(BG_OBSIDIAN);

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        setupAudioFocus();
        cdDrive = new UsbScsiCdDrive(usbManager);
        audioPlayer = new SonyOffloadPlayer();
        storageOptions = CdRipper.getAvailableVolumes(this);

        screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        // Match Walkman Roon Bridge's exact frameless wide cover sizing
        coverSizePx = Math.min(screenW - dp(44), Math.min(screenH / 2, dp(320)));

        setContentView(buildRootView());

        // Start cleanly on Page 1 (Center Player)
        pager.post(() -> pager.snapToPage(1, false));

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filter);
        }

        scanAndConnectDrive();
        startDiscMonitor();
    }

    private View buildRootView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_OBSIDIAN);

        final int baseTop = dp(14);
        final int baseBottom = dp(14);
        root.setPadding(0, baseTop + dp(28), 0, baseBottom);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(sys.left, baseTop + sys.top, sys.right, baseBottom + sys.bottom);
            return insets;
        });

        // 1. Top Header with 3-Page Tabs (曲目 · 播放 · 抓轨) + Spec/Status Badges
        root.addView(buildHeader());

        // 2. 4-Page Horizontal Swipe Pager (曲目 · 播放 · 搜碟 · 抓轨)
        pager = new SnapHorizontalPager(this, screenW, 4, this::updateTabHighlight);
        LinearLayout pagesRow = new LinearLayout(this);
        pagesRow.setOrientation(LinearLayout.HORIZONTAL);

        pagesRow.addView(buildTrackListPage(), new LinearLayout.LayoutParams(screenW, ViewGroup.LayoutParams.MATCH_PARENT));
        pagesRow.addView(buildPlayerPage(), new LinearLayout.LayoutParams(screenW, ViewGroup.LayoutParams.MATCH_PARENT));
        pagesRow.addView(buildSearchPage(), new LinearLayout.LayoutParams(screenW, ViewGroup.LayoutParams.MATCH_PARENT));
        pagesRow.addView(buildRipPage(), new LinearLayout.LayoutParams(screenW, ViewGroup.LayoutParams.MATCH_PARENT));

        pager.addView(pagesRow, new ViewGroup.LayoutParams(screenW * 4, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(pager, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return root;
    }

    private View buildHeader() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(16), 0, dp(16), dp(6));

        // Top row: Brand on left, 3 page tabs on right
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        TextView brand = new TextView(this);
        brand.setText("WALKMAN · CD");
        brand.setTextColor(GOLD_PRIMARY);
        brand.setTextSize(11f);
        brand.setLetterSpacing(0.16f);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(brand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tabTracks = makeTabLabel("曲目", 0);
        tabPlayer = makeTabLabel("播放", 1);
        tabSearch = makeTabLabel("搜碟", 2);
        tabRip = makeTabLabel("抓轨", 3);
        bar.addView(tabTracks);
        bar.addView(tabPlayer);
        bar.addView(tabSearch);
        bar.addView(tabRip);

        wrap.addView(bar);

        // Spec + Status badges row
        LinearLayout badgeRow = new LinearLayout(this);
        badgeRow.setOrientation(LinearLayout.HORIZONTAL);
        badgeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brLp.topMargin = dp(8);

        specBadge = makeSpecBadge("CDDA · 44.1 kHz / 16-BIT", GOLD_PRIMARY, Color.parseColor("#231E15"));
        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        b1Lp.rightMargin = dp(8);
        badgeRow.addView(specBadge, b1Lp);

        statusBadge = makeSpecBadge("○ 检测光驱中...", TEXT_MUTED, CARD_SURFACE);
        badgeRow.addView(statusBadge);

        wrap.addView(badgeRow, brLp);
        return wrap;
    }

    private TextView makeTabLabel(String text, int pageIdx) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12.5f);
        tv.setPadding(dp(8), dp(4), dp(8), dp(4));
        tv.setOnClickListener(v -> pager.snapToPage(pageIdx, true));
        return tv;
    }

    private void updateTabHighlight(int activePage) {
        TextView[] tabs = {tabTracks, tabPlayer, tabSearch, tabRip};
        for (int i = 0; i < tabs.length; i++) {
            boolean active = (i == activePage);
            tabs[i].setTextColor(active ? GOLD_BRIGHT : TEXT_SUBTLE);
            tabs[i].setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    // --- PAGE 0 (LEFT): TRACK LIST ---

    private View buildTrackListPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(8), dp(16), dp(8));

        listAlbumHeader = new TextView(this);
        listAlbumHeader.setText("CD 曲目列表");
        listAlbumHeader.setTextColor(TEXT_WHITE);
        listAlbumHeader.setTextSize(15f);
        listAlbumHeader.setTypeface(Typeface.DEFAULT_BOLD);
        listAlbumHeader.setPadding(dp(4), dp(4), dp(4), dp(10));
        page.addView(listAlbumHeader);

        ScrollView scroll = new ScrollView(this);
        trackListContainer = new LinearLayout(this);
        trackListContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(trackListContainer);

        page.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        rebuildTrackListUi();
        return page;
    }

    private void rebuildTrackListUi() {
        runOnUiThread(() -> {
            trackListContainer.removeAllViews();
            if (currentToc == null || currentToc.tracks.isEmpty()) {
                listAlbumHeader.setText("未读取到 CD 曲目");
                TextView empty = new TextView(this);
                empty.setText("请连接带独立供电的外置 USB 光驱并放入音乐 CD\n\n向右滑动到「抓轨」页可手动重新扫描");
                empty.setTextColor(TEXT_MUTED);
                empty.setTextSize(13f);
                empty.setPadding(dp(4), dp(20), dp(4), dp(20));
                trackListContainer.addView(empty);
                return;
            }

            String headerTitle = (albumMeta != null && !albumMeta.albumTitle.isEmpty())
                    ? albumMeta.albumTitle : "音乐 CD";
            listAlbumHeader.setText(headerTitle + "  (" + currentToc.tracks.size() + " 首)");

            for (int i = 0; i < currentToc.tracks.size(); i++) {
                final int idx = i;
                UsbScsiCdDrive.CdTrack tr = currentToc.tracks.get(i);
                boolean active = (i == currentTrackIndex && isPlaying);

                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12), dp(12), dp(12), dp(12));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(active ? Color.parseColor("#1D1A14") : CARD_SURFACE);
                bg.setCornerRadius(dp(10));
                if (active) bg.setStroke(dp(1), GOLD_PRIMARY);
                row.setBackground(bg);
                row.setOnClickListener(v -> {
                    playTrack(idx);
                    pager.snapToPage(1, true);
                });

                TextView numTv = new TextView(this);
                numTv.setText(String.format(Locale.US, "%02d", tr.trackNumber));
                numTv.setTextColor(active ? GOLD_BRIGHT : TEXT_SUBTLE);
                numTv.setTextSize(12.5f);
                numTv.setTypeface(Typeface.MONOSPACE);
                numTv.setWidth(dp(28));
                row.addView(numTv);

                TextView titleTv = new TextView(this);
                titleTv.setText(tr.title);
                titleTv.setTextColor(active ? GOLD_BRIGHT : TEXT_WHITE);
                titleTv.setTextSize(13.5f);
                titleTv.setSingleLine(false);
                titleTv.setMaxLines(2);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView durTv = new TextView(this);
                durTv.setText(formatSec(tr.durationSec()));
                durTv.setTextColor(active ? EMERALD_LIGHT : TEXT_MUTED);
                durTv.setTextSize(11.5f);
                durTv.setTypeface(Typeface.MONOSPACE);
                durTv.setPadding(dp(8), 0, 0, 0);
                row.addView(durTv);

                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rLp.bottomMargin = dp(8);
                trackListContainer.addView(row, rLp);
            }
        });
    }

    // --- PAGE 1 (CENTER): MAIN PLAYER ---

    private View buildPlayerPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        page.setPadding(dp(12), dp(6), dp(12), dp(4));

        coverArtView = new ImageView(this);
        coverArtView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        coverArtView.setBackgroundColor(BG_OBSIDIAN);
        coverArtView.setImageResource(R.drawable.ic_launcher);
        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(coverSizePx, coverSizePx);
        artLp.topMargin = dp(4);
        page.addView(coverArtView, artLp);

        // Golden-ratio upper breathing space (1.618x)
        View upperSpacer = new View(this);
        upperSpacer.setMinimumHeight(dp(18));
        page.addView(upperSpacer, new LinearLayout.LayoutParams(1, 0, 1.618f));

        trackTitleView = new TextView(this);
        trackTitleView.setText("请连接外置 USB 光驱");
        trackTitleView.setTextColor(TEXT_WHITE);
        trackTitleView.setTextSize(16.5f);
        trackTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        trackTitleView.setGravity(Gravity.CENTER_HORIZONTAL);
        trackTitleView.setSingleLine(false);
        trackTitleView.setMaxLines(3);
        trackTitleView.setEllipsize(TextUtils.TruncateAt.END);
        trackTitleView.setLineSpacing(dp(2), 1.0f);
        trackTitleView.setPadding(dp(10), 0, dp(10), 0);
        page.addView(trackTitleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        trackSubView = new TextView(this);
        trackSubView.setText("左滑查看曲目 · 右滑进入无损抓轨");
        trackSubView.setTextColor(TEXT_MUTED);
        trackSubView.setTextSize(12.5f);
        trackSubView.setGravity(Gravity.CENTER_HORIZONTAL);
        trackSubView.setSingleLine(false);
        trackSubView.setMaxLines(2);
        trackSubView.setEllipsize(TextUtils.TruncateAt.END);
        trackSubView.setLineSpacing(dp(2), 1.0f);
        trackSubView.setPadding(dp(12), dp(6), dp(12), 0);
        page.addView(trackSubView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Golden-ratio lower breathing space (1.0x)
        View lowerSpacer = new View(this);
        lowerSpacer.setMinimumHeight(dp(14));
        page.addView(lowerSpacer, new LinearLayout.LayoutParams(1, 0, 1.0f));

        // Full-width Gold SeekBar
        seekBar = new SeekBar(this);
        seekBar.setPadding(dp(8), 0, dp(8), 0);
        seekBar.setProgressTintList(ColorStateList.valueOf(GOLD_PRIMARY));
        seekBar.setThumbTintList(ColorStateList.valueOf(GOLD_BRIGHT));
        seekBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#2A2E3D")));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) seekCurrentText.setText(formatSec(progress));
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                userDraggingSeek = true;
                pager.setPagingEnabled(false);
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                userDraggingSeek = false;
                pager.setPagingEnabled(true);
                if (currentToc != null && currentTrackIndex < currentToc.tracks.size()) {
                    UsbScsiCdDrive.CdTrack tr = currentToc.tracks.get(currentTrackIndex);
                    int targetLba = tr.startLba + sb.getProgress() * UsbScsiCdDrive.SECTORS_PER_SEC;
                    if (isPlaying) seekTargetLba = Math.min(targetLba, tr.endLba - 1);
                }
            }
        });
        page.addView(seekBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        timeRow.setPadding(dp(8), dp(2), dp(8), dp(8));

        seekCurrentText = new TextView(this);
        seekCurrentText.setText("00:00");
        seekCurrentText.setTextColor(TEXT_MUTED);
        seekCurrentText.setTextSize(11f);
        seekCurrentText.setTypeface(Typeface.MONOSPACE);
        timeRow.addView(seekCurrentText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        seekTotalText = new TextView(this);
        seekTotalText.setText("00:00");
        seekTotalText.setTextColor(TEXT_SUBTLE);
        seekTotalText.setTextSize(11f);
        seekTotalText.setTypeface(Typeface.MONOSPACE);
        seekTotalText.setGravity(Gravity.END);
        timeRow.addView(seekTotalText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(timeRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        page.addView(buildTransportBar());
        return page;
    }

    // --- PAGE 2 (RIGHT): LOSSLESS RIPPER & METADATA MATCHING ---

    private View buildRipPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(8), dp(16), dp(16));

        // Card 1: Drive & Disc Summary (pure info; all search/match controls live on Page 2 搜碟)
        LinearLayout infoCard = makeCard();
        TextView infoTitle = makeSectionTitle("光驱与光盘状态");
        infoCard.addView(infoTitle);

        ripDriveInfoText = new TextView(this);
        ripDriveInfoText.setTextColor(TEXT_MUTED);
        ripDriveInfoText.setTextSize(12.5f);
        ripDriveInfoText.setLineSpacing(dp(3), 1.0f);
        ripDriveInfoText.setPadding(0, dp(4), 0, dp(8));
        infoCard.addView(ripDriveInfoText);

        Button editMetaBtn = makeDarkButton("编辑专辑名 / 艺术家（抓轨前可微调）");
        editMetaBtn.setTextSize(11.5f);
        editMetaBtn.setOnClickListener(v -> showQuickEditMetaDialog());
        infoCard.addView(editMetaBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));
        page.addView(infoCard, makeCardLp());

        // Card 2: Lossless Ripping Options & Trigger
        LinearLayout ripCard = makeCard();
        ripCard.addView(makeSectionTitle("无损抓轨设置（44.1kHz / 16-bit）"));

        ripCard.addView(makeFieldLabel("输出格式（推荐 FLAC，Walkman 原生显示内嵌封面与多碟标签）"));
        ripUseFlac = prefs.getBoolean("rip_use_flac", true);
        formatSelectorText = new TextView(this);
        formatSelectorText.setTextColor(TEXT_WHITE);
        formatSelectorText.setTextSize(13f);
        formatSelectorText.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable selBg = new GradientDrawable();
        selBg.setColor(Color.parseColor("#0D0F14"));
        selBg.setCornerRadius(dp(8));
        selBg.setStroke(dp(1), CARD_BORDER);
        formatSelectorText.setBackground(selBg);
        formatSelectorText.setOnClickListener(v -> showFormatPicker());
        ripCard.addView(formatSelectorText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateFormatSelectorText();

        TextView volLabel = makeFieldLabel("保存位置（点击切换内置存储 / TF 卡）");
        ripCard.addView(volLabel);

        storageSelectorText = new TextView(this);
        storageSelectorText.setTextColor(TEXT_WHITE);
        storageSelectorText.setTextSize(13.5f);
        storageSelectorText.setPadding(dp(12), dp(10), dp(12), dp(10));
        storageSelectorText.setBackground(selBg);
        storageSelectorText.setOnClickListener(v -> showStoragePicker());
        ripCard.addView(storageSelectorText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateStorageSelectorText();

        ripCard.addView(makeFieldLabel("保存目录（位于 Music/<目录名>/<专辑名>/）"));
        subfolderInput = new EditText(this);
        subfolderInput.setText(prefs.getString("rip_subfolder", "WalkmanCD"));
        subfolderInput.setTextColor(TEXT_WHITE);
        subfolderInput.setTextSize(13.5f);
        subfolderInput.setSingleLine(true);
        subfolderInput.setPadding(dp(12), dp(9), dp(12), dp(9));
        subfolderInput.setBackground(selBg);
        subfolderInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) { updateFullPathPreview(); }
        });
        ripCard.addView(subfolderInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ripFullPathPreviewText = new TextView(this);
        ripFullPathPreviewText.setTextColor(GOLD_PRIMARY);
        ripFullPathPreviewText.setTextSize(11.5f);
        ripFullPathPreviewText.setPadding(dp(4), dp(5), dp(4), dp(2));
        ripCard.addView(ripFullPathPreviewText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateFullPathPreview();

        ripCard.addView(makeFieldLabel("光驱读取偏移校正（Read Offset，点击可手动修改）"));
        offsetSelectorText = new TextView(this);
        offsetSelectorText.setTextColor(TEXT_WHITE);
        offsetSelectorText.setTextSize(13f);
        offsetSelectorText.setPadding(dp(12), dp(10), dp(12), dp(10));
        offsetSelectorText.setBackground(selBg);
        offsetSelectorText.setOnClickListener(v -> showOffsetEditDialog());
        ripCard.addView(offsetSelectorText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateOffsetSelectorText();

        secureModeCheck = new CheckBox(this);
        secureModeCheck.setText("安全双遍校验抓轨（逐扇区读 2 遍比对，防划痕误码）");
        secureModeCheck.setTextColor(TEXT_WHITE);
        secureModeCheck.setTextSize(12f);
        secureModeCheck.setChecked(prefs.getBoolean("rip_secure", true));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scLp.topMargin = dp(8);
        scLp.bottomMargin = dp(12);
        ripCard.addView(secureModeCheck, scLp);

        ripStartBtn = new Button(this);
        ripStartBtn.setText("一键无损抓轨整张 CD");
        ripStartBtn.setAllCaps(false);
        ripStartBtn.setTextSize(14.5f);
        ripStartBtn.setTypeface(Typeface.DEFAULT_BOLD);
        ripStartBtn.setTextColor(Color.parseColor("#11100C"));
        GradientDrawable goldBtnBg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT, new int[]{GOLD_BRIGHT, GOLD_PRIMARY});
        goldBtnBg.setCornerRadius(dp(10));
        ripStartBtn.setBackground(goldBtnBg);
        ripStartBtn.setOnClickListener(v -> startRippingInline());
        ripCard.addView(ripStartBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

        // Inline Rip Progress Box (shown during ripping)
        ripProgressBox = new LinearLayout(this);
        ripProgressBox.setOrientation(LinearLayout.VERTICAL);
        ripProgressBox.setVisibility(View.GONE);
        ripProgressBox.setPadding(0, dp(12), 0, 0);

        ripProgressText = new TextView(this);
        ripProgressText.setTextColor(GOLD_BRIGHT);
        ripProgressText.setTextSize(12.5f);
        ripProgressBox.addView(ripProgressText);

        ripProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        ripProgressBar.setMax(100);
        ripProgressBar.setProgressTintList(ColorStateList.valueOf(EMERALD_LIGHT));
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        pbLp.topMargin = dp(8);
        pbLp.bottomMargin = dp(10);
        ripProgressBox.addView(ripProgressBar, pbLp);

        Button cancelRipBtn = makeDarkButton("取消抓轨");
        cancelRipBtn.setTextColor(DANGER_RED);
        cancelRipBtn.setOnClickListener(v -> ripCancelFlag.set(true));
        ripProgressBox.addView(cancelRipBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        ripCard.addView(ripProgressBox);

        page.addView(ripCard, makeCardLp());

        // Eject Drive Button
        Button ejectBtn = makeDarkButton("弹出光驱仓门");
        ejectBtn.setOnClickListener(v -> ejectDisc());
        page.addView(ejectBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

        scroll.addView(page);
        updateRipPageInfo();
        return scroll;
    }

    private void showFormatPicker() {
        String[] labels = new String[]{
                "FLAC 无损（推荐 · 原生内嵌封面/多碟，省 40% 空间）",
                "WAV 无损（未压缩 PCM · 体积较大）"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("选择抓轨输出格式")
                .setItems(labels, (d, which) -> {
                    ripUseFlac = (which == 0);
                    prefs.edit().putBoolean("rip_use_flac", ripUseFlac).apply();
                    updateFormatSelectorText();
                })
                .show();
    }

    private void updateFormatSelectorText() {
        if (formatSelectorText != null) {
            formatSelectorText.setText((ripUseFlac
                    ? "FLAC 无损内嵌封面（推荐）"
                    : "WAV 无损（未压缩 PCM）") + "  ▾");
        }
    }

    private void showStoragePicker() {
        storageOptions = CdRipper.getAvailableVolumes(this);
        String[] labels = new String[storageOptions.size()];
        for (int i = 0; i < storageOptions.size(); i++) labels[i] = storageOptions.get(i).label;
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("选择抓轨保存位置")
                .setItems(labels, (d, which) -> {
                    selectedStorageIdx = which;
                    updateStorageSelectorText();
                })
                .show();
    }

    private void updateStorageSelectorText() {
        if (storageOptions != null && selectedStorageIdx < storageOptions.size()) {
            storageSelectorText.setText(storageOptions.get(selectedStorageIdx).label + "  ▾");
        }
        updateFullPathPreview();
    }

    private void updateFullPathPreview() {
        runOnUiThread(() -> {
            if (ripFullPathPreviewText == null) return;
            String base = (subfolderInput != null) ? subfolderInput.getText().toString().trim() : "WalkmanCD";
            if (base.isEmpty()) base = "WalkmanCD";
            base = base.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            if (base.isEmpty()) base = "WalkmanCD";

            String rawAlbum;
            if (albumMeta != null && albumMeta.albumTitle != null && !albumMeta.albumTitle.isEmpty()) {
                rawAlbum = albumMeta.albumTitle;
            } else if (albumMeta != null && albumMeta.discId != null && albumMeta.discId.length() >= 8) {
                rawAlbum = "CD_" + albumMeta.discId.substring(0, 8);
            } else {
                rawAlbum = "CD_Audio";
            }
            String cleanAlbum = rawAlbum.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            if (cleanAlbum.isEmpty()) cleanAlbum = "Unknown";

            String volShort = (storageOptions != null && selectedStorageIdx < storageOptions.size())
                    ? (selectedStorageIdx == 0 ? "内置存储" : "TF 卡") : "内置存储";
            ripFullPathPreviewText.setText("实际输出：" + volShort + "/Music/" + base + "/" + cleanAlbum + "/");
        });
    }

    private void updateOffsetSelectorText() {
        runOnUiThread(() -> {
            if (offsetSelectorText == null) return;
            offsetSelectorText.setText(currentDriveOffset.formattedOffset()
                    + " samples  ·  " + currentDriveOffset.sourceLabel + "  ▾");
        });
    }

    private void showOffsetEditDialog() {
        String model = cdDrive.isOpen() ? cdDrive.getDriveModel() : "USB CD-ROM";
        EditText et = new EditText(this);
        et.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        et.setHint("输入采样偏移（如 +6、+667、-24、0）");
        et.setHintTextColor(TEXT_SUBTLE);
        et.setTextColor(TEXT_WHITE);
        et.setSingleLine(true);
        et.setText(currentDriveOffset.formattedOffset());
        et.setPadding(dp(16), dp(14), dp(16), dp(14));

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("光驱读取偏移校正 (" + model + ")")
                .setMessage("单位：采样点（1 sample = 4 bytes）。\n自动匹配来源为 AccurateRip 官方库与内置型号库，也可按需手动覆盖：")
                .setView(et)
                .setNeutralButton("恢复自动匹配", (d, w) -> {
                    DriveOffsetDb.saveManualOverride(prefs, model, null);
                    currentDriveOffset = DriveOffsetDb.resolveOffline(prefs, model);
                    updateOffsetSelectorText();
                    updateRipPageInfo();
                    new Thread(() -> {
                        DriveOffsetDb.OffsetResult online = DriveOffsetDb.lookupOnlineAccurateRip(prefs, model);
                        currentDriveOffset = online;
                        updateOffsetSelectorText();
                        updateRipPageInfo();
                    }, "OffsetLookup").start();
                })
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    try {
                        String raw = et.getText().toString().trim().replace("+", "");
                        int val = Integer.parseInt(raw);
                        if (val < -5000 || val > 5000) {
                            Toast.makeText(this, "偏移值范围应在 -5000 ~ +5000 之间", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        DriveOffsetDb.saveManualOverride(prefs, model, val);
                        currentDriveOffset = DriveOffsetDb.resolveOffline(prefs, model);
                        updateOffsetSelectorText();
                        updateRipPageInfo();
                    } catch (NumberFormatException e) {
                        Toast.makeText(this, "请输入有效整数（如 6 或 -24）", Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    // --- PAGE 2 (RIGHT OF PLAYER): DEDICATED FULL-SCREEN DISC SEARCH PAGE ---

    private View buildSearchPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(8), dp(16), dp(10));

        // Top Search Controls Card
        LinearLayout formCard = makeCard();
        final int[] selectedMode = new int[]{0};
        final String[] modeInputs = new String[]{"", "", "", ""};
        final String[] selectedLabel = new String[]{""};
        final AtomicInteger searchRunId = new AtomicInteger(0);

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView[] modeTabs = new TextView[4];
        String[] modeNames = new String[]{"编号", "模糊", "条码", "Discogs"};

        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(Color.parseColor("#0D0F14"));
        inputBg.setCornerRadius(dp(8));
        inputBg.setStroke(dp(1), CARD_BORDER);

        EditText primaryEt = new EditText(this);
        primaryEt.setTextColor(TEXT_WHITE);
        primaryEt.setHintTextColor(TEXT_SUBTLE);
        primaryEt.setTextSize(13.5f);
        primaryEt.setSingleLine(true);
        primaryEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        primaryEt.setPadding(dp(12), dp(10), dp(12), dp(10));
        primaryEt.setBackground(inputBg);

        EditText secondaryEt = new EditText(this);
        secondaryEt.setTextColor(TEXT_WHITE);
        secondaryEt.setHintTextColor(TEXT_SUBTLE);
        secondaryEt.setTextSize(13f);
        secondaryEt.setSingleLine(true);
        secondaryEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        secondaryEt.setHint("指挥家 / 演奏家 / 乐团 / 歌手（选填，支持模糊）");
        secondaryEt.setPadding(dp(12), dp(9), dp(12), dp(9));
        secondaryEt.setBackground(inputBg);
        secondaryEt.setVisibility(View.GONE);

        // Optional Label (唱片厂商) selector pill for Classical / Fuzzy search
        TextView labelPickerTv = new TextView(this);
        labelPickerTv.setText("唱片厂商：不限  ▾");
        labelPickerTv.setTextColor(TEXT_MUTED);
        labelPickerTv.setTextSize(12.5f);
        labelPickerTv.setPadding(dp(12), dp(9), dp(12), dp(9));
        labelPickerTv.setBackground(inputBg);
        labelPickerTv.setVisibility(View.GONE);
        labelPickerTv.setOnClickListener(v -> {
            String[] presets = new String[]{
                    "不限",
                    "Deutsche Grammophon",
                    "Decca",
                    "Philips",
                    "EMI Classics",
                    "Sony Classical",
                    "Warner Classics",
                    "Harmonia Mundi",
                    "BIS",
                    "Chandos",
                    "Naxos",
                    "自定义输入..."
            };
            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("选择唱片厂商（选填）")
                    .setItems(presets, (d, which) -> {
                        if (which == 0) {
                            selectedLabel[0] = "";
                            labelPickerTv.setText("唱片厂商：不限  ▾");
                            labelPickerTv.setTextColor(TEXT_MUTED);
                        } else if (which == presets.length - 1) {
                            EditText customEt = new EditText(this);
                            customEt.setHint("输入厂牌名（如 Blue Note / ECM / 滚石）");
                            customEt.setTextColor(TEXT_WHITE);
                            customEt.setHintTextColor(TEXT_SUBTLE);
                            customEt.setSingleLine(true);
                            customEt.setPadding(dp(16), dp(14), dp(16), dp(14));
                            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                    .setTitle("自定义唱片厂商")
                                    .setView(customEt)
                                    .setNegativeButton("取消", null)
                                    .setPositiveButton("确定", (d2, w2) -> {
                                        String val = customEt.getText().toString().trim();
                                        selectedLabel[0] = val;
                                        labelPickerTv.setText("唱片厂商：" + (val.isEmpty() ? "不限" : val) + "  ▾");
                                        labelPickerTv.setTextColor(val.isEmpty() ? TEXT_MUTED : GOLD_BRIGHT);
                                    })
                                    .show();
                        } else {
                            selectedLabel[0] = presets[which];
                            labelPickerTv.setText("唱片厂商：" + presets[which] + "  ▾");
                            labelPickerTv.setTextColor(GOLD_BRIGHT);
                        }
                    })
                    .show();
        });

        Runnable refreshModeUi = () -> {
            for (int i = 0; i < 4; i++) {
                boolean active = (i == selectedMode[0]);
                modeTabs[i].setTextColor(active ? Color.parseColor("#11100C") : TEXT_MUTED);
                modeTabs[i].setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                GradientDrawable pill = new GradientDrawable();
                pill.setColor(active ? GOLD_PRIMARY : Color.parseColor("#0D0F14"));
                pill.setCornerRadius(dp(8));
                if (!active) pill.setStroke(dp(1), CARD_BORDER);
                modeTabs[i].setBackground(pill);
            }
            if (selectedMode[0] == 0) {
                primaryEt.setHint("唱片编号，如 STEREO400 033-2、4000332");
                primaryEt.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
                secondaryEt.setVisibility(View.GONE);
                labelPickerTv.setVisibility(View.GONE);
            } else if (selectedMode[0] == 2) {
                primaryEt.setHint("封底 12–13 位数字条形码（EAN / UPC）");
                primaryEt.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
                secondaryEt.setVisibility(View.GONE);
                labelPickerTv.setVisibility(View.GONE);
            } else if (selectedMode[0] == 3) {
                primaryEt.setHint("粘贴 Discogs 网址或 Release ID（免 Token 可导入）");
                primaryEt.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
                secondaryEt.setVisibility(View.GONE);
                labelPickerTv.setVisibility(View.GONE);
            } else {
                primaryEt.setHint("专辑名 / 作品名 / 歌曲名（支持模糊容错）");
                primaryEt.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
                secondaryEt.setVisibility(View.VISIBLE);
                labelPickerTv.setVisibility(View.VISIBLE);
            }
        };

        for (int i = 0; i < 4; i++) {
            final int idx = i;
            TextView tv = new TextView(this);
            tv.setText(modeNames[i]);
            tv.setTextSize(12f);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(4), dp(8), dp(4), dp(8));
            tv.setOnClickListener(v -> {
                if (selectedMode[0] != idx) {
                    // Save current mode's text and restore target mode's text (no cross-mode bleed!)
                    modeInputs[selectedMode[0]] = primaryEt.getText().toString();
                    selectedMode[0] = idx;
                    primaryEt.setText(modeInputs[idx]);
                    primaryEt.setSelection(primaryEt.getText().length());
                    refreshModeUi.run();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < 3) lp.rightMargin = dp(5);
            modeRow.addView(tv, lp);
            modeTabs[i] = tv;
        }
        refreshModeUi.run();
        formCard.addView(modeRow);

        LinearLayout pRow = new LinearLayout(this);
        pRow.setOrientation(LinearLayout.HORIZONTAL);
        pRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prLp.topMargin = dp(10);
        pRow.addView(primaryEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button goBtn = new Button(this);
        goBtn.setText("搜索");
        goBtn.setAllCaps(false);
        goBtn.setTextSize(13f);
        goBtn.setTypeface(Typeface.DEFAULT_BOLD);
        goBtn.setTextColor(Color.parseColor("#11100C"));
        GradientDrawable goBg = new GradientDrawable();
        goBg.setColor(GOLD_PRIMARY);
        goBg.setCornerRadius(dp(8));
        goBtn.setBackground(goBg);
        LinearLayout.LayoutParams gbLp = new LinearLayout.LayoutParams(dp(66), dp(40));
        gbLp.leftMargin = dp(8);
        pRow.addView(goBtn, gbLp);
        formCard.addView(pRow, prLp);

        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        secLp.topMargin = dp(8);
        formCard.addView(secondaryEt, secLp);

        LinearLayout.LayoutParams lblLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lblLp.topMargin = dp(8);
        formCard.addView(labelPickerTv, lblLp);

        // Action strip: Auto-rematch + Clear current disc match + Discogs Token
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(8);

        Button autoRematchBtn = makeDarkButton("自动重匹");
        autoRematchBtn.setTextSize(11f);
        autoRematchBtn.setOnClickListener(v -> {
            hideKeyboard(primaryEt);
            scanAndConnectDrive(true);
        });
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        arLp.rightMargin = dp(6);
        actionRow.addView(autoRematchBtn, arLp);

        Button clearMatchBtn = makeDarkButton("清除匹配");
        clearMatchBtn.setTextSize(11f);
        clearMatchBtn.setTextColor(DANGER_RED);
        clearMatchBtn.setOnClickListener(v -> {
            hideKeyboard(primaryEt);
            clearCurrentDiscMatch();
        });
        LinearLayout.LayoutParams cmLp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        cmLp.rightMargin = dp(6);
        actionRow.addView(clearMatchBtn, cmLp);

        Button tokenBtn = makeDarkButton(MusicBrainzLookup.hasDiscogsToken() ? "✓ Discogs" : "Discogs Token");
        tokenBtn.setTextSize(11f);
        tokenBtn.setTextColor(MusicBrainzLookup.hasDiscogsToken() ? EMERALD_LIGHT : GOLD_PRIMARY);
        tokenBtn.setOnClickListener(v -> showDiscogsTokenDialog(tokenBtn));
        actionRow.addView(tokenBtn, new LinearLayout.LayoutParams(0, dp(34), 1.15f));
        formCard.addView(actionRow, actLp);

        // Live progress row inside form card
        LinearLayout progRow = new LinearLayout(this);
        progRow.setOrientation(LinearLayout.HORIZONTAL);
        progRow.setGravity(Gravity.CENTER_VERTICAL);
        progRow.setVisibility(View.GONE);
        progRow.setPadding(0, dp(10), 0, 0);

        ProgressBar spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        progRow.addView(spinner);

        TextView progText = new TextView(this);
        progText.setTextColor(GOLD_BRIGHT);
        progText.setTextSize(12f);
        progText.setPadding(dp(8), 0, 0, 0);
        progRow.addView(progText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        formCard.addView(progRow);

        page.addView(formCard, makeCardLp());

        // Full-height Scrollable Results Area
        ScrollView resultsScroll = new ScrollView(this);
        LinearLayout resultsBox = new LinearLayout(this);
        resultsBox.setOrientation(LinearLayout.VERTICAL);
        resultsScroll.addView(resultsBox);

        TextView emptyInit = new TextView(this);
        emptyInit.setText("支持：\n· 古典唱片编号模糊搜（自动忽略 STEREO / 空格 / 短横线）\n· 作品名 + 指挥/乐团 + 唱片厂商组合模糊搜，展示全部候选结果\n· 封底条形码精准定位版次\n\n搜索结果会自动把「音轨数完全吻合」的版次排在最前。");
        emptyInit.setTextColor(TEXT_SUBTLE);
        emptyInit.setTextSize(12.5f);
        emptyInit.setLineSpacing(dp(3), 1.0f);
        emptyInit.setPadding(dp(4), dp(8), dp(4), dp(8));
        resultsBox.addView(emptyInit);

        page.addView(resultsScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        primaryEt.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                goBtn.performClick();
                return true;
            }
            return false;
        });
        secondaryEt.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                goBtn.performClick();
                return true;
            }
            return false;
        });

        goBtn.setOnClickListener(v -> {
            hideKeyboard(primaryEt);
            primaryEt.clearFocus();
            secondaryEt.clearFocus();
            if (currentToc == null) {
                Toast.makeText(this, "请先放入音乐 CD", Toast.LENGTH_SHORT).show();
                return;
            }
            String q1 = primaryEt.getText().toString().trim();
            modeInputs[selectedMode[0]] = q1;
            String q2 = (selectedMode[0] == 1) ? secondaryEt.getText().toString().trim() : "";
            String lbl = (selectedMode[0] == 1) ? selectedLabel[0] : "";
            if (q1.isEmpty() && q2.isEmpty() && lbl.isEmpty()) return;

            final int runId = searchRunId.incrementAndGet();
            goBtn.setEnabled(false);
            progRow.setVisibility(View.VISIBLE);
            progText.setText("准备搜索...");
            resultsBox.removeAllViews();

            final int mode = selectedMode[0];
            final int searchGen = discGeneration.get();

            // Mode 3: Direct Discogs Release ID / URL import (works even without Token!)
            if (mode == 3) {
                new Thread(() -> {
                    MusicBrainzLookup.AlbumMetadata meta = MusicBrainzLookup.importFromDiscogsRelease(
                            q1, currentToc,
                            msg -> runOnUiThread(() -> {
                                if (runId == searchRunId.get()) progText.setText(msg);
                            }));
                    if (!meta.albumTitle.isEmpty() || meta.coverBitmap != null) {
                        MusicBrainzLookup.saveManualToCache(MainActivity.this, meta);
                        applyMetadata(meta, searchGen);
                    }
                    runOnUiThread(() -> {
                        if (runId != searchRunId.get()) return;
                        goBtn.setEnabled(true);
                        progRow.setVisibility(View.GONE);
                        if (meta.albumTitle.isEmpty()) {
                            TextView err = new TextView(this);
                            err.setText("未能导入该 Discogs 发行。\n请确认输入的是完整网址（含 /release/数字）或纯数字 Release ID。");
                            err.setTextColor(TEXT_MUTED);
                            err.setTextSize(12.5f);
                            err.setPadding(dp(4), dp(12), dp(4), dp(12));
                            resultsBox.addView(err);
                        } else {
                            String msg = meta.coverBitmap != null
                                    ? ("已从 Discogs 导入：" + meta.albumTitle + "（含高清封面）")
                                    : ("已从 Discogs 导入曲目：" + meta.albumTitle + "（填入免费 Token 可拉取原图封面）");
                            Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                            pager.snapToPage(1, true);
                        }
                    });
                }, "DiscogsImport").start();
                return;
            }

            new Thread(() -> {
                List<MusicBrainzLookup.SearchCandidate> cands = MusicBrainzLookup.searchCandidates(
                        mode, q1, q2, lbl, currentToc,
                        msg -> runOnUiThread(() -> {
                            if (runId == searchRunId.get()) progText.setText(msg);
                        }));

                runOnUiThread(() -> {
                    if (runId != searchRunId.get()) return;
                    goBtn.setEnabled(true);
                    progRow.setVisibility(View.GONE);
                    resultsBox.removeAllViews();
                    if (cands.isEmpty()) {
                        TextView empty = new TextView(this);
                        empty.setText("未找到匹配结果。\n建议：\n· 编号可尝试只填核心数字（如 4000332）\n· 切换到「精准 / 模糊」分别输入作品名和指挥/乐团");
                        empty.setTextColor(TEXT_MUTED);
                        empty.setTextSize(12.5f);
                        empty.setPadding(dp(4), dp(12), dp(4), dp(12));
                        resultsBox.addView(empty);
                        return;
                    }

                    TextView countHdr = new TextView(this);
                    countHdr.setText("共找到 " + cands.size() + " 条可能结果（绿色边框为音轨数完全吻合）");
                    countHdr.setTextColor(TEXT_MUTED);
                    countHdr.setTextSize(11.5f);
                    countHdr.setPadding(dp(2), 0, dp(2), dp(8));
                    resultsBox.addView(countHdr);

                    final java.util.List<ImageView> thumbViews = new java.util.ArrayList<>();
                    final java.util.List<TextView> srcBadgeViews = new java.util.ArrayList<>();
                    final java.util.List<GradientDrawable> cardBgs = new java.util.ArrayList<>();
                    for (MusicBrainzLookup.SearchCandidate c : cands) {
                        LinearLayout card = new LinearLayout(this);
                        card.setOrientation(LinearLayout.HORIZONTAL);
                        card.setGravity(Gravity.CENTER_VERTICAL);
                        card.setPadding(dp(10), dp(10), dp(10), dp(10));
                        GradientDrawable cBg = new GradientDrawable();
                        cBg.setColor(CARD_SURFACE);
                        cBg.setCornerRadius(dp(10));
                        cBg.setStroke(dp(1), c.exactTrackMatch ? EMERALD_LIGHT : CARD_BORDER);
                        card.setBackground(cBg);
                        cardBgs.add(cBg);

                        ImageView thumb = new ImageView(this);
                        thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        thumb.setBackgroundColor(BG_OBSIDIAN);
                        thumb.setImageResource(R.drawable.ic_launcher);
                        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(dp(62), dp(62));
                        tLp.rightMargin = dp(10);
                        card.addView(thumb, tLp);
                        thumbViews.add(thumb);

                        LinearLayout info = new LinearLayout(this);
                        info.setOrientation(LinearLayout.VERTICAL);

                        TextView titleTv = new TextView(this);
                        titleTv.setText(c.title);
                        titleTv.setTextColor(TEXT_WHITE);
                        titleTv.setTextSize(13.5f);
                        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
                        titleTv.setMaxLines(2);
                        titleTv.setEllipsize(TextUtils.TruncateAt.END);
                        info.addView(titleTv);

                        String metaLine = (c.artist.isEmpty() ? "未知艺术家" : c.artist)
                                + (c.year.isEmpty() ? "" : " · " + c.year);
                        TextView artTv = new TextView(this);
                        artTv.setText(metaLine);
                        artTv.setTextColor(TEXT_MUTED);
                        artTv.setTextSize(11f);
                        artTv.setMaxLines(2);
                        artTv.setEllipsize(TextUtils.TruncateAt.END);
                        info.addView(artTv);

                        String badgeStr = c.source
                                + (c.trackCount > 0 ? (" · " + c.trackCount + " 首") : ("Discogs".equals(c.source) ? " · 核对音轨数中..." : " · 点击预览"))
                                + (c.exactTrackMatch ? " · ✓ 音轨数吻合" : "");
                        TextView srcTv = new TextView(this);
                        srcTv.setText(badgeStr);
                        srcTv.setTextColor(c.exactTrackMatch ? EMERALD_LIGHT : GOLD_PRIMARY);
                        srcTv.setTextSize(11f);
                        srcTv.setPadding(0, dp(3), 0, 0);
                        info.addView(srcTv);
                        srcBadgeViews.add(srcTv);

                        card.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        card.setOnClickListener(cv -> {
                            progRow.setVisibility(View.VISIBLE);
                            progText.setText("正在加载预览：" + c.title + "...");
                            goBtn.setEnabled(false);
                            new Thread(() -> {
                                MusicBrainzLookup.AlbumMetadata meta = MusicBrainzLookup.resolveCandidate(
                                        c, currentToc,
                                        msg -> runOnUiThread(() -> progText.setText(msg)));
                                runOnUiThread(() -> {
                                    goBtn.setEnabled(true);
                                    progRow.setVisibility(View.GONE);
                                    showCandidatePreviewDialog(c, meta, searchGen);
                                });
                            }, "PreviewCandidate").start();
                        });

                        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        cardLp.bottomMargin = dp(8);
                        resultsBox.addView(card, cardLp);
                    }

                    // Stream cover thumbnails asynchronously
                    new Thread(() -> {
                        for (int i = 0; i < cands.size(); i++) {
                            if (runId != searchRunId.get()) break;
                            final MusicBrainzLookup.SearchCandidate c = cands.get(i);
                            final ImageView iv = thumbViews.get(i);
                            android.graphics.Bitmap bmp = MusicBrainzLookup.loadThumbnailForCandidate(c);
                            if (bmp != null && runId == searchRunId.get()) {
                                c.thumbBitmap = bmp;
                                runOnUiThread(() -> {
                                    if (runId == searchRunId.get()) iv.setImageBitmap(bmp);
                                });
                            }
                        }
                    }, "ThumbLoader").start();

                    // Async prefetch track counts for top 10 Discogs candidates (also makes Preview instant!)
                    final UsbScsiCdDrive.CdToc snapToc = currentToc;
                    new Thread(() -> {
                        int discogsDone = 0;
                        for (int i = 0; i < cands.size() && discogsDone < 10; i++) {
                            if (runId != searchRunId.get()) break;
                            final MusicBrainzLookup.SearchCandidate c = cands.get(i);
                            if (!"Discogs".equals(c.source)) continue;
                            discogsDone++;
                            final TextView badgeTv = srcBadgeViews.get(i);
                            final GradientDrawable bg = cardBgs.get(i);
                            boolean ok = MusicBrainzLookup.prefetchDiscogsTrackCount(c, snapToc);
                            if (runId != searchRunId.get()) break;
                            runOnUiThread(() -> {
                                if (runId != searchRunId.get()) return;
                                if (ok && c.trackCount > 0) {
                                    String updated = c.source + " · " + c.trackCount + " 首"
                                            + (c.exactTrackMatch ? " · ✓ 音轨数吻合" : "");
                                    badgeTv.setText(updated);
                                    badgeTv.setTextColor(c.exactTrackMatch ? EMERALD_LIGHT : GOLD_PRIMARY);
                                    if (c.exactTrackMatch) bg.setStroke(dp(1), EMERALD_LIGHT);
                                } else {
                                    badgeTv.setText(c.source + " · 点击预览曲目");
                                }
                            });
                        }
                    }, "DiscogsTrackPrefetch").start();
                });
            }, "CandidateSearch").start();
        });

        return page;
    }

    private void showCandidatePreviewDialog(MusicBrainzLookup.SearchCandidate cand,
                                            MusicBrainzLookup.AlbumMetadata meta,
                                            int searchGen) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(14), dp(16), dp(8));
        root.setBackgroundColor(BG_OBSIDIAN);

        // Top row: Large Cover Preview + Album/Edition Metadata
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        ImageView coverIv = new ImageView(this);
        coverIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        coverIv.setBackgroundColor(BG_OBSIDIAN);
        if (meta.coverBitmap != null) coverIv.setImageBitmap(meta.coverBitmap);
        else if (cand.thumbBitmap != null) coverIv.setImageBitmap(cand.thumbBitmap);
        else coverIv.setImageResource(R.drawable.ic_launcher);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(dp(116), dp(116));
        cLp.rightMargin = dp(12);
        topRow.addView(coverIv, cLp);

        LinearLayout metaCol = new LinearLayout(this);
        metaCol.setOrientation(LinearLayout.VERTICAL);

        GradientDrawable edBg = new GradientDrawable();
        edBg.setColor(CARD_SURFACE);
        edBg.setCornerRadius(dp(7));
        edBg.setStroke(dp(1), CARD_BORDER);

        TextView albLbl = new TextView(this);
        albLbl.setText("专辑名（可编辑，将作为抓轨目录与 FLAC 专辑名）");
        albLbl.setTextColor(TEXT_SUBTLE);
        albLbl.setTextSize(10f);
        metaCol.addView(albLbl);

        EditText titleEt = new EditText(this);
        titleEt.setText(meta.albumTitle.isEmpty() ? cand.title : meta.albumTitle);
        titleEt.setTextColor(TEXT_WHITE);
        titleEt.setTextSize(13f);
        titleEt.setTypeface(Typeface.DEFAULT_BOLD);
        titleEt.setSingleLine(true);
        titleEt.setPadding(dp(8), dp(6), dp(8), dp(6));
        titleEt.setBackground(edBg);
        metaCol.addView(titleEt, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView artLbl = new TextView(this);
        artLbl.setText("艺术家 / 作曲家（可编辑）");
        artLbl.setTextColor(TEXT_SUBTLE);
        artLbl.setTextSize(10f);
        artLbl.setPadding(0, dp(6), 0, 0);
        metaCol.addView(artLbl);

        EditText artEt = new EditText(this);
        artEt.setText(meta.albumArtist.isEmpty() ? cand.artist : meta.albumArtist);
        artEt.setTextColor(TEXT_WHITE);
        artEt.setTextSize(12f);
        artEt.setSingleLine(true);
        artEt.setPadding(dp(8), dp(6), dp(8), dp(6));
        artEt.setBackground(edBg);
        metaCol.addView(artEt, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        String editionInfo = cand.source + (cand.year.isEmpty() ? "" : (" · " + cand.year));
        TextView edTv = new TextView(this);
        edTv.setText(editionInfo);
        edTv.setTextColor(GOLD_PRIMARY);
        edTv.setTextSize(10.5f);
        edTv.setPadding(0, dp(4), 0, 0);
        metaCol.addView(edTv);

        topRow.addView(metaCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(topRow);

        // One-tap helper for Classical CDs: prepend composer/artist to album title (e.g. "Mahler - Symphonie Nr. 1")
        Button prependBtn = makeDarkButton("＋ 一键在专辑名前加上作曲家/作者前缀");
        prependBtn.setTextSize(11.5f);
        prependBtn.setTextColor(GOLD_BRIGHT);
        prependBtn.setOnClickListener(v -> {
            String curTitle = titleEt.getText().toString().trim();
            String curArt = artEt.getText().toString().trim();
            if (curArt.isEmpty()) return;
            // Take first artist/composer token before comma/slash if long
            String prefix = curArt.split("[,;/·]")[0].trim();
            if (!prefix.isEmpty() && !curTitle.toLowerCase(Locale.US).startsWith(prefix.toLowerCase(Locale.US))) {
                titleEt.setText(prefix + " - " + curTitle);
                titleEt.setSelection(titleEt.getText().length());
            }
        });
        LinearLayout.LayoutParams ppLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
        ppLp.topMargin = dp(8);
        root.addView(prependBtn, ppLp);

        // Track count comparison badge
        int cdTracks = (currentToc != null) ? currentToc.tracks.size() : 0;
        int metaTracks = meta.trackTitles.size();
        boolean match = (cdTracks > 0 && metaTracks == cdTracks);
        TextView matchTv = new TextView(this);
        if (match) {
            matchTv.setText("✓ 音轨数完全吻合（本盘 " + cdTracks + " 首 / 该版次 " + metaTracks + " 首）");
            matchTv.setTextColor(EMERALD_LIGHT);
        } else {
            matchTv.setText("⚠ 音轨数差异（本盘 " + cdTracks + " 首 / 该版次 " + metaTracks + " 首）");
            matchTv.setTextColor(GOLD_BRIGHT);
        }
        matchTv.setTextSize(12f);
        matchTv.setTypeface(Typeface.DEFAULT_BOLD);
        matchTv.setPadding(0, dp(10), 0, dp(6));
        root.addView(matchTv);

        if (meta.editionNotes != null && !meta.editionNotes.isEmpty()) {
            TextView notesTv = new TextView(this);
            notesTv.setText(meta.editionNotes);
            notesTv.setTextColor(TEXT_MUTED);
            notesTv.setTextSize(11f);
            notesTv.setLineSpacing(dp(2), 1.0f);
            notesTv.setPadding(0, 0, 0, dp(6));
            root.addView(notesTv);
        }

        // Scrollable Tracklist Preview
        ScrollView trackScroll = new ScrollView(this);
        TextView trackListTv = new TextView(this);
        trackListTv.setTextColor(TEXT_WHITE);
        trackListTv.setTextSize(12f);
        trackListTv.setLineSpacing(dp(4), 1.0f);
        if (meta.trackTitles.isEmpty()) {
            trackListTv.setText("（该版次未返回曲目列表，仅包含专辑名与封面）");
            trackListTv.setTextColor(TEXT_MUTED);
        } else {
            StringBuilder sb = new StringBuilder();
            java.util.List<Integer> keys = new java.util.ArrayList<>(meta.trackTitles.keySet());
            java.util.Collections.sort(keys);
            for (Integer k : keys) {
                sb.append(String.format(Locale.US, "%02d. %s\n", k, meta.trackTitles.get(k)));
            }
            trackListTv.setText(sb.toString().trim());
        }
        trackScroll.addView(trackListTv);
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(200));
        tsLp.topMargin = dp(4);
        root.addView(trackScroll, tsLp);

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("版次详情预览")
                .setView(root)
                .setNegativeButton("返回换一个", null)
                .setPositiveButton("确认应用此版次", (d, w) -> {
                    String editedTitle = titleEt.getText().toString().trim();
                    String editedArtist = artEt.getText().toString().trim();
                    if (!editedTitle.isEmpty()) meta.albumTitle = editedTitle;
                    meta.albumArtist = editedArtist;
                    if (!meta.albumTitle.isEmpty() || meta.coverBitmap != null) {
                        MusicBrainzLookup.saveManualToCache(MainActivity.this, meta);
                    }
                    applyMetadata(meta, searchGen);
                    String msg = meta.coverBitmap != null
                            ? ("已应用：" + meta.albumTitle + "（含高清封面）")
                            : ("已应用曲目：" + meta.albumTitle + "（未找到封面）");
                    Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                    pager.snapToPage(1, true);
                })
                .show();
    }

    private void showQuickEditMetaDialog() {
        if (currentToc == null) {
            Toast.makeText(this, "请先插入音乐 CD", Toast.LENGTH_SHORT).show();
            return;
        }
        if (albumMeta == null) {
            albumMeta = new MusicBrainzLookup.AlbumMetadata();
            albumMeta.discId = MusicBrainzLookup.computeDiscId(currentToc);
        }

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));

        TextView l1 = new TextView(this);
        l1.setText("专辑名（用于抓轨文件夹名与 FLAC 标签）");
        l1.setTextColor(TEXT_MUTED);
        l1.setTextSize(11.5f);
        box.addView(l1);

        EditText albEt = new EditText(this);
        albEt.setText(albumMeta.albumTitle);
        albEt.setTextColor(TEXT_WHITE);
        albEt.setSingleLine(true);
        box.addView(albEt);

        TextView l2 = new TextView(this);
        l2.setText("艺术家 / 作曲家");
        l2.setTextColor(TEXT_MUTED);
        l2.setTextSize(11.5f);
        l2.setPadding(0, dp(8), 0, 0);
        box.addView(l2);

        EditText artEt = new EditText(this);
        artEt.setText(albumMeta.albumArtist);
        artEt.setTextColor(TEXT_WHITE);
        artEt.setSingleLine(true);
        box.addView(artEt);

        Button prependBtn = makeDarkButton("＋ 一键在专辑名前加上作曲家/作者前缀");
        prependBtn.setTextSize(11.5f);
        prependBtn.setTextColor(GOLD_BRIGHT);
        prependBtn.setOnClickListener(v -> {
            String curTitle = albEt.getText().toString().trim();
            String curArt = artEt.getText().toString().trim();
            if (curArt.isEmpty()) return;
            String prefix = curArt.split("[,;/·]")[0].trim();
            if (!prefix.isEmpty() && !curTitle.toLowerCase(Locale.US).startsWith(prefix.toLowerCase(Locale.US))) {
                albEt.setText(prefix + " - " + curTitle);
                albEt.setSelection(albEt.getText().length());
            }
        });
        LinearLayout.LayoutParams ppLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        ppLp.topMargin = dp(10);
        box.addView(prependBtn, ppLp);

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("编辑专辑名与艺术家")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    albumMeta.albumTitle = albEt.getText().toString().trim();
                    albumMeta.albumArtist = artEt.getText().toString().trim();
                    MusicBrainzLookup.saveManualToCache(this, albumMeta);
                    applyMetadata(albumMeta, discGeneration.get());
                    Toast.makeText(this, "已更新：" + albumMeta.albumTitle, Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private void showDiscogsTokenDialog(Button tokenBtn) {
        EditText et = new EditText(this);
        et.setHint("粘贴 Discogs Personal Access Token");
        et.setHintTextColor(TEXT_SUBTLE);
        et.setTextColor(TEXT_WHITE);
        et.setSingleLine(true);
        et.setText(prefs.getString("discogs_token", ""));
        et.setPadding(dp(16), dp(14), dp(16), dp(14));

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("配置免费 Discogs Token")
                .setMessage("在 discogs.com/settings/developers 点「Generate new token」免费获取。\n\n配置后，编号/条码/模糊搜索会自动加入 Discogs 1700 万张实体首版库，并支持拉取首版原图高清封面！")
                .setView(et)
                .setNeutralButton("清除", (d, w) -> {
                    prefs.edit().remove("discogs_token").apply();
                    MusicBrainzLookup.setDiscogsToken("");
                    tokenBtn.setText("Discogs Token");
                    tokenBtn.setTextColor(GOLD_PRIMARY);
                    Toast.makeText(this, "已清除 Discogs Token", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    String tok = et.getText().toString().trim();
                    prefs.edit().putString("discogs_token", tok).apply();
                    MusicBrainzLookup.setDiscogsToken(tok);
                    boolean ok = MusicBrainzLookup.hasDiscogsToken();
                    tokenBtn.setText(ok ? "✓ Discogs" : "Discogs Token");
                    tokenBtn.setTextColor(ok ? EMERALD_LIGHT : GOLD_PRIMARY);
                    Toast.makeText(this, ok ? "已启用 Discogs 实体首版库搜索！" : "Token 为空", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private void hideKeyboard(View anchor) {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                View focus = getCurrentFocus();
                View target = (focus != null) ? focus : anchor;
                if (target != null) {
                    imm.hideSoftInputFromWindow(target.getWindowToken(), 0);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void clearCurrentDiscMatch() {
        UsbScsiCdDrive.CdToc toc = currentToc;
        if (toc == null) {
            Toast.makeText(this, "当前未插入光盘", Toast.LENGTH_SHORT).show();
            return;
        }
        String discId = MusicBrainzLookup.computeDiscId(toc);
        MusicBrainzLookup.clearCacheForDisc(this, discId);
        albumMeta = null;
        for (UsbScsiCdDrive.CdTrack tr : toc.tracks) {
            tr.title = String.format(Locale.US, "Track %02d", tr.trackNumber);
            tr.artist = "";
        }
        runOnUiThread(() -> {
            coverArtView.setImageResource(R.drawable.ic_launcher);
            setStatusBadge("○ 已清除匹配信息", TEXT_MUTED, CARD_SURFACE);
            updateTrackUi();
            rebuildTrackListUi();
            updateRipPageInfo();
            Toast.makeText(this, "已清除当前光盘的封面、曲目匹配与本地缓存", Toast.LENGTH_SHORT).show();
        });
    }

    private void applyMetadata(MusicBrainzLookup.AlbumMetadata meta, int expectedGen) {
        if (expectedGen != discGeneration.get()) return; // Stale result from previous disc
        albumMeta = meta;
        UsbScsiCdDrive.CdToc toc = currentToc;
        if (toc != null) {
            for (UsbScsiCdDrive.CdTrack tr : toc.tracks) {
                String matchedTitle = meta.trackTitles.get(tr.trackNumber);
                if (matchedTitle != null && !matchedTitle.isEmpty()) {
                    tr.title = matchedTitle;
                }
                if (!meta.albumArtist.isEmpty()) {
                    tr.artist = meta.albumArtist;
                }
            }
        }
        runOnUiThread(() -> {
            if (expectedGen != discGeneration.get()) return;
            if (meta.coverBitmap != null) {
                coverArtView.setImageBitmap(meta.coverBitmap);
                setStatusBadge("● 已匹配封面与曲目", EMERALD_LIGHT, EMERALD_BG);
            } else if (!meta.albumTitle.isEmpty()) {
                coverArtView.setImageResource(R.drawable.ic_launcher);
                setStatusBadge("● 已匹配曲目信息", EMERALD_LIGHT, EMERALD_BG);
            } else {
                coverArtView.setImageResource(R.drawable.ic_launcher);
                setStatusBadge("○ 未找到匹配（可手动搜索）", GOLD_PRIMARY, Color.parseColor("#231E15"));
            }
            updateTrackUi();
            rebuildTrackListUi();
            updateRipPageInfo();
        });
    }

    private void updateRipPageInfo() {
        runOnUiThread(() -> {
            if (ripDriveInfoText == null) return;
            String driveStr = cdDrive.isOpen() ? cdDrive.getDriveModel() : "未连接";
            String discStr = (currentToc != null) ? (currentToc.tracks.size() + " 首音轨") : "无光盘";
            String albStr = (albumMeta != null && !albumMeta.albumTitle.isEmpty())
                    ? (albumMeta.albumTitle
                    + (albumMeta.discCount > 1 ? (" [Disc " + albumMeta.discNumber + "/" + albumMeta.discCount + "]") : "")
                    + (albumMeta.albumArtist.isEmpty() ? "" : " - " + albumMeta.albumArtist))
                    : "未匹配（可点右侧手动搜索）";
            String idStr = (albumMeta != null && !albumMeta.discId.isEmpty()) ? albumMeta.discId : "-";
            String offStr = currentDriveOffset.formattedOffset() + " samples (" + currentDriveOffset.sourceLabel + ")";
            ripDriveInfoText.setText("光驱：" + driveStr + "\n偏移：" + offStr + "\n光盘：" + discStr + "\n专辑：" + albStr + "\nDiscID：" + idStr);
            updateFullPathPreview();
        });
    }

    private void startRippingInline() {
        if (currentToc == null || currentToc.tracks.isEmpty()) {
            Toast.makeText(this, "请先插入音乐 CD", Toast.LENGTH_SHORT).show();
            return;
        }
        if (isRipping) return;

        // Prompt once for All Files Access so folder.jpg / cover.jpg can be saved in Music/<Album>/ for Sony W.Music
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()
                && !prefs.getBoolean("asked_all_files", false)) {
            prefs.edit().putBoolean("asked_all_files", true).apply();
            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("授予文件访问以保存 folder.jpg 封面")
                    .setMessage("Android 16 默认禁止向 Music 目录写入 folder.jpg / cover.jpg。\n\n授予「所有文件访问」后，抓轨时会同时内嵌 WAV 封面并写入 folder.jpg，让索尼自带 W.Music 100% 显示高清封面。")
                    .setNegativeButton("先直接抓轨", (d, w) -> startRippingInline())
                    .setPositiveButton("去开启权限", (d, w) -> {
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Throwable t) {
                            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                        }
                    })
                    .show();
            return;
        }

        stopPlayback();

        String sub = subfolderInput.getText().toString().trim();
        if (sub.isEmpty()) sub = "WalkmanCD";
        boolean secure = secureModeCheck.isChecked();
        prefs.edit().putString("rip_subfolder", sub).putBoolean("rip_secure", secure).apply();

        String volName = (storageOptions != null && selectedStorageIdx < storageOptions.size())
                ? storageOptions.get(selectedStorageIdx).volumeName : "external_primary";

        isRipping = true;
        ripCancelFlag.set(false);
        ripStartBtn.setVisibility(View.GONE);
        ripProgressBox.setVisibility(View.VISIBLE);
        ripProgressBar.setProgress(0);
        ripProgressText.setText("正在启动无损抓轨" + (secure ? "（双遍校验）" : "") + "...");
        acquireWakeLock();
        CdForegroundService.startOrUpdate(this, "正在无损抓轨 CD...", "请勿拔出光驱");

        final String finalSub = sub;
        final boolean useFlac = ripUseFlac;
        final int appliedOffset = currentDriveOffset.offsetSamples;
        new Thread(() -> {
            CdRipper.ripAllTracks(this, cdDrive, currentToc, albumMeta, volName, finalSub, secure, useFlac, appliedOffset, ripCancelFlag,
                    new CdRipper.ProgressCallback() {
                        @Override
                        public void onProgress(int trackIdx, int totalTracks, String trackTitle, int trackPercent, int retries) {
                            runOnUiThread(() -> {
                                ripProgressBar.setProgress(trackPercent);
                                ripProgressText.setText("正在抓取 " + trackIdx + "/" + totalTracks + " (" + trackPercent + "%)"
                                        + (retries > 0 ? " · 重试 " + retries + " 次" : "") + "\n" + trackTitle);
                                setStatusBadge("● 抓轨 " + trackIdx + "/" + totalTracks + " (" + trackPercent + "%)",
                                        GOLD_BRIGHT, Color.parseColor("#231E15"));
                            });
                            if (trackPercent % 10 == 0) {
                                CdForegroundService.startOrUpdate(MainActivity.this,
                                        "抓轨 " + trackIdx + "/" + totalTracks + " (" + trackPercent + "%)", trackTitle);
                            }
                        }

                        @Override
                        public void onCompleted(int rippedCount, int totalRetries, String folderDisplay) {
                            isRipping = false;
                            releaseWakeLock();
                            CdForegroundService.stop(MainActivity.this);
                            runOnUiThread(() -> {
                                ripProgressBox.setVisibility(View.GONE);
                                ripStartBtn.setVisibility(View.VISIBLE);
                                setStatusBadge("● 抓轨完成 (" + rippedCount + " 首)", EMERALD_LIGHT, EMERALD_BG);
                                String offDisp = (appliedOffset > 0 ? "+" : "") + appliedOffset + " samples";
                                String fmtDisp = useFlac ? "FLAC（原生内嵌封面与多碟标签）" : "WAV";
                                new AlertDialog.Builder(MainActivity.this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                        .setTitle("无损抓轨完成")
                                        .setMessage("已保存 " + rippedCount + " 首无损 " + fmtDisp + " 到：\n" + folderDisplay
                                                + "\n\n读取偏移校正：" + offDisp
                                                + "\n校验重试次数：" + totalRetries + " 次\n自带 W.Music 可直接扫描播放！")
                                        .setPositiveButton("确定", null)
                                        .show();
                            });
                        }

                        @Override
                        public void onError(String err) {
                            isRipping = false;
                            releaseWakeLock();
                            CdForegroundService.stop(MainActivity.this);
                            runOnUiThread(() -> {
                                ripProgressBox.setVisibility(View.GONE);
                                ripStartBtn.setVisibility(View.VISIBLE);
                                setStatusBadge("○ 抓轨出错", DANGER_RED, Color.parseColor("#261418"));
                                Toast.makeText(MainActivity.this, err, Toast.LENGTH_LONG).show();
                            });
                        }
                    });
        }, "CdRipperThread").start();
    }

    // --- USB Drive Connection & Playback ---

    private void scanAndConnectDrive() {
        scanAndConnectDrive(false);
    }

    private void scanAndConnectDrive(boolean forceRefresh) {
        UsbDevice dev = UsbScsiCdDrive.findOpticalDevice(usbManager);
        if (dev == null) {
            setStatusBadge("○ 未检测到 USB 光驱", TEXT_MUTED, CARD_SURFACE);
            return;
        }
        if (usbManager.hasPermission(dev)) {
            openDriveAndLoadDisc(dev, forceRefresh);
        } else {
            setStatusBadge("○ 请求 USB 权限...", GOLD_PRIMARY, Color.parseColor("#231E15"));
            Intent permIntent = new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName());
            PendingIntent pi = PendingIntent.getBroadcast(
                    this, 0, permIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            usbManager.requestPermission(dev, pi);
        }
    }

    private void openDriveAndLoadDisc(UsbDevice dev) {
        openDriveAndLoadDisc(dev, false);
    }

    private void openDriveAndLoadDisc(UsbDevice dev, boolean forceRefresh) {
        final int gen = discGeneration.incrementAndGet();
        isLoadingDisc = true;
        stopPlayback();
        clearDiscUiState("正在读取光盘目录...", "请稍候");
        setStatusBadge("○ 正在读盘...", GOLD_PRIMARY, Color.parseColor("#231E15"));
        new Thread(() -> {
            try {
                if (!cdDrive.open(dev)) {
                    setStatusBadge("○ 光驱打开失败", DANGER_RED, Color.parseColor("#261418"));
                    return;
                }
                if (gen != discGeneration.get()) return;

                final String model = cdDrive.getDriveModel();
                currentDriveOffset = DriveOffsetDb.resolveOffline(prefs, model);
                updateOffsetSelectorText();

                new Thread(() -> {
                    DriveOffsetDb.OffsetResult online = DriveOffsetDb.lookupOnlineAccurateRip(prefs, model);
                    if (gen == discGeneration.get()) {
                        currentDriveOffset = online;
                        updateOffsetSelectorText();
                        updateRipPageInfo();
                    }
                }, "AccurateRipOffsetLookup").start();

                loadTocAndMetadataForOpenDrive(gen, forceRefresh);
            } catch (Throwable t) {
                if (gen != discGeneration.get()) return;
                setStatusBadge("○ 读盘失败", DANGER_RED, Color.parseColor("#261418"));
                clearDiscUiState("未读取到音乐 CD", t.getMessage());
            } finally {
                if (gen == discGeneration.get()) isLoadingDisc = false;
            }
        }, "CdLoader").start();
    }

    private void reloadDiscInOpenDrive() {
        if (!cdDrive.isOpen() || isPlaying || isRipping || isLoadingDisc) return;
        final int gen = discGeneration.incrementAndGet();
        isLoadingDisc = true;
        clearDiscUiState("检测到新光盘 · 正在读盘...", "请稍候");
        setStatusBadge("○ 检测到新光盘...", GOLD_PRIMARY, Color.parseColor("#231E15"));
        new Thread(() -> {
            try {
                loadTocAndMetadataForOpenDrive(gen, false);
            } catch (Throwable t) {
                if (gen != discGeneration.get()) return;
                setStatusBadge("○ 读盘失败", DANGER_RED, Color.parseColor("#261418"));
                clearDiscUiState("未读取到音乐 CD", t.getMessage());
            } finally {
                if (gen == discGeneration.get()) isLoadingDisc = false;
            }
        }, "CdReloader").start();
    }

    private void loadTocAndMetadataForOpenDrive(int gen, boolean forceRefresh) throws Exception {
        UsbScsiCdDrive.CdToc toc = cdDrive.readToc();
        if (gen != discGeneration.get()) return;
        currentToc = toc;
        currentTrackIndex = 0;

        runOnUiThread(() -> {
            if (gen != discGeneration.get()) return;
            setStatusBadge("● CD 就绪 · 加载封面...", EMERALD_LIGHT, EMERALD_BG);
            updateTrackUi();
            rebuildTrackListUi();
            updateRipPageInfo();
        });

        MusicBrainzLookup.AlbumMetadata meta = MusicBrainzLookup.lookup(this, toc, forceRefresh);
        applyMetadata(meta, gen);
    }

    private void clearDiscUiState(String title, String sub) {
        currentToc = null;
        albumMeta = null;
        currentTrackIndex = 0;
        runOnUiThread(() -> {
            coverArtView.setImageResource(R.drawable.ic_launcher);
            trackTitleView.setText(title);
            trackSubView.setText(sub != null ? sub : "");
            seekBar.setProgress(0);
            seekBar.setMax(0);
            seekCurrentText.setText("00:00");
            seekTotalText.setText("00:00");
            rebuildTrackListUi();
            updateRipPageInfo();
        });
    }

    private void startDiscMonitor() {
        monitorRunning = true;
        discMonitorThread = new Thread(() -> {
            while (monitorRunning) {
                try {
                    Thread.sleep(1800);
                } catch (InterruptedException e) {
                    break;
                }
                if (!monitorRunning || isPlaying || isRipping || isLoadingDisc || !cdDrive.isOpen()) {
                    continue;
                }
                UsbScsiCdDrive.DiscState st = cdDrive.pollDiscState();
                if (st == UsbScsiCdDrive.DiscState.NO_DISC) {
                    if (currentToc != null) {
                        discGeneration.incrementAndGet();
                        clearDiscUiState("光盘已弹出", "放入新 CD 后将自动识别");
                        setStatusBadge("○ 无光盘", TEXT_MUTED, CARD_SURFACE);
                    }
                } else if (st == UsbScsiCdDrive.DiscState.SPINNING_UP) {
                    setStatusBadge("○ 光盘起转读盘中...", GOLD_PRIMARY, Color.parseColor("#231E15"));
                } else if (st == UsbScsiCdDrive.DiscState.DISC_CHANGED
                        || (st == UsbScsiCdDrive.DiscState.READY && currentToc == null)) {
                    reloadDiscInOpenDrive();
                }
            }
        }, "CdDiscMonitor");
        discMonitorThread.setDaemon(true);
        discMonitorThread.start();
    }

    private void setupAudioFocus() {
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(focusChange -> {
                    if (focusChange == AudioManager.AUDIOFOCUS_LOSS
                            || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        // Another player (e.g. Sony W.Music) started playing -> pause cleanly
                        if (isPlaying && !isPaused) {
                            isPaused = true;
                            audioPlayer.pause();
                            runOnUiThread(() -> playPauseBtn.setImageResource(R.drawable.ic_play));
                        }
                    }
                })
                .build();
    }

    private boolean requestAudioFocus() {
        if (audioManager == null || audioFocusRequest == null) return true;
        int res = audioManager.requestAudioFocus(audioFocusRequest);
        return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonAudioFocus() {
        if (audioManager != null && audioFocusRequest != null) {
            try { audioManager.abandonAudioFocusRequest(audioFocusRequest); } catch (Throwable ignored) {}
        }
    }

    private void togglePlayPause() {
        if (isRipping) {
            Toast.makeText(this, "正在抓轨中，请等待完成", Toast.LENGTH_SHORT).show();
            return;
        }
        if (currentToc == null || currentToc.tracks.isEmpty()) {
            scanAndConnectDrive();
            return;
        }
        if (isPlaying && !isPaused) {
            isPaused = true;
            audioPlayer.pause();
            playPauseBtn.setImageResource(R.drawable.ic_play);
        } else if (isPlaying && isPaused) {
            requestAudioFocus();
            isPaused = false;
            audioPlayer.resume();
            playPauseBtn.setImageResource(R.drawable.ic_pause);
        } else {
            playTrack(currentTrackIndex);
        }
    }

    private void playPrevTrack() {
        if (currentToc == null || currentToc.tracks.isEmpty() || isRipping) return;
        currentTrackIndex = (currentTrackIndex - 1 + currentToc.tracks.size()) % currentToc.tracks.size();
        playTrack(currentTrackIndex);
    }

    private void playNextTrack() {
        if (currentToc == null || currentToc.tracks.isEmpty() || isRipping) return;
        currentTrackIndex = (currentTrackIndex + 1) % currentToc.tracks.size();
        playTrack(currentTrackIndex);
    }

    private static class AudioChunk {
        final byte[] data;
        final int length;
        final int lbaAfter;
        final boolean eof;

        AudioChunk(byte[] data, int length, int lbaAfter, boolean eof) {
            this.data = data;
            this.length = length;
            this.lbaAfter = lbaAfter;
            this.eof = eof;
        }
    }

    private void playTrack(int index) {
        stopPlayback();
        UsbScsiCdDrive.CdToc toc = currentToc;
        if (toc == null || index < 0 || index >= toc.tracks.size()) return;
        currentTrackIndex = index;
        updateTrackUi();

        requestAudioFocus();
        final long session = playSessionId.incrementAndGet();
        final UsbScsiCdDrive.CdTrack tr = toc.tracks.get(index);
        playStopFlag.set(false);
        isPlaying = true;
        isPaused = false;
        seekTargetLba = -1;
        playPauseBtn.setImageResource(R.drawable.ic_pause);
        rebuildTrackListUi();

        acquireWakeLock();
        String subNotif = (albumMeta != null && !albumMeta.albumArtist.isEmpty())
                ? albumMeta.albumArtist : "44.1 kHz / 16-bit · 源码直通";
        CdForegroundService.startOrUpdate(this, tr.title, subNotif);

        // ~2.7s read-ahead buffer (10 chunks x 20 sectors) decouples USB SCSI reads from AudioTrack writes
        final ArrayBlockingQueue<AudioChunk> queue = new ArrayBlockingQueue<>(10);
        final int chunkSectors = 20;

        readerThread = new Thread(() -> {
            int lba = tr.startLba;
            int endLba = tr.endLba;
            try {
                while (lba < endLba && !playStopFlag.get() && session == playSessionId.get()) {
                    int jump = seekTargetLba;
                    if (jump >= tr.startLba && jump < endLba) {
                        seekTargetLba = -1;
                        lba = jump;
                        queue.clear();
                    }
                    int count = Math.min(chunkSectors, endLba - lba);
                    byte[] buf = new byte[count * UsbScsiCdDrive.CDDA_SECTOR_BYTES];
                    int n = cdDrive.readAudioSectors(lba, count, buf);
                    if (n <= 0) break;
                    lba += count;
                    AudioChunk chunk = new AudioChunk(buf, n, lba, false);
                    while (!playStopFlag.get() && session == playSessionId.get()) {
                        if (seekTargetLba >= tr.startLba && seekTargetLba < endLba) {
                            break; // immediately honor new seek
                        }
                        if (queue.offer(chunk, 50, TimeUnit.MILLISECONDS)) break;
                    }
                }
            } catch (Throwable t) {
                if (!playStopFlag.get() && session == playSessionId.get()) {
                    setStatusBadge("○ 读盘中断", DANGER_RED, Color.parseColor("#261418"));
                }
            } finally {
                if (!playStopFlag.get() && session == playSessionId.get()) {
                    queue.offer(new AudioChunk(null, 0, tr.endLba, true));
                }
            }
        }, "CdUsbReader");

        playThread = new Thread(() -> {
            try {
                if (!audioPlayer.open44100()) return;
                setStatusBadge(audioPlayer.isOffloaded() ? "● Bit-Perfect 源码直通" : "○ 系统混音",
                        EMERALD_LIGHT, EMERALD_BG);
                readerThread.start();

                while (!playStopFlag.get() && session == playSessionId.get()) {
                    if (isPaused) {
                        Thread.sleep(25);
                        continue;
                    }
                    AudioChunk chunk = queue.poll(60, TimeUnit.MILLISECONDS);
                    if (chunk == null) continue;
                    if (chunk.eof) break;
                    if (audioPlayer.writePcm16(chunk.data, 0, chunk.length) < 0) break;

                    final int secNow = (chunk.lbaAfter - tr.startLba) / UsbScsiCdDrive.SECTORS_PER_SEC;
                    runOnUiThread(() -> {
                        if (!userDraggingSeek && session == playSessionId.get()) {
                            seekBar.setProgress(secNow);
                            seekCurrentText.setText(formatSec(secNow));
                        }
                    });
                }

                if (!playStopFlag.get() && session == playSessionId.get()) {
                    runOnUiThread(() -> {
                        if (session != playSessionId.get()) return;
                        UsbScsiCdDrive.CdToc cur = currentToc;
                        if (cur != null && currentTrackIndex + 1 < cur.tracks.size()) {
                            playTrack(currentTrackIndex + 1);
                        } else {
                            stopPlayback();
                        }
                    });
                }
            } catch (Throwable t) {
                if (!playStopFlag.get() && session == playSessionId.get()) {
                    setStatusBadge("○ 播放中断", DANGER_RED, Color.parseColor("#261418"));
                }
            }
        }, "CdAudioWriter");
        playThread.start();
    }

    private void stopPlayback() {
        playSessionId.incrementAndGet();
        playStopFlag.set(true);
        isPlaying = false;
        isPaused = false;
        audioPlayer.close();
        abandonAudioFocus();
        Thread rt = readerThread;
        readerThread = null;
        if (rt != null) rt.interrupt();
        Thread pt = playThread;
        playThread = null;
        if (pt != null) {
            pt.interrupt();
            try { pt.join(250); } catch (InterruptedException ignored) {}
        }
        if (rt != null) {
            try { rt.join(250); } catch (InterruptedException ignored) {}
        }
        if (!isRipping) {
            releaseWakeLock();
            CdForegroundService.stop(this);
        }
        runOnUiThread(() -> playPauseBtn.setImageResource(R.drawable.ic_play));
    }

    private void ejectDisc() {
        discGeneration.incrementAndGet();
        stopPlayback();
        clearDiscUiState("光盘已弹出", "放入新 CD 后将自动识别");
        setStatusBadge("○ 光盘已弹出", TEXT_MUTED, CARD_SURFACE);
        new Thread(() -> {
            try {
                cdDrive.eject();
            } catch (Throwable t) {
                runOnUiThread(() -> Toast.makeText(this, "弹出失败: " + t.getMessage(), Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    private void updateTrackUi() {
        if (currentToc == null || currentTrackIndex >= currentToc.tracks.size()) return;
        UsbScsiCdDrive.CdTrack tr = currentToc.tracks.get(currentTrackIndex);
        trackTitleView.setText(tr.title);
        String sub = "";
        if (albumMeta != null && !albumMeta.albumArtist.isEmpty()) sub = albumMeta.albumArtist;
        if (albumMeta != null && !albumMeta.albumTitle.isEmpty()) {
            sub = sub.isEmpty() ? albumMeta.albumTitle : (sub + "  ·  " + albumMeta.albumTitle);
        }
        if (sub.isEmpty()) {
            sub = String.format(Locale.US, "Track %02d / %02d",
                    tr.trackNumber, currentToc.tracks.size());
        }
        trackSubView.setText(sub);
        seekBar.setMax(tr.durationSec());
        seekBar.setProgress(0);
        seekCurrentText.setText("00:00");
        seekTotalText.setText(formatSec(tr.durationSec()));
    }

    // --- UI Builders & Custom Snap Horizontal Pager ---

    private LinearLayout buildTransportBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(dp(16), dp(4), dp(16), dp(4));

        ImageView prevBtn = makeVectorBtn(R.drawable.ic_prev, dp(11), false);
        prevBtn.setOnClickListener(v -> playPrevTrack());

        playPauseBtn = makeVectorBtn(R.drawable.ic_play, dp(12), true);
        playPauseBtn.setOnClickListener(v -> togglePlayPause());

        ImageView nextBtn = makeVectorBtn(R.drawable.ic_next, dp(11), false);
        nextBtn.setOnClickListener(v -> playNextTrack());

        LinearLayout.LayoutParams sideLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(dp(66), dp(66));
        midLp.leftMargin = dp(30);
        midLp.rightMargin = dp(30);

        bar.addView(prevBtn, sideLp);
        bar.addView(playPauseBtn, midLp);
        bar.addView(nextBtn, sideLp);
        return bar;
    }

    private ImageView makeVectorBtn(int resId, int padPx, boolean isCenter) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(resId);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setPadding(padPx, padPx, padPx, padPx);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        if (isCenter) {
            bg.setColor(CARD_SURFACE);
            bg.setStroke(dp(1), Color.parseColor("#2B2F3F"));
        } else {
            bg.setColor(Color.TRANSPARENT);
        }
        iv.setBackground(bg);
        return iv;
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

    private TextView makeSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(GOLD_PRIMARY);
        tv.setTextSize(12.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, dp(6));
        return tv;
    }

    private TextView makeFieldLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(TEXT_MUTED);
        tv.setTextSize(11.5f);
        tv.setPadding(0, dp(8), 0, dp(4));
        return tv;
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

    private TextView makeSpecBadge(String text, int fg, int bg) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(10.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLetterSpacing(0.05f);
        tv.setPadding(dp(9), dp(4), dp(9), dp(4));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(6));
        gd.setStroke(dp(1), Color.argb(65, Color.red(fg), Color.green(fg), Color.blue(fg)));
        tv.setBackground(gd);
        return tv;
    }

    private void setStatusBadge(String text, int fg, int bg) {
        runOnUiThread(() -> {
            statusBadge.setText(text);
            statusBadge.setTextColor(fg);
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(bg);
            gd.setCornerRadius(dp(6));
            gd.setStroke(dp(1), Color.argb(65, Color.red(fg), Color.green(fg), Color.blue(fg)));
            statusBadge.setBackground(gd);
        });
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WalkmanCD::PlayRip");
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
    }

    private String formatSec(int sec) {
        if (sec < 0) sec = 0;
        return String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        monitorRunning = false;
        if (discMonitorThread != null) discMonitorThread.interrupt();
        stopPlayback();
        ripCancelFlag.set(true);
        cdDrive.close();
        try { unregisterReceiver(usbReceiver); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    /**
     * Smooth ViewPager-like 3-page HorizontalScrollView:
     * - Direction-locked gesture interception (vertical ScrollViews never fight horizontal swipes)
     * - VelocityTracker + 18% drag threshold so light flicks switch pages effortlessly
     * - 220ms DecelerateInterpolator snap animation
     */
    private static class SnapHorizontalPager extends HorizontalScrollView {
        interface OnPageSelected { void onPage(int page); }

        private final int pageWidth;
        private final int pageCount;
        private final int touchSlop;
        private final OnPageSelected listener;
        private int currentPage = 1;
        private boolean pagingEnabled = true;

        private float downX, downY;
        private int startScrollX;
        private boolean isHorizontalDrag = false;
        private VelocityTracker velocityTracker;
        private ObjectAnimator snapAnimator;

        SnapHorizontalPager(Context ctx, int pageWidth, int pageCount, OnPageSelected listener) {
            super(ctx);
            this.pageWidth = pageWidth;
            this.pageCount = Math.max(1, pageCount);
            this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
            this.listener = listener;
            setHorizontalScrollBarEnabled(false);
            setOverScrollMode(OVER_SCROLL_NEVER);
        }

        void setPagingEnabled(boolean enabled) {
            this.pagingEnabled = enabled;
        }

        void snapToPage(int page, boolean smooth) {
            page = Math.max(0, Math.min(pageCount - 1, page));
            currentPage = page;
            int targetX = page * pageWidth;
            if (snapAnimator != null) snapAnimator.cancel();
            if (smooth) {
                snapAnimator = ObjectAnimator.ofInt(this, "scrollX", getScrollX(), targetX);
                snapAnimator.setDuration(220);
                snapAnimator.setInterpolator(new DecelerateInterpolator(1.8f));
                snapAnimator.start();
            } else {
                scrollTo(targetX, 0);
            }
            if (listener != null) listener.onPage(page);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (!pagingEnabled) return false;
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (snapAnimator != null) snapAnimator.cancel();
                    downX = ev.getX();
                    downY = ev.getY();
                    startScrollX = getScrollX();
                    isHorizontalDrag = false;
                    recycleVelocity();
                    velocityTracker = VelocityTracker.obtain();
                    velocityTracker.addMovement(ev);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (velocityTracker != null) velocityTracker.addMovement(ev);
                    float dx = Math.abs(ev.getX() - downX);
                    float dy = Math.abs(ev.getY() - downY);
                    if (dx > touchSlop && dx > dy * 1.15f) {
                        isHorizontalDrag = true;
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    isHorizontalDrag = false;
                    recycleVelocity();
                    break;
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!pagingEnabled) return false;
            if (velocityTracker == null) velocityTracker = VelocityTracker.obtain();
            velocityTracker.addMovement(ev);

            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (snapAnimator != null) snapAnimator.cancel();
                    downX = ev.getX();
                    downY = ev.getY();
                    startScrollX = getScrollX();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float deltaX = downX - ev.getX();
                    int targetX = Math.max(0, Math.min(pageWidth * (pageCount - 1), Math.round(startScrollX + deltaX)));
                    scrollTo(targetX, 0);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    velocityTracker.computeCurrentVelocity(1000);
                    float vx = velocityTracker.getXVelocity();
                    recycleVelocity();

                    int dragged = getScrollX() - (currentPage * pageWidth);
                    int threshold = pageWidth / 5; // 20% drag triggers page flip
                    int next = currentPage;
                    if (vx < -250 || dragged > threshold) {
                        next = currentPage + 1;
                    } else if (vx > 250 || dragged < -threshold) {
                        next = currentPage - 1;
                    }
                    isHorizontalDrag = false;
                    snapToPage(next, true);
                    return true;
            }
            return true;
        }

        @Override
        public void fling(int velocityX) {
            // Handled smoothly by our VelocityTracker + ObjectAnimator in onTouchEvent
        }

        private void recycleVelocity() {
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
        }
    }
}
