# 【模块职责】在动态字节区间掩码前执行格式合法性守卫，防止损坏值被静默吞没。
# 【上游入口与下游输出】由 l107_mask_engine 与 l107_session_backfill 调用；非法值统一抛出 MaskGuardViolation。
# 【线程模型与不变量】纯函数校验无共享可变状态；每条守卫必须严格校验字节宽度与语义边界。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整时间戳范围或 UUID 规则后，必须同时跑 l107_test_suite.py 的正反例。
"""Pre-mask format validity guards for L107 dynamic field masking."""

from __future__ import annotations

from datetime import datetime
import re
import struct

from l107_wire_primitives import apple_microseconds

UUID_RE = re.compile(
    r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
)
NIL_UUID = "00000000-0000-0000-0000-000000000000"
ISO_LOCAL_DATETIME_RE = re.compile(
    r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?$"
)


class MaskGuardViolation(ValueError):
    """Raised when a dynamic field fails format validation prior to masking."""

    def __init__(
        self,
        *,
        opcode: int,
        rule_id: str,
        offset: int,
        length: int,
        guard_kind: str,
        message: str,
    ) -> None:
        self.opcode = opcode
        self.rule_id = rule_id
        self.offset = offset
        self.length = length
        self.guard_kind = guard_kind
        super().__init__(
            f"[{rule_id}] op=0x{opcode:04X} off={offset} len={length} "
            f"guard={guard_kind}: {message}"
        )


def _fail(opcode: int, rule_id: str, offset: int, length: int, kind: str, msg: str) -> None:
    raise MaskGuardViolation(
        opcode=opcode,
        rule_id=rule_id,
        offset=offset,
        length=length,
        guard_kind=kind,
        message=msg,
    )


def validate_apple_datetime_u64(
    raw: bytes,
    *,
    opcode: int,
    rule_id: str,
    offset: int,
    allow_zero: bool = True,
    min_year: int = 1970,
    max_year: int = 2150,
) -> int:
    """Validate 8-byte little-endian Apple microseconds timestamp (since 1400-01-01)."""
    kind = "apple_datetime_u64"
    if len(raw) != 8:
        _fail(opcode, rule_id, offset, len(raw), kind, f"expected 8 bytes, got {len(raw)}")
    val = struct.unpack("<Q", raw)[0]
    if val == 0:
        if allow_zero:
            return 0
        _fail(opcode, rule_id, offset, 8, kind, "zero timestamp forbidden for live clock field")
    min_us = apple_microseconds(datetime(min_year, 1, 1, 0, 0, 0))
    max_us = apple_microseconds(datetime(max_year, 12, 31, 23, 59, 59))
    if not (min_us <= val <= max_us):
        _fail(
            opcode,
            rule_id,
            offset,
            8,
            kind,
            f"timestamp {val} outside [{min_year}..{max_year}] range [{min_us}..{max_us}]",
        )
    return val


def validate_uuid_utf16le(
    raw: bytes,
    *,
    opcode: int,
    rule_id: str,
    offset: int,
    allow_nil: bool = False,
) -> str:
    """Validate exact 36-character UTF-16LE UUID payload (72 bytes, excluding NUL)."""
    kind = "uuid_utf16le"
    if len(raw) != 72:
        _fail(opcode, rule_id, offset, len(raw), kind, f"expected 72 UTF-16LE bytes, got {len(raw)}")
    try:
        text = raw.decode("utf-16-le")
    except UnicodeDecodeError as exc:
        _fail(opcode, rule_id, offset, len(raw), kind, f"invalid UTF-16LE: {exc}")
        raise
    if not UUID_RE.fullmatch(text):
        _fail(opcode, rule_id, offset, len(raw), kind, f"invalid UUID format: {text!r}")
    if not allow_nil and text == NIL_UUID:
        _fail(opcode, rule_id, offset, len(raw), kind, "nil UUID is not allowed")
    return text


def validate_iso_datetime_utf16le(
    raw: bytes,
    *,
    opcode: int,
    rule_id: str,
    offset: int,
    min_year: int = 1970,
    max_year: int = 2150,
) -> str:
    """Validate UTF-16LE ISO-8601 local datetime string (e.g. VipInfo.vipPointUpdateTime)."""
    kind = "iso_datetime_utf16le"
    if len(raw) < 38 or len(raw) % 2 != 0:
        _fail(opcode, rule_id, offset, len(raw), kind, f"invalid UTF-16LE length: {len(raw)}")
    try:
        text = raw.decode("utf-16-le")
    except UnicodeDecodeError as exc:
        _fail(opcode, rule_id, offset, len(raw), kind, f"invalid UTF-16LE: {exc}")
        raise
    if not ISO_LOCAL_DATETIME_RE.fullmatch(text):
        _fail(opcode, rule_id, offset, len(raw), kind, f"invalid ISO datetime syntax: {text!r}")
    trimmed = text[:26] if "." in text else text
    try:
        parsed = datetime.fromisoformat(trimmed)
    except ValueError as exc:
        _fail(opcode, rule_id, offset, len(raw), kind, f"invalid calendar datetime: {exc}")
        raise
    if not (min_year <= parsed.year <= max_year):
        _fail(opcode, rule_id, offset, len(raw), kind, f"year {parsed.year} outside [{min_year}..{max_year}]")
    return text


