# 【模块职责】为召唤任务回归生成单份最小投影和旧未完成角色；同关普通目标只读取，不接取有奖任务。
# 【上游入口与下游输出】从静态空种子选取原规则、表结构和 27 职业定义，不复制账号、角色、原始文案或玩家进度。
# 【线程模型与不变量】所有写入仅针对新建的临时 goals.db，无已完成标记、无奖品、无历史、等级取表默认值。
# 【安全修改指南（供人类与轻量 AI 阅读）】对照任务必须没有接取奖励；旧任务只允许 AVAILABLE 到模拟旧 ACCEPTED。

from __future__ import annotations

import hashlib
import json
import re
import sqlite3

from zenith_quest_deltas import require
import zenith_quest_goal_cases as cases


EMPTY = (
    "account", "game_character", "character_quest_history", "character_quest_reward_event",
    "character_quest_objective", "character_quest_counter", "character_inventory", "character_stage_license",
    "character_quest_title", "character_quest_permanent_stat", "character_quest_equip_unlock",
)
CONFIG = ("quest_rule_definition", "quest_category_zh", "gameplay_setting", "stage_difficulty_enum")
BOUNDS = ("AcceptCondition_Level", "AcceptCondition_PrecedingQuests")


def empty_reward(xml):
    reward = xml.find("AcceptReward")
    return reward is not None and all(not len(x) and not x.get("value") for x in reward)


def control(xml, goal):
    return (
        cases.value(xml, "Category") == "GUIDE" and cases.value(xml, "Level") == "1"
        and not cases.value(xml, "AcceptNpc") and empty_reward(xml)
        and cases.value(xml, "CompleteCondition/MinimumDifficulty") == "NORMAL"
        and cases.value(goal, "Type") == "ID" and int(cases.value(goal, "Value")) > 0
    )


def choose(definitions):
    pending = {}
    controls = []
    identifiers = {}
    for key, xml in sorted(definitions.items()):
        goals = xml.findall(cases.TARGETS)
        if len(goals) != 1:
            continue
        goal = goals[0]
        stage = cases.values(goal, "ApprovedStages")
        amount = cases.value(goal, "SummonNpcHuntingCount")
        if amount:
            require(int(amount) > 0 and stage and "|" not in stage, "Unexpected summon goal")
            require({x.tag for x in goal} == {"ApprovedStages", "SummonNpcHuntingCount"}, "Mixed goal")
            pending[key] = {"stage": stage, "required": int(amount)}
        elif cases.value(goal, "Type") == "ID":
            identifiers[key] = stage
            if control(xml, goal):
                controls.append(key)
    stages = {row["stage"] for row in pending.values()}
    require(len(stages) == 1, "Expected a single common summon stage")
    named = sorted(k for k, stage in identifiers.items() if stage in stages)
    ordinary = [k for k in controls if k not in named]
    require(named and ordinary and pending, "Missing negative or same-stage control")
    return {"pending": pending, "named": named, "control": ordinary[0]}


def selected(plan):
    return sorted([*plan["pending"], *plan["named"], plan["control"]])


def check_path(file):
    require(file.is_file() and not file.is_symlink() and file.name == "goals.db", "Wrong local projection")
    require(file.parent.name.startswith("only-goals-") and file.stat().st_nlink == 1, "Not a new fixture")
    require(file.stat().st_size < 250 * 1024 * 1024, "Fixture too large")


def extend_schema(source, db):
    for name in (*EMPTY, *CONFIG):
        if name in EMPTY:
            first = source.execute("SELECT 1 FROM " + name + " LIMIT 1").fetchone()
            require(first is None, "Not an empty seed")
        ddl, = source.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", (name,)).fetchone()
        require(re.match(r'CREATE TABLE "?' + name + r'"?\s*\(', ddl) and ";" not in ddl, "Unexpected schema")
        db.execute(ddl)
        require(cases.metadata(source, name) == cases.metadata(db, name), "Different schema")
    db.execute("CREATE TABLE ClassInfo(ClassType TEXT, Id TEXT, EquipCategories TEXT, DefaultQuest TEXT)")
    columns = "ClassType,Id,EquipCategories,DefaultQuest"
    row, = source.execute(f"SELECT {columns} FROM ClassInfo WHERE ClassType='27'").fetchall()
    db.execute("INSERT INTO ClassInfo VALUES(?,?,?,?)", row)
    for field in BOUNDS:
        db.execute("ALTER TABLE Quest ADD COLUMN " + field + " TEXT")
    data = list(source.execute("SELECT " + ",".join(BOUNDS) + ",row_id FROM Quest ORDER BY row_id"))
    update = "UPDATE Quest SET AcceptCondition_Level=?,AcceptCondition_PrecedingQuests=? WHERE row_id=?"
    db.executemany(update, data)
    require(list(db.execute("SELECT " + ",".join(BOUNDS) + ",row_id FROM Quest ORDER BY row_id")) == data,
            "Changed acceptance bounds")


