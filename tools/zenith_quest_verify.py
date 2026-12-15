# 【模块职责】从当前服务源码冷编译并复验任务规则、只读诊断、支线和演出数据。
# 【上游入口与下游输出】参数为 Resource、Sdb、static-only.db、工作目录；对新建临时副本做 0x0138 业务测试。
# 【线程模型与不变量】串行运行 JDK 21，单 JVM 内存上限 512 MiB；不启动服务、不读取玩家库、不打包资源。
# 【安全修改指南（供人类与轻量 AI 阅读）】先运行 python tools/zenith_quest_verify.py --help，新增案例需保留证据摘要。

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time

import readability_lint
import zenith_source_audit
import zenith_quest_guards
import zenith_quest_locale
import zenith_quest_provenance
import zenith_quest_receipt


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "server-source" / "src"
PRODUCTION = SOURCE / "main" / "java"
PACKAGE = Path("org/jfzr/world/quest")
TESTS = SOURCE / "test" / "java" / PACKAGE


def options():
    parser = argparse.ArgumentParser(description="Compile isolated quest checks; never supply a live database.")
    parser.add_argument("--resource", type=Path, required=True, help="Resource root containing Common/Database")
    parser.add_argument("--sdb", type=Path, required=True, help="Static Sdb directory including NpcList.db")
    parser.add_argument("--seed", type=Path, required=True, help="Read-only static-only.db with no player rows")
    parser.add_argument("--work", type=Path, required=True, help="Parent for a fresh private run directory")
    parser.add_argument("--doctor-runs", type=int, choices=(1, 3), default=1,
                        help="Repeat corpus/diagnosis in one or three independent JVMs")
    args = parser.parse_args()
    for name in ("resource", "sdb", "seed"):
        setattr(args, name, getattr(args, name).resolve(strict=True))
    if args.seed.name != "static-only.db" or not args.seed.is_file():
        parser.error("An explicitly prepared static-only.db is required")
    if not (args.resource / "Common/Database/QuestList.xml").is_file():
        parser.error("Missing QuestList.xml")
    args.work = args.work.resolve()
    for directory in (args.resource, args.sdb, ROOT):
        if args.work.is_relative_to(directory):
            parser.error("Choose a scratch directory outside the inputs and server repository")
    args.work.mkdir(parents=True, exist_ok=True)
    return args


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def owned_files():
    files = sorted(Path(__file__).resolve().parent.glob("zenith_quest*.py"))
    for base in (PRODUCTION / PACKAGE, TESTS):
        files.extend(sorted(base.glob("*.java")))
    for name in ("QuestCatalogMigration", "QuestRulesMigration"):
        files.append(PRODUCTION / "org/jfzr/data" / (name + ".java"))
    return {path.relative_to(ROOT).as_posix(): path.read_bytes() for path in files}


def audit(work):
    files = owned_files()
    report = readability_lint.scan(files)
    findings = []
    for path, data in files.items():
        if path.endswith(".java"):
            findings.extend(zenith_source_audit.scan_tree(data, "java", path))
        for line in data.decode("utf-8").splitlines():
            if len(line) > 115:
                findings.append(["line-width", path, len(line)])
    report["sourceAudit"] = findings
    report["sha256"] = {path: hashlib.sha256(data).hexdigest() for path, data in files.items()}
    save(work / "quest-source.json", report)
    if any(report["total"].values()) or findings:
        raise RuntimeError("Source gate failed, see quest-source.json")
    return report["files"]


def save(path, value):
    content = json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2)
    path.write_text(content + "\n", encoding="utf-8")


def jdk(tool):
    executable = tool + (".exe" if os.name == "nt" else "")
    if os.environ.get("JAVA_HOME"):
        return str(Path(os.environ["JAVA_HOME"]) / "bin" / executable)
    return shutil.which(executable) or executable


def run(work, name, command):
    env = dict(os.environ)
    env["JAVA_TOOL_OPTIONS"] = "-Xms64m -Xmx512m -XX:ActiveProcessorCount=2"
    env["TMPDIR"] = str(work)
    start = time.monotonic_ns()
    log = work / (name + ".log")
    with log.open("w", encoding="utf-8") as stream:
        result = subprocess.run(command, cwd=work, env=env, stdout=stream, stderr=subprocess.STDOUT, check=False)
    elapsed = time.monotonic_ns() - start
    if result.returncode:
        print(log.read_text(encoding="utf-8", errors="replace")[-2500:])
        raise RuntimeError(f"{name} failed with exit {result.returncode}; see {log}")
    return {"sha256": sha256(log), "exit": result.returncode, "elapsedNs": elapsed}


