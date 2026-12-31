#!/usr/bin/env python3
# 【模块职责】l103 C2S 协议解码安全审计 CLI 入口，内置 P0 越界/OOM 炸弹与 P2 未消费尾字节检测。
# 【上游入口与下游输出】接收 Java 源码目录参数，输出分级 JSON/Markdown 报告并在 --fail-on-p0 模式下返回非零退出码。
# 【线程模型与不变量】单进程只读扫描，不修改目标源码树；严格遵守仅读写 l103_ 专属产物约束。
# 【安全修改指南】修改 CLI 参数或扫描管线后运行 python3 -m unittest discover -s tools/protocol_auditor -p "l103_test_*.py" -v。

from __future__ import annotations

import argparse
from pathlib import Path
import sys
from typing import List, Sequence, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l103_report_renderer_pr1408 import build_json_payload, render_markdown, serialize_json
from l103_wire_rules import (
    Finding,
    RULE_P0_BOUNDS,
    RULE_P0_OOM,
    scan_trailing_bytes,
    scan_unbounded_containers,
    scan_unchecked_bounds,
)


def audit_file(
    file_path: Path, source_root: Path, include_infra_trailing: bool = False
) -> List[Finding]:
    """Run all P0 and P2 rules against a single Java file."""
    rel_path = file_path.relative_to(source_root).as_posix()
    text = file_path.read_text(encoding="utf-8", errors="replace")
    findings: List[Finding] = []
    findings.extend(scan_unbounded_containers(rel_path, text))
    findings.extend(scan_unchecked_bounds(rel_path, text))
    findings.extend(
        scan_trailing_bytes(rel_path, text, include_infra=include_infra_trailing)
    )
    return findings


def audit_directory(
    source_root: Path, include_infra_trailing: bool = False
) -> Tuple[int, List[Finding]]:
    """Scan all Java files under source_root and return (file_count, sorted_findings)."""
    root = source_root.resolve()
    java_files = sorted(root.rglob("*.java"))
    findings: List[Finding] = []
    for java_file in java_files:
        findings.extend(audit_file(java_file, root, include_infra_trailing))
    findings.sort(key=lambda item: (item.severity, item.rule_id, item.file, item.line))
    return len(java_files), findings


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="L103 C2S wire decoder auditor: P0 OOM/bounds & P2 trailing-bytes checks."
    )
    parser.add_argument(
        "--source-root",
        type=Path,
        default=Path("server-source/src/main/java"),
        help="Root directory of Java source files to audit.",
    )
    parser.add_argument(
        "--json-out",
        type=Path,
        default=None,
        help="Optional output path for JSON report.",
    )
    parser.add_argument(
        "--md-out",
        type=Path,
        default=None,
        help="Optional output path for Markdown report.",
    )
    parser.add_argument(
        "--include-infra-trailing",
        action="store_true",
        help="Include protocol/net/handler packages in P2 trailing-bytes scan.",
    )
    parser.add_argument(
        "--fail-on-p0",
        action="store_true",
        help="Exit with code 1 when any P0 OOM or bounds finding is detected.",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if not args.source_root.is_dir():
        print(f"Error: source root not found: {args.source_root}", file=sys.stderr)
        return 2
    files_scanned, findings = audit_directory(
        args.source_root, include_infra_trailing=args.include_infra_trailing
    )
    source_label = args.source_root.as_posix()
    payload = build_json_payload(source_label, files_scanned, findings)
    markdown = render_markdown(source_label, files_scanned, findings)
    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(serialize_json(payload), encoding="utf-8")
    if args.md_out is not None:
        args.md_out.parent.mkdir(parents=True, exist_ok=True)
        args.md_out.write_text(markdown, encoding="utf-8")
    if args.json_out is None and args.md_out is None:
        print(markdown)
    p0_count = sum(
        1 for item in findings if item.rule_id in (RULE_P0_OOM, RULE_P0_BOUNDS)
    )
    if args.fail_on_p0 and p0_count > 0:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
