# 【模块职责】提供原版伤害、Zenith 六乘区、成长锚点与破韧状态机的纯只读标准库实现。
# 【上游入口与下游输出】由 l115_simulator 与测试调用；读取基线表或 Lua 常量，输出伤害与破韧结果。
# 【线程模型与不变量】公式函数无全局可变状态；ToughnessEngine 单实例推进时间；拒绝非有限值与负护甲下溢。
# 【安全修改指南】改动公式前须对照 DamageFormulaEngine/ZenithImpact/ToughnessEngine 并运行 test_l115_class_dps_matrix.py。

"""Read-only Python port of Kritika combat, growth, and toughness formulas."""

from __future__ import annotations

from dataclasses import dataclass, field
import math
from pathlib import Path
import re
import sys
from typing import Dict, Mapping, Optional, Tuple


MAX_ATTRIBUTE_DELTA = 1_000_000.0
MAX_ATTRIBUTE_BONUS_MULTIPLIER = 100.0
MIN_DAMAGE_PLUS_RATE = -0.99
MAX_ZENITH_LEVEL = 70
ZENITH_BANDS = (
    (1, 15, 85, 310, 1200, 4500),
    (16, 35, 350, 1280, 5000, 16500),
    (36, 55, 1400, 3950, 18000, 48000),
    (56, 65, 4200, 8200, 52000, 96000),
    (66, 70, 8800, 14500, 105000, 168000),
)
GLOBAL_ZERO_CD_LOCKOUT_MS = 150
NUM_RE = r"([-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?)"
SCALAR_RE = re.compile(r"^\s*(\w+)(?:\[(\d+)\])?\s*=\s*" + NUM_RE + r"\s*;")
NPC_RE = re.compile(
    r'^\s*NpcStatus\["(\w+)"\](?:\[(?:"(\w+)"|(\d+))\])?(?:\.(\w+))?\s*=\s*' + NUM_RE + r"\s*;"
)


def clamp(value: float, low: float, high: float) -> float:
    return max(low, min(high, value))


def require_finite(value: float, label: str) -> float:
    if not math.isfinite(value):
        raise ValueError(f"Non-finite value for {label}: {value}")
    return value


def java_round(value: float) -> int:
    return int(math.floor(value + 0.5))


def zenith_growth_at(level: int) -> Tuple[int, int]:
    """Exact port of ZenithGrowth.at(level) returning (attack, hp)."""
    if level < 1:
        raise ValueError("Zenith growth requires a positive level")
    bounded = min(level, MAX_ZENITH_LEVEL)
    for first, last, low_atk, high_atk, low_hp, high_hp in ZENITH_BANDS:
        if bounded <= last:
            progress = float(bounded - first) / float(last - first)
            atk_w = (progress + math.pow(progress, 1.68)) / 2.0
            hp_w = (progress + math.pow(progress, 1.75)) / 2.0
            return (
                java_round(low_atk + (high_atk - low_atk) * atk_w),
                java_round(low_hp + (high_hp - low_hp) * hp_w),
            )
    raise RuntimeError("Zenith growth missing last band")


def zenith_power(stats: Mapping[str, float]) -> float:
    """Port of ZenithImpact.safeZenithPower (PR #802/#822) preserving zenithPower for positive rates."""
    base = require_finite(float(stats.get("AttackPower", 0.0)), "AttackPower")
    physical = require_finite(float(stats.get("PhysicalAttackPower", 0.0)), "PhysicalAttackPower")
    magical = require_finite(float(stats.get("MagicAttackPower", 0.0)), "MagicAttackPower")
    if physical > 0.0 and magical > 0.0:
        base = max(physical, magical) + 0.15 * min(physical, magical)
    rate = require_finite(float(stats.get("DamagePlusRate", 0.0)), "DamagePlusRate")
    tier = (
        require_finite(float(stats.get("TierAttackPower", 0.0)), "TierAttackPower")
        * require_finite(float(stats.get("TierAdjustmentRate", 1.0)), "TierAdjustmentRate")
    )
    fixed = require_finite(float(stats.get("DamagePlus", 0.0)), "DamagePlus")
    effective = base * (1.0 + rate) + tier + fixed
    if base <= 0.0 or (math.isfinite(effective) and effective > 0.0):
        if not math.isfinite(effective) or effective <= 0.0:
            raise ValueError("Zenith effective attack power must be finite and positive")
        return effective
    if math.isnan(effective) or effective == float("inf"):
        raise ValueError("Zenith effective attack power must be finite and positive")
    adjusted = base * (1.0 + max(MIN_DAMAGE_PLUS_RATE, rate)) + tier + fixed
    if math.isfinite(adjusted) and adjusted > 0.0:
        return adjusted
    if math.isnan(adjusted) or adjusted == float("inf"):
        raise ValueError("Zenith effective attack power must be finite and positive")
    return max(sys.float_info.min, base * (1.0 + MIN_DAMAGE_PLUS_RATE))


