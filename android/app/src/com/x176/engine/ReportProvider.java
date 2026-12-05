package com.x176.engine;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 极简 FileProvider：只暴露 cacheDir/reports/ 下的文件给 ACTION_SEND。
 * 不依赖 androidx（本项目没有 Gradle 依赖管理）。
 */
public class ReportProvider extends ContentProvider {

    static final String AUTHORITY = "com.x176.engine.files";

    /** 与 res/xml/file_paths.xml 保持一致；不在表里的目录一律拒绝。 */
    private static final java.util.Set<String> DIRS =
            new java.util.HashSet<>(java.util.Arrays.asList("reports", "snapshots"));

    static Uri uriFor(File f, String dir) {
        return Uri.parse("content://" + AUTHORITY + "/" + dir + "/" + f.getName());
    }

    static Uri uriFor(File f) {
        return Uri.parse("content://" + AUTHORITY + "/" + f.getName());
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        java.util.List<String> segs = uri.getPathSegments();
        String dirName = segs.size() > 1 ? segs.get(0) : "reports";
        String name = segs.get(segs.size() - 1);
        if (name == null || name.contains("/") || name.contains("..")) {
            throw new FileNotFoundException("bad name");
        }
        // 目录名也是 URI 里的可控字段：不白名单化的话
        // content://.../../xxx 会让 new File(cacheDir, "..") 指到应用数据根目录，
        // 把整棵私有目录都暴露给拿到授权的调用方。只允许实际用到的那两个目录。
        if (!DIRS.contains(dirName)) {
            throw new FileNotFoundException("bad dir");
        }
        File dir = new File(getContext().getCacheDir(), dirName);
        return new File(dir, name);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "text/markdown";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String sel, String[] args, String sort) {
        try {
            File f = resolve(uri);
            String[] cols = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            MatrixCursor c = new MatrixCursor(cols);
            c.addRow(new Object[]{f.getName(), f.length()});
            return c;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String sel, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String sel, String[] args) {
        return 0;
    }
}
