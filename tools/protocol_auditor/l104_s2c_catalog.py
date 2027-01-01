# 【模块职责】解析 p12_s2c_catalog.tsv 及 XML/CSV/TSV 协议基线数据源并提供字段哈希校验。
# 【上游入口与下游输出】供 l104_s2c_static_audit、l104_s2c_binary_diff 与 CLI 入口装载全量 905 条 S2C 规范。
# 【线程模型与不变量】纯只读解析与不可变数据类；hash16 算法严格对齐 OpcodeHash.java 与 NativeWireCodec.java。
# 【安全修改指南】修改字段解析规则后运行 python3 -m unittest tools/protocol_auditor/test_l104_s2c_wire_diff_pr1427.py。

"""S2C catalog and cross-reference schema loader (Python 3 stdlib only)."""

from __future__ import annotations

from dataclasses import dataclass
import hashlib
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple
import xml.etree.ElementTree as ET

ARRAY_TYPE_TAG = 14652
MAP_TYPE_TAG = 52878
DATETIME_TYPE_TAG = 30425
EXPECTED_S2C_COLUMNS = 8

FIXED_TYPE_WIDTHS: Dict[str, int] = {
    "bool": 1,
    "bool8": 1,
    "i8": 1,
    "u8": 1,
    "i16": 2,
    "u16": 2,
    "i32": 4,
    "u32": 4,
    "f32": 4,
    "i64": 8,
    "u64": 8,
    "f64": 8,
    "vec2f": 8,
    "vec3f": 12,
    "vec4f": 16,
}

KNOWN_FIELD_TYPES = frozenset(
    set(FIXED_TYPE_WIDTHS.keys())
    | {"wstring", "string", "date_time", "array", "map", "struct_hdr"}
)


def hash16(text: str) -> int:
    """Compute JFZR 16-bit field/type tag hash matching OpcodeHash.hash16."""
    acc = 0
    for ch in text:
        acc = ((ord(ch) % 31) + acc * 31) % 64000000
    return acc & 0xFFFF


def opcode_hash(full_name: str) -> int:
    """Compute JFZR 16-bit protocol opcode matching OpcodeHash.of."""
    digest = hashlib.md5(full_name.encode("utf-8")).hexdigest().lower()
    return hash16(digest)


@dataclass(frozen=True)
class FieldSpec:
    name: str
    field_type: str
    tag16: int
    type16: int
    index: int
    depth: int


@dataclass(frozen=True)
class S2cSchema:
    opcode: int
    wave: int
    system: str
    message_name: str
    trigger_kind: str
    serialize_va: str
    onpacket_va: str
    fields: Tuple[FieldSpec, ...]
    line_number: int

    @property
    def is_empty(self) -> bool:
        return len(self.fields) == 0


@dataclass(frozen=True)
class DuplicateOpcodeRecord:
    opcode: int
    message_name: str
    first_line: int
    duplicate_line: int
    first_onpacket_va: str
    duplicate_onpacket_va: str
    retained_line: int
    retained_onpacket_va: str
    field_spec_match: bool
    first_field_spec: str
    duplicate_field_spec: str
    severity: str
    category: str

    def to_dict(self) -> Dict[str, Any]:
        return {
            "opcode": self.opcode,
            "opcode_hex": f"0x{self.opcode:04X}",
            "message_name": self.message_name,
            "first_line": self.first_line,
            "duplicate_line": self.duplicate_line,
            "lines": [self.first_line, self.duplicate_line],
            "first_onpacket_va": self.first_onpacket_va,
            "duplicate_onpacket_va": self.duplicate_onpacket_va,
            "retained_line": self.retained_line,
            "retained_onpacket_va": self.retained_onpacket_va,
            "onpacket_va": self.retained_onpacket_va,
            "field_spec_match": self.field_spec_match,
            "severity": self.severity,
            "category": self.category,
        }


@dataclass(frozen=True)
class CatalogLoadResult:
    schemas: Dict[int, S2cSchema]
    parse_errors: Tuple[str, ...]
    empty_count: int
    field_count: int
    struct_hdr_count: int
    map_count: int
    array_count: int
    date_time_count: int
    tag_mismatch_count: int
    raw_row_count: int = 0
    duplicate_opcodes: Tuple[DuplicateOpcodeRecord, ...] = ()


@dataclass(frozen=True)
class XmlFieldSpec:
    name: str
    kind: str
    scalar_type: str
    type_tag: int
    depth: int


@dataclass(frozen=True)
class XmlProtocolSpec:
    opcode: int
    native_class: str
    writer_va: str
    line_number: int
    fields: Tuple[XmlFieldSpec, ...]


