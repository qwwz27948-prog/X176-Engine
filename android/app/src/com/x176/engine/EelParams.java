package com.x176.engine;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * EEL2 脚本里的「可调参数」与「调音行为」的只读解析 + 定点回写。
 *
 * <p>两条纪律（用户明示）：
 *   · 不合并参数、不改参数语义 —— 看到几个就呈现几个，名字原样保留
 *   · 只改数字本身，行其余字节（缩进 / 注释 / 分号 / 行尾）一个字都不动
 *
 * <p>识别面（按输出顺序）：
 *   1. {@code PRE_*} 旋钮
 *   2. {@code node_begin / set_p_eq} 里的节点参数（频率 / 增益 / Q / mid 权重 / side 权重）
 *   3. {@code CONST_*} 全局常量
 *   4. @init 段内其余「带行内注释」的调音常量（架构常量除外）
 *
 * <p>只在前两个 {@code @sample} 之前的顶层赋值里找；@sample 里的赋值属于运行期逻辑，
 * 改了会破坏状态机。脚本行尾既可能是 LF 也可能是 CRLF —— 匹配前统一去掉行尾 {@code \r}，
 * 回写时按原文件行尾还原。
 *
 * <p>范围（滑条用）只是「建议行程」，数字输入框不受它限制 —— 用户要能把参数推到
 * 上限之外（调音上限由脚本自己决定，不由界面决定）。
 */
final class EelParams {

    /** 一个可调参数。line 是全文行号（0 基）；numStart/numEnd 是行内数字的绝对下标。 */
    static final class P {
        final String name;
        final int line;
        final int numStart;
        final int numEnd;
        final double value;
        final String comment;
        double min, max, step = 0.01;
        String unit = "";

        P(String name, int line, int numStart, int numEnd, double value, String comment) {
            this.name = name;
            this.line = line;
            this.numStart = numStart;
            this.numEnd = numEnd;
            this.value = value;
            this.comment = comment;
        }
    }

    /**
     * 表达式里的一个数字槽：把首个数字字面量换成参数名，曲线求值时就能跟着滑条走。
     * start/end 为该数字在原始行里的绝对区间；无数字（或与真实参数重名）时 start = -1。
     */
    static final class Slot {
        final String name;
        final String expr;
        final double value;
        final int line, start, end;

        Slot(String name, String expr, double value, int line, int start, int end) {
            this.name = name;
            this.expr = expr;
            this.value = value;
            this.line = line;
            this.start = start;
            this.end = end;
        }

        boolean editable() {
            return start >= 0 && end > start && !Double.isNaN(value);
        }
    }

    /** 一个 EQ 节点（用于「调音行为」可视化）。表达式里的数字已 token 化成 Slot.name。 */
    static final class Band {
        final int id;
        final String type;
        final String freqExpr;
        final String gainExpr;
        final String qExpr;
        final String midExpr;
        final String sideExpr;

        Band(int id, String type, Slot freq, Slot gain, Slot q, Slot mid, Slot side) {
            this.id = id;
            this.type = type;
            this.freqExpr = freq.expr;
            this.gainExpr = gain.expr;
            this.qExpr = q.expr;
            this.midExpr = mid.expr;
            this.sideExpr = side.expr;
        }
    }

    private static final Pattern ASSIGN = Pattern.compile(
            "^(\\s*)([A-Za-z_][A-Za-z0-9_]*)(\\s*=\\s*)"
                    + "([-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?)"
                    + "(\\s*;)(.*)$");
    private static final Pattern EQ = Pattern.compile(
            "set_p_eq\\s*\\(\\s*(\\d+)\\s*,\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*,"
                    + "\\s*([^,]+?)\\s*,\\s*([^,]+?)\\s*,\\s*([^)]+?)\\s*\\)");
    private static final Pattern NODE = Pattern.compile(
            "node_begin\\s*\\(\\s*(\\d+)\\s*,\\s*([^,]+?)\\s*,\\s*([^)]+?)\\s*\\)");
    /** 表达式里的第一个数字（含符号/小数/科学计数）。 */
    private static final Pattern NUM = Pattern.compile(
            "[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?");

    private EelParams() {
    }

    // ==================================================================
    //  解析
    // ==================================================================

    static String[] lines(File eel) throws Exception {
        String s = new String(Files.readAllBytes(eel.toPath()), StandardCharsets.UTF_8);
        if (!s.isEmpty() && s.charAt(0) == '\uFEFF') s = s.substring(1);
        return s.split("\n", -1);
    }

