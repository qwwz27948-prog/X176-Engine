# -*- coding: utf-8 -*-
"""
x176_verify_tools_1_1_draft —— 补丁级 A/B 对拍：转译器驱动版（草案 1.1 draft）
作者：Hy AI（窗口2）  受 GLM AI(Srosx) 调度  草案版本：1.1 draft（正式版本号由 GLM AI 终审后定）
交付形态：txt（项目惯例：py 走 txt，交 Coolk 转存为 .py）

============================ 它解决什么 ============================
v1 的行为级用「手工直译的 Python 双实现」（tap_A/tap_B 成对写）。三个代价：
  (1) 每改一族 primitive 要人工写一对，成本随族数线性增长；
  (2) 翻译者偏差：双实现由同一个人按同一份理解写出，同错则对拍静默失效；
  (3) 更隐蔽的一条 —— 双实现把「等价」写成了假设而不是结论。
      例：v1 的 itd_B 直接令 A4 = clamp(dl)。于是「A4 由谁写、什么时候写、
      没写会怎样」这个问题在 v1 里根本不可问；而它恰恰是 P-D7c 的真实风险面。
本草案把行为级换成「转译器执行源码本身」：A/B 两侧都走 x176_eel_tools 的
转译器，比较的是两份源码，不再比较两份翻译。

============================ 五层结构 ============================
L0 变更面   自动从 A/B 源码提取被改函数集（token 级），与声明清单比对 → 夹带检测
L1 文本层   diff 块 ↔ rep 锚文本清单 自动双向匹配（有 manifest 时；无则降级为列块）
L2 静态层   复用 x176_eel_tools.lint（两侧都要 0 ERROR）
L3 契约层   【新增】被改函数 + 调用闭包的「读/写/调用/寻址」契约，A/B 差异清单
L4 配置期   【新增】两侧 @init 后 M 数组与全局变量逐位一致（纯运行期补丁的前提）
L5 行为层   转译器驱动的场景矩阵；逐样本输出 + 终态全内存对拍；三种执行模式

============================ 三种执行模式（L5） ============================
full     整文件·定点激励：真实 init + 真实 s_add_* 搭测试 stage + 直接驱动 primitive
xinject  单函数交叉注入：把 B 的被改函数闭包注入 A 的环境（及反向），证明
         「实现是唯一变量，与环境无关」，同时暴露闭包是否完整
pure     纯沙箱：只抽出闭包 + 可达常量，重建最小工程（不支持时如实报错）

============================ 用法 ============================
python x176_verify_tools_1_1_draft.py A.txt B.txt [选项]
  --manifest mf.json    rep 锚文本清单（build/patch 阶段产出；给 L1 做自动匹配）
  --patched f1,f2,...   声明的被改函数清单；L0 与之比对（不写则只打印）
  --only tap,loop       只跑这几族
  --samples N           每场景样本数（默认 2000）
  --mode full,xinject   选执行模式（默认 full,xinject）
  --adversarial         追加「契约差异驱动的对抗场景」（默认开；--no-adv 关）
  --eel PATH            x176_eel_tools 的路径（.py 或 .txt）；默认同目录自动找
退出码：0 = 全绿（WARN 不算失败）；1 = 有 FAIL；2 = 用法/环境错误

============================ 依赖与纪律 ============================
· 依赖 x176_eel_tools 1.0.1（Claude AI，项目编号 1）：只 import / 调用，不修改它。
  用到的是公开接口 compile_eel / split_sections / Parser / _prep / Gen / lint，
  以及下划线件 _CMT / _rw（本草案不改它们，但它们是私有名，未来版本可能变，
  若 ImportError 请按同名字段对齐）。
· 不改 X176 项目母版。
· 拿不下来的场景一律标 UNSUPPORTED + 原因，不硬编绿。
"""
import sys, os, io, re, json, math, difflib, importlib.util, argparse

def _load_eel(path=None):
    """加载 x176_eel_tools（.py 或 .txt 都行）。"""
    if path is None:
        here = os.path.dirname(os.path.abspath(__file__))
        for cand in ('x176_eel_tools.py', 'x176_eel_tools.txt'):
            p = os.path.join(here, cand)
            if os.path.exists(p):
                path = p
                break
    if path is None or not os.path.exists(path):
        raise SystemExit('找不到 x176_eel_tools（用 --eel 指定 .py 或 .txt 路径）')
    if path.endswith('.py'):
        spec = importlib.util.spec_from_file_location('x176_eel_tools', path)
    else:
        spec = importlib.util.spec_from_file_location(
            'x176_eel_tools', path, loader=importlib.machinery.SourceFileLoader('x176_eel_tools', path))
    mod = importlib.util.module_from_spec(spec)
    sys.modules['x176_eel_tools'] = mod
    spec.loader.exec_module(mod)
    return mod

E = None   # 由 main 注入


# =====================================================================
#  L0  变更面自动提取
# =====================================================================
def func_spans(src):
    """返回 [(name, 起始行0基, 结束行0基, 原文)]；按 `function NAME` 与收尾的 `);` 切。"""
    lines = src.split('\n')
    out, i = [], 0
    while i < len(lines):
        m = re.match(r'^function\s+([A-Za-z_]\w*)', lines[i])
        if not m:
            i += 1
            continue
        name = m.group(1)
        if lines[i].rstrip().endswith(');'):
            j = i
        else:
            j = i + 1
            while j < len(lines) and lines[j].strip() != ');':
                j += 1
            if j >= len(lines):
                raise SyntaxError('函数 %s 找不到收尾的 );' % name)
        out.append((name, i, j, '\n'.join(lines[i:j + 1])))
        i = j + 1
    return out


def _norm(text):
    """去注释 → token 序列 → 规范字符串（用于判定函数是否被改）。"""
    blanked = E._CMT.sub(lambda m: re.sub(r'[^\n]', ' ', m.group(0)), text)
    return ' '.join(t for _, t in E.tokenize(blanked))


