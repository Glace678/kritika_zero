"""【模块职责】从代管的原始目录元数据恢复并验收 EO-09，不读归档正文。
【上游入口与下游输出】本地冻结源码、条款和已审核目录；新建私有索引并产生正式观察。
【线程模型与不变量】不复制输入目录；只向新建索引目录与新观察写入，不覆盖。
【安全修改指南】只处理匹配授权 SHA 的全目录；不得使用关卡子集或 tar 外层名录代替。
"""
import argparse
import json
from pathlib import Path
import subprocess
import sys
import time

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_cold_capture import bind
from zenith_cold_book import authentic
from zenith_cold_catalog import CATALOG, EVIDENCE, INVENTORY, LOCATION
from zenith_cold_inputs import require
from zenith_cold_matrix import Context, evaluate, measure
from zenith_cold_run import write


CODE = "EO-09"
REQUIREMENTS = "clean/requirements.json"
BUILD = "clean/build.json"
OBSERVATION = "clean/checks/" + CODE + ".json"


def generate(client, inventory, index):
    require(not index.exists() and index.parent.resolve(strict=True) == index.parent, "new private index")
    cmd = [sys.executable, "-B", "-m", "kritika_client_toolkit.fast_streaming.chd_catalog",
           str(inventory), str(index)]
    start = time.monotonic_ns()
    with subprocess.Popen(cmd, cwd=client, stdout=subprocess.DEVNULL) as proc:
        try:
            proc.wait(timeout=180)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
            raise
    require(proc.returncode == 0, "CHD build failed")
    return {"pid": proc.pid, "start_ns": start, "end_ns": time.monotonic_ns(), "exit": proc.returncode}


def produce(roots, base, expected):
    require(not any(base.is_relative_to(root) for root in roots.values()), "output under source")
    require(not (base / OBSERVATION).exists(), "no observation overwrite")
    proof = bind(base, (CATALOG, REQUIREMENTS, BUILD))
    require(proof[CATALOG] == INVENTORY and proof[BUILD] == expected, "wrong inventory or cold build")
    source = {name: fingerprint(root) for name, root in roots.items()}
    context = Context(base, roots, proof, source, {})
    build = context.read(BUILD)
    require(build["source"] == source, "different cold source")
    clause = authentic(context.read(REQUIREMENTS))[CODE]
    process = generate(roots["client"], context.bound(CATALOG), base / LOCATION)
    proof.update(bind(base, EVIDENCE))
    require(proof[CATALOG] == INVENTORY, "inventory changed")
    require(source == {name: fingerprint(root) for name, root in roots.items()}, "source changed")
    row = dict(process, name=CODE, contract=clause["sha256"], source=source, build=expected,
               measured=True, evidence_hashes={name: proof[name] for name in EVIDENCE},
               values=evaluate(CODE, context))
    write(base / OBSERVATION, row)
    proof.update(bind(base, (OBSERVATION,)))
    measure(CODE, clause, expected, context)
    return {"proof": proof, "observation": OBSERVATION, "scope": "EO-09 exact index only"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("server", "client", "evidence"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--expected-build", required=True)
    args = parser.parse_args()
    roots = {k: getattr(args, k).resolve(strict=True) for k in ("server", "client")}
    print(json.dumps(produce(roots, args.evidence.resolve(strict=True), args.expected_build), allow_nan=False))


if __name__ == "__main__":
    main()
