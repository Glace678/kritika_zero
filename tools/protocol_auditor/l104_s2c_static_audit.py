# 【模块职责】静态交叉比对 XML/CSV/TSV 协议基线与 Java S2C 编解码器源码，定位协议缺陷与风险。
# 【上游入口与下游输出】接收目录与源码路径，输出带精确行号、opcode、字段偏移的缺陷列表与差异热力清单。
# 【线程模型与不变量】只读扫描文件，不修改仓库任何源码；仅依赖 Python 3 标准库正则表达式与结构比对。
# 【安全修改指南】新增静态检测规则后同步在 test_l104_s2c_wire_diff_pr1427.py 补充回归与变异用例。

"""Static cross-auditor for S2C catalog, XML/CSV/TSV schemas, and Java codecs."""

from __future__ import annotations

from collections import Counter
from dataclasses import dataclass
from pathlib import Path
import re
from typing import Any, Dict, List, Optional, Tuple

from l104_s2c_catalog import (
    ARRAY_TYPE_TAG,
    FIXED_TYPE_WIDTHS,
    MAP_TYPE_TAG,
    CatalogLoadResult,
    S2cSchema,
    XmlProtocolSpec,
    hash16,
)

SEVERITY_ORDER = {"CRITICAL": 0, "HIGH": 1, "MEDIUM": 2, "LOW": 3}

FLOAT_BITS_RE = re.compile(
    r"\b(?:Float\.floatToRawIntBits|Float\.floatToIntBits|"
    r"Double\.doubleToRawLongBits|Double\.doubleToLongBits)\s*\("
)
U16_LEN_RE = re.compile(r"(?:\.u16|\bu16)\s*\([^)]*\.length")
WSTR_MANUAL_RE = re.compile(
    r"(?:buffer\[0\]\s*=\s*\(byte\)\s*\(\w+\.length\s*/\s*2|"
    r"payloadStream\.write\(\w+\.length\s*/\s*2\s*&\s*0xFF\))"
)
COND_OP_CONST_RE = re.compile(r"public\s+static\s+final\s+int\s+(OP_\w+)\s*=\s*0x([0-9A-Fa-f]+)")
OBJECT_HDR_CALL_RE = re.compile(
    r'\b(?:object|header)\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*(?:hash\("([^"]+)"\)|(\d+))'
)
WIRE_CALL_RE = re.compile(
    r'\bwire\.(u8|i8|u16|i16|u32|i32|u64|i64|f32|f64|bool8|string|date|strings|list|object|objects)\(\s*"([^"]+)"'
)


@dataclass(frozen=True)
class AuditFinding:
    finding_id: str
    severity: str
    category: str
    file: str
    line: int
    opcode: Optional[int]
    message_name: str
    field_name: str
    field_index: Optional[int]
    field_offset: Optional[int]
    expected: str
    actual: str
    description: str

    def to_dict(self) -> Dict[str, Any]:
        return {
            "id": self.finding_id,
            "severity": self.severity,
            "category": self.category,
            "file": self.file,
            "line": self.line,
            "opcode": self.opcode,
            "opcode_hex": f"0x{self.opcode:04X}" if self.opcode is not None else None,
            "message_name": self.message_name,
            "field_name": self.field_name,
            "field_index": self.field_index,
            "field_offset": self.field_offset,
            "expected": self.expected,
            "actual": self.actual,
            "description": self.description,
        }


