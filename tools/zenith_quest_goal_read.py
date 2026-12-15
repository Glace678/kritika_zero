# 【模块职责】对同包 QuestDao 逐任务复验原始定义和 NPC 目标读取，真实异常使本项返回非零。
# 【上游入口与下游输出】按 zenith_quest_frozen.py 参数指定 JAR、Resource、空种子和工作区，保留汇总及异常。
# 【线程模型与不变量】只生成一份最小投影；真实 DAO 连同一数据库，断言无玩家表与角色、无进度变化。
# 【安全修改指南（供人类与轻量 AI 阅读）】不要吞掉不识别的异常；比对匹配只说明查到了问题，不能声称游戏已修复。

from __future__ import annotations

import os
from pathlib import Path
import tempfile
import zipfile

from zenith_source_audit import field, grammar, position, walk
from zenith_quest_deltas import identical, require
from zenith_quest_receipt import parse_fields
import zenith_quest_frozen as frozen
import zenith_quest_goal_cases as cases
import zenith_quest_predicate_source as source
import zenith_quest_verify as verify


TEST = "world/quest/QuestGoalReadRegression"
REQUIRED = {"data/Database", source.DAO, source.DAO + "$Def", source.DAO + "$Objective"}


def locations(dao):
    root = grammar("java").parse(dao.read_bytes()).root_node
    require(not root.has_error, "Unreadable DAO source")
    body = source.method(root, "killConditions")
    parses = []
    throws = []
    for node in walk(body):
        if node.type == "method_invocation" and field(node, "name") == "parseInt":
            require(source.compact(node) == "Integer.parseInt(currentRows.getString(3))", "Read shape changed")
            parses.append(position(node))
        if node.type == "throw_statement" and "Readquestobjectives:" in source.compact(node):
            throws.append(position(node))
    require(len(parses) == len(throws) == 1, "Review changed parsing path")
    return {"parse": parses[0], "caller": throws[0]}


def snapshots(args, dao, libs):
    root = args.resource / "Common/Database"
    files = sorted((root / "Quest").glob("*.xml"))
    require(len(files) == 22, "Unexpected quest files")
    files.extend([root / "QuestList.xml", dao, args.jar, args.seed, *libs])
    require(all(path.is_file() and not path.is_symlink() for path in files), "Unverified input type")
    hashes = {path.name: verify.sha256(path) for path in files}
    require(len(hashes) == len(files), "Duplicate input names")
    return hashes


def compile_all(work, args, libs, dao, application):
    captured = {k: v for k, v in application.items() if k.split("$")[0] == source.DAO}
    build = source.compile_inputs(work, "recompiled", args.jar, libs, [dao])
    require(captured and build["classes"] == captured, "Frozen DAO or source drift")
    test = verify.TESTS / "QuestGoalReadRegression.java"
    helper = source.compile_inputs(work, "tests", args.jar, libs, [test])
    require(set(helper["classes"]) == {TEST}, "Unexpected test class")
    return {"dao": build, "test": helper}


def binding(work, jar, application):
    loaded = set()
    log = work / "goals-classes.log"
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
        if key == TEST:
            require(path == work / "tests", "Unexpected test source")
        else:
            require(key in application and path == jar, "Wrong service class origin: " + key)
        loaded.add(key)
    require((REQUIRED | {TEST}) <= loaded, "Goal reader not loaded")
    return {
        "business": {k: application[k] for k in sorted(loaded - {TEST})},
        "classesLogSha256": verify.sha256(log),
    }


