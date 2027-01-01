#!/usr/bin/env python3
# 【模块职责】L109 双引擎 Java 反外挂静态扫描门禁 CLI 入口与目录编排器。
# 【上游入口与下游输出】供本地开发与 CI 调用；输出终端红标摘要、SARIF 2.1.0 与 JSON 报告。
# 【线程模型与不变量】严格只读扫描 UTF-8 Java 源码；确定性按路径排序，退出码严格遵守 0/1/2 契约。
# 【安全修改指南】保持默认 --engine auto 无 tree_sitter 时自动无感回退，不修改任何存量代码。
"""Dual-engine Java anti-cheat static scanner CLI and public API."""

from __future__ import annotations

import argparse
from datetime import date, datetime, timezone
from pathlib import Path
import sys
import time
from typing import Any, Sequence

_SCRIPT_DIR = str(Path(__file__).resolve().parent)
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

from l109_baseline import BaselineConfigError, apply_baseline, load_baseline, parse_iso_date
from l109_ir import FileIR, Finding, ScanReport, parse_java_python
from l109_reporters import (
    build_json_report,
    build_sarif_report,
    format_terminal_report,
    write_json_file,
)
from l109_rules_engine import RuleMeta, RulesConfigError, evaluate_file_ir, load_rules
from l109_ts_adapter import TreeSitterUnavailableError, load_tree_sitter_java, parse_java_tree_sitter
from l109_unified_dispatch import scan_files_unified

DEFAULT_RULES_PATH = Path(__file__).resolve().parent / "l109_rules_pr1468.json"


def resolve_engine(engine_choice: str) -> tuple[str, Any]:
    if engine_choice == "python":
        return "python_fallback", None
    try:
        parser = load_tree_sitter_java()
        return "tree_sitter", parser
    except TreeSitterUnavailableError:
        if engine_choice == "auto":
            return "python_fallback", None
        raise


def collect_java_files(root: Path) -> list[Path]:
    if root.is_file():
        return [root] if root.suffix == ".java" else []
    files = [p for p in root.rglob("*.java") if p.is_file()]
    files.sort(key=lambda p: p.as_posix())
    return files


def scan_file(
    file_path: Path,
    base_dir: Path,
    rules: dict[str, RuleMeta],
    engine_name: str,
    ts_parser: Any = None,
) -> list[Finding]:
    source = file_path.read_text(encoding="utf-8", errors="replace")
    try:
        rel_path = file_path.resolve().relative_to(base_dir.resolve()).as_posix()
    except ValueError:
        rel_path = file_path.name
    file_ir: FileIR
    if engine_name == "tree_sitter" and ts_parser is not None:
        file_ir = parse_java_tree_sitter(source, rel_path, ts_parser)
    else:
        file_ir = parse_java_python(source, rel_path)
    return evaluate_file_ir(file_ir, rules)


def scan_directory(
    root: Path,
    rules: dict[str, RuleMeta],
    engine_choice: str = "auto",
    baseline_path: Path | None = None,
    as_of: date | None = None,
    ruleset: str = "unified",
    files: Sequence[Path] | None = None,
) -> ScanReport:
    start = time.perf_counter()
    effective_date = as_of or datetime.now(timezone.utc).date()
    engine_used, ts_parser = resolve_engine(engine_choice)
    java_files = list(files) if files is not None else collect_java_files(root)
    base_dir = root.parent if root.is_file() else root
    if ruleset == "legacy_ir":
        all_findings: list[Finding] = []
        for java_file in java_files:
            all_findings.extend(scan_file(java_file, base_dir, rules, engine_used, ts_parser))
        all_findings.sort(key=lambda f: (f.path, f.line, f.column, f.rule_id))
    else:
        all_findings = scan_files_unified(java_files, base_dir, rules, engine_used)
    baseline_errors = []
    if baseline_path is not None:
        entries, baseline_errors = load_baseline(baseline_path, effective_date)
        apply_baseline(all_findings, entries)
    duration_ms = (time.perf_counter() - start) * 1000.0
    return ScanReport(
        engine_used=engine_used,
        root=root.as_posix(),
        as_of=effective_date.isoformat(),
        files_scanned=len(java_files),
        duration_ms=duration_ms,
        findings=all_findings,
        baseline_errors=baseline_errors,
    )


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="L109 双引擎 Java 反外挂静态扫描门禁（AC-001 至 AC-006）"
    )
    parser.add_argument(
        "--root",
        default="server-source/src/main/java",
        help="待扫描的 Java 目录或单个文件（默认: server-source/src/main/java）",
    )
    parser.add_argument(
        "--engine",
        choices=("auto", "tree_sitter", "python"),
        default="auto",
        help="解析引擎模式：auto（默认优先 tree_sitter 失败回退）、tree_sitter、python",
    )
    parser.add_argument(
        "--ruleset",
        choices=("unified", "legacy_ir"),
        default="unified",
        help="规则编排模式：unified（默认统一调度领域引擎）或 legacy_ir（旧 IR 回滚路径）",
    )
    parser.add_argument(
        "--rules",
        default=str(DEFAULT_RULES_PATH),
        help="规则元数据注册表 JSON 路径",
    )
    parser.add_argument(
        "--baseline",
        default=None,
        help="可选基线豁免清单 JSON 路径",
    )
    parser.add_argument(
        "--as-of",
        default=None,
        help="基线到期校验基准日期 YYYY-MM-DD（默认当日 UTC）",
    )
    parser.add_argument("--sarif", default=None, help="输出 SARIF 2.1.0 报告路径")
    parser.add_argument("--json", default=None, help="输出结构化 JSON 报告路径")
    parser.add_argument("--no-color", action="store_true", help="禁用终端 ANSI 颜色转义")
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    root = Path(args.root)
    if not root.exists():
        print(f"[L109] 配置错误: 扫描路径不存在: {root}", file=sys.stderr)
        return 2
    try:
        as_of_date = parse_iso_date(args.as_of, "--as-of") if args.as_of else None
        rules = load_rules(Path(args.rules))
        baseline_path = Path(args.baseline) if args.baseline else None
        report = scan_directory(
            root, rules, args.engine, baseline_path, as_of_date, ruleset=args.ruleset
        )
    except (RulesConfigError, BaselineConfigError, TreeSitterUnavailableError, ValueError) as exc:
        print(f"[L109] 配置/引擎错误: {exc}", file=sys.stderr)
        return 2
    if args.json:
        write_json_file(Path(args.json), build_json_report(report))
    if args.sarif:
        write_json_file(Path(args.sarif), build_sarif_report(report, rules))
    sys.stdout.write(format_terminal_report(report, no_color=args.no_color))
    has_active = any(not f.suppressed for f in report.findings)
    return 1 if (has_active or report.baseline_errors) else 0


if __name__ == "__main__":
    raise SystemExit(main())
