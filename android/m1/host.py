# -*- coding: utf-8 -*-
"""M1 参考宿主（PC 侧）—— 在 Python 里执行 EEL2 项目，产出 C++ 宿主必须逐位对齐的基准。

设计要点
--------
1. 执行器复用 `x176_eel_tools`（直接按源码加载 .txt，不复制、不 fork），
   语义与真机探针(P01-P12)同源，避免"两份实现各错各的"。
2. 对外只暴露一个接口类 `EEL2Host`：load / process / state / bench / snapshot。
   C++ 宿主上线后，用它产出的 npz 做逐样本对拍（见 m1.py compare）。
3. 观测能力（这是 M1 的真正价值）：任取采样点导出全部全局量、内存数组切片、
   逐样本轨迹 —— C++ 首版一定会有数值分歧，没有这些就只能瞎猜。

约定（C++ 侧必须一致）
----------------------
- 音频 I/O：`spl0` = 左，`spl1` = 右；写入后由 `@sample` 原地修改。
- 采样率：`srate` 在 `@init` 之前注入（X176 的 init 段用它算系数）。
- 处理顺序：逐样本 设 spl0/spl1 → 调 @sample → 读回 spl0/spl1。
- 内存：`M` 为 float64 一维数组，长度 mem（默认 700000）。
"""
from __future__ import annotations

import hashlib
import os
import sys
import time
from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader

import numpy as np

_HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(_HERE))          # c:\x176
TOOLS_TXT = os.path.join(ROOT, 'tools', 'x176_eel_tools.py')
PROJECT_TXT = os.path.join(ROOT, 'eel', 'X176_Freedom_1_8_41_WarmBody_Maintain.txt')

SR = 48000
HOST_VERSION = 'm1-py-0.1'


class OverrunError(RuntimeError):
    """单样本耗时超预算（模拟安卓侧看门狗）。"""


def load_tools(path: str = TOOLS_TXT):
    """把 .txt 当作 Python 源码模块加载（项目惯例：py 以 txt 交付）。"""
    loader = SourceFileLoader('x176_eel_tools', path)
    spec = spec_from_loader(loader.name, loader)
    mod = module_from_spec(spec)
    sys.modules['x176_eel_tools'] = mod
    loader.exec_module(mod)
    return mod


