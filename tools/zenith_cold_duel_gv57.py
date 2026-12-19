"""【模块职责】从真实 DUL1 回读复算双席练习回滚、顿帧、连招封顶和爆气。
【上游入口与下游输出】冷矩阵提供三组 Java/KPU 原始回放及两个实际冷编产物。
【线程模型与不变量】只读解析，不运行证物；所有校正前后环帧按原顺序比较。
【安全修改指南】本机模拟输入延迟，不代指 TCP 丢包、线上活动或真机客户端。
"""
from itertools import product
from pathlib import Path
from math import isfinite
import struct

from zenith_camera_witness_verify import cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import COLD_FILES as NATIVE_FILES, window
from zenith_cold_inputs import original, require


CODE = "GV-57"
CAPTURE_PIN = "a8bd2edba596826959af7e6ac1b64d081423cbc6eb7c3a5ef2c105da83aa81ff"
JAVA_PIN = "6f14e5cf630376e93b8ed7617721cc366d41bcccdc0d50e620d56aa26cdd0c6c"
ROOT = "clean/duel-gv57/"
INDEX = "clean/requirements.json"
TRACE = ROOT + "runs.json"
CAPTURE = ROOT + "capture.py"
JAVA = ROOT + "DuelRollbackProbe.java"
RUNS = tuple(ROOT + f"run-{index}.json" for index in range(3))
SERVER_JAR = "clean/cold/compiled/classes/server.jar"
SERVER_LOG = "clean/cold/logs/server"
COLD_FILES = (*NATIVE_FILES, SERVER_JAR, *(SERVER_LOG + tail for tail in (".json", ".out", ".err")))
EVIDENCE = (*RUNS, INDEX, TRACE, CAPTURE, JAVA, SERVER_JAR, SERVER_LOG + ".json",
            NATIVE_FILES[0], NATIVE_FILES[1], NATIVE_FILES[-1])
RAW_EVIDENCE = (*EVIDENCE, SERVER_LOG + ".out", SERVER_LOG + ".err", *NATIVE_FILES[2:4])
TICKS = 88
MODES = ("cap", "early", "escape")


def challenge_for(context):
    return normalized({"purpose": "zenith-gv57-local-correction-v1", "source": context.source,
                       "cold": context.proof[NATIVE_FILES[0]],
                       "contract": authentic(context.read(INDEX))[CODE]["sha256"]})


def expected(attacker, mode):
    victim = 1 - attacker
    lost_seat = victim if mode == "escape" else attacker
    lost_tick = 50 if mode == "escape" else 37
    rows = []
    for tick in range(1, TICKS + 1):
        controls = [0, 0]
        if tick % 12 == 1:
            controls[attacker] = 16
        if (mode == "early" and tick == 38) or (mode == "escape" and tick == 50):
            controls[victim] = 128
        rows.append(controls)
    return dict(attacker=attacker, mode=mode, lost_seat=lost_seat, lost_tick=lost_tick,
                arrival=lost_tick + 9, inputs=rows)


def frame(value, tick):
    require(isinstance(value, str) and len(value) == 608, "bad DUL1 frame extent")
    data = bytes.fromhex(value)
    header = struct.unpack_from("<4sQ9I", data)
    require(header[:2] == (b"DUL1", tick), "wrong DUL1 frame index")
    actors = tuple(struct.unpack_from("<Q6d18I", data, offset) for offset in (48, 176))
    for index, actor in enumerate(actors):
        require(actor[0] == index + 101 and all(isfinite(v) for v in actor[1:7]), "invalid arena frame")
    return header[2:], actors


def restore(data, plan):
    require(len(data["exact"]) == len(data["late"]) == TICKS, "missing authoritative frames")
    start, arrival = plan["lost_tick"], plan["arrival"]
    exact = data["exact"]
    require(exact[:start - 1] == data["late"][:start - 1], "diverged before missing input")
    require(data["late"][arrival - 1] != exact[arrival - 1], "late-word control could not discriminate")
    require(exact[arrival:] == data["late"][arrival:], "post-rollback suffix diverged")
    tail = exact[arrival - 32:arrival]
    require(data["restored"] == data["repeated"] == tail, "rollback history or repeat mismatched")
    require(data["predicted"] == data["late"][arrival - 32:arrival], "pre-correction capture changed")
    omitted = frame(data["late"][start - 1], start)[1][plan["lost_seat"]]
    require(omitted[-1] == 0, "late seat did not omit exact word")
    return frame(data["late"][arrival - 1], arrival)[1]


def poses(states, attacker, mode):
    a0, d0 = states[0][1][attacker], states[0][1][1 - attacker]
    require((a0[13], d0[13]) == (3, 5) and d0[7] == 9400, "missing first shared hitstop")
    for index in range(1, 4):
        pair = states[index][1]
        require(all(actor[22] & 1 for actor in pair), "not both frozen on shared time axis")
        require(pair[attacker][1:4] == a0[1:4] and pair[1 - attacker][1:4] == d0[1:4],
                "motion during shared hitstop")
    victim = 1 - attacker
    maximum = max(state[1][victim][17] for state in states)
    require(maximum <= 3500, "single combo exceeded 35 percent")
    if mode == "escape":
        escape(states, victim)
        require(maximum == 3000, "burst triggered at wrong loss")
    else:
        cap(states, victim)
        require(maximum == 3500, "cap was never really exercised")
    return maximum


