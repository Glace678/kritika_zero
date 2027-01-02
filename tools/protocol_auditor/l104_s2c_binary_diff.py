# 【模块职责】实现 S2C 二进制转储逐字节偏移展开、帧头校验及三类协议变异样本合成。
# 【上游入口与下游输出】接收 S2cSchema 与原始字节/十六进制转储，输出偏移表与首个错位字段定位。
# 【线程模型与不变量】纯内存字节读写，无全局可变状态；所有小端布局严格对齐 P12ValueFields.java。
# 【安全修改指南】扩展字段类型或容器展开逻辑后运行 test_l104_s2c_wire_diff_pr1427.py 验证三类变异 100% 检出。

"""Byte-level S2C wire synthesizer, offset-table expander, and mutation injector."""

from __future__ import annotations

import math
import struct
from typing import Any, Dict, List, Optional, Tuple

from l104_s2c_catalog import (
    ARRAY_TYPE_TAG,
    DATETIME_TYPE_TAG,
    MAP_TYPE_TAG,
    FieldSpec,
    S2cSchema,
)

KNOWN_STREAM_HASHES = frozenset({0x55E0, 0x73DE, 0xFCAA})
HEADER_LEN = 6
MAX_FRAME_U16 = 65535

SCALAR_STRUCT_FORMATS: Dict[str, Tuple[str, int]] = {
    "bool": ("<B", 1),
    "i8": ("<b", 1),
    "u8": ("<B", 1),
    "i16": ("<h", 2),
    "u16": ("<H", 2),
    "i32": ("<i", 4),
    "u32": ("<I", 4),
    "i64": ("<q", 8),
    "u64": ("<Q", 8),
    "f32": ("<f", 4),
    "f64": ("<d", 8),
}

VEC_DIMS: Dict[str, int] = {"vec2f": 2, "vec3f": 3, "vec4f": 4}


