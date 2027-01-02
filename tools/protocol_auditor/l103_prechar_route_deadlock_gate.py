# 【模块职责】登录前 C2S 二进制路由跨层门禁冲突审计器与最小复现帧生成器（L103）。
# 【上游入口与下游输出】只读扫描 OpcodeCatalog/FeatureCommandRouter/P12WaveRouter/ActorSelectSlotService，输出 P0 JSON/Markdown 报告与复现帧。
# 【线程模型与不变量】纯只读静态分析与无状态帧编码，严禁修改任何服务端源码；白名单解析失败显式抛错而非静默通过。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改解析或门禁判定后运行 python3 -m unittest -v tools/protocol_auditor/test_l103_prechar_route_deadlock_gate.py。

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Set, Tuple

HEADER_LEN = 6
HASH_NETSTREAM = 0x55E0  # FrameCodec.HASH_NETSTREAM (21984)

REL_OPCODE_CATALOG = Path("server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java")
REL_FEATURE_ROUTER = Path("server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java")
REL_P12_ROUTER = Path("server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java")
REL_SELECT_SLOT_SVC = Path("server-source/src/main/java/org/jfzr/feature/ActorSelectSlotService.java")
REL_P12_SCHEMAS = Path("server-source/src/main/resources/p12_wire_schemas.tsv")

_COMMENT_OR_STR_RE = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*.*?\*/', re.S)
_CONST_INT_RE = re.compile(
    r"\b(?:(?:public|private|protected)\s+)?(?:static\s+final|final\s+static)"
    r"\s+int\s+([A-Za-z_]\w*)\s*=\s*(0[xX][0-9A-Fa-f_]+|\d[\d_]*)\s*;"
)
_CHAR_LE_ZERO_RE = re.compile(r"\b(?:[A-Za-z_]\w*\.)?characterId\s*(?:\(\s*\))?\s*(?:<=\s*0|<\s*1)\b")
_BOOL_LOCAL_RE = re.compile(r"\bboolean\s+([A-Za-z_]\w*)\s*=\s*([^;]+);", re.S)
_PRECHAR_CALL_RE = re.compile(r"(?:OpcodeCatalog\.)?(isPreCharacter[A-Za-z0-9_]*)\s*\(")
_NEGATED_IDENT_RE = re.compile(r"!\s*([A-Za-z_]\w*)\b|\b([A-Za-z_]\w*)\s*==\s*false\b")


class AuditParseError(RuntimeError):
    """Raised when required routing sources or allowlist contracts cannot be parsed."""


@dataclass(frozen=True)
class MethodSlice:
    name: str
    body: str
    start_line: int
    body_start_line: int
    end_line: int


@dataclass(frozen=True)
class GuardEvaluation:
    method_name: str
    start_line: int
    end_line: int
    guard_lines: List[int]
    unconditional_reject: bool
    exempted_opcodes: Optional[Set[int]]
    detail: str


def _build_crc16_table() -> Tuple[int, ...]:
    table: List[int] = []
    for index in range(256):
        value = index << 8
        for _ in range(8):
            value = ((value << 1) ^ (0x8005 if (value & 0x8000) != 0 else 0)) & 0xFFFF
        table.append(value)
    return tuple(table)


_CRC16_TABLE = _build_crc16_table()


def _pack_header(total_len: int, opcode: int, stream_hash: int = HASH_NETSTREAM) -> bytes:
    return (
        total_len.to_bytes(2, "little")
        + (stream_hash & 0xFFFF).to_bytes(2, "little")
        + (opcode & 0xFFFF).to_bytes(2, "little")
    )


def compute_native_envelope_crc16(opcode: int, body_without_crc: bytes) -> int:
    """Replicate NativeRequestEnvelope.validChecksum (CRC-16/BUYPASS)."""
    header = _pack_header(HEADER_LEN + len(body_without_crc) + 2, opcode)
    value = 0
    for byte_val in header + body_without_crc:
        idx = ((value >> 8) ^ (byte_val & 0xFF)) & 0xFF
        value = ((value << 8) & 0xFFFF) ^ _CRC16_TABLE[idx]
    return value


def build_minimal_header_hex(opcode: int, stream_hash: int = HASH_NETSTREAM) -> str:
    """Build minimal 6-byte JFZR wire frame header (u16 LE: len=6, streamHash, opcode)."""
    return " ".join(f"{b:02X}" for b in _pack_header(HEADER_LEN, opcode, stream_hash))


