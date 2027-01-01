# 【模块职责】L104 S2C 线协议唯一权威主入口：统一编排全目录解析、struct_hdr 冲突、浮点 NaN、DateTime 时区、u16 截断与 65529 帧预算及二进制对拍。
# 【上游入口与下游输出】支持 --mode full|u16|dump 与 --full-audit，读取 protocol Java 源码、目录表、XML 与二进制帧，输出统一 JSON 报告与热力摘要。
# 【线程模型与不变量】纯只读分析与无状态帧校验；UTF-16LE 同时约束码元数 <= 65535 且展开字节 <= 65529，向后兼容所有既有导出函数。
# 【安全修改指南】修改扫描规则、统一编排或帧解析后运行 pytest tools/protocol_auditor/test_l104_*.py -v。

"""Unified S2C protocol auditor facade: u16 truncation, 65529 frame budget, and full 5-dimension orchestration."""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re
import struct
import sys
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l104_s2c_unified_orchestrator import (
    format_unified_summary,
    load_dump_bytes,
    parse_opcode_arg,
    run_dump_audit,
    run_unified_audit as _orchestrate_unified_audit,
)

HEADER_LEN = 6
MAX_U16 = 0xFFFF
MAX_FRAME_U16 = 65535
MAX_BODY_BYTES = 65529
KNOWN_STREAM_HASHES = frozenset({0x55E0, 0x73DE, 0xFCAA})
ARRAY_TYPE_TAG = 14652
MAP_TYPE_TAG = 52878
DATETIME_TYPE_TAG = 30425

FIXED_SCALAR_SIZES: dict[str, int] = {
    "bool": 1, "u8": 1, "i8": 1, "u16": 2, "i16": 2, "u32": 4, "i32": 4, "f32": 4,
    "u64": 8, "i64": 8, "f64": 8, "vec2f": 8, "vec3f": 12, "vec4f": 16,
    "struct_hdr": 4, "date_time": 12,
}
MIN_VARIABLE_SIZES: dict[str, int] = {"wstring": 4, "string": 3, "array": 8, "map": 8}

METHOD_DECL_RE = re.compile(
    r"^\s*(?:(?:public|private|protected|static|final|synchronized)\s+)*"
    r"[\w<>\[\], ?]+\s+(?P<name>[A-Za-z_]\w*)\s*\((?P<rest>.*)$"
)
U16_LEN_CALL_RE = re.compile(
    r"\b(?:u16|writeShort|putShort)\s*\((?:[^()]|\(\s*(?:short|int)\s*\))*"
    r"\b(?:length(?:\s*\(\s*\))?|size\s*\(\s*\))[^()]*\)"
)
MANUAL_U16_HI_RE = re.compile(r"(?:>>>|>>)\s*8\s*&\s*(?:0x[fF]{2}|255)\b")
U16_GUARD_RE = re.compile(r"(?:0x[fF]{4}|65535|MAX_U16|MAX_FRAME_U16|&\s*~0x[fF]{4})")
BODY_LIMIT_RE = re.compile(r"bodyLength\s*>\s*(\d+)")
STR_LITERAL_RE = re.compile(r'"(?:[^"\\]|\\.)*"|\'(?:[^\'\\]|\\.)*\'')


@dataclass(frozen=True)
class FieldSpec:
    name: str
    field_type: str
    tag16: int
    type16: int
    indexed_key: str


@dataclass(frozen=True)
class S2cSchema:
    opcode: int
    wave: int
    system_name: str
    message_name: str
    trigger_kind: str
    serialize_va: str
    on_packet_va: str
    fields: tuple[FieldSpec, ...]


@dataclass(frozen=True)
class StaticFinding:
    kind: str
    file: str
    method: str
    line: int
    end_line: int
    snippet: str
    detail: str


@dataclass(frozen=True)
class BudgetReport:
    opcode: int
    message_name: str
    system_name: str
    min_body_bytes: int
    min_frame_bytes: int
    remaining_budget_bytes: int
    container_count: int
    string_count: int
    struct_count: int
    variable_depth: int
    unbounded_container: bool
    high_risk: bool
    risk_level: str


