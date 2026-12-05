#!/usr/bin/env python3
"""x176_hotspot —— X176 Freedom 项目的「每样本性能热点估算器」（单文件原型）
作者：Hy AI   版本：1.0   （登记见 X176维护者署.txt，编号 3）
依赖：python3（无 numpy 依赖）；转译器复用 x176_eel_tools（import，不复制，须同目录）

回答五个问题：
  1) 当前预设下，每样本的算力花在哪些函数 / 哪些循环上（实测，不是猜）
  2) 静态可达但当前预设没跑到的 primitive，单次调用多少钱（开总线后要付多少）
  3) 还有哪些「能搬到配置期 / 能提出循环 / 能消掉重复」的候选（带行号与节省估算）
  4) 两个版本之间每样本成本变了多少、变在哪个函数（compare）
  5) 整条总线开起来一共多少、超没超预算、折合实时占用多少（--preset / --budget / --ns-per-unit / calib）

命令：
  python3 x176_hotspot.py profile 项目.txt [公共选项] [--budget U] [--ns-per-unit K] [--json]
  python3 x176_hotspot.py find    项目.txt [公共选项] [--top N] [--min X] [--assume 函数=进入次数[:圈数,...]]
  python3 x176_hotspot.py compare 旧.txt 新.txt [公共选项] [--top N] [--max-increase PCT] [--json]
  python3 x176_hotspot.py calib   项目.txt --cpu-pct X [公共选项]     # 用一次真机实测，反推 ns/单位
  python3 x176_hotspot.py presets 项目.txt                            # 列出文件里的 [备份] 预设块
  python3 x176_hotspot.py anchor  项目.txt                            # 检查 / 重标校准系数 CAL（锚点 216，留出 354）
  python3 x176_hotspot.py selftest
公共选项：
  --samples N      每种信号的样本数（默认 2000）
  --preset 名称    把文件里 "[备份] 名称…" 注释块的配置解注释、注入到 s_finalize(); 之前（名称不分大小写，须唯一匹配）
  --cfg 文件       从文件读总线配置语句（每行一条；可带 // 前缀与行尾注释），同样注入到 s_finalize(); 之前
                   两种注入都写在 s_finalize(); 同一行，其后所有代码的行号不变
  退出码：用法错误 2；超 --budget / 超 --max-increase 为 1；其余 0

注意：本脚本的"单位"是模型单位（校准到项目头部注释的口径），不是 CPU 毫秒。折成实时占用必须
给 --ns-per-unit（用 calib 从一次真机实测得到），否则不输出占用百分比。

方法：EEL2 → Python 转译（复用 eel_tools.compile_eel）→ 对转译结果做 Python-AST 级插桩
      → 真跑 N 个样本 → 按「语句 × EEL 权重」累加出每样本动态 op 数。
      分支 / 循环圈数 / 调用次数全是实测的，不需要静态猜。

维护记录（新的写在最下面）：
0.1  2026-10-05  Hy AI                首版原型：动态 op 计数 + D1-D4 候选检测
1.0  2026-10-17  Claude AI            ① 新增 compare（总量与逐函数成本差、--max-increase 门槛）；② 新增 --preset / --cfg：
                                      解注释 [备份] 预设块或读配置文件注入 s_finalize(); 前（同行注入，行号不动），使 profile / find /
                                      compare 能直接测"开总线之后"的成本；③ 新增 --budget / --ns-per-unit / calib：预算线与
                                      实时占用（ns/单位须由真机实测给出，不内置）；④ 新增 presets（列预设块）与 --json；
                                      ⑤ 修：selftest 失败时退出码恒为 0（现在为 1）、selftest 写固定 /tmp 路径（改 tempfile）、
                                      命令行缺参数 / 非数字 / 文件不存在时抛 Traceback（现在退出码 2 并给提示）、
                                      找不到 x176_eel_tools 时给出明确提示；⑥ [1] 总账补"最坏信号"一行。
                                      ⑦ 模型修正：表达式级三元（a ? b : c，Python IfExp）原先不计分支开销，而语句级 If 与 find 的静态估算都计，
                                      导致 profile / compare 对"消死三元"类补丁少算约一半（Maintain 的 M3：实测 -32.2，find 估 62.1）；
                                      现与 If 同价（_branch=1.0），并按锚点重标 CAL（见 anchor 命令）。因此 1.0 的绝对数字与 0.1 相差
                                      <1%（默认预设 1277.0 → 1277.2；Substance 口径（R4_Clean 等价）12923.0 → 12887.1；Maintain+Substance 12890.8 → 12831.5），
                                      旧记录里的数字请按 1.0 重引；M3 消死三元 compare 实测 -55.6（0.1 的 find 静态估 62.1，二者同量级）。

                                      ⑧ 新增 anchor：检查 / 重标 CAL 并报告留出偏差（原先重标全靠手算）；⑨ selftest 由 7 项扩到 21 项。
                                      验证：anchor 在 1.8.41 Maintain 上单次 216.0、留出双通道 330.8（项目实测 354，偏差 -6.6%，0.1 为 -6.8%）；
                                      0.1 权重下把 Maintain 的 M3 还原再测，Substance 口径复现 12923.0（= GLM AI 终审记录的下界）；
                                      --preset substance 与手写 --cfg（30 条）结果逐位相同；selftest 故障注入（破坏 preset 提取）退出码 1。
"""
import ast
import json
import math
import os
import random
import re
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
try:
    import x176_eel_tools as E  # 转译器 / Parser：单源引用，不复制
except ImportError:
    sys.stderr.write('x176_hotspot: 找不到 x176_eel_tools.py（须与本脚本放在同一目录，且已转成 py）\n')
    sys.exit(2)

# =====================================================================
#  权重表（1 单位 ≈ 1 个 EEL_VM 粗周期；口径对齐项目头部注释的「单位」）
# =====================================================================
W = {'+': 1.0, '-': 1.0, '*': 1.0, '/': 4.0, '%': 6.0, '^': 16.0,
     '_neg': 1.0, '_cmp': 1.0, '_branch': 1.0, '_assign': 1.0,
     '_var': 0.35, '_num': 0.0, '_mem': 2.0, '_call': 4.0, '_loop': 2.0}
W_BUILTIN = {'abs': 2.0, 'max': 2.0, 'min': 2.0, 'floor': 3.0, 'sqrt': 8.0,
             'exp': 8.0, 'sin': 12.0, 'cos': 12.0, 'tan': 16.0, 'pow': 16.0}
W_CALLMAP = {'_div': 4.0, '_mod': 6.0, '_pow': 16.0, '_sqrt': 8.0, '_exp': 8.0,
             '_sin': 12.0, '_cos': 12.0, '_tan': 16.0, '_floor': 3.0, '_ix': 0.0}
BINMAP = {ast.Add: '+', ast.Sub: '-', ast.Mult: '*', ast.Div: '/', ast.Mod: '%', ast.Pow: '^'}

# 校准系数：模型单位 → 项目头部注释里用的「单位」。
# 锚点 = 1.8.41 头部注释「实测 216 对 354 单位」里的单通道 216（process_engine_atomic）。
# 双通道 354（process_engine_atomic_dual）未参与拟合，作留出对照。换引擎结构 / 改权重表后用
#   python3 x176_hotspot.py anchor 项目.txt
# 重标：它给出建议 CAL 与留出偏差。
ANCHOR_SINGLE, HOLDOUT_DUAL = 216.0, 354.0
CAL = 0.8454


# =====================================================================
#  1. EEL2 侧：解析（带行号）+ 调用图 + 写集
# =====================================================================
class P2(E.Parser):
    """给每个 AST 节点挂行号（Parser 原版只在 call 节点上带行号）。"""

    _WRAP = ('assign', 'ternary', 'lor', 'land', 'eq', 'rel', 'add', 'mul',
             'unary', 'pw', 'primary', 'seq')

    def __init__(self, toks, lines=None):
        E.Parser.__init__(self, toks, lines)
        self.lmap = {}
        self.alive = []
        for name in self._WRAP:
            orig = getattr(self, name)

            def mk(orig=orig):
                def g(*a, **k):
                    i0 = self.i
                    n = orig(*a, **k)
                    if isinstance(n, tuple):
                        self.alive.append(n)          # 保持引用，防 id 复用
                        ln = self.lines[min(i0, len(self.lines) - 1)] if self.lines else 0
                        self.lmap.setdefault(id(n), ln)
                    return n
                return g
            setattr(self, name, mk())


