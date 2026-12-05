# -*- coding: utf-8 -*-
"""用 ctypes 直接调 lib 模式的 C ABI，验证 ABI 与数值都正确（上手机前的本地关）。

这就是 App 里将要走的同一条路径：start(sr) -> process(L, R, n)。
"""
from __future__ import annotations

import ctypes
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
DLL = os.path.join(os.path.dirname(HERE), 'out', 'gen', 'x176_lib.dll')
VEC = os.path.join(HERE, 'out', 'vectors')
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
    lib.x176_engine_mem_size.restype = ctypes.c_longlong
    lib.x176_engine_version.restype = ctypes.c_char_p

    print('version : %s' % lib.x176_engine_version().decode())
    print('mem_size: %d' % lib.x176_engine_mem_size())

    rc = 0
    names = ['silence', 'impulse', 'sine1k', 'sweep', 'noise', 'stereo']
    for name in names:
        d = np.load(os.path.join(VEC, name + '.npz'))
        inL = np.ascontiguousarray(d['inL'], dtype=np.float64)
        inR = np.ascontiguousarray(d['inR'], dtype=np.float64)
        refL = np.asarray(d['outL'], dtype=np.float64)
        refR = np.asarray(d['outR'], dtype=np.float64)
        n = len(inL)

        lib.x176_engine_start(SR)

        L = inL.copy()
        R = inR.copy()
        pl = L.ctypes.data_as(ctypes.POINTER(ctypes.c_double))
        pr = R.ctypes.data_as(ctypes.POINTER(ctypes.c_double))
        lib.x176_engine_process(pl, pr, n)

        okL = np.array_equal(L, refL)
        okR = np.array_equal(R, refR)
        maxd = max(float(np.max(np.abs(L - refL))), float(np.max(np.abs(R - refR))))
        status = 'BIT-EXACT' if (okL and okR) else 'DIFF'
        if not (okL and okR):
            rc = 1
        print('%-8s n=%-6d %-10s max_diff=%.3g' % (name, n, status, maxd))
    return rc


if __name__ == '__main__':
    sys.exit(main())
