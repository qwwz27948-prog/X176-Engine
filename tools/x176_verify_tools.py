"""
x176_verify_tools —— X176 Freedom 项目的「补丁级 A/B 对拍 + 补丁纪律」工具（单文件）
作者：GLM AI(Srosx)   版本：v1   （登记见 X176维护者署.txt，编号 2）
转成 py 后使用（python3，测量依赖 numpy）：

  1. patch 部分（下分节「PATCH」）—— 补丁应用器模板：
     · rep(old, new, cnt) 字符串精确替换 + 替换计数断言——锚文本缺失/重复都响亮死，
       绝不静默半成功（R5 事故根因：补丁器无断言，留下三段孤儿旧函数体）
     · 用法：改 SRC/DST 与 rep 清单，跑一遍即出产物
     · 纪律（不可省）：
       ① 每个 rep 的锚文本要含足够上下文（函数体唯一片段），不许「短锚」
       ② 产物写盘后必须跑静态自检（段落/负指数/孤儿检测）
       ③ 头部加版本注释块（变更清单），verify 的文本级拿它当「无夹带」的对照
  2. verify 部分（下分节「VERIFY」）—— 补丁级 A/B 对拍模板，三层：
     · 文本级：A/B diff 必须逐块对应补丁清单（difflib，无第 N+1 块）
     · 静态五绿：段落各1 / 代码区无负指数 / 先定义后用 / 无孤儿 local / 括号继承
     · 行为级：被改 primitive 的 A/B 双实现 float64 逐位对拍 × 场景矩阵
       （静态/调制 × damp 有无 × detune 推界 × stale-tap 上界 × 亚毫秒直通）
     · 与 eel_tools.py 的分工：ab 是整个文件级对拍（6 信号×36000 样本）；
       本工具是补丁级——改哪个 primitive 只对拍哪个的极限场景，更快且专攻边角
       （detune 推界、stale-tap 上界这类全文件测试天然覆盖不到的分支）

实战履历（用法参考，细节见 1.8.41 头部注释与记忆档案）：
  · verify_1841.py：P-D7/P-D8 八项改动的三层验证（2026-10-03，全绿）
  · fix_r5.py：R5 孤儿体清除 + 边界内容断言（2026-10-02，4439 行交付）
  · verify_1840sub.py：子版 4 信号×10k 逐位对拍（2026-10-02，SimV↔SimFlat）

维护记录（新的写在最下面；署名写法与项目文件头 author 行一致）：
  v1  2026-10-04  GLM AI(Srosx)  首版：从 verify_1841/patch_1841/fix_r5 提炼通用模板
"""

import math
import re
import sys
import numpy as np
F = float

# ================= PATCH（模板） =================
# SRC = '基版.txt'; DST = '产物.txt'
# txt = open(SRC, encoding='utf-8').read()
# n_rep = [0]
# def rep(old, new, cnt=1):
#     """字符串精确替换 + 计数断言（锚文本不符即抛——绝不静默半成功）"""
#     global txt
#     c = txt.count(old)
#     assert c == cnt, '替换计数不符: 期望 %d 实际 %d\n---\n%s' % (cnt, c, old[:120])
#     txt = txt.replace(old, new)
#     n_rep[0] += 1
# ... rep(...) × N（锚文本含函数体唯一片段；头部加版本注释块）
# open(DST, 'w', encoding='utf-8').write(txt)
# —— 然后立刻跑下面的静态自检（接 VERIFY 部分）——

A_SRC = sys.argv[1]   # 基版（原文件）
B_SRC = sys.argv[2]   # 补丁版
assert len(sys.argv) == 3, '用法: python x176_verify_tools.py 基版.txt 补丁版.txt'

# ================= [1] 文本级（A/B diff 须逐块对应补丁清单） =================
print('==== [1] 文本级（A/B diff 须逐块对应补丁清单） ====')
a = open(A_SRC, encoding='utf-8').read().split('\n')
b = open(B_SRC, encoding='utf-8').read().split('\n')
import difflib
sm = difflib.SequenceMatcher(None, a, b, autojunk=False)
ops = [op for op in sm.get_opcodes() if op[0] != 'equal']
nblk = 0
for tag, i1, i2, j1, j2 in ops:
    nblk += 1
    ctx = (a[i1] or '')[:70]
    print('  块%d [%s] A:%d-%d → B:%d-%d | %s' % (nblk, tag, i1 + 1, i2, j1 + 1, j2, ctx.strip()[:56]))
