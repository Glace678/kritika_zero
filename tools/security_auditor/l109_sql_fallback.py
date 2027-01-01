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
_COMMENT_OR_STR_RE = re.compile(
    r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])*\'|//[^\n]*|/\*[\s\S]*?\*/'
)
_LOCAL_STR_ASSIGN_RE = re.compile(
    r"\b(?:final\s+)?(?:String|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;]+);"
)
_SB_INIT_RE = re.compile(
    r"\b(?:final\s+)?(?:StringBuilder|StringBuffer|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*new\s+String(?:Builder|Buffer)\s*\(([^;]*)\);"
)
_SB_APPEND_RE = re.compile(r"\b([A-Za-z_][A-Za-z0-9_]*)\s*\.\s*append\s*\(([^;]*)\)\s*;")


def _strip_comments_preserve_lines(source_text: str) -> str:
    def _repl(match: re.Match[str]) -> str:
        tok = match.group(0)
        if tok.startswith(("//", "/*")):
            return re.sub(r"[^\n]", " ", tok)
        return tok

    return _COMMENT_OR_STR_RE.sub(_repl, source_text)


_CONST_TERNARY_RE = re.compile(
    r'^[^?]+\?\s*(?:"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\')\s*:\s*(?:"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\')\s*$'
)


def _normalize_sb_arg(arg: str) -> str:
    stripped = arg.strip()
    if _CONST_TERNARY_RE.match(stripped):
        return '""'
    if (stripped.startswith("'") and stripped.endswith("'")) and len(stripped) >= 3:
        return '""'
    return stripped


def _collect_local_sql_exprs(clean_text: str) -> dict[str, str]:
    exprs: dict[str, str] = {}
    for m in _LOCAL_STR_ASSIGN_RE.finditer(clean_text):
        var_name = m.group(1)
        rhs = m.group(2).strip()
        if _SQL_KEYWORD_RE.search(rhs):
            exprs[var_name] = rhs
    builders: dict[str, list[str]] = {}
    for m in _SB_INIT_RE.finditer(clean_text):
        builders[m.group(1)] = [_normalize_sb_arg(m.group(2))]
    for m in _SB_APPEND_RE.finditer(clean_text):
        if m.group(1) in builders:
            builders[m.group(1)].append(_normalize_sb_arg(m.group(2)))
    for var_name, parts in builders.items():
        joined = " + ".join(p for p in parts if p)
        if _SQL_KEYWORD_RE.search(joined):
            exprs[var_name] = joined
    return exprs


def _resolve_arg_expr(arg_text: str, local_exprs: dict[str, str]) -> str:
    stripped = arg_text.strip()
    if stripped in local_exprs:
        return local_exprs[stripped]
    sb_m = re.match(r"^([A-Za-z_][A-Za-z0-9_]*)\s*\.\s*toString\s*\(\s*\)$", stripped)
    if sb_m and sb_m.group(1) in local_exprs:
        return local_exprs[sb_m.group(1)]
    return arg_text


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


_ALL_CAPS_CONST_RE = re.compile(r"^[A-Z][A-Z0-9_]+$")


def _has_dynamic_concat(expr: str, safe_vars: set[str]) -> bool:
    if ".formatted(" in expr or "String.format(" in expr:
        return True
    stripped = _strip_string_literals(expr)
    if "+" not in stripped:
        return False
    tokens = re.findall(r"\b[A-Za-z_][A-Za-z0-9_]*\b", stripped)
    return any(
        tok not in safe_vars
        and tok not in {"true", "false", "null"}
        and not _ALL_CAPS_CONST_RE.match(tok)
        for tok in tokens
    )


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

    clean_text = (
        _strip_comments_preserve_lines(source_text)
        if ("//" in source_text or "/*" in source_text)
        else source_text
    )
    safe_vars = set(_CONST_DEF_RE.findall(clean_text)) if "static final" in clean_text else set()
    if ".contains" in clean_text:
        safe_vars.update(_ALLOWLIST_RE.findall(clean_text))
    if "nCopies" in clean_text:
        safe_vars.update(_NCOPIES_RE.findall(clean_text))
    local_exprs: dict[str, str] | None = None

    for match in _SINK_RE.finditer(clean_text):
        recv = match.group("recv")
        method = match.group("method")
        if recv.split(".")[-1] in non_sql_names:
            continue
        raw_arg, end_idx = _extract_balanced_call(clean_text, match.end() - 1)
        if not raw_arg.strip() or "->" in raw_arg:
            continue
        if '"' not in raw_arg:
            if local_exprs is None:
                local_exprs = _collect_local_sql_exprs(clean_text)
            arg_text = _resolve_arg_expr(raw_arg, local_exprs)
        else:
            arg_text = raw_arg
        if not _SQL_KEYWORD_RE.search(arg_text):
            continue
        if not _has_dynamic_concat(arg_text, safe_vars):
            continue
        if re.search(r"SAVEPOINT\s+\"", arg_text, re.IGNORECASE):
            continue

        start_line = clean_text.count("\n", 0, match.start()) + 1
        end_line = clean_text.count("\n", 0, end_idx) + 1
        snippet = source_text[match.start() : min(end_idx + 1, match.start() + 240)].strip()
        is_pragma = bool(re.search(r"PRAGMA\s+table_info", arg_text, re.IGNORECASE))
        is_tier1 = bool(
            re.search(
                r"VALUES\s*\(|'\s*\+|\+\s*'|=\s*\"\s*\+|-\s*\"\s*\+|\.formatted\(|String\.format\(",
                arg_text,
                re.IGNORECASE,
            )
            or bool(re.search(r"WHERE\s+[^\"]*\b[A-Za-z_]\w*\s*=\s*\"\s*\+", arg_text, re.IGNORECASE))
        )

        if is_pragma:
            pragma_mode = config.get("pragma_policy", {}).get("mode", "note")
            if pragma_mode == "suppress":
                continue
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

        findings.append(
            {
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
        )
    return findings