def run_static_cross_audit(
    repo_root: Path,
    resources_dir: Path,
    protocol_java_dir: Path,
    catalog: CatalogLoadResult,
    xml_protocols: Dict[int, XmlProtocolSpec],
) -> Tuple[List[AuditFinding], Dict[str, Any]]:
    """Run all static cross-checks and return (sorted_findings, heatmap)."""
    findings: List[AuditFinding] = []
    rel = lambda path: _rel_path(path, repo_root)
    catalog_path = resources_dir / "p12_s2c_catalog.tsv"
    findings.extend(audit_catalog_duplicates(catalog, rel(catalog_path)))
    xml_path = resources_dir / "native_structured_schema.xml"
    findings.extend(audit_xml_against_catalog(catalog.schemas, xml_protocols, rel(xml_path)))
    if protocol_java_dir.is_dir():
        for java_file in sorted(protocol_java_dir.glob("*.java")):
            findings.extend(_audit_java_file(java_file, rel(java_file), catalog.schemas))
    findings.sort(key=lambda item: (SEVERITY_ORDER.get(item.severity, 9), item.category, item.file, item.line))
    numbered = [
        AuditFinding(
            finding_id=f"S2C-{idx:04d}",
            severity=item.severity,
            category=item.category,
            file=item.file,
            line=item.line,
            opcode=item.opcode,
            message_name=item.message_name,
            field_name=item.field_name,
            field_index=item.field_index,
            field_offset=item.field_offset,
            expected=item.expected,
            actual=item.actual,
            description=item.description,
        )
        for idx, item in enumerate(findings, 1)
    ]
    return numbered, build_heatmap(numbered)


def audit_catalog_duplicates(catalog: CatalogLoadResult, catalog_rel_path: str) -> List[AuditFinding]:
    """Emit structured findings for duplicate opcodes detected in p12_s2c_catalog.tsv."""
    findings: List[AuditFinding] = []
    for dup in catalog.duplicate_opcodes:
        spec_note = "identical field_spec" if dup.field_spec_match else "conflicting field_spec"
        findings.append(
            AuditFinding(
                "", dup.severity, dup.category, catalog_rel_path, dup.duplicate_line,
                dup.opcode, dup.message_name, "$opcode", None, None,
                f"unique opcode {dup.opcode} (first L{dup.first_line}, onpacket_va={dup.first_onpacket_va})",
                f"duplicate L{dup.duplicate_line} (onpacket_va={dup.duplicate_onpacket_va}, retained L{dup.retained_line}={dup.retained_onpacket_va})",
                f"Duplicate opcode {dup.opcode} ({dup.message_name}) at L{dup.first_line} and L{dup.duplicate_line} with {spec_note}",
            )
        )
    return findings


def audit_xml_against_catalog(
    catalog: Dict[int, S2cSchema],
    xml_protocols: Dict[int, XmlProtocolSpec],
    xml_rel_path: str,
) -> List[AuditFinding]:
    """Compare native_structured_schema.xml protocols against p12_s2c_catalog.tsv."""
    findings: List[AuditFinding] = []
    for opcode, xml_proto in sorted(xml_protocols.items()):
        schema = catalog.get(opcode)
        if schema is None:
            continue
        if len(xml_proto.fields) != len(schema.fields):
            findings.append(
                AuditFinding(
                    "",
                    "CRITICAL",
                    "FIELD_OMISSION_OR_COUNT_DRIFT",
                    xml_rel_path,
                    xml_proto.line_number,
                    opcode,
                    schema.message_name,
                    "$fields",
                    None,
                    None,
                    f"{len(schema.fields)} fields",
                    f"{len(xml_proto.fields)} fields",
                    f"XML schema field count ({len(xml_proto.fields)}) differs from catalog ({len(schema.fields)})",
                )
            )
            continue
        findings.extend(_compare_xml_fields(schema, xml_proto, xml_rel_path))
    return findings


def _compare_xml_fields(
    schema: S2cSchema, xml_proto: XmlProtocolSpec, xml_rel_path: str
) -> List[AuditFinding]:
    findings: List[AuditFinding] = []
    est_offset: Optional[int] = 0
    for idx, (xfield, cfield) in enumerate(zip(xml_proto.fields, schema.fields)):
        issue = _check_single_xml_field(schema, xml_proto, xml_rel_path, idx, xfield, cfield, est_offset)
        if issue is not None:
            findings.append(issue)
        est_offset = _advance_est_offset(est_offset, cfield.field_type)
    return findings


