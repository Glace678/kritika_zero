# 【模块职责】从已批准的无玩家目录重建练习输入，使用实际 Java 应用入口复跑单项实验。
# 【上游入口与下游输出】提供构建后的 JAR、独立原版资料及输出目录；写证据，不保存源资源。
# 【线程模型与不变量】逐 JVM 串行执行，本机内嵌通道；每轮只在新目录生成一个虚构角色。
# 【安全修改指南】不能用正式存档、随意换静态源摘要或把无目标进程当客户端命中证据。
from __future__ import annotations

import argparse
from contextlib import closing
import hashlib
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import tempfile

SOURCE = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e"
PROJECTION = "46f543883b09ebea2d2de9dfe7cb9350d66c265a71ecd413ccb2831642be865e"
STAGE = "Stage/EpEvent/RgEvent_Training02.xml"
VILLAGE = "Village/Ep01Village01.xml"
ROLE = "F_WARRIOR"
SKILLS = "OwnerClassType=? OR instr('|'||UsableClassTypeList||'|','|'||?||'|')>0"
FIXTURE = "org.jfzr.data.NormalPracticeCastTrial"
BOUNDARIES = "org.jfzr.combat.PracticeDoubleSlashWindows"
ARMOR = "Default_Equip_LONGBLADE"
TESTS = {
    FIXTURE: "org/jfzr/data/NormalPracticeCastTrial.java",
    BOUNDARIES: "org/jfzr/combat/PracticeDoubleSlashWindows.java",
}


def need(condition, detail):
    if not condition:
        raise ValueError(detail)


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def tables():
    stage_filter = "Id IN (SELECT NpcId FROM PopInfo WHERE src_file=?)"
    cash_filter = "Item_row_id IN (SELECT row_id FROM ItemInfo WHERE Id=?)"
    locale = ("Ui.NoticeGuild.GuildName", "Ui.NoticeGuild.GuildMasterName",
              "Ui.NoticeGuild.NoticeTitle", "Ui.NoticeGuild.NoticeDesc")
    event_filter = ("_parent_table='Skill' AND _parent_row_id IN "
                    f"(SELECT CAST(row_id AS TEXT) FROM Skill WHERE {SKILLS})")
    selected = [
        ("StageInfo", "src_file=? OR Id=?", (STAGE, "Ep01Village01")),
        ("Quest", "0=1", ()),
        ("ClassInfo", "Id=?", (ROLE,)),
        ("Npc", stage_filter, (STAGE,)),
        ("DefaultStatusData", "1=1", ()),
        ("ItemInfo", "Id=?", (ARMOR,)),
        ("RaceInfo", "1=1", ()),
        ("SkillPointPerLevelInfo", "1=1", ()),
        ("SkillPointInfo", "1=1", ()),
        ("InventoryExtendLevelInfo", "src_file='GeneralInfo_CN.xml'", ()),
        ("CashOptionTable", cash_filter, (ARMOR,)),
        ("ItemPackageInfo", "0=1", ()),
        ("locale_text", "key IN (?,?,?,?)", locale),
        ("Skill", SKILLS, (ROLE, ROLE)),
        ("EventOptionInfo", event_filter, (ROLE, ROLE)),
        ("NamedNpc", stage_filter, (STAGE,)),
    ]
    sectors = ("Sector", "PopInfo", "FixedNpc", "FixedNpcByQuest", "WarpGate",
               "AdditionalNpcPopInfosType", "AdditionalNpcPopInfo", "PopGroupInfo")
    selected.extend((name, "src_file IN (?,?)", (STAGE, VILLAGE)) for name in sectors)
    return selected


def project_table(src, destination, table, where, params):
    ddl, = src.execute("SELECT sql FROM sqlite_schema WHERE type='table' AND name=?", (table,)).fetchone()
    destination.execute(ddl)
    for row in src.execute(f"SELECT * FROM {table} WHERE {where}", params):
        fields = ",".join("?" for _ in row)
        destination.execute(f"INSERT INTO {table} VALUES({fields})", row)


def project(source, output):
    need(source.stat().st_size == 151207936 and digest(source) == SOURCE, "expected approved static catalog")
    need(not output.exists(), "projection would replace existing file")
    uri = source.as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as src, closing(sqlite3.connect(output)) as destination:
        checked_empty(src)
        with destination:
            for table, where, params in tables():
                project_table(src, destination, table, where, params)
    need(digest(output) == PROJECTION, "projection is not byte-identical to approved fixture")


