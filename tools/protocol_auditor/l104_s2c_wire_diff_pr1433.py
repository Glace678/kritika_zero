# 【模块职责】静态审计 PacketWriter 非有限浮点裸写并对拍 S2C 二进制帧的 IEEE-754 有限性。
# 【上游入口与下游输出】读取 org/jfzr/protocol/*.java 与 p12_s2c_catalog.tsv，输出结构化告警、修复建议与字节偏移。
# 【线程模型与不变量】纯只读静态扫描与无状态二进制解析，不修改任何源码或运行时编解码状态。
# 【安全修改指南】变更解析规则或目录类型后运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_*.py" -v。

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass, field
import json
import math
from pathlib import Path
import re
import struct
import sys
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_PROTOCOL_DIR = REPO_ROOT / "server-source/src/main/java/org/jfzr"
DEFAULT_CATALOG_PATH = REPO_ROOT / "server-source/src/main/resources/p12_s2c_catalog.tsv"

PROTECTED_CODEC_FILES = frozenset({
    "NativeWireCodec.java", "NativeWireFloats.java", "NativeScalarCodec.java",
    "P12ValueFields.java", "NpcSpawnWriter.java",
})

NUMERIC_LITERAL_RE = re.compile(
    r"^[+-]?(?:(?:\d+(?:_\d+)*\.\d*(?:_\d+)*|\.\d+(?:_\d+)*)(?:[eE][+-]?\d+(?:_\d+)*)?[fFdD]?"
    r"|\d+(?:_\d+)*(?:[eE][+-]?\d+(?:_\d+)*)[fFdD]?|\d+(?:_\d+)*[fFdDlL]?"
    r"|0[xX][0-9a-fA-F_]+(?:\.[0-9a-fA-F_]*)?[pP][+-]?\d+[fFdD]?)$"
)
STRING_LITERAL_RE = re.compile(r'^"(?:\\.|[^"\\])*"$')
WIRE_DECL_RE = re.compile(r"\b(?:NativeWireCodec\.)?Wire\s+(\w+)\b")
WIRE_LAMBDA_RE = re.compile(r"\.(?:object|array|map|struct)\s*\([^;\n]*?\(?(\w+)\)?\s*->")
CALL_START_RE = re.compile(r"\.(f32|f64)\s*\(")
RECEIVER_RE = re.compile(r"(\w+)\s*$")
PSEUDO_GUARD_RE = re.compile(r"\bMath\.(?:max|min)\s*\(")
IS_FINITE_RE = re.compile(r"\b(?:Float|Double)\.isFinite\s*\(")
FLOAT_METHOD_DECL_RE = re.compile(
    r"\b(?:public|protected|private)?\s*(?:static\s+)?(?:final\s+)?(?:float|double)\s+"
    r"([A-Za-z_]\w*)\s*\([^)]*\)\s*(?:throws\s+[^{]+)?\{"
)
CLASS_DECL_RE = re.compile(r"\b(?:class|record|enum)\s+([A-Za-z_]\w*)\b")
WRAPPER_CALL_HEAD_RE = re.compile(
    r"^(?:\(\s*(?:float|double)\s*\)\s*)?(?:([A-Za-z_]\w*)\s*\.\s*)?([A-Za-z_]\w*)\s*\("
)

FIXED_SCALARS = {
    "bool": (1, "<B"), "u8": (1, "<B"), "i8": (1, "<b"),
    "u16": (2, "<H"), "i16": (2, "<h"),
    "u32": (4, "<I"), "i32": (4, "<i"),
    "u64": (8, "<Q"), "i64": (8, "<q"),
}
VEC_DIMS = {"vec2f": 2, "vec3f": 3, "vec4f": 4}
ARRAY_TYPE_TAG, MAP_TYPE_TAG, DATETIME_TYPE_TAG = 14652, 52878, 30425


@dataclass(frozen=True)
class FloatCallFinding:
    method: str
    arg: str
    kind: str
    suggestion: str


@dataclass(frozen=True)
class LineAuditFinding:
    file: str
    line: int
    call_count: int
    source: str
    calls: tuple[FloatCallFinding, ...]


@dataclass(frozen=True)
class StaticAuditReport:
    scanned_dir: str
    file_count: int
    line_count: int
    call_count: int
    pseudo_guard_count: int
    findings: tuple[LineAuditFinding, ...]
    by_package: dict[str, dict[str, int]] = field(default_factory=dict)


