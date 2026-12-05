package com.x176.engine;

import android.os.ParcelFileDescriptor;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通过 Shizuku（shell 身份）读 dumpsys audio，找出"正在播放"的音频会话。
 *
 * 实测格式（OPPO / Android 12）：
 *   AudioPlaybackConfiguration piid:48103 deviceId:3 type:android.media.AudioTrack
 *     u/pid:13215/8707 state:started attr:... usage=USAGE_MEDIA ... sessionId:60313
 *
 * 公开 API（AudioManager.getActivePlaybackConfigurations）只能看到自己的，
 * 所以必须走 shell 视角。
 */
final class AudioSessions {

    static final class S {
        final int sid;
        final int uid;

        S(int sid, int uid) {
            this.sid = sid;
            this.uid = uid;
        }
    }

    private static final Pattern UID = Pattern.compile("u/pid:(\\d+)/(\\d+)");
    private static final Pattern SESSION = Pattern.compile("sessionId:(\\d+)");
    private static final Pattern STATE = Pattern.compile("state:(\\w+)");

    private AudioSessions() {
    }

    static List<S> started() throws Exception {
        SessionSource.Backend b = SessionSource.get();
        if (b == null) {
            throw new IllegalStateException("没有可用的会话枚举后端（DUMP 未授权且 Shizuku 不可用）");
        }
        return b.started();
    }

    /** 以 shell 身份执行一条命令并返回 stdout（供 Shizuku 模式等复用）。 */
    static String run(String cmd) throws Exception {
        return shell(cmd);
    }

    static String shell(String cmd) throws Exception {
        moe.shizuku.server.IShizukuService svc =
                moe.shizuku.server.IShizukuService.Stub.asInterface(rikka.shizuku.Shizuku.getBinder());
        moe.shizuku.server.IRemoteProcess proc =
                svc.newProcess(new String[]{"sh", "-c", cmd}, null, null);
        ParcelFileDescriptor pfd = proc.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream is = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            byte[] buf = new byte[4096];
            int n;
            while (bos.size() < 40000 && (n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
        }
        try {
            proc.destroy();
        } catch (Throwable ignored) {
        }
        return new String(bos.toByteArray(), "UTF-8");
    }
}
