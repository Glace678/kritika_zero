# 【模块职责】将任务业务单测、回环 TCP、同版 JAR 核到同一次请求效果，初始等级与物品主键只在各自库核验。
# 【上游入口与下游输出】读取带独立摘要的两份 JSON、单测旁证和服务 JAR，独占写入新配对回执。
# 【线程模型与不变量】单进程、全离线，不改两个输入；不同构建必须显式降为关键类一致，不能算同包。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 --help，保留内存篡改反例；此检查不会宣称全协议或真客户端通过。

from __future__ import annotations

import argparse
import json
from pathlib import Path
import zipfile

import zenith_quest_deltas as delta
import zenith_quest_frozen as frozen
import zenith_quest_receipt as receipt
from zenith_quest_deltas import identical, positive, require


KEY_CLASSES = frozen.REQUIRED | {
    "handler/GameHandler", "protocol/InventoryItemMetadataSync", "protocol/Packet",
    "data/dao/QuestAuxiliaryDao", "data/dao/CharacterPromotionDao", "data/QuestRulesMigration",
    "world/quest/QuestXmlCorpus",
}


def options():
    parser = argparse.ArgumentParser(description="Pair isolated 0x0138 and TCP receipts offline.")
    for key in ("unit", "journey", "jar"):
        parser.add_argument("--" + key, type=Path, required=True)
        parser.add_argument("--" + key + "-sha256", required=True, help="An independently recorded SHA-256")
    parser.add_argument("--out", type=Path, required=True, help="A new isolated JSON file")
    parser.add_argument("--allow-rebuild", action="store_true", help="Also allow a separate build")
    args = parser.parse_args()
    args.out = args.out.resolve()
    if args.out.suffix != ".json" or args.out.exists() or not args.out.parent.is_dir():
        parser.error("Use a new JSON file under a prepared output directory")
    for key in ("unit", "journey", "jar"):
        path = getattr(args, key).resolve(strict=True)
        setattr(args, key, path)
        if not path.is_file() or args.out.is_relative_to(path.parent):
            parser.error("Keep all inputs separate from output")
    return args


def distinct(pairs):
    data = {}
    for key, value in pairs:
        if key in data:
            raise ValueError("Duplicate field: " + key)
        data[key] = value
    return data


def finite(value):
    raise ValueError("Invalid JSON number: " + value)


def load_json(path):
    text = path.read_text(encoding="utf-8")
    return json.loads(text, object_pairs_hook=distinct, parse_constant=finite)


def pins(args):
    actual = {}
    for key in ("unit", "journey", "jar"):
        current = receipt.sha256(getattr(args, key))
        identical(current, getattr(args, key + "_sha256"), "Wrong file digest: " + key)
        actual[key] = current
    return actual


def log_receipts(work, evidence, unit):
    for name in ("completion", "rollback"):
        section = unit[name]
        log = work / (name + ".log")
        identical(section["logSha256"], receipt.sha256(log), "Stale JVM log")
        identical(evidence[name]["sha256"], section["logSha256"], "Evidence does not bind this run")
        identical(evidence[name]["exit"], 0, "Nonzero Java exit")
        process, roles, records = receipt.load(log, name == "rollback")
        identical(process, section["process"], "Wrong JVM")
        require(len(section["cases"]) == len(roles), "Incomplete owner evidence")
        for case in section["cases"]:
            key = case["role"]["owner"]
            identical(case["role"], roles[key], "Role identity")
            phases = records[key]
            snapshots = {stage: receipt.database(rows) for stage, rows in phases.items()}
            requests = {stage: rows["request"][0] for stage, rows in phases.items() if stage != "before"}
            identical(case["db"], snapshots, "Summary diverges from SQL log")
            identical(case["requests"], requests, "Summary diverges from submission log")
            identical(case["decoded0xED8C"], phases["valid"]["wire"], "Summary diverges from decoded frames")


def source_build(work, classes, claimed):
    root = work / "classes" / frozen.ROOT
    compiled = {}
    for path in root.rglob("*.class"):
        name = path.relative_to(root).as_posix()[:-len(".class")]
        compiled[name] = receipt.sha256(path)
    for key, digest in claimed.items():
        identical(compiled[key], digest, "Unit class digest mismatch")
    differences = sorted(key for key in classes if classes[key] != compiled.get(key))
    extra = sorted(key for key in compiled if key not in classes)
    require(not any(key.split("$", 1)[0] in KEY_CLASSES for key in differences + extra),
            "Key business family differs between builds")
    return {"differingJarEntries": differences, "additionalLooseEntries": extra}


