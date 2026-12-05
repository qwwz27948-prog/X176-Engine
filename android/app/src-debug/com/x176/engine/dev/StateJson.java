package com.x176.engine.dev;

import java.util.List;

/** state / resp 的序列化（纯函数，PC 可单测）。 */
public final class StateJson {

    private StateJson() {
    }

    public static String state(DevSnapshot s) {
        Json.Obj o = new Json.Obj()
                .put("pid", s.pid)
                .put("t", s.t)
                .put("cseq", s.cseq)
                .put("eseq", s.eseq)
                .put("version", new Json.Obj()
                        .put("name", s.verName)
                        .put("code", s.verCode))
                .put("script", new Json.Obj()
                        .put("name", s.scriptName)
                        .put("chain", Json.strings(s.chain))
                        .put("state", s.scriptState)
                        .put("bytes", s.scriptBytes)
                        .put("compileMs", s.compileMs)
                        .put("build", new Json.Obj()
                                .put("javaMs", s.buildJavaMs)
                                .put("irKb", s.buildIrKb)
                                .put("parseMs", s.buildParseMs)
                                .put("passesMs", s.buildPassesMs)
                                .put("printMs", s.buildPrintMs)
                                .put("splitMs", s.buildSplitMs)
                                .put("chunkParseMs", s.buildChunkParseMs)
                                .put("codegenMs", s.buildCodegenMs)
                                .put("linkMs", s.buildLinkMs)
                                .put("cacheHit", s.buildCacheHit)
                                .put("deadFns", s.buildDeadFns)
                                .put("memCheck", s.buildMemCheck)
                                .put("text", s.buildText))
                        .put("backend", s.backend)
                        .put("requestedBackend", s.backendRequested)
                        .put("fallback", s.backendFallback)
                        .put("reason", s.backendReason)
                        .put("sections", new Json.Obj()
                                .put("initLine", s.initLine)
                                .put("sampleLine", s.sampleLine))
                        .put("lastError", s.lastError))
                .put("engine", new Json.Obj()
                        .put("active", s.engineActive)
                        .put("mode", s.engineMode)
                        .put("sampleRate", s.sampleRate)
                        .put("blockSize", s.blockSize)
                        .put("latencyMs", s.latencyMs)
                        .put("fault", s.fault)
                        .put("xrun", s.xrun))
                .put("stats", new Json.Obj()
                        .put("inDb", s.inDb)
                        .put("outDb", s.outDb)
                        .put("rmsInDb", s.rmsInDb)
                        .put("rmsOutDb", s.rmsOutDb)
                        .put("grDb", s.grDb)
                        .put("t", s.statsT)
                        .put("n", s.statsN)
                        .put("windowMs", s.windowMs)
                        .put("toneHz", s.toneHz)
                        .put("usPerSample", s.usPerSample)
                        .put("budgetPct", s.budgetPct)
                        .put("worstBlockUs", s.worstBlockUs))
                .put("params", params(s))
                .put("layout", new Json.Obj()
                        .put("imeTop", s.imeTop)
                        .put("saveBottom", s.saveBottom));

        if (s.selfScriptHash != null || s.selfDeviceHash != null || s.selfPass != null) {
            Json.Obj st = new Json.Obj();
            if (s.selfScriptHash != null) st.put("scriptHash", hex(s.selfScriptHash));
            if (s.selfDeviceHash != null) st.put("deviceHash", hex(s.selfDeviceHash));
            if (s.selfPass != null) st.put("pass", s.selfPass.booleanValue());
            if (s.selfMs != null) st.put("ms", s.selfMs.longValue());
            o.put("selftest", st);
        }

        if (s.exportPath != null) {
            Json.Obj ex = new Json.Obj().put("path", s.exportPath);
            if (s.exportMode != null) ex.put("mode", s.exportMode);
            if (s.exportSize != null) ex.put("size", s.exportSize.longValue());
            if (s.exportMtime != null) ex.put("mtime", s.exportMtime.longValue());
            o.put("lastExport", ex);
        }

        o.put("counters", new Json.Obj().put("compile", s.compileCount));
        return o.end();
    }

