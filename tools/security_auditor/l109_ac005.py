# 【模块职责】实现 AC-005（浮点 NaN/Inf/非有限值传参穿透与 IEEE-754 守卫流）的 AST 静态检测。
# 【上游入口与下游输出】由 l109_rules_economy 调用，接收单趟 MethodContext 与源码字节，输出结构化告警列表。
# 【线程模型与不变量】纯函数式无状态分析，覆盖解码入口、强转、坐标写入与 NaN 绕过，识别 IEEE-754 取反区间守卫。
# 【安全修改指南】调整守卫模式或 ResultSet 豁免时，须同步验证 SoloRaidDirector 等负例与 15 样本靶场。

from __future__ import annotations

import re
from typing import Any

from l109_ast_utils import MethodContext, line_span, make_finding, node_text, snippet_for_span

FLOAT_PARAM_TYPES = {"float", "double", "Float", "Double", "float[]", "double[]"}
BINARY_DECODE_RE = re.compile(r"\b(?:Float\.intBitsToFloat|Double\.longBitsToDouble|readF32)\s*\(")
PARSE_DECODE_RE = re.compile(r"\b(?:Float\.parseFloat|Double\.parseDouble)\s*\(")
SAFE_DECODE_RE = re.compile(r"\breadFiniteF32\s*\(")
BUFFER_GET_FLOAT_RE = re.compile(r"\b(\w+)\s*\.\s*(getFloat|getDouble)\s*\(")
RS_NAME_RE = re.compile(r"^(?:rs|row|rows|result|resultSet|cursor)$", re.I)
POS_SINK_RE = re.compile(r"\b(?:scenePosition|lastPosition|setPosition|setPos|teleport|moveTo)\s*\(", re.I)
CLAMP_NESTED_RE = re.compile(
    r"\bMath\.max\s*\([^;]*\bMath\.min\s*\(|\bMath\.min\s*\([^;]*\bMath\.max\s*\("
)
FINITE_CALL_RE = re.compile(
    r"(?:(?:Float|Double)\.isFinite|\bisFinite(?:Vec3|Pos|Float|Double)?|\brequireFinite\w*)\s*\(\s*(\w+)"
)
IS_NAN_RE = re.compile(r"(?:Float|Double)\.isNaN\s*\(\s*(\w+)")
IS_INF_RE = re.compile(r"(?:Float|Double)\.isInfinite\s*\(\s*(\w+)")
NEGATED_RANGE_RE = re.compile(
    r"!\s*\([^;{}]*\b(\w+)\b\s*(?:>=|>)\s*[^&|;]+&&[^;{}]*\b\1\b\s*(?:<=|<)"
    r"|!\s*\([^;{}]*\b(\w+)\b\s*(?:<=|<)\s*[^&|;]+&&[^;{}]*\b\2\b\s*(?:>=|>)"
    r"|!\s*\([^;{}]*[^&|;]+\s*(?:<=|<)\s*\b(\w+)\b[^;{}]*&&[^;{}]*\b\3\b\s*(?:<=|<)"
)
NAN_BYPASS_RE = re.compile(
    r"\b(\w+)\b\s*(?:<|<=)\s*[^|&;]+\|\|[^;{}]*\b\1\b\s*(?:>|>=)"
    r"|\b(\w+)\b\s*(?:>|>=)\s*[^|&;]+\|\|[^;{}]*\b\2\b\s*(?:<|<=)"
)
POS_RANGE_RE = re.compile(r"\b(\w+)\b\s*(?:>=|>)\s*[^&|;]+&&[^;{}]*\b\1\b\s*(?:<=|<)")
VALIDATOR_CALL_RE = re.compile(r"^(?:validate|verify|check)\w*\s*\(")
IDENT_RE = re.compile(r"\b([a-zA-Z_]\w*)\b")


def _record_min(mapping: dict[str, int], key: str, pos: int) -> None:
    if pos < mapping.get(key, 1 << 62):
        mapping[key] = pos


def _index_if_guards(node, ctext: str, guarded_at, nan_at, inf_at, pos_ranges) -> None:
    pos = node.start_byte
    for m in FINITE_CALL_RE.finditer(ctext):
        _record_min(guarded_at, m.group(1), pos)
    for m in NEGATED_RANGE_RE.finditer(ctext):
        var = m.group(1) or m.group(2) or m.group(3)
        if var:
            _record_min(guarded_at, var, pos)
    for m in IS_NAN_RE.finditer(ctext):
        _record_min(nan_at, m.group(1), pos)
    for m in IS_INF_RE.finditer(ctext):
        _record_min(inf_at, m.group(1), pos)
    conseq = node.child_by_field_name("consequence")
    if conseq is not None:
        for m in POS_RANGE_RE.finditer(ctext):
            pos_ranges.append((m.group(1), conseq.start_byte, conseq.end_byte))


