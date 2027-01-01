# 【模块职责】实现非裁剪有符号账本、Lv1-70 经济与战力组合死档仿真、O(1) 流式分桶及 SplitMix64 多核分片断崖检测。
# 【上游入口与下游输出】读取 economy_route.tsv 与 CLI/内存配置，输出结构化 JSON（含 peak_rss_mb 与 70 级分位曲线）。
# 【线程模型与不变量】固定逻辑分片持独立 SplitMix64 随机流按 shard_id 顺序合并；严禁对金币做 max(0, ...) 裁剪或隐式刷图补金。
# 【安全修改指南】修改阈值或公式后须运行 unittest 与 pytest 验证 test_l112_career_sim.py 及单核/四核确定性。
"""Non-clipped ledger career simulator and >0.1% per-level cliff detector."""

from __future__ import annotations

import argparse
import csv
from dataclasses import dataclass, field
import json
import math
import multiprocessing as mp
from pathlib import Path
import random
import resource
import sys
import time

if __package__:
    from .l112_career_stats import FixedHistogram
    from .l112_splitmix64 import (
        GOLDEN_GAMMA,
        MASK32,
        MASK64,
        MIX_MUL_1,
        MIX_MUL_2,
        derive_shard_seed,
    )
else:
    _SIM_DIR = str(Path(__file__).resolve().parent)
    if _SIM_DIR not in sys.path:
        sys.path.insert(0, _SIM_DIR)
    from l112_career_stats import FixedHistogram
    from l112_splitmix64 import (
        GOLDEN_GAMMA,
        MASK32,
        MASK64,
        MIX_MUL_1,
        MIX_MUL_2,
        derive_shard_seed,
    )

MIN_LEVEL = 1
MAX_LEVEL = 70
DEFAULT_CLIFF_THRESHOLD = 0.001
DEFAULT_DAILY_FATIGUE = 100
DEFAULT_WORKERS = 1
DEFAULT_LOGICAL_SHARDS = 16
DEFAULT_HIST_BIN_WIDTH = 25.0
MAX_HIST_BINS = 4000
STAGE_FATIGUE_COST = 14
SAFE_STAGE_FATIGUE_COST = 12
CLEARS_PER_LEVEL = 6
ENHANCE_MILESTONES = (5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 62, 65, 68, 70)
MAX_ENHANCE_LEVEL = len(ENHANCE_MILESTONES)
_U32_TO_JITTER = 0.16 / 4294967296.0

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_ROUTE_TSV = REPO_ROOT / "docs" / "phase10" / "economy" / "economy_route.tsv"

BAND_PAYOUT_MULTIPLIERS = (
    (15, 0.43266355807168333),
    (35, 0.5246465333085721),
    (55, 0.8064988306948365),
    (70, 0.4863916829821118),
)


@dataclass(frozen=True)
class LevelStageProfile:
    """Stage reward profile for a single level derived from economy_route.tsv."""

    level: int
    stage: str
    low: int
    high: int
    probability: float
    draws: int
    bonus: int
    band_multiplier: float

    @property
    def expected_clear_gold(self) -> float:
        avg_card = 0.5 * (self.low + self.high)
        native = self.bonus + self.draws * self.probability * avg_card
        return native * self.band_multiplier


@dataclass(frozen=True)
class SimulationConfig:
    """Configuration for Lv1..70 unclipped-ledger career simulation."""

    iterations: int = 2000
    seed: int = 112045
    cliff_threshold: float = DEFAULT_CLIFF_THRESHOLD
    gold_multiplier_by_level: dict[int, float] = field(default_factory=dict)
    daily_fatigue: int = DEFAULT_DAILY_FATIGUE
    route_tsv: Path = DEFAULT_ROUTE_TSV
    workers: int = DEFAULT_WORKERS
    logical_shards: int = DEFAULT_LOGICAL_SHARDS


@dataclass
class UnclippedLedger:
    """Signed currency ledger that preserves negative balances without clamping."""

    balance: float = 0.0
    total_inflow: float = 0.0
    total_outflow: float = 0.0
    min_balance: float = 0.0
    bankruptcy_events: int = 0

    def __post_init__(self) -> None:
        self.min_balance = self.balance

    @property
    def is_bankrupt(self) -> bool:
        return self.balance < 0.0

    def credit(self, amount: float) -> float:
        if amount < 0.0:
            raise ValueError(f"Credit amount must be non-negative, got {amount}")
        self.balance += amount
        self.total_inflow += amount
        return self.balance

    def debit(self, amount: float) -> float:
        if amount < 0.0:
            raise ValueError(f"Debit amount must be non-negative, got {amount}")
        self.balance -= amount
        self.total_outflow += amount
        if self.balance < self.min_balance:
            self.min_balance = self.balance
        if self.balance < 0.0:
            self.bankruptcy_events += 1
        return self.balance