class Func:
    __slots__ = ('name', 'params', 'locs', 'body', 'line')

    def __init__(self, name, params, locs, body, line):
        self.name, self.params, self.locs, self.body, self.line = name, params, locs, body, line


_KEEP_REFS = []          # 保持 Parser 存活：否则 id() 会被复用，行号表串号


def load_eel(path, cfg=None):
    src = E._read(path)
    if cfg:
        src = inject_cfg(src, cfg)
    i_src, i_l0, s_src, s_l0 = E.split_sections(src)
    pi = P2(*E._prep(i_src, i_l0))
    fi, _si = pi.toplevel()
    ps = P2(*E._prep(s_src, s_l0))
    _KEEP_REFS.extend([pi, ps])
    _fs, ss = ps.toplevel()
    funcs, lmap = {}, {}
    lmap.update(pi.lmap)
    lmap.update(ps.lmap)
    for (name, params, locs, body) in fi:
        funcs[name] = Func(name, list(params), list(locs), body, pi.func_lines.get(name, 0))
    root = Func('@sample', [], [], ss, s_l0)
    return src, funcs, root, lmap


def lineof(lmap, n):
    return lmap.get(id(n), 0)


def calls_in(n, out):
    E._walk(n, lambda x: out.add(x[1]) if x[0] == 'call' and x[1] != 'loop' else None)
    return out


def reachable(funcs, root):
    fmap = dict(funcs)
    fmap['@sample'] = root
    seen, stack, edges = set(), ['@sample'], {}
    while stack:
        f = stack.pop()
        if f in seen:
            continue
        seen.add(f)
        cs = sorted(calls_in(fmap[f].body, set()))
        edges[f] = [c for c in cs if c in fmap]
        for c in edges[f]:
            if c not in seen:
                stack.append(c)
    return seen, edges, fmap


def targets(n):
    out = []
    if n[0] == 'assign':
        t = n[2]
        if t[0] == 'var':
            out.append(('v', t[1]))
        elif t[0] == 'idx':
            out.append(('m', t[1][1] if t[1][0] == 'var' else None, t[2]))
    return out


def mk_write(t):
    """写入位置的可哈希形式（偏移表达式 AST 含 list，不能直接进集合）。"""
    if t[0] == 'v':
        return ('v', t[1])
    return ('m', t[1] if (isinstance(t[1], str) or t[1] is None) else None)


def writes_of(f):
    out = set()
    E._walk(f.body, lambda x: out.update(mk_write(t) for t in targets(x)))
    return out


def write_closure(fmap, edges):
    w = {f: writes_of(fmap[f]) for f in fmap}
    changed = True
    while changed:
        changed = False
        for f in list(w):
            add = set()
            for c in edges.get(f, []):
                add |= w.get(c, set())
            if not add <= w[f]:
                w[f] |= add
                changed = True
    return w


def writes_nothing(fmap, edges, f, seen=None):
    if seen is None:
        seen = set()
    if f in seen:
        return True
    seen.add(f)
    if writes_of(fmap[f]):
        return False
    return all(writes_nothing(fmap, edges, c, seen) for c in edges.get(f, []))


def _norm(e, variant):
    if e is None:
        return None
    k = e[0]
    if k == 'num':
        return '#%g' % e[1]
    if k == 'var':
        return None if e[1] in variant else e[1]
    if k == 'bin' and e[1] in ('+', '-', '*', '/'):
        a, b = _norm(e[2], variant), _norm(e[3], variant)
        if a is None or b is None:
            return None
        return '(%s%s%s)' % (*sorted([a, b]), e[1]) if e[1] in ('+', '*') else '(%s%s%s)' % (a, e[1], b)
    return None


def _skel(e, variant, acc):
    if e is None:
        acc.add('?')
        return acc
    k = e[0]
    if k == 'num':
        acc.add('#%g' % e[1])
    elif k == 'var':
        acc.add(e[1] if e[1] not in variant else '?v')
    elif k == 'bin':
        _skel(e[2], variant, acc)
        _skel(e[3], variant, acc)
    elif k == 'idx':
        acc.add('?mem')
    elif k == 'call':
        acc.add('?call')
    else:
        acc.add('?')
    return acc


def mem_conflict(read_off, write_offs, variant):
    if any(o is None for o in write_offs):
        return True, 'low'
    rk = _norm(read_off, variant)
    if rk is not None:
        for wo in write_offs:
            wk = _norm(wo, variant)
            if wk is None or wk == rk:
                return True, 'high'
        return False, 'high'
    rs = _skel(read_off, variant, set())
    if not rs or '?' in rs:
        return True, 'low'
    for wo in write_offs:
        ws = _skel(wo, variant, set())
        if not ws or (rs & ws):
            return True, 'low'
    return False, 'low'


# =====================================================================
#  2. Python 侧插桩 + 动态计数
# =====================================================================
class Site:
    __slots__ = ('idx', 'fn', 'node', 'w', 'kind', 'iter_site')

    def __init__(self, idx, fn, node, w, kind):
        self.idx, self.fn, self.node, self.w, self.kind = idx, fn, node, w, kind
        self.iter_site = None


class _Weigh(ast.NodeVisitor):
    def __init__(self):
        self.w = 0.0

    def visit_Subscript(self, n):
        if isinstance(n.value, ast.Name) and n.value.id == 'M':
            self.w += W['_mem']
            return
        self.generic_visit(n)

    def visit_BinOp(self, n):
        op = BINMAP.get(type(n.op))
        if op:
            self.w += W[op]
        self.generic_visit(n)

    def visit_UnaryOp(self, n):
        if isinstance(n.op, ast.USub):
            self.w += W['_neg']
        self.generic_visit(n)

    def visit_IfExp(self, n):
        self.w += W['_branch']       # 表达式级三元（a ? b : c）与语句级 If 同价
        self.generic_visit(n)

    def visit_Compare(self, n):
        self.w += W['_cmp'] * len(n.ops)
        self.visit(n.left)
        for c in n.comparators:
            self.visit(c)

    def visit_BoolOp(self, n):
        self.w += W['_cmp'] * (len(n.values) - 1)
        self.generic_visit(n)

    def visit_Name(self, n):
        if isinstance(n.ctx, ast.Load):
            self.w += W['_var']

    def visit_Call(self, n):
        if isinstance(n.func, ast.Name):
            nm = n.func.id
            if nm in W_CALLMAP:
                self.w += W_CALLMAP[nm]
            elif nm in W_BUILTIN:
                self.w += W_BUILTIN[nm]
            elif nm.startswith('f_'):
                self.w += W['_call']
            for a in n.args:
                self.visit(a)
            return
        self.generic_visit(n)


def _weigh_expr(n):
    v = _Weigh()
    v.visit(n)
    return v.w


def _weigh_stmt(st):
    if isinstance(st, ast.If):
        return _weigh_expr(st.test) + W['_branch']
    if isinstance(st, ast.For):
        return W['_loop']
    if isinstance(st, ast.While):
        return _weigh_expr(st.test) + W['_loop']
    if isinstance(st, (ast.Assign, ast.AugAssign, ast.AnnAssign, ast.Expr, ast.Return)):
        v = _Weigh()
        v.visit(st)
        if isinstance(st, ast.Assign) and isinstance(st.targets[0], ast.Name):
            v.w += W['_assign']
        return v.w
    return 0.0


def _instrument(fn_name, body, sites):
    out = []
    for st in body:
        idx = len(sites)
        s = Site(idx, fn_name, st, _weigh_stmt(st), type(st).__name__)
        sites.append(s)
        out.append(ast.parse('_C[%d] += 1' % idx).body[0])
        for attr in ('body', 'orelse', 'finalbody'):
            sub = getattr(st, attr, None)
            if sub:
                sub[:] = _instrument(fn_name, sub, sites)
                if attr == 'body' and isinstance(st, ast.For) and sub:
                    s.iter_site = idx + 1
        out.append(st)
    return out


