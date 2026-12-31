# 【模块职责】执行 S2C Apple::DateTime 时区漂移扫描、三表覆盖率对账与二进制线协议校验。
# 【上游入口与下游输出】读取 server-source 源码与资源表，输出 s2c_wire_diff_report.json 热力报告。
# 【线程模型与不变量】纯只读扫描与内存编解码，严禁修改源码或资源表；UTC 与 30425 为权威基准。
# 【安全修改指南】扩展校验规则后运行 pytest tools/protocol_auditor/test_l104_s2c_wire_diff_pr1424.py。

"""S2C wire-diff auditor with Apple::DateTime timezone checks and 3-table coverage diff."""

from __future__ import annotations

import argparse
import calendar
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import re
import struct
from typing import Any

DATETIME_TYPE_TAG = 30425
ARRAY_TYPE_TAG = 14652
MAP_TYPE_TAG = 52878
APPLE_EPOCH = datetime(1400, 1, 1, 0, 0, 0, tzinfo=timezone.utc)
MAX_APPLE_DT = datetime(9999, 12, 31, 23, 59, 59, 999999, tzinfo=timezone.utc)
MAX_APPLE_MICROS = int((MAX_APPLE_DT - APPLE_EPOCH).total_seconds() * 1_000_000)

APPLE_DT_CALL_RE = re.compile(
    r"(?:appleMicroseconds|RoleProtocolDefaults\.micros|ChronoUnit\.MICROS\.between\s*\([^;\n]*EPOCH)"
)
LOCAL_NOW_NO_ARG_RE = re.compile(r"\bLocalDateTime\.now\s*\(\s*\)")
UTC_NOW_RE = re.compile(r"\bLocalDateTime\.now\s*\(\s*ZoneOffset\.UTC\s*\)")
SYSTEM_DEFAULT_RE = re.compile(r"\bZoneId\.systemDefault\s*\(\s*\)")
STRUCT_XML_OP_RE = re.compile(r'opcode="(\d+)"')

SCALAR_FORMATS = {
    "bool": ("<B", 1), "u8": ("<B", 1), "i8": ("<b", 1), "u16": ("<H", 2), "i16": ("<h", 2),
    "u32": ("<I", 4), "i32": ("<i", 4), "u64": ("<Q", 8), "i64": ("<q", 8), "f32": ("<f", 4), "f64": ("<d", 8),
}
VEC_DIMS = {"vec2f": 2, "vec3f": 3, "vec4f": 4}


@dataclass(frozen=True)
class FieldSpec:
    name: str
    field_type: str
    tag16: int
    type16: int


@dataclass(frozen=True)
class S2cSchema:
    opcode: int
    line: int
    wave: int
    system: str
    message: str
    route_mode: str
    fields: tuple[FieldSpec, ...]


def apple_micros_from_utc(dt: datetime) -> int:
    utc_dt = dt.astimezone(timezone.utc) if dt.tzinfo else dt.replace(tzinfo=timezone.utc)
    delta = utc_dt - APPLE_EPOCH
    return (delta.days * 86_400 + delta.seconds) * 1_000_000 + delta.microseconds


def validate_datetime_components(
    year: int, month: int, day: int, hour: int, minute: int, second: int
) -> list[str]:
    errors: list[str] = []
    if not (1400 <= year <= 9999):
        errors.append(f"year_out_of_range:{year}")
    if not (1 <= month <= 12):
        errors.append(f"month_out_of_range:{month}")
    else:
        max_day = calendar.monthrange(max(1400, min(9999, year)), month)[1]
        if not (1 <= day <= max_day):
            errors.append(f"day_out_of_range:{day}")
    if not (0 <= hour <= 23):
        errors.append(f"hour_out_of_range:{hour}")
    if not (0 <= minute <= 59):
        errors.append(f"minute_out_of_range:{minute}")
    if not (0 <= second <= 59):
        errors.append(f"second_out_of_range:{second}")
    return errors


def validate_apple_micros(micros: int) -> tuple[bool, dict[str, Any]]:
    if micros < 0 or micros > MAX_APPLE_MICROS:
        return False, {"error": "datetime_out_of_range", "micros": micros}
    dt = APPLE_EPOCH + timedelta(microseconds=micros)
    comp_errors = validate_datetime_components(dt.year, dt.month, dt.day, dt.hour, dt.minute, dt.second)
    if comp_errors:
        return False, {"error": "datetime_invalid_components", "details": comp_errors}
    return True, {"iso_utc": dt.isoformat(), "micros": micros}


