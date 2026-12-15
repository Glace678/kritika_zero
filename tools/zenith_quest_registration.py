# 【模块职责】按真实启用 XML 独立计算空历史 Lv1 的可见集合，核对同一服务 JAR 的索引及逐项注册。
# 【上游入口与下游输出】只读取显式选定的静态种子和资源，隔离 JVM 运行，输出每个模板的集合摘要及来源。
# 【线程模型与不变量】串行只复制一份空种子；AVAILABLE 不是接取、可通关、教程初始化或实际登录证明。
# 【安全修改指南（供人类与轻量 AI 阅读）】使用与 zenith_quest_frozen.py 相同参数，只允许已核验的服务包。

from __future__ import annotations

from collections import Counter
import hashlib
import os
from pathlib import Path
import re
import shutil
import tempfile
from xml.etree import ElementTree
import zipfile

import zenith_quest_frozen as frozen
import zenith_quest_verify as verify
from zenith_quest_deltas import identical
from zenith_quest_provenance import QUEST_TYPE, readonly, value
from zenith_quest_receipt import parse_fields


TEST = "world/quest/QuestInitialRegistrationRegression"
MANDATORY = {
    "data/Database", "data/QuestRulesMigration", "data/dao/QuestDao", "data/dao/QuestRuntimeDao",
    "data/dao/QuestRuntimeDao$AvailabilityIndex", "data/dao/QuestRuntimeDao$AvailabilityState",
    "data/dao/QuestRulesDao", "world/quest/QuestXmlCorpus", "feature/WriteTxn",
}
KNOWN = {
    "Classes", "Level", "Items", "Licenses", "PrecedingQuests", "PrecedingQuestsTypeOr",
    "InacceptableQuests", "InacceptableWhenCompleted",
}


def level_bounds(text):
    if not text:
        return 0, 2 ** 31 - 1
    match = re.fullmatch(r"\(\s*([0-9]+)\s*,\s*([0-9]+)\s*\)", text)
    if not match:
        raise ValueError("Unexpected level range in this frozen catalog")
    return int(match[1]), int(match[2])


def allowed_templates(rule, templates):
    entry = rule.find("AcceptCondition")
    if entry is None:
        raise ValueError("Review missing acceptance section")
    lower, upper = level_bounds(value(entry, "Level"))
    if not lower <= 1 <= upper:
        return set()
    for part in entry:
        if part.tag not in KNOWN and (len(part) or part.get("value", "") not in {"", "0", "false", "NONE"}):
            return set()
    for name in ("PrecedingQuests", "PrecedingQuestsTypeOr", "Licenses"):
        if any(part.get("value", "").strip() or len(part) for part in entry.findall(name + "/item")):
            return set()
    if any(int(value(item, "value")) > 0 for item in entry.findall("Items/item")):
        return set()
    classes = {item.get("value") for item in entry.findall("Classes/item") if item.get("value")}
    return {number for number, code in templates.items() if not classes or code in classes}


def listed(root):
    directory = root / "Quest"
    index = root / "QuestList.xml"
    entries = ElementTree.parse(index).findall("QuestList/item")
    files = []
    for entry in entries:
        match = re.fullmatch(r"/Database/Quest/([a-zA-Z0-9_-]+\.xml)", entry.get("value", ""))
        if not match or entry.get("type") != "resource":
            raise ValueError("Unsupported quest list entry")
        path = directory / match[1]
        if path in files or path.is_symlink() or not path.resolve(strict=True).is_relative_to(root.resolve()):
            raise ValueError("Unexpected quest source")
        files.append(path)
    return sorted(files, key=lambda path: not path.name.endswith("_CN.xml"))


def digest(ids):
    return hashlib.sha256("\n".join(sorted(ids)).encode("utf-8")).hexdigest()


def by_category(ids, categories):
    return dict(Counter(categories[item] for item in ids))