    /** 去掉行尾 \r，只用于匹配；数字下标不变（\r 在行末）。 */
    private static String bare(String line) {
        int n = line.length();
        return (n > 0 && line.charAt(n - 1) == '\r') ? line.substring(0, n - 1) : line;
    }

    /** 扫描可调参数；按「旋钮 → 节点 → 全局常量 → 调音常量」顺序返回。 */
    static List<P> scan(File eel) throws Exception {
        String[] ls = lines(eel);
        int sampleAt = sampleAt(ls);
        Map<String, P> pre = new LinkedHashMap<>();
        Map<String, P> cons = new LinkedHashMap<>();
        Map<String, P> adv = new LinkedHashMap<>();
        Set<String> taken = realNames(ls, sampleAt);

        for (int i = 0; i < sampleAt; i++) {
            String line = bare(ls[i]);
            if (line.trim().startsWith("//")) continue;
            Matcher m = ASSIGN.matcher(line);
            if (!m.matches()) continue;
            String name = m.group(2);
            if (!wanted(name)) continue;
            double v;
            try {
                v = Double.parseDouble(m.group(4));
            } catch (NumberFormatException e) {
                continue;
            }
            int start = line.indexOf(m.group(4), m.start(4));
            int end = start + m.group(4).length();
            P p = new P(name, i, start, end, v, comment(m.group(6)));
            if (name.startsWith("PRE_")) {
                pre.put(name, p);
            } else if (name.startsWith("CONST_")) {
                cons.put(name, p);
            } else if (!p.comment.isEmpty() && !structural(name)) {
                // 带注释的调音常量：不再有 24 个上限，避免静默丢参数
                adv.put(name, p);
            }
        }

        NodeParse np = parseNodes(ls, taken);
        List<P> out = new ArrayList<>(pre.size() + np.params.size() + cons.size() + adv.size());
        out.addAll(pre.values());
        out.addAll(np.params);
        out.addAll(cons.values());
        out.addAll(adv.values());
        for (P p : out) range(p);
        return out;
    }

    private static int sampleAt(String[] ls) {
        for (int i = 0; i < ls.length; i++) {
            if (ls[i].trim().startsWith("@sample")) return i;
        }
        return ls.length;
    }

    /** @init 段里所有顶层赋值的名字（含不收录的），用于合成参数名查重。 */
    private static Set<String> realNames(String[] ls, int sampleAt) {
        Set<String> out = new HashSet<>();
        for (int i = 0; i < sampleAt; i++) {
            String line = bare(ls[i]);
            if (line.trim().startsWith("//")) continue;
            Matcher m = ASSIGN.matcher(line);
            if (m.matches()) out.add(m.group(2));
        }
        return out;
    }

    private static boolean wanted(String n) {
        if (n.equals("spl0") || n.equals("spl1") || n.equals("srate") || n.equals("os"))
            return false;
        // 内部状态量：S_*/s_* 是引擎子表基址，不是旋钮
        return !(n.startsWith("S_") || n.startsWith("s_") || n.startsWith("_"));
    }

    /**
     * 架构常量：改了会破坏枚举语义 / 内存布局 / 容量规划，不作为旋钮。
     * 保留的则是脚本里标注「改动即变声」的调音量（SAFE_*、*_SCALE、*_SR、*_COEFF …）。
     */
    private static boolean structural(String n) {
        return n.startsWith("TYPE_") || n.startsWith("M_") || n.startsWith("S_")
                || n.startsWith("G_")
                || n.endsWith("_SLOTS") || n.endsWith("_STRIDE")
                || n.endsWith("_OFFSET") || n.endsWith("_POOL")
                || n.endsWith("_MAX") || n.endsWith("_MIN") || n.endsWith("_NMAX")
                || n.equals("MAX_NODES")
                || n.matches(".*_[A-Z]?N$");
    }

    private static String comment(String rest) {
        int k = rest.indexOf("//");
        // 没有 // 就不是注释 —— 分号后面的内容多半是同一行的后续语句，不能当标签
        if (k < 0) return "";
        String c = rest.substring(k + 2).trim();
        if (c.length() > 90) c = c.substring(0, 90) + "…";
        return c;
    }

