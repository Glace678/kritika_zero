# 【模块职责】验证非裁剪负余额账本、组合死档判定、基线健康度及 Lv45 金币砍半变异门禁。
# 【上游入口与下游输出】通过 pytest 调用 l112_cliff_detector，检验断崖定位与防静默假绿契约。
# 【线程模型与不变量】变异倍率仅在内存夹具中注入，严禁改动仓库内任何原版配置或成长曲线。
# 【安全修改指南】新增回归断言须保持固定随机种子可复现，不得放宽 0.1% 默认断崖阈值。
"""Regression tests for L112 unclipped-ledger cliff detector and Lv45 mutation gate."""

from __future__ import annotations

import json
from pathlib import Path
import sys

import pytest

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from tools.balance_simulator.l112_cliff_detector import (
    DEFAULT_CLIFF_THRESHOLD,
    MAX_LEVEL,
    LevelStageProfile,
    SimulationConfig,
    UnclippedLedger,
    evaluate_deadlock,
    main as cli_main,
    mandatory_upkeep,
    merge_cliff_intervals,
    recommended_stage_cp,
    run_simulation,
)


def test_unclipped_ledger_preserves_negative_balance_and_counts_bankruptcy() -> None:
    """Negative balances must never be clamped with max(0, ...)."""
    ledger = UnclippedLedger(balance=100.0)
    assert not ledger.is_bankrupt
    assert ledger.bankruptcy_events == 0

    after_first = ledger.debit(260.0)
    assert after_first == pytest.approx(-160.0)
    assert ledger.balance == pytest.approx(-160.0)
    assert ledger.min_balance == pytest.approx(-160.0)
    assert ledger.is_bankrupt is True
    assert ledger.bankruptcy_events == 1

    after_second = ledger.debit(40.0)
    assert after_second == pytest.approx(-200.0)
    assert ledger.min_balance == pytest.approx(-200.0)
    assert ledger.bankruptcy_events == 2

    ledger.credit(250.0)
    assert ledger.balance == pytest.approx(50.0)
    assert ledger.is_bankrupt is False
    assert ledger.min_balance == pytest.approx(-200.0)
    assert ledger.total_inflow == pytest.approx(250.0)
    assert ledger.total_outflow == pytest.approx(300.0)


def test_zero_gold_multiplier_exposes_real_negative_balances_without_clamping() -> None:
    """Simulating zero stage gold must produce negative balances and bankruptcy events."""
    zero_gold = {lvl: 0.0 for lvl in range(1, MAX_LEVEL + 1)}
    config = SimulationConfig(
        iterations=50,
        seed=2026045,
        gold_multiplier_by_level=zero_gold,
    )
    report = run_simulation(config)
    summary = report["summary"]
    assert summary["global_min_balance"] < 0.0
    assert summary["trajectories_with_bankruptcy"] == 50
    assert summary["bankruptcy_trajectory_rate"] == pytest.approx(1.0)
    lv45 = report["levels"][44]
    assert lv45["level"] == 45
    assert lv45["p05_gold"] < 0.0
    assert lv45["bankruptcy_count"] == 50


def test_deadlock_predicate_requires_all_three_conditions() -> None:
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
    assert deadlock is True
    assert g_def == pytest.approx(120.0)
    assert c_def == pytest.approx(80.0)

    # Sufficient CP -> NOT deadlock even if gold is low
    deadlock_cp_ok, _, _ = evaluate_deadlock(
        balance=upkeep - 120.0,
        combat_power=rec_cp + 10.0,
        level=45,
        profile=profile,
        remaining_fatigue=12,
    )
    assert deadlock_cp_ok is False

    # Sufficient fatigue to farm safe stage -> NOT deadlock
    deadlock_fatigue_ok, _, _ = evaluate_deadlock(
        balance=upkeep - 120.0,
        combat_power=rec_cp - 80.0,
        level=45,
        profile=profile,
        remaining_fatigue=60,
    )
    assert deadlock_fatigue_ok is False

    # Sufficient gold -> NOT deadlock
    deadlock_gold_ok, _, _ = evaluate_deadlock(
        balance=upkeep + 5.0,
        combat_power=rec_cp - 80.0,
        level=45,
        profile=profile,
        remaining_fatigue=0,
    )
    assert deadlock_gold_ok is False


