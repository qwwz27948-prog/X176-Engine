package com.x176.engine;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 脚本文件的纯 IO 操作：编辑草稿、元数据、文本读写、列表摘要。
 *
 * 刻意不依赖任何 Android API（只用 java.io / java.nio），因此可以直接在 JVM 上
 * 单元测试 —— 见 android/test/ScriptFilesTest.java。
 *
 * 与 {@link ScriptStore} 的分工：
 * <ul>
 *   <li>{@code ScriptStore} —— 脚本目录、源码缓存、导入、编译产物（需要 Context）</li>
 *   <li>{@code ScriptFiles} —— 围绕单个脚本文件的读写小工具（不需要 Context）</li>
 * </ul>
 *
 * 本类承接自 MainActivity 内原有的同名私有方法，行为保持一致：
 * 读失败返回空串而不是抛异常（列表展示场景不希望因为一个坏文件整体崩掉）。
 */
final class ScriptFiles {

    /** 草稿目录名（位于 filesDir 下）。 */
    static final String DRAFT_DIR = "editor-drafts";

    private ScriptFiles() {
    }

    // ---------------------------------------------------------------- 草稿

    static File draftFile(File filesDir, String scriptName) {
        return new File(new File(filesDir, DRAFT_DIR), scriptName + ".draft");
    }

    static void writeDraft(File filesDir, String scriptName, String text) throws Exception {
        File dir = new File(filesDir, DRAFT_DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new Exception("无法创建目录：" + dir);
        }
        try (FileOutputStream out = new FileOutputStream(draftFile(filesDir, scriptName))) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    static boolean deleteDraft(File filesDir, String scriptName) {
        File f = draftFile(filesDir, scriptName);
        return f.isFile() && f.delete();
    }

    // ---------------------------------------------------------------- 读写

    /** 读文本；文件不存在或读取失败返回空串。 */
    static String readText(File f) {
        if (f == null || !f.isFile()) return "";
        try {
            long len = f.length();
            if (len > Integer.MAX_VALUE) return "";
            byte[] b = new byte[(int) len];
            try (FileInputStream in = new FileInputStream(f)) {
                int off = 0;
                while (off < b.length) {
                    int n = in.read(b, off, b.length - off);
                    if (n <= 0) break;
                    off += n;
                }
                return new String(b, 0, off, StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            return "";
        }
    }

    static int lineCount(String s) {
        return s == null || s.isEmpty() ? 0 : s.split("\n", -1).length;
    }

    /** 列表项副标题：行数 + 体积。 */
    static String summary(File f) {
        int lines = lineCount(readText(f));
        return "· " + lines + " 行 · " + Math.max(1, (f.length() + 1023) / 1024) + " KB";
    }

    // ---------------------------------------------------------------- 元数据

    /**
     * 元数据文件固定两行：名称 / 介绍。
     *
     * @return null 表示文件不存在；存在但只有一行时 desc 为空串
     */
    static String[] readMeta(File metaFile) {
        if (metaFile == null || !metaFile.isFile()) return null;
        String s = readText(metaFile);
        String[] out = {"", ""};
        int i = s.indexOf('\n');
        if (i < 0) {
            out[0] = s.trim();
            return out;
        }
        out[0] = s.substring(0, i).trim();
        out[1] = s.substring(i + 1).trim();
        return out;
    }

    static String metaName(File metaFile, String fallback) {
        String[] m = readMeta(metaFile);
        return m != null && !m[0].isEmpty() ? m[0] : fallback;
    }

    static String metaDesc(File metaFile, String fallback) {
        String[] m = readMeta(metaFile);
        return m != null && !m[1].isEmpty() ? m[1] : fallback;
    }

    static void writeMeta(File metaFile, String name, String desc) throws Exception {
        File dir = metaFile.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new Exception("无法创建目录：" + dir);
        }
        try (FileOutputStream out = new FileOutputStream(metaFile)) {
            out.write((name + "\n" + desc + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 没有 .meta 时显示的默认介绍。 */
    static String defaultDesc(File f) {
        long kb = Math.max(1, (f.length() + 1023) / 1024);
        return "EEL2 脚本 · " + kb + " KB";
    }
}