@dataclass(frozen=True)
class WireIssue:
    code: str
    field: str
    offset: int
    message: str


@dataclass(frozen=True)
class WireAuditResult:
    ok: bool
    opcode: int | None
    stream_hash: int | None
    header_total_len: int | None
    actual_frame_len: int
    actual_body_len: int
    parsed_body_offset: int
    issues: tuple[WireIssue, ...]


def _strip_code_noise(line: str) -> str:
    return STR_LITERAL_RE.sub('""', line).split("//", 1)[0]


def _find_method_open_brace(lines: list[str], start_idx: int) -> int | None:
    for pos in range(start_idx, min(len(lines), start_idx + 4)):
        cleaned = _strip_code_noise(lines[pos])
        if ";" in cleaned and "{" not in cleaned:
            return None
        if "{" in cleaned:
            return pos
    return None


def _find_matching_brace(lines: list[str], open_idx: int) -> int:
    depth = 0
    for pos in range(open_idx, len(lines)):
        cleaned = _strip_code_noise(lines[pos])
        depth += cleaned.count("{") - cleaned.count("}")
        if depth <= 0:
            return pos
    return len(lines) - 1


def _extract_java_methods(source_text: str) -> list[tuple[str, str, int, int, list[str]]]:
    lines = source_text.splitlines()
    methods: list[tuple[str, str, int, int, list[str]]] = []
    idx = 0
    while idx < len(lines):
        match = METHOD_DECL_RE.match(lines[idx])
        if not match or lines[idx].strip().startswith(("if", "for", "while", "switch", "catch", "return")):
            idx += 1
            continue
        open_idx = _find_method_open_brace(lines, idx)
        if open_idx is None:
            idx += 1
            continue
        header_text = " ".join(lines[idx : open_idx + 1])
        params = header_text.split("(", 1)[1].split(")", 1)[0] if ")" in header_text else ""
        end_idx = _find_matching_brace(lines, open_idx)
        methods.append((match.group("name"), params, idx + 1, end_idx + 1, lines[idx : end_idx + 1]))
        idx = end_idx + 1
    return methods


def extract_frame_body_limit(protocol_dir: Path) -> int:
    frame_codec = protocol_dir / "FrameCodec.java"
    if not frame_codec.is_file():
        return MAX_BODY_BYTES
    match = BODY_LIMIT_RE.search(frame_codec.read_text(encoding="utf-8"))
    return int(match.group(1)) if match else MAX_BODY_BYTES


def _scan_method_u16_sites(
    file_name: str, method_name: str, params: str, start_line: int, end_line: int, body_lines: list[str]
) -> list[StaticFinding]:
    body_text = "\n".join(body_lines)
    if U16_GUARD_RE.search(body_text):
        return []
    if method_name == "u16" and "int" in params and MANUAL_U16_HI_RE.search(body_text):
        detail = "u16(int) truncates to low 16 bits without 0..0xFFFF range check"
        return [StaticFinding("u16_unbounded_writer", file_name, method_name, start_line, end_line, body_lines[0].strip(), detail)]
    has_u32_shift = ">>> 16" in body_text or ">> 16" in body_text
    findings: list[StaticFinding] = []
    for offset, raw_line in enumerate(body_lines):
        cleaned = _strip_code_noise(raw_line)
        line_no = start_line + offset
        if U16_LEN_CALL_RE.search(cleaned):
            detail = "Direct length/size() write to u16/short without 0xFFFF bounds check"
            findings.append(StaticFinding("u16_unbounded_length_write", file_name, method_name, line_no, end_line, raw_line.strip(), detail))
        elif not has_u32_shift and MANUAL_U16_HI_RE.search(cleaned) and (".length" in cleaned or ".size()" in cleaned):
            detail = "Manual 16-bit LE length write without 0xFFFF bounds check"
            findings.append(StaticFinding("u16_unbounded_length_write", file_name, method_name, line_no, end_line, raw_line.strip(), detail))
    return findings


