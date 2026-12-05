package com.x176.engine;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Switch;
import android.widget.TextView;

/**
 * 设置页：外观、实验模式、保守缓冲、设备信息。
 * 改动只在下次启用时生效（模式与缓冲在建立链路时读取）。
 *
 * 交互：所有可点的行都有按压回弹 + ripple，选中用圆点弹跳强调，
 * 进页时整列自上而下逐条浮入（而不是瞬间出现）。
 */
public class SettingsActivity extends Activity {

    private static final int[] MODE_ROW = {R.id.row_mode_full, R.id.row_mode_bypass, R.id.row_mode_tone};
    private static final int[] MODE_DOT = {R.id.dot_mode_full, R.id.dot_mode_bypass, R.id.dot_mode_tone};
    private static final int[] MODE_VAL = {
            CaptureService.MODE_FULL, CaptureService.MODE_BYPASS, CaptureService.MODE_TONE};

    private Switch safeBuf;
    private SharedPreferences prefs;
    private int mode;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        App.mark("S0:create");
        Themes.apply(this);
        super.onCreate(b);
        App.mark("S1:layout");
        setContentView(R.layout.activity_settings);
        if (Themes.isPaper(this)) {
            TextView settingsTitle = findViewById(R.id.tv_settings_title);
            if (settingsTitle != null) {
                settingsTitle.setTypeface(Themes.cjkDisplay(this));
            }
        }
        App.mark("S2:views");
        Themes.fitColumn(this, R.id.content);
        Themes.fadeInIfNeeded(this);