def changed_functions(a_src, b_src):
    fa = {n: (s, e, t) for n, s, e, t in func_spans(a_src)}
    fb = {n: (s, e, t) for n, s, e, t in func_spans(b_src)}
    changed, added, removed = [], sorted(set(fb) - set(fa)), sorted(set(fa) - set(fb))
    for n in sorted(set(fa) & set(fb)):
        if _norm(fa[n][2]) != _norm(fb[n][2]):
            changed.append(n)
    return sorted(changed), added, removed, fa, fb


# =====================================================================
#  L3  契约抽取（读/写/调用/寻址）
# =====================================================================
CALLTYPES = ('idx', 'neg', 'not', 'bin', 'and', 'or', 'seq', 'tern', 'assign', 'call')


def _kids(n):
    k = n[0]
    if k == 'idx':   return [n[1], n[2]]
    if k in ('neg', 'not'): return [n[1]]
    if k == 'bin':   return [n[2], n[3]]
    if k in ('and', 'or'): return [n[1], n[2]]
    if k == 'seq':   return list(n[1])
    if k == 'tern':  return [n[1], n[2]] + ([n[3]] if n[3] is not None else [])
    if k == 'assign': return [n[2], n[3]]
    if k == 'call':  return list(n[2])
    return []


def _sym(n):
    """把 AST 节点压成一个可读符号，用于 mem 寻址面。"""
    k = n[0]
    if k == 'var': return n[1]
    if k == 'num': return repr(n[1])
    if k == 'idx': return '%s[%s]' % (_sym(n[1]), _sym(n[2]))
    if k == 'bin': return '(%s %s %s)' % (_sym(n[2]), n[1], _sym(n[3]))
    if k == 'call': return '%s(..)' % n[1]
    if k in ('neg',): return '(-%s)' % _sym(n[1])
    return '<%s>' % k


def contract_of(src, name):
    """抽取某函数的契约：读全局 / 写全局 / 读 mem / 写 mem / 调用 / 参数 / local。"""
    init_src, l0, _, _ = E.split_sections(src)
    p = E.Parser(*E._prep(init_src, l0))
    funcs, _ = p.toplevel()
    for (nm, params, locs, body) in funcs:
        if nm == name:
            break
    else:
        return None
    loc = set(params) | set(locs)
    rd, wr = set(), set()
    E._rw(body, loc, rd, wr)
    calls, memr, memw = set(), set(), set()
    def visit(n):
        k = n[0]
        if k == 'call':
            calls.add(n[1])
        elif k == 'idx':
            memr.add(_sym(n))
        elif k == 'assign' and n[2][0] == 'idx':
            memw.add(_sym(n[2]))
        for c in _kids(n):
            visit(c)
    visit(body)
    return {'params': list(params), 'locals': list(locs),
            'read_glob': sorted(rd - wr), 'write_glob': sorted(wr),
            'read_mem': sorted(memr), 'write_mem': sorted(memw),
            'calls': sorted(calls)}


def closure_of(src, names, limit=64):
    """调用闭包（含自身），只走源文件里定义过的函数。"""
    seen, stack = set(), list(names)
    while stack:
        n = stack.pop()
        if n in seen:
            continue
        seen.add(n)
        c = contract_of(src, n)
        if not c:
            continue
        for callee in c['calls']:
            if callee not in seen and contract_of(src, callee):
                stack.append(callee)
        if len(seen) > limit:
            break
    return sorted(seen)


def contract_diff(ca, cb):
    """返回人类可读的契约差异条目列表。"""
    out = []
    for key, label in (('read_glob', '读全局'), ('write_glob', '写全局'),
                       ('read_mem', '读 mem'), ('write_mem', '写 mem'), ('calls', '调用')):
        sa, sb = set(ca.get(key, [])), set(cb.get(key, []))
        for x in sorted(sb - sa):
            out.append(('B 新增' + label, x))
        for x in sorted(sa - sb):
            out.append(('B 失去' + label, x))
    return out


# =====================================================================
#  L1  文本层：diff 块 ↔ rep 锚文本清单 自动匹配
# =====================================================================
def _meat(line):
    s = line.strip()
    if not s or s.startswith('//') or s in (');', '(', ')', '};'):
        return None
    if len(s) < 8:
        return None
    return re.sub(r'\s+', '', s)