def _check_single_xml_field(
    schema: S2cSchema,
    xml_proto: XmlProtocolSpec,
    xml_rel_path: str,
    idx: int,
    xfield: Any,
    cfield: Any,
    est_offset: Optional[int],
) -> Optional[AuditFinding]:
    if xfield.kind == "list" and cfield.field_type != "array":
        return AuditFinding(
            "", "CRITICAL", "STRUCT_HDR_CONFLICT", xml_rel_path, xml_proto.line_number,
            schema.opcode, schema.message_name, cfield.name, idx, est_offset,
            f"{cfield.field_type}|{cfield.tag16}|{cfield.type16}",
            f"array|{hash16(xfield.name)}|{ARRAY_TYPE_TAG}",
            f"Container tag conflict on {cfield.name}: XML declares list(14652) while catalog expects {cfield.field_type}({cfield.type16})",
        )
    if xfield.kind == "map" and cfield.field_type != "map":
        return AuditFinding(
            "", "CRITICAL", "STRUCT_HDR_CONFLICT", xml_rel_path, xml_proto.line_number,
            schema.opcode, schema.message_name, cfield.name, idx, est_offset,
            f"{cfield.field_type}|{cfield.tag16}|{cfield.type16}",
            f"map|{hash16(xfield.name)}|{MAP_TYPE_TAG}",
            f"Container tag conflict on {cfield.name}: XML declares map(52878) while catalog expects {cfield.field_type}({cfield.type16})",
        )
    if xfield.kind == "object" and (cfield.field_type != "struct_hdr" or xfield.type_tag != cfield.type16):
        return AuditFinding(
            "", "CRITICAL", "STRUCT_HDR_CONFLICT", xml_rel_path, xml_proto.line_number,
            schema.opcode, schema.message_name, cfield.name, idx, est_offset,
            f"struct_hdr|{cfield.tag16}|{cfield.type16}",
            f"object|{hash16(xfield.name)}|{xfield.type_tag}",
            f"Struct header mismatch on {cfield.name}: XML typeTag={xfield.type_tag} vs catalog={cfield.type16}",
        )
    if xfield.kind == "scalar":
        xwidth = FIXED_TYPE_WIDTHS.get(xfield.scalar_type)
        cwidth = FIXED_TYPE_WIDTHS.get(cfield.field_type)
        if xwidth != cwidth:
            return AuditFinding(
                "", "CRITICAL", "TYPE_WIDTH_DRIFT", xml_rel_path, xml_proto.line_number,
                schema.opcode, schema.message_name, cfield.name, idx, est_offset,
                f"{cfield.field_type} ({cwidth}B)",
                f"{xfield.scalar_type} ({xwidth}B)",
                f"Wire width drift on {cfield.name}: XML {xfield.scalar_type} vs catalog {cfield.field_type}",
            )
    return None


def _audit_java_file(
    java_path: Path, rel_path: str, catalog: Dict[int, S2cSchema]
) -> List[AuditFinding]:
    text = java_path.read_text(encoding="utf-8")
    lines = text.splitlines()
    findings: List[AuditFinding] = []
    findings.extend(_scan_float_guards(lines, rel_path))
    findings.extend(_scan_u16_and_frame_bounds(lines, rel_path, java_path.name))
    findings.extend(_scan_timezone_drift(lines, rel_path))
    if java_path.name == "P12ConditionalS2cCodec.java":
        findings.extend(_scan_conditional_codec(text, lines, rel_path, catalog))
    if java_path.name == "RoleDynamicNativeCodec.java" and 15724 in catalog:
        findings.extend(_scan_codec_struct_hdrs(lines, rel_path, catalog[15724]))
    if java_path.name == "RoleStaticCodec.java" and 15240 in catalog:
        findings.extend(_scan_role_static_codec(lines, rel_path, catalog[15240]))
    return findings


def _scan_float_guards(lines: List[str], rel_path: str) -> List[AuditFinding]:
    findings: List[AuditFinding] = []
    for line_no, line in enumerate(lines, 1):
        if not FLOAT_BITS_RE.search(line):
            continue
        window = "\n".join(lines[max(0, line_no - 6) : min(len(lines), line_no + 6)])
        if "isFinite" in window or "isNaN" in window or "isInfinite" in window:
            continue
        findings.append(
            AuditFinding(
                "", "HIGH", "NON_FINITE_FLOAT_UNSAFE", rel_path, line_no, None,
                Path(rel_path).stem, "$float_bits", None, None,
                "Float.isFinite / Double.isFinite guard before raw bit serialization",
                line.strip(),
                "Raw IEEE-754 float/double bits written without finite guard (NaN/Infinity risk)",
            )
        )
    return findings


