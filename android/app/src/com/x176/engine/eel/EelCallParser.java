package com.x176.engine.eel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * EEL2 配置区解析器：扫描 {@code @sample} 之前的顶层调用，产出 {@link ParamSchema}。
 *
 * <p>只认白名单函数（node_begin/node_end、set_p_*、s_bus/s_bus_src/s_stage、s_add_*），
 * 避免把运行期辅助函数误当配置项。注释里的示例调用会被跳过。
 */
public final class EelCallParser {

    private static final Pattern CALL = Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\(");
    private static final Pattern PURE = Pattern.compile(
            "^\\s*([-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?)\\s*$");
    private static final Pattern NUM = Pattern.compile(
            "[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?");
    private static final Pattern ASSIGN = Pattern.compile(
            "^(\\s*)([A-Za-z_][A-Za-z0-9_]*)(\\s*=\\s*)"
                    + "([-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?)"
                    + "(\\s*;)(.*)$");

    private static final String MANAGED_BEGIN = ">>> X176-V4 MANAGED BEGIN";
    private static final String MANAGED_END = "<<< X176-V4 MANAGED END";

    private static final Map<String, String[]> SIG = new HashMap<>();

    static {
        // 节点
        SIG.put("node_begin", new String[]{"idx", "m_w", "s_w"});
        SIG.put("node_end", new String[]{"idx"});
        SIG.put("set_p_eq", new String[]{"idx", "type", "f", "g", "q"});
        SIG.put("set_p_ms", new String[]{"idx", "m_w", "s_w"});
        SIG.put("set_p_comb", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_even", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_apf", new String[]{"idx", "mix", "freq", "order", "q", "stages", "fb_ff", "polarity"});
        SIG.put("set_p_odd", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_sharp", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_hue", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_sq", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_tri", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_saw", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_fold", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_tone", new String[]{"idx", "base", "dry", "wet", "mix", "freq"});
        SIG.put("set_p_dyn", new String[]{"idx", "base", "speed", "wet", "mix"});
        SIG.put("set_p_spread", new String[]{"idx", "amt", "color"});
        SIG.put("set_p_warp", new String[]{"idx", "stretch", "wrap", "flip", "saw"});
        SIG.put("set_p_filter_mix", new String[]{"idx", "mix", "freq", "res"});
        SIG.put("set_p_filter_lp", new String[]{"idx", "freq", "slope", "res"});
        SIG.put("set_p_flex_index", new String[]{"idx", "denom", "level_scale", "ax_coef"});
        SIG.put("set_p_flex", new String[]{"idx", "base", "dry", "wet", "mix"});
        SIG.put("set_p_send", new String[]{"idx", "bus", "m_amt", "s_amt"});

        // 总线结构
        SIG.put("s_bus", new String[]{"bus", "in_gain", "ret_m", "ret_s"});
        SIG.put("s_bus_src", new String[]{"bus", "src", "replace"});
        SIG.put("s_stage", new String[]{"bus"});

        // 总线 primitive
        SIG.put("s_add_tap", new String[]{"bus", "n", "gs", "wet", "dry", "interp", "mod_id", "mod_dep"});
        SIG.put("s_add_diff", new String[]{"bus", "density", "len_ms", "seed", "front", "back", "deco", "gs", "wet", "dry", "interp", "mod_id", "mod_dep"});
        SIG.put("s_add_loop", new String[]{"bus", "d_ms", "fb", "damp_hz", "filt", "out_tap", "wet", "dry", "mod_id", "mod_dep", "detune", "xfb", "sft"});
        SIG.put("s_add_apd", new String[]{"bus", "d_ms", "g", "ns", "wet", "dry", "mod_id", "mod_dep", "detune"});
        SIG.put("s_add_mod", new String[]{"bus", "id", "wave", "rate_hz", "depth", "phase", "spread", "env_amt"});
        SIG.put("s_add_fdn", new String[]{"bus", "n", "t60", "damp_hz", "matrix", "mat_arg", "wet", "dry", "mod_id", "mod_dep"});
        SIG.put("s_add_msx", new String[]{"bus", "rot", "gm", "gs", "cms", "csm", "wet", "dry"});
        SIG.put("s_add_band", new String[]{"bus", "n", "ord", "out_sel", "wet", "dry"});
        SIG.put("s_add_deco", new String[]{"bus", "n", "base_ms", "seed", "amount", "low_hz", "wet", "dry"});
        SIG.put("s_add_itd", new String[]{"bus", "dly_l", "dly_r", "gain_l", "gain_r", "wet", "dry"});
        SIG.put("s_add_reso", new String[]{"bus", "n", "wet", "dry"});
        SIG.put("s_add_air", new String[]{"bus", "dist_m", "cutoff_hz", "stages", "gain", "wet", "dry"});
        SIG.put("s_add_dop", new String[]{"bus", "base_ms", "range_ms", "rate_hz", "wave", "fb", "wet", "dry", "spread"});
        SIG.put("s_add_table", new String[]{"bus", "n", "drive", "mode", "wet", "dry", "gain", "dc_hz"});
        SIG.put("s_add_mul", new String[]{"bus", "bias", "mod_id", "mod_amt", "env_id", "env_amt", "smooth_ms", "clamp", "wet", "dry"});
        SIG.put("s_add_env", new String[]{"bus", "id", "mode", "atk_ms", "rel_ms", "rms_ms", "gain", "invert", "clamp"});
        SIG.put("s_add_dom", new String[]{"bus", "mode"});
        SIG.put("s_add_noise", new String[]{"bus", "type", "level", "brown_hz", "wet", "dry"});
        SIG.put("s_add_bq", new String[]{"bus", "type", "freq", "Q", "gain_db", "wet", "dry"});
        SIG.put("s_add_userbq", new String[]{"bus", "b0", "b1", "b2", "a1", "a2", "wet", "dry", "stabilize"});
        SIG.put("s_add_xover", new String[]{"bus", "n", "order", "out_sel", "wet", "dry"});
        SIG.put("s_add_dyn", new String[]{"bus", "thresh", "ratio", "knee", "atk_ms", "rel_ms", "rms_ms", "makeup", "gr_id", "g_max", "wet", "dry"});
        SIG.put("s_add_trans", new String[]{"bus", "fast_ms", "slow_ms", "atk_amt", "sus_gain", "pos_only", "nd_max", "wet", "dry"});

        // 1.8.44 扩展
        SIG.put("s_add_hrtf", new String[]{"bus", "az", "el", "dist", "mix", "dry"});
        SIG.put("s_add_mbcomp", new String[]{"bus", "split1", "split2", "thr", "ratio", "knee", "atk_ms", "rel_ms", "makeup", "mix"});
        SIG.put("s_add_dyn_sc", new String[]{"bus", "sc_bus", "thresh", "ratio", "knee", "atk_ms", "rel_ms", "makeup", "mix"});
        SIG.put("s_add_modroute", new String[]{"bus", "src", "dst_kind", "dst", "depth", "smooth_ms"});
        SIG.put("s_add_loud", new String[]{"bus", "target", "window_ms", "max_gain", "mix"});
    }

    private EelCallParser() {
    }

    public static boolean isKnown(String fn) {
        return fn != null && SIG.containsKey(fn);
    }

    public static String[] signature(String fn) {
        return SIG.get(fn);
    }

    public static ParamSchema parse(File f) throws Exception {
        String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        if (!s.isEmpty() && s.charAt(0) == '\uFEFF') s = s.substring(1);
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        return parse(s, name, f.getAbsolutePath());
    }

    public static ParamSchema parse(String text, String name, String path) {
        String[] ls = text.split("\n", -1);
        int sampleAt = ls.length;
        int mb = -1, me = -1;
        for (int i = 0; i < ls.length; i++) {
            String t = bare(ls[i]).trim();
            if (t.startsWith("@sample")) {
                sampleAt = i;
                break;
            }
            if (t.contains(MANAGED_BEGIN)) mb = i;
            if (t.contains(MANAGED_END)) me = i;
        }
        // 标记可能出现在 @sample 之后（正常不会），再兜底扫一遍
        if (mb < 0 || me < 0) {
            for (int i = 0; i < ls.length; i++) {
                String t = bare(ls[i]);
                if (mb < 0 && t.contains(MANAGED_BEGIN)) mb = i;
                if (me < 0 && t.contains(MANAGED_END)) me = i;
            }
        }

        ParamSchema out = new ParamSchema(name, path, sampleAt, mb, me);
        int node = 0;
        boolean blockComment = false;
        boolean inFunc = false;
        int funcDepth = 0;

        for (int i = 0; i < sampleAt; i++) {
            String raw = bare(ls[i]);
            boolean[] blk = new boolean[]{blockComment};
            String code = stripComments(raw, blk);
            blockComment = blk[0];
            if (code == null || code.trim().isEmpty()) continue;

            // 跳过 function 定义体：里面的默认调用不是配置项
            if (inFunc) {
                funcDepth += depthDelta(code);
                if (funcDepth <= 0) {
                    inFunc = false;
                    funcDepth = 0;
                }
                continue;
            }
            String head = code.trim();
            if (head.startsWith("function")) {
                int body = bodyOpen(code);
                if (body >= 0) {
                    int d = 0;
                    for (int k = body; k < code.length(); k++) {
                        char c = code.charAt(k);
                        if (c == '(') d++;
                        else if (c == ')') {
                            d--;
                            if (d == 0) break;
                        }
                    }
                    if (d != 0) {
                        inFunc = true;
                        funcDepth = d;
                    }
                } else {
                    inFunc = true;
                    funcDepth = 0;
                }
                continue;
            }

            int base = 0;
            for (String stmt : splitStatements(code)) {
                int off = code.indexOf(stmt, base);
                if (off < 0) off = code.indexOf(stmt);
                if (off < 0) off = 0;
                base = off + stmt.length();
                String t = stmt.trim();
                if (t.isEmpty()) continue;

                Matcher m = CALL.matcher(t);
                if (!m.find()) {
                    addAssign(out, t, raw, off + stmt.indexOf(t), i);
                    continue;
                }
                String fn = m.group(1);
                if (!SIG.containsKey(fn)) continue;
                int open = t.indexOf('(');
                int close = matchParen(t, open);
                if (close < 0) {
                    out.warnings.add("行 " + (i + 1) + " 括号不匹配：" + fn);
                    continue;
                }
                String inside = t.substring(open + 1, close);
                int insideAbs = off + t.indexOf('(') + 1;
                List<int[]> spans = splitArgs(inside);
                String[] names = SIG.get(fn);

                String owner = "global";
                int id = -1;
                if (fn.equals("node_begin") || fn.startsWith("set_p_")) {
                    owner = "node";
                    id = node > 0 ? node : intOf(inside, spans, 0);
                    if (fn.equals("node_begin") && id > 0) node = id;
                } else if (fn.equals("node_end")) {
                    node = 0;
                    continue;
                } else if (fn.equals("s_bus") || fn.equals("s_bus_src") || fn.equals("s_stage")
                        || fn.startsWith("s_add_")) {
                    owner = "bus";
                    id = intOf(inside, spans, 0);
                }

                ParamSchema.Call call = new ParamSchema.Call(
                        fn, owner, id, i, off, off + t.length(), true);
                for (int k = 0; k < spans.size(); k++) {
                    int[] sp = spans.get(k);
                    String span = inside.substring(sp[0], sp[1]);
                    String expr = span.trim();
                    // 数字槽坐标必须落在去掉前导空白后的真实起点上，
                    // 否则写回时会覆盖到空白与相邻字符（" 75" → 替换 " 7"）。
                    int lead = 0;
                    while (lead < span.length() && Character.isWhitespace(span.charAt(lead))) lead++;
                    String pname = (names != null && k < names.length) ? names[k] : ("a" + k);
                    ParamSchema.Arg a = arg(k, pname, expr, i, insideAbs + sp[0] + lead);
                    if (a != null) call.args.add(a);
                }
                out.calls.add(call);
            }
        }
        return out;
    }

    // ---- 顶层赋值（PRE_* / CONST_* / 带注释调音常量） ----

    private static void addAssign(ParamSchema out, String t, String raw, int absBase, int line) {
        Matcher m = ASSIGN.matcher(t);
        if (!m.matches()) return;
        String name = m.group(2);
        if (!wanted(name) || structural(name)) return;
        double v;
        try {
            v = Double.parseDouble(m.group(4));
        } catch (NumberFormatException e) {
            return;
        }
        String cm = comment(raw);
        if (!name.startsWith("PRE_") && !name.startsWith("CONST_") && cm.isEmpty()) return;
        ParamSchema.Assign a = new ParamSchema.Assign(
                name, v, line, absBase + m.start(4), absBase + m.end(4), cm);
        rangeAssign(a);
        out.assigns.add(a);
    }

    private static boolean wanted(String n) {
        if (n.equals("spl0") || n.equals("spl1") || n.equals("srate") || n.equals("os")) return false;
        return !(n.startsWith("S_") || n.startsWith("s_") || n.startsWith("_"));
    }

    private static boolean structural(String n) {
        return n.startsWith("TYPE_") || n.startsWith("M_") || n.startsWith("S_")
                || n.startsWith("G_")
                || n.endsWith("_SLOTS") || n.endsWith("_STRIDE")
                || n.endsWith("_OFFSET") || n.endsWith("_POOL")
                || n.endsWith("_MAX") || n.endsWith("_MIN") || n.endsWith("_NMAX")
                || n.equals("MAX_NODES")
                || n.matches(".*_[A-Z]?N$");
    }

    private static String comment(String raw) {
        int k = raw.indexOf("//");
        if (k < 0) return "";
        String c = raw.substring(k + 2).trim();
        if (c.length() > 90) c = c.substring(0, 90) + "…";
        return c;
    }

    private static void rangeAssign(ParamSchema.Assign a) {
        String n = a.name;
        if (n.startsWith("PRE_")) {
            a.min = 0;
            a.max = 3;
        } else if (n.endsWith("_FREQ") || n.contains("FREQ")) {
            a.min = Math.max(10, a.value / 4);
            a.max = Math.min(20000, Math.max(a.min + 10, a.value * 4));
            a.step = 1;
            a.unit = "Hz";
        } else if (n.endsWith("_Q")) {
            a.min = 0.1;
            a.max = 10;
        } else if (n.endsWith("_GAIN") || n.endsWith("_DB")) {
            a.min = -24;
            a.max = 12;
            a.step = 0.1;
            a.unit = "dB";
        } else if (n.endsWith("_MID") || n.endsWith("_SIDE")) {
            a.min = 0;
            a.max = 2;
        } else if (n.equals("SOUND_C")) {
            a.min = 300;
            a.max = 400;
            a.step = 1;
            a.unit = "m/s";
        } else if (n.contains("SR")) {
            a.min = 8000;
            a.max = 192000;
            a.step = 100;
            a.unit = "Hz";
        } else if (n.contains("COEFF") || n.contains("FRAC")) {
            a.min = 0;
            a.max = 1;
            a.step = 0.001;
        } else if (n.contains("SCALE")) {
            a.min = 0;
            a.max = 4;
        } else if (n.contains("LIMIT") || n.contains("DISP") || n.contains("DAMPING")) {
            a.min = 0;
            a.max = 1;
        } else if (n.matches(".*(GAIN|MIX|WET|DRY|AMT|RATIO|WIDTH).*")) {
            a.min = 0;
            a.max = Math.max(1.0, Math.abs(a.value) * 2);
        } else if (a.value < 0) {
            a.min = a.value * 2;
            a.max = 0;
        } else {
            a.min = 0;
            a.max = Math.max(1.0, a.value * 2);
        }
        if (a.max <= a.min) a.max = a.min + 1;
    }

    private static ParamSchema.Arg arg(int index, String name, String expr, int line, int absStart) {
        if (expr.isEmpty()) {
            return new ParamSchema.Arg(index, name, expr, Double.NaN, "raw", line, -1, -1, false);
        }
        Matcher pm = PURE.matcher(expr);
        if (pm.matches()) {
            double v;
            try {
                v = Double.parseDouble(pm.group(1));
            } catch (NumberFormatException e) {
                return new ParamSchema.Arg(index, name, expr, Double.NaN, "raw", line, -1, -1, false);
            }
            int s = absStart + expr.indexOf(pm.group(1));
            ParamSchema.Arg a = new ParamSchema.Arg(index, name, expr, v,
                    expr.contains(".") || expr.contains("e") || expr.contains("E") ? "num" : "int",
                    line, s, s + pm.group(1).length(), true);
            range(a, name);
            return a;
        }
        // 枚举（TYPE_* / 标识符）：TYPE_* 允许改成员，其它标识符不动
        if (expr.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            if (expr.startsWith("TYPE_")) {
                return new ParamSchema.Arg(index, name, expr, Double.NaN, "enum",
                        line, absStart, absStart + expr.length(), true);
            }
            return new ParamSchema.Arg(index, name, expr, Double.NaN, "enum", line, -1, -1, false);
        }
        // 复合表达式：只暴露首个数字作为系数槽
        Matcher nm = NUM.matcher(expr);
        if (nm.find()) {
            double v;
            try {
                v = Double.parseDouble(nm.group());
            } catch (NumberFormatException e) {
                return new ParamSchema.Arg(index, name, expr, Double.NaN, "expr", line, -1, -1, false);
            }
            int s = absStart + nm.start();
            ParamSchema.Arg a = new ParamSchema.Arg(index, name, expr, v, "expr",
                    line, s, s + nm.group().length(), true);
            range(a, name);
            return a;
        }
        return new ParamSchema.Arg(index, name, expr, Double.NaN, "raw", line, -1, -1, false);
    }

    /** 按参数名推断滑条行程；只是建议范围，数字输入不受限。 */
    private static void range(ParamSchema.Arg a, String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        if (n.equals("idx") || n.equals("id") || n.equals("n") || n.equals("bus")
                || n.equals("type") || n.equals("mode") || n.equals("wave")
                || n.equals("matrix") || n.equals("ord") || n.equals("out_sel")
                || n.equals("interp") || n.equals("gr_id") || n.equals("src")
                || n.equals("replace") || n.equals("pos_only") || n.equals("polarity")
                || n.equals("invert") || n.equals("clamp") || n.equals("stabilize")
                || n.equals("dst_kind") || n.equals("dst") || n.equals("sc_bus")
                || n.equals("az") || n.equals("el") || n.equals("filt") || n.equals("out_tap")) {
            a.min = 0;
            a.max = 64;
            a.step = 1;
        } else if (n.equals("rate_hz")) {
            a.min = 0.01;
            a.max = 40;
            a.step = 0.01;
            a.unit = "Hz";
        } else if (n.contains("freq") || n.endsWith("_hz") || n.equals("fc")) {
            a.min = 10;
            a.max = 20000;
            a.step = 1;
            a.unit = "Hz";
        } else if (n.endsWith("_ms")) {
            a.min = 0;
            a.max = 5000;
            a.step = 1;
            a.unit = "ms";
        } else if (n.contains("gain") || n.endsWith("_db") || n.equals("thresh")
                || n.equals("makeup") || n.equals("level") || n.equals("g_max")
                || n.equals("target")) {
            a.min = -60;
            a.max = 24;
            a.step = 0.1;
            a.unit = "dB";
        } else if (n.equals("q")) {
            a.min = 0.1;
            a.max = 10;
            a.step = 0.01;
        } else if (n.contains("ratio")) {
            a.min = 1;
            a.max = 20;
            a.step = 0.1;
            a.unit = ":1";
        } else if (n.equals("mix") || n.equals("wet") || n.equals("dry")) {
            a.min = 0;
            a.max = 2;
            a.step = 0.01;
        } else if (n.equals("m_w") || n.equals("s_w") || n.equals("m_amt") || n.equals("s_amt")
                || n.equals("gm") || n.equals("gs") || n.equals("cms") || n.equals("csm")) {
            a.min = 0;
            a.max = 2;
            a.step = 0.01;
        } else if (n.equals("fb") || n.equals("xfb")) {
            a.min = 0;
            a.max = 0.99;
            a.step = 0.01;
        } else if (n.equals("t60")) {
            a.min = 0.1;
            a.max = 20;
            a.step = 0.1;
            a.unit = "s";
        } else if (n.equals("density") || n.equals("amount") || n.equals("front")
                || n.equals("back") || n.equals("deco") || n.equals("sft")
                || n.equals("depth") || n.equals("spread") || n.equals("env_amt")
                || n.equals("mod_dep") || n.equals("mod_amt") || n.equals("sus_gain")
                || n.equals("atk_amt") || n.equals("drive") || n.equals("detune")
                || n.equals("slope") || n.equals("res") || n.equals("s_color")
                || n.equals("stretch") || n.equals("wrap") || n.equals("flip")
                || n.equals("saw") || n.equals("level_scale") || n.equals("ax_coef")
                || n.equals("bias") || n.equals("rot") || n.equals("phase")
                || n.equals("gs") || n.equals("amount")) {
            a.min = 0;
            a.max = 2;
            a.step = 0.01;
        } else if (n.equals("dist_m")) {
            a.min = 0;
            a.max = 100;
            a.step = 0.1;
            a.unit = "m";
        } else if (n.equals("nd_max")) {
            a.min = 1;
            a.max = 8;
            a.step = 1;
        } else if (a.value < 0) {
            a.min = a.value * 2;
            a.max = 0;
        } else {
            a.min = 0;
            a.max = Math.max(1.0, Math.abs(a.value) * 2);
        }
        if (a.max <= a.min) a.max = a.min + 1;
    }

    // ---- 文本工具 ----

    /** 函数体开括号位置：跳过参数列表与 local 列表。 */
    private static int bodyOpen(String code) {
        int f = code.indexOf("function");
        if (f < 0) return -1;
        int p = code.indexOf('(', f);
        if (p < 0) return -1;
        int e = matchParen(code, p);
        if (e < 0) return -1;
        int q = e + 1;
        int loc = code.indexOf("local", q);
        if (loc >= 0 && code.substring(q, loc).trim().isEmpty()) {
            int lp = code.indexOf('(', loc);
            if (lp >= 0) {
                int le = matchParen(code, lp);
                if (le >= 0) q = le + 1;
            }
        }
        return code.indexOf('(', q);
    }

    /** 一行代码的括号净深度（跳过字符串）。 */
    private static int depthDelta(String code) {
        int d = 0;
        boolean str = false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (str) {
                if (c == '\\') i++;
                else if (c == '"') str = false;
                continue;
            }
            if (c == '"') {
                str = true;
            } else if (c == '(') {
                d++;
            } else if (c == ')') {
                d--;
            }
        }
        return d;
    }

    private static String bare(String line) {
        int n = line.length();
        return (n > 0 && line.charAt(n - 1) == '\r') ? line.substring(0, n - 1) : line;
    }

    /** 去掉行内 // 与跨行块注释；block 状态通过数组原地带回。 */
    private static String stripComments(String line, boolean[] block) {
        StringBuilder sb = new StringBuilder();
        boolean str = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            char d = i + 1 < line.length() ? line.charAt(i + 1) : 0;
            if (block[0]) {
                if (c == '*' && d == '/') {
                    block[0] = false;
                    i++;
                }
                continue;
            }
            if (str) {
                sb.append(c);
                if (c == '\\' && i + 1 < line.length()) {
                    sb.append(line.charAt(++i));
                } else if (c == '"') {
                    str = false;
                }
                continue;
            }
            if (c == '"') {
                str = true;
                sb.append(c);
                continue;
            }
            if (c == '/' && d == '*') {
                block[0] = true;
                i++;
                continue;
            }
            if (c == '/' && d == '/') break;
            sb.append(c);
        }
        return sb.toString();
    }

