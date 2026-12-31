#!/usr/bin/env python3
# 【模块职责】L106 PR1462 兼容转发入口，统一委托至主入口 l106_fsm_graph_audit.py 执行分发层门禁与覆盖率基线审计。
# 【上游入口与下游输出】转发 run_audit、write_reports 与 CLI 至 l106_fsm_graph_audit.audit_dispatcher_baseline。
# 【线程模型与不变量】纯只读转发层，适配 Target.scenePolicy 与新版 GameHandler.dispatchTarget。
# 【安全修改指南】请直接修改 l106_fsm_graph_audit.py，并运行 test_l106_*.py。
"""Compatibility shim forwarding PR1462 APIs to unified l106_fsm_graph_audit.py."""

from __future__ import annotations

import argparse
import json
import pathlib
import sys
from typing import Any

_THIS_DIR = pathlib.Path(__file__).resolve().parent
if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

from l106_fsm_graph_audit import (  # noqa: E402
    EXPECTED_TARGET_METADATA_GATES,
    audit_dispatcher_baseline as run_audit,
    parse_game_handler_baseline as parse_game_handler_gates,
    parse_opcode_catalog_baseline as parse_opcode_catalog,
    parse_unified_dispatcher_baseline as parse_unified_dispatcher,
    render_dispatcher_markdown as render_markdown_report,
    resolve_server_source,
)


def write_reports(report: dict[str, Any], out_dir: pathlib.Path) -> tuple[pathlib.Path, pathlib.Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    json_path = out_dir / "l106_fsm_audit_report.json"
    md_path = out_dir / "l106_fsm_audit_report.md"
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    md_path.write_text(render_markdown_report(report), encoding="utf-8")
    return json_path, md_path


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L106 read-only static dispatch-gate & FSM graph auditor.")
    parser.add_argument("--repo", required=True, type=pathlib.Path)
    parser.add_argument("--out-dir", required=True, type=pathlib.Path)
    args = parser.parse_args(argv)
    report = run_audit(args.repo)
    json_path, md_path = write_reports(report, args.out_dir)
    summary = {
        "json_report": str(json_path),
        "markdown_report": str(md_path),
        "pre_character_allowed_count": report["pre_character_allowed_count"],
        "loading_allowed_count": report["loading_allowed_count"],
        "total_c2s_routes": report["total_c2s_routes"],
        "character_required_routes": report["character_required_routes"],
        "scene_guard_coverage_pct": report["scene_guard_coverage_pct"],
        "alive_hp_guard_coverage_pct": report["alive_hp_guard_coverage_pct"],
        "second_password_guarded_routes": report["second_password_guarded_routes"],
        "v1_status": report["fsm_analysis"]["synthetic_jump_checks"]["V1"]["status"],
        "v2_status": report["fsm_analysis"]["synthetic_jump_checks"]["V2"]["status"],
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
