# 【模块职责】独立检查 41 条无接取奖励、含未匹配完成条件的任务与一条可交对照的真实持久化结果。
# 【上游入口与下游输出】只读静态种子、QuestRuntimeDao 守卫及冻结 JAR；编译专用测试，保存集合摘要和反证。
# 【线程模型与不变量】串行封闭 JVM；禁止提交、改生产规则或发奖，ACCEPT 去重行必须与奖励区分。
# 【安全修改指南（供人类与轻量 AI 阅读）】参数同 zenith_quest_registration.py；修改条件时重核分组与拒绝样本。

from __future__ import annotations

from collections import defaultdict
import os
from pathlib import Path
import tempfile
from xml.etree import ElementTree
import zipfile

import zenith_quest_frozen as frozen
import zenith_quest_guards as guards
import zenith_quest_registration as registration
import zenith_quest_verify as verify
from zenith_quest_deltas import identical
from zenith_quest_receipt import parse_fields


TEST = "world/quest/QuestEmptyRewardRegression"
REQUIRED = (registration.MANDATORY - {"data/dao/QuestDao"}) | {
    "data/dao/QuestRuntimeDao$Outcome", "data/dao/QuestAuxiliaryDao",
}
CONTROL = "Information_Mentor_001"


def populated(section, empty):
    return {part.tag for part in section if len(part) or part.get("value", "") not in empty}


def classify(key, rule, report, groups, excluded, empty):
    why = report["unsupportedById"].get(key, [])
    bonus = report["rewardUnsupportedById"].get(key, [])
    present = populated(rule.find("AcceptReward"), empty)
    if present:
        if bonus:
            excluded["unsupportedReward"].add(key)
        elif why:
            excluded["unsupportedConditionWithReward"].add(key)
        else:
            excluded["otherAcceptReward"].add(key)
    elif key == CONTROL and not why and not bonus:
        if populated(rule.find("CompleteCondition"), empty) != {"MinimumDifficulty"}:
            raise ValueError("Review control's completion conditions")
        groups["control"].add(key)
    elif why:
        field, = why
        if not field.startswith("complete.") or bonus:
            raise ValueError("Review mixed condition or reward")
        kind = field.split(".", 1)[1]
        if populated(rule.find("CompleteCondition"), empty) - {"MinimumDifficulty"} != {kind}:
            raise ValueError("Other populated completion conditions")
        groups[kind].add(key)


def candidates(seed, report):
    empty = set(report["source"]["guards"]["empty"]["fields"])
    groups = defaultdict(set)
    excluded = defaultdict(set)
    with registration.readonly(seed) as db:
        templates = dict(db.execute("SELECT class_type,class_code FROM class_template"))
        if len(templates) != 12 or templates[27] != "SIDECHARACTER3":
            raise ValueError("Review starting templates")
        sql = "SELECT quest_id,definition_xml FROM quest_rule_definition"
        for key, definition in db.execute(sql):
            rule = ElementTree.fromstring(definition)
            if registration.allowed_templates(rule, templates) != set(templates):
                continue
            classify(key, rule, report, groups, excluded, empty)
    expected = {"AutoBattleConditions": 27, "RaidConditions": 6, "SlotOpening": 8, "control": 1}
    if {k: len(v) for k, v in groups.items()} != expected:
        raise ValueError("Unexpected candidate groups")
    omitted = {"unsupportedReward": 1, "unsupportedConditionWithReward": 8, "otherAcceptReward": 2}
    if {k: len(v) for k, v in excluded.items()} != omitted:
        raise ValueError("Review nonempty accept rewards excluded from experiment")
    return groups, excluded


def expected_groups(groups):
    measures = {}
    for name, keys in groups.items():
        ready = int(name == "control")
        measures[name] = {
            "acceptGroup": name, "owners": len(keys), "accepted": len(keys) - ready,
            "ready": ready, "sha256": registration.digest(keys),
        }
    return measures


def evidence(lines, expected):
    result = {}
    for line in lines:
        if not line.startswith("acceptGroup="):
            continue
        group = parse_fields(line)
        key = group["acceptGroup"]
        if key in result:
            raise ValueError("Repeated group")
        identical(group, expected.get(key), "Wrong state or identity")
        result[key] = group
    if result != expected:
        raise ValueError("Missing group")
    totals, = [parse_fields(line) for line in lines if line.startswith("acceptRows=")]
    size = sum(group["owners"] for group in result.values())
    reference = {
        "acceptRows": size, "class": 27, "level": 1, "events": size, "repeatCalls": 2 * size,
        "refreshCalls": 2 * size, "reopened": size, "repeatWrites": 0,
        "completed": 0, "awards": 0, "licenses": 0,
    }
    identical(totals, reference, "Wrong totals, repeat or side effect")
    return {"groups": result, "totals": totals}


def controls(lines, expected):
    group, = [line for line in lines if line.startswith("acceptGroup=AutoBattleConditions ")]
    count, = [line for line in lines if line.startswith("acceptRows=")]
    proposals = [
        ("duplicate", [*lines, group], "Repeated group"),
        ("absent", [line for line in lines if line != group], "Missing group"),
    ]
    bad = "Wrong totals, repeat or side effect"
    for name, line, old, new, reason in [
        ("ids", group, "sha256=", "sha256=wrong", "Wrong state or identity"),
        ("state", group, "ready=0", "ready=1", "Wrong state or identity"),
        ("events", count, "events=42", "events=41", bad),
        ("award", count, "awards=0", "awards=1", bad),
        ("submitted", count, "completed=0", "completed=1", bad),
        ("boolean", count, "repeatWrites=0", "repeatWrites=false", bad),
    ]:
        changed = list(lines)
        changed[changed.index(line)] = line.replace(old, new, 1)
        proposals.append((name, changed, reason))
    results = {}
    for name, changed, reason in proposals:
        try:
            evidence(changed, expected)
        except ValueError as error:
            if str(error) != reason:
                raise
            results[name] = reason
            continue
        raise ValueError("False acceptance evidence passed: " + name)
    return results