@dataclass(frozen=True)
class FieldSpec:
    name: str
    field_type: str
    tag16: int
    type16: int


@dataclass(frozen=True)
class S2cSchema:
    opcode: int
    wave: int
    system: str
    message: str
    trigger_kind: str
    fields: tuple[FieldSpec, ...]


@dataclass(frozen=True)
class FloatWireViolation:
    opcode: int
    message: str
    field_name: str
    field_type: str
    byte_offset: int
    raw_bits_hex: str
    classification: str


@dataclass(frozen=True)
class WireAuditResult:
    opcode: int
    message: str
    bytes_parsed: int
    total_bytes: int
    violations: tuple[FloatWireViolation, ...]
    notes: tuple[str, ...]


def _scan_quoted(text: str, start: int, quote: str) -> int:
    i, n = start + 1, len(text)
    while i < n:
        if text[i] == "\\":
            i += 2
            continue
        if text[i] == quote:
            return i + 1
        i += 1
    return n


def strip_java_comments(source: str) -> str:
    """Replace Java comments with spaces while preserving line numbers."""
    out: list[str] = []
    i, n = 0, len(source)
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if ch in ('"', "'"):
            end = _scan_quoted(source, i, ch)
            out.append(source[i:end])
            i = end
            continue
        if ch == "/" and nxt == "/":
            end = source.find("\n", i)
            i = n if end == -1 else end
            continue
        if ch == "/" and nxt == "*":
            end = source.find("*/", i + 2)
            stop = n if end == -1 else end + 2
            out.append("".join("\n" if c == "\n" else " " for c in source[i:stop]))
            i = stop
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _extract_balanced_arg(text: str, open_paren: int) -> tuple[str, int] | None:
    depth, i, n = 0, open_paren, len(text)
    while i < n:
        ch = text[i]
        if ch in ('"', "'"):
            i = _scan_quoted(text, i, ch)
            continue
        if ch == "(":
            depth += 1
        if ch == ")":
            depth -= 1
            if depth == 0:
                return text[open_paren + 1 : i].strip(), i + 1
        i += 1
    return None


def _strip_outer_parens(expr: str) -> str:
    s = expr.strip()
    while s.startswith("(") and s.endswith(")"):
        extracted = _extract_balanced_arg(s, 0)
        if extracted is None or extracted[1] != len(s):
            break
        s = extracted[0].strip()
    return s


def _split_top_level_ternary(expr: str) -> tuple[str, str, str] | None:
    depth, q_pos, i, n = 0, -1, 0, len(expr)
    while i < n:
        ch = expr[i]
        if ch in ('"', "'"):
            i = _scan_quoted(expr, i, ch)
            continue
        if ch in "([{":
            depth += 1
        if ch in ")]}":
            depth -= 1
        if depth == 0 and ch == "?" and q_pos == -1:
            q_pos = i
        if depth == 0 and ch == ":" and q_pos != -1:
            return expr[:q_pos].strip(), expr[q_pos + 1 : i].strip(), expr[i + 1 :].strip()
        i += 1
    return None


def is_pure_numeric_expression(expr: str) -> bool:
    s = _strip_outer_parens(expr)
    if not s:
        return False
    if NUMERIC_LITERAL_RE.match(s):
        return True
    ternary = _split_top_level_ternary(s)
    if ternary is None:
        return False
    return is_pure_numeric_expression(ternary[1]) and is_pure_numeric_expression(ternary[2])


def _is_inline_finite_guard(expr: str) -> bool:
    ternary = _split_top_level_ternary(_strip_outer_parens(expr))
    if ternary is None or not IS_FINITE_RE.search(ternary[0]):
        return False
    fallback = ternary[1] if "!" in ternary[0] else ternary[2]
    return is_pure_numeric_expression(fallback)


def _extract_balanced_block(text: str, open_brace: int) -> tuple[str, int] | None:
    depth, i, n = 0, open_brace, len(text)
    while i < n:
        ch = text[i]
        if ch in ('"', "'"):
            i = _scan_quoted(text, i, ch)
            continue
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return text[open_brace + 1 : i], i + 1
        i += 1
    return None


