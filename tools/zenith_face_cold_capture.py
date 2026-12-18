"""【模块职责】从本地可信工坊 EDT 采集未量化的三组 EO-07 数值数组。
【上游入口与下游输出】仅接受本轮双仓及可信编译回执，输出固定绑定的冷矩阵子件。
【线程模型与不变量】三次新进程、仅新隔离目录、固定脚本入口；不接收数据包中的指令。
【安全修改指南】不要把原创掩码说成商业原脸；复查工具仅重算数组，不调用这个采集器。
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import time

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from zenith_camera_witness_verify import cold_product
from zenith_cold_book import authentic
from zenith_cold_inputs import original, require
import zenith_cold_face as face


OBS = "clean/checks/" + face.CODE + ".json"


def uniform(signed, fill, numpy):
    try:
        signed(numpy.full((4, 7), fill, dtype=bool))
    except ValueError:
        return 1
    return 0


def worker(client, slot, nonce):
    import numpy as np
    sys.path.insert(0, str(client))
    from zenith.mesh.edt import signed
    from zenith.mesh.uv_atlas import bake_directional

    model = bytes.fromhex(face.source_model(client))
    output = sys.stdout.buffer
    output.write(face.HEADER.pack(b"ZFHEDT01", nonce, model, slot, os.getpid()))
    output.write(bytes(uniform(signed, value, np) for value in (False, True)))
    masks = face.fixtures(nonce, slot)
    fields, missing = bake_directional(np.asarray(masks[:face.PHASES]))
    require(not missing and set(fields) == set(range(face.PHASES)), "incomplete authored turn")
    numeric = list(fields.values()) + [signed(mask) for mask in masks[face.PHASES:]]
    for mask, values in zip(masks, numeric, strict=True):
        output.write(mask.astype("u1").tobytes())
        output.write(values.astype("<f8").tobytes())


def launch(base, client, slot, nonce):
    script = Path(__file__).resolve()
    argv = [sys.executable, "-IB", str(script), "--worker", str(client), str(slot), nonce.hex()]
    env = {"PATH": os.defpath, "LC_ALL": "C", "OPENBLAS_NUM_THREADS": "1", "TMPDIR": str(base / face.ROOT)}
    out, err = base / face.RUNS[slot], base / face.LOGS[slot]
    with out.open("xb") as data, err.open("xb") as log:
        start = time.monotonic_ns()
        with subprocess.Popen(argv, cwd=base / face.ROOT, env=env, stdout=data, stderr=log) as process:
            try:
                process.wait(timeout=90)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
                raise
        end = time.monotonic_ns()
    require(process.returncode == 0, "trusted FH capture failed")
    return dict(pid=process.pid, start_ns=start, end_ns=end, exit=process.returncode,
                output=original(out), stderr=original(err))


def collect(context):
    _, finished = cold_product(context)
    require(time.monotonic_ns() >= finished, "different cold monotonic clock")
    model = face.source_model(context.roots["client"])
    nonce = face.challenge_for(context)
    (context.base / face.ROOT).mkdir()
    client = context.roots["client"]
    runs = [launch(context.base, client, slot, nonce) for slot in range(len(face.RUNS))]
    return {"cold_receipt": context.proof[face.BUILD], "challenge": nonce.hex(), "model": model,
            "verifier": original(Path(face.__file__).resolve()), "runs": runs}


def produce(roots, base, expected):
    from zenith_anti_shortcut_gatekeeper import fingerprint
    from zenith_camera_cold_capture import bind
    from zenith_cold_matrix import Context, evaluate, measure
    from zenith_cold_run import write

    require(not any(base.is_relative_to(path) for path in roots.values()), "output under source")
    proof = bind(base, (face.INDEX, *face.COLD_FILES))
    require(proof[face.BUILD] == expected, "different trusted cold build")
    source = {name: fingerprint(root) for name, root in roots.items()}
    context = Context(base, roots, proof, source, {})
    requirement = authentic(context.read(face.INDEX))[face.CODE]
    start = time.monotonic_ns()
    raw = collect(context)
    write(base / face.TRACE, raw)
    proof.update(bind(base, face.RAW_EVIDENCE))
    require(source == {name: fingerprint(root) for name, root in roots.items()}, "source drift")
    values = evaluate(face.CODE, context)
    row = dict(pid=raw["runs"][0]["pid"], start_ns=start, end_ns=time.monotonic_ns(), exit=0,
               name=face.CODE, contract=requirement["sha256"], source=source, build=expected,
               measured=True, values=values, evidence_hashes={name: proof[name] for name in face.EVIDENCE})
    write(base / OBS, row)
    proof.update(bind(base, (OBS,)))
    measure(face.CODE, requirement, expected, context)
    return {"scope": "EO-07 exact FH only", "source": source, "proof": proof, "observation": OBS}


def main():
    if len(sys.argv) == 5 and sys.argv[1] == "--worker":
        worker(Path(sys.argv[2]), int(sys.argv[3]), bytes.fromhex(sys.argv[4]))
        return
    cli = argparse.ArgumentParser(description=__doc__)
    for role in ("server", "client", "evidence"):
        cli.add_argument("--" + role, type=Path, required=True)
    cli.add_argument("--expected-build", required=True)
    args = cli.parse_args()
    root = {name: getattr(args, name).resolve(strict=True) for name in ("server", "client")}
    print(json.dumps(produce(root, args.evidence.resolve(strict=True), args.expected_build), allow_nan=False))


if __name__ == "__main__":
    main()
