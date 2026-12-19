"""【模块职责】在全新证据目录采集正式本地 Fisher 实验。
【上游入口与下游输出】接受真实源、已冷编证据根和精确 build SHA，返回可重算 EO-12 检查行。
【线程模型与不变量】只能绑定本地可信 JDK，运行顺序固定，输出不能覆盖旧证据。
【安全修改指南】不是原版 Boss 实战认证，不在读证阶段运行任何程序。
"""
import argparse
from pathlib import Path
from time import monotonic_ns

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_cold_capture import bind
from zenith_cold_book import authentic
import zenith_cold_fisher_bound as oracle
from zenith_cold_inputs import require
from zenith_cold_matrix import Context
from zenith_cold_run import write


def capture(roots, base, expected, java):
    require(not any(base.is_relative_to(root) for root in roots.values()), "Fisher evidence location")
    proof = bind(base, (*oracle.COLD_FILES, oracle.INDEX))
    require(proof[oracle.BUILD] == expected, "wrong cold build")
    source = {name: fingerprint(root) for name, root in roots.items()}
    context = Context(base, roots, proof, source, {})
    trace = oracle.collect(context, java)
    proof.update(bind(base, oracle.RAW_EVIDENCE))
    values = oracle.evaluate(context)
    clause = authentic(context.read(oracle.INDEX))[oracle.CODE]["sha256"]
    first = trace["build"]
    row = {"pid": first["pid"], "start_ns": first["start_ns"], "end_ns": monotonic_ns(), "exit": 0,
           "name": oracle.CODE, "contract": clause, "source": source, "build": expected, "measured": True,
           "values": values, "evidence_hashes": {name: proof[name] for name in oracle.EVIDENCE}}
    require(source == {name: fingerprint(root) for name, root in roots.items()}, "Fisher source drift")
    check = base / "clean/checks" / (oracle.CODE + ".json")
    check.parent.mkdir(exist_ok=True)
    require(check.parent.resolve(strict=True) == check.parent, "indirect Fisher check directory")
    write(check, row)
    return values


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("server", "client", "evidence", "java"):
        cli.add_argument("--" + name, type=Path, required=True)
    cli.add_argument("--expected-build", required=True)
    args = cli.parse_args()
    roots = {name: getattr(args, name).resolve(strict=True) for name in ("server", "client")}
    capture(roots, args.evidence.resolve(strict=True), args.expected_build, args.java)


if __name__ == "__main__":
    main()
