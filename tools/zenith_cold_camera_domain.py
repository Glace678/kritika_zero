"""【模块职责】复算 GV-73 原生镜头的有界地面、旋转立柱和有序胡须。
【上游入口与下游输出】读取同轮可信库与三套固定种子原始帧，不执行证据目录里的代码。
【线程模型与不变量】三串行独立进程，各覆盖一万个不重复场景，不丢弃失败帧。
【安全修改指南】仅签 Linux 自写场景下原生 ABI，绝不推断原版场景或 Windows 接线。
"""
from math import cos, isfinite, pi, sin, sqrt
from pathlib import Path
import sys

from zenith_camera_domain_geometry import analyze, ground_margin
from zenith_camera_witness_verify import BUILD, COLD, NATIVE, cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import REVISED_INDEX, authentic
from zenith_cold_contact import window
from zenith_cold_inputs import digest, original, require
from zenith_cold_rotation import launch


CODE = "GV-73"
INDEX = "clean/requirements.json"
ROOT = "clean/camera-domain/"
TRACE = ROOT + "runs.json"
LIB = COLD + "compiled/" + NATIVE.output
LOG = COLD + "logs/native"
COLD_FILES = (BUILD, LOG + ".json", LOG + ".out", LOG + ".err", LIB)
SEEDS = (1, 10001, 20001)
SCENES = 10000
FRAMES = 12
CAPTURE = "tools/zenith_camera_domain_capture.py"
SOURCES = (CAPTURE, "tools/zenith_camera_domain_geometry.py", "tools/zenith_cold_camera_domain.py")
CLIENT_SOURCES = ("engine_physics_next/Makefile", "engine_physics_next/zenith_camera.cpp",
                  "engine_physics_next/zenith_exports.h", "engine_physics_next/zenith_bridge.def",
                  "native_runtime_bridge/camera_director/geometry_tree.hpp",
                  "native_runtime_bridge/camera_director/whisker_spring_arm.hpp",
                  "tools/zenith_physics_camera.py")


def names(seed):
    bank = ROOT + "bank-" + str(seed)
    return bank + ".json", bank + "/frames.gz"


BANK_FILES = tuple(name for seed in SEEDS for name in names(seed))
EVIDENCE = (BUILD, LOG + ".json", LIB, INDEX, TRACE, *BANK_FILES)
RAW_EVIDENCE = (*EVIDENCE, LOG + ".out", LOG + ".err")


def pins(context):
    return {side: {name: digest(context.roots[side] / name) for name in paths}
            for side, paths in (("server", SOURCES), ("client", CLIENT_SOURCES))}


def challenge(context):
    clause = authentic(context.read(INDEX), REVISED_INDEX)[CODE]["sha256"]
    return normalized(dict(purpose="p14-gv73-ground-domain-v1", source=context.source,
                           build=context.proof[BUILD], clause=clause, tools=pins(context)))


def ordered_azimuth():
    for beam in range(16):
        forward = 1. - (beam + .5) * (1. - cos(24 * pi / 180)) / 16.
        side = sqrt(1. - forward * forward) * cos(beam * 2.39996322972865332)
        yield 3. / (forward * cos(.35) + side * sin(.35))


def verify_controls(row):
    require(row["casts"] == 18, "missing analytic wall casts")
    lengths = row["whiskers"]
    wanted = tuple(ordered_azimuth())
    require(len(lengths) == len(set(lengths)) == 16, "missing or duplicated whiskers")
    require(all(isfinite(x) and abs(x - y) < 1.e-11 for x, y in zip(lengths, wanted, strict=True)),
            "whisker order or length")
    old, new = row["legacy"], row["bounded"]
    for case in (old, new):
        require(case["status"] == 1 and case["casts"] == 18, "ground domain control failed")
        require(len(case["eye"]) == 3 and all(map(isfinite, case["eye"])), "invalid control eye")
    require(old["eye"][0] < 0. and ground_margin(new["eye"]) >= 0., "missing legacy VOID negative control")
    return {name: ground_margin(row[name]["eye"]) for name in ("legacy", "bounded")}


def verify_bank(context, seed, process, finished, seen, native, nonce):
    header, raw = names(seed)
    header_path = context.bound(header)
    raw_path = context.bound(raw)
    require(0 < header_path.stat().st_size <= 4096 and 0 < raw_path.stat().st_size <= 4 * 1024 ** 2,
            "unbounded raw camera evidence")
    end = window(process, header_path, finished, seen)
    row = context.read(header)
    require(row["pid"] == process["pid"] and process["start_ns"] <= row["start_ns"] < row["end_ns"] <= end,
            "unbound camera process")
    require((row["first"], row["scenes"], row["frames"]) == (seed, SCENES, FRAMES), "wrong bank")
    require(row["nonce"] == nonce and row["library"] == native["sha256"], "wrong bank/build challenge")
    require(row["capture"] == digest(context.roots["server"] / CAPTURE), "wrong camera capture")
    require(row["frames_sha256"] == context.proof[raw], "wrong timeline digest")
    try:
        counts = analyze(raw_path, seed, SCENES, FRAMES)
    except EOFError as error:
        raise ValueError("truncated camera gzip") from error
    require(counts["accepted"] == SCENES * FRAMES and counts["near_edge_scenes"] == 8000,
            "incomplete camera scene corpus")
    require(all(counts[name] == 0 for name in ("collision", "void", "rejected", "probes_missing", "clips")),
            "unsafe camera frame")
    require(counts["obstructed"] > SCENES, "camera corpus not sufficiently obstructed")
    return end, dict(counts, seed=seed, control=verify_controls(row))


def evaluate(context):
    native, finished = cold_product(context)
    require(context.bound(TRACE).stat().st_size <= 8192, "oversized camera process index")
    meta = context.read(TRACE)
    nonce = challenge(context)
    require(same(meta["pins"], pins(context)) and meta["nonce"] == nonce, "camera source moved")
    require(meta["python"] == original(Path(sys.executable).resolve(strict=True)), "different CPython")
    require(len(meta["runs"]) == len(SEEDS), "missing cold camera banks")
    seen = set()
    findings = []
    for seed, process in zip(SEEDS, meta["runs"], strict=True):
        finished, result = verify_bank(context, seed, process, finished, seen, native, nonce)
        findings.append(result)
    return dict(scope="Linux production ABI / authored finite ground", scene_count=SCENES * len(SEEDS),
                frames=SCENES * FRAMES * len(SEEDS), runs=findings, cold_receipt=context.proof[BUILD])


def capture_window(context, row):
    runs = context.read(TRACE)["runs"]
    require(len(runs) == 3 and row["pid"] == runs[0]["pid"], "wrong camera capture leader")
    require(row["start_ns"] <= runs[0]["start_ns"] and runs[-1]["end_ns"] <= row["end_ns"],
            "camera capture outside the cold observation")


def collect(context, _compiler):
    native, _ = cold_product(context)
    root = context.base / ROOT
    root.mkdir()
    nonce = challenge(context)
    emitter = context.roots["server"] / CAPTURE
    client = context.roots["client"]
    library = context.bound(LIB)
    python = Path(sys.executable).resolve(strict=True)
    runs = []
    for seed in SEEDS:
        header, raw = names(seed)
        command = [str(python), "-B", str(emitter), str(client), str(library), native["sha256"],
                   nonce, str(seed), str((context.base / raw).parent)]
        runs.append(launch(command, root, context.base / header, None))
    return dict(nonce=nonce, pins=pins(context), python=original(python), runs=runs)
