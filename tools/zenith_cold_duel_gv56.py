"""【模块职责】只读复算本机真实双席练习的九帧命中窗口和历史闪避。
【上游入口与下游输出】冷矩阵提供独立 Java 与 KPU 的 DUL1 批次，核验输入和逐帧几何。
【线程模型与不变量】固定 10 个正反条件，三轮互独立，不执行任何证物或第三方代码。
【安全修改指南】不接线上活动/网络/账号，不将普通练习证据推及原版 PvP 或物理机。
"""
from itertools import product
from pathlib import Path
import math
import struct

from zenith_camera_witness_verify import cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import COLD_FILES as NATIVE_FILES, window
from zenith_cold_inputs import original, require

CODE = "GV-56"
CAPTURE_PIN = "556b0790ddff2e65b35a0f54ab9b79040a90400339930c132fc18b683a734db8"
JAVA_PIN = "cc2a75363fbc5a5d52944f1e5df6d7a34c03b8eee52d2ecd7c2902911f483529"
ROOT = "clean/duel-gv56/"
INDEX = "clean/requirements.json"
TRACE = ROOT + "runs.json"
CAPTURE = ROOT + "capture.py"
JAVA = ROOT + "DuelWindowProbe.java"
RUNS = tuple(ROOT + f"run-{index}.json" for index in range(3))
SERVER_JAR = "clean/cold/compiled/classes/server.jar"
SERVER_LOG = "clean/cold/logs/server"
COLD_FILES = (*NATIVE_FILES, SERVER_JAR, *(SERVER_LOG + tail for tail in (".json", ".out", ".err")))
EVIDENCE = (*RUNS, INDEX, TRACE, CAPTURE, JAVA, SERVER_JAR, SERVER_LOG + ".json",
            NATIVE_FILES[0], NATIVE_FILES[1], NATIVE_FILES[-1])
RAW_EVIDENCE = (*EVIDENCE, SERVER_LOG + ".out", SERVER_LOG + ".err", *NATIVE_FILES[2:4])
TAPES = (("now", 21, 0), ("short", 21, 299), ("window9", 21, 300),
         ("dodge9", 21, 300), ("window10", 22, 334))
JAVA_FILES = ("DuelTimeline", "DuelMotion", "DuelFrame")
CLIENT_FILES = ("engine_physics_next/zenith_arena.cpp", "tools/zenith_physics.py", "tools/zenith_physics_duel.py")


def challenge_for(context):
    return normalized({"purpose": "zenith-gv56-local-window-v1", "source": context.source,
                       "cold": context.proof[NATIVE_FILES[0]],
                       "contract": authentic(context.read(INDEX))[CODE]["sha256"]})


def tape(seat, name, end, rtt):
    rows = []
    for tick in range(1, end + 1):
        moving = 2 if seat else 1
        if tick == 16:
            moving = 32 if name == "dodge9" else 0
        attack = ((rtt << 8) | 16) if tick == end else 0
        rows.append([moving, attack] if seat else [attack, moving])
    return rows


def state(packet, tick, words):
    require(isinstance(packet, str) and len(packet) == 608, "truncated DUL1 data")
    raw = bytes.fromhex(packet)
    signature, at, *counts = struct.unpack_from("<4sQ9I", raw)
    require(signature == b"DUL1" and at == tick, "wrong DUL1 tick")
    actors = [struct.unpack_from("<Q6d18I", raw, offset) for offset in (48, 176)]
    for slot, actor in enumerate(actors):
        require(actor[0] == 101 + slot and actor[-1] == words[slot], "wrong consumed arena word")
        require(all(math.isfinite(value) for value in actor[1:7]), "nonfinite position")
    return counts, actors


def vector(row, seat):
    actors = row[1]
    defender, attacker = actors[1 - seat], actors[seat]
    return tuple(defender[index] - attacker[index] for index in (1, 2, 3))


def overlap(start, end):
    require(start[1:] == (0., 0.) and end[1:] == (0., 0.), "unexpected fixture lateral or vertical drift")
    lo, hi = sorted((start[0], end[0]))
    near = 0. if lo <= 0 <= hi else min(abs(lo), abs(hi))
    return near <= 1.8


def look_back(decoded, seat, end, limit):
    history = decoded[end - limit:end + 1]
    shapes = [vector(frame, seat) for frame in history]
    touching = overlap(shapes[0], shapes[0])
    for earlier, later in zip(shapes[:-1], shapes[1:], strict=True):
        touching |= overlap(earlier, later)
    protection = any(frame[1][1 - seat][10] > 0 for frame in history)
    return touching, protection


