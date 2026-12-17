"""【模块职责】从双端练习室字节、每条五指轨迹与切面的两份摘要独立重算物理属性。
【上游入口与下游输出】读取 arena_check、touch_verify、slice_check 的本轮原始产物；不执行其中的命令。
【线程模型与不变量】只读。旧种子、重复帧、丢指、非有限值和不可重现的上下半网格均失败。
【安全修改指南（供人类与轻量 AI 阅读）】几何成立不代表速度达标；保留超时的计数、原始退出码及设备边界。
"""
import math
import re
import struct

from zenith_property_data import independent, property_set, require, sha

FRAME = struct.Struct("<4sQ9I")
ACTOR = struct.Struct("<Q6d18I")
SIZE = FRAME.size + 2 * ACTOR.size
PAIR = struct.Struct("<QQ")


def states(evidence, receipt):
    modes = receipt["backends"]
    require(modes == ["scalar", "sse2", "avx2", "java"], "incomplete duel backends")
    reference = receipt["all_states_sha256"]
    raw = evidence.raw("arena/java-1.bin", reference)
    require(len(raw) == 21000 * SIZE and receipt["backend_state_comparisons"] == 21000, "duel length")
    for mode in modes:
        for process in range(1, 4):
            evidence.raw(f"arena/{mode}-{process}.bin", reference)
    timeline = [sha(raw[i:i + SIZE]) for i in range(0, 1000 * SIZE, SIZE)]
    hashes = evidence.read("arena/frames.json", receipt["proof"]["frames"])
    require(len(set(timeline)) == 1000 and all(hashes[mode] == timeline for mode in modes), "duel drift")
    return raw


def final_frame(raw, seed, owners, freeze):
    start = SIZE * (999 + seed)
    marker, tick, *counts = FRAME.unpack_from(raw, start)
    require(marker == b"DUL1" and tick == 44, "invalid duel frame")
    expected = (1, 1, 8, 0) if freeze else (1, 0, 0, 1)
    require(tuple(counts[i] for i in (2, 3, 5, 4)) == expected, "rewind changed contact")
    health = 0
    for seat, owner in enumerate(owners):
        actor = ACTOR.unpack_from(raw, start + FRAME.size + seat * ACTOR.size)
        require(actor[0] == owner and all(math.isfinite(f) for f in actor[1:7]), "duel identity or movement")
        require(actor[7] <= 10000 and actor[8] <= 100 and actor[17] <= 3500 and actor[19] <= 28, "bound")
        health += actor[7]
    require(health == (19400 if freeze else 20000), "health divergence")


def arena(evidence):
    receipt = evidence.read("arena/receipt.json")
    require(receipt["exit"] == 0 and receipt["sources_unchanged"], "practice room failed")
    raw = states(evidence, receipt)
    source = evidence.raw("arena/input.bin", receipt["input_sha256"])
    owners = PAIR.unpack_from(source)
    require(owners == (2 ** 56 + 631, 2 ** 55 + 932), "64-bit ownership")
    require(len(source) == 8016 + 20000 * 356, "practice input truncation")
    data = evidence.read("arena/properties.json", receipt["proof"]["properties"])
    result = {}
    for index, key in enumerate(("rewind", "freeze")):
        case = data[key]
        seeds = case["seeds"]
        require(seeds == list(range(1 + 10000 * index, 10001 + 10000 * index)), "correction plan")
        require(case["history_slots_per_case"] == 32 and case["replay_passes"] == 2, "state history")
        require(case["lost_input_negative_controls"] == len(seeds) == case["runs"], "missing controls")
        for seed in seeds:
            require(struct.unpack_from("<I", source, 8016 + (seed - 1) * 356)[0] == seed, "correction key")
            final_frame(raw, seed, owners, index == 1)
        errors = dict(case["errors"])
        require(errors.pop("positive_cycles") == 0, "practice meter overflow")
        result[key] = property_set(seeds, "local duel, no money; 32 slots, two passes", errors)
    return result


def stream_seeds(blob, totals):
    calls = []
    signature = 0
    frames = 0
    commands = 0
    require(len(blob) == 24 * totals["streams"], "invalid touch trace length")
    for seed, tick, command, preview, signature in struct.iter_unpack("<4IQ", blob):
        require(seed == preview == len(calls) + 1, "touch order")
        require(tick > frames and command > commands, "missing gesture")
        calls.append(seed)
        frames = tick
        commands = command
    require(frames == totals["frames"] and commands == totals["commands"], "lost commands")
    require(signature == int(totals["signature"], 16), "touch signature mismatch")
    return calls


