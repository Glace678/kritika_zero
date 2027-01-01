# 【模块职责】扫描协议层 Java 源码中的 IEEE-754 浮点位转换，识别非有限透传与先写后验风险。
# 【上游入口与下游输出】由 l105_struct_alignment_checker_pr1453 调用，输入目录或文件，输出结构化风险统计与明细。
# 【线程模型与不变量】纯静态只读分析，不修改任何源码文件；词法掩码严格保留换行以确保行号精确。
# 【安全修改指南】新增校验白名单或规则前先在 test_l105_struct_alignment_checker_pr1453.py 补齐正反样本并执行 pytest。

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import re

FLOAT_BIT_APIS: dict[str, tuple[str, str]] = {
    "Float.intBitsToFloat": ("read", "float"),
    "Float.floatToIntBits": ("write", "float"),
    "Float.floatToRawIntBits": ("write", "float"),
    "Double.longBitsToDouble": ("read", "double"),
    "Double.doubleToLongBits": ("write", "double"),
    "Double.doubleToRawLongBits": ("write", "double"),
}

FLOAT_BIT_CALL_RE = re.compile(
    r"\b(Float\.(?:intBitsToFloat|floatToIntBits|floatToRawIntBits)"
    r"|Double\.(?:longBitsToDouble|doubleToLongBits|doubleToRawLongBits))\s*\("
)

FINITE_CHECK_RE = re.compile(
    r"\b(Float\.isFinite|Double\.isFinite|NpcSpawnFieldRules\.finite)\s*\("
)

TYPE_DECL_RE = re.compile(r"\b(class|interface|enum|record)\s+[A-Za-z_$][\w$]*")
IDENT_BEFORE_PAREN_RE = re.compile(r"([A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*)\s*$")
THROWS_CLAUSE_RE = re.compile(r"^\s*(?:throws\s+[A-Za-z0-9_$,.\s]+)?\{")
ASSIGN_LHS_RE = re.compile(
    r"(?:^|[;{},)\s])(?:final\s+)?(?:(?:float|double|var)\s+)?"
    r"([A-Za-z_$][\w$]*)\s*(?<![=!<>])=(?!=)\s*(?:\(\s*)*$"
)

CONTROL_KEYWORDS = frozenset(
    {"if", "for", "while", "switch", "catch", "synchronized", "try", "return", "throw", "new", "assert", "record"}
)

RISK_UNVALIDATED = "UNVALIDATED_FLOAT_BITS"
RISK_WRITE_BEFORE_CHECK = "WRITE_BEFORE_FINITE_CHECK"


@dataclass(frozen=True)
class MethodScope:
    name: str
    body_start: int
    body_end: int
    start_line: int
    end_line: int


def _skip_line_comment(source: str, idx: int, out: list[str]) -> int:
    length = len(source)
    while idx < length and source[idx] != "\n":
        out.append(" ")
        idx += 1
    return idx


def _skip_block_comment(source: str, idx: int, out: list[str]) -> int:
    length = len(source)
    out.append(" ")
    out.append(" ")
    idx += 2
    while idx < length:
        if source[idx] == "*" and idx + 1 < length and source[idx + 1] == "/":
            out.append(" ")
            out.append(" ")
            return idx + 2
        out.append("\n" if source[idx] == "\n" else " ")
        idx += 1
    return idx


def _skip_text_block(source: str, idx: int, out: list[str]) -> int:
    length = len(source)
    out.extend([" ", " ", " "])
    idx += 3
    while idx < length:
        if source[idx : idx + 3] == '"""':
            out.extend([" ", " ", " "])
            return idx + 3
        out.append("\n" if source[idx] == "\n" else " ")
        idx += 1
    return idx


def _skip_quoted_literal(source: str, idx: int, quote: str, out: list[str]) -> int:
    length = len(source)
    out.append(" ")
    idx += 1
    while idx < length:
        ch = source[idx]
        if ch == "\\" and idx + 1 < length:
            out.append(" ")
            out.append("\n" if source[idx + 1] == "\n" else " ")
            idx += 2
            continue
        out.append("\n" if ch == "\n" else " ")
        idx += 1
        if ch == quote:
            return idx
    return idx


