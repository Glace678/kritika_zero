#!/usr/bin/env python3
"""
【模块职责】纯标准库 L105 跨 ABI 结构体对齐、端序、填充槽位与 Java 协议编解码器静态审计工具。
【上游入口与下游输出】读取 native_structured_schema.xml、native_scalar_schema.tsv、p12_s2c_catalog.tsv、tools/P14_PAD_CATALOG.md 与 Java 编解码器源码，输出字节布局 X 光卡及 JSON 审计报告。
【线程模型与不变量】无状态纯只读离线分析；不改动现网协议布局与存量源码；仅依赖 Python 3 标准库。
【安全修改指南（供人类与轻量 AI 阅读）】修改规则或对齐表后执行 `python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v`。
"""

from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
import pathlib
import re
import sys
import time
import xml.etree.ElementTree as ET
from dataclasses import asdict, dataclass
from typing import Any

_AUDITOR_DIR = str(pathlib.Path(__file__).resolve().parent)
if _AUDITOR_DIR not in sys.path:
    sys.path.insert(0, _AUDITOR_DIR)

from l105_endian_rules import EndianFinding, audit_bytebuffer_endian  # noqa: E402
from l105_float_hazard_audit import (  # noqa: E402
    RISK_UNVALIDATED,
    RISK_WRITE_BEFORE_CHECK,
    audit_java_directory as audit_float_hazards_in_directory,
    audit_java_source as audit_float_hazards_in_source,
)
from l105_java_lexer import strip_comments_and_strings  # noqa: E402
from l105_primitive_contract_matrix import (  # noqa: E402
    build_primitive_contract_matrix,
    build_primitive_contract_matrix_from_sources,
)
from l105_skip_shift_rules import (  # noqa: E402
    ShiftFinding,
    SkipFinding,
    audit_magic_skips,
    audit_signed_shifts,
)
from l105_xray_layout import (  # noqa: E402
    OPAQUE_UNPROVEN,
    apple_hash16,
    build_protocol_xray,
    classify_unsupported_reason,
    inspect_custom_hud_offsets_passthrough,
)

# Wire compact layout specification: (min_bytes, is_variable)
WIRE_SCALAR_SPEC: dict[str, tuple[int, bool]] = {
    "bool8": (1, False),
    "bool": (1, False),
    "u8": (1, False),
    "i8": (1, False),
    "u16": (2, False),
    "i16": (2, False),
    "u32": (4, False),
    "i32": (4, False),
    "f32": (4, False),
    "u64": (8, False),
    "i64": (8, False),
    "f64": (8, False),
    "vec2f": (8, False),
    "vec3f": (12, False),
    "wstring": (4, True),  # u16 code_unit_count + u16 NUL terminator (UTF-16LE)
    "string": (3, True),   # u16 byte_count + u8 NUL terminator (ISO-8859-1)
}

# MSVC x86 (/Zp8 default 32-bit ABI) natural size & alignment: (sizeof, alignof)
MSVC_X86_SCALAR_SPEC: dict[str, tuple[int, int]] = {
    "bool8": (1, 1),
    "bool": (1, 1),
    "u8": (1, 1),
    "i8": (1, 1),
    "u16": (2, 2),
    "i16": (2, 2),
    "u32": (4, 4),
    "i32": (4, 4),
    "f32": (4, 4),
    "u64": (8, 8),
    "i64": (8, 8),
    "f64": (8, 8),
    "vec2f": (8, 4),
    "vec3f": (12, 4),
    "wstring": (24, 4),    # MSVC x86 std::wstring (SSO buffer + size + res)
    "string": (24, 4),     # MSVC x86 std::string (SSO buffer + size + res)
}

DATE_WIRE_BYTES = 12  # 2-byte fieldTag + 2-byte typeTag(30425) + 8-byte i64
DATE_TYPE_TAG = 30425
DATE_MSVC_SPEC = (8, 8)
CONTAINER_WIRE_HEADER_BYTES = 8  # 2-byte fieldTag + 2-byte typeTag + 4-byte u32 size
CONTAINER_MSVC_SPEC = (12, 4)    # MSVC x86 std::vector / std::map / std::set
OBJECT_WIRE_HEADER_BYTES = 4     # 2-byte fieldTag + 2-byte typeTag
OBJECT_MSVC_SLOT_SPEC = (4, 4)

SCALAR_TO_XML_TYPE: dict[str, tuple[str, str]] = {
    "bool": ("scalar", "bool8"),
    "date_time": ("date", ""),
}

JAVA_CODEC_PATTERN = re.compile(
    r"^(Native.*Codec|Role.*NativeCodec|NpcSpawn.*|StageLifecycleNativeCodec"
    r"|.*NativeCodec|NativeWireFloats|PacketReader|PacketWriter|P12.*Codec)\.java$"
)


@dataclass(frozen=True)
class FieldSpec:
    name: str
    kind: str
    scalar_type: str = ""
    type_tag: str = ""
    native_type: str = ""
    wire_offset: int | None = None
    wire_bytes: int | None = None


@dataclass(frozen=True)
class Finding:
    rule_id: str
    category: str
    severity: str
    location: str
    message: str
    evidence: str = ""


def _field_specs(field: FieldSpec) -> tuple[int, bool, int, int]:
    """Return (wire_min_bytes, wire_variable, msvc_size, msvc_align)."""
    if field.kind == "scalar":
        w_sz, w_var = WIRE_SCALAR_SPEC.get(field.scalar_type, (4, True))
        m_sz, m_al = MSVC_X86_SCALAR_SPEC.get(field.scalar_type, (4, 4))
        return w_sz, w_var, m_sz, m_al
    if field.kind == "date":
        return DATE_WIRE_BYTES, False, DATE_MSVC_SPEC[0], DATE_MSVC_SPEC[1]
    if field.kind in ("list", "map"):
        return CONTAINER_WIRE_HEADER_BYTES, True, CONTAINER_MSVC_SPEC[0], CONTAINER_MSVC_SPEC[1]
    if field.kind == "object":
        return OBJECT_WIRE_HEADER_BYTES, True, OBJECT_MSVC_SLOT_SPEC[0], OBJECT_MSVC_SLOT_SPEC[1]
    return 0, True, 4, 4


