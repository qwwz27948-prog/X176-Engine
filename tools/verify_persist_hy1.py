"""verify_persist.py —— 证明「local() 跨调用持久」语义偏差的实际影响（Hy AI 审查用）
做法：不改 x176_eel_tools 源文件，在内存里 monkey-patch Gen.gen_func，
      把 local() 变量从「每次调用清零的 Python 局部量」改成「工厂闭包里只初始化一次的持久槽」
      （即真实 EEL_VM 语义），然后用两套转译跑同一个项目文件、同一组信号，逐样本比对。
      · 逐位一致 → 说明当前母版的路由蕴含关系成立，偏差暂未触发（风险仍在）
      · 出现差异 → 偏差已在当前母版上造成数值失真（P0 实锤）
"""
import sys, os, numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import x176_eel_tools as T

SRC = sys.argv[1] if len(sys.argv) > 1 else 'X176_Freedom_1_8_41_WarmBody_R4_Clean.txt'


def gen_func_persist(self, pyname, params, locs, body, ret=True):
    """原 gen_func 的持久版：local 变量放进工厂闭包，只初始化一次。"""
    self.locals = set(params) | set(locs)
    self.assigned = set()
    self.lines, self.ind = [], 2                 # 多嵌一层 → 缩进 +1
    if ret:
        if body[0] == 'seq' and body[1]:
            for it in body[1][:-1]:
                self.stmt(it)
            last = self.expr(body[1][-1])
        else:
            last = '0.0'
        self.emit('return %s' % last)
    else:
        for it in body[1]:
            self.stmt(it)
        self.emit('return 0.0')
    head = 'def %s(%s):' % (pyname, ', '.join('v_' + p for p in params))
    gl = sorted(self.assigned)
    inner = ['    ' + head]
    if gl:
        inner.append('        global ' + ', '.join('v_' + g for g in gl))
    if locs:
        inner.append('        nonlocal ' + ', '.join('v_' + l for l in locs))
    inner += self.lines
    outer = ['def _mk_%s():' % pyname]
    for l in locs:
        outer.append('    v_%s = 0.0' % l)      # 只在创建时初始化一次
    outer += inner
    outer.append('    return %s' % pyname)
    outer.append('%s = _mk_%s()' % (pyname, pyname))
    return '\n'.join(outer)


def run_with(gen):
    old = T.Gen.gen_func
    T.Gen.gen_func = gen
    try:
        T._CACHE.clear()
        p = T.Project(SRC)
    finally:
        T.Gen.gen_func = old
        T._CACHE.clear()
    return p


def sig(n=6000):
    """含脉冲 / 双音 / 噪声 / 单边 / 静音 的混合激励"""
    x = np.zeros(n)
    x[100] = 1e-3
    t = np.arange(n) / 48000.0
    x[1000:3000] += 0.3 * np.sin(2 * np.pi * 75 * t[:2000])
    x[3000:4500] += 0.1 * (np.sin(2 * np.pi * 3300 * t[:1500]) + 0.5 * np.sin(2 * np.pi * 1000 * t[:1500]))
    x[4500:5500] += 0.2 * np.random.RandomState(7).randn(1000)
    return x


L = sig()
R = sig() * 0.87 + np.roll(sig(), 3) * 0.13       # L/R 略不对称，覆盖 side-only 路径

pa = run_with(T.Gen.gen_func)        # 现状：local 每次调用清零
pb = run_with(gen_func_persist)      # 持久版：真实 EEL_VM 语义
aL, aR = pa.run(L, R)
bL, bR = pb.run(L, R)
d = max(np.abs(aL - bL).max(), np.abs(aR - bR).max())
rel = np.sqrt(((aL - bL) ** 2).mean()) / max(1e-30, np.sqrt((aL ** 2).mean()))
print('=== local() 语义：清零版 vs 持久版（同一项目文件、同一输入）===')
print('  样本数 %d' % len(L))
print('  最大绝对差   %.3e' % d)
print('  相对 RMS 差  %.3e' % rel)
print('  结论：%s' % ('逐位一致 → 当前母版未触发该偏差（但工具自身无法发现此类回归）'
                   if d == 0.0 else '出现差异 → 偏差已在当前母版上造成数值失真'))
if d != 0.0:
    i = int(np.abs(aL - bL).argmax())
    print('  首个最大差位置：样本 %d' % i)
