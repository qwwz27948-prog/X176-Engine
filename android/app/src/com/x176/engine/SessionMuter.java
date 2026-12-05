package com.x176.engine;

import android.media.audiofx.DynamicsProcessing;
import android.os.Process;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 把"原声"压掉，只留我们处理后的副本。
 *
 * 做法来自 RootlessJamesDSP：给每个正在播放的会话挂一个 DynamicsProcessing，
 * 输入增益 −200 dB（等于静音）。会话 ID 靠 Shizuku 读 dumpsys 得到。
 *
 * 纪律：
 *  - 绝不动自己的会话（uid 比对）——否则会把自己的输出也静音
 *  - 启动/退出必须成对释放；进程死了效果会自动释放（AudioEffect 随客户端走）
 *  - 轮询而不是订阅：新播放器随时可能出现，dumpsys 是最稳的真相来源
 */
final class SessionMuter implements Runnable {

    /**
     * 轮询档位（r68-B 实测修正）。
     *
     * <p>原来的 3 s 慢档是最主要的可控延迟：真实切歌时 sessionId 会变
     * （实测 48305→48337），旧实现要等下一次 poll 才会去静音新会话，
     * 这段窗口里用户听到的是「原声 + 处理声」。
     * 现在：稳态 800 ms，会话集合变化后 3 s 内进入 250 ms 热档，
     * 采集断流（60 ms 无声）时立刻醒来一次。
     */
    private static final int POLL_STEADY_MS = 800;
    private static final int POLL_HOT_MS = 250;
    private static final long HOT_WINDOW_MS = 3_000;
    /** 睡眠切片：保证断流能在 100 ms 内被察觉。 */
    private static final int WAKE_SLICE_MS = 100;
    /** 判定「采集断流」的静音时长。 */
    private static final long SILENT_WAKE_MS = 60;
    /** 两次 poll 的最小间隔，避免暂停时把 dumpsys 打满。 */
    private static final long MIN_POLL_GAP_MS = 200;
    /**
     * 事件驱动唤醒：媒体会话变化时立刻 poll，不再等轮询周期。
     *
     * <p>这是 0.2–0.5 s「未劫持窗口」的唯一根治手段 —— gapless 切歌时采集不断流，
     * 音频侧无信号，只能靠 {@link MediaWatch} 的会话回调。未授予通知使用权时
     * 该通道静默失效，行为与 r70 完全一致。
     */
    private volatile long kickSeq;
    private volatile String kickWhy = "";
    /** 唤醒次数与最近一次唤醒时刻（诊断用）。 */
    volatile int kickCount;
    /** 真正触发了 poll 的唤醒次数（去抖后）。 */
    volatile int wakeCount;
    volatile long lastKickAt;
    /** 本轮第一个有效唤醒的时刻 —— hijackMs 的起点（用户感知的延迟从这里算）。 */
    volatile long roundStartAt;
    /** 从「本轮第一个唤醒」到「新会话压掉」的耗时（ms），-1 = 还没有样本。 */
    volatile long lastHijackMs = -1;
    /**
     * attach 完成时「距上次检测到有声」的毫秒数。
     * 接近 0 = 声音一直在响（真正的泄露）；很大 = 之前是缓冲静音（听不到，不算泄露）。
     */
    volatile long attachLoudAge = -1;
    /** 两次有效唤醒的最小间隔：播放器的重复回调不该把 dumpsys 打成高频。 */
    private static final long KICK_DEBOUNCE_MS = 350;
    /** 唤醒后维持热档的时长：第一次 poll 可能还没看到新会话，要多试几次。 */
    private static final long KICK_HOT_MS = 1_200;
    /** 唤醒后的快速重试间隔与次数：播放器常常晚几十毫秒才把新会话注册进 AudioFlinger。 */
    private static final int POLL_BURST_MS = 150;
    private static final int BURST_TRIES = 3;
    /** 唤醒后剩余的快跑次数。 */
    private volatile int hotBurst;
    /** 唤醒驱动的热档截止时刻。 */
    private volatile long hotUntil;

