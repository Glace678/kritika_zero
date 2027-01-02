# 【模块职责】基于声明式 JSON 规则执行字段感知动态字节掩码、ItemSerial 基准归一化与整帧 SHA-256 锁定。
# 【上游入口与下游输出】加载 l107_golden_fixtures/l107_mask_rules.json，输入原始帧与方向，输出精确掩码帧、区间审计与 SHA-256。
# 【线程模型与不变量】规则表加载后只读；每条掩码必先过格式守卫；ItemSerialNormalizer 按单次回放隔离持有，绝不跳过整帧哈希。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增规则类型须保持精确字节区间与守卫校验，改后运行 l107_test_suite.py 验 1 bit 篡改零漏报。
"""Declarative field-aware dynamic mask engine and ItemSerial normalizer for L107."""

from __future__ import annotations

from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import struct

from l107_format_guards import MaskGuardViolation, run_guard
from l107_wire_primitives import (
    DATETIME_TYPE_TAG,
    FRAME_HEADER_LEN,
    TRAILER_BYTES,
    build_frame,
    parse_frame,
    read_narrow_string,
    read_wstring,
    recompute_c2s_frame_trailer,
    verify_c2s_trailer,
)

SCALAR_WIDTHS: dict[str, int] = {
    "bool": 1,
    "u8": 1,
    "i8": 1,
    "i16": 2,
    "u16": 2,
    "i32": 4,
    "u32": 4,
    "f32": 4,
    "i64": 8,
    "u64": 8,
    "f64": 8,
}


@dataclass(frozen=True)
class MaskedSpan:
    """Audit record for one masked or normalized byte interval in the frame body."""

    rule_id: str
    offset: int
    length: int
    action: str
    reason: str


@dataclass(frozen=True)
class MaskResult:
    """Result of applying declarative dynamic masks and hashing the full frame."""

    direction: str
    opcode: int
    original_len: int
    masked_frame: bytes
    sha256_hex: str
    applied_spans: tuple[MaskedSpan, ...]


class ItemSerialNormalizer:
    """Maps per-run ItemSerial values deterministically to canonical sequence IDs."""

    def __init__(self, base_serial: int | None = None) -> None:
        self._base_serial = base_serial
        self._mapping: dict[int, int] = {}
        self._next_id = 1

    def normalize(self, serial: int) -> int:
        if serial == 0:
            return 0
        if self._base_serial is not None and serial >= self._base_serial:
            return serial - self._base_serial + 1
        assigned = self._mapping.get(serial)
        if assigned is None:
            assigned = self._next_id
            self._mapping[serial] = assigned
            self._next_id += 1
        return assigned

    def pack(self, serial: int, width: int) -> bytes:
        canonical = self.normalize(serial)
        fmt = "<q" if width == 8 else "<i"
        return struct.pack(fmt, canonical)


def _step_layout_token(buf: bytes, pos: int, token: str) -> int:
    if token == "wstring":
        _, _, next_pos = read_wstring(buf, pos)
        return next_pos
    if token == "narrow":
        _, _, next_pos = read_narrow_string(buf, pos)
        return next_pos
    width = SCALAR_WIDTHS.get(token)
    if width is None:
        raise ValueError(f"Unsupported layout token: {token!r}")
    next_pos = pos + width
    if next_pos > len(buf):
        raise ValueError(f"Layout token {token!r} exceeds body length {len(buf)}")
    return next_pos


def _advance_layout(buf: bytes, offset: int, layout: list[str]) -> int:
    pos = offset
    for token in layout:
        pos = _step_layout_token(buf, pos, token)
    return pos


def _find_all_4b_headers(buf: bytes, tag16: int, type16: int) -> list[int]:
    needle = struct.pack("<HH", tag16 & 0xFFFF, type16 & 0xFFFF)
    hits: list[int] = []
    start = 0
    while True:
        idx = buf.find(needle, start)
        if idx < 0:
            return hits
        hits.append(idx)
        start = idx + 4