def build_native_envelope_frame_hex(opcode: int, seq: int = 0) -> str:
    """Build valid JFZR wire frame with NativeRequestEnvelope trailer (seq + big-endian CRC16)."""
    payload_by_op = {
        0x3E07: (0).to_bytes(4, "little") + (1).to_bytes(4, "little"),
        0xE411: (0).to_bytes(4, "little"),
    }
    body_prefix = payload_by_op.get(opcode, b"") + bytes([seq & 0xFF])
    body = body_prefix + compute_native_envelope_crc16(opcode, body_prefix).to_bytes(2, "big")
    frame = _pack_header(HEADER_LEN + len(body), opcode) + body
    return " ".join(f"{b:02X}" for b in frame)


def strip_java_comments_keep_lines(source: str) -> str:
    """Strip // and /* */ comments while preserving string literals and line count."""
    def _replace(match: re.Match[str]) -> str:
        token = match.group(0)
        return token if token[0] in ("'", '"') else "\n" * token.count("\n")

    return _COMMENT_OR_STR_RE.sub(_replace, source)


def parse_int_constants(clean_source: str) -> Dict[str, int]:
    """Extract static final int constants from cleaned Java source."""
    return {m.group(1): int(m.group(2).replace("_", ""), 0) for m in _CONST_INT_RE.finditer(clean_source)}


def _find_matching_delim(text: str, open_idx: int, open_ch: str, close_ch: str) -> int:
    depth = 0
    for idx in range(open_idx, len(text)):
        ch = text[idx]
        if ch == open_ch:
            depth += 1
        if ch == close_ch:
            depth -= 1
        if depth == 0:
            return idx
    return -1


def extract_java_method(clean_source: str, method_name: str) -> Optional[MethodSlice]:
    """Extract a Java method body and its 1-based line span by balanced braces."""
    pattern = re.compile(
        rf"(?:^|\n)[ \t]*(?:(?:public|private|protected|static|final|synchronized)\s+)*"
        rf"[\w<>\[\].?]+\s+{re.escape(method_name)}\s*\(",
        re.M,
    )
    for match in pattern.finditer(clean_source):
        paren_open = clean_source.find("(", match.start())
        paren_close = _find_matching_delim(clean_source, paren_open, "(", ")")
        brace_open = clean_source.find("{", paren_close) if paren_close >= 0 else -1
        if brace_open < 0 or ";" in clean_source[paren_close + 1 : brace_open]:
            continue
        brace_close = _find_matching_delim(clean_source, brace_open, "{", "}")
        if brace_close < 0:
            raise AuditParseError(f"方法 {method_name} 花括号未闭合")
        start_line = clean_source.count("\n", 0, paren_open) + 1
        body_start_line = clean_source.count("\n", 0, brace_open) + 1
        end_line = clean_source.count("\n", 0, brace_close) + 1
        return MethodSlice(method_name, clean_source[brace_open + 1 : brace_close], start_line, body_start_line, end_line)
    return None


def _resolve_opcode_token(token: str, constants: Dict[str, int], context: str) -> int:
    token = token.strip()
    if re.fullmatch(r"0[xX][0-9A-Fa-f_]+|\d[\d_]*", token):
        return int(token.replace("_", ""), 0)
    if token in constants:
        return constants[token]
    raise AuditParseError(f"无法解析白名单常量标识符 '{token}'（位于 {context}）")


def _parse_direct_opcode_checks(body: str, constants: Dict[str, int], method_name: str) -> Set[int]:
    found: Set[int] = set()
    for case_match in re.finditer(r"\bcase\s+([^:;{}]+?)(?:->|:)", body):
        labels = [tok.strip() for tok in case_match.group(1).split(",") if tok.strip() and tok.strip() != "default"]
        found.update(_resolve_opcode_token(tok, constants, method_name) for tok in labels)
    eq_pat = r"\bopcode\s*==\s*([A-Za-z_]\w*|0[xX][0-9A-Fa-f_]+|\d[\d_]*)|\b([A-Za-z_]\w*|0[xX][0-9A-Fa-f_]+|\d[\d_]*)\s*==\s*opcode\b"
    for eq_match in re.finditer(eq_pat, body):
        tok = eq_match.group(1) or eq_match.group(2)
        found.add(_resolve_opcode_token(tok, constants, method_name))
    for set_match in re.finditer(r"\bSet\.of\s*\(([^)]+)\)", body):
        items = [tok.strip() for tok in set_match.group(1).split(",") if tok.strip()]
        found.update(_resolve_opcode_token(tok, constants, method_name) for tok in items)
    return found