def text_layer(a_src, b_src, manifest):
    a, b = a_src.split('\n'), b_src.split('\n')
    sm = difflib.SequenceMatcher(None, a, b, autojunk=False)
    blocks = [(tag, i1, i2, j1, j2) for tag, i1, i2, j1, j2 in sm.get_opcodes() if tag != 'equal']
    print('  差异块 %d 个（A/B 行号见下）' % len(blocks))
    if not manifest:
        print('  [降级] 未给 --manifest：不做自动匹配，仅列块（需人眼对应 rep 清单）')
        for k, (tag, i1, i2, j1, j2) in enumerate(blocks, 1):
            print('    块%d [%s] A:%d-%d → B:%d-%d | %s' % (k, tag, i1 + 1, i2, j1 + 1, j2, (a[i1] or '').strip()[:56]))
        return True, len(blocks)
    entries = []
    for m in manifest:
        old_lines = [x for x in (_meat(l) for l in m.get('old', m.get('old_head', '')).split('\n')) if x]
        new_lines = [x for x in (_meat(l) for l in m.get('new', m.get('new_head', '')).split('\n')) if x]
        entries.append({'note': m.get('note', '?'), 'old': set(old_lines), 'new': set(new_lines), 'hit': []})
    # 方向无关：manifest 的 old/new 是按补丁书写方向记的，而 verify 的 A→B 可能与之同向或反向。
    #   两种口径都算一遍取大者 —— 免得维护者被"哪边是 old"这种约定咬到。
    ov = [[0] * len(entries) for _ in blocks]
    empty = []
    for bi, (tag, i1, i2, j1, j2) in enumerate(blocks):
        atext = set(x for x in (_meat(l) for l in a[i1:i2]) if x)
        btext = set(x for x in (_meat(l) for l in b[j1:j2]) if x)
        if not atext and not btext:
            empty.append(bi)                      # 纯括号 / 空行的块，无实质内容，不参与匹配
            continue
        for ei, e in enumerate(entries):
            s1 = len(atext & e['old']) + len(btext & e['new'])   # A = 补丁前
            s2 = len(atext & e['new']) + len(btext & e['old'])   # A = 补丁后
            ov[bi][ei] = max(s1, s2)
    unmatched = []
    for bi, (tag, i1, i2, j1, j2) in enumerate(blocks):
        hits = [(ei, ov[bi][ei]) for ei in range(len(entries)) if ov[bi][ei] > 0]
        hits.sort(key=lambda x: -x[1])
        if bi in empty:
            print('    块%d [%s] A:%d-%d → B:%d-%d | 纯括号/空行块，不参与匹配' % (bi + 1, tag, i1 + 1, i2, j1 + 1, j2))
            continue
        if not hits:
            unmatched.append((bi + 1, tag, (i1 + 1) if tag != 'insert' else (j1 + 1),
                              ((a[i1] if tag != 'insert' else b[j1]) or '').strip()[:60]))
        print('    块%d [%s] A:%d-%d → B:%d-%d | 命中: %s | %s' % (
            bi + 1, tag, i1 + 1, i2, j1 + 1, j2,
            ','.join(entries[ei]['note'][:24] for ei, _ in hits[:2]) or '—— 无 ——',
            ((a[i1] if tag != 'insert' else b[j1]) or '').strip()[:46]))
    for ei, e in enumerate(entries):
        e['hit'] = ['块%d' % (bi + 1) for bi in range(len(blocks)) if ov[bi][ei] > 0]
    unused = [e['note'] for e in entries if not e['hit']]
    for e in entries:
        print('    清单「%s」 ← %s' % (e['note'], ','.join(e['hit']) or '—— 未命中任何块 ——'))
    ok = True
    if unmatched:
        print('  [FAIL] 有 %d 个差异块匹配不上任何 rep 锚文本 → 疑似夹带：' % len(unmatched))
        for k, tag, ln, snip in unmatched:
            print('       块%d [%s] A第%d行 | %s' % (k, tag, ln, snip))
        ok = False
    if unused:
        print('  [FAIL] 有 %d 条 rep 清单未命中任何块 → 补丁可能没生效或锚文本已漂：' % len(unused))
        for n in unused:
            print('       %s' % n)
        ok = False
    if ok:
        print('  文本层：%d 块 ↔ %d 条 rep 清单 双向一一对应（无夹带 / 无失效）' % (len(blocks), len(entries)))
    return ok, len(blocks)


# =====================================================================
#  L4  配置期等价
# =====================================================================
_CODE = {}


def code_of(src, mem=700000, strict=False):
    """编译结果缓存：同一个源码只转译一次，之后靠 exec 出任意多个独立环境。"""
    key = (src, mem, strict)
    if key not in _CODE:
        _CODE[key] = compile(E.compile_eel(src, strict, mem), '<eel>', 'exec')
    return _CODE[key]


def fresh_ns(src, mem=700000, strict=False):
    """exec 出一个全新的、彼此独立的运行环境（含 @init）。
    注意：不能用 copy.copy(ns) 造假环境 —— 浅拷贝共享函数对象，而函数的
    __globals__ 仍指向原命名空间，写内存会写回原环境（本草案踩过这个坑）。"""
    ns = {}
    exec(code_of(src, mem, strict), ns)
    ns['v_srate'] = 48000.0
    ns['_init']()
    return ns


def build_ns(path, strict=False, mem=700000):
    src = io.open(path, encoding='utf-8-sig').read()
    return fresh_ns(src, mem, strict), src


def config_layer(nsA, nsB, tagA, tagB):
    ma, mb = nsA['M'], nsB['M']
    if len(ma) != len(mb):
        return False, 'M 长度不同'
    diff = [i for i in range(len(ma)) if ma[i] != mb[i]]
    if diff:
        return False, 'init 后 M 有 %d 格不同（首格 %d：%r vs %r）→ 配置期不一致，不是纯运行期补丁' % (
            len(diff), diff[0], ma[diff[0]], mb[diff[0]])
    gA = {k: v for k, v in nsA.items() if k.startswith('v_')}
    gB = {k: v for k, v in nsB.items() if k.startswith('v_')}
    gd = [k for k in set(gA) | set(gB) if gA.get(k) != gB.get(k)]
    if gd:
        return False, 'init 后全局变量不同：%s' % gd[:5]
    return True, 'init 后 M（%d 格）与 %d 个全局变量逐位一致 → 配置期等价' % (len(ma), len(gA))


# =====================================================================
#  L5  行为层：场景矩阵
# =====================================================================
DN = 1e-10

def _sig(kind, n, rng):
    if kind == 'impulse':
        return [(0.5, 0.5)] + [(0.0, 0.0)] * (n - 1)
    if kind == 'sine':
        return [(0.4 * math.sin(2 * math.pi * 997.0 * i / 48000.0),
                 0.4 * math.sin(2 * math.pi * 997.0 * i / 48000.0 + 0.3)) for i in range(n)]
    a = rng.uniform(-0.5, 0.5, n); b = rng.uniform(-0.5, 0.5, n)
    return list(zip(a.tolist(), b.tolist()))


def stage_addr(ns, bus, idx):
    return ns['v_S_ST'] + (bus * ns['v_STAGE_MAX'] + idx) * ns['v_S_STAGE_STRIDE']


