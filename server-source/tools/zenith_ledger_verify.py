"""【模块职责】可重复执行隔离经济回归、强化高精度参考及真实 SQLite 随机事务。
【上游入口与下游输出】传入新输出目录和自有资源目录；输出独立 JVM 日志、逐笔原始 CSV、摘要与散列。
【线程模型与不变量】串行编译，至少三个不同种子的冷进程；每个测试自行新建空库，不能接受存档路径。
【安全修改指南（供人类与轻量 AI 阅读）】只读 Common/Script/Formula 下四份脚本，禁止把隔离结果外推为在线延迟。
"""

import argparse
from collections import defaultdict
import csv
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import statistics
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
PREFIX = "org.jfzr.economy.zenith."
LIBRARIES = ROOT.parent / "app/lib"
TESTS = ROOT / "src/test/java/org/jfzr/economy/zenith"
FORMULAS = ("PriceTable.lua", "GetPrice.lua", "GetDisassembleFee.lua", "GetDisassembleOutputId.lua")
ACTIONS = ("trade", "auction_buy", "cash_buy", "sale", "enhance", "salvage")


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write_json(path, data):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(data, stream, allow_nan=False, ensure_ascii=False, sort_keys=True, indent=2)
        stream.write("\n")


def prepare_classes(options):
    if options.classes:
        path = options.classes.resolve()
        if not (path / "org/jfzr/economy/zenith/ZenithLedgerProperties.class").is_file():
            raise ValueError("Expected an independently compiled test class tree")
        return path
    path = options.output / "classes"
    path.mkdir()
    disk = shutil.disk_usage(path).free
    memory = (Path("/proc/meminfo").read_text(encoding="ascii").splitlines()
              if Path("/proc/meminfo").is_file() else [])
    available = next((int(line.split()[1]) * 1024 for line in memory if line.startswith("MemAvailable:")), None)
    write_json(options.output / "preflight.json", {"disk": disk, "memory": available})
    if disk < 1024**3 or available is not None and available < 1024**3:
        raise RuntimeError("Insufficient room for isolated build")
    sources = sorted((ROOT / "src/main/java").rglob("*.java")) + sorted(TESTS.glob("*.java"))
    response = options.output / "sources.txt"
    response.write_text("".join('"' + name.as_posix() + '"\n' for name in sources), encoding="utf-8")
    command = ["javac", "-J-Xms64m", "-J-Xmx512m", "--release", "21", "-encoding", "UTF-8",
               "-cp", str(LIBRARIES / "*"), "-d", str(path), "@" + str(response)]
    with (options.output / "build.log").open("xb") as stream:
        subprocess.run(command, cwd=options.output, stdout=stream, stderr=subprocess.STDOUT, check=True)
    return path


def java(classes, directory, suite, *args):
    tmp = directory / ("tmp-" + suite)
    tmp.mkdir()
    classpath = os.pathsep.join(map(str, (classes, ROOT / "src/main/resources", LIBRARIES / "*")))
    command = ["java", "-Xms64m", "-Xmx512m", "-Djava.io.tmpdir=" + str(tmp),
               "-Djfzr.log.dir=" + str(tmp), "--enable-native-access=ALL-UNNAMED", "-cp",
               classpath, PREFIX + suite, *map(str, args)]
    log = directory / (suite + ".log")
    begin = time.perf_counter_ns()
    with log.open("xb") as stream:
        result = subprocess.run(command, cwd=directory, stdout=stream, stderr=subprocess.STDOUT)
    elapsed = time.perf_counter_ns() - begin
    if result.returncode != 0:
        raise RuntimeError(f"{suite} failed, inspect {log.name}")
    rows = [row for row in log.read_text(encoding="utf-8").splitlines() if row.startswith("{")]
    if len(rows) != 1:
        raise ValueError("Expected exactly one explicit test result")
    return dict(json.loads(rows[0]), elapsedProcessNs=elapsed, logSha256=digest(log))


def stats(samples):
    samples.sort()
    if not samples or min(samples) < 0:
        raise ValueError("Empty or invalid sample set")
    summary = {"n": len(samples), "min": samples[0], "max": samples[-1], "mean": statistics.mean(samples)}
    for percentile in (50, 90, 95, 99):
        summary[f"p{percentile}"] = samples[math.ceil(len(samples) * percentile / 100) - 1]
    return summary


