# 【模块职责】对指定冻结快照复核实际 23 个服务端步骤、路由耗时、原探针和双仓 AST。
# 【上游入口与下游输出】读取隔离构建的原始日志和热备快照，重跑三个全量分发表进程，输出 GV-01、GV-04 独立核查。
# 【线程模型与不变量】严格比对源目录、构建包内类、每项日志哈希和运行时枚举，不会接管真实服务或读取存档。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增接口须同步更新原矩阵及失败测试。此工具只核查所列条目，不能替代双仓冷发布总闸。
import argparse
import json
import os
from pathlib import Path
import re
import statistics
import subprocess
import sys
from zipfile import ZipFile

from zenith_anti_shortcut_gatekeeper import digest, fingerprint


SUITES = (
    "RecoveryRegression", "compile-original", "compile-phase10",
    "org.jfzr.net.Phase4TransportRegression", "org.jfzr.net.Phase4PersistenceRegression",
    "Phase8PlayabilityRegression", "PhysicsAuthorityRegressionTest", "Phase9EndgameAndWaterRegression",
    "AdminControlPlaneRegression", "LiveGmAndBanRegression", "FairPlayValidatorRegression",
    "PrivateServerLoadTest", "StagePreloadRegression", "Phase10GeometryLegacyRegression",
    "Phase10GeometrySceneRegression", "Phase10GeometryLayoutRegression", "Phase10FluidLiveRegression",
    "Phase10WorldEntryRegression", "Phase10RoomWaterRegression", "Phase10StageWaterRegression",
    "inventory", "lint-fixtures", "lint",
)
ROUTE_CLASS = "org.jfzr.handler.ZenithDispatchRegression"
P12 = (
    ("P12AllWavesRegression", "p12AllWavesAssertions", 4665),
    ("P12DeepeningRegression", "p12DeepeningAssertions", 142),
    ("P12CombatReportRegression", "assertions", 20),
)
PROBES = "T T2 T20 T21 T22 T25 T26 T27 T28 T29 T3 T30 T4 T5 T6 T7 T9 TA".split()


def require(test, reason):
    if not test:
        raise ValueError(reason)


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def verify_original(gate, extended):
    summary = read(gate / "server_gate.json")
    steps = summary["steps"]
    require(summary["completed"] is True and tuple(x["name"] for x in steps) == SUITES, "gate coverage")
    for step in steps:
        log = gate / (step["name"] + ".log")
        require(step["exit"] == 0 and digest(log) == step["log_sha256"], "missing or changed " + step["name"])
    p8 = (gate / "Phase8PlayabilityRegression.log").read_text(encoding="utf-8")
    checks = re.findall(r"^PASS \[(\d+)/9\]", p8, re.MULTILINE)
    require([int(i) for i in checks] == list(range(1, 10)), "missing Phase 8 assertion group")
    probes = read(extended / "comparison.json")
    require(sorted(p["probe"] for p in probes) == sorted(PROBES), "incomplete original probes")
    # compare_recovery.py checks TA as a negative control that must exit 1 on both sides.
    for pair in probes:
        expected = 1 if pair["probe"] == "TA" else 0
        require(pair["equal"] is True and pair["original_exit"] == pair["new_exit"] == expected, "probe drift")
    return {"legacy_steps": len(steps), "phase8": len(checks), "probes": len(probes)}


def proof_inputs(gate, extended, builds):
    inputs = {"server_gate": digest(gate / "server_gate.json"), "probes": digest(extended / "comparison.json")}
    for name, _, _ in P12:
        inputs[name] = digest(extended / (name + ".log"))
    for side in ("server", "client"):
        for part in ("units.log", "lint.json"):
            key = side + "-" + part
            inputs[key] = digest(builds / key)
    return inputs


def verify_phase12(folder):
    total = 0
    for name, field, expected in P12:
        lines = (folder / (name + ".log")).read_text(encoding="utf-8").splitlines()
        last = json.loads(lines[-1])
        require(type(last[field]) is int and last[field] == expected, "bad assertions " + name)
        if "status" in last:
            require(last["status"] == "PASS", "P12 status " + name)
        require(not any(" ERROR " in s for s in lines), "P12 error " + name)
        total += last[field]
    return total


def audit_java(roots, work, jar):
    tree = Path("server-source/src")
    snapshot = roots / "server" / tree
    same = fingerprint(snapshot)
    require(same == fingerprint(work / tree), "test sources differ from frozen server")
    java = snapshot / "main/java/org/jfzr"
    handler = (java / "handler/GameHandler.java").read_text(encoding="utf-8")
    dispatch = (java / "gateway/UnifiedOpcodeDispatcher.java").read_text(encoding="utf-8")
    require(handler.count("UPLINKS.resolve(op, solo, expansion)") == 1, "live handler no longer uses one table")
    require("return slots[opcode].select(solo, expansion);" in dispatch, "not indexed")
    with ZipFile(jar) as z:
        require(z.testzip() is None, "jar integrity")
        code = z.read("org/jfzr/handler/GameHandler.class")
        require(b"org/jfzr/gateway/UnifiedOpcodeDispatcher" in code, "missing production link")
        require(b"resolve" in code and b"UPLINKS" in code, "unexpected dispatcher linkage")
    return same


