# 【模块职责】无第三方依赖的 Java 源码静态词法与方法/SQL/事务作用域解析器。
# 【上游入口与下游输出】供 l110_tx_atomicity_audit_pr1474.py 解析 server-source Java 源码并输出结构化方法摘要。
# 【线程模型与不变量】纯只读静态扫描，保留原始行号，剥离注释与字符串字面量干扰，不执行任何被测代码。
# 【安全修改指南】修改 SQL 分类或事务模式时须同步运行 tools/security_auditor/test_l110_tx_atomicity_audit_pr1474.py。

"""Pure-stdlib Java static parser for L110 transaction atomicity auditing."""

from __future__ import annotations

from dataclasses import dataclass, field
import re


CONTROL_KEYWORDS = frozenset({
    "if", "for", "while", "switch", "catch", "try", "synchronized",
    "return", "throw", "new", "else", "do", "case", "assert", "yield",
})

DML_KINDS = frozenset({"INSERT", "UPDATE", "DELETE", "REPLACE"})

SQL_START_RE = re.compile(
    r"^\s*(?:WITH\s+.+?\)\s*)?"
    r"(SELECT|INSERT|UPDATE|DELETE|REPLACE|CREATE|ALTER|DROP|PRAGMA|BEGIN|COMMIT|ROLLBACK)\b",
    re.IGNORECASE | re.DOTALL,
)

TXN_WRAPPER_RE = re.compile(
    r"\bnew\s+(?:[\w.]+\.)?WriteTxn\s*\("
    r"|\b(?:[\w.]+\.)?WriteTxn\.withFiveSecondWait\s*\("
    r"|\b(?:[\w.]+\.)?SqliteTx\.withTransaction\s*\("
    r"|\.\s*setAutoCommit\s*\(\s*false\s*\)"
    r"|\.\s*runAtomic\s*\(",
)

CONN_OPEN_RE = re.compile(r"\.\s*(?:open|getConnection)\s*\(\s*\)")

WHERE_GUARD_RE = re.compile(
    r"\bWHERE\b.+?(?:"
    r">=|<=|>|<|!=|<>"
    r"|\bstatus\s*="
    r"|\bclaimed\s*="
    r"|\bdeleted\s*="
    r"|\bIS\s+NULL\b"
    r"|\bNOT\s+EXISTS\s*\("
    r"|\bEXISTS\s*\("
    r"|\bversion\s*="
    r"|\boption_choice\b"
    r")",
    re.IGNORECASE | re.DOTALL,
)

CONFLICT_GUARD_RE = re.compile(
    r"\bON\s+CONFLICT\b.+?\bDO\s+(?:NOTHING|UPDATE)\b"
    r"|\bINSERT\s+OR\s+(?:IGNORE|REPLACE)\b",
    re.IGNORECASE | re.DOTALL,
)

INSERT_IGNORE_EXISTS_RE = re.compile(
    r"\bINSERT\s+OR\s+IGNORE\b.+?\bWHERE\s+(?:NOT\s+)?EXISTS\s*\(",
    re.IGNORECASE | re.DOTALL,
)

CONFLICT_DO_NOTHING_RE = re.compile(
    r"\bON\s+CONFLICT\b.+?\bDO\s+NOTHING\b|\bINSERT\s+OR\s+IGNORE\b",
    re.IGNORECASE | re.DOTALL,
)

TABLE_PATTERNS = (
    re.compile(r"\bINSERT\s+(?:OR\s+\w+\s+)?INTO\s+[`\"\[]?([A-Za-z_][\w]*)", re.IGNORECASE),
    re.compile(r"\bREPLACE\s+INTO\s+[`\"\[]?([A-Za-z_][\w]*)", re.IGNORECASE),
    re.compile(r"\bUPDATE\s+(?:OR\s+\w+\s+)?[`\"\[]?([A-Za-z_][\w]*)", re.IGNORECASE),
    re.compile(r"\bDELETE\s+FROM\s+[`\"\[]?([A-Za-z_][\w]*)", re.IGNORECASE),
    re.compile(r"\bFROM\s+[`\"\[]?([A-Za-z_][\w]*)", re.IGNORECASE),
    re.compile(r"\bJOIN\s+[`\"\[]?([A-Za-z_][\w]*)", re.IGNORECASE),
)

SQL_NON_TABLES = frozenset({
    "select", "where", "set", "values", "dual", "sqlite_master", "pragma_table_info",
})

METHOD_CALL_RE = re.compile(r"(?:(?<![.\w])|\bthis\.)([a-zA-Z_][\w]*)\s*\(([^()]*)\)")
CONN_PARAM_RE = re.compile(r"\bConnection\s+([a-zA-Z_][\w]*)\b")
CONN_VAR_RE = re.compile(
    r"\b(?:Connection|var)\s+([a-zA-Z_][\w]*)\s*=\s*[^;]*\.\s*(?:open|getConnection)\s*\(\s*\)"
)