@dataclass(frozen=True)
class _PrecomputedTables:
    """Startup-precomputed 70-level constant tables eliminating O(L^2) hot-loop work."""

    planned_reserves: tuple[float, ...]
    mandatory_upkeep: tuple[float, ...]
    recommended_cp: tuple[float, ...]
    base_cp: tuple[float, ...]
    gear_cp_unit: tuple[float, ...]
    target_enh: tuple[int, ...]
    enhance_fees: tuple[tuple[float, ...], ...]
    enhance_chances: tuple[tuple[int, ...], ...]
    safe_recovery: tuple[float, ...]
    stage_params: tuple[tuple[int, int, float, float, float], ...]
    hist_bounds: tuple[tuple[float, float, float], ...]


@dataclass(frozen=True)
class _ShardTask:
    """Immutable work unit for one fixed logical shard."""

    shard_id: int
    iterations: int
    seed: int
    tables: _PrecomputedTables


def band_payout_multiplier(level: int) -> float:
    for ceiling, multiplier in BAND_PAYOUT_MULTIPLIERS:
        if level <= ceiling:
            return multiplier
    return BAND_PAYOUT_MULTIPLIERS[-1][1]


def potion_cost(level: int) -> float:
    return 12.0 + 3.2 * level


def repair_cost(level: int) -> float:
    return 6.0 + 1.8 * level


def mandatory_upkeep(level: int) -> float:
    return potion_cost(level) + repair_cost(level)


def recommended_stage_cp(level: int) -> float:
    base = base_character_cp(level)
    target = target_enhance_level(level)
    if target == 0:
        return base
    return base + gear_cp(level, target) - 0.35 * gear_cp(level, 1)


def base_character_cp(level: int) -> float:
    return 100.0 + 32.0 * level + 0.45 * level * level


def gear_cp(level: int, enh: int) -> float:
    return enh * (22.0 + 1.2 * level)


def target_enhance_level(level: int) -> int:
    return sum(1 for milestone in ENHANCE_MILESTONES if milestone <= level)


def enhance_fee(level: int, enh: int) -> int:
    clamped_enh = max(0, min(20, enh))
    clamped_level = max(1, min(150, level))
    return 10 + 2 * clamped_level + 5 * clamped_enh * clamped_enh


def enhance_chance_bp(enh: int, misses: int) -> int:
    clamped_enh = max(0, min(20, enh))
    clamped_misses = max(0, min(10, misses))
    raw = 10000 - 420 * clamped_enh + 1000 * clamped_misses
    return max(1800, min(10000, raw))


def worst_case_enhance_attempts(enh: int) -> int:
    misses = 0
    while enhance_chance_bp(enh, misses) < 10000:
        misses += 1
    return misses + 1


def safe_stage_net_gold(profile: LevelStageProfile) -> float:
    return max(12.0, 0.18 * profile.expected_clear_gold)


def max_safe_recovery(profile: LevelStageProfile, remaining_fatigue: int) -> float:
    if remaining_fatigue < SAFE_STAGE_FATIGUE_COST:
        return 0.0
    runs = remaining_fatigue // SAFE_STAGE_FATIGUE_COST
    return runs * safe_stage_net_gold(profile)


def evaluate_deadlock(
    balance: float,
    combat_power: float,
    level: int,
    profile: LevelStageProfile,
    remaining_fatigue: int,
) -> tuple[bool, float, float]:
    """Check combined economy + CP + fatigue deadlock condition at level L."""
    upkeep = mandatory_upkeep(level)
    rec_cp = recommended_stage_cp(level)
    gold_deficit = max(0.0, upkeep - balance)
    cp_deficit = max(0.0, rec_cp - combat_power)
    recovery = max_safe_recovery(profile, remaining_fatigue)
    cannot_afford = balance < upkeep
    cannot_clear = combat_power < rec_cp
    cannot_recover = (balance + recovery) < upkeep
    is_deadlock = cannot_afford and cannot_clear and cannot_recover
    return is_deadlock, gold_deficit, cp_deficit