@dataclass(frozen=True)
class FeedbackTuning:
    enabled: bool = True
    reset_ms: int = 1500
    immunity_ms: int = 1000
    publish_ms: int = 50
    crash: float = 2.0
    grab: float = 1.4
    ex: float = 2.5


@dataclass(frozen=True)
class BalanceProfile:
    active: bool = True
    armor_curve_min_level: int = 15
    armor_reduction_cap: float = 0.85
    armor_k_multiplier: float = 1.25
    crit_knee: float = 2.2
    crit_tail_slope: float = 0.25
    crit_hard_cap: float = 2.8
    back_attack_min: float = 1.0
    back_attack_max: float = 1.75
    toughness_vulnerable_multiplier: float = 1.15
    toughness_normal_hp_share: float = 0.45
    toughness_named_hp_share: float = 0.30
    toughness_boss_hp_share: float = 0.20
    feedback: FeedbackTuning = field(default_factory=FeedbackTuning)

    def armor_reduction(
        self, attacker_level: int, armor: float, armor_basis_k: float, native_reduction: float
    ) -> float:
        if not self.active or attacker_level < self.armor_curve_min_level:
            return native_reduction
        safe_armor = max(0.0, armor)
        denom = safe_armor + self.armor_k_multiplier * max(1.0, armor_basis_k)
        if not math.isfinite(denom) or denom <= 0.0:
            return native_reduction
        return min(self.armor_reduction_cap, safe_armor / denom)

    def effective_critical_rate(self, raw_rate: float) -> float:
        if not math.isfinite(raw_rate):
            return 1.0
        clamped = clamp(raw_rate, 1.0, 25.0)
        if not self.active:
            return clamped
        soft = min(clamped, self.crit_knee) + self.crit_tail_slope * max(0.0, clamped - self.crit_knee)
        return min(self.crit_hard_cap, soft)

    def effective_back_attack_rate(self, raw_rate: float) -> float:
        if not math.isfinite(raw_rate):
            return self.back_attack_min
        if not self.active:
            return raw_rate
        return clamp(raw_rate, self.back_attack_min, self.back_attack_max)


VANILLA_PROFILE = BalanceProfile(active=False)
PHASE4_PROFILE = BalanceProfile(active=True)


@dataclass(frozen=True)
class Actor:
    level: int
    player: bool
    rank: str
    stats: Mapping[str, float]

    def get(self, key: str, missing: float = 0.0) -> float:
        val = float(self.stats.get(key, missing))
        return require_finite(val, key)


@dataclass(frozen=True)
class Attack:
    power_rate: float
    back_attack: bool = False
    guard: bool = False
    elemental: str = ""
    physical: str = ""
    super_armor: bool = False
    counter: bool = False
    reduce: bool = False
    posture_broken: bool = False

    def __post_init__(self) -> None:
        if not math.isfinite(self.power_rate) or self.power_rate <= 0.0:
            raise ValueError(f"Invalid AttackPowerRate: {self.power_rate}")


@dataclass(frozen=True)
class DamageResult:
    amount: int
    critical: bool
    back_attack: bool
    critical_chance: float
    critical_multiplier: float
    expected_amount: float


