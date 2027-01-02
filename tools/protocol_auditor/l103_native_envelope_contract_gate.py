# 【模块职责】扫描所有构造 NativeWireCodec.Wire 或调用 NativeRequestEnvelope.payload 的 Java 类，阻断硬编码魔数剥离与盲截断 3 字节尾帧回归（L103）。
# 【上游入口与下游输出】只读扫描 server-source/src/main/java 与 opcodes.csv，输出 JSON/Markdown 审计报告、0xB566 与 21 条公会指令最小复现帧及 CI 退出码。
# 【线程模型与不变量】单线程纯标准库只读扫描，豁免 NativeRequestEnvelope.java 自身实现；检出 P0 契约违例返回退出码 2。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改规则或复现载荷后运行 python3 -m unittest -v tools/protocol_auditor/test_l103_native_envelope_contract_gate.py。

from __future__ import annotations

import argparse
import json
import re
import struct
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

FRAME_HEADER_LEN = 6
NETSTREAM_HASH = 0x55E0
TRAILER_BYTES = 3
EXIT_OK = 0
EXIT_VIOLATION = 2

RULE_HARDCODED_MAGIC = "HARDCODED_ENVELOPE_MAGIC_STRIP"
RULE_BLIND_STRIP = "BLIND_TRAILER_STRIP_WITHOUT_CRC"

EXEMPT_FILENAMES = frozenset({"NativeRequestEnvelope.java"})
EMPTY_PAYLOAD_GUILD_OPCODES = frozenset({0xA605, 0x51D3})
OP_DYE_AVATAR = 0xB566

_COMMENT_OR_LITERAL_RE = re.compile(
    r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*.*?\*/', re.S
)
_WIRE_CTOR_RE = re.compile(r"\bnew\s+NativeWireCodec\.Wire\s*\(")
_ENVELOPE_CALL_RE = re.compile(r"\bNativeRequestEnvelope\.payload\s*\(")
_METHOD_NAME_RE = re.compile(r"\b([A-Za-z_][A-Za-z0-9_]*)\s*\([^()]*\)\s*(?:throws\b[^{]*)?$")
_HEX_AA_RE = re.compile(r"\b0[xX][aA]{2}\b")
_HEX_55_RE = re.compile(r"\b0[xX]55\b")
_STRIP_3_RE = re.compile(
    r"(?:\bArrays\.copyOf(?:Range)?\s*\([^;]*-\s*3\b"
    r"|\bMath\.max\s*\(\s*0\s*,[^)]*-\s*3\b"
    r"|\b(?:length|len)\s*-\s*3\b)"
)
_BLIND_COPY_RE = re.compile(
    r"(?:\bArrays\.copyOf\s*\([^;]*,\s*(?:Math\.max\s*\(\s*0\s*,[^)]*-\s*3\s*\)|[^,)]+\.length\s*-\s*3)\s*\)"
    r"|\bArrays\.copyOfRange\s*\([^;]*,\s*0\s*,\s*(?:Math\.max\s*\(\s*0\s*,[^)]*-\s*3\s*\)|[^,)]+\.length\s*-\s*3)\s*\)"
    r"|\bMath\.max\s*\(\s*0\s*,\s*[A-Za-z0-9_.]+\.length\s*-\s*3\s*\))"
)
_LOCAL_CRC_RE = re.compile(r"\b(?:validChecksum|checksumTable|verifyNativeTrailer)\s*\(")
_GUILD_REQUESTS_RE = re.compile(r"\bREQUESTS\s*=\s*Set\.of\s*\(([^)]+)\)", re.S)


@dataclass(frozen=True)
class JavaMethod:
    name: str
    signature: str
    start_line: int
    end_line: int
    body: str


@dataclass(frozen=True)
class Violation:
    rule_id: str
    severity: str
    file: str
    class_name: str
    method: str
    line: int
    end_line: int
    evidence: str
    detail: str


