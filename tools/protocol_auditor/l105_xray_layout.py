# 【模块职责】提供与 NativeWireCodec 位级一致的 hash16 复算与协议字节布局 X 光遍历。
# 【上游入口与下游输出】供 l105_struct_alignment_checker_pr1452 调用；输入 XML 节点与只读源码路径，输出布局槽位与盲区清单。
# 【线程模型与不变量】纯函数无全局可变状态；遇到 unsupported 或 RawValue 透传立即标记 OPAQUE_UNPROVEN 并中止分支固定偏移累加。
# 【安全修改指南】修改偏移或哈希逻辑后运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v。

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import re
import xml.etree.ElementTree as ET

OPAQUE_UNPROVEN = "OPAQUE_UNPROVEN"
HASH_MODULUS = 64000000
HASH_BASE = 31
HASH_MASK = 0xFFFF
HEADER_BYTES = 4
CONTAINER_HEADER_BYTES = 8
DATE_TOTAL_BYTES = 12
DATE_TYPE_TAG = 30425
LIST_TYPE_TAG = 14652
MAP_TYPE_TAG = 52878

FIXED_SCALAR_SIZES: dict[str, int] = {
    "u8": 1,
    "i8": 1,
    "bool8": 1,
    "u16": 2,
    "i16": 2,
    "u32": 4,
    "i32": 4,
    "f32": 4,
    "u64": 8,
    "i64": 8,
    "f64": 8,
    "vec2f": 8,
    "vec3f": 12,
}
VARIABLE_SCALARS = frozenset({"wstring", "string"})


@dataclass
class BranchCursor:
    """记录单个顺序分支上的固定偏移推进与不透明盲区熔断状态。"""

    fixed_offset: int | None = 0
    halted_by_opaque: bool = False

    def advance(self, byte_count: int) -> None:
        if self.halted_by_opaque or self.fixed_offset is None:
            return
        self.fixed_offset += byte_count

    def mark_dynamic(self) -> None:
        self.fixed_offset = None

    def halt_opaque(self) -> None:
        self.halted_by_opaque = True
        self.fixed_offset = None


def apple_hash16(name: str) -> int:
    """复现 NativeWireCodec.java:23-31 的 31 进制取模 64000000 低 16 位哈希。"""
    encoded = name.encode("utf-16-le")
    identifier = 0
    for offset in range(0, len(encoded), 2):
        code_unit = encoded[offset] | (encoded[offset + 1] << 8)
        identifier = ((code_unit % HASH_BASE) + identifier * HASH_BASE) % HASH_MODULUS
    return identifier & HASH_MASK


def classify_unsupported_reason(reason: str) -> str:
    """对 unsupported 节点的 reason 原文做结构化归类。"""
    if reason.startswith("Native writer not exported:"):
        return "native_writer_not_exported"
    if reason == "Missing or recursive native writer":
        return "missing_or_recursive_native_writer"
    if reason.startswith("Unsupported native slot"):
        return "unsupported_native_slot"
    if reason.startswith("Unresolved native field"):
        return "unresolved_native_field"
    return "other_unproven_reason"


def inspect_custom_hud_offsets_passthrough(
    role_codec_path: Path,
    schema_writer: str | None = None,
) -> dict[str, object] | None:
    """只读核验 RolePlayerInfoNativeCodec.customHudOffsets 的 RawValue 透传边界。"""
    if not role_codec_path.is_file():
        return None
    lines = role_codec_path.read_text(encoding="utf-8").splitlines()
    start_line, end_line, method_body = _extract_custom_hud_method(lines)
    if start_line is None:
        return None
    guard_match = re.search(r'entryWire\.error\("([^"]+)"\)', method_body)
    read_guard = guard_match.group(1) if guard_match else ""
    uses_raw_value = 'entryWire.input("RawValue")' in method_body
    writes_raw_bytes = "entryWire.out.writeBytes(bytes)" in method_body
    if not (uses_raw_value and writes_raw_bytes):
        return None
    native_type = "Apple::CustomHudOffset"
    return {
        "status": OPAQUE_UNPROVEN,
        "field": "CustomHudOffsets",
        "source_file": role_codec_path.as_posix(),
        "method": "customHudOffsets",
        "line_start": start_line,
        "line_end": end_line,
        "opcodes": [1230, 8568],
        "container_type_tag": MAP_TYPE_TAG,
        "value_native_type": native_type,
        "value_type_tag": apple_hash16(native_type),
        "passthrough_input_field": "RawValue",
        "writer": schema_writer,
        "reason": read_guard,
        "offset_accumulation_halted": True,
        "write_behavior": "直接透传 RawValue 原始字节，未校验内部字段偏移与对齐",
    }