def compile_server(work, classes, dependencies):
    files = sorted(PRODUCTION.rglob("*.java")) + sorted(TESTS.rglob("*.java"))
    sources = work / "sources.args"
    sources.write_text("\n".join(f'"{path.as_posix()}"' for path in files), encoding="utf-8")
    command = [
        jdk("javac"), "-J-Xmx512m", "-J-Dfile.encoding=UTF-8", "--release", "21", "-encoding", "UTF-8",
        "-d", str(classes), "-cp", dependencies, "@" + str(sources),
    ]
    result = run(work, "compile", command)
    result["sources"] = len(files)
    return result


def memory_receipt(work):
    rows = (work / "sdb.log").read_text(encoding="utf-8").splitlines()
    sections = [row for row in rows if row.startswith("questRoundTrip=")]
    if len(sections) != 1:
        raise RuntimeError("Missing or ambiguous binary verification")
    counts = dict(field.split("=", 1) for field in sections[0].split())
    return {name: int(value) for name, value in counts.items()}


def auxiliary_receipt(work):
    tables = {}
    for row in (work / "sdb.log").read_text(encoding="utf-8").splitlines():
        if not row.startswith("auxiliaryTable="):
            continue
        fields = dict(part.split("=", 1) for part in row.split())
        key = fields.pop("auxiliaryTable")
        counts = {name: int(count) for name, count in fields.items()}
        if key in tables or counts["fields"] + counts["padding"] != counts["bytes"]:
            raise ValueError("Inconsistent auxiliary table evidence")
        tables[key] = counts
    if set(tables) != {"CinematicDialogInfo", "SubMissionInfo"}:
        raise ValueError("Missing dialog or mission round trip")
    return tables


def promotions_receipt(rows):
    header, = [row for row in rows if row.startswith("promotionClasses=")]
    fields = dict(part.split("=", 1) for part in header.split())
    counts = {name: int(fields[name]) for name in ("promotionClasses", "templates", "promotionEdges")}
    for key in ("missingExplicitTarget", "templateTargetSpellingMismatch", "missingLocalNpc"):
        counts[key] = fields[key].split(",")
    if fields["sourceOnly"] != "true":
        raise ValueError("Expected static promotion cross-check without runtime claims")
    counts["scope"] = "Static exact keys only; other routes not excluded. Not a successful promotion."
    return counts


def component_receipt(args, work):
    expected = sorted("Quest/" + path.name for path in (args.resource / "Common/Database/Quest").glob("*.xml"))
    rows = (work / "corpus.log").read_text(encoding="utf-8").splitlines()
    evidence = [row.split() for row in rows if row.startswith("source=")]
    metadata = [dict(pair.split("=", 1) for pair in fields) for fields in evidence]
    parsed = sorted(item["source"] for item in metadata)
    failures = []
    for item in metadata:
        source = args.resource / "Common/Database" / item["source"]
        if item["sha256"] != sha256(source):
            failures.append(item["source"])
    if expected != parsed or failures:
        raise RuntimeError("XML source list or content changed during verification")
    return {
        "quests": {"expected": expected, "parsed": parsed, "failures": failures, "skipped": []},
        "sources": metadata,
        "quest_list_imported": False,
        "quest_list_memory": memory_receipt(work),
        "auxiliary_roundtrip": auxiliary_receipt(work),
        "promotion_structure": promotions_receipt(rows),
        "scope": "XML rules in SQLite; QuestList.db in read-only memory only; no authority over rewards",
    }


