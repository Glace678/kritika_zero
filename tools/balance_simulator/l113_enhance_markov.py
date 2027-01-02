# 【模块职责】忠实还原 SoloEconomy、EnhanceService 与 EnhancementChain 的吸收马尔可夫链强化成本模型。
# 【上游入口与下游输出】供 l113_channel_graph_builder 构建强化状态转移边与期望金币/强化石消耗。
# 【线程模型与不变量】纯函数计算，不修改任何状态；单机模式失败保留等级并累计保底，概率以万分比计。
# 【安全修改指南】不得擅自偏离 SoloEconomy.java 或 EnhancementChain.java 公式；改动后须核对解析矩误差。
"""Faithful absorbing Markov chain solver for Kritika Zero enhancement costs."""

from __future__ import annotations

from dataclasses import dataclass
import math


BASIS_POINTS = 10_000
TARGET_LEVEL = 15
HIGH_TIER_MIN_LEVEL = 15
MAX_ENHANCE_LEVEL = 20
VANILLA_DOWNGRADE_MIN_LEVEL = 10
UNFORCED_PITY = 11
HIGH_TIER_BISECTION_STEPS = 64

HIGH_TIER_TARGETS = (0.065, 0.055, 0.045, 0.035, 0.025)
HIGH_TIER_LIMITS = (22, 26, 32, 41, 58)

VANILLA_CHANCE_BPS = (
    10000, 9500, 9000, 8500, 8000, 7000, 6000, 5000, 4000, 3000,
    2000, 1500, 1000, 800, 500, 300, 300, 300, 300, 300,
)

SOLO_GRADE_RANK = {
    "MIDDLE": 2,
    "HIGH": 3,
    "RARE": 4,
    "RARE1": 4,
    "RARE2": 4,
    "RARE3": 4,
    "LEGENDARY": 5,
    "MYTH": 6,
    "HEAVEN": 7,
}

VANILLA_GRADE_RATE = {
    "LOW": 1.0,
    "MIDDLE": 1.2,
    "HIGH": 1.5,
    "RARE": 2.0,
    "RARE1": 2.1,
    "RARE2": 2.3,
}


@dataclass(frozen=True)
class HighTierPrdProfile:
    """Match SoloEconomy.HighTierPrdProfile for +15..+19."""

    target: float
    cap: int
    slope: float

    def chance(self, misses: int) -> float:
        if misses < 0:
            raise ValueError(f"Negative miss count: {misses}")
        if misses >= self.cap - 1:
            return 1.0
        return min(1.0, (misses + 1.0) * self.slope)

    def chance_bps(self, misses: int) -> int:
        return int(math.floor(BASIS_POINTS * self.chance(misses) + 0.5))


@dataclass(frozen=True)
class EnhanceStepExpectation:
    """Expected cost for a single enhancement transition +k -> +(k+1)."""

    from_level: int
    to_level: int
    expected_attempts: float
    expected_gold: float
    expected_stones: float
    per_attempt_fee: int


def _prd_expected_attempts(slope: float, cap: int) -> float:
    """Match SoloEconomy.expectedAttempts(slope, cap)."""
    if slope <= 0.0:
        return float(cap)
    mean = 1.0
    start = min(cap - 1, int(1.0 / slope))
    for n in range(start, 0, -1):
        q = 1.0 - n * slope
        if q > 0.0:
            mean = q * mean + 1.0
    return mean


def solve_high_tier_slope(target: float, cap: int) -> float:
    """Match SoloEconomy.solveHighTierSlope(target, cap)."""
    if cap < 1 or not (0.0 < target <= 1.0) or target * cap - 1.0 < 0.0:
        raise ValueError(f"Infeasible PRD target: target={target}, cap={cap}")
    if target == 1.0:
        return 1.0
    target_mean = 1.0 / target
    lo = 0.0
    hi = 1.0
    for _ in range(HIGH_TIER_BISECTION_STEPS):
        mid = lo + (hi - lo) * 0.5
        if _prd_expected_attempts(mid, cap) > target_mean:
            lo = mid
        else:
            hi = mid
    return lo + (hi - lo) * 0.5


def build_high_tier_profiles(
    targets: tuple[float, ...] = HIGH_TIER_TARGETS,
    limits: tuple[int, ...] = HIGH_TIER_LIMITS,
) -> tuple[HighTierPrdProfile, ...]:
    """Build SoloEconomy high-tier PRD profiles for +15..+19."""
    if len(targets) != len(limits):
        raise ValueError("High-tier PRD targets and limits must have equal length")
    return tuple(
        HighTierPrdProfile(target, cap, solve_high_tier_slope(target, cap))
        for target, cap in zip(targets, limits)
    )


HIGH_TIER_PROFILES: tuple[HighTierPrdProfile, ...] = build_high_tier_profiles()


