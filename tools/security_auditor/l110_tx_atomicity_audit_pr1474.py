# 【模块职责】L110 事务原子性静态审计器，检出自动提交多语句、无事务读检写与跨连接 TOCTOU 并过滤单语句守卫。
# 【上游入口与下游输出】扫描 server-source/src/main/java 或指定夹具目录，输出分级告警、修复建议及 JSON 报告。
# 【线程模型与不变量】纯只读静态分析，不修改任何源码或数据库；单语句原子守卫与 WriteTxn 二阶段重检不报高危。
# 【安全修改指南】增改规则或资产表清单后须运行 pytest tools/security_auditor/test_l110_tx_atomicity_audit_pr1474.py 验证。

"""L110 transaction atomicity auditor: TOCTOU, auto-commit multi-DML, and atomic guard filter."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import sys

if str(Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from l110_audit_models import (
    AuditReport,
    ConnEvent,
    Finding,
    GuardFilterRecord,
    MethodSummary,
    is_asset_table,
)
from l110_java_parser import (
    DML_KINDS,
    CodeScope,
    MethodInfo,
    SqlStmt,
    parse_java_file,
    strip_comments_and_extract_strings,
)


EXEC_UPDATE_CHECK_RE = re.compile(
    r"executeUpdate\s*\(\s*\)\s*(?:==|!=|>=|<=|>|<)"
    r"|\b(?:updated|affected|rows|changed|inserted)\s*(?:==|!=|>=|<=|>|<)",
    re.IGNORECASE,
)

IF_BRANCH_RE = re.compile(r"\bif\s*\(")


def _in_any_scope(pos: int, scopes: list[CodeScope]) -> bool:
    return any(sc.start <= pos <= sc.end for sc in scopes)


def _add_sql_to_summary(summary: MethodSummary, stmt: SqlStmt) -> None:
    if stmt.kind == "SELECT":
        summary.select_stmts.append(stmt)
        summary.select_tables.update(stmt.tables)
    elif stmt.kind in DML_KINDS:
        summary.dml_stmts.append(stmt)
        summary.dml_tables.update(stmt.tables)


def _build_method_summaries(methods: list[MethodInfo]) -> dict[str, MethodSummary]:
    """Pool direct SQL/connection facts by method name and propagate up to 2 hops."""
    summaries: dict[str, MethodSummary] = {}
    for m in methods:
        s = summaries.setdefault(m.name, MethodSummary(name=m.name))
        s.opens_conn = s.opens_conn or bool(m.conn_scopes)
        s.has_txn = s.has_txn or bool(m.txn_scopes)
        for stmt in m.sql_stmts:
            _add_sql_to_summary(s, stmt)
    for _ in range(2):
        _propagate_summaries_once(methods, summaries)
    return summaries


def _propagate_summaries_once(
    methods: list[MethodInfo], summaries: dict[str, MethodSummary]
) -> None:
    for m in methods:
        cur = summaries[m.name]
        for call in m.calls:
            callee = summaries.get(call.name)
            if callee is None:
                continue
            if callee.opens_conn:
                cur.opens_conn = True
            if callee.has_txn:
                cur.has_txn = True
            cur.select_tables.update(callee.select_tables)
            cur.dml_tables.update(callee.dml_tables)
            if not cur.select_stmts and callee.select_stmts:
                cur.select_stmts = list(callee.select_stmts)
            if not cur.dml_stmts and callee.dml_stmts:
                cur.dml_stmts = list(callee.dml_stmts)


def _collect_conn_events(
    method: MethodInfo, summaries: dict[str, MethodSummary], clean_source: str
) -> list[ConnEvent]:
    """Build ordered connection events (direct .open() scopes + 1-hop conn-opening calls)."""
    events: list[ConnEvent] = []
    stmts_by_scope = _assign_sql_to_scopes(method)
    for idx, scope in enumerate(method.conn_scopes):
        events.append(_build_direct_event(method, scope, stmts_by_scope[idx], summaries, clean_source))
    for call in method.calls:
        if call.passes_conn:
            continue
        callee = summaries.get(call.name)
        if callee is None or not callee.opens_conn:
            continue
        if not callee.select_stmts and not callee.dml_stmts:
            continue
        events.append(ConnEvent(
            pos=call.pos,
            line=call.line,
            is_direct=False,
            label=call.name,
            has_txn=callee.has_txn,
            selects=list(callee.select_stmts),
            dmls=list(callee.dml_stmts),
            unwrapped_selects=[] if callee.has_txn else list(callee.select_stmts),
            unwrapped_dmls=[] if callee.has_txn else list(callee.dml_stmts),
            select_tables=set(callee.select_tables),
            dml_tables=set(callee.dml_tables),
        ))
    events.sort(key=lambda e: e.pos)
    return events


def _assign_sql_to_scopes(method: MethodInfo) -> list[list[SqlStmt]]:
    """Assign each SQL literal in method to its enclosing or immediately following conn_scope."""
    buckets: list[list[SqlStmt]] = [[] for _ in method.conn_scopes]
    if not method.conn_scopes:
        return buckets
    for stmt in method.sql_stmts:
        assigned = False
        for idx, scope in enumerate(method.conn_scopes):
            if scope.start <= stmt.start <= scope.end:
                buckets[idx].append(stmt)
                assigned = True
                break
        if assigned:
            continue
        for idx, scope in enumerate(method.conn_scopes):
            if stmt.end <= scope.start:
                buckets[idx].append(stmt)
                break
    return buckets


def _record_scope_stmt(event: ConnEvent, stmt: SqlStmt, in_txn: bool) -> None:
    if stmt.kind == "SELECT":
        event.selects.append(stmt)
        event.select_tables.update(stmt.tables)
        if not in_txn:
            event.unwrapped_selects.append(stmt)
    elif stmt.kind in DML_KINDS:
        event.dmls.append(stmt)
        event.dml_tables.update(stmt.tables)
        if not in_txn:
            event.unwrapped_dmls.append(stmt)


def _build_direct_event(
    method: MethodInfo,
    scope: CodeScope,
    scope_stmts: list[SqlStmt],
    summaries: dict[str, MethodSummary],
    clean_source: str,
) -> ConnEvent:
    scope_has_header_txn = any(
        (ts.start <= scope.start <= ts.end or (scope.start <= ts.start and ts.end == scope.end))
        for ts in method.txn_scopes
    )
    has_txn = any(ts.start <= scope.end and ts.end >= scope.start for ts in method.txn_scopes)
    event = ConnEvent(
        pos=scope.start,
        line=scope.line,
        is_direct=True,
        label="direct_open",
        has_txn=has_txn,
        selects=[],
        dmls=[],
        unwrapped_selects=[],
        unwrapped_dmls=[],
        select_tables=set(),
        dml_tables=set(),
        scope_text=clean_source[scope.start : scope.end + 1],
        scope_start=scope.start,
    )
    for stmt in scope_stmts:
        in_txn = _in_any_scope(stmt.start, method.txn_scopes) or (
            stmt.end <= scope.start and scope_has_header_txn
        )
        _record_scope_stmt(event, stmt, in_txn)
    _merge_conn_passing_calls(
        method, scope, summaries, event.selects, event.dmls,
        event.unwrapped_selects, event.unwrapped_dmls, event.select_tables, event.dml_tables,
    )
    return event


def _merge_conn_passing_calls(
    method: MethodInfo,
    scope: CodeScope,
    summaries: dict[str, MethodSummary],
    selects: list[SqlStmt],
    dmls: list[SqlStmt],
    unwrapped_selects: list[SqlStmt],
    unwrapped_dmls: list[SqlStmt],
    sel_tables: set[str],
    dml_tables: set[str],
) -> None:
    """Fold 1-hop helper calls that receive the open Connection into this connection event."""
    for call in method.calls:
        if not call.passes_conn or not (scope.start <= call.pos <= scope.end):
            continue
        callee = summaries.get(call.name)
        if callee is None:
            continue
        in_txn = _in_any_scope(call.pos, method.txn_scopes) or callee.has_txn
        selects.extend(callee.select_stmts)
        dmls.extend(callee.dml_stmts)
        sel_tables.update(callee.select_tables)
        dml_tables.update(callee.dml_tables)
        if not in_txn:
            unwrapped_selects.extend(callee.select_stmts)
            unwrapped_dmls.extend(callee.dml_stmts)


def _check_single_stmt_atomic_guard(
    method: MethodInfo, events: list[ConnEvent]
) -> GuardFilterRecord | None:
    """Recognize single-connection, single-DML atomic guards and exempt them from TOCTOU."""
    if len(events) != 1 or not events[0].is_direct:
        return None
    ev = events[0]
    if ev.selects or len(ev.dmls) != 1:
        return None
    dml = ev.dmls[0]
    if dml.has_where_guard:
        reason = "single_stmt_where_predicate_guard"
    elif dml.has_conflict_guard:
        reason = "single_stmt_conflict_or_ignore_guard"
    else:
        return None
    return GuardFilterRecord(
        file_path=method.file_path,
        class_name=method.class_name,
        method_name=method.name,
        line=dml.line,
        sql_kind=dml.kind,
        tables=dml.tables,
        guard_reason=reason,
    )


def _audit_method(
    method: MethodInfo,
    summaries: dict[str, MethodSummary],
    clean_source: str,
    report: AuditReport,
) -> None:
    """Apply L110 rules and guard filter to one parsed Java method."""
    events = _collect_conn_events(method, summaries, clean_source)
    if not events:
        return
    guard = _check_single_stmt_atomic_guard(method, events)
    if guard is not None:
        report.filtered_guards.append(guard)
        return
    multi_flagged = _check_autocommit_multi_dml(method, events, report)
    if not multi_flagged:
        _check_autocommit_read_check_write(method, events, report)
    if len(events) >= 2:
        _check_cross_connection_toctou(method, events, clean_source, report)


def _check_autocommit_multi_dml(
    method: MethodInfo, events: list[ConnEvent], report: AuditReport
) -> bool:
    flagged = False
    for ev in events:
        if not ev.is_direct or len(ev.unwrapped_dmls) < 2:
            continue
        tables = tuple(sorted({t for s in ev.unwrapped_dmls for t in s.tables}))
        asset = any(is_asset_table(t) for t in tables)
        kinds = "+".join(s.kind for s in ev.unwrapped_dmls[:4])
        report.findings.append(Finding(
            file_path=method.file_path,
            class_name=method.class_name,
            method_name=method.name,
            line=ev.line,
            rule_id="AUTOCOMMIT_MULTI_DML",
            severity="CRITICAL" if asset else "HIGH",
            tables=tables,
            is_asset_table=asset,
            summary=f"自动提交连接上执行 {len(ev.unwrapped_dmls)} 条无事务包裹 DML ({kinds})",
            remediation="使用 WriteTxn(BEGIN IMMEDIATE) 包裹同连接多条 DML（或将 DELETE+INSERT 改为事务内 UPSERT），消除中间态丢数据窗口。",
        ))
        flagged = True
    return flagged


def _check_autocommit_read_check_write(
    method: MethodInfo, events: list[ConnEvent], report: AuditReport
) -> None:
    for ev in events:
        if not ev.is_direct or not ev.unwrapped_selects or not ev.unwrapped_dmls:
            continue
        first_sel = min(ev.unwrapped_selects, key=lambda s: s.start)
        later_dmls = [d for d in ev.unwrapped_dmls if d.start > first_sel.start]
        if not later_dmls:
            continue
        if all(d.has_where_guard or d.has_conflict_guard for d in later_dmls):
            continue
        between_start = max(0, first_sel.end - ev.scope_start)
        between_end = max(between_start, later_dmls[0].start - ev.scope_start)
        if not IF_BRANCH_RE.search(ev.scope_text[between_start:between_end]):
            continue
        tables = tuple(sorted({t for s in later_dmls for t in s.tables}))
        asset = any(is_asset_table(t) for t in tables)
        report.findings.append(Finding(
            file_path=method.file_path,
            class_name=method.class_name,
            method_name=method.name,
            line=later_dmls[0].line,
            rule_id="AUTOCOMMIT_READ_CHECK_WRITE",
            severity="CRITICAL" if asset else "HIGH",
            tables=tables,
            is_asset_table=asset,
            summary="无事务包裹下先 SELECT 判断再执行未守卫 DML，存在并发 TOCTOU 扣减窗口",
            remediation="将读检写迁入 WriteTxn(BEGIN IMMEDIATE) 事务，或在单条 UPDATE 中使用 WHERE 余额/状态谓词原子守卫。",
        ))


def _is_two_phase_txn_recheck_safe(first: ConnEvent, second: ConnEvent) -> str:
    """Return downgrade reason if second phase is a WriteTxn with atomic re-check/guard."""
    if not (second.is_direct and second.has_txn):
        return ""
    has_insert_guard = any(
        d.is_insert_ignore_exists or d.is_conflict_do_nothing for d in second.dmls
    )
    if has_insert_guard and EXEC_UPDATE_CHECK_RE.search(second.scope_text):
        return "WriteTxn 内通过 INSERT OR IGNORE/ON CONFLICT DO NOTHING 配合 executeUpdate 校验兜底"
    if first.select_tables and first.select_tables.issubset(second.select_tables) and second.selects:
        return f"WriteTxn 内已对表 {','.join(sorted(first.select_tables))} 全量重检状态"
    return ""


SWITCH_CASE_BOUNDARY_RE = re.compile(r"\bcase\b[^;{}]*?(?:->|:)")


def _are_mutually_exclusive_branches(clean_source: str, pos1: int, pos2: int) -> bool:
    """Return True if pos1 and pos2 lie in different switch case arms."""
    if pos2 <= pos1:
        return False
    between = clean_source[pos1:pos2]
    return bool(SWITCH_CASE_BOUNDARY_RE.search(between))


def _check_cross_connection_toctou(
    method: MethodInfo, events: list[ConnEvent], clean_source: str, report: AuditReport
) -> None:
    """Detect cross-connection SELECT->DML/WriteTxn and auto-commit DML->SELECT readback."""
    for idx, first in enumerate(events):
        for second in events[idx + 1 :]:
            if _are_mutually_exclusive_branches(clean_source, first.pos, second.pos):
                continue
            if _emit_read_then_write(method, first, second, report):
                return
            if _emit_write_then_readback(method, first, second, report):
                return


def _emit_read_then_write(
    method: MethodInfo, first: ConnEvent, second: ConnEvent, report: AuditReport
) -> bool:
    has_read = bool(first.selects or first.select_tables)
    has_write = bool(second.dmls or second.dml_tables)
    if not (has_read and has_write):
        return False
    downgrade = _is_two_phase_txn_recheck_safe(first, second)
    tables = tuple(sorted(first.select_tables | second.dml_tables))
    asset = any(is_asset_table(t) for t in second.dml_tables)
    if downgrade:
        report.findings.append(Finding(
            file_path=method.file_path,
            class_name=method.class_name,
            method_name=method.name,
            line=second.line,
            rule_id="TWO_PHASE_TXN_RECHECK_DOWNGRADED",
            severity="INFO",
            tables=tables,
            is_asset_table=asset,
            summary="二阶段跨连接预检后在 WriteTxn 内完成原子重检/兜底（降级标注）",
            remediation="已具备事务内重检兜底；仅需保持事务内条件谓词与预检条件一致。",
            downgraded_reason=downgrade,
        ))
        return True
    report.findings.append(Finding(
        file_path=method.file_path,
        class_name=method.class_name,
        method_name=method.name,
        line=second.line,
        rule_id="CROSS_CONNECTION_TOCTOU",
        severity="CRITICAL" if asset else "HIGH",
        tables=tables,
        is_asset_table=asset,
        summary=f"跨连接先读后写 TOCTOU（连接 A:{first.label}@L{first.line} -> 连接 B:{second.label}@L{second.line}）",
        remediation="合并至单一连接并在 WriteTxn(BEGIN IMMEDIATE) 内完成读取与写入，或在事务内重检关键状态。",
    ))
    return True


def _emit_write_then_readback(
    method: MethodInfo, first: ConnEvent, second: ConnEvent, report: AuditReport
) -> bool:
    if first.has_txn or not first.unwrapped_dmls:
        return False
    if not (second.selects or second.select_tables):
        return False
    tables = tuple(sorted(first.dml_tables | second.select_tables))
    asset = any(is_asset_table(t) for t in first.dml_tables)
    report.findings.append(Finding(
        file_path=method.file_path,
        class_name=method.class_name,
        method_name=method.name,
        line=first.line,
        rule_id="CROSS_CONNECTION_TOCTOU",
        severity="CRITICAL" if asset else "HIGH",
        tables=tables,
        is_asset_table=asset,
        summary=f"自动提交写入后另开连接回读（连接 A:{first.label}@L{first.line} -> 连接 B:{second.label}@L{second.line}）",
        remediation="将写入与回读合并在同一连接及 WriteTxn(BEGIN IMMEDIATE) 内执行，避免并发回读看到跨事务状态。",
    ))
    return True


def audit_file(path: Path, report: AuditReport, base_dir: Path | None = None) -> None:
    """Audit a single Java file and append findings to report."""
    source = path.read_text(encoding="utf-8", errors="replace")
    report.scanned_files += 1
    if ".open(" not in source and "getConnection(" not in source:
        return
    rel = str(path.relative_to(base_dir)) if base_dir else str(path)
    clean_source, _ = strip_comments_and_extract_strings(source)
    methods = parse_java_file(rel, source)
    summaries = _build_method_summaries(methods)
    report.scanned_methods += len(methods)
    for method in methods:
        _audit_method(method, summaries, clean_source, report)


def audit_directory(root: Path) -> AuditReport:
    """Recursively audit all .java files under root."""
    report = AuditReport()
    base = root if root.is_dir() else root.parent
    files = sorted(root.rglob("*.java")) if root.is_dir() else [root]
    for java_file in files:
        audit_file(java_file, report, base_dir=base)
    return report


def _parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="L110 Java SQLite transaction atomicity auditor")
    parser.add_argument(
        "--root",
        default="server-source/src/main/java",
        help="Target Java file or source directory to audit",
    )
    parser.add_argument("--json", dest="json_out", default="", help="Optional path to write JSON report")
    parser.add_argument("--include-info", action="store_true", help="Print downgraded INFO records")
    parser.add_argument("--fail-on-high", action="store_true", help="Exit 1 if CRITICAL/HIGH findings exist")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)
    target = Path(args.root).resolve()
    report = audit_directory(target)
    if args.json_out:
        Path(args.json_out).write_text(
            json.dumps(report.to_dict(), ensure_ascii=False, indent=2), encoding="utf-8"
        )
    shown = report.findings if args.include_info else report.high_or_critical()
    print(
        f"[L110] files={report.scanned_files} methods={report.scanned_methods} "
        f"high_critical={len(report.high_or_critical())} "
        f"filtered_guards={len(report.filtered_guards)}"
    )
    for item in shown:
        tables = ",".join(item.tables) or "-"
        print(
            f"  [{item.severity}] {item.rule_id} {item.file_path}:{item.line} "
            f"{item.class_name}.{item.method_name}() tables=[{tables}] :: {item.summary}"
        )
    return 1 if (args.fail_on_high and report.high_or_critical()) else 0


if __name__ == "__main__":
    raise SystemExit(main())
