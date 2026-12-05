# -*- coding: utf-8 -*-
"""M2 自检参考值生成器。

目的：真机上 App 里的「自检」按钮要能回答一个问题——
**JNI + PCM16 转换 + 引擎** 这条新路径是否与 PC 参考实现逐位一致。

为了不依赖 libm 的正弦实现（Java 的 Math.sin 与 Python 的 math.sin 不保证
逐位相同），输入用整数 LCG 生成，两侧完全可复现。

约定（与 SelfTest.java 必须逐字一致）：
  LCG   : s = (s * 1103515245 + 12345) mod 2^32;  u = (s >> 16) & 0xFFFF;  v = (u - 32768) >> 3
          （右移 3 位把电平压到 -4096..4095，避免输出端削波掩盖数值差异）
  输入  : 16384 帧立体声，L 用 seed=176，R 用 seed=177
  处理  : v / 32768.0 进引擎（@sample 逐样本）
  输出  : clamp(x * 32768, -32768, 32767) 后向零截断
  指纹  : FNV-1a 64，按 L,R,L,R 顺序对每个短整型取低 16 位
"""
from __future__ import annotations

import os
import sys

import numpy as np

from host import EEL2Host

FRAMES = 16384
BLOCK = 256

FNV_OFFSET = 0xCBF29CE484222325
FNV_PRIME = 0x100000001B3
MASK64 = 0xFFFFFFFFFFFFFFFF


def lcg_stream(seed: int, n: int) -> np.ndarray:
    out = np.empty(n, dtype=np.int16)
    s = seed & 0xFFFFFFFF
    for i in range(n):
        s = (s * 1103515245 + 12345) & 0xFFFFFFFF
        out[i] = (((s >> 16) & 0xFFFF) - 32768) >> 3
    return out


def quantize(y: np.ndarray) -> np.ndarray:
    v = np.clip(y * 32768.0, -32768.0, 32767.0)
    return v.astype(np.int64).astype(np.int16)  # astype 向零截断


def fnv(shorts: np.ndarray) -> int:
    h = FNV_OFFSET
    for s in shorts:
        h ^= int(s) & 0xFFFF
        h = (h * FNV_PRIME) & MASK64
    return h


def main() -> int:
    proj = os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(
        os.path.abspath(__file__)))), 'eel', 'X176_Freedom_1_8_41_WarmBody_Maintain.txt')
    h = EEL2Host(proj, srate=48000, mem=700000)

    l16 = lcg_stream(176, FRAMES)
    r16 = lcg_stream(177, FRAMES)

    oL, oR = h.process(l16.astype(np.float64) / 32768.0,
                       r16.astype(np.float64) / 32768.0)

    ql = quantize(np.asarray(oL))
    qr = quantize(np.asarray(oR))

    inter = np.empty(FRAMES * 2, dtype=np.int16)
    inter[0::2] = ql
    inter[1::2] = qr

    peak = float(np.max(np.abs(inter)) / 32768.0)
    rms = float(np.sqrt(np.mean((inter / 32768.0) ** 2)))
    hsh = fnv(inter)

    print('FRAMES      = %d' % FRAMES)
    print('EXPECT_HASH = 0x%016XL' % hsh)
    print('EXPECT_PEAK = %.9f' % peak)
    print('EXPECT_RMS  = %.9f' % rms)
    print('first16     = %s' % ', '.join(str(int(x)) for x in inter[:16]))
    return 0


if __name__ == '__main__':
    sys.exit(main())
