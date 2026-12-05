# -*- coding: utf-8 -*-
"""eel2cpp —— 把 EEL2 项目转成 C++ 源码（M1 的第二个实现）。

为什么这么做
------------
GitHub 不可达 → 拿不到 WDL/eel2 源码，C++ 侧无法"移植现成 VM"。
但项目自带的 `x176_eel_tools` 里已有一套经过真机探针校准的 EEL2 **前端**
（词法 / Pratt 语法分析 / 语义约定）。本模块只做一件事：复用那套前端，
把 AST 直接发射成 C++ —— 于是 "语义规范" 只有一份，两个实现不会各说各话。

输出不是一个通用 VM，而是**针对当前项目生成的特化 C++**（X176 只用 11 个内建、
没有 @block / input / slider），因此没有解释器开销。

语义对齐要点（与 x176_eel_tools 的 _PRELUDE 逐条对应）
------------------------------------------------------
- 除法零：a/b → b!=0 时 a/b；a>0 → +inf；a<0 → -inf；否则 nan
- 取模：|fmod(a,b)|；b==0 → 0（Python 侧 ValueError 兜底）
- pow：C pow 在 0^负数 上给 inf，Python 抛 ValueError 给 nan → 显式对齐
- abs/floor/sqrt/sin/cos/tan/exp：与 _PRELUDE 相同
- 逻辑真值：abs(x) > 1e-5；`!` 是 abs(x) <= 1e-5
- local() 跨调用持久 → 函数专属静态槽 g_<fn>__<name>（真机探针 P01）
"""
from __future__ import annotations

import os
import sys
from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader

_HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(_HERE))
TOOLS_TXT = os.path.join(ROOT, 'tools', 'x176_eel_tools.py')


def load_tools(path=TOOLS_TXT):
    loader = SourceFileLoader('x176_eel_tools', path)
    spec = spec_from_loader(loader.name, loader)
    mod = module_from_spec(spec)
    sys.modules['x176_eel_tools'] = mod
    loader.exec_module(mod)
    return mod


TOOLS = load_tools()

# EEL2 内建 → C++ 目标（与 tools.BUILTIN 一一对应）
BUILTIN_CPP = {
    'abs': 'std::fabs',
    'floor': '_floor',
    'max': '_max',
    'min': '_min',
    'pow': '_pow',
    'sqrt': '_sqrt',
    'sin': 'std::sin',
    'cos': 'std::cos',
    'tan': 'std::tan',
    'exp': 'std::exp',
}

PRELUDE = r'''
// ---- EEL2 语义辅助函数（逐条对应 x176_eel_tools._PRELUDE）----
static inline double _floor(double x) { return std::floor(x); }

static inline double _div(double a, double b) {
    if (b != 0.0) return a / b;
    if (a > 0.0)  return HUGE_VAL;
    if (a < 0.0)  return -HUGE_VAL;
    return NAN;
}

static inline double _mod(double a, double b) {
    if (b == 0.0) return 0.0;            // Python: ValueError -> 0.0
    return std::fabs(std::fmod(a, b));   // 真机 P04-P06：绝对值式
}

static inline double _pow(double a, double b) {
    if (a == 0.0 && b < 0.0) return NAN; // Python: ValueError -> nan
    double r = std::pow(a, b);
    return r;                            // 其余与 C pow 一致（含 nan 传播）
}

static inline double _sqrt(double x) { return std::sqrt(std::fabs(x)); }

static inline double _max(double a, double b) { return (b > a) ? b : a; }  // 对齐 Python max(a,b)
static inline double _min(double a, double b) { return (b < a) ? b : a; }

static inline bool _truth(double x) { return std::fabs(x) > 1e-5; }

// 内存下标：NaN/inf/越界都必须响亮失败，不许静默 UB
static inline long long _ix(double x) {
    if (!std::isfinite(x)) {
        std::fprintf(stderr, "FATAL: memory index is not finite (%g)\n", x);
        std::exit(3);
    }
    long long i = (long long)x;          // 截断方向与 Python int() 一致
    if (i < 0 || i >= MEM_SIZE) {
        std::fprintf(stderr, "FATAL: memory index %lld out of range 0..%d\n", i, MEM_SIZE - 1);
        std::exit(3);
    }
    return i;
}
'''