def _scan_u16_and_frame_bounds(lines: List[str], rel_path: str, filename: str) -> List[AuditFinding]:
    findings: List[AuditFinding] = []
    for line_no, line in enumerate(lines, 1):
        window = "\n".join(lines[max(0, line_no - 6) : min(len(lines), line_no + 3)])
        has_bound = "65535" in window or "65534" in window
        if (U16_LEN_RE.search(line) or WSTR_MANUAL_RE.search(line)) and not has_bound:
            findings.append(
                AuditFinding(
                    "", "HIGH", "U16_LENGTH_TRUNCATION", rel_path, line_no, None,
                    Path(rel_path).stem, "$length_u16", None, None,
                    "explicit <= 65535 / 65534 length check before u16 write",
                    line.strip(),
                    "String or payload length cast to u16 without overflow guard (silent truncation > 65535)",
                )
            )
        if filename == "FrameCodec.java" and ("MAX_FRAME_BYTES = 1048576" in line or "totalLength > 1048576" in line):
            findings.append(
                AuditFinding(
                    "", "MEDIUM", "FRAME_LEN_OVERFLOW_CONTRACT", rel_path, line_no, None,
                    "FrameCodec", "$frame_total_length", None, 0,
                    "u16 frame length ceiling 65535 (MAX_FRAME_U16)",
                    line.strip(),
                    "FrameCodec compares u16 totalLength against 1048576 (1 MiB), inconsistent with 16-bit wire header",
                )
            )
    return findings


def _scan_timezone_drift(lines: List[str], rel_path: str) -> List[AuditFinding]:
    findings: List[AuditFinding] = []
    for line_no, line in enumerate(lines, 1):
        if "LocalDateTime.now()" in line:
            findings.append(
                AuditFinding(
                    "", "MEDIUM", "DATETIME_TIMEZONE_DRIFT", rel_path, line_no, None,
                    Path(rel_path).stem, "$date_time", None, None,
                    "LocalDateTime.now(ZoneOffset.UTC)",
                    line.strip(),
                    "Uses JVM default timezone via LocalDateTime.now() while ServerFrameCatalog uses ZoneOffset.UTC",
                )
            )
        elif 'ZoneId.of("Asia/Shanghai")' in line:
            findings.append(
                AuditFinding(
                    "", "MEDIUM", "DATETIME_TIMEZONE_DRIFT", rel_path, line_no, None,
                    Path(rel_path).stem, "$date_time", None, None,
                    "ZoneOffset.UTC",
                    line.strip(),
                    "Hardcoded Asia/Shanghai timezone diverges from UTC Apple::DateTime used in ServerFrameCatalog",
                )
            )
    return findings


def _scan_conditional_codec(
    text: str, lines: List[str], rel_path: str, catalog: Dict[int, S2cSchema]
) -> List[AuditFinding]:
    findings: List[AuditFinding] = []
    sup_match = re.search(r"SUPPORTED_OPCODES\s*=\s*Set\.of\((.*?)\);", text, re.S)
    supported = set(re.findall(r"OP_\w+", sup_match.group(1))) if sup_match else set()
    for line_no, line in enumerate(lines, 1):
        match = COND_OP_CONST_RE.search(line)
        if not match:
            continue
        const_name, hex_op = match.group(1), match.group(2)
        opcode = int(hex_op, 16)
        if const_name not in supported:
            schema = catalog.get(opcode)
            msg_name = schema.message_name if schema else const_name
            findings.append(
                AuditFinding(
                    "", "HIGH", "STRUCT_HDR_CONFLICT", rel_path, line_no, opcode,
                    msg_name, const_name, None, None,
                    f"{const_name} registered in SUPPORTED_OPCODES",
                    f"{const_name} omitted from SUPPORTED_OPCODES",
                    f"Conditional S2C opcode {const_name} (0x{opcode:04X}) is encoded in switch but absent from SUPPORTED_OPCODES",
                )
            )
    return findings


