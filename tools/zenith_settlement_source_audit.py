# 【模块职责】复查国服掉落清单与另一份原生静态 SDB 的证据边界；不生成可上线结算规则。
# 【上游入口与下游输出】固定版本的 XML 和 DropRuleInfos.db 进入独立只读检查，报告只含摘要与覆盖。
# 【线程模型与不变量】不连接游戏存档，不解码未定型 BLOB，不保留具体物品名、原规则、字段值。
# 【安全修改指南（供人类与轻量 AI 阅读）】字符串命中仅是诊断；不得把 SDB 推定为 CN 或替换原清单。
from __future__ import annotations

import argparse
from collections import Counter
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import sqlite3
import struct
from xml.etree import ElementTree

from zenith_sdb_gate import TWO, sdbm


NATIVE = "6b9820c3e3025d717ec53283407a665208d23d8fd388b2eaa64062304a04184f"
MANIFEST = "697afc0b4f0cb6142894e7f3adeb3973f5211371eb391d3d344f1ef5bb8ffbdd"
KEYS = ("DropRuleName", "Difficulty", "Rank")
LEGACY = ("Item/DropRules.xml", "Item/DropRules/DropRules_Doomdesert_KR.xml")
MAX_XML_BYTES = 96 << 20
MAX_SMALL_XML_BYTES = 24 << 20
MAX_STAGE_XML_BYTES = 384 << 20


def require(ok, description):
    if not ok:
        raise ValueError(description)


def checked(path, limit):
    require(path.is_file() and path.resolve() == path, "need direct static regular file")
    require(0 < path.stat().st_size <= limit, "wrong static file size")
    return path.read_bytes()


def digest(value):
    return hashlib.sha256(value).hexdigest()


def xml(raw):
    # Accept no DTD here rather than interpreting unknown declarations in the audit.
    no_nulls = raw.replace(b"\0", b"")
    require(b"<!DOCTYPE" not in no_nulls, "DTD not accepted")
    return ElementTree.fromstring(raw)


def manifest(root):
    raw = checked(root / "DropRuleInfos.xml", MAX_SMALL_XML_BYTES)
    require(digest(raw) == MANIFEST, "unknown manifest version")
    index = xml(raw).find("./ItemDropRuleInfos")
    require(index is not None, "missing drop rule include index")
    paths = []
    for entry in index:
        name = entry.attrib.get("value", "")
        require(entry.tag == "item" and entry.attrib.get("type") == "resource", "non-resource include")
        prefix = "/Database/"
        require(name.startswith(prefix), "non-catalog include")
        relative = name.removeprefix(prefix)
        require(re.fullmatch(r"Item/(?:DropRules/)?[A-Za-z0-9_]+\.xml", relative), "invalid include name")
        require(PurePosixPath(relative).as_posix() == relative, "noncanonical include")
        require(relative not in paths and relative not in LEGACY, "foreign or repeated include")
        paths.append(relative)
    require(len(paths) == 9, "unexpected include count")
    return paths


def native(path):
    initial = checked(path, 2 << 20)
    require(path.name == "DropRuleInfos.db" and digest(initial) == NATIVE, "unknown static SDB edition")
    require(all(not Path(str(path) + ext).exists() for ext in ("-wal", "-shm", "-journal")), "close source")
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        require(db.execute("PRAGMA integrity_check").fetchall() == [("ok",)], "SDB integrity check")
        require(db.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
                == [("DropRuleInfos",)], "unexpected static tables")
        columns = db.execute("SELECT name,type,pk FROM pragma_table_info('DropRuleInfos') ORDER BY cid")
        require(tuple(columns) == TWO, "not the versioned index schema")
        rows = tuple(db.execute("SELECT Hash, SerializedBinary FROM DropRuleInfos ORDER BY Hash"))
    require(len(rows) == 174 and len({key for key, payload in rows}) == 174, "unexpected domain size")
    require(all(type(key) is int and -(2**31) <= key < 2**31 and type(body) is bytes and len(body) == 1024
                for key, body in rows), "unknown native record container")
    require(digest(checked(path, 2 << 20)) == NATIVE, "original binary changed")
    return rows


def semantic(element):
    content = (element.text or "").strip()
    trailing = (element.tail or "").strip()
    return [element.tag, sorted(element.attrib.items()), content, trailing, [semantic(child) for child in element]]


def serial(value):
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def typed_rules(raw):
    return rule_summary(xml(raw).iter("item"))


