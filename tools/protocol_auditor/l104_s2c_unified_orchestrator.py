# 【模块职责】统一编排 L104 全部 5 项 S2C 线协议审计子能力并汇总统一报告与热力摘要。
# 【上游入口与下游输出】由 l104_s2c_wire_diff.py 主入口调用，复用 catalog/static/binary/pr1424/pr1430/pr1433 输出统一 JSON。
# 【线程模型与不变量】纯只读扫描与无状态编排；单次全量审计不修改仓库源码或资源表，耗时目标 <= 12 秒。
# 【安全修改指南】调整汇总字段或子维度后同步运行 pytest tools/protocol_auditor/test_l104_*.py -v。

"""Unified orchestrator combining all 5 L104 S2C wire-protocol audit dimensions."""

from __future__ import annotations

from dataclasses import asdict
from pathlib import Path
import sys
import time
from typing import Any, Callable

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l104_s2c_binary_diff import diff_s2c_binary, parse_frame_header
from l104_s2c_catalog import parse_s2c_catalog, resolve_source_roots
from l104_s2c_wire_diff_pr1424 import build_full_report as build_datetime_report
from l104_s2c_wire_diff_pr1427 import (
    audit_repository as run_catalog_cross_audit,
    load_dump_bytes,
    parse_opcode_arg,
)
from l104_s2c_wire_diff_pr1430 import run_audit as run_struct_hdr_audit
from l104_s2c_wire_diff_pr1433 import (
    audit_s2c_payload as audit_float_payload,
    load_s2c_catalog as load_float_catalog,
    scan_protocol_directory as scan_nonfinite_floats,
)


def _resolve_dump_opcode_and_body(
    opcode: int | None, dump_bytes: bytes, framed: bool
) -> tuple[int, bytes]:
    resolved_op = opcode
    body = dump_bytes
    if framed:
        header, _, _ = parse_frame_header(dump_bytes)
        if header is not None and resolved_op is None:
            resolved_op = int(header["opcode"])
        body = dump_bytes[6:] if len(dump_bytes) >= 6 else b""
    if resolved_op is None:
        raise ValueError("Binary dump audit requires --opcode (or --framed with a valid 6-byte header)")
    return resolved_op, body


def _audit_dump_floats(
    catalog_path: Path, opcode: int | None, dump_bytes: bytes | None, framed: bool
) -> dict[str, Any] | None:
    if dump_bytes is None:
        return None
    resolved_op, body = _resolve_dump_opcode_and_body(opcode, dump_bytes, framed)
    float_catalog = load_float_catalog(catalog_path)
    if resolved_op not in float_catalog:
        return None
    return asdict(audit_float_payload(resolved_op, body, float_catalog))


def run_dump_audit(
    repo_root: Path,
    opcode: int | None,
    dump_bytes: bytes,
    framed: bool = False,
    catalog_path: Path | None = None,
) -> dict[str, Any]:
    """Run binary schema diff and non-finite float wire audit on a single S2C dump."""
    resources_dir, _ = resolve_source_roots(repo_root)
    cat_path = catalog_path or (resources_dir / "p12_s2c_catalog.tsv")
    catalog = parse_s2c_catalog(cat_path)
    resolved_op, _ = _resolve_dump_opcode_and_body(opcode, dump_bytes, framed)
    schema = catalog.schemas.get(resolved_op)
    if schema is None:
        raise KeyError(f"Opcode {resolved_op} (0x{resolved_op:04X}) not found in {cat_path.name}")
    binary_diff = diff_s2c_binary(schema, dump_bytes, framed=framed)
    float_wire = _audit_dump_floats(cat_path, resolved_op, dump_bytes, framed)
    float_ok = True if float_wire is None else (len(float_wire["violations"]) == 0)
    return {
        "report_version": "l104_s2c_dump_v1",
        "opcode": resolved_op,
        "opcode_hex": f"0x{resolved_op:04X}",
        "ok": bool(binary_diff["ok"]) and float_ok,
        "binary_diff": binary_diff,
        "nonfinite_float_wire": float_wire,
    }


def _build_unified_summary(
    u16_report: dict[str, Any],
    cross_report: dict[str, Any],
    struct_hdr_report: dict[str, Any],
    datetime_report: dict[str, Any],
    float_report: dict[str, Any],
    binary_diff: dict[str, Any] | None,
) -> dict[str, Any]:
    cross_sum = cross_report["summary"]
    hdr_sum = struct_hdr_report["summary"]
    dt_sum = datetime_report["heatmap_summary"]
    return {
        "catalog_opcode_count": cross_sum["catalog_count"],
        "catalog_parse_error_count": cross_sum["parse_error_count"],
        "max_body_bytes": u16_report["max_body_bytes"],
        "u16_static_finding_count": u16_report["static_finding_count"],
        "high_risk_frame_budget_count": u16_report["high_risk_opcode_count"],
        "struct_hdr_conflict_count": hdr_sum["struct_hdr_conflict_count"],
        "schema_field_drift_count": hdr_sum["schema_field_drift_count"],
        "datetime_timezone_drift_count": dt_sum["datetime_timezone_drift_count"],
        "datetime_wire_fields_verified": dt_sum["datetime_wire_fields_verified"],
        "datetime_wire_baseline_passed": dt_sum["datetime_wire_baseline_passed"],
        "nonfinite_float_file_count": float_report["file_count"],
        "nonfinite_float_line_count": float_report["line_count"],
        "nonfinite_float_call_count": float_report["call_count"],
        "nonfinite_float_pseudo_guard_count": float_report["pseudo_guard_count"],
        "cross_audit_total_findings": cross_sum["total_findings"],
        "binary_diff_ok": None if binary_diff is None else bool(binary_diff["ok"]),
    }