def strip_java_comments(text: str) -> list[str]:
    lines: list[str] = []
    in_block = False
    for raw in text.splitlines():
        out = raw
        if in_block:
            end_idx = out.find("*/")
            if end_idx < 0:
                lines.append("")
                continue
            out = out[end_idx + 2 :]
            in_block = False
        out, in_block = _strip_inline_blocks(out)
        slash = out.find("//")
        lines.append(out[:slash] if slash >= 0 else out)
    return lines


def _strip_inline_blocks(line: str) -> tuple[str, bool]:
    out = line
    while "/*" in out:
        start = out.find("/*")
        end = out.find("*/", start + 2)
        if end < 0:
            return out[:start], True
        out = out[:start] + out[end + 2 :]
    return out, False


def scan_datetime_timezone_drifts(repo_root: Path) -> dict[str, Any]:
    java_root = repo_root / "server-source/src/main/java/org/jfzr"
    drifts: list[dict[str, Any]] = []
    compliant: list[dict[str, Any]] = []
    if not java_root.exists():
        return {"drifts": drifts, "compliant": compliant}
    for path in sorted(java_root.rglob("*.java")):
        rel = path.relative_to(repo_root).as_posix()
        raw_lines = path.read_text(encoding="utf-8").splitlines()
        _scan_java_file(rel, raw_lines, strip_java_comments("\n".join(raw_lines)), drifts, compliant)
    return {"drifts": drifts, "compliant": compliant}


def _scan_java_file(
    rel: str, raw_lines: list[str], clean_lines: list[str],
    drifts: list[dict[str, Any]], compliant: list[dict[str, Any]],
) -> None:
    for lineno, clean in enumerate(clean_lines, 1):
        if not APPLE_DT_CALL_RE.search(clean):
            continue
        snippet = raw_lines[lineno - 1].strip()
        if UTC_NOW_RE.search(clean):
            compliant.append({"file": rel, "line": lineno, "snippet": snippet})
            continue
        kind = _classify_tz_drift(clean)
        if kind:
            drifts.append({
                "file": rel, "line": lineno, "kind": kind, "snippet": snippet,
                "suggestion": "Replace with LocalDateTime.now(ZoneOffset.UTC)",
            })


def _classify_tz_drift(clean_line: str) -> str | None:
    if LOCAL_NOW_NO_ARG_RE.search(clean_line):
        return "local_datetime_now_no_arg"
    if SYSTEM_DEFAULT_RE.search(clean_line):
        return "zone_id_system_default"
    return None


def load_s2c_catalog(path: Path) -> dict[int, S2cSchema]:
    schemas: dict[int, S2cSchema] = {}
    for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        opcode = int(parts[0])
        spec_str = parts[7] if len(parts) > 7 else "NONE"
        schemas[opcode] = S2cSchema(
            opcode, lineno, int(parts[1]), parts[2], parts[3], parts[4], _parse_field_specs(spec_str)
        )
    return schemas


def _parse_field_specs(spec_str: str) -> tuple[FieldSpec, ...]:
    if not spec_str or spec_str in {"NONE", "EMPTY"}:
        return ()
    parsed: list[FieldSpec] = []
    for token in spec_str.split(";"):
        cols = token.split("|") if token and token not in {"NONE", "EMPTY"} else []
        if len(cols) >= 4:
            parsed.append(FieldSpec(cols[0], cols[1], int(cols[2]), int(cols[3])))
    return tuple(parsed)


def load_opcodes_csv(path: Path) -> dict[int, dict[str, Any]]:
    rows: dict[int, dict[str, Any]] = {}
    for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(",")
        opcode = int(parts[0], 16)
        rows[opcode] = {
            "opcode": opcode, "line": lineno,
            "name": parts[1] if len(parts) > 1 else "",
            "direction": parts[2] if len(parts) > 2 else "",
        }
    return rows


def load_schedule_tsv(path: Path) -> tuple[dict[int, dict[str, Any]], int]:
    grouped: dict[int, dict[str, Any]] = {}
    total_rows = 0
    for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        total_rows += 1
        ref_id, opcode = int(parts[0]), int(parts[1])
        native_class = parts[2] if len(parts) > 2 else ""
        entry = grouped.setdefault(opcode, {
            "opcode": opcode, "opcode_hex": f"0x{opcode:04X}", "native_class": native_class,
            "schedule_lines": [], "reference_ids": [], "occurrence_count": 0,
        })
        entry["schedule_lines"].append(lineno)
        entry["reference_ids"].append(ref_id)
        entry["occurrence_count"] += 1
    return grouped, total_rows