def test_merge_cliff_intervals_uses_strict_threshold_and_merges_adjacent_levels() -> None:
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
    assert len(intervals) == 2
    assert intervals[0]["start_level"] == 11
    assert intervals[0]["end_level"] == 12
    assert intervals[0]["peak_level"] == 12
    assert intervals[0]["peak_deadlock_rate"] == pytest.approx(0.005)
    assert intervals[1]["start_level"] == 45
    assert intervals[1]["end_level"] == 45
    assert intervals[1]["peak_affected_samples"] == 250


def test_baseline_healthy_route_has_zero_deadlock_and_no_cliff_intervals() -> None:
    """Healthy baseline route must keep deadlock_rate <= 0.1% (0.00%) across Lv1..70."""
    config = SimulationConfig(iterations=2000, seed=112045)
    report = run_simulation(config)
    summary = report["summary"]
    assert summary["levels_simulated"] == MAX_LEVEL
    assert summary["max_level_deadlock_rate"] == 0.0
    assert summary["trajectories_with_deadlock"] == 0
    assert summary["trajectories_with_bankruptcy"] == 0
    assert report["cliff_intervals"] == []
    for entry in report["levels"]:
        assert entry["p05_gold"] <= entry["p50_gold"] <= entry["p95_gold"]
        assert entry["deadlock_rate"] <= DEFAULT_CLIFF_THRESHOLD


def test_lv45_gold_halving_mutation_pinpoints_lv45_cliff_interval() -> None:
    """Halving Lv45 dungeon gold yield must trigger a reproducible cliff containing Lv45."""
    config = SimulationConfig(
        iterations=2000,
        seed=112045,
        gold_multiplier_by_level={45: 0.5},
    )
    report = run_simulation(config)
    cliffs = report["cliff_intervals"]
    assert len(cliffs) >= 1

    lv45_intervals = [
        interval for interval in cliffs if interval["start_level"] <= 45 <= interval["end_level"]
    ]
    assert len(lv45_intervals) == 1
    lv45_cliff = lv45_intervals[0]
    assert lv45_cliff["peak_deadlock_rate"] > DEFAULT_CLIFF_THRESHOLD
    assert lv45_cliff["peak_affected_samples"] > 0
    assert lv45_cliff["mean_gold_deficit"] > 0.0
    assert lv45_cliff["mean_cp_deficit"] > 0.0

    lv45_stats = report["levels"][44]
    assert lv45_stats["level"] == 45
    assert lv45_stats["deadlock_rate"] > DEFAULT_CLIFF_THRESHOLD
    assert lv45_stats["deadlock_count"] == lv45_cliff["peak_affected_samples"]

    # Verify determinism with identical seed
    repeat = run_simulation(config)
    assert repeat["cliff_intervals"] == cliffs


def test_cli_threshold_override_and_json_export(tmp_path: Path) -> None:
    """CLI supports --cliff-threshold override and writes structured JSON output."""
    out_file = tmp_path / "l112_lv45_mutation.json"
    exit_code = cli_main(
        [
            "--iterations",
            "1000",
            "--seed",
            "112045",
            "--cliff-threshold",
            "0.002",
            "--gold-mult-level",
            "45=0.5",
            "--output",
            str(out_file),
        ]
    )
    assert exit_code == 0
    data = json.loads(out_file.read_text(encoding="utf-8"))
    assert data["config"]["cliff_threshold"] == pytest.approx(0.002)
    assert data["config"]["gold_multiplier_by_level"] == {"45": 0.5}
    assert any(
        interval["start_level"] <= 45 <= interval["end_level"]
        for interval in data["cliff_intervals"]
    )