MAIN_CPP = r'''
// ---- 宿主入口：读 interleaved float64 -> 跑 @sample -> 写回 ----
static inline double _now_us() {
    using namespace std::chrono;
    return duration_cast<duration<double, std::micro>>(
               steady_clock::now().time_since_epoch()).count();
}

int main(int argc, char** argv) {
    if (argc < 4) {
        std::fprintf(stderr, "usage: %s <in.f64> <out.f64> <frames> [srate] [mem_dump]\n", argv[0]);
        return 2;
    }
    const char* in_path = argv[1];
    const char* out_path = argv[2];
    long long n = std::atoll(argv[3]);
    g_srate = (argc > 4) ? std::atof(argv[4]) : 48000.0;

    std::vector<double> buf((size_t)n * 2);
    FILE* fi = std::fopen(in_path, "rb");
    if (!fi) { std::fprintf(stderr, "FATAL: cannot open %s\n", in_path); return 2; }
    size_t got = std::fread(buf.data(), sizeof(double), buf.size(), fi);
    std::fclose(fi);
    if (got != buf.size()) {
        std::fprintf(stderr, "FATAL: input short read (%zu of %zu doubles)\n", got, buf.size());
        return 2;
    }

    double t0 = _now_us();
    x_init();
    double t_init = (_now_us() - t0) / 1e6;

    t0 = _now_us();
    for (long long i = 0; i < n; ++i) {
        g_spl0 = buf[(size_t)i * 2];
        g_spl1 = buf[(size_t)i * 2 + 1];
        x_sample();
        buf[(size_t)i * 2] = g_spl0;
        buf[(size_t)i * 2 + 1] = g_spl1;
    }
    double elapsed = _now_us() - t0;

    FILE* fo = std::fopen(out_path, "wb");
    if (!fo) { std::fprintf(stderr, "FATAL: cannot open %s\n", out_path); return 2; }
    std::fwrite(buf.data(), sizeof(double), buf.size(), fo);
    std::fclose(fo);

    // 可选：把整个内存数组原样写出，供 Python 侧做状态级对拍（音频一致 ≠ 状态一致）
    if (argc > 5) {
        FILE* fm = std::fopen(argv[5], "wb");
        if (!fm) { std::fprintf(stderr, "FATAL: cannot open %s\n", argv[5]); return 2; }
        std::fwrite(M, sizeof(double), (size_t)MEM_SIZE, fm);
        std::fclose(fm);
    }

    std::printf("{\"frames\": %lld, \"init_s\": %.6f, \"us\": %.3f, \"us_per_sample\": %.4f, \"realtime_x\": %.2f}\n",
                n, t_init, elapsed, elapsed / (double)n,
                (n / g_srate) / (elapsed / 1e6));
    return 0;
}
'''


