package com.x176.engine;

/**
 * 单生产者 / 单消费者 的 short 环形缓冲（立体声交错）。
 *
 * 用在采集线程与处理线程之间：
 *   · 采集线程只管 read → write，绝不被处理耗时拖住（不会丢帧）
 *   · 处理线程按自己的节奏取块，慢了只是延迟变大，不会欠采
 * 生产端满时丢最旧的（宁可跳一下，也不要让采集线程阻塞）。
 */
final class Ring {

    private final short[] buf;
    private final int mask;
    private volatile long w;
    private volatile long r;

    Ring(int capacityPow2) {
        buf = new short[capacityPow2];
        mask = capacityPow2 - 1;
    }

    int size() {
        return (int) (w - r);
    }

    int capacity() {
        return buf.length;
    }

    void clear() {
        r = w;
    }

    /** 写入 n 个样本，返回实际写入数；空间不足时丢最旧的。 */
    int write(short[] src, int n) {
        if (n <= 0) return 0;
        // 一次写入超过容量：只保留最新的一截（丢掉 src 开头放不下的部分）。
        // 原来的做法是截断 src 的尾部，等于把"最新的"样本丢了，与注释语义相反。
        int off = 0;
        if (n > buf.length) {
            off = n - buf.length;
            n = buf.length;
        }
        long space = buf.length - (w - r);
        if (n > space) {
            r = w - (buf.length - n);   // 丢掉最旧的
        }
        for (int i = 0; i < n; i++) {
            buf[(int) ((w + i) & mask)] = src[off + i];
        }
        w += n;
        return n;
    }

    /** 读出最多 n 个样本，返回实际读到的数。 */
    int read(short[] dst, int n) {
        int avail = (int) (w - r);
        if (n > avail) n = avail;
        for (int i = 0; i < n; i++) {
            dst[i] = buf[(int) ((r + i) & mask)];
        }
        r += n;
        return n;
    }
}
