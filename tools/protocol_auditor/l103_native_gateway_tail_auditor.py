# 【模块职责】L103 原生 Schema 交叉核验、网关路由契约审计与方法级 PacketReader 尾字节全量检测器。
# 【上游入口与下游输出】只读扫描 native_scalar_schema.tsv、native_structured_schema.xml、org/jfzr/gateway/ 与全量非测试 Java 源码，输出 JSON/Markdown 报告与阻断退出码。
# 【线程模型与不变量】纯无状态静态分析，仅依赖 Python 3 标准库，严禁修改任何存量源码；支持方法指纹基线模式（baseline ratchet）。
# 【安全修改指南（供人类与轻量 AI 阅读）】改动规则后执行 python3 -m unittest tools/protocol_auditor/test_l103_native_gateway_tail_auditor.py -v 并核对全仓耗时 <= 5 秒。

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import hashlib
import json
from pathlib import Path
import re
import struct
import sys
import time
from typing import Any
import xml.etree.ElementTree as ET

# ---------------------------------------------------------------------------
# Constants & Patterns
# ---------------------------------------------------------------------------

SCALAR_SCHEMA_REL = Path("server-source/src/main/resources/native_scalar_schema.tsv")
STRUCTURED_SCHEMA_REL = Path("server-source/src/main/resources/native_structured_schema.xml")
GATEWAY_DIR_REL = Path("server-source/src/main/java/org/jfzr/gateway")
JAVA_SRC_ROOT_REL = Path("server-source/src/main/java")

SCALAR_TO_XML_TYPE_MAP: dict[str, tuple[str, str]] = {
    "bool": ("scalar", "bool8"),
    "bool8": ("scalar", "bool8"),
    "date_time": ("date", ""),
    "i8": ("scalar", "i8"),
    "u8": ("scalar", "u8"),
    "i16": ("scalar", "i16"),
    "u16": ("scalar", "u16"),
    "i32": ("scalar", "i32"),
    "u32": ("scalar", "u32"),
    "i64": ("scalar", "i64"),
    "u64": ("scalar", "u64"),
    "f32": ("scalar", "f32"),
    "f64": ("scalar", "f64"),
    "vec2f": ("scalar", "vec2f"),
    "vec3f": ("scalar", "vec3f"),
    "vec4f": ("scalar", "vec4f"),
    "string": ("scalar", "string"),
    "wstring": ("scalar", "wstring"),
}

_COMMENT_OR_STRING_RE = re.compile(
    r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/'
)

_NON_METHOD_KEYWORDS = frozenset(
    {
        "if",
        "for",
        "while",
        "switch",
        "catch",
        "try",
        "synchronized",
        "else",
        "do",
        "return",
        "throw",
        "new",
        "class",
        "interface",
        "record",
        "enum",
        "assert",
    }
)

_METHOD_SIG_RE = re.compile(
    r"(?:^|\n)[ \t]*"
    r"(?:(?:public|protected|private|static|final|synchronized|native|default|abstract)\s+)*"
    r"(?:<[^>{};]+>\s+)?"
    r"(?:[A-Za-z0-9_$.<>?,\[\]]+\s+)+"
    r"([A-Za-z_][A-Za-z0-9_]*)\s*"
    r"\(([^(){};]*)\)\s*"
    r"(?:throws\s+[A-Za-z0-9_.,\s]+)?\{",
    re.MULTILINE,
)

_READER_CTOR_VAR_RE = re.compile(
    r"\b(?:PacketReader|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*new\s+PacketReader\s*\(([^;]*)\)\s*;"
)
_READER_INLINE_RE = re.compile(
    r"\bnew\s+PacketReader\s*\(([^;\n]*)\)\s*\.\s*(u8|u16|u32|u64|bytes|lenPrefixedUtf8)\s*\("
)
_EXACT_ENVELOPE_RE = re.compile(
    r"NativeRequestEnvelope\.payload\s*\([^,]+,\s*(\d+)\s*,\s*(\d+)\s*\)"
)
_READ_METHOD_RE = re.compile(r"\.(?:u8|u16|u32|u64|bytes|lenPrefixedUtf8)\s*\(")
_FINISH_CALL_RE = re.compile(r"\b[A-Za-z_][A-Za-z0-9_]*\.finish\s*\(\s*\)")

_BYTEBUFFER_WRAP_RE = re.compile(r"\bByteBuffer\.wrap\s*\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)")
_BYTEBUFFER_GET_RE = re.compile(
    r"\bByteBuffer\.wrap\s*\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)"
    r"[^;]*\.\s*get(Int|Long|Short)\s*\(\s*(\d+)\s*\)"
)
_GET_TYPE_SIZES = {"Short": 2, "Int": 4, "Long": 8}


# ---------------------------------------------------------------------------
# Data Models
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class Finding:
    severity: str
    category: str
    rule_id: str
    file: str
    line: int
    symbol: str
    title: str
    detail: str
    minimal_repro_hex: str = ""
    fingerprint: str = ""
    baselined: bool = False


# ---------------------------------------------------------------------------
# IG5 Hash16 & Direction Helpers
# ---------------------------------------------------------------------------


def hash16(text: str) -> int:
    """Compute IG5 kernel hash16(s) matching FUN_00413BE0/FUN_004138E0."""
    h = 0
    for ch in text:
        h = (ord(ch) % 31 + h * 31) % 64000000
    return h & 0xFFFF


