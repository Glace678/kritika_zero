"""【模块职责】冷采集并复算 EO-03：生产原生 SWE 在复杂湿干地形上的保正与静水平衡。
【上游入口与下游输出】可信本机编译器与固定 witness 采集；矩阵只读复算、绝不执行证物。
【线程模型与不变量】三进程串行，原始记录和编译来源被绑定，空日志只作来源。
【安全修改指南】不改变湖床、步数或阈值；不要把数值算子通过说成游戏房间通过。
"""
import math
import os
import subprocess
import time

from zenith_camera_witness_verify import BUILD, COLD, NATIVE, cold_product
from zenith_cold_audit import claim, same
from zenith_cold_inputs import digest, original, require

CODE = "EO-03"
ROOT = "clean/water/"
INPUT = "tools/zenith_physics_tests/water_check.cpp"
WITNESS_SHA = "92b438f58ff52eee1195e672db69189f73a1da8b51da2aea8501d58079fe0507"
BINARY = ROOT + "water_probe"
TRACE = ROOT + "runs.json"
BUILD_LOG = ROOT + "build.log"
RUNS = tuple(ROOT + f"run-{i}.json" for i in range(3))
COLD_FILES = (BUILD, COLD + "logs/native.json", COLD + "logs/native.out",
              COLD + "logs/native.err", COLD + "compiled/" + NATIVE.output)
EVIDENCE = (BINARY, TRACE, *RUNS, BUILD, COLD + "logs/native.json", COLD + "compiled/" + NATIVE.output)
RAW_EVIDENCE = (*EVIDENCE, BUILD_LOG, COLD + "logs/native.out", COLD + "logs/native.err")
FLAGS = ("-std=c++20", "-O3", "-fno-fast-math", "-fno-associative-math", "-ffp-contract=off")


def finite(value):
    return type(value) in (int, float) and math.isfinite(value)


def lake(row):
    require(type(row["steps"]) is int and row["steps"] == 10000, "not 10000 lake steps")
    require(type(row["dry"]) is int and row["dry"] == 1457, "not the fixed complex wet/dry bed")
    series = row["peak_each_100_steps"]
    require(type(series) is list and len(series) == 100, "truncated lake trajectory")
    require(all(finite(x) and 0 <= x < 1e-13 for x in series), "parasitic speed")
    require(sorted(series) == series and series[-1] == row["peak_flow"], "invalid peak history")
    require(finite(row["min_h"]) and row["min_h"] >= 0, "negative depth")
    require(finite(row["wrong_bed_flow"]) and row["wrong_bed_flow"] > .001, "flat-bed control")
    drift = row["mass_relative_drift"]
    require(finite(drift) and 0 <= drift < 1e-13, "lake mass drift")
    return {"steps": row["steps"], "dry_cells": row["dry"], "peak_mps": max(series), "min_h": row["min_h"]}


def recompute(path):
    require(0 < path.stat().st_size < 512 * 1024, "empty/oversize water witness")
    report = claim(path)
    moving = report["moving_peak_flow"]
    drift = report["moving_mass_drift"]
    require(type(report["seeds"]) is int and report["seeds"] == 10000, "truncated moving flood sweep")
    require(finite(moving) and moving > .1 and finite(drift) and 0 <= drift < 1e-13, "moving flood control")
    errors = report["wave_l1"]
    orders = report["wave_orders"]
    require(type(errors) is list and len(errors) == 3 and all(finite(v) and v > 0 for v in errors), "wave L1")
    ratios = [left / right for left, right in zip(errors, errors[1:])]
    measured = [math.log2(ratio) for ratio in ratios]
    require(min(ratios) > 3.2 and type(orders) is list and len(orders) == 2, "wave order")
    require(all(finite(b) and abs(a - b) < 1e-13 for a, b in zip(measured, orders)), "false wave order")
    return {"binary": lake(report["lake"]), "nonbinary": lake(report["nonbinary"]), "orders": measured}


