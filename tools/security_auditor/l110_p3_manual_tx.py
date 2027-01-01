# 【模块职责】L110 P3 手工事务细粒度检测模块：检测缺 rollback、提前 return、连接泄漏与 WAL 钉住风险。
# 【上游入口与下游输出】被规范入口 l110_tx_atomicity_audit.py 复用，提供单文件/目录级 P3 精确行号检出与租约边界说明。
# 【线程模型与不变量】纯只读静态分析，仅依赖 Python 标准库与 l110_java_scan，不修改任何源码或数据库。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整 P3 规则后运行 test_l110_tx_atomicity_audit.py 验证正负样本与真实源码证据。
from __future__ import annotations

from collections import Counter
from dataclasses import asdict, dataclass
from pathlib import Path
import re

from l110_java_scan import (
    MethodInfo,
    extract_methods,
    find_matching_delim,
    line_at,
    strip_comments_and_mask_strings,
)

RULE_MISSING_ROLLBACK = "L110_TX_MISSING_ROLLBACK"
RULE_EARLY_RETURN = "L110_TX_EARLY_RETURN_NO_ROLLBACK"
RULE_CONN_LEAK = "L110_CONN_LEAK_UNCLOSED"
RULE_WAL_PINNING = "L110_TX_WAL_PINNING_NESTED_IO"

P3_SEVERITY_ORDER = {"HIGH": 3, "MEDIUM": 2, "LOW": 1}
LEASE_BOUNDARY_NOTE = (
    "现状边界: DatabaseLease 在非复用租约 close() 时由 Database.release 触发物理关闭兜底，"
    "但该机制仅作退化回收，无法消除事务存活期间的 SQLite WAL checkpoint 钉住并会破坏读租约复用。"
)

SET_AUTOCOMMIT_FALSE_RE = re.compile(
    r"\b(?P<var>[A-Za-z_]\w*)\s*\.\s*setAutoCommit\s*\(\s*false\s*\)"
)
EXEC_BEGIN_RE = re.compile(
    r"\b(?P<var>[A-Za-z_]\w*)\s*\.\s*execute(?:Update)?\s*\(\s*\"(?P<sql>[^\"]+)\"\s*\)"
)
COMMIT_CALL_RE = re.compile(
    r"\.\s*commit\s*\(\s*\)|\.\s*execute(?:Update)?\s*\([^;\n]*\"COMMIT\b",
    re.IGNORECASE,
)
ROLLBACK_PATTERNS = re.compile(
    r"(?:\.\s*)?\brollback\s*\(|TransactionRollback\s*\.\s*(?:connection|statement)\s*\("
    r"|\brollbackReadOnly\s*\(|\.\s*execute(?:Update)?\s*\([^;\n]*\"ROLLBACK\b",
    re.IGNORECASE,
)
WRITE_SQL_HINT_RE = re.compile(
    r"BEGIN\s+(?:IMMEDIATE|EXCLUSIVE)|\b(?:INSERT|UPDATE|DELETE|CREATE|DROP|ALTER)\b"
    r"|\.executeUpdate\s*\(|\.executeBatch\s*\(",
    re.IGNORECASE,
)
DB_OPEN_RE = re.compile(
    r"(?:(?P<type>\bConnection\b|\bvar\b)\s+(?P<decl>[A-Za-z_]\w*)\s*=\s*"
    r"|(?P<assign>[A-Za-z_]\w*)\s*=\s*)?"
    r"(?P<expr>(?:(?:java\.sql\.)?DriverManager\s*\.\s*getConnection"
    r"|(?:[A-Za-z_]\w*\s*\.\s*)*?(?:db|database)\s*(?:\(\s*\))?\s*\.\s*open)\s*\()"
)
DB_HELPER_CALL_RE = re.compile(
    r"\b(?P<recv>[a-z][A-Za-z0-9_]*(?:Db|Dao|Store|Repository|Database))\s*\.\s*(?P<meth>[a-z][A-Za-z0-9_]*)\s*\("
)
NET_SEND_CALL_RE = re.compile(
    r"(?:\b(?P<recv>[A-Za-z_]\w*)\s*\.\s*)?"
    r"(?P<meth>send[A-Z]\w*|send|writeAndFlush|broadcast\w*|flushPacket\w*)\s*\("
)


