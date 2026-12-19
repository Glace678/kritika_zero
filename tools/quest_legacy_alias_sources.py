"""【模块职责】用批准的空玩家静态快照及任务定义构建刺客目标兼容测试投影。
【上游入口与下游输出】只读官方本地目录与钉住的空玩家种子，只向新隔离目录写小型关系库。
【线程模型与不变量】单进程，玩家表必须为空，投影只带确切任务、关卡和目标证明。
【安全修改指南（供人类与轻量 AI 阅读）】原版文件和已生成投影不得提交到 Git 或外发。
"""
from hashlib import file_digest
import json
from pathlib import Path
import sqlite3
import sys
from xml.etree import ElementTree


QUEST = "Overcome_004_ASSASSIN_Ca"
ORIGIN = "Quest/Quest_CN.xml"
PIN = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e"
DIFFICULTY = "HELL"
NPC = ("Rg08_Overcome_Ep04_St0C", "Rg08_Overcome_Ep04_St0D")
STAGE = ("Ep04Stage0C", "Ep04Stage0D")


def digest(path):
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


def value(node, key):
    return node.find(key).get("value")


def select_rule(path):
    source = ElementTree.parse(path).getroot()
    definitions = [node for node in source.iter("item")
                   if node.find("Id") is not None and value(node, "Id") == QUEST]
    rule, = definitions
    assert value(rule, "Category") == "AWAKEN"
    assert value(rule, "CompleteCondition/MinimumDifficulty") == DIFFICULTY
    goals = rule.findall("CompleteCondition/NpcConditions/item")
    assert [(value(r, "Type"), value(r, "Key"), value(r, "ApprovedStages/item")) for r in goals] == list(
        zip(("ID", "Id"), NPC, STAGE, strict=True))
    actual = [(value(r, "CreateNpcs/item/NpcId"), value(r, "SectorInfo/StageId"),
               value(r, "SectorInfo/SectorId"), value(r, "SectorInfo/Difficulty"))
              for r in rule.findall("CreateNpcInfos/item")]
    assert actual == [(NPC[0], STAGE[0], "Sector07", DIFFICULTY), (NPC[1], STAGE[1], "Sector08", DIFFICULTY)]
    return rule, actual


def export(home, seed, output):
    xml = home / ORIGIN
    assert seed.resolve(strict=True) == seed and digest(seed) == PIN
    rule, actual = select_rule(xml)
    with sqlite3.connect(seed.as_uri() + "?mode=ro&immutable=1", uri=True) as original:
        original.execute("PRAGMA query_only=ON")
        for table in ("account", "game_character"):
            assert original.execute("SELECT 1 FROM " + table + " LIMIT 1").fetchone() is None
        with sqlite3.connect(output / "owned-static.db") as target:
            project(original, target, rule)
    report = dict(quest=QUEST, authored_xml_sha=digest(xml), approved_static_sha=PIN, authored_spawns=actual)
    (output / "sources.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


def project(src, dst, rule):
    for name in ("ClassInfo", "Quest", "NpcCondition", "Npc", "NamedNpc"):
        item, = src.execute("SELECT sql FROM sqlite_schema WHERE type='table' AND name=?", (name,))
        dst.execute(item[0])
    quest, = src.execute("SELECT * FROM Quest WHERE Id=? AND src_file=?", (QUEST, ORIGIN))
    quest_row = dict(zip((r[1] for r in src.execute("PRAGMA table_info(Quest)")), quest, strict=True))
    assert quest_row["StageIds"] == "|".join(STAGE)
    dst.execute("INSERT INTO Quest VALUES(" + ",".join("?" for _ in quest) + ")", quest)
    npc_sql = "SELECT * FROM NpcCondition WHERE _parent_table='Quest' AND _parent_row_id=? AND src_file=?"
    for row in src.execute(npc_sql, (str(quest_row["row_id"]), ORIGIN)):
        dst.execute("INSERT INTO NpcCondition VALUES(" + ",".join("?" for _ in row) + ")", row)
    evidence = dst.execute("SELECT Key,Type,Value,ApprovedStages FROM NpcCondition ORDER BY row_id").fetchall()
    assert evidence == [(NPC[0], "ID", "1", STAGE[0]), (NPC[1], "Id", "1", STAGE[1])]
    assassin, = src.execute("SELECT * FROM ClassInfo WHERE Id='ASSASSIN' ORDER BY row_id LIMIT 1")
    dst.execute("INSERT INTO ClassInfo VALUES(" + ",".join("?" for _ in assassin) + ")", assassin)
    for npc in NPC:
        native, = src.execute("SELECT * FROM Npc WHERE Id=? AND src_file='NpcList/01_NormalNpc/QuestNpc.xml'",
                              (npc,)).fetchall()
        assert not src.execute("SELECT 1 FROM NamedNpc WHERE Id=?", (npc,)).fetchone()
        dst.execute("INSERT INTO Npc VALUES(" + ",".join("?" for _ in native) + ")", native)
    project_locations(src, dst)
    dst.execute("CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INTEGER,"
                "definition_xml TEXT,source TEXT)")
    dst.execute("INSERT INTO quest_rule_definition VALUES(?,?,?,?,?)",
                (QUEST, quest_row["Category"], int(quest_row["Level"]),
                 ElementTree.tostring(rule, "unicode"), ORIGIN))


def project_locations(src, dst):
    files = []
    for stage in STAGE:
        file, = src.execute("SELECT src_file FROM StageInfo WHERE Id=?", (stage,)).fetchone()
        files.append(file)
    tables = ("StageInfo", "Sector", "PopInfo", "AdditionalNpcPopInfosType",
              "AdditionalNpcPopInfo", "PopGroupInfo", "FixedNpc", "FixedNpcByQuest")
    for table in tables:
        create, = src.execute("SELECT sql FROM sqlite_schema WHERE type='table' AND name=?", (table,)).fetchone()
        dst.execute(create)
        for row in src.execute(f"SELECT * FROM {table} WHERE src_file IN (?,?)", files):
            dst.execute(f"INSERT INTO {table} VALUES(" + ",".join("?" for _ in row) + ")", row)
    assert dst.execute("SELECT count(*) FROM StageInfo").fetchone()[0] == 2


if __name__ == "__main__":
    assert __debug__
    export(*map(Path, sys.argv[1:]))