def resolve_source_roots(repo_root: Path) -> Tuple[Path, Path]:
    """Resolve (resources_dir, protocol_java_dir) from repo root or server-source."""
    root = repo_root.resolve()
    candidates = [
        (
            root / "server-source" / "src" / "main" / "resources",
            root / "server-source" / "src" / "main" / "java" / "org" / "jfzr" / "protocol",
        ),
        (
            root / "src" / "main" / "resources",
            root / "src" / "main" / "java" / "org" / "jfzr" / "protocol",
        ),
    ]
    for res_dir, java_dir in candidates:
        if (res_dir / "p12_s2c_catalog.tsv").is_file():
            return res_dir, java_dir
    raise FileNotFoundError(f"p12_s2c_catalog.tsv not found under {root}")


def _parse_field_tokens(raw_spec: str, line_no: int) -> Tuple[List[FieldSpec], List[str]]:
    if raw_spec in ("", "EMPTY", "NONE"):
        return [], []
    fields: List[FieldSpec] = []
    errors: List[str] = []
    depth = 0
    for idx, token in enumerate(raw_spec.split(";")):
        parts = token.split("|")
        if len(parts) != 4:
            errors.append(f"line {line_no}: malformed field token '{token}'")
            continue
        name, ftype, raw_tag, raw_type = parts
        if ftype not in KNOWN_FIELD_TYPES:
            errors.append(f"line {line_no}: unknown field type '{ftype}'")
            continue
        try:
            tag16 = int(raw_tag)
            type16 = int(raw_type)
        except ValueError:
            errors.append(f"line {line_no}: non-integer tag/type in '{token}'")
            continue
        field_depth = depth
        if ftype == "struct_hdr":
            depth += 1
        fields.append(FieldSpec(name, ftype, tag16, type16, idx, field_depth))
    return fields, errors


def _has_valid_onpacket_va(va: str) -> bool:
    normalized = va.strip().lower()
    return bool(normalized) and normalized != "none"


def _merge_duplicate_schema(
    existing: S2cSchema,
    existing_spec: str,
    candidate: S2cSchema,
    candidate_spec: str,
) -> Tuple[S2cSchema, str, DuplicateOpcodeRecord]:
    field_spec_match = existing_spec == candidate_spec
    severity = "HIGH" if field_spec_match else "CRITICAL"
    category = "CATALOG_DUPLICATE_OPCODE" if field_spec_match else "CATALOG_DUPLICATE_SCHEMA_CONFLICT"
    prefer_candidate = (not _has_valid_onpacket_va(existing.onpacket_va)) and _has_valid_onpacket_va(
        candidate.onpacket_va
    )
    retained = candidate if prefer_candidate else existing
    retained_spec = candidate_spec if prefer_candidate else existing_spec
    record = DuplicateOpcodeRecord(
        opcode=candidate.opcode,
        message_name=retained.message_name,
        first_line=existing.line_number,
        duplicate_line=candidate.line_number,
        first_onpacket_va=existing.onpacket_va,
        duplicate_onpacket_va=candidate.onpacket_va,
        retained_line=retained.line_number,
        retained_onpacket_va=retained.onpacket_va,
        field_spec_match=field_spec_match,
        first_field_spec=existing_spec,
        duplicate_field_spec=candidate_spec,
        severity=severity,
        category=category,
    )
    return retained, retained_spec, record


def _parse_catalog_row(
    raw_line: str, line_no: int
) -> Tuple[Optional[S2cSchema], Optional[str], List[str]]:
    cols = raw_line.rstrip("\r\n").split("\t")
    if len(cols) != EXPECTED_S2C_COLUMNS:
        return None, None, [f"line {line_no}: expected {EXPECTED_S2C_COLUMNS} cols, got {len(cols)}"]
    try:
        opcode = int(cols[0])
        wave = int(cols[1])
    except ValueError:
        return None, None, [f"line {line_no}: invalid opcode/wave"]
    fields, token_errors = _parse_field_tokens(cols[7], line_no)
    schema = S2cSchema(
        opcode=opcode,
        wave=wave,
        system=cols[2],
        message_name=cols[3],
        trigger_kind=cols[4],
        serialize_va=cols[5],
        onpacket_va=cols[6],
        fields=tuple(fields),
        line_number=line_no,
    )
    return schema, cols[7], token_errors


