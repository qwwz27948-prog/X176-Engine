package com.x176.engine;

import android.content.Context;
import android.os.SystemClock;

import java.util.Collections;
import java.util.List;

/**
 * 会话枚举后端的选取与降级。
 *
 * <p>优先级：裸 binder dump（需要一次性 DUMP 授权，运行期零 Shizuku） &gt;
 * Shizuku 轮询（旧路径，运行期强依赖 Shizuku） &gt; 无。
 *
 * <p>30 秒重探一次：授权是持久状态，但用户可能用 appops 撤销；Shizuku 也可能
 * 在熄屏后重新上线。重探本身不做 I/O，只在真正 poll 时才会失败。
 */
final class SessionSource {

    interface Backend {
        String id();

        List<AudioSessions.S> started() throws Exception;
    }

    private static Context app;
    private static volatile Backend current;
    private static volatile long pickedAt;
    private static volatile String lastError = "";
    private static volatile String lastStats = "";

    private SessionSource() {
    }

    static synchronized void init(Context c) {
        app = c == null ? null : c.getApplicationContext();
        current = null;
        pickedAt = 0;
    }

    static Backend get() {
        long now = SystemClock.uptimeMillis();
        Backend b = current;
        if (b != null && now - pickedAt < 30_000) return b;
        synchronized (SessionSource.class) {
            if (current == null || now - pickedAt >= 30_000) refreshLocked();
            return current;
        }
    }

    static boolean hasBackend() {
        return get() != null;
    }

    static String describe() {
        Backend b = get();
        return b == null ? "none" : b.id();
    }

    static String lastError() {
        return lastError;
    }

    static String lastStats() {
        return lastStats;
    }

    /** 供探针/调试通道使用：强制重新选一次，并原样跑一次枚举。 */
    static synchronized String probe() {
        refreshLocked();
        Backend b = current;
        if (b == null) return "backend=none err=" + lastError;
        long t0 = SystemClock.uptimeMillis();
        try {
            List<AudioSessions.S> list = b.started();
            return "backend=" + b.id() + " count=" + list.size()
                    + " elapsedMs=" + (SystemClock.uptimeMillis() - t0)
                    + " stats=" + lastStats;
        } catch (Throwable t) {
            return "backend=" + b.id() + " FAIL " + t
                    + " elapsedMs=" + (SystemClock.uptimeMillis() - t0);
        }
    }

    private static void refreshLocked() {
        pickedAt = SystemClock.uptimeMillis();
        lastError = "";
        if (app != null && Auth.dumpGranted(app)) {
            current = new DumpBackend();
            return;
        }
        if (ShizukuCapture.ready()) {
            current = new ShizukuBackend();
            return;
        }
        current = null;
    }

    // ------------------------------------------------------------------ 实现

    private static final class DumpBackend implements Backend {
        @Override
        public String id() {
            return "binder-audio";
        }

        @Override
        public List<AudioSessions.S> started() throws Exception {
            Exception last = null;
            for (String service : new String[]{"audio", "media.audio_policy"}) {
                long t0 = SystemClock.uptimeMillis();
                try {
                    String text = DumpPipe.dump(service, 400);
                    long ms = SystemClock.uptimeMillis() - t0;
                    if (text == null || text.length() < 200) {
                        last = new IllegalStateException(service + " dump too short: "
                                + (text == null ? -1 : text.length()));
                        continue;
                    }
                    if (text.contains("Permission Denial") || text.contains("permission denial")) {
                        throw new SecurityException(service + " DUMP denied");
                    }
                    SessionParser.Result r = SessionParser.parse(text);
                    lastStats = service + " bytes=" + text.length() + " ms=" + ms + " " + r.summary();
                    if (r.configs > 0 && r.matched == 0) {
                        // 格式变了：宁可报错让上层进入降级，也不要静默双声
                        throw new IllegalStateException("parse mismatch: " + r.mismatch);
                    }
                    lastError = "";
                    return r.list;
                } catch (Exception e) {
                    last = e;
                    lastError = service + ": " + e;
                }
            }
            // DUMP 拿到了但本 ROM 的 binder 通路不可用：如果 Shizuku 还在，先用它兜底，
            // 不让「一次平台差异」直接把静音打成全失效。
            if (ShizukuCapture.ready()) {
                lastError = "binder failed, fallback shizuku: " + last;
                return new ShizukuBackend().started();
            }
            if (last != null) throw last;
            return Collections.emptyList();
        }
    }

    private static final class ShizukuBackend implements Backend {
        @Override
        public String id() {
            return "shizuku";
        }

        @Override
        public List<AudioSessions.S> started() throws Exception {
            long t0 = SystemClock.uptimeMillis();
            String out = AudioSessions.shell("dumpsys audio | grep AudioPlaybackConfiguration");
            SessionParser.Result r = SessionParser.parse(out);
            lastStats = "shizuku bytes=" + (out == null ? 0 : out.length())
                    + " ms=" + (SystemClock.uptimeMillis() - t0) + " " + r.summary();
            lastError = "";
            return r.list;
        }
    }
}