def run_unified_audit(
    repo_root: Path,
    u16_report_fn: Callable[[Path, Path], dict[str, Any]],
    protocol_dir: Path | None = None,
    catalog_path: Path | None = None,
    xml_path: Path | None = None,
    opcode: int | None = None,
    dump_bytes: bytes | None = None,
    framed: bool = False,
) -> dict[str, Any]:
    """Execute all 5 L104 audit dimensions and return a unified structured report."""
    t0 = time.perf_counter()
    resolved_root = repo_root.resolve()
    resources_dir, default_proto = resolve_source_roots(resolved_root)
    proto_dir = (protocol_dir or default_proto).resolve()
    cat_path = (catalog_path or (resources_dir / "p12_s2c_catalog.tsv")).resolve()
    xml_file = (xml_path or (resources_dir / "native_structured_schema.xml")).resolve()

    u16_report = u16_report_fn(proto_dir, cat_path)
    cross_report = run_catalog_cross_audit(resolved_root, opcode=opcode, dump_bytes=dump_bytes, framed=framed)
    struct_hdr_report = run_struct_hdr_audit(cat_path, xml_file, proto_dir, repo_root=resolved_root)
    datetime_report = build_datetime_report(resolved_root)
    float_static_dict = asdict(scan_nonfinite_floats(proto_dir))
    float_wire = _audit_dump_floats(cat_path, opcode, dump_bytes, framed)
    float_dimension = {"static": float_static_dict, "wire": float_wire}

    binary_diff = cross_report.get("binary_diff")
    summary = _build_unified_summary(
        u16_report, cross_report, struct_hdr_report, datetime_report, float_static_dict, binary_diff
    )
    elapsed = round(time.perf_counter() - t0, 4)
    return {
        "report_version": "l104_s2c_unified_v1",
        "repo_root": str(resolved_root),
        "elapsed_seconds": elapsed,
        "summary": summary,
        "heatmap_summary": {
            "by_dimension": {
                "u16_frame_budget": summary["u16_static_finding_count"],
                "catalog_cross_audit": summary["cross_audit_total_findings"],
                "struct_hdr_cross_check": summary["struct_hdr_conflict_count"],
                "datetime_timezone_audit": summary["datetime_timezone_drift_count"],
                "nonfinite_float_audit": summary["nonfinite_float_call_count"],
            },
            "cross_audit_by_category": cross_report["heatmap"]["by_category"],
        },
        "dimensions": {
            "u16_frame_budget": u16_report,
            "catalog_cross_audit": cross_report,
            "struct_hdr_cross_check": struct_hdr_report,
            "datetime_timezone_audit": datetime_report,
            "nonfinite_float_audit": float_dimension,
        },
        "binary_diff": binary_diff,
    }


def format_unified_summary(report: dict[str, Any]) -> str:
    """Format a concise multi-dimension heatmap summary for console output."""
    summary = report["summary"]
    lines = [
        f"[L104 Unified S2C Auditor] opcodes={summary['catalog_opcode_count']} "
        f"parse_errors={summary['catalog_parse_error_count']} "
        f"elapsed={report['elapsed_seconds']}s",
        f"  1. u16 & frame budget (limit={summary['max_body_bytes']}B): "
        f"static_findings={summary['u16_static_finding_count']}, "
        f"high_risk_opcodes={summary['high_risk_frame_budget_count']}",
        f"  2. catalog cross-audit: total_findings={summary['cross_audit_total_findings']}",
        f"  3. struct_hdr 3-source gate: conflicts={summary['struct_hdr_conflict_count']}, "
        f"field_drifts={summary['schema_field_drift_count']}",
        f"  4. Apple::DateTime timezone: drifts={summary['datetime_timezone_drift_count']}, "
        f"wire_fields={summary['datetime_wire_fields_verified']} "
        f"(baseline_ok={summary['datetime_wire_baseline_passed']})",
        f"  5. non-finite float scan: files={summary['nonfinite_float_file_count']}, "
        f"lines={summary['nonfinite_float_line_count']}, calls={summary['nonfinite_float_call_count']}, "
        f"pseudo_guards={summary['nonfinite_float_pseudo_guard_count']}",
    ]
    if report.get("binary_diff") is not None:
        bdiff = report["binary_diff"]
        status = "OK" if bdiff["ok"] else f"MISMATCH({bdiff['first_mismatch']['reason']})"
        lines.append(
            f"  6. binary_diff op={bdiff['opcode_hex']} ({bdiff['message_name']}): "
            f"{status} fields={len(bdiff['fields'])} bytes={bdiff['body_length']}"
        )
    return "\n".join(lines)


__all__ = [
    "format_unified_summary",
    "load_dump_bytes",
    "parse_opcode_arg",
    "run_dump_audit",
    "run_unified_audit",
]
