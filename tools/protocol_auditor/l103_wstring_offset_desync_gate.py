# 【模块职责】L103 角色管理与传送门 UTF-16LE 清洗偏移错位专项静态审计门禁与复现载荷生成器。
# 【上游入口与下游输出】只读扫描 server-source/src/main/java/org/jfzr 非测试源码，输出 JSON/Markdown 报告与方法指纹基线。
# 【线程模型与不变量】纯 Python 标准库单线程静态分析，不修改任何 Java 源码或业务测试；排除显式校验末尾双零字节的合规宽串解码器。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改规则或载荷模板后运行 python3 -m unittest -v tools/protocol_auditor/test_l103_wstring_offset_desync_gate.py。

from __future__ import annotations

import argparse
import json
import re
import struct
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Sequence

FRAME_HEADER_LEN = 6
NETSTREAM_HASH = 0x55E0
EXIT_OK = 0
EXIT_GATE_BLOCKED = 2

RULE_REPLACE_NUL_DESYNC = "WSTRING_REPLACE_NUL_OFFSET_DESYNC"
RULE_UNVERIFIED_TAIL_TRIM = "WSTRING_UNVERIFIED_TAIL_TRIM"
RULE_HEURISTIC_BRUTE_SCAN = "HEURISTIC_OFFSET_BRUTE_SCAN"

_COMMENT_OR_STRING_RE = re.compile(
    r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*.*?\*/', re.S
)
_TYPE_DECL_RE = re.compile(
    r"\b(?:class|interface|enum|record)\s+([A-Za-z_][A-Za-z0-9_]*)\b"
)
_METHOD_DECL_RE = re.compile(
    r"(?:^|\n)[ \t]*(?:(?:public|protected|private|static|final|synchronized|native|abstract|default)\s+)*"
    r"(?:<[^>{};]+>\s+)?"
    r"(?:[A-Za-z_][A-Za-z0-9_$.<>\[\],\s?]*?)\s+"
    r"([A-Za-z_][A-Za-z0-9_]*)\s*\(([^;{}]*)\)\s*(?:throws\s+[^{;]+)?\{",
    re.S,
)
_NON_METHOD_KEYWORDS = frozenset(
    {"if", "for", "while", "switch", "catch", "synchronized", "try", "else", "do", "new", "return"}
)

_UTF16_NEW_STR_RE = re.compile(
    r"new\s+String\s*\((?P<args>[^;{}]*?StandardCharsets\.UTF_16LE[^;{}]*?)\)", re.S
)
_REPLACE_NUL_RE = re.compile(
    r'\.replace\s*\(\s*"(?:\\u0000|\\0)"\s*,\s*""\s*\)', re.S
)
_OFFSET_LENGTH_DERIVE_RE = re.compile(
    r"(?:\(\s*[A-Za-z_]\w*\.length\s*\(\s*\)\s*\+\s*1\s*\)\s*\*\s*2"
    r"|\bnameSpan\s*\("
    r"|\b2\s*\+\s*\([^;]*\.length\s*\(\s*\)\s*\+\s*1\s*\)\s*\*\s*2)",
    re.S,
)
_TAIL_TRIM_LEN_RE = re.compile(
    r"(?:\(\s*[A-Za-z_]\w*\s*-\s*1\s*\)\s*\*\s*2"
    r"|[A-Za-z_]\w*\s*\*\s*2\s*-\s*2"
    r"|[A-Za-z_]\w*(?:\.length)?\s*-\s*2)$",
    re.S,
)
_FOR_OFFSET_RE = re.compile(
    r"\bfor\s*\(\s*int\s+(?P<var>[A-Za-z_]\w*)\s*=\s*0\s*;"
    r"[^;]*?(?P=var)[^;]*?;"
    r"\s*(?:\+\+\s*(?P=var)|(?P=var)\s*\+\+|(?P=var)\s*\+=\s*1)\s*\)\s*\{",
    re.S,
)
_U16_LEN_PARSE_RE = re.compile(
    r"(?:\[\s*{var}\s*\]\s*&\s*(?:0xFF|0xff|255)\s*\)?\s*\|\s*\(?\s*\(?[^;]*?\[\s*{var}\s*\+\s*1\s*\]"
    r"|\breadU16(?:LE)?\s*\([^,]+,\s*{var}\s*\))",
    re.S,
)
_PREFIXED_STRING_DECODE_RE = re.compile(
    r"new\s+String\s*\([^;]*?StandardCharsets\.(?:UTF_16LE|US_ASCII|UTF_8)", re.S
)