def load_route_profiles(route_tsv: Path = DEFAULT_ROUTE_TSV) -> dict[int, LevelStageProfile]:
    """Load economy_route.tsv and map every level 1..70 to its stage profile."""
    rows: list[tuple[int, int, dict[str, str]]] = []
    with route_tsv.open("r", encoding="utf-8", newline="") as handle:
        for row in csv.DictReader(handle, delimiter="\t"):
            rows.append((int(row["level"]), int(row["achieved"]), row))
    if not rows:
        raise ValueError(f"Empty route TSV: {route_tsv}")
    profiles: dict[int, LevelStageProfile] = {}
    for level in range(MIN_LEVEL, MAX_LEVEL + 1):
        chosen = _select_route_row(rows, level)
        profiles[level] = LevelStageProfile(
            level=level,
            stage=chosen["stage"],
            low=int(chosen["low"]),
            high=int(chosen["high"]),
            probability=float(chosen["probability"]),
            draws=int(chosen["draws"]),
            bonus=int(chosen["bonus"]),
            band_multiplier=band_payout_multiplier(level),
        )
    return profiles


def _select_route_row(rows: list[tuple[int, int, dict[str, str]]], level: int) -> dict[str, str]:
    fallback = rows[0][2]
    for start, end, row in rows:
        if start <= level <= end:
            return row
        if start <= level:
            fallback = row
    return fallback


def _draw_clear_gold(rng: random.Random, profile: LevelStageProfile, gold_mult: float) -> float:
    card_draw = rng.randint(profile.low, profile.high)
    native = profile.bonus + profile.draws * profile.probability * card_draw
    return native * profile.band_multiplier * gold_mult * rng.uniform(0.92, 1.08)


def _min_baseline_inflow(profile: LevelStageProfile) -> float:
    avg_card = 0.5 * (profile.low + profile.high)
    expected_native = profile.bonus + profile.draws * profile.probability * avg_card
    min_native = profile.bonus + profile.draws * profile.probability * profile.low
    return CLEARS_PER_LEVEL * profile.expected_clear_gold * 0.91 * (min_native / expected_native)


def _next_milestone(level: int) -> int | None:
    return next((m for m in ENHANCE_MILESTONES if m >= level), None)


def _planned_reserve_before(level: int, profiles: dict[int, LevelStageProfile]) -> float:
    """Compute tight pre-level reserve needed to survive up to the next milestone."""
    upkeep = mandatory_upkeep(level)
    milestone = _next_milestone(level)
    if milestone is None:
        return 1.15 * upkeep
    prev_enh = target_enhance_level(milestone) - 1
    step_cost = worst_case_enhance_attempts(prev_enh) * enhance_fee(milestone, prev_enh)
    future_net = sum(
        _min_baseline_inflow(profiles[lvl]) - mandatory_upkeep(lvl)
        for lvl in range(level, milestone + 1)
    )
    return max(1.15 * upkeep, mandatory_upkeep(milestone) + step_cost - future_net)


