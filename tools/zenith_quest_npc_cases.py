# 【模块职责】从完整任务表中找出显式空关卡、缺省关卡、Id 写法及同批普通对照；只准备合成角色。
# 【上游入口与下游输出】zenith_quest_npc_scope.py 传入原 XML、Sdb、静态空种子；输出只含必要字段的临时投影。
# 【线程模型与不变量】所有写入仅在本轮新建的 goals.db；保留原字段和初始等级，错误匹配须在减数前中止。
# 【安全修改指南（供人类与轻量 AI 阅读）】不通过种子写入历史、目标或奖励；所有目标行必须由旧或新 DAO 初始化。

from collections import Counter
from contextlib import closing
import sqlite3
from xml.etree import ElementTree

from zenith_quest_provenance import header, npc_prefixes
from zenith_quest_summon import cases, fixture


def array_tag(node, key):
    section = node.find(key)
    if section is None:
        return "missing"
    assert section.get("type") == "array"
    if len(section) == 0:
        return "empty"
    return "set"


def parse_case(xml, key, raw, origin):
    assert key == cases.value(xml, "Id") and raw["src_file"] == origin
    return {
        "source": origin, "category": cases.value(xml, "Category"), "root": cases.values(xml, "StageIds"),
        "rootTag": array_tag(xml, "StageIds"),
        "difficulty": cases.value(xml, "CompleteCondition/MinimumDifficulty"),
        "goals": [
            dict(kind=cases.value(goal, "Type"), target=cases.value(goal, "Key"),
                 count=int(cases.value(goal, "Value")),
                 stage=cases.values(goal, "ApprovedStages"), tag=array_tag(goal, "ApprovedStages"))
            for goal in xml.findall(cases.TARGETS)
        ],
    }


def select_inputs(seed, resource):
    definitions, origins = cases.read_active(resource)
    records, groups = cases.raw(seed)
    control = fixture.choose(definitions)["control"]
    chosen = {}
    types = Counter()
    shapes = Counter()
    total = 0
    for key, xml in sorted(definitions.items()):
        record = records[key]
        goals = groups[record["row_id"]]
        cases.compare_definition(record, xml)
        cases.compare_goals(xml, goals)
        total += len(goals)
        types.update(item["Type"] or "ABSENT" for item in goals)
        shapes.update(array_tag(item, "ApprovedStages") for item in xml.findall(cases.TARGETS))
        if key == control or any(not goal["ApprovedStages"] or goal["Type"] == "Id" for goal in goals):
            chosen[key] = parse_case(xml, key, record, origins[key])
    assert len(definitions) == 2067 and total == 744 and len(chosen) == 6
    assert shapes == {"set": 740, "missing": 3, "empty": 1}
    assert types == {"ABSENT": 3, "NONE": 6, "ID": 734, "Id": 1}
    with cases.readonly(seed) as db:
        db.execute("PRAGMA query_only=ON")
        for key, row in chosen.items():
            sql = "SELECT definition_xml FROM quest_rule_definition WHERE quest_id=?"
            original, = db.execute(sql, (key,)).fetchall()
            assert parse_case(ElementTree.fromstring(original[0]), key, records[key], origins[key]) == row
    return chosen, control, dict(active=len(definitions), objectives=total, tags=dict(shapes), types=dict(types))


def background(seed, sdb, scoped):
    with cases.readonly(sdb / "QuestList.db") as db:
        statement = "SELECT Hash,SerializedBinary FROM QuestList"
        ids = [header(data, expected) for expected, data in db.execute(statement)]
    assert len(set(ids)) == len(ids) == 401
    names = npc_prefixes(sdb)
    npcs = {goal["target"] for case in scoped.values() for goal in case["goals"]}
    query = """
        SELECT DISTINCT t.Id FROM PopInfo p JOIN Sector s ON p._parent_table='Sector'
        AND p._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo t ON s._parent_table='StageInfo'
        AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE p.NpcId=? ORDER BY t.Id
    """
    with cases.readonly(seed) as db:
        db.execute("PRAGMA query_only=ON")
        fields = "Stages IS NOT NULL OR NpcKillBySkill_key IS NOT NULL OR NpcKillBySkill_value IS NOT NULL"
        query_extra = "SELECT 1 FROM NpcCondition WHERE _parent_table='Quest' AND (" + fields + ")"
        assert not db.execute(query_extra).fetchall()
        placements = {key: [row[0] for row in db.execute(query, (key,))] for key in sorted(npcs)}
        observed = [key for key in sorted(npcs) if db.execute("SELECT 1 FROM Npc WHERE Id=?", (key,)).fetchone()]
    return dict(questListOverlap=sorted(set(ids) & set(scoped)), popInfo=placements,
                sourceNpc=observed, binaryNpc=sorted(npcs & names))


def schema(seed, file, chosen, control):
    projection = cases.project(seed, file)
    plan = {"control": control, "named": [], "pending": {key: {} for key in chosen if key != control}}
    installed = fixture.install(seed, file, plan)
    assert installed["quest_rule_definition"]["rows"] == len(chosen)
    groups = {
        "stage_difficulty_enum": ("name", {entry["difficulty"] for entry in chosen.values()}),
        "quest_category_zh": ("category", {entry["category"] for entry in chosen.values()}),
    }
    with cases.readonly(seed) as src, closing(sqlite3.connect(file.as_uri() + "?mode=rw", uri=True)) as db, db:
        src.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA foreign_keys=ON")
        for table, (field, values) in groups.items():
            for value in sorted(values):
                sql = "SELECT * FROM " + table + " WHERE " + field + "=?"
                row, = src.execute(sql, (value,)).fetchall()
                if not db.execute(sql, (value,)).fetchall():
                    db.execute("INSERT INTO " + table + " VALUES (" + ",".join("?" for _ in row) + ")", row)
                assert db.execute(sql, (value,)).fetchall() == [row]
        db.execute("INSERT INTO character_quest(character_id,quest_id,state) VALUES(1,?,'AVAILABLE')", (control,))
        wires = dict(db.execute("SELECT name,wire_value FROM stage_difficulty_enum"))
    return projection, wires


