# 【模块职责】分块验证静态 SDB 每个 SQL 字段及存储类型的回读，并分开记录原件散列。
# 【上游入口与下游输出】由固定 138 库清单启动，只读原件，在内存回写，输出 JSON 门禁。
# 【线程模型与不变量】单进程、分块上限；未知键、空表、SQLite 页检查与真实 SDBM 分开。
# 【安全修改指南（供人类与轻量 AI 阅读）】保留 ClassId 和 NULL；先跑截断、错键和改值反例。
"""Read-only SDB corpus gate. Round trips through bounded in-memory SQLite."""

from contextlib import closing
from pathlib import Path
import argparse
import hashlib
import json
import os
import sys
import sqlite3
from struct import Struct, iter_unpack
import time


TWO = (("Hash", "INTEGER", 1), ("SerializedBinary", "BLOB", 0))
THREE = TWO + (("ClassId", "TEXT", 0),)
EXTRA = {"ActionList", "ActionCommandList"}
FIRST = {"ItemGrade", "SoundRuntimeEffects", "CinematicDialogInfo", "QuestList",
         "SubMissionInfo", "NpcList", "SpecialTimeAttackInfo"}
U32 = Struct("<I")
I64 = Struct("<q")
F64 = Struct("<d")
LIMIT = 4 * 1024 * 1024
TAGS = {type(None): b"N", bytes: b"B", str: b"T", int: b"I", float: b"R"}


def need(test, label):
    if not test:
        raise ValueError(label)


def sql_name(value):
    return '"' + value.replace('"', '""') + '"'


def safe_output(source, output):
    root = source.resolve(strict=True)
    need(not output.resolve().is_relative_to(root), "Output must be outside the static source tree")


def open_static(path):
    need(path.is_file() and not path.is_symlink(), "Expected regular static database")
    db = sqlite3.connect(path.resolve(strict=True).as_uri() + "?mode=ro&immutable=1", uri=True)
    db.execute("PRAGMA query_only=ON")
    db.execute("PRAGMA trusted_schema=OFF")
    return db


