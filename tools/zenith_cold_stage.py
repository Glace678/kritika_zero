"""【模块职责】只读复算 GV-79 已授权语料的编译和实际 WaveSpawner 投影。
【上游入口与下游输出】可信本机只运行固定 Java 测试；验收重放不执行文件或读取资产路径。
【线程模型与不变量】三 JVM 串行；固定语料和静态映射绑定至同一 JAR 构建。
【安全修改指南】未知原件不冒绿；此项不验证六个外部前提的实机运行或开服。
"""
import hashlib
import os
from pathlib import Path
import sqlite3
import time
from xml.etree import ElementTree

from zenith_cold_audit import observation, same
from zenith_cold_inputs import digest, original, require
from zenith_cold_plan import plan
from zenith_cold_water import run_fixed, window
from zenith_stages_binary import fingerprint
from zenith_stages_oracle import inspect

CODE = "GV-79"
ROOT = "clean/stage-catalog/"
BUILD = "clean/build.json"
COLD = "clean/cold/"
SERVER = next(step for step in plan() if step.label == "server")
JAR = COLD + "compiled/" + SERVER.output
SERVER_LOG = COLD + "logs/server"
COLD_FILES = (BUILD, JAR, *(SERVER_LOG + ext for ext in (".json", ".out", ".err")))
LOG = ROOT + "compile.log"
TRACE = ROOT + "runs.json"
INPUTS = ROOT + "inputs.json"
PROBE = ROOT + "classes/org/jfzr/world/stage/StageCatalogColdWitness.class"
RUNS = tuple(ROOT + str(i) + "/" for i in range(3))
TSVS = ("parsed.tsv", "native.tsv", "projection.tsv")
RAW_RUNS = tuple(run + name for run in RUNS for name in TSVS)
STDOUT = tuple(run + "java.log" for run in RUNS)
EVIDENCE = (BUILD, JAR, PROBE, TRACE, INPUTS, *RAW_RUNS, *STDOUT)
RAW_EVIDENCE = tuple(dict.fromkeys((*EVIDENCE, LOG, *COLD_FILES)))
SOURCES = ("StageCatalogColdWitness", "StageCorpusFingerprint", "StageListFingerprint")
BASE = "server-source/src/test/java/org/jfzr/world/stage/"
DB_SHA = "17cc9b873a66e3b077032dbc8ec0ee1be299949599923b95e8e2afc29889826e"
XML_SHA = "bda257231eb523fda2677004b9530f0c446485a7d649d3d7cd5a0cfb550743f9"
BINARY_SHA = "4af32f70c375a13d47741d7186bfbbe0d0a5710f4d6aa07305d327ea4ab4c776"
PROJECTION_SHA = "09bc724f9296ec6d971774254ec73cd8ea34b199d26c73d15f4f637cae6f33c5"


def fields(path, width):
    require(0 < path.stat().st_size < 1024 * 1024, "invalid stage witness size")
    rows = [line.split("\t") for line in path.read_text(encoding="utf-8").splitlines()]
    require(all(len(row) == width for row in rows), "wrong stage witness shape")
    require(len({row[0] for row in rows}) == len(rows), "repeated stage witness key")
    return rows


def frozen_rows(rows):
    data = "".join("\t".join(row) + "\n" for row in rows)
    return hashlib.sha256(data.encode()).hexdigest()


def stage_waves(stage):
    identity = stage.find("Id").attrib["value"].strip()
    for sector in stage.findall("Sectors/item"):
        area = sector.find("Id").attrib["value"].strip()
        yield from sector_waves(sector, identity, area)


def sector_waves(sector, identity, area):
    for group, node in enumerate(sector.findall("AdditionalNpcPopInfos/item")):
        direct = node.get("type", "").endswith("::AdditionalNpcPopInfo")
        infos = [node] if direct else node.findall("Infos/item")
        for info, entry in enumerate(infos):
            pools = len(entry.findall("PopGroupInfos/item"))
            yield [identity, area, str(group), str(info), str(pools)]


def expected_waves(resources, documents):
    waves = []
    root = resources / "Common/Database/Stage"
    for name, (_, _, family, _, _) in documents.items():
        if family != "Stage":
            continue
        sheet = ElementTree.parse(root / name).getroot()
        for stage in sheet.findall("./Stage/item"):
            waves.extend(stage_waves(stage))
    require(len({tuple(row[:4]) for row in waves}) == len(waves) == 1031, "bad independent wave identity")
    return frozen_rows(sorted(waves))


def authoritative(resources, static):
    require(static.is_file() and static.resolve(strict=True) == static, "indirect StageList")
    require(static.name == "StageList.db" and digest(static) == DB_SHA, "wrong StageList source")
    require(all(not Path(str(static) + ext).exists() for ext in ("-wal", "-shm", "-journal")), "open StageList")
    documents, dirs = inspect(resources)
    docs = [[name, *record] for name, record in documents.items()]
    db = sqlite3.connect(static.as_uri() + "?immutable=1&mode=ro", uri=True)
    try:
        pairs = [fingerprint(blob, key) for key, blob in db.execute("SELECT Hash,SerializedBinary FROM StageList")]
    finally:
        db.close()
    native = [[name, record[-1]] for name, record in sorted(pairs)]
    require(dirs == 38 and len(docs) == 568 and len(native) == 181, "incomplete authoritative corpus")
    require(frozen_rows(docs) == XML_SHA, "owner XML oracle changed")
    return {"dirs": dirs, "xml": frozen_rows(docs), "native_sorted": frozen_rows(native),
            "stage_list": DB_SHA, "waves_sorted": expected_waves(resources, documents)}