def build_profiled(src, mem=E.MEMSIZE):
    pysrc = E.compile_eel(src, strict=False, mem=mem)
    tree = ast.parse(pysrc)
    sites = []
    for node in tree.body:
        if isinstance(node, ast.FunctionDef) and (node.name.startswith('f_') or node.name == '_sample'):
            node.body[:] = _instrument(node.name, node.body, sites)
    ast.fix_missing_locations(tree)
    ns = {}
    exec(compile(tree, '<eel-prof>', 'exec'), ns)
    ns['v_srate'] = 48000.0
    C = [0] * (len(sites) + 1)
    ns['_C'] = C                      # 初始化段里被调的函数也会插桩，故先挂上
    ns['_init']()
    calls = {}
    for k in list(ns):
        if k.startswith('f_') and callable(ns[k]):
            orig = ns[k]
            nm = k[2:]
            calls[nm] = [0]

            def mk(orig=orig, c=calls[nm]):
                def w(*a):
                    c[0] += 1
                    return orig(*a)
                return w
            ns[k] = mk()
    return ns, sites, C, calls


def eel_of_py(name):
    return '@sample' if name == '_sample' else (name[2:] if name.startswith('f_') else '?' + name)


def run_samples(ns, C, calls, L, R):
    for k in calls:
        calls[k][0] = 0
    for i in range(len(C)):
        C[i] = 0
    f = ns['_sample']
    n = len(L)
    for i in range(n):
        ns['v_spl0'] = L[i]
        ns['v_spl1'] = R[i]
        f()
    return [c / float(n) for c in C], {k: v[0] / float(n) for k, v in calls.items()}


def signals(n=2000, sr=48000.0):
    rnd = random.Random(11)
    noise = [(rnd.uniform(-0.4, 0.4), rnd.uniform(-0.4, 0.4)) for _ in range(n)]
    sine = [(0.4 * math.sin(2 * math.pi * 997.0 * i / sr), 0.4 * math.sin(2 * math.pi * 997.0 * i / sr + 0.3))
            for i in range(n)]
    imp = [(0.5, 0.5)] + [(0.0, 0.0)] * (n - 1)
    return [('噪声', noise), ('正弦', sine), ('冲激+尾', imp)]


# =====================================================================
#  3. 汇总
# =====================================================================
def aggregate(sites, per, callps, fmap):
    inline, ifcost = {}, {}
    for s in sites:
        fn = eel_of_py(s.fn)
        if fn.startswith('?'):
            continue
        inline[fn] = inline.get(fn, 0.0) + s.w * per[s.idx]
        if s.kind == 'If':
            ifcost[fn] = ifcost.get(fn, 0.0) + s.w * per[s.idx]
    entries = {'@sample': 1.0}
    entries.update(callps)
    return inline, entries


def if_cost(sites, per):
    """分支判定开销（Python If 语句的动态计数 × 权重）——「判空 / 分派」开销的实测上限。"""
    out = {}
    for s in sites:
        if s.kind == 'If':
            fn = eel_of_py(s.fn)
            out[fn] = out.get(fn, 0.0) + s.w * per[s.idx]
    return out


# =====================================================================
#  4. 静态候选检测 D1-D4
# =====================================================================
def loop_nodes(n, out=None):
    if out is None:
        out = []
    E._walk(n, lambda x: out.append(x) if x[0] == 'call' and x[1] == 'loop' else None)
    return out


def expr_weight(n):
    k = n[0]
    if k == 'num':
        return W['_num']
    if k == 'var':
        return W['_var']
    if k == 'idx':
        return W['_mem'] + expr_weight(n[1]) + expr_weight(n[2])
    if k == 'bin':
        return (W.get(n[1], W['_cmp']) + expr_weight(n[2]) + expr_weight(n[3]))
    if k in ('and', 'or'):
        return W['_cmp'] + expr_weight(n[1]) + expr_weight(n[2])
    if k in ('neg', 'not'):
        return W['_neg'] + expr_weight(n[1])
    if k == 'tern':
        return W['_branch'] + expr_weight(n[1]) + expr_weight(n[2]) + (expr_weight(n[3]) if n[3] else 0.0)
    if k == 'seq':
        return sum(expr_weight(x) for x in n[1])
    if k == 'assign':
        return W['_assign'] + expr_weight(n[2]) + expr_weight(n[3])
    if k == 'call':
        if n[1] == 'loop':
            return W['_loop'] + expr_weight(n[2][0]) + (expr_weight(n[2][1]) if len(n[2]) > 1 else 0.0)
        return (W_BUILTIN.get(n[1], W['_call']) if n[1] != 'loop' else 0.0) + sum(expr_weight(a) for a in n[2])
    return 0.0


def is_test(n):
    return n[0] in ('tern', 'and', 'or') or (n[0] == 'bin' and n[1] in ('==', '!=', '<', '>', '<=', '>='))


def _all_literal(n):
    if n[0] == 'num':
        return True
    if n[0] in ('bin', 'neg'):
        return all(_all_literal(c) for c in E._children(n))
    return False


class Ctx:
    def __init__(self, variant, mem_w, fmap, edges):
        self.variant, self.mem_w = variant, mem_w
        self.fmap, self.edges = fmap, edges
        self._pure = {}

    def pure(self, name):
        if name not in self._pure:
            self._pure[name] = name in self.fmap and writes_nothing(self.fmap, self.edges, name)
        return self._pure[name]

    def ok(self, n):
        k = n[0]
        if k == 'num':
            return True
        if k == 'var':
            return n[1] not in self.variant
        if k == 'idx':
            if not self.ok(n[1]) or not self.ok(n[2]):
                return False          # 偏移本身在变 → 每次读的不是同一个格子
            base = n[1][1] if n[1][0] == 'var' else None
            if base is None or base in self.variant:
                return False
            offs = [o for (b, o) in self.mem_w if b == base]
            if not offs:
                return True
            return not mem_conflict(n[2], offs, self.variant)[0]
        if k == 'call':
            if n[1] == 'loop':
                return False
            if n[1] in W_BUILTIN or self.pure(n[1]):
                return all(self.ok(a) for a in n[2])
            return False
        for c in E._children(n):
            if not self.ok(c):
                return False
        return True


def scan_invariants(n, ctx, out, min_w=1.0, entries=1.0, tag=None):
    """最大不变子树（自顶向下，命中即停）。"""
    if n[0] == 'seq':
        for c in n[1]:
            scan_invariants(c, ctx, out, min_w, entries, tag)
        return
    if n[0] == 'assign':
        scan_invariants(n[3], ctx, out, min_w, entries, tag)
        if n[2][0] == 'idx':
            scan_invariants(n[2][2], ctx, out, min_w, entries, tag)
        return
    if ctx.ok(n):
        w = expr_weight(n)
        if w >= min_w and not _all_literal(n):
            out.append((n, w, tag))
        return
    for c in E._children(n):
        scan_invariants(c, ctx, out, min_w, entries, tag)


def norm_key(n):
    out = []

    def go(x):
        k = x[0]
        if k == 'num':
            out.append('#%g' % x[1])
        elif k == 'var':
            out.append(x[1])
        elif k == 'idx':
            go(x[1]); out.append('['); go(x[2]); out.append(']')
        elif k == 'bin':
            out.append('('); go(x[2]); out.append(x[1]); go(x[3]); out.append(')')
        elif k == 'neg':
            out.append('-'); go(x[1])
        elif k == 'call':
            out.append(x[1] + '('); [go(a) for a in x[2]]; out.append(')')
        elif k in ('and', 'or'):
            go(x[1]); out.append(k); go(x[2])
        elif k == 'tern':
            go(x[1]); out.append('?'); go(x[2]); out.append(':'); go(x[3] if x[3] else ('num', 0.0))
        else:
            out.append('?')
    go(n)
    return ''.join(out)


def scan_cse(fn_body, out, min_w=1.5):
    """同一层语句块里的重复子表达式（保守：该层内没有写任何读到的变量才报）。"""
    blocks = []

    def go(n):
        if n[0] == 'seq':
            blocks.append(n)
            for s in n[1]:
                go(s)
            return
        if n[0] == 'assign':
            go(n[3])
            if n[2][0] == 'idx':
                go(n[2][2])
            return
        if n[0] == 'call' and n[1] == 'loop':
            for a in n[2]:
                go(a)
            return
        for c in E._children(n):
            go(c)
    go(fn_body)

    for blk in blocks:
        stmts = blk[1]
        wr = []
        for s in stmts:
            wr.append(set(t[1] for t in targets(s) if t[0] == 'v'))
        seen, dup = {}, []

        def collect(x, si):
            if x[0] == 'assign':
                collect(x[3], si)
                return
            if x[0] == 'seq':
                return
            if (x[0] == 'call' and x[1] == 'loop') or x[0] == 'tern':
                for c in E._children(x):
                    collect(c, si)
                return
            w = expr_weight(x)
            if w >= min_w and not _all_literal(x):
                k = norm_key(x)
                if k in seen:
                    dup.append((x, w, seen[k][1], si))
                else:
                    seen[k] = (x, si)
            for c in E._children(x):
                collect(c, si)
        for si, s in enumerate(stmts):
            collect(s, si)
        for (x, w, si1, si2) in dup[:8]:
            vs, _ms = reads_of(x)
            between = set()
            for k in range(si1, min(si2, len(stmts))):
                between |= wr[k]
            if not (vs & between):
                out.append((x, w, 'CSE'))


