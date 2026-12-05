# -*- coding: utf-8 -*-
"""M1 命令行入口。

用法
----
  python m1.py check                     载入项目 + lint + 冒烟（最常用的自检）
  python m1.py bench  [--samples 2000]   每样本耗时 / 实时余量
  python m1.py vectors [--only a,b]      生成基准 npz+wav（C++ 对拍用）
  python m1.py inspect --symbols A,B     逐样本追踪指定符号
  python m1.py state  [--filter S_]      导出全部全局量（JSON）
  python m1.py compare a.npz b.npz       两组输出逐位对拍（C++ 结果 vs Python 基准）

退出码：0 正常 / 1 发现差异或失败 / 2 用法错误
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import time

import numpy as np

from host import EEL2Host, PROJECT_TXT, SR, HOST_VERSION, OverrunError, diff_snapshots
import vectors


def _fmt(x, nd=6):
    if x is None:
        return '-'
    if isinstance(x, float):
        return ('%.' + str(nd) + 'g') % x
    return str(x)


def _stats(y):
    y = np.asarray(y, dtype=np.float64)
    fin = np.isfinite(y)
    return {
        'peak': float(np.max(np.abs(y))) if y.size else 0.0,
        'rms': float(np.sqrt(np.mean(y * y))) if y.size else 0.0,
        'nan': int(np.count_nonzero(np.isnan(y))),
        'inf': int(np.count_nonzero(np.isinf(y))),
        'nonzero': int(np.count_nonzero(y)),
        'ok': bool(fin.all()),
    }


# ---------------------------------------------------------------- check

def cmd_check(a):
    t0 = time.perf_counter()
    h = EEL2Host(a.project, srate=a.srate, mem=a.mem)
    load_s = time.perf_counter() - t0
    print('project    : %s' % os.path.basename(h.path))
    print('sha256     : %s...' % h.src_sha256[:16])
    print('lines      : %d' % h.src_lines)
    print('functions  : %d' % len(h.funcs()))
    print('mem_size   : %d' % h.mem_size)
    print('init time  : %.2f s' % load_s)

    if a.lint:
        findings = h.tools.lint(h.src)
        errs = [f for f in findings if getattr(f, 'level', '') in ('ERROR', 'WARN')] or findings
        print('lint       : %d finding(s)' % len(findings))
        for f in findings[:8]:
            print('   %s' % (f,))

    L, R = vectors.build('sine1k', a.smoke)
    t1 = time.perf_counter()
    oL, oR, = h.process(L, R)
    run_s = time.perf_counter() - t1
    for tag, y in (('outL', oL), ('outR', oR)):
        s = _stats(y)
        print('%-10s : peak=%-10s rms=%-10s nan=%d inf=%d' %
              (tag, _fmt(s['peak']), _fmt(s['rms']), s['nan'], s['inf']))
    print('smoke      : %d samples in %.2f s (%.2f ms/sample)'
          % (a.smoke, run_s, run_s * 1e3 / max(1, a.smoke)))
    chk, nz = h.mem_checksum()
    print('mem after  : checksum=%s nonzero=%d' % (chk, nz))
    return 0 if _stats(oL)['ok'] and _stats(oR)['ok'] else 1


# ---------------------------------------------------------------- bench

def cmd_bench(a):
    h = EEL2Host(a.project, srate=a.srate, mem=a.mem)
    r = h.bench(a.samples)
    for k, v in r.items():
        print('%-20s : %s' % (k, v))
    return 0


# ---------------------------------------------------------------- vectors

def cmd_vectors(a):
    h = EEL2Host(a.project, srate=a.srate, mem=a.mem)
    only = [s.strip() for s in a.only.split(',')] if a.only else list(vectors.SIGNALS)
    out_dir = a.out or os.path.join(os.path.dirname(os.path.abspath(__file__)), 'out', 'vectors')
    manifest = {
        'project': os.path.basename(h.path),
        'src_sha256': h.src_sha256,
        'srate': h.srate,
        'host_version': HOST_VERSION,
        'seed': vectors.SEED,
        'signals': {},
    }
    rc = 0
    for name in only:
        n = a.n or vectors.SIGNALS[name][0]
        L, R = vectors.build(name, n)
        h.reset()
        g = h.globals()
        init_sha = hashlib.sha256(
            json.dumps(g, sort_keys=True, default=float).encode('utf-8')).hexdigest()[:16]
        init_chk, init_nz = h.mem_checksum()
        t0 = time.perf_counter()
        oL, oR = h.process(L, R)
        wall = time.perf_counter() - t0
        end_chk, end_nz = h.mem_checksum()
        npz = vectors.save_vector(out_dir, name, L, R, oL, oR, manifest)
        s = _stats(oL)
        manifest['signals'][name] = {
            'n': int(n),
            'npz': os.path.basename(npz),
            'in_fp': vectors.fingerprint(L, R),
            'out_fp': vectors.fingerprint(oL, oR),
            'init_globals_sha': init_sha,
            'init_globals_count': len(g),
            'init_mem_checksum': init_chk,
            'init_mem_nonzero': init_nz,
            'end_mem_checksum': end_chk,
            'end_mem_nonzero': end_nz,
            'peak': s['peak'], 'rms': s['rms'],
            'nan': s['nan'], 'inf': s['inf'],
            'wall_s': round(wall, 2),
        }
        print('%-8s n=%-6d peak=%-10s rms=%-10s nan=%d  %.1fs'
              % (name, n, _fmt(s['peak']), _fmt(s['rms']), s['nan'], wall))
        if not s['ok']:
            rc = 1
    with open(os.path.join(out_dir, 'manifest.json'), 'w', encoding='utf-8') as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    print('\n-> %s' % out_dir)
    return rc


# ---------------------------------------------------------------- inspect

def cmd_inspect(a):
    h = EEL2Host(a.project, srate=a.srate, mem=a.mem)
    L, R = vectors.build(a.signal, a.samples)
    syms = [s.strip() for s in a.symbols.split(',')] if a.symbols else []
    before = h.snapshot()
    try:
        oL, oR, rows = h.process_traced(L, R, syms, every=a.every, budget_us=a.budget_us)
    except OverrunError as e:
        print('WATCHDOG   : %s' % e)
        print('             (Android side must degrade to passthrough, never block the audio thread)')
        return 1
    after = h.snapshot()

    print('signal     : %s  n=%d' % (a.signal, len(L)))
    print('out peak   : L=%s R=%s' % (_fmt(np.max(np.abs(oL))), _fmt(np.max(np.abs(oR)))))
    print('mem        : %s (nonzero %d -> %d)' %
          (after['mem_checksum'], before['mem_nonzero'], after['mem_nonzero']))
    d = diff_snapshots(before, after, top=a.top)
    print('globals changed: %d' % len(d['global_diffs']))
    for delta, k, va, vb in d['global_diffs']:
        print('   %-22s %s -> %s   (d=%s)' % (k, _fmt(va), _fmt(vb), _fmt(delta)))

    if rows:
        hdr = ['sample', 'outL', 'outR'] + syms
        print('\ntrace: %d rows (every=%d)' % (len(rows), a.every))
        print('  ' + '  '.join('%-14s' % x for x in hdr))
        for r in rows[:a.head]:
            print('  ' + '  '.join('%-14s' % _fmt(v) for v in r))
        if a.csv:
            with open(a.csv, 'w', encoding='utf-8') as f:
                f.write(','.join(hdr) + '\n')
                for r in rows:
                    f.write(','.join('' if v is None else repr(float(v)) for v in r) + '\n')
            print('  -> %s' % a.csv)
    return 0


# ---------------------------------------------------------------- state

def cmd_state(a):
    h = EEL2Host(a.project, srate=a.srate, mem=a.mem)
    g = h.globals()
    if a.filter:
        g = {k: v for k, v in g.items() if a.filter in k}
    chk, nz = h.mem_checksum()
    print(json.dumps({'globals': g, 'mem_checksum': chk, 'mem_nonzero': nz},
                     ensure_ascii=False, indent=2, default=float))
    return 0


# ---------------------------------------------------------------- compare

def cmd_compare(a):
    with np.load(a.a) as A, np.load(a.b) as B:
        rc = 0
        for key in ('outL', 'outR'):
            if key not in A or key not in B:
                print('%s : missing in %s' % (key, a.a if key not in A else a.b))
                return 1
            x = np.asarray(A[key], dtype=np.float64)
            y = np.asarray(B[key], dtype=np.float64)
            if x.shape != y.shape:
                print('%s : shape mismatch %s vs %s' % (key, x.shape, y.shape))
                return 1
            exact = np.array_equal(x, y)
            diff = np.abs(x - y)
            maxd = float(diff.max()) if diff.size else 0.0
            idx = int(np.argmax(diff)) if diff.size else -1
            rmsd = float(np.sqrt(np.mean((x - y) ** 2))) if diff.size else 0.0
            status = 'BIT-EXACT' if exact else ('OK(tol)' if maxd <= a.tol else 'MISMATCH')
            print('%-5s : %-10s max_diff=%-12.6g at %-7d rms_diff=%-12.6g' %
                  (key, status, maxd, idx, rmsd))
            if not exact and maxd > a.tol:
                rc = 1
                print('        first 6 diffs: %s' % np.round(diff[diff > 0][:6], 9).tolist())
        in_same = np.array_equal(np.asarray(A['inL'], dtype=np.float64),
                                 np.asarray(B['inL'], dtype=np.float64)) if 'inL' in A and 'inL' in B else None
        if in_same is False:
            print('note   : 输入信号本身不同，先确认两边 inL 一致')
    return rc


# ---------------------------------------------------------------- main

def main(argv=None):
    p = argparse.ArgumentParser(description='X176 M1 参考宿主')
    p.add_argument('--project', default=PROJECT_TXT)
    p.add_argument('--srate', type=int, default=SR)
    p.add_argument('--mem', type=int, default=700000)
    sub = p.add_subparsers(dest='cmd', required=True)

    c = sub.add_parser('check', help='载入 + lint + 冒烟')
    c.add_argument('--lint', action='store_true', default=True)
    c.add_argument('--no-lint', dest='lint', action='store_false')
    c.add_argument('--smoke', type=int, default=400)
    c.set_defaults(func=cmd_check)

    c = sub.add_parser('bench', help='每样本耗时')
    c.add_argument('--samples', type=int, default=2000)
    c.set_defaults(func=cmd_bench)

    c = sub.add_parser('vectors', help='生成基准 npz+wav')
    c.add_argument('--only', default='')
    c.add_argument('--n', type=int, default=0)
    c.add_argument('--out', default='')
    c.set_defaults(func=cmd_vectors)

    c = sub.add_parser('inspect', help='逐样本追踪')
    c.add_argument('--signal', default='impulse')
    c.add_argument('--samples', type=int, default=256)
    c.add_argument('--symbols', default='')
    c.add_argument('--every', type=int, default=1)
    c.add_argument('--head', type=int, default=12)
    c.add_argument('--top', type=int, default=10)
    c.add_argument('--budget-us', dest='budget_us', type=float, default=None)
    c.add_argument('--csv', default='')
    c.set_defaults(func=cmd_inspect)

    c = sub.add_parser('state', help='导出全局量')
    c.add_argument('--filter', default='')
    c.set_defaults(func=cmd_state)

    c = sub.add_parser('compare', help='两组输出对拍')
    c.add_argument('a')
    c.add_argument('b')
    c.add_argument('--tol', type=float, default=0.0)
    c.set_defaults(func=cmd_compare)

    args = p.parse_args(argv)
    try:
        return args.func(args)
    except KeyboardInterrupt:
        return 130


if __name__ == '__main__':
    sys.exit(main())