def scan_u16_truncation(protocol_dir: Path) -> list[StaticFinding]:
    findings: list[StaticFinding] = []
    for java_file in sorted(protocol_dir.glob("*.java")):
        text = java_file.read_text(encoding="utf-8")
        for method_name, params, start_line, end_line, body_lines in _extract_java_methods(text):
            findings.extend(_scan_method_u16_sites(java_file.name, method_name, params, start_line, end_line, body_lines))
    return findings


def scan_encode_fields_budget_guard(protocol_dir: Path, max_body_bytes: int | None = None) -> list[StaticFinding]:
    limit = max_body_bytes if max_body_bytes is not None else extract_frame_body_limit(protocol_dir)
    target = protocol_dir / "P12ValueFields.java"
    if not target.is_file():
        return []
    methods = {name: (start, end, body) for name, _, start, end, body in _extract_java_methods(target.read_text(encoding="utf-8"))}
    if "encodeFields" not in methods:
        return []
    start_line, span_end, body_lines = methods["encodeFields"]
    combined_lines = list(body_lines)
    for helper in ("writeField", "writeArrayField", "writeMapField"):
        if helper in methods:
            span_end = max(span_end, methods[helper][1])
            combined_lines.extend(methods[helper][2])
    combined_text = "\n".join(combined_lines)
    if str(limit) in combined_text or "FrameCodec" in combined_text:
        return []
    detail = f"encodeFields lacks pre-check against FrameCodec.packetBuffer {limit}-byte body limit"
    return [StaticFinding("missing_frame_budget_precheck", "P12ValueFields.java", "encodeFields", start_line, span_end, body_lines[0].strip(), detail)]


def run_static_audit(protocol_dir: Path) -> list[StaticFinding]:
    limit = extract_frame_body_limit(protocol_dir)
    return scan_u16_truncation(protocol_dir) + scan_encode_fields_budget_guard(protocol_dir, limit)


def _parse_field_specs(raw_spec: str) -> tuple[FieldSpec, ...]:
    if not raw_spec or raw_spec in {"EMPTY", "NONE"}:
        return ()
    specs: list[FieldSpec] = []
    for index, token in enumerate(raw_spec.split(";")):
        name, field_type, tag_raw, type_raw = token.split("|")
        specs.append(FieldSpec(name, field_type, int(tag_raw), int(type_raw), f"{name}_{index}"))
    return tuple(specs)


def load_s2c_catalog(catalog_path: Path) -> dict[int, S2cSchema]:
    schemas: dict[int, S2cSchema] = {}
    for raw_line in catalog_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) != 8:
            raise ValueError(f"Malformed S2C catalog row (expected 8 columns): {line}")
        opcode = int(cols[0])
        schemas[opcode] = S2cSchema(opcode, int(cols[1]), cols[2], cols[3], cols[4], cols[5], cols[6], _parse_field_specs(cols[7]))
    return schemas


def _classify_risk(high_risk: bool, string_count: int) -> str:
    if high_risk:
        return "HIGH"
    return "MEDIUM" if string_count > 0 else "LOW"


def evaluate_schema_budget(schema: S2cSchema, max_body_bytes: int = MAX_BODY_BYTES) -> BudgetReport:
    min_body = 0
    containers = 0
    strings = 0
    structs = 0
    max_var_depth = 0
    for field in schema.fields:
        ftype = field.field_type
        if ftype in FIXED_SCALAR_SIZES:
            min_body += FIXED_SCALAR_SIZES[ftype]
            if ftype == "struct_hdr":
                structs += 1
            continue
        min_body += MIN_VARIABLE_SIZES[ftype]
        max_var_depth = max(max_var_depth, structs + 1)
        if ftype in {"array", "map"}:
            containers += 1
        else:
            strings += 1
    unbounded_container = containers > 0
    high_risk = unbounded_container or min_body > max_body_bytes
    return BudgetReport(
        schema.opcode, schema.message_name, schema.system_name, min_body, HEADER_LEN + min_body,
        max_body_bytes - min_body, containers, strings, structs, max_var_depth,
        unbounded_container, high_risk, _classify_risk(high_risk, strings),
    )


