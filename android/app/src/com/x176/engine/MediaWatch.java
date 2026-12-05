package com.x176.engine;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 媒体会话事件源：切歌的毫秒级信号。
 *
 * <p>为什么必须要有它：gapless 切歌时 AudioPlaybackCapture 不断流，音频侧
 * 看不出任何内容变化（实测 {@code loudAgeMs} 始终 ≤16 ms）；而会话枚举只能
 * 靠 dumpsys 轮询，新会话在下一次轮询前一直不会被压掉，这段窗口就是用户听到的
 * 「原声 + 处理声」叠加（实测 0.2–0.5 s，音量偏大且带系统音效的空间感）。
 *
 * <p>订阅 {@link MediaSessionManager} 后，播放器一换曲（metadata / playback state
 * 变化）就会回调，立刻唤醒 {@link SessionMuter} 去读一次 dumpsys。总延迟从
 * 「最多一个轮询周期」降到「一次 dumpsys + 一次 attach」≈ 100 ms。
 *
 * <p>权限：通知使用权。这是用户可在系统设置里自行授予的普通权限，不需要 adb/root。
 * <b>本类刻意不实现 {@code onNotificationPosted}，不读取任何通知内容</b>，
 * 只用 {@link MediaSessionManager} 的会话列表与播放状态。
 */
public final class MediaWatch extends NotificationListenerService {

    /** 是否已连上（系统绑定成功后为 true）。 */
    private static volatile boolean connected;
    /** 触发过多少次唤醒、最近一次的原因与时刻。 */
    private static volatile int eventCount;
    private static volatile String lastEvent = "";
    private static volatile long lastEventAt;
    /** 最近一次初始化失败的原因（UI/调试通道可见，不要静默吞掉）。 */
    private static volatile String lastError = "";

    private MediaSessionManager msm;
    private final Map<MediaSession.Token, MediaController> ctrls = new HashMap<>();

    /** 上一次的播放状态与位置：用来过滤「只是进度在推进」的重复回调。 */
    private int lastState = -1;
    private long lastPos = -1;
    /** 最近一次状态回调的 position（前后值），用于诊断切歌是否表现为位置倒退。 */
    private static volatile long dbgPrevPos = -1;
    private static volatile long dbgCurPos = -1;

