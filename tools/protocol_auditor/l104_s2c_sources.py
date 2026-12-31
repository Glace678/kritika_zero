# 模块职责：解析 p12_s2c_catalog.tsv 与 native_structured_schema.xml 并提供线格式字节偏移与哈希计算。
# 上游入口：由 tools/protocol_auditor/l104_s2c_wire_diff_pr1430.py 调用，不修改任何 src/main/ 存量文件。
# 线程模型：纯函数无共享可变状态，单次审计只读解析磁盘文件并返回不可变数据结构。
# 修改指南：调整解析或偏移规则后运行 pytest tools/protocol_auditor/test_l104_s2c_wire_diff_pr1430.py 验证。

"""Read-only parsers for p12_s2c_catalog.tsv and native_structured_schema.xml."""

from dataclasses import dataclass, field
from pathlib import Path
import re
import xml.etree.ElementTree as ET

ARRAY_TYPE_TAG = 14652
MAP_TYPE_TAG = 52878
DATETIME_TYPE_TAG = 30425

SCALAR_BYTE_SIZES = {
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
    "string": 3,
    "wstring": 4,
    "date_time": 12,
    "date": 12,
    "struct_hdr": 4,
    "array": 8,
    "list": 8,
    "map": 8,
}


@dataclass(frozen=True)
class TsvField:
    name: str
    field_type: str
    name_hash: int
    type_tag: int
    index: int


@dataclass(frozen=True)
class TsvOpcodeEntry:
    opcode: int
    wave: int
    system: str
    message: str
    trigger_kind: str
    serialize_va: str
    onpacket_va: str
    lineno: int
    source_path: str
    fields: tuple[TsvField, ...]


@dataclass(frozen=True)
class TsvCatalog:
    source_path: str
    entries: dict[int, TsvOpcodeEntry]
    struct_hdr_count: int
    map_52878_count: int
    array_14652_count: int


@dataclass(frozen=True)
class XmlField:
    name: str
    kind: str
    type_tag: int
    index: int
    nesting_depth: int = 0
    inner_type_tags: tuple[int, ...] = field(default_factory=tuple)
    native_type: str = ""


@dataclass(frozen=True)
class XmlProtocolEntry:
    opcode: int
    native_class: str
    writer_va: str
    lineno: int
    source_path: str
    fields: tuple[XmlField, ...]


@dataclass(frozen=True)
class XmlSchema:
    source_path: str
    entries: dict[int, XmlProtocolEntry]


def hash16(text: str) -> int:
    """Compute the 16-bit wire tag matching NativeWireCodec.hash."""
    acc = 0
    for ch in text:
        acc = ((ord(ch) % 31) + acc * 31) % 64000000
    return acc & 0xFFFF


def estimate_field_bytes(field_type: str) -> int:
    """Return baseline wire byte length for a field (empty strings/containers)."""
    return SCALAR_BYTE_SIZES.get(field_type, 4)


def compute_field_offsets(field_types: list[str]) -> list[int]:
    """Compute cumulative baseline byte offsets for a sequence of field types."""
    offsets: list[int] = []
    cursor = 0
    for ftype in field_types:
        offsets.append(cursor)
        cursor += estimate_field_bytes(ftype)
    return offsets


def _parse_tsv_fields(field_spec: str) -> list[TsvField]:
    if not field_spec or field_spec in ("none", "EMPTY"):
        return []
    parsed: list[TsvField] = []
    for raw_token in field_spec.split(";"):
        token = raw_token.strip()
        if not token or token == "EMPTY":
            continue
        parts = token.split("|")
        if len(parts) != 4:
            continue
        parsed.append(
            TsvField(
                name=parts[0],
                field_type=parts[1],
                name_hash=int(parts[2]),
                type_tag=int(parts[3]),
                index=len(parsed),
            )
        )
    return parsed


def _count_special_fields(fields: list[TsvField]) -> tuple[int, int, int]:
    struct_hdr = sum(1 for f in fields if f.field_type == "struct_hdr")
    map_52878 = sum(1 for f in fields if f.field_type == "map" and f.type_tag == MAP_TYPE_TAG)
    arr_14652 = sum(1 for f in fields if f.field_type == "array" and f.type_tag == ARRAY_TYPE_TAG)
    return struct_hdr, map_52878, arr_14652


