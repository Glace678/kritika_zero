#!/usr/bin/env python3
# 【模块职责】实现原版、Java Zenith 与 Lua Zenith 三路径伤害参考计算器与数值表只读解析。
# 【上游入口与下游输出】由 l115_formula_parity_gate 调用；输入角色/攻击参数返回精确伤害与中间分量。
# 【线程模型与不变量】纯函数无可变共享状态；无 Lua 5.1 时自动回退忠实 Python 镜像，不修改任何存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】改动公式须与 DamageFormulaEngine/ZenithImpact 源码逐行核对并跑回归。
"""Three-path damage formula evaluators (Vanilla, Java Zenith, Lua Zenith)."""

from __future__ import annotations

from dataclasses import dataclass, field
import math
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from typing import Any

MAX_ATTRIBUTE_DELTA = 1_000_000.0
MAX_ATTRIBUTE_BONUS_MULTIPLIER = 100.0
MIN_DAMAGE_PLUS_RATE = -0.99

SCALAR_RE = re.compile(
    r"^\s*([A-Za-z_0-9]+)(?:\[(\d+)\])?\s*=\s*([-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?)\s*;",
    re.MULTILINE,
)
FALLBACK_REQUIRED: dict[str, float] = {
    "RequiredArmorList/1": 5.0, "RequiredArmorList/60": 15000.0, "RequiredArmorList/70": 35000.0,
    "RequiredCriticalRatingList/1": 1000.0, "RequiredCriticalRatingList/60": 2003.0,
    "RequiredCriticalRatingList/70": 2173.0, "RequiredEvadeCriticalRatingList/1": 1000.0,
    "RequiredEvadeCriticalRatingList/60": 2003.0, "RequiredEvadeCriticalRatingList/70": 2173.0,
    "Armor_BaseProbability": 0.5, "Armor_DeltaPerValueDiff": 0.5, "Armor_Min": 0.0, "Armor_Max": 0.95,
    "CriticalRating_BaseProbability": 1.0, "CriticalRating_DeltaPerValueDiff": 1.0,
    "CriticalRating_Min": 0.0, "CriticalRating_Max": 6.0, "EvadeCriticalRating_BaseProbability": 1.0,
    "EvadeCriticalRating_DeltaPerValueDiff": 1.0, "EvadeCriticalRating_Min": 0.0,
    "EvadeCriticalRating_Max": 1.0,
}
LUA_SRC_MAP = (
    ("attack", "AttackPower", 0.0), ("physical", "PhysicalAttackPower", 0.0),
    ("magical", "MagicAttackPower", 0.0), ("gain", "DamagePlusRate", 0.0),
    ("tier", "TierAttackPower", 0.0), ("tierRate", "TierAdjustmentRate", 1.0),
    ("fixed", "DamagePlus", 0.0), ("penetration", "PenetrationRating", 0.0),
    ("critical", "CriticalRating", 0.0), ("criticalBonus", "CriticalBonusRate", 0.0),
    ("criticalDamage", "CriticalDamageRate", 1.5),
    ("monsterCritical", "CriticalDamageRatePlusToMonster", 0.0),
)


def clamp(value: float, low: float, high: float) -> float:
    return max(low, min(high, value))


def finite(value: float, label: str = "value") -> float:
    if not math.isfinite(value):
        raise ValueError(f"Non-finite {label}: {value!r}")
    return float(value)


def relative_error(observed: float, reference: float) -> float:
    if observed == reference:
        return 0.0
    return 1.0 if reference == 0.0 else abs(observed - reference) / abs(reference)


@dataclass(frozen=True)
class ActorSpec:
    level: int
    player: bool
    rank: str
    stats: dict[str, float] = field(default_factory=dict)

    def get(self, key: str, default: float = 0.0) -> float:
        return finite(self.stats.get(key, default), key)


@dataclass(frozen=True)
class AttackSpec:
    power_rate: float = 1.0
    back_attack: bool = False
    guard: bool = False
    elemental: str = ""
    physical: str = ""
    super_armor: bool = False
    counter: bool = False
    reduce: bool = False
    posture_broken: bool = False
    runtime_airborne: bool = False


