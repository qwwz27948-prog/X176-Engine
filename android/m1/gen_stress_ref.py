# -*- coding: utf-8 -*-
"""用压力变体（空间总线全开）生成 PC 参考输出，并测 PC 上每样本耗时。

产物直接覆盖 bench/app/assets/sig/*.out.f64 —— 手机端跑同一个压力版引擎后，
与这份参考逐位比对，就能同时验证「总线确实开了」和「数值没跑偏」。
"""
from __future__ import annotations

import ctypes
import json
import os
import sys
import time

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
DLL = os.path.join(os.path.dirname(HERE), 'out', 'gen', 'x176_stress.dll')
VEC = os.path.join(HERE, 'out', 'vectors')
ASSETS = os.path.join(os.path.dirname(HERE), 'bench', 'app', 'assets', 'sig')
SR = 48000


def main():
    if not os.path.exists(DLL):
        print('missing %s' % DLL)
        return 2
    lib = ctypes.CDLL(DLL)
    lib.x176_engine_start.argtypes = [ctypes.c_double]
    lib.x176_engine_start.restype = None
    lib.x176_engine_process.argtypes = [ctypes.POINTER(ctypes.c_double),
                                        ctypes.POINTER(ctypes.c_double),
                                        ctypes.c_longlong]
    lib.x176_engine_process.restype = None

    summary = []
    for name in ['silence', 'impulse', 'sine1k', 'sweep', 'noise', 'stereo']:
        d = np.load(os.path.join(VEC, name + '.npz'))
        inL = np.ascontiguousarray(d['inL'], dtype=np.float64)
        inR = np.ascontiguousarray(d['inR'], dtype=np.float64)
        n = len(inL)

        t0 = time.perf_counter()
        lib.x176_engine_start(SR)
        init_s = time.perf_counter() - t0

        L = inL.copy()
        R = inR.copy()
        pl = L.ctypes.data_as(ctypes.POINTER(ctypes.c_double))
        pr = R.ctypes.data_as(ctypes.POINTER(ctypes.c_double))
        t0 = time.perf_counter()
        lib.x176_engine_process(pl, pr, n)
        wall = time.perf_counter() - t0

        us_per = wall * 1e6 / n
        inter = np.empty(n * 2, dtype=np.float64)
        inter[0::2] = L
        inter[1::2] = R
        inter.tofile(os.path.join(ASSETS, name + '.out.f64'))

        rms = float(np.sqrt(np.mean((L * L + R * R) * 0.5)))
        peak = float(max(np.max(np.abs(L)), np.max(np.abs(R))))
        summary.append((name, init_s, us_per, rms, peak))
        print('%-8s n=%-6d init=%.3fs  %.3f us/样本  rms=%.4f peak=%.4f'
              % (name, n, init_s, us_per, rms, peak))

    print('\n结论：PC 上最差 %.3f us/样本（默认预设为 0.18）' % max(s[2] for s in summary))
    return 0


if __name__ == '__main__':
    sys.exit(main())
