# Read-only mirror of the app's EelParams scan criteria, for the zone report.
import re, json, sys
from pathlib import Path

p = Path(sys.argv[1] if len(sys.argv) > 1 else r'android/app/assets/x176.eel')
text = p.read_text(encoding='utf-8-sig')
lines = text.split('\n')
sample_at = next((i for i, l in enumerate(lines) if l.strip().startswith('@sample')), len(lines))
ASSIGN = re.compile(r'^(\s*)([A-Za-z_][A-Za-z0-9_]*)(\s*=\s*)([-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?)(\s*;)(.*)$')
EQ = re.compile(r'set_p_eq\s*\(\s*(\d+)\s*,\s*([A-Za-z_][A-Za-z0-9_]*)\s*,\s*([^,]+?)\s*,\s*([^,]+?)\s*,\s*([^)]+?)\s*\)')
NODE = re.compile(r'node_begin\s*\(\s*(\d+)\s*,\s*([^,]+?)\s*,\s*([^)]+?)\s*\)')
NUM = re.compile(r'[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?')

def bare(l): return l[:-1] if l.endswith('\r') else l
def structural(n):
    return (n.startswith('TYPE_') or n.startswith('M_') or n.startswith('S_') or n.startswith('G_')
            or n.endswith('_SLOTS') or n.endswith('_STRIDE') or n.endswith('_OFFSET')
            or n.endswith('_POOL') or n.endswith('_MAX') or n.endswith('_MIN')
            or n.endswith('_NMAX') or n == 'MAX_NODES' or re.fullmatch(r'.*_[A-Z]?N', n) is not None)
def wanted(n):
    if n in ('spl0','spl1','srate','os'): return False
    return not (n.startswith('S_') or n.startswith('s_') or n.startswith('_'))
def comment(rest):
    k = rest.find('//')
    return rest[k+2:].strip()[:90] if k >= 0 else ''

def first_num_span(expr):
    m = NUM.search(expr)
    return (m.group(), m.start(), m.end()) if m else (None,-1,-1)

real_names = set()
for i in range(sample_at):
    l = bare(lines[i])
    if l.strip().startswith('//'): continue
    m = ASSIGN.match(l)
    if m: real_names.add(m.group(2))

pre, cons, adv = [], [], []
for i in range(sample_at):
    l = bare(lines[i])
    if l.strip().startswith('//'): continue
    m = ASSIGN.match(l)
    if not m: continue
    name = m.group(2)
    if not wanted(name): continue
    try: val = float(m.group(4))
    except ValueError: continue
    c = comment(m.group(6))
    row = dict(name=name, line=i+1, value=val, comment=c)
    if name.startswith('PRE_'): pre.append(row)
    elif name.startswith('CONST_'): cons.append(row)
    elif c and not structural(name): adv.append(row)

bands = []
weights = {}
for i, l0 in enumerate(lines):
    raw = bare(l0); t = raw.strip()
    if not t or t.startswith('//'): continue
    off = raw.index(t)
    nm = NODE.search(t)
    if nm:
        weights[int(nm.group(1))] = (nm.group(2), nm.group(3), i+1, off+nm.start(2), off+nm.start(3))
        continue
    m = EQ.search(t)
    if m:
        nid = int(m.group(1))
        freq, gain, q = m.group(3), m.group(4), m.group(5)
        mid, side = weights.get(nid, ('1.0','0.0',0,0,0))[:2]
        bands.append(dict(node=nid, type=m.group(2), line=i+1, freq=freq, gain=gain, q=q, mid=mid, side=side))

node_params = []
for b in bands:
    for role, expr in [('mid', b['mid']), ('side', b['side']), ('freq', b['freq']), ('gain', b['gain']), ('q', b['q'])]:
        nm, st, en = first_num_span(expr)
        if nm is not None:
            node_params.append(dict(node=b['node'], role=role, expr=expr, number=nm, line=b['line']))

out = dict(file=str(p), lines=len(lines), sample_line=sample_at+1,
           pre=pre, node_params=node_params, bands=bands, const=cons, advanced=adv)
print(json.dumps(out, ensure_ascii=False, indent=2))