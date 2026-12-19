# 【模块职责】用原生 XML 导入器构建隔离的国服物品证据库；重复定义一律不得进入运行库。
# 【上游入口与下游输出】读用户已审清单和同版 DBList/ItemList，写私有新目录和静态回执。
# 【线程模型与不变量】顺序导入；源原样只读，已有玩家库不被打开或覆盖。
# 【安全修改指南】不得按顺序选重复项、改写原件或去掉旧静态库哈希和零玩家检查。
"""Build private original-source evidence, never a deployable gameplay catalog."""

from __future__ import annotations

import argparse
from collections import defaultdict
from contextlib import closing
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import sys
from xml.etree import ElementTree as ET

from zenith_import_reviewed_cn import (
    CATALOG, MAX_XML, ROOT, file_sha, invoke, need, plain_file, sha,
    verify_empty_tables, write_json,
)

BASE_SHA = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e"
BASE_SIZE = 151_207_936
META_LIMIT = 1 << 20
ITEM_LIMIT = 96 << 20
MIN_FREE = 192 << 20
MAX_SELECTED = 8
MAX_TOTAL = 96 << 20
MANIFEST = ("DBList.xml", "ItemList.xml")
SELECTED = ("Item/CN_CashConsume.xml", "Item/CN_CashConsume_02.xml")
TARGETS = {
    "CN_Box_72x_Spec_EStone_Box_01_Bind": SELECTED[0],
    "Rg09_EnhnaceStone10_Bind": SELECTED[0],
    "CN_BundleBox_Reid_Reas_03_Bind": SELECTED[1],
}
XML_ITEM = re.compile(r"Item/[a-zA-Z0-9_-]+\.xml\Z")
HEX = re.compile("[0-9a-f]{64}")


def strict_digest(path, digest, limit, expected_size=None):
    size = plain_file(path, limit)
    need(expected_size in (None, size) and HEX.fullmatch(digest), "bad reviewed input size or pin")
    need(file_sha(path) == digest, "reviewed input hash mismatch: " + path.name)
    return size


def owner_files(meta, digest):
    strict_digest(meta, digest, META_LIMIT)
    doc = json.loads(meta.read_bytes())
    need(doc["owner_original_private_only"] is True, "original source must be marked private")
    prefix = "Resource/Common/Database/"
    files = {}
    for row in doc["files"]:
        name = row["path"]
        need(name.startswith(prefix), "owner manifest outside catalog")
        name = name.removeprefix(prefix)
        need(name not in files, "duplicate owner manifest path")
        files[name] = row
    return files


def catalog_sources(args):
    root = args.resource / CATALOG
    files = owner_files(args.owner_manifest, args.owner_manifest_sha256)
    names = tuple(args.item or SELECTED)
    need(0 < len(names) <= MAX_SELECTED and len(names) == len(set(names)), "duplicate or excess XML")
    need(all(XML_ITEM.fullmatch(name) for name in names), "not a loose Item XML path")
    need(all(name in files for name in (*MANIFEST, *names)), "selected file not reviewed in owner manifest")
    recorded = {}
    for name in (*MANIFEST, *names):
        record = files[name]
        selected_path = root / name
        size = strict_digest(selected_path, record["sha256"], ITEM_LIMIT, record["bytes"])
        recorded[name] = {"path": selected_path, "sha256": record["sha256"], "bytes": size}
    need(sum(row["bytes"] for row in recorded.values()) <= MAX_TOTAL, "selected XML budget exceeded")
    expected = {node.get("value") for node in ET.parse(root / MANIFEST[0]).findall("./DatabaseList/ItemInfoPath")}
    need(expected == {"/Database/ItemList.xml"}, "different DBList item entry")
    paths = [node.get("value") for node in ET.parse(root / MANIFEST[1]).findall("./ItemList/item")]
    need(all(paths.count("/Database/" + name) == 1 for name in names), "item XML not uniquely referenced")
    return names, recorded


def read_only(path):
    db = sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)
    db.execute("PRAGMA query_only=ON")
    db.execute("PRAGMA trusted_schema=OFF")
    return db


