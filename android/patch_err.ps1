# B: 错误态卡片 + C: 崩溃自愈
$L = 'c:\x176\android\app\res\layout\activity_main.xml'
$t = [IO.File]::ReadAllText($L, [Text.Encoding]::UTF8)

$card = @'
            <!-- ══════════ 错误态卡片 ══════════ -->
            <LinearLayout
                android:id="@+id/card_error"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:layout_marginTop="12dp"
                android:background="@drawable/x_card_glass"
                android:elevation="@dimen/x_el_2"
                android:orientation="vertical"
                android:padding="16dp"
                android:visibility="gone">

                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/err_title"
                    android:textColor="@color/x_danger"
                    android:textSize="@dimen/x_ts_label"
                    android:textStyle="bold" />

                <TextView
                    android:id="@+id/tv_err_reason"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:layout_marginTop="8dp"
                    android:ellipsize="end"
                    android:maxLines="2"
                    android:textColor="?attr/x_text_2"
                    android:textSize="@dimen/x_ts_hint" />

                <LinearLayout
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:layout_marginTop="8dp"
                    android:orientation="horizontal">

                    <TextView
                        android:id="@+id/btn_err_retry"
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_weight="1"
                        android:background="@drawable/x_chip"
                        android:clickable="true"
                        android:contentDescription="@string/err_retry"
                        android:focusable="true"
                        android:gravity="center"
                        android:minHeight="@dimen/x_hit_min"
                        android:paddingTop="12dp"
                        android:paddingBottom="12dp"
                        android:text="@string/err_retry"
                        android:textColor="@color/x_chip_text"
                        android:textSize="@dimen/x_ts_meta" />

                    <TextView
                        android:id="@+id/btn_err_copy"
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_marginStart="8dp"
                        android:layout_weight="1"
                        android:background="@drawable/x_chip"
                        android:clickable="true"
                        android:contentDescription="@string/err_copy"
                        android:focusable="true"
                        android:gravity="center"
                        android:minHeight="@dimen/x_hit_min"
                        android:paddingTop="12dp"
                        android:paddingBottom="12dp"
                        android:text="@string/err_copy"
                        android:textColor="@color/x_chip_text"
                        android:textSize="@dimen/x_ts_meta" />
                </LinearLayout>
            </LinearLayout>

'@ -replace "`r`n", "`n"

$anchor = '            <!-- ══════════ 脚本卡（可展开） ══════════ -->'
if (-not $t.Contains('card_error') -and $t.Contains($anchor)) {
    $t = $t.Replace($anchor, $card + $anchor)
    [IO.File]::WriteAllText($L, $t, (New-Object Text.UTF8Encoding($false)))
    'LAYOUT OK'
} else { 'LAYOUT SKIP' }

# strings
$S = 'c:\x176\android\app\res\values\strings.xml'
$st = [IO.File]::ReadAllText($S, [Text.Encoding]::UTF8)
if (-not $st.Contains('err_title')) {
    $add = '    <string name="err_title">运行异常</string>' + "`n" +
           '    <string name="err_retry">重试</string>' + "`n" +
           '    <string name="err_copy">复制诊断</string>' + "`n" +
           '    <string name="diag_copied">诊断已复制</string>' + "`n" +
           '    <string name="crash_found">上次启动异常 · 已记录</string>' + "`n"
    $st = $st.Replace('</resources>', $add + '</resources>')
    [IO.File]::WriteAllText($S, $st, (New-Object Text.UTF8Encoding($false)))
    'STRINGS OK'
} else { 'STRINGS SKIP' }

# MainActivity: 卡片控制 + 诊断复制 + 崩溃提示
$mp = 'c:\x176\android\app\src\com\x176\engine\MainActivity.java'
$m = [IO.File]::ReadAllText($mp, [Text.Encoding]::UTF8)

