# 【模块职责】实现 AC-001（无溢出校验资产算术与无上限夹紧货币累加 SQL）的 AST 与守卫流静态检测。
# 【上游入口与下游输出】由 l109_rules_economy 调用，接收单趟 MethodContext 与源码字节，输出结构化告警列表。
# 【线程模型与不变量】纯函数式无状态分析，保持对精确算术、余量守卫、拓宽长整型求和与非资产计数器的豁免。
# 【安全修改指南】增删资产词表或豁免模式时，须同步运行 15 样本靶场单测与 322 文件基准扫描防回归。

from __future__ import annotations

import re
from typing import Any

from l109_ast_utils import (
    MethodContext,
    extract_string_expr,
    has_ancestor_type,
    is_string_expression,
    line_span,
    make_finding,
    node_text,
    snippet_for_span,
    to_snake,
    walk_named,
)

ASSET_STRONG_RE = re.compile(
    r"(?:^|_)(?:gold|dia|diamonds?|cash|boundcost|quartz|points?|coins?|shards?|exp|xp|"
    r"stackcount|stack_count|quantity|qty|units?|price|reward|fee|itemcount|item_count|"
    r"payout|wallet|balance|currency|mileage|gems?|tokens?|credits?)(?:$|_)",
    re.I,
)
NON_ASSET_VAR_RE = re.compile(
    r"(?:^|_)(?:code_?units|expires?_?at|expiration|expire|extend_?ms|ttl|now_?ms|millis|"
    r"seconds?|sec|ms|time|timestamp|duration|delay|cooldown|timeout|interval|offset|index|"
    r"idx|page|row_?count|reroll|rerolls|reset_?count|detach_?count|fetch_?cap|violations?|"
    r"power|dps|weight|space|slot|tab|size|len|length|width|height|depth|port|hash|seed|"
    r"version|step|retry|attempt|error|fail|hit|line|char|byte|node|frame|tick|member|"
    r"player|npc|monster|wave|round|stage|clear|attend|kill|death|combo|open|win|loss|"
    r"draw|rank|quest|mission|task|event|log|entry|record|field|param|arg|elem|child|"
    r"group|batch|chunk|part|seq|order|capacity|score|raw_?score|challenger)(?:$|_)",
    re.I,
)
SQL_ADD_RE = re.compile(
    r"\bUPDATE\s+[`\"\[]?\w+[`\"\]]?\s+SET\b.*?\b"
    r"(gold|dia|diamonds|cash|quartz|points|coins|shards|exp|xp|stack_count|"
    r"quantity|qty|units|price|reward|fee|currency|balance|mileage|gems|tokens)"
    r"\s*=\s*\1\s*\+\s*\?",
    re.I | re.DOTALL,
)
SQL_CLAMP_RE = re.compile(
    r"\bBETWEEN\s+0\s+AND\s+(?:\?|[0-9]+|\w+)|<=\s*(?:2147483647|\?)|"
    r"<\s*(?:2147483647|\?)|\bMIN\s*\(|\bCASE\s+WHEN\b",
    re.I,
)
HEADROOM_RE = re.compile(
    r"(?:MAX_VALUE|MAX_GOLD|MAX_WALLET|MAX_BALANCE|2147483647)\s*[-/]|"
    r"BigInteger\.|longValueExact|addExact|multiplyExact",
)
EXACT_CALL_RE = re.compile(r"\b(?:Math\.(?:addExact|multiplyExact)|BigInteger)\b|Math::addExact")
FLOAT_TYPES = {"float", "double", "Float", "Double"}
FLOAT_LITERAL_RE = re.compile(r"^(?:[0-9]+\.[0-9]*|\.[0-9]+|[0-9]+[fFdD])")
LOOP_TYPES = {"for_statement", "enhanced_for_statement", "while_statement", "do_statement"}
UTF16_CTX_RE = re.compile(r"(?:UTF_16|codeUnits|remaining\s*\(|bytes\s*\(|readWstr|WString|WideString)", re.I)
TIME_TOKEN_RE = re.compile(r"(?:nowMs|expirationTimeMs|extendMs|expiresAt|ttlMs|millis|Duration)", re.I)


def _is_asset_identifier(name: str) -> bool:
    if not name:
        return False
    snake = to_snake(name)
    if NON_ASSET_VAR_RE.search(snake):
        return False
    return bool(ASSET_STRONG_RE.search(snake))


def _is_int_literal(node, source_bytes: bytes) -> tuple[int | None, bool]:
    if node is None:
        return None, False
    if node.type == "parenthesized_expression" and node.named_children:
        return _is_int_literal(node.named_children[0], source_bytes)
    if node.type in {"decimal_integer_literal", "hex_integer_literal"}:
        raw = node_text(node, source_bytes).replace("_", "")
        is_long = raw.endswith(("l", "L"))
        try:
            return int(raw.rstrip("lL"), 0), is_long
        except ValueError:
            return None, False
    return None, False


