"""【模块职责】复算 EO-14 的二进制概率吸收链求根；从冻结服务端 JAR 捕获三次原数据。
【上游入口与下游输出】共享原生捕获注册调用 collect；矩阵 evaluate 只读，独立高精度前向求和。
【线程模型与不变量】三次单进程；不使用数据库，不读取证物中的命令。
【安全修改指南】边界按 binary64 精确输入，非法和无法表示的斜率不能冒充通过。
"""
from decimal import Decimal, localcontext
import math
import os
from pathlib import Path
import struct

from zenith_cold_audit import observation, same
from zenith_cold_contact import BUILD, run_fixed, window
from zenith_cold_inputs import original, require
from zenith_cold_plan import plan
from zenith_cold_run import resolve


ROOT = "clean/prd/"
TRACE = ROOT + "runs.json"
DRIVER = "tools/ZenithPrdRoots.java"
COMPILE = ROOT + "compile.log"
CLASS = ROOT + "ZenithPrdRoots.class"
RUNNERS = (101, 307, 719)
RUNS = tuple(ROOT + f"roots-{seed}.tsv" for seed in RUNNERS)
SERVER = next(step for step in plan() if step.label == "server")
JAR = "clean/cold/compiled/" + SERVER.output
SERVER_LOG = "clean/cold/logs/server"
COLD_FILES = (BUILD, JAR, SERVER_LOG + ".json", SERVER_LOG + ".out", SERVER_LOG + ".err")
EVIDENCE = (BUILD, JAR, SERVER_LOG + ".json", TRACE, CLASS, *RUNS)
RAW_EVIDENCE = tuple(dict.fromkeys((*COLD_FILES, *EVIDENCE, COMPILE)))
LIMIT = Decimal("1e-14")
CAPS = (1, 2, 2, 2, 2, 2, 2, 3, 4, 4, 5, 7, 10, 13, 18)
TARGETS = (1., .96, .92, .88, .84, .80, .75, .55, .46, .38, .30, .22, .15, .11, .08)


def server_product(ctx):
    build = ctx.read(BUILD)
    require(same(build["source"], ctx.source), "wrong PRD source")
    observed = ctx.read(SERVER_LOG + ".json")
    observation(observed, SERVER, 0, set())
    require(same(observed, build["steps"]["server"]), "different server build step")
    for suffix, field in (("out", "stdout"), ("err", "stderr")):
        require(same(original(ctx.bound(SERVER_LOG + "." + suffix)), observed[field]), "server log drift")
    jar = original(ctx.bound(JAR))
    require(same(jar, observed["product"]), "wrong server jar")
    return jar, observed["end_ns"]


def minimum(cap):
    p = 1.0 / cap
    if Decimal(p) * cap < 1:
        p = math.nextafter(p, 1.)
    return p


def generated(seed, i):
    offset = (seed * 65537 + i * 31337) & 0xfffff
    cap = 2 + offset % 47
    lower = minimum(cap)
    modes = (lower, math.nextafter(lower, 1.), math.nextafter(lower, 0.), math.nextafter(1., 0.))
    if i % 5 < len(modes):
        return cap, modes[i % 5]
    return cap, lower + (1. - lower) * (offset / (1 << 20))


def vectors(seed):
    yield from zip(CAPS, TARGETS, strict=True)
    for i in range(10000):
        yield generated(seed, i)
    for cap in (200, 1000, 2048, 10000):
        p = minimum(cap)
        yield cap, p
        yield cap, math.nextafter(p, 1.)
        yield cap, math.nextafter(p, 0.)
    yield 10000, .00013
    yield 1000, 0.
    yield 1, 1.


def error(cap, p, slope):
    constant = Decimal(slope)
    survival = total = Decimal(1)
    for i in range(1, cap):
        survival *= max(0, 1 - i * constant)
        total += survival
        if not survival:
            break
    return total - 1 / Decimal(p)


def unrepresentable(cap, p):
    left = 0
    right = struct.unpack(">Q", struct.pack(">d", 1.))[0]
    while right - left > 1:
        center = (right + left) // 2
        slope = struct.unpack(">d", struct.pack(">Q", center))[0]
        if error(cap, p, slope) > 0:
            left = center
        else:
            right = center
    low = struct.unpack(">d", struct.pack(">Q", left))[0]
    high = struct.unpack(">d", struct.pack(">Q", right))[0]
    return error(cap, p, low) >= LIMIT and error(cap, p, high) <= -LIMIT


