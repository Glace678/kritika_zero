"""【模块职责】按本轮实际工坊源码重采三个真实软件 GLES Oct16 见证。
【上游入口与下游输出】历史审核钉住的采集器、实际冷编、双仓树；写入独立新证据。
【线程模型与不变量】三进程串行，读回的时间和产品独立校验。
【安全修改指南】不要执行来自回执或输入的脚本；此工具不读玩家或原游戏资产。
"""
import argparse
import os
from pathlib import Path
import sys
import time

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_cold_capture import bind
from zenith_cold_book import authentic
from zenith_cold_contact import run_fixed
from zenith_cold_inputs import copy_local, original, require
from zenith_cold_matrix import Context
from zenith_cold_oct16 import PINNED
import zenith_cold_oct16_bound as oracle
from zenith_cold_run import write


def environment(client, directory):
    imports = (client, client / "tools", client / "tools/zenith_physics_tests")
    return {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(directory), "LIBGL_ALWAYS_SOFTWARE": "1",
            "EGL_PLATFORM": "surfaceless", "OPENBLAS_NUM_THREADS": "1",
            "PYTHONDONTWRITEBYTECODE": "1", "PYTHONPATH": os.pathsep.join(str(path) for path in imports)}


def collect(context, key):
    root = context.base / oracle.ROOT
    client = context.roots["client"]
    env = environment(client, root)
    probe = context.base / oracle.PROBE
    python = Path(sys.executable).resolve(strict=True)
    trials = []
    for slot, seed in enumerate(oracle.seeds(key)):
        directory = root / str(slot)
        directory.mkdir(mode=0o700)
        command = (str(python), "-B", str(probe), str(client), str(directory), str(seed))
        run = run_fixed(command, directory, env, directory / "result.json")
        run["arrays"] = original(directory / "arrays.npz")
        trials.append(run)
    return trials


def capture(roots, base, expected, trusted):
    require(not any(base.is_relative_to(root) for root in roots.values()), "Oct16 evidence location")
    proof = bind(base, (*oracle.COLD_FILES, oracle.INDEX))
    require(proof[oracle.BUILD] == expected, "wrong Oct16 cold receipt")
    source = {name: fingerprint(path) for name, path in roots.items()}
    context = Context(base, roots, proof, source, {})
    manifest, compiled, finished, key = oracle.origin(context)
    probe = original(trusted)
    require(probe["sha256"] == PINNED["check.py"], "unapproved Oct16 probe")
    require(not oracle.present(base), "existing Oct16 witness")
    with trusted.open("rb") as stream:
        copy_local(stream, base / oracle.PROBE, probe)
    start = time.monotonic_ns()
    require(start >= finished, "Oct16 captures before cold build")
    runs = collect(context, key)
    write(base / oracle.TRACE, {"source": manifest, "products": compiled, "challenge": key, "runs": runs})
    proof.update(bind(base, oracle.RAW_EVIDENCE))
    values = oracle.evaluate(context)
    clause = authentic(context.read(oracle.INDEX))[oracle.CODE]["sha256"]
    receipt = {"pid": runs[0]["pid"], "start_ns": start, "end_ns": time.monotonic_ns(), "exit": 0,
               "name": oracle.CODE, "contract": clause, "source": source, "build": expected, "measured": True,
               "values": values, "evidence_hashes": {name: proof[name] for name in oracle.EVIDENCE}}
    require(source == {name: fingerprint(root) for name, root in roots.items()}, "Oct16 source drift")
    check = base / "clean/checks/EO-06.json"
    check.parent.mkdir(exist_ok=True)
    require(check.parent.resolve(strict=True) == check.parent, "Oct16 check path")
    write(check, receipt)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("server", "client", "evidence", "trusted"):
        cli.add_argument("--" + name, type=Path, required=True)
    cli.add_argument("--expected-build", required=True)
    args = cli.parse_args()
    roots = {name: getattr(args, name).resolve(strict=True) for name in ("server", "client")}
    capture(roots, args.evidence.resolve(strict=True), args.expected_build, args.trusted.resolve(strict=True))


if __name__ == "__main__":
    main()