def checked_base(path, inputs):
    need(path.name == "reviewed-catalog.db", "expected only the approved static base")
    strict_digest(path, BASE_SHA, BASE_SIZE, BASE_SIZE)
    wal = path.with_name(path.name + "-wal")
    need(not wal.exists() or wal.stat().st_size == 0, "approved base has uncheckpointed writes")
    with closing(read_only(path)) as db:
        verify_empty_tables(db)
        originals = dict(db.execute("SELECT source_file,sha256 FROM sdb_source_import_state"))
        need(all(originals.get(name) == inputs[name]["sha256"] for name in MANIFEST),
             "base uses a different DBList or ItemList")
        ids = {item for item, in db.execute("SELECT Id FROM ItemInfo WHERE Id IS NOT NULL")}
        need(len(ids) > 0, "invalid base item keys")
    return ids, originals


def raw_items(path):
    items = defaultdict(list)
    stack = []
    root = None
    for action, node in ET.iterparse(path, events=("start", "end")):
        if action == "start":
            stack.append(node.tag)
            if root is None:
                root = node
            continue
        if len(stack) == 3:
            need(stack == ["allm", "Items", "item"] and node.get("type") == "Apple::ItemInfo",
                 "not an authorised top-level ItemInfo source")
            keys = node.findall("Id")
            need(len(keys) == 1 and bool(keys[0].get("value")), "unknown ItemInfo identity")
            saved_tail = node.tail
            node.tail = None
            items[keys[0].get("value")].append(sha(ET.tostring(node, encoding="utf-8")))
            node.tail = saved_tail
            root[0].remove(node)
        stack.pop()
    need(root is not None and root.tag == "allm" and len(root) == 1 and root[0].tag == "Items",
         "unknown ItemInfo document structure")
    need(items, "empty ItemInfo source")
    return items


def conflict_summary(wanted, inventory, baseline_ids, stamps):
    duplicates = {}
    shared = defaultdict(list)
    prior = {}
    for name, items in inventory.items():
        need(name not in stamps, "existing item XML source cannot be added again")
        duplicates[name] = {key: {"rows": len(rows), "variants": len(set(rows))}
                            for key, rows in items.items() if len(rows) > 1}
        prior[name] = sorted(baseline_ids & items.keys())
        for key in items:
            shared[key].append(name)
    cross_file = {key: owners for key, owners in shared.items() if len(owners) > 1}
    unique_targets = {}
    for item, source in wanted.items():
        if source in inventory:
            unique = shared[item] == [source] and len(inventory[source].get(item, ())) == 1
            need(unique and item not in baseline_ids,
                 "specified reward no longer uniquely attributed to its reviewed source")
            unique_targets[item] = source
    return {"within_files": duplicates, "cross_files": cross_file, "base_collisions": prior,
            "target_sources": unique_targets}


def stage_originals(work, inputs):
    tree = work / "Resource" / CATALOG
    for name, selected in inputs.items():
        target = tree / name
        target.parent.mkdir(parents=True, exist_ok=True)
        # Both names live in the private same-device workspace. Never chmod a shared inode.
        os.link(selected["path"], target, follow_symlinks=False)


def check_originals(work, inputs):
    for name, row in inputs.items():
        strict_digest(row["path"], row["sha256"], ITEM_LIMIT, row["bytes"])
        mirror = work / "Resource" / CATALOG / name
        strict_digest(mirror, row["sha256"], ITEM_LIMIT, row["bytes"])
        need(mirror.samefile(row["path"]), "unexpected staging inode")


def database_report(work, inputs, inventory, goals):
    path = work / "reviewed-catalog.db"
    plain_file(path, 256 << 20)
    for suffix in ("-journal", "-shm", "-wal"):
        need(not path.with_name(path.name + suffix).exists(), "unexpected SQLite side file")
    with closing(read_only(path)) as db:
        need(db.execute("PRAGMA integrity_check").fetchall() == [("ok",)], "invalid SQLite integrity")
        players = verify_empty_tables(db)
        stamps = dict(db.execute("SELECT source_file,sha256 FROM sdb_source_import_state"))
        need(stamps == {name: row["sha256"] for name, row in inputs.items()}, "wrong production source stamps")
        source_counts = dict(db.execute("SELECT src_file,COUNT(*) FROM ItemInfo GROUP BY src_file"))
        expected = {name: sum(map(len, items.values())) for name, items in inventory.items()}
        need(source_counts == expected, "production ItemInfo row totals differ from original XML")
        verify_item_identities(db, inventory)
        verify_goals(db, goals)
    return {"sqlite_sha256": file_sha(path), "row_counts": source_counts, "player_tables": players,
            "source_stamps": stamps, "unique_target_rows": len(goals)}


