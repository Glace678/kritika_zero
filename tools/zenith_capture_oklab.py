"""【模块职责】为当前已冷编双仓重新采集真实 Oklab 数值。
【上游入口与下游输出】只运行经审核钉住的 Node 和 GLES 探针；独立验证器复算读回。
【线程模型与不变量】顺序启动独立进程，谱系、输入和实际计时均落在新隔离目录。
【安全修改指南】拒绝来自证物的命令；不接触商业资源、玩家资料或外网。
"""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import time

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_cold_capture import bind
from zenith_cold_book import authentic
from zenith_cold_inputs import copy_local, digest, original, require
from zenith_cold_matrix import Context
import zenith_cold_oklab_bound as oracle
from zenith_cold_oklab import PINNED
from zenith_cold_run import resolve, write


def tool_environment(client, directory):
    imports = (client, client / "tools", client / "tools/zenith_physics_tests")
    return {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(directory),
            "PYTHONPATH": os.pathsep.join(str(path) for path in imports), "PYTHONDONTWRITEBYTECODE": "1",
            "LIBGL_ALWAYS_SOFTWARE": "1", "EGL_PLATFORM": "surfaceless", "OPENBLAS_NUM_THREADS": "1"}


def run(command, cwd, env, output):
    start = time.monotonic_ns()
    with output.open("xb") as stream, subprocess.Popen(
            command, cwd=cwd, env=env, stdout=stream, stderr=subprocess.PIPE) as proc:
        try:
            _, error = proc.communicate(timeout=60)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.communicate()
            raise
    stop = time.monotonic_ns()
    require(proc.returncode == 0 and not error, f"Oklab software capture failed: {error[:500]!r}")
    return {"pid": proc.pid, "start_ns": start, "end_ns": stop, "exit": proc.returncode,
            "output": original(output)}


def copy(path, target, pin):
    meta = original(path)
    require(meta["sha256"] == pin, "unapproved source bytes")
    with path.open("rb") as raw:
        copy_local(raw, target, meta)


def produce(context, directory, key):
    env = tool_environment(context.roots["client"], directory)
    node = str(resolve("node").resolve(strict=True))
    python = str(Path(sys.executable).resolve(strict=True))
    entries = []
    for slot, seed in enumerate(oracle.seeds(key)):
        js, gles, pixels = (context.base / name for name in oracle.paths(slot))
        sampler = (node, str(directory / "sample.mjs"), str(context.base / oracle.MODULE), str(seed))
        software = (python, "-B", str(directory / "gles.py"), str(js), str(pixels))
        one = run(sampler, directory, env, js)
        two = run(software, directory, env, gles)
        two.update(pixels=original(pixels), from_js=digest(js))
        entries.append([one, two])
    return entries


def capture(roots, base, expected, trusted):
    require(not any(base.is_relative_to(root) for root in roots.values()), "Oklab evidence location")
    proof = bind(base, (*oracle.COLD_FILES, oracle.INDEX))
    require(proof[oracle.BUILD] == expected, "wrong cold build")
    source = {name: fingerprint(root) for name, root in roots.items()}
    context = Context(base, roots, proof, source, {})
    page, _, meta, finished, key = oracle.origins(context)
    directory = base / oracle.ROOT
    require(not directory.exists() and not directory.is_symlink(), "old Oklab evidence present")
    directory.mkdir(parents=True, mode=0o700)
    for name in oracle.CAPTURE:
        copy(trusted / name, directory / name, PINNED[name])
    copy(roots["client"] / oracle.PAGE / "zenith_optics.js",
         base / oracle.MODULE, page["zenith_optics.js"]["sha256"])
    start = time.monotonic_ns()
    require(start >= finished, "Oklab test before cold build")
    runs = produce(context, directory, key)
    write(base / oracle.TRACE, {"source": page, "products": meta, "challenge": key, "runs": runs})
    proof.update(bind(base, oracle.RAW_EVIDENCE))
    values = oracle.evaluate(context)
    clause = authentic(context.read(oracle.INDEX))[oracle.CODE]["sha256"]
    receipt = {"pid": runs[0][0]["pid"], "start_ns": start, "end_ns": time.monotonic_ns(), "exit": 0,
               "name": oracle.CODE, "contract": clause, "source": source, "build": expected, "measured": True,
               "values": values, "evidence_hashes": {name: proof[name] for name in oracle.EVIDENCE}}
    require(source == {name: fingerprint(root) for name, root in roots.items()}, "source drift during capture")
    check = base / "clean/checks/EO-10.json"
    check.parent.mkdir(exist_ok=True)
    require(check.parent.resolve(strict=True) == check.parent, "Oklab check path")
    write(check, receipt)
    return values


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