def _build_crc16_table() -> tuple[int, ...]:
    table: list[int] = []
    for i in range(256):
        val = i << 8
        for _ in range(8):
            xor_mask = 0x8005 if (val & 0x8000) else 0
            val = ((val << 1) ^ xor_mask) & 0xFFFF
        table.append(val)
    return tuple(table)


_CRC16_TABLE = _build_crc16_table()


def crc16_native_envelope(opcode: int, payload: bytes, seq: int) -> int:
    """Replicate org.jfzr.protocol.NativeRequestEnvelope.validChecksum CRC-16."""
    body_len = len(payload) + TRAILER_BYTES
    total_len = FRAME_HEADER_LEN + body_len
    header = struct.pack("<HHH", total_len, NETSTREAM_HASH, opcode & 0xFFFF)
    val = 0
    for byte in header + payload + bytes([seq & 0xFF]):
        val = ((val << 8) & 0xFFFF) ^ _CRC16_TABLE[(val >> 8) ^ byte]
    return val


def verify_native_envelope_crc16(opcode: int, body: bytes) -> bool:
    """Verify a 3-byte native envelope trailer [seq, crc_hi, crc_lo]."""
    if len(body) < TRAILER_BYTES:
        return False
    expected = crc16_native_envelope(opcode, body[:-TRAILER_BYTES], body[-TRAILER_BYTES])
    received = (body[-2] << 8) | body[-1]
    return expected == received


def wrap_crc16_frame(opcode: int, payload: bytes, seq: int = 0x07) -> dict[str, Any]:
    """Wrap payload with a genuine 3-byte CRC-16 trailer and 6-byte FrameCodec header."""
    chosen_seq = seq & 0xFF
    crc = crc16_native_envelope(opcode, payload, chosen_seq)
    if crc == 0xAA55:
        chosen_seq = (chosen_seq + 1) & 0xFF
        crc = crc16_native_envelope(opcode, payload, chosen_seq)
    trailer = bytes([chosen_seq, (crc >> 8) & 0xFF, crc & 0xFF])
    body = payload + trailer
    frame = struct.pack("<HHH", FRAME_HEADER_LEN + len(body), NETSTREAM_HASH, opcode & 0xFFFF) + body
    return {
        "opcode": opcode,
        "opcode_hex": f"0x{opcode:04X}",
        "seq": chosen_seq,
        "crc16_hex": f"0x{crc:04X}",
        "is_legacy_aa55": crc == 0xAA55,
        "payload_length": len(payload),
        "body_length": len(body),
        "frame_length": len(frame),
        "body_hex": body.hex(),
        "frame_hex": frame.hex(),
        "frame_spaced": " ".join(f"{b:02X}" for b in frame),
    }


def _hash16_field(name: str) -> int:
    acc = 0
    for ch in name:
        acc = (ord(ch) % 31 + acc * 31) % 64000000
    return acc & 0xFFFF


def build_minimal_dye_payload(first_color: int = 101, second_color: int = 102) -> bytes:
    """Build minimal valid 0xB566 DyeAvatar native wire payload matching PlayerEquipInfoBuilder.dyes."""
    return b"".join([
        struct.pack("<HHI", _hash16_field("DyeAvatarInfos"), 14652, 1),
        struct.pack(
            "<HHII",
            _hash16_field("item_0"),
            _hash16_field("7ce804c3ad055c82c36ff80e34bab0c5"),
            1,
            1,
        ),
        struct.pack("<HHI", _hash16_field("DyeChannelInfos"), 52878, 2),
        struct.pack("<IIII", 1, first_color, 2, second_color),
    ])


def build_truncated_frame(opcode: int, body: bytes = b"\xDE\xAD") -> dict[str, Any]:
    """Build a malformed <3-byte truncated body frame that bypasses GuildCodec.request."""
    frame = struct.pack("<HHH", FRAME_HEADER_LEN + len(body), NETSTREAM_HASH, opcode & 0xFFFF) + body
    return {
        "opcode": opcode,
        "opcode_hex": f"0x{opcode:04X}",
        "body_length": len(body),
        "frame_length": len(frame),
        "body_hex": body.hex(),
        "frame_hex": frame.hex(),
        "frame_spaced": " ".join(f"{b:02X}" for b in frame),
    }


