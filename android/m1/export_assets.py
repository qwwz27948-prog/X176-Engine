# -*- coding: utf-8 -*-
"""把基准 npz 导出成裸 float64 数组，供 App 内读取（避免在 Java 里解析 npz）。

产物（每个信号两个文件，交织 L/R）：
    <out>/<name>.in.f64    输入
    <out>/<name>.out.f64   PC 参考输出
"""
from __future__ import annotations

import json
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
VEC = os.path.join(HERE, 'out', 'vectors')
DEFAULT_OUT = os.path.join(os.path.dirname(HERE), 'bench', 'app', 'assets', 'sig')


def main():
    out_dir = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_OUT
    os.makedirs(out_dir, exist_ok=True)

    with open(os.path.join(VEC, 'manifest.json'), encoding='utf-8') as f:
        manifest = json.load(f)

    index = {'srate': manifest['srate'], 'src_sha256': manifest['src_sha256'], 'signals': []}
    for name, meta in manifest['signals'].items():
        d = np.load(os.path.join(VEC, name + '.npz'))
        inL = np.asarray(d['inL'], dtype=np.float64)
        inR = np.asarray(d['inR'], dtype=np.float64)
        outL = np.asarray(d['outL'], dtype=np.float64)
        outR = np.asarray(d['outR'], dtype=np.float64)

        inter_in = np.empty(len(inL) * 2, dtype=np.float64)
        inter_in[0::2] = inL
        inter_in[1::2] = inR
        inter_out = np.empty(len(outL) * 2, dtype=np.float64)
        inter_out[0::2] = outL
        inter_out[1::2] = outR

        inter_in.tofile(os.path.join(out_dir, name + '.in.f64'))
        inter_out.tofile(os.path.join(out_dir, name + '.out.f64'))

        index['signals'].append({
            'name': name,
            'frames': int(len(inL)),
            'peak': meta['peak'],
            'rms': meta['rms'],
        })
        print('%-8s frames=%-6d in=%d bytes' % (name, len(inL), inter_in.nbytes))

    # 索引文件：App 读它决定跑哪些信号
    with open(os.path.join(out_dir, 'index.json'), 'w', encoding='utf-8') as f:
        json.dump(index, f, ensure_ascii=False, indent=2)
    print('-> %s' % out_dir)


if __name__ == '__main__':
    main()
