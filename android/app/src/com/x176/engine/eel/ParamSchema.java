package com.x176.engine.eel;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * EEL2 脚本的结构化参数模型：一次解析的结果，供 V4 调参台直接消费。
 *
 * <p>与 {@code EelParams} 的区别：EelParams 只认四类赋值；这里认全部顶层调用
 * （node_begin / set_p_* / s_bus / s_stage / s_add_*），并保留每个参数在原文中的
 * 绝对位置，数值写回时可以直接定点替换。
 */
public final class ParamSchema {

    public static final int VERSION = 1;

    /** 一个调用参数。value 为 NaN 表示非纯数字（枚举 / 复合表达式）。 */
    public static final class Arg {
        public final int index;
        public final String name;
        public final String expr;
        public final double value;
        /** num | int | enum | expr | raw */
        public final String kind;
        public final int line;
        public final int start;
        public final int end;
        public final boolean editable;
        public double min, max, step = 0.01;
        public String unit = "";

        Arg(int index, String name, String expr, double value, String kind,
            int line, int start, int end, boolean editable) {
            this.index = index;
            this.name = name;
            this.expr = expr;
            this.value = value;
            this.kind = kind;
            this.line = line;
            this.start = start;
            this.end = end;
            this.editable = editable;
        }

        JSONObject json() throws Exception {
            JSONObject o = new JSONObject();
            o.put("i", index);
            o.put("name", name);
            o.put("expr", expr);
            if (Double.isNaN(value)) o.put("v", JSONObject.NULL);
            else o.put("v", value);
            o.put("kind", kind);
            o.put("line", line);
            o.put("start", start);
            o.put("end", end);
            o.put("edit", editable);
            if (editable) {
                o.put("min", min);
                o.put("max", max);
                o.put("step", step);
                o.put("unit", unit);
            }
            return o;
        }
    }

    /** 一个顶层赋值参数（PRE_* / CONST_* / 带注释的调音常量）。 */
    public static final class Assign {
        public final String name;
        public final double value;
        public final int line;
        public final int start;
        public final int end;
        public final String comment;
        public double min, max, step = 0.01;
        public String unit = "";

        Assign(String name, double value, int line, int start, int end, String comment) {
            this.name = name;
            this.value = value;
            this.line = line;
            this.start = start;
            this.end = end;
            this.comment = comment;
        }

        JSONObject json() throws Exception {
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("v", value);
            o.put("line", line);
            o.put("start", start);
            o.put("end", end);
            o.put("comment", comment);
            o.put("min", min);
            o.put("max", max);
            o.put("step", step);
            o.put("unit", unit);
            return o;
        }
    }

    /** 一条顶层调用。 */
    public static final class Call {
        public final String fn;
        /** node | bus | global */
        public final String owner;
        public final int id;
        public final int line;
        public final int start;
        public final int end;
        public final boolean known;
        public final List<Arg> args = new ArrayList<>();

        Call(String fn, String owner, int id, int line, int start, int end, boolean known) {
            this.fn = fn;
            this.owner = owner;
            this.id = id;
            this.line = line;
            this.start = start;
            this.end = end;
            this.known = known;
        }

        JSONObject json() throws Exception {
            JSONObject o = new JSONObject();
            o.put("fn", fn);
            o.put("owner", owner);
            o.put("id", id);
            o.put("line", line);
            o.put("start", start);
            o.put("end", end);
            o.put("known", known);
            JSONArray a = new JSONArray();
            for (Arg g : args) a.put(g.json());
            o.put("args", a);
            return o;
        }
    }

    public final String name;
    public final String path;
    public final int sampleLine;
    public final int managedBegin;
    public final int managedEnd;
    public final List<Call> calls = new ArrayList<>();
    public final List<Assign> assigns = new ArrayList<>();
    public final List<String> warnings = new ArrayList<>();