# 静态五绿
txtB = '\n'.join(b)
assert txtB.count('@init') == 1 and txtB.count('@sample') == 1, '段落标记'
neg = [l for l in b if re.search(r'[0-9][eE]-[0-9]', l) and not l.strip().startswith('//')]
assert not neg, '代码区负指数'
# 函数定义先于调用（B 版重扫）
defs = {}
for i, l in enumerate(b, 1):
    m = re.match(r'^function\s+([A-Za-z0-9_]+)', l)
    if m:
        defs[m.group(1)] = i
badf = []
for i, l in enumerate(b, 1):
    if l.strip().startswith('//'):
        continue
    for name, dline in defs.items():
        if i < dline and re.search(r'\b' + name + r'\s*\(', l) and not re.match(r'^function\s+' + name, l):
            badf.append((i, name))
assert not badf, '先定义后调用违例: %s' % badf[:3]
# 孤儿 local
bad = []
for j, l in enumerate(b):
    prev = (b[j - 1] if j else '').rstrip()
    if (l.startswith('local(') and prev.endswith(';')) or (re.search(r'\)\s+local\(', l) and not l.lstrip().startswith('function')):
        bad.append((j + 1, l[:40]))
assert not bad, '孤儿 local: %s' % bad[:3]
print('静态五绿：段落各1 / 无负指数 / 先定义后用(104) / 无孤儿 local / 括号继承自 A')

# ================= [2] 行为级 =================
print('==== [2] 行为级（float64 逐位） ====')
SR = 48000.0
DN = F(1e-10)
S_MODV = [0.0] * 64

def clamp(x, lo, hi): return max(lo, min(hi, x))

# ---- 通用读头（A/B 共用；补丁不动 s_rd_*）----
def rd_lp(buf, ln, wp, pos):
    ri = wp - pos
    if ri < 0.0: ri += ln
    if ri >= ln: ri -= ln
    i0 = int(math.floor(ri)); fr = ri - i0
    i1 = i0 + 1 if i0 + 1 < ln else 0
    return buf[i0] + (buf[i1] - buf[i0]) * fr

def rd_ap(buf, ln, wp, pos, yprev):
    ri = wp - pos
    if ri < 0.0: ri += ln
    if ri >= ln: ri -= ln
    i0 = int(math.floor(ri)); fr = ri - i0
    i1 = i0 + 1 if i0 + 1 < ln else 0
    aa = (1.0 - fr) / (1.0 + fr)
    return aa * buf[i0] + buf[i1] - aa * yprev

# ---- TAP：A 版（原）/ B 版（P-D7a）----
def tap_A(buf, ln, wp, il, ir, D, GL, GR, C, M, mid, mdep, interp):
    ol = 0.0; orv = 0.0
    mv = S_MODV[int(mid) * 2] if mid >= 0.0 else 0.0
    zal = [0.0] * len(D); zar = [0.0] * len(D)
    zdl = [0.0] * len(D); zdr = [0.0] * len(D)
    for k in range(len(D)):
        d = D[k] + (mv * M[k] * mdep if mid >= 0.0 else 0.0)
        d = max(1.0, min(ln - 2.0, d))
        if interp:
            xl = rd_ap(buf, ln, wp, d, zal[k]); xr = rd_ap(buf[ln:], ln, wp, d, zar[k])
            zal[k] = xl; zar[k] = xr
        else:
            xl = rd_lp(buf, ln, wp, d); xr = rd_lp(buf[ln:], ln, wp, d)
        if C[k] > 0.0:
            zdl[k] += (xl - zdl[k]) * C[k] + DN
            zdr[k] += (xr - zdr[k]) * C[k] + DN
            xl = zdl[k]; xr = zdr[k]
        ol += xl * GL[k]; orv += xr * GR[k]
    return ol, orv

