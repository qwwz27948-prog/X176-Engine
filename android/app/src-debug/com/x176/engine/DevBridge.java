package com.x176.engine;

import android.app.Activity;

/** 调试通道宿主入口（dev 版本）：把三个点转给 DevChannel。 */
final class DevBridge {

    private DevBridge() {
    }

    static void start(Activity act) {
        DevChannel.start(act);
    }

    static void uiRelease(String script, int count) {
        DevChannel.uiEvent("param_release", script, count, 0L);
    }

    static void uiApplied(String script, int count, long transpileMs) {
        DevChannel.uiEvent("params_applied", script, count, transpileMs);
    }

    static void scriptMounted(String name, int count) {
        DevChannel.scriptMounted(name, count);
    }
}
