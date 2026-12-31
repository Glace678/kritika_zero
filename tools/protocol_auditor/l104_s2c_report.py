# 模块职责：构建 S2C 三源审计报告的冲突记录、字段漂移记录与双路径字节偏移对照表。
# 上游入口：由 tools/protocol_auditor/l104_s2c_wire_diff_pr1430.py 调用，纯数据构造无副作用。
# 线程模型：纯函数无共享状态，所有输入数据均为只读结构。
# 修改指南：变更 JSON 报告字段后同步更新 test_l104_s2c_wire_diff_pr1430.py 断言。

"""Report record builders and dual-path byte-offset tables for L104 S2C auditor."""

from l104_java_codec_parser import JavaFieldSpec, JavaOpcodeCodec
from l104_s2c_sources import (
    TsvField,
    TsvOpcodeEntry,
    XmlField,
    XmlProtocolEntry,
    compute_field_offsets,
    estimate_field_bytes,
    hash16,
)


def format_line_ref(path: str, start: int, end: int | None = None) -> str:
    if end is not None and end > start:
        return f"{path}:L{start}-L{end}"
    return f"{path}:L{start}"


def java_source_info(jfield: JavaFieldSpec | None) -> dict[str, object] | None:
    if jfield is None:
        return None
    info: dict[str, object] = {
        "file": jfield.source_path,
        "line_start": jfield.line_start,
        "line_end": jfield.line_end,
        "ref": format_line_ref(jfield.source_path, jfield.line_start, jfield.line_end),
        "type_tag": jfield.type_tag,
        "kind": jfield.kind,
        "nesting_depth": jfield.nesting_depth,
        "inner_type_tags": list(jfield.inner_type_tags),
    }
    if jfield.callee_path:
        info["callee_file"] = jfield.callee_path
        info["callee_line_start"] = jfield.callee_line_start
        info["callee_line_end"] = jfield.callee_line_end
        info["callee_ref"] = format_line_ref(
            jfield.callee_path, jfield.callee_line_start, jfield.callee_line_end
        )
    return info


def build_dual_path_offsets(
    entry: TsvOpcodeEntry,
    conflict_idx: int,
    expected_tag: int,
    actual_tag: int,
    inner_tags: tuple[int, ...],
) -> dict[str, object]:
    """Build field-by-field byte offset comparison under both container tag paths."""
    base_offsets = compute_field_offsets([f.field_type for f in entry.fields])
    catalog_rows: list[dict[str, object]] = []
    runtime_rows: list[dict[str, object]] = []
    cursor = 0
    for idx, fld in enumerate(entry.fields):
        size = estimate_field_bytes(fld.field_type)
        catalog_rows.append(
            {
                "field_index": idx,
                "field_name": fld.name,
                "byte_offset": cursor,
                "min_bytes": size,
                "type_tag": expected_tag if idx == conflict_idx else fld.type_tag,
            }
        )
        runtime_entry: dict[str, object] = {
            "field_index": idx,
            "field_name": fld.name,
            "byte_offset": cursor,
            "min_bytes": size,
            "type_tag": actual_tag if idx == conflict_idx else fld.type_tag,
        }
        if idx == conflict_idx and inner_tags:
            runtime_entry["non_empty_nested_header_bytes"] = 8 + 8 * len(inner_tags)
            runtime_entry["inner_type_tags"] = list(inner_tags)
        runtime_rows.append(runtime_entry)
        cursor += size
    return {
        "conflict_field_offset": base_offsets[conflict_idx] if conflict_idx < len(base_offsets) else 0,
        "catalog_path_type_tag": expected_tag,
        "runtime_path_type_tag": actual_tag,
        "catalog_path_fields": catalog_rows,
        "runtime_path_fields": runtime_rows,
    }


def make_name_drift_record(
    entry: TsvOpcodeEntry,
    xml_entry: XmlProtocolEntry,
    idx: int,
    tf: TsvField,
    xf: XmlField,
    byte_offset: int,
) -> dict[str, object]:
    return {
        "code": "SCHEMA_FIELD_NAME_DRIFT",
        "severity": "P2",
        "opcode": entry.opcode,
        "opcode_hex": f"0x{entry.opcode:04X}",
        "message": entry.message,
        "field_index": idx,
        "tsv_field_name": tf.name,
        "xml_field_name": xf.name,
        "expected": {"name_hash": hash16(tf.name), "type_tag": tf.type_tag},
        "actual": {"name_hash": hash16(xf.name), "type_tag": xf.type_tag},
        "estimated_byte_offset": byte_offset,
        "sources": {
            "tsv": {
                "file": entry.source_path,
                "line": entry.lineno,
                "ref": format_line_ref(entry.source_path, entry.lineno),
            },
            "xml": {
                "file": xml_entry.source_path,
                "line": xml_entry.lineno,
                "ref": format_line_ref(xml_entry.source_path, xml_entry.lineno),
            },
        },
    }


def _tsv_source_ref(entry: TsvOpcodeEntry) -> dict[str, object]:
    return {
        "file": entry.source_path,
        "line": entry.lineno,
        "ref": format_line_ref(entry.source_path, entry.lineno),
    }


def _xml_conflict_source(xml_entry: XmlProtocolEntry, xf: XmlField) -> dict[str, object]:
    return {
        "file": xml_entry.source_path,
        "line": xml_entry.lineno,
        "ref": format_line_ref(xml_entry.source_path, xml_entry.lineno),
        "type_tag": xf.type_tag,
        "nesting_depth": xf.nesting_depth,
        "inner_type_tags": list(xf.inner_type_tags),
    }


