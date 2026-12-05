package com.x176.engine;

import java.util.Locale;

/**
 * 离线自检：只回答一个问题 —— JNI + PCM16 转换 + 引擎 是否与 PC 参考实现逐位一致。
 *
 * 与采集无关（不需要任何权限），所以它能区分两类故障：
 *   PASS  → 引擎与转换都没问题，出问题的一定是采集/播放通路
 *   MISMATCH → 引擎或转换有偏差，与平台无关
 *
 * 参考值由 android/m1/selftest_ref.py 生成（同一份 EEL2 文件 / 同样的 LCG 输入）。
 */
public final class SelfTest {

    public static final int FRAMES = 16384;
    public static final int BLOCK = 256;

    private static final long EXPECT_HASH = 0x2F709164665F6B4EL;
    private static final double EXPECT_PEAK = 0.125213623;
    private static final double EXPECT_RMS = 0.057900617;
    private static final String EXPECT_HEAD =
            "-1826, -170, 1110, -653, 3084, 69, -604, -534, -2968, 3064, -75, -2155, 3166, 494, 1006, 249";

    private static final long FNV_OFFSET = 0xCBF29CE484222325L;
    private static final long FNV_PRIME = 0x100000001B3L;

    /**
     * 设备链路自检：assets/x176.eel → Java 转译成 C → TCC 在设备上编译 → 跑 16384 帧 → 比哈希。
     * 这是"用户导入 EEL2 就能运行"的完整证明：只要这段通过，导入路径就是通的。
     */
    private static String deviceCompileCheck(android.content.Context ctx) {
        StringBuilder sb = new StringBuilder();
        long h = 0;
        try {
            String eel = readAsset(ctx, "x176.eel");
            if (eel.isEmpty()) return "设备链路  跳过（assets/x176.eel 缺失）\n";

            long t0 = System.nanoTime();
            String c = com.x176.engine.eel.Eel2Cpp.translateLib(eel, 700000);
            long t1 = System.nanoTime();

            h = Tcc.load(c);
            long t2 = System.nanoTime();
            if (h == 0) {
                String err = Tcc.lastError();
                return "设备链路  编译失败（tcc_load 返回 0）\n           "
                        + (err.isEmpty() ? "无错误信息" : err.replace('\n', ' ')) + "\n";
            }

            Tcc.start(h, 48000);

            short[] block = new short[BLOCK * 2];
            long sl = 176, sr = 177;
            long hash = FNV_OFFSET;
            for (int b = 0; b < FRAMES / BLOCK; b++) {
                for (int i = 0; i < BLOCK; i++) {
                    sl = (sl * 1103515245L + 12345L) & 0xFFFFFFFFL;
                    sr = (sr * 1103515245L + 12345L) & 0xFFFFFFFFL;
                    block[2 * i] = (short) ((((int) ((sl >>> 16) & 0xFFFF)) - 32768) >> 3);
                    block[2 * i + 1] = (short) ((((int) ((sr >>> 16) & 0xFFFF)) - 32768) >> 3);
                }
                Tcc.process(h, block, BLOCK);
                for (int i = 0; i < BLOCK * 2; i++) {
                    hash ^= (block[i] & 0xFFFF);
                    hash *= FNV_PRIME;
                }
            }
            long t3 = System.nanoTime();
            int fault = Tcc.fault(h);
            boolean pass = hash == EXPECT_HASH;

            sb.append(String.format(Locale.US,
                    "设备链路  %s  hash=0x%016X%n", pass ? "PASS（设备编译逐位一致）" : "MISMATCH", hash));
            sb.append(String.format(Locale.US,
                    "          转译 %.0f ms · 编译 %.0f ms · 运行 %.0f ms · fault=%d%n",
                    (t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6, fault));
        } catch (Throwable t) {
            sb.append("设备链路  异常：").append(t).append('\n');
        } finally {
            if (h != 0) {
                try {
                    Tcc.free(h);
                } catch (Throwable ignored) {
                }
            }
        }
        return sb.toString();
    }

    private static String readAsset(android.content.Context ctx, String name) {
        try (java.io.InputStream is = ctx.getAssets().open(name)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 导入链路自检：用户导入脚本走的就是这条（translateLibFast → Tcc.load → process）。
     * 只有这条 PASS，才说明「导入的 EEL2 真能跑起来」，而不是只有静态转译成功。
     */
    private static String fastPathCheck(android.content.Context ctx) {
        long h = 0;
        try {
            String eel = readAsset(ctx, "x176.eel");
            if (eel.isEmpty()) return "脚本链路  跳过（assets/x176.eel 缺失）\n";

            long t0 = System.nanoTime();
            String c = com.x176.engine.eel.Eel2Cpp.translateLibFast(eel, 700000);
            long t1 = System.nanoTime();
            h = Tcc.load(c);
            long t2 = System.nanoTime();
            if (h == 0) {
                String err = Tcc.lastError();
                return String.format(Locale.US, "脚本链路  编译失败（转译 %.0f ms）%n          %s%n",
                        (t1 - t0) / 1e6, err.isEmpty() ? "无错误信息" : err.replace("\n", " / "));
            }

            Tcc.start(h, 48000);
            short[] block = new short[BLOCK * 2];
            long sl = 176, sr = 177, hash = FNV_OFFSET;
            for (int b = 0; b < FRAMES / BLOCK; b++) {
                for (int i = 0; i < BLOCK; i++) {
                    sl = (sl * 1103515245L + 12345L) & 0xFFFFFFFFL;
                    sr = (sr * 1103515245L + 12345L) & 0xFFFFFFFFL;
                    block[2 * i] = (short) ((((int) ((sl >>> 16) & 0xFFFF)) - 32768) >> 3);
                    block[2 * i + 1] = (short) ((((int) ((sr >>> 16) & 0xFFFF)) - 32768) >> 3);
                }
                Tcc.process(h, block, BLOCK);
                for (int i = 0; i < BLOCK * 2; i++) {
                    hash ^= (block[i] & 0xFFFF);
                    hash *= FNV_PRIME;
                }
            }
            long t3 = System.nanoTime();
            return String.format(Locale.US,
                    "脚本链路  %s%n          转译 %.0f ms · 编译 %.0f ms · 运行 %.0f ms%n",
                    hash == EXPECT_HASH ? "PASS（导入即可运行）" : "MISMATCH",
                    (t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6);
        } catch (Throwable t) {
            return "脚本链路  异常：" + t + "\n";
        } finally {
            if (h != 0) {
                try {
                    Tcc.free(h);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private SelfTest() {
    }

    public static String run(android.content.Context ctx) {
        if (!Dsp.isLoaded()) {
            return "自检     无法进行：原生库未加载\n" + Dsp.loadError();
        }

        StringBuilder sb = new StringBuilder();

        // ---- 1) 片上编译器（TinyCC）：最关键的一段，放最前面，免得被卡片裁掉 ----
        sb.append("编译器    ");
        if (!Tcc.isLoaded()) {
            sb.append("未加载（").append(Tcc.loadError()).append("）\n");
        } else {
            long t = System.nanoTime();
            String r;
            try {
                r = Tcc.selfTest();
            } catch (Throwable e) {
                r = "异常：" + e;
            }
            double ms = (System.nanoTime() - t) / 1e6;
            sb.append(String.format(Locale.US, "%.0f ms  %s%n", ms, r));
            sb.append(deviceCompileCheck(ctx));
            sb.append(fastPathCheck(ctx));
        }

        short[] pcm = new short[FRAMES * 2];
        long sl = 176;
        long sr = 177;
        for (int i = 0; i < FRAMES; i++) {
            sl = (sl * 1103515245L + 12345L) & 0xFFFFFFFFL;
            sr = (sr * 1103515245L + 12345L) & 0xFFFFFFFFL;
            pcm[2 * i] = (short) ((((int) ((sl >>> 16) & 0xFFFF)) - 32768) >> 3);
            pcm[2 * i + 1] = (short) ((((int) ((sr >>> 16) & 0xFFFF)) - 32768) >> 3);
        }

        short[] block = new short[BLOCK * 2];

        Dsp.start(48000);

        long t0 = System.nanoTime();
        for (int off = 0; off < FRAMES; off += BLOCK) {
            System.arraycopy(pcm, off * 2, block, 0, BLOCK * 2);
            Dsp.processPcm(block, BLOCK);
            System.arraycopy(block, 0, pcm, off * 2, BLOCK * 2);
        }
        double us = (System.nanoTime() - t0) / 1000.0 / FRAMES;

        long hash = FNV_OFFSET;
        double peak = 0;
        double sumSq = 0;
        for (int i = 0; i < pcm.length; i++) {
            int v = pcm[i];
            hash ^= (v & 0xFFFF);
            hash *= FNV_PRIME;
            int a = v < 0 ? -v : v;
            if (a > peak) peak = a;
            double d = v / 32768.0;
            sumSq += d * d;
        }
        peak /= 32768.0;
        double rms = Math.sqrt(sumSq / pcm.length);

        boolean pass = hash == EXPECT_HASH;
        sb.append(String.format(Locale.US, "自检      %s%n", pass ? "PASS（与 PC 逐位一致）" : "MISMATCH"));
        sb.append(String.format(Locale.US, "hash      0x%016X%n", hash));
        sb.append(String.format(Locale.US, "期望      0x%016X%n", EXPECT_HASH));
        sb.append(String.format(Locale.US, "峰值      %.6f  (期望 %.6f)%n", peak, EXPECT_PEAK));
        sb.append(String.format(Locale.US, "RMS       %.6f  (期望 %.6f)%n", rms, EXPECT_RMS));
        sb.append(String.format(Locale.US, "耗时      %.3f µs/样本 · %d 帧 × %d 块%n", us, FRAMES, BLOCK));

        StringBuilder head = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            if (i > 0) head.append(", ");
            head.append(pcm[i]);
        }
        sb.append("前 16 值   ").append(head).append('\n');
        sb.append("期望前 16  ").append(EXPECT_HEAD).append('\n');

        // 卡片会裁掉尾部，同时写一份到 logcat，adb 可完整读取
        final String text = sb.toString();
        for (String line : text.split("\n")) {
            android.util.Log.i("X176SelfTest", line);
        }
        return text;
    }
}
