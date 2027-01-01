#!/usr/bin/env python3
"""
【模块职责】纯标准库 L105 跨 ABI 结构体对齐、端序、填充槽位与 Java 协议编解码器静态审计工具。
【上游入口与下游输出】读取 native_structured_schema.xml、native_scalar_schema.tsv、p12_s2c_catalog.tsv、tools/P14_PAD_CATALOG.md 与 Java 编解码器源码，输出字节布局 X 光卡及 JSON 审计报告。
【线程模型与不变量】无状态纯只读离线分析；不改动现网协议布局与存量源码；仅依赖 Python 3 标准库。
【安全修改指南（供人类与轻量 AI 阅读）】修改规则或对齐表后执行 `python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v`。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import pathlib
import re
import sys
import time
import xml.etree.ElementTree as ET
from dataclasses import asdict, dataclass
from typing import Any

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
        specs.append(
            FieldSpec(
                name=child.attrib.get("name", ""),
                kind=child.attrib.get("kind", ""),
                scalar_type=child.attrib.get("type", ""),
                type_tag=child.attrib.get("typeTag", ""),
                native_type=child.attrib.get("nativeType", ""),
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


def audit_java_source(filename: str, source_text: str) -> list[Finding]:
    """Static audit of a single Java protocol codec source file across 5 defect categories."""
    findings: list[Finding] = []
    lines = source_text.splitlines()
    has_float_bits = bool(
        re.search(
            r"\b(?:Float\.(?:intBitsToFloat|floatToRawIntBits|floatToIntBits)"
            r"|Double\.(?:longBitsToDouble|doubleToRawLongBits|doubleToLongBits))\b",
            source_text,
        )
    )
    has_finite_guard = bool(
        re.search(r"\b(?:Float\.isFinite|Double\.isFinite|finite\s*\()\b", source_text)
    )
    is_low_level_writer = pathlib.Path(filename).name == "PacketWriter.java"

    if has_float_bits and not has_finite_guard and not is_low_level_writer:
        findings.append(
            Finding(
                rule_id="L105-FLOAT-001",
                category="non_finite_float",
                severity="error",
                location=filename,
                message="Raw IEEE-754 bit conversion without Float.isFinite/Double.isFinite guard",
            )
        )

    for line_no, raw_line in enumerate(lines, 1):
        code = _strip_java_comments_and_strings(raw_line)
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

        # 4. Explicit cursor skip / padding drift
        if re.search(r"\bskipBytes\s*\(\s*[1-9]\d*\s*\)", code) or re.search(
            r"\b(?:this\.)?pos\s*\+=\s*[1-9]\d*\s*;[^\n]*\bpad", raw_line, re.IGNORECASE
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
    """Scan all target Java protocol codec files under protocol_dir."""
    scanned_files: list[dict[str, Any]] = []
    all_findings: list[Finding] = []
    if not protocol_dir.exists():
        return scanned_files, all_findings
    for path in sorted(protocol_dir.glob("*.java")):
        if not JAVA_CODEC_PATTERN.match(path.name):
            continue
        source = path.read_text(encoding="utf-8")
        file_findings = audit_java_source(path.name, source)
        all_findings.extend(file_findings)
        scanned_files.append(
            {
                "file": path.name,
                "lines": len(source.splitlines()),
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


def run_repository_audit(repo_root: pathlib.Path) -> dict[str, Any]:
    """Run full L105 audit on the repository and return JSON-serializable report dictionary."""
    t0 = time.perf_counter()
    res_dir = repo_root / "server-source" / "src" / "main" / "resources"
    xml_path = res_dir / "native_structured_schema.xml"
    scalar_path = res_dir / "native_scalar_schema.tsv"
    p12_path = res_dir / "p12_s2c_catalog.tsv"
    pad_doc_path = repo_root / "tools" / "P14_PAD_CATALOG.md"
    java_proto_dir = repo_root / "server-source" / "src" / "main" / "java" / "org" / "jfzr" / "protocol"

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
    scanned_java_files, java_findings = scan_java_codecs(java_proto_dir)

    xml_opcodes = {rec["opcode"] for rec in structured_records}
    scalar_opcodes = {rec["opcode"] for rec in scalar_records}
    p12_opcodes = set(p12_catalog.keys())

    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)
    return {
        "tool": "l105_struct_alignment_checker",
        "version": "1.0.0",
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
            "java_finding_count": len(java_findings),
            "total_finding_count": len(schema_findings) + len(java_findings),
        },
        "p14_pad_catalog_clarification": p14_pad_clarification,
        "schema_cross_check_findings": [asdict(f) for f in schema_findings],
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


def _run_baseline_cli(args: argparse.Namespace, repo_root: pathlib.Path) -> int:
    auditor_dir = str(pathlib.Path(__file__).resolve().parent)
    if auditor_dir not in sys.path:
        sys.path.insert(0, auditor_dir)
    from l105_baseline_gate import (
        BaselineFormatError,
        format_gate_summary,
        run_baseline_check,
        run_baseline_update,
    )

    if args.check_baseline and args.update_baseline:
        print(
            "[L105-GATE] Error: --check-baseline and --update-baseline are mutually exclusive.",
            file=sys.stderr,
        )
        return 2

    try:
        if args.update_baseline:
            exit_code, report = run_baseline_update(
                repo_root=repo_root,
                baseline_path=pathlib.Path(args.update_baseline),
                allow_expansion=args.allow_baseline_expansion,
            )
            if exit_code != 0:
                print(
                    "[L105-GATE] Refused to expand baseline without --allow-baseline-expansion.",
                    file=sys.stderr,
                )
        else:
            exit_code, report = run_baseline_check(
                repo_root=repo_root,
                baseline_path=pathlib.Path(args.check_baseline),
                strict_ratchet=args.strict_ratchet,
            )
    except BaselineFormatError as exc:
        print(f"[L105-GATE] Baseline error: {exc}", file=sys.stderr)
        return 2

    if args.json_out:
        out_path = pathlib.Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    print(format_gate_summary(report))
    return exit_code


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Pure-stdlib L105 cross-ABI struct alignment, endianness, and padding checker."
    )
    parser.add_argument("--repo", default=".", help="Path to kritika_zero repository root.")
    parser.add_argument("--json-out", default="", help="Optional path to write full JSON report.")
    parser.add_argument(
        "--fail-on-finding",
        action="store_true",
        help="Exit non-zero if any schema or Java static audit finding is detected.",
    )
    parser.add_argument(
        "--check-baseline",
        default="",
        help="Path to single-file L105 ABI baseline JSON for ratchet differential gating.",
    )
    parser.add_argument(
        "--strict-ratchet",
        action="store_true",
        help="With --check-baseline, also exit non-zero if resolved legacy items remain in baseline.",
    )
    parser.add_argument(
        "--update-baseline",
        default="",
        help="Path to L105 ABI baseline JSON to tighten/update from current repository scan.",
    )
    parser.add_argument(
        "--allow-baseline-expansion",
        action="store_true",
        help="With --update-baseline, allow adding new findings/slots or changing layout hashes.",
    )
    args = parser.parse_args(argv)

    repo_root = pathlib.Path(args.repo).resolve()
    if args.check_baseline or args.update_baseline:
        return _run_baseline_cli(args, repo_root)

    report = run_repository_audit(repo_root)

    if args.json_out:
        out_path = pathlib.Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    s = report["summary"]
    print(
        f"[L105] xml={s['xml_protocol_count']} nested_objects={s['nested_object_count']} "
        f"scalar={s['scalar_protocol_count']} p12={s['p12_s2c_catalog_count']} "
        f"msvc_x86_padded={s['xml_msvc_x86_padded_protocol_count']}({s['xml_msvc_x86_total_padding_bytes']}B) "
        f"java_codecs={s['java_codecs_scanned']} findings={s['total_finding_count']} "
        f"elapsed_ms={report['elapsed_ms']}"
    )
    if args.fail_on_finding and s["total_finding_count"] > 0:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
