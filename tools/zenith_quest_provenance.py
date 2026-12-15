# 【模块职责】按父行与原序号对账任务、旧类型道具及掉落条目，避免把物品或多目标字符串当任务。
# 【上游入口与下游输出】由 zenith_quest_verify 读取 XML、隔离静态种子及 NpcList.db，只返回摘要与例外 ID。
# 【线程模型与不变量】只读 SQLite 和顺序解析；NPC 只验证标识前缀，不据此授予掉落或判定实际可达。
# 【安全修改指南（供人类与轻量 AI 阅读）】改动静态版本须另核对 NPC 来源 SHA，行数变化先检查源表而非改阈值。

from __future__ import annotations

from collections import Counter, defaultdict
from contextlib import closing
from dataclasses import dataclass, field
import hashlib
import json
from pathlib import Path
import sqlite3
import struct
from xml.etree import ElementTree


NPC_SHA = "3a83cb79987740129fc2743dd5191251e79fd1ddab23d740bb7403338d260fb8"
QUEST_TYPE = "Apple::StaticDatabase::Quest"
QUEST_SQL = "SELECT src_file, CAST(_ordinal AS INTEGER), Id, Category, Level FROM Quest"
ITEM_SQL = """
    SELECT src_file, CAST(_ordinal AS INTEGER), Id, Grade, ItemLevel
    FROM ItemInfo WHERE src_file LIKE 'Quest/%'
"""
DROP_SQL = """
    SELECT d.src_file, CAST(q._ordinal AS INTEGER), CAST(d._ordinal AS INTEGER),
           d.Type, d.Key, d.ItemId, d.Probability, d.Stages
    FROM QuestItemDropInfo d JOIN Quest q ON q.row_id=d._parent_row_id AND q.src_file=d.src_file
    WHERE d.src_file LIKE 'Quest/%' AND d._parent_table='Quest'
"""
ITEM_PATHS = (
    "AcceptCondition/Items", "CompleteCondition/Items", "AcceptReward/ItemsToGive",
    "CompleteReward/ItemsToGive", "CompleteReward/ItemsToRemove", "AcceptReward/ItemsToRemove",
    "AcceptReward/SelectableItems", "CompleteReward/SelectableItems",
)


@dataclass
class RawSources:
    quests: list = field(default_factory=list)
    items: list = field(default_factory=list)
    drops: list = field(default_factory=list)
    legacy_items: set = field(default_factory=set)
    containers: dict = field(default_factory=dict)


def value(entry, key):
    child = entry.find(key)
    return None if child is None else child.get("value")


def collect(raw, source, container, index, row):
    identifier = value(row, "Id")
    if row.get("type") != QUEST_TYPE:
        if container != "Items" or row.get("type") not in {"Apple::ItemInfo", "Apple::Sdb::ItemInfo"}:
            raise ValueError("Unexpected item source: " + source)
        raw.items.append((source, index, identifier, value(row, "Grade"), value(row, "ItemLevel")))
        return
    category = value(row, "Category")
    if container == "Items" and not category:
        raw.legacy_items.add(identifier)
    elif container != "Quests" or not category:
        raise ValueError("Unrecognised legacy quest: " + source)
    raw.quests.append((source, index, identifier, category, value(row, "Level")))
    for ordinal, drop in enumerate(row.findall("QuestItemDropInfos/item")):
        stages = "|".join(entry.get("value") for entry in drop.findall("Stages/item")) or None
        raw.drops.append((
            source, index, ordinal, value(drop, "Type"), value(drop, "Key"), value(drop, "ItemId"),
            value(drop, "Probability"), stages,
        ))


def load_xml(resource):
    root = resource / "Common/Database"
    raw = RawSources()
    for path in sorted((root / "Quest").glob("*.xml")):
        if path.is_symlink() or not path.resolve().is_relative_to(root.resolve()):
            raise ValueError("Do not follow external XML")
        source = path.relative_to(root).as_posix()
        document = ElementTree.parse(path).getroot()
        if len(document) != 1:
            raise ValueError("Expected one quest container in " + source)
        group = document[0]
        raw.containers[source] = {"container": group.tag, "rows": len(group)}
        for index, row in enumerate(group):
            collect(raw, source, group.tag, index, row)
    return raw


