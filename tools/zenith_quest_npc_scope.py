# 【模块职责】用前后两份服务 JAR 组合两种新建顺序、三种旧档来源，复核任务范围、类型、拒绝与重开。
# 【上游入口与下游输出】命令行指定静态空种子、原 XML、只读 Sdb 与新输出目录；输出脱敏的本地回归凭据。
# 【线程模型与不变量】任一时刻仅一份新投影、一个 JVM。旧错行由旧版 DAO 本身产生，不使用玩家数据库。
# 【安全修改指南（供人类与轻量 AI 阅读）】先查看 --help。保留修前失败与候选证据，不得把事务前见证当成实战击杀。

import argparse
import os
from pathlib import Path
import tempfile
import zipfile

import zenith_quest_npc_cases as samples
import zenith_quest_npc_oracle as oracle
from zenith_quest_summon import FAMILIES, audit, fixture, frozen, source, verify
from zenith_quest_deltas import identical, require


TOP = "world/quest/QuestNpcScopeRegression"
SCOPE = "world/quest/QuestNpcScope"
QA_FILES = {TOP, "world/quest/QuestSummonParity"}
TESTS = {
    "freshLegacy": ("available", "legacy", "probe", "runtime", "probe", "inspect", "reopen"),
    "freshRuntime": ("available", "runtime", "probe", "legacy", "probe", "inspect", "reopen"),
    "oldAlias": ("old-legacy", "old-probe", "runtime", "legacy", "probe", "inspect", "reopen"),
    "oldBlank": ("old-runtime", "old-probe", "legacy", "runtime", "probe", "inspect", "reopen"),
    "oldCollision": ("old-runtime", "old-legacy", "old-probe", "runtime", "legacy", "probe", "inspect", "reopen"),
}


