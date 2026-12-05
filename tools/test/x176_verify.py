#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
X176 local verification -- single file, standard library only.

What it proves on a PC (no phone involved):
  1 compile gate   aapt2 compile/link -> R.java -> javac over every source file
  2 jvm tests      transpiler structure/determinism/fuzz, params, ring buffer
  3 native golden  MSVC compiles the same C the device compiles, replays the
                   SelfTest LCG -> PCM16 -> DSP -> FNV chain, expects
                   0x2F709164665F6B4E (the value the phone's TCC produced)
  4 native abi     parses ELF .dynsym of the shipped .so files and checks every
                   Java `native` method has a matching JNI symbol
  5 security       exported components, dangerous APIs, unsafe libc calls,
                   FileProvider scope, APK signature / debuggable flag

Usage:
    python x176_verify.py                # full run
    python x176_verify.py --skip-native  # fast loop (compile + jvm only)
    python x176_verify.py --skip-sec
    python x176_verify.py --quick        # equals --skip-native --skip-sec

Exit code: 0 all green, 1 failures or HIGH security findings, 2 environment.

Build artefacts live in %TEMP%\\x176test and are wiped on every run.
"""

import argparse
import hashlib
import json
import os
import random
import re
import shutil
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

# ---------------------------------------------------------------------------
# paths
# ---------------------------------------------------------------------------
HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
APP = REPO / "android" / "app"
SRC = APP / "src"
SRC_DEBUG = APP / "src-debug"
RES = APP / "res"
MANIFEST = APP / "AndroidManifest.xml"
NATIVE_DIR = APP / "native"
APK_DIR = REPO / "android" / "out"
PROJECT_EEL = REPO / "eel" / "X176_Freedom_1_8_41_WarmBody_Maintain.txt"

WORK = Path(os.environ.get("TEMP", ".")) / "x176test"
WORK_GEN = WORK / "gen"
WORK_CLS = WORK / "classes"
WORK_R = WORK / "gen_r"
WORK_RES = WORK / "res"
WORK_NATIVE = WORK / "native"
WORK_APK = WORK / "apk"

# two concurrent runs would wipe each other's %TEMP% sandbox
LOCK = Path(os.environ.get("TEMP", ".")) / "x176test.lock"

EXPECT_HASH = "0x2F709164665F6B4E"
EXPECT_PEAK = 0.125213623
EXPECT_RMS = 0.057900617
EXPECT_HEAD = ("-1826, -170, 1110, -653, 3084, 69, -604, -534, -2968, 3064, "
               "-75, -2155, 3166, 494, 1006, 249")

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

# ---------------------------------------------------------------------------
# tiny result recorder
# ---------------------------------------------------------------------------


class Results:
    def __init__(self):
        self.passed = 0
        self.failed = 0
        self.warned = 0
        self.skipped = 0
        self.fail_list = []
        self.warn_list = []
        self.sec = {"HIGH": 0, "MED": 0, "LOW": 0, "INFO": 0}
        self.sec_info = []
        self.prov = {}

    def ok(self, msg):
        self.passed += 1
        print("  [PASS] " + msg)

    def bad(self, msg):
        self.failed += 1
        self.fail_list.append(msg)
        print("  [FAIL] " + msg)

    def warn(self, msg):
        self.warned += 1
        self.warn_list.append(msg)
        print("  [WARN] " + msg)

    def skip(self, msg):
        self.skipped += 1
        print("  [SKIP] " + msg)

    def finding(self, sev, rule, where, msg):
        self.sec[sev] = self.sec.get(sev, 0) + 1
        print("  [SEC/%s] %s  %s  %s" % (sev, rule, where, msg))


def banner(title):
    print("")
    print("==> " + title)


# ---------------------------------------------------------------------------
# tool discovery
# ---------------------------------------------------------------------------


def find_java_home():
    cands = [os.environ.get("JAVA_HOME"),
             r"C:\Program Files\JetBrains\PyCharm 2026.2.1\jbr"]
    for c in cands:
        if c and (Path(c) / "bin" / "javac.exe").exists():
            return Path(c)
    jc = shutil.which("javac")
    if jc:
        return Path(jc).resolve().parent.parent
    raise SystemExit("JDK not found (set JAVA_HOME)")


def find_sdk():
    cands = [os.environ.get("ANDROID_SDK_ROOT"), os.environ.get("ANDROID_HOME"),
             str(Path(os.environ.get("USERPROFILE", "")) / "android-sdk")]
    for c in cands:
        if c and (Path(c) / "platforms").is_dir():
            return Path(c)
    raise SystemExit("Android SDK not found (set ANDROID_SDK_ROOT)")


def newest_dir(parent, pattern="*"):
    """Pick the directory with the highest dotted/dashed numeric suffix
    (android-35 > android-9, 35.0.0 > 34.0.0)."""
    items = [p for p in parent.glob(pattern) if p.is_dir()]
    if not items:
        return None

    def key(p):
        return tuple(int(x) for x in re.findall(r"\d+", p.name))

    return sorted(items, key=key)[-1]


class Tools:
    def __init__(self):
        self.java_home = find_java_home()
        self.java = self.java_home / "bin" / "java.exe"
        self.javac = self.java_home / "bin" / "javac.exe"
        self.sdk = find_sdk()
        bt = newest_dir(self.sdk / "build-tools")
        self.bt = bt
        self.aapt2 = bt / "aapt2.exe" if bt else None
        self.apksigner = bt / "apksigner.bat" if bt else None
        plat = newest_dir(self.sdk / "platforms")
        self.android_jar = plat / "android.jar" if plat else None
        self.jars = [REPO / "android" / "libs" / "shizuku" / n
                     for n in ("shizuku-api.jar", "shizuku-provider.jar", "shizuku-aidl.jar")]
        self.cl_env = None
        self.cl = None
        self.base_env = os.environ.copy()
        self.base_env["JAVA_HOME"] = str(self.java_home)
        self.base_env["PATH"] = str(self.java_home / "bin") + os.pathsep + self.base_env.get("PATH", "")

    def msvc_env(self):
        if self.cl_env is not None:
            return self.cl_env
        found = shutil.which("cl.exe")
        if found:
            self.cl = found
            self.cl_env = self.base_env
            return self.cl_env
        vcvars = [
            r"C:\Program Files\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat",
            r"C:\Program Files\Microsoft Visual Studio\2022\Community\VC\Auxiliary\Build\vcvars64.bat",
            r"C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat",
        ]
        for v in vcvars:
            if not Path(v).exists():
                continue
            p = subprocess.run('cmd /c ""%s" >nul 2>&1 && set"' % v,
                               capture_output=True, text=True, errors="replace",
                               env=self.base_env)
            env = self.base_env.copy()
            for line in (p.stdout or "").splitlines():
                if "=" not in line or line.startswith("="):
                    continue
                k, val = line.split("=", 1)
                env[k] = val
            # CreateProcess resolves the exe against the *parent* PATH, not the
            # child env we pass in -- so resolve cl.exe to an absolute path here.
            found = shutil.which("cl.exe", path=env.get("PATH"))
            if found:
                # rc=0 does not mean the environment is usable: when reg.exe is
                # blocked, vcvars still exits 0 and still resolves cl.exe, but
                # INCLUDE never got the Windows SDK's ucrt/um. Insist on ucrt.
                if "ucrt" in (env.get("INCLUDE") or "").lower():
                    self.cl = found
                    self.cl_env = env
                    return env
                break
        # vcvars often fails silently: it shells out to reg.exe to discover the
        # Windows SDK, and an endpoint-security policy that blocks reg.exe leaves
        # INCLUDE without ucrt/um -- cl.exe then dies on C1083 for <stdio.h>.
        # Assemble INCLUDE/LIB from the on-disk layout instead.
        return self.msvc_env_direct()

    def msvc_env_direct(self):
        """Locate MSVC + Windows SDK on disk and build INCLUDE/LIB without vcvars."""
        vs_roots = [
            Path(r"C:\Program Files\Microsoft Visual Studio\18\Community"),
            Path(r"C:\Program Files\Microsoft Visual Studio\2022\Community"),
            Path(r"C:\Program Files\Microsoft Visual Studio\2022\Professional"),
            Path(r"C:\Program Files\Microsoft Visual Studio\2022\Enterprise"),
            Path(r"C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools"),
            Path(r"C:\Program Files\Microsoft Visual Studio\2022\BuildTools"),
        ]
        sdk_roots = [
            Path(r"C:\Program Files (x86)\Windows Kits\10"),
            Path(r"C:\Program Files\Windows Kits\10"),
        ]
        for root in vs_roots:
            msvc = root / "VC" / "Tools" / "MSVC"
            if not msvc.is_dir():
                continue
            vers = sorted([q for q in msvc.iterdir() if q.is_dir()], key=lambda q: q.name)
            for ver in reversed(vers):
                cl = ver / "bin" / "HostX64" / "x64" / "cl.exe"
                if not cl.exists():
                    continue
                inc = [ver / "include"]
                lib = [ver / "lib" / "x64"]
                for sr in sdk_roots:
                    incdir = sr / "Include"
                    if not incdir.is_dir():
                        continue
                    sv = sorted([q for q in incdir.iterdir() if q.is_dir()], key=lambda q: q.name)
                    if not sv:
                        continue
                    sdkv = sv[-1]
                    for d in ("ucrt", "um", "shared", "winrt", "cppwinrt"):
                        cand = sdkv / d
                        if cand.is_dir():
                            inc.append(cand)
                    for d in ("ucrt", "um"):
                        cand = sr / "Lib" / sdkv.name / d / "x64"
                        if cand.is_dir():
                            lib.append(cand)
                env = self.base_env.copy()
                env["INCLUDE"] = os.pathsep.join(str(q) for q in inc)
                env["LIB"] = os.pathsep.join(str(q) for q in lib)
                self.cl = str(cl)
                self.cl_env = env
                return env
        return None


# ---------------------------------------------------------------------------
# process helpers
# ---------------------------------------------------------------------------


def run(cmd, cwd=None, env=None, allow_fail=False, quiet=False, timeout=300):
    cmd = [str(c) for c in cmd]
    try:
        p = subprocess.run(cmd, cwd=str(cwd) if cwd else None, env=env,
                           capture_output=True, text=True, errors="replace",
                           timeout=timeout)
    except subprocess.TimeoutExpired:
        raise RuntimeError("timeout after %ds: %s" % (timeout, " ".join(cmd[:2])))
    out = (p.stdout or "") + (p.stderr or "")
    if p.returncode != 0 and not allow_fail:
        if not quiet:
            for line in out.splitlines()[:40]:
                print("      " + line)
        raise RuntimeError("failed (exit %d): %s" % (p.returncode, " ".join(cmd[:2])))
    return p.returncode, out


def wipe(path):
    if path.exists():
        shutil.rmtree(path, ignore_errors=True)
    path.mkdir(parents=True, exist_ok=True)


def acquire_lock():
    """Refuse to run twice at the same time (both would share %TEMP%\\x176test).
    A lock older than 10 minutes is treated as stale -- a normal run takes ~20 s."""
    for _ in range(2):
        try:
            fd = os.open(str(LOCK), os.O_CREAT | os.O_EXCL | os.O_WRONLY)
            os.write(fd, str(os.getpid()).encode("ascii"))
            os.close(fd)
            return True
        except FileExistsError:
            try:
                age = time.time() - LOCK.stat().st_mtime
            except OSError:
                age = 0
            if age < 600:
                print("another run is in progress (lock: %s, %.0fs old)" % (LOCK, age))
                return False
            try:
                LOCK.unlink()
            except OSError:
                pass
    return False


def release_lock():
    try:
        LOCK.unlink()
    except OSError:
        pass


# ---------------------------------------------------------------------------
# step 1: compile gate
# ---------------------------------------------------------------------------


def step_compile(t, r):
    banner("1/9 compile gate (aapt2 + javac, no APK)")
    wipe(WORK)
    for d in (WORK_GEN, WORK_CLS, WORK_R, WORK_RES, WORK_NATIVE, WORK_APK):
        d.mkdir(parents=True, exist_ok=True)

    res_zip = WORK_RES / "res.zip"
    run([t.aapt2, "compile", "--dir", RES, "-o", res_zip])
    run([t.aapt2, "link", "-o", WORK_RES / "base.apk",
         "-I", t.android_jar, "--manifest", MANIFEST, res_zip,
         "--java", WORK_R, "--min-sdk-version", "26", "--target-sdk-version", "35",
         "--version-code", "1", "--version-name", "0.0.0", "--auto-add-overlay"])

    files = sorted(SRC.rglob("*.java")) + sorted(WORK_R.rglob("*.java")) \
        + sorted((HERE / "src").rglob("*.java"))
    cp = os.pathsep.join([str(t.android_jar)] + [str(j) for j in t.jars])
    argv = [t.javac, "-encoding", "UTF-8", "-source", "17", "-target", "17",
            "-nowarn", "-proc:none", "-classpath", cp, "-d", WORK_CLS] + [str(f) for f in files]
    run(argv)
    r.ok("compile gate: %d java files" % len(files))
    check_constants(r)
    check_resources(r)
    check_matrix_coverage(r)
    check_drawable_states(r)
    check_contract_tool(r)
    check_verified_range(r)
    check_report_backend(r)
    return True


def check_contract_tool(r):
    """调试通道的契约校验器必须自带正反用例，且全部通过。"""
    tool = HERE.parent / "device" / "contract_check.py"
    if not tool.exists():
        r.warn("contract tool: %s missing" % tool)
        return
    code, out = run([sys.executable, str(tool), "selfcheck"], allow_fail=True)
    m = re.search(r"PASS (\d+)\s+FAIL (\d+)", out)
    if code != 0 or not m or m.group(2) != "0":
        r.bad("contract tool selfcheck failed: %s" % (out.strip().splitlines()[-1:] or ""))
    else:
        r.ok("contract tool: %s/%s cases pass" % (m.group(1), m.group(1)))


def check_report_backend(r):
    """Source-level guard: the exported report must carry the real backend path.

    Weak by design (text presence), because buildReport() needs a live Activity.
    The decision table itself is covered by TestMain's backend.* cases.
    """
    src = SRC / "com" / "x176" / "engine" / "MainActivity.java"
    if not src.exists():
        r.warn("report backend: MainActivity.java missing")
        return
    text = src.read_text(encoding="utf-8", errors="replace")
    m = re.search(r"private\s+String\s+buildReport\s*\(\)\s*\{", text)
    if not m:
        r.bad("report backend: buildReport() not found (report format may have moved)")
        return
    end = text.find("\n    }", m.end())
    body = text[m.end(): end if end > 0 else m.end() + 4000]
    need = ["BackendPolicy.reportLine", "ScriptManager.backendCode",
            "ScriptManager.requestedBackend", "ScriptManager.backendFallback",
            "ScriptManager.backendReason"]
    missing = [n for n in need if n not in body]
    if missing:
        r.bad("report backend: buildReport() lost %s (silent downgrade risk)"
              % ", ".join(missing))
    else:
        r.ok("report backend: buildReport() carries backend/requested/fallback/reason")


def check_verified_range(r):
    """Only the shape of verified_range.json. A pass never implies device proof."""
    tool = HERE.parent / "device" / "verified_range_check.py"
    data = HERE.parent / "device" / "verified_range.json"
    if not tool.exists() or not data.exists():
        r.warn("verified_range: validator or data file missing")
        return
    code, out = run([sys.executable, str(tool)], allow_fail=True)
    if code != 0:
        tail = " | ".join([x for x in out.strip().splitlines() if x.strip()][-3:])
        r.bad("verified_range: format check failed -> %s" % tail)
        return
    m = re.search(r"format ok, (\d+) entries \(([^)]*)\)", out)
    if m:
        r.prov["verified_range"] = "%s entries (%s)" % (m.group(1), m.group(2))
        r.ok("verified_range: format ok, %s entrie(s) [%s]; evidence not judged"
             % (m.group(1), m.group(2)))
    else:
        r.ok("verified_range: format ok (evidence not judged)")


def _extra_args(text, start):
    """Number of arguments after the first one in the call whose paren is the
    nearest '(' before `start`."""
    j = text.find("(", start)
    if j < 0:
        return 0
    depth = 0
    commas = 0
    in_str = False
    esc = False
    k = j
    while k < len(text):
        c = text[k]
        if in_str:
            if esc:
                esc = False
            elif c == "\\":
                esc = True
            elif c == '"':
                in_str = False
        else:
            if c == '"':
                in_str = True
            elif c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
                if depth == 0:
                    return commas
            elif c == "," and depth == 1:
                commas += 1
        k += 1
    return commas


def check_resources(r):
    """Every res/*.xml must be well-formed UTF-8; format strings must match call sites."""
    bad = 0
    for f in sorted(list(RES.rglob("*.xml")) + [MANIFEST]):
        raw = f.read_bytes()
        try:
            raw.decode("utf-8")
        except UnicodeDecodeError:
            r.bad("%s: not valid UTF-8" % f.name)
            bad += 1
            continue
        try:
            ET.fromstring(raw)
        except ET.ParseError as e:
            r.bad("%s: malformed XML (%s)" % (f.name, e))
            bad += 1
    if bad == 0:
        r.ok("resources: %d XML files well-formed UTF-8"
             % len(list(RES.rglob("*.xml")) + [MANIFEST]))

    strings_xml = RES / "values" / "strings.xml"
    if not strings_xml.exists():
        return
    try:
        root = ET.fromstring(strings_xml.read_bytes())
    except ET.ParseError:
        return
    spec = {}
    for node in root:
        text = "".join(node.itertext())
        pos = [int(m.group(1)) for m in re.finditer(r"%(\d+)\$[sd]", text)]
        plain = len(re.findall(r"%(?!%)[sd]", text))
        spec[node.get("name")] = max(pos) if pos else plain

    sources = []
    for f in SRC.rglob("*.java"):
        sources.append((f, f.read_text(encoding="utf-8", errors="replace")))
    missing = []
    for f, text in sources:
        for m in re.finditer(r'getString\(\s*R\.string\.(\w+)', text):
            name = m.group(1)
            need = spec.get(name)
            if need is None:
                continue
            have = _extra_args(text, m.start())
            if have < need:
                line = text.count("\n", 0, m.start()) + 1
                missing.append("%s:%d %s needs %d got %d" % (f.name, line, name, need, have))
    if missing:
        for msg in missing[:5]:
            r.bad("resource format: " + msg)
    else:
        r.ok("resource format: all getString() call sites supply their arguments")


def check_drawable_states(r):
    """A custom <drawable class=...> nested inside another drawable (ripple / layer-list /
    selector / inset) must implement getConstantState().

    LayerDrawable's copy constructor clones a child only when its ConstantState is
    non-null; otherwise every host shares one instance, and the last view to lay out
    owns its bounds -- the glass-card background then draws at another view's height."""
    classes = {}
    for f in RES.rglob("*.xml"):
        try:
            text = f.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        m = re.search(r'class="([\w.]+)"', text)
        if m:
            classes[f.stem] = m.group(1)
    if not classes:
        r.ok("drawable state: no custom <drawable class=...> resources")
        return

    containers = ("<ripple", "<layer-list", "<selector", "<inset")
    nested = set()
    for f in RES.rglob("*.xml"):
        try:
            text = f.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        if not any(tag in text for tag in containers):
            continue
        for m in re.finditer(r'@drawable/(\w+)', text):
            if m.group(1) in classes:
                nested.add(m.group(1))
    if not nested:
        r.ok("drawable state: %d custom drawable(s), none nested in a container" % len(classes))
        return

    bad = []
    for name in sorted(nested):
        cls = classes[name]
        java = SRC / (cls.replace(".", "/") + ".java")
        text = java.read_text(encoding="utf-8", errors="replace") if java.exists() else ""
        if not re.search(r'\bgetConstantState\s*\(\s*\)', text):
            bad.append("%s (%s) is nested but has no getConstantState()" % (name, cls))
    if bad:
        for msg in bad:
            r.bad("drawable state: " + msg)
    else:
        r.ok("drawable state: %d nested custom drawable(s) expose ConstantState" % len(nested))


def check_matrix_coverage(r):
    """PLAN.md 硬规则 #3: 改了 UI / 行为却不同步 CONTROL_MATRIX.md, 门禁不过就是红。"""
    tool = HERE.parent / "device" / "coverage_check.py"
    if not tool.exists():
        r.warn("control matrix: coverage_check.py missing (PLAN.md rule 3 unchecked)")
        return
    code, out = run([sys.executable, str(tool)], allow_fail=True)
    if code != 0:
        tail = " | ".join([x for x in out.strip().splitlines() if x.strip()][-3:])
        r.bad("control matrix: coverage gate failed -> %s" % tail)
        return
    ids = re.search(r"interactive ids\s*:\s*(\d+)", out)
    views = re.search(r"custom views\s*:\s*(\d+)", out)
    prefs = re.search(r"prefs keys\s*:\s*(\d+)", out)
    r.ok("control matrix: %s ids / %s views / %s prefs covered"
         % (ids.group(1) if ids else "?",
            views.group(1) if views else "?",
            prefs.group(1) if prefs else "?"))


def check_constants(r):
    """The memory-array size is duplicated across the app; drift here silently
    invalidates cached products and changes DSP behaviour."""
    values = {}
    for f in SRC.rglob("*.java"):
        text = f.read_text(encoding="utf-8", errors="replace")
        for m in re.finditer(r"MEM_SIZE\s*=\s*(\d+)", text):
            values.setdefault(int(m.group(1)), set()).add(f.name)
        for m in re.finditer(r"translateLib(?:Fast)?\([^,;]+,\s*(\d+)\)", text):
            values.setdefault(int(m.group(1)), set()).add(f.name)
    if not values:
        r.warn("MEM_SIZE: no constants found")
        return
    if len(values) == 1:
        r.ok("MEM_SIZE consistent across sources (%d)" % next(iter(values)))
    else:
        r.bad("MEM_SIZE mismatch: %s"
              % {k: sorted(v) for k, v in sorted(values.items())})


# ---------------------------------------------------------------------------
# step 2: jvm tests
# ---------------------------------------------------------------------------


def step_jvm(t, r, perf):
    banner("2/9 JVM tests (transpiler / params / ring / store / fuzz)")
    # android.jar is only on the runtime classpath so package-private classes that
    # merely *declare* android types (ScriptStore) can load; no stub is ever called.
    cp = str(WORK_CLS) + os.pathsep + str(t.android_jar)
    code, out = run([t.java, "-Xmx512m", "-cp", cp, "com.x176.engine.TestMain",
                     PROJECT_EEL, WORK_GEN], allow_fail=True)
    tests = 0
    failed = 0
    for line in out.splitlines():
        m = re.match(r"^TEST\|([^|]+)\|(PASS|FAIL)\|(.*)$", line)
        if m:
            tests += 1
            if m.group(2) == "PASS":
                r.ok("%s  (%s)" % (m.group(1), m.group(3)))
            else:
                failed += 1
                r.bad("%s  (%s)" % (m.group(1), m.group(3)))
            continue
        m = re.match(r"^PERF\|([^|]+)\|(.+)$", line)
        if m:
            perf[m.group(1)] = m.group(2)
    if tests == 0:
        r.bad("TestMain produced no test results")
        for line in out.splitlines()[:40]:
            print("      " + line)
    else:
        print("    %d checks, %d failed" % (tests, failed))

    # cross-process determinism: a second JVM must emit byte-identical C.
    # IdentityHashMap ordering (the bug found on 2026-10-30) only shows up
    # across processes, because identity hashes differ per run.
    fast_c = WORK_GEN / "fast.c"
    second = WORK_GEN / "fast_2nd.c"
    code2, _ = run([t.java, "-cp", WORK_CLS, "com.x176.engine.TestMain",
                    "--transpile", PROJECT_EEL, second], allow_fail=True)
    if code2 == 0 and fast_c.exists() and second.exists():
        if fast_c.read_bytes() == second.read_bytes():
            r.ok("transpiler.cross_process  (two JVMs byte-identical, %d B)"
                 % fast_c.stat().st_size)
        else:
            r.bad("transpiler.cross_process: generated C differs between JVMs")
    else:
        r.warn("transpiler.cross_process: second JVM failed")
    return fast_c.exists()


# ---------------------------------------------------------------------------
# step 3: native golden (bit-exact replay)
# ---------------------------------------------------------------------------


def step_native(t, r, perf):
    banner("3/9 native golden (MSVC, same C the device compiles)")
    env = t.msvc_env()
    if env is None:
        r.skip("MSVC (cl.exe) not found")
        return []
    harness = HERE / "native" / "harness.c"
    cwd = WORK_NATIVE
    run([t.cl, "/nologo", "/c", "/utf-8", "/O2", "/std:c11", "/W3",
         "/D_CRT_SECURE_NO_WARNINGS", harness, "/Foharness.obj"], cwd=cwd, env=env)

    report = []
    # follow what SelfTest.java actually uses, so the two never drift apart
    frames, block = 16384, 256
    st_src = SRC / "com" / "x176" / "engine" / "SelfTest.java"
    if st_src.exists():
        st_text = st_src.read_text(encoding="utf-8", errors="replace")
        m = re.search(r"FRAMES\s*=\s*(\d+)", st_text)
        if m:
            frames = int(m.group(1))
        m = re.search(r"BLOCK\s*=\s*(\d+)", st_text)
        if m:
            block = int(m.group(1))
    if frames % block != 0:
        r.bad("SelfTest FRAMES=%d is not a multiple of BLOCK=%d" % (frames, block))
        frames = 16384
        block = 256
    for mode in ("fast", "safe"):
        src = WORK_GEN / (mode + ".c")
        obj = "core_%s.obj" % mode
        exe = "x176_%s.exe" % mode
        t0 = time.time()
        run([t.cl, "/nologo", "/c", "/utf-8", "/O2", "/std:c11", "/W3",
             "/D_CRT_SECURE_NO_WARNINGS", src, "/Fo" + obj], cwd=cwd, env=env)
        cc_ms = int((time.time() - t0) * 1000)
        run([t.cl, "/nologo", "harness.obj", obj, "/Fe" + exe], cwd=cwd, env=env)

        pcm = WORK_GEN / (mode + ".pcm")
        code, out = run([cwd / exe, str(frames), pcm, str(block), "245760"],
                        cwd=cwd, env=env, allow_fail=True)
        vals = {}
        for line in out.splitlines():
            m = re.match(r"^([A-Z_]+)\|(.*)$", line)
            if m:
                vals[m.group(1)] = m.group(2)

        perf["c_compile_ms_" + mode] = cc_ms
        if "PERF_US_PER_SAMPLE" in vals:
            # 这台机器上常有并行构建，单次测量会被抢占（实测 0.33 → 1.31）。
            # 取 3 次里最快的一次：真回归会稳定偏慢，负载尖峰不会每次都命中。
            best = float(vals["PERF_US_PER_SAMPLE"])
            for _ in range(2):
                code2, out2 = run([cwd / exe, "16384", "nul", str(block), "245760"],
                                  cwd=cwd, env=env, allow_fail=True)
                m2 = re.search(r"^PERF_US_PER_SAMPLE\|([\d.]+)$", out2, re.M)
                if m2:
                    best = min(best, float(m2.group(1)))
            perf["us_per_sample_" + mode] = "%.4f" % best

        got_hash = vals.get("HASH", "?")
        fault = vals.get("FAULT", "?")
        head = vals.get("HEAD", "")
        peak = _f(vals.get("PEAK"))
        rms = _f(vals.get("RMS"))

        if code != 0:
            r.bad("native %s: crashed (exit %d)" % (mode, code))
        elif got_hash.lower() == EXPECT_HASH.lower() and fault == "0":
            r.ok("native %s: hash=%s fault=0  (%d ms compile, %s us/sample)"
                 % (mode, got_hash, cc_ms, perf.get("us_per_sample_" + mode, "?")))
        elif head == EXPECT_HEAD:
            r.warn("native %s: hash=%s (head matches; libm differs from bionic)"
                   % (mode, got_hash))
        else:
            r.bad("native %s: hash=%s fault=%s head mismatch" % (mode, got_hash, fault))
            print("      got head: " + head)

        if peak is not None and abs(peak - EXPECT_PEAK) > 1e-6:
            r.bad("native %s: peak %.9f != %.9f" % (mode, peak, EXPECT_PEAK))
        if rms is not None and abs(rms - EXPECT_RMS) > 1e-6:
            r.bad("native %s: rms %.9f != %.9f" % (mode, rms, EXPECT_RMS))

        report.append({"mode": mode, "hash": got_hash, "fault": fault,
                       "peak": vals.get("PEAK"), "rms": vals.get("RMS"),
                       "us": vals.get("PERF_US_PER_SAMPLE"), "cc_ms": cc_ms})
        print("      version=%s peak=%s rms=%s" % (vals.get("VERSION"), vals.get("PEAK"), vals.get("RMS")))

    # ---- input-condition matrix (fast build): silence / DC / impulse / square / +-1 LSB
    fast_exe = cwd / "x176_fast.exe"
    ig_path = HERE / "input_goldens.json"
    ig = {}
    if ig_path.exists():
        try:
            ig = json.loads(ig_path.read_text(encoding="utf-8"))
        except ValueError:
            pass
    rec = {}
    labels = {1: "silence", 2: "dc_full", 3: "impulse", 4: "square", 5: "lsb_antiphase"}
    for im, label in labels.items():
        rcode, out = run([fast_exe, str(frames), "nul", str(block), "0", str(im)],
                         cwd=cwd, env=env, allow_fail=True)
        vals = {}
        for line in out.splitlines():
            m = re.match(r"^([A-Z_]+)\|(.*)$", line)
            if m:
                vals[m.group(1)] = m.group(2)
        if rcode != 0 or vals.get("FAULT") != "0":
            r.bad("input %s: run failed (exit %s fault %s)"
                  % (label, rcode, vals.get("FAULT")))
            continue
        nf = int(vals.get("NONFINITE", "0") or 0)
        if nf:
            r.warn("input %s: %d non-finite samples before clamp" % (label, nf))
        h = vals.get("HASH", "?")
        rec[str(im)] = h
        if str(im) in ig and ig[str(im)].lower() == h.lower():
            r.ok("input %s: %s (golden match)" % (label, h))
        elif str(im) not in ig:
            r.ok("input %s: %s (golden recorded)" % (label, h))
        else:
            r.bad("input %s: %s != golden %s" % (label, h, ig[str(im)]))
    merged = dict(ig)
    merged.update(rec)
    if merged != ig:
        ig_path.write_text(json.dumps(merged, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    # ---- 30 s continuous run: state must not drift into fault / non-finite
    rcode, out = run([fast_exe, "1440000", "nul", "256", "0", "0"],
                     cwd=cwd, env=env, allow_fail=True, timeout=180)
    lv = {}
    for line in out.splitlines():
        m = re.match(r"^([A-Z_]+)\|(.*)$", line)
        if m:
            lv[m.group(1)] = m.group(2)
    if rcode != 0:
        r.bad("long run: crashed (exit %s)" % rcode)
    elif lv.get("FAULT") != "0":
        r.bad("long run: fault=%s after 30 s" % lv.get("FAULT"))
    elif int(lv.get("NONFINITE", "0") or 0) != 0:
        r.bad("long run: %s non-finite samples after 30 s" % lv.get("NONFINITE"))
    else:
        r.ok("long run: 30 s continuous, fault=0, all finite (%.0f ms)" % float(lv.get("MS_TOTAL", "0")))

    # ---- SelfTest.java expected values must describe THIS build
    st = SRC / "com" / "x176" / "engine" / "SelfTest.java"
    if st.exists() and report:
        text = st.read_text(encoding="utf-8", errors="replace")
        got = report[0]["hash"].lower().replace("0x", "")
        m = re.search(r"EXPECT_HASH\s*=\s*0x([0-9A-Fa-f]+)L", text)
        if not m:
            r.warn("SelfTest: EXPECT_HASH not found")
        elif m.group(1).lower() == got:
            r.ok("SelfTest.EXPECT_HASH matches this build (%s)" % report[0]["hash"])
        else:
            r.bad("SelfTest.EXPECT_HASH=0x%s != build 0x%s (device self-test would fail)"
                  % (m.group(1).upper(), got.upper()))
        for name, key in (("EXPECT_PEAK", "peak"), ("EXPECT_RMS", "rms")):
            mm = re.search(name + r"\s*=\s*([0-9.]+)", text)
            if not mm:
                continue
            want = float(mm.group(1))
            have = float(report[0][key])
            if abs(want - have) <= 1e-9:
                r.ok("SelfTest.%s matches (%.9f)" % (name, have))
            else:
                r.bad("SelfTest.%s=%.9f != build %.9f" % (name, want, have))

    return report


def _f(s):
    try:
        return float(s)
    except (TypeError, ValueError):
        return None


# ---------------------------------------------------------------------------
# step 4: semantic fixtures (small EEL2 cases, fast vs safe vs frozen golden)
# ---------------------------------------------------------------------------


def step_fixtures(t, r, perf):
    banner("4/9 semantic fixtures (small EEL2 cases, fast vs safe vs golden)")
    fx_dir = HERE / "fixtures"
    out_dir = WORK / "fixtures"
    out_dir.mkdir(parents=True, exist_ok=True)
    env = t.msvc_env()
    if env is None:
        r.skip("MSVC not found, fixtures cannot be executed")
        return

    code, text = run([t.java, "-cp", WORK_CLS, "com.x176.engine.TestMain",
                      "--fixtures", fx_dir, out_dir], allow_fail=True)
    names = []
    seen = 0
    for line in text.splitlines():
        m = re.match(r"^FIXTURE\|([^|]+)\|(ok|expect-error|error)\|(.*)$", line)
        if not m:
            continue
        seen += 1
        if m.group(2) == "ok":
            names.append(m.group(1))
        elif m.group(2) == "expect-error":
            r.ok("fixture %s: rejected as expected (%s)" % (m.group(1), m.group(3)))
        else:
            r.bad("fixture %s: %s" % (m.group(1), m.group(3)))
    if seen == 0:
        r.bad("fixtures: nothing was translated")
        return

    golden_path = fx_dir / "goldens.json"
    golden = {}
    if golden_path.exists():
        try:
            golden = json.loads(golden_path.read_text(encoding="utf-8"))
        except ValueError:
            r.warn("fixtures/goldens.json is not valid JSON, ignoring it")

    cwd = WORK_NATIVE
    recorded = {}
    for name in names:
        hashes = []
        failed = False
        for mode in ("fast", "safe"):
            cfile = out_dir / ("%s.%s.c" % (name, mode))
            obj = "%s_%s.obj" % (name, mode)
            exe = "%s_%s.exe" % (name, mode)
            run([t.cl, "/nologo", "/c", "/utf-8", "/O2", "/std:c11", "/W3",
                 "/D_CRT_SECURE_NO_WARNINGS", cfile, "/Fo" + obj], cwd=cwd, env=env)
            run([t.cl, "/nologo", "harness.obj", obj, "/Fe" + exe], cwd=cwd, env=env)
            rcode, out = run([cwd / exe, "4096", "nul", "256"],
                             cwd=cwd, env=env, allow_fail=True)
            vals = {}
            for line in out.splitlines():
                m = re.match(r"^([A-Z_]+)\|(.*)$", line)
                if m:
                    vals[m.group(1)] = m.group(2)
            if rcode != 0 or vals.get("FAULT") != "0":
                r.bad("fixture %s/%s: run failed (exit %s, fault %s)"
                      % (name, mode, rcode, vals.get("FAULT")))
                failed = True
                break
            hashes.append(vals.get("HASH", "?"))
        if failed:
            continue
        if hashes[0] != hashes[1]:
            r.bad("fixture %s: fast %s != safe %s" % (name, hashes[0], hashes[1]))
            continue
        recorded[name] = hashes[0]
        if name not in golden:
            r.ok("fixture %s: %s (fast==safe, golden recorded)" % (name, hashes[0]))
        elif str(golden[name]).lower() == hashes[0].lower():
            r.ok("fixture %s: %s (fast==safe, golden match)" % (name, hashes[0]))
        else:
            r.bad("fixture %s: hash %s != golden %s" % (name, hashes[0], golden[name]))

    merged = dict(golden)
    merged.update(recorded)
    if merged != golden:
        golden_path.write_text(json.dumps(merged, indent=2, sort_keys=True) + "\n",
                               encoding="utf-8")


# ---------------------------------------------------------------------------
# step 6: reference cross-check (independent Python EEL2 interpreter)
# ---------------------------------------------------------------------------


def step_reference(t, r, perf):
    banner("6/9 reference cross-check (independent Python EEL2 interpreter)")
    try:
        import numpy as np
    except ImportError:
        r.skip("numpy not installed, reference interpreter unavailable")
        return
    sys.path.insert(0, str(REPO / "tools"))
    try:
        import x176_eel_tools as refmod
    except Exception as e:                                   # noqa: BLE001
        r.skip("x176_eel_tools unavailable: %s" % e)
        return

    exe = WORK_NATIVE / "x176_fast.exe"
    if not exe.exists():
        r.skip("x176_fast.exe missing")
        return

    frames, block = _selftest_shape()
    pcm_path = WORK_GEN / "ref_cmp.pcm"
    code, out = run([exe, str(frames), pcm_path, str(block), "0"], allow_fail=True)
    if code != 0:
        r.bad("reference: C harness failed (exit %d)" % code)
        return
    c_pcm = np.frombuffer(pcm_path.read_bytes(), dtype="<i2").astype(np.int64)

    sl, sr = 176, 177
    L = np.empty(frames)
    R = np.empty(frames)
    for i in range(frames):
        sl = (sl * 1103515245 + 12345) & 0xFFFFFFFF
        sr = (sr * 1103515245 + 12345) & 0xFFFFFFFF
        L[i] = ((((sl >> 16) & 0xFFFF) - 32768) >> 3) / 32768.0
        R[i] = ((((sr >> 16) & 0xFFFF) - 32768) >> 3) / 32768.0

    try:
        project = refmod.Project(str(PROJECT_EEL))
        oL, oR = project.run(L, R)
    except Exception as e:                                   # noqa: BLE001
        r.bad("reference interpreter raised: %s" % e)
        return

    def quant(a):
        return np.trunc(np.clip(a * 32768.0, -32768.0, 32767.0)).astype(np.int64)

    expected = np.empty(frames * 2, dtype=np.int64)
    expected[0::2] = quant(oL)
    expected[1::2] = quant(oR)

    if len(c_pcm) != len(expected):
        r.bad("reference: length %d != %d" % (len(c_pcm), len(expected)))
        return
    diff = np.nonzero(expected != c_pcm)[0]
    if len(diff):
        i = int(diff[0])
        r.bad("reference: %d/%d samples differ (first at %d: ref=%d c=%d, max %d)"
              % (len(diff), len(c_pcm), i, int(expected[i]), int(c_pcm[i]),
                 int(np.max(np.abs(expected - c_pcm)))))
        return

    h = 0xCBF29CE484222325
    for v in c_pcm:
        h ^= int(v) & 0xFFFF
        h = (h * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    got = "0x%016X" % h
    if got.lower() == EXPECT_HASH.lower():
        r.ok("reference: %d samples identical to the C build, hash=%s"
             % (len(c_pcm), got))


def _selftest_shape():
    frames, block = 16384, 256
    st = SRC / "com" / "x176" / "engine" / "SelfTest.java"
    if st.exists():
        text = st.read_text(encoding="utf-8", errors="replace")
        m = re.search(r"FRAMES\s*=\s*(\d+)", text)
        if m:
            frames = int(m.group(1))
        m = re.search(r"BLOCK\s*=\s*(\d+)", text)
        if m:
            block = int(m.group(1))
    if frames % block:
        return 16384, 256
    return frames, block


# ---------------------------------------------------------------------------
# step 5: expression differential (random arithmetic, exact IEEE comparison)
# ---------------------------------------------------------------------------


def step_exprdiff(t, r):
    banner("5/9 expression differential (random arithmetic vs exact IEEE)")
    env = t.msvc_env()
    if env is None:
        r.skip("MSVC not found")
        return
    if not (WORK_CLS / "com" / "x176" / "engine" / "TestMain.class").exists():
        r.skip("TestMain classes missing")
        return

    rnd = random.Random(176)
    atoms = ["0.1", "0.2", "0.5", "0.25", "1.5", "3.0", "0.7", "2.25", "a", "m"]

    def gen(depth):
        if depth <= 0 or rnd.random() < 0.35:
            return rnd.choice(atoms)
        if rnd.random() < 0.2:
            # divisor is a nonzero literal: C and Python then agree bit for bit
            return "(%s / %s)" % (gen(depth - 1), rnd.choice(["0.5", "2.0", "0.25", "4.0", "0.125"]))
        return "(%s %s %s)" % (gen(depth - 1), rnd.choice(["+", "-", "*", "*"]), gen(depth - 1))

    exprs = [gen(3) for _ in range(40)]
    a_val, m_val = 0.7, 1.234
    expected = [eval(e, {"__builtins__": {}}, {"a": a_val, "m": m_val}) for e in exprs]
    # `m` is only an oracle name: in the EEL2 script it must be the real memory read
    emitted = [e.replace("m", "M[100]") for e in exprs]

    lines = ["@init", "a = 0.7;", "M[100] = 1.234;"]
    for i, e in enumerate(emitted):
        lines.append("M[%d] = %s;" % (i, e))
    lines += ["@sample", "spl0 = 0.0;", "spl1 = 0.0;", ""]
    script = "\n".join(lines)

    eel = WORK / "exprdiff.eel"
    cfile = WORK / "exprdiff.c"
    eel.write_text(script, encoding="utf-8")
    code, out = run([t.java, "-cp", WORK_CLS, "com.x176.engine.TestMain",
                     "--transpile", eel, cfile], allow_fail=True)
    if code != 0 or not cfile.exists():
        r.bad("exprdiff: transpile failed")
        return

    cwd = WORK_NATIVE
    run([t.cl, "/nologo", "/c", "/utf-8", "/O2", "/std:c11", "/W3",
         "/D_CRT_SECURE_NO_WARNINGS", cfile, "/Foexprdiff.obj"], cwd=cwd, env=env)
    run([t.cl, "/nologo", "harness.obj", "exprdiff.obj", "/Feexprdiff.exe"], cwd=cwd, env=env)
    rcode, out = run([cwd / "exprdiff.exe", "256", "nul", "256", "0", "0", str(len(exprs))],
                     cwd=cwd, env=env, allow_fail=True)

    vals = {}
    for line in out.splitlines():
        m = re.match(r"^([A-Z_]+)\|(.*)$", line)
        if m:
            vals[m.group(1)] = m.group(2)
    if rcode != 0 or "MEM" not in vals:
        r.bad("exprdiff: run failed (exit %s)" % rcode)
        return
    if vals.get("FAULT") != "0":
        r.bad("exprdiff: fault=%s" % vals.get("FAULT"))

    got = [float(x) for x in vals["MEM"].split(",")]
    bad = []
    for i, (e, want) in enumerate(zip(exprs, expected)):
        if i >= len(got):
            bad.append((i, e, want, None))
            continue
        if got[i] != want:
            bad.append((i, e, want, got[i]))
    if bad:
        r.bad("exprdiff: %d/%d mismatched" % (len(bad), len(exprs)))
        for i, e, want, have in bad[:3]:
            print("      M[%d] %s  want=%.17g got=%s" % (i, e, want, have))
    else:
        r.ok("exprdiff: %d/%d exact (fold / CSE / propagation keep IEEE semantics)"
             % (len(exprs), len(exprs)))


# ---------------------------------------------------------------------------
# step 7: native ABI (pure-python ELF .dynsym reader)
# ---------------------------------------------------------------------------


def elf_info(path):
    data = path.read_bytes()
    if data[:4] != b"\x7fELF":
        raise ValueError("not ELF")
    bits = data[4]
    machine = struct.unpack_from("<H", data, 18)[0]
    if bits != 2:
        raise ValueError("not ELF64")
    shoff = struct.unpack_from("<Q", data, 0x28)[0]
    shentsize = struct.unpack_from("<H", data, 0x3A)[0]
    shnum = struct.unpack_from("<H", data, 0x3C)[0]
    secs = []
    for i in range(shnum):
        off = shoff + i * shentsize
        name, typ, flags, addr, offset, size, link, info, align, entsize = \
            struct.unpack_from("<IIQQQQIIQQ", data, off)
        secs.append({"type": typ, "offset": offset, "size": size, "link": link})
    syms = set()
    for s in secs:
        if s["type"] != 11:          # SHT_DYNSYM
            continue
        strtab = secs[s["link"]]
        count = s["size"] // 24
        for k in range(count):
            st_name, st_info, st_other, st_shndx, st_value, st_size = \
                struct.unpack_from("<IBBHQQ", data, s["offset"] + k * 24)
            if st_shndx == 0:
                continue
            start = strtab["offset"] + st_name
            end = data.index(b"\x00", start)
            name = data[start:end].decode("utf-8", "replace")
            if name:
                syms.add(name)
    return bits, machine, syms


# libc entry points that must never be exported by a DSP library
FORBIDDEN_EXPORTS = {
    "system", "popen", "execve", "execl", "execlp", "execvp", "fork", "vfork",
    "ptrace", "dlopen", "dlsym", "setuid", "setgid",
}


def latest_apk():
    if not APK_DIR.is_dir():
        return None
    apks = sorted(APK_DIR.glob("x176-x*.apk"), key=lambda p: p.stat().st_mtime)
    return apks[-1] if apks else None


# ---------------------------------------------------------------------------
# debug build: the only path the device-side CLI can use
# ---------------------------------------------------------------------------
DEV_REQUIRED = [
    ("Lcom/x176/engine/DevChannel;", "DevChannel"),
    ("Lcom/x176/engine/Probes;", "Probes"),
    ("cmd.jsonl", "cmd.jsonl"),
    ("resp.jsonl", "resp.jsonl"),
    ("events.jsonl", "events.jsonl"),
]


def latest_dev_apk():
    if not APK_DIR.is_dir():
        return None
    apks = sorted(APK_DIR.glob("x176-dev-x*.apk"), key=lambda p: p.stat().st_mtime)
    return apks[-1] if apks else None


def apk_badging(tools, apk):
    if tools.aapt2 is None or apk is None:
        return (None, None)
    code, out = run([tools.aapt2, "dump", "badging", apk], allow_fail=True)
    if code != 0:
        return (None, None)
    code_m = re.search(r"versionCode='(\d+)'", out)
    name_m = re.search(r"versionName='([^']+)'", out)
    return (code_m.group(1) if code_m else None,
            name_m.group(1) if name_m else None)


def _dex_blob(apk):
    with zipfile.ZipFile(apk) as z:
        return b"".join(z.read(n) for n in z.namelist() if n.endswith(".dex"))


def check_dev_apk(tools, r, release):
    """调试包是设备侧唯一入口：缺了它，probe/param/state 全部无从谈起。

    release 侧只要求「没有」，这里要求 dev 侧「有」，两边合起来才算通道真的生效。
    """
    dev = latest_dev_apk()
    if dev is None:
        r.warn("dev APK: none in out/ — device-side CLI cannot run")
        return
    try:
        data = _dex_blob(dev)
    except (zipfile.BadZipFile, KeyError, OSError) as e:
        r.bad("dev APK %s: unreadable (%s)" % (dev.name, e))
        return
    missing = [label for token, label in DEV_REQUIRED if token.encode("ascii") not in data]
    if missing:
        r.bad("dev APK %s: missing %s (CLI commands would be silently ignored)"
              % (dev.name, ", ".join(missing)))
    else:
        r.ok("dev APK: %s carries the full debug channel (%d classes/keys)"
             % (dev.name, len(DEV_REQUIRED)))

    dv = apk_badging(tools, dev)
    rv = apk_badging(tools, release)
    # 变体后缀不代表版本差异：dev 带 -dev，带 LLVM 的 release 带 -llvm（r63 起）。
    # 先剥掉后缀再比，versionCode 必须完全一致。
    STRIP = r"-(?:dev|llvm)$"
    dv_norm = (dv[0], re.sub(STRIP, "", dv[1] or "", flags=re.I))
    rv_norm = (rv[0], re.sub(STRIP, "", rv[1] or "", flags=re.I))
    if dv[0] and dv_norm == rv_norm:
        r.ok("dev APK: version %s(%s) matches release" % (dv[1], dv[0]))
    elif dv[0] and rv[0]:
        r.bad("dev APK: version %s(%s) != release %s(%s)"
              % (dv[1], dv[0], rv[1], rv[0]))
    else:
        r.warn("dev APK: badging unreadable, version not compared")

    newest = 0.0
    for pattern, root in (("*.java", SRC), ("*.java", SRC_DEBUG),
                          ("*.cpp", NATIVE_DIR), ("*.c", NATIVE_DIR)):
        for p in root.rglob(pattern):
            newest = max(newest, p.stat().st_mtime)
    if dev.stat().st_mtime < newest:
        r.warn("dev APK %s is older than the newest source" % dev.name)


def check_apk_freshness(r, apk):
    """ABI/security describe the packaged build, which may lag the working tree."""
    if apk is None:
        return
    newest = 0.0
    for pattern, root in (("*.java", SRC), ("*.cpp", NATIVE_DIR), ("*.c", NATIVE_DIR)):
        for p in root.rglob(pattern):
            newest = max(newest, p.stat().st_mtime)
    build_script = REPO / "android" / "build_m2.ps1"
    if build_script.exists():
        newest = max(newest, build_script.stat().st_mtime)
    if apk.stat().st_mtime < newest:
        r.warn("APK %s is older than the newest source; ABI/security describe the "
               "packaged build, not the working tree" % apk.name)


# ---------------------------------------------------------------------------
# provenance: artifact <-> version <-> changelog
# ---------------------------------------------------------------------------
def _sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _changelog_tags(text):
    """Tags declared by `## x<ver>[rN][/rN] ...` headings, lower-cased."""
    tags = set()
    for line in text.splitlines():
        m = re.match(r"^##\s+(x[0-9][^\s\u2014,\uff0c]*)", line)
        if not m:
            continue
        parts = m.group(1).split("/")
        prefix = re.sub(r"r\d+$", "", parts[0])
        tags.add(parts[0].lower())
        for p in parts[1:]:
            tags.add((prefix + p).lower() if re.match(r"^r\d+$", p) else p.lower())
    return tags


def _read_inner_build_info(apk):
    try:
        with zipfile.ZipFile(apk) as z:
            return json.loads(z.read("assets/build_info.json").decode("utf-8"))
    except (KeyError, zipfile.BadZipFile, OSError, ValueError):
        return None


def check_provenance(r, apk, tools, strict):
    """Record consistency + metadata consistency.

    Format/shape correctness only proves the files agree. It does NOT prove the
    capability was verified on a device -- see tools/device/verified_range.json.
    """
    banner("9/9 provenance (record + metadata)")
    if apk is None:
        r.warn("provenance: no release APK in out/, records not checked")
        return

    code, name = apk_badging(tools, apk)
    if not name:
        m = re.match(r"x176-x(.+)\.apk$", apk.name)
        name = m.group(1) if m else apk.stem
    tag = "x" + re.sub(r"-(?:dev|llvm)$", "", name, flags=re.I)

    changelog = REPO / "CHANGELOG.md"
    present = False
    if changelog.exists():
        present = tag.lower() in _changelog_tags(
            changelog.read_text(encoding="utf-8", errors="replace"))
    if present:
        r.prov["changelog"] = tag
        r.ok("record: %s has a CHANGELOG section" % tag)
    elif strict:
        r.bad("record: %s has no CHANGELOG section (strict mode)" % tag)
    else:
        r.warn("record: %s has no CHANGELOG section (observation mode; "
               "--strict-changelog makes this FAIL)" % tag)

    side = Path(str(apk) + ".build.json")
    if not side.exists():
        r.warn("metadata: %s missing (built before provenance existed; rebuild to generate)"
               % side.name)
        return
    try:
        meta = json.loads(side.read_text(encoding="utf-8"))
    except ValueError as e:
        r.bad("metadata: %s is not valid JSON (%s)" % (side.name, e))
        return

    actual_sha = _sha256_file(apk)
    problems = []
    m_apk = meta.get("apk") or {}
    got_sha = str(m_apk.get("sha256") or "").lower()
    if got_sha != actual_sha:
        problems.append("sha256 sidecar=%s actual=%s"
                        % (got_sha[:16] + "..." if got_sha else "null", actual_sha[:16] + "..."))
    if m_apk.get("bytes") != apk.stat().st_size:
        problems.append("bytes sidecar=%s actual=%d" % (m_apk.get("bytes"), apk.stat().st_size))
    if meta.get("versionName") != name:
        problems.append("versionName sidecar=%s badging=%s" % (meta.get("versionName"), name))
    if code and str(meta.get("versionCode")) != str(code):
        problems.append("versionCode sidecar=%s badging=%s" % (meta.get("versionCode"), code))

    inner = _read_inner_build_info(apk)
    if inner is None:
        problems.append("assets/build_info.json missing inside the APK")
    else:
        for k in ("versionName", "versionCode", "variant", "rev"):
            if inner.get(k) != meta.get(k):
                problems.append("inner/outer %s mismatch: %r != %r"
                                % (k, inner.get(k), meta.get(k)))
        if ((inner.get("source") or {}).get("digest")
                != (meta.get("source") or {}).get("digest")):
            problems.append("inner/outer source.digest mismatch")
        if (inner.get("apk") or {}).get("sha256") is not None:
            problems.append("inner apk.sha256 must be null (a self hash cannot be embedded)")

    latest = APK_DIR / ("latest-dev.json" if meta.get("variant") == "dev"
                        else "latest-release.json")
    if latest.exists():
        try:
            lp = json.loads(latest.read_text(encoding="utf-8"))
            if lp.get("apk") != apk.name or str(lp.get("sha256") or "").lower() != actual_sha:
                problems.append("latest pointer %s does not match %s" % (latest.name, apk.name))
        except ValueError:
            problems.append("%s is not valid JSON" % latest.name)

    if problems:
        for p in problems:
            r.bad("metadata: " + p)
    else:
        r.prov["metadata"] = side.name
        r.ok("metadata: %s matches the APK (sha256, size, version, inner copy)" % side.name)


def step_abi(r, apk):
    banner("7/9 native ABI (JNI symbols in the shipped APK)")
    if apk is None:
        r.skip("no APK, ABI check skipped")
        return
    sos = {}
    with zipfile.ZipFile(apk) as z:
        for info in z.infolist():
            if not info.filename.startswith("lib/") or not info.filename.endswith(".so"):
                continue
            dst = WORK_APK / Path(info.filename).name
            with z.open(info) as src, open(dst, "wb") as out:
                shutil.copyfileobj(src, out)
            sos[dst.name] = dst
    if not sos:
        r.bad("ABI: APK contains no lib/*/*.so")
        return

    for name, path in sorted(sos.items()):
        try:
            bits, machine, syms = elf_info(path)
        except ValueError as e:
            r.bad("ABI %s: %s" % (name, e))
            continue
        if machine == 0xB7:
            r.ok("ABI %s: ELF64 AArch64, %d KB" % (name, path.stat().st_size // 1024))
        else:
            r.bad("ABI %s: machine=0x%X (expected AArch64 0xB7)" % (name, machine))

        danger = sorted(syms & FORBIDDEN_EXPORTS)
        if danger:
            r.bad("ABI %s: forbidden exports -> %s" % (name, ", ".join(danger)))
        else:
            r.ok("ABI %s: no dangerous exports (%d symbols)" % (name, len(syms)))

    declared = {}
    for java in SRC.rglob("*.java"):
        text = java.read_text(encoding="utf-8", errors="replace")
        m = re.search(r'System\.loadLibrary\("([^"]+)"\)', text)
        if not m:
            continue
        lib = m.group(1)
        cls = java.stem
        for nm in re.findall(r"static\s+native\s+[\w\[\]<>,.\s]+\s+(\w+)\s*\(", text):
            declared.setdefault(lib, []).append(
                "Java_com_x176_engine_%s_%s" % (cls, nm))

    # x176llvm 是 dev 专用可选后端（libLLVM.so 有 127 MB，release 不带），
    # 缺失不算失败；preview/release 里 Java 侧会用 Llvm.available() 回退到 TCC。
    OPTIONAL_LIBS = {"x176llvm"}

    for lib, need in declared.items():
        so = sos.get("lib%s.so" % lib)
        if so is None:
            if lib in OPTIONAL_LIBS:
                r.warn("ABI: lib%s.so 未打包（可选后端，release 正常缺失）" % lib)
            else:
                r.bad("ABI: lib%s.so missing from APK (%d natives declared)" % (lib, len(need)))
            continue
        _, _, syms = elf_info(so)
        missing = [s for s in need if s not in syms]
        if missing:
            r.bad("ABI lib%s.so: %d missing -> %s" % (lib, len(missing), ", ".join(missing)))
        else:
            r.ok("ABI lib%s.so: %d/%d JNI symbols exported" % (lib, len(need), len(need)))

    # the packaged built-in script must be the one in the working tree
    with zipfile.ZipFile(apk) as z:
        if "assets/x176.eel" in z.namelist():
            shipped = z.read("assets/x176.eel")
            local = PROJECT_EEL.read_bytes()
            if shipped == local:
                r.ok("assets/x176.eel matches the working tree (%d B)" % len(local))
            else:
                r.bad("assets/x176.eel differs from the working tree (%d vs %d B)"
                      % (len(shipped), len(local)))
        else:
            r.warn("APK has no assets/x176.eel")

    check_dex(r, apk)


def check_dex(r, apk):
    """A hand-rolled build can ship a stale or empty classes.dex."""
    try:
        with zipfile.ZipFile(apk) as z:
            names = [n for n in z.namelist() if n.endswith(".dex")]
            if not names:
                r.bad("dex: no classes.dex in APK")
                return
            data = b"".join(z.read(n) for n in sorted(names))
    except (KeyError, zipfile.BadZipFile) as e:
        r.bad("dex: cannot read classes.dex (%s)" % e)
        return
    if data[:4] != b"dex\n":
        r.bad("dex: bad magic")
        return
    declared = struct.unpack_from("<I", data, 0x20)[0]
    if declared != len(data):
        r.bad("dex: header size %d != file size %d" % (declared, len(data)))
        return
    wanted = ["Lcom/x176/engine/MainActivity;", "Lcom/x176/engine/CaptureService;",
              "Lcom/x176/engine/ScriptManager;", "Lcom/x176/engine/eel/Eel2Cpp;",
              "Lcom/x176/engine/BackendPolicy;", "Lcom/x176/engine/Tcc;"]
    missing = [w for w in wanted if w.encode("ascii") not in data]
    if missing:
        r.bad("dex: %d class(es) missing -> %s" % (len(missing), ", ".join(missing)))
    else:
        r.ok("dex: %d KB, all key classes present" % (len(data) // 1024))

    # 调试通道只能进调试包：release 的 dex 里不允许出现这些符号/文件名
    forbidden = {
        "Lcom/x176/engine/DevChannel;": "DevChannel class",
        "resp.jsonl": "resp.jsonl",
        "cmd.jsonl": "cmd.jsonl",
        "events.jsonl": "events.jsonl",
    }
    leaked = [label for token, label in forbidden.items() if token.encode("ascii") in data]
    if leaked:
        r.bad("dex: debug channel leaked into release -> %s" % ", ".join(leaked))
    else:
        r.ok("dex: no debug-channel residue (%d tokens checked)" % len(forbidden))

    # 报告必须真的带后端事实：源码里有、包里没有，等于静默丢失。
    trace = ["backend  : ", "  requested=", "  fallback=", "  scope=chain"]
    lost = [t for t in trace if t.encode("ascii") not in data]
    if lost:
        r.bad("dex: report backend fields missing -> %r" % lost)
    else:
        r.ok("dex: report carries backend/requested/fallback/scope")


# ---------------------------------------------------------------------------
# step 8: security
# ---------------------------------------------------------------------------

JAVA_RULES = [
    ("exec", "HIGH", r"Runtime\s*\.\s*getRuntime\s*\(\s*\)\s*\.\s*exec|new\s+ProcessBuilder",
     "shell command execution"),
    ("dexload", "HIGH", r"DexClassLoader|InMemoryDexClassLoader|PathClassLoader",
     "dynamic dex loading"),
    ("webview_js", "HIGH", r"setJavaScriptEnabled\s*\(\s*true", "WebView JS enabled"),
    ("world_mode", "HIGH", r"MODE_WORLD_READABLE|MODE_WORLD_WRITEABLE",
     "world-accessible file mode"),
    ("ext_storage", "MED", r"getExternalStorageDirectory|getExternalStoragePublicDirectory",
     "shared storage access"),
    ("load_abs", "MED", r"System\.load\s*\(", "absolute library path load"),
    ("cleartext", "LOW", r'"http://', "cleartext URL literal"),
]

NATIVE_RULES = [
    ("unsafe_str", "HIGH", r"\b(strcpy|strcat|sprintf|vsprintf|gets)\s*\(", "unbounded string op"),
    ("shell", "HIGH", r"\b(system|popen)\s*\(", "process spawn"),
    ("alloca", "HIGH", r"\balloca\s*\(", "stack allocation (overflow risk)"),
    ("execmem", "MED", r"mprotect|PROT_EXEC", "writable-executable memory"),
]


def scan_sources(r, root, pattern, rules):
    for f in sorted(root.rglob(pattern)):
        try:
            lines = f.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            continue
        for i, line in enumerate(lines, 1):
            s = line.lstrip()
            if s.startswith("//") or s.startswith("*") or s.startswith("/*"):
                continue
            for rule_id, sev, pat, msg in rules:
                if re.search(pat, line):
                    r.finding(sev, rule_id, "%s:%d" % (f.name, i), msg)
                    break


def step_security(t, r, apk):
    banner("8/9 security scan (source + manifest + native + APK)")
    print("    java source rules")
    scan_sources(r, SRC, "*.java", JAVA_RULES)
    print("    native source rules")
    scan_sources(r, NATIVE_DIR, "*.cpp", NATIVE_RULES)
    scan_sources(r, NATIVE_DIR, "*.c", NATIVE_RULES)

    print("    manifest")
    tree = ET.parse(MANIFEST)
    root = tree.getroot()
    app = root.find("application")
    if app is None:
        r.finding("HIGH", "manifest", "AndroidManifest.xml", "no <application> element")
    else:
        if app.get(ANDROID_NS + "debuggable") == "true" or app.get(ANDROID_NS + "testOnly") == "true":
            r.finding("HIGH", "debuggable", "AndroidManifest.xml", "debuggable/testOnly is on")
        if app.get(ANDROID_NS + "allowBackup") != "false":
            r.finding("MED", "allowBackup", "AndroidManifest.xml", "allowBackup is not false")

        for kind in ("activity", "activity-alias", "service", "receiver", "provider"):
            for node in app.findall(kind):
                if node.get(ANDROID_NS + "exported") != "true":
                    continue
                name = node.get(ANDROID_NS + "name")
                perm = node.get(ANDROID_NS + "permission")
                launcher = False
                for flt in node.findall("intent-filter"):
                    for act in flt.findall("action"):
                        if act.get(ANDROID_NS + "name") == "android.intent.action.MAIN":
                            launcher = True
                if launcher:
                    r.sec["INFO"] += 1
                    r.sec_info.append("exported launcher: " + str(name))
                elif perm:
                    r.sec["INFO"] += 1
                    r.sec_info.append("exported %s with permission: %s" % (kind, name))
                else:
                    r.finding("HIGH", "exported", "AndroidManifest.xml",
                              "%s exported without permission: %s" % (kind, name))

        perms = [p.get(ANDROID_NS + "name") for p in root.findall("uses-permission")]
        r.sec["INFO"] += 1
        r.sec_info.append("permissions: " + ", ".join(perms))
        if app.get(ANDROID_NS + "usesCleartextTraffic") is None:
            r.sec["INFO"] += 1
            r.sec_info.append("usesCleartextTraffic not declared (no network code path)")

    paths_file = RES / "xml" / "file_paths.xml"
    if paths_file.exists():
        print("    FileProvider paths")
        ptree = ET.parse(paths_file)
        for node in ptree.getroot():
            p = node.get("path")
            if p in (".", "/", "", ".."):
                r.finding("HIGH", "provider_root", "file_paths.xml",
                          "exposes too much: path=%s" % p)

    if apk is None:
        r.skip("APK not found, skipped binary checks")
        return

    print("    APK: " + apk.name)
    if t.aapt2 and t.aapt2.exists():
        code, out = run([t.aapt2, "dump", "badging", apk], allow_fail=True)
        if code != 0:
            r.finding("HIGH", "apk_badging", apk.name, "aapt2 dump badging failed")
        else:
            if "application-debuggable" in out:
                r.finding("HIGH", "apk_debuggable", apk.name, "APK is debuggable")
            m = re.search(r"targetSdkVersion:'(\d+)'", out)
            if m:
                r.sec_info.append("targetSdk=" + m.group(1))
                r.sec["INFO"] += 1
            r.sec_info.append("apk permissions: %d" % len(re.findall(r"uses-permission: name='", out)))
            r.sec["INFO"] += 1

    if t.apksigner and t.apksigner.exists():
        code, _ = run([t.apksigner, "verify", "--print-certs", apk],
                      env=t.base_env, allow_fail=True)
        if code == 0:
            r.sec_info.append("signature: verified")
            r.sec["INFO"] += 1
        else:
            r.finding("HIGH", "apk_signature", apk.name, "apksigner verify failed")


# ---------------------------------------------------------------------------
# baseline drift (is this build worse than the last accepted one?)
# ---------------------------------------------------------------------------

BASELINE_TOLERANCE = {
    "c_bytes": 0.15,
    "c_lines": 0.15,
    "us_per_sample_fast": 0.25,
    "us_per_sample_safe": 0.25,
    "c_compile_ms_fast": 0.50,
    # JVM warm-up varies a lot between runs (25-50 ms observed); only a 2x
    # regression is meaningful here, so the tolerance is deliberately loose.
    "transpile_warm_p50_ms": 1.00,
    "apk_bytes": 0.10,
}


def check_baseline(r, perf, apk, update):
    path = HERE / "baseline.json"
    current = {}
    for k in BASELINE_TOLERANCE:
        if k in perf:
            try:
                current[k] = float(perf[k])
            except (TypeError, ValueError):
                pass
    if apk is not None:
        current["apk_bytes"] = float(apk.stat().st_size)
        perf["apk_bytes"] = str(apk.stat().st_size)

    old = {}
    if path.exists():
        try:
            old = json.loads(path.read_text(encoding="utf-8"))
        except ValueError:
            r.warn("baseline.json is not valid JSON, ignoring it")

    if update:
        path.write_text(json.dumps(current, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        r.ok("baseline updated (%d metrics)" % len(current))
        return
    if not old:
        if "us_per_sample_fast" in current:
            path.write_text(json.dumps(current, indent=2, sort_keys=True) + "\n", encoding="utf-8")
            r.ok("baseline recorded (%d metrics)" % len(current))
        else:
            r.skip("baseline not recorded during a quick run")
        return

    moved = 0
    for k, tol in BASELINE_TOLERANCE.items():
        if k not in current or k not in old:
            continue
        was = float(old[k])
        now = current[k]
        if was == 0:
            continue
        delta = (now - was) / was
        if abs(delta) > tol:
            moved += 1
            r.warn("%s: %.4g -> %.4g (%+.1f%%, tolerance %.0f%%)"
                   % (k, was, now, delta * 100, tol * 100))
    if moved == 0:
        r.ok("baseline: no metric drifted beyond tolerance")


def app_version():
    """Version the next build would produce: version.json, else build_m2.ps1."""
    vf = REPO / "android" / "version.json"
    if vf.exists():
        try:
            v = json.loads(vf.read_text(encoding="utf-8"))
            base = "%d.%d.%02d" % (int(v["major"]), int(v["minor"]), int(v["patch"]))
            rev = int(v.get("rev") or 0)
            return base + ("r%d" % rev if rev > 0 else "")
        except (ValueError, KeyError, TypeError):
            pass
    b = REPO / "android" / "build_m2.ps1"
    if not b.exists():
        return "?"
    t = b.read_text(encoding="utf-8", errors="replace")
    # 老格式：$verName = '1.2.5'（单值）
    m = re.search(r"\$verName\s*=\s*'([^']+)'", t)
    if m:
        return m.group(1)
    # 老格式（Dev 开关）：$verName = if ($Dev) { '1.2.5-dev' } else { '1.2.5' }
    m = re.search(r"\$verName\s*=\s*if\s*\([^)]*\)\s*\{\s*'([^']*)'\s*\}\s*else\s*\{\s*'([^']*)'\s*\}", t)
    if m:
        return m.group(2)
    # 新格式：$verMajor / $verMinor / $verPatch 三分量
    maj = re.search(r"\$verMajor\s*=\s*(\d+)", t)
    mnr = re.search(r"\$verMinor\s*=\s*(\d+)", t)
    pat = re.search(r"\$verPatch\s*=\s*(\d+)", t)
    if maj and mnr and pat:
        return "%s.%s.%02d" % (maj.group(1), mnr.group(1), int(pat.group(1)))
    return "?"


def shipped_version():
    """out/ 里最新 release APK 的版本（从文件名取）。

    与 app_version() 分开：build_m2.ps1 的三分量是「默认版本」，实际包可能带 -Rev N
    （文件名 x176-x1.0.00r1.apk），报告里两者都写出来，避免「文档写 1.0.00、包是 1.0.00r1」对不上。
    """
    apk = latest_apk()
    if apk is None:
        return "?"
    m = re.match(r"x176-x(.+)\.apk$", apk.name)
    return m.group(1) if m else apk.name


def write_report(r, perf, native_report, elapsed):
    lines = ["# X176 local test report", "",
             "- time: " + time.strftime("%Y-%m-%d %H:%M:%S"),
             "- app version (version.json): " + app_version(),
             "- APK in out/: " + shipped_version(),
             "- changelog section: " + (r.prov.get("changelog") or "missing"),
             "- build metadata: " + (r.prov.get("metadata") or "missing"),
             "- verified range: " + (r.prov.get("verified_range") or "missing"),
             "- duration: %.1f s" % elapsed, "",
             "## result", "",
             "- PASS: %d" % r.passed, "- FAIL: %d" % r.failed,
             "- WARN: %d" % r.warned, "- SKIP: %d" % r.skipped]
    if r.fail_list:
        lines += ["", "### failures"] + ["- " + f for f in r.fail_list]
    if r.warn_list:
        lines += ["", "### warnings"] + ["- " + w for w in r.warn_list]

    lines += ["", "## performance", "", "| metric | value |", "|---|---|"]
    for k in sorted(perf):
        lines.append("| %s | %s |" % (k, perf[k]))

    lines += ["", "## native golden", "", "- expected hash: " + EXPECT_HASH]
    for n in native_report:
        lines.append("- %s: hash=%s fault=%s peak=%s rms=%s us/sample=%s"
                     % (n["mode"], n["hash"], n["fault"], n["peak"], n["rms"], n["us"]))

    lines += ["", "## security", "",
              "- HIGH: %d, MED: %d, LOW: %d, INFO: %d"
              % (r.sec["HIGH"], r.sec["MED"], r.sec["LOW"], r.sec["INFO"])]
    lines += ["- " + s for s in r.sec_info]

    out = HERE / "LAST_REPORT.md"
    # text mode already translates \n to \r\n on Windows
    out.write_text("\n".join(lines), encoding="utf-8")
    return out


# ---------------------------------------------------------------------------


def main():
    ap = argparse.ArgumentParser(description="X176 local verification")
    ap.add_argument("--skip-native", action="store_true")
    ap.add_argument("--skip-sec", action="store_true")
    ap.add_argument("--quick", action="store_true")
    ap.add_argument("--update-baseline", action="store_true")
    ap.add_argument("--strict-changelog", action="store_true",
                    help="missing CHANGELOG section FAILs instead of warning")
    args = ap.parse_args()

    if args.quick:
        args.skip_native = True
        args.skip_sec = True

    t0 = time.time()
    print("")
    print("============================================================")
    print("  X176 local test rig")
    print("============================================================")

    try:
        tools = Tools()
    except SystemExit as e:
        print("environment: %s" % e)
        return 2

    if not acquire_lock():
        return 2

    r = Results()
    perf = {}
    native_report = []

    try:
        try:
            step_compile(tools, r)
            has_c = step_jvm(tools, r, perf)
            if not args.skip_native and has_c:
                native_report = step_native(tools, r, perf)
                step_fixtures(tools, r, perf)
                step_exprdiff(tools, r)
                step_reference(tools, r, perf)
            else:
                r.skip("native golden skipped")
                r.skip("semantic fixtures skipped")
                r.skip("expression differential skipped")
                r.skip("reference cross-check skipped")
            apk = latest_apk()
            check_apk_freshness(r, apk)
            step_abi(r, apk)
            check_dev_apk(tools, r, apk)
            check_provenance(r, apk, tools, args.strict_changelog)
            check_baseline(r, perf, apk, args.update_baseline)
            if not args.skip_sec:
                step_security(tools, r, apk)
                if r.sec["HIGH"] > 0:
                    r.bad("security: %d HIGH findings" % r.sec["HIGH"])
                elif r.sec["MED"] > 0:
                    r.warn("security: %d MED, %d LOW" % (r.sec["MED"], r.sec["LOW"]))
                else:
                    r.ok("security: no HIGH/MED findings (%d informational)" % r.sec["INFO"])
            else:
                r.skip("security scan skipped")
        except RuntimeError as e:
            r.bad(str(e))
    finally:
        release_lock()

    elapsed = time.time() - t0
    report = write_report(r, perf, native_report, elapsed)

    print("")
    print("------------------------------------------------------------")
    print("  PASS %d   FAIL %d   WARN %d   SKIP %d   %.1fs"
          % (r.passed, r.failed, r.warned, r.skipped, elapsed))
    print("  report: " + str(report))
    print("------------------------------------------------------------")

    bad = r.failed > 0 or r.sec["HIGH"] > 0
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