def compare(db, expected, sql, label):
    rows = Counter(db.execute(sql))
    if rows != Counter(expected):
        raise ValueError(f"{label} source/ordinal/field mismatch")
    encoded = json.dumps(sorted(expected), ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return {"matched": len(expected), "sha256": hashlib.sha256(encoded).hexdigest()}


def readonly(path):
    return closing(sqlite3.connect(path.resolve(strict=True).as_uri() + "?mode=ro&immutable=1", uri=True))


def header(data, expected):
    length = struct.unpack_from("<I", data)[0]
    end = 4 + 2 * length
    if length < 2 or end > len(data) or data[end - 2:end] != bytes(2):
        raise ValueError("Invalid NPC ID header")
    chars = data[4:end - 2]
    number = 0
    for unit, in struct.iter_unpack("<H", chars):
        if not unit:
            raise ValueError("Embedded zero in NPC key")
        number = (65599 * number + unit) & 0xFFFFFFFF
    if number != (expected & 0xFFFFFFFF):
        raise ValueError("NpcList hash mismatch")
    return chars.decode("utf-16-le")


def npc_prefixes(directory):
    path = directory / "NpcList.db"
    if path.is_symlink() or not path.is_file():
        raise ValueError("Select a direct NpcList.db")
    with path.open("rb") as data:
        if hashlib.file_digest(data, "sha256").hexdigest() != NPC_SHA:
            raise ValueError("Wrong NpcList version")
    with readonly(path) as db:
        names = set()
        for expected, data in db.execute("SELECT Hash, SerializedBinary FROM NpcList"):
            identifier = header(data, expected)
            if identifier in names:
                raise ValueError("Duplicate NPC identity")
            names.add(identifier)
    return names


@dataclass
class Links:
    items: set
    stages: set
    xml_npcs: set
    sdb_npcs: set
    ranks: set
    counts: Counter = field(default_factory=Counter)
    issues: dict = field(default_factory=lambda: defaultdict(list))


def names(db, sql):
    return {value for value, in db.execute(sql) if value}


def check_npc(links, quest, kind, row):
    guard = (value(row, "Type") or "").upper()
    target = value(row, "Key") or ""
    links.counts[kind + ".rows"] += 1
    if guard == "RANK" and target in links.ranks:
        links.counts[kind + ".rank"] += 1
        return
    if guard != "ID":
        reason = "summons" if value(row, "SummonNpcHuntingCount") else "noIdOrRank"
        links.issues[kind + "." + reason].append(quest)
        return
    if target in links.xml_npcs:
        links.counts[kind + ".staticNpc"] += 1
    elif target in links.sdb_npcs:
        links.counts[kind + ".sdbOnly"] += 1
    elif "|" in target and set(target.split("|")) <= links.sdb_npcs:
        links.issues[kind + ".compositeLiteral"].append(quest)
    else:
        links.issues[kind + ".unresolvedNpc"].append(quest)


def check_stage(links, quest, kind, stages):
    for stage in stages:
        links.counts[kind + ".stageRefs"] += 1
        if stage.get("value") not in links.stages:
            links.issues[kind + ".unresolvedStage"].append(quest)


def check_items(links, quest, root):
    needs = set()
    for path in ITEM_PATHS:
        for ref in root.findall(path + "/item/key"):
            item = ref.get("value")
            if path == "CompleteCondition/Items":
                needs.add(item)
            links.counts[path] += 1
            if item not in links.items:
                links.issues["unresolved." + path].append(quest)
    for drop in root.findall("QuestItemDropInfos/item"):
        item = value(drop, "ItemId")
        if item not in needs:
            links.issues["drop.notRequired"].append({"quest": quest, "item": item})
        if item not in links.items:
            links.issues["drop.noItemInfo"].append({"quest": quest, "item": item})
        check_npc(links, quest, "drop", drop)
        check_stage(links, quest, "drop", drop.findall("Stages/item"))


def audit_references(db, raw, npcs):
    links = Links(
        names(db, "SELECT DISTINCT Id FROM ItemInfo"), names(db, "SELECT DISTINCT Id FROM StageInfo"),
        names(db, "SELECT DISTINCT Id FROM Npc"), npcs, names(db, "SELECT DISTINCT Rank FROM Npc"),
    )
    sql = "SELECT quest_id, definition_xml FROM quest_rule_definition ORDER BY quest_id"
    for quest, definition in db.execute(sql):
        if quest in raw.legacy_items:
            raise ValueError("Legacy inventory item treated as an active quest")
        root = ElementTree.fromstring(definition)
        check_items(links, quest, root)
        for goal in root.findall("CompleteCondition/NpcConditions/item"):
            check_npc(links, quest, "goal", goal)
            check_stage(links, quest, "goal", goal.findall("ApprovedStages/item"))
    return {
        "npcListSha256": NPC_SHA,
        "npcPrefixOnly": len(npcs),
        "legacyItemsWithoutItemInfo": sorted(raw.legacy_items - links.items),
        "counts": dict(links.counts),
        "exceptions": dict(links.issues),
    }


def report(resource: Path, directory: Path, seed: Path):
    if seed.name != "static-only.db":
        raise ValueError("Only an isolated, static-only seed is permitted")
    raw = load_xml(resource)
    npcs = npc_prefixes(directory)
    with readonly(seed) as db:
        return {
            "scope": "Identity fields only; NPC prefix and references, not gameplay or item delivery.",
            "containers": raw.containers,
            "questIdentity": compare(db, raw.quests, QUEST_SQL, "Quest"),
            "itemIdentity": compare(db, raw.items, ITEM_SQL, "ItemInfo"),
            "dropIdentity": compare(db, raw.drops, DROP_SQL, "QuestItemDropInfo"),
            "questRowsWithCategory": sum(1 for row in raw.quests if row[3]),
            "legacyItemIdsInQuestTable": len(raw.legacy_items),
            "legacyMappedToQuestItemInfo": len(raw.legacy_items.intersection(row[2] for row in raw.items)),
            "enabledRuleReferences": audit_references(db, raw, npcs),
        }
