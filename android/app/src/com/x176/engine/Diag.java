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
        String theme = t == Themes.PAPER ? "纸页"
                : (t == Themes.BOOK ? "书页工程" : (t == Themes.TWILIGHT ? "暮光" : "夜色"));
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
