# 【模块职责】定义双引擎统一 IR 数据模型与高性能纯 Python Java 21 词法及结构化解析器。
# 【上游入口与下游输出】由 l109_java_anticheat_lint 与 l109_ts_adapter 调用；输出 FileIR 供规则引擎分析。
# 【线程模型与不变量】无共享可变状态，每次解析独立构造 IR；不执行、不修改任何被扫描源码。
# 【安全修改指南】保持与 l109_ts_adapter 输出的 FileIR 字段及 1-based 行列号语义一致。
"""Unified IR data structures and fast pure-Python Java 21 parser."""

from __future__ import annotations

from bisect import bisect_right
from dataclasses import dataclass, field
import re


@dataclass(frozen=True)
class ParamIR:
    type_name: str
    name: str
    line: int
    column: int


@dataclass(frozen=True)
class StatementIR:
    line: int
    column: int
    code_text: str
    raw_code_text: str
    snippet: str
    kind: str = "stmt"


@dataclass
class MethodIR:
    class_name: str
    name: str
    return_type: str
    modifiers: tuple[str, ...]
    annotations: tuple[str, ...]
    params: tuple[ParamIR, ...]
    start_line: int
    start_column: int
    end_line: int
    statements: list[StatementIR] = field(default_factory=list)


@dataclass
class FileIR:
    path: str
    engine: str
    line_count: int
    methods: list[MethodIR] = field(default_factory=list)


@dataclass
class Finding:
    rule_id: str
    rule_name: str
    severity: str
    level: str
    cwe: str
    path: str
    line: int
    column: int
    method_name: str
    message: str
    snippet: str
    remediation: str
    fingerprint: str
    suppressed: bool = False
    suppression_reason: str = ""
    suppression_owner: str = ""
    suppression_expires_at: str = ""


@dataclass(frozen=True)
class BaselineEntry:
    rule_id: str
    path: str
    fingerprint: str
    owner: str
    reason: str
    expires_at: str
    index: int


@dataclass(frozen=True)
class BaselineError:
    code: str
    message: str
    index: int
    rule_id: str = ""
    path: str = ""
    expires_at: str = ""


@dataclass
class ScanReport:
    engine_used: str
    root: str
    as_of: str
    files_scanned: int
    duration_ms: float
    findings: list[Finding]
    baseline_errors: list[BaselineError]


# Token tuple layout: (is_string_or_char: int, text: str, offset: int)
# is_string_or_char: 0=code, 1=string/text_block, 2=char, 3=ident
_TOK_CODE = 0
_TOK_STR = 1
_TOK_CHAR = 2
_TOK_IDENT = 3
RawTok = tuple[int, str, int]

_FAST_TOKEN_RE = re.compile(
    r"//[^\n]*"
    r"|/\*[\s\S]*?\*/"
    r'|("""[\s\S]*?""")'
    r'|("(?:\\.|[^"\\\n])*")'
    r"|('(?:\\.|[^'\\\n])*')"
    r"|([A-Za-z_$][A-Za-z0-9_$]*)"
    r"|(0[xXbB][0-9A-Fa-f_]+[lL]?|[0-9][0-9_]*(?:\.[0-9_]+)?(?:[eE][+-]?[0-9_]+)?[fFdDlL]?)"
    r"|([{}\(\)\[\];,@.])"
    r"|(>>>=|>>=|<<=|>>>|>>|<<|\+=|-=|\*=|/=|%=|&=|\|=|\^=|==|!=|<=|>=|&&|\|\||\+\+|--|->|::|[+\-*/%&|^~!<>?=:])"
)

_CONTROL_KEYWORDS = frozenset({
    "if", "for", "while", "switch", "catch", "synchronized", "else", "do",
    "try", "finally", "return", "throw", "new", "assert", "case", "default",
})
_MODIFIERS = frozenset({
    "public", "private", "protected", "static", "final", "abstract",
    "synchronized", "native", "strictfp", "default", "sealed", "non-sealed",
})
_TYPE_KEYWORDS = frozenset({"class", "interface", "enum", "record"})
_STMT_CTRL = frozenset({"if", "while", "switch", "for"})


def build_line_offsets(source: str) -> list[int]:
    offsets = [0]
    pos = source.find("\n")
    while pos != -1:
        offsets.append(pos + 1)
        pos = source.find("\n", pos + 1)
    return offsets


