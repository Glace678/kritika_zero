"""【模块职责】将 GV-25 双体连续碰撞验证绑定到当前冻结代码与真实本地 KPU 产品。
【上游入口与下游输出】可信冷编工具采三次；只读判定器从所有原始碰撞时刻重算。
【线程模型与不变量】三个不同进程按序启动，对照两类正例与真实分离域。
【安全修改指南】不执行来自回执的命令；不把本地原生核的验收外推成游戏或连线实测。
"""
from hashlib import sha256
import json
import os
import subprocess
import sys
import time

from zenith_camera_witness_verify import BUILD, COLD, NATIVE, cold_product
from zenith_ccd_math import check_all, negative_controls
from zenith_cold_book import authentic
from zenith_cold_inputs import digest, original, require


CODE = "GV-25"
ROOT = "clean/ccd/"
TRACE = ROOT + "runs.json"
INPUT = "tools/zenith_physics_tests/ccd_checkpoint.py"
INDEX = "clean/requirements.json"
LIB = COLD + "compiled/" + NATIVE.output
SAMPLES = tuple(ROOT + f"run-{i}.bin" for i in range(1, 4))
OUTPUTS = tuple(ROOT + f"run-{i}.json" for i in range(1, 4))
STDERR = tuple(ROOT + f"run-{i}.stderr" for i in range(1, 4))
COLD_FILES = (BUILD, LIB, COLD + "logs/native.json", COLD + "logs/native.out", COLD + "logs/native.err")
EVIDENCE = (INDEX, TRACE, LIB, *OUTPUTS, *SAMPLES)
RAW_EVIDENCE = tuple(dict.fromkeys((*COLD_FILES, *EVIDENCE, *STDERR)))


def subject(context):
    source = context.roots["client"] / INPUT
    require(source.is_file() and source.resolve(strict=True) == source, "indirect producer")
    key = {"clause": authentic(context.read(INDEX))[CODE]["sha256"],
           "build": context.proof[BUILD], "source": context.source, "capture": digest(source)}
    return source, sha256(json.dumps(key, sort_keys=True).encode()).digest()


def capture_window(context, row):
    records = context.read(TRACE)["runs"]
    require(len(records) == 3 and row["pid"] == records[0]["pid"], "missing native process trio")
    require(row["start_ns"] <= records[0]["startNs"] and records[-1]["endNs"] <= row["end_ns"],
            "outside current capture time")


def verify_records(context):
    native, after_build = cold_product(context)
    fixture, token = subject(context)
    trace = context.read(TRACE)
    require(trace["build"] == context.proof[BUILD] and trace["native"] == native, "wrong cold native product")
    origin_ok = trace["challenge"] == token.hex() and trace["producerSha256"] == digest(fixture)
    require(origin_ok, "stale CCD challenge")
    records = [context.read(rel) for rel in OUTPUTS]
    require(records == trace["runs"] and after_build <= records[0]["startNs"], "invalid process provenance")
    require(all(context.bound(rel).stat().st_size == 0 for rel in STDERR), "native process stderr")
    return token


def evaluate(context):
    for key in RAW_EVIDENCE:
        context.bound(key)
    challenge = verify_records(context)
    directory = context.base / ROOT
    result = check_all(directory, challenge)
    refused = negative_controls(directory, challenge)
    for key in RAW_EVIDENCE:
        context.bound(key)
    return {"runs": result, "rejected": refused, "speedMetersPerSecond": 300, "positiveCount": 60000,
            "scope": "first-party native KPU solver with authored collider families, not live client or server"}


def collect(context, compiler):
    native, after_build = cold_product(context)
    require(isinstance(compiler.name, str) and time.monotonic_ns() >= after_build, "invalid cold start")
    source, challenge = subject(context)
    library = context.bound(LIB)
    folder = context.base / ROOT
    folder.mkdir()
    python = sys.executable
    env = {"PATH": os.defpath, "TMPDIR": str(folder), "PYTHONDONTWRITEBYTECODE": "1", "LC_ALL": "C",
           "PYTHONPATH": str(context.roots["client"] / "tools")}
    outcomes = []
    for run, (samples, output, stderr) in enumerate(zip(SAMPLES, OUTPUTS, STDERR, strict=True), 1):
        command = (python, "-B", str(source), str(library), str(context.base / samples), str(run), challenge.hex())
        with (context.base / output).open("xb") as out, (context.base / stderr).open("xb") as err:
            status = subprocess.run(command, cwd=folder, env=env, stdout=out, stderr=err, timeout=90, check=False)
        require(status.returncode == 0, "native CCD producer failed")
        capture = json.loads((context.base / output).read_bytes())
        require(capture["sha256"] == digest(context.base / samples), "CCD raw output hash")
        outcomes.append(capture)
    require(original(library) == native and subject(context) == (source, challenge), "capture origin changed")
    return {"build": context.proof[BUILD], "native": native, "producerSha256": digest(source),
            "challenge": challenge.hex(), "runs": outcomes}
