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
UNFORCED_PITY = 11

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
class EnhanceStepExpectation:
    """Expected cost for a single enhancement transition +k -> +(k+1)."""

    from_level: int
    to_level: int
    expected_attempts: float
    expected_gold: float
    expected_stones: float
    per_attempt_fee: int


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
    """Match SoloEconomy.enhanceChance(level, misses)."""
    raw = 10000 - 420 * clamp_int(enhance_level, 0, 20) + 1000 * clamp_int(misses, 0, 10)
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

    Matches EnhancementChain.java: failure preserves level and increments misses up to
    pity (where the final attempt has chance = BASIS_POINTS = 10000).
    """
    if pity < 1 or pity > UNFORCED_PITY:
        raise ValueError(f"Unsupported pity value: {pity}")
    expected = 0.0
    survival = 1.0
    for misses in range(pity):
        chance_bps = BASIS_POINTS if misses + 1 == pity else solo_enhance_chance_bps(level, misses)
        prob = chance_bps / float(BASIS_POINTS)
        expected += survival
        if chance_bps == BASIS_POINTS:
            break
        survival *= 1.0 - prob
    return expected


def step_expectation(
    item_level: int,
    from_level: int,
    grade: str = "HIGH",
    pity: int = UNFORCED_PITY,
    solo_mode: bool = True,
    stones_per_attempt: float = 1.0,
) -> EnhanceStepExpectation:
    """Compute exact expected attempts, gold, and stones for +k -> +(k + 1)."""
    if item_level < 1 or item_level > 150:
        raise ValueError(f"Unsupported item_level: {item_level}")
    if from_level < 0 or from_level >= TARGET_LEVEL:
        raise ValueError(f"Unsupported enhancement level: {from_level}")
    if solo_mode:
        fee = solo_enhance_fee(item_level, from_level)
        attempts = solo_level_expected_attempts(from_level, pity=pity)
    else:
        fee = vanilla_enhance_fee(item_level, grade, from_level)
        prob = vanilla_enhance_chance_bps(from_level) / float(BASIS_POINTS)
        attempts = 1.0 / prob
    return EnhanceStepExpectation(
        from_level=from_level,
        to_level=from_level + 1,
        expected_attempts=attempts,
        expected_gold=attempts * float(fee),
        expected_stones=attempts * float(stones_per_attempt),
        per_attempt_fee=fee,
    )


def cumulative_chain_expectation(
    item_level: int,
    target_level: int,
    grade: str = "HIGH",
    pity: int = UNFORCED_PITY,
    solo_mode: bool = True,
    stones_per_attempt: float = 1.0,
) -> tuple[float, float, float]:
    """Compute cumulative (expected_attempts, expected_gold, expected_stones) from +0 to +target."""
    if target_level < 1 or target_level > TARGET_LEVEL:
        raise ValueError(f"Unsupported target_level: {target_level}")
    total_attempts = 0.0
    total_gold = 0.0
    total_stones = 0.0
    for level in range(target_level):
        step = step_expectation(
            item_level=item_level,
            from_level=level,
            grade=grade,
            pity=pity,
            solo_mode=solo_mode,
            stones_per_attempt=stones_per_attempt,
        )
        total_attempts += step.expected_attempts
        total_gold += step.expected_gold
        total_stones += step.expected_stones
    return total_attempts, total_gold, total_stones