def high_tier_prd_profile(enhance_level: int) -> HighTierPrdProfile:
    """Match SoloEconomy.highTierPrdProfile(level) for level in [15, 19]."""
    if enhance_level < HIGH_TIER_MIN_LEVEL or enhance_level >= MAX_ENHANCE_LEVEL:
        raise ValueError(f"Unsupported high-tier PRD level: {enhance_level}")
    return HIGH_TIER_PROFILES[enhance_level - HIGH_TIER_MIN_LEVEL]


def clamp_int(value: int, low: int, high: int) -> int:
    """Clamp integer value to [low, high]."""
    return max(low, min(high, value))


def solo_sell_price(level: int, grade: str, category: str) -> int:
    """Match SoloEconomy.sell(level, grade, category)."""
    cat = (category or "").upper()
    if cat in {"COMMON", "CONSUME", "MATERIAL"}:
        factor = 1
    elif cat in {"EQUIPMENT", "WEAPON", "ARMOR", "ACCESSORY"}:
        factor = 2
    else:
        factor = 0
    rank = SOLO_GRADE_RANK.get((grade or "").upper(), 1)
    return factor * clamp_int(level, 1, 150) * rank


def solo_enhance_fee(item_level: int, enhance_level: int) -> int:
    """Match SoloEconomy.enhanceFee(level, enhance)."""
    clamped_enh = clamp_int(enhance_level, 0, 20)
    clamped_lvl = clamp_int(item_level, 1, 150)
    return 10 + 2 * clamped_lvl + 5 * clamped_enh * clamped_enh


def solo_enhance_chance_bps(enhance_level: int, misses: int) -> int:
    """Match SoloEconomy.enhanceChance(level, misses) including +15..+19 highTierPrdProfile."""
    if enhance_level >= HIGH_TIER_MIN_LEVEL:
        clamped_level = min(enhance_level, MAX_ENHANCE_LEVEL - 1)
        clamped_misses = max(0, misses)
        return high_tier_prd_profile(clamped_level).chance_bps(clamped_misses)
    clamped_level = max(0, enhance_level)
    clamped_misses = clamp_int(misses, 0, 10)
    raw = 10000 - 420 * clamped_level + 1000 * clamped_misses
    return clamp_int(raw, 1800, BASIS_POINTS)


def vanilla_enhance_fee(item_level: int, grade: str, enhance_level: int) -> int:
    """Match EnhanceService.vanillaEnhanceFee(itemLevel, grade, enhanceLevel)."""
    clamped_lvl = clamp_int(item_level, 1, 150)
    clamped_enh = clamp_int(enhance_level, 0, 20)
    grade_key = (grade or "").strip().upper()
    grade_rate = VANILLA_GRADE_RATE.get(grade_key, 2.5)
    sell_price = 1.0
    if clamped_lvl >= 65 and grade_key != "RARE":
        sell_price = math.floor((19.0 * clamped_lvl) * 2.5 * 1.2)
    poly = (float(clamped_enh * clamped_enh * clamped_enh)) / 5.0 + 10.0
    result = sell_price / 1.2 * grade_rate / 2.5 * poly * 0.8 * 0.95 * 0.8 * 0.5
    return max(1, int(math.floor(result)))


def vanilla_enhance_chance_bps(enhance_level: int) -> int:
    """Match EnhanceService.VANILLA_CHANCE_BPS fallback table."""
    idx = clamp_int(enhance_level, 0, len(VANILLA_CHANCE_BPS) - 1)
    return VANILLA_CHANCE_BPS[idx]


def solo_level_expected_attempts(level: int, pity: int = UNFORCED_PITY) -> float:
    """Exact absorbing-chain expected attempts for +level -> +(level + 1) in solo mode.

    Matches EnhancementChain.java for +0..+14 and SoloEconomy.highTierPrdProfile for +15..+19.
    """
    if level < 0 or level >= MAX_ENHANCE_LEVEL:
        raise ValueError(f"Unsupported enhancement level: {level}")
    if level >= HIGH_TIER_MIN_LEVEL:
        if pity < 1:
            raise ValueError(f"Unsupported pity value: {pity}")
        effective_pity = high_tier_prd_profile(level).cap
    else:
        if pity < 1 or pity > UNFORCED_PITY:
            raise ValueError(f"Unsupported pity value: {pity}")
        effective_pity = pity
    expected = 0.0
    survival = 1.0
    for misses in range(effective_pity):
        chance_bps = BASIS_POINTS if misses + 1 == effective_pity else solo_enhance_chance_bps(level, misses)
        prob = chance_bps / float(BASIS_POINTS)
        expected += survival
        if chance_bps == BASIS_POINTS:
            break
        survival *= 1.0 - prob
    return expected


