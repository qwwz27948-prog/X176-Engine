package com.x176.engine;

import android.content.Context;

import com.x176.engine.eel.Eel2Cpp;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 脚本运行时（多脚本级联）。
 *
 * 职责：决定这一块音频交给「内置引擎」还是「用户脚本链」。
 *  · 用户脚本在后台线程逐个编译（TCC），编好后整条链挂到 pending
 *  · 音频线程在块边界看到 pending 就整条换掉，并让路 120 ms（避免爆音）
 *  · 多个脚本按挂载顺序级联：A 的输出就是 B 的输入
 *  · 任何失败都退回内置引擎，绝不让音频断掉
 */
final class ScriptManager {

    private static final int MEM_SIZE = 700000;
    /** LLVM 对象缓存目录（首次挂载时按 ctx 惰性创建；null 则每次重编）。 */
    private static volatile String llvmCacheDir;
    /**
     * 同步编译的 IR 上限（字符）。超过这个规模就本次用 TCC、后台烘缓存，烘好后自动重挂一次。
     *
     * <p>r68 起从 300 KB 提到 4 MB：编译跑在 {@code x176-script-build} 线程，音频线程继续跑旧链，
     * 块边界才换链，所以「同步」不会断音，只是导入后要多等几秒。
     * 实测：25 KB→130 ms，76 KB→250 ms，1.36 MB→4.4 s（Quantum）。
     */
    private static final int LLVM_INLINE_LIMIT = 4 * 1024 * 1024;
    /** 正在后台预热的 IR（避免同一条重复排） */
    private static final java.util.Set<Integer> warming = java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());
    /** 已经自动重挂过的 IR：只尝试一次，避免 warm 失败时无限循环。 */
    private static final java.util.Set<Integer> autoWarmed = java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());
    /** 对象缓存上限（个）。超出按 mtime 删最旧。 */
    private static final int OBJ_CACHE_MAX = 32;
    private static final long[] EMPTY = new long[0];

    private static volatile long[] chain = EMPTY;   // 生效中的句柄链（音频线程只读引用）
    private static volatile String name = "";       // 当前链的显示名
    private static volatile long[] pendingChain;    // 待切入的链，null = 没有
    private static volatile String pendingName = "";
    /** 整条链用的后端：true = LLVM ORC JIT，false = libtcc。链保持同构，不混用。 */
    /** 后端偏好：auto = 能用 LLVM 就用；tcc = 强制回退（对照实验/排障用）。 */
    private static volatile String backendPref = "auto";
    /** LLVM IR 内存检查档：full/safe/none；默认 safe（与 TCC fast 对齐，设备实测 -28.6%），dev 通道可切。 */
    private static volatile String irMemCheck = Eel2Cpp.MEM_SAFE;
    private static volatile boolean chainLlvm;
    private static volatile boolean pendingLlvm;
    /** 后端判定的附带事实：是否自动回退、原因码（见 BackendPolicy）。 */
    private static volatile boolean pendingFallback;
    private static volatile String pendingReason = "";
    private static volatile boolean chainFallback;
    private static volatile String chainReason = "";
    private static volatile boolean building;
    private static volatile String lastError = "";
    /** 最近一次整链编译耗时（debug 通道的 state.script.compileMs）。 */
    private static volatile long lastCompileMs;
    /** 最近一次编译的 IR 体量（KB）：LLVM 走 IR，TCC 走转译出的 C 源码。 */
    private static volatile int lastIrKb;
    /** LLVM 上一次 load 的分阶段耗时 / 缓存命中标记（"cache-hit"）。 */
    private static volatile String lastStats = "";
    /** 每一级的编译结果：ok 为 "123ms"，失败为 "失败：原因"（probe chain 用）。 */
    private static volatile String[] levelReport = new String[0];
    /**
     * 请求代号：只让「最新一次」挂载请求生效。
     * 之前用 building 做互斥，后到的请求会被直接丢掉 —— 表现就是点了别的脚本，
     * 旧脚本（例如内置 X176 Warm Body）还在响，用户无法确认新脚本是否被唤醒；
     * 反过来旧的编译线程晚一步完成，又会把用户已经切走的脚本装回来。
     */
    private static volatile int gen;

    private ScriptManager() {
    }

    static String activeName() {
        return name.isEmpty() ? "内置 X176 Warm Body" : name;
    }

    /** 当前生效的脚本数量（0 = 内置引擎）。 */
    static int mounted() {
        return chain.length;
    }

    static String lastError() {
        return lastError;
    }

    static boolean building() {
        return building;
    }

    static long lastCompileMs() {
        return lastCompileMs;
    }

    static String[] levelReport() {
        return levelReport;
    }

    // ==================================================================
    //  状态可见性（r68）：UI 只读这些，不再猜后端
    // ==================================================================

    /**
     * 当前这条链用的后端。<b>只反映真实安装结果</b>，不是偏好：
     * 优先看已生效的链；还没换链（未启用 / 刚编译完）就看待切入的链。
     *
     * @return "LLVM JIT" / "TCC" / "内置引擎"
     */
    static String backendLabel() {
        long[] c = chain;
        boolean llvm = chainLlvm;
        if (c.length == 0) {
            long[] pc = pendingChain;
            if (pc == null || pc.length == 0) return "内置引擎";
            llvm = pendingLlvm;
        }
        return llvm ? "LLVM JIT" : "TCC";
    }

    /** 报告用：实际生效链的后端代码 llvm / tcc / builtin（不猜偏好）。 */
    static String backendCode() {
        long[] c = chain;
        boolean llvm = chainLlvm;
        if (c.length == 0) {
            long[] pc = pendingChain;
            if (pc == null || pc.length == 0) return "builtin";
            llvm = pendingLlvm;
        }
        return BackendPolicy.code(llvm);
    }

    /** 报告用：请求的后端（auto / tcc）。 */
    static String requestedBackend() {
        return BackendPolicy.TCC.equals(backendPref) ? BackendPolicy.TCC : BackendPolicy.AUTO;
    }

    /** 报告用：当前链是否由自动降级得到。 */
    static boolean backendFallback() {
        return chainFallback;
    }

    /** 报告用：降级原因码，无降级时为空。 */
    static String backendReason() {
        return chainReason;
    }

    /**
     * 一行可读摘要："LLVM JIT · 7864 ms · IR 1330 KB · 缓存命中"。
     * 分段耗时（parse/passes/codegen）只留在 {@link #lastStats()} 里给调试通道，
     * 状态行放不下也不该占三行。
     */
    static String statusLine() {
        long[] c = chain;
        boolean llvm = chainLlvm;
        if (c.length == 0) {
            long[] pc = pendingChain;
            if (pc == null || pc.length == 0) return "";
            llvm = pendingLlvm;
        }
        StringBuilder sb = new StringBuilder(llvm ? "LLVM JIT" : "TCC");
        if (lastCompileMs > 0) sb.append(" · ").append(lastCompileMs).append(" ms");
        if (lastIrKb > 0) sb.append(" · IR ").append(lastIrKb).append(" KB");
        if (llvm && lastStats != null && lastStats.contains("cache-hit")) sb.append(" · 缓存命中");
        return sb.toString();
    }

    static int lastIrKb() {
        return lastIrKb;
    }

    static String lastStats() {
        return lastStats;
    }

    /**
     * 上一次真正装上链的后端与时间（读 prefs，跨进程有效）。
     * 进程重启后 chain 是空的，UI 不能因此谎称「TCC」，要显示「上次：LLVM JIT · 3 分钟前」。
     *
     * @return 空串 = 从来没挂过脚本
     */
    static String lastRun(Context ctx) {
        if (ctx == null) return "";
        android.content.SharedPreferences p = ctx.getSharedPreferences("x176", Context.MODE_PRIVATE);
        String be = p.getString("sb_backend", "");
        if (be == null || be.isEmpty()) return "";
        long ms = p.getLong("sb_ms", 0);
        int kb = p.getInt("sb_ir_kb", 0);
        long at = p.getLong("sb_at", 0);
        String nm = p.getString("sb_name", "");
        StringBuilder sb = new StringBuilder("上次：")
                .append("llvm".equals(be) ? "LLVM JIT" : "TCC");
        if (ms > 0) sb.append(" · ").append(ms).append(" ms");
        if (kb > 0) sb.append(" · IR ").append(kb).append(" KB");
        if (at > 0) sb.append(" · ").append(ago(System.currentTimeMillis() - at));
        if (nm != null && !nm.isEmpty()) sb.append(" · ").append(nm);
        return sb.toString();
    }

    private static String ago(long deltaMs) {
        long s = Math.max(0, deltaMs) / 1000;
        if (s < 60) return s + " 秒前";
        long m = s / 60;
        if (m < 60) return m + " 分钟前";
        long h = m / 60;
        if (h < 24) return h + " 小时前";
        return (h / 24) + " 天前";
    }

    /** 落盘「上次运行」：编译完成、链真正待切入时写一次。 */
    private static void persistLastRun(Context ctx, boolean llvm, String name, long ms, int irKb) {
        if (ctx == null) return;
        try {
            ctx.getSharedPreferences("x176", Context.MODE_PRIVATE).edit()
                    .putString("sb_backend", llvm ? "llvm" : "tcc")
                    .putString("sb_name", name == null ? "" : name)
                    .putLong("sb_ms", ms)
                    .putInt("sb_ir_kb", irKb)
                    .putLong("sb_at", System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 清掉 LLVM 对象缓存（"重新编译（LLVM）"用）。
     * 缓存名由 native 侧的「LLVM 版本 + IR 的 FNV-1a」决定，Java 无法精确重建，
     * 所以整目录清空；脚本通常 ≤3 个，重编成本可接受。
     *
     * @return 删除的 .o 个数
     */
    static int clearObjectCache() {
        String dir = llvmCacheDir;
        if (dir == null) return 0;
        int n = 0;
        try {
            File[] objs = new File(dir).listFiles((d, name) -> name.endsWith(".o"));
            if (objs != null) {
                for (File f : objs) {
                    if (f.delete()) n++;
                }
            }
        } catch (Throwable ignored) {
        }
        return n;
    }

    /** 对象缓存超过上限时按 mtime 删最旧（.o 只增不减会一直吃内部存储）。 */
    private static void trimObjectCache() {
        String dir = llvmCacheDir;
        if (dir == null) return;
        try {
            File[] objs = new File(dir).listFiles((d, name) -> name.endsWith(".o"));
            if (objs == null || objs.length <= OBJ_CACHE_MAX) return;
            java.util.Arrays.sort(objs, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < objs.length - OBJ_CACHE_MAX; i++) {
                //noinspection ResultOfMethodCallIgnored
                objs[i].delete();
            }
        } catch (Throwable ignored) {
        }
    }

    /** dev：切后端偏好（auto / tcc）。下次 mount 生效。 */
    static void setBackendPref(String p) {
        backendPref = "tcc".equals(p) ? "tcc" : "auto";
    }

    /** dev：切 LLVM 内存检查档（full/safe/none）。下次 mount 生效。 */
    static void setIrMemCheck(String m) {
        irMemCheck = Eel2Cpp.MEM_SAFE.equals(m) || Eel2Cpp.MEM_NONE.equals(m) ? m : Eel2Cpp.MEM_FULL;
    }

    static String irMemCheck() {
        return irMemCheck;
    }

    static String backendPref() {
        return backendPref;
    }

    /** 当前链上所有脚本的越界错误码之和（0 = 正常）。 */
    static int fault() {
        long[] c = chain;
        boolean llvm = chainLlvm;
        int f = 0;
        for (long h : c) {
            try {
                f += llvm ? Llvm.fault(h) : Tcc.fault(h);
            } catch (Throwable ignored) {
            }
        }
        return f;
    }

    /** 音频线程调用：true = 这一块已由用户脚本链处理。 */
    static boolean process(short[] pcm, int frames) {
        long[] c = chain;
        if (c.length == 0) return false;
        if (chainLlvm) Llvm.processChainPcm(c, pcm, frames);
        else Tcc.processChain(c, pcm, frames);
        return true;
    }

    /** 块边界检查是否有待切换的链；返回 true 表示此刻正在切换（宿主应让路）。 */
    static boolean pollSwitch() {
        long[] pc = pendingChain;
        if (pc == null) return false;
        long[] old = chain;
        boolean oldLlvm = chainLlvm;
        chain = pc;
        chainLlvm = pendingLlvm;
        chainFallback = pendingFallback;
        chainReason = pendingReason;
        name = pendingName;
        pendingChain = null;
        pendingName = "";
        pendingFallback = false;
        pendingReason = "";
        if (old.length > 0) {
            // 旧句柄延迟释放，避免正在使用时被 free
            freeLater(old, oldLlvm);
        }
        CaptureService.log("script chain -> " + name + " (" + pc.length
                + (chainLlvm ? ", llvm-jit" : ", tcc") + ")");
        // 音频线程只入队，真正写文件在 DevChannel 的 publisher 里（dev 构建才有）
        DevBridge.scriptMounted(name, pc.length);
        return true;
    }

    /** 延迟 200 ms 再 free：音频线程可能正拿着这组句柄在 Tcc.processChain 里。 */
    private static void freeLater(final long[] victims, final boolean llvm) {
        if (victims.length == 0) return;
        new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
            }
            for (long h : victims) {
                if (llvm) Llvm.free(h);
                else Tcc.free(h);
            }
        }, "x176-script-free").start();
    }

    /** 选回内置引擎。 */
    static void useBuiltin() {
        gen++;              // 取消还在跑的编译，别让它一会儿又把旧脚本装回来
        building = false;
        long[] old = chain;
        boolean oldLlvm = chainLlvm;
        chain = EMPTY;
        chainLlvm = false;
        chainFallback = false;
        chainReason = "";
        name = "";
        pendingChain = null;
        pendingName = "";
        pendingFallback = false;
        pendingReason = "";
        // 切回内置后不该还挂着上一个脚本的报错/逐级编译结果
        lastError = "";
        levelReport = new String[0];
        // 以前这里是立即 free：UI 线程刚把 chain 置空，音频线程可能已经读过旧引用并正在
        // processChain 里，释放后就是野指针 —— 这就是「从脚本切回 X176 Warm Body 闪退」。
        freeLater(old, oldLlvm);
        CaptureService.log("script -> builtin");
    }

    /** 只挂一个脚本（单击切换的语义）。 */
    static void selectEel(Context ctx, String displayName, File eel) {
        List<File> fs = new ArrayList<>();
        List<String> ns = new ArrayList<>();
        fs.add(eel);
        ns.add(displayName);
        mountSet(ctx, fs, ns);
    }

    /** 重新编译并切换为一组脚本，顺序 = 处理顺序。后到的请求会取代先到的（不再丢弃）。 */
    static void mountSet(final Context ctx, final List<File> files, final List<String> names) {
        mountSet(ctx, files, names, null);
    }

    /**
     * @param onDone 编译结束（成功/失败/被新请求取代）后回到主线程执行一次，
     *               让调用方能把「已生效 / 失败原因」提示给用户，而不是靠猜时间
     */
    static void mountSet(final Context ctx, final List<File> files, final List<String> names,
                         final Runnable onDone) {
        final int my = ++gen;
        building = true;
        // LLVM 对象缓存目录：首次使用时建好（系统清缓存后会重建）
        if (llvmCacheDir == null) {
            try {
                File d = new File(ctx.getCacheDir(), "llvmjit");
                if (!d.isDirectory() && !d.mkdirs()) {
                    CaptureService.log("llvm cache dir 建不出来：" + d);
                }
                llvmCacheDir = d.getAbsolutePath();
            } catch (Throwable t) {
                CaptureService.log("llvm cache dir 异常：" + t);
            }
        }
        lastError = "";
        final List<File> fs = new ArrayList<>(files);
        final List<String> ns = new ArrayList<>(names);
        new Thread(() -> {
            List<Long> hs = new ArrayList<>();
            List<String> ok = new ArrayList<>();
            StringBuilder err = new StringBuilder();
            String[] levels = new String[fs.size()];
            long chainT0 = System.nanoTime();

            // 后端选择：链保持同构。先整链试 LLVM（编译慢但执行快）；任一脚本失败就整链回退 TCC。
            // 不做「TCC 先起播、LLVM 后台换」的热切换：那需要把 @init 状态与 mem 槽逐字节搬过去，
            // 两套代码生成器的全局布局必须完全一致，风险远大于收益。
            final boolean[] useLlvm = {false};
            final String[] warmNote = {""};
            final int[] irKb = {0};
            final String[] llvmFail = {""};
            final boolean llvmAvailable = Llvm.available();
            if (llvmAvailable && !"tcc".equals(backendPref)) {
                long[] lh = buildLlvmChain(ctx, fs, ns, levels, warmNote, irKb, llvmFail);
                if (lh != null) {
                    useLlvm[0] = true;
                    for (int i = 0; i < lh.length; i++) {
                        hs.add(lh[i]);
                        ok.add(ns.get(i));
                    }
                }
            }
            // 判定只依据真实探测结果：库是否可用、是否真的尝试、尝试的真实结果。
            // 不能按 backendPref 猜——auto 也可能因为加载失败而落到 TCC。
            final BackendPolicy.Result backend = BackendPolicy.resolve(
                    llvmAvailable, backendPref, useLlvm[0] ? "" : llvmFail[0]);

            for (int i = 0; i < fs.size(); i++) {
                if (useLlvm[0]) break;
                long levelT0 = System.nanoTime();
                long h = 0;
                String why = "";
                try {
                    if (!Tcc.isLoaded()) {
                        why = "编译器未加载：" + Tcc.loadError();
                    } else {
                        File eel = fs.get(i);
                        // 增量编译缓存：同名 .c 比 .eel 新、非空、完整 -> 直接复用，跳过转译
                        String c = ScriptStore.cachedC(eel, true);
                        boolean fromCache = c != null;
                        if (fromCache) {
                            CaptureService.log("script reuse .c " + eel.getName());
                        } else {
                            // 用户脚本走性能档（省掉每次访存的范围检查）
                            c = Eel2Cpp.translateLibFast(readSrc(eel), MEM_SIZE);
                            ScriptStore.saveC(eel, c);      // 落盘，下次切换直接命中
                        }
                        h = Tcc.load(c);
                        if (h == 0 && fromCache) {
                            // 缓存产物编不过（旧版本/损坏）：丢掉缓存，重转一次再编
                            String stale = Tcc.lastError();
                            ScriptStore.dropC(eel);
                            c = Eel2Cpp.translateLibFast(readSrc(eel), MEM_SIZE);
                            ScriptStore.saveC(eel, c);
                            h = Tcc.load(c);
                            CaptureService.log("script cache rebuild " + eel.getName()
                                    + " (" + (stale == null ? "" : stale.replace('\n', ' ')) + ")");
                        }
                        if (h == 0) {
                            why = Tcc.lastError();
                            if (why.isEmpty()) why = "未知原因";
                            if (why.length() > 200) why = why.substring(0, 200) + "…";
                        }
                        irKb[0] = Math.max(irKb[0], (c.length() + 1023) / 1024);
                    }
                } catch (Throwable t) {
                    why = t.toString();
                }
                if (h != 0) {
                    Tcc.start(h, CaptureService.SAMPLE_RATE);
                    hs.add(h);
                    ok.add(ns.get(i));
                    levels[i] = ((System.nanoTime() - levelT0) / 1_000_000L) + "ms" + warmNote[0];
                } else {
                    if (err.length() > 0) err.append(" / ");
                    err.append(ns.get(i)).append("：").append(why.replace('\n', ' '));
                    levels[i] = "失败：" + why.replace('\n', ' ');
                    CaptureService.log("script build FAIL " + ns.get(i) + " " + why);
                }
            }
            lastCompileMs = (System.nanoTime() - chainT0) / 1_000_000L;
            lastIrKb = irKb[0];
            if (useLlvm[0]) {
                try {
                    String st = Llvm.loadStats();
                    if (st != null) lastStats = st;
                } catch (Throwable ignored) {
                }
            } else {
                lastStats = "";
            }
            levelReport = levels;
            if (my != gen) {
                // 已被更新的请求取代：自己编好的句柄没人要了，直接放掉，绝不安装
                for (long h : hs) {
                    if (useLlvm[0]) Llvm.free(h);
                    else Tcc.free(h);
                }
                CaptureService.log("script build superseded " + join(ns));
                finish(onDone);
                return;
            }
            if (hs.isEmpty()) {
                lastError = "编译失败：" + (err.length() == 0 ? "未知原因" : err.toString());
            } else {
                long[] arr = new long[hs.size()];
                for (int i = 0; i < arr.length; i++) arr[i] = hs.get(i);
                pendingChain = arr;
                pendingLlvm = useLlvm[0];
                pendingFallback = backend.fallback;
                pendingReason = backend.reason;
                pendingName = join(ok);
                if (err.length() > 0) lastError = "部分失败：" + err;
                // 记录「上次运行」：进程重启后 UI 靠它显示真实后端，而不是回落成假的 TCC
                persistLastRun(ctx, useLlvm[0], pendingName, lastCompileMs, lastIrKb);
            }
            trimObjectCache();
            building = false;
            finish(onDone);
        }, "x176-script-build").start();
    }

    /**
     * 后台烘缓存：编好 .o 后不建 JIT，下次 mount 直接命中。
     *
     * <p>r68：烘好后**自动重挂一次**，把「TCC 秒起」的脚本换成 LLVM，
     * 不用用户自己切走再切回。三条护栏：
     * ① 只有 warm 真成功（.o 落地）才重挂；② 同一请求代号（gen）未变；
     * ③ 同一条 IR 只自动重挂一次，失败就停，避免无限循环。
     */
    private static void warmInBackground(final Context ctx, final List<File> fs,
                                        final List<String> ns, final String ir, final int genAt) {
        final String dir = llvmCacheDir;
        if (dir == null) return;
        final Integer key = ir.hashCode();
        if (!warming.add(key)) return;
        new Thread(() -> {
            long t0 = System.nanoTime();
            try {
                boolean ok = Llvm.warmCache(ir, dir);
                CaptureService.log("llvm warm " + (ok ? "ok" : "fail") + " "
                        + ((System.nanoTime() - t0) / 1_000_000L) + "ms");
                if (ok && gen == genAt && autoWarmed.add(key)) {
                    CaptureService.log("llvm warm done -> auto remount");
                    mountSet(ctx, fs, ns, null);
                }
            } catch (Throwable t) {
                CaptureService.log("llvm warm 异常 " + t);
            } finally {
                warming.remove(key);
            }
        }, "x176-llvm-warm").start();
    }

    /**
     * 整链尝试 LLVM 后端。任一级失败就返回 null（并释放已编好的句柄），由调用方回退 TCC。
     * 失败原因写进 levels[i]，方便 probe 看清是哪一级、为什么。
     */
    private static long[] buildLlvmChain(Context ctx, List<File> fs, List<String> ns, String[] levels,
                                         String[] warmNote, int[] irKb, String[] failOut) {
        long[] out = new long[fs.size()];
        int done = 0;
        try {
            for (int i = 0; i < fs.size(); i++) {
                long t0 = System.nanoTime();
                // 源码没变就复用 .ll：mount/切脚本不必每次重跑 Java 转译。
                String ir = ScriptStore.cachedIr(fs.get(i), irMemCheck);
                if (ir == null) {
                    ir = Eel2Cpp.translateLibIr(readSrc(fs.get(i)), MEM_SIZE, irMemCheck);
                    ScriptStore.saveIr(fs.get(i), ir, irMemCheck);
                }
                irKb[0] = Math.max(irKb[0], (ir.length() + 1023) / 1024);
                if (ir.length() > LLVM_INLINE_LIMIT && llvmCacheDir != null
                        && !Llvm.hasCached(ir, llvmCacheDir)) {
                    // 极端大脚本（>4 MB IR）：先让 TCC 秒起播，后台把 .o 烘出来；
                    // 烘好会自动重挂一次切到 LLVM（见 warmInBackground）。
                    warmInBackground(ctx, fs, ns, ir, gen);
                    warmNote[0] = "（IR " + (ir.length() / 1024) + "KB，后台预热 LLVM）";
                    CaptureService.log("llvm warm queued " + ns.get(i) + " " + ir.length() + " chars");
                    for (int k = 0; k < done; k++) Llvm.free(out[k]);
                    failOut[0] = BackendPolicy.R_WARM_PENDING;
                    return null;
                }
                long h = Llvm.loadCached(ir, llvmCacheDir);
                if (h == 0) {
                    String why = Llvm.lastError();
                    if (why == null || why.isEmpty()) why = "未知原因";
                    if (why.length() > 200) why = why.substring(0, 200) + "…";
                    levels[i] = "LLVM 失败：" + why.replace('\n', ' ');
                    CaptureService.log("llvm build FAIL " + ns.get(i) + " " + why);
                    for (int k = 0; k < done; k++) Llvm.free(out[k]);
                    failOut[0] = BackendPolicy.R_LOAD_FAILED;
                    return null;
                }
                Llvm.start(h, CaptureService.SAMPLE_RATE);
                out[done++] = h;
                levels[i] = "LLVM " + ((System.nanoTime() - t0) / 1_000_000L) + "ms";
            }
            return out;
        } catch (Throwable t) {
            String why = t.toString();
            for (int k = 0; k < done; k++) Llvm.free(out[k]);
            for (int i = 0; i < levels.length; i++) {
                if (levels[i] == null) levels[i] = "LLVM 异常：" + why;
            }
            CaptureService.log("llvm build exception " + why);
            failOut[0] = BackendPolicy.R_EXCEPTION;
            return null;
        }
    }

    /** 编译线程收尾：把回调送回主线程（脚本构建全程不碰 UI）。 */
    private static void finish(Runnable onDone) {
        if (onDone == null) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(onDone);
    }

    /** 读脚本源码（转译输入）。 */
    private static String readSrc(File f) throws java.io.IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static String join(List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String n : names) {
            if (sb.length() > 0) sb.append(" ＋ ");
            sb.append(n);
        }
        return sb.toString();
    }
}