def evaluate_catalog_budgets(schemas: dict[int, S2cSchema], max_body_bytes: int = MAX_BODY_BYTES) -> list[BudgetReport]:
    return [evaluate_schema_budget(schemas[op], max_body_bytes) for op in sorted(schemas)]


def validate_utf16_wstring_bounds(
    code_units: int, body_offset: int = 0, max_body_bytes: int = MAX_BODY_BYTES
) -> list[WireIssue]:
    issues: list[WireIssue] = []
    if code_units < 1:
        issues.append(WireIssue("wstring_empty_length", "wstring", body_offset, f"UTF-16LE code_units={code_units} < 1"))
    if code_units > MAX_U16:
        issues.append(WireIssue("wstring_code_units_u16_overflow", "wstring", body_offset, f"UTF-16LE code_units={code_units} > {MAX_U16}"))
    expanded = body_offset + 2 + code_units * 2
    if expanded > max_body_bytes:
        issues.append(WireIssue("wstring_byte_budget_overflow", "wstring", body_offset, f"UTF-16LE expanded bytes ({expanded}) exceed {max_body_bytes}-byte limit"))
    return issues


def validate_narrow_string_bounds(
    byte_count: int, body_offset: int = 0, max_body_bytes: int = MAX_BODY_BYTES
) -> list[WireIssue]:
    issues: list[WireIssue] = []
    if byte_count < 1:
        issues.append(WireIssue("string_empty_length", "string", body_offset, f"narrow string byte_count={byte_count} < 1"))
    if byte_count > MAX_U16:
        issues.append(WireIssue("string_length_u16_overflow", "string", body_offset, f"narrow string byte_count={byte_count} > {MAX_U16}"))
    expanded = body_offset + 2 + byte_count
    if expanded > max_body_bytes:
        issues.append(WireIssue("string_byte_budget_overflow", "string", body_offset, f"narrow string expanded bytes ({expanded}) exceed {max_body_bytes}-byte limit"))
    return issues


def build_wire_frame(
    opcode: int, body: bytes, stream_hash: int = 0x55E0, header_total_len: int | None = None
) -> bytes:
    total = (HEADER_LEN + len(body)) if header_total_len is None else header_total_len
    return struct.pack("<HHH", total & MAX_U16, stream_hash & MAX_U16, opcode & MAX_U16) + body


def _parse_wstring_field(
    body: bytes, pos: int, field: FieldSpec, max_body_bytes: int, issues: list[WireIssue]
) -> int | None:
    if pos + 2 > len(body):
        issues.append(WireIssue("field_truncated", field.name, pos, "Truncated wstring length prefix"))
        return None
    code_units = struct.unpack_from("<H", body, pos)[0]
    for bound_issue in validate_utf16_wstring_bounds(code_units, pos, max_body_bytes):
        issues.append(WireIssue(bound_issue.code, field.name, pos, bound_issue.message))
    end = pos + 2 + code_units * 2
    if end > len(body):
        as_bytes_end = pos + 2 + code_units
        is_byte_drift = code_units >= 2 and code_units % 2 == 0 and as_bytes_end <= len(body) and body[as_bytes_end - 2 : as_bytes_end] == b"\x00\x00"
        if is_byte_drift:
            issues.append(WireIssue("string_width_drift", field.name, pos, f"wstring prefix={code_units} matches UTF-16LE byte count instead of code units"))
        else:
            issues.append(WireIssue("wstring_truncated", field.name, pos, f"wstring requires {code_units * 2} bytes, remaining={len(body) - pos - 2}"))
        return None
    if code_units >= 1 and body[end - 2 : end] != b"\x00\x00":
        issues.append(WireIssue("u16_length_wraparound_or_unterminated", field.name, pos, f"wstring code_units={code_units} missing UTF-16LE null terminator"))
    return end