@dataclass(frozen=True)
class P3Finding:
    rule_id: str
    severity: str
    file: str
    line: int
    class_name: str
    method_name: str
    message: str
    boundary_note: str = ""

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


def _find_manual_tx_starts(method: MethodInfo) -> list[tuple[int, str, str]]:
    """Return list of (relative_offset, var_name, kind) for manual transaction starts."""
    starts: list[tuple[int, str, str]] = []
    for m in SET_AUTOCOMMIT_FALSE_RE.finditer(method.body_masked):
        starts.append((m.start(), m.group("var"), "setAutoCommit(false)"))
    for m in EXEC_BEGIN_RE.finditer(method.body_code):
        sql = m.group("sql").strip()
        if re.match(r"^BEGIN\b", sql, re.IGNORECASE):
            starts.append((m.start(), m.group("var"), f'execute("{sql}")'))
    starts.sort(key=lambda item: item[0])
    return starts


def _is_autocloseable_tx_guard(class_methods: list[MethodInfo]) -> bool:
    if not class_methods:
        return False
    header = class_methods[0].class_header
    if "AutoCloseable" not in header:
        return False
    return any(m.name == "close" and ROLLBACK_PATTERNS.search(m.body_code) for m in class_methods)


def _delegates_to_rollback_helper(method: MethodInfo, rollback_helpers: set[str]) -> bool:
    for helper in rollback_helpers:
        if helper != method.name and re.search(rf"\b{re.escape(helper)}\s*\(", method.body_masked):
            return True
    return False


def _has_enclosing_finally_rollback(method: MethodInfo, offset: int) -> bool:
    """Return True if a try-block covering `offset` has a finally block containing rollback."""
    body = method.body_masked
    for m in re.finditer(r"\btry\b", body):
        if m.start() > offset:
            break
        brace = _find_try_body_brace(body, m.end())
        if brace < 0:
            continue
        try_end = find_matching_delim(body, brace)
        if not (brace < offset < try_end):
            continue
        fin_block = _find_finally_block_after(body, try_end)
        if fin_block and ROLLBACK_PATTERNS.search(method.body_code[fin_block[0] : fin_block[1]]):
            return True
    return False


def _find_try_body_brace(body: str, pos: int) -> int:
    n = len(body)
    while pos < n and body[pos] in " \t\r\n":
        pos += 1
    if pos < n and body[pos] == "(":
        close_paren = find_matching_delim(body, pos, "(", ")")
        if close_paren < 0:
            return -1
        pos = close_paren + 1
        while pos < n and body[pos] in " \t\r\n":
            pos += 1
    return pos if pos < n and body[pos] == "{" else -1


def _find_finally_block_after(body: str, try_end: int) -> tuple[int, int] | None:
    pos = try_end + 1
    n = len(body)
    while pos < n:
        while pos < n and body[pos] in " \t\r\n":
            pos += 1
        if body[pos : pos + 5] == "catch":
            paren = body.find("(", pos + 5)
            close_p = find_matching_delim(body, paren, "(", ")") if paren >= 0 else -1
            brace = body.find("{", close_p + 1) if close_p >= 0 else -1
            end_b = find_matching_delim(body, brace) if brace >= 0 else -1
            if end_b < 0:
                return None
            pos = end_b + 1
            continue
        if body[pos : pos + 7] == "finally":
            brace = body.find("{", pos + 7)
            end_b = find_matching_delim(body, brace) if brace >= 0 else -1
            return (brace, end_b) if end_b >= 0 else None
        return None
    return None


