"""【模块职责】绑定同一次冷构建的四套双人练习时间轴，复算 EO-15/GV-30。
【上游入口与下游输出】只读判定读取固定试验输入、构建回执和十二个 DUL1 记录。
【线程模型与不变量】采集器顺序启动子进程，判定器不执行证物、回执或命令。
【安全修改指南】此证据不覆盖 TCP、Windows、原版 PvP 或其他 Ultra 算子。
"""
from itertools import product
import json
import os
from pathlib import Path
import shutil
import subprocess
import time

from zenith_camera_witness_verify import cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import COLD_FILES as NATIVE_FILES
from zenith_cold_duel_gv30 import input_alignment
from zenith_cold_duel_parity import FLAGS, MODES, PINNED, SIZE, frame_parity, scan_frames, scan_inputs
from zenith_cold_inputs import digest, original, require

ROOT = "physics/duel-bound/"
TRACE = ROOT + "trace.json"
INPUT = ROOT + "input.bin"
FULL_INPUT = ROOT + "full-input.bin"
FULL_SHA = "5af5724e7086f376f436eabc98cff55f73313b8a71e610c1206a1d7aecf44c7b"
FULL_FRAMES = 21000 * SIZE
ROOM = ROOT + "room"
JAVA_CLASS = ROOT + "classes/org/jfzr/pvp/arena/DuelReplay.class"
TAGS = tuple(f"{mode}-{trial}" for trial, mode in product(range(1, 4), MODES))
BUILD = "clean/build.json"
INDEX = "clean/requirements.json"
LIB = "clean/cold/compiled/libkritika_physics_next.so"
JAR = "clean/cold/compiled/classes/server.jar"
SERVER = "clean/cold/logs/server"
COLD_FILES = (*NATIVE_FILES, JAR, *(SERVER + suffix for suffix in (".json", ".out", ".err")))
EVIDENCE = (INDEX, BUILD, LIB, JAR, SERVER + ".json", INPUT, FULL_INPUT, TRACE, ROOM, JAVA_CLASS,
            *(ROOT + tag + suffix for tag, suffix in product(TAGS, (".frames", ".ns"))))
RAW_EVIDENCE = tuple(dict.fromkeys((*EVIDENCE, *COLD_FILES)))
CPP = "tools/zenith_physics_tests/arena_check.cpp"
JAVA = "server-source/src/test/java/org/jfzr/pvp/arena/DuelReplay.java"
MAIN = "org.jfzr.pvp.arena.DuelReplay"
CODES = ("EO-15", "GV-30")
TOOLS = ("g++", "javac", "java")
NATIVE_FLAGS = ("-std=c++20", "-O3", "-Wall", "-Wextra", "-Werror", *FLAGS)


def challenge(context):
    index = authentic(context.read(INDEX))
    return normalized({"purpose": "zenith-duel-four-backends-v1", "source": context.source,
                       "cold": context.proof[BUILD], "contracts": {code: index[code]["sha256"] for code in CODES}})


def products(context):
    native, native_end = cold_product(context)
    build = context.read(BUILD)
    step = context.read(SERVER + ".json")
    require(same(step, build["steps"]["server"]) and step["exit"] == 0, "unrelated cold Java build")
    for suffix, key in ((".out", "stdout"), (".err", "stderr")):
        require(same(original(context.bound(SERVER + suffix)), step[key]), "cold Java log drift")
    jar = original(context.bound(JAR))
    require(same(jar, step["product"]) and jar["size"] > 0, "different cold Java archive")
    return {"native": native, "jar": jar}, max(native_end, step["end_ns"])


def sources(context):
    return {"client": original(context.roots["client"] / CPP), "server": original(context.roots["server"] / JAVA)}


def tool_info(context, tools):
    actual = {name: original(path) for name, path in tools.items()}
    require(same(actual, {name: context.read(BUILD)["compilers"][name] for name in TOOLS}),
            "tool not from selected cold build")
    return actual