class FormulaTables:
    """Read-only lookup for RequiredValueTable.lua and NpcStatus.lua."""

    def __init__(self, required: Mapping[str, float], npc: Optional[Mapping[str, float]] = None) -> None:
        self._required = dict(required)
        self._npc = dict(npc or {})

    @classmethod
    def from_baseline(cls, baseline: Mapping[str, object]) -> "FormulaTables":
        req_cfg = baseline["required_value_table"]
        required: Dict[str, float] = {}
        for kind, params in req_cfg["constants"].items():
            required[f"{kind}_BaseProbability"] = float(params["base"])
            required[f"{kind}_DeltaPerValueDiff"] = float(params["delta"])
            required[f"{kind}_Min"] = float(params["min"])
            required[f"{kind}_Max"] = float(params["max"])
        for lv_str, thresholds in req_cfg["levels"].items():
            for kind, val in thresholds.items():
                required[f"Required{kind}List/{lv_str}"] = float(val)
        return cls(required=required, npc={})

    @classmethod
    def from_resource_root(cls, resource_root: Path, fallback: "FormulaTables") -> "FormulaTables":
        req_file = resource_root / "Common" / "Script" / "Formula" / "RequiredValueTable.lua"
        npc_file = resource_root / "Common" / "Script" / "Formula" / "NpcStatus.lua"
        if not req_file.is_file():
            return fallback
        required: Dict[str, float] = {}
        for line in req_file.read_text(encoding="latin-1").splitlines():
            match = SCALAR_RE.match(line)
            if match:
                key = f"{match.group(1)}/{match.group(2)}" if match.group(2) else match.group(1)
                required[key] = float(match.group(3))
        npc: Dict[str, float] = {}
        if npc_file.is_file():
            for line in npc_file.read_text(encoding="latin-1").splitlines():
                match = NPC_RE.match(line)
                if match:
                    parts = [p for p in match.groups()[:4] if p is not None]
                    npc["/".join(parts)] = float(match.group(5))
        return cls(required=required, npc=npc)

    def _number(self, key: str) -> float:
        if key not in self._required:
            raise KeyError(f"Missing formula table key: {key}")
        return require_finite(self._required[key], key)

    def armor_basis(self, level: int) -> float:
        return self._number(f"RequiredArmorList/{level}")

    def rating(self, kind: str, rating_val: float, opposing_level: int) -> float:
        threshold = self._number(f"Required{kind}List/{opposing_level}")
        if threshold <= 0.0:
            raise ValueError(f"Invalid threshold for {kind} at level {opposing_level}")
        base = self._number(f"{kind}_BaseProbability")
        delta = self._number(f"{kind}_DeltaPerValueDiff")
        low = self._number(f"{kind}_Min")
        high = self._number(f"{kind}_Max")
        raw = base + (rating_val / threshold - 1.0) * delta
        return clamp(raw, low, high)


def _monster_rank_suffix(rank: str) -> str:
    if rank in ("ELITE", "NAMED", "CHAMPION"):
        return "SuperiorMonster"
    if rank == "BOSS":
        return "BossMonster"
    return ""


def _apply_attributes(
    damage: float, actor: Actor, target: Actor, names: str, elemental: bool
) -> float:
    if not names or not names.strip():
        return damage
    for attr in names.strip().split():
        if not attr or attr.lower() == "none":
            continue
        if elemental:
            key = f"ElementalEnchant{attr}Level" if actor.player else "ElementalEnchantLevel"
        else:
            key = f"PhysicalEnchant{attr}Level"
        enchant_lv = 0.0 if (not elemental and target.player) else actor.get(key, 0.0)
        delta = enchant_lv - target.get(f"Resist_{attr}", 0.0)
        if delta <= 0.0:
            continue
        if not math.isfinite(delta) or delta > MAX_ATTRIBUTE_DELTA:
            delta = MAX_ATTRIBUTE_DELTA
        rate = clamp(actor.get("ElementalEnchantDamageBonus", 0.003), 0.0, 0.1) if elemental else 0.003
        bonus_multiplier = clamp(delta * rate, 0.0, MAX_ATTRIBUTE_BONUS_MULTIPLIER)
        damage = require_finite(damage + max(0.0, damage * bonus_multiplier), "damage")
    return damage