def class_proof(work, jar, application):
    location = work / "classes"
    root = location / frozen.ROOT
    loose = {path.relative_to(root).as_posix()[:-6]: verify.sha256(path) for path in root.rglob("*.class")}
    if TEST not in loose or any(key.split("$", 1)[0] != TEST for key in loose):
        raise ValueError("Unexpected loose class")
    loaded = set()
    log = work / "accept-classes.log"
    for line in log.read_text(encoding="utf-8").splitlines():
        prefix, separator, origin = line.partition(" source: ")
        name = prefix.rsplit(" ", 1)[-1]
        if not separator or not name.startswith("org.jfzr."):
            continue
        key = name[len("org.jfzr."):].replace(".", "/")
        if "$$Lambda/" in key:
            host = key.split("$$Lambda/", 1)[0]
            owner = host.split("$", 1)[0]
            if not {owner, host} <= loaded or origin != "org.jfzr." + owner.replace("/", "."):
                raise ValueError("Unverified generated class")
            continue
        source = frozen.origin(origin)
        if not ((key in loose and source == location) or (key in application and source == jar)):
            raise ValueError("Unverified business or test class")
        loaded.add(key)
    if TEST not in loaded or not REQUIRED <= loaded:
        raise ValueError("Incomplete JVM class evidence: " + str(sorted(REQUIRED - loaded)))
    return {
        "classesLogSha256": verify.sha256(log), "test": loose,
        "business": {key: application[key] for key in sorted(loaded & set(application))},
    }


def experiment(work, args, source, libraries):
    classes = work / "classes"
    classes.mkdir()
    classpath = os.pathsep.join(str(item) for item in (args.jar, classes, *libraries))
    compile_command = [
        verify.jdk("javac"), "-J-Xmx512m", "--release", "21", "-encoding", "UTF-8",
        "-proc:none", "-cp", classpath, "-d", str(classes), str(source),
    ]
    command = [
        verify.jdk("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={work}",
        f"-Djfzr.log.dir={work / 'logs'}", "-Xlog:class+load=info:file=accept-classes.log:level,tags",
        "-cp", classpath, "org.jfzr." + TEST.replace("/", "."), str(args.resource), str(args.seed), str(work),
    ]
    build = verify.run(work, "compile", compile_command)
    execute = verify.run(work, "accept", command)
    if any(work.glob("accept-private-*")):
        raise ValueError("Unremoved private database")
    return {"compile": build, "execute": execute}


def main():
    args = frozen.options()
    work = Path(tempfile.mkdtemp(prefix="quest-accept-", dir=args.work))
    print(f"Evidence: {work}", flush=True)
    with zipfile.ZipFile(args.jar) as archive:
        application = frozen.application_entries(archive)
    if any(key.split("$", 1)[0] == TEST for key in application):
        raise ValueError("Test present in frozen service")
    source = verify.TESTS / "QuestEmptyRewardRegression.java"
    guard = verify.PRODUCTION / "org/jfzr/data/dao/QuestRuntimeDao.java"
    libraries = sorted((verify.ROOT / "app/lib").glob("*.jar"))
    sources = [source, guard, args.seed, args.jar, *libraries]
    hashes = {path: verify.sha256(path) for path in sources}
    if hashes[args.jar] != args.jar_sha256:
        raise ValueError("Service changed before verification")
    xml = registration.oracle(args)
    checks = guards.report(args.seed, guard)
    groups, excluded = candidates(args.seed, checks)
    expected = expected_groups(groups)
    data = {
        "auditFiles": verify.audit(work), "inputs": {file.name: digest for file, digest in hashes.items()},
        "questXml": xml["inputs"], "formalAcceptance": False,
        "completedFieldsGuard": checks["source"]["guards"]["complete"],
        "inputSeparation": "Each target has just its omitted field beyond optional MinimumDifficulty.",
        "scope": "42 synthetic roles; ACCEPT event only. No quest submission, award, login or gameplay proof.",
        "excludedSharedWithAcceptReward": {name: len(keys) for name, keys in excluded.items()},
    }
    data.update(experiment(work, args, source, libraries))
    data["binding"] = class_proof(work, args.jar, application)
    lines = (work / "accept.log").read_text(encoding="utf-8").splitlines()
    data["verified"] = evidence(lines, expected)
    data["negativeControls"] = controls(lines, expected)
    if any(verify.sha256(path) != digest for path, digest in hashes.items()):
        raise ValueError("Input changed during test")
    directory = args.resource / "Common/Database"
    if any(verify.sha256(directory / key) != digest for key, digest in xml["inputs"].items()):
        raise ValueError("Resource changed during test")
    output = work / "quest-accept.json"
    verify.save(output, data)
    print("acceptanceSha256", verify.sha256(output), "businessClasses", len(data["binding"]["business"]))
    print(data["verified"]["totals"], "negativeControls", len(data["negativeControls"]))


if __name__ == "__main__":
    main()
