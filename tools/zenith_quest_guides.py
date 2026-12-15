# 【模块职责】从原始规则选择无接取奖励、无发布人限制的引导任务，核验同包会话、接单及重开。
# 【上游入口与下游输出】读取原始 XML、空种子和冻结服务，输出静态来源摘要、非敏感计数和可核验类来源。
# 【线程模型与不变量】JDK 21 单 JVM、一份合成副本、一个全新角色，不提交任务、不写原件或玩家库。
# 【安全修改指南（供人类与轻量 AI 阅读）】参数同 zenith_quest_frozen.py。只复验游戏会话，不声称 TCP 或实机。

from __future__ import annotations

import os
from pathlib import Path
import tempfile
import zipfile

import zenith_quest_frozen as frozen
import zenith_quest_guards as guards
import zenith_quest_level_cap as levels
import zenith_quest_registration as registration
import zenith_quest_verify as verify
from zenith_quest_deltas import identical, require
from zenith_quest_receipt import parse_fields


TEST = "world/quest/QuestGuideSessionRegression"
TESTS = {TEST, "world/quest/QuestGuideWire", "world/quest/QuestGuideData"}
REQUIRED = registration.MANDATORY | {
    "game/GameContext", "game/QuestSync", "game/QuestSceneSync", "data/dao/CharacterDao",
    "data/dao/QuestRuntimeDao$Outcome", "data/dao/AccountDao", "session/Session", "protocol/QuestLoginSync",
    "protocol/QuestCodec", "protocol/QuestBusinessPackets", "protocol/QuestStateNativeCodec",
    "protocol/RoleBusinessFrames", "world/quest/QuestDeadlockDoctor", "world/quest/UniversalQuestUniverse",
}


def suitable(rule, row):
    if rule.category != "GUIDE" or registration.value(row, "AcceptNpc"):
        return False
    if rule.required or rule.alternatives:
        return False
    accept = row.find("AcceptCondition")
    if accept is None or [part.tag for part in accept] != ["Level"]:
        return False
    lower, upper = registration.level_bounds(registration.value(accept, "Level"))
    if not lower <= 1 <= upper:
        return False
    reward = row.find("AcceptReward")
    return reward is not None and not any(len(item) or item.get("value", "").strip() for item in reward)


def goal(key, row):
    complete = row.find("CompleteCondition")
    counts = {
        "objectives": len(complete.findall("NpcConditions/item")),
        "stages": len(complete.findall("StageConditions/item")),
        "items": len(complete.findall("Items/item")),
    }
    require(sum(value > 0 for value in counts.values()) == 1, "Unknown or mixed guide condition")
    return {"guideId": key, **counts}


def oracle(args):
    source = verify.PRODUCTION / "org/jfzr/data/dao/QuestRuntimeDao.java"
    fields, digest = guards.read_guards(source)
    rules = guards.read_rules(args.seed, fields)
    xml = registration.oracle(args)
    _, templates, equipment, definitions = levels.seed_info(args.seed)
    require(27 in templates and definitions.keys() == rules.keys(), "Seed template or quest drift")
    excluded = {key for key, rule in rules.items() if rule.conditions or rule.rewards}
    for key, row in definitions.items():
        if not guards.condition_strings(row, "UnlockBasicEquipSlots", "CompleteReward") <= equipment:
            excluded.add(key)
    reachable = guards.reached(rules, excluded)
    selected = [key for key in sorted(reachable) if suitable(rules[key], definitions[key])]
    goals = [goal(key, definitions[key]) for key in selected]
    totals = {kind: sum(row[kind] for row in goals) for kind in ("stages", "objectives", "items")}
    identical(totals, {"stages": 10, "objectives": 6, "items": 6}, "Review objective totals")
    require(len(selected) == 21 and levels.CONTROL in reachable, "Unexpected sample")
    with registration.readonly(args.seed) as db:
        maximum, = db.execute("SELECT value FROM gameplay_setting WHERE key='quest.max_accepted'")
        require(int(maximum[0]) >= len(selected), "Too many guide quests for one new role")
    return {
        "sourceSha256": digest, "resources": xml["inputs"], "selectedSha256": registration.digest(selected),
        "registration": xml["templates"][27],
        "selected": goals, "totals": totals, "maximumAccepted": int(maximum[0]), "issuerControl": levels.CONTROL,
    }


def expected_rows(reference):
    goals = reference["selected"]
    count = len(goals)
    registration_row = reference["registration"]
    catalog = {"total": registration_row["indexed"], "digest": registration_row["sha256"]}
    rows = [{"guideRegister": "initial", **catalog}, *goals[:8]]
    rows.append({"guideNotice": "AVAILABLE", "changed": False, "tracked": 8})
    rows.extend(goals[8:])
    rows.append({"guideNotice": "ACCEPTED", "changed": True, "tracked": 8})
    for name in ("initial", "reopened"):
        if name == "reopened":
            rows.append({"guideRegister": name, **catalog})
        rows.append({"guideSession": name, "refusedNpc": 1, "replay": count, "missingItems": 6,
                     "foreignRefused": 1, "login": count})
    rows.append({"guides": count, "sessions": 2, "tracked": 8, "matches": count, "history": 0, "awards": 0})
    return rows


