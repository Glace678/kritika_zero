# 【模块职责】提供零外部依赖的 Java 源码词法剥离与方法、代码块、循环、调用链提取能力。
# 【上游入口与下游输出】供 l110_rules 与 l110_tx_atomicity_audit_pr1476 解析单个或多个 .java 文件为结构化模型。
# 【线程模型与不变量】纯函数无全局可变状态；剥离注释与字符串内容时严格保留原始行号 1:1 对应。
# 【安全修改指南】调整正则或花括号配对后必须运行 test_l110_*.py 验证字符串内括号与文本块边界。
from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path
import re


CONTROL_KEYWORDS = frozenset({
    "if", "for", "while", "switch", "catch", "try", "synchronized",
    "else", "do", "return", "throw", "new", "case", "assert",
})

CLASS_DECL_RE = re.compile(
    r"\b(?:class|interface|enum|record)\s+([A-Za-z_][A-Za-z0-9_]*)\b"
)

THROWS_TAIL_RE = re.compile(r"^\s*(?:throws\s+[A-Za-z0-9_$.\s,]+)?\s*$")
IDENT_BEFORE_PAREN_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_]*)\s*$")
NON_METHOD_PREFIX_RE = re.compile(r"(?:->|=\s*new\b|\bnew\s+[A-Za-z0-9_$.<>]+\s*|\breturn\s+new\b)\s*$")
MODIFIER_OR_TYPE_RE = re.compile(r"[A-Za-z0-9_$.\]>?]\s+$")

STRING_LIT_RE = re.compile(
    r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"'
)

CALL_RE = re.compile(
    r"(?:([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*)?([A-Za-z_][A-Za-z0-9_]*)\s*\("
)

LOOP_RE = re.compile(r"\b(for|while)\s*\(")


@dataclass(frozen=True)
class CallSite:
    receiver: str
    name: str
    args_text: str
    line: int


@dataclass(frozen=True)
class LoopBlock:
    kind: str
    header: str
    start_line: int
    end_line: int
    body_text: str
    body_code: str
    calls: tuple[CallSite, ...]


@dataclass(frozen=True)
class JavaMethod:
    class_name: str
    name: str
    params: str
    start_line: int
    end_line: int
    body_text: str
    body_code: str
    strings: tuple[str, ...] = field(default_factory=tuple)
    calls: tuple[CallSite, ...] = field(default_factory=tuple)
    loops: tuple[LoopBlock, ...] = field(default_factory=tuple)


@dataclass(frozen=True)
class JavaFile:
    path: str
    class_name: str
    methods: tuple[JavaMethod, ...]
    methods_by_name: dict[str, tuple[JavaMethod, ...]]


def _blank_preserving_newlines(text: str) -> str:
    return "".join("\n" if ch == "\n" else " " for ch in text)


def strip_comments_and_strings(source: str) -> tuple[str, str]:
    """Return (no_comments_keep_strings, no_comments_blank_strings) preserving line numbers."""
    n = len(source)
    out_keep: list[str] = []
    out_blank: list[str] = []
    i = 0
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if ch == "/" and nxt == "/":
            end = source.find("\n", i)
            end = n if end == -1 else end
            chunk = " " * (end - i)
            out_keep.append(chunk)
            out_blank.append(chunk)
            i = end
            continue
        if ch == "/" and nxt == "*":
            end = source.find("*/", i + 2)
            end = n if end == -1 else end + 2
            chunk = _blank_preserving_newlines(source[i:end])
            out_keep.append(chunk)
            out_blank.append(chunk)
            i = end
            continue
        if source.startswith('"""', i):
            end = source.find('"""', i + 3)
            end = n if end == -1 else end + 3
            raw = source[i:end]
            out_keep.append(raw)
            out_blank.append('"' + _blank_preserving_newlines(raw[1:-1]) + '"')
            i = end
            continue
        if ch in ('"', "'"):
            end = _scan_quoted(source, i, ch)
            raw = source[i:end]
            out_keep.append(raw)
            out_blank.append(ch + _blank_preserving_newlines(raw[1:-1]) + ch)
            i = end
            continue
        out_keep.append(ch)
        out_blank.append(ch)
        i += 1
    return "".join(out_keep), "".join(out_blank)


