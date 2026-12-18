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
MAX_XML_BYTES = 24 << 20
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
    raw = checked(root / "DropRuleInfos.xml", MAX_XML_BYTES)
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
    rows = []
    names = set()
    statistics = Counter()
    for element in xml(raw).iter("item"):
        if element.get("type") != "Apple::Sdb::ItemDropRule":
            continue
        keys = tuple(element.findall(field) for field in KEYS)
        require(all(len(values) == 1 for values in keys), "ambiguous XML rule key")
        key = tuple(values[0].attrib.get("value", "") for values in keys)
        require(all(key), "missing XML rule key")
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


def source(root, name, rows, authority, stage_names):
    path = root / name
    if not path.exists() and not path.is_symlink():
        return {"path": name, "authority": authority, "present": False}, frozenset()
    raw = checked(path, MAX_XML_BYTES)
    rules, names, fields = typed_rules(raw)
    unique_keys = len({key for key, fingerprint in rules})
    if authority == "cn_manifest":
        require(len(rules) == unique_keys, "repeated listed XML rule key")
    report = {"path": name, "authority": authority, "present": True, "sha256": digest(raw),
              "typed_rules": len(rules), "unique_composite_keys": unique_keys,
              "duplicate_key_rows": len(rules) - unique_keys,
              "unique_rule_names": len(names), "fields": dict(fields),
              "complete_rule_semantics_sha256": digest(serial(sorted(rules))),
              "stage_clear_name_overlap": len(names & stage_names),
              "native_probes": comparisons(rows, names, name)}
    return report, names


def clear_names(root):
    paths = tuple(sorted((root / "Stage").rglob("*.xml")))
    require(0 < len(paths) <= 900, "need original stage XML tree")
    names = set()
    total = 0
    projection = hashlib.sha256()
    for path in paths:
        raw = checked(path, MAX_XML_BYTES)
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
    listed = [report for report, _ in cited]
    excluded = [source(root, name, rows, "unlisted_not_usable", names)[0] for name in LEGACY]
    missing = [row["path"] for row in listed if not row["present"]]
    observed = set().union(*(keys for _, keys in cited))
    row_digest = hashlib.sha256()
    for key, payload in rows:
        row_digest.update(struct.pack(">iI", key, len(payload)))
        row_digest.update(payload)
    return {"cn_manifest_sha256": MANIFEST, "stage_files": count, "stage_inputs_sha256": fingerprint,
            "unique_stage_clear_ids": len(names), "uncovered_stage_clear_ids": len(names - observed),
            "listed": listed, "unlisted_controls": excluded,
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
    incomplete = result["missing_cn_includes"] or result["uncovered_stage_clear_ids"]
    return 3 if args.require_complete and incomplete else 0


if __name__ == "__main__":
    raise SystemExit(main())
