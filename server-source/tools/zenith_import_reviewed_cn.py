# 【模块职责】在私有新目录构建经审阅的静态目录，默认原版入口仍严格拒绝不合格 XML。
# 【上游入口与下游输出】输入原版 Resource 和已核对服务 JAR，输出目录、干净数据库和隔离回执。
# 【线程模型与不变量】有界单进程；源不修改，仅暂存经双解析核对的已知修正，旧库不得覆盖。
# 【安全修改指南（供人类与轻量 AI 阅读）】只允许精确版本和局部文本更正，绝不把根外记录拼入游戏。
"""Opt-in reviewed offline import. The private output is not a retail or player database."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from zenith_quest_text_xml import parse, split_enchant
from zenith_quest_xml_compat import Lexical


CATALOG = Path("Common/Database")
FONT = "FontConfig_zh-Hans.txt"
ENCHANT = "Item/EnchantInfo.xml"
FORMATS = {
    "EventInfo.xml": "c521e83e7145fdb5e6c46f4aba59852f5bc9f7decdf53f882c7970d062027f2a",
    "PeriodEventInfo.xml": "d68e0f02066acee97811b86fd6c990f95fce87b079c19746186c9b8917ebdf6e",
    "GuidePopupInfo.xml": "7658406eadd1ccdea260736b0ac404acea722c46672403e043d6c9e25a7c174e",
    "ReturneeInfo.xml": "d519d66947ce1ca19c3a9523f25ecf91cf205cec0ec7f6e74a927f87b5e755b2",
    "ItemDisassemblyInfo_CN.xml": "e419d648b65568127197e11b3050454354b6b592d316f9ae5c6e7edaf2a52392",
    ENCHANT: "dd6d87120f0e7fb343528fe102bcf6d737e5658b89f24bdec4dc6f89990c7eb9",
}
BREAKS = {"EventInfo.xml": ("Caution", "<br />", 3), "PeriodEventInfo.xml": ("Desc", "<br>", 6)}
PLAYER_TABLES = ("account", "game_character", "character_quest", "character_skill",
                 "character_progress", "track2_mail")
LAZY_INVENTORY = "character_inventory"
STATIC_TABLES = ("EnchantInfo", "Quest", "StageInfo", "locale_text")
MAX_XML = 32 << 20
MAX_INPUT_BYTES = 512 << 20
MAX_FILES = 4096
MIN_FREE_BYTES = 4 << 30


def need(test, message):
    if not test:
        raise ValueError(message)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def file_sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def plain_file(path, limit):
    need(path.is_file() and path.resolve() == path, "input must be a direct regular file")
    size = path.stat().st_size
    need(0 < size <= limit, "unexpected input size")
    return size


def choose_files(root):
    found = {}
    total = 0
    for path in sorted(root.rglob("*")):
        if path.suffix.lower() != ".xml" and path != root / FONT:
            continue
        limit = MAX_XML if path.suffix.lower() == ".xml" else 64 << 20
        total += plain_file(path, limit)
        name = path.relative_to(root).as_posix()
        need(len(found) < MAX_FILES and total <= MAX_INPUT_BYTES, "static input budget exceeded")
        found[name] = path
    need(FORMATS.keys() | {FONT, "DBList.xml"} <= found.keys(), "required original catalog inputs missing")
    return found


def locked_bytes(path, data):
    with path.open("xb") as output:
        output.write(data)
    path.chmod(0o400)


def write_json(path, data):
    locked_bytes(path, (json.dumps(data, indent=2, sort_keys=True, ensure_ascii=False) + "\n").encode())


def encoding(raw):
    if raw.startswith(b"\xff\xfe"):
        return "utf-16-le", raw[:2], raw[2:].decode("utf-16-le")
    if raw.startswith(b"\xef\xbb\xbf"):
        return "utf-8", raw[:3], raw[3:].decode("utf-8")
    raise ValueError("unexpected original BOM")


def escape_break_values(text, rule):
    tag, token, expected = rule
    pattern = re.compile(r"(<" + tag + r'\s[^<>]*?\bvalue=")([^"]*)(")')
    matched = []

    def replace(match):
        value = match[2]
        count = value.count(token)
        if not count:
            return match[0]
        need(value.count("<") == count, "foreign markup in reviewed value")
        matched.append(count)
        return match[1] + value.replace(token, token.replace("<", "&lt;")) + match[3]

    result = pattern.sub(replace, text)
    need(matched == [expected] and text.count(token) == expected, "wrong line-break sites")
    return result


def move_declaration(text):
    header = re.search(r"<\?xml\s+[^?]*\?>", text)
    need(header is not None and header.start() > 0, "expected delayed declaration")
    prefix = text[:header.start()]
    comments = re.findall(r"<!--.*?-->", prefix, re.DOTALL)
    need(len(comments) == 2 and not re.sub(r"<!--.*?-->", "", prefix, flags=re.DOTALL).strip(),
         "declaration prefix must only contain the two reviewed comments")
    need(text.count("<?xml") == 1, "ambiguous declarations")
    return header[0] + prefix + text[header.end():]


def correct_guide_declaration(text, codec):
    header = '<?xml version="1.0" encoding="utf-16"?>'
    need(codec == "utf-8" and text.startswith(header) and text.count("<?xml") == 1,
         "different GuidePopupInfo declaration")
    return header.replace("utf-16", "utf-8") + text[len(header):]


def ids(view):
    return {entry.find("Id").get("value") for entry in view}


def isolate_enchant(original, codec, bom, quarantine):
    closed, sep, outside = original.partition("</allm>")
    views = dict(split_enchant(original))
    need(views["closedRoot"] == closed + sep, "unreviewed root boundary")
    head = ids(ElementTree.fromstring(views["closedRoot"]).find("EnchantInfo"))
    tail = ids(ElementTree.fromstring(views["outsideRootFragment"]))
    need(len(head) == 440 and len(tail) == 45 and head.isdisjoint(tail), "incompatible enchant row sets")
    fragment = outside.encode(codec)
    locked_bytes(quarantine / "EnchantInfo.original.xml", bom + original.encode(codec))
    locked_bytes(quarantine / "EnchantInfo.outside-root.fragment", fragment)
    write_json(quarantine / "fragment.json", {"count": len(tail), "ids": sorted(tail), "sha256": sha(fragment)})
    return closed + sep, head, tail


def reviewed_view(name, raw, quarantine):
    need(sha(raw) == FORMATS[name], "different bytes for reviewed XML: " + name)
    codec, bom, original = encoding(raw)
    head = tail = frozenset()
    if name == ENCHANT:
        output, head, tail = isolate_enchant(original, codec, bom, quarantine)
        reference = output
    else:
        reference = original
        output = normalize_text(name, original, codec)
    expected = Lexical(name).read(reference)
    observed = Lexical(name).read(output)
    need(observed == expected, "reviewed XML changed semantic events")
    effective = bom + output.encode(codec)
    parse(effective)
    return effective, head, tail, expected["sha256"]


def normalize_text(name, original, codec):
    if name in BREAKS:
        return escape_break_values(original, BREAKS[name])
    if name == "ReturneeInfo.xml":
        need(original.count("<<!--") == 1, "unreviewed stray comment")
        return original.replace("<<!--", "<!--", 1)
    if name == "GuidePopupInfo.xml":
        return correct_guide_declaration(original, codec)
    need(name == "ItemDisassemblyInfo_CN.xml", "unreviewed source")
    return move_declaration(original)


def mirror(files, catalog, quarantine):
    checks, semantics = {}, {}
    head = tail = frozenset()
    for name, path in files.items():
        raw = path.read_bytes()
        effective = raw
        if name in FORMATS:
            effective, inside, outside, semantics[name] = reviewed_view(name, raw, quarantine)
            if name == ENCHANT:
                head, tail = inside, outside
        dest = catalog / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        locked_bytes(dest, effective)
        checks[name] = {"original": sha(raw), "effective": sha(effective), "bytes": len(effective)}
    return checks, semantics, head, tail


def invoke(args, work, libraries):
    locked_bytes(work / "offline.properties", b"resource.root=Resource\ndb.path=reviewed-catalog.db\n")
    classpath = os.pathsep.join(str(path) for path in (args.jar, *libraries))
    (work / "tmp").mkdir()
    (work / "logs").mkdir()
    environment = {
        name: os.environ[name] for name in ("PATH", "LANG", "LC_ALL", "SYSTEMROOT") if name in os.environ
    }
    environment.update(HOME=str(work), TMPDIR=str(work / "tmp"))
    command = [
        str(args.java), "-Xms256m", "-Xmx768m", "-Djava.io.tmpdir=tmp", "-Djfzr.log.dir=logs",
        "-Djfzr.config=offline.properties", "-cp", classpath, "org.jfzr.ServerEntry", "--import-sdb",
    ]
    with (work / "import.log").open("xb") as output:
        return subprocess.run(command, cwd=work, env=environment, stdout=output, stderr=subprocess.STDOUT,
                              timeout=900, check=False).returncode


def verify_enchant(db, head, tail):
    rows = list(db.execute("SELECT Id FROM EnchantInfo WHERE src_file=?", (ENCHANT,)))
    actual = {name for name, in rows}
    need(len(rows) == 440 and actual == head, "closed-root import changed rows")
    need(actual.isdisjoint(tail), "external records entered the reviewed source projection")
    peer_rows = db.execute("SELECT Id FROM EnchantInfo WHERE src_file=?", ("Item/EnchantInfo_CN.xml",))
    peer_ids = {name for name, in peer_rows}
    return {"closed_root_rows": len(rows), "quarantined_from_this_source": len(tail),
            "quarantined_ids_present_via_cn_peer": len(peer_ids & tail)}


def verify_database(work, hashes, head, tail):
    path = work / "reviewed-catalog.db"
    plain_file(path, MAX_INPUT_BYTES * 3)
    for suffix in ("-journal", "-shm", "-wal"):
        need(not Path(str(path) + suffix).exists(), "unexpected side file")
    uri = path.as_uri() + "?mode=ro&immutable=1"
    with sqlite3.connect(uri, uri=True) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        need(db.execute("PRAGMA integrity_check").fetchall() == [("ok",)], "integrity check failed")
        states = dict(db.execute("SELECT source_file,sha256 FROM sdb_source_import_state"))
        expected = {name: row["effective"] for name, row in hashes.items() if name != FONT}
        need(states == expected, "production importer source stamps differ")
        players = verify_empty_tables(db)
        enchant = verify_enchant(db, head, tail)
        static = {name: db.execute(f"SELECT COUNT(*) FROM {name}").fetchone()[0] for name in STATIC_TABLES}
        need(all(static.values()), "required static tables are empty")
    return {"integrity": "ok", "stamps": len(states), "player_tables": players, "enchant_source": enchant,
            "static_counts": static, "content_sha256": file_sha(path)}


def verify_empty_tables(db):
    counts = {}
    for table in (*PLAYER_TABLES, LAZY_INVENTORY):
        exists = db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (table,)).fetchone()
        if not exists and table == LAZY_INVENTORY:
            counts[table] = "not_created"
            continue
        need(exists, "eligible player table missing: " + table)
        count, = db.execute(f"SELECT COUNT(*) FROM {table}").fetchone()
        need(count == 0, "nonempty player data")
        counts[table] = count
    return counts


def options():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("resource", "work", "jar", "java"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--jar-sha256", required=True)
    parser.add_argument("--require-no-quarantine", action="store_true")
    args = parser.parse_args()
    for key in ("resource", "work", "jar", "java"):
        original = getattr(args, key).absolute()
        need(original == original.resolve(), "indirect input or work path")
        setattr(args, key, original)
    return args


def prepare(args):
    root = args.resource / CATALOG
    need(root.is_dir() and root.resolve() == root, "expected real original catalog")
    need(not args.work.is_relative_to(ROOT) and not args.work.is_relative_to(args.resource),
         "work must be outside repository and originals")
    need(not args.resource.is_relative_to(args.work), "work must not contain the source")
    parent = args.work.parent
    need(parent.is_dir() and shutil.disk_usage(parent).free >= MIN_FREE_BYTES, "need a private fresh disk area")
    plain_file(args.jar, MAX_XML)
    need(args.jar.suffix == ".jar" and file_sha(args.jar) == args.jar_sha256, "wrong server JAR")
    need(args.java.is_file(), "missing JVM")
    libraries = tuple(sorted((ROOT / "app/lib").glob("*.jar")))
    need(libraries, "missing first-party build classpath")
    for path in libraries:
        plain_file(path, MAX_XML)
    files = choose_files(root)
    need(all(file_sha(files[name]) == digest for name, digest in FORMATS.items()),
         "unexpected reviewed source versions")
    args.work.mkdir(mode=0o700)
    (args.work / "quarantine").mkdir(mode=0o700)
    return files, libraries


def main():
    args = options()
    files, libraries = prepare(args)
    work = args.work
    catalog = work / "Resource" / CATALOG
    hashes, semantics, head, tail = mirror(files, catalog, work / "quarantine")
    inputs = {str(path): file_sha(path) for path in (args.jar, *libraries)}
    report = {"source": hashes, "semantics": semantics, "jars": inputs,
              "external_rows_quarantined": len(tail), "formal_acceptance": False}
    write_json(work / "reviewed-inputs.json", report)
    status = invoke(args, work, libraries)
    originals_same = all(file_sha(path) == hashes[name]["original"] for name, path in files.items())
    mirror_same = all(file_sha(catalog / name) == row["effective"] for name, row in hashes.items())
    need(originals_same and mirror_same, "input or mirror changed during import")
    need(all(file_sha(Path(name)) == digest for name, digest in inputs.items()), "build input changed")
    if status:
        write_json(work / "outcome.json", {"import_exit": status, "quarantined_rows": len(tail),
                                           "input_hashes_unchanged": True, "published": False})
        print("Production import failed; see private import.log.", file=sys.stderr)
        return 1
    result = verify_database(work, hashes, head, tail)
    strict_exit = 3 if args.require_no_quarantine and tail else 0
    result.update(import_exit=0, strict_exit=strict_exit, quarantined_rows=len(tail),
                  input_hashes_unchanged=True, formal_acceptance=False)
    write_json(work / "outcome.json", result)
    print(f"Private reviewed catalog: {result['stamps']} XML stamps; quarantined rows: {len(tail)}.")
    return strict_exit


if __name__ == "__main__":
    os.umask(0o077)
    raise SystemExit(main())
