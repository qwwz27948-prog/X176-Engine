#!/usr/bin/env python3
# -*- coding: utf-8 -*-
r"""
res.py —— 线上资源获取器（Agent 自用工具箱）  v1.2
目的：把「想到要什么资源 → 搜 → 下载 → 转成 Android 可用格式」压成一条命令。

常用：
  res doctor                                     体检所有源（--fix 自动写入可用镜像）
  res search inter --npm                         搜 npm 包
  res search "core" --maven                      搜 Maven（androidx 等）
  res aar androidx.core:core --save D:\libs      下 AAR 并拆出 classes.jar / res
  res aar androidx.core:core --meta --license    读 Manifest 元数据 / 许可证
  res aar androidx.core:core --r-java D:\java    R.txt → R.java（纯资源库接入）
  res aar androidx.core:core --with-deps --classes D:\libs\jar
                                                 下整个依赖闭包并抽出 classes.jar
  res deps androidx.core:core --deep --size      传递依赖 + 冲突 + 体积（并发 HEAD）
  res npm @material-design-icons/svg --list svg  列包内文件
  res npm lucide-static --license                看许可证
  res icon md home settings --out D:\res         图标 → Android vector XML
  res icon lucide --find bell                    按关键词找图标
  res iconify home --limit 20                    Iconify 聚合检索（20 万+ 图标）
  res iconify --get mdi:home,ph:bell --preview p.html --out D:\res
  res lottie equalizer                           搜 LottieFiles 免费矢量动画
  res lottie equalizer --get 1 --out D:\res      下第 1 个 → 纯 Lottie JSON
  res lottie --get <URL> --optimize              下直链并压缩 JSON
  res font inter --weight 400 --out D:\res       字体 → TTF（必要时 woff2 转 ttf）
  res font noto-sans-sc --subset "签到中"        中文按字符直取（几 KB，不下全量）
  res font inter --charset common3500            内置字符集（ascii/gb2312/common3500）
  res font inter --pin wght=700                  可变字体轴实例化
  res img logo.png --size 48 --format webp       位图 → drawable-mdpi..xxxhdpi
  res svg2vec a.svg b.svg --out D:\res\res       批量 SVG → Android vector
  res install --manifest res.json                按清单批量安装并写 res.lock
  res install --check / --frozen                 校验锁 / 锁定版本重装
  res get https://raw.githubusercontent.com/...  任意 URL 直接取
  res config                                     查看/修改镜像配置
  res stats                                      下载台账与缓存统计
  res recent -n 20                               最近取过的资源（本地台账）
  res cache prune --days 30                      清理 30 天前的缓存
  res selftest                                   离线自检（改完必跑）

全局开关（可放在子命令前后）：
  --json      机器可读输出（agent 用）
  --refresh   忽略缓存重新拉取
  --dry-run   只报告将做什么，不落盘

约定：
  · 缓存默认 %LOCALAPPDATA%\resgate，可用环境变量 RESGATE_CACHE 覆盖
  · 镜像默认国内可达（npmmirror / 阿里云），可用 res config 或环境变量覆盖
  · 所有落盘带 sha256 台账；解压有单文件/累计上限
  · --check 需要本机 aapt2（可用环境变量 AAPT2 指定路径），缺失时自动跳过
"""

import argparse
import base64
import fnmatch
import hashlib
import html as htmllib
import io
import json
import math
import os
import re
import shutil
import socket
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
import xml.etree.ElementTree as ET

VERSION = "1.2.0"
UA = "resgate/1.2 (python-urllib; android asset fetcher)"
TIMEOUT = 40

REPOS = {
    "google": "https://maven.aliyun.com/repository/google/",
    "central": "https://maven.aliyun.com/repository/public/",
    "huawei": "https://repo.huaweicloud.com/repository/maven/",
    "tencent": "https://mirrors.cloud.tencent.com/nexus/repository/maven-public/",
    "google_direct": "https://dl.google.com/android/maven2/",
    "jitpack": "https://jitpack.io/",
}
REPO_ORDER = ["google", "central", "huawei", "tencent", "google_direct"]
NPM = "https://registry.npmmirror.com/"
NPM_BACKUP = "https://registry.npmjs.org/"
PYPI = "https://mirrors.aliyun.com/pypi/simple"

CACHE = os.path.join(os.environ.get("RESGATE_CACHE") or
                     os.path.join(os.environ.get("LOCALAPPDATA", os.path.expanduser("~")), "resgate"))
DIR_META = os.path.join(CACHE, "meta")
DIR_PKG = os.path.join(CACHE, "pkg")
DIR_FILE = os.path.join(CACHE, "files")
LEDGER = os.path.join(CACHE, "index.jsonl")
CONFIG_PATH = os.path.join(CACHE, "config.json")
MAX_MEMBER = 256 * 1024 * 1024
MAX_TOTAL = 1024 * 1024 * 1024

ICON_PACKS = {
    "md":     ("@material-design-icons/svg", "PLACEHOLDER"),
    "lucide": ("lucide-static", "package/icons/{name}.svg"),
    "bootstrap": ("bootstrap-icons", "package/icons/{name}.svg"),
    "hero":   ("heroicons", "PLACEHOLDER"),
    "simple": ("simple-icons", "PLACEHOLDER"),
}

JSON_MODE = False
REFRESH = False
DRY_RUN = False


# ---------------------------------------------------------------- 基础设施

def eprint(*a):
    print(*a, file=sys.stderr)


def say(*a):
    """人读输出；--json 模式下静默"""
    if not JSON_MODE:
        print(*a)


def ensure_dirs():
    for d in (CACHE, DIR_META, DIR_PKG, DIR_FILE):
        os.makedirs(d, exist_ok=True)


def load_config():
    try:
        with open(CONFIG_PATH, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, json.JSONDecodeError):
        return {}


def save_config(cfg):
    ensure_dirs()
    write_json(CONFIG_PATH, cfg)


def apply_config():
    """本地 config.json + 环境变量覆盖镜像配置（优先级：环境变量 > 配置 > 内置）"""
    global NPM, REPO_ORDER
    cfg = load_config()
    for k, v in (cfg.get("repos") or {}).items():
        if v:
            REPOS[k] = str(v).rstrip("/") + "/"
    order = [x for x in (cfg.get("repo_order") or []) if x in REPOS]
    if order:
        REPO_ORDER = order
    if cfg.get("npm"):
        NPM = str(cfg["npm"]).rstrip("/") + "/"
    env = os.environ.get("RESGATE_REPOS")
    if env:
        picked = [x.strip() for x in env.split(",") if x.strip() in REPOS]
        if picked:
            REPO_ORDER = picked
    if os.environ.get("RESGATE_NPM"):
        NPM = os.environ["RESGATE_NPM"].rstrip("/") + "/"


def repos_for(choice="auto"):
    if choice and choice not in ("auto", "both"):
        return (choice,)
    return tuple(REPO_ORDER)


def repos_for_coord(coord, choice="auto"):
    rs = list(repos_for(choice))
    if coord.startswith("com.github.") and "jitpack" not in rs:
        rs.insert(0, "jitpack")
    return tuple(rs)


def cache_fresh(path, ttl):
    return bool(os.path.exists(path)) and not REFRESH and \
        (time.time() - os.path.getmtime(path) < ttl)


_progress_shown = [False]


def _progress(got, total):
    if not (sys.stderr.isatty() and total > 2 * 1024 * 1024):
        return
    pct = got * 100 // total if total else 0
    sys.stderr.write(f"\r    下载 {human(got)} / {human(total)}  {pct:3d}%")
    sys.stderr.flush()
    _progress_shown[0] = True


def _progress_end():
    if _progress_shown[0]:
        sys.stderr.write("\n")
        sys.stderr.flush()
        _progress_shown[0] = False


# ── 本地代理探测（2026-11-14）────────────────────────────────────────────────
# 这台机器的系统代理是关的（ProxyEnable=0），只有显式配了代理的程序才走隧道。
# 同一份 raw.githubusercontent.com 文件实测：
#   直连     -> 0.2s 连接被重置（http=000）
#   走 7897  -> 1.3s 200，652 KB/s
# 所以「GitHub 不可达」不是线路问题，是没走代理。这里自动找本地代理，找不到才裸连。
_LOCAL_PROXY_PORTS = (7897, 7890, 7891, 7899, 1080, 10808, 10809, 2080, 8889)
PROXY = None
_PROXY_CHECKED = False
_OPENER = None


def _proxy_live(purl):
    """TCP 探端口有没有人听——比发一个 HTTP 请求快得多。"""
    try:
        hostport = purl.split("//", 1)[-1].split("/")[0]
        host, _, port = hostport.partition(":")
        with socket.create_connection((host, int(port or 80)), timeout=0.35):
            return True
    except OSError:
        return False


def detect_proxy(force=False):
    """环境变量 → config.json 的 proxy → 本地常见端口。只认端口真的在听的。"""
    global PROXY, _PROXY_CHECKED
    if _PROXY_CHECKED and not force:
        return PROXY
    _PROXY_CHECKED = True
    PROXY = None
    for k in ("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy",
              "ALL_PROXY", "all_proxy"):
        v = os.environ.get(k)
        if v:
            PROXY = v if "://" in v else "http://" + v
            return PROXY
    try:
        p = (load_config() or {}).get("proxy")
        if p:
            PROXY = p if "://" in p else "http://" + p
            return PROXY
    except Exception:  # noqa: BLE001
        pass
    for port in _LOCAL_PROXY_PORTS:
        cand = "http://127.0.0.1:%d" % port
        if _proxy_live(cand):
            PROXY = cand
            return PROXY
    return None


def _urlopen(req, timeout):
    """优先走探测到的代理；代理这次不通就当场退回直连，并停用代理。"""
    global PROXY, _OPENER
    p = detect_proxy()
    if not p:
        return urllib.request.urlopen(req, timeout=timeout)
    if _OPENER is None:
        _OPENER = urllib.request.build_opener(
            urllib.request.ProxyHandler({"http": p, "https": p}))
    try:
        return _OPENER.open(req, timeout=timeout)
    except urllib.error.HTTPError:
        raise                       # 4xx/5xx 是有效响应，别当成代理故障
    except Exception:               # noqa: BLE001
        # 本次退回直连，但**不清掉代理设置**：一次瞬时失败不该让整个进程都裸连。
        return urllib.request.urlopen(req, timeout=timeout)


def http(url, dest=None, head=False, retries=2, ua=None, timeout=None):
    """GET(或 HEAD)。dest 不为空则流式落盘，返回 (落盘路径, 字节数)。4xx 不重试。

    timeout 不传则用全局 TIMEOUT；已知不可达的源必须传小值 + retries=0，
    否则一次调用就要耗掉 TIMEOUT × (retries+1)，整条命令看起来像卡死。
    """
    if not str(url).startswith(("http://", "https://")):
        raise RuntimeError(f"只允许 http/https: {url}")
    last = None
    for attempt in range(retries + 1):
        try:
            req = urllib.request.Request(url, method="HEAD" if head else "GET")
            req.add_header("User-Agent", ua or UA)
            req.add_header("Accept", "*/*")
            with _urlopen(req, timeout or TIMEOUT) as r:
                if head:
                    return None, int(r.headers.get("Content-Length") or 0)
                if dest:
                    total = int(r.headers.get("Content-Length") or 0)
                    os.makedirs(os.path.dirname(os.path.abspath(dest)), exist_ok=True)
                    tmp = dest + ".part"
                    got = 0
                    with open(tmp, "wb") as f:
                        while True:
                            chunk = r.read(1 << 18)
                            if not chunk:
                                break
                            f.write(chunk)
                            got += len(chunk)
                            _progress(got, total)
                    _progress_end()
                    shutil.move(tmp, dest)
                    return dest, got
                data = r.read()
                return data, len(data)
        except urllib.error.HTTPError as e:
            last = e
            if 400 <= e.code < 500 and e.code != 429:
                raise RuntimeError(f"HTTP {e.code} {url}")
        except Exception as e:  # noqa: BLE001
            last = e
        if attempt < retries:
            time.sleep(0.6 * (attempt + 1))
    raise RuntimeError(f"HTTP 失败 {url}: {last}")


def http_text(url):
    data, _ = http(url)
    return data.decode("utf-8", "replace")


def human(n):
    n = float(n)
    for u in ("B", "KB", "MB", "GB"):
        if n < 1024 or u == "GB":
            return f"{n:.0f} {u}" if u == "B" else f"{n:.1f} {u}"
        n /= 1024
    return f"{n:.1f} GB"


def cache_path(kind, name):
    ensure_dirs()
    return os.path.join(DIR_META if kind == "meta" else DIR_PKG, name)


def safe_join(root, rel):
    """拒绝 .. 与绝对路径，防止压缩包路径穿越"""
    parts = [p for p in rel.replace("\\", "/").split("/") if p not in ("", ".", "..")]
    return os.path.join(root, *parts)


def _print_conflicts(conflicts):
    for c in conflicts[:15]:
        say(f"  ⚠ 版本冲突 {c['ga']}: 采用 {c['picked']}，忽略 {c['skipped']}")
    if len(conflicts) > 15:
        say(f"  … 另有 {len(conflicts) - 15} 条冲突（--json 查看全部）")


def write_json(path, obj):
    with open(path, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False, indent=1)


def read_json(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def record(kind, name, src="", path="", size=0):
    """本地下载台账，供 res recent / res stats 使用"""
    if DRY_RUN or not path:
        return
    ensure_dirs()
    entry = {"t": int(time.time()), "kind": kind, "name": name,
             "src": src, "path": path, "size": size}
    try:
        if os.path.isfile(path):
            entry["sha256"] = sha256_file(path)
    except OSError:
        pass
    try:
        with open(LEDGER, "a", encoding="utf-8") as f:
            f.write(json.dumps(entry, ensure_ascii=False) + "\n")
    except OSError:
        pass


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def fit_member(size, total):
    """解压炸弹防护：单文件 ≤ 256MB，累计 ≤ 1GB"""
    return size <= MAX_MEMBER and total + size <= MAX_TOTAL


def find_aapt2():
    p = os.environ.get("AAPT2")
    if p and os.path.isfile(p):
        return p
    exe = shutil.which("aapt2")
    if exe:
        return exe
    roots = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
             os.path.expanduser("~/AppData/Local/Android/Sdk"), r"C:\Android\Sdk",
             r"C:\x176\toolbox", r"C:\x176\tools", "/opt/android-sdk"]
    for root in roots:
        if not root or not os.path.isdir(root):
            continue
        for dirpath, dirnames, filenames in os.walk(root):
            if "aapt2.exe" in filenames:
                return os.path.join(dirpath, "aapt2.exe")
            if "aapt2" in filenames:
                return os.path.join(dirpath, "aapt2")
            if dirpath.count(os.sep) - root.count(os.sep) > 4:
                dirnames[:] = []
    return None


def aapt2_check(files):
    """用 aapt2 compile 验证生成的 vector XML；返回 (ok, 错误列表, aapt2 路径)"""
    exe = find_aapt2()
    if not exe:
        return None, [], None
    errs = []
    tmp = os.path.join(CACHE, "check")
    os.makedirs(tmp, exist_ok=True)
    for f in files:
        try:
            r = subprocess.run([exe, "compile", f, "-o", tmp],
                               capture_output=True, text=True, timeout=120)
            if r.returncode != 0:
                errs.append(f"{os.path.basename(f)}: {(r.stderr or r.stdout).strip()[:300]}")
        except Exception as e:  # noqa: BLE001
            errs.append(f"{os.path.basename(f)}: {e}")
    return (len(errs) == 0), errs, exe


# ---------------------------------------------------------------- Maven

def mvn_path(coord):
    if ":" not in coord:
        raise SystemExit(f"坐标格式应为 group:artifact，收到 {coord}")
    g, a = coord.split(":", 1)
    return g, a, g.replace(".", "/") + "/" + a


def mvn_meta(coord, repo):
    """返回 (latest, [versions])"""
    g, a, p = mvn_path(coord)
    url = f"{REPOS[repo]}{p}/maven-metadata.xml"
    ck = cache_path("meta", f"mvn_{repo}_{g}_{a}.xml")
    txt = None
    if cache_fresh(ck, 86400 * 7):
        txt = open(ck, encoding="utf-8", errors="replace").read()
    else:
        try:
            txt = http_text(url)
            with open(ck, "w", encoding="utf-8") as f:
                f.write(txt)
        except RuntimeError:
            return None, []
    try:
        root = ET.fromstring(txt)
    except ET.ParseError:
        return None, []
    latest = None
    versions = []
    for el in root.iter():
        tag = el.tag.split("}")[-1]
        if tag == "latest" and el.text:
            latest = el.text.strip()
        elif tag == "release" and el.text and not latest:
            latest = el.text.strip()
        elif tag == "version" and el.text:
            versions.append(el.text.strip())
    return latest, versions


def mvn_resolve(coord, want=None, repos=None):
    """解析版本与仓库。返回 (repo, version)。"""
    if not repos:
        repos = tuple(REPO_ORDER)
    tried = []
    for r in repos:
        latest, versions = mvn_meta(coord, r)
        tried.append((r, latest, len(versions)))
        if versions:
            if want:
                if want in versions:
                    return r, want
                continue
            if latest and latest in versions:
                return r, latest
            return r, versions[-1]
    detail = "; ".join(f"{r}:latest={l} n={n}" for r, l, n in tried)
    raise SystemExit(f"在 {repos} 里找不到 {coord}（{detail}）")


def mvn_artifact_url(repo, coord, version, ext):
    g, a, p = mvn_path(coord)
    return f"{REPOS[repo]}{p}/{version}/{a}-{version}.{ext}"


def _tag(e):
    return e.tag.split("}")[-1]