def touch(evidence, library):
    summary = evidence.read("touch/receipt.json")
    require(summary["library_sha256"] == library, "wrong native runtime")
    totals = dict(summary["streams"])
    digest = totals.pop("stream_sha256")
    require(totals["streams"] == totals["previews"] == totals["repurposed"] == 50000, "five fingers")
    require(totals["controls"] >= 19 and totals["cancelled"] > 0 and totals["resized"] > 0, "controls")
    runs = [evidence.read(f"touch/touch-{index}.stdout") for index in range(3)]
    independent(runs, "pid")
    for index, report in enumerate(runs):
        report.pop("pid")
        require(report == totals, "inconsistent touch dispatch")
        trace = evidence.raw(f"touch/streams-{index}.bin", digest)
        seeds = stream_seeds(trace, totals)
    duel = summary["duel"]
    require(duel["frames"] == 1000 and duel["accepted"] > 0, "touch to duel")
    evidence.raw("touch/words.le32", duel["words_sha256"])
    evidence.raw("touch/duel.bin", duel["frames_sha256"])
    case = evidence.read("touch/properties.json")["touch"]
    require(seeds == case["seeds"] and case["runs"] == len(seeds), "stream count")
    require(totals["max_error"] < 1e-10 and summary["camera_mesh"]["max_error"] < 1e-10, "projection")
    require(not any(case["errors"].values()), "gesture checks")
    errors = {k: case["errors"][k] for k in ("nonfinite", "uid_drift", "assertions_failed")}
    return property_set(seeds, "JVM touch dispatch, pointer ownership; not a device", errors, stream_hash=digest)


def geometry(rows, previous):
    seeds = []
    changed = 0
    for row, digest in zip(rows, previous, strict=True):
        seed = row["seed"]
        require(seed == len(seeds) + 1 and re.fullmatch("[0-9a-f]{64}", digest), "slice id")
        require(0 <= row["drift"] < 1e-6 and 0 <= row["attribute_peak"] < 1e-12, "volume or basis")
        require(row["halfedges"] > 0 and row["halfedges"] % 2 == 0, "incomplete halfedges")
        require(row["loops"] > row["holes"] >= 0 and len(row["euler"]) == 2, "ring topology")
        seeds.append(seed)
        changed += row["sha256"] != digest
    require(len(seeds) == len(set(previous)) == 10000, "missing geometry")
    return seeds, changed


def slices(evidence):
    report = evidence.read("slice/receipt.json")
    hashes = report["proof"]
    case = evidence.read("slice/properties.json", hashes["properties"])["slice"]
    rows = evidence.read("slice/slices.json", hashes["slices"])
    original = evidence.read("slice/original.json", hashes["original"])
    timing = evidence.read("slice/timings.json", hashes["timings"])["slice"]
    independent(timing, "pid")
    samples = []
    for run in timing:
        samples.extend(run["samples_ns"])
    require(len(samples) == 3000 and min(samples) > 0, "missing slice timing")
    late = sum(t >= 500000 for t in samples)
    require(report["unchanged"] and report["exit"] == int(late > 0), "unexpected slice error")
    require(report["under_500us_all"] == (late == 0), "timing claim inconsistent with raw samples")
    require(report["adjacency"]["maximum_edges"] == 393216, "adjacency range")
    summary = report["properties"]
    seeds, changed = geometry(rows, original)
    require(seeds == case["seeds"] and case["runs"] == len(seeds), "slice seed mismatch")
    require(summary["room_slices"] == sum(row["source"] >= 3 for row in rows) == 2500, "room subset")
    require(summary["negative"]["removed_cap_open_edges"] > 0, "non-manifold control")
    require(summary["hole_sections"] == sum(row["holes"] > 0 for row in rows) > 0, "no inner contours")
    errors = dict(nonfinite=case["errors"]["nonfinite"], rollback_divergence=changed,
                  assertions_failed=summary["boundary_open_edges"] + case["errors"]["assertions_failed"])
    require(not any(case["errors"].values()), "slice checks")
    return property_set(
        seeds, "mesh geometry and deterministic repeat only; no timing concession", errors,
        timing_exit=report["exit"], late_samples=late, worst_ns=max(samples),
    )