def reads_of(n):
    vs, ms = set(), []

    def go(x):
        if x[0] == 'var':
            vs.add(x[1])
        elif x[0] == 'idx':
            go(x[1])
            ms.append((x[1][1] if x[1][0] == 'var' else None, x[2]))
            go(x[2])
        else:
            for c in E._children(x):
                go(c)
    go(n)
    return vs, ms


SEED_SIGNAL = {'spl0', 'spl1', 'S_OL', 'S_OR', 'S_OUT_L', 'S_OUT_R'}


def signal_taint(fmap, root):
    """上下文不敏感的信号污染分析：算出每个函数里哪些名字（含形参）携带音频信号。
    用途：把 `in` 这类信号形参排除出「常量」集合，避免把 `p[K] * in` 误报成配置期常量。"""
    reach, edges, fm = reachable(fmap, root)
    sv = {f: set() for f in fm}
    ret_sig = {f: bool(reads_of(fm[f].body)[0] & SEED_SIGNAL) for f in fm}

    def tainted(e, f):
        vs, _ms = reads_of(e)
        if vs & (sv[f] | SEED_SIGNAL):
            return True
        cs = []
        E._walk(e, lambda x: cs.append(x) if x[0] == 'call' and x[1] != 'loop' else None)
        for c in cs:
            if c[1] in fm and (ret_sig.get(c[1]) or any(tainted(a, f) for a in c[2])):
                return True
        return False

    changed = True
    while changed:
        changed = False
        for f in sorted(reach):
            def go(x):
                nonlocal changed
                if x[0] == 'assign' and x[2][0] == 'var':
                    if tainted(x[3], f) and x[2][1] not in sv[f]:
                        sv[f].add(x[2][1])
                        changed = True
                if x[0] == 'call' and x[1] in fm:
                    ps = fm[x[1]].params
                    for i, a in enumerate(x[2]):
                        if i < len(ps) and tainted(a, f) and ps[i] not in sv[x[1]]:
                            sv[x[1]].add(ps[i])
                            changed = True
                if x[0] == 'assign' and x[2][0] == 'idx' and tainted(x[2][2], f):
                    pass
            E._walk(fm[f].body, go)
    return sv


def local_cc(fn, psw_names, psw_mem, fm, edges, sigv=None):
    """函数内「单次调用内常量」变量集：参数 + 每个赋值 RHS 都不依赖每样本变量的局部变量。
    用来把「p_offset → p → p[P_ODD_FINAL]」这类间接寻址也纳入候选（置信度中）。"""
    ccb = set(fn.params) - (sigv or set())
    memw = [(b, o) for b, os in psw_mem.items() for o in os]
    assigns = {}

    def scan(x):
        if x[0] == 'assign' and x[2][0] == 'var':
            # 复合赋值（+= -= *= …）依赖上一次的值，一律不认作常量
            assigns.setdefault(x[2][1], []).append(None if x[1] != '=' else x[3])
    E._walk(fn.body, scan)
    assigns = {v: rhss for v, rhss in assigns.items() if all(r is not None for r in rhss)}
    changed = True
    while changed:
        changed = False
        ctx = Ctx(psw_names - ccb, memw, fm, edges)
        for v, rhss in assigns.items():
            if v in ccb:
                continue
            if all(ctx.ok(r) for r in rhss):
                ccb.add(v)
                changed = True
    return ccb


def parse_assume(a):
    """--assume 函数名=进入次数[:圈数1,圈数2,...]"""
    out = {}
    for i, tok in enumerate(a):
        if tok == '--assume' and i + 1 < len(a):
            spec = a[i + 1]
            if '=' not in spec:
                continue
            fn, rest = spec.split('=', 1)
            trips = []
            if ':' in rest:
                e, ts = rest.split(':', 1)
                trips = [float(x) for x in ts.split(',') if x.strip()]
            else:
                e = rest
            out[fn] = (float(e), trips)
    return out


def locate(src_lines, fn_line, expr_text):
    """行号表缺失时的兜底：在函数定义行往后找第一个含该表达式片段的行。"""
    key = expr_text.replace(' ', '').replace('(', '').replace(')', '')[:20]
    if len(key) < 4:
        return 0
    for i in range(max(0, fn_line - 1), min(fn_line + 500, len(src_lines))):
        if key in src_lines[i].replace(' ', '').replace('(', '').replace(')', ''):
            return i + 1
    return 0


def detect(fmap, root, inline, entries, trips, lmap, min_save=0.5, src_lines=None):
    reach, edges, fm = reachable(fmap, root)
    wclos = write_closure(fm, edges)
    cands = []

    psw_names, psw_mem = set(), {}
    for f in reach:
        for t in wclos.get(f, set()):
            if t[0] == 'v':
                psw_names.add(t[1])
            else:
                psw_mem.setdefault(t[1], [None])
    for f in reach:
        def scan(x):
            if x[0] == 'assign' and x[2][0] == 'idx' and x[2][1][0] == 'var':
                psw_mem.setdefault(x[2][1][1], []).append(x[2][2])
        E._walk(fm[f].body, scan)

    sigv = signal_taint(fmap, root)

    def LN(node, f, txt):
        ln = lineof(lmap, node)
        if ln or not src_lines:
            return ln
        return locate(src_lines, fm[f].line, txt)     # 兜底：按文本在行附近反查

    for f in sorted(reach):
        fn = fm[f]
        ent = 1.0 if f == '@sample' else entries.get(f, 0.0)
        loops = loop_nodes(fn.body)
        # ---- D1 / D3：循环内不变量 / 不变分支 ----
        for oi, lp in enumerate(loops):
            trip, e2 = trips.get((f, oi), (None, ent))
            body = lp[2][1] if len(lp[2]) > 1 and lp[2][1] is not None else ('seq', [])
            variant, mem_w = set(), []

            def scan2(x):
                for t in targets(x):
                    if t[0] == 'v':
                        variant.add(t[1])
                    elif t[0] == 'm':
                        mem_w.append((t[1], t[2]))
            if body[0] == 'seq':
                for s in body[1]:
                    E._walk(s, scan2)
            else:
                E._walk(body, scan2)
            for c in sorted(calls_in(body, set())):
                for t in wclos.get(c, set()):
                    if t[0] == 'v':
                        variant.add(t[1])
                    else:
                        mem_w.append((t[1], None))
            ctx = Ctx(variant, mem_w, fm, edges)
            found = []
            scan_invariants(body, ctx, found)
            for (node, w, _t) in found:
                br = is_test(node)
                saving = None if trip is None else ent * (trip - 1.0) * w
                cands.append(dict(kind='D3' if br else 'D1', fn=f,
                                  line=LN(node, f, snippet(node)), expr=snippet(node), w=w,
                                  trip=trip, entries=ent, saving=saving,
                                  note='循环内不变分支 → 分支外提 / 循环分裂' if br
                                  else '循环内不变量 → 提到循环外'))
        # ---- D4：重复子表达式 ----
        found = []
        scan_cse(fn.body, found)
        for (node, w, _t) in found:
            cands.append(dict(kind='D4', fn=f, line=LN(node, f, snippet(node)), expr=snippet(node),
                              w=w, trip=None, entries=ent, saving=ent * w,
                              note='重复子表达式 → CSE（需确认两次求值间无写入）'))
        # ---- D2：每样本重算的配置期常量（A 档严格 / B 档含函数内常量传播）----
        memw = [(b, o) for b, os in psw_mem.items() for o in os]
        seen_ids = set()
        ctxA = Ctx(psw_names, memw, fm, edges)
        found = []
        scan_invariants(fn.body, ctxA, found, min_w=2.0)
        for (node, w, _t) in found:
            seen_ids.add(id(node))
            cands.append(dict(kind='D2', fn=f, line=LN(node, f, snippet(node)), expr=snippet(node),
                              w=w, trip=None, entries=ent, saving=ent * w, conf='高',
                              save_call=w,
                              note='每样本重算的配置期常量（只依赖 @init 期量）→ 搬进 @init / s_add_*'))
        ccb = local_cc(fn, psw_names, psw_mem, fm, edges, sigv.get(f))
        ctxB = Ctx((psw_names - ccb) | (sigv.get(f) or set()), memw, fm, edges)
        found = []
        scan_invariants(fn.body, ctxB, found, min_w=2.0)
        for (node, w, _t) in found:
            if id(node) in seen_ids:
                continue
            cands.append(dict(kind='D2', fn=f, line=LN(node, f, snippet(node)), expr=snippet(node),
                              w=w, trip=None, entries=ent, saving=ent * w, conf='中',
                              save_call=w,
                              note='每样本重算的常量（依赖参数/间接寻址，需人工确认跨样本不变）'))
    for c in cands:
        c.setdefault('conf', '高')
        if c['kind'] in ('D1', 'D3'):
            c['save_call'] = None if c['trip'] is None else (c['trip'] - 1.0) * c['w']
        c.setdefault('save_call', c['w'])
    out = [c for c in cands if (c['saving'] or 0.0) >= min_save
           or (c['saving'] is None and (c['save_call'] or 0.0) >= min_save)]
    out.sort(key=lambda c: -(c['saving'] if c['saving'] is not None else -1.0))
    return out, reach, edges, fm