def encode_field_default(field: FieldSpec, override: Any = None) -> bytes:
    """Encode a single catalog FieldSpec to little-endian wire bytes."""
    ftype = field.field_type
    if ftype in SCALAR_STRUCT_FORMATS:
        fmt, _ = SCALAR_STRUCT_FORMATS[ftype]
        val = 0 if override is None else override
        return struct.pack(fmt, val)
    if ftype in VEC_DIMS:
        dims = VEC_DIMS[ftype]
        vals = override if override is not None else [0.0] * dims
        return struct.pack(f"<{dims}f", *vals[:dims])
    if ftype == "wstring":
        text = "" if override is None else str(override)
        raw = (text + "\x00").encode("utf-16-le")
        return struct.pack("<H", len(raw) // 2) + raw
    if ftype == "string":
        text = "" if override is None else str(override)
        raw = text.encode("latin-1") + b"\x00"
        return struct.pack("<H", len(raw)) + raw
    if ftype == "date_time":
        micros = 0 if override is None else int(override)
        return struct.pack("<HHQ", field.tag16, DATETIME_TYPE_TAG, micros)
    if ftype == "struct_hdr":
        return struct.pack("<HH", field.tag16, field.type16)
    if ftype == "array":
        return struct.pack("<HHI", field.tag16, ARRAY_TYPE_TAG, 0)
    if ftype == "map":
        return struct.pack("<HHI", field.tag16, MAP_TYPE_TAG, 0)
    raise ValueError(f"Unsupported wire field type: {ftype}")


def synthesize_s2c_payload(schema: S2cSchema, overrides: Optional[Dict[str, Any]] = None) -> bytes:
    """Synthesize a valid wire body matching S2cSchema."""
    values = overrides or {}
    chunks = [encode_field_default(field, values.get(field.name)) for field in schema.fields]
    return b"".join(chunks)


def wrap_frame(
    opcode: int,
    body: bytes,
    stream_hash: int = 0x55E0,
    allow_overflow: bool = False,
) -> bytes:
    """Wrap an S2C body with the 6-byte FrameCodec header."""
    total_len = HEADER_LEN + len(body)
    if total_len > MAX_FRAME_U16 and not allow_overflow:
        raise ValueError(
            f"Frame total length {total_len} exceeds MAX_FRAME_U16 ({MAX_FRAME_U16})"
        )
    return struct.pack("<HHH", total_len & 0xFFFF, stream_hash & 0xFFFF, opcode & 0xFFFF) + body


def mutate_struct_hdr(schema: S2cSchema, target_field_index: int) -> bytes:
    """Mutation 1: corrupt the 16-bit type tag of a struct_hdr/container/date_time field."""
    chunks: List[bytes] = []
    for idx, field in enumerate(schema.fields):
        raw = encode_field_default(field)
        if idx == target_field_index and field.field_type in ("struct_hdr", "map", "array", "date_time"):
            bad_type = (field.type16 ^ 0x00FF) & 0xFFFF
            raw = struct.pack("<HH", field.tag16, bad_type) + raw[4:]
        chunks.append(raw)
    return b"".join(chunks)


def mutate_omit_field(schema: S2cSchema, omit_field_index: int) -> bytes:
    """Mutation 2: omit a field from the wire payload."""
    chunks = [
        encode_field_default(field)
        for idx, field in enumerate(schema.fields)
        if idx != omit_field_index
    ]
    return b"".join(chunks)


def mutate_type_width_drift(schema: S2cSchema, drift_field_index: int) -> bytes:
    """Mutation 3: shrink or expand a scalar field's wire byte width."""
    drift_map = {"u32": "<H", "i32": "<h", "u64": "<I", "i64": "<i", "f32": "<d", "f64": "<f", "u16": "<I", "i16": "<i", "bool": "<H", "i8": "<h"}
    chunks: List[bytes] = []
    for idx, field in enumerate(schema.fields):
        if idx == drift_field_index and field.field_type in drift_map:
            chunks.append(struct.pack(drift_map[field.field_type], 0))
        else:
            chunks.append(encode_field_default(field))
    return b"".join(chunks)


def parse_frame_header(
    raw: bytes,
    expected_opcode: Optional[int] = None,
) -> Tuple[Optional[Dict[str, Any]], bytes, Optional[Dict[str, Any]]]:
    """Validate 6-byte FrameCodec header and return (header_info, body, error_issue)."""
    if len(raw) < HEADER_LEN:
        err = _issue("FRAME_TRUNCATED", -1, "$frame_header", "frame", 0, len(raw), ">=6", len(raw))
        return None, b"", err
    total_len, stream_hash, opcode = struct.unpack_from("<HHH", raw, 0)
    header = {
        "total_length": total_len,
        "actual_length": len(raw),
        "stream_hash": stream_hash,
        "stream_hash_hex": f"0x{stream_hash:04X}",
        "opcode": opcode,
        "opcode_hex": f"0x{opcode:04X}",
    }
    if total_len < HEADER_LEN or total_len != len(raw):
        err = _issue("FRAME_LENGTH_MISMATCH", -1, "$frame_header", "u16", 0, 2, len(raw), total_len)
        return header, raw[HEADER_LEN:], err
    if stream_hash not in KNOWN_STREAM_HASHES:
        err = _issue("UNKNOWN_STREAM_HASH", -1, "$frame_header", "u16", 2, 4, "0x55E0|0x73DE|0xFCAA", f"0x{stream_hash:04X}")
        return header, raw[HEADER_LEN:], err
    if expected_opcode is not None and opcode != expected_opcode:
        err = _issue(
            "FRAME_OPCODE_MISMATCH",
            -1,
            "$frame_header",
            "u16",
            4,
            6,
            f"0x{expected_opcode:04X}",
            f"0x{opcode:04X}",
        )
        return header, raw[HEADER_LEN:], err
    return header, raw[HEADER_LEN:], None


def diff_s2c_binary(
    schema: S2cSchema,
    raw_bytes: bytes,
    framed: bool = False,
) -> Dict[str, Any]:
    """Walk raw_bytes against S2cSchema, returning offset table and first mismatch."""
    header_info = None
    issues: List[Dict[str, Any]] = []
    body = raw_bytes
    base_offset = 0
    if framed:
        header_info, body, frame_err = parse_frame_header(raw_bytes, expected_opcode=schema.opcode)
        base_offset = HEADER_LEN
        if frame_err is not None:
            issues.append(frame_err)
    offset_table, field_issues, cursor, stop_reason = _walk_fields(schema.fields, body, base_offset)
    issues.extend(field_issues)
    partial_verified = stop_reason is not None
    unparsed_bytes = len(body) - cursor if partial_verified else 0
    notes = [stop_reason] if stop_reason is not None else []
    if not field_issues and not partial_verified and cursor < len(body):
        issues.append(
            _issue(
                "TRAILING_BYTES",
                len(schema.fields),
                "$trailing",
                "bytes",
                base_offset + cursor,
                base_offset + len(body),
                0,
                len(body) - cursor,
            )
        )
    return {
        "opcode": schema.opcode,
        "opcode_hex": f"0x{schema.opcode:04X}",
        "message_name": schema.message_name,
        "ok": len(issues) == 0,
        "partial_verified": partial_verified,
        "stop_reason": stop_reason,
        "unparsed_bytes": unparsed_bytes,
        "notes": notes,
        "body_length": len(body),
        "consumed_bytes": cursor,
        "frame_header": header_info,
        "fields": offset_table,
        "first_mismatch": issues[0] if issues else None,
        "issues": issues,
    }


def _walk_fields(
    fields: Tuple[FieldSpec, ...],
    body: bytes,
    base_offset: int,
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]], int, Optional[str]]:
    table: List[Dict[str, Any]] = []
    issues: List[Dict[str, Any]] = []
    cursor = 0
    stop_reason: Optional[str] = None
    for field in fields:
        entry, next_cursor, err = _decode_one_field(field, body, cursor, base_offset)
        table.append(entry)
        if err is not None:
            issues.append(err)
            break
        cursor = next_cursor
        if entry["status"] == "PARTIAL_BOUNDARY":
            stop_reason = (
                f"Stopped at non-empty {field.field_type} field '{field.name}' "
                f"(count={entry['value']}, offset={entry['offset_end']})"
            )
            break
    return table, issues, cursor, stop_reason