def commands(origin):
    directory = Path(origin["directory"])
    client = Path(origin["client"])
    server = Path(origin["server"])
    base = directory.parent.parent
    tools = origin["tools"]
    lib = base / LIB
    jar = base / JAR
    classes = directory / "classes"
    cpp = [tools["g++"], *NATIVE_FLAGS, "-I", str(client / "engine_physics_next"), str(client / CPP),
           "-L", str(lib.parent), "-lkritika_physics_next",
           "-Wl,-rpath,$ORIGIN/../../clean/cold/compiled", "-o", "room"]
    java = [tools["javac"], "-J-Xms256m", "-J-Xmx768m", "-J-XX:-UsePerfData",
            "-J-XX:ActiveProcessorCount=2", "-J-Djava.io.tmpdir=" + str(directory),
            "--release", "21", "-Xlint:all", "-Werror", "-encoding", "UTF-8",
            "-cp", str(jar), "-d", str(classes), str(server / JAVA)]
    return cpp, java


def invocation(origin, tag):
    mode = tag.split("-", 1)[0]
    if mode == "java":
        directory = Path(origin["directory"])
        jar = directory.parent.parent / JAR
        prefix = [origin["tools"]["java"], "-Xms256m", "-Xmx768m", "-XX:-UsePerfData",
                  "-XX:ActiveProcessorCount=2", "-Djava.io.tmpdir=" + str(directory),
                  "-cp", os.pathsep.join(("classes", str(jar))), MAIN]
        return [*prefix, "full-input.bin", tag + ".frames", tag + ".ns"]
    return ["./room", "full-input.bin", tag + ".frames", tag + ".ns", str(MODES.index(mode))]


