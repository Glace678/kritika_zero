#!/usr/bin/env python3
"""Static wire-contract audit rules for signedness, UTF-16LE wstring, and LE ByteOrder.

Responsibilities:
- Detect `P1_SIGNEDNESS_MISMATCH`, `P1_WSTRING_CONTRACT_DRIFT`, and `P1_ENDIANNESS_MISMATCH`.
- Count `P12WireDecoders.tryReadWideString*` call sites across the Java codebase.
- Exclude charset decoders, digest/hash helpers, and BOM probes to keep FP rate <= 2%.
"""

from __future__ import annotations

from pathlib import Path
import re

from l103_wire_audit_models import (
    AuditFinding,
    SIGNED_SPECS,
    SchemaSignedImpact,
    build_endianness_finding,
    build_signedness_finding,
    build_wstring_finding,
    parse_p12_schema_signed_impact,
)

__all__ = [
    "AuditFinding",
    "SchemaSignedImpact",
    "audit_java_source",
    "count_wstring_call_sites",
    "parse_p12_schema_signed_impact",
    "scan_endianness_rules",
    "scan_signedness_rules",
    "scan_wstring_rules",
]

RE_CASE_LINE = re.compile(r"^\s*case\s+(.+?)\s*(->|:)(.*)$")
RE_QUOTED_TYPE = re.compile(r'"(i8|i16|i32|u8|u16|u32)"')
RE_WRITE_OP = re.compile(
    r"\b(?:writer|packetWriter|out|buf|buffer)\s*\.\s*(?:u8|u16|u32|u64|put\w*|write\w*)\s*\("
)
RE_METHOD_SIG = re.compile(
    r"^\s*(?:(?:public|protected|private|static|final|synchronized|abstract)\s+)*"
    r"(?:<[^>]+>\s+)?([\w.<>\[\]?]+)\s+(\w+)\s*\(([^)]*)\)\s*(?:throws\s+[^{]+)?\{"
)
RE_UTF16LE_DECODE = re.compile(
    r"new\s+String\s*\([^;]*StandardCharsets\.UTF_16LE|"
    r"StandardCharsets\.UTF_16LE\.newDecoder\(\)\.decode\s*\("
)
RE_WIRE_WSTRING_SIGNAL = re.compile(
    r"\b(?:codeUnits|readU16\w*|u16\s*\(|getShort\s*\(|readWstr|tryReadWideString)\b|"
    r"\(\s*\w+\s*-\s*1\s*\)\s*\*\s*2\b|"
    r"\b\w+\s*\*\s*2\s*[<>]=?\s*(?:\w+\.)?(?:remaining|length)\b"
)
RE_NUL_CHECK = re.compile(
    r"\[[^\]]*-\s*1\]\s*[!=]=\s*0[^;]*\[[^\]]*-\s*2\]\s*[!=]=\s*0|"
    r"\[[^\]]*-\s*2\]\s*[!=]=\s*0[^;]*\[[^\]]*-\s*1\]\s*[!=]=\s*0|"
    r"\b(?:getShort|u16|readU16\w*)\s*\([^;\n]*\)\s*[!=]=\s*0\b"
)
RE_SILENT_EMPTY_RETURN = re.compile(r'\breturn\s+""\s*;')
RE_BB_CREATE = re.compile(r"\b(?:java\.nio\.)?ByteBuffer\.(wrap|allocate)\s*\(")
RE_BB_LE_ORDER = re.compile(r"\.order\s*\(\s*(?:java\.nio\.)?ByteOrder\.LITTLE_ENDIAN\s*\)")
RE_BB_BE_ORDER = re.compile(r"\.order\s*\(\s*(?:java\.nio\.)?ByteOrder\.BIG_ENDIAN\s*\)")
RE_BB_NUMERIC_OP = re.compile(r"\.(?:get|put)(Short|Int|Long|Float|Double|Char)\s*\(")
RE_BB_VAR_DECL = re.compile(r"(?:(?:final\s+)?(?:(?:java\.nio\.)?ByteBuffer|var)\s+)?(\w+)\s*=")
RE_BB_CHARSET_EXCLUSION = re.compile(
    r"\.newDecoder\s*\(\s*\)\s*\.decode\s*\(|CharsetDecoder|StandardCharsets\."
)
RE_BB_HASH_EXCLUSION = re.compile(
    r"\bdigest\.update\s*\(|MessageDigest|CRC32|Checksum|\bMac\."
)
RE_BOM_CONSTANTS = re.compile(r"0x(?:fffe0000|0000feff|feff|fffe)\b", re.IGNORECASE)


def _strip_line_comments(line: str, in_block: bool) -> tuple[str, bool]:
    out: list[str] = []
    i, n, in_str = 0, len(line), False
    while i < n:
        ch, nxt = line[i], (line[i + 1] if i + 1 < n else "")
        if in_block:
            if ch == "*" and nxt == "/":
                in_block, i = False, i + 2
                continue
            i += 1
            continue
        if in_str:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            in_str = ch != '"'
            i += 1
            continue
        if ch == "/" and nxt == "/":
            break
        if ch == "/" and nxt == "*":
            in_block, i = True, i + 2
            continue
        in_str = ch == '"'
        out.append(ch)
        i += 1
    return "".join(out), in_block


