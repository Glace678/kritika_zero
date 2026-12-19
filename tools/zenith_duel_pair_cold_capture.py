"""【模块职责】采集 EO-15 与 GV-30 共用的同轮 Linux 冷构建双席证据。
【上游入口与下游输出】显式接收已核准的本地编译器和固定输入，写两份独立条款回执。
【线程模型与不变量】先完全核对真实产品与挑战；十二个独立进程串行，拒绝覆盖历史。
【安全修改指南】仅用于本机练习算子，不代表线上、游戏客户端或整体交付。
"""
import argparse
import json
from pathlib import Path

from zenith_camera_cold_capture import bind
from zenith_cold_book import authentic
import zenith_cold_duel_bound as duel
from zenith_cold_inputs import require
from zenith_cold_matrix import Context, measure
from zenith_cold_run import write
from zenith_verified_clauses import signature


def report(code, context, capture, requirement, build):
    first = capture["build"][0]
    last = capture["runs"][-1]
    return {
        "name": code, "contract": requirement["sha256"], "source": context.source,
        "build": build, "exit": 0, "measured": True,
        "pid": first["pid"], "start_ns": first["start_ns"], "end_ns": last["end_ns"],
        "values": duel.evaluate(context, code),
        "evidence_hashes": {name: context.proof[name] for name in duel.EVIDENCE},
    }


def capture_pair(roots, base, approved_build, compiler, java, tape):
    require(not any(base.is_relative_to(path) for path in roots.values()), "output under source")
    paths = {code: "clean/checks/" + code + ".json" for code in duel.CODES}
    for name in paths.values():
        path = base / name
        require(path.parent.resolve(strict=True) == path.parent, "indirect observation folder")
        require(not path.exists() and not path.is_symlink(), "existing historical check")
    proof = bind(base, (*duel.COLD_FILES, duel.INDEX))
    require(proof[duel.BUILD] == approved_build, "wrong approved cold build")
    source = signature(roots)
    context = Context(base, roots, proof, source, {})
    canon = authentic(context.read(duel.INDEX))
    raw = duel.collect(context, compiler, java, tape)
    proof.update(bind(base, duel.RAW_EVIDENCE))
    require(source == signature(roots), "source drift during four-way capture")
    rows = {code: report(code, context, raw, canon[code], approved_build) for code in paths}
    for code, name in paths.items():
        write(base / name, rows[code])
        proof.update(bind(base, (name,)))
        measure(code, canon[code], approved_build, context)
    return {"checks": paths, "source": source, "proof": proof, "formal_release": False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("server", "client", "evidence", "compiler", "java", "tape"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--expected-build", required=True)
    args = parser.parse_args()
    roots = {side: getattr(args, side).resolve(strict=True) for side in ("server", "client")}
    result = capture_pair(roots, args.evidence.resolve(strict=True), args.expected_build,
                          args.compiler, args.java, args.tape)
    print(json.dumps(result, allow_nan=False, sort_keys=True))


if __name__ == "__main__":
    main()
