# 【模块职责】在缺少 tree-sitter-java 依赖时提供基于 Python 标准库的 AC-004 Java 词法回退扫描器。
# 【上游入口与下游输出】由 l109_rules_sql.py 在 ImportError 时调用，返回与主路径一致的告警记录结构。
# 【线程模型与不变量】仅对传入源码字节流做只读正则与括号匹配，不执行任何外部命令或目标代码。
# 【安全修改指南】仅作降级兜底使用，主精度以 tree-sitter-java AST 路径为准，修改后需跑 l109_test_sql_rules.py。
from __future__ import annotations

import re
from typing import Any

_SQL_KEYWORD_RE = re.compile(
    r"\b(SELECT|INSERT|UPDATE|DELETE|PRAGMA|ALTER|CREATE|DROP|WITH|SAVEPOINT|RELEASE|ROLLBACK)\b",
    re.IGNORECASE,
)
_SINK_RE = re.compile(
    r"(?P<recv>[A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*"
    r"(?P<method>prepareStatement|prepareCall|executeQuery|executeUpdate|execute|addBatch|prepare|rows|update|scalar)\s*\(",
)
_ALLOWLIST_RE = re.compile(
    r"(?:Set\.of\([^)]*\)|[A-Z0-9_]*ALLOWED[A-Z0-9_]*|valid[A-Za-z0-9_]*)\s*\.\s*contains\s*\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)"
)
_CONST_DEF_RE = re.compile(
    r"\bstatic\s+final\s+(?:String|int|long)\s+([A-Za-z_][A-Za-z0-9_]*)\s*="
)
_NCOPIES_RE = re.compile(
    r"String\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*String\.join\s*\([^;]*Collections\.nCopies\s*\([^;]*\"\?\""
)
_IDENT_ONLY_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
_COMMENT_RE = re.compile(r"//[^\n]*|/\*[\s\S]*?\*/")
_LOCAL_ASSIGN_RE = re.compile(
    r"(?<!\.)\b(?:(?:final\s+)?(?:String|var)\s+)?(?P<var>[A-Za-z_][A-Za-z0-9_]*)\s*"
    r"(?P<op>\+=|(?<![=!<>])=(?!=))\s*(?P<rhs>[^;]+);",
)


def _strip_comments_keep_lines(text: str) -> str:
    return _COMMENT_RE.sub(lambda m: re.sub(r"[^\n]", " ", m.group(0)), text)


def _first_top_level_arg(arg_text: str) -> str:
    depth = 0
    in_str = False
    in_char = False
    escaped = False
    for idx, ch in enumerate(arg_text):
        if escaped:
            escaped = False
        elif ch == "\\" and (in_str or in_char):
            escaped = True
        elif ch == '"' and not in_char:
            in_str = not in_str
        elif ch == "'" and not in_str:
            in_char = not in_char
        elif not in_str and not in_char:
            if ch in "([{":
                depth += 1
            elif ch in ")]}":
                depth = max(0, depth - 1)
            elif ch == "," and depth == 0:
                return arg_text[:idx].strip()
    return arg_text.strip()


def _scope_ranges(text: str) -> list[tuple[int, int]]:
    ranges: list[tuple[int, int]] = []
    stack: list[int] = []
    in_str = False
    in_char = False
    escaped = False
    for idx, ch in enumerate(text):
        if escaped:
            escaped = False
        elif ch == "\\" and (in_str or in_char):
            escaped = True
        elif ch == '"' and not in_char:
            in_str = not in_str
        elif ch == "'" and not in_str:
            in_char = not in_char
        elif not in_str and not in_char:
            if ch == "{":
                stack.append(idx)
            elif ch == "}" and stack:
                ranges.append((stack.pop(), idx))
    return ranges


def _enclosing_scope(offset: int, scopes: list[tuple[int, int]]) -> tuple[int, int]:
    best = (0, 1 << 30)
    for start, end in scopes:
        if start < offset < end and (end - start) < (best[1] - best[0]):
            best = (start, end)
    return best


def _collect_local_assignments(
    cleaned_text: str, scopes: list[tuple[int, int]]
) -> dict[str, list[tuple[int, tuple[int, int], str, str]]]:
    assignments: dict[str, list[tuple[int, tuple[int, int], str, str]]] = {}
    for match in _LOCAL_ASSIGN_RE.finditer(cleaned_text):
        prefix = cleaned_text[max(0, match.start() - 24) : match.start()]
        if re.search(r"\bstatic\s+final\s+$", prefix):
            continue
        var = match.group("var")
        op = match.group("op")
        rhs = match.group("rhs").strip()
        if "->" in rhs:
            continue
        scope = _enclosing_scope(match.start(), scopes)
        assignments.setdefault(var, []).append((match.start(), scope, op, rhs))
    return assignments


def _resolve_local_var(
    var_name: str,
    sink_offset: int,
    assignments: dict[str, list[tuple[int, tuple[int, int], str, str]]],
) -> str | None:
    records = assignments.get(var_name)
    if not records:
        return None
    applicable: list[tuple[int, str, str]] = []
    for pos, (s_start, s_end), op, rhs in records:
        if pos < sink_offset and s_start <= sink_offset <= s_end:
            applicable.append((pos, op, rhs))
    if not applicable:
        return None
    resolved: str | None = None
    for _, op, rhs in applicable:
        if op == "=" or resolved is None:
            resolved = rhs
        else:
            resolved = f"{resolved} + {rhs}"
    return resolved


