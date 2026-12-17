"""【模块职责】核对原始等级礼包规则，在只含指定静态行的新数据库中执行生产开包路径。
【上游入口与下游输出】输入审核过的只读静态目录库、编译类路径和全新测试目录；输出逐轮回执。
【线程模型与不变量】不接触玩家数据，不接受其他摘要的源库。顺序运行三个独立 JVM，保留失败。
【安全修改指南（供人类与轻量 AI 阅读）】每版先独立核对数量和每个闭区间；有时限的规则不能按永久奖励测试。
"""
import argparse
import collections
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import xml.etree.ElementTree as ET

PIN = "d13e909aef8f0268fdb70b418277a69def660258d987b052b2e43fc4dfe9a02a"

SCHEMA = """
CREATE TABLE game_character(id INTEGER PRIMARY KEY, class_id INT, level INT);
CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER);
CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT);
CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT);
CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT);
CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,
    MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL);
CREATE TABLE character_inventory(
    id INTEGER PRIMARY KEY, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT,
    item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT,
    equipped INT, tab INT, option_choice TEXT, UNIQUE(character_id,tab,slot_index));
CREATE TABLE gameplay_setting(key TEXT,value TEXT);
CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY,definition_xml TEXT);
CREATE TABLE consumable_package_definition(package_id TEXT PRIMARY KEY,definition_xml TEXT);
CREATE TABLE character_item_cooldown(character_id INT,category TEXT,expires_ms INT);
CREATE TABLE character_item_use_event(event_id TEXT, character_id INT,item_id TEXT,inventory_id INT,
    effect TEXT,result_detail TEXT);
CREATE TABLE zenith_level_case(owner INT PRIMARY KEY, source TEXT, level INT, expected TEXT, units INT, mode TEXT);
INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml');
INSERT INTO gameplay_setting VALUES('consumable.max_package_open','10');
"""

RULES = """
SELECT p.package_id,p.definition_xml,i.definition_xml
FROM consumable_package_definition p
JOIN consumable_item_definition i ON p.package_id=i.item_id
WHERE p.package_id IN (SELECT Id FROM ItemPackageInfo WHERE ItemPackageType='NORMAL')
ORDER BY p.package_id
"""


def need(ok, reason):
    if not ok:
        raise ValueError(reason)