def _apply_value_action(
    body: bytearray,
    offset: int,
    length: int,
    rule: dict,
    opcode: int,
    normalizer: ItemSerialNormalizer | None,
) -> MaskedSpan:
    rule_id = rule["rule_id"]
    raw = bytes(body[offset : offset + length])
    parsed = run_guard(rule["guard"], raw, opcode=opcode, rule_id=rule_id, offset=offset)
    action = rule.get("action", "zero")
    if action == "normalize_item_serial":
        active_norm = normalizer if normalizer is not None else ItemSerialNormalizer()
        body[offset : offset + length] = active_norm.pack(int(parsed), length)
    elif action == "zero":
        body[offset : offset + length] = b"\x00" * length
    else:
        raise ValueError(f"Unsupported mask action {action!r} in rule {rule_id}")
    return MaskedSpan(rule_id=rule_id, offset=offset, length=length, action=action, reason=rule["reason"])


def _apply_wstring_mask(
    body: bytearray,
    str_offset: int,
    rule: dict,
    opcode: int,
) -> MaskedSpan:
    rule_id = rule["rule_id"]
    try:
        _, payload_start, next_pos = read_wstring(bytes(body), str_offset)
    except ValueError as exc:
        raise MaskGuardViolation(
            opcode=opcode,
            rule_id=rule_id,
            offset=str_offset,
            length=0,
            guard_kind=rule["guard"].get("type", "wstring"),
            message=str(exc),
        ) from exc
    payload_len = (next_pos - 2) - payload_start
    raw_payload = bytes(body[payload_start : payload_start + payload_len])
    run_guard(rule["guard"], raw_payload, opcode=opcode, rule_id=rule_id, offset=payload_start)
    canonical_chars = rule.get("canonical_char_len")
    if canonical_chars is not None:
        canon_bytes = int(canonical_chars) * 2
        replacement = struct.pack("<H", int(canonical_chars) + 1) + (b"\x00" * canon_bytes) + b"\x00\x00"
        body[str_offset:next_pos] = replacement
        return MaskedSpan(
            rule_id=rule_id,
            offset=payload_start,
            length=canon_bytes,
            action="zero_canonical_wstring",
            reason=rule["reason"],
        )
    body[payload_start : payload_start + payload_len] = b"\x00" * payload_len
    return MaskedSpan(
        rule_id=rule_id,
        offset=payload_start,
        length=payload_len,
        action="zero",
        reason=rule["reason"],
    )


def _apply_fixed_offset(
    body: bytearray,
    rule: dict,
    opcode: int,
    normalizer: ItemSerialNormalizer | None,
) -> list[MaskedSpan]:
    offset = int(rule["offset"])
    length = int(rule["length"])
    if offset < 0 or offset + length > len(body):
        raise MaskGuardViolation(
            opcode=opcode,
            rule_id=rule["rule_id"],
            offset=offset,
            length=length,
            guard_kind=rule["guard"].get("type", "fixed_offset"),
            message=f"slice [{offset}:{offset + length}] out of body bounds (len={len(body)})",
        )
    return [_apply_value_action(body, offset, length, rule, opcode, normalizer)]


def _apply_datetime_tag(body: bytearray, rule: dict, opcode: int) -> list[MaskedSpan]:
    tag16 = int(rule["tag16"])
    type16 = int(rule.get("type16", DATETIME_TYPE_TAG))
    spans: list[MaskedSpan] = []
    for hdr_pos in _find_all_4b_headers(bytes(body), tag16, type16):
        val_pos = hdr_pos + 4
        if val_pos + 8 > len(body):
            raise MaskGuardViolation(
                opcode=opcode,
                rule_id=rule["rule_id"],
                offset=val_pos,
                length=8,
                guard_kind="apple_datetime_u64",
                message="truncated 8-byte date_time value after 4-byte tag header",
            )
        spans.append(_apply_value_action(body, val_pos, 8, rule, opcode, None))
    if not spans and rule.get("required", False):
        raise MaskGuardViolation(
            opcode=opcode,
            rule_id=rule["rule_id"],
            offset=0,
            length=0,
            guard_kind="apple_datetime_u64",
            message=f"required datetime_tag tag16={tag16} type16={type16} not found",
        )
    return spans


