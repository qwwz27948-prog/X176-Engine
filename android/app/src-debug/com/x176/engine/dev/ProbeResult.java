package com.x176.engine.dev;

import java.util.ArrayList;
import java.util.List;

/**
 * 探针的统一返回：{@code {probe, ok, durationMs, checks[{name, ok, detail}], hint}}。
 *
 * <p>硬约束（契约 v5）：checks 不能为空；ok 必须等于所有 check 的与；
 * 每一项都要有非空 detail —— 失败时用户要能直接看出是哪一条不成立。
 */
public final class ProbeResult {

    public static final class Check {
        public final String name;
        public final boolean ok;
        public final String detail;

        public Check(String name, boolean ok, String detail) {
            this.name = name;
            this.ok = ok;
            this.detail = detail == null || detail.trim().isEmpty() ? "-" : detail;
        }
    }

    public final String probe;
    public final long startedAt = System.currentTimeMillis();
    public final List<Check> checks = new ArrayList<>();
    public String hint;
    public long durationMs;

    public ProbeResult(String probe) {
        this.probe = probe;
    }

    public ProbeResult add(String name, boolean ok, String detail) {
        checks.add(new Check(name, ok, detail));
        return this;
    }

    public ProbeResult hint(String h) {
        this.hint = h;
        return this;
    }

    public boolean ok() {
        if (checks.isEmpty()) return false;
        for (Check c : checks) if (!c.ok) return false;
        return true;
    }

    public ProbeResult done() {
        durationMs = Math.max(0, System.currentTimeMillis() - startedAt);
        return this;
    }

    public String toJson() {
        Json.Arr arr = new Json.Arr();
        for (Check c : checks) {
            arr.add(new Json.Obj().put("name", c.name).put("ok", c.ok).put("detail", c.detail));
        }
        Json.Obj o = new Json.Obj()
                .put("probe", probe)
                .put("ok", ok())
                .put("durationMs", durationMs)
                .put("checks", arr)
                .put("hint", hint);
        return o.end();
    }
}