class CppGen:
    """AST → C++。每个表达式节点返回**无副作用**的 C++ 表达式串；有副作用的节点
    先把语句写进 self.lines，再返回临时变量名。这样天然满足"从左到右求值"。"""

    def __init__(self, userfuncs):
        self.userfuncs = set(userfuncs)
        self.lines: list[str] = []
        self.ind = 1
        self.nt = 0
        self.boolx = set()
        self.globals = set()
        self.params = set()
        self.locals = set()
        self.fnprefix = '_top'
        self.local_slots = set()

    # ---- 基础设施 ----
    def tmp(self):
        self.nt += 1
        return '_t%d' % self.nt

    def emit(self, s):
        self.lines.append('    ' * self.ind + s)

    def capture(self, fn):
        """在独立缓冲里执行 fn，返回 (行列表, 返回值)。"""
        saved, self.lines = self.lines, []
        v = fn()
        got, self.lines = self.lines, saved
        return got, v

    def splice(self, lines, extra_indent=1):
        for l in lines:
            self.lines.append('    ' * extra_indent + l)

    def var(self, name):
        if name in self.params:
            return 'p_' + name
        if name in self.locals:
            slot = 'g_%s__%s' % (self.fnprefix, name)
            self.local_slots.add(slot)
            return slot
        self.globals.add(name)
        return 'g_' + name

    def truth(self, s):
        if s in self.boolx:
            return s
        return '(_truth(%s))' % s

    def num(self, v):
        if isinstance(v, str):
            f = float(v)
        else:
            f = v
        if f == int(f) and abs(f) < 1e15:
            return '%.1f' % f
        return repr(float(f))

    # ---- 表达式 ----
    def expr(self, n):
        k = n[0]
        if k == 'num':
            return self.num(n[1])
        if k == 'var':
            return self.var(n[1])
        if k == 'idx':
            b = self.expr(n[1])
            o = self.expr(n[2])
            return 'M[_ix(%s + %s + 1e-5)]' % (b, o)
        if k == 'neg':
            return '(-%s)' % self.expr(n[1])
        if k == 'not':
            s = self.expr(n[1])
            r = '(!_truth(%s))' % s
            self.boolx.add(r)
            return r
        if k == 'bin':
            op = n[1]
            if op in ('&&', '||'):
                raise SyntaxError('unexpected operator %r' % op)
            a = self.expr(n[2])
            b = self.expr(n[3])
            if op in ('+', '-', '*'):
                return '(%s %s %s)' % (a, op, b)
            if op == '/':
                try:
                    bv = float(b)
                except (TypeError, ValueError):
                    bv = None
                if bv is not None and bv != 0.0:
                    return '(%s / %s)' % (a, b)
                return '_div(%s, %s)' % (a, b)
            if op == '%':
                return '_mod(%s, %s)' % (a, b)
            if op == '^':
                return '_pow(%s, %s)' % (a, b)
            if op == '==':
                r = '(std::fabs(%s - %s) < 1e-5)' % (a, b)
            elif op == '!=':
                r = '(std::fabs(%s - %s) >= 1e-5)' % (a, b)
            elif op in ('<', '>', '<=', '>='):
                r = '(%s %s %s)' % (a, op, b)
            else:
                raise SyntaxError('unknown binary op %r' % op)
            self.boolx.add(r)
            return r
        if k in ('and', 'or'):
            t = self.tmp()
            a = self.expr(n[1])
            self.emit('bool %s = %s;' % (t, self.truth(a)))
            self.emit('if (%s%s) {' % ('' if k == 'and' else '!', t))
            self.ind += 1
            b = self.expr(n[2])
            self.emit('%s = %s;' % (t, self.truth(b)))
            self.ind -= 1
            self.emit('}')
            self.boolx.add(t)
            return t
        if k == 'seq':
            items = n[1]
            if not items:
                return '0.0'
            for it in items[:-1]:
                self.stmt(it)
            return self.expr(items[-1])
        if k == 'tern':
            c = self.truth(self.expr(n[1]))
            la, ea = self.capture(lambda: self.expr(n[2]))
            lb, eb = self.capture(lambda: self.expr(n[3] if n[3] is not None else ('num', 0.0)))
            if not la and not lb:
                return '((%s) ? (%s) : (%s))' % (c, ea, eb)
            t = self.tmp()
            self.emit('double %s = 0.0;' % t)
            self.emit('if (%s) {' % c)
            self.splice(la)
            self.emit('    %s = %s;' % (t, ea))
            self.emit('} else {')
            self.splice(lb)
            self.emit('    %s = %s;' % (t, eb))
            self.emit('}')
            return t
        if k == 'assign':
            op, tgt, rhs = n[1], n[2], n[3]
            if tgt[0] == 'var':
                v = self.var(tgt[1])
                r = self.expr(rhs)
                if op == '=':
                    self.emit('%s = %s;' % (v, r))
                elif op == '/=':
                    self.emit('%s = _div(%s, %s);' % (v, v, r))
                elif op == '%=':
                    self.emit('%s = _mod(%s, %s);' % (v, v, r))
                else:
                    self.emit('%s = %s %s %s;' % (v, v, op[0], r))
                return v
            if tgt[0] == 'idx':
                b = self.expr(tgt[1])
                o = self.expr(tgt[2])
                it = self.tmp()
                self.emit('long long %s = _ix(%s + %s + 1e-5);' % (it, b, o))
                r = self.expr(rhs)
                if op == '=':
                    self.emit('M[%s] = %s;' % (it, r))
                elif op == '/=':
                    self.emit('M[%s] = _div(M[%s], %s);' % (it, it, r))
                elif op == '%=':
                    self.emit('M[%s] = _mod(M[%s], %s);' % (it, it, r))
                else:
                    self.emit('M[%s] = M[%s] %s %s;' % (it, it, op[0], r))
                return 'M[%s]' % it
            raise SyntaxError('bad assign target %r' % (tgt,))
        if k == 'call':
            name, args = n[1], n[2]
            if name == 'loop':
                c = self.expr(args[0])
                body = args[1] if len(args) > 1 else ('seq', [])
                lb, _ = self.capture(lambda: [self.stmt(it) for it in body[1]]
                                     if body[0] == 'seq' else self.stmt(body))
                cnt = self.tmp()
                self.emit('long long %s = (long long)(%s + 1e-6);' % (cnt, c))
                self.emit('if (%s < 0) %s = 0;' % (cnt, cnt))
                self.emit('for (long long _i_%s = 0; _i_%s < %s; ++_i_%s) {'
                          % (cnt, cnt, cnt, cnt))
                self.splice(lb)
                self.emit('}')
                return '0.0'
            ss = [self.expr(a) for a in args]
            if name in BUILTIN_CPP:
                return '%s(%s)' % (BUILTIN_CPP[name], ', '.join(ss))
            if name in self.userfuncs:
                return 'f_%s(%s)' % (name, ', '.join(ss))
            raise TOOLS._unknown_func(name, n[3] if len(n) > 3 else 0)
        raise SyntaxError('node %r' % (n,))

    def stmt(self, n):
        s = self.expr(n)
        if s not in self.boolx:
            self.emit('(void)(%s);' % s)

    # ---- 函数 ----
    def gen_func(self, name, params, locs, body, ret=True):
        self.fnprefix = name
        self.params = set(params)
        self.locals = set(locs)
        self.boolx = set()
        self.lines, self.ind = [], 1
        if ret:
            if body[0] == 'seq' and body[1]:
                for it in body[1][:-1]:
                    self.stmt(it)
                last = self.expr(body[1][-1])
            else:
                last = '0.0'
            self.emit('return %s;' % last)
        else:
            for it in body[1]:
                self.stmt(it)
            self.emit('return;')
        sig = 'static void %s(%s)' if not ret else 'static double %s(%s)'
        sig = sig % (('x_' + name) if name in ('init', 'sample') else ('f_' + name),
                     ', '.join('double p_' + p for p in params))
        return sig + ' {\n' + '\n'.join(self.lines) + '\n}'