def strip_java_comments_preserve_lines(source: str) -> str:
    """Strip Java // and /* */ comments while keeping line numbers and literals intact."""
    def _replace(match: re.Match[str]) -> str:
        token = match.group(0)
        if token.startswith(('"', "'")):
            return token
        return "".join("\n" if ch == "\n" else " " for ch in token)

    return _COMMENT_OR_LITERAL_RE.sub(_replace, source)


def _advance_literal(code: str, idx: int) -> int:
    quote = code[idx]
    idx += 1
    while idx < len(code):
        if code[idx] == "\\":
            idx += 2
            continue
        if code[idx] == quote:
            return idx + 1
        idx += 1
    return idx


def _parse_method_header(code: str, brace_idx: int) -> tuple[str, str, int] | None:
    cursor = brace_idx - 1
    while cursor >= 0 and code[cursor] not in "{};":
        cursor -= 1
    header = code[cursor + 1 : brace_idx].strip()
    if not header or re.search(r"\b(?:class|interface|enum|record)\b", header):
        return None
    match = _METHOD_NAME_RE.search(header)
    if not match:
        return None
    name = match.group(1)
    if name in {"if", "for", "while", "switch", "catch", "try", "synchronized"}:
        return None
    start_line = code.count("\n", 0, cursor + 1 + len(code[cursor + 1 : brace_idx]) - len(code[cursor + 1 : brace_idx].lstrip())) + 1
    sig = " ".join(header.split())
    return name, sig, start_line


def extract_java_methods(code: str) -> list[JavaMethod]:
    """Extract top-level class method bodies with exact 1-based line numbers."""
    methods: list[JavaMethod] = []
    depth = 0
    idx = 0
    method_meta: tuple[str, str, int, int] | None = None
    while idx < len(code):
        ch = code[idx]
        if ch in ('"', "'"):
            idx = _advance_literal(code, idx)
            continue
        if ch == "{":
            parsed = _parse_method_header(code, idx) if depth == 1 else None
            if parsed is not None:
                method_meta = (parsed[0], parsed[1], parsed[2], idx)
            depth += 1
            idx += 1
            continue
        if ch == "}":
            depth = max(0, depth - 1)
            if depth == 1 and method_meta is not None:
                name, sig, start_line, open_idx = method_meta
                end_line = code.count("\n", 0, idx) + 1
                methods.append(JavaMethod(name, sig, start_line, end_line, code[open_idx : idx + 1]))
                method_meta = None
        idx += 1
    return methods


def _find_first_evidence_line(raw_lines: list[str], start: int, end: int, pattern: re.Pattern[str]) -> tuple[int, str]:
    for lineno in range(start, min(end, len(raw_lines)) + 1):
        line_text = raw_lines[lineno - 1].strip()
        if pattern.search(line_text):
            return lineno, line_text
    fallback = raw_lines[start - 1].strip() if 1 <= start <= len(raw_lines) else ""
    return start, fallback


def _make_violation(
    rule_id: str, rel_path: str, class_name: str, method: JavaMethod, line: int, snippet: str, detail: str
) -> Violation:
    return Violation(rule_id, "P0", rel_path, class_name, method.name, line, method.end_line, snippet, detail)