def _subst(v, props):
    v = (v or "").strip()
    for _ in range(4):
        nv = re.sub(r"\$\{([^}]+)\}", lambda m: props.get(m.group(1), m.group(0)), v)
        if nv == v:
            break
        v = nv
    return v


def _norm_ver(v):
    """[2.10.0] / (1.0,2.0) 之类写成单值版本"""
    v = (v or "").strip()
    m = re.fullmatch(r"[\[\(]\s*([^,\]\)]+)\s*[\]\)]", v)
    return m.group(1).strip() if m else v


def mvn_pom_text(coord, version, repo):
    g, a, p = mvn_path(coord)
    ck = cache_path("meta", f"mvn_{repo}_{g}_{a}_{version}.pom")
    if cache_fresh(ck, 86400 * 7):
        return open(ck, encoding="utf-8", errors="replace").read()
    txt = http_text(f"{REPOS[repo]}{p}/{version}/{a}-{version}.pom")
    with open(ck, "w", encoding="utf-8") as f:
        f.write(txt)
    return txt


def mvn_pom_info(coord, version, repo):
    """解析 pom：props / parent / 直接依赖 / dependencyManagement（不做继承展开）"""
    try:
        txt = mvn_pom_text(coord, version, repo)
        root = ET.fromstring(txt)
    except (RuntimeError, ET.ParseError):
        return None
    kids = {_tag(c): c for c in root}
    props = {}
    if "properties" in kids:
        for c in kids["properties"]:
            props[_tag(c)] = (c.text or "").strip()
    parent = None
    if "parent" in kids:
        parent = {_tag(c): (c.text or "").strip() for c in kids["parent"]}
    g, a, _ = mvn_path(coord)
    props.setdefault("project.groupId", g)
    props.setdefault("project.artifactId", a)
    props.setdefault("project.version", version)
    if parent:
        props.setdefault("project.parent.version", parent.get("version", ""))

    def deps_of(node):
        out = []
        if node is None:
            return out
        for el in node:
            if _tag(el) != "dependency":
                continue
            d = {_tag(c): (c.text or "").strip() for c in el}
            if d.get("scope") in ("test", "provided", "system") or d.get("optional") == "true":
                continue
            if not d.get("groupId") or not d.get("artifactId"):
                continue
            out.append(d)
        return out

    deps = deps_of(kids.get("dependencies"))
    mgmt = {}
    dm = kids.get("dependencyManagement")
    if dm is not None:
        for c in dm:
            if _tag(c) == "dependencies":
                for d in deps_of(c):
                    mgmt[f"{d['groupId']}:{d['artifactId']}"] = d.get("version", "")
    return {"props": props, "parent": parent, "deps": deps, "mgmt": mgmt}


def mvn_effective(coord, version, repo, depth=0):
    """展开父 pom，返回 (props, dependencyManagement)"""
    info = mvn_pom_info(coord, version, repo)
    if info is None:
        return {}, {}
    props, mgmt = {}, {}
    parent = info.get("parent")
    if parent and depth < 4 and parent.get("artifactId"):
        pcoord = f"{parent.get('groupId')}:{parent.get('artifactId')}"
        pprops, pmgmt = mvn_effective(pcoord, parent.get("version", ""), repo, depth + 1)
        props.update(pprops)
        mgmt.update(pmgmt)
    props.update(info["props"])
    for k, v in list(info["mgmt"].items()):
        mgmt[k] = _norm_ver(_subst(v, props))
    return props, mgmt


def mvn_repo_for(coord, version, repos):
    for r in repos:
        _, versions = mvn_meta(coord, r)
        if version in versions:
            return r
    return None


def mvn_closure(coord, version, repos, max_nodes=250):
    """BFS 传递闭包；首见版本优先（nearest-wins），返回 (nodes, conflicts)"""
    nodes, conflicts = [], []
    seen = {}
    queue = [(coord, version, 0)]
    while queue:
        ga, ver, depth = queue.pop(0)
        if ga in seen:
            if seen[ga][0] != ver:
                c = {"ga": ga, "picked": seen[ga][0], "skipped": ver}
                if c not in conflicts:
                    conflicts.append(c)
            continue
        if len(seen) >= max_nodes:
            eprint(f"  ⚠ 依赖超过 {max_nodes} 个，已截断")
            break
        seen[ga] = (ver, depth)
        nodes.append({"ga": ga, "version": ver, "depth": depth})
        repo = mvn_repo_for(ga, ver, repos)
        if repo is None:
            eprint(f"  ⚠ {ga}:{ver} 不在镜像里，跳过其子依赖")
            continue
        info = mvn_pom_info(ga, ver, repo)
        if info is None:
            continue
        props, mgmt = mvn_effective(ga, ver, repo)
        for d in info["deps"]:
            dga = f"{d['groupId']}:{d['artifactId']}"
            dver = _norm_ver(_subst(d.get("version", ""), props) or mgmt.get(dga, ""))
            if not dver:
                try:
                    _, dver = mvn_resolve(dga, None, repos)
                except SystemExit:
                    continue
            queue.append((dga, dver, depth + 1))
    return nodes, conflicts


def mvn_fetch(coord, version, repos, exts=("aar", "jar")):
    """下载首个可用 artifact，返回 (path, ext, size, repo)"""
    safe = coord.replace(":", "_")
    for repo in repos:
        for ext in exts:
            dest = cache_path("pkg", f"{safe}-{version}.{ext}")
            if os.path.exists(dest) and os.path.getsize(dest) > 0 and not REFRESH:
                return dest, ext, os.path.getsize(dest), repo
            try:
                _, size = http(mvn_artifact_url(repo, coord, version, ext), dest=dest)
                return dest, ext, size, repo
            except RuntimeError:
                continue
    raise SystemExit(f"{coord}:{version} 没有 aar/jar 可下")


def _artifact_size(coord, version, repos):
    for repo in repos:
        for ext in ("aar", "jar"):
            try:
                _, size = http(mvn_artifact_url(repo, coord, version, ext), head=True, retries=0)
                if size:
                    return size
            except RuntimeError:
                continue
    return 0


def _extract_classes(src, ext, out_dir, label):
    os.makedirs(out_dir, exist_ok=True)
    dst = os.path.join(out_dir, label + ".jar")
    if ext == "jar":
        shutil.copy2(src, dst)
        return dst
    with zipfile.ZipFile(src) as z:
        if "classes.jar" not in z.namelist():
            return None
        with z.open("classes.jar") as s, open(dst, "wb") as f:
            shutil.copyfileobj(s, f)
    return dst


ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


def aar_manifest_info(pkg):
    """读 AAR 里的 AndroidManifest.xml（AAR 内是明文 XML）"""
    try:
        with zipfile.ZipFile(pkg) as z:
            if "AndroidManifest.xml" not in z.namelist():
                return None
            root = ET.fromstring(z.read("AndroidManifest.xml"))
    except (OSError, zipfile.BadZipFile, ET.ParseError):
        return None
    info = {"package": root.get("package"), "minSdk": None, "targetSdk": None,
            "permissions": [], "features": [], "providers": [], "components": 0}
    for el in root.iter():
        tag = _tag(el)
        if tag == "uses-sdk":
            info["minSdk"] = el.get(ANDROID_NS + "minSdkVersion")
            info["targetSdk"] = el.get(ANDROID_NS + "targetSdkVersion")
        elif tag == "uses-permission":
            n = el.get(ANDROID_NS + "name")
            if n:
                info["permissions"].append(n)
        elif tag == "uses-feature":
            n = el.get(ANDROID_NS + "name") or el.get(ANDROID_NS + "glEsVersion")
            if n:
                info["features"].append(n)
        elif tag == "provider":
            a = el.get(ANDROID_NS + "authorities")
            if a:
                info["providers"].append(a)
        elif tag in ("activity", "service", "receiver"):
            info["components"] += 1
    return info


def aar_license(pkg, coord, version, repo):
    """先找 AAR 内 META-INF 许可证，再回退 pom <licenses>"""
    lic = {"name": None, "url": None, "file": None, "spdx_guess": None}
    try:
        with zipfile.ZipFile(pkg) as z:
            cand = [n for n in z.namelist()
                    if re.match(r"META-INF/(LICEN[CS]E|NOTICE)", n, re.I)]
            if cand:
                name = sorted(cand, key=len)[0]
                raw = z.read(name).decode("utf-8", "replace")
                lic["file"] = name
                lic["text_head"] = raw[:600]
    except (OSError, zipfile.BadZipFile):
        pass
    try:
        txt = mvn_pom_text(coord, version, repo)
        root = ET.fromstring(txt)
        for el in root.iter():
            if _tag(el) == "license":
                d = {_tag(c): (c.text or "").strip() for c in el}
                if d.get("name"):
                    lic["name"] = d["name"]
                    lic["url"] = d.get("url")
                    break
    except (RuntimeError, ET.ParseError):
        pass
    hay = " ".join(str(lic.get(k) or "") for k in ("name", "file", "text_head")).lower()
    for spdx, words in (("Apache-2.0", ("apache license", "apache-2")),
                        ("MIT", ("mit license", "permission is hereby granted, free of charge")),
                        ("BSD-3-Clause", ("bsd 3-clause", "redistribution and use in source")),
                        ("GPL-3.0", ("gnu general public license", "gpl-3")),
                        ("LGPL-2.1", ("lesser general public license",))):
        if any(w in hay for w in words):
            lic["spdx_guess"] = spdx
            break
    return lic


def r_txt_to_java(text, package):
    """R.txt → R.java（纯资源库接入用）"""
    groups = {}
    for line in text.splitlines():
        m = re.match(r"\s*int(\[\])?\s+(\w+)\s+(\w+)\s+(.+?)\s*$", line)
        if not m:
            continue
        arr, typ, name, val = m.group(1), m.group(2), m.group(3), m.group(4)
        if arr:
            nums = re.findall(r"0x[0-9a-fA-F]+|\b\d+\b", val)
            groups.setdefault(typ, []).append((name, "{" + ", ".join(nums) + "}"))
        else:
            groups.setdefault(typ, []).append((name, val))
    lines = [f"package {package};", "", "public final class R {"]
    for typ in sorted(groups):
        lines.append(f"    public static final class {typ} {{")
        for name, val in sorted(groups[typ]):
            lines.append(f"        public static final int {name} = {val};")
        lines.append("    }")
    lines.append("}")
    return "\n".join(lines) + "\n"


def _aar_extras(args, pkg, ver, repo, coord):
    """--meta / --license / --r-java 的共用处理"""
    res = {}
    if args.meta:
        info = aar_manifest_info(pkg)
        if info is None:
            say("  ⚠ 没有可读的 AndroidManifest.xml")
        else:
            say(f"  Manifest: {info['package']}  minSdk {info['minSdk'] or '?'}"
                f"  targetSdk {info['targetSdk'] or '?'}  组件 {info['components']}")
            for p in info["permissions"][:20]:
                say(f"    permission {p}")
            for f in info["features"][:10]:
                say(f"    feature    {f}")
            for a in info["providers"][:10]:
                say(f"    provider   {a}")
            res["meta"] = info
    if args.license:
        lic = aar_license(pkg, coord, ver, repo)
        say(f"  License: {lic.get('name') or lic.get('spdx_guess') or '未知'}"
            f"{'  (' + lic['spdx_guess'] + ')' if lic.get('spdx_guess') else ''}")
        if lic.get("url"):
            say(f"    {lic['url']}")
        if lic.get("file"):
            say(f"    包内 {lic['file']}")
        res["license"] = lic
    if args.r_java:
        try:
            with zipfile.ZipFile(pkg) as z:
                if "R.txt" not in z.namelist():
                    say("  ⚠ 该 AAR 没有 R.txt，跳过 R.java")
                else:
                    txt = z.read("R.txt").decode("utf-8", "replace")
                    info = aar_manifest_info(pkg) or {}
                    pkg_name = info.get("package") or res.get("meta", {}).get("package") or "app"
                    java = r_txt_to_java(txt, pkg_name)
                    dst = os.path.join(os.path.abspath(args.r_java),
                                       *pkg_name.split("."), "R.java")
                    if DRY_RUN:
                        say(f"  (dry-run) R.java → {dst}")
                    else:
                        os.makedirs(os.path.dirname(dst), exist_ok=True)
                        with open(dst, "w", encoding="utf-8") as f:
                            f.write(java)
                        say(f"  → R.java {dst}")
                        res["r_java"] = dst
        except (OSError, zipfile.BadZipFile):
            say("  ⚠ 读取 R.txt 失败")
    return res


def cmd_aar(args):
    repos = repos_for_coord(args.coord, args.repo)
    repo, ver = mvn_resolve(args.coord, args.version, repos)
    say(f"✓ {args.coord} → {ver}  (仓库 {repo})")
    res = {"cmd": "aar", "coord": args.coord, "version": ver, "repo": repo,
           "artifacts": [], "saved": [], "classes": [], "conflicts": []}

    if args.with_deps:
        nodes, conflicts = mvn_closure(args.coord, ver, repos)
        res["conflicts"] = conflicts
        say(f"  依赖闭包 {len(nodes)} 个（含自身）")
        total = 0
        for n in nodes:
            line = "  " * (n["depth"] + 1) + f"{n['ga']}:{n['version']}"
            if DRY_RUN:
                say(f"{line}  (dry-run 未下载)")
                res["artifacts"].append(dict(n, ext=None, size=0))
                continue
            try:
                path, ext, size, _r = mvn_fetch(n["ga"], n["version"], repos)
            except SystemExit as e:
                eprint(f"{line}  ✗ {e}")
                continue
            total += size
            say(f"{line}  {ext} {human(size)}")
            res["artifacts"].append(dict(n, ext=ext, size=size, path=path))
            if args.save:
                dst = os.path.join(os.path.abspath(args.save), os.path.basename(path))
                os.makedirs(os.path.dirname(dst), exist_ok=True)
                shutil.copy2(path, dst)
                res["saved"].append(dst)
                record("aar", n["ga"], path, dst, size)
            if args.classes:
                label = n["ga"].split(":")[1] + "-" + n["version"]
                got = _extract_classes(path, ext, os.path.abspath(args.classes), label)
                if got:
                    res["classes"].append(got)
        say(f"  {'合计':<40}{human(total):>10}")
        if args.save:
            say(f"  → 原始产物 {len(res['saved'])} 个已到 {os.path.abspath(args.save)}")
        if args.classes:
            say(f"  → classes.jar {len(res['classes'])} 个已到 {os.path.abspath(args.classes)}")
        _print_conflicts(conflicts)
        if args.meta or args.license or args.r_java:
            root = next((a for a in res["artifacts"] if a.get("path")), None)
            if root:
                res.update(_aar_extras(args, root["path"], ver, repo, args.coord))
        return res

    if DRY_RUN:
        say("  (dry-run 未下载)")
        res["artifacts"].append({"ga": args.coord, "version": ver, "depth": 0, "size": 0})
        return res

    pkg, ext, size, _repo = mvn_fetch(args.coord, ver, repos)
    say(f"✓ 下载 {ext}: {human(size)}")
    res["artifacts"].append({"ga": args.coord, "version": ver, "depth": 0,
                             "ext": ext, "size": size, "path": pkg})

    if args.meta or args.license or args.r_java:
        res.update(_aar_extras(args, pkg, ver, repo, args.coord))

    deps = mvn_pom_info(args.coord, ver, repo)
    if deps and deps["deps"]:
        say(f"  直接依赖 {len(deps['deps'])} 个（--with-deps 取全闭包）")

    if ext == "aar":
        with zipfile.ZipFile(pkg) as z:
            names = z.namelist()
            nres = [n for n in names if n.startswith("res/")]
            say(f"  AAR 内容: res {len(nres)} 个文件 | AndroidManifest "
                f"{'有' if 'AndroidManifest.xml' in names else '无'} "
                f"| classes.jar {'有' if 'classes.jar' in names else '无'}")
            if args.save:
                out = os.path.abspath(args.save)
                os.makedirs(out, exist_ok=True)
                pick = nres + (["classes.jar"] if "classes.jar" in names else []) + \
                    (["R.txt"] if "R.txt" in names else [])
                total = 0
                for n in pick:
                    info = z.getinfo(n)
                    if not fit_member(info.file_size, total):
                        raise SystemExit(f"AAR 解包超过安全上限（{n}）")
                    total += info.file_size
                for n in pick:
                    z.extract(n, out)
                say(f"  → {out}（aapt2 compile --dir res 即可用）")
                res["saved"].append(out)
                record("aar", args.coord, pkg, out, size)
    elif args.save:
        out = os.path.abspath(args.save)
        os.makedirs(out, exist_ok=True)
        dst = os.path.join(out, os.path.basename(pkg))
        shutil.copy2(pkg, dst)
        say(f"  → {dst}")
        res["saved"].append(dst)
        record("aar", args.coord, pkg, dst, size)

    if args.classes:
        label = args.coord.split(":")[1] + "-" + ver
        got = _extract_classes(pkg, ext, os.path.abspath(args.classes), label)
        if got:
            res["classes"].append(got)
            say(f"  → {got}")
        else:
            eprint("  ⚠ 该 AAR 没有 classes.jar")
    say(f"  缓存: {pkg}")
    return res


