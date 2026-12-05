package com.x176.engine;

import android.Manifest;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int REQ_AUDIO = 11;
    private static final int REQ_NOTIF = 12;
    private static final int REQ_PROJ = 13;

    /** 通知「需要你点一下」的入口：用户点击后由本 Activity 重新取 token。 */
    static final String ACTION_RESUME = "com.x176.engine.action.RESUME";
    private static final int REQ_IMPORT = 7001;
    private static final int REQ_CONFIG = 7002;

    /** 0 = 即时编译（TCC）；1 = 预编译 .so */
    private int importProfile = 0;

    /** 与 HTML 基线一致的缓动：cubic-bezier(.22,1,.36,1) / (.45,0,.25,1)。 */
    private static final Interpolator EASE = new PathInterpolator(.22f, 1f, .36f, 1f);
    private static final Interpolator EASE_SOFT = new PathInterpolator(.45f, 0f, .25f, 1f);

    private View hero;
    private HeroGlow heroGlow;
    private MeterScale scaleIn = new MeterScale();
    private MeterScale scaleOut = new MeterScale();
    /** 两通道共用的电平上限，NaN = 尚未确定。 */
    private float axisTop = Float.NaN;
    private boolean lastOnState;
    private AxisView axisIn, axisOut;
    private HoldRingView holdRing;
    private double emaIn = Double.NaN, emaOut = Double.NaN;
    private long lastEmaMs;
    private boolean zen;
    private ChainView chain;
    private TextView tvFps;
    private final FpsMeter fpsMeter = new FpsMeter();
    private boolean fpsOn;
    private long bootAt;
    private long sessionStartAt;
    private long lastBootMs = -1;
    private int presetSwitches, bootCount;
    private View peakIn, peakOut;
    private float peakInDb, peakOutDb;
    private long peakInAt, peakOutAt;
    private View heroDot;
    private TextView nodeEngine;
    private TextView heroStatus;
    private TextView heroSub;
    private TextView heroPill;
    private TextView tvLive;
    private TextView tvStats;
    private EqView eq;
    private IgniteOverlay ignite;
    private View btnToggle;
    private ImageView btnToggleIco;
    private TextView btnToggleLabel;
    private View rowScript;
    private ImageView scriptIco;
    private TextView scriptName;
    private ProgressBar pbIn;
    private ProgressBar pbOut;
    private TextView tvInDb;
    private TextView tvOutDb;
    private View cardTune;
    private SeekBar gainBar;
    private SeekBar delayBar;
    private SeekBar mixBar;
    private TextView gainLabel;
    private TextView delayLabel;
    private TextView mixLabel;
    private Switch muteBox;

    private SharedPreferences prefs;
    private String appVersion = "?";
    private String lastSelfTest = "";
    private String idleStats = "";
    /** 自检 / 导入结果：空闲时盖在环境信息上，直到下一次操作。 */
    private String stickyStats = "";

    private int themeAtCreate;
    private boolean visualOn;
    private boolean igniting;
    /** 正在等系统弹窗（权限 / 投屏 / 文件选择），此时不能把界面回落到待机。 */
    private boolean awaiting;
    private long startAt;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            render();
            ui.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        App.mark("0:create");
        Themes.apply(this);
        super.onCreate(savedInstanceState);
        App.mark("1:layout");
        setContentView(R.layout.activity_main);
        App.mark("1:layout-ok");
        themeAtCreate = Themes.current(this);
        if (Themes.isPaper(this)) {
            android.content.res.Resources res = getResources();
            android.widget.TextView title = findViewById(R.id.tv_title);
            if (title != null) {
                title.setTypeface(Themes.display(this));
                title.setLetterSpacing(-0.01f);
            }
            android.widget.TextView sub = findViewById(R.id.tv_sub_title);
            if (sub != null) {
                sub.setTypeface(Themes.mono(this));
                sub.setLetterSpacing(0.02f);
                sub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 9.5f);
            }
            android.graphics.Typeface cjkDisplay = Themes.cjkDisplay(this);
            android.widget.TextView heroStatus = findViewById(R.id.tv_hero_status);
            if (heroStatus != null) heroStatus.setTypeface(cjkDisplay);
            android.widget.TextView ctaLabel = findViewById(R.id.btn_toggle_label);
            if (ctaLabel != null) ctaLabel.setTypeface(cjkDisplay);
            android.graphics.Typeface mono = Themes.mono(this);
            int[] monoIds = {R.id.tv_fps, R.id.tv_hero_pill, R.id.tv_in_db,
                    R.id.tv_out_db, R.id.tv_gain, R.id.tv_delay, R.id.tv_mix};
            for (int id : monoIds) {
                android.widget.TextView tv = findViewById(id);
                if (tv != null) {
                    tv.setTypeface(mono);
                    Themes.tabular(tv);
                }
            }
        }
        Themes.fitColumn(this, R.id.content);
        Themes.fadeInIfNeeded(this);
        App.mark("2:views");

        try {
            appVersion = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }

        hero = findViewById(R.id.hero);
        setupHeroGlow();
        heroDot = findViewById(R.id.hero_dot);
        nodeEngine = findViewById(R.id.node_engine);
        heroStatus = findViewById(R.id.tv_hero_status);
        heroSub = findViewById(R.id.tv_hero_sub);
        heroPill = findViewById(R.id.tv_hero_pill);
        tvLive = findViewById(R.id.tv_live);
        tvStats = findViewById(R.id.tv_stats);
        Themes.tabular(tvStats);
        eq = findViewById(R.id.eq);
        ignite = findViewById(R.id.ignite);
        btnToggle = findViewById(R.id.btn_toggle);
        btnToggleIco = findViewById(R.id.btn_toggle_ico);
        btnToggleLabel = findViewById(R.id.btn_toggle_label);
        rowScript = findViewById(R.id.row_script);
        scriptIco = findViewById(R.id.script_ico);
        scriptName = findViewById(R.id.tv_script_name);
        pbIn = findViewById(R.id.pb_in);
        pbOut = findViewById(R.id.pb_out);
        tvInDb = findViewById(R.id.tv_in_db);
        tvOutDb = findViewById(R.id.tv_out_db);
        cardTune = findViewById(R.id.card_tune);
        gainBar = findViewById(R.id.sb_gain);
        gainLabel = findViewById(R.id.tv_gain);
        delayBar = findViewById(R.id.sb_delay);
        delayLabel = findViewById(R.id.tv_delay);
        mixBar = findViewById(R.id.sb_mix);
        mixLabel = findViewById(R.id.tv_mix);
        muteBox = findViewById(R.id.cb_mute);

        heroPill.setText(versionTag());
        idleStats = buildEnvReport();

        prefs = getSharedPreferences("x176", MODE_PRIVATE);
        findViewById(R.id.btn_export).setOnClickListener(v -> exportReport());
        View cfg = findViewById(R.id.btn_config);
        if (cfg != null) {
            cfg.setOnClickListener(v -> exportConfig());
            cfg.setOnLongClickListener(v -> { importConfig(); return true; });
        }

        ftDb = prefs.getFloat("gain_ft", 0f);
        applyGain();

        // 统一按压反馈：按下收 3%，抬起带过冲回弹（主按钮另有 punch，这里不重复挂）
        View[] taps = {findViewById(R.id.btn_settings), findViewById(R.id.btn_import),
                findViewById(R.id.btn_selftest), findViewById(R.id.btn_save),
                findViewById(R.id.btn_copy), muteBox};
        for (View t : taps) Motion.pressable(t);

        // 卡片入场：22ms 错峰（token: x_dur_stagger）
        Motion.staggerIn((android.view.ViewGroup) findViewById(R.id.content));

        findViewById(R.id.btn_settings).setOnClickListener(v -> {
            startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            // 主页左移 12dp + 淡化，设置页从右侧 24dp 滑入（220ms）
            if (Motion.reduceMotion(this)) {
                overridePendingTransition(0, 0);
            } else {
                overridePendingTransition(R.anim.x_slide_in_right, R.anim.x_push_left);
            }
        });

        gainBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                updateGainLabel();
                applyGain();
                if (fromUser) markCustom();
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                Motion.tick(sb);
            }
        });

        delayBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                // HTML 基线里延迟是按 10 ms 步进的
                int v = Math.round(p / 10f) * 10;
                if (v != sb.getProgress()) {
                    sb.setProgress(v);
                    return;
                }
                updateDelayLabel();
                CaptureService.delayMs = v;
                if (fromUser) markCustom();
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                Motion.tick(sb);
            }
        });

        mixBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                updateMixLabel();
                CaptureService.mix = p;
                if (fromUser) markCustom();
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                Motion.tick(sb);
            }
        });

        muteBox.setOnCheckedChangeListener((v, c) -> {
            CaptureService.muteOriginal = c;
            Motion.tickStrong(v);
        });

        // 脚本卡：点击=展开摘要；换脚本走展开区的按钮（见 setupScriptCard）

        btnToggle.setOnClickListener(v -> {
            // 微调态下的抬起已被 onTouch 消费，不会走到这里
            Motion.tickStrong(v);
            if (CaptureService.active || visualOn) stopEngine();
            else beginStart();
        });

        setupGainFineTune();
        setupScriptCard();
        setupPresets();
        setupLevelGestures();
        registerDeviceCallback();
        axisIn = findViewById(R.id.axis_in);
        axisOut = findViewById(R.id.axis_out);
        // 禅模式入口改为长按 hero（原来的右上角悬浮按钮会挡住设置入口）
        if (hero != null) {
            hero.setOnLongClickListener(v -> {
                if (zen) exitZen(); else enterZen();
                return true;
            });
        }
        View zs = findViewById(R.id.zen_scrim);
        if (zs != null) zs.setOnClickListener(v -> exitZen());
        findViewById(R.id.btn_err_retry).setOnClickListener(v -> {
            hideErrorCard();
            beginStart();
        });
        findViewById(R.id.btn_err_copy).setOnClickListener(v -> copyDiag());
        App.mark("3:actions");
        crashNotice();
        holdRing = findViewById(R.id.hold_ring);
        if (holdRing != null) holdRing.setOnFull(this::onHoldFull);
        fitHoldRing();
        chain = findViewById(R.id.chain);
        tvFps = findViewById(R.id.tv_fps);
        setupTabs();
        setupHeaderGlass();
        setupBottomInset();

        setupDiagCard();
        handleShortcut(getIntent());
        handleResume(getIntent());
        runOnboarding();
        refreshScriptEmpty();
        // 唯一的调试通道 wiring：release 里 DevConfig.ON=false，DevBridge 是空实现
        DevBridge.start(this);

        View selfTest = findViewById(R.id.btn_selftest);
        selfTest.setOnClickListener(v -> {
            if (CaptureService.active) {
                Motion.tickReject(selfTest);
                toast("请先停用再自检（自检会重置引擎状态）");
                return;
            }
            selfTest.setEnabled(false);
            tvStats.setText("自检运行中…");
            new Thread(() -> {
                String r;
                try {
                    r = SelfTest.run(MainActivity.this);
                } catch (Throwable t) {
                    r = "自检异常：" + t;
                }
                final String report = r;
                runOnUiThread(() -> {
                    lastSelfTest = report;
                    stickyStats = report;
                    tvStats.setText(report);
                    selfTest.setEnabled(true);
                    String low = report.toLowerCase(java.util.Locale.US);
                    if (low.contains("fail") || report.contains("失败")) {
                        showErrorCard(getString(R.string.err_selftest_fail));
                    } else {
                        hideErrorCard();
                    }
                });
            }, "x176-selftest").start();
        });

        findViewById(R.id.btn_save).setOnClickListener(v -> saveReport());
        findViewById(R.id.btn_copy).setOnClickListener(v -> copyReport());
        findViewById(R.id.btn_import).setOnClickListener(v -> pickFile());

        gainBar.setProgress(prefs.getInt("gain", 3));
        delayBar.setProgress(prefs.getInt("delay", 0));
        mixBar.setProgress(prefs.getInt("mix", 100));
        muteBox.setChecked(prefs.getBoolean("mute", true));
        CaptureService.muteOriginal = muteBox.isChecked();
        String savedName = prefs.getString("script_name", "");
        scriptName.setText(savedName.isEmpty()
                ? getString(scriptRes(prefs.getInt("script", 1))) : savedName);
        // 开机恢复挂载链（多脚本级联）：后台重编译，编好后由音频线程在块边界切入
        if (prefs.getInt("script", 1) == 2) {
            java.util.List<String> ml = mountList();
            if (!ml.isEmpty()) writeMount(ml);
        }
        updateGainLabel();
        updateDelayLabel();
        updateMixLabel();

        visualOn = CaptureService.active;
        startAt = SystemClock.uptimeMillis();
        applyLook();
        if (visualOn) {
            // 从设置页 / 重建回来：不重放点火，直接进入呼吸
            eq.settle();
        } else {
            eq.reset();
            revealChildren();
        }
        render();
        App.mark("5:done");
    }

    /** 冷启动入场：整页按 62 ms 错峰上浮（对应 HTML 的 .reveal rise）。 */
    private void revealChildren() {
        ViewGroup content = findViewById(R.id.content);
        if (content == null) return;
        for (int i = 0; i < content.getChildCount(); i++) {
            View v = content.getChildAt(i);
            v.setAlpha(0f);
            v.setTranslationY(Themes.dp(this, 10));
            v.animate().alpha(1f).translationY(0f)
                    .setStartDelay(i * 62L)
                    .setDuration(d(720))
                    .setInterpolator(EASE)
                    .start();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyFpsState();
        // 主题在设置页改过 → 主界面跟着换
        if (Themes.current(this) != themeAtCreate) {
            recreate();
            return;
        }
        if (navReady) {
            applyNavTheme();
            selectTab(tab, false);
            refreshFoot();
        }
        ui.post(poll);
    }

    @Override
    public void onBackPressed() {
        if (zen) { exitZen(); return; }
        super.onBackPressed();
    }

    protected void onPause() {
        if (zen) exitZen();
        ui.removeCallbacks(poll);
        fpsMeter.stop();
        if (prefs != null && gainBar != null && delayBar != null) {
            prefs.edit()
                    .putInt("gain", gainBar.getProgress())
                    .putInt("delay", delayBar.getProgress())
                    .putInt("mix", mixBar.getProgress())
                    .putBoolean("mute", muteBox.isChecked())
                    .apply();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ------------------------------------------------------------------ 外观

    private void applyLook() {
        if (visualOn) {
            hero.setBackgroundResource(Themes.drawable(this, R.attr.x_hero_on_bg));
            heroDot.setBackgroundResource(R.drawable.x_dot_on);
            nodeEngine.setBackgroundResource(Themes.drawable(this, R.attr.x_node_on_bg));
            nodeEngine.setTextColor(Themes.color(this, R.attr.x_accent_text));
            paintButton(true);
            setHeroStatus(runningStatus());
            tvLive.setText(R.string.state_run);
            muteBox.setEnabled(false);
        } else {
            hero.setBackgroundResource(Themes.drawable(this, R.attr.x_hero_bg));
            heroDot.setBackgroundResource(R.drawable.x_dot);
            nodeEngine.setBackgroundResource(Themes.drawable(this, R.attr.x_node_bg));
            nodeEngine.setTextColor(Themes.color(this, R.attr.x_text_3));
            paintButton(false);
            setHeroStatus(idleStatus());
            tvLive.setText(R.string.state_idle);
            muteBox.setEnabled(true);
        }
    }

    /** 主按钮的两套外观：待机=实心渐变+深色字，运行=沉底+亮字。 */
    private void paintButton(boolean on) {
        int c = Themes.color(this, on ? R.attr.x_cta_text_on : R.attr.x_cta_text_off);
        btnToggleLabel.setText(on ? R.string.btn_stop : R.string.btn_start);
        btnToggleLabel.setTextColor(c);
        btnToggleIco.setImageTintList(ColorStateList.valueOf(
                Themes.color(this, R.attr.x_cta_icon)));
        btnToggle.setBackgroundResource(Themes.drawable(this,
                on ? R.attr.x_cta_running_bg : R.attr.x_cta_bg));
    }

    private String versionTag() {
        int i = appVersion.lastIndexOf('-');
        String tag = i >= 0 && i + 1 < appVersion.length() ? appVersion.substring(i + 1) : appVersion;
        return tag.toUpperCase(Locale.US);
    }

    private String runningStatus() {
        int m = selectedMode();
        if (m == CaptureService.MODE_BYPASS) return getString(R.string.status_run_bypass);
        if (m == CaptureService.MODE_TONE) return getString(R.string.status_run_tone);
        return getString(R.string.status_run_full);
    }

    private String idleStatus() {
        String why = CaptureService.exitReason;
        if (why == null || why.trim().isEmpty()) return getString(R.string.engine_idle);
        String w = why.trim();
        // 结束原因本身可能已经以「已停止」开头，别叠成「已停止 · 已停止（直通）」
        while (w.startsWith("已停止")) w = w.substring(3).trim();
        while (w.startsWith("·") || w.startsWith("，") || w.startsWith(",")) w = w.substring(1).trim();
        if (w.length() > 2 && w.startsWith("（") && w.endsWith("）")) {
            w = w.substring(1, w.length() - 1).trim();
        }
        if (w.isEmpty()) return getString(R.string.engine_idle);
        return "已停止 · " + w;
    }

    /**
     * 点火卡状态：v4b 是「状态名 + 副行」两行，用 " · " 拆开。
     * "已启用 · 完整链路" -> 已启用 / 完整链路；没有副行时隐藏第二行。
     */
    private void setHeroStatus(String s) {
        if (heroStatus == null) return;
        String name = s == null ? "" : s.trim();
        String sub = "";
        int cut = name.indexOf('·');
        if (cut > 0) {
            sub = name.substring(cut + 1).trim();
            name = name.substring(0, cut).trim();
        }
        swapIn(heroStatus, name);
        if (heroSub == null) return;
        if (sub.isEmpty()) {
            heroSub.setVisibility(View.GONE);
        } else {
            heroSub.setVisibility(View.VISIBLE);
            swapIn(heroSub, sub);
        }
    }

    // ------------------------------------------------------------------ 点火 / 泄气

    /**
     * 三段式点火，时间轴对齐 design/x176-violet.html：
     *   0 ms   冲击波 / 弹簧 / 流光 / 火花 / 按钮压缩
     *   40 ms  次级卡片景深退避
     *   120 ms 均衡器碎裂上喷
     *   240 ms 状态文案 / 链路节点点亮
     *   520 ms 电平起
     *   780 ms 统计切 RUN
     *   860 ms 卡片回弹
     * 1000 ms 收束为稳态呼吸（EqView 自己完成）
     */
    private void igniteVisuals() {
        visualOn = true;
        igniting = true;
        startAt = SystemClock.uptimeMillis();

        hero.setBackgroundResource(Themes.drawable(this, R.attr.x_hero_on_bg));
        heroDot.setBackgroundResource(R.drawable.x_dot_on);
        paintButton(true);
        muteBox.setEnabled(false);

        ignite.play();
        spring(hero);
        punch(btnToggle);

        after(40, () -> bootCards(true));

        after(120, eq::ignite);

        after(240, () -> {
            nodeEngine.setBackgroundResource(Themes.drawable(this, R.attr.x_node_on_bg));
            nodeEngine.setTextColor(Themes.color(this, R.attr.x_accent_text));
            setHeroStatus(runningStatus());
        });

        after(520, () -> {
            boolean on = CaptureService.active;
        if (on && sessionStartAt == 0) sessionStartAt = System.currentTimeMillis();
            updateLevel(pbIn, tvInDb, on ? CaptureService.inDb : -120);
            updateLevel(pbOut, tvOutDb, on ? CaptureService.outDb : -120);
        });

        after(780, () -> {
            igniting = false;
            tvLive.setText(R.string.state_run);
            if (CaptureService.active) tvStats.setText(CaptureService.stats);
        });

        after(860, () -> bootCards(false));
    }

    /** 停用：按钮缓慢泄气，均衡器逆序坍缩，电平慢放。 */
    private void douseVisuals() {
        visualOn = false;
        igniting = false;
        awaiting = false;

        btnToggleLabel.setText(R.string.btn_start);
        eq.exhale();
        exhaleButton();

        after(60, () -> {
            hero.setBackgroundResource(Themes.drawable(this, R.attr.x_hero_bg));
            heroDot.setBackgroundResource(R.drawable.x_dot);
            nodeEngine.setBackgroundResource(Themes.drawable(this, R.attr.x_node_bg));
            nodeEngine.setTextColor(Themes.color(this, R.attr.x_text_3));
            paintButton(false);
            idleStats = buildEnvReport();
            tvLive.setText(R.string.state_idle);
            tvStats.setText(stickyStats.isEmpty() ? idleStats : stickyStats);
            muteBox.setEnabled(true);
        });

        after(140, () -> {
            updateLevel(pbIn, tvInDb, -120);
            updateLevel(pbOut, tvOutDb, -120);
            setHeroStatus(idleStatus());
        });
    }

    /** 面板「先压后弹」：.964 → 1.023 → .997 → 1 */
    private void spring(View v) {
        v.animate().cancel();
        AnimatorSet s = new AnimatorSet();
        s.playTogether(
                ObjectAnimator.ofFloat(v, View.SCALE_X, .964f, 1.023f, .997f, 1f),
                ObjectAnimator.ofFloat(v, View.SCALE_Y, .964f, 1.023f, .997f, 1f));
        s.setDuration(d(540));
        s.setInterpolator(EASE);
        s.start();
    }

    /** 主按钮：按下 .96 → 回弹 1.02 → 落回 1，全程 280ms SPRING。 */
    private void punch(View v) {
        v.animate().cancel();
        float press = Tokens.pressScale(this);
        float over = Tokens.overshootScale(this);
        AnimatorSet s = new AnimatorSet();
        s.playTogether(
                ObjectAnimator.ofFloat(v, View.SCALE_X, 1f, press, over, 1f),
                ObjectAnimator.ofFloat(v, View.SCALE_Y, 1f, press, over, 1f));
        s.setDuration(d(Tokens.releaseMs(this)));
        s.setInterpolator(Motion.SPRING);
        s.start();
    }

    /** 泄气：1 → .986 → 1，900 ms 慢速 */
    private void exhaleButton() {
        btnToggle.animate().cancel();
        AnimatorSet s = new AnimatorSet();
        s.playTogether(
                ObjectAnimator.ofFloat(btnToggle, View.SCALE_X, 1f, .986f, 1f),
                ObjectAnimator.ofFloat(btnToggle, View.SCALE_Y, 1f, .986f, 1f));
        s.setDuration(d(900));
        s.setInterpolator(EASE_SOFT);
        s.start();
    }

    /** 次级卡片景深退避：scale .982 / alpha .6，回弹带过冲。 */
    private void bootCards(boolean retreat) {
        View[] cards = {rowScript, cardTune};
        for (int i = 0; i < cards.length; i++) {
            View v = cards[i];
            v.animate().cancel();
            v.animate()
                    .scaleX(retreat ? .982f : 1f)
                    .scaleY(retreat ? .982f : 1f)
                    .alpha(retreat ? .6f : 1f)
                    .setStartDelay(i * 30L)
                    .setDuration(d(retreat ? 480 : 620))
                    .setInterpolator(retreat ? EASE_SOFT : new PathInterpolator(.34f, 1.56f, .64f, 1f))
                    .start();
        }
    }

    /** 文案换场：淡入 + 上移 5dp（HTML 的 swap-in）。 */
    private void swapIn(TextView tv, String text) {
        tv.animate().cancel();
        tv.setText(text);
        tv.setAlpha(0f);
        tv.setTranslationY(Themes.dp(this, 5));
        tv.animate().alpha(1f).translationY(0f)
                .setDuration(d(500)).setInterpolator(EASE).start();
    }

    private void after(long ms, Runnable r) {
        ui.postDelayed(r, ms);
    }

    // ------------------------------------------------------------------ 脚本面板

    /** 点击反馈：整卡轻压 + 图标弹一下，90 ms 后再开面板。 */
    private void tapScriptCard(Runnable then) {
        Motion.tick(rowScript);
        rowScript.animate().cancel();
        rowScript.animate().scaleX(.988f).scaleY(.988f).setDuration(d(90))
                .withEndAction(() -> rowScript.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(d(300))
                        .setInterpolator(new PathInterpolator(.34f, 1.56f, .64f, 1f))
                        .start())
                .start();

        scriptIco.animate().cancel();
        AnimatorSet pop = new AnimatorSet();
        pop.playTogether(
                ObjectAnimator.ofFloat(scriptIco, View.SCALE_X, 1f, .86f, 1.07f, 1f),
                ObjectAnimator.ofFloat(scriptIco, View.SCALE_Y, 1f, .86f, 1.07f, 1f));
        pop.setDuration(d(500));
        pop.setInterpolator(EASE);
        pop.start();

        ui.postDelayed(then, 90);
    }

    private void showScriptPicker() {
        final Dialog d = new Dialog(this, Themes.sheetStyle(this));
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        View sheet = getLayoutInflater().inflate(R.layout.x_sheet_scripts, null);
        d.setContentView(sheet);

        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(.58f);
            w.setGravity(Gravity.BOTTOM);
            // 宽屏（平板/横屏）上不铺满整屏，收成一张居中的底部卡片
            int sheetW = Math.min(getResources().getDisplayMetrics().widthPixels,
                    getResources().getDimensionPixelSize(R.dimen.x_sheet_max));
            w.setLayout(sheetW, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        d.setCanceledOnTouchOutside(true);

        final LinearLayout list = d.findViewById(R.id.sheet_list);
        final ScrollView scroll = d.findViewById(R.id.sheet_scroll);

        // 条目：内置引擎 + 全部已导入脚本（按修改时间倒序）
        final java.util.List<ScriptRow> rows = new java.util.ArrayList<>();
        rows.add(new ScriptRow(null, "", getString(R.string.script_1),
                getString(R.string.script_1_desc), true));

        java.io.File[] files = ScriptStore.dir(this).listFiles(f -> f.getName().endsWith(".eel"));
        if (files != null) {
            java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (java.io.File f : files) {
                String base = f.getName().substring(0, f.getName().length() - 4);
                rows.add(new ScriptRow(f, base, metaName(base, base),
                        metaDesc(base, defaultDesc(f)), false));
            }
        }

        final java.util.List<String> mounted = mountList();
        final java.util.List<View> items = new java.util.ArrayList<>();
        for (final ScriptRow r : rows) {
            final View item = getLayoutInflater().inflate(R.layout.x_sheet_script_item, list, false);
            ((TextView) item.findViewById(R.id.item_name)).setText(r.name);
            ((TextView) item.findViewById(R.id.item_desc)).setText(r.desc);
            boolean on = r.builtin ? mounted.isEmpty() : mounted.contains(r.base);
            item.setBackgroundResource(Themes.drawable(this,
                    on ? R.attr.x_sheet_item_on_bg : R.attr.x_sheet_item_bg));
            item.findViewById(R.id.item_tick).setBackgroundResource(
                    on ? R.drawable.x_tick_on : R.drawable.x_tick);
            list.addView(item);
            items.add(item);

            final android.view.GestureDetector gd = new android.view.GestureDetector(this,
                    new android.view.GestureDetector.SimpleOnGestureListener() {
                        @Override
                        public boolean onSingleTapConfirmed(android.view.MotionEvent e) {
                            Motion.tick(item);
                            pickScript(r, d);
                            return true;
                        }

                        @Override
                        public boolean onDoubleTap(android.view.MotionEvent e) {
                            if (r.builtin) {
                                toast("内置引擎不能改名");
                            } else {
                                showRename(r, d);
                            }
                            return true;
                        }

                        @Override
                        public void onLongPress(android.view.MotionEvent e) {
                            if (r.builtin) {
                                toast(getString(R.string.sheet_locked));
                            } else {
                                showScriptActions(r, d);
                            }
                        }
                    });
            item.setOnTouchListener((v, e) -> {
                gd.onTouchEvent(e);
                return true;
            });
        }

        if (scroll != null) {
            // 面板不能高过半屏，脚本多了在内部滚动
            int maxH = (int) (getResources().getDisplayMetrics().heightPixels * .45f);
            scroll.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.min(maxH, 220 + rows.size() * 72)));
        }

        View grip = d.findViewById(R.id.sheet_grip);
        View importRow = d.findViewById(R.id.sheet_import);
        Motion.pressable(grip, .99f);
        Motion.pressable(importRow, .976f);
        grip.setOnClickListener(v -> d.dismiss());
        importRow.setOnClickListener(v -> {
            d.dismiss();
            pickFile();
        });

        // 滑入：面板 84dp 起，条目 80/120/160/200/240 ms 错峰
        sheet.setTranslationY(Themes.dp(this, 84));
        View[] stagger = new View[items.size() + 2];
        for (int i = 0; i < items.size(); i++) stagger[i] = items.get(i);
        stagger[items.size()] = importRow;
        stagger[items.size() + 1] = d.findViewById(R.id.sheet_note);
        for (View sv : stagger) {
            if (sv == null) continue;
            sv.setAlpha(0f);
            sv.setTranslationY(Themes.dp(this, 14));
        }

        d.show();

        sheet.animate().translationY(0f)
                .setDuration(d(460)).setInterpolator(EASE).start();
        for (int i = 0; i < stagger.length; i++) {
            if (stagger[i] == null) continue;
            stagger[i].animate().alpha(1f).translationY(0f)
                    .setStartDelay(80 + i * 40L)
                    .setDuration(d(460))
                    .setInterpolator(EASE)
                    .start();
        }
    }

    // ---------------------------------------------------------------- 脚本条目

    /** 面板里的一行：内置引擎时 file == null。 */
    private static final class ScriptRow {
        final java.io.File file;
        final String base;
        final String name;
        final String desc;
        final boolean builtin;

        ScriptRow(java.io.File file, String base, String name, String desc, boolean builtin) {
            this.file = file;
            this.base = base;
            this.name = name;
            this.desc = desc;
            this.builtin = builtin;
        }
    }

    /** 当前挂载集合（顺序 = 级联顺序；prefs 里逗号分隔）。 */
    private java.util.List<String> mountList() {
        java.util.List<String> out = new java.util.ArrayList<>();
        String s = prefs.getString("mount", "");
        if (s.isEmpty()) {
            String legacy = prefs.getString("script_file", "");
            if (!legacy.isEmpty()) out.add(legacy);
            return out;
        }
        for (String t : s.split(",")) {
            String v = t.trim();
            if (!v.isEmpty()) out.add(v);
        }
        return out;
    }

    /** 写入挂载集合并立即重编译整条链（空 = 内置引擎）。 */
    private void writeMount(java.util.List<String> bases) {
        writeMount(bases, null);
    }

    /**
     * @param onDone 整条链编译结束后回主线程执行一次（用于把「已生效 / 失败原因」告诉用户）
     */
    private void writeMount(java.util.List<String> bases, Runnable onDone) {
        StringBuilder sb = new StringBuilder();
        java.util.List<java.io.File> files = new java.util.ArrayList<>();
        java.util.List<String> names = new java.util.ArrayList<>();
        String lastBase = "";
        for (String b : bases) {
            java.io.File f = new java.io.File(ScriptStore.dir(this), b + ".eel");
            if (!f.exists()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(b);
            files.add(f);
            names.add(metaName(b, b));
            lastBase = b;
        }
        int n = files.size();
        prefs.edit().putString("mount", sb.toString())
                .putInt("script", n == 0 ? 1 : 2)
                .putString("script_file", n == 0 ? "" : lastBase)
                .putString("script_name", n == 0 ? "" : names.get(n - 1))
                .apply();
        if (n == 0) {
            ScriptManager.useBuiltin();
            swapIn(scriptName, getString(R.string.script_1));
            if (onDone != null) ui.post(onDone);
        } else {
            // 乐观显示用户点的名字；编译结束后按「实际装上的链」校正，失败时退回并在界面上说明。
            ScriptManager.mountSet(this, files, names, () -> {
                syncScriptLabel(true);
                if (onDone != null) onDone.run();
            });
            swapIn(scriptName, names.size() > 1 ? "级联 × " + n : names.get(0));
        }
        refreshScriptDetail();
    }

    /**
     * 脚本卡名字以「实际生效的链」为准。
     *
     * <p>以前名字在 writeMount 里乐观改成用户点的那个，而真正换链失败（编译不过 / 请求被取代 /
     * 非完整链路模式）时没有任何回调校正 —— 卡片显示脚本二，实际还在跑脚本一，
     * 用户完全没法判断「切换到底有没有生效」。
     */
    private void syncScriptLabel(boolean report) {
        final int mounted = ScriptManager.mounted();
        final String label;
        if (mounted == 0) {
            label = getString(R.string.script_1);
        } else if (mounted > 1) {
            label = "级联 × " + mounted;
        } else {
            label = ScriptManager.activeName();
        }
        if (scriptName != null && !label.contentEquals(scriptName.getText())) {
            swapIn(scriptName, label);
        }
        final String err = ScriptManager.lastError();
        if (report && err != null && !err.isEmpty()) {
            toast(err.length() > 80 ? err.substring(0, 80) + "…" : err);
        }
        refreshScriptDetail();
    }

    /** 单击 = 切换为仅此脚本；双击 = 改名；长按 = 动作菜单。 */
    private void pickScript(final ScriptRow r, final Dialog d) {
        if (r.builtin) {
            prefs.edit().putString("mount", "").apply();
            ScriptManager.useBuiltin();
            prefs.edit().putInt("script", 1).remove("script_file").remove("script_name").apply();
            swapIn(scriptName, getString(R.string.script_1));
            refreshScriptDetail();
            ui.postDelayed(d::dismiss, 120);
            return;
        }
        writeMount(java.util.Collections.singletonList(r.base));
        toast("正在编译并切换：" + r.name);
        ui.postDelayed(d::dismiss, 160);
    }

    private void showScriptActions(final ScriptRow r, final Dialog sheet) {
        sheet.dismiss();
        final java.util.List<String> ml = mountList();
        final boolean in = ml.contains(r.base);
        int count = -1;
        try {
            count = EelParams.scan(r.file).size();
        } catch (Throwable ignored) {
        }
        String[] labels = {"可视化调参", "编辑 EEL2 源码", "名称与介绍", "重新编译（LLVM）",
                in ? "移出同时挂载" : "加入同时挂载（级联）", "删除脚本"};
        String[] subs = {count >= 0 ? "旋钮 / 滑条 · " + count + " 个参数" : "旋钮 / 滑条",
                "直接修改脚本逻辑", "写入名称与介绍，不改文件名",
                "清对象缓存后重编，约 5–10 秒 · 会重置 @init",
                "与其它脚本串联处理", "从脚本库移除，不可恢复"};
        int[] icons = {R.drawable.ic_tune, R.drawable.ic_code, R.drawable.ic_tag,
                R.drawable.ic_power, R.drawable.ic_link, R.drawable.ic_trash};
        ActionSheet.show(this, r.name, r.desc, labels, subs, icons, 0, 5, which -> {
            if (which == 0) {
                showParams(r);
            } else if (which == 1) {
                showEditor(r);
            } else if (which == 2) {
                showRename(r, null);
            } else if (which == 3) {
                recompileLlvm(r);
            } else if (which == 4) {
                java.util.List<String> next = new java.util.ArrayList<>(ml);
                if (in) next.remove(r.base);
                else next.add(r.base);
                writeMount(next);
                toast(in ? "已移出级联（当前 " + next.size() + " 个）"
                        : "已加入级联（当前 " + next.size() + " 个）");
            } else {
                confirmDelete(r);
            }
        });
    }

    /**
     * 把已跑 TCC 的脚本重新编译为 LLVM。
     *
     * <p>为什么需要清缓存：对象缓存的键是「LLVM 版本 + IR 哈希」，理论上直接重挂就能命中 LLVM；
     * 但一旦缓存里存在由失败路径留下的坏条目，加载会一直失败并静默回退 TCC。
     * 所以这里先清掉 .o 再重编，行为可预测。
     */
    private void recompileLlvm(final ScriptRow r) {
        new android.app.AlertDialog.Builder(this, Themes.dialogStyle(this))
                .setTitle("重新编译（LLVM）")
                .setMessage("会清空 LLVM 对象缓存并重新编译，大脚本约 5–10 秒。\n\n"
                        + "· 编译期间旧链继续出声，切换瞬间会短暂让路\n"
                        + "· 脚本的 @init 会重新执行（参数可能被重置）")
                .setPositiveButton("开始", (d, w) -> {
                    int n = ScriptManager.clearObjectCache();
                    java.util.List<String> ml = mountList();
                    if (!ml.contains(r.base)) {
                        ml = new java.util.ArrayList<>();
                        ml.add(r.base);
                    }
                    toast("已清理 " + n + " 个缓存，正在编译…");
                    writeMount(ml, () -> {
                        refreshScriptDetail();
                        String err = ScriptManager.lastError();
                        if (err != null && !err.isEmpty()) toast("编译失败：" + err);
                        else toast("已切换：" + ScriptManager.backendLabel());
                    });
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 双击改名：写 .meta，不动文件名，TCC 后名字也不会变。 */
    private void showRename(final ScriptRow r, final Dialog sheet) {
        if (sheet != null) sheet.dismiss();
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Themes.dp(this, 20);
        box.setPadding(pad, Themes.dp(this, 8), pad, 0);

        final EditText nameEd = new EditText(this);
        nameEd.setHint(R.string.ed_rename_name);
        nameEd.setText(r.name);
        nameEd.setSingleLine(true);
        box.addView(nameEd);

        final EditText descEd = new EditText(this);
        descEd.setHint(R.string.ed_rename_desc);
        descEd.setText(r.desc);
        descEd.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Themes.dp(this, 8);
        box.addView(descEd, lp);

        new android.app.AlertDialog.Builder(this, Themes.dialogStyle(this))
                .setTitle(R.string.ed_rename_title)
                .setView(box)
                .setPositiveButton(R.string.ed_ok, (dlg, w) -> {
                    String nm = nameEd.getText().toString().trim();
                    String ds = descEd.getText().toString().trim();
                    if (nm.isEmpty()) nm = r.base;
                    writeMeta(r.base, nm, ds);
                    if (r.base.equals(prefs.getString("script_file", ""))) {
                        prefs.edit().putString("script_name", nm).apply();
                        swapIn(scriptName, nm);
                    }
                    refreshScriptDetail();
                    toast("已保存名称与介绍");
                })
                .setNegativeButton(R.string.ed_cancel, null)
                .show();
    }

    private void confirmDelete(final ScriptRow r) {
        new android.app.AlertDialog.Builder(this, Themes.dialogStyle(this))
                .setMessage(getString(R.string.ed_delete_confirm, r.name))
                .setPositiveButton(R.string.ed_delete, (dlg, w) -> {
                    if (r.file != null && r.file.delete()) {
                        new java.io.File(ScriptStore.dir(this), r.base + ".c").delete();
                        new java.io.File(ScriptStore.dir(this), r.base + ".meta").delete();
                        java.util.List<String> ml = mountList();
                        if (ml.remove(r.base)) {
                            // 被删的脚本可能正挂在链上，整条链重编
                            writeMount(ml);
                        }
                        refreshScriptDetail();
                        refreshScriptEmpty();
                        toast("已删除");
                    } else {
                        toast("删除失败");
                    }
                })
                .setNegativeButton(R.string.ed_cancel, null)
                .show();
    }

    /** 可视化调参（#9/#10）：改完只把数字写回 .eel，再重编译；正挂载就整链重建。 */
    private void showParams(final ScriptRow r) {
        if (r.file == null) return;
        ParamSheet.show(this, r.file, r.name, () -> applyParams(r));
    }

    /**
     * P0-a：调参保存后如果这个脚本正在链上，立刻后台重编译重挂载。
     *
     * <p>重活（转译 + TCC）都在 mountSet 的工作线程里，这里只等回调；
     * 失败必须让用户看见原因，不能只把面板关掉装作成功。
     */
    private void applyParams(final ScriptRow r) {
        java.util.List<String> ml = mountList();
        if (!ml.contains(r.base)) {
            refreshScriptDetail();
            return;
        }
        writeMount(ml, () -> {
            refreshScriptDetail();
            String err = ScriptManager.lastError();
            if (err != null && !err.isEmpty()) toast("重编译失败：" + err);
        });
    }

    /** 长按进编辑器：改完写回 .eel，重新转译 .c，若是当前脚本就重新编译挂载。 */
    private void showEditor(final ScriptRow r) {
        final Dialog d = new Dialog(this, Themes.sheetStyle(this));
        View root = getLayoutInflater().inflate(R.layout.x_dialog_editor, null);
        d.setContentView(root);

        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            // 编辑器直接铺满：文本编辑需要最大可视面积，弹窗式（78% 高、居中）在长脚本上很憋屈
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            // 输入法弹出时压缩编辑区，而不是把整个窗口顶上去
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        // 标题行已从布局里去掉（正文优先，脚本名在列表页已有），状态缩到底部操作条左侧
        final TextView status = root.findViewById(R.id.ed_status);
        final CodeView ed = root.findViewById(R.id.ed_text);
        final View undoBtn = root.findViewById(R.id.ed_undo);
        final View redoBtn = root.findViewById(R.id.ed_redo);
        final TextView selinfo = root.findViewById(R.id.ed_selinfo);
        final View copyBtn = root.findViewById(R.id.ed_copy);
        final View cutBtn = root.findViewById(R.id.ed_cut);
        final View pasteBtn = root.findViewById(R.id.ed_paste);
        final View allBtn = root.findViewById(R.id.ed_all);
        final View delBtn = root.findViewById(R.id.ed_del);
        final View findBar = root.findViewById(R.id.ed_findbar);
        final EditText findIn = root.findViewById(R.id.ed_find_input);
        final EditText replIn = root.findViewById(R.id.ed_replace_input);
        final TextView findStat = root.findViewById(R.id.ed_find_stat);
        final TextView findCase = root.findViewById(R.id.ed_find_case);
        final boolean[] findCs = {false};   // 大小写敏感开关（Aa 按钮切换）
        final View hlBtn = root.findViewById(R.id.ed_hl);
        final boolean[] hl = {prefs.getBoolean("editor_highlight", true)};
        ed.setHighlight(hl[0]);
        hlBtn.setAlpha(hl[0] ? 1f : .45f);
        hlBtn.setOnClickListener(v -> {
            Haptics.tap(v);
            hl[0] = !hl[0];
            ed.setHighlight(hl[0]);
            v.setAlpha(hl[0] ? 1f : .45f);
            prefs.edit().putBoolean("editor_highlight", hl[0]).apply();
        });
        /** 脏状态基线：载入/保存成功后的 revision；-1 = 草稿恢复，永远视为脏。 */
        final long[] savedRev = {0};
        // 监听器必须先挂：setText 内部会发一次初始光标回调，挂晚了状态栏就是空的
        ed.setListener(new CodeView.Listener() {
            @Override
            public void onCursor(int line, int col, int lines, int chars) {
                status.setText("行 " + (line + 1) + "/" + lines + " · 列 " + (col + 1)
                        + (ed.revision() != savedRev[0] ? " · 未保存" : ""));
            }

            @Override
            public void onHistory(boolean canUndo, boolean canRedo) {
                undoBtn.setEnabled(canUndo);
                undoBtn.setAlpha(canUndo ? 1f : .35f);
                redoBtn.setEnabled(canRedo);
                redoBtn.setAlpha(canRedo ? 1f : .35f);
            }

            @Override
            public void onSelection(int chars, int lines) {
                selinfo.setText(chars > 0
                        ? "已选 " + chars + " 字符 · " + lines + " 行"
                        : getString(R.string.ed_sel_hint));
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE);
                boolean hasClip = cm != null && cm.hasPrimaryClip();
                pasteBtn.setEnabled(hasClip);
                pasteBtn.setAlpha(hasClip ? 1f : .35f);
                delBtn.setEnabled(chars > 0);
                delBtn.setAlpha(chars > 0 ? 1f : .35f);
            }

            @Override
            public void onSearch(int idx, int count) {
                if (idx < 0) findStat.setText("");
                else if (count == 0) findStat.setText("无命中");
                else findStat.setText(idx + "/" + count);
            }
        });
        ed.setText(new TextBuffer(readTextFile(r.file)));
        savedRev[0] = ed.revision();
        // 草稿保护：上次存草稿退出的内容还在 → 询问恢复还是丢弃
        final java.io.File draft = draftFile(r);
        if (draft.isFile() && draft.length() > 0) {
            new AlertDialog.Builder(this)
                    .setTitle("发现未保存草稿")
                    .setMessage("上次编辑「" + r.name + "」存过草稿未保存。恢复草稿？")
                    .setPositiveButton("恢复草稿", (a, b) -> {
                        ed.setText(new TextBuffer(readTextFile(draft)));
                        savedRev[0] = -1;   // 草稿必然与盘上文件不一致 → 脏
                    })
                    .setNegativeButton("丢弃草稿", (a, b) -> deleteDraft(r))
                    .show();
        }
        undoBtn.setOnClickListener(v -> {
            Haptics.tap(v);
            ed.undo();
        });
        redoBtn.setOnClickListener(v -> {
            Haptics.tap(v);
            ed.redo();
        });
        copyBtn.setOnClickListener(v -> {
            Haptics.tap(v);
            ed.copy();
        });
        cutBtn.setOnClickListener(v -> {
            Haptics.tap(v);
            ed.cut();
        });
        pasteBtn.setOnClickListener(v -> {
            Haptics.tap(v);
            ed.paste();
        });
        allBtn.setOnClickListener(v -> {
            Haptics.tap(v);
            ed.selectAll();
        });
        delBtn.setOnClickListener(v -> {
            Haptics.tap(v);
            ed.deleteSelection();
        });

        // ---- 搜索栏 ----
        // 开/关：关闭即清高亮；打开时按当前输入重搜（上次会话留下的词还在）
        root.findViewById(R.id.ed_find).setOnClickListener(v -> {
            Haptics.tap(v);
            if (findBar.getVisibility() == View.VISIBLE) closeFindBar(findBar, findIn, ed);
            else {
                findBar.setVisibility(View.VISIBLE);
                findIn.requestFocus();
                showImeFor(findIn);
                ed.setSearchQuery(findIn.getText().toString(), findCs[0]);
            }
        });
        root.findViewById(R.id.ed_find_close).setOnClickListener(v -> {
            Haptics.tap(v);
            closeFindBar(findBar, findIn, ed);
        });
        findIn.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                ed.setSearchQuery(s.toString(), findCs[0]);
            }
        });
        // 输入法「搜索」键 = 下一处（回车连跳是查找栏的标准手感）
        findIn.setOnEditorActionListener((v, actionId, ev) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                ed.findNext();
                return true;
            }
            return false;
        });
        findCase.setOnClickListener(v -> {
            Haptics.tap(v);
            findCs[0] = !findCs[0];
            // 开 = 强调色实心，关 = 半透明 —— 常驻控件的状态用颜色而不是新增控件表达
            v.setAlpha(findCs[0] ? 1f : .45f);
            ed.setSearchQuery(findIn.getText().toString(), findCs[0]);
        });
        root.findViewById(R.id.ed_find_prev).setOnClickListener(v -> {
            Haptics.tap(v);
            ed.findPrev();
        });
        root.findViewById(R.id.ed_find_next).setOnClickListener(v -> {
            Haptics.tap(v);
            ed.findNext();
        });
        root.findViewById(R.id.ed_replace).setOnClickListener(v -> {
            Haptics.tap(v);
            ed.replaceCurrent(replIn.getText().toString());
        });
        root.findViewById(R.id.ed_replace_all).setOnClickListener(v -> {
            Haptics.tap(v);
            int n = ed.replaceAll(replIn.getText().toString());
            if (n > 0) toast("已替换 " + n + " 处");
        });
        // 点状态栏 → 跳转到行（20 万字符没有跳转基本没法用）
        status.setOnClickListener(v -> promptJumpToLine(ed));

        // 退出确认：脏状态时「取消 / 返回键」不再直接关窗 —— 改脚本改一半被误触丢掉是最恶心的失败
        final Runnable exitAsk = () -> {
            if (ed.revision() == savedRev[0]) {
                d.dismiss();
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("改动未保存")
                    .setMessage("「" + r.name + "」有改动未保存并编译。")
                    .setPositiveButton("存草稿退出", (a, b) -> {
                        writeDraft(r, ed.getText());
                        d.dismiss();
                    })
                    .setNeutralButton("丢弃改动", (a, b) -> {
                        deleteDraft(r);
                        d.dismiss();
                    })
                    .setNegativeButton("继续编辑", null)
                    .show();
        };
        // 返回键拦截（OnKeyListener 先于 Dialog 的自动 dismiss），与取消按钮同一流程
        d.setOnKeyListener((dd, keyCode, ev) -> {
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK
                    && ev.getAction() == android.view.KeyEvent.ACTION_UP) {
                exitAsk.run();
                return true;
            }
            return false;
        });
        root.findViewById(R.id.ed_cancel).setOnClickListener(v -> {
            Haptics.tap(v);
            exitAsk.run();
        });
        root.findViewById(R.id.ed_save).setOnClickListener(v -> {
            final String text = ed.getText();
            if (ed.revision() == savedRev[0]) {
                toast("无改动");   // 门控：空保存不再触发无谓的写盘与重编译
                return;
            }
            try {
                ScriptStore.writeText(r.file, text);
            } catch (Throwable t) {
                status.setText("保存失败：" + t.getMessage());
                Haptics.reject(root.findViewById(R.id.ed_save));
                return;
            }
            deleteDraft(r);
            savedRev[0] = ed.revision();
            // 转译一律不在 UI 线程做：20 万字符的脚本在这里能卡住十几秒
            if (mountList().contains(r.base)) {
                writeMount(mountList(), () -> toast("已写回并重新编译：" + r.name));
            } else {
                new Thread(() -> {
                    try {
                        ScriptStore.rebuild(MainActivity.this, r.file, true);
                    } catch (Throwable ignored) {
                        // 未挂载的脚本编译失败不影响保存结果；挂载时会再报一次
                    }
                }, "x176-editor-rebuild").start();
                toast("已保存：" + r.name);
            }
            refreshScriptDetail();
            d.dismiss();
        });
        d.show();
    }

    /** 关闭搜索栏：清高亮与搜索态，收起输入法；输入词保留，下次打开接着用。 */
    private void closeFindBar(View findBar, EditText findIn, CodeView ed) {
        findBar.setVisibility(View.GONE);
        ed.setSearchQuery("", false);
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(findIn.getWindowToken(), 0);
    }

    private void showImeFor(View v) {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(v, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
    }

    /** 跳转到行：点编辑器状态栏触发。 */
    private void promptJumpToLine(final CodeView ed) {
        final int total = ed.buffer().lineCount();
        final EditText in = new EditText(this);
        in.setHint("1 - " + total);
        in.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        in.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("跳转到行")
                .setView(in)
                .setPositiveButton("跳转", (dd, w) -> {
                    try {
                        int n = Integer.parseInt(in.getText().toString().trim());
                        ed.jumpToLine(Math.max(0, Math.min(total - 1, n - 1)));
                    } catch (Throwable ignored) {
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 编辑器草稿：filesDir/editor-drafts/<脚本文件名>.draft，保存成功或丢弃改动时清除。 */
    private java.io.File draftFile(ScriptRow r) {
        return new java.io.File(new java.io.File(getFilesDir(), "editor-drafts"), r.file.getName() + ".draft");
    }

    private void writeDraft(ScriptRow r, String text) {
        try {
            java.io.File dir = new java.io.File(getFilesDir(), "editor-drafts");
            if (!dir.isDirectory()) dir.mkdirs();
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(draftFile(r))) {
                out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            toast("草稿已存");
        } catch (Throwable t) {
            toast("草稿保存失败：" + t.getMessage());
        }
    }

    private void deleteDraft(ScriptRow r) {
        java.io.File f = draftFile(r);
        if (f.isFile()) f.delete();
    }

    private static String readTextFile(java.io.File f) {
        try {
            byte[] b = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int off = 0;
                while (off < b.length) {
                    int n = in.read(b, off, b.length - off);
                    if (n <= 0) break;
                    off += n;
                }
                return new String(b, 0, off, java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            return "";
        }
    }

    private String summary(java.io.File f) {
        String src = readTextFile(f);
        int lines = src.isEmpty() ? 0 : src.split("\n", -1).length;
        return "· " + lines + " 行 · " + Math.max(1, (f.length() + 1023) / 1024) + " KB";
    }

    /** 脚本元数据：scripts/&lt;base&gt;.meta 两行（名称 / 介绍）。 */
    private String metaName(String base, String fallback) {
        String[] m = readMeta(base);
        return m != null && !m[0].isEmpty() ? m[0] : fallback;
    }

    private String metaDesc(String base, String fallback) {
        String[] m = readMeta(base);
        return m != null && !m[1].isEmpty() ? m[1] : fallback;
    }

    private String[] readMeta(String base) {
        java.io.File f = new java.io.File(ScriptStore.dir(this), base + ".meta");
        if (!f.exists()) return null;
        String s = readTextFile(f);
        String[] out = {"", ""};
        int i = s.indexOf('\n');
        if (i < 0) {
            out[0] = s.trim();
            return out;
        }
        out[0] = s.substring(0, i).trim();
        out[1] = s.substring(i + 1).trim();
        return out;
    }

    private void writeMeta(String base, String name, String desc) {
        try {
            ScriptStore.writeText(new java.io.File(ScriptStore.dir(this), base + ".meta"),
                    name + "\n" + desc + "\n");
        } catch (Throwable t) {
            toast("保存失败：" + t.getMessage());
        }
    }

    private String defaultDesc(java.io.File f) {
        long kb = Math.max(1, (f.length() + 1023) / 1024);
        return "EEL2 脚本 · " + kb + " KB";
    }

    private int scriptRes(int idx) {
        return idx == 2 ? R.string.script_2 : idx == 3 ? R.string.script_3 : R.string.script_1;
    }

    /** 导入前先选编译档位：两者在不同维度上取舍，不是"谁更好"。 */
    private void pickFile() {
        final String[] labels = {
                "设备内编译（推荐）\n优先 LLVM JIT，大脚本约 5–10 秒；失败自动回退 TCC。编译全在本机，不需要 Shizuku",
                "预编译 .so（最快 · 需电脑）\n桌面 clang -O3 生成后导入，运行最快"
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.import_pick_title)
                .setItems(labels, (d, which) -> {
                    importProfile = which;
                    openDocumentPicker();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void openDocumentPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_IMPORT);
        } catch (Throwable t) {
            toast("没有可用的文件选择器");
        }
    }

    // ------------------------------------------------------------------ 启停

    private int selectedMode() {
        return prefs == null ? CaptureService.MODE_FULL
                : prefs.getInt("mode", CaptureService.MODE_FULL);
    }

    private boolean safeBuf() {
        return prefs != null && prefs.getBoolean("safebuf", false);
    }

    private void applyOptions() {
        CaptureService.mode = selectedMode();
        CaptureService.muteOriginal = muteBox.isChecked();
        applyGain();
        CaptureService.delayMs = delayBar.getProgress();
        CaptureService.mix = mixBar.getProgress();
        CaptureService.frames = safeBuf() ? 1024 : 256;
        CaptureService.bufferBlocks = safeBuf() ? 8 : 4;
    }

    /** 帧率叠加层：开关变化时立即生效，关闭即注销回调。 */
    private void applyFpsState() {
        fpsOn = prefs != null && prefs.getBoolean("show_fps", false);
        if (tvFps != null) {
            // 重建后第一帧还没测出来时不要留一个空白胶囊
            if (fpsOn && tvFps.getText().length() == 0) tvFps.setText("— fps");
            tvFps.setVisibility(fpsOn ? View.VISIBLE : View.GONE);
        }
        if (fpsOn) {
            fpsMeter.start();
        } else {
            fpsMeter.stop();
        }
    }

    /**
     * 通知「需要你点一下」的落地。
     *
     * <p>token 是 binder，进程死过一次就不可能复用；但 PROJECT_MEDIA 已 allow 时，
     * 重新 createScreenCaptureIntent 不会再弹窗，所以从用户点击到恢复只需要这一次点击。
     */
    private void handleResume(Intent it) {
        if (it == null || !ACTION_RESUME.equals(it.getAction())) return;
        it.setAction(null);
        if (prefs == null) return;
        if (!prefs.getBoolean("engine.desired", false) || CaptureService.active) return;
        toast("正在恢复音频处理…");
        ui.postDelayed(this::continueStart, 300);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleResume(intent);
    }

    private void beginStart() {
        bootCount++;
        bootAt = android.os.SystemClock.uptimeMillis();
        applyOptions();
        igniteVisuals();
        continueStart();
    }

    /** 权限已经齐了之后只负责把链路拉起来，不再重放点火。 */
    private void continueStart() {
        if (CaptureService.mode == CaptureService.MODE_TONE) {
            startServiceWithMode(0, null);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            awaiting = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            awaiting = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            return;
        }
        // Shizuku 依赖运行：取音走 REMOTE_SUBMIX，不需要投屏授权。
        // 但先要把「本机到底能不能用」探清楚（ColorOS 12 会直接拒绝建轨），
        // 否则点了启用才失败，用户只能收到一句「无法通过 Shizuku 依赖运行启动」。
        if (prefs != null && prefs.getBoolean("shizuku_mode", false)) {
            if (!ShizukuCapture.ready()) {
                prefs.edit().putBoolean("shizuku_mode", false).apply();
                toast("Shizuku 未运行或未授权，已切回投屏采集");
                awaiting = true;
                askProjection();
                return;
            }
            awaiting = true;
            new Thread(() -> {
                final String why = ShizukuCapture.probe(MainActivity.this);
                ui.post(() -> {
                    awaiting = false;
                    if (why.isEmpty()) {
                        startServiceWithMode(0, null);
                    } else {
                        // 探测就失败：关掉开关再走投屏，别让用户卡在起不来的模式里
                        prefs.edit().putBoolean("shizuku_mode", false).apply();
                        toast(why + "，已切回投屏采集");
                        askProjection();
                    }
                });
            }, "x176-shizuku-probe").start();
            return;
        }
        awaiting = true;
        askProjection();
    }

    private void askProjection() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            toast("系统不支持投屏授权");
            douseVisuals();
            return;
        }
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ);
    }

    private void startServiceWithMode(int code, Intent data) {
        Intent svc = new Intent(this, CaptureService.class)
                .setAction(CaptureService.ACTION_START)
                .putExtra(CaptureService.EXTRA_MODE, CaptureService.mode)
                .putExtra(CaptureService.EXTRA_CODE, code);
        if (data != null) svc.putExtra(CaptureService.EXTRA_DATA, data);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);
    }

    private void stopEngine() {
        startService(new Intent(this, CaptureService.class).setAction(CaptureService.ACTION_STOP));
        douseVisuals();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        awaiting = false;
        boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (req == REQ_AUDIO) {
            if (granted) askProjection();
            else {
                toast("需要录音权限才能捕获系统音频");
                douseVisuals();
            }
        } else if (req == REQ_NOTIF) {
            if (granted) continueStart();
            else {
                toast("需要通知权限才能常驻前台");
                douseVisuals();
            }
        }
    }

    @Override
    protected void onActivityResult(int req, int resultCode, Intent data) {
        super.onActivityResult(req, resultCode, data);
        awaiting = false;

        if (req == REQ_CONFIG) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            try (java.io.InputStream is = getContentResolver().openInputStream(data.getData())) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                applyConfig(new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable e) {
                Haptics.reject(findViewById(R.id.btn_config));
                heroPill.setText(getString(R.string.config_fail, String.valueOf(e.getMessage())));
            }
            return;
        }

        if (req == REQ_CONFIG) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            try (java.io.InputStream is = getContentResolver().openInputStream(data.getData())) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                applyConfig(new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable e) {
                Haptics.reject(findViewById(R.id.btn_config));
                heroPill.setText(getString(R.string.config_fail, String.valueOf(e.getMessage())));
            }
            return;
        }

        if (req == REQ_IMPORT) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            final Uri uri = data.getData();
            tvStats.setText("正在读取并转译…");
            new Thread(() -> {
                final String r = ScriptStore.importFrom(MainActivity.this, uri, importProfile);
                runOnUiThread(() -> {
                    if (r.contains("失败") || r.contains("异常")) Motion.tickReject(tvStats);
                    stickyStats = r;
                    tvStats.setText(r);
                    // 导入会写 prefs 并在后台起编译：卡片名/状态必须立刻跟上，
                    // 否则用户看到的还是上一个脚本的旧状态（这就是「导入后状态不刷新」的一半原因）
                    refreshScriptEmpty();
                    syncScriptLabel(true);
                    refreshScriptDetail();
                    CaptureService.log("--- script import ---\n" + r);
                });
            }, "x176-import").start();
            return;
        }

        if (req != REQ_PROJ) return;
        if (resultCode != RESULT_OK || data == null) {
            toast("未授权，引擎保持关闭");
            douseVisuals();
            return;
        }
        startServiceWithMode(resultCode, data);
    }

    // ------------------------------------------------------------------ 报告

    private String buildReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("X176 engine report  ").append(appVersion).append('\n');
        sb.append("time     : ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date())).append('\n');
        sb.append("device   : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("android  : ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("abi      : ").append(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?").append('\n');
        sb.append("engine   : ").append(Dsp.isLoaded() ? Dsp.version() : "NOT LOADED").append('\n');
        // 实际执行路径，不按设置猜：scope=chain 表示整条链同构，描述的是当前生效链。
        sb.append(BackendPolicy.reportLine(
                ScriptManager.backendCode(), ScriptManager.requestedBackend(),
                ScriptManager.backendFallback(), ScriptManager.backendReason()));
        sb.append("\n--- options ---\n");
        sb.append("ui mode  : ").append(CaptureService.modeName(selectedMode()))
                .append("  (当前选择，不代表上次会话)\n");
        sb.append("frames   : ").append(safeBuf() ? 1024 : 256)
                .append("  bufferBlocks: ").append(safeBuf() ? 8 : 4).append('\n');
        sb.append("gain     : -").append(gainBar.getProgress()).append(" dB").append('\n');
        sb.append("delay    : ").append(delayBar.getProgress()).append(" ms").append('\n');
        sb.append("mix      : ").append(mixBar.getProgress()).append(" %").append('\n');
        sb.append("\n--- selftest ---\n");
        sb.append(lastSelfTest.isEmpty() ? "(未运行)\n" : lastSelfTest + "\n");
        sb.append("\n--- session ---\n");
        sb.append("active   : ").append(CaptureService.active).append('\n');
        sb.append("status   : ").append(CaptureService.status).append('\n');
        sb.append("exit     : ").append(CaptureService.exitReason).append('\n');
        sb.append("\n--- stats ---\n").append(CaptureService.stats).append('\n');
        sb.append("\n--- level curve (1 s) ---\n").append(CaptureService.curveText());
        String crash = lastCrash();
        if (!crash.isEmpty()) sb.append("\n--- last crash ---\n").append(crash).append('\n');
        sb.append("\n--- log ---\n").append(CaptureService.logText());
        return sb.toString();
    }

    /**
     * 上次崩溃的现场。App 会写两份：
     *  · files/last_crash.txt（时间/版本/线程/异常类 + 栈）
     *  · getExternalFilesDir/crash.txt（多一行 step/device，方便看卡在哪一步）
     * 以前这里只读第二份，而「复制诊断」读第一份，同一个崩溃两个入口内容不一样。
     * 现在统一：优先第一份，没有再退回第二份。
     */
    private String lastCrash() {
        try {
            java.io.File inner = new java.io.File(getFilesDir(), "last_crash.txt");
            if (inner.isFile() && inner.length() > 0) {
                return new String(java.nio.file.Files.readAllBytes(inner.toPath()),
                        StandardCharsets.UTF_8);
            }
            java.io.File dir = getExternalFilesDir(null);
            if (dir == null) return "";
            java.io.File f = new java.io.File(dir, "crash.txt");
            if (!f.isFile() || f.length() == 0) return "";
            return new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    private void saveReport() {
        String text = buildReport();
        String r = DownloadsIo.save(this, "x176_m2_report.txt", text);
        toast(r);
        CaptureService.log("report saved: " + r);
    }

    private void copyReport() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                toast("剪贴板不可用");
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText("x176 report", buildReport()));
            toast("报告已复制到剪贴板");
        } catch (Throwable t) {
            toast("复制失败：" + t);
        }
    }

    // ------------------------------------------------------------------ 显示

    private void render() {
        boolean on = CaptureService.active;
        if (on && sessionStartAt == 0) sessionStartAt = System.currentTimeMillis();

        // 服务真的起来了/退了，状态文案跟着走：
        // 授权弹窗会把点火序列打断，只靠 igniteVisuals 里的定时器会漏掉这一步。
        if (on != lastOnState) {
            lastOnState = on;
            if (heroStatus != null) setHeroStatus(on ? runningStatus() : idleStatus());
        }

        // 启动耗时：从按下按钮到引擎就绪
        if (bootAt > 0 && on) {
            long ms = android.os.SystemClock.uptimeMillis() - bootAt;
            lastBootMs = ms;
            if (sessionStartAt == 0) sessionStartAt = android.os.SystemClock.uptimeMillis();
            bootAt = 0;
            heroPill.setText(getString(R.string.ready_fmt, ms));
            heroPill.setTextColor(ms > 1500 ? getColor(R.color.x_warn)
                    : Themes.color(this, R.attr.x_accent_text));
            if (ms > 1500) Motion.tickReject(heroPill);
            ui.postDelayed(() -> {
                if (heroPill == null) return;
                heroPill.setText(versionTag());
                heroPill.setTextColor(Themes.color(this, R.attr.x_accent_text));
            }, 2000);
        }

        if (chain != null) chain.setRunning(on);
        if (fpsOn && tvFps != null) tvFps.setText(fpsMeter.text);

        // 动作矩阵：禁用态统一 38% 透明度
        int[] cellIds = {R.id.btn_import, R.id.btn_selftest, R.id.btn_save, R.id.btn_copy};
        for (int id : cellIds) {
            View c = findViewById(id);
            if (c != null) c.setAlpha(c.isEnabled() ? 1f : .38f);
        }

        updateGainLabel();
        updateDelayLabel();
        updateMixLabel();
        checkErrors();
        refreshScriptEmpty();
        // 展开的脚本卡每秒刷一次摘要（编译状态会自己变）
        if (scriptExpanded && SystemClock.uptimeMillis() - lastDetailMs > 1000) {
            lastDetailMs = SystemClock.uptimeMillis();
            refreshScriptDetail();
        }
        if (eq != null) eq.setRunning(on);

        if (!igniting) {
            tvLive.setText(visualOn ? R.string.state_run : R.string.state_idle);
        }

        if (on) {
            tvStats.setText(CaptureService.stats);
        } else if (igniting) {
            // 点火途中服务还没起来，先不动统计
        } else {
            tvStats.setText(stickyStats.isEmpty() ? idleStats : stickyStats);
        }

        updateLevel(pbIn, tvInDb, on ? CaptureService.inDb : -120);
        updateLevel(pbOut, tvOutDb, on ? CaptureService.outDb : -120);
        muteBox.setEnabled(!on);

        // 服务自己退了（被系统杀 / 出错）→ 界面跟着回落，不必等用户点
        if (visualOn && !on && !igniting && !awaiting
                && SystemClock.uptimeMillis() - startAt > 2500) {
            visualOn = false;
            applyLook();
            eq.exhale();
            updateLevel(pbIn, tvInDb, -120);
            updateLevel(pbOut, tvOutDb, -120);
            setHeroStatus(idleStatus());
        }
    }

    private void updateGainLabel() {
        if (gainLabel != null && gainBar != null) {
            gainLabel.setText(getString(R.string.tune_gain_val, gainBar.getProgress()));
        }
    }

    private void updateDelayLabel() {
        if (delayLabel != null && delayBar != null) {
            delayLabel.setText(getString(R.string.tune_delay_val, delayBar.getProgress()));
        }
    }

    private void updateMixLabel() {
        if (mixLabel != null && mixBar != null) {
            mixLabel.setText(getString(R.string.tune_mix_val, mixBar.getProgress()));
        }
    }

    /** 错误态卡：240ms 淡入，原因最多两行。 */
    private void showErrorCard(String reason) {
        final View card = findViewById(R.id.card_error);
        if (card == null) return;
        TextView tv = card.findViewById(R.id.tv_err_reason);
        if (tv != null) tv.setText(reason == null || reason.isEmpty() ? "未知错误" : reason);
        if (card.getVisibility() != View.VISIBLE) {
            card.setVisibility(View.VISIBLE);
            card.setAlpha(0f);
            card.setTranslationY(Themes.dp(this, 8));
            card.animate().alpha(1f).translationY(0f)
                    .setDuration(Motion.reduceMotion(this) ? 0 : 240).start();
        }
        Haptics.reject(card);
    }

    /** 错误态卡：200ms 淡出并 GONE。 */
    private void hideErrorCard() {
        final View card = findViewById(R.id.card_error);
        if (card == null || card.getVisibility() != View.VISIBLE) return;
        card.animate().alpha(0f).setDuration(Motion.reduceMotion(this) ? 0 : 200)
                .withEndAction(() -> {
                    card.setVisibility(View.GONE);
                    card.setAlpha(1f);
                }).start();
    }

    /** 复制诊断：版本 / 主题 / ABI / 当前状态 / 上次异常栈。 */
    private void copyDiag() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("X176 v").append(appVersion)
                .append(" · 主题 ").append(themeNameForReport())
                .append(" · Android ").append(android.os.Build.VERSION.SDK_INT);
        String[] abis = android.os.Build.SUPPORTED_ABIS;
        if (abis != null && abis.length > 0) sb.append(" · ").append(abis[0]);
        sb.append('\n');
        if (tvStats != null && tvStats.getText() != null) {
            sb.append("状态：").append(tvStats.getText()).append('\n');
        }
        java.io.File f = new java.io.File(getFilesDir(), "last_crash.txt");
        if (f.exists()) {
            try {
                sb.append("上次异常：\n").append(new String(
                        java.nio.file.Files.readAllBytes(f.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            }
        }
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(
                android.content.ClipData.newPlainText("x176-diag", sb.toString()));
        heroPill.setText(R.string.diag_copied);
        Haptics.settle(findViewById(R.id.card_error));
    }

    /** 上次启动若异常，pill 提示 3 秒后回到版本号。 */
    private void crashNotice() {
        final java.io.File f = new java.io.File(getFilesDir(), "last_crash.txt");
        if (!f.exists()) return;
        heroPill.setText(R.string.crash_found);
        heroPill.postDelayed(() -> {
            if (heroPill != null) heroPill.setText(versionTag());
        }, 3000);
    }

    private void updateLevel(ProgressBar bar, TextView label, double db) {
        if (bar == null || label == null) return;
        if (db < -120) db = -120;
        if (db > 0) db = 0;
        long nowMs = android.os.SystemClock.uptimeMillis();
        boolean isIn = bar.getId() == R.id.pb_in;
        MeterScale sc = isIn ? scaleIn : scaleOut;
        sc.onLevel((float) db, nowMs);
        syncMeterAxis();
        int p2 = Math.round(sc.fraction((float) db) * 1000f);
        bar.setProgress(p2, true);
        boolean inSide = bar.getId() == R.id.pb_in;
        long emaNow = android.os.SystemClock.uptimeMillis();
        double dt = lastEmaMs == 0 ? 0 : Math.min(5000, emaNow - lastEmaMs);
        lastEmaMs = emaNow;
        double emaA = dt <= 0 ? 1.0 : 1.0 - Math.exp(-dt / 2000.0);
        if (inSide) emaIn = (Double.isNaN(emaIn) || dt <= 0) ? db : emaIn + (db - emaIn) * emaA;
        else emaOut = (Double.isNaN(emaOut) || dt <= 0) ? db : emaOut + (db - emaOut) * emaA;
        updatePeak(inSide, (float) db);
        if (heroGlow != null) {
            float tt = (float) Math.max(0, Math.min(1, (db + 48) / 48.0));
            heroGlow.setTintShift(CaptureService.active ? (tt - .5f) * 32f : 0f);
        }

        // 显示值：dB 模式取正数配 "−" 前缀；百分比模式 = (dB+60)/60
        double shown = levelPercent ? (db + 60) / 60 * 100 : -db;
        // v4b：常态墨色，只有接近削顶（> -6 dB）才转强调色
        label.setTextColor(Themes.color(this, db > -6 ? R.attr.x_accent_text : R.attr.x_text));
        Object prev = label.getTag(R.id.x_tag_value);
        double from = prev instanceof Double ? (Double) prev : shown;
        label.setTag(R.id.x_tag_value, shown);
        Motion.countUp(label, from, shown, levelPercent ? "%.0f%%" : "−%.0f dB");
    }

    /**
     * 两根电平条共用一把尺子：上限取两通道中较高的一档，
     * 输入 / 输出的刻度标签永远一致，条长也同比例。
     */
    private void syncMeterAxis() {
        float top = Math.max(scaleIn.topDb(), scaleOut.topDb());
        if (top == axisTop) return;
        axisTop = top;
        scaleIn.setSharedTop(top);
        scaleOut.setSharedTop(top);
        int idx = Math.round((top + 24f) / 6f);
        idx = idx < 0 ? 0 : (idx > 4 ? 4 : idx);
        if (axisIn != null) axisIn.setTopIndex(idx);
        if (axisOut != null) axisOut.setTopIndex(idx);
    }

    /**
     * 峰值保持：峰值线停在最高点 1.2s，再用 300ms 渐隐并跟随当前电平。
     * 峰值线统一 0.55 透明度（比当前电平低一档），避免与之混淆。
     */
    private void updatePeak(boolean isIn, float db) {
        View pk = isIn ? peakIn : peakOut;
        if (pk == null) return;

        long now = android.os.SystemClock.uptimeMillis();
        float peak = isIn ? peakInDb : peakOutDb;
        long at = isIn ? peakInAt : peakOutAt;

        if (db >= peak) {
            peak = db;
            at = now;
        }

        float alpha = .55f;
        long held = now - at;
        if (held > 1200) {
            float fade = (held - 1200) / 300f;
            if (fade >= 1f) {
                peak = db;
                at = now;
                fade = 0f;
            }
            alpha = .55f * (1f - Math.min(1f, fade));
        }

        if (isIn) {
            peakInDb = peak;
            peakInAt = at;
        } else {
            peakOutDb = peak;
            peakOutAt = at;
        }

        View parent = (View) pk.getParent();
        int w = parent == null ? 0 : parent.getWidth();
        if (w <= 0) return;
        float f = (isIn ? scaleIn : scaleOut).fraction(peak);
        f = f < 0 ? 0 : (f > 1 ? 1 : f);
        pk.setTranslationX(f * w - pk.getWidth() / 2f);
        pk.setAlpha(alpha);
    }

    /** Hero 光晕：紫金径向渐变，跟随按压位置。 */
    private void setupHeroGlow() {
        if (hero == null) return;
        heroGlow = new HeroGlow(this);
        android.graphics.drawable.Drawable bg = hero.getBackground();
        android.graphics.drawable.LayerDrawable layer =
                new android.graphics.drawable.LayerDrawable(
                        new android.graphics.drawable.Drawable[]{bg, heroGlow});
        layer.setPadding(0, 0, 0, 0);
        hero.setBackground(layer);

        final android.view.GestureDetector gd = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDoubleTap(android.view.MotionEvent e) {
                        resetParams();
                        return true;
                    }
                });

        hero.setOnTouchListener((v, e) -> {
            gd.onTouchEvent(e);
            int a = e.getActionMasked();
            if (a == android.view.MotionEvent.ACTION_DOWN) {
                heroGlow.setHotspot(e.getX(), e.getY());
                heroGlow.setGlowAlpha(.85f);
                v.animate().cancel();
                v.animate().scaleX(.995f).scaleY(.995f)
                        .setDuration(d(Tokens.pressMs(this)))
                        .setInterpolator(Motion.SOFT).start();
            } else if (a == android.view.MotionEvent.ACTION_MOVE) {
                heroGlow.setHotspot(e.getX(), e.getY());
            } else if (a == android.view.MotionEvent.ACTION_UP
                    || a == android.view.MotionEvent.ACTION_CANCEL) {
                heroGlow.setGlowAlpha(0f);
                v.animate().cancel();
                v.animate().scaleX(1f).scaleY(1f)
                        .setDuration(d(Tokens.releaseMs(this)))
                        .setInterpolator(Motion.SPRING).start();
            }
            return false;
        });

    }

    /** 蓄力满格：跑一次完整自检 + 启动触感。 */
    private void onHoldFull() {
        Haptics.boot(hero);
        View st = findViewById(R.id.btn_selftest);
        if (st != null) st.performClick();
    }
    // ---------------------------------------------------------------- 禅模式

    private static final int[] ZEN_CARDS = {
            R.id.chip_scroll, R.id.card_level, R.id.card_diag, R.id.nav_bar};

    private void enterZen() {
        if (zen) return;
        zen = true;
        Haptics.tap(hero);
        heroPill.setText(R.string.zen_hint);
        ui.postDelayed(() -> {
            if (!zen) return;
            heroPill.setText(versionTag());
        }, 2500);

        final View scrim = findViewById(R.id.zen_scrim);
        if (scrim != null) {
            scrim.setVisibility(View.VISIBLE);
            scrim.animate().cancel();
            scrim.animate().alpha(.35f).setDuration(d(300)).start();
        }

        final boolean reduce = Motion.reduceMotion(this);
        for (int i = 0; i < ZEN_CARDS.length; i++) {
            final View v = findViewById(ZEN_CARDS[i]);
            if (v == null) continue;
            v.animate().cancel();
            if (reduce) {
                v.setVisibility(View.GONE);
                continue;
            }
            v.animate().alpha(0f).translationY(-Tokens.dp(this, 8f))
                    .setStartDelay(i * 60L).setDuration(d(240))
                    .withEndAction(() -> v.setVisibility(View.GONE)).start();
        }
        hideSystemBars(true);
    }

    private void exitZen() {
        if (!zen) return;
        zen = false;
        Haptics.settle(hero);

        final View scrim = findViewById(R.id.zen_scrim);
        if (scrim != null) {
            scrim.animate().cancel();
            scrim.animate().alpha(0f).setDuration(d(200))
                    .withEndAction(() -> scrim.setVisibility(View.GONE)).start();
        }

        final boolean reduce = Motion.reduceMotion(this);
        for (int i = ZEN_CARDS.length - 1; i >= 0; i--) {
            final View v = findViewById(ZEN_CARDS[i]);
            if (v == null) continue;
            v.animate().cancel();
            v.setVisibility(View.VISIBLE);
            if (reduce) {
                v.setAlpha(1f);
                v.setTranslationY(0f);
                continue;
            }
            v.setAlpha(0f);
            v.setTranslationY(-Tokens.dp(this, 8f));
            v.animate().alpha(1f).translationY(0f).setDuration(d(200)).start();
        }
        hideSystemBars(false);
        heroPill.setText(versionTag());
    }

    /** 全屏：API30+ 用 WindowInsetsController，26–29 退回 systemUiVisibility。 */
    private void hideSystemBars(boolean hide) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = getWindow().getInsetsController();
                if (c == null) return;
                if (hide) {
                    c.hide(android.view.WindowInsets.Type.statusBars()
                            | android.view.WindowInsets.Type.navigationBars());
                    c.setSystemBarsBehavior(
                            android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    c.show(android.view.WindowInsets.Type.statusBars()
                            | android.view.WindowInsets.Type.navigationBars());
                }
            } else {
                getWindow().getDecorView().setSystemUiVisibility(hide
                        ? (View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
                        : View.SYSTEM_UI_FLAG_VISIBLE);
            }
        } catch (Throwable ignored) {
        }
    }
    // ---------------------------------------------------------------- 报告导出

    private String themeNameForReport() {
        int t = Themes.current(this);
        return getString(t == Themes.PAPER ? R.string.theme_paper_name
                : (t == Themes.BOOK ? R.string.theme_book_name
                : (t == Themes.TWILIGHT ? R.string.theme_twilight_name : R.string.theme_night_name)));
    }

    // ---------------------------------------------------------------- 配置导入导出

    private void exportConfig() {
        final View root = findViewById(R.id.btn_config);
        try {
            java.io.File dir = new java.io.File(getCacheDir(), "reports");
            if (!dir.exists() && !dir.mkdirs()) throw new java.io.IOException("无法创建目录");
            String name = "x176-config-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                    java.util.Locale.US).format(new java.util.Date()) + ".json";
            java.io.File f = new java.io.File(dir, name);

            org.json.JSONObject rootJson = new org.json.JSONObject();
            rootJson.put("version", appVersion);
            rootJson.put("theme", Themes.current(this));
            rootJson.put("haptic_level", prefs.getInt("haptic_level", Haptics.NORMAL));
            rootJson.put("gain", gainBar == null ? 0 : gainBar.getProgress());
            rootJson.put("delay", delayBar == null ? 0 : delayBar.getProgress());
            rootJson.put("mix", mixBar == null ? 100 : mixBar.getProgress());
            rootJson.putOpt("current_preset", prefs.getString("preset_name", null));
            org.json.JSONArray arr = new org.json.JSONArray();
            for (PresetStore.Preset p : PresetStore.get(this).list()) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("name", p.name);
                o.put("gain", p.gain);
                o.put("delay", p.delay);
                o.put("mix", p.mix);
                o.put("builtin", p.builtin);
                arr.put(o);
            }
            rootJson.put("presets", arr);

            try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) {
                os.write(rootJson.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }

            android.net.Uri uri = ReportProvider.uriFor(f, "reports");
            android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
            send.setType("application/json");
            send.putExtra(android.content.Intent.EXTRA_STREAM, uri);
            send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (send.resolveActivity(getPackageManager()) != null) {
                startActivity(android.content.Intent.createChooser(send, getString(R.string.config_share)));
            }
            heroPill.setText(R.string.config_exported);
            Haptics.settle(root);
        } catch (Throwable e) {
            Haptics.reject(root);
            heroPill.setText(getString(R.string.config_fail, String.valueOf(e.getMessage())));
        }
        ui.postDelayed(() -> heroPill.setText(versionTag()), 3000);
    }

    private void importConfig() {
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        try {
            startActivityForResult(i, REQ_CONFIG);
        } catch (Throwable t) {
            Haptics.reject(findViewById(R.id.btn_config));
            heroPill.setText(getString(R.string.config_fail, "无文件选择器"));
        }
    }

    private void applyConfig(String json) {
        int ok = 0, skip = 0;
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            int hlv = o.optInt("haptic_level", prefs.getInt("haptic_level", Haptics.NORMAL));
            prefs.edit().putInt("haptic_level", hlv < 0 ? 0 : (hlv > 2 ? 2 : hlv)).apply();

            int g = o.optInt("gain", -1), d = o.optInt("delay", -1), m = o.optInt("mix", -1);
            if (g >= 0) gainBar.setProgress(Math.min(24, g));
            if (d >= 0) delayBar.setProgress(Math.min(300, d));
            if (m >= 0) mixBar.setProgress(Math.min(100, m));

            PresetStore store = PresetStore.get(this);
            org.json.JSONArray arr = o.optJSONArray("presets");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    try {
                        org.json.JSONObject e = arr.getJSONObject(i);
                        String n = e.optString("name", "");
                        if (n.isEmpty()) { skip++; continue; }
                        boolean builtin = e.optBoolean("builtin", false);
                        if (store.save(new PresetStore.Preset(n, e.optInt("gain"),
                                e.optInt("delay"), e.optInt("mix"), builtin))) ok++;
                        else skip++;
                    } catch (Throwable bad) {
                        skip++;
                    }
                }
            }
            String cp = o.optString("current_preset", "");
            if (!cp.isEmpty() && store.byName(cp) != null) {
                prefs.edit().putString("preset_name", cp).apply();
            }
            buildChips();
            heroPill.setText(getString(R.string.config_imported, ok, skip));

            int theme = o.optInt("theme", Themes.current(this));
            if (theme != Themes.current(this)) Themes.set(this, theme);
        } catch (Throwable e) {
            Haptics.reject(findViewById(R.id.btn_config));
            heroPill.setText(getString(R.string.config_fail, String.valueOf(e.getMessage())));
            ui.postDelayed(() -> heroPill.setText(versionTag()), 3000);
            return;
        }
        Haptics.settle(findViewById(R.id.btn_config));
        ui.postDelayed(() -> heroPill.setText(versionTag()), 3000);
    }

    /** 动态快捷方式：只保留一条「应用 <预设>」。 */
    private void updateShortcut(String presetName) {
        if (android.os.Build.VERSION.SDK_INT < 26 || presetName == null) return;
        try {
            android.content.pm.ShortcutManager sm =
                    getSystemService(android.content.pm.ShortcutManager.class);
            if (sm == null) return;
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.EMPTY, this, MainActivity.class);
            it.putExtra("x176_shortcut", "apply_preset");
            it.putExtra("x176_preset", presetName);
            String label = getString(R.string.sc_apply_short, presetName);
            if (label.length() > 10) label = label.substring(0, 10);
            android.content.pm.ShortcutInfo si =
                    new android.content.pm.ShortcutInfo.Builder(this, "apply_preset")
                            .setShortLabel(label)
                            .setLongLabel(getString(R.string.sc_apply_short, presetName))
                            .setIcon(android.graphics.drawable.Icon.createWithResource(this,
                                    R.drawable.ic_launcher_foreground))
                            .setIntent(it)
                            .build();
            sm.setDynamicShortcuts(java.util.Collections.singletonList(si));
        } catch (Throwable ignored) {
        }
    }
    private void exportReport() {
        final View root = findViewById(R.id.btn_export);
        try {
            java.io.File dir = new java.io.File(getCacheDir(), "reports");
            if (!dir.exists() && !dir.mkdirs()) throw new java.io.IOException("无法创建目录");
            String base = "x176-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                    java.util.Locale.US).format(new java.util.Date()) + ".md";
            java.io.File f = new java.io.File(dir, base);
            int n = 2;
            while (f.exists()) {
                f = new java.io.File(dir, base.replace(".md", "-" + n + ".md"));
                n++;
            }

            Report.SessionStats st = new Report.SessionStats();
            st.startedAtMs = sessionStartAt;
            st.peakInDb = peakInDb > -100 ? peakInDb : Double.NaN;
            st.peakOutDb = peakOutDb > -100 ? peakOutDb : Double.NaN;
            st.bootMs = lastBootMs;
            st.avgInDb = Double.isNaN(emaIn) ? Double.NaN : emaIn;
            st.avgOutDb = Double.isNaN(emaOut) ? Double.NaN : emaOut;
            st.fpsAvg = fpsOn ? fpsMeter.lastFps() : -1;
            st.fpsDrops = fpsOn ? fpsMeter.totalDrops() : -1;
            st.presetSwitches = presetSwitches;
            st.bootCount = bootCount;
            String md = Report.build(st, appVersion, themeNameForReport());

            try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) {
                os.write(md.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            long kb = (f.length() + 1023) / 1024;

            android.net.Uri uri = ReportProvider.uriFor(f, "reports");
            android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
            send.setType("text/markdown");
            send.putExtra(android.content.Intent.EXTRA_STREAM, uri);
            send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);

            if (send.resolveActivity(getPackageManager()) == null) {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("X176", md));
                }
                heroPill.setText(R.string.report_copied);
            } else {
                startActivity(android.content.Intent.createChooser(send, getString(R.string.share_title)));
                heroPill.setText(getString(R.string.report_ready, kb));
            }
            Haptics.settle(root);
        } catch (Throwable t) {
            Haptics.reject(root);
            heroPill.setText(getString(R.string.report_fail, String.valueOf(t.getMessage())));
        }
        ui.postDelayed(() -> heroPill.setText(versionTag()), 3000);
    }
    // ---------------------------------------------------------------- 首启 / 空态 / 错误态

    private void runOnboarding() {
        if (prefs.getBoolean("onboarded", false)) return;
        if (hero == null) { breatheCta(); return; }
        hero.setAlpha(0f);
        hero.setTranslationY(-Tokens.dp(this, 16));
        hero.animate().alpha(1f).translationY(0f)
                .setDuration(d(420)).setInterpolator(Motion.SPRING)
                .withEndAction(this::breatheCta).start();
    }

    /** 主按钮两次呼吸：每次 1.2s（600ms 起伏 × 2），结束写标记。 */
    /** 动效单点：系统关闭动画时返回 0，全部动画立刻到位。 */
    private int d(int ms) {
        return Motion.duration(this, ms);
    }

    private void breatheCta() {
        if (btnToggle == null) return;
        if (Motion.reduceMotion(this)) {
            btnToggle.setAlpha(1f);
            prefs.edit().putBoolean("onboarded", true).apply();
            return;
        }
        android.animation.ObjectAnimator oa =
                android.animation.ObjectAnimator.ofFloat(btnToggle, View.ALPHA, .6f, 1f);
        oa.setDuration(d(600));
        oa.setRepeatCount(3);
        oa.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        oa.setInterpolator(Motion.SOFT);
        oa.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator a) {
                btnToggle.setAlpha(1f);
                prefs.edit().putBoolean("onboarded", true).apply();
            }
        });
        oa.start();
    }

    private void refreshScriptEmpty() {
        View empty = findViewById(R.id.script_empty);
        if (empty == null) return;
        java.io.File[] fs = ScriptStore.dir(this).listFiles(f -> f.getName().endsWith(".eel"));
        boolean none = fs == null || fs.length == 0;
        empty.setVisibility(none ? View.VISIBLE : View.GONE);
    }

    /** 展开区三行摘要：当前脚本名 / 介绍 / 编译状态与文件信息。 */
    private void refreshScriptDetail() {
        TextView l1 = findViewById(R.id.tv_script_line1);
        TextView l2 = findViewById(R.id.tv_script_line2);
        TextView l3 = findViewById(R.id.tv_script_line3);
        if (l1 == null || l2 == null || l3 == null) return;

        final java.util.List<String> ml = mountList();
        final boolean builtin = ml.isEmpty();
        final String shownName = builtin ? getString(R.string.script_1)
                : (ml.size() > 1 ? "级联 × " + ml.size() + "： " + ScriptManager.activeName()
                : metaName(ml.get(0), prefs.getString("script_name", ml.get(0))));
        final String shownDesc = builtin ? getString(R.string.script_1_desc)
                : metaDesc(ml.get(ml.size() - 1), "EEL2 脚本");
        final String file = builtin ? "" : ml.get(ml.size() - 1);

        l1.setText("当前　： " + shownName);
        l2.setText("介绍　： " + shownDesc);

        String state;
        String err = ScriptManager.lastError();
        if (ScriptManager.building()) {
            state = "正在编译（优先 LLVM，大脚本约 5–10 秒）…";
        } else if (err != null && !err.isEmpty()) {
            state = "编译失败：" + err;
        } else if (!builtin && CaptureService.active) {
            // 显示「实际生效的链」而不是「点选的名字」：脚本没起来时这里会写
            // 内置 X176 Warm Body，用户一眼就能确认新脚本到底有没有被唤醒。
            state = "运行中 · " + ScriptManager.statusLine()
                    + " · 生效：" + ScriptManager.activeName();
        } else if (!builtin) {
            String s = ScriptManager.statusLine();
            if (!s.isEmpty()) {
                state = "已就绪 · " + s + "（下次启用生效）";
            } else {
                // 进程重启后 chain/pending 都是空的：用落盘的「上次」说话，绝不回落成假 TCC
                String last = ScriptManager.lastRun(this);
                state = last.isEmpty() ? "已就绪 · 下次启用时生效" : last + "（待重新挂载）";
            }
        } else {
            state = "内置引擎（随包编译）";
        }

        // 授权缺失时静音原声不生效，引擎会让路（否则双声）。这里必须让用户看见并能点过去授权。
        String authWarn = "";
        if (!builtin && muteBox != null && muteBox.isChecked()) {
            String miss = Auth.status(this);
            if (!miss.isEmpty()) authWarn = " · " + miss + "（原声未静音）";
        }

        if (CaptureService.outDucked) {
            // 让路时脚本不在链路里，用户听到的是系统原声，状态行必须说明
            state += " · 输出让路" + (CaptureService.duckReason.isEmpty()
                    ? "" : "（" + CaptureService.duckReason + "）");
        }
        if (builtin) {
            l3.setText("状态　： " + state);
        } else {
            java.io.File f = new java.io.File(ScriptStore.dir(this), file + ".eel");
            if (f.exists()) {
                l3.setText("状态　： " + state + authWarn + " · "
                        + Math.max(1, (f.length() + 1023) / 1024) + " KB");
            } else {
                l3.setText("状态　： 文件已丢失，请重新导入");
            }
        }
        final String warn = authWarn;
        l3.setOnClickListener(warn.isEmpty() ? null : v -> {
            toast("一次性授权：DUMP（读播放会话）+ PROJECT_MEDIA（免弹窗投屏）");
            startActivity(new Intent(MainActivity.this, SettingsActivity.class));
        });
        l3.setClickable(!warn.isEmpty());
    }

    private String lastErr = "";

    /** 引擎/脚本失败 → pill 切错误色并给出错误码，3s 回落。 */
    private void checkErrors() {
        String exit = CaptureService.exitReason == null ? "" : CaptureService.exitReason.trim();
        // 用户主动停用、直通结束都不是错误，不能弹 E00
        boolean normalExit = CaptureService.stoppedByUser
                || exit.isEmpty()
                || exit.equals("已停止")
                || exit.equals("直通")
                || exit.equals("已停止（直通）");
        String scr = ScriptManager.lastError();
        if (scr == null) scr = "";
        String msg = normalExit ? scr : exit;
        if (msg.isEmpty()) {
            lastErr = "";
            return;
        }
        if (msg.equals(lastErr)) return;
        lastErr = msg;
        showErrorPill(codeOf(msg));
    }

    private String codeOf(String s) {
        if (s.contains("DEAD_OBJECT")) return "E01";
        if (s.contains("AudioTrack")) return "E02";
        if (s.contains("AudioRecord") || s.contains("采集")) return "E03";
        if (s.contains("编译")) return "E10";
        return "E00";
    }

    private void showErrorPill(String code) {
        if (heroPill == null) return;
        heroPill.setText(getString(R.string.err_prefix, code));
        heroPill.setTextColor(getColor(R.color.x_danger));
        heroPill.setBackgroundResource(R.drawable.x_pill_error);
        Motion.tickReject(heroPill);
        ui.postDelayed(() -> {
            if (heroPill == null) return;
            heroPill.setText(versionTag());
            heroPill.setTextColor(Themes.color(this, R.attr.x_accent_text));
            heroPill.setBackgroundResource(Themes.drawable(this, R.attr.x_pill_bg));
        }, 3000);
    }

    // ---------------------------------------------------------------- 场景预设 chips

