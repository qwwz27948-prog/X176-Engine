package com.x176.engine;

import android.content.Context;

import com.x176.engine.eel.EelConfigWriter;
import com.x176.engine.eel.ManagedBlock;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * V4 写回事务：备份 → 生成新脚本 → 原子替换 → 重编译 → 失败回滚。
 *
 * <p>编译走 {@link ScriptManager#mountSet} 的真实链路（LLVM 优先、TCC 兜底）。
 * 事务在后台线程执行，UI 通过 {@link #stateJson()} 轮询结果。
 */
final class TuneSession {

    private static volatile boolean busy;
    private static volatile boolean lastOk;
    private static volatile String lastMsg = "";
    private static volatile String lastFile = "";

    private TuneSession() {
    }

    static String stateJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("busy", busy);
            o.put("ok", lastOk);
            o.put("message", lastMsg);
            o.put("file", lastFile);
            return o.toString();
        } catch (Throwable t) {
            return "{\"busy\":false,\"ok\":false,\"message\":\"state error\"}";
        }
    }

    /**
     * @param json {"mode":"values"|"config","values":[...],"model":{...}}
     * @return false 表示已有事务在跑
     */
    static boolean commitAsync(final Context ctx, final File script, final String json) {
        if (busy) return false;
        busy = true;
        lastOk = false;
        lastMsg = "正在写回…";
        lastFile = script == null ? "" : script.getName();
        new Thread(() -> {
            try {
                commit(ctx, script, json);
            } catch (Throwable t) {
                lastOk = false;
                lastMsg = "写回失败：" + t;
            } finally {
                busy = false;
            }
        }, "x176-tune-commit").start();
        return true;
    }

    private static void commit(Context ctx, File script, String json) throws Exception {
        if (script == null || !script.isFile()) throw new Exception("脚本不存在");
        String original = read(script);
        JSONObject o = new JSONObject(json == null ? "{}" : json);
        String mode = o.optString("mode", "values");
        String next;
        if ("config".equals(mode)) {
            String config = EelConfigWriter.build(o.optJSONObject("model"));
            next = ManagedBlock.replace(ManagedBlock.ensure(original), config);
        } else {
            next = EelConfigWriter.applyValues(original, o.optJSONArray("values"));
        }
        if (next.equals(original)) {
            lastOk = true;
            lastMsg = "无改动";
            return;
        }

        File bak = backup(ctx, script, original);
        writeAtomic(script, next);
        lastMsg = "已写入，正在编译…";

        String err = mountAndWait(ctx, script, 60);
        if (err == null) {
            lastMsg = "编译超时，已回滚";
            writeAtomic(script, original);
            mountAndWait(ctx, script, 30);
            lastOk = false;
            return;
        }
        if (!err.isEmpty()) {
            writeAtomic(script, original);
            mountAndWait(ctx, script, 30);
            lastOk = false;
            lastMsg = "编译失败，已回滚：" + err;
            return;
        }
        lastOk = true;
        lastMsg = "已写回并重新编译" + (bak == null ? "" : "（备份 " + bak.getName() + "）");
    }

    /** @return 编译错误（空串=成功），null=超时。 */
    private static String mountAndWait(Context ctx, File script, int seconds) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] err = {"\u0000"};
        String name = script.getName();
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        ScriptManager.mountSet(ctx, Collections.singletonList(script),
                Collections.singletonList(name), () -> {
                    err[0] = ScriptManager.lastError();
                    latch.countDown();
                });
        if (!latch.await(seconds, TimeUnit.SECONDS)) return null;
        return err[0] == null ? "" : err[0];
    }

    private static String read(File f) throws Exception {
        String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        return s;
    }

    private static void writeAtomic(File f, String text) throws Exception {
        File dir = f.getParentFile();
        File tmp = new File(dir, f.getName() + ".x176.tmp");
        try (FileOutputStream os = new FileOutputStream(tmp)) {
            os.write(text.getBytes(StandardCharsets.UTF_8));
            os.getFD().sync();
        }
        try {
            Files.move(tmp.toPath(), f.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Throwable t) {
            if (!tmp.renameTo(f)) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static File backup(Context ctx, File script, String original) {
        try {
            File dir = new File(script.getParentFile(), "x176-backups");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                dir = new File(ctx.getFilesDir(), "x176-backups");
                if (!dir.exists()) dir.mkdirs();
            }
            File f = new File(dir, script.getName() + "."
                    + System.currentTimeMillis() + ".bak");
            try (FileOutputStream os = new FileOutputStream(f)) {
                os.write(original.getBytes(StandardCharsets.UTF_8));
            }
            return f;
        } catch (Throwable t) {
            CaptureService.log("tune backup failed: " + t);
            return null;
        }
    }
}