    private final Map<Integer, DynamicsProcessing> active = new HashMap<>();
    private volatile boolean stop;
    private Thread thread;
    private static volatile SessionMuter last;

    /**
     * 高置信切歌信号（播放位置明显倒退）：除唤醒外，再开一个短让路窗口。
     * 之所以要单独一个入口，是因为普通唤醒（播放/暂停、元数据刷新）不该让路。
     */
    static void kickTrack(String why) {
        SessionMuter m = last;
        if (m == null) return;
        long now = SystemClock.elapsedRealtime();
        if (m.avoidUntil <= now) m.avoidStartAt = now;   // 新一轮让路的起点
        m.avoidUntil = now + AVOID_MS;
        m.avoidHits++;
        kick(why);
    }

    /** 宿主是否应短暂让路：疑似切歌，且新会话还没被压掉。 */
    boolean avoiding() {
        long until = avoidUntil;
        return until > 0 && SystemClock.elapsedRealtime() < until;
    }

    static void startNew() {
        SessionMuter m = new SessionMuter();
        m.start();
    }

    /**
     * 外部事件（媒体会话变化）唤醒。幂等、廉价，可在任意线程调用。
     *
     * <p>只递增一个序号；轮询线程在分片睡眠与 poll 边界各自比对一次，
     * 因此不会打断正在进行的 dumpsys，也不会堆积任务。
     */
    static void kick(String why) {
        SessionMuter m = last;
        if (m == null) return;
        long now = SystemClock.elapsedRealtime();
        // 播放器一次切歌会连发多条回调（meta + state + rewind），去抖后只算一次唤醒
        boolean fresh = m.lastKickAt == 0 || now - m.lastKickAt >= KICK_DEBOUNCE_MS;
        m.kickWhy = why == null ? "" : why;
        m.kickCount++;
        m.lastKickAt = now;
        if (!fresh) return;
        m.wakeCount++;
        m.roundStartAt = now;
        m.kickSeq++;
        m.hotUntil = now + KICK_HOT_MS;
        m.hotBurst = BURST_TRIES;
    }


    /** 供调试通道/诊断读取的一句话快照。 */
    static String report() {
        SessionMuter m = last;
        if (m == null) return "none";
        return "muted=" + m.mutedCount + " wanted=" + m.wantedCount
                + " ducked=" + m.ducked + " everMuted=" + m.everMuted
                + " attachFail=" + m.attachFail + " noControl=" + m.noControl
                + " polls=" + m.pollCount + " status=" + m.status;
    }

    /** r68-B：缺口观测快照（P50/P95 + 轮询/挂载耗时 + 音频侧静音块）。只读，不参与决策。 */
    static String gapStats() {
        SessionMuter m = last;
        if (m == null) return "none";
        int[] tmp = new int[64];
        int c = 0;
        synchronized (m.gapRing) {
            for (int i = 0; i < 64; i++) {
                if (m.gapRing[i] > 0) tmp[c++] = m.gapRing[i];
            }
        }
        int[] xs = java.util.Arrays.copyOf(tmp, c);
        java.util.Arrays.sort(xs);
        int n = xs.length;
        int p50 = n == 0 ? -1 : xs[(n - 1) / 2];
        int p95 = n == 0 ? -1 : xs[Math.min(n - 1, (int) Math.ceil(n * 0.95) - 1)];
        long loudAge = CaptureService.loudAtMs == 0 ? -1
                : SystemClock.elapsedRealtime() - CaptureService.loudAtMs;
        return "gaps=" + m.gapCount + " idle=" + m.idleGaps
                + " lastGap=" + m.lastGapMs + " maxGap=" + m.maxGapMs
                + " p50=" + p50 + " p95=" + p95 + " n=" + n
                + " churn=" + m.churn
                + " churnAgeMs=" + (m.lastChurnAt == 0 ? -1
                : SystemClock.elapsedRealtime() - m.lastChurnAt)
                + " attachAgeMs=" + (m.lastAttachAt == 0 ? -1
                : SystemClock.elapsedRealtime() - m.lastAttachAt)
                + " pollLast=" + m.lastPollMs + " pollMax=" + m.maxPollMs
                + " attachLast=" + m.lastAttachMs
                + " kick=" + m.kickCount
                + " wake=" + m.wakeCount
                + " kickAgeMs=" + (m.lastKickAt == 0 ? -1
                : SystemClock.elapsedRealtime() - m.lastKickAt)
                + " hijackMs=" + m.lastHijackMs
                + " attachLoudAge=" + m.attachLoudAge
                + " avoid=" + m.avoidHits + " avoidMs=" + m.lastAvoidMs
                + " kickWhy=" + m.kickWhy
                + " loudAgeMs=" + loudAge + " silentBlocks=" + CaptureService.silentBlocks;
    }

