# 【模块职责】L110 静态审计器 Java 词法清洗与方法体提取辅助模块。
# 【上游入口与下游输出】由 l110_tx_atomicity_audit.py 调用，输出 MethodInfo 与精确行号偏移。
# 【线程模型与不变量】纯无状态字符串扫描，仅依赖 Python 标准库，保留原始换行偏移。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改解析规则后运行 test_l110_tx_atomicity_audit.py 回归。
from __future__ import annotations

from dataclasses import dataclass
import re

CONTROL_KEYWORDS = frozenset(
    {"if", "for", "while", "switch", "catch", "try", "synchronized", "else", "do", "return", "new"}
)
CLASS_HEADER_RE = re.compile(
    r"\b(?:class|interface|enum|record)\s+([A-Za-z_]\w*)\b([^\{]*)\{"
)
METHOD_HEADER_RE = re.compile(
    r"(?P<prefix>[A-Za-z0-9_<>\[\].,?@\s]*?)\b(?P<name>[A-Za-z_]\w*)\s*\((?P<params>[^()]*)\)"
    r"\s*(?:throws\s+[A-Za-z0-9_.,\s]+)?\{"
)


@dataclass(frozen=True)
class MethodInfo:
    file: str
    class_name: str
    class_header: str
    name: str
    return_type: str
    start_line: int
    end_line: int
    body_start_offset: int
    body_code: str
    body_masked: str


def strip_comments_and_mask_strings(source: str) -> tuple[str, str]:
    """Return (no_comments, no_comments_or_strings) preserving exact offsets and newlines."""
    n = len(source)
    no_comments = list(source)
    masked = list(source)
    i = 0
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if ch == "/" and nxt == "/":
            i = _blank_line_comment(source, no_comments, masked, i)
        elif ch == "/" and nxt == "*":
            i = _blank_block_comment(source, no_comments, masked, i)
        elif ch == '"' and source[i : i + 3] == '"""':
            i = _mask_text_block(source, masked, i)
        elif ch == '"' or ch == "'":
            i = _mask_quoted(source, masked, i, ch)
        else:
            i += 1
    return "".join(no_comments), "".join(masked)


def _blank_line_comment(src: str, out1: list[str], out2: list[str], i: int) -> int:
    n = len(src)
    while i < n and src[i] != "\n":
        out1[i] = " "
        out2[i] = " "
        i += 1
    return i


def _blank_block_comment(src: str, out1: list[str], out2: list[str], i: int) -> int:
    n = len(src)
    out1[i] = out2[i] = " "
    out1[i + 1] = out2[i + 1] = " "
    i += 2
    while i < n:
        if src[i] == "*" and i + 1 < n and src[i + 1] == "/":
            out1[i] = out2[i] = " "
            out1[i + 1] = out2[i + 1] = " "
            return i + 2
        if src[i] != "\n":
            out1[i] = out2[i] = " "
        i += 1
    return i


def _mask_text_block(src: str, masked: list[str], i: int) -> int:
    n = len(src)
    i += 3
    while i < n:
        if src[i : i + 3] == '"""':
            return i + 3
        if src[i] != "\n":
            masked[i] = " "
        i += 1
    return i


def _mask_quoted(src: str, masked: list[str], i: int, quote: str) -> int:
    n = len(src)
    i += 1
    while i < n:
        ch = src[i]
        if ch == "\\" and i + 1 < n:
            if src[i] != "\n":
                masked[i] = " "
            if src[i + 1] != "\n":
                masked[i + 1] = " "
            i += 2
            continue
        if ch == quote:
            return i + 1
        if ch != "\n":
            masked[i] = " "
        i += 1
    return i


def find_matching_delim(text: str, open_idx: int, open_ch: str = "{", close_ch: str = "}") -> int:
    """Return index of matching closing delimiter, or -1 if unmatched."""
    depth = 0
    for idx in range(open_idx, len(text)):
        ch = text[idx]
        if ch == open_ch:
            depth += 1
        elif ch == close_ch:
            depth -= 1
            if depth == 0:
                return idx
    return -1


def line_at(source: str, offset: int) -> int:
    return source.count("\n", 0, offset) + 1


def extract_methods(file_path: str, no_comments: str, masked: str) -> list[MethodInfo]:
    """Extract all class/record/enum methods and constructors from Java source."""
    methods: list[MethodInfo] = []
    pos = 0
    while pos < len(masked):
        match = CLASS_HEADER_RE.search(masked, pos)
        if not match:
            break
        brace_idx = match.end() - 1
        end_idx = find_matching_delim(masked, brace_idx)
        if end_idx < 0:
            break
        class_name = match.group(1)
        class_header = match.group(0)
        _extract_class_body_methods(
            file_path, class_name, class_header, no_comments, masked, brace_idx + 1, end_idx, methods
        )
        pos = end_idx + 1
    return methods


def _extract_class_body_methods(
    file_path: str,
    class_name: str,
    class_header: str,
    no_comments: str,
    masked: str,
    start: int,
    end: int,
    out: list[MethodInfo],
) -> None:
    i = start
    while i < end:
        while i < end and masked[i] in " \t\r\n;":
            i += 1
        if i >= end:
            break
        next_brace = masked.find("{", i, end)
        next_semi = masked.find(";", i, end)
        if next_brace < 0:
            break
        if 0 <= next_semi < next_brace:
            i = next_semi + 1
            continue
        block_end = find_matching_delim(masked, next_brace)
        if block_end < 0 or block_end > end:
            break
        header = masked[i : next_brace + 1]
        nested = CLASS_HEADER_RE.search(header)
        if nested:
            _extract_class_body_methods(
                file_path,
                nested.group(1),
                nested.group(0),
                no_comments,
                masked,
                next_brace + 1,
                block_end,
                out,
            )
            i = block_end + 1
            continue
        method = _parse_method_header(
            file_path, class_name, class_header, header, no_comments, masked, i, next_brace, block_end
        )
        if method is not None:
            out.append(method)
        i = block_end + 1


def _parse_method_header(
    file_path: str,
    class_name: str,
    class_header: str,
    header: str,
    no_comments: str,
    masked: str,
    hdr_start: int,
    brace_idx: int,
    block_end: int,
) -> MethodInfo | None:
    if "=" in header.split("(")[0]:
        return None
    m = METHOD_HEADER_RE.search(header)
    if not m:
        return None
    name = m.group("name")
    if name in CONTROL_KEYWORDS:
        return None
    prefix_tokens = [
        tok for tok in re.split(r"\s+", m.group("prefix").strip()) if tok and not tok.startswith("@")
    ]
    modifiers = {"public", "private", "protected", "static", "final", "synchronized", "abstract", "native", "default"}
    ret_tokens = [tok for tok in prefix_tokens if tok not in modifiers and not tok.startswith("<")]
    return_type = " ".join(ret_tokens)
    return MethodInfo(
        file=file_path,
        class_name=class_name,
        class_header=class_header,
        name=name,
        return_type=return_type,
        start_line=line_at(no_comments, hdr_start + m.start("name")),
        end_line=line_at(no_comments, block_end),
        body_start_offset=brace_idx + 1,
        body_code=no_comments[brace_idx + 1 : block_end],
        body_masked=masked[brace_idx + 1 : block_end],
    )