def parse_tsv_catalog(tsv_path: Path, display_path: str | None = None) -> TsvCatalog:
    """Parse p12_s2c_catalog.tsv and aggregate struct_hdr/container counts."""
    label = display_path or str(tsv_path)
    entries: dict[int, TsvOpcodeEntry] = {}
    struct_hdr_count = 0
    map_52878_count = 0
    array_14652_count = 0

    lines = tsv_path.read_text(encoding="utf-8").splitlines()
    for lineno, line in enumerate(lines, 1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 8:
            continue
        fields = _parse_tsv_fields(cols[7])
        sh_cnt, map_cnt, arr_cnt = _count_special_fields(fields)
        struct_hdr_count += sh_cnt
        map_52878_count += map_cnt
        array_14652_count += arr_cnt
        opcode = int(cols[0])
        entries[opcode] = TsvOpcodeEntry(
            opcode=opcode,
            wave=int(cols[1]),
            system=cols[2],
            message=cols[3],
            trigger_kind=cols[4],
            serialize_va=cols[5],
            onpacket_va=cols[6],
            lineno=lineno,
            source_path=label,
            fields=tuple(fields),
        )
    return TsvCatalog(
        source_path=label,
        entries=entries,
        struct_hdr_count=struct_hdr_count,
        map_52878_count=map_52878_count,
        array_14652_count=array_14652_count,
    )


def _container_nesting(elem: ET.Element) -> tuple[int, tuple[int, ...]]:
    """Compute container nesting depth and inner container type tags."""
    depth = 1
    inner_tags: list[int] = []
    kind_to_tag = {"list": ARRAY_TYPE_TAG, "map": MAP_TYPE_TAG}
    current = elem.find("value")
    while current is not None:
        tag = kind_to_tag.get(current.attrib.get("kind", ""))
        if tag is None:
            break
        depth += 1
        inner_tags.append(tag)
        current = current.find("value")
    return depth, tuple(inner_tags)


def _build_xml_field(elem: ET.Element, idx: int) -> XmlField:
    name = elem.attrib["name"]
    kind = elem.attrib.get("kind", "scalar")
    native_type = elem.attrib.get("nativeType", "")
    if kind == "object":
        return XmlField(name, "struct_hdr", int(elem.attrib.get("typeTag", "0")), idx, 0, (), native_type)
    if kind == "list":
        depth, inner = _container_nesting(elem)
        return XmlField(name, "array", ARRAY_TYPE_TAG, idx, depth, inner, native_type)
    if kind == "map":
        depth, inner = _container_nesting(elem)
        return XmlField(name, "map", MAP_TYPE_TAG, idx, depth, inner, native_type)
    if kind == "date":
        tag = int(elem.attrib.get("typeTag", str(DATETIME_TYPE_TAG)))
        return XmlField(name, "date_time", tag, idx, 0, (), native_type)
    return XmlField(name, elem.attrib.get("type", kind), 0, idx, 0, (), native_type)


def _flatten_xml_fields(parent: ET.Element, out: list[XmlField]) -> None:
    for elem in parent.findall("field"):
        out.append(_build_xml_field(elem, len(out)))
        if elem.attrib.get("kind") == "object":
            _flatten_xml_fields(elem, out)


def _index_xml_protocol_lines(xml_text: str) -> dict[int, int]:
    pattern = re.compile(r"<(?:protocol|message)\b[^>]*\bopcode=\"(\d+)\"")
    line_map: dict[int, int] = {}
    for lineno, line in enumerate(xml_text.splitlines(), 1):
        for match in pattern.finditer(line):
            line_map[int(match.group(1))] = lineno
    return line_map


def parse_xml_schema(xml_path: Path, display_path: str | None = None) -> XmlSchema:
    """Parse native_structured_schema.xml into opcode-indexed flattened fields."""
    label = display_path or str(xml_path)
    xml_text = xml_path.read_text(encoding="utf-8")
    line_map = _index_xml_protocol_lines(xml_text)
    root = ET.fromstring(xml_text)
    entries: dict[int, XmlProtocolEntry] = {}

    elements = list(root.findall("protocol")) + list(root.findall("message"))
    for elem in elements:
        opcode = int(elem.attrib["opcode"])
        flattened: list[XmlField] = []
        _flatten_xml_fields(elem, flattened)
        entries[opcode] = XmlProtocolEntry(
            opcode=opcode,
            native_class=elem.attrib.get("nativeClass", ""),
            writer_va=elem.attrib.get("writer", ""),
            lineno=line_map.get(opcode, 1),
            source_path=label,
            fields=tuple(flattened),
        )
    return XmlSchema(source_path=label, entries=entries)