def _extract_finite_guard_wrappers(clean: str) -> set[str]:
    """Identify same-file float/double helper methods that enforce Float/Double.isFinite."""
    wrappers: set[str] = set()
    for match in FLOAT_METHOD_DECL_RE.finditer(clean):
        extracted = _extract_balanced_block(clean, match.end() - 1)
        if extracted is None:
            continue
        body = extracted[0]
        if not IS_FINITE_RE.search(body):
            continue
        has_throw = bool(re.search(r"\bthrow\b", body))
        has_ternary = "?" in body and ":" in body
        has_if_return = bool(re.search(r"\bif\s*\(", body)) and bool(re.search(r"\breturn\b", body))
        if has_throw or has_ternary or has_if_return:
            wrappers.add(match.group(1))
    return wrappers


def _is_verified_finite_wrapper_call(
    expr: str, finite_wrappers: set[str], local_types: set[str]
) -> bool:
    if not finite_wrappers:
        return False
    s = _strip_outer_parens(expr)
    match = WRAPPER_CALL_HEAD_RE.match(s)
    if match is None:
        return False
    qualifier, method_name = match.group(1), match.group(2)
    if method_name not in finite_wrappers:
        return False
    if qualifier is not None and qualifier != "this" and qualifier not in local_types:
        return False
    extracted = _extract_balanced_arg(s, match.end() - 1)
    return extracted is not None and extracted[1] == len(s)


def _has_preceding_finite_guard(
    lines: list[str], line_idx: int, arg: str, finite_wrappers: set[str] = frozenset()
) -> bool:
    norm_arg = re.sub(r"\s+", "", _strip_outer_parens(arg))
    if not norm_arg:
        return False
    window = "\n".join(lines[max(0, line_idx - 15) : line_idx])
    for match in IS_FINITE_RE.finditer(window):
        extracted = _extract_balanced_arg(window, match.end() - 1)
        if extracted and re.sub(r"\s+", "", _strip_outer_parens(extracted[0])) == norm_arg:
            return True
    for wrapper in finite_wrappers:
        assign_re = re.compile(rf"\b{re.escape(norm_arg)}\s*=\s*(?:\w+\.)?{re.escape(wrapper)}\s*\(")
        call_re = re.compile(rf"\b{re.escape(wrapper)}\s*\(\s*{re.escape(norm_arg)}\b")
        if assign_re.search(window) or call_re.search(window):
            return True
    return False


def _classify_call(method: str, arg: str) -> FloatCallFinding:
    guard_fn = "Float.isFinite" if method == "f32" else "Double.isFinite"
    if PSEUDO_GUARD_RE.search(arg):
        msg = f"Replace NaN-passthrough Math.max/min with {guard_fn}(...) guard before PacketWriter.{method}"
        return FloatCallFinding(method, arg, "pseudo_guard_nan_passthrough", msg)
    return FloatCallFinding(
        method, arg, "unguarded_nonfinite_write", f"Validate {guard_fn}({arg}) before PacketWriter.{method}"
    )


def _should_skip_call(
    clean_lines: list[str],
    idx: int,
    prefix: str,
    arg: str,
    wire_vars: set[str],
    finite_wrappers: set[str],
    local_types: set[str],
) -> bool:
    if not arg or STRING_LITERAL_RE.match(arg):
        return True
    recv = RECEIVER_RE.search(prefix)
    if recv and recv.group(1) in wire_vars:
        return True
    if is_pure_numeric_expression(arg) or _is_inline_finite_guard(arg):
        return True
    if _is_verified_finite_wrapper_call(arg, finite_wrappers, local_types):
        return True
    return _has_preceding_finite_guard(clean_lines, idx, arg, finite_wrappers)


def _scan_line(
    clean_lines: list[str],
    idx: int,
    line: str,
    wire_vars: set[str],
    finite_wrappers: set[str],
    local_types: set[str],
) -> list[FloatCallFinding]:
    results: list[FloatCallFinding] = []
    pos = 0
    while True:
        match = CALL_START_RE.search(line, pos)
        if match is None:
            break
        extracted = _extract_balanced_arg(line, match.end() - 1)
        if extracted is None:
            pos = match.end()
            continue
        arg, pos = extracted
        if not _should_skip_call(
            clean_lines, idx, line[: match.start()], arg, wire_vars, finite_wrappers, local_types
        ):
            results.append(_classify_call(match.group(1), arg))
    return results


