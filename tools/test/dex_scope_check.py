#!/usr/bin/env python3
"""Dev-only symbol scope check (stdlib only).

落后：控制面（ui.act / ui.frame / invariants）只在 -Dev 包里存在。
release dex 里出现 DevChannel 或 Invariants 就是打包裁切失效，必须报错。

用法：
    python tools/test/dex_scope_check.py --release <classes.dex|apk> --dev <apk>

判据：
    release: 不含 --forbid 里任何一个符号（默认 DevChannel / Invariants / ui.frame / cmdUiFrame）
    dev    : 必须含 --require 里每一个符号（默认同上）

退出码：0 = 全部符合；1 = 有违规；2 = 用法错误 / 文件不存在
"""

import argparse
import io
import sys
import zipfile

DEFAULT_SYMBOLS = [b"DevChannel", b"Invariants", b"ui.frame", b"cmdUiFrame"]


def read_dex_blobs(path):
    """返回 [(名字, 字节)]；.apk/.zip 里取 classes*.dex，单文件直接读。"""
    if path.lower().endswith((".apk", ".zip")):
        out = []
        with zipfile.ZipFile(path) as z:
            for name in sorted(z.namelist()):
                if name.endswith(".dex"):
                    out.append((name, z.read(name)))
        return out
    with io.open(path, "rb") as f:
        return [(path.rsplit("/", 1)[-1].rsplit("\\", 1)[-1], f.read())]


def scan(path):
    """符号 -> 出现的 dex 名列表。"""
    hits = {}
    for name, blob in read_dex_blobs(path):
        for sym in DEFAULT_SYMBOLS:
            if sym in blob:
                hits.setdefault(sym.decode(), []).append(name)
    return hits


def main(argv):
    ap = argparse.ArgumentParser(add_help=True)
    ap.add_argument("--release", required=True, help="release classes.dex 或 apk")
    ap.add_argument("--dev", help="dev apk（可选；给了就要求符号齐全）")
    args = ap.parse_args(argv)

    import os
    for p in [args.release] + ([args.dev] if args.dev else []):
        if not os.path.isfile(p):
            print("missing file: %s" % p)
            return 2

    bad = 0
    rel = scan(args.release)
    if rel:
        print("FAIL release 里出现了 dev-only 符号：")
        for sym, where in sorted(rel.items()):
            print("  %-14s in %s" % (sym, ",".join(where)))
        bad += 1
    else:
        print("ok   release 无 dev-only 符号（查了 %d 个）"
              % len(DEFAULT_SYMBOLS))

    if args.dev:
        dev = scan(args.dev)
        miss = [s.decode() for s in DEFAULT_SYMBOLS if s.decode() not in dev]
        if miss:
            print("FAIL dev 包缺符号：%s" % ", ".join(miss))
            bad += 1
        else:
            print("ok   dev 包含全部 %d 个符号" % len(DEFAULT_SYMBOLS))

    print("RESULT: %s" % ("PASS" if bad == 0 else "FAIL"))
    return 0 if bad == 0 else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