def compute_opcode(fullname: str) -> int:
    """Compute opcode = hash16(md5_lower_hex(fullname))."""
    digest = hashlib.md5(fullname.encode("utf-8")).hexdigest().lower()
    return hash16(digest)


def classify_direction(fullname: str) -> str:
    if "::ToServer::" in fullname:
        return "toserver"
    if "::Both::" in fullname:
        return "both"
    if "::FromServer::" in fullname:
        return "fromserver"
    return "other"


def _relpath(path: Path, root: Path) -> str:
    try:
        return path.resolve().relative_to(root.resolve()).as_posix()
    except ValueError:
        return path.as_posix()


def _line_at(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


# ---------------------------------------------------------------------------
# 1. Native Schema Auditor (TSV + XML + Cross-Consistency)
# ---------------------------------------------------------------------------


def parse_native_scalar_tsv(path: Path) -> tuple[dict[int, dict[str, Any]], int]:
    """Parse native_scalar_schema.tsv into per-opcode records and data row count."""
    records: dict[int, dict[str, Any]] = {}
    row_count = 0
    if not path.is_file():
        return records, 0
    for lineno, raw in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) < 5:
            continue
        try:
            op = int(cols[0], 0)
            ordinal = int(cols[2])
        except ValueError:
            continue
        row_count += 1
        cls_name = cols[1].strip()
        field_name = cols[3].strip()
        wire_type = cols[4].strip()
        rec = records.setdefault(
            op, {"opcode": op, "class_name": cls_name, "line": lineno, "fields": []}
        )
        if ordinal >= 0 and wire_type != "empty":
            rec["fields"].append((ordinal, field_name, wire_type, lineno))
    for rec in records.values():
        rec["fields"].sort(key=lambda item: item[0])
    return records, row_count


def parse_native_structured_xml(path: Path) -> tuple[dict[int, dict[str, Any]], list[str]]:
    """Parse native_structured_schema.xml into per-opcode protocol specs."""
    records: dict[int, dict[str, Any]] = {}
    errors: list[str] = []
    if not path.is_file():
        return records, errors
    try:
        tree = ET.parse(path)
    except ET.ParseError as exc:
        errors.append(f"XML parse error: {exc}")
        return records, errors
    root = tree.getroot()
    for idx, proto in enumerate(root.findall("protocol"), 1):
        op_attr = proto.attrib.get("opcode", "").strip()
        cls_name = proto.attrib.get("nativeClass", "").strip()
        if not op_attr or not cls_name:
            continue
        try:
            op = int(op_attr, 0)
        except ValueError:
            continue
        fields = [
            (
                fld.attrib.get("name", "").strip(),
                fld.attrib.get("kind", "").strip(),
                fld.attrib.get("type", "").strip(),
            )
            for fld in proto.findall("field")
        ]
        records[op] = {
            "opcode": op,
            "class_name": cls_name,
            "line": idx + 1,
            "fields": fields,
        }
    return records, errors


def _check_schema_hashes(
    records: dict[int, dict[str, Any]],
    rel_file: str,
    source_label: str,
) -> tuple[dict[str, int], list[Finding], list[dict[str, Any]]]:
    counts = {
        "toserver_checked": 0,
        "both_checked": 0,
        "fromserver_checked": 0,
        "other_checked": 0,
        "hash_matched": 0,
        "hash_mismatched": 0,
    }
    findings: list[Finding] = []
    mismatches: list[dict[str, Any]] = []
    for op, rec in sorted(records.items()):
        cls_name = rec["class_name"]
        direction = classify_direction(cls_name)
        counts[f"{direction}_checked"] += 1
        expected = compute_opcode(cls_name)
        if op == expected:
            counts["hash_matched"] += 1
            continue
        counts["hash_mismatched"] += 1
        mismatches.append(
            {
                "source": source_label,
                "direction": direction,
                "opcode": op,
                "expected_opcode": expected,
                "class_name": cls_name,
                "line": rec["line"],
            }
        )
        is_c2s_or_both = direction in ("toserver", "both")
        findings.append(
            Finding(
                severity="P0" if is_c2s_or_both else "P2",
                category="NATIVE_SCHEMA",
                rule_id=(
                    "SCHEMA_HASH_DRIFT_C2S_OR_BOTH"
                    if is_c2s_or_both
                    else "SCHEMA_HASH_DRIFT_S2C_INFO"
                ),
                file=rel_file,
                line=rec["line"],
                symbol=cls_name,
                title=f"{source_label} hash16 mismatch for {cls_name}",
                detail=(
                    f"Declared opcode 0x{op:04X} ({op}) != hash16(md5({cls_name})) "
                    f"0x{expected:04X} ({expected}) [direction={direction}]."
                ),
                minimal_repro_hex=struct.pack("<HH", op & 0xFFFF, expected & 0xFFFF).hex(),
                fingerprint=f"{rel_file}::{cls_name}",
            )
        )
    return counts, findings, mismatches