def mask_java_source(source: str) -> str:
    """屏蔽注释与字符串/字符字面量，严格保留换行符与字符偏移。"""
    out: list[str] = []
    idx = 0
    length = len(source)
    while idx < length:
        pair = source[idx : idx + 2]
        if pair == "//":
            idx = _skip_line_comment(source, idx, out)
            continue
        if pair == "/*":
            idx = _skip_block_comment(source, idx, out)
            continue
        if source[idx : idx + 3] == '"""':
            idx = _skip_text_block(source, idx, out)
            continue
        if source[idx] in ('"', "'"):
            idx = _skip_quoted_literal(source, idx, source[idx], out)
            continue
        out.append(source[idx])
        idx += 1
    return "".join(out)


def _line_number_at(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def _find_matching(text: str, open_idx: int, open_ch: str, close_ch: str) -> int:
    depth = 0
    idx = open_idx
    length = len(text)
    while idx < length:
        ch = text[idx]
        if ch == open_ch:
            depth += 1
            idx += 1
            continue
        if ch == close_ch:
            depth -= 1
            if depth == 0:
                return idx
        idx += 1
    return -1


def _extract_method_name(text: str, paren_idx: int) -> str | None:
    prefix = text[max(0, paren_idx - 120) : paren_idx]
    match = IDENT_BEFORE_PAREN_RE.search(prefix)
    if not match:
        return None
    full_name = match.group(1)
    if "." in full_name:
        return None
    if full_name in CONTROL_KEYWORDS:
        return None
    return full_name


def _scan_region_for_methods(
    masked: str, start: int, end: int, scopes: list[MethodScope]
) -> None:
    idx = start
    while idx < end:
        type_match = TYPE_DECL_RE.match(masked, idx)
        if type_match:
            brace_idx = masked.find("{", type_match.end(), end)
            if brace_idx == -1:
                idx = type_match.end()
                continue
            close_idx = _find_matching(masked, brace_idx, "{", "}")
            if close_idx == -1 or close_idx > end:
                return
            _scan_region_for_methods(masked, brace_idx + 1, close_idx, scopes)
            idx = close_idx + 1
            continue
        if masked[idx] != "(":
            idx += 1
            continue
        idx = _try_consume_method(masked, idx, end, scopes)


def _try_consume_method(
    masked: str, paren_idx: int, end: int, scopes: list[MethodScope]
) -> int:
    close_paren = _find_matching(masked, paren_idx, "(", ")")
    if close_paren == -1 or close_paren >= end:
        return paren_idx + 1
    method_name = _extract_method_name(masked, paren_idx)
    if not method_name:
        return paren_idx + 1
    throws_match = THROWS_CLAUSE_RE.match(masked[close_paren + 1 : end])
    if not throws_match:
        return paren_idx + 1
    brace_idx = close_paren + 1 + throws_match.end() - 1
    close_brace = _find_matching(masked, brace_idx, "{", "}")
    if close_brace == -1 or close_brace > end:
        return paren_idx + 1
    scopes.append(
        MethodScope(
            name=method_name,
            body_start=brace_idx,
            body_end=close_brace,
            start_line=_line_number_at(masked, brace_idx),
            end_line=_line_number_at(masked, close_brace),
        )
    )
    return close_brace + 1


def extract_method_scopes(masked: str) -> list[MethodScope]:
    """递归提取 Java 源码中全部类/记录/枚举体的方法作用域。"""
    scopes: list[MethodScope] = []
    _scan_region_for_methods(masked, 0, len(masked), scopes)
    return scopes


def _check_precision_of(api_name: str) -> set[str]:
    if api_name == "Float.isFinite":
        return {"float"}
    if api_name == "Double.isFinite":
        return {"double"}
    if api_name == "NpcSpawnFieldRules.finite":
        return {"float"}
    return set()


def collect_finite_wrappers(
    masked: str, scopes: list[MethodScope]
) -> dict[str, set[str]]:
    """收集同文件内具备有限性校验的包装方法名及其保护精度。"""
    wrappers: dict[str, set[str]] = {}
    for scope in scopes:
        body = masked[scope.body_start : scope.body_end + 1]
        precisions: set[str] = set()
        for match in FINITE_CHECK_RE.finditer(body):
            precisions.update(_check_precision_of(match.group(1)))
        if precisions:
            existing = wrappers.setdefault(scope.name, set())
            existing.update(precisions)
    return wrappers


def _find_enclosing_call(masked: str, call_start: int) -> str | None:
    depth = 0
    idx = call_start - 1
    while idx >= 0:
        ch = masked[idx]
        if ch == ")":
            depth += 1
            idx -= 1
            continue
        if ch == "(" and depth == 0:
            prefix = masked[max(0, idx - 120) : idx]
            match = IDENT_BEFORE_PAREN_RE.search(prefix)
            return match.group(1) if match else None
        if ch == "(":
            depth -= 1
            idx -= 1
            continue
        if ch in (";", "{", "}") and depth == 0:
            return None
        idx -= 1
    return None


def _is_protected_by_wrapper(
    enclosing_call: str | None, precision: str, wrappers: dict[str, set[str]]
) -> bool:
    if not enclosing_call:
        return False
    if precision in _check_precision_of(enclosing_call):
        return True
    simple_name = enclosing_call.rsplit(".", 1)[-1]
    return precision in wrappers.get(simple_name, set())


def _find_scope_for_offset(
    scopes: list[MethodScope], offset: int
) -> MethodScope | None:
    for scope in scopes:
        if scope.body_start <= offset <= scope.body_end:
            return scope
    return None


def _normalize_expr(expr: str) -> str | None:
    text = expr.strip()
    while text.startswith("(") and text.endswith(")"):
        if _find_matching(text, 0, "(", ")") != len(text) - 1:
            break
        text = text[1:-1].strip()
    return re.sub(r"\s+", "", text) or None


def _extract_call_args(masked: str, open_paren: int) -> set[str]:
    close_paren = _find_matching(masked, open_paren, "(", ")")
    if close_paren == -1:
        return set()
    arg_text = masked[open_paren + 1 : close_paren]
    parts: list[str] = []
    depth = 0
    start = 0
    for idx, ch in enumerate(arg_text):
        if ch in "([{":
            depth += 1
            continue
        if ch in ")]}":
            depth = max(0, depth - 1)
            continue
        if ch == "," and depth == 0:
            parts.append(arg_text[start:idx])
            start = idx + 1
    parts.append(arg_text[start:])
    return {norm for part in parts if (norm := _normalize_expr(part))}


def _extract_target_expr(
    masked: str, scope: MethodScope | None, call_start: int, call_end: int, direction: str
) -> str | None:
    if direction == "write":
        close_paren = _find_matching(masked, call_end - 1, "(", ")")
        return _normalize_expr(masked[call_end:close_paren]) if close_paren != -1 else None
    lower_bound = scope.body_start + 1 if scope else 0
    stmt_start = lower_bound
    depth = 0
    for idx in range(call_start - 1, lower_bound - 1, -1):
        ch = masked[idx]
        if ch == ")":
            depth += 1
            continue
        if ch == "(":
            depth = max(0, depth - 1)
            continue
        if ch in ";{}" and depth == 0:
            stmt_start = idx + 1
            break
    match = ASSIGN_LHS_RE.search(masked[stmt_start:call_start])
    if not match or match.group(1) in CONTROL_KEYWORDS:
        return None
    return match.group(1)


def _collect_scope_checks(
    masked: str, scope: MethodScope, precision: str, wrappers: dict[str, set[str]]
) -> list[tuple[int, set[str]]]:
    body = masked[scope.body_start : scope.body_end + 1]
    checks: list[tuple[int, set[str]]] = []
    patterns = [FINITE_CHECK_RE]
    wrapper_names = sorted(n for n, precs in wrappers.items() if precision in precs and n != scope.name)
    if wrapper_names:
        patterns.append(re.compile(r"\b(?:" + "|".join(re.escape(n) for n in wrapper_names) + r")\s*\("))
    for pattern in patterns:
        for match in pattern.finditer(body):
            if pattern is FINITE_CHECK_RE and precision not in _check_precision_of(match.group(1)):
                continue
            line_no = _line_number_at(masked, scope.body_start + match.start())
            checks.append((line_no, _extract_call_args(masked, scope.body_start + match.end() - 1)))
    return checks


def _classify_call(
    direction: str,
    call_line: int,
    protected_by_wrapper: bool,
    target_expr: str | None,
    scope_checks: list[tuple[int, set[str]]],
) -> tuple[str | None, int | None]:
    if protected_by_wrapper:
        return None, None
    matched = [line for line, args in scope_checks if target_expr and target_expr in args]
    if direction == "read":
        return (None, None) if any(line >= call_line for line in matched) else (RISK_UNVALIDATED, None)
    if any(line <= call_line for line in matched):
        return None, None
    later = [line for line in matched if line > call_line]
    return (RISK_WRITE_BEFORE_CHECK, min(later)) if later else (RISK_UNVALIDATED, None)


def _format_finding(
    rel_file: str,
    call_line: int,
    method_name: str,
    api_name: str,
    direction: str,
    precision: str,
    risk_type: str,
    validation_line: int | None,
) -> dict[str, object]:
    if risk_type == RISK_WRITE_BEFORE_CHECK:
        detail = (
            f"写路径在第 {call_line} 行执行 {api_name}，但有限性校验延迟至第 {validation_line} 行"
        )
    else:
        detail = f"方法 {method_name} 中调用 {api_name} 缺少匹配的有限性校验"
    finding: dict[str, object] = {
        "file": rel_file,
        "line": call_line,
        "method": method_name,
        "api": api_name,
        "direction": direction,
        "precision": precision,
        "risk_type": risk_type,
        "detail": detail,
    }
    if validation_line is not None:
        finding["validation_line"] = validation_line
    return finding


def audit_java_source(source: str, rel_file: str) -> dict[str, object]:
    """对单份 Java 源码执行浮点位转换静态审计并返回明细与计数。"""
    masked = mask_java_source(source)
    scopes = extract_method_scopes(masked)
    wrappers = collect_finite_wrappers(masked, scopes)
    findings: list[dict[str, object]] = []
    total_calls = 0
    protected_count = 0

    for match in FLOAT_BIT_CALL_RE.finditer(masked):
        total_calls += 1
        api_name = match.group(1)
        direction, precision = FLOAT_BIT_APIS[api_name]
        call_line = _line_number_at(masked, match.start())
        scope = _find_scope_for_offset(scopes, match.start())
        enclosing_call = _find_enclosing_call(masked, match.start())
        wrapped = _is_protected_by_wrapper(enclosing_call, precision, wrappers)
        target_expr = _extract_target_expr(
            masked, scope, match.start(), match.end(), direction
        )
        scope_checks = (
            _collect_scope_checks(masked, scope, precision, wrappers) if scope else []
        )
        risk_type, validation_line = _classify_call(
            direction, call_line, wrapped, target_expr, scope_checks
        )
        if risk_type is None:
            protected_count += 1
            continue
        method_name = scope.name if scope else "<module>"
        findings.append(
            _format_finding(
                rel_file,
                call_line,
                method_name,
                api_name,
                direction,
                precision,
                risk_type,
                validation_line,
            )
        )

    return {
        "total_calls": total_calls,
        "protected_count": protected_count,
        "findings": findings,
    }


def audit_java_directory(
    target_dir: Path, base_dir: Path | None = None
) -> dict[str, object]:
    """递归扫描目录下全部 .java 文件，汇总浮点风险统计与明细。"""
    resolved_target = target_dir.resolve()
    resolved_base = base_dir.resolve() if base_dir else resolved_target
    java_files = sorted(resolved_target.rglob("*.java"))
    all_findings: list[dict[str, object]] = []
    total_calls = 0
    protected_count = 0

    for java_file in java_files:
        try:
            rel_file = java_file.relative_to(resolved_base).as_posix()
        except ValueError:
            rel_file = java_file.as_posix()
        source = java_file.read_text(encoding="utf-8")
        result = audit_java_source(source, rel_file)
        total_calls += int(result["total_calls"])
        protected_count += int(result["protected_count"])
        all_findings.extend(result["findings"])

    all_findings.sort(key=lambda item: (item["file"], item["line"], item["api"]))
    unprotected_count = sum(
        1 for item in all_findings if item["risk_type"] == RISK_UNVALIDATED
    )
    write_before_count = sum(
        1 for item in all_findings if item["risk_type"] == RISK_WRITE_BEFORE_CHECK
    )

    return {
        "scanned_files": len(java_files),
        "total_float_bit_calls": total_calls,
        "protected_float_count": protected_count,
        "unprotected_float_count": unprotected_count,
        "write_before_validate_count": write_before_count,
        "by_risk_type": {
            RISK_UNVALIDATED: unprotected_count,
            RISK_WRITE_BEFORE_CHECK: write_before_count,
        },
        "findings": all_findings,
    }
