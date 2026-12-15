# 【模块职责】职业技能动作、可转移动作/技能、判定体声明来源核验，不把网络帧表冒充动画帧。
# 【上游入口与下游输出】只读 ClassInfo/Skill、ActionList、ActionCommandGroup、静态源表和协议调度清单。
# 【线程模型与不变量】单线程不可变快照；共享、跨所有者和无来源行与职业直属起手动作严格区分。
# 【安全修改指南（供人类与轻量 AI 阅读）】单个 ChangeTime 不能替代输入条件、动画、真实骨骼碰撞和完整占用时长。

from collections import Counter, defaultdict
from contextlib import closing
import json
import math
import os
from pathlib import Path
import sqlite3

from zenith_combat_catalog import Resources, file_hash, require, static_catalog, value


def scalar(entry, key):
    conflicts = {}
    result = value(entry, key, conflicts)
    require(not conflicts, "ambiguous group: " + key)
    return result


def groups(resources):
    root = resources.xml("ActionCommandGroup.xml").find("ActionCommandGroup")
    namespaces = {}
    for section in ("ActionGroups", "SkillGroups"):
        result = {}
        for entry in root.findall(section + "/item"):
            name = scalar(entry, "NewCommand")
            require(name and name not in result, "duplicate command " + name)
            result[name] = [dict(type=m.get("type", "").rsplit("::", 1)[-1],
                                 command=scalar(m, "Command"), next=scalar(m, "NextActionId"),
                                 skill=scalar(m, "SkillId"), by_type=scalar(m, "CommandIsSkillType"))
                            for m in entry.findall("CommandGroups/item")]
        namespaces[section] = result
    return namespaces


def protocol(root):
    source = root / "server/server-source/src/main"
    path = source / "resources/server_frame_schedule.tsv"
    rows = path.read_text(encoding="utf-8").splitlines()
    require(rows[0].strip() == "# reference_id\topcode\tnative_class", "frame schema changed")
    data = {}
    for text in rows[1:]:
        if not text or text.startswith("#"):
            continue
        ref, op, name = text.split("\t")
        require(int(ref) not in data and 0 <= int(op) <= 65535 and name, "bad schedule")
        data[int(ref)] = int(op)
    return dict(header=rows[0], lines=len(rows), rows=len(data), distinct_opcodes=len(set(data.values())),
                sha256=file_hash(path),
                java_sha256=file_hash(source / "java/org/jfzr/protocol/ServerFrameCatalog.java"),
                has_duration_fields=False)


def finite(text):
    try:
        number = float(text)
    except (TypeError, ValueError):
        return None
    return number if math.isfinite(number) else None


def declared_shape(kind, value_text):
    shape = {"BOX": 3, "SPHERE": 1}
    if kind not in shape or not value_text:
        return None
    raw = value_text.strip()
    if raw.startswith("(") and raw.endswith(")"):
        raw = raw[1:-1]
    numbers = [finite(text) for text in raw.split(",")]
    if len(numbers) != shape[kind] or not all(num is not None and num > 0 for num in numbers):
        return None
    return numbers


def projectile_sources(db, definitions):
    entries = defaultdict(list)
    query = """SELECT row_id,src_file,Id,SkillIds,AttackPowerRate,Collision_Type,Collision_Value,Duration
               FROM Projectile WHERE length(SkillIds)>0 ORDER BY src_file,CAST(_ordinal AS INTEGER),row_id"""
    for row, file, symbol, raw, rate, shape, payload, seconds in db.execute(query):
        for key in raw.split("|"):
            if key in definitions:
                entries[key].append(dict(row=row, file=file, id=symbol, sole_link=raw == key,
                                         rate=finite(rate), kind=shape, dimensions=declared_shape(shape, payload),
                                         seconds=finite(seconds)))
    return entries


def extra_skill_fields(resources, db):
    fields = ("Id", "NeedTarget", "AoeInfo/Radius", "AoeInfo/MaxRange", "SkillActivateCondition/Enable",
              "SkillActivateCondition/ScriptFuncName")
    return resources.compare(db, "Skill", "Skill", fields)