def validate_item_serial(
    raw: bytes,
    *,
    opcode: int,
    rule_id: str,
    offset: int,
    width: int = 8,
    allow_zero: bool = True,
) -> int:
    """Validate 4-byte or 8-byte signed little-endian ItemSerial (>= 0)."""
    kind = f"item_serial_i{width * 8}"
    if width not in (4, 8) or len(raw) != width:
        _fail(opcode, rule_id, offset, len(raw), kind, f"expected {width} bytes, got {len(raw)}")
    fmt = "<q" if width == 8 else "<i"
    val = struct.unpack(fmt, raw)[0]
    if val < 0:
        _fail(opcode, rule_id, offset, width, kind, f"negative ItemSerial forbidden: {val}")
    if val == 0 and not allow_zero:
        _fail(opcode, rule_id, offset, width, kind, "zero ItemSerial forbidden")
    return val


def validate_fixed_scalar(
    raw: bytes,
    *,
    opcode: int,
    rule_id: str,
    offset: int,
    width: int,
) -> bytes:
    """Validate fixed-width scalar field (e.g. RandomSeed i32, RandomNumber u32, PasswordRandomNumber i64)."""
    kind = f"fixed_scalar_{width}b"
    if len(raw) != width:
        _fail(opcode, rule_id, offset, len(raw), kind, f"expected {width} bytes, got {len(raw)}")
    return raw


def validate_port_u16(
    raw: bytes,
    *,
    opcode: int,
    rule_id: str,
    offset: int,
) -> int:
    """Validate 2-byte little-endian TCP port in [1..65535]."""
    kind = "port_u16"
    if len(raw) != 2:
        _fail(opcode, rule_id, offset, len(raw), kind, f"expected 2 bytes, got {len(raw)}")
    port = struct.unpack("<H", raw)[0]
    if port < 1:
        _fail(opcode, rule_id, offset, 2, kind, f"invalid TCP port: {port}")
    return port


def validate_timestamp_u32(
    raw: bytes,
    *,
    opcode: int,
    rule_id: str,
    offset: int,
    allow_zero: bool = True,
) -> int:
    """Validate 4-byte little-endian unsigned 32-bit millisecond timestamp / tick count."""
    kind = "timestamp_u32"
    if len(raw) != 4:
        _fail(opcode, rule_id, offset, len(raw), kind, f"expected 4 bytes, got {len(raw)}")
    val = struct.unpack("<I", raw)[0]
    if val == 0 and not allow_zero:
        _fail(opcode, rule_id, offset, 4, kind, "zero timestamp forbidden for live 32-bit clock field")
    return val


def _guard_item_serial(spec: dict, raw: bytes, opcode: int, rule_id: str, offset: int) -> int:
    width = 8 if spec.get("type") == "item_serial_i64" else 4
    return validate_item_serial(
        raw,
        opcode=opcode,
        rule_id=rule_id,
        offset=offset,
        width=width,
        allow_zero=bool(spec.get("allow_zero", True)),
    )


def run_guard(
    guard_spec: dict,
    raw: bytes,
    *,
    opcode: int,
    rule_id: str,
    offset: int,
) -> object:
    """Dispatch a declarative guard specification against raw slice bytes."""
    kind = guard_spec.get("type", "")
    if kind == "apple_datetime_u64":
        return validate_apple_datetime_u64(
            raw,
            opcode=opcode,
            rule_id=rule_id,
            offset=offset,
            allow_zero=bool(guard_spec.get("allow_zero", True)),
            min_year=int(guard_spec.get("min_year", 1970)),
            max_year=int(guard_spec.get("max_year", 2150)),
        )
    if kind == "uuid_utf16le":
        return validate_uuid_utf16le(
            raw, opcode=opcode, rule_id=rule_id, offset=offset, allow_nil=bool(guard_spec.get("allow_nil", False))
        )
    if kind == "iso_datetime_utf16le":
        return validate_iso_datetime_utf16le(
            raw,
            opcode=opcode,
            rule_id=rule_id,
            offset=offset,
            min_year=int(guard_spec.get("min_year", 1970)),
            max_year=int(guard_spec.get("max_year", 2150)),
        )
    if kind in ("item_serial_i64", "item_serial_i32"):
        return _guard_item_serial(guard_spec, raw, opcode, rule_id, offset)
    if kind == "port_u16":
        return validate_port_u16(raw, opcode=opcode, rule_id=rule_id, offset=offset)
    if kind == "timestamp_u32":
        return validate_timestamp_u32(
            raw,
            opcode=opcode,
            rule_id=rule_id,
            offset=offset,
            allow_zero=bool(guard_spec.get("allow_zero", True)),
        )
    if kind == "fixed_scalar":
        return validate_fixed_scalar(raw, opcode=opcode, rule_id=rule_id, offset=offset, width=int(guard_spec["width"]))
    _fail(opcode, rule_id, offset, len(raw), kind or "unknown", f"unsupported guard type: {kind!r}")
    raise AssertionError("unreachable")
