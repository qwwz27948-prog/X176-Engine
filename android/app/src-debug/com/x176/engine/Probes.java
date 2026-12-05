package com.x176.engine;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.x176.engine.dev.ProbeResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 探针层（v5）：一次只查一个子系统，返回可判定的 checks。
 *
 * <p>共同纪律：
 *   · 默认只读；tone 注入必须 {@code inject=true}，结束后停掉测试音；
 *   · 读 View 的探针在主线程执行，单次限定 id 列表；
 *   · 每一条 check 的 detail 必须能直接看出「哪一项不成立」，不能只写 "fail"。
 */
final class Probes {

    private Probes() {
    }

    static ProbeResult run(Context ctx, Activity act, String name, JSONObject a) {
        ProbeResult r;
        switch (name) {
            case "script":
                r = script(ctx);
                break;
            case "engine":
                r = engine(ctx);
                break;
            case "chain":
                r = chain(ctx);
                break;
            case "input":
                r = input(ctx);
                break;
            case "output":
                r = output(ctx);
                break;
            case "tone":
                r = tone(ctx, a);
                break;
            case "projection":
                r = projection(ctx);
                break;
            case "shizuku":
                r = shizuku(ctx);
                break;
            case "audio":
                r = audio(ctx);
                break;
            case "perf":
                r = perf(ctx, a);
                break;
            case "ui":
                r = ui(ctx, act, a);
                break;
            case "all":
                r = all(ctx, act);
                break;
            default:
                r = new ProbeResult("all")
                        .add("name", false, "未知探针：" + name)
                        .hint("可用：script engine chain input output tone projection shizuku audio perf ui all");
                break;
        }
        return r.done();
    }

    // ------------------------------------------------------------------ script

    private static ProbeResult script(Context ctx) {
        ProbeResult r = new ProbeResult("script");
        List<String> mount = mountList(ctx);
        if (mount.isEmpty()) {
            r.add("builtin", Dsp.isLoaded(), Dsp.isLoaded() ? "内置引擎 " + Dsp.version() : Dsp.loadError());
            int[] sec = assetSections(ctx);
            r.add("sections", sec[0] > 0 && sec[1] > 0,
                    "内置 assets/x176.eel init=" + sec[0] + " sample=" + sec[1]);
            r.hint("当前没有挂载用户脚本；这条只验证内置引擎与内置脚本分段");
            return r;
        }
        String base = mount.get(0);
        File eel = new File(ScriptStore.dir(ctx), base + ".eel");
        File c = ScriptStore.siblingC(eel);
        r.add("file", eel.isFile(), eel.isFile()
                ? "存在 " + eel.getName() + " (" + eel.length() + " B)"
                : "缺失 " + eel.getAbsolutePath());
        if (!eel.isFile()) {
            r.hint("重新导入 " + base + ".eel，或从挂载集里移除");
            return r;
        }
        int[] sec = sections(eel);
        r.add("sections", sec[0] > 0 && sec[1] > 0, "init=" + sec[0] + " sample=" + sec[1]);

        boolean fresh = c != null && c.isFile() && c.length() > 0
                && c.lastModified() > eel.lastModified();
        long gap = c != null && c.isFile() ? (c.lastModified() - eel.lastModified()) : 0;
        r.add("freshness", fresh, c == null || !c.isFile()
                ? "缺少转译产物 " + (c == null ? "?" : c.getName())
                : (fresh ? "c 比 eel 新 " + gap + " ms" : "c 比 eel 旧 " + (-gap) + " ms（stale）"));

        String ctext = c != null && c.isFile() ? safeText(c) : "";
        boolean symbols = ctext.contains("x176_engine_start") && ctext.contains("x176_engine_process");
        r.add("symbols", symbols, symbols
                ? "x176_engine_start / x176_engine_process 均可解析"
                : "产物缺少导出符号（长度 " + ctext.length() + " B）");

        boolean fast = symbols && !ctext.contains("if (i < 0 || i >= MEM_SIZE) return _x176_oob(2);");
        r.add("profile", fast, fast ? "性能档（无逐次范围检查）" : "安全档 / 未转译");

        String err = ScriptManager.lastError();
        r.add("lastError", err.isEmpty(), err.isEmpty() ? "无错误" : err);
        r.add("compileMs", ScriptManager.lastCompileMs() >= 0,
                ScriptManager.lastCompileMs() + " ms（最近一次整链编译）");
        if (!fresh) r.hint("重新 mount，或检查 ScriptStore.rebuild 的 mtime 判定");
        return r;
    }