@dataclass(frozen=True)
class BalanceProfile:
    active: bool

    def armor_reduction(self, level: int, armor: float, basis: float, native_red: float) -> float:
        if not self.active or level < 15:
            return native_red
        safe = max(0.0, armor)
        denom = safe + 1.25 * max(1.0, basis)
        return min(0.85, safe / denom) if denom > 0.0 else native_red

    def effective_critical_rate(self, raw_rate: float) -> float:
        clamped = clamp(raw_rate, 1.0, 25.0) if math.isfinite(raw_rate) else 1.0
        if not self.active:
            return clamped
        return min(2.8, min(clamped, 2.2) + 0.25 * max(0.0, clamped - 2.2))

    def effective_back_attack_rate(self, raw_rate: float) -> float:
        if not math.isfinite(raw_rate):
            return 1.0
        return clamp(raw_rate, 1.0, 1.75) if self.active else raw_rate


VANILLA_PROFILE = BalanceProfile(active=False)


class FormulaTables:
    """Read-only RequiredValueTable parser mirroring FormulaTables.java."""

    def __init__(self, required: dict[str, float]):
        self._required = dict(required)

    @classmethod
    def load(cls, resource_root: Path | None = None) -> "FormulaTables":
        path = resource_root / "Common/Script/Formula/RequiredValueTable.lua" if resource_root else None
        if path is None or not path.is_file():
            return cls(FALLBACK_REQUIRED)
        text = path.read_bytes().decode("latin1")
        return cls({f"{n}/{i}" if i else n: float(v) for n, i, v in SCALAR_RE.findall(text)})

    def armor_basis(self, level: int) -> float:
        return finite(self._required[f"RequiredArmorList/{level}"], f"RequiredArmorList/{level}")

    def lua_rating_scale(self, kind: str, opposing_level: int) -> dict[str, float]:
        r = self._required
        return {
            "required": r[f"Required{kind}List/{opposing_level}"], "base": r[f"{kind}_BaseProbability"],
            "slope": r[f"{kind}_DeltaPerValueDiff"], "lower": r[f"{kind}_Min"], "upper": r[f"{kind}_Max"],
        }

    def rating(self, kind: str, value: float, opposing_level: int) -> float:
        s = self.lua_rating_scale(kind, opposing_level)
        if s["required"] <= 0.0:
            raise ValueError(f"Invalid threshold for {kind}/{opposing_level}")
        return clamp(s["base"] + (value / s["required"] - 1.0) * s["slope"], s["lower"], s["upper"])


def _apply_vanilla_attributes(
    damage: float, actor: ActorSpec, target: ActorSpec, names: str, elemental: bool
) -> float:
    for attr in (names or "").strip().split():
        if attr.lower() == "none":
            continue
        if elemental:
            key = f"ElementalEnchant{attr}Level" if actor.player else "ElementalEnchantLevel"
            rate = clamp(actor.get("ElementalEnchantDamageBonus", 0.003), 0.0, 0.1)
        else:
            key, rate = f"PhysicalEnchant{attr}Level", 0.003
        enchant = 0.0 if (not elemental and target.player) else actor.get(key, 0.0)
        delta = enchant - target.get(f"Resist_{attr}", 0.0)
        if delta <= 0.0:
            continue
        if not math.isfinite(delta) or delta > MAX_ATTRIBUTE_DELTA:
            delta = MAX_ATTRIBUTE_DELTA
        bonus_multiplier = clamp(delta * rate, 0.0, MAX_ATTRIBUTE_BONUS_MULTIPLIER)
        damage = finite(damage + max(0.0, damage * bonus_multiplier), "damage")
    return damage


def evaluate_vanilla(
    tables: FormulaTables, actor: ActorSpec, target: ActorSpec, attack: AttackSpec,
    spread_draw: float = 1.0, critical_draw: float = 1.0, profile: BalanceProfile = VANILLA_PROFILE,
) -> dict[str, Any]:
    """Reference evaluator matching DamageFormulaEngine.java (zenith=false)."""
    power = actor.get("AttackPower", 0.0)
    if power <= 0.0:
        raise ValueError("Missing authoritative attack power")
    armor, basis = max(0.0, target.get("Armor", 0.0)), tables.armor_basis(actor.level)
    doom = actor.get("IsDoomDesert", 0.0) != 0.0 or target.get("IsDoomDesert", 0.0) != 0.0
    native_red = tables.rating("Armor", armor, actor.level)
    red = 1.0 - basis / (armor + basis) if doom else profile.armor_reduction(
        actor.level, armor, basis, native_red
    )
    min_f = clamp(
        0.7 + 0.0002 * actor.get("HitRating", 0.0) - actor.get("DamageFloatingRange", 0.0), 0.1, 0.95
    )
    tier = actor.get("TierAttackPower", 0.0) * actor.get("TierAdjustmentRate", 1.0)
    base = max(0.0, 1.0 - red) * attack.power_rate * max(0.0, power + tier)
    amt = max(0.0, base * min_f + (base - base * min_f) * spread_draw)
    amt = _apply_vanilla_attributes(amt, actor, target, attack.elemental, True)
    amt = _apply_vanilla_attributes(amt, actor, target, attack.physical, False)
    amt, crit_rate = _adjust_vanilla_player(actor, target, attack, amt)
    return _finish_vanilla(tables, actor, target, attack, amt, crit_rate, critical_draw, profile)