def binary_receipt(args, unit, hashes):
    work = args.unit.parent
    evidence = load_json(work / "evidence.json")
    identical(hashes["unit"], evidence["completionSha256"], "Unbound service receipt")
    identical(evidence["build"]["exit"], 0, "Failed build")
    log_receipts(work, evidence, unit)
    with zipfile.ZipFile(args.jar) as archive:
        classes = frozen.application_entries(archive)
    require(KEY_CLASSES <= classes.keys(), "JAR is missing a key business class")
    keys = {key: digest for key, digest in classes.items() if key.split("$", 1)[0] in KEY_CLASSES}
    report = {"jarClasses": len(classes), "families": len(KEY_CLASSES), "criticalSha256": keys}
    if "frozenJar" in unit:
        binding, claimed = frozen.bind(work, args.jar)
        identical(binding, unit["frozenJar"], "JVM origins disagree with the frozen JAR")
        identical(evidence["jarSha256"], hashes["jar"], "Wrong JAR in unit evidence")
        report["sameJar"] = True
        report["loadedClasses"] = {name: len(item["application"]) for name, item in binding["loads"].items()}
    else:
        require(args.allow_rebuild, "Frozen service unit proof required")
        claimed = unit["classes"]
        report["sameJar"] = False
        report.update(source_build(work, classes, claimed))
    identical(set(claimed) == set(receipt.PROOF_CLASSES), True, "Incomplete class receipt")
    identical(claimed, unit["classes"], "Unit class manifest changed")
    return report


def process_check(unit, journey, digest, keys):
    identical(journey["jar_sha256"], digest, "TCP used a different artifact")
    if "frozenJar" in unit:
        identical(unit["frozenJar"]["sha256"], digest, "Unit used a different artifact")
    for key in receipt.PROOF_CLASSES:
        if key != frozen.TEST:
            identical(unit["classes"][key], keys[key], "Required business bytecode mismatch")
    pids = {"tcp": journey["pid"]}
    for name in ("completion", "rollback"):
        process = unit[name]["process"]
        identical(process["test"], "QuestSync.complete", "Wrong service entry")
        identical(process["opcode"], "0x0138", "Wrong opcode")
        identical(process["synthetic"], True, "Nonisolated service fixture")
        identical(process["tcp"], False, "Confused unit and network paths")
        pids[name] = process["pid"]
    require(all(positive(pid) for pid in pids.values()) and len(set(pids.values())) == 3, "Missing or reused PID")
    return pids


def verify_effect(unit, journey, digest, keys):
    processes = process_check(unit, journey, digest, keys)
    primary, offset = unit["completion"]["cases"]
    abort, = unit["rollback"]["cases"]
    require(primary["role"]["owner"] != offset["role"]["owner"], "Owners not distinct")
    first = delta.unit_case(primary, False, False)
    high = delta.unit_case(offset, False, True)
    recovery = delta.unit_case(abort, True, False)
    tcp, negative = delta.tcp_case(journey)
    expected = delta.expected(primary["expectedFromStaticSeed"])
    for sample in (first, high, recovery, tcp):
        identical(sample["before"], first["before"], "Unexpected relative baseline")
        identical(sample["request_sha256"], first["request_sha256"], "Different business body")
        identical(sample["after"], expected, "Measured differential disagrees with static credit")
    identical(negative["before"], first["before"], "Negative control pre-state")
    identical(negative["after"], first["before"], "Negative control changed state")
    return {
        "pids": processes, "effect": "quest", "opcode": "0x0138",
        "engine": "QuestSync.complete -> QuestRuntimeDao.complete -> RewardInventory.give",
        "before": first["before"], "expected": expected, "request_sha256": first["request_sha256"],
        "unit": first, "tcp": tcp, "negative": negative, "offsetControl": high, "postRollbackRetry": recovery,
    }


def pair(args):
    hashes = pins(args)
    unit = load_json(args.unit)
    journey = load_json(args.journey)
    classes = binary_receipt(args, unit, hashes)
    keys = classes["criticalSha256"]
    matching = verify_effect(unit, journey, hashes["jar"], keys)
    from zenith_quest_pair_controls import run_controls
    controls = run_controls(verify_effect, unit, journey, hashes["jar"], keys)
    identical(pins(args), hashes, "Inputs changed while verifying")
    return {
        "scope": "One 0x0138 business-body differential; loopback QA, not Windows or raw transport replay.",
        "basis": "Every before/after delta is relative to that run's own persisted pre-submit state.",
        "boundary": "TCP values come from the pinned journey receipt, not raw network capture inspection.",
        "sha256": hashes, "binary": classes, "matched": matching, "negativeControls": controls,
        "formalAcceptance": False,
    }


def main():
    args = options()
    data = pair(args)
    encoded = json.dumps(data, sort_keys=True, indent=2, ensure_ascii=False, allow_nan=False)
    with args.out.open("x", encoding="utf-8") as stream:
        stream.write(encoded + "\n")
    print("paired", args.out, "sha256", receipt.sha256(args.out))
    print("sameJar", data["binary"]["sameJar"], "processes", data["matched"]["pids"])
    print("differential", data["matched"]["expected"], "negativeControls", len(data["negativeControls"]))


if __name__ == "__main__":
    main()
