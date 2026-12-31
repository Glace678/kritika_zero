# 【模块职责】实现 AC-006（负数数量绕过扣费逻辑与可见性严重度分级）的 AST 与守卫流静态检测。
# 【上游入口与下游输出】由 l109_rules_economy 调用，接收单趟 MethodContext 与源码字节，输出结构化告警列表。
# 【线程模型与不变量】纯函数式无状态分析，精确匹配数量参数词界，豁免有符号增量原语与字面量减 1。
# 【安全修改指南】增改白名单方法或扣费动词时，须验证 AvatarDyes、EconomyTransaction、EnchantService 等样本不回归。

from __future__ import annotations

import re
from typing import Any

from l109_ast_utils import (
    MethodContext,
    extract_string_expr,
    line_span,
    make_finding,
    node_text,
    snippet_for_span,
    to_snake,
)

DEDUCT_METHOD_RE = re.compile(
    r"(?:^|_)(?:charge|deduct|consume|spend|debit|take|withdraw|pay|buy)(?:$|[A-Z_])",
    re.I,
)
SIGNED_DELTA_WHITELIST = {
    "gold",
    "adjustcharacterwallet",
    "adjustcharactercurrency",
    "movegold",
    "applydelta",
    "adddelta",
    "updatewalletdelta",
    "adjustwallet",
    "adjustcurrency",
    "applycharacterrewarddeltas",
}
NUMERIC_TYPES = {"int", "long", "short", "Integer", "Long"}
QTY_PARAM_RE = re.compile(
    r"(?:^|_)(?:cost|amount|count|qty|quantity|price|fee|gold|dia|diamonds?|points?|units?|"
    r"needed|spend|deduct|value|num|shards?|coins?|cash|quartz|exp|charge|debit|pay)(?:$|_)",
    re.I,
)
NON_QTY_PARAM_RE = re.compile(
    r"(?:^|_)(?:account|owner|character|player|id|slot|tab|index|idx|opcode|time|millis|"
    r"seconds?|now|version|page|limit|cap|max|min|tier|level)(?:$|_)",
    re.I,
)
SQL_SUB_RE = re.compile(
    r"\bUPDATE\s+[`\"\[]?\w+[`\"\]]?\s+SET\b.*?\b"
    r"(gold|dia|diamonds|cash|quartz|points|coins|shards|exp|xp|stack_count|"
    r"quantity|qty|units|balance|currency|mileage|gems|tokens|credits)"
    r"\s*=\s*\1\s*-\s*\?",
    re.I | re.DOTALL,
)
NEGATED_DEBIT_CALL_RE = re.compile(
    r"\b(?:adjustCharacterWallet|adjustCharacterCurrency|EconomyTransaction\.gold|"
    r"moveGold|deduct\w*|charge\w*|spend\w*)\s*\([^;]*-\s*(\w+)"
)
REJECT_GUARD_RE = re.compile(
    r"\b(\w+)\b\s*(?:<=|<)\s*(?:0L?|1L?)\b|\b(?:0L?|1L?)\s*(?:>=|>)\s*\b(\w+)\b|"
    r"!\s*\(\s*\b(\w+)\b\s*(?:>\s*0L?|>=\s*1L?)\s*\)"
)
POS_BRANCH_RE = re.compile(r"\b(\w+)\b\s*(?:>\s*0L?|>=\s*1L?)")
REQUIRE_POS_RE = re.compile(
    r"\b(?:require|checkArgument|assertPositive|requirePositive)\w*\s*\([^;]*\b(\w+)\b\s*(?:>\s*0L?|>=\s*1L?)"
)
EQ_ZERO_RE = re.compile(r"\b(\w+)\b\s*==\s*0L?\b|\b0L?\s*==\s*\b(\w+)\b")


