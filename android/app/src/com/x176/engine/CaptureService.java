package com.x176.engine;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 音频链路（M2.1 诊断版）。三种模式，用来把"轰隆声"的成因切开：
 *
 *   MODE_FULL   采集 → 引擎 → 输出（正式形态）
 *   MODE_BYPASS 采集 → 输出（不接引擎）      ← 出声异常说明是采集/播放通路
 *   MODE_TONE   自生成 440 Hz → 引擎 → 输出（不采集）← 出声异常说明是引擎/量化
 *
 * 另外两项实验变量：输出衰减（测削波）、保守缓冲（测欠载）。
 */
public class CaptureService extends Service {

    public static final String ACTION_START = "com.x176.engine.action.START";
    public static final String ACTION_STOP = "com.x176.engine.action.STOP";
    public static final String EXTRA_CODE = "result_code";
    public static final String EXTRA_DATA = "result_data";
    public static final String EXTRA_MODE = "mode";

    public static final int SAMPLE_RATE = 48000;

    public static final int MODE_FULL = 0;
    public static final int MODE_BYPASS = 1;
    public static final int MODE_TONE = 2;

    /** 由 Activity 在 startService 之前设置。 */
    public static volatile int mode = MODE_FULL;
    public static volatile int frames = 256;
    public static volatile int bufferBlocks = 4;
    public static volatile double trim = 1.0;
    /**
     * 滑条衰减（dB），与 `sb_gain.progress` 同源。
     * trim 是线性增益（含微调偏移 ftDb），无法反推出滑条值；不变量 I1 要的是「控件 == 引擎」
     * 的直接比较，所以这里保留一个未加工的 dB 值。
     */
    public static volatile int gainDb = 3;
    public static volatile boolean muteOriginal = true;
    /** 采集/处理解耦后的目标缓冲深度（毫秒）。越大越抗卡，代价是延迟。 */
    public static volatile int delayMs = 0;
    /** 干湿比 0..100：100 = 全湿（只出引擎结果），0 = 全干（原始采集）。 */
    public static volatile int mix = 100;

    public static volatile boolean active;
    public static volatile String status = "未启用（直通）";
    public static volatile String stats = "";
    public static volatile String exitReason = "";
    /** 本次停止是否是用户主动点「停用」（用于区分正常结束与真错误）。 */
    public static volatile boolean stoppedByUser;

    /** 给 UI 画电平条用（dBFS，-120 = 静音）。 */
    public static volatile double inDb = -120;
    public static volatile double outDb = -120;
    /** 输出正在让路（原声静音没生效，主动把自己静音，避免双声）。 */
    public static volatile boolean outDucked = false;
    /**
     * 让路原因：「切换中」（换链让路，120 ms）/「原声静音未生效」（听到的是系统原声）。
     * 两者必须分开——后者意味着脚本根本没进链路，用户听到的任何音效都来自系统或音源本身。
     */
    public static volatile String duckReason = "";

    // ------------------------------------------------------------------
    // r68-B 观测：音频侧「有没有在出声」。
    // 比会话轮询快 1000 倍（5.33 ms/块），用来给 SessionMuter 敲门；
    // 本轮只记录，不参与任何决策。
    // ------------------------------------------------------------------

    /** 最近一个「有声块」的时刻（elapsedRealtime）；0 = 还没见过有声块。 */
    public static volatile long loudAtMs;
    /** 连续静音块数（每块 256 帧 ≈ 5.33 ms）。 */
    public static volatile int silentBlocks;
    /** 判定为「有声」的块峰值门槛，≈ -72 dBFS。 */
    static final int LOUD_FLOOR = 8;
    /** 输出音轨的空间化策略实况：spatial=NEVER / fallback / unsupported(<31)。 */
    public static volatile String spatialMode = "";

    // ---- 调试通道读的进程内快照（只在 publish / 状态变化时写，不在逐样本路径里） ----
    /** publish 序号与时刻：B3 判「窗口是否在变更之后」的硬依据。 */
    public static volatile long pubN;
    public static volatile long pubT;
    public static volatile double usPerSample, budgetPct, worstBlockUs;
    public static volatile int xrun, readErr, writeErr;
    public static volatile int trackState = -1, trackBufBytes;
    public static volatile boolean trackPlaying, projectionActive, submixMode;

    /**
     * 最近约 2 秒的输出峰值环（每块一个点，256 帧 @48k ≈ 187 点/秒，384 点≈2.05s）。
     * 只做展示，不参与音频；写入方只有音频线程。
     */
    public static final float[] WAVE = new float[384];
    public static volatile int wavePos;
    /** 音频线程自己的基准（µs/样本），用来区分"代码慢"还是"线程被降频"。 */
    public static volatile double threadBenchUs;

    private static final int NOTIF_ID = 176;
    private static final String CHANNEL_ID = "x176-engine";

    private static final List<String> LOG = Collections.synchronizedList(new ArrayList<String>());
    private static final StringBuilder CURVE = new StringBuilder();