def _apply_struct_field(
    body: bytearray,
    rule: dict,
    opcode: int,
    normalizer: ItemSerialNormalizer | None,
) -> list[MaskedSpan]:
    tag16 = int(rule["struct_tag16"])
    type16 = int(rule["struct_type16"])
    prefix_layout = list(rule.get("after_header_layout", ()))
    target_kind = rule.get("target_kind", "scalar")
    hits = _find_all_4b_headers(bytes(body), tag16, type16)
    spans: list[MaskedSpan] = []
    # Process in reverse offset order so canonical wstring resizing never shifts earlier hits.
    for hdr_pos in reversed(hits):
        pos = _advance_layout(bytes(body), hdr_pos + 4, prefix_layout)
        if target_kind == "wstring":
            spans.append(_apply_wstring_mask(body, pos, rule, opcode))
        else:
            width = int(rule["width"])
            if pos + width > len(body):
                raise MaskGuardViolation(
                    opcode=opcode,
                    rule_id=rule["rule_id"],
                    offset=pos,
                    length=width,
                    guard_kind=rule["guard"].get("type", "scalar"),
                    message="struct field extends past body end",
                )
            spans.append(_apply_value_action(body, pos, width, rule, opcode, normalizer))
    if not spans and rule.get("required", False):
        raise MaskGuardViolation(
            opcode=opcode,
            rule_id=rule["rule_id"],
            offset=0,
            length=0,
            guard_kind=rule["guard"].get("type", "struct_field"),
            message=f"required struct header tag16={tag16} type16={type16} not found",
        )
    spans.reverse()
    return spans


def _apply_positional(
    body: bytearray,
    rule: dict,
    opcode: int,
    normalizer: ItemSerialNormalizer | None,
) -> list[MaskedSpan]:
    prefix_layout = list(rule.get("prefix_layout", ()))
    try:
        pos = _advance_layout(bytes(body), 0, prefix_layout)
    except ValueError as exc:
        if not rule.get("required", True):
            return []
        raise MaskGuardViolation(
            opcode=opcode,
            rule_id=rule["rule_id"],
            offset=0,
            length=0,
            guard_kind=rule["guard"].get("type", "positional"),
            message=str(exc),
        ) from exc
    if rule["kind"] == "positional_wstring":
        return [_apply_wstring_mask(body, pos, rule, opcode)]
    width = int(rule["width"])
    if pos + width > len(body):
        raise MaskGuardViolation(
            opcode=opcode,
            rule_id=rule["rule_id"],
            offset=pos,
            length=width,
            guard_kind=rule["guard"].get("type", "scalar"),
            message=f"positional scalar [{pos}:{pos + width}] exceeds body length {len(body)}",
        )
    return [_apply_value_action(body, pos, width, rule, opcode, normalizer)]


def _has_valid_c2s_trailer(opcode: int, raw_body: bytes, stream_hash: int) -> bool:
    """Detect and validate 3-byte native C2S trailer; raise MaskGuardViolation on bad CRC."""
    if len(raw_body) < TRAILER_BYTES:
        return False
    if opcode == 0xB685:
        try:
            payload_end = _advance_layout(raw_body, 0, ["wstring", "wstring", "wstring"])
        except ValueError:
            return False
        remaining = len(raw_body) - payload_end
        if remaining != TRAILER_BYTES:
            return False
        if not verify_c2s_trailer(opcode, raw_body, stream_hash):
            raise MaskGuardViolation(
                opcode=opcode,
                rule_id=f"c2s_0x{opcode:04X}_crc16_trailer",
                offset=len(raw_body) - 2,
                length=2,
                guard_kind="c2s_crc16_trailer",
                message="C2S frame carries 3-byte trailer structure with invalid CRC-16/IBM",
            )
        return True
    return verify_c2s_trailer(opcode, raw_body, stream_hash)