def scan_java_source(source: str, rel_path: str) -> list[LineAuditFinding]:
    """Scan a single Java file for unguarded non-literal PacketWriter.f32/f64 writes."""
    if Path(rel_path).name in PROTECTED_CODEC_FILES:
        return []
    if ".f32" not in source and ".f64" not in source:
        return []
    clean = strip_java_comments(source)
    if "NativeWireCodec.Wire" in clean and "PacketWriter" not in clean:
        return []
    wire_vars = set(WIRE_DECL_RE.findall(clean)) | set(WIRE_LAMBDA_RE.findall(clean))
    finite_wrappers = _extract_finite_guard_wrappers(clean)
    local_types = set(CLASS_DECL_RE.findall(clean))
    raw_lines, clean_lines = source.splitlines(), clean.splitlines()
    findings: list[LineAuditFinding] = []
    for idx, line in enumerate(clean_lines):
        calls = _scan_line(clean_lines, idx, line, wire_vars, finite_wrappers, local_types)
        if calls:
            findings.append(LineAuditFinding(rel_path, idx + 1, len(calls), raw_lines[idx].strip(), tuple(calls)))
    return findings


def _top_level_package(rel_path: str) -> str:
    norm = rel_path.replace("\\", "/")
    marker = "org/jfzr/"
    idx = norm.find(marker)
    if idx >= 0:
        rest = norm[idx + len(marker) :]
        parts = rest.split("/")
        return parts[0] if len(parts) > 1 else "root"
    return "other"


def _aggregate_by_package(findings: list[LineAuditFinding]) -> dict[str, dict[str, int]]:
    pkg_files: dict[str, set[str]] = {}
    summary: dict[str, dict[str, int]] = {}
    for item in findings:
        pkg = _top_level_package(item.file)
        pkg_files.setdefault(pkg, set()).add(item.file)
        bucket = summary.setdefault(pkg, {"files": 0, "lines": 0, "calls": 0, "pseudo_guards": 0})
        bucket["lines"] += 1
        bucket["calls"] += item.call_count
        bucket["pseudo_guards"] += sum(1 for c in item.calls if c.kind == "pseudo_guard_nan_passthrough")
    for pkg, files in pkg_files.items():
        summary[pkg]["files"] = len(files)
    return dict(sorted(summary.items()))


def scan_protocol_directory(
    protocol_dir: Path = DEFAULT_PROTOCOL_DIR, root_dir: Path = REPO_ROOT
) -> StaticAuditReport:
    """Scan all Java files under protocol_dir for unguarded PacketWriter float writes."""
    findings: list[LineAuditFinding] = []
    for java_file in sorted(protocol_dir.rglob("*.java")):
        try:
            rel_path = java_file.relative_to(root_dir).as_posix()
        except ValueError:
            rel_path = java_file.name
        findings.extend(scan_java_source(java_file.read_text(encoding="utf-8"), rel_path))
    pseudo = sum(1 for item in findings for c in item.calls if c.kind == "pseudo_guard_nan_passthrough")
    return StaticAuditReport(
        str(protocol_dir),
        len({item.file for item in findings}),
        len(findings),
        sum(item.call_count for item in findings),
        pseudo,
        tuple(findings),
        _aggregate_by_package(findings),
    )


def load_s2c_catalog(catalog_path: Path = DEFAULT_CATALOG_PATH) -> dict[int, S2cSchema]:
    """Load p12_s2c_catalog.tsv keyed by integer S2C opcode."""
    schemas: dict[int, S2cSchema] = {}
    for raw_line in catalog_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) != 8:
            continue
        fields = () if parts[7] in ("", "EMPTY") else tuple(
            FieldSpec(n, t, int(a), int(b)) for n, t, a, b in (f.split("|") for f in parts[7].split(";"))
        )
        op = int(parts[0])
        schemas[op] = S2cSchema(op, int(parts[1]), parts[2], parts[3], parts[4], fields)
    return schemas


def _check_float_field(
    schema: S2cSchema, payload: bytes, offset: int, field_name: str, field_type: str, base_offset: int
) -> tuple[int, FloatWireViolation | None]:
    is_f32 = field_type == "f32"
    raw_bits, = struct.unpack_from("<I" if is_f32 else "<Q", payload, offset)
    val, = struct.unpack_from("<f" if is_f32 else "<d", payload, offset)
    size = 4 if is_f32 else 8
    if math.isfinite(val):
        return offset + size, None
    hex_bits = f"0x{raw_bits:08X}" if is_f32 else f"0x{raw_bits:016X}"
    if math.isnan(val):
        cls = "NaN"
    elif val > 0:
        cls = "+Inf"
    else:
        cls = "-Inf"
    return offset + size, FloatWireViolation(
        schema.opcode, schema.message, field_name, field_type, base_offset + offset, hex_bits, cls
    )