    ParamSchema(String name, String path, int sampleLine, int managedBegin, int managedEnd) {
        this.name = name;
        this.path = path;
        this.sampleLine = sampleLine;
        this.managedBegin = managedBegin;
        this.managedEnd = managedEnd;
    }

    public int editableCount() {
        int n = assigns.size();
        for (Call c : calls) {
            for (Arg a : c.args) if (a.editable) n++;
        }
        return n;
    }

    public String toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("schema", VERSION);
            o.put("name", name);
            o.put("path", path);
            o.put("sampleLine", sampleLine);
            o.put("managedBegin", managedBegin);
            o.put("managedEnd", managedEnd);

            JSONArray cs = new JSONArray();
            JSONArray nodes = new JSONArray();
            JSONArray buses = new JSONArray();
            boolean[] nodeSeen = new boolean[11];
            boolean[] busSeen = new boolean[8];
            for (Call c : calls) {
                cs.put(c.json());
                if ("node".equals(c.owner) && c.id >= 1 && c.id <= 10) nodeSeen[c.id] = true;
                if ("bus".equals(c.owner) && c.id >= 0 && c.id < 8) busSeen[c.id] = true;
            }
            for (int i = 1; i <= 10; i++) if (nodeSeen[i]) nodes.put(i);
            for (int i = 0; i < 8; i++) if (busSeen[i]) buses.put(i);
            o.put("calls", cs);
            o.put("nodes", nodes);
            o.put("buses", buses);

            JSONArray as = new JSONArray();
            for (Assign a : assigns) as.put(a.json());
            o.put("assigns", as);

            JSONObject st = new JSONObject();
            st.put("calls", calls.size());
            st.put("assigns", assigns.size());
            st.put("editable", editableCount());
            st.put("warnings", warnings.size());
            o.put("stats", st);

            JSONArray ws = new JSONArray();
            for (String w : warnings) ws.put(w);
            o.put("warnings", ws);
            return o.toString();
        } catch (Throwable t) {
            return "{\"schema\":" + VERSION + ",\"error\":\"" + esc(String.valueOf(t)) + "\"}";
        }
    }

    /** 兼容旧 scriptInfo 的扁平参数列表（只含可编辑数值槽）。 */
    public JSONArray flatParams() {
        JSONArray arr = new JSONArray();
        try {
            for (Assign a : assigns) {
                JSONObject j = new JSONObject();
                j.put("n", a.name);
                j.put("v", a.value);
                j.put("min", a.min);
                j.put("max", a.max);
                j.put("step", a.step);
                j.put("unit", a.unit);
                j.put("line", a.line);
                arr.put(j);
            }
            for (Call c : calls) {
                for (Arg a : c.args) {
                    if (!a.editable) continue;
                    JSONObject j = new JSONObject();
                    String n = c.fn + "." + a.index + "." + a.name;
                    if ("node".equals(c.owner)) n = "N" + c.id + "_" + a.name;
                    else if ("bus".equals(c.owner)) n = "B" + c.id + "_" + a.name;
                    j.put("n", n);
                    j.put("v", a.value);
                    j.put("min", a.min);
                    j.put("max", a.max);
                    j.put("step", a.step);
                    j.put("unit", a.unit);
                    j.put("line", a.line);
                    arr.put(j);
                }
            }
        } catch (Throwable ignored) {
        }
        return arr;
    }

    /** 与 EelParams.fmt 保持一致的数值格式：整数带 .0，小数最多 4 位。 */
    public static String num(double v) {
        if (Math.abs(v) < 1e-9) return "0.0";
        if (Math.abs(v) < 1e-4) return Double.toString(v);
        if (Math.abs(v - Math.rint(v)) < 1e-9 && Math.abs(v) < 1e9) {
            return String.format(java.util.Locale.US, "%.1f", v);
        }
        String s = String.format(java.util.Locale.US, "%.4f", v);
        int e = s.length();
        while (e > 0 && s.charAt(e - 1) == '0') e--;
        s = s.substring(0, e);
        if (s.endsWith(".")) s = s + "0";
        return s;
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
