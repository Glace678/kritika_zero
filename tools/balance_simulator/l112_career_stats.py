# 【模块职责】实现 Welford 在线矩、固定桶宽流式直方图、每日等级矩阵及多分片确定性合并。
# 【上游入口与下游输出】l112_career_worker 写入流式采样，l112_career_sim 合并分片并导出分位与摘要。
# 【线程模型与不变量】每个分片独立累加，合并按分片编号严格顺序执行；不留存百万级原始轨迹数组。
# 【安全修改指南】调整分桶宽度或分位插值前须验证单核与四核合并结果严格一致且内存受控。

from __future__ import annotations

from dataclasses import dataclass
import math
from pathlib import Path
import sys
from typing import Any

_SIM_DIR = Path(__file__).resolve().parent
if str(_SIM_DIR) not in sys.path:
    sys.path.insert(0, str(_SIM_DIR))

from l112_cliff_detector import (  # noqa: E402
    DEFAULT_CLIFF_THRESHOLD,
    MAX_LEVEL,
    MIN_LEVEL,
    merge_cliff_intervals,
)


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
    unclipped_balance_stats: WelfordStats
    unclipped_min_balance_stats: WelfordStats
    unclipped_balance_hist: FixedHistogram
    unclipped_bankruptcies: int
    elective_gap_careers: int
    band_unclipped_balance: list[WelfordStats]
    band_unclipped_bankrupt_count: list[int]
    band_elective_gap_count: list[int]
    cliff_samples: int
    cliff_deadlock_runs: int
    cliff_bankrupt_runs: int
    cliff_global_min_balance: float
    level_deadlock_counts: list[int]
    level_bankrupt_counts: list[int]
    level_gold_deficit_sum: list[float]
    level_cp_deficit_sum: list[float]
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
        self.unclipped_balance_stats.merge(other.unclipped_balance_stats)
        self.unclipped_min_balance_stats.merge(other.unclipped_min_balance_stats)
        self.unclipped_balance_hist.merge(other.unclipped_balance_hist)
        self.unclipped_bankruptcies += other.unclipped_bankruptcies
        self.elective_gap_careers += other.elective_gap_careers
        self._merge_bands(other)
        self._merge_days(other)
        self._merge_cliff(other)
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
            self.band_unclipped_balance[idx].merge(other.band_unclipped_balance[idx])
            self.band_unclipped_bankrupt_count[idx] += other.band_unclipped_bankrupt_count[idx]
            self.band_elective_gap_count[idx] += other.band_elective_gap_count[idx]

    def _merge_cliff(self, other: ShardAggregate) -> None:
        self.cliff_samples += other.cliff_samples
        self.cliff_deadlock_runs += other.cliff_deadlock_runs
        self.cliff_bankrupt_runs += other.cliff_bankrupt_runs
        if other.cliff_global_min_balance < self.cliff_global_min_balance:
            self.cliff_global_min_balance = other.cliff_global_min_balance
        for idx in range(len(self.level_deadlock_counts)):
            self.level_deadlock_counts[idx] += other.level_deadlock_counts[idx]
            self.level_bankrupt_counts[idx] += other.level_bankrupt_counts[idx]
            self.level_gold_deficit_sum[idx] += other.level_gold_deficit_sum[idx]
            self.level_cp_deficit_sum[idx] += other.level_cp_deficit_sum[idx]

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
            band_n = max(1, self.band_elective_gap[idx].count)
            ubal = self.band_unclipped_balance[idx]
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
                    "electiveGapCount": self.band_elective_gap_count[idx],
                    "electiveGapRate": self.band_elective_gap_count[idx] / band_n,
                    "meanUnclippedBalance": ubal.mean,
                    "minUnclippedBalance": 0.0 if ubal.count == 0 else ubal.min_val,
                    "unclippedBankruptCount": self.band_unclipped_bankrupt_count[idx],
                    "unclippedBankruptcyRate": self.band_unclipped_bankrupt_count[idx] / band_n,
                    "meanStonesRemaining": self.band_stones[idx].mean,
                    "meanLootWait": self.band_loot_wait[idx].mean,
                }
            )
            prev_lvl = milestone + 1
        return rows

    def unclipped_ledger_summary(self, milestones: tuple[int, ...]) -> dict[str, Any]:
        total = max(1, self.careers)
        min_st, fin_st = self.unclipped_min_balance_stats, self.unclipped_balance_stats
        by_band = [
            {
                "band": row["band"],
                "levelRange": row["levelRange"],
                "meanUnclippedBalance": row["meanUnclippedBalance"],
                "minUnclippedBalance": row["minUnclippedBalance"],
                "unclippedBankruptCount": row["unclippedBankruptCount"],
                "unclippedBankruptcyRate": row["unclippedBankruptcyRate"],
                "electiveGapCount": row["electiveGapCount"],
                "electiveGapRate": row["electiveGapRate"],
                "meanElectiveGap": row["meanElectiveGap"],
            }
            for row in self.band_reports(milestones)
        ]
        return {
            "meanFinalBalance": fin_st.mean,
            "stdFinalBalance": fin_st.std(),
            "minFinalBalance": 0.0 if fin_st.count == 0 else fin_st.min_val,
            "maxFinalBalance": 0.0 if fin_st.count == 0 else fin_st.max_val,
            "minBalance": 0.0 if min_st.count == 0 else min_st.min_val,
            "meanMinBalance": min_st.mean,
            "quantiles": self.unclipped_balance_hist.quantiles_dict(),
            "bankruptCareers": self.unclipped_bankruptcies,
            "bankruptcyRate": self.unclipped_bankruptcies / total,
            "electiveGapCareers": self.elective_gap_careers,
            "electiveGapCareerRate": self.elective_gap_careers / total,
            "byBand": by_band,
        }

    def cliff_report(
        self, threshold: float = DEFAULT_CLIFF_THRESHOLD
    ) -> tuple[list[dict[str, float | int]], dict[str, Any]]:
        samples = self.cliff_samples
        if samples <= 0:
            return [], {
                "samples": 0, "threshold": threshold, "deadlockRuns": 0,
                "deadlockRunRate": 0.0, "bankruptRuns": 0, "bankruptRunRate": 0.0,
                "maxLevelDeadlockRate": 0.0, "globalMinBalance": 0.0, "cliffIntervalCount": 0,
            }
        level_rows: list[dict[str, float | int]] = []
        max_dl_rate = 0.0
        for idx, dl_cnt in enumerate(self.level_deadlock_counts):
            rate = dl_cnt / samples
            if rate > max_dl_rate:
                max_dl_rate = rate
            mean_g = self.level_gold_deficit_sum[idx] / dl_cnt if dl_cnt > 0 else 0.0
            mean_c = self.level_cp_deficit_sum[idx] / dl_cnt if dl_cnt > 0 else 0.0
            level_rows.append({
                "level": MIN_LEVEL + idx,
                "deadlock_count": dl_cnt,
                "deadlock_rate": round(rate, 6),
                "bankruptcy_count": self.level_bankrupt_counts[idx],
                "bankruptcy_rate": round(self.level_bankrupt_counts[idx] / samples, 6),
                "mean_gold_deficit": round(mean_g, 2),
                "mean_cp_deficit": round(mean_c, 2),
            })
        intervals = merge_cliff_intervals(level_rows, threshold=threshold)
        global_min = 0.0 if math.isinf(self.cliff_global_min_balance) else self.cliff_global_min_balance
        summary = {
            "samples": samples,
            "threshold": threshold,
            "deadlockRuns": self.cliff_deadlock_runs,
            "deadlockRunRate": round(self.cliff_deadlock_runs / samples, 6),
            "bankruptRuns": self.cliff_bankrupt_runs,
            "bankruptRunRate": round(self.cliff_bankrupt_runs / samples, 6),
            "maxLevelDeadlockRate": round(max_dl_rate, 6),
            "globalMinBalance": round(global_min, 2),
            "cliffIntervalCount": len(intervals),
        }
        return intervals, summary