def snippet(n, lim=74):
    out = []

    def go(x):
        k = x[0]
        if k == 'num':
            out.append('%g' % x[1])
        elif k == 'var':
            out.append(x[1])
        elif k == 'idx':
            go(x[1]); out.append('['); go(x[2]); out.append(']')
        elif k == 'bin':
            out.append('('); go(x[2]); out.append(' %s ' % x[1]); go(x[3]); out.append(')')
        elif k == 'neg':
            out.append('-'); go(x[1])
        elif k == 'not':
            out.append('!'); go(x[1])
        elif k == 'tern':
            go(x[1]); out.append(' ? '); go(x[2]); out.append(' : ')
            go(x[3] if x[3] else ('num', 0.0))
        elif k in ('and', 'or'):
            go(x[1]); out.append(' %s ' % ('&&' if k == 'and' else '||')); go(x[2])
        elif k == 'call':
            out.append(x[1] + '('); out.append(', '.join(snippet(a, 28) for a in x[2])); out.append(')')
        elif k == 'assign':
            go(x[2]); out.append(' %s ' % x[1]); go(x[3])
        elif k == 'seq':
            out.append('{ … }')
        else:
            out.append('?')
    go(n)
    s = ''.join(out)
    return s if len(s) <= lim else s[:lim - 1] + '…'


# =====================================================================
#  5. 命令
# =====================================================================
# =====================================================================
#  5. 预设 / 配置注入
# =====================================================================
_FINAL = re.compile(r'^\s*s_finalize\(\);\s*$')
_CODE = re.compile(r'^//\s?((?:s|set_p)_\w+\s*\(.*)$')


def _first_stmt(text):
    """取第一条完整语句（括号配平到分号），丢掉尾注释；不完整返回 None。"""
    d = 0
    for i, ch in enumerate(text):
        if ch == '(':
            d += 1
        elif ch == ')':
            d -= 1
        elif ch == ';' and d == 0:
            return text[:i + 1].strip()
    return None


def extract_block(lines, i0):
    """从第 i0 行（[备份] 标记行）往后收集被注释掉的配置语句，到 s_finalize(); 或下一个 [备份] 为止。
    只认 `// s_…(…);` 与 `// set_p_…(…);`（`//` 后至多一个空格）——说明文字与例子（缩进更深）不会混进来。"""
    out = []
    for l in lines[i0 + 1:]:
        if _FINAL.match(l) or (l.lstrip().startswith('//') and '[备份]' in l):
            break
        m = _CODE.match(l)
        if m:
            st = _first_stmt(m.group(1))
            if st:
                out.append(st)
    return out


def list_presets(src):
    """[(标题, 行号, 语句数)]"""
    lines = src.split('\n')
    return [(l.lstrip('/ ').strip(), i + 1, len(extract_block(lines, i)))
            for i, l in enumerate(lines) if l.lstrip().startswith('//') and '[备份]' in l]


def preset_cfg(src, name):
    lines = src.split('\n')
    hit = [i for i, l in enumerate(lines)
           if l.lstrip().startswith('//') and '[备份]' in l and name.lower() in l.lower()]
    if not hit:
        raise ValueError('找不到名字含 %r 的 [备份] 预设块（presets 命令可列出）' % name)
    if len(hit) > 1:
        raise ValueError('名字 %r 匹配到 %d 个 [备份] 块，请写得更具体：%s' % (
            name, len(hit), ' | '.join(lines[i].lstrip('/ ').strip()[:30] for i in hit)))
    cfg = extract_block(lines, hit[0])
    if not cfg:
        raise ValueError('[备份] 块 %r 里没有可解注释的配置语句' % name)
    return cfg


def cfg_from_file(path):
    out = []
    for raw in E._read(path).split('\n'):
        l = raw.strip()
        if not l:
            continue
        if l.startswith('//'):
            m = _CODE.match(l)
            if not m:
                continue
            l = m.group(1)
        l = l.split('//', 1)[0].strip()
        if l:
            out.append(l)
    if not out:
        raise ValueError('配置文件 %s 里没有语句' % path)
    return out


def inject_cfg(src, cfg):
    """把配置语句并进最后一个独占一行的 `s_finalize();` 所在行：行数与其后所有行号都不变。"""
    lines = src.split('\n')
    idx = [i for i, l in enumerate(lines) if _FINAL.match(l)]
    if not idx:
        raise ValueError('找不到独占一行的 s_finalize();，无法注入总线配置')
    i = idx[-1]
    lines[i] = ' '.join(cfg) + ' ' + lines[i].strip()
    return '\n'.join(lines)


# =====================================================================
#  6. 命令
# =====================================================================
def setup(path, samples, cfg=None):
    src, fmap, root, lmap = load_eel(path, cfg)
    ns, sites, C, calls = build_profiled(src)
    return src, fmap, root, lmap, ns, sites, C, calls


def measure(path, samples=2000, cfg=None):
    """跑三种信号，返回校准后的成本表（单位/样本）。profile / compare / calib 共用。"""
    src, fmap, root, lmap, ns, sites, C, calls = setup(path, samples, cfg)
    res = {}
    for (tag, sig) in signals(samples):
        res[tag] = run_samples(ns, C, calls, [a for a, b in sig], [b for a, b in sig])
    reach, edges, fm = reachable(fmap, root)
    agg = {tag: aggregate(sites, res[tag][0], res[tag][1], fm) for tag in res}
    totals = {tag: sum(agg[tag][0].values()) for tag in res}          # 未校准
    per, callps = res['噪声']
    inline, entries = agg['噪声']
    return dict(src=src, fmap=fmap, root=root, lmap=lmap, sites=sites, per=per, reach=reach,
                edges=edges, fm=fm, inline=inline, entries=entries, totals=totals,
                ifc=if_cost(sites, per), nsite=len(sites), agg=agg)


def worst(m):
    return max(m['totals'].values()) * CAL


def report_budget(total, budget=None, ns_per_unit=None, srate=48000.0):
    """[4] 预算 / 实时占用；返回 True 表示超预算。"""
    print('\n==== [4] 预算 / 实时占用（最坏信号 %.1f 单位/样本）====' % total)
    over = False
    if budget:
        over = total > budget
        print('  预算 %.1f 单位/样本：用掉 %.1f%%，%s %.1f' % (
            budget, 100.0 * total / budget, '超出' if over else '余量', abs(budget - total)))
    if ns_per_unit:
        ns = total * ns_per_unit
        print('  按 %.4f ns/单位：%.1f ns/样本 → %.0f Hz 下一路实时占用约 %.2f%%'
              '（ns/单位须来自同一台机器、同一宿主的实测，见 calib）' % (
                  ns_per_unit, ns, srate, ns * srate / 1e9 * 100.0))
    if not budget and not ns_per_unit:
        print('  （未给 --budget / --ns-per-unit：只有模型单位，不折算实时占用）')
    return over


