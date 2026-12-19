# 【模块职责】查询权威静态结算规则中的直接物品来源，不播种或读取玩家账本。
# 【上游入口与下游输出】从显式传入的已审核零用户库和四个键生成配方工坊 JSON。
# 【线程模型与不变量】单次只读查询；仅主结算池，按生产优先行和份额权重。
# 【安全修改指南】不定位怪物、VIP、分类池、动态补偿或实际概率；换库须重审。
"""Display direct base stage-clear item candidates for an exact stage or the registered stage list."""

import argparse
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import xml.etree.ElementTree as ET


CATALOG_SHA = "04f0ef161236594c40bcc4410fcf35910f220a478a6304be4518b97da8bb7e8c"
CATALOG_BYTES = 365_633_536
MAX_BROWSE_STAGES = 1024
SQL = """
    SELECT s.Level, r.rule_id, r.source, r.definition_xml
    FROM (SELECT Id, Level, StageClearRewardRule_Id FROM StageInfo
          WHERE Id = ? ORDER BY row_id LIMIT 1) AS s
    JOIN stage_settlement_rule r ON r.rule_id = s.StageClearRewardRule_Id
    JOIN stage_difficulty_rule d ON d.stage_id = s.Id AND d.difficulty = r.difficulty
    WHERE r.difficulty = ? AND r.clear_rank = ?
"""


BROWSE_SQL = """
    SELECT s.Id, s.Level, r.rule_id, r.source, r.definition_xml
    FROM StageInfo s
    JOIN (SELECT Id, min(row_id) AS first FROM StageInfo GROUP BY Id) chosen
        ON s.row_id = chosen.first
    JOIN stage_settlement_rule r ON r.rule_id = s.StageClearRewardRule_Id
    JOIN stage_difficulty_rule d ON d.stage_id = s.Id AND d.difficulty = r.difficulty
    WHERE r.difficulty = ? AND r.clear_rank = ?
    ORDER BY s.Id
"""


def field(element, path, default=""):
    """Read the same explicit value attribute used by the source records."""
    node = element.find(path)
    return default if node is None else node.get("value", default)


def bounds(value):
    """Accept only a transparent, ordered integer range."""
    match = re.fullmatch(r"\((\d+),(\d+)\)", value)
    if match is None:
        raise ValueError("Unsupported authored range")
    lo, hi = map(int, match.groups())
    if lo > hi:
        raise ValueError("Reversed authored range")
    return lo, hi


def includes_stage(entry, stage, level):
    """Keep the original stage-ID and level predicates; reject unfamiliar conditions."""
    condition = entry.find("DropCondition")
    if condition is None:
        return True
    if any(node.tag not in {"StageIds", "StageLevelRange"} for node in condition):
        return False
    named = condition.findall("StageIds/*")
    if named and stage not in {node.get("value") for node in named}:
        return False
    names = field(condition, "StageIds")
    interval = field(condition, "StageLevelRange")
    lo, hi = bounds(interval) if interval else (0, level)
    return (not names or stage in names.split("|")) and lo <= level <= hi


def direct_entries(xml, item):
    """Read explicit source entries without treating category, equipment or gold as item IDs."""
    rule = ET.fromstring(xml)
    if rule.findall("CategoryDropInfoIds/*") or field(rule, "CategoryDropInfoIds"):
        return []
    pool = rule.find("RandomDropInfo")
    if pool is None or Decimal(field(pool, "DropCount", "0").removesuffix("f")) <= 0:
        return []
    found = []
    for entry in pool.findall("DropInfos/item"):
        if (field(entry, "Id") or field(entry, "ItemId")) != item:
            continue
        weight = field(entry, "Probability", "0")
        numeric = Decimal(weight)
        if not numeric.is_finite() or numeric <= 0:
            continue
        lo, hi = bounds(field(entry, "DropCount") or "(1,1)")
        if hi:
            found.append((entry, {"weight": weight, "quantityMin": lo, "quantityMax": hi}))
    return found