def _index_invocation_guards(node, source_bytes: bytes, guarded_at: dict[str, int]) -> None:
    mtext = node_text(node, source_bytes)
    if "Finite" in mtext:
        for m in FINITE_CALL_RE.finditer(mtext):
            _record_min(guarded_at, m.group(1), node.start_byte)
        return
    if not VALIDATOR_CALL_RE.match(mtext):
        return
    args = node.child_by_field_name("arguments")
    if args is None:
        return
    for ident in IDENT_RE.findall(node_text(args, source_bytes)):
        _record_min(guarded_at, ident, node.start_byte)


def _index_guards(ctx: MethodContext, source_bytes: bytes):
    guarded_at: dict[str, int] = {}
    nan_at: dict[str, int] = {}
    inf_at: dict[str, int] = {}
    pos_ranges: list[tuple[str, int, int]] = []
    if_nodes: list[tuple[Any, str]] = []
    for node in ctx.if_stmts:
        cond = node.child_by_field_name("condition")
        if cond is not None:
            ctext = node_text(cond, source_bytes)
            if_nodes.append((node, ctext))
            _index_if_guards(node, ctext, guarded_at, nan_at, inf_at, pos_ranges)
    for node in ctx.invocations:
        _index_invocation_guards(node, source_bytes, guarded_at)
    for var in set(nan_at) & set(inf_at):
        _record_min(guarded_at, var, max(nan_at[var], inf_at[var]))
    return guarded_at, pos_ranges, if_nodes


def _is_guarded(
    var: str, target_byte: int, guarded_at: dict[str, int], pos_ranges: list[tuple[str, int, int]]
) -> bool:
    if guarded_at.get(var, 1 << 62) < target_byte:
        return True
    return any(rv == var and sb <= target_byte <= eb for rv, sb, eb in pos_ranges)


def _find_taint_deps(init_text: str, origin: dict[str, set[str]]) -> set[str]:
    deps: set[str] = set()
    for tracked, roots in origin.items():
        if re.search(rf"\b{re.escape(tracked)}\b", init_text):
            deps.update(roots)
    return deps


def _expand_tainted_locals(
    seed_vars: set[str], local_inits: dict[str, Any], source_bytes: bytes
) -> dict[str, set[str]]:
    origin: dict[str, set[str]] = {v: {v} for v in seed_vars}
    for _ in range(3):
        changed = False
        for var, init_node in local_inits.items():
            if var in origin:
                continue
            deps = _find_taint_deps(node_text(init_node, source_bytes), origin)
            if deps:
                origin[var] = deps
                changed = True
        if not changed:
            break
    return origin


def _classify_decode(text: str, local_types: dict[str, str]) -> tuple[bool, bool, bool]:
    if SAFE_DECODE_RE.search(text):
        return False, False, False
    is_binary = bool(BINARY_DECODE_RE.search(text))
    is_parse = bool(PARSE_DECODE_RE.search(text))
    if is_binary or is_parse:
        return is_binary, is_parse, False
    buf_match = BUFFER_GET_FLOAT_RE.search(text)
    if not buf_match:
        return False, False, False
    recv = buf_match.group(1)
    recv_type = local_types.get(recv, "")
    if recv_type == "ResultSet" or RS_NAME_RE.match(recv):
        return False, False, True
    return recv_type in {"ByteBuffer", "PacketReader", "DataInputStream", ""}, False, False


