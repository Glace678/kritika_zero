"""【模块职责】从批准的原始任务和无玩家静态库重建孤立的历史任务目标样本。
【上游入口与下游输出】供 zenith_quest_repair_e2e 生成经固定摘要匹配的只读小型 SQLite 输入。
【线程模型与不变量】源连接只读且不可变，所有新库都在同一次试验的新目录生成。
【安全修改指南】不要换入玩家存档；用原任务限定条件，不把不可信来源当作可见修复。
"""

from contextlib import closing
from hashlib import file_digest
from pathlib import Path
import shutil
import sqlite3
import sys
from xml.etree import ElementTree

CATALOG = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e"
GUIDE = "31aae9f8b3150948896fa41b92027631e6242eae876d9b11f7b19af42a28f2b9"
STAGES = "f52d5d7a440d46ad2126bcb637f9a3d0a6cfe71c2c62a3294f3f9fff7b230e55"
ALIAS = "c0b38c6505502b665ba06b47d662f94bd019c1f455db48cf9dcb553b03a754c2"
MERGED = "e51204a49bc960257e6a6b2357eff4d3434699cd42feaab0937b4450908ff5fa"
CN = "Quest/Quest_CN.xml"
VILLAGE = "Village/Ep02Village01.xml"
GUIDES = ("Information_001_Uh", "Information_002_Uh", "Information_003_Uh")
RULES = ("RgRd01_St01_003", "Daily_Rg08_Ed20_001", "RgRd02_St01_003")
LOOKUP = "SELECT sql FROM sqlite_schema WHERE type='table' AND name=?"
SOURCES = {
    CN: "83b7716864d2d9d571e4641b6050037bd5e1d8ea1fbbc5a9e873d0f98ecaf87e",
    "QuestSetting.xml": "b4e36a23474c67f9576d47fc223737bd97ff8b98fd0ea3deeafd7ec26e65d9f3",
    "QuestRewardByLevel.xml": "b08f8a24803b2a79e14ed2f0c8bd9553661517b8bab7ef48eae540a2747330f9",
    "DBList.xml": "f945c5e7502c987f01f3d60ecde2911667728c14ba41bee1e7014e4b03aaeb3e",
    "ItemDisassemblyInfo_CN.xml": "e419d648b65568127197e11b3050454354b6b592d316f9ae5c6e7edaf2a52392",
}


def need(condition, message):
    if not condition:
        raise ValueError(message)


def digest(path):
    with path.open("rb") as source:
        return file_digest(source, "sha256").hexdigest()


def approved(path, checksum):
    need(path.is_file() and path.resolve() == path and digest(path) == checksum,
         "wrong approved input: " + path.name)


def read_only(path):
    return closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True))


def origins(database):
    for file, checksum in SOURCES.items():
        approved(database / file, checksum)
    xml = ElementTree.parse(database / CN).getroot()[0]
    required = set(GUIDES) | set(RULES)
    definitions = [node for node in xml if node.find("Id").get("value") in required]
    need(len(definitions) == len(required), "original task definitions missing or duplicated")
    return definitions


def id_for(definition):
    return definition.find("Id").get("value")


def insert_records(dst, table, rows):
    for row in rows:
        dst.execute(f"INSERT INTO {table} VALUES(" + ",".join("?" for _ in row) + ")", row)


def base_tables():
    return (
        ("Quest", "Id IN (?,?,?) AND src_file=?", (*GUIDES, CN)),
        ("ItemInfo", "Id IN (?,?,?)",
         ("Quest_Guide_Disassemble_TH_Weapon", "Quest_Guide_Disassemble_Result", "Event_Bind_EnhanceStone")),
        ("ItemDisassemblyInfo", "Id=?", ("Quest_Guide_Disassemble",)),
        ("DisassemblyOutput", "_parent_table='ItemDisassemblyInfo' AND _parent_row_id IN "
         "(SELECT CAST(row_id AS TEXT) FROM ItemDisassemblyInfo WHERE Id=?)", ("Quest_Guide_Disassemble",)),
        ("InventoryExtendLevelInfo", "src_file='GeneralInfo_CN.xml'", ()),
        ("ClassInfo", "Id=?", ("F_WARRIOR",)),
        ("SkillPointPerLevelInfo", "1=1", ()),
        ("SkillPointInfo", "Id=?", ("F_WARRIOR",)),
        ("Skill", "OwnerClassType='F_WARRIOR' OR instr('|'||UsableClassTypeList||'|','|F_WARRIOR|')>0", ()),
        ("StageInfo", "Id=? AND src_file=?", ("Ep02Village01", VILLAGE)),
        ("Sector", "src_file=?", (VILLAGE,)),
        ("FixedNpc", "src_file=?", (VILLAGE,)),
        ("FixedNpcByQuest", "src_file=?", (VILLAGE,)),
        ("Npc", "Id IN (SELECT Id FROM FixedNpc WHERE src_file=?)", (VILLAGE,)),
        ("NamedNpc", "Id IN (SELECT Id FROM FixedNpc WHERE src_file=?)", (VILLAGE,)),
    )


