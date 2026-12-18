"""【模块职责】从本轮冷编服务器和授权地图目录采集 GV-79，不启动真实玩家库。
【上游入口与下游输出】固定双仓、冷编摘要、原版关卡语料和 StageList，输出独立复核证物。
【线程模型与不变量】只读资产，三个独立 JVM 串行，证物只在此前不存在的子目录创建。
【安全修改指南（供人类与轻量 AI 阅读）】不要把解析和触发图投影等同于任一地图实际通关。
"""
import argparse
import json
from pathlib import Path
import time

import zenith_cold_stage as stage
from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_cold_capture import bind
from zenith_cold_book import authentic
from zenith_cold_inputs import require
from zenith_cold_matrix import Context, measure
from zenith_cold_run import resolve, write


INDEX = "clean/requirements.json"
OBS = "clean/checks/" + stage.CODE + ".json"


def capture(roots, base, resources, static, expected):
    require(not any(base.is_relative_to(root) for root in roots.values()), "evidence inside source")
    require(not (base / OBS).exists(), "existing stage observation")
    proof = bind(base, (*stage.COLD_FILES, INDEX))
    require(proof[stage.BUILD] == expected, "wrong cold stage build")
    source = {name: fingerprint(root) for name, root in roots.items()}
    context = Context(base, roots, proof, source, {})
    requirement = authentic(context.read(INDEX))[stage.CODE]
    java = resolve("java").resolve(strict=True)
    javac = resolve("javac").resolve(strict=True)
    start = time.monotonic_ns()
    owner, raw = stage.collect(context, resources, static, java, javac)
    write(base / stage.INPUTS, owner)
    write(base / stage.TRACE, raw)
    proof.update(bind(base, stage.RAW_EVIDENCE))
    require(source == {name: fingerprint(root) for name, root in roots.items()}, "source drift")
    results = stage.evaluate(context)
    proof_bytes = {name: proof[name] for name in stage.EVIDENCE}
    row = dict(pid=raw["runs"][0]["pid"], start_ns=start, end_ns=time.monotonic_ns(), exit=0,
               name=stage.CODE, contract=requirement["sha256"], source=source, build=expected,
               measured=True, values=results, evidence_hashes=proof_bytes)
    write(base / OBS, row)
    proof.update(bind(base, (OBS,)))
    measure(stage.CODE, requirement, expected, context)
    return results


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    for label in ("server", "client", "evidence", "resource", "stage-list"):
        cli.add_argument("--" + label, type=Path, required=True)
    cli.add_argument("--expected-build", required=True)
    args = cli.parse_args()
    roots = {name: getattr(args, name).resolve(strict=True) for name in ("server", "client")}
    base = args.evidence.resolve(strict=True)
    data = capture(roots, base, args.resource.resolve(strict=True), args.stage_list.resolve(strict=True),
                   args.expected_build)
    print(json.dumps(data, sort_keys=True))


if __name__ == "__main__":
    main()