def check_sql(path, result):
    buckets = defaultdict(list)
    seeds = defaultdict(set)
    prior = 0
    faults = 0
    with path.open(encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream):
            rolled = int(row["rollback"])
            current = int(row["end_tx"])
            if int(row["start_tx"]) != prior or current != prior + 1 - rolled or rolled not in (0, 1):
                raise ValueError("Non-contiguous transaction sequence")
            prior = current
            faults += rolled
            action = row["action"]
            seeds[action].add(int(row["seed"]))
            suffix = "rollback" if rolled else "commit"
            buckets[action + "_" + suffix].append(int(row["nanos"]))
    if prior != result["headers"] or faults != result["rollbacks"] or result["destroyed"]:
        raise ValueError("Java and independent transaction trace disagree")
    for action in ACTIONS:
        if len(seeds[action]) != result["perAction"] or not buckets[action + "_rollback"]:
            raise ValueError(f"Missing seeds or negative controls: {action}")
    return {key: stats(values) for key, values in buckets.items()}


def check_roots(path, result):
    times = []
    seeds = set()
    maxima = [0, 0]
    with path.open(encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream):
            seeds.add(row["seed"])
            times.append(int(row["nanos"]))
            for index, key in enumerate(("binary", "decimal")):
                error = float(row[key])
                if not 0 <= error < 1e-14:
                    raise ValueError("Residual out of bounds")
                maxima[index] = max(maxima[index], error)
    if len(seeds) != result["solves"] or maxima != [result["maxBinary"], result["maxDecimal"]]:
        raise ValueError("Unverifiable root summary")
    return stats(times)


def check_chains(path, result):
    prd = [[] for _ in range(16)]
    plain = [[] for _ in range(16)]
    with path.open(encoding="utf-8", newline="") as stream:
        rows = csv.reader(stream)
        next(rows)
        for row in rows:
            values = list(map(int, row[1:]))
            if values[0] != max(values[2::2]) or values[1] != max(values[3::2]):
                raise ValueError("Path maximum mismatch")
            for level in range(16):
                prd[level].append(values[level * 2])
                plain[level].append(values[level * 2 + 1])
    if len(prd[0]) != result["paths"] or stats(prd[0])["p99"] != result["p99Prd"]:
        raise ValueError("Unverifiable PRD tail")
    if stats(plain[0])["p99"] != result["p99Geometric"]:
        raise ValueError("Unverifiable geometric tail")
    output = {}
    for level in range(16):
        baseline = statistics.pvariance(plain[level])
        spread = statistics.pvariance(prd[level])
        output[str(level)] = {"prd": stats(prd[level]), "geometric": stats(plain[level]),
                              "varianceReduction": 1 - spread / baseline if baseline else None}
    return output


def run(classes, options, seed):
    directory = options.output / str(seed)
    directory.mkdir()
    roots = java(classes, directory, "ZenithPrdOracle", seed, directory)
    txn = java(classes, directory, "ZenithLedgerProperties", seed, directory, options.rounds, options.resources)
    if roots["seed"] != seed or txn["seed"] != seed:
        raise ValueError("Unexpected experiment seed")
    files = {file.name: digest(file) for file in directory.glob("*.csv")}
    data = {"seed": seed, "roots": roots, "ledger": txn, "sha256": files,
            "latenciesNs": check_sql(directory / "mutations.csv", txn),
            "rootNs": check_roots(directory / "roots.csv", roots),
            "losses": check_chains(directory / "chains.csv", roots)}
    write_json(directory / "verified.json", data)
    print(json.dumps({"ledger": txn, "oracle": roots}), flush=True)
    return data


def main():
    parser = argparse.ArgumentParser(description="Cold synthetic WAL, native formula and PRD checks")
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--resources", required=True, type=Path)
    parser.add_argument("--classes", type=Path)
    parser.add_argument("--rounds", type=int, default=10000)
    parser.add_argument("--seeds", nargs="+", type=int, default=[1400001, 1400002, 1400003])
    options = parser.parse_args()
    if len(set(options.seeds)) != len(options.seeds) or len(options.seeds) < 3 or options.rounds < 10000:
        raise ValueError("At least three independent seeds, 10,000 attempts each")
    options.output = options.output.resolve()
    options.resources = options.resources.resolve()
    options.output.mkdir(parents=True)
    formulas = {file: digest(options.resources / "Common/Script/Formula" / file) for file in FORMULAS}
    classes = prepare_classes(options)
    snapshot = {str(f.relative_to(classes)): digest(f) for f in sorted(classes.rglob("*.class"))}
    write_json(options.output / "classes.json", snapshot)
    results = {"scope": "Isolated WAL and PRD simulation, not client or TCP latency",
               "formulas": formulas, "classesSha256": digest(options.output / "classes.json"),
               "regression": java(classes, options.output, "ZenithLedgerRegression")}
    results["runs"] = [run(classes, options, seed) for seed in options.seeds]
    if any(digest(classes / name) != value for name, value in snapshot.items()):
        raise ValueError("Class tree changed under benchmark")
    write_json(options.output / "verified.json", results)


if __name__ == "__main__":
    main()