@dataclass(frozen=True)
class JavaMethod:
    rel_path: str
    class_name: str
    method_name: str
    start_line: int
    end_line: int
    body: str


@dataclass(frozen=True)
class AuditFinding:
    rule_id: str
    severity: str
    file: str
    class_name: str
    method_name: str
    line: int
    fingerprint: str
    message: str
    evidence: str
    offset_desync_linked: bool = False


def strip_java_comments_preserve_lines(source: str) -> str:
    """Replace // and /* */ comments with spaces while preserving newlines and string literals."""

    def _repl(match: re.Match[str]) -> str:
        token = match.group(0)
        if token.startswith('"') or token.startswith("'"):
            return token
        return "".join("\n" if ch == "\n" else " " for ch in token)

    return _COMMENT_OR_STRING_RE.sub(_repl, source)


def _find_matching_brace(text: str, open_idx: int) -> int:
    """Return index of '}' matching '{' at open_idx, ignoring string/char literals."""
    depth = 0
    i = open_idx
    n = len(text)
    while i < n:
        ch = text[i]
        if ch in ('"', "'"):
            quote = ch
            i += 1
            while i < n and text[i] != quote:
                if text[i] == "\\":
                    i += 1
                i += 1
        elif ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return n - 1


def _collect_type_spans(clean_src: str) -> list[tuple[int, int, str]]:
    """Collect (start_idx, end_idx, type_name) spans for class/interface/enum/record blocks."""
    spans: list[tuple[int, int, str]] = []
    for match in _TYPE_DECL_RE.finditer(clean_src):
        brace_idx = clean_src.find("{", match.end())
        if brace_idx < 0:
            continue
        end_idx = _find_matching_brace(clean_src, brace_idx)
        spans.append((brace_idx, end_idx, match.group(1)))
    return spans


def _enclosing_class_name(pos: int, type_spans: Sequence[tuple[int, int, str]], fallback: str) -> str:
    enclosing = [name for start, end, name in type_spans if start < pos < end]
    return ".".join(enclosing) if enclosing else fallback


def extract_java_methods(clean_src: str, rel_path: str, fallback_class: str) -> list[JavaMethod]:
    """Extract method bodies with enclosing class name and 1-based line numbers."""
    type_spans = _collect_type_spans(clean_src)
    methods: list[JavaMethod] = []
    for match in _METHOD_DECL_RE.finditer(clean_src):
        name = match.group(1)
        if name in _NON_METHOD_KEYWORDS:
            continue
        open_brace = match.end() - 1
        close_brace = _find_matching_brace(clean_src, open_brace)
        start_line = clean_src[: match.start(1)].count("\n") + 1
        end_line = clean_src[: close_brace + 1].count("\n") + 1
        cls_name = _enclosing_class_name(open_brace, type_spans, fallback_class)
        methods.append(
            JavaMethod(
                rel_path=rel_path,
                class_name=cls_name,
                method_name=name,
                start_line=start_line,
                end_line=end_line,
                body=clean_src[open_brace : close_brace + 1],
            )
        )
    return methods


def _split_top_level_args(args_str: str) -> list[str]:
    """Split comma-separated Java call arguments at nesting depth 0."""
    parts: list[str] = []
    depth = 0
    start = 0
    for idx, ch in enumerate(args_str):
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth = max(0, depth - 1)
        elif ch == "," and depth == 0:
            parts.append(args_str[start:idx].strip())
            start = idx + 1
    parts.append(args_str[start:].strip())
    return parts


def _has_trailing_nul_verification(prefix_code: str) -> bool:
    """Return True if prefix_code explicitly checks trailing 2-byte UTF-16LE NUL terminator."""
    has_minus2 = bool(re.search(r"\[[^\]\n]*-\s*2\s*\]\s*[!=]=\s*0", prefix_code))
    has_minus1 = bool(re.search(r"\[[^\]\n]*-\s*1\s*\]\s*[!=]=\s*0", prefix_code))
    if has_minus2 and has_minus1:
        return True
    has_nul_idx = bool(
        re.search(r"\[\s*([A-Za-z_]\w*)\s*\]\s*[!=]=\s*0[^;\n]*\[\s*\1\s*\+\s*1\s*\]\s*[!=]=\s*0", prefix_code)
    )
    if has_nul_idx:
        return True
    if re.search(r"\breadU16(?:LE)?\s*\([^,]+,\s*[A-Za-z_]\w*\s*\)\s*[!=]=\s*0", prefix_code):
        return True
    return False