    private final MediaController.Callback cb = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            if (state == null) {
                fire("state:null");
                return;
            }
            int s = state.getState();
            long p = state.getPosition();
            dbgPrevPos = lastPos;
            dbgCurPos = p;
            // 播放器每秒会多次 setPlaybackState 推进 position，那不是「变化」。
            // 只在状态位变化、或位置明显倒退（换曲特征）时才唤醒。
            boolean stateChanged = s != lastState;
            boolean rewind = lastPos > 0 && p + 1_500 < lastPos;
            lastState = s;
            lastPos = p;
            if (rewind) {
                // 位置倒退 = 高置信切歌：唤醒之外再开一个让路窗口，避免叠加
                SessionMuter.kickTrack("state:" + s + ":rewind");
                eventCount++;
                lastEvent = "rewind";
                lastEventAt = SystemClock.elapsedRealtime();
            } else if (stateChanged) {
                fire("state:" + s);
            }
        }

        @Override
        public void onMetadataChanged(MediaMetadata md) {
            // 元数据变化 = 换曲（标题/封面/时长变）。播放/暂停不会改元数据，
            // 所以这是比「位置倒退」更可靠的切歌信号（实测酷我切歌 position 不倒退）。
            SessionMuter.kickTrack("meta");
            eventCount++;
            lastEvent = "meta";
            lastEventAt = SystemClock.elapsedRealtime();
        }

        @Override
        public void onSessionDestroyed() {
            lastState = -1;
            lastPos = -1;
            fire("destroy");
        }
    };

    private final MediaSessionManager.OnActiveSessionsChangedListener sessions =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> list) {
                    rebind(list);
                }
            };

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        connected = true;
        final ComponentName me = new ComponentName(this, MediaWatch.class);
        try {
            // 必须传自己的 ComponentName：传 null 时系统会退回到
            // MEDIA_CONTENT_CONTROL 检查（普通应用没有），直接抛 SecurityException。
            msm = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) {
                lastError = "MediaSessionManager 不可用";
                CaptureService.log("media watch: " + lastError);
                return;
            }
            // 一次性读取与持续监听分开处理：前者被 ROM 拒绝时，后者仍可能成功
            try {
                rebind(msm.getActiveSessions(me));
            } catch (Throwable t) {
                lastError = "sessions:" + t;
                CaptureService.log("media watch 读会话失败 " + t);
            }
            msm.addOnActiveSessionsChangedListener(sessions, me);
            CaptureService.log("media watch connected, sessions=" + ctrls.size()
                    + (lastError.isEmpty() ? "" : " note=" + lastError));
        } catch (Throwable t) {
            // 没有通知使用权 / ROM 限制了会话可见性：不致命，SessionMuter 仍会按轮询工作
            lastError = (lastError.isEmpty() ? "" : lastError + " | ") + "listen:" + t;
            CaptureService.log("media watch connect 失败 " + t);
        }
    }

    @Override
    public void onListenerDisconnected() {
        connected = false;
        release();
        super.onListenerDisconnected();
        CaptureService.log("media watch disconnected");
    }

    @Override
    public void onDestroy() {
        release();
        super.onDestroy();
    }

    private void release() {
        try {
            if (msm != null) msm.removeOnActiveSessionsChangedListener(sessions);
        } catch (Throwable ignored) {
        }
        for (MediaController c : ctrls.values()) {
            try {
                c.unregisterCallback(cb);
            } catch (Throwable ignored) {
            }
        }
        ctrls.clear();
    }

    /** 差异化注册：只对新增/移除的 controller 增删回调，避免每次变化全量重注册。 */
    private void rebind(List<MediaController> list) {
        Map<MediaSession.Token, MediaController> next = new HashMap<>();
        if (list != null) {
            for (MediaController c : list) {
                if (c != null && c.getSessionToken() != null) next.put(c.getSessionToken(), c);
            }
        }
        for (Map.Entry<MediaSession.Token, MediaController> e : ctrls.entrySet()) {
            if (!next.containsKey(e.getKey())) {
                try {
                    e.getValue().unregisterCallback(cb);
                } catch (Throwable ignored) {
                }
            }
        }
        for (Map.Entry<MediaSession.Token, MediaController> e : next.entrySet()) {
            if (!ctrls.containsKey(e.getKey())) {
                try {
                    e.getValue().registerCallback(cb);
                } catch (Throwable ignored) {
                }
            }
        }
        ctrls.clear();
        ctrls.putAll(next);
        fire("sessions:" + next.size());
    }

    private static void fire(String why) {
        eventCount++;
        lastEvent = why;
        lastEventAt = SystemClock.elapsedRealtime();
        SessionMuter.kick(why);
    }

    // ------------------------------------------------------------------
    // 状态查询（UI / 调试通道共用）
    // ------------------------------------------------------------------

    /** 通知使用权是否已授予。API 27+ 走官方查询，26 回退到 Settings 字符串。 */
    static boolean granted(Context c) {
        try {
            ComponentName cn = new ComponentName(c, MediaWatch.class);
            if (Build.VERSION.SDK_INT >= 27) {
                NotificationManager nm =
                        (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) return nm.isNotificationListenerAccessGranted(cn);
            }
            String flat = Settings.Secure.getString(
                    c.getContentResolver(), "enabled_notification_listeners");
            return flat != null && flat.contains(cn.flattenToString());
        } catch (Throwable t) {
            return false;
        }
    }

    /** 已授权但系统还没绑定时，请求重新绑定（例如进程刚重启）。 */
    static void nudge(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                NotificationListenerService.requestRebind(new ComponentName(c, MediaWatch.class));
            }
        } catch (Throwable t) {
            CaptureService.log("media watch rebind 失败 " + t);
        }
    }

    static boolean connected() {
        return connected;
    }

    static String report() {
        return "connected=" + connected + " events=" + eventCount
                + " last=" + lastEvent
                + " ageMs=" + (lastEventAt == 0 ? -1
                : SystemClock.elapsedRealtime() - lastEventAt)
                + " pos=" + dbgPrevPos + "->" + dbgCurPos
                + (lastError.isEmpty() ? "" : " err=" + lastError);
    }
}