if (-not $m.Contains('showErrorCard')) {
    $m = $m.Replace('        holdRing = findViewById(R.id.hold_ring);',
        '        findViewById(R.id.btn_err_retry).setOnClickListener(v -> {' + "`n" +
        '            hideErrorCard();' + "`n" +
        '            beginStart();' + "`n" +
        '        });' + "`n" +
        '        findViewById(R.id.btn_err_copy).setOnClickListener(v -> copyDiag());' + "`n" +
        '        crashNotice();' + "`n" +
        '        holdRing = findViewById(R.id.hold_ring);')

    $methods = @'
    // ---------------------------------------------------------------- 错误态卡片

    private boolean errShown;

    private void showErrorCard(String reason) {
        View card = findViewById(R.id.card_error);
        if (card == null || errShown) return;
        errShown = true;
        android.widget.TextView tv = findViewById(R.id.tv_err_reason);
        if (tv != null) tv.setText(reason);
        card.setVisibility(android.view.View.VISIBLE);
        card.animate().cancel();
        card.setAlpha(0f);
        card.animate().alpha(1f).setDuration(d(240)).start();
        Haptics.reject(card);
    }

    private void hideErrorCard() {
        View card = findViewById(R.id.card_error);
        if (card == null || !errShown) return;
        errShown = false;
        card.animate().cancel();
        card.animate().alpha(0f).setDuration(d(200))
                .withEndAction(() -> card.setVisibility(android.view.View.GONE)).start();
    }

    /** 诊断文本：自检结果 + 版本 + 主题 + ABI，直接进剪贴板。 */
    private void copyDiag() {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("X176 diag\n");
        sb.append("version   ").append(appVersion).append('\n');
        sb.append("theme     ").append(themeNameForReport()).append('\n');
        sb.append("abi       ").append(android.os.Build.SUPPORTED_ABIS[0]).append('\n');
        sb.append("exit      ").append(CaptureService.exitReason).append('\n');
        if (tvStats != null) sb.append(tvStats.getText()).append('\n');
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("X176", sb.toString()));
            heroPill.setText(R.string.diag_copied);
            Haptics.settle(findViewById(R.id.btn_err_copy));
        } catch (Throwable t) {
            Haptics.reject(findViewById(R.id.btn_err_copy));
        }
        ui.postDelayed(() -> heroPill.setText(versionTag()), 2000);
    }

    /** 上次崩溃留下文件 → 提示一次。 */
    private void crashNotice() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "last_crash.txt");
            if (!f.exists()) return;
            heroPill.setText(R.string.crash_found);
            ui.postDelayed(() -> heroPill.setText(versionTag()), 3000);
        } catch (Throwable ignored) {
        }
    }

'@ -replace "`r`n", "`n"
    $m = $m.Replace('    // ---------------------------------------------------------------- 配置导入导出', $methods + '    // ---------------------------------------------------------------- 配置导入导出')
    [IO.File]::WriteAllText($mp, $m, (New-Object Text.UTF8Encoding($false)))
    'MAIN OK'
} else { 'MAIN SKIP' }

# App.java: 未捕获异常落盘
$ap = 'c:\x176\android\app\src\com\x176\engine\App.java'
$a = [IO.File]::ReadAllText($ap, [Text.Encoding]::UTF8)
if (-not $a.Contains('last_crash.txt')) {
    $body = @'

    /** 崩溃落盘：时间/版本/异常类/完整栈，最多 64KB，随后交回系统默认处理。 */
    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                String ver = "?";
                try {
                    ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
                } catch (Throwable ignored) {
                }
                String text = "time    " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                        java.util.Locale.US).format(new java.util.Date()) + "\n"
                        + "version " + ver + "\n"
                        + "thread  " + t.getName() + "\n"
                        + "class   " + e.getClass().getName() + "\n\n"
                        + sw.toString();
                if (text.length() > 65536) text = text.substring(0, 65536);
                java.io.File f = new java.io.File(getFilesDir(), "last_crash.txt");
                try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) {
                    os.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

'@ -replace "`r`n", "`n"
    $i = $a.IndexOf('public void onCreate()')
    if ($i -lt 0) { $a = $a.Replace('class App extends Application {', 'class App extends Application {' + "`n" + $body) }
    else {
        $b = $a.IndexOf('{', $i)
        $a = $a.Substring(0, $b + 1) + "`n        installCrashHandler();" + $a.Substring($b + 1)
        $a = $a.Replace('class App extends Application {', 'class App extends Application {' + "`n" + $body)
    }
    [IO.File]::WriteAllText($ap, $a, (New-Object Text.UTF8Encoding($false)))
    'APP OK'
} else { 'APP SKIP' }