def _is_bom_skip_decode(args: Sequence[str]) -> bool:
    """Exclude UTF-16LE file BOM skipping: new String(buf, 2, buf.length - 2, UTF_16LE)."""
    if len(args) != 4:
        return False
    buf_name = args[0].strip()
    offset_expr = args[1].strip()
    len_expr = re.sub(r"\s+", "", args[2])
    return offset_expr == "2" and len_expr == f"{buf_name}.length-2"


def _make_fingerprint(rel_path: str, class_name: str, method_name: str, rule_id: str) -> str:
    return f"{rel_path}::{class_name}.{method_name}::{rule_id}"


def _snippet(text: str, max_len: int = 140) -> str:
    compact = re.sub(r"\s+", " ", text.strip())
    return compact if len(compact) <= max_len else compact[: max_len - 3] + "..."


def _detect_replace_nul_desync(
    method: JavaMethod, class_has_offset_derive: bool
) -> list[AuditFinding]:
    """Rule 1: UTF_16LE decoding followed by .replace('\\u0000', '') without trailing NUL check."""
    findings: list[AuditFinding] = []
    if "StandardCharsets.UTF_16LE" not in method.body:
        return findings
    if not _REPLACE_NUL_RE.search(method.body):
        return findings
    for match in _UTF16_NEW_STR_RE.finditer(method.body):
        after = method.body[match.end() : match.end() + 120]
        chained = _REPLACE_NUL_RE.match(after.lstrip())
        assigned_var = re.search(r"([A-Za-z_]\w*)\s*=\s*$", method.body[: match.start()].rstrip())
        var_replaced = bool(
            assigned_var
            and re.search(
                rf"\b{re.escape(assigned_var.group(1))}\s*\.replace\s*\(\s*\"(?:\\u0000|\\0)\"\s*,\s*\"\"\s*\)",
                method.body[match.end() :],
            )
        )
        if not (chained or var_replaced):
            continue
        if _has_trailing_nul_verification(method.body[: match.start()]):
            continue
        linked = class_has_offset_derive or bool(_OFFSET_LENGTH_DERIVE_RE.search(method.body))
        line_no = method.start_line + method.body[: match.start()].count("\n")
        findings.append(
            AuditFinding(
                rule_id=RULE_REPLACE_NUL_DESYNC,
                severity="CRITICAL" if linked else "HIGH",
                file=method.rel_path,
                class_name=method.class_name,
                method_name=method.method_name,
                line=line_no,
                fingerprint=_make_fingerprint(
                    method.rel_path, method.class_name, method.method_name, RULE_REPLACE_NUL_DESYNC
                ),
                message=(
                    "UTF-16LE wide string strips NUL via .replace(\"\\u0000\", \"\") without trailing "
                    "0x0000 terminator check"
                    + ("; linked with cleaned-length byte offset derivation" if linked else "")
                ),
                evidence=_snippet(method.body[match.start() : match.end() + 45]),
                offset_desync_linked=linked,
            )
        )
        break
    return findings


def _detect_unverified_tail_trim(method: JavaMethod) -> list[AuditFinding]:
    """Rule 2: UTF_16LE (units - 1) * 2 or raw.length - 2 trim without prior trailing NUL check."""
    findings: list[AuditFinding] = []
    if "StandardCharsets.UTF_16LE" not in method.body:
        return findings
    for match in _UTF16_NEW_STR_RE.finditer(method.body):
        args = _split_top_level_args(match.group("args"))
        if len(args) != 4 or _is_bom_skip_decode(args):
            continue
        len_expr = args[2].strip()
        if not _TAIL_TRIM_LEN_RE.search(len_expr):
            continue
        prefix = method.body[: match.start()]
        if _has_trailing_nul_verification(prefix):
            continue
        line_no = method.start_line + prefix.count("\n")
        findings.append(
            AuditFinding(
                rule_id=RULE_UNVERIFIED_TAIL_TRIM,
                severity="HIGH",
                file=method.rel_path,
                class_name=method.class_name,
                method_name=method.method_name,
                line=line_no,
                fingerprint=_make_fingerprint(
                    method.rel_path, method.class_name, method.method_name, RULE_UNVERIFIED_TAIL_TRIM
                ),
                message=(
                    f"UTF-16LE tail trim ({len_expr}) executes without verifying trailing 2-byte NUL terminator"
                ),
                evidence=_snippet(match.group(0)),
            )
        )
        break
    return findings


