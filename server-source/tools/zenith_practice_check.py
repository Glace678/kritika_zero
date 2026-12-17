# 【模块职责】在独立 JVM 对照单机与原版，复核两处练习场的冷却重置、实耗蓝、跨角色隔离及反例。
# 【上游入口与下游输出】传入已编译的服务端、空档静态库、客户端 XML 和独立复核器；输出两个观测表及摘要。
# 【线程模型与不变量】每次模拟仅在临时空测试库中建角，连接只用同 JVM 内的 Netty 本地房间。
# 【安全修改指南（供人类与轻量 AI 阅读）】禁止指向实际存档，不能将本地分派当作线上协议或游戏 UI 的验收凭证。
"""Exercise the practice-room cooldown action against two real skill costs and XML rules.

Pass the SHA256 of an approved, empty static-only.db, never a player's save.
The request form is tested as a one-way action with an empty native payload.
Neither a live client capture nor a general cooldown exemption is implied.
"""
from __future__ import annotations

import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parent))
from zenith_crest_panel import digest, project, validate_static_seed

RULES = {
    "StageInfo": ("", 591),
    "Skill": (" WHERE Id IN ('ShadowHammer','DetachShadow')", 2),
    "Projectile": (" WHERE SkillIds IN ('ShadowHammer','DetachShadow')", 0),
}


def require(ok, detail):
    if not ok:
        raise ValueError("practice fixture: " + detail)


def project_rules(source, target):
    with closing(sqlite3.connect(source.as_uri() + "?mode=ro&immutable=1", uri=True)) as seed:
        seed.execute("PRAGMA query_only=ON")
        seed.execute("PRAGMA trusted_schema=OFF")
        with closing(sqlite3.connect(target)) as copy:
            copy.execute("PRAGMA trusted_schema=OFF")
            copy.execute("BEGIN IMMEDIATE")
            for key, (where, count) in RULES.items():
                query = "SELECT sql FROM sqlite_master WHERE type='table' AND name=?"
                schema = seed.execute(query, (key,)).fetchall()
                require(len(schema) == 1, "missing static rule table: " + key)
                ddl = schema[0][0]
                require(ddl.startswith(f'CREATE TABLE "{key}" ('), "static schema: " + key)
                copy.execute(ddl)
                rows = seed.execute("SELECT * FROM " + key + where).fetchmany(count + 1)
                require(len(rows) == count, "skill or stage rule count: " + key)
                if rows:
                    places = ",".join("?" for _ in rows[0])
                    copy.executemany("INSERT INTO " + key + " VALUES(" + places + ")", rows)
            copy.commit()


def jvm_sources(options, work):
    tests = options.server / "server-source" / "src" / "test" / "java"
    local = Path(__file__).resolve().parents[1] / "src" / "test" / "java"
    files = sorted(tests.glob("Phase9*.java"))
    files.append(local / "ZenithPracticeRegression.java")
    target = work / "classes"
    target.mkdir()
    lib = options.server / "app" / "lib"
    require(lib.is_dir() and options.classes.exists(), "build production classes before testing")
    fields = [target, options.classes, options.server / "server-source" / "src" / "main" / "resources", lib / "*"]
    require(all(os.pathsep not in str(p) for p in fields), "ambiguous classpath")
    classpath = os.pathsep.join(map(str, fields))
    compile_args = [
        "javac", "-J-Xms256m", "-J-Xmx768m", "-proc:none", "--release", "21", "-encoding", "UTF-8",
        "-cp", classpath, "-d", target, *files,
    ]
    subprocess.run(compile_args, cwd=work, check=True)
    return classpath


def execute_mode(options, work, classpath, mode, solo):
    root = work / ("practice-test-" + mode)
    root.mkdir()
    nonce = uuid.uuid4().hex
    profile = root / "test-only.db"
    project(options.seed, profile, nonce)
    project_rules(options.seed, profile)
    args = [
        "java", "-Xms256m", "-Xmx768m", "-ea", "-cp", classpath, "ZenithPracticeRegression",
        options.resources, nonce, str(solo).lower(),
    ]
    result = subprocess.run(args, cwd=root, check=True, stdout=subprocess.PIPE, timeout=240)
    markers = re.findall(rb"^PRACTICE PASS pid=([0-9]+)\r?$", result.stdout, flags=re.MULTILINE)
    require(len(markers) == 1, "missing practice result")
    with (options.output / (mode + ".tsv")).open("xb") as dst:
        dst.write((root / "practice.tsv").read_bytes())
    return int(markers[0])


def client_audit(options):
    solo = options.output / "solo.tsv"
    vanilla = options.output / "vanilla.tsv"
    tool = options.client / "tools" / "zenith_practice_audit.py"
    cmd = [
        sys.executable, "-I", "-B", tool, "--resources", options.resources,
        "--solo", solo, "--vanilla", vanilla,
    ]
    result = subprocess.run(cmd, cwd=options.output, check=True, stdout=subprocess.PIPE, timeout=90)
    report = json.loads(result.stdout)
    require(report["negative_controls"] == 8, "independent negative controls")
    require(len(report["solo"]) == len(report["vanilla"]) == 8, "mode coverage")
    require(sum(row["recast"] for row in report["solo"].values()) == 2, "two practice rooms")
    require(not any(row["recast"] for row in report["vanilla"].values()), "vanilla unchanged")
    report["solo_sha256"] = digest(solo)
    report["vanilla_sha256"] = digest(vanilla)
    return report


def run(options):
    validate_static_seed(options.seed, options.sha256)
    require(not options.output.exists(), "output must be a new directory")
    options.output.mkdir(mode=0o700)
    require(shutil.disk_usage(options.output).free >= 256 * 1024 * 1024, "free less than 256 MiB")
    with tempfile.TemporaryDirectory(prefix="practice-", dir=options.output) as temporary:
        work = Path(temporary)
        classpath = jvm_sources(options, work)
        first = execute_mode(options, work, classpath, "solo", True)
        second = execute_mode(options, work, classpath, "vanilla", False)
        report = client_audit(options)
        report["jvm_pids"] = [first, second]
        report["boundary"] = "local typed dispatch only; no TCP, real game client, buff or rendering proof"
    require(digest(options.seed) == options.sha256, "changed static seed")
    data = json.dumps(report, indent=2, sort_keys=True) + "\n"
    with (options.output / "summary.json").open("x", encoding="utf-8") as log:
        log.write(data)
    print(data, end="")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=Path, required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--server", type=Path, default=Path(__file__).resolve().parents[2])
    for name in ("resources", "classes", "client", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    options = parser.parse_args()
    require(not options.seed.is_symlink() and not options.output.is_symlink(), "symbolic target")
    for name in ("server", "seed", "resources", "classes", "client", "output"):
        setattr(options, name, getattr(options, name).resolve())
    return run(options)


if __name__ == "__main__":
    sys.exit(main())