def sha(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def encode(values):
    out = bytearray()
    for val in values:
        kind = type(val)
        out += TAGS[kind]
        if kind is int:
            out += I64.pack(val)
        elif kind is float:
            out += F64.pack(val)
        elif kind is bytes or kind is str:
            data = val if kind is bytes else val.encode("utf-8")
            out += U32.pack(len(data))
            out += data
    return bytes(out)


def take(data, offset, count):
    need(count <= len(data) - offset, "Truncated value")
    return data[offset:offset + count], offset + count


def decode(image, columns):
    source = memoryview(image)
    values = []
    offset = 0
    for _ in range(columns):
        tag, offset = take(source, offset, 1)
        value, offset = field(tag, source, offset)
        values.append(value)
    need(offset == len(source), "Trailing encoded bytes")
    return tuple(values)


def field(tag, source, offset):
    if tag == b"N":
        return None, offset
    if tag == b"I" or tag == b"R":
        value, offset = take(source, offset, 8)
        return (I64 if tag == b"I" else F64).unpack(value)[0], offset
    need(tag == b"B" or tag == b"T", "Unknown SQLite storage tag")
    size, offset = take(source, offset, 4)
    data, offset = take(source, offset, U32.unpack(size)[0])
    result = data.tobytes()
    return (result if tag == b"B" else result.decode("utf-8")), offset


def sdbm(text):
    need(text and "\x00" not in text, "Invalid identity value")
    value = 0
    for unit, in iter_unpack("<H", text.encode("utf-16le")):
        value = (65599 * value + unit) & 0xffffffff
    return value if value < 0x80000000 else value - 0x100000000


def identity(blob, offset=0, allow_empty=False):
    allocation, offset = take(blob, offset, 4)
    count = U32.unpack(allocation)[0]
    need(count >= (1 if allow_empty else 2), "Empty identity")
    field_bytes, offset = take(blob, offset, 2 * count)
    need(field_bytes[-2:] == b"\x00\x00", "Missing identity terminator")
    text = bytes(field_bytes[:-2]).decode("utf-16le")
    need((text or allow_empty) and "\x00" not in text, "Invalid identity")
    return text, offset


def stage_name(blob):
    kind, offset = identity(blob)
    need(kind in {"STAGE", "PVP", "VILLAGE", "PVP_LOBBY"}, "Invalid stage kind")
    return identity(blob, offset)[0]


def stage_reference(file):
    with closing(open_static(file)) as db:
        result = {}
        query = db.execute("SELECT Hash,SerializedBinary FROM StageList ORDER BY Hash")
        for key, blob in query:
            name = stage_name(blob)
            need(key == sdbm(name) and key not in result, "StageList reference is not validated")
            result[key] = name
    return result


def contract(table):
    if table in FIRST:
        return "direct_string_sdbm"
    if table == "StageList":
        return "second_string_sdbm"
    if table == "StagePreloadingList":
        return "verified_stage_reference_sdbm"
    if table == "ClassPreloadingList":
        return "authored_integer_slot"
    if table == "ActionList":
        return "class_plus_action_sdbm"
    if table == "ActionCommandList":
        return "class_plus_prefix_observed"
    return "unknown"


def compound(kind, key, blob, owner):
    need(type(owner) is str and owner, "Missing independent ClassId column")
    suffix, _ = identity(blob, allow_empty=True)
    if sdbm(owner + suffix) != key:
        return "mismatch"
    if kind == "class_plus_prefix_observed":
        return "composite_candidate" if suffix else "composite_empty_suffix_candidate"
    return "composite_sdbm_valid" if suffix else "composite_sdbm_empty_suffix_valid"


def key_proof(kind, key, blob, stage_keys, trailing=()):
    if kind == "unknown":
        return "unknown"
    try:
        if kind in {"class_plus_action_sdbm", "class_plus_prefix_observed"}:
            return compound(kind, key, blob, trailing[0])
        if kind == "authored_integer_slot":
            return "integer_valid" if 1 <= key <= 32 else "mismatch"
        if kind == "verified_stage_reference_sdbm":
            return "sdbm_valid" if key in stage_keys and sdbm(stage_keys[key]) == key else "unmatched"
        name = stage_name(blob) if kind == "second_string_sdbm" else identity(blob)[0]
        return "sdbm_valid" if sdbm(name) == key else "mismatch"
    except (UnicodeError, ValueError, TypeError):
        return "invalid_identity"


def control_label(work, label):
    try:
        work()
    except (ValueError, UnicodeError):
        return label
    raise ValueError("Negative control not rejected: " + label)


def make_mem(schema):
    data = sqlite3.connect(":memory:")
    defs = [sql_name(name) + " " + typ + (" PRIMARY KEY" if pk else "")
            for name, typ, pk in schema]
    data.execute("CREATE TABLE rt(" + ",".join(defs) + ")")
    return data


def select_cols(schema):
    names = [sql_name(x[0]) for x in schema]
    return ",".join(names + ["typeof(" + n + ")" for n in names])


def receipt_value(row, columns):
    image = encode(row[:columns])
    kinds = tuple({"N": "null", "B": "blob", "T": "text", "I": "integer", "R": "real"}
                  [TAGS[type(value)].decode("ascii")] for value in row[:columns])
    need(kinds == row[columns:], "SQLite source typeof differs from fetched values")
    return image, kinds


def restore(block, schema, mem):
    cols = len(schema)
    mem.execute("DELETE FROM rt")
    placeholders = ",".join(["?"] * cols)
    mem.executemany("INSERT INTO rt VALUES(" + placeholders + ")",
                    (decode(image, cols) for image, _ in block))
    readback = mem.execute("SELECT " + select_cols(schema) + " FROM rt ORDER BY Hash")
    compare(block, readback, cols)


def compare(expected, actual, cols):
    for one, other in zip(expected, actual, strict=True):
        need(one == receipt_value(other, cols), "Exact SQLite value/type did not round trip")


def controls():
    check = []
    null = (3, b"abc", None, "integer", "blob", "null")
    empty = (3, b"abc", "", "integer", "blob", "text")
    check.append(control_label(lambda: decode(b"B\x04\0\0\0abc", 1), "truncated_blob"))
    check.append(control_label(lambda: decode(b"Nextra", 1), "trailing_bytes"))
    check.append(control_label(lambda: identity(b"\x02\0\0\0A\x00X\x00"), "nonzero_terminator"))
    check.append(control_label(lambda: identity(b"\x02\0\0\0\x00\xd8\0\0"), "unpaired_surrogate"))
    with closing(make_mem(THREE)) as mem:
        restore([receipt_value(null, 3)], THREE, mem)
        restore([receipt_value(empty, 3)], THREE, mem)
    need(receipt_value(null, 3) != receipt_value(empty, 3), "NULL collapsed to empty")
    check.append("null_is_not_empty")
    need(encode((3, b"abc", "A")) != encode((3, b"abc", "B")), "ClassId ignored")
    need(encode((3, b"abc", "A")) != encode((3, b"abd", "A")), "Blob corruption ignored")
    shape = ("integer", "blob", "text")
    original = [receipt_value((3, b"abc", "A", *shape), 3)]
    for label, changed in [
        ("class_column_mutation", (3, b"abc", "B", *shape)),
        ("blob_mutation", (3, b"abd", "A", *shape)),
        ("key_mutation", (4, b"abc", "A", *shape)),
        ("class_null_mutation", (3, b"abc", None, "integer", "blob", "null")),
    ]:
        check.append(control_label(lambda: compare(original, [changed], 3), label))
    empty_suffix = b"\x01\0\0\0\0\0"
    need(compound("class_plus_action_sdbm", sdbm("Owner"), empty_suffix, "Owner")
         == "composite_sdbm_empty_suffix_valid", "Encoded empty suffix not preserved")
    check.append("compound_encoded_empty_suffix")
    check.append(control_label(lambda: compound("class_plus_action_sdbm", 0, empty_suffix, None),
                               "compound_identity_requires_class_column"))
    need(sdbm("🜁") == ((0xd83d * 65599 + 0xdf01 + 2**31) % 2**32 - 2**31), "Hash Unicode mismatch")
    check.append("utf16_surrogate_pair_exact")
    need(key_proof("direct_string_sdbm", 0, b"\x02\0\0\0A\x00\0\0", {}) == "mismatch", "Bad key accepted")
    check.append("wrong_sdbm")
    need(key_proof("verified_stage_reference_sdbm", 99, b"", {}) == "unmatched", "Unmatched external key accepted")
    check.append("missing_reference")
    return check


def bump(counts, name, n=1):
    counts[name] = counts.get(name, 0) + n


def finish_block(block, schema, mem, stats):
    restore(block, schema, mem)
    bump(stats, "roundtrip_rows", len(block))
    bump(stats, "blocks")


def check_table(db, name, schema, stage_keys):
    need(tuple(schema) == (THREE if name in EXTRA else TWO), "Unknown column contract")
    kind = contract(name)
    stats = {"rows": 0, "blob_bytes": 0, "roundtrip_rows": 0, "blocks": 0,
             "storage_type_counts": {}, "key_contract": kind, "key_counts": {}}
    digest = hashlib.sha256()
    query = "SELECT " + select_cols(schema) + " FROM " + sql_name(name) + " ORDER BY Hash"
    block, size, last_key = [], 0, None
    with closing(make_mem(schema)) as mem:
        for row in db.execute(query):
            key, blob = row[:2]
            need(type(key) is int and type(blob) is bytes, "Invalid key or Blob storage class")
            need(last_key is None or key > last_key, "Missing unique ordered integral key")
            last_key = key
            pair = receipt_value(row, len(schema))
            weight = len(pair[0])
            need(weight <= LIMIT, "Single row exceeds memory budget")
            if block and size + weight > LIMIT:
                finish_block(block, schema, mem, stats)
                block, size = [], 0
            block.append(pair)
            size += weight
            bump(stats, "rows")
            bump(stats, "blob_bytes", len(blob))
            for column, typ in zip(schema, pair[1], strict=True):
                bump(stats["storage_type_counts"], column[0] + ":" + typ)
            bump(stats["key_counts"], key_proof(kind, key, blob, stage_keys, row[2:len(schema)]))
            digest.update(U32.pack(weight))
            digest.update(pair[0])
        if block:
            finish_block(block, schema, mem, stats)
    stats["canonical_typed_rows_sha256"] = digest.hexdigest()
    stats["empty"] = stats["rows"] == 0
    if kind == "authored_integer_slot":
        need(last_key == 32 and stats["rows"] == 32, "Class slot corpus not complete")
    return stats


def check_file(path, baseline, stage_keys):
    need(path.is_file() and not path.is_symlink(), "Expected a regular static baseline file")
    source_hash = sha(path)
    need(source_hash == baseline["sha256"], "Static file SHA differs from baseline")
    expected = baseline["tables"]
    with closing(open_static(path)) as db:
        integrity = [row[0] for row in db.execute("PRAGMA integrity_check")]
        need(integrity == ["ok"], "SQLite physical integrity failed")
        names = [x for x, in db.execute("SELECT name FROM sqlite_schema WHERE type='table' ORDER BY name")]
        need(set(names) == set(expected), "Table names differ from inventory")
        tables = {}
        for name in names:
            schema = tuple(db.execute("SELECT name,type,pk FROM pragma_table_info(?)", (name,)))
            need([list(x) for x in schema] == expected[name], "Schema differs from inventory")
            tables[name] = check_table(db, name, schema, stage_keys)
    need(source_hash == sha(path), "Static source digest changed")
    return {"sha256": source_hash, "sqlite_integrity": "ok", "tables": tables,
            "source_file_bytes": path.stat().st_size}


def run(root, inventory):
    need(not (root / "Sdb").is_symlink(), "Static Sdb must not be a symlink")
    snapshot = json.loads(inventory.read_bytes())
    need(snapshot.get("authority") == "local_static_directory", "Expected a static inventory")
    baseline = snapshot["schemas"]
    actual = {"Preload.db", *("Sdb/" + f.name for f in (root / "Sdb").glob("*.db"))}
    need(len(actual) == 138 and actual == set(baseline), "Static input membership mismatch")
    controls_passed = controls()
    stage_keys = stage_reference(root / "Sdb/StageList.db")
    results = {}
    failures = {}
    for rel, meta in sorted(baseline.items()):
        try:
            path = root / rel
            need(path.stat().st_size == meta["bytes"], "Static file size differs")
            results[rel] = check_file(path, meta, stage_keys)
        except (ValueError, OSError, sqlite3.Error, UnicodeError) as exc:
            failures[rel] = type(exc).__name__ + ": " + str(exc)
    tables = {name: table for entry in results.values() for name, table in entry["tables"].items()}
    keys = {}
    for table in tables.values():
        for kind, count in table["key_counts"].items():
            bump(keys, kind, count)
    key_errors = sum(keys.get(k, 0) for k in ("mismatch", "unmatched", "invalid_identity"))
    return {"key_contract_errors": key_errors, "process_id": os.getpid(), "files_expected": len(baseline),
            "files_read": len(results), "tables_read": len(tables),
            "rows": sum(t["rows"] for t in tables.values()),
            "roundtrip_rows": sum(t["roundtrip_rows"] for t in tables.values()),
            "empty_tables": sorted(n for n, t in tables.items() if t["empty"]),
            "failures": failures, "files": results, "key_counts": keys, "controls": controls_passed,
            "formal_acceptance": False, "archive_membership_proven": False,
            "scope": "Exact SQL values/types only in memory; not SQLite binary file/image or XML repro."}


def peak_rss_kib():
    if not sys.platform.startswith("linux"):
        return None
    import resource

    return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--static-root", type=Path, required=True)
    parser.add_argument("--inventory", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--require-formal", action="store_true")
    args = parser.parse_args()
    safe_output(args.static_root, args.output)
    before = time.perf_counter_ns()
    result = run(args.static_root, args.inventory)
    result["elapsed_ns"] = time.perf_counter_ns() - before
    result["peak_rss_kib"] = peak_rss_kib()
    result["inventory_sha256"] = sha(args.inventory)
    result["tool_sha256"] = sha(Path(__file__))
    with args.output.open("x", encoding="utf-8") as output:
        json.dump(result, output, indent=2, sort_keys=True)
        output.write("\n")
    if result["failures"] or result["key_contract_errors"]:
        return 1
    if args.require_formal and not result["formal_acceptance"]:
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