def _detect_heuristic_brute_scan(method: JavaMethod) -> list[AuditFinding]:
    """Rule 3: Byte-by-byte offset scan loop parsing length-prefixed strings."""
    findings: list[AuditFinding] = []
    for match in _FOR_OFFSET_RE.finditer(method.body):
        var = match.group("var")
        open_idx = match.end() - 1
        close_idx = _find_matching_brace(method.body, open_idx)
        loop_body = method.body[open_idx : close_idx + 1]
        u16_pat = re.compile(_U16_LEN_PARSE_RE.pattern.format(var=re.escape(var)), re.S)
        if not u16_pat.search(loop_body):
            continue
        if not _PREFIXED_STRING_DECODE_RE.search(loop_body):
            continue
        line_no = method.start_line + method.body[: match.start()].count("\n")
        findings.append(
            AuditFinding(
                rule_id=RULE_HEURISTIC_BRUTE_SCAN,
                severity="HIGH",
                file=method.rel_path,
                class_name=method.class_name,
                method_name=method.method_name,
                line=line_no,
                fingerprint=_make_fingerprint(
                    method.rel_path, method.class_name, method.method_name, RULE_HEURISTIC_BRUTE_SCAN
                ),
                message=(
                    f"Heuristic brute-force offset scan loop (int {var} = 0; ...; {var}++) "
                    "parses length-prefixed strings at arbitrary byte offsets"
                ),
                evidence=_snippet(match.group(0)),
            )
        )
        break
    return findings


def scan_java_file(java_file: Path, java_root: Path) -> list[AuditFinding]:
    """Scan a single non-test Java file for all three L103 WString desync rules."""
    raw_src = java_file.read_text(encoding="utf-8", errors="replace")
    if "StandardCharsets." not in raw_src:
        return []
    clean_src = strip_java_comments_preserve_lines(raw_src)
    rel_path = java_file.relative_to(java_root).as_posix()
    fallback_cls = java_file.stem
    class_has_offset_derive = bool(_OFFSET_LENGTH_DERIVE_RE.search(clean_src))
    findings: list[AuditFinding] = []
    for method in extract_java_methods(clean_src, rel_path, fallback_cls):
        findings.extend(_detect_replace_nul_desync(method, class_has_offset_derive))
        findings.extend(_detect_unverified_tail_trim(method))
        findings.extend(_detect_heuristic_brute_scan(method))
    return findings


def iter_non_test_java_files(java_root: Path) -> list[Path]:
    """Collect all non-test .java files under org/jfzr."""
    if not java_root.exists():
        return []
    files: list[Path] = []
    for path in sorted(java_root.rglob("*.java")):
        parts = set(path.parts)
        if "test" in parts or path.name.endswith("Test.java"):
            continue
        files.append(path)
    return files


def _build_frame(opcode: int, body: bytes) -> dict[str, Any]:
    total_len = FRAME_HEADER_LEN + len(body)
    frame = struct.pack("<HHH", total_len, NETSTREAM_HASH, opcode & 0xFFFF) + body
    return {
        "opcode": opcode,
        "opcode_hex": f"0x{opcode:04X}",
        "body_length": len(body),
        "body_hex": " ".join(f"{b:02X}" for b in body),
        "frame_length": total_len,
        "frame_hex": " ".join(f"{b:02X}" for b in frame),
    }


def _payload_entry(
    payload_id: str,
    target: str,
    rule_id: str,
    opcode: int,
    body: bytes,
    analysis: dict[str, Any],
) -> dict[str, Any]:
    return {
        "id": payload_id,
        "target": target,
        "rule_id": rule_id,
        "wire": _build_frame(opcode, body),
        "analysis": analysis,
    }