def execute(args, work, libs):
    classpath = os.pathsep.join(map(str, (args.jar, work / "tests", *libs)))
    with tempfile.TemporaryDirectory(dir=work, prefix="only-goals-") as scratch:
        database = Path(scratch) / "goals.db"
        summary = cases.project(args.seed, database)
        before = verify.sha256(database)
        size = database.stat().st_size
        command = [
            verify.jdk("java"), "-Xmx192m", "-XX:ActiveProcessorCount=1", "-Dfile.encoding=UTF-8",
            f"-Djava.io.tmpdir={work}", f"-Djfzr.log.dir={work / 'logs'}",
            "-Xlog:class+load=info:file=goals-classes.log:level,tags", "-cp", classpath,
            "org.jfzr." + TEST.replace("/", "."), str(args.seed), str(database),
        ]
        result = verify.run(work, "goals", command)
        with cases.readonly(database) as static:
            require(summary == cases.check_projection(args.seed, static), "Projection changed")
        require(before == verify.sha256(database) and size == database.stat().st_size, "Database bytes changed")
        require(not Path(str(database) + "-wal").exists(), "Unexpected WAL after closing")
    require(not list(work.glob("only-goals-*")) and not list(work.rglob("*.db")), "Temporary file remained")
    return {"projection": summary, "projectionBytes": size, "projectionSha256": before, "execute": result}


def replay(lines, expected):
    observed = [parse_fields(line) for line in lines if line.startswith("goal")]
    identical(observed, expected, "DAO result differs from independent static record")
    messages = [line for line in lines if line.startswith("Original: ")]
    wanted = []
    for row in observed:
        if "goalFailure" in row:
            wanted.append("Original: Read quest objectives: " + row["goalFailure"] + " | Cannot parse null string")
    identical(messages, wanted, "Original failure changed or was suppressed")
    require(not any(" ERROR " in line for line in lines), "Unhandled runtime error")
    return observed


def controls(lines, expected):
    rows = [line for line in lines if line.startswith(("goal", "Original: "))]
    bad = [rows[:-1], [*rows, rows[-1]]]
    for key in ("goalDefinitions", "goals", "successful", "populated", "objectives", "failed"):
        trial = [row.replace(key + "=", key + "=1") for row in rows]
        require(rows != trial, "Missing control field")
        bad.append(trial)
    if any("goalFailure" in row for row in expected):
        bad.append([row for row in rows if not row.startswith("Original: ")])
        bad.append([row.replace("reproduced=true", "reproduced=false") for row in rows])
        bad.append([row.replace("NumberFormatException", "IllegalArgumentException") for row in rows])
    for trial in bad:
        try:
            replay(trial, expected)
        except ValueError:
            continue
        raise ValueError("Incorrect raw-query evidence accepted")
    return len(bad)


def main():
    args = frozen.options()
    work = Path(tempfile.mkdtemp(prefix="quest-goals-", dir=args.work))
    print("Evidence:", work, flush=True)
    dao = source.sources()[source.DAO]
    libs = sorted((verify.ROOT / "app/lib").glob("*.jar"))
    hashes = snapshots(args, dao, libs)
    require(hashes[args.jar.name] == args.jar_sha256, "JAR changed")
    with zipfile.ZipFile(args.jar) as archive:
        application = frozen.application_entries(archive)
    require(not any(key.split("$")[0] == TEST for key in application), "Unexpected test in service")
    owned = verify.owned_files()
    result = {
        "scope": "Exact static query projection. No role, kill, acceptance, state change, reward or live save.",
        "formalAcceptance": False, "auditFiles": verify.audit(work), "inputs": hashes,
    }
    reference = cases.oracle(args, locations(dao))
    result["compiled"] = compile_all(work, args, libs, dao, application)
    result.update(execute(args, work, libs))
    result["binding"] = binding(work, args.jar, application)
    lines = (work / "goals.log").read_text(encoding="utf-8").splitlines()
    result["observed"] = replay(lines, reference["expected"])
    result["negativeControls"] = controls(lines, reference["expected"])
    result["findings"] = reference["findings"]
    require(hashes == snapshots(args, dao, libs) and owned == verify.owned_files(), "Inputs changed")
    result["completeRead"] = result["observed"][-2]["failed"] == 0
    target = work / "quest-goal-read.json"
    verify.save(target, result)
    print("goalsSha256", verify.sha256(target), "controls", result["negativeControls"])
    print("observed", result["observed"][-2], "completeRead", result["completeRead"])
    return 0 if result["completeRead"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
