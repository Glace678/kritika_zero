#!/usr/bin/env python3
"""Build/run isolated synthetic toughness tests plus original Lua 5.1 TG vectors."""

import argparse
import hashlib
import json
import os
import shutil
from pathlib import Path
import sqlite3
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def java_tools(build_dir):
    if "JAVA_HOME" in os.environ:
        javac_bin = Path(os.environ["JAVA_HOME"]) / "bin" / ("javac.exe" if os.name == "nt" else "javac")
    else:
        javac_bin = Path(shutil.which("javac") or "javac")
    java_bin = javac_bin.with_name("java.exe" if os.name == "nt" else "java")
    cp = os.pathsep.join([str(build_dir.resolve() / "server.jar"), str(ROOT.parent / "app/lib/*")])
    return java_bin, javac_bin, cp


def copy_fixture(source, db):
    src = sqlite3.connect("file:" + str(source) + "?mode=ro", uri=True)
    dst = sqlite3.connect(db)
    try:
        src.backup(dst)
    finally:
        dst.close()
        src.close()


def check_engines(args, work, db, java_bin, javac_bin, cp):
    test = ROOT / "src/test/java/org/jfzr/combat/ToughnessRegression.java"
    subprocess.run(
        [
            str(javac_bin),
            "--release",
            "21",
            "-encoding",
            "UTF-8",
            "-cp",
            cp,
            "-d",
            str(work),
            str(test),
        ],
        check=True,
    )
    vectors = work / "vectors.tsv"
    subprocess.run(
        [
            str(java_bin),
            "-Xmx384m",
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            os.pathsep.join([str(work), cp]),
            "org.jfzr.combat.ToughnessRegression",
            str(args.resource_root.resolve()),
            str(db),
            str(vectors),
        ],
        check=True,
    )
    subprocess.run(
        [
            str(args.lua.resolve()),
            str(ROOT / "tools/test_toughness_lua51.lua"),
            str(args.resource_root.resolve() / "Common/Script/Formula/VerifyHit.lua"),
            str(vectors),
        ],
        check=True,
    )
    return vectors


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--build-dir", type=Path, required=True)
    p.add_argument("--resource-root", type=Path, required=True)
    p.add_argument("--db", type=Path, required=True)
    p.add_argument("--lua", type=Path, required=True)
    args = p.parse_args()
    java_bin, javac_bin, cp = java_tools(args.build_dir)
    version = subprocess.run([str(args.lua), "-v"], capture_output=True, text=True, check=True)
    if "Lua 5.1" not in version.stdout + version.stderr:
        raise ValueError("Lua 5.1 required")
    source = args.db.resolve()
    if not source.is_file():
        raise ValueError("Missing sealed DB")
    before = (source.stat().st_size, source.stat().st_mtime_ns)
    with tempfile.TemporaryDirectory(prefix="toughness-test-", dir=args.build_dir) as tmp:
        work = Path(tmp)
        db = work / "fixture.db"
        copy_fixture(source, db)
        vectors = check_engines(args, work, db, java_bin, javac_bin, cp)
        digest = hashlib.sha256(vectors.read_bytes()).hexdigest()
    if before != (source.stat().st_size, source.stat().st_mtime_ns):
        raise AssertionError("Sealed source DB changed")
    print(
        json.dumps(
            {
                "synthetic_cli_exit": 0,
                "lua51_vectors": 240,
                "vector_sha256": digest,
                "source_database_modified": False,
                "windows_visual_verified": False,
            }
        )
    )


if __name__ == "__main__":
    main()
