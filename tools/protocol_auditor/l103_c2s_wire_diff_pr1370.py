#!/usr/bin/env python3
"""L103 C2S/S2C wire-contract auditor for signedness, UTF-16LE wstring, and LE ByteOrder.

Responsibilities:
- Scan Java protocol/feature sources under `server-source/src/main/java` (or a custom root).
- Combine `p12_wire_schemas.tsv` route/field metadata with static decoder rules in
  `l103_wire_audit_rules.py`.
- Emit structured JSON and Markdown audit reports with minimal hex reproduction payloads.
"""

from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import sys
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l103_wire_audit_rules import (  # noqa: E402
    AuditFinding,
    SchemaSignedImpact,
    audit_java_source,
    count_wstring_call_sites,
    parse_p12_schema_signed_impact,
)

DEFAULT_JAVA_REL = Path("server-source/src/main/java")
DEFAULT_SCHEMA_REL = Path("server-source/src/main/resources/p12_wire_schemas.tsv")
DEFAULT_TEMPLATE = SCRIPT_DIR / "l103_report_template_pr1370.md"


def _discover_java_files(scan_root: Path) -> list[Path]:
    if scan_root.is_file() and scan_root.suffix == ".java":
        return [scan_root]
    return sorted(scan_root.rglob("*.java"))


def run_wire_audit(
    repo_root: Path,
    java_dir: Path | None = None,
    schema_tsv: Path | None = None,
) -> dict[str, Any]:
    """Run the full L103 wire signedness, endianness, and UTF-16LE contract audit."""
    repo_root = repo_root.resolve()
    scan_root = (java_dir or (repo_root / DEFAULT_JAVA_REL)).resolve()
    tsv_path = (schema_tsv or (repo_root / DEFAULT_SCHEMA_REL)).resolve()

    schema_impact: SchemaSignedImpact = parse_p12_schema_signed_impact(tsv_path)
    java_files = _discover_java_files(scan_root)
    call_site_counts = count_wstring_call_sites(java_files)

    findings: list[AuditFinding] = []
    for java_file in java_files:
        try:
            rel_path = java_file.relative_to(repo_root).as_posix()
        except ValueError:
            rel_path = java_file.as_posix()
        source_text = java_file.read_text(encoding="utf-8", errors="replace")
        findings.extend(
            audit_java_source(
                rel_path=rel_path,
                source_text=source_text,
                schema_impact=schema_impact,
                call_site_counts=call_site_counts,
            )
        )

    counts_by_rule = Counter(f.rule_id for f in findings)
    return {
        "auditor": "l103_c2s_wire_diff_pr1370",
        "repo_root": repo_root.as_posix(),
        "scanned_files": len(java_files),
        "schema_signed_impact": {
            "total_routes": schema_impact.total_routes,
            "total_fields": schema_impact.total_fields,
            "routes_by_type": schema_impact.routes_by_type,
            "fields_by_type": schema_impact.fields_by_type,
        },
        "call_site_counts": call_site_counts,
        "summary": {
            "total_findings": len(findings),
            "by_rule": dict(sorted(counts_by_rule.items())),
        },
        "findings": [f.to_dict() for f in findings],
    }


def _format_findings_table(findings: list[dict[str, Any]]) -> str:
    if not findings:
        return "_No wire contract violations detected._"
    header = (
        "| Rule ID | Sub-Rule | Location | Symbol | Minimal Repro Hex | Expected vs Actual |\n"
        "| --- | --- | --- | --- | --- | --- |"
    )
    rows = [header]
    for item in findings:
        loc = f"`{item['file']}:L{item['line']}`"
        if item["end_line"] != item["line"]:
            loc = f"`{item['file']}:L{item['line']}-{item['end_line']}`"
        comparison = f"exp: `{item['expected_decoded']}` / act: `{item['actual_decoded']}`"
        rows.append(
            f"| `{item['rule_id']}` | `{item['sub_rule']}` | {loc} | "
            f"`{item['symbol']}` | `{item['repro_hex']}` | {comparison} |"
        )
    return "\n".join(rows)