# ---------- 各族的配置器（用真实的 s_add_*，两侧同参） ----------
def cfg_tap(ns, mod_id=-1.0, damp=True, interp=1.0, n=32, maxd=900.0, seed=7, stale=False, mod_dep=1.0, tiny=False):
    rng = __import__('numpy').random.default_rng(seed)
    ns['f_s_bus'](0, 1.0, 1.0, 1.0)
    ns['f_s_tap_reset']()
    D = [1.0 + float(x) * maxd for x in rng.uniform(0, 1, n)]
    if stale:
        D = [d * 0.999 for d in D]          # stale-tap 上界：把抽头推到缓冲末端附近
    if tiny:
        # D < 1 样本：P-D7a 的注释说"唯一活钳是 max(1.0,·)"，只有这个区间才测得到它。
        #   v1 的场景矩阵 D = 1+rnd·900，从不 < 1 —— 这项改动在 v1 里从未被真正激励过。
        D = [0.0, 0.4, 0.9] + D[3:]
    for i, d in enumerate(D):
        ns['f_s_tap'](i, d / 48000.0 * 1000.0,
                      float(rng.uniform(-1, 1)), float(rng.uniform(-1, 1)),
                      3000.0 if damp else 0.0, float(rng.uniform(0, 5)))
    ns['f_s_add_tap'](0, float(n), 1.0, 1.0, 0.0, interp, mod_id, mod_dep)
    return stage_addr(ns, 0, 0), {}


def cfg_mod(ns, idx, rate=0.17, depth=1.0):
    ns['f_s_add_mod'](0, 0.0, 1.0, rate, depth, 0.0, 0.0, 0.0)
    return stage_addr(ns, 0, idx)


def cfg_loop(ns, mod_id=-1.0, detune=0.0, d_ms=30.0, filt=1.0):
    ns['f_s_bus'](0, 1.0, 1.0, 1.0)
    ns['f_s_add_loop'](0, d_ms, 0.7, 2000.0, filt, 0.5, 1.0, 0.0, mod_id, 5.0, detune, 0.0, 0.0)
    return stage_addr(ns, 0, 0), {}


def cfg_apd(ns, mod_id=-1.0, ns_=4.0, detune=0.0, d_ms=24.3, g=0.62):
    ns['f_s_bus'](0, 1.0, 1.0, 1.0)
    ns['f_s_add_apd'](0, d_ms, g, ns_, 1.0, 0.0, mod_id, 1.2, detune)
    return stage_addr(ns, 0, 0), {}


def cfg_itd(ns, dl_ms=9.0, dr_ms=11.5, gl=0.9, gr=1.1):
    ns['f_s_bus'](0, 1.0, 1.0, 1.0)
    ns['f_s_add_itd'](0, dl_ms, dr_ms, gl, gr, 1.0, 0.0)
    return stage_addr(ns, 0, 0), {}


def cfg_air(ns, stages=4.0, dist_m=12.0, cutoff=8000.0, gain=1.0):
    ns['f_s_bus'](0, 1.0, 1.0, 1.0)
    ns['f_s_add_air'](0, dist_m, cutoff, stages, gain, 1.0, 0.0)
    return stage_addr(ns, 0, 0), {}


PRIMS = {
    'tap':  dict(fn='f_s_p_tap',  cfg=cfg_tap,  needs_mod=True,
                 scen=[dict(name='静态/AP/damp',  kw=dict(mod_id=-1.0, damp=True,  interp=1.0)),
                       dict(name='静态/LP/nodamp', kw=dict(mod_id=-1.0, damp=False, interp=0.0)),
                       dict(name='调制/AP/damp',  kw=dict(mod_id=0.0,  damp=True,  interp=1.0)),
                       dict(name='调制/LP/nodamp', kw=dict(mod_id=0.0,  damp=False, interp=0.0)),
                       dict(name='静态/stale上界', kw=dict(mod_id=-1.0, damp=True, interp=1.0, stale=True)),
                       dict(name='静态/D<1样本(活钳)', kw=dict(mod_id=-1.0, damp=True, interp=1.0, tiny=True)),
                       dict(name='调制/D<1样本(活钳)', kw=dict(mod_id=0.0, damp=True, interp=1.0, tiny=True))]),
    'loop': dict(fn='f_s_p_loop', cfg=cfg_loop, needs_mod=True,
                 scen=[dict(name='静态/dtu0',   kw=dict(mod_id=-1.0, detune=0.0)),
                       dict(name='静态/dtu35',  kw=dict(mod_id=-1.0, detune=35.0)),
                       dict(name='调制/dtu0',   kw=dict(mod_id=0.0,  detune=0.0)),
                       dict(name='调制/dtu35',  kw=dict(mod_id=0.0,  detune=35.0))]),
    'apd':  dict(fn='f_s_p_apd',  cfg=cfg_apd,  needs_mod=True,
                 scen=[dict(name='ns4/静态',  kw=dict(ns_=4.0, mod_id=-1.0, detune=0.0)),
                       dict(name='ns4/调制',  kw=dict(ns_=4.0, mod_id=0.0,  detune=6.5)),
                       dict(name='ns8/静态',  kw=dict(ns_=8.0, mod_id=-1.0, detune=0.0)),
                       dict(name='ns8/调制',  kw=dict(ns_=8.0, mod_id=0.0,  detune=6.5))]),
    'itd':  dict(fn='f_s_p_itd',  cfg=cfg_itd,  needs_mod=False,
                 scen=[dict(name='正常',      kw=dict(dl_ms=9.0,  dr_ms=11.5)),
                       dict(name='亚毫秒直通', kw=dict(dl_ms=0.3,  dr_ms=0.05)),
                       dict(name='零延迟',    kw=dict(dl_ms=0.0,  dr_ms=0.0))]),
    'air':  dict(fn='f_s_p_air',  cfg=cfg_air,  needs_mod=False,
                 scen=[dict(name='ns1/远场', kw=dict(stages=1.0, dist_m=40.0)),
                       dict(name='ns4/近场', kw=dict(stages=4.0, dist_m=2.0, cutoff=16000.0))]),
}


