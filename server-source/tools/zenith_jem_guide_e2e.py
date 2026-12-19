# 【模块职责】重建无玩家村庄投影、复验真实三段宝石任务及消耗品栏迁移。
# 【上游入口与下游输出】读取冷建 JAR、固定静态目录与原版 Resource；保存生效和拒绝回执。
# 【线程模型与不变量】每个角色及每类对照使用独立生成库；真实应用路由，不创建 TCP 会话。
# 【安全修改指南】不得使用正常存档，不修改原始资源或虚报 Win11、全章节、全部原版协议。
from __future__ import annotations

import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import re
import sqlite3

from zenith_verified_practice_replay import checked, digest, need, project_table

CATALOG = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e"
PROJECTION = "ea3efa0b2ef4b150841c0da8ec0e10a283604793d02ad3537620c3002571a2bf"
ORIGINAL = "6cc4aab35fbc4148d58b96f24f6e7194b43bfef621f2019ad61ac7d3df6cbcef"
VILLAGE = "Village/Ep02Village01.xml"
VILLAGE_ONE = "Village/Ep01Village01.xml"
ROLE = "F_WARRIOR"
ARMOR = "Default_Equip_LONGBLADE"
SKILLS = "OwnerClassType=? OR instr('|'||UsableClassTypeList||'|','|'||?||'|')>0"
OUTCOME = {
    "baseline": "mode=baseline legals=1 box=0 coldReopens=0",
    "chain": "mode=chain legals=3 box=1 coldReopens=2",
    "underlevel": "mode=underlevel legals=0 box=0 coldReopens=0",
    "preserve-code": "mode=preserve-code exactExistingAssignmentPreserved=true",
    "preserve-slot": "mode=preserve-slot exactExistingAssignmentPreserved=true",
}


def tables():
    actors = "Id IN (SELECT NpcId FROM PopInfo WHERE src_file=?)"
    locale = ("Ui.NoticeGuild.GuildName", "Ui.NoticeGuild.GuildMasterName",
              "Ui.NoticeGuild.NoticeTitle", "Ui.NoticeGuild.NoticeDesc")
    quests = ("Jem_Guide_001", "Jem_Guide_002", "Jem_Guide_003")
    selected = [
        ("StageInfo", "src_file=? OR Id=?", (VILLAGE, "Ep01Village01")),
        ("Quest", "Id IN (?,?,?)", quests),
        ("ClassInfo", "Id=?", (ROLE,)),
        ("Npc", actors, (VILLAGE,)),
        ("DefaultStatusData", "1=1", ()),
        ("ItemInfo", "Id IN (?,?)", (ARMOR, "Box_Jewel_StageReward_Lv1")),
        ("RaceInfo", "1=1", ()),
        ("SkillPointPerLevelInfo", "1=1", ()),
        ("SkillPointInfo", "1=1", ()),
        ("InventoryExtendLevelInfo", "src_file='GeneralInfo_CN.xml'", ()),
        ("CashOptionTable", "Item_row_id IN (SELECT row_id FROM ItemInfo WHERE Id=?)", (ARMOR,)),
        ("ItemPackageInfo", "0=1", ()),
        ("locale_text", "key IN (?,?,?,?)", locale),
        ("Skill", SKILLS, (ROLE, ROLE)),
        ("EventOptionInfo", "_parent_table='Skill' AND _parent_row_id IN "
         "(SELECT CAST(row_id AS TEXT) FROM Skill WHERE " + SKILLS + ")", (ROLE, ROLE)),
        ("NamedNpc", actors, (VILLAGE,)),
    ]
    sectors = ("Sector", "PopInfo", "FixedNpc", "FixedNpcByQuest", "WarpGate",
               "AdditionalNpcPopInfosType", "AdditionalNpcPopInfo", "PopGroupInfo")
    selected.extend((name, "src_file IN (?,?)", (VILLAGE, VILLAGE_ONE)) for name in sectors)
    return selected


