# 【模块职责】实现 L105 语境感知的 ByteBuffer 端序审计规则（L105-BB-ENDIAN）。
# 【上游入口与下游输出】被 l105_auditor 调用，消费 Java 源码并产出 bb_numeric_be 告警列表。
# 【线程模型与不变量】无全局可变状态；仅在 ByteBuffer.wrap/allocate 伴随多字节数值 API 且缺失 LITTLE_ENDIAN 时告警。
# 【安全修改指南】修改后运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v。

from __future__ import annotations

from dataclasses import dataclass
import re

from l105_java_lexer import offset_to_line, strip_comments_and_strings

RULE_BB_ENDIAN = "L105-BB-ENDIAN"

_BB_CREATE_RE = re.compile(
    r"(?:java\.nio\.)?ByteBuffer\s*\.\s*(wrap|allocate|allocateDirect)\s*\("
)
_NUMERIC_OP_RE = re.compile(
    r"\.\s*(?:(?:get|put)(?:Short|Int|Long|Float|Double|Char)"
    r"|as(?:Short|Int|Long|Float|Double|Char)Buffer)\s*\("
)
_ORDER_RE = re.compile(
    r"\.\s*order\s*\(\s*(?:java\.nio\.)?ByteOrder\s*\.\s*(LITTLE_ENDIAN|BIG_ENDIAN)\s*\)"
)
_ASSIGN_RE = re.compile(
    r"(?:(?:final\s+)?(?:var|(?:java\.nio\.)?ByteBuffer)\s+)?"
    r"([A-Za-z_$][\w$]*)\s*=\s*(?:java\.nio\.)?ByteBuffer\s*\.\s*"
    r"(?:wrap|allocate|allocateDirect)\s*\("
)


@dataclass(frozen=True)
class EndianFinding:
    """ByteBuffer 数值读写端序违规记录。"""

    rule_id: str
    category: str
    file: str
    line: int
    snippet: str
    message: str
    reason: str
    api: str


@dataclass
class _BufferBinding:
    var_name: str
    order_state: str
    brace_depth: int
    creation_line: int
    reported_state: str | None = None


def _extract_order_state(text: str, default_state: str = "DEFAULT_BE") -> str:
    state = default_state
    for match in _ORDER_RE.finditer(text):
        state = match.group(1)
    return state


def _find_matching_paren(text: str, open_idx: int) -> int:
    depth = 0
    for idx in range(open_idx, len(text)):
        if text[idx] == "(":
            depth += 1
            continue
        if text[idx] == ")":
            depth -= 1
        if depth == 0:
            return idx
    return len(text) - 1


def _extract_chain_after_create(statement: str, create_match: re.Match[str]) -> str:
    open_idx = create_match.end() - 1
    close_idx = _find_matching_paren(statement, open_idx)
    return statement[close_idx + 1 :]


def _make_finding(
    file_path: str, line: int, raw_lines: list[str], reason: str, api: str
) -> EndianFinding:
    snippet = raw_lines[line - 1].strip() if 1 <= line <= len(raw_lines) else ""
    if reason == "explicit_big_endian":
        msg = f"ByteBuffer 数值读写 {api} 显式使用 BIG_ENDIAN，违反协议小端约定"
    else:
        msg = f"ByteBuffer 数值读写 {api} 缺失 ByteOrder.LITTLE_ENDIAN（默认 BIG_ENDIAN）"
    return EndianFinding(
        rule_id=RULE_BB_ENDIAN,
        category="bb_numeric_be",
        file=file_path,
        line=line,
        snippet=snippet,
        message=msg,
        reason=reason,
        api=api,
    )


def _record_scoped_stmt(
    clean_source: str, start: int, end: int, brace_depth: int, results: list[tuple[str, int, int]]
) -> None:
    seg = clean_source[start:end]
    stripped = seg.strip()
    if not stripped:
        return
    lead = len(seg) - len(seg.lstrip())
    results.append((stripped, start + lead, brace_depth))


def _iter_scoped_statements(clean_source: str) -> list[tuple[str, int, int]]:
    """切分语句并记录每条语句所在的大括号层级与起始偏移。"""
    results: list[tuple[str, int, int]] = []
    brace_depth = 0
    paren_depth = 0
    start = 0
    for idx, ch in enumerate(clean_source):
        if ch == "(":
            paren_depth += 1
            continue
        if ch == ")" and paren_depth > 0:
            paren_depth -= 1
            continue
        if paren_depth != 0:
            continue
        if ch == "{":
            brace_depth += 1
            start = idx + 1
            continue
        if ch == "}":
            brace_depth = max(0, brace_depth - 1)
            start = idx + 1
            continue
        if ch == ";":
            _record_scoped_stmt(clean_source, start, idx + 1, brace_depth, results)
            start = idx + 1
    return results


