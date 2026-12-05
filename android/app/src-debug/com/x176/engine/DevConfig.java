package com.x176.engine;

import android.app.Activity;

/**
 * 调试通道的构建期开关（dev 版本）。
 *
 * <p>{@code build_m2.ps1 -Dev} 时 {@code src/DevConfig.java} 被排除，本文件参与编译，
 * 于是所有 {@code if (DevConfig.ON)} 都是常量 true，DevTap 与 DevChannel 才真正接线。
 * release 构建不会编译本目录，调试类与命令文件名不会进 dex。
 */
final class DevConfig {

    static final boolean ON = true;

    private DevConfig() {
    }
}