def _scan_quoted(source: str, start: int, quote: str) -> int:
    n = len(source)
    i = start + 1
    while i < n:
        if source[i] == "\\":
            i += 2
            continue
        if source[i] == quote:
            return i + 1
        i += 1
    return n


def find_matching_brace(code: str, open_pos: int) -> int:
    depth = 0
    for idx in range(open_pos, len(code)):
        ch = code[idx]
        if ch == "{":
            depth += 1
            continue
        if ch != "}":
            continue
        depth -= 1
        if depth == 0:
            return idx
    return len(code) - 1


def find_matching_paren(code: str, open_pos: int) -> int:
    depth = 0
    for idx in range(open_pos, len(code)):
        ch = code[idx]
        if ch == "(":
            depth += 1
            continue
        if ch != ")":
            continue
        depth -= 1
        if depth == 0:
            return idx
    return len(code) - 1


def line_number_at(text: str, pos: int) -> int:
    return text.count("\n", 0, pos) + 1


def extract_string_literals(text: str) -> tuple[str, ...]:
    """Extract string literals and merge simple Java '+' string concatenations."""
    merged = re.sub(r'"\s*\+\s*"', "", text)
    results: list[str] = []
    for match in STRING_LIT_RE.finditer(merged):
        raw = match.group(0)
        if raw.startswith('"""') and raw.endswith('"""'):
            results.append(raw[3:-3])
        else:
            results.append(raw[1:-1])
    return tuple(results)


def extract_calls(body_code: str, body_text: str, base_line: int) -> tuple[CallSite, ...]:
    calls: list[CallSite] = []
    for match in CALL_RE.finditer(body_code):
        name = match.group(2)
        if name in CONTROL_KEYWORDS:
            continue
        open_paren = match.end() - 1
        close_paren = find_matching_paren(body_code, open_paren)
        args_text = body_text[open_paren + 1 : close_paren].strip()
        receiver = (match.group(1) or "").strip()
        line = base_line + body_code.count("\n", 0, match.start())
        calls.append(CallSite(receiver=receiver, name=name, args_text=args_text, line=line))
    return tuple(calls)


def extract_loops(body_code: str, body_text: str, base_line: int) -> tuple[LoopBlock, ...]:
    loops: list[LoopBlock] = []
    for match in LOOP_RE.finditer(body_code):
        open_paren = match.end() - 1
        close_paren = find_matching_paren(body_code, open_paren)
        header = body_text[open_paren + 1 : close_paren].strip()
        brace_pos = _next_non_space(body_code, close_paren + 1)
        if brace_pos >= len(body_code) or body_code[brace_pos] != "{":
            continue
        end_brace = find_matching_brace(body_code, brace_pos)
        start_line = base_line + body_code.count("\n", 0, match.start())
        end_line = base_line + body_code.count("\n", 0, end_brace)
        loop_text = body_text[brace_pos : end_brace + 1]
        loop_code = body_code[brace_pos : end_brace + 1]
        loop_base = base_line + body_code.count("\n", 0, brace_pos)
        calls = extract_calls(loop_code, loop_text, loop_base)
        loops.append(LoopBlock(
            kind=match.group(1),
            header=header,
            start_line=start_line,
            end_line=end_line,
            body_text=loop_text,
            body_code=loop_code,
            calls=calls,
        ))
    return tuple(loops)


def _next_non_space(text: str, pos: int) -> int:
    while pos < len(text) and text[pos].isspace():
        pos += 1
    return pos


def enclosing_block_slice(body_code: str, body_text: str, pos: int) -> tuple[str, str]:
    """Return the innermost enclosing '{...}' slice containing pos, or full body."""
    stack: list[int] = []
    for idx in range(0, min(pos, len(body_code))):
        if body_code[idx] == "{":
            stack.append(idx)
        elif body_code[idx] == "}" and stack:
            stack.pop()
    if not stack:
        return body_code, body_text
    open_brace = stack[-1]
    close_brace = find_matching_brace(body_code, open_brace)
    return body_code[open_brace : close_brace + 1], body_text[open_brace : close_brace + 1]