def _precompute_tables(
    profiles: dict[int, LevelStageProfile],
    config: SimulationConfig,
) -> _PrecomputedTables:
    """Precompute all 70-level constant tables and deterministic histogram bounds."""
    rem_fatigue = max(0, config.daily_fatigue - CLEARS_PER_LEVEL * STAGE_FATIGUE_COST)

    planned_reserves = [0.0] * (MAX_LEVEL + 2)
    upkeeps = [0.0] * (MAX_LEVEL + 1)
    rec_cps = [0.0] * (MAX_LEVEL + 1)
    base_cps = [0.0] * (MAX_LEVEL + 1)
    gear_units = [0.0] * (MAX_LEVEL + 1)
    target_enhs = [0] * (MAX_LEVEL + 1)
    safe_recs = [0.0] * (MAX_LEVEL + 1)
    stage_params: list[tuple[int, int, float, float, float]] = [(0, 1, 0.0, 0.0, 0.0)]

    for level in range(MIN_LEVEL, MAX_LEVEL + 1):
        prof = profiles[level]
        planned_reserves[level] = _planned_reserve_before(level, profiles)
        upkeeps[level] = mandatory_upkeep(level)
        rec_cps[level] = recommended_stage_cp(level)
        base_cps[level] = base_character_cp(level)
        gear_units[level] = 22.0 + 1.2 * level
        target_enhs[level] = target_enhance_level(level)
        safe_recs[level] = max_safe_recovery(prof, rem_fatigue)
        gold_mult = config.gold_multiplier_by_level.get(level, 1.0)
        span = max(1, prof.high - prof.low + 1)
        stage_params.append(
            (
                prof.low,
                span,
                float(prof.bonus),
                prof.draws * prof.probability,
                prof.band_multiplier * gold_mult,
            )
        )

    enhance_fees = tuple(
        tuple(float(enhance_fee(level, enh)) for enh in range(21))
        for level in range(MAX_LEVEL + 1)
    )
    enhance_chances = tuple(
        tuple(enhance_chance_bp(enh, misses) for misses in range(11))
        for enh in range(21)
    )

    hist_bounds: list[tuple[float, float, float]] = []
    cumulative_upkeep = 0.0
    for level in range(MIN_LEVEL, MAX_LEVEL + 1):
        prof = profiles[level]
        cumulative_upkeep += upkeeps[level]
        gold_mult = config.gold_multiplier_by_level.get(level, 1.0)
        max_clear_native = prof.bonus + prof.draws * prof.probability * prof.high
        max_inflow = CLEARS_PER_LEVEL * max_clear_native * prof.band_multiplier * gold_mult * 1.08
        low_bound = math.floor((-cumulative_upkeep - 200.0) / DEFAULT_HIST_BIN_WIDTH) * DEFAULT_HIST_BIN_WIDTH
        high_bound = (
            math.ceil((planned_reserves[level] + max_inflow + 200.0) / DEFAULT_HIST_BIN_WIDTH)
            * DEFAULT_HIST_BIN_WIDTH
        )
        span_val = max(DEFAULT_HIST_BIN_WIDTH, high_bound - low_bound)
        bin_width = DEFAULT_HIST_BIN_WIDTH
        if span_val / bin_width > MAX_HIST_BINS:
            bin_width = max(50.0, math.ceil(span_val / MAX_HIST_BINS))
        hist_bounds.append((low_bound, high_bound, bin_width))

    return _PrecomputedTables(
        planned_reserves=tuple(planned_reserves),
        mandatory_upkeep=tuple(upkeeps),
        recommended_cp=tuple(rec_cps),
        base_cp=tuple(base_cps),
        gear_cp_unit=tuple(gear_units),
        target_enh=tuple(target_enhs),
        enhance_fees=enhance_fees,
        enhance_chances=enhance_chances,
        safe_recovery=tuple(safe_recs),
        stage_params=tuple(stage_params),
        hist_bounds=tuple(hist_bounds),
    )


def _attempt_enhancement(
    rng: random.Random,
    ledger: UnclippedLedger,
    level: int,
    enh: int,
    target_enh: int,
    misses: int,
    tables: _PrecomputedTables | None = None,
) -> tuple[int, int]:
    while enh < target_enh:
        fee = tables.enhance_fees[level][enh] if tables is not None else float(enhance_fee(level, enh))
        if ledger.balance < fee:
            break
        ledger.debit(fee)
        chance = (
            tables.enhance_chances[enh][10 if misses > 10 else misses]
            if tables is not None
            else enhance_chance_bp(enh, misses)
        )
        if rng.randint(1, 10000) <= chance:
            enh += 1
            misses = 0
        else:
            misses += 1
    return enh, misses


def simulate_trajectory(
    rng: random.Random,
    profiles: dict[int, LevelStageProfile],
    config: SimulationConfig,
    tables: _PrecomputedTables | None = None,
) -> tuple[list[tuple[float, bool, bool, float, float]], UnclippedLedger]:
    """Simulate one Lv1..70 career using a signed, unclipped ledger."""
    tbl = tables if tables is not None else _precompute_tables(profiles, config)
    ledger = UnclippedLedger(balance=tbl.planned_reserves[MIN_LEVEL])
    enh = 0
    misses = 0
    records: list[tuple[float, bool, bool, float, float]] = []
    for level in range(MIN_LEVEL, MAX_LEVEL + 1):
        profile = profiles[level]
        gold_mult = config.gold_multiplier_by_level.get(level, 1.0)
        for _ in range(CLEARS_PER_LEVEL):
            ledger.credit(_draw_clear_gold(rng, profile, gold_mult))
        enh, misses = _attempt_enhancement(
            rng, ledger, level, enh, tbl.target_enh[level], misses, tbl
        )
        upkeep = tbl.mandatory_upkeep[level]
        ledger.debit(upkeep)
        cp = tbl.base_cp[level] + enh * tbl.gear_cp_unit[level]
        rec_cp = tbl.recommended_cp[level]
        bal = ledger.balance
        gold_def = upkeep - bal if bal < upkeep else 0.0
        cp_def = rec_cp - cp if cp < rec_cp else 0.0
        deadlock = (bal < upkeep) and (cp < rec_cp) and ((bal + tbl.safe_recovery[level]) < upkeep)
        records.append((bal, ledger.is_bankrupt, deadlock, gold_def, cp_def))
        if level < MAX_LEVEL:
            next_reserve = tbl.planned_reserves[level + 1]
            if ledger.balance > next_reserve:
                ledger.debit(ledger.balance - next_reserve)
    return records, ledger