def offset_to_line_col(offsets: list[int], offset: int) -> tuple[int, int]:
    line = bisect_right(offsets, offset)
    col = offset - offsets[line - 1] + 1
    return line, col


_GROUP_KIND = {1: _TOK_STR, 2: _TOK_STR, 3: _TOK_CHAR, 4: _TOK_IDENT}


def tokenize_java(source: str, base_offset: int = 0) -> list[RawTok]:
    tokens: list[RawTok] = []
    append = tokens.append
    for match in _FAST_TOKEN_RE.finditer(source):
        idx = match.lastindex
        if idx is None:
            continue
        append((_GROUP_KIND.get(idx, _TOK_CODE), match.group(idx), match.start() + base_offset))
    return tokens


def _skip_balanced(tokens: list[RawTok], start: int, open_ch: str, close_ch: str) -> int:
    depth = 0
    idx = start
    total = len(tokens)
    while idx < total:
        txt = tokens[idx][1]
        depth += int(txt == open_ch) - int(txt == close_ch)
        if depth == 0:
            return idx
        idx += 1
    return total - 1


def _strip_annotations(tokens: list[RawTok]) -> tuple[tuple[str, ...], list[RawTok]]:
    annotations: list[str] = []
    cleaned: list[RawTok] = []
    idx = 0
    total = len(tokens)
    while idx < total:
        tok = tokens[idx]
        if tok[1] == "@" and idx + 1 < total and tokens[idx + 1][0] == _TOK_IDENT:
            annotations.append(tokens[idx + 1][1])
            idx += 2
            if idx < total and tokens[idx][1] == "(":
                idx = _skip_balanced(tokens, idx, "(", ")") + 1
            continue
        cleaned.append(tok)
        idx += 1
    return tuple(annotations), cleaned


def _split_param_groups(param_tokens: list[RawTok]) -> list[list[RawTok]]:
    groups: list[list[RawTok]] = []
    current: list[RawTok] = []
    angle = 0
    paren = 0
    for tok in param_tokens:
        txt = tok[1]
        angle = max(0, angle + int(txt == "<") - int(txt == ">"))
        paren = max(0, paren + int(txt == "(") - int(txt == ")"))
        if txt == "," and angle == 0 and paren == 0:
            groups.append(current)
            current = []
        else:
            current.append(tok)
    if current:
        groups.append(current)
    return groups


def _parse_params(param_tokens: list[RawTok], offsets: list[int]) -> tuple[ParamIR, ...]:
    if not param_tokens:
        return ()
    params: list[ParamIR] = []
    for grp in _split_param_groups(param_tokens):
        _, cleaned = _strip_annotations(grp)
        filtered = [t for t in cleaned if t[1] != "final"]
        if len(filtered) >= 2 and filtered[-1][0] == _TOK_IDENT:
            name_tok = filtered[-1]
            line, col = offset_to_line_col(offsets, name_tok[2])
            type_text = " ".join(t[1] for t in filtered[:-1])
            params.append(ParamIR(type_text, name_tok[1], line, col))
    return tuple(params)


def _flush_stmt(
    buf: list[RawTok],
    lines: list[str],
    offsets: list[int],
    out: list[StatementIR],
    kind: str,
) -> None:
    line, col = offset_to_line_col(offsets, buf[0][2])
    has_lit = False
    for tok in buf:
        if tok[0] in (_TOK_STR, _TOK_CHAR):
            has_lit = True
            break
    raw_code = " ".join(t[1] for t in buf)
    if has_lit:
        code_text = " ".join(
            '""' if t[0] == _TOK_STR else ("''" if t[0] == _TOK_CHAR else t[1])
            for t in buf
        )
    else:
        code_text = raw_code
    snippet = lines[line - 1].strip() if 1 <= line <= len(lines) else code_text
    out.append(StatementIR(line, col, code_text, raw_code, snippet, kind))


def _extract_statements(
    body_tokens: list[RawTok],
    lines: list[str],
    offsets: list[int],
) -> list[StatementIR]:
    statements: list[StatementIR] = []
    buf: list[RawTok] = []
    idx = 0
    total = len(body_tokens)
    while idx < total:
        tok = body_tokens[idx]
        txt = tok[1]
        if tok[0] == _TOK_IDENT and txt in _STMT_CTRL:
            if buf:
                _flush_stmt(buf, lines, offsets, statements, "stmt")
                buf = []
            if idx + 1 < total and body_tokens[idx + 1][1] == "(":
                end_p = _skip_balanced(body_tokens, idx + 1, "(", ")")
                _flush_stmt(body_tokens[idx : end_p + 1], lines, offsets, statements, f"{txt}_cond")
                idx = end_p + 1
                continue
        if txt in (";", "{", "}"):
            if buf:
                _flush_stmt(buf, lines, offsets, statements, "stmt")
                buf = []
            idx += 1
            continue
        buf.append(tok)
        idx += 1
    if buf:
        _flush_stmt(buf, lines, offsets, statements, "stmt")
    return statements