def _handle_decode_node(
    node,
    ctx: MethodContext,
    source_bytes: bytes,
    source_lines: list[str],
    file_path: str,
    reported_lines: set[int],
    decoded_vars: set[str],
) -> dict[str, Any] | None:
    text = node_text(node, source_bytes)
    is_binary, is_parse, is_rs = _classify_decode(text, ctx.local_types)
    if not is_binary and not is_parse and not is_rs:
        return None
    parent = node.parent
    if parent is not None and parent.type == "cast_expression":
        cast_type = node_text(parent.child_by_field_name("type"), source_bytes)
        if cast_type in {"int", "long", "short"}:
            start_line, end_line = line_span(parent)
            if start_line not in reported_lines:
                reported_lines.add(start_line)
                return make_finding(
                    rule_id="AC-005",
                    file_path=file_path,
                    start_line=start_line,
                    end_line=end_line,
                    method=ctx.name,
                    visibility=ctx.visibility,
                    snippet=snippet_for_span(source_lines, start_line, end_line),
                    rationale=(
                        f"浮点解析 `{text.strip()}` 直接强转为 `{cast_type}`，缺少 Double.isFinite/"
                        "Float.isFinite 与非负校验，NaN/Inf 将静默饱和为 0 或 MAX_VALUE。"
                    ),
                )
        return None
    if parent is not None and parent.type == "variable_declarator" and not is_rs:
        name_node = parent.child_by_field_name("name")
        if name_node is not None:
            decoded_vars.add(node_text(name_node, source_bytes).strip())
        return None
    if is_binary and not is_rs and ctx.name not in {"readF32", "readVec3"}:
        start_line, end_line = line_span(node)
        if start_line not in reported_lines:
            reported_lines.add(start_line)
            return make_finding(
                rule_id="AC-005",
                file_path=file_path,
                start_line=start_line,
                end_line=end_line,
                method=ctx.name,
                visibility=ctx.visibility,
                snippet=snippet_for_span(source_lines, start_line, end_line),
                rationale=f"二进制浮点解码 `{text.strip()}` 未执行 isFinite/isFiniteVec3 校验即使用。",
            )
    return None


def _check_decode_calls(
    ctx: MethodContext,
    source_bytes: bytes,
    source_lines: list[str],
    file_path: str,
    reported_lines: set[int],
) -> tuple[list[dict[str, Any]], set[str]]:
    findings: list[dict[str, Any]] = []
    decoded_vars: set[str] = set()
    for node in ctx.invocations:
        hit = _handle_decode_node(
            node, ctx, source_bytes, source_lines, file_path, reported_lines, decoded_vars
        )
        if hit is not None:
            findings.append(hit)
    return findings, decoded_vars


def _check_nan_bypass(
    ctx: MethodContext,
    seed_vars: set[str],
    if_nodes: list[tuple[Any, str]],
    guarded_at: dict[str, int],
    pos_ranges: list[tuple[str, int, int]],
    source_lines: list[str],
    file_path: str,
    reported_lines: set[int],
) -> list[dict[str, Any]]:
    findings: list[dict[str, Any]] = []
    for if_node, ctext in if_nodes:
        if FINITE_CALL_RE.search(ctext) or IS_NAN_RE.search(ctext):
            continue
        for m in NAN_BYPASS_RE.finditer(ctext):
            var = m.group(1) or m.group(2)
            if not var or var not in seed_vars or _is_guarded(var, if_node.start_byte, guarded_at, pos_ranges):
                continue
            start_line, end_line = line_span(if_node)
            if start_line not in reported_lines:
                reported_lines.add(start_line)
                findings.append(
                    make_finding(
                        rule_id="AC-005",
                        file_path=file_path,
                        start_line=start_line,
                        end_line=end_line,
                        method=ctx.name,
                        visibility=ctx.visibility,
                        snippet=snippet_for_span(source_lines, start_line, end_line),
                        rationale=(
                            f"区间校验 `{ctext.strip()}` 在 IEEE-754 语义下会被 NaN 绕过"
                            f"（NaN 与边界比较均为 false），且此前缺少对 `{var}` 的 isFinite 守卫。"
                        ),
                    )
                )
    return findings


def _first_unguarded_var(
    text: str,
    origin_map: dict[str, set[str]],
    target_byte: int,
    guarded_at: dict[str, int],
    pos_ranges: list[tuple[str, int, int]],
    skip_arrays: dict[str, str] | None = None,
) -> str | None:
    for var, roots in origin_map.items():
        if skip_arrays and skip_arrays.get(var, "").endswith("[]"):
            continue
        if not re.search(rf"\b{re.escape(var)}\b", text):
            continue
        if all(_is_guarded(r, target_byte, guarded_at, pos_ranges) for r in roots):
            continue
        if not _is_guarded(var, target_byte, guarded_at, pos_ranges):
            return var
    return None