def _expr_uses_float(node, source_bytes: bytes, local_types: dict[str, str]) -> bool:
    for child in walk_named(node):
        if child.type == "decimal_floating_point_literal":
            return True
        if child.type == "identifier":
            if local_types.get(node_text(child, source_bytes), "") in FLOAT_TYPES:
                return True
    return False


def _extract_semantic_identifiers(node, source_bytes: bytes) -> list[str]:
    names: list[str] = []
    for child in walk_named(node):
        if child.type != "identifier":
            continue
        parent = child.parent
        if parent is not None and parent.type == "method_invocation":
            if child == parent.child_by_field_name("object"):
                continue
        names.append(node_text(child, source_bytes))
    return names


def _is_modulo_or_small_bounded(var_name: str, local_inits: dict[str, Any], source_bytes: bytes) -> bool:
    init_node = local_inits.get(var_name)
    if init_node is None:
        return False
    init_text = node_text(init_node, source_bytes)
    if re.search(r"%\s*[0-9]{1,3}\b|Math\.floorMod\s*\([^,]+,\s*[0-9]{1,3}\s*\)", init_text):
        return True
    if re.search(r"Math\.min\s*\([^,]+,\s*[0-9]{1,4}\s*\)", init_text):
        return True
    return False


def _is_small_bounded_expr(node, source_bytes: bytes) -> bool:
    if node is None:
        return False
    if node.type == "parenthesized_expression" and node.named_children:
        return _is_small_bounded_expr(node.named_children[0], source_bytes)
    val, _ = _is_int_literal(node, source_bytes)
    if val is not None and abs(val) <= 10000:
        return True
    if node.type == "ternary_expression":
        c_val, _ = _is_int_literal(node.child_by_field_name("consequence"), source_bytes)
        a_val, _ = _is_int_literal(node.child_by_field_name("alternative"), source_bytes)
        return c_val is not None and a_val is not None and abs(c_val) <= 10000 and abs(a_val) <= 10000
    txt = node_text(node, source_bytes)
    return bool(re.search(r"Math\.floorMod\s*\([^,]+,\s*[0-9]{1,3}\s*\)", txt))


def _inside_exact_or_min_call(node, method_body, source_bytes: bytes) -> bool:
    cur = node.parent
    while cur is not None and cur != method_body:
        if cur.type == "method_invocation":
            head = node_text(cur, source_bytes)[:80]
            if EXACT_CALL_RE.search(head) or any(
                fn in head for fn in ("Math.min(", "Math.ceil(", "Math.floor(", "Math.round(")
            ):
                return True
        cur = cur.parent
    return False


def _enclosing_target_info(node, source_bytes: bytes, local_types: dict[str, str]) -> tuple[str, str]:
    cur = node.parent
    while cur is not None:
        if cur.type == "variable_declarator":
            name_node = cur.child_by_field_name("name")
            lhs = node_text(name_node, source_bytes).strip() if name_node else ""
            return lhs, local_types.get(lhs, "")
        if cur.type == "assignment_expression":
            left_node = cur.child_by_field_name("left")
            lhs = node_text(left_node, source_bytes).strip() if left_node else ""
            base = lhs.split(".")[-1]
            return base, local_types.get(base, "")
        if cur.type in {"expression_statement", "return_statement", "if_statement", "argument_list"}:
            return "", ""
        cur = cur.parent
    return "", ""


def _parent_compares_long(node, source_bytes: bytes, local_types: dict[str, str]) -> bool:
    parent = node.parent
    if parent is None or parent.type != "binary_expression":
        return False
    p_op = parent.child_by_field_name("operator")
    if p_op is None or node_text(p_op, source_bytes) not in {"==", "!=", "<", "<=", ">", ">="}:
        return False
    for child in walk_named(parent):
        if child.type == "identifier" and local_types.get(node_text(child, source_bytes)) == "long":
            return True
    return False