def _scan_codec_struct_hdrs(
    lines: List[str], rel_path: str, schema: S2cSchema
) -> List[AuditFinding]:
    findings: List[AuditFinding] = []
    expected_structs = {f.name: (f.tag16, f.type16, f.index) for f in schema.fields if f.field_type == "struct_hdr"}
    for line_no, line in enumerate(lines, 1):
        match = OBJECT_HDR_CALL_RE.search(line)
        if not match:
            continue
        field_key, wire_key, hash_arg, num_arg = match.groups()
        if field_key not in expected_structs:
            continue
        exp_tag, exp_type, field_idx = expected_structs[field_key]
        act_tag = hash16(wire_key)
        act_type = hash16(hash_arg) if hash_arg else int(num_arg)
        if act_tag != exp_tag or act_type != exp_type:
            findings.append(
                AuditFinding(
                    "", "CRITICAL", "STRUCT_HDR_CONFLICT", rel_path, line_no, schema.opcode,
                    schema.message_name, field_key, field_idx, None,
                    f"{exp_tag}:{exp_type}", f"{act_tag}:{act_type}",
                    f"Java struct_hdr mismatch on {field_key}: expected {exp_tag}:{exp_type}, got {act_tag}:{act_type}",
                )
            )
    return findings


def _scan_role_static_codec(
    lines: List[str], rel_path: str, schema: S2cSchema
) -> List[AuditFinding]:
    """Verify RoleStaticCodec encode body preserves expected field tags and types."""
    findings: List[AuditFinding] = []
    expected_structs = {f.name: (f.tag16, f.type16, f.index) for f in schema.fields if f.field_type == "struct_hdr"}
    for line_no, line in enumerate(lines, 1):
        match = re.search(r'object\(\s*packetWriter\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)', line)
        if not match:
            continue
        field_name, type_name = match.groups()
        if field_name not in expected_structs:
            continue
        exp_tag, exp_type, field_idx = expected_structs[field_name]
        act_tag, act_type = hash16(field_name), hash16(type_name)
        if act_tag != exp_tag or act_type != exp_type:
            findings.append(
                AuditFinding(
                    "", "CRITICAL", "STRUCT_HDR_CONFLICT", rel_path, line_no, schema.opcode,
                    schema.message_name, field_name, field_idx, None,
                    f"{exp_tag}:{exp_type}", f"{act_tag}:{act_type}",
                    f"RoleStaticCodec struct_hdr mismatch on {field_name}",
                )
            )
    return findings


def build_heatmap(findings: List[AuditFinding]) -> Dict[str, Any]:
    """Aggregate findings by defect category and by opcode."""
    by_category: Dict[str, Dict[str, Any]] = {}
    by_opcode: Dict[str, Dict[str, Any]] = {}
    severity_counts: Counter[str] = Counter()
    for item in findings:
        severity_counts[item.severity] += 1
        cat = by_category.setdefault(item.category, {"category": item.category, "count": 0, "max_severity": item.severity})
        cat["count"] += 1
        if SEVERITY_ORDER[item.severity] < SEVERITY_ORDER[cat["max_severity"]]:
            cat["max_severity"] = item.severity
        op_key = f"0x{item.opcode:04X}" if item.opcode is not None else "GLOBAL"
        op_entry = by_opcode.setdefault(op_key, {"opcode_hex": op_key, "message_name": item.message_name, "count": 0, "categories": []})
        op_entry["count"] += 1
        if item.category not in op_entry["categories"]:
            op_entry["categories"].append(item.category)
    return {
        "severity_counts": dict(severity_counts),
        "by_category": sorted(by_category.values(), key=lambda x: (-x["count"], SEVERITY_ORDER[x["max_severity"]])),
        "by_opcode": sorted(by_opcode.values(), key=lambda x: (-x["count"], x["opcode_hex"])),
    }


def _advance_est_offset(offset: Optional[int], field_type: str) -> Optional[int]:
    if offset is None:
        return None
    if field_type in FIXED_TYPE_WIDTHS:
        return offset + FIXED_TYPE_WIDTHS[field_type]
    if field_type == "struct_hdr":
        return offset + 4
    if field_type == "date_time":
        return offset + 12
    return None


def _rel_path(path: Path, repo_root: Path) -> str:
    try:
        return str(path.resolve().relative_to(repo_root.resolve())).replace("\\", "/")
    except ValueError:
        return str(path).replace("\\", "/")
