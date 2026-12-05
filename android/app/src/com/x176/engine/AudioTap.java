package com.x176.engine;

/**
 * 引擎输出 PCM 的实时旁路：音频线程写、调参台 UI 线程读。
 *
 * <p>单生产者 / 单消费者；写入路径零分配、零锁，只有 enabled 时一次 arraycopy。
 * 环形容量 2 秒（48 kHz 立体声），UI 跟不上时自动跳过最旧数据，不会拖住音频线程。
 */
final class AudioTap {

    static final int SAMPLE_RATE = 48000;
    private static final int CAP = SAMPLE_RATE * 2 * 2;   // 2 秒 × 立体声

    private static final short[] BUF = new short[CAP];
    private static volatile long wr;                       // 累计写入样本数
    private static volatile boolean enabled;

    private AudioTap() {
    }

    static void setEnabled(boolean b) {
        enabled = b;
        if (!b) wr = 0;
    }

    static boolean enabled() {
        return enabled;
    }

    /** 音频线程调用：把处理后的 PCM 复制进旁路环。 */
    static void write(short[] pcm, int n) {
        if (!enabled || pcm == null || n <= 0) return;
        int c = Math.min(n, CAP);
        long base = wr;
        int pos = (int) (base % CAP);
        int first = Math.min(c, CAP - pos);
        System.arraycopy(pcm, 0, BUF, pos, first);
        if (c > first) System.arraycopy(pcm, first, BUF, 0, c - first);
        wr = base + c;
    }

    /**
     * UI 线程调用：读自 cursor 以来的新样本。
     *
     * @param cursor 长度 1 的累计读计数（调用方持有）
     * @return 实际读出的样本数（0 = 暂无新数据）
     */
    static int read(short[] out, long[] cursor) {
        long w = wr;
        long r = cursor[0];
        if (r > w) {                            // setEnabled 复位 wr：读游标重新对齐
            r = w;
            cursor[0] = w;
        }
        if (w - r > CAP) r = w - CAP;          // 落后超过容量：丢弃最旧
        int avail = (int) (w - r);
        if (avail <= 0 || out == null) return 0;
        int n = Math.min(avail, out.length);
        int pos = (int) (r % CAP);
        int first = Math.min(n, CAP - pos);
        System.arraycopy(BUF, pos, out, 0, first);
        if (n > first) System.arraycopy(BUF, 0, out, first, n - first);
        cursor[0] = r + n;
        return n;
    }
}