def _is_widened_safe_long_expr(
    node, op: str, lhs_type: str, source_bytes: bytes, local_types: dict[str, str]
) -> bool:
    expr_text = node_text(node, source_bytes)
    if op == "+":
        if (
            lhs_type == "long"
            or "(long)" in expr_text
            or re.search(r"\b[0-9][0-9_]*[lL]\b", expr_text)
            or _parent_compares_long(node, source_bytes, local_types)
        ):
            return True
        idents = _extract_semantic_identifiers(node, source_bytes)
        if idents and any(local_types.get(i) == "long" for i in idents):
            return True
    if op == "*":
        left = node.child_by_field_name("left")
        right = node.child_by_field_name("right")
        if _is_small_bounded_expr(left, source_bytes) and _is_small_bounded_expr(right, source_bytes):
            return True
        if "(long)" in expr_text and (lhs_type == "long" or "L" in expr_text):
            return True
        l_val, l_long = _is_int_literal(left, source_bytes)
        r_val, r_long = _is_int_literal(right, source_bytes)
        if (l_long and l_val is not None and abs(l_val) <= 10000) or (
            r_long and r_val is not None and abs(r_val) <= 10000
        ):
            return True
    return False


def _first_headroom_byte(ctx: MethodContext, source_bytes: bytes) -> int:
    first = 1 << 62
    for node in ctx.if_stmts:
        cond = node.child_by_field_name("condition")
        if cond is not None and HEADROOM_RE.search(node_text(cond, source_bytes)):
            first = min(first, node.start_byte)
    return first


def _is_exempt_binary_arith(
    node,
    op: str,
    lhs_name: str,
    lhs_type: str,
    expr_text: str,
    l_lit: int | None,
    r_lit: int | None,
    ctx: MethodContext,
    source_bytes: bytes,
) -> bool:
    expr_idents = _extract_semantic_identifiers(node, source_bytes)
    lhs_is_asset = _is_asset_identifier(lhs_name)
    rhs_has_asset = any(_is_asset_identifier(ident) for ident in expr_idents)
    if not lhs_is_asset and not rhs_has_asset:
        return True
    if op == "+" and (l_lit == 1 or r_lit == 1) and not lhs_is_asset:
        return True
    if EXACT_CALL_RE.search(expr_text) or _inside_exact_or_min_call(node, ctx.body, source_bytes):
        return True
    if _is_widened_safe_long_expr(node, op, lhs_type, source_bytes, ctx.local_types):
        return True
    if op == "*" and (l_lit is not None or r_lit is not None):
        left = node.child_by_field_name("left")
        right = node.child_by_field_name("right")
        other = right if l_lit is not None else left
        lit_val = l_lit if l_lit is not None else r_lit
        if lit_val is not None and abs(lit_val) <= 10000 and other is not None and other.type == "identifier":
            if _is_modulo_or_small_bounded(node_text(other, source_bytes), ctx.local_inits, source_bytes):
                return True
    return False


def _check_binary_arith(
    node,
    ctx: MethodContext,
    headroom_byte: int,
    source_bytes: bytes,
    source_lines: list[str],
    file_path: str,
    reported_lines: set[int],
) -> dict[str, Any] | None:
    op_node = node.child_by_field_name("operator")
    op = node_text(op_node, source_bytes) if op_node is not None else ""
    if op not in {"+", "*"} or headroom_byte < node.start_byte:
        return None
    if node.parent is not None and node.parent.type == "binary_expression":
        p_op = node.parent.child_by_field_name("operator")
        if p_op is not None and node_text(p_op, source_bytes) == op:
            return None
    if is_string_expression(node, source_bytes, ctx.local_types) or _expr_uses_float(
        node, source_bytes, ctx.local_types
    ):
        return None
    l_lit, _ = _is_int_literal(node.child_by_field_name("left"), source_bytes)
    r_lit, _ = _is_int_literal(node.child_by_field_name("right"), source_bytes)
    if l_lit is not None and r_lit is not None:
        return None
    lhs_name, lhs_type = _enclosing_target_info(node, source_bytes, ctx.local_types)
    if lhs_type in FLOAT_TYPES or (lhs_name and NON_ASSET_VAR_RE.search(to_snake(lhs_name))):
        return None
    expr_text = node_text(node, source_bytes)
    if TIME_TOKEN_RE.search(expr_text) or UTF16_CTX_RE.search(expr_text) or UTF16_CTX_RE.search(ctx.name):
        return None
    if _is_exempt_binary_arith(node, op, lhs_name, lhs_type, expr_text, l_lit, r_lit, ctx, source_bytes):
        return None
    start_line, end_line = line_span(node)
    if start_line in reported_lines:
        return None
    reported_lines.add(start_line)
    return make_finding(
        rule_id="AC-001",
        file_path=file_path,
        start_line=start_line,
        end_line=end_line,
        method=ctx.name,
        visibility=ctx.visibility,
        snippet=snippet_for_span(source_lines, start_line, end_line),
        rationale=(
            f"资产算术表达式 `{expr_text.strip()}` 未使用 Math.addExact/"
            "Math.multiplyExact 或 BigInteger，且方法内缺少前置余量溢出守卫。"
        ),
    )