def cmd_deps(args):
    repos = repos_for_coord(args.coord, args.repo)
    repo, ver = mvn_resolve(args.coord, args.version, repos)
    say(f"{args.coord}:{ver}  (仓库 {repo})")
    res = {"cmd": "deps", "coord": args.coord, "version": ver, "repo": repo,
           "deps": [], "conflicts": [], "total": 0}

    if args.deep:
        nodes, conflicts = mvn_closure(args.coord, ver, repos)
        res["conflicts"] = conflicts
        rows = nodes
    else:
        info = mvn_pom_info(args.coord, ver, repo)
        if info is None:
            say("  读不到 pom")
            return res
        props, mgmt = mvn_effective(args.coord, ver, repo)
        rows = []
        for d in info["deps"]:
            ga = f"{d['groupId']}:{d['artifactId']}"
            dv = _norm_ver(_subst(d.get("version", ""), props) or mgmt.get(ga, ""))
            rows.append({"ga": ga, "version": dv, "depth": 1})
        if not rows:
            say("  无 compile 依赖")
            return res

    sizes = {}
    if args.size:
        from concurrent.futures import ThreadPoolExecutor
        def one(n):
            v = n["version"]
            if not v:
                try:
                    _, v = mvn_resolve(n["ga"], None, repos)
                except SystemExit:
                    return n["ga"], 0
            return n["ga"], _artifact_size(n["ga"], v, repos)
        with ThreadPoolExecutor(max_workers=8) as ex:
            sizes = dict(ex.map(one, rows))

    total = 0
    say(f"  {'坐标':<54}{'版本':<18}{'体积':>10}")
    for n in rows:
        size = sizes.get(n["ga"], 0)
        total += size
        ind = "  " * max(0, n["depth"] - 1) if args.deep else ""
        ver_txt = n["version"] or "?"
        left = (ind + n["ga"])[:53].ljust(54)
        say(f"  {left}{ver_txt:<18}{(human(size) if size else '-'):>10}")
        res["deps"].append({"ga": n["ga"], "version": ver_txt, "depth": n["depth"],
                            "size": size})
    if args.size:
        say(f"  {'合计':<54}{'':<18}{human(total):>10}")
    res["total"] = total
    _print_conflicts(res["conflicts"])
    return res


# ---------------------------------------------------------------- npm

def npm_meta(pkg, version=None):
    ck = cache_path("meta", "npm_" + pkg.replace("/", "_").replace("@", "at") + ".json")
    if cache_fresh(ck, 86400 * 3):
        j = read_json(ck)
    else:
        j = json.loads(http_text(NPM + urllib.parse.quote(pkg, safe="@")))
        write_json(ck, j)
    ver = version or j.get("dist-tags", {}).get("latest")
    if not ver or ver not in j.get("versions", {}):
        raise SystemExit(f"版本不存在: {pkg}@{version}"
                         f"（可用 latest={j.get('dist-tags', {}).get('latest')}）")
    return j, ver


def npm_tarball(pkg, version=None):
    j, ver = npm_meta(pkg, version)
    url = j["versions"][ver]["dist"]["tarball"]
    dest = cache_path("pkg", f"npm_{pkg.replace('/', '_').replace('@', 'at')}-{ver}.tgz")
    if not (os.path.exists(dest) and os.path.getsize(dest) > 0) or REFRESH:
        _, size = http(url, dest=dest)
        say(f"✓ {pkg}@{ver} 下载 {human(size)}")
    return dest, ver


def npm_members(tgz):
    """[(name, size)]"""
    with tarfile.open(tgz, "r:gz") as t:
        return [(m.name, m.size) for m in t.getmembers() if m.isfile()]


def cmd_npm(args):
    tgz, ver = npm_tarball(args.pkg, args.version)
    members = npm_members(tgz)
    sizes = dict(members)
    names = [n for n, _s in members]
    say(f"✓ {args.pkg}@{ver}，共 {len(names)} 个文件")
    res = {"cmd": "npm", "pkg": args.pkg, "version": ver, "files": len(names),
           "listed": [], "extracted": []}

    if args.list:
        pat = args.list if any(c in args.list for c in "*?[") else f"*{args.list}*"
        hits = [n for n in names if fnmatch.fnmatch(n, pat)]
        say(f"  匹配 {len(hits)}：")
        for n in hits[: args.show]:
            say(f"    {n:<72}{human(sizes.get(n, 0))}")
        if len(hits) > args.show:
            say(f"    … 还有 {len(hits) - args.show} 条（--show 调大）")
        res["listed"] = hits

    if getattr(args, "license", False):
        pj = {}
        try:
            with tarfile.open(tgz, "r:gz") as t:
                f = t.extractfile("package/package.json")
                if f:
                    pj = json.loads(f.read().decode("utf-8", "replace"))
        except (KeyError, json.JSONDecodeError, OSError):
            pass
        lic = pj.get("license") or pj.get("licenses") or "未知"
        if isinstance(lic, dict):
            lic = lic.get("type") or str(lic)
        if isinstance(lic, list):
            lic = ", ".join(str(x.get("type", x)) if isinstance(x, dict) else str(x)
                            for x in lic)
        say(f"  License: {lic}")
        if pj.get("repository"):
            say(f"  repo:    {pj['repository'] if isinstance(pj['repository'], str) else pj['repository'].get('url', '')}")
        res["license"] = lic

    if args.get:
        out = os.path.abspath(args.out or DIR_FILE)
        os.makedirs(out, exist_ok=True)
        n = 0
        total = 0
        with tarfile.open(tgz, "r:gz") as t:
            for m in t.getmembers():
                if not m.isfile():
                    continue
                rel = m.name[len("package/"):] if m.name.startswith("package/") else m.name
                if fnmatch.fnmatch(m.name, args.get) or fnmatch.fnmatch(rel, args.get):
                    if not fit_member(m.size, total):
                        raise SystemExit(f"npm 解包超过安全上限（{rel}）")
                    total += m.size
                    dst = safe_join(out, rel)
                    if DRY_RUN:
                        say(f"  (dry-run) → {dst}")
                        n += 1
                        continue
                    os.makedirs(os.path.dirname(dst), exist_ok=True)
                    with t.extractfile(m) as src, open(dst, "wb") as f:
                        shutil.copyfileobj(src, f)
                    say(f"  → {dst}")
                    res["extracted"].append(dst)
                    record("npm", f"{args.pkg}:{rel}", args.pkg, dst, m.size)
                    n += 1
        if not n:
            raise SystemExit(f"没有匹配 {args.get} 的文件")
        say(f"✓ {'计划' if DRY_RUN else '取出'} {n} 个文件到 {out}")
    return res


# ---------------------------------------------------------------- 字体

def ensure_fonttools():
    try:
        import fontTools  # noqa: F401
        return True
    except ImportError:
        pass
    say("  安装 fonttools（阿里云 PyPI）…")
    try:
        subprocess.run([sys.executable, "-m", "pip", "install", "-q",
                        "-i", PYPI, "fonttools", "brotli"], check=True)
        return True
    except subprocess.CalledProcessError as e:
        eprint(f"  fonttools 安装失败: {e}")
        return False


WEIGHT_NAMES = {"100": "Thin", "200": "ExtraLight", "300": "Light", "400": "Regular",
                "500": "Medium", "600": "SemiBold", "700": "Bold", "800": "ExtraBold",
                "900": "Black"}
GFONTS_RAW = "https://raw.githubusercontent.com/google/fonts/main/ofl/"

# ── GitHub raw 可达性补丁（2026-11-13 实测，2026-11-14 移植到 v1.2）─────────────
# 本机直连 raw.githubusercontent.com 会被重置（WinError 10054），单靠缓存兜不住
# 「第一次就要下载」的场景（新字体 / 新图标）。改走镜像链：
#   gh-proxy.com   876 KB 用 5.7s / 151 KB/s   <- 快，放第一位
#   ghproxy.net    876 KB 用 48.5s / 17.7 KB/s <- 备用
#   ghfast.top / kkgithub 超时；fastly.jsdelivr.net 的 gh 通道对 google/fonts 返回 404
GH_RAW = "https://raw.githubusercontent.com/"
GH_MIRRORS = ("https://gh-proxy.com/", "https://ghproxy.net/")


def gh_candidates(path):
    """同一份 GitHub raw 文件的候选地址：直连优先，失败再逐个走镜像。"""
    direct = GH_RAW + path
    return [direct] + [m + direct for m in GH_MIRRORS]


def gh_fetch(path, dst):
    """按候选链下载到 dst；返回字节数，全失败返回 0。

    不做 HEAD 预探：反正要下整份，HEAD 等于把耗时翻倍。
    """
    for url in gh_candidates(path):
        try:
            _, n = http(url, dest=dst, retries=0)
            if n > 0:
                return n
        except RuntimeError:
            continue
    return 0
BROWSER_UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
              "(KHTML, like Gecko) Chrome/126.0 Safari/537.36")


def font_name_variants(family):
    """把 inter / noto-sans-sc / 'Noto Sans SC' 归一成 google/fonts 仓库的几种写法"""
    base = family.replace("-", " ").replace("_", " ").strip()
    toks = [t for t in base.split() if t]
    out = []

    def add(s):
        if s and s not in out:
            out.append(s)

    add("".join(toks))
    add("".join(t[:1].upper() + t[1:] for t in toks))
    add("".join(t.upper() if len(t) <= 2 else t[:1].upper() + t[1:] for t in toks))
    add("".join(t.title() for t in toks))
    add("".join(t.lower() for t in toks))
    return out


def css_name_candidates(family):
    toks = [t for t in family.replace("-", " ").replace("_", " ").split() if t]
    cands = []
    for t in ("".join(toks),
              " ".join(t[:1].upper() + t[1:] for t in toks),
              " ".join(t.upper() if len(t) <= 2 else t[:1].upper() + t[1:] for t in toks),
              " ".join(t.title() for t in toks)):
        if t and t not in cands:
            cands.append(t)
    return cands


def _css_ttf_url(family, weight, extra):
    """返回 (css 文本, 使用的家族名)；extra 形如 '&text=...'"""
    last = None
    for name in css_name_candidates(family):
        url = ("https://fonts.googleapis.com/css2?family=" +
               urllib.parse.quote(name.replace(" ", "+"), safe="+") +
               f":wght@{weight}" + extra)
        try:
            return http(url, ua=BROWSER_UA, retries=0)[0].decode("utf-8", "replace"), name
        except RuntimeError as e:
            last = e
            continue
    return None, last


def _font_from_css_like(css, family, weight, out):
    if not css:
        return None
    blocks = re.findall(r"/\*\s*([\w-]+)\s*\*/\s*@font-face\s*\{[^}]*?url\((https://[^)]+)\)", css)
    if blocks:
        table = dict(blocks)
        src = table.get("latin") or table.get("latin-ext") or blocks[-1][1]
    else:
        # &text= 返回的 CSS 没有 unicode-range 分块注释，直接取第一个字体地址
        urls = re.findall(r"url\((https://[^)]+)\)", css)
        if not urls:
            return None
        src = urls[0]
    os.makedirs(out, exist_ok=True)
    name = family.strip().replace(" ", "") + "-" + str(weight)
    ext = ".ttf" if src.endswith(".ttf") else ".woff2"
    dst = os.path.join(out, name + ext)
    _, size = http(src, dest=dst, ua=BROWSER_UA)
    say(f"✓ Google Fonts CSS: {family} {weight} → {os.path.basename(dst)}  {human(size)}")
    if ext == ".woff2":
        if not ensure_fonttools():
            raise SystemExit("需要 fonttools 才能把 woff2 转成 ttf")
        from fontTools.ttLib import TTFont
        f = TTFont(dst)
        f.flavor = None
        dst = dst[:-5] + "ttf"
        f.save(dst)
        os.remove(dst[:-4] + ".woff2")
        say(f"  → {dst}")
    return dst


def font_from_css(family, weight, out):
    """走 Google Fonts CSS API：任意家族名都能解析，带浏览器 UA 时直接给 TTF"""
    css, used = _css_ttf_url(family, weight, "")
    if not css:
        return None
    n_blocks = len(re.findall(r"@font-face", css))
    if n_blocks > 1:
        say(f"  该家族有 {n_blocks} 个字符子集；不带 --subset 时只取 latin"
            f"（中文请加 --subset）")
    return _font_from_css_like(css, used, weight, out)


def font_from_css_text(family, weight, chars, out):
    """CSS2 的 &text= 直接返回只含这些字的字体，中文场景省下数 MB 下载"""
    css, used = _css_ttf_url(family, weight, "&text=" + urllib.parse.quote(chars))
    if not css:
        return None
    dst = _font_from_css_like(css, used, weight, out)
    if dst:
        say(f"  CSS text= 直取 {len(chars)} 字，跳过全量下载")
    return dst


def font_from_github(family, weight, out):
    """直接猜 google/fonts 仓库里的文件名（GitHub API 被限流，只能试）；每试一个都走镜像链。"""
    slug = family.lower().replace(" ", "").replace("-", "").replace("_", "")
    p = urllib.parse.quote
    paths = []
    for name in font_name_variants(family):
        paths += [
            f"google/fonts/main/ofl/{slug}/{p(name)}%5Bopsz%2Cwght%5D.ttf",
            f"google/fonts/main/ofl/{slug}/{p(name)}%5Bwght%5D.ttf",
            f"google/fonts/main/ofl/{slug}/{p(name)}%5Bwdth%2Cwght%5D.ttf",
            f"google/fonts/main/ofl/{slug}/{p(name)}-{WEIGHT_NAMES.get(str(weight), 'Regular')}.ttf",
            f"google/fonts/main/ofl/{slug}/{p(name)}-Regular.ttf",
        ]
    for path in paths:
        fname = re.sub(r"[^\w.\-]+", "_", urllib.parse.unquote(path.rsplit("/", 1)[-1]))
        os.makedirs(out, exist_ok=True)
        dst = os.path.join(out, fname)
        size = gh_fetch(path, dst)
        if size > 0:
            say(f"✓ google/fonts: {fname}  {human(size)}")
            return dst
        if os.path.exists(dst):
            os.remove(dst)          # 失败留下的空文件，清掉免得下次误判
    return None


def font_from_npm(family, weight, style, out):
    pkg = "@fontsource/" + family.lower().replace(" ", "-")
    tgz, ver = npm_tarball(pkg)
    names = [n for n, _s in npm_members(tgz)]
    cands = [n for n in names if n.lower().endswith((".ttf", ".otf"))]
    if not cands:
        cands = [n for n in names if n.lower().endswith(".woff2")]
    if not cands:
        raise SystemExit(f"{pkg} 里没有任何字体文件")

    def score(n):
        base = os.path.basename(n).lower()
        s = 0
        if str(weight) in base:
            s -= 100
        if style in base:
            s -= 10
        for i, sub in enumerate(("latin", "latin-ext", "cyrillic", "greek",
                                 "vietnamese", "devanagari")):
            if f"-{sub}-" in base:
                s += i * 8
        if base.endswith(".ttf"):
            s -= 5
        return s

    pick = sorted(cands, key=score)[0]
    say(f"✓ {pkg}@{ver} → {os.path.basename(pick)}")
    os.makedirs(out, exist_ok=True)
    dst = os.path.join(out, os.path.basename(pick).replace(".woff2", ".ttf"))
    with tarfile.open(tgz, "r:gz") as t:
        with t.extractfile(pick) as src, open(dst, "wb") as f:
            shutil.copyfileobj(src, f)
    if pick.endswith(".woff2"):
        if not ensure_fonttools():
            raise SystemExit("需要 fonttools 才能把 woff2 转成 ttf")
        from fontTools.ttLib import TTFont
        f = TTFont(dst)
        f.flavor = None
        f.save(dst)
    say(f"  → {dst}")
    return dst


def font_missing_chars(path, chars):
    from fontTools.ttLib import TTFont
    cmap = TTFont(path).getBestCmap() or {}
    return [c for c in chars if ord(c) not in cmap]


def charset_chars(name):
    """内置字符集：ascii / gb2312 / common3500（GB2312 一级汉字，3755 字）"""
    if not name:
        return ""
    if name == "ascii":
        return "".join(chr(c) for c in range(0x20, 0x7F))
    hi_range = {"gb2312": (0xA1, 0xF8), "common3500": (0xB0, 0xD8)}.get(name)
    if not hi_range:
        raise SystemExit(f"未知字符集 {name}")
    out = []
    for hi in range(hi_range[0], hi_range[1]):
        for lo in range(0xA1, 0xFF):
            try:
                out.append(bytes([hi, lo]).decode("gb2312"))
            except UnicodeDecodeError:
                continue
    return "".join(out)


def font_pin(dst, pin):
    """可变字体轴实例化：--pin wght=700,opsz=14"""
    if not pin:
        return False
    if not ensure_fonttools():
        return False
    from fontTools.ttLib import TTFont
    from fontTools.varLib import instancer
    axes = {}
    for part in pin.split(","):
        k, _, v = part.partition("=")
        if k.strip() and v.strip():
            axes[k.strip()] = float(v)
    if not axes:
        raise SystemExit(f"--pin 需要 轴=值，收到 {pin}")
    try:
        f = TTFont(dst)
        instancer.instantiateVariableFont(f, axes, inplace=True)
        f.save(dst)
        say(f"  ✓ 可变字体实例化 {axes}")
        return True
    except Exception as e:  # noqa: BLE001
        eprint(f"  ⚠ 不是可变字体或轴名不对，跳过 --pin: {str(e)[:80]}")
        return False


