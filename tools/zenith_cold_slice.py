"""【模块职责】独立复算 EO-13 原生刀平面上下两个闭合网格的半边与有向体积。
【上游入口与下游输出】接受同源三进程原始几何、切面及状态；返回闭合、体积和反例结果。
【线程模型与不变量】每个索引沿用原始顶点池，不焊点补洞；验证不加载证物库或执行采集器。
【安全修改指南】只认证游戏几何算子，不证明原生房间样例是真实玩家战斗或 Windows 渲染。
"""
from collections import Counter
from fractions import Fraction
from hashlib import sha256
from itertools import chain
import json
import math
from pathlib import Path

from zenith_camera_witness_verify import cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import COLD_FILES, window
from zenith_cold_inputs import digest, original, require


CODE = "EO-13"
BUILD = "clean/build.json"
INDEX = "clean/requirements.json"
ROOT = "clean/slice/"
TRACE = ROOT + "runs.json"
CAPTURE = ROOT + "capture.py.txt"
PROBE = "tools/zenith_slice_cold_probe.py"
RUNS = tuple(ROOT + f"run-{i}.jsonl" for i in range(3))
LOGS = tuple(ROOT + f"run-{i}.err" for i in range(3))
EVIDENCE = (BUILD, INDEX, TRACE, CAPTURE, *RUNS)
RAW_EVIDENCE = (INDEX, TRACE, CAPTURE, *RUNS, *LOGS, *COLD_FILES)
PRODUCTION = ("tools/zenith_physics_slice.py", "tools/zenith_physics.py",
              "engine_physics_next/zenith_slice.cpp", "zenith/physics/mesh_slice.hpp",
              "zenith/physics/cap_loops.hpp", "tools/zenith_physics_tests/mesh_fixtures.py")
CASES = ("concave", "annulus", "islands", "near_vertex", "room")
NEGATIVE = {"open": -1, "winding": -1, "disjoint": -2, "zero_normal": 0}
REPETITIONS = 8
LIMIT = Fraction(1, 1_000_000)


def model(client):
    hashes = {}
    for name in PRODUCTION:
        path = client / name
        require(path.is_file() and path.resolve(strict=True) == path, "indirect operator path")
        hashes[name] = digest(path)
    return normalized(hashes)


def challenge(context):
    contract = authentic(context.read(INDEX))[CODE]["sha256"]
    return normalized({"purpose": "zenith-slice-v1", "source": context.source,
                       "cold": context.proof[BUILD], "contract": contract})


def serial(nonce, lane, index):
    key = bytes.fromhex(nonce) + bytes((lane, index))
    return int.from_bytes(sha256(key).digest()[:4], "little")


def point_values(values, length):
    require(type(values) is list and len(values) == length, "invalid coordinate row")
    require(all(type(x) in (int, float) and math.isfinite(x) and abs(x) <= 1.e5 for x in values),
            "nonfinite coordinate")


def checked(mesh):
    points, faces = mesh["positions"], mesh["triangles"]
    require(type(points) is list and 4 <= len(points) <= 2048, "witness point bound")
    require(type(faces) is list and 4 <= len(faces) <= 4096, "witness triangle bound")
    for point in points:
        point_values(point, 3)
    for face in faces:
        require(type(face) is list and len(face) == 3, "witness triangle indexing")
        require(all(type(index) is int and 0 <= index < len(points) for index in face), "bad original index")
        require(len(set(face)) == 3, "collapsed index triangle")
    require(len({value for face in faces for value in face}) == len(points), "unreferenced witness point")
    return points, faces


def edges(faces):
    counts = Counter((a, b) for face in faces for a, b in zip(face, face[1:] + face[:1], strict=True))
    require(all(count == 1 and counts[b, a] == 1 for (a, b), count in counts.items()),
            "open, duplicated or same-direction halfedge")
    require(len(counts) == 3 * len(faces), "partial halfedge inventory")
    return len(counts)


def cross(a, b):
    x, y, z = a
    u, v, w = b
    return y * w - z * v, z * u - x * w, x * v - y * u


def dot(a, b):
    return sum(x * y for x, y in zip(a, b, strict=True))


def exact_shift(point, origin):
    return tuple(Fraction(a) - Fraction(b) for a, b in zip(point, origin, strict=True))


def volume(points, faces):
    # 浮点作为精确二进有理数输入；不做点焊接、舍入或用原生报告反推体积。
    exact = [exact_shift(point, points[0]) for point in points]
    six = sum(dot(exact[a], cross(exact[b], exact[c])) for a, b, c in faces)
    return six / 6


