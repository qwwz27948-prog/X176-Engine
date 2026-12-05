package com.x176.engine;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * {@link ScriptFiles} 的纯 JVM 单元测试。
 *
 * 刻意不用 JUnit —— 本项目没有 Gradle，引入测试框架就要引入构建系统。
 * 这里改成自带断言的最小运行器，任何装了 JDK 的机器都能跑：
 *
 * <pre>
 *   python tools/test/run_unit_tests.py
 * </pre>
 *
 * 新增测试类时，只需实现 {@code static void run()} 并由 {@link #main} 调用。
 */
public final class ScriptFilesTest {

    private static int passed = 0;
    private static int failed = 0;

    private ScriptFilesTest() {
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("x176-scriptfiles-").toFile();
        try {
            run(root);
        } finally {
            deleteTree(root);
        }
        System.out.println();
        System.out.println("PASS " + passed + "  FAIL " + failed);
        if (failed > 0) System.exit(1);
    }

    static void run(File root) throws Exception {
        drafts(root);
        reading(root);
        lineCounting();
        meta(root);
    }

    // ------------------------------------------------------------ 草稿

    private static void drafts(File root) throws Exception {
        ScriptFiles.writeDraft(root, "a.eel", "line1\nline2");
        String back = ScriptFiles.readText(ScriptFiles.draftFile(root, "a.eel"));
        check("草稿写入后可读回", "line1\nline2".equals(back));

        check("草稿目录自动创建", new File(root, ScriptFiles.DRAFT_DIR).isDirectory());

        check("草稿删除返回 true", ScriptFiles.deleteDraft(root, "a.eel"));
        check("重复删除返回 false", !ScriptFiles.deleteDraft(root, "a.eel"));

        // 覆盖写
        ScriptFiles.writeDraft(root, "b.eel", "v1");
        ScriptFiles.writeDraft(root, "b.eel", "v2");
        check("草稿覆盖写生效",
                "v2".equals(ScriptFiles.readText(ScriptFiles.draftFile(root, "b.eel"))));
    }

    // ------------------------------------------------------------ 读文本

    private static void reading(File root) throws Exception {
        check("读不存在的文件返回空串",
                "".equals(ScriptFiles.readText(new File(root, "nope.txt"))));
        check("读 null 返回空串", "".equals(ScriptFiles.readText(null)));

        File f = new File(root, "utf8.txt");
        Files.write(f.toPath(), "中文 ABC".getBytes(StandardCharsets.UTF_8));
        check("UTF-8 往返正确", "中文 ABC".equals(ScriptFiles.readText(f)));

        File empty = new File(root, "empty.txt");
        Files.write(empty.toPath(), new byte[0]);
        check("空文件读成空串", "".equals(ScriptFiles.readText(empty)));
    }

    // ------------------------------------------------------------ 行数

    private static void lineCounting() {
        check("空串 0 行", ScriptFiles.lineCount("") == 0);
        check("null 0 行", ScriptFiles.lineCount(null) == 0);
        check("单行 1 行", ScriptFiles.lineCount("a") == 1);
        check("两行 2 行", ScriptFiles.lineCount("a\nb") == 2);
        check("结尾换行计入空行", ScriptFiles.lineCount("a\n") == 2);
        check("三行 3 行", ScriptFiles.lineCount("a\nb\nc") == 3);
    }

    // ------------------------------------------------------------ 元数据

    private static void meta(File root) throws Exception {
        File none = new File(root, "none.meta");
        check("元数据不存在返回 null", ScriptFiles.readMeta(none) == null);
        check("metaName 走 fallback", "fb".equals(ScriptFiles.metaName(none, "fb")));
        check("metaDesc 走 fallback", "fb2".equals(ScriptFiles.metaDesc(none, "fb2")));

        File m = new File(root, "x.meta");
        ScriptFiles.writeMeta(m, "名称", "介绍");
        String[] got = ScriptFiles.readMeta(m);
        check("元数据名称正确", "名称".equals(got[0]));
        check("元数据介绍正确", "介绍".equals(got[1]));
        check("metaName 读文件值", "名称".equals(ScriptFiles.metaName(m, "fb")));
        check("metaDesc 读文件值", "介绍".equals(ScriptFiles.metaDesc(m, "fb")));

        // 只有一行的元数据：desc 应为空串
        File one = new File(root, "one.meta");
        Files.write(one.toPath(), "只有名字".getBytes(StandardCharsets.UTF_8));
        String[] gotOne = ScriptFiles.readMeta(one);
        check("单行元数据名称正确", "只有名字".equals(gotOne[0]));
        check("单行元数据介绍为空", "".equals(gotOne[1]));

        // 空白名字应回落到 fallback
        File blank = new File(root, "blank.meta");
        Files.write(blank.toPath(), "\n说明".getBytes(StandardCharsets.UTF_8));
        check("空名称回落 fallback", "fb".equals(ScriptFiles.metaName(blank, "fb")));
    }

    // ------------------------------------------------------------ 工具

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  PASS  " + name);
        } else {
            failed++;
            System.out.println("  FAIL  " + name);
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteTree(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
