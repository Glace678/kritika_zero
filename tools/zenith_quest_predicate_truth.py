# 【模块职责】独立读取原始任务树和静态资料，区分顶层白名单、子条件计数与已知 NPC 整键匹配。
# 【上游入口与下游输出】zenith_quest_predicates.py 调用，按正式来源优先级输出有序树及难度边界摘要。
# 【线程模型与不变量】单进程只读；拆分组合键仅查找来源，不代替游戏规则、发奖或修复。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增条件必须保留它的类型、值、顺序和父级；不得借计数推定通关。

from __future__ import annotations

from collections import Counter, defaultdict
import hashlib
import struct
from xml.etree import ElementTree

import zenith_quest_guards as guards
import zenith_quest_provenance as provenance
import zenith_quest_registration as registration
import zenith_quest_verify as verify
from zenith_quest_deltas import require


SECTIONS = ("AcceptCondition", "CompleteCondition", "QuestItemDropInfos")
TARGETS = "CompleteCondition/NpcConditions/item"
STAGES = "CompleteCondition/StageConditions/item/value"
DROPS = "QuestItemDropInfos/item"
EXPIRY = "CompleteCondition/IsAllowExpirableItems"
EXCLUSIVE = "AcceptCondition/InacceptableWhenCompleted"


def value(row, name):
    return provenance.value(row, name) or ""


def read_active(directory):
    definitions = {}
    seen = {}
    for path in registration.listed(directory):
        name = path.relative_to(directory).as_posix()
        for entry in ElementTree.parse(path).findall("Quests/item"):
            key = value(entry, "Id")
            require(key and "," not in key and entry.get("type") == provenance.QUEST_TYPE, "Invalid quest entry")
            if key not in definitions:
                definitions[key] = entry
                seen[key] = name
    return definitions, seen


def number(digest, scalar):
    digest.update(struct.pack(">i", scalar))


def feed(digest, text):
    raw = text.encode("utf-8")
    number(digest, len(raw))
    digest.update(raw)


def visit(digest, item):
    feed(digest, item.tag)
    feed(digest, item.get("type", ""))
    feed(digest, item.get("value", ""))
    number(digest, len(item))
    return 1 + sum(visit(digest, child) for child in item)


def section(name, definitions, origins):
    digest = hashlib.sha256()
    seen = 0
    nodes = 0
    for key in sorted(definitions):
        fields = definitions[key].findall(name)
        require(len(fields) <= 1, "Duplicate condition section")
        feed(digest, key)
        feed(digest, origins[key])
        number(digest, len(fields))
        if fields:
            seen += 1
            nodes += visit(digest, fields[0])
    return {"conditionSection": name, "entries": seen, "nodes": nodes, "digest": digest.hexdigest()}


def probes(name, enums):
    values = sorted(enums.values())
    if not name:
        return [values[0], values[-1]]
    index = values.index(enums[name])
    return values[max(index - 1, 0):index + 2]


def difficulties(definitions, enums):
    require(len(set(enums.values())) == len(enums) and min(enums.values()) == 0, "Ambiguous difficulties")
    digest = hashlib.sha256()
    accepted = 0
    denied = 0
    for key in sorted(definitions):
        name = value(definitions[key], "CompleteCondition/MinimumDifficulty")
        for wire in probes(name, enums):
            allowed = not name or wire >= enums[name]
            feed(digest, key)
            feed(digest, name)
            number(digest, wire)
            number(digest, int(allowed))
            if allowed:
                accepted += 1
            else:
                denied += 1
    return {
        "conditionRules": len(definitions), "enumSize": len(enums),
        "accepts": accepted, "denies": denied, "matrix": digest.hexdigest(),
    }