def _cross_check_schemas(
    scalar: dict[int, dict[str, Any]],
    structured: dict[int, dict[str, Any]],
    scalar_rel: str,
) -> tuple[int, list[Finding]]:
    findings: list[Finding] = []
    common_ops = sorted(set(scalar) & set(structured))
    for op in common_ops:
        s_rec = scalar[op]
        x_rec = structured[op]
        if s_rec["class_name"] != x_rec["class_name"]:
            findings.append(
                Finding(
                    severity="P0",
                    category="NATIVE_SCHEMA",
                    rule_id="SCHEMA_CROSS_CLASS_MISMATCH",
                    file=scalar_rel,
                    line=s_rec["line"],
                    symbol=s_rec["class_name"],
                    title=f"Cross-schema class mismatch for opcode {op}",
                    detail=(
                        f"TSV class '{s_rec['class_name']}' != XML nativeClass '{x_rec['class_name']}'."
                    ),
                    minimal_repro_hex=struct.pack("<H", op & 0xFFFF).hex(),
                    fingerprint=f"cross::{op}::class",
                )
            )
            continue
        s_fields = s_rec["fields"]
        x_fields = x_rec["fields"]
        if len(s_fields) != len(x_fields):
            findings.append(
                Finding(
                    severity="P0",
                    category="NATIVE_SCHEMA",
                    rule_id="SCHEMA_CROSS_FIELD_COUNT_MISMATCH",
                    file=scalar_rel,
                    line=s_rec["line"],
                    symbol=s_rec["class_name"],
                    title=f"Cross-schema field count mismatch for {s_rec['class_name']}",
                    detail=f"TSV has {len(s_fields)} fields vs XML {len(x_fields)} fields.",
                    minimal_repro_hex=struct.pack("<HH", op & 0xFFFF, len(s_fields)).hex(),
                    fingerprint=f"cross::{op}::count",
                )
            )
            continue
        for (ord_idx, sf_name, sf_type, sf_line), (xf_name, xf_kind, xf_type) in zip(
            s_fields, x_fields
        ):
            if sf_name != xf_name:
                findings.append(
                    Finding(
                        severity="P0",
                        category="NATIVE_SCHEMA",
                        rule_id="SCHEMA_CROSS_FIELD_NAME_MISMATCH",
                        file=scalar_rel,
                        line=sf_line,
                        symbol=f"{s_rec['class_name']}.{sf_name}",
                        title=f"Cross-schema field name mismatch at ordinal {ord_idx}",
                        detail=f"TSV field '{sf_name}' != XML field '{xf_name}' for opcode {op}.",
                        minimal_repro_hex=struct.pack("<HH", op & 0xFFFF, ord_idx).hex(),
                        fingerprint=f"cross::{op}::field::{ord_idx}",
                    )
                )
            expected_pair = SCALAR_TO_XML_TYPE_MAP.get(sf_type, ("scalar", sf_type))
            if (xf_kind, xf_type) != expected_pair:
                findings.append(
                    Finding(
                        severity="P0",
                        category="NATIVE_SCHEMA",
                        rule_id="SCHEMA_CROSS_FIELD_TYPE_MISMATCH",
                        file=scalar_rel,
                        line=sf_line,
                        symbol=f"{s_rec['class_name']}.{sf_name}",
                        title=f"Cross-schema wire type mismatch for {sf_name}",
                        detail=(
                            f"TSV wire_type '{sf_type}' (expected XML {expected_pair}) "
                            f"!= XML (kind='{xf_kind}', type='{xf_type}') for opcode {op}."
                        ),
                        minimal_repro_hex=struct.pack("<HH", op & 0xFFFF, ord_idx).hex(),
                        fingerprint=f"cross::{op}::type::{ord_idx}",
                    )
                )
    return len(common_ops), findings


def audit_native_schemas(repo_root: Path) -> tuple[dict[str, Any], list[Finding]]:
    scalar_path = repo_root / SCALAR_SCHEMA_REL
    xml_path = repo_root / STRUCTURED_SCHEMA_REL
    scalar_rel = _relpath(scalar_path, repo_root)
    xml_rel = _relpath(xml_path, repo_root)

    scalar_recs, scalar_rows = parse_native_scalar_tsv(scalar_path)
    xml_recs, xml_errors = parse_native_structured_xml(xml_path)

    findings: list[Finding] = []
    for err in xml_errors:
        findings.append(
            Finding(
                severity="P0",
                category="NATIVE_SCHEMA",
                rule_id="SCHEMA_XML_PARSE_ERROR",
                file=xml_rel,
                line=1,
                symbol="native_structured_schema.xml",
                title="Failed to parse native_structured_schema.xml",
                detail=err,
                fingerprint=f"{xml_rel}::parse_error",
            )
        )

    s_counts, s_findings, s_mismatches = _check_schema_hashes(
        scalar_recs, scalar_rel, "native_scalar_schema.tsv"
    )
    x_counts, x_findings, x_mismatches = _check_schema_hashes(
        xml_recs, xml_rel, "native_structured_schema.xml"
    )
    common_count, cross_findings = _cross_check_schemas(scalar_recs, xml_recs, scalar_rel)

    findings.extend(s_findings)
    findings.extend(x_findings)
    findings.extend(cross_findings)

    all_toserver = s_counts["toserver_checked"] + x_counts["toserver_checked"]
    summary = {
        "native_scalar_rows": scalar_rows,
        "native_scalar_checked": len(scalar_recs),
        "native_structured_checked": len(xml_recs),
        "common_opcodes_checked": common_count,
        "cross_mismatches": len(cross_findings),
        "toserver_entries": all_toserver,
        "scalar_directions": s_counts,
        "structured_directions": x_counts,
        "toserver_checked": all_toserver,
        "both_checked": s_counts["both_checked"] + x_counts["both_checked"],
        "fromserver_checked": s_counts["fromserver_checked"] + x_counts["fromserver_checked"],
        "other_checked": s_counts["other_checked"] + x_counts["other_checked"],
        "hash_mismatches_count": len(s_mismatches) + len(x_mismatches),
    }
    return summary, findings


