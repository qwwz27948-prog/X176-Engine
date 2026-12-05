package com.x176.engine.eel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * EEL2 -> C++ 转译器（运行期使用，随 APK 打包）。
 *
 * <p>这是 {@code m1/eel2cpp.py} 的 Java 移植：词法、Pratt 语法分析、代码发射三部分
 * 与 Python 版一一对应，因此两边生成的 C++ 在语义上完全等价（已用六组基准向量逐位对拍）。
 *
 * <p>为什么移植而不是"在设备上跑 Python"：Android 没有 Python 运行时；而转译器本身
 * 必须留在设备上（用户导入脚本是运行期行为）。移植用 Java 是因为它已在 App 内，
 * 且能在 PC 上用 JBR 直接验证整条链。
 *
 * <p>语义对齐点（与 x176_eel_tools 的 _PRELUDE 逐条对应）：
 * <ul>
 *   <li>除零：a/b → b!=0 时 a/b；a&gt;0 → +inf；a&lt;0 → -inf；否则 nan</li>
 *   <li>取模：|fmod(a,b)|；b==0 → 0</li>
 *   <li>pow：0^负数 → nan（C 的 pow 会给 inf）</li>
 *   <li>真值：abs(x) &gt; 1e-5；{@code !} 是 abs(x) &lt;= 1e-5</li>
 *   <li>local() 跨调用持久 → 函数专属静态槽 g_&lt;fn&gt;__&lt;name&gt;（真机 P01）</li>
 *   <li>数字词法不吞符号：1e-9 切成 num("1e") - num(9)（真机 P11）</li>
 * </ul>
 */
public final class Eel2Cpp {

    // ==================================================================
    //  记号
    // ==================================================================

    static final class Tok {
        final String kind;   // num / id / op / eof
        final String text;
        final int line;

        Tok(String kind, String text, int line) {
            this.kind = kind;
            this.text = text;
            this.line = line;
        }

        @Override public String toString() {
            return kind + ":" + text;
        }
    }

    /** 语法树节点。用通用字段承载，保持与 Python 版 tuple 结构一一对应。 */
    static final class Node {
        final String k;
        final Object a, b, c, d;

        Node(String k) { this(k, null, null, null, null); }

        Node(String k, Object a) { this(k, a, null, null, null); }

        Node(String k, Object a, Object b) { this(k, a, b, null, null); }

        Node(String k, Object a, Object b, Object c) { this(k, a, b, c, null); }

        Node(String k, Object a, Object b, Object c, Object d) {
            this.k = k; this.a = a; this.b = b; this.c = c; this.d = d;
        }

        @Override public String toString() { return k; }
    }

    public static final class EelSyntaxException extends RuntimeException {
        public EelSyntaxException(String msg) { super(msg); }
    }

    // ==================================================================
    //  词法
    // ==================================================================

    private static final Set<Character> BAD_CHARS = new HashSet<>(Arrays.asList(
            '$', '"', '\'', '{', '}', '~', '.', '@', '#', '\\'));

    private static String blankComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') { out.append(' '); i++; }
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                int j = src.indexOf("*/", i + 2);
                int end = (j < 0) ? n : j + 2;
                for (int p = i; p < end; p++) {
                    out.append(src.charAt(p) == '\n' ? '\n' : ' ');
                }
                i = end;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static boolean isIdStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isIdPart(char c) {
        return isIdStart(c) || (c >= '0' && c <= '9');
    }

    private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    private static final String[] OPS2 = {"==", "!=", "<=", ">=", "&&", "||", "+=", "-=", "*=", "/=", "%="};

