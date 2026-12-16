# 【模块职责】用只读静态数据库三张表独立核对练习目录；不读角色、账号、存档或旧的截断哈希。
# 【上游入口与下游输出】命令行输入静态副本和 Java 的 JSON，输出逐职业差异统计。
# 【线程模型与不变量】独立进程、只读连接，不在库中建临时表；逐个 UTF-16 单元计算标识。
# 【安全修改指南（供人类与轻量 AI 阅读）】不放宽白名单、不猜缺失关系；不能用本结果判定角色是否能施放。
"""Independent static handheld-practice catalog check. No actor or online authorization."""
from collections import Counter, defaultdict
from contextlib import closing
import argparse
import json
import math
from pathlib import Path
import re
import sqlite3
import struct

SCOPE = "local-active-skill-catalog-v1"
IDS = range(1, 33)
CAST = tuple("SkillDetailInfo_" + x for x in
             ("MaxLevel", "AttackNum", "AttackPowerRate", "AttackPowerRatePerLevel", "ConsumeMp", "Cooldown"))
COLUMNS = {
    "ClassInfo": ("ClassType", "Id"),
    "Skill": ("src_file", "Id", "SkillType", "OwnerClassType", "UsableClassTypeList",
              "ElementalAttribute", "PhysicalAttribute", *CAST),
    "class_skill": ("class_type", "class_code", "skill_id", "source"),
}
DECIMAL = re.compile(r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?[fFdD]?")
HEXADECIMAL = re.compile(r"[+-]?0[xX](?:[0-9a-fA-F]+(?:\.[0-9a-fA-F]*)?|\.[0-9a-fA-F]+)[pP][+-]?[0-9]+[fFdD]?")


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def authorizer(action, a, b, db, source):
    if source is None and (action == sqlite3.SQLITE_SELECT or
            (action == sqlite3.SQLITE_READ and db == "main" and b in COLUMNS.get(a, ()))):
        return sqlite3.SQLITE_OK
    return sqlite3.SQLITE_DENY


def read_static(file):
    path = Path(file).resolve(strict=True)
    require(path.is_file() and not Path(file).is_symlink(), "static input must be a regular nonsymlink file")
    require(not any(Path(str(path) + end).exists() for end in ("-wal", "-shm", "-journal")),
            "detach static database from journals first")
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        db.set_authorizer(authorizer)
        return [db.execute("SELECT " + ",".join(cols) + " FROM " + t).fetchall()
                for t, cols in COLUMNS.items()]


def itemhash(value):
    out = 0
    for unit, in struct.iter_unpack("<H", value.encode("utf-16le")):
        if unit == 0:
            break
        out = (out * 65599 + unit) & 0xffffffff
    return out


def integer(value):
    if not isinstance(value, str) or not re.fullmatch(r"[+-]?[0-9]+", value):
        raise ValueError("not an ASCII decimal integer")
    n = int(value)
    if not -(1 << 31) <= n < (1 << 31):
        raise ValueError("outside Java integer range")
    return n


def binary64(value):
    if not isinstance(value, str):
        raise ValueError("missing numeric source")
    text = value.strip("".join(map(chr, range(33))))
    if DECIMAL.fullmatch(text):
        return float(text.rstrip("fFdD"))
    if HEXADECIMAL.fullmatch(text):
        return float.fromhex(text.rstrip("fFdD"))
    raise ValueError("not a finite numeric definition")


def definition(row):
    path, id_, kind, _, _, element, physical, maximum, hits, rate, growth, mp, cooldown = row
    if not (isinstance(path, str) and path.startswith("Skill/") and path.endswith(".xml")
            and kind == "ACTIVE" and isinstance(id_, str) and id_.strip()):
        return None
    try:
        m, n = integer(maximum), integer(hits)
        a, g, p, c = map(binary64, (rate, growth, mp, cooldown))
        if m < 1 or not 1 <= n <= 256 or not math.isfinite(((a + g) + p) + c) or a <= 0 or min(g, p, c) < 0:
            return None
        # Java record equality distinguishes negative zero in double fields.
        return (id_, m, n, struct.pack("!4d", a, g, p, c), (element or "").upper(), (physical or "").upper())
    except (ValueError, OverflowError):
        return None


def expected(data):
    class_rows, skill_rows, relations = data
    roster = {}
    for kind, code in class_rows:
        n = integer(kind)
        require(n in IDS and n not in roster and isinstance(code, str) and code.strip(), "invalid class roster")
        roster[n] = code
    require(set(roster) == set(IDS) and len(set(roster.values())) == len(IDS), "class roster incomplete")
    related = set()
    for number, code, skill, source in relations:
        require(type(number) in (int, float) and number in IDS and roster[int(number)] == code
                and isinstance(skill, str) and skill.strip() and source in {"default", "learnable"},
                "invalid static class_skill relation")
        related.add((code, skill))
    definitions = defaultdict(set)
    allowed = set()
    for row in skill_rows:
        d = definition(row)
        if d is None:
            continue
        _, skill, _, owner, usable, *_ = row
        definitions[itemhash(skill)].add(d)
        codes = {owner} | set((usable or "").split("|"))
        allowed.update((code, skill) for code in codes if code in roster.values())
    unique = {next(iter(ds))[0]: key for key, ds in definitions.items() if len(ds) == 1}
    allowed = {(code, skill) for code, skill in allowed if skill in unique}
    accepted = allowed & related
    roster_keys = {n: [unique[name] for name in sorted(
        (skill for code, skill in accepted if code == roster[n]), key=lambda v: v.encode("utf-16be"))]
        for n in IDS}
    report = dict(class_rows=len(class_rows), skill_rows=len(skill_rows), relation_rows=len(relations),
                  unique_relationships=len(related), duplicate_relationships=len(relations) - len(related),
                  cast_supported_ids=len(unique),
                  ambiguous_cast_hashes=sum(len(ds) > 1 for ds in definitions.values()),
                  cast_owner_without_reference=len(allowed - related),
                  cast_reference_without_owner=sum(skill in unique for _, skill in related - allowed),
                  class_counts={n: len(keys) for n, keys in roster_keys.items()},
                  unique_catalog_keys=len({key for keys in roster_keys.values() for key in keys}))
    return roster_keys, report


def strict_object(pairs):
    value = dict(pairs)
    require(len(value) == len(pairs), "duplicate JSON property")
    return value


def reject_constant(_):
    raise ValueError("nonstandard JSON number")


def validate(document, expected_rows):
    require(type(document) is dict and set(document) == {"scope", "formal_acceptance", "classes"}
            and document["scope"] == SCOPE and document["formal_acceptance"] is False,
            "unexpected catalog metadata")
    classes = document["classes"]
    require(type(classes) is list and len(classes) == len(IDS), "unexpected class count")
    diffs = {}
    for number, row in zip(IDS, classes, strict=True):
        require(type(row) is dict and set(row) == {"id", "keys"}
                and type(row["id"]) is int and row["id"] == number, "unexpected class or order")
        keys = row["keys"]
        require(type(keys) is list and all(type(k) is int and 1 <= k <= 0xffffffff for k in keys)
                and len(keys) == len(set(keys)), "invalid or duplicate uint32 key")
        want = expected_rows[number]
        if keys != want:
            actual_keys = set(keys)
            exact_keys = set(want)
            diffs[number] = dict(expected=len(want), supplied=len(keys),
                                 missing=len(exact_keys - actual_keys), extra=len(actual_keys - exact_keys),
                                 order_only=exact_keys == actual_keys)
    return diffs


def read_catalog(path):
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 2 << 20,
            "catalog must be a small regular nonsymlink file")
    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=strict_object,
                      parse_constant=reject_constant)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--static", required=True, type=Path)
    p.add_argument("--catalog", required=True, type=Path)
    args = p.parse_args()
    report = dict(scope="static-local-catalog-comparison", formal_acceptance=False,
                  verifies_learning_or_online_authorization=False)
    try:
        rows, summary = expected(read_static(args.static))
        report.update(summary)
        differences = validate(read_catalog(args.catalog), rows)
        consistent = not (summary["cast_owner_without_reference"] or summary["cast_reference_without_owner"])
        report.update(matches=not differences and consistent, differences=differences)
    except (ValueError, OSError, sqlite3.Error) as err:
        report.update(matches=False, error=str(err))
    print(json.dumps(report, ensure_ascii=True, sort_keys=True))
    return 0 if report["matches"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