def _extract_custom_hud_method(lines: list[str]) -> tuple[int | None, int | None, str]:
    start_idx: int | None = None
    for idx, line in enumerate(lines):
        if "static void customHudOffsets(" in line:
            start_idx = idx
            break
    if start_idx is None:
        return None, None, ""
    brace_depth = 0
    end_idx = start_idx
    for idx in range(start_idx, len(lines)):
        brace_depth += lines[idx].count("{") - lines[idx].count("}")
        end_idx = idx
        if brace_depth == 0 and idx > start_idx:
            break
    body = "\n".join(lines[start_idx : end_idx + 1])
    return start_idx + 1, end_idx + 1, body


def build_protocol_xray(protocol_elem: ET.Element) -> dict[str, object]:
    """构建单条协议的字节布局 X 光卡，并收集 typeTag 漂移与不透明盲区。"""
    opcode = int(protocol_elem.attrib["opcode"])
    native_class = protocol_elem.attrib["nativeClass"]
    writer = protocol_elem.attrib.get("writer")
    context = {
        "opcode": opcode,
        "native_class": native_class,
        "object_count": 0,
        "typetag_drift": [],
        "opaque_slots": [],
    }
    cursor = BranchCursor(fixed_offset=0, halted_by_opaque=False)
    slots = [_visit_node(child, "", cursor, context) for child in protocol_elem]
    return {
        "opcode": opcode,
        "native_class": native_class,
        "writer": writer,
        "object_count": context["object_count"],
        "has_typetag_drift": bool(context["typetag_drift"]),
        "has_opaque_unproven": bool(context["opaque_slots"]),
        "branch_offset_halted": cursor.halted_by_opaque,
        "final_fixed_offset": cursor.fixed_offset,
        "slots": slots,
        "typetag_drift": context["typetag_drift"],
        "opaque_slots": context["opaque_slots"],
    }


def _visit_node(
    elem: ET.Element,
    parent_path: str,
    cursor: BranchCursor,
    context: dict[str, object],
) -> dict[str, object]:
    label = elem.attrib.get("name") or elem.tag
    field_path = f"{parent_path}.{label}" if parent_path else label
    kind = elem.attrib.get("kind", "")
    if kind == "scalar":
        return _visit_scalar(elem, field_path, cursor)
    if kind == "date":
        return _visit_date(field_path, cursor)
    if kind == "object":
        return _visit_object(elem, field_path, cursor, context)
    if kind in ("list", "map"):
        return _visit_container(elem, field_path, kind, cursor, context)
    if kind == "unsupported":
        return _visit_unsupported(elem, field_path, cursor, context)
    raise ValueError(f"Unsupported schema kind {kind!r} at {field_path}")


def _visit_scalar(elem: ET.Element, field_path: str, cursor: BranchCursor) -> dict[str, object]:
    scalar_type = elem.attrib.get("type", "")
    start_offset = None if cursor.halted_by_opaque else cursor.fixed_offset
    blocked = cursor.halted_by_opaque
    if scalar_type in FIXED_SCALAR_SIZES:
        size = FIXED_SCALAR_SIZES[scalar_type]
        cursor.advance(size)
        return _scalar_slot(field_path, scalar_type, start_offset, size, False, blocked)
    if scalar_type in VARIABLE_SCALARS:
        cursor.mark_dynamic()
        return _scalar_slot(field_path, scalar_type, start_offset, None, True, blocked)
    raise ValueError(f"Unknown scalar type {scalar_type!r} at {field_path}")


def _scalar_slot(
    field_path: str,
    scalar_type: str,
    fixed_offset: int | None,
    size_bytes: int | None,
    variable_length: bool,
    blocked_by_opaque: bool,
) -> dict[str, object]:
    return {
        "field_path": field_path,
        "kind": "scalar",
        "scalar_type": scalar_type,
        "status": "PROVEN",
        "fixed_offset": fixed_offset,
        "size_bytes": size_bytes,
        "variable_length": variable_length,
        "blocked_by_opaque": blocked_by_opaque,
    }