class DynamicMaskEngine:
    """Applies declarative field-aware masks and computes full-frame SHA-256 digests."""

    def __init__(self, rules: list[dict]) -> None:
        self._rules = list(rules)
        self._by_key: dict[tuple[str, int], list[dict]] = {}
        for rule in self._rules:
            key = (str(rule["direction"]).upper(), int(rule["opcode_id"]))
            self._by_key.setdefault(key, []).append(rule)

    @classmethod
    def from_file(cls, path: Path | str) -> DynamicMaskEngine:
        payload = json.loads(Path(path).read_text(encoding="utf-8"))
        return cls(payload["rules"])

    @property
    def rules(self) -> list[dict]:
        return list(self._rules)

    def rules_for(self, direction: str, opcode: int) -> list[dict]:
        return list(self._by_key.get((direction.upper(), int(opcode)), ()))

    def mask_frame(
        self,
        frame: bytes,
        direction: str = "S2C",
        normalizer: ItemSerialNormalizer | None = None,
    ) -> MaskResult:
        """Mask declared dynamic intervals after guard validation, then SHA-256 full frame."""
        norm_dir = direction.upper()
        total_len, stream_hash, opcode, raw_body = parse_frame(frame)
        body = bytearray(raw_body)
        applied: list[MaskedSpan] = []
        for rule in self.rules_for(norm_dir, opcode):
            applied.extend(self._apply_rule(body, rule, opcode, normalizer))
        masked_frame = build_frame(opcode, bytes(body), stream_hash)
        if norm_dir == "C2S" and applied and _has_valid_c2s_trailer(opcode, raw_body, stream_hash):
            masked_frame = recompute_c2s_frame_trailer(masked_frame)
            applied.append(
                MaskedSpan(
                    rule_id=f"c2s_0x{opcode:04X}_crc16_trailer",
                    offset=len(body) - 2,
                    length=2,
                    action="recompute_c2s_crc16",
                    reason="Recompute C2S CRC-16/IBM trailer over masked payload for deterministic SHA-256",
                )
            )
        digest = hashlib.sha256(masked_frame).hexdigest()
        return MaskResult(
            direction=norm_dir,
            opcode=opcode,
            original_len=total_len,
            masked_frame=masked_frame,
            sha256_hex=digest,
            applied_spans=tuple(applied),
        )

    def _apply_rule(
        self,
        body: bytearray,
        rule: dict,
        opcode: int,
        normalizer: ItemSerialNormalizer | None,
    ) -> list[MaskedSpan]:
        kind = rule["kind"]
        if kind == "fixed_offset":
            return _apply_fixed_offset(body, rule, opcode, normalizer)
        if kind == "datetime_tag":
            return _apply_datetime_tag(body, rule, opcode)
        if kind == "struct_field_offset":
            return _apply_struct_field(body, rule, opcode, normalizer)
        if kind in ("positional_wstring", "positional_scalar"):
            return _apply_positional(body, rule, opcode, normalizer)
        raise ValueError(f"Unsupported rule kind {kind!r} in rule {rule.get('rule_id')}")


def compare_golden_frame(
    expected_sha256: str,
    frame: bytes,
    *,
    direction: str = "S2C",
    engine: DynamicMaskEngine,
    normalizer: ItemSerialNormalizer | None = None,
) -> tuple[bool, MaskResult]:
    """Compare a frame's masked SHA-256 against a golden digest."""
    result = engine.mask_frame(frame, direction=direction, normalizer=normalizer)
    return result.sha256_hex == expected_sha256, result