def parse_s2c_catalog(catalog_path: Path) -> CatalogLoadResult:
    """Parse p12_s2c_catalog.tsv into indexed S2cSchema records."""
    schemas: Dict[int, S2cSchema] = {}
    raw_specs: Dict[int, str] = {}
    duplicates: List[DuplicateOpcodeRecord] = []
    errors: List[str] = []
    raw_row_count = 0
    for line_no, raw_line in enumerate(catalog_path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        candidate, raw_spec, row_errors = _parse_catalog_row(raw_line, line_no)
        errors.extend(row_errors)
        if candidate is None or raw_spec is None:
            continue
        raw_row_count += 1
        if candidate.opcode in schemas:
            retained, retained_spec, dup_rec = _merge_duplicate_schema(
                schemas[candidate.opcode], raw_specs[candidate.opcode], candidate, raw_spec
            )
            schemas[candidate.opcode] = retained
            raw_specs[candidate.opcode] = retained_spec
            duplicates.append(dup_rec)
        else:
            schemas[candidate.opcode] = candidate
            raw_specs[candidate.opcode] = raw_spec
    counts = _collect_catalog_stats(schemas)
    return CatalogLoadResult(
        schemas=schemas,
        parse_errors=tuple(errors),
        empty_count=counts["empty"],
        field_count=counts["fields"],
        struct_hdr_count=counts["struct_hdr"],
        map_count=counts["map"],
        array_count=counts["array"],
        date_time_count=counts["date_time"],
        tag_mismatch_count=counts["tag_err"],
        raw_row_count=raw_row_count,
        duplicate_opcodes=tuple(duplicates),
    )


def _collect_catalog_stats(schemas: Dict[int, S2cSchema]) -> Dict[str, int]:
    counts = {"empty": 0, "fields": 0, "struct_hdr": 0, "map": 0, "array": 0, "date_time": 0, "tag_err": 0}
    for schema in schemas.values():
        _accumulate_field_stats(schema.fields, counts)
    return counts


def _accumulate_field_stats(fields: Sequence[FieldSpec], counts: Dict[str, int]) -> None:
    if not fields:
        counts["empty"] += 1
        return
    counts["fields"] += len(fields)
    for field in fields:
        if field.field_type in ("struct_hdr", "map", "array", "date_time"):
            counts[field.field_type] += 1
        if field.tag16 != 0 and hash16(field.name) != field.tag16:
            counts["tag_err"] += 1


def _flatten_xml_fields(elem: ET.Element, depth: int, out: List[XmlFieldSpec]) -> None:
    for child in elem.findall("field"):
        kind = child.attrib.get("kind", "")
        out.append(
            XmlFieldSpec(
                name=child.attrib.get("name", ""),
                kind=kind,
                scalar_type=child.attrib.get("type", ""),
                type_tag=int(child.attrib.get("typeTag", "0")),
                depth=depth,
            )
        )
        if kind == "object":
            _flatten_xml_fields(child, depth + 1, out)


def parse_structured_xml(xml_path: Path) -> Dict[int, XmlProtocolSpec]:
    """Parse native_structured_schema.xml preserving protocol line numbers."""
    if not xml_path.is_file():
        return {}
    line_map: Dict[int, int] = {}
    for line_no, line in enumerate(xml_path.read_text(encoding="utf-8").splitlines(), 1):
        marker = '<protocol opcode="'
        pos = line.find(marker)
        if pos >= 0:
            end = line.find('"', pos + len(marker))
            if end > pos:
                line_map[int(line[pos + len(marker) : end])] = line_no
    root = ET.parse(xml_path).getroot()
    result: Dict[int, XmlProtocolSpec] = {}
    for proto in root.findall("protocol"):
        opcode = int(proto.attrib["opcode"])
        fields: List[XmlFieldSpec] = []
        _flatten_xml_fields(proto, 0, fields)
        result[opcode] = XmlProtocolSpec(
            opcode=opcode,
            native_class=proto.attrib.get("nativeClass", ""),
            writer_va=proto.attrib.get("writer", ""),
            line_number=line_map.get(opcode, 1),
            fields=tuple(fields),
        )
    return result


def parse_opcodes_csv(csv_path: Path) -> Dict[int, str]:
    """Parse S2C entries from opcodes.csv into {opcode: full_name}."""
    if not csv_path.is_file():
        return {}
    s2c_map: Dict[int, str] = {}
    for raw_line in csv_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(",")
        if len(parts) >= 3 and parts[2] == "S2C":
            s2c_map[int(parts[0], 16)] = parts[1]
    return s2c_map


def parse_frame_schedule(tsv_path: Path) -> Dict[int, str]:
    """Parse unique opcodes from server_frame_schedule.tsv into {opcode: native_class}."""
    if not tsv_path.is_file():
        return {}
    schedule: Dict[int, str] = {}
    for raw_line in tsv_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) >= 3:
            schedule[int(parts[1])] = parts[2]
    return schedule