    /** 按分号切顶层语句（忽略括号与字符串内部）。 */
    private static List<String> splitStatements(String code) {
        List<String> out = new ArrayList<>();
        int depth = 0, from = 0;
        boolean str = false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (str) {
                if (c == '\\') i++;
                else if (c == '"') str = false;
                continue;
            }
            if (c == '"') {
                str = true;
                continue;
            }
            if (c == '(') depth++;
            else if (c == ')' && depth > 0) depth--;
            else if (c == ';' && depth == 0) {
                out.add(code.substring(from, i + 1));
                from = i + 1;
            }
        }
        if (from < code.length()) out.add(code.substring(from));
        return out;
    }

    private static int matchParen(String s, int open) {
        if (open < 0) return -1;
        int depth = 0;
        boolean str = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (str) {
                if (c == '\\') i++;
                else if (c == '"') str = false;
                continue;
            }
            if (c == '"') {
                str = true;
                continue;
            }
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    /** 参数区间（相对 inside 的字符下标），忽略空段。 */
    private static List<int[]> splitArgs(String inside) {
        List<int[]> out = new ArrayList<>();
        int depth = 0, from = 0;
        boolean str = false;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (str) {
                if (c == '\\') i++;
                else if (c == '"') str = false;
                continue;
            }
            if (c == '"') {
                str = true;
                continue;
            }
            if (c == '(') depth++;
            else if (c == ')' && depth > 0) depth--;
            else if (c == ',' && depth == 0) {
                out.add(new int[]{from, i});
                from = i + 1;
            }
        }
        out.add(new int[]{from, inside.length()});
        return out;
    }

    private static int intOf(String inside, List<int[]> spans, int idx) {
        if (idx >= spans.size()) return -1;
        int[] sp = spans.get(idx);
        String t = inside.substring(sp[0], sp[1]).trim();
        try {
            return (int) Math.round(Double.parseDouble(t));
        } catch (Exception e) {
            return -1;
        }
    }
}