def percentile(sorted_values: list[float], q: float) -> float:
    """Linear-interpolated percentile matching standard R-7 definition."""
    if not sorted_values:
        raise ValueError("Cannot compute percentile of empty sequence")
    if len(sorted_values) == 1:
        return float(sorted_values[0])
    pos = (len(sorted_values) - 1) * q
    low = int(pos)
    high = min(low + 1, len(sorted_values) - 1)
    frac = pos - low
    return sorted_values[low] + frac * (sorted_values[high] - sorted_values[low])


def merge_cliff_intervals(
    level_stats: list[dict[str, float | int]],
    threshold: float = DEFAULT_CLIFF_THRESHOLD,
) -> list[dict[str, float | int]]:
    """Merge adjacent levels with deadlock_rate > threshold into cliff intervals."""
    intervals: list[dict[str, float | int]] = []
    bucket: list[dict[str, float | int]] = []
    for entry in level_stats:
        if float(entry["deadlock_rate"]) > threshold:
            bucket.append(entry)
        elif bucket:
            intervals.append(_summarize_interval(bucket))
            bucket = []
    if bucket:
        intervals.append(_summarize_interval(bucket))
    return intervals


def _summarize_interval(bucket: list[dict[str, float | int]]) -> dict[str, float | int]:
    peak = max(bucket, key=lambda item: float(item["deadlock_rate"]))
    total_affected = sum(int(item["deadlock_count"]) for item in bucket)
    weighted_gold = sum(
        float(item["mean_gold_deficit"]) * int(item["deadlock_count"]) for item in bucket
    )
    weighted_cp = sum(
        float(item["mean_cp_deficit"]) * int(item["deadlock_count"]) for item in bucket
    )
    mean_gold_def = weighted_gold / total_affected if total_affected > 0 else 0.0
    mean_cp_def = weighted_cp / total_affected if total_affected > 0 else 0.0
    return {
        "start_level": int(bucket[0]["level"]),
        "end_level": int(bucket[-1]["level"]),
        "peak_level": int(peak["level"]),
        "peak_deadlock_rate": round(float(peak["deadlock_rate"]), 6),
        "peak_affected_samples": int(peak["deadlock_count"]),
        "total_deadlock_events": total_affected,
        "mean_gold_deficit": round(mean_gold_def, 2),
        "mean_cp_deficit": round(mean_cp_def, 2),
    }


def _aggregate_level_stats(
    level: int,
    histogram: FixedHistogram,
    min_gold: float,
    bankrupt_count: int,
    deadlock_count: int,
    dl_gold_sum: float,
    dl_cp_sum: float,
    iterations: int,
) -> dict[str, float | int]:
    mean_gold_def = dl_gold_sum / deadlock_count if deadlock_count > 0 else 0.0
    mean_cp_def = dl_cp_sum / deadlock_count if deadlock_count > 0 else 0.0
    return {
        "level": level,
        "p05_gold": round(histogram.quantile(0.05), 2),
        "p50_gold": round(histogram.quantile(0.50), 2),
        "p95_gold": round(histogram.quantile(0.95), 2),
        "min_gold": round(min_gold, 2),
        "bankruptcy_count": bankrupt_count,
        "bankruptcy_rate": round(bankrupt_count / iterations, 6),
        "deadlock_count": deadlock_count,
        "deadlock_rate": round(deadlock_count / iterations, 6),
        "mean_gold_deficit": round(mean_gold_def, 2),
        "mean_cp_deficit": round(mean_cp_def, 2),
    }