def inspect_routes(path):
    seen = set()
    counts = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        code, solo, extra, target, guard = line.split("\t")
        key = (int(code), solo, extra)
        require(0 <= key[0] <= 65535 and key not in seen and target and guard, "duplicate or invalid route")
        require(solo in ("false", "true") and extra in ("false", "true"), "unknown run mode")
        seen.add(key)
        label = solo + "/" + extra
        counts[label] = counts.get(label, 0) + 1
    require(len(counts) == 4, "missing run mode")
    return counts


def trial(jar, cp, folder, n):
    file = folder / ("routes-" + str(n) + ".tsv")
    args = ["java", "-ea", "-cp", cp, ROUTE_CLASS, str(file.resolve())]
    process = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    stdout, stderr = process.communicate()
    if process.returncode != 0:
        raise RuntimeError(stderr.decode("utf-8", errors="replace")[-512:])
    (folder / ("trace-" + str(n) + ".log")).write_bytes(stdout)
    record = re.findall(rb"^lookup-only count=(\d+) allocated=(\d+) ns=(\d+) guard=(\d+)$", stdout, re.MULTILINE)
    require(len(record) == 1, "missing allocation or lookup data")
    count, allocated, elapsed, guard = map(int, record[0])
    require(count >= 1_000_000 and elapsed > 0 and guard > 0, "no measured lookup")
    return dict(pid=process.pid, count=count, allocated=allocated, elapsed_ns=elapsed, ns=elapsed / count,
                guard=guard, table_sha256=digest(file), matrix=inspect_routes(file), jar_sha256=digest(jar))


def process_check(gate, work, output):
    jar = gate / "build/server.jar"
    cp = os.pathsep.join(map(str, (gate / "tests", jar, work / "app/lib/*")))
    signature = digest(jar)
    runs = [trial(jar, cp, output, n) for n in range(3)]
    require(len({r["pid"] for r in runs}) == 3, "independent JVM identity")
    require(all(r["jar_sha256"] == signature for r in runs), "changed JAR")
    require(len({r["table_sha256"] for r in runs}) == 1, "route drift")
    require(len({r["guard"] for r in runs}) == 1, "guard drift")
    costs = [item["ns"] for item in runs]
    passed = max(costs) < 80 and all(item["allocated"] == 0 for item in runs)
    return dict(runs=runs, min_median_max_ns=[min(costs), statistics.median(costs), max(costs)], passed=passed)


def verify_lint(snapshot, side):
    data = read(snapshot / (side + "-lint.json"))
    units = (snapshot / (side + "-units.log")).read_text(encoding="utf-8")
    require("Ran 8 tests" in units and units.rstrip().endswith("OK"), side + ": test count")
    require(not data["exit"] and not data["violations"] and not data["missing_files"], side + ": lint")
    after = data["after"]
    require(after["files"] == len(after["by_path"]) > 0, "file coverage")
    require(len(after["total"]) == len(set(data["gate"])) == 13, "metric count")
    require(set(data["gate"]) == set(after["total"]) and set(after["total"].values()) == {0}, "nonzero metric")
    for name, result in after["by_path"].items():
        path = (snapshot / side / name).resolve()
        require(path.is_relative_to((snapshot / side).resolve()) and path.is_file(), "source changed")
        require(not any(result["counts"].values()), "per-file lint")
    return dict(files=after["files"], tests=8, metrics=after["total"])


def collect(args):
    before = {s: fingerprint(args.snapshot / s) for s in ("server", "client")}
    inputs = proof_inputs(args.gate, args.extended, args.snapshot)
    gate = verify_original(args.gate, args.extended)
    gate["phase12"] = verify_phase12(args.extended)
    gate["java_source"] = audit_java(args.snapshot, args.work, args.gate / "build/server.jar")
    gate.update(process_check(args.gate, args.work, args.output))
    lint = {s: verify_lint(args.snapshot, s) for s in ("server", "client")}
    after = {s: fingerprint(args.snapshot / s) for s in ("server", "client")}
    require(before == after and inputs == proof_inputs(args.gate, args.extended, args.snapshot), "changed inputs")
    return dict(source=before, evidence=inputs, gv01=gate, gv04=lint, scope="two checkpoint checks, not release")


def main():
    parser = argparse.ArgumentParser()
    for name in ("snapshot", "work", "gate", "extended", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(mode=0o700)
    result = collect(args)
    raw = json.dumps(result, ensure_ascii=False, sort_keys=True, indent=2)
    (args.output / "checkpoint.json").write_text(raw + "\n", encoding="utf-8")
    print(digest(args.output / "checkpoint.json"), result["gv01"]["min_median_max_ns"])
    return int(not result["gv01"]["passed"])


if __name__ == "__main__":
    sys.exit(main())