def _advance_nonfloat_field(field: FieldSpec, payload: bytes, offset: int) -> tuple[int, str | None]:
    ftype = field.field_type
    if ftype in FIXED_SCALARS:
        return offset + FIXED_SCALARS[ftype][0], None
    if ftype == "wstring":
        return offset + 2 + struct.unpack_from("<H", payload, offset)[0] * 2, None
    if ftype == "string":
        return offset + 2 + struct.unpack_from("<H", payload, offset)[0], None
    if ftype == "date_time":
        return offset + 12, None
    if ftype == "struct_hdr":
        return offset + 4, None
    if ftype in ("array", "map"):
        count = struct.unpack_from("<HHI", payload, offset)[2]
        note = f"Stopped at non-empty {ftype} field '{field.name}' (count={count})" if count > 0 else None
        return offset + 8, note
    return offset, f"Unsupported field type '{ftype}' on '{field.name}'"


def _audit_vec_field(
    schema: S2cSchema, payload: bytes, offset: int, field: FieldSpec, base_offset: int,
    violations: list[FloatWireViolation],
) -> int:
    for axis in range(VEC_DIMS[field.field_type]):
        offset, violation = _check_float_field(
            schema, payload, offset, f"{field.name}[{axis}]", "f32", base_offset
        )
        if violation is not None:
            violations.append(violation)
    return offset


def audit_s2c_payload(
    opcode: int, payload: bytes, catalog: dict[int, S2cSchema], base_offset: int = 0
) -> WireAuditResult:
    """Audit a binary S2C payload against p12_s2c_catalog.tsv for non-finite floats."""
    if opcode not in catalog:
        raise KeyError(f"Unknown S2C opcode in catalog: {opcode}")
    schema = catalog[opcode]
    offset, violations, notes = 0, [], []
    for field in schema.fields:
        if field.field_type in ("f32", "f64"):
            offset, violation = _check_float_field(
                schema, payload, offset, field.name, field.field_type, base_offset
            )
            if violation is not None:
                violations.append(violation)
            continue
        if field.field_type in VEC_DIMS:
            offset = _audit_vec_field(schema, payload, offset, field, base_offset, violations)
            continue
        offset, stop_note = _advance_nonfloat_field(field, payload, offset)
        if stop_note is not None:
            notes.append(stop_note)
            break
    return WireAuditResult(schema.opcode, schema.message, offset, len(payload), tuple(violations), tuple(notes))


def encode_s2c_payload(opcode: int, values: dict[str, Any], catalog: dict[int, S2cSchema]) -> bytes:
    """Build a synthetic S2C binary payload matching P12ValueFields wire layout."""
    buf = bytearray()
    for field in catalog[opcode].fields:
        _encode_single_field(buf, field, values.get(field.name))
    return bytes(buf)


def _encode_single_field(buf: bytearray, field: FieldSpec, val: Any) -> None:
    ftype = field.field_type
    if ftype in ("f32", "f64"):
        fmt = "<f" if ftype == "f32" else "<d"
        num = 0.0 if val is None else float(val)
        buf.extend(struct.pack(fmt, num))
    if ftype in VEC_DIMS:
        vec = list(val) if val is not None else [0.0] * VEC_DIMS[ftype]
        buf.extend(struct.pack(f"<{VEC_DIMS[ftype]}f", *(float(x) for x in vec)))
    if ftype in FIXED_SCALARS:
        buf.extend(struct.pack(FIXED_SCALARS[ftype][1], 0 if val is None else int(val)))
    if ftype == "wstring":
        text = "" if val is None else str(val)
        buf.extend(struct.pack("<H", len(text) + 1) + text.encode("utf-16-le") + b"\x00\x00")
    if ftype == "string":
        encoded = ("" if val is None else str(val)).encode("latin-1") + b"\x00"
        buf.extend(struct.pack("<H", len(encoded)) + encoded)
    if ftype == "date_time":
        buf.extend(struct.pack("<HHQ", field.tag16, DATETIME_TYPE_TAG, 0 if val is None else int(val)))
    if ftype == "struct_hdr":
        buf.extend(struct.pack("<HH", field.tag16, field.type16))
    if ftype in ("array", "map"):
        tag = ARRAY_TYPE_TAG if ftype == "array" else MAP_TYPE_TAG
        buf.extend(struct.pack("<HHI", field.tag16, tag, 0))