def generate_reproducible_payloads() -> list[dict[str, Any]]:
    """Generate reproducible hex payloads for 0xCC17, 0x8CAF, and 0x65D5."""
    embedded_name = "AB\u0000C\u0000"  # 5 units -> 12B wire span vs nameSpan("ABC")=10B (-2B shift)
    cc17_body = struct.pack("<H", len(embedded_name)) + embedded_name.encode("utf-16-le") + struct.pack("<II", 1, 3)

    unterminated = "Hero"  # 4 units without trailing 0x0000
    caf_body = struct.pack("<H", len(unterminated)) + unterminated.encode("utf-16-le") + b"\xDE\xAD"

    gate_no_nul = "Warp1"  # 5 units without trailing NUL -> (5 - 1) * 2 trims '1'
    d5_trim_body = struct.pack("<H", len(gate_no_nul)) + gate_no_nul.encode("utf-16-le")

    smuggled = "WarpGateA\u0000"
    d5_smuggle_body = b"\xDE\xAD\xBE\xEF\x13\x37" + struct.pack("<H", len(smuggled)) + smuggled.encode("utf-16-le") + b"\xCA\xFE"

    return [
        _payload_entry(
            "PAYLOAD_0xCC17_EMBEDDED_NUL_DESYNC",
            "PlayerManagement.readLeadingWString + nameSpan -> CharacterLifecycle.onCreatePlayer",
            RULE_REPLACE_NUL_DESYNC,
            0xCC17,
            cc17_body,
            {
                "declared_units": 5, "actual_wire_name_span_bytes": 12,
                "cleaned_name": "ABC", "computed_name_span_bytes": 10, "offset_shift_bytes": -2,
                "effect": "Subsequent parsePlayerGender/parseClassType/parseCustomizing read 2 bytes early.",
            },
        ),
        _payload_entry(
            "PAYLOAD_0x8CAF_MISSING_NUL",
            "RoleSelection.firstWString",
            RULE_REPLACE_NUL_DESYNC,
            0x8CAF,
            caf_body,
            {
                "declared_units": 4, "trailing_nul_present": False,
                "decoded_name": "Hero", "ignored_trailing_bytes": 2,
                "effect": "Accepts unterminated UTF-16LE string and silently ignores trailing wire bytes.",
            },
        ),
        _payload_entry(
            "PAYLOAD_0x65D5_UNVERIFIED_TAIL_TRIM",
            "StageSectorRouter.readGateName",
            RULE_UNVERIFIED_TAIL_TRIM,
            0x65D5,
            d5_trim_body,
            {
                "declared_units": 5, "trailing_nul_present": False,
                "trimmed_decoded_gate": "Warp", "dropped_last_char": "1",
                "effect": "(units - 1) * 2 unconditionally slices off the final valid UTF-16LE character.",
            },
        ),
        _payload_entry(
            "PAYLOAD_0x65D5_PREFIX_SMUGGLING",
            "StageSectorRouter.readGateName",
            RULE_HEURISTIC_BRUTE_SCAN,
            0x65D5,
            d5_smuggle_body,
            {
                "prefix_garbage_bytes": 6, "matched_offset": 6,
                "smuggled_gate": "WarpGateA", "trailing_garbage_bytes": 2,
                "effect": "for (int offset = 0; ...) scans past arbitrary prefix/suffix bytes to match gate.",
            },
        ),
    ]


def run_audit(
    repo_root: Path, baseline_fingerprints: Sequence[str] | None = None
) -> dict[str, Any]:
    """Run full L103 UTF-16LE offset desync audit on repo_root."""
    java_root = repo_root / "server-source" / "src" / "main" / "java" / "org" / "jfzr"
    if not java_root.exists() and (repo_root / "org" / "jfzr").exists():
        java_root = repo_root / "org" / "jfzr"

    java_files = iter_non_test_java_files(java_root)
    findings: list[AuditFinding] = []
    for java_file in java_files:
        findings.extend(scan_java_file(java_file, java_root))

    findings.sort(key=lambda f: (f.file, f.line, f.rule_id))
    by_rule = {
        RULE_REPLACE_NUL_DESYNC: 0,
        RULE_UNVERIFIED_TAIL_TRIM: 0,
        RULE_HEURISTIC_BRUTE_SCAN: 0,
    }
    for item in findings:
        by_rule[item.rule_id] = by_rule.get(item.rule_id, 0) + 1

    baseline_set = set(baseline_fingerprints or ())
    new_findings = [f for f in findings if f.fingerprint not in baseline_set]
    return {
        "gate": "L103_WSTRING_OFFSET_DESYNC_GATE",
        "java_root": str(java_root),
        "summary": {
            "scanned_files": len(java_files),
            "total_findings": len(findings),
            "by_rule": by_rule,
            "baseline_count": len(baseline_set),
            "new_findings_count": len(new_findings),
        },
        "fingerprints": sorted({f.fingerprint for f in findings}),
        "new_fingerprints": sorted({f.fingerprint for f in new_findings}),
        "findings": [asdict(f) for f in findings],
        "new_findings": [asdict(f) for f in new_findings],
        "reproducible_payloads": generate_reproducible_payloads(),
    }