def rule_identity(element, unkeyed):
    keys = tuple(element.findall(field) for field in KEYS)
    require(all(len(values) <= 1 for values in keys), "ambiguous XML rule key")
    if unkeyed is None:
        require(all(keys), "ambiguous XML rule key")
    result = tuple(group[0].get("value", "") if group else "" for group in keys)
    if all(result):
        return result
    if unkeyed is None:
        raise ValueError("missing XML rule key")
    if result[0]:
        unkeyed.add(result[0])
    return None


def rule_summary(elements, unkeyed=None):
    rows = []
    names = set()
    statistics = Counter()
    for element in elements:
        if element.get("type") != "Apple::Sdb::ItemDropRule":
            continue
        key = rule_identity(element, unkeyed)
        if key is None:
            statistics["no_complete_key"] += 1
            continue
        rows.append((key, digest(serial(semantic(element)))))
        names.add(key[0])
        statistics.update(child.tag for child in element)
    require(rows, "no established XML item drop rules")
    return rows, names, statistics


def comparisons(rows, names, path):
    blobs = tuple(body for key, body in rows)
    keys = {key for key, body in rows}
    observed = dict(
        bare_name_sdbm_hits=sum(sdbm(name) in keys for name in names),
        terminated_utf16_name_hits=sum(text_present(blobs, name) for name in names),
        include_path_substring_rows=sum(any(path.encode(form) in body for form in ("utf-8", "utf-16-le"))
                                        for body in blobs),
    )
    return observed


def text_present(blobs, name):
    encoded = name.encode("utf-16-le") + b"\0\0"
    return any(encoded in body for body in blobs)


def events_with_tail(parser, pending, final):
    for event in parser.read_events():
        if pending:
            yield pending.pop()
        pending.append(event)
    if final and pending:
        yield pending.pop()


def drain_elements(events, stack, retained):
    for event, item in events:
        if event == "start":
            stack.append(item)
            if item.tag == "item" and item.get("type") == "Apple::Sdb::ItemDropRule":
                require(not retained, "nested XML drop rule")
                retained.append(item)
            continue
        if retained and retained[-1] is item:
            yield retained.pop()
        if not retained:
            if len(stack) > 1:
                stack[-2].remove(item)
            item.clear()
        stack.pop()


def streamed_elements(path, checksum):
    require(path.is_file() and path.resolve() == path, "need direct static regular file")
    size = path.stat().st_size
    require(0 < size <= MAX_XML_BYTES, "wrong static file size")
    parser = ElementTree.XMLPullParser(("start", "end"))
    stack, retained, pending = [], [], []
    tail = b""
    with path.open("rb") as source:
        remaining = size
        while remaining:
            block = source.read(min(remaining, 1 << 18))
            require(block, "static file size changed")
            remaining -= len(block)
            checksum.update(block)
            scan = tail + block.replace(b"\0", b"")
            require(b"<!DOCTYPE" not in scan, "DTD not accepted")
            tail = scan[-8:]
            parser.feed(block)
            yield from drain_elements(events_with_tail(parser, pending, False), stack, retained)
        require(not source.read(1), "static file size changed")
    parser.close()
    yield from drain_elements(events_with_tail(parser, pending, True), stack, retained)


def rule_duplicates(rules, wanted):
    meanings = {}
    for key, value in rules:
        if wanted is None or key[0] in wanted:
            meanings.setdefault(key, []).append(value)
    repeated = [values for values in meanings.values() if len(values) > 1]
    return {
        "rows": sum(len(values) for values in meanings.values()),
        "keys": len(meanings),
        "extra_rows": sum(len(values) - 1 for values in repeated),
        "conflicting_keys": sum(len(set(values)) > 1 for values in repeated),
    }


def source(root, name, rows, authority, stage_names):
    path = root / name
    require(path.is_relative_to(root), "rule path escapes catalog")
    if not path.exists() and not path.is_symlink():
        return {"path": name, "authority": authority, "present": False}, frozenset(), ()
    checksum = hashlib.sha256()
    unkeyed = set()
    rules, names, fields = rule_summary(streamed_elements(path, checksum), unkeyed)
    counts = rule_duplicates(rules, None)
    missing = fields.pop("no_complete_key", 0)
    report = {
        "path": name, "authority": authority, "present": True, "sha256": checksum.hexdigest(),
        "typed_rules": len(rules) + missing, "unique_composite_keys": counts["keys"],
        "duplicate_key_rows": counts["extra_rows"], "conflicting_keys": counts["conflicting_keys"],
        "unkeyed_rows": missing, "unkeyed_stage_names": len(unkeyed & stage_names),
        "unique_rule_names": len(names), "fields": dict(fields),
        "complete_rule_semantics_sha256": digest(serial(sorted(rules))),
        "stage_clear_name_overlap": len(names & stage_names),
        "native_probes": comparisons(rows, names, name),
    }
    return report, names, rules


