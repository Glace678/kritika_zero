# 【模块职责】实现 L105 跳字节常量（L105-MAGIC-SKIP）与字节提取带符号右移（L105-SIGNED-SHIFT）审计规则。
# 【上游入口与下游输出】被 l105_auditor 调用，产出跳字节对齐分级记录、布局漂移记录与右移位运算告警。
# 【线程模型与不变量】纯函数无全局可变状态；排除动态 skip、Java 泛型闭合符 >> 及 x << k >> k 对称符号扩展。
# 【安全修改指南】修改后运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v。

from __future__ import annotations

from dataclasses import dataclass
import re

from l105_java_lexer import (
    iter_statements,
    normalize_expr,
    offset_to_line,
    strip_comments_and_strings,
    strip_outer_parens,
)

RULE_MAGIC_SKIP = "L105-MAGIC-SKIP"
RULE_SIGNED_SHIFT = "L105-SIGNED-SHIFT"

_SKIP_CALL_RE = re.compile(r"(?<![\w$])(?:[\w$]+\s*\.\s*)?skip\s*\(([^()]+)\)")
_CONST_EXPR_RE = re.compile(
    r"^\s*(0[xX][0-9a-fA-F]+|\d+)(?:\s*([+-])\s*(0[xX][0-9a-fA-F]+|\d+))?\s*$"
)
_SIGNED_SHIFT_RE = re.compile(r"(?<!>)>>(?!>[=]?|=)")
_BYTE_SHIFT_LITERAL_RE = re.compile(
    r"^(?:8|16|24|32|40|48|56|'\\b'|'\\010'|'\\u0008'|8\s*\*|\w+\s*\*\s*8)\b"
)
_BYTE_CONTEXT_RE = re.compile(r"(?:&\s*(?:0[xX][fF][fF]|255)\b|\(\s*byte\s*\)|\.write\s*\()")
_RHS_STOP_RE = re.compile(r"(?:&&|\|\||==|!=|<=|>=|[&|^<>?:;,)\]}])")


@dataclass(frozen=True)
class SkipFinding:
    """硬编码常量 skip(N) 审计记录。"""

    rule_id: str
    category: str
    file: str
    line: int
    snippet: str
    message: str
    skip_bytes: int
    aligned_2: bool
    aligned_4: bool
    aligned_8: bool
    alignment_tier: str
    requires_layout_table_check: bool = True


@dataclass(frozen=True)
class SkipDriftFinding:
    """跳字节常量与结构体布局表对照漂移记录（如 skip(N±1) 变异）。"""

    file: str
    line: int
    expected_bytes: int
    actual_bytes: int
    delta: int
    message: str


@dataclass(frozen=True)
class ShiftFinding:
    """字节提取表达式带符号右移 >> 审计记录。"""

    rule_id: str
    category: str
    file: str
    line: int
    snippet: str
    message: str
    shift_amount: str


def _eval_const_skip(arg_text: str) -> int | None:
    match = _CONST_EXPR_RE.match(arg_text.strip())
    if not match:
        return None
    left = int(match.group(1), 0)
    op = match.group(2)
    if not op:
        return left
    right = int(match.group(3), 0)
    return left + right if op == "+" else left - right


def _classify_alignment(skip_bytes: int) -> tuple[bool, bool, bool, str]:
    aligned_2 = skip_bytes % 2 == 0
    aligned_4 = skip_bytes % 4 == 0
    aligned_8 = skip_bytes % 8 == 0
    if aligned_8:
        return aligned_2, aligned_4, aligned_8, "aligned_8"
    if aligned_4:
        return aligned_2, aligned_4, aligned_8, "aligned_4"
    if aligned_2:
        return aligned_2, aligned_4, aligned_8, "aligned_2"
    return aligned_2, aligned_4, aligned_8, "unaligned"


def audit_magic_skips(
    source: str, file_path: str, cleaned: str | None = None
) -> list[SkipFinding]:
    """提取全部常量 skip(N) 调用并输出 2/4/8 字节对齐分级与布局表核对要求。"""
    clean_source = cleaned if cleaned is not None else strip_comments_and_strings(source)
    raw_lines = source.splitlines()
    findings: list[SkipFinding] = []

    for match in _SKIP_CALL_RE.finditer(clean_source):
        skip_bytes = _eval_const_skip(match.group(1))
        if skip_bytes is None:
            continue
        line = offset_to_line(clean_source, match.start())
        snippet = raw_lines[line - 1].strip() if 1 <= line <= len(raw_lines) else ""
        aligned_2, aligned_4, aligned_8, tier = _classify_alignment(skip_bytes)
        if tier == "unaligned":
            msg = (
                f"硬编码非对齐跳字节 skip({skip_bytes})（不满足 2/4/8 字节对齐），"
                "需与结构体布局表逐字段对照"
            )
        else:
            msg = (
                f"硬编码跳字节 skip({skip_bytes})（对齐级别: {tier}），"
                "需与结构体布局表对照绑定字段名"
            )
        findings.append(
            SkipFinding(
                rule_id=RULE_MAGIC_SKIP,
                category="magic_skips",
                file=file_path,
                line=line,
                snippet=snippet,
                message=msg,
                skip_bytes=skip_bytes,
                aligned_2=aligned_2,
                aligned_4=aligned_4,
                aligned_8=aligned_8,
                alignment_tier=tier,
            )
        )
    return findings