    static List<Tok> tokenize(String src, int line0) {
        String s = blankComments(src);
        List<Tok> out = new ArrayList<>();
        int i = 0, n = s.length(), line = line0;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\n') { line++; i++; continue; }
            if (c == ' ' || c == '\t' || c == '\r') { i++; continue; }

            // 数字：(\d+\.\d*|\.\d+|\d+)([eE]\d*)?
            if (isDigit(c) || (c == '.' && i + 1 < n && isDigit(s.charAt(i + 1)))) {
                int st = i;
                boolean dot = false;
                while (i < n && isDigit(s.charAt(i))) i++;
                if (i < n && s.charAt(i) == '.') {
                    dot = true;
                    i++;
                    while (i < n && isDigit(s.charAt(i))) i++;
                }
                if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                    i++;
                    while (i < n && isDigit(s.charAt(i))) i++;
                }
                out.add(new Tok("num", s.substring(st, i), line));
                continue;
            }
            if (isIdStart(c)) {
                int st = i;
                while (i < n && isIdPart(s.charAt(i))) i++;
                out.add(new Tok("id", s.substring(st, i), line));
                continue;
            }
            boolean two = false;
            if (i + 1 < n) {
                // 按字符比较，避免每个记号都 substring 一次（大脚本上是纯耗时的临时对象）
                char c1 = s.charAt(i + 1);
                for (String op : OPS2) {
                    if (op.charAt(0) == c && op.charAt(1) == c1) {
                        out.add(new Tok("op", op, line));
                        i += 2;
                        two = true;
                        break;
                    }
                }
            }
            if (two) continue;
            if ("-+*/%^<>=!?:;,()[]&|".indexOf(c) >= 0) {
                out.add(new Tok("op", String.valueOf(c), line));
                i++;
                continue;
            }
            throw new EelSyntaxException("line " + line + ": unsupported character '" + c + "'");
        }
        out.add(new Tok("eof", "", line));
        return out;
    }

    /** 返回 {initSrc, sampleSrc} 与其起始行号。 */
    static Object[] splitSections(String src) {
        // 注释里提到段名很常见（"// 见 @sample 段"）。标记必须只在代码里找，
        // 否则注释中的 @init / @sample 会把分段切错（甚至报"顺序反了"）。
        // blankComments 长度不变、换行保留，所以行号与原文一致。
        String probe = blankComments(src);
        int i0 = probe.indexOf("@init");
        int i1 = probe.indexOf("@sample");
        if (i0 < 0) throw new EelSyntaxException("missing @init marker");
        if (i1 < 0) throw new EelSyntaxException("missing @sample marker");
        if (i1 < i0) throw new EelSyntaxException("@sample appears before @init");
        int l0 = countLines(src, 0, i0 + 5) + 1;
        int l1 = countLines(src, 0, i1 + 7) + 1;
        return new Object[]{src.substring(i0 + 5, i1), l0, src.substring(i1 + 7), l1};
    }

    private static int countLines(String s, int from, int to) {
        int c = 0;
        for (int i = from; i < to && i < s.length(); i++) {
            if (s.charAt(i) == '\n') c++;
        }
        return c;
    }

    // ==================================================================
    //  语法分析
    // ==================================================================

    static final class Parser {
        private final List<Tok> t;
        private int i = 0;

        Parser(List<Tok> toks) { this.t = toks; }

        Tok peek() { return t.get(i); }

        private String where() {
            int p = Math.min(Math.max(i, 0), t.size() - 1);
            return "line " + t.get(p).line + ": ";
        }

        private boolean isOp(String v) {
            Tok x = peek();
            return "op".equals(x.kind) && v.equals(x.text);
        }

        private boolean accept(String v) {
            if (isOp(v)) { i++; return true; }
            return false;
        }

        private void expect(String v) {
            if (!accept(v)) {
                throw new EelSyntaxException(where() + "expected '" + v + "' but found '" + peek().text + "'");
            }
        }

        private static final Set<String> TERM_SET = new HashSet<>();

        Node seq(Set<String> terms) {
            List<Node> items = new ArrayList<>();
            while (true) {
                while (accept(";")) { /* skip empties */ }
                Tok x = peek();
                if ("eof".equals(x.kind) || ("op".equals(x.kind) && terms.contains(x.text))) break;
                items.add(assign());
                if (!accept(";")) break;
            }
            return new Node("seq", items);
        }

        private Node assign() {
            Node left = ternary();
            Tok x = peek();
            if ("op".equals(x.kind)) {
                String v = x.text;
                if (v.equals("=") || v.equals("+=") || v.equals("-=") || v.equals("*=")
                        || v.equals("/=") || v.equals("%=")) {
                    i++;
                    Node right = assign();
                    return new Node("assign", v, left, right);
                }
            }
            return left;
        }

        private Node ternary() {
            Node c = lor();
            if (accept("?")) {
                Node a = assign();
                Node b = null;
                if (accept(":")) b = assign();
                return new Node("tern", c, a, b);
            }
            return c;
        }

        private Node lor() {
            Node l = land();
            while (accept("||")) l = new Node("or", l, land());
            return l;
        }

        private Node land() {
            Node l = eq();
            while (accept("&&")) l = new Node("and", l, eq());
            return l;
        }

        private Node eq() {
            Node l = rel();
            while (true) {
                if (accept("==")) l = new Node("bin", "==", l, rel());
                else if (accept("!=")) l = new Node("bin", "!=", l, rel());
                else return l;
            }
        }

        private Node rel() {
            Node l = add();
            while (true) {
                if (accept("<=")) l = new Node("bin", "<=", l, add());
                else if (accept(">=")) l = new Node("bin", ">=", l, add());
                else if (accept("<")) l = new Node("bin", "<", l, add());
                else if (accept(">")) l = new Node("bin", ">", l, add());
                else return l;
            }
        }

        private Node add() {
            Node l = mul();
            while (true) {
                if (accept("+")) l = new Node("bin", "+", l, mul());
                else if (accept("-")) l = new Node("bin", "-", l, mul());
                else return l;
            }
        }

        private Node mul() {
            Node l = unary();
            while (true) {
                if (accept("*")) l = new Node("bin", "*", l, unary());
                else if (accept("/")) l = new Node("bin", "/", l, unary());
                else if (accept("%")) l = new Node("bin", "%", l, unary());
                else return l;
            }
        }

        private Node unary() {
            if (accept("-")) return new Node("neg", unary());
            if (accept("+")) return unary();
            if (accept("!")) return new Node("not", unary());
            return pw();
        }

        private Node pw() {
            Node l = primary();
            if (accept("^")) return new Node("bin", "^", l, unary());
            return l;
        }

        private Node primary() {
            Tok x = t.get(i++);
            if ("num".equals(x.kind)) {
                String s = x.text;
                if (!s.isEmpty() && (s.charAt(s.length() - 1) == 'e' || s.charAt(s.length() - 1) == 'E')) {
                    s = s.substring(0, s.length() - 1);   // 真机 P11：1e 后面不吞符号
                }
                return new Node("num", Double.parseDouble(s));
            }
            if ("id".equals(x.kind)) {
                String name = x.text;
                if ("while".equals(name)) {
                    throw new EelSyntaxException(where() + "while is not supported; use loop()");
                }
                if (isOp("(")) {
                    i++;
                    List<Node> args = new ArrayList<>();
                    if (!accept(")")) {
                        while (true) {
                            Node a = seq(new HashSet<>(Arrays.asList(",", ")")));
                            List<Node> items = seqItems(a);
                            args.add(items.size() == 1 ? items.get(0) : a);
                            if (accept(",")) continue;
                            expect(")");
                            break;
                        }
                    }
                    return new Node("call", name, args, x.line);
                }
                Node node = new Node("var", name);
                if (isOp("[")) {
                    i++;
                    Node off = seq(Collections.singleton("]"));
                    expect("]");
                    List<Node> items = seqItems(off);
                    return new Node("idx", node, items.size() == 1 ? items.get(0) : off);
                }
                return node;
            }
            if ("op".equals(x.kind) && "(".equals(x.text)) {
                Node s = seq(Collections.singleton(")"));
                expect(")");
                List<Node> items = seqItems(s);
                return items.size() == 1 ? items.get(0) : s;
            }
            String hint = ("&".equals(x.text) || "|".equals(x.text)) ? " (bitwise ops not supported)" : "";
            throw new EelSyntaxException(where() + "unexpected token '" + x.text + "'" + hint);
        }

        @SuppressWarnings("unchecked")
        private static List<Node> seqItems(Node seqNode) {
            return (List<Node>) seqNode.a;
        }

        /** 返回 {List&lt;FuncDef&gt;, Node sampleSeq}。 */
        Object[] toplevel() {
            List<Object[]> funcs = new ArrayList<>();
            List<Node> stmts = new ArrayList<>();
            while (!"eof".equals(peek().kind)) {
                if (accept(";")) continue;
                Tok x = peek();
                if ("id".equals(x.kind) && "function".equals(x.text)) {
                    i++;
                    String name = t.get(i++).text;
                    expect("(");
                    List<String> params = new ArrayList<>();
                    if (!accept(")")) {
                        while (true) {
                            params.add(t.get(i++).text);
                            if (accept(",")) continue;
                            expect(")");
                            break;
                        }
                    }
                    List<String> locs = new ArrayList<>();
                    Tok p = peek();
                    if ("id".equals(p.kind) && "local".equals(p.text)) {
                        i++;
                        expect("(");
                        if (!accept(")")) {
                            while (true) {
                                locs.add(t.get(i++).text);
                                if (accept(",")) continue;
                                expect(")");
                                break;
                            }
                        }
                    }
                    expect("(");
                    Node body = seq(Collections.singleton(")"));
                    expect(")");
                    accept(";");
                    funcs.add(new Object[]{name, params, locs, body});
                } else {
                    stmts.add(assign());
                    if (!accept(";")) {
                        if (!"eof".equals(peek().kind)) {
                            throw new EelSyntaxException(where() + "missing ';'");
                        }
                    }
                }
            }
            return new Object[]{funcs, new Node("seq", stmts)};
        }
    }

    // ==================================================================
    //  优化：常量折叠 / 常量传播 / 临时变量与死语句消除 / 公共子表达式消除
    //
    //  铁律：只做「数值上逐位等价」的变换（DSP 对精度敏感）。
    //   · 常量只折叠 + - * / %：IEEE 754 双精度下 Java 与 C 结果逐位相同。
    //     不折叠 pow / 三角函数 / 开方 —— Java 的 Math 与 C 的 libm 可能差 1 ulp。
    //   · 结果非有限（±inf、NaN）时一律不折叠：否则会写出 "inf"/"NaN" 这种非法字面量，
    //     而原本的运行期语义（1/0 → +inf）是明确的。
    //   · 含内存访问 M[...] 的子式不提升、不删除：_ix 越界会置 g_x176_fault，属可观察副作用。
    // ==================================================================

    private static boolean isNum(Node n) {
        return n != null && "num".equals(n.k);
    }

    private static double numOf(Node n) {
        return (Double) n.a;
    }

    private static boolean finite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    /** 遍历一个节点的直接子节点（统一到这里，优化遍不用各写一遍 switch）。 */
    @SuppressWarnings("unchecked")
    private static void eachChild(Node n, java.util.function.Consumer<Node> f) {
        if (n == null) return;
        switch (n.k) {
            case "idx":
            case "neg":
            case "not":
                f.accept((Node) n.a);
                break;
            case "bin":
            case "and":
            case "or":
                f.accept((Node) n.b);
                f.accept((Node) n.c);
                break;
            case "tern":
                f.accept((Node) n.a);
                f.accept((Node) n.b);
                f.accept((Node) n.c);
                break;
            case "assign":
                f.accept((Node) n.b);
                f.accept((Node) n.c);
                break;
            case "seq":
                for (Node x : (List<Node>) n.a) f.accept(x);
                break;
            case "call":
                for (Node x : (List<Node>) n.b) f.accept(x);
                break;
            default:
                break;
        }
    }

    private static int size(Node n) {
        if (n == null) return 0;
        final int[] c = {1};
        eachChild(n, x -> c[0] += size(x));
        return c[0];
    }

    /**
     * 树里是否存在「可折叠」的点（两侧都是字面量的 + - * / %，或字面量取负）。
     *
     * <p>没有就整趟跳过 {@link #fold}：大脚本里绝大多数表达式是变量引用与 M[...]，
     * 无条件重建整棵树只会白花时间与内存。
     */
    @SuppressWarnings("unchecked")
    private static boolean hasFoldable(Node n) {
        if (n == null) return false;
        switch (n.k) {
            case "bin": {
                String op = (String) n.a;
                if (isNum((Node) n.b) && isNum((Node) n.c)
                        && ("+".equals(op) || "-".equals(op) || "*".equals(op)
                        || "/".equals(op) || "%".equals(op))) return true;
                return hasFoldable((Node) n.b) || hasFoldable((Node) n.c);
            }
            case "neg":
                return isNum((Node) n.a) || hasFoldable((Node) n.a);
            case "not":
                return hasFoldable((Node) n.a);
            case "idx":
                return hasFoldable((Node) n.a) || hasFoldable((Node) n.b);
            case "and":
            case "or":
                return hasFoldable((Node) n.b) || hasFoldable((Node) n.c);
            case "tern":
                return hasFoldable((Node) n.a) || hasFoldable((Node) n.b) || hasFoldable((Node) n.c);
            case "assign":
                return hasFoldable((Node) n.b) || hasFoldable((Node) n.c);
            case "seq":
            case "call": {
                List<Node> items = (List<Node>) ("seq".equals(n.k) ? n.a : n.b);
                for (Node x : items) if (hasFoldable(x)) return true;
                return false;
            }
            default:
                return false;
        }
    }

    /**
     * 常量折叠：两个操作数都是字面量、且结果有限时，直接替换成字面量。
     * 只处理 + - * / %（IEEE 754 双精度语义在 Java/C 两边逐位一致）。
     */
    @SuppressWarnings("unchecked")
    static Node fold(Node n) {
        if (n == null) return null;
        switch (n.k) {
            case "num":
            case "var":
                return n;
            case "idx":
                return new Node("idx", fold((Node) n.a), fold((Node) n.b));
            case "neg": {
                Node a = fold((Node) n.a);
                if (isNum(a)) {
                    double v = -numOf(a);
                    if (finite(v)) return new Node("num", v);
                }
                return new Node("neg", a);
            }
            case "not":
                return new Node("not", fold((Node) n.a));
            case "bin": {
                String op = (String) n.a;
                Node a = fold((Node) n.b);
                Node b = fold((Node) n.c);
                if (isNum(a) && isNum(b)) {
                    double x = numOf(a), y = numOf(b), r = 0.0;
                    boolean ok = true;
                    switch (op) {
                        case "+": r = x + y; break;
                        case "-": r = x - y; break;
                        case "*": r = x * y; break;
                        case "/": r = x / y; ok = (y != 0.0); break;
                        case "%": r = Math.abs(x % y); ok = (y != 0.0); break;
                        default: ok = false; break;
                    }
                    if (ok && finite(r)) return new Node("num", r);
                }
                return new Node("bin", op, a, b);
            }
            case "and":
            case "or":
                return new Node(n.k, fold((Node) n.a), fold((Node) n.b));
            case "tern":
                return new Node("tern", fold((Node) n.a), fold((Node) n.b), fold((Node) n.c));
            case "assign":
                return new Node("assign", n.a, fold((Node) n.b), fold((Node) n.c));
            case "seq": {
                List<Node> items = (List<Node>) n.a;
                List<Node> out = new ArrayList<>(items.size());
                for (Node it : items) out.add(fold(it));
                return new Node("seq", out);
            }
            case "call": {
                List<Node> args = (List<Node>) n.b;
                List<Node> out = new ArrayList<>(args.size());
                for (Node x : args) out.add(fold(x));
                return new Node("call", n.a, out, n.c);
            }
            default:
                return n;
        }
    }

    /** 统计每个变量被赋值的次数（含复合赋值）。必须一趟扫完，不能按变量名反复扫。 */
    @SuppressWarnings("unchecked")
    private static void countWrites(Node n, Map<String, Integer> w) {
        if (n == null) return;
        switch (n.k) {
            case "num":
            case "var":
                return;
            case "assign": {
                Node t = (Node) n.b;
                if ("var".equals(t.k)) {
                    String name = (String) t.a;
                    Integer c = w.get(name);
                    w.put(name, c == null ? 1 : c + 1);
                }
                countWrites((Node) n.b, w);
                countWrites((Node) n.c, w);
                return;
            }
            case "call":
                for (Node x : (List<Node>) n.b) countWrites(x, w);
                return;
            case "seq":
                for (Node x : (List<Node>) n.a) countWrites(x, w);
                return;
            case "idx":
                countWrites((Node) n.a, w);
                countWrites((Node) n.b, w);
                return;
            case "neg":
            case "not":
                countWrites((Node) n.a, w);
                return;
            case "bin":
            case "and":
            case "or":
                countWrites((Node) n.b, w);
                countWrites((Node) n.c, w);
                return;
            case "tern":
                countWrites((Node) n.a, w);
                countWrites((Node) n.b, w);
                countWrites((Node) n.c, w);
                return;
            default:
                return;
        }
    }

    /**
     * 常量传播的候选集：@init 顶层、一次性、无条件地把字面量赋给某个全局，
     * 且该全局在整份脚本（@init / @sample / 所有用户函数）里没有第二次赋值。
     *
     * <p>@init 在第一个 @sample 之前跑完，所以 @sample 读到它时恒等于该字面量。
     * spl0/spl1/srate 是宿主托管的信号量，永远不参与传播。
     */
    private static Map<String, Double> initConstants(List<Node> initTop, List<Node> sampleTop,
                                                     List<Object[]> funcs) {
        Map<String, Integer> writes = new LinkedHashMap<>();
        for (Node x : initTop) countWrites(x, writes);
        for (Node x : sampleTop) countWrites(x, writes);
        for (Object[] f : funcs) countWrites((Node) f[3], writes);

        Map<String, Double> m = new LinkedHashMap<>();
        for (Node it : initTop) {
            if (!"assign".equals(it.k) || !"=".equals(it.a)) continue;   // 只认顶层 x = 常量;
            Node t = (Node) it.b;
            if (!"var".equals(t.k)) continue;
            String name = (String) t.a;
            if ("spl0".equals(name) || "spl1".equals(name) || "srate".equals(name)) continue;
            Node rhs = (Node) it.c;
            if (!isNum(rhs)) continue;                                   // 折叠完仍不是字面量就不算
            Integer cnt = writes.get(name);
            if (cnt == null || cnt != 1) continue;                        // 还有别处赋值 -> 不是常量
            m.put(name, numOf(rhs));
        }
        return m;
    }

    /** 把 @sample 里对该全局的「读」换成字面量；赋值目标不换（否则会生成 `1.0 = ...`）。 */
    @SuppressWarnings("unchecked")
    private static Node substConst(Node n, Map<String, Double> c) {
        if (n == null || c.isEmpty()) return n;
        switch (n.k) {
            case "num":
                return n;
            case "var": {
                Double v = c.get((String) n.a);
                return v == null ? n : new Node("num", v);
            }
            case "idx":
                return new Node("idx", substConst((Node) n.a, c), substConst((Node) n.b, c));
            case "neg":
                return new Node("neg", substConst((Node) n.a, c));
            case "not":
                return new Node("not", substConst((Node) n.a, c));
            case "bin":
            case "and":
            case "or":
                return new Node(n.k, n.a, substConst((Node) n.b, c), substConst((Node) n.c, c));
            case "tern":
                return new Node("tern", substConst((Node) n.a, c),
                        substConst((Node) n.b, c), substConst((Node) n.c, c));
            case "assign": {
                Node t = (Node) n.b;
                Node nt = "idx".equals(t.k)
                        ? new Node("idx", substConst((Node) t.a, c), substConst((Node) t.b, c))
                        : t;
                return new Node("assign", n.a, nt, substConst((Node) n.c, c));
            }
            case "seq": {
                List<Node> items = (List<Node>) n.a;
                List<Node> out = new ArrayList<>(items.size());
                for (Node it : items) out.add(substConst(it, c));
                return new Node("seq", out);
            }
            case "call": {
                List<Node> args = (List<Node>) n.b;
                List<Node> out = new ArrayList<>(args.size());
                for (Node x : args) out.add(substConst(x, c));
                return new Node("call", n.a, out, n.c);
            }
            default:
                return n;
        }
    }

    // ==================================================================
    //  代码发射
    // ==================================================================

    private static final Map<String, String> BUILTIN = new LinkedHashMap<>();

    static {
        BUILTIN.put("abs", "std::fabs");
        BUILTIN.put("floor", "_floor");
        BUILTIN.put("max", "_max");
        BUILTIN.put("min", "_min");
        BUILTIN.put("pow", "_pow");
        BUILTIN.put("sqrt", "_sqrt");
        BUILTIN.put("sin", "std::sin");
        BUILTIN.put("cos", "std::cos");
        BUILTIN.put("tan", "std::tan");
        BUILTIN.put("exp", "std::exp");
    }

    private static final Set<String> UNREGISTERED = new HashSet<>(Arrays.asList(
            "rand", "log", "log10", "ceil", "sign", "sqr", "invsqrt",
            "atan", "atan2", "asin", "acos", "sinh", "cosh", "tanh"));

    private static final class Gen {
        final Set<String> userfuncs = new HashSet<>();
        final Set<String> globals = new HashSet<>();
        final Set<String> localSlots = new HashSet<>();
        final Set<String> boolx = new HashSet<>();
        Set<String> params = new HashSet<>();
        Set<String> locals = new HashSet<>();
        StringBuilder out = new StringBuilder();
        int ind = 1;
        int nt = 0;
        String fnprefix = "_top";
        /** 当前语句的公共子表达式：节点身份 -> 临时变量名（null = 本条语句没有提升）。 */
        java.util.IdentityHashMap<Node, String> cse;

        // CSE 每条语句都要用的缓冲：复用，避免转译大脚本时被 GC 拖慢
        private final List<Node> rootsBuf = new ArrayList<>(2);
        private final java.util.IdentityHashMap<Node, String> keyBuf = new java.util.IdentityHashMap<>();
        private final Map<String, Integer> cntBuf = new LinkedHashMap<>();
        private final Map<String, Node> firstBuf = new LinkedHashMap<>();
        private final List<String> hitBuf = new ArrayList<>();
        private final Map<String, String> planBuf = new LinkedHashMap<>();

        Gen(List<String> funcs) { userfuncs.addAll(funcs); }

        String tmp() { return "_t" + (++nt); }

        void emit(String s) {
            for (int i = 0; i < ind; i++) out.append("    ");
            out.append(s).append('\n');
        }

        // ---- 公共子表达式消除（CSE）：TinyCC 不做任何优化，重复子式只能在这里消掉 ----

        /**
         * 自底向上算一遍规范键（每个节点只算一次，结果记进 memo），返回该节点的键；
         * 空串表示「不可提升」：含内存访问（可能置 fault 码）、赋值、循环、用户函数调用、布尔节点。
         *
         * <p>必须一次算全树：若在每个节点上递归重算，转译会退化成 O(n²)（实测慢 3 倍）。
         */
        @SuppressWarnings("unchecked")
        private static String keyOf(Node n, java.util.IdentityHashMap<Node, String> memo) {
            if (n == null) return "";
            String had = memo.get(n);
            if (had != null) return had;
            String k = "";
            switch (n.k) {
                case "num":
                    k = "n" + Long.toHexString(Double.doubleToLongBits(numOf(n)));
                    break;
                case "var":
                    k = "v" + n.a;
                    break;
                case "neg": {
                    String a = keyOf((Node) n.a, memo);
                    if (!a.isEmpty()) k = "m" + a;
                    break;
                }
                case "bin": {
                    String op = (String) n.a;
                    if ("+".equals(op) || "-".equals(op) || "*".equals(op)
                            || "/".equals(op) || "%".equals(op)) {
                        String a = keyOf((Node) n.b, memo), b = keyOf((Node) n.c, memo);
                        if (!a.isEmpty() && !b.isEmpty()) k = "b" + op + "(" + a + "," + b + ")";
                    }
                    break;
                }
                case "call": {
                    String name = (String) n.a;
                    if (BUILTIN.containsKey(name)) {                  // 用户函数可能有副作用
                        StringBuilder sb = new StringBuilder("c").append(name).append('(');
                        boolean ok = true;
                        for (Node x : (List<Node>) n.b) {
                            String a = keyOf(x, memo);
                            if (a.isEmpty()) {
                                ok = false;
                                break;
                            }
                            sb.append(a).append(',');
                        }
                        if (ok) k = sb.append(')').toString();
                    }
                    break;
                }
                default:
                    break;
            }
            memo.put(n, k);
            return k;
        }

        /** CSE 的最小语句规模：太小的语句就算有重复子式，省下的运算也不如多一次扫描值钱。 */
        static final int CSE_MIN_NODES = 12;

        /** 节点数（纯计算，不分配对象）。 */
        @SuppressWarnings("unchecked")
        static int countNodes(Node n) {
            if (n == null) return 0;
            switch (n.k) {
                case "num":
                case "var":
                    return 1;
                case "neg":
                case "not":
                    return 1 + countNodes((Node) n.a);
                case "idx":
                    return 1 + countNodes((Node) n.a) + countNodes((Node) n.b);
                case "bin":
                case "and":
                case "or":
                case "assign":
                    return 1 + countNodes((Node) n.b) + countNodes((Node) n.c);
                case "tern":
                    return 1 + countNodes((Node) n.a) + countNodes((Node) n.b) + countNodes((Node) n.c);
                case "seq": {
                    int c = 1;
                    for (Node x : (List<Node>) n.a) c += countNodes(x);
                    return c;
                }
                case "call": {
                    int c = 1;
                    for (Node x : (List<Node>) n.b) c += countNodes(x);
                    return c;
                }
                default:
                    return 1;
            }
        }

        /** 子树里是否有写操作（赋值 / 循环 / 用户函数调用）：有写就不能把子式提前算。 */
        @SuppressWarnings("unchecked")
        static boolean hasWrite(Node n) {
            if (n == null) return false;
            switch (n.k) {
                case "num":
                case "var":
                    return false;
                case "assign":
                    return true;
                case "call":
                    if (!BUILTIN.containsKey((String) n.a)) return true;   // 用户函数 / loop
                    for (Node x : (List<Node>) n.b) if (hasWrite(x)) return true;
                    return false;
                case "seq":
                    for (Node x : (List<Node>) n.a) if (hasWrite(x)) return true;
                    return false;
                case "idx":
                    return hasWrite((Node) n.a) || hasWrite((Node) n.b);
                case "neg":
                case "not":
                    return hasWrite((Node) n.a);
                case "bin":
                case "and":
                case "or":
                    return hasWrite((Node) n.b) || hasWrite((Node) n.c);
                case "tern":
                    return hasWrite((Node) n.a) || hasWrite((Node) n.b) || hasWrite((Node) n.c);
                default:
                    return false;
            }
        }

        /** 求值没有任何可观察后果（不含赋值/循环/用户函数/内存访问）。 */
        @SuppressWarnings("unchecked")
        static boolean noEffect(Node n) {
            if (n == null) return true;
            switch (n.k) {
                case "num":
                case "var":
                    return true;
                case "idx":
                    return false;                                     // 越界会置 g_x176_fault
                case "neg":
                case "not":
                    return noEffect((Node) n.a);
                case "bin":
                case "and":
                case "or":
                    return noEffect((Node) n.b) && noEffect((Node) n.c);
                case "tern":
                    return noEffect((Node) n.a) && noEffect((Node) n.b) && noEffect((Node) n.c);
                case "seq": {
                    for (Node x : (List<Node>) n.a) if (!noEffect(x)) return false;
                    return true;
                }
                case "call": {
                    if (!BUILTIN.containsKey((String) n.a)) return false;
                    for (Node x : (List<Node>) n.b) if (!noEffect(x)) return false;
                    return true;
                }
                default:
                    return false;
            }
        }

        /**
         * 为一条语句准备 CSE：把这条语句内重复出现的纯算术子式提升成临时变量。
         *
         * <p>只在「整条语句里没有写操作」时做，且被提升的子式本身不含内存访问/调用用户函数，
         * 所以提前算与就地算的取值完全相同（数值语义不动）。
         *
         * <p>实现上靠两张按「节点身份」索引的表（不是按文本递归查键），
         * 每条语句只做一趟自底向上的键计算，转译耗时与语句长度成正比。
         */
        private void cseSetup(Node n) {
            cse = null;
            List<Node> roots = rootsBuf;
            roots.clear();
            // 小语句（DSP 里绝大多数）重复子式的收益抵不上这趟扫描，直接跳过
            if (countNodes(n) < CSE_MIN_NODES) return;
            if ("assign".equals(n.k)) {
                // 赋值语句：右侧与下标表达式都在「写」之前求值，可以整体提前算
                Node tgt = (Node) n.b;
                Node rhs = (Node) n.c;
                if (hasWrite(rhs)) return;
                if ("idx".equals(tgt.k)) {
                    if (hasWrite((Node) tgt.a) || hasWrite((Node) tgt.b)) return;
                    roots.add(rhs);
                    roots.add((Node) tgt.b);
                } else {
                    roots.add(rhs);
                }
            } else {
                if (hasWrite(n)) return;
                roots.add(n);
            }

            // 缓冲复用：这些表每条语句都要用，反复 new 会让 GC 成为转译的主要开销
            java.util.IdentityHashMap<Node, String> keys = keyBuf;
            keys.clear();
            for (Node scope : roots) keyOf(scope, keys);
            if (keys.isEmpty()) return;

            // 统计同键出现次数；只考虑 bin / call 这种「值钱的」子式
            Map<String, Integer> cnt = cntBuf;
            Map<String, Node> first = firstBuf;
            cnt.clear();
            first.clear();
            for (Map.Entry<Node, String> e : keys.entrySet()) {
                String k = e.getValue();
                if (k.isEmpty()) continue;
                String kind = e.getKey().k;
                if (!"bin".equals(kind) && !"call".equals(kind)) continue;
                Integer c = cnt.get(k);
                if (c == null) {
                    cnt.put(k, 1);
                    first.put(k, e.getKey());
                } else {
                    cnt.put(k, c + 1);
                }
            }
            if (cnt.isEmpty()) return;

            List<String> hit = hitBuf;
            hit.clear();
            for (Map.Entry<String, Integer> e : cnt.entrySet()) {
                if (e.getValue() >= 2) hit.add(e.getKey());
            }
            if (hit.isEmpty()) return;
            // 小的先声明：内层子式先算，外层子式再引用它的临时变量。
            // 同尺寸按子式键（确定性文本）排序：keys 是 IdentityHashMap，迭代序每次运行都不同，
            // 不补这一层会让同一份脚本每次生成不同的 _tN 编号（内容等价但字节不等）。
            hit.sort((x, y) -> {
                int c = Integer.compare(size(first.get(x)), size(first.get(y)));
                return c != 0 ? c : x.compareTo(y);
            });
            if (hit.size() > 8) hit.subList(8, hit.size()).clear();

            Map<String, String> plan = planBuf;
            plan.clear();
            for (String k : hit) plan.put(k, tmp());

            // 节点身份 -> 临时变量名（expr 里 O(1) 命中）。这张表是「活」的，
            // 生成声明时会递归到 expr/stmt，所以不能复用缓冲，必须每条语句新建。
            java.util.IdentityHashMap<Node, String> byNode = new java.util.IdentityHashMap<>();
            for (Map.Entry<Node, String> e : keys.entrySet()) {
                String t = plan.get(e.getValue());
                if (t != null) byNode.put(e.getKey(), t);
            }

            // 快照：下面的循环里会递归生成表达式，上面的缓冲会被嵌套语句复用
            int hn = hit.size();
            Node[] declNode = new Node[hn];
            String[] declTmp = new String[hn];
            for (int i = 0; i < hn; i++) {
                declNode[i] = first.get(hit.get(i));
                declTmp[i] = plan.get(hit.get(i));
            }

            cse = byNode;
            for (int i = 0; i < hn; i++) {
                byNode.remove(declNode[i]);                           // 生成自己时不能命中自己
                String e = expr(declNode[i]);
                emit("double " + declTmp[i] + " = " + e + ";");
                byNode.put(declNode[i], declTmp[i]);
            }
        }

        /** 在独立缓冲里跑 fn，返回 {行文本, 表达式}。 */
        Object[] capture(java.util.function.Supplier<String> fn) {
            StringBuilder saved = out;
            out = new StringBuilder();
            String v = fn.get();
            String got = out.toString();
            out = saved;
            return new Object[]{got, v};
        }

        void splice(String block) {
            if (block.isEmpty()) return;
            for (String line : block.split("\n", -1)) {
                if (line.isEmpty()) continue;
                out.append("    ").append(line).append('\n');
            }
        }

        String var(String name) {
            if (params.contains(name)) return "p_" + name;
            if (locals.contains(name)) {
                String slot = "g_" + fnprefix + "__" + name;
                localSlots.add(slot);
                return slot;
            }
            globals.add(name);
            return "g_" + name;
        }

        String truth(String s) {
            return boolx.contains(s) ? s : "(_truth(" + s + "))";
        }

        static String num(double v) {
            // 整数形字面量手写拼接：String.format 在大脚本上是转译耗时的主要来源之一，
            // 输出与原来的 "%.1f" 逐字一致（含 -0.0），只是快得多。
            if (v == Math.rint(v) && Math.abs(v) < 1e15) {
                if (v == 0.0) return (1.0 / v < 0.0) ? "-0.0" : "0.0";
                return Long.toString((long) v) + ".0";
            }
            return Double.toString(v);
        }

        String expr(Node n) {
            // 公共子表达式命中：直接引用已算好的临时变量（按节点身份查，O(1)）
            if (cse != null && !cse.isEmpty()) {
                String hit = cse.get(n);
                if (hit != null) return hit;
            }
            switch (n.k) {
                case "num":
                    return num((Double) n.a);
                case "var":
                    return var((String) n.a);
                case "idx": {
                    String b = expr((Node) n.a);
                    String o = expr((Node) n.b);
                    return "M[_ix(" + b + " + " + o + " + 1e-5)]";
                }
                case "neg":
                    return "(-" + expr((Node) n.a) + ")";
                case "not": {
                    String s = expr((Node) n.a);
                    String r = "(!_truth(" + s + "))";
                    boolx.add(r);
                    return r;
                }
                case "bin": {
                    String op = (String) n.a;
                    String a = expr((Node) n.b);
                    String b = expr((Node) n.c);
                    switch (op) {
                        case "+": case "-": case "*":
                            return "(" + a + " " + op + " " + b + ")";
                        case "/": {
                            double bv = Double.NaN;
                            try { bv = Double.parseDouble(b); } catch (NumberFormatException ignored) { }
                            if (!Double.isNaN(bv) && bv != 0.0) return "(" + a + " / " + b + ")";
                            return "_div(" + a + ", " + b + ")";
                        }
                        case "%":
                            return "_mod(" + a + ", " + b + ")";
                        case "^":
                            return "_pow(" + a + ", " + b + ")";
                        case "==": {
                            String r = "(std::fabs(" + a + " - " + b + ") < 1e-5)";
                            boolx.add(r);
                            return r;
                        }
                        case "!=": {
                            String r = "(std::fabs(" + a + " - " + b + ") >= 1e-5)";
                            boolx.add(r);
                            return r;
                        }
                        default: {
                            String r = "(" + a + " " + op + " " + b + ")";
                            boolx.add(r);
                            return r;
                        }
                    }
                }
                case "and": case "or": {
                    String a = expr((Node) n.a);
                    // 右侧若不需要额外语句，就能直接写成 C 的 && / ||（它们同样是短路求值），
                    // 省掉一个「只赋值一次」的临时变量 + 一层 if。
                    Object[] capB = capture(() -> expr((Node) n.b));
                    String lb = (String) capB[0], eb = (String) capB[1];
                    if (lb.isEmpty()) {
                        String r = "(" + truth(a) + ("and".equals(n.k) ? " && " : " || ")
                                + truth(eb) + ")";
                        boolx.add(r);
                        return r;
                    }
                    String t = tmp();
                    emit("bool " + t + " = " + truth(a) + ";");
                    emit("if (" + ("and".equals(n.k) ? "" : "!") + t + ") {");
                    ind++;
                    splice(lb);
                    emit(t + " = " + truth(eb) + ";");
                    ind--;
                    emit("}");
                    boolx.add(t);
                    return t;
                }
                case "seq": {
                    @SuppressWarnings("unchecked") List<Node> items = (List<Node>) n.a;
                    if (items.isEmpty()) return "0.0";
                    for (int k = 0; k < items.size() - 1; k++) stmt(items.get(k));
                    return expr(items.get(items.size() - 1));
                }
                case "tern": {
                    String c = truth(expr((Node) n.a));
                    Object[] A = capture(() -> expr((Node) n.b));
                    Object[] B = capture(() -> expr(n.c == null ? new Node("num", 0.0) : (Node) n.c));
                    String la = (String) A[0], ea = (String) A[1];
                    String lb = (String) B[0], eb = (String) B[1];
                    if (la.isEmpty() && lb.isEmpty()) {
                        return "((" + c + ") ? (" + ea + ") : (" + eb + "))";
                    }
                    String t = tmp();
                    emit("double " + t + " = 0.0;");
                    emit("if (" + c + ") {");
                    splice(la);
                    emit("    " + t + " = " + ea + ";");
                    emit("} else {");
                    splice(lb);
                    emit("    " + t + " = " + eb + ";");
                    emit("}");
                    return t;
                }
                case "assign": {
                    String op = (String) n.a;
                    Node tgt = (Node) n.b;
                    Node rhs = (Node) n.c;
                    if ("var".equals(tgt.k)) {
                        String v = var((String) tgt.a);
                        String r = expr(rhs);
                        if ("=".equals(op)) emit(v + " = " + r + ";");
                        else if ("/=".equals(op)) emit(v + " = _div(" + v + ", " + r + ");");
                        else if ("%=".equals(op)) emit(v + " = _mod(" + v + ", " + r + ");");
                        else emit(v + " = " + v + " " + op.charAt(0) + " " + r + ";");
                        return v;
                    }
                    if ("idx".equals(tgt.k)) {
                        String b = expr((Node) tgt.a);
                        String o = expr((Node) tgt.b);
                        String it = tmp();
                        emit("long long " + it + " = _ix(" + b + " + " + o + " + 1e-5);");
                        String r = expr(rhs);
                        if ("=".equals(op)) emit("M[" + it + "] = " + r + ";");
                        else if ("/=".equals(op)) emit("M[" + it + "] = _div(M[" + it + "], " + r + ");");
                        else if ("%=".equals(op)) emit("M[" + it + "] = _mod(M[" + it + "], " + r + ");");
                        else emit("M[" + it + "] = M[" + it + "] " + op.charAt(0) + " " + r + ";");
                        return "M[" + it + "]";
                    }
                    throw new EelSyntaxException("bad assignment target");
                }
                case "call": {
                    String name = (String) n.a;
                    @SuppressWarnings("unchecked") List<Node> args = (List<Node>) n.b;
                    int line = (Integer) n.c;
                    if ("loop".equals(name)) {
                        String cntExpr = expr(args.get(0));
                        Node body = args.size() > 1 ? args.get(1) : new Node("seq", new ArrayList<Node>());
                        Object[] cap = capture(() -> {
                            if ("seq".equals(body.k)) {
                                @SuppressWarnings("unchecked") List<Node> items = (List<Node>) body.a;
                                for (Node it : items) stmt(it);
                            } else {
                                stmt(body);
                            }
                            return "";
                        });
                        String block = (String) cap[0];
                        String c = tmp();
                        emit("long long " + c + " = (long long)(" + cntExpr + " + 1e-6);");
                        emit("if (" + c + " < 0) " + c + " = 0;");
                        emit("for (long long _i" + c + " = 0; _i" + c + " < " + c + "; ++_i" + c + ") {");
                        splice(block);
                        emit("}");
                        return "0.0";
                    }
                    List<String> ss = new ArrayList<>();
                    for (Node a : args) ss.add(expr(a));
                    String joined = String.join(", ", ss);
                    if (BUILTIN.containsKey(name)) return BUILTIN.get(name) + "(" + joined + ")";
                    if (userfuncs.contains(name)) return "f_" + name + "(" + joined + ")";
                    if (UNREGISTERED.contains(name)) {
                        throw new EelSyntaxException("line " + line + ": builtin '" + name
                                + "' is not registered (host would treat the file as corrupt)");
                    }
                    throw new EelSyntaxException("line " + line + ": unknown function '" + name + "'");
                }
                default:
                    throw new EelSyntaxException("unexpected node " + n.k);
            }
        }

        void stmt(Node n) {
            if (noEffect(n)) return;                 // 纯算术语句没有可观察效果，整条不生成
            // 嵌套语句（seq / loop 体内）会改 cse；保存外层表，避免外层引用到内层作用域的临时变量
            java.util.IdentityHashMap<Node, String> outer = cse;
            cseSetup(n);
            String s = expr(n);
            cse = outer;
            // 赋值已经在 expr() 里发射成语句了（返回的只是左值），再包一层 (void)(lvalue)
            // 等于把刚写的值又读一遍 —— clang 会当死代码删掉，tcc 不会，是实打实多一次访存。
            if ("assign".equals(n.k)) return;
            if (!boolx.contains(s)) emit("(void)(" + s + ");");
        }

        String genFunc(String name, List<String> ps, List<String> ls, Node body, boolean ret) {
            fnprefix = name;
            params = new HashSet<>(ps);
            locals = new HashSet<>(ls);
            boolx.clear();
            out = new StringBuilder();
            ind = 1;
            cse = null;

            @SuppressWarnings("unchecked") List<Node> items = (List<Node>) body.a;
            if (ret) {
                if ("seq".equals(body.k) && !items.isEmpty()) {
                    for (int k = 0; k < items.size() - 1; k++) stmt(items.get(k));
                    Node last = items.get(items.size() - 1);
                    if (!noEffect(last)) cseSetup(last);
                    emit("return " + expr(last) + ";");
                    cse = null;
                } else {
                    emit("return 0.0;");
                }
            } else {
                for (Node it : items) stmt(it);
                emit("return;");
            }

            String cname = ("init".equals(name) || "sample".equals(name)) ? "x_" + name : "f_" + name;
            StringBuilder sig = new StringBuilder();
            sig.append(ret ? "static double " : "static void ").append(cname).append('(');
            for (int k = 0; k < ps.size(); k++) {
                if (k > 0) sig.append(", ");
                sig.append("double p_").append(ps.get(k));
            }
            sig.append(')');
            return sig + " {\n" + out + "}";
        }
    }

    // ==================================================================
    //  C++ 运行时前置
    // ==================================================================

    private static final String PRELUDE = String.join("\n",
        "",
        "// ---- EEL2 语义辅助函数（逐条对应 x176_eel_tools._PRELUDE）----",
        "// 无头文件依赖：lib 模式下由宿主/片上编译器解析外部符号",
        "static const union { unsigned long long _u; double _d; } _x176_nan_u = { 0x7FF8000000000000ULL };",
        "static const union { unsigned long long _u; double _d; } _x176_inf_u = { 0x7FF0000000000000ULL };",
        "#define _NAN (_x176_nan_u._d)",
        "#define _INF (_x176_inf_u._d)",
        "",
        "static inline int _finite(double x) { return (x == x) && (x - x == 0.0); }",
        "",
        "// 越界不再杀进程：置错误码并返回 0。用户脚本写错一个下标不应把宿主带走。",
        "static int g_x176_fault = 0;",
        "static inline long long _x176_oob(int code) { g_x176_fault = code; return 0; }",
        "",
        "static inline double _floor(double x) { return std::floor(x); }",
        "",
        "static inline double _div(double a, double b) {",
        "    if (b != 0.0) return a / b;",
        "    if (a > 0.0)  return _INF;",
        "    if (a < 0.0)  return -_INF;",
        "    return _NAN;",
        "}",
        "",
        "static inline double _mod(double a, double b) {",
        "    if (b == 0.0) return 0.0;",
        "    return std::fabs(std::fmod(a, b));",
        "}",
        "",
        "static inline double _pow(double a, double b) {",
        "    if (a == 0.0 && b < 0.0) return _NAN;",
        "    return std::pow(a, b);",
        "}",
        "",
        "static inline double _sqrt(double x) { return std::sqrt(std::fabs(x)); }",
        "static inline double _max(double a, double b) { return (b > a) ? b : a; }",
        "static inline double _min(double a, double b) { return (b < a) ? b : a; }",
        "static inline int _truth(double x) { return std::fabs(x) > 1e-5; }",
        "",
        "static inline long long _ix(double x) {",
        "    if (!_finite(x)) return _x176_oob(1);",
        "    long long i = (long long)x;",
        "    if (i < 0 || i >= MEM_SIZE) return _x176_oob(2);",
        "    return i;",
        "}",
        "");

    private static final String MAIN_CPP = String.join("\n",
        "",
        "static inline double _now_us(void) {",
        "    using namespace std::chrono;",
        "    return duration_cast<duration<double, std::micro>>(",
        "               steady_clock::now().time_since_epoch()).count();",
        "}",
        "",
        "int main(int argc, char** argv) {",
        "    if (argc < 4) {",
        "        std::fprintf(stderr, \"usage: %s <in.f64> <out.f64> <frames> [srate] [mem_dump]\\n\", argv[0]);",
        "        return 2;",
        "    }",
        "    const char* in_path = argv[1];",
        "    const char* out_path = argv[2];",
        "    long long n = std::atoll(argv[3]);",
        "    g_srate = (argc > 4) ? std::atof(argv[4]) : 48000.0;",
        "",
        "    std::vector<double> buf((size_t)n * 2);",
        "    FILE* fi = std::fopen(in_path, \"rb\");",
        "    if (!fi) { std::fprintf(stderr, \"FATAL: cannot open %s\\n\", in_path); return 2; }",
        "    size_t got = std::fread(buf.data(), sizeof(double), buf.size(), fi);",
        "    std::fclose(fi);",
        "    if (got != buf.size()) {",
        "        std::fprintf(stderr, \"FATAL: input short read (%zu of %zu)\\n\", got, buf.size());",
        "        return 2;",
        "    }",
        "",
        "    double t0 = _now_us();",
        "    x_init();",
        "    double t_init = (_now_us() - t0) / 1e6;",
        "",
        "    t0 = _now_us();",
        "    for (long long i = 0; i < n; ++i) {",
        "        g_spl0 = buf[(size_t)i * 2];",
        "        g_spl1 = buf[(size_t)i * 2 + 1];",
        "        x_sample();",
        "        buf[(size_t)i * 2] = g_spl0;",
        "        buf[(size_t)i * 2 + 1] = g_spl1;",
        "    }",
        "    double elapsed = _now_us() - t0;",
        "",
        "    FILE* fo = std::fopen(out_path, \"wb\");",
        "    if (!fo) { std::fprintf(stderr, \"FATAL: cannot open %s\\n\", out_path); return 2; }",
        "    std::fwrite(buf.data(), sizeof(double), buf.size(), fo);",
        "    std::fclose(fo);",
        "",
        "    if (argc > 5) {",
        "        FILE* fm = std::fopen(argv[5], \"wb\");",
        "        if (!fm) { std::fprintf(stderr, \"FATAL: cannot open %s\\n\", argv[5]); return 2; }",
        "        std::fwrite(M, sizeof(double), (size_t)MEM_SIZE, fm);",
        "        std::fclose(fm);",
        "    }",
        "",
        "    std::printf(\"{\\\"frames\\\": %lld, \\\"init_s\\\": %.6f, \\\"us\\\": %.3f, \\\"us_per_sample\\\": %.4f, \\\"realtime_x\\\": %.2f}\\n\",",
        "                n, t_init, elapsed, elapsed / (double)n,",
        "                (n / g_srate) / (elapsed / 1e6));",
        "    return 0;",
        "}");

    // ==================================================================
    //  主流程
    // ==================================================================

    /** 可执行程序模式（带 main，用于 PC 对拍）。 */
    public static String translate(String src, int memSize) {
        return translate(src, memSize, false);
    }

    /** 库模式：不给 main，导出一套 C ABI，供 App 装载（无 exec、无临时文件）。 */
    public static String translateLib(String src, int memSize) {
        return translate(src, memSize, true);
    }

    /**
     * 性能档：去掉每次内存访问的越界检查（PC 实测 ~23% 加速）。
     * 代价是脚本写错下标会读到非法地址 —— 只给"信任自己的脚本"用。
     */
    public static String translateLibFast(String src, int memSize) {
        // 只去掉"范围检查"，保留 NaN/Inf 检查：脚本写错下标最危险的形态是
        // 算出 NaN 再强转成整数（未定义），那条守卫不能省。
        return translate(src, memSize, true)
                .replace("    if (i < 0 || i >= MEM_SIZE) return _x176_oob(2);\n", "");
    }

    private static String translate(String src, int memSize, boolean libMode) {
        try {
            return translate0(src, memSize, libMode);
        } catch (StackOverflowError e) {
            // 递归下降在极端输入上会耗尽栈：几千层括号、或一条几万项的表达式链
            // （AST 变成极深的左倾树，后面的折叠/生成同样是递归）。
            // 必须在这里转成受控异常：导入与切脚本两条路径都只处理 EelSyntaxException，
            // 让 StackOverflowError 穿透上去会直接崩掉 UI 线程。
            throw new EelSyntaxException("表达式嵌套过深（超出转译器栈预算），请拆成多条语句");
        }
    }

    private static String translate0(String src, int memSize, boolean libMode) {
        Object[] sec = splitSections(src);
        String initSrc = (String) sec[0];
        int l0 = (Integer) sec[1];
        String sampSrc = (String) sec[2];
        int l1 = (Integer) sec[3];

        Object[] ini = new Parser(tokenize(initSrc, l0)).toplevel();
        Object[] smp = new Parser(tokenize(sampSrc, l1)).toplevel();

        @SuppressWarnings("unchecked") List<Object[]> funcs = (List<Object[]>) ini[0];
        Node initBody = (Node) ini[1];

        @SuppressWarnings("unchecked") List<Object[]> sampleFuncs = (List<Object[]>) smp[0];
        if (!sampleFuncs.isEmpty()) {
            throw new EelSyntaxException("functions may only be declared in the init section");
        }
        Node sampleBody = (Node) smp[1];

        // ---- 优化遍（顺序：折叠 -> 常量传播 -> 再折叠），只求数值等价 ----
        // 没有可折叠的点就整趟跳过，避免无谓的全树重建
        if (hasFoldable(initBody)) initBody = fold(initBody);
        if (hasFoldable(sampleBody)) sampleBody = fold(sampleBody);
        for (Object[] f : funcs) {
            if (hasFoldable((Node) f[3])) f[3] = fold((Node) f[3]);   // 用户函数体只折叠，不做传播
        }
        @SuppressWarnings("unchecked") List<Node> initTop = (List<Node>) initBody.a;
        @SuppressWarnings("unchecked") List<Node> sampTop = (List<Node>) sampleBody.a;
        Map<String, Double> consts = initConstants(initTop, sampTop, funcs);
        if (!consts.isEmpty()) {
            sampleBody = substConst(sampleBody, consts);
            if (hasFoldable(sampleBody)) sampleBody = fold(sampleBody);   // 传播出来的常量再折一次
        }

        List<String> names = new ArrayList<>();
        for (Object[] f : funcs) names.add((String) f[0]);
        Gen g = new Gen(names);

        List<String> bodies = new ArrayList<>();
        for (Object[] f : funcs) {
            @SuppressWarnings("unchecked") List<String> ps = (List<String>) f[1];
            @SuppressWarnings("unchecked") List<String> ls = (List<String>) f[2];
            bodies.add(g.genFunc((String) f[0], ps, ls, (Node) f[3], true));
        }
        g.params = new HashSet<>();
        g.locals = new HashSet<>();
        g.fnprefix = "_top";
        bodies.add(g.genFunc("init", new ArrayList<>(), new ArrayList<>(), initBody, false));
        bodies.add(g.genFunc("sample", new ArrayList<>(), new ArrayList<>(), sampleBody, false));

        List<String> globals = new ArrayList<>(g.globals);
        globals.remove("spl0");
        globals.remove("spl1");
        globals.remove("srate");
        Collections.sort(globals);
        List<String> slots = new ArrayList<>(g.localSlots);
        Collections.sort(slots);

        StringBuilder out = new StringBuilder();
        out.append("// generated by Eel2Cpp.java (runtime transpiler) — do not edit\n");
        if (libMode) {
            // 无头文件：TCC 在设备上无法解析 bionic 的 <math.h>/<stdio.h>，
            // 所以只声明真正会用到的 libc 符号，由宿主（本进程 or TCC）负责解析。
            out.append("/* freestanding: 外部符号由宿主解析 */\n");
            out.append("#ifndef __cplusplus\ntypedef int bool;\n#endif\n");
            out.append("extern void *memset(void *, int, unsigned long);\n");
            out.append("extern double fabs(double);\n");
            out.append("extern double floor(double);\n");
            out.append("extern double fmod(double, double);\n");
            out.append("extern double pow(double, double);\n");
            out.append("extern double sqrt(double);\n");
            out.append("extern double sin(double);\n");
            out.append("extern double cos(double);\n");
            out.append("extern double tan(double);\n");
            out.append("extern double exp(double);\n");
        } else {
            out.append("#include <cstdio>\n#include <cstdlib>\n#include <cmath>\n");
            out.append("#include <cstring>\n");
        }
        if (!libMode) {
            out.append("#include <vector>\n#include <chrono>\n");
        }
        out.append('\n');
        out.append("#define MEM_SIZE ").append(memSize).append('\n');
        out.append("static double M[MEM_SIZE];\n");
        out.append("static double g_spl0 = 0.0, g_spl1 = 0.0, g_srate = 48000.0;\n");
        if (!globals.isEmpty()) {
            out.append("// EEL2 globals\n");
            for (String x : globals) out.append("static double g_").append(x).append(" = 0.0;\n");
        }
        if (!slots.isEmpty()) {
            out.append("// persistent local() slots (probe P01: survive across calls)\n");
            for (String x : slots) out.append("static double ").append(x).append(" = 0.0;\n");
        }
        out.append(PRELUDE);

        for (String body : bodies) {
            int brace = body.indexOf('{');
            out.append(body, 0, brace).append(";\n");
        }
        out.append('\n');
        for (String body : bodies) out.append(body).append('\n');

        if (libMode) {
            // 导出 C ABI：装载后直接调用，不经 exec、不落临时文件。
            // 语义与 Project 一致：start() = 清空全部状态 + 跑一遍 @init。
            out.append("\n#ifdef __cplusplus\nextern \"C\" {\n#endif\n");
            out.append("void x176_engine_start(double sr) {\n");
            out.append("    g_srate = sr;\n");
            out.append("    std::memset(M, 0, sizeof(M));\n");
            for (String gname : globals) {
                out.append("    g_").append(gname).append(" = 0.0;\n");
            }
            for (String sl : slots) {
                out.append("    ").append(sl).append(" = 0.0;\n");
            }
            out.append("    x_init();\n");
            out.append("}\n\n");
            out.append("void x176_engine_process(double* L, double* R, long long n) {\n");
            out.append("    for (long long i = 0; i < n; ++i) {\n");
            out.append("        g_spl0 = L[i];\n");
            out.append("        g_spl1 = R[i];\n");
            out.append("        x_sample();\n");
            out.append("        L[i] = g_spl0;\n");
            out.append("        R[i] = g_spl1;\n");
            out.append("    }\n");
            out.append("}\n\n");
            out.append("long long x176_engine_mem_size(void) { return MEM_SIZE; }\n");
            out.append("double* x176_engine_mem(void) { return M; }\n");
            out.append("const char* x176_engine_version(void) { return \"x176-core-1\"; }\n");
            out.append("int x176_engine_fault(void) { return g_x176_fault; }\n");
            out.append("#ifdef __cplusplus\n}\n#endif\n");
        } else {
            out.append(MAIN_CPP).append('\n');
        }
        // lib 模式产出 C 源码：去掉 std:: 限定（配套上面的 C 头文件）
        return libMode ? out.toString().replace("std::", "") : out.toString();
    }

    public static String translateFile(Path path, int memSize) throws IOException {
        String src = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        if (!src.isEmpty() && src.charAt(0) == '\uFEFF') src = src.substring(1);
        return translate(src, memSize);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: Eel2Cpp <project.txt> <out.cpp> [mem] [--lib]");
            System.exit(2);
        }
        int mem = (args.length > 2 && !args[2].startsWith("--")) ? Integer.parseInt(args[2]) : 700000;
        boolean lib = false, ir = false;
        String irMode = MEM_FULL;
        for (String a : args) {
            if ("--lib".equals(a)) lib = true;
            if ("--ir".equals(a)) ir = true;
            if ("--ir-safe".equals(a)) { ir = true; irMode = MEM_SAFE; }
            if ("--ir-none".equals(a)) { ir = true; irMode = MEM_NONE; }
        }
        Path in = Paths.get(args[0]);
        String srcText = new String(Files.readAllBytes(in), StandardCharsets.UTF_8);
        if (!srcText.isEmpty() && srcText.charAt(0) == '\uFEFF') srcText = srcText.substring(1);
        String cpp = ir ? translateLibIr(srcText, mem, irMode)
                : lib ? translateLib(srcText, mem) : translate(srcText, mem);
        Path outPath = Paths.get(args[1]);
        if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
        Files.write(outPath, cpp.getBytes(StandardCharsets.UTF_8));
        System.out.println("wrote " + args[1] + " (" + cpp.length() + " bytes, "
                + (cpp.split("\n", -1).length) + " lines)");
    }

    // ======================================================================
    // LLVM IR 后端
    //
    // 与 C 后端的关系：同一棵 AST、同一套语义，只是目标换成 LLVM IR 文本。
    // 为什么不接 clang：clang 的库再加 100 MB 级，而 IR 我们自己就能发。
    //
    // 生成策略：变量全用 alloca / 全局变量，循环用 phi —— 即「clang -O0 的形态」，
    // 交给 LLVM 的 default<O2> 做 mem2reg / SROA / GVN，最终代码与 clang -O2 同级。
    // 好处是不必自己实现 SSA 构造与 C 前端的一堆边界情况。
    // ======================================================================

    // 最近一次 IR 转译的诊断数据（dev 通道用；不影响生产路径）
    private static volatile long sLastJavaMs = -1;
    private static volatile int sLastIrKb = -1;
    private static volatile int sLastDeadFns = -1;

    public static long lastJavaMs() { return sLastJavaMs; }
    public static int lastIrKb() { return sLastIrKb; }
    public static int lastDeadFns() { return sLastDeadFns; }

    /** 内存下标检查档：full=有限性+越界；safe=只保留有限性（对齐 TCC fast）；none=完全去检查。 */
    public static final String MEM_FULL = "full";
    public static final String MEM_SAFE = "safe";
    public static final String MEM_NONE = "none";

    /** 显式 full 档（诊断/对拍用）；生产默认档由 ScriptManager.irMemCheck 决定（safe）。 */
    public static String translateLibIr(String src, int memSize) {
        return translateLibIr(src, memSize, MEM_FULL);
    }

    public static String translateLibIr(String src, int memSize, String memCheck) {
        String mode = MEM_SAFE.equals(memCheck) || MEM_NONE.equals(memCheck) ? memCheck : MEM_FULL;
        long t0 = System.nanoTime();
        Object[] sec = splitSections(src);
        Object[] ini = new Parser(tokenize((String) sec[0], (Integer) sec[1])).toplevel();
        Object[] smp = new Parser(tokenize((String) sec[2], (Integer) sec[3])).toplevel();

        @SuppressWarnings("unchecked") List<Object[]> funcs = (List<Object[]>) ini[0];
        Node initBody = (Node) ini[1];
        @SuppressWarnings("unchecked") List<Object[]> sampleFuncs = (List<Object[]>) smp[0];
        if (!sampleFuncs.isEmpty()) {
            throw new EelSyntaxException("functions may only be declared in the init section");
        }
        Node sampleBody = (Node) smp[1];

        if (hasFoldable(initBody)) initBody = fold(initBody);
        if (hasFoldable(sampleBody)) sampleBody = fold(sampleBody);
        for (Object[] f : funcs) if (hasFoldable((Node) f[3])) f[3] = fold((Node) f[3]);

        // 可达性：只发射 x_init/x_sample 真正会调用的函数（死函数既不优化也不出码）。
        Map<String, Set<String>> callGraph = new HashMap<>();
        for (Object[] f : funcs) {
            Set<String> c = new HashSet<>();
            collectCalls((Node) f[3], c);
            callGraph.put((String) f[0], c);
        }
        Set<String> reachInit = reachableFrom(initBody, callGraph);
        Set<String> reachSample = reachableFrom(sampleBody, callGraph);
        Set<String> live = new HashSet<>(reachInit);
        live.addAll(reachSample);
        List<Object[]> liveFuncs = new ArrayList<>(live.size());
        for (Object[] f : funcs) {
            if (live.contains((String) f[0])) liveFuncs.add(f);
        }
        sLastDeadFns = funcs.size() - liveFuncs.size();

        @SuppressWarnings("unchecked") List<Node> initTop = (List<Node>) initBody.a;
        @SuppressWarnings("unchecked") List<Node> sampTop = (List<Node>) sampleBody.a;
        Map<String, Double> consts = initConstants(initTop, sampTop, liveFuncs);
        if (!consts.isEmpty()) {
            sampleBody = substConst(sampleBody, consts);
            if (hasFoldable(sampleBody)) sampleBody = fold(sampleBody);
            // sample-only 函数在 @init 完成后才可能执行，常量已生效；init 也能到达的函数不替换。
            for (Object[] f : liveFuncs) {
                String n = (String) f[0];
                if (!reachSample.contains(n) || reachInit.contains(n)) continue;
                Node body = (Node) f[3];
                f[3] = substConst(body, consts);
                if (hasFoldable((Node) f[3])) f[3] = fold((Node) f[3]);
            }
        }

        List<String> names = new ArrayList<>(liveFuncs.size());
        for (Object[] f : liveFuncs) names.add((String) f[0]);
        String out = new Ir(names, memSize, mode).module(liveFuncs, initBody, sampleBody);
        sLastJavaMs = (System.nanoTime() - t0) / 1_000_000L;
        sLastIrKb = (out.length() + 1023) / 1024;
        return out;
    }

    /** 从一段顶层语句出发，沿用户函数调用图求可达函数集。 */
    private static Set<String> reachableFrom(Node body, Map<String, Set<String>> graph) {
        Set<String> roots = new HashSet<>();
        collectCalls(body, roots);
        Set<String> reach = new HashSet<>();
        Deque<String> stack = new ArrayDeque<>(roots);
        while (!stack.isEmpty()) {
            String n = stack.pop();
            if (!graph.containsKey(n) || !reach.add(n)) continue;
            stack.addAll(graph.get(n));
        }
        return reach;
    }

    private static void collectCalls(Node n, Set<String> out) {
        if (n == null) return;
        switch (n.k) {
            case "call": {
                String name = (String) n.a;
                if (!"loop".equals(name)) out.add(name);
                @SuppressWarnings("unchecked") List<Node> args = (List<Node>) n.b;
                for (Node a : args) collectCalls(a, out);
                return;
            }
            case "bin":
            case "and":
            case "or":
                collectCalls((Node) n.b, out);
                collectCalls((Node) n.c, out);
                return;
            case "tern":
                collectCalls((Node) n.a, out);
                collectCalls((Node) n.b, out);
                collectCalls((Node) n.c, out);
                return;
            case "assign":
                collectCalls((Node) n.b, out);
                collectCalls((Node) n.c, out);
                return;
            case "idx":
                collectCalls((Node) n.a, out);
                collectCalls((Node) n.b, out);
                return;
            case "neg":
            case "not":
                collectCalls((Node) n.a, out);
                return;
            case "seq": {
                @SuppressWarnings("unchecked") List<Node> items = (List<Node>) n.a;
                for (Node it : items) collectCalls(it, out);
                return;
            }
            default:
                return;
        }
    }

    /** EEL2 AST → LLVM IR。语义逐条对应 C 后端：改这里时必须两边一起改。 */
    private static final class Ir {
        final Set<String> userfuncs;
        final int memSize;
        final String memCheck;
        final Set<String> globals = new java.util.TreeSet<>();
        final Set<String> slots = new java.util.TreeSet<>();

        StringBuilder body = new StringBuilder();
        StringBuilder allocas = new StringBuilder();
        int nt, nl;
        Set<String> params = new HashSet<>();
        Set<String> locals = new HashSet<>();
        String fnprefix = "_top";
        String curLabel = "entry";

        Ir(List<String> names, int memSize, String memCheck) {
            userfuncs = new HashSet<>(names);
            this.memSize = memSize;
            this.memCheck = memCheck;
        }

        // ---------------- 基础发射 ----------------
        String t() { return "%t" + (++nt); }
        String L(String p) { return p + (++nl); }
        void e(String s) { body.append("  ").append(s).append('\n'); }
        void al(String s) { allocas.append("  ").append(s).append('\n'); }
        void label(String l) { body.append(l).append(":\n"); curLabel = l; }
        void br(String l) { body.append("  br label %").append(l).append('\n'); }

        /** 双精度字面量用位模式，避免十进制往返误差。手写十六进制：String.format 在大脚本上要跑数千次。 */
        static String d(double v) {
            long b = Double.doubleToRawLongBits(v);
            char[] c = new char[18];
            c[0] = '0';
            c[1] = 'x';
            for (int i = 17; i >= 2; i--) {
                int x = (int) (b & 0xF);
                c[i] = (char) (x < 10 ? '0' + x : 'A' + x - 10);
                b >>>= 4;
            }
            return new String(c);
        }

        String addr(String name) {
            if (params.contains(name)) return "%a_" + name;
            if (locals.contains(name)) {
                String s = "@g_" + fnprefix + "__" + name;
                slots.add("g_" + fnprefix + "__" + name);
                return s;
            }
            globals.add(name);
            return "@g_" + name;
        }

        String loadVar(String name) {
            String x = t();
            e(x + " = load double, ptr " + addr(name));
            return x;
        }

        void storeVar(String name, String v) {
            e("store double " + v + ", ptr " + addr(name));
        }

        String fbin(String op, String a, String b) {
            String r = t();
            e(r + " = " + op + " double " + a + ", " + b);
            return r;
        }

        String call1(String fn, String a) {
            String r = t();
            e(r + " = call double @" + fn + "(double " + a + ")");
            return r;
        }

        String call2(String fn, String a, String b) {
            String r = t();
            e(r + " = call double @" + fn + "(double " + a + ", double " + b + ")");
            return r;
        }

        String gepIndex(String i) {
            String p = t();
            // 与 [memSize x double] + i64 0 形式语义等价，文本更短（parse 成本近似按字节走）。
            e(p + " = getelementptr inbounds double, ptr @M, i64 " + i);
            return p;
        }

        /** 下标：b + o + 1e-5，再经 _ix 做有限性/越界检查（与 C 后端一致）。 */
        String index(Node b, Node o) {
            String vb = expr(b), vo = expr(o);
            String s1 = t();
            e(s1 + " = fadd double " + vb + ", " + vo);
            String s2 = t();
            e(s2 + " = fadd double " + s1 + ", " + d(1e-5));
            String i = t();
            e(i + " = call i64 @_ix(double " + s2 + ")");
            return i;
        }

        /** 比较 → i1；== / != 用 1e-5 容差（C 后端同样）。 */
        String cmpVals(String op, String va, String vb) {
            String r = t();
            switch (op) {
                case "==": {
                    String df = fbin("fsub", va, vb);
                    String ab = t();
                    e(ab + " = call double @llvm.fabs.f64(double " + df + ")");
                    e(r + " = fcmp olt double " + ab + ", " + d(1e-5));
                    return r;
                }
                case "!=": {
                    String df = fbin("fsub", va, vb);
                    String ab = t();
                    e(ab + " = call double @llvm.fabs.f64(double " + df + ")");
                    e(r + " = fcmp oge double " + ab + ", " + d(1e-5));
                    return r;
                }
                case "<": e(r + " = fcmp olt double " + va + ", " + vb); return r;
                case ">": e(r + " = fcmp ogt double " + va + ", " + vb); return r;
                case "<=": e(r + " = fcmp ole double " + va + ", " + vb); return r;
                case ">=": e(r + " = fcmp oge double " + va + ", " + vb); return r;
                default: throw new EelSyntaxException("bad cmp " + op);
            }
        }

        static boolean isCmp(String op) {
            return "==".equals(op) || "!=".equals(op) || "<".equals(op)
                    || ">".equals(op) || "<=".equals(op) || ">=".equals(op);
        }

        String boolToDouble(String i1) {
            String r = t();
            e(r + " = select i1 " + i1 + ", double " + d(1.0) + ", double " + d(0.0));
            return r;
        }

        /** 布尔上下文：比较节点直接给 i1，其余走 _truth（|x| > 1e-5）。 */
        String cond(Node n) {
            if ("bin".equals(n.k)) {
                String op = (String) n.a;
                if (isCmp(op)) return cmpVals(op, expr((Node) n.b), expr((Node) n.c));
                if ("&&".equals(op) || "||".equals(op)) {
                    Node fake = new Node("and".equals(n.k) ? "and" : "or", n.b, n.c);
                    return cond(fake);
                }
            }
            if ("and".equals(n.k) || "or".equals(n.k)) {
                boolean isAnd = "and".equals(n.k);
                String slot = t() + "_bslot";
                al(slot + " = alloca i1");
                String la = cond((Node) n.a);
                String lTake = L("sc"), lSkip = L("sc"), lJoin = L("sc");
                e("br i1 " + la + ", label %" + (isAnd ? lTake : lSkip) + ", label %"
                        + (isAnd ? lSkip : lTake));
                label(lTake);
                String rb = cond((Node) n.b);   // 内部可能再开块，用 alloca 承载结果就不怕
                e("store i1 " + rb + ", ptr " + slot);
                br(lJoin);
                label(lSkip);
                e("store i1 " + (isAnd ? "false" : "true") + ", ptr " + slot);
                br(lJoin);
                label(lJoin);
                String r = t();
                e(r + " = load i1, ptr " + slot);
                return r;
            }
            if ("not".equals(n.k)) {
                String c = cond((Node) n.a);
                String r = t();
                e(r + " = xor i1 " + c + ", true");
                return r;
            }
            String v = expr(n);
            String r = t();
            e(r + " = call i1 @_truth(double " + v + ")");
            return r;
        }

        String expr(Node n) {
            if (n == null) return d(0.0);
            switch (n.k) {
                case "num":
                    return d((Double) n.a);
                case "var":
                    return loadVar((String) n.a);
                case "idx": {
                    String i = index((Node) n.a, (Node) n.b);
                    String p = gepIndex(i);
                    String v = t();
                    e(v + " = load double, ptr " + p);
                    return v;
                }
                case "neg": {
                    String a = expr((Node) n.a);
                    String r = t();
                    e(r + " = fneg double " + a);
                    return r;
                }
                case "not":
                    return boolToDouble(cond(n));
                case "bin": {
                    String op = (String) n.a;
                    if (isCmp(op)) return boolToDouble(cmpVals(op, expr((Node) n.b), expr((Node) n.c)));
                    if ("&&".equals(op) || "||".equals(op)) {
                        return boolToDouble(cond(new Node("and".equals(op) ? "and" : "or", n.b, n.c)));
                    }
                    String a = expr((Node) n.b);
                    String b = expr((Node) n.c);
                    switch (op) {
                        case "+": return fbin("fadd", a, b);
                        case "-": return fbin("fsub", a, b);
                        case "*": return fbin("fmul", a, b);
                        case "/": {
                            boolean litNonZero = "num".equals(((Node) n.c).k)
                                    && ((Double) ((Node) n.c).a) != 0.0
                                    && !((Double) ((Node) n.c).a).isNaN();
                            return litNonZero ? fbin("fdiv", a, b) : call2("_div", a, b);
                        }
                        case "%": return call2("_mod", a, b);
                        case "^": return call2("_pow", a, b);
                        default: throw new EelSyntaxException("bad binop " + op);
                    }
                }
                case "and":
                case "or":
                    return boolToDouble(cond(n));
                case "seq": {
                    @SuppressWarnings("unchecked") List<Node> items = (List<Node>) n.a;
                    if (items.isEmpty()) return d(0.0);
                    for (int k = 0; k < items.size() - 1; k++) stmt(items.get(k));
                    return expr(items.get(items.size() - 1));
                }
                case "tern": {
                    String c = cond((Node) n.a);
                    String slot = t() + "_tslot";
                    al(slot + " = alloca double");
                    String lThen = L("if"), lElse = L("if"), lJoin = L("if");
                    e("br i1 " + c + ", label %" + lThen + ", label %" + lElse);
                    label(lThen);
                    String va = expr((Node) n.b);
                    e("store double " + va + ", ptr " + slot);
                    br(lJoin);
                    label(lElse);
                    String vb = expr(n.c == null ? new Node("num", 0.0) : (Node) n.c);
                    e("store double " + vb + ", ptr " + slot);
                    br(lJoin);
                    label(lJoin);
                    String r = t();
                    e(r + " = load double, ptr " + slot);
                    return r;
                }
                case "assign": {
                    String op = (String) n.a;
                    Node tgt = (Node) n.b;
                    Node rhs = (Node) n.c;
                    if ("var".equals(tgt.k)) {
                        String nm = (String) tgt.a;
                        String v;
                        if ("=".equals(op)) {
                            v = expr(rhs);
                        } else {
                            String cur = loadVar(nm);
                            String rv = expr(rhs);
                            if ("/=".equals(op)) v = call2("_div", cur, rv);
                            else if ("%=".equals(op)) v = call2("_mod", cur, rv);
                            else v = fbin(fop(op), cur, rv);
                        }
                        storeVar(nm, v);
                        return v;
                    }
                    if ("idx".equals(tgt.k)) {
                        String i = index((Node) tgt.a, (Node) tgt.b);
                        String p = gepIndex(i);
                        String rv = expr(rhs);
                        String v;
                        if ("=".equals(op)) {
                            v = rv;
                        } else {
                            String cur = t();
                            e(cur + " = load double, ptr " + p);
                            if ("/=".equals(op)) v = call2("_div", cur, rv);
                            else if ("%=".equals(op)) v = call2("_mod", cur, rv);
                            else v = fbin(fop(op), cur, rv);
                        }
                        e("store double " + v + ", ptr " + p);
                        return v;
                    }
                    throw new EelSyntaxException("bad assignment target");
                }
                case "call": {
                    String name = (String) n.a;
                    @SuppressWarnings("unchecked") List<Node> args = (List<Node>) n.b;
                    int line = (Integer) n.c;
                    if ("loop".equals(name)) {
                        genLoop(args);
                        return d(0.0);
                    }
                    List<String> ss = new ArrayList<>();
                    for (Node a : args) ss.add(expr(a));
                    return callBuiltin(name, ss, line);
                }
                default:
                    throw new EelSyntaxException("unexpected node " + n.k);
            }
        }

        static String fop(String assignOp) {
            switch (assignOp.charAt(0)) {
                case '+': return "fadd";
                case '-': return "fsub";
                case '*': return "fmul";
                default: return "fdiv";
            }
        }

        String callBuiltin(String name, List<String> a, int line) {
            String r;
            switch (name) {
                case "abs": {
                    r = t();
                    e(r + " = call double @llvm.fabs.f64(double " + a.get(0) + ")");
                    return r;
                }
                case "floor": {
                    r = t();
                    e(r + " = call double @llvm.floor.f64(double " + a.get(0) + ")");
                    return r;
                }
                case "sqrt": return call1("_sqrt", a.get(0));
                case "pow": return call2("_pow", a.get(0), a.get(1));
                case "sin": case "cos": case "tan": case "exp":
                    return call1(name, a.get(0));
                case "max":
                case "min": {
                    String c = t();
                    e(c + " = fcmp o" + ("max".equals(name) ? "gt" : "lt") + " double "
                            + a.get(1) + ", " + a.get(0));
                    r = t();
                    e(r + " = select i1 " + c + ", double " + a.get(1) + ", double " + a.get(0));
                    return r;
                }
                default:
                    break;
            }
            if (userfuncs.contains(name)) {
                StringBuilder sb = new StringBuilder("call double @f_" + name + "(");
                for (int k = 0; k < a.size(); k++) {
                    if (k > 0) sb.append(", ");
                    sb.append("double ").append(a.get(k));
                }
                sb.append(')');
                r = t();
                e(r + " = " + sb);
                return r;
            }
            if (UNREGISTERED.contains(name)) {
                throw new EelSyntaxException("line " + line + ": builtin '" + name
                        + "' is not registered (host would treat the file as corrupt)");
            }
            throw new EelSyntaxException("line " + line + ": unknown function '" + name + "'");
        }

        /**
         * loop(cnt, body)：与 C 后端一致 —— 先 +1e-6 再截断，负数当 0。
         *
         * 计数器用 alloca 而不是 phi：循环体里一旦出现嵌套条件（tern / && / ||），回边所在的块
         * 就不再是进入时那个块，写死前驱名的 phi 会变成无效 CFG。JIT 默认不跑校验，会安静地
         * 生成读垃圾值的代码 —— 实测表现就是死循环。alloca 对这种情况免疫。
         */
        void genLoop(List<Node> args) {
            String cnt = expr(args.get(0));
            String c1 = fbin("fadd", cnt, d(1e-6));
            String c2 = t();
            e(c2 + " = fptosi double " + c1 + " to i64");
            String neg = t();
            e(neg + " = icmp slt i64 " + c2 + ", 0");
            String cn = t();
            e(cn + " = select i1 " + neg + ", i64 0, i64 " + c2);

            String slot = t() + "_iv";
            al(slot + " = alloca i64");
            e("store i64 0, ptr " + slot);

            String lCond = L("lp"), lBody = L("lp"), lEnd = L("lp");
            br(lCond);
            label(lCond);
            String v = t();
            e(v + " = load i64, ptr " + slot);
            String cmp = t();
            e(cmp + " = icmp slt i64 " + v + ", " + cn);
            e("br i1 " + cmp + ", label %" + lBody + ", label %" + lEnd);
            label(lBody);
            Node bodyNode = args.size() > 1 ? args.get(1) : new Node("seq", new ArrayList<Node>());
            if ("seq".equals(bodyNode.k)) {
                @SuppressWarnings("unchecked") List<Node> items = (List<Node>) bodyNode.a;
                for (Node it : items) stmt(it);
            } else {
                stmt(bodyNode);
            }
            String v2 = t();
            e(v2 + " = load i64, ptr " + slot);
            String v3 = t();
            e(v3 + " = add i64 " + v2 + ", 1");
            e("store i64 " + v3 + ", ptr " + slot);
            br(lCond);
            label(lEnd);
        }

        void stmt(Node n) {
            if (n == null) return;
            if ("seq".equals(n.k)) {
                @SuppressWarnings("unchecked") List<Node> items = (List<Node>) n.a;
                for (Node it : items) stmt(it);
                return;
            }
            expr(n);
        }

        // ---------------- 函数与模块 ----------------
        String func(String name, List<String> ps, List<String> ls, Node bodyNode, boolean ret) {
            StringBuilder savedBody = body, savedAllocas = allocas;
            Set<String> savedParams = params, savedLocals = locals;
            String savedPrefix = fnprefix;
            String savedCur = curLabel;

            body = new StringBuilder();
            allocas = new StringBuilder();
            params = new HashSet<>(ps);
            locals = new HashSet<>(ls);
            fnprefix = name;
            curLabel = "entry";

            for (int i = 0; i < ps.size(); i++) {
                al("%a_" + ps.get(i) + " = alloca double");
                e("store double %p" + i + ", ptr %a_" + ps.get(i));
            }

            List<Node> items = new ArrayList<>();
            if (bodyNode != null) {
                if ("seq".equals(bodyNode.k)) {
                    @SuppressWarnings("unchecked") List<Node> its = (List<Node>) bodyNode.a;
                    items.addAll(its);
                } else {
                    items.add(bodyNode);
                }
            }
            for (int i = 0; i < items.size() - (ret ? 1 : 0); i++) stmt(items.get(i));
            if (ret) {
                String v = items.isEmpty() ? d(0.0) : expr(items.get(items.size() - 1));
                e("ret double " + v);
            } else {
                e("ret void");
            }

            StringBuilder sb = new StringBuilder();
            sb.append("define ").append(ret ? "double" : "void").append(" @").append(ret ? "f_" : "x_")
                    .append(name).append('(');
            for (int i = 0; i < ps.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append("double %p").append(i);
            }
            sb.append(") {\nentry:\n").append(allocas).append(body).append("}\n\n");

            body = savedBody;
            allocas = savedAllocas;
            params = savedParams;
            locals = savedLocals;
            fnprefix = savedPrefix;
            curLabel = savedCur;
            return sb.toString();
        }

        String module(List<Object[]> funcs, Node initBody, Node sampleBody) {
            List<String> fnTexts = new ArrayList<>();
            for (Object[] f : funcs) {
                @SuppressWarnings("unchecked") List<String> ps = (List<String>) f[1];
                @SuppressWarnings("unchecked") List<String> ls = (List<String>) f[2];
                fnTexts.add(func((String) f[0], ps, ls, (Node) f[3], true));
            }
            fnTexts.add(func("init", new ArrayList<String>(), new ArrayList<String>(), initBody, false));
            fnTexts.add(func("sample", new ArrayList<String>(), new ArrayList<String>(), sampleBody, false));

            StringBuilder sb = new StringBuilder();
            sb.append("; generated by Eel2Cpp (LLVM IR backend)\n");
            sb.append("@M = global [").append(memSize).append(" x double] zeroinitializer\n");
            sb.append("@g_fault = global i32 0\n");
            sb.append("@g_srate = global double ").append(d(48000.0)).append('\n');
            sb.append("@g_spl0 = global double 0.0\n");
            sb.append("@g_spl1 = global double 0.0\n");
            for (String g : globals) {
                if ("spl0".equals(g) || "spl1".equals(g) || "srate".equals(g)) continue;
                sb.append("@g_").append(g).append(" = global double 0.0\n");
            }
            for (String s : slots) sb.append('@').append(s).append(" = global double 0.0\n");
            sb.append('\n').append(prelude(memSize, memCheck)).append('\n');
            for (String f : fnTexts) sb.append(f);
            sb.append(wrappers(memSize));
            return sb.toString();
        }

        String wrappers(int mem) {
            StringBuilder sb = new StringBuilder();
            long bytes = (long) mem * 8;
            sb.append("define void @x176_engine_start(double %sr) {\nentry:\n");
            sb.append("  store double %sr, ptr @g_srate\n");
            sb.append("  store i32 0, ptr @g_fault\n");
            sb.append("  call void @llvm.memset.p0.i64(ptr @M, i8 0, i64 ").append(bytes).append(", i1 false)\n");
            sb.append("  store double 0.0, ptr @g_spl0\n");
            sb.append("  store double 0.0, ptr @g_spl1\n");
            for (String g : globals) {
                if ("spl0".equals(g) || "spl1".equals(g) || "srate".equals(g)) continue;
                sb.append("  store double 0.0, ptr @g_").append(g).append('\n');
            }
            for (String s : slots) sb.append("  store double 0.0, ptr @").append(s).append('\n');
            sb.append("  call void @x_init()\n  ret void\n}\n\n");

            sb.append("define void @x176_engine_process(ptr %L, ptr %R, i64 %n) {\nentry:\n  br label %loop\n");
            sb.append("loop:\n");
            sb.append("  %i = phi i64 [ 0, %entry ], [ %in, %body ]\n");
            sb.append("  %c = icmp slt i64 %i, %n\n");
            sb.append("  br i1 %c, label %body, label %end\n");
            sb.append("body:\n");
            sb.append("  %lp = getelementptr inbounds double, ptr %L, i64 %i\n");
            sb.append("  %lv = load double, ptr %lp\n");
            sb.append("  store double %lv, ptr @g_spl0\n");
            sb.append("  %rp = getelementptr inbounds double, ptr %R, i64 %i\n");
            sb.append("  %rv = load double, ptr %rp\n");
            sb.append("  store double %rv, ptr @g_spl1\n");
            sb.append("  call void @x_sample()\n");
            sb.append("  %lo = load double, ptr @g_spl0\n");
            sb.append("  store double %lo, ptr %lp\n");
            sb.append("  %ro = load double, ptr @g_spl1\n");
            sb.append("  store double %ro, ptr %rp\n");
            sb.append("  %in = add i64 %i, 1\n");
            sb.append("  br label %loop\n");
            sb.append("end:\n  ret void\n}\n\n");

            sb.append("define i64 @x176_engine_mem_size() {\n  ret i64 ").append(mem).append("\n}\n");
            sb.append("define ptr @x176_engine_mem() {\n  ret ptr @M\n}\n");
            sb.append("define i32 @x176_engine_fault() {\n  %f = load i32, ptr @g_fault\n  ret i32 %f\n}\n");
            sb.append("@.ver = private unnamed_addr constant [10 x i8] c\"x176-ir-1\\00\"\n");
            sb.append("define ptr @x176_engine_version() {\n  ret ptr @.ver\n}\n");
            return sb.toString();
        }

        /** 运行时辅助：语义与 C 后端 PRELUDE 逐条对应。 */
        static String prelude(int mem, String mode) {
            String ix;
            if (MEM_NONE.equals(mode)) {
                ix = "define i64 @_ix(double %x) alwaysinline {\n"
                        + "entry:\n"
                        + "  %i = fptosi double %x to i64\n"
                        + "  ret i64 %i\n"
                        + "}";
            } else if (MEM_SAFE.equals(mode)) {
                // 与 translateLibFast 对齐：保留 NaN/Inf 守卫，去掉越界比较。
                ix = "define i64 @_ix(double %x) alwaysinline {\n"
                        + "entry:\n"
                        + "  %d = fsub double %x, %x\n"
                        + "  %fin = fcmp oeq double %d, 0x0000000000000000\n"
                        + "  br i1 %fin, label %ok, label %bad1\n"
                        + "bad1:\n"
                        + "  store i32 1, ptr @g_fault\n"
                        + "  ret i64 0\n"
                        + "ok:\n"
                        + "  %i = fptosi double %x to i64\n"
                        + "  ret i64 %i\n"
                        + "}";
            } else {
                ix = String.join("\n",
                        "define i64 @_ix(double %x) alwaysinline {",
                        "entry:",
                        "  %d = fsub double %x, %x",
                        "  %fin = fcmp oeq double %d, 0x0000000000000000",
                        "  br i1 %fin, label %chk, label %bad1",
                        "bad1:",
                        "  store i32 1, ptr @g_fault",
                        "  ret i64 0",
                        "chk:",
                        "  %i = fptosi double %x to i64",
                        "  %lo = icmp slt i64 %i, 0",
                        "  %hi = icmp sge i64 %i, " + mem,
                        "  %oob = or i1 %lo, %hi",
                        "  br i1 %oob, label %bad2, label %ok",
                        "bad2:",
                        "  store i32 2, ptr @g_fault",
                        "  ret i64 0",
                        "ok:",
                        "  ret i64 %i",
                        "}");
            }
            return String.join("\n",
                "declare double @sin(double)",
                "declare double @cos(double)",
                "declare double @tan(double)",
                "declare double @exp(double)",
                "declare double @pow(double, double)",
                "declare double @fmod(double, double)",
                "declare double @llvm.fabs.f64(double)",
                "declare double @llvm.floor.f64(double)",
                "declare double @llvm.sqrt.f64(double)",
                "declare void @llvm.memset.p0.i64(ptr, i8, i64, i1)",
                "",
                "define double @_div(double %a, double %b) alwaysinline {",
                "entry:",
                "  %z = fcmp oeq double %b, 0x0000000000000000",
                "  br i1 %z, label %zero, label %nz",
                "zero:",
                // 与 C 的 _div 逐条对应：a>0 → +INF；a<0 → -INF；a==0 → NaN。
                // 这里写反过一次（a>0 掉了 NaN），差分模糊测试当场抓到 14/120 不一致。
                "  %gt = fcmp ogt double %a, 0x0000000000000000",
                "  %lt = fcmp olt double %a, 0x0000000000000000",
                "  %nonzero = or i1 %gt, %lt",
                "  %sign = select i1 %lt, double 0xFFF0000000000000, double 0x7FF0000000000000",
                "  %r = select i1 %nonzero, double %sign, double 0x7FF8000000000000",
                "  ret double %r",
                "nz:",
                "  %q = fdiv double %a, %b",
                "  ret double %q",
                "}",
                "",
                "define double @_mod(double %a, double %b) alwaysinline {",
                "entry:",
                "  %z = fcmp oeq double %b, 0x0000000000000000",
                "  br i1 %z, label %zero, label %nz",
                "zero:",
                "  ret double 0x0000000000000000",
                "nz:",
                "  %m = call double @fmod(double %a, double %b)",
                "  %r = call double @llvm.fabs.f64(double %m)",
                "  ret double %r",
                "}",
                "",
                "define double @_pow(double %a, double %b) alwaysinline {",
                "entry:",
                "  %az = fcmp oeq double %a, 0x0000000000000000",
                "  %bl = fcmp olt double %b, 0x0000000000000000",
                "  %bad = and i1 %az, %bl",
                "  br i1 %bad, label %nan, label %ok",
                "nan:",
                "  ret double 0x7FF8000000000000",
                "ok:",
                "  %r = call double @pow(double %a, double %b)",
                "  ret double %r",
                "}",
                "",
                "define double @_sqrt(double %x) alwaysinline {",
                "entry:",
                "  %a = call double @llvm.fabs.f64(double %x)",
                "  %r = call double @llvm.sqrt.f64(double %a)",
                "  ret double %r",
                "}",
                "",
                "define i1 @_truth(double %x) alwaysinline {",
                "entry:",
                "  %a = call double @llvm.fabs.f64(double %x)",
                "  %r = fcmp ogt double %a, 0x3EE4F8B588E368F1",   // 1e-5
                "  ret i1 %r",
                "}",
                "",
                ix);
        }
    }
}