def _extract_class_name(code: str, path_str: str) -> str:
    match = CLASS_DECL_RE.search(code)
    if match:
        return match.group(1)
    return Path(path_str).stem


def _build_method(
    class_name: str,
    name: str,
    params: str,
    open_brace: int,
    keep_str: str,
    blank_str: str,
) -> tuple[JavaMethod, int]:
    close_brace = find_matching_brace(blank_str, open_brace)
    start_line = line_number_at(blank_str, open_brace)
    end_line = line_number_at(blank_str, close_brace)
    body_text = keep_str[open_brace : close_brace + 1]
    body_code = blank_str[open_brace : close_brace + 1]
    method = JavaMethod(
        class_name=class_name,
        name=name,
        params=params.strip(),
        start_line=start_line,
        end_line=end_line,
        body_text=body_text,
        body_code=body_code,
        strings=extract_string_literals(body_text),
        calls=extract_calls(body_code, body_text, start_line),
        loops=extract_loops(body_code, body_text, start_line),
    )
    return method, close_brace


def _find_matching_open_paren(code: str, close_pos: int) -> int:
    depth = 0
    for idx in range(close_pos, -1, -1):
        ch = code[idx]
        if ch == ")":
            depth += 1
            continue
        if ch != "(":
            continue
        depth -= 1
        if depth == 0:
            return idx
    return -1


def _try_extract_method_header(code: str, open_brace: int) -> tuple[str, str] | None:
    window_start = max(0, open_brace - 400)
    prefix = code[window_start:open_brace]
    close_paren_rel = prefix.rfind(")")
    if close_paren_rel == -1:
        return None
    tail = prefix[close_paren_rel + 1 :]
    if not THROWS_TAIL_RE.match(tail):
        return None
    close_paren = window_start + close_paren_rel
    open_paren = _find_matching_open_paren(code, close_paren)
    if open_paren == -1:
        return None
    before_paren = code[max(0, open_paren - 200) : open_paren]
    if NON_METHOD_PREFIX_RE.search(before_paren):
        return None
    ident_match = IDENT_BEFORE_PAREN_RE.search(before_paren)
    if not ident_match:
        return None
    name = ident_match.group(1)
    if name in CONTROL_KEYWORDS:
        return None
    before_name = before_paren[: ident_match.start()]
    if not MODIFIER_OR_TYPE_RE.search(before_name):
        return None
    params = code[open_paren + 1 : close_paren]
    return name, params


def parse_java_source(source: str, path_str: str = "<memory>") -> JavaFile:
    keep_str, blank_str = strip_comments_and_strings(source)
    class_name = _extract_class_name(blank_str, path_str)
    methods: list[JavaMethod] = []
    depth = 0
    idx = 0
    n = len(blank_str)
    while idx < n:
        ch = blank_str[idx]
        if ch == "}":
            depth = max(0, depth - 1)
            idx += 1
            continue
        if ch != "{":
            idx += 1
            continue
        header = _try_extract_method_header(blank_str, idx) if depth >= 1 else None
        if header is not None and header[0] != class_name:
            method, close_brace = _build_method(
                class_name, header[0], header[1], idx, keep_str, blank_str
            )
            methods.append(method)
            idx = close_brace + 1
            continue
        depth += 1
        idx += 1
    by_name: dict[str, list[JavaMethod]] = {}
    for item in methods:
        by_name.setdefault(item.name, []).append(item)
    return JavaFile(
        path=path_str,
        class_name=class_name,
        methods=tuple(methods),
        methods_by_name={k: tuple(v) for k, v in by_name.items()},
    )


def parse_java_file(path: Path) -> JavaFile:
    source = path.read_text(encoding="utf-8", errors="replace")
    return parse_java_source(source, path.as_posix())