def reset_stages(ns):
    """场景间复位：清空 stage 槽 + 延迟池，并把分配游标归零。
    必须做：S_ALLOC 是配置期单调递增的全局游标，跨场景不归零会耗尽 BUS_POOL·BUS_MAX，
    之后 s_alloc 把所有分配截断到同一地址（S_OVERFLOW=1），各场景缓冲互相踩踏 ——
    那不是补丁差异，是测试台自己的污染。"""
    base = int(ns['v_S_ST'])
    n = int(ns['v_S_STAGE_STRIDE']) * int(ns['v_STAGE_MAX']) * int(ns['v_BUS_MAX'])
    for i in range(base, base + n):
        ns['M'][i] = 0.0
    buf = int(ns['v_S_BUF'])
    pool = int(ns['v_BUS_POOL']) * int(ns['v_BUS_MAX'])
    used = int(ns.get('v_S_ALLOC', 0.0))
    end = buf + min(pool, max(used, 0))
    for i in range(buf, end):
        ns['M'][i] = 0.0
    ns['v_S_ALLOC'] = 0.0
    ns['v_S_OVERFLOW'] = 0.0


# 常量表 → (区间起点常量, 区间终点常量, 步长常量)。区间取自项目 init 段的基址链。
TABLES = {'S_ST':   ('S_ST',   'S_TAP',  'S_STAGE_STRIDE'),
          'S_TAP':  ('S_TAP',  'S_FDN',  'S_TAP_STRIDE'),
          'S_FDN':  ('S_FDN',  'S_MTX',  'S_FDN_STRIDE'),
          'S_MTX':  ('S_MTX',  'S_RESO', 'S_STAGE_STRIDE'),
          'S_RESO': ('S_RESO', 'S_BAND', 'S_MODE_STRIDE'),
          'S_BAND': ('S_BAND', 'S_TMP',  'S_BAND_STRIDE')}
_TBLFIELD = re.compile(r'\b(S_(?:ST|TAP|FDN|MTX|RESO|BAND)_[A-Z0-9]+)\b')


def contract_exclusion_zones(a_src, b_src, changed, ns):
    """契约差异里出现的槽位常量 → 排除区 [(起点, 终点, 步长, 偏移)]。
    这些格子 A/B 本来就不该相等（一方写了另一方没写），对拍时要与"行为差异"分开报。"""
    zones, names = [], set()
    for name in changed:
        ca, cb = contract_of(a_src, name), contract_of(b_src, name)
        if not ca or not cb:
            continue
        for kind, sym in contract_diff(ca, cb):
            for tok in _TBLFIELD.findall(sym):
                names.add(tok)
    for tok in sorted(names):
        tbl = 'S_' + tok.split('_')[1]
        if tbl not in TABLES or ('v_' + tok) not in ns:
            continue
        b0, b1, st = TABLES[tbl]
        try:
            z = (int(ns['v_' + b0]), int(ns['v_' + b1]), int(ns['v_' + st]), int(ns['v_' + tok]))
        except (KeyError, TypeError):
            continue
        if z[2] > 0:
            zones.append(z)
            # 运行期子表实际落在 2×基址：项目里 tbs/dst 是「已含基址的绝对地址」，
            # 又写成 TABLE[tbs + f] —— a[b] 是 mem[a+b]，于是地址 = TABLE + TABLE + …。
            # 读写两侧同构故自洽，但对拍时必须把两个落点都算作契约差异区。
            zones.append((2 * z[0], 2 * z[0] + (z[1] - z[0]), z[2], z[3]))
    return zones


def _zoned(addr, zones):
    return any(z0 <= addr < z1 and (addr - z0) % z2 == z3 for z0, z1, z2, z3 in zones)


def run_pair(nsA, nsB, prim, kw, kind, n, rng, excl=None, cfgfn=None):
    """在同一份配置 + 同一份输入下驱动 A/B 两侧的 primitive，返回 (状态, 详情)。"""
    P = PRIMS[prim]
    reset_stages(nsA); reset_stages(nsB)
    if cfgfn is not None:
        stA = cfgfn(nsA); stB = cfgfn(nsB)
    else:
        stA, _ = P['cfg'](nsA, **kw)
        stB, _ = P['cfg'](nsB, **kw)
    modA = modB = None
    if P['needs_mod'] and float(kw.get('mod_id', -1.0)) >= 0.0:
        modA = cfg_mod(nsA, 1); modB = cfg_mod(nsB, 1)
    sig = _sig(kind, n, rng)
    fa, fb = nsA[P['fn']], nsB[P['fn']]
    for i, (l, r) in enumerate(sig):
        if modA is not None:
            nsA['f_s_p_mod'](modA, l, r); nsB['f_s_p_mod'](modB, l, r)
        fa(stA, l, r); fb(stB, l, r)
        if float(nsA['v_S_OL']).hex() != float(nsB['v_S_OL']).hex() or \
           float(nsA['v_S_OR']).hex() != float(nsB['v_S_OR']).hex():
            return 'DIFF', '第 %d 样本 S_OL/S_OR 分叉: %r/%r vs %r/%r' % (
                i, nsA['v_S_OL'], nsA['v_S_OR'], nsB['v_S_OL'], nsB['v_S_OR'])
    ma, mb = nsA['M'], nsB['M']
    bad = [k for k in range(len(ma)) if ma[k] != mb[k]]
    if bad:
        # 分区：契约差异地址（一方写、另一方不写的槽）≠ 行为差异，单独归为 SLOT
        slot = [k for k in bad if _zoned(k, excl or [])]
        real = [k for k in bad if not _zoned(k, excl or [])]
        if real:
            return 'STATE', '终态内存有 %d 格不同（其中契约槽 %d 格）；非契约格首格 %d：%r vs %r' % (
                len(bad), len(slot), real[0], ma[real[0]], mb[real[0]])
        if slot:
            return 'SLOT', '输出逐位一致；终态内存差异 %d 格全部落在契约差异槽（%d 个排除区）→ 补丁固有的槽位占用差异，非行为差异' % (
                len(slot), len(excl or []))
    return 'OK', '%d 样本输出逐位一致 + 终态 M（%d 格）逐位一致' % (n, len(ma))