def _adjust_vanilla_player(
    actor: ActorSpec, target: ActorSpec, attack: AttackSpec, amount: float
) -> tuple[float, float]:
    amount *= max(0.0, 1.0 + actor.get("DamagePlusRate", 0.0))
    minus_rate = target.get("DamageMinusRate", 0.0)
    if minus_rate > 1e-10:
        amount *= max(0.0, 1.0 - minus_rate)
    suffix = "SuperiorMonster" if target.rank in {"ELITE", "NAMED", "CHAMPION"} else ""
    if not suffix and target.rank == "BOSS":
        suffix = "BossMonster"
    if suffix:
        amount = amount * max(0.0, 1.0 + actor.get(f"DamagePlusRateTo{suffix}", 0.0)) + actor.get(
            f"DamagePlusTo{suffix}", 0.0
        )
    amount = max(0.0, amount + int(actor.get("DamagePlus", 0.0)))
    if attack.super_armor:
        amount *= max(0.0, 1.0 + actor.get("DamagePlusRateToSuperArmor", 0.0))
    if attack.counter:
        amount *= max(0.0, 1.0 + actor.get("DamagePlusRateForCounter", 0.0))
    if target.get("PlayerRageModeValue", 0.0) > 0.0:
        amount *= target.get("PlayerRageModeValue", 0.0)
    rank_crit = actor.get(f"CriticalDamageRatePlusTo{suffix}", 0.0) if suffix else 0.0
    base_crit = actor.get("CriticalDamageRate", 1.5) + actor.get("CriticalDamageRatePlusToMonster", 0.0)
    return amount, base_crit + rank_crit


def _finish_vanilla(
    tables: FormulaTables, actor: ActorSpec, target: ActorSpec, attack: AttackSpec,
    amount: float, crit_rate: float, critical_draw: float, profile: BalanceProfile,
) -> dict[str, Any]:
    cr = tables.rating("CriticalRating", int(actor.get("CriticalRating", 0.0)), target.level)
    ev = tables.rating("EvadeCriticalRating", int(target.get("EvadeCriticalRating", 0.0)), actor.level)
    chance = clamp(cr - ev + actor.get("CriticalBonusRate", 0.0), 0.0, 1.0)
    critical = critical_draw < chance
    crit_extra = (profile.effective_critical_rate(crit_rate) - 1.0) if critical else 0.0
    back_r = profile.effective_back_attack_rate(actor.get("BackAtkDmgRate", 1.5))
    back_extra = (back_r - 1.0) if attack.back_attack else 0.0
    reduce_f = 0.1 if attack.reduce else 1.0
    guard_f = 0.01 if attack.guard else 1.0
    result = max(1.0, amount * (1.0 + crit_extra + back_extra) * reduce_f) * guard_f
    return {"amount": max(1, math.floor(result)), "pre_floor": result, "critical": critical, "chance": chance}


