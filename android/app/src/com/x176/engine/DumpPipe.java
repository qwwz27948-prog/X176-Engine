package com.x176.engine;

import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.nio.charset.StandardCharsets;

/**
 * 以裸 binder 事务读取系统服务的 dump 文本。
 *
 * <p>等价于 shell 的 {@code dumpsys audio}，但运行期不需要 Shizuku：
 * 只要本应用被授予 {@code android.permission.DUMP}（一次性，由 Shizuku 或 ADB 写进
 * packages.xml），audioserver 的权限校验就会放行。
 *
 * <p>事务格式与 {@code IBinder.dumpAsync} 完全一致：
 * <pre>
 *   data.writeFileDescriptor(pipeWrite);
 *   data.writeStringArray(args);
 *   binder.transact(DUMP_TRANSACTION, data, reply, FLAG_ONEWAY);
 * </pre>
 *
 * <p>读取端必须用非阻塞 + 硬超时：Linux 上关闭一个被阻塞读的 fd 并不会唤醒读线程，
 * 直接 {@code InputStream.read} 超时会把线程永久挂住。
 */
final class DumpPipe {

    /** {@code IBinder.DUMP_TRANSACTION} = '_DMP'；该常量在 SDK 中不可见，故写死。 */
    private static final int DUMP_TRANSACTION = 0x5f444d50;

    private static final int MAX_BYTES = 512 * 1024;
    private static final int POLL_SLEEP_MS = 2;

    private DumpPipe() {
    }

    static String dump(String service, int timeoutMs) throws Exception {
        IBinder binder = NativeBinder.getService(service);
        if (binder == null) throw new IllegalStateException("service not found: " + service);

        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeFileDescriptor(pipe[1].getFileDescriptor());
            data.writeStringArray(new String[0]);
            binder.transact(DUMP_TRANSACTION, data, reply, IBinder.FLAG_ONEWAY);
        } finally {
            data.recycle();
            reply.recycle();
            // 关键：本进程必须关掉写端，否则服务端写完后读端永远等不到 EOF。
            try {
                pipe[1].close();
            } catch (Throwable ignored) {
            }
        }

        final FileDescriptor file = pipe[0].getFileDescriptor();
        final ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
        final long deadline = SystemClock.uptimeMillis() + Math.max(50, timeoutMs);
        try {
            int flags = Os.fcntlInt(file, OsConstants.F_GETFL, 0);
            Os.fcntlInt(file, OsConstants.F_SETFL, flags | OsConstants.O_NONBLOCK);
            byte[] buf = new byte[8192];
            while (SystemClock.uptimeMillis() < deadline && out.size() < MAX_BYTES) {
                int n;
                try {
                    n = Os.read(file, buf, 0, buf.length);
                } catch (ErrnoException e) {
                    if (e.errno == OsConstants.EAGAIN) {
                        SystemClock.sleep(POLL_SLEEP_MS);
                        continue;
                    }
                    throw e;
                }
                if (n <= 0) break;          // EOF
                out.write(buf, 0, n);
            }
        } finally {
            try {
                pipe[0].close();
            } catch (Throwable ignored) {
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
