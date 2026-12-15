# 【模块职责】从当前服务源码冷编译并复验任务规则、只读诊断、支线和演出数据。
# 【上游入口与下游输出】参数为 Resource、Sdb、static-only.db、工作目录；只在新子目录写类和证据。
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


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "server-source" / "src"
PRODUCTION = SOURCE / "main" / "java"
PACKAGE = Path("org/jfzr/world/quest")
TESTS = SOURCE / "test" / "java" / PACKAGE


def options():
    parser = argparse.ArgumentParser(description="Compile isolated quest checks; never supply a live database.")
    parser.add_argument("--resource", type=Path, required=True, help="Resource root containing Common/Database")
    parser.add_argument("--sdb", type=Path, required=True, help="Directory containing the three static .db files")
    parser.add_argument("--seed", type=Path, required=True, help="Read-only static-only.db with no player rows")
    parser.add_argument("--work", type=Path, required=True, help="Parent for a fresh private run directory")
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
    files = [Path(__file__).resolve()]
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
        "scope": "XML enabled rules imported; QuestList.db prefix parsed but opaque bodies not imported",
    }


def main():
    args = options()
    work = Path(tempfile.mkdtemp(prefix="quest-verify-", dir=args.work))
    classes = work / "classes"
    classes.mkdir()
    print(f"Evidence: {work}", flush=True)
    report = {"gateScope": "static-source-and-synthetic-diagnosis-only", "formalAcceptance": False}
    report["ownedFiles"] = audit(work)
    libraries = sorted((ROOT / "app/lib").glob("*.jar"))
    dependencies = os.pathsep.join(str(path) for path in libraries)
    report["libraries"] = {path.name: sha256(path) for path in libraries}
    report["build"] = compile_server(work, classes, dependencies)
    classpath = os.pathsep.join([str(classes), str(SOURCE / "main/resources"), dependencies])
    java = [
        jdk("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={work}",
        f"-Djfzr.log.dir={work / 'logs'}", "-cp", classpath,
    ]
    corpus = ["org.jfzr.world.quest.QuestCorpusRegression", str(args.resource), str(args.seed), str(work)]
    binary = ["org.jfzr.world.quest.QuestSdbRegression", str(args.resource), str(args.sdb)]
    report["corpus"] = run(work, "corpus", java + corpus)
    report["sdb"] = run(work, "sdb", java + binary)
    save(work / "quest-component.json", component_receipt(args, work))
    report["componentSha256"] = sha256(work / "quest-component.json")
    save(work / "evidence.json", report)
    print(json.dumps(report, sort_keys=True, ensure_ascii=False))


if __name__ == "__main__":
    main()