def _check_inline_chain(
    stmt: str,
    stmt_offset: int,
    clean_source: str,
    raw_lines: list[str],
    file_path: str,
    findings: list[EndianFinding],
) -> None:
    for match in _BB_CREATE_RE.finditer(stmt):
        tail = _extract_chain_after_create(stmt, match)
        num_match = _NUMERIC_OP_RE.search(tail)
        if not num_match:
            continue
        before_num = tail[: num_match.start()]
        state = _extract_order_state(before_num, "DEFAULT_BE")
        if state == "LITTLE_ENDIAN":
            continue
        reason = "explicit_big_endian" if state == "BIG_ENDIAN" else "missing_little_endian"
        line = offset_to_line(clean_source, stmt_offset + match.start())
        api = num_match.group(0).strip().lstrip(".").rstrip("(").strip()
        findings.append(_make_finding(file_path, line, raw_lines, reason, api))


_TERMINAL_OP_RE = re.compile(
    r"\.\s*(?:get(?:Short|Int|Long|Float|Double|Char)|toString|array)\s*\("
)
_NON_BB_DECL_RE = re.compile(
    r"\b(?:byte|short|int|long|float|double|char|boolean|String)\s+[A-Za-z_$][\w$]*\s*="
)


def _extract_receiver_chain(stmt: str, var_name: str) -> str:
    """提取变量 var_name 之后的连续方法调用链（截至未配对右括号或逗号）。"""
    match = re.search(rf"(?<![\w$.]){re.escape(var_name)}\s*\.", stmt)
    if not match:
        return ""
    tail = stmt[match.end() - 1 :]
    depth = 0
    for idx, ch in enumerate(tail):
        if ch == "(":
            depth += 1
            continue
        if ch == ")" and depth == 0:
            return tail[:idx]
        if ch == ")":
            depth -= 1
            continue
        if ch in ",;" and depth == 0:
            return tail[:idx]
    return tail


def _update_bindings_on_statement(
    stmt: str,
    stmt_offset: int,
    brace_depth: int,
    clean_source: str,
    bindings: dict[str, _BufferBinding],
) -> None:
    for name in list(bindings.keys()):
        if bindings[name].brace_depth > brace_depth:
            del bindings[name]

    if _NON_BB_DECL_RE.search(stmt):
        return
    assign = _ASSIGN_RE.search(stmt)
    if not assign:
        return
    tail = _extract_chain_after_create(stmt, assign)
    if _TERMINAL_OP_RE.search(tail):
        return
    var_name = assign.group(1)
    order_state = _extract_order_state(tail, "DEFAULT_BE")
    line = offset_to_line(clean_source, stmt_offset + assign.start())
    bindings[var_name] = _BufferBinding(
        var_name=var_name,
        order_state=order_state,
        brace_depth=brace_depth,
        creation_line=line,
    )


def _check_bound_usage(
    stmt: str,
    stmt_offset: int,
    clean_source: str,
    raw_lines: list[str],
    file_path: str,
    bindings: dict[str, _BufferBinding],
    findings: list[EndianFinding],
) -> None:
    for var_name, binding in bindings.items():
        chain = _extract_receiver_chain(stmt, var_name)
        if not chain:
            continue
        new_state = _extract_order_state(chain, binding.order_state)
        if new_state != binding.order_state:
            binding.order_state = new_state
            binding.reported_state = None

        num_call = _NUMERIC_OP_RE.search(chain)
        if not num_call or binding.order_state == "LITTLE_ENDIAN":
            continue
        if binding.reported_state == binding.order_state:
            continue
        binding.reported_state = binding.order_state
        reason = (
            "explicit_big_endian"
            if binding.order_state == "BIG_ENDIAN"
            else "missing_little_endian"
        )
        var_pos = stmt.find(var_name)
        line = offset_to_line(clean_source, stmt_offset + max(0, var_pos))
        api = num_call.group(0).strip().lstrip(".").rstrip("(").strip()
        findings.append(_make_finding(file_path, line, raw_lines, reason, api))


def audit_bytebuffer_endian(
    source: str, file_path: str, cleaned: str | None = None
) -> list[EndianFinding]:
    """扫描单个 Java 文件中的 ByteBuffer 数值端序违规。"""
    clean_source = cleaned if cleaned is not None else strip_comments_and_strings(source)
    raw_lines = source.splitlines()
    findings: list[EndianFinding] = []
    bindings: dict[str, _BufferBinding] = {}

    for stmt, stmt_offset, brace_depth in _iter_scoped_statements(clean_source):
        _check_inline_chain(stmt, stmt_offset, clean_source, raw_lines, file_path, findings)
        _update_bindings_on_statement(stmt, stmt_offset, brace_depth, clean_source, bindings)
        _check_bound_usage(
            stmt, stmt_offset, clean_source, raw_lines, file_path, bindings, findings
        )

    return findings