# =====================================================================
#  L5-b  单函数交叉注入（证明「实现是唯一变量」+ 闭包完整性）
# =====================================================================
def inject(ns, src, names):
    """把 src 里 names 这些函数重新生成并覆盖进 ns（保留 ns 的一切其它内容）。"""
    init_src, l0, _, _ = E.split_sections(src)
    p = E.Parser(*E._prep(init_src, l0))
    funcs, _ = p.toplevel()
    allnames = {f[0] for f in funcs}
    g = E.Gen(allnames, False)
    code = []
    for (nm, params, locs, body) in funcs:
        if nm in names:
            code.append(g.gen_func('f_' + nm, params, locs, body))
    if not code:
        raise SystemExit('注入失败：%s 里找不到 %s' % ('<src>', names))
    exec(compile('\n'.join(code), '<inject>', 'exec'), ns)


def xinject_layer(nsA, nsB, a_src, b_src, changed, prims, samples, rng, excl=None):
    """把 B 的闭包注入 A（及反向），跑同一批场景。"""
    print('---- 交叉注入：B闭包→A环境 / A闭包→B环境 ----')
    res = {}
    closureB = closure_of(b_src, changed)
    closureA = closure_of(a_src, changed)
    print('  闭包（B 侧）：%s' % ', '.join(closureB))
    # 两个方向：宿主环境是「被注入方」的整文件，实现换成另一侧 —— 每场景各自独立建环境
    for direction, (host_src, donor_src, closure) in (('B闭包→A环境', (a_src, b_src, closureB)),
                                                      ('A闭包→B环境', (b_src, a_src, closureA))):
        for prim in prims:
            P = PRIMS[prim]
            for sc in P['scen']:
                nsX = fresh_ns(host_src)
                nsR = fresh_ns(host_src)
                try:
                    inject(nsX, donor_src, closure)
                except Exception as e:
                    res[(direction, prim, sc['name'])] = ('UNSUPPORTED', '注入失败：%s: %s' % (type(e).__name__, e))
                    continue
                for kind in ('impulse', 'sine', 'noise'):
                    st, info = run_pair_in_one(nsX, nsR, prim, sc, kind, samples, rng, excl)
                    if st not in ('OK', 'SLOT'):
                        res[(direction, prim, sc['name'])] = (st, info)
                        break
                else:
                    res[(direction, prim, sc['name'])] = ('OK', '与宿主环境实现一致')
    for k in sorted(res, key=lambda x: (x[0], x[1], x[2])):
        st, info = res[k]
        mark = {'OK': '  ok  ', 'SLOT': ' slot ', 'DIFF': ' DIFF ', 'STATE': ' STATE',
                'UNSUPPORTED': ' UNSUP'}[st]
        print('  %s %s | %s | %s | %s' % (mark, k[0], k[1], k[2], info[:90]))
    return res


def run_pair_in_one(nsX, nsRef, prim, sc, kind, n, rng, excl=None):
    """在同一 ns 里，用注入后的 primitive 对着参考 ns 跑（两侧配置各自独立建）。"""
    P = PRIMS[prim]
    reset_stages(nsX); reset_stages(nsRef)
    stX, _ = P['cfg'](nsX, **sc['kw'])
    stR, _ = P['cfg'](nsRef, **sc['kw'])
    modX = modR = None
    if P['needs_mod'] and float(sc['kw'].get('mod_id', -1.0)) >= 0.0:
        modX = cfg_mod(nsX, 1); modR = cfg_mod(nsRef, 1)
    sig = _sig(kind, n, rng)
    fx, fr = nsX[P['fn']], nsRef[P['fn']]
    for i, (l, r) in enumerate(sig):
        if modX is not None:
            nsX['f_s_p_mod'](modX, l, r); nsRef['f_s_p_mod'](modR, l, r)
        fx(stX, l, r); fr(stR, l, r)
        if float(nsX['v_S_OL']).hex() != float(nsRef['v_S_OL']).hex() or \
           float(nsX['v_S_OR']).hex() != float(nsRef['v_S_OR']).hex():
            return 'DIFF', '第 %d 样本分叉: %r/%r vs %r/%r' % (i, nsX['v_S_OL'], nsX['v_S_OR'], nsRef['v_S_OL'], nsRef['v_S_OR'])
    mx, mr = nsX['M'], nsRef['M']
    bad = [k for k in range(len(mx)) if mx[k] != mr[k]]
    if bad:
        real = [k for k in bad if not _zoned(k, excl or [])]
        if real:
            return 'STATE', '终态内存 %d 格不同（非契约格首格 %d）' % (len(bad), real[0])
        return 'SLOT', '仅契约槽差异 %d 格' % len(bad)
    return 'OK', ''


# =====================================================================
#  L5-c  契约差异驱动的对抗场景
# =====================================================================
def _raw_itd(ns):
    """绕过 s_add_itd 直接铺 ITD stage 槽：只写 A0/A1（原始延迟）与 wet/dry，
    故意不写 A4/A7 —— 检验 B 版「直读预钳槽」在预钳没发生时的行为。"""
    ns['f_s_bus'](0, 1.0, 1.0, 1.0)
    st = stage_addr(ns, 0, 0)
    A0, A1 = int(ns['v_S_ST_A0']), int(ns['v_S_ST_A1'])
    A4, A7 = int(ns['v_S_ST_A4']), int(ns['v_S_ST_A7'])
    M = ns['M']; b = int(st)
    M[b] = ns['v_S_T_ITD']
    M[b + int(ns['v_S_ST_LEN'])] = 1000.0
    M[b + A0] = 9.0 * 0.001 * 48000.0
    M[b + A1] = 11.5 * 0.001 * 48000.0
    M[b + int(ns['v_S_ST_A2'])] = 0.9
    M[b + int(ns['v_S_ST_A3'])] = 1.1
    M[b + int(ns['v_S_ST_A5'])] = 1.0
    M[b + int(ns['v_S_ST_A6'])] = 0.0
    M[b + A4] = 0.0
    M[b + A7] = 0.0
    return st


