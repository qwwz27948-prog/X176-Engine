#!/usr/bin/env python3
"""编译并运行纯 JVM 单元测试。

只依赖 JDK（javac / java），不需要 Android SDK、Gradle 或 JUnit，
因此可以在任何机器和 CI 上跑。

    python tools/test/run_unit_tests.py

被测类与测试类同包（com.x176.engine），测试通过访问包级可见的方法
验证行为。约束价值：被测类若引入 Android API，编译会直接失败——
能被这里测到的代码，一定是与 Android 解耦的。
"""
from __future__ import annotations

import os
import shutil
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
ENGINE = os.path.join(ROOT, "android", "app", "src", "com", "x176", "engine")
TEST = os.path.join(ROOT, "android", "test", "com", "x176", "engine")

# 被测源文件 -> 对应测试类（新增时在此登记）
SUITES = [
    ("ScriptFiles.java", "ScriptFilesTest"),
]

# Windows 上常见的 JDK 安装位置（IDE 内置运行时、Program Files、用户目录）
COMMON_HOMES = [
    r"C:\Program Files\JetBrains\PyCharm 2026.2.1\jbr",
    r"C:\Program Files\Android\Android Studio\jbr",
    r"C:\Program Files\Java",
    os.path.expandvars(r"%USERPROFILE%\.jdks"),
]


def _candidates(name: str):
    ext = ".exe" if os.name == "nt" else ""

    home = os.environ.get("JAVA_HOME")
    if home:
        yield os.path.join(home, "bin", name + ext)

    found = shutil.which(name)
    if found:
        yield found

    for base in COMMON_HOMES:
        yield os.path.join(base, "bin", name + ext)
        if os.path.isdir(base):
            try:
                for entry in sorted(os.listdir(base)):
                    yield os.path.join(base, entry, "bin", name + ext)
            except OSError:
                pass


def find_tool(name: str) -> str:
    for cand in _candidates(name):
        if os.path.isfile(cand):
            return cand
    return ""


def run_one(javac: str, java: str, out: str, src: str, test_cls: str) -> bool:
    src_path = os.path.join(ENGINE, src)
    test_path = os.path.join(TEST, test_cls + ".java")
    if not os.path.isfile(src_path):
        print(f"[skip] 找不到被测类 {src}")
        return False
    if not os.path.isfile(test_path):
        print(f"[skip] 找不到测试类 {test_cls}.java")
        return False

    print(f"== {test_cls}  ({src}) ==")
    comp = subprocess.run(
        [javac, "-encoding", "UTF-8", "-d", out, src_path, test_path],
        capture_output=True, text=True, encoding="utf-8", errors="replace",
    )
    if comp.returncode != 0:
        print(comp.stdout, end="")
        print(comp.stderr, end="", file=sys.stderr)
        return False

    result = subprocess.run(
        [java, "-cp", out, f"com.x176.engine.{test_cls}"],
        capture_output=True, text=True, encoding="utf-8", errors="replace",
    )
    print(result.stdout, end="")
    if result.stderr:
        print(result.stderr, end="", file=sys.stderr)
    return result.returncode == 0


def main() -> int:
    # 让 JVM 统一输出 UTF-8，避免 Windows 中文环境下 GBK 输出导致解码失败
    os.environ.setdefault("JAVA_TOOL_OPTIONS", "-Dfile.encoding=UTF-8")

    javac = find_tool("javac")
    java = find_tool("java")
    if not javac or not java:
        print("找不到 JDK：请设置 JAVA_HOME，或把 javac / java 加入 PATH", file=sys.stderr)
        print(r"  Windows: set JAVA_HOME=C:\Program Files\Java\jdk-17", file=sys.stderr)
        return 2

    out = tempfile.mkdtemp(prefix="x176-unit-")
    ok = True
    try:
        for src, test_cls in SUITES:
            if not run_one(javac, java, out, src, test_cls):
                ok = False
    finally:
        shutil.rmtree(out, ignore_errors=True)

    print()
    print("UNIT TESTS " + ("PASSED" if ok else "FAILED"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