def _adjust_player_damage(actor: Actor, target: Actor, attack: Attack, amount: float) -> Tuple[float, float]:
    amount *= max(0.0, 1.0 + actor.get("DamagePlusRate", 0.0))
    minus = target.get("DamageMinusRate", 0.0)
    if minus > 1e-10:
        amount *= max(0.0, 1.0 - minus)
    suffix = _monster_rank_suffix(target.rank)
    if suffix:
        amount = amount * max(0.0, 1.0 + actor.get(f"DamagePlusRateTo{suffix}", 0.0)) + actor.get(
            f"DamagePlusTo{suffix}", 0.0
        )
    amount = max(0.0, amount + int(actor.get("DamagePlus", 0.0)))
    if attack.super_armor:
        amount *= max(0.0, 1.0 + actor.get("DamagePlusRateToSuperArmor", 0.0))
    if attack.counter:
        amount *= max(0.0, 1.0 + actor.get("DamagePlusRateForCounter", 0.0))
    crit_rate = actor.get("CriticalDamageRate", 1.5) + actor.get("CriticalDamageRatePlusToMonster", 0.0)
    if suffix:
        crit_rate += actor.get(f"CriticalDamageRatePlusTo{suffix}", 0.0)
    return amount, crit_rate


def zenith_impact_evaluate(
    tables: FormulaTables, source: Actor, target: Actor, attack: Attack, crit_draw: float
) -> DamageResult:
    """Exact port of ZenithImpact.evaluate (Java) and ZenithImpact.lua."""
    if not source.player or target.player or not math.isfinite(crit_draw) or not (0.0 <= crit_draw <= 1.0):
        raise ValueError("Invalid Zenith PvE strike arguments")
    power = zenith_power(source.stats)
    lv = float(source.level)
    half = 450.0 + 38.0 * lv + 1.45 * lv * lv
    basis = require_finite(tables.armor_basis(source.level), "armor_basis")
    pen = max(0.0, source.get("PenetrationRating", 0.0))
    armor = max(0.0, target.get("Armor", 0.0))
    defense = half / (half + armor * (basis / (basis + pen)))
    raw_prob = max(
        0.0,
        tables.rating("CriticalRating", source.get("CriticalRating", 0.0), target.level)
        - tables.rating("EvadeCriticalRating", target.get("EvadeCriticalRating", 0.0), source.level)
        + source.get("CriticalBonusRate", 0.0),
    )
    chance = raw_prob
    if raw_prob > 0.65:
        chance = min(math.nextafter(0.90, 0.0), 0.65 + 0.25 * math.tanh((raw_prob - 0.65) / 0.30))
    crit_bonus = source.get("CriticalDamageRate", 1.5) - 1.5 + source.get("CriticalDamageRatePlusToMonster", 0.0)
    total_crit = max(0.0, crit_bonus + 1.5 * (raw_prob - chance))
    crit_limit = min(math.nextafter(2.65, 0.0), 1.50 + 1.15 * (total_crit / (total_crit + 1.40)))
    element = _zenith_element_scale(source, target, attack.elemental)
    tactical = _zenith_tactics(target, attack)
    base_val = power * attack.power_rate * defense * element * tactical
    minus_rate = target.get("DamageMinusRate", 0.0)
    if minus_rate > 1e-10:
        base_val *= max(0.0, 1.0 - minus_rate)
    if attack.reduce:
        base_val *= 0.1
    if attack.guard:
        base_val *= 0.01
    is_crit = crit_draw < chance
    crit_factor = crit_limit if is_crit else 1.0
    amount = max(1, int(math.floor(base_val * crit_factor)))
    expected = max(1.0, base_val * (1.0 + chance * (crit_limit - 1.0)))
    return DamageResult(amount, is_crit, attack.back_attack, chance, crit_limit, expected)


def _zenith_element_scale(source: Actor, target: Actor, names: str) -> float:
    if not names or not names.strip():
        return 1.0
    best: Optional[float] = None
    for key in names.strip().split():
        if key.lower() == "none":
            continue
        delta = source.get(f"ElementalEnchant{key}Level", 0.0) - target.get(f"Resist_{key}", 0.0)
        if best is None or delta > best:
            best = delta
    if best is None:
        return 1.0
    if best < 0.0:
        return 240.0 / (240.0 - best)
    return 1.0 + best / (240.0 + 0.45 * best)