def cmd_profile(path, samples=2000, top=15, cfg=None, tag=None, budget=None, ns_per_unit=None,
                as_json=False):
    m = measure(path, samples, cfg)
    sites, per, fm, reach = m['sites'], m['per'], m['fm'], m['reach']
    inline, entries, totals = m['inline'], m['entries'], m['totals']
    total = sum(inline.values())
    if as_json:
        out = dict(file=path, preset=tag, samples=samples, cal=CAL,
                   totals={k: v * CAL for k, v in totals.items()}, worst=worst(m),
                   functions=[dict(name=f, units=u * CAL, entries=entries.get(f, 0.0))
                              for f, u in sorted(inline.items(), key=lambda x: -x[1])[:top]])
        if budget:
            out['budget'] = budget
            out['over_budget'] = worst(m) > budget
        if ns_per_unit:
            out['ns_per_sample'] = worst(m) * ns_per_unit
        print(json.dumps(out, ensure_ascii=False, indent=1))
        return dict(total=total, inline=inline, entries=entries, over=bool(budget and worst(m) > budget))
    print('转译 + 插桩：%d 个计数点；初始化完成（信号 %d 样本 ×3 种；校准系数 %.3f）'
          % (m['nsite'], samples, CAL))
    if cfg:
        print('配置注入：%s（%d 条语句，写在 s_finalize(); 同一行，行号不变）' % (tag or '--cfg', len(cfg)))
    print('\n==== [1] 每样本成本总账 ====')
    for t in totals:
        print('  %-8s %9.1f 单位/样本' % (t, totals[t] * CAL))
    spread = max(totals.values()) - min(totals.values())
    if total and spread / max(totals.values()) > 0.005:
        print('  %-8s %9.1f 单位/样本   （信号相关：三种信号差 %.1f）' % (
            '最坏', worst(m), spread * CAL))
    hot = sorted(inline.items(), key=lambda x: -x[1])
    print('\n==== [2] 热点 top-%d（信号=噪声；已乘校准系数 %.3f） ====' % (top, CAL))
    print('  %-32s %10s %10s %8s %9s' % ('函数', '单位/样本', '进入/样本', '占比', '单次'))
    for f, u in hot[:top]:
        e = entries.get(f, 0.0)
        print('  %-32s %10.1f %10.2f %7.1f%% %9.1f' % (
            f, u * CAL, e, 100.0 * u / total if total else 0, (u / e if e > 1e-9 else u) * CAL))
    ic = m['ifc']
    print('\n==== [2b] 分支判定开销（实测：If 语句计数 × 权重） ====')
    print('  %-32s %10s %10s %8s' % ('函数', '判定/样本', '函数总/样本', '占比'))
    for f, u in sorted(inline.items(), key=lambda x: -x[1])[:6]:
        if u <= 0:
            continue
        print('  %-32s %10.1f %10.1f %7.1f%%' % (f, ic.get(f, 0.0) * CAL, u * CAL,
                                                 100.0 * ic.get(f, 0.0) / u))
    un = sorted([f for f in reach if entries.get(f, 0.0) == 0.0 and f != '@sample'])
    print('\n==== [3] 静态可达但当前预设未执行：%d 个 ====' % len(un))
    print('  ' + ', '.join(un[:24]) + (' …' if len(un) > 24 else ''))
    over = False
    if budget or ns_per_unit:
        over = report_budget(worst(m), budget, ns_per_unit)
    return dict(total=total, inline=inline, entries=entries, over=over)


def cmd_compare(old_p, new_p, samples=2000, top=15, cfg=None, tag=None, max_inc=None, as_json=False):
    a, b = measure(old_p, samples, cfg), measure(new_p, samples, cfg)
    names = sorted(set(a['inline']) | set(b['inline']))
    rows = []
    for f in names:
        ua, ub = a['inline'].get(f, 0.0) * CAL, b['inline'].get(f, 0.0) * CAL
        rows.append((f, ua, ub, ub - ua, a['entries'].get(f, 0.0), b['entries'].get(f, 0.0)))
    rows = [r for r in rows if abs(r[3]) >= 0.05 or abs(r[5] - r[4]) >= 0.005]
    rows.sort(key=lambda r: -abs(r[3]))
    wa, wb = worst(a), worst(b)
    pct = 100.0 * (wb - wa) / wa if wa else 0.0
    bad = max_inc is not None and pct > max_inc
    if as_json:
        print(json.dumps(dict(old=old_p, new=new_p, preset=tag, samples=samples,
                              old_worst=wa, new_worst=wb, delta=wb - wa, delta_pct=pct,
                              totals_old={k: v * CAL for k, v in a['totals'].items()},
                              totals_new={k: v * CAL for k, v in b['totals'].items()},
                              functions=[dict(name=r[0], old=r[1], new=r[2], delta=r[3],
                                              entries_old=r[4], entries_new=r[5]) for r in rows[:top]],
                              over_threshold=bad), ensure_ascii=False, indent=1))
        return bad
    print('==== 成本对比：%s → %s ====' % (old_p, new_p))
    print('配置：%s；每种信号 %d 样本；校准系数 %.3f；单位 = 每样本模型单位' % (
        tag or ('--cfg' if cfg else '各文件自带（未注入）'), samples, CAL))
    print('\n  %-8s %10s %10s %10s %8s' % ('信号', '旧', '新', '差', '差%'))
    for t in a['totals']:
        x, y = a['totals'][t] * CAL, b['totals'][t] * CAL
        print('  %-8s %10.1f %10.1f %+10.1f %+7.2f%%' % (t, x, y, y - x, 100.0 * (y - x) / x if x else 0.0))
    print('  %-8s %10.1f %10.1f %+10.1f %+7.2f%%' % ('最坏', wa, wb, wb - wa, pct))
    print('\n==== 逐函数变化（信号=噪声；|差| ≥ 0.05 或进入次数变；按 |差| 排序，前 %d）====' % top)
    print('  %-30s %9s %9s %9s %8s %8s' % ('函数', '旧', '新', '差', '旧进入', '新进入'))
    for f, ua, ub, d, ea, eb in rows[:top]:
        mark = '  新增' if f not in a['inline'] else ('  移除' if f not in b['inline'] else '')
        print('  %-30s %9.1f %9.1f %+9.1f %8.2f %8.2f%s' % (f, ua, ub, d, ea, eb, mark))
    if not rows:
        print('  （无差异：每样本成本逐函数相同）')
    if max_inc is not None:
        print('\n  门槛：最坏信号总量增幅 %.2f%% %s %.2f%% → %s' % (
            pct, '>' if bad else '≤', max_inc, '不通过' if bad else '通过'))
    return bad


def cmd_anchor(path, samples=2000, cfg=None, tag=None):
    m = measure(path, samples, cfg)
    ent, inl = m['entries'], m['inline']
    need = ('process_engine_atomic', 'process_engine_atomic_dual')
    for f in need:
        if f not in inl or ent.get(f, 0.0) <= 1e-9:
            raise ValueError('项目里没有被执行的 %s，无法按该锚点标定（引擎改名了？）' % f)
    raw1 = inl[need[0]] / ent[need[0]]
    raw2 = inl[need[1]] / ent[need[1]]
    k = ANCHOR_SINGLE / raw1
    print('锚点：%s 单次 = %.2f 模型单位（目标 %.0f）→ 建议 CAL = %.4f（当前 %.4f）' % (
        need[0], raw1, ANCHOR_SINGLE, k, CAL))
    print('留出：%s 单次 = %.1f（按建议 CAL）；项目实测 %.0f；偏差 %+.1f%%' % (
        need[1], raw2 * k, HOLDOUT_DUAL, 100.0 * (raw2 * k - HOLDOUT_DUAL) / HOLDOUT_DUAL))
    print('当前 CAL 下：单次 %.1f / 双通道 %.1f' % (raw1 * CAL, raw2 * CAL))
    if abs(k - CAL) / CAL > 0.003:
        print('→ 当前 CAL 与建议值相差 %.1f%%：权重表或引擎结构变了，需要重标（改 CAL，并在维护记录里写明）'
              % (100.0 * abs(k - CAL) / CAL))
    else:
        print('→ 当前 CAL 与建议值一致（<0.3%）')
    return k


