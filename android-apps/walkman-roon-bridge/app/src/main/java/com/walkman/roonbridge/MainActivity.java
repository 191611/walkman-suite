package com.walkman.roonbridge;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.InputType;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Sony Walkman Black & Gold Flagship UI v4.0:
 * - Pixel-aligned spec badges matching the sharp square album cover edges
 * - Synchronized identical-speed marquee for long classical track titles & artist lines
 * - Ultra-clean main screen: Stop service & Logs tucked inside the minimal ⋮ menu
 * - Minimal pure-white vector transport controls
 */
public class MainActivity extends Activity implements BridgeService.UiListener {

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
    private int coverSizePx;

    // Header spec & status badges
    private TextView specRateBadge;
    private TextView outputModeBadge;

    // Mode A: Now Playing
    private LinearLayout nowPlayingContainer;
    private ImageView coverArtView;
    private TextView trackTitleView;
    private TextView trackSubView;
    private SeekBar seekBar;
    private TextView seekCurrentText;
    private TextView seekTotalText;
    private boolean userDraggingSeek = false;

    // Mode B: Standby / DAC Rate Dashboard
    private LinearLayout dacDashContainer;
    private TextView bigRateNumber;
    private TextView bigRateUnit;
    private TextView extHintText;
    private Button startInlineBtn;

    // Transport Controls
    private LinearLayout transportBar;
    private ImageView playPauseBtn;

    private List<String> latestLogs = new ArrayList<>();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private boolean lastPlayingState = false;
    private boolean hasRoonTrackDuration = false;

    private final Runnable timerTick = new Runnable() {
        @Override
        public void run() {
            if (lastPlayingState && !hasRoonTrackDuration && !userDraggingSeek && seekCurrentText != null) {
                long sec = BridgeService.getCurrentElapsedMs() / 1000L;
                seekCurrentText.setText(formatSec((int) sec));
            }
            uiHandler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("bridge_prefs", MODE_PRIVATE);

        Window w = getWindow();
        w.setStatusBarColor(BG_OBSIDIAN);
        w.setNavigationBarColor(BG_OBSIDIAN);

        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        coverSizePx = Math.min(screenW - dp(52), Math.min(screenH / 2 - dp(6), dp(312)));

        setContentView(buildRootView());

        if (prefs.getBoolean("auto_start", true) && !BridgeService.isBridgeRunning()) {
            startBridgeService();
        }
    }

    private View buildRootView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_OBSIDIAN);

