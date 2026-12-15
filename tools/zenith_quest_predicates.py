# 【模块职责】交叉回放嵌套任务条件、正式难度守卫和分层可达性，并核实测试 JVM 类来源。
# 【上游入口与下游输出】读取确认过的服务包、原始 XML、NpcList 和空种子，在新目录输出脱敏摘要。
# 【线程模型与不变量】串行低负载、单 JVM 512 MiB、静态库只读不复制；不创建角色或调用接取、交付、发奖。
# 【安全修改指南（供人类与轻量 AI 阅读）】先用 --help。上界、差异和实际行为分开报告，不用静态证据替代实玩验收。

from __future__ import annotations

import argparse
import os
from pathlib import Path
import tempfile
import zipfile

import zenith_quest_frozen as frozen
import zenith_quest_predicate_source as source
import zenith_quest_predicate_truth as truth
import zenith_quest_verify as verify
from zenith_quest_deltas import identical, require
from zenith_quest_receipt import parse_fields


TEST = "world/quest/QuestPredicateRegression"
REQUIRED = {
    "world/quest/QuestXmlCorpus", "world/quest/UniversalQuestUniverse",
    "data/dao/QuestRuntimeDao", "data/dao/QuestRulesDao", "data/dao/QuestRulesDao$Value",
}


def options():
    parser = argparse.ArgumentParser(description="Verify read-only quest predicate sources and guards.")
    for flag in ("jar", "seed", "resource", "sdb", "work"):
        parser.add_argument("--" + flag, required=True, type=Path)
    parser.add_argument("--jar-sha256", required=True)
    args = parser.parse_args()
    for key in ("jar", "seed", "resource", "sdb"):
        value = getattr(args, key)
        if value.is_symlink():
            parser.error("Choose original inputs, not links")
        setattr(args, key, value.resolve(strict=True))
    if args.seed.name != "static-only.db" or args.jar.suffix != ".jar":
        parser.error("Expected the static-only.db seed and a frozen JAR")
    if verify.sha256(args.jar) != args.jar_sha256:
        parser.error("Unverified service JAR")
    args.work = args.work.resolve()
    for directory in (verify.ROOT, args.resource, args.sdb, args.jar.parent):
        if args.work.is_relative_to(directory):
            parser.error("Choose a scratch directory outside the source and resource trees")
    args.work.mkdir(parents=True, exist_ok=True)
    return args


def snapshots(args, libs):
    root = args.resource / "Common/Database"
    xml = sorted((root / "Quest").glob("*.xml"))
    require(len(xml) == 22, "Unexpected source count")
    files = xml + [root / "QuestList.xml", args.sdb / "NpcList.db", args.jar, args.seed, *libs]
    require(all(p.is_file() and not p.is_symlink() for p in files), "Review unexpected input type")
    result = {p.name: verify.sha256(p) for p in files}
    require(len(result) == len(files), "Ambiguous input names")
    return result


def binding(work, jar, application, tests):
    classes = work / "tests"
    loaded = set()
    require(set(tests) == {TEST}, "Unexpected loose class")
    log = work / "predicates-classes.log"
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
    require((REQUIRED | {TEST}) <= loaded, "Missing classes: " + str(sorted(REQUIRED - loaded)))
    return {"business": {k: application[k] for k in sorted(loaded - {TEST})},
            "classesLogSha256": verify.sha256(log)}


def execute(args, work, libs, exclusions):
    test = verify.TESTS / "QuestPredicateRegression.java"
    compilation = source.compile_inputs(work, "tests", args.jar, libs, [test])
    require(len(exclusions.encode("utf-8")) < 24000, "Review argument size for Windows")
    classpath = os.pathsep.join(map(str, (args.jar, work / "tests", *libs)))
    command = [
        verify.jdk("java"), "-Xmx512m", "-XX:ActiveProcessorCount=1", "-Dfile.encoding=UTF-8",
        f"-Djava.io.tmpdir={work}", f"-Djfzr.log.dir={work / 'logs'}",
        "-Xlog:class+load=info:file=predicates-classes.log:level,tags", "-cp", classpath,
        "org.jfzr." + TEST.replace("/", "."), str(args.resource), str(args.seed), exclusions,
    ]
    trial = verify.run(work, "predicates", command)
    require(not list(work.rglob("*.db")), "Unexpected database in test output")
    return {"test": compilation, "execute": trial}


def verify_rows(lines, expected):
    actual = [parse_fields(line) for line in lines if line.startswith("condition")]
    identical(actual, expected, "Predicate summary differs from raw XML")
    require(not any(" ERROR " in line or "Exception" in line for line in lines), "Unexpected JVM error")
    return actual


def controls(lines, expected):
    rows = [line for line in lines if line.startswith("condition")]
    modified = [rows[:-1], [*rows, rows[0]], [rows[1], rows[0], *rows[2:]]]
    for label in ("nodes", "count", "matrix", "digest", "denies", "reached", "blocked"):
        changed = [row.replace(label + "=", label + "=9") for row in rows]
        require(changed != rows, "Missing control field")
        modified.append(changed)
    for altered in modified:
        try:
            verify_rows(altered, expected)
        except ValueError:
            continue
        raise ValueError("Altered condition receipt accepted")
    return len(modified)


def main():
    args = options()
    work = Path(tempfile.mkdtemp(prefix="quest-predicates-", dir=args.work))
    print("Evidence:", work, flush=True)
    libs = sorted((verify.ROOT / "app/lib").glob("*.jar"))
    files = snapshots(args, libs)
    require(files[args.jar.name] == args.jar_sha256, "Frozen JAR changed")
    with zipfile.ZipFile(args.jar) as archive:
        application = frozen.application_entries(archive)
    require(not any(key.split("$")[0] == TEST for key in application), "Test present in service JAR")
    source_files = verify.owned_files()
    result = {
        "scope": "Read-only XML and seed. Direct DAO difficulty calls; AST and graph checks are not playthrough.",
        "formalAcceptance": False, "topologyFilterIsGameplay": False,
        "auditFiles": verify.audit(work), "inputs": files,
    }
    result["rebuild"] = source.rebuild(work, args.jar, libs, application)
    reference, excluded = truth.oracle(args)
    result.update(execute(args, work, libs, excluded))
    result["binding"] = binding(work, args.jar, application, result["test"]["classes"])
    result["oracle"] = reference
    lines = (work / "predicates.log").read_text(encoding="utf-8").splitlines()
    result["verified"] = verify_rows(lines, reference["rows"])
    result["negativeControls"] = controls(lines, reference["rows"])
    require(files == snapshots(args, libs), "Input changed")
    require(source_files == verify.owned_files(), "Tool or test source changed")
    hashes = {name: verify.sha256(path) for name, path in source.sources().items()}
    require(result["rebuild"]["sourceSha256"] == hashes, "Production source changed")
    target = work / "quest-predicates.json"
    verify.save(target, result)
    print("predicatesSha256", verify.sha256(target), "controls", result["negativeControls"])
    print("observed", reference["filter"]["literalCandidates"], len(result["binding"]["business"]))


if __name__ == "__main__":
    main()