    // ------------------------------------------------------------------ engine

    private static ProbeResult engine(Context ctx) {
        ProbeResult r = new ProbeResult("engine");
        r.add("dspLoaded", Dsp.isLoaded(), Dsp.isLoaded() ? Dsp.version() : Dsp.loadError());
        long mem = -1;
        try {
            mem = Dsp.memSize();
        } catch (Throwable ignored) {
        }
        r.add("memSize", mem >= 700000, mem + " 字节（脚本上限 700000）");
        r.add("tccLoaded", Tcc.isLoaded(), Tcc.isLoaded() ? "编译器已加载" : Tcc.loadError());
        r.add("active", true, CaptureService.active
                ? "运行中 · " + CaptureService.status : "未运行 · " + CaptureService.status);
        r.add("mode", true, CaptureService.modeName(CaptureService.mode));

        int fault = ScriptManager.fault();
        r.add("fault", fault == 0, "fault=" + fault + "（脚本越界/非法下标错误码）");
        int xrun = CaptureService.xrun;
        r.add("xrun", xrun == 0, "xrun=" + xrun + "（缓冲欠载累计）");
        if (!Dsp.isLoaded()) r.hint("原生库未加载：" + Dsp.loadError());
        else if (fault != 0) r.hint("脚本生成了越界访问：probe script 看转译产物，或重新 mount");
        return r;
    }

    // ------------------------------------------------------------------ chain

    private static ProbeResult chain(Context ctx) {
        ProbeResult r = new ProbeResult("chain");
        List<String> mount = mountList(ctx);
        r.add("count", true, "挂载集 " + mount.size() + " 级：" + mount);
        if (mount.isEmpty()) {
            r.hint("当前是内置引擎（不是级联）");
        }
        String[] levels = ScriptManager.levelReport();
        for (int i = 0; i < mount.size(); i++) {
            String base = mount.get(i);
            File eel = new File(ScriptStore.dir(ctx), base + ".eel");
            File c = ScriptStore.siblingC(eel);
            boolean ok = eel.isFile() && c != null && c.isFile() && c.length() > 0
                    && c.lastModified() > eel.lastModified();
            String detail = "文件=" + (eel.isFile() ? eel.length() + "B" : "缺失")
                    + " 产物=" + (c != null && c.isFile() ? c.length() + "B" : "缺失");
            if (i < levels.length && levels[i] != null) detail += " 编译=" + levels[i];
            r.add("level" + i + ":" + base, ok, detail);
        }
        r.add("active", ScriptManager.mounted() == mount.size(),
                "已挂载 " + ScriptManager.mounted() + " / 期望 " + mount.size());
        r.add("lastError", ScriptManager.lastError().isEmpty(),
                ScriptManager.lastError().isEmpty() ? "无错误" : ScriptManager.lastError());
        return r;
    }

    // ------------------------------------------------------------------ input

    private static ProbeResult input(Context ctx) {
        ProbeResult r = new ProbeResult("input");
        if (!CaptureService.active || CaptureService.mode == CaptureService.MODE_TONE) {
            r.add("capture", false, CaptureService.active
                    ? "当前是 TONE 模式（不采集）" : "引擎未运行");
            r.hint("先用完整/直通模式启动，再跑 probe input");
            return r;
        }
        double[] w0 = DevTap.window();
        long f0 = DevTap.totalFrames();
        long x0 = CaptureService.xrun;
        sleep(320);
        double[] w1 = DevTap.window();
        long f1 = DevTap.totalFrames();
        long x1 = CaptureService.xrun;

        long frames = f1 - f0;
        r.add("data", frames > 0, "320 ms 内新增 " + frames + " 帧");
        double rms = w1[1];
        r.add("silence", rms > 1e-4, "RMS " + db(rms) + " dBFS"
                + (rms <= 1e-4 ? "（采集到的是静音）" : ""));
        r.add("dc", Math.abs(w1[4]) < 0.01, String.format(Locale.US, "直流偏移 %+.4f", w1[4]));
        r.add("clip", w1[5] < 0.001, String.format(Locale.US, "削顶比例 %.4f%%", w1[5] * 100));
        r.add("xrun", x1 == x0, "欠载 " + x0 + " -> " + x1);
        return r;
    }