def project(source, target):
    need(source.stat().st_size == 151207936 and digest(source) == CATALOG, "wrong original static catalog")
    need(not target.exists(), "use a fresh reviewed projection")
    uri = source.as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as src, closing(sqlite3.connect(target)) as dst:
        for name in ("account", "game_character", "character_quest", "character_quest_history"):
            need(src.execute("SELECT 1 FROM " + name + " LIMIT 1").fetchone() is None, "not an empty catalog")
        with dst:
            for name, clause, params in tables():
                project_table(src, dst, name, clause, params)
    need(digest(target) == PROJECTION, "projection differs from real pinned evidence")


def compile_trial(config):
    target = config.output / "classes"
    target.mkdir()
    source = Path(__file__).resolve().parents[1] / "src/test/java/org/jfzr/data/JemGuideTrial.java"
    lib = config.lib / "*"
    cp = os.pathsep.join((str(config.jar), str(lib)))
    checked([config.java_home / "bin/javac", "--release", "21", "-encoding", "UTF-8",
             "-cp", cp, "-d", target, source], config.output, "trial-compile")
    return target


def replay(config, profile, label, projection, classes):
    own = config.output / ("owned-jem-" + label)
    own.mkdir()
    server = config.baseline if profile == "baseline" else config.jar
    cp = os.pathsep.join(str(entry) for entry in (classes, server, config.lib / "*"))
    args = [config.java_home / "bin/java", "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2", "-cp", cp,
            "org.jfzr.data.JemGuideTrial", projection, own, config.resource, profile]
    log = checked(args, config.output, label)
    matched = re.findall(r"^PASS pid=(\d+) (.+)$", log, re.MULTILINE)
    need(len(matched) == 1 and matched[0][1] == OUTCOME[profile], "missing trustworthy application conclusion")
    if profile in ("chain", "underlevel", "baseline"):
        need("FE97+8D5C actor=true frame1DD9=true actor6D54=true" in log, "missing real village route")
    db = own / "test-only.db"
    need(set(own.iterdir()) == {db} and db.is_file() and not db.is_symlink(), "unexpected trial state")
    proof = {"pid": int(matched[0][0]), "result": matched[0][1],
             "log_sha256": digest(config.output / (label + ".log")),
             "closed_database_sha256": digest(db)}
    db.unlink()
    own.rmdir()
    return proof


def run(config):
    need(digest(config.baseline) == ORIGINAL and digest(config.jar) == config.jar_sha, "wrong exact JARs")
    for original in (config.catalog, config.resource, config.lib, config.jar, config.baseline):
        need(not config.output.is_relative_to(original.parent), "output must not write near an original input")
    config.output.mkdir()
    projection = config.output / "approved-projection.db"
    project(config.catalog, projection)
    classes = compile_trial(config)
    records = {}
    for profile, label in (("baseline", "baseline"), ("chain", "chain-1"), ("chain", "chain-2"),
                           ("chain", "chain-3"), ("underlevel", "underlevel"),
                           ("preserve-code", "preserve-code"), ("preserve-slot", "preserve-slot")):
        records[label] = replay(config, profile, label, projection, classes)
    need(len({record["pid"] for record in records.values()}) == 7, "not seven separate JVMs")
    proof = {"jar": config.jar_sha, "baseline": ORIGINAL, "projection": PROJECTION,
             "scope": "real local application village and quest routes; no TCP, original Win11, or full GV85-87",
             "records": records}
    (config.output / "summary.json").write_text(json.dumps(proof, indent=2) + "\n")
    print(json.dumps(proof))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("catalog", "resource", "baseline", "jar", "lib", "java-home", "output"):
        parser.add_argument("--" + name, required=True, type=lambda item: Path(item).resolve())
    parser.add_argument("--jar-sha", required=True)
    run(parser.parse_args())


if __name__ == "__main__":
    main()