def cap(states, victim):
    before = states[59][1][victim]
    capped = states[60][1][victim]
    require(before[7] == 7000 and before[17] == 3000 and capped[7] == 6500 and capped[17] == 3500,
            "combo cap did not limit the sixth real hit")
    for t in (73, 85):
        record = states[t - 1][1][victim]
        require(record[7] == 6500 and record[22] & 32, "post-cap real cast not demonstrated")
    early = states[37][1][victim]
    require((early[17], early[19], early[21], states[37][0][6]) == (2400, 27, 0, 0),
            "under-threshold burst was accepted")


def escape(states, victim):
    before = states[48][1][victim]
    current = states[49][1][victim]
    require((before[7], before[17], before[19], before[21]) == (7000, 3000, 28, 0),
            "no naturally eligible burst")
    reset = (current[7], current[13], current[17], current[19], current[21], current[22])
    require(reset == (7000, 0, 0, 0, 1, 16),
            "burst did not use a charge and clear the combo, or altered HP")
    require(states[49][0][6] == 1, "no authoritative escape")
    require([actor[1:4] for actor in states[49][1]] == [(-2., 0., 0.), (2., 0., 0.)], "incorrect escape pose")
    require(states[-1][1][victim][7] == 7000, "escaped seat still took old combo damage")


def inspect(case, pair):
    plan = expected(*pair)
    require(all(case[name] == value for name, value in plan.items()), "rollback inputs do not match owner fixture")
    data = case["java"]
    require(data == case["kpu"], "Java/KPU raw frame mismatch")
    predicted = restore(data, plan)
    states = [frame(packet, tick) for tick, packet in enumerate(data["exact"], 1)]
    for (_, actors), words in zip(states, plan["inputs"], strict=True):
        require([actor[-1] for actor in actors] == words, "actual input word changed")
    maximum = poses(states, *pair)
    if plan["mode"] == "escape":
        require(predicted[1 - plan["attacker"]][21] == 0, "missing late burst control")
    return {"seat": pair[0], "mode": pair[1], "max_single_combo": maximum,
            "rollback_frames": 32, "diff_before": True, "suffix_frames": TICKS - plan["arrival"]}


def recompute(document, nonce, pid):
    require(document["challenge"] == nonce and document["pid"] == pid, "wrong GV57 challenge or process")
    pairs = tuple(product((0, 1), MODES))
    require(len(document["cases"]) == len(pairs), "missing GV57 cases")
    return [inspect(case, pair) for case, pair in zip(document["cases"], pairs, strict=True)]


def model(roots):
    prefix = "server-source/src/main/java/org/jfzr/pvp/arena/"
    server = tuple(prefix + file + ".java" for file in ("DuelTimeline", "DuelFrame", "DuelMotion"))
    client = ("engine_physics_next/zenith_arena.cpp", "tools/zenith_physics_duel.py")
    return {side: {name: original(roots[side] / name) for name in names}
            for side, names in (("server", server), ("client", client))}


def server_product(context):
    shown = context.read(SERVER_LOG + ".json")
    expected = context.read(NATIVE_FILES[0])["steps"]["server"]
    require(same(shown, expected) and shown["exit"] == 0, "unrelated GV57 JAR")
    for ext, role in ((".out", "stdout"), (".err", "stderr")):
        require(same(shown[role], original(context.bound(SERVER_LOG + ext))), "server compiler log drift")
    jar = original(context.bound(SERVER_JAR))
    require(same(jar, shown["product"]), "wrong cold arena JAR")
    return jar, shown["end_ns"]


def evaluate(context):
    native, native_end = cold_product(context)
    jar, java_end = server_product(context)
    latest = max(native_end, java_end)
    challenge = challenge_for(context)
    trace = context.read(TRACE)
    require(trace["challenge"] == challenge and same(trace["sources"], model(context.roots)), "GV57 source drift")
    require(same(trace["products"], {"native": native, "server": jar}), "different capture products")
    for name, key, expected_hash in ((CAPTURE, "python", CAPTURE_PIN), (JAVA, "java", JAVA_PIN)):
        observed = original(context.bound(name))
        require(observed["sha256"] == expected_hash and same(observed, trace[key]), "GV57 capture drift")
    require(same(trace["verifier"], original(Path(__file__).resolve())), "GV57 verifier changed")
    require(len(trace["runs"]) == len(RUNS), "missing independent captures")
    pids, jvms, results = set(), set(), []
    for name, row in zip(RUNS, trace["runs"], strict=True):
        path = context.bound(name)
        require(path.stat().st_size < 2_300_000, "oversized arena evidence")
        latest = window(row, path, latest, pids)
        data = context.read(name)
        require(row["java_pid"] == data["java_pid"] and row["java_pid"] not in jvms, "reused JVM")
        jvms.add(row["java_pid"])
        results.append(recompute(data, challenge, row["pid"]))
    require(all(item == results[0] for item in results), "nonrepeatable practice evidence")
    return {"runs": len(pids), "cases": results[0], "scope": "Linux standalone practice, simulated late input"}


def capture_window(context, row):
    runs = context.read(TRACE)["runs"]
    require(len(runs) == 3 and row["pid"] == runs[0]["pid"], "wrong rollback process")
    require(row["start_ns"] <= runs[0]["start_ns"] and runs[-1]["end_ns"] <= row["end_ns"],
            "outside rollback process window")


def collect(context, compiler):
    from zenith_duel_cold_capture import collect_duel
    return collect_duel(context, compiler, CODE)