        final int baseH = dp(12);
        final int baseTop = dp(16);
        final int baseBottom = dp(18);
        root.setPadding(baseH, baseTop + dp(28), baseH, baseBottom);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(baseH + sys.left, baseTop + sys.top, baseH + sys.right, baseBottom + sys.bottom);
            return insets;
        });

        // 1. Minimal Header (Brand + Status + ⋮ overflow button)
        root.addView(buildHeader());

        // 2. Main Hero Card (Spans spaciously now that bottom Stop button is gone)
        LinearLayout heroCard = buildHeroCard();
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        heroLp.topMargin = dp(14);
        heroLp.bottomMargin = dp(16);
        root.addView(heroCard, heroLp);

        // 3. Minimal Pure-White Vector Transport Controls
        transportBar = buildTransportBar();
        LinearLayout.LayoutParams transLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        transLp.bottomMargin = dp(4);
        root.addView(transportBar, transLp);

        return root;
    }

    private View buildHeader() {
        LinearLayout headerWrap = new LinearLayout(this);
        headerWrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        TextView brand = new TextView(this);
        brand.setText("WALKMAN · STREAMING BRIDGE");
        brand.setTextColor(GOLD_PRIMARY);
        brand.setTextSize(11f);
        brand.setLetterSpacing(0.16f);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(brand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Minimal vertical 3-dots icon for Settings / Logs / Stop Service
        ImageView moreBtn = new ImageView(this);
        moreBtn.setImageResource(R.drawable.ic_more);
        moreBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        moreBtn.setPadding(dp(8), dp(6), dp(4), dp(6));
        moreBtn.setOnClickListener(v -> showSettingsDialog());
        bar.addView(moreBtn, new LinearLayout.LayoutParams(dp(36), dp(34)));

        headerWrap.addView(bar);

        // Single clean spec + status badge row (zero redundancy)
        LinearLayout badgeRow = new LinearLayout(this);
        badgeRow.setOrientation(LinearLayout.HORIZONTAL);
        badgeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brLp.topMargin = dp(6);

        specRateBadge = makeSpecBadge("PCM / FLAC", GOLD_PRIMARY, Color.parseColor("#231E15"));
        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        b1Lp.rightMargin = dp(8);
        badgeRow.addView(specRateBadge, b1Lp);

        outputModeBadge = makeSpecBadge("○ 待机中", TEXT_MUTED, CARD_SURFACE);
        badgeRow.addView(outputModeBadge);

        headerWrap.addView(badgeRow, brLp);
        return headerWrap;
    }

    private LinearLayout buildHeroCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(0, dp(6), 0, dp(6));
        card.setBackground(null);

        // --- Mode A: Now Playing View ---
        nowPlayingContainer = new LinearLayout(this);
        nowPlayingContainer.setOrientation(LinearLayout.VERTICAL);
        nowPlayingContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        nowPlayingContainer.setVisibility(View.GONE);

        // Sharp full-width HD Album Cover Art (FIT_CENTER preserves original aspect ratio without cropping)
        coverArtView = new ImageView(this);
        coverArtView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        coverArtView.setBackgroundColor(BG_OBSIDIAN);
        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(coverSizePx, coverSizePx);
        artLp.topMargin = dp(4);
        nowPlayingContainer.addView(coverArtView, artLp);

        // Golden-ratio upper breathing space (1.618x) separating artwork from typography
        View upperSpacer = new View(this);
        upperSpacer.setMinimumHeight(dp(20));
        nowPlayingContainer.addView(upperSpacer, new LinearLayout.LayoutParams(1, 0, 1.618f));

        // Static multi-line Track Title (full display with clean line wrapping for classical works)
        trackTitleView = new TextView(this);
        trackTitleView.setTextColor(TEXT_WHITE);
        trackTitleView.setTextSize(16.5f);
        trackTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        trackTitleView.setGravity(Gravity.CENTER_HORIZONTAL);
        trackTitleView.setSingleLine(false);
        trackTitleView.setMaxLines(3);
        trackTitleView.setEllipsize(TextUtils.TruncateAt.END);
        trackTitleView.setLineSpacing(dp(2), 1.0f);
        trackTitleView.setPadding(dp(10), 0, dp(10), 0);
        nowPlayingContainer.addView(trackTitleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Static multi-line Artist · Album (tightly grouped with title)
        trackSubView = new TextView(this);
        trackSubView.setTextColor(TEXT_MUTED);
        trackSubView.setTextSize(12.5f);
        trackSubView.setGravity(Gravity.CENTER_HORIZONTAL);
        trackSubView.setSingleLine(false);
        trackSubView.setMaxLines(2);
        trackSubView.setEllipsize(TextUtils.TruncateAt.END);
        trackSubView.setLineSpacing(dp(2), 1.0f);
        trackSubView.setPadding(dp(12), dp(6), dp(12), 0);
        nowPlayingContainer.addView(trackSubView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Golden-ratio lower breathing space (1.0x) connecting typography naturally to SeekBar
        View lowerSpacer = new View(this);
        lowerSpacer.setMinimumHeight(dp(14));
        nowPlayingContainer.addView(lowerSpacer, new LinearLayout.LayoutParams(1, 0, 1.0f));

        // Gold Draggable SeekBar (wider than cover art for balanced visual hierarchy)
        seekBar = new SeekBar(this);
        seekBar.setPadding(dp(8), 0, dp(8), 0);
        seekBar.setProgressTintList(ColorStateList.valueOf(GOLD_PRIMARY));
        seekBar.setThumbTintList(ColorStateList.valueOf(GOLD_BRIGHT));
        seekBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#2A2E3D")));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) {
                    seekCurrentText.setText(formatSec(progress));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                userDraggingSeek = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                userDraggingSeek = false;
                int targetSec = sb.getProgress();
                Intent i = new Intent(MainActivity.this, BridgeService.class);
                i.setAction(BridgeService.ACTION_SEEK);
                i.putExtra(BridgeService.EXTRA_SEEK_SECONDS, targetSec);
                startService(i);
            }
        });
        nowPlayingContainer.addView(seekBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Time Row (aligned with full-width SeekBar)
        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        timeRow.setPadding(dp(8), dp(2), dp(8), 0);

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

        nowPlayingContainer.addView(timeRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        card.addView(nowPlayingContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- Mode B: DAC Sample Rate Dashboard (Standby / Stopped) ---
        dacDashContainer = new LinearLayout(this);
        dacDashContainer.setOrientation(LinearLayout.VERTICAL);
        dacDashContainer.setGravity(Gravity.CENTER);

        LinearLayout rateRow = new LinearLayout(this);
        rateRow.setOrientation(LinearLayout.HORIZONTAL);
        rateRow.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);

        bigRateNumber = new TextView(this);
        bigRateNumber.setText("IDLE");
        bigRateNumber.setTextColor(GOLD_BRIGHT);
        bigRateNumber.setTextSize(46f);
        bigRateNumber.setTypeface(Typeface.create("sans-serif-thin", Typeface.BOLD));
        rateRow.addView(bigRateNumber);

        bigRateUnit = new TextView(this);
        bigRateUnit.setText("");
        bigRateUnit.setTextColor(GOLD_PRIMARY);
        bigRateUnit.setTextSize(16f);
        bigRateUnit.setTypeface(Typeface.DEFAULT_BOLD);
        bigRateUnit.setPadding(dp(6), 0, 0, dp(7));
        rateRow.addView(bigRateUnit);

        dacDashContainer.addView(rateRow);

        extHintText = new TextView(this);
        extHintText.setText("正在连接 Roon Server...");
        extHintText.setTextColor(TEXT_MUTED);
        extHintText.setTextSize(12f);
        extHintText.setGravity(Gravity.CENTER);
        extHintText.setPadding(dp(12), dp(14), dp(12), 0);
        dacDashContainer.addView(extHintText);

        // Only shown when service is manually stopped so user can easily restart
        startInlineBtn = new Button(this);
        startInlineBtn.setText("启动 Roon Bridge");
        startInlineBtn.setAllCaps(false);
        startInlineBtn.setTextSize(14f);
        startInlineBtn.setTypeface(Typeface.DEFAULT_BOLD);
        startInlineBtn.setTextColor(Color.parseColor("#11100C"));
        GradientDrawable startBg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT, new int[]{GOLD_BRIGHT, GOLD_PRIMARY});
        startBg.setCornerRadius(dp(22));
        startInlineBtn.setBackground(startBg);
        startInlineBtn.setPadding(dp(24), dp(10), dp(24), dp(10));
        startInlineBtn.setOnClickListener(v -> startBridgeService());
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        startLp.topMargin = dp(20);
        startInlineBtn.setVisibility(View.GONE);
        dacDashContainer.addView(startInlineBtn, startLp);

        card.addView(dacDashContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return card;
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

    private LinearLayout buildTransportBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(dp(16), dp(4), dp(16), dp(4));

        ImageView prevBtn = makeVectorTransportButton(R.drawable.ic_prev, dp(11), false);
        prevBtn.setOnClickListener(v -> sendTransportAction(BridgeService.ACTION_PREV));

        playPauseBtn = makeVectorTransportButton(R.drawable.ic_play, dp(12), true);
        playPauseBtn.setOnClickListener(v -> sendTransportAction(BridgeService.ACTION_PLAY_PAUSE));

        ImageView nextBtn = makeVectorTransportButton(R.drawable.ic_next, dp(11), false);
        nextBtn.setOnClickListener(v -> sendTransportAction(BridgeService.ACTION_NEXT));

        LinearLayout.LayoutParams sideLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(dp(66), dp(66));
        midLp.leftMargin = dp(30);
        midLp.rightMargin = dp(30);

        bar.addView(prevBtn, sideLp);
        bar.addView(playPauseBtn, midLp);
        bar.addView(nextBtn, sideLp);
        return bar;
    }

    private ImageView makeVectorTransportButton(int drawableRes, int padPx, boolean isCenter) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(drawableRes);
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

    private void sendTransportAction(String action) {
        if (!BridgeService.isBridgeRunning()) return;
        Intent i = new Intent(this, BridgeService.class);
        i.setAction(action);
        startService(i);
    }

    private void showSettingsDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setBackgroundColor(Color.parseColor("#141720"));
        form.setPadding(dp(20), dp(16), dp(20), dp(12));

        form.addView(makeDialogLabel("设备名称（Roon 音频区域显示）"));
        EditText nameEt = makeDialogInput(prefs.getString("player_name", "Walkman WM1AM3"), "Walkman WM1AM3");
        form.addView(nameEt);

        form.addView(makeDialogLabel("Roon Server IP（留空则自动局域网发现）"));
        EditText ipEt = makeDialogInput(prefs.getString("server_ip", ""), "例如 192.168.123.54");
        ipEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        form.addView(ipEt);

        CheckBox fixedCb = new CheckBox(this);
        fixedCb.setText("固定满电平输出（Bit-Perfect，机身调音）");
        fixedCb.setTextColor(TEXT_WHITE);
        fixedCb.setTextSize(12.5f);
        fixedCb.setChecked(prefs.getBoolean("fixed_vol", true));
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cbLp.topMargin = dp(6);
        form.addView(fixedCb, cbLp);

        CheckBox autoStartCb = new CheckBox(this);
        autoStartCb.setText("打开 App 时自动启动服务");
        autoStartCb.setTextColor(TEXT_WHITE);
        autoStartCb.setTextSize(12.5f);
        autoStartCb.setChecked(prefs.getBoolean("auto_start", true));
        LinearLayout.LayoutParams asLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        asLp.topMargin = dp(4);
        form.addView(autoStartCb, asLp);

        CheckBox roonCb = new CheckBox(this);
        roonCb.setText("启用 Roon Bridge（SlimProto + 封面）");
        roonCb.setTextColor(TEXT_WHITE);
        roonCb.setTextSize(12.5f);
        roonCb.setChecked(prefs.getBoolean("enable_roon", true));
        form.addView(roonCb);

        CheckBox dlnaCb = new CheckBox(this);
        dlnaCb.setText("启用标准 DLNA 接收（网易云/Foobar 等）");
        dlnaCb.setTextColor(TEXT_WHITE);
        dlnaCb.setTextSize(12.5f);
        dlnaCb.setChecked(prefs.getBoolean("enable_dlna", true));
        LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlLp.bottomMargin = dp(12);
        form.addView(dlnaCb, dlLp);

        // Action buttons inside settings: View Logs + Start/Stop Bridge
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);

        Button logBtn = new Button(this);
        logBtn.setText("查看运行日志");
        logBtn.setAllCaps(false);
        logBtn.setTextSize(12.5f);
        logBtn.setTextColor(TEXT_WHITE);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(Color.parseColor("#1E2230"));
        logBg.setCornerRadius(dp(8));
        logBtn.setBackground(logBg);

        Button serviceBtn = new Button(this);
        boolean runningNow = BridgeService.isBridgeRunning();
        serviceBtn.setText(runningNow ? "停止 Bridge 服务" : "启动 Bridge 服务");
        serviceBtn.setAllCaps(false);
        serviceBtn.setTextSize(12.5f);
        serviceBtn.setTextColor(runningNow ? DANGER_RED : GOLD_BRIGHT);
        GradientDrawable srvBg = new GradientDrawable();
        srvBg.setColor(runningNow ? Color.parseColor("#2A1519") : Color.parseColor("#231E15"));
        srvBg.setCornerRadius(dp(8));
        srvBg.setStroke(dp(1), runningNow ? DANGER_RED : GOLD_PRIMARY);
        serviceBtn.setBackground(srvBg);

        LinearLayout.LayoutParams actLp1 = new LinearLayout.LayoutParams(0, dp(38), 1f);
        actLp1.rightMargin = dp(8);
        actionRow.addView(logBtn, actLp1);
        actionRow.addView(serviceBtn, new LinearLayout.LayoutParams(0, dp(38), 1f));
        form.addView(actionRow);

        AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("设置")
                .setView(form)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, which) -> {
                    String name = nameEt.getText().toString().trim();
                    if (name.isEmpty()) name = "Walkman WM1AM3";
                    String ip = ipEt.getText().toString().trim();
                    boolean fixed = fixedCb.isChecked();
                    boolean autoStart = autoStartCb.isChecked();
                    boolean enableRoon = roonCb.isChecked();
                    boolean enableDlna = dlnaCb.isChecked();

                    prefs.edit()
                            .putString("player_name", name)
                            .putString("server_ip", ip)
                            .putBoolean("fixed_vol", fixed)
                            .putBoolean("auto_start", autoStart)
                            .putBoolean("enable_roon", enableRoon)
                            .putBoolean("enable_dlna", enableDlna)
                            .apply();

                    if (BridgeService.isBridgeRunning()) {
                        startBridgeService();
                    }
                })
                .create();

        logBtn.setOnClickListener(v -> {
            dialog.dismiss();
            showLogsDialog();
        });

        serviceBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (BridgeService.isBridgeRunning()) {
                Intent i = new Intent(this, BridgeService.class);
                i.setAction(BridgeService.ACTION_STOP);
                startService(i);
            } else {
                startBridgeService();
            }
        });

        dialog.show();
    }

    private void showLogsDialog() {
        StringBuilder sb = new StringBuilder();
        for (String line : latestLogs) {
            sb.append(line).append("\n");
        }
        if (sb.length() == 0) {
            sb.append("暂无运行日志");
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B0D12"));
        scroll.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView tv = new TextView(this);
        tv.setText(sb.toString());
        tv.setTextColor(Color.parseColor("#9DA5B8"));
        tv.setTextSize(10.5f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        scroll.addView(tv);
        scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("运行日志")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show();
    }

    private TextView makeDialogLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(GOLD_PRIMARY);
        tv.setTextSize(11.5f);
        tv.setPadding(0, dp(6), 0, dp(4));
        return tv;
    }

    private EditText makeDialogInput(String value, String hint) {
        EditText et = new EditText(this);
        et.setText(value);
        et.setHint(hint);
        et.setHintTextColor(TEXT_SUBTLE);
        et.setTextColor(TEXT_WHITE);
        et.setTextSize(14f);
        et.setSingleLine(true);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#0D0F14"));
        bg.setCornerRadius(dp(8));
        bg.setStroke(dp(1), CARD_BORDER);
        et.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        et.setLayoutParams(lp);
        return et;
    }

    private void startBridgeService() {
        String name = prefs.getString("player_name", "Walkman WM1AM3");
        String ip = prefs.getString("server_ip", "");
        boolean fixed = prefs.getBoolean("fixed_vol", true);
        boolean enableRoon = prefs.getBoolean("enable_roon", true);
        boolean enableDlna = prefs.getBoolean("enable_dlna", true);

        Intent i = new Intent(this, BridgeService.class);
        i.setAction(BridgeService.ACTION_START);
        i.putExtra(BridgeService.EXTRA_NAME, name);
        i.putExtra(BridgeService.EXTRA_SERVER_IP, ip);
        i.putExtra(BridgeService.EXTRA_FIXED_VOL, fixed);
        i.putExtra(BridgeService.EXTRA_ENABLE_ROON, enableRoon);
        i.putExtra(BridgeService.EXTRA_ENABLE_DLNA, enableDlna);
        startForegroundService(i);
    }

    @Override
    protected void onResume() {
        super.onResume();
        BridgeService.setUiListener(this);
        uiHandler.post(timerTick);
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(timerTick);
        BridgeService.setUiListener(null);
        super.onPause();
    }

    @Override
    public void onStateUpdate(BridgeService.AudioState st) {
        runOnUiThread(() -> {
            lastPlayingState = st.playing;

            if (transportBar != null) {
                transportBar.setAlpha(st.connected ? 1.0f : 0.35f);
            }
            if (playPauseBtn != null) {
                playPauseBtn.setImageResource(st.playing ? R.drawable.ic_pause : R.drawable.ic_play);
            }

            // Single clean header badges (no duplicate status row)
            if (st.playing && st.sampleRate > 0) {
                if (st.isDsd) {
                    String dsdLabel = (st.sampleRate >= 11289600) ? "DSD256"
                            : (st.sampleRate >= 5644800) ? "DSD128" : "DSD64";
                    specRateBadge.setText(dsdLabel + " · 1-BIT");
                    styleBadge(outputModeBadge, "● DFF 解码", GOLD_BRIGHT, Color.parseColor("#231E15"));
                } else {
                    String numStr = (st.sampleRate % 1000 == 0)
                            ? String.valueOf(st.sampleRate / 1000)
                            : String.format(Locale.US, "%.1f", st.sampleRate / 1000.0);
                    specRateBadge.setText(numStr + " kHz · " + st.bitDepth + "-BIT");
                    String srcTag = "DLNA".equals(st.activeSource) ? "DLNA" : "ROON";
                    if (st.offloaded) {
                        styleBadge(outputModeBadge, "● " + srcTag + " · Bit-Perfect 源码直通", EMERALD_LIGHT, EMERALD_BG);
                    } else {
                        styleBadge(outputModeBadge, "○ " + srcTag + " · 系统混音", TEXT_MUTED, CARD_SURFACE);
                    }
                }
            } else if (st.connected) {
                specRateBadge.setText("UP TO 384 kHz");
                styleBadge(outputModeBadge, "● 已连接 Roon", EMERALD_LIGHT, EMERALD_BG);
            } else if (st.running) {
                specRateBadge.setText("PCM / FLAC");
                styleBadge(outputModeBadge, "○ " + st.statusText, GOLD_PRIMARY, Color.parseColor("#231E15"));
            } else {
                specRateBadge.setText("PCM / FLAC");
                styleBadge(outputModeBadge, "○ 待机中", TEXT_MUTED, CARD_SURFACE);
            }

            RoonExtensionClient.NowPlaying np = st.nowPlaying;
            boolean showNowPlaying = (np != null && np.authorized && np.title != null && !np.title.isEmpty());

            if (showNowPlaying) {
                nowPlayingContainer.setVisibility(View.VISIBLE);
                dacDashContainer.setVisibility(View.GONE);

                if (!np.title.equals(trackTitleView.getText().toString())) {
                    trackTitleView.setText(np.title);
                }
                String sub = np.artist;
                if (np.album != null && !np.album.isEmpty()) {
                    sub = sub.isEmpty() ? np.album : (sub + "  ·  " + np.album);
                }
                if (!sub.equals(trackSubView.getText().toString())) {
                    trackSubView.setText(sub);
                }

                if (np.coverBitmap != null) {
                    coverArtView.setImageBitmap(np.coverBitmap);
                } else {
                    coverArtView.setImageDrawable(null);
                }

                hasRoonTrackDuration = (np.lengthSec > 0);
                seekBar.setEnabled(hasRoonTrackDuration);
                if (hasRoonTrackDuration) {
                    seekBar.setMax(np.lengthSec);
                    seekTotalText.setText(formatSec(np.lengthSec));
                    if (!userDraggingSeek) {
                        seekBar.setProgress(Math.min(np.seekSec, np.lengthSec));
                        seekCurrentText.setText(formatSec(np.seekSec));
                    }
                }
            } else {
                nowPlayingContainer.setVisibility(View.GONE);
                dacDashContainer.setVisibility(View.VISIBLE);
                hasRoonTrackDuration = false;
                startInlineBtn.setVisibility(st.running ? View.GONE : View.VISIBLE);

                if (st.playing && st.sampleRate > 0) {
                    if (st.isDsd) {
                        bigRateNumber.setText(st.sampleRate >= 5644800 ? "DSD128" : "DSD64");
                        bigRateUnit.setText("MHz");
                    } else {
                        String numStr = (st.sampleRate % 1000 == 0)
                                ? String.valueOf(st.sampleRate / 1000)
                                : String.format(Locale.US, "%.1f", st.sampleRate / 1000.0);
                        bigRateNumber.setText(numStr);
                        bigRateUnit.setText("kHz");
                    }
                } else if (st.connected) {
                    bigRateNumber.setText("READY");
                    bigRateUnit.setText("");
                } else {
                    bigRateNumber.setText("IDLE");
                    bigRateUnit.setText("");
                }

                if (st.running && np != null && !np.authorized) {
                    extHintText.setText(np.extStatus + "\n（启用后自动显示高清封面与进度条）");
                } else if (st.connected) {
                    extHintText.setText("已连接 Roon · 选曲播放后将显示高清专辑封面");
                } else {
                    extHintText.setText("服务已停止，点击下方重新启动");
                }
            }

            latestLogs = st.logs;
        });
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

    private String formatSec(int totalSec) {
        if (totalSec < 0) totalSec = 0;
        int min = totalSec / 60;
        int sec = totalSec % 60;
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