def _check_manual_transactions(
    method: MethodInfo,
    full_source: str,
    rollback_helpers: set[str],
    commit_and_rollback_helpers: set[str],
    is_tx_guard_class: bool,
) -> list[P3Finding]:
    findings: list[P3Finding] = []
    if is_tx_guard_class:
        return findings
    starts = _find_manual_tx_starts(method)
    if not starts:
        return findings

    has_rollback = bool(ROLLBACK_PATTERNS.search(method.body_code)) or _delegates_to_rollback_helper(
        method, rollback_helpers
    )
    tx_offset, tx_var, tx_kind = starts[0]
    tx_line = line_at(full_source, method.body_start_offset + tx_offset)
    if not has_rollback:
        is_write = bool(WRITE_SQL_HINT_RE.search(method.body_code))
        severity = "HIGH" if is_write else "MEDIUM"
        findings.append(
            P3Finding(
                rule_id=RULE_MISSING_ROLLBACK,
                severity=severity,
                file=method.file,
                line=tx_line,
                class_name=method.class_name,
                method_name=method.name,
                message=(
                    f"手工事务 {tx_kind} 缺失配对 rollback()/TransactionRollback/rollbackReadOnly()，"
                    f"异常退出时事务无法显式回滚"
                ),
                boundary_note=LEASE_BOUNDARY_NOTE,
            )
        )

    findings.extend(
        _check_early_returns(
            method, full_source, tx_offset, tx_kind, rollback_helpers, commit_and_rollback_helpers
        )
    )
    findings.extend(_check_wal_pinning(method, full_source, tx_offset, tx_var))
    return findings


def _check_early_returns(
    method: MethodInfo,
    full_source: str,
    tx_offset: int,
    tx_kind: str,
    rollback_helpers: set[str],
    commit_and_rollback_helpers: set[str],
) -> list[P3Finding]:
    findings: list[P3Finding] = []
    commit_match = COMMIT_CALL_RE.search(method.body_code, tx_offset)
    window_end = commit_match.start() if commit_match else len(method.body_masked)
    if commit_match is None and _has_enclosing_finally_rollback(method, tx_offset):
        return findings

    for ret in re.finditer(r"\breturn\b", method.body_masked[tx_offset:window_end]):
        ret_offset = tx_offset + ret.start()
        if _has_enclosing_finally_rollback(method, ret_offset):
            continue
        if _branch_terminates_tx_before(method.body_code, tx_offset, ret_offset):
            continue
        if _return_delegates_rollback(method, ret_offset, rollback_helpers):
            continue
        if _delegates_commit_and_rollback_before(
            method, tx_offset, ret_offset, commit_and_rollback_helpers
        ):
            continue
        if _inside_lambda_block(method.body_masked, tx_offset, ret_offset):
            continue
        ret_line = line_at(full_source, method.body_start_offset + ret_offset)
        findings.append(
            P3Finding(
                rule_id=RULE_EARLY_RETURN,
                severity="HIGH",
                file=method.file,
                line=ret_line,
                class_name=method.class_name,
                method_name=method.name,
                message=(
                    f"在手工事务 {tx_kind} 与 commit() 之间存在提前 return 分支，"
                    f"未先执行 commit()/rollback() 且无 finally 回滚保护"
                ),
                boundary_note=LEASE_BOUNDARY_NOTE,
            )
        )
    return findings


def _delegates_commit_and_rollback_before(
    method: MethodInfo,
    tx_offset: int,
    ret_offset: int,
    commit_and_rollback_helpers: set[str],
) -> bool:
    """Return True if a helper that handles both COMMIT and ROLLBACK is invoked between tx_offset and ret_offset."""
    if not commit_and_rollback_helpers:
        return False
    segment = method.body_masked[tx_offset:ret_offset]
    for helper in commit_and_rollback_helpers:
        if helper != method.name and re.search(rf"\b{re.escape(helper)}\s*\(", segment):
            return True
    return False


def _return_delegates_rollback(
    method: MethodInfo, ret_offset: int, rollback_helpers: set[str]
) -> bool:
    if not rollback_helpers:
        return False
    semi = method.body_masked.find(";", ret_offset)
    ret_stmt = method.body_masked[ret_offset : semi if semi > ret_offset else len(method.body_masked)]
    for helper in rollback_helpers:
        if helper != method.name and re.search(rf"\b{re.escape(helper)}\s*\(", ret_stmt):
            return True
    return False


def _branch_terminates_tx_before(body_code: str, tx_offset: int, ret_offset: int) -> bool:
    """Return True if the same innermost block calls commit() or rollback() before return."""
    block_start = body_code.rfind("{", tx_offset, ret_offset)
    segment_start = block_start + 1 if block_start >= tx_offset else tx_offset
    segment = body_code[segment_start:ret_offset]
    return bool(COMMIT_CALL_RE.search(segment) or ROLLBACK_PATTERNS.search(segment))