def render_markdown_report(report: dict[str, Any]) -> str:
    """Render audit report as structured Markdown."""
    summary = report["summary"]
    lines = [
        "# L103 UTF-16LE WString Offset Desync Audit Report",
        "",
        "## Summary",
        f"- Scanned non-test Java files: `{summary['scanned_files']}`",
        f"- Total findings: `{summary['total_findings']}`",
        f"- `{RULE_REPLACE_NUL_DESYNC}`: `{summary['by_rule'][RULE_REPLACE_NUL_DESYNC]}`",
        f"- `{RULE_UNVERIFIED_TAIL_TRIM}`: `{summary['by_rule'][RULE_UNVERIFIED_TAIL_TRIM]}`",
        f"- `{RULE_HEURISTIC_BRUTE_SCAN}`: `{summary['by_rule'][RULE_HEURISTIC_BRUTE_SCAN]}`",
        f"- Baseline fingerprints: `{summary['baseline_count']}` | New regressions: `{summary['new_findings_count']}`",
        "",
        "## Findings",
        "| Rule | Severity | Location | Method | Fingerprint |",
        "| --- | --- | --- | --- | --- |",
    ]
    for f in report["findings"]:
        loc = f"`{f['file']}:{f['line']}`"
        method = f"`{f['class_name']}.{f['method_name']}`"
        lines.append(f"| `{f['rule_id']}` | {f['severity']} | {loc} | {method} | `{f['fingerprint']}` |")

    lines.extend(["", "## Reproducible Wire Payloads", ""])
    for payload in report["reproducible_payloads"]:
        wire = payload["wire"]
        lines.extend(
            [
                f"### {payload['id']} (`{wire['opcode_hex']}`)",
                f"- Target: `{payload['target']}`",
                f"- Rule: `{payload['rule_id']}`",
                f"- Body ({wire['body_length']}B): `{wire['body_hex']}`",
                f"- Frame ({wire['frame_length']}B): `{wire['frame_hex']}`",
                f"- Effect: {payload['analysis']['effect']}",
                "",
            ]
        )
    return "\n".join(lines)


def _load_baseline(path: Path) -> list[str]:
    data = json.loads(path.read_text(encoding="utf-8"))
    if isinstance(data, dict) and isinstance(data.get("fingerprints"), list):
        return [str(x) for x in data["fingerprints"]]
    if isinstance(data, list):
        return [str(x) for x in data]
    raise ValueError(f"Unsupported baseline format in {path}")


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L103 UTF-16LE WString offset desync audit gate.")
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Repository root directory.",
    )
    parser.add_argument("--json-out", type=Path, help="Optional path to write JSON report.")
    parser.add_argument("--md-out", type=Path, help="Optional path to write Markdown report.")
    parser.add_argument(
        "--baseline",
        type=Path,
        help="Optional baseline JSON file for method-fingerprint incremental blocking.",
    )
    parser.add_argument(
        "--write-baseline",
        type=Path,
        help="Optional path to write current findings' method fingerprints as baseline JSON.",
    )
    parser.add_argument(
        "--fail-on-findings",
        action="store_true",
        help="Exit with code 2 if any findings exist (or new findings when --baseline is used).",
    )
    args = parser.parse_args(argv)

    baseline_fps = _load_baseline(args.baseline) if args.baseline else None
    report = run_audit(args.repo_root, baseline_fingerprints=baseline_fps)

    if args.write_baseline:
        args.write_baseline.parent.mkdir(parents=True, exist_ok=True)
        args.write_baseline.write_text(
            json.dumps({"fingerprints": report["fingerprints"]}, indent=2, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )
    if args.json_out:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(
            json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )
    if args.md_out:
        args.md_out.parent.mkdir(parents=True, exist_ok=True)
        args.md_out.write_text(render_markdown_report(report) + "\n", encoding="utf-8")

    if args.baseline and report["summary"]["new_findings_count"] > 0:
        return EXIT_GATE_BLOCKED
    if args.fail_on_findings and report["summary"]["total_findings"] > 0:
        return EXIT_GATE_BLOCKED
    return EXIT_OK


if __name__ == "__main__":
    sys.exit(main())
