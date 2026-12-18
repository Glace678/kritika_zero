"""【模块职责】从同轮冷编回执导出 GV-22 挑战，采集真实三进程轨迹并生成矩阵观测。
【上游入口与下游输出】读取可信双仓、外部给定的冷编回执摘要、批准的条款索引；新增照相证物。
【线程模型与不变量】采集器仅从当前受信任一方源码重新构建，从不加载输入目录内的现成二进制。
【安全修改指南】验证方只读；修改挑战域和证物清单前须复测错挑战、旧轨迹、替换产物反例。
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import time

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_witness_verify import BUILD, CAMERA, COLD, EVIDENCE, cold_product, for_clause
from zenith_cold_book import authentic
from zenith_cold_inputs import digest, require
from zenith_cold_matrix import Context, evaluate, measure
from zenith_cold_run import write


CODE = "GV-22"
INDEX = "clean/requirements.json"
OBSERVATION = "clean/checks/" + CODE + ".json"
BUILD_LOGS = (COLD + "logs/native.out", COLD + "logs/native.err")


def build_context(roots, base, proof, source):
    return Context(base, roots, proof, source, {})


def bind(base, names):
    entries = {}
    for name in names:
        path = base / name
        require(path.is_file() and path.resolve(strict=True) == path, "indirect " + name)
        entries[name] = digest(path)
    return entries


def collect(client, destination, challenge):
    recipe = [sys.executable, "-B", str(client / "tools/zenith_camera_witness_capture.py")]
    recipe += ["--output", str(destination), "--challenge", challenge]
    env = os.environ.copy()
    unset = ("PYTHONPATH", "PYTHONHOME", "LD_PRELOAD", "LD_LIBRARY_PATH", "CXX", "CXXFLAGS",
             "MAKEFLAGS", "MFLAGS", "GNUMAKEFLAGS", "MAKEFILES", "GCC_EXEC_PREFIX", "COMPILER_PATH",
             "LIBRARY_PATH", "CPATH", "CPLUS_INCLUDE_PATH")
    for name in unset:
        env.pop(name, None)
    env["PYTHONNOUSERSITE"] = "1"
    started = time.monotonic_ns()
    with subprocess.Popen(recipe, cwd=client, env=env) as child:
        pid = child.pid
        try:
            exited = child.wait(timeout=180)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait()
            raise
    require(exited == 0, "capture failed")
    return {"pid": pid, "start_ns": started, "end_ns": time.monotonic_ns(), "exit": exited}


def produce(roots, base, build):
    require(not any(base.is_relative_to(root) for root in roots.values()), "output under source")
    source = {name: fingerprint(root) for name, root in roots.items()}
    existing = (*BUILD_LOGS, INDEX, *(name for name in EVIDENCE if not name.startswith(CAMERA)))
    proof = bind(base, existing)
    require(proof[BUILD] == build, "wrong external cold receipt")
    context = build_context(roots, base, proof, source)
    requirement = authentic(context.read(INDEX))[CODE]
    cold_product(context)
    nonce = for_clause(source, build, requirement["sha256"])
    process = collect(roots["client"], base / CAMERA, nonce)
    require(source == {name: fingerprint(root) for name, root in roots.items()}, "source changed")
    proof.update(bind(base, (name for name in EVIDENCE if name.startswith(CAMERA))))
    evidence = {name: proof[name] for name in EVIDENCE}
    row = {**process, "name": CODE, "contract": requirement["sha256"], "source": source, "build": build,
           "measured": True, "evidence_hashes": evidence, "values": evaluate(CODE, context)}
    write(base / OBSERVATION, row)
    proof.update(bind(base, (OBSERVATION,)))
    measure(CODE, requirement, build, context)
    return {"source": source, "proof": proof, "observation": OBSERVATION, "scope": "one clause only"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("server", "client", "evidence"):
        parser.add_argument("--" + key, type=Path, required=True)
    parser.add_argument("--expected-build", required=True)
    args = parser.parse_args()
    roots = {k: getattr(args, k).resolve(strict=True) for k in ("server", "client")}
    result = produce(roots, args.evidence.resolve(strict=True), args.expected_build)
    print(json.dumps(result, sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
