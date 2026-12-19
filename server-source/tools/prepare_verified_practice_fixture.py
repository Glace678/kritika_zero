# 【模块职责】从已授权、已审核、无玩家数据的静态目录投影练习场回归所需最小表。
# 【上游入口与下游输出】读取固定签名 SQLite 和独立新文件路径；不修改任一输入。
# 【线程模型与不变量】单进程；仅复制白名单静态表，拒绝已有输出、未知来源和含角色的输入。
# 【安全修改指南（供人类与轻量 AI 阅读）】不能改摘要替代来源对账，不输出原始游戏存档或素材。
"""Create the isolated authored practice test projection, not a replacement database."""
from contextlib import closing
from hashlib import file_digest
from pathlib import Path
import sqlite3
import sys

STAGE = "Stage/EpEvent/RgEvent_Training02.xml"
VILLAGE = "Village/Ep01Village01.xml"
ITEM = "Default_Equip_LONGBLADE"
SKILLS = "OwnerClassType='F_WARRIOR' OR instr('|'||UsableClassTypeList||'|','|F_WARRIOR|')>0"
SOURCE = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e"
EXPECTED = "46f543883b09ebea2d2de9dfe7cb9350d66c265a71ecd413ccb2831642be865e"


def sha(path):
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


def rules():
    yield "StageInfo", "src_file=? OR Id=?", (STAGE, "Ep01Village01")
    yield "Quest", "0=1", ()
    yield "ClassInfo", "Id='F_WARRIOR'", ()
    yield "Npc", "Id IN (SELECT NpcId FROM PopInfo WHERE src_file=?)", (STAGE,)
    yield "DefaultStatusData", "1=1", ()
    yield "ItemInfo", "Id='Default_Equip_LONGBLADE'", ()
    yield "RaceInfo", "1=1", ()
    yield "SkillPointPerLevelInfo", "1=1", ()
    yield "SkillPointInfo", "1=1", ()
    yield "InventoryExtendLevelInfo", "src_file='GeneralInfo_CN.xml'", ()
    yield "CashOptionTable", "Item_row_id IN (SELECT row_id FROM ItemInfo WHERE Id=?)", (ITEM,)
    yield "ItemPackageInfo", "0=1", ()
    keys = "key IN ('Ui.NoticeGuild.GuildName','Ui.NoticeGuild.GuildMasterName',"
    yield "locale_text", keys + "'Ui.NoticeGuild.NoticeTitle','Ui.NoticeGuild.NoticeDesc')", ()
    yield "Skill", SKILLS, ()
    filter_row = "_parent_row_id IN (SELECT CAST(row_id AS TEXT) FROM Skill WHERE " + SKILLS + ")"
    yield "EventOptionInfo", "_parent_table='Skill' AND " + filter_row, ()
    yield "NamedNpc", "Id IN (SELECT NpcId FROM PopInfo WHERE src_file=?)", (STAGE,)
    for table in ("Sector", "PopInfo", "FixedNpc", "FixedNpcByQuest", "WarpGate",
                  "AdditionalNpcPopInfosType", "AdditionalNpcPopInfo", "PopGroupInfo"):
        yield table, "src_file IN (?,?)", (STAGE, VILLAGE)


def projected(source, output):
    with closing(sqlite3.connect(source.as_uri() + "?mode=ro&immutable=1", uri=True)) as src:
        for table in ("account", "game_character", "character_quest", "character_quest_history"):
            if src.execute(f"SELECT 1 FROM {table} LIMIT 1").fetchone() is not None:
                raise ValueError("Only a zero-player catalogue can be projected")
        with output.open("xb"):
            pass
        with closing(sqlite3.connect(output)) as dst:
            for table, filter_rows, args in rules():
                add_table(src, dst, table, filter_rows, args)
            dst.commit()


def add_table(src, dst, table, filter_rows, args):
    ddl, = src.execute("SELECT sql FROM sqlite_schema WHERE type='table' AND name=?", (table,)).fetchone()
    dst.execute(ddl)
    columns = len(src.execute(f"SELECT * FROM {table} LIMIT 0").description)
    values = src.execute(f"SELECT * FROM {table} WHERE {filter_rows}", args).fetchall()
    # Preserve the fixture's previous row-by-row insertion order and stored values.
    placeholders = ",".join("?" for _ in range(columns))
    dst.executemany(f"INSERT INTO {table} VALUES({placeholders})", values)
    print(table, len(values))


def main():
    if len(sys.argv) != 3:
        raise SystemExit("Usage: prepare_verified_practice_fixture.py <readonly reviewed catalog> <new test DB>")
    source = Path(sys.argv[1]).resolve(strict=True)
    output = Path(sys.argv[2]).absolute()
    if not source.is_file() or source.stat().st_size != 151207936 or sha(source) != SOURCE:
        raise SystemExit("Wrong input catalog; no fixture was created")
    if output.parent.resolve(strict=True) == source.parent:
        raise SystemExit("Use an independent output directory")
    projected(source, output)
    if sha(output) != EXPECTED:
        raise SystemExit("Projection bytes differ; do not use this fixture")
    print(EXPECTED)


if __name__ == "__main__":
    main()
