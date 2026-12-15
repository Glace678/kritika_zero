# 【模块职责】为 QuestDao 定义与 NPC 目标读取测试计算独立真值并建立最小静态投影。
# 【上游入口与下游输出】读取原 XML、静态空种子的 Quest 和 NpcCondition；仅输出查询所需列和空进度结构。
# 【线程模型与不变量】单线程、源库只读；不复制任务正文、对话、账号、角色、物品或存档。
# 【安全修改指南（供人类与轻量 AI 阅读）】查询依赖改变时核实投影、索引及 NULL 与空串语义，不能用零值代替。

from __future__ import annotations

from collections import defaultdict
import hashlib
import json
import sqlite3

from zenith_quest_deltas import require
from zenith_quest_predicate_truth import TARGETS, feed, number, read_active, value
from zenith_quest_provenance import readonly


COLUMNS = {
    "Quest": (
        "row_id", "src_file", "Id", "Category", "AcceptNpc", "CompleteNpc", "CompleteCondition_MinimumDifficulty",
        "AcceptCondition_Classes", "StageIds",
    ),
    "NpcCondition": (
        "row_id", "src_file", "_parent_row_id", "_ordinal", "Value", "SummonNpcHuntingCount", "Type", "Key",
        "ApprovedStages", "_parent_table",
    ),
}
INDEXES = {
    "idx_Quest_Id": ("Quest", "Id"), "idx_Quest_AcceptNpc": ("Quest", "AcceptNpc"),
    "idx_Quest_CompleteNpc": ("Quest", "CompleteNpc"),
    "idx_NpcCondition_parent": ("NpcCondition", "_parent_table", "_parent_row_id"),
    "idx_character_quest_state": ("character_quest", "character_id", "state"),
}
EMPTY_SCHEMA = """
    CREATE TABLE character_quest (
        character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
        quest_id TEXT NOT NULL,
        state TEXT NOT NULL,
        state_num INTEGER,
        progress TEXT NOT NULL DEFAULT '',
        accepted_at TEXT,
        completed_at TEXT,
        source TEXT,
        updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
        on_notice INTEGER NOT NULL DEFAULT 0, notice_order INTEGER, quest_type TEXT,
        PRIMARY KEY (character_id, quest_id)
    )
"""


def columns(table):
    return ",".join('"' + field + '"' for field in COLUMNS[table])


def rows(db, table):
    query = f'SELECT {columns(table)} FROM "{table}" ORDER BY row_id'
    return list(db.execute(query))


def fields(db, table):
    return {r[1]: r[2:] for r in db.execute("PRAGMA table_info(" + table + ")")}


def metadata(db, table):
    current = fields(db, table)
    if table in COLUMNS:
        return {name: current[name] for name in COLUMNS[table]}
    return current


def index_fields(db, index):
    return tuple(r[2] for r in db.execute("PRAGMA index_info(" + index + ")"))