def cmd_font(args):
    if not args.url and not args.family:
        raise SystemExit("需要字体名（如 inter），或用 --url 直接给地址")
    out = os.path.abspath(args.out or DIR_FILE)
    chars = args.subset or ""
    extra = charset_chars(args.charset)
    if extra:
        chars = "".join(dict.fromkeys(chars + extra))
        say(f"  字符集 {args.charset} → {len(chars)} 字")
    res = {"cmd": "font", "family": args.family, "weight": args.weight,
           "subset": args.subset, "charset": args.charset, "chars": len(chars) or None,
           "path": None}
    pre_subset = False

    if args.url:
        dst = os.path.join(out, os.path.basename(urllib.parse.urlparse(args.url).path))
        os.makedirs(out, exist_ok=True)
        http(args.url, dest=dst)
        say(f"  → {dst}")
    else:
        dst = None
        if chars and len(chars) <= 120 and args.src in ("auto", "css"):
            try:
                dst = font_from_css_text(args.family, args.weight, chars, out)
                pre_subset = dst is not None
            except Exception as e:  # noqa: BLE001
                eprint(f"  CSS text= 未命中: {str(e)[:80]}")
        if dst is None and args.src in ("auto", "css"):
            try:
                dst = font_from_css(args.family, args.weight, out)
            except Exception as e:  # noqa: BLE001
                eprint(f"  Google Fonts CSS 未命中: {str(e)[:80]}")
        if dst is None:
            if args.src == "css":
                raise SystemExit("Google Fonts CSS 里没有这个家族")
            if args.src in ("auto", "github"):
                say("  → 回退 google/fonts 仓库")
                dst = font_from_github(args.family, args.weight, out)
            if dst is None:
                if args.src == "github":
                    raise SystemExit("google/fonts 里没猜中文件名，改用 --src css 或 --url")
                say("  → 回退 npm @fontsource")
                dst = font_from_npm(args.family, args.weight, args.style, out)

    if chars and not pre_subset:
        if not ensure_fonttools():
            raise SystemExit("需要 fonttools 才能子集化")
        miss = font_missing_chars(dst, chars)
        if miss and not args.url:
            say(f"  当前文件缺 {len(miss)} 个字符（{''.join(miss[:8])}…），改取全量字体")
            full = font_from_github(args.family, args.weight, out)
            if full:
                dst = full
                miss = font_missing_chars(dst, chars)
        if miss:
            say(f"  ⚠ 全量字体里仍缺 {len(miss)} 个字符：{''.join(miss[:20])}")
            res["missing"] = miss
        from fontTools import subset as ftsub
        before = os.path.getsize(dst)
        tmp = dst + ".sub.ttf"
        ftsub.main([dst, f"--text={chars}", f"--output-file={tmp}", "--layout-features=*",
                    "--no-hinting", "--desubroutinize"])
        shutil.move(tmp, dst)
        say(f"  子集化 {len(chars)} 个字符：{human(before)} → {human(os.path.getsize(dst))}")

    if getattr(args, "pin", None):
        font_pin(dst, args.pin)

    dst = os.path.abspath(dst)
    try:
        size = os.path.getsize(dst)
    except OSError:
        size = 0
    res["path"] = dst
    res["size"] = size
    record("font", args.family or dst, "", dst, size)
    say(f"✓ {dst}  ({human(size)})")
    return res


# ---------------------------------------------------------------- 几何 / SVG

SVG_NS = "{http://www.w3.org/2000/svg}"
XLINK = "{http://www.w3.org/1999/xlink}href"
IDENT = (1.0, 0.0, 0.0, 1.0, 0.0, 0.0)


def mat_mul(m1, m2):
    """m1·m2：先应用 m2，再应用 m1"""
    a1, b1, c1, d1, e1, f1 = m1
    a2, b2, c2, d2, e2, f2 = m2
    return (a1 * a2 + c1 * b2, b1 * a2 + d1 * b2,
            a1 * c2 + c1 * d2, b1 * c2 + d1 * d2,
            a1 * e2 + c1 * f2 + e1, b1 * e2 + d1 * f2 + f1)


def mat_apply(m, x, y):
    a, b, c, d, e, f = m
    return (a * x + c * y + e, b * x + d * y + f)


def mat_is_identity(m):
    return all(abs(m[i] - IDENT[i]) < 1e-9 for i in range(6))


_TRANSFORM_RE = re.compile(r"([a-zA-Z]+)\s*\(([^)]*)\)")
_NUM_SCAN = re.compile(r"[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")


def parse_transform(s):
    m = IDENT
    if not s:
        return m
    for name, raw in _TRANSFORM_RE.findall(s):
        vals = [float(v) for v in _NUM_SCAN.findall(raw)]
        name = name.lower()
        if name == "translate":
            tx = vals[0] if vals else 0.0
            ty = vals[1] if len(vals) > 1 else 0.0
            t = (1, 0, 0, 1, tx, ty)
        elif name == "scale":
            sx = vals[0] if vals else 1.0
            sy = vals[1] if len(vals) > 1 else sx
            t = (sx, 0, 0, sy, 0, 0)
        elif name == "rotate":
            ang = vals[0] if vals else 0.0
            cx = vals[1] if len(vals) > 1 else 0.0
            cy = vals[2] if len(vals) > 2 else 0.0
            rad = math.radians(ang)
            co, si = math.cos(rad), math.sin(rad)
            rot = (co, si, -si, co, 0, 0)
            t = mat_mul(mat_mul((1, 0, 0, 1, cx, cy), rot), (1, 0, 0, 1, -cx, -cy))
        elif name == "skewx":
            t = (1, 0, math.tan(math.radians(vals[0] if vals else 0)), 1, 0, 0)
        elif name == "skewy":
            t = (1, math.tan(math.radians(vals[0] if vals else 0)), 0, 1, 0, 0)
        elif name == "matrix" and len(vals) >= 6:
            t = tuple(vals[:6])
        else:
            continue
        m = mat_mul(m, t)
    return m


def num(v, default=0.0):
    if v is None:
        return default
    m = _NUM_SCAN.match(str(v).strip())
    return float(m.group(0)) if m else default


def hexcolor(v, default="#000000"):
    if v is None:
        return default
    v = str(v).strip()
    if v.startswith("url("):
        return None
    m = re.fullmatch(r"#([0-9a-fA-F]{3,8})", v)
    if not m:
        named = {"black": "#000000", "white": "#ffffff", "none": None,
                 "currentColor": "#000000", "transparent": "#00000000"}
        return named.get(v, default)
    h = m.group(1)
    if len(h) == 3:
        h = "".join(c * 2 for c in h)
    if len(h) == 6:
        h = "ff" + h
    elif len(h) == 4:
        h = h[3] * 2 + "".join(c * 2 for c in h[:3])
    return ("#" + h.upper())[:9]


def _style_map(el):
    st = {}
    s = el.get("style")
    if s:
        for part in s.split(";"):
            if ":" in part:
                k, v = part.split(":", 1)
                st[k.strip()] = v.strip()
    for k in ("fill", "stroke", "stroke-width", "fill-rule", "stroke-linecap",
              "stroke-linejoin", "opacity", "fill-opacity", "stroke-opacity",
              "stop-color", "stop-opacity", "transform"):
        if el.get(k) is not None:
            st[k] = el.get(k)
    return st


def _alpha(color, a):
    if not color or a is None:
        return color
    try:
        a = max(0.0, min(1.0, float(a)))
    except (TypeError, ValueError):
        return color
    if color in ("#00000000",):
        return color
    alpha = round(int(color[1:3], 16) * a)
    return "#%02X%s" % (alpha, color[3:])


def ellipse_path(cx, cy, rx, ry):
    return (f"M{cx - rx:.3f},{cy:.3f} "
            f"a{rx:.3f},{ry:.3f} 0 1,0 {2 * rx:.3f},0 "
            f"a{rx:.3f},{ry:.3f} 0 1,0 {-2 * rx:.3f},0 Z")


def rect_path(x, y, w, h, rx=0.0):
    if rx <= 0:
        return f"M{x:.3f},{y:.3f} h{w:.3f} v{h:.3f} h{-w:.3f} Z"
    return (f"M{x + rx:.3f},{y:.3f} h{w - 2 * rx:.3f} "
            f"a{rx:.3f},{rx:.3f} 0 0,1 {rx:.3f},{rx:.3f} v{h - 2 * rx:.3f} "
            f"a{rx:.3f},{rx:.3f} 0 0,1 {-rx:.3f},{rx:.3f} h{-(w - 2 * rx):.3f} "
            f"a{rx:.3f},{rx:.3f} 0 0,1 {-rx:.3f},{-rx:.3f} v{-(h - 2 * rx):.3f} "
            f"a{rx:.3f},{rx:.3f} 0 0,1 {rx:.3f},{-rx:.3f} Z")


def poly_path(points, close=False):
    pts = _NUM_SCAN.findall(points or "")
    if len(pts) < 4:
        return None
    coords = [(float(pts[i]), float(pts[i + 1])) for i in range(0, len(pts) - 1, 2)]
    d = f"M{coords[0][0]:.3f},{coords[0][1]:.3f} " + \
        " ".join(f"L{x:.3f},{y:.3f}" for x, y in coords[1:])
    return d + (" Z" if close else "")


def _fmt_num(v):
    s = f"{v:.3f}".rstrip("0").rstrip(".")
    return "0" if s in ("", "-0") else s


def parse_path_ops(d):
    """把 path d 规范成绝对坐标 M/L/C/Q/A/Z（H/V/S/T 已展开）"""
    ops = []
    i, n = 0, len(d)
    cur = (0.0, 0.0)
    start = (0.0, 0.0)
    prev_ctrl = None
    prev_cmd = ""

    def skip():
        nonlocal i
        while i < n and d[i] in " \t\r\n,":
            i += 1

    def num_at():
        nonlocal i
        skip()
        m = _NUM_SCAN.match(d, i)
        if not m:
            raise ValueError(f"path 数字解析失败 @{i}: {d[i:i + 12]}")
        i = m.end()
        return float(m.group(0))

    def flag():
        nonlocal i
        skip()
        if i < n and d[i] in "01":
            v = d[i] == "1"
            i += 1
            return v
        return bool(num_at())

    while True:
        skip()
        if i >= n:
            break
        ch = d[i]
        if ch.isalpha():
            cmd = ch
            i += 1
        else:
            if not prev_cmd or prev_cmd.upper() == "Z":
                raise ValueError("path 命令后出现了意外的数字")
            cmd = prev_cmd
            if cmd == "M":
                cmd = "L"
            elif cmd == "m":
                cmd = "l"
        U = cmd.upper()
        rel = cmd.islower()
        if U == "Z":
            ops.append(("Z", []))
            cur = start
            prev_ctrl = None
            prev_cmd = cmd
            continue
        if U == "M":
            x, y = num_at(), num_at()
            if rel:
                x, y = cur[0] + x, cur[1] + y
            cur = start = (x, y)
            ops.append(("M", [x, y]))
            prev_ctrl = None
        elif U == "L":
            x, y = num_at(), num_at()
            if rel:
                x, y = cur[0] + x, cur[1] + y
            ops.append(("L", [x, y]))
            cur = (x, y)
            prev_ctrl = None
        elif U == "H":
            x = num_at()
            if rel:
                x += cur[0]
            ops.append(("L", [x, cur[1]]))
            cur = (x, cur[1])
            prev_ctrl = None
        elif U == "V":
            y = num_at()
            if rel:
                y += cur[1]
            ops.append(("L", [cur[0], y]))
            cur = (cur[0], y)
            prev_ctrl = None
        elif U == "C":
            x1, y1, x2, y2, x, y = [num_at() for _ in range(6)]
            if rel:
                x1 += cur[0]; y1 += cur[1]
                x2 += cur[0]; y2 += cur[1]
                x += cur[0]; y += cur[1]
            ops.append(("C", [x1, y1, x2, y2, x, y]))
            prev_ctrl = (x2, y2)
            cur = (x, y)
        elif U == "S":
            x2, y2, x, y = [num_at() for _ in range(4)]
            if rel:
                x2 += cur[0]; y2 += cur[1]
                x += cur[0]; y += cur[1]
            if prev_cmd.upper() in ("C", "S") and prev_ctrl:
                x1, y1 = 2 * cur[0] - prev_ctrl[0], 2 * cur[1] - prev_ctrl[1]
            else:
                x1, y1 = cur
            ops.append(("C", [x1, y1, x2, y2, x, y]))
            prev_ctrl = (x2, y2)
            cur = (x, y)
        elif U == "Q":
            x1, y1, x, y = [num_at() for _ in range(4)]
            if rel:
                x1 += cur[0]; y1 += cur[1]
                x += cur[0]; y += cur[1]
            ops.append(("Q", [x1, y1, x, y]))
            prev_ctrl = (x1, y1)
            cur = (x, y)
        elif U == "T":
            x, y = num_at(), num_at()
            if rel:
                x += cur[0]; y += cur[1]
            if prev_cmd.upper() in ("Q", "T") and prev_ctrl:
                x1, y1 = 2 * cur[0] - prev_ctrl[0], 2 * cur[1] - prev_ctrl[1]
            else:
                x1, y1 = cur
            ops.append(("Q", [x1, y1, x, y]))
            prev_ctrl = (x1, y1)
            cur = (x, y)
        elif U == "A":
            rx, ry = num_at(), num_at()
            rot = num_at()
            fa, fs = flag(), flag()
            x, y = num_at(), num_at()
            if rel:
                x += cur[0]; y += cur[1]
            ops.append(("A", [abs(rx), abs(ry), rot, fa, fs, x, y]))
            prev_ctrl = None
            cur = (x, y)
        else:
            raise ValueError(f"不支持的 path 命令 {cmd}")
        prev_cmd = cmd
    return ops


def arc_to_cubics(x1, y1, rx, ry, phi_deg, large, sweep, x2, y2):
    """端点式圆弧 → 若干三次贝塞尔（之后可被任意仿射变换精确映射）"""
    if rx == 0 or ry == 0:
        return [("L", [x2, y2])]
    if abs(x1 - x2) < 1e-9 and abs(y1 - y2) < 1e-9:
        return []
    phi = math.radians(phi_deg % 360.0)
    co, si = math.cos(phi), math.sin(phi)
    dx2, dy2 = (x1 - x2) / 2.0, (y1 - y2) / 2.0
    x1p = co * dx2 + si * dy2
    y1p = -si * dx2 + co * dy2
    lam = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
    if lam > 1:
        s = math.sqrt(lam)
        rx *= s
        ry *= s
    num_ = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
    den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
    coef = math.sqrt(max(0.0, num_ / den)) if den else 0.0
    if large == sweep:
        coef = -coef
    cxp = coef * rx * y1p / ry
    cyp = -coef * ry * x1p / rx
    cx = co * cxp - si * cyp + (x1 + x2) / 2.0
    cy = si * cxp + co * cyp + (y1 + y2) / 2.0

    def ang(ux, uy, vx, vy):
        n1, n2 = math.hypot(ux, uy), math.hypot(vx, vy)
        if n1 == 0 or n2 == 0:
            return 0.0
        a = math.acos(max(-1.0, min(1.0, (ux * vx + uy * vy) / (n1 * n2))))
        return -a if ux * vy - uy * vx < 0 else a

    ux, uy = (x1p - cxp) / rx, (y1p - cyp) / ry
    vx, vy = (-x1p - cxp) / rx, (-y1p - cyp) / ry
    t1 = ang(1, 0, ux, uy)
    dt = ang(ux, uy, vx, vy)
    if not sweep and dt > 0:
        dt -= 2 * math.pi
    elif sweep and dt < 0:
        dt += 2 * math.pi
    segs = max(1, int(math.ceil(abs(dt) / (math.pi / 2.0))))
    delta = dt / segs
    k = 4.0 / 3.0 * math.tan(delta / 4.0)

    def pt(a):
        ca, sa = math.cos(a), math.sin(a)
        return (cx + rx * ca * co - ry * sa * si, cy + rx * ca * si + ry * sa * co)

    def der(a):
        ca, sa = math.cos(a), math.sin(a)
        return (-rx * sa * co - ry * ca * si, -rx * sa * si + ry * ca * co)

    out = []
    for idx in range(segs):
        a1 = t1 + idx * delta
        a2 = a1 + delta
        p1, p2 = pt(a1), pt(a2)
        d1, d2 = der(a1), der(a2)
        c1 = (p1[0] + k * d1[0], p1[1] + k * d1[1])
        c2 = (p2[0] - k * d2[0], p2[1] - k * d2[1])
        if idx == segs - 1:
            p2 = (x2, y2)
        out.append(("C", [c1[0], c1[1], c2[0], c2[1], p2[0], p2[1]]))
    return out


def transform_path(d, m):
    """对 pathData 施加仿射矩阵（圆弧先转贝塞尔，任何 matrix 都精确）"""
    if mat_is_identity(m):
        return re.sub(r"\s+", " ", d).strip()
    ops = parse_path_ops(d)
    out = []
    ocur = (0.0, 0.0)   # 原始坐标系的当前点（圆弧参数属于这个空间）
    osub = (0.0, 0.0)
    for cmd, a in ops:
        if cmd == "Z":
            out.append("Z")
            ocur = osub
            continue
        if cmd == "A":
            rx, ry, rot, fa, fs, x, y = a
            for _c, vals in arc_to_cubics(ocur[0], ocur[1], rx, ry, rot, fa, fs, x, y):
                pts = [mat_apply(m, vals[i], vals[i + 1]) for i in range(0, len(vals), 2)]
                out.append("C" + " ".join(f"{_fmt_num(p[0])},{_fmt_num(p[1])}" for p in pts))
            ocur = (x, y)
            continue
        pts = [mat_apply(m, a[i], a[i + 1]) for i in range(0, len(a), 2)]
        if cmd == "M":
            osub = (a[0], a[1])
        ocur = (a[-2], a[-1])
        out.append(cmd + " ".join(f"{_fmt_num(p[0])},{_fmt_num(p[1])}" for p in pts))
    return " ".join(out)


def _path_bbox(d):
    try:
        ops = parse_path_ops(d)
    except ValueError:
        return (0.0, 0.0, 0.0, 0.0)
    xs, ys = [], []
    cur = (0.0, 0.0)
    sub = (0.0, 0.0)
    for cmd, a in ops:
        if cmd == "Z":
            cur = sub
            continue
        if cmd == "A":
            rx, ry, rot, fa, fs, x, y = a
            for _c, vals in arc_to_cubics(cur[0], cur[1], rx, ry, rot, fa, fs, x, y):
                for i in range(0, len(vals), 2):
                    xs.append(vals[i])
                    ys.append(vals[i + 1])
            cur = (x, y)
            continue
        if cmd == "M":
            sub = (a[0], a[1])
        for i in range(0, len(a), 2):
            xs.append(a[i])
            ys.append(a[i + 1])
        cur = (a[-2], a[-1])
    if not xs:
        return (0.0, 0.0, 0.0, 0.0)
    return (min(xs), min(ys), max(xs) - min(xs), max(ys) - min(ys))