def zenith_power(actor: ActorSpec) -> float:
    """Reference evaluator matching ZenithImpact.safeZenithPower (PR #802/#822)."""
    base = actor.get("AttackPower", 0.0)
    phys, mag = actor.get("PhysicalAttackPower", 0.0), actor.get("MagicAttackPower", 0.0)
    if phys > 0.0 and mag > 0.0:
        base = max(phys, mag) + 0.15 * min(phys, mag)
    rate = actor.get("DamagePlusRate", 0.0)
    tier = actor.get("TierAttackPower", 0.0) * actor.get("TierAdjustmentRate", 1.0)
    plus = actor.get("DamagePlus", 0.0)
    effective = base * (1.0 + rate) + tier + plus
    if not math.isfinite(base) or base <= 0.0:
        if not math.isfinite(effective) or effective <= 0.0:
            raise ValueError("Zenith effective attack power must be positive")
        return effective
    if math.isfinite(effective) and effective > 0.0:
        return effective
    if math.isnan(effective) or effective == float("inf"):
        raise ValueError("Zenith effective attack power must be positive")
    clamped_rate = max(MIN_DAMAGE_PLUS_RATE, rate)
    adjusted = base * (1.0 + clamped_rate) + tier + plus
    if math.isfinite(adjusted) and adjusted > 0.0:
        return adjusted
    if math.isnan(adjusted) or adjusted == float("inf"):
        raise ValueError("Zenith effective attack power must be positive")
    return max(sys.float_info.min, base * (1.0 + MIN_DAMAGE_PLUS_RATE))


def _zenith_element_scale(actor: ActorSpec, target: ActorSpec, names: str) -> float:
    deltas = [
        actor.get(f"ElementalEnchant{k}Level", 0.0) - target.get(f"Resist_{k}", 0.0)
        for k in (names or "").strip().split() if k.lower() != "none"
    ]
    if not deltas:
        return 1.0
    best = max(deltas)
    return 240.0 / (240.0 - best) if best < 0.0 else 1.0 + best / (240.0 + 0.45 * best)


def _zenith_common_factors(
    tables: FormulaTables, actor: ActorSpec, target: ActorSpec, attack: AttackSpec, critical_draw: float
) -> dict[str, Any]:
    level = float(actor.level)
    half = 450.0 + 38.0 * level + 1.45 * level * level
    basis, pen = tables.armor_basis(actor.level), max(0.0, actor.get("PenetrationRating", 0.0))
    defense = half / (half + max(0.0, target.get("Armor", 0.0)) * (basis / (basis + pen)))
    cr = tables.rating("CriticalRating", actor.get("CriticalRating", 0.0), target.level)
    ev = tables.rating("EvadeCriticalRating", target.get("EvadeCriticalRating", 0.0), actor.level)
    raw = max(0.0, cr - ev + actor.get("CriticalBonusRate", 0.0))
    chance = raw
    if raw > 0.65:
        chance = min(0.65 + 0.25 * math.tanh((raw - 0.65) / 0.30), math.nextafter(0.90, 0.0))
    bonus = actor.get("CriticalDamageRate", 1.5) - 1.5 + actor.get("CriticalDamageRatePlusToMonster", 0.0)
    total = max(0.0, bonus + 1.5 * (raw - chance))
    crit_limit = min(1.50 + 1.15 * (total / (total + 1.40)), math.nextafter(2.65, 0.0))
    critical = critical_draw < chance
    return {
        "power": zenith_power(actor), "skill": attack.power_rate, "defense": defense,
        "critical_scale": crit_limit if critical else 1.0,
        "element": _zenith_element_scale(actor, target, attack.elemental),
        "chance": chance, "critical_limit": crit_limit, "critical": critical,
    }


def _zenith_core(
    factors: dict[str, Any], attack: AttackSpec, airborne: bool, minus_rate: float
) -> tuple[float, float]:
    tactical = 1.0 + sum(
        b for f, b in (
            (attack.back_attack, 0.14), (attack.counter, 0.18),
            (airborne, 0.10), (attack.posture_broken, 0.40),
        ) if f
    )
    val = (
        factors["power"] * factors["skill"] * factors["defense"]
        * factors["critical_scale"] * factors["element"] * tactical
    )
    if minus_rate > 1e-10:
        val *= max(0.0, 1.0 - minus_rate)
    if attack.reduce:
        val *= 0.1
    if attack.guard:
        val *= 0.01
    return tactical, val


def evaluate_java_zenith(
    tables: FormulaTables, actor: ActorSpec, target: ActorSpec, attack: AttackSpec, critical_draw: float = 1.0
) -> dict[str, Any]:
    """Reference evaluator matching ZenithImpact.java:L71-L142."""
    factors = _zenith_common_factors(tables, actor, target, attack, critical_draw)
    tactical, val = _zenith_core(
        factors, attack, target.get("Airborne", 0.0) > 0.0, target.get("DamageMinusRate", 0.0)
    )
    return {**factors, "tactical": tactical, "pre_floor": val, "amount": max(1, math.floor(val))}


