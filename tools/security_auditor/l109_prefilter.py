# 【模块职责】为 L109 AC-001 至 AC-006 提供“必要不充分”保守级源码关键词预过滤。
# 【上游入口与下游输出】由 l109_rules_engine 导出并供 l109_java_anticheat_lint 在词法化前调用；返回命中候选规则集。
# 【线程模型与不变量】所有触发词元组与正则只读不可变，纯函数无副作用，严禁漏报任何可被规则命中的源码。
# 【安全修改指南】扩展规则触发条件时必须严格满足必要条件；修改后运行 l109_test_java_anticheat_lint.py 验证零漏报。
"""Conservative necessary-condition prefilters for L109 AC-001..AC-006 rules."""

from __future__ import annotations

import re
from typing import Callable

_AC001_ASSET_KW = (
    "gold", "diam", "balance", "currency", "coin", "credit", "gem", "exp",
    "stock", "inventory", "money", "fund", "silver", "cash", "zen", "ticket",
    "token", "point", "reward", "wallet", "deposit", "totalcost", "totalprice",
)
_AC002_HANDLER_KW = (
    "Handler", "Mapping", "RpcMethod", "Packet", "Request", "Command",
    "RpcMessage", "ClientMessage", "handle", "dispatch", "receive",
)
_AC002_MUTATION_KW = (
    "setGold", "addGold", "grant", "give", "deduct", "transfer", "teleport",
    "equip", "upgrade", "delete", "save", "update", "remove", "modify",
    "setBalance", "setHp", "setPosition", "setAdmin", "ban", "kick", "award",
    "credit", "debit", "inventory", "balance", "gold",
)
_AC003_SINK_KW = (
    "applyDamage", "takeDamage", "reduceHp", "setHp", "dealDamage",
    "setCooldown", "canCast", "castSkill", "settleCombat", "onHit",
    "recordCast", "consumeCooldown", "hp", "health", "lastCastTime",
    "nextCastTime", "cooldownEnd",
)
_AC003_SOURCE_KW = ("req", "packet", "dto", "payload", "client", "msg", "cmd")
_AC003_FIELD_KW = ("damage", "dmg", "crit", "cooldown", "cd", "time", "attackpower")
_AC004_SQL_KW = ("select", "insert", "update", "delete", "merge")
_AC004_SQL_TRIGGER_RE = re.compile(
    r"\b(?:SELECT|INSERT\s+INTO|UPDATE\s+\w+\s+SET|DELETE\s+FROM|MERGE\s+INTO)\b",
    re.IGNORECASE,
)
_AC005_TYPE_KW = ("float", "double", "Float", "Double")
_AC006_INT_KW = ("int", "long", "short", "Integer", "Long", "Short")
_AC006_METHOD_KW = (
    "buy", "purchase", "consume", "deduct", "spend", "withdraw", "useitem",
    "removeitem", "sell", "craft", "exchange", "trade", "pay", "charge",
    "transfer", "shop", "debit", "redeem",
)
_AC006_QTY_KW = ("count", "qty", "quantity", "amount", "num", "units", "stacks", "delta")
_AC006_OP_KW = (
    "-=", "*", "deduct", "subtract", "remove", "spend", "consume",
    "withdraw", "debit", "charge", "pay",
)


def _prefilter_ac001(source: str, lower: str) -> bool:
    return "=" in source and ("+" in source or "*" in source) and any(k in lower for k in _AC001_ASSET_KW)


def _prefilter_ac002(source: str, _lower: str) -> bool:
    return any(k in source for k in _AC002_HANDLER_KW) and any(k in source for k in _AC002_MUTATION_KW)


def _prefilter_ac003(source: str, lower: str) -> bool:
    return (
        any(k in source for k in _AC003_SINK_KW)
        and any(k in lower for k in _AC003_SOURCE_KW)
        and any(k in lower for k in _AC003_FIELD_KW)
    )


def _prefilter_ac004(source: str, lower: str) -> bool:
    return (
        '"' in source
        and ("+" in source or "format" in source or "append" in source)
        and any(k in lower for k in _AC004_SQL_KW)
        and bool(_AC004_SQL_TRIGGER_RE.search(source))
    )


def _prefilter_ac005(source: str, _lower: str) -> bool:
    return any(k in source for k in _AC005_TYPE_KW)


def _prefilter_ac006(source: str, lower: str) -> bool:
    return (
        any(k in source for k in _AC006_INT_KW)
        and any(k in lower for k in _AC006_METHOD_KW)
        and any(k in lower for k in _AC006_QTY_KW)
        and any(k in source for k in _AC006_OP_KW)
    )


RULE_PREFILTER_TRIGGERS: dict[str, Callable[[str, str], bool]] = {
    "AC-001": _prefilter_ac001,
    "AC-002": _prefilter_ac002,
    "AC-003": _prefilter_ac003,
    "AC-004": _prefilter_ac004,
    "AC-005": _prefilter_ac005,
    "AC-006": _prefilter_ac006,
}


def match_candidate_rule_ids(source: str, enabled_rule_ids: set[str] | frozenset[str]) -> set[str]:
    """Return subset of enabled rule IDs whose necessary source-level triggers match."""
    lower = source.lower()
    candidates: set[str] = set()
    for rule_id in enabled_rule_ids:
        predicate = RULE_PREFILTER_TRIGGERS.get(rule_id)
        if predicate is None or predicate(source, lower):
            candidates.add(rule_id)
    return candidates
