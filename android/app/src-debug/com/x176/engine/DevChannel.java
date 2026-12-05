package com.x176.engine;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.MediaStore;

import com.x176.engine.dev.DevSnapshot;
import com.x176.engine.dev.Json;
import com.x176.engine.dev.ProbeResult;
import com.x176.engine.dev.StateJson;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import com.x176.engine.eel.Eel2Cpp;

/**
 * 调试通道（dev 构建专属）。
 *
 * <p>位置：{@code /sdcard/Android/data/<pkg>/files/debug/}（外部私有目录，adb shell 可直接读写，
 * 不需要 run-as，也不需要 debuggable）。
 *
 * <pre>
 *   cmd.jsonl     客户端追加请求      {"cseq":42,"cmd":"param.set","args":{...}}
 *   resp.jsonl    设备端追加响应      一行一命令，含 delta / events / state / error
 *   events.jsonl  设备端追加事件      eseq 单调，t = elapsedRealtime
 *   state.json    设备端原子替换快照   每 250 ms 一次
 * </pre>
 *
 * <p>两条与契约强相关的实现选择：
 *   1. 命令按 cseq 串行处理；param.set 走 250 ms 防抖窗口，窗口内的多条合并成一次
 *      转译 + 重挂载，事件里 merged = 合并条数（B2 的判据）。
 *   2. resp.state 是命令执行完之后的那一次采样，整份复用；stats 的 delta 只有
 *      拿到 nTo &gt; nFrom 的新窗口才输出，绝不拿同一窗口相减。
 */
final class DevChannel {

    private static final String TRIGGER_CLI = "cli";
    private static final String TRIGGER_UI = "ui";
    private static final long PARAM_DEBOUNCE_MS = 250;
    private static final long STATE_PERIOD_MS = 250;
    private static final int CMD_POLL_MS = 40;

    private static final Object STATE_LOCK = new Object();
    private static final Object EVENT_LOCK = new Object();
    private static final ThreadLocal<List<Long>> CMD_EVENTS = new ThreadLocal<>();

    private static Context app;
    private static File dir, cmdFile, respFile, eventsFile, stateFile;
    private static WeakReference<Activity> actRef = new WeakReference<>(null);
    private static volatile boolean running;
    private static volatile long cseq, eseq;
    private static int linesSeen;
    private static volatile long compileCount;
    private static volatile String lastError = "";

    private static volatile Long selfScriptHash, selfDeviceHash;
    private static volatile Boolean selfPass;
    private static volatile Long selfMs;

    private static volatile String exportPath, exportMode;
    private static volatile Long exportSize, exportMtime;

    /** 音频线程不能写文件：script_mounted 先入队，由 publisher 落盘。 */
    private static final ConcurrentLinkedQueue<Json.Obj> PENDING = new ConcurrentLinkedQueue<>();

    /** .eel 解析缓存：state 每 250 ms 采一次，不能每次都重新跑 69 行正则。 */
    private static String cachePath = "";
    private static long cacheMtime = -1;
    private static List<EelParams.P> cacheParams = Collections.emptyList();
    private static int cacheInit, cacheSample;

    private DevChannel() {
    }

    // ------------------------------------------------------------------ 启动

    static void start(Activity act) {
        actRef = new WeakReference<>(act);
        if (running) return;
        app = act.getApplicationContext();
        File ext = app.getExternalFilesDir(null);
        File base = ext != null ? ext : app.getFilesDir();
        dir = new File(base, "debug");
        if (!dir.exists() && !dir.mkdirs()) {
            CaptureService.log("dev: 无法创建 " + dir);
            return;
        }
        cmdFile = new File(dir, "cmd.jsonl");
        respFile = new File(dir, "resp.jsonl");
        eventsFile = new File(dir, "events.jsonl");
        stateFile = new File(dir, "state.json");
        loadCursor();
        running = true;
        new Thread(DevChannel::loop, "x176-dev").start();
        new Thread(DevChannel::publisher, "x176-dev-pub").start();
        CaptureService.log("dev channel: " + dir.getAbsolutePath());
    }

    /** 重启后不重放旧命令：从现有行数之后开始读；cseq/eseq 从 state.json 恢复。 */
    private static void loadCursor() {
        try {
            if (stateFile.isFile()) {
                JSONObject o = new JSONObject(readText(stateFile));
                cseq = o.optLong("cseq", 0);
                eseq = o.optLong("eseq", 0);
                JSONObject c = o.optJSONObject("counters");
                if (c != null) compileCount = c.optLong("compile", 0);
            }
        } catch (Throwable ignored) {
        }
        linesSeen = readCmdLines().size();
    }

    // ------------------------------------------------------------------ 看门狗 / 快照

    private static void publisher() {
        while (running) {
            try {
                drainPending();
                writeState(buildStateJson());
            } catch (Throwable t) {
                CaptureService.log("dev state err " + t);
            }
            sleep(STATE_PERIOD_MS);
        }
    }