def _decode_one_field(
    field: FieldSpec,
    body: bytes,
    cursor: int,
    base_offset: int,
) -> Tuple[Dict[str, Any], int, Optional[Dict[str, Any]]]:
    ftype = field.field_type
    if ftype in SCALAR_STRUCT_FORMATS:
        return _decode_scalar(field, body, cursor, base_offset)
    if ftype in VEC_DIMS:
        return _decode_vec(field, body, cursor, base_offset)
    if ftype in ("wstring", "string"):
        return _decode_string(field, body, cursor, base_offset)
    if ftype in ("struct_hdr", "date_time", "array", "map"):
        return _decode_tagged(field, body, cursor, base_offset)
    err = _issue("UNSUPPORTED_TYPE", field.index, field.name, ftype, base_offset + cursor, base_offset + cursor, "known", ftype)
    return _entry(field, base_offset + cursor, base_offset + cursor, None, "ERROR"), cursor, err


def _decode_scalar(
    field: FieldSpec, body: bytes, cursor: int, base: int
) -> Tuple[Dict[str, Any], int, Optional[Dict[str, Any]]]:
    fmt, width = SCALAR_STRUCT_FORMATS[field.field_type]
    if cursor + width > len(body):
        err = _issue("FIELD_TRUNCATED", field.index, field.name, field.field_type, base + cursor, base + len(body), width, len(body) - cursor)
        return _entry(field, base + cursor, base + len(body), None, "TRUNCATED"), cursor, err
    val = struct.unpack_from(fmt, body, cursor)[0]
    end = cursor + width
    if field.field_type == "bool" and val not in (0, 1):
        err = _issue("INVALID_BOOL", field.index, field.name, "bool", base + cursor, base + end, "0|1", val)
        return _entry(field, base + cursor, base + end, val, "ERROR"), end, err
    if field.field_type in ("f32", "f64") and not math.isfinite(val):
        err = _issue("NON_FINITE_FLOAT", field.index, field.name, field.field_type, base + cursor, base + end, "finite", str(val))
        return _entry(field, base + cursor, base + end, str(val), "ERROR"), end, err
    return _entry(field, base + cursor, base + end, val, "OK"), end, None


def _decode_vec(
    field: FieldSpec, body: bytes, cursor: int, base: int
) -> Tuple[Dict[str, Any], int, Optional[Dict[str, Any]]]:
    dims = VEC_DIMS[field.field_type]
    width = dims * 4
    if cursor + width > len(body):
        err = _issue("FIELD_TRUNCATED", field.index, field.name, field.field_type, base + cursor, base + len(body), width, len(body) - cursor)
        return _entry(field, base + cursor, base + len(body), None, "TRUNCATED"), cursor, err
    vals = list(struct.unpack_from(f"<{dims}f", body, cursor))
    end = cursor + width
    if any(not math.isfinite(v) for v in vals):
        err = _issue("NON_FINITE_FLOAT", field.index, field.name, field.field_type, base + cursor, base + end, "finite", str(vals))
        return _entry(field, base + cursor, base + end, str(vals), "ERROR"), end, err
    return _entry(field, base + cursor, base + end, vals, "OK"), end, None


