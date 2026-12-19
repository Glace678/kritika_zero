"""【模块职责】冷采集并独立复算 GV-74 正常运动的连续臂，拒绝丢帧和变相硬截。
【上游入口与下游输出】固定源、新版总纲、同轮本机原生库和三组完整时间序列与突变负对照。
【线程模型与不变量】串行三个子进程；审计阶段不执行证据提供的代码或命令。
【安全修改指南】只限 Linux 原生自写场景，不能签收商业客户端、任意时变网格或移交展示。
"""
import gzip
from hashlib import file_digest
from pathlib import Path
from struct import Struct
import sys

from zenith_camera_arm_capture import CASES, RATES, summarize
from zenith_camera_witness_verify import BUILD, COLD, NATIVE, cold_product, normalized
from zenith_cold_book import REVISED_INDEX, authentic
from zenith_cold_contact import window
from zenith_cold_inputs import digest, original, require
from zenith_cold_rotation import launch


CODE = "GV-74"
INDEX = "clean/requirements.json"
ROOT = "clean/camera-arm/"
TRACE = ROOT + "runs.json"
LIB = COLD + "compiled/" + NATIVE.output
LOG = COLD + "logs/native"
COLD_FILES = (BUILD, LOG + ".json", LOG + ".out", LOG + ".err", LIB)
CAPTURE = "tools/zenith_camera_arm_capture.py"
METADATA = tuple(ROOT + f"arm-{index}.json" for index in range(3))
TRACKS = tuple(ROOT + f"arm-{index}.jsonl.gz" for index in range(3))
POSE = Struct("<8dI4xd")
EVIDENCE = (BUILD, LOG + ".json", LIB, INDEX, TRACE, *METADATA, *TRACKS)
RAW_EVIDENCE = (*EVIDENCE, LOG + ".out", LOG + ".err")


def challenge(context):
    clause = authentic(context.read(INDEX), REVISED_INDEX)[CODE]["sha256"]
    return normalized(dict(purpose="p14-gv74-damped-arm-v1", source=context.source,
                           build=context.proof[BUILD], clause=clause,
                           emitter=digest(context.roots["server"] / CAPTURE)))


def verify_negative(rows):
    legacy = rows["kpu_camera_step"]
    bounded = rows["kpu_camera_step_ground_domain"]
    require(legacy["status"] == 1 and legacy["flags"] & 4, "legacy emergency disappeared")
    require(bounded["status"] == -3, "published an unreachable authoritative pose")
    require(legacy["before"] == bounded["before"], "different negative initial conditions")
    require(bounded["before"] == bounded["after"] and legacy["before"] != legacy["after"],
            "negative snapshot behavior differs")
    initial = raw_pose(legacy["before"])
    stopped = raw_pose(legacy["after"])
    require(initial[3:5] == (4.5, 0.) and abs(stopped[3] - .084) < 1.e-12 and stopped[4] == 0.,
            "negative emergency snapshot not from expected reachable state")
    return dict(legacy=legacy["status"], bounded=bounded["status"], old_emergency=True)


def raw_pose(snapshot):
    require(type(snapshot) is list and len(snapshot) == 2, "missing ABI snapshot")
    raw = bytes.fromhex(snapshot[0])
    require(len(raw) == POSE.size, "wrong pose ABI width")
    return POSE.unpack(raw)


def adjudicate(results):
    require(len(results) == len(CASES) * len(RATES), "incomplete camera suite")
    for row in results:
        require(not any(row[name] for name in ("hard", "rejected", "clashes", "void")),
                f"unsafe/discontinuous {row['case']}/{row['rate']}: {row}")
        require(row["max_continuous_residual"] < 1.e-10 and row["max_switch_derivative_gap"] < 1.e-10,
                "arm trajectory disagrees with independent differential equation")
        if row["case"] in ("near", "column", "mirror", "far"):
            require(row["slides"] > 0, "missing real tangential deflection")
    require(sum(row["crossings"] for row in results) > 0, "no captured crossing")


def bank(context, head, raw, run, native, nonce, prior, seen):
    metadata = context.bound(head)
    track = context.bound(raw)
    require(0 < metadata.stat().st_size < 8192 and 0 < track.stat().st_size < 2 * 1024 ** 2,
            "unbounded camera arm evidence")
    finished = window(run, metadata, prior, seen)
    trace = context.read(head)
    require(trace["pid"] == run["pid"] and run["start_ns"] <= trace["start_ns"] < trace["end_ns"] <= finished,
            "arm subprocess window missing")
    require(trace["challenge"] == nonce and trace["library"] == native["sha256"], "unrelated arm capture")
    require(trace["raw"] == context.proof[raw], "unrelated full timeline")
    results = summarize(track)
    adjudicate(results)
    negative = verify_negative(trace["negative"])
    with gzip.open(track, "rb") as body:
        decompressed = file_digest(body, "sha256").hexdigest()
    return finished, dict(results=results, negative=negative, uncompressed=decompressed)


def evaluate(context):
    native, finished = cold_product(context)
    require(context.bound(TRACE).stat().st_size < 8192, "oversized camera arm process index")
    meta = context.read(TRACE)
    nonce = challenge(context)
    require(meta["nonce"] == nonce and meta["python"] == original(Path(sys.executable).resolve(strict=True)),
            "different arm source or CPython")
    require(len(meta["runs"]) == 3, "need three independent cold processes")
    seen = set()
    results = []
    for head, raw, run in zip(METADATA, TRACKS, meta["runs"], strict=True):
        finished, result = bank(context, head, raw, run, native, nonce, finished, seen)
        results.append(result)
    require(all(row == results[0] for row in results), "cold repeats differ")
    frames = len(CASES) * sum(2 * rate + 1 for rate in RATES)
    return dict(scope="Linux native camera / authored finite world", count=frames,
                runs=results, cold_receipt=context.proof[BUILD])


def capture_window(context, outer):
    runs = context.read(TRACE)["runs"]
    require(len(runs) == 3 and outer["pid"] == runs[0]["pid"], "wrong arm capture leader")
    require(outer["start_ns"] <= runs[0]["start_ns"] and runs[-1]["end_ns"] <= outer["end_ns"],
            "arm capture outside cold observation")


def collect(context, _compiler):
    native, _ = cold_product(context)
    root = context.base / ROOT
    root.mkdir()
    nonce = challenge(context)
    emitter = context.roots["server"] / CAPTURE
    python = Path(sys.executable).resolve(strict=True)
    runs = []
    for head, raw in zip(METADATA, TRACKS, strict=True):
        command = [str(python), "-B", str(emitter), "--client", str(context.roots["client"]),
                   "--lib", str(context.bound(LIB)), "--expected-library", native["sha256"],
                   "--challenge", nonce, "--out", str(context.base / raw)]
        runs.append(launch(command, root, context.base / head, None))
    return dict(nonce=nonce, python=original(python), runs=runs)