def make_xml_type_conflict_record(
    entry: TsvOpcodeEntry,
    xml_entry: XmlProtocolEntry,
    jfield: JavaFieldSpec | None,
    idx: int,
    tf: TsvField,
    xf: XmlField,
    byte_offset: int,
) -> dict[str, object]:
    sources: dict[str, object] = {
        "tsv": _tsv_source_ref(entry),
        "xml": _xml_conflict_source(xml_entry, xf),
    }
    jinfo = java_source_info(jfield)
    if jinfo is not None:
        sources["java"] = jinfo
    return {
        "code": "STRUCT_HDR_CONFLICT",
        "severity": "P1",
        "reason": "outer_container_type_tag_conflict",
        "opcode": entry.opcode,
        "opcode_hex": f"0x{entry.opcode:04X}",
        "message": entry.message,
        "field_index": idx,
        "field_name": tf.name,
        "expected": {"name_hash": tf.name_hash, "type_tag": tf.type_tag, "kind": tf.field_type},
        "actual": {
            "name_hash": hash16(xf.name),
            "type_tag": xf.type_tag,
            "kind": xf.kind,
            "nesting_depth": xf.nesting_depth,
            "inner_type_tags": list(xf.inner_type_tags),
        },
        "estimated_byte_offset": byte_offset,
        "sources": sources,
        "offset_comparison": build_dual_path_offsets(
            entry, idx, tf.type_tag, xf.type_tag, xf.inner_type_tags
        ),
        "remediation_hint": (
            f"Read-only audit: inspect client OnPacket/serialize_va {entry.serialize_va} "
            f"for {entry.message}.{tf.name} before unlocking PR to align "
            f"type_tag {tf.type_tag} vs {xf.type_tag}."
        ),
    }


def make_java_type_conflict_record(
    entry: TsvOpcodeEntry,
    xml_entry: XmlProtocolEntry | None,
    jf: JavaFieldSpec,
    idx: int,
    tf: TsvField,
    byte_offset: int,
) -> dict[str, object]:
    sources: dict[str, object] = {
        "tsv": {
            "file": entry.source_path,
            "line": entry.lineno,
            "ref": format_line_ref(entry.source_path, entry.lineno),
        },
        "java": java_source_info(jf),
    }
    if xml_entry is not None:
        sources["xml"] = {
            "file": xml_entry.source_path,
            "line": xml_entry.lineno,
            "ref": format_line_ref(xml_entry.source_path, xml_entry.lineno),
        }
    return {
        "code": "STRUCT_HDR_CONFLICT",
        "severity": "P1",
        "reason": "java_codec_type_tag_conflict",
        "opcode": entry.opcode,
        "opcode_hex": f"0x{entry.opcode:04X}",
        "message": entry.message,
        "field_index": idx,
        "field_name": tf.name,
        "expected": {"name_hash": tf.name_hash, "type_tag": tf.type_tag, "kind": tf.field_type},
        "actual": {
            "name_hash": hash16(jf.name),
            "type_tag": jf.type_tag,
            "kind": jf.kind,
            "nesting_depth": jf.nesting_depth,
            "inner_type_tags": list(jf.inner_type_tags),
        },
        "estimated_byte_offset": byte_offset,
        "sources": sources,
        "offset_comparison": build_dual_path_offsets(
            entry, idx, tf.type_tag, jf.type_tag, jf.inner_type_tags
        ),
        "remediation_hint": (
            f"Read-only audit: Java codec writes type_tag={jf.type_tag} for "
            f"{entry.message}.{tf.name} while catalog declares {tf.type_tag}."
        ),
    }


def make_missing_field_conflict(
    entry: TsvOpcodeEntry,
    xml_entry: XmlProtocolEntry | None,
    java_codec: JavaOpcodeCodec | None,
    missing_names: list[str],
    source_name: str,
) -> dict[str, object]:
    offsets = compute_field_offsets([f.field_type for f in entry.fields])
    first_idx = next((f.index for f in entry.fields if f.name in missing_names), 0)
    sources: dict[str, object] = {
        "tsv": {
            "file": entry.source_path,
            "line": entry.lineno,
            "ref": format_line_ref(entry.source_path, entry.lineno),
        }
    }
    if xml_entry is not None:
        sources["xml"] = {
            "file": xml_entry.source_path,
            "line": xml_entry.lineno,
            "ref": format_line_ref(xml_entry.source_path, xml_entry.lineno),
        }
    if java_codec is not None:
        sources["java"] = {
            "file": java_codec.source_path,
            "line_start": java_codec.line_start,
            "line_end": java_codec.line_end,
            "ref": format_line_ref(java_codec.source_path, java_codec.line_start, java_codec.line_end),
        }
    return {
        "code": "STRUCT_HDR_CONFLICT",
        "severity": "P1",
        "reason": f"{source_name}_field_omitted",
        "opcode": entry.opcode,
        "opcode_hex": f"0x{entry.opcode:04X}",
        "message": entry.message,
        "field_index": first_idx,
        "field_name": missing_names[0] if missing_names else "",
        "missing_fields": missing_names,
        "expected": {"field_count": len(entry.fields)},
        "actual": {"missing_in": source_name, "missing_count": len(missing_names)},
        "estimated_byte_offset": offsets[first_idx] if first_idx < len(offsets) else 0,
        "sources": sources,
        "remediation_hint": (
            f"Read-only audit: restore missing field(s) {missing_names} in {source_name} "
            f"after verifying client handler {entry.serialize_va}."
        ),
    }
