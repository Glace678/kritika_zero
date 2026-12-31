# 【模块职责】实现 Welford 在线矩、固定桶宽流式直方图、每日等级矩阵及多分片确定性合并。
# 【上游入口与下游输出】l112_career_worker 写入流式采样，l112_career_sim 合并分片并导出分位与摘要。
# 【线程模型与不变量】每个分片独立累加，合并按分片编号严格顺序执行；不留存百万级原始轨迹数组。
# 【安全修改指南】调整分桶宽度或分位插值前须验证单核与四核合并结果严格一致且内存受控。

from __future__ import annotations

from dataclasses import dataclass
import math
from typing import Any


class WelfordStats:
    """Streaming mean/variance accumulator with exact parallel Chan merge."""

    __slots__ = ("count", "mean", "m2", "min_val", "max_val")

    def __init__(self) -> None:
        self.count = 0
        self.mean = 0.0
        self.m2 = 0.0
        self.min_val = math.inf
        self.max_val = -math.inf

    def add(self, value: float) -> None:
        self.count += 1
        delta = value - self.mean
        self.mean += delta / self.count
        self.m2 += delta * (value - self.mean)
        if value < self.min_val:
            self.min_val = value
        if value > self.max_val:
            self.max_val = value

    def merge(self, other: WelfordStats) -> None:
        if other.count == 0:
            return
        if self.count == 0:
            self.count = other.count
            self.mean = other.mean
            self.m2 = other.m2
            self.min_val = other.min_val
            self.max_val = other.max_val
            return
        total = self.count + other.count
        delta = other.mean - self.mean
        self.mean += delta * (other.count / total)
        self.m2 += other.m2 + delta * delta * (self.count * other.count / total)
        self.count = total
        if other.min_val < self.min_val:
            self.min_val = other.min_val
        if other.max_val > self.max_val:
            self.max_val = other.max_val

    def variance(self) -> float:
        if self.count < 2:
            return 0.0
        return max(0.0, self.m2 / (self.count - 1))

    def std(self) -> float:
        return math.sqrt(self.variance())

    def to_dict(self) -> dict[str, float | int]:
        return {
            "count": self.count,
            "mean": self.mean,
            "std": self.std(),
            "min": 0.0 if self.count == 0 else self.min_val,
            "max": 0.0 if self.count == 0 else self.max_val,
        }


class FixedHistogram:
    """Fixed-width streaming histogram with O(1) update and exact parallel merge."""

    __slots__ = ("min_val", "max_val", "bin_width", "bins", "underflow", "overflow", "total")

    def __init__(self, min_val: float, max_val: float, bin_width: float) -> None:
        if bin_width <= 0 or max_val <= min_val:
            raise ValueError("Invalid histogram bounds or bin_width")
        self.min_val = float(min_val)
        self.max_val = float(max_val)
        self.bin_width = float(bin_width)
        num_bins = int(math.ceil((self.max_val - self.min_val) / self.bin_width))
        self.bins = [0] * max(1, num_bins)
        self.underflow = 0
        self.overflow = 0
        self.total = 0

    def add(self, value: float) -> None:
        self.total += 1
        if value < self.min_val:
            self.underflow += 1
            return
        idx = int((value - self.min_val) / self.bin_width)
        if idx >= len(self.bins):
            self.overflow += 1
            return
        self.bins[idx] += 1

    def merge(self, other: FixedHistogram) -> None:
        if len(self.bins) != len(other.bins):
            raise ValueError("Cannot merge histograms with different bin counts")
        self.underflow += other.underflow
        self.overflow += other.overflow
        self.total += other.total
        bins = self.bins
        obins = other.bins
        for idx in range(len(bins)):
            bins[idx] += obins[idx]

    def quantile(self, prob: float) -> float:
        if self.total == 0:
            return 0.0
        target = prob * self.total
        cum = self.underflow
        if cum >= target:
            return self.min_val
        for idx, count in enumerate(self.bins):
            prev = cum
            cum += count
            if cum >= target and count > 0:
                frac = (target - prev) / count
                return self.min_val + (idx + frac) * self.bin_width
        return self.max_val

    def quantiles_dict(self, probs: tuple[float, ...] = (0.05, 0.50, 0.95)) -> dict[str, float]:
        return {f"p{int(round(p * 100)):02d}": self.quantile(p) for p in probs}


