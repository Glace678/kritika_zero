# 【模块职责】统一 CLI 入口：串联 905 条 S2C 目录解析、源码静态交叉审计与二进制逐字节对拍。
# 【上游入口与下游输出】接受命令行参数，生成结构化 s2c_wire_diff_report.json 与差异热力清单。
# 【线程模型与不变量】单进程只读扫描仓库，仅向用户指定的 --report-out 写入 JSON 报告。
# 【安全修改指南】增减 CLI 参数后同步更新 test_l104_s2c_wire_diff_pr1427.py 中的端到端命令行测试。

#!/usr/bin/env python3
"""Unified S2C static cross-auditor and byte-by-byte binary wire diff CLI."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
import time
from typing import Any, Dict, Optional

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l104_s2c_binary_diff import diff_s2c_binary, parse_frame_header
from l104_s2c_catalog import (
    parse_frame_schedule,
    parse_opcodes_csv,
    parse_s2c_catalog,
    parse_structured_xml,
    resolve_source_roots,
)
from l104_s2c_static_audit import run_static_cross_audit


def parse_opcode_arg(raw: Optional[str]) -> Optional[int]:
    """Parse decimal or 0x-prefixed hex opcode argument."""
    if raw is None:
        return None
    text = raw.strip()
    return int(text, 16) if text.lower().startswith("0x") else int(text, 10)


def load_dump_bytes(dump_hex: Optional[str], dump_bin: Optional[str]) -> Optional[bytes]:
    """Load raw packet bytes from --dump-hex (inline hex or file) or --dump-bin."""
    if dump_bin is not None:
        return Path(dump_bin).read_bytes()
    if dump_hex is not None:
        candidate = Path(dump_hex)
        hex_text = candidate.read_text(encoding="utf-8") if candidate.is_file() else dump_hex
        cleaned = "".join(hex_text.split()).replace("0x", "").replace("0X", "")
        return bytes.fromhex(cleaned)
    return None


def _build_summary(catalog: Any, findings_count: int, heatmap: Dict[str, Any], elapsed: float) -> Dict[str, Any]:
    return {
        "raw_row_count": catalog.raw_row_count,
        "catalog_count": len(catalog.schemas),
        "unique_opcode_count": len(catalog.schemas),
        "duplicate_opcode_count": len(catalog.duplicate_opcodes),
        "parse_error_count": len(catalog.parse_errors),
        "empty_count": catalog.empty_count,
        "field_count": catalog.field_count,
        "struct_hdr_count": catalog.struct_hdr_count,
        "map_count": catalog.map_count,
        "array_count": catalog.array_count,
        "date_time_count": catalog.date_time_count,
        "tag_mismatch_count": catalog.tag_mismatch_count,
        "total_findings": findings_count,
        "severity_counts": heatmap["severity_counts"],
        "elapsed_seconds": elapsed,
    }


def audit_repository(
    repo_root: Path,
    opcode: Optional[int] = None,
    dump_bytes: Optional[bytes] = None,
    framed: bool = False,
) -> Dict[str, Any]:
    """Execute full S2C catalog load, static cross-audit, and optional binary diff."""
    t0 = time.perf_counter()
    resources_dir, protocol_java_dir = resolve_source_roots(repo_root)
    catalog = parse_s2c_catalog(resources_dir / "p12_s2c_catalog.tsv")
    xml_protocols = parse_structured_xml(resources_dir / "native_structured_schema.xml")
    opcodes_csv = parse_opcodes_csv(resources_dir / "opcodes.csv")
    frame_schedule = parse_frame_schedule(resources_dir / "server_frame_schedule.tsv")
    findings, heatmap = run_static_cross_audit(
        repo_root=repo_root,
        resources_dir=resources_dir,
        protocol_java_dir=protocol_java_dir,
        catalog=catalog,
        xml_protocols=xml_protocols,
    )
    binary_diff = _run_optional_binary_diff(catalog.schemas, opcode, dump_bytes, framed)
    elapsed = round(time.perf_counter() - t0, 4)
    java_count = len(list(protocol_java_dir.glob("*.java"))) if protocol_java_dir.is_dir() else 0
    return {
        "summary": _build_summary(catalog, len(findings), heatmap, elapsed),
        "cross_check_stats": {
            "xml_protocol_count": len(xml_protocols),
            "opcodes_csv_s2c_count": len(opcodes_csv),
            "opcodes_csv_matched_catalog": sum(1 for op in opcodes_csv if op in catalog.schemas),
            "schedule_unique_opcodes": len(frame_schedule),
            "schedule_matched_catalog": sum(1 for op in frame_schedule if op in catalog.schemas),
            "java_protocol_files_scanned": java_count,
        },
        "parse_errors": list(catalog.parse_errors),
        "duplicate_opcodes": [dup.to_dict() for dup in catalog.duplicate_opcodes],
        "heatmap": heatmap,
        "findings": [item.to_dict() for item in findings],
        "binary_diff": binary_diff,
    }


def _run_optional_binary_diff(
    schemas: Dict[int, Any],
    opcode: Optional[int],
    dump_bytes: Optional[bytes],
    framed: bool,
) -> Optional[Dict[str, Any]]:
    if dump_bytes is None:
        return None
    resolved_op = opcode
    if resolved_op is None and framed:
        header, _, _ = parse_frame_header(dump_bytes)
        if header is not None:
            resolved_op = header["opcode"]
    if resolved_op is None:
        raise ValueError("Binary dump requires --opcode (or --framed with valid 6-byte header)")
    schema = schemas.get(resolved_op)
    if schema is None:
        raise KeyError(f"Opcode {resolved_op} (0x{resolved_op:04X}) not found in p12_s2c_catalog.tsv")
    return diff_s2c_binary(schema, dump_bytes, framed=framed)


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Unified S2C wire protocol static cross-auditor and binary dump diff tool."
    )
    parser.add_argument("--repo-root", default=".", help="Path to kritika_zero repository root.")
    parser.add_argument(
        "--report-out",
        "--output",
        dest="report_out",
        default="s2c_wire_diff_report.json",
        help="Destination path for JSON audit report.",
    )
    parser.add_argument("--opcode", default=None, help="S2C opcode (decimal or 0xHEX) for binary diff.")
    parser.add_argument("--dump-hex", default=None, help="Inline hex string or path to hex dump file.")
    parser.add_argument("--dump-bin", default=None, help="Path to raw binary S2C dump file.")
    parser.add_argument(
        "--framed",
        action="store_true",
        help="Treat binary dump as 6-byte FrameCodec framed packet ([u16 len][u16 hash][u16 op][body]).",
    )
    parser.add_argument(
        "--fail-on-duplicate-opcode",
        action="store_true",
        help="Exit with non-zero status when duplicate opcodes are present in p12_s2c_catalog.tsv.",
    )
    parser.add_argument(
        "--quiet",
        action="store_true",
        help="Suppress console heatmap summary output.",
    )
    return parser


def format_heatmap_summary(report: Dict[str, Any]) -> str:
    """Format a concise console summary of audit metrics and heatmap."""
    summary = report["summary"]
    lines = [
        f"[L104 S2C Auditor] raw_rows={summary['raw_row_count']} catalog={summary['catalog_count']} "
        f"duplicates={summary['duplicate_opcode_count']} parse_errors={summary['parse_error_count']} "
        f"fields={summary['field_count']} struct_hdr={summary['struct_hdr_count']} "
        f"findings={summary['total_findings']} elapsed={summary['elapsed_seconds']}s",
        "Heatmap by category:",
    ]
    for entry in report["heatmap"]["by_category"]:
        lines.append(f"  - [{entry['max_severity']}] {entry['category']}: {entry['count']}")
    binary_diff = report.get("binary_diff")
    if binary_diff is not None:
        status = "OK" if binary_diff["ok"] else f"MISMATCH({binary_diff['first_mismatch']['reason']})"
        lines.append(
            f"Binary diff op={binary_diff['opcode_hex']} ({binary_diff['message_name']}): "
            f"{status} fields={len(binary_diff['fields'])} bytes={binary_diff['body_length']}"
        )
    return "\n".join(lines)


def main(argv: Optional[list[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    dump_bytes = load_dump_bytes(args.dump_hex, args.dump_bin)
    opcode = parse_opcode_arg(args.opcode)
    report = audit_repository(
        repo_root=Path(args.repo_root),
        opcode=opcode,
        dump_bytes=dump_bytes,
        framed=args.framed,
    )
    out_path = Path(args.report_out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    if not args.quiet:
        print(format_heatmap_summary(report))
    duplicates = report.get("duplicate_opcodes", [])
    if args.fail_on_duplicate_opcode and duplicates:
        for dup in duplicates:
            print(
                f"[ERROR] Duplicate opcode {dup['opcode']} ({dup['message_name']}) at "
                f"L{dup['first_line']} and L{dup['duplicate_line']} "
                f"(onpacket_va: {dup['first_onpacket_va']} vs {dup['duplicate_onpacket_va']}, "
                f"retained L{dup['retained_line']}={dup['retained_onpacket_va']})",
                file=sys.stderr,
            )
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
