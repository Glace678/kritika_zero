# 【模块职责】加载 l109_rules_pr1468.json 并基于统一 FileIR 执行 AC-001 至 AC-006 反外挂静态检测。
# 【上游入口与下游输出】由 l109_java_anticheat_lint 调用；接收 FileIR，输出确定性排序的 Finding 列表。
# 【线程模型与不变量】所有正则在加载阶段只读编译；仅读取 IR 字段，保证确定性输出与稳定指纹。
# 【安全修改指南】新增或调整规则时同步更新 l109_rules_pr1468.json 与 l109_fixtures/ 30 样本回归套件。
"""Rule registry loader and AC-001..AC-006 static analyzers operating on FileIR."""

from __future__ import annotations

from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import re
from typing import Any

from l109_ir import FileIR, Finding, MethodIR, StatementIR

REQUIRED_RULE_IDS = ("AC-001", "AC-002", "AC-003", "AC-004", "AC-005", "AC-006")


@dataclass(frozen=True)
class RuleMeta:
    rule_id: str
    name: str
    title: str
    severity: str
    level: str
    cwe: str
    enabled: bool
    description: str
    remediation: str
    params: dict[str, Any]


class RulesConfigError(ValueError):
    """Raised when l109_rules_pr1468.json is missing or invalid."""


