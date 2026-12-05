# A: 关于面板（设置页）+ Diag 公共方法
$D = 'c:\x176\android\app\src\com\x176\engine\Diag.java'
if (-not (Test-Path $D)) {
@'
package com.x176.engine;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

/** 诊断文本：主界面错误卡与设置页共用一份。 */
final class Diag {

    private Diag() {
    }

    static String text(Context c) {
        StringBuilder sb = new StringBuilder(2048);
        String ver = "?";
        try {
            ver = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        int t = Themes.current(c);
        String theme = t == Themes.MIST ? "晨雾" : (t == Themes.TWILIGHT ? "暮光紫" : "夜色紫");
        sb.append("X176 diag\n");
        sb.append("version  ").append(ver).append('\n');
        sb.append("package  ").append(c.getPackageName()).append('\n');
        sb.append("theme    ").append(theme).append('\n');
        sb.append("abi      ").append(android.os.Build.SUPPORTED_ABIS[0]).append('\n');
        sb.append("exit     ").append(CaptureService.exitReason).append('\n');
        sb.append("engine   ").append(Dsp.isLoaded() ? Dsp.version() : "未加载");
        return sb.toString();
    }

    static boolean copy(Context c) {
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return false;
            cm.setPrimaryClip(ClipData.newPlainText("X176", text(c)));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
'@ | Set-Content -Path $D -Encoding UTF8
}

$L = 'c:\x176\android\app\res\layout\activity_settings.xml'
$t = [IO.File]::ReadAllText($L, [Text.Encoding]::UTF8)
if (-not $t.Contains('card_about_info')) {
    $block = @'
            <!-- ══════════ 组 5 · 关于 X176 ══════════ -->
            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:layout_marginTop="18dp"
                android:text="@string/about_group"
                android:textAppearance="@style/X.Text.Section" />

            <LinearLayout
                android:id="@+id/card_about_info"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:layout_marginTop="10dp"
                android:background="@drawable/x_card_glass"
                android:elevation="@dimen/x_el_2"
                android:orientation="vertical"
                android:padding="16dp">

                <TextView
                    android:id="@+id/tv_about_info"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:textAppearance="@style/X.Text.Mono" />

                <LinearLayout
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:layout_marginTop="12dp"
                    android:orientation="horizontal">

                    <TextView
                        android:id="@+id/btn_about_copy"
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_weight="1"
                        android:background="@drawable/x_chip"
                        android:clickable="true"
                        android:contentDescription="@string/about_copy"
                        android:focusable="true"
                        android:gravity="center"
                        android:minHeight="@dimen/x_hit_min"
                        android:paddingTop="12dp"
                        android:paddingBottom="12dp"
                        android:text="@string/about_copy"
                        android:textColor="@color/x_chip_text"
                        android:textSize="@dimen/x_ts_meta" />

                    <TextView
                        android:id="@+id/btn_about_crash"
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_marginStart="8dp"
                        android:layout_weight="1"
                        android:background="@drawable/x_chip"
                        android:clickable="true"
                        android:contentDescription="@string/about_crash"
                        android:focusable="true"
                        android:gravity="center"
                        android:minHeight="@dimen/x_hit_min"
                        android:paddingTop="12dp"
                        android:paddingBottom="12dp"
                        android:text="@string/about_crash"
                        android:textColor="@color/x_chip_text"
                        android:textSize="@dimen/x_ts_meta" />
                </LinearLayout>

                <TextView
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:layout_marginTop="12dp"
                    android:text="@string/about_footer"
                    android:textColor="?attr/x_text_3"
                    android:textSize="@dimen/x_ts_hint" />
            </LinearLayout>

'@ -replace "`r`n", "`n"
    $t = $t.Replace('            <!-- 关于 -->', $block + '            <!-- 关于 -->')
    [IO.File]::WriteAllText($L, $t, (New-Object Text.UTF8Encoding($false)))
    'LAYOUT OK'
} else { 'LAYOUT SKIP' }

$S = 'c:\x176\android\app\res\values\strings.xml'
$st = [IO.File]::ReadAllText($S, [Text.Encoding]::UTF8)
if (-not $st.Contains('about_group')) {
    $add = '    <string name="about_group">关于 X176</string>' + "`n" +
           '    <string name="about_copy">复制诊断</string>' + "`n" +
           '    <string name="about_crash">上次异常</string>' + "`n" +
           '    <string name="about_crash_none">无</string>' + "`n" +
           '    <string name="about_delete">删除记录</string>' + "`n" +
           '    <string name="about_footer">X176 · 本地处理，不上传任何音频与设备信息</string>' + "`n"
    $st = $st.Replace('</resources>', $add + '</resources>')
    [IO.File]::WriteAllText($S, $st, (New-Object Text.UTF8Encoding($false)))
    'STRINGS OK'
} else { 'STRINGS SKIP' }

$SP = 'c:\x176\android\app\src\com\x176\engine\SettingsActivity.java'
$c = [IO.File]::ReadAllText($SP, [Text.Encoding]::UTF8)
if (-not $c.Contains('fillAbout')) {
    $code = @'
    // ---------------------------------------------------------------- 关于面板

    private void fillAbout() {
        android.widget.TextView info = findViewById(R.id.tv_about_info);
        if (info != null) info.setText(aboutText());

        View copy = findViewById(R.id.btn_about_copy);
        if (copy != null) {
            Motion.pressable(copy);
            copy.setOnClickListener(v -> {
                Diag.copy(this);
                Haptics.settle(v);
                android.widget.Toast.makeText(this, R.string.diag_copied,
                        android.widget.Toast.LENGTH_SHORT).show();
            });
        }

        View crash = findViewById(R.id.btn_about_crash);
        if (crash != null) {
            Motion.pressable(crash);
            crash.setOnClickListener(v -> openCrash());
        }
    }

    private String aboutText() {
        StringBuilder sb = new StringBuilder(512);
        String ver = "?", pkg = getPackageName();
        int cntB = 0, cntC = 0, reports = 0, snaps = 0;
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(pkg, 0);
            ver = pi.versionName;
        } catch (Throwable ignored) {
        }
        try {
            for (PresetStore.Preset p : PresetStore.get(this).list()) {
                if (p.builtin) cntB++; else cntC++;
            }
        } catch (Throwable ignored) {
        }
        reports = countFiles("reports", ".json") + countFiles("reports", ".md");
        snaps = countFiles("snapshots", ".png");
        int theme = Themes.current(this);
        String themeName = theme == Themes.MIST ? getString(R.string.theme_mist_name)
                : (theme == Themes.TWILIGHT ? getString(R.string.theme_twilight_name)
                : getString(R.string.theme_night_name));
        int hl = prefs.getInt("haptic_level", Haptics.NORMAL);
        String hapticName = getString(hl == 0 ? R.string.haptic_light
                : (hl == 2 ? R.string.haptic_strong : R.string.haptic_normal));

        sb.append("版本　　").append(ver).append('\n');
        sb.append("包名　　").append(pkg).append('\n');
        sb.append("SDK　　 ").append(android.os.Build.VERSION.SDK_INT)
                .append("（min 26 / target 35）").append('\n');
        sb.append("主题　　").append(themeName).append('\n');
        sb.append("触感　　").append(hapticName).append('\n');
        sb.append("预设　　内置 ").append(cntB).append(" · 自定义 ").append(cntC).append('\n');
        sb.append("报告　　").append(reports).append(" · 快照 ").append(snaps).append('\n');
        sb.append("上次异常 ").append(hasCrash() ? "有记录" : getString(R.string.about_crash_none));
        return sb.toString();
    }

    private int countFiles(String dir, String ext) {
        java.io.File d = new java.io.File(getCacheDir(), dir);
        java.io.File[] fs = d.listFiles((f, n) -> n.endsWith(ext));
        return fs == null ? 0 : fs.length;
    }

    private boolean hasCrash() {
        return new java.io.File(getFilesDir(), "last_crash.txt").exists();
    }

    private void openCrash() {
        final java.io.File f = new java.io.File(getFilesDir(), "last_crash.txt");
        if (!f.exists()) {
            android.widget.Toast.makeText(this, R.string.about_crash_none,
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        String body;
        try {
            byte[] b = new byte[(int) Math.min(65536, f.length())];
            try (java.io.FileInputStream is = new java.io.FileInputStream(f)) {
                int off = 0;
                while (off < b.length) {
                    int n = is.read(b, off, b.length - off);
                    if (n <= 0) break;
                    off += n;
                }
            }
            body = new String(b, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            body = String.valueOf(t);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.about_crash)
                .setMessage(body)
                .setPositiveButton(R.string.about_delete, (d, w) -> {
                    f.delete();
                    fillAbout();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

'@ -replace "`r`n", "`n"
    $c = $c.Replace('    // ---------------------------------------------------------------- 预设管理', $code + '    // ---------------------------------------------------------------- 预设管理')
    $c = $c.Replace('        TextView aboutVal = findViewById(R.id.tv_about_val);', '        fillAbout();' + "`n" + '        TextView aboutVal = findViewById(R.id.tv_about_val);')
    [IO.File]::WriteAllText($SP, $c, (New-Object Text.UTF8Encoding($false)))
    'SETTINGS OK'
} else { 'SETTINGS SKIP' }