# ---------------------------------------------------------------------------
# Java Comment / String Stripping & Balanced-Brace Method Extraction
# ---------------------------------------------------------------------------


def strip_java_comments(source: str, mask_strings: bool = False) -> str:
    """Strip Java comments while preserving line numbers; optionally mask string contents."""

    def _repl(match: re.Match[str]) -> str:
        tok = match.group(0)
        if tok[0] in ('"', "'"):
            if not mask_strings:
                return tok
            inner = "".join("\n" if ch == "\n" else " " for ch in tok[1:-1])
            return tok[0] + inner + tok[-1]
        if "\n" not in tok:
            return " " * len(tok)
        return "".join("\n" if ch == "\n" else " " for ch in tok)

    return _COMMENT_OR_STRING_RE.sub(_repl, source)


def _find_matching_brace(masked: str, open_idx: int) -> int:
    depth = 0
    n = len(masked)
    i = open_idx
    while i < n:
        ch = masked[i]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def extract_java_methods(source: str) -> list[dict[str, Any]]:
    """Extract all Java methods with balanced-brace bodies and 1-based line numbers."""
    clean = strip_java_comments(source, mask_strings=False)
    masked = strip_java_comments(source, mask_strings=True)
    methods: list[dict[str, Any]] = []
    for match in _METHOD_SIG_RE.finditer(masked):
        name = match.group(1)
        if name in _NON_METHOD_KEYWORDS:
            continue
        open_idx = match.end() - 1
        close_idx = _find_matching_brace(masked, open_idx)
        if close_idx < 0:
            continue
        methods.append(
            {
                "name": name,
                "params": match.group(2).strip(),
                "start_line": _line_at(clean, match.start()),
                "body_start_offset": open_idx + 1,
                "body": clean[open_idx + 1 : close_idx],
                "masked_body": masked[open_idx + 1 : close_idx],
            }
        )
    return methods


# ---------------------------------------------------------------------------
# 2. Gateway Static Routing & Contract Auditor
# ---------------------------------------------------------------------------


def _audit_gateway_bytebuffer_rules(rel: str, clean: str, masked: str) -> list[Finding]:
    findings: list[Finding] = []
    for hit in re.finditer(r"\bByteOrder\.BIG_ENDIAN\b", masked):
        findings.append(
            Finding(
                severity="P0",
                category="GATEWAY_CONTRACT",
                rule_id="GATEWAY_BIG_ENDIAN",
                file=rel,
                line=_line_at(clean, hit.start()),
                symbol="ByteOrder.BIG_ENDIAN",
                title="Gateway uses ByteOrder.BIG_ENDIAN instead of LITTLE_ENDIAN",
                detail="JFZR wire protocol is strictly little-endian; BIG_ENDIAN corrupts gateway framing/serials.",
                minimal_repro_hex="0000000001000000",
                fingerprint=f"{rel}::BIG_ENDIAN",
            )
        )
    for hit in _BYTEBUFFER_WRAP_RE.finditer(masked):
        buf_var = hit.group(1)
        stmt_end = masked.find(";", hit.end())
        stmt = masked[hit.start() : stmt_end if stmt_end > 0 else hit.end() + 120]
        if "ByteOrder.LITTLE_ENDIAN" not in stmt:
            findings.append(
                Finding(
                    severity="P0",
                    category="GATEWAY_CONTRACT",
                    rule_id="GATEWAY_MISSING_LITTLE_ENDIAN",
                    file=rel,
                    line=_line_at(clean, hit.start()),
                    symbol=f"ByteBuffer.wrap({buf_var})",
                    title="Gateway ByteBuffer.wrap() missing ByteOrder.LITTLE_ENDIAN",
                    detail=(
                        f"ByteBuffer.wrap({buf_var}) defaults to BIG_ENDIAN in Java; "
                        "explicit .order(ByteOrder.LITTLE_ENDIAN) is required."
                    ),
                    minimal_repro_hex="0000000001000000",
                    fingerprint=f"{rel}::wrap_no_le::{buf_var}",
                )
            )
    for method in extract_java_methods(clean):
        m_masked = method["masked_body"]
        for hit in _BYTEBUFFER_GET_RE.finditer(m_masked):
            buf_var, kind, off_str = hit.group(1), hit.group(2), hit.group(3)
            needed = int(off_str) + _GET_TYPE_SIZES[kind]
            prefix = m_masked[: hit.start()]
            has_len_guard = bool(
                re.search(
                    rf"\b{re.escape(buf_var)}\.length\s*(?:<|<=|>=|>|==|!=)\s*(\d+)",
                    prefix,
                )
            )
            sufficient = False
            for g in re.finditer(
                rf"\b{re.escape(buf_var)}\.length\s*(<|<=|>=|>|==|!=)\s*(\d+)",
                prefix,
            ):
                op_sym, bound = g.group(1), int(g.group(2))
                if op_sym in ("<", ">=", "==", "!=") and bound >= needed:
                    sufficient = True
                elif op_sym in ("<=", ">") and bound >= needed - 1:
                    sufficient = True
            if not has_len_guard or not sufficient:
                findings.append(
                    Finding(
                        severity="P0",
                        category="GATEWAY_CONTRACT",
                        rule_id="GATEWAY_MISSING_BOUNDS_CHECK",
                        file=rel,
                        line=_line_at(clean, method["body_start_offset"] + hit.start()),
                        symbol=f"{method['name']}({buf_var})",
                        title=f"Gateway ByteBuffer.get{kind}({off_str}) lacks length >= {needed} guard",
                        detail=(
                            f"{method['name']}() reads {needed} bytes via {buf_var} without "
                            f"a prior {buf_var}.length < {needed} boundary check."
                        ),
                        minimal_repro_hex="00" * max(0, needed - 1),
                        fingerprint=f"{rel}::{method['name']}::bounds",
                    )
                )
    return findings