def _extract_opcodes_from_method(
    clean_source: str, method_name: str, constants: Dict[str, int], visited: Set[str]
) -> Tuple[Set[int], Set[int]]:
    if method_name in visited:
        return set(), set()
    visited.add(method_name)
    method = extract_java_method(clean_source, method_name)
    if method is None:
        raise AuditParseError(f"未在源码中找到方法 {method_name}")
    opcodes: Set[int] = set()
    slot_ops: Set[int] = set()
    for call_match in re.finditer(r"\b(isPreCharacter[A-Za-z0-9_]*)\s*\(", method.body):
        callee = call_match.group(1)
        if callee == method_name:
            continue
        sub_ops, sub_slots = _extract_opcodes_from_method(clean_source, callee, constants, visited)
        opcodes.update(sub_ops)
        slot_ops.update(sub_slots)
    direct_ops = _parse_direct_opcode_checks(method.body, constants, method_name)
    opcodes.update(direct_ops)
    if "selectslot" in method_name.lower():
        slot_ops.update(direct_ops)
    slot_ops.update(val for name, val in constants.items() if val in direct_ops and "SELECT_SLOT" in name)
    return opcodes, slot_ops


def _read_clean_java(path: Path, label: str) -> str:
    if not path.is_file():
        raise AuditParseError(f"缺少 {label} 源文件: {path}")
    return strip_java_comments_keep_lines(path.read_text(encoding="utf-8"))


def parse_opcode_catalog(catalog_path: Path) -> Tuple[Dict[int, str], Set[int], Set[int]]:
    """Parse OpcodeCatalog.java for pre-character binary allowlist opcodes."""
    clean = _read_clean_java(catalog_path, "OpcodeCatalog")
    constants = parse_int_constants(clean)
    allowed, slot_ops = _extract_opcodes_from_method(clean, "isPreCharacterBinaryAllowed", constants, set())
    if not allowed:
        raise AuditParseError("OpcodeCatalog.isPreCharacterBinaryAllowed 未解析出任何允许的 Opcode")
    id_to_name = {val: name for name, val in reversed(list(constants.items())) if val in allowed}
    return id_to_name, allowed, slot_ops


def analyze_feature_command_router(router_path: Path) -> Dict[str, object]:
    """Verify FeatureCommandRouter.binaryRequest allows pre-character binary opcodes."""
    clean = _read_clean_java(router_path, "FeatureCommandRouter")
    method = extract_java_method(clean, "binaryRequest")
    if method is None:
        raise AuditParseError("未在 FeatureCommandRouter.java 中找到 binaryRequest 方法")
    uses_allowlist = bool(re.search(r"\bisPreCharacterBinaryAllowed\s*\(", method.body))
    return {
        "file": str(router_path), "method": "binaryRequest",
        "start_line": method.start_line, "end_line": method.end_line,
        "uses_prechar_allowlist": uses_allowlist,
        "allows_prechar_character_id": uses_allowlist and bool(_CHAR_LE_ZERO_RE.search(method.body)),
        "delegates_to_p12_wave_router": bool(re.search(r"\bP12WaveRouter\.tryHandle\s*\(", method.body)),
    }


def _split_top_level_or(expr: str) -> List[str]:
    parts: List[str] = []
    depth, start, idx = 0, 0, 0
    while idx < len(expr):
        ch = expr[idx]
        if ch == "(":
            depth += 1
        if ch == ")" and depth > 0:
            depth -= 1
        if depth == 0 and expr[idx : idx + 2] == "||":
            parts.append(expr[start:idx].strip())
            idx += 2
            start = idx
            continue
        idx += 1
    parts.append(expr[start:].strip())
    return parts


def _strip_outer_parens(expr: str) -> str:
    text = expr.strip()
    while text.startswith("(") and text.endswith(")"):
        if _find_matching_delim(text, 0, "(", ")") != len(text) - 1:
            break
        text = text[1:-1].strip()
    return text


def _collect_local_exemption_vars(
    method_body: str, p12_clean: str, p12_consts: Dict[str, int], catalog_allowed: Set[int]
) -> Dict[str, Set[int]]:
    exempt_vars: Dict[str, Set[int]] = {}
    for match in _BOOL_LOCAL_RE.finditer(method_body):
        var_name, rhs = match.group(1), match.group(2)
        if re.search(r"\bOpcodeCatalog\.isPreCharacterBinary(?:Allowed)?\s*\(", rhs):
            exempt_vars[var_name] = set(catalog_allowed)
            continue
        local_call = _PRECHAR_CALL_RE.search(rhs)
        if local_call:
            ops, _ = _extract_opcodes_from_method(p12_clean, local_call.group(1), p12_consts, set())
            exempt_vars[var_name] = ops
    return exempt_vars