def translate(src: str, mem: int = 700000, class_name: str = 'X176') -> str:
    """把 EEL2 源码整份转成 C++ 编译单元（字符串）。"""
    init_src, l0, samp_src, l1 = TOOLS.split_sections(src)

    pi = TOOLS.Parser(*TOOLS._prep(init_src, l0))
    fi, si = pi.toplevel()
    ps = TOOLS.Parser(*TOOLS._prep(samp_src, l1))
    fs, ss = ps.toplevel()
    if fs:
        raise SyntaxError('函数只能定义在初始化段')

    g = CppGen([f[0] for f in fi])
    funcs = []
    for (name, params, locs, body) in fi:
        funcs.append(g.gen_func(name, params, locs, body))
    g.locals = set()
    g.params = set()
    g.fnprefix = '_top'
    funcs.append(g.gen_func('init', [], [], si, ret=False))
    funcs.append(g.gen_func('sample', [], [], ss, ret=False))

    # spl0/spl1/srate 由宿主声明，其余才是项目自己的全局量
    globals_sorted = sorted(g.globals - {'spl0', 'spl1', 'srate'})
    slots_sorted = sorted(g.local_slots)

    out = []
    out.append('// generated by eel2cpp.py — 不要手改')
    out.append('// project: %s / %s' % (class_name, 'x176'))
    out.append('#include <cstdio>')
    out.append('#include <cstdlib>')
    out.append('#include <cmath>')
    out.append('#include <vector>')
    out.append('#include <chrono>')
    out.append('')
    out.append('#define MEM_SIZE %d' % mem)
    out.append('static double M[MEM_SIZE];')          # 静态区，启动自动清零
    out.append('static double g_spl0 = 0.0, g_spl1 = 0.0, g_srate = 48000.0;')
    if globals_sorted:
        out.append('// EEL2 全局量')
        for x in globals_sorted:
            out.append('static double g_%s = 0.0;' % x)
    if slots_sorted:
        out.append('// local() 持久槽（真机 P01：跨调用保留）')
        for x in slots_sorted:
            out.append('static double %s = 0.0;' % x)
    out.append(PRELUDE)

    # 先出原型，再出定义（EEL2 允许函数前向引用）
    for f in funcs:
        head = f.split('{', 1)[0].strip()
        out.append(head + ';')
    out.append('')
    for f in funcs:
        out.append(f)
    out.append(MAIN_CPP)
    return '\n'.join(out) + '\n'


def translate_file(path: str, mem: int = 700000) -> str:
    with open(path, encoding='utf-8-sig') as f:
        return translate(f.read(), mem=mem, class_name=os.path.basename(path))


if __name__ == '__main__':
    _p = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        ROOT, 'eel', 'X176_Freedom_1_8_41_WarmBody_Maintain.txt')
    cpp = translate_file(_p)
    outp = sys.argv[2] if len(sys.argv) > 2 else os.path.join(_HERE, 'out', 'gen', 'x176_host.cpp')
    os.makedirs(os.path.dirname(outp), exist_ok=True)
    with open(outp, 'w', encoding='utf-8') as f:
        f.write(cpp)
    print('wrote %s (%d lines, %d bytes)' % (outp, cpp.count('\n'), len(cpp)))