def _inspect_method(
    method: JavaMethod, raw_lines: list[str], rel_path: str, class_name: str
) -> Violation | None:
    if _ENVELOPE_CALL_RE.search(method.body):
        return None
    has_magic = bool(_HEX_AA_RE.search(method.body) and _HEX_55_RE.search(method.body))
    if has_magic and _STRIP_3_RE.search(method.body):
        lineno, snippet = _find_first_evidence_line(raw_lines, method.start_line, method.end_line, _HEX_AA_RE)
        return _make_violation(
            RULE_HARDCODED_MAGIC, rel_path, class_name, method, lineno, snippet,
            "硬编码检测末尾 0xAA/0x55 魔数条件截去 3 字节尾帧，拒绝 65535/65536 合法 CRC-16 帧。",
        )
    if _BLIND_COPY_RE.search(method.body) and not _LOCAL_CRC_RE.search(method.body):
        lineno, snippet = _find_first_evidence_line(raw_lines, method.start_line, method.end_line, _STRIP_3_RE)
        return _make_violation(
            RULE_BLIND_STRIP, rel_path, class_name, method, lineno, snippet,
            "未调用 NativeRequestEnvelope.payload 校验 CRC-16 即盲截 3 字节，允许伪造尾帧与 <3 字节截断包。",
        )
    return None


def audit_java_file(path: Path, rel_path: str) -> tuple[bool, list[Violation], dict[str, Any]]:
    """Scan a single Java file if it uses NativeWireCodec.Wire or NativeRequestEnvelope.payload."""
    raw = path.read_text(encoding="utf-8", errors="replace")
    code = strip_java_comments_preserve_lines(raw)
    uses_wire = bool(_WIRE_CTOR_RE.search(code))
    uses_envelope = bool(_ENVELOPE_CALL_RE.search(code))
    is_exempt = path.name in EXEMPT_FILENAMES
    if not uses_wire and not uses_envelope and not is_exempt:
        return False, [], {}

    meta = {
        "file": rel_path,
        "class_name": path.stem,
        "uses_wire": uses_wire,
        "uses_envelope": uses_envelope,
        "exempt": is_exempt,
    }
    if is_exempt:
        return True, [], meta

    raw_lines = raw.splitlines()
    violations: list[Violation] = []
    for method in extract_java_methods(code):
        found = _inspect_method(method, raw_lines, rel_path, path.stem)
        if found is not None:
            violations.append(found)
    return True, violations, meta


def find_unwired_expansion_handlers(java_root: Path) -> list[dict[str, Any]]:
    """Detect expansion classes calling NativeRequestEnvelope.payload that have zero production callers."""
    all_code: dict[str, str] = {}
    for java_path in sorted(java_root.rglob("*.java")):
        rel = java_path.relative_to(java_root).as_posix()
        all_code[rel] = strip_java_comments_preserve_lines(
            java_path.read_text(encoding="utf-8", errors="replace")
        )

    unwired: list[dict[str, Any]] = []
    for rel, code in sorted(all_code.items()):
        if "/expansion/" not in rel or not _ENVELOPE_CALL_RE.search(code):
            continue
        cls_name = Path(rel).stem
        ref_pat = re.compile(rf"\b{re.escape(cls_name)}\b")
        callers = [
            other
            for other, other_code in all_code.items()
            if other != rel and cls_name in other_code and ref_pat.search(other_code)
        ]
        if not callers:
            unwired.append({
                "class_name": cls_name,
                "file": rel,
                "caller_count": 0,
                "status": "UNWIRED_EXPANSION_HANDLER",
            })
    return unwired


def load_opcode_names(csv_path: Path) -> dict[int, str]:
    """Load opcode -> fullname map from opcodes.csv if present."""
    mapping: dict[int, str] = {}
    if not csv_path.is_file():
        return mapping
    for line in csv_path.read_text(encoding="utf-8", errors="replace").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split(",")
        if len(parts) >= 2:
            mapping[int(parts[0].strip(), 16)] = parts[1].strip()
    return mapping


def parse_guild_request_opcodes(guild_codec_path: Path) -> list[int]:
    """Extract GuildCodec.REQUESTS opcodes from GuildCodec.java."""
    if not guild_codec_path.is_file():
        return []
    code = strip_java_comments_preserve_lines(guild_codec_path.read_text(encoding="utf-8", errors="replace"))
    match = _GUILD_REQUESTS_RE.search(code)
    if not match:
        return []
    return [int(tok, 0) for tok in re.findall(r"0[xX][0-9A-Fa-f]+|\d+", match.group(1))]