        // 底部系统导航条避让：paddingBottom 每次按 inset 重算（固定基准 0，不累加）
        View scroll = findViewById(R.id.scroll);
        if (scroll != null) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                int bottom = Build.VERSION.SDK_INT >= 30
                        ? insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
                        : insets.getSystemWindowInsetBottom();
                v.setPadding(0, 0, 0, bottom);
                return insets;
            });
            scroll.requestApplyInsets();
        }

        prefs = getSharedPreferences("x176", MODE_PRIVATE);

        safeBuf = findViewById(R.id.cb_safebuf);
        safeBuf.setChecked(prefs.getBoolean("safebuf", false));
        safeBuf.setOnCheckedChangeListener((v, c) -> {
            prefs.edit().putBoolean("safebuf", c).apply();
            Motion.tickStrong(v);
        });

        mode = prefs.getInt("mode", CaptureService.MODE_FULL);
        for (int i = 0; i < MODE_ROW.length; i++) {
            final int idx = i;
            View row = findViewById(MODE_ROW[i]);
            Motion.pressable(row);
            row.setOnClickListener(v -> pickMode(idx));
        }
        paintModes(-1);

        View sbRow = findViewById(R.id.row_safebuf);
        Motion.pressable(sbRow);
        sbRow.setOnClickListener(v -> safeBuf.toggle());

        // 触感强度三选一
        final int[] hapticIds = {R.id.chip_haptic_light, R.id.chip_haptic_normal,
                R.id.chip_haptic_strong};
        int hlv = prefs.getInt("haptic_level", Haptics.NORMAL);
        for (int i = 0; i < hapticIds.length; i++) {
            final int level = i;
            View chip = findViewById(hapticIds[i]);
            Motion.pressable(chip);
            chip.setSelected(i == hlv);
            chip.setOnClickListener(v -> {
                prefs.edit().putInt("haptic_level", level).apply();
                for (int k = 0; k < hapticIds.length; k++) {
                    findViewById(hapticIds[k]).setSelected(k == level);
                }
                Motion.pop(v);
                Haptics.tap(v);      // 立即试听
            });
            desc(hapticIds[i], level == 0 ? R.string.haptic_light
                    : level == 2 ? R.string.haptic_strong : R.string.haptic_normal);
        }

        final Switch fps = findViewById(R.id.cb_show_fps);
        fps.setChecked(prefs.getBoolean("show_fps", false));
        fps.setOnCheckedChangeListener((v, c) -> {
            prefs.edit().putBoolean("show_fps", c).apply();
            Motion.tickStrong(v);
        });
        View fpsRow = findViewById(R.id.row_show_fps);
        Motion.pressable(fpsRow);
        fpsRow.setOnClickListener(v -> fps.toggle());

        final Switch pause = findViewById(R.id.cb_pause_unplug);
        pause.setChecked(prefs.getBoolean("pause_on_unplug", true));
        pause.setOnCheckedChangeListener((v, c) -> {
            prefs.edit().putBoolean("pause_on_unplug", c).apply();
            Motion.tickStrong(v);
        });
        View pauseRow = findViewById(R.id.row_pause_unplug);
        Motion.pressable(pauseRow);
        pauseRow.setOnClickListener(v -> pause.toggle());

        // ---- 一次性授权：DUMP + PROJECT_MEDIA（运行期不再依赖 Shizuku） ----
        final TextView authVal = findViewById(R.id.tv_auth_val);
        paintAuth(authVal);
        View authRow = findViewById(R.id.row_shizuku);
        Motion.pressable(authRow);
        authRow.setOnClickListener(v -> showAuth(authVal));
        desc(R.id.row_shizuku, R.string.auth_title);

        // ---- 切歌提速：通知使用权（用户自行授予，不需要 adb/root） ----
        final TextView mwVal = findViewById(R.id.tv_mediawatch_val);
        paintMediaWatch(mwVal);
        View mwRow = findViewById(R.id.row_mediawatch);
        Motion.pressable(mwRow);
        mwRow.setOnClickListener(v -> showMediaWatch(mwVal));
        desc(R.id.row_mediawatch, R.string.mediawatch_title);

        View night = findViewById(R.id.row_theme_night);
        View twilight = findViewById(R.id.row_theme_twilight);
        View book = findViewById(R.id.row_theme_book);
        View paper = findViewById(R.id.row_theme_paper);
        Motion.pressable(night);
        Motion.pressable(twilight);
        Motion.pressable(book);
        Motion.pressable(paper);
        night.setOnClickListener(v -> pickTheme(Themes.NIGHT));
        twilight.setOnClickListener(v -> pickTheme(Themes.TWILIGHT));
        book.setOnClickListener(v -> pickTheme(Themes.BOOK));
        paper.setOnClickListener(v -> pickTheme(Themes.PAPER));

        View back = findViewById(R.id.btn_back);
        Motion.pressable(back);
        back.setOnClickListener(v -> leave());

        TextView env = findViewById(R.id.tv_env);
        env.setText(envReport());

        View pmRow = findViewById(R.id.row_presets);
        if (pmRow != null) {
            Motion.pressable(pmRow);
            pmRow.setOnClickListener(v -> showPresets());
        }
        TextView aboutVal = findViewById(R.id.tv_about_val);
        aboutVal.setText(versionName());
        View about = findViewById(R.id.row_about);
        Motion.pressable(about);
        about.setOnClickListener(v -> showAbout());
        desc(R.id.row_about, R.string.about_title);
        desc(R.id.row_show_fps, R.string.show_fps);
        desc(R.id.cb_show_fps, R.string.show_fps);

        paintTheme();

        // 无障碍：可点行补 contentDescription（视觉上已有文案，读屏需要显式声明）
        desc(R.id.row_theme_night, R.string.theme_night);
        desc(R.id.row_theme_twilight, R.string.theme_twilight);
        desc(R.id.row_theme_book, R.string.theme_book);
        desc(R.id.row_theme_paper, R.string.theme_paper);
        desc(R.id.row_mode_full, R.string.mode_full);
        desc(R.id.row_mode_bypass, R.string.mode_bypass);
        desc(R.id.row_mode_tone, R.string.mode_tone);
        desc(R.id.row_safebuf, R.string.opt_safebuf_short);
        desc(R.id.cb_safebuf, R.string.opt_safebuf_short);
        desc(R.id.row_pause_unplug, R.string.pause_on_unplug);
        desc(R.id.cb_pause_unplug, R.string.pause_on_unplug);

        Motion.staggerIn((ViewGroup) findViewById(R.id.content));
    }

    private void paintAuth(TextView tv) {
        if (tv == null) return;
        String s = Auth.status(this);
        tv.setText(s.isEmpty() ? getString(R.string.auth_ready) : getString(R.string.auth_missing));
    }

    private void showAuth(TextView tv) {
        final String missing = Auth.status(this);
        if (missing.isEmpty()) {
            toast(getString(R.string.auth_done));
            return;
        }
        final String cmds = Auth.adbCommands(this);
        final String note = "用途：读取「谁在播放」以便静音原声，并让投屏授权免弹窗。"
                + "不读取音频内容以外的数据，也不上传任何内容。\n\n";
        String msg = note + (ShizukuCapture.ready()
                ? "当前缺少：" + missing + "\n\n可以直接用 Shizuku 授权，或在电脑上执行：\n\n"
                : getString(R.string.auth_need_shizuku) + "\n\n") + cmds;
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(R.string.auth_dialog_title)
                .setMessage(msg)
                .setNegativeButton(android.R.string.cancel, null);
        if (ShizukuCapture.ready()) {
            b.setPositiveButton(R.string.auth_grant, (d, w) -> grantAuth(tv));
        }
        b.setNeutralButton(R.string.auth_copy, (d, w) -> {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("x176", cmds));
            }
            toast("已复制");
        });
        b.show();
    }

    private void grantAuth(TextView tv) {
        toast("正在授权…");
        new Thread(() -> {
            final String why = Auth.grantViaShizuku(SettingsActivity.this);
            runOnUiThread(() -> {
                if (why.isEmpty()) {
                    toast(getString(R.string.auth_done));
                    Motion.tickStrong(findViewById(R.id.row_shizuku));
                } else {
                    toast(getString(R.string.auth_fail, why));
                }
                paintAuth(tv);
            });
        }, "x176-auth").start();
    }

    /** 通知使用权状态：用户能在系统设置里随时改，所以每次回到本页都重读。 */
    private void paintMediaWatch(TextView tv) {
        if (tv == null) return;
        tv.setText(MediaWatch.granted(this) ? R.string.mediawatch_on : R.string.mediawatch_off);
    }

    private void showMediaWatch(TextView tv) {
        if (MediaWatch.granted(this)) {
            // 已授权但可能还没绑定：说清楚，避免「授权了却没生效」的困惑
            toast(MediaWatch.connected()
                    ? "已开启：切歌时由播放器事件触发接管"
                    : "已授权，等待系统绑定（下次启用音频时自动连上）");
            paintMediaWatch(tv);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.mediawatch_title)
                .setMessage(R.string.mediawatch_need)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.mediawatch_go, (d, w) -> {
                    try {
                        startActivity(new Intent(
                                android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                    } catch (Throwable t) {
                        toast("无法打开设置页：" + t);
                    }
                })
                .show();
    }

    /** 返回：反向转场（设置页右滑出，主页从 -12dp 归位）。 */
    private void leave() {
        finish();
        if (Motion.reduceMotion(this)) {
            overridePendingTransition(0, 0);
        } else {
            overridePendingTransition(R.anim.x_push_right, R.anim.x_slide_out_right);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从系统设置返回时，通知使用权可能刚被授予或撤销
        paintMediaWatch(findViewById(R.id.tv_mediawatch_val));
    }

    @Override
    public void onBackPressed() {
        leave();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    private String themeName() {
        int t = Themes.current(this);
        return getString(t == Themes.PAPER ? R.string.theme_paper_name
                : (t == Themes.BOOK ? R.string.theme_book_name
                : (t == Themes.TWILIGHT ? R.string.theme_twilight_name : R.string.theme_night_name)));
    }

    /** 关于面板：版本/构建时间/ABI/主题/引擎，全部来自 PackageManager 与运行时。 */
    private void showAbout() {
        StringBuilder sb = new StringBuilder();
        try {
            android.content.pm.PackageInfo pi =
                    getPackageManager().getPackageInfo(getPackageName(), 0);
            sb.append("版本      ").append(pi.versionName)
                    .append(" (").append(pi.getLongVersionCode()).append(")\n");
            sb.append("构建时间  ").append(new java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(new java.util.Date(pi.lastUpdateTime))).append('\n');
        } catch (Throwable t) {
            sb.append("版本      读取失败：").append(t).append('\n');
        }
        String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?";
        sb.append("ABI       ").append(abi).append('\n');
        sb.append("主题      ").append(themeName()).append('\n');
        sb.append("引擎      ").append(Dsp.isLoaded() ? Dsp.version() : "未加载").append('\n');
        sb.append("引擎 ABI  ").append(abi);

        final android.app.Dialog d = new android.app.Dialog(this, Themes.sheetStyle(this));
        TextView tv = new TextView(this);
        int p = (int) (getResources().getDisplayMetrics().density * 20);
        tv.setPadding(p, p, p, p);
        tv.setText(sb.toString());
        tv.setTextSize(12f);
        tv.setTypeface(Themes.mono(this));
        Themes.tabular(tv);
        tv.setTextColor(Themes.color(this, R.attr.x_text_2));
        d.setContentView(tv);
        d.setCanceledOnTouchOutside(true);
        d.show();
    }

    // ---------------------------------------------------------------- 预设管理

    private void showPresets() {
        final PresetStore store = PresetStore.get(this);
        final java.util.List<PresetStore.Preset> list = store.list();
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            PresetStore.Preset p = list.get(i);
            items[i] = p.label() + (p.builtin ? "　内置" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.presets_manage)
                .setItems(items, (d, which) -> {
                    PresetStore.Preset p = list.get(which);
                    if (p.builtin) {
                        Haptics.reject(getWindow().getDecorView());
                        toast(getString(R.string.preset_builtin_locked));
                        return;
                    }
                    if (store.remove(p.name)) {
                        Haptics.settle(getWindow().getDecorView());
                        recreate();
                    } else {
                        Haptics.reject(getWindow().getDecorView());
                    }
                })
                .setPositiveButton(R.string.preset_reset, (d, w) -> confirmReset())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void confirmReset() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.preset_reset)
                .setMessage(R.string.preset_reset_confirm)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    PresetStore.get(this).resetDefaults();
                    Haptics.settle(getWindow().getDecorView());
                    recreate();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }
    private void desc(int id, int strRes) {
        View v = findViewById(id);
        if (v != null) v.setContentDescription(getString(strRes));
    }

    /** 选中某一项：写 prefs → 换底 → 圆点与勾选一起弹跳。 */
    private void pickMode(int idx) {
        if (mode == MODE_VAL[idx]) {
            Motion.pop(findViewById(MODE_DOT[idx]));
            return;
        }
        mode = MODE_VAL[idx];
        prefs.edit().putInt("mode", mode).apply();
        paintModes(idx);
        Motion.tick(findViewById(MODE_ROW[idx]));
    }

    /** pop 传 -1 表示只刷状态（进页时），不播动画。 */
    private void paintModes(int popIdx) {
        for (int i = 0; i < MODE_ROW.length; i++) {
            boolean on = MODE_VAL[i] == mode;
            findViewById(MODE_ROW[i]).setSelected(on);
            findViewById(MODE_DOT[i]).setSelected(on);
        }
        if (popIdx >= 0) Motion.pop(findViewById(MODE_DOT[popIdx]));
    }

    /** 换主题：先让勾选弹一下、再重建本页（重建太快会看不到反馈）。 */
    private void pickTheme(int theme) {
        if (Themes.current(this) == theme) return;
        Themes.set(this, theme);
        View tick = findViewById(theme == Themes.PAPER ? R.id.tick_paper
                : (theme == Themes.BOOK ? R.id.tick_book
                : (theme == Themes.TWILIGHT ? R.id.tick_twilight : R.id.tick_night)));
        Motion.pop(tick);
        Motion.tick(tick);
        ui.postDelayed(this::recreate, 150);
    }

    private void paintTheme() {
        int cur = Themes.current(this);
        paintTick(R.id.tick_night, cur == Themes.NIGHT);
        paintTick(R.id.tick_twilight, cur == Themes.TWILIGHT);
        paintTick(R.id.tick_book, cur == Themes.BOOK);
        paintTick(R.id.tick_paper, cur == Themes.PAPER);
        findViewById(R.id.row_theme_night).setSelected(cur == Themes.NIGHT);
        findViewById(R.id.row_theme_twilight).setSelected(cur == Themes.TWILIGHT);
        findViewById(R.id.row_theme_book).setSelected(cur == Themes.BOOK);
        findViewById(R.id.row_theme_paper).setSelected(cur == Themes.PAPER);
    }

    private void paintTick(int id, boolean on) {
        View v = findViewById(id);
        if (v != null) v.setBackgroundResource(on ? R.drawable.x_tick_on : R.drawable.x_tick);
    }

    private String envReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("device   : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("android  : ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("abi      : ").append(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?").append('\n');
        sb.append("out sr   : ").append(CaptureService.SAMPLE_RATE).append(" Hz\n");
        boolean sb2 = prefs.getBoolean("safebuf", false);
        sb.append("out frame: ").append(sb2 ? 1024 : 256).append(" frames\n");
        sb.append("engine   : ").append(Dsp.isLoaded() ? Dsp.version() : "NOT LOADED");
        if (Dsp.isLoaded()) sb.append("  mem=").append(Dsp.memSize());
        sb.append('\n');
        sb.append("dsp      : ").append(Dsp.isLoaded() ? "loaded (libx176core.so)" : Dsp.loadError());
        return sb.toString();
    }
}