def _audit_gateway_file_contracts(name: str, rel: str, clean: str, masked: str) -> list[Finding]:
    findings: list[Finding] = []
    if name == "UnifiedOpcodeDispatcher.java":
        if not re.search(r"opcode\s*<\s*0\s*\|\|\s*opcode\s*>=\s*(?:slots\.length|SPACE)", masked):
            findings.append(
                Finding(
                    severity="P0",
                    category="GATEWAY_CONTRACT",
                    rule_id="GATEWAY_MISSING_BOUNDS_CHECK",
                    file=rel,
                    line=1,
                    symbol="UnifiedOpcodeDispatcher.resolve",
                    title="UnifiedOpcodeDispatcher missing opcode range bounds check",
                    detail="Expected 16-bit opcode range check (opcode < 0 || opcode >= slots.length).",
                    fingerprint=f"{rel}::resolve_bounds",
                )
            )
        if "ISOLATED" not in masked or "UNREGISTERED" not in masked or "DENY_ALL" not in masked:
            findings.append(
                Finding(
                    severity="P1",
                    category="GATEWAY_CONTRACT",
                    rule_id="GATEWAY_MISSING_FALLBACK",
                    file=rel,
                    line=1,
                    symbol="UnifiedOpcodeDispatcher",
                    title="UnifiedOpcodeDispatcher missing ISOLATED/UNREGISTERED/DENY_ALL fallback",
                    detail="Dispatcher must fail-closed on isolated and unregistered opcodes.",
                    fingerprint=f"{rel}::fallback",
                )
            )
    elif name == "RequestGroup.java":
        if not re.search(r"\b(?:op|code)\s*<\s*0\s*\|\|\s*(?:op|code)\s*>=\s*SPACE", masked):
            findings.append(
                Finding(
                    severity="P0",
                    category="GATEWAY_CONTRACT",
                    rule_id="GATEWAY_MISSING_BOUNDS_CHECK",
                    file=rel,
                    line=1,
                    symbol="RequestGroup",
                    title="RequestGroup missing opcode range bounds check",
                    detail="Expected 16-bit opcode range guard against SPACE.",
                    fingerprint=f"{rel}::bounds",
                )
            )
        if not re.search(r"catch\s*\(\s*Exception\b", masked) or "DENY_ALL" not in masked:
            findings.append(
                Finding(
                    severity="P1",
                    category="GATEWAY_CONTRACT",
                    rule_id="GATEWAY_MISSING_FALLBACK",
                    file=rel,
                    line=1,
                    symbol="RequestGroup",
                    title="RequestGroup missing exception isolation or DENY_ALL fallback",
                    detail="RequestGroup must catch Exception and fail-closed with DENY_ALL.",
                    fingerprint=f"{rel}::fallback",
                )
            )
    elif name == "SceneOwnership.java":
        if "DENY_ALL" not in masked or not re.search(r"default\s*->\s*ScenePolicy\.DENY_ALL", masked):
            findings.append(
                Finding(
                    severity="P1",
                    category="GATEWAY_CONTRACT",
                    rule_id="GATEWAY_MISSING_FALLBACK",
                    file=rel,
                    line=1,
                    symbol="SceneOwnership",
                    title="SceneOwnership missing default DENY_ALL fallback",
                    detail="Unrouted domains in SceneOwnership must default to ScenePolicy.DENY_ALL.",
                    fingerprint=f"{rel}::fallback",
                )
            )
    elif name == "SceneTransitionGate.java":
        if "NULL_SESSION" not in masked or "SESSION_REVOKED" not in masked or "STRICT_DEFAULT" not in masked:
            findings.append(
                Finding(
                    severity="P1",
                    category="GATEWAY_CONTRACT",
                    rule_id="GATEWAY_MISSING_FALLBACK",
                    file=rel,
                    line=1,
                    symbol="SceneTransitionGate",
                    title="SceneTransitionGate missing fail-closed session/default policy guard",
                    detail="SceneTransitionGate must deny NULL_SESSION, SESSION_REVOKED, and default strictly.",
                    fingerprint=f"{rel}::fallback",
                )
            )
    return findings


def audit_gateway(repo_root: Path) -> tuple[dict[str, Any], list[Finding]]:
    gw_dir = repo_root / GATEWAY_DIR_REL
    files = sorted(gw_dir.glob("*.java")) if gw_dir.is_dir() else []
    findings: list[Finding] = []
    checked_names: list[str] = []
    for path in files:
        checked_names.append(path.name)
        rel = _relpath(path, repo_root)
        raw = path.read_text(encoding="utf-8", errors="replace")
        clean = strip_java_comments(raw, mask_strings=False)
        masked = strip_java_comments(raw, mask_strings=True)
        findings.extend(_audit_gateway_bytebuffer_rules(rel, clean, masked))
        findings.extend(_audit_gateway_file_contracts(path.name, rel, clean, masked))
    summary = {
        "gateway_files_checked": len(files),
        "files": checked_names,
        "violations": len(findings),
    }
    return summary, findings


