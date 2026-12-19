"""【模块职责】把 Linux 本机自动决胜剪辑接入真实冷采集流程，但不登记正式 GV-120。
【上游入口与下游输出】只调用与本文件同版本的可信探针、冻结客户端公开 CLI 和本轮 JDK21/冷库。
【线程模型与不变量】三批顺序执行；不修改冷构建、冻结树或之前的结果。
【安全修改指南】输入录像只含合成普通动作；不挂接实服、监听网络或代替整项验收。
"""
from pathlib import Path
import json
import os
import shutil
import subprocess
import sys
import time

from zenith_camera_witness_verify import cold_product
import zenith_cold_decision_clip as proof
from zenith_cold_inputs import original, require
from zenith_cold_run import resolve
from zenith_duel_cold_capture import compile_probe


def place(context):
    root = context.base / proof.ROOT
    root.mkdir()
    (root / "classes").mkdir()
    trusted = Path(__file__).resolve().parent
    sources = (("zenith_duel_decision_probe.py", proof.CAPTURE, proof.CAPTURE_PIN),
               ("DuelDecisionProbe.java", proof.JAVA, proof.JAVA_PIN))
    for entry, target, digest in sources:
        source = trusted / entry
        wanted = original(source)
        require(wanted["sha256"] == digest, "scoped decision tool changed")
        with (context.base / target).open("xb") as stream, source.open("rb") as fixed:
            shutil.copyfileobj(fixed, stream)
        require(original(context.base / target) == wanted, "decision source copy mismatch")
    return root


def one(context, prefix, root, argv, environment):
    out = context.base / prefix
    out.mkdir()
    start = time.monotonic_ns()
    with subprocess.Popen((*argv, str(out), *probe_args(context)), cwd=root, env=environment,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE) as child:
        _, err = child.communicate(timeout=90)
    end = time.monotonic_ns()
    require(child.returncode == 0 and not err, "trusted decision collector failed")
    record = out / "capture.json"
    data = json.loads(record.read_bytes())
    require(data["pid"] == child.pid, "wrong outer decision process")
    return {"pid": child.pid, "start_ns": start, "end_ns": end, "exit": child.returncode,
            "output": original(record)}


def probe_args(context):
    return (
        str(context.roots["client"]), str(context.bound(proof.NATIVE_FILES[-1])),
        str(resolve("java").resolve(strict=True)), str(context.bound(proof.JAR)),
        proof.challenge_for(context),
    )


def collect_decision(context, compiler):
    require(compiler.is_file(), "missing recorded cold toolchain")
    _, native_end = cold_product(context)
    _, java_end = proof.server_product(context)
    require(time.monotonic_ns() >= max(native_end, java_end), "decision run predates real cold build")
    root = place(context)
    javac, java = (resolve(name).resolve(strict=True) for name in ("javac", "java"))
    tools = context.read(proof.NATIVE_FILES[0])["compilers"]
    require(original(java) == tools["java"], "Java runtime not from cold build")
    env = {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(root),
           "PYTHONPATH": str(context.roots["client"] / "tools"), "PYTHONDONTWRITEBYTECODE": "1"}
    compile_probe(context, proof, root, javac, env)
    argv = (sys.executable, "-B", str(context.base / proof.CAPTURE))
    runs = [one(context, prefix, root, argv, env) for prefix in proof.FOLDERS]
    return {"challenge": proof.challenge_for(context), "model": proof.model(context.roots), "runs": runs,
            "verifier": original(Path(proof.__file__).resolve()), "formal_acceptance": False}