def _model_snapshot(rep: dict[str, Any]) -> dict[str, Any]:
    sm, uncl = rep["summary"], rep["unclippedLedgerSummary"]
    return {
        "meanInflow": sm["meanInflow"],
        "meanSink": sm["meanSink"],
        "meanRemainingStones": sm["meanRemainingStones"],
        "insolvencies": sm["insolvencies"],
        "unclippedMinBalance": uncl["minBalance"],
        "unclippedBankruptcyRate": uncl["bankruptcyRate"],
        "band3ElectiveGapRate": uncl["byBand"][-1]["electiveGapRate"],
    }


def build_empirical_divergence(
    legacy_report: dict[str, Any], zenith_report: dict[str, Any]
) -> dict[str, Any]:
    """Compare simulated legacy_chain vs zenith_prd career outcomes side-by-side."""
    leg, zen = _model_snapshot(legacy_report), _model_snapshot(zenith_report)
    return {
        "legacyChain": leg,
        "zenithPrd": zen,
        "deltas": {
            "meanSinkDelta": zen["meanSink"] - leg["meanSink"],
            "meanRemainingStonesDelta": zen["meanRemainingStones"] - leg["meanRemainingStones"],
            "unclippedMinBalanceDelta": zen["unclippedMinBalance"] - leg["unclippedMinBalance"],
            "unclippedBankruptcyRateDelta": zen["unclippedBankruptcyRate"] - leg["unclippedBankruptcyRate"],
            "band3ElectiveGapRateDelta": zen["band3ElectiveGapRate"] - leg["band3ElectiveGapRate"],
        },
    }