def build_reproduction_suite(repo_root: Path) -> dict[str, Any]:
    """Build minimal reproduction frames for 0xB566 and all 21 GuildCodec C2S opcodes."""
    opcode_names = load_opcode_names(repo_root / "server-source/src/main/resources/opcodes.csv")
    guild_ops = parse_guild_request_opcodes(
        repo_root / "server-source/src/main/java/org/jfzr/protocol/GuildCodec.java"
    )
    dye_frame = wrap_crc16_frame(OP_DYE_AVATAR, build_minimal_dye_payload(), seq=0x07)
    dye_frame["fullname"] = opcode_names.get(OP_DYE_AVATAR, "Apple::Protocol::ToServer::ItemTransformSystem::DyeAvatar")
    dye_frame["expected_legacy_behavior"] = "PlayerEquipInfoBuilder.dyes fails with Unread bytes because CRC != 0xAA55"
    dye_frame["expected_envelope_behavior"] = "NativeRequestEnvelope.payload accepts and strips 3-byte trailer"

    guild_frames: list[dict[str, Any]] = []
    for op in sorted(guild_ops):
        trunc = build_truncated_frame(op, b"\xDE\xAD")
        trunc["fullname"] = opcode_names.get(op, f"GuildRequest_0x{op:04X}")
        trunc["empty_payload_command"] = op in EMPTY_PAYLOAD_GUILD_OPCODES
        trunc["defect_mode"] = (
            "silently_accepts_truncated_2byte_body"
            if op in EMPTY_PAYLOAD_GUILD_OPCODES
            else "bypasses_crc16_via_math_max_len_minus_3"
        )
        guild_frames.append(trunc)

    a605_frame = next((f for f in guild_frames if f["opcode"] == 0xA605), build_truncated_frame(0xA605))
    return {
        "dye_avatar_0xB566": dye_frame,
        "guild_truncated_0xA605": a605_frame,
        "guild_c2s_21_opcodes": guild_frames,
    }


def run_audit(repo_root: Path) -> dict[str, Any]:
    """Execute full L103 native envelope contract audit against a repository root."""
    java_root = repo_root / "server-source/src/main/java"
    scanned_files: list[dict[str, Any]] = []
    exempt_files: list[str] = []
    violations: list[Violation] = []

    for java_path in sorted(java_root.rglob("*.java")):
        rel = java_path.relative_to(java_root).as_posix()
        matched, file_violations, meta = audit_java_file(java_path, rel)
        if not matched:
            continue
        scanned_files.append(meta)
        if meta["exempt"]:
            exempt_files.append(rel)
        violations.extend(file_violations)

    unwired = find_unwired_expansion_handlers(java_root)
    repro = build_reproduction_suite(repo_root)
    rule_counts = {
        RULE_HARDCODED_MAGIC: sum(1 for v in violations if v.rule_id == RULE_HARDCODED_MAGIC),
        RULE_BLIND_STRIP: sum(1 for v in violations if v.rule_id == RULE_BLIND_STRIP),
    }
    return {
        "gate": "L103_NATIVE_ENVELOPE_CONTRACT_GATE",
        "repo_root": str(repo_root),
        "summary": {
            "scanned_file_count": len(scanned_files),
            "exempt_file_count": len(exempt_files),
            "violation_count": len(violations),
            "rule_counts": rule_counts,
            "unwired_expansion_count": len(unwired),
            "guild_repro_count": len(repro["guild_c2s_21_opcodes"]),
            "gate_passed": len(violations) == 0,
        },
        "exempt_files": exempt_files,
        "scanned_files": scanned_files,
        "violations": [asdict(v) for v in violations],
        "unwired_expansion_handlers": unwired,
        "reproduction_frames": repro,
    }