def _zenith_tactics(target: Actor, attack: Attack) -> float:
    mult = 1.0
    if attack.back_attack:
        mult += 0.14
    if attack.counter:
        mult += 0.18
    if target.get("Airborne", 0.0) > 0.0:
        mult += 0.10
    if attack.posture_broken:
        mult += 0.40
    return mult


def roll_damage(
    tables: FormulaTables,
    profile: BalanceProfile,
    use_zenith: bool,
    actor: Actor,
    target: Actor,
    attack: Attack,
    spread_draw: float = 0.5,
    critical_draw: float = 0.5,
) -> DamageResult:
    """Exact port of DamageFormulaEngine.roll for PvE player strikes."""
    if actor.player == target.player:
        raise ValueError("PvE actors required")
    power = actor.get("AttackPower", 0.0)
    if power <= 0.0:
        raise ValueError("Missing authoritative AttackPower")
    if use_zenith and profile.active and actor.player:
        return zenith_impact_evaluate(tables, actor, target, attack, critical_draw)
    armor = max(0.0, target.get("Armor", 0.0))
    native_red = tables.rating("Armor", armor, actor.level)
    doom = actor.get("IsDoomDesert", 0.0) != 0.0 or target.get("IsDoomDesert", 0.0) != 0.0
    if doom:
        basis = tables.armor_basis(actor.level)
        reduction = 1.0 - basis / (armor + basis)
    else:
        reduction = profile.armor_reduction(actor.level, armor, tables.armor_basis(actor.level), native_red)
    min_factor = clamp(
        0.7 + 0.0002 * actor.get("HitRating", 0.0) - actor.get("DamageFloatingRange", 0.0), 0.1, 0.95
    )
    base = max(0.0, 1.0 - reduction) * attack.power_rate * max(
        0.0, power + actor.get("TierAttackPower", 0.0) * actor.get("TierAdjustmentRate", 1.0)
    )
    low = base * min_factor
    amount = max(0.0, low + (base - low) * spread_draw)
    amount = _apply_attributes(amount, actor, target, attack.elemental, True)
    amount = _apply_attributes(amount, actor, target, attack.physical, False)
    amount, crit_rate = _adjust_player_damage(actor, target, attack, amount)
    rage = target.get("PlayerRageModeValue", 0.0)
    if rage > 0.0:
        amount *= rage
    return _finish_ordinary_damage(tables, profile, actor, target, attack, amount, crit_rate, critical_draw)


def _finish_ordinary_damage(
    tables: FormulaTables,
    profile: BalanceProfile,
    actor: Actor,
    target: Actor,
    attack: Attack,
    amount: float,
    crit_rate: float,
    crit_draw: float,
) -> DamageResult:
    raw_chance = (
        tables.rating("CriticalRating", int(actor.get("CriticalRating", 0.0)), target.level)
        - tables.rating("EvadeCriticalRating", int(target.get("EvadeCriticalRating", 0.0)), actor.level)
        + actor.get("CriticalBonusRate", 0.0)
    )
    chance = clamp(raw_chance, 0.0, 1.0)
    is_crit = crit_draw < chance
    eff_crit = profile.effective_critical_rate(crit_rate)
    eff_back = profile.effective_back_attack_rate(actor.get("BackAtkDmgRate", 1.5))
    back_extra = (eff_back - 1.0) if attack.back_attack else 0.0
    crit_extra = (eff_crit - 1.0) if is_crit else 0.0
    red_factor = 0.1 if attack.reduce else 1.0
    guard_factor = 0.01 if attack.guard else 1.0
    pre_guard = max(1.0, amount * (1.0 + crit_extra + back_extra) * red_factor)
    final_amount = max(1, int(math.floor(pre_guard * guard_factor)))
    exp_mult = 1.0 + chance * (eff_crit - 1.0) + back_extra
    expected = max(1.0, max(1.0, amount * exp_mult * red_factor) * guard_factor)
    return DamageResult(final_amount, is_crit, attack.back_attack, chance, eff_crit, expected)
