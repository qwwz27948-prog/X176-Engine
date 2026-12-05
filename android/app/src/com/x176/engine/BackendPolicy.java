package com.x176.engine;

/**
 * 后端选择与报告字段的纯逻辑（无 Android 类型，PC 上可直接单测）。
 *
 * <p>报告要回答四件事：实际用了什么、请求的是什么、是否发生自动回退、为什么。
 * 这里只做判定，不执行加载；调用方把真实探测结果传进来，避免「按用户选项猜后端」。
 */
public final class BackendPolicy {

    public static final String AUTO = "auto";
    public static final String TCC = "tcc";

    /** LLVM 后端库不存在 / 未编入本包。 */
    public static final String R_UNAVAILABLE = "llvm_unavailable";
    /** 库在，但 JIT 加载或编译失败。 */
    public static final String R_LOAD_FAILED = "llvm_load_failed";
    /** 大脚本先走 TCC 起播，后台烘 LLVM 缓存（计划内降级）。 */
    public static final String R_WARM_PENDING = "llvm_warm_pending";
    /** 主动选择 TCC（实验/排障），不算回退。 */
    public static final String R_USER_PREF = "user_pref";
    /** LLVM 构建抛异常。 */
    public static final String R_EXCEPTION = "llvm_exception";

    private BackendPolicy() {
    }

    /** 一次后端判定的结果。 */
    public static final class Result {
        public final boolean llvm;
        public final boolean fallback;
        public final String requested;
        public final String reason;

        Result(boolean llvm, boolean fallback, String requested, String reason) {
            this.llvm = llvm;
            this.fallback = fallback;
            this.requested = requested;
            this.reason = reason == null ? "" : reason;
        }
    }

    /**
     * @param llvmAvailable Llvm.available() 的真实返回值
     * @param pref          backendPref：auto / tcc
     * @param llvmFail      尝试后失败的原因码；成功或未尝试时传空
     */
    public static Result resolve(boolean llvmAvailable, String pref, String llvmFail) {
        if (TCC.equals(pref)) {
            // 用户主动选 TCC：requested=tcc，fallback 必须是 false
            return new Result(false, false, TCC, R_USER_PREF);
        }
        if (!llvmAvailable) {
            return new Result(false, true, AUTO, R_UNAVAILABLE);
        }
        if (llvmFail != null && !llvmFail.isEmpty()) {
            return new Result(false, true, AUTO, llvmFail);
        }
        return new Result(true, false, AUTO, "");
    }

    /** 已安装链的后端代码；没有链时是内置引擎，不是 TCC。 */
    public static String code(boolean llvm) {
        return llvm ? "llvm" : "tcc";
    }

    /**
     * 报告里的一行。scope=chain：整条链同构（见 ScriptManager.mountSet），
     * 因此这一行描述的是当前生效链，而不是某个脚本的历史值。
     */
    public static String reportLine(String backend, String requested,
                                    boolean fallback, String reason) {
        return "backend  : " + backend
                + "  requested=" + requested
                + "  fallback=" + fallback
                + "  reason=" + (reason == null || reason.isEmpty() ? "-" : reason)
                + "  scope=chain\n";
    }
}