def shape_counts(definitions):
    shapes = Counter()
    for row in definitions.values():
        shapes["exclusionScalar"] += int(bool(value(row, EXCLUSIVE)))
        shapes["expiryFalse"] += int(value(row, EXPIRY).lower() == "false")
        for npc in row.findall(TARGETS):
            shapes["npc"] += 1
            shapes["npcWithoutType"] += int(value(npc, "Type") in {"", "NONE"})
            shapes["summoned"] += int(int(value(npc, "SummonNpcHuntingCount") or 0) > 0)
            shapes["npcComposite"] += int("|" in value(npc, "Key"))
        for drop in row.findall(DROPS):
            shapes["drop"] += 1
            shapes["dropComposite"] += int("|" in value(drop, "Key"))
        for stage in row.findall(STAGES):
            shapes["stage"] += 1
            shapes["multikill"] += int(stage.find("Multikills/item") is not None)
            shapes["hit"] += int(stage.find("GotHitBySpecificNpcs/item") is not None)
    return [{"conditionShape": k, "count": n} for k, n in sorted(shapes.items()) if n]


def exclusions(db, rules, definitions):
    rows, = db.execute("SELECT value FROM gameplay_setting WHERE key='progression.max_level'")
    maximum = int(rows[0])
    slots = {name for name, in db.execute("SELECT name FROM quest_equip_part_enum")}
    denied = {k for k, rule in rules.items() if rule.conditions or rule.rewards}
    for key, row in definitions.items():
        unlock = guards.condition_strings(row, "UnlockBasicEquipSlots", "CompleteReward")
        lower, _ = registration.level_bounds(value(row, "AcceptCondition/Level"))
        if lower > maximum or not unlock <= slots:
            denied.add(key)
    require(maximum > 0 and slots and denied, "Unexpected empty surface exclusions")
    return denied


def candidates(definitions):
    ignored = set()
    grouped = set()
    for key, row in definitions.items():
        for target in row.findall(TARGETS):
            kind = value(target, "Type").upper()
            count = int(value(target, "Value") or 0)
            summoned = int(value(target, "SummonNpcHuntingCount") or 0)
            if kind in {"", "NONE"} and max(count, summoned) > 0:
                ignored.add(key)
            if kind == "ID" and count > 0 and "|" in value(target, "Key"):
                grouped.add(key)
    return ignored, grouped


def graph(rules, definitions, denied):
    ignored, grouped = candidates(definitions)
    masks = {
        "topology": set(), "surface": denied, "nested": denied | ignored, "literal": denied | ignored | grouped,
    }
    reached = {name: guards.reached(rules, mask) for name, mask in masks.items()}
    rows = []
    for name, ids in reached.items():
        blocked = len(rules.keys() - masks[name] - ids)
        rows.append({"conditionGraph": name, "reached": len(ids), "blocked": blocked,
                     "digest": registration.digest(ids)})
    surface = reached["surface"]
    remaining = reached["literal"]
    direct = (ignored | grouped) & surface
    require(remaining <= reached["nested"] <= surface <= reached["topology"], "Non-monotone masks")
    return rows, {
        "previousSurface": len(surface), "unrepresentedNpcCounts": sorted(ignored),
        "compositeKeys": sorted(grouped), "directFromSurface": sorted(direct),
        "prerequisiteFallout": sorted(surface - remaining - direct), "literalCandidates": len(remaining),
        "uncertainExpiryFlags": sum(value(definitions[k], EXPIRY).lower() == "false" for k in remaining),
        "exclusionScalars": sum(bool(value(definitions[k], EXCLUSIVE)) for k in remaining),
        "boundary": "Literal matching uses observed IDs only. Exclusion and expiry flags need separate semantics.",
    }