    // ------------------------------------------------------------------ output

    private static ProbeResult output(Context ctx) {
        ProbeResult r = new ProbeResult("output");
        if (!CaptureService.active) {
            r.add("active", false, "引擎未运行");
            r.hint("先启动音频链路");
            return r;
        }
        r.add("track", CaptureService.trackState == android.media.AudioTrack.STATE_INITIALIZED,
                "AudioTrack state=" + CaptureService.trackState
                        + " buf=" + CaptureService.trackBufBytes + " B");
        r.add("playing", CaptureService.trackPlaying, "playState="
                + (CaptureService.trackPlaying ? "PLAYING" : "非 PLAYING"));
        long n0 = CaptureService.pubN;
        long w0 = CaptureService.writeErr;
        sleep(320);
        long n1 = CaptureService.pubN;
        long w1 = CaptureService.writeErr;
        r.add("publishing", n1 > n0, "publish " + n0 + " -> " + n1);
        r.add("writeErrors", w1 == w0, "write 错误 " + w0 + " -> " + w1);
        r.add("underrun", CaptureService.xrun == 0, "欠载累计 " + CaptureService.xrun
                + " · 缓冲 " + CaptureService.delayMs + " ms");
        if (CaptureService.trackState != android.media.AudioTrack.STATE_INITIALIZED) {
            r.hint("AudioTrack 没起来：看诊断日志里的 track minBuf / 快速通道");
        }
        return r;
    }

    // ------------------------------------------------------------------ tone

    private static ProbeResult tone(Context ctx, JSONObject a) {
        ProbeResult r = new ProbeResult("tone");
        boolean inject = a.optBoolean("inject", false);
        boolean wasActive = CaptureService.active;
        int prevMode = CaptureService.mode;

        if (inject) {
            if (CaptureService.active && CaptureService.mode != CaptureService.MODE_TONE) {
                r.add("inject", false, "正在运行完整/直通链路；停掉才能注入（无法自动恢复投屏 token）");
                r.hint("先 capture.stop，再 probe tone --inject");
                return r;
            }
            if (!CaptureService.active) {
                try {
                    ctx.startForegroundService(new Intent(ctx, CaptureService.class)
                            .setAction(CaptureService.ACTION_START)
                            .putExtra(CaptureService.EXTRA_MODE, CaptureService.MODE_TONE));
                    long deadline = SystemClock.elapsedRealtime() + 2500;
                    while (!CaptureService.active && SystemClock.elapsedRealtime() < deadline) sleep(50);
                } catch (Throwable t) {
                    r.add("inject", false, "启动测试音失败：" + t);
                    return r;
                }
                if (!CaptureService.active) {
                    r.add("inject", false, "测试音未启动：" + CaptureService.status);
                    return r;
                }
            }
            long w0 = DevTap.winN;
            long deadline = SystemClock.elapsedRealtime() + 2000;
            while (DevTap.winN < w0 + 2 && SystemClock.elapsedRealtime() < deadline) sleep(50);
        }

        if (!CaptureService.active || CaptureService.mode != CaptureService.MODE_TONE) {
            r.add("mode", false, "当前不是 TONE 模式（mode="
                    + CaptureService.modeName(CaptureService.mode) + "）");
            r.hint("probe tone --inject 会临时起 440 Hz 测试音");
            return r;
        }
        double[] w = DevTap.window();
        double hz = w[6];                    // 输出侧过零率（不是在数生成器）
        double hzIn = w[3];
        double outDb = CaptureService.outDb;
        r.add("mode", true, "TONE · 440 Hz 生成 · " + CaptureService.SAMPLE_RATE + " Hz");
        r.add("toneHz", Math.abs(hz - 440) <= 5,
                String.format(Locale.US, "输出过零率 %.1f Hz（输入 %.1f，期望 440±5）", hz, hzIn));
        // TONE 不采集，inDb 保持 -120；输出电平才是链路结果
        r.add("outDb", Math.abs(outDb + 12.0) <= 6.0,
                String.format(Locale.US, "输出 %.1f dBFS（期望约 -12 dBFS，软限幅前）", outDb));
        r.add("engineRan", CaptureService.active,
                "引擎产出了 " + db(w[2]) + " dBFS 的 RMS（生成器幅度 0.25）");

        if (inject && !wasActive) {
            // 原来没在跑：把测试音停掉，恢复“未启用”
            try {
                ctx.stopService(new Intent(ctx, CaptureService.class));
                CaptureService.mode = prevMode;
            } catch (Throwable ignored) {
            }
            r.hint("测试音已停；注入前链路本来就没运行，已恢复为未启用");
        } else if (inject) {
            r.hint("测试音仍在运行（注入前就是 TONE）；capture.stop 可停");
        }
        return r;
    }