def recompute(paths, owner):
    docs, native, projection = paths
    require(digest(docs) == owner["xml"] == XML_SHA, "XML semantic/source mismatch")
    require(digest(native) == BINARY_SHA, "native semantic mismatch")
    parsed = fields(docs, 6)
    index = fields(native, 2)
    require(frozen_rows(sorted(index)) == owner["native_sorted"], "independent binary oracle differs")
    require(digest(projection) == PROJECTION_SHA, "runtime projection or external frontier drift")
    rows = [row.split("\t") for row in projection.read_text(encoding="utf-8").splitlines()]
    external = [row for row in rows if row[0] == "EXTERNAL"]
    waves = [row for row in rows if row[0] != "EXTERNAL"]
    require(all(len(w) == 5 and int(w[4]) >= 0 for w in waves), "wave projection shape")
    require(len({tuple(w[:4]) for w in waves}) == len(waves) == 1031, "missing/repeated wave")
    require(frozen_rows(sorted(waves)) == owner["waves_sorted"], "independent wave oracle differs")
    require(len(external) == 6 and len({tuple(row) for row in external}) == 6, "external frontier mismatch")
    require(len(parsed) == 568 and len(index) == 181 and owner["dirs"] == 38, "stage corpus cardinality")
    require(owner["stage_list"] == DB_SHA, "wrong authoritative binary")
    return {"xml": len(parsed), "directories": owner["dirs"], "native": len(index),
            "compiled_triggers": len(waves), "external_frontiers": len(external)}


def source_pins(context):
    server = context.roots["server"]
    files = [server / (BASE + name + ".java") for name in SOURCES]
    require(all(p.resolve(strict=True) == p and p.is_file() for p in files), "unbound stage source")
    return {name: digest(path) for name, path in zip(SOURCES, files)}


def cold_jar(context):
    build = context.read(BUILD)
    require(same(build["source"], context.source), "different stage build source")
    run = context.read(SERVER_LOG + ".json")
    observation(run, SERVER, 0, set())
    require(same(run, build["steps"]["server"]), "different cold server step")
    for ext, field in ((".out", "stdout"), (".err", "stderr")):
        require(same(original(context.bound(SERVER_LOG + ext)), run[field]), "cold server log drift")
    jar = original(context.bound(JAR))
    require(same(jar, run["product"]) and jar["size"] > 0, "wrong cold server product")
    return jar, run["end_ns"], build["compilers"]


def evaluate(context):
    binds = {name: context.bound(name) for name in RAW_EVIDENCE}
    jar, finished, _ = cold_jar(context)
    row = context.read(TRACE)
    require(same(row["sources"], source_pins(context)), "stage witness source mismatch")
    require(same(row["jar"], jar) and row["build"] == context.proof[BUILD], "wrong stage receipt")
    require(same(row["probe"], original(binds[PROBE])), "wrong compiled stage witness")
    owner = context.read(INPUTS)
    seen = set()
    end = window(row["compile"], binds[LOG], finished, seen)
    require(len(row["runs"]) == len(RUNS), "missing JVM")
    results = []
    for root, run in zip(RUNS, row["runs"], strict=True):
        end = window(run, binds[root + "java.log"], end, seen)
        results.append(recompute([binds[root + name] for name in TSVS], owner))
    for name in RAW_EVIDENCE:
        context.bound(name)
    require(all(same(data, results[0]) for data in results), "inconsistent stage results")
    return {**results[0], "processes": len(seen) - 1}


def capture_window(context, observation):
    row = context.read(TRACE)
    runs = row["runs"]
    require(len(runs) == 3 and observation["pid"] == runs[0]["pid"], "wrong stage observation process")
    require(observation["start_ns"] <= row["compile"]["start_ns"], "stage proof predates capture")
    require(runs[-1]["end_ns"] <= observation["end_ns"], "stage proof exceeds capture")


def collect(context, resources, static, java, javac):
    """Only run on a trusted local freshly built JAR and authorized static resources."""
    jar, finished, compilers = cold_jar(context)
    require(time.monotonic_ns() >= finished, "different cold boot clock")
    for path, name in ((java, "java"), (javac, "javac")):
        require(same(original(path), compilers[name]), "different Java toolchain")
    server = context.roots["server"]
    source = source_pins(context)
    root = context.base / ROOT
    root.mkdir()
    (root / "classes").mkdir()
    owner = authoritative(resources, static)
    env = {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(root)}
    cp = os.pathsep.join((str(context.bound(JAR)), str(server / "app/lib/*")))
    sources = [str(server / (BASE + name + ".java")) for name in SOURCES]
    command = [str(javac), "--release", "21", "-encoding", "UTF-8", "-cp", cp, "-d", "classes", *sources]
    compile_row = run_fixed(command, root, env, context.base / LOG, merge=True)
    cp = os.pathsep.join((str(root / "classes"), cp))
    runs = []
    for name in RUNS:
        folder = context.base / name
        folder.mkdir()
        fixes = ["-Xms128m", "-Xmx640m", "-XX:ActiveProcessorCount=2", "-Djava.io.tmpdir=" + str(root)]
        entry = "org.jfzr.world.stage.StageCatalogColdWitness"
        cmd = [str(java), *fixes, "-cp", cp, entry, str(resources), str(static), str(folder)]
        runs.append(run_fixed(cmd, root, env, folder / "java.log"))
    require(same(owner, authoritative(resources, static)), "static inputs changed during stage capture")
    require(same(jar, original(context.bound(JAR))), "server build changed during capture")
    require(same(source, source_pins(context)), "stage witness changed during capture")
    return owner, {"runs": runs, "compile": compile_row, "jar": jar, "sources": source,
                   "build": context.proof[BUILD], "probe": original(context.base / PROBE)}