@dataclass(frozen=True)
class StringSpan:
    """A decoded Java string literal or concatenated string expression."""

    line: int
    start: int
    end: int
    value: str


@dataclass(frozen=True)
class SqlStmt:
    """A classified SQL statement extracted from a Java method."""

    line: int
    start: int
    end: int
    kind: str
    sql: str
    tables: tuple[str, ...]
    has_where_guard: bool
    has_conflict_guard: bool
    is_insert_ignore_exists: bool
    is_conflict_do_nothing: bool


@dataclass(frozen=True)
class CodeScope:
    """A brace-delimited scope (try-block, connection-open, or transaction)."""

    start: int
    end: int
    line: int
    conn_var: str = ""


@dataclass(frozen=True)
class HelperCall:
    """A same-file method call site within a Java method body."""

    name: str
    line: int
    pos: int
    passes_conn: bool


@dataclass
class MethodInfo:
    """Parsed structural view of a single Java method."""

    file_path: str
    class_name: str
    name: str
    start_line: int
    end_line: int
    body_start: int
    body_end: int
    params: str
    has_conn_param: bool
    conn_vars: tuple[str, ...] = ()
    conn_scopes: list[CodeScope] = field(default_factory=list)
    txn_scopes: list[CodeScope] = field(default_factory=list)
    sql_stmts: list[SqlStmt] = field(default_factory=list)
    calls: list[HelperCall] = field(default_factory=list)
    clean_body: str = ""


def strip_comments_and_extract_strings(source: str) -> tuple[str, list[StringSpan]]:
    """Strip Java comments while preserving offsets/lines and collecting string literals."""
    out = list(source)
    spans: list[StringSpan] = []
    n = len(source)
    i = 0
    line = 1
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if ch == "/" and nxt == "/":
            i, line = _blank_line_comment(source, out, i, line)
            continue
        if ch == "/" and nxt == "*":
            i, line = _blank_block_comment(source, out, i, line)
            continue
        if source[i : i + 3] == '"""':
            span, i, line = _consume_text_block(source, out, i, line)
            spans.append(span)
            continue
        if ch == '"':
            span, i, line = _consume_quoted(source, out, i, line, '"')
            spans.append(span)
            continue
        if ch == "'":
            _, i, line = _consume_quoted(source, out, i, line, "'")
            continue
        if ch == "\n":
            line += 1
        i += 1
    return "".join(out), _merge_concatenated_strings(source, spans)


def _blank_line_comment(source: str, out: list[str], i: int, line: int) -> tuple[int, int]:
    n = len(source)
    while i < n and source[i] != "\n":
        out[i] = " "
        i += 1
    return i, line


def _blank_block_comment(source: str, out: list[str], i: int, line: int) -> tuple[int, int]:
    n = len(source)
    out[i] = " "
    out[i + 1] = " "
    i += 2
    while i < n:
        if source[i] == "*" and i + 1 < n and source[i + 1] == "/":
            out[i] = " "
            out[i + 1] = " "
            return i + 2, line
        if source[i] == "\n":
            line += 1
        else:
            out[i] = " "
        i += 1
    return i, line


def _consume_text_block(
    source: str, out: list[str], start: int, line: int
) -> tuple[StringSpan, int, int]:
    n = len(source)
    start_line = line
    i = start + 3
    chars: list[str] = []
    while i < n:
        if source[i : i + 3] == '"""' and source[i - 1] != "\\":
            i += 3
            break
        if source[i] == "\n":
            line += 1
        chars.append(source[i])
        i += 1
    _mask_span(source, out, start, i)
    return StringSpan(start_line, start, i, "".join(chars)), i, line


def _consume_quoted(
    source: str, out: list[str], start: int, line: int, quote: str
) -> tuple[StringSpan, int, int]:
    n = len(source)
    start_line = line
    i = start + 1
    chars: list[str] = []
    while i < n:
        ch = source[i]
        if ch == "\\" and i + 1 < n:
            chars.append(source[i + 1])
            if source[i + 1] == "\n":
                line += 1
            i += 2
            continue
        if ch == quote:
            i += 1
            break
        if ch == "\n":
            line += 1
        chars.append(ch)
        i += 1
    _mask_span(source, out, start, i)
    return StringSpan(start_line, start, i, "".join(chars)), i, line


def _mask_span(source: str, out: list[str], start: int, end: int) -> None:
    for idx in range(start + 1, max(start + 1, end - 1)):
        if source[idx] != "\n":
            out[idx] = " "