def witness_path(context, row):
    file = context.roots["client"] / INPUT
    require(file.is_file() and file.resolve(strict=True) == file, "indirect water probe source")
    require(digest(file) == row["probe_source_sha256"] == WITNESS_SHA, "water probe source drift")


def window(row, expected, prior, seen):
    pid, start, end = (row[key] for key in ("pid", "start_ns", "end_ns"))
    require(all(type(v) is int for v in (pid, start, end, row["exit"])), "unmeasured process")
    require(pid > 0 and pid not in seen and row["exit"] == 0, "bad water process")
    require(0 < start < end and prior <= start, "water clock")
    require(same(row["output"], original(expected)), "water process output drift")
    seen.add(pid)
    return end


def evaluate(context):
    files = {name: context.bound(name) for name in RAW_EVIDENCE}
    native, finished = cold_product(context)
    trace = context.read(TRACE)
    witness_path(context, trace)
    require(trace["cold_receipt"] == context.proof[BUILD], "different cold build")
    require(same(trace["library"], native), "different native water library")
    require(same(trace["probe"], original(files[BINARY])), "different water executable")
    seen = set()
    current = window(trace["compilation"], files[BUILD_LOG], finished, seen)
    records = trace["runs"]
    require(type(records) is list and len(records) == len(RUNS), "missing water runs")
    results = []
    for name, row in zip(RUNS, records, strict=True):
        current = window(row, files[name], current, seen)
        results.append(recompute(files[name]))
    require(all(same(item, results[0]) for item in results), "water repeats differ")
    for name in RAW_EVIDENCE:
        context.bound(name)
    return {"runs": results, "steps_per_lake": 10000, "cold_receipt": context.proof[BUILD]}


def capture_window(context, row):
    record = context.read(TRACE)
    runs = record["runs"]
    require(len(runs) == 3 and row["pid"] == runs[0]["pid"], "wrong water observation process")
    require(row["start_ns"] <= record["compilation"]["start_ns"], "water proof predates capture")
    require(runs[-1]["end_ns"] <= row["end_ns"], "water proof exceeds capture")


def run_fixed(command, cwd, env, output, merge=False):
    with output.open("xb") as stream:
        start = time.monotonic_ns()
        error = subprocess.STDOUT if merge else subprocess.PIPE
        with subprocess.Popen(command, cwd=cwd, env=env, stdout=stream, stderr=error) as process:
            try:
                _, stderr = process.communicate(timeout=120)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
                raise
        end = time.monotonic_ns()
    require(process.returncode == 0 and not stderr, "water capture failed")
    return {"pid": process.pid, "exit": process.returncode, "start_ns": start,
            "end_ns": end, "output": original(output)}


def collect(context, compiler):
    """Trusted local production step, never run against an uploaded evidence directory."""
    native, finished = cold_product(context)
    directory = context.base / ROOT
    source = context.roots["client"] / INPUT
    row = {"cold_receipt": context.proof[BUILD], "library": native,
           "probe_source_sha256": digest(source)}
    witness_path(context, row)
    env = {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(directory)}
    actual = original(compiler)
    require(same(actual, context.read(BUILD)["compilers"]["g++"]), "compiler not from cold build")
    require(time.monotonic_ns() >= finished, "different cold monotonic clock")
    directory.mkdir()
    lib = context.bound(COLD + "compiled/" + NATIVE.output)
    command = [str(compiler), *FLAGS, "-I", str(context.roots["client"] / "engine_physics_next"),
               str(source), str(lib), "-Wl,-rpath,$ORIGIN/../cold/compiled", "-o", "water_probe"]
    row["compilation"] = run_fixed(command, directory, env, context.base / BUILD_LOG, merge=True)
    row["probe"] = original(context.base / BINARY)
    row["runs"] = [run_fixed([str(context.base / BINARY)], directory, env, context.base / name) for name in RUNS]
    after = original(context.bound(COLD + "compiled/" + NATIVE.output))
    require(same(after, native), "native changed during capture")
    return row
