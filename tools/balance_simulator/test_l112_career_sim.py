# 【模块职责】验证非裁剪负余额账本、组合死档判定、基线健康度、Lv45 金币砍半变异门禁及流式分片多核确定性。
# 【上游入口与下游输出】通过标准库 unittest 与 pytest 兼容调用 l112_cliff_detector，检验断崖定位、分位误差与内存上限契约。
# 【线程模型与不变量】变异倍率仅在内存夹具中注入，严禁改动仓库内任何原版配置或成长曲线；同种子单核/四核结果严格一致。
# 【安全修改指南】新增回归断言须保持纯标准库零第三方依赖与固定随机种子可复现，不得放宽 0.1% 默认断崖阈值。
"""Regression tests for L112 unclipped-ledger cliff detector and Lv45 mutation gate."""

from __future__ import annotations

import json
from pathlib import Path
import random
import sys
import tempfile
import unittest

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from tools.balance_simulator.l112_cliff_detector import (
    DEFAULT_CLIFF_THRESHOLD,
    MAX_LEVEL,
    LevelStageProfile,
    SimulationConfig,
    UnclippedLedger,
    _LevelAccumulator,
    _precompute_tables,
    evaluate_deadlock,
    load_route_profiles,
    main as cli_main,
    mandatory_upkeep,
    merge_cliff_intervals,
    recommended_stage_cp,
    run_simulation,
    simulate_trajectory,
)