def discrete_quantile(counts: list[int], total: int, prob: float, base_index: int = 0) -> int:
    """Exact discrete quantile from an integer frequency array."""
    if total <= 0:
        return base_index
    target = prob * total
    cum = 0
    for idx, count in enumerate(counts):
        cum += count
        if cum >= target:
            return base_index + idx
    return base_index + len(counts) - 1


@dataclass
class ShardAggregate:
    """Compact per-shard streaming summary merged deterministically across workers."""

    shard_id: int
    class_name: str
    careers: int
    completed: int
    insolvencies: int
    fatigue_deadlocks: int
    level_stalls: int
    combat_power_stalls: int
    inflow_stats: WelfordStats
    sink_stats: WelfordStats
    net_balance_stats: WelfordStats
    stones_stats: WelfordStats
    cap_days_stats: WelfordStats
    inflow_hist: FixedHistogram
    sink_hist: FixedHistogram
    net_balance_hist: FixedHistogram
    band_inflow: list[WelfordStats]
    band_sink: list[WelfordStats]
    band_net_balance: list[WelfordStats]
    band_wallet: list[WelfordStats]
    band_elective_gap: list[WelfordStats]
    band_stones: list[WelfordStats]
    band_loot_wait: list[WelfordStats]
    cap_day_counts: list[int]
    daily_level_counts: list[list[int]]
    max_observed_day: int
    worker_rss_mb: float = 0.0

    def merge(self, other: ShardAggregate) -> None:
        self.careers += other.careers
        self.completed += other.completed
        self.insolvencies += other.insolvencies
        self.fatigue_deadlocks += other.fatigue_deadlocks
        self.level_stalls += other.level_stalls
        self.combat_power_stalls += other.combat_power_stalls
        self.inflow_stats.merge(other.inflow_stats)
        self.sink_stats.merge(other.sink_stats)
        self.net_balance_stats.merge(other.net_balance_stats)
        self.stones_stats.merge(other.stones_stats)
        self.cap_days_stats.merge(other.cap_days_stats)
        self.inflow_hist.merge(other.inflow_hist)
        self.sink_hist.merge(other.sink_hist)
        self.net_balance_hist.merge(other.net_balance_hist)
        self._merge_bands(other)
        self._merge_days(other)
        if other.worker_rss_mb > self.worker_rss_mb:
            self.worker_rss_mb = other.worker_rss_mb

    def _merge_bands(self, other: ShardAggregate) -> None:
        for idx in range(len(self.band_inflow)):
            self.band_inflow[idx].merge(other.band_inflow[idx])
            self.band_sink[idx].merge(other.band_sink[idx])
            self.band_net_balance[idx].merge(other.band_net_balance[idx])
            self.band_wallet[idx].merge(other.band_wallet[idx])
            self.band_elective_gap[idx].merge(other.band_elective_gap[idx])
            self.band_stones[idx].merge(other.band_stones[idx])
            self.band_loot_wait[idx].merge(other.band_loot_wait[idx])

    def _merge_days(self, other: ShardAggregate) -> None:
        if other.max_observed_day > self.max_observed_day:
            self.max_observed_day = other.max_observed_day
        for day_idx in range(len(self.cap_day_counts)):
            self.cap_day_counts[day_idx] += other.cap_day_counts[day_idx]
        for day_idx in range(len(self.daily_level_counts)):
            dst = self.daily_level_counts[day_idx]
            src = other.daily_level_counts[day_idx]
            for lvl in range(len(dst)):
                dst[lvl] += src[lvl]

    def daily_level_curve(self) -> list[dict[str, int]]:
        curve: list[dict[str, int]] = []
        limit = min(self.max_observed_day, len(self.daily_level_counts) - 1)
        for day in range(1, limit + 1):
            counts = self.daily_level_counts[day]
            total = sum(counts)
            if total <= 0:
                continue
            curve.append(
                {
                    "day": day,
                    "p05": discrete_quantile(counts, total, 0.05, 0),
                    "p50": discrete_quantile(counts, total, 0.50, 0),
                    "p95": discrete_quantile(counts, total, 0.95, 0),
                }
            )
        return curve

    def cap_days_distribution(self) -> dict[str, Any]:
        total = sum(self.cap_day_counts)
        histogram = {
            str(day): count
            for day, count in enumerate(self.cap_day_counts)
            if count > 0
        }
        return {
            "mean": self.cap_days_stats.mean,
            "std": self.cap_days_stats.std(),
            "p05": discrete_quantile(self.cap_day_counts, total, 0.05, 0),
            "p50": discrete_quantile(self.cap_day_counts, total, 0.50, 0),
            "p95": discrete_quantile(self.cap_day_counts, total, 0.95, 0),
            "histogram": histogram,
        }

    def band_reports(self, milestones: tuple[int, ...]) -> list[dict[str, Any]]:
        rows: list[dict[str, Any]] = []
        prev_lvl = 1
        for idx, milestone in enumerate(milestones):
            mean_in = self.band_inflow[idx].mean
            mean_out = self.band_sink[idx].mean
            net_share = (mean_in - mean_out) / mean_in if mean_in > 0 else 0.0
            rows.append(
                {
                    "band": idx,
                    "levelRange": f"{prev_lvl}-{milestone}",
                    "meanInflow": mean_in,
                    "meanSink": mean_out,
                    "meanNetGold": self.band_net_balance[idx].mean,
                    "meanWallet": self.band_wallet[idx].mean,
                    "netShare": net_share,
                    "meanElectiveGap": self.band_elective_gap[idx].mean,
                    "meanStonesRemaining": self.band_stones[idx].mean,
                    "meanLootWait": self.band_loot_wait[idx].mean,
                }
            )
            prev_lvl = milestone + 1
        return rows