# ---------------------------------------------------------------- 渐变

def _gattr(el, key, grads, seen=None):
    v = el.get(key)
    if v is not None:
        return v
    st = _style_map(el)
    if key in st:
        return st[key]
    href = el.get(XLINK) or el.get("href")
    if href and href.startswith("#"):
        ref = grads.get(href[1:])
        if ref is not None and (seen is None or id(ref) not in seen):
            return _gattr(ref, key, grads, (seen or set()) | {id(ref)})
    return None


def _grad_stops(el, grads, seen=None):
    stops = []
    for c in el:
        if _tag(c) != "stop":
            continue
        off_s = _gattr(c, "offset", grads) or "0"
        try:
            off = float(str(off_s).rstrip("%")) / 100.0 if str(off_s).endswith("%") \
                else float(off_s)
        except ValueError:
            off = 0.0
        col = hexcolor(_gattr(c, "stop-color", grads), "#000000") or "#FF000000"
        op = _gattr(c, "stop-opacity", grads)
        if op is not None:
            try:
                col = _alpha(col, float(op))
            except ValueError:
                pass
        stops.append((max(0.0, min(1.0, off)), col))
    if not stops:
        href = el.get(XLINK) or el.get("href")
        if href and href.startswith("#"):
            ref = grads.get(href[1:])
            if ref is not None and (seen is None or id(ref) not in seen):
                return _grad_stops(ref, grads, (seen or set()) | {id(ref)})
    stops.sort(key=lambda s: s[0])
    if len(stops) == 1:
        stops.append((1.0, stops[0][1]))
    return stops


def _coord(v, base, origin, frac):
    if v is None:
        return origin + frac * base
    s = str(v).strip()
    try:
        if s.endswith("%"):
            return origin + float(s[:-1]) / 100.0 * base
        return float(s)
    except ValueError:
        return origin + frac * base


def android_gradient(el, grads, bbox, viewport, mat, warnings):
    """SVG 渐变 → Android gradient 描述；失败返回 None"""
    stops = _grad_stops(el, grads)
    if len(stops) < 2:
        warnings.append("渐变停靠点不足 2 个，回退纯色")
        return None
    kind = _tag(el)
    user = (_gattr(el, "gradientUnits", grads) or "objectBoundingBox") == "userSpaceOnUse"
    bx, by, bw, bh = bbox
    vw, vh = viewport
    if _gattr(el, "gradientTransform", grads):
        warnings.append("gradientTransform 未支持，可能位置偏移")
    if kind == "linearGradient":
        x1 = _coord(_gattr(el, "x1", grads), vw if user else bw, 0 if user else bx, 0.0)
        y1 = _coord(_gattr(el, "y1", grads), vh if user else bh, 0 if user else by, 0.0)
        x2 = _coord(_gattr(el, "x2", grads), vw if user else bw, 0 if user else bx, 1.0)
        y2 = _coord(_gattr(el, "y2", grads), vh if user else bh, 0 if user else by, 0.0)
        p1 = mat_apply(mat, x1, y1)
        p2 = mat_apply(mat, x2, y2)
        return {"type": "linear",
                "attrs": [("startX", p1[0]), ("startY", p1[1]),
                          ("endX", p2[0]), ("endY", p2[1])],
                "stops": stops}
    cx = _coord(_gattr(el, "cx", grads), vw if user else bw, 0 if user else bx, 0.5)
    cy = _coord(_gattr(el, "cy", grads), vh if user else bh, 0 if user else by, 0.5)
    diag = math.sqrt((vw if user else bw) ** 2 + (vh if user else bh) ** 2) / math.sqrt(2)
    r = _coord(_gattr(el, "r", grads), diag, 0.0, 0.5)
    pc = mat_apply(mat, cx, cy)
    det = abs(mat[0] * mat[3] - mat[1] * mat[2])
    return {"type": "radial",
            "attrs": [("centerX", pc[0]), ("centerY", pc[1]),
                      ("gradientRadius", r * math.sqrt(det))],
            "stops": stops}


def _first_stop(el, grads):
    st = _grad_stops(el, grads)
    return st[0][1] if st else None


# ---------------------------------------------------------------- SVG → Android vector

def svg_to_vector(svg_text, size_dp=None, tint=None, name=None, warnings=None):
    warnings = warnings if warnings is not None else []
    root = ET.fromstring(svg_text)
    vb = root.get("viewBox")
    if vb:
        v = [num(x) for x in re.split(r"[,\s]+", vb.strip()) if x]
        vx, vy, vw, vh = v[0], v[1], v[2], v[3]
    else:
        vx, vy = 0.0, 0.0
        vw = num(root.get("width"), 24.0)
        vh = num(root.get("height"), 24.0)
    w = size_dp or vw
    h = size_dp or vh

    grads = {}
    for el in root.iter():
        if _tag(el) in ("linearGradient", "radialGradient") and el.get("id"):
            grads[el.get("id")] = el

    paths = []
    skip_tags = {"defs", "lineargradient", "radialgradient", "clippath", "mask",
                 "symbol", "style", "title", "desc", "metadata", "filter",
                 "lineargradient"}

    def walk(el, inherited, mat):
        tag = _tag(el)
        if tag.lower() in skip_tags:
            return
        if tag.lower() in ("use", "text", "image", "foreignobject"):
            warnings.append(f"不支持 <{tag}>，已跳过")
            return
        st = dict(inherited)
        st.update(_style_map(el))
        m = mat_mul(mat, parse_transform(el.get("transform")))
        d = None
        bbox = (0.0, 0.0, 0.0, 0.0)
        if tag == "path":
            d = el.get("d")
            if d:
                bbox = _path_bbox(d)
        elif tag == "circle":
            cx, cy, r = num(el.get("cx")), num(el.get("cy")), num(el.get("r"))
            d = ellipse_path(cx, cy, r, r)
            bbox = (cx - r, cy - r, 2 * r, 2 * r)
        elif tag == "ellipse":
            cx, cy = num(el.get("cx")), num(el.get("cy"))
            rx, ry = num(el.get("rx")), num(el.get("ry"))
            d = ellipse_path(cx, cy, rx, ry)
            bbox = (cx - rx, cy - ry, 2 * rx, 2 * ry)
        elif tag == "rect":
            x, y = num(el.get("x")), num(el.get("y"))
            rw, rh = num(el.get("width")), num(el.get("height"))
            rx = num(el.get("rx") or el.get("ry"))
            d = rect_path(x, y, rw, rh, rx)
            bbox = (x, y, rw, rh)
        elif tag == "line":
            x1, y1, x2, y2 = (num(el.get("x1")), num(el.get("y1")),
                              num(el.get("x2")), num(el.get("y2")))
            d = f"M{x1:.3f},{y1:.3f} L{x2:.3f},{y2:.3f}"
            bbox = (min(x1, x2), min(y1, y2), abs(x2 - x1), abs(y2 - y1))
        elif tag == "polygon":
            d = poly_path(el.get("points"), True)
            bbox = _path_bbox(d) if d else bbox
        elif tag == "polyline":
            d = poly_path(el.get("points"), False)
            bbox = _path_bbox(d) if d else bbox
        if d:
            d2 = transform_path(d, m)
            fill_raw = str(st.get("fill", "#000000")).strip()
            stroke_raw = str(st.get("stroke", "none")).strip()
            grad = None
            mref = re.fullmatch(r"url\(\s*#([^)\s]+)\s*\)", fill_raw)
            if mref and tint is None:
                gel = grads.get(mref.group(1))
                if gel is not None:
                    grad = android_gradient(gel, grads, bbox, (vw, vh), m, warnings)
                    if grad is None:
                        fill_raw = _first_stop(gel, grads) or "#000000"
                else:
                    warnings.append(f"找不到渐变 #{mref.group(1)}，回退纯色")
                    fill_raw = "#000000"
            # 描边渐变 Android 不支持，退回首色
            sref = re.fullmatch(r"url\(\s*#([^)\s]+)\s*\)", stroke_raw)
            if sref:
                sel = grads.get(sref.group(1))
                stroke_raw = (_first_stop(sel, grads) if sel else None) or "none"
                warnings.append("描边渐变不支持，已回退首个色标")

            fill = None if grad else hexcolor(fill_raw)
            fill = _alpha(fill, st.get("fill-opacity"))
            stroke = hexcolor(stroke_raw) if stroke_raw else None
            stroke = _alpha(stroke, st.get("stroke-opacity"))

            attrs = {"android:pathData": d2}
            if not grad:
                if fill is None:
                    attrs["android:fillColor"] = "#00000000"
                else:
                    attrs["android:fillColor"] = tint or fill
            if stroke:
                attrs["android:strokeColor"] = tint or stroke
                attrs["android:strokeWidth"] = f"{num(st.get('stroke-width'), 1.0):.3f}"
                cap = st.get("stroke-linecap")
                if cap in ("round", "square", "butt"):
                    attrs["android:strokeLineCap"] = cap
                join = st.get("stroke-linejoin")
                if join in ("round", "bevel", "miter"):
                    attrs["android:strokeLineJoin"] = join
            if st.get("fill-rule") == "evenodd":
                attrs["android:fillType"] = "evenOdd"
            paths.append({"attrs": attrs, "grad": grad})
        for child in el:
            walk(child, st, m)

    walk(root, {}, parse_transform(root.get("transform")))
    if not paths:
        raise SystemExit("SVG 里没有可转换的图形（可能是渐变/滤镜/文本）")

    has_grad = any(p["grad"] for p in paths)
    lines = ['<?xml version="1.0" encoding="utf-8"?>',
             '<vector xmlns:android="http://schemas.android.com/apk/res/android"']
    if has_grad:
        lines.append('    xmlns:aapt="http://schemas.android.com/aapt"')
    lines += [f'    android:width="{w:g}dp"',
              f'    android:height="{h:g}dp"',
              f'    android:viewportWidth="{vw:g}"',
              f'    android:viewportHeight="{vh:g}">']
    for p in paths:
        grad = p["grad"]
        lines.append("    <path")
        for k, v in p["attrs"].items():
            lines.append(f'        {k}="{v}"')
        if not grad:
            lines.append("        />")
            continue
        lines.append("        >")
        lines.append('        <aapt:attr name="android:fillColor">')
        lines.append(f'            <gradient android:type="{grad["type"]}"')
        for k, v in grad["attrs"]:
            lines.append(f'                android:{k}="{_fmt_num(v)}"')
        lines.append("                >")
        for off, col in grad["stops"]:
            lines.append(f'                <item android:offset="{off:g}" '
                         f'android:color="{col}" />')
        lines.append("            </gradient>")
        lines.append("        </aapt:attr>")
        lines.append("    </path>")
    lines.append("</vector>")
    return "\n".join(lines)


def _write_vector(xml, dst):
    os.makedirs(os.path.dirname(os.path.abspath(dst)), exist_ok=True)
    with open(dst, "w", encoding="utf-8") as f:
        f.write(xml + "\n")
    return dst


def cmd_svg2vec(args):
    inputs = []
    for p in args.inputs:
        if os.path.isdir(p):
            for n in sorted(os.listdir(p)):
                if n.lower().endswith(".svg"):
                    inputs.append(os.path.join(p, n))
        else:
            inputs.append(p)
    if not inputs:
        raise SystemExit("没有 .svg 输入")

    multi = len(inputs) > 1
    out = args.out
    if out and not multi and os.path.splitext(out)[1].lower() == ".xml":
        pass
    elif out and os.path.splitext(out)[1].lower() != ".xml":
        os.makedirs(out, exist_ok=True)

    files = []
    for p in inputs:
        txt = sys.stdin.read() if p == "-" else open(p, encoding="utf-8").read()
        warnings = []
        xml = svg_to_vector(txt, args.size, args.tint, args.name, warnings)
        for w in warnings:
            eprint(f"  ⚠ {p}: {w}")
        base = args.name or os.path.splitext(os.path.basename(p))[0]
        base = "ic_" + re.sub(r"[^\w\-]+", "_", base)
        if out and os.path.splitext(out)[1].lower() == ".xml" and not multi:
            dst = out
        else:
            dst = os.path.join(out or DIR_FILE, base + ".xml")
        if DRY_RUN:
            say(f"  (dry-run) → {os.path.abspath(dst)}")
            files.append(os.path.abspath(dst))
            continue
        _write_vector(xml, dst)
        say(f"→ {os.path.abspath(dst)}")
        files.append(os.path.abspath(dst))
        record("vector", base, p, os.path.abspath(dst), os.path.getsize(dst))
    if args.check:
        _run_check(files)
    return {"cmd": "svg2vec", "files": files}


def _run_check(files):
    ok, errs, exe = aapt2_check(files)
    if exe is None:
        say("  ⚠ 未找到 aapt2（可设 AAPT2 环境变量），跳过校验")
    elif ok:
        say(f"  ✓ aapt2 校验通过（{len(files)} 个）")
    else:
        for e in errs:
            eprint(f"  ✗ {e}")


# ---------------------------------------------------------------- 图标

def cmd_icon(args):
    pack = args.pack
    if pack == "all" and not args.find:
        raise SystemExit("pack=all 只用于 --find 检索")
    if args.find:
        packs = list(ICON_PACKS) if pack == "all" else [pack]
        kw = args.find.lower()
        results = []
        for p in packs:
            pkg, _ = ICON_PACKS[p]
            tgz, _ver = npm_tarball(pkg)
            seen = set()
            for n, _s in npm_members(tgz):
                base = os.path.basename(n)
                if not base.endswith(".svg") or kw not in base.lower():
                    continue
                nm = base[:-4]
                if nm in seen:
                    continue
                seen.add(nm)
                results.append({"pack": p, "name": nm, "file": n})
        say(f"✓ 关键词 “{args.find}” 命中 {len(results)} 个（res icon <pack> <name> --out ...）")
        for r in results[:60]:
            say(f"  {r['pack']:<10}{r['name']}")
        if len(results) > 60:
            say(f"  … 还有 {len(results) - 60} 个")
        return {"cmd": "icon", "find": args.find, "items": results}

    if not args.names:
        raise SystemExit("需要图标名，或用 --find 关键词检索")
    pkg, _ = ICON_PACKS[pack]
    tgz, ver = npm_tarball(pkg)
    names = [n for n, _s in npm_members(tgz)]
    name_set = set(names)
    out = os.path.abspath(args.out or DIR_FILE)
    os.makedirs(out, exist_ok=True)
    ok = 0
    files = []
    with tarfile.open(tgz, "r:gz") as t:
        for want in args.names:
            want = want[:-4] if want.endswith(".svg") else want
            if pack == "md":
                pats = [f"package/{s}/{want}.svg"
                        for s in ("filled", "outlined", "round", "sharp", "twotone")]
            elif pack == "hero":
                pats = [f"package/{s}/{want}.svg"
                        for s in ("24/outline", "24/solid", "20/solid", "16/solid")]
            elif pack == "simple":
                pats = [f"package/icons/{want}.svg"]
            else:
                pats = [ICON_PACKS[pack][1].format(name=want)]
            hit = None
            for p in pats:
                for n in name_set:
                    if fnmatch.fnmatch(n, p):
                        hit = n
                        break
                if hit:
                    break
            if not hit:
                say(f"  ✗ {want}: 包内没有（用 --find 检索）")
                continue
            with t.extractfile(hit) as src:
                svg = src.read().decode("utf-8", "replace")
            warnings = []
            xml = svg_to_vector(svg, args.size, args.tint, want, warnings)
            for w in warnings:
                eprint(f"  ⚠ {want}: {w}")
            dst = os.path.join(out, f"ic_{want.replace('-', '_')}.xml")
            if DRY_RUN:
                say(f"  (dry-run) ✓ {want} ← {hit} → {dst}")
                ok += 1
                continue
            _write_vector(xml, dst)
            say(f"  ✓ {want} ← {hit} → {dst}")
            files.append(dst)
            record("icon", want, pkg, dst, os.path.getsize(dst))
            ok += 1
    say(f"✓ {ok}/{len(args.names)} 个，来自 {pkg}@{ver}")
    if args.check:
        _run_check(files)
    return {"cmd": "icon", "pack": pack, "version": ver, "ok": ok, "files": files}


# ---------------------------------------------------------------- Iconify 聚合

ICONIFY = "https://api.iconify.design/"


def _iconify_json(path, ttl=86400 * 7):
    ck = cache_path("meta", "iconify_" + re.sub(r"[^\w\-]+", "_", path) + ".json")
    if cache_fresh(ck, ttl):
        return read_json(ck)
    j = json.loads(http_text(ICONIFY + path))
    write_json(ck, j)
    return j


def iconify_collections():
    return _iconify_json("collections")


def iconify_search(query, limit=40):
    q = urllib.parse.quote(query)
    j = _iconify_json(f"search?query={q}&limit={limit}", ttl=86400 * 3)
    return j.get("icons", [])[:limit]


def iconify_svg(prefix, name, tint=None):
    url = f"{ICONIFY}{prefix}/{name}.svg"
    if tint:
        url += "?color=" + urllib.parse.quote(tint)
    data, _ = http(url)
    return data.decode("utf-8", "replace")