class _LevelAccumulator:
    """O(1)-memory streaming accumulator with 70 FixedHistograms and exact scalar sums."""

    __slots__ = (
        "shard_id",
        "histograms",
        "min_gold",
        "bankrupt_counts",
        "deadlock_counts",
        "dl_gold_sum",
        "dl_cp_sum",
        "bankrupt_runs",
        "deadlock_runs",
        "global_min",
        "worker_rss_mb",
    )

    def __init__(
        self,
        hist_bounds: tuple[tuple[float, float, float], ...],
        shard_id: int = 0,
    ) -> None:
        n_levels = len(hist_bounds)
        self.shard_id = shard_id
        self.histograms = [
            FixedHistogram(low, high, bw) for low, high, bw in hist_bounds
        ]
        self.min_gold = [math.inf] * n_levels
        self.bankrupt_counts = [0] * n_levels
        self.deadlock_counts = [0] * n_levels
        self.dl_gold_sum = [0.0] * n_levels
        self.dl_cp_sum = [0.0] * n_levels
        self.bankrupt_runs = 0
        self.deadlock_runs = 0
        self.global_min = math.inf
        self.worker_rss_mb = 0.0

    def add(
        self,
        records: list[tuple[float, bool, bool, float, float]],
        ledger: UnclippedLedger,
    ) -> None:
        if ledger.min_balance < self.global_min:
            self.global_min = ledger.min_balance
        if ledger.bankruptcy_events > 0:
            self.bankrupt_runs += 1
        hit_deadlock = False
        for idx, (bal, is_bankrupt, deadlock, g_def, c_def) in enumerate(records):
            self.histograms[idx].add(bal)
            if bal < self.min_gold[idx]:
                self.min_gold[idx] = bal
            if is_bankrupt:
                self.bankrupt_counts[idx] += 1
            if deadlock:
                hit_deadlock = True
                self.deadlock_counts[idx] += 1
                self.dl_gold_sum[idx] += g_def
                self.dl_cp_sum[idx] += c_def
        if hit_deadlock:
            self.deadlock_runs += 1

    def merge(self, other: _LevelAccumulator) -> None:
        if other.global_min < self.global_min:
            self.global_min = other.global_min
        self.bankrupt_runs += other.bankrupt_runs
        self.deadlock_runs += other.deadlock_runs
        if other.worker_rss_mb > self.worker_rss_mb:
            self.worker_rss_mb = other.worker_rss_mb
        for idx in range(len(self.histograms)):
            self.histograms[idx].merge(other.histograms[idx])
            if other.min_gold[idx] < self.min_gold[idx]:
                self.min_gold[idx] = other.min_gold[idx]
            self.bankrupt_counts[idx] += other.bankrupt_counts[idx]
            self.deadlock_counts[idx] += other.deadlock_counts[idx]
            self.dl_gold_sum[idx] += other.dl_gold_sum[idx]
            self.dl_cp_sum[idx] += other.dl_cp_sum[idx]


def _current_rss_mb() -> float:
    """Return peak resident set size in MiB for the current process."""
    usage = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    divisor = 1024.0 * 1024.0 if sys.platform == "darwin" else 1024.0
    return float(usage) / divisor


def _split_iterations(total: int, logical_shards: int) -> list[int]:
    """Split total iterations into deterministic per-shard counts."""
    effective = min(max(1, logical_shards), total)
    base, extra = divmod(total, effective)
    return [base + (1 if idx < extra else 0) for idx in range(effective)]