def _strip_comments_preserve_lines(source: str) -> list[str]:
    result: list[str] = []
    in_block = False
    for line in source.splitlines():
        cleaned, in_block = _strip_line_comments(line, in_block)
        result.append(cleaned)
    return result


def _extract_methods(lines: list[str]) -> list[tuple[str, str, int, int, str]]:
    """Extract (return_type, method_name, start_line, end_line, body_text) tuples."""
    methods: list[tuple[str, str, int, int, str]] = []
    idx, total = 0, len(lines)
    while idx < total:
        match = RE_METHOD_SIG.match(lines[idx])
        if not match or match.group(2) in {"if", "for", "while", "switch", "catch", "try"}:
            idx += 1
            continue
        depth, end_idx = 0, idx
        for cur in range(idx, total):
            depth += lines[cur].count("{") - lines[cur].count("}")
            end_idx = cur
            if depth <= 0:
                break
        body = "\n".join(lines[idx : end_idx + 1])
        methods.append((match.group(1), match.group(2), idx + 1, end_idx + 1, body))
        idx = end_idx + 1
    return methods


def _collect_case_body(lines: list[str], start_idx: int, op: str, tail: str) -> str:
    if op == "->":
        if ";" not in tail and "{" not in tail and start_idx + 1 < len(lines):
            return f"{tail} {lines[start_idx + 1]}"
        return tail
    chunks = [tail]
    for cur in range(start_idx + 1, min(start_idx + 8, len(lines))):
        line = lines[cur]
        if (RE_CASE_LINE.match(line) or "default" in line) and re.search(
            r"\b(?:return|break|throw)\b", " ".join(chunks)
        ):
            break
        chunks.append(line)
        if re.search(r"\b(?:return|break|throw)\b", line):
            break
    return " ".join(chunks)


def scan_signedness_rules(
    rel_path: str,
    raw_lines: list[str],
    clean_lines: list[str],
    schema_impact: SchemaSignedImpact,
) -> list[AuditFinding]:
    """Rule 1: Detect i8/i16/i32 decoded via unsigned primitives without sign extension."""
    findings: list[AuditFinding] = []
    for idx, line in enumerate(clean_lines):
        match = RE_CASE_LINE.match(line)
        if not match:
            continue
        labels = RE_QUOTED_TYPE.findall(match.group(1))
        signed_labels = [lbl for lbl in labels if lbl in SIGNED_SPECS]
        if not signed_labels:
            continue
        arm_body = _collect_case_body(clean_lines, idx, match.group(2), match.group(3))
        if RE_WRITE_OP.search(arm_body):
            continue
        for signed_type in signed_labels:
            spec = SIGNED_SPECS[signed_type]
            if not spec["unsigned_read"].search(arm_body):
                continue
            merged_unsigned = f"u{signed_type[1:]}" in labels
            if spec["cast_pattern"].search(arm_body) and not merged_unsigned:
                continue
            findings.append(
                build_signedness_finding(
                    rel_path, idx + 1, raw_lines[idx].strip(), signed_type, merged_unsigned, schema_impact
                )
            )
    return findings


def scan_wstring_rules(
    rel_path: str,
    raw_lines: list[str],
    clean_lines: list[str],
    call_site_counts: dict[str, int],
) -> list[AuditFinding]:
    """Rule 2: Detect UTF-16LE wire decoders missing NUL check or silently returning ''."""
    findings: list[AuditFinding] = []
    class_name = Path(rel_path).stem

    for _ret_type, method_name, start_line, end_line, body in _extract_methods(clean_lines):
        if not RE_UTF16LE_DECODE.search(body) or not RE_WIRE_WSTRING_SIGNAL.search(body):
            continue
        has_nul = bool(RE_NUL_CHECK.search(body))
        has_empty = bool(RE_SILENT_EMPTY_RETURN.search(body))
        if has_nul and not has_empty:
            continue
        symbol = f"{class_name}.{method_name}"
        call_count = call_site_counts.get(symbol)
        if call_count is None and symbol == "P12WireDecoders.tryReadWideStringAt":
            call_count = call_site_counts.get("P12WireDecoders.tryReadWideString*", 0)
        snippet = raw_lines[start_line - 1].strip()
        if not has_nul:
            findings.append(
                build_wstring_finding(
                    rel_path, start_line, end_line, symbol, snippet, "MISSING_NUL_TERMINATOR_CHECK", call_count
                )
            )
        if has_empty:
            findings.append(
                build_wstring_finding(
                    rel_path, start_line, end_line, symbol, snippet, "SILENT_EMPTY_STRING_ON_ERROR", call_count
                )
            )
    return findings


