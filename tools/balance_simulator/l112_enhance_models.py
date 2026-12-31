# 【模块职责】定义 L112 双模式强化模型（legacy_chain 与 zenith_prd）、解析期望计算与费用源校验。
# 【上游入口与下游输出】供 l112_enhance_sim 与测试调用；输出不可变查表、解析矩与双模式差异摘要。
# 【线程模型与不变量】纯函数与冻结数据对象，无共享可变状态；数值常量严格对齐服务端 Java 源码。
# 【安全修改指南】不得偏离 SoloEconomy 与 EnhancementPrd 常量；修改后运行 pytest test_l112_enhance_models.py。
"""Explicit dual-mode enhancement models (legacy_chain vs zenith_prd) for L112 simulation."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import re
from typing import Protocol

BASIS_POINTS = 10_000
UNFORCED_PITY = 11
MAX_PRD_LEVEL = 15
SOLO_FEE_FORMULA_ID = "solo_quadratic"

# Exact constants from server-source/.../economy/zenith/EnhancementPrd.java
ZENITH_TARGET: tuple[float, ...] = (
    1.0, 0.96, 0.92, 0.88, 0.84, 0.80, 0.75, 0.55,
    0.46, 0.38, 0.30, 0.22, 0.15, 0.11, 0.08,
)
ZENITH_CAP: tuple[int, ...] = (1, 2, 2, 2, 2, 2, 2, 3, 4, 4, 5, 7, 10, 13, 18)

# Standard Lv1->70 solo career enhancement milestones matching economy_benchmark.json
DEFAULT_MILESTONES: tuple[tuple[int, int], ...] = (
    (15, 3),
    (35, 6),
    (55, 9),
    (70, 15),
)

_CUBIC_LUA_MARKERS = (
    "GetSellPrice",
    "ItemPriceRateByGrade",
    "enhanceLevel * enhanceLevel * enhanceLevel",
)
_SOLO_FEE_PATTERN = re.compile(r"10\s*\+\s*2\s*\*")


def _clamp_int(value: int, low: int, high: int) -> int:
    if value < low:
        return low
    if value > high:
        return high
    return value


def solo_enhance_fee(item_level: int, cur_enh: int) -> int:
    """Exact mirror of SoloEconomy.enhanceFee(level, enhance)."""
    clamped_level = _clamp_int(int(item_level), 1, 150)
    clamped_enh = _clamp_int(int(cur_enh), 0, 20)
    return 10 + 2 * clamped_level + 5 * clamped_enh * clamped_enh


def solo_enhance_chance_bp(cur_enh: int, misses: int) -> int:
    """Exact mirror of SoloEconomy.enhanceChance(level, misses) in basis points."""
    clamped_enh = _clamp_int(int(cur_enh), 0, 20)
    clamped_misses = _clamp_int(int(misses), 0, 10)
    raw = 10_000 - 420 * clamped_enh + 1_000 * clamped_misses
    return _clamp_int(raw, 1_800, BASIS_POINTS)


def validate_enhance_fee_config(
    fee_formula: str = SOLO_FEE_FORMULA_ID,
    enhance_lua_path: Path | None = None,
) -> dict[str, str]:
    """Validate solo quadratic fee config and reject legacy CP949/cubic Enhance.lua."""
    if fee_formula != SOLO_FEE_FORMULA_ID:
        raise ValueError(
            f"Unsupported enhance fee formula {fee_formula!r}: only {SOLO_FEE_FORMULA_ID!r} "
            "(10 + 2*itemLevel + 5*curEnh^2) is allowed in solo economy simulation"
        )
    if enhance_lua_path is None:
        return {
            "fee_formula": SOLO_FEE_FORMULA_ID,
            "expression": "10 + 2*itemLevel + 5*curEnh^2",
            "lua_source": "builtin_solo_economy",
        }
    raw = Path(enhance_lua_path).read_bytes()
    try:
        text = raw.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        raise ValueError(
            f"Rejected non-UTF-8 (likely CP949 resource-minimal) Enhance.lua: {enhance_lua_path}"
        ) from exc
    for marker in _CUBIC_LUA_MARKERS:
        if marker in text:
            raise ValueError(
                f"Rejected legacy cubic Enhance.lua ({marker} detected): {enhance_lua_path}"
            )
    if not _SOLO_FEE_PATTERN.search(text):
        raise ValueError(
            f"Rejected Enhance.lua missing solo quadratic fee (10 + 2*lv + 5*e^2): "
            f"{enhance_lua_path}"
        )
    return {
        "fee_formula": SOLO_FEE_FORMULA_ID,
        "expression": "10 + 2*itemLevel + 5*curEnh^2",
        "lua_source": str(enhance_lua_path),
    }


def _evaluate_prd_expectation(slope: float, cap: int) -> float:
    """Evaluate E[attempts] for linear PRD hazard p_n = min(1, n*slope) with hard cap."""
    if slope == 0.0:
        return float(cap)
    mean = 1.0
    start = min(cap - 1, int(1.0 / slope))
    for step in range(start, 0, -1):
        survival = 1.0 - step * slope
        if survival > 0.0:
            mean = 1.0 + survival * mean
    return mean


def solve_prd_slope(target: float, cap: int) -> float:
    """Solve linear PRD slope C such that E[attempts(C, cap)] == 1 / target."""
    if cap < 1 or not (0.0 < target <= 1.0) or target * cap < 1.0 - 1e-15:
        raise ValueError(f"Infeasible PRD target={target} for cap={cap}")
    if target == 1.0:
        return 1.0
    if abs(target * cap - 1.0) <= 1e-15:
        return 0.0
    low = 0.0
    high = 1.0
    for _ in range(120):
        mid = 0.5 * (low + high)
        if _evaluate_prd_expectation(mid, cap) * target > 1.0:
            low = mid
        else:
            high = mid
    return 0.5 * (low + high)


@dataclass(frozen=True)
class PrdProfile:
    """Immutable PRD profile for one enhancement level (+level -> +(level+1))."""

    level: int
    target: float
    cap: int
    slope: float

    def chance(self, misses: int) -> float:
        if misses < 0:
            raise ValueError("Negative miss count")
        if misses >= self.cap - 1:
            return 1.0
        return min(1.0, (misses + 1.0) * self.slope)


@dataclass(frozen=True)
class LevelMoments:
    """Exact single-level enhancement moments (+cur_enh -> +(cur_enh+1))."""

    cur_enh: int
    fee: int
    expected_attempts: float
    attempt_variance: float
    expected_gold: float
    gold_variance: float
    worst_attempts: int
    worst_gold: int
    pmf: tuple[float, ...]


@dataclass(frozen=True)
class MilestoneMoments:
    """Exact absorbing-chain moments for +0 -> +target_enh at item_level."""

    model_name: str
    item_level: int
    target_enh: int
    expected_attempts: float
    attempt_variance: float
    expected_gold: float
    gold_variance: float
    expected_binding_stones: float
    worst_attempts: int
    worst_gold: int
    per_level: tuple[LevelMoments, ...]

    def to_dict(self) -> dict[str, object]:
        return {
            "model_name": self.model_name,
            "item_level": self.item_level,
            "target_enh": self.target_enh,
            "expected_attempts": self.expected_attempts,
            "attempt_variance": self.attempt_variance,
            "expected_gold": self.expected_gold,
            "gold_variance": self.gold_variance,
            "expected_binding_stones": self.expected_binding_stones,
            "worst_attempts": self.worst_attempts,
            "worst_gold": self.worst_gold,
        }


class EnhanceModel(Protocol):
    """Protocol shared by LegacyChainEnhanceModel and ZenithPrdEnhanceModel."""

    name: str

    def chance(self, cur_enh: int, misses: int) -> float: ...

    def level_chances(self, cur_enh: int) -> tuple[float, ...]: ...


def _build_legacy_table(pity: int) -> tuple[tuple[float, ...], ...]:
    rows: list[tuple[float, ...]] = []
    for level in range(MAX_PRD_LEVEL):
        chances: list[float] = []
        for misses in range(pity):
            bp = BASIS_POINTS if misses + 1 == pity else solo_enhance_chance_bp(level, misses)
            chances.append(bp / float(BASIS_POINTS))
            if bp == BASIS_POINTS:
                break
        rows.append(tuple(chances))
    return tuple(rows)


def _build_zenith_profiles() -> tuple[PrdProfile, ...]:
    profiles: list[PrdProfile] = []
    for level, (target, cap) in enumerate(zip(ZENITH_TARGET, ZENITH_CAP)):
        profiles.append(PrdProfile(level, target, cap, solve_prd_slope(target, cap)))
    return tuple(profiles)


def _build_zenith_table(profiles: tuple[PrdProfile, ...]) -> tuple[tuple[float, ...], ...]:
    rows: list[tuple[float, ...]] = []
    for profile in profiles:
        chances: list[float] = []
        for misses in range(profile.cap):
            prob = profile.chance(misses)
            chances.append(prob)
            if prob >= 1.0:
                break
        rows.append(tuple(chances))
    return tuple(rows)


class LegacyChainEnhanceModel:
    """Immutable enhancement model matching SoloEconomy.enhanceChance + UNFORCED_PITY=11."""

    name = "legacy_chain"

    def __init__(self, pity: int = UNFORCED_PITY) -> None:
        if pity < 1 or pity > UNFORCED_PITY:
            raise ValueError(f"Unsupported pity={pity}: expected 1..{UNFORCED_PITY}")
        self._pity = pity
        self._table = _build_legacy_table(pity)

    @property
    def pity(self) -> int:
        return self._pity

    def chance(self, cur_enh: int, misses: int) -> float:
        if cur_enh < 0 or misses < 0:
            raise ValueError("cur_enh and misses must be non-negative")
        if cur_enh < MAX_PRD_LEVEL:
            row = self._table[cur_enh]
            return row[misses] if misses < len(row) else 1.0
        if misses + 1 >= self._pity:
            return 1.0
        return solo_enhance_chance_bp(cur_enh, misses) / float(BASIS_POINTS)

    def level_chances(self, cur_enh: int) -> tuple[float, ...]:
        if cur_enh < 0 or cur_enh >= MAX_PRD_LEVEL:
            raise ValueError(f"cur_enh must be in 0..{MAX_PRD_LEVEL - 1}")
        return self._table[cur_enh]


class ZenithPrdEnhanceModel:
    """Immutable enhancement model matching EnhanceService + EnhancementPrd."""

    name = "zenith_prd"

    def __init__(self) -> None:
        self._profiles = _build_zenith_profiles()
        self._table = _build_zenith_table(self._profiles)

    @property
    def profiles(self) -> tuple[PrdProfile, ...]:
        return self._profiles

    def profile(self, cur_enh: int) -> PrdProfile:
        if cur_enh < 0 or cur_enh >= MAX_PRD_LEVEL:
            raise ValueError(f"No PRD profile for cur_enh={cur_enh}")
        return self._profiles[cur_enh]

    def chance(self, cur_enh: int, misses: int) -> float:
        if cur_enh < 0 or misses < 0:
            raise ValueError("cur_enh and misses must be non-negative")
        if cur_enh < MAX_PRD_LEVEL:
            return self._profiles[cur_enh].chance(misses)
        return solo_enhance_chance_bp(cur_enh, misses) / float(BASIS_POINTS)

    def level_chances(self, cur_enh: int) -> tuple[float, ...]:
        if cur_enh < 0 or cur_enh >= MAX_PRD_LEVEL:
            raise ValueError(f"cur_enh must be in 0..{MAX_PRD_LEVEL - 1}")
        return self._table[cur_enh]


LEGACY_CHAIN_MODEL = LegacyChainEnhanceModel()
ZENITH_PRD_MODEL = ZenithPrdEnhanceModel()


def get_enhance_model(model_name: str) -> LegacyChainEnhanceModel | ZenithPrdEnhanceModel:
    """Return the singleton immutable enhance model by canonical name."""
    if model_name == "legacy_chain":
        return LEGACY_CHAIN_MODEL
    if model_name == "zenith_prd":
        return ZENITH_PRD_MODEL
    raise ValueError(f"Unknown enhance model {model_name!r}; expected 'legacy_chain' or 'zenith_prd'")


def compute_level_moments(model: EnhanceModel, item_level: int, cur_enh: int) -> LevelMoments:
    """Compute exact PMF and first two moments for a single level transition."""
    chances = model.level_chances(cur_enh)
    fee = solo_enhance_fee(item_level, cur_enh)
    pmf: list[float] = []
    survival = 1.0
    mean = 0.0
    second_moment = 0.0
    for attempt_idx, prob in enumerate(chances, start=1):
        mass = survival * prob
        pmf.append(mass)
        mean += attempt_idx * mass
        second_moment += attempt_idx * attempt_idx * mass
        survival *= 1.0 - prob
    variance = max(0.0, second_moment - mean * mean)
    worst_attempts = len(chances)
    return LevelMoments(
        cur_enh=cur_enh,
        fee=fee,
        expected_attempts=mean,
        attempt_variance=variance,
        expected_gold=mean * fee,
        gold_variance=variance * fee * fee,
        worst_attempts=worst_attempts,
        worst_gold=worst_attempts * fee,
        pmf=tuple(pmf),
    )


def compute_milestone_moments(
    model: EnhanceModel,
    item_level: int,
    target_enh: int,
) -> MilestoneMoments:
    """Compute exact analytical Markov expectations for +0 -> +target_enh."""
    if item_level < 1 or item_level > 150:
        raise ValueError(f"Unsupported item_level={item_level}; expected 1..150")
    if target_enh < 1 or target_enh > MAX_PRD_LEVEL:
        raise ValueError(f"Unsupported target_enh={target_enh}; expected 1..{MAX_PRD_LEVEL}")
    levels = tuple(compute_level_moments(model, item_level, enh) for enh in range(target_enh))
    exp_attempts = sum(lvl.expected_attempts for lvl in levels)
    var_attempts = sum(lvl.attempt_variance for lvl in levels)
    exp_gold = sum(lvl.expected_gold for lvl in levels)
    var_gold = sum(lvl.gold_variance for lvl in levels)
    worst_attempts = sum(lvl.worst_attempts for lvl in levels)
    worst_gold = sum(lvl.worst_gold for lvl in levels)
    return MilestoneMoments(
        model_name=model.name,
        item_level=item_level,
        target_enh=target_enh,
        expected_attempts=exp_attempts,
        attempt_variance=var_attempts,
        expected_gold=exp_gold,
        gold_variance=var_gold,
        expected_binding_stones=exp_attempts,
        worst_attempts=worst_attempts,
        worst_gold=worst_gold,
        per_level=levels,
    )


def milestone_key(item_level: int, target_enh: int) -> str:
    return f"lv{item_level}_to_{target_enh}"


def compute_all_milestones(
    model: EnhanceModel,
    milestones: tuple[tuple[int, int], ...] = DEFAULT_MILESTONES,
) -> dict[str, MilestoneMoments]:
    return {
        milestone_key(item_level, target_enh): compute_milestone_moments(
            model, item_level, target_enh
        )
        for item_level, target_enh in milestones
    }


def _relative_diff_pct(zenith_val: float, legacy_val: float) -> float:
    return ((zenith_val - legacy_val) / legacy_val) * 100.0


def _milestone_divergence_entry(
    item_level: int,
    target_enh: int,
    leg: MilestoneMoments,
    zen: MilestoneMoments,
) -> dict[str, object]:
    att_delta = zen.expected_attempts - leg.expected_attempts
    gold_delta = zen.expected_gold - leg.expected_gold
    return {
        "item_level": item_level,
        "target_enh": target_enh,
        "legacy_chain_attempts": round(leg.expected_attempts, 6),
        "zenith_prd_attempts": round(zen.expected_attempts, 6),
        "attempts_delta": round(att_delta, 6),
        "attempts_rel_diff_pct": round(
            _relative_diff_pct(zen.expected_attempts, leg.expected_attempts), 4
        ),
        "legacy_chain_gold": round(leg.expected_gold, 6),
        "zenith_prd_gold": round(zen.expected_gold, 6),
        "gold_delta": round(gold_delta, 6),
        "gold_rel_diff_pct": round(
            _relative_diff_pct(zen.expected_gold, leg.expected_gold), 4
        ),
        "binding_stones_delta": round(att_delta, 6),
    }


def build_divergence_summary(
    milestones: tuple[tuple[int, int], ...] = DEFAULT_MILESTONES,
) -> dict[str, object]:
    """Build exact side-by-side divergence summary between legacy_chain and zenith_prd."""
    legacy_map = compute_all_milestones(LEGACY_CHAIN_MODEL, milestones)
    zenith_map = compute_all_milestones(ZENITH_PRD_MODEL, milestones)
    by_milestone: dict[str, dict[str, object]] = {}
    extra_lv55_70_gold = 0.0
    extra_lv55_70_stones = 0.0
    for item_level, target_enh in milestones:
        key = milestone_key(item_level, target_enh)
        leg = legacy_map[key]
        zen = zenith_map[key]
        if item_level >= 55:
            extra_lv55_70_gold += zen.expected_gold - leg.expected_gold
            extra_lv55_70_stones += zen.expected_attempts - leg.expected_attempts
        by_milestone[key] = _milestone_divergence_entry(item_level, target_enh, leg, zen)
    return {
        "baseline_model": LEGACY_CHAIN_MODEL.name,
        "production_model": ZENITH_PRD_MODEL.name,
        "fee_formula": SOLO_FEE_FORMULA_ID,
        "milestones": by_milestone,
        "lv55_to_70_extra_cost_warning": {
            "triggered": extra_lv55_70_gold > 0.0,
            "extra_gold": round(extra_lv55_70_gold, 4),
            "extra_binding_stones": round(extra_lv55_70_stones, 4),
            "message": (
                f"Zenith PRD consumes +{extra_lv55_70_gold:.2f} extra gold and "
                f"+{extra_lv55_70_stones:.2f} extra binding stones across Lv55-70 milestones "
                "compared to legacy_chain."
            ),
        },
    }