def _raw_loop(ns):
    """绕过 s_add_loop：A0..A11 铺齐，A12/A13 保持 0。"""
    ns['f_s_bus'](0, 1.0, 1.0, 1.0)
    st = stage_addr(ns, 0, 0)
    M = ns['M']; b = int(st)
    M[b] = ns['v_S_T_LOOP']
    M[b + int(ns['v_S_ST_LEN'])] = 3000.0
    for off, val in ((4, 1440.0), (5, 0.7), (6, 0.0), (7, 0.0), (8, 0.5),
                     (9, 1.0), (10, 0.0), (11, -1.0), (12, 5.0), (13, 0.0),
                     (14, 0.0), (15, 0.0)):
        M[b + int(ns['v_S_ST'] ) if False else b + off] = val
    M[b + int(ns['v_S_ST_A12'])] = 0.0
    M[b + int(ns['v_S_ST_A13'])] = 0.0
    return st


def adversarial_layer(nsA, nsB, a_src, b_src, changed, samples, rng):
    """契约差异驱动的对抗场景：把「新增读槽」在未写入的情况下喂进去。
    目的不是判补丁错，而是把补丁依赖的隐含不变量摆到台面上。"""
    print('---- 对抗场景：契约新增读槽 · 未写入路径（绕过 s_add_* 直接铺槽）----')
    out = []
    excl = contract_exclusion_zones(a_src, b_src, changed, nsA)
    cases = [('itd', 's_p_itd', _raw_itd, 'A4/A7 未写（绕过 s_add_itd）'),
             ('loop', 's_p_loop', _raw_loop, 'A12/A13 未写（绕过 s_add_loop）')]
    for prim, fn, raw, tag in cases:
        if fn not in changed:
            continue
        stt, info = run_pair(nsA, nsB, prim, {}, 'sine', max(samples, 128), rng, excl, cfgfn=raw)
        out.append((prim, tag, stt, info))
    for prim, tag, stt, info in out:
        print('  [%-4s] %s | %s' % (stt, prim, tag))
        print('         %s' % info[:150])
    return out