def cmd_calib(path, cpu_pct, samples=2000, cfg=None, tag=None, srate=48000.0):
    m = measure(path, samples, cfg)
    w = worst(m)
    if w <= 0:
        raise ValueError('测得成本为 0，无法标定')
    k = (cpu_pct / 100.0) / srate * 1e9 / w
    print('配置：%s；最坏信号 %.1f 单位/样本；实测占用 %.2f%%（%.0f Hz 一路）' % (
        tag or ('--cfg' if cfg else '文件自带'), w, cpu_pct, srate))
    print('→ ns/单位 = %.5f    （之后 profile --ns-per-unit %.5f 即可把任何版本折成实时占用）' % (k, k))
    print('  只在同一台机器、同一宿主、同一类负载下可信；换机器必须重标。单点标定无法给误差，'
          '至少再用另一个配置（如开 / 不开总线）复核一次：两点推出的 ns/单位应接近。')
    return k


def bind_trips(sites, per, fm, reach, entries):
    pyfors = {}
    for s in sites:
        if s.kind == 'For':
            pyfors.setdefault(s.fn, []).append(s)
    trips, warns = {}, []
    for f in sorted(reach):
        eel_loops = loop_nodes(fm[f].body)
        pf = pyfors.get('_sample' if f == '@sample' else 'f_' + f, [])
        if len(pf) != len(eel_loops):
            warns.append('%s(loop %d ≠ for %d)' % (f, len(eel_loops), len(pf)))
            continue
        ent = 1.0 if f == '@sample' else entries.get(f, 0.0)
        for i, s in enumerate(pf):
            e = per[s.idx]
            it = per[s.iter_site] if s.iter_site is not None else 0.0
            trips[(f, i)] = ((it / e) if e > 1e-9 else 0.0, ent)
    return trips, warns


def cmd_find(path, samples=2000, top=25, min_save=0.5, assume=None, cfg=None, tag=None):
    src, fmap, root, lmap, ns, sites, C, calls = setup(path, samples, cfg)
    if cfg:
        print('配置注入：%s（%d 条语句，写在 s_finalize(); 同一行，行号不变）' % (tag or '--cfg', len(cfg)))
    sig = signals(samples)[0][1]
    per, callps = run_samples(ns, C, calls, [a for a, b in sig], [b for a, b in sig])
    reach, edges, fm = reachable(fmap, root)
    inline, entries = aggregate(sites, per, callps, fm)
    trips, warns = bind_trips(sites, per, fm, reach, entries)
    if warns:
        print('⚠ 圈数绑定跳过：' + '；'.join(warns))
    if assume:
        for fn, (e, ts) in assume.items():
            entries[fn] = e
            for i, lp in enumerate(loop_nodes(fm[fn].body)):
                trips[(fn, i)] = (ts[i] if i < len(ts) else (ts[-1] if ts else None), e)
        print('--assume：' + '；'.join('%s×%.2f' % (k, v[0]) for k, v in sorted(assume.items())))
    cands, reach, edges, fm = detect(fmap, root, inline, entries, trips, lmap, min_save,
                                     src.split('\n'))
    total = sum(inline.values())
    print('每样本总量 %.1f 单位（校准后，默认预设）；候选 %d 条（节省 ≥ %.1f）'
          % (total * CAL, len(cands), min_save))
    print('\n==== 优化候选（按预计节省 单位/样本 排序） ====')
    print('  %-3s %-24s %6s %-46s %6s %9s %9s' % (
        '类', '函数', '行', '表达式', '单次', '节省/样本', '节省/次'))
    for c in cands[:top]:
        sv = '未执行' if c['saving'] is None else '%.1f' % (c['saving'] * CAL)
        sc = '—' if c.get('save_call') is None else '%.1f' % (c['save_call'] * CAL)
        print('  %-3s %-24s %6d %-46s %6.1f %9s %9s' % (
            c['kind'], c['fn'][:24], c['line'], c['expr'][:46], c['w'] * CAL, sv, sc))
    tot = 0.0
    byfn = {}
    for c in cands:
        if c['saving']:
            byfn.setdefault(c['fn'], 0.0)
            byfn[c['fn']] += c['saving']
    for fn_, v in byfn.items():
        tot += min(v, inline.get(fn_, 0.0))       # 单函数节省不可能超过它自己的实测开销
    print('\n  候选合计（上限；条目间重叠，且已按「单函数不超过自身实测开销」封顶）：'
          '%.1f 单位/样本 = 总量的 %.1f%%' % (tot * CAL, 100.0 * tot / total if total else 0))
    return cands


SELFTEST = '''desc: x176_hotspot selftest
@init
CFG_N = 32.0;
CFG_K = 0.7;
p_base = 100.0;
p_state = 0.0;
i = 0.0;
loop(CFG_N, p_state[i] = 0.0; i += 1.0; );
function puref(x) ( floor(x / 3.0); );
@sample
acc = 0.0;
i = 0.0;
loop(CFG_N,
  acc += spl0 * (CFG_K * 2.0);
  acc += p_base[i] * (CFG_N - 1.0);
  i += 1.0;
);
i = 0.0;
loop(CFG_N,
  CFG_N > 4.0 ? ( acc += 0.5; ) : ( acc -= 0.5; );
  i += 1.0;
);
g = CFG_K * CFG_N + 2.5;
u = (spl0 + 1.0) * 3.0;
v = (spl0 + 1.0) * 3.0;
// ---- 反例（都不许报）----
neg_sig = CFG_K * spl0;                       // 依赖信号 → 不是配置期常量
i = 0.0;
loop(CFG_N, neg_cnt = i * 2.0; i += 1.0; );   // i 是循环计数器 → 不是循环内不变量
spl0 = acc + g + u + v + neg_sig + neg_cnt;
spl1 = spl0;
'''


SELFTEST2 = """desc: x176_hotspot selftest 2
@init
function s_finalize() ( 0.0; );
function s_set_on(v) ( bus_on = v; );
function set_p_send(a, b, c, d) ( 0.0; );
bus_on = 0.0;
// ---------------------------------------------------------------- 预设区
// [备份] Room v1 —— 测试用
// ⚠ 说明文字不许被当成配置
// s_set_on(1.0);          // 开
//   s_set_on(9.0);        // 缩进更深的是例子，不许收进来
// set_p_send(0, 1, 0.5, 0.5);
// [备份] Other v1
// s_set_on(2.0);
s_finalize();
@sample
acc = spl0;
bus_on > 0.0 ? (
  i = 0.0;
  loop(16, acc += i * 0.5 * spl0; i += 1.0; );
);
spl0 = acc;
spl1 = acc;
"""