def create_empty_aggregate(
    shard_id: int, class_name: str, hist_cfg: dict[str, Any], max_days: int
) -> ShardAggregate:
    nb, nl = 4, MAX_LEVEL - MIN_LEVEL + 1
    in_h = FixedHistogram(0.0, float(hist_cfg["inflowMaxValue"]), float(hist_cfg["inflowBinWidth"]))
    sk_h = FixedHistogram(0.0, float(hist_cfg["sinkMaxValue"]), float(hist_cfg["sinkBinWidth"]))
    nb_h = FixedHistogram(
        float(hist_cfg["netBalanceMinValue"]),
        float(hist_cfg["netBalanceMaxValue"]),
        float(hist_cfg["netBalanceBinWidth"]),
    )
    ub_h = FixedHistogram(
        float(hist_cfg.get("unclippedBalanceMinValue", -60000.0)),
        float(hist_cfg.get("unclippedBalanceMaxValue", 50000.0)),
        float(hist_cfg.get("unclippedBalanceBinWidth", 250.0)),
    )
    return ShardAggregate(
        shard_id=shard_id, class_name=class_name, careers=0, completed=0, insolvencies=0,
        fatigue_deadlocks=0, level_stalls=0, combat_power_stalls=0,
        inflow_stats=WelfordStats(), sink_stats=WelfordStats(), net_balance_stats=WelfordStats(),
        stones_stats=WelfordStats(), cap_days_stats=WelfordStats(),
        inflow_hist=in_h, sink_hist=sk_h, net_balance_hist=nb_h,
        band_inflow=[WelfordStats() for _ in range(nb)],
        band_sink=[WelfordStats() for _ in range(nb)],
        band_net_balance=[WelfordStats() for _ in range(nb)],
        band_wallet=[WelfordStats() for _ in range(nb)],
        band_elective_gap=[WelfordStats() for _ in range(nb)],
        band_stones=[WelfordStats() for _ in range(nb)],
        band_loot_wait=[WelfordStats() for _ in range(nb)],
        cap_day_counts=[0] * (max_days + 1),
        daily_level_counts=[[0] * 71 for _ in range(max_days + 1)],
        max_observed_day=1,
        unclipped_balance_stats=WelfordStats(), unclipped_min_balance_stats=WelfordStats(),
        unclipped_balance_hist=ub_h, unclipped_bankruptcies=0, elective_gap_careers=0,
        band_unclipped_balance=[WelfordStats() for _ in range(nb)],
        band_unclipped_bankrupt_count=[0] * nb, band_elective_gap_count=[0] * nb,
        cliff_samples=0, cliff_deadlock_runs=0, cliff_bankrupt_runs=0,
        cliff_global_min_balance=math.inf,
        level_deadlock_counts=[0] * nl, level_bankrupt_counts=[0] * nl,
        level_gold_deficit_sum=[0.0] * nl, level_cp_deficit_sum=[0.0] * nl,
    )
