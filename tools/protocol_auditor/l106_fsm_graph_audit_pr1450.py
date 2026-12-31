#!/usr/bin/env python3
# 【模块职责】L106 PR1450 兼容转发入口，统一委托至主入口 l106_fsm_graph_audit.py 执行 StageClear/进图锁调用链审计。
# 【上游入口与下游输出】转发 audit_repository 与 CLI 至 l106_fsm_graph_audit.audit_stage_clear_and_locks。
# 【线程模型与不变量】纯只读转发层，复用主入口的传递调用链追踪以消除已修复 V8 黑洞假阳性。
# 【安全修改指南】请直接修改 l106_fsm_graph_audit.py，并运行 test_l106_*.py。
"""Compatibility shim forwarding PR1450 APIs to unified l106_fsm_graph_audit.py."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

_THIS_DIR = Path(__file__).resolve().parent
if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

from l106_fsm_graph_audit import (  # noqa: E402
    LOCK_FIELD,
    LockFsmEdge as FsmEdge,
    LockSite,
    MethodBlock,
    audit_stage_clear_and_locks as audit_repository,
    strip_java_comments as strip_comments,
)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L106 FSM 进图锁黑洞与城镇 0x3BBF ACK 静态审计器")
    default_root = Path(__file__).resolve().parents[2] / "server-source/src/main/java/org/jfzr"
    parser.add_argument("--java-root", type=Path, default=default_root)
    parser.add_argument("--format", choices=("json", "dot", "mermaid", "all"), default="json")
    parser.add_argument("--dot-out", type=Path, default=None)
    parser.add_argument("--mermaid-out", type=Path, default=None)
    parser.add_argument("--json-out", type=Path, default=None)
    parser.add_argument("--fail-on-findings", action="store_true")
    args = parser.parse_args(argv)
    report = audit_repository(args.java_root)
    if args.dot_out is not None:
        args.dot_out.write_text(str(report["dot"]), encoding="utf-8")
    if args.mermaid_out is not None:
        args.mermaid_out.write_text(str(report["mermaid"]), encoding="utf-8")
    if args.json_out is not None:
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    if args.format == "dot":
        print(report["dot"], end="")
    elif args.format == "mermaid":
        print(report["mermaid"], end="")
    elif args.format == "all":
        summary = {k: v for k, v in report.items() if k not in {"dot", "mermaid"}}
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        print("\n--- GRAPHVIZ DOT ---\n" + str(report["dot"]), end="")
        print("\n--- MERMAID ---\n" + str(report["mermaid"]), end="")
    else:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    return 1 if args.fail_on_findings and report["findings"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
