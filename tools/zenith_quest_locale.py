# 【模块职责】把中文键逐项核对、静态种子职业缺口和独立 CLI 调用汇成可复核的只读回执。
# 【上游入口与下游输出】zenith_quest_verify.py 调用，读取独立 JVM 日志；只返回计数、摘要和边界。
# 【线程模型与不变量】串行离线；不同来源分母不累加，字典命中不等于字形或客户端演出通过。
# 【安全修改指南（供人类与轻量 AI 阅读）】更换资源需重核四份摘要，改动 CLI 时保留重复事件及异源拒绝反例。

from __future__ import annotations

from collections import Counter
import re
from xml.etree import ElementTree


TABLES = ("QuestList.db", "CinematicDialogInfo.db", "SubMissionInfo.db")
SOURCES = {
    "fontZhHans", "allQuestXml", "enabledQuestXml", "questListSdb", "questListShared",
    "questListBinaryOnly", "dialogXml", "dialogSdb", "dialogBinaryOnly", "missionXml", "missionSdb",
}


def sections(lines, prefix):
    values = []
    for line in lines:
        if not line.startswith(prefix + "="):
            continue
        tokens = line.split()
        fields = dict(token.split("=", 1) for token in tokens)
        if len(fields) != len(tokens):
            raise ValueError("Duplicate field in " + prefix)
        values.append(fields)
    return values


def inventory(lines, prefix, expected):
    entries = {}
    for fields in sections(lines, prefix):
        key = fields.pop(prefix)
        if key in entries:
            raise ValueError("Repeated source " + key)
        entries[key] = {name: int(value) for name, value in fields.items()}
    if set(entries) != expected:
        raise ValueError("Incomplete localization evidence: " + prefix)
    return entries


def counts(lines, key):
    row, = sections(lines, key)
    return {name: int(value) for name, value in row.items()}


def dictionary(lines, directory, sha256):
    row, = sections(lines, "localeRegression")
    digest = sha256(directory / "FontConfig_zh-Hans.txt")
    expected = {
        "localeRegression": "passed", "fontSha256": digest, "readOnly": "true",
        "playback": "false", "payouts": "false",
    }
    if row != expected:
        raise ValueError("Mismatched dictionary or scope")
    return digest


def verify_counts(lines):
    sources = inventory(lines, "localeSource", SOURCES)
    for entry in sources.values():
        total = entry["empty"] + entry["hits"] + entry["unresolved"]
        if entry["fields"] != total or entry["uniqueUnmapped"] > entry["unresolved"]:
            raise ValueError("Wrong localization denominator")
    tables = inventory(lines, "localeTable", {"Quest", "SubMissionInfo", "Dialog", "TextForClassInfo"})
    for entry in tables.values():
        if entry["nonempty"] != entry["bound"] + entry["unresolved"] or entry["mismatched"]:
            raise ValueError("Unexpected localization column divergence")
    events = counts(lines, "localeEvents")
    if events["localeEvents"] != events["blocked"] + events["checked"]:
        raise ValueError("Unbalanced scene counts")
    controls = counts(lines, "localeControls")
    if controls["localeControls"] != 8 or sum(controls.values()) != 16:
        raise ValueError("Incomplete QA controls")
    return {
        "bySource": sources, "staticColumns": tables, "variantSlots": counts(lines, "localeRows"),
        "qa": events, "controls": controls,
        "triggers": counts(lines, "localeTriggers"),
        "strictIntersection": counts(lines, "localeStrictLinks"),
    }