def check_case(case, seat, spec):
    name, end, rtt = spec
    expected = tape(seat, name, end, rtt)
    require(case["seat"] == seat and case["case"] == name and case["trace"] == expected, "wrong moving fixture")
    require(case["java"] == case["native"] and len(case["java"]) == end + 1, "Java/native DUL1 parity failure")
    decoded = [state(packet, at, command) for at, (packet, command)
               in enumerate(zip(case["java"], [[0, 0], *expected], strict=True))]
    near = abs(vector(decoded[12], seat)[0])
    far = abs(vector(decoded[13], seat)[0])
    require(abs(near - 1.7581039132486964) < 1e-12 and abs(far - 1.8235366393212877) < 1e-12,
            "no genuine moving target crossed reach")
    counts, (left, right) = decoded[-1]
    actors = (left, right)
    attacker, defender = actors[seat], actors[1 - seat]
    chosen = min(9, rtt * 60 // 2000)
    require(attacker[23] == chosen and defender[10] == 0, "wrong lag limit or dodge active now")
    touched, guarded = look_back(decoded, seat, end, chosen)
    require(touched == (name in ("window9", "dodge9")) and guarded == (name == "dodge9"),
            "independent historical hit/evade expectation drift")
    score = int(touched and not guarded)
    evade = int(touched and guarded)
    require(counts[2:5] == [1, score, evade] and defender[7] == 10000 - 600 * score,
            "native combat outcome mismatches independent window")
    require(bool(defender[22] & 4) == bool(evade), "missing authoritative evade event")
    if name == "window10":
        beyond, _ = look_back(decoded, seat, end, 10)
        require(beyond and not touched, "tenth-old sample was not discriminating")
    return {"seat": seat, "case": name, "eligible": touched, "evade": evade, "damage": 600 * score,
            "lag_ticks": chosen, "present_distance": abs(vector(decoded[-1], seat)[0])}


def recompute(document, challenge, native, jar, pid):
    require(document["challenge"] == challenge and document["pid"] == pid, "wrong GV56 challenge or capture PID")
    require(document["nativeSha"] == native["sha256"] and document["jarSha"] == jar["sha256"], "wrong duel binary")
    require(type(document["javaPid"]) is int and document["javaPid"] > 0, "missing independent JVM")
    pairs = tuple(product((0, 1), TAPES))
    require(len(document["cases"]) == len(pairs), "missing local duel cases")
    return [check_case(row, seat, spec) for row, (seat, spec) in zip(document["cases"], pairs, strict=True)]


def model(roots):
    prefix = "server-source/src/main/java/org/jfzr/pvp/arena/"
    scopes = {"server": tuple(prefix + name + ".java" for name in JAVA_FILES), "client": CLIENT_FILES}
    return {side: {name: original(roots[side] / name) for name in names} for side, names in scopes.items()}


def server_product(context):
    shown = context.read(SERVER_LOG + ".json")
    expected = context.read(NATIVE_FILES[0])["steps"]["server"]
    require(same(shown, expected) and shown["exit"] == 0, "unrelated server JAR")
    for ext, name in ((".out", "stdout"), (".err", "stderr")):
        require(same(shown[name], original(context.bound(SERVER_LOG + ext))), "server compiler output drift")
    jar = original(context.bound(SERVER_JAR))
    require(same(jar, shown["product"]), "wrong cold Java arena JAR")
    return jar, shown["end_ns"]


def evaluate(context):
    native, native_end = cold_product(context)
    jar, java_end = server_product(context)
    prior = max(native_end, java_end)
    challenge = challenge_for(context)
    trace = context.read(TRACE)
    require(trace["challenge"] == challenge and same(trace["sources"], model(context.roots)), "GV56 source drift")
    for name, key, expected in ((CAPTURE, "python", CAPTURE_PIN), (JAVA, "java", JAVA_PIN)):
        observed = original(context.bound(name))
        require(observed["sha256"] == expected and same(observed, trace[key]), "GV56 capture changed")
    require(same(trace["verifier"], original(Path(__file__).resolve())), "GV56 verifier changed")
    require(len(trace["runs"]) == 3, "missing independent GV56 processes")
    observed, jvms, all_results = set(), set(), []
    for name, row in zip(RUNS, trace["runs"], strict=True):
        stream = context.bound(name)
        require(stream.stat().st_size < 350000, "oversized GV56 stream")
        prior = window(row, stream, prior, observed)
        data = context.read(name)
        require(data["javaPid"] == row["javaPid"] and row["javaPid"] not in jvms, "reused JVM")
        jvms.add(row["javaPid"])
        all_results.append(recompute(data, challenge, native, jar, row["pid"]))
    require(all(value == all_results[0] for value in all_results), "inconsistent GV56 runs")
    return {"cases": all_results[0], "runs": 3, "scope": "standalone Linux 1v1 practice; no live game/UI/network"}

def capture_window(context, row):
    trace = context.read(TRACE)
    runs = trace["runs"]
    require(len(runs) == 3 and row["pid"] == runs[0]["pid"], "not the recorded native JVM window")
    require(row["start_ns"] <= runs[0]["start_ns"] and runs[-1]["end_ns"] <= row["end_ns"],
            "native arena timing escaped capture")


def collect(context, compiler):
    from zenith_duel_cold_capture import collect_duel
    return collect_duel(context, compiler, CODE)