def check_projection(seed, db):
    summary = {}
    with readonly(seed) as original:
        original.execute("PRAGMA query_only=ON")
        for table in (*COLUMNS, "character_quest"):
            require(metadata(original, table) == metadata(db, table), "Projected field metadata mismatch")
        for index, (_, *keys) in INDEXES.items():
            require(index_fields(original, index) == index_fields(db, index) == tuple(keys), "Index mismatch")
        for table, names in COLUMNS.items():
            actual = rows(db, table)
            require(actual == rows(original, table), "Changed projected column in " + table)
            encoded = json.dumps(actual, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            summary[table] = {
                "rows": len(actual), "columns": len(names), "sha256": hashlib.sha256(encoded).hexdigest(),
            }
        for table in ("account", "game_character", "character_quest"):
            require(original.execute("SELECT 1 FROM " + table + " LIMIT 1").fetchone() is None, "Nonempty seed")
    require(db.execute("SELECT 1 FROM character_quest LIMIT 1").fetchone() is None, "Not an empty projection")
    return summary


def project(seed, file):
    require(file.name == "goals.db" and file.parent.name.startswith("only-goals-"), "Wrong projection")
    file.touch(mode=0o600, exist_ok=False)
    db = sqlite3.connect(file.as_uri() + "?mode=rw", uri=True)
    try:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA temp_store=MEMORY")
        mode, = db.execute("PRAGMA journal_mode=WAL").fetchone()
        require(mode == "wal", "WAL unavailable")
        with readonly(seed) as original, db:
            original.execute("PRAGMA query_only=ON")
            db.execute(EMPTY_SCHEMA)
            for table, names in COLUMNS.items():
                parts = ["row_id INTEGER PRIMARY KEY AUTOINCREMENT"]
                parts.extend('"' + field + '" TEXT' for field in names[1:])
                db.execute('CREATE TABLE "' + table + '" (' + ",".join(parts) + ")")
                markers = ",".join("?" for _ in names)
                db.executemany(f'INSERT INTO "{table}" VALUES ({markers})', rows(original, table))
            for index, (table, *keys) in INDEXES.items():
                db.execute(f'CREATE INDEX "{index}" ON "{table}" (' + ",".join(keys) + ")")
        return check_projection(seed, db)
    finally:
        db.close()


def text(digest, item):
    if item is None:
        number(digest, -1)
    else:
        feed(digest, item)


def priority(row):
    rank = {"Quest/Quest_CN.xml": 0, "Quest/Quest.xml": 1}
    return rank.get(row["src_file"], 2), row["row_id"]


def raw(seed):
    definitions = {}
    goals = defaultdict(list)
    with readonly(seed) as db:
        db.execute("PRAGMA query_only=ON")
        data = [dict(zip(COLUMNS["Quest"], r, strict=True)) for r in rows(db, "Quest")]
        for row in sorted(data, key=priority):
            definitions.setdefault(row["Id"], row)
        for record in rows(db, "NpcCondition"):
            row = dict(zip(COLUMNS["NpcCondition"], record, strict=True))
            if row["_parent_table"] == "Quest":
                goals[int(row["_parent_row_id"])].append(row)
    for entries in goals.values():
        entries.sort(key=lambda item: (int(item["_ordinal"] or 0), item["row_id"]))
    return definitions, goals


def values(row, path):
    return "|".join(item.get("value", "") for item in row.findall(path + "/item"))


def compare_definition(record, row):
    for name in ("Id", "AcceptNpc", "CompleteNpc", "Category"):
        require((record[name] or "") == value(row, name), "Definition field changed: " + name)
    difficulty = value(row, "CompleteCondition/MinimumDifficulty")
    require((record["CompleteCondition_MinimumDifficulty"] or "") == difficulty, "Difficulty mismatch")
    require((record["StageIds"] or "") == values(row, "StageIds"), "Stage list mismatch")
    classes = values(row, "AcceptCondition/Classes")
    require((record["AcceptCondition_Classes"] or "") == classes, "Acceptance class mismatch")


def digest_definition(digest, record):
    for name in ("Id", "AcceptNpc", "CompleteNpc", "StageIds"):
        text(digest, record[name])
    number(digest, record["row_id"])
    for name in ("Category", "CompleteCondition_MinimumDifficulty", "AcceptCondition_Classes"):
        text(digest, record[name])


def compare_goals(row, goals):
    seen = row.findall(TARGETS)
    require(len(seen) == len(goals), "NPC condition count differs")
    for target, item in zip(seen, goals, strict=True):
        for name in ("Type", "Key", "Value", "SummonNpcHuntingCount"):
            require(value(target, name) == (item[name] or ""), "NPC condition mismatch: " + name)
        require(values(target, "ApprovedStages") == (item["ApprovedStages"] or ""), "Approved stage mismatch")


def digest_goals(digest, record, goals, findings):
    number(digest, len(goals))
    for entry in goals:
        amount = int(entry["Value"])
        text(digest, entry["Type"])
        text(digest, entry["Key"])
        number(digest, amount)
        number(digest, amount)
        stages = entry["ApprovedStages"]
        if stages is None:
            stages = record["StageIds"]
            if stages:
                findings["inheritedStages"].append(record["Id"])
        if "|" in (entry["Key"] or ""):
            findings["compositeLiteral"].append(record["Id"])
        text(digest, stages)


def oracle(args, locations):
    definitions, origins = read_active(args.resource / "Common/Database")
    raw_rows, by_parent = raw(args.seed)
    seen = hashlib.sha256()
    counters = hashlib.sha256()
    populated = 0
    objectives = 0
    failures = []
    findings = defaultdict(list)
    for key, xml in sorted(definitions.items()):
        record = raw_rows[key]
        goals = by_parent[record["row_id"]]
        compare_definition(record, xml)
        compare_goals(xml, goals)
        if record["src_file"] != origins[key]:
            findings["differentSourceSameProjectedFields"].append(key)
        digest_definition(seen, record)
        text(counters, key)
        if any(goal["Value"] is None for goal in goals):
            failures.append({"goalFailure": key, "wrapper": "IllegalStateException",
                             "root": "NumberFormatException", "reproduced": True, **locations})
            number(counters, -1)
        else:
            digest_goals(counters, record, goals, findings)
            populated += int(bool(goals))
            objectives += len(goals)
    summary = {
        "goalReads": len(definitions), "successful": len(definitions) - len(failures), "populated": populated,
        "objectives": objectives, "failed": len(failures),
    }
    hashes = {"goalDefinitions": seen.hexdigest(), "goals": counters.hexdigest()}
    return {"expected": [*failures, summary, hashes], "findings": dict(findings)}