# ---------------------------------------------------------------------------
# 3. Method-Level PacketReader Tail-Byte Auditor
# ---------------------------------------------------------------------------


def _has_tail_exhaustion_check(var: str, after: str, ctor_args: str) -> bool:
    v = re.escape(var)
    # 1. Exact fixed-length NativeRequestEnvelope.payload(packet, N, N)
    env_hit = _EXACT_ENVELOPE_RE.search(ctor_args)
    if env_hit and env_hit.group(1) == env_hit.group(2):
        return True
    # 2. Explicit zero-remaining assertion (== 0, != 0, <= 0, expectZeroRemaining, finish, rest)
    tail_patterns = (
        rf"\b{v}\.remaining\s*\(\s*\)\s*[!=]=\s*0\b",
        rf"\b0\s*[!=]=\s*{v}\.remaining\s*\(\s*\)",
        rf"\bexpectZeroRemaining\s*\(\s*{v}\b",
        rf"\bassertRemainingZero\s*\(\s*{v}\b",
        rf"\b{v}\.finish\s*\(\s*\)",
        rf"\b{v}\.rest\s*\(\s*\)",
    )
    if any(re.search(pat, after) for pat in tail_patterns):
        return True
    # 3. wire.finish() style helper in the same method
    if _FINISH_CALL_RE.search(after):
        return True
    # 4. Tail rejection via `if (<var>.remaining() > 0) { throw / return ... }`
    if re.search(
        rf"\bif\s*\([^{{}}]*\b{v}\.remaining\s*\(\s*\)\s*>\s*0\b[^{{}}]*\)\s*\{{?\s*(?:throw|return)\b",
        after,
    ):
        return True
    return False


def _has_prefix_guard_only(var: str, after: str) -> bool:
    v = re.escape(var)
    return bool(
        re.search(
            rf"\b{v}\.remaining\s*\(\s*\)\s*(?:<|<=|>=|>)\s*[A-Za-z0-9_.*+\s]+"
            rf"|\b[A-Za-z0-9_.*+]+\s*(?:>|>=|<|<=)\s*{v}\.remaining\s*\(\s*\)",
            after,
        )
    )


def _is_reader_delegated(var: str, after: str) -> bool:
    v = re.escape(var)
    return bool(
        re.search(rf"\breturn\s+{v}\s*;", after)
        or re.search(rf"\b[A-Za-z_][A-Za-z0-9_]*\s*\(\s*(?:[^()]*,\s*)?{v}\s*(?:,|\))", after)
    )


def _has_exact_array_length_guard(arg_expr: str, body: str) -> bool:
    if _EXACT_ENVELOPE_RE.search(arg_expr):
        m = _EXACT_ENVELOPE_RE.search(arg_expr)
        if m and m.group(1) == m.group(2):
            return True
    arr_m = re.match(r"^\s*([A-Za-z_][A-Za-z0-9_]*)\s*$", arg_expr)
    if arr_m:
        arr = re.escape(arr_m.group(1))
        if re.search(rf"\b{arr}\.length\s*[!=]=\s*\d+\b", body):
            return True
    return False


def scan_java_method_tail_bytes(
    rel_path: str,
    source: str,
    baseline_fingerprints: set[str] | None = None,
) -> tuple[dict[str, int], list[Finding]]:
    """Scan a single Java file at method granularity for missing PacketReader tail checks."""
    stats = {
        "methods_with_reader": 0,
        "methods_with_tail_check": 0,
        "methods_delegated": 0,
        "methods_missing_tail_check": 0,
        "methods_prefix_guard_only": 0,
    }
    if "PacketReader" not in source:
        return stats, []

    clean = strip_java_comments(source, mask_strings=False)
    findings: list[Finding] = []
    seen_fps: set[str] = set()

    for method in extract_java_methods(source):
        body = method["body"]
        masked = method["masked_body"]
        if "new PacketReader" not in masked:
            continue
        base_off = method["body_start_offset"]
        m_name = method["name"]

        var_hits = list(_READER_CTOR_VAR_RE.finditer(masked))
        inline_hits = list(_READER_INLINE_RE.finditer(masked))
        if not var_hits and not inline_hits:
            continue
        stats["methods_with_reader"] += 1

        method_missing = False
        method_delegated = False
        method_prefix_only = False

        for hit in var_hits:
            var = hit.group(1)
            ctor_args = body[hit.start(2) : hit.end(2)]
            after = masked[hit.end() :]
            if not _READ_METHOD_RE.search(after):
                if _is_reader_delegated(var, after):
                    method_delegated = True
                continue
            if _has_tail_exhaustion_check(var, after, ctor_args):
                continue
            if _is_reader_delegated(var, after):
                method_delegated = True
                continue
            prefix_only = _has_prefix_guard_only(var, after)
            method_missing = True
            method_prefix_only = method_prefix_only or prefix_only
            fp = f"{rel_path}::{m_name}::{var}"
            if fp in seen_fps:
                continue
            seen_fps.add(fp)
            is_baselined = baseline_fingerprints is not None and fp in baseline_fingerprints
            findings.append(
                Finding(
                    severity="P2",
                    category="TAIL_BYTES",
                    rule_id="METHOD_UNCONSUMED_TAIL_BYTES",
                    file=rel_path,
                    line=_line_at(clean, base_off + hit.start()),
                    symbol=f"{m_name}({var})",
                    title=f"Method {m_name}() reads PacketReader '{var}' without tail exhaustion check",
                    detail=(
                        f"{m_name}() uses PacketReader '{var}'"
                        + (" with prefix length guard only" if prefix_only else "")
                        + " without verifying remaining() == 0 / remaining() != 0 / finish()."
                    ),
                    minimal_repro_hex="01000000deadbeef",
                    fingerprint=fp,
                    baselined=is_baselined,
                )
            )

        for hit in inline_hits:
            ctor_args = body[hit.start(1) : hit.end(1)]
            read_op = hit.group(2)
            if _has_exact_array_length_guard(ctor_args, masked) or _FINISH_CALL_RE.search(masked):
                continue
            method_missing = True
            fp = f"{rel_path}::{m_name}::inline_{read_op}"
            if fp in seen_fps:
                continue
            seen_fps.add(fp)
            is_baselined = baseline_fingerprints is not None and fp in baseline_fingerprints
            findings.append(
                Finding(
                    severity="P2",
                    category="TAIL_BYTES",
                    rule_id="METHOD_UNCONSUMED_TAIL_BYTES",
                    file=rel_path,
                    line=_line_at(clean, base_off + hit.start()),
                    symbol=f"{m_name}(inline.{read_op})",
                    title=f"Method {m_name}() uses inline new PacketReader(...).{read_op}() without tail check",
                    detail=(
                        f"{m_name}() constructs an anonymous PacketReader and calls .{read_op}() "
                        "without an exact-length guard, silently ignoring trailing bytes."
                    ),
                    minimal_repro_hex="01000000deadbeef",
                    fingerprint=fp,
                    baselined=is_baselined,
                )
            )

        if method_missing:
            stats["methods_missing_tail_check"] += 1
            if method_prefix_only:
                stats["methods_prefix_guard_only"] += 1
        elif method_delegated:
            stats["methods_delegated"] += 1
        else:
            stats["methods_with_tail_check"] += 1

    return stats, findings