def part(mesh):
    points, faces = checked(mesh)
    count = edges(faces)
    cap = mesh["cap_begin"]
    require(type(cap) is int and 0 < cap < len(faces), "caps missing")
    normal = mesh["cap_normal"]
    point_values(normal, 3)
    require(abs(math.sqrt(dot(normal, normal)) - 1.) < 1.e-10, "invalid cap frame")
    for a, b, c in faces[cap:]:
        axis = [y - x for x, y in zip(points[a], points[b], strict=True)]
        mate = [y - x for x, y in zip(points[a], points[c], strict=True)]
        require(dot(normal, cross(axis, mate)) > 0., "reversed or collapsed cap")
    exact = volume(points, faces)
    require(exact > 0, "nonpositive oriented volume")
    require(mesh["euler"] == len(points) - count // 2 + len(faces), "wrong Euler characteristic")
    require(abs(float(exact) - mesh["volume"]) < 1.e-10, "native volume summary disagrees")
    return exact, count


def cap_signature(side, plane):
    coords = side["positions"]
    scale = math.sqrt(dot(plane[:3], plane[:3]))
    require(scale >= 1.e-12, "invalid original cut plane")
    normal = [value / scale for value in plane[:3]]
    offset = plane[3] / scale
    tolerance = 2.e-6 if side["perturbed"] else 2.e-12
    caps = []
    for face in side["triangles"][side["cap_begin"]:]:
        vertices = sorted(tuple(coords[i]) for i in face)
        require(all(abs(dot(normal, point) - offset) <= tolerance for point in vertices),
                "cap outside original cut plane")
        caps.append(tuple(vertices))
    return sorted(caps)


def measure(row):
    points, faces = checked(row["original"])
    edges(faces)
    source = volume(points, faces)
    require(source > 0, "nonpositive source volume")
    lower, upper = row["lower"], row["upper"]
    first, a = part(lower)
    second, b = part(upper)
    require(lower["loops"] == upper["loops"] and lower["holes"] == upper["holes"], "unmatched cap components")
    require(lower["loops"] >= 1 and 0 <= lower["holes"] < lower["loops"], "impossible cap topology")
    require(cap_signature(lower, row["plane"]) == cap_signature(upper, row["plane"]),
            "upper and lower caps do not share triangles")
    drift = abs((first + second - source) / source)
    require(drift < LIMIT, "directed tetrahedra volume error")
    return {"relative": float(drift), "directed": a + b, "loops": lower["loops"], "holes": lower["holes"],
            "perturbed": max(lower["perturbed"], upper["perturbed"])}


def read_row(line):
    require(0 < len(line) <= 256 * 1024 and line.endswith(b"\n"), "invalid cut row bound")
    return json.loads(line)


def provenance(row, kind, seed):
    room = row["room"]
    if kind != "room":
        require(room is None, "room result on authored corpus")
        if kind == "near_vertex":
            require(row["plane"][:3] == [1., 0., 0.], "directed boundary fixture")
        return
    fields = {"seed", "tick", "piece", "piece_count"}
    require(isinstance(room, dict) and set(room) == fields, "missing room origin")
    require(all(type(value) is int for value in room.values()), "untyped room origin")
    require(room["seed"] == seed and room["tick"] > 0 and room["piece_count"] > 0, "different room fragment")
    require(room["piece"] == seed % room["piece_count"], "wrong filtered native piece")


def inspect(path, nonce, slot, pid, lib, pinned):
    require(0 < path.stat().st_size < 4 * 1024 * 1024, "raw cut witness size")
    results = {key: [] for key in CASES}
    table = set()
    with path.open("rb") as stream:
        head = read_row(stream.readline(256 * 1024 + 1))
        expected = {"challenge": nonce, "lane": slot, "pid": pid, "lib_sha256": lib, "model": pinned}
        require(same(head, expected), "wrong cut lane or source")
        for index in range(REPETITIONS * len(CASES)):
            row = read_row(stream.readline(256 * 1024 + 1))
            family = CASES[index % len(CASES)]
            wanted = serial(nonce, slot, index)
            require(row["kind"] == family and row["serial"] == wanted and wanted not in table, "wrong cut serial")
            table.add(wanted)
            point_values(row["plane"], 4)
            provenance(row, family, wanted)
            results[family].append(measure(row))
        negative = read_row(stream.readline(256 * 1024 + 1))
        require(same(negative, NEGATIVE), "required native rejection missing")
        require(stream.read(1) == b"", "trailing cut rows")
    require(all(row["holes"] >= 1 for row in results["annulus"]), "annular cap cases absent")
    require(all(row["loops"] >= 3 for row in results["islands"]), "separate cap islands absent")
    require(all(row["perturbed"] > 0 for row in results["near_vertex"]), "near-vertex behavior absent")
    all_cuts = list(chain.from_iterable(results.values()))
    return {"sections": {key: len(vals) for key, vals in results.items()}, "negatives": negative,
            "max_relative": max(row["relative"] for row in all_cuts),
            "directed_halfedges": sum(row["directed"] for row in all_cuts), "open_edges": 0,
            "first_serial": serial(nonce, slot, 0), "last_serial": serial(nonce, slot, len(all_cuts) - 1)}


def evaluate(context):
    native, prior = cold_product(context)
    row = context.read(TRACE)
    nonce = challenge(context)
    pinned = model(context.roots["client"])
    require(row["challenge"] == nonce and row["model"] == pinned, "unrelated slice source")
    require(same(row["native"], native), "wrong cold slice library")
    require(same(row["verifier"], original(Path(__file__).resolve())), "different independent verifier")
    probe = original(context.roots["client"] / PROBE)
    require(same(row["capture"], probe), "different client capture entry")
    require(same(probe, original(context.bound(CAPTURE))), "wrong capture source")
    require(type(row["runs"]) is list and len(row["runs"]) == len(RUNS), "missing slice processes")
    seen, report = set(), []
    for slot, stamp in enumerate(row["runs"]):
        file = context.bound(RUNS[slot])
        prior = window(stamp, file, prior, seen)
        log = context.bound(LOGS[slot])
        require(log.stat().st_size == 0 and same(stamp["stderr"], original(log)), "slice run stderr")
        report.append(inspect(file, nonce, slot, stamp["pid"], native["sha256"], pinned))
    return {"scope": "EO-13 native geometry only; room fixture is not live gameplay",
            "cold_receipt": context.proof[BUILD], "runs": report}