def verify_rows(lines, expected):
    observed = [parse_fields(line) for line in lines if line.startswith("guide")]
    identical(observed, expected, "Guide receipt mismatch")
    require(not any(" ERROR " in line or "Exception" in line for line in lines), "Unexpected JVM failure")
    return [row for row in observed if 'guideId' not in row]


def controls(lines, expected):
    payload = [line for line in lines if line.startswith("guide")]
    bad = [
        payload[:-1], [*payload, payload[0]], [payload[1], payload[0], *payload[2:]],
        [row.replace("awards=0", "awards=1") for row in payload],
        [row.replace("changed=false", "changed=0") for row in payload],
        [row.replace("guideSession=reopened", "guideSession=initial") for row in payload],
        [row.replace("objectives=2", "objectives=1") for row in payload],
        [row.replace("foreignRefused=1", "foreignRefused=0") for row in payload],
        [row.replace("login=21", "login=20") for row in payload],
    ]
    for trial in bad:
        try:
            verify_rows(trial, expected)
        except ValueError:
            continue
        raise ValueError("Altered guide receipt accepted")
    return len(bad)


def binding(work, jar, application):
    classes = work / "classes"
    root = classes / frozen.ROOT
    loose = {path.relative_to(root).as_posix()[:-6]: verify.sha256(path) for path in classes.rglob("*.class")}
    require({k.split("$")[0] for k in loose} == TESTS, "Unexpected test output")
    loaded = set()
    log = work / "guides-classes.log"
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
        require((key in loose and path == classes) or (key in application and path == jar), "Class path drift")
        loaded.add(key)
    require((REQUIRED | set(loose)) <= loaded, "Required classes missing: " + str(sorted(REQUIRED - loaded)))
    return {"test": loose, "business": {k: application[k] for k in sorted(loaded - set(loose))},
            "classesLogSha256": verify.sha256(log)}


def execute(args, work, sources, libs, ids):
    classes = work / "classes"
    classes.mkdir()
    classpath = os.pathsep.join(map(str, (args.jar, classes, *libs)))
    compile_command = [
        verify.jdk("javac"), "-J-Xmx512m", "--release", "21", "-encoding", "UTF-8",
        "-proc:none", "-cp", classpath, "-d", str(classes), *map(str, sources),
    ]
    command = [
        verify.jdk("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={work}",
        f"-Djfzr.log.dir={work / 'logs'}", "-Xlog:class+load=info:file=guides-classes.log:level,tags",
        "-cp", classpath, "org.jfzr." + TEST.replace("/", "."), str(args.resource), str(args.seed), *ids,
    ]
    build = verify.run(work, "compile", compile_command)
    trial = verify.run(work, "guides", command)
    require(not any(work.glob("guides-private-*")) and not any(work.rglob("*.db")), "Private DB remained")
    return {"compile": build, "execute": trial}


def main():
    args = frozen.options()
    work = Path(tempfile.mkdtemp(prefix="quest-guides-", dir=args.work))
    print("Evidence:", work, flush=True)
    with zipfile.ZipFile(args.jar) as archive:
        application = frozen.application_entries(archive)
    require(not any(key.split("$")[0] in TESTS for key in application), "Tests present in runtime")
    sources = [verify.TESTS / (name.split("/")[-1] + ".java") for name in sorted(TESTS)]
    libraries = sorted((verify.ROOT / "app/lib").glob("*.jar"))
    inputs = [*sources, Path(__file__), Path(levels.__file__), args.jar, args.seed, *libraries]
    hashes = {path: verify.sha256(path) for path in inputs}
    require(hashes[args.jar] == args.jar_sha256, "Wrong service JAR")
    reference = oracle(args)
    expected = expected_rows(reference)
    result = {
        "scope": "One fresh default Lv1 role: guide acceptance, notice replacement, restart and two sessions.",
        "boundary": "EmbeddedChannel; no TCP, client playback, completion, award or live-save access.",
        "auditFiles": verify.audit(work), "formalAcceptance": False,
        "inputs": {p.name: value for p, value in hashes.items()}, "oracle": reference,
    }
    ids = [row["guideId"] for row in reference["selected"]]
    result.update(execute(args, work, sources, libraries, ids))
    result["binding"] = binding(work, args.jar, application)
    lines = (work / "guides.log").read_text(encoding="utf-8").splitlines()
    result["verified"] = verify_rows(lines, expected)
    result["negativeControls"] = controls(lines, expected)
    require(all(verify.sha256(p) == value for p, value in hashes.items()), "Input digest changed")
    require(reference == oracle(args), "Guide sources changed")
    target = work / "quest-guides.json"
    verify.save(target, result)
    print("guidesSha256", verify.sha256(target), "businessClasses", len(result["binding"]["business"]))
    print(result["verified"], "negativeControls", result["negativeControls"])


if __name__ == "__main__":
    main()
