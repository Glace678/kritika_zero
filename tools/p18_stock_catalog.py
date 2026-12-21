#!/usr/bin/env python3
"""【模块职责】从机主提供的明文运行资源归档核对 DBList 注册与指定原表，不改原件。
【上游入口与下游输出】读取小型 runtime_resource.tar.zst、服务端/客户端清单，写 JSON 比对结果。
【线程模型与不变量】单线程只读 tar 成员，按指定归档 SHA-256 校验；不进入 ALP/ALPH 或处理 57 分片。
【安全修改指南（供人类与轻量 AI 阅读）】区分精确唯一路径、仅大小写匹配、缺失与歧义，不能将注册等同玩法已运行。
"""
import argparse
from collections import Counter, defaultdict
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import tarfile
import xml.etree.ElementTree as ET
import zstandard

PREFIX = "Resource/Common/"
REGISTRY = PREFIX + "Database/DBList.xml"
ACTION_INDEX = PREFIX + "Database/ActionList.xml"
TARGETS = {
    "armorgaugeinfo.xml", "toughnessgaugeinfo.xml", "stagecorrectsettinginfo.xml",
    "rolecombatinfo.xml", "returneeinfo.xml", "enhancefailrewardinfo.xml",
    "inheritenhanceinfo.xml", "avatardyepaletteinfo.xml", "practicestageinfo.xml",
}
MAX_COMPRESSED = 64 * 1024 ** 2
MAX_LOGICAL = 1024 ** 3
MAX_TABLE = 8 * 1024 ** 2


def checksum(data):
    return hashlib.sha256(data).hexdigest()


def xml_root(data):
    if b"<!DOCTYPE" in data.upper().replace(b"\x00", b""):
        raise ValueError("document type declarations are not supported")
    return ET.fromstring(data)


def registry(data):
    table = xml_root(data).find("DatabaseList")
    if table is None:
        raise ValueError("missing DatabaseList")
    entries = []
    for row in table:
        value = row.attrib["value"]
        path = PurePosixPath(value)
        if not value.startswith("/Database/") or ".." in path.parts or "\\" in value:
            raise ValueError("not a local database registration: " + row.tag)
        entries.append((row.tag, value))
    return entries


def read_snapshot(raw, include_action_index=False):
    names = set()
    selected = {}
    logical = 0
    source = zstandard.ZstdDecompressor().stream_reader(io.BytesIO(raw))
    with source as stream, tarfile.open(fileobj=stream, mode="r|") as archive:
        for member in archive:
            logical += max(512, member.size + 512)
            if logical > MAX_LOGICAL:
                raise ValueError("not the small runtime snapshot")
            if member.isfile() and member.name.startswith(PREFIX):
                save_member(archive, member, names, selected, include_action_index)
    return names, selected


def save_member(archive, member, names, selected, include_action_index):
    path = PurePosixPath(member.name)
    if ".." in path.parts or path.is_absolute() or member.name in names:
        raise ValueError("ambiguous resource path")
    names.add(member.name)
    enabled = member.name == REGISTRY or (include_action_index and member.name == ACTION_INDEX)
    if not enabled and path.name.casefold() not in TARGETS:
        return
    if member.size > MAX_TABLE:
        raise ValueError("listed table exceeds the selective read limit")
    selected[member.name] = archive.extractfile(member).read()


def lookup(key, names, folded):
    if key in names:
        return "exact", key
    variants = folded[key.casefold()]
    if len(variants) == 1:
        return "case_only", variants[0]
    return ("ambiguous", None) if variants else ("missing", None)


def table_facts(data):
    facts = {"bytes": len(data), "sha256": checksum(data)}
    try:
        root = xml_root(data)
    except ET.ParseError as error:
        return dict(facts, xml_valid=False, xml_error_line=error.position[0])
    return dict(facts, xml_valid=True, records=sum(e.tag == "item" for e in root.iter()))


def compare(stock, other):
    differences = []
    for index in range(max(len(stock), len(other))):
        a = stock[index] if index < len(stock) else None
        b = other[index] if index < len(other) else None
        if a != b:
            differences.append({"entry": index + 1, "stock": a, "candidate": b})
    return differences


def audit(raw, expected, candidates):
    if len(raw) > MAX_COMPRESSED or checksum(raw) != expected:
        raise ValueError("compressed bytes do not match the confirmed source")
    names, selected = read_snapshot(raw)
    stock_bytes = selected[REGISTRY]
    stock = registry(stock_bytes)
    folded = defaultdict(list)
    for key in sorted(names):
        folded[key.casefold()].append(key)
    counts = Counter()
    tables = {}
    exceptions = []
    for tag, value in stock:
        match, path = lookup(PREFIX + value.lstrip("/"), names, folded)
        counts[match] += 1
        if match != "exact":
            exceptions.append({"tag": tag, "registered": value, "match": match, "path": path})
        if PurePosixPath(value).name.casefold() in TARGETS:
            facts = table_facts(selected[path]) if path in selected else {}
            tables[tag] = dict(facts, registered=value, matched_path=path, match=match)
    return {"archive_bytes": len(raw), "archive_sha256": expected, "catalog_bytes": len(stock_bytes),
            "catalog_sha256": checksum(stock_bytes), "registrations": len(stock),
            "unique_registration_pairs": len(set(stock)), "paths_in_snapshot": dict(counts),
            "path_exceptions": exceptions, "target_tables": tables,
            "candidate_differences": {k: compare(stock, registry(v)) for k, v in candidates.items()},
            "scope": "plain authorized snapshot only; not runtime gameplay acceptance"}


def main():
    cli = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    cli.add_argument("archive", type=Path)
    cli.add_argument("--expected-sha256", required=True)
    cli.add_argument("--server-catalog", type=Path, required=True)
    cli.add_argument("--client-catalog", type=Path, required=True)
    cli.add_argument("--output", type=Path, required=True)
    args = cli.parse_args()
    with args.archive.open("rb") as source:
        raw = source.read(MAX_COMPRESSED + 1)
    candidates = {"server": args.server_catalog.read_bytes(), "client": args.client_catalog.read_bytes()}
    evidence = audit(raw, args.expected_sha256, candidates)
    with args.output.open("x", encoding="utf-8") as out:
        json.dump(evidence, out, ensure_ascii=False, indent=2)
        out.write("\n")


if __name__ == "__main__":
    main()
