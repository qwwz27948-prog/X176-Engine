package com.x176.engine;

import android.app.Application;
import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 崩溃现场记录。attachBaseContext 比任何 ContentProvider 都早，
 * 所以连 Shizuku Provider 初始化阶段的崩溃也能抓到。
 */
public class App extends Application {

    /** 启动面包屑：崩溃栈里带上最后到达的环节，定位"一开就闪退"。 */
    public static volatile String STEP = "init";

    public static void mark(String s) {
        STEP = s;
    }

    /** 崩溃落盘：时间 / 版本 / 异常类 / 完整栈，最大 64KB，随后交回系统默认处理。 */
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
                        + "device  " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + "\n"
                        + "android " + android.os.Build.VERSION.RELEASE
                        + " (API " + android.os.Build.VERSION.SDK_INT + ")\n"
                        + "abi     " + (android.os.Build.SUPPORTED_ABIS.length > 0
                                ? android.os.Build.SUPPORTED_ABIS[0] : "?") + "\n"
                        + "thread  " + t.getName() + "\n"
                        + "class   " + e.getClass().getName() + "\n\n"
                        + sw.toString();
                if (text.length() > 65536) text = text.substring(0, 65536);
                java.io.File f = new java.io.File(getFilesDir(), "last_crash.txt");
                try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) {
                    os.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                dump(getApplicationContext(), t, e);
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }


    @Override
    public void onCreate() {
        super.onCreate();
        // 旧的 REMOTE_SUBMIX 模式在本机被 AudioFlinger 拒绝，UI 已移除；
        // 清掉历史开关，避免升级用户卡在一条起不来的路径上。
        getSharedPreferences("x176", MODE_PRIVATE).edit()
                .putBoolean("shizuku_mode", false).apply();
        // 会话枚举后端在这里定一次：DUMP 授权到位就走裸 binder，
        // 否则才回退 Shizuku。选路本身不做 I/O，失败会在真正 poll 时暴露。
        SessionSource.init(this);
    }


    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        installCrashHandler();
    }

    private static void dump(Context ctx, Thread t, Throwable e) {
        StringWriter sw = new StringWriter();
        sw.write("time   : " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + "\n");
        sw.write("thread : " + t.getName() + "\n");
        sw.write("step   : " + STEP + "\n");
        sw.write("device : " + Build.MANUFACTURER + " " + Build.MODEL
                + "  API " + Build.VERSION.SDK_INT + "\n\n");
        e.printStackTrace(new PrintWriter(sw));
        String text = sw.toString();

        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir != null) {
                try (FileOutputStream f = new FileOutputStream(new File(dir, "crash.txt"))) {
                    f.write(text.getBytes(StandardCharsets.UTF_8));
                    f.getFD().sync();
                }
            }
        } catch (Throwable ignored) {
        }

        // 「下载」里的崩溃副本同样走同名覆盖，避免每次崩溃堆一份 (1)(2)
        try {
            DownloadsIo.save(ctx, "x176_crash.txt", text);
        } catch (Throwable ignored) {
        }
    }
}
