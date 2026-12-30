# 【模块职责】提供 L105 静态审计所需的 Java 源码清洗与表达式切分工具。
# 【上游入口与下游输出】供 l105_endian_rules 与 l105_skip_shift_rules 调用，输出保留行号的清洗文本与语句切片。
# 【线程模型与不变量】纯函数无共享状态；清洗过程严格保留换行符与单引号字符常量（如 '\b'），不改变行列号。
# 【安全修改指南】修改后运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v。

from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class StatementSpan:
    """Java 清洗源码中的单条语句区间及其起始行号。"""

    text: str
    start_offset: int
    end_offset: int
    start_line: int


def _skip_line_comment(source: str, pos: int, out: list[str]) -> int:
    length = len(source)
    while pos < length and source[pos] != "\n":
        out.append(" ")
        pos += 1
    return pos


def _skip_block_comment(source: str, pos: int, out: list[str]) -> int:
    length = len(source)
    out.append("  ")
    pos += 2
    while pos < length:
        if source[pos] == "*" and pos + 1 < length and source[pos + 1] == "/":
            out.append("  ")
            return pos + 2
        out.append("\n" if source[pos] == "\n" else " ")
        pos += 1
    return pos


def _skip_text_block(source: str, pos: int, out: list[str]) -> int:
    length = len(source)
    out.append("   ")
    pos += 3
    while pos < length:
        if source[pos : pos + 3] == '"""':
            out.append("   ")
            return pos + 3
        out.append("\n" if source[pos] == "\n" else " ")
        pos += 1
    return pos


def _skip_string_literal(source: str, pos: int, out: list[str]) -> int:
    length = len(source)
    out.append(" ")
    pos += 1
    while pos < length:
        ch = source[pos]
        if ch == "\\" and pos + 1 < length:
            out.append("  ")
            pos += 2
            continue
        out.append("\n" if ch == "\n" else " ")
        pos += 1
        if ch == '"':
            break
    return pos


def _copy_char_literal(source: str, pos: int, out: list[str]) -> int:
    length = len(source)
    out.append(source[pos])
    pos += 1
    while pos < length:
        ch = source[pos]
        out.append(ch)
        pos += 1
        if ch == "\\" and pos < length:
            out.append(source[pos])
            pos += 1
            continue
        if ch == "'" or ch == "\n":
            break
    return pos


def _consume_token(source: str, pos: int, out: list[str]) -> int:
    two = source[pos : pos + 2]
    if two == "//":
        return _skip_line_comment(source, pos, out)
    if two == "/*":
        return _skip_block_comment(source, pos, out)
    if source[pos : pos + 3] == '"""':
        return _skip_text_block(source, pos, out)
    if source[pos] == '"':
        return _skip_string_literal(source, pos, out)
    if source[pos] == "'":
        return _copy_char_literal(source, pos, out)
    out.append(source[pos])
    return pos + 1


def strip_comments_and_strings(source: str) -> str:
    """移除 Java 注释与双引号字符串，同时保留精确行号与单引号字符常量。"""
    out: list[str] = []
    pos = 0
    length = len(source)
    while pos < length:
        pos = _consume_token(source, pos, out)
    return "".join(out)


def offset_to_line(source: str, offset: int) -> int:
    """将字符偏移量转换为 1-based 行号。"""
    return source.count("\n", 0, offset) + 1


def _is_wrapped_by_outer_parens(text: str) -> bool:
    if len(text) < 2 or text[0] != "(" or text[-1] != ")":
        return False
    depth = 0
    for idx, ch in enumerate(text):
        if ch == "(":
            depth += 1
            continue
        if ch == ")":
            depth -= 1
        if depth == 0 and idx < len(text) - 1:
            return False
    return True


def strip_outer_parens(expr: str) -> str:
    """剥离表达式最外层成对的圆括号。"""
    text = expr.strip()
    while _is_wrapped_by_outer_parens(text):
        text = text[1:-1].strip()
    return text


def normalize_expr(expr: str) -> str:
    """规范化表达式用于等价比较（去外层括号与全部空白）。"""
    stripped = strip_outer_parens(expr)
    return "".join(stripped.split())


def _append_span(
    clean_source: str, start: int, end: int, spans: list[StatementSpan]
) -> None:
    segment = clean_source[start:end]
    stripped = segment.strip()
    if not stripped:
        return
    lead = len(segment) - len(segment.lstrip())
    abs_start = start + lead
    spans.append(
        StatementSpan(
            text=stripped,
            start_offset=abs_start,
            end_offset=end,
            start_line=offset_to_line(clean_source, abs_start),
        )
    )


def iter_statements(clean_source: str) -> list[StatementSpan]:
    """按分号与大括号边界切分清洗后的 Java 语句并保留起始行号。"""
    spans: list[StatementSpan] = []
    start = 0
    paren_depth = 0
    for idx, ch in enumerate(clean_source):
        if ch == "(":
            paren_depth += 1
            continue
        if ch == ")" and paren_depth > 0:
            paren_depth -= 1
            continue
        if ch in ";{}" and paren_depth == 0:
            _append_span(clean_source, start, idx + 1, spans)
            start = idx + 1
    return spans