def _load_extra_schema_opcodes(res_dir: Path) -> set[int]:
    known: set[int] = set()
    scalar_path = res_dir / "native_scalar_schema.tsv"
    if scalar_path.exists():
        for raw in scalar_path.read_text(encoding="utf-8").splitlines():
            first = raw.strip().split("\t")[0] if raw.strip() and not raw.startswith("#") else ""
            if first.isdigit():
                known.add(int(first))
    xml_path = res_dir / "native_structured_schema.xml"
    if xml_path.exists():
        known.update(int(m) for m in STRUCT_XML_OP_RE.findall(xml_path.read_text(encoding="utf-8")))
    return known


def audit_three_table_coverage(repo_root: Path) -> dict[str, Any]:
    res = repo_root / "server-source/src/main/resources"
    catalog = load_s2c_catalog(res / "p12_s2c_catalog.tsv")
    opcodes = load_opcodes_csv(res / "opcodes.csv")
    schedule, sched_rows = load_schedule_tsv(res / "server_frame_schedule.tsv")
    cat_set, op_set, sched_set = set(catalog), set(opcodes), set(schedule)
    all_schemas = cat_set | _load_extra_schema_opcodes(res)
    cat_missing_op = _format_catalog_missing(catalog, sorted(cat_set - op_set))
    sched_missing_cat = _format_schedule_gaps(schedule, op_set, sorted(sched_set - cat_set))
    sched_uncovered = _format_schedule_gaps(schedule, op_set, sorted(sched_set - all_schemas))
    op_s2c = sum(1 for item in opcodes.values() if item["direction"] == "S2C")
    return {
        "counts": {
            "catalog_opcodes": len(cat_set), "opcodes_csv_total": len(op_set), "opcodes_csv_s2c": op_s2c,
            "schedule_unique_opcodes": len(sched_set), "schedule_total_rows": sched_rows,
            "catalog_missing_in_opcodes": len(cat_missing_op),
            "schedule_missing_in_p12_catalog": len(sched_missing_cat),
            "schedule_uncovered_active": len(sched_uncovered),
        },
        "intersections": {
            "catalog_and_opcodes": len(cat_set & op_set), "catalog_and_schedule": len(cat_set & sched_set),
            "opcodes_and_schedule": len(op_set & sched_set), "all_three": len(cat_set & op_set & sched_set),
        },
        "coverage_ratios": {
            "catalog_in_opcodes_pct": _pct(len(cat_set & op_set), len(cat_set)),
            "schedule_in_catalog_pct": _pct(len(cat_set & sched_set), len(sched_set)),
            "schedule_in_all_schemas_pct": _pct(len(all_schemas & sched_set), len(sched_set)),
        },
        "catalog_missing_in_opcodes": cat_missing_op,
        "schedule_uncovered_active": sched_uncovered,
        "schedule_missing_in_p12_catalog": sched_missing_cat,
    }


def _pct(num: int, den: int) -> float:
    return round((num / den) * 100.0, 2) if den else 0.0


def _format_catalog_missing(catalog: dict[int, S2cSchema], ops: list[int]) -> list[dict[str, Any]]:
    return [
        {
            "opcode": op, "opcode_hex": f"0x{op:04X}", "catalog_line": catalog[op].line,
            "system": catalog[op].system, "message": catalog[op].message, "route_mode": catalog[op].route_mode,
        }
        for op in ops
    ]


def _format_schedule_gaps(
    schedule: dict[int, dict[str, Any]], op_set: set[int], ops: list[int]
) -> list[dict[str, Any]]:
    return [{**schedule[op], "in_opcodes_csv": op in op_set} for op in ops]


def encode_s2c_payload(
    schema: S2cSchema, values: dict[str, Any] | None = None, utc_now: datetime | None = None,
) -> bytes:
    buf = bytearray()
    supplied = values or {}
    default_micros = apple_micros_from_utc(utc_now or datetime(2026, 1, 1, tzinfo=timezone.utc))
    for field in schema.fields:
        _encode_field(buf, field, supplied.get(field.name), default_micros)
    return bytes(buf)