def _decode_string(
    field: FieldSpec, body: bytes, cursor: int, base: int
) -> Tuple[Dict[str, Any], int, Optional[Dict[str, Any]]]:
    if cursor + 2 > len(body):
        err = _issue("FIELD_TRUNCATED", field.index, field.name, field.field_type, base + cursor, base + len(body), 2, len(body) - cursor)
        return _entry(field, base + cursor, base + len(body), None, "TRUNCATED"), cursor, err
    units = struct.unpack_from("<H", body, cursor)[0]
    unit_size = 2 if field.field_type == "wstring" else 1
    byte_len = units * unit_size
    end = cursor + 2 + byte_len
    if units == 0 or end > len(body):
        err = _issue("INVALID_STRING_LENGTH", field.index, field.name, field.field_type, base + cursor, base + min(end, len(body)), f"1..{(len(body) - cursor - 2) // unit_size}", units)
        return _entry(field, base + cursor, base + min(end, len(body)), None, "ERROR"), cursor, err
    raw = body[cursor + 2 : end]
    nul = b"\x00\x00" if unit_size == 2 else b"\x00"
    if not raw.endswith(nul):
        err = _issue("UNTERMINATED_STRING", field.index, field.name, field.field_type, base + cursor, base + end, "NUL-terminated", raw[-unit_size:].hex())
        return _entry(field, base + cursor, base + end, None, "ERROR"), end, err
    encoding = "utf-16-le" if unit_size == 2 else "latin-1"
    decoded = raw[:-unit_size].decode(encoding, errors="replace")
    return _entry(field, base + cursor, base + end, decoded, "OK"), end, None


def _decode_tagged(
    field: FieldSpec, body: bytes, cursor: int, base: int
) -> Tuple[Dict[str, Any], int, Optional[Dict[str, Any]]]:
    extra = 0 if field.field_type == "struct_hdr" else (8 if field.field_type == "date_time" else 4)
    needed = 4 + extra
    if cursor + needed > len(body):
        err = _issue("FIELD_TRUNCATED", field.index, field.name, field.field_type, base + cursor, base + len(body), needed, len(body) - cursor)
        return _entry(field, base + cursor, base + len(body), None, "TRUNCATED"), cursor, err
    actual_tag, actual_type = struct.unpack_from("<HH", body, cursor)
    end = cursor + needed
    if actual_tag != field.tag16 or actual_type != field.type16:
        err = _issue(
            "STRUCT_HDR_MISMATCH",
            field.index,
            field.name,
            field.field_type,
            base + cursor,
            base + cursor + 4,
            f"{field.tag16}:{field.type16}",
            f"{actual_tag}:{actual_type}",
        )
        return _entry(field, base + cursor, base + end, f"{actual_tag}:{actual_type}", "ERROR"), end, err
    val: Any = f"{actual_tag}:{actual_type}"
    if field.field_type == "date_time":
        val = struct.unpack_from("<Q", body, cursor + 4)[0]
    elif field.field_type in ("array", "map"):
        count = struct.unpack_from("<I", body, cursor + 4)[0]
        if count > 0:
            if end == len(body):
                err = _issue(
                    "CONTAINER_TRUNCATED",
                    field.index,
                    field.name,
                    field.field_type,
                    base + cursor,
                    base + end,
                    f"count={count} payload bytes > 0",
                    0,
                )
                return _entry(field, base + cursor, base + end, count, "TRUNCATED"), end, err
            return _entry(field, base + cursor, base + end, count, "PARTIAL_BOUNDARY"), end, None
        val = count
    return _entry(field, base + cursor, base + end, val, "OK"), end, None


def _entry(field: FieldSpec, start: int, end: int, value: Any, status: str) -> Dict[str, Any]:
    return {
        "index": field.index,
        "name": field.name,
        "type": field.field_type,
        "depth": field.depth,
        "offset_start": start,
        "offset_end": end,
        "byte_size": end - start,
        "value": value,
        "status": status,
    }


def _issue(
    reason: str,
    field_index: int,
    field_name: str,
    field_type: str,
    offset_start: int,
    offset_end: int,
    expected: Any,
    actual: Any,
) -> Dict[str, Any]:
    return {
        "reason": reason,
        "field_index": field_index,
        "field_name": field_name,
        "field_type": field_type,
        "offset_start": offset_start,
        "offset_end": offset_end,
        "expected": expected,
        "actual": actual,
    }