def _iconify_preview(items, path):
    """items: [{id, svg}]；原始 SVG 以 base64 内嵌，浏览器可直接预览"""
    cards = []
    for it in items:
        b64 = base64.b64encode(it["svg"].encode("utf-8")).decode("ascii")
        cards.append(
            '<figure><div class="box"><img alt="{0}" '
            'src="data:image/svg+xml;base64,{1}"></div>'
            '<figcaption>{0}</figcaption></figure>'.format(htmllib.escape(it["id"]), b64))
    html = """<!doctype html><html lang="zh"><meta charset="utf-8">
<title>res iconify 预览</title>
<style>
:root{color-scheme:dark}
body{margin:0;padding:28px;background:#12141a;color:#e6e8ee;
font:14px/1.5 "Segoe UI",system-ui,sans-serif}
h1{font-size:16px;font-weight:600;margin:0 0 20px;color:#9aa4b8}
.grid{display:grid;gap:14px;grid-template-columns:repeat(auto-fill,minmax(128px,1fr))}
figure{margin:0;background:#1b1f29;border:1px solid #262c3a;border-radius:12px;
padding:14px 10px;text-align:center;transition:.15s}
figure:hover{border-color:#3c78ff;transform:translateY(-2px)}
.box{display:grid;place-items:center;height:64px;margin-bottom:8px}
img{width:44px;height:44px}
figcaption{font-size:11px;color:#8b95a8;word-break:break-all}
</style><h1>res iconify 预览 · __N__ 个</h1><div class="grid">__CARDS__</div>
"""
    html = html.replace("__N__", str(len(items))).replace("__CARDS__", "\n".join(cards))
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(html)
    return path


def cmd_iconify(args):
    out = os.path.abspath(args.out or DIR_FILE)
    q = args.query or getattr(args, "find", None)
    res = {"cmd": "iconify", "query": q, "items": [], "files": [],
           "preview": None}

    if args.collections:
        cols = iconify_collections()
        kw = (q or "").lower()
        rows = []
        for prefix, info in cols.items():
            nm = info.get("name", prefix)
            if kw and kw not in prefix.lower() and kw not in nm.lower():
                continue
            rows.append({"prefix": prefix, "name": nm, "total": info.get("total", 0)})
        rows.sort(key=lambda r: -r["total"])
        say(f"✓ Iconify 集合 {len(rows)} 个（共 {len(cols)}）")
        for r in rows[: args.limit]:
            say(f"  {r['prefix']:<26}{r['total']:>6}  {r['name']}")
        if len(rows) > args.limit:
            say(f"  … 还有 {len(rows) - args.limit} 个（--limit 调大）")
        res["items"] = rows[: args.limit]
        return res

    ids = []
    if args.get:
        vals = [v.strip() for v in args.get.split(",") if v.strip()]
        if q and all(re.fullmatch(r"\d+", v) for v in vals):
            hits = iconify_search(q, max(int(v) for v in vals))
            ids = [hits[int(v) - 1] for v in vals if 0 < int(v) <= len(hits)]
        else:
            for v in vals:
                ids.append(v if ":" in v else f"{args.prefix}:{v}")

    if not ids:
        if not q:
            raise SystemExit("给关键词搜索，或用 --get prefix:name 下载")
        hits = iconify_search(q, args.limit)
        say(f"✓ “{q}” 命中 {len(hits)} 个（--get 序号/名称下载）")
        for i, h in enumerate(hits, 1):
            say(f"  {i:>3}. {h}")
        res["items"] = hits
        return res

    os.makedirs(out, exist_ok=True)
    files, preview = [], []
    for ident in ids:
        if ":" not in ident:
            say(f"  ✗ {ident}: 需要 prefix:name 形式")
            continue
        prefix, name = ident.split(":", 1)
        try:
            svg = iconify_svg(prefix, name, args.tint)
        except RuntimeError as e:
            say(f"  ✗ {ident}: {e}")
            continue
        fname = f"ic_{prefix}_{name}".replace("-", "_").replace(":", "_")[:80]
        warnings = []
        xml = svg_to_vector(svg, args.size, args.tint, name, warnings)
        for w in warnings:
            eprint(f"  ⚠ {ident}: {w}")
        dst = os.path.join(out, fname + ".xml")
        if DRY_RUN:
            say(f"  (dry-run) ✓ {ident} → {dst}")
        else:
            _write_vector(xml, dst)
            say(f"  ✓ {ident} → {dst}")
            files.append(dst)
            record("iconify", ident, ICONIFY, dst, os.path.getsize(dst))
        preview.append({"id": ident, "svg": svg})

    if preview and args.preview:
        pv = os.path.abspath(args.preview)
        if DRY_RUN:
            say(f"  (dry-run) 预览 → {pv}")
        else:
            res["preview"] = _iconify_preview(preview, pv)
            say(f"  → 预览 {pv}")
    say(f"✓ {len(files) if not DRY_RUN else len(ids)}/{len(ids)} 个")
    if args.check and files:
        _run_check(files)
    res["files"] = files
    return res


# ---------------------------------------------------------------- 位图多密度

DENSITIES = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}
IMG_EXTS = {".png", ".jpg", ".jpeg", ".webp", ".bmp", ".gif"}


def ensure_pillow():
    try:
        import PIL  # noqa: F401
        return True
    except ImportError:
        pass
    say("  安装 Pillow（阿里云 PyPI）…")
    try:
        subprocess.run([sys.executable, "-m", "pip", "install", "-q",
                        "-i", PYPI, "Pillow"], check=True)
        return True
    except subprocess.CalledProcessError as e:
        eprint(f"  Pillow 安装失败: {e}")
        return False


def _collect_images(inputs):
    out = []
    for p in inputs:
        if os.path.isdir(p):
            for root, _dirs, files in os.walk(p):
                for f in files:
                    if os.path.splitext(f)[1].lower() in IMG_EXTS:
                        out.append(os.path.join(root, f))
        else:
            out.append(p)
    return out


def cmd_img(args):
    if not ensure_pillow():
        raise SystemExit("需要 Pillow 才能处理位图")
    from PIL import Image, ImageOps

    files = _collect_images(args.inputs)
    files = [f for f in files if os.path.splitext(f)[1].lower() in IMG_EXTS]
    if not files:
        raise SystemExit("没有找到图片（png/jpg/webp/bmp/gif）")
    dens = [d.strip() for d in (args.densities or ",".join(DENSITIES)).split(",") if d.strip()]
    bad = [d for d in dens if d not in DENSITIES]
    if bad:
        raise SystemExit(f"未知密度 {', '.join(bad)}，可选：{', '.join(DENSITIES)}")
    out = os.path.abspath(args.out or DIR_FILE)
    res = {"cmd": "img", "files": [], "size_dp": args.size, "densities": dens,
           "format": args.format}

    for src in files:
        try:
            im = Image.open(src)
            im.load()
        except Exception as e:  # noqa: BLE001
            eprint(f"  ⚠ 跳过 {src}: {e}")
            continue
        if im.mode not in ("RGB", "RGBA"):
            im = im.convert("RGBA")
        name = args.name or os.path.splitext(os.path.basename(src))[0]
        name = re.sub(r"[^\w\-]+", "_", name)
        for d in dens:
            px = max(1, int(round(args.size * DENSITIES[d])))
            if args.fit == "cover":
                tile = ImageOps.fit(im.convert("RGBA"), (px, px), Image.LANCZOS)
            elif args.fit == "stretch":
                tile = im.resize((px, px), Image.LANCZOS)
            else:
                tile = im.copy()
                tile.thumbnail((px, px), Image.LANCZOS)
            dst = os.path.join(out, f"drawable-{d}", f"{name}.{args.format}")
            if DRY_RUN:
                say(f"  (dry-run) {src} → {dst}  ({px}px)")
                continue
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            if args.format == "webp":
                tile.save(dst, "WEBP", quality=args.quality, method=6)
            else:
                tile.save(dst, "PNG", optimize=True)
            res["files"].append(dst)
        if not DRY_RUN:
            say(f"  ✓ {os.path.basename(src)} → {len(dens)} 个密度（基准 {args.size:g}dp）")
    if not DRY_RUN:
        for f in res["files"]:
            record("img", os.path.basename(f), "", f, os.path.getsize(f))
        say(f"✓ {len(res['files'])} 个文件 → {out}")
    return res


# ---------------------------------------------------------------- Lottie 矢量动画

LOTTIE_SEARCH = "https://lottiefiles.com/free-animations/"
LOTTIE_URL_RE = re.compile(
    r"https://assets-v2\.lottiefiles\.com/a/[0-9a-f-]{36}/[A-Za-z0-9]+\.lottie")
# SSR 数据里每条动画形如 "<uuid>","<标题>"（引号被反斜杠转义）
LOTTIE_PAIR_RE = re.compile(
    r'"([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})",\s*"([^"]{1,160})"')


def lottie_search(query):
    """抓 LottieFiles 免费动画列表页（SSR 里带直链），返回 [{title, url}]"""
    slug = re.sub(r"[^a-z0-9]+", "-", query.lower()).strip("-")
    cache = cache_path("meta", f"lottie-{slug or 'all'}.html")
    if cache_fresh(cache, 6 * 3600):
        html = open(cache, encoding="utf-8", errors="replace").read()
    else:
        try:
            html = http(LOTTIE_SEARCH + slug, ua=BROWSER_UA)[0].decode("utf-8", "replace")
            with open(cache, "w", encoding="utf-8") as f:
                f.write(html)
        except RuntimeError as e:
            if os.path.exists(cache):
                html = open(cache, encoding="utf-8", errors="replace").read()
                eprint(f"⚠ LottieFiles 页面不可达（{e}），改用本地缓存结果")
            else:
                raise SystemExit(
                    f"LottieFiles 页面不可达（{e}）。\n"
                    f"  站点目前对脚本返回 403，可改用直链：res lottie --get <动画URL>")
    text = re.sub(r'\\+"', '"', html)
    items, seen = [], set()
    for m in LOTTIE_URL_RE.finditer(text):
        link = m.group(0)
        if link in seen:
            continue
        seen.add(link)
        win = text[max(0, m.start() - 700): m.start()]
        pairs = LOTTIE_PAIR_RE.findall(win)
        items.append({"title": pairs[-1][1] if pairs else "(未命名)", "url": link})
    return items


def cmd_lottie(args):
    out = os.path.abspath(args.out or DIR_FILE)
    q = (args.target or "").strip()
    want = (args.get or "").strip()

    if want.startswith("http"):
        return lottie_fetch(want, os.path.basename(urllib.parse.urlparse(want).path)
                            .rsplit(".", 1)[0], out, getattr(args, "optimize", False))

    items = lottie_search(q) if q else []
    if not q and not want:
        raise SystemExit("给一个关键词，或用 --get <URL> 直接下载")
    if not items:
        raise SystemExit("没搜到（关键词换个写法，或该词条下没有免费动画）")
    if not want:
        say(f"✓ 关键词 “{q}” 找到 {len(items)} 个免费动画（用 --get 序号下载）")
        for i, it in enumerate(items[: args.limit], 1):
            say(f"  {i:>2}. {it['title'][:70]}")
        return {"cmd": "lottie", "query": q, "items": items[: args.limit]}
    hit = None
    if re.fullmatch(r"\d+", want):
        idx = int(want) - 1
        if 0 <= idx < len(items):
            hit = items[idx]
    else:
        for it in items:
            if want.lower() in it["title"].lower():
                hit = it
                break
    if not hit:
        raise SystemExit(f"在 “{q}” 的结果里没找到 {want}（先不带 --get 看列表）")
    return lottie_fetch(hit["url"], hit["title"], out, getattr(args, "optimize", False))


def lottie_optimize(doc):
    """删 meta/markers、去未引用 assets，返回 (doc, 说明)"""
    notes = []
    if doc.pop("markers", None):
        notes.append("markers")
    if doc.pop("meta", None) is not None:
        notes.append("meta")
    assets = doc.get("assets") or []
    if assets:
        refs = set()

        def collect(node):
            if isinstance(node, dict):
                rid = node.get("refId")
                if rid:
                    refs.add(rid)
                for v in node.values():
                    collect(v)
            elif isinstance(node, list):
                for v in node:
                    collect(v)

        collect(doc.get("layers") or [])
        changed = True
        while changed:
            before = len(refs)
            for a in assets:
                if a.get("id") in refs:
                    collect(a)
            changed = len(refs) > before
        kept = [a for a in assets if not a.get("id") or a.get("id") in refs]
        if len(kept) < len(assets):
            notes.append(f"assets {len(assets)}→{len(kept)}")
            doc["assets"] = kept
    return doc, notes