def cmd_selftest():
    d = tempfile.mkdtemp(prefix='x176_hotspot_selftest_')
    p = os.path.join(d, 'fixture.txt')
    with open(p, 'w') as f:
        f.write(SELFTEST)
    print('—— 合成 fixture（D1/D2/D3/D4 各一处已知模式 + 两处反例）——')
    cmd_profile(p, samples=200, top=6)
    print()
    cands = cmd_find(p, samples=200, top=15, min_save=0.0)
    txt = [(c['kind'], c['expr']) for c in cands]
    ok = True

    def want(kind, frag):
        nonlocal ok
        hit = any(k == kind and frag in e for k, e in txt)
        print('  [%s] 期望命中 %s %-28s %s' % ('PASS' if hit else 'FAIL', kind, frag,
                                              '✓' if hit else '未报出'))
        ok = ok and hit

    def ban(frag):
        nonlocal ok
        hit = any(frag in e for _k, e in txt)
        print('  [%s] 期望不报 %-32s %s' % ('PASS' if not hit else 'FAIL', frag,
                                            '✓' if not hit else '误报了'))
        ok = ok and not hit

    def check(name, cond):
        nonlocal ok
        print('  [%s] %s' % ('PASS' if cond else 'FAIL', name))
        ok = ok and bool(cond)

    print('\n==== 验收自检 ====')
    want('D1', 'CFG_K * 2')          # 循环内不变量
    want('D1', 'CFG_N - 1')          # 循环内不变量
    want('D3', 'CFG_N > 4')          # 循环内不变分支
    want('D2', 'CFG_K * CFG_N')      # 每样本重算的配置期常量
    want('D4', 'spl0 + 1')           # 重复子表达式
    ban('CFG_K * spl0')              # 反例 1：依赖信号，不许报成配置期常量
    ban('i * 2')                     # 反例 2：循环计数器，不许报成循环内不变量

    # ---- 1.0：预设注入 / compare / 预算 ----
    q = os.path.join(d, 'fixture2.txt')
    with open(q, 'w') as f:
        f.write(SELFTEST2)
    src2 = SELFTEST2
    ps = list_presets(src2)
    check('presets：列出 2 个 [备份] 块，语句数 2 / 1', [x[2] for x in ps] == [2, 1])
    cfg = preset_cfg(src2, 'room')
    check('preset 只收 `// s_…;` 与 `// set_p_…;`，去尾注释、不收说明与缩进例子',
          cfg == ['s_set_on(1.0);', 'set_p_send(0, 1, 0.5, 0.5);'])
    check('preset 名字歧义 / 不存在 → ValueError',
          all(_raises(lambda n=n: preset_cfg(src2, n)) for n in ('v1', 'nosuch')))
    inj = inject_cfg(src2, cfg)
    li = [i for i, l in enumerate(src2.split('\n')) if _FINAL.match(l)][-1]
    check('注入后行数不变，且其后行号不动',
          inj.count('\n') == src2.count('\n') and inj.split('\n')[li + 1:] == src2.split('\n')[li + 1:])
    check('没有 s_finalize(); 时拒绝注入', _raises(lambda: inject_cfg('@init\n@sample\n', cfg)))
    base = measure(q, 200)
    withb = measure(q, 200, cfg)
    check('开总线后每样本成本上升（%.1f → %.1f）' % (worst(base), worst(withb)), worst(withb) > worst(base) + 5.0)
    check('不注入 = 自身比自身，逐函数差为 0', worst(measure(q, 200)) == worst(base))
    check('报告预算：超预算返回 True、余量返回 False',
          report_budget(100.0, 50.0) is True and report_budget(100.0, 500.0) is False)
    print()
    bad = cmd_compare(q, q, samples=200, cfg=None, max_inc=1.0)
    check('compare 自身比自身：门槛通过', bad is False)
    bad2 = cmd_compare(q, q, samples=200, cfg=cfg, tag='room', max_inc=1.0)
    check('compare 同配置自比：门槛通过', bad2 is False)
    kk = cmd_calib(q, 2.0, samples=200, cfg=cfg, tag='room')
    check('calib 反推 ns/单位 为正数', kk > 0)
    # 表达式级三元计分支：同一段代码只差一个死三元，成本差应约为 (分支 1 + 比较 1 + 变量 0.35) × CAL
    t3a = os.path.join(d, 'tern_a.txt')
    t3b = os.path.join(d, 'tern_b.txt')
    body = 'desc: t\n@init\n@sample\nx = spl0 * 2.0;\n%s\nspl0 = y;\nspl1 = y;\n'
    open(t3a, 'w').write(body % 'y = (spl0 > 100.0 ? x : 0.0);')
    open(t3b, 'w').write(body % 'y = x;')
    dt = worst(measure(t3a, 100)) - worst(measure(t3b, 100))
    check('表达式级三元计分支：死三元的成本差 %.2f 在 [1.5, 3.0] 内' % dt, 1.5 <= dt <= 3.0)
    # compare 真有差异时：门槛判不通过
    q2 = os.path.join(d, 'fixture2_on.txt')
    open(q2, 'w').write(SELFTEST2.replace('bus_on = 0.0;\n// ----', 'bus_on = 1.0;\n// ----'))
    check('compare 总线默认开 vs 关：差异为正且超门槛', cmd_compare(q, q2, samples=200, max_inc=1.0) is True)
    check('anchor 在没有 process_engine_atomic 的项目上拒绝标定', _raises(lambda: cmd_anchor(q, 200)))
    print('\n自检结论：%s' % ('全部通过' if ok else '存在未达标项'))
    return 0 if ok else 1


def _raises(fn):
    try:
        fn()
    except ValueError:
        return True
    return False


# =====================================================================
#  7. 命令行
# =====================================================================
_OPTS = {'--samples': int, '--top': int, '--min': float, '--assume': str, '--preset': str, '--cfg': str,
         '--budget': float, '--ns-per-unit': float, '--max-increase': float, '--cpu-pct': float}
_FLAGS = ('--json',)


def parse_args(a):
    pos, opt, i = [], {}, 0
    while i < len(a):
        x = a[i]
        if x in _OPTS:
            if i + 1 >= len(a):
                raise ValueError('%s 缺少参数' % x)
            try:
                opt[x] = _OPTS[x](a[i + 1])
            except ValueError:
                raise ValueError('%s 需要%s，收到 %r' % (x, '整数' if _OPTS[x] is int else
                                                      ('数字' if _OPTS[x] is float else '文本'), a[i + 1]))
            i += 2
        elif x in _FLAGS:
            opt[x] = True
            i += 1
        elif x.startswith('--'):
            raise ValueError('未知选项 %s' % x)
        else:
            pos.append(x)
            i += 1
    return pos, opt


def resolve_cfg(path, opt):
    """--preset / --cfg → (语句列表 | None, 说明标签 | None)"""
    if '--preset' in opt and '--cfg' in opt:
        raise ValueError('--preset 与 --cfg 只能给一个')
    if '--preset' in opt:
        return preset_cfg(E._read(path), opt['--preset']), 'preset ' + opt['--preset']
    if '--cfg' in opt:
        return cfg_from_file(opt['--cfg']), '--cfg ' + opt['--cfg']
    return None, None


def main(argv):
    if len(argv) < 2 or argv[1] in ('-h', '--help'):
        print(__doc__)
        return 2 if len(argv) < 2 else 0
    cmd, rest = argv[1], argv[2:]
    if cmd == 'selftest':
        return cmd_selftest()
    if cmd not in ('profile', 'find', 'compare', 'calib', 'presets', 'anchor'):
        sys.stderr.write('x176_hotspot: 未知命令 %r\n' % cmd)
        print(__doc__)
        return 2
    try:
        pos, opt = parse_args(rest)
        need = 2 if cmd == 'compare' else 1
        if len(pos) != need:
            raise ValueError('%s 需要 %d 个项目文件，收到 %d 个' % (cmd, need, len(pos)))
        for p in pos:
            if not os.path.exists(p):
                raise ValueError('文件不存在：%s' % p)
        samples = opt.get('--samples', 2000)
        if samples < 50:
            raise ValueError('--samples 至少 50')
        if cmd == 'presets':
            ps = list_presets(E._read(pos[0]))
            if not ps:
                print('没有找到 [备份] 预设块')
            for t, ln, n in ps:
                print('  第 %d 行：%s —— 可解注释语句 %d 条' % (ln, t[:60], n))
            return 0
        cfg, tag = resolve_cfg(pos[0], opt)
        if cmd == 'profile':
            r = cmd_profile(pos[0], samples=samples, top=opt.get('--top', 15), cfg=cfg, tag=tag,
                            budget=opt.get('--budget'), ns_per_unit=opt.get('--ns-per-unit'),
                            as_json=opt.get('--json', False))
            return 1 if r['over'] else 0
        if cmd == 'find':
            cmd_find(pos[0], samples=samples, top=opt.get('--top', 25), min_save=opt.get('--min', 0.5),
                     assume=parse_assume(rest), cfg=cfg, tag=tag)
            return 0
        if cmd == 'compare':
            bad = cmd_compare(pos[0], pos[1], samples=samples, top=opt.get('--top', 15), cfg=cfg, tag=tag,
                              max_inc=opt.get('--max-increase'), as_json=opt.get('--json', False))
            return 1 if bad else 0
        if cmd == 'anchor':
            cmd_anchor(pos[0], samples=samples, cfg=cfg, tag=tag)
            return 0
        if '--cpu-pct' not in opt or opt['--cpu-pct'] <= 0:
            raise ValueError('calib 需要 --cpu-pct X（X > 0，真机实测的实时占用百分比）')
        cmd_calib(pos[0], opt['--cpu-pct'], samples=samples, cfg=cfg, tag=tag)
        return 0
    except (ValueError, SyntaxError, OSError) as e:
        sys.stderr.write('x176_hotspot: %s\n' % e)
        return 2


if __name__ == '__main__':
    sys.exit(main(sys.argv))