class EEL2Host:
    """把一个 EEL2 项目文件包装成可反复调用的实时宿主。"""

    def __init__(self, path: str = PROJECT_TXT, srate: int = SR,
                 mem: int = 700000, strict: bool = False, tools_path: str = TOOLS_TXT):
        self.tools = load_tools(tools_path)
        self.path = path
        self.srate = int(srate)
        self.mem_size = int(mem)
        self.strict = bool(strict)
        self.src = self.tools._read(path)
        self.src_sha256 = hashlib.sha256(self.src.encode('utf-8')).hexdigest()
        self.src_lines = self.src.count('\n') + 1
        self.samples_done = 0
        self.ns = None
        self.reset()

    # ---------------- 生命周期 ----------------

    def reset(self):
        """重新跑一遍 @init（等价于真机重新加载文件）。"""
        proj = self.tools.Project(self.path, srate=self.srate,
                                  strict=self.strict, mem=self.mem_size)
        self.ns = proj.ns
        self.samples_done = 0
        return self

    # ---------------- 音频处理 ----------------

    def process(self, left, right):
        """逐样本跑 @sample；返回 (outL, outR) float64。"""
        L = np.asarray(left, dtype=np.float64)
        R = np.asarray(right, dtype=np.float64)
        if L.shape != R.shape:
            raise ValueError('L/R 长度不一致: %s vs %s' % (L.shape, R.shape))
        n = L.size
        oL = np.empty(n, dtype=np.float64)
        oR = np.empty(n, dtype=np.float64)
        ns = self.ns
        f = ns['_sample']
        for i in range(n):
            ns['v_spl0'] = float(L[i])
            ns['v_spl1'] = float(R[i])
            f()
            oL[i] = ns['v_spl0']
            oR[i] = ns['v_spl1']
        self.samples_done += n
        return oL, oR

    def process_traced(self, left, right, symbols, every: int = 1, budget_us=None):
        """逐样本记录指定符号，用于定位 C++ 与 Python 的分歧点。

        返回 (outL, outR, rows)。rows 每行 = [样本号] + [该样本处理后的 symbol 值...]
        """
        L = np.asarray(left, dtype=np.float64)
        R = np.asarray(right, dtype=np.float64)
        n = L.size
        oL = np.empty(n, dtype=np.float64)
        oR = np.empty(n, dtype=np.float64)
        ns = self.ns
        f = ns['_sample']
        keys = ['v_' + s for s in symbols]
        rows = []
        for i in range(n):
            ns['v_spl0'] = float(L[i])
            ns['v_spl1'] = float(R[i])
            t0 = time.perf_counter()
            f()
            if budget_us is not None:
                us = (time.perf_counter() - t0) * 1e6
                if us > budget_us:
                    raise OverrunError('sample %d took %.1f us, budget %.0f us' % (i, us, budget_us))
            oL[i] = ns['v_spl0']
            oR[i] = ns['v_spl1']
            if i % every == 0:
                rows.append([i, oL[i], oR[i]] + [ns.get(k) for k in keys])
        self.samples_done += n
        return oL, oR, rows

    # ---------------- 观测 ----------------

    def get(self, name: str):
        return self.ns.get('v_' + name)

    def globals(self) -> dict:
        """导出全部 EEL2 全局标量（不含宿主注入的 spl0/spl1/srate）。"""
        skip = {'v_spl0', 'v_spl1', 'v_srate'}
        return {k[2:]: v for k, v in self.ns.items()
                if k.startswith('v_') and k not in skip and isinstance(v, (int, float))}

    def funcs(self):
        """列出转译出来的函数名（用于核对 C++ 侧函数表）。"""
        out = [k[2:] for k in self.ns if k.startswith('f_')]
        out += [k for k in ('_init', '_sample') if k in self.ns]
        return sorted(out)

    def mem_view(self, base: int = 0, count: int = 16):
        """读取内存数组 M 的一段（float64）。"""
        return np.asarray(self.ns['M'][base:base + count], dtype=np.float64)

    def mem_checksum(self):
        arr = np.asarray(self.ns['M'], dtype=np.float64)
        return hashlib.sha256(arr.tobytes()).hexdigest()[:16], int(np.count_nonzero(arr))

    def snapshot(self) -> dict:
        """当前全量状态指纹：全局量 + 内存校验和。"""
        chk, nz = self.mem_checksum()
        return {
            'samples_done': self.samples_done,
            'globals': self.globals(),
            'mem_checksum': chk,
            'mem_nonzero': nz,
            'mem_size': self.mem_size,
        }

    # ---------------- 性能 ----------------

    def bench(self, samples: int = 2000, amp: float = 0.25, freq: float = 997.0):
        """跑一段正弦，返回每样本耗时与实时余量。"""
        t = np.arange(samples) / float(self.srate)
        x = amp * np.sin(2.0 * np.pi * freq * t)
        self.reset()
        t0 = time.perf_counter()
        self.process(x, x)
        wall = time.perf_counter() - t0
        per_us = wall * 1e6 / max(1, samples)
        audio_s = samples / float(self.srate)
        return {
            'samples': samples,
            'wall_s': round(wall, 3),
            'per_sample_us': round(per_us, 2),
            'audio_s': round(audio_s, 4),
            'realtime_factor': round(audio_s / wall, 1) if wall > 0 else None,
            'cpu_pct_of_one_core': round(wall / audio_s * 100.0, 1) if audio_s > 0 else None,
        }


# ---------------- 状态对比（C++ 分歧定位用） ----------------

def diff_snapshots(a: dict, b: dict, top: int = 15):
    """比较两次 snapshot，返回差异列表（按绝对差降序）。"""
    diffs = []
    ga, gb = a.get('globals', {}), b.get('globals', {})
    for k in sorted(set(ga) | set(gb)):
        va, vb = ga.get(k), gb.get(k)
        if va is None or vb is None:
            diffs.append((float('inf'), k, va, vb))
        elif va != vb:
            try:
                d = abs(float(va) - float(vb))
            except (TypeError, ValueError):
                d = float('inf')
            diffs.append((d, k, va, vb))
    diffs.sort(key=lambda t: -t[0])
    out = {'global_diffs': diffs[:top], 'mem_same': a.get('mem_checksum') == b.get('mem_checksum')}
    return out


if __name__ == '__main__':
    h = EEL2Host()
    print('source : %s' % os.path.basename(h.path))
    print('sha256 : %s' % h.src_sha256[:16])
    print('lines  : %d' % h.src_lines)
    print('funcs  : %d' % len(h.funcs()))
    print('bench  : %s' % h.bench(500))