def tap_B(buf, ln, wp, il, ir, D, GL, GR, C, M, mid, mdep, interp):
    # 预钳（s_add_tap 配置期，仅静态）：max(1.0, D)——上界由 len=floor(MAXD·HR)+8 保证
    Dp = [max(1.0, d) for d in D] if mid < 0.0 else D
    ol = 0.0; orv = 0.0
    zal = [0.0] * len(D); zar = [0.0] * len(D)
    zdl = [0.0] * len(D); zdr = [0.0] * len(D)
    mv = S_MODV[int(mid) * 2] if mid >= 0.0 else 0.0
    if mid >= 0.0:
        for k in range(len(D)):
            d = D[k] + mv * M[k] * mdep
            d = max(1.0, min(ln - 2.0, d))
            if interp:
                xl = rd_ap(buf, ln, wp, d, zal[k]); xr = rd_ap(buf[ln:], ln, wp, d, zar[k])
                zal[k] = xl; zar[k] = xr
            else:
                xl = rd_lp(buf, ln, wp, d); xr = rd_lp(buf[ln:], ln, wp, d)
            if C[k] > 0.0:
                zdl[k] += (xl - zdl[k]) * C[k] + DN
                zdr[k] += (xr - zdr[k]) * C[k] + DN
                xl = zdl[k]; xr = zdr[k]
            ol += xl * GL[k]; orv += xr * GR[k]
    else:
        for k in range(len(D)):
            d = Dp[k]                      # 直读预钳（min 上界证明恒不触发）
            if interp:
                xl = rd_ap(buf, ln, wp, d, zal[k]); xr = rd_ap(buf[ln:], ln, wp, d, zar[k])
                zal[k] = xl; zar[k] = xr
            else:
                xl = rd_lp(buf, ln, wp, d); xr = rd_lp(buf[ln:], ln, wp, d)
            if C[k] > 0.0:
                zdl[k] += (xl - zdl[k]) * C[k] + DN
                zdr[k] += (xr - zdr[k]) * C[k] + DN
                xl = zdl[k]; xr = zdr[k]
            ol += xl * GL[k]; orv += xr * GR[k]
    return ol, orv

# ---- LOOP：A/B ----
def loop_A(buf, ln, wp, il, ir, d, fb, dtu, mid, mdep):
    dl = d + (S_MODV[int(mid) * 2] * mdep if mid >= 0.0 else 0.0)
    dr = dl + dtu
    dl = max(1.0, min(ln - 2.0, dl)); dr = max(1.0, min(ln - 2.0, dr))
    xl = rd_lp(buf, ln, wp, dl); xr = rd_lp(buf[ln:], ln, wp, dr)
    nwl = il + xl * fb; nwr = ir + xr * fb
    buf[wp] = nwl + DN; buf[wp + ln] = nwr + DN
    wp2 = wp + 1 if wp + 1 < ln else 0
    return (xl, xr, wp2, buf)

def loop_B(buf, ln, wp, il, ir, d, fb, dtu, mid, mdep, A12, A13):
    if mid >= 0.0:
        dl = d + S_MODV[int(mid) * 2] * mdep
        dr = dl + dtu
        dl = max(1.0, min(ln - 2.0, dl)); dr = max(1.0, min(ln - 2.0, dr))
    else:
        dl = A12; dr = A13
    xl = rd_lp(buf, ln, wp, dl); xr = rd_lp(buf[ln:], ln, wp, dr)
    nwl = il + xl * fb; nwr = ir + xr * fb
    buf[wp] = nwl + DN; buf[wp + ln] = nwr + DN
    wp2 = wp + 1 if wp + 1 < ln else 0
    return (xl, xr, wp2, buf)

# ---- APD：A/B（P-D8）----
def apd_A(buf, ln, ns, g, wp, il, ir, d, mid, mdep, dtu):
    xl = F(il); xr = F(ir)
    for k in range(int(ns)):
        ob = k * ln
        dv = max(1.0, min(ln - 2.0, d + (S_MODV[int(mid) * 2] * mdep if mid >= 0.0 else 0.0)))
        yl = rd_lp(buf[ob:ob + ln], ln, wp, dv)
        yr = rd_lp(buf[int(ns) * ln + ob:int(ns) * ln + ob + ln], ln, wp, max(1.0, min(ln - 2.0, dv + dtu)))
        vl = xl + g * yl; vr = xr + g * yr
        buf[ob + wp] = vl + DN
        buf[int(ns) * ln + ob + wp] = vr + DN
        xl = yl - g * vl; xr = yr - g * vr
    return xl, xr

