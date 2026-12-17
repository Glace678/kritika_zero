#!/usr/bin/env python3
# 【模块职责】冻结双仓源指纹并执行第 24 章十道互不替代的验收检查。
# 【上游入口与下游输出】命令行接受服务端、客户端、证据目录与 JSON 输出；任一失败退出 1。
# 【线程模型与不变量】不执行证据中的命令，不修改源码；每个回执须绑定这一轮源码及独立证物。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 tools/test_zenith_gates.py 验证拒绝分支；新增度量在 zenith_records 中定义。

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
from zipfile import BadZipFile
import sys

from zenith_records import (
    PERFORMANCE, categories, causal, clean, corpus, coverage,
    lint, rollback, timing, verdict,
)
from zenith_property_proofs import assess
from zenith_source_audit import scan_source


def digest(path):
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def fingerprint(root):
    value = hashlib.sha256()
    paths = []
    for path in sorted(root.rglob("*")):
        name = path.relative_to(root)
        if ".git" in name.parts or "__pycache__" in name.parts or not path.is_file():
            continue
        if path.is_symlink():
            raise ValueError(f"unsupported source link: {name}")
        paths.append(name.as_posix())
        value.update(name.as_posix().encode("utf-8") + b"\0")
        value.update(bytes.fromhex(digest(path)))
    if not paths:
        raise ValueError("source tree is empty")
    return value.hexdigest()


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def frozen(evidence, filename, source, *, keep_proof=False):
    if keep_proof:
        from zenith_stock_rollback import load_json, relative
        receipt = evidence / filename
        if receipt.resolve(strict=True) != receipt:
            raise ValueError("indirect receipt")
        index = load_json(receipt)
    else:
        index = read_json(evidence / filename)
    if index["source"] != source:
        raise ValueError("source mismatch")
    proof = index["proof"]
    if not proof:
        raise ValueError("no evidence files")
    for name, expected in proof.items():
        if keep_proof:
            relative(name)
        path = (evidence / name).resolve()
        if keep_proof and (path != evidence / name or not path.is_file()):
            raise ValueError("indirect proof")
        if not path.is_relative_to(evidence) or path == (evidence / filename).resolve():
            raise ValueError("evidence must be a distinct file under evidence root")
        if digest(path) != expected:
            raise ValueError(f"evidence mismatch: {name}")
    if keep_proof:
        return index["data"], proof
    return index["data"]


def inspect_receipt(evidence, filename, source, rule, *, keep_proof=False):
    try:
        data = frozen(evidence, filename, source, keep_proof=keep_proof)
        return rule(data)
    except (ValueError, OSError, TypeError, KeyError, IndexError, AttributeError, BadZipFile) as exc:
        return verdict(False, record=filename, reason=f"{type(exc).__name__}: {exc}")


def source_locks(trees):
    counts = Counter()
    preferences = set()
    for repo, parsed in trees.items():
        for kind, name, line, detail in parsed["issues"]:
            counts[kind] += 1
            if kind == "preference":
                preferences.add(f"{repo}/{name}:{line}:{detail}")
    sound = all(t["trees"] > 0 for t in trees.values()) and not counts["syntax"]
    magic = verdict(sound and not counts["magic"], findings=counts["magic"], syntax=counts["syntax"])
    debt = verdict(sound and not counts["debt"] and not counts["empty"], counts=dict(counts))
    return magic, debt, preferences


def audit(server, client, evidence):
    paths = {"server": server, "client": client}
    before = {key: fingerprint(path) for key, path in paths.items()}
    trees = {key: scan_source(path) for key, path in paths.items()}
    magic, debt, candidates = source_locks(trees)

    def run(name, rule):
        return inspect_receipt(evidence, name, before, rule)

    def measured_rollback(pair):
        data, proof = pair
        return rollback(data, (evidence.resolve(), client.resolve(), proof, digest))

    checks = {
        "01": run("causality.json", lambda data: causal(data, candidates)),
        "02": magic,
        "03": run("FULL_CORPUS_SWEEP_RECEIPT.json", corpus),
        "04": run("reachability.json", coverage),
        "05": debt,
        "06": run("timings.json", lambda data: categories(data, PERFORMANCE, timing)),
        "07": assess(evidence, before),
        "08": run("readability.json", lint),
        "10": inspect_receipt(evidence, "rollback.json", before, measured_rollback, keep_proof=True),
    }
    def measured_delivery(pair):
        from zenith_cold_matrix import Context
        data, proof = pair
        context = Context(evidence.resolve(), paths, proof, before, checks.copy())
        return clean(data, context)

    final = "ZENITH_146_GATES_FINAL_RECEIPT.json"
    checks["09"] = inspect_receipt(evidence, final, before, measured_delivery, keep_proof=True)
    checks = dict(sorted(checks.items()))
    after = {key: fingerprint(path) for key, path in paths.items()}
    stable = before == after
    passing = [k for k, v in checks.items() if v["passed"] and stable]
    return {
        "source": before, "stable": stable, "source_scan": trees,
        "locks": checks, "passing": passing, "exit": int(len(passing) != 10),
    }


def main():
    parser = argparse.ArgumentParser(description="Phase 14 release interlocks")
    parser.add_argument("--server", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--client", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    report = audit(args.server.resolve(), args.client.resolve(), args.evidence.resolve())
    with args.output.open("x", encoding="utf-8", newline="\n") as handle:
        json.dump(report, handle, indent=2, ensure_ascii=False)
        handle.write("\n")
    print("confirmed", report["passing"], "stable", report["stable"], "exit", report["exit"])
    return report["exit"]


if __name__ == "__main__":
    sys.exit(main())