def _inside_lambda_block(body_masked: str, tx_offset: int, ret_offset: int) -> bool:
    prefix = body_masked[tx_offset:ret_offset]
    arrow_idx = prefix.rfind("->")
    if arrow_idx < 0:
        return False
    after_arrow = prefix[arrow_idx + 2 :]
    return after_arrow.count("{") > after_arrow.count("}")


def _check_wal_pinning(
    method: MethodInfo, full_source: str, tx_offset: int, tx_var: str
) -> list[P3Finding]:
    commit_match = COMMIT_CALL_RE.search(method.body_code, tx_offset)
    window_end = commit_match.start() if commit_match else len(method.body_masked)
    window = method.body_masked[tx_offset:window_end]
    conn_vars = {tx_var}
    for m in DB_OPEN_RE.finditer(method.body_masked[:tx_offset]):
        var = m.group("decl") or m.group("assign")
        if var:
            conn_vars.add(var)

    reasons: list[str] = []
    first_hit_offset: int | None = None

    for m in DB_OPEN_RE.finditer(window):
        first_hit_offset = m.start() if first_hit_offset is None else min(first_hit_offset, m.start())
        reasons.append(f"事务内嵌套开启连接 `{m.group('expr').strip()})`")

    for m in DB_HELPER_CALL_RE.finditer(window):
        args = _extract_call_args(window, m.end() - 1)
        if not any(re.search(rf"\b{re.escape(v)}\b", args) for v in conn_vars):
            first_hit_offset = m.start() if first_hit_offset is None else min(first_hit_offset, m.start())
            reasons.append(f"事务内调用独立库辅助方法 `{m.group('recv')}.{m.group('meth')}(...)`")

    for m in NET_SEND_CALL_RE.finditer(window):
        recv = m.group("recv") or ""
        meth = m.group("meth")
        if recv in {"log", "logger", "LOG", "LOGGER"}:
            continue
        first_hit_offset = m.start() if first_hit_offset is None else min(first_hit_offset, m.start())
        call_label = f"{recv}.{meth}(...)" if recv else f"{meth}(...)"
        reasons.append(f"事务内执行网络发包/长耗时 I/O `{call_label}`")

    if not reasons or first_hit_offset is None:
        return []
    hit_line = line_at(full_source, method.body_start_offset + tx_offset + first_hit_offset)
    unique_reasons = list(dict.fromkeys(reasons))
    return [
        P3Finding(
            rule_id=RULE_WAL_PINNING,
            severity="HIGH",
            file=method.file,
            line=hit_line,
            class_name=method.class_name,
            method_name=method.name,
            message="手工事务存活期间存在 WAL checkpoint 钉住风险: " + "；".join(unique_reasons),
            boundary_note=LEASE_BOUNDARY_NOTE,
        )
    ]


def _extract_call_args(text: str, open_paren_idx: int) -> str:
    close_idx = find_matching_delim(text, open_paren_idx, "(", ")")
    return text[open_paren_idx + 1 : close_idx] if close_idx > open_paren_idx else ""


def _check_connection_leaks(method: MethodInfo, full_source: str) -> list[P3Finding]:
    """Detect db.open()/DriverManager.getConnection() outside try-with-resources and finally close."""
    if _returns_connection(method):
        return []
    findings: list[P3Finding] = []
    body = method.body_masked
    twr_spans = _collect_try_with_resources_spans(body)

    for m in DB_OPEN_RE.finditer(body):
        pos = m.start()
        if any(span_start <= pos <= span_end for span_start, span_end in twr_spans):
            continue
        var_name = m.group("decl") or m.group("assign")
        if var_name and _has_finally_close(body, pos, var_name):
            continue
        if _transfers_ownership_to_field(method, body, pos, var_name):
            continue
        hit_line = line_at(full_source, method.body_start_offset + pos)
        findings.append(
            P3Finding(
                rule_id=RULE_CONN_LEAK,
                severity="HIGH",
                file=method.file,
                line=hit_line,
                class_name=method.class_name,
                method_name=method.name,
                message=(
                    f"数据库连接 `{m.group('expr').strip()})` 未纳入 try-with-resources "
                    f"且缺少 finally close() 释放，存在连接泄漏风险"
                ),
            )
        )
    return findings


def _returns_connection(method: MethodInfo) -> bool:
    ret = method.return_type.strip()
    return ret == "Connection" or ret.endswith(".Connection")


