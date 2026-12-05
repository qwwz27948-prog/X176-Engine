# -*- coding: utf-8 -*-
"""转译产物的优化实验台。

回答一个问题：**同样这段生成代码，还有多少性能没榨出来？**
分别测：
  1. 基线 -O2
  2. -O3
  3. -O3 -fno-math-errno      （只影响 errno，不改数值）
  4. 上面再加"免越界检查"（把 _ix 换成裸转型）—— 这是纯代码生成层的收益上限

每一步都重算输出并校验是否仍与基线逐位一致，避免"优化换来了错误"。
"""
from __future__ import annotations

import ctypes
import os
import re
import subprocess
import sys
import time

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
SRC_CPP = os.path.join(ROOT, 'out', 'gen', 'x176_stress_lib.cpp')
VEC = os.path.join(HERE, 'out', 'vectors')
ZIG = [sys.executable, '-m', 'ziglang', 'c++']
SR = 48000
SIGNALS = ['silence', 'impulse', 'sine1k', 'sweep', 'noise', 'stereo']

IX_SAFE = re.compile(
    r'static inline long long _ix\(double x\) \{.*?\n\}\n', re.S)
IX_FAST = 'static inline long long _ix(double x) { return (long long)x; }\n'


def make_unchecked(src_path, dst_path):
    with open(src_path, encoding='utf-8') as f:
        s = f.read()
    new, n = IX_SAFE.subn(IX_FAST, s)
    if n != 1:
        raise SystemExit('pattern not found (n=%d)' % n)
    with open(dst_path, 'w', encoding='utf-8') as f:
        f.write(new)


def build(cpp, out, extra):
    cmd = ZIG + ['-shared', '-std=c++17', '-ffp-contract=off', '-w'] + extra + \
          [cpp, '-o', out]
    t0 = time.perf_counter()
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode != 0:
        raise SystemExit('build failed: %s\n%s' % (out, r.stderr[-800:]))
    return time.perf_counter() - t0


def run_dll(dll):
    lib = ctypes.CDLL(dll)
    lib.x176_engine_start.argtypes = [ctypes.c_double]
    lib.x176_engine_start.restype = None
    lib.x176_engine_process.argtypes = [ctypes.POINTER(ctypes.c_double),
                                        ctypes.POINTER(ctypes.c_double),
                                        ctypes.c_longlong]
    lib.x176_engine_process.restype = None

    outs, times = {}, []
    for name in SIGNALS:
        d = np.load(os.path.join(VEC, name + '.npz'))
        L = np.ascontiguousarray(d['inL'], dtype=np.float64).copy()
        R = np.ascontiguousarray(d['inR'], dtype=np.float64).copy()
        n = len(L)
        lib.x176_engine_start(SR)
        # 取三次最小值，压掉调度噪声
        best = 1e18
        for _ in range(3):
            Lc, Rc = L.copy(), R.copy()
            pl = Lc.ctypes.data_as(ctypes.POINTER(ctypes.c_double))
            pr = Rc.ctypes.data_as(ctypes.POINTER(ctypes.c_double))
            t0 = time.perf_counter()
            lib.x176_engine_process(pl, pr, n)
            best = min(best, time.perf_counter() - t0)
        outs[name] = (Lc, Rc, n)
        times.append(best * 1e6 / n)
    return times, outs


def main():
    if not os.path.exists(SRC_CPP):
        print('missing %s' % SRC_CPP)
        return 2

    unchecked = os.path.join(os.path.dirname(SRC_CPP), 'x176_stress_unchecked.cpp')
    make_unchecked(SRC_CPP, unchecked)

    variants = [
        ('O2 baseline', SRC_CPP, ['-O2']),
        ('O3', SRC_CPP, ['-O3']),
        ('O3+no-math-errno', SRC_CPP, ['-O3', '-fno-math-errno']),
        ('O3+errno+no-bounds', unchecked, ['-O3', '-fno-math-errno']),
    ]

    base_out = None
    print('%-22s %-9s %-9s %-8s %s' % ('variant', 'avg us', 'worst us', 'build s', 'bit-exact vs baseline'))
    for label, cpp, flags in variants:
        dll = os.path.join(os.path.dirname(SRC_CPP), 'opt_%s.dll' % re.sub(r'\W+', '_', label))
        bs = build(cpp, dll, flags)
        times, outs = run_dll(dll)
        if base_out is None:
            base_out = outs
            exact = '-'
        else:
            ok = all(np.array_equal(outs[k][0], base_out[k][0]) and
                     np.array_equal(outs[k][1], base_out[k][1]) for k in SIGNALS)
            exact = 'YES' if ok else 'NO'
        print('%-22s %-9.3f %-9.3f %-8.1f %s'
              % (label, sum(times) / len(times), max(times), bs, exact))
    return 0


if __name__ == '__main__':
    sys.exit(main())