def clear_names(root):
    paths = tuple(sorted((root / "Stage").rglob("*.xml")))
    require(0 < len(paths) <= 900, "need original stage XML tree")
    names = set()
    total = 0
    projection = hashlib.sha256()
    for path in paths:
        raw = checked(path, MAX_SMALL_XML_BYTES)
        total += len(raw)
        require(total <= MAX_STAGE_XML_BYTES, "stage XML audit budget exceeded")
        projection.update(bytes.fromhex(digest(raw)))
        if b"StageClearRewardRule" in raw.replace(b"\0", b""):
            collect_stage_names(xml(raw), names)
    require(names, "need named original stage reward references")
    return names, len(paths), projection.hexdigest()


def collect_stage_names(document, names):
    for entry in document.iter("StageClearRewardRule"):
        for field in ("Id", "VipAdditionalRewardId"):
            values = entry.findall(field)
            require(len(values) <= 1, "ambiguous stage clear reward")
            if values and values[0].get("value"):
                names.add(values[0].get("value"))


def audit(root, static):
    includes = manifest(root)
    rows = native(static)
    names, count, fingerprint = clear_names(root)
    cited = [source(root, name, rows, "cn_manifest", names) for name in includes]
    listed = [report for report, _, _ in cited]
    excluded = [source(root, name, rows, "unlisted_not_usable", names)[0] for name in LEGACY]
    missing = [row["path"] for row in listed if not row["present"]]
    observed = set().union(*(keys for _, keys, _ in cited))
    references = []
    for _, _, rules in cited:
        references.extend(rules)
    listed_keys = rule_duplicates(references, None)
    linked_keys = rule_duplicates(references, names)
    row_digest = hashlib.sha256()
    for key, payload in rows:
        row_digest.update(struct.pack(">iI", key, len(payload)))
        row_digest.update(payload)
    return {"cn_manifest_sha256": MANIFEST, "stage_files": count, "stage_inputs_sha256": fingerprint,
            "unique_stage_clear_ids": len(names), "uncovered_stage_clear_ids": len(names - observed),
            "listed": listed, "unlisted_controls": excluded, "listed_xml_keys": listed_keys,
            "stage_referenced_keys": linked_keys,
            "listed_unkeyed_rows": sum(row.get("unkeyed_rows", 0) for row in listed),
            "missing_cn_includes": missing, "native_file_sha256": NATIVE,
            "native_row_order_sha256": row_digest.hexdigest(), "native_rows": len(rows),
            "native_verified_typed_rows": 0, "native_region_verified": False,
            "native_role": "opaque_versioned_diagnostic_only", "formal_acceptance": False}


def main():
    parser = argparse.ArgumentParser(description="Read-only settlement evidence; no fallback or promotion")
    parser.add_argument("--xml-root", type=Path, required=True)
    parser.add_argument("--native", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--require-complete", action="store_true")
    args = parser.parse_args()
    root, binary, output = (item.absolute() for item in (args.xml_root, args.native, args.output))
    require(all(item.resolve() == item for item in (root, binary, output)), "direct paths required")
    require(not output.is_relative_to(root) and output != binary, "audit output must be outside originals")
    require(output.parent.stat().st_mode & 0o077 == 0, "use a private output directory")
    result = audit(root, binary)
    os.umask(0o077)
    with output.open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(result, stream, sort_keys=True, indent=2, ensure_ascii=False)
        stream.write("\n")
    print(f"Diagnostic: missing CN files={len(result['missing_cn_includes'])}, native={result['native_rows']}.")
    findings = strict_findings(result)
    if args.require_complete and findings:
        print("Incomplete:", ", ".join(findings))
        return 3
    return 0


def strict_findings(report):
    counts = {
        "missing_cn_includes": len(report["missing_cn_includes"]),
        "uncovered_stage_clear_ids": report["uncovered_stage_clear_ids"],
        "duplicate_xml_keys": report["listed_xml_keys"]["extra_rows"],
        "unkeyed_xml_rows": report["listed_unkeyed_rows"],
    }
    return [f"{kind}={count}" for kind, count in counts.items() if count]


if __name__ == "__main__":
    raise SystemExit(main())