def _select_qty_params(params: list[tuple[str, str]], mname: str) -> list[str]:
    selected: list[str] = []
    for ptype, pname in params:
        if ptype not in NUMERIC_TYPES:
            continue
        snake = to_snake(pname)
        if (snake == "delta" or snake.endswith("_delta")) and not DEDUCT_METHOD_RE.search(mname):
            continue
        if not NON_QTY_PARAM_RE.search(snake) and QTY_PARAM_RE.search(snake):
            selected.append(pname)
    return selected


def _index_if_ac006(node, qty_set: set[str], source_bytes: bytes, guarded_at, pos_branches, eq_zero_nodes) -> None:
    cond = node.child_by_field_name("condition")
    if cond is None:
        return
    ctext = node_text(cond, source_bytes)
    for m in REJECT_GUARD_RE.finditer(ctext):
        var = m.group(1) or m.group(2) or m.group(3)
        if var in qty_set and node.start_byte < guarded_at.get(var, 1 << 62):
            guarded_at[var] = node.start_byte
    for m in EQ_ZERO_RE.finditer(ctext):
        var = m.group(1) or m.group(2)
        if var in qty_set and var not in eq_zero_nodes:
            eq_zero_nodes[var] = node
    conseq = node.child_by_field_name("consequence")
    if conseq is not None:
        for m in POS_BRANCH_RE.finditer(ctext):
            if m.group(1) in qty_set:
                pos_branches.append((m.group(1), conseq.start_byte, conseq.end_byte))


def _index_ac006_guards(ctx: MethodContext, qty_set: set[str], source_bytes: bytes):
    guarded_at: dict[str, int] = {}
    pos_branches: list[tuple[str, int, int]] = []
    eq_zero_nodes: dict[str, Any] = {}
    for node in ctx.if_stmts:
        _index_if_ac006(node, qty_set, source_bytes, guarded_at, pos_branches, eq_zero_nodes)
    for node in ctx.invocations:
        mtext = node_text(node, source_bytes)
        if "require" in mtext or "check" in mtext or "Positive" in mtext:
            for m in REQUIRE_POS_RE.finditer(mtext):
                var = m.group(1)
                if var in qty_set and node.start_byte < guarded_at.get(var, 1 << 62):
                    guarded_at[var] = node.start_byte
    return guarded_at, pos_branches, eq_zero_nodes


def _is_guarded(
    var: str, target_byte: int, guarded_at: dict[str, int], pos_branches: list[tuple[str, int, int]]
) -> bool:
    if guarded_at.get(var, 1 << 62) < target_byte:
        return True
    return any(bv == var and sb <= target_byte <= eb for bv, sb, eb in pos_branches)


def _severity_for_ac006(visibility: str, is_eq_zero_bypass: bool, has_sql_sub: bool) -> str:
    if visibility == "private":
        return "MEDIUM"
    if visibility == "public" and (is_eq_zero_bypass or has_sql_sub):
        return "CRITICAL"
    return "HIGH"


def _find_sinks(ctx: MethodContext, qty_set: set[str], is_deduct_name: bool, source_bytes: bytes):
    sql_subs: list[tuple[Any, str]] = []
    neg_debits: list[tuple[Any, str]] = []
    for node in ctx.string_exprs:
        sql_text = extract_string_expr(node, source_bytes, ctx.local_inits)
        if sql_text and "UPDATE" in sql_text.upper():
            match = SQL_SUB_RE.search(sql_text)
            if match:
                sql_subs.append((node, match.group(1)))
    if is_deduct_name:
        for node in ctx.invocations:
            match = NEGATED_DEBIT_CALL_RE.search(node_text(node, source_bytes))
            if match and match.group(1) in qty_set:
                neg_debits.append((node, match.group(1)))
    return sql_subs, neg_debits


