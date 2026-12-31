# 【模块职责】冷进程逐文件对照、逐实体帧回读和阶段性能分布；仅测试自有服务代码和私有临时库。
# 【上游入口与下游输出】输入资源根、静态白名单种子与干净构建 JAR，输出十锁兼容的语料和原始纳秒证据。
# 【线程模型与不变量】每次启动至少三个独立 JVM，逐个结束再启动下一个；不能重用旧输出或截断异常样本。
# 【安全修改指南（供人类与轻量 AI 阅读）】只用本地隔离 static-only.db；不要把注册表覆盖率当作通关率。
import argparse
from collections import defaultdict
import hashlib
import json
import os
from pathlib import Path
import subprocess

from zenith_records import quantiles, timing
from zenith_stages_oracle import inspect
from zenith_stages_binary import native_manifest
from zenith_stages_graph import write_graphs
import zenith_stages_binding as binding

ROOT = Path(__file__).resolve().parents[1]
JAVA_TEST = ROOT / "server-source/src/test/java/org/jfzr/world/stage"
MAIN = "org.jfzr.world.stage.UniversalStageRegression"


def save(path, value):
    path.write_text(json.dumps(value, sort_keys=True, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def table(path):
    rows = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        key, *items = line.split("\t")
        if key in rows:
            raise ValueError("Duplicate key in " + path.name + ": " + key)
        rows[key] = items
    return rows


def sample_sets(directory):
    pid = int((directory / "pid.txt").read_text(encoding="utf-8"))
    groups = defaultdict(list)
    for line in (directory / "samples.tsv").read_text(encoding="utf-8").splitlines():
        name, value = line.split("\t")
        groups[name].append(int(value))
    return {name: dict(pid=pid, samples_ns=values, percentiles_ns=quantiles(values))
            for name, values in groups.items()}


def launch(args, output):
    classes = output / "test-classes"
    classes.mkdir()
    libs = os.pathsep.join((str(args.jar), str(ROOT / "app/lib/*")))
    sources = sorted(JAVA_TEST.glob("*.java"))
    # Stage tests also use helpers from sibling packages; compile the complete original list.
    compile_tests = [
        "javac", "--release", "21", "-encoding", "UTF-8", "-cp", libs,
        "--source-path", str(ROOT / "server-source/src/test/java"), "-d", str(classes),
    ]
    with (output / "tests-compile.log").open("wb") as log:
        subprocess.run([*compile_tests, *map(str, sources)], stdout=log, stderr=subprocess.STDOUT,
                       check=True, cwd=output)
    profile = ["java", "-Xms64m", "-Xmx512m", "-XX:ActiveProcessorCount=2", "-Djava.io.tmpdir=" + str(output)]
    command = [*profile, "-cp", os.pathsep.join((str(classes), libs)), MAIN, str(args.resources), str(args.seed)]
    for index in range(args.runs):
        directory = output / ("cold-%02d" % (index + 1))
        directory.mkdir()
        with (directory / "java.log").open("wb") as log:
            subprocess.run([*command, str(directory)], cwd=directory, check=True, stdout=log,
                           stderr=subprocess.STDOUT)
        yield directory


def verify(directory, expected, subdirectories, native):
    actual = table(directory / "parsed.tsv")
    failures = sorted(k for k in expected.keys() | actual.keys() if expected.get(k) != actual.get(k))
    counts = {name: int(value) for name, (value,) in table(directory / "counts.tsv").items()}
    if failures or counts["directories"] != subdirectories or counts["xml"] != len(expected):
        save(directory / "mismatches.json", failures)
        raise ValueError("Stage corpus differs: " + str(failures[:8]))
    parsed = table(directory / "native.tsv")
    differences = sorted(k for k in parsed.keys() | native.keys() if native.get(k) != parsed.get(k))
    if differences or counts["binary_ids"] != len(native):
        save(directory / "native-mismatches.json", differences)
        raise ValueError("StageList semantic manifest differs: " + str(differences[:8]))
    samples = sample_sets(directory)
    required = {"catalog_and_wave_view": 1, "initial_registration": counts["registered_sectors"],
                "maze_route_verification": counts["maze_branches"], "script_action_compile": 1,
                "location_verification": counts["location_events"],
                "wave_lookup": counts["triggers"], "wave_encode_decode": counts["wave_frames"],
                "initial_encode_decode": counts["initial_frames"]}
    if required != {name: len(item["samples_ns"]) for name, item in samples.items()}:
        raise ValueError("Missing per-record timer samples")
    return actual, counts, samples


def cli():
    parser = argparse.ArgumentParser()
    parser.add_argument("--resources", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--seed", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--runs", type=int, default=3)
    args = parser.parse_args()
    if args.runs < 3 or args.seed.name != "static-only.db" or args.seed.is_symlink():
        parser.error("Use 3+ processes and a non-symlink static-only.db")
    for key in ("resources", "jar", "seed"):
        setattr(args, key, getattr(args, key).resolve(strict=True))
    return args


def main():
    args = cli()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    expected, subdirectories = inspect(args.resources)
    save(output / "independent.json", expected)
    tools = binding.tests()
    graphs = {}
    native = native_manifest(args.resources, graphs)
    save(output / "independent-native.json", native)
    native_hashes = {}
    frozen_jar = digest(args.jar)
    results = defaultdict(list)
    statistics = {}
    manifests = {}
    for directory in launch(args, output):
        actual, counts, samples = verify(directory, expected, subdirectories, native)
        if statistics and counts != statistics:
            raise ValueError("Cross-process corpus drift")
        statistics = counts
        manifests[directory.name] = digest(directory / "parsed.tsv")
        native_hashes[directory.name] = digest(directory / "native.tsv")
        for name, run in samples.items():
            results[name].append(run)
    if len(set(native_hashes.values())) != 1:
        raise ValueError("Native StageList manifests changed")
    if len(set(manifests.values())) != 1 or frozen_jar != digest(args.jar):
        raise ValueError("Stage inputs changed during verification")
    summaries = {name: timing(runs) for name, runs in results.items()}
    if not all(summary["passed"] for summary in summaries.values()):
        raise ValueError("Invalid process/timing distributions")
    graph_report = write_graphs(output, graphs, native, manifests)
    save(output / "binding.json", binding.bind(args.jar, tools))
    evidence = dict(native_graphs=graph_report, binding_sha256=digest(output / "binding.json"),
                    stages=dict(expected=sorted(expected), parsed=sorted(actual), failures=[], skipped=[]),
                    stage_directories=subdirectories, parsed_sha256=manifests,
                    native_semantic_sha256=native_hashes, native_rows=len(native),
                    counts=statistics, test_jar_sha256=frozen_jar, timing=summaries)
    save(output / "stage_corpus.json", evidence)
    save(output / "raw_ns.json", results)
    print(json.dumps(dict(counts=statistics, summaries=summaries), sort_keys=True))


if __name__ == "__main__":
    main()