def _execute_shard(task: _ShardTask) -> _LevelAccumulator:
    """Run one logical shard with inline SplitMix64 and O(1) streaming aggregation."""
    tbl = task.tables
    acc = _LevelAccumulator(tbl.hist_bounds, shard_id=task.shard_id)

    histograms = acc.histograms
    min_gold = acc.min_gold
    bankrupt_counts = acc.bankrupt_counts
    deadlock_counts = acc.deadlock_counts
    dl_gold_sum = acc.dl_gold_sum
    dl_cp_sum = acc.dl_cp_sum
    enhance_chances = tbl.enhance_chances

    level_steps = tuple(
        (
            level - MIN_LEVEL,
            tbl.stage_params[level][1],
            (tbl.stage_params[level][2] + tbl.stage_params[level][3] * tbl.stage_params[level][0])
            * tbl.stage_params[level][4],
            tbl.stage_params[level][3] * tbl.stage_params[level][4],
            tbl.stage_params[level][4] != 0.0,
            tbl.target_enh[level],
            tbl.enhance_fees[level],
            tbl.mandatory_upkeep[level],
            tbl.base_cp[level],
            tbl.gear_cp_unit[level],
            tbl.recommended_cp[level],
            tbl.safe_recovery[level],
            tbl.planned_reserves[level + 1] if level < MAX_LEVEL else math.inf,
            histograms[level - MIN_LEVEL].min_val,
            1.0 / histograms[level - MIN_LEVEL].bin_width,
            len(histograms[level - MIN_LEVEL].bins),
            histograms[level - MIN_LEVEL].bins,
        )
        for level in range(MIN_LEVEL, MAX_LEVEL + 1)
    )

    gamma = GOLDEN_GAMMA
    mask64 = MASK64
    mask32 = MASK32
    mul1 = MIX_MUL_1
    mul2 = MIX_MUL_2
    u32_to_jitter = _U32_TO_JITTER
    init_reserve = tbl.planned_reserves[MIN_LEVEL]
    clears_seq = tuple(range(CLEARS_PER_LEVEL))

    state = task.seed & mask64
    global_min = math.inf
    bankrupt_runs = 0
    deadlock_runs = 0

    for _ in range(task.iterations):
        bal = init_reserve
        traj_min = bal
        bankrupt_any = False
        deadlock_any = False
        enh = 0
        misses = 0

        for (
            idx,
            span,
            base_low_scaled,
            draw_prob_scaled,
            has_gold,
            t_enh,
            lvl_fees,
            upkeep,
            b_cp,
            g_unit,
            rec_cp,
            safe_rec,
            next_res,
            h_min,
            h_inv_bw,
            h_len,
            h_bins,
        ) in level_steps:
            if has_gold:
                for _c in clears_seq:
                    state = (state + gamma) & mask64
                    z = ((state ^ (state >> 30)) * mul1) & mask64
                    z = ((z ^ (z >> 27)) * mul2) & mask64
                    z ^= z >> 31
                    bal += (base_low_scaled + draw_prob_scaled * ((z >> 32) % span)) * (
                        0.92 + (z & mask32) * u32_to_jitter
                    )
            else:
                state = (state + gamma * CLEARS_PER_LEVEL) & mask64

            if enh < t_enh:
                while enh < t_enh:
                    fee = lvl_fees[enh]
                    if bal < fee:
                        break
                    bal -= fee
                    if bal < traj_min:
                        traj_min = bal
                    state = (state + gamma) & mask64
                    z = ((state ^ (state >> 30)) * mul1) & mask64
                    z = ((z ^ (z >> 27)) * mul2) & mask64
                    roll = ((z ^ (z >> 31)) >> 32) % 10000
                    chance = enhance_chances[enh][10 if misses > 10 else misses]
                    if roll < chance:
                        enh += 1
                        misses = 0
                    else:
                        misses += 1

            bal -= upkeep
            if bal < traj_min:
                traj_min = bal
            if bal < 0.0:
                bankrupt_any = True
                bankrupt_counts[idx] += 1

            if bal < min_gold[idx]:
                min_gold[idx] = bal

            if bal < h_min:
                histograms[idx].underflow += 1
            else:
                b_idx = int((bal - h_min) * h_inv_bw)
                if b_idx >= h_len:
                    histograms[idx].overflow += 1
                else:
                    h_bins[b_idx] += 1

            if bal < upkeep:
                cp = b_cp + enh * g_unit
                if cp < rec_cp and (bal + safe_rec) < upkeep:
                    deadlock_any = True
                    deadlock_counts[idx] += 1
                    dl_gold_sum[idx] += upkeep - bal
                    dl_cp_sum[idx] += rec_cp - cp

            if bal > next_res:
                bal = next_res
                if bal < traj_min:
                    traj_min = bal

        if traj_min < global_min:
            global_min = traj_min
        if bankrupt_any:
            bankrupt_runs += 1
        if deadlock_any:
            deadlock_runs += 1

    for h in histograms:
        h.total += task.iterations
    acc.global_min = global_min
    acc.bankrupt_runs = bankrupt_runs
    acc.deadlock_runs = deadlock_runs
    acc.worker_rss_mb = _current_rss_mb()
    return acc


def run_simulation(config: SimulationConfig) -> dict[str, object]:
    """Run Monte Carlo career simulation and return structured cliff report."""
    if config.iterations < 1:
        raise ValueError("iterations must be >= 1")
    if config.cliff_threshold < 0.0 or config.cliff_threshold >= 1.0:
        raise ValueError("cliff_threshold must be in [0.0, 1.0)")
    if config.workers < 1:
        raise ValueError("workers must be >= 1")
    if config.logical_shards < 1:
        raise ValueError("logical_shards must be >= 1")

    t0 = time.perf_counter()
    profiles = load_route_profiles(config.route_tsv)
    tables = _precompute_tables(profiles, config)
    shard_counts = _split_iterations(config.iterations, config.logical_shards)
    tasks = [
        _ShardTask(
            shard_id=shard_id,
            iterations=count,
            seed=derive_shard_seed(config.seed, shard_id, 0),
            tables=tables,
        )
        for shard_id, count in enumerate(shard_counts)
    ]

    if config.workers <= 1 or len(tasks) <= 1:
        shard_results = [_execute_shard(task) for task in tasks]
    else:
        pool_size = min(config.workers, len(tasks))
        with mp.Pool(processes=pool_size) as pool:
            shard_results = pool.map(_execute_shard, tasks)

    shard_results.sort(key=lambda item: item.shard_id)
    acc = shard_results[0]
    for nxt in shard_results[1:]:
        acc.merge(nxt)

    n_levels = MAX_LEVEL - MIN_LEVEL + 1
    level_stats = [
        _aggregate_level_stats(
            MIN_LEVEL + idx,
            acc.histograms[idx],
            acc.min_gold[idx],
            acc.bankrupt_counts[idx],
            acc.deadlock_counts[idx],
            acc.dl_gold_sum[idx],
            acc.dl_cp_sum[idx],
            config.iterations,
        )
        for idx in range(n_levels)
    ]
    cliffs = merge_cliff_intervals(level_stats, config.cliff_threshold)
    elapsed_sec = time.perf_counter() - t0
    peak_rss_mb = max(_current_rss_mb(), acc.worker_rss_mb)
    return _build_report(config, level_stats, cliffs, acc, len(tasks), elapsed_sec, peak_rss_mb)