def _branch_exemption_set(
    branch: str, exempt_vars: Dict[str, Set[int]], p12_clean: str, p12_consts: Dict[str, int], catalog_allowed: Set[int]
) -> Optional[Set[int]]:
    inner = _strip_outer_parens(branch)
    if "&&" not in inner:
        return None
    if re.search(r"!\s*OpcodeCatalog\.isPreCharacterBinary(?:Allowed)?\s*\(", inner):
        return set(catalog_allowed)
    direct_neg = re.search(r"!\s*(isPreCharacter[A-Za-z0-9_]*)\s*\(", inner)
    if direct_neg:
        ops, _ = _extract_opcodes_from_method(p12_clean, direct_neg.group(1), p12_consts, set())
        return ops
    for neg_match in _NEGATED_IDENT_RE.finditer(inner):
        var_name = neg_match.group(1) or neg_match.group(2)
        if var_name in exempt_vars:
            return exempt_vars[var_name]
    return None


def _iter_char_return_false_guards(method: MethodSlice) -> List[Tuple[int, str]]:
    guards: List[Tuple[int, str]] = []
    body = method.body
    for if_match in re.finditer(r"\bif\s*\(", body):
        cond_open = body.find("(", if_match.start())
        cond_close = _find_matching_delim(body, cond_open, "(", ")")
        stmt_brace = body.find("{", cond_close) if cond_close >= 0 else -1
        stmt_end = _find_matching_delim(body, stmt_brace, "{", "}") if stmt_brace >= 0 else -1
        if stmt_end < 0 or "return false;" not in body[stmt_brace:stmt_end]:
            continue
        cond_text = body[cond_open + 1 : cond_close]
        char_match = _CHAR_LE_ZERO_RE.search(cond_text)
        if char_match is None:
            continue
        guard_line = method.body_start_line + body.count("\n", 0, cond_open + 1 + char_match.start())
        guards.append((guard_line, cond_text))
    return guards


def _merge_exemptions(current: Optional[Set[int]], branch_exempt: Optional[Set[int]]) -> Tuple[bool, Optional[Set[int]]]:
    if branch_exempt is None:
        return True, set()
    if current is None:
        return False, set(branch_exempt)
    return False, current & branch_exempt


def _evaluate_p12_method(
    p12_clean: str, p12_consts: Dict[str, int], method_name: str, catalog_allowed: Set[int]
) -> GuardEvaluation:
    method = extract_java_method(p12_clean, method_name)
    if method is None:
        raise AuditParseError(f"未在 P12WaveRouter.java 中找到方法 {method_name}")
    exempt_vars = _collect_local_exemption_vars(method.body, p12_clean, p12_consts, catalog_allowed)
    guards = _iter_char_return_false_guards(method)
    if not guards:
        return GuardEvaluation(
            method_name, method.start_line, method.end_line, [], False, set(catalog_allowed),
            "无 characterId <= 0 拒收守卫",
        )
    guard_lines = [line for line, _ in guards]
    effective_exempt: Optional[Set[int]] = None
    unconditional = False
    for _, cond_text in guards:
        for branch in _split_top_level_or(cond_text):
            if not _CHAR_LE_ZERO_RE.search(branch):
                continue
            b_exempt = _branch_exemption_set(branch, exempt_vars, p12_clean, p12_consts, catalog_allowed)
            hit_uncond, effective_exempt = _merge_exemptions(effective_exempt, b_exempt)
            unconditional = unconditional or hit_uncond
    detail = (
        f"第 {guard_lines} 行存在未按登录前白名单豁免的 characterId <= 0 无条件 return false"
        if unconditional
        else f"第 {guard_lines} 行已按登录前白名单豁免（覆盖 {len(effective_exempt or set())} 条 Opcode）"
    )
    return GuardEvaluation(method_name, method.start_line, method.end_line, guard_lines, unconditional, effective_exempt, detail)


