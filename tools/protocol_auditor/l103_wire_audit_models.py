#!/usr/bin/env python3
"""Data models, schema impact parser, and minimal repro builders for L103 wire audits.

Responsibilities:
- Define `AuditFinding` and `SchemaSignedImpact` dataclasses.
- Parse `p12_wire_schemas.tsv` for `i8`/`i16`/`i32` route and field blast radius.
- Build minimal hexadecimal reproduction payloads and expected-vs-actual comparisons.
"""

from __future__ import annotations

from dataclasses import asdict, dataclass, field
from pathlib import Path
import re
from typing import Any

SIGNED_SPECS: dict[str, dict[str, Any]] = {
    "i8": {
        "cast_pattern": re.compile(r"\(\s*byte\s*\)|Byte\.valueOf\s*\("),
        "unsigned_read": re.compile(
            r"\.\s*(?:u8|readU8|readUnsignedByte)\s*\(|&\s*0x[fF]{2}\b"
        ),
        "repro_hex": "FF",
        "expected_decoded": "-1 (signed i8)",
        "actual_decoded": "255 (unsigned u8)",
    },
    "i16": {
        "cast_pattern": re.compile(r"\(\s*short\s*\)|Short\.valueOf\s*\("),
        "unsigned_read": re.compile(
            r"\.\s*(?:u16|readU16|readUnsignedShort)\s*\(|&\s*0x[fF]{4}\b"
        ),
        "repro_hex": "FF FF",
        "expected_decoded": "-1 (signed i16)",
        "actual_decoded": "65535 (unsigned u16)",
    },
    "i32": {
        "cast_pattern": re.compile(r"\(\s*int\s*\)|Integer\.valueOf\s*\(\s*\(\s*int\s*\)"),
        "unsigned_read": re.compile(
            r"\.\s*(?:u32|readU32|readUnsignedInt)\s*\(|Integer\.toUnsignedLong\s*\("
        ),
        "repro_hex": "FF FF FF FF",
        "expected_decoded": "-1 (signed i32)",
        "actual_decoded": "4294967295 (unsigned u32)",
    },
}

NUMERIC_BUFFER_OPS: dict[str, tuple[str, str, str]] = {
    "Short": ("01 00", "1 (LITTLE_ENDIAN i16)", "256 (BIG_ENDIAN i16)"),
    "Char": ("41 00", "'A' / 0x0041 (LITTLE_ENDIAN)", "0x4100 (BIG_ENDIAN)"),
    "Int": ("01 00 00 00", "1 (LITTLE_ENDIAN i32)", "16777216 (BIG_ENDIAN i32)"),
    "Long": (
        "01 00 00 00 00 00 00 00",
        "1 (LITTLE_ENDIAN i64)",
        "72057594037927936 (BIG_ENDIAN i64)",
    ),
    "Float": ("00 00 80 3F", "1.0f (LITTLE_ENDIAN f32)", "4.6006E-41f (BIG_ENDIAN f32)"),
    "Double": (
        "00 00 00 00 00 00 F0 3F",
        "1.0 (LITTLE_ENDIAN f64)",
        "3.03865E-319 (BIG_ENDIAN f64)",
    ),
}


@dataclass(frozen=True)
class SchemaSignedImpact:
    total_routes: int = 0
    total_fields: int = 0
    routes_by_type: dict[str, int] = field(default_factory=dict)
    fields_by_type: dict[str, int] = field(default_factory=dict)


@dataclass(frozen=True)
class AuditFinding:
    rule_id: str
    sub_rule: str
    severity: str
    file: str
    line: int
    end_line: int
    symbol: str
    message: str
    repro_hex: str
    expected_decoded: str
    actual_decoded: str
    affected_routes: int | None = None
    affected_fields: int | None = None
    call_sites: int | None = None
    snippet: str = ""

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def parse_p12_schema_signed_impact(tsv_path: Path | None) -> SchemaSignedImpact:
    """Count routes and fields in `p12_wire_schemas.tsv` using `i8`/`i16`/`i32`."""
    if tsv_path is None or not tsv_path.is_file():
        empty = {"i8": 0, "i16": 0, "i32": 0}
        return SchemaSignedImpact(routes_by_type=dict(empty), fields_by_type=dict(empty))

    fields_by_type = {"i8": 0, "i16": 0, "i32": 0}
    routes_by_type = {"i8": 0, "i16": 0, "i32": 0}
    total_routes = 0
    total_fields = 0

    for raw_line in tsv_path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) < 10 or parts[9] == "NONE":
            continue
        matched: set[str] = set()
        for entry in parts[9].split(";"):
            tokens = entry.split("|")
            if len(tokens) >= 2 and tokens[1] in fields_by_type:
                fields_by_type[tokens[1]] += 1
                total_fields += 1
                matched.add(tokens[1])
        if matched:
            total_routes += 1
            for ftype in matched:
                routes_by_type[ftype] += 1

    return SchemaSignedImpact(
        total_routes=total_routes,
        total_fields=total_fields,
        routes_by_type=routes_by_type,
        fields_by_type=fields_by_type,
    )