    /** true = 宿主必须把自己静掉（只在本会话从未成功静音时才成立）。 */
    volatile boolean ducked;
    /**
     * 疑似切歌的覆盖窗口：这段时间宿主主动让路，避免「原声 + 处理声」叠加。
     *
     * <p>叠加会让响度凭空高约 6 dB，且原声走系统音效、处理声不走，音色割裂 ——
     * 用户听到的就是「切歌瞬间突然变响、带空间感」。让路之后听到的是纯原声
     * （正常音量），新会话压掉后立刻切回处理声，全静音时长为 0。
     *
     * <p>只在高置信信号（播放位置倒退）时开启，避免误报造成无谓静音。
     */
    private volatile long avoidUntil;
    private static final long AVOID_MS = 600;
    /** 让路触发次数 / 最近一次让路持续时长（ms）；诊断用，验证「偏大」是否被遮住。 */
    volatile int avoidHits;
    volatile long lastAvoidMs = -1;
    private long avoidStartAt;
    /**
     * 有会话没被压掉的容忍窗口。超过这个时长就不再做「避让」——
     * 宁可双声，也不能让用户以为引擎死了（永久静音是最坏结果）。
     */
    private static final long AVOID_WINDOW_MS = 700;

    /**
     * 存在「原声还在响、我们又同时在输出」的叠加。
     *
     * <p>只在挂载失败/控制权被抢的窗口内为 true：正常路径下 poll 内部就完成
     * attach，{@code mutedCount == wantedCount}，不会触发。
     * 叠加会让响度凭空高约 6 dB，且原声带系统音效、处理声不带，音色割裂，
     * 所以宁可短暂让路。
     */
    boolean overlapping() {
        if (wantedCount <= 0 || mutedCount >= wantedCount) return false;
        long churnAt = lastChurnAt;
        if (churnAt == 0) return false;
        return SystemClock.elapsedRealtime() - churnAt <= AVOID_WINDOW_MS;
    }
    /** 本会话是否成功静音过某个会话 —— 决定 Shizuku 失效时该不该让路。 */
    volatile boolean everMuted;
    volatile String status = "";
    volatile int mutedCount;
    volatile int wantedCount;
    volatile int attachFail;
    volatile int noControl;
    volatile int pollCount;

    // ------------------------------------------------------------------
    // r68-B 观测（只记录，不改变任何行为）
    // 目的：先量出「空白」到底由哪一段构成，再决定改轮询还是改复用。
    // ------------------------------------------------------------------

    /** 会话归零 → 恢复 的区间，超过这个时长视为「用户暂停」，不进缺口样本。 */
    private static final long GAP_MAX_SAMPLE_MS = 5_000;
    /** 会话从「有」变成「没有」的次数。 */
    volatile int gapCount;
    /** 用户暂停/长时间无播放的次数（>5 s，不计入切换缺口统计）。 */
    volatile int idleGaps;
    /** 最近一次「无会话」持续了多久（ms）；-1 = 还没发生过完整缺口。 */
    volatile long lastGapMs = -1;
    volatile long maxGapMs;
    /** 最近一次单轮 poll 的耗时 / 历史最大（ms），含 dumpsys。 */
    volatile long lastPollMs = -1;
    volatile long maxPollMs;
    /** 最近一次 attach 的耗时（ms），含 binder 建链 + 64 ms ramp。 */
    volatile long lastAttachMs = -1;
    /** 最近 64 次缺口的样本环，用于算 P50/P95。 */
    private final int[] gapRing = new int[64];
    private int gapRingPos;
    /** 会话数变化检测用的上一次读数；-1 = 尚未采样。 */
    private int lastWanted = -1;
    private long gapStartAt;
    /** 会话集合变化次数 / 最近一次变化时刻 / 最近一次 attach 完成时刻。 */
    volatile int churn;
    volatile long lastChurnAt;
    volatile long lastAttachAt;
    private List<Integer> lastAlive;