def _check_invocation_sinks(
    ctx: MethodContext,
    origin_map: dict[str, set[str]],
    guarded_at: dict[str, int],
    pos_ranges: list[tuple[str, int, int]],
    source_bytes: bytes,
    source_lines: list[str],
    file_path: str,
    reported_lines: set[int],
) -> list[dict[str, Any]]:
    findings: list[dict[str, Any]] = []
    for node in ctx.invocations:
        text = node_text(node, source_bytes)
        is_clamp = bool(CLAMP_NESTED_RE.search(text))
        is_pos = bool(POS_SINK_RE.search(text))
        args = node.child_by_field_name("arguments")
        if (not is_clamp and not is_pos) or args is None:
            continue
        var = _first_unguarded_var(node_text(args, source_bytes), origin_map, node.start_byte, guarded_at, pos_ranges)
        if var is None:
            continue
        start_line, end_line = line_span(node)
        if start_line not in reported_lines:
            reported_lines.add(start_line)
            kind = "Math.max/Math.min 夹紧（NaN 会直接穿透）" if is_clamp else "坐标/状态敏感写入"
            findings.append(
                make_finding(
                    rule_id="AC-005",
                    file_path=file_path,
                    start_line=start_line,
                    end_line=end_line,
                    method=ctx.name,
                    visibility=ctx.visibility,
                    snippet=snippet_for_span(source_lines, start_line, end_line),
                    rationale=f"未做 isFinite/isFiniteVec3 校验的浮点值 `{var}` 流入{kind} `{text.strip()}`。",
                )
            )
    return findings


def _check_cast_sinks(
    ctx: MethodContext,
    origin_map: dict[str, set[str]],
    float_params: dict[str, str],
    guarded_at: dict[str, int],
    pos_ranges: list[tuple[str, int, int]],
    source_bytes: bytes,
    source_lines: list[str],
    file_path: str,
    reported_lines: set[int],
) -> list[dict[str, Any]]:
    findings: list[dict[str, Any]] = []
    for node in ctx.casts:
        cast_type_node = node.child_by_field_name("type")
        val_node = node.child_by_field_name("value")
        if cast_type_node is None or val_node is None:
            continue
        cast_type = node_text(cast_type_node, source_bytes)
        if cast_type not in {"int", "long", "short"}:
            continue
        var = _first_unguarded_var(
            node_text(val_node, source_bytes), origin_map, node.start_byte, guarded_at, pos_ranges, float_params
        )
        if var is None:
            continue
        start_line, end_line = line_span(node)
        if start_line not in reported_lines:
            reported_lines.add(start_line)
            findings.append(
                make_finding(
                    rule_id="AC-005",
                    file_path=file_path,
                    start_line=start_line,
                    end_line=end_line,
                    method=ctx.name,
                    visibility=ctx.visibility,
                    snippet=snippet_for_span(source_lines, start_line, end_line),
                    rationale=f"未校验有限性的浮点变量 `{var}` 直接强转为 `{cast_type}`，存在 NaN/Inf 饱和穿透风险。",
                )
            )
    return findings


def _public_float_params(ctx: MethodContext) -> dict[str, str]:
    if ctx.visibility not in {"public", "package", "protected"}:
        return {}
    return {pname: ptype for ptype, pname in ctx.params if ptype in FLOAT_PARAM_TYPES}


def scan_ac005(
    contexts: list[MethodContext], source_bytes: bytes, source_lines: list[str], file_path: str
) -> list[dict[str, Any]]:
    findings: list[dict[str, Any]] = []
    for ctx in contexts:
        reported_lines: set[int] = set()
        decode_hits, decoded_vars = _check_decode_calls(ctx, source_bytes, source_lines, file_path, reported_lines)
        findings.extend(decode_hits)
        float_params = _public_float_params(ctx)
        seed_vars = set(float_params.keys()) | decoded_vars
        if not seed_vars:
            continue
        guarded_at, pos_ranges, if_nodes = _index_guards(ctx, source_bytes)
        findings.extend(
            _check_nan_bypass(
                ctx, seed_vars, if_nodes, guarded_at, pos_ranges, source_lines, file_path, reported_lines
            )
        )
        origin_map = _expand_tainted_locals(seed_vars, ctx.local_inits, source_bytes)
        findings.extend(
            _check_invocation_sinks(
                ctx, origin_map, guarded_at, pos_ranges, source_bytes, source_lines, file_path, reported_lines
            )
        )
        findings.extend(
            _check_cast_sinks(
                ctx, origin_map, float_params, guarded_at, pos_ranges,
                source_bytes, source_lines, file_path, reported_lines,
            )
        )
    return findings
