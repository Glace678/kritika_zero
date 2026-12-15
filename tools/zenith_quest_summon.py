# 【模块职责】同一小型隔离库双跑修前与修后服务，逐项核对启用任务、原接口、召唤条件、封包和未完成进度。
# 【上游入口与下游输出】命令行指定两份服务 JAR、原失败回执及其摘要、授权目录和静态空种子，产出本地测试证据。
# 【线程模型与不变量】进程串行、先校验摘要、原件只读；只建一份临时目标投影，不访问真实账号或实例。
# 【安全修改指南（供人类与轻量 AI 阅读）】用 --help 查看入口；保留原故障与对照，不把未支持的召唤计数标成通关。

from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import tempfile
import zipfile

import readability_lint
import zenith_source_audit
from zenith_quest_deltas import identical, require
from zenith_quest_pair import load_json
import zenith_quest_frozen as frozen
import zenith_quest_goal_cases as cases
import zenith_quest_predicate_source as source
import zenith_quest_summon_compare as compare
import zenith_quest_summon_fixture as fixture
import zenith_quest_verify as verify


PKG = "world/quest/"
READER = PKG + "QuestGoalReadRegression"
PARITY = PKG + "QuestSummonParity"
SERVICE = PKG + "QuestSummonRegression"
DOCTOR = PKG + "QuestDeadlockDoctor"
TYPED = PKG + "QuestSummonRequirement"
FAMILIES = {source.DAO, source.RUNTIME, TYPED, DOCTOR}


def options():
    parser = argparse.ArgumentParser(description="Verify a measured pre-fix failure against a new service.")
    for name in ("before", "jar", "receipt", "seed", "resource", "work"):
        parser.add_argument("--" + name, type=Path, required=True)
    for name in ("before", "jar", "receipt"):
        parser.add_argument("--" + name + "-sha256", required=True)
    parser.add_argument("--libraries", type=Path, default=verify.ROOT / "app/lib")
    args = parser.parse_args()
    for key, path in vars(args).items():
        if isinstance(path, Path):
            require(not path.is_symlink(), "Select verified paths directly")
            setattr(args, key, path.resolve(strict=key != "work"))
    require(args.before != args.jar and args.jar_sha256 != args.before_sha256, "Need distinct builds")
    require(args.seed.name == "static-only.db" and args.seed.is_file(), "Expected static-only.db")
    for name in ("before", "jar", "receipt"):
        path = getattr(args, name)
        require(verify.sha256(path) == getattr(args, name + "_sha256"), "Wrong " + name + " digest")
    for path in (args.resource, args.before.parent, args.jar.parent, verify.ROOT, args.libraries):
        require(not args.work.is_relative_to(path), "Use a separate scratch directory")
    args.work.mkdir(parents=True, exist_ok=True)
    return args


def snapshot(args, libs):
    root = args.resource / "Common/Database"
    originals = sorted((root / "Quest").glob("*.xml"))
    require(len(originals) == 22, "Missing quest table")
    originals.extend([root / "QuestList.xml", args.seed, *libs])
    require(all(p.is_file() and not p.is_symlink() for p in originals), "Unexpected input")
    files = {p.name: verify.sha256(p) for p in originals}
    require(len(files) == len(originals), "Input name collision")
    return files


def inspect(args, hashes):
    original = load_json(args.receipt)
    checks = original["inputs"]
    require(checks["server.jar"] == args.before_sha256 and not original["completeRead"], "Wrong failure data")
    require(original["observed"][-2]["failed"] > 0, "Missing original error")
    require(hashes.items() <= checks.items(), "Static inputs or libraries differ")
    builds = {}
    for key in ("before", "jar"):
        with zipfile.ZipFile(getattr(args, key)) as archive:
            app = frozen.application_entries(archive)
        require(not {READER, SERVICE, PARITY} & app.keys(), "Tests present in service")
        builds[key] = app
    require(TYPED not in builds["before"] and TYPED in builds["jar"], "Expected typed condition in candidate")
    return original, builds