def digest(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def one(conn, sql, params=()):
    rows = conn.execute(sql, params).fetchall()
    need(len(rows) == 1, "expected a unique static row")
    return rows[0]


def ranges(xml):
    result = {}
    points = []
    for group in xml.findall("PackageLists/item"):
        pair = re.fullmatch(r"\((\d+), (\d+)\)", group.find("LevelRange").get("value"))
        need(pair is not None, "unknown level band")
        first, last = (int(x) for x in pair.groups())
        need(1 <= first <= last <= 75, "range")
        options = group.findall("ContainedItems/item")
        need(len(options) == 1 and options[0].find("Probability").get("value") == "1", "probability")
        entries = options[0].findall("ItemList/item")
        need(len(entries) == 1 and entries[0].find("Count").get("value") == "1", "quantity")
        key = entries[0].find("Id").get("value")
        need(bool(key), "no reward")
        points.extend((first, last))
        for level in range(first, last + 1):
            need(level not in result, "overlap")
            result[level] = key
    return result, points


def enumerate_cases(items):
    discrete = set()
    cases = []
    for key, definition, _ in items:
        parsed = ET.fromstring(definition)
        if parsed.find(".//ExpireInfo") is not None:
            cases.append((key, 15, "", 1, "duration"))
            continue
        grants, edges = ranges(parsed)
        discrete.update(grants.values())
        for level in range(1, 76):
            cases.append((key, level, grants.get(level, ""), 1, "use"))
        for level in edges:
            cases.append((key, level, grants[level], 2, "batch"))
        for mode in ("selected", "full", "audit", "invalid-count", "wrong-key"):
            cases.append((key, edges[0], "", 1, mode))
    return discrete, cases


def setup(src, test):
    test.executescript(SCHEMA)
    warrior = one(src, "SELECT row_id,Id,ClassType FROM ClassInfo WHERE CAST(ClassType AS INT)=1")
    test.execute("INSERT INTO ClassInfo VALUES(?,?,?)", warrior)
    tab = one(src, "SELECT code,tab_value,scope FROM inventory_tab_map WHERE code='CONSUME_TAB'")
    need(tab == ("CONSUME_TAB", 1, "ROLE"), "unexpected tab")
    test.execute("INSERT INTO inventory_tab_map VALUES(?,?,?)", tab)
    source = src.execute(RULES).fetchall()
    need(len(source) == 25, "unexpected source version")
    for key, rule, item in source:
        test.execute("INSERT INTO consumable_item_definition VALUES(?,?)", (key, item))
        test.execute("INSERT INTO consumable_package_definition VALUES(?,?)", (key, rule))
    rewards, cases = enumerate_cases(source)
    copy_items(src, test, rewards | {row[0] for row in source})
    for owner, case in enumerate(cases, 1):
        add_case(test, owner, *case)
    totals = collections.Counter(c[-1] for c in cases)
    need((totals["duration"], totals["use"], totals["batch"]) == (21, 300, 62), "case coverage")
    need(sum(bool(c[2]) for c in cases) == 325 and len(cases) == 403, "grant count")
    test.commit()


def copy_items(src, test, keys):
    sql = """
        SELECT row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability
        FROM ItemInfo WHERE Id=?
    """
    for key in sorted(keys):
        row = one(src, sql, (key,))
        need(row[2] == "CONSUME_TAB", "unexpected target tab")
        test.execute("INSERT INTO ItemInfo VALUES(?,?,?,?,?,?,?)", row)


def add_case(db, owner, key, level, reward, units, mode):
    db.execute("INSERT INTO game_character VALUES(?,1,?)", (owner, level))
    db.execute("INSERT INTO zenith_level_case VALUES(?,?,?,?,?,?)", (owner, key, level, reward, units, mode))
    capacity = 32 if mode == "full" else 1
    for slot in range(capacity):
        db.execute("""
            INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
                item_id,item_row_id,grade,durability,stack_count,equipped,tab)
            SELECT ?,?,?,?,0,Id,row_id,Grade,0,3,0,1 FROM ItemInfo WHERE Id=?
            """, (owner, slot, slot, 100 * owner + slot, key))


def run(args):
    raw = args.catalogue.absolute()
    need(raw.is_file() and raw.resolve() == raw and digest(raw) == PIN, "only the matching static projection")
    need(all(Path(x).is_absolute() for x in args.classpath.split(os.pathsep)), "use absolute classpath")
    out = args.output.absolute()
    need(not out.exists() and out.parent.resolve(strict=True) == out.parent, "new dedicated directory required")
    out.mkdir(mode=0o700)
    prototype = out / "test-input.sqlite"
    uri = raw.as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as src, closing(sqlite3.connect(prototype)) as dst:
        src.execute("PRAGMA query_only=ON")
        setup(src, dst)
    template = digest(prototype)
    pids = set()
    for index in range(1, 4):
        pids.add(replay(args, out, index, template))
    need(len(pids) == 3 and template == digest(prototype) and digest(raw) == PIN, "changed input or PID")
    with (out / "summary.json").open("x", encoding="utf-8") as dst:
        json.dump(dict(pids=sorted(pids), template=template, static=PIN, formal_acceptance=False,
                       client=False, protocol=False, synthetic_inventory=True, legacy=args.legacy), dst, indent=2)


def replay(args, root, index, template):
    suite = "current"
    if args.legacy:
        suite = "legacy"
    cmd = ["java", "-Xms64m", "-Xmx512m", "-XX:ActiveProcessorCount=1", "-XX:-UsePerfData",
           f"-Djava.io.tmpdir={root}", f"-Djfzr.log.dir={root}", "-cp", args.classpath,
           "LevelPackageReceipt", f"test-{index}.sqlite", template, suite]
    env = os.environ.copy()
    env.pop("JAVA_TOOL_OPTIONS", None)
    path = root / f"run-{index}.log"
    with path.open("xb") as stream:
        proc = subprocess.Popen(cmd, cwd=root, env=env, stdout=stream, stderr=subprocess.STDOUT)
        need(proc.wait() == 0, "inspect " + path.name)
    need("PASS " + suite + " 403" in path.read_text(encoding="utf-8"), "unexpected coverage")
    return proc.pid


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--catalogue", type=Path, required=True)
    ap.add_argument("--output", type=Path, required=True)
    ap.add_argument("--classpath", required=True)
    ap.add_argument("--legacy", action="store_true", help="only for the unmodified parent build")
    run(ap.parse_args())


if __name__ == "__main__":
    main()
