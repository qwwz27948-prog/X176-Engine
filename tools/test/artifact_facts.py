#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Write docs/ARTIFACT_FACTS.md from what is actually in android/out.

Facts only: file, bytes, build time, sha256, whether a .build.json exists.
It never guesses what changed -- that belongs in CHANGELOG.md, written by a
person. Run it after a build or when auditing the record gap.

Usage: python tools/test/artifact_facts.py
"""

import hashlib
import json
import re
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
OUT = REPO / "android" / "out"
DEST = REPO / "docs" / "ARTIFACT_FACTS.md"
NAME_RE = re.compile(r"^x176-x(\d+\.\d+\.\d+)r(\d+)\.apk$")


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def collect():
    rows = []
    if not OUT.is_dir():
        return rows
    for apk in OUT.glob("x176-x*.apk"):
        m = NAME_RE.match(apk.name)
        if not m:
            continue
        side = Path(str(apk) + ".build.json")
        meta = {}
        if side.exists():
            try:
                meta = json.loads(side.read_text(encoding="utf-8"))
            except ValueError:
                meta = {}
        rows.append({
            "rev": int(m.group(2)),
            "version": m.group(1),
            "file": apk.name,
            "bytes": apk.stat().st_size,
            "time": time.strftime("%Y-%m-%d %H:%M", time.localtime(apk.stat().st_mtime)),
            "sha256": sha256(apk),
            "recorded": bool(meta),
        })
    rows.sort(key=lambda r: r["rev"])
    return rows


def last_recorded_rev():
    """Highest revision mentioned by a `## x<ver>r<N>` heading, or None."""
    cl = REPO / "CHANGELOG.md"
    if not cl.exists():
        return None
    best = None
    for line in cl.read_text(encoding="utf-8", errors="replace").splitlines():
        m = re.match(r"^##\s+x\d+\.\d+\.\d+(?:r(\d+))(?:/r(\d+))?", line)
        if not m:
            continue
        for g in m.groups():
            if g:
                best = int(g) if best is None else max(best, int(g))
    return best


def main():
    rows = collect()
    if not rows:
        print("artifact_facts: no release APK in %s" % OUT)
        return 0

    lo, hi = rows[0]["rev"], rows[-1]["rev"]
    revs = {r["rev"] for r in rows}
    missing = [r for r in range(lo, hi + 1) if r not in revs]

    lines = [
        "# 产物事实索引（自动生成，勿手改）",
        "",
        "> 由 `tools/test/artifact_facts.py` 从 `android/out/` 实际文件生成："
        + time.strftime("%Y-%m-%d %H:%M"),
        "> 只记录文件事实（名称 / 字节 / 时间 / sha256 / 是否有元数据），"
        "不包含任何改动说明。",
        "> 「改了什么、为什么改」写在 `CHANGELOG.md`；本文件用于回答"
        "「这个修订号对应哪个包」。",
        "",
        "## r%d – r%d" % (lo, hi),
        "",
        "| 修订 | 文件 | 字节 | 构建时间 | sha256 | 元数据 |",
        "|---|---|---|---|---|---|",
    ]
    for r in rows:
        lines.append("| r%d | `%s` | %s | %s | `%s` | %s |"
                     % (r["rev"], r["file"], format(r["bytes"], ","), r["time"],
                        r["sha256"], "有" if r["recorded"] else "无"))
    lines += ["", "## 缺口", ""]
    recorded = last_recorded_rev()
    if recorded is not None and recorded < hi:
        lines.append("- `CHANGELOG.md` 最后记录到 r%d；r%d – r%d 没有改动说明，"
                     "本文件只提供文件事实。" % (recorded, recorded + 1, hi))
    if missing:
        lines.append("- r%d – r%d 的包已被清理，且当时无产物元数据，无法事后还原。"
                     % (missing[0], missing[-1]) if len(missing) > 1
                     else "- r%d 的包已被清理。" % missing[0])
    else:
        lines.append("- 本区间无缺口（仅限 out/ 中仍存在的包）。")
    lines += [
        "",
        "## 关联规则",
        "",
        "- 构建：`build_m2.ps1 -Rev N` 产出 `x176-x<ver>rN.apk`、"
        "`x176-x<ver>rN.apk.build.json`、`latest-release.json`。",
        "- 记录：`CHANGELOG.md` 必须有 `## x<ver>rN`；缺小节时按 "
        "`-ProvenanceGate`（off/warn/fail）处理。",
        "- 校验：`x176_verify.py` 的 9/9 provenance 阶段比对 sha256、字节、版本与内嵌副本。",
        "",
    ]
    DEST.write_text("\n".join(lines), encoding="utf-8")
    print("artifact_facts: %d rows -> %s" % (len(rows), DEST))
    return 0


if __name__ == "__main__":
    sys.exit(main())
