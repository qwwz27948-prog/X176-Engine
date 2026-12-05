package com.x176.engine;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;

/**
 * 一次性持久授权：让应用在「以后完全不开 Shizuku」的情况下仍能读播放会话、
 * 静默重建投屏 token。
 *
 * <p>两条状态都写进系统数据库，重启后仍有效：
 * <ul>
 *   <li>{@code pm grant <pkg> android.permission.DUMP} → packages.xml</li>
 *   <li>{@code appops set <pkg> PROJECT_MEDIA allow} → appops.xml</li>
 * </ul>
 *
 * <p>这不是运行期权限：授完就可以卸载 Shizuku。也正因如此，必须在应用内明示用途。
 */
final class Auth {

    static final String DUMP = "android.permission.DUMP";

    private Auth() {
    }

    static boolean dumpGranted(Context c) {
        try {
            return c.checkSelfPermission(DUMP) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean projectMediaAllowed(Context c) {
        if (Build.VERSION.SDK_INT < 29) return false;
        try {
            AppOpsManager am = (AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            if (am == null) return false;
            // 常量名在部分 SDK 里不可见，直接写 appops 名称，语义完全一致
            int mode = am.unsafeCheckOpNoThrow(
                    "android:project_media", Process.myUid(), c.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean ready(Context c) {
        return dumpGranted(c) && projectMediaAllowed(c);
    }

    /** @return 空串 = 已就绪；否则是面向用户的一句话 */
    static String status(Context c) {
        boolean d = dumpGranted(c);
        boolean p = projectMediaAllowed(c);
        if (d && p) return "";
        StringBuilder sb = new StringBuilder();
        if (!d) sb.append("缺少 DUMP");
        if (!p) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append("缺少 PROJECT_MEDIA");
        }
        return sb.toString();
    }

    /** 通过 Shizuku 的 shell 身份代跑两条命令，并回读校验。 */
    static String grantViaShizuku(Context c) {
        if (!ShizukuCapture.ready()) return "Shizuku 未运行或未授权";
        String pkg = c.getPackageName();
        try {
            AudioSessions.run("pm grant " + pkg + " " + DUMP
                    + "; appops set " + pkg + " PROJECT_MEDIA allow");
        } catch (Throwable t) {
            return "执行失败：" + t;
        }
        // 回读：ColorOS 可能静默拒绝，不能只看命令返回
        for (int i = 0; i < 6 && !ready(c); i++) {
            try {
                Thread.sleep(120);
            } catch (InterruptedException ignored) {
            }
        }
        String s = status(c);
        return s.isEmpty() ? "" : "系统未放行（" + s + "）";
    }

    static String adbCommands(Context c) {
        String pkg = c.getPackageName();
        return "adb shell pm grant " + pkg + " " + DUMP + "\n"
                + "adb shell appops set " + pkg + " PROJECT_MEDIA allow";
    }
}