def verify_item_identities(db, inventory):
    selected_rows = db.execute("SELECT src_file,Id,COUNT(*) FROM ItemInfo GROUP BY src_file,Id")
    actual = {(source, item): count for source, item, count in selected_rows}
    expected = {(source, item): len(rows) for source, ids in inventory.items() for item, rows in ids.items()}
    need(actual == expected, "production ItemInfo identity/multiplicity differs from source")


def verify_goals(db, goals):
    for item, source in goals.items():
        rows = db.execute("SELECT src_file FROM ItemInfo WHERE Id=?", (item,)).fetchall()
        need(rows == [(source,)], "production importer did not resolve exactly one target definition")


def options():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("resource", "owner-manifest", "approved-base", "work", "jar", "java"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--owner-manifest-sha256", required=True)
    parser.add_argument("--jar-sha256", required=True)
    parser.add_argument("--item", action="append")
    parser.add_argument("--check-only", action="store_true")
    args = parser.parse_args()
    for key in ("resource", "owner_manifest", "approved_base", "work", "jar", "java"):
        path = getattr(args, key).absolute()
        need(path == path.resolve(), "indirect path not allowed: " + key)
        setattr(args, key, path)
    return args


def check_work(args):
    root = args.work
    inputs = (ROOT, args.resource, args.owner_manifest, args.approved_base, args.jar, args.java)
    need(not root.exists() and not root.is_symlink(), "fresh work directory required")
    need(root.parent.is_dir() and not root.is_relative_to(ROOT), "work outside repository required")
    need(not any(root.is_relative_to(path) or path.is_relative_to(root) for path in inputs),
         "work must not overlap an input")
    need(shutil.disk_usage(root.parent).free >= MIN_FREE, "insufficient private disk (192 MiB reserve)")
    need(root.parent.stat().st_dev == args.resource.stat().st_dev, "same-device input links required")
    strict_digest(args.jar, args.jar_sha256, MAX_XML)
    need(args.java.is_file(), "JDK missing")
    libraries = tuple(sorted((ROOT / "app/lib").glob("*.jar")))
    need(libraries, "classpath missing")
    for path in libraries:
        plain_file(path, MAX_XML)
    return libraries


def evidence_status(conflicts):
    original = any(conflicts["within_files"].values()) or conflicts["cross_files"]
    if original or any(conflicts["base_collisions"].values()):
        return "quarantined_original_duplicates"
    return "isolated_verified_only"


def main():
    args = options()
    names, inputs = catalog_sources(args)
    ids, stamps = checked_base(args.approved_base, inputs)
    inventory = {name: raw_items(inputs[name]["path"]) for name in names}
    conflicts = conflict_summary(TARGETS, inventory, ids, stamps)
    state = evidence_status(conflicts)
    result = {"status": state, "deployment_allowed": False, "conflicts": conflicts}
    if args.check_only:
        print(json.dumps(result, sort_keys=True, ensure_ascii=False))
        return 0
    libraries = check_work(args)
    args.work.mkdir(mode=0o700)
    stage_originals(args.work, inputs)
    expected_jars = {path: file_sha(path) for path in (args.jar, *libraries)}
    code = invoke(args, args.work, libraries)
    check_originals(args.work, inputs)
    need(all(file_sha(path) == digest for path, digest in expected_jars.items()), "build inputs changed")
    strict_digest(args.approved_base, BASE_SHA, BASE_SIZE, BASE_SIZE)
    result["import_exit"] = code
    result["originals_unchanged"] = True
    if code == 0:
        result["evidence"] = database_report(args.work, inputs, inventory, conflicts["target_sources"])
        (args.work / "reviewed-catalog.db").chmod(0o400)
    write_json(args.work / "quarantine-receipt.json", result)
    print(json.dumps({"status": state, "deployment_allowed": False, "import_exit": code}, sort_keys=True))
    return int(code != 0)


if __name__ == "__main__":
    os.umask(0o077)
    raise SystemExit(main())
