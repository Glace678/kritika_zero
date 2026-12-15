# 【模块职责】汇总全静态目录的词典、XML、已导入列及二进制键对照，明确区分可证实的文本与候选字节串。
# 【上游入口与下游输出】读取授权 Resource、静态 Database、空种子及既有三表校准摘要，只落隔离诊断 JSON。
# 【线程模型与不变量】无网络、单线程、只读输入；不替换原文、不宣称可见字形、整库反序列化或客户端验收。
# 【安全修改指南（供人类与轻量 AI 阅读）】执行 --help；新增输入要同时更新权限边界、反例与前后摘要核验。

from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import struct
import tempfile

import zenith_quest_text_xml as xml
import zenith_quest_text_sdb as sdb
import zenith_quest_verify as verify


def options():
    parser = argparse.ArgumentParser(description="Read-only static text survey; do not provide a player database.")
    for name in ("resource", "database", "seed", "reference", "work"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--reference-sha256", required=True, help="Verified quest-locale.json SHA-256")
    parser.add_argument("--seed-sha256", required=True, help="Previously verified empty static-only.db digest")
    args = parser.parse_args()
    for name in ("resource", "database", "seed", "reference"):
        setattr(args, name, getattr(args, name).resolve(strict=True))
    if args.seed.name != "static-only.db" or args.reference.name != "quest-locale.json":
        parser.error("Choose the verified empty static seed and the typed localization reference")
    if verify.sha256(args.seed) != args.seed_sha256:
        parser.error("Unexpected static seed digest")
    if verify.sha256(args.reference) != args.reference_sha256:
        parser.error("Unexpected localization reference digest")
    base = args.resource / "Common/Database"
    if not (args.database / "Sdb").is_dir() or not (base / "QuestList.xml").is_file():
        parser.error("Invalid static directory pair")
    args.work = args.work.resolve()
    for root in (args.resource, args.database, verify.ROOT):
        if args.work.is_relative_to(root):
            parser.error("Choose an isolated directory")
    args.work.mkdir(parents=True, exist_ok=True)
    return args


def checked(root, suffix):
    files = []
    for path in sorted(root.rglob("*")):
        if path.is_symlink():
            raise ValueError("Linked static entries are not supported")
        if path.is_file() and path.suffix.lower() == suffix:
            if not path.resolve(strict=True).is_relative_to(root):
                raise ValueError("Source outside explicit static root")
            files.append(path)
    return files


def inputs(args):
    root = args.resource / "Common/Database"
    xml_files = checked(root, ".xml")
    binary = checked(args.database, ".db")
    if len(xml_files) != 1370 or len(binary) != 138:
        raise ValueError("Expected this specific static resource set")
    for file in binary:
        if file != args.database / "Preload.db" and file.parent != args.database / "Sdb":
            raise ValueError("Unexpected .db location")
        if any(file.with_name(file.name + tail).exists() for tail in ("-wal", "-shm", "-journal")):
            raise ValueError("A static source has live sidecars")
    if not (args.database / "Preload.db").is_file():
        raise ValueError("Missing preload database")
    return root, xml_files, binary


def check_reference(args, root, reference):
    if verify.sha256(args.reference) != args.reference_sha256:
        raise ValueError("Changing typed reference")
    if verify.sha256(root / "FontConfig_zh-Hans.txt") != reference["fontSha256"]:
        raise ValueError("Dictionary differs from reference")
    if set(reference["binarySha256"]) != {key + ".db" for key in sdb.REFERENCE}:
        raise ValueError("Unexpected calibration names")
    for name, expected in reference["binarySha256"].items():
        if verify.sha256(args.database / "Sdb" / name) != expected:
            raise ValueError("Calibration material has changed")
    source = verify.PRODUCTION / "org/jfzr"
    for name in ("data/Locale", "data/sdb/LocalizeImporter", "data/sdb/SdbImporter"):
        if verify.sha256(source / (name + ".java")) != reference["readingPathSha256"][name]:
            raise ValueError("Review changed service localization path")


def snapshot(args, root, xml_files, binary):
    paths = {
        "zh": root / "FontConfig_zh-Hans.txt", "base": root / "FontConfig.txt",
        "staticOnly": args.seed, "reference": args.reference,
    }
    paths.update({"xml/" + file.relative_to(root).as_posix(): file for file in xml_files})
    paths.update({"binary/" + file.relative_to(args.database).as_posix(): file for file in binary})
    return {key: verify.sha256(file) for key, file in paths.items()}


def binary_controls():
    key = "A1"
    raw = key.encode("utf-16-le")
    data = struct.pack("<I", len(raw) // 2 + 1) + raw + b"\0\0"
    search = {raw: key}
    if list(sdb.tokens(data, search)) != [(0, key)]:
        raise ValueError("Prefix control")
    if list(sdb.tokens(b"\xff" + data, search)) != [(1, key)]:
        raise ValueError("Unaligned control")
    bad = [data[:-1], data[:-1] + b"\1", b"\2" + data[1:], data.replace(b"A", b"B")]
    if any(list(sdb.tokens(probe, search)) for probe in bad):
        raise ValueError("Invalid binary token accepted")
    return {"prefix": 1, "unaligned": 1, "rejected": len(bad)}


def controls():
    lookup = {"A": "甲", "B": "乙"}
    if xml.resolve("A||B", lookup) != ("甲||乙", "piped") or xml.resolve("A|C", lookup)[0] is not None:
        raise ValueError("Pipe control")
    sample = '<doc><a type="locale" value="A"/><b type="resource" value="\uac00"/></doc>'
    receiver = xml.Receiver(lookup, Counter())
    xml.parse(sample, receiver)
    expected = {"fields": 1, "direct": 1, "resourceHangul": 1}
    if receiver.counts != Counter(expected):
        raise ValueError("Resource and locale separation control")
    try:
        xml.parse("<!DOCTYPE doc><doc/>")
    except ValueError as error:
        if str(error) != "DTD not allowed":
            raise
    else:
        raise ValueError("DTD was accepted")
    return {"pipeVariants": 2, "resourceSeparation": 1, "doctypeRejected": 1, "binary": binary_controls()}


def coverage(resource):
    files = [path for path in resource.rglob("*") if path.is_file() and not path.is_symlink()]
    return {
        "mainSwfFound": sum(path.name.casefold() == "main.swf" for path in files),
        "fontFilesFound": sum(path.suffix.lower() in {".ttf", ".otf", ".ttc"} for path in files),
        "glyphsTested": False, "flashConstantsTested": False,
    }


def run(args, work):
    files = inputs(args)
    root, xml_files, binary = files
    reference = json.loads(args.reference.read_text(encoding="utf-8"))
    check_reference(args, root, reference)
    before = snapshot(args, *files)
    if before["staticOnly"] != args.seed_sha256:
        raise ValueError("Seed changed before the inventory")
    lookup = xml.dictionary(root / "FontConfig_zh-Hans.txt")
    alternate = xml.dictionary(root / "FontConfig.txt")
    data = {
        "scope": "Static sources and counts only. No rewrites, runtime translation or display claims.",
        "formalAcceptance": False, "controls": controls(), "sources": before,
        "auditFiles": verify.audit(work), "resourceCoverage": coverage(args.resource),
        "zh": xml.vocabulary(lookup), "base": xml.vocabulary(alternate),
        "uiPrefix": xml.vocabulary({k: v for k, v in lookup.items() if k.startswith("UiAs.")}),
        "baseOverlap": len(lookup.keys() & alternate.keys()),
        "limits": [
            "Each XML occurrence is counted, including duplicate, disabled and overlapping CN sources.",
            "Strict XML uses Expat on source bytes. Diagnostic views are not evidence of production import.",
            "Static _cn pairs can include non-text hints. Unresolved keys are not necessarily visible UI.",
            "SDB scan tests length-prefixed UTF-16LE keys (1..254 code units) terminated by a NUL.",
            "Offset zero is reported separately. Nonzero matches remain lexical, not identified fields.",
            "The three structural reference tables calibrate only aggregate hit counts.",
            "No synthetic translations. Literal square and triple-question marks require manual review.",
        ],
    }
    if data["zh"]["entries"] != reference["bySource"]["fontZhHans"]["unique"]:
        raise ValueError("Unexpected dictionary population")
    data["xml"], refs = xml.scan(root, xml_files, lookup, alternate)
    print("XML", data["xml"]["bySource"]["all"]["counts"], flush=True)
    data["static"] = sdb.static_columns(args.seed, lookup)
    print("static", data["static"]["counts"], flush=True)
    data["binary"] = sdb.scan(binary, lookup, alternate, refs, reference)
    if files != inputs(args) or snapshot(args, *files) != before:
        raise ValueError("Changed inputs during inventory")
    check_reference(args, root, reference)
    output = work / "quest-text.json"
    verify.save(output, data)
    print("binary", data["binary"]["counts"])
    print("textSha256", verify.sha256(output), "strictXml", data["xml"]["strictFiles"])


def main():
    args = options()
    work = Path(tempfile.mkdtemp(prefix="quest-text-", dir=args.work))
    print(f"Evidence: {work}", flush=True)
    run(args, work)


if __name__ == "__main__":
    main()
