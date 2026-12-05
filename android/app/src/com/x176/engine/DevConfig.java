package com.x176.engine;

/**
 * 调试通道的构建期开关。
 *
 * <p>这是 release 版本：{@code ON=false}。dev 构建（{@code build_m2.ps1 -Dev}）用
 * {@code src-debug} 里的同名常量 {@code true} 替换本文件，整包只编译其中一份。
 *
 * <p>为什么用「编译期常量」而不是运行时读配置：javac 会把 {@code static final boolean}
 * 常量折叠到调用点，release 里 {@code if (DevConfig.ON) DevTap.xxx()} 是一个永不进入的
 * 分支，音频线程不会多一次方法调用；调试通道的类与字符串也从源头没被编译进来。
 */
final class DevConfig {

    static final boolean ON = false;

    private DevConfig() {
    }
}