def original_slots(path, digest, seed_inventory, sha256):
    if sha256(path) != digest:
        raise ValueError("Cinematic XML changed between checks")
    root = ElementTree.parse(path).getroot()
    lines = root.findall("CinematicDialogInfos/item/Dialogs/item")
    variants = Counter()
    omitted = Counter()
    nonempty = Counter()
    for line in lines:
        slots = line.findall("TextForClass/item")
        if not slots:
            continue
        if len(slots) != 12 or len({item.find("ClassId").get("value") for item in slots}) != 12:
            raise ValueError("Expected twelve distinct identities")
        for position, slot in enumerate(slots):
            profession = slot.find("ClassId").get("value")
            typed = "::" in slot.get("type", "")
            if typed != (position == 0):
                raise ValueError("Review inherited cinematic slot types")
            variants[profession] += 1
            if not typed:
                omitted[profession] += 1
            if slot.find("Text").get("value", ""):
                nonempty[profession] += 1
    if len(lines) != seed_inventory["localeRows"] or len(variants) != 12:
        raise ValueError("XML and imported row counts differ")
    if set(variants) - set(omitted) != {"WARRIOR"} or set(variants.values()) != {812}:
        raise ValueError("Unexpected explicitly typed class")
    hidden = set(variants) - {"WARRIOR", "THIEF"}
    if sum(nonempty[name] for name in hidden) != seed_inventory["absentNonemptyText"]:
        raise ValueError("Unaccounted additional text slots")
    return {
        "sourceSha256": digest, "typed": variants.total() - omitted.total(),
        "omittedType": omitted.total(), "slots": dict(variants), "nonemptyText": dict(nonempty),
        "childRow": "WARRIOR", "flattened": "THIEF", "remainingClasses": sorted(hidden),
    }


def verify_cli(path):
    lines = path.read_text(encoding="utf-8").splitlines()
    summary, = sections(lines, "localeLinks")
    expected = {
        "localeLinks": "4", "distinct": "3", "diagnosticOnly": "true",
        "playback": "false", "payouts": "false",
    }
    if summary != expected:
        raise ValueError("Missing source-versus-distinct CLI evidence")
    scripts = sections(lines, "script")
    if len(scripts) != 3 or len({script["script"] for script in scripts}) != 3:
        raise ValueError("Missing or repeated class-specific script")
    for script in scripts:
        if script["scriptSource"] != "MATCHED" or script["class"] != "SIDECHARACTER3":
            raise ValueError("Unverified script or class mismatch")
        if script["triggerSource"] != "EXACT" or script["xmlOccurrences"] != script["sdbOccurrences"]:
            raise ValueError("Unverified trigger or multiplicity in initial quest")
        if not re.fullmatch(r"\{BOUND=\d+\}", script["text"]):
            raise ValueError("Initial quest had non-bound or ambiguous text")
    if sum(int(script["xmlOccurrences"]) for script in scripts) != 4:
        raise ValueError("Missing duplicate event in the original data")
    if sum(int(script["exactClassSlots"]) for script in scripts) != 8:
        raise ValueError("Incorrect exact slot count")
    return {"quest": "Ep01Stage01_001", "class": "SIDECHARACTER3", "raw": 4, "distinct": 3, "exactSlots": 8}


def run_checks(args, work, java, run, report, sha256, source):
    package = "org.jfzr.world.quest."
    inputs = [str(args.resource), str(args.sdb)]
    test = [package + "QuestLocaleRegression", *inputs, str(args.seed)]
    report["locale"] = run(work, "locale", java + test)
    lines = (work / "locale.log").read_text(encoding="utf-8").splitlines()
    font = dictionary(lines, args.resource / "Common/Database", sha256)
    static_logs = (work / "sdb.log").read_text(encoding="utf-8").splitlines()
    digests = {entry["static"]: entry["sha256"] for entry in sections(static_logs, "static")}
    pins = [digests[name] for name in TABLES]
    cli = [package + "QuestCatalogInspector", *inputs, *pins, "quest", "Ep01Stage01_001", "SIDECHARACTER3", font]
    report["locale-cli"] = run(work, "locale-cli", java + cli)
    result = verify_counts(lines)
    result["cli"] = verify_cli(work / "locale-cli.log")
    result["fontSha256"] = font
    result["binarySha256"] = {name: digests[name] for name in TABLES}
    original = args.resource / "Common/Database/CinematicDialogInfo.xml"
    result["rawSlots"] = original_slots(original, digests[original.name], result["variantSlots"], sha256)
    paths = ["Bootstrap", "ServerEntry", "game/GameContext", "data/Locale", "data/sdb/SdbImporter",
             "data/sdb/LocalizeImporter", "data/dao/QuestDao"]
    result["readingPathSha256"] = {name: sha256(source / "org/jfzr" / (name + ".java")) for name in paths}
    result["scope"] = "Exact slots in QA only. No translation edits, client glyph, playback or payout claim."
    result["counts"] = "Fields count occurrences; Hangul and review counts refer to distinct translation keys."
    result["partitions"] = "Shared and binary-only subdivide QuestList. XML and SDB counts overlap."
    return result
