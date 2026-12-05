package com.x176.engine;

import android.app.Activity;

/**
 * 调试通道的宿主入口（release 空实现）。
 *
 * <p>dev 构建用 {@code src-debug} 里的同名类替换本文件；本文件不引用任何调试类，
 * 所以 release dex 里既没有 DevChannel，也没有它的命令文件名。
 *
 * <p>权限边界：这里只留三个点 —— 应用启动、调参面板松手、调参面板应用完成。
 * 真正的通道逻辑全部在 src-debug，由构建期决定是否编译。
 */
final class DevBridge {

    private DevBridge() {
    }

    /** 应用启动时调用一次（MainActivity 只加这一处 wiring）。 */
    static void start(Activity act) {
    }

    /** 面板滑条松手：给 B1 的「真实触摸」那一半留时间戳。 */
    static void uiRelease(String script, int count) {
    }

    /** 面板自动应用完成：给 B1 的「应用耗时」那一半留时间戳。 */
    static void uiApplied(String script, int count, long transpileMs) {
    }

    /** 音频线程在块边界真正换链（此时才可听见）；release 空实现。 */
    static void scriptMounted(String name, int count) {
    }
}
