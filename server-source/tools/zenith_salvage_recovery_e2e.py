# 【模块职责】从批准的无玩家数据重放真实鉴定、分解、赎回及64格容量。
# 【上游入口与下游输出】核验冷建JAR和只读数据，写六个独立JVM的原始结果和简表。
# 【线程模型与不变量】各进程使用新生成的单角色小库；本工具不复用真实存档或发送网络包。
# 【安全修改指南】不能将本测试视为客户端、原生嵌套选项或宝石格式验收。
from __future__ import annotations

import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import re
import sqlite3

from zenith_verified_practice_replay import checked, digest, need

CATALOG = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e"
PROJECTION = "dcbe5c999e54ba86cfef8091515fcb9981f1c4c09e56d18fb8cae78ad2a57208"
WIRE = "64de6559383c44e96546d89a44caa05a9b68aa625f7779137877d777f5182e98"
GEAR = "EQ_BlueSpring_75_01_Sword_00"
OWNER_MATERIALS = "'material_Lapisium_Shard','material_GreenLapis_Crystal','Event_Bind_EnhanceStone'"
TABLES = (
    ("ItemInfo", f"Id IN ('{GEAR}',{OWNER_MATERIALS}) OR Id IN "
                 "(SELECT ItemId FROM DisassemblyOutput WHERE _parent_table='ItemDisassemblyInfo')"),
    ("ItemDisassemblyInfo", "1"),
    ("DisassemblyOutput", "_parent_table='ItemDisassemblyInfo'"),
    ("InventoryExtendLevelInfo", "src_file='GeneralInfo_CN.xml'"),
    ("account", "0"),
    ("game_character", "0"),
    ("solo_enhance_blessing", "0"),
)
CLASSES = ("SalvageVaultRestoreTrial", "SalvageVaultCapacityTrial")


def project(source, target):
    need(source.stat().st_size == 151207936 and digest(source) == CATALOG, "Different static source")
    need(not target.exists(), "Use a new projected path")
    uri = source.as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as base, closing(sqlite3.connect(target)) as projected:
        for table in ("account", "game_character", "character_quest", "character_quest_history"):
            need(base.execute("SELECT 1 FROM " + table + " LIMIT 1").fetchone() is None, "Unexpected player rows")
        with projected:
            for table, where in TABLES:
                ddl, = base.execute("SELECT sql FROM sqlite_schema WHERE name=? AND type='table'",
                                    (table,)).fetchone()
                projected.execute(ddl)
                rows = base.execute("SELECT * FROM " + table + " WHERE " + where).fetchall()
                if rows:
                    args = ",".join("?" for _ in rows[0])
                    projected.executemany("INSERT INTO " + table + " VALUES(" + args + ")", rows)
    need(digest(target) == PROJECTION, "Projected test data did not match known compact bytes")


def compile_test(config):
    classes = config.output / "classes"
    classes.mkdir()
    page = Path(__file__).resolve().parents[1] / "src/test/java/org/jfzr/economy"
    cp = os.pathsep.join(str(p) for p in (config.server_jar, config.lib / "*"))
    command = [config.java_home / "bin/javac", "--release", "21", "-encoding", "UTF-8", "-cp", cp,
               "-d", classes, *(page / (name + ".java") for name in CLASSES)]
    checked(command, config.output, "build")
    return os.pathsep.join((str(classes), cp))


def invoke(config, seed, cp, name, kind):
    output = config.output / ("owned-vault-" + name)
    output.mkdir()
    command = [config.java_home / "bin/java", "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2",
               "-Djfzr.p14.salvageRecoveryVault=true", "-cp", cp, "org.jfzr.economy." + kind,
               seed, output, config.resource]
    raw = checked(command, config.output, name)
    records = re.findall(r"^pid=(\d+) (.+)$", raw, re.MULTILINE)
    need(len(records) == 1 and " ERROR " not in raw, "Missing single clean recovery result")
    pid, fact = records[0]
    if kind == "SalvageVaultRestoreTrial":
        need(f"before={WIRE}" in fact and f"reopened={WIRE}" in fact
             and "bytes=529" in fact and "uid=4294968551" in fact, "Wrong native restoration")
        need(fact.count(":p3:SDB-identify") == 4 and "duplicateRejected=true" in fact,
             "Missing restored values or repeat control")
        need("missingMaterialRollback=true" in fact, "Missing compensation refusal")
    else:
        need("captures=65 maxActive=64 refusedAtCap=true sameRng=true duplicateWinners=1" in fact,
             "Unproved capacity or concurrent redemption")
        need("wallet=131648 exactActualRecipe=true" in fact, "Wrong original material/fee baseline")
    generated = output / "test-only.db"
    need(set(output.iterdir()) == {generated} and not generated.is_symlink(), "Unexpected owned output")
    evidence = {"pid": int(pid), "proof": fact, "log_sha256": digest(config.output / (name + ".log")),
                "closed_test_database_sha256": digest(generated)}
    generated.unlink()
    output.rmdir()
    return evidence


def run(config):
    need(digest(config.server_jar) == config.server_sha256, "Different frozen server jar")
    roots = [config.resource]
    for source in (config.catalog, config.projection):
        if source is not None:
            roots.append(source.parent)
    need(not any(config.output.is_relative_to(root) for root in roots), "Output inside an input folder")
    config.output.mkdir()
    seed = config.projection
    if seed is None:
        seed = config.output / "approved-catalog-projection.db"
        project(config.catalog, seed)
    need(digest(seed) == PROJECTION, "Different independently approved compact input")
    cp = compile_test(config)
    receipts = {}
    for index in (1, 2, 3):
        for name, kind in zip(("restore", "capacity"), CLASSES):
            label = f"{name}-{index}"
            receipts[label] = invoke(config, seed, cp, label, kind)
    need(len({r["pid"] for r in receipts.values()}) == 6, "Expected independent JVMs")
    with (config.output / "summary.json").open("x", encoding="utf-8") as handle:
        json.dump(receipts, handle, indent=2, ensure_ascii=False, sort_keys=True)
    print("PASS three rich flat-stat restores and three actual 64-slot tests; not native jewels or client UI")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for param in ("resource", "server-jar", "lib", "java-home", "output"):
        parser.add_argument("--" + param, required=True, type=Path)
    parser.add_argument("--server-sha256", required=True)
    seed = parser.add_mutually_exclusive_group(required=True)
    seed.add_argument("--catalog", type=Path)
    seed.add_argument("--projection", type=Path)
    config = parser.parse_args()
    for key, arg in vars(config).items():
        if isinstance(arg, Path):
            setattr(config, key, arg.resolve())
    run(config)


if __name__ == "__main__":
    main()