def build_guide(src, target, database, definitions):
    limit = ElementTree.parse(database / "QuestSetting.xml").find(".//MaximumNumberOfAcceptedQuests")
    need(not target.exists() and limit is not None, "new guide database and original quest capacity only")
    with closing(sqlite3.connect(target)) as dst, dst:
        for table, where, args in base_tables():
            ddl, = src.execute(LOOKUP, (table,)).fetchone()
            dst.execute(ddl)
            rows = src.execute(f"SELECT * FROM {table} WHERE {where}", args).fetchall()
            insert_records(dst, table, rows)
        dst.execute("CREATE TABLE cinematic_trial_inputs(id TEXT,xml TEXT,accept_limit INTEGER)")
        for rule in definitions:
            row = id_for(rule), ElementTree.tostring(rule, "unicode"), int(limit.get("value"))
            dst.execute("INSERT INTO cinematic_trial_inputs VALUES(?,?,?)", row)
    approved(target, GUIDE)


def stages_rule(node):
    stage = node.find("StageIds/item").get("value")
    goal = node.find("CompleteCondition/NpcConditions/item")
    singleton = goal.find("Type").get("value") == "ID" and goal.find("Value").get("value") == "1"
    need(stage in {"Rg08_Ed20", "Rg08_Ed21"} and goal.find("ApprovedStages") is None and singleton,
         "authored stage mismatch")


def build_stages(src, guide, target, definitions):
    need(not target.exists(), "stage projection already exists")
    shutil.copyfile(guide, target)
    with closing(sqlite3.connect(target)) as dst, dst:
        ddl, = src.execute(LOOKUP, ("NpcCondition",)).fetchone()
        dst.execute(ddl)
        for rule in definitions:
            stages_rule(rule)
            args = id_for(rule), CN
            quests = src.execute("SELECT * FROM Quest WHERE Id=? AND src_file=?", args).fetchall()
            condition = "SELECT * FROM NpcCondition WHERE _parent_table='Quest' AND _parent_row_id IN " \
                        "(SELECT CAST(row_id AS TEXT) FROM Quest WHERE Id=? AND src_file=?)"
            conditions = src.execute(condition, args).fetchall()
            need(len(quests) == len(conditions) == 1, "stage target is not singleton")
            insert_records(dst, "Quest", quests)
            insert_records(dst, "NpcCondition", conditions)
            dst.execute("INSERT INTO cinematic_trial_inputs VALUES(?,?,?)",
                        (id_for(rule), ElementTree.tostring(rule, "unicode"), 20))
    approved(target, STAGES)


def alias_projection(catalog, database, directory):
    need(__debug__, "assertions in the original alias projection must run")
    sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
    from quest_legacy_alias_sources import export

    checking = directory / "alias"
    checking.mkdir()
    export(database, catalog, checking)
    answer = checking / "owned-static.db"
    approved(answer, ALIAS)
    return answer


def build_merged(stages, alias, output):
    need(not output.exists(), "merged projection already exists")
    with read_only(stages) as src, closing(sqlite3.connect(output)) as dst:
        src.backup(dst)
        with read_only(alias) as extra, dst:
            for table, expected in (("ClassInfo", 1), ("Quest", 1), ("NpcCondition", 2)):
                rows = extra.execute(f"SELECT * FROM {table} ORDER BY row_id").fetchall()
                need(len(rows) == expected, "alias metadata shape changed")
                insert_records(dst, table, rows)
            row = extra.execute("SELECT quest_id,definition_xml FROM quest_rule_definition").fetchone()
            cap, = dst.execute("SELECT distinct accept_limit FROM cinematic_trial_inputs").fetchone()
            dst.execute("INSERT INTO cinematic_trial_inputs VALUES(?,?,?)", (*row, cap))
    approved(output, MERGED)


def build_projection(catalog, resource_root, directory):
    approved(catalog, CATALOG)
    need(catalog.stat().st_size == 151207936, "unexpected catalogue length")
    database = resource_root / "Common/Database"
    definitions = origins(database)
    guides = [node for node in definitions if id_for(node) in GUIDES]
    stages = [node for node in definitions if id_for(node) in RULES]
    with read_only(catalog) as source:
        for table in ("account", "game_character", "character_quest", "character_quest_history"):
            need(source.execute(f"SELECT 1 FROM {table} LIMIT 1").fetchone() is None, "nonempty player table")
        base, authored = directory / "guide.db", directory / "stages.db"
        build_guide(source, base, database, guides)
        build_stages(source, base, authored, stages)
    output = directory / "authored-merge.db"
    build_merged(authored, alias_projection(catalog, database, directory), output)
    return output
