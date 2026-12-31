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

    safe_vars = set(_CONST_DEF_RE.findall(source_text))
    safe_vars.update(_ALLOWLIST_RE.findall(source_text))
    safe_vars.update(_NCOPIES_RE.findall(source_text))

    for match in _SINK_RE.finditer(source_text):
        recv = match.group("recv")
        method = match.group("method")
        if recv.split(".")[-1] in non_sql_names:
            continue
        arg_text, end_idx = _extract_balanced_call(source_text, match.end() - 1)
        if not arg_text.strip() or "->" in arg_text:
            continue
        if not _SQL_KEYWORD_RE.search(arg_text):
            continue
        if not _has_dynamic_concat(arg_text, safe_vars):
            continue
        if re.search(r"SAVEPOINT\s+\"", arg_text, re.IGNORECASE):
            continue

        start_line = source_text.count("\n", 0, match.start()) + 1
        end_line = source_text.count("\n", 0, end_idx) + 1
        snippet = source_text[match.start() : min(end_idx + 1, match.start() + 240)].strip()
        is_pragma = bool(re.search(r"PRAGMA\s+table_info", arg_text, re.IGNORECASE))
        is_tier1 = bool(
            re.search(r"VALUES\s*\(|'\s*\+|\+\s*'|=\s*\"\s*\+|-\s*\"\s*\+|\.formatted\(|String\.format\(", arg_text, re.IGNORECASE)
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