def expiry(db, definitions):
    selected = {k: row for k, row in definitions.items() if value(row, EXPIRY).lower() == "false"}
    items = []
    for row in selected.values():
        items.extend(value(n, "key") for n in row.findall("CompleteCondition/Items/item"))
    ids = set(items)
    details = defaultdict(set)
    dated = set()
    sql = """
        SELECT Id,ExpireInfo_Type,ExpireInfo_DateInfo_Year,ExpireInfo_DateInfo_Month,
               ExpireInfo_DateInfo_Day,ExpireInfo_DateInfo_Hour,ExpireInfo_DateInfo_Minute
        FROM ItemInfo
    """
    for identifier, kind, *dates in db.execute(sql):
        if identifier in ids:
            details[identifier].add(kind)
            if any(dates):
                dated.add(identifier)
    require(ids == details.keys(), "Missing expiry item metadata")
    columns = {r[1] for r in db.execute("PRAGMA table_info(character_inventory)")}
    require("expire_time" in columns, "Inventory expiry field absent")
    kinds = Counter(value or "blank" for values in details.values() for value in values)
    return {
        "rules": len(selected), "categories": dict(Counter(value(row, "Category") for row in selected.values())),
        "references": len(items), "uniqueItems": len(ids), "itemSetSha256": registration.digest(ids),
        "definitionKinds": dict(kinds), "datedItems": len(dated),
        "boundary": "An expiry category alone does not assert an active timer, ownership or a blocked quest.",
    }


def composites(db, definitions, directory):
    prefixes = provenance.npc_prefixes(directory)
    npcs = {n for n, in db.execute("SELECT Id FROM Npc")}
    spawns = {n for n, in db.execute("SELECT NpcId FROM PopInfo")}
    targets = set(db.execute("""
        SELECT q.Id,n.Key FROM NpcCondition n JOIN Quest q ON n._parent_table='Quest'
        AND q.row_id=n._parent_row_id AND q.src_file=n.src_file WHERE instr(n.Key,'|')>0
    """))
    findings = []
    for key, row in sorted(definitions.items()):
        for path, name in ((TARGETS, "goal"), (DROPS, "drop")):
            for entry in row.findall(path):
                original = value(entry, "Key")
                if "|" in original:
                    findings.append(check_composite(key, name, original, prefixes, npcs, spawns, targets))
    return {
        "prefixes": len(prefixes), "sourcesSha256": provenance.NPC_SHA,
        "cases": findings, "boundary": "Components exist; this does not establish an OR or AND interpretation.",
    }


def check_composite(key, name, original, prefixes, npcs, spawns, targets):
    parts = original.split("|")
    values = set(parts)
    require(len(parts) == len(values) and "" not in values, "Ambiguous composite key")
    require(original not in prefixes | npcs | spawns, "Compound ID is an existing NPC; review analysis")
    require(values <= prefixes and values <= spawns, "Missing individual NPC source")
    if name == "goal":
        require((key, original) in targets, "Original NPC condition did not survive static import")
    return {
        "quest": key, "kind": name, "components": len(parts), "literalPresent": False,
        "npcListMatches": len(values & prefixes), "npcTableMatches": len(values & npcs),
        "popTableMatches": len(values & spawns), "keySha256": hashlib.sha256(original.encode("utf-8")).hexdigest(),
    }


def oracle(args):
    root = args.resource / "Common/Database"
    definitions, origins = read_active(root)
    runtime = verify.PRODUCTION / "org/jfzr/data/dao/QuestRuntimeDao.java"
    fields, digest = guards.read_guards(runtime)
    rules = guards.read_rules(args.seed, fields)
    require(rules.keys() == definitions.keys(), "Different active and stored keys")
    with provenance.readonly(args.seed) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA temp_store=MEMORY")
        enums = dict(db.execute("SELECT name,wire_value FROM stage_difficulty_enum"))
        denied = exclusions(db, rules, definitions)
        flags = expiry(db, definitions)
        grouped = composites(db, definitions, args.sdb)
    rows = [section(name, definitions, origins) for name in SECTIONS]
    rows.extend(shape_counts(definitions))
    rows.append(difficulties(definitions, enums))
    topology, projection = graph(rules, definitions, denied)
    rows.extend(topology)
    return {
        "sourceSha256": digest, "rows": rows, "filter": projection, "expiry": flags, "composites": grouped,
        "surfaceExclusionsSha256": registration.digest(denied), "surfaceExclusions": len(denied),
    }, ",".join(sorted(denied))