def build_xray_card(
    entity_id: str,
    name: str,
    source: str,
    fields: list[FieldSpec],
    extra: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Compute dual-view (compact wire vs MSVC x86 natural alignment) byte-layout X-ray card."""
    wire_offset = 0
    msvc_offset = 0
    max_align = 1
    total_padding = 0
    has_variable_wire = False
    layout_rows: list[dict[str, Any]] = []
    padding_slots: list[dict[str, Any]] = []
    sig_parts: list[str] = [entity_id, name]

    for idx, field in enumerate(fields):
        w_sz, w_var, m_sz, m_al = _field_specs(field)
        if w_var:
            has_variable_wire = True
        rem = msvc_offset % m_al
        pad_before = (m_al - rem) if rem else 0
        if pad_before:
            padding_slots.append(
                {
                    "offset": msvc_offset,
                    "bytes": pad_before,
                    "kind": "internal",
                    "before_field": field.name,
                }
            )
            msvc_offset += pad_before
            total_padding += pad_before

        row = {
            "ordinal": idx,
            "name": field.name,
            "kind": field.kind,
            "type": field.scalar_type or field.kind,
            "type_tag": field.type_tag,
            "wire_offset": wire_offset,
            "wire_min_bytes": w_sz,
            "wire_variable": w_var,
            "msvc_x86_offset": msvc_offset,
            "msvc_x86_size": m_sz,
            "msvc_x86_align": m_al,
            "msvc_x86_padding_before": pad_before,
            "offset_delta": msvc_offset - wire_offset,
        }
        layout_rows.append(row)
        sig_parts.append(
            f"{idx}:{field.name}:{field.kind}:{field.scalar_type}:{field.type_tag}:{wire_offset}:{w_sz}:{int(w_var)}"
        )
        wire_offset += w_sz
        msvc_offset += m_sz
        if m_al > max_align:
            max_align = m_al

    tail_padding = 0
    if msvc_offset > 0:
        rem = msvc_offset % max_align
        if rem:
            tail_padding = max_align - rem
            padding_slots.append(
                {
                    "offset": msvc_offset,
                    "bytes": tail_padding,
                    "kind": "tail",
                    "before_field": "<end_of_struct>",
                }
            )
            msvc_offset += tail_padding
            total_padding += tail_padding

    wire_hash = hashlib.sha256("|".join(sig_parts).encode("utf-8")).hexdigest()
    card: dict[str, Any] = {
        "id": entity_id,
        "name": name,
        "source": source,
        "field_count": len(fields),
        "wire_min_bytes": wire_offset,
        "wire_fixed_layout": not has_variable_wire,
        "msvc_x86_sizeof": msvc_offset,
        "msvc_x86_max_align": max_align,
        "msvc_x86_tail_padding": tail_padding,
        "msvc_x86_total_padding": total_padding,
        "padding_slots": padding_slots,
        "wire_layout_sha256": wire_hash,
        "fields": layout_rows,
    }
    if extra:
        card.update(extra)
    return card


def _xml_child_fields(elem: ET.Element) -> list[FieldSpec]:
    specs: list[FieldSpec] = []
    for child in elem.findall("field"):
        wire_offset_raw = child.attrib.get("wireOffset")
        wire_bytes_raw = child.attrib.get("wireBytes")
        specs.append(
            FieldSpec(
                name=child.attrib.get("name", ""),
                kind=child.attrib.get("kind", ""),
                scalar_type=child.attrib.get("type", ""),
                type_tag=child.attrib.get("typeTag", ""),
                native_type=child.attrib.get("nativeType", ""),
                wire_offset=int(wire_offset_raw) if wire_offset_raw is not None else None,
                wire_bytes=int(wire_bytes_raw) if wire_bytes_raw is not None else None,
            )
        )
    return specs


def _collect_nested_objects(
    elem: ET.Element,
    opcode: int,
    protocol_class: str,
    path_prefix: str,
    out_objects: list[dict[str, Any]],
) -> None:
    for child in elem:
        tag = child.tag
        kind = child.attrib.get("kind", "")
        child_name = child.attrib.get("name", tag)
        next_path = f"{path_prefix}.{child_name}" if path_prefix else child_name
        if kind == "object":
            obj_fields = _xml_child_fields(child)
            out_objects.append(
                {
                    "opcode": opcode,
                    "protocol_class": protocol_class,
                    "path": next_path,
                    "type_tag": child.attrib.get("typeTag", ""),
                    "native_type": child.attrib.get("nativeType", ""),
                    "writer": child.attrib.get("writer", ""),
                    "fields": obj_fields,
                }
            )
        _collect_nested_objects(child, opcode, protocol_class, next_path, out_objects)


def parse_structured_schema(xml_path: pathlib.Path) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Parse native_structured_schema.xml into protocol specs and nested object specs."""
    tree = ET.parse(xml_path)
    root = tree.getroot()
    protocols: list[dict[str, Any]] = []
    nested_objects: list[dict[str, Any]] = []
    for proto in root.findall("protocol"):
        opcode = int(proto.attrib["opcode"])
        native_class = proto.attrib.get("nativeClass", "")
        writer = proto.attrib.get("writer", "")
        fields = _xml_child_fields(proto)
        protocols.append(
            {
                "opcode": opcode,
                "native_class": native_class,
                "writer": writer,
                "fields": fields,
            }
        )
        _collect_nested_objects(proto, opcode, native_class, "", nested_objects)
    return protocols, nested_objects


def parse_scalar_schema(tsv_path: pathlib.Path) -> tuple[list[dict[str, Any]], int]:
    """Parse native_scalar_schema.tsv into per-opcode protocol records and row count."""
    grouped: dict[int, dict[str, Any]] = {}
    row_count = 0
    for raw_line in tsv_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        row_count += 1
        parts = line.split("\t")
        opcode = int(parts[0])
        class_name = parts[1]
        field_name = parts[3]
        wire_type = parts[4]
        writer = parts[5] if len(parts) > 5 else ""
        reader = parts[6] if len(parts) > 6 else ""
        entry = grouped.setdefault(
            opcode,
            {
                "opcode": opcode,
                "class_name": class_name,
                "writer": writer,
                "reader": reader,
                "fields": [],
            },
        )
        if wire_type != "empty":
            kind = "date" if wire_type == "date_time" else "scalar"
            scalar_type = "" if kind == "date" else wire_type
            type_tag = str(DATE_TYPE_TAG) if kind == "date" else ""
            entry["fields"].append(
                FieldSpec(name=field_name, kind=kind, scalar_type=scalar_type, type_tag=type_tag)
            )
    return list(grouped.values()), row_count


def parse_p12_catalog(tsv_path: pathlib.Path) -> dict[int, dict[str, Any]]:
    """Parse p12_s2c_catalog.tsv keyed by s2c_op."""
    catalog: dict[int, dict[str, Any]] = {}
    for raw_line in tsv_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        opcode = int(parts[0])
        catalog[opcode] = {
            "opcode": opcode,
            "wave": parts[1] if len(parts) > 1 else "",
            "system": parts[2] if len(parts) > 2 else "",
            "s2c_msg": parts[3] if len(parts) > 3 else "",
            "trigger_kind": parts[4] if len(parts) > 4 else "",
            "serialize_va": parts[5] if len(parts) > 5 else "",
            "onpacket_va": parts[6] if len(parts) > 6 else "",
            "field_spec": parts[7] if len(parts) > 7 else "",
        }
    return catalog


def inspect_p14_pad_catalog(md_path: pathlib.Path) -> dict[str, Any]:
    """Verify tools/P14_PAD_CATALOG.md semantics and clarify it is NOT a binary padding catalog."""
    if not md_path.exists():
        return {
            "path": str(md_path),
            "exists": False,
            "is_binary_padding_catalog": False,
            "semantic_classification": "missing",
            "note": "tools/P14_PAD_CATALOG.md not found",
        }
    text = md_path.read_text(encoding="utf-8")
    has_practice_pad = "PracticePadCatalog" in text or "练习手柄" in text
    first_heading = ""
    for line in text.splitlines():
        if line.strip().startswith("#"):
            first_heading = line.strip()
            break
    return {
        "path": str(md_path),
        "exists": True,
        "first_heading": first_heading,
        "is_binary_padding_catalog": False,
        "semantic_classification": (
            "practice_pad_skill_catalog" if has_practice_pad else "non_padding_documentation"
        ),
        "evidence_markers": [
            marker for marker in ("PracticePadCatalog", "练习手柄", "ClassInfo", "Skill") if marker in text
        ],
        "note": (
            "tools/P14_PAD_CATALOG.md is a PracticePadCatalog (练习手柄职业技能清单导出) "
            "documentation file, NOT a binary struct padding table."
        ),
    }


def cross_check_scalar_vs_structured(
    scalar_records: list[dict[str, Any]],
    structured_records: list[dict[str, Any]],
) -> list[Finding]:
    """Cross-check every scalar protocol against native_structured_schema.xml."""
    xml_by_op = {rec["opcode"]: rec for rec in structured_records}
    findings: list[Finding] = []
    for srec in scalar_records:
        op = srec["opcode"]
        if op not in xml_by_op:
            findings.append(
                Finding(
                    rule_id="L105-SCHEMA-001",
                    category="schema_cross_table_mismatch",
                    severity="error",
                    location=f"opcode:{op}",
                    message=f"Scalar opcode {op} ({srec['class_name']}) missing from native_structured_schema.xml",
                )
            )
            continue
        xfields: list[FieldSpec] = xml_by_op[op]["fields"]
        sfields: list[FieldSpec] = srec["fields"]
        if len(sfields) != len(xfields):
            findings.append(
                Finding(
                    rule_id="L105-SCHEMA-002",
                    category="schema_cross_table_mismatch",
                    severity="error",
                    location=f"opcode:{op}",
                    message=(
                        f"Field count mismatch for opcode {op}: scalar={len(sfields)} vs xml={len(xfields)}"
                    ),
                )
            )
            continue
        for idx, (sf, xf) in enumerate(zip(sfields, xfields)):
            expected = SCALAR_TO_XML_TYPE.get(
                "date_time" if sf.kind == "date" else sf.scalar_type,
                (sf.kind, sf.scalar_type),
            )
            actual = (xf.kind, xf.scalar_type)
            if sf.name != xf.name or actual != expected:
                findings.append(
                    Finding(
                        rule_id="L105-SCHEMA-003",
                        category="schema_cross_table_mismatch",
                        severity="error",
                        location=f"opcode:{op}.field[{idx}]",
                        message=(
                            f"Field mismatch at ordinal {idx}: scalar=({sf.name}, {expected}) "
                            f"vs xml=({xf.name}, {actual})"
                        ),
                    )
                )
    return findings


def _strip_java_comments_and_strings(line: str) -> str:
    """Remove // comments and string literals for low-false-positive token scanning."""
    no_str = re.sub(r'"(?:\\.|[^"\\])*"', '""', line)
    return no_str.split("//", 1)[0]


def audit_java_source(
    filename: str,
    source_text: str,
    cleaned: str | None = None,
    float_result: dict[str, Any] | None = None,
) -> list[Finding]:
    """Static audit of a single Java protocol codec source file across defect categories."""
    findings: list[Finding] = []
    lines = source_text.splitlines()

    # Call-site IEEE-754 float safety audit (replaces file-level L105-FLOAT-001 & PacketWriter exemption)
    float_audit = (
        float_result
        if float_result is not None
        else audit_float_hazards_in_source(source_text, filename)
    )
    for item in float_audit["findings"]:
        is_write_before = item["risk_type"] == RISK_WRITE_BEFORE_CHECK
        findings.append(
            Finding(
                rule_id="L105-FLOAT-002" if is_write_before else "L105-FLOAT-001",
                category="non_finite_float",
                severity="error",
                location=f"{filename}:{item['line']}",
                message=str(item["detail"]),
                evidence=str(item["api"]),
            )
        )

    cleaned_lines = cleaned.splitlines() if cleaned is not None else None

    for line_no, raw_line in enumerate(lines, 1):
        code = (
            cleaned_lines[line_no - 1]
            if cleaned_lines is not None and line_no <= len(cleaned_lines)
            else _strip_java_comments_and_strings(raw_line)
        )
        if not code.strip():
            continue
        loc = f"{filename}:{line_no}"

        # 1. Endianness reversal
        if re.search(r"\bByteOrder\.BIG_ENDIAN\b", code) or re.search(
            r"\bData(?:Input|Output)Stream\b", code
        ):
            findings.append(
                Finding(
                    rule_id="L105-ENDIAN-001",
                    category="endianness_reversal",
                    severity="error",
                    location=loc,
                    message="Big-endian byte order detected in little-endian native wire codec",
                    evidence=raw_line.strip(),
                )
            )
        if re.search(
            r"\[\s*(?:this\.)?(?:root\.)?pos\s*\][^\n|;]*<<\s*(?:8|16|24)\b(?!\s*\*)", code
        ):
            findings.append(
                Finding(
                    rule_id="L105-ENDIAN-002",
                    category="endianness_reversal",
                    severity="error",
                    location=loc,
                    message="Reversed byte shift on base cursor byte (big-endian assembly)",
                    evidence=raw_line.strip(),
                )
            )

        # 2. Wstring charset / NUL contract
        if re.search(r"\bUTF_16BE\b", code):
            findings.append(
                Finding(
                    rule_id="L105-STRING-001",
                    category="wstring_nul_or_charset_violation",
                    severity="error",
                    location=loc,
                    message="UTF_16BE charset violates native UTF_16LE wstring wire contract",
                    evidence=raw_line.strip(),
                )
            )
        if re.search(r"\bStandardCharsets\.UTF_16LE\b", code) and re.search(
            r"new\s+String\s*\([^)]*,\s*0\s*,\s*bytes\.length\s*,\s*StandardCharsets\.UTF_16LE\s*\)",
            code,
        ):
            findings.append(
                Finding(
                    rule_id="L105-STRING-002",
                    category="wstring_nul_or_charset_violation",
                    severity="error",
                    location=loc,
                    message="UTF_16LE wstring decoded without stripping 2-byte NUL terminator",
                    evidence=raw_line.strip(),
                )
            )

        # 3. Signed right-shift / unmasked byte sign-extension
        if re.search(
            r"\b(?:out\.write|writeByte|put)\s*\([^;]*(?<!>)>>(?!>)\s*(?:8|16|24|32)\b", code
        ):
            findings.append(
                Finding(
                    rule_id="L105-BIT-001",
                    category="signed_extension_bug",
                    severity="error",
                    location=loc,
                    message="Signed arithmetic right-shift '>>' used during unsigned wire serialization; use '>>>'",
                    evidence=raw_line.strip(),
                )
            )
        if re.search(
            r"\b(?:body|data|buf|payload)\s*\[[^\]]+\]\s*<<\s*(?:8|16|24)\b", code
        ):
            findings.append(
                Finding(
                    rule_id="L105-BIT-002",
                    category="signed_extension_bug",
                    severity="error",
                    location=loc,
                    message="Unmasked signed byte shifted left without '& 0xFF' / '& 255' mask",
                    evidence=raw_line.strip(),
                )
            )

        # 4. Explicit cursor skip / padding drift (includes cursor.skip(N), this.skip(N), skipBytes(N))
        if (
            re.search(r"\bskipBytes\s*\(\s*[1-9]\d*\s*\)", code)
            or re.search(r"(?<![\w$])(?:[\w$]+\s*\.\s*)?skip\s*\(\s*(?:0[xX][0-9a-fA-F]+|[1-9]\d*)\s*\)", code)
            or re.search(r"\b(?:this\.)?pos\s*\+=\s*[1-9]\d*\s*;[^\n]*\bpad", raw_line, re.IGNORECASE)
        ):
            findings.append(
                Finding(
                    rule_id="L105-PAD-001",
                    category="msvc_x86_implicit_padding_leak",
                    severity="error",
                    location=loc,
                    message="Implicit alignment padding skip detected in compact wire cursor",
                    evidence=raw_line.strip(),
                )
            )

        # 5. Boolean domain violation (accepting non-0/1 byte without range check)
        if re.search(r"\b(?:u8|readByte|get)\s*\(\s*\)\s*!=\s*0\b", code):
            findings.append(
                Finding(
                    rule_id="L105-BOOL-001",
                    category="boolean_domain_violation",
                    severity="error",
                    location=loc,
                    message="Unvalidated boolean read ('!= 0') accepts values > 1 instead of enforcing {0, 1}",
                    evidence=raw_line.strip(),
                )
            )

    return findings


def scan_java_codecs(protocol_dir: pathlib.Path) -> tuple[list[dict[str, Any]], list[Finding]]:
    """Scan all Java protocol files under protocol_dir (full rglob coverage)."""
    scanned_files: list[dict[str, Any]] = []
    all_findings: list[Finding] = []
    if not protocol_dir.exists():
        return scanned_files, all_findings
    for path in sorted(protocol_dir.rglob("*.java")):
        source = path.read_text(encoding="utf-8")
        cleaned = strip_comments_and_strings(source)
        rel_name = path.relative_to(protocol_dir).as_posix()
        file_findings = audit_java_source(rel_name, source, cleaned=cleaned)
        all_findings.extend(file_findings)
        scanned_files.append(
            {
                "file": rel_name,
                "lines": len(source.splitlines()),
                "is_core_codec": bool(JAVA_CODEC_PATTERN.match(path.name)),
                "finding_count": len(file_findings),
                "status": "clean" if not file_findings else "flagged",
            }
        )
    return scanned_files, all_findings


def audit_layout_contract(sample: dict[str, Any]) -> list[Finding]:
    """Validate a synthetic or captured struct layout contract against expected compact wire rules."""
    findings: list[Finding] = []
    kind = sample.get("audit_kind", "")

    if kind == "java_source":
        return audit_java_source(sample.get("filename", "SyntheticCodec.java"), sample.get("source", ""))

    if kind == "schema_cross_check":
        scalar_recs = [
            {
                "opcode": int(item["opcode"]),
                "class_name": item.get("class_name", ""),
                "fields": [
                    FieldSpec(
                        name=f["name"],
                        kind=f["kind"],
                        scalar_type=f.get("type", ""),
                        type_tag=f.get("type_tag", ""),
                    )
                    for f in item.get("fields", [])
                ],
            }
            for item in sample.get("scalar_records", [])
        ]
        xml_recs = [
            {
                "opcode": int(item["opcode"]),
                "native_class": item.get("native_class", ""),
                "fields": [
                    FieldSpec(
                        name=f["name"],
                        kind=f["kind"],
                        scalar_type=f.get("type", ""),
                        type_tag=f.get("type_tag", ""),
                    )
                    for f in item.get("fields", [])
                ],
            }
            for item in sample.get("structured_records", [])
        ]
        return cross_check_scalar_vs_structured(scalar_recs, xml_recs)

    if kind == "wire_layout":
        fields = [
            FieldSpec(
                name=f["name"],
                kind=f["kind"],
                scalar_type=f.get("type", ""),
                type_tag=str(f.get("type_tag", "")),
            )
            for f in sample.get("fields", [])
        ]
        card = build_xray_card(
            entity_id=sample.get("id", "synthetic"),
            name=sample.get("name", "SyntheticStruct"),
            source="fixture",
            fields=fields,
        )
        observed_fields = sample.get("observed_fields", [])
        for exp_row, obs in zip(card["fields"], observed_fields):
            obs_off = int(obs["wire_offset"])
            obs_bytes = int(obs["wire_bytes"])
            exp_off = int(exp_row["wire_offset"])
            exp_bytes = int(exp_row["wire_min_bytes"])
            field_name = exp_row["name"]

            if exp_row["kind"] == "date":
                obs_tag = int(obs.get("type_tag", DATE_TYPE_TAG))
                if obs_tag != DATE_TYPE_TAG or obs_bytes != DATE_WIRE_BYTES:
                    findings.append(
                        Finding(
                            rule_id="L105-DATE-001",
                            category="date_type_tag_or_width_drift",
                            severity="error",
                            location=f"{card['name']}.{field_name}",
                            message=(
                                f"DateTime wire contract drift: expected typeTag={DATE_TYPE_TAG}, "
                                f"bytes={DATE_WIRE_BYTES}; got typeTag={obs_tag}, bytes={obs_bytes}"
                            ),
                        )
                    )
                    continue

            delta = obs_off - exp_off
            if delta == 0 and obs_bytes == exp_bytes:
                continue
            if obs_off == int(exp_row["msvc_x86_offset"]) and int(exp_row["msvc_x86_padding_before"]) > 0:
                findings.append(
                    Finding(
                        rule_id="L105-ABI-001",
                        category="msvc_x86_implicit_padding_leak",
                        severity="error",
                        location=f"{card['name']}.{field_name}",
                        message=(
                            f"MSVC x86 natural alignment padding leaked into wire stream "
                            f"(wire_offset={exp_off}, observed={obs_off}, pad={exp_row['msvc_x86_padding_before']})"
                        ),
                    )
                )
            elif delta > 0:
                findings.append(
                    Finding(
                        rule_id="L105-OFFSET-PLUS",
                        category="padding_offset_drift_plus_1",
                        severity="error",
                        location=f"{card['name']}.{field_name}",
                        message=f"Wire offset drift +{delta} bytes (expected {exp_off}, observed {obs_off})",
                    )
                )
            elif delta < 0 or obs_bytes < exp_bytes:
                findings.append(
                    Finding(
                        rule_id="L105-OFFSET-MINUS",
                        category="padding_offset_drift_minus_1",
                        severity="error",
                        location=f"{card['name']}.{field_name}",
                        message=(
                            f"Wire offset/width underflow drift (expected offset={exp_off} bytes={exp_bytes}, "
                            f"observed offset={obs_off} bytes={obs_bytes})"
                        ),
                    )
                )
        return findings

    return findings


def _find_custom_hud_writer(opaque_slots: list[dict[str, Any]]) -> str | None:
    for slot in opaque_slots:
        if slot.get("native_type") == "Apple::CustomHudOffset":
            writer = slot.get("writer")
            return str(writer) if writer is not None else None
    return None


def audit_schema_typetag_and_opaque(
    schema_path: pathlib.Path,
    role_codec_path: pathlib.Path | None = None,
) -> dict[str, Any]:
    """Run l105_xray_layout to recompute hash16(nativeType) and collect OPAQUE_UNPROVEN blindspots."""
    protocols = ET.parse(schema_path).getroot().findall("protocol")
    xray_cards: list[dict[str, Any]] = []
    typetag_drift: list[dict[str, Any]] = []
    opaque_slots: list[dict[str, Any]] = []
    total_objects = 0
    for proto in protocols:
        card = build_protocol_xray(proto)
        xray_cards.append(card)
        total_objects += int(card["object_count"])
        typetag_drift.extend(card["typetag_drift"])
        opaque_slots.extend(card["opaque_slots"])
    hud_writer = _find_custom_hud_writer(opaque_slots)
    hud_passthrough = (
        inspect_custom_hud_offsets_passthrough(role_codec_path, schema_writer=hud_writer)
        if role_codec_path is not None
        else None
    )
    reason_counts = dict(sorted(Counter(slot["reason_category"] for slot in opaque_slots).items()))
    unsupported_opcodes = sorted({int(slot["opcode"]) for slot in opaque_slots})
    summary = {
        "schema_path": schema_path.as_posix(),
        "total_protocols": len(protocols),
        "total_object_nodes": total_objects,
        "matched_object_nodes": total_objects - len(typetag_drift),
        "typetag_drift_count": len(typetag_drift),
        "unsupported_slot_count": len(opaque_slots),
        "unsupported_protocol_count": len(unsupported_opcodes),
        "reason_categories": reason_counts,
        "custom_hud_offsets_passthrough_detected": hud_passthrough is not None,
    }
    return {
        "summary": summary,
        "typetag_drift": typetag_drift,
        "opaque_unproven_slots": {
            "status": OPAQUE_UNPROVEN,
            "unsupported_count": len(opaque_slots),
            "unsupported_protocol_count": len(unsupported_opcodes),
            "unsupported_opcodes": unsupported_opcodes,
            "reason_categories": reason_counts,
            "slots": opaque_slots,
            "custom_hud_offsets_passthrough": hud_passthrough,
        },
        "xray_cards": xray_cards,
    }


def _render_drift_table(drifts: list[dict[str, Any]]) -> list[str]:
    if not drifts:
        return ["- 无 typeTag 漂移。"]
    rows = [
        "| Opcode | 协议类 | 字段路径 | nativeType | XML typeTag | hash16 复算 | Writer | 处置策略 |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for item in drifts:
        rows.append(
            f"| `{item['opcode']}` | `{item['native_class']}` | `{item['field_path']}` "
            f"| `{item['native_type']}` | `{item['xml_type_tag']}` | `{item['expected_hash16']}` "
            f"| `{item['writer'] or '-'}` | `{item['action']}` |"
        )
    return rows


def _render_reason_summary(reason_categories: dict[str, int]) -> list[str]:
    rows = ["| 原因分类 | 数量 |", "| --- | --- |"]
    for category, count in reason_categories.items():
        rows.append(f"| `{category}` | `{count}` |")
    return rows


def _render_hud_boundary(hud: dict[str, Any] | None) -> list[str]:
    if hud is None:
        return ["- 未提供或未检出 `RolePlayerInfoNativeCodec.customHudOffsets` 透传边界。"]
    return [
        f"- 标注状态：`{hud['status']}`（已中止分支固定偏移累加）",
        f"- 源码位置：`{hud['source_file']}` L{hud['line_start']}-L{hud['line_end']}",
        f"- 涉及 Opcode：`{hud['opcodes']}`，元素类型 `{hud['value_native_type']}`"
        f"（`hash16={hud['value_type_tag']}`，Writer=`{hud['writer'] or '-'}`）",
        f"- 读取保护原文：`{hud['reason']}`",
        f"- 写入透传字段：`{hud['passthrough_input_field']}`（{hud['write_behavior']}）",
    ]


def _render_opaque_slots_table(slots: list[dict[str, Any]]) -> list[str]:
    if not slots:
        return ["- 无 unsupported 盲区槽位。"]
    rows = [
        "| # | Opcode | 字段路径 | nativeType | Writer | 原因分类 | Reason 原文 | 状态 |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for idx, slot in enumerate(slots, start=1):
        rows.append(
            f"| {idx} | `{slot['opcode']}` | `{slot['field_path']}` | `{slot['native_type']}` "
            f"| `{slot['writer'] or '-'}` | `{slot['reason_category']}` "
            f"| `{slot['reason']}` | `{slot['status']}` |"
        )
    return rows


def render_xray_markdown(report: dict[str, Any]) -> str:
    """Render typeTag drift and OPAQUE_UNPROVEN byte-layout X-ray report as Markdown."""
    section = report["typetag_and_opaque"] if "typetag_and_opaque" in report else report
    summary = section["summary"]
    drifts = section["typetag_drift"]
    opaque_section = section["opaque_unproven_slots"]
    lines = [
        "# L105 协议字节布局 X 光卡与 typeTag 复算报告",
        "",
        "## 1. 总览",
        f"- 协议总数：`{summary['total_protocols']}`",
        f"- `object` 节点总数：`{summary['total_object_nodes']}`"
        f"（吻合 `{summary['matched_object_nodes']}`，漂移 `{summary['typetag_drift_count']}`）",
        f"- `OPAQUE_UNPROVEN` 未证实槽位：`{summary['unsupported_slot_count']}` 处"
        f"（涉及 `{summary['unsupported_protocol_count']}` 条协议）",
        f"- `CustomHudOffsets` 原始字节透传边界："
        f"`{'已检出' if summary['custom_hud_offsets_passthrough_detected'] else '未检出'}`",
        "",
        "## 2. typeTag 漂移清单（`typetag_drift`，只读告警）",
    ]
    lines.extend(_render_drift_table(drifts))
    lines.extend(["", "## 3. 未证实盲区原因分类（`opaque_unproven_slots`）"])
    lines.extend(_render_reason_summary(opaque_section["reason_categories"]))
    lines.extend(["", "## 4. CustomHudOffsets 原始字节透传边界"])
    lines.extend(_render_hud_boundary(opaque_section["custom_hud_offsets_passthrough"]))
    lines.extend(
        ["", f"## 5. 全部 {opaque_section['unsupported_count']} 处 unsupported 盲区清单"]
    )
    lines.extend(_render_opaque_slots_table(opaque_section["slots"]))
    return "\n".join(lines) + "\n"


def run_float_hazard_audit(
    target_dir: pathlib.Path,
    repo_root: pathlib.Path | None = None,
) -> dict[str, Any]:
    """Run call-site IEEE-754 float hazard audit on target_dir (shared by main & pr1453 shim)."""
    resolved_target = target_dir.resolve()
    resolved_root = repo_root.resolve() if repo_root is not None else resolved_target
    float_report = audit_float_hazards_in_directory(resolved_target, base_dir=resolved_root)
    try:
        target_display = resolved_target.relative_to(resolved_root).as_posix()
    except ValueError:
        target_display = resolved_target.as_posix()
    return {
        "checker": "L105",
        "target_dir": target_display,
        "scanned_files": float_report["scanned_files"],
        "unprotected_float_count": float_report["unprotected_float_count"],
        "write_before_validate_count": float_report["write_before_validate_count"],
        "float_hazards": {
            "total_float_bit_calls": float_report["total_float_bit_calls"],
            "protected_float_count": float_report["protected_float_count"],
            "unprotected_float_count": float_report["unprotected_float_count"],
            "write_before_validate_count": float_report["write_before_validate_count"],
            "by_risk_type": float_report["by_risk_type"],
            "findings": float_report["findings"],
        },
    }


def run_primitive_contract_audit(
    protocol_dir: pathlib.Path,
    repo_root: pathlib.Path | None = None,
    checker_name: str = "l105_struct_alignment_checker_pr1456",
) -> dict[str, Any]:
    """Run cross-codec primitive contract matrix audit (shared by main & pr1456 shim)."""
    resolved_dir = protocol_dir.resolve()
    if not resolved_dir.is_dir():
        raise FileNotFoundError(f"Protocol directory does not exist: {resolved_dir}")
    resolved_root = repo_root.resolve() if repo_root is not None else None
    matrix = build_primitive_contract_matrix(resolved_dir, resolved_root)
    divergences = matrix["divergences"]
    protocol_label = (
        resolved_dir.relative_to(resolved_root).as_posix()
        if resolved_root is not None and resolved_dir.is_relative_to(resolved_root)
        else resolved_dir.as_posix()
    )
    return {
        "checker": checker_name,
        "protocol_dir": protocol_label,
        "status": "divergent" if divergences else "consistent",
        "divergence_count": len(divergences),
        "divergences": divergences,
        "primitive_contract_matrix": matrix,
    }


def audit_endian_skip_shift_source(
    source: str,
    file_path: str,
    cleaned: str | None = None,
) -> tuple[list[EndianFinding], list[SkipFinding], list[ShiftFinding]]:
    """Run endian, magic-skip, and signed-shift rules sharing a single lexer cleaning pass."""
    clean_source = cleaned if cleaned is not None else strip_comments_and_strings(source)
    return (
        audit_bytebuffer_endian(source, file_path, cleaned=clean_source),
        audit_magic_skips(source, file_path, cleaned=clean_source),
        audit_signed_shifts(source, file_path, cleaned=clean_source),
    )


def _build_wire_layout_sample(
    entity_id: str,
    name: str,
    fields: list[FieldSpec],
) -> dict[str, Any]:
    sample_fields: list[dict[str, Any]] = []
    observed_fields: list[dict[str, Any]] = []
    obs_offset = 0
    for field in fields:
        w_sz, _, _, _ = _field_specs(field)
        f_off = field.wire_offset if field.wire_offset is not None else obs_offset
        f_bytes = field.wire_bytes if field.wire_bytes is not None else w_sz
        sample_fields.append(
            {
                "name": field.name,
                "kind": field.kind,
                "type": field.scalar_type,
                "type_tag": field.type_tag,
            }
        )
        obs_entry: dict[str, Any] = {
            "name": field.name,
            "wire_offset": f_off,
            "wire_bytes": f_bytes,
        }
        if field.kind == "date" and field.type_tag:
            obs_entry["type_tag"] = int(field.type_tag)
        observed_fields.append(obs_entry)
        obs_offset = f_off + f_bytes
    return {
        "audit_kind": "wire_layout",
        "id": entity_id,
        "name": name,
        "fields": sample_fields,
        "observed_fields": observed_fields,
    }


def _audit_schema_and_skip_layout_contracts(
    structured_records: list[dict[str, Any]],
    nested_object_records: list[dict[str, Any]],
    scalar_records: list[dict[str, Any]],
    magic_skips: list[SkipFinding],
) -> tuple[list[Finding], list[Finding]]:
    """Feed schema wire/DateTime contracts and Java fixed-skip samples into audit_layout_contract()."""
    schema_layout_findings: list[Finding] = []
    for rec in structured_records:
        if rec["fields"]:
            sample = _build_wire_layout_sample(
                f"xml:opcode:{rec['opcode']}", rec["native_class"], rec["fields"]
            )
            schema_layout_findings.extend(audit_layout_contract(sample))
    for rec in nested_object_records:
        if rec["fields"]:
            sample = _build_wire_layout_sample(
                f"xml:object:{rec['opcode']}:{rec['path']}",
                rec["native_type"] or rec["path"],
                rec["fields"],
            )
            schema_layout_findings.extend(audit_layout_contract(sample))
    for rec in scalar_records:
        if rec["fields"]:
            sample = _build_wire_layout_sample(
                f"scalar:opcode:{rec['opcode']}", rec["class_name"], rec["fields"]
            )
            schema_layout_findings.extend(audit_layout_contract(sample))

    skip_layout_findings: list[Finding] = []
    for item in magic_skips:
        sample = {
            "audit_kind": "wire_layout",
            "id": f"java_skip:{item.file}:{item.line}",
            "name": f"{item.file}:L{item.line}",
            "fields": [
                {"name": "cursor_before_skip", "kind": "scalar", "type": "u8"},
                {"name": "field_after_skip", "kind": "scalar", "type": "u8"},
            ],
            "observed_fields": [
                {"name": "cursor_before_skip", "wire_offset": 0, "wire_bytes": 1},
                {
                    "name": "field_after_skip",
                    "wire_offset": 1 + item.skip_bytes,
                    "wire_bytes": 1,
                },
            ],
        }
        skip_layout_findings.extend(audit_layout_contract(sample))
    return schema_layout_findings, skip_layout_findings


def _scan_java_repository_once(
    java_proto_dir: pathlib.Path,
    repo_root: pathlib.Path,
) -> tuple[
    list[dict[str, Any]],
    list[Finding],
    dict[str, Any],
    dict[str, Any],
    dict[str, Any],
    list[SkipFinding],
]:
    """Single-read, single-clean pass across all protocol Java files for all Java sub-engines."""
    java_files = sorted(java_proto_dir.rglob("*.java")) if java_proto_dir.exists() else []
    scanned_java_files: list[dict[str, Any]] = []
    java_findings: list[Finding] = []
    primitive_sources: list[tuple[str, str, str]] = []
    float_findings_all: list[dict[str, Any]] = []
    float_total_calls = 0
    float_protected_count = 0
    all_endian: list[EndianFinding] = []
    all_skips: list[SkipFinding] = []
    all_shifts: list[ShiftFinding] = []

    for path in java_files:
        source = path.read_text(encoding="utf-8")
        cleaned = strip_comments_and_strings(source)
        proto_rel = path.relative_to(java_proto_dir).as_posix()
        try:
            repo_rel = path.relative_to(repo_root).as_posix()
        except ValueError:
            repo_rel = path.as_posix()

        primitive_sources.append((path.stem, repo_rel, source))

        float_res = audit_float_hazards_in_source(source, repo_rel)
        float_total_calls += int(float_res["total_calls"])
        float_protected_count += int(float_res["protected_count"])
        float_findings_all.extend(float_res["findings"])

        endian_hits, skip_hits, shift_hits = audit_endian_skip_shift_source(
            source, proto_rel, cleaned=cleaned
        )
        all_endian.extend(endian_hits)
        all_skips.extend(skip_hits)
        all_shifts.extend(shift_hits)

        file_findings = audit_java_source(
            proto_rel, source, cleaned=cleaned, float_result=float_res
        )
        java_findings.extend(file_findings)
        scanned_java_files.append(
            {
                "file": proto_rel,
                "lines": len(source.splitlines()),
                "is_core_codec": bool(JAVA_CODEC_PATTERN.match(path.name)),
                "finding_count": len(file_findings),
                "status": "clean" if not file_findings else "flagged",
            }
        )

    float_findings_all.sort(key=lambda item: (item["file"], item["line"], item["api"]))
    unprotected_float = sum(
        1 for item in float_findings_all if item["risk_type"] == RISK_UNVALIDATED
    )
    write_before_float = sum(
        1 for item in float_findings_all if item["risk_type"] == RISK_WRITE_BEFORE_CHECK
    )
    float_hazards_section: dict[str, Any] = {
        "scanned_files": len(java_files),
        "total_float_bit_calls": float_total_calls,
        "protected_float_count": float_protected_count,
        "unprotected_float_count": unprotected_float,
        "write_before_validate_count": write_before_float,
        "by_risk_type": {
            RISK_UNVALIDATED: unprotected_float,
            RISK_WRITE_BEFORE_CHECK: write_before_float,
        },
        "findings": float_findings_all,
    }

    primitive_matrix = build_primitive_contract_matrix_from_sources(primitive_sources)
    primitive_matrix["status"] = "divergent" if primitive_matrix["divergences"] else "consistent"
    primitive_matrix["divergence_count"] = len(primitive_matrix["divergences"])

    unaligned_skips = sum(1 for item in all_skips if item.alignment_tier == "unaligned")
    endian_skip_shift_section: dict[str, Any] = {
        "files_scanned": len(java_files),
        "bb_numeric_be_count": len(all_endian),
        "magic_skips_count": len(all_skips),
        "signed_shift_byte_extract_count": len(all_shifts),
        "unaligned_skips_count": unaligned_skips,
        "bb_numeric_be": [asdict(item) for item in all_endian],
        "magic_skips": [asdict(item) for item in all_skips],
        "signed_shift_byte_extract": [asdict(item) for item in all_shifts],
    }

    return (
        scanned_java_files,
        java_findings,
        float_hazards_section,
        primitive_matrix,
        endian_skip_shift_section,
        all_skips,
    )


def run_repository_audit(repo_root: pathlib.Path) -> dict[str, Any]:
    """Run unified L105 audit across all four sub-engines and return JSON-serializable report."""
    t0 = time.perf_counter()
    res_dir = repo_root / "server-source" / "src" / "main" / "resources"
    xml_path = res_dir / "native_structured_schema.xml"
    scalar_path = res_dir / "native_scalar_schema.tsv"
    p12_path = res_dir / "p12_s2c_catalog.tsv"
    pad_doc_path = repo_root / "tools" / "P14_PAD_CATALOG.md"
    java_proto_dir = repo_root / "server-source" / "src" / "main" / "java" / "org" / "jfzr" / "protocol"
    role_codec_path = java_proto_dir / "RolePlayerInfoNativeCodec.java"

    structured_records, nested_object_records = parse_structured_schema(xml_path)
    scalar_records, scalar_row_count = parse_scalar_schema(scalar_path)
    p12_catalog = parse_p12_catalog(p12_path)
    p14_pad_clarification = inspect_p14_pad_catalog(pad_doc_path)

    xml_cards = [
        build_xray_card(
            entity_id=f"xml:opcode:{rec['opcode']}",
            name=rec["native_class"],
            source="native_structured_schema.xml",
            fields=rec["fields"],
            extra={
                "opcode": rec["opcode"],
                "writer": rec["writer"],
                "in_p12_catalog": rec["opcode"] in p12_catalog,
            },
        )
        for rec in structured_records
    ]

    nested_object_cards = [
        build_xray_card(
            entity_id=f"xml:object:{rec['opcode']}:{rec['path']}",
            name=rec["native_type"] or rec["path"],
            source="native_structured_schema.xml#nested_object",
            fields=rec["fields"],
            extra={
                "opcode": rec["opcode"],
                "protocol_class": rec["protocol_class"],
                "path": rec["path"],
                "type_tag": rec["type_tag"],
                "writer": rec["writer"],
            },
        )
        for rec in nested_object_records
    ]

    scalar_cards = [
        build_xray_card(
            entity_id=f"scalar:opcode:{rec['opcode']}",
            name=rec["class_name"],
            source="native_scalar_schema.tsv",
            fields=rec["fields"],
            extra={
                "opcode": rec["opcode"],
                "writer": rec["writer"],
                "reader": rec["reader"],
                "in_p12_catalog": rec["opcode"] in p12_catalog,
            },
        )
        for rec in scalar_records
    ]

    xml_padded_cards = [c for c in xml_cards if c["msvc_x86_total_padding"] > 0]
    xml_total_padding_bytes = sum(c["msvc_x86_total_padding"] for c in xml_padded_cards)
    nested_padded_cards = [c for c in nested_object_cards if c["msvc_x86_total_padding"] > 0]
    nested_total_padding_bytes = sum(c["msvc_x86_total_padding"] for c in nested_padded_cards)

    schema_findings = cross_check_scalar_vs_structured(scalar_records, structured_records)
    typetag_and_opaque = audit_schema_typetag_and_opaque(
        xml_path, role_codec_path=role_codec_path if role_codec_path.is_file() else None
    )
    (
        scanned_java_files,
        java_findings,
        float_hazards_section,
        primitive_matrix,
        endian_skip_shift_section,
        all_skips,
    ) = _scan_java_repository_once(java_proto_dir, repo_root)

    schema_layout_findings, skip_layout_findings = _audit_schema_and_skip_layout_contracts(
        structured_records, nested_object_records, scalar_records, all_skips
    )
    layout_contract_findings = schema_layout_findings + skip_layout_findings

    xml_opcodes = {rec["opcode"] for rec in structured_records}
    scalar_opcodes = {rec["opcode"] for rec in scalar_records}
    p12_opcodes = set(p12_catalog.keys())

    typetag_drift_warning_count = int(typetag_and_opaque["summary"]["typetag_drift_count"])
    opaque_unproven_slot_count = int(typetag_and_opaque["summary"]["unsupported_slot_count"])
    float_hazard_count = int(float_hazards_section["unprotected_float_count"]) + int(
        float_hazards_section["write_before_validate_count"]
    )
    primitive_divergence_count = int(primitive_matrix["divergence_count"])
    endian_skip_shift_finding_count = (
        int(endian_skip_shift_section["bb_numeric_be_count"])
        + int(endian_skip_shift_section["magic_skips_count"])
        + int(endian_skip_shift_section["signed_shift_byte_extract_count"])
    )
    java_non_dup_finding_count = sum(
        1
        for f in java_findings
        if f.rule_id not in ("L105-FLOAT-001", "L105-FLOAT-002", "L105-PAD-001")
    )
    blocking_finding_count = (
        len(schema_findings)
        + len(schema_layout_findings)
        + java_non_dup_finding_count
        + float_hazard_count
        + primitive_divergence_count
        + endian_skip_shift_finding_count
    )

    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)
    return {
        "tool": "l105_struct_alignment_checker",
        "version": "2.0.0",
        "repo_root": str(repo_root.resolve()),
        "elapsed_ms": elapsed_ms,
        "summary": {
            "xml_protocol_count": len(xml_cards),
            "nested_object_count": len(nested_object_cards),
            "scalar_protocol_count": len(scalar_cards),
            "scalar_field_row_count": scalar_row_count,
            "p12_s2c_catalog_count": len(p12_catalog),
            "xml_p12_overlap_count": len(xml_opcodes & p12_opcodes),
            "scalar_xml_overlap_count": len(scalar_opcodes & xml_opcodes),
            "scalar_p12_overlap_count": len(scalar_opcodes & p12_opcodes),
            "xml_msvc_x86_padded_protocol_count": len(xml_padded_cards),
            "xml_msvc_x86_total_padding_bytes": xml_total_padding_bytes,
            "nested_object_msvc_x86_padded_count": len(nested_padded_cards),
            "nested_object_msvc_x86_total_padding_bytes": nested_total_padding_bytes,
            "xray_coverage_ratio": 1.0 if (xml_cards and scalar_cards) else 0.0,
            "java_codecs_scanned": len(scanned_java_files),
            "schema_finding_count": len(schema_findings),
            "layout_contract_finding_count": len(layout_contract_findings),
            "schema_layout_contract_finding_count": len(schema_layout_findings),
            "java_finding_count": len(java_findings),
            "float_hazard_count": float_hazard_count,
            "primitive_divergence_count": primitive_divergence_count,
            "endian_skip_shift_finding_count": endian_skip_shift_finding_count,
            "typetag_drift_warning_count": typetag_drift_warning_count,
            "opaque_unproven_slot_count": opaque_unproven_slot_count,
            "readonly_warning_count": typetag_drift_warning_count,
            "blocking_finding_count": blocking_finding_count,
            "total_finding_count": blocking_finding_count,
        },
        "p14_pad_catalog_clarification": p14_pad_clarification,
        "schema_cross_check_findings": [asdict(f) for f in schema_findings],
        "layout_contract_findings": [asdict(f) for f in layout_contract_findings],
        "typetag_and_opaque": typetag_and_opaque,
        "float_hazards": float_hazards_section,
        "primitive_contract_matrix": primitive_matrix,
        "endian_skip_shift": endian_skip_shift_section,
        "java_static_audit": {
            "protocol_dir": str(java_proto_dir),
            "scanned_files": scanned_java_files,
            "findings": [asdict(f) for f in java_findings],
        },
        "xray_cards": {
            "xml_protocols": xml_cards,
            "nested_objects": nested_object_cards,
            "scalar_protocols": scalar_cards,
        },
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Pure-stdlib L105 unified cross-ABI struct alignment, endianness, and protocol auditor."
    )
    parser.add_argument("--repo", default=".", help="Path to kritika_zero repository root.")
    parser.add_argument("--json-out", default="", help="Optional path to write full JSON report.")
    parser.add_argument("--xray-out", default="", help="Optional path to write Markdown X-ray card.")
    parser.add_argument(
        "--fail-on-finding",
        action="store_true",
        help="Exit non-zero if any blocking schema, layout, or Java static audit finding is detected.",
    )
    args = parser.parse_args(argv)

    repo_root = pathlib.Path(args.repo).resolve()
    report = run_repository_audit(repo_root)

    if args.json_out:
        out_path = pathlib.Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    if args.xray_out:
        xray_path = pathlib.Path(args.xray_out)
        xray_path.parent.mkdir(parents=True, exist_ok=True)
        xray_path.write_text(render_xray_markdown(report), encoding="utf-8")

    s = report["summary"]
    print(
        f"[L105] xml={s['xml_protocol_count']} nested_objects={s['nested_object_count']} "
        f"scalar={s['scalar_protocol_count']} p12={s['p12_s2c_catalog_count']} "
        f"java_codecs={s['java_codecs_scanned']} "
        f"float={s['float_hazard_count']} primitive_div={s['primitive_divergence_count']} "
        f"endian_skip_shift={s['endian_skip_shift_finding_count']} "
        f"typetag_warn={s['typetag_drift_warning_count']} opaque={s['opaque_unproven_slot_count']} "
        f"findings={s['total_finding_count']} elapsed_ms={report['elapsed_ms']}"
    )
    if args.fail_on_finding and s["total_finding_count"] > 0:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