    private static void drainPending() {
        Json.Obj o;
        while ((o = PENDING.poll()) != null) {
            try {
                long e = emitRaw(o);
                CaptureService.log("dev event " + e);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String buildStateJson() {
        return StateJson.state(collect());
    }

    /** 从 "parse=12ms passes=.." 这类诊断串里取数值毫秒；取不到返回 -1。 */
    private static long statMs(String s, String key) {
        if (s == null) return -1;
        int i = s.indexOf(key + "=");
        if (i < 0) return -1;
        int j = i + key.length() + 1;
        int k = j;
        while (k < s.length()) {
            char c = s.charAt(k);
            if ((c >= '0' && c <= '9') || c == '.') k++;
            else break;
        }
        if (k == j) return -1;
        try {
            return Math.round(Double.parseDouble(s.substring(j, k)));
        } catch (Throwable t) {
            return -1;
        }
    }

    private static DevSnapshot collect() {
        DevSnapshot s = new DevSnapshot();
        s.pid = Process.myPid();
        s.t = SystemClock.elapsedRealtime();
        s.cseq = cseq;
        s.eseq = eseq;
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            s.verName = pi.versionName == null ? "?" : pi.versionName;
            s.verCode = (int) (android.os.Build.VERSION.SDK_INT >= 28
                    ? pi.getLongVersionCode() : pi.versionCode);
        } catch (Throwable ignored) {
        }

        List<String> mount = mountList();
        s.chain = mount;
        s.scriptName = ScriptManager.activeName();
        s.compileMs = ScriptManager.lastCompileMs();
        String bs = ScriptManager.lastStats();
        s.buildText = bs == null ? "" : bs;
        s.buildJavaMs = com.x176.engine.eel.Eel2Cpp.lastJavaMs();
        s.buildIrKb = com.x176.engine.eel.Eel2Cpp.lastIrKb();
        s.buildDeadFns = com.x176.engine.eel.Eel2Cpp.lastDeadFns();
        s.buildMemCheck = ScriptManager.irMemCheck();
        s.buildParseMs = statMs(bs, "parse");
        s.buildPassesMs = statMs(bs, "passes");
        s.buildPrintMs = statMs(bs, "print");
        s.buildSplitMs = statMs(bs, "split");
        s.buildChunkParseMs = statMs(bs, "parse2");
        s.buildCodegenMs = statMs(bs, "codegen");
        s.buildLinkMs = statMs(bs, "link");
        s.buildCacheHit = bs != null && bs.contains("cache-hit");
        s.backend = ScriptManager.backendCode();
        s.backendRequested = ScriptManager.requestedBackend();
        s.backendFallback = ScriptManager.backendFallback();
        s.backendReason = ScriptManager.backendReason();
        s.compileCount = compileCount;
        s.lastError = lastErrorNow();

        // 第一级脚本：sections / 字节数 / 参数
        File f = mount.isEmpty() ? null : new File(ScriptStore.dir(app), mount.get(0) + ".eel");
        if (f != null && f.isFile()) {
            s.scriptBytes = f.length();
            refreshCache(f);
            s.initLine = cacheInit;
            s.sampleLine = cacheSample;
        } else if (mount.isEmpty()) {
            int[] sec = assetSections();
            s.initLine = sec[0];
            s.sampleLine = sec[1];
            cacheParams = Collections.emptyList();
        } else {            cacheParams = Collections.emptyList();
        }

        if (ScriptManager.building()) {
            s.scriptState = "compiling";
        } else if (!ScriptManager.lastError().isEmpty() && ScriptManager.mounted() == 0) {
            s.scriptState = "failed";
        } else if (!mount.isEmpty() && (f == null || !f.isFile())) {
            s.scriptState = "missing";
        } else if (CaptureService.active) {
            s.scriptState = "running";
        } else {
            s.scriptState = "ready";
        }

        s.engineActive = CaptureService.active;
        s.engineMode = modeName(CaptureService.mode);
        s.sampleRate = CaptureService.SAMPLE_RATE;
        s.blockSize = CaptureService.frames;
        s.latencyMs = Math.round((CaptureService.frames * 1000.0 / CaptureService.SAMPLE_RATE
                + CaptureService.delayMs) * 100.0) / 100.0;
        s.fault = ScriptManager.fault();
        s.xrun = CaptureService.xrun;
        s.inDb = CaptureService.active ? CaptureService.inDb : -120;
        s.outDb = CaptureService.active ? CaptureService.outDb : -120;
        s.statsT = CaptureService.pubT > 0 ? CaptureService.pubT : s.t;
        s.statsN = CaptureService.pubN;
        s.usPerSample = CaptureService.usPerSample;
        s.budgetPct = CaptureService.budgetPct;
        s.worstBlockUs = CaptureService.worstBlockUs;

        double[] win = DevTap.window();
        s.rmsInDb = CaptureService.active ? db(win[1]) : -120;
        s.rmsOutDb = CaptureService.active ? db(win[2]) : -120;
        if (CaptureService.active && CaptureService.mode == CaptureService.MODE_TONE
                && win[2] > 1e-5) {
            // 输出侧过零率：证明 440 Hz 真的穿过了引擎，而不是只看生成器
            s.toneHz = Math.round(win[6] * 10.0) / 10.0;
        }

        ParamSheet.Snap live = ParamSheet.LIVE;
        if (live != null) {
            s.paramTotal = live.total;
            s.paramVisible = live.visible;
            s.paramChanged = live.changed;
            s.imeTop = live.imeTop;
            s.saveBottom = live.saveBottom;
            for (ParamSheet.SnapItem it : live.items) {
                s.items.add(new DevSnapshot.Item(it.name, it.value, it.orig));
            }
        } else {
            List<EelParams.P> ps = cacheParams;
            s.paramTotal = ps.size();
            s.paramVisible = ps.size();
            for (EelParams.P p : ps) {
                s.items.add(new DevSnapshot.Item(p.name, p.value, p.value));
            }
        }

        s.selfScriptHash = selfScriptHash;
        s.selfDeviceHash = selfDeviceHash;
        s.selfPass = selfPass;
        s.selfMs = selfMs;
        s.exportPath = exportPath;
        s.exportMode = exportMode;
        s.exportSize = exportSize;
        s.exportMtime = exportMtime;
        return s;
    }

    private static String lastErrorNow() {
        String e = lastError;
        if (e == null || e.isEmpty()) e = ScriptManager.lastError();
        return e == null || e.isEmpty() ? null : e;
    }

    private static String modeName(int m) {
        if (m == CaptureService.MODE_BYPASS) return "bypass";
        if (m == CaptureService.MODE_TONE) return "tone";
        return "full";
    }

    // ------------------------------------------------------------------ 命令循环

    private static void loop() {
        int lineIdx = linesSeen;
        while (running) {
            try {
                List<String> lines = readCmdLines();
                if (lineIdx > lines.size()) lineIdx = lines.size();   // cmd.jsonl 被轮转过
                if (lineIdx >= lines.size()) {
                    sleep(CMD_POLL_MS);
                    continue;
                }
                JSONObject o = parse(lines.get(lineIdx));
                lineIdx++;
                if (o == null) continue;
                long cs = o.optLong("cseq", 0);
                if (cs <= cseq) continue;          // 幂等：重复 cseq 直接丢
                cseq = cs;                          // 先认下，resp.state.cseq 才是这一条
                long recv = SystemClock.elapsedRealtime();
                String cmd = o.optString("cmd", "");

                if (isParamCmd(cmd)) {
                    List<Cmd> group = new ArrayList<>();
                    group.add(new Cmd(o, cs, recv));
                    Map<String, Double> values = new LinkedHashMap<>();
                    takeValues(values, o);

                    long deadline = SystemClock.elapsedRealtime() + PARAM_DEBOUNCE_MS;
                    while (SystemClock.elapsedRealtime() < deadline) {
                        List<String> now = readCmdLines();
                        boolean advanced = false;
                        while (lineIdx < now.size()) {
                            JSONObject n = parse(now.get(lineIdx));
                            if (n == null) {
                                lineIdx++;
                                continue;
                            }
                            if (!isParamCmd(n.optString("cmd", ""))) break;
                            long ncs = n.optLong("cseq", 0);
                            if (ncs <= cseq) {
                                lineIdx++;
                                continue;
                            }
                            lineIdx++;
                            group.add(new Cmd(n, ncs, recv));
                            takeValues(values, n);
                            advanced = true;
                        }
                        if (!advanced) sleep(10);
                    }
                    runParamGroup(group, values);
                    cseq = group.get(group.size() - 1).cseq;
                } else {
                    CMD_EVENTS.set(new ArrayList<Long>());
                    Resp r;
                    try {
                        r = dispatch(cmd, o.optJSONObject("args"), cs);
                    } catch (Throwable t) {
                        r = new Resp();
                        r.ok = false;
                        r.error = String.valueOf(t);
                        lastError = r.error;
                    }
                    List<Long> evs = CMD_EVENTS.get();
                    CMD_EVENTS.remove();
                    r.events = evs == null ? Collections.<Long>emptyList() : evs;
                    writeResp(cs, cmd, r, recv, SystemClock.elapsedRealtime());
                }
            } catch (Throwable t) {
                CaptureService.log("dev loop err " + t);
                sleep(200);
            }
        }
    }

    private static final class Cmd {
        final JSONObject o;
        final long cseq;
        final long recvAt;

        Cmd(JSONObject o, long cseq, long recvAt) {
            this.o = o;
            this.cseq = cseq;
            this.recvAt = recvAt;
        }
    }

    private static final class Resp {
        boolean ok = true;
        String error;
        Json.Obj delta = new Json.Obj();
        List<Long> events = Collections.emptyList();
        String probeJson;
        /** v6 ui.act：{id,op,from,to,detail}，顶层 action 字段。 */
        String actionJson;
        /** v6 ui.act：I1–I7/I9/I12 的结果数组。 */
        String invariantsJson;
        /** v6 ui.frame：{id,w,h,sha256,file}。 */
        String frameJson;
    }

    /**
     * script.status：UI 状态行读取的就是这几个值（r68）。
     * 用它核对「真的跑 LLVM」比截图可靠：backend 只反映真实安装结果，不看偏好。
     */
    private static Resp cmdScriptStatus() {
        Resp r = new Resp();
        r.delta.put("backend", ScriptManager.backendLabel());
        r.delta.put("line", ScriptManager.statusLine());
        r.delta.put("last", ScriptManager.lastRun(app));
        r.delta.put("irKb", ScriptManager.lastIrKb());
        r.delta.put("stats", ScriptManager.lastStats());
        r.delta.put("mounted", ScriptManager.mounted());
        r.delta.put("building", ScriptManager.building());
        r.delta.put("compileMs", ScriptManager.lastCompileMs());
        r.delta.put("error", ScriptManager.lastError());
        return r;
    }

    /**
     * script.recache：清对象缓存后重挂 —— 与长按「重新编译（LLVM）」走同一条代码路径。
     * coldMs 就是「没有 .o 缓存时 LLVM 同步编译」的真实耗时，用来判断 4 MB 预算是否成立。
     */
    private static Resp cmdScriptRecache(JSONObject a) {
        int n = ScriptManager.clearObjectCache();
        long t0 = SystemClock.elapsedRealtime();
        Resp r = cmdMount(a);
        r.delta.put("cleared", n);
        r.delta.put("coldMs", SystemClock.elapsedRealtime() - t0);
        r.delta.put("backend", ScriptManager.backendLabel());
        r.delta.put("irKb", ScriptManager.lastIrKb());
        return r;
    }

    /**
     * script.memcheck：切 LLVM IR 内存检查档（full/safe/none），下次 mount 生效。
     * none 只用于 A/B 与可信脚本；默认 full，不改变正常路径语义。
     */
    private static Resp cmdScriptMemCheck(JSONObject a) {
        Resp r = new Resp();
        ScriptManager.setIrMemCheck(a.optString("mode", ScriptManager.irMemCheck()));
        r.delta.put("mode", ScriptManager.irMemCheck());
        return r;
    }

    /**
     * gap.stats：切歌缺口观测（r68-B）。
     * gaps/lastGap/maxGap/p50/p95 是「会话归零 → 恢复」的区间；
     * pollLast/pollMax 是一次 dumpsys 的耗时；attachLast 是 DP 建链的同步耗时（不含 64 ms ramp）；
     * loudAgeMs 是距上一次「有声块」多久，silentBlocks 是连续静音块数。
     */
    private static Resp cmdGapStats() {
        Resp r = new Resp();
        r.delta.put("gap", SessionMuter.gapStats());
        r.delta.put("loudAgeMs", CaptureService.loudAtMs == 0 ? -1
                : SystemClock.elapsedRealtime() - CaptureService.loudAtMs);
        r.delta.put("silentBlocks", CaptureService.silentBlocks);
        r.delta.put("outDucked", CaptureService.outDucked);
        r.delta.put("duckReason", CaptureService.duckReason);
        return r;
    }

    private static boolean isParamCmd(String cmd) {
        return "param.set".equals(cmd) || "param.burst".equals(cmd);
    }

    /** 合并条数：一条 param.burst 带 N 个值，按 N 计（B2 的 merged）。 */
    private static int mergedCount(List<Cmd> group) {
        int n = 0;
        for (Cmd c : group) {
            JSONObject a = c.o.optJSONObject("args");
            if (a != null && "param.burst".equals(c.o.optString("cmd", ""))) {
                JSONArray arr = a.optJSONArray("values");
                n += arr == null ? 1 : Math.max(1, arr.length());
            } else {
                n++;
            }
        }
        return n;
    }

    private static void takeValues(Map<String, Double> values, JSONObject o) {
        String cmd = o.optString("cmd", "");
        JSONObject a = o.optJSONObject("args");
        if (a == null) return;
        if ("param.burst".equals(cmd)) {
            String name = a.optString("name", "");
            JSONArray arr = a.optJSONArray("values");
            if (!name.isEmpty() && arr != null && arr.length() > 0) {
                values.put(name, arr.optDouble(arr.length() - 1, Double.NaN));
            }
            return;
        }
        String name = a.optString("name", "");
        if (name.isEmpty()) return;
        values.put(name, a.optDouble("value", Double.NaN));
    }

    // ------------------------------------------------------------------ 参数组

    private static void runParamGroup(List<Cmd> group, Map<String, Double> values) {
        CMD_EVENTS.set(new ArrayList<Long>());
        Resp r = new Resp();
        long t0 = SystemClock.elapsedRealtime();
        try {
            String script = group.get(0).o.optJSONObject("args") == null ? ""
                    : group.get(0).o.optJSONObject("args").optString("script", "");
            r = applyParams(script, values, mergedCount(group));
        } catch (Throwable t) {
            r.ok = false;
            r.error = String.valueOf(t);
            lastError = r.error;
        }
        List<Long> evs = CMD_EVENTS.get();
        CMD_EVENTS.remove();
        r.events = evs == null ? Collections.<Long>emptyList() : evs;
        cseq = group.get(group.size() - 1).cseq;

        // 同一组里的每条命令各回一份；delta/state 是这一组执行完之后的同一次采样
        String state = buildStateJson();
        for (Cmd c : group) {
            writeRespJson(c.cseq, c.o.optString("cmd", ""), r, c.recvAt,
                    SystemClock.elapsedRealtime(), state);
        }
    }

    /**
     * 与 ParamSheet 的「松手即应用」同一条路径：写 .eel → 强制重转 → 重挂载整条链。
     * 不同之处只是触发者：trigger=cli。
     */
    private static Resp applyParams(String script, Map<String, Double> values, int merged) {
        Resp r = new Resp();
        File f = targetScript(script);
        if (f == null || !f.isFile()) {
            r.ok = false;
            r.error = "没有可调参的脚本（先 mount 一个 .eel）";
            return r;
        }
        List<EelParams.P> params;
        try {
            params = EelParams.scan(f);
        } catch (Throwable t) {
            r.ok = false;
            r.error = "读取脚本失败：" + t;
            return r;
        }
        Map<String, Double> before = new LinkedHashMap<>();
        for (EelParams.P p : params) before.put(p.name, p.value);

        Map<String, Double> clean = new LinkedHashMap<>();
        for (Map.Entry<String, Double> e : values.entrySet()) {
            double v = e.getValue();
            if (Double.isNaN(v) || Double.isInfinite(v)) {
                r.ok = false;
                r.error = "参数 " + e.getKey() + " 的值非法";
                return r;
            }
            if (!before.containsKey(e.getKey())) {
                r.ok = false;
                r.error = "脚本里没有参数 " + e.getKey();
                return r;
            }
            clean.put(e.getKey(), v);
        }

        long nBefore = CaptureService.pubN;
        final double fromOut = CaptureService.outDb;
        String wrote;
        long transpileMs;
        try {
            wrote = EelParams.apply(f, params, clean);
            long t0 = System.nanoTime();
            ScriptStore.rebuild(app, f, true);
            transpileMs = (System.nanoTime() - t0) / 1_000_000L;
        } catch (Throwable t) {
            r.ok = false;
            r.error = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
            lastError = r.error;
            emit("compile_fail", new Json.Obj().put("script", f.getName())
                    .put("msg", r.error).put("trigger", TRIGGER_CLI));
            return r;
        }
        cacheMtime = -1;

        // 重挂载（如果它在链上）
        List<String> ml = mountList();
        String base = baseOf(f);
        if (ml.contains(base)) {
            boolean ok = mountAndWait(ml);
            if (!ok) {
                r.ok = false;
                r.error = "重挂载失败：" + ScriptManager.lastError();
                lastError = r.error;
                emit("compile_fail", new Json.Obj().put("script", base)
                        .put("msg", r.error).put("trigger", TRIGGER_CLI));
                return r;
            }
        }

        emit("params_applied", new Json.Obj()
                .put("script", base)
                .put("count", clean.size())
                .put("merged", merged)
                .put("transpileMs", transpileMs)
                .put("wrote", wrote)
                .put("trigger", TRIGGER_CLI));
        emit("compile_ok", new Json.Obj()
                .put("script", base)
                .put("ms", ScriptManager.lastCompileMs())
                .put("mode", "fast")
                .put("trigger", TRIGGER_CLI));
        compileCount++;

        // delta：参数 from→to
        List<EelParams.P> after;
        try {
            after = EelParams.scan(f);
        } catch (Throwable t) {
            after = params;
        }
        Map<String, Double> now = new LinkedHashMap<>();
        for (EelParams.P p : after) now.put(p.name, p.value);
        for (String k : clean.keySet()) {
            Double b = before.get(k);
            Double a = now.get(k);
            if (b != null && a != null) {
                r.delta.put("params." + k, new Json.Obj().put("from", b).put("to", a));
            }
        }

        // stats delta：只有拿到更新窗口（nTo > nFrom）才输出
        if (CaptureService.active) {
            long deadline = SystemClock.elapsedRealtime() + 800;
            while (CaptureService.pubN <= nBefore && SystemClock.elapsedRealtime() < deadline) {
                sleep(20);
            }
            long nAfter = CaptureService.pubN;
            if (nAfter > nBefore) {
                r.delta.put("stats.outDb", new Json.Obj()
                        .put("from", fromOut)
                        .put("to", CaptureService.outDb)
                        .put("nFrom", nBefore)
                        .put("nTo", nAfter));
            }
        }
        return r;
    }

    // ------------------------------------------------------------------ 命令分派

    private static Resp dispatch(String cmd, JSONObject a, long cs) {
        Resp r = new Resp();
        if (a == null) a = new JSONObject();
        switch (cmd) {
            case "ping":
                return r;
            case "state":
                return r;
            case "script.status":
                return cmdScriptStatus();
            case "script.recache":
                return cmdScriptRecache(a);
            case "script.memcheck":
                return cmdScriptMemCheck(a);
            case "gap.stats":
                return cmdGapStats();
            case "media.watch": {
                Resp rr = new Resp();
                rr.delta.put("granted", MediaWatch.granted(app));
                rr.delta.put("report", MediaWatch.report());
                return rr;
            }
            case "param.reset":
                return resetParams(a);
            case "mount":
                return cmdMount(a);
            case "import":
                return cmdImport(a);
            case "script.save":
                return cmdScriptSave(a);
            case "capture.start":
                return cmdCaptureStart(a);
            case "capture.stop":
                return cmdCaptureStop();
            case "selftest":
                return cmdSelftest();
            case "export":
                return cmdExport();
            case "probe":
                return cmdProbe(a);
            case "ui.act":
                return cmdUiAct(a);
            case "ui.frame":
                return cmdUiFrame(a);
            case "editor.bench":
                return cmdEditorBench(a);
            case "backend.bench":
                return cmdBackendBench(a);
            case "backend.llvm":
                return cmdBackendLlvm(a);
            case "audio.tick":
                return cmdAudioTick(a);
            case "dsp.selftest":
                return cmdDspSelftest(a);
            case "fuzz.diff":
                return cmdFuzzDiff(a);
            case "backend.pick": {
                ScriptManager.setBackendPref(a.optString("mode", "auto"));
                Resp rr = new Resp();
                rr.delta.put("backendPref", ScriptManager.backendPref());
                return rr;
            }
            case "auth.status":
                return cmdAuthStatus();
            case "session.dump":
                return cmdSessionDump(a);
            case "session.probe": {
                Resp rr = new Resp();
                rr.delta.put("result", SessionSource.probe());
                rr.delta.put("backend", SessionSource.describe());
                rr.delta.put("stats", SessionSource.lastStats());
                return rr;
            }
            case "mute.status": {
                Resp rr = new Resp();
                rr.delta.put("muter", SessionMuter.report());
                rr.delta.put("active", CaptureService.active);
                rr.delta.put("backend", SessionSource.describe());
                return rr;
            }
            default:
                r.ok = false;
                r.error = "未知命令：" + cmd;
                return r;
        }
    }

    private static Resp cmdAuthStatus() {
        Resp r = new Resp();
        if (app == null) {
            r.ok = false;
            r.error = "no app context";
            return r;
        }
        r.delta.put("dump", Auth.dumpGranted(app));
        r.delta.put("projectMedia", Auth.projectMediaAllowed(app));
        r.delta.put("ready", Auth.ready(app));
        r.delta.put("status", Auth.status(app));
        r.delta.put("backend", SessionSource.describe());
        r.delta.put("adb", Auth.adbCommands(app));
        return r;
    }

    private static Resp cmdSessionDump(JSONObject a) {
        Resp r = new Resp();
        String service = a.optString("service", "audio");
        long t0 = SystemClock.uptimeMillis();
        try {
            String text = DumpPipe.dump(service, a.optInt("timeoutMs", 400));
            SessionParser.Result pr = SessionParser.parse(text);
            r.delta.put("backend", "binder-" + service);
            r.delta.put("bytes", text.length());
            r.delta.put("configs", pr.configs);
            r.delta.put("parsed", pr.matched);
            r.delta.put("sessions", pr.list.size());
            r.delta.put("mismatch", pr.mismatch);
            r.delta.put("elapsedMs", SystemClock.uptimeMillis() - t0);
            r.delta.put("sample", text.length() > 4096 ? text.substring(0, 4096) : text);
        } catch (Throwable t) {
            r.ok = false;
            r.error = String.valueOf(t);
            r.delta.put("elapsedMs", SystemClock.uptimeMillis() - t0);
        }
        return r;
    }

    private static Resp resetParams(JSONObject a) {        Resp r = new Resp();
        File f = targetScript(a.optString("script", ""));
        if (f == null || !f.isFile()) {
            r.ok = false;
            r.error = "没有可复位的脚本";
            return r;
        }
        try {
            List<EelParams.P> ps = EelParams.scan(f);
            Map<String, Double> vals = new LinkedHashMap<>();
            boolean all = a.optBoolean("all", false);
            String name = a.optString("name", "");
            for (EelParams.P p : ps) {
                if (all || p.name.equals(name)) vals.put(p.name, p.value);
            }
            if (vals.isEmpty()) {
                r.ok = false;
                r.error = all ? "脚本没有参数" : "脚本里没有参数 " + name;
                return r;
            }
            return applyParams(a.optString("script", ""), vals, 1);
        } catch (Throwable t) {
            r.ok = false;
            r.error = "复位失败：" + t;
            return r;
        }
    }

    private static Resp cmdMount(JSONObject a) {
        Resp r = new Resp();
        List<String> bases = new ArrayList<>();
        String path = a.optString("path", "");
        if (!path.isEmpty()) {
            File src = new File(path);
            if (!src.isFile()) {
                r.ok = false;
                r.error = "文件不存在：" + path;
                return r;
            }
            try {
                String name = src.getName();
                if (name.endsWith(".eel")) name = name.substring(0, name.length() - 4);
                String base = ScriptStore.safeName(name);
                File dst = new File(ScriptStore.dir(app), base + ".eel");
                if (!src.getCanonicalPath().equals(dst.getCanonicalPath())) {
                    ScriptStore.writeText(dst, readText(src));
                }
                bases.add(base);
            } catch (Throwable t) {
                r.ok = false;
                r.error = "复制脚本失败：" + t;
                return r;
            }
        } else {
            JSONArray chain = a.optJSONArray("chain");
            if (chain != null) {
                for (int i = 0; i < chain.length(); i++) {
                    String b = chain.optString(i, "");
                    if (!b.isEmpty()) bases.add(b);
                }
            } else {
                String b = a.optString("script", "");
                if (!b.isEmpty()) bases.add(b);
            }
        }
        if (bases.isEmpty()) {
            r.ok = false;
            r.error = "缺少 path / chain / script";
            return r;
        }
        for (String b : bases) {
            if (!new File(ScriptStore.dir(app), b + ".eel").isFile()) {
                r.ok = false;
                r.error = "脚本不存在：" + b;
                return r;
            }
        }
        boolean ok = mountAndWait(bases);
        if (!ok) {
            r.ok = false;
            r.error = "编译失败：" + ScriptManager.lastError();
            return r;
        }
        emit("chain_order", new Json.Obj().put("list", Json.strings(bases))
                .put("trigger", TRIGGER_CLI));
        return r;
    }

    private static Resp cmdImport(JSONObject a) {
        Resp r = new Resp();
        String path = a.optString("path", "");
        File f = new File(path);
        if (!f.isFile()) {
            r.ok = false;
            r.error = "文件不存在：" + path;
            return r;
        }
        try {
            String msg = ScriptStore.importFrom(app, Uri.fromFile(f), 0);
            boolean ok = msg.contains("已保存") && !msg.contains("转译失败")
                    && !msg.contains("导入失败") && !msg.contains("不支持");
            if (!ok) {
                String code = msg.contains("嵌套过深") ? "too_deep"
                        : msg.contains("转译失败") ? "syntax" : "import_failed";
                r.ok = false;
                r.error = code;
                lastError = code;
                emit("import_failed", new Json.Obj()
                        .put("path", path)
                        .put("error", code)
                        .put("msg", oneLine(msg))
                        .put("trigger", TRIGGER_CLI));
                return r;
            }
            // importFrom 内部已异步 selectEel：等编译线程收尾（最多 10 s）
            long deadline = SystemClock.elapsedRealtime() + 10_000;
            while (ScriptManager.building() && SystemClock.elapsedRealtime() < deadline) {
                sleep(50);
            }
            cacheMtime = -1;
            lastError = "";
        } catch (Throwable t) {
            r.ok = false;
            r.error = "导入异常：" + t;
            lastError = r.error;
            emit("import_failed", new Json.Obj().put("path", path)
                    .put("error", "exception").put("msg", String.valueOf(t))
                    .put("trigger", TRIGGER_CLI));
        }
        return r;
    }

    private static Resp cmdScriptSave(JSONObject a) {
        Resp r = new Resp();
        String text = a.optString("text", null);
        if (text == null) {
            r.ok = false;
            r.error = "缺少 text";
            return r;
        }
        File f = targetScript(a.optString("script", ""));
        if (f == null || !f.isFile()) {
            r.ok = false;
            r.error = "没有可保存的脚本";
            return r;
        }
        try {
            ScriptStore.writeText(f, text);
            ScriptStore.rebuild(app, f, true);
            cacheMtime = -1;
            String base = baseOf(f);
            emit("compile_ok", new Json.Obj().put("script", base)
                    .put("ms", 0).put("mode", "editor").put("trigger", TRIGGER_CLI));
            if (mountList().contains(base)) {
                if (!mountAndWait(mountList())) {
                    r.ok = false;
                    r.error = "重挂载失败：" + ScriptManager.lastError();
                    lastError = r.error;
                    emit("compile_fail", new Json.Obj().put("script", base)
                            .put("msg", r.error).put("trigger", TRIGGER_CLI));
                }
            }
        } catch (Throwable t) {
            r.ok = false;
            r.error = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
            lastError = r.error;
            emit("compile_fail", new Json.Obj().put("script", f.getName())
                    .put("msg", r.error).put("trigger", TRIGGER_CLI));
        }
        return r;
    }

    private static Resp cmdCaptureStart(JSONObject a) {
        Resp r = new Resp();
        String mode = a.optString("mode", "tone");
        int m;
        if ("tone".equals(mode)) m = CaptureService.MODE_TONE;
        else if ("bypass".equals(mode)) m = CaptureService.MODE_BYPASS;
        else m = CaptureService.MODE_FULL;
        if (m != CaptureService.MODE_TONE) {
            r.ok = false;
            r.error = "该模式需要投屏授权，无法从后台通道启动";
            return r;
        }
        if (CaptureService.active) {
            r.ok = false;
            r.error = "音频链路已在运行；先 capture.stop";
            return r;
        }
        try {
            Intent i = new Intent(app, CaptureService.class)
                    .setAction(CaptureService.ACTION_START)
                    .putExtra(CaptureService.EXTRA_MODE, m);
            app.startForegroundService(i);
            long deadline = SystemClock.elapsedRealtime() + 2000;
            while (!CaptureService.active && SystemClock.elapsedRealtime() < deadline) sleep(50);
            if (!CaptureService.active) {
                r.ok = false;
                r.error = "启动超时：" + CaptureService.status;
            }
        } catch (Throwable t) {
            r.ok = false;
            r.error = "启动失败：" + t;
        }
        return r;
    }

    private static Resp cmdCaptureStop() {
        Resp r = new Resp();
        try {
            app.stopService(new Intent(app, CaptureService.class));
            long deadline = SystemClock.elapsedRealtime() + 1500;
            while (CaptureService.active && SystemClock.elapsedRealtime() < deadline) sleep(50);
        } catch (Throwable t) {
            r.ok = false;
            r.error = "停止失败：" + t;
        }
        return r;
    }

    private static Resp cmdSelftest() {
        Resp r = new Resp();
        if (CaptureService.active) {
            r.ok = false;
            r.error = "请先停用再自检（自检会重置引擎状态）";
            return r;
        }
        long t0 = SystemClock.elapsedRealtime();
        String text;
        try {
            text = SelfTest.run(app);
        } catch (Throwable t) {
            r.ok = false;
            r.error = "自检异常：" + t;
            return r;
        }
        long ms = SystemClock.elapsedRealtime() - t0;
        selfMs = ms;
        try {
            selfScriptHash = parseHashLine(text, "hash");
            selfDeviceHash = parseHashLine(text, "设备链路");
            selfPass = text.contains("自检      PASS") && !text.contains("MISMATCH");
        } catch (Throwable ignored) {
        }
        if (selfPass == null || !selfPass) {
            r.ok = false;
            r.error = "自检未通过";
        }
        emit("selftest_done", new Json.Obj()
                .put("pass", selfPass != null && selfPass)
                .put("ms", ms).put("trigger", TRIGGER_CLI));
        return r;
    }

    private static Resp cmdExport() {
        Resp r = new Resp();
        try {
            Report.SessionStats st = new Report.SessionStats();
            st.peakInDb = CaptureService.inDb > -100 ? CaptureService.inDb : Double.NaN;
            st.peakOutDb = CaptureService.outDb > -100 ? CaptureService.outDb : Double.NaN;
            String md = Report.build(st, versionName(), "dev");
            String name = "x176_m2_report.txt";
            String msg = DownloadsIo.save(app, name, md);
            boolean overwrite = msg.startsWith("已覆盖");
            boolean ok = msg.startsWith("已覆盖") || msg.startsWith("已保存");
            exportPath = "Download/" + name;
            exportMode = overwrite ? "overwrite" : "create";
            long[] meta = downloadsMeta(name);
            exportSize = meta[0];
            exportMtime = meta[1];
            if (!ok) {
                r.ok = false;
                r.error = msg;
                return r;
            }

            // Provider 自读：证明 FileProvider 路径真的能把字节读回来（A3 的可判定部分）
            File rdir = new File(app.getCacheDir(), "reports");
            if (!rdir.exists()) rdir.mkdirs();
            File rf = new File(rdir, "x176-dev-latest.md");
            ScriptStore.writeText(rf, md);
            Uri uri = ReportProvider.uriFor(rf, "reports");
            emit("share_open", new Json.Obj().put("uri", uri.toString())
                    .put("trigger", TRIGGER_CLI));
            int bytes = 0;
            try (java.io.InputStream is = app.getContentResolver().openInputStream(uri)) {
                if (is != null) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) > 0) bytes += n;
                }
            }
            emit("provider_read", new Json.Obj().put("uri", uri.toString())
                    .put("bytes", bytes).put("trigger", TRIGGER_CLI));
            if (bytes <= 0) {
                r.ok = false;
                r.error = "provider 读回 0 字节";
            }
        } catch (Throwable t) {
            r.ok = false;
            r.error = "导出失败：" + t;
        }
        return r;
    }

    private static Resp cmdProbe(JSONObject a) {
        Resp r = new Resp();
        String name = a.optString("name", "script");
        ProbeResult pr = Probes.run(app, actRef.get(), name, a);
        r.probeJson = pr.toJson();
        r.ok = pr.ok();
        if (!r.ok) {
            for (ProbeResult.Check c : pr.checks) {
                if (!c.ok) {
                    r.error = c.name + ": " + c.detail;
                    break;
                }
            }
        }
        return r;
    }

    /**
     * v6 ui.act：交给 UiDriver 走真实触摸序列，命令本身只做转发；
     * 动作完成后固定跑一遍全局不变量，任何一条 false 都会把顶层 ok 拉成 false。
     */
    private static Resp cmdUiAct(JSONObject a) {
        Resp r = new Resp();
        com.x176.engine.dev.UiDriver.Result ur =
                com.x176.engine.dev.UiDriver.act(actRef.get(), a, main());
        r.actionJson = ur.json();

        java.util.List<com.x176.engine.dev.Invariants.Item> inv =
                com.x176.engine.dev.Invariants.evaluate(
                        com.x176.engine.dev.Invariants.collect(
                                actRef.get(), ur.id, ScriptManager.activeName()), ur.id);
        r.invariantsJson = com.x176.engine.dev.Invariants.toJson(inv).end();
        boolean invOk = com.x176.engine.dev.Invariants.allOk(inv);

        r.ok = ur.ok && invOk;
        if (!ur.ok) {
            r.error = ur.error;
        } else if (!invOk) {
            // 动作本身成功、但不变量红：用固定错误码，具体哪条红了看 invariants[].detail
            r.error = "INVARIANT_FAILED";
        }
        return r;
    }

    /**
     * v6 ui.frame：把 View 画进 Bitmap 存 PNG，走同一条 onDraw，不做跨机型像素金标准。
     * 只支持普通 View；SurfaceView / TextureView 需要 PixelCopy，当前无此组件。
     */
    private static Resp cmdUiFrame(JSONObject a) {
        Resp r = new Resp();
        String id = a.optString("id", "");
        int rid = com.x176.engine.dev.UiDriver.frameRidOf(id);
        if (rid == 0) {
            r.ok = false;
            r.error = "ID_NOT_FOUND";
            r.frameJson = new Json.Obj().put("id", id).end();
            return r;
        }
        final JSONObject[] box = new JSONObject[1];
        final String[] err = new String[1];
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        long t0 = SystemClock.elapsedRealtime();
        main().post(() -> {
            try {
                Activity act = actRef.get();
                if (act == null) {
                    err[0] = "NOT_INTERACTIVE";
                    return;
                }
                android.view.View v = act.findViewById(rid);
                if (v == null) {
                    err[0] = "NOT_INTERACTIVE";
                    return;
                }
                if (v instanceof android.view.SurfaceView
                        || v instanceof android.view.TextureView) {
                    err[0] = "OP_UNSUPPORTED";
                    return;
                }
                int w = v.getWidth(), h = v.getHeight();
                if (w <= 0 || h <= 0) {
                    err[0] = "NOT_INTERACTIVE";
                    return;
                }
                android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                        w, h, android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
                v.draw(canvas);
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos);
                bmp.recycle();
                byte[] png = bos.toByteArray();
                String name = "frame_" + id + "_" + SystemClock.elapsedRealtime() + ".png";

                File outDir = dir;
                if (outDir != null) {
                    try (FileOutputStream out = new FileOutputStream(new File(outDir, name))) {
                        out.write(png);
                    }
                }
                box[0] = new JSONObject()
                        .put("id", id)
                        .put("w", w)
                        .put("h", h)
                        .put("bytes", png.length)
                        .put("sha256", sha256(png))
                        .put("file", name);
            } catch (Throwable t) {
                err[0] = "OP_UNSUPPORTED";
            } finally {
                done.countDown();
            }
        });
        try {
            done.await(3000, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (err[0] != null) {
            r.ok = false;
            r.error = err[0];
        }
        Json.Obj f = new Json.Obj().put("id", id);
        if (box[0] != null) {
            f.put("w", box[0].optInt("w", 0))
                    .put("h", box[0].optInt("h", 0))
                    .put("bytes", box[0].optInt("bytes", 0))
                    .put("sha256", box[0].optString("sha256", ""))
                    .put("file", box[0].optString("file", ""));
        }
        r.frameJson = f.end();
        return r;
    }

    private static String sha256(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * editor.bench：造一段指定规模的文本，量「TextBuffer 构建 → CodeView 创建 → setText」三段耗时。
     *
     * <p>用途：编辑器性能必须能被反复测量，而不是靠人手动打开一个大文件、凭感觉说卡不卡。
     * 参数：{@code chars}（默认 200000）、{@code longline}（1 = 单行超长，0 = 多行脚本形态）。
     */
    private static Resp cmdEditorBench(JSONObject a) {
        Resp r = new Resp();
        final Activity act = actRef.get();
        if (act == null) {
            r.ok = false;
            r.error = "界面未就绪";
            return r;
        }
        final int chars = Math.max(1000, a.optInt("chars", 200_000));
        final boolean longLine = a.optInt("longline", 0) != 0;

        StringBuilder sb = new StringBuilder(chars + 64);
        if (longLine) {
            while (sb.length() < chars) sb.append("x = 1.0; ");
            sb.setLength(chars);
        } else {
            int i = 0;
            while (sb.length() < chars) {
                sb.append("NODE_").append(i).append(" = ").append(i % 97)
                        .append(";  // 第 ").append(i).append(" 行中文注释\n");
                i++;
            }
        }
        final String text = sb.toString();
        final long[] out = new long[4];        // buffer / view / setText / lines
        out[0] = out[1] = out[2] = -1;
        final String[] err = {""};
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        main().post(() -> {
            android.util.Log.w("x176bench", "post start chars=" + text.length());
            try {
                long t0 = System.nanoTime();
                TextBuffer b = new TextBuffer(text);
                long t1 = System.nanoTime();
                android.util.Log.w("x176bench", "buffer done " + (t1 - t0) / 1_000_000L + "ms");
                CodeView v = new CodeView(act);
                long t2 = System.nanoTime();
                android.util.Log.w("x176bench", "view done " + (t2 - t1) / 1_000_000L + "ms");
                v.setText(b);
                long t3 = System.nanoTime();
                android.util.Log.w("x176bench", "setText done " + (t3 - t2) / 1_000_000L + "ms");
                out[0] = (t1 - t0) / 1_000_000L;
                out[1] = (t2 - t1) / 1_000_000L;
                out[2] = (t3 - t2) / 1_000_000L;
                out[3] = b.lineCount();
            } catch (Throwable t) {
                out[0] = -1;
                err[0] = t.toString();
                android.util.Log.w("x176bench", "fail " + t);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(20, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
        r.ok = out[0] >= 0;
        if (!r.ok) {
            r.error = err[0].isEmpty() ? "基准未完成（UI 线程无响应）" : err[0];
            return r;
        }
        r.delta.put("chars", text.length()).put("lines", (int) out[3])
                .put("bufferMs", (int) out[0]).put("viewMs", (int) out[1])
                .put("setTextMs", (int) out[2]);
        return r;
    }

    // ------------------------------------------------------------------ 挂载
    private static boolean mountAndWait(List<String> bases) {
        List<File> files = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        for (String b : bases) {
            File f = new File(ScriptStore.dir(app), b + ".eel");
            if (!f.isFile()) continue;
            files.add(f);
            names.add(metaName(b));
            kept.add(b);
        }
        SharedPreferences p = app.getSharedPreferences("x176", Context.MODE_PRIVATE);
        StringBuilder sb = new StringBuilder();
        for (String b : kept) {
            if (sb.length() > 0) sb.append(',');
            sb.append(b);
        }
        p.edit().putString("mount", sb.toString())
                .putInt("script", kept.isEmpty() ? 1 : 2)
                .putString("script_file", kept.isEmpty() ? "" : kept.get(kept.size() - 1))
                .putString("script_name", kept.isEmpty() ? "" : names.get(names.size() - 1))
                .apply();
        if (kept.isEmpty()) {
            ScriptManager.useBuiltin();
            return true;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        ScriptManager.mountSet(app, files, names, latch::countDown);
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                lastError = "mount 超时";
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        cacheMtime = -1;
        if (!ScriptManager.lastError().isEmpty()) {
            lastError = ScriptManager.lastError();
            return false;
        }
        return true;
    }

    private static List<String> mountList() {
        SharedPreferences p = app.getSharedPreferences("x176", Context.MODE_PRIVATE);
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

    private static File targetScript(String base) {
        List<String> ml = mountList();
        String b = base;
        if (b == null || b.isEmpty()) {
            SharedPreferences p = app.getSharedPreferences("x176", Context.MODE_PRIVATE);
            b = p.getString("script_file", "");
        }
        if ((b == null || b.isEmpty()) && !ml.isEmpty()) b = ml.get(ml.size() - 1);
        if (b == null || b.isEmpty()) return null;
        return new File(ScriptStore.dir(app), b + ".eel");
    }

    private static String baseOf(File f) {
        String n = f.getName();
        return n.endsWith(".eel") ? n.substring(0, n.length() - 4) : n;
    }

    private static String metaName(String base) {
        try {
            File m = new File(ScriptStore.dir(app), base + ".meta");
            if (m.isFile()) {
                String s = readText(m);
                int i = s.indexOf('\n');
                String n = (i < 0 ? s : s.substring(0, i)).trim();
                if (!n.isEmpty()) return n;
            }
        } catch (Throwable ignored) {
        }
        return base;
    }

    // ------------------------------------------------------------------ 事件

    /** UI 线程调用：参数面板的松手 / 自动应用完成。 */
    static void uiEvent(String ev, String script, int count, long transpileMs) {
        if (!running) return;
        try {
            Json.Obj o = new Json.Obj()
                    .put("eseq", 0)                 // emitRaw 会写真正的序号
                    .put("t", SystemClock.elapsedRealtime())
                    .put("ev", ev)
                    .put("script", script == null ? "" : script)
                    .put("count", count)
                    .put("trigger", TRIGGER_UI);
            if (transpileMs > 0) o.put("transpileMs", transpileMs);
            if ("params_applied".equals(ev)) o.put("merged", 1);
            emitRaw(o);
        } catch (Throwable ignored) {
        }
    }

    /** 音频线程调用：只入队，不写文件。 */
    static void scriptMounted(String name, int count) {
        if (!running) return;
        PENDING.add(new Json.Obj()
                .put("t", SystemClock.elapsedRealtime())
                .put("ev", "script_mounted")
                .put("name", name == null ? "" : name)
                .put("count", count)
                .put("trigger", TRIGGER_CLI));
    }

    private static long emit(String ev, Json.Obj extra) {
        Json.Obj o = new Json.Obj().put("t", SystemClock.elapsedRealtime()).put("ev", ev);
        // 合并 extra 的字段：重新开一个对象（Json.Obj 不支持遍历）
        String raw = extra.end();
        String merged = merge(o.end(), raw);
        return emitRawJson(merged);
    }

    /** 把 {"t":..,"ev":..} 与 {...} 合成一个对象（都是本类生成的合法 JSON）。 */
    private static String merge(String a, String b) {
        String x = a.substring(0, a.length() - 1);
        String y = b.substring(1, b.length() - 1);
        if (y.isEmpty()) return x + "}";
        return x + "," + y + "}";
    }

    private static long emitRaw(Json.Obj o) {
        return emitRawJson(o.end());
    }

    private static long emitRawJson(String rawWithDummySeq) {
        synchronized (EVENT_LOCK) {
            eseq++;
            String body = rawWithDummySeq;
            // 用真实 eseq 替换占位（可能没有占位：emit 的 o 里没有 eseq）
            if (body.contains("\"eseq\":0")) {
                body = body.replace("\"eseq\":0", "\"eseq\":" + eseq);
            } else {
                body = body.substring(0, 1) + "\"eseq\":" + eseq + "," + body.substring(1);
            }
            append(eventsFile, body + "\n");
            List<Long> cur = CMD_EVENTS.get();
            if (cur != null) cur.add(eseq);
            return eseq;
        }
    }

    // ------------------------------------------------------------------ 响应 / 文件

    private static void writeResp(long cs, String cmd, Resp r, long recvAt, long doneAt) {
        try {
            writeRespJson(cs, cmd, r, recvAt, doneAt, buildStateJson());
        } catch (Throwable t) {
            CaptureService.log("dev resp err " + t);
        }
    }

    private static void writeRespJson(long cs, String cmd, Resp r, long recvAt, long doneAt,
                                      String state) {
        try {
            String line = StateJson.resp(cs, cmd, r.ok, doneAt, Math.max(0, doneAt - recvAt),
                    TRIGGER_CLI, r.events, r.delta, state, r.error, r.probeJson,
                    r.actionJson, r.invariantsJson, r.frameJson);
            append(respFile, line + "\n");
        } catch (Throwable t) {
            CaptureService.log("dev resp err " + t);
        }
    }

    private static void writeState(String json) {
        synchronized (STATE_LOCK) {
            File tmp = new File(dir, "state.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Throwable t) {
                return;
            }
            if (!tmp.renameTo(stateFile)) {
                // rename 失败（目标被占用）就退回覆盖写；CLI 有半行保护
                try {
                    Files.write(stateFile.toPath(), json.getBytes(StandardCharsets.UTF_8));
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void append(File f, String s) {
        try (FileOutputStream out = new FileOutputStream(f, true)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable t) {
            CaptureService.log("dev append err " + t);
        }
    }

    /**
     * backend.bench：**同一份 C**，tcc 生成的机器码 vs clang -O3 生成的机器码，在真机上对照。
     *
     * <p>公平性来自：同一段 C 文本、同一 ABI（x176_engine_start/process）、同一输入、
     * 每轮交换先后顺序、每轮复位状态。位级差异一并返回 —— 快但声音变了不能要。
     *
     * <p>参数：{@code path}（默认外部目录下的 x176_core.c）、{@code frames}/{@code reps}/{@code iters}。
     * 判据见 {@code docs/COMPILER_BACKEND_AUDIT.md} 第四节。
     */
    private static Resp cmdBackendBench(JSONObject a) {
        Resp r = new Resp();
        if (!Tcc.isLoaded()) {
            r.ok = false;
            r.error = "编译器未加载：" + Tcc.loadError();
            return r;
        }
        String defPath = new File(app.getExternalFilesDir(null), "x176_core.c").getAbsolutePath();
        File f = new File(a.optString("path", defPath));
        if (!f.isFile()) {
            r.ok = false;
            r.error = "找不到 C 文件：" + f.getAbsolutePath();
            return r;
        }
        String c;
        try {
            c = readText(f);
        } catch (Throwable t) {
            r.ok = false;
            r.error = "读取失败：" + t;
            return r;
        }

        final int frames = a.optInt("frames", 512);
        final int reps = a.optInt("reps", 256);
        final int iters = Math.max(3, a.optInt("iters", 24));
        final int idx = a.optInt("script", -1);          // -1 = 内置 core

        long h = Tcc.load(c);
        if (h == 0) {
            r.ok = false;
            r.error = "编译失败：" + Tcc.lastError();
            return r;
        }
        double[] v;
        try {
            v = Tcc.benchNative(h, idx, frames, reps, iters);
        } finally {
            Tcc.free(h);
        }
        if (v == null) {
            r.ok = false;
            r.error = "基准返回空（script=" + idx + "，可用 " + Tcc.benchScriptCount() + " 个）";
            return r;
        }

        double[] tcc = new double[iters], cl = new double[iters];
        System.arraycopy(v, 0, tcc, 0, iters);
        System.arraycopy(v, iters, cl, 0, iters);
        java.util.Arrays.sort(tcc);
        java.util.Arrays.sort(cl);
        double tMed = tcc[iters / 2], cMed = cl[iters / 2];
        double samples = (double) frames * reps;                 // 每轮处理的样本数

        r.delta.put("cChars", c.length())
                .put("script", idx)
                .put("benchScripts", Tcc.benchScriptCount())
                .put("frames", frames).put("reps", reps).put("iters", iters)
                .put("tccMs", round3(tMed / 1e6))
                .put("clangMs", round3(cMed / 1e6))
                .put("ratio", round3(tMed / cMed))               // >1 表示 clang 更快
                .put("tccNsPerFrame", round3(tMed / samples))
                .put("clangNsPerFrame", round3(cMed / samples))
                .put("diffSamples", (int) v[iters * 2])
                .put("maxDiff", v[iters * 2 + 1]);
        return r;
    }

    private static double round3(double x) {
        return Math.round(x * 1000.0) / 1000.0;
    }

    // ---------------- 差分模糊测试 ----------------
    //
    // 随机生成 EEL2 脚本，分别用 TCC 与 LLVM 编译、跑同一段输入、逐位比对。
    // 专杀 verifier 拦不住的那类错：代码生成器语义写歪（例如 && 漏了取值分支），
    // IR 结构完全合法，只有对拍才能发现。

    /** 随机脚本生成器：只覆盖已有语义、规模可控，避免生成死循环或超长代码。 */
    private static final class EelGen {
        private static final String NL = "\n";
        final java.util.Random r;
        EelGen(long seed) { r = new java.util.Random(seed); }

        int pick(int n) { return r.nextInt(n); }
        double lit() {
            switch (pick(6)) {
                case 0: return 0.0;
                case 1: return 1.0;
                case 2: return -1.0;
                case 3: return 0.5;
                case 4: return (double) (pick(200) - 100) / 8.0;
                default: return 1e-6 * (pick(100) + 1);
            }
        }
        String var() { return new String[]{"a", "b", "c", "g0", "g1"}[pick(5)]; }

        String expr(int depth) {
            if (depth <= 0) {
                int k = pick(4);
                if (k == 0) return num(lit());
                if (k == 1) return var();
                if (k == 2) return "mem[" + pick(16) + "]";
                return "spl0";
            }
            switch (pick(10)) {
                case 0: case 1: case 2: {
                    String op = new String[]{"+", "-", "*"}[pick(3)];
                    return "(" + expr(depth - 1) + " " + op + " " + expr(depth - 1) + ")";
                }
                case 3: return "(" + expr(depth - 1) + " / " + num(lit()) + ")";
                case 4: return "(" + expr(depth - 1) + " "
                        + new String[]{"<", ">", "<=", ">=", "==", "!="}[pick(6)]
                        + " " + expr(depth - 1) + ")";
                case 5: return "(" + expr(depth - 1) + " ? " + expr(depth - 1) + " : " + expr(depth - 1) + ")";
                case 6: return "(" + expr(depth - 1) + " && " + expr(depth - 1) + ")";
                case 7: return "(" + expr(depth - 1) + " || " + expr(depth - 1) + ")";
                case 8: return new String[]{"abs", "floor", "sqrt", "sin", "cos", "exp"}[pick(6)]
                        + "(" + expr(depth - 1) + ")";
                default: return "-(" + expr(depth - 1) + ")";
            }
        }

        String script() {
            StringBuilder sb = new StringBuilder();
            sb.append("@init").append(NL);
            sb.append("  g0 = ").append(num(lit())).append(';').append(NL);
            sb.append("  g1 = ").append(num(lit())).append(';').append(NL);
            boolean fn = pick(3) == 0;
            if (fn) {
                sb.append("  function f(x) local(t) (").append(NL);
                sb.append("    t = x ").append(new String[]{"+", "*", "-"}[pick(3)])
                        .append(' ').append(num(lit())).append(';').append(NL);
                sb.append("    t > ").append(num(lit())).append(" ? t : -t;").append(NL);
                sb.append("  );").append(NL);
            }
            sb.append("@sample").append(NL);
            sb.append("  a = ").append(expr(3)).append(';').append(NL);
            sb.append("  b = ").append(expr(3)).append(';').append(NL);
            if (pick(4) == 0) {
                sb.append("  loop(").append(1 + pick(3)).append(", c += ")
                        .append(expr(1)).append(";);").append(NL);
            }
            if (fn && pick(2) == 0) sb.append("  a = f(a) + b;").append(NL);
            sb.append("  spl0 = ").append(expr(2)).append(';').append(NL);
            sb.append("  spl1 = ").append(expr(2)).append(';').append(NL);
            return sb.toString();
        }

        static String num(double v) {
            if (v == Math.rint(v) && Math.abs(v) < 1e15) {
                if (v == 0.0) return (1.0 / v < 0.0) ? "-0.0" : "0.0";
                return Long.toString((long) v) + ".0";
            }
            return Double.toString(v);
        }
    }

    /**
     * 逐位相等，但对两类"数值上无意义"的差别放行：
     * ① ±0.0（C 后端布尔用 int，取反得 +0.0；IR 用 double，得 -0.0）；
     * ② 不同 NaN 载荷（0/0、inf-inf、sqrt(-1) 产生的位模式不同，都是 NaN）。
     */
    private static boolean bitEq(double x, double y) {
        if (x == 0.0 && y == 0.0) return true;
        if (Double.isNaN(x) && Double.isNaN(y)) return true;
        return Double.doubleToRawLongBits(x) == Double.doubleToRawLongBits(y);
    }

    /**
     * fuzz.diff：随机脚本差分对拍。参数 iters（默认 100）、seed、frames。
     * 一旦发现逐位不一致，立即返回失败并带上脚本原文。
     */
    private static Resp cmdFuzzDiff(JSONObject a) {
        Resp r = new Resp();
        if (!Llvm.available()) {
            r.ok = false;
            r.error = "LLVM 不可用：" + Llvm.loadError();
            return r;
        }
        int iters = Math.max(1, a.optInt("iters", 100));
        long seed = a.optLong("seed", 20261121L);
        int frames = Math.max(16, a.optInt("frames", 128));
        EelGen gen = new EelGen(seed);

        int ok = 0, failed = 0;
        String firstBad = null, firstWhy = null;

        for (int it = 0; it < iters; it++) {
            String src = gen.script();
            long ht = 0, hl = 0;
            try {
                String c = Eel2Cpp.translateLibFast(src, ScriptStore.MEM_SIZE);
                ht = Tcc.load(c);
                if (ht == 0) {
                    failed++;
                    if (firstWhy == null) { firstWhy = "TCC 编译失败：" + Tcc.lastError(); firstBad = src; }
                    continue;
                }
                String ir = Eel2Cpp.translateLibIr(src, ScriptStore.MEM_SIZE);
                hl = Llvm.load(ir);
                if (hl == 0) {
                    failed++;
                    if (firstWhy == null) { firstWhy = "LLVM 编译失败：" + Llvm.lastError(); firstBad = src; }
                    continue;
                }

                double[] aL = new double[frames], aR = new double[frames];
                double[] bL = new double[frames], bR = new double[frames];
                for (int i = 0; i < frames; i++) {
                    double v = 0.3 * Math.sin(i * 0.11) + 0.05 * (i % 7 - 3);
                    aL[i] = bL[i] = v;
                    aR[i] = bR[i] = -0.5 * v;
                }
                Tcc.start(ht, 48000.0);
                Llvm.start(hl, 48000.0);
                Tcc.processPlanes(ht, aL, aR, frames);
                Llvm.process(hl, bL, bR, frames);

                // 逐位比较：NaN != NaN 恒真，用 != 会把"两边都是 NaN"误判成差异。
                // 唯一放宽的是 ±0.0：C 后端把布尔当 int（-(0&&x) 仍得 +0.0），
                // IR 把布尔当 double（得 -0.0）。按 EEL2 原语义布尔就是 double，
                // IR 才是对的一方；两者数值相等、听感无差，因此按 ±0 归一后比对。
                int diff = 0;
                double maxd = 0;
                String where = null;
                for (int i = 0; i < frames; i++) {
                    if (!bitEq(aL[i], bL[i])) {
                        diff++;
                        maxd = Math.max(maxd, Math.abs(aL[i] - bL[i]));
                        if (where == null) where = "L[" + i + "] tcc=" + aL[i] + " llvm=" + bL[i];
                    }
                    if (!bitEq(aR[i], bR[i])) {
                        diff++;
                        maxd = Math.max(maxd, Math.abs(aR[i] - bR[i]));
                        if (where == null) where = "R[" + i + "] tcc=" + aR[i] + " llvm=" + bR[i];
                    }
                }
                if (diff == 0) {
                    ok++;
                } else {
                    failed++;
                    if (firstWhy == null) {
                        firstWhy = "逐位不一致：" + diff + "/" + (2 * frames) + "，maxDiff=" + maxd
                                + "，首处 " + where;
                        firstBad = src;
                    }
                }
            } catch (Throwable t) {
                failed++;
                if (firstWhy == null) { firstWhy = "异常：" + t; firstBad = src; }
            } finally {
                if (ht != 0) Tcc.free(ht);
                if (hl != 0) Llvm.free(hl);
            }
        }

        r.delta.put("iters", iters).put("seed", seed).put("ok", ok).put("failed", failed);
        if (failed > 0) {
            r.ok = false;
            r.error = firstWhy;
            r.delta.put("firstBadScript", firstBad == null ? "" : firstBad);
        }
        return r;
    }

    /**
     * dsp.selftest：轨 B（DSP 库）的 M0 验收。
     *
     * <p>灌一批确定性样本、跑 iters 轮 x176dsp_process，按位比对输出与原始输入。
     * pass-through 的合格标准是 {@code diff=0}；任何非零说明库动了样本，M0 不通过。
     * 这里**不走生产音频链**——M0 的库还没接链，接链在 M1。
     */
    private static Resp cmdDspSelftest(JSONObject a) {
        Resp r = new Resp();
        r.delta.put("loaded", DspLib.isLoaded());
        r.delta.put("loadError", DspLib.loadError());
        if (!DspLib.isLoaded()) {
            r.ok = false;
            r.error = "libx176dsp not loaded";
            return r;
        }
        final int iters = Math.max(1, a.optInt("iters", 10000));
        final int frames = Math.max(1, a.optInt("frames", 256));
        final String line = DspLib.selfTest(iters, frames);
        r.delta.put("result", line);
        r.delta.put("pass", line.contains("diff=0 "));
        r.delta.put("abi", DspLib.abiVersion());
        r.delta.put("mem", DspLib.memSize());
        r.delta.put("version", DspLib.version());
        return r;
    }

    /**
     * audio.tick：不依赖真实播放，直接走**生产路径**（pollSwitch → ScriptManager.process →
     * 当前链的后端）。用于验证换后端后音频链仍然正确，并量端到端每帧耗时。
     */
    private static Resp cmdAudioTick(JSONObject a) {
        Resp r = new Resp();
        final int frames = a.optInt("frames", 512);
        final int blocks = Math.max(1, a.optInt("blocks", 200));
        short[] pcm = new short[frames * 2];

        // 先用正弦填一块，之后每块复用（脚本本身是状态机，输入重复没有影响）
        for (int i = 0; i < frames; i++) {
            double v = 0.12 * Math.sin(6.283185307179586 * 440.0 * (i / 48000.0));
            pcm[2 * i] = (short) (v * 32767.0);
            pcm[2 * i + 1] = (short) (v * 32767.0 * 0.8);
        }

        // 先让块边界处的待切入链生效
        boolean switched = ScriptManager.pollSwitch();

        long t0 = System.nanoTime();
        int processed = 0;
        for (int b = 0; b < blocks; b++) {
            if (ScriptManager.process(pcm, frames)) processed++;
        }
        long dt = System.nanoTime() - t0;

        r.delta.put("chain", ScriptManager.activeName())
                .put("switchedNow", switched)
                .put("blocks", blocks)
                .put("processed", processed)
                .put("frames", frames)
                .put("nsPerFrame", round3((double) dt / (double) blocks / frames))
                .put("fault", ScriptManager.fault())
                .put("compileMs", ScriptManager.lastCompileMs())
                .put("levels", java.util.Arrays.toString(ScriptManager.levelReport()));
        return r;
    }

    /**
     * backend.llvm：LLVM ORC JIT 后端 vs TCC，同一脚本、同一输入、同一调用形态。
     *
     * <p>两条路径都走 {@code double[]} 平面入口，避免 PCM16 往返把差异算进测量。
     * 每轮交替先后顺序（手机上的顺序分组会被热漂移骗，见 COMPILER_BACKEND_AUDIT 第七节）。
     *
     * <p>参数：{@code eel}（.eel 路径，省略则只跑 selfTest）、{@code frames}、{@code reps}、{@code iters}。
     */
    private static Resp cmdBackendLlvm(JSONObject a) {
        Resp r = new Resp();
        if (!Llvm.available()) {
            r.ok = false;
            r.error = "LLVM 后端不可用：" + Llvm.loadError();
            return r;
        }
        String st;
        try {
            st = Llvm.selfTest();
        } catch (Throwable t) {
            r.ok = false;
            r.error = "selfTest 失败：" + t;
            return r;
        }
        r.delta.put("selfTest", st);
        if (st == null || !st.startsWith("OK")) {
            r.ok = false;
            r.error = "selfTest 未通过：" + st;
            return r;
        }

        String path = a.optString("eel", "");
        if (path.isEmpty()) return r;
        File f = new File(path);
        if (!f.isFile()) {
            r.ok = false;
            r.error = "找不到脚本：" + f.getAbsolutePath();
            return r;
        }

        final int frames = a.optInt("frames", 512);
        final int reps = a.optInt("reps", 128);
        final int iters = Math.max(3, a.optInt("iters", 8));

        String src;
        try {
            src = readText(f);
        } catch (Throwable t) {
            r.ok = false;
            r.error = "读取失败：" + t;
            return r;
        }

        long t0 = System.nanoTime();
        String ir;
        try {
            ir = Eel2Cpp.translateLibIr(src, ScriptStore.MEM_SIZE);
        } catch (Throwable t) {
            r.ok = false;
            r.error = "IR 生成失败：" + t.getMessage();
            return r;
        }
        long irMs = (System.nanoTime() - t0) / 1_000_000;

        // 诊断：只生成 IR 就返回，用来把「Java 侧」和「native 侧」的卡点分开
        if ("ir".equals(a.optString("stage"))) {
            r.delta.put("irChars", ir.length()).put("irGenMs", irMs)
                    .put("head", ir.substring(0, Math.min(200, ir.length())));
            return r;
        }

        long hl = a.has("pipe") ? Llvm.loadWithPipeline(ir, a.optString("pipe"))
                                : Llvm.load(ir);
        if (hl == 0) {
            r.ok = false;
            r.error = "LLVM 编译失败：" + Llvm.lastError();
            return r;
        }
        long ht = Tcc.load(Eel2Cpp.translateLibFast(src, ScriptStore.MEM_SIZE));
        if (ht == 0) {
            Llvm.free(hl);
            r.ok = false;
            r.error = "TCC 编译失败：" + Tcc.lastError();
            return r;
        }

        final double[] aL = new double[frames], aR = new double[frames];
        final double[] bL = new double[frames], bR = new double[frames];
        final double[] inL = new double[frames], inR = new double[frames];
        java.util.Random rnd = new java.util.Random(12345);
        for (int i = 0; i < frames; i++) {
            double t = i / 48000.0;
            inL[i] = 0.12 * Math.sin(6.283185307179586 * 440.0 * t) + 0.02 * (rnd.nextDouble() - 0.5);
            inR[i] = 0.12 * Math.sin(6.283185307179586 * 660.0 * t) - 0.02 * (rnd.nextDouble() - 0.5);
        }

        try {
            // 预热 + 位级比对（同一段输入各跑一次）
            Llvm.start(hl, 48000.0);
            Tcc.start(ht, 48000.0);
            System.arraycopy(inL, 0, aL, 0, frames);
            System.arraycopy(inR, 0, aR, 0, frames);
            Tcc.processPlanes(ht, aL, aR, frames);
            System.arraycopy(inL, 0, bL, 0, frames);
            System.arraycopy(inR, 0, bR, 0, frames);
            Llvm.process(hl, bL, bR, frames);

            long diff = 0;
            double maxd = 0;
            for (int i = 0; i < frames; i++) {
                if (aL[i] != bL[i]) { diff++; maxd = Math.max(maxd, Math.abs(aL[i] - bL[i])); }
                if (aR[i] != bR[i]) { diff++; maxd = Math.max(maxd, Math.abs(aR[i] - bR[i])); }
            }

            double[] tccNs = new double[iters], llvmNs = new double[iters];
            for (int k = 0; k < iters; k++) {
                boolean tccFirst = (k & 1) == 0;
                for (int pass = 0; pass < 2; pass++) {
                    boolean runTcc = (pass == 0) == tccFirst;
                    if (runTcc) {
                        Tcc.start(ht, 48000.0);
                        System.arraycopy(inL, 0, aL, 0, frames);
                        System.arraycopy(inR, 0, aR, 0, frames);
                        long s = System.nanoTime();
                        for (int q = 0; q < reps; q++) Tcc.processPlanes(ht, aL, aR, frames);
                        tccNs[k] = System.nanoTime() - s;
                    } else {
                        Llvm.start(hl, 48000.0);
                        System.arraycopy(inL, 0, bL, 0, frames);
                        System.arraycopy(inR, 0, bR, 0, frames);
                        long s = System.nanoTime();
                        for (int q = 0; q < reps; q++) Llvm.process(hl, bL, bR, frames);
                        llvmNs[k] = System.nanoTime() - s;
                    }
                }
            }
            java.util.Arrays.sort(tccNs);
            java.util.Arrays.sort(llvmNs);
            double tm = tccNs[iters / 2], lm = llvmNs[iters / 2];
            double samples = (double) frames * reps;

            r.delta.put("irChars", ir.length())
                    .put("irGenMs", irMs)
                    .put("loadStats", Llvm.loadStats())
                    .put("frames", frames).put("reps", reps).put("iters", iters)
                    .put("tccNsPerFrame", round3(tm / samples))
                    .put("llvmNsPerFrame", round3(lm / samples))
                    .put("ratio", round3(tm / lm))            // >1 表示 LLVM 更快
                    .put("diffSamples", diff)
                    .put("maxDiff", maxd)
                    .put("fault", Llvm.fault(hl));
        } finally {
            Llvm.free(hl);
            Tcc.free(ht);
        }
        return r;
    }

    private static String readText(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    /** 只返回写完的行：末尾没有换行的半行留到下次再读。 */
    private static List<String> readCmdLines() {
        List<String> out = new ArrayList<>();
        if (cmdFile == null || !cmdFile.isFile()) return out;
        // 调试会话不会写这么多；真写爆了就轮转，防止每次轮询把整文件读进内存
        if (cmdFile.length() > 16L * 1024 * 1024) {
            File old = new File(dir, "cmd.jsonl.1");
            //noinspection ResultOfMethodCallIgnored
            old.delete();
            //noinspection ResultOfMethodCallIgnored
            cmdFile.renameTo(old);
            return out;
        }
        try (RandomAccessFile raf = new RandomAccessFile(cmdFile, "r")) {
            byte[] buf = new byte[(int) Math.min(raf.length(), 4 * 1024 * 1024)];
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            int start = 0;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    String line = text.substring(start, i).trim();
                    if (!line.isEmpty()) out.add(line);
                    start = i + 1;
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static JSONObject parse(String line) {
        try {
            return new JSONObject(line);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static double db(double linear) {
        return linear > 1e-6 ? 20 * Math.log10(linear) : -120;
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ');
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }

    /**
     * 从自检文本里取一条 hash。
     *
     * @param key 行必须包含的关键字（"设备链路" / "hash"）
     */
    private static Long parseHashLine(String text, String key) {
        for (String line : text.split("\n")) {
            if (!line.contains(key)) continue;
            int at = line.indexOf("0x");
            if (at < 0) continue;
            if ("hash".equals(key) && line.contains("设备链路")) continue;   // 设备链路那条不是主 hash
            int k = at + 2;
            while (k < line.length() && "0123456789abcdefABCDEF".indexOf(line.charAt(k)) >= 0) k++;
            try {
                return Long.parseUnsignedLong(line.substring(at + 2, k), 16);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void refreshCache(File f) {
        long m = f.lastModified();
        if (f.getAbsolutePath().equals(cachePath) && m == cacheMtime) return;
        try {
            cacheParams = EelParams.scan(f);
            cacheInit = 0;
            cacheSample = 0;
            String[] ls = EelParams.lines(f);
            for (int i = 0; i < ls.length; i++) {
                String t = ls[i].trim();
                if (t.startsWith("@init") && cacheInit == 0) cacheInit = i + 1;
                if (t.startsWith("@sample") && cacheSample == 0) cacheSample = i + 1;
            }
            cachePath = f.getAbsolutePath();
            cacheMtime = m;
        } catch (Throwable t) {
            cacheParams = Collections.emptyList();
        }
    }

    private static int assetInit = -1, assetSample = -1;

    private static int[] assetSections() {
        if (assetInit >= 0) return new int[]{assetInit, assetSample};
        try (java.io.InputStream is = app.getAssets().open("x176.eel")) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bos.size() < 4 * 1024 * 1024 && (n = is.read(buf)) > 0) bos.write(buf, 0, n);
            String[] ls = new String(bos.toByteArray(), StandardCharsets.UTF_8).split("\n", -1);
            int init = 0, sample = 0;
            for (int i = 0; i < ls.length; i++) {
                String t = ls[i].trim();
                if (t.startsWith("@init") && init == 0) init = i + 1;
                if (t.startsWith("@sample") && sample == 0) sample = i + 1;
            }
            assetInit = init;
            assetSample = sample;
            return new int[]{init, sample};
        } catch (Throwable t) {
            return new int[]{0, 0};      // 读不到就每次重试，不缓存失败
        }
    }

    private static String versionName() {
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            return pi.versionName == null ? "?" : pi.versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    private static long[] downloadsMeta(String name) {
        long size = 0, mtime = 0;
        try (Cursor c = app.getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED},
                MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                new String[]{name},
                MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
            if (c != null && c.moveToFirst()) {
                size = c.getLong(0);
                mtime = c.getLong(1) * 1000L;
            }
        } catch (Throwable ignored) {
        }
        return new long[]{size, mtime};
    }

    // 让 AudioManager 引用不被 IDE 标成未使用（Probes 里会用到同一套口径）
    static AudioManager audio() {
        return (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
    }

    static Handler main() {
        return new Handler(Looper.getMainLooper());
    }

    static Context ctx() {
        return app;
    }

    static String localeString(double v) {
        return String.format(Locale.US, "%.2f", v);
    }
}