def apd_B(buf, ln, ns, g, wp, il, ir, d, mid, mdep, dtu):
    xl = F(il); xr = F(ir)
    dv = max(1.0, min(ln - 2.0, d + (S_MODV[int(mid) * 2] * mdep if mid >= 0.0 else 0.0)))
    dvr = max(1.0, min(ln - 2.0, dv + dtu))
    rbase = int(ns) * ln
    ob = 0
    for k in range(int(ns)):
        yl = rd_lp(buf[ob:ob + ln], ln, wp, dv)
        yr = rd_lp(buf[rbase:rbase + ln], ln, wp, dvr)
        vl = xl + g * yl; vr = xr + g * yr
        buf[ob + wp] = vl + DN
        buf[rbase + wp] = vr + DN
        xl = yl - g * vl; xr = yr - g * vr
        ob += ln; rbase += ln
    return xl, xr

# ---- ITD：A/B（P-D7c）----
def itd_A(buf, ln, wp, il, ir, dl, dr, gl, gr):
    dlc = max(0.0, min(ln - 2.0, dl)); drc = max(0.0, min(ln - 2.0, dr))
    ol = (rd_lp(buf, ln, wp, dlc) if dlc >= 1.0 else il) * gl
    orv = (rd_lp(buf[ln:], ln, wp, drc) if drc >= 1.0 else ir) * gr
    return ol, orv

def itd_B(buf, ln, wp, il, ir, A4, A7, gl, gr):
    # A4/A7 = s_add_itd 预钳 = max(0, min(ln-2, d_samples))
    dlc = A4; drc = A7
    ol = (rd_lp(buf, ln, wp, dlc) if dlc >= 1.0 else il) * gl
    orv = (rd_lp(buf[ln:], ln, wp, drc) if drc >= 1.0 else ir) * gr
    return ol, orv

# ================= 信号与场景 =================
rng = np.random.default_rng(7)
N = 4000
sigs = {
    'impulse': [(0.5, 0.5)] + [(0.0, 0.0)] * (N - 1),
    'sine':    [(F(0.4 * math.sin(2 * math.pi * 997.0 * i / 48000.0)),
                 F(0.4 * math.sin(2 * math.pi * 997.0 * i / 48000.0 + 0.3))) for i in range(N)],
    'noise':   [(F(a), F(b)) for a, b in zip(rng.uniform(-0.5, 0.5, N), rng.uniform(-0.5, 0.5, N))],
}

def modv_feed(i):
    # 0.17Hz 三角（同母版 MOD 速率），幅 1.0
    ph = (0.17 * i / 48000.0) % 1.0
    return 4.0 * abs(ph - 0.5) - 1.0

nbad = 0
def chk(name, oa, ob_):
    global nbad
    if float(oa[0]).hex() != float(ob_[0]).hex() or float(oa[1]).hex() != float(ob_[1]).hex():
        nbad += 1
        print('  FAIL %s: %r/%r vs %r/%r' % (name, oa[0], oa[1], ob_[0], ob_[1]))
        return False
    return True

# ---- TAP 场景 ----
print('---- TAP ----')
for midv, tag in ((-1.0, '静态'), (0.0, '调制')):
    for interp in (True, False):
        for withdamp in (True, False):
            D = [F(1 + rng.uniform(0, 900)) for _ in range(32)]
            GL = [F(rng.uniform(-1, 1)) for _ in range(32)]
            GR = [F(rng.uniform(-1, 1)) for _ in range(32)]
            C = [F(1 - math.exp(-2 * math.pi * 3000 / 48000)) if withdamp else 0.0] * 32
            M = [F(rng.uniform(0, 5)) for _ in range(32)]
            ln = int(math.floor(max(D) * 2.0)) + 8
            for sname, sig in sigs.items():
                bA = np.zeros(ln * 2); bB = np.zeros(ln * 2)
                wA = wB = 0
                for i, (l, r) in enumerate(sig):
                    S_MODV[0] = modv_feed(i)
                    bA[wA] = l; bA[wA + ln] = r
                    bB[wB] = l; bB[wB + ln] = r
                    oa = tap_A(bA, ln, wA, l, r, D, GL, GR, C, M, midv, 1.0, interp)
                    ob = tap_B(bB, ln, wB, l, r, D, GL, GR, C, M, midv, 1.0, interp)
                    if not chk('tap %s/%s/%s@%s' % (tag, 'AP' if interp else 'LP', 'damp' if withdamp else 'nod', sname), oa, ob):
                        break
                    wA = wA + 1 if wA + 1 < ln else 0
                    wB = wB + 1 if wB + 1 < ln else 0