    /** 滑条的建议行程。数字输入框不设上限，所以这里保守一点。 */
    private static void range(P p) {
        String n = p.name;
        if (n.startsWith("PRE_")) {
            // 脚本注释明确说「可超过 1，如 1.3 = 加重 30%」
            p.min = 0;
            p.max = 3;
        } else if (n.endsWith("_FREQ") || n.contains("FREQ")) {
            p.min = Math.max(10, p.value / 4);
            p.max = Math.min(20000, Math.max(p.min + 10, p.value * 4));
            p.step = 1;
            p.unit = "Hz";
        } else if (n.endsWith("_Q")) {
            p.min = 0.1;
            p.max = 10;
        } else if (n.endsWith("_GAIN") || n.endsWith("_DB")) {
            p.min = -24;
            p.max = 12;
            p.step = 0.1;
            p.unit = "dB";
        } else if (n.endsWith("_MID") || n.endsWith("_SIDE")) {
            p.min = 0;
            p.max = 2;
        } else if (n.equals("SOUND_C")) {
            p.min = 300;
            p.max = 400;
            p.step = 1;
            p.unit = "m/s";
        } else if (n.contains("SR")) {
            p.min = 8000;
            p.max = 192000;
            p.step = 100;
            p.unit = "Hz";
        } else if (n.contains("COEFF") || n.contains("FRAC")) {
            p.min = 0;
            p.max = 1;
            p.step = 0.001;
        } else if (n.contains("SCALE")) {
            p.min = 0;
            p.max = 4;
        } else if (n.contains("LIMIT") || n.contains("DISP") || n.contains("DAMPING")) {
            p.min = 0;
            p.max = 1;
        } else if (n.matches(".*(GAIN|MIX|WET|DRY|AMT|RATIO|WIDTH).*")) {
            p.min = 0;
            p.max = Math.max(1.0, Math.abs(p.value) * 2);
        } else if (p.value < 0) {
            p.min = p.value * 2;
            p.max = 0;
        } else {
            p.min = 0;
            p.max = Math.max(1.0, p.value * 2);
        }
        if (p.max <= p.min) p.max = p.min + 1;
    }

    // ==================================================================
    //  调音行为（EQ 节点）
    // ==================================================================

    private static final class EqRec {
        final int id;
        final String type;
        final Slot freq, gain, q;
        final String label;

        EqRec(int id, String type, Slot freq, Slot gain, Slot q, String label) {
            this.id = id;
            this.type = type;
            this.freq = freq;
            this.gain = gain;
            this.q = q;
            this.label = label;
        }
    }

    private static final class NodeParse {
        final List<Band> bands = new ArrayList<>();
        final List<P> params = new ArrayList<>();
    }

    /** 解析启用的 EQ 节点与节点权重；注释掉的示例行不算。 */
    static List<Band> bands(File eel) throws Exception {
        String[] ls = lines(eel);
        return parseNodes(ls, realNames(ls, sampleAt(ls))).bands;
    }

    private static NodeParse parseNodes(String[] ls, Set<String> taken) {
        Map<Integer, Slot[]> weights = new LinkedHashMap<>();
        List<EqRec> recs = new ArrayList<>();
        String label = "";

        for (int i = 0; i < ls.length; i++) {
            String raw = bare(ls[i]);
            String t = raw.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("//")) {
                if (t.contains("Node")) label = cleanLabel(t);
                continue;
            }
            int off = raw.indexOf(t);
            Matcher nm = NODE.matcher(t);
            if (nm.find()) {
                try {
                    int id = Integer.parseInt(nm.group(1));
                    Slot mid = bind(nm.group(2), "N" + id + "_MID", i, off + nm.start(2), taken);
                    Slot side = bind(nm.group(3), "N" + id + "_SIDE", i, off + nm.start(3), taken);
                    weights.put(id, new Slot[]{mid, side});
                } catch (NumberFormatException ignored) {
                }
                continue;
            }
            Matcher m = EQ.matcher(t);
            if (m.find()) {
                try {
                    int id = Integer.parseInt(m.group(1));
                    Slot f = bind(m.group(3), "N" + id + "_FREQ", i, off + m.start(3), taken);
                    Slot g = bind(m.group(4), "N" + id + "_GAIN", i, off + m.start(4), taken);
                    Slot q = bind(m.group(5), "N" + id + "_Q", i, off + m.start(5), taken);
                    recs.add(new EqRec(id, m.group(2), f, g, q, label));
                } catch (NumberFormatException ignored) {
                }
            }
        }