def action_files(resources):
    owner = {}
    commons = set()
    for path, tag in resources.listed("Action"):
        if path.startswith("Action/Player/"):
            require(tag.strip() not in owner, "duplicate owner")
            owner[tag.strip()] = path
        elif path in ("Action/CharacterCommon.xml", "Action/Common.xml"):
            commons.add(path)
    return owner, commons


def resolve_spelling(db, manifest):
    # Report, do not silently rewrite, the uniquely matched Windows case variant.
    by_fold = defaultdict(set)
    for (path,) in db.execute("SELECT DISTINCT src_file FROM ActionInfo WHERE src_file LIKE 'Action/Player/%'"):
        by_fold[path.casefold()].add(path)
    files = {}
    aliases = {}
    for key, path in manifest.items():
        matches = by_fold[path.casefold()]
        require(len(matches) == 1, "ambiguous action source " + path)
        [actual] = matches
        files[key] = actual
        if path != actual:
            aliases[path] = actual
    return files, aliases


def action_info(db, files):
    query = """SELECT row_id,src_file,Id,PlayTime,SpeedDependency,NextActionId,ExpectedHitCount
               FROM ActionInfo WHERE src_file LIKE 'Action/Player/%'
               OR src_file IN ('Action/CharacterCommon.xml','Action/Common.xml') ORDER BY row_id"""
    rows = defaultdict(list)
    index = {}
    for row, file, symbol, duration, speed, following, expected in db.execute(query):
        if file not in files:
            continue
        detail = dict(row=row, file=file, id=symbol, play_time=finite(duration), speed=speed, next=following,
                      expected_hits=expected)
        rows[symbol].append(detail)
        index[row] = detail
    return rows, index


def command_links(db, files, namespaces):
    connections = defaultdict(list)
    for table, section in (("LinkedAction", "ActionGroups"), ("LinkedSkill", "SkillGroups")):
        query = """SELECT c.src_file,c.Id,c.row_id,l.row_id,l.Command,l.NextActionId,l.SkillId,
                          l.StartTime,l.EndTime,l.ChangeTime,l.UseDefaultTimeType,l.UseGroupCommandType
                   FROM ActionCommand AS c JOIN """ + table + """ AS l
                   ON l._parent_table='ActionCommand' AND CAST(l._parent_row_id AS INTEGER)=c.row_id
                   AND l.src_file=c.src_file ORDER BY c.row_id, l.row_id"""
        for row in db.execute(query):
            file, name, parent, uid, command, following, skill, start, end, change, default, grouped = row
            if file not in files:
                continue
            explicit = (grouped or "").lower() == "true"
            count = len(namespaces[section].get(command, [])) if explicit else None
            connections[file, name].append(dict(table=table, parent=parent, row=uid, command=command,
                following=following, skill=skill, start=finite(start), end=finite(end), change=finite(change),
                default_time=default, group_entries=count))
    return connections


def bind(start, family, owner_path, common, actions):
    candidates = actions.get(start, ())
    direct = [record for record in candidates if record["file"] in family]
    if len(direct) == 1:
        return "class_or_root", direct[0]
    if direct:
        return "ambiguous_local", None
    if not candidates:
        return "missing", None
    if len(candidates) != 1:
        return "ambiguous_external", None
    item = candidates[0]
    if item["file"] == owner_path:
        return "skill_owner_only", item
    if item["file"] in common:
        return "global_only", item
    return "other_class_only", item


def link_evidence(start, links):
    if start is None:
        return dict(rows=0, skill_rows=0, action_rows=0, explicit_timing_rows=0)
    records = links.get((start["file"], start["id"]), ())
    skill_count = sum(edge["table"] == "LinkedSkill" for edge in records)
    explicit, within = 0, 0
    for edge in records:
        value = edge["change"]
        duration = start["play_time"]
        if value is not None and duration is not None and 0 <= value <= duration:
            within += 1
            if (edge["default_time"] == "false" and edge["start"] is not None and edge["end"] is not None
                    and 0 <= edge["start"] <= value <= edge["end"] <= duration):
                explicit += 1
    return dict(rows=len(records), skill_rows=skill_count, action_rows=len(records) - skill_count,
                in_start_interval=within, explicit_timing_rows=explicit)


