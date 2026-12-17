# 【模块职责】离线验证原生登记、库存回放、跨角色被动和单一账本；用第二个 JVM 独立复载。
# 【上游入口与下游输出】传入已编译的生产类、空档静态库、原 XML 和客户端核验工具；只留下无明文标识的回执。
# 【线程模型与不变量】每次使用私有新目录，仅投影静态表，绝不复制玩家记录；一个进程内真实并发抢同一槽。
# 【安全修改指南（供人类与轻量 AI 阅读）】只接受经核准的静态库摘要，不接入登陆服务，不接触存档。
"""Crest set integration: projected static profile, real packet dispatcher, no live server.

Build the current server first. Specify --classes as its JAR or class directory.
Use --strict-client when a full client ItemInfo match is required: exit 3 on a coverage gap.
The report is scoped to item registration. It is not an end-to-end game receipt.
"""
from __future__ import annotations

import argparse
from contextlib import closing
import hashlib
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

DEFINITIONS = """
    account game_character character_inventory character_equipment account_vip character_fatigue
    class_template class_default_equipment equipment_slot_map vip_level_rule vip_effect_status ItemInfo
    ClassInfo inventory_tab_map DefaultStatusData CashOptionTable locale_text character_skill guild_member
    game_guild character_quest character_quest_title quest_title_definition equipment_instance_status
    equipment_level_status equipment_meta CashOption CashOptionElement legacy_equipment_alias
    character_quest_permanent_stat item_detail cash_shop_category ItemPackageInfo
""".split()
STATIC = {
    "ClassInfo": 32,
    "DefaultStatusData": 585,
    "inventory_tab_map": 12,
    "vip_effect_status": 54,
    "vip_level_rule": 14,
    "ItemInfo": 186,
}


def require(ok, detail):
    if not ok:
        raise ValueError("crest projection: " + detail)


def digest(file):
    result = hashlib.sha256()
    with file.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            result.update(block)
    return result.hexdigest()


def validate_static_seed(source, expected):
    require(source.name == "static-only.db" and not source.is_symlink(), "static profile name")
    require(source.is_file() and source.stat().st_size > 0, "static profile missing")
    for suffix in ("-wal", "-shm", "-journal"):
        require(not Path(str(source) + suffix).exists(), "seed must be closed")
    require(re.fullmatch("[a-f0-9]{64}", expected) and digest(source) == expected, "seed digest")


def project_table(seed, copy, name):
    require(name in DEFINITIONS, "table outside schema allowlist")
    query = "SELECT sql FROM sqlite_master WHERE type='table' AND name=?"
    matches = seed.execute(query, (name,)).fetchall()
    require(len(matches) == 1, "expected one rule table: " + name)
    sql = matches[0][0]
    prefix = sql.split("(", 1)[0].strip()
    require(prefix in ("CREATE TABLE " + name, f'CREATE TABLE "{name}"'), "invalid table shape")
    copy.execute(sql)
    if name not in STATIC:
        return
    query = "SELECT * FROM " + name
    if name == "ItemInfo":
        query += " WHERE UsableInfo_Params_key='CrestId'"
    rows = seed.execute(query).fetchmany(STATIC[name] + 1)
    require(len(rows) == STATIC[name], "configuration count mismatch: " + name)
    places = ",".join("?" for _ in rows[0])
    copy.executemany("INSERT INTO " + name + " VALUES(" + places + ")", rows)


def project(source, db_file, nonce):
    require(not db_file.exists() and not db_file.is_symlink(), "non-empty target")
    with closing(sqlite3.connect(source.as_uri() + "?mode=ro&immutable=1", uri=True)) as seed:
        seed.execute("PRAGMA query_only=ON")
        seed.execute("PRAGMA trusted_schema=OFF")
        for name in ("account", "game_character", "character_inventory", "character_skill"):
            require(not seed.execute("SELECT 1 FROM " + name + " LIMIT 1").fetchone(), "user rows")
        with closing(sqlite3.connect(db_file)) as copy:
            copy.execute("PRAGMA trusted_schema=OFF")
            copy.execute("BEGIN IMMEDIATE")
            for name in DEFINITIONS:
                project_table(seed, copy, name)
            copy.execute("CREATE TABLE crest_test_boundary(nonce TEXT NOT NULL)")
            copy.execute("INSERT INTO crest_test_boundary VALUES(?)", (nonce,))
            copy.commit()


