# 【模块职责】在缺少 tree-sitter-java 依赖时提供基于纯 Python 行级解析的经济数值反外挂回退检测器（AC-001/005/006）。
# 【上游入口与下游输出】由 l109_rules_economy 在 RuntimeError 时调用；输出与 AST 路径一致的告警字典列表。
# 【线程模型与不变量】纯函数只读扫描，不修改源码、不执行 Java 代码；复用 l109_ast_utils.make_finding 保持契约一致。
# 【安全修改指南】保持与 l109_ac001/005/006 相同的白名单、可见性严重度与性能预算；变更后运行 l109_test_economy_rules.py。

from __future__ import annotations

from dataclasses import dataclass
import re
from typing import Any

from l109_ast_utils import make_finding, snippet_for_span, to_snake

_ASSET_RE = re.compile(
    r"(?:^|_)(?:gold|dia|diamonds?|cash|boundcost|quartz|points?|coins?|shards?|exp|xp|"
    r"stackcount|stack_count|quantity|qty|units?|price|reward|fee|itemcount|item_count|"
    r"payout|wallet|balance|currency|mileage|gems?|tokens?|credits?)(?:$|_)",
    re.I,
)
_NON_ASSET_RE = re.compile(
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
_SQL_ADD_RE = re.compile(
    r"\bUPDATE\s+[`\"\[]?\w+[`\"\]]?\s+SET\b.*?\b"
    r"(gold|dia|diamonds|cash|quartz|points|coins|shards|exp|xp|stack_count|"
    r"quantity|qty|units|price|reward|fee|currency|balance|mileage|gems|tokens)"
    r"\s*=\s*\1\s*\+\s*\?",
    re.I | re.DOTALL,
)
_SQL_CLAMP_RE = re.compile(
    r"\bBETWEEN\s+0\s+AND\s+(?:\?|[0-9]+|\w+)|<=\s*(?:2147483647|\?)|"
    r"<\s*(?:2147483647|\?)|\bMIN\s*\(|\bCASE\s+WHEN\b",
    re.I,
)
_HEADROOM_RE = re.compile(
    r"(?:MAX_VALUE|MAX_GOLD|MAX_WALLET|MAX_BALANCE|2147483647)\s*[-/]|"
    r"BigInteger\.|longValueExact|addExact|multiplyExact"
)
_EXACT_RE = re.compile(r"\b(?:Math\.(?:addExact|multiplyExact)|BigInteger)\b")
_TIME_UTF16_RE = re.compile(
    r"(?:nowMs|expirationTimeMs|extendMs|expiresAt|ttlMs|millis|Duration|UTF_16|codeUnits)", re.I
)
_LOCAL_DECL_RE = re.compile(
    r"^(?:final\s+)?(?!return\b|throw\b|if\b|else\b|for\b|while\b|case\b)"
    r"([A-Za-z_][\w<>\[\]]*)\s+([A-Za-z_]\w*)\s*=(?!=)"
)
_ASSIGN_EQ_RE = re.compile(r"(?<![=!<>+\-*/])=(?!=)")
_IDENT_RE = re.compile(r"\b([A-Za-z_]\w*)\b")
_STR_LIT_RE = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"')
_CONTROL_KW = frozenset({"if", "for", "while", "switch", "catch", "try", "else", "do", "synchronized", "new"})
_SKIP_BLOCK_PREFIX = ("if ", "if(", "for ", "for(", "while ", "while(", "switch ", "switch(", "catch ", "catch(", "else", "try", "synchronized")
_METHOD_SIG_RE = re.compile(
    r"(?P<mods>(?:(?:public|private|protected|static|final|abstract|synchronized|native|default)\s+)*)"
    r"(?:<[^>{};]+>\s+)?(?P<ret>[A-Za-z_][\w<>\[\].?, ]*?)\s+"
    r"(?P<name>[A-Za-z_]\w*)\s*\((?P<params>[^()]*)\)\s*(?:throws\s+[\w.,\s]+)?\{\s*$"
)
_FLOAT_TYPES = frozenset({"float", "double", "Float", "Double", "float[]", "double[]"})
_PARSE_CAST_RE = re.compile(r"\(\s*(int|long|short)\s*\)\s*(?:Double\.parseDouble|Float\.parseFloat)\s*\(")
_DECODE_ASSIGN_RE = re.compile(
    r"\b([A-Za-z_]\w*)\s*=\s*(?:Double\.parseDouble|Float\.parseFloat|"
    r"Float\.intBitsToFloat|Double\.longBitsToDouble|readF32)\s*\("
)
_FINITE_GUARD_RE = re.compile(
    r"(?:(?:Float|Double)\.isFinite|\bisFinite(?:Vec3|Pos|Float|Double)?|\brequireFinite\w*)\s*\(\s*(\w+)"
)
_IS_NAN_RE = re.compile(r"(?:Float|Double)\.isNaN\s*\(\s*(\w+)")
_IS_INF_RE = re.compile(r"(?:Float|Double)\.isInfinite\s*\(\s*(\w+)")
_NEGATED_RANGE_RE = re.compile(
    r"!\s*\([^;{}]*\b(\w+)\b\s*(?:>=|>)\s*[^&|;]+&&[^;{}]*\b\1\b\s*(?:<=|<)"
    r"|!\s*\([^;{}]*\b(\w+)\b\s*(?:<=|<)\s*[^&|;]+&&[^;{}]*\b\2\b\s*(?:>=|>)"
)
_NAN_BYPASS_RE = re.compile(
    r"\b(\w+)\b\s*(?:<|<=)\s*[^|&;]+\|\|[^;{}]*\b\1\b\s*(?:>|>=)"
    r"|\b(\w+)\b\s*(?:>|>=)\s*[^|&;]+\|\|[^;{}]*\b\2\b\s*(?:<|<=)"
)
_ONE_SIDED_CMP_RE = re.compile(r"\b(\w+)\b\s*(?:>|>=|<|<=)\s*[-+]?[0-9]")
_POS_SINK_RE = re.compile(r"\b(?:scenePosition|lastPosition|setPosition|setPos|teleport|moveTo)\s*\(", re.I)
_CLAMP_NESTED_RE = re.compile(r"\bMath\.max\s*\([^;]*\bMath\.min\s*\(|\bMath\.min\s*\([^;]*\bMath\.max\s*\(")
_INT_CAST_RE = re.compile(r"\(\s*(int|long|short)\s*\)\s*([A-Za-z_]\w*)")
_DEDUCT_METHOD_RE = re.compile(r"(?:^|_)(?:charge|deduct|consume|spend|debit|take|withdraw|pay|buy)(?:$|[A-Z_])", re.I)
_SIGNED_DELTA_WHITELIST = frozenset({
    "gold", "adjustcharacterwallet", "adjustcharactercurrency", "movegold",
    "applydelta", "adddelta", "updatewalletdelta", "adjustwallet",
    "adjustcurrency", "applycharacterrewarddeltas",
})
_NUMERIC_TYPES = frozenset({"int", "long", "short", "Integer", "Long"})
_QTY_PARAM_RE = re.compile(
    r"(?:^|_)(?:cost|amount|count|qty|quantity|price|fee|gold|dia|diamonds?|points?|units?|"
    r"needed|spend|deduct|value|num|shards?|coins?|cash|quartz|exp|charge|debit|pay)(?:$|_)",
    re.I,
)
_NON_QTY_PARAM_RE = re.compile(
    r"(?:^|_)(?:account|owner|character|player|id|slot|tab|index|idx|opcode|time|millis|"
    r"seconds?|now|version|page|limit|cap|max|min|tier|level)(?:$|_)",
    re.I,
)
_SQL_SUB_RE = re.compile(
    r"\bUPDATE\s+[`\"\[]?\w+[`\"\]]?\s+SET\b.*?\b"
    r"(gold|dia|diamonds|cash|quartz|points|coins|shards|exp|xp|stack_count|"
    r"quantity|qty|units|balance|currency|mileage|gems|tokens|credits)\s*=\s*\1\s*-\s*\?",
    re.I | re.DOTALL,
)
_REJECT_GUARD_RE = re.compile(
    r"\b(\w+)\b\s*(?:<=|<)\s*(?:0L?|1L?)\b|\b(?:0L?|1L?)\s*(?:>=|>)\s*\b(\w+)\b|"
    r"!\s*\(\s*\b(\w+)\b\s*(?:>\s*0L?|>=\s*1L?)\s*\)"
)
_EQ_ZERO_RE = re.compile(r"\b(\w+)\b\s*==\s*0L?\b|\b0L?\s*==\s*\b(\w+)\b")
_NEG_DEBIT_CALL_RE = re.compile(
    r"\b(?:adjustCharacterWallet|adjustCharacterCurrency|EconomyTransaction\.gold|"
    r"moveGold|deduct\w*|charge\w*|spend\w*)\s*\([^;]*-\s*(\w+)"
)


@dataclass
class _FastMethod:
    name: str
    visibility: str
    params: list[tuple[str, str]]
    lines: list[tuple[int, str]]


def _emit(rule_id: str, file_path: str, line_no: int, method: _FastMethod,
          source_lines: list[str], rationale: str, severity_override: str | None = None) -> dict[str, Any]:
    return make_finding(
        rule_id=rule_id, file_path=file_path, start_line=line_no, end_line=line_no,
        method=method.name, visibility=method.visibility,
        snippet=snippet_for_span(source_lines, line_no, line_no),
        rationale=rationale, severity_override=severity_override,
    )


def _parse_params(params_text: str) -> list[tuple[str, str]]:
    if not params_text.strip():
        return []
    result: list[tuple[str, str]] = []
    for part in params_text.split(","):
        cleaned = re.sub(r"@\w+(?:\([^)]*\))?\s*", "", part).replace("final ", "").strip()
        tokens = cleaned.rsplit(None, 1)
        if len(tokens) == 2:
            result.append((tokens[0].replace(" ", "").replace("...", "[]"), tokens[1].strip()))
    return result


def _vis_from_mods(mods: str) -> str:
    tokens = set(mods.split())
    for level in ("public", "protected", "private"):
        if level in tokens:
            return level
    return "package"


def _strip_single_line(line: str, in_block: bool, in_tb: bool) -> tuple[str, bool, bool]:
    if '"""' in line:
        if line.count('"""') % 2 == 1:
            in_tb = not in_tb
        return ("" if in_tb else line), in_block, in_tb
    if in_tb:
        return "", in_block, in_tb
    if in_block:
        end_idx = line.find("*/")
        if end_idx == -1:
            return "", True, False
        line, in_block = line[end_idx + 2 :], False
    if "/*" in line:
        s_idx = line.find("/*")
        e_idx = line.find("*/", s_idx + 2)
        if e_idx != -1:
            line = line[:s_idx] + line[e_idx + 2 :]
        else:
            line, in_block = line[:s_idx], True
    slash = line.find("//")
    if slash != -1 and '"' not in line[:slash]:
        line = line[:slash]
    return line, in_block, in_tb


def _match_method_header(candidate: str) -> _FastMethod | None:
    if "(" not in candidate or candidate.startswith(_SKIP_BLOCK_PREFIX):
        return None
    if re.search(r"\b(?:class|interface|enum|record)\b", candidate):
        return None
    m = _METHOD_SIG_RE.search(candidate)
    if not m or m.group("name") in _CONTROL_KW:
        return None
    return _FastMethod(m.group("name"), _vis_from_mods(m.group("mods")), _parse_params(m.group("params")), [])


def _extract_methods_fast(source_lines: list[str]) -> list[_FastMethod]:
    methods: list[_FastMethod] = []
    current: _FastMethod | None = None
    depth, in_block, in_tb = 0, False, False
    hdr_buf: list[str] = []
    for idx, raw_line in enumerate(source_lines, 1):
        line, in_block, in_tb = _strip_single_line(raw_line, in_block, in_tb)
        stripped = line.strip()
        if current is not None:
            current.lines.append((idx, stripped))
            depth += stripped.count("{") - stripped.count("}")
            if depth <= 0:
                methods.append(current)
                current, depth = None, 0
            continue
        if not stripped or stripped.startswith(("@", "package ", "import ")):
            continue
        if "{" in stripped:
            candidate = " ".join((*hdr_buf, stripped)).strip() if hdr_buf else stripped
            hdr_buf = []
            current = _match_method_header(candidate)
            depth = stripped.count("{") - stripped.count("}") if current is not None else 0
            if current is not None and depth <= 0:
                methods.append(current)
                current, depth = None, 0
            continue
        if ";" in stripped or "}" in stripped:
            hdr_buf = []
            continue
        if "(" in stripped or hdr_buf:
            hdr_buf.append(stripped)
    return methods


def _is_asset(name: str) -> bool:
    if not name:
        return False
    snake = to_snake(name)
    return not _NON_ASSET_RE.search(snake) and bool(_ASSET_RE.search(snake))


def _is_safe_ac001(code: str, lhs: str, lhs_type: str, local_types: dict[str, str], in_loop: bool) -> bool:
    if _EXACT_RE.search(code) or _TIME_UTF16_RE.search(code) or '""' in code or "String " in code:
        return True
    if lhs_type in _FLOAT_TYPES or (lhs and _NON_ASSET_RE.search(to_snake(lhs))):
        return True
    if re.search(r"\b\d+\.\d+[fFdD]?\b|\b\d+[fFdD]\b", code):
        return True
    idents = _IDENT_RE.findall(code)
    if any(local_types.get(i, "") in _FLOAT_TYPES for i in idents):
        return True
    if re.search(r"\bMath\.(?:min|ceil|floor|round|floorMod)\s*\(", code):
        return True
    if "+=" in code:
        rhs = code.split("+=", 1)[1].strip().rstrip(";")
        return rhs in {"1", "1L"} or (lhs_type == "long" and not in_loop)
    if "==" in code and any(local_types.get(i, "") == "long" for i in idents):
        return True
    if "+" in code and "*" not in code and (lhs_type == "long" or "(long)" in code or re.search(r"\b\d+[lL]\b", code)):
        return True
    if "*" in code and re.search(r"\b\d{1,4}[lL]\b", code):
        return True
    return bool(re.search(r"\+\s*1\b", code)) and not _is_asset(lhs)


def _scan_method_ac001(method: _FastMethod, local_types: dict[str, str],
                       source_lines: list[str], file_path: str) -> list[dict[str, Any]]:
    findings: list[dict[str, Any]] = []
    reported: set[int] = set()
    in_loop = False
    for line_no, raw in method.lines:
        if raw.startswith(("for ", "for(", "while ", "while(")):
            in_loop = True
        if ("MAX_" in raw or "2147483647" in raw or "Exact" in raw or "BigInteger" in raw) and _HEADROOM_RE.search(raw):
            break
        if "UPDATE" in raw.upper():
            sql_m = _SQL_ADD_RE.search(raw)
            if sql_m and not _SQL_CLAMP_RE.search(raw) and line_no not in reported:
                reported.add(line_no)
                col = sql_m.group(1)
                findings.append(_emit("AC-001", file_path, line_no, method, source_lines,
                                      f"资产累加 SQL `SET {col} = {col} + ?` 缺少上限夹紧条件且未见前置余量校验。"))
                continue
        if ("+" not in raw and "*" not in raw) or line_no in reported:
            continue
        code = _STR_LIT_RE.sub('""', raw) if '"' in raw else raw
        if not re.search(r"(\+=|\*=|\s[+*]\s)", code):
            continue
        assign_m = _ASSIGN_EQ_RE.search(code)
        lhs = code[: assign_m.start()].strip().split()[-1].split(".")[-1] if assign_m else ""
        idents = _IDENT_RE.findall(code)
        if (not _is_asset(lhs) and not any(_is_asset(i) for i in idents)) or _is_safe_ac001(
            code, lhs, local_types.get(lhs, ""), local_types, in_loop
        ):
            continue
        reported.add(line_no)
        findings.append(_emit("AC-001", file_path, line_no, method, source_lines,
                              f"资产算术表达式 `{raw}` 未使用精确算术且缺少前置余量溢出守卫。"))
    return findings


def _update_ac005_guards(code: str, guarded: set[str], nan_seen: set[str], inf_seen: set[str]) -> None:
    for m in _FINITE_GUARD_RE.finditer(code):
        guarded.add(m.group(1))
    for m in _NEGATED_RANGE_RE.finditer(code):
        var = m.group(1) or m.group(2)
        if var:
            guarded.add(var)
    for m in _IS_NAN_RE.finditer(code):
        nan_seen.add(m.group(1))
    for m in _IS_INF_RE.finditer(code):
        inf_seen.add(m.group(1))
    guarded.update(nan_seen & inf_seen)


def _check_ac005_if(code: str, raw: str, line_no: int, method: _FastMethod,
                    tainted: set[str], guarded: set[str], one_sided: set[str],
                    source_lines: list[str], file_path: str) -> dict[str, Any] | None:
    if _FINITE_GUARD_RE.search(code) or _IS_NAN_RE.search(code):
        return None
    for m in _NAN_BYPASS_RE.finditer(code):
        var = m.group(1) or m.group(2)
        if var and var in tainted and var not in guarded:
            return _emit("AC-005", file_path, line_no, method, source_lines,
                         f"区间校验 `{raw}` 会被 NaN 绕过且缺少对 `{var}` 的 isFinite 守卫。")
    for m in _ONE_SIDED_CMP_RE.finditer(code):
        if m.group(1) in tainted and m.group(1) not in guarded:
            one_sided.add(m.group(1))
    return None


def _check_ac005_sink(code: str, raw: str, line_no: int, method: _FastMethod,
                      tainted: set[str], guarded: set[str], one_sided: set[str],
                      source_lines: list[str], file_path: str) -> dict[str, Any] | None:
    is_sink = bool(_POS_SINK_RE.search(code) or _CLAMP_NESTED_RE.search(code))
    cast_m = _INT_CAST_RE.search(code)
    field_assign = bool(re.search(r"\bthis\.\w+\s*=\s*(\w+)\b", code))
    for var in tainted:
        if var in guarded or not re.search(rf"\b{re.escape(var)}\b", code):
            continue
        if is_sink or (cast_m and cast_m.group(2) == var) or (field_assign and var in one_sided):
            return _emit("AC-005", file_path, line_no, method, source_lines,
                         f"未做 isFinite/isFiniteVec3 校验的浮点值 `{var}` 流入敏感操作 `{raw}`。")
    return None


def _scan_method_ac005(method: _FastMethod, source_lines: list[str], file_path: str) -> list[dict[str, Any]]:
    tainted = {p for t, p in method.params if t in _FLOAT_TYPES} if method.visibility != "private" else set()
    if not tainted and not any(
        ("parseDouble" in r or "parseFloat" in r or "intBitsToFloat" in r or "longBitsToDouble" in r or "readF32" in r)
        for _, r in method.lines
    ):
        return []
    guarded, nan_seen, inf_seen, one_sided = set(), set(), set(), set()
    findings: list[dict[str, Any]] = []
    reported: set[int] = set()
    for line_no, raw in method.lines:
        code = _STR_LIT_RE.sub('""', raw) if '"' in raw else raw
        _update_ac005_guards(code, guarded, nan_seen, inf_seen)
        dec_m = _DECODE_ASSIGN_RE.search(code)
        if dec_m:
            tainted.add(dec_m.group(1))
        assign_m = _ASSIGN_EQ_RE.search(code) if (tainted and not code.startswith("if")) else None
        if assign_m:
            lhs = code[: assign_m.start()].strip().split()[-1]
            rhs = code[assign_m.end() :]
            if any(re.search(rf"\b{re.escape(v)}\b", rhs) and v not in guarded for v in tainted):
                tainted.add(lhs)
        if line_no in reported:
            continue
        if _PARSE_CAST_RE.search(code):
            reported.add(line_no)
            findings.append(_emit("AC-005", file_path, line_no, method, source_lines,
                                  "浮点解析直接强转为整数类型，缺少 Double.isFinite/Float.isFinite 校验。"))
            continue
        if not tainted:
            continue
        hit = (
            _check_ac005_if(code, raw, line_no, method, tainted, guarded, one_sided, source_lines, file_path)
            if code.startswith("if")
            else _check_ac005_sink(code, raw, line_no, method, tainted, guarded, one_sided, source_lines, file_path)
        )
        if hit is not None:
            reported.add(line_no)
            findings.append(hit)
    return findings


def _select_qty_params(method: _FastMethod) -> list[str]:
    is_deduct = bool(_DEDUCT_METHOD_RE.search(method.name))
    selected: list[str] = []
    for ptype, pname in method.params:
        if ptype not in _NUMERIC_TYPES:
            continue
        snake = to_snake(pname)
        if (snake == "delta" or snake.endswith("_delta")) and not is_deduct:
            continue
        if not _NON_QTY_PARAM_RE.search(snake) and _QTY_PARAM_RE.search(snake):
            selected.append(pname)
    return selected


def _severity_ac006(vis: str, has_eq_zero: bool, has_sql_sub: bool) -> str:
    if vis == "private":
        return "MEDIUM"
    if vis == "public" and (has_eq_zero or has_sql_sub):
        return "CRITICAL"
    return "HIGH"


def _find_deduct_param(code: str, qty_set: set[str], derived: dict[str, set[str]], guarded: set[str]) -> str | None:
    neg_m = _NEG_DEBIT_CALL_RE.search(code)
    if neg_m and neg_m.group(1) in qty_set:
        return neg_m.group(1)
    if "-=" in code or bool(re.search(r"\.(?:remove|deduct|consume|spend)\s*\(", code)):
        for var, roots in derived.items():
            if not (roots & guarded) and re.search(rf"\b{re.escape(var)}\b", code):
                return next(iter(roots))
    return None


def _update_ac006_state(code: str, line_no: int, qty_set: set[str], guarded: set[str],
                        eq_zero_line: dict[str, int], derived: dict[str, set[str]]) -> bool:
    if "<" in code or ">" in code:
        for m in _REJECT_GUARD_RE.finditer(code):
            var = m.group(1) or m.group(2) or m.group(3)
            if var in qty_set:
                guarded.add(var)
    if code.startswith("if"):
        for m in _EQ_ZERO_RE.finditer(code):
            var = m.group(1) or m.group(2)
            if var in qty_set and var not in eq_zero_line:
                eq_zero_line[var] = line_no
        return True
    assign_m = _ASSIGN_EQ_RE.search(code)
    if assign_m:
        lhs, rhs = code[: assign_m.start()].strip().split()[-1], code[assign_m.end() :]
        roots = {r for v, vr in derived.items() if re.search(rf"\b{re.escape(v)}\b", rhs) for r in vr}
        if roots:
            derived[lhs] = roots
    return False


def _record_ac006_hit(
    param: str, line_no: int, eq_zero_line: dict[str, int], reported: set[int],
    findings: list[dict[str, Any]], method: _FastMethod, source_lines: list[str], file_path: str, is_sql: bool,
) -> None:
    line = eq_zero_line.get(param, line_no)
    if line in reported:
        return
    reported.add(line)
    suffix = f"执行减法 SQL 前缺少对 `{param}` 的正数守卫。" if is_sql else f"在扣减 `{param}` 前缺少 `<= 0` 正数守卫。"
    findings.append(_emit(
        "AC-006", file_path, line, method, source_lines, f"扣费方法 `{method.name}` {suffix}",
        _severity_ac006(method.visibility, param in eq_zero_line, is_sql),
    ))


def _scan_method_ac006(method: _FastMethod, source_lines: list[str], file_path: str) -> list[dict[str, Any]]:
    if method.name.lower() in _SIGNED_DELTA_WHITELIST:
        return []
    qty_params = _select_qty_params(method)
    if not qty_params:
        return []
    qty_set, is_deduct = set(qty_params), bool(_DEDUCT_METHOD_RE.search(method.name))
    guarded, eq_zero_line, reported = set(), {}, set()
    derived: dict[str, set[str]] = {q: {q} for q in qty_params}
    findings: list[dict[str, Any]] = []
    for line_no, raw in method.lines:
        code = _STR_LIT_RE.sub('""', raw) if '"' in raw else raw
        if _update_ac006_state(code, line_no, qty_set, guarded, eq_zero_line, derived):
            continue
        if "UPDATE" in raw.upper() and _SQL_SUB_RE.search(raw):
            unguarded = [p for p in qty_params if p not in guarded]
            if unguarded:
                _record_ac006_hit(unguarded[0], line_no, eq_zero_line, reported, findings, method, source_lines, file_path, True)
            continue
        hit_p = _find_deduct_param(code, qty_set, derived, guarded) if is_deduct else None
        if hit_p and hit_p not in guarded:
            _record_ac006_hit(hit_p, line_no, eq_zero_line, reported, findings, method, source_lines, file_path, False)
    return findings


def _collect_local_types_fast(method: _FastMethod) -> dict[str, str]:
    types = {pname: ptype for ptype, pname in method.params}
    for _, raw in method.lines:
        m = _LOCAL_DECL_RE.match(raw)
        if m:
            types[m.group(2)] = m.group(1)
    return types


def scan_java_source_fallback(display_path: str, source_text: str, enabled_rules: set[str]) -> list[dict[str, Any]]:
    source_lines = source_text.splitlines()
    run_001, run_005, run_006 = "AC-001" in enabled_rules, "AC-005" in enabled_rules, "AC-006" in enabled_rules
    findings: list[dict[str, Any]] = []
    for method in _extract_methods_fast(source_lines):
        if not method.lines:
            continue
        if run_001 and any(("+" in r or "*" in r or "UPDATE" in r or "update" in r) for _, r in method.lines):
            findings.extend(_scan_method_ac001(method, _collect_local_types_fast(method), source_lines, display_path))
        if run_005:
            findings.extend(_scan_method_ac005(method, source_lines, display_path))
        if run_006:
            findings.extend(_scan_method_ac006(method, source_lines, display_path))
    findings.sort(key=lambda item: (item["file_path"], item["start_line"], item["rule_id"]))
    return findings