# =====================================================================
#  main
# =====================================================================
def main(argv=None):
    global E
    ap = argparse.ArgumentParser(prog='x176_verify_tools_1_1_draft', add_help=True,
                                 description='X176 补丁级 A/B 对拍（转译器驱动版 · 草案）')
    ap.add_argument('A'); ap.add_argument('B')
    ap.add_argument('--manifest')
    ap.add_argument('--patched')
    ap.add_argument('--only')
    ap.add_argument('--samples', type=int, default=2000)
    ap.add_argument('--mode', default='full,xinject')
    ap.add_argument('--adversarial', dest='adv', action='store_true', default=True)
    ap.add_argument('--no-adv', dest='adv', action='store_false')
    ap.add_argument('--eel')
    ap.add_argument('--mem', type=int, default=700000)
    a = ap.parse_args(argv)
    E = _load_eel(a.eel)
    if hasattr(sys.stdout, 'reconfigure'):
        sys.stdout.reconfigure(errors='replace')
    A, B = a.A, a.B
    a_src = io.open(A, encoding='utf-8-sig').read()
    b_src = io.open(B, encoding='utf-8-sig').read()
    print('==== x176_verify_tools 1.1 draft ====')
    print('  A（基版）: %s\n  B（补丁版）: %s' % (A, B))
    print('  转译器: x176_eel_tools %s' % E.__version__)

    # ---------- L0 ----------
    print('\n==== [L0] 变更面自动提取 ====')
    changed, added, removed, fa, fb = changed_functions(a_src, b_src)
    print('  被改函数（token 级）%d 个: %s' % (len(changed), ', '.join(changed)))
    if added:  print('  仅 B 有: %s' % ', '.join(added))
    if removed: print('  仅 A 有: %s' % ', '.join(removed))
    l0ok = True
    if a.patched:
        decl = set(x.strip() for x in a.patched.split(',') if x.strip())
        got = set(changed) | set(added) | set(removed)
        if got != decl:
            l0ok = False
            print('  [FAIL] 与声明清单不一致：多出 %s / 缺少 %s → 疑似夹带或锚文本失效'
                  % (sorted(got - decl), sorted(decl - got)))
        else:
            print('  与声明清单一致（%d 项），无夹带' % len(decl))

    # ---------- L3（先于 L5，用来指导场景） ----------
    print('\n==== [L3] 契约层（被改函数 + 调用闭包） ====')
    for n in changed:
        ca, cb = contract_of(a_src, n), contract_of(b_src, n)
        if ca is None or cb is None:
            print('  %s: [UNSUPPORTED] 解析不到函数体' % n); continue
        d = contract_diff(ca, cb)
        print('  %s：契约差异 %d 条' % (n, len(d)))
        for kind, x in d:
            print('      - %s：%s' % (kind, x))
        if not d:
            print('      （无契约差异：读/写/调用面完全一致）')

    # ---------- L1 ----------
    print('\n==== [L1] 文本层 ====')
    manifest = None
    if a.manifest and os.path.exists(a.manifest):
        manifest = json.load(io.open(a.manifest, encoding='utf-8'))
    l1ok, nblk = text_layer(a_src, b_src, manifest)

    # ---------- L2 ----------
    print('\n==== [L2] 静态层（x176_eel_tools.lint） ====')
    l2ok = True
    for tag, src in (('A', a_src), ('B', b_src)):
        fs = E.lint(src)
        errs = [f for f in fs if f[0] == 'ERROR']
        print('  %s: %d ERROR / %d WARN' % (tag, len(errs), len(fs) - len(errs)))
        for lv, ln, msg in fs[:5]:
            print('      [%s] %s%s' % (lv, '第%d行：' % ln if ln else '', msg))
        if errs:
            l2ok = False

    # ---------- L4 ----------
    print('\n==== [L4] 配置期等价 ====')
    nsA, _ = build_ns(A, mem=a.mem)
    nsB, _ = build_ns(B, mem=a.mem)
    l4ok, l4msg = config_layer(nsA, nsB, A, B)
    print('  [%s] %s' % ('ok' if l4ok else 'FAIL', l4msg))

    # ---------- L5 ----------
    print('\n==== [L5] 行为层（转译器驱动） ====')
    excl = contract_exclusion_zones(a_src, b_src, changed, nsA)
    if excl:
        print('  契约差异排除区 %d 个（一方写、另一方不写的槽；对拍时单独分区，不算行为差异）' % len(excl))
        for z0, z1, z2, z3 in excl:
            print('      [%d, %d) 步长 %d 偏移 %d' % (z0, z1, z2, z3))
    modes = [m.strip() for m in a.mode.split(',') if m.strip()]
    prims = [p.strip() for p in a.only.split(',')] if a.only else list(PRIMS)
    rng = __import__('numpy').random.default_rng(7)
    results, nfail = {}, 0
    if 'full' in modes:
        print('---- 整文件·定点激励（%d 样本 × 脉冲/1kHz/噪声）----' % a.samples)
        for prim in prims:
            if prim not in PRIMS:
                print('  [%s] UNSUPPORTED：本草案未内置配置器' % prim); continue
            for sc in PRIMS[prim]['scen']:
                worst, detail = 'OK', ''
                for kind in ('impulse', 'sine', 'noise'):
                    st, info = run_pair(nsA, nsB, prim, sc['kw'], kind, a.samples, rng, excl)
                    if st in ('DIFF', 'STATE'):
                        worst, detail = 'FAIL', '%s/%s: %s' % (prim, sc['name'], info); break
                    if st == 'SLOT' and worst == 'OK':
                        worst, detail = 'SLOT', info
                results[(prim, sc['name'])] = (worst, detail or '三信号全绿')
                print('  [%-4s] %s/%s%s' % ({'OK': 'ok', 'SLOT': 'slot'}.get(worst, 'FAIL'),
                                            prim, sc['name'], '' if worst == 'OK' else ' → ' + detail[:110]))
                if worst == 'FAIL':
                    nfail += 1
    if 'xinject' in modes and changed:
        xr = xinject_layer(nsA, nsB, a_src, b_src, changed, prims, min(a.samples, 400), rng, excl)
        for k, (st, info) in xr.items():
            if st in ('DIFF', 'STATE'):
                nfail += 1
                print('  [注意] 交叉注入出现真实差异 → 闭包不完整或实现依赖环境：%s' % (k,))
    if 'single' in modes and changed:
        print('---- 单函数注入（只换 s_p_*，不换同批改动的 s_add_*）----')
        print('     用途：证明「这些改动必须整批抽走，不能只抽 primitive」。')
        only_p = [n for n in changed if n.startswith('s_p_')]
        for prim in prims:
            tgt = 's_p_' + prim
            if tgt not in only_p:
                continue
            worst, detail = 'OK', ''
            for sc in PRIMS[prim]['scen']:
                nsX = fresh_ns(a_src); nsR = fresh_ns(a_src)
                inject(nsX, b_src, [tgt])
                for kind in ('impulse', 'sine', 'noise'):
                    st, info = run_pair_in_one(nsX, nsR, prim, sc, kind, min(a.samples, 300), rng, excl)
                    if st not in ('OK', 'SLOT'):
                        worst, detail = st, '%s/%s: %s' % (sc['name'], kind, info)
                        break
                if worst != 'OK':
                    break
            print('  [%-4s] 只注入 %s → %s' % ('依赖' if worst != 'OK' else 'ok', tgt,
                  ('与宿主不一致：%s' % detail[:80]) if worst != 'OK' else '单独抽离即可，不依赖同批改动'))
    if 'pure' in modes:
        print('---- 纯沙箱 ----')
        print('  [UNSUPPORTED] 本草案未实现 --mode pure：')
        print('     原因：纯沙箱需要把「闭包 + 可达常量 + 内存布局初始化」重建为独立工程，')
        print('     而 X176 的 S_* 基址由 init 段一长串依赖赋值算出（S_SR_ALLOC→S_HR→各表基址），')
        print('     且 s_alloc 的分配游标是全局的。自动切出这一段的可行性未验证，先不给半成品。')
        print('     替代：用 xinject（整文件环境 + 只换实现）已达到「实现是唯一变量」的证明强度。')
    if a.adv:
        adv = adversarial_layer(nsA, nsB, a_src, b_src, changed, 128, rng)
        ndep = sum(1 for x in adv if x[2] in ('DIFF', 'STATE'))
        print('  对抗场景结论：%d/%d 个「新增读槽未写入」路径下 A/B 输出分叉。' % (ndep, len(adv)))
        if ndep:
            print('     读法：这不是"补丁算错了"，而是"补丁的等价性依赖一条隐含不变量"——')
            print('     新增读到的槽必须由同批改动的 s_add_* 写就。若该文件内 ITD/LOOP stage')
            print('     只能由 s_add_itd / s_add_loop 建立，则成立；但这属于工程约定而非')
            print('     代码保证，建议写进补丁注释，否则后来者新增一条建 stage 的路径就会静默踩空。')

    print('\n==== 结论 ====')
    allok = l0ok and l1ok and l2ok and l4ok and nfail == 0
    print('  L0 变更面 %s ｜ L1 文本层 %s ｜ L2 静态 %s ｜ L4 配置期 %s ｜ L5 行为 %s'
          % ('绿' if l0ok else '红', '绿' if l1ok else '红', '绿' if l2ok else '红',
             '绿' if l4ok else '红', '绿' if nfail == 0 else '红(%d)' % nfail))
    print('  总体：%s' % ('全绿' if allok else '有问题，见上'))
    return 0 if allok else 1


if __name__ == '__main__':
    sys.exit(main())