def source_files():
    return {key: verify.PRODUCTION / ("org/jfzr/" + key + ".java") for key in sorted(FAMILIES)}


def audit(work):
    data = verify.owned_files()
    for path in source_files().values():
        data[path.relative_to(verify.ROOT).as_posix()] = path.read_bytes()
    review = readability_lint.scan(data)
    errors = []
    for name, content in data.items():
        if name.endswith(".java"):
            errors.extend(zenith_source_audit.scan_tree(content, "java", name))
        for number, line in enumerate(content.decode("utf-8").splitlines(), 1):
            if len(line) > 115:
                errors.append(["line-width", name, number])
    review["sourceAudit"] = errors
    review["sha256"] = {k: hashlib.sha256(v).hexdigest() for k, v in data.items()}
    verify.save(work / "quest-source.json", review)
    require(not errors and not any(review["total"].values()), "Quest source gate failed")
    return review["sha256"]


def compile_all(work, args, libs, builds):
    app = builds["jar"]
    expected = {name: v for name, v in app.items() if name.split("$")[0] in FAMILIES}
    core = source.compile_inputs(work, "core", args.jar, libs, source_files().values())
    require(core["classes"] == expected and {k.split("$")[0] for k in expected} == FAMILIES, "Source drift")
    common = [verify.TESTS / (name.split("/")[-1] + ".java") for name in (READER, PARITY)]
    base = source.compile_inputs(work, "shared", args.before, libs, common)
    require(set(base["classes"]) == {READER, PARITY}, "Unexpected shared classes")
    files = [*common, verify.TESTS / "QuestSummonRegression.java"]
    updated = source.compile_inputs(work, "helpers", args.jar, libs, files)
    require(set(updated["classes"]) == {READER, PARITY, SERVICE}, "Unexpected candidate classes")
    require(base["classes"].items() <= updated["classes"].items(), "Test bytecode changed")
    return {"candidate": core, "baselineTests": base, "candidateTests": updated}


def binding(log, classes, jar, entry, application):
    loaded = set()
    tests = {entry}
    if entry == SERVICE:
        tests.add(PARITY)
    for line in log.read_text(encoding="utf-8").splitlines():
        part, delim, origin = line.partition(" source: ")
        name = part.rsplit(" ", 1)[-1]
        if not delim or not name.startswith("org.jfzr."):
            continue
        key = name[len("org.jfzr."):].replace(".", "/")
        if "$$Lambda/" in key:
            host = key.split("$$Lambda/", 1)[0]
            owner = host.split("$", 1)[0]
            require({host, owner} <= loaded and origin == "org.jfzr." + owner.replace("/", "."), "Bad lambda")
            continue
        path = frozen.origin(origin)
        if key in tests:
            require(path == classes, "Unexpected helper origin")
        else:
            require(path == jar and key in application, "Wrong application origin: " + key)
        loaded.add(key)
    required = {"data/Database", source.DAO, source.DAO + "$Objective", *tests}
    if entry == SERVICE:
        required.update((source.RUNTIME, TYPED, source.RULES))
    if entry == PARITY:
        required.add("protocol/QuestCodec")
    require(required <= loaded, "Missing business dependencies")
    return {"classesSha256": verify.sha256(log), "loaded": {k: application[k] for k in sorted(loaded - tests)}}


def execute(ctx, label, entry, params):
    work, args, libs, builds, results, logs = ctx
    baseline = label.startswith("before-")
    jar = args.before if baseline else args.jar
    tests = work / ("shared" if baseline else "helpers")
    # The original JAR can supply resources in an isolated class-only candidate. No class may fall back to it.
    classpath = [jar, tests, *libs]
    if not baseline:
        classpath.append(args.before)
    log = work / (label + "-classes.log")
    command = [
        verify.jdk("java"), "-Xmx224m", "-XX:ActiveProcessorCount=1", "-Dfile.encoding=UTF-8",
        f"-Djava.io.tmpdir={work}", f"-Djfzr.log.dir={work / 'logs'}",
        f"-Xlog:class+load=info:file={log.name}:level,tags", "-cp", os.pathsep.join(map(str, classpath)),
        "org.jfzr." + entry.replace("/", "."), *map(str, params),
    ]
    result = verify.run(work, label, command)
    log_data = (work / (label + ".log")).read_text(encoding="utf-8").splitlines()
    require(not any(" ERROR " in line for line in log_data), "Unexpected runtime error")
    result.update(binding(log, tests, jar, entry, builds["before" if baseline else "jar"]))
    result["warnings"] = sum(" WARN " in line for line in log_data)
    if label == "legacy":
        require(DOCTOR in result["loaded"], "Missing diagnosis")
    results[label] = result
    logs[label] = log_data