def audit_method_tail_bytes(
    repo_root: Path,
    baseline_fingerprints: set[str] | None = None,
) -> tuple[dict[str, Any], list[Finding]]:
    src_root = repo_root / JAVA_SRC_ROOT_REL
    java_files = sorted(src_root.rglob("*.java")) if src_root.is_dir() else []

    totals = {
        "java_files_scanned": len(java_files),
        "core_package_files_scanned": 0,
        "methods_with_reader": 0,
        "methods_with_tail_check": 0,
        "methods_delegated": 0,
        "methods_missing_tail_check": 0,
        "methods_prefix_guard_only": 0,
        "new_tail_findings": 0,
        "baselined_tail_findings": 0,
    }
    findings: list[Finding] = []

    for path in java_files:
        rel = _relpath(path, repo_root)
        if any(f"/jfzr/{pkg}/" in rel for pkg in ("protocol", "net", "handler")):
            totals["core_package_files_scanned"] += 1
        raw = path.read_text(encoding="utf-8", errors="replace")
        if "PacketReader" not in raw:
            continue
        f_stats, f_findings = scan_java_method_tail_bytes(rel, raw, baseline_fingerprints)
        for key in (
            "methods_with_reader",
            "methods_with_tail_check",
            "methods_delegated",
            "methods_missing_tail_check",
            "methods_prefix_guard_only",
        ):
            totals[key] += f_stats[key]
        findings.extend(f_findings)

    totals["baselined_tail_findings"] = sum(1 for f in findings if f.baselined)
    totals["new_tail_findings"] = sum(1 for f in findings if not f.baselined)
    return totals, findings


# ---------------------------------------------------------------------------
# Full Audit Orchestrator & Report Rendering
# ---------------------------------------------------------------------------


def run_audit(
    repo_root: Path,
    baseline_fingerprints: set[str] | None = None,
) -> dict[str, Any]:
    t0 = time.perf_counter()
    schema_summary, schema_findings = audit_native_schemas(repo_root)
    gateway_summary, gateway_findings = audit_gateway(repo_root)
    tail_summary, tail_findings = audit_method_tail_bytes(repo_root, baseline_fingerprints)
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)

    all_findings = schema_findings + gateway_findings + tail_findings
    blocking_findings = [
        f
        for f in all_findings
        if f.severity in ("P0", "P1")
        or (
            f.category == "TAIL_BYTES"
            and baseline_fingerprints is not None
            and not f.baselined
        )
    ]

    return {
        "repo_root": str(repo_root.resolve()),
        "elapsed_ms": elapsed_ms,
        # Top-level contract metrics required by acceptance criteria
        "native_scalar_checked": schema_summary["native_scalar_checked"],
        "native_structured_checked": schema_summary["native_structured_checked"],
        "toserver_entries": schema_summary["toserver_entries"],
        "toserver_checked": schema_summary["toserver_checked"],
        "both_checked": schema_summary["both_checked"],
        "fromserver_checked": schema_summary["fromserver_checked"],
        "other_checked": schema_summary["other_checked"],
        "gateway_files_checked": gateway_summary["gateway_files_checked"],
        "blocking_count": len(blocking_findings),
        "schema_audit": schema_summary,
        "gateway_audit": gateway_summary,
        "tail_audit": tail_summary,
        "findings": [asdict(f) for f in all_findings],
    }


