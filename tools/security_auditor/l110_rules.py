# 【模块职责】实现 L110 第 ② 类（跨事务拆单/循环拆单）与第 ④ 类（DEFERRED 写升级）语义判别规则。
# 【上游入口与下游输出】接收 l110_java_parser_pr1476 解析的 JavaFile，输出结构化 AuditFinding 列表（含豁免观测）。
# 【线程模型与不变量】纯只读静态分析；红线迁移仅产出 INFO 观测记录且绝不给出修改迁移脚本的建议。
# 【安全修改指南】增改规则或关键字时须同步验证 test_l110_tx_atomicity_audit_pr1476.py 中的正负样本与全仓扫描。
from __future__ import annotations

from dataclasses import asdict, dataclass
import re

from l110_java_parser_pr1476 import (
    CallSite,
    JavaFile,
    JavaMethod,
    enclosing_block_slice,
    extract_calls,
    extract_string_literals,
    line_number_at,
)


SET_AUTOCOMMIT_FALSE_RE = re.compile(r"\.\s*setAutoCommit\s*\(\s*false\s*\)")
BEGIN_DEFERRED_SQL_RE = re.compile(r"^\s*BEGIN(?:\s+DEFERRED)?\s*;?\s*$", re.IGNORECASE)
BEGIN_IMMEDIATE_SQL_RE = re.compile(r"\bBEGIN\s+IMMEDIATE\b", re.IGNORECASE)

DML_SQL_RE = re.compile(
    r"\b(?:INSERT\s+(?:OR\s+\w+\s+)?INTO|UPDATE\s+[`\"\[\]A-Za-z0-9_]+\s+SET|"
    r"DELETE\s+FROM|REPLACE\s+INTO)\b",
    re.IGNORECASE,
)
DDL_ONLY_SQL_RE = re.compile(
    r"^\s*(?:CREATE|ALTER|DROP|PRAGMA|VACUUM|ATTACH|DETACH)\b",
    re.IGNORECASE,
)
JDBC_WRITE_CALL_RE = re.compile(r"\.\s*(?:executeUpdate|executeBatch)\s*\(")

IMMEDIATE_WRAPPER_RE = re.compile(
    r"\b(?:new\s+(?:[A-Za-z0-9_.]+\.)?WriteTxn|"
    r"(?:[A-Za-z0-9_.]+\.)?WriteTxn\.(?:withFiveSecondWait|open|begin)|"
    r"EconomyTransaction\.(?:write|run|execute)|"
    r"[A-Za-z0-9_.]*runImmediate|"
    r"[A-Za-z0-9_.]*runAtomic)\s*\("
)

DB_RECEIVER_RE = re.compile(
    r"^(?:this\.)?(?:db|featureDb|database|[a-z][A-Za-z0-9_]*(?:Db|Dao|Store|Ledger|Repo|Repository))$"
)
WRITE_METHOD_PREFIX_RE = re.compile(
    r"^(?:record|grant|award|insert|update|delete|save|upsert|deduct|debit|"
    r"credit|spend|consume|addItem|removeItem|give|write|mark|claim|settle)[A-Z0-9_]"
)
CONN_ARG_RE = re.compile(r"\b(?:conn|connection|tx|txn|transaction|statement|stmt)\b", re.IGNORECASE)
CONN_PARAM_RE = re.compile(r"\b(?:Connection|WriteTxn|Statement)\b")