def _find_method_open_paren(header: list[RawTok]) -> int:
    depth = 0
    for idx in range(len(header) - 1, -1, -1):
        txt = header[idx][1]
        depth += int(txt == ")") - int(txt == "(")
        if txt == "(" and depth == 0:
            return idx
    return -1


def _try_parse_method_header(
    header: list[RawTok],
    class_name: str,
    end_line: int,
    body_tokens: list[RawTok],
    lines: list[str],
    offsets: list[int],
) -> MethodIR | None:
    if not header:
        return None
    paren_idx = _find_method_open_paren(header)
    if paren_idx <= 0:
        return None
    close_idx = _skip_balanced(header, paren_idx, "(", ")")
    name_tok = header[paren_idx - 1]
    if name_tok[0] != _TOK_IDENT or name_tok[1] in _CONTROL_KEYWORDS:
        return None
    annotations, cleaned = _strip_annotations(header[: paren_idx - 1])
    if any(t[1] in _TYPE_KEYWORDS for t in cleaned):
        return None
    modifiers = tuple(t[1] for t in cleaned if t[1] in _MODIFIERS)
    ret_tokens = [t[1] for t in cleaned if t[1] not in _MODIFIERS]
    return_type = " ".join(ret_tokens) if ret_tokens else class_name
    params = _parse_params(header[paren_idx + 1 : close_idx], offsets)
    statements = _extract_statements(body_tokens, lines, offsets)
    start_line, start_col = offset_to_line_col(offsets, name_tok[2])
    return MethodIR(
        class_name=class_name,
        name=name_tok[1],
        return_type=return_type,
        modifiers=modifiers,
        annotations=annotations,
        params=params,
        start_line=start_line,
        start_column=start_col,
        end_line=end_line,
        statements=statements,
    )


def _find_type_name(header: list[RawTok]) -> str | None:
    for idx, tok in enumerate(header):
        if tok[1] in _TYPE_KEYWORDS and idx + 1 < len(header):
            nxt = header[idx + 1]
            if nxt[0] == _TOK_IDENT:
                return nxt[1]
    return None


def _handle_brace_block(
    tokens: list[RawTok],
    open_idx: int,
    close_idx: int,
    header: list[RawTok],
    class_name: str,
    lines: list[str],
    offsets: list[int],
    methods: list[MethodIR],
) -> None:
    nested_type = _find_type_name(header)
    if nested_type is not None:
        _scan_block(tokens, open_idx + 1, close_idx, nested_type, lines, offsets, methods)
        return
    body = tokens[open_idx + 1 : close_idx]
    end_off = tokens[close_idx][2] if close_idx < len(tokens) else tokens[open_idx][2]
    end_line, _ = offset_to_line_col(offsets, end_off)
    method = _try_parse_method_header(header, class_name, end_line, body, lines, offsets)
    if method is not None:
        methods.append(method)


def _scan_block(
    tokens: list[RawTok],
    start: int,
    end: int,
    class_name: str,
    lines: list[str],
    offsets: list[int],
    methods: list[MethodIR],
) -> None:
    idx = start
    header: list[RawTok] = []
    while idx < end:
        tok = tokens[idx]
        txt = tok[1]
        if txt == ";":
            header = []
            idx += 1
            continue
        if txt == "{":
            close_brace = _skip_balanced(tokens, idx, "{", "}")
            _handle_brace_block(tokens, idx, close_brace, header, class_name, lines, offsets, methods)
            header = []
            idx = close_brace + 1
            continue
        header.append(tok)
        idx += 1


def parse_java_python(source: str, rel_path: str) -> FileIR:
    lines = source.splitlines()
    offsets = build_line_offsets(source)
    tokens = tokenize_java(source)
    methods: list[MethodIR] = []
    _scan_block(tokens, 0, len(tokens), "<top>", lines, offsets, methods)
    return FileIR(
        path=rel_path,
        engine="python_fallback",
        line_count=len(lines),
        methods=methods,
    )