def _visit_date(field_path: str, cursor: BranchCursor) -> dict[str, object]:
    start_offset = None if cursor.halted_by_opaque else cursor.fixed_offset
    blocked = cursor.halted_by_opaque
    cursor.advance(DATE_TOTAL_BYTES)
    return {
        "field_path": field_path,
        "kind": "date",
        "status": "PROVEN",
        "type_tag": DATE_TYPE_TAG,
        "fixed_offset": start_offset,
        "size_bytes": DATE_TOTAL_BYTES,
        "blocked_by_opaque": blocked,
    }


def _visit_object(
    elem: ET.Element,
    field_path: str,
    cursor: BranchCursor,
    context: dict[str, object],
) -> dict[str, object]:
    context["object_count"] = int(context["object_count"]) + 1
    native_type = elem.attrib.get("nativeType", "")
    xml_type_tag = int(elem.attrib["typeTag"])
    expected_tag = apple_hash16(native_type)
    writer = elem.attrib.get("writer")
    start_offset = None if cursor.halted_by_opaque else cursor.fixed_offset
    blocked = cursor.halted_by_opaque
    drifted = xml_type_tag != expected_tag
    if drifted:
        context["typetag_drift"].append(
            {
                "opcode": context["opcode"],
                "native_class": context["native_class"],
                "field_path": field_path,
                "native_type": native_type,
                "xml_type_tag": xml_type_tag,
                "expected_hash16": expected_tag,
                "delta": xml_type_tag - expected_tag,
                "writer": writer,
                "severity": "WARNING_READONLY",
                "action": "RETAIN_LIVE_TAG_PENDING_CAPTURE",
            }
        )
    cursor.advance(HEADER_BYTES)
    children = [_visit_node(child, field_path, cursor, context) for child in elem]
    return {
        "field_path": field_path,
        "kind": "object",
        "status": "TYPETAG_DRIFT" if drifted else "PROVEN",
        "native_type": native_type,
        "xml_type_tag": xml_type_tag,
        "expected_hash16": expected_tag,
        "writer": writer,
        "fixed_offset": start_offset,
        "header_bytes": HEADER_BYTES,
        "blocked_by_opaque": blocked,
        "branch_offset_halted": cursor.halted_by_opaque,
        "fields": children,
    }


def _visit_container(
    elem: ET.Element,
    field_path: str,
    kind: str,
    cursor: BranchCursor,
    context: dict[str, object],
) -> dict[str, object]:
    start_offset = None if cursor.halted_by_opaque else cursor.fixed_offset
    blocked = cursor.halted_by_opaque
    container_tag = MAP_TYPE_TAG if kind == "map" else LIST_TYPE_TAG
    cursor.mark_dynamic()
    entry_cursor = BranchCursor(fixed_offset=0, halted_by_opaque=False)
    entry_slots = [_visit_node(child, field_path, entry_cursor, context) for child in elem]
    return {
        "field_path": field_path,
        "kind": kind,
        "status": OPAQUE_UNPROVEN if entry_cursor.halted_by_opaque else "PROVEN",
        "native_type": elem.attrib.get("nativeType", ""),
        "container_type_tag": container_tag,
        "fixed_offset": start_offset,
        "header_bytes": CONTAINER_HEADER_BYTES,
        "blocked_by_opaque": blocked,
        "entry_branch_offset_halted": entry_cursor.halted_by_opaque,
        "entry_slots": entry_slots,
    }


def _visit_unsupported(
    elem: ET.Element,
    field_path: str,
    cursor: BranchCursor,
    context: dict[str, object],
) -> dict[str, object]:
    start_offset = None if cursor.halted_by_opaque else cursor.fixed_offset
    blocked = cursor.halted_by_opaque
    native_type = elem.attrib.get("nativeType", "")
    writer = elem.attrib.get("writer")
    reason = elem.attrib.get("reason", "")
    reason_category = classify_unsupported_reason(reason)
    cursor.halt_opaque()
    opaque_record = {
        "status": OPAQUE_UNPROVEN,
        "opcode": context["opcode"],
        "native_class": context["native_class"],
        "field_path": field_path,
        "native_type": native_type,
        "writer": writer,
        "reason": reason,
        "reason_category": reason_category,
        "fixed_offset_before_halt": start_offset,
        "offset_accumulation_halted": True,
    }
    context["opaque_slots"].append(opaque_record)
    return {
        "field_path": field_path,
        "kind": "unsupported",
        "status": OPAQUE_UNPROVEN,
        "native_type": native_type,
        "writer": writer,
        "reason": reason,
        "reason_category": reason_category,
        "fixed_offset": start_offset,
        "size_bytes": None,
        "blocked_by_opaque": blocked,
        "offset_accumulation_halted": True,
    }
