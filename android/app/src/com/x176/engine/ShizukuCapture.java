package com.x176.engine;

import android.content.Context;
import android.content.pm.PackageManager;

/**
 * Shizuku 依赖运行（#7）的授权侧。
 *
 * <p>目标取音方式与 Rootless JamesDSP 一致：不申请投屏授权，而是让 App 自己打开
 * {@code REMOTE_SUBMIX}（整机输出的混音回读）。系统对这条通路只卡一个 AppOps：
 * {@code RECORD_AUDIO_OUTPUT}。它默认是 ignore，普通 App 无法自行申请，
 * 但 Shizuku 拿到的 shell 身份可以做 {@code appops set <pkg> RECORD_AUDIO_OUTPUT allow}。
 *
 * <p>注意：放行后依然需要 App 处于前台服务状态（本应用本来就有前台服务），
 * 否则部分 ROM 的 AppOps 校验会按 foreground 规则拒绝。
 */
final class ShizukuCapture {

    static final int REQ = 4821;

    private ShizukuCapture() {
    }

    /** Shizuku 进程在跑（不代表已授权）。 */
    static boolean running() {
        try {
            return rikka.shizuku.Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 已连接且本应用已获授权。 */
    static boolean ready() {
        try {
            return rikka.shizuku.Shizuku.pingBinder()
                    && rikka.shizuku.Shizuku.checkSelfPermission()
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 唤起 Shizuku 授权弹窗（异步，结果在 onRequestPermissionsResult 里）。 */
    static void request() {
        try {
            rikka.shizuku.Shizuku.requestPermission(REQ);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 启动前探测：这条通路在本机到底能不能用。
     *
     * <p>放行 AppOps 只是第一步，真正决定成败的是 AudioFlinger 肯不肯建
     * REMOTE_SUBMIX 录音轨。本机 ColorOS 12（Android 12）就是直接拒绝
     * （createRecord_l status -1），所以必须在点「启用」之前先试一次，
     * 失败就把开关关掉并改用投屏采集，而不是让用户收一句「启动失败」。
     *
     * @return 空串 = 可用；否则是面向用户的一句话原因
     */
    static String probe(Context ctx) {
        if (!running()) return "Shizuku 服务未运行";
        if (!ready()) return "Shizuku 未授权本应用";
        String auth = prepare(ctx);
        if (!auth.isEmpty()) return auth;
        android.media.AudioRecord r = null;
        try {
            r = new android.media.AudioRecord.Builder()
                    .setAudioSource(android.media.MediaRecorder.AudioSource.REMOTE_SUBMIX)
                    .setAudioFormat(new android.media.AudioFormat.Builder()
                            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(CaptureService.SAMPLE_RATE)
                            .setChannelMask(android.media.AudioFormat.CHANNEL_IN_STEREO)
                            .build())
                    .setBufferSizeInBytes(8192)
                    .build();
            if (r.getState() != android.media.AudioRecord.STATE_INITIALIZED) {
                return "本机系统不允许系统混音采集（REMOTE_SUBMIX 建轨被拒）";
            }
            return "";
        } catch (Throwable t) {
            return "系统混音采集不可用：" + t;
        } finally {
            if (r != null) {
                try {
                    r.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 让 shell 放行本应用的 RECORD_AUDIO_OUTPUT，并回读确认。
     *
     * @return 空串表示成功；否则为面向用户/日志的失败原因
     */
    static String prepare(Context ctx) {
        if (!running()) return "Shizuku 服务未运行";
        if (!ready()) return "Shizuku 未授权本应用";
        try {
            String pkg = ctx.getPackageName();
            String out = AudioSessions.run(
                    "appops set " + pkg + " RECORD_AUDIO_OUTPUT allow; "
                            + "appops get " + pkg + " RECORD_AUDIO_OUTPUT");
            String s = out == null ? "" : out.trim();
            if (s.contains("allow")) return "";
            return "系统未按预期放行（" + (s.isEmpty() ? "无回执" : s) + "）";
        } catch (Throwable t) {
            return "执行 appops 失败：" + t;
        }
    }
}
