"""【模块职责】把 EO-12 绑定到当轮冷编陪练程序、独立 JVM 原始行与数值重算。
【上游入口与下游输出】固定源、JDK、条款和各批挑战，采集 PracticeSeason --adaptive，输出只读证据。
【线程模型与不变量】依序启动独立进程，判定器不执行证物。
【安全修改指南】仅 Linux 本地陪练数值验收，不声称原版 Boss 调度、联网实战或 GV-69。
"""
from decimal import localcontext
from pathlib import Path
import os
import subprocess
from time import monotonic_ns

from zenith_camera_witness_verify import normalized
from zenith_cold_book import authentic
from zenith_cold_duel_bound import BUILD, COLD_FILES, INDEX, JAR, SERVER, products
from zenith_cold_inputs import checked_file, digest, original, require
from zenith_cold_run import write
from zenith_fisher_math import numeric, room

CODE = "EO-12"
ROOT = "clean/fisher-practice/"
TRACE = ROOT + "trace.json"
PKG = "org/jfzr/pvp/arena/"
MAIN = "org.jfzr.pvp.arena."
ADAPTER = "FisherPolicyEdgeRegression"
CLASS = ROOT + "classes/" + PKG + ADAPTER + ".class"
MAIN_SOURCE = "server-source/src/main/java/" + PKG
ADAPTER_SOURCE = "server-source/src/test/java/" + PKG + ADAPTER + ".java"
PINS = {
    MAIN_SOURCE + "FisherPolicy.java": "6553f5d2947edc868b46324fe181562b30f62c660651517447fb684c76d2cd33",
    MAIN_SOURCE + "PracticeSeason.java": "ce0cf523ca60833f61dd773350fd1271e55133b9c3e5f0ae57697cdaaf778ec3",
    MAIN_SOURCE + "AdaptivePractice.java": "09694930cc874064f7ed7133d632fa3dd1e0f30f9948fd3ac3f93ba911c22166",
    MAIN_SOURCE + "DuelTimeline.java": "41e419e4f0bfd5500f5cb62d4458600d13a5b57ee3c6d77751467548233a71a7",
    MAIN_SOURCE + "DuelFrame.java": "2a3850130321a0b476ad7f494639f9e8a88dcce0421fdd4739b023404c6f67ec",
    ADAPTER_SOURCE: "a792f7a8c5acd74df2ab3d6a60987d6b15f6bf88bf757d9b026c5e773f91eddd",
}
SLOTS = (0, 1, 2)
KINDS = ("input.txt", "kernel.tsv", "practice.log")
EVIDENCE = (BUILD, INDEX, JAR, SERVER + ".json", TRACE, CLASS,
            *(ROOT + f"{slot}-{kind}" for slot in SLOTS for kind in KINDS))
RAW_EVIDENCE = tuple(dict.fromkeys((*COLD_FILES, *EVIDENCE)))
OPTIONS = ("-Xms256m", "-Xmx768m", "-XX:-UsePerfData", "-XX:ActiveProcessorCount=2")


def source_pins(context):
    result = {name: digest(checked_file(context.roots["server"], name)) for name in PINS}
    require(result == PINS, "unknown Fisher implementation or test adapter")
    return result


def origin(context):
    pins = source_pins(context)
    pair, finished = products(context)
    index = authentic(context.read(INDEX))
    meta = {"scope": "fisher-local-practice-v1", "source": context.source,
            "cold": context.proof[BUILD], "contract": index[CODE]["sha256"], "pins": pins, "jar": pair["jar"]}
    return meta, normalized(meta), finished


