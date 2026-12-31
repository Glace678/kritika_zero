#!/usr/bin/env python3
# 【模块职责】L106 PR1454 兼容转发入口，统一委托至主入口 l106_fsm_graph_audit.py 执行全服 C2S 路由与 8 类合成跳态图审计。
# 【上游入口与下游输出】转发全部公开符号与 CLI 至 l106_fsm_graph_audit。
# 【线程模型与不变量】纯只读转发层，复用主入口新版 GameHandler/P12/SessionGatewayRouter 解析器。
# 【安全修改指南】请直接修改 l106_fsm_graph_audit.py，并运行 test_l106_*.py。
"""Compatibility shim forwarding PR1454 APIs to unified l106_fsm_graph_audit.py."""

from __future__ import annotations

from pathlib import Path
import sys

_THIS_DIR = Path(__file__).resolve().parent
if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

from l106_fsm_graph_audit import (  # noqa: E402
    ACTIVE_STATES,
    Finding,
    GuardProfile,
    LEGAL_TRANSITIONS,
    P12_TOWN_ONLY_SYSTEMS,
    PHASE9_TOWN_ONLY_SYSTEMS,
    RouteRecord,
    SEVERITY_ORDER,
    STATES,
    StaticFsmAuditor,
    TARGET_JAVA_RELPATHS,
    VIOLATION_DEAD_STATE_COMBAT_REWARD,
    VIOLATION_ENTRY_IN_PROGRESS_BLACKHOLE,
    VIOLATION_IN_STAGE_MAIL_CLAIM,
    VIOLATION_IN_STAGE_P12_ECONOMY,
    VIOLATION_IN_STAGE_PHASE8_9_SHOP,
    VIOLATION_LOADING_STATE_BYPASS,
    VIOLATION_PRE_CHAR_ECONOMY,
    VIOLATION_TOWN_COMBAT_BYPASS,
    VIOLATION_TOWN_STAGE_CLEAR,
    VIOLATION_UNAUTH_STAGE_ENTER,
    audit_repository,
    main,
    render_dot_report as render_dot,
    render_markdown_report as render_markdown,
    render_mermaid_report as render_mermaid,
    write_outputs,
)

if __name__ == "__main__":
    raise SystemExit(main())
