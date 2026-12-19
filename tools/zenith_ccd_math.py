"""【模块职责】只读重算两族原创连续碰撞证据；拒绝离散穿越被算作命中。
【上游入口与下游输出】三次受信任生产采集记录和路径，只输出独立统计。
【线程模型与不变量】不同种子不重叠；不导入生产几何实现，不执行回执命令。
【安全修改指南】保留命中、分离和端点离散漏判对照，不扩大为实服联机证明。
"""
from hashlib import sha256
import json
import math
from pathlib import Path
import random
import struct
import sys


HEADER = struct.Struct("<8sIII32s")
ROW = struct.Struct("<Qbb2xII7d")
COUNT = 10_000


def require(ok, message):
    if not ok:
        raise ValueError(message)


def reference(seed, character):
    # Four orientation draws precede the scalar parameters. Orientation does not change this plate projection.
    source = random.Random(seed)
    for _ in range(4):
        source.random()
    bounds = (.12, .3) if character else (.004, .045)
    radius = bounds[0] + (bounds[1] - bounds[0]) * source.random()
    half = .0002 + .0028 * source.random()
    distance = .6 + 1.1 * source.random()
    wall_speed = 56 * source.random() - 28
    travel = (300 - wall_speed) / 120.0
    return (distance - half - radius) / travel, travel - (distance + radius + half)


def test_frame(data, ident, challenge):
    require(len(data) == HEADER.size + 2 * COUNT * ROW.size, "truncated or extended sample set")
    require(HEADER.unpack_from(data) == (b"KPCCD252", COUNT, ident, 2, challenge), "wrong corpus identity")
    base = int.from_bytes(challenge[:7], "little")
    results = [{"samples": 0, "worstFractionError": 0., "smallestEndpointClearanceM": math.inf,
                "maxNativeAdvance": 0, "maxGjkIterations": 0} for _ in range(2)]
    for index, row in enumerate(ROW.iter_unpack(memoryview(data)[HEADER.size:])):
        expected_seed = base + index // 2 + 1 + ident * 1_000_003
        lane = index % 2
        result = results[lane]
        seed, collision, away, advances, gjk, expected, post, fraction, low, high, unit, nx = row
        require(seed == expected_seed, "seed order or case duplication")
        require(collision == 1 and away == 0, f"miss, ambiguous or false contact: {ident}/{seed}/{lane}")
        require(all(math.isfinite(x) for x in row[5:]), "nonfinite contact data")
        root, clearance = reference(seed, lane)
        require(abs(expected - root) <= 2e-15 and abs(post - clearance) <= 2e-15, "wrong analytic family")
        error = abs(root - fraction)
        require(0 < fraction < 1 and error < 1e-9 and clearance > .1, "tunneling or endpoint control")
        require(0 <= low <= high <= 1e-9 and abs(unit - 1.) < 1e-8 and abs(nx) <= 1., "contact certificate")
        require(1 <= advances <= 96 and gjk > 0, "no native continuous advances")
        result["samples"] += 1
        result["worstFractionError"] = max(result["worstFractionError"], error)
        result["smallestEndpointClearanceM"] = min(result["smallestEndpointClearanceM"], clearance)
        result["maxNativeAdvance"] = max(result["maxNativeAdvance"], advances)
        result["maxGjkIterations"] = max(result["maxGjkIterations"], gjk)
    return {"projectile": results[0], "characterDash": results[1], "endpointOnlyWouldMiss": 2 * COUNT}


def check_all(root, challenge):
    pids, end = set(), 0
    rows = []
    for ident in (1, 2, 3):
        witness = (root / f"run-{ident}.bin").read_bytes()
        record = json.loads((root / f"run-{ident}.json").read_text())
        require(sha256(witness).hexdigest() == record["sha256"], "capture SHA mismatch")
        require(record["challenge"] == challenge.hex(), "capture challenge differs")
        start, finish, pid = (record[k] for k in ("startNs", "endNs", "pid"))
        require(end <= start < finish and pid > 0 and pid not in pids, "not a fresh serialized process")
        pids.add(pid)
        end = finish
        rows.append(test_frame(witness, ident, challenge))
    return rows


def negative_controls(root, challenge):
    raw = (root / "run-1.bin").read_bytes()
    broken = bytearray(raw)
    broken[HEADER.size + 8] = 0
    later = bytearray(raw)
    struct.pack_into("<d", later, HEADER.size + 20 + 2 * 8, 1.0)
    rejected = []
    trials = (("missing row", raw[:-ROW.size]), ("unreported miss", broken), ("endpoint fallback", later))
    for name, data in trials:
        try:
            test_frame(data, 1, challenge)
        except ValueError:
            rejected.append(name)
    require(len(rejected) == 3, "a bad raw witness passed")
    return rejected


if __name__ == "__main__":
    evidence = Path(sys.argv[1])
    token = bytes.fromhex(sys.argv[2])
    print(json.dumps(dict(recomputed=check_all(evidence, token), rejected=negative_controls(evidence, token)),
                     sort_keys=True))
