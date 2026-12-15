# 【模块职责】独立计算等级上限和两条超限任务，核对真实注册、接取拒绝、对照持久化及重开。
# 【上游入口与下游输出】固定服务包、静态空种子和 Resource；输出原始来源摘要、JVM 绑定和脱敏计数。
# 【线程模型与不变量】只读输入、单独测试 JVM，不注入角色等级，不修改源表、奖励、许可证或旧证据。
# 【安全修改指南（供人类与轻量 AI 阅读）】参数同 zenith_quest_frozen.py；仅验证普通接取，不推断批量交付路径。

from __future__ import annotations

from collections import Counter
import os
from pathlib import Path
import tempfile
from xml.etree import ElementTree
import zipfile

import zenith_quest_frozen as frozen
import zenith_quest_guards as guards
import zenith_quest_registration as registration
import zenith_quest_verify as verify
from zenith_quest_deltas import identical, require
from zenith_quest_receipt import parse_fields


TEST = "world/quest/QuestLevelCapRegression"
CONTROL = "Information_Mentor_001"
REQUIRED = (registration.MANDATORY - {"data/dao/QuestDao"}) | {
    "balance/SoloProgressionPolicy", "data/dao/QuestRuntimeDao$Outcome", "data/dao/QuestAuxiliaryDao",
    "protocol/SdbSectorReader",
}


def seed_info(path):
    with registration.readonly(path) as db:
        db.execute("PRAGMA query_only=ON")
        value, = db.execute("SELECT value FROM gameplay_setting WHERE key='progression.max_level'")
        templates = dict(db.execute("SELECT class_type,class_code FROM class_template"))
        require(len(templates) == 12 and len(set(templates.values())) == 12, "Unexpected starting templates")
        for table in ("account", "game_character", "character_inventory", "character_quest_history"):
            count, = db.execute("SELECT COUNT(*) FROM " + table)
            require(count == (0,), "Expected empty static seed")
        valid = {name for name, in db.execute("SELECT name FROM quest_equip_part_enum")}
        source = "SELECT quest_id,definition_xml FROM quest_rule_definition ORDER BY quest_id"
        rules = {key: ElementTree.fromstring(row) for key, row in db.execute(source)}
    return int(value[0]), sorted(templates), valid, rules


def oracle(args):
    directory = args.resource / "Common/Database"
    xml = registration.oracle(args)
    config = directory / "GeneralInfo_CN.xml"
    xml["inputs"]["GeneralInfo_CN.xml"] = verify.sha256(config)
    limit, = ElementTree.parse(config).iter("MaxLevel")
    cap, types, equipment, definitions = seed_info(args.seed)
    identical(int(limit.get("value")), cap, "Imported level cap differs from current Resource")
    runtime = verify.PRODUCTION / "org/jfzr/data/dao/QuestRuntimeDao.java"
    fields, digest = guards.read_guards(runtime)
    rules = guards.read_rules(args.seed, fields)
    incompatible = {key for key, row in rules.items() if row.conditions or row.rewards}
    unknown = set()
    ranges = {}
    for key, row in definitions.items():
        slots = guards.condition_strings(row, "UnlockBasicEquipSlots", "CompleteReward")
        if not slots <= equipment:
            unknown.add(key)
        accept = row.find("AcceptCondition")
        ranges[key] = registration.level_bounds(registration.value(accept, "Level"))
    require(rules.keys() == definitions.keys(), "Seed key drift")
    before = guards.reached(rules, incompatible | unknown)
    high = {key for key, (low, _) in ranges.items() if low > cap}
    after = guards.reached(rules, incompatible | unknown | high)
    identical(sorted(before & high), ["Event_RuneBox_2013_003", "Pvp_Medal_001"], "Review high-level rules")
    require(CONTROL in after, "Control absent")
    return {
        "sourceSha256": digest, "resources": xml["inputs"], "cap": cap, "templates": types,
        "targets": {key: ranges[key] for key in sorted(before & high | {CONTROL})},
        "aboveCapEnabled": len(high), "candidateCountBefore": len(before), "candidateCountAfter": len(after),
        "additionalIndirect": sorted(before - high - after), "candidateDigest": registration.digest(after),
    }


def expected_rows(oracle_data):
    levels = oracle_data["targets"]
    types = oracle_data["templates"]
    denied = []
    controls = []
    for reopen in (False, True):
        for number in types:
            for key in sorted(set(levels) - {CONTROL}):
                denied.append({"levelDenied": key, "template": number, "reopen": reopen,
                               "code": "ACCEPT_LEVEL_REQUIRED"})
            controls.append({"levelControl": number, "changed": not reopen, "registered": int(not reopen)})
    summary = {
        "levelCap": oracle_data["cap"], "templates": len(types),
        "denied": len(denied), "controls": len(types), "committedAwards": 0,
    }
    rows = [{"levelRule": key, "min": low, "max": high} for key, (low, high) in levels.items()]
    return rows + denied + controls + [summary]


def key_value(row):
    return tuple((k, type(v).__name__, str(v)) for k, v in sorted(row.items()))


