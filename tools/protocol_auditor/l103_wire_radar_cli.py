#!/usr/bin/env python3
"""Unified L103 C2S wire-protocol radar CLI facade for Kritika Zero.

【模块职责】作为 L103 线协议差错雷达的单一权威入口，聚合 12 类 C2S 线协议缺陷检测与统一 P0/P1/P2 报告输出。
【上游入口与下游输出】接收 --repo-root/--json-out/--md-out/--fail-on-p0/--fail-on 参数，输出结构化 JSON 与分级 Markdown 报告。
【线程模型与不变量】纯 Python 3 标准库单线程只读扫描，不修改仓库任何文件；全仓扫描耗时 <= 10 秒并覆盖全部 12 类缺陷。
【修改后的验证入口】python3 -m unittest -v tools/protocol_auditor/test_l103_wire_radar_cli.py
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
from typing import Any

AUDITOR_DIR = Path(__file__).resolve().parent
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_c2s_wire_diff_pr1381 as _engine  # noqa: E402

TOOL_NAME = "l103_wire_radar_cli"
SCHEMA_VERSION = "l103.wire_radar.v1"
DEFAULT_TEMPLATE_NAME = "l103_wire_radar_report.md.tmpl"
DEFECT_CLASSES = _engine.DEFECT_CLASSES
SEVERITY_ORDER = _engine.SEVERITY_ORDER
compute_opcode = _engine.compute_opcode
hash16 = _engine.hash16
evaluate_gate = _engine.evaluate_gate


def default_template_path() -> Path:
    """Return the default Markdown template bundled beside this CLI."""
    return Path(__file__).resolve().with_name(DEFAULT_TEMPLATE_NAME)


def resolve_fail_on(fail_on: str, fail_on_p0: bool) -> str:
    """Normalize --fail-on and --fail-on-p0 into a single severity gate."""
    normalized = fail_on.upper()
    if normalized != "NONE":
        return normalized
    if fail_on_p0:
        return "P0"
    return "NONE"


def run_radar(repo_root: Path, fail_on: str = "NONE") -> dict[str, Any]:
    """Execute the 12-class C2S wire audit and return a unified JSON-ready report."""
    resolved_root = repo_root.resolve()
    if not resolved_root.is_dir():
        raise FileNotFoundError(f"Repository root does not exist or is not a directory: {resolved_root}")

    report = _engine.L103C2SWireAuditor(resolved_root).run()
    gate_failed = evaluate_gate(report, fail_on)
    report["tool"] = TOOL_NAME
    report["schema_version"] = SCHEMA_VERSION
    report["defect_classes"] = list(DEFECT_CLASSES)
    report["gate_threshold"] = fail_on
    report["gate_failed"] = gate_failed
    return report


def render_markdown_report(
    report: dict[str, Any],
    template_path: Path | None = None,
    fail_on: str = "NONE",
) -> str:
    """Render the tiered P0/P1/P2 Markdown report from the unified template."""
    tpl_path = template_path or default_template_path()
    if not tpl_path.is_file():
        raise FileNotFoundError(f"Markdown report template not found: {tpl_path}")

    rendered = _engine.render_markdown(report, tpl_path, fail_on=fail_on)
    rendered = rendered.replace("{{tool}}", str(report.get("tool", TOOL_NAME)))
    rendered = rendered.replace("{{schema_version}}", str(report.get("schema_version", SCHEMA_VERSION)))
    return rendered


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    """Parse unified CLI options for the L103 wire radar."""
    parser = argparse.ArgumentParser(
        description="L103 unified 12-class C2S wire-protocol radar CLI for Kritika Zero."
    )
    parser.add_argument(
        "--repo-root",
        default=".",
        help="Path to the repository root to scan (default: current directory).",
    )
    parser.add_argument(
        "--json-out",
        default="",
        help="Optional output path for the structured JSON report.",
    )
    parser.add_argument(
        "--md-out",
        default="",
        help="Optional output path for the P0/P1/P2 tiered Markdown report.",
    )
    parser.add_argument(
        "--template",
        default=str(default_template_path()),
        help="Path to Markdown report template (default: l103_wire_radar_report.md.tmpl).",
    )
    parser.add_argument(
        "--fail-on-p0",
        action="store_true",
        help="Exit non-zero (1) if any P0 finding is detected.",
    )
    parser.add_argument(
        "--fail-on",
        choices=("NONE", "P0", "P1", "P2"),
        default="NONE",
        help="Exit non-zero (1) if findings at or above this severity exist.",
    )
    return parser.parse_args(argv)


def _write_outputs(report: dict[str, Any], args: argparse.Namespace, gate: str) -> None:
    if args.json_out:
        json_path = Path(args.json_out)
        json_path.parent.mkdir(parents=True, exist_ok=True)
        json_path.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    if args.md_out:
        md_text = render_markdown_report(report, Path(args.template), fail_on=gate)
        md_path = Path(args.md_out)
        md_path.parent.mkdir(parents=True, exist_ok=True)
        md_path.write_text(md_text, encoding="utf-8")


def main(argv: list[str] | None = None) -> int:
    """CLI entrypoint returning 0 on pass, 1 on gate failure, 2 on invalid input."""
    args = parse_args(argv)
    gate = resolve_fail_on(args.fail_on, args.fail_on_p0)
    try:
        report = run_radar(Path(args.repo_root), fail_on=gate)
        _write_outputs(report, args, gate)
    except FileNotFoundError as exc:
        print(f"[L103-RADAR] ERROR: {exc}", file=sys.stderr)
        return 2

    sev = report["summary"]["by_severity"]
    metrics = report["metrics"]
    print(
        f"[L103-RADAR] Scanned {metrics['opcodes_c2s_total']} C2S opcodes & "
        f"{metrics['java_files_scanned']} Java files in {report['elapsed_seconds']:.3f}s | "
        f"P0={sev['P0']} P1={sev['P1']} P2={sev['P2']} total={report['summary']['total_findings']} | "
        f"gate={gate}"
    )
    return 1 if report["gate_failed"] else 0


if __name__ == "__main__":
    sys.exit(main())