def create_empty_aggregate(
    shard_id: int, class_name: str, hist_cfg: dict[str, Any], max_days: int
) -> ShardAggregate:
    num_bands = 4
    return ShardAggregate(
        shard_id=shard_id,
        class_name=class_name,
        careers=0,
        completed=0,
        insolvencies=0,
        fatigue_deadlocks=0,
        level_stalls=0,
        combat_power_stalls=0,
        inflow_stats=WelfordStats(),
        sink_stats=WelfordStats(),
        net_balance_stats=WelfordStats(),
        stones_stats=WelfordStats(),
        cap_days_stats=WelfordStats(),
        inflow_hist=FixedHistogram(
            0.0, float(hist_cfg["inflowMaxValue"]), float(hist_cfg["inflowBinWidth"])
        ),
        sink_hist=FixedHistogram(
            0.0, float(hist_cfg["sinkMaxValue"]), float(hist_cfg["sinkBinWidth"])
        ),
        net_balance_hist=FixedHistogram(
            float(hist_cfg["netBalanceMinValue"]),
            float(hist_cfg["netBalanceMaxValue"]),
            float(hist_cfg["netBalanceBinWidth"]),
        ),
        band_inflow=[WelfordStats() for _ in range(num_bands)],
        band_sink=[WelfordStats() for _ in range(num_bands)],
        band_net_balance=[WelfordStats() for _ in range(num_bands)],
        band_wallet=[WelfordStats() for _ in range(num_bands)],
        band_elective_gap=[WelfordStats() for _ in range(num_bands)],
        band_stones=[WelfordStats() for _ in range(num_bands)],
        band_loot_wait=[WelfordStats() for _ in range(num_bands)],
        cap_day_counts=[0] * (max_days + 1),
        daily_level_counts=[[0] * 71 for _ in range(max_days + 1)],
        max_observed_day=1,
    )