def _merge_concatenated_strings(source: str, spans: list[StringSpan]) -> list[StringSpan]:
    """Merge Java string literals joined by '+' (and optional whitespace/newlines)."""
    if not spans:
        return []
    merged: list[StringSpan] = [spans[0]]
    for cur in spans[1:]:
        prev = merged[-1]
        between = source[prev.end : cur.start]
        if re.fullmatch(r"\s*\+\s*", between):
            merged[-1] = StringSpan(prev.line, prev.start, cur.end, prev.value + cur.value)
        else:
            merged.append(cur)
    return merged


def line_at(source: str, offset: int) -> int:
    """Return 1-indexed line number for a character offset."""
    return source.count("\n", 0, offset) + 1


def find_matching_brace(text: str, open_idx: int) -> int:
    """Find the matching '}' for '{' at open_idx in comment/string-masked text."""
    depth = 0
    for idx in range(open_idx, len(text)):
        ch = text[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
        if depth == 0 and ch == "}":
            return idx
    return len(text) - 1


def classify_sql(span: StringSpan) -> SqlStmt | None:
    """Classify a string span as a SQL statement if it starts with a SQL keyword."""
    text = span.value.strip()
    if len(text) < 8:
        return None
    match = SQL_START_RE.match(text)
    if not match:
        return None
    raw_kind = match.group(1).upper()
    if raw_kind in {"CREATE", "ALTER", "DROP", "PRAGMA"}:
        kind = "DDL"
    elif raw_kind in {"BEGIN", "COMMIT", "ROLLBACK"}:
        kind = "TXN"
    else:
        kind = raw_kind
    tables = _extract_tables(text)
    if kind in DML_KINDS or kind == "SELECT":
        if not tables:
            return None
    return SqlStmt(
        line=span.line,
        start=span.start,
        end=span.end,
        kind=kind,
        sql=re.sub(r"\s+", " ", text),
        tables=tables,
        has_where_guard=bool(WHERE_GUARD_RE.search(text)),
        has_conflict_guard=bool(CONFLICT_GUARD_RE.search(text)),
        is_insert_ignore_exists=bool(INSERT_IGNORE_EXISTS_RE.search(text)),
        is_conflict_do_nothing=bool(CONFLICT_DO_NOTHING_RE.search(text)),
    )


def _extract_tables(sql: str) -> tuple[str, ...]:
    found: list[str] = []
    for pattern in TABLE_PATTERNS:
        for match in pattern.finditer(sql):
            tbl = match.group(1)
            if tbl.lower() not in SQL_NON_TABLES and tbl not in found:
                found.append(tbl)
    return tuple(found)


def parse_java_file(file_path: str, source: str) -> list[MethodInfo]:
    """Parse all methods in a Java source file into MethodInfo records."""
    clean, spans = strip_comments_and_extract_strings(source)
    class_match = re.search(r"\b(?:class|record|enum)\s+([A-Za-z_][\w]*)", clean)
    class_name = class_match.group(1) if class_match else ""
    sql_all = [stmt for s in spans if (stmt := classify_sql(s)) is not None]
    methods = _extract_methods(file_path, class_name, clean)
    for method in methods:
        _populate_method_details(clean, method, sql_all)
    return methods


METHOD_HEAD_RE = re.compile(r"\b([a-zA-Z_][\w]*)\s*\(([^()]*)\)\s*(?:throws\s+[\w.,\s]+)?\{")
MODIFIER_OR_TYPE_RE = re.compile(r"^[\w$.<>?\[\],\s@()]+$")


def _extract_methods(file_path: str, class_name: str, clean: str) -> list[MethodInfo]:
    """Locate method declarations and their brace-delimited bodies in O(N) time."""
    methods: list[MethodInfo] = []
    for match in METHOD_HEAD_RE.finditer(clean):
        name = match.group(1)
        if name in CONTROL_KEYWORDS or name == class_name:
            continue
        if not _has_valid_return_prefix(clean, match.start(1)):
            continue
        open_brace = match.end() - 1
        close_brace = find_matching_brace(clean, open_brace)
        params = match.group(2).strip()
        methods.append(MethodInfo(
            file_path=file_path,
            class_name=class_name,
            name=name,
            start_line=line_at(clean, match.start(1)),
            end_line=line_at(clean, close_brace),
            body_start=open_brace,
            body_end=close_brace,
            params=params,
            has_conn_param=bool(CONN_PARAM_RE.search(params)),
            clean_body=clean[open_brace : close_brace + 1],
        ))
    return _filter_top_level_methods(methods)


def _has_valid_return_prefix(clean: str, name_start: int) -> bool:
    """Verify the tokens before a method name look like a Java return type, not a call/new."""
    bound = max(
        clean.rfind(";", 0, name_start),
        clean.rfind("{", 0, name_start),
        clean.rfind("}", 0, name_start),
    )
    prefix = clean[bound + 1 : name_start].strip()
    if not prefix or prefix.endswith(("=", "return", "new", "->", ".", ":", ",")):
        return False
    return bool(MODIFIER_OR_TYPE_RE.fullmatch(prefix))


def _filter_top_level_methods(methods: list[MethodInfo]) -> list[MethodInfo]:
    """Remove false nested matches inside anonymous classes or method bodies."""
    kept: list[MethodInfo] = []
    for cand in sorted(methods, key=lambda m: (m.body_start, -m.body_end)):
        if any(p.body_start < cand.body_start and cand.body_end < p.body_end for p in kept):
            continue
        kept.append(cand)
    return kept


def _populate_method_details(clean: str, method: MethodInfo, sql_all: list[SqlStmt]) -> None:
    """Attach SQL statements, connection scopes, transaction scopes, and helper calls."""
    method.sql_stmts = [
        s for s in sql_all if method.body_start <= s.start and s.end <= method.body_end
    ]
    conn_vars = set(CONN_PARAM_RE.findall(method.params))
    conn_vars.update(CONN_VAR_RE.findall(method.clean_body))
    method.conn_vars = tuple(sorted(conn_vars))
    method.conn_scopes = _find_conn_scopes(clean, method)
    method.txn_scopes = _find_txn_scopes(clean, method)
    method.calls = _find_helper_calls(clean, method, conn_vars)


def _find_conn_scopes(clean: str, method: MethodInfo) -> list[CodeScope]:
    """Find every connection-open site and its enclosing try/block scope."""
    scopes: list[CodeScope] = []
    for match in CONN_OPEN_RE.finditer(clean, method.body_start, method.body_end):
        pos = match.start()
        scope_start, scope_end = _enclosing_try_or_block(clean, pos, method.body_start, method.body_end)
        var_match = re.search(
            r"\b(?:Connection|var)\s+([a-zA-Z_][\w]*)\s*=\s*$",
            clean[max(method.body_start, pos - 120) : pos],
        )
        conn_var = var_match.group(1) if var_match else ""
        scopes.append(CodeScope(scope_start, scope_end, line_at(clean, pos), conn_var))
    return scopes


def _find_txn_scopes(clean: str, method: MethodInfo) -> list[CodeScope]:
    """Find explicit transaction scopes (WriteTxn, setAutoCommit(false), BEGIN, runAtomic)."""
    scopes: list[CodeScope] = []
    for match in TXN_WRAPPER_RE.finditer(clean, method.body_start, method.body_end):
        pos = match.start()
        start, end = _enclosing_try_or_block(clean, pos, method.body_start, method.body_end)
        scopes.append(CodeScope(start, end, line_at(clean, pos)))
    for stmt in method.sql_stmts:
        if stmt.kind == "TXN" and re.match(r"^\s*BEGIN\b", stmt.sql, re.IGNORECASE):
            start, end = _enclosing_try_or_block(clean, stmt.start, method.body_start, method.body_end)
            scopes.append(CodeScope(start, end, stmt.line))
    return scopes


def _enclosing_try_or_block(clean: str, pos: int, limit_start: int, limit_end: int) -> tuple[int, int]:
    """Return the brace range of the try-with-resources or enclosing block containing pos."""
    try_range = _find_try_resource_range(clean, pos, limit_start, limit_end)
    if try_range is not None:
        return try_range
    depth = 0
    for idx in range(pos, limit_start - 1, -1):
        ch = clean[idx]
        if ch == "}":
            depth += 1
            continue
        if ch != "{":
            continue
        if depth == 0:
            return idx, find_matching_brace(clean, idx)
        depth -= 1
    return limit_start, limit_end


def _find_try_resource_range(
    clean: str, pos: int, limit_start: int, limit_end: int
) -> tuple[int, int] | None:
    try_idx = clean[limit_start:pos].rfind("try")
    if try_idx == -1:
        return None
    abs_try = limit_start + try_idx
    brace = clean.find("{", pos, limit_end + 1)
    if brace == -1 or "(" not in clean[abs_try:pos]:
        return None
    if ";" in clean[abs_try : min(pos, brace)].split("(")[0]:
        return None
    return abs_try, find_matching_brace(clean, brace)


def _find_helper_calls(clean: str, method: MethodInfo, conn_vars: set[str]) -> list[HelperCall]:
    """Extract candidate same-class method invocations inside the method body."""
    calls: list[HelperCall] = []
    for match in METHOD_CALL_RE.finditer(clean, method.body_start, method.body_end):
        name = match.group(1)
        if name in CONTROL_KEYWORDS or name == method.name:
            continue
        args = match.group(2)
        passes_conn = any(re.search(rf"\b{re.escape(v)}\b", args) for v in conn_vars)
        calls.append(HelperCall(name, line_at(clean, match.start(1)), match.start(1), passes_conn))
    return calls