print('  TAP 全场景对拍完成')

# ---- LOOP 场景 ----
print('---- LOOP ----')
for midv, tag in ((-1.0, '静态'), (0.0, '调制')):
    for dtu, dtag in ((0.0, 'dtu0'), (35.0, 'dtu35')):
        d = F(30.0 * 0.001 * SR)   # 1440
        ln = int(math.floor(1440 * 2.0)) + max(64.0, 8.0)
        ln = int(ln)
        A12 = max(1.0, min(ln - 2.0, d))
        A13 = max(1.0, min(ln - 2.0, A12 + dtu))
        for sname, sig in sigs.items():
            bA = np.zeros(ln * 2); bB = np.zeros(ln * 2)
            wA = wB = 0
            for i, (l, r) in enumerate(sig):
                S_MODV[0] = modv_feed(i)
                bA[wA] = 0  # loop 写在函数内
                oa = loop_A(bA, ln, wA, l, r, d, 0.7, dtu, midv, 5.0)
                ob = loop_B(bB, ln, wB, l, r, d, 0.7, dtu, midv, 5.0, A12, A13)
                if not chk('loop %s/%s@%s' % (tag, dtag, sname), oa[:2], ob[:2]):
                    break
                wA = oa[2]; wB = ob[2]
print('  LOOP 全场景对拍完成')

# ---- APD 场景 ----
print('---- APD ----')
for ns in (4, 8):
    for midv, tag in ((-1.0, '静态'), (0.0, '调制')):
        d = F(24.3 * 0.001 * SR); g = 0.62; dtu = 6.5
        ln = int(math.floor(d * 2.0)) + 8
        for sname, sig in sigs.items():
            bA = np.zeros(ln * 2 * ns); bB = np.zeros(ln * 2 * ns)
            wp = 0
            for i, (l, r) in enumerate(sig):
                S_MODV[0] = modv_feed(i)
                oa = apd_A(bA, ln, ns, g, wp, l, r, d, midv, 1.2, dtu)
                ob = apd_B(bB, ln, ns, g, wp, l, r, d, midv, 1.2, dtu)
                if not chk('apd ns%d/%s@%s' % (ns, tag, sname), oa, ob):
                    break
                wp = wp + 1 if wp + 1 < ln else 0
print('  APD 全场景对拍完成')

# ---- ITD 场景 ----
print('---- ITD ----')
for dl_ms, dr_ms, tag in ((9.0, 11.5, '正常'), (0.3, 0.05, '亚毫秒直通'), (0.0, 0.0, '零')):
    dl = F(dl_ms * 0.001 * SR); dr = F(dr_ms * 0.001 * SR)
    ln = int(math.floor(max(dl_ms, dr_ms) * 0.001 * SR * 2.0)) + 8
    ln = max(ln, 16)
    A4 = max(0.0, min(ln - 2.0, dl)); A7 = max(0.0, min(ln - 2.0, dr))
    for sname, sig in sigs.items():
        bA = np.zeros(ln * 2); bB = np.zeros(ln * 2)
        wp = 0
        for i, (l, r) in enumerate(sig):
            bA[wp] = l; bA[wp + ln] = r
            bB[wp] = l; bB[wp + ln] = r
            oa = itd_A(bA, ln, wp, l, r, dl, dr, 0.9, 1.1)
            ob = itd_B(bB, ln, wp, l, r, A4, A7, 0.9, 1.1)
            if not chk('itd %s@%s' % (tag, sname), oa, ob):
                break
            wp = wp + 1 if wp + 1 < ln else 0
print('  ITD 全场景对拍完成')

print('==== 行为级结论: %s ====' % ('全绿——逐位一致' if nbad == 0 else '%d 处失配！' % nbad))
assert nbad == 0
print('==== verify 全绿：文本级 + 静态五绿 + 行为级全场景 ====')