def _extract_balanced_call(text: str, open_paren_idx: int) -> tuple[str, int]:
    depth = 0
    in_str = False
    in_char = False
    escaped = False
    i = open_paren_idx
    n = len(text)
    while i < n:
        ch = text[i]
        if escaped:
            escaped = False
        elif ch == "\\" and (in_str or in_char):
            escaped = True
        elif ch == '"' and not in_char:
            in_str = not in_str
        elif ch == "'" and not in_str:
            in_char = not in_char
        elif not in_str and not in_char:
            if ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
                if depth == 0:
                    return text[open_paren_idx + 1 : i], i
        i += 1
    return text[open_paren_idx + 1 :], n - 1


def _strip_string_literals(expr: str) -> str:
    return re.sub(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"', '""', expr)


def _has_dynamic_concat(expr: str, safe_vars: set[str]) -> bool:
    if ".formatted(" in expr or "String.format(" in expr:
        return True
    stripped = _strip_string_literals(expr)
    if "+" not in stripped:
        return False
    tokens = re.findall(r"\b[A-Za-z_][A-Za-z0-9_]*\b", stripped)
    return any(tok not in safe_vars and tok not in {"true", "false", "null"} for tok in tokens)


def _build_sql_finding(
    file_path: str,
    source_text: str,
    start_pos: int,
    end_idx: int,
    recv: str,
    method: str,
    eval_expr: str,
    config: dict[str, Any],
    remediations: dict[str, Any],
    downgrade_severity: str | None,
) -> dict[str, Any] | None:
    start_line = source_text.count("\n", 0, start_pos) + 1
    end_line = source_text.count("\n", 0, end_idx) + 1
    snippet = source_text[start_pos : min(end_idx + 1, start_pos + 240)].strip()
    is_pragma = bool(re.search(r"PRAGMA\s+table_info", eval_expr, re.IGNORECASE))
    is_tier1 = bool(
        re.search(
            r"VALUES\s*\(|'\s*\+|\+\s*'|'\s*\"\s*\+|\+\s*\"\s*'|"
            r"=\s*\"\s*\+|-\s*\"\s*\+|\.formatted\(|String\.format\(",
            eval_expr,
            re.IGNORECASE,
        )
    )
    if is_pragma:
        pragma_mode = config.get("pragma_policy", {}).get("mode", "note")
        if pragma_mode == "suppress":
            return None
        tier, severity = "pragma", downgrade_severity or pragma_mode
        rem = remediations.get("pragma", "")
        msg = f"Dynamic PRAGMA table_info construction in {recv}.{method} (stdlib_fallback)."
    elif is_tier1:
        tier, severity = "tier1", downgrade_severity or "error"
        rem = remediations.get("tier1", "")
        msg = f"Non-parameterized runtime value interpolated into SQL at {recv}.{method} (stdlib_fallback)."
    else:
        tier, severity = "tier2", downgrade_severity or "warning"
        rem = remediations.get("tier2", "")
        msg = f"Unguarded dynamic SQL identifier in {recv}.{method} (stdlib_fallback)."
    return {
        "rule_id": "AC-004",
        "sub_rule_id": config.get("pragma_policy", {}).get("sub_rule_id", "AC-004-PRAGMA")
        if tier == "pragma"
        else "AC-004",
        "tier": tier,
        "severity": severity,
        "file": file_path,
        "start_line": start_line,
        "end_line": end_line,
        "sink": f"{recv}.{method}",
        "snippet": " ".join(snippet.split()),
        "message": msg,
        "remediation": rem,
        "parser_backend": "stdlib_fallback",
    }


def scan_java_source_fallback(
    file_path: str,
    source_text: str,
    config: dict[str, Any],
    downgrade_severity: str | None = None,
) -> list[dict[str, Any]]:
    """Stdlib-only fallback scanner when tree-sitter-java is unavailable."""
    findings: list[dict[str, Any]] = []
    non_sql_names = set(config.get("non_sql_receiver_names", []))
    rule_meta = config.get("rules", {}).get("AC-004", {})
    remediations = rule_meta.get("default_remediation", {})

    cleaned_text = _strip_comments_keep_lines(source_text)
    safe_vars = set(_CONST_DEF_RE.findall(cleaned_text))
    safe_vars.update(_ALLOWLIST_RE.findall(cleaned_text))
    safe_vars.update(_NCOPIES_RE.findall(cleaned_text))
    scopes = _scope_ranges(cleaned_text)
    local_assignments = _collect_local_assignments(cleaned_text, scopes)

    for match in _SINK_RE.finditer(cleaned_text):
        recv = match.group("recv")
        method = match.group("method")
        if recv.split(".")[-1] in non_sql_names:
            continue
        arg_text, end_idx = _extract_balanced_call(cleaned_text, match.end() - 1)
        if not arg_text.strip() or "->" in arg_text:
            continue
        eval_expr = arg_text
        first_arg = _first_top_level_arg(arg_text)
        if _IDENT_ONLY_RE.match(first_arg):
            resolved = _resolve_local_var(first_arg, match.start(), local_assignments)
            if resolved is not None:
                eval_expr = resolved
        if not _SQL_KEYWORD_RE.search(eval_expr) or not _has_dynamic_concat(eval_expr, safe_vars):
            continue
        if re.search(r"SAVEPOINT\s+\"", eval_expr, re.IGNORECASE):
            continue
        hit = _build_sql_finding(
            file_path, source_text, match.start(), end_idx, recv, method,
            eval_expr, config, remediations, downgrade_severity,
        )
        if hit is not None:
            findings.append(hit)
    return findings