def design(key, slot):
    picker = int(key[slot * 16:(slot + 1) * 16], 16)
    seed = picker & ((1 << 63) - 1)
    input_lane = slot if key[48] in "02468ace" else (2 - slot)
    idle = {0, 3 + picker % 3, 7 + (picker // 3) % 3}
    word = [8, 0, 4][input_lane] | 32
    rounds = [[0] * 48 for _ in range(12)]
    for index, row in enumerate(rounds):
        if index not in idle:
            row[0] = word
    blob = ("\n".join(" ".join(map(str, row)) for row in rounds) + "\n").encode("ascii")
    return seed, rounds, blob


def compiler_command(javac, src, jar):
    return [javac, "-J-Xms256m", "-J-Xmx768m", "--release", "21", "-Xlint:all", "-Werror", "-encoding",
            "UTF-8", "-cp", jar, "-d", "classes", src]


def runner_command(java, jar, kind, seed):
    if kind == "kernel.tsv":
        return [java, *OPTIONS, "-cp", os.pathsep.join(("classes", jar)), MAIN + ADAPTER, str(seed)]
    return [java, *OPTIONS, "-cp", jar, MAIN + "PracticeSeason", "--adaptive", str(seed), "12"]


def capture_process(argv, cwd, input_bytes=None):
    env = {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(cwd)}
    start = monotonic_ns()
    with subprocess.Popen(argv, cwd=cwd, env=env, stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE) as proc:
        try:
            out, err = proc.communicate(input_bytes, timeout=30)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.communicate()
            raise
        end = monotonic_ns()
        require(proc.returncode == 0 and not err and len(out) <= 262144, "Fisher process failed")
        return {"argv": argv, "pid": proc.pid, "start_ns": start, "end_ns": end, "exit": proc.returncode}, out


def collect(context, java):
    """Recompute against a trusted local cold build and a new private evidence directory."""
    meta, key, finish = origin(context)
    require(monotonic_ns() >= finish, "different Fisher capture clock")
    folder = context.base / ROOT
    require(folder.parent.resolve(strict=True) == folder.parent, "indirect Fisher capture parent")
    folder.mkdir(mode=0o700)
    tool = java.resolve(strict=True)
    route = {"java": str(tool), "javac": str(tool.parent / "javac"),
             "src": str(context.roots["server"] / ADAPTER_SOURCE), "jar": str(context.bound(JAR))}
    both = {name: original(Path(route[name])) for name in ("java", "javac")}
    compilers = context.read(BUILD)["compilers"]
    require(all(value == compilers[name] for name, value in both.items()), "wrong Fisher JDK")
    build, log = capture_process(compiler_command(route["javac"], route["src"], route["jar"]), folder)
    require(not log, "unexpected Fisher compiler output")
    rows = capture_runs(folder, route, key)
    require(origin(context) == (meta, key, finish), "Fisher capture source drift")
    trace = {"origin": meta, "challenge": key, "route": route, "tools": both,
             "compiled": original(context.base / CLASS), "build": build, "runs": rows}
    write(context.base / TRACE, trace)
    return trace


def capture_runs(folder, route, key):
    rows = []
    for slot in SLOTS:
        seed, _, blob = design(key, slot)
        (folder / f"{slot}-input.txt").write_bytes(blob)
        for kind in ("kernel.tsv", "practice.log"):
            command = runner_command(route["java"], route["jar"], kind, seed)
            stdin = blob if kind == "practice.log" else None
            process, raw = capture_process(command, folder, stdin)
            path = folder / f"{slot}-{kind}"
            path.write_bytes(raw)
            rows.append({"slot": slot, "kind": kind, "output": original(path), **process})
    return rows


def process(row, argv, after, pids):
    pid, begin, end = (row[name] for name in ("pid", "start_ns", "end_ns"))
    require(all(type(value) is int for value in (pid, begin, end, row["exit"])), "Fisher process time")
    require(pid > 0 and pid not in pids and 0 < after <= begin < end, "Fisher process window")
    require(row["argv"] == argv and row["exit"] == 0, "wrong Fisher invocation")
    pids.add(pid)
    return end


def trusted_route(context, trace):
    route = trace["route"]
    src = Path(route["src"])
    jar = Path(route["jar"])
    require(src.is_absolute() and jar.is_absolute(), "relative Fisher command input")
    require(str(src).endswith("/" + ADAPTER_SOURCE) and str(jar).endswith("/" + JAR), "wrong Fisher command input")
    java, javac = Path(route["java"]), Path(route["javac"])
    require(java.is_absolute() and javac.parent == java.parent, "inconsistent Fisher command JDK")
    require(java.name == "java" and javac.name == "javac", "wrong Fisher command JDK")
    for name in ("java", "javac"):
        require(trace["tools"][name] == context.read(BUILD)["compilers"][name], "foreign Fisher tool")
    require(trace["compiled"] == original(context.bound(CLASS)), "different Fisher adapter class")
    return route


def authority_read(context, run, route, specification):
    slot, kind, seed = specification
    raw = context.bound(ROOT + f"{slot}-{kind}")
    require(run["kind"] == kind and run["slot"] == slot and 0 < raw.stat().st_size <= 262144,
            "wrong Fisher stdout size or slot")
    require(run["output"] == original(raw), "foreign Fisher stdout")
    command = runner_command(route["java"], route["jar"], kind, seed)
    return raw, command


def evidence_read(context, trace, key, route, after, seen):
    runs = iter(trace["runs"])
    outputs = []
    for slot in SLOTS:
        seed, inputs, blob = design(key, slot)
        tape = context.bound(ROOT + f"{slot}-input.txt")
        require(tape.stat().st_size == len(blob) and tape.read_bytes() == blob, "wrong challenged Fisher input")
        first = next(runs)
        raw, command = authority_read(context, first, route, (slot, "kernel.tsv", seed))
        after = process(first, command, after, seen)
        algebra = numeric(raw, seed)
        require(algebra["pid"] == first["pid"], "kernel output from another process")
        next_row = next(runs)
        raw, command = authority_read(context, next_row, route, (slot, "practice.log", seed))
        after = process(next_row, command, after, seen)
        applied, _ = room(raw, inputs, seed)
        outputs.append({"seed": seed, "kernel": algebra, "practice": applied})
    require(next(runs, None) is None, "more than six Fisher observations")
    return outputs


def evaluate(context):
    require(__debug__, "Fisher verification requires unoptimized independent assertions")
    meta, key, finished = origin(context)
    require(len({design(key, slot)[0] for slot in SLOTS}) == 3, "duplicate Fisher seed")
    trace = context.read(TRACE)
    require(trace["origin"] == meta and trace["challenge"] == key, "stale Fisher source/build or challenge")
    require(len(trace["runs"]) == 6, "need six distinct JVM observations")
    route = trusted_route(context, trace)
    seen = set()
    argv = compiler_command(route["javac"], route["src"], route["jar"])
    after = process(trace["build"], argv, finished, seen)
    with localcontext() as arithmetic:
        arithmetic.prec = 60
        try:
            results = evidence_read(context, trace, key, route, after, seen)
        except (ArithmeticError, AssertionError, StopIteration) as error:
            raise ValueError("Fisher independent numerical or timeline checks failed") from error
    for name in RAW_EVIDENCE:
        context.bound(name)
    scope = "cold local production practice only, no live Boss or GV-69"
    return {"challenge": key, "runs": results, "scope": scope}


def capture_window(context, row):
    trace = context.read(TRACE)
    first = trace["build"]
    end = trace["runs"][-1]
    require(row["pid"] == first["pid"] and row["start_ns"] <= first["start_ns"], "wrong Fisher clause start")
    require(first["start_ns"] < end["end_ns"] <= row["end_ns"], "Fisher process escaped clause window")
