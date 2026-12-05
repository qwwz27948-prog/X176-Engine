package com.x176.engine.dev;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

/**
 * PC 侧协议自检：用纯 Java 生成 state / resp / probe 样本，
 * 再交给 tools/device/contract_check.py 做结构校验。
 *
 * <p>它不碰 Android，也不验证采集值是否正确 —— 只证明「写出来的报文结构合法」。
 * 真机数据由 DevChannel 采集，结构走同一套 StateJson / ProbeResult。
 */
public final class ProtoSelfCheck {

    public static void main(String[] args) throws Exception {
        File out = new File(args.length > 0 ? args[0] : ".");
        out.mkdirs();

        DevSnapshot s = new DevSnapshot();
        s.pid = 4242;
        s.t = 1234567;
        s.cseq = 7;
        s.eseq = 19;
        s.verName = "1.0.00-dev";
        s.verCode = 10000;
        s.scriptName = "Quantum 6 Freedom 1.8.41";
        s.chain = Arrays.asList("Quantum 6 Freedom 1.8.41", "Warm Body");
        s.scriptState = "running";
        s.scriptBytes = 237568;
        s.compileMs = 113;
        s.initLine = 12;
        s.sampleLine = 345;
        s.lastError = null;
        s.engineActive = true;
        s.engineMode = "full";
        s.sampleRate = 48000;
        s.blockSize = 256;
        s.latencyMs = 5.33;
        s.fault = 0;
        s.xrun = 0;
        s.inDb = -12.3;
        s.outDb = -6.1;
        s.rmsInDb = -18.0;
        s.rmsOutDb = -12.0;
        s.grDb = 0;
        s.statsT = 1234560;
        s.statsN = 42;
        s.toneHz = 440.2;
        s.usPerSample = 0.31;
        s.budgetPct = 41.2;
        s.worstBlockUs = 412.0;
        s.paramTotal = 69;
        s.paramVisible = 12;
        s.paramChanged = 1;
        s.items.add(new DevSnapshot.Item("PRE_GAIN", 0.8, 0.7));
        s.imeTop = 1600;
        s.saveBottom = 1500;
        s.selfScriptHash = 0x2F709164665F6B4EL;
        s.selfDeviceHash = 0x2F709164665F6B4EL;
        s.selfPass = true;
        s.selfMs = 1530L;
        s.exportPath = "Download/x176_m2_report.txt";
        s.exportMode = "overwrite";
        s.exportSize = 4096L;
        s.exportMtime = 1700000000000L;
        s.compileCount = 3;

        String state = StateJson.state(s);
        write(new File(out, "state.json"), state + "\n");

        Json.Obj d1 = new Json.Obj()
                .put("params.PRE_GAIN", new Json.Obj().put("from", 0.7).put("to", 0.8))
                .put("stats.outDb", new Json.Obj().put("from", -18.2).put("to", -12.1)
                        .put("nFrom", 41).put("nTo", 42));
        Json.Obj d2 = new Json.Obj();
        String r1 = StateJson.resp(42, "param.set", true, 1234567, 118, "cli",
                Arrays.asList(311L, 312L), d1, state, null, null);
        String r2 = StateJson.resp(43, "state", true, 1234600, 2, "cli",
                Arrays.asList(), d2, state, null, null);
        write(new File(out, "resp.jsonl"), r1 + "\n" + r2 + "\n");

        ProbeResult ok = new ProbeResult("ui")
                .add("row_script", true, "h=72dp measuredH=72dp bg=[0,0,656,42dp]")
                .hint(null).done();
        ProbeResult bad = new ProbeResult("script")
                .add("sections", true, "init=123 sample=456")
                .add("freshness", false, "c 比 eel 旧 3.2s（stale）")
                .hint("重新 mount 或检查 ScriptStore.rebuild 的 mtime 判定").done();
        write(new File(out, "probe_ok.json"), ok.toJson() + "\n");
        write(new File(out, "probe_bad.json"), bad.toJson() + "\n");

        System.out.println("wrote " + out.getAbsolutePath());
        System.out.println("state.ok=" + ok.ok() + " probe.bad.ok=" + bad.ok());
    }

    private static void write(File f, String s) throws Exception {
        Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
    }

    private ProtoSelfCheck() {
    }

    /** 让 List 导入不被 IDE 当成未使用（javac -Xlint 的提醒）。 */
    static List<String> touch() {
        return Arrays.asList("state", "resp", "probe");
    }
}
