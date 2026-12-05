package com.x176.engine;

import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 往系统「下载」目录写一份文本。
 *
 * <p>为什么不用裸 {@code insert}：MediaStore 每次 insert 都会新建一行，同名文件会被系统
 * 自动改名成 {@code x176_m2_report (1).txt}、{@code (2)}……用户连点三次「保存报告」，
 * 下载里就堆三份分不清的新旧副本。
 *
 * <p>所以先按 DISPLAY_NAME 找已有的那一行，找到就 {@code openOutputStream("wt")} 覆盖
 * （wt = 截断写）。同名文件如果不是本应用建的，覆盖会抛 {@link SecurityException}，
 * 这时才退回「新建一行」，不跟别的应用抢文件。
 */
final class DownloadsIo {

    private DownloadsIo() {
    }

    /** @return 给用户看的一行结果；失败也返回文本，不抛异常 */
    static String save(Context c, String name, String text) {
        if (Build.VERSION.SDK_INT < 29) return "需要 Android 10+";
        Uri existing = find(c, name);
        if (existing != null) {
            try {
                write(c, existing, text);
                return "已覆盖 下载/" + name;
            } catch (SecurityException se) {
                // 同名文件不是本应用的：不覆盖，落成新的一份（老行为）
            } catch (Throwable t) {
                return "保存失败：" + t;
            }
        }
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return "保存失败：insert=null";
            write(c, uri, text);
            return "已保存到 下载/" + name;
        } catch (Throwable t) {
            return "保存失败：" + t;
        }
    }

    private static void write(Context c, Uri uri, String text) throws Exception {
        try (OutputStream os = c.getContentResolver().openOutputStream(uri, "wt")) {
            if (os == null) throw new IllegalStateException("stream=null");
            os.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 在 Downloads 里找同名、且确实位于 Download 目录下的那一行；找不到返回 null。 */
    private static Uri find(Context c, String name) {
        try (Cursor cur = c.getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH},
                MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                new String[]{name},
                MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
            while (cur != null && cur.moveToNext()) {
                String rel = cur.getString(1);
                if (rel == null || rel.startsWith(Environment.DIRECTORY_DOWNLOADS)) {
                    return ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, cur.getLong(0));
                }
            }
        } catch (Throwable ignored) {
            // 查询失败就当作没有：走新建，至少能存下来
        }
        return null;
    }
}
