package com.x176.engine;

import android.content.Context;
import android.net.Uri;

import com.x176.engine.eel.Eel2Cpp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 用户脚本导入。
 *
 * 关键决定：**不需要用户声明语法**。
 *   · EEL2 有结构性标记（@init / @sample），可以自检
 *   · 转译器本身就只认 EEL2，声明成别的也不会让它多认一种
 * 所以导入时只做「检测 → 告诉用户这是什么 → 能转就转，不能转就说清为什么」。
 *
 * 当前界限：能在设备上转译成 C 并落盘，但**还不能执行** ——
 * 执行需要片上编译器（TCC），那是下一阶段的里程碑。
 */
final class ScriptStore {

    static final int MEM_SIZE = 700000;

    private ScriptStore() {
    }

    static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "scripts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    // ==================================================================
    //  增量编译缓存：.eel -> .c（源码没变就不重复转译）
    // ==================================================================

    /**
     * Eel2Cpp.translateLibFast 里被删掉的那一行。
     * 产物里有这行 = 安全档（带每次访存的范围检查）；没有 = 性能档。
     */
    private static final String RANGE_CHECK = "if (i < 0 || i >= MEM_SIZE) return _x176_oob(2);";
    /**
     * 缓存产物首行指纹：{@code //x176-src2:<源码 sha256 前 16 位>}。
     * 只比 mtime 是不够的——替换脚本时若保留了原 mtime（复制/解压/某些编辑器），
     * 就会拿旧产物编出「新名字、旧行为」，而且完全静默。
     *
     * <p>v2 后缀是**转译器版本位**：转译器语义修过（例如 {@code _div} 的 NaN/+INF 判定）之后，
     * 源码没变但期望的 C 变了；不换前缀就会一直复用错产物。改前缀 = 旧产物一次性重转。
     */
    static final String CACHE_HDR = "//x176-src2:";
    /**
     * LLVM IR 缓存指纹：{@code //x176-ir2:<源码 sha256 前 16 位>}。
     * 后缀是 IR 生成器版本位：裁剪死代码/常量传播等改动后必须换前缀，旧 .ll 一次性重转。
     */
    static final String IR_HDR = "//x176-ir3:";
    /** 源码内容指纹；读不了返回空串（等价于「别用缓存」）。 */
    static String srcFingerprint(File eel) {
        try {
            byte[] b = java.nio.file.Files.readAllBytes(eel.toPath());
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(b);
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format(java.util.Locale.US, "%02x", d[i]));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 与 .eel 同目录、同名的 .c 路径。 */
    static File siblingC(File eel) {
        if (eel == null) return null;
        String n = eel.getName();
        if (n.endsWith(".eel")) n = n.substring(0, n.length() - 4);
        File d = eel.getAbsoluteFile().getParentFile();
        return new File(d, n + ".c");
    }

    /**
     * 复用已转译好的同名 .c。
     *
     * <p>命中条件（全部满足）：文件存在、长度 &gt; 0、修改时间晚于 .eel、内容看着完整；
     * 另外性能档（{@code needFast}）还要求产物里没有内存范围检查。
     * 不满足就返回 null，调用方照旧转译（0 字节 / 截断 / 旧版产物都会走到这里）。
     *
     * @param needFast true = 给脚本运行时（TCC）用，只接受性能档产物
     */
    static String cachedC(File eel, boolean needFast) {
        if (eel == null || !eel.isFile()) return null;
        File cf = siblingC(eel);
        if (cf == null || !cf.isFile() || cf.length() <= 0) return null;   // 没有产物，或 0 字节
        if (cf.lastModified() <= eel.lastModified()) return null;          // 源码比产物新 -> 必须重转
        String raw;
        try {
            raw = new String(java.nio.file.Files.readAllBytes(cf.toPath()), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
        // 先验指纹（内容），再验产物本身
        if (!raw.startsWith(CACHE_HDR)) return null;                       // 没有指纹的旧产物：重转一次
        int nl = raw.indexOf('\n');
        if (nl < 0) return null;
        String fp = raw.substring(CACHE_HDR.length(), nl).trim();
        if (fp.isEmpty() || !fp.equals(srcFingerprint(eel))) return null;   // 源码内容变了：必须重转
        String c = raw.substring(nl + 1);                                  // 对外仍返回纯 C 产物
        if (!looksIntact(c)) return null;                                  // 明显损坏
        if (needFast && c.contains(RANGE_CHECK)) return null;              // 还是安全档产物
        return c;
    }

    /** 转译产物落盘（带源码指纹），并把修改时间拉到比 .eel 新。 */
    static void saveC(File eel, String c) {
        File cf = siblingC(eel);
        if (cf == null || c == null || c.isEmpty()) return;
        try {
            String fp = srcFingerprint(eel);
            write(cf, fp.isEmpty() ? c : CACHE_HDR + fp + "\n" + c);
            if (cf.lastModified() <= eel.lastModified()) {
                // 只补 1 ms。以前补 1000 ms 会把产物时间戳推到未来，于是「紧接着写回源码」
                // 得到的 .eel 仍然比 .c 旧 -> cachedC 判定命中旧产物（表现为调参保存后不生效）。
                // 文件系统粒度粗时这一步最多也只是判定失败，退化成重新转译，不会用错产物。
                cf.setLastModified(eel.lastModified() + 1L);
            }
        } catch (Throwable ignored) {
            // 缓存写失败不影响本次编译：C 源码已经在内存里
        }
    }

    /** 丢弃缓存产物（产物编译不过时用，下次会重转）。 */
    static void dropC(File eel) {
        File cf = siblingC(eel);
        if (cf != null && cf.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            cf.delete();
        }
    }

    // ==================================================================
    //  LLVM IR 缓存：.eel -> .ll（源码没变就不重复跑 Java 转译）
    // ==================================================================

    /** 与 .eel 同目录、同名的 .ll 路径。 */
    static File siblingIr(File eel) {
        if (eel == null) return null;
        String n = eel.getName();
        if (n.endsWith(".eel")) n = n.substring(0, n.length() - 4);
        File d = eel.getAbsoluteFile().getParentFile();
        return new File(d, n + ".ll");
    }

    /** 复用已生成的 IR；模式/指纹/完整性任一不符返回 null。 */
    static String cachedIr(File eel, String mode) {
        if (eel == null || !eel.isFile()) return null;
        File lf = siblingIr(eel);
        if (lf == null || !lf.isFile() || lf.length() <= 0) return null;
        if (lf.lastModified() <= eel.lastModified()) return null;
        String raw;
        try {
            raw = new String(java.nio.file.Files.readAllBytes(lf.toPath()), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
        if (!raw.startsWith(IR_HDR)) return null;
        int nl = raw.indexOf('\n');
        if (nl < 0) return null;
        String meta = raw.substring(IR_HDR.length(), nl).trim();
        int c = meta.indexOf(':');
        if (c <= 0) return null;
        if (!meta.substring(0, c).equals(mode)) return null;
        String fp = meta.substring(c + 1);
        if (fp.isEmpty() || !fp.equals(srcFingerprint(eel))) return null;
        String ir = raw.substring(nl + 1);
        if (!looksLikeIr(ir)) return null;
        return ir;
    }

    /** IR 落盘（带模式 + 源码指纹），并把 mtime 拉到比 .eel 新。 */
    static void saveIr(File eel, String ir, String mode) {
        File lf = siblingIr(eel);
        if (lf == null || ir == null || ir.isEmpty()) return;
        try {
            String fp = srcFingerprint(eel);
            write(lf, fp.isEmpty() ? ir : IR_HDR + mode + ":" + fp + "\n" + ir);
            if (lf.lastModified() <= eel.lastModified()) {
                lf.setLastModified(eel.lastModified() + 1L);
            }
        } catch (Throwable ignored) {
            // 缓存写失败不影响本次编译
        }
    }

    /** 粗判 IR 是否完整：两个 ABI 入口都在，且不是空壳。 */
    private static boolean looksLikeIr(String ir) {
        return ir.length() > 256
                && ir.contains("@x176_engine_start")
                && ir.contains("@x176_engine_process");
    }

    /** 粗判转译产物是否完整：导出符号齐、花括号配平。 */
    private static boolean looksIntact(String c) {
        if (c.length() < 256) return false;
        if (!c.contains("x176_engine_start") || !c.contains("x176_engine_process")) return false;
        int d = 0;
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            if (ch == '{') {
                d++;
            } else if (ch == '}') {
                d--;
                if (d < 0) return false;
            }
        }
        return d == 0;
    }

    static String importFrom(Context ctx, Uri uri) {
        return importFrom(ctx, uri, 0);
    }

    /**
     * @param profile 0 = 即时编译（TCC，设备内）；1 = 预编译 .so（电脑 clang -O3，运行最快）
     */
    static String importFrom(Context ctx, Uri uri, int profile) {
        StringBuilder sb = new StringBuilder();
        try {
            String src = readAll(ctx, uri);
            if (src.isEmpty()) return "导入失败：文件是空的";
            if (!src.isEmpty() && src.charAt(0) == '\uFEFF') src = src.substring(1);

            String kind = detect(src);
            sb.append("检测语法：").append(kind).append('\n');
            sb.append("字节数　：").append(src.length()).append('\n');

            if (!"EEL2".equals(kind)) {
                sb.append("\n暂不支持该语法。\n");
                sb.append("目前的转译器只认 EEL2（@init / @sample 两段式）。");
                sb.append("C/C++ 需要在设备上编译，属于 TCC 阶段的工作。\n");
                return sb.toString();
            }

            long t0 = System.nanoTime();
            String c;
            try {
                c = Eel2Cpp.translateLib(src, MEM_SIZE);
            } catch (Eel2Cpp.EelSyntaxException e) {
                return sb.append("\n转译失败：").append(e.getMessage()).append('\n').toString();
            }
            double ms = (System.nanoTime() - t0) / 1e6;

            int lines = c.split("\n", -1).length;
            sb.append("转译　　：成功（").append(String.format(Locale.US, "%.0f", ms))
                    .append(" ms，").append(lines).append(" 行 C99）\n");

            String base = safeName(displayName(ctx, uri));
            File eel = new File(dir(ctx), base + ".eel");
            int dup = 1;
            while (eel.exists()) {
                base = safeName(displayName(ctx, uri)) + "-" + (dup++);
                eel = new File(dir(ctx), base + ".eel");
            }
            File cFile = new File(dir(ctx), base + ".c");
            write(eel, src);
            write(cFile, c);
            sb.append("已保存　：").append(eel.getName()).append(" / ").append(cFile.getName()).append('\n');

            if (profile == 0) {
                // 立刻排队切换到新脚本（后台编译，块边界生效）
                ScriptManager.selectEel(ctx, base, eel);
                ctx.getSharedPreferences("x176", Context.MODE_PRIVATE).edit()
                        .putInt("script", 2)
                        .putString("mount", base)
                        .putString("script_file", base)
                        .putString("script_name", base)
                        .apply();
                sb.append("当前脚本：已设为 ").append(base).append("（后台编译中）\n");
            }

            if (profile != 0) {
                sb.append("档位　　：预编译 .so（需在电脑上用 clang -O3 生成后导入）\n");
            }
            sb.append("\n脚本已加入列表：可在「更换脚本」里单击切换、长按编辑源码。\n");
        } catch (Throwable t) {
            sb.append("导入异常：").append(t);
        }
        return sb.toString();
    }

    /** EEL2 靠结构性标记识别；C/C++ 靠预处理/函数签名；都不像就报未知。 */
    static String detect(String src) {
        String s = src.toLowerCase(Locale.US);
        boolean init = s.contains("@init");
        boolean sample = s.contains("@sample");
        if (init && sample) return "EEL2";
        if (init || s.contains("@block")) return "EEL2（缺 @sample，可能不可用）";
        if (s.contains("#include") || s.contains("int main(") || s.contains("void process(")) {
            return "C/C++";
        }
        return "未知";
    }

    /** 取用户看到的原始文件名（去掉扩展名），作为脚本的显示名与文件名前缀。 */
    static String displayName(Context ctx, Uri uri) {
        String name = null;
        try (android.database.Cursor c = ctx.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Throwable ignored) {
        }
        if (name == null) {
            name = uri.getLastPathSegment();
        }
        if (name == null || name.isEmpty()) name = "script";
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        if (name.toLowerCase(Locale.US).endsWith(".eel")) {
            name = name.substring(0, name.length() - 4);
        }
        return name;
    }

    /** 文件名安全化：只保留可打印字符，替换路径分隔符与控制字符。 */
    static String safeName(String raw) {
        if (raw == null) return "script";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?'
                    || ch == '"' || ch == '<' || ch == '>' || ch == '|') {
                sb.append('_');
            } else {
                sb.append(ch);
            }
        }
        String s = sb.toString().trim();
        if (s.isEmpty()) return "script";
        if (s.length() > 60) s = s.substring(0, 60).trim();
        return s;
    }

    private static String readAll(Context ctx, Uri uri) throws Exception {
        try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
            if (is == null) throw new IllegalStateException("打不开该文件");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bos.size() < 4 * 1024 * 1024 && (n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void write(File f, String s) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 编辑器保存：覆盖写脚本文件。 */
    static void writeText(File f, String s) throws Exception {
        write(f, s);
    }

    /** 编辑后重新转译：更新同名 .c，返回一行结果描述。 */
    static String rebuild(Context ctx, File eel) throws Exception {
        return rebuild(ctx, eel, false);
    }

    /**
     * @param force true = 跳过缓存强制重转（源码刚被本进程改写时用：
     *              时间戳判据在「保存紧接着上一次编译」的窗口里会误判成命旧产物）
     */
    static String rebuild(Context ctx, File eel, boolean force) throws Exception {
        // 增量缓存：同名 .c 比 .eel 新且完整 -> 直接复用，不再转译
        if (!force) {
            String cached = cachedC(eel, true);
            if (cached != null) {
                return "复用已有转译产物：" + cached.split("\n", -1).length + " 行 C99 · 未重新转译";
            }
        }
        String src = new String(java.nio.file.Files.readAllBytes(eel.toPath()),
                StandardCharsets.UTF_8);
        if (!src.isEmpty() && src.charAt(0) == '\uFEFF') src = src.substring(1);
        long t0 = System.nanoTime();
        String c;
        try {
            c = Eel2Cpp.translateLibFast(src, MEM_SIZE);
        } catch (Eel2Cpp.EelSyntaxException e) {
            throw new IllegalStateException("转译失败：" + e.getMessage());
        }
        int lines = c.split("\n", -1).length;
        // 必须走 saveC：它写「指纹头 + 产物」并把 mtime 拉到比 .eel 新。
        // 以前这里直接 write()，产物没有指纹 -> cachedC 永远判定未命中 ->
        // 编辑器保存后每次挂载都重新转译（237 KB 脚本每次多 1–2 秒）。
        saveC(eel, c);
        return "已重新转译：" + lines + " 行 C99 · "
                + String.format(Locale.US, "%.0f", (System.nanoTime() - t0) / 1e6) + " ms";
    }
}