def _report_sql_sub(
    sink_node,
    col_name: str,
    target_param: str,
    eq_node,
    ctx: MethodContext,
    source_lines: list[str],
    file_path: str,
    reported_lines: set[int],
) -> dict[str, Any] | None:
    report_node = eq_node if eq_node is not None else sink_node
    start_line, end_line = line_span(report_node)
    if start_line in reported_lines:
        return None
    reported_lines.add(start_line)
    if eq_node is not None:
        rationale = (
            f"扣费方法 `{ctx.name}` 仅检查 `{target_param} == 0` 即放行至减法 SQL "
            f"`SET {col_name} = {col_name} - ?`，负数参数将绕过余额校验并反向增发资产。"
        )
    else:
        rationale = (
            f"方法 `{ctx.name}` 执行参数化减法 SQL `SET {col_name} = {col_name} - ?` 前，"
            f"缺少对数量/金额参数 `{target_param}` 的 `<= 0` 或 `< 1` 正数守卫。"
        )
    return make_finding(
        rule_id="AC-006",
        file_path=file_path,
        start_line=start_line,
        end_line=end_line,
        method=ctx.name,
        visibility=ctx.visibility,
        snippet=snippet_for_span(source_lines, start_line, end_line),
        rationale=rationale,
        severity_override=_severity_for_ac006(ctx.visibility, eq_node is not None, True),
    )


def _scan_method_ac006(
    ctx: MethodContext, source_bytes: bytes, source_lines: list[str], file_path: str
) -> list[dict[str, Any]]:
    qty_params = _select_qty_params(ctx.params, ctx.name)
    if not qty_params:
        return []
    qty_set = set(qty_params)
    sql_subs, neg_debits = _find_sinks(ctx, qty_set, bool(DEDUCT_METHOD_RE.search(ctx.name)), source_bytes)
    if not sql_subs and not neg_debits:
        return []
    guarded_at, pos_branches, eq_zero_nodes = _index_ac006_guards(ctx, qty_set, source_bytes)
    reported_lines: set[int] = set()
    findings: list[dict[str, Any]] = []
    for sink_node, col_name in sql_subs:
        unguarded = [p for p in qty_params if not _is_guarded(p, sink_node.start_byte, guarded_at, pos_branches)]
        if not unguarded:
            continue
        eq_node = eq_zero_nodes.get(unguarded[0])
        if eq_node is not None and eq_node.start_byte >= sink_node.start_byte:
            eq_node = None
        hit = _report_sql_sub(
            sink_node, col_name, unguarded[0], eq_node, ctx, source_lines, file_path, reported_lines
        )
        if hit is not None:
            findings.append(hit)
    for sink_node, param_name in neg_debits:
        if _is_guarded(param_name, sink_node.start_byte, guarded_at, pos_branches):
            continue
        eq_node = eq_zero_nodes.get(param_name)
        report_node = eq_node if (eq_node is not None and eq_node.start_byte < sink_node.start_byte) else sink_node
        start_line, end_line = line_span(report_node)
        if start_line not in reported_lines:
            reported_lines.add(start_line)
            findings.append(
                make_finding(
                    rule_id="AC-006",
                    file_path=file_path,
                    start_line=start_line,
                    end_line=end_line,
                    method=ctx.name,
                    visibility=ctx.visibility,
                    snippet=snippet_for_span(source_lines, start_line, end_line),
                    rationale=(
                        f"扣费方法 `{ctx.name}` 在取反记账 `-{param_name}` 前缺少 `{param_name} <= 0` "
                        "拒绝守卫，负数输入将使取反结果变为正向加钱。"
                    ),
                    severity_override=_severity_for_ac006(ctx.visibility, eq_node is not None, False),
                )
            )
    return findings


def scan_ac006(
    contexts: list[MethodContext], source_bytes: bytes, source_lines: list[str], file_path: str
) -> list[dict[str, Any]]:
    findings: list[dict[str, Any]] = []
    for ctx in contexts:
        if ctx.name.lower() not in SIGNED_DELTA_WHITELIST:
            findings.extend(_scan_method_ac006(ctx, source_bytes, source_lines, file_path))
    return findings