def _collect_statement(lines: list[str], start_idx: int) -> tuple[str, int]:
    if ";" in lines[start_idx]:
        return lines[start_idx], start_idx
    parts, end_idx = [lines[start_idx]], start_idx
    for cur in range(start_idx + 1, min(start_idx + 8, len(lines))):
        parts.append(lines[cur])
        end_idx = cur
        if ";" in lines[cur] or "{" in lines[cur]:
            break
    return " ".join(parts), end_idx


def _find_enclosing_method(
    methods: list[tuple[str, str, int, int, str]], line_no: int
) -> tuple[str, str, int, int, str] | None:
    for method in methods:
        if method[2] <= line_no <= method[3]:
            return method
    return None


def _resolve_buffer_numeric_op(stmt: str, method_body: str) -> str | None:
    direct = RE_BB_NUMERIC_OP.search(stmt)
    if direct:
        return direct.group(1)
    var_match = RE_BB_VAR_DECL.search(stmt.split("ByteBuffer.")[0])
    if not var_match:
        return None
    var_name = re.escape(var_match.group(1))
    if re.search(rf"\b{var_name}\s*\.order\s*\(\s*(?:java\.nio\.)?ByteOrder\.LITTLE_ENDIAN", method_body):
        return None
    if re.search(rf"\.decode\s*\(\s*{var_name}\b", method_body):
        return None
    var_op = re.search(
        rf"\b{var_name}\s*\.(?:get|put)(Short|Int|Long|Float|Double|Char)\s*\(",
        method_body,
    )
    return var_op.group(1) if var_op else None


def scan_endianness_rules(
    rel_path: str,
    raw_lines: list[str],
    clean_lines: list[str],
) -> list[AuditFinding]:
    """Rule 3: Detect ByteBuffer.wrap/allocate numeric reads/writes missing LITTLE_ENDIAN."""
    findings: list[AuditFinding] = []
    methods = _extract_methods(clean_lines)

    for idx, line in enumerate(clean_lines):
        if not RE_BB_CREATE.search(line):
            continue
        stmt, stmt_end = _collect_statement(clean_lines, idx)
        if RE_BB_CHARSET_EXCLUSION.search(stmt) or RE_BB_HASH_EXCLUSION.search(stmt):
            continue
        if RE_BB_LE_ORDER.search(stmt):
            continue
        method = _find_enclosing_method(methods, idx + 1)
        method_body = method[4] if method else ""
        if (method and method[0] == "Charset" and RE_BOM_CONSTANTS.search(method_body)) or (
            RE_BB_HASH_EXCLUSION.search(method_body) and ".array()" in stmt
        ):
            continue
        op_kind = _resolve_buffer_numeric_op(stmt, method_body)
        if not op_kind:
            continue
        method_name = method[1] if method else "<field>"
        findings.append(
            build_endianness_finding(
                rel_path,
                idx + 1,
                stmt_end + 1,
                f"{Path(rel_path).stem}.{method_name}",
                raw_lines[idx].strip(),
                op_kind,
                bool(RE_BB_BE_ORDER.search(stmt)),
            )
        )
    return findings


def count_wstring_call_sites(java_files: list[Path]) -> dict[str, int]:
    """Count call sites of `P12WireDecoders.tryReadWideString*` across Java sources."""
    counts: dict[str, int] = {"P12WireDecoders.tryReadWideString*": 0}
    re_qualified = re.compile(r"\bP12WireDecoders\.tryReadWideString(?:At)?\s*\(")
    re_static_import = re.compile(
        r"^\s*import\s+static\s+org\.jfzr\.feature\.P12WireDecoders\.tryReadWideString",
        re.MULTILINE,
    )
    re_bare = re.compile(r"\btryReadWideString(?:At)?\s*\(")

    for path in java_files:
        if path.name == "P12WireDecoders.java":
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        has_static = bool(re_static_import.search(text))
        for line in text.splitlines():
            stripped = line.strip()
            if stripped.startswith("import ") or stripped.startswith("//"):
                continue
            hits = len(re_qualified.findall(line))
            if hits:
                counts["P12WireDecoders.tryReadWideString*"] += hits
            elif has_static:
                counts["P12WireDecoders.tryReadWideString*"] += len(re_bare.findall(line))
    return counts


def audit_java_source(
    rel_path: str,
    source_text: str,
    schema_impact: SchemaSignedImpact | None = None,
    call_site_counts: dict[str, int] | None = None,
) -> list[AuditFinding]:
    """Run all three wire-contract audit rules against a single Java source file."""
    impact = schema_impact or SchemaSignedImpact()
    calls = call_site_counts or {}
    raw_lines = source_text.splitlines()
    clean_lines = _strip_comments_preserve_lines(source_text)

    findings: list[AuditFinding] = []
    findings.extend(scan_signedness_rules(rel_path, raw_lines, clean_lines, impact))
    findings.extend(scan_wstring_rules(rel_path, raw_lines, clean_lines, calls))
    findings.extend(scan_endianness_rules(rel_path, raw_lines, clean_lines))
    return findings