def lottie_fetch(link, title, out, optimize=False):
    data, size = http(link)
    if link.endswith(".lottie"):
        z = zipfile.ZipFile(io.BytesIO(data))
        anims = [n for n in z.namelist() if n.startswith("animations/") and n.endswith(".json")]
        if not anims:
            raise SystemExit("这个 .lottie 包里没有 animations/*.json")
        payload = z.read(anims[0])
    else:
        payload = data
    try:
        doc = json.loads(payload.decode("utf-8", "replace"))
    except Exception:  # noqa: BLE001
        raise SystemExit("下载到的不是合法 Lottie JSON")
    if optimize:
        raw_len = len(payload)
        doc, notes = lottie_optimize(doc)
        payload = json.dumps(doc, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        say(f"  ⚡ 优化: {human(raw_len)} → {human(len(payload))}"
            f"{'（' + '、'.join(notes) + '）' if notes else ''}")
    os.makedirs(out, exist_ok=True)
    safe = re.sub(r"[^\w\-]+", "_", title)[:40] or "anim"
    dst = os.path.join(out, safe + ".json")
    if DRY_RUN:
        say(f"  (dry-run) → {dst}")
        return {"cmd": "lottie", "title": title, "path": dst}
    with open(dst, "wb") as f:
        f.write(payload)
    fr = doc.get("fr") or 30
    ip, op = doc.get("ip", 0), doc.get("op", 0)
    say(f"✓ {title}")
    say(f"  来源 {link}  ({human(size)})")
    say(f"  画布 {doc.get('w')}×{doc.get('h')} · {fr} fps · "
        f"{((op - ip) / fr if fr else 0):.2f}s · {len(doc.get('layers', []))} 层 · v{doc.get('v')}")
    say(f"  → {dst}  ({human(os.path.getsize(dst))})")
    say("  Android：用 lottie 的 classes.jar 加载这个 JSON 即可；不写 XML 属性就不必合并 res")
    record("lottie", title, link, dst, os.path.getsize(dst))
    return {"cmd": "lottie", "title": title, "path": dst, "src": link,
            "w": doc.get("w"), "h": doc.get("h"), "fps": fr,
            "duration": round((op - ip) / fr, 3) if fr else 0,
            "layers": len(doc.get("layers", [])), "size": size}


# ---------------------------------------------------------------- 杂项命令

def cmd_get(args):
    url = args.url
    name = args.name or os.path.basename(urllib.parse.urlparse(url).path) or "download.bin"
    out = os.path.abspath(args.out or DIR_FILE)
    os.makedirs(out, exist_ok=True)
    dst = os.path.join(out, name)
    if DRY_RUN:
        say(f"  (dry-run) → {dst}")
        return {"cmd": "get", "url": url, "path": dst, "size": 0}
    _, size = http(url, dest=dst)
    say(f"→ {dst}  ({human(size)})")
    record("get", name, url, dst, size)
    return {"cmd": "get", "url": url, "path": dst, "size": size}


def _reachable(url, retries=0):
    for head in (True, False):
        try:
            http(url, head=head, retries=retries)
            return True
        except Exception:  # noqa: BLE001
            continue
    return False


def cmd_doctor(args):
    checks = [
        ("npmmirror registry", NPM + "@material-design-icons/svg"),
        ("npm search", NPM + "-/v1/search?text=inter&size=1"),
        ("aliyun maven google", REPOS["google"] + "androidx/core/core/maven-metadata.xml"),
        ("aliyun maven central", REPOS["central"] + "junit/junit/maven-metadata.xml"),
        ("jsdelivr(fastly)", "https://fastly.jsdelivr.net/npm/lucide-static@latest/package.json"),
        ("github 镜像 gh-proxy", "https://gh-proxy.com/https://raw.githubusercontent.com/google/fonts/main/ofl/inter/Inter%5Bopsz%2Cwght%5D.ttf"),
        ("github 镜像 ghproxy", "https://ghproxy.net/https://raw.githubusercontent.com/google/fonts/main/ofl/inter/Inter%5Bopsz%2Cwght%5D.ttf"),
        ("aliyun pypi", PYPI + "/fonttools/"),
        ("maven search", "https://search.maven.org/solrsearch/select?q=a:core&rows=1&wt=json"),
        ("lottiefiles 页面", LOTTIE_SEARCH + "loading"),
        ("lottiefiles CDN", "https://assets10.lottiefiles.com/packages/lf20_UJNc2t.json"),
    ]
    say(f"缓存目录: {CACHE}")
    _p = detect_proxy()
    say(f"代理: {_p or '未检测到本地代理（走直连；系统代理若是关的，跨境源会失败）'}")
    out = {"cmd": "doctor", "cache": CACHE, "checks": [], "aapt2": find_aapt2()}
    for name, url in checks:
        row = {"name": name, "ok": True, "detail": ""}
        try:
            _, size = http(url, head=True, retries=0)
            row["detail"] = human(size) if size else "ok"
        except Exception:  # noqa: BLE001
            try:
                data, size = http(url, retries=0)
                row["detail"] = human(size) + "（HEAD 不可用，GET 正常）"
            except Exception as e2:  # noqa: BLE001
                row["ok"] = False
                row["detail"] = str(e2)[:70]
        say(f"  {'✓' if row['ok'] else '✗':<3}{name:<24}{row['detail']}")
        out["checks"].append(row)
    say(f"  {'✓' if out['aapt2'] else '·':<3}{'aapt2（--check 用）':<24}"
        f"{out['aapt2'] or '未找到，可设 AAPT2 环境变量'}")
    say("\n可用图标包: " + ", ".join(ICON_PACKS))
    say("Maven 仓库: " + ", ".join(REPOS))
    say("已知不可用（不当作故障，别浪费时间重试）:")
    say("  · raw.githubusercontent.com 直连 —— 连接被重置；字体/图标已自动走 gh-proxy / ghproxy 镜像")
    say("  · cdn.jsdelivr.net —— 连接被重置；已换 fastly.jsdelivr.net")
    say("  · search.maven.org 关键词搜索 —— 握手超时；改用 res search 组名:构件名 --maven 按坐标列版本")
    say("  · lottiefiles.com 页面 —— Cloudflare 403（首页同样）；只有 CDN 直链可用，用 --get <直链>")

    if getattr(args, "fix", False):
        probe_coord = {"google": "androidx.core:core", "google_direct": "androidx.core:core"}
        ok, bad = [], []
        for name in REPOS:
            if name == "jitpack":
                continue
            coord = probe_coord.get(name, "junit:junit")
            _, _, p = mvn_path(coord)
            if _reachable(REPOS[name] + p + "/maven-metadata.xml"):
                ok.append(name)
            else:
                bad.append(name)
        npm_ok = "npmmirror" if _reachable(NPM + "@material-design-icons/svg") else (
            "npmjs" if _reachable(NPM_BACKUP + "@material-design-icons/svg") else "")
        cfg = load_config()
        if ok:
            cfg["repo_order"] = ok
        if npm_ok == "npmjs":
            cfg["npm"] = NPM_BACKUP
        elif npm_ok == "npmmirror":
            cfg.pop("npm", None)
        save_config(cfg)
        apply_config()
        out["fix"] = {"repos_ok": ok, "repos_bad": bad, "npm": npm_ok or "unreachable",
                      "config": CONFIG_PATH}
        say(f"\n修复: 可用仓库 {', '.join(ok) or '无'}"
            f"；不可用 {', '.join(bad) or '无'}；npm {npm_ok or '不可达'}")
        say(f"  已写入 {CONFIG_PATH}")
    return out


def cmd_cache(args):
    if args.action == "clear":
        shutil.rmtree(CACHE, ignore_errors=True)
        ensure_dirs()
        say("已清空 " + CACHE)
        return {"cmd": "cache", "action": "clear", "cache": CACHE}
    if args.action == "prune":
        cutoff = time.time() - args.days * 86400
        freed = 0
        removed = 0
        for root, _dirs, files in os.walk(CACHE):
            for f in files:
                p = os.path.join(root, f)
                try:
                    if os.path.getmtime(p) < cutoff:
                        freed += os.path.getsize(p)
                        os.remove(p)
                        removed += 1
                except OSError:
                    continue
        say(f"清理 {removed} 个 {args.days} 天前的缓存文件，释放 {human(freed)}")
        return {"cmd": "cache", "action": "prune", "removed": removed, "freed": freed}
    total = 0
    for root, _dirs, files in os.walk(CACHE):
        for f in files:
            total += os.path.getsize(os.path.join(root, f))
    say(f"{CACHE}  共 {human(total)}")
    subs = {}
    for sub in ("meta", "pkg", "files"):
        p = os.path.join(CACHE, sub)
        n = sum(len(fs) for _r, _d, fs in os.walk(p)) if os.path.isdir(p) else 0
        subs[sub] = n
        say(f"  {sub:<6}{n} 个文件")
    return {"cmd": "cache", "action": "ls", "cache": CACHE, "total": total, "subs": subs}


def cmd_recent(args):
    items = []
    if os.path.isfile(LEDGER):
        with open(LEDGER, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    e = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if args.kind and e.get("kind") != args.kind:
                    continue
                items.append(e)
    items = items[-args.n:]
    say(f"最近 {len(items)} 条：")
    for e in reversed(items):
        ts = time.strftime("%m-%d %H:%M", time.localtime(e.get("t", 0)))
        say(f"  {ts}  {e.get('kind', ''):<7}{e.get('name', '')[:36]:<38}"
            f"{human(e.get('size', 0)):>9}  {e.get('path', '')}")
    return {"cmd": "recent", "items": items}


def cmd_list(_args):
    p = build_parser()
    rows = []
    for a in p._actions:  # noqa: SLF001
        if isinstance(a, argparse._SubParsersAction):  # noqa: SLF001
            for c in a._choices_actions:  # noqa: SLF001
                rows.append({"name": c.dest, "help": c.help})
    say(f"res v{VERSION}  共 {len(rows)} 个子命令：")
    for r in rows:
        say(f"  {r['name']:<12}{r['help']}")
    return {"cmd": "list", "version": VERSION, "commands": rows}


def cmd_config(args):
    """查看 / 修改本地镜像配置（%LOCALAPPDATA%\\resgate\\config.json）"""
    cfg = load_config()
    if args.reset:
        if os.path.exists(CONFIG_PATH):
            os.remove(CONFIG_PATH)
            say(f"已删除 {CONFIG_PATH}，回到内置默认")
        else:
            say("没有本地配置，已是默认")
        return {"cmd": "config", "reset": True, "path": CONFIG_PATH}

    changed = False
    for item in args.set or []:
        key, _, val = item.partition("=")
        key, val = key.strip(), val.strip()
        if not key or not val:
            raise SystemExit(f"--set 需要 key=value，收到 {item}")
        if key.startswith("repo."):
            name = key[5:]
            if name not in REPOS:
                raise SystemExit(f"未知仓库 {name}，可选：{', '.join(REPOS)}")
            cfg.setdefault("repos", {})[name] = val
        elif key == "repo_order":
            names = [x.strip() for x in val.split(",") if x.strip()]
            bad = [x for x in names if x not in REPOS]
            if bad:
                raise SystemExit(f"未知仓库 {', '.join(bad)}")
            cfg["repo_order"] = names
        elif key == "npm":
            cfg["npm"] = val
        else:
            raise SystemExit(f"未知配置项 {key}（可用 repo.<名> / repo_order / npm）")
        changed = True
    if changed and not DRY_RUN:
        save_config(cfg)
        apply_config()
        say(f"✓ 已写入 {CONFIG_PATH}")

    rows = [{"key": "cache", "value": CACHE},
            {"key": "npm", "value": NPM},
            {"key": "repo_order", "value": ",".join(REPO_ORDER)}]
    for name, url in REPOS.items():
        rows.append({"key": "repo." + name, "value": url})
    say(f"配置文件: {CONFIG_PATH}{'' if os.path.exists(CONFIG_PATH) else '（未创建）'}")
    for r in rows:
        say(f"  {r['key']:<20}{r['value']}")
    return {"cmd": "config", "path": CONFIG_PATH, "changed": changed, "entries": rows}


def cmd_stats(_args):
    """按台账统计下载量 / 缓存占用"""
    agg, items = {}, []
    if os.path.isfile(LEDGER):
        with open(LEDGER, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    e = json.loads(line)
                except json.JSONDecodeError:
                    continue
                items.append(e)
                k = e.get("kind", "?")
                a = agg.setdefault(k, {"count": 0, "size": 0, "hashed": 0})
                a["count"] += 1
                a["size"] += int(e.get("size") or 0)
                a["hashed"] += 1 if e.get("sha256") else 0
    cache_total = 0
    if os.path.isdir(CACHE):
        for root, _dirs, files in os.walk(CACHE):
            for fn in files:
                try:
                    cache_total += os.path.getsize(os.path.join(root, fn))
                except OSError:
                    continue
    say(f"台账 {LEDGER}  共 {len(items)} 条")
    say(f"  {'类型':<8}{'次数':>6}{'体积':>12}  sha256")
    for k, a in sorted(agg.items(), key=lambda kv: -kv[1]["count"]):
        say(f"  {k:<8}{a['count']:>6}{human(a['size']):>12}  {a['hashed']}/{a['count']}")
    say(f"缓存 {CACHE}  共 {human(cache_total)}")
    return {"cmd": "stats", "entries": len(items), "ledger": LEDGER,
            "kinds": agg, "cache": CACHE, "cache_size": cache_total}


# ---------------------------------------------------------------- res install

def _ns(args, **kw):
    base = {"json": False, "refresh": REFRESH, "dry_run": DRY_RUN}
    base.update(kw)
    return argparse.Namespace(**base)


def _out_path(base, p):
    if not p:
        return None
    return p if os.path.isabs(p) else os.path.abspath(os.path.join(base, p))


def _result_files(r):
    out = []
    for k in ("files", "saved", "classes", "extracted"):
        v = r.get(k)
        if isinstance(v, str):
            v = [v]
        if not isinstance(v, list):
            continue
        for p in v:
            if os.path.isdir(p):
                for root, _dirs, fs in os.walk(p):
                    out.extend(os.path.join(root, f) for f in fs)
            elif os.path.isfile(p):
                out.append(p)
    p = r.get("path")
    if p and os.path.isfile(p):
        out.append(p)
    return out


def _lock_entry_key(kind, item):
    if kind == "icons":
        return "icons:%s:%s" % (item.get("pack"), ",".join(item.get("names") or []))
    if kind == "iconify":
        return "iconify:%s" % ",".join(item.get("ids") or [])
    if kind == "aar":
        return "aar:%s" % item.get("coord")
    if kind == "fonts":
        return "fonts:%s:%s" % (item.get("family") or item.get("url"), item.get("weight", "400"))
    if kind == "lottie":
        return "lottie:%s" % (item.get("url") or item.get("query"))
    if kind == "npm":
        return "npm:%s" % item.get("pkg")
    if kind == "images":
        return "images:%s" % ",".join(item.get("inputs") or [])
    return kind


def cmd_install(args):
    mpath = os.path.abspath(args.manifest or "res.json")
    if not os.path.isfile(mpath):
        raise SystemExit(f"找不到清单 {mpath}（用 --manifest 指定，格式见 res install --help）")
    base = os.path.dirname(mpath)
    manifest = read_json(mpath)
    lockp = os.path.abspath(args.lock or os.path.join(base, "res.lock"))
    lock = read_json(lockp) if os.path.isfile(lockp) else {}
    if (args.check or args.frozen) and not lock:
        raise SystemExit(f"还没有锁文件 {lockp}，先运行一次 res install")
    locked = {e.get("key"): (e.get("resolved") or {}) for e in (lock.get("entries") or [])}
    res = {"cmd": "install", "manifest": mpath, "lock": lockp,
           "entries": [], "files": [], "frozen": bool(args.frozen)}

    if args.check:
        bad, ok = [], 0
        for f in lock.get("files") or []:
            p = _out_path(base, f["path"]) if not os.path.isabs(f["path"]) else f["path"]
            if not os.path.isfile(p):
                bad.append({"path": p, "error": "missing"})
            elif sha256_file(p) != f.get("sha256"):
                bad.append({"path": p, "error": "sha256 mismatch"})
            else:
                ok += 1
        say(f"锁校验：{ok} 个一致，{len(bad)} 个问题")
        for b in bad[:30]:
            say(f"  ✗ {b['path']}  {b['error']}")
        res.update({"checked": ok, "problems": bad})
        if bad:
            raise SystemExit(1)
        return res

    total_entries = 0
    for kind in ("icons", "iconify", "aar", "fonts", "lottie", "npm", "images"):
        for item in manifest.get(kind) or []:
            total_entries += 1
            key = _lock_entry_key(kind, item)
            pinned = locked.get(key, {})
            say(f"—— {key}")
            try:
                if kind == "icons":
                    r = cmd_icon(_ns(args, pack=item["pack"], names=item.get("names") or [],
                                     find=None, size=item.get("size"), tint=item.get("tint"),
                                     check=False, out=_out_path(base, item.get("out"))))
                elif kind == "iconify":
                    r = cmd_iconify(_ns(args, query=None, find=None,
                                        get=",".join(item.get("ids") or []),
                                        prefix=item.get("prefix", "mdi"), collections=False,
                                        limit=40, size=item.get("size"),
                                        tint=item.get("tint"), preview=_out_path(base, item.get("preview")),
                                        check=False, out=_out_path(base, item.get("out"))))
                elif kind == "aar":
                    r = cmd_aar(_ns(args, coord=item["coord"],
                                    version=pinned.get("version") or item.get("version"),
                                    repo=item.get("repo", "auto"),
                                    save=_out_path(base, item.get("save")),
                                    with_deps=bool(item.get("with_deps")),
                                    classes=_out_path(base, item.get("classes")),
                                    meta=bool(item.get("meta")),
                                    license=bool(item.get("license")),
                                    r_java=_out_path(base, item.get("r_java"))))
                elif kind == "fonts":
                    r = cmd_font(_ns(args, family=item.get("family"), url=item.get("url"),
                                     src=item.get("src", "auto"),
                                     weight=str(item.get("weight", "400")),
                                     style=item.get("style", "normal"),
                                     subset=item.get("subset"), charset=item.get("charset"),
                                     pin=item.get("pin"),
                                     out=_out_path(base, item.get("out"))))
                elif kind == "lottie":
                    r = cmd_lottie(_ns(args, target=item.get("query"),
                                       get=item.get("url") or item.get("get"),
                                       limit=20, optimize=bool(item.get("optimize")),
                                       out=_out_path(base, item.get("out"))))
                elif kind == "npm":
                    r = cmd_npm(_ns(args, pkg=item["pkg"],
                                    version=pinned.get("version") or item.get("version"),
                                    list=None, show=60, get=item.get("get"),
                                    license=bool(item.get("license")),
                                    out=_out_path(base, item.get("out"))))
                else:
                    r = cmd_img(_ns(args, inputs=item["inputs"],
                                    size=item.get("size", 24),
                                    densities=item.get("densities"),
                                    fit=item.get("fit", "contain"),
                                    format=item.get("format", "png"),
                                    quality=item.get("quality", 90),
                                    name=item.get("name"),
                                    out=_out_path(base, item.get("out"))))
            except SystemExit as e:
                raise SystemExit(f"{key}: {e}")
            res["files"].extend(_result_files(r))
            resolved = {"version": r.get("version") or pinned.get("version")}
            if r.get("repo"):
                resolved["repo"] = r["repo"]
            res["entries"].append({"key": key, "resolved": resolved})

    uniq = sorted(set(res["files"]))
    if args.frozen:
        bad = [e for e in (lock.get("files") or [])
               if os.path.isfile(e["path"]) and sha256_file(e["path"]) != e.get("sha256")]
        if bad:
            for b in bad[:10]:
                say(f"  ✗ frozen 校验失败 {b['path']}")
            raise SystemExit("产物与 res.lock 不一致（--frozen 下不允许漂移）")
    elif not DRY_RUN:
        files = []
        for p in uniq:
            try:
                files.append({"path": p, "size": os.path.getsize(p),
                              "sha256": sha256_file(p)})
            except OSError:
                continue
        out_lock = {"version": 1, "generated": int(time.time()),
                    "manifest": mpath, "entries": res["entries"], "files": files}
        write_json(lockp, out_lock)
        say(f"✓ 锁文件 {lockp}（{len(files)} 个文件）")
    say(f"✓ install 完成：{total_entries} 条声明，{len(uniq)} 个产物")
    res["files"] = uniq
    return res


# ---------------------------------------------------------------- 自检

def cmd_selftest(_args):
    cases = []

    def case(name, fn):
        try:
            fn()
            cases.append({"name": name, "ok": True})
        except Exception as e:  # noqa: BLE001
            cases.append({"name": name, "ok": False, "error": f"{type(e).__name__}: {e}"})

    def t_human():
        assert human(1536) == "1.5 KB", human(1536)
        assert human(0) == "0 B"

    def t_hex():
        assert hexcolor("#fff") == "#FFFFFFFF"
        assert hexcolor("#00000080") == "#00000080"
        assert hexcolor("none") is None

    def t_transform_parse():
        m = parse_transform("translate(10,20) scale(2)")
        x, y = mat_apply(m, 1, 1)
        assert abs(x - 12) < 1e-9 and abs(y - 22) < 1e-9, (x, y)
        m = parse_transform("rotate(90)")
        x, y = mat_apply(m, 1, 0)
        assert abs(x) < 1e-9 and abs(y - 1) < 1e-9, (x, y)

    def t_ops():
        assert len(parse_path_ops("M0 0 h10 v10 z")) == 4
        ops = parse_path_ops("M0 0 c1 1 2 2 3 3 s1 1 2 2")
        assert ops[-1][0] == "C"
        ops = parse_path_ops("M0 0 a10 10 0 0 1 10 10")
        assert ops[-1][0] == "A"

    def t_arc():
        seg = arc_to_cubics(0, 0, 10, 10, 0, False, True, 10, 10)
        assert seg and seg[-1][0] == "C"
        assert abs(seg[-1][1][-2] - 10) < 1e-9 and abs(seg[-1][1][-1] - 10) < 1e-9

    def t_path_transform():
        d = transform_path("M0 0 L10 0", (1, 0, 0, 1, 5, 3))
        assert "15,3" in d, d

    def t_arc_under_transform():
        # 圆角矩形绕 (24,24) 旋转后，坐标不应飞出画布
        m = parse_transform("translate(24 24) rotate(30)")
        d = transform_path(rect_path(-16, -16, 32, 32, 6), m)
        vals = [float(v) for v in _NUM_SCAN.findall(d)]
        assert vals and min(vals) > -1.0 and max(vals) < 49.0, (min(vals), max(vals))

    def t_svg_basic():
        xml = svg_to_vector('<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"/></svg>')
        assert "android:pathData" in xml and 'android:width="24dp"' in xml
        assert "android:fillColor" in xml

    def t_svg_transform():
        xml = svg_to_vector('<svg viewBox="0 0 24 24"><g transform="translate(12 12) '
                            'rotate(45)"><rect x="-4" y="-4" width="8" height="8"/></g></svg>')
        assert "android:pathData" in xml

    def t_svg_gradient():
        xml = svg_to_vector(
            '<svg viewBox="0 0 24 24"><defs><linearGradient id="g">'
            '<stop offset="0" stop-color="#f00"/><stop offset="1" stop-color="#00f"/>'
            '</linearGradient></defs><rect width="24" height="24" fill="url(#g)"/></svg>')
        assert "xmlns:aapt" in xml and 'android:type="linear"' in xml, xml[:300]
        assert xml.count("<item") == 2

    def t_safe_join():
        p = safe_join(r"C:\tmp\out", "../../evil.txt")
        assert "evil.txt" in p and ".." not in p

    def t_charset():
        assert len(charset_chars("ascii")) == 95
        c = charset_chars("common3500")
        assert 3500 < len(c) < 4000, len(c)
        assert "\u4e00" in charset_chars("gb2312")

    def t_r_java():
        j = r_txt_to_java(
            "int string app_name 0x7f0f0001\n"
            "int[] styleable Foo { 0x7f010001, 0x7f010002 }\n", "com.demo")
        assert "package com.demo;" in j and "class string" in j
        assert "0x7f0f0001" in j and "{0x7f010001, 0x7f010002}" in j

    def t_lottie_opt():
        doc = {"v": "5", "meta": {"a": "x"}, "markers": [{"x": 1}],
               "layers": [{"refId": "a"}], "assets": [{"id": "a"}, {"id": "b"}]}
        d, notes = lottie_optimize(doc)
        assert "meta" not in d and "markers" not in d
        assert [a["id"] for a in d["assets"]] == ["a"], d["assets"]
        assert notes

    def t_fit_member():
        assert fit_member(1024, 0)
        assert not fit_member(MAX_MEMBER + 1, 0)
        assert not fit_member(1, MAX_TOTAL)

    def t_preview():
        import tempfile
        p = os.path.join(tempfile.gettempdir(), "res_preview_test.html")
        _iconify_preview([{"id": "mdi:home", "svg": "<svg/>"}], p)
        html = open(p, encoding="utf-8").read()
        assert "data:image/svg+xml;base64," in html and "mdi:home" in html
        os.remove(p)

    for name, fn in [("human", t_human), ("hexcolor", t_hex),
                     ("parse_transform", t_transform_parse), ("parse_path_ops", t_ops),
                     ("arc_to_cubics", t_arc), ("transform_path", t_path_transform),
                     ("圆弧变换", t_arc_under_transform),
                     ("svg 基础", t_svg_basic), ("svg transform", t_svg_transform),
                     ("svg 渐变", t_svg_gradient), ("safe_join", t_safe_join),
                     ("charset", t_charset), ("R.txt→R.java", t_r_java),
                     ("lottie optimize", t_lottie_opt), ("解压上限", t_fit_member),
                     ("iconify 预览", t_preview)]:
        case(name, fn)

    bad = [c for c in cases if not c["ok"]]
    for c in cases:
        say(f"  {'✓' if c['ok'] else '✗'} {c['name']}"
            + ("" if c["ok"] else f"  {c.get('error', '')}"))
    say(f"{'全部通过' if not bad else '存在失败'}：{len(cases) - len(bad)}/{len(cases)}")
    if bad:
        raise SystemExit(1)
    return {"cmd": "selftest", "passed": len(cases) - len(bad), "total": len(cases),
            "cases": cases}


# ---------------------------------------------------------------- CLI

def build_parser():
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--json", action="store_true", default=argparse.SUPPRESS,
                        help="机器可读输出")
    common.add_argument("--refresh", action="store_true", default=argparse.SUPPRESS,
                        help="忽略缓存重新拉取")
    common.add_argument("--dry-run", action="store_true", default=argparse.SUPPRESS,
                        help="只报告将做什么，不落盘")

    p = argparse.ArgumentParser(
        prog="res",
        description="线上资源获取器：搜包 / 下 AAR / 取 npm 资源 / 生图标 / 转字体 / SVG→vector",
        epilog="示例：res icon lucide bell settings --out .\\res   |   "
               "res aar androidx.core:core --with-deps --classes .\\libs",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        parents=[common])
    p.add_argument("-V", "--version", action="version",
                   version=f"res {VERSION}")
    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("search", help="搜索 npm / Maven", parents=[common])
    s.add_argument("query")
    s.add_argument("--npm", action="store_true")
    s.add_argument("--maven", action="store_true")
    s.add_argument("--limit", type=int, default=10)
    s.set_defaults(func=cmd_search)

    a = sub.add_parser("aar", help="下载 Maven AAR/JAR 并拆包", parents=[common])
    a.add_argument("coord", help="group:artifact，如 androidx.core:core")
    a.add_argument("-v", "--version")
    a.add_argument("--repo", choices=["auto", "both"] + list(REPOS), default="auto",
                   help="仓库；auto = 按配置顺序（默认 google→central→huawei→tencent）")
    a.add_argument("--save", help="解出 classes.jar / res / R.txt 的目录")
    a.add_argument("--with-deps", action="store_true", help="下载整个传递依赖闭包")
    a.add_argument("--classes", help="把各 artifact 的 classes.jar 抽到该目录")
    a.add_argument("--meta", action="store_true",
                   help="读 AndroidManifest：package/minSdk/permissions/provider")
    a.add_argument("--license", action="store_true", help="识别许可证（包内 LICENSE 或 pom）")
    a.add_argument("--r-java", metavar="DIR", help="R.txt → R.java 输出根目录")
    a.set_defaults(func=cmd_aar)

    d = sub.add_parser("deps", help="列出 Maven 依赖（--deep 传递闭包）", parents=[common])
    d.add_argument("coord")
    d.add_argument("-v", "--version")
    d.add_argument("--repo", choices=["auto", "both"] + list(REPOS), default="auto")
    d.add_argument("--deep", action="store_true", help="展开传递依赖并检测版本冲突")
    d.add_argument("--size", action="store_true", help="并发 HEAD 取体积")
    d.set_defaults(func=cmd_deps)

    n = sub.add_parser("npm", help="下载 npm 包并取文件", parents=[common])
    n.add_argument("pkg")
    n.add_argument("-v", "--version")
    n.add_argument("--list", help="按 glob/子串列文件")
    n.add_argument("--show", type=int, default=60)
    n.add_argument("--get", help="按 glob 取出文件")
    n.add_argument("--license", action="store_true", help="显示包许可证")
    n.add_argument("--out")
    n.set_defaults(func=cmd_npm)

    f = sub.add_parser("font", help="取字体（变成 ttf）", parents=[common])
    f.add_argument("family", nargs="?", default=None,
                   help="如 inter / noto-sans-sc / 'Noto Sans SC'")
    f.add_argument("--url", help="直接给 ttf 地址（跳过 npm）")
    f.add_argument("--src", choices=["auto", "css", "github", "npm"], default="auto",
                   help="auto = CSS text= → Google Fonts CSS → google/fonts → npm")
    f.add_argument("--weight", default="400")
    f.add_argument("--style", default="normal")
    f.add_argument("--subset", help="只保留这些字符（中文场景建议必带）")
    f.add_argument("--charset", choices=["ascii", "gb2312", "common3500"],
                   help="内置字符集；与 --subset 合并")
    f.add_argument("--pin", help="可变字体轴实例化，如 wght=700 或 wght=700,opsz=14")
    f.add_argument("--out")
    f.set_defaults(func=cmd_font)

    l = sub.add_parser("lottie", help="LottieFiles 矢量动画 → 纯 Lottie JSON", parents=[common])
    l.add_argument("target", nargs="?", help="关键词，或直接给 .lottie/.json URL")
    l.add_argument("--get", help="序号(1 起) 或 标题片段；也可直接给 URL")
    l.add_argument("--limit", type=int, default=20)
    l.add_argument("--optimize", action="store_true",
                   help="去掉 meta/markers 与未引用 assets 并压缩 JSON")
    l.add_argument("--out")
    l.set_defaults(func=cmd_lottie)

    i = sub.add_parser("icon", help="图标 → Android vector XML", parents=[common])
    i.add_argument("pack", choices=list(ICON_PACKS) + ["all"])
    i.add_argument("names", nargs="*")
    i.add_argument("--find", help="按关键词检索图标名")
    i.add_argument("--size", type=float, help="输出 dp 尺寸（默认取 viewBox）")
    i.add_argument("--tint", help="统一填色，如 #FF4FD1C5")
    i.add_argument("--check", action="store_true", help="用 aapt2 校验产物")
    i.add_argument("--out")
    i.set_defaults(func=cmd_icon)

    ify = sub.add_parser("iconify", help="Iconify 聚合图标（20 万+，直出 vector）",
                         parents=[common])
    ify.add_argument("query", nargs="?", help="关键词；--get 时可作为序号来源")
    ify.add_argument("--find", metavar="KEYWORD", help="关键词（同位置参数）")
    ify.add_argument("--get", help="prefix:name，逗号分隔；也可给搜索序号 1,3")
    ify.add_argument("--prefix", default="mdi", help="--get 只给名字时的集合前缀")
    ify.add_argument("--collections", action="store_true", help="列出图标集合")
    ify.add_argument("--limit", type=int, default=40)
    ify.add_argument("--size", type=float, help="输出 dp 尺寸")
    ify.add_argument("--tint")
    ify.add_argument("--preview", help="生成 HTML 预览页（原始 SVG 内嵌）")
    ify.add_argument("--check", action="store_true", help="用 aapt2 校验产物")
    ify.add_argument("--out")
    ify.set_defaults(func=cmd_iconify)

    img = sub.add_parser("img", help="位图 → 多密度 drawable（PNG/WebP）", parents=[common])
    img.add_argument("inputs", nargs="+", help="图片文件或目录")
    img.add_argument("--size", type=float, default=24, help="基准 dp（默认 24）")
    img.add_argument("--densities", help="mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi 的子集")
    img.add_argument("--fit", choices=["contain", "cover", "stretch"], default="contain")
    img.add_argument("--format", choices=["png", "webp"], default="png")
    img.add_argument("--quality", type=int, default=90, help="WebP 质量")
    img.add_argument("--name", help="输出文件名（不含扩展名）")
    img.add_argument("--out")
    img.set_defaults(func=cmd_img)

    v = sub.add_parser("svg2vec", help="SVG → Android vector XML", parents=[common])
    v.add_argument("inputs", nargs="+", help="文件路径或目录，- 表示标准输入")
    v.add_argument("--size", type=float)
    v.add_argument("--tint")
    v.add_argument("--name")
    v.add_argument("--check", action="store_true", help="用 aapt2 校验产物")
    v.add_argument("--out", help="输出文件(.xml)或目录")
    v.set_defaults(func=cmd_svg2vec)

    g = sub.add_parser("get", help="下载任意 URL", parents=[common])
    g.add_argument("url")
    g.add_argument("--name")
    g.add_argument("--out")
    g.set_defaults(func=cmd_get)

    doc = sub.add_parser("doctor", help="体检所有源", parents=[common])
    doc.add_argument("--fix", action="store_true", help="探测可用镜像并写入 config.json")
    doc.set_defaults(func=cmd_doctor)

    cf = sub.add_parser("config", help="查看/修改镜像配置", parents=[common])
    cf.add_argument("--set", action="append", metavar="key=value",
                    help="repo.tencent=URL / repo_order=a,b / npm=URL，可重复")
    cf.add_argument("--reset", action="store_true", help="删除本地配置")
    cf.set_defaults(func=cmd_config)

    ss = sub.add_parser("stats", help="下载台账与缓存统计", parents=[common])
    ss.set_defaults(func=cmd_stats)

    inst = sub.add_parser(
        "install", help="按 res.json 清单批量安装并生成 res.lock", parents=[common],
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="""清单示例（相对路径以清单所在目录为基准）：
{
  "icons":   [{"pack": "lucide", "names": ["bell"], "out": "app/res/drawable"}],
  "iconify": [{"ids": ["mdi:home", "ph:bell"], "tint": "#FF4FD1C5", "out": "app/res/drawable"}],
  "aar":     [{"coord": "androidx.core:core", "save": "libs", "meta": true, "license": true}],
  "fonts":   [{"family": "inter", "weight": 400, "subset": "0123456789", "out": "app/assets"}],
  "lottie":  [{"url": "https://assets-v2.lottiefiles.com/a/.../x.lottie", "optimize": true, "out": "app/assets"}],
  "npm":     [{"pkg": "lucide-static", "get": "package/icons/*.svg", "out": "raw"}],
  "images":  [{"inputs": ["logo.png"], "size": 48, "format": "webp", "out": "app/res"}]
}""")
    inst.add_argument("--manifest", help="清单路径（默认 ./res.json）")
    inst.add_argument("--lock", help="锁文件路径（默认清单旁的 res.lock）")
    inst.add_argument("--frozen", action="store_true",
                      help="按锁里的版本安装，且产物哈希必须与锁一致")
    inst.add_argument("--check", action="store_true", help="只校验锁，不安装")
    inst.set_defaults(func=cmd_install)

    c = sub.add_parser("cache", help="缓存管理", parents=[common])
    c.add_argument("action", choices=["ls", "clear", "prune"], nargs="?", default="ls")
    c.add_argument("--days", type=int, default=30, help="prune 保留天数")
    c.set_defaults(func=cmd_cache)

    r = sub.add_parser("recent", help="最近取过的资源", parents=[common])
    r.add_argument("-n", type=int, default=20)
    r.add_argument("--kind", help="按类型过滤：aar/npm/font/lottie/icon/vector/get")
    r.set_defaults(func=cmd_recent)

    ls = sub.add_parser("list", help="列出全部子命令", parents=[common])
    ls.set_defaults(func=cmd_list)

    st = sub.add_parser("selftest", help="离线自检", parents=[common])
    st.set_defaults(func=cmd_selftest)
    return p


def main():
    global JSON_MODE, REFRESH, DRY_RUN
    try:
        sys.stdout.reconfigure(encoding="utf-8")
        sys.stderr.reconfigure(encoding="utf-8")
    except Exception:  # noqa: BLE001
        pass
    args = build_parser().parse_args()
    apply_config()
    JSON_MODE = bool(getattr(args, "json", False))
    REFRESH = bool(getattr(args, "refresh", False))
    DRY_RUN = bool(getattr(args, "dry_run", False))
    try:
        res = args.func(args)
    except SystemExit as e:
        if JSON_MODE and isinstance(e.code, str):
            print(json.dumps({"ok": False, "error": e.code}, ensure_ascii=False))
            sys.exit(1)
        raise
    except Exception as e:  # noqa: BLE001
        if JSON_MODE:
            print(json.dumps({"ok": False, "error": f"{type(e).__name__}: {e}"},
                             ensure_ascii=False))
            sys.exit(1)
        raise
    if JSON_MODE:
        res = res or {}
        res.setdefault("ok", True)
        print(json.dumps(res, ensure_ascii=False, indent=1))


def cmd_search(args):
    q = args.query
    res = {"cmd": "search", "query": q, "npm": [], "maven": []}
    if args.npm or not args.maven:
        try:
            url = (NPM + "-/v1/search?text=" + urllib.parse.quote(q) +
                   "&size=" + str(args.limit))
            j = json.loads(http_text(url))
            say(f"—— npm（{len(j.get('objects', []))} 条）")
            for o in j.get("objects", [])[: args.limit]:
                p = o["package"]
                sz = p.get("dist", {}).get("unpackedSize")
                say(f"  {p['name']:<42}{p.get('version', ''):<12} {human(sz) if sz else '-'}")
                if p.get("description"):
                    say(f"    {p['description'][:110]}")
                res["npm"].append({"name": p["name"], "version": p.get("version"),
                                   "size": sz, "description": p.get("description")})
        except Exception as e:  # noqa: BLE001
            say(f"—— npm 搜索失败: {e}")
            res["npm_error"] = str(e)
    if args.maven:
        url = ("https://search.maven.org/solrsearch/select?q=" +
               urllib.parse.quote(q) + f"&rows={args.limit}&wt=json")
        try:
            # 本机对该域名经常握手超时，必须快速失败：40s × 3 次会把整条命令拖死
            body = http(url, retries=0, timeout=5)[0]
            j = json.loads(body.decode("utf-8", "replace"))
            say(f"—— Maven（{j.get('response', {}).get('numFound', 0)} 条）")
            for d in j.get("response", {}).get("docs", []):
                say(f"  {d.get('g', '')}:{d.get('a', ''):<34}"
                    f"{d.get('latestVersion', ''):<14} {d.get('p', '')}")
                res["maven"].append({"group": d.get("g"), "artifact": d.get("a"),
                                     "version": d.get("latestVersion")})
            return res
        except Exception:  # noqa: BLE001
            pass
        # 全文搜索不可用 → 降级为「按坐标列版本」，逐个仓库试（androidx 只在 google）
        if ":" in q:
            g, a, rel = mvn_path(q)
            for name in REPOS:
                try:
                    txt = http(REPOS[name] + rel + "/maven-metadata.xml",
                               retries=0, timeout=6)[0].decode("utf-8", "replace")
                except Exception:  # noqa: BLE001
                    continue
                vers = re.findall(r"<version>([^<]+)</version>", txt)
                if not vers:
                    continue
                say(f"—— Maven 坐标 {g}:{a}（{name}）共 {len(vers)} 个版本")
                for v in vers[-args.limit:]:
                    say("  " + v)
                    res["maven"].append({"group": g, "artifact": a, "version": v})
                return res
            say(f"—— 坐标 {g}:{a} 在所有已配置仓库都没取到 maven-metadata.xml")
            res["maven_error"] = "coordinate not found in any repo"
            return res
        say("—— Maven 全文搜索不可用（search.maven.org 本机握手超时）")
        say("   已知坐标查版本：res search 组名:构件名 --maven")
        say("   已知坐标直接下：res aar 组名:构件名")
        res["maven_error"] = "search.maven.org unreachable"
    return res


if __name__ == "__main__":
    main()