        NodeParse out = new NodeParse();
        for (EqRec r : recs) {
            Slot[] w = weights.get(r.id);
            Slot mid = w != null ? w[0] : new Slot("N" + r.id + "_MID", "1.0", 1.0, -1, -1, -1);
            Slot side = w != null ? w[1] : new Slot("N" + r.id + "_SIDE", "0.0", 0.0, -1, -1, -1);
            Band b = new Band(r.id, r.type, r.freq, r.gain, r.q, mid, side);
            out.bands.add(b);
            addNodeParam(out.params, mid, "mid权重", r.label);
            addNodeParam(out.params, side, "side权重", r.label);
            addNodeParam(out.params, r.freq, "频率(Hz)", r.label);
            addNodeParam(out.params, r.gain, "增益(dB)", r.label);
            addNodeParam(out.params, r.q, "Q", r.label);
        }
        return out;
    }

    private static void addNodeParam(List<P> out, Slot s, String role, String label) {
        if (s == null || !s.editable()) return;
        out.add(new P(s.name, s.line, s.start, s.end, s.value, roleComment(role, label)));
    }

    /**
     * 把表达式里第一个数字绑成参数名。纯数字整体替换，表达式（如 1.8 * PRE_BASS）
     * 只换系数、保留乘数；与真实参数重名时不绑定。
     */
    private static Slot bind(String expr, String name, int line, int absStart, Set<String> taken) {
        String ex = expr == null ? "" : expr;
        if (ex.trim().isEmpty() || taken.contains(name)) {
            return new Slot(name, ex.trim(), Double.NaN, line, -1, -1);
        }
        Matcher m = NUM.matcher(ex);
        if (!m.find()) return new Slot(name, ex.trim(), Double.NaN, line, -1, -1);
        double v;
        try {
            v = Double.parseDouble(m.group());
        } catch (NumberFormatException e) {
            return new Slot(name, ex.trim(), Double.NaN, line, -1, -1);
        }
        String tok = ex.substring(0, m.start()) + name + ex.substring(m.end());
        taken.add(name);
        return new Slot(name, tok.trim(), v, line, absStart + m.start(), absStart + m.end());
    }

    private static String cleanLabel(String t) {
        String s = t.startsWith("//") ? t.substring(2) : t;
        s = s.trim();
        while (s.startsWith("-") || s.startsWith("/") || s.startsWith("=")) {
            s = s.substring(1).trim();
        }
        while (s.endsWith("-") || s.endsWith("/") || s.endsWith("=")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    private static String roleComment(String role, String label) {
        String c = (label == null || label.isEmpty()) ? role : role + " · " + label;
        if (c.length() > 90) c = c.substring(0, 90) + "…";
        return c;
    }

    /** 复合频响（dB），mid 与 side 各一条；f 单位 Hz。 */
    static double[] response(List<Band> bands, Map<String, Double> vals, double f, boolean side) {
        double sum = 0;
        for (Band b : bands) {
            double w = Eval.run(side ? b.sideExpr : b.midExpr, vals);
            if (Double.isNaN(w) || w == 0) continue;
            double f0 = Eval.run(b.freqExpr, vals);
            double g = Eval.run(b.gainExpr, vals);
            double q = Eval.run(b.qExpr, vals);
            if (Double.isNaN(f0) || f0 <= 0 || Double.isNaN(g)) continue;
            if (q <= 0 || Double.isNaN(q)) q = 0.7;
            sum += shape(b.type, f, f0, g, q) * w;
        }
        return new double[]{sum};
    }

    /** 单个节点的近似幅频（dB）。只求「看得出形状」，不追求逐 dB 对齐。 */
    private static double shape(String type, double f, double f0, double g, double q) {
        double r = f / f0;
        if (type.contains("LP")) {
            // 低架：低频拿到 g，高频回落，f0 处半分
            return g / (1 + Math.pow(r, 3 / Math.max(.3, q)));
        }
        if (type.contains("HP")) {
            return g / (1 + Math.pow(1 / r, 3 / Math.max(.3, q)));
        }
        if (type.contains("HI") || type.contains("HIGH")) {
            return g / (1 + Math.pow(1 / r, 3 / Math.max(.3, q)));
        }
        // 钟形：r=1 时正好等于 g
        double t = q * (r - 1 / r);
        return g / (1 + t * t);
    }

    // ==================================================================
    //  回写
    // ==================================================================

    /** 把新值按行号写回脚本（只替换数字区间），返回写入的字节数变化描述。 */
    static String apply(File eel, List<P> params, Map<String, Double> values) throws Exception {
        String raw = new String(Files.readAllBytes(eel.toPath()), StandardCharsets.UTF_8);
        boolean bom = !raw.isEmpty() && raw.charAt(0) == '\uFEFF';
        if (bom) raw = raw.substring(1);
        boolean crlf = raw.contains("\r\n");
        String[] ls = raw.split("\n", -1);
        for (int i = 0; i < ls.length; i++) ls[i] = bare(ls[i]);

        // 同一行可能有多个数字（set_p_eq 一行 3 个 / node_begin 一行 2 个）：
        // 按 numStart 从右往左改，左侧下标才不会漂移。
        Map<Integer, List<P>> byLine = new TreeMap<>();
        for (P p : params) {
            Double v = values.get(p.name);
            if (v == null || p.line < 0 || p.line >= ls.length) continue;
            if (Math.abs(v - p.value) < 1e-12) continue;
            String line = ls[p.line];
            if (p.numStart < 0 || p.numEnd > line.length() || p.numStart >= p.numEnd) continue;
            byLine.computeIfAbsent(p.line, k -> new ArrayList<>()).add(p);
        }

        int changed = 0;
        for (Map.Entry<Integer, List<P>> e : byLine.entrySet()) {
            List<P> ps = e.getValue();
            ps.sort((a, b) -> Integer.compare(b.numStart, a.numStart));
            String line = ls[e.getKey()];
            for (P p : ps) {
                Double v = values.get(p.name);
                if (v == null) continue;
                line = line.substring(0, p.numStart) + fmt(v) + line.substring(p.numEnd);
                changed++;
            }
            ls[e.getKey()] = line;
        }
        if (changed == 0) return "无改动";

        String eol = crlf ? "\r\n" : "\n";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ls.length; i++) {
            if (i > 0) sb.append(eol);
            sb.append(ls[i]);
        }
        String text = (bom ? "\uFEFF" : "") + sb;
        Files.write(eel.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return "已写回 " + changed + " 个参数";
    }

    /** 数字格式：整数保持 ".0" 风格（和 X176 原文件一致），小数最多 4 位。 */
    static String fmt(double v) {
        if (Math.abs(v) < 1e-9) return "0.0";
        // 4 位定点会把 1e-7 写成 "0.0"（真丢了值）。太小的数退回科学计数，能原样读回。
        if (Math.abs(v) < 1e-4) return Double.toString(v);
        if (Math.abs(v - Math.rint(v)) < 1e-9 && Math.abs(v) < 1e9) {
            return String.format(Locale.US, "%.1f", v);
        }
        String s = String.format(Locale.US, "%.4f", v);
        int e = s.length();
        while (e > 0 && s.charAt(e - 1) == '0') e--;
        s = s.substring(0, e);
        if (s.endsWith(".")) s = s + "0";
        return s;
    }

    // ==================================================================
    //  极简表达式求值（够用：数字 / 标识符 / + - * /（ ））
    // ==================================================================

    static final class Eval {
        private final String s;
        private final Map<String, Double> vars;
        private int i;

        private Eval(String s, Map<String, Double> vars) {
            this.s = s;
            this.vars = vars;
        }

        static double run(String expr, Map<String, Double> vars) {
            if (expr == null) return Double.NaN;
            try {
                Eval e = new Eval(expr, vars);
                double v = e.expr();
                return e.i >= e.s.length() ? v : Double.NaN;
            } catch (Throwable t) {
                return Double.NaN;
            }
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private double expr() {
            double v = term();
            while (true) {
                ws();
                if (i >= s.length()) return v;
                char c = s.charAt(i);
                if (c == '+') {
                    i++;
                    v += term();
                } else if (c == '-') {
                    i++;
                    v -= term();
                } else {
                    return v;
                }
            }
        }

        private double term() {
            double v = unary();
            while (true) {
                ws();
                if (i >= s.length()) return v;
                char c = s.charAt(i);
                if (c == '*') {
                    i++;
                    v *= unary();
                } else if (c == '/') {
                    i++;
                    double d = unary();
                    v = d == 0 ? Double.NaN : v / d;
                } else {
                    return v;
                }
            }
        }

        private double unary() {
            ws();
            if (i < s.length() && s.charAt(i) == '-') {
                i++;
                return -unary();
            }
            if (i < s.length() && s.charAt(i) == '+') {
                i++;
                return unary();
            }
            return primary();
        }

        private double primary() {
            ws();
            if (i >= s.length()) return Double.NaN;
            char c = s.charAt(i);
            if (c == '(') {
                i++;
                double v = expr();
                ws();
                if (i < s.length() && s.charAt(i) == ')') i++;
                return v;
            }
            int st = i;
            while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i))
                    || s.charAt(i) == '.' || s.charAt(i) == '_')) i++;
            if (st == i) {
                i++;
                return Double.NaN;
            }
            String tok = s.substring(st, i);
            Double known = vars.get(tok);
            if (known != null) return known;
            try {
                return Double.parseDouble(tok);
            } catch (NumberFormatException e) {
                return Double.NaN;
            }
        }
    }
}
