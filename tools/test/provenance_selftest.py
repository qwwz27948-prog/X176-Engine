#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Negative tests for x176_verify.check_provenance().

A gate that has never been seen to fail is not a gate. These cases build a
synthetic APK (a zip with assets/build_info.json) plus a sidecar, then tamper
with one field at a time and assert the check notices.

Run: python tools/test/provenance_selftest.py
Exit: 0 all cases behaved, 1 otherwise.
"""

import json
import sys
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import x176_verify as V  # noqa: E402


class Rec:
    def __init__(self):
        self.rows = []
        self.prov = {}

    def ok(self, msg):
        self.rows.append(("PASS", msg))

    def bad(self, msg):
        self.rows.append(("FAIL", msg))

    def warn(self, msg):
        self.rows.append(("WARN", msg))

    def skip(self, msg):
        self.rows.append(("SKIP", msg))


class StubTools:
    """Badging is skipped: the synthetic zip is not a real APK."""
    aapt2 = None
    apksigner = None


def make_apk(folder, version="1.0.00r999", code=10999, inner_sha=None, digest="deadbeef"):
    apk = folder / ("x176-x%s.apk" % version)
    inner = {
        "schema": 1,
        "app": "com.x176.engine",
        "versionName": version,
        "versionCode": code,
        "variant": "release",
        "rev": 999,
        "apk": {"sha256": inner_sha},
        "source": {"digest": digest},
    }
    with zipfile.ZipFile(apk, "w") as z:
        z.writestr("assets/build_info.json", json.dumps(inner))
    return apk, inner


def make_sidecar(apk, inner, sha="auto", size="auto", digest="deadbeef"):
    side = Path(str(apk) + ".build.json")
    real = V._sha256_file(apk)
    meta = {
        "schema": 1,
        "app": "com.x176.engine",
        "versionName": inner["versionName"],
        "versionCode": inner["versionCode"],
        "variant": "release",
        "rev": 999,
        "apk": {"sha256": real if sha == "auto" else sha,
                "bytes": apk.stat().st_size if size == "auto" else size},
        "source": {"digest": digest},
        "changelog": {"present": False},
    }
    side.write_text(json.dumps(meta), encoding="utf-8")
    return side


def run_case(name, setup, expect_kind, expect_substr):
    with tempfile.TemporaryDirectory() as td:
        apk, inner = make_apk(Path(td))
        setup(apk, inner)
        rec = Rec()
        # Isolate from the real out/: a real latest-*.json must not influence this case.
        saved = V.APK_DIR
        V.APK_DIR = Path(td)
        try:
            V.check_provenance(rec, apk, StubTools(), strict=False)
        finally:
            V.APK_DIR = saved
        rows = [r for r in rec.rows if r[0] == expect_kind]
        hit = any(expect_substr in m for _, m in rows)
    status = "PASS" if hit else "FAIL"
    print("  [%s] %s -> expected %s containing %r" % (status, name, expect_kind, expect_substr))
    return hit


def main():
    print("provenance self-test")
    ok = True

    ok &= run_case("clean sidecar", lambda a, i: make_sidecar(a, i), "PASS", "metadata:")

    def bad_sha(a, i):
        make_sidecar(a, i, sha="0" * 64)
    ok &= run_case("tampered sha256", bad_sha, "FAIL", "sha256")

    def bad_size(a, i):
        make_sidecar(a, i, size=1)
    ok &= run_case("wrong size", bad_size, "FAIL", "bytes")

    def inner_hash_case(a, i):
        i["apk"]["sha256"] = "f" * 64
        with zipfile.ZipFile(a, "w") as z:
            z.writestr("assets/build_info.json", json.dumps(i))
        make_sidecar(a, i)
    ok &= run_case("inner self-hash present", inner_hash_case, "FAIL", "inner apk.sha256")

    def no_sidecar(a, i):
        pass
    ok &= run_case("missing sidecar", no_sidecar, "WARN", "missing")

    print("provenance self-test: %s" % ("ok" if ok else "FAILED"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