def analyze_select_slot_service(service_path: Path) -> Dict[str, object]:
    """Check whether ActorSelectSlotService asserts session.characterId() <= 0."""
    if not service_path.is_file():
        return {"file": str(service_path), "present": False, "requires_pre_character": False, "assertion_lines": []}
    clean = strip_java_comments_keep_lines(service_path.read_text(encoding="utf-8"))
    lines = [
        clean.count("\n", 0, m.start()) + 1
        for m in re.finditer(r"\brequire\s*\([^;\n]*characterId\s*\(\s*\)\s*(?:<=\s*0|<\s*1)", clean)
    ]
    return {"file": str(service_path), "present": True, "requires_pre_character": bool(lines), "assertion_lines": lines}


def load_p12_wire_metadata(schema_path: Path) -> Dict[int, Dict[str, object]]:
    """Load optional metadata from p12_wire_schemas.tsv for richer reports."""
    if not schema_path.is_file():
        return {}
    meta: Dict[int, Dict[str, object]] = {}
    for raw_line in schema_path.read_text(encoding="utf-8").splitlines():
        cols = raw_line.strip().split("\t")
        if len(cols) < 6 or not cols[0].isdigit():
            continue
        s2c_op = int(cols[1]) if cols[1].isdigit() else 0
        meta[int(cols[0])] = {
            "wave": int(cols[2]) if cols[2].isdigit() else 0, "system": cols[3],
            "c2s_msg": cols[4], "s2c_msg": cols[5],
            "s2c_opcode_hex": f"0x{s2c_op:04X}" if s2c_op else "NONE",
        }
    return meta


def _build_findings(
    catalog_allowed: Set[int], id_to_name: Dict[int, str], slot_ops: Set[int], upstream_open: bool,
    try_eval: GuardEvaluation, disp_eval: GuardEvaluation, slot_svc: Dict[str, object],
    wire_meta: Dict[int, Dict[str, object]],
) -> List[Dict[str, object]]:
    records: List[Dict[str, object]] = []
    for opcode in sorted(catalog_allowed):
        blocked_by: List[str] = []
        if upstream_open and (try_eval.unconditional_reject or opcode not in (try_eval.exempted_opcodes or set())):
            blocked_by.append("P12WaveRouter.tryHandle")
        if upstream_open and (disp_eval.unconditional_reject or opcode not in (disp_eval.exempted_opcodes or set())):
            blocked_by.append("P12WaveRouter.dispatchInternal")
        if not blocked_by:
            continue
        is_slot = opcode in slot_ops
        rev = is_slot and bool(slot_svc["requires_pre_character"])
        meta = wire_meta.get(opcode, {})
        records.append({
            "opcode": opcode, "opcode_hex": f"0x{opcode:04X}",
            "constant_name": id_to_name.get(opcode, f"OP_{opcode:04X}"),
            "category": "select_slot" if is_slot else "second_password",
            "conflict_type": "FULL_STATE_DEADLOCK" if rev else "PRE_CHAR_SILENT_DROP",
            "severity": "P0", "blocked_by": blocked_by,
            "reverse_precondition": "ActorSelectSlotService requires characterId <= 0" if rev else None,
            "wave": meta.get("wave"), "system": meta.get("system"),
            "c2s_msg": meta.get("c2s_msg"), "s2c_opcode_hex": meta.get("s2c_opcode_hex"),
            "minimal_header_hex": build_minimal_header_hex(opcode),
            "minimal_native_frame_hex": build_native_envelope_frame_hex(opcode),
        })
    return records


def _guard_to_dict(evaluation: GuardEvaluation) -> Dict[str, object]:
    raw = asdict(evaluation)
    raw["exempted_opcodes"] = [f"0x{op:04X}" for op in sorted(evaluation.exempted_opcodes or set())]
    return raw


