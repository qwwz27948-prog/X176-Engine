package com.x176.engine.dev;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次采样的完整运行态（纯数据，不依赖 Android）。
 *
 * <p>DevChannel 只负责把设备上的值填进来；序列化由 {@link StateJson} 完成，
 * 这样 state/resp 的结构可以在 PC 上用 contract_check.py 直接校验。
 */
public final class DevSnapshot {

    public static final class Item {
        public String name;
        public double value;
        public double orig;

        public Item(String name, double value, double orig) {
            this.name = name;
            this.value = value;
            this.orig = orig;
        }
    }

    public int pid;
    public long t;
    public long cseq;
    public long eseq;

    public String verName = "?";
    public int verCode;

    // 脚本
    public String scriptName = "";
    public List<String> chain = new ArrayList<>();
    public String scriptState = "ready";     // ready|compiling|running|failed|missing
    public long scriptBytes;
    public long compileMs;
    // 编译分阶段诊断（-1 = 本次没有采集到）
    public long buildJavaMs = -1;
    public int buildIrKb = -1;
    public long buildParseMs = -1;
    public long buildPassesMs = -1;
    public long buildPrintMs = -1;
    public long buildSplitMs = -1;
    public long buildChunkParseMs = -1;
    public long buildCodegenMs = -1;
    public long buildLinkMs = -1;
    public boolean buildCacheHit;
    public int buildDeadFns = -1;
    public String buildMemCheck = "full";
    public String buildText = "";
    public int initLine;
    public int sampleLine;
    public String lastError;                 // null = 没有错误

    // 后端（实际执行路径，供报告/CLI 对照，不按偏好猜）
    public String backend = "builtin";       // llvm|tcc|builtin
    public String backendRequested = "auto";
    public boolean backendFallback;
    public String backendReason = "";

    // 引擎
    public boolean engineActive;
    public String engineMode = "full";       // full|bypass|tone
    public int sampleRate = 48000;
    public int blockSize = 256;
    public double latencyMs;
    public int fault;
    public int xrun;

    // 电平 / 性能
    public double inDb = -120;
    public double outDb = -120;
    public double rmsInDb = -120;
    public double rmsOutDb = -120;
    public double grDb;
    public long statsT;
    public long statsN;
    public int windowMs = 250;
    public Double toneHz;                    // null = 非 TONE 模式 / 未测
    public double usPerSample;
    public double budgetPct;
    public double worstBlockUs;

    // 参数
    public int paramTotal;
    public int paramVisible;
    public int paramChanged;
    public List<Item> items = new ArrayList<>();

    // 布局
    public int imeTop;
    public int saveBottom;

    // 额外诊断（不在契约必填项里，CLI 可以按需读）
    public Long selfScriptHash;
    public Long selfDeviceHash;
    public Boolean selfPass;
    public Long selfMs;

    public String exportPath;
    public String exportMode;
    public Long exportSize;
    public Long exportMtime;

    public long compileCount;
}