    /** 每秒一行电平曲线，随报告保存 —— 用来回答"是否随时间累积"。 */
    public static void curve(String s) {
        synchronized (CURVE) {
            if (CURVE.length() < 60000) CURVE.append(s).append('\n');
        }
    }

    public static String curveText() {
        synchronized (CURVE) {
            return CURVE.toString();
        }
    }

    public static void log(String s) {
        synchronized (LOG) {
            if (LOG.size() > 400) LOG.remove(0);
            LOG.add(s);
        }
    }

    public static String logText() {
        synchronized (LOG) {
            StringBuilder sb = new StringBuilder();
            for (String s : LOG) sb.append(s).append('\n');
            return sb.toString();
        }
    }

    public static String modeName(int m) {
        switch (m) {
            case MODE_BYPASS: return "直通（不接引擎）";
            case MODE_TONE: return "引擎测试音（不采集）";
            default: return "完整链路";
        }
    }

    private volatile boolean stop;
    private Thread worker;
    private MediaProjection projection;
    private MediaProjection.Callback projectionCb;
    private AudioPlaybackCaptureConfiguration captureCfg;
    private AudioRecord record;
    private AudioTrack track;
    private SessionMuter muter;
    private volatile String captureError;
    private long underruns;

    private int recordBufferSize(int blk) {
        int minRec = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        // 之前取了 minBuf*2（80 ms），纯属浪费延时；3 块就够扛一次调度抖动
        int recBuf = Math.max(minRec > 0 ? minRec : 0, blk * 2 * 2 * 3);
        log("record minBuf=" + minRec + " use=" + recBuf);
        return recBuf;
    }