    private static Json.Obj params(DevSnapshot s) {
        Json.Arr items = new Json.Arr();
        for (DevSnapshot.Item it : s.items) {
            items.add(new Json.Obj()
                    .put("name", it.name)
                    .put("value", it.value)
                    .put("orig", it.orig)
                    .put("delta", it.value - it.orig));
        }
        return new Json.Obj()
                .put("total", s.paramTotal)
                .put("visibleCount", s.paramVisible)
                .put("changedCount", s.paramChanged)
                .put("items", items);
    }

    /**
     * 一条命令的响应。{@code stateJson} 必须是命令执行完之后的那一次采样（整体复用，
     * 不允许各字段分别重新读）。
     */
    public static String resp(long cseq, String cmd, boolean ok, long t, long durationMs,
                              String trigger, List<Long> events, Json.Obj delta,
                              String stateJson, String error, String probeJson) {
        return resp(cseq, cmd, ok, t, durationMs, trigger, events, delta, stateJson,
                error, probeJson, null, null);
    }

    /** v6：多一个顶层 {@code action}（ui.act 的 id/op/from/to），其余字段不变。 */
    public static String resp(long cseq, String cmd, boolean ok, long t, long durationMs,
                              String trigger, List<Long> events, Json.Obj delta,
                              String stateJson, String error, String probeJson,
                              String actionJson) {
        return resp(cseq, cmd, ok, t, durationMs, trigger, events, delta, stateJson,
                error, probeJson, actionJson, null);
    }

    /** v6：再加一个顶层 {@code invariants} 数组（ui.act 每步固定跑）。 */
    public static String resp(long cseq, String cmd, boolean ok, long t, long durationMs,
                              String trigger, List<Long> events, Json.Obj delta,
                              String stateJson, String error, String probeJson,
                              String actionJson, String invariantsJson) {
        return resp(cseq, cmd, ok, t, durationMs, trigger, events, delta, stateJson,
                error, probeJson, actionJson, invariantsJson, null);
    }

    /** v6：最后一个顶层 {@code frame}（ui.frame 的抓帧结果）。 */
    public static String resp(long cseq, String cmd, boolean ok, long t, long durationMs,
                              String trigger, List<Long> events, Json.Obj delta,
                              String stateJson, String error, String probeJson,
                              String actionJson, String invariantsJson, String frameJson) {
        Json.Obj o = new Json.Obj()
                .put("cseq", cseq)
                .put("cmd", cmd == null ? "" : cmd)
                .put("ok", ok)
                .put("t", t)
                .put("durationMs", durationMs)
                .put("trigger", trigger == null ? "cli" : trigger)
                .put("events", Json.longs(events))
                .put("delta", delta == null ? new Json.Obj() : delta)
                .raw("state", oneLine(stateJson));
        if (error != null && !error.isEmpty()) o.put("error", error);
        if (probeJson != null && !probeJson.isEmpty()) o.raw("probe", oneLine(probeJson));
        if (actionJson != null && !actionJson.isEmpty()) o.raw("action", oneLine(actionJson));
        if (invariantsJson != null && !invariantsJson.isEmpty()) {
            o.raw("invariants", oneLine(invariantsJson));
        }
        if (frameJson != null && !frameJson.isEmpty()) o.raw("frame", oneLine(frameJson));
        return o.end();
    }

    /**
     * JSONL 是一行一条：state 字符串里若带换行（文件读取、格式化输出），
     * 整条 resp 会被拆成两行，CLI 侧按行解析时直接判定为非法 JSON。
     */
    private static String oneLine(String s) {
        if (s == null) return "";
        if (s.indexOf('\n') < 0 && s.indexOf('\r') < 0) return s;
        return s.replace("\r", "").replace("\n", "");
    }

    private static String hex(long v) {
        return String.format(java.util.Locale.US, "0x%016X", v);
    }
}