def stage_entries(found, stage, level, difficulty, rank, rule_id, source):
    entries = []
    for node, amount in found:
        if includes_stage(node, stage, level):
            entries.append(dict(amount, stageId=stage, stageLevel=level, difficulty=difficulty,
                                clearRank=rank, ruleId=rule_id, source=source))
    if len(entries) > 1:
        raise ValueError("Ambiguous direct item entry")
    return entries


def validate_source(source):
    if not re.fullmatch(r"Item/DropRules/DropRules_[A-Za-z_]+\.xml", source):
        raise ValueError("Unapproved settlement provenance path")


def lookup(connection, item, stage, difficulty, rank):
    """Return a source row only for an unambiguous item and registered stage/difficulty."""
    if connection.execute("SELECT count(*) FROM ItemInfo WHERE Id=?", (item,)).fetchone()[0] != 1:
        return []
    rows = connection.execute(SQL, (stage, difficulty, rank)).fetchmany(2)
    if len(rows) > 1:
        raise ValueError("Ambiguous static settlement rule")
    if not rows:
        return []
    level, rule_id, source, xml = rows[0]
    validate_source(source)
    return stage_entries(direct_entries(xml, item), stage, int(level), difficulty, rank, rule_id, source)


def browse(connection, item, difficulty, rank):
    if connection.execute("SELECT count(*) FROM ItemInfo WHERE Id=?", (item,)).fetchone()[0] != 1:
        return [], 0
    found = []
    unknown_levels = 0
    seen = set()
    rule_cache = {}
    for row in connection.execute(BROWSE_SQL, (difficulty, rank)):
        stage, level, rule_id, source, xml = row
        if stage in seen or len(seen) >= MAX_BROWSE_STAGES:
            raise ValueError("Ambiguous or unbounded static stage list")
        seen.add(stage)
        if checked_sources(found, rule_cache, row, item, difficulty, rank):
            continue
        unknown_levels += 1
    return found, unknown_levels


def checked_sources(found, rule_cache, row, item, difficulty, rank):
    stage, level, rule_id, source, xml = row
    if not re.fullmatch(r"[0-9]{1,3}", str(level)):
        return False
    level = int(level)
    if not 1 <= level <= 150:
        return False
    key = rule_id, source
    if key not in rule_cache:
        validate_source(source)
        rule_cache[key] = direct_entries(xml, item)
    found.extend(stage_entries(rule_cache[key], stage, level, difficulty, rank, rule_id, source))
    return True


def fingerprint(path):
    """Reject unknown catalogs before opening SQLite."""
    if not path.is_file() or path.stat().st_size != CATALOG_BYTES:
        raise ValueError("Expected approved static catalog")
    with path.open("rb") as data:
        if hashlib.file_digest(data, "sha256").hexdigest() != CATALOG_SHA:
            raise ValueError("Static catalog fingerprint differs")


def main():
    """Export JSON only for an explicitly supplied immutable zero-user catalog."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("catalog", type=Path)
    for name in ("item", "stage", "difficulty", "rank"):
        parser.add_argument(name)
    args = parser.parse_args()
    path = args.catalog.resolve(strict=True)
    fingerprint(path)
    with sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True) as connection:
        result = query(connection, args)
    fingerprint(path)
    print(json.dumps(result, sort_keys=True))


def query(connection, args):
    browse_all = args.stage == "*"
    if browse_all:
        rows, unknown_levels = browse(connection, args.item, args.difficulty, args.rank)
    else:
        rows = lookup(connection, args.item, args.stage, args.difficulty, args.rank)
    report = {
        "schema": "zenith.settlement-drop-source.v1",
        "scope": "static-direct-base-settlement-only",
        "catalogSha256": CATALOG_SHA,
        "itemId": args.item,
        "entries": rows,
    }
    if browse_all:
        report.update(schema="zenith.settlement-drop-search.v2",
                      difficulty=args.difficulty, clearRank=args.rank, stageCount=len(rows),
                      unratedExcluded=unknown_levels)
    return report


if __name__ == "__main__":
    main()