def options():
    parser = argparse.ArgumentParser(description="Compare Quest NPC goals on a static-only seed.")
    for name in ("before", "jar", "seed", "resource", "sdb", "work"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--libraries", default=verify.ROOT / "app/lib", type=Path)
    for name in ("before", "jar", "seed", "quest-list"):
        parser.add_argument("--" + name + "-sha256", required=True)
    result = parser.parse_args()
    require(__debug__, "Python optimization is not supported for QA")
    for key, value in vars(result).items():
        if isinstance(value, Path):
            require(not value.is_symlink(), "No indirect paths")
            setattr(result, key, value.resolve(strict=key != "work"))
    require(result.seed.name == "static-only.db" and result.seed.is_file(), "Not a static-only seed")
    for path in (result.resource, result.sdb, result.jar.parent, result.before.parent, verify.ROOT):
        require(not result.work.is_relative_to(path), "Use a separate work area")
    require(result.before != result.jar and result.before_sha256 != result.jar_sha256, "Need separate versions")
    result.work.mkdir(mode=0o700, parents=True, exist_ok=True)
    return result


def pins(args, libs):
    root = args.resource / "Common/Database"
    original = sorted((root / "Quest").glob("*.xml"))
    require(len(original) == 22, "Missing XML inputs")
    files = [*original, root / "QuestList.xml", args.sdb / "NpcList.db", args.sdb / "QuestList.db",
             args.seed, *libs, args.jar, args.before]
    require(all(f.is_file() and not f.is_symlink() for f in files), "Invalid input")
    hashes = {file: verify.sha256(file) for file in files}
    identical(hashes[args.seed], args.seed_sha256, "Incorrect static seed")
    identical(hashes[args.jar], args.jar_sha256, "Wrong candidate")
    identical(hashes[args.before], args.before_sha256, "Wrong baseline")
    identical(hashes[args.sdb / "QuestList.db"], args.quest_list_sha256, "Wrong static QuestList")
    result = {"before": hashes.pop(args.before), "candidate": hashes.pop(args.jar)}
    require(len(hashes) == len(files) - 2, "Overlapping references")
    result.update({file.name: digest for file, digest in hashes.items()})
    require(len(result) == len(files), "Ambiguous file names")
    return result


def compile_inputs(work, args, libs):
    releases = {}
    for path in (args.before, args.jar):
        with zipfile.ZipFile(path) as archive:
            data = frozen.application_entries(archive)
        require(not QA_FILES & data.keys(), "Tests in production")
        releases[path] = data
    require(SCOPE not in releases[args.before], "Expected pre-fix JAR")
    families = FAMILIES | {SCOPE}
    relevant = {k: v for k, v in releases[args.jar].items() if k.split("$")[0] in families}
    root = verify.PRODUCTION / "org/jfzr"
    production = [root / (name + ".java") for name in sorted(families)]
    core = source.compile_inputs(work, "core", args.jar, libs, production)
    identical(core["classes"], relevant, "Candidate bytecode differs from the source")
    require({key.split("$")[0] for key in relevant} == families, "Missing production classes")
    files = [verify.TESTS / (name.split("/")[-1] + ".java") for name in sorted(QA_FILES)]
    runner = source.compile_inputs(work, "tests", args.before, libs, files)
    require(set(runner["classes"]) == QA_FILES, "Unexpected QA class")
    return dict(candidate=core, tests=runner), releases


def loaded(file, directory, application, jar, step, corrected):
    seen = set()
    for line in file.read_text(encoding="utf-8").splitlines():
        label, delim, origin = line.partition(" source: ")
        name = label.rsplit(" ", 1)[-1]
        if not delim or not name.startswith("org.jfzr."):
            continue
        key = name[len("org.jfzr."):].replace(".", "/")
        if "$$Lambda/" in key:
            host = key.split("$$Lambda/", 1)[0]
            owner = host.split("$", 1)[0]
            assert {host, owner} <= seen and origin == "org.jfzr." + owner.replace("/", ".")
            continue
        if key in QA_FILES:
            assert frozen.origin(origin) == directory
        else:
            assert frozen.origin(origin) == jar and key in application, key
        seen.add(key)
    required = {TOP, source.DAO, source.RUNTIME, source.RULES, "data/Database", source.DAO + "$Objective"}
    if step not in ("available", "conflict"):
        required.update(QA_FILES | {"protocol/QuestCodec"})
    if step == "inspect":
        required.add("world/quest/QuestDeadlockDoctor")
    if corrected and step != "reopen":
        required.add(SCOPE)
    assert required <= seen, required - seen
    return {key: application[key] for key in sorted(seen - QA_FILES)}


def run_java(context, file, step, label, corrected):
    work, args, libs, releases = context
    jar = args.jar if corrected else args.before
    log = work / (label + "-classes.log")
    classpath = [jar, work / "tests", *libs]
    if corrected:
        # The reference JAR may provide resources, never application classes (checked above).
        classpath.append(args.before)
    command = [
        verify.jdk("java"), "-Xmx192m", "-XX:ActiveProcessorCount=1", "-Dfile.encoding=UTF-8",
        f"-Djava.io.tmpdir={work}", f"-Djfzr.log.dir={work / 'logs'}",
        f"-Xlog:class+load=info:file={log.name}:level,tags",
        "-cp", os.pathsep.join(map(str, classpath)),
        "org.jfzr." + TOP.replace("/", "."), str(file), step,
    ]
    result = verify.run(work, label, command)
    lines = (work / (label + ".log")).read_text(encoding="utf-8").splitlines()
    assert not any(" ERROR " in line or " WARN " in line for line in lines)
    result["classLog"] = verify.sha256(log)
    result["loaded"] = loaded(log, work / "tests", releases[jar], jar, step, corrected)
    if step != "legacy":
        assert not any("Exception" in line for line in lines)
    return result, lines



def exercise(context, name, plan, chosen, control):
    work, args, _, _ = context
    trial = []
    with tempfile.TemporaryDirectory(prefix="only-goals-", dir=work) as folder:
        file = Path(folder) / "goals.db"
        projection, wires = samples.schema(args.seed, file, chosen, control)
        initial, rows = samples.state(file, chosen, "AVAILABLE")
        assert not rows
        if plan[0] == "available":
            label = name + "-available"
            result, lines = run_java(context, file, "available", label, True)
            result.update(oracle.details(lines, chosen, "available", rows, [], []))
            result.update(label=label, step="available", rows=[], corrected=True, fileBytes=file.stat().st_size)
            assert samples.state(file, chosen, "AVAILABLE") == (initial, rows)
            trial.append(result)
        fixture.install_pending(file, {"pending": chosen})
        baseline, rows = samples.state(file, chosen, "ACCEPTED")
        assert not rows
        for idx, stage in enumerate(plan):
            if stage == "available":
                continue
            step = stage.removeprefix("old-")
            corrected = step == stage
            label = f"{name}-{idx}-{stage}"
            errors = []
            trials = []
            if step in ("legacy", "runtime"):
                rows, errors = oracle.predictions(chosen, rows, step, corrected)
            if step == "probe":
                samples.trigger(file, True)
                trials = oracle.probes(chosen, rows, wires, corrected)
            result, lines = run_java(context, file, step, label, corrected)
            assert samples.state(file, chosen, "ACCEPTED") == (baseline, rows)
            if step == "probe":
                samples.trigger(file, False)
                assert samples.state(file, chosen, "ACCEPTED") == (baseline, rows)
            result.update(oracle.details(lines, chosen, step, rows, errors, trials))
            result.update(label=label, step=step, corrected=corrected, rows=[list(row) for row in rows],
                          fileBytes=file.stat().st_size)
            assert not any(file.parent.glob("goals.db-*")) and file.stat().st_size < 3 * 1024 * 1024
            trial.append(result)
            print(label, len(rows), len(errors), len(trials), flush=True)
    assert not file.parent.exists()
    return dict(projection=projection, available=initial, pending=baseline, stages=trial)


def conflict(context, chosen, mode):
    work, args, _, _ = context
    key, = [key for key, row in chosen.items() if any(goal["kind"] == "Id" for goal in row["goals"])]
    only = {key: chosen[key]}
    trial = []
    with tempfile.TemporaryDirectory(prefix="only-goals-", dir=work) as folder:
        file = Path(folder) / "goals.db"
        projection, _ = samples.schema(args.seed, file, only, key)
        before = samples.static_snapshot(file)
        mismatch = samples.prepare_conflict(file, key, chosen[key], mode)
        assert sum(value != before[table] for table, value in mismatch.items()) == 1
        for state in ("AVAILABLE", "ACCEPTED"):
            if state == "ACCEPTED":
                fixture.install_pending(file, {"pending": only})
            baseline, rows = samples.state(file, only, state)
            assert not rows
            label = f"conflict-{mode}-{state}"
            result, lines = run_java(context, file, "conflict", label, True)
            result["refusal"] = oracle.conflict(lines, key, state)
            if state == "ACCEPTED":
                assert "world/quest/QuestDeadlockDoctor" in result["loaded"]
            assert samples.state(file, only, state) == (baseline, [])
            assert samples.static_snapshot(file) == mismatch
            assert not any(file.parent.glob("goals.db-*")) and file.stat().st_size < 3 * 1024 * 1024
            result.update(label=label, state=state, snapshot=baseline, fileBytes=file.stat().st_size)
            trial.append(result)
            print(label, "no grants or new objectives", flush=True)
    assert not file.parent.exists()
    return dict(projection=projection, before=before, mismatch=mismatch, steps=trial)


def main():
    args = options()
    work = Path(tempfile.mkdtemp(prefix="quest-npc-", dir=args.work))
    print("Evidence:", work, flush=True)
    libs = sorted(args.libraries.glob("*.jar"))
    initial = pins(args, libs)
    hashes = audit(work)
    chosen, control, stats = samples.select_inputs(args.seed, args.resource / "Common/Database")
    background = samples.background(args.seed, args.sdb, chosen)
    assert not background["questListOverlap"] and background["sourceNpc"] == background["binaryNpc"]
    assert set(background["sourceNpc"]) == {goal["target"] for row in chosen.values() for goal in row["goals"]}
    compiled, releases = compile_inputs(work, args, libs)
    results = {}
    for name, plan in TESTS.items():
        results[name] = exercise((work, args, libs, releases), name, plan, chosen, control)
    conflicts = {}
    for mode in samples.CONFLICTS:
        conflicts[mode] = conflict((work, args, libs, releases), chosen, mode)
    assert len({fixture.digest(row["mismatch"]) for row in conflicts.values()}) == len(samples.CONFLICTS)
    oracle.validate(results)
    controls = oracle.controls(results)
    assert not list(work.rglob("*.db*")) and not list(work.glob("only-goals-*"))
    identical(initial, pins(args, libs), "Static inputs changed")
    assert all(verify.sha256(verify.ROOT / key) == value for key, value in hashes.items())
    report = {
        "scope": "One synthetic lvl1 role per projection. BEFORE UPDATE probes abort; no gameplay claim.",
        "formalAcceptance": False, "issuedRewards": False, "repairedSaves": False,
        "inputs": initial, "sourceAudit": verify.sha256(work / "quest-source.json"), "compiled": compiled,
        "negativeControls": controls, "stats": stats, "background": background,
        "chosen": chosen, "control": control, "trials": results, "isolatedConflicts": conflicts,
    }
    target = work / "quest-npc.json"
    verify.save(target, report)
    print("npcEvidence", verify.sha256(target), "controls", controls)


if __name__ == "__main__":
    main()