def oracle(args):
    with readonly(args.seed) as db:
        templates = dict(db.execute("SELECT class_type,class_code FROM class_template"))
    if len(templates) != 12 or len(set(templates.values())) != 12:
        raise ValueError("Review starting template identities")
    root = args.resource / "Common/Database"
    categories = {}
    main_minimum = {}
    available = {number: set() for number in templates}
    hashes = {"QuestList.xml": verify.sha256(root / "QuestList.xml")}
    for file in listed(root):
        hashes[file.relative_to(root).as_posix()] = verify.sha256(file)
        for item in ElementTree.parse(file).findall("Quests/item"):
            key = value(item, "Id")
            if item.get("type") != QUEST_TYPE or not key or not value(item, "Category"):
                raise ValueError("Unknown quest identity")
            if key in categories:
                continue
            categories[key] = value(item, "Category")
            if categories[key] == "MAIN":
                main_minimum[key] = level_bounds(value(item.find("AcceptCondition"), "Level"))[0]
            for number in allowed_templates(item, templates):
                available[number].add(key)
    if len(categories) != 2067 or any(verify.sha256(root / key) != sha for key, sha in hashes.items()):
        raise ValueError("Review XML count or changing sources")
    unique = set.union(*available.values())
    shared = set.intersection(*available.values())
    expected = {}
    for number, ids in available.items():
        expected[number] = {
            "initialTemplate": number, "code": templates[number], "indexed": len(ids),
            "fallback": len(ids), "repeat": 0, "sha256": digest(ids),
        }
    return {
        "inputs": hashes, "templates": expected, "union": len(unique), "intersection": len(shared),
        "unionByCategory": by_category(unique, categories), "sharedByCategory": by_category(shared, categories),
        "categoriesByTemplate": {number: by_category(ids, categories) for number, ids in available.items()},
        "unionDigest": digest(unique), "intersectionDigest": digest(shared),
        "mainRules": len(main_minimum), "mainLowestLevel": min(main_minimum.values()),
        "firstMainMinimum": main_minimum["Ep01Stage01_001"],
    }


def evidence(lines, expected):
    results = {}
    for line in lines:
        if not line.startswith("initialTemplate="):
            continue
        sample = parse_fields(line)
        number = sample["initialTemplate"]
        if number in results:
            raise ValueError("Duplicate template result")
        identical(sample, expected.get(number), "Template, repeat count or exact ID-set mismatch")
        results[number] = sample
    if results != expected:
        raise ValueError("Missing template result")
    rejected, = [parse_fields(line) for line in lines if line.startswith("registrationRejected=")]
    summary, = [parse_fields(line) for line in lines if line.startswith("registrationRows=")]
    rejection = {"registrationRejected": 40, "items": 37, "disabled": 3, "calls": 80, "writes": 0}
    identical(rejected, rejection, "Missing inert-ID rejection")
    rows = sum(sample["indexed"] + sample["fallback"] for sample in results.values())
    required = {
        "registrationRows": rows, "owners": 24, "crossovers": 24, "level": 1,
        "completed": 0, "awards": 0, "licenses": 0,
    }
    identical(summary, required, "Unexpected persistence or side effects")
    return {"registered": summary, "rejections": rejected, "verifiedTemplates": len(results)}


def controls(lines, expected):
    first = next(line for line in lines if line.startswith("initialTemplate="))
    rejected, = [line for line in lines if line.startswith("registrationRejected=")]
    outcome, = [line for line in lines if line.startswith("registrationRows=")]
    reason = "Template, repeat count or exact ID-set mismatch"
    probes = [
        ("duplicate", [*lines, first], "Duplicate template result"),
        ("omitted", [line for line in lines if line != first], "Missing template result"),
    ]
    for label, target, marker, alternate, error in [
        ("wrongIds", first, "sha256=", "sha256=changed", reason),
        ("booleanRepeat", first, "repeat=0", "repeat=false", reason),
        ("awarded", outcome, "awards=0", "awards=1", "Unexpected persistence or side effects"),
        ("inertWrite", rejected, "writes=0", "writes=1", "Missing inert-ID rejection"),
    ]:
        changed = lines.copy()
        changed[changed.index(target)] = target.replace(marker, alternate, 1)
        probes.append((label, changed, error))
    results = {}
    for label, changed, error in probes:
        try:
            evidence(changed, expected)
        except ValueError as failure:
            if str(failure) != error:
                raise
            results[label] = error
            continue
        raise ValueError("False registration evidence accepted: " + label)
    return results