def _vanilla_chain_steps(
    item_level: int,
    max_level: int,
    grade: str,
    stones_per_attempt: float,
    has_protection: bool = False,
) -> list[EnhanceStepExpectation]:
    """Compute exact vanilla +k -> +(k+1) expectations with curEnh >= 10 downgrade recurrence."""
    steps: list[EnhanceStepExpectation] = []
    prev_att = 0.0
    prev_gold = 0.0
    prev_stones = 0.0
    for level in range(max_level):
        fee = vanilla_enhance_fee(item_level, grade, level)
        prob = vanilla_enhance_chance_bps(level) / float(BASIS_POINTS)
        if prob <= 0.0:
            raise ValueError(f"Non-positive enhance probability at level {level}: {prob}")
        if not has_protection and level >= VANILLA_DOWNGRADE_MIN_LEVEL:
            fail = 1.0 - prob
            attempts = (1.0 + fail * prev_att) / prob
            gold = (float(fee) + fail * prev_gold) / prob
            stones = (float(stones_per_attempt) + fail * prev_stones) / prob
        else:
            attempts = 1.0 / prob
            gold = float(fee) / prob
            stones = float(stones_per_attempt) / prob
        steps.append(
            EnhanceStepExpectation(
                from_level=level,
                to_level=level + 1,
                expected_attempts=attempts,
                expected_gold=gold,
                expected_stones=stones,
                per_attempt_fee=fee,
            )
        )
        prev_att, prev_gold, prev_stones = attempts, gold, stones
    return steps


def step_expectation(
    item_level: int,
    from_level: int,
    grade: str = "HIGH",
    pity: int = UNFORCED_PITY,
    solo_mode: bool = True,
    stones_per_attempt: float = 1.0,
    has_protection: bool = False,
) -> EnhanceStepExpectation:
    """Compute exact expected attempts, gold, and stones for +k -> +(k + 1)."""
    if item_level < 1 or item_level > 150:
        raise ValueError(f"Unsupported item_level: {item_level}")
    if from_level < 0 or from_level >= MAX_ENHANCE_LEVEL:
        raise ValueError(f"Unsupported enhancement level: {from_level}")
    if solo_mode:
        fee = solo_enhance_fee(item_level, from_level)
        attempts = solo_level_expected_attempts(from_level, pity=pity)
        return EnhanceStepExpectation(
            from_level=from_level,
            to_level=from_level + 1,
            expected_attempts=attempts,
            expected_gold=attempts * float(fee),
            expected_stones=attempts * float(stones_per_attempt),
            per_attempt_fee=fee,
        )
    if has_protection or from_level < VANILLA_DOWNGRADE_MIN_LEVEL:
        fee = vanilla_enhance_fee(item_level, grade, from_level)
        prob = vanilla_enhance_chance_bps(from_level) / float(BASIS_POINTS)
        if prob <= 0.0:
            raise ValueError(f"Non-positive enhance probability at level {from_level}: {prob}")
        attempts = 1.0 / prob
        return EnhanceStepExpectation(
            from_level=from_level,
            to_level=from_level + 1,
            expected_attempts=attempts,
            expected_gold=attempts * float(fee),
            expected_stones=attempts * float(stones_per_attempt),
            per_attempt_fee=fee,
        )
    return _vanilla_chain_steps(
        item_level=item_level,
        max_level=from_level + 1,
        grade=grade,
        stones_per_attempt=stones_per_attempt,
        has_protection=False,
    )[-1]


def cumulative_chain_expectation(
    item_level: int,
    target_level: int,
    grade: str = "HIGH",
    pity: int = UNFORCED_PITY,
    solo_mode: bool = True,
    stones_per_attempt: float = 1.0,
    has_protection: bool = False,
) -> tuple[float, float, float]:
    """Compute cumulative (expected_attempts, expected_gold, expected_stones) from +0 to +target."""
    if item_level < 1 or item_level > 150:
        raise ValueError(f"Unsupported item_level: {item_level}")
    if target_level < 1 or target_level > MAX_ENHANCE_LEVEL:
        raise ValueError(f"Unsupported target_level: {target_level}")
    if not solo_mode:
        steps = _vanilla_chain_steps(
            item_level=item_level,
            max_level=target_level,
            grade=grade,
            stones_per_attempt=stones_per_attempt,
            has_protection=has_protection,
        )
        return (
            sum(step.expected_attempts for step in steps),
            sum(step.expected_gold for step in steps),
            sum(step.expected_stones for step in steps),
        )
    total_attempts = 0.0
    total_gold = 0.0
    total_stones = 0.0
    for level in range(target_level):
        step = step_expectation(
            item_level=item_level,
            from_level=level,
            grade=grade,
            pity=pity,
            solo_mode=True,
            stones_per_attempt=stones_per_attempt,
            has_protection=has_protection,
        )
        total_attempts += step.expected_attempts
        total_gold += step.expected_gold
        total_stones += step.expected_stones
    return total_attempts, total_gold, total_stones