def detect_lua51_binary(explicit_path: Path | None = None) -> str | None:
    for candidate in ([str(explicit_path)] if explicit_path else ["lua5.1", "lua", "luajit"]):
        resolved = shutil.which(candidate)
        if not resolved:
            continue
        probe = subprocess.run([resolved, "-e", "print(_VERSION)"], capture_output=True, text=True, check=False)
        if probe.returncode == 0 and "Lua 5.1" in probe.stdout:
            return resolved
    return None


def evaluate_lua_zenith(
    tables: FormulaTables, actor: ActorSpec, target: ActorSpec, attack: AttackSpec,
    critical_draw: float = 1.0, lua_binary: str | None = None, lua_script: Path | None = None,
) -> dict[str, Any]:
    """Evaluate ZenithImpact.lua via Lua 5.1 if installed, else faithful Python mirror."""
    if lua_binary and lua_script and lua_script.is_file():
        return _run_real_lua_zenith(tables, actor, target, attack, critical_draw, lua_binary, lua_script)
    factors = _zenith_common_factors(tables, actor, target, attack, critical_draw)
    air = attack.runtime_airborne or target.get("Airborne", 0.0) > 0.0
    tactical, val = _zenith_core(factors, attack, air, 0.0)
    return {
        **factors, "tactical": tactical, "pre_floor": val,
        "amount": math.floor(val), "backend": "python_mirror",
    }


def _lua_table(obj: Any) -> str:
    if isinstance(obj, bool):
        return "true" if obj else "false"
    if isinstance(obj, dict):
        return "{" + ",".join(f"{k}={_lua_table(v)}" for k, v in obj.items()) + "}"
    if isinstance(obj, list):
        return "{" + ",".join(_lua_table(x) for x in obj) + "}"
    return repr(obj)


def _run_real_lua_zenith(
    tables: FormulaTables, actor: ActorSpec, target: ActorSpec, attack: AttackSpec,
    critical_draw: float, lua_binary: str, lua_script: Path,
) -> dict[str, Any]:
    elems = [
        {"attack": actor.get(f"ElementalEnchant{k}Level", 0.0), "resistance": target.get(f"Resist_{k}", 0.0)}
        for k in (attack.elemental or "").strip().split() if k.lower() != "none"
    ]
    src = {"level": actor.level, **{lk: actor.get(sk, df) for lk, sk, df in LUA_SRC_MAP}}
    tgt = {"armor": target.get("Armor", 0.0), "evade": target.get("EvadeCriticalRating", 0.0)}
    atk = {
        "skill": attack.power_rate, "elements": elems, "back": attack.back_attack, "counter": attack.counter,
        "air": attack.runtime_airborne or target.get("Airborne", 0.0) > 0.0,
        "broken": attack.posture_broken, "reduce": attack.reduce, "guard": attack.guard,
    }
    tbl = {
        "armor": tables.armor_basis(actor.level),
        "critical": tables.lua_rating_scale("CriticalRating", target.level),
        "evade": tables.lua_rating_scale("EvadeCriticalRating", actor.level),
    }
    call = f"eval({_lua_table(src)},{_lua_table(tgt)},{_lua_table(atk)},{_lua_table(tbl)},{critical_draw!r})"
    driver = (
        f"local eval = dofile({str(lua_script)!r})\nlocal r = {call}\n"
        "print(string.format('%.17g\\t%.17g\\t%.17g\\t%.17g\\t%.17g\\t%.17g\\t%d\\t%d',"
        "r.power,r.defense,r.criticalScale,r.element,r.tactical,r.chance,r.critical and 1 or 0,r.amount))\n"
    )
    with tempfile.NamedTemporaryFile("w", suffix=".lua", delete=True, encoding="utf-8") as tmp:
        tmp.write(driver)
        tmp.flush()
        proc = subprocess.run([lua_binary, tmp.name], capture_output=True, text=True, check=True)
    c = proc.stdout.strip().split("\t")
    return {
        "power": float(c[0]), "defense": float(c[1]), "critical_scale": float(c[2]), "element": float(c[3]),
        "tactical": float(c[4]), "chance": float(c[5]), "critical": int(c[6]) == 1,
        "amount": int(c[7]), "backend": "lua5.1",
    }