def doctor_profile(path):
    lines = path.read_text(encoding="utf-8").splitlines()
    raw, = [row.partition("=")[2] for row in lines if row.startswith("doctorWarmSamplesNs=")]
    samples = json.loads(raw)
    summary, = [row for row in lines if row.startswith("doctorWarmPid=")]
    full, = [row for row in lines if row.startswith("doctorFullInspectNs=")]
    fields = {}
    for entry in (summary + " " + full).split():
        key, raw = entry.split("=", 1)
        fields[key] = json.loads(raw)
    ordered = sorted(samples)
    expected = {"parentCases": 50, "itemCases": 50, "foreignRejected": 100, "syntheticRoles": 100,
                "extraWrites": 0, "login": False, "repairs": 0, "observations": 1000}
    if any(fields[key] != value for key, value in expected.items()):
        raise RuntimeError("Read-only doctor controls changed")
    if len(samples) != fields["observations"] or any(type(value) is not int or value <= 0 for value in samples):
        raise RuntimeError("Invalid diagnosis samples")
    for name, percentile in (("p50ns", 50), ("p95ns", 95), ("p99ns", 99), ("maxns", 100)):
        if ordered[(len(samples) * percentile - 1) // 100] != fields[name]:
            raise RuntimeError("Inconsistent doctor percentile")
    return {
        "summary": fields, "samplesNs": samples, "atLeast2ms": sum(ns >= 2_000_000 for ns in samples),
        "logSha256": sha256(path),
    }


def doctor_series(work, count, command, evidence):
    series = []
    for run_index in range(count):
        name = "corpus" if run_index == 0 else f"corpus-{run_index + 1}"
        evidence[name] = run(work, name, command)
        series.append(doctor_profile(work / (name + ".log")))
    if len({row["summary"]["doctorWarmPid"] for row in series}) != count:
        raise RuntimeError("Reused doctor PID")
    save(work / "quest-doctor.json", {
        "scope": "One synthetic SQLite schema per process; no login, no repair, no game client.",
        "fullInspect": "Open read-only connection and rebuild all rules with JVM/XML caches already warm.",
        "warm": "One open read transaction and preloaded graph; timings include owner, SQL and diagnosis.",
        "runs": series,
    })
    evidence["doctorSha256"] = sha256(work / "quest-doctor.json")


def main():
    args = options()
    work = Path(tempfile.mkdtemp(prefix="quest-verify-", dir=args.work))
    classes = work / "classes"
    classes.mkdir()
    print(f"Evidence: {work}", flush=True)
    report = {"gateScope": "static-source-and-isolated-quest-business", "formalAcceptance": False}
    report["ownedFiles"] = audit(work)
    guard_source = PRODUCTION / "org/jfzr/data/dao/QuestRuntimeDao.java"
    save(work / "quest-guards.json", zenith_quest_guards.report(args.seed, guard_source))
    report["guardSha256"] = sha256(work / "quest-guards.json")
    provenance = zenith_quest_provenance.report(args.resource, args.sdb, args.seed)
    save(work / "quest-provenance.json", provenance)
    report["provenanceSha256"] = sha256(work / "quest-provenance.json")
    report["staticOnlySha256"] = sha256(args.seed)
    libraries = sorted((ROOT / "app/lib").glob("*.jar"))
    dependencies = os.pathsep.join(str(path) for path in libraries)
    report["libraries"] = {path.name: sha256(path) for path in libraries}
    report["build"] = compile_server(work, classes, dependencies)
    classpath = os.pathsep.join([str(classes), str(SOURCE / "main/resources"), dependencies])
    java = [
        jdk("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={work}",
        f"-Djfzr.log.dir={work / 'logs'}", "-cp", classpath,
    ]
    corpus = ["org.jfzr.world.quest.QuestCorpusRegression", str(args.resource), str(args.seed),
              str(work), str(args.sdb)]
    binary = ["org.jfzr.world.quest.QuestSdbRegression", str(args.resource), str(args.sdb)]
    doctor_series(work, args.doctor_runs, java + corpus, report)
    report["sdb"] = run(work, "sdb", java + binary)
    language = zenith_quest_locale.run_checks(args, work, java, run, report, sha256, PRODUCTION)
    save(work / "quest-locale.json", language)
    report["localeSha256"] = sha256(work / "quest-locale.json")
    if shutil.disk_usage(work).free <= args.seed.stat().st_size + 512 * 1024 * 1024:
        raise RuntimeError("Need space for one private test database and journal")
    completion = ["org.jfzr.world.quest.QuestCompletionRegression", str(args.resource),
                  str(args.seed), str(work)]
    report["completion"] = run(work, "completion", java + completion)
    report["rollback"] = run(work, "rollback", java + completion + ["--rollback"])
    save(work / "quest-completion.json", zenith_quest_receipt.report(work, args.seed))
    report["completionSha256"] = sha256(work / "quest-completion.json")
    save(work / "quest-component.json", component_receipt(args, work))
    report["componentSha256"] = sha256(work / "quest-component.json")
    save(work / "evidence.json", report)
    print(json.dumps(report, sort_keys=True, ensure_ascii=False))


if __name__ == "__main__":
    main()
