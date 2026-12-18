"""【模块职责】在本机已知可信的冷编产物上登记 EO-01，不接受来自回执的命令。
【上游入口与下游输出】双仓路径、原冷编摘要＋证据根；生成 contact 进程证物与矩阵观测。
【线程模型与不变量】仅向新建目录写入。证据包的后续矩阵验证器是只读。
【安全修改指南】仅在本机刚完成冷编且源代码可信时运行，勿对未知供方二进制运行。
"""
import argparse
import json
from pathlib import Path
import time

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_cold_capture import bind
from zenith_cold_book import authentic
from zenith_cold_contact import BUILD, CODE, COLD_FILES, EVIDENCE, RAW_EVIDENCE, TRACE, collect
from zenith_cold_inputs import require
from zenith_cold_matrix import Context, evaluate, measure
from zenith_cold_run import resolve, write


INDEX = "clean/requirements.json"
OBSERVATION = "clean/checks/" + CODE + ".json"


def produce(roots, base, expected):
    require(not any(base.is_relative_to(path) for path in roots.values()), "output under source")
    require(not (base / OBSERVATION).exists(), "existing receipt")
    proof = bind(base, (*COLD_FILES, INDEX))
    require(proof[BUILD] == expected, "wrong trusted cold build")
    source = {name: fingerprint(root) for name, root in roots.items()}
    context = Context(base, roots, proof, source, {})
    requirement = authentic(context.read(INDEX))[CODE]
    start = time.monotonic_ns()
    raw = collect(context, resolve("g++").resolve(strict=True))
    write(base / TRACE, raw)
    proof.update(bind(base, RAW_EVIDENCE))
    require(source == {name: fingerprint(root) for name, root in roots.items()}, "source drift")
    values = evaluate(CODE, context)
    row = {"pid": raw["runs"][0]["pid"], "start_ns": start, "end_ns": time.monotonic_ns(),
           "exit": 0, "name": CODE, "contract": requirement["sha256"], "source": source,
           "build": expected, "measured": True, "values": values,
           "evidence_hashes": {name: proof[name] for name in EVIDENCE}}
    write(base / OBSERVATION, row)
    proof.update(bind(base, (OBSERVATION,)))
    measure(CODE, requirement, expected, context)
    return {"scope": "EO-01/Linux only", "source": source, "proof": proof, "observation": OBSERVATION}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("server", "client", "evidence"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--expected-build", required=True)
    args = parser.parse_args()
    roots = {name: getattr(args, name).resolve(strict=True) for name in ("server", "client")}
    print(json.dumps(produce(roots, args.evidence.resolve(strict=True), args.expected_build), allow_nan=False))


if __name__ == "__main__":
    main()