def diff_s2c_wire(
    opcode: int, expected_payload: bytes, actual_payload: bytes, catalog: dict[int, S2cSchema]
) -> dict[str, Any]:
    """Compare two S2C binary payloads and audit both for non-finite IEEE-754 floats."""
    expected_audit = audit_s2c_payload(opcode, expected_payload, catalog)
    actual_audit = audit_s2c_payload(opcode, actual_payload, catalog)
    limit = min(len(expected_payload), len(actual_payload))
    first_diff = next((i for i in range(limit) if expected_payload[i] != actual_payload[i]), None)
    if first_diff is None and len(expected_payload) != len(actual_payload):
        first_diff = limit
    return {
        "opcode": opcode,
        "message": actual_audit.message,
        "byte_equal": expected_payload == actual_payload,
        "first_diff_offset": first_diff,
        "expected_violations": [asdict(v) for v in expected_audit.violations],
        "actual_violations": [asdict(v) for v in actual_audit.violations],
    }


def _format_text_report(static_report: StaticAuditReport | None, dump_results: list[dict[str, Any]]) -> str:
    lines: list[str] = []
    if static_report is not None:
        lines.append(
            f"[STATIC] files={static_report.file_count} lines={static_report.line_count} "
            f"calls={static_report.call_count} pseudo_guards={static_report.pseudo_guard_count}"
        )
        if static_report.by_package:
            pkg_text = ", ".join(
                f"{pkg}(files={s['files']},lines={s['lines']},calls={s['calls']})"
                for pkg, s in static_report.by_package.items()
            )
            lines.append(f"[PACKAGES] {pkg_text}")
        lines.extend(
            f"  {f.file}:L{f.line} (calls={f.call_count}, "
            f"{','.join(c.kind for c in f.calls)}): {f.calls[0].suggestion}"
            for f in static_report.findings
        )
    for item in dump_results:
        lines.append(
            f"[WIRE] op={item['opcode']} {item['message']} "
            f"violations={len(item['violations'])} parsed={item['bytes_parsed']}/{item['total_bytes']}"
        )
        lines.extend(
            f"  offset={v['byte_offset']} field={v['field_name']} ({v['field_type']}) "
            f"bits={v['raw_bits_hex']} class={v['classification']}"
            for v in item["violations"]
        )
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S2C non-finite float static & wire auditor")
    parser.add_argument("--static", action="store_true", help="Run static scan on protocol Java files")
    parser.add_argument("--protocol-dir", type=Path, default=DEFAULT_PROTOCOL_DIR)
    parser.add_argument("--catalog", type=Path, default=DEFAULT_CATALOG_PATH)
    parser.add_argument("--dump", type=Path, help="JSON list of {opcode, payload_hex} records to audit")
    parser.add_argument("--json", action="store_true", help="Emit JSON output")
    parser.add_argument("--out", type=Path, help="Optional file path to write JSON audit output")
    parser.add_argument("--fail-on-findings", action="store_true", help="Exit 1 if any finding/violation")
    args = parser.parse_args(argv)

    static_report = scan_protocol_directory(args.protocol_dir) if (args.static or args.dump is None) else None
    dump_results: list[dict[str, Any]] = []
    if args.dump is not None:
        catalog = load_s2c_catalog(args.catalog)
        records = json.loads(args.dump.read_text(encoding="utf-8"))
        dump_results = [
            asdict(audit_s2c_payload(int(e["opcode"]), bytes.fromhex(e["payload_hex"]), catalog, int(e.get("base_offset", 0))))
            for e in records
        ]

    payload_dict = {"static": asdict(static_report) if static_report is not None else None, "wire": dump_results}
    if args.out is not None:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(payload_dict, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    if args.json:
        print(json.dumps(payload_dict, indent=2, ensure_ascii=False))
    else:
        print(_format_text_report(static_report, dump_results))

    has_findings = (static_report is not None and static_report.call_count > 0) or any(
        item["violations"] for item in dump_results
    )
    return 1 if args.fail_on_findings and has_findings else 0


if __name__ == "__main__":
    sys.exit(main())