def run_audit(repo_root: Path) -> Dict[str, object]:
    """Run full cross-layer pre-character route deadlock audit against repo_root."""
    root = repo_root.resolve()
    id_to_name, catalog_allowed, slot_ops = parse_opcode_catalog(root / REL_OPCODE_CATALOG)
    feature_router = analyze_feature_command_router(root / REL_FEATURE_ROUTER)
    p12_path = root / REL_P12_ROUTER
    p12_clean = _read_clean_java(p12_path, "P12WaveRouter")
    p12_consts = parse_int_constants(p12_clean)
    try_eval = _evaluate_p12_method(p12_clean, p12_consts, "tryHandle", catalog_allowed)
    disp_eval = _evaluate_p12_method(p12_clean, p12_consts, "dispatchInternal", catalog_allowed)
    slot_svc = analyze_select_slot_service(root / REL_SELECT_SLOT_SVC)
    wire_meta = load_p12_wire_metadata(root / REL_P12_SCHEMAS)
    upstream_open = bool(feature_router["allows_prechar_character_id"] and feature_router["delegates_to_p12_wave_router"])
    findings = _build_findings(catalog_allowed, id_to_name, slot_ops, upstream_open, try_eval, disp_eval, slot_svc, wire_meta)
    return {
        "gate": "L103_PRECHAR_ROUTE_DEADLOCK_GATE",
        "status": "FAIL" if findings else "PASS",
        "severity": "P0" if findings else "NONE",
        "repo_root": str(root),
        "summary": {
            "whitelisted_prechar_opcodes": len(catalog_allowed),
            "deadlocked_opcodes": len(findings),
            "full_state_deadlock_count": sum(1 for r in findings if r["conflict_type"] == "FULL_STATE_DEADLOCK"),
            "silent_drop_count": sum(1 for r in findings if r["conflict_type"] == "PRE_CHAR_SILENT_DROP"),
        },
        "upstream": feature_router,
        "downstream": {
            "file": str(p12_path), "tryHandle": _guard_to_dict(try_eval),
            "dispatchInternal": _guard_to_dict(disp_eval), "actorSelectSlotService": slot_svc,
        },
        "whitelisted_opcodes_hex": [f"0x{op:04X}" for op in sorted(catalog_allowed)],
        "findings": findings,
    }


def render_markdown_report(report: Dict[str, object]) -> str:
    """Render P0 Markdown audit report with minimal reproduction frames."""
    summary, downstream, findings = report["summary"], report["downstream"], report["findings"]
    lines = [
        "# L103 登录前 C2S 二进制路由跨层门禁冲突审计报告",
        "",
        f"- **门禁状态**: `{report['status']}`（严重级别: `{report['severity']}`）",
        f"- **上游白名单 Opcode 总数**: `{summary['whitelisted_prechar_opcodes']}`",
        f"- **受阻/死锁 Opcode 数量**: `{summary['deadlocked_opcodes']}`"
        f"（全状态死锁: `{summary['full_state_deadlock_count']}`，登录前静默丢弃: `{summary['silent_drop_count']}`）",
        f"- **P12WaveRouter.tryHandle**: {downstream['tryHandle']['detail']}",
        f"- **P12WaveRouter.dispatchInternal**: {downstream['dispatchInternal']['detail']}",
        "",
    ]
    if not findings:
        lines.extend(["## 审计结论", "", "PASS：下游 `P12WaveRouter` 已完整豁免全部上游登录前 C2S 二进制白名单指令，0 条死锁。"])
        return "\n".join(lines) + "\n"
    lines.extend([
        "## 受影响 Opcode 与最小复现帧",
        "",
        "| Opcode | 常量名 | 分类 | 冲突类型 | 拦截点 | 最小 6B 帧头 (Hex) | 原生信封复现帧 (Hex) |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ])
    for item in findings:
        blockers = ", ".join(item["blocked_by"])
        row = (
            f"| `{item['opcode_hex']}` | `{item['constant_name']}` | `{item['category']}` | "
            f"`{item['conflict_type']}` | `{blockers}` | `{item['minimal_header_hex']}` | "
            f"`{item['minimal_native_frame_hex']}` |"
        )
        lines.append(row)
    return "\n".join(lines) + "\n"


def _parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    default_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="L103 登录前 C2S 二进制路由跨层门禁冲突审计器与最小复现帧生成器")
    parser.add_argument("--repo-root", type=Path, default=default_root, help="仓库根目录路径")
    parser.add_argument("--json-out", type=Path, default=None, help="输出 JSON 审计报告路径")
    parser.add_argument("--md-out", type=Path, default=None, help="输出 Markdown 审计报告路径")
    parser.add_argument("--strict", action="store_true", help="存在未豁免死锁时返回非零退出码")
    return parser.parse_args(argv)


def _write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = _parse_args(argv)
    try:
        report = run_audit(args.repo_root)
    except AuditParseError as exc:
        print(f"[ERROR] L103 prechar route deadlock audit parse failure: {exc}", file=sys.stderr)
        return 2
    json_text = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.json_out is not None:
        _write_text(args.json_out, json_text)
    else:
        print(json_text, end="")
    if args.md_out is not None:
        _write_text(args.md_out, render_markdown_report(report))
    return 1 if args.strict and report["status"] != "PASS" else 0


if __name__ == "__main__":
    raise SystemExit(main())
