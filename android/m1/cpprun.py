# -*- coding: utf-8 -*-
"""C++ 宿主运行器：跑生成的 exe，与 Python 基准做「音频 + 内部状态」双重对拍。

用法：
  python cpprun.py                 # 六组全跑
  python cpprun.py --only impulse  # 只跑一组
  python cpprun.py --limit 2000    # 截断（快速迭代）
  python cpprun.py --no-mem        # 跳过内存数组对拍（省 5.6MB/次 IO）
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
EXE = os.path.join(HERE, 'out', 'gen', 'x176_host.exe')
VEC = os.path.join(HERE, 'out', 'vectors')
OUT = os.path.join(HERE, 'out', 'cpp')
SR = 48000


def ulp_stats(a, b):
    """同号有限值上的最大 ULP 距离（float64 位模式差）。"""
    same = (np.signbit(a) == np.signbit(b)) & np.isfinite(a) & np.isfinite(b)
    ia = a[same].view(np.int64)
    ib = b[same].view(np.int64)
    return int(np.max(np.abs(ia - ib))) if ia.size else 0


def run_one(name, limit=0, check_mem=True):
    ref = np.load(os.path.join(VEC, name + '.npz'))
    inL = np.asarray(ref['inL'], dtype=np.float64)
    inR = np.asarray(ref['inR'], dtype=np.float64)
    n = len(inL) if not limit else min(limit, len(inL))
    refL = np.asarray(ref['outL'], dtype=np.float64)[:n]
    refR = np.asarray(ref['outR'], dtype=np.float64)[:n]

    os.makedirs(OUT, exist_ok=True)
    inter = np.empty(n * 2, dtype=np.float64)
    inter[0::2] = inL[:n]
    inter[1::2] = inR[:n]
    fin = os.path.join(OUT, name + '.in.f64')
    fout = os.path.join(OUT, name + '.out.f64')
    fmem = os.path.join(OUT, name + '.mem.f64')
    inter.tofile(fin)

    cmd = [EXE, fin, fout, str(n), str(SR)]
    if check_mem:
        cmd.append(fmem)
    p = subprocess.run(cmd, capture_output=True, text=True)
    if p.returncode != 0:
        print('%-8s RUNTIME FAIL rc=%d\n%s' % (name, p.returncode, p.stderr.strip()[:400]))
        return None
    try:
        perf = json.loads(p.stdout.strip().splitlines()[-1])
    except (ValueError, IndexError):
        perf = {}

    out = np.fromfile(fout, dtype=np.float64)
    oL, oR = out[0::2], out[1::2]
    if len(oL) != n:
        print('%-8s OUTPUT SIZE MISMATCH %d != %d' % (name, len(oL), n))
        return None

    np.savez_compressed(os.path.join(OUT, name + '.npz'),
                        inL=inL[:n], inR=inR[:n], outL=oL, outR=oR,
                        srate=np.int64(SR), n=np.int64(n),
                        host_version=np.array('cpp-m1'))

    res = {'name': name, 'n': n, 'perf': perf, 'mem': None}
    for tag, x, y in (('L', oL, refL), ('R', oR, refR)):
        d = np.abs(x - y)
        res[tag] = {
            'exact': bool(np.array_equal(x, y)),
            'max': float(d.max()) if d.size else 0.0,
            'ulp': ulp_stats(x, y),
            'ndiff': int(np.count_nonzero(d)),
            'first': int(np.argmax(d > 0)) if np.any(d > 0) else -1,
        }

    if check_mem and os.path.exists(fmem):
        raw = np.fromfile(fmem, dtype=np.float64)
        res['mem'] = {
            'checksum': hashlib.sha256(np.ascontiguousarray(raw, dtype=np.float64).tobytes()).hexdigest()[:16],
            'nonzero': int(np.count_nonzero(raw)),
            'size': int(raw.size),
        }
        os.remove(fmem)
    return res


def main(argv=None):
    global EXE
    ap = argparse.ArgumentParser()
    ap.add_argument('--only', default='')
    ap.add_argument('--limit', type=int, default=0)
    ap.add_argument('--no-mem', dest='mem', action='store_false')
    ap.add_argument('--exe', default=EXE, help='被测 exe（默认 Python 生成物）')
    a = ap.parse_args(argv)
    EXE = a.exe
    if not os.path.exists(EXE):
        print('missing %s — run eel2cpp.py then compile' % EXE)
        return 2

    manifest = {}
    mpath = os.path.join(VEC, 'manifest.json')
    if os.path.exists(mpath):
        with open(mpath, encoding='utf-8') as f:
            manifest = json.load(f).get('signals', {})

    names = [s.strip() for s in a.only.split(',')] if a.only else \
        ['silence', 'impulse', 'sine1k', 'sweep', 'noise', 'stereo']
    rc = 0
    print('%-8s %-7s %-11s %-12s %-6s %-9s %s'
          % ('signal', 'n', 'audio', 'max_diff', 'ulp', 'mem', 'perf'))
    for nm in names:
        r = run_one(nm, a.limit, a.mem)
        if r is None:
            rc = 1
            continue
        audio_ok = r['L']['exact'] and r['R']['exact']
        mem_txt = '-'
        if r['mem']:
            want = manifest.get(nm, {}).get('end_mem_checksum')
            same = (want == r['mem']['checksum'])
            mem_txt = 'SAME' if same else ('DIFF' if want else 'n/a')
            if want and not same:
                rc = 1
        if not audio_ok:
            rc = 1
        perf = r['perf']
        print('%-8s %-7d %-11s %-12.3g %-6d %-9s %.3f us/s  x%.0f rt'
              % (nm, r['n'],
                 'BIT-EXACT' if audio_ok else 'L%d/R%d' % (r['L']['ndiff'], r['R']['ndiff']),
                 max(r['L']['max'], r['R']['max']),
                 max(r['L']['ulp'], r['R']['ulp']),
                 mem_txt,
                 perf.get('us_per_sample', 0.0),
                 perf.get('realtime_x', 0.0)))
        if not audio_ok:
            for tag in ('L', 'R'):
                d = r[tag]
                if not d['exact']:
                    print('    %s: %d/%d differ, first @ %d, max %.3g, ulp %d'
                          % (tag, d['ndiff'], r['n'], d['first'], d['max'], d['ulp']))
    return rc


if __name__ == '__main__':
    sys.exit(main())