def _format_findings_details(findings: list[dict[str, Any]]) -> str:
    if not findings:
        return "_No detailed findings._"
    blocks: list[str] = []
    for idx, item in enumerate(findings, start=1):
        loc = (
            f"{item['file']}:L{item['line']}-{item['end_line']}"
            if item["end_line"] != item["line"]
            else f"{item['file']}:L{item['line']}"
        )
        lines = [
            f"### {idx}. `{item['rule_id']}` ({item['sub_rule']}) — `{loc}`",
            f"- **Symbol**: `{item['symbol']}`",
            f"- **Issue**: {item['message']}",
            f"- **Minimal Repro Hex**: `{item['repro_hex']}`",
            f"- **Expected Decoded**: `{item['expected_decoded']}`",
            f"- **Actual Decoded**: `{item['actual_decoded']}`",
        ]
        if item.get("affected_routes") is not None:
            lines.append(
                f"- **Schema Blast Radius**: {item['affected_routes']} routes / "
                f"{item['affected_fields']} signed fields"
            )
        if item.get("call_sites") is not None:
            lines.append(f"- **Repository Call Sites**: {item['call_sites']}")
        if item.get("snippet"):
            lines.append(f"- **Source Snippet**: `{item['snippet']}`")
        blocks.append("\n".join(lines))
    return "\n\n".join(blocks)


def render_markdown_report(report: dict[str, Any], template_path: Path | None = None) -> str:
    """Render the audit report dictionary into Markdown using `l103_report_template_pr1370.md`."""
    tpl_file = template_path or DEFAULT_TEMPLATE
    template = tpl_file.read_text(encoding="utf-8")
    by_rule = report["summary"]["by_rule"]
    schema = report["schema_signed_impact"]
    replacements = {
        "{{SCANNED_FILES}}": str(report["scanned_files"]),
        "{{TOTAL_FINDINGS}}": str(report["summary"]["total_findings"]),
        "{{SIGNEDNESS_COUNT}}": str(by_rule.get("P1_SIGNEDNESS_MISMATCH", 0)),
        "{{WSTRING_COUNT}}": str(by_rule.get("P1_WSTRING_CONTRACT_DRIFT", 0)),
        "{{ENDIANNESS_COUNT}}": str(by_rule.get("P1_ENDIANNESS_MISMATCH", 0)),
        "{{AFFECTED_ROUTES}}": str(schema["total_routes"]),
        "{{AFFECTED_FIELDS}}": str(schema["total_fields"]),
        "{{WSTRING_CALL_SITES}}": str(
            report["call_site_counts"].get("P12WireDecoders.tryReadWideString*", 0)
        ),
        "{{FINDINGS_TABLE}}": _format_findings_table(report["findings"]),
        "{{FINDINGS_DETAILS}}": _format_findings_details(report["findings"]),
    }
    rendered = template
    for key, value in replacements.items():
        rendered = rendered.replace(key, value)
    return rendered


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Audit Java wire decoders for signedness, UTF-16LE wstring, and LE ByteOrder."
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Repository root directory.",
    )
    parser.add_argument(
        "--java-dir",
        type=Path,
        default=None,
        help="Optional override for Java source directory or single file.",
    )
    parser.add_argument(
        "--schema-tsv",
        type=Path,
        default=None,
        help="Optional override for p12_wire_schemas.tsv.",
    )
    parser.add_argument("--json-out", type=Path, default=None, help="Output path for JSON report.")
    parser.add_argument("--md-out", type=Path, default=None, help="Output path for Markdown report.")
    parser.add_argument(
        "--template",
        type=Path,
        default=DEFAULT_TEMPLATE,
        help="Markdown report template path.",
    )
    parser.add_argument(
        "--fail-on-findings",
        action="store_true",
        help="Exit with code 1 when any wire contract violation is found (for CI gating).",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    report = run_wire_audit(
        repo_root=args.repo_root,
        java_dir=args.java_dir,
        schema_tsv=args.schema_tsv,
    )
    if args.json_out:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    if args.md_out:
        args.md_out.parent.mkdir(parents=True, exist_ok=True)
        args.md_out.write_text(render_markdown_report(report, args.template), encoding="utf-8")
    if not args.json_out and not args.md_out:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    if args.fail_on_findings and report["summary"]["total_findings"] > 0:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