def _collect_try_with_resources_spans(body: str) -> list[tuple[int, int]]:
    spans: list[tuple[int, int]] = []
    for m in re.finditer(r"\btry\s*\(", body):
        open_p = m.end() - 1
        close_p = find_matching_delim(body, open_p, "(", ")")
        if close_p > open_p:
            spans.append((open_p, close_p))
    return spans


def _has_finally_close(body: str, open_pos: int, var_name: str) -> bool:
    close_re = re.compile(rf"\b{re.escape(var_name)}\s*\.\s*close\s*\(\s*\)")
    for m in re.finditer(r"\bfinally\s*\{", body):
        if m.start() < open_pos:
            continue
        end_b = find_matching_delim(body, m.end() - 1)
        if end_b > m.end() and close_re.search(body[m.end() : end_b]):
            return True
    return False


def _transfers_ownership_to_field(
    method: MethodInfo, body: str, open_pos: int, var_name: str | None
) -> bool:
    """Exclude constructors/initializers storing Connection into a class field."""
    if method.name == method.class_name:
        return True
    if not var_name:
        return False
    return bool(re.search(rf"\b(?:this\.)?[A-Za-z_]\w*\s*=\s*{re.escape(var_name)}\s*;", body[open_pos:]))


def audit_source(source: str, file_path: str = "<memory>") -> list[P3Finding]:
    """Audit a single Java source string for P3 manual tx / connection leak / WAL pinning."""
    no_comments, masked = strip_comments_and_mask_strings(source)
    methods = extract_methods(file_path, no_comments, masked)
    by_class: dict[str, list[MethodInfo]] = {}
    for method in methods:
        by_class.setdefault(method.class_name, []).append(method)

    findings: list[P3Finding] = []
    for class_methods in by_class.values():
        is_tx_guard = _is_autocloseable_tx_guard(class_methods)
        rollback_helpers = {
            m.name for m in class_methods if ROLLBACK_PATTERNS.search(m.body_code)
        }
        commit_and_rollback_helpers = {
            m.name
            for m in class_methods
            if ROLLBACK_PATTERNS.search(m.body_code) and COMMIT_CALL_RE.search(m.body_code)
        }
        for method in class_methods:
            findings.extend(
                _check_manual_transactions(
                    method, no_comments, rollback_helpers, commit_and_rollback_helpers, is_tx_guard
                )
            )
            findings.extend(_check_connection_leaks(method, no_comments))

    findings.sort(
        key=lambda item: (item.file, item.line, -P3_SEVERITY_ORDER.get(item.severity, 0), item.rule_id)
    )
    return findings


def audit_paths(paths: list[Path]) -> list[P3Finding]:
    java_files: list[Path] = []
    for path in paths:
        if path.is_dir():
            java_files.extend(sorted(path.rglob("*.java")))
        elif path.is_file() and path.suffix == ".java":
            java_files.append(path)
    findings: list[P3Finding] = []
    for java_file in java_files:
        text = java_file.read_text(encoding="utf-8", errors="replace")
        findings.extend(audit_source(text, java_file.as_posix()))
    return findings


def summarize_findings(findings: list[P3Finding]) -> dict[str, object]:
    by_severity = Counter(item.severity for item in findings)
    by_rule = Counter(item.rule_id for item in findings)
    return {
        "total": len(findings),
        "by_severity": {lvl: by_severity.get(lvl, 0) for lvl in ("HIGH", "MEDIUM", "LOW")},
        "by_rule": dict(sorted(by_rule.items())),
        "findings": [item.to_dict() for item in findings],
    }


def format_text_report(findings: list[P3Finding]) -> str:
    summary = summarize_findings(findings)
    sev = summary["by_severity"]
    lines = [
        f"L110 Transaction Atomicity Audit: total={summary['total']} "
        f"(HIGH={sev['HIGH']}, MEDIUM={sev['MEDIUM']}, LOW={sev['LOW']})"
    ]
    for item in findings:
        lines.append(
            f"[{item.severity}] {item.rule_id} {item.file}:{item.line} "
            f"({item.class_name}.{item.method_name}) - {item.message}"
        )
        if item.boundary_note:
            lines.append(f"    {item.boundary_note}")
    return "\n".join(lines)
