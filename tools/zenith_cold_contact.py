"""【模块职责】以同一冷编物理库逐次观察 EO-01，再从原始方向距离复算。
【上游入口与下游输出】固定本机可信采集命令；矩阵复算只读，不执行回执内容。
【线程模型与不变量】每个方向生成只在私有新目录，三进程串行，同一严格编译输入。
【安全修改指南】禁止取消负对照或把交付文件中未经信任的二进制作为采集输入。
"""
import math
import os
import subprocess
import time

from zenith_camera_witness_verify import BUILD, COLD, NATIVE, cold_product
from zenith_cold_audit import claim, same
from zenith_cold_inputs import digest, original, require


CODE = "EO-01"
ROOT = "clean/contact/"
INPUT = "tools/zenith_physics_tests/contact_check.cpp"
BINARY = ROOT + "contact_probe"
TRACE = ROOT + "runs.json"
BUILD_LOG = ROOT + "build.log"
RUNS = tuple(ROOT + f"run-{i}.json" for i in range(3))
COLD_FILES = (BUILD, COLD + "logs/native.json", COLD + "logs/native.out",
              COLD + "logs/native.err", COLD + "compiled/" + NATIVE.output)
# Empty successful compiler streams are still bound as provenance, not numerical witnesses.
EVIDENCE = (BINARY, TRACE, *RUNS, BUILD, COLD + "logs/native.json", COLD + "compiled/" + NATIVE.output)
RAW_EVIDENCE = (*EVIDENCE, BUILD_LOG, COLD + "logs/native.out", COLD + "logs/native.err")
POSITIVES = ("bridge", "translation", "solid_horizontal", "solid_inclined")
FLAGS = ("-std=c++20", "-O3", "-fno-fast-math", "-fno-associative-math", "-ffp-contract=off")


def distances(report, key):
    values = report[key + "_distances_m"]
    require(type(values) is list and len(values) == 360, "truncated directions")
    require(all(type(x) in (int, float) and 0 < x < 1.e6 for x in values), "nonfinite/invalid distance")
    mean = math.fsum(values) / len(values)
    return max(abs(x - mean) / mean for x in values)


def recompute(path):
    require(0 < path.stat().st_size < 512 * 1024, "raw contact log size")
    report = claim(path)
    readings = {key: distances(report, key) for key in (*POSITIVES, "box_limit", "room_float")}
    require(all(readings[key] < 1.e-12 for key in POSITIVES), "directional contact tolerance")
    require(readings["box_limit"] > .08 and readings["room_float"] > 1.e-12, "missing negative controls")
    counts = [report[k] for k in ("stick", "apart", "slip")]
    require(all(type(x) is int and x > 0 for x in counts), "missing cone branches")
    require(sum(counts) == report["seeds"] == 10000, "truncated projection sweep")
    kkt = report["worst_relative_kkt"]
    require(type(kkt) in (int, float) and 0 <= kkt < 1.e-10, "projection KKT")
    return {"directional_max_relative": readings, "branches": counts, "max_relative_kkt": kkt}


def witness_path(context, row):
    file = context.roots["client"] / INPUT
    require(file.is_file() and file.resolve(strict=True) == file, "indirect contact probe source")
    require(digest(file) == row["probe_source_sha256"], "contact probe source drift")


def window(row, expected, prior, seen, label="contact"):
    pid, start, end = (row[key] for key in ("pid", "start_ns", "end_ns"))
    require(all(type(v) is int for v in (pid, start, end, row["exit"])), "unmeasured process")
    require(pid > 0 and pid not in seen and row["exit"] == 0, f"bad {label} process")
    require(0 < start < end and prior <= start, f"{label} clock")
    require(same(row["output"], original(expected)), f"{label} process output drift")
    seen.add(pid)
    return end


def evaluate(context):
    files = {name: context.bound(name) for name in RAW_EVIDENCE}
    native, finished = cold_product(context)
    trace = context.read(TRACE)
    witness_path(context, trace)
    require(trace["cold_receipt"] == context.proof[BUILD], "different cold build")
    require(same(trace["library"], native), "different native contact library")
    require(same(trace["probe"], original(files[BINARY])), "different contact executable")
    seen = set()
    current = window(trace["compilation"], files[BUILD_LOG], finished, seen)
    records = trace["runs"]
    require(type(records) is list and len(records) == len(RUNS), "missing contact runs")
    results = []
    for name, row in zip(RUNS, records, strict=True):
        current = window(row, files[name], current, seen)
        results.append(recompute(files[name]))
    require(all(same(item, results[0]) for item in results), "contact repeats differ")
    for name in RAW_EVIDENCE:
        context.bound(name)
    return {"runs": results, "directions_per_path": 360, "cold_receipt": context.proof[BUILD]}


def run_fixed(command, cwd, env, output, merge=False, label="contact"):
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
    require(process.returncode == 0 and not stderr, f"{label} capture failed")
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
               str(source), str(lib), "-Wl,-rpath,$ORIGIN/../cold/compiled", "-o", "contact_probe"]
    row["compilation"] = run_fixed(command, directory, env, context.base / BUILD_LOG, merge=True)
    row["probe"] = original(context.base / BINARY)
    row["runs"] = [run_fixed([str(context.base / BINARY)], directory, env, context.base / name) for name in RUNS]
    after = original(context.bound(COLD + "compiled/" + NATIVE.output))
    require(same(after, native), "native changed during capture")
    return row