def _build_report(
    config: SimulationConfig,
    level_stats: list[dict[str, float | int]],
    cliffs: list[dict[str, float | int]],
    acc: _LevelAccumulator,
    effective_shards: int,
    elapsed_seconds: float,
    peak_rss_mb: float,
) -> dict[str, object]:
    max_dl_rate = max(float(item["deadlock_rate"]) for item in level_stats)
    mult_map = {str(k): v for k, v in sorted(config.gold_multiplier_by_level.items())}
    return {
        "config": {
            "iterations": config.iterations,
            "seed": config.seed,
            "cliff_threshold": config.cliff_threshold,
            "daily_fatigue": config.daily_fatigue,
            "gold_multiplier_by_level": mult_map,
            "workers": config.workers,
            "logical_shards": effective_shards,
        },
        "peak_rss_mb": round(peak_rss_mb, 2),
        "elapsed_seconds": round(elapsed_seconds, 3),
        "summary": {
            "levels_simulated": len(level_stats),
            "trajectories_with_bankruptcy": acc.bankrupt_runs,
            "bankruptcy_trajectory_rate": round(acc.bankrupt_runs / config.iterations, 6),
            "trajectories_with_deadlock": acc.deadlock_runs,
            "deadlock_trajectory_rate": round(acc.deadlock_runs / config.iterations, 6),
            "max_level_deadlock_rate": round(max_dl_rate, 6),
            "global_min_balance": round(acc.global_min, 2),
            "cliff_interval_count": len(cliffs),
            "peak_rss_mb": round(peak_rss_mb, 2),
            "elapsed_seconds": round(elapsed_seconds, 3),
        },
        "cliff_intervals": cliffs,
        "levels": level_stats,
    }


def parse_gold_multipliers(entries: list[str] | None) -> dict[int, float]:
    """Parse repeatable LEVEL=MULTIPLIER CLI arguments."""
    result: dict[int, float] = {}
    for raw in entries or ():
        if "=" not in raw:
            raise ValueError(f"Expected LEVEL=MULTIPLIER format, got: {raw!r}")
        level_str, mult_str = raw.split("=", 1)
        level, mult = int(level_str), float(mult_str)
        if not (MIN_LEVEL <= level <= MAX_LEVEL):
            raise ValueError(f"Level must be in {MIN_LEVEL}..{MAX_LEVEL}, got {level}")
        if mult < 0.0:
            raise ValueError(f"Multiplier must be >= 0, got {mult}")
        result[level] = mult
    return result


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="L112 unclipped-ledger cliff detector.")
    parser.add_argument("--iterations", type=int, default=2000)
    parser.add_argument("--seed", type=int, default=112045)
    parser.add_argument("--cliff-threshold", type=float, default=DEFAULT_CLIFF_THRESHOLD)
    parser.add_argument("--gold-mult-level", action="append", default=[])
    parser.add_argument("--daily-fatigue", type=int, default=DEFAULT_DAILY_FATIGUE)
    parser.add_argument("--route-tsv", type=Path, default=DEFAULT_ROUTE_TSV)
    parser.add_argument("--workers", type=int, default=DEFAULT_WORKERS)
    parser.add_argument("--logical-shards", type=int, default=DEFAULT_LOGICAL_SHARDS)
    parser.add_argument("--output", type=Path, default=None)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    config = SimulationConfig(
        iterations=args.iterations,
        seed=args.seed,
        cliff_threshold=args.cliff_threshold,
        gold_multiplier_by_level=parse_gold_multipliers(args.gold_mult_level),
        daily_fatigue=args.daily_fatigue,
        route_tsv=args.route_tsv,
        workers=args.workers,
        logical_shards=args.logical_shards,
    )
    payload = json.dumps(run_simulation(config), indent=2, ensure_ascii=False)
    if args.output is not None:
        args.output.write_text(payload + "\n", encoding="utf-8")
    else:
        print(payload)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