def _encode_field(buf: bytearray, field: FieldSpec, value: Any, default_micros: int) -> None:
    ftype = field.field_type
    if ftype in SCALAR_FORMATS:
        buf.extend(struct.pack(SCALAR_FORMATS[ftype][0], 0 if value is None else value))
        return
    if ftype in VEC_DIMS:
        dims = VEC_DIMS[ftype]
        buf.extend(struct.pack(f"<{dims}f", *(value if value is not None else [0.0] * dims)))
        return
    if ftype == "wstring":
        raw = ("" if value is None else str(value)).encode("utf-16le") + b"\x00\x00"
        buf.extend(struct.pack("<H", len(raw) // 2) + raw)
        return
    if ftype == "string":
        raw = ("" if value is None else str(value)).encode("latin-1") + b"\x00"
        buf.extend(struct.pack("<H", len(raw)) + raw)
        return
    if ftype == "date_time":
        micros = default_micros if value is None else int(value)
        buf.extend(struct.pack("<HHQ", field.tag16, DATETIME_TYPE_TAG, micros))
        return
    if ftype in {"array", "map"}:
        type_tag = ARRAY_TYPE_TAG if ftype == "array" else MAP_TYPE_TAG
        buf.extend(struct.pack("<HHI", field.tag16, type_tag, 0))
        return
    if ftype == "struct_hdr":
        buf.extend(struct.pack("<HH", field.tag16, field.type16))
        return
    raise ValueError(f"Unsupported S2C field type: {ftype}")


def audit_s2c_payload(schema: S2cSchema, payload: bytes) -> dict[str, Any]:
    offset, errors, dt_checked = 0, [], []
    for idx, field in enumerate(schema.fields):
        offset, field_err = _read_and_check_field(payload, offset, idx, field, dt_checked)
        if field_err is not None:
            errors.append(field_err)
            break
    if not errors and offset != len(payload):
        errors.append({"kind": "payload_trailing_bytes", "expected_offset": offset, "actual_length": len(payload)})
    return {
        "opcode": schema.opcode, "opcode_hex": f"0x{schema.opcode:04X}",
        "ok": not errors, "datetime_fields_checked": dt_checked, "errors": errors,
    }


def _read_and_check_field(
    payload: bytes, offset: int, idx: int, field: FieldSpec, dt_checked: list[dict[str, Any]],
) -> tuple[int, dict[str, Any] | None]:
    ftype = field.field_type
    if ftype in SCALAR_FORMATS:
        return _read_scalar(payload, offset, field)
    if ftype in VEC_DIMS:
        return _consume_fixed(payload, offset, VEC_DIMS[ftype] * 4, field)
    if ftype in {"wstring", "string"}:
        return _read_string(payload, offset, field, wide=(ftype == "wstring"))
    if ftype == "date_time":
        return _read_datetime(payload, offset, idx, field, dt_checked)
    if ftype in {"array", "map"}:
        return _read_container(payload, offset, field, ARRAY_TYPE_TAG if ftype == "array" else MAP_TYPE_TAG)
    if ftype == "struct_hdr":
        return _read_struct_hdr(payload, offset, field)
    return offset, {"kind": "unsupported_field_type", "field": field.name, "type": ftype}


def _read_scalar(payload: bytes, offset: int, field: FieldSpec) -> tuple[int, dict[str, Any] | None]:
    size = SCALAR_FORMATS[field.field_type][1]
    if offset + size > len(payload):
        return offset, {"kind": "truncated_field", "field": field.name, "offset": offset}
    if field.field_type == "bool" and payload[offset] > 1:
        return offset, {"kind": "invalid_bool", "field": field.name, "value": payload[offset]}
    return offset + size, None


def _consume_fixed(payload: bytes, offset: int, size: int, field: FieldSpec) -> tuple[int, dict[str, Any] | None]:
    if offset + size > len(payload):
        return offset, {"kind": "truncated_field", "field": field.name, "offset": offset}
    return offset + size, None


def _read_string(
    payload: bytes, offset: int, field: FieldSpec, wide: bool
) -> tuple[int, dict[str, Any] | None]:
    if offset + 2 > len(payload):
        return offset, {"kind": "truncated_string_len", "field": field.name, "offset": offset}
    count = struct.unpack_from("<H", payload, offset)[0]
    end = offset + 2 + count * (2 if wide else 1)
    if count < 1 or end > len(payload):
        return offset, {"kind": "invalid_string_len", "field": field.name, "count": count}
    return end, None


def _read_datetime(
    payload: bytes, offset: int, idx: int, field: FieldSpec, dt_checked: list[dict[str, Any]],
) -> tuple[int, dict[str, Any] | None]:
    if offset + 12 > len(payload):
        return offset, {
            "kind": "datetime_bitwidth_drift", "field": field.name, "index": idx,
            "remaining_bytes": len(payload) - offset, "expected_bytes": 12,
        }
    actual_tag, actual_type, micros = struct.unpack_from("<HHQ", payload, offset)
    if actual_tag != field.tag16:
        return offset, {
            "kind": "datetime_field_tag_mismatch", "field": field.name,
            "expected_tag": field.tag16, "actual_tag": actual_tag,
        }
    if actual_type != DATETIME_TYPE_TAG:
        return offset, {
            "kind": "datetime_type_tag_mismatch", "field": field.name,
            "expected_type_tag": DATETIME_TYPE_TAG, "actual_type_tag": actual_type,
        }
    valid, meta = validate_apple_micros(micros)
    if not valid:
        return offset, {"kind": meta["error"], "field": field.name, "micros": micros}
    dt_checked.append({"field": field.name, "tag16": actual_tag, "type16": actual_type, **meta})
    return offset + 12, None


def _read_container(
    payload: bytes, offset: int, field: FieldSpec, expected_type: int
) -> tuple[int, dict[str, Any] | None]:
    if offset + 8 > len(payload):
        return offset, {"kind": "truncated_container", "field": field.name, "offset": offset}
    tag, typ, count = struct.unpack_from("<HHI", payload, offset)
    if tag != field.tag16 or typ != expected_type:
        return offset, {"kind": "container_header_mismatch", "field": field.name, "actual": [tag, typ]}
    if count != 0:
        return offset, {"kind": "non_empty_container_unsupported", "field": field.name}
    return offset + 8, None


def _read_struct_hdr(payload: bytes, offset: int, field: FieldSpec) -> tuple[int, dict[str, Any] | None]:
    if offset + 4 > len(payload):
        return offset, {"kind": "truncated_struct_hdr", "field": field.name, "offset": offset}
    tag, typ = struct.unpack_from("<HH", payload, offset)
    if tag != field.tag16 or typ != field.type16:
        return offset, {"kind": "struct_hdr_mismatch", "field": field.name, "actual": [tag, typ]}
    return offset + 4, None


def audit_catalog_datetime_wire(repo_root: Path) -> dict[str, Any]:
    catalog = load_s2c_catalog(repo_root / "server-source/src/main/resources/p12_s2c_catalog.tsv")
    dt_schemas = [s for s in catalog.values() if any(f.field_type == "date_time" for f in s.fields)]
    total_dt_fields, failures = 0, []
    for schema in sorted(dt_schemas, key=lambda item: item.opcode):
        total_dt_fields += sum(1 for f in schema.fields if f.field_type == "date_time")
        result = audit_s2c_payload(schema, encode_s2c_payload(schema))
        if not result["ok"]:
            failures.append(result)
    return {
        "expected_type_tag": DATETIME_TYPE_TAG, "total_datetime_opcodes": len(dt_schemas),
        "total_datetime_fields": total_dt_fields, "baseline_passed": not failures, "failures": failures,
    }


def build_full_report(repo_root: Path) -> dict[str, Any]:
    tz = scan_datetime_timezone_drifts(repo_root)
    coverage = audit_three_table_coverage(repo_root)
    wire = audit_catalog_datetime_wire(repo_root)
    counts = coverage["counts"]
    return {
        "report_version": "l104_s2c_wire_diff_v1",
        "datetime_timezone_drifts": tz["drifts"],
        "datetime_utc_compliant": tz["compliant"],
        "catalog_coverage_gaps": coverage,
        "datetime_wire_audit": wire,
        "heatmap_summary": {
            "datetime_timezone_drift_count": len(tz["drifts"]),
            "datetime_utc_compliant_count": len(tz["compliant"]),
            "catalog_missing_in_opcodes_count": counts["catalog_missing_in_opcodes"],
            "schedule_uncovered_active_count": counts["schedule_uncovered_active"],
            "schedule_missing_in_p12_catalog_count": counts["schedule_missing_in_p12_catalog"],
            "datetime_wire_fields_verified": wire["total_datetime_fields"],
            "datetime_wire_baseline_passed": wire["baseline_passed"],
        },
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="S2C Apple::DateTime & 3-table coverage auditor.")
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--output", type=Path, default=None)
    args = parser.parse_args(argv)
    rendered = json.dumps(build_full_report(args.repo_root.resolve()), ensure_ascii=False, indent=2)
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(rendered + "\n", encoding="utf-8")
    else:
        print(rendered)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