def build_signedness_finding(
    rel_path: str,
    line_no: int,
    snippet: str,
    signed_type: str,
    merged_unsigned: bool,
    schema_impact: SchemaSignedImpact,
) -> AuditFinding:
    """Construct a `P1_SIGNEDNESS_MISMATCH` finding with minimal repro payload."""
    spec = SIGNED_SPECS[signed_type]
    is_p12 = rel_path.endswith("P12ValueFields.java")
    type_fields = schema_impact.fields_by_type.get(signed_type, 0) if is_p12 else 0
    impact_note = (
        f" (p12_wire_schemas.tsv: {type_fields} {signed_type} fields; "
        f"{schema_impact.total_routes} routes / {schema_impact.total_fields} signed fields total)"
        if is_p12
        else ""
    )
    return AuditFinding(
        rule_id="P1_SIGNEDNESS_MISMATCH",
        sub_rule="MERGED_UNSIGNED_CASE" if merged_unsigned else "MISSING_SIGN_EXTEND_CAST",
        severity="HIGH",
        file=rel_path,
        line=line_no,
        end_line=line_no,
        symbol=f'case "{signed_type}"',
        message=(
            f"Signed wire type `{signed_type}` reads unsigned primitive without "
            f"sign-extension cast{impact_note}."
        ),
        repro_hex=spec["repro_hex"],
        expected_decoded=spec["expected_decoded"],
        actual_decoded=spec["actual_decoded"],
        affected_routes=schema_impact.total_routes if is_p12 else None,
        affected_fields=schema_impact.total_fields if is_p12 else None,
        snippet=snippet,
    )


def build_wstring_finding(
    rel_path: str,
    start_line: int,
    end_line: int,
    symbol: str,
    snippet: str,
    sub_rule: str,
    call_sites: int | None,
) -> AuditFinding:
    """Construct a `P1_WSTRING_CONTRACT_DRIFT` finding with minimal repro payload."""
    if sub_rule == "MISSING_NUL_TERMINATOR_CHECK":
        return AuditFinding(
            rule_id="P1_WSTRING_CONTRACT_DRIFT",
            sub_rule=sub_rule,
            severity="HIGH",
            file=rel_path,
            line=start_line,
            end_line=end_line,
            symbol=symbol,
            message=(
                f"`{symbol}` decodes UTF-16LE wire string without validating trailing "
                "`0x00 0x00` NUL terminator."
            ),
            repro_hex="02 00 41 00 42 00",
            expected_decoded='IllegalArgumentException("Unterminated wide string")',
            actual_decoded='"A" (silently drops trailing non-NUL code unit 0x0042)',
            call_sites=call_sites,
            snippet=snippet,
        )
    return AuditFinding(
        rule_id="P1_WSTRING_CONTRACT_DRIFT",
        sub_rule="SILENT_EMPTY_STRING_ON_ERROR",
        severity="HIGH",
        file=rel_path,
        line=start_line,
        end_line=end_line,
        symbol=symbol,
        message=(
            f"`{symbol}` silently returns empty string `\"\"` on truncated or "
            "invalid-length UTF-16LE wire payload."
        ),
        repro_hex="03 00 41 00",
        expected_decoded='IllegalArgumentException("Invalid wide string length: 3")',
        actual_decoded='"" (silent truncation swallow)',
        call_sites=call_sites,
        snippet=snippet,
    )


def build_endianness_finding(
    rel_path: str,
    start_line: int,
    end_line: int,
    symbol: str,
    snippet: str,
    op_kind: str,
    explicit_be: bool,
) -> AuditFinding:
    """Construct a `P1_ENDIANNESS_MISMATCH` finding with minimal repro payload."""
    repro_hex, expected_val, actual_val = NUMERIC_BUFFER_OPS[op_kind]
    return AuditFinding(
        rule_id="P1_ENDIANNESS_MISMATCH",
        sub_rule="EXPLICIT_BIG_ENDIAN" if explicit_be else "MISSING_LITTLE_ENDIAN_ORDER",
        severity="HIGH",
        file=rel_path,
        line=start_line,
        end_line=end_line,
        symbol=symbol,
        message=(
            f"`ByteBuffer` numeric `{op_kind}` access omits explicit "
            "`ByteOrder.LITTLE_ENDIAN` (defaults to BIG_ENDIAN)."
        ),
        repro_hex=repro_hex,
        expected_decoded=expected_val,
        actual_decoded=actual_val,
        snippet=snippet,
    )