;
    private String currentPreset;

    private void setupPresets() {
        buildChips();
    }

    /** 从 PresetStore 动态建 chip；最多 8 个，超出交给横向滚动。 */
    private void buildChips() {
        LinearLayout row = findViewById(R.id.chip_row);
        if (row == null) return;
        row.removeAllViews();
        java.util.List<PresetStore.Preset> list = PresetStore.get(this).list();
        int n = Math.min(PresetStore.MAX, list.size());
        for (int i = 0; i < n; i++) {
            final PresetStore.Preset ps = list.get(i);
            TextView chip = makeChip(ps);
            row.addView(chip);
        }
        paintChips();
    }

    private TextView makeChip(final PresetStore.Preset ps) {
        TextView chip = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd((int) Tokens.dp(this, 8f));
        chip.setLayoutParams(lp);
        chip.setText(ps.name);
        chip.setGravity(android.view.Gravity.CENTER_VERTICAL);
        chip.setMinHeight((int) Tokens.px(this, R.dimen.x_hit_min));
        chip.setPadding((int) Tokens.dp(this, 14f), (int) Tokens.dp(this, 10f),
                (int) Tokens.dp(this, 14f), (int) Tokens.dp(this, 10f));
        chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                Tokens.px(this, R.dimen.x_ts_meta));
        chip.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_selected}, {}},
                new int[]{Themes.color(this, R.attr.x_accent_text),
                        Themes.color(this, R.attr.x_text_2)}));
        chip.setBackgroundResource(Themes.drawable(this, R.attr.x_chip_bg));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setTag(ps.name);
        chip.setContentDescription(ps.name);
        if (!ps.builtin) {
            // 自定义预设：文字前 4dp 实心圆点
            chip.setCompoundDrawablePadding((int) Tokens.dp(this, 6f));
            chip.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    R.drawable.x_chip_dot, 0, 0, 0);
            chip.setSelected(false);
        }
        Motion.pressable(chip);
        chip.setOnClickListener(v -> applyPresetByName(ps.name));
        chip.setOnLongClickListener(v -> {
            saveCurrentAsPreset();
            return true;
        });
        return chip;
    }

    private void applyPresetByName(String name) {
        PresetStore.Preset ps = PresetStore.get(this).byName(name);
        if (ps == null) return;
        prefs.edit().putString("preset_name", name).apply();
        presetSwitches++;
        paintChips();
        View chip = findChip(name);
        if (chip != null) {
            Motion.tickStrong(chip);
            popChip(chip);
        }
        animateParams(ps.gain, ps.delay, ps.mix);
        updateShortcut(ps.name);
        updateShortcut(ps.name);
    }

    private View findChip(String name) {
        LinearLayout row = findViewById(R.id.chip_row);
        if (row == null) return null;
        for (int i = 0; i < row.getChildCount(); i++) {
            View v = row.getChildAt(i);
            if (name.equals(v.getTag())) return v;
        }
        return null;
    }

    private void paintChips() {
        LinearLayout row = findViewById(R.id.chip_row);
        if (row == null) return;
        String cur = prefs.getString("preset_name", "");
        for (int i = 0; i < row.getChildCount(); i++) {
            View v = row.getChildAt(i);
            v.setSelected(cur != null && cur.equals(v.getTag()));
        }
    }

    /** 长按 chip：把当前三滑杆值另存为预设（同名参数则复用）。 */
    private void saveCurrentAsPreset() {
        if (gainBar == null || delayBar == null || mixBar == null) return;
        int g = gainBar.getProgress(), d = delayBar.getProgress(), m = mixBar.getProgress();
        PresetStore store = PresetStore.get(this);

        for (PresetStore.Preset p : store.list()) {
            if (!p.builtin && p.sameParams(g, d, m)) {
                prefs.edit().putString("preset_name", p.name).apply();
                paintChips();
                heroPill.setText(getString(R.string.preset_exists, p.name));
                Haptics.tick(findChip(p.name), true);
                ui.postDelayed(() -> heroPill.setText(versionTag()), 2000);
                return;
            }
        }

        if (store.list().size() >= PresetStore.MAX) {
            Haptics.reject(findViewById(R.id.chip_row));
            heroPill.setText(getString(R.string.preset_full, PresetStore.MAX));
            ui.postDelayed(() -> heroPill.setText(versionTag()), 2000);
            return;
        }

        String name = store.nextName();
        store.save(new PresetStore.Preset(name, g, d, m, false));
        prefs.edit().putString("preset_name", name).apply();
        buildChips();
        heroPill.setText(getString(R.string.preset_saved, name));
        Haptics.settle(findViewById(R.id.chip_row));
        ui.postDelayed(() -> heroPill.setText(versionTag()), 2000);
    }



    private android.animation.ValueAnimator paramAnim;

    /** 220ms 参数过渡：三个滑杆同步走，标签随之 count-up。新点击会打断上一段。 */
    private void animateParams(final int g, final int d, final int m) {
        if (gainBar == null || delayBar == null || mixBar == null) return;
        final int g0 = gainBar.getProgress();
        final int d0 = delayBar.getProgress();
        final int m0 = mixBar.getProgress();

        if (paramAnim != null) paramAnim.cancel();
        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(0f, 1f);
        paramAnim = a;
        a.setDuration(d(220));
        a.setInterpolator(Motion.SOFT);
        a.addUpdateListener(an -> {
            float t = (Float) an.getAnimatedValue();
            gainBar.setProgress(Math.round(g0 + (g - g0) * t));
            delayBar.setProgress(Math.round(d0 + (d - d0) * t));
            mixBar.setProgress(Math.round(m0 + (m - m0) * t));
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                prefs.edit().putInt("gain", g).putInt("delay", d).putInt("mix", m).apply();
                applyGain();
            }
        });
        a.start();
    }

    /** 选中 chip：.94 → 1.03 → 1，220ms。 */
    private void popChip(final View chip) {
        if (chip == null) return;
        chip.animate().cancel();
        chip.setScaleX(.94f);
        chip.setScaleY(.94f);
        chip.animate().scaleX(1.03f).scaleY(1.03f)
                .setDuration(d(110)).setInterpolator(Motion.SOFT)
                .withEndAction(() -> chip.animate().scaleX(1f).scaleY(1f)
                        .setDuration(d(110)).setInterpolator(Motion.SPRING).start())
                .start();
    }

    private android.widget.PopupWindow preview;

    /** 长按 chip：参数预览气泡（三行、4dp 行距、8dp 圆角），点外部消失。 */




    /** 手动拖任一滑杆 → 自动切到「自定义」。 */


    /** 桌面快捷方式：start / settings，都由这里路由。 */
    private void handleShortcut(Intent it) {
        if (it == null) return;
        String s = it.getStringExtra("x176_shortcut");
        if (s == null) return;
        it.removeExtra("x176_shortcut");
        if ("settings".equals(s)) {
            ui.postDelayed(() -> {
                startActivity(new Intent(this, SettingsActivity.class));
                if (!Motion.reduceMotion(this)) {
                    overridePendingTransition(R.anim.x_slide_in_right, R.anim.x_push_left);
                }
            }, 260);
        } else if ("apply_preset".equals(s)) {
            final String pn = it.getStringExtra("x176_preset");
            ui.postDelayed(() -> {
                PresetStore.Preset p = pn == null ? null : PresetStore.get(this).byName(pn);
                if (p == null) { heroPill.setText(R.string.preset_missing); return; }
                prefs.edit().putString("preset_name", p.name).apply();
                if (gainBar != null) gainBar.setProgress(p.gain);
                if (delayBar != null) delayBar.setProgress(p.delay);
                if (mixBar != null) mixBar.setProgress(p.mix);
                presetSwitches++;
                paintChips();
            }, 300);
        } else if ("apply_preset".equals(s)) {
            final String pn = it.getStringExtra("x176_preset");
            ui.postDelayed(() -> {
                PresetStore.Preset p = pn == null ? null : PresetStore.get(this).byName(pn);
                if (p == null) { heroPill.setText(R.string.preset_missing); return; }
                prefs.edit().putString("preset_name", p.name).apply();
                if (gainBar != null) gainBar.setProgress(p.gain);
                if (delayBar != null) delayBar.setProgress(p.delay);
                if (mixBar != null) mixBar.setProgress(p.mix);
                presetSwitches++;
                paintChips();
            }, 300);
        } else if ("start".equals(s)) {
            ui.postDelayed(() -> {
                if (!CaptureService.active) beginStart();
            }, 420);
        }
    }

    /** 底部系统导航条避让：导航栏自己吃掉 inset（高度 = 62dp + inset），内容区不再垫 padding。 */
    private void setupBottomInset() {
        if (navBar == null) return;
        navBar.setOnApplyWindowInsetsListener((v, insets) -> {
            int bottom = Themes.navBottom(insets);
            v.setPadding(0, 0, 0, bottom);
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            int h = navBaseH + bottom;
            if (lp != null && lp.height != h) {
                lp.height = h;
                v.setLayoutParams(lp);
            }
            return insets;
        });
        navBar.requestApplyInsets();
    }

    /** 顶部毛玻璃：滚动 24dp 后开始出现，40dp 后完全到位；回顶即隐藏。 */
    private void setupHeaderGlass() {
        final View glass = findViewById(R.id.header_glass);
        if (glass == null || !(glass instanceof HeaderGlassView)) return;
        glassView = (HeaderGlassView) glass;

        final float start = Tokens.dp(this, 24);
        final float span = Tokens.dp(this, 40);
        for (int i = 0; i < pageScrolls.length; i++) {
            final ScrollView s = pageScrolls[i];
            if (s == null) continue;
            s.setOnScrollChangeListener((v, x, y, ox, oy) -> {
                if (v != pageScrolls[tab]) return;
                glassView.setProgress((y - start) / span);
            });
        }
        attachGlass(pageScrolls[tab]);
    }

    // ---------------------------------------------------------------- 三页导航

    private static final int TAB_HOME = 0, TAB_TUNE = 1, TAB_LIB = 2;
    private static final int TAB_COUNT = 3;

    private final ScrollView[] pageScrolls = new ScrollView[TAB_COUNT];
    private final View[] navItems = new View[TAB_COUNT];
    private final ImageView[] navIcos = new ImageView[TAB_COUNT];
    private final TextView[] navLabels = new TextView[TAB_COUNT];
    private final View[] navMarks = new View[TAB_COUNT];

    private View navBar;
    private HeaderGlassView glassView;
    private int navBaseH;
    private TuningCurveView curve;
    private TextView tuneName, tuneMeta, tuneNote, libSub;
    /** 调参页就地编辑的会话状态：当前脚本、参数、曲线与草稿值。 */
    private java.io.File tuneFile;
    private java.util.List<EelParams.P> tuneParams;
    private java.util.List<EelParams.Band> tuneBands;
    private final java.util.Map<String, Double> tuneDraft = new java.util.LinkedHashMap<>();
    private int tab = TAB_HOME;
    private boolean navReady;

    /**
     * 蓄力环贴合电源键轮廓：环宽高 = 按钮实测宽高 + 4dp×2，随文案（启动/停止）变化自动跟随。
     * XML 里环是 1dp 占位，避免 match_parent 在 wrap_content 父容器里被撑成整行宽，
     * 把同行的状态文字压成 0 宽。
     */
    private void fitHoldRing() {
        if (holdRing == null || btnToggle == null) return;
        final int over = Math.round(4f * getResources().getDisplayMetrics().density);
        Runnable fit = () -> {
            int w = btnToggle.getWidth(), h = btnToggle.getHeight();
            if (w <= 0 || h <= 0) return;
            android.view.ViewGroup.LayoutParams lp = holdRing.getLayoutParams();
            if (lp.width == w + over * 2 && lp.height == h + over * 2) return;
            lp.width = w + over * 2;
            lp.height = h + over * 2;
            holdRing.setLayoutParams(lp);
        };
        btnToggle.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fit.run());
        btnToggle.post(fit);
    }

    private void setupTabs() {
        navBar = findViewById(R.id.nav_bar);
        pageScrolls[TAB_HOME] = findViewById(R.id.scroll);
        pageScrolls[TAB_TUNE] = findViewById(R.id.scroll_tune);
        pageScrolls[TAB_LIB] = findViewById(R.id.scroll_lib);

        navItems[TAB_HOME] = findViewById(R.id.nav_home);
        navItems[TAB_TUNE] = findViewById(R.id.nav_tune);
        navItems[TAB_LIB] = findViewById(R.id.nav_lib);
        navIcos[TAB_HOME] = findViewById(R.id.nav_home_ico);
        navIcos[TAB_TUNE] = findViewById(R.id.nav_tune_ico);
        navIcos[TAB_LIB] = findViewById(R.id.nav_lib_ico);
        navLabels[TAB_HOME] = findViewById(R.id.nav_home_label);
        navLabels[TAB_TUNE] = findViewById(R.id.nav_tune_label);
        navLabels[TAB_LIB] = findViewById(R.id.nav_lib_label);
        navMarks[TAB_HOME] = findViewById(R.id.nav_home_mark);
        navMarks[TAB_TUNE] = findViewById(R.id.nav_tune_mark);
        navMarks[TAB_LIB] = findViewById(R.id.nav_lib_mark);

        curve = findViewById(R.id.curve);
        tuneName = findViewById(R.id.tune_name);
        tuneMeta = findViewById(R.id.tune_meta);
        tuneNote = findViewById(R.id.tune_note);
        libSub = findViewById(R.id.lib_sub);

        View tuneRevert = findViewById(R.id.btn_tune_revert);
        if (tuneRevert != null) tuneRevert.setOnClickListener(v -> refreshTunePage());
        View tuneSave = findViewById(R.id.btn_tune_save);
        if (tuneSave != null) tuneSave.setOnClickListener(v -> saveTuneDraft());

        navBaseH = (int) Tokens.dp(this, 62);
        applyNavTheme();

        for (int i = 0; i < TAB_COUNT; i++) {
            final int idx = i;
            if (navItems[i] != null) {
                navItems[i].setOnClickListener(v -> selectTab(idx, true));
                Motion.pressable(navItems[i]);
            }
        }
        View openParams = findViewById(R.id.btn_open_params);
        if (openParams != null) {
            openParams.setOnClickListener(v -> openParamsForCurrent());
            openParams.setOnLongClickListener(v -> {
                openNativeParams();
                return true;
            });
        }
        View tuneLab = findViewById(R.id.btn_tune_lab);
        if (tuneLab != null) {
            Motion.pressable(tuneLab);
            tuneLab.setOnClickListener(v -> {
                Intent i = new Intent(MainActivity.this, TuneLabActivity.class);
                java.io.File eel = currentEel();
                if (eel != null) i.putExtra("script", eel.getAbsolutePath());
                i.putExtra("engine", true);   // 深度调参台默认打开引擎结构面板
                startActivity(i);
            });
        }
        View allScripts = findViewById(R.id.btn_all_scripts);
        if (allScripts != null) allScripts.setOnClickListener(v -> showScriptPicker());

        Themes.fitColumn(this, R.id.content_tune);
        Themes.fitColumn(this, R.id.content_lib);

        navReady = true;
        selectTab(prefs.getInt("tab", TAB_HOME), false);
    }

    /** 紫色 = 悬浮胶囊 + 抬升；纸质 = 贴底实色 + 只有发丝线。 */
    private void applyNavTheme() {
        if (navBar == null) return;
        boolean violet = !Themes.isPaper(this);
        ViewGroup.LayoutParams raw = navBar.getLayoutParams();
        if (raw instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) raw;
            int side = violet ? (int) Tokens.dp(this, 14) : 0;
            lp.setMarginStart(side);
            lp.setMarginEnd(side);
            lp.bottomMargin = violet ? (int) Tokens.dp(this, 10) : 0;
            lp.height = navBaseH + navBar.getPaddingBottom();
            navBar.setLayoutParams(lp);
        }
        navBar.setBackgroundResource(Themes.drawable(this, R.attr.x_nav_bg));
        navBar.setElevation(violet ? Tokens.dp(this, 18) : 0f);
        for (int i = 0; i < TAB_COUNT; i++) {
            View item = navItems[i];
            if (item == null) continue;
            View pill = item instanceof ViewGroup ? ((ViewGroup) item).getChildAt(0) : null;
            if (pill != null && violet) {
                pill.setPadding((int) Tokens.dp(this, 16), (int) Tokens.dp(this, 6),
                        (int) Tokens.dp(this, 16), (int) Tokens.dp(this, 6));
                pill.setBackground(null);
            } else if (pill != null) {
                pill.setPadding(0, 0, 0, 0);
                pill.setBackground(null);
            }
        }
    }

    private void selectTab(int idx, boolean animate) {
        if (idx < 0 || idx >= TAB_COUNT) idx = TAB_HOME;
        boolean changed = idx != tab || !navReady;
        if (!changed && animate && pageScrolls[idx] != null) {
            // 再点当前页：回到顶部，而不是什么都不发生
            pageScrolls[idx].smoothScrollTo(0, 0);
            return;
        }
        tab = idx;
        refreshTuneDirty();
        final boolean motion = animate && !Motion.reduceMotion(this);

        for (int i = 0; i < TAB_COUNT; i++) {
            ScrollView s = pageScrolls[i];
            if (s == null) continue;
            boolean on = i == idx;
            s.animate().cancel();
            if (on) {
                s.setVisibility(View.VISIBLE);
                if (motion && changed) {
                    s.setAlpha(0f);
                    s.setTranslationY(Tokens.dp(this, 12));
                    s.animate().alpha(1f).translationY(0f)
                            .setDuration(d(230)).setInterpolator(Motion.SOFT).start();
                } else {
                    s.setAlpha(1f);
                    s.setTranslationY(0f);
                }
            } else {
                s.setVisibility(View.GONE);
            }
            paintNavItem(i, on, motion);
        }

        attachGlass(pageScrolls[idx]);
        if (idx == TAB_TUNE) {
            refreshTunePage();
            if (motion && changed && curve != null) {
                curve.animate().cancel();
                curve.setAlpha(0f);
                curve.animate().alpha(1f).setStartDelay(d(80))
                        .setDuration(d(340)).setInterpolator(Motion.SOFT).start();
            }
        }
        if (idx == TAB_LIB) refreshLibPage();
        if (changed) prefs.edit().putInt("tab", idx).apply();
    }

    private void paintNavItem(int i, boolean on, boolean motion) {
        final int onColor = Themes.color(this, R.attr.x_accent_text);
        final int offColor = Themes.color(this, R.attr.x_text_3);
        final boolean violet = !Themes.isPaper(this);

        TextView label = navLabels[i];
        if (label != null) label.setTextColor(on ? onColor : offColor);
        ImageView ico = navIcos[i];
        if (ico != null) {
            ico.setImageTintList(ColorStateList.valueOf(on ? onColor : offColor));
        }
        View item = navItems[i];
        if (item != null && item instanceof ViewGroup) {
            View pill = ((ViewGroup) item).getChildAt(0);
            if (pill != null) {
                if (violet && on) {
                    pill.setBackgroundResource(R.drawable.x_nav_item_violet);
                } else {
                    pill.setBackground(null);
                }
            }
        }
        View mark = navMarks[i];
        if (mark != null) {
            if (violet) {
                mark.setVisibility(View.GONE);
            } else {
                mark.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
                if (on && motion) {
                    mark.setScaleX(.2f);
                    mark.setAlpha(0f);
                    mark.animate().scaleX(1f).alpha(1f)
                            .setDuration(d(220)).setInterpolator(Motion.SPRING).start();
                } else if (on) {
                    mark.setScaleX(1f);
                    mark.setAlpha(1f);
                }
            }
        }
        if (on && motion) {
            if (ico != null) Motion.pop(ico);
            if (label != null) {
                label.setAlpha(.35f);
                label.animate().alpha(1f).setDuration(d(200))
                        .setInterpolator(Motion.SOFT).start();
            }
        }
    }

    private void attachGlass(View scroll) {
        if (glassView == null || scroll == null) return;
        glassView.setSource(scroll);
        int y = scroll instanceof ScrollView ? ((ScrollView) scroll).getScrollY() : 0;
        glassView.setProgress((y - Tokens.dp(this, 24)) / Tokens.dp(this, 40));
    }

    /** 当前挂载链的末端脚本；未挂载返回 null。 */
    private java.io.File currentEel() {
        java.util.List<String> ml = mountList();
        if (ml.isEmpty()) return null;
        java.io.File f = new java.io.File(ScriptStore.dir(this), ml.get(ml.size() - 1) + ".eel");
        return f.exists() ? f : null;
    }

    private void refreshTunePage() {
        if (curve == null) return;
        java.io.File eel = currentEel();
        tuneFile = eel;
        tuneParams = null;
        tuneBands = null;
        tuneDraft.clear();
        if (eel == null) {
            curve.setData(null, null, 0);
            tuneName.setText(R.string.script_1);
            tuneMeta.setText("");
            tuneNote.setVisibility(View.VISIBLE);
            tuneNote.setText(R.string.tune_no_script);
            buildParamRows(null);
            return;
        }
        try {
            java.util.List<EelParams.P> ps = EelParams.scan(eel);
            java.util.List<EelParams.Band> bs = EelParams.bands(eel);
            for (EelParams.P p : ps) tuneDraft.put(p.name, p.value);
            tuneParams = ps;
            tuneBands = bs;
            curve.setData(bs, tuneDraft, 0);
            java.util.List<String> ml = mountList();
            String base = ml.get(ml.size() - 1);
            tuneName.setText(metaName(base, prefs.getString("script_name", base)));
            tuneMeta.setText(getString(R.string.tune_meta, ps.size(), bs.size()));
            boolean hasCurve = curve.hasBands();
            tuneNote.setVisibility(hasCurve ? View.GONE : View.VISIBLE);
            if (!hasCurve) tuneNote.setText(R.string.tune_no_script);
            buildParamRows(ps);
        } catch (Throwable t) {
            curve.setData(null, null, 0);
            tuneNote.setVisibility(View.VISIBLE);
            tuneNote.setText(getString(R.string.tune_no_script));
            buildParamRows(null);
        }
    }

    /**
     * 调参页的参数行：名称 + 数字框 + 滑条，就地编辑，不弹面板。
     * 改动先进 tuneDraft，曲线实时重绘；底部出现「保存并重编译」才回写脚本。
     */
    private void buildParamRows(java.util.List<EelParams.P> ps) {
        LinearLayout list = findViewById(R.id.param_list);
        if (list == null) return;
        list.removeAllViews();
        TextView count = findViewById(R.id.tv_param_count);
        if (count != null) count.setText(ps == null ? "" : ps.size() + " 项");
        refreshTuneDirty();
        if (ps == null || ps.isEmpty()) return;

        final int hair = Math.max(1, (int) Tokens.dp(this, 0.5f));
        final int stroke = Themes.color(this, R.attr.x_stroke);
        final int cName = Themes.color(this, R.attr.x_text_2);
        final int cVal = Themes.color(this, R.attr.x_text);
        final android.graphics.Typeface fName = Themes.serif(this);
        final android.graphics.Typeface fVal = Themes.serifStrong(this);

        for (int i = 0; i < ps.size(); i++) {
            final EelParams.P p = ps.get(i);

            LinearLayout block = new LinearLayout(this);
            block.setOrientation(LinearLayout.VERTICAL);
            block.setPadding(0, (int) Tokens.dp(this, 6), 0, (int) Tokens.dp(this, 2));

            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(android.view.Gravity.CENTER_VERTICAL);

            TextView k = new TextView(this);
            k.setText(p.name);
            k.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
            k.setTextColor(cName);
            k.setTypeface(fName);
            k.setSingleLine(true);
            k.setEllipsize(android.text.TextUtils.TruncateAt.END);
            line.addView(k, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final android.widget.EditText num = new android.widget.EditText(this);
            num.setText(EelParams.fmt(p.value));
            num.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
            num.setTextColor(cVal);
            num.setTypeface(fVal);
            num.setGravity(android.view.Gravity.END);
            num.setSingleLine(true);
            num.setBackground(null);
            num.setPadding(0, 0, 0, 0);
            num.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                    | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                    | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
            num.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
            num.setContentDescription(p.name);
            line.addView(num, new LinearLayout.LayoutParams(
                    (int) Tokens.dp(this, 96), ViewGroup.LayoutParams.WRAP_CONTENT));

            final android.widget.SeekBar bar = new android.widget.SeekBar(this);
            bar.setMax(1000);
            bar.setProgress(tuneProgress(p.value, p.min, p.max));
            bar.setPadding(0, 0, 0, 0);
            bar.setMinimumHeight((int) Tokens.dp(this, 22));
            bar.setContentDescription(p.name + " 滑条");

            block.addView(line);
            block.addView(bar, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            list.addView(block, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // 数字框与滑条互相驱动：lock 防止一次改动触发两轮回调
            final boolean[] lock = {false};
            num.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {
                }
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                }
                @Override public void afterTextChanged(android.text.Editable s) {
                    if (lock[0]) return;
                    String t = s.toString().trim();
                    if (t.isEmpty() || t.equals("-") || t.equals(".") || t.equals("-.")) return;
                    double v;
                    try {
                        v = Double.parseDouble(t);
                    } catch (Throwable e) {
                        return;
                    }
                    lock[0] = true;
                    bar.setProgress(tuneProgress(v, p.min, p.max));
                    lock[0] = false;
                    tuneDraft.put(p.name, v);
                    onTuneValueChanged();
                }
            });
            bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(android.widget.SeekBar sb, int prog,
                                                        boolean fromUser) {
                    if (!fromUser || lock[0]) return;
                    double v = p.min + (p.max - p.min) * prog / 1000.0;
                    v = Math.round(v / p.step) * p.step;
                    if (Math.abs(v) < 1e-9) v = 0;
                    lock[0] = true;
                    num.setText(EelParams.fmt(v));
                    num.setSelection(num.getText().length());
                    lock[0] = false;
                    tuneDraft.put(p.name, v);
                    onTuneValueChanged();
                }
                @Override public void onStartTrackingTouch(android.widget.SeekBar sb) {
                }
                @Override public void onStopTrackingTouch(android.widget.SeekBar sb) {
                }
            });

            if (i < ps.size() - 1) {
                View div = new View(this);
                div.setBackgroundColor(stroke);
                div.setAlpha(.55f);
                list.addView(div, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, hair));
            }
        }
    }

    /** 值 → 滑条 0..1000 的线性映射；越界夹住，避免初始值把拇指顶出轨道。 */
    private static int tuneProgress(double v, double min, double max) {
        if (max <= min) return 0;
        double r = (v - min) / (max - min);
        return (int) Math.round(Math.max(0, Math.min(1, r)) * 1000);
    }

    /** 草稿变化后：重绘曲线 + 刷新底部保存条的计数。 */
    private void onTuneValueChanged() {
        if (curve != null && tuneBands != null) curve.setData(tuneBands, tuneDraft, 0);
        refreshTuneDirty();
    }

    private int tuneChangedCount() {
        if (tuneParams == null) return 0;
        int n = 0;
        for (EelParams.P p : tuneParams) {
            Double v = tuneDraft.get(p.name);
            if (v != null && Math.abs(v - p.value) > 1e-12) n++;
        }
        return n;
    }

    /** 有改动才显示底部操作条，按钮文案带改动数量。 */
    private void refreshTuneDirty() {
        View act = findViewById(R.id.tune_action);
        if (act == null) return;
        int n = tuneChangedCount();
        act.setVisibility(n > 0 && tab == TAB_TUNE ? View.VISIBLE : View.GONE);
        TextView save = findViewById(R.id.btn_tune_save);
        if (save != null) save.setText(getString(R.string.tune_save_recompile, n));
    }

    /** 把草稿里改过的参数写回 .eel，再按原链路重新编译挂载。 */
    private void saveTuneDraft() {
        if (tuneFile == null || tuneParams == null) return;
        java.util.Map<String, Double> changed = new java.util.LinkedHashMap<>();
        for (EelParams.P p : tuneParams) {
            Double v = tuneDraft.get(p.name);
            if (v != null && Math.abs(v - p.value) > 1e-12) changed.put(p.name, v);
        }
        if (changed.isEmpty()) return;
        String msg;
        try {
            msg = EelParams.apply(tuneFile, tuneParams, changed);
        } catch (Throwable t) {
            toast("写回失败：" + t);
            return;
        }
        toast(msg);
        java.util.List<String> ml = mountList();
        if (!ml.isEmpty()) {
            String base = ml.get(ml.size() - 1);
            final ScriptRow r = new ScriptRow(tuneFile, base,
                    metaName(base, prefs.getString("script_name", base)), "", false);
            applyParams(r);
        }
        refreshTunePage();
    }

    private static String fmtParamValue(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e9) return String.valueOf((long) v);
        String s = String.format(java.util.Locale.US, "%.2f", v);
        return s;
    }

    private void refreshLibPage() {
        if (libSub == null) return;
        java.io.File[] fs = ScriptStore.dir(this).listFiles(f -> f.getName().endsWith(".eel"));
        int total = fs == null ? 0 : fs.length;
        libSub.setText(getString(R.string.page_lib_sub, total, mountList().size()));
        refreshFoot();
    }

    /** 引擎卡落款：缓冲帧数与挂载脚本数。 */
    private void refreshFoot() {
        TextView buf = findViewById(R.id.tv_foot_buf);
        if (buf != null) buf.setText(CaptureService.frames + " fr");
        TextView mount = findViewById(R.id.tv_foot_mount);
        if (mount != null) mount.setText(getString(R.string.pwr_foot_mount, mountList().size()));
    }

    /** 调参页：V4 深度调参台（唯一入口）；长按回到原生 ParamSheet 兜底。 */
    private void openParamsForCurrent() {
        final java.io.File eel = currentEel();
        if (eel == null) {
            Toast.makeText(this, R.string.tune_no_script, Toast.LENGTH_SHORT).show();
            return;
        }
        Intent i = new Intent(MainActivity.this, TuneLabActivity.class);
        i.putExtra("script", eel.getAbsolutePath());
        startActivity(i);
    }

    /** 原生参数面板（兜底）：V4 不在时仍可改数字并重编译。 */
    private void openNativeParams() {
        final java.io.File eel = currentEel();
        if (eel == null) {
            Toast.makeText(this, R.string.tune_no_script, Toast.LENGTH_SHORT).show();
            return;
        }
        final java.util.List<String> ml = mountList();
        final String base = ml.get(ml.size() - 1);
        final ScriptRow r = new ScriptRow(eel, base,
                metaName(base, prefs.getString("script_name", base)), "", false);
        ParamSheet.show(this, eel, r.name, () -> {
            applyParams(r);
            refreshTunePage();
        });
    }

    // ---------------------------------------------------------------- 诊断卡折叠

    private boolean diagOpen;

    private void setupDiagCard() {
        diagOpen = prefs.getBoolean("diag_open", false);
        View card = findViewById(R.id.card_diag);
        if (card == null) return;
        applyDiagState(false);
        card.setOnClickListener(v -> {
            diagOpen = !diagOpen;
            prefs.edit().putBoolean("diag_open", diagOpen).apply();
            Motion.tick(card);
            applyDiagState(true);
        });
    }

    /** 折叠 = 1 行摘要，展开 = 8 行明细；箭头同步旋转。 */
    private void applyDiagState(boolean animate) {
        if (tvStats != null) {
            tvStats.setMaxLines(diagOpen ? 8 : 1);
            tvStats.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        View chev = findViewById(R.id.diag_chevron);
        if (chev == null) return;
        chev.animate().cancel();
        float target = diagOpen ? 180f : 0f;
        if (animate && !Motion.reduceMotion(this)) {
            chev.animate().rotation(target).setDuration(d(200))
                    .setInterpolator(Motion.SOFT).start();
        } else {
            chev.setRotation(target);
        }
    }

    /** 手动拖任一滑杆 → 取消预设选中（不再是任何预设）。 */
    private void markCustom() {
        if (paramAnim != null) paramAnim.cancel();
        currentPreset = null;
        prefs.edit().remove("preset_name").apply();
        paintChips();
    }
    // ---------------------------------------------------------------- 电平卡手势

    private boolean levelPercent;

    private void setupLevelGestures() {
        levelPercent = prefs.getBoolean("level_pct", false);
        final View card = findViewById(R.id.card_level);
        if (card == null) return;

        final android.view.GestureDetector gd = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDoubleTap(android.view.MotionEvent e) {
                        clearPeaks();
                        flashLevelCard(card);
                        Motion.tickStrong(card);
                        return true;
                    }

                    @Override
                    public boolean onSingleTapUp(android.view.MotionEvent e) {
                        levelPercent = !levelPercent;
                        prefs.edit().putBoolean("level_pct", levelPercent).apply();
                        Motion.tickStrong(card);
                        Motion.pop(card);
                        return true;
                    }
                });
        card.setOnTouchListener((v, e) -> {
            gd.onTouchEvent(e);
            return false;
        });
    }

    private void clearPeaks() {
        peakInDb = -120;
        peakOutDb = -120;
        peakInAt = 0;
        peakOutAt = 0;
        if (peakIn != null) peakIn.setAlpha(0f);
        if (peakOut != null) peakOut.setAlpha(0f);
    }

    /** 300ms 高亮闪烁：alpha 1 → .55 → 1。 */
    private void flashLevelCard(final View card) {
        card.animate().cancel();
        card.animate().alpha(.55f).setDuration(d(150)).setInterpolator(Motion.SOFT)
                .withEndAction(() -> card.animate().alpha(1f)
                        .setDuration(d(150)).setInterpolator(Motion.SOFT).start())
                .start();
    }

    // ---------------------------------------------------------------- 耳机插拔

    private android.media.AudioManager am;
    private android.media.AudioDeviceCallback devCb;

    private void registerDeviceCallback() {
        am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null || devCb != null) return;
        devCb = new android.media.AudioDeviceCallback() {
            @Override
            public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) {
                // 每次现读 prefs：设置页改完立即生效
                if (!prefs.getBoolean("pause_on_unplug", true)) return;
                for (android.media.AudioDeviceInfo d : removed) {
                    int t = d.getType();
                    if (t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                            || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
                            || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                            || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                            || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                        onUnplugged();
                        return;
                    }
                }
            }
        };
        am.registerAudioDeviceCallback(devCb, ui);
    }

    /** 只暂停，不自动恢复：插回耳机需要用户自己再点一次启动。 */
    private void onUnplugged() {
        if (!(CaptureService.active || visualOn)) return;
        stopEngine();
        heroPill.setText(R.string.hero_unplugged);
        Motion.tickStrong(hero);
        ui.postDelayed(() -> heroPill.setText(versionTag()), 1200);
    }

    // ---------------------------------------------------------------- 脚本卡展开

    private boolean scriptExpanded;
    private long lastDetailMs;
    /** 展开区高度动画；重复点击时先取消上一段，避免两段动画互相改写高度。 */
    private android.animation.ValueAnimator detailAnim;

    private void setupScriptCard() {
        peakIn = findViewById(R.id.peak_in);
        peakOut = findViewById(R.id.peak_out);

        scriptExpanded = prefs.getBoolean("script_expanded", false);
        View detail = findViewById(R.id.script_detail);
        View chev = findViewById(R.id.script_chevron);
        if (detail != null) {
            if (scriptExpanded) {
                detail.setVisibility(View.VISIBLE);
                ViewGroup.LayoutParams lp = detail.getLayoutParams();
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                detail.setLayoutParams(lp);
            } else {
                detail.setVisibility(View.GONE);
            }
        }
        if (chev != null) chev.setRotation(scriptExpanded ? 180f : 0f);
        refreshScriptDetail();

        if (rowScript != null) {
            rowScript.setOnClickListener(v -> {
                Motion.tick(rowScript);
                toggleScriptCard();
            });
        }
        View change = findViewById(R.id.btn_script_change);
        if (change != null) {
            change.setOnClickListener(v -> tapScriptCard(this::showScriptPicker));
        }
        // 空态里的导入按钮
        View impEmpty = findViewById(R.id.btn_script_import_empty);
        if (impEmpty != null) impEmpty.setOnClickListener(v -> pickFile());
    }

    private void toggleScriptCard() {
        scriptExpanded = !scriptExpanded;
        prefs.edit().putBoolean("script_expanded", scriptExpanded).apply();
        refreshScriptDetail();
        animateScriptDetail(scriptExpanded);
    }

    /** 高度动画 200ms SOFT；箭头旋转同时长。结束后必须落回终态，不能把高度停在像素值上。 */
    private void animateScriptDetail(final boolean open) {
        final View d = findViewById(R.id.script_detail);
        final View chev = findViewById(R.id.script_chevron);
        if (d == null) return;

        // 先摘掉引用再 cancel：cancel 会同步回调 onAnimationEnd，
        // 若那时 detailAnim 仍指向旧动画，就会把旧终态写进已切换的新状态。
        if (detailAnim != null) {
            android.animation.ValueAnimator old = detailAnim;
            detailAnim = null;
            old.cancel();
        }

        int w = d.getWidth();
        if (w <= 0 && d.getParent() instanceof View) w = ((View) d.getParent()).getWidth();
        if (w <= 0) {
            // 还没布局出来，动画没有意义，直接落终态
            settleScriptDetail(d, open);
            rotateScriptChevron(chev, open);
            return;
        }

        final int from = d.getHeight();
        final int to;
        if (open) {
            d.setVisibility(View.VISIBLE);
            ViewGroup.LayoutParams lp = d.getLayoutParams();
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            d.setLayoutParams(lp);
            d.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            to = d.getMeasuredHeight();
            lp.height = from;
            d.setLayoutParams(lp);
        } else {
            to = 0;
        }

        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofInt(from, to);
        a.setDuration(d(200));
        a.setInterpolator(Motion.SOFT);
        a.addUpdateListener(an -> {
            ViewGroup.LayoutParams lp = d.getLayoutParams();
            lp.height = (Integer) an.getAnimatedValue();
            d.setLayoutParams(lp);
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator an) {
                if (detailAnim != an) return;   // 已被新动画取代，不要回写旧终态
                detailAnim = null;
                settleScriptDetail(d, open);
            }
        });
        detailAnim = a;
        a.start();

        rotateScriptChevron(chev, open);
    }

    /**
     * 展开区终态：展开回 WRAP_CONTENT（摘要变长也不会被裁），收起高度 0 且 GONE。
     * 之前这里是让 lp.height 停在做动画时的那个整数 px 上，之后再也不恢复，
     * 内容一变长就被上一轮的像素高度裁掉。
     */
    private void settleScriptDetail(View d, boolean open) {
        ViewGroup.LayoutParams lp = d.getLayoutParams();
        lp.height = open ? ViewGroup.LayoutParams.WRAP_CONTENT : 0;
        d.setLayoutParams(lp);
        d.setVisibility(open ? View.VISIBLE : View.GONE);
    }

    private void rotateScriptChevron(View chev, boolean open) {
        if (chev == null) return;
        chev.animate().rotation(open ? 180f : 0f)
                .setDuration(d(200)).setInterpolator(Motion.SOFT).start();
    }

    // ---------------------------------------------------------------- 长按微调 / 双击复位

    private boolean ftMode;
    private float ftY;
    private float ftDb;
    /** 长按判定：520ms。 */
    private static final int FT_DELAY = 720;
    /** 竖直位移换算：1px = 0.12dB。 */
    private static final float FT_DB_PER_PX = .12f;
    /** 微调范围 ±12dB。 */
    private static final float FT_LIMIT = 12f;
    private static final float FT_CANCEL_PX = 24f;

    private final Runnable ftArm = this::enterFt;

    /** 主按钮：点按=启停，长按 520ms 进入增益微调。 */
    private void setupGainFineTune() {
        if (btnToggle == null) return;
        btnToggle.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    ftY = e.getRawY();
                    ftDownY = ftY;
                    if (holdRing != null) holdRing.startCharge();
                    v.postDelayed(ftArm, FT_DELAY);
                    return false;   // 未进微调前，交给正常点击
                case android.view.MotionEvent.ACTION_MOVE:
                    if (ftMode) {
                        float dy = e.getRawY() - ftY;
                        ftY = e.getRawY();
                        ftDb = clampDb(ftDb - dy * FT_DB_PER_PX);
                        applyGain();
                        heroPill.setText(String.format(Locale.US, "微调 %+.1f", ftDb));
                        return true;
                    }
                    // 手指明显移开就取消长按，避免变成拖拽误触
                    if (Math.abs(e.getRawY() - ftDownY) > FT_CANCEL_PX) {
                        v.removeCallbacks(ftArm);
                    }
                    return false;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    v.removeCallbacks(ftArm);
                    if (!ftMode && holdRing != null) holdRing.cancelCharge();
                    if (ftMode) {
                        exitFt();
                        return true;    // 消费掉抬起事件，不触发启停
                    }
                    return false;
                default:
                    return false;
            }
        });
    }

    private float ftDownY;

    private void enterFt() {
        ftMode = true;
        heroPill.setText(String.format(Locale.US, "微调 %+.1f", ftDb));
        Motion.tickStrong(btnToggle);
        if (btnToggle.getParent() != null) {
            btnToggle.getParent().requestDisallowInterceptTouchEvent(true);
        }
    }

    private void exitFt() {
        ftMode = false;
        prefs.edit().putFloat("gain_ft", ftDb).apply();
        Motion.tickStrong(btnToggle);
        if (btnToggle.getParent() != null) {
            btnToggle.getParent().requestDisallowInterceptTouchEvent(false);
        }
        heroPill.setText(String.format(Locale.US, "%+.1f dB", ftDb));
        ui.postDelayed(() -> heroPill.setText(versionTag()), 1200);
    }

    private float clampDb(float v) {
        return v < -FT_LIMIT ? -FT_LIMIT : (v > FT_LIMIT ? FT_LIMIT : v);
    }

    /** 总增益 = 滑杆衰减 − 微调偏移。所有入口都走这里，避免多处各算一遍。 */
    private void applyGain() {
        int cut = gainBar == null ? 3 : gainBar.getProgress();
        CaptureService.gainDb = cut;
        CaptureService.trim = Math.pow(10, -(cut - ftDb) / 20.0);
    }

    /** 双击 Hero：gain/delay/mix 回默认，120ms 缩放确认，pill 显示 2s。 */
    private void resetParams() {
        if (gainBar == null || delayBar == null || mixBar == null) return;
        gainBar.setProgress(3);
        delayBar.setProgress(0);
        mixBar.setProgress(100);
        ftDb = 0f;
        applyGain();
        prefs.edit().putInt("gain", 3).putInt("delay", 0).putInt("mix", 100)
                .putFloat("gain_ft", 0f).apply();
        if (CaptureService.active) applyOptions();

        hero.animate().cancel();
        hero.animate().scaleX(.97f).scaleY(.97f)
                .setDuration(d(60)).setInterpolator(Motion.SOFT)
                .withEndAction(() -> hero.animate().scaleX(1f).scaleY(1f)
                        .setDuration(d(60)).setInterpolator(Motion.SPRING).start())
                .start();
        heroPill.setText("已复位");
        ui.postDelayed(() -> heroPill.setText(versionTag()), 2000);
        Motion.tickStrong(hero);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private String buildEnvReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("device   : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("android  : ").append(Build.VERSION.RELEASE)
                .append("  (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("abi      : ").append(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?").append('\n');
        sb.append("out sr   : ").append(nativeSampleRate()).append(" Hz\n");
        sb.append("out frame: ").append(nativeFramesPerBuffer()).append(" frames\n");
        if (Dsp.isLoaded()) {
            sb.append("engine   : ").append(Dsp.version())
                    .append("  mem=").append(Dsp.memSize()).append('\n');
            sb.append("dsp      : loaded (libx176core.so)");
        } else {
            sb.append("dsp      : NOT loaded — ").append(Dsp.loadError());
        }
        return sb.toString();
    }

    private String prop(String key) {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        return am == null ? null : am.getProperty(key);
    }

    private int nativeSampleRate() {
        String v = prop(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
        return v == null ? 48000 : Integer.parseInt(v);
    }

    private int nativeFramesPerBuffer() {
        String v = prop(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER);
        return v == null ? 0 : Integer.parseInt(v);
    }
}