def class_bindings(work, jar, classes, application):
    root = classes / frozen.ROOT
    tests = {p.relative_to(root).as_posix()[:-6]: verify.sha256(p) for p in root.rglob("*.class")}
    if TEST not in tests or any(key.split("$", 1)[0] != TEST for key in tests):
        raise ValueError("Loose business classes must never appear on this classpath")
    loaded = set()
    log = work / "registration-classes.log"
    for line in log.read_text(encoding="utf-8").splitlines():
        prefix, separator, source = line.partition(" source: ")
        name = prefix.rsplit(" ", 1)[-1]
        if not separator or not name.startswith("org.jfzr."):
            continue
        key = name[len("org.jfzr."):].replace(".", "/")
        if "$$Lambda/" in key:
            host = key.split("$", 1)[0]
            if host not in loaded or source != "org.jfzr." + host.replace("/", "."):
                raise ValueError("Unverified generated class")
            continue
        if key in application and frozen.origin(source) == jar:
            loaded.add(key)
        elif key in tests and frozen.origin(source) == classes:
            loaded.add(key)
        else:
            raise ValueError("Unverified origin for " + key)
    if TEST not in loaded or not MANDATORY <= loaded:
        raise ValueError("Incomplete registration class evidence")
    return {
        "classesLogSha256": verify.sha256(log), "test": tests,
        "business": {key: application[key] for key in sorted(loaded) if key in application},
    }


def run(args, work):
    if shutil.disk_usage(work).free < args.seed.stat().st_size + 512 * 1024 * 1024:
        raise ValueError("Need space for one isolated seed and journal")
    with zipfile.ZipFile(args.jar) as archive:
        application = frozen.application_entries(archive)
    if any(key.split("$", 1)[0] == TEST for key in application):
        raise ValueError("Test included in frozen service")
    source = verify.TESTS / "QuestInitialRegistrationRegression.java"
    libraries = sorted((verify.ROOT / "app/lib").glob("*.jar"))
    classes = work / "classes"
    classes.mkdir()
    classpath = os.pathsep.join(str(path) for path in (args.jar, classes, *libraries))
    data = {
        "auditFiles": verify.audit(work), "testSha256": verify.sha256(source),
        "jarSha256": args.jar_sha256, "seedSha256": verify.sha256(args.seed),
        "libraries": {path.name: verify.sha256(path) for path in libraries},
        "scope": "Initial AVAILABLE under empty owner state. Not login, acceptance or quest completion.",
        "formalAcceptance": False,
    }
    data["oracle"] = oracle(args)
    compile_command = [
        verify.jdk("javac"), "-J-Xmx512m", "--release", "21", "-encoding", "UTF-8",
        "-proc:none", "-cp", classpath, "-d", str(classes), str(source),
    ]
    data["compile"] = verify.run(work, "compile", compile_command)
    java = [
        verify.jdk("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={work}",
        f"-Djfzr.log.dir={work / 'logs'}", "-Xlog:class+load=info:file=registration-classes.log:level,tags",
        "-cp", classpath, "org.jfzr." + TEST.replace("/", "."), str(args.resource), str(args.seed), str(work),
    ]
    data["execute"] = verify.run(work, "registration", java)
    data["binding"] = class_bindings(work, args.jar, classes, application)
    if verify.sha256(source) != data["testSha256"] or verify.sha256(args.jar) != data["jarSha256"]:
        raise ValueError("Changing service or test")
    if verify.sha256(args.seed) != data["seedSha256"] or any(work.glob("initial-private-*")):
        raise ValueError("Changing seed or unremoved temporary database")
    rows = (work / "registration.log").read_text(encoding="utf-8").splitlines()
    data["outcome"] = evidence(rows, data["oracle"]["templates"])
    data["negativeControls"] = controls(rows, data["oracle"]["templates"])
    directory = args.resource / "Common/Database"
    for name, digest_value in data["oracle"]["inputs"].items():
        if verify.sha256(directory / name) != digest_value:
            raise ValueError("Resource changed during JVM run")
    output = work / "quest-registration.json"
    verify.save(output, data)
    print("registrationSha256", verify.sha256(output), "classes", len(data["binding"]["business"]))
    print("union", data["oracle"]["union"], "intersection", data["oracle"]["intersection"], data["outcome"])


def main():
    args = frozen.options()
    work = Path(tempfile.mkdtemp(prefix="quest-registration-", dir=args.work))
    print(f"Evidence: {work}", flush=True)
    run(args, work)


if __name__ == "__main__":
    main()