    // ------------------------------------------------------------------ projection

    private static ProbeResult projection(Context ctx) {
        ProbeResult r = new ProbeResult("projection");
        boolean submix = prefs(ctx).getBoolean("shizuku_mode", false);
        r.add("mode", true, submix ? "Shizuku / REMOTE_SUBMIX" : "投屏采集 (AudioPlaybackCapture)");
        if (submix) {
            r.add("session", CaptureService.active || !CaptureService.status.startsWith("已启用"),
                    "不需要 MediaProjection token");
        } else {
            boolean ok = CaptureService.projectionActive || !CaptureService.active;
            r.add("session", ok, CaptureService.active
                    ? (CaptureService.projectionActive ? "MediaProjection 会话已建立"
                    : "有播放但没有活动的 MediaProjection 会话（需要重新授权一次）")
                    : "未运行：没有会话是正常的");
        }
        r.add("active", true, CaptureService.active ? CaptureService.status : "当前未运行");
        if (!submix && !CaptureService.projectionActive && CaptureService.active) {
            r.hint("有播放但没有投屏会话：检查 onActivityResult 的 data 是否丢失");
        }
        return r;
    }

    // ------------------------------------------------------------------ shizuku

    private static ProbeResult shizuku(Context ctx) {
        ProbeResult r = new ProbeResult("shizuku");
        boolean running = ShizukuCapture.running();
        boolean ready = ShizukuCapture.ready();
        boolean enabled = prefs(ctx).getBoolean("shizuku_mode", false);
        r.add("running", running, running ? "Shizuku 服务在运行" : "Shizuku 服务未运行");
        r.add("permission", ready, ready ? "已授权本应用" : "未授权（requestPermission 需要前台一次）");
        r.add("mode", true, enabled ? "开关=开（REMOTE_SUBMIX）" : "开关=关（投屏采集）");
        if (enabled && !ready) {
            r.hint("开关是开的但授权不在了：启动时会自动切回投屏采集");
        }
        return r;
    }

    // ------------------------------------------------------------------ audio