def render_markdown_report(report: dict[str, Any]) -> str:
    """Render Simplified Chinese Markdown audit report."""
    summary = report["summary"]
    status_text = "PASS" if summary["gate_passed"] else "FAIL (检测到 P0 原生信封契约违例)"
    lines = [
        "# L103 原生请求 3 字节 CRC-16 信封剥离契约审计报告",
        "",
        f"- **门禁状态**: {status_text}",
        f"- **扫描 Java 文件数**: {summary['scanned_file_count']}（豁免 {summary['exempt_file_count']} 个：{', '.join(report['exempt_files']) or '无'}）",
        f"- **P0 违例总数**: {summary['violation_count']}（`{RULE_HARDCODED_MAGIC}`={summary['rule_counts'][RULE_HARDCODED_MAGIC]}，`{RULE_BLIND_STRIP}`={summary['rule_counts'][RULE_BLIND_STRIP]}）",
        f"- **零调用方未接线扩展类**: {summary['unwired_expansion_count']}",
        "",
        "## 1. P0 信封契约违例清单",
        "",
        "| 规则 ID | 文件 | 方法 | 行号 | 证据片段 |",
        "| --- | --- | --- | --- | --- |",
    ]
    for v in report["violations"]:
        snippet = v["evidence"].replace("|", "\\|")
        lines.append(f"| `{v['rule_id']}` | `{v['file']}` | `{v['class_name']}.{v['method']}` | L{v['line']} | `{snippet}` |")
    if not report["violations"]:
        lines.append("| (无) | - | - | - | - |")

    lines.extend(["", "## 2. 零调用方未接线扩展类（含 NativeRequestEnvelope）", ""])
    for item in report["unwired_expansion_handlers"]:
        lines.append(f"- `{item['class_name']}` (`{item['file']}`): 生产源码调用方 = 0")
    if not report["unwired_expansion_handlers"]:
        lines.append("- 无未接线扩展类")

    dye = report["reproduction_frames"]["dye_avatar_0xB566"]
    a605 = report["reproduction_frames"]["guild_truncated_0xA605"]
    lines.extend([
        "",
        "## 3. 最小复现载荷",
        "",
        f"- **0xB566 (`DyeAvatar`) 合法非 `0xAA55` CRC-16 帧**（CRC=`{dye['crc16_hex']}`, seq=`0x{dye['seq']:02X}`, len={dye['frame_length']}B）：`{dye['frame_spaced']}`",
        f"- **0xA605 (`RequestMyGuildInfo`) 2 字节截断畸形帧**（body={a605['body_length']}B, len={a605['frame_length']}B）：`{a605['frame_spaced']}`",
        f"- **21 条公会 C2S 指令截断复现帧总数**: {len(report['reproduction_frames']['guild_c2s_21_opcodes'])}",
    ])
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L103 native 3-byte CRC-16 envelope contract gate.")
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Repository root containing server-source/src/main/java.",
    )
    parser.add_argument("--json-out", type=Path, default=None, help="Optional JSON report output path.")
    parser.add_argument("--md-out", type=Path, default=None, help="Optional Markdown report output path.")
    parser.add_argument(
        "--report-only",
        action="store_true",
        help="Always exit 0 after emitting report (for non-blocking inspection).",
    )
    args = parser.parse_args(argv)

    report = run_audit(args.repo_root.resolve())
    md_text = render_markdown_report(report)
    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.md_out is not None:
        args.md_out.parent.mkdir(parents=True, exist_ok=True)
        args.md_out.write_text(md_text, encoding="utf-8")

    summary = report["summary"]
    print(
        f"[L103-envelope-gate] scanned={summary['scanned_file_count']} "
        f"violations={summary['violation_count']} "
        f"unwired_expansions={summary['unwired_expansion_count']} "
        f"guild_repros={summary['guild_repro_count']}"
    )
    if not summary["gate_passed"] and not args.report_only:
        return EXIT_VIOLATION
    return EXIT_OK


if __name__ == "__main__":
    sys.exit(main())