def run(argv, cwd):
    env = {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(cwd)}
    start = time.monotonic_ns()
    with subprocess.Popen(argv, cwd=cwd, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as child:
        try:
            output, errors = child.communicate(timeout=90)
        except subprocess.TimeoutExpired:
            child.kill()
            child.communicate()
            raise
        end = time.monotonic_ns()
        require(child.returncode == 0, f"replay/build failed: {errors[:2048]!r}")
        return {"argv": argv, "pid": child.pid, "start_ns": start, "end_ns": end,
                "exit": child.returncode, "stdout": output.decode(), "stderr": errors.decode()}


def checked_input(path):
    require(path.stat().st_size == 8016, "wrong duel fixture size")
    require(digest(path) == PINNED["trace-input.bin"], "unexpected trusted duel fixture")
    raw = path.read_bytes()
    scan_inputs(raw)
    return raw


def full_input(path):
    require(path.stat().st_size == 7128016 and digest(path) == FULL_SHA, "wrong full practice script")
    with path.open("rb") as reader:
        prefix = reader.read(8016)
    scan_inputs(prefix)
    return prefix


def capture_replay(origin, directory, tag):
    row = run(invocation(origin, tag), directory)
    target = directory / (tag + ".frames")
    require(target.stat().st_size == FULL_FRAMES, "incomplete replay fixture sequence")
    with target.open("r+b") as handle:
        handle.truncate(1000 * SIZE)
    return row


def collect(context, compiler, java, input_path):
    """Collect only against a trusted local cold build, never against supplied receipts."""
    pair, finish = products(context)
    require(time.monotonic_ns() >= finish, "different monotonic clock")
    directory = context.base / ROOT
    require(directory.parent.resolve(strict=True) == directory.parent, "indirect witness parent")
    directory.mkdir()
    tools = {"g++": compiler.resolve(strict=True), "java": java.resolve(strict=True),
             "javac": (java.resolve(strict=True).parent / "javac").resolve(strict=True)}
    tool_hashes = tool_info(context, tools)
    origin = {"directory": str(directory), "client": str(context.roots["client"]),
              "server": str(context.roots["server"]), "tools": {name: str(path) for name, path in tools.items()}}
    (context.base / INPUT).write_bytes(full_input(input_path))
    shutil.copyfile(input_path, context.base / FULL_INPUT)
    full_input(context.base / FULL_INPUT)
    pre = sources(context)
    build = [run(command, directory) for command in commands(origin)]
    runs = [capture_replay(origin, directory, tag) for tag in TAGS]
    require(same(pair, products(context)[0]) and same(pre, sources(context)), "capture source changed")
    row = {"challenge": challenge(context), "sources": pre, "products": pair, "origin": origin,
           "tools": tool_hashes, "build": build, "runs": runs,
           "room": original(context.base / ROOM), "class": original(context.base / JAVA_CLASS)}
    (context.base / TRACE).write_text(json.dumps(row, sort_keys=True, indent=2) + "\n")
    return row


def window(row, argv, finish, seen):
    pid, start, end = (row[key] for key in ("pid", "start_ns", "end_ns"))
    require(all(type(value) is int for value in (pid, start, end, row["exit"])), "unmeasured duel process")
    require(0 < finish <= start < end and pid > 0 and pid not in seen, "invalid duel process window")
    require(row["exit"] == 0 and row["argv"] == argv, "wrong duel invocation")
    require(row["stdout"] == "" and row["stderr"] == "", "unexpected duel diagnostic")
    seen.add(pid)
    return end


def build_window(trace, context, pair, finish, seen):
    require(trace["challenge"] == challenge(context), "stale duel build or clause")
    require(same(trace["sources"], sources(context)), "wrong cold duel source")
    require(same(trace["products"], pair), "wrong cold duel provenance")
    for name in TOOLS:
        require(same(trace["tools"][name], context.read(BUILD)["compilers"][name]), "wrong duel tool hash")
    require(same(trace["room"], original(context.bound(ROOM))), "wrong cold replay executable")
    require(same(trace["class"], original(context.bound(JAVA_CLASS))), "wrong cold Java adapter")
    for command, row in zip(commands(trace["origin"]), trace["build"], strict=True):
        finish = window(row, command, finish, seen)
    return finish


def replay_window(trace, context, finish, seen, source):
    owners = scan_inputs(source)
    first = context.bound(ROOT + TAGS[0] + ".frames").read_bytes()
    _, coverage = scan_frames(first, owners)
    for tag, row in zip(TAGS, trace["runs"], strict=True):
        finish = window(row, invocation(trace["origin"], tag), finish, seen)
        timings = context.bound(ROOT + tag + ".ns")
        require(0 < timings.stat().st_size < 32000, "oversized duel timing record")
        pid, *steps = map(int, timings.read_text().split())
        require(pid == row["pid"] and len(steps) == 1000 and min(steps) > 0, "wrong per-replay timing")
        frame = context.bound(ROOT + tag + ".frames")
        require(frame.stat().st_size == 1000 * SIZE, "wrong duel frame count")
        raw = frame.read_bytes()
        frame_parity(first, raw)
        require(input_alignment(raw, source) == 1000, "missing consumed duel input")
    return coverage


def evaluate(context, code="EO-15"):
    require(code in CODES, "invalid duel clause")
    pair, finish = products(context)
    trace = context.read(TRACE)
    seen = set()
    finish = build_window(trace, context, pair, finish, seen)
    source = checked_input(context.bound(INPUT))
    require(full_input(context.bound(FULL_INPUT)) == source, "different duel fixture prefix")
    coverage = replay_window(trace, context, finish, seen, source)
    for name in RAW_EVIDENCE:
        context.bound(name)
    scope = "Linux offline shared duel practice; not TCP, game PvP or entire Ultra"
    return {"frames": 1000, "processes": 12, "backends": list(MODES), "counts": coverage,
            "sha256": digest(context.bound(ROOT + TAGS[0] + ".frames")), "input_words_verified": 24000,
            "snapshot_bytes": SIZE, "scope": scope}


def capture_window(context, row):
    trace = context.read(TRACE)
    first = trace["build"][0]
    latest = trace["runs"][-1]
    require(row["pid"] == first["pid"], "foreign duel window PID")
    require(row["start_ns"] <= first["start_ns"] < latest["end_ns"] <= row["end_ns"],
            "duel children escaped clause window")