def jvm_sources(options, work):
    tests = options.server / "server-source" / "src" / "test" / "java"
    local = Path(__file__).resolve().parents[1] / "src" / "test" / "java"
    files = sorted(tests.glob("Phase9*.java"))
    files.append(local / "org" / "jfzr" / "feature" / "CrestSlotWitness.java")
    files.append(local / "ZenithCrestRegression.java")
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


def run_mode(options, root, classpath, nonce, mode):
    cmd = [
        "java", "-Xms256m", "-Xmx768m", "-ea", "-cp", classpath, "ZenithCrestRegression",
        mode, options.resources, nonce, str(options.trial),
    ]
    result = subprocess.run(cmd, cwd=root, check=True, stdout=subprocess.PIPE, timeout=240)
    pattern = rb"^CREST " + mode.encode() + rb" PASS pid=([0-9]+)\r?$"
    markers = re.findall(pattern, result.stdout, flags=re.MULTILINE)
    require(len(markers) == 1, "missing process receipt")
    return int(markers[0])


def client_audit(options, trial):
    client = options.client / "tools" / "zenith_crest_audit.py"
    observations = trial / "first.tsv"
    reload = trial / "reloaded.tsv"
    cmd = [
        sys.executable, "-I", "-B", client, "--resources", options.resources,
        "--observations", observations, "--reloaded", reload,
    ]
    result = subprocess.run(cmd, cwd=trial, check=True, stdout=subprocess.PIPE, timeout=90)
    report = json.loads(result.stdout)
    require(report["persistent_observations"] == 271, "signal coverage")
    require(report["negative_controls"] == 10, "independent negative controls")
    for src in (observations, reload):
        with (options.output / src.name).open("xb") as dst:
            dst.write(src.read_bytes())
    report["first_sha256"] = digest(observations)
    report["reloaded_sha256"] = digest(reload)
    return report


def run(options):
    validate_static_seed(options.seed, options.sha256)
    require(not options.output.exists(), "output must be a new directory")
    options.output.mkdir(mode=0o700)
    require(shutil.disk_usage(options.output).free >= 256 * 1024 * 1024, "free less than 256 MiB")
    with tempfile.TemporaryDirectory(prefix="crest-test-", dir=options.output) as temporary:
        root = Path(temporary)
        nonce = uuid.uuid4().hex
        project(options.seed, root / "test-only.db", nonce)
        classpath = jvm_sources(options, root)
        first = run_mode(options, root, classpath, nonce, "play")
        second = run_mode(options, root, classpath, nonce, "reload")
        report = client_audit(options, root)
        report["jvm_pids"] = [first, second]
        report["seed"] = options.trial
        report["static_projection"] = STATIC
        report["boundary"] = "isolated typed dispatch, not TCP, game UI or client rendering"
    require(digest(options.seed) == options.sha256, "changed static seed")
    data = json.dumps(report, indent=2, sort_keys=True) + "\n"
    with (options.output / "summary.json").open("x", encoding="utf-8") as log:
        log.write(data)
    print(data, end="")
    if options.strict_client and not report["full_item_parity"]:
        return 3
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=Path, required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--trial", type=int, required=True)
    parser.add_argument("--server", type=Path, default=Path(__file__).resolve().parents[2])
    for name in ("resources", "classes", "client", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--strict-client", action="store_true")
    options = parser.parse_args()
    require(not options.seed.is_symlink() and not options.output.is_symlink(), "symbolic target")
    for name in ("server", "seed", "resources", "classes", "client", "output"):
        setattr(options, name, getattr(options, name).resolve())
    return run(options)


if __name__ == "__main__":
    sys.exit(main())