def render_markdown(report: dict[str, Any]) -> str:
    sa = report["schema_audit"]
    ga = report["gateway_audit"]
    ta = report["tail_audit"]
    lines = [
        "# L103 Native Schema, Gateway Routing & Method-Level Tail-Byte Audit Report",
        "",
        f"- **Elapsed**: `{report['elapsed_ms']} ms`",
        f"- **Blocking Findings**: `{report['blocking_count']}`",
        "",
        "## 1. Native Schema Audit",
        "",
        "| Metric | Value |",
        "| --- | ---: |",
        f"| `native_scalar_checked` (unique opcodes) | {report['native_scalar_checked']} |",
        f"| `native_scalar_rows` | {sa['native_scalar_rows']} |",
        f"| `native_structured_checked` (protocols) | {report['native_structured_checked']} |",
        f"| `common_opcodes_checked` | {sa['common_opcodes_checked']} |",
        f"| `cross_mismatches` | {sa['cross_mismatches']} |",
        f"| `toserver_entries` / `toserver_checked` | {report['toserver_entries']} |",
        f"| `both_checked` | {report['both_checked']} |",
        f"| `fromserver_checked` | {report['fromserver_checked']} |",
        f"| `other_checked` (unqualified) | {report['other_checked']} |",
        f"| `hash_mismatches_count` (S2C/Other info + C2S/Both P0) | {sa['hash_mismatches_count']} |",
        "",
        "## 2. Gateway Static Routing & Contract Audit",
        "",
        f"- `gateway_files_checked`: **{ga['gateway_files_checked']}** ({', '.join(ga['files'])})",
        f"- `violations`: **{ga['violations']}**",
        "",
        "## 3. Method-Level `PacketReader` Tail-Byte Audit",
        "",
        "| Metric | Value |",
        "| --- | ---: |",
        f"| `java_files_scanned` | {ta['java_files_scanned']} |",
        f"| `core_package_files_scanned` (`protocol`/`net`/`handler`) | {ta['core_package_files_scanned']} |",
        f"| `methods_with_reader` | {ta['methods_with_reader']} |",
        f"| `methods_with_tail_check` | {ta['methods_with_tail_check']} |",
        f"| `methods_delegated` | {ta['methods_delegated']} |",
        f"| `methods_missing_tail_check` | {ta['methods_missing_tail_check']} |",
        f"| `methods_prefix_guard_only` | {ta['methods_prefix_guard_only']} |",
        f"| `new_tail_findings` | {ta['new_tail_findings']} |",
        f"| `baselined_tail_findings` | {ta['baselined_tail_findings']} |",
        "",
    ]
    blocking = [
        f for f in report["findings"] if f["severity"] in ("P0", "P1")
    ]
    if blocking:
        lines.append("## Blocking Findings (P0/P1)")
        lines.append("")
        for f in blocking[:50]:
            lines.append(
                f"- **[{f['severity']}] {f['rule_id']}** `{f['file']}:{f['line']}` "
                f"`{f['symbol']}`: {f['title']} — {f['detail']}"
            )
        lines.append("")
    return "\n".join(lines)


def _load_baseline(path: Path) -> set[str]:
    data = json.loads(path.read_text(encoding="utf-8"))
    if isinstance(data, list):
        return {str(item) for item in data}
    if isinstance(data, dict) and "fingerprints" in data:
        return {str(item) for item in data["fingerprints"]}
    return set()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="L103 Native Schema, Gateway Routing & Method-Level Tail-Byte Auditor"
    )
    parser.add_argument("--repo-root", default=".", help="Path to repository root")
    parser.add_argument("--json-out", default="", help="Optional path to write JSON report")
    parser.add_argument("--md-out", default="", help="Optional path to write Markdown report")
    parser.add_argument("--baseline", default="", help="Optional JSON baseline of tail fingerprints")
    parser.add_argument(
        "--write-baseline",
        default="",
        help="Optional path to write current tail-byte method fingerprints as baseline JSON",
    )
    parser.add_argument(
        "--fail-on-tail",
        action="store_true",
        help="Return non-zero if any non-baselined method-level tail-byte finding exists",
    )
    args = parser.parse_args(argv)

    repo_root = Path(args.repo_root)
    baseline_fps = _load_baseline(Path(args.baseline)) if args.baseline else None
    report = run_audit(repo_root, baseline_fingerprints=baseline_fps)

    if args.write_baseline:
        fps = sorted(
            {f["fingerprint"] for f in report["findings"] if f["category"] == "TAIL_BYTES"}
        )
        out_path = Path(args.write_baseline)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(
            json.dumps({"fingerprints": fps}, indent=2, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )

    if args.json_out:
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(
            json.dumps(report, indent=2, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )

    md_text = render_markdown(report)
    if args.md_out:
        out_path = Path(args.md_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(md_text + "\n", encoding="utf-8")

    print(
        json.dumps(
            {
                "elapsed_ms": report["elapsed_ms"],
                "native_scalar_checked": report["native_scalar_checked"],
                "native_structured_checked": report["native_structured_checked"],
                "toserver_entries": report["toserver_entries"],
                "both_checked": report["both_checked"],
                "fromserver_checked": report["fromserver_checked"],
                "gateway_files_checked": report["gateway_files_checked"],
                "blocking_count": report["blocking_count"],
                "tail_methods_missing": report["tail_audit"]["methods_missing_tail_check"],
                "tail_new_findings": report["tail_audit"]["new_tail_findings"],
            },
            ensure_ascii=False,
        )
    )

    if report["blocking_count"] > 0:
        return 1
    if args.fail_on_tail and report["tail_audit"]["new_tail_findings"] > 0:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