def trigger(file, enabled):
    fixture.check_path(file)
    with closing(sqlite3.connect(file.as_uri() + "?mode=rw", uri=True)) as db, db:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA foreign_keys=ON")
        query = "SELECT name FROM sqlite_schema WHERE type='trigger'"
        if enabled:
            assert not db.execute(query).fetchall()
            db.execute("""
                CREATE TRIGGER qa_before BEFORE UPDATE ON character_quest_objective
                BEGIN
                    SELECT CASE WHEN OLD.character_id=1 AND OLD.condition_type='ID'
                        AND NEW.remaining_count=OLD.remaining_count-1 AND OLD.remaining_count>0
                        THEN RAISE(ABORT,'qa-probe-before-decrement')
                        ELSE RAISE(ABORT,'qa-unexpected-write') END;
                END
            """)
        else:
            assert db.execute(query).fetchall() == [("qa_before",)]
            db.execute("DROP TRIGGER qa_before")
            assert not db.execute(query).fetchall()


def state(file, chosen, expected):
    fixture.check_path(file)
    with cases.readonly(file) as db:
        db.execute("PRAGMA query_only=ON")
        assert not db.execute("PRAGMA foreign_key_check").fetchall()
        active = dict(db.execute("SELECT quest_id,state FROM character_quest WHERE character_id=1"))
        assert active == {key: expected for key in chosen}
        role, = db.execute("SELECT id,account_id,class_id,level,exp,gold FROM game_character")
        assert role == (1, 1, 27, 1, 0, 0)
        counts = dict(game_character=1, account=1, character_quest=len(chosen))
        result = {}
        for table in (*fixture.EMPTY, "character_quest"):
            if table == "character_quest_objective":
                continue
            data = list(db.execute("SELECT * FROM " + table + " ORDER BY rowid"))
            assert len(data) == counts.get(table, 0), table
            result[table] = dict(rows=len(data), sha256=fixture.digest(data))
        statement = """
            SELECT quest_id,condition_type,condition_key,required_count,remaining_count,approved_stages
            FROM character_quest_objective ORDER BY 1,2,3
        """
        rows = list(db.execute(statement))
        assert all(left == needed > 0 for _, _, _, needed, left, _ in rows)
        scope = "SELECT COUNT(*) FROM character_quest_objective WHERE character_id=1"
        assert db.execute(scope).fetchone()[0] == len(rows)
    return result, rows



CONFLICTS = ("ruleSource", "questSource", "npcSource", "count", "stage", "duplicate")


def prepare_conflict(file, key, original, mode):
    fixture.check_path(file)
    assert mode in CONFLICTS
    alias, = [goal for goal in original["goals"] if goal["kind"] == "Id"]
    other, = [goal for goal in original["goals"] if goal["kind"] == "ID"]
    assert alias["stage"] != other["stage"] and original["source"]
    with closing(sqlite3.connect(file.as_uri() + "?mode=rw", uri=True)) as db, db:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA foreign_keys=ON")
        query = """
            SELECT n.row_id,q.row_id,n.Value,n.ApprovedStages,q.StageIds
            FROM NpcCondition n JOIN Quest q ON n._parent_row_id=CAST(q.row_id AS TEXT)
            JOIN quest_rule_definition r ON r.quest_id=q.Id
            WHERE n._parent_table='Quest' AND n.Key=? AND n.Type='Id'
              AND q.Id=? AND q.src_file=? AND q.src_file=r.source AND q.src_file=n.src_file
        """
        first, = db.execute(query, (alias["target"], key, original["source"])).fetchall()
        npc_id, quest_id, count, stage, roots = first
        assert (int(count), stage, roots) == (alias["count"], alias["stage"], original["root"])
        divergent = original["source"] + ".isolated-mismatch"
        columns = ",".join('"' + name + '"' for name in cases.COLUMNS["NpcCondition"] if name != "row_id")
        duplicate = f"INSERT INTO NpcCondition({columns}) SELECT {columns} FROM NpcCondition WHERE row_id=?"
        changes = {
            "ruleSource": ("UPDATE quest_rule_definition SET source=? WHERE quest_id=?", (divergent, key)),
            "questSource": ("UPDATE Quest SET src_file=? WHERE row_id=?", (divergent, quest_id)),
            "npcSource": ("UPDATE NpcCondition SET src_file=? WHERE row_id=?", (divergent, npc_id)),
            "count": ("UPDATE NpcCondition SET Value=? WHERE row_id=?", (str(int(count) + 1), npc_id)),
            "stage": ("UPDATE NpcCondition SET ApprovedStages=? WHERE row_id=?", (other["stage"], npc_id)),
            "duplicate": (duplicate, (npc_id,)),
        }
        changed = db.execute(*changes[mode]).rowcount
        assert changed == 1 and db.total_changes == 1
    return static_snapshot(file)


def static_snapshot(file):
    fixture.check_path(file)
    result = {}
    with cases.readonly(file) as db:
        db.execute("PRAGMA query_only=ON")
        for table in ("Quest", "NpcCondition", "quest_rule_definition"):
            rows = list(db.execute("SELECT * FROM " + table + " ORDER BY rowid"))
            result[table] = dict(rows=len(rows), sha256=fixture.digest(rows))
    return result
