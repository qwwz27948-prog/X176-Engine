package com.x176.engine.eel;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 把 V4 的编辑模型写成受管区配置段。
 *
 * <p>输入 JSON：
 * <pre>
 * {
 *   "nodes": [{"id":1,"mid":1.0,"side":0.0,
 *              "calls":[{"fn":"set_p_eq","args":["TYPE_PEAK_SVF","75","1.8 * PRE_BASS","1.1"]}]}],
 *   "buses": [{"id":0,"calls":[{"fn":"s_bus","args":["1.0","1.0","1.0"]}]}],
 *   "values": [{"line":972,"start":45,"end":48,"v":1.9}]
 * }
 * </pre>
 *
 * <p>安全：函数名必须在解析器白名单内；参数只允许数字 / 枚举 / 四则表达式，
 * 拒绝分号、引号、换行与逗号，防止注入出配置段。
 */
public final class EelConfigWriter {

    /** 枚举槽允许写入的类型名白名单（与 EEL 脚本 TYPE_* 枚举一致）。 */
    private static final java.util.Set<String> ENUMS = new java.util.HashSet<>(
            java.util.Arrays.asList("TYPE_LP", "TYPE_HP", "TYPE_PEAK_SVF",
                    "TYPE_LO_SHELF", "TYPE_HI_SHELF", "TYPE_PEAK_BQ"));

    private EelConfigWriter() {
    }

    /** 只改数字槽（结构不变）。values 的 line/start/end 来自 ParamSchema。 */
    public static String applyValues(String text, JSONArray values) throws Exception {
        if (values == null || values.length() == 0) return text;
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        String[] ls = text.split("\n", -1);
        for (int i = 0; i < ls.length; i++) ls[i] = bare(ls[i]);

        // 按行聚合，行内从右往左改，避免下标漂移
        java.util.Map<Integer, java.util.List<JSONObject>> byLine = new java.util.TreeMap<>();
        for (int i = 0; i < values.length(); i++) {
            JSONObject v = values.optJSONObject(i);
            if (v == null) continue;
            int ln = v.optInt("line", -1);
            int s = v.optInt("start", -1);
            int e = v.optInt("end", -1);
            if (ln < 0 || ln >= ls.length || s < 0 || e <= s || e > ls[ln].length()) {
                throw new Exception("参数坐标越界：line=" + (ln + 1));
            }
            if (!v.has("v") && !v.has("s")) continue;
            byLine.computeIfAbsent(ln, k -> new java.util.ArrayList<>()).add(v);
        }
        int changed = 0;
        for (java.util.Map.Entry<Integer, java.util.List<JSONObject>> en : byLine.entrySet()) {
            java.util.List<JSONObject> ps = en.getValue();
            ps.sort((a, b) -> Integer.compare(b.optInt("start"), a.optInt("start")));
            String line = ls[en.getKey()];
            for (JSONObject v : ps) {
                int s = v.optInt("start");
                int e = v.optInt("end");
                double d = v.optDouble("v", Double.NaN);
                String rep;
                if (!Double.isNaN(d)) {
                    rep = ParamSchema.num(d);
                } else {
                    rep = v.optString("s", "");
                    if (!ENUMS.contains(rep)) continue;
                }
                line = line.substring(0, s) + rep + line.substring(e);
                changed++;
            }
            ls[en.getKey()] = line;
        }
        if (changed == 0) return text;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ls.length; i++) {
            if (i > 0) sb.append(eol);
            sb.append(ls[i]);
        }
        return sb.toString();
    }

    /** 生成受管区配置段（不含 BEGIN/END 标记）。 */
    public static String build(JSONObject model) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("// V4 managed config").append('\n');

        JSONArray nodes = model.optJSONArray("nodes");
        if (nodes != null) {
            for (int i = 0; i < nodes.length(); i++) {
                JSONObject n = nodes.optJSONObject(i);
                if (n == null) continue;
                int id = n.optInt("id", -1);
                if (id < 1 || id > 10) throw new Exception("节点号越界：" + id);
                sb.append("node_begin(").append(id).append(", ")
                        .append(ParamSchema.num(n.optDouble("mid", 1.0))).append(", ")
                        .append(ParamSchema.num(n.optDouble("side", 0.0))).append(");\n");
                JSONArray calls = n.optJSONArray("calls");
                if (calls != null) {
                    for (int k = 0; k < calls.length(); k++) {
                        appendCall(sb, calls.optJSONObject(k), id);
                    }
                }
                sb.append("node_end(").append(id).append(");\n");
            }
        }

        JSONArray buses = model.optJSONArray("buses");
        if (buses != null) {
            for (int i = 0; i < buses.length(); i++) {
                JSONObject b = buses.optJSONObject(i);
                if (b == null) continue;
                int id = b.optInt("id", -1);
                if (id < 0 || id > 7) throw new Exception("总线号越界：" + id);
                JSONArray calls = b.optJSONArray("calls");
                if (calls != null) {
                    for (int k = 0; k < calls.length(); k++) {
                        appendCall(sb, calls.optJSONObject(k), id);
                    }
                }
            }
        }
        return sb.toString();
    }

    /**
     * 生成一条调用。第一参（节点号 / 总线号）由宿主注入，V4 的 args 只放模块自身参数。
     */
    private static void appendCall(StringBuilder sb, JSONObject c, int owner) throws Exception {
        if (c == null) return;
        String fn = c.optString("fn", "");
        if (!EelCallParser.isKnown(fn)) throw new Exception("未知函数：" + fn);
        if (fn.equals("node_begin") || fn.equals("node_end")) return;
        StringBuilder line = new StringBuilder();
        line.append(fn).append('(').append(owner);
        JSONArray args = c.optJSONArray("args");
        int n = args == null ? 0 : args.length();
        for (int i = 0; i < n; i++) {
            String a = args.optString(i, "");
            if (!validArg(a)) throw new Exception("非法参数：" + fn + "[" + i + "]=" + a);
            line.append(", ").append(a.trim());
        }
        line.append(");\n");
        sb.append(line);
    }

    private static boolean validArg(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.isEmpty() || t.length() > 160) return false;
        if (t.indexOf(';') >= 0 || t.indexOf('"') >= 0 || t.indexOf('\'') >= 0
                || t.indexOf(',') >= 0 || t.indexOf('\n') >= 0 || t.indexOf('\r') >= 0) {
            return false;
        }
        int depth = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z') || c == '_'
                    || c == '+' || c == '-' || c == '*' || c == '/'
                    || c == '(' || c == ')' || c == '.' || c == ' ';
            if (!ok) return false;
            if (c == '(') depth++;
            if (c == ')') {
                depth--;
                if (depth < 0) return false;
            }
        }
        return depth == 0;
    }

    private static String bare(String line) {
        int n = line.length();
        return (n > 0 && line.charAt(n - 1) == '\r') ? line.substring(0, n - 1) : line;
    }
}