def verify_rows(lines, expected):
    observed = [parse_fields(line) for line in lines if line.startswith("level")]
    require(Counter(map(key_value, observed)) == Counter(map(key_value, expected)), "Level receipt mismatch")
    if any(" ERROR " in line or "Exception" in line for line in lines):
        raise ValueError("Unexpected JVM failure")
    return expected[-1]


def controls(lines, expected):
    payload = [line for line in lines if line.startswith("level")]
    bad = [
        payload[:-1], [*payload, payload[0]], [row.replace("reopen=true", "reopen=false") for row in payload],
        [row.replace("ACCEPT_LEVEL_REQUIRED", "INELIGIBLE") for row in payload],
        [row.replace("committedAwards=0", "committedAwards=1") for row in payload],
        [row.replace("changed=false", "changed=true") for row in payload],
        [row.replace("registered=1", "registered=true") for row in payload],
        [row.replace("levelCap=", "levelCap=1") for row in payload],
    ]
    for trial in bad:
        try:
            verify_rows(trial, expected)
        except ValueError as failure:
            if str(failure) == "Level receipt mismatch":
                continue
            raise
        raise ValueError("Altered level receipt accepted")
    return len(bad)


def binding(work, jar, application):
    classes = work / "classes"
    root = classes / frozen.ROOT
    loose = {path.relative_to(root).as_posix()[:-6]: verify.sha256(path) for path in classes.rglob("*.class")}
    require(set(loose) == {TEST}, "Unexpected test output")
    loaded = set()
    log = work / "ceiling-classes.log"
    for line in log.read_text(encoding="utf-8").splitlines():
        label, found, origin = line.partition(" source: ")
        name = label.rsplit(" ", 1)[-1]
        if not found or not name.startswith("org.jfzr."):
            continue
        key = name[len("org.jfzr."):].replace(".", "/")
        if "$$Lambda/" in key:
            host = key.split("$$Lambda/", 1)[0]
            owner = host.split("$", 1)[0]
            require({host, owner} <= loaded and origin == "org.jfzr." + owner.replace("/", "."), "Bad lambda")
            continue
        path = frozen.origin(origin)
        require((key == TEST and path == classes) or (key in application and path == jar), "Class path drift")
        loaded.add(key)
    require((REQUIRED | {TEST}) <= loaded, "Required classes missing: " + str(sorted(REQUIRED - loaded)))
    return {"test": loose, "business": {k: application[k] for k in sorted(loaded - {TEST})},
            "classesLogSha256": verify.sha256(log)}


def execute(args, work, source, libs):
    classes = work / "classes"
    classes.mkdir()
    classpath = os.pathsep.join(map(str, (args.jar, classes, *libs)))
    compile_command = [
        verify.jdk("javac"), "-J-Xmx512m", "--release", "21", "-encoding", "UTF-8",
        "-proc:none", "-cp", classpath, "-d", str(classes), str(source),
    ]
    command = [
        verify.jdk("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={work}",
        f"-Djfzr.log.dir={work / 'logs'}", "-Xlog:class+load=info:file=ceiling-classes.log:level,tags",
        "-cp", classpath, "org.jfzr." + TEST.replace("/", "."), str(args.resource), str(args.seed),
    ]
    build = verify.run(work, "compile", compile_command)
    trial = verify.run(work, "ceiling", command)
    require(not any(work.glob("ceiling-private-*")) and not any(work.rglob("*.db")), "Private DB remained")
    return {"compile": build, "execute": trial}


def main():
    args = frozen.options()
    work = Path(tempfile.mkdtemp(prefix="quest-ceiling-", dir=args.work))
    print("Evidence:", work, flush=True)
    with zipfile.ZipFile(args.jar) as archive:
        application = frozen.application_entries(archive)
    require(not any(key.split("$")[0] == TEST for key in application), "Tests present in runtime")
    source = verify.TESTS / "QuestLevelCapRegression.java"
    libraries = sorted((verify.ROOT / "app/lib").glob("*.jar"))
    inputs = [source, Path(__file__), args.jar, args.seed, *libraries]
    hashes = {path: verify.sha256(path) for path in inputs}
    require(hashes[args.jar] == args.jar_sha256, "Wrong service JAR")
    reference = oracle(args)
    expected = expected_rows(reference)
    result = {
        "scope": "12 synthetic default Lv1 templates; no level change, completion, award or live-save access.",
        "boundary": "Static level and guard upper bounds are not actual playable counts or Lv75 test roles.",
        "auditFiles": verify.audit(work), "formalAcceptance": False,
        "inputs": {p.name: value for p, value in hashes.items()}, "oracle": reference,
    }
    result.update(execute(args, work, source, libraries))
    result["binding"] = binding(work, args.jar, application)
    lines = (work / "ceiling.log").read_text(encoding="utf-8").splitlines()
    result["verified"] = verify_rows(lines, expected)
    result["negativeControls"] = controls(lines, expected)
    require(all(verify.sha256(p) == value for p, value in hashes.items()), "Input digest changed")
    require(reference == oracle(args), "Level sources changed")
    target = work / "quest-ceiling.json"
    verify.save(target, result)
    print("ceilingSha256", verify.sha256(target), "businessClasses", len(result["binding"]["business"]))
    print(result["verified"], "negativeControls", result["negativeControls"])


if __name__ == "__main__":
    main()