def checked_empty(src):
    for table in ("account", "game_character", "character_quest", "character_quest_history"):
        need(src.execute(f"SELECT 1 FROM {table} LIMIT 1").fetchone() is None, "unexpected player rows")


def checked(command, folder, name):
    file = folder / (name + ".log")
    with file.open("x", encoding="utf-8") as output:
        subprocess.run(command, cwd=folder, stdout=output, stderr=subprocess.STDOUT, timeout=90, check=True)
    result = file.read_text(encoding="utf-8")
    print(name + ": " + " | ".join(line for line in result.splitlines() if line.startswith(
        ("pid=", "PASS ", "ordinaryCastPaid", "stockEnvelopeReached"))))
    return result


def assert_case(label, log):
    if label == "stock":
        need("no such table: Projectile" in log and "stockEnvelopeReached" in log, "wrong stock result")
        need("Verified practice skill source" not in log, "preflight should be disabled")
    elif label == "missing":
        need("unverified original practice timeline" in log, "expected preflight refusal")
        need("stockEnvelopeReached" in log and " ERROR " not in log, "missing source changed the player")
    else:
        need("changed archive configuration after startup preflight" in log, "archive clock control missing")
        need("ordinaryCastPaid 0xA99E->0x221A max=190 paid=12 after=178 targets=0" in log, "cast evidence missing")
        need(" ERROR " not in log, "ordinary practice route error")


def run_cases(config, prefix, projection):
    accepted = set()
    for name in ("paid-1", "paid-2", "paid-3", "stock", "missing"):
        payable = name.startswith("paid-")
        is_missing = name == "missing"
        archive = config.output / "not-installed" if is_missing else config.sdb
        options = [f"-Djfzr.p14.practiceNativeSdb={archive}",
                   "-Dfixture.success=true", "-Djfzr.castDiagnostics=true"]
        if name != "stock":
            options.append("-Djfzr.p14.verifiedPracticeDoubleSlash=true")
        if payable:
            options.extend(("-Dfixture.paid=true", "-Dfixture.changeArchiveAfterBoot=true"))
        with tempfile.TemporaryDirectory(prefix="owned-loop-", dir=config.output) as trial:
            command = [*prefix, *options, FIXTURE, projection, trial, config.resource, config.resource]
            log = checked(command, config.output, name)
        assert_case(name, log)
        if payable:
            match = re.search(r"^pid=(\d+)", log, re.MULTILINE)
            need(match is not None, "missing JVM identity")
            accepted.add(match.group(1))
    need(len(accepted) == 3, "not independent Java processes")


def run(config):
    need(digest(config.server_jar) == config.server_sha256, "different frozen JAR")
    need(not any(config.output.is_relative_to(root) for root in (config.resource, config.sdb)),
         "output overlaps original data")
    config.output.mkdir()
    projection = config.projection
    if projection is None:
        projection = config.output / "approved-practice.db"
        project(config.catalog, projection)
    else:
        need(digest(projection) == PROJECTION, "different approved compact practice projection")
    classes = config.output / "classes"
    classes.mkdir()
    paths = (classes, config.candidate_classes, config.server_jar, config.lib / "*")
    classpath = os.pathsep.join(str(path) for path in paths if path is not None)
    source = Path(__file__).resolve().parents[1] / "src/test/java"
    args = [config.java_home / "bin/javac", "-encoding", "UTF-8", "-cp", classpath, "-d", classes]
    checked([*args, *(source / leaf for leaf in TESTS.values())], config.output, "build")
    prefix = [config.java_home / "bin/java", "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2",
              "-Djfzr.p14.verifiedPracticeEntry=true", "-cp", classpath]
    with tempfile.TemporaryDirectory(prefix="window-", dir=config.output) as scratch:
        options = ["-Djfzr.p14.verifiedPracticeDoubleSlash=true", f"-Djfzr.p14.practiceNativeSdb={config.sdb}"]
        result = checked([*prefix, *options, BOUNDARIES, config.resource, scratch], config.output, "windows")
        need("PASS [216,416),[733,833)ms 75/125" in result, "window checks absent")
    run_cases(config, prefix, projection)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("resource", "sdb", "server-jar", "lib", "java-home", "output"):
        parser.add_argument("--" + arg, required=True, type=Path)
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--catalog", type=Path)
    inputs.add_argument("--projection", type=Path)
    parser.add_argument("--server-sha256", required=True)
    parser.add_argument("--candidate-classes", type=Path)
    config = parser.parse_args()
    for key, value in vars(config).items():
        if isinstance(value, Path):
            setattr(config, key, value.resolve())
    run(config)


if __name__ == "__main__":
    main()