def _parse_narrow_string_field(
    body: bytes, pos: int, field: FieldSpec, max_body_bytes: int, issues: list[WireIssue]
) -> int | None:
    if pos + 2 > len(body):
        issues.append(WireIssue("field_truncated", field.name, pos, "Truncated narrow string length prefix"))
        return None
    byte_count = struct.unpack_from("<H", body, pos)[0]
    for bound_issue in validate_narrow_string_bounds(byte_count, pos, max_body_bytes):
        issues.append(WireIssue(bound_issue.code, field.name, pos, bound_issue.message))
    end = pos + 2 + byte_count
    if end > len(body):
        issues.append(WireIssue("string_truncated", field.name, pos, f"narrow string requires {byte_count} bytes, remaining={len(body) - pos - 2}"))
        return None
    raw = body[pos + 2 : end]
    if not raw or raw[-1] != 0:
        issues.append(WireIssue("u16_length_wraparound_or_unterminated", field.name, pos, f"narrow string byte_count={byte_count} missing null terminator"))
    elif len(raw) >= 4 and raw[-2] == 0 and raw[1::2].count(0) >= len(raw) // 2:
        issues.append(WireIssue("string_width_drift", field.name, pos, "narrow string payload contains UTF-16LE null-padded bytes"))
    return end


def _parse_container_field(body: bytes, pos: int, field: FieldSpec, issues: list[WireIssue]) -> int | None:
    if pos + 8 > len(body):
        issues.append(WireIssue("field_truncated", field.name, pos, f"Truncated {field.field_type} container header"))
        return None
    tag16, type16, count = struct.unpack_from("<HHI", body, pos)
    expected_type = ARRAY_TYPE_TAG if field.field_type == "array" else MAP_TYPE_TAG
    if tag16 != field.tag16 or type16 != expected_type:
        issues.append(WireIssue("container_header_mismatch", field.name, pos, f"Expected ({field.tag16}, {expected_type}), got ({tag16}, {type16})"))
    if count > MAX_U16:
        issues.append(WireIssue("container_count_u16_overflow", field.name, pos, f"Container count={count} exceeds u16 limit {MAX_U16}"))
    return pos + 8


def _parse_fixed_field(body: bytes, pos: int, field: FieldSpec, issues: list[WireIssue]) -> int | None:
    size = FIXED_SCALAR_SIZES[field.field_type]
    if pos + size > len(body):
        issues.append(WireIssue("field_truncated", field.name, pos, f"{field.field_type} needs {size} bytes, remaining={len(body) - pos}"))
        return None
    if field.field_type in {"struct_hdr", "date_time"}:
        tag16, type16 = struct.unpack_from("<HH", body, pos)
        expected_type = DATETIME_TYPE_TAG if field.field_type == "date_time" else field.type16
        if tag16 != field.tag16 or type16 != expected_type:
            issues.append(WireIssue("header_tag_mismatch", field.name, pos, f"Expected ({field.tag16}, {expected_type}), got ({tag16}, {type16})"))
    return pos + size


def _parse_body_fields(body: bytes, schema: S2cSchema, max_body_bytes: int, issues: list[WireIssue]) -> int:
    pos = 0
    for field in schema.fields:
        if field.field_type == "wstring":
            next_pos = _parse_wstring_field(body, pos, field, max_body_bytes, issues)
        elif field.field_type == "string":
            next_pos = _parse_narrow_string_field(body, pos, field, max_body_bytes, issues)
        elif field.field_type in {"array", "map"}:
            next_pos = _parse_container_field(body, pos, field, issues)
        else:
            next_pos = _parse_fixed_field(body, pos, field, issues)
        if next_pos is None:
            return pos
        pos = next_pos
    return pos