def measure(ctx, plan, original):
    work, args, _, _, _, logs = ctx
    with tempfile.TemporaryDirectory(prefix="only-goals-", dir=work) as directory:
        file = Path(directory) / "goals.db"
        projection = cases.project(args.seed, file)
        identical(projection, original["projection"], "Different source columns")
        before = verify.sha256(file)
        execute(ctx, "before-read", READER, (args.seed, file))
        execute(ctx, "after-read", READER, (args.seed, file))
        require(before == verify.sha256(file), "Goal queries changed the database")
        config = fixture.install(args.seed, file, plan)
        execute(ctx, "fresh", SERVICE, (file, "fresh"))
        new = fixture.state(file, plan, False)
        fixture.install_pending(file, plan)
        pending = fixture.state(file, plan, True)
        for phase in ("before-parity", "after-parity"):
            execute(ctx, phase, PARITY, (args.seed, file))
            identical(fixture.state(file, plan, True), pending, "Read-only parity changed the role")
        execute(ctx, "legacy", SERVICE, (file, "legacy"))
        final = fixture.state(file, plan, True)
        identical(pending, final, "Legacy state modified")
        require(not Path(str(file) + "-wal").exists(), "Uncheckpointed writes")
        summary = {"projection": projection, "config": config, "bytes": file.stat().st_size,
                   "fresh": new, "beforeLegacy": pending, "afterLegacy": final}
    require(not list(work.rglob("*.db")) and not list(work.glob("only-goals-*")), "Projection remained")
    return summary


def main():
    args = options()
    work = Path(tempfile.mkdtemp(prefix="quest-summon-", dir=args.work))
    print("Evidence:", work, flush=True)
    libs = sorted(args.libraries.glob("*.jar"))
    hashes = snapshot(args, libs)
    original, builds = inspect(args, hashes)
    sources = audit(work)
    compiled = compile_all(work, args, libs, builds)
    definitions, _ = cases.read_active(args.resource / "Common/Database")
    plan = fixture.choose(definitions)
    expected = compare.expected(args.seed, definitions, plan)
    results = {}
    logs = {}
    fixture_data = measure((work, args, libs, builds, results, logs), plan, original)
    readback = compare.verify(logs, plan, original, expected)
    controls = compare.controls(logs, plan, original, expected)
    require(hashes == snapshot(args, libs), "Static data changed")
    require(verify.sha256(args.before) == args.before_sha256 and verify.sha256(args.jar) == args.jar_sha256,
            "Artifact changed")
    require(verify.sha256(args.receipt) == args.receipt_sha256, "Receipt changed")
    for key, digest in sources.items():
        require(verify.sha256(verify.ROOT / key) == digest, "Source changed")
    report = {
        "scope": "Partial static projection and one synthetic level-1 role. No authenticated summon events.",
        "formalAcceptance": False, "summonCompletionSupported": False,
        "before": args.before_sha256, "candidate": args.jar_sha256, "oldReport": args.receipt_sha256,
        "sourceAudit": verify.sha256(work / "quest-source.json"), "inputs": hashes, "compiled": compiled,
        "runs": results, "checks": readback, "fixture": fixture_data, "negativeControls": controls,
    }
    target = work / "quest-summon.json"
    verify.save(target, report)
    print("summonEvidence", verify.sha256(target), "controls", controls)
    print("counts", readback["current"][-2], "unchanged", readback["comparison"]["unchanged"])


if __name__ == "__main__":
    main()