def load_rules(rules_path: Path) -> dict[str, RuleMeta]:
    if not rules_path.is_file():
        raise RulesConfigError(f"规则配置文件不存在: {rules_path}")
    try:
        raw = json.loads(rules_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise RulesConfigError(f"规则配置文件解析失败: {exc}") from exc
    items = raw.get("rules")
    if not isinstance(items, list) or not items:
        raise RulesConfigError("规则配置缺少非空 rules 数组")
    rules: dict[str, RuleMeta] = {}
    for entry in items:
        rid = str(entry.get("id", "")).strip()
        if not rid:
            raise RulesConfigError("规则配置存在缺失 id 的条目")
        rules[rid] = RuleMeta(
            rule_id=rid,
            name=str(entry.get("name", rid)),
            title=str(entry.get("title", rid)),
            severity=str(entry.get("severity", "HIGH")),
            level=str(entry.get("level", "error")),
            cwe=str(entry.get("cwe", "")),
            enabled=bool(entry.get("enabled", True)),
            description=str(entry.get("description", "")),
            remediation=str(entry.get("remediation", "")),
            params=dict(entry.get("params", {})),
        )
    missing = [rid for rid in REQUIRED_RULE_IDS if rid not in rules]
    if missing:
        raise RulesConfigError(f"规则配置缺少必需规则: {', '.join(missing)}")
    return rules


def make_fingerprint(rule_id: str, rel_path: str, method_name: str, code_text: str) -> str:
    norm_path = rel_path.replace("\\", "/")
    norm_code = re.sub(r"\s+", " ", code_text).strip()
    payload = f"{rule_id}|{norm_path}|{method_name}|{norm_code}".encode("utf-8")
    return hashlib.sha256(payload).hexdigest()[:16]


def _build_finding(
    rule: RuleMeta,
    rel_path: str,
    method: MethodIR,
    stmt: StatementIR,
    message: str,
) -> Finding:
    fp = make_fingerprint(rule.rule_id, rel_path, method.name, stmt.code_text)
    return Finding(
        rule_id=rule.rule_id,
        rule_name=rule.name,
        severity=rule.severity,
        level=rule.level,
        cwe=rule.cwe,
        path=rel_path.replace("\\", "/"),
        line=stmt.line,
        column=stmt.column,
        method_name=method.name,
        message=message,
        snippet=stmt.snippet,
        remediation=rule.remediation,
        fingerprint=fp,
    )


_ASSET_RE = re.compile(
    r"\b(?:[a-zA-Z_]*?(?:gold|diamond|diam|balance|currency|coins?|credits?|"
    r"gems?|experience|exp|stock|inventory|money|funds?|silver|cash|zen|"
    r"tickets?|tokens?|points?|reward|wallet|deposit|totalCost|totalPrice|"
    r"totalGold|totalExp))\b",
    re.IGNORECASE,
)
_AC001_ARITH_RE = re.compile(r"(\+=|\*=|\s[+*]\s)")
_AC001_SAFE_RE = re.compile(
    r"\b(?:Math\s*\.\s*(?:addExact|multiplyExact)|BigInteger|BigDecimal|"
    r"MAX_VALUE|MAX_[A-Z0-9_]+|checkOverflow|safeAdd|safeMultiply|saturatedAdd|"
    r"clampAsset|overflow)\b"
)
_AC001_STRING_RE = re.compile(r'\bString\b|""\s*\+|\+\s*""|logger\.|log\.|System\.out')


def _check_ac001(
    method: MethodIR,
    rel_path: str,
    rule: RuleMeta,
    out: list[Finding],
) -> None:
    guarded = False
    for stmt in method.statements:
        code = stmt.code_text
        if _AC001_SAFE_RE.search(code):
            guarded = True
            continue
        if stmt.kind != "stmt" or guarded:
            continue
        if _AC001_STRING_RE.search(code):
            continue
        if not _ASSET_RE.search(code) or not _AC001_ARITH_RE.search(code):
            continue
        if "=" not in code:
            continue
        msg = f"[{rule.rule_id}] 资产变量算术运算缺少溢出校验 ({method.name})"
        out.append(_build_finding(rule, rel_path, method, stmt, msg))
        return


_HANDLER_ANNOTS = frozenset({
    "PacketHandler", "RequestMapping", "PostMapping", "GetMapping",
    "PutMapping", "DeleteMapping", "PatchMapping", "Handler",
    "RpcMethod", "CommandHandler", "MessageHandler",
})
_HANDLER_NAME_RE = re.compile(
    r"^(?:handle|onPacket|onRequest|processPacket|dispatch|executeCommand|receive)[A-Z]"
)
_HANDLER_PARAM_TYPE_RE = re.compile(r"\b(?:Packet|Request|Command|RpcMessage|ClientMessage)\b")
_AUTH_GUARD_RE = re.compile(
    r"\b(?:isAuthenticated|hasPermission|hasRole|checkAuth|requireAuth|"
    r"verifySession|isAdmin|isLoggedIn|isAlive|isDead|getPhase|getState|"
    r"validateSession|authorize|checkState|checkAlive|requireState|"
    r"requireAlive|hasAuthority|canExecute|verifyToken|authenticate)\b"
    r"|\bsession\s*==\s*null\b|\bsession\s*!=\s*null\b"
)
_STATE_MUTATION_RE = re.compile(
    r"\b(?:setGold|addGold|grant[A-Z]\w*|give[A-Z]\w*|deduct[A-Z]\w*|"
    r"transfer[A-Z]\w*|teleport[A-Z]\w*|equip[A-Z]\w*|upgrade[A-Z]\w*|"
    r"delete[A-Z]\w*|save[A-Z]\w*|update[A-Z]\w*|remove[A-Z]\w*|"
    r"modify[A-Z]\w*|setBalance|setHp|setPosition|setAdmin|ban[A-Z]\w*|"
    r"kick[A-Z]\w*|award[A-Z]\w*|credit[A-Z]\w*|debit[A-Z]\w*|"
    r"inventory\s*\.\s*(?:add|remove)|balance\s*[+\-]?=|gold\s*[+\-]?=)\b"
)


def _is_route_handler(method: MethodIR) -> bool:
    if any(ann in _HANDLER_ANNOTS for ann in method.annotations):
        return True
    if _HANDLER_NAME_RE.search(method.name):
        return True
    has_req_param = any(_HANDLER_PARAM_TYPE_RE.search(p.type_name) for p in method.params)
    return has_req_param and "public" in method.modifiers


def _check_ac002(
    method: MethodIR,
    rel_path: str,
    rule: RuleMeta,
    out: list[Finding],
) -> None:
    if not _is_route_handler(method):
        return
    guarded = False
    for stmt in method.statements:
        code = stmt.code_text
        if _AUTH_GUARD_RE.search(code):
            guarded = True
            continue
        if stmt.kind == "stmt" and not guarded and _STATE_MUTATION_RE.search(code):
            msg = f"[{rule.rule_id}] 路由/封包处理器在修改核心状态前缺少鉴权或状态守卫 ({method.name})"
            out.append(_build_finding(rule, rel_path, method, stmt, msg))
            return


_CLIENT_COMBAT_READ_RE = re.compile(
    r"\b(?:req|request|packet|dto|payload|client|msg|cmd)\s*\.\s*"
    r"(?:get(?:Damage|Dmg|Crit|Critical|CritRate|CritMultiplier|Cooldown|Cd|"
    r"SkillCooldown|Timestamp|ClientTime|AttackPower|HitDamage|BurstDamage)\s*\(|"
    r"isCrit(?:ical)?\s*\(|"
    r"(?:damage|dmg|crit|critical|cooldown|cd|timestamp|clientTime|attackPower)\b)",
    re.IGNORECASE,
)
_CLIENT_PARAM_RE = re.compile(
    r"^(?:client|req|packet)(?:Damage|Dmg|Crit|Cooldown|Cd|Timestamp|Time)$",
    re.IGNORECASE,
)
_COMBAT_SINK_RE = re.compile(
    r"\b(?:applyDamage|takeDamage|reduceHp|setHp|dealDamage|setCooldown|"
    r"canCast|castSkill|settleCombat|onHit|recordCast|consumeCooldown)\b"
    r"|\b(?:hp|health|lastCastTime|nextCastTime|cooldownEnd)\s*[+\-]?="
)
_SERVER_AUTH_RECALC_RE = re.compile(
    r"\b(?:Math\s*\.\s*(?:min|max)|clamp|recalculate|computeServer|"
    r"calculateServer|serverDamage|calculateDamage|verifyCooldown|"
    r"validateDamage|validateTimestamp|System\s*\.\s*(?:currentTimeMillis|nanoTime)|"
    r"Instant\s*\.\s*now|Clock\s*\.\s*)\b"
)
_ASSIGN_LHS_RE = re.compile(r"(?:^|\b(?:final|int|long|float|double|boolean|var)\s+)([A-Za-z_]\w*)\s*=")


def _check_ac003(
    method: MethodIR,
    rel_path: str,
    rule: RuleMeta,
    out: list[Finding],
) -> None:
    tainted: set[str] = {p.name for p in method.params if _CLIENT_PARAM_RE.match(p.name)}
    sanitized = False
    for stmt in method.statements:
        code = stmt.code_text
        if _SERVER_AUTH_RECALC_RE.search(code):
            sanitized = True
        has_direct_read = bool(_CLIENT_COMBAT_READ_RE.search(code))
        if has_direct_read:
            lhs = _ASSIGN_LHS_RE.search(code)
            if lhs:
                tainted.add(lhs.group(1))
        if sanitized or stmt.kind != "stmt" or not _COMBAT_SINK_RE.search(code):
            continue
        uses_tainted = has_direct_read or any(
            re.search(rf"\b{re.escape(var)}\b", code) for var in tainted
        )
        if uses_tainted:
            msg = f"[{rule.rule_id}] 盲信客户端战斗参数用于结算或放行 ({method.name})"
            out.append(_build_finding(rule, rel_path, method, stmt, msg))
            return


_SQL_LITERAL_RE = re.compile(
    r'(?:"|""")[^"]*\b(?:SELECT|INSERT\s+INTO|UPDATE\s+\w+\s+SET|DELETE\s+FROM|MERGE\s+INTO)\b',
    re.IGNORECASE,
)
_SQL_DYNAMIC_PLUS_RE = re.compile(
    r'(?:"\s*\+\s*(?!")[A-Za-z_(])|(?:\b[A-Za-z_]\w*\s*\+\s*")'
)
_SQL_FORMAT_RE = re.compile(r"\bString\s*\.\s*format\s*\(")
_SB_DECL_RE = re.compile(r"\bString(?:Builder|Buffer)\s+([A-Za-z_]\w*)\b")
_SB_APPEND_VAR_RE = re.compile(r"\.\s*append\s*\(\s*(?![\"'])[A-Za-z_]\w*")


def _check_ac004(
    method: MethodIR,
    rel_path: str,
    rule: RuleMeta,
    out: list[Finding],
) -> None:
    sql_builders: set[str] = set()
    for stmt in method.statements:
        raw = stmt.raw_code_text
        sb_match = _SB_DECL_RE.search(raw)
        if sb_match and _SQL_LITERAL_RE.search(raw):
            sql_builders.add(sb_match.group(1))
        has_sql = bool(_SQL_LITERAL_RE.search(raw))
        if has_sql and (_SQL_DYNAMIC_PLUS_RE.search(raw) or _SQL_FORMAT_RE.search(raw)):
            msg = f"[{rule.rule_id}] 检测到非参数化 SQL 字符串拼接 ({method.name})"
            out.append(_build_finding(rule, rel_path, method, stmt, msg))
            return
        if _check_sb_sql_append(raw, sql_builders):
            msg = f"[{rule.rule_id}] 检测到 StringBuilder 动态拼接 SQL 变量 ({method.name})"
            out.append(_build_finding(rule, rel_path, method, stmt, msg))
            return


def _check_sb_sql_append(raw: str, sql_builders: set[str]) -> bool:
    for var in sql_builders:
        if re.search(rf"\b{re.escape(var)}\s*\.\s*append\s*\(", raw):
            if _SB_APPEND_VAR_RE.search(raw):
                return True
    return False


_FLOAT_TYPE_RE = re.compile(r"\b(?:float|double|Float|Double)\b")
_FLOAT_PARAM_NAME_RE = re.compile(
    r"^(?:pos\w*|position\w*|speed\w*|velocity\w*|rate\w*|multiplier\w*|mult\w*|"
    r"discount\w*|damage\w*|scale\w*|ratio\w*|price\w*|coord\w*|factor\w*|"
    r"coef\w*|weight\w*|boost\w*|distance\w*|radius\w*|angle\w*|x|y|z|dx|dy|dz|vx|vy|vz)$",
    re.IGNORECASE,
)
_FLOAT_GUARD_RE = re.compile(
    r"\b(?:Float|Double)\s*\.\s*(?:isNaN|isFinite|isInfinite)\b"
    r"|\b(?:isValidFloat|isValidDouble|requireFinite)\b"
)
_FLOAT_USE_RE = re.compile(r"(?:<=|>=|<|>|=|\*|\+|/)")


def _find_unguarded_float_var(code: str, targets: list[str], guarded: set[str]) -> str | None:
    if not _FLOAT_USE_RE.search(code):
        return None
    for var in targets:
        if var not in guarded and re.search(rf"\b{re.escape(var)}\b", code):
            return var
    return None


def _check_ac005(
    method: MethodIR,
    rel_path: str,
    rule: RuleMeta,
    out: list[Finding],
) -> None:
    targets = [
        p.name
        for p in method.params
        if _FLOAT_TYPE_RE.search(p.type_name) and _FLOAT_PARAM_NAME_RE.match(p.name)
    ]
    if not targets:
        return
    guarded_vars: set[str] = set()
    for stmt in method.statements:
        code = stmt.code_text
        if _FLOAT_GUARD_RE.search(code):
            guarded_vars.update(v for v in targets if re.search(rf"\b{re.escape(v)}\b", code))
            continue
        hit_var = _find_unguarded_float_var(code, targets, guarded_vars)
        if hit_var is not None:
            msg = f"[{rule.rule_id}] 外部浮点参数 '{hit_var}' 使用前缺少 NaN/Inf 有限性校验 ({method.name})"
            out.append(_build_finding(rule, rel_path, method, stmt, msg))
            return


_DEDUCT_METHOD_RE = re.compile(
    r"(?:buy|purchase|consume|deduct|spend|withdraw|useItem|removeItem|"
    r"sell|craft|exchange|trade|pay|charge|transfer|shop|debit|redeem)",
    re.IGNORECASE,
)
_INT_TYPE_RE = re.compile(r"\b(?:int|long|short|Integer|Long|Short)\b")
_QTY_PARAM_RE = re.compile(
    r"^(?:count|qty|quantity|amount|num|units|stacks|delta|"
    r"itemCount|buyCount|useCount|deductAmount|purchaseCount)$",
    re.IGNORECASE,
)
_DEDUCT_OP_RE = re.compile(
    r"(?:-=|\*|\b(?:deduct|subtract|remove|spend|consume|withdraw|debit|charge|pay)\b)"
)


def _has_positive_guard(code: str, var: str) -> bool:
    v = re.escape(var)
    patterns = (
        rf"\b{v}\s*<=\s*0\b",
        rf"\b{v}\s*<\s*1\b",
        rf"\b0\s*>=\s*{v}\b",
        rf"\b1\s*>\s*{v}\b",
        rf"\b{v}\s*>\s*0\b",
        rf"\b{v}\s*>=\s*1\b",
        rf"\b(?:requirePositive|validatePositive|checkPositive)\s*\(\s*{v}\b",
        rf"\bMath\s*\.\s*max\s*\(\s*1\s*,\s*{v}\b",
    )
    return any(re.search(pat, code) for pat in patterns)


def _check_ac006(
    method: MethodIR,
    rel_path: str,
    rule: RuleMeta,
    out: list[Finding],
) -> None:
    if not _DEDUCT_METHOD_RE.search(method.name):
        return
    qty_params = [
        p.name
        for p in method.params
        if _INT_TYPE_RE.search(p.type_name) and _QTY_PARAM_RE.match(p.name)
    ]
    if not qty_params:
        return
    guarded: set[str] = set()
    for stmt in method.statements:
        code = stmt.code_text
        for var in qty_params:
            if _has_positive_guard(code, var):
                guarded.add(var)
        if stmt.kind != "stmt":
            continue
        for var in qty_params:
            if var in guarded:
                continue
            if re.search(rf"\b{re.escape(var)}\b", code) and _DEDUCT_OP_RE.search(code):
                msg = f"[{rule.rule_id}] 扣费/消费数量参数 '{var}' 缺少 <= 0 正数守卫 ({method.name})"
                out.append(_build_finding(rule, rel_path, method, stmt, msg))
                return


_CHECKERS = (
    ("AC-001", _check_ac001),
    ("AC-002", _check_ac002),
    ("AC-003", _check_ac003),
    ("AC-004", _check_ac004),
    ("AC-005", _check_ac005),
    ("AC-006", _check_ac006),
)

from l109_prefilter import RULE_PREFILTER_TRIGGERS, match_candidate_rule_ids


def match_candidate_rules(source: str, rules: dict[str, RuleMeta]) -> set[str]:
    """Return enabled rule IDs whose necessary source-level triggers match."""
    enabled_ids = {rule_id for rule_id, rule in rules.items() if rule.enabled}
    return match_candidate_rule_ids(source, enabled_ids)


def evaluate_file_ir(
    file_ir: FileIR,
    rules: dict[str, RuleMeta],
    candidate_rule_ids: set[str] | frozenset[str] | None = None,
) -> list[Finding]:
    active_checkers = [
        (rule_id, checker, rules[rule_id])
        for rule_id, checker in _CHECKERS
        if rule_id in rules
        and rules[rule_id].enabled
        and (candidate_rule_ids is None or rule_id in candidate_rule_ids)
    ]
    if not active_checkers:
        return []
    findings: list[Finding] = []
    for method in file_ir.methods:
        for _, checker, rule in active_checkers:
            checker(method, file_ir.path, rule, findings)
    findings.sort(key=lambda f: (f.path, f.line, f.column, f.rule_id))
    return findings