def _check_frame_header(
    frame_bytes: bytes, expected_opcode: int | None, max_body_bytes: int, issues: list[WireIssue]
) -> tuple[int, int, int]:
    header_total_len, stream_hash, opcode = struct.unpack_from("<HHH", frame_bytes, 0)
    actual_len = len(frame_bytes)
    actual_body_len = actual_len - HEADER_LEN
    if stream_hash not in KNOWN_STREAM_HASHES:
        issues.append(WireIssue("unknown_stream_hash", "_header", 2, f"Unknown stream hash 0x{stream_hash:04X}"))
    if expected_opcode is not None and opcode != expected_opcode:
        issues.append(WireIssue("opcode_mismatch", "_header", 4, f"Expected opcode {expected_opcode}, got {opcode}"))
    if header_total_len < HEADER_LEN:
        issues.append(WireIssue("header_length_too_small", "_header", 0, f"Header total_length={header_total_len} < {HEADER_LEN}"))
    if actual_body_len > max_body_bytes:
        issues.append(WireIssue("frame_body_overflow", "_header", 0, f"Body length {actual_body_len} exceeds {max_body_bytes}-byte limit"))
    if actual_len > MAX_FRAME_U16 and header_total_len == (actual_len & MAX_U16):
        issues.append(WireIssue("frame_header_u16_wraparound", "_header", 0, f"Frame length {actual_len} wrapped to u16 header {header_total_len}"))
    elif actual_len < header_total_len:
        issues.append(WireIssue("frame_truncated", "_header", 0, f"Actual frame length {actual_len} < header total_length {header_total_len}"))
    elif actual_len != header_total_len:
        issues.append(WireIssue("frame_length_mismatch", "_header", 0, f"Actual frame length {actual_len} != header total_length {header_total_len}"))
    return header_total_len, stream_hash, opcode


def audit_wire_frame(
    frame_bytes: bytes,
    schema: S2cSchema | None = None,
    expected_opcode: int | None = None,
    max_body_bytes: int = MAX_BODY_BYTES,
) -> WireAuditResult:
    issues: list[WireIssue] = []
    if len(frame_bytes) < HEADER_LEN:
        issues.append(WireIssue("frame_truncated", "_header", 0, f"Frame length {len(frame_bytes)} < {HEADER_LEN}-byte header"))
        return WireAuditResult(False, None, None, None, len(frame_bytes), 0, 0, tuple(issues))
    target_opcode = schema.opcode if expected_opcode is None and schema is not None else expected_opcode
    header_total_len, stream_hash, opcode = _check_frame_header(frame_bytes, target_opcode, max_body_bytes, issues)
    body = frame_bytes[HEADER_LEN:]
    parsed_offset = len(body)
    if schema is not None:
        parsed_offset = _parse_body_fields(body, schema, max_body_bytes, issues)
        declared_body_len = header_total_len - HEADER_LEN
        if parsed_offset != len(body) or (declared_body_len >= 0 and parsed_offset != declared_body_len):
            issues.append(WireIssue("end_offset_mismatch", "_body", parsed_offset, f"Expanded offset {parsed_offset} vs actual={len(body)}, header={declared_body_len}"))
    return WireAuditResult(not issues, opcode, stream_hash, header_total_len, len(frame_bytes), len(body), parsed_offset, tuple(issues))


def default_repo_paths() -> tuple[Path, Path]:
    repo_root = Path(__file__).resolve().parents[2]
    return (
        repo_root / "server-source" / "src" / "main" / "java" / "org" / "jfzr" / "protocol",
        repo_root / "server-source" / "src" / "main" / "resources" / "p12_s2c_catalog.tsv",
    )


def build_audit_report(protocol_dir: Path, catalog_path: Path) -> dict[str, object]:
    max_body_bytes = extract_frame_body_limit(protocol_dir)
    static_findings = run_static_audit(protocol_dir)
    budgets = evaluate_catalog_budgets(load_s2c_catalog(catalog_path), max_body_bytes)
    high_risk = [item for item in budgets if item.high_risk]
    return {
        "max_body_bytes": max_body_bytes,
        "static_finding_count": len(static_findings),
        "static_findings": [asdict(item) for item in static_findings],
        "catalog_opcode_count": len(budgets),
        "high_risk_opcode_count": len(high_risk),
        "max_min_body_bytes": max((item.min_body_bytes for item in budgets), default=0),
        "high_risk_sample": [asdict(item) for item in high_risk[:20]],
    }