    void start() {
        stop = false;
        last = this;
        thread = new Thread(this, "x176-muter");
        thread.setPriority(Thread.NORM_PRIORITY + 1);
        thread.start();
    }

    void stop() {
        stop = true;
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            thread = null;
        }
        releaseAll();
    }

    @Override
    public void run() {
        while (!stop) {
            long t0 = SystemClock.elapsedRealtime();
            long seqBefore = kickSeq;
            try {
                poll();
            } catch (Throwable t) {
                status = "轮询失败：" + t;
                // 拿不到会话就不能假装静音成功：从没成功过时必须让路，否则双声
                if (!everMuted && active.isEmpty()) ducked = true;
            }
            long spent = SystemClock.elapsedRealtime() - t0;
            // 热档期间允许更密的 poll（dumpsys 本身约 30–70 ms，下限 100 ms 足够自限）
            long hotGap = SystemClock.elapsedRealtime() < hotUntil ? 100 : MIN_POLL_GAP_MS;
            long next = Math.max(waitMs(), hotGap);
            // poll 期间又来了一次唤醒：说明本次读到的可能是旧列表，立刻再来一轮
            if (kickSeq != seqBefore) next = Math.min(next, hotGap);
            sleepAdaptive(Math.max(0, next - spent));
        }
    }

    /** 唤醒后的 1.2 s：前三次 150 ms 快跑（抢新会话注册前的空档），之后 250 ms。 */
    private long waitMs() {
        long now = SystemClock.elapsedRealtime();
        if (now < hotUntil) {
            if (hotBurst > 0) {
                hotBurst--;
                return POLL_BURST_MS;
            }
            return POLL_HOT_MS;
        }
        return now - lastChurnAt < HOT_WINDOW_MS ? POLL_HOT_MS : POLL_STEADY_MS;
    }

    /**
     * 分片睡眠：三个早醒条件。
     * 1) 静音刚刚发生（采集断流）—— 用户暂停或播放器重建会话；
     * 2) 媒体会话事件（{@link MediaWatch}）—— gapless 切歌，音频侧完全无信号的唯一线索；
     * 3) stop。
     * 持续静音（例如用户暂停）不改变节奏，否则会把 dumpsys 打成每秒 20 次。
     */
    private void sleepAdaptive(long ms) {
        long end = SystemClock.elapsedRealtime() + ms;
        boolean silentAtEntry = isSilent();
        long seqAtEntry = kickSeq;
        while (!stop) {
            long left = end - SystemClock.elapsedRealtime();
            if (left <= 0) return;
            if (kickSeq != seqAtEntry) return;
            if (!silentAtEntry && isSilent()) return;
            try {
                Thread.sleep(Math.min(WAKE_SLICE_MS, left));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static boolean isSilent() {
        long loudAt = CaptureService.loudAtMs;
        return loudAt != 0 && SystemClock.elapsedRealtime() - loudAt >= SILENT_WAKE_MS;
    }

    private void poll() throws Exception {
        long pollT0 = SystemClock.elapsedRealtime();
        // 0) 有没有可用的会话枚举后端？没有就完全拿不到会话，静音必然失效 —— 立刻熔断。
        //    注意：这里不再检查 Shizuku。只要一次性 DUMP 授权到位，后端就是裸 binder，
        //    Shizuku 死活与本路径无关。
        SessionSource.Backend backend = SessionSource.get();
        if (backend == null) {
            // 实测结论：静音效果一旦建立，release 之后原声不一定立刻回来
            // （效果在 audioserver 里，链状态不会因为客户端退订而立即复位）。
            // 于是"原声哑着 + 我们也让路"= 全静音，这是最坏的结果。
            //
            // 因此策略完全按「本会话有没有成功静音过」来分：
            //   · 曾经静音成功过 → 原声大概率还是哑的 → **绝不让路**，让用户继续听到处理后的音频
            //   · 从没静音过     → 原声在响     → 让路，避免双声
            boolean hadMute = !active.isEmpty() || everMuted;
            for (Integer sid : new ArrayList<>(active.keySet())) {
                DynamicsProcessing dp = active.remove(sid);
                if (dp != null) releaseRamp(dp);
            }
            ducked = !hadMute;
            status = hadMute
                    ? "无会话后端 · 保留处理输出（原声可能仍被静音）"
                    : "无会话后端 · 未静音过，已让路避免双声";
            return;
        }

        List<AudioSessions.S> list = AudioSessions.started();
        pollCount++;
        long pollMs = SystemClock.elapsedRealtime() - pollT0;
        lastPollMs = pollMs;
        if (pollMs > maxPollMs) maxPollMs = pollMs;

        List<Integer> alive = new ArrayList<>();
        int myUid = Process.myUid();
        int wanted = 0;

        for (AudioSessions.S s : list) {
            if (s.uid == myUid) continue;          // 自己的输出不许碰
            wanted++;
            alive.add(s.sid);

            DynamicsProcessing dp = active.get(s.sid);
            if (dp != null && !dp.hasControl()) {
                // 控制权被别的应用抢走了：getEnabled() 返回的是我们上次写进去的值，
                // 不可信。这里只能摘掉重挂，否则会永久双声。
                active.remove(s.sid);
                try {
                    dp.release();
                } catch (Throwable ignored) {
                }
                dp = null;
                noControl++;
                CaptureService.log("mute lost control sid=" + s.sid + "，重挂");
            }

            if (dp == null) {
                long aT0 = SystemClock.elapsedRealtime();
                try {
                    dp = new DynamicsProcessing(Integer.MAX_VALUE, s.sid, null);
                    dp.setInputGainAllChannelsTo(0f);
                    dp.setEnabled(true);
                    active.put(s.sid, dp);
                    ramp(dp, -200f);   // 64 ms 内压下去，避免增益阶跃产生爆音
                    boolean ctl = dp.hasControl();
                    if (!ctl) noControl++;
                    if (ctl) everMuted = true;
                    CaptureService.log("mute attach sid=" + s.sid + " uid=" + s.uid
                            + " control=" + ctl);
                } catch (Throwable t) {
                    attachFail++;
                    CaptureService.log("mute attach FAIL sid=" + s.sid + " " + t);
                } finally {
                    // 只算同步部分（建链 + enabled）；ramp 的 64 ms 是异步线程
                    lastAttachMs = SystemClock.elapsedRealtime() - aT0;
                    lastAttachAt = SystemClock.elapsedRealtime();
                    // 「切歌信号 → 新会话被压掉」的总延迟：事件驱动是否真的更快，看这个数
                    long roundAt = roundStartAt;
                    if (roundAt > 0) {
                        long lag = lastAttachAt - roundAt;
                        if (lag >= 0 && lag < GAP_MAX_SAMPLE_MS) lastHijackMs = lag;
                    }
                    long loudAt = CaptureService.loudAtMs;
                    attachLoudAge = loudAt == 0 ? -1 : lastAttachAt - loudAt;
                }
            }
        }

        // r68-B：会话集合发生变化（新增或消失）就进入热档，尽快把新会话压掉。
        if (lastAlive == null || !lastAlive.equals(alive)) {
            churn++;
            lastChurnAt = SystemClock.elapsedRealtime();
            lastAlive = new ArrayList<>(alive);
        }

        // 已经不播了（或 session 被回收）的，释放掉
        List<Integer> gone = new ArrayList<>();
        for (Integer sid : active.keySet()) {
            if (!alive.contains(sid)) gone.add(sid);
        }
        for (Integer sid : gone) {
            DynamicsProcessing dp = active.remove(sid);
            if (dp != null) {
                releaseRamp(dp);
            }
            CaptureService.log("mute release sid=" + sid);
        }

        // 观测：会话归零 → 恢复 的区间长度。只记录，不改变策略。
        final long nowMs = SystemClock.elapsedRealtime();
        if (lastWanted > 0 && wanted == 0) {
            gapStartAt = nowMs;
            gapCount++;
        } else if (lastWanted == 0 && wanted > 0 && gapStartAt > 0) {
            long g = nowMs - gapStartAt;
            if (g <= GAP_MAX_SAMPLE_MS) {
                lastGapMs = g;
                if (g > maxGapMs) maxGapMs = g;
                synchronized (gapRing) {
                    gapRing[gapRingPos++ & 63] = (int) g;
                }
                CaptureService.log("gap observed " + g + "ms");
            } else {
                // 用户主动暂停/锁屏超过 5 s：那是空闲，不是切歌缺口，不能污染 P95
                idleGaps++;
                CaptureService.log("idle gap " + g + "ms (pause)");
            }
            gapStartAt = 0;
        }
        lastWanted = wanted;

        mutedCount = active.size();
        wantedCount = wanted;
        // 全部压住了就立刻解除让路：让路只为遮住「原声还在响」的窗口，
        // 一旦没有这个窗口就恢复输出，绝不多静一毫秒（否则就变成了空白）。
        if (mutedCount >= wanted && avoidUntil > 0) {
            avoidUntil = 0;
            long d = SystemClock.elapsedRealtime() - avoidStartAt;
            if (d >= 0 && d < GAP_MAX_SAMPLE_MS) lastAvoidMs = d;
        }
        // 只有"从没静音成功过"才让路；一旦静音过，宁可保留输出也不要静音
        ducked = wanted > 0 && active.isEmpty() && !everMuted;
        status = "会话 " + mutedCount + "/" + wanted + " 个 · 轮询 " + pollCount
                + " · 挂载失败 " + attachFail + " · 无控制权 " + noControl
                + " · 后端 " + backend.id()
                + (ducked ? " · 已降级为原声直通" : "");
    }

    private static boolean shizukuOk() {
        try {
            return rikka.shizuku.Shizuku.pingBinder()
                    && rikka.shizuku.Shizuku.checkSelfPermission() == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 分 8 步把输入增益推到 target（dB），避免一步到位的阶跃爆音。 */
    private static void ramp(final DynamicsProcessing dp, final float target) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 1; i <= 8; i++) {
                    try {
                        Thread.sleep(8);
                    } catch (InterruptedException e) {
                        return;
                    }
                    try {
                        dp.setInputGainAllChannelsTo(target * i / 8f);
                    } catch (Throwable t) {
                        return;
                    }
                }
            }
        }, "x176-mute-ramp").start();
    }

    /** 先淡回 0 dB 再释放，避免"解除静音"的瞬间爆音。 */
    private static void releaseRamp(final DynamicsProcessing dp) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 7; i >= 0; i--) {
                    try {
                        Thread.sleep(8);
                    } catch (InterruptedException e) {
                        break;
                    }
                    try {
                        dp.setInputGainAllChannelsTo(-200f * i / 8f);
                    } catch (Throwable t) {
                        break;
                    }
                }
                try {
                    dp.setEnabled(false);
                    dp.release();
                } catch (Throwable ignored) {
                }
            }
        }, "x176-mute-ramp").start();
    }

    private void releaseAll() {
        for (Map.Entry<Integer, DynamicsProcessing> e : active.entrySet()) {
            try {
                e.getValue().setEnabled(false);
                e.getValue().release();
            } catch (Throwable ignored) {
            }
        }
        active.clear();
        mutedCount = 0;
    }
}