    /**
     * 建输出音轨。
     *
     * <p>首选明确拒绝系统空间化（见下），但**任何机型拒绝这个属性都必须还能起得来**：
     * 属性被拒时回退到普通属性重试一次。宁可让系统再做一次虚拟化，也不能让整个会话起不来。
     */
    private AudioTrack buildTrack(int blk, int bufs) {
        int minTrk = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int trkBuf = Math.max(minTrk > 0 ? minTrk : 0, blk * 2 * 2 * bufs);
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();

        /**
         * 明确拒绝系统再把我们的输出「空间化」一次。
         *
         * <p>USAGE_MEDIA + CONTENT_TYPE_MUSIC 在 Android 12L（API 32）起会被系统投到空间音频
         * （Spatializer / 头部追踪）管线里，耳机与蓝牙场景尤其明显：应用写完 PCM 之后，
         * 系统还会做一次 HRTF 虚拟化，听感就是「交叉反馈 / 虚拟场」。
         *
         * <p>这条链路在应用之外，所以**无论挂哪个脚本都一直有**，PC 侧也复现不出来
         * （已实测：内置引擎喂 L==R，输出 MAXDIFF≈4e-8，左右严格同步）。
         */
        /**
         * 输出属性与 RootlessJamesDSP 对齐（`RootlessAudioProcessorService.kt:586-593`）。
         *
         * <p>① `USAGE_UNKNOWN` / `CONTENT_TYPE_UNKNOWN`，不再用 MEDIA / MUSIC。
         * 设备级音效链（耳机音效、空间音效、杜比）通常**只挂在 media/music 流上**，
         * 用 UNKNOWN 可以绕开它。JamesDSP 一直这么干，同一台机器上它就没有空间感。
         *
         * <p>② `ALLOW_CAPTURE_BY_NONE`（API 29+）：禁止任何采集方采到我们的输出。
         * 采集端匹配的是 USAGE_MEDIA/GAME/UNKNOWN，若输出声明成 MEDIA，
         * 就存在**采到自己输出**的风险 —— 输出→采集→处理→再输出的回路，
         * 每轮叠一个缓冲延迟，听感就是梳状滤波 + 房间混响，与挂哪个脚本无关。
         *
         * <p>③ API 32+ 再显式拒绝系统空间化一次（API 32 起才有这个方法；
         * 31 上会 NoSuchMethodError，所以整条放在 try 里，失败就退回不带这个属性）。
         */
        AudioAttributes.Builder plain = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_UNKNOWN)
                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                .setFlags(0);
        if (Build.VERSION.SDK_INT >= 29) {
            plain.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE);
        }
        if (Build.VERSION.SDK_INT >= 32) {
            plain.setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER);
        }
        String tag = "usage=UNKNOWN" + (Build.VERSION.SDK_INT >= 29 ? "+noCapture" : "")
                + (Build.VERSION.SDK_INT >= 32 ? "+spatialNEVER" : "");
        AudioTrack t = null;
        try {
            t = new AudioTrack.Builder()
                    .setAudioAttributes(plain.build())
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(trkBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
        } catch (Throwable e) {
            log("track: " + tag + " 被系统拒绝（" + e + "），退回最简属性");
            t = new AudioTrack.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(trkBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
            tag = "usage=fallback";
        }
        return prepareTrack(t, minTrk, trkBuf, tag);
    }

    /**
     * 只做记录，**不在这里判失败**：快速通道没命中时 AudioTrack 会是未初始化状态，
     * 调用方有「重建两次」的重试逻辑（见下方 attempt 循环）。这里一抛异常就把重试跳过了，
     * 表现为整个会话起不来 —— 所以保持和原实现一致的语义，交给调用方判断。
     */
    private AudioTrack prepareTrack(AudioTrack t, int minTrk, int trkBuf, String tag) {
        log("track minBuf=" + minTrk + " use=" + trkBuf + " perfMode=" + t.getPerformanceMode()
                + " " + tag + " state=" + t.getState());
        trackBufBytes = trkBuf;
        trackState = t.getState();
        spatialMode = tag;
        return t;
    }

    private boolean openRecord(int recBuf) {
        try {
            record = new AudioRecord.Builder()
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .build())
                    .setBufferSizeInBytes(recBuf)
                    .setAudioPlaybackCaptureConfig(captureCfg)
                    .build();
        } catch (Throwable t) {
            log("ERR record build " + t);
            return false;
        }
        boolean ok = record.getState() == AudioRecord.STATE_INITIALIZED;
        log("record state=" + (ok ? "INITIALIZED" : String.valueOf(record.getState())));
        return ok;
    }

    /**
     * Shizuku 模式（#7）：直接打开系统混音输出 REMOTE_SUBMIX。
     *
     * <p>它与投屏授权的取音方式有本质区别：投屏是「某个应用/虚拟屏的副本」，
     * 而 REMOTE_SUBMIX 是把**整机输出**改道到 remote submix 再读回来 ——
     * 所有应用的和声、系统音、游戏音都在里面，正是 Rootless JamesDSP 的工作方式。
     *
     * <p>这条通路要先由 Shizuku 放行 RECORD_AUDIO_OUTPUT（见 ShizukuCapture.prepare）。
     */
    private boolean openRecordSubmix(int recBuf) {
        try {
            record = new AudioRecord.Builder()
                    .setAudioSource(android.media.MediaRecorder.AudioSource.REMOTE_SUBMIX)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .build())
                    .setBufferSizeInBytes(recBuf)
                    .build();
        } catch (Throwable t) {
            log("ERR submix record build " + t);
            return false;
        }
        boolean ok = record.getState() == AudioRecord.STATE_INITIALIZED;
        log("submix record state=" + (ok ? "INITIALIZED" : String.valueOf(record.getState())));
        return ok;
    }

    /**
     * 采集对象被系统回收后的重开。
     *
     * <p>必须按当前模式选构造器：SUBMIX 没有 {@code captureCfg}，无条件走
     * {@link #openRecord(int)} 会拿 null 配置建轨，必然失败并终止整条会话。
     */
    private boolean reopenRecord(int recBuf) {
        return submixMode ? openRecordSubmix(recBuf) : openRecord(recBuf);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // dev 包带 libLLVM（127 MB），dlopen + 重定位要 5 秒左右。
        // 放在后台线程预热，别让用户第一次切脚本去等这 5 秒；release 包没有该库，直接返回 false。
        new Thread(() -> {
            long t0 = System.nanoTime();
            boolean ok = Llvm.available();
            log("llvm preload " + (ok ? "ok" : "skip") + " " + ((System.nanoTime() - t0) / 1_000_000L) + "ms");
        }, "x176-llvm-preload").start();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "X176 音频处理", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("全局音频处理运行状态");
            ch.setShowBadge(false);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final SharedPreferences p = getSharedPreferences("x176", MODE_PRIVATE);

        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stoppedByUser = true;
            p.edit().putBoolean("engine.desired", false).apply();
            requestStop("直通");
            return START_NOT_STICKY;
        }

        if (intent == null) {
            // 系统重建（进程被杀后 START_STICKY 回来）。token 是 binder，跨进程死亡后
            // 不可能重投，所以这里只能落一条「点一下」的通知，不能假装还能自启。
            boolean desired = p.getBoolean("engine.desired", false);
            log("onStartCommand(null) desired=" + desired);
            if (!desired) {
                stopSelf();
                return START_NOT_STICKY;
            }
            try {
                startForegroundCompat(MODE_TONE);   // mediaPlayback 类型，避开 projection 校验
            } catch (Throwable t) {
                log("WARN foreground on restart: " + t);
            }
            notifyResume();
            try {
                stopForeground(true);
            } catch (Throwable ignored) {
            }
            stopSelf();
            return START_NOT_STICKY;
        }

        if (active) {
            startForegroundCompat(mode);
            return START_NOT_STICKY;
        }

        mode = intent.getIntExtra(EXTRA_MODE, MODE_FULL);
        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);

        p.edit().putBoolean("engine.desired", true)
                .putInt("engine.mode", mode)
                .apply();

        final boolean submix = p.getBoolean("shizuku_mode", false);

        startForegroundCompat(mode);

        if (mode != MODE_TONE && data == null && !submix) {
            status = "授权数据丢失，请重新启用";
            log("ERR no projection data");
            notifyResume();
            stopSelf();
            return START_NOT_STICKY;
        }

        startPipeline(code, data);
        return START_STICKY;
    }

    /**
     * 「需要你点一下」：进程被杀 / 投屏会话被系统结束后，唯一不依赖悬浮窗的恢复入口。
     * 用户点击属于用户发起，不受后台启动 Activity 限制。
     */
    private void notifyResume() {
        try {
            Intent open = new Intent(this, MainActivity.class)
                    .setAction(MainActivity.ACTION_RESUME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 1001, open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle("X176 需要你点一下")
                    .setContentText("投屏授权已失效，点击恢复处理")
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(177, b.build());
        } catch (Throwable t) {
            log("WARN notifyResume " + t);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stop = true;
        releaseAll();
        active = false;
        super.onDestroy();
    }

    // ------------------------------------------------------------------ 前台通知

    private void startForegroundCompat(int m) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("X176 正在处理音频")
                .setContentText(modeName(mode) + " · " + SAMPLE_RATE + " Hz · " + frames + " 帧")
                .setOngoing(true)
                .setContentIntent(pi);

        if (Build.VERSION.SDK_INT >= 29) {
            // 测试音模式没有 MediaProjection 会话，用 mediaProjection 类型会被系统判定为
            // "声明了类型却没有会话"，服务会被静默掐掉（表现为 AudioTrack pointer 异常）。
            // Shizuku 模式同样没有投屏会话（走 REMOTE_SUBMIX），用 mediaProjection 也会被掐。
            boolean submixMode = getSharedPreferences("x176", MODE_PRIVATE)
                    .getBoolean("shizuku_mode", false);
            int type = (m == MODE_TONE || submixMode)
                    ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            try {
                startForeground(NOTIF_ID, b.build(), type);
            } catch (SecurityException e) {
                // API 34+ 上类型/权限/时机任一不满足都会抛；退回最宽松的播放类型，
                // 宁可少一个类型声明，也不能让整个服务起不来。
                log("WARN fgs type=" + type + " rejected: " + e);
                startForeground(NOTIF_ID, b.build(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            }
        } else {
            startForeground(NOTIF_ID, b.build());
        }
    }

    // ------------------------------------------------------------------ 流水线

    private void startPipeline(final int code, final Intent data) {
        active = true;
        stop = false;
        exitReason = "";
        stoppedByUser = false;
        status = "正在建立音频链路…";
        stats = "";
        pubN = 0;
        pubT = 0;
        synchronized (CURVE) {
            CURVE.setLength(0);
        }
        final int m = mode;
        final int blk = frames;
        final int bufs = bufferBlocks;
        final double tr = trim;

        log("--- start " + modeName(m) + " frames=" + blk + " bufBlocks=" + bufs
                + " trim=" + tr + " ---");

        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
                String why = "";
                try {
                    why = runPipeline(m, blk, bufs, tr, code, data);
                } catch (Throwable t) {
                    why = "异常：" + t;
                    log("ERR exception " + t);
                } finally {
                    releaseAll();
                    active = false;
                    exitReason = why;
                    status = "已停止 · " + why;
                    log("--- stop: " + why + " ---");
                    stopSelf();
                }
            }
        }, "x176-audio");
        worker.start();
    }

    /** @return 结束原因（面向用户的一句话） */
    private String runPipeline(int m, int blk, int bufs, double tr, int code, Intent data) {
        final boolean submix = getSharedPreferences("x176", MODE_PRIVATE)
                .getBoolean("shizuku_mode", false);
        submixMode = submix;
        if (submix) log("capture mode = REMOTE_SUBMIX (shizuku)");
        if (m != MODE_TONE) {
            if (Build.VERSION.SDK_INT < 29 && !submix) {
                return "需要 Android 10+（AudioPlaybackCapture）";
            }
            if (submix) {
                String auth = ShizukuCapture.prepare(CaptureService.this);
                log("shizuku prepare: " + (auth.isEmpty() ? "RECORD_AUDIO_OUTPUT allow" : auth));
                if (!auth.isEmpty()) return "Shizuku 依赖运行未就绪：" + auth;
                int recBuf = recordBufferSize(blk);
                if (!openRecordSubmix(recBuf)) {
                    // 真机实测（ColorOS 12 / Android 12）：AudioFlinger 直接拒绝建 REMOTE_SUBMIX 录音轨
                    // （createRecord_l status -1），属系统策略限制，不是权限没放行。
                    // 自动关掉开关，免得用户卡在一个永远起不来的模式里。
                    getSharedPreferences("x176", MODE_PRIVATE).edit()
                            .putBoolean("shizuku_mode", false).apply();
                    log("REMOTE_SUBMIX 建轨被系统拒绝，已自动关闭 Shizuku 模式");
                    return "系统混音（REMOTE_SUBMIX）初始化失败：本机系统不允许这条通路。"
                            + "已自动切回投屏采集，请再点一次「启用」";
                }
            } else {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                if (mpm == null) return "系统无 MediaProjection 服务";

                projection = mpm.getMediaProjection(code, data);
                if (projection == null) return "投屏授权无效，请重新启用";
                projectionActive = true;
                log("projection ok");

                projection.registerCallback(projectionCb = new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        log("projection onStop");
                        notifyResume();
                        requestStop("系统结束了投屏会话");
                    }
                }, new Handler(Looper.getMainLooper()));

                captureCfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();

                int recBuf = recordBufferSize(blk);
                if (!openRecord(recBuf)) {
                    return "AudioRecord 初始化失败";
                }
            }
        }

        track = buildTrack(blk, bufs);
        // 快速通道没命中时会退回 211 ms 的深缓冲（延时 290 ms）。
        // 重建一次通常就能拿到，代价是 200 ms，比整段会话都高延时划算。
        for (int attempt = 1; attempt <= 2
                && track != null
                && track.getState() == AudioTrack.STATE_INITIALIZED
                && track.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_NONE; attempt++) {
            log("track 快速通道未命中，重建 #" + attempt);
            try {
                track.release();
            } catch (Throwable ignored) {
            }
            track = null;
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
            }
            track = buildTrack(blk, bufs);
        }

        if (track == null || track.getState() != AudioTrack.STATE_INITIALIZED) {
            return "AudioTrack 初始化失败";
        }

        if (m != MODE_BYPASS) {
            Dsp.start(SAMPLE_RATE);
            log("dsp started, " + Dsp.version());

            short[] zero = new short[blk * 2];
            long bt = System.nanoTime();
            for (int i = 0; i < 100; i++) Dsp.processPcm(zero, blk);
            threadBenchUs = (System.nanoTime() - bt) / 1000.0 / (100.0 * blk);
            log(String.format(Locale.US, "thread bench: %.3f us/sample (prio=%d, 100 blocks)",
                    threadBenchUs, Process.getThreadPriority(Process.myTid())));
        }

        track.play();
        trackPlaying = true;
        log("track.play state=" + track.getPlayState());
        if (record != null) {
            record.startRecording();
            log("record.startRecording state=" + record.getRecordingState());
            if (submix && record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                return "系统混音采集被拒绝（Shizuku 未放行 RECORD_AUDIO_OUTPUT）";
            }
        }

        // REMOTE_SUBMIX 已经把整机输出改道到采集端，原声本来就不在扬声器上，
        // 所以这个模式不需要再挂 DynamicsProcessing 去压原声。
        if (muteOriginal && m != MODE_TONE && !submix) {
            // 不再以「Shizuku 是否活着」作为启动条件：只要 DUMP 授权到位，
            // 会话枚举走裸 binder，Shizuku 死活与静音无关。
            muter = new SessionMuter();
            muter.start();
            // 进程刚重启时系统未必已把我们绑上，主动请求一次（已授权才有效）
            if (MediaWatch.granted(this)) MediaWatch.nudge(this);
            log("muter started, backend=" + SessionSource.describe()
                    + " auth=" + Auth.status(this)
                    + " mediaWatch=" + MediaWatch.report());
        }

        final short[] pcm = new short[blk * 2];
        final int blkSamples = blk * 2;

        // ---- 采集线程：只管 read → ring，绝不被处理耗时拖住 ----
        final Ring ring = new Ring(1 << 15);          // 32768 样本 ≈ 341 ms
        final int targetSamples = Math.max(blkSamples,
                (int) (delayMs * SAMPLE_RATE / 1000.0) * 2);
        Thread capThread = null;

        if (m != MODE_TONE) {
            capThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
                    short[] cb = new short[blkSamples];
                    int reopens = 0;
                    int fails = 0;
                    while (!stop) {
                        int n = record.read(cb, 0, blkSamples, AudioRecord.READ_BLOCKING);
                        if (n <= 0) {
                            fails++;
                            log("ERR record.read=" + n);
                            if (n == AudioRecord.ERROR_DEAD_OBJECT) {
                                if (reopens >= 3) {
                                    captureError = "采集对象被系统回收 (DEAD_OBJECT)，重试 3 次仍失败";
                                    stop = true;
                                    break;
                                }
                                reopens++;
                                log("WARN reopen record #" + reopens);
                                try {
                                    record.release();
                                } catch (Throwable ignored) {
                                }
                                record = null;
                                if (!reopenRecord(recordBufferSize(blk))) {
                                    captureError = "重开会话失败";
                                    stop = true;
                                    break;
                                }
                                record.startRecording();
                                log("record reopened state=" + record.getRecordingState());
                                continue;
                            }
                            if (fails > 50) {
                                captureError = "采集连续失败 (read=" + n + ")";
                                stop = true;
                                break;
                            }
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException ignored) {
                                break;
                            }
                            continue;
                        }
                        fails = 0;
                        ring.write(cb, n);
                    }
                }
            }, "x176-capture");
            capThread.start();

            // 让缓冲先填到目标深度（delay=0 时就是一个块）
            long waitUntil = System.nanoTime() + 2_000_000_000L;
            while (!stop && ring.size() < targetSamples && System.nanoTime() < waitUntil) {
                try {
                    Thread.sleep(2);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }

        long t0 = System.nanoTime();
        long blocks = 0;
        long samples = 0;
        double usSum = 0;
        double usMax = 0;
        long readErrors = 0;
        long writeErrors = 0;
        double inPeak = 0;
        double outPeak = 0;
        long lastPublish = 0;
        long lastLog = 0;
        long lastCurve = 0;
        int secIn = 0;
        int secOut = 0;
        underruns = 0;
        double phase = 0;
        // 启动淡入：50 ms。任何来源的首块瞬态（引擎冷启动、轨道欠载补零、
        // 升级后重建音频通路）都会被这条斜坡吃掉，不会变成"啪"的一声。
        double fade = 0.0;
        // duck = 静音失效时的让路系数：1 = 正常输出，0 = 完全闭嘴（宁可旁路也不要双声）
        double duck = 1.0;
        long switchUntil = 0;      // 脚本切换窗口：这段时间让路，避免把两段不同的历史拼在一起
        final double fadeStep = 1.0 / (SAMPLE_RATE * 0.05);
        final short[] dry = new short[blk * 2];
        final double dphase = 2.0 * Math.PI * 440.0 / SAMPLE_RATE;

        status = "已启用 · " + modeName(m) + " · " + blk + " 帧";

        while (!stop) {
            int n;
            if (m == MODE_TONE) {
                for (int i = 0; i < blk; i++) {
                    int v = (int) Math.round(Math.sin(phase) * 0.25 * 32767.0);
                    phase += dphase;
                    if (phase > 2 * Math.PI) phase -= 2 * Math.PI;
                    pcm[2 * i] = (short) v;
                    pcm[2 * i + 1] = (short) v;
                }
                n = blkSamples;
            } else {
                // 目标深度随滑杆实时变化：加大延迟 = 给处理线程留更多时间
                int target = Math.max(blkSamples,
                        (int) (CaptureService.delayMs * SAMPLE_RATE / 1000.0) * 2);
                long deadline = System.nanoTime() + 800_000_000L;
                while (!stop && ring.size() < target && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
                if (ring.size() >= blkSamples) {
                    ring.read(pcm, blkSamples);
                } else {
                    java.util.Arrays.fill(pcm, (short) 0);
                    underruns++;
                    if (underruns % 50 == 1) log("WARN buffer underrun #" + underruns);
                }
                n = blkSamples;
                if (captureError != null) return captureError;
            }

            int fr = n / 2;

            // r68-B 观测：输入侧响度，必须在脚本处理之前取（处理后会变成"我们的输出"）。
            // 测试音模式排除在外，否则自己放的正弦会一直把 loudAtMs 刷新成"有声"。
            if (m != MODE_TONE) {
                int blkIn = 0;
                for (int i = 0; i < n; i++) {
                    int v0 = pcm[i];
                    if (v0 < 0) v0 = -v0;
                    if (v0 > blkIn) blkIn = v0;
                }
                if (blkIn > LOUD_FLOOR) {
                    loudAtMs = SystemClock.elapsedRealtime();
                    silentBlocks = 0;
                } else if (silentBlocks < 1_000_000) {
                    silentBlocks++;
                }
            }

            final int mixNow = CaptureService.mix;
            if (m == MODE_FULL && mixNow < 100) {
                System.arraycopy(pcm, 0, dry, 0, n);   // 留一份干声做并行混合
            }

            // dev 构建的块级计量；release 的 DevConfig.ON 是编译期 false，分支不会进入
            if (DevConfig.ON) DevTap.in(pcm, n, m);

            long a = System.nanoTime();
            // 换链判断必须放在模式分支之外：以前只在 MODE_FULL 里调用，测试音/旁路模式下
            // 切脚本会把 pendingChain 一直挂着，直到切回完整链路才安装，用户看到的就是「切了没反应」。
            if (ScriptManager.pollSwitch()) {
                switchUntil = System.nanoTime() + 120_000_000L;   // 120 ms 让路
            }
            if (m == MODE_FULL) {
                // 用户脚本优先；没有脚本或处理失败就退回内置引擎
                if (!ScriptManager.process(pcm, fr)) Dsp.processPcm(pcm, fr);
            } else if (m != MODE_BYPASS) {
                Dsp.processPcm(pcm, fr);
            }
            double us = (System.nanoTime() - a) / 1000.0;
            usSum += us;
            if (us > usMax) usMax = us;
            blocks++;
            samples += fr;
            if (DevConfig.ON) DevTap.perf(us, fr);

            // 增益/干湿比读静态字段：运行中拖滑杆立刻生效
            final double g = (m == MODE_FULL) ? CaptureService.trim : 1.0;
            final boolean limit = (m == MODE_FULL);
            final double wet = mixNow / 100.0;
            final double dryGain = 1.0 - wet;
            int blkPeak = 0;
            // 只要"要求静音"但实际没有可用的静音器（Shizuku 未授权 / 一个会话都没挂上），
            // 就必须给自己让路，否则一定是双声
            final boolean switching = System.nanoTime() < switchUntil;
            final boolean muteDead = (m != MODE_TONE && muteOriginal && !submix
                    && (muter == null || muter.ducked));
            // 还有会话没被压掉：原声在响，我们也在输出同一段音频 → 叠加约 +6 dB，
            // 且原声带系统音效、处理声不带，听感是「突然变响且音色变了」。
            // 这种窗口正常只有几十毫秒（poll 内就补挂了），挂不上时最多忍 AVOID_WINDOW_MS。
            final boolean overlap = (m != MODE_TONE && muteOriginal && !submix
                    && muter != null && !muter.ducked && muter.overlapping());
            // 疑似切歌（元数据变化）：原声马上要响、新会话还没压掉。
            // 这时不做全静音（那会变成空白），而是把输出压到 -12 dB：
            // 叠加总响度从 +6 dB 降到约 +2 dB，听感上以原声为主，压掉后立刻恢复。
            final boolean avoid = (m != MODE_TONE && muteOriginal && !submix
                    && muter != null && !muter.ducked && muter.avoiding());
            final double duckTarget = (switching || muteDead || overlap) ? 0.0
                    : (avoid ? 0.25 : 1.0);
            // 让路原因要能被人看见：静音失效时听到的其实是系统原声，不是脚本输出。
            duckReason = switching ? "切换中"
                    : (muteDead ? "原声静音未生效"
                    : (overlap ? "新会话待接管"
                    : (avoid ? "切歌降让" : "")));

            for (int i = 0; i < n; i++) {
                if (m != MODE_TONE) {
                    int ai = Math.abs(pcm[i]);
                    if (ai > inPeak) inPeak = ai;
                    if (ai > secIn) secIn = ai;
                }
                double w = pcm[i] / 32768.0;
                double v = w;
                if (limit && dryGain > 0.0) {
                    v = w * wet + (dry[i] / 32768.0) * dryGain;
                }
                v *= g;
                // 计量点放在让路/淡入之前：输出条反映引擎真正产出的电平，
                // 原声静音降级时也不会显示成 -120 的假死状态。
                int pre = (int) (Math.abs(v) * 32768.0);
                if (pre > outPeak) outPeak = pre;
                if (pre > blkPeak) blkPeak = pre;
                v *= fade * duck;
                if (limit && (v > 0.92 || v < -0.92)) v = softClip(v);
                int s = (int) Math.round(v * 32768.0);
                if (s > 32767) s = 32767;
                if (s < -32768) s = -32768;
                pcm[i] = (short) s;
                if (fade < 1.0) {
                    fade += fadeStep;
                    if (fade > 1.0) fade = 1.0;
                }
                if (duck < duckTarget) {
                    duck += fadeStep;
                    if (duck > duckTarget) duck = duckTarget;
                } else if (duck > duckTarget) {
                    duck -= fadeStep;
                    if (duck < duckTarget) duck = duckTarget;
                }
                int ao = Math.abs(s);
                if (ao > secOut) secOut = ao;
            }
            outDucked = duck < 0.9;

            if (DevConfig.ON) DevTap.out(pcm, n, m);

            // V4 调参台实时旁路：处理后的 PCM（post-EQ），enabled=false 时零开销
            AudioTap.write(pcm, n);

            // 波形环：一块一个点（纯展示，无额外采集）
            WAVE[wavePos % WAVE.length] = blkPeak / 32768f;
            wavePos++;

            int off = 0;
            while (off < n) {
                int w = track.write(pcm, off, n - off, AudioTrack.WRITE_BLOCKING);
                if (w <= 0) {
                    writeErrors++;
                    log("ERR track.write=" + w);
                    break;
                }
                off += w;
            }
            if (writeErrors > 50) return "输出连续失败（write<0）";

            long now = System.nanoTime();
            if (now - lastCurve > 1_000_000_000L) {
                lastCurve = now;
                curve(String.format(Locale.US, "%5.1fs in=%6.1f out=%6.1f peakOut=%.4f",
                        (now - t0) / 1e9, db(secIn), db(secOut), secOut / 32768.0));
                secIn = 0;
                secOut = 0;
            }
            if (now - lastPublish > 250_000_000L) {
                lastPublish = now;
                // 两个峰值都按 250ms 窗口计，否则输入会永远停在历史最高点
                final double winIn = inPeak, winOut = outPeak;
                publish(t0, blocks, samples, usSum, usMax, readErrors, writeErrors, winIn, winOut, m, blk);
                inPeak = 0;
                outPeak = 0;
            }
            if (now - lastLog > 5_000_000_000L) {
                lastLog = now;
                log(String.format(Locale.US,
                        "5s blocks=%d usPerSample=%.3f usMax=%.3f in=%.1fdB out=%.1fdB rdErr=%d wrErr=%d",
                        blocks, samples > 0 ? usSum / samples : 0, usMax,
                        db(inPeak), db(outPeak), readErrors, writeErrors));
            }
        }
        return exitReason.isEmpty() ? "已停止" : exitReason;
    }

    /** 0.92 以上才介入的软限幅，保证 |y| < 1，听感上是压缩而不是削平的爆音。 */
    private static double softClip(double v) {
        final double k = 0.92;
        if (v > k) {
            double e = (v - k) / (1.0 - k);
            return k + (1.0 - k) * 0.999 * Math.tanh(e * 1.2) / 3.0;
        }
        if (v < -k) {
            return -softClip(-v);
        }
        return v;
    }

    private static double db(double peak16) {
        double d = peak16 / 32768.0;
        return d > 1e-6 ? 20 * Math.log10(d) : -120;
    }

    private void publish(long t0, long blocks, long samples, double usSum, double usMax,
                         long readErrors, long writeErrors, double inPeak, double outPeak,
                         int m, int blk) {
        double secs = (System.nanoTime() - t0) / 1e9;
        double usPerSample = samples > 0 ? usSum / samples : 0;
        double budget = 1e6 / SAMPLE_RATE;
        double blockBudgetMs = budget * blk / 1000.0;
        CaptureService.usPerSample = usPerSample;
        budgetPct = usPerSample / budget * 100.0;
        worstBlockUs = usMax;
        xrun = (int) underruns;
        readErr = (int) readErrors;
        writeErr = (int) writeErrors;
        pubN++;
        pubT = android.os.SystemClock.elapsedRealtime();

        status = String.format(Locale.US, "已启用 · %s · %d 帧 · 运行 %.1f s%s",
                modeName(m), blk, secs,
                outDucked ? " · 输出让路" + (duckReason.isEmpty() ? "" : "（" + duckReason + "）") : "");

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "块数       %d%n", blocks));
        sb.append(String.format(Locale.US, "每样本     %.3f µs  (预算 %.2f µs, %.1f%% 占用)%n",
                usPerSample, budget, usPerSample / budget * 100));
        sb.append(String.format(Locale.US, "单块最慢   %.3f ms  (预算 %.2f ms)%n",
                usMax / 1000.0, blockBudgetMs));
        if (threadBenchUs > 0) {
            sb.append(String.format(Locale.US, "线程基准   %.3f µs/样本%n", threadBenchUs));
        }
        sb.append(String.format(Locale.US, "采集异常   %d%n", readErrors));
        sb.append(String.format(Locale.US, "输出异常   %d%n", writeErrors));
        sb.append(String.format(Locale.US, "缓冲欠载   %d  (延迟 %d ms)%n", underruns, delayMs));
        inDb = db(inPeak);
        outDb = db(outPeak);
        if (m != MODE_TONE) {
            sb.append(String.format(Locale.US, "输入电平   %.1f dBFS%n", inDb));
        }
        sb.append(String.format(Locale.US, "输出电平   %.1f dBFS（引擎产出）%n", outDb));
        sb.append("输出属性   ").append(spatialMode.isEmpty() ? "（尚未建立）" : spatialMode).append('\n');
        if (outDucked) {
            if ("原声静音未生效".equals(duckReason)) {
                sb.append("输出让路   是 — 原声静音没生效，已把自己静音以免双声\n");
                sb.append("           注意：此时听到的是系统原声，不是脚本输出\n");
            } else {
                sb.append("输出让路   是 — 换链中，短暂让路\n");
            }
        }
        sb.append("脚本       ").append(ScriptManager.activeName());        if (ScriptManager.building()) sb.append("（编译中…）");
        if (!ScriptManager.lastError().isEmpty()) sb.append("  ! ").append(ScriptManager.lastError());
        sb.append('\n');
        if (muter != null) {
            sb.append("原声静音   ").append(muter.status);
        } else {
            sb.append("原声静音   未启用");
        }
        stats = sb.toString();
    }

    // ------------------------------------------------------------------ 收尾

    private void requestStop(final String why) {
        if (stop) return;
        stop = true;
        exitReason = why;
        status = "已停止 · " + why;
        stopSelf();
    }

    private void releaseAll() {
        if (muter != null) {
            try {
                muter.stop();
            } catch (Throwable ignored) {
            }
            muter = null;
        }

        try {
            if (record != null) {
                try {
                    if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) record.stop();
                } catch (Throwable ignored) {
                }
                record.release();
            }
        } catch (Throwable ignored) {
        } finally {
            record = null;
        }

        try {
            if (track != null) {
                try {
                    if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) track.stop();
                } catch (Throwable ignored) {
                }
                track.release();
            }
        } catch (Throwable ignored) {
        } finally {
            track = null;
        }

        try {
            if (projection != null && projectionCb != null) {
                // 必须先解注册再 stop，否则 stop() 会触发自己的 onStop → requestStop，
                // 把「正常收尾」记成「系统结束了投屏会话」。
                try {
                    projection.unregisterCallback(projectionCb);
                } catch (Throwable ignored) {
                }
            }
            if (projection != null) projection.stop();
        } catch (Throwable ignored) {
        } finally {
            projection = null;
            projectionCb = null;
            projectionActive = false;
            trackPlaying = false;
            trackState = -1;
        }
    }
}
