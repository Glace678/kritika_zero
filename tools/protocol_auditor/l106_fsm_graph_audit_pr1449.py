#!/usr/bin/env python3
# 【模块职责】L106 PR1449 兼容转发入口，统一委托至主入口 l106_fsm_graph_audit.py 执行 Phase8/9/商城/邮件审计。
# 【上游入口与下游输出】转发 audit_repository、各子路由器审计函数及 CLI 至 l106_fsm_graph_audit。
# 【线程模型与不变量】纯只读转发层，不保留独立解析逻辑副本。
# 【安全修改指南】请直接修改 l106_fsm_graph_audit.py，并运行 test_l106_*.py。
"""Compatibility shim forwarding PR1449 APIs to unified l106_fsm_graph_audit.py."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

_THIS_DIR = Path(__file__).resolve().parent
if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

from l106_fsm_graph_audit import (  # noqa: E402
    MethodDef,
    RouteAudit,
    audit_economy_router_pr1449 as audit_economy_router,
    audit_feature_shop_pr1449 as audit_feature_shop,
    audit_phase8_9_shop_mail as audit_repository,
    audit_phase8_router_pr1449 as audit_phase8_router,
    audit_phase9_router_pr1449 as audit_phase9_router,
    parse_java_int_constants as parse_java_constants,
    parse_pr1449_target_bindings as parse_target_bindings,
    strip_java_comments,
)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L106 FSM Graph Auditor (Phase8/9, Shop & Mail)")
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--json", action="store_true", dest="as_json", help="Output JSON report")
    parser.add_argument("--strict", action="store_true", help="Exit 1 if bypass routes are detected")
    args = parser.parse_args(argv)
    report = audit_repository(args.repo_root)
    if args.as_json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        summary = report["summary"]
        print(f"Indexed={summary['total_indexed']} Vulnerable={summary['total_vulnerable']} Safe={summary['total_safe']}")
    if args.strict and report["summary"]["total_vulnerable"] > 0:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