def class_proof(cls, skills, files, common, actions, links, projectiles):
    family = {files[cls["code"]], files[cls["root"]]}
    evidence = {}
    for name in cls["candidates"]:
        skill = skills[name]
        kind, first = bind(skill["start"], family, files.get(skill["owner"]), common, actions)
        declared = {action for action in skill["actions"] if action}
        supported = []
        for symbol in sorted(declared):
            mode, found = bind(symbol, family, files.get(skill["owner"]), common, actions)
            if mode == "class_or_root" and (found["play_time"] or 0) > 0:
                supported.append(found["row"])
        shape_count = sum(row["dimensions"] is not None for row in projectiles.get(name, ()))
        evidence[name] = dict(kind=kind, start_row=first["row"] if first else None,
                              declared=len(declared), positive_local_actions=supported,
                              links=link_evidence(first, links), shape_declarations=shape_count)
    return evidence


def summary(roster, fields):
    kinds = Counter()
    details = Counter()
    for skills in roster.values():
        for key, proof in skills.items():
            kinds[proof["kind"]] += 1
            details["all_action_ids_with_positive_local_times"] += (
                proof["declared"] > 0 and len(proof["positive_local_actions"]) == proof["declared"])
            details["script_checks"] += fields[key]["SkillActivateCondition/Enable"].lower() == "true"
            details["aoe_radius"] += (finite(fields[key]["AoeInfo/Radius"]) or 0) > 0
            details["with_positive_shapes"] += proof["shape_declarations"] > 0
            if proof["kind"] == "class_or_root":
                details["local_with_skill_links"] += proof["links"]["skill_rows"] > 0
                details["local_with_action_links"] += proof["links"]["action_rows"] > 0
                details["local_with_fully_explicit_timing"] += proof["links"]["explicit_timing_rows"] > 0
    return dict(start_source=dict(kinds), evidence_counts=dict(details))


def audit(root):
    catalog = static_catalog(root)
    skills = catalog["skills"]
    resources = Resources(root / "runtime/Resource/Common/Database")
    namespaces = groups(resources)
    files, common = action_files(resources)
    db_path = root / "runs/static-only.db"
    with closing(sqlite3.connect(db_path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        files, aliases = resolve_spelling(db, files)
        all_files = set(files.values()) | common
        fields = extra_skill_fields(resources, db)
        projects = projectile_sources(db, skills)
        actions, index = action_info(db, all_files)
        links = command_links(db, all_files, namespaces)
    roster = {}
    for number, cls in catalog["classes"].items():
        roster[number] = class_proof(cls, skills, files, common, actions, links, projects)
    rows = {row: links.get((item["file"], item["id"]), []) for row, item in index.items()}
    group_counts = {k: dict(groups=len(v), entries=sum(len(x) for x in v.values())) for k, v in namespaces.items()}
    coverage = summary(roster, fields)
    require(sum(coverage["start_source"].values()) == catalog["counts"]["cast_edges"], "lost edges")
    return dict(scope="static declarations, not authenticated action timing or DPS",
                source_hash=catalog["seed_sha256"], xml_sha256=resources.files, protocol=protocol(root),
                group_counts=group_counts, counts=coverage, roster=roster, groups=namespaces, links=rows,
                source_case_changes=aliases, exact_source_starts=catalog["counts"]["unique_starts"],
                action_rows=index, skill_conditions=fields, projectiles=projects,
                blockers=["conditional change commands", "server schedule contains packets, not action frames",
                          "shape fields not bound to contact transforms", "missing safety-state lifetimes"])


if __name__ == "__main__":
    report = audit(Path(os.environ["P14_ROOT"]).resolve(strict=True))
    print(json.dumps(report, ensure_ascii=False, allow_nan=False))