def check_skip_drift(
    findings: list[SkipFinding], expected_by_file: dict[str, list[int]]
) -> list[SkipDriftFinding]:
    """将实际提取的 skip(N) 序列与结构体布局表对照，检出 skip(N±1) 偏移变异。"""
    grouped: dict[str, list[SkipFinding]] = {}
    for item in findings:
        grouped.setdefault(item.file, []).append(item)

    drifts: list[SkipDriftFinding] = []
    for file_key, expected_list in expected_by_file.items():
        actual_list = grouped.get(file_key, [])
        for idx, expected_val in enumerate(expected_list):
            if idx >= len(actual_list):
                drifts.append(
                    SkipDriftFinding(
                        file=file_key,
                        line=0,
                        expected_bytes=expected_val,
                        actual_bytes=-1,
                        delta=-expected_val,
                        message=f"布局表第 {idx + 1} 处 skip({expected_val}) 缺失",
                    )
                )
                continue
            actual = actual_list[idx]
            if actual.skip_bytes != expected_val:
                delta = actual.skip_bytes - expected_val
                drifts.append(
                    SkipDriftFinding(
                        file=file_key,
                        line=actual.line,
                        expected_bytes=expected_val,
                        actual_bytes=actual.skip_bytes,
                        delta=delta,
                        message=(
                            f"skip 偏移漂移：期望 {expected_val} 字节，实际 {actual.skip_bytes} "
                            f"字节（delta={delta:+d}）"
                        ),
                    )
                )
    return drifts


def _is_generic_closing(stmt_prefix: str) -> bool:
    """判断 >> 之前是否存在未闭合的 Java 泛型尖括号。"""
    sanitized = stmt_prefix.replace("<<", "  ").replace("<=", "  ").replace(">=", "  ")
    tail = re.split(r"&&|\|\||==|!=|[;=]", sanitized)[-1]
    angle_depth = 0
    for idx, ch in enumerate(tail):
        if ch == "<":
            prev = tail[idx - 1] if idx > 0 else ""
            if prev.isalnum() or prev in "_$?":
                angle_depth += 1
        elif ch == ">" and angle_depth > 0:
            angle_depth -= 1
    return angle_depth > 0


def _extract_rhs_shift_operand(stmt_suffix: str) -> str:
    stop = _RHS_STOP_RE.search(stmt_suffix)
    raw = stmt_suffix[: stop.start()] if stop else stmt_suffix
    return raw.strip()


def _trim_unmatched_closing_parens(expr: str) -> str:
    text = expr.strip()
    while text.endswith(")") and text.count(")") > text.count("("):
        text = text[:-1].strip()
    return text


def _is_symmetric_sign_extension(stmt_prefix: str, rhs_operand: str) -> bool:
    """排除 x << k >> k 对称符号扩展模式（含括号变体与表达式位移）。"""
    stripped_prefix = strip_outer_parens(stmt_prefix)
    lshift_idx = stripped_prefix.rfind("<<")
    if lshift_idx < 0:
        return False
    lhs_shift = _trim_unmatched_closing_parens(stripped_prefix[lshift_idx + 2 :])
    if not lhs_shift or not rhs_operand:
        return False
    return normalize_expr(lhs_shift) == normalize_expr(rhs_operand)


def _is_byte_extract_shift(stmt_text: str, rhs_operand: str) -> bool:
    rhs_clean = strip_outer_parens(rhs_operand)
    if not rhs_clean:
        return False
    if _BYTE_SHIFT_LITERAL_RE.match(rhs_clean):
        return True
    if _BYTE_CONTEXT_RE.search(stmt_text):
        return True
    return False


def audit_signed_shifts(
    source: str, file_path: str, cleaned: str | None = None
) -> list[ShiftFinding]:
    """精准匹配字节提取表达式中的带符号右移 >>，排除泛型与对称符号扩展。"""
    clean_source = cleaned if cleaned is not None else strip_comments_and_strings(source)
    raw_lines = source.splitlines()
    findings: list[ShiftFinding] = []

    for span in iter_statements(clean_source):
        for match in _SIGNED_SHIFT_RE.finditer(span.text):
            prefix = span.text[: match.start()]
            suffix = span.text[match.end() :]
            if _is_generic_closing(prefix):
                continue
            rhs_operand = _extract_rhs_shift_operand(suffix)
            if _is_symmetric_sign_extension(prefix, rhs_operand):
                continue
            if not _is_byte_extract_shift(span.text, rhs_operand):
                continue
            line = offset_to_line(clean_source, span.start_offset + match.start())
            snippet = raw_lines[line - 1].strip() if 1 <= line <= len(raw_lines) else ""
            findings.append(
                ShiftFinding(
                    rule_id=RULE_SIGNED_SHIFT,
                    category="signed_shift_byte_extract",
                    file=file_path,
                    line=line,
                    snippet=snippet,
                    message=(
                        f"字节提取表达式使用带符号右移 >> {rhs_operand}，建议改为无符号右移 >>>"
                    ),
                    shift_amount=rhs_operand,
                )
            )
    return findings