    private static ProbeResult audio(Context ctx) {
        ProbeResult r = new ProbeResult("audio");
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            r.add("service", false, "AudioManager 不可用");
            return r;
        }
        r.add("service", true, "AudioManager 可用");
        int outs = 0;
        StringBuilder dev = new StringBuilder();
        try {
            AudioDeviceInfo[] ds = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo d : ds) {
                if (d.isSink()) outs++;
                if (dev.length() > 0) dev.append(", ");
                dev.append(typeName(d.getType())).append('/').append(d.getSampleRates().length);
            }
        } catch (Throwable ignored) {
        }
        r.add("outputs", outs > 0, "输出设备 " + outs + " 个：" + dev);
        String sr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
        String fb = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER);
        r.add("sampleRate", "48000".equals(sr), "系统输出采样率 " + sr + " Hz（引擎固定 48000）");
        r.add("framesPerBuffer", fb != null && !fb.isEmpty(), "系统原生块 " + fb + " 帧");
        r.add("musicActive", true, "系统音乐活动=" + am.isMusicActive());
        return r;
    }

    // ------------------------------------------------------------------ perf

    private static ProbeResult perf(Context ctx, JSONObject a) {
        ProbeResult r = new ProbeResult("perf");
        int seconds = Math.max(1, Math.min(15, a.optInt("seconds", 3)));
        if (!CaptureService.active) {
            r.add("active", false, "引擎未运行");
            r.hint("先启动音频链路；perf 只测运行中的音频线程");
            return r;
        }
        boolean prevMeter = DevTap.metering;
        long[] h0 = DevTap.hist();
        long b0 = DevTap.perfBlocks();
        long n0 = CaptureService.pubN;
        long x0 = CaptureService.xrun;
        DevTap.metering = false;              // 不把探针自己的逐样本开销算进去
        try {
            sleep(seconds * 1000L);
        } finally {
            DevTap.metering = prevMeter;      // 任何异常都要恢复
        }
        long[] h1 = DevTap.hist();
        long b1 = DevTap.perfBlocks();
        long n1 = CaptureService.pubN;
        long x1 = CaptureService.xrun;

        long[] d = new long[h1.length];
        long blocks = 0;
        for (int i = 0; i < h1.length; i++) {
            d[i] = Math.max(0, h1[i] - h0[i]);
            blocks += d[i];
        }
        double budget = 1_000_000.0 / CaptureService.SAMPLE_RATE;   // µs/样本
        double blockBudget = budget * CaptureService.frames;        // µs/块
        double p50 = DevTap.percentile(d, 0.50);
        double p95 = DevTap.percentile(d, 0.95);
        double p99 = DevTap.percentile(d, 0.99);
        double worst = CaptureService.worstBlockUs;
        r.add("blocks", b1 > b0, (b1 - b0) + " 块 / " + seconds + " s（publish "
                + n0 + " -> " + n1 + "）");
        r.add("p50", p50 > 0, String.format(Locale.US, "%.3f µs/样本（预算 %.2f，%.1f%%）",
                p50, budget, p50 / budget * 100));
        r.add("p95", p95 > 0, String.format(Locale.US, "%.3f µs/样本（%.1f%% 预算）",
                p95, p95 / budget * 100));
        r.add("p99", p99 > 0 && p99 < budget * 0.8, String.format(Locale.US,
                "%.3f µs/样本（%.1f%% 预算，判据 <80%%）", p99, p99 / budget * 100));
        r.add("worstBlock", worst > 0 && worst < blockBudget,
                String.format(Locale.US, "%.3f ms/块（预算 %.2f ms）", worst / 1000.0,
                        blockBudget / 1000.0));
        r.add("underrun", x1 == x0, "欠载 " + x0 + " -> " + x1 + "（" + seconds + " s）");
        if (p99 >= budget * 0.8) r.hint("p99 接近预算：看 probe input/output 是否在 TONE 下也这样");
        return r;
    }

    // ------------------------------------------------------------------ ui

    private static final String[] DEFAULT_IDS = {
            "row_script", "btn_toggle", "card_tune", "tv_stats", "content"
    };

    private static ProbeResult ui(Context ctx, Activity act, JSONObject a) {
        ProbeResult r = new ProbeResult("ui");
        if (act == null) {
            r.add("activity", false, "没有前台 Activity（应用已退出？）");
            return r;
        }
        List<String> ids = new ArrayList<>();
        JSONArray arr = a.optJSONArray("ids");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) ids.add(arr.optString(i, ""));
        }
        if (ids.isEmpty()) ids.addAll(Arrays.asList(DEFAULT_IDS));

        final CountDownLatch latch = new CountDownLatch(1);
        final List<String> fids = ids;
        final String[] result = new String[1];
        DevChannel.main().post(() -> {
            try {
                result[0] = readViews(ctx, act, fids);
            } catch (Throwable t) {
                result[0] = "{\"error\":\"" + t + "\"}";
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (result[0] == null) {
            r.add("mainThread", false, "2 s 内没能回到主线程读 View");
            return r;
        }
        try {
            JSONObject o = new JSONObject(result[0]);
            JSONArray rows = o.optJSONArray("rows");
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                String name = row.optString("id", "?");
                boolean found = row.optBoolean("found", false);
                r.add(name, found, row.optString("detail", ""));
            }
        } catch (Throwable t) {
            r.add("parse", false, "读取结果失败：" + t);
        }
        return r;
    }

    /** 主线程执行：只读几何，不做 layout pass。 */
    private static String readViews(Context ctx, Activity act, List<String> ids) throws Exception {
        float density = ctx.getResources().getDisplayMetrics().density;
        JSONArray rows = new JSONArray();
        for (String id : ids) {
            JSONObject row = new JSONObject();
            row.put("id", id);
            int rid = ctx.getResources().getIdentifier(id, "id", ctx.getPackageName());
            View v = rid == 0 ? null : act.findViewById(rid);
            if (v == null) {
                row.put("found", false);
                row.put("detail", "找不到 id（R.id." + id + "）；检查布局里是否有这个控件");
                rows.put(row);
                continue;
            }
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            String bg;
            android.graphics.drawable.Drawable d = v.getBackground();
            if (d != null) {
                android.graphics.Rect b = d.getBounds();
                bg = "[" + b.left + "," + b.top + "," + b.right + "," + b.bottom + "]"
                        + " " + dp(b.width(), density) + "x" + dp(b.height(), density) + "dp";
            } else {
                bg = "null";
            }
            String detail = String.format(Locale.US,
                    "x=%d y=%d w=%s h=%s measuredH=%s vis=%d alpha=%.2f scale=%.2f/%.2f ty=%.1f bg=%s",
                    loc[0], loc[1], dp(v.getWidth(), density), dp(v.getHeight(), density),
                    dp(v.getMeasuredHeight(), density), v.getVisibility(), v.getAlpha(),
                    v.getScaleX(), v.getScaleY(), v.getTranslationY(), bg);
            row.put("found", true);
            row.put("detail", detail);
            rows.put(row);
        }
        JSONObject o = new JSONObject();
        o.put("rows", rows);
        return o.toString();
    }

    private static String dp(int px, float density) {
        return String.format(Locale.US, "%.0f", px / density);
    }

    // ------------------------------------------------------------------ all

    private static ProbeResult all(Context ctx, Activity act) {
        ProbeResult out = new ProbeResult("all");
        String[] names = {"script", "engine", "chain", "input", "output", "projection",
                "shizuku", "audio", "perf", "ui"};
        for (String n : names) {
            ProbeResult sub = run(ctx, act, n, new JSONObject());
            for (ProbeResult.Check c : sub.checks) {
                out.add(n + "." + c.name, c.ok, c.detail);
            }
            if (sub.hint != null && !sub.hint.isEmpty()) {
                out.add(n + ".hint", true, sub.hint);
            }
        }
        out.hint("tone 需要注入，不包含在 all 里；单跑 probe tone --inject");
        return out;
    }

    // ------------------------------------------------------------------ 小工具

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("x176", Context.MODE_PRIVATE);
    }

    private static List<String> mountList(Context ctx) {
        SharedPreferences p = prefs(ctx);
        List<String> out = new ArrayList<>();
        String s = p.getString("mount", "");
        if (s.isEmpty()) {
            String legacy = p.getString("script_file", "");
            if (!legacy.isEmpty()) out.add(legacy);
            return out;
        }
        for (String t : s.split(",")) {
            String v = t.trim();
            if (!v.isEmpty()) out.add(v);
        }
        return out;
    }

    private static int[] sections(File eel) {
        try {
            String[] ls = EelParams.lines(eel);
            int init = 0, sample = 0;
            for (int i = 0; i < ls.length; i++) {
                String t = ls[i].trim();
                if (init == 0 && t.startsWith("@init")) init = i + 1;
                if (sample == 0 && t.startsWith("@sample")) sample = i + 1;
            }
            return new int[]{init, sample};
        } catch (Throwable t) {
            return new int[]{0, 0};
        }
    }

    private static int[] assetSections(Context ctx) {
        try (java.io.InputStream is = ctx.getAssets().open("x176.eel")) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bos.size() < 4 * 1024 * 1024 && (n = is.read(buf)) > 0) bos.write(buf, 0, n);
            String[] ls = new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8)
                    .split("\n", -1);
            int init = 0, sample = 0;
            for (int i = 0; i < ls.length; i++) {
                String t = ls[i].trim();
                if (init == 0 && t.startsWith("@init")) init = i + 1;
                if (sample == 0 && t.startsWith("@sample")) sample = i + 1;
            }
            return new int[]{init, sample};
        } catch (Throwable t) {
            return new int[]{0, 0};
        }
    }

    private static String safeText(File f) {
        try {
            return new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String typeName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
                return "speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE:
                return "earpiece";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return "wired";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                return "bt-a2dp";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
                return "usb";
            default:
                return "type" + type;
        }
    }

    private static double db(double linear) {
        return linear > 1e-6 ? 20 * Math.log10(linear) : -120;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
