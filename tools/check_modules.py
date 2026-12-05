#!/usr/bin/env python3
"""模块卡校验：防止文档腐烂，并把「还没有卡片的模块」变成一份待办清单。

检查两件事：
  1. 卡片里用反引号引用的文件路径必须真实存在（路径写错 = 卡已腐烂）。
  2. 覆盖率：`android/app/src/com/x176/engine/*.java` 里有多少已被至少一张卡提到。

用法：
  python tools/check_modules.py                 # 报告 + 缺口清单
  python tools/check_modules.py --strict        # 有断链就退出 1
  python tools/check_modules.py --require 0.6   # 覆盖率低于 60% 退出 1
"""

import argparse
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MODDIR = ROOT / "MODULES"
ENGINE = ROOT / "android" / "app" / "src" / "com" / "x176" / "engine"

# 反引号里像文件路径的片段：至少含一个 /，且以常见后缀结尾
REF = re.compile(r"`([^`\n]*?/[^`\n]*?\.(?:java|py|md|xml|kt|json|ps1))`")


def cards():
    if not MODDIR.is_dir():
        return []
    return sorted(p for p in MODDIR.glob("*.md") if p.name.lower() != "readme.md")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--strict", action="store_true", help="有断链即以 1 退出")
    ap.add_argument("--require", type=float, default=0.0, help="覆盖率下限（0~1）")
    args = ap.parse_args()

    cs = cards()
    if not cs:
        print("没有找到模块卡（MODULES/*.md）")
        return 1

    broken = []
    mentioned = set()
    for card in cs:
        text = card.read_text(encoding="utf-8", errors="replace")
        for raw in REF.findall(text):
            p = raw.strip()
            if p.startswith(("http://", "https://")):
                continue
            # 允许省略前缀的写法：能按仓库根解析就用它，否则跳过（命令示例里常有占位符）
            cand = ROOT / p
            if cand.exists():
                mentioned.add(cand.resolve())
                continue
            # 只对"看起来是源码/文档"的路径报错，避免把 <ip:port> 这类示例当断链
            if any(seg in p for seg in ("<", ">", "*")):
                continue
            broken.append((card.name, p))

    total = sorted(ENGINE.glob("*.java"))
    covered = [f for f in total if f.resolve() in mentioned]
    missing = [f.name for f in total if f.resolve() not in mentioned]
    ratio = (len(covered) / len(total)) if total else 0.0

    print(f"模块卡      : {len(cs)} 张（{', '.join(c.stem for c in cs)}）")
    print(f"引擎源码    : {len(total)} 个文件")
    print(f"已覆盖      : {len(covered)} 个（{ratio:.0%}）")
    if missing:
        print("覆盖缺口    :")
        for m in missing:
            print(f"  - {m}")
    if broken:
        print("断链        :")
        for card, p in broken:
            print(f"  - {card}: {p}")
    else:
        print("断链        : 无")

    if args.strict and broken:
        return 1
    if ratio < args.require:
        print(f"覆盖率 {ratio:.0%} 低于要求 {args.require:.0%}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