def run_unified_audit(
    repo_root: Path | None = None,
    protocol_dir: Path | None = None,
    catalog_path: Path | None = None,
    xml_path: Path | None = None,
    opcode: int | None = None,
    dump_bytes: bytes | None = None,
    framed: bool = False,
) -> dict[str, Any]:
    """Run all 5 L104 S2C audit dimensions and return the unified report dictionary."""
    resolved_root = (repo_root or Path(__file__).resolve().parents[2]).resolve()
    return _orchestrate_unified_audit(
        repo_root=resolved_root,
        u16_report_fn=build_audit_report,
        protocol_dir=protocol_dir,
        catalog_path=catalog_path,
        xml_path=xml_path,
        opcode=opcode,
        dump_bytes=dump_bytes,
        framed=framed,
    )


def _build_cli_parser() -> argparse.ArgumentParser:
    default_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(
        description="Unified L104 S2C wire protocol auditor (u16/frame budget, catalog, struct_hdr, DateTime, float, binary diff)."
    )
    parser.add_argument("--mode", choices=("full", "u16", "dump"), default="full")
    parser.add_argument("--full-audit", action="store_true", help="Alias for --mode full (run all 5 audit dimensions).")
    parser.add_argument("--repo-root", type=Path, default=default_root)
    parser.add_argument("--protocol-dir", type=Path, default=None)
    parser.add_argument("--catalog", type=Path, default=None)
    parser.add_argument("--xml", type=Path, default=None)
    parser.add_argument("--output", "--report-out", dest="output", type=Path, default=None)
    parser.add_argument("--opcode", default=None, help="S2C opcode (decimal or 0xHEX) for binary diff.")
    parser.add_argument("--dump-hex", default=None, help="Inline hex string or path to hex dump file.")
    parser.add_argument("--dump-bin", default=None, help="Path to raw binary S2C dump file.")
    parser.add_argument("--framed", action="store_true", help="Treat dump as 6-byte FrameCodec framed packet.")
    parser.add_argument("--json", action="store_true", dest="as_json")
    parser.add_argument("--quiet", action="store_true")
    return parser


def _write_or_print_output(report: dict[str, Any], args: argparse.Namespace, mode: str) -> None:
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.as_json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return
    if args.quiet:
        return
    if mode == "u16":
        print(
            f"S2C Audit: limit={report['max_body_bytes']}B, static_findings={report['static_finding_count']}, "
            f"catalog_opcodes={report['catalog_opcode_count']}, high_risk_opcodes={report['high_risk_opcode_count']}"
        )
    elif mode == "dump":
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print(format_unified_summary(report))


def main(argv: list[str] | None = None) -> int:
    args = _build_cli_parser().parse_args(argv)
    mode = "full" if args.full_audit else args.mode
    default_proto, default_catalog = default_repo_paths()
    dump_bytes = load_dump_bytes(args.dump_hex, args.dump_bin)
    opcode = parse_opcode_arg(args.opcode)

    if mode == "u16":
        report: dict[str, Any] = build_audit_report(
            args.protocol_dir or default_proto,
            args.catalog or default_catalog,
        )
    elif mode == "dump":
        if dump_bytes is None:
            raise ValueError("--mode dump requires --dump-hex or --dump-bin")
        report = run_dump_audit(
            repo_root=args.repo_root.resolve(),
            opcode=opcode,
            dump_bytes=dump_bytes,
            framed=args.framed,
            catalog_path=args.catalog,
        )
    else:
        report = run_unified_audit(
            repo_root=args.repo_root.resolve(),
            protocol_dir=args.protocol_dir,
            catalog_path=args.catalog,
            xml_path=args.xml,
            opcode=opcode,
            dump_bytes=dump_bytes,
            framed=args.framed,
        )
    _write_or_print_output(report, args, mode)
    return 0


if __name__ == "__main__":
    sys.exit(main())