def raw_row(stream, expected):
    cap, probability, outcome, nanoseconds = stream.readline(120).split()
    cap, probability, elapsed = int(cap), float.fromhex(probability), int(nanoseconds)
    require((cap, probability) == expected and elapsed >= 0, "different PRD case")
    affordable = Decimal(probability) * cap >= 1 and probability > 0
    if outcome == "impossible":
        require(not affordable, "feasible target refused as impossible")
        return Decimal(0), 0, 1, 0, elapsed
    if outcome == "uncertifiable":
        require(expected == (10000, .00013) and unrepresentable(cap, probability), "lost feasible precision")
        return Decimal(0), 0, 0, 1, elapsed
    slope = float.fromhex(outcome)
    require(affordable and 0 <= slope <= 1, "inadmissible slope")
    residual = abs(error(cap, probability, slope))
    require(residual < LIMIT, "PRD expectation residual")
    return residual, 1, 0, 0, elapsed


def recompute(path, seed, pid):
    require(0 < path.stat().st_size < 1000000, "PRD raw file length")
    max_residual, solved, impossible, lattice, nanos = Decimal(0), 0, 0, 0, []
    with localcontext() as precision, path.open(encoding="ascii") as stream:
        precision.prec = 80
        require(stream.readline(120).strip() == f"eo14 {pid} {seed}", "wrong PRD PID/seed")
        for case in vectors(seed):
            residual, success, rejected, spacing, elapsed = raw_row(stream, case)
            max_residual = max(max_residual, residual)
            solved += success
            impossible += rejected
            lattice += spacing
            nanos.append(elapsed)
        require(stream.read(1) == "", "trailing PRD rows")
    require(impossible > 0 and lattice == 1, "missing PRD controls")
    return dict(max_residual=float(max_residual), solved=solved, impossible=impossible,
                unrepresentable=lattice, median_ns=sorted(nanos)[len(nanos) // 2])


def evaluate(ctx):
    for name in RAW_EVIDENCE:
        ctx.bound(name)
    jar, earlier = server_product(ctx)
    trace = ctx.read(TRACE)
    require(trace["cold"] == ctx.proof[BUILD] and same(jar, trace["jar"]), "wrong PRD cold build")
    require(same(original(ctx.roots["server"] / DRIVER), trace["driver"]), "wrong PRD capture source")
    require(same(original(ctx.bound(CLASS)), trace["class"]), "wrong PRD driver class")
    seen = set()
    earlier = window(trace["compilation"], ctx.bound(COMPILE), earlier, seen)
    require(len(trace["runs"]) == len(RUNS), "missing PRD runs")
    results = []
    for seed, name, row in zip(RUNNERS, RUNS, trace["runs"], strict=True):
        path = ctx.bound(name)
        earlier = window(row, path, earlier, seen)
        results.append(recompute(path, seed, row["pid"]))
    return {"precision": 80, "runs": results, "cold_receipt": ctx.proof[BUILD]}


def collect(ctx, unused):
    jar, _ = server_product(ctx)
    build = ctx.read(BUILD)
    java = resolve("java").resolve(strict=True)
    javac = resolve("javac").resolve(strict=True)
    for key, path in (("java", java), ("javac", javac)):
        require(same(original(path), build["compilers"][key]), "wrong PRD Java toolchain")
    directory = ctx.base / ROOT
    directory.mkdir()
    source = ctx.roots["server"] / DRIVER
    library = ctx.bound(JAR)
    env = {"LC_ALL": "C", "PATH": "/usr/bin:/bin", "TMPDIR": str(directory)}
    flags = ("-J-Xmx256m", "--release", "21", "-encoding", "UTF-8")
    compile_args = [str(javac), *flags, "-cp", str(library), "-d", ".", str(source)]
    compilation = run_fixed(compile_args, directory, env, ctx.base / COMPILE, merge=True)
    classpath = os.pathsep.join((str(directory), str(library)))
    command = [str(java), "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2", "-cp", classpath, "ZenithPrdRoots"]
    runs = [run_fixed([*command, str(seed)], directory, env, ctx.base / name)
            for seed, name in zip(RUNNERS, RUNS, strict=True)]
    return {"cold": ctx.proof[BUILD], "jar": jar, "driver": original(source),
            "class": original(ctx.base / CLASS), "compilation": compilation, "runs": runs}


def capture_window(ctx, outer):
    runs = ctx.read(TRACE)["runs"]
    require(len(runs) == len(RUNS) and outer["pid"] == runs[0]["pid"], "wrong PRD leader")
    require(outer["start_ns"] <= runs[0]["start_ns"] and runs[-1]["end_ns"] <= outer["end_ns"],
            "PRD capture outside observation")