class L112CliffDetectorTest(unittest.TestCase):
    """Pure-stdlib unittest suite (also 100% pytest-compatible) for l112_cliff_detector."""

    def test_unclipped_ledger_preserves_negative_balance_and_counts_bankruptcy(self) -> None:
        """Negative balances must never be clamped with max(0, ...)."""
        ledger = UnclippedLedger(balance=100.0)
        self.assertFalse(ledger.is_bankrupt)
        self.assertEqual(ledger.bankruptcy_events, 0)

        after_first = ledger.debit(260.0)
        self.assertAlmostEqual(after_first, -160.0, places=6)
        self.assertAlmostEqual(ledger.balance, -160.0, places=6)
        self.assertAlmostEqual(ledger.min_balance, -160.0, places=6)
        self.assertTrue(ledger.is_bankrupt)
        self.assertEqual(ledger.bankruptcy_events, 1)

        after_second = ledger.debit(40.0)
        self.assertAlmostEqual(after_second, -200.0, places=6)
        self.assertAlmostEqual(ledger.min_balance, -200.0, places=6)
        self.assertEqual(ledger.bankruptcy_events, 2)

        ledger.credit(250.0)
        self.assertAlmostEqual(ledger.balance, 50.0, places=6)
        self.assertFalse(ledger.is_bankrupt)
        self.assertAlmostEqual(ledger.min_balance, -200.0, places=6)
        self.assertAlmostEqual(ledger.total_inflow, 250.0, places=6)
        self.assertAlmostEqual(ledger.total_outflow, 300.0, places=6)

        with self.assertRaises(ValueError):
            ledger.credit(-1.0)
        with self.assertRaises(ValueError):
            ledger.debit(-1.0)

    def test_zero_gold_multiplier_exposes_real_negative_balances_without_clamping(self) -> None:
        """Simulating zero stage gold must produce negative balances and bankruptcy events."""
        zero_gold = {lvl: 0.0 for lvl in range(1, MAX_LEVEL + 1)}
        config = SimulationConfig(
            iterations=50,
            seed=2026045,
            gold_multiplier_by_level=zero_gold,
        )
        report = run_simulation(config)
        summary = report["summary"]
        self.assertLess(summary["global_min_balance"], 0.0)
        self.assertEqual(summary["trajectories_with_bankruptcy"], 50)
        self.assertAlmostEqual(summary["bankruptcy_trajectory_rate"], 1.0, places=6)
        lv45 = report["levels"][44]
        self.assertEqual(lv45["level"], 45)
        self.assertLess(lv45["p05_gold"], 0.0)
        self.assertEqual(lv45["bankruptcy_count"], 50)

    def test_deadlock_predicate_requires_all_three_conditions(self) -> None:
        """Deadlock requires upkeep shortfall AND CP deficit AND insufficient safe fatigue."""
        profile = LevelStageProfile(
            level=45,
            stage="Ep06Stage01",
            low=606,
            high=634,
            probability=0.35,
            draws=1,
            bonus=288,
            band_multiplier=0.8065,
        )
        upkeep = mandatory_upkeep(45)
        rec_cp = recommended_stage_cp(45)

        # All three conditions met -> deadlock
        deadlock, g_def, c_def = evaluate_deadlock(
            balance=upkeep - 120.0,
            combat_power=rec_cp - 80.0,
            level=45,
            profile=profile,
            remaining_fatigue=12,
        )
        self.assertTrue(deadlock)
        self.assertAlmostEqual(g_def, 120.0, places=6)
        self.assertAlmostEqual(c_def, 80.0, places=6)

        # Sufficient CP -> NOT deadlock even if gold is low
        deadlock_cp_ok, _, _ = evaluate_deadlock(
            balance=upkeep - 120.0,
            combat_power=rec_cp + 10.0,
            level=45,
            profile=profile,
            remaining_fatigue=12,
        )
        self.assertFalse(deadlock_cp_ok)

        # Sufficient fatigue to farm safe stage -> NOT deadlock
        deadlock_fatigue_ok, _, _ = evaluate_deadlock(
            balance=upkeep - 120.0,
            combat_power=rec_cp - 80.0,
            level=45,
            profile=profile,
            remaining_fatigue=60,
        )
        self.assertFalse(deadlock_fatigue_ok)

        # Sufficient gold -> NOT deadlock
        deadlock_gold_ok, _, _ = evaluate_deadlock(
            balance=upkeep + 5.0,
            combat_power=rec_cp - 80.0,
            level=45,
            profile=profile,
            remaining_fatigue=0,
        )
        self.assertFalse(deadlock_gold_ok)

    def test_merge_cliff_intervals_uses_strict_threshold_and_merges_adjacent_levels(self) -> None:
        """Levels strictly exceeding threshold are merged into contiguous intervals."""
        synthetic = [
            {
                "level": 10, "deadlock_rate": 0.001, "deadlock_count": 1,
                "mean_gold_deficit": 10.0, "mean_cp_deficit": 20.0,
            },
            {
                "level": 11, "deadlock_rate": 0.002, "deadlock_count": 2,
                "mean_gold_deficit": 30.0, "mean_cp_deficit": 40.0,
            },
            {
                "level": 12, "deadlock_rate": 0.005, "deadlock_count": 5,
                "mean_gold_deficit": 50.0, "mean_cp_deficit": 60.0,
            },
            {
                "level": 13, "deadlock_rate": 0.0, "deadlock_count": 0,
                "mean_gold_deficit": 0.0, "mean_cp_deficit": 0.0,
            },
            {
                "level": 45, "deadlock_rate": 0.25, "deadlock_count": 250,
                "mean_gold_deficit": 140.0, "mean_cp_deficit": 95.0,
            },
        ]
        intervals = merge_cliff_intervals(synthetic, threshold=DEFAULT_CLIFF_THRESHOLD)
        self.assertEqual(len(intervals), 2)
        self.assertEqual(intervals[0]["start_level"], 11)
        self.assertEqual(intervals[0]["end_level"], 12)
        self.assertEqual(intervals[0]["peak_level"], 12)
        self.assertAlmostEqual(intervals[0]["peak_deadlock_rate"], 0.005, places=6)
        self.assertEqual(intervals[1]["start_level"], 45)
        self.assertEqual(intervals[1]["end_level"], 45)
        self.assertEqual(intervals[1]["peak_affected_samples"], 250)

    def test_baseline_healthy_route_has_zero_deadlock_and_no_cliff_intervals(self) -> None:
        """Healthy baseline route must keep deadlock_rate <= 0.1% (0.00%) across Lv1..70."""
        config = SimulationConfig(iterations=2000, seed=112045)
        report = run_simulation(config)
        summary = report["summary"]
        self.assertEqual(summary["levels_simulated"], MAX_LEVEL)
        self.assertEqual(summary["max_level_deadlock_rate"], 0.0)
        self.assertEqual(summary["trajectories_with_deadlock"], 0)
        self.assertEqual(summary["trajectories_with_bankruptcy"], 0)
        self.assertEqual(report["cliff_intervals"], [])
        for entry in report["levels"]:
            self.assertLessEqual(entry["p05_gold"], entry["p50_gold"])
            self.assertLessEqual(entry["p50_gold"], entry["p95_gold"])
            self.assertLessEqual(entry["deadlock_rate"], DEFAULT_CLIFF_THRESHOLD)

    def test_lv45_gold_halving_mutation_pinpoints_lv45_cliff_interval(self) -> None:
        """Halving Lv45 dungeon gold yield must trigger a reproducible cliff containing Lv45."""
        config = SimulationConfig(
            iterations=2000,
            seed=112045,
            gold_multiplier_by_level={45: 0.5},
        )
        report = run_simulation(config)
        cliffs = report["cliff_intervals"]
        self.assertGreaterEqual(len(cliffs), 1)

        lv45_intervals = [
            interval for interval in cliffs if interval["start_level"] <= 45 <= interval["end_level"]
        ]
        self.assertEqual(len(lv45_intervals), 1)
        lv45_cliff = lv45_intervals[0]
        self.assertGreater(lv45_cliff["peak_deadlock_rate"], DEFAULT_CLIFF_THRESHOLD)
        self.assertGreater(lv45_cliff["peak_affected_samples"], 0)
        self.assertGreater(lv45_cliff["mean_gold_deficit"], 0.0)
        self.assertGreater(lv45_cliff["mean_cp_deficit"], 0.0)

        lv45_stats = report["levels"][44]
        self.assertEqual(lv45_stats["level"], 45)
        self.assertGreater(lv45_stats["deadlock_rate"], DEFAULT_CLIFF_THRESHOLD)
        self.assertEqual(lv45_stats["deadlock_count"], lv45_cliff["peak_affected_samples"])

        # Verify determinism with identical seed
        repeat = run_simulation(config)
        self.assertEqual(repeat["cliff_intervals"], cliffs)

    def test_cli_threshold_override_and_json_export(self) -> None:
        """CLI supports --cliff-threshold, --workers, and writes structured JSON output."""
        with tempfile.TemporaryDirectory() as tmp_dir:
            out_file = Path(tmp_dir) / "l112_lv45_mutation.json"
            exit_code = cli_main(
                [
                    "--iterations",
                    "1000",
                    "--seed",
                    "112045",
                    "--workers",
                    "2",
                    "--cliff-threshold",
                    "0.002",
                    "--gold-mult-level",
                    "45=0.5",
                    "--output",
                    str(out_file),
                ]
            )
            self.assertEqual(exit_code, 0)
            data = json.loads(out_file.read_text(encoding="utf-8"))
            self.assertAlmostEqual(data["config"]["cliff_threshold"], 0.002, places=6)
            self.assertEqual(data["config"]["gold_multiplier_by_level"], {"45": 0.5})
            self.assertEqual(data["config"]["workers"], 2)
            self.assertIn("peak_rss_mb", data)
            self.assertTrue(
                any(
                    interval["start_level"] <= 45 <= interval["end_level"]
                    for interval in data["cliff_intervals"]
                )
            )

    def test_streaming_histogram_quantile_bound_and_exact_scalars(self) -> None:
        """FixedHistogram quantiles stay within <= 50 gold and scalar metrics are exact."""
        config = SimulationConfig(iterations=500, seed=112045, gold_multiplier_by_level={45: 0.5})
        profiles = load_route_profiles(config.route_tsv)
        tables = _precompute_tables(profiles, config)
        acc = _LevelAccumulator(tables.hist_bounds)
        rng = random.Random(config.seed)
        raw_balances: list[list[float]] = [[] for _ in range(MAX_LEVEL)]
        raw_dl_gold: list[list[float]] = [[] for _ in range(MAX_LEVEL)]
        raw_dl_cp: list[list[float]] = [[] for _ in range(MAX_LEVEL)]

        for _ in range(config.iterations):
            records, ledger = simulate_trajectory(rng, profiles, config, tables)
            acc.add(records, ledger)
            for idx, (bal, _b, dl, g_def, c_def) in enumerate(records):
                raw_balances[idx].append(bal)
                if dl:
                    raw_dl_gold[idx].append(g_def)
                    raw_dl_cp[idx].append(c_def)

        for idx in range(MAX_LEVEL):
            ordered = sorted(raw_balances[idx])
            hist = acc.histograms[idx]
            self.assertLessEqual(hist.bin_width, 50.0)
            self.assertEqual(hist.underflow, 0)
            self.assertEqual(hist.overflow, 0)
            self.assertAlmostEqual(acc.min_gold[idx], ordered[0], places=9)
            self.assertEqual(acc.deadlock_counts[idx], len(raw_dl_gold[idx]))
            if raw_dl_gold[idx]:
                self.assertAlmostEqual(acc.dl_gold_sum[idx], sum(raw_dl_gold[idx]), places=9)
                self.assertAlmostEqual(acc.dl_cp_sum[idx], sum(raw_dl_cp[idx]), places=9)
            for q in (0.05, 0.50, 0.95):
                k = max(0, min(len(ordered) - 1, int(q * len(ordered) + 0.999999) - 1))
                self.assertLessEqual(abs(hist.quantile(q) - ordered[k]), hist.bin_width)

    def test_cross_worker_exact_determinism(self) -> None:
        """--workers 1 and --workers 4 must produce strictly identical metrics for same seed."""
        rep1 = run_simulation(
            SimulationConfig(
                iterations=10000,
                seed=112045,
                workers=1,
                gold_multiplier_by_level={45: 0.5},
            )
        )
        rep4 = run_simulation(
            SimulationConfig(
                iterations=10000,
                seed=112045,
                workers=4,
                gold_multiplier_by_level={45: 0.5},
            )
        )
        self.assertEqual(rep1["cliff_intervals"], rep4["cliff_intervals"])
        self.assertEqual(rep1["levels"], rep4["levels"])
        for key in (
            "trajectories_with_bankruptcy",
            "bankruptcy_trajectory_rate",
            "trajectories_with_deadlock",
            "deadlock_trajectory_rate",
            "max_level_deadlock_rate",
            "global_min_balance",
            "cliff_interval_count",
        ):
            self.assertEqual(rep1["summary"][key], rep4["summary"][key])

    def test_50k_streaming_sharding_speed_memory_and_lv45_pinpoint(self) -> None:
        """50,000-iteration CI scan completes in < 15s, <= 64 MB RSS, and pinpoints Lv45."""
        report = run_simulation(
            SimulationConfig(
                iterations=50000,
                seed=112045,
                workers=4,
                gold_multiplier_by_level={45: 0.5},
            )
        )
        self.assertLess(report["elapsed_seconds"], 15.0)
        self.assertLessEqual(report["peak_rss_mb"], 64.0)
        cliffs = report["cliff_intervals"]
        self.assertEqual(len(cliffs), 1)
        self.assertEqual(cliffs[0]["start_level"], 45)
        self.assertEqual(cliffs[0]["end_level"], 45)
        self.assertGreater(cliffs[0]["peak_deadlock_rate"], DEFAULT_CLIFF_THRESHOLD)


if __name__ == "__main__":
    unittest.main()