def config(source, db, plan):
    keys = selected(plan)
    where = {
        "quest_rule_definition": " WHERE quest_id IN (" + ",".join("?" for _ in keys) + ")",
        "quest_category_zh": " WHERE category IN ('GUIDE','DAILY','MENTORING','MAIN')",
        "gameplay_setting": " WHERE key IN ('quest.max_accepted','quest.batch_main_level_gap')",
        "stage_difficulty_enum": " WHERE name='NORMAL'",
    }
    summary = {}
    for name in CONFIG:
        args = keys if name == "quest_rule_definition" else []
        query = "SELECT * FROM " + name + where[name] + " ORDER BY 1"
        rows = list(source.execute(query, args))
        require(rows, "Missing fixture configuration")
        markers = ",".join("?" for _ in rows[0])
        db.executemany("INSERT INTO " + name + " VALUES(" + markers + ")", rows)
        require(list(db.execute(query, args)) == rows, "Static projection mismatch")
        summary[name] = {"rows": len(rows), "sha256": digest(rows)}
    require(summary["quest_rule_definition"]["rows"] == len(keys), "Missing selected rule")
    return summary


def install(seed, file, plan):
    check_path(file)
    db = sqlite3.connect(file.as_uri() + "?mode=rw", uri=True)
    try:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("PRAGMA temp_store=MEMORY")
        with cases.readonly(seed) as source, db:
            source.execute("PRAGMA query_only=ON")
            extend_schema(source, db)
            summary = config(source, db, plan)
            db.execute("INSERT INTO account(id,login) VALUES(1,'QuestSummonFixture')")
            db.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id) VALUES(1,1,0,'QA',27)")
            db.executemany("INSERT INTO character_quest(character_id,quest_id,state) VALUES(1,?,'AVAILABLE')",
                           [(k,) for k in plan["pending"]])
            require(not db.execute("PRAGMA foreign_key_check").fetchall(), "Fixture structural error")
        return summary
    finally:
        db.close()


def install_pending(file, plan):
    check_path(file)
    db = sqlite3.connect(file.as_uri() + "?mode=rw", uri=True)
    try:
        db.execute("PRAGMA foreign_keys=ON")
        with db:
            for key in plan["pending"]:
                result = db.execute("""
                    UPDATE character_quest SET state='ACCEPTED',state_num=3,source='isolated-unfinished'
                    WHERE character_id=1 AND quest_id=? AND state='AVAILABLE'
                """, (key,))
                require(result.rowcount == 1, "Unexpected state before legacy fixture")
    finally:
        db.close()


def digest(value):
    return hashlib.sha256(json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")).hexdigest()


def state(file, plan, legacy):
    check_path(file)
    with cases.readonly(file) as db:
        db.execute("PRAGMA query_only=ON")
        role, = db.execute("SELECT id,account_id,class_id,level,exp,gold FROM game_character")
        require(role == (1, 1, 27, 1, 0, 0), "Unexpected nondefault role")
        actors = dict(db.execute("SELECT quest_id,state FROM character_quest WHERE character_id=1"))
        expected = {k: "ACCEPTED" if legacy else "AVAILABLE" for k in plan["pending"]}
        expected[plan["control"]] = "ACCEPTED"
        require(actors == expected, "Incomplete or changed state")
        events = list(db.execute("SELECT quest_id,event FROM character_quest_reward_event"))
        require(events == [(plan["control"], "ACCEPT")], "Wrong deduplication events")
        goals = list(db.execute("""
            SELECT quest_id,condition_type,required_count,remaining_count FROM character_quest_objective
        """))
        require(len(goals) == 1 and goals[0][:2] == (plan["control"], "ID"), "Unexpected ordinary goal")
        require(goals[0][2] == goals[0][3] > 0, "Ordinary goal changed")
        hashes = {}
        for table in (*EMPTY, "character_quest"):
            rows = list(db.execute("SELECT * FROM " + table + " ORDER BY rowid"))
            if table not in ("game_character", "account", "character_quest_objective",
                             "character_quest_reward_event", "character_quest"):
                require(not rows, "Unexpected grant or change to " + table)
            hashes[table] = {"count": len(rows), "sha256": digest(rows)}
        require(not db.execute("PRAGMA foreign_key_check").fetchall(), "Invalid role relationship")
        return hashes
