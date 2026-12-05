# -*- coding: utf-8 -*-
"""生成"空间总线全开"的压力变体。

做法：只在该预设块范围内，把以 `// s_xxx(` 开头的代码行解注释。
块范围用标记定位（[备份] Substance v1 ... 到下一条 s_finalize();），
避免误解注释文档里散落的示例代码。
"""
from __future__ import annotations

import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
SRC = os.path.join(ROOT, 'eel', 'X176_Freedom_1_8_41_WarmBody_Maintain.txt')
OUT = os.path.join(HERE, 'out', 'X176_stressed.txt')

MARK_START = '[备份] Substance v1'
MARK_END = 's_finalize();'

CODE_LINE = re.compile(r'^(\s*)//\s*(s_[A-Za-z0-9_]+\s*\()')


def main():
    with open(SRC, encoding='utf-8-sig') as f:
        lines = f.read().split('\n')

    start = None
    for i, ln in enumerate(lines):
        if MARK_START in ln:
            start = i
            break
    if start is None:
        print('marker not found')
        return 1

    end = None
    for i in range(start + 1, len(lines)):
        if lines[i].lstrip().startswith(MARK_END):
            end = i
            break
    if end is None:
        print('end marker not found')
        return 1

    n = 0
    out = list(lines)
    for i in range(start, end):
        m = CODE_LINE.match(lines[i])
        if m:
            out[i] = CODE_LINE.sub(r'\1\2', lines[i])
            n += 1

    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, 'w', encoding='utf-8') as f:
        f.write('\n'.join(out))

    print('block lines : %d..%d' % (start + 1, end + 1))
    print('uncommented : %d lines' % n)
    print('-> %s' % OUT)
    if n == 0:
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