def _is_exempt_compound_arith(
    node, op: str, left, right, ctx: MethodContext, source_bytes: bytes
) -> bool:
    if is_string_expression(left, source_bytes, ctx.local_types) or is_string_expression(
        right, source_bytes, ctx.local_types
    ):
        return True
    if _expr_uses_float(node, source_bytes, ctx.local_types):
        return True
    lhs_name = node_text(left, source_bytes).strip().split(".")[-1] if left else ""
    lhs_type = ctx.local_types.get(lhs_name, "")
    if lhs_type in FLOAT_TYPES or (lhs_name and NON_ASSET_VAR_RE.search(to_snake(lhs_name))):
        return True
    rhs_text = node_text(right, source_bytes) if right else ""
    if "EconomyTransaction.change(" in rhs_text or ("Math.max(0," in rhs_text and "-" in rhs_text):
        return True
    rhs_idents = _extract_semantic_identifiers(right, source_bytes) if right else []
    if not _is_asset_identifier(lhs_name) and not any(_is_asset_identifier(i) for i in rhs_idents):
        return True
    r_lit, _ = _is_int_literal(right, source_bytes)
    if op == "+=" and r_lit == 1:
        return True
    in_loop = has_ancestor_type(node, LOOP_TYPES, stop_node=ctx.body)
    return op == "+=" and lhs_type == "long" and not in_loop


def _check_compound_arith(
    node,
    ctx: MethodContext,
    headroom_byte: int,
    source_bytes: bytes,
    source_lines: list[str],
    file_path: str,
    reported_lines: set[int],
) -> dict[str, Any] | None:
    op_node = node.child_by_field_name("operator")
    op = node_text(op_node, source_bytes) if op_node is not None else ""
    if op not in {"+=", "*="} or headroom_byte < node.start_byte:
        return None
    left = node.child_by_field_name("left")
    right = node.child_by_field_name("right")
    if _is_exempt_compound_arith(node, op, left, right, ctx, source_bytes):
        return None
    start_line, end_line = line_span(node)
    if start_line in reported_lines:
        return None
    reported_lines.add(start_line)
    return make_finding(
        rule_id="AC-001",
        file_path=file_path,
        start_line=start_line,
        end_line=end_line,
        method=ctx.name,
        visibility=ctx.visibility,
        snippet=snippet_for_span(source_lines, start_line, end_line),
        rationale=(
            f"资产复合累加/乘法 `{node_text(node, source_bytes).strip()}` 未使用精确算术且缺少溢出上限守卫。"
        ),
    )


def _check_sql_additions(
    ctx: MethodContext,
    headroom_byte: int,
    source_bytes: bytes,
    source_lines: list[str],
    file_path: str,
    reported_lines: set[int],
) -> list[dict[str, Any]]:
    findings: list[dict[str, Any]] = []
    for node in ctx.string_exprs:
        sql_text = extract_string_expr(node, source_bytes, ctx.local_inits)
        if not sql_text or "UPDATE" not in sql_text.upper():
            continue
        match = SQL_ADD_RE.search(sql_text)
        if not match or SQL_CLAMP_RE.search(sql_text) or headroom_byte < node.start_byte:
            continue
        start_line, end_line = line_span(node)
        if start_line in reported_lines:
            continue
        reported_lines.add(start_line)
        col = match.group(1)
        findings.append(
            make_finding(
                rule_id="AC-001",
                file_path=file_path,
                start_line=start_line,
                end_line=end_line,
                method=ctx.name,
                visibility=ctx.visibility,
                snippet=snippet_for_span(source_lines, start_line, end_line),
                rationale=(
                    f"资产累加 SQL `SET {col} = {col} + ?` 缺少上限夹紧条件（如 BETWEEN 0 AND ? 或 <= 2147483647）"
                    "且方法内未见前置余量校验。"
                ),
            )
        )
    return findings


def scan_ac001(
    contexts: list[MethodContext], source_bytes: bytes, source_lines: list[str], file_path: str
) -> list[dict[str, Any]]:
    findings: list[dict[str, Any]] = []
    for ctx in contexts:
        headroom_byte = _first_headroom_byte(ctx, source_bytes)
        reported_lines: set[int] = set()
        for node in ctx.binary_exprs:
            hit = _check_binary_arith(
                node, ctx, headroom_byte, source_bytes, source_lines, file_path, reported_lines
            )
            if hit is not None:
                findings.append(hit)
        for node in ctx.assign_exprs:
            hit = _check_compound_arith(
                node, ctx, headroom_byte, source_bytes, source_lines, file_path, reported_lines
            )
            if hit is not None:
                findings.append(hit)
        findings.extend(
            _check_sql_additions(ctx, headroom_byte, source_bytes, source_lines, file_path, reported_lines)
        )
    return findings