DEBIT_SIGNAL_RE = re.compile(
    r"\b(?:deduct|debit|spend|consume|withdraw|charge|pay|cost|removeItem|takeGold)\b|"
    r"\b(?:gold|diamond\w*|cash\w*|balance|count|amount)\s*=\s*(?:gold|diamond\w*|cash\w*|balance|count|amount)\s*-",
    re.IGNORECASE,
)
GRANT_SIGNAL_RE = re.compile(
    r"\b(?:grant|award|credit|give|deliver|addItem|insertItem|mint|reward)\b|"
    r"\b(?:gold|diamond\w*|cash\w*|balance)\s*=\s*(?:gold|diamond\w*|cash\w*|balance)\s*\+|"
    r"\bINSERT\s+(?:OR\s+\w+\s+)?INTO\s+[`\"\[\]A-Za-z0-9_]*(?:item|inventory|equip|mail|reward|ledger|gear)\b",
    re.IGNORECASE,
)
HIGH_ASSET_SIGNAL_RE = re.compile(
    r"\b(?:gold|diamond|cash|currency|wallet|inventory|item|equip|escrow|trade)\b",
    re.IGNORECASE,
)
RECOVERY_LOOP_RE = re.compile(
    r"\b(?:tradeId|sessionId|escrowId|orderId|pendingIds|staleIds|expiredIds|"
    r"listPending|listStale|recover|expire)\b",
    re.IGNORECASE,
)
STATE_RECHECK_RE = re.compile(
    r"\b(?:status|state)\s*\(\s*\)|\b(?:COMMITTED|ROLLED_BACK|PENDING|EXPIRED|COMPLETED|CANCELLED)\b"
)
RELOAD_ENTITY_RE = re.compile(
    r"\b(?:loadSession|loadEscrow|loadOrder|findById|reload|SELECT\s+[^;]*\bFROM\b)",
    re.IGNORECASE,
)
READ_LIST_RE = re.compile(
    r"\b(?:listPending|listStale|findPending|selectPending|queryStringColumn|SELECT\b)",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class AuditFinding:
    rule_id: str
    rule_class: str
    severity: str
    category: str
    is_alert: bool
    file_path: str
    class_name: str
    method_name: str
    line: int
    summary: str
    evidence: str
    recommendation: str | None = None

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


def classify_p4_tier(file_path: str) -> tuple[str, str, str | None]:
    normalized = file_path.replace("\\", "/")
    name = normalized.rsplit("/", 1)[-1]
    if name.endswith("Migration.java"):
        return ("redline_migration", "INFO", None)
    is_importer = (
        "/data/sdb/" in normalized
        or name.endswith("Importer.java")
        or name == "RelationBuilder.java"
        or name.endswith("Export.java")
        or name.endswith("TopologyStore.java")
    )
    if is_importer:
        return (
            "importer",
            "MEDIUM",
            "离线导入/派生构建路径建议改用 WriteTxn(BEGIN IMMEDIATE) 封装以避免 DEFERRED 写升级。",
        )
    return (
        "runtime",
        "HIGH",
        "运行时写路径禁止在 setAutoCommit(false)/BEGIN DEFERRED 内执行 DML，请改用 WriteTxn 或 BEGIN IMMEDIATE。",
    )


def _has_dml_in_text(text: str, code: str, fallback_strings: tuple[str, ...] = ()) -> tuple[bool, str]:
    strings = extract_string_literals(text)
    for literal in strings:
        if DML_SQL_RE.search(literal):
            return True, literal.strip()[:80]
    if JDBC_WRITE_CALL_RE.search(code):
        all_literals = strings + fallback_strings
        if not all_literals:
            return True, "executeUpdate/executeBatch"
        if any(DML_SQL_RE.search(lit) for lit in all_literals):
            return True, "executeUpdate/executeBatch with DML"
        if not all(DDL_ONLY_SQL_RE.search(lit) for lit in all_literals):
            return True, "executeUpdate/executeBatch"
    return False, ""


def _resolve_same_class_callees(java_file: JavaFile, calls: tuple[CallSite, ...]) -> list[JavaMethod]:
    callees: list[JavaMethod] = []
    seen: set[tuple[str, int]] = set()
    for call in calls:
        if call.receiver not in ("", "this", java_file.class_name):
            continue
        for candidate in java_file.methods_by_name.get(call.name, ()):
            key = (candidate.name, candidate.start_line)
            if key not in seen:
                seen.add(key)
                callees.append(candidate)
    return callees


def _find_deferred_triggers(method: JavaMethod) -> list[tuple[int, str]]:
    triggers: list[tuple[int, str]] = []
    for match in SET_AUTOCOMMIT_FALSE_RE.finditer(method.body_code):
        triggers.append((match.start(), "setAutoCommit(false)"))
    for call in method.calls:
        if call.name != "execute":
            continue
        for literal in extract_string_literals(call.args_text):
            if BEGIN_DEFERRED_SQL_RE.match(literal):
                pos = _approx_pos_for_line(method.body_code, call.line - method.start_line)
                triggers.append((pos, literal.strip()))
    return triggers


def _approx_pos_for_line(text: str, rel_line: int) -> int:
    if rel_line <= 0:
        return 0
    pos = 0
    for _ in range(rel_line):
        nxt = text.find("\n", pos)
        if nxt == -1:
            return pos
        pos = nxt + 1
    return pos


def _scope_has_dml(
    java_file: JavaFile, method: JavaMethod, trigger_pos: int
) -> tuple[bool, str]:
    scope_code, scope_text = enclosing_block_slice(method.body_code, method.body_text, trigger_pos)
    if IMMEDIATE_WRAPPER_RE.search(scope_code) or BEGIN_IMMEDIATE_SQL_RE.search(scope_text):
        return False, ""
    rel_pos = max(0, trigger_pos - method.body_code.find(scope_code))
    after_code = scope_code[rel_pos:]
    after_text = scope_text[rel_pos:]
    direct_ok, direct_ev = _has_dml_in_text(after_text, after_code, method.strings)
    if direct_ok:
        return True, direct_ev
    scope_calls = extract_calls(after_code, after_text, method.start_line)
    for callee in _resolve_same_class_callees(java_file, scope_calls):
        if callee.name == method.name and callee.start_line == method.start_line:
            continue
        ok, ev = _has_dml_in_text(callee.body_text, callee.body_code)
        if ok:
            return True, f"1-hop {callee.name}(): {ev}"
    return False, ""


def check_p4_deferred_writes(java_file: JavaFile) -> list[AuditFinding]:
    findings: list[AuditFinding] = []
    tier, severity, recommendation = classify_p4_tier(java_file.path)
    for method in java_file.methods:
        triggers = _find_deferred_triggers(method)
        if not triggers:
            continue
        trigger_pos, trigger_label = triggers[0]
        has_dml, evidence = _scope_has_dml(java_file, method, trigger_pos)
        line = method.start_line + method.body_code.count("\n", 0, trigger_pos)
        if not has_dml:
            findings.append(AuditFinding(
                rule_id="L110-P4-READONLY",
                rule_class="P4",
                severity="INFO",
                category="readonly_snapshot_exempt",
                is_alert=False,
                file_path=java_file.path,
                class_name=method.class_name,
                method_name=method.name,
                line=line,
                summary=f"纯只读 {trigger_label} 快照（无 DML），已放行",
                evidence=trigger_label,
                recommendation=None,
            ))
            continue
        is_alert = tier != "redline_migration"
        summary = (
            f"[{tier}] {trigger_label} 事务作用域内存在 DML 写升级"
            if is_alert
            else f"[redline_migration] 红线迁移观测记录：{trigger_label} + DML（仅计数不建议修改）"
        )
        findings.append(AuditFinding(
            rule_id="L110-P4-DEFERRED",
            rule_class="P4",
            severity=severity,
            category=tier,
            is_alert=is_alert,
            file_path=java_file.path,
            class_name=method.class_name,
            method_name=method.name,
            line=line,
            summary=summary,
            evidence=f"{trigger_label} -> {evidence}",
            recommendation=recommendation,
        ))
    return findings


def _count_direct_write_tx(method: JavaMethod) -> int:
    count = len(IMMEDIATE_WRAPPER_RE.findall(method.body_code))
    for literal in method.strings:
        if BEGIN_IMMEDIATE_SQL_RE.search(literal):
            count += 1
    if SET_AUTOCOMMIT_FALSE_RE.search(method.body_code):
        ok, _ = _has_dml_in_text(method.body_text, method.body_code)
        if ok:
            count += len(SET_AUTOCOMMIT_FALSE_RE.findall(method.body_code))
    return count


def _is_per_entity_recovery(java_file: JavaFile, method: JavaMethod) -> tuple[bool, str]:
    if not method.loops:
        return False, ""
    loop = method.loops[0]
    has_loop_signal = bool(RECOVERY_LOOP_RE.search(loop.header) or RECOVERY_LOOP_RE.search(method.name))
    if not has_loop_signal:
        return False, ""
    has_try_isolation = "try" in loop.body_code and "catch" in loop.body_code
    outer_before_loop = method.body_text[: method.body_text.find(loop.body_text)]
    if DEBIT_SIGNAL_RE.search(outer_before_loop):
        return False, ""
    has_outer_read = bool(READ_LIST_RE.search(outer_before_loop) or READ_LIST_RE.search(loop.header))
    if not has_outer_read:
        return False, ""
    inner_texts = [loop.body_text]
    inner_codes = [loop.body_code]
    for callee in _resolve_same_class_callees(java_file, loop.calls):
        inner_texts.append(callee.body_text)
        inner_codes.append(callee.body_code)
    joined_text = "\n".join(inner_texts)
    joined_code = "\n".join(inner_codes)
    has_inner_immediate = bool(
        IMMEDIATE_WRAPPER_RE.search(joined_code) or BEGIN_IMMEDIATE_SQL_RE.search(joined_text)
    )
    has_reload = bool(RELOAD_ENTITY_RE.search(joined_text))
    has_recheck = bool(STATE_RECHECK_RE.search(joined_text))
    if has_inner_immediate and has_reload and has_recheck and has_try_isolation:
        return True, f"outer read + per-entity loop ({loop.header}) + inner immediate tx & state recheck"
    return False, ""


def _check_multi_tx_split(java_file: JavaFile, method: JavaMethod) -> AuditFinding | None:
    if method.loops:
        return None
    direct_tx = _count_direct_write_tx(method)
    helper_tx = 0
    helper_names: list[str] = []
    combined_texts = [method.body_text]
    for callee in _resolve_same_class_callees(java_file, method.calls):
        if callee.name == method.name and callee.start_line == method.start_line:
            continue
        tx_cnt = _count_direct_write_tx(callee)
        if tx_cnt > 0:
            helper_tx += tx_cnt
            helper_names.append(callee.name)
            combined_texts.append(callee.body_text)
    total_tx = direct_tx + helper_tx
    if total_tx < 2:
        return None
    joined = "\n".join(combined_texts)
    has_debit = bool(DEBIT_SIGNAL_RE.search(joined))
    has_grant = bool(GRANT_SIGNAL_RE.search(joined))
    if not (has_debit and has_grant):
        return None
    via = f" (1-hop: {', '.join(helper_names)})" if helper_names else ""
    return AuditFinding(
        rule_id="L110-P2-SPLIT-TX",
        rule_class="P2",
        severity="CRITICAL",
        category="cross_tx_asset_split",
        is_alert=True,
        file_path=java_file.path,
        class_name=method.class_name,
        method_name=method.name,
        line=method.start_line,
        summary=f"单业务请求跨 {total_tx} 个独立写事务执行资产扣减与发放{via}",
        evidence=f"write_tx_count={total_tx}, debit+grant detected{via}",
        recommendation="将扣减与发放入同一 WriteTxn / BEGIN IMMEDIATE 原子事务，防止半提交刷资产或丢资产。",
    )


def _find_loop_autocommit_call(method: JavaMethod) -> tuple[int, str, str] | None:
    if CONN_PARAM_RE.search(method.params):
        return None
    if IMMEDIATE_WRAPPER_RE.search(method.body_code) or SET_AUTOCOMMIT_FALSE_RE.search(method.body_code):
        return None
    if BEGIN_IMMEDIATE_SQL_RE.search(method.body_text):
        return None
    for loop in method.loops:
        for call in loop.calls:
            if not call.receiver or not DB_RECEIVER_RE.match(call.receiver):
                continue
            if not WRITE_METHOD_PREFIX_RE.match(call.name):
                continue
            if CONN_ARG_RE.search(call.args_text):
                continue
            sev = "HIGH" if HIGH_ASSET_SIGNAL_RE.search(call.name) else "MEDIUM"
            return call.line, f"{call.receiver}.{call.name}(...)", sev
        if JDBC_WRITE_CALL_RE.search(loop.body_code) and ".open(" in loop.body_code:
            return loop.start_line, "loop-opened Connection executeUpdate/executeBatch", "HIGH"
    return None


def check_p2_split_transactions(java_file: JavaFile) -> list[AuditFinding]:
    findings: list[AuditFinding] = []
    for method in java_file.methods:
        is_recovery, recovery_ev = _is_per_entity_recovery(java_file, method)
        if is_recovery:
            findings.append(AuditFinding(
                rule_id="L110-P2-EXEMPT",
                rule_class="P2",
                severity="INFO",
                category="exempt_per_entity_recovery",
                is_alert=False,
                file_path=java_file.path,
                class_name=method.class_name,
                method_name=method.name,
                line=method.start_line,
                summary="识别为按独立实体 ID 逐单故障隔离恢复（外层只读 + 内层独立即时事务重检状态机），放行",
                evidence=recovery_ev,
                recommendation=None,
            ))
            continue
        split_finding = _check_multi_tx_split(java_file, method)
        if split_finding is not None:
            findings.append(split_finding)
            continue
        loop_hit = _find_loop_autocommit_call(method)
        if loop_hit is not None:
            line, call_desc, severity = loop_hit
            findings.append(AuditFinding(
                rule_id="L110-P2-LOOP",
                rule_class="P2",
                severity=severity,
                category="loop_autocommit_write",
                is_alert=True,
                file_path=java_file.path,
                class_name=method.class_name,
                method_name=method.name,
                line=line,
                summary=f"循环内重复调用独立自动提交写方法 {call_desc}，缺乏跨步骤事务包裹",
                evidence=f"unwrapped loop calling {call_desc}",
                recommendation="将循环内批量写入收敛至单次 WriteTxn(BEGIN IMMEDIATE) 事务内原子提交。",
            ))
    return findings
