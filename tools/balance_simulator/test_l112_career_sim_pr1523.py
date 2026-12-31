# 【模块职责】验证 L112 百万级职业生涯仿真引擎的全部 10 项专项能力、基线误差、疲劳重置与多核一致性。
# 【上游入口与下游输出】通过 pytest 运行；调用 l112_career_sim 及子模块，不修改任何仓库存量文件。
# 【线程模型与不变量】所有测试使用只读数据源与固定种子，输出仅写临时目录 tmp_path。
# 【安全修改指南】不得放宽 1.0% 基线误差或删除负向变异用例；新增能力须同步补充断言。

from __future__ import annotations

import json
import math
from pathlib import Path
import subprocess
import sys

SIM_DIR = Path(__file__).resolve().parent
REPO_ROOT = SIM_DIR.parents[1]
if str(SIM_DIR) not in sys.path:
    sys.path.insert(0, str(SIM_DIR))

from l112_career_sim import main as sim_main  # noqa: E402
from l112_career_sim import run_simulation, split_even_counts  # noqa: E402
from l112_career_sources import (  # noqa: E402
    build_enhancement_tables,
    compute_class_combat_power,
    compute_reference_cap_days,
    enhance_chance,
    enhance_fee,
    load_scenario,
)
from l112_career_stats import FixedHistogram, WelfordStats  # noqa: E402
from l112_career_worker import advance_fatigue  # noqa: E402
from l112_splitmix64 import SplitMix64, derive_shard_seed  # noqa: E402

EXPECTED_16_CLASSES = (
    "WARRIOR",
    "GLADIBERSERKER",
    "GIGONGSA",
    "DOOMBLADE",
    "MAGICGUNNER",
    "DARKSTALKER",
    "ARCHITECT",
    "ICEMAGICIAN",
    "THIEF",
    "RIPPER",
    "ASSASSIN",
    "MISTRESSOFFENRIR",
    "F_SCYTHE_00",
    "F_SCYTHE_01",
    "F_SCYTHE_02",
    "F_SCYTHE_03",
)


def test_readonly_sources_and_16_classes_loaded() -> None:
    scenario = load_scenario(REPO_ROOT)
    assert len(scenario.bands) == 4
    assert sum(len(group) for group in scenario.band_clears) == 79
    assert scenario.benchmark.seed == 93375703
    assert len(scenario.xp_curve) == 69
    assert scenario.class_order == EXPECTED_16_CLASSES
    for cls_name in EXPECTED_16_CLASSES:
        profile = scenario.classes[cls_name]
        assert profile.stat_at("AttackPower", 1) == 10.0
        assert profile.stat_at("AttackPower", 70) == 10.0 + 4.0 * 69


def test_solo_economy_and_enhancement_chain_parity() -> None:
    assert enhance_fee(15, 0) == 40
    assert enhance_fee(70, 14) == 10 + 2 * 70 + 5 * 14 * 14
    assert enhance_chance(0, 0) == 10000
    assert enhance_chance(14, 0) == 4120
    assert enhance_chance(20, 0) == 1800
    expected_worst = [(15, 3, 5, 250), (35, 6, 15, 2125), (55, 9, 28, 7585), (70, 15, 66, 40595)]
    for item_lvl, target, worst_att, worst_gold in expected_worst:
        fees, rates = build_enhancement_tables(item_lvl, target)
        assert sum(len(r) for r in rates) == worst_att
        assert sum(fees[i] * len(rates[i]) for i in range(target)) == worst_gold


def test_splitmix64_determinism_and_shard_seeds() -> None:
    rng_a = SplitMix64(93375703)
    rng_b = SplitMix64(93375703)
    seq_a = [rng_a.next_int_range(10, 50) for _ in range(128)]
    seq_b = [rng_b.next_int_range(10, 50) for _ in range(128)]
    assert seq_a == seq_b
    assert all(10 <= val < 50 for val in seq_a)
    seeds = {derive_shard_seed(93375703, idx, 0) for idx in range(32)}
    assert len(seeds) == 32
    assert derive_shard_seed(93375703, 0, 0) != derive_shard_seed(93375703, 0, 1)


def test_streaming_welford_and_histogram_parallel_merge() -> None:
    full = WelfordStats()
    part_a = WelfordStats()
    part_b = WelfordStats()
    hist_a = FixedHistogram(0.0, 1000.0, 10.0)
    hist_b = FixedHistogram(0.0, 1000.0, 10.0)
    for idx in range(1, 1001):
        val = float(idx)
        full.add(val)
        if idx <= 400:
            part_a.add(val)
            hist_a.add(val)
        else:
            part_b.add(val)
            hist_b.add(val)
    part_a.merge(part_b)
    hist_a.merge(hist_b)
    assert math.isclose(part_a.mean, full.mean, rel_tol=1e-12)
    assert math.isclose(part_a.variance(), full.variance(), rel_tol=1e-12)
    assert abs(hist_a.quantile(0.50) - 500.0) <= 10.0
    assert abs(hist_a.quantile(0.95) - 950.0) <= 10.0


def test_fatigue_consumption_vip_priority_reset_and_deadlock() -> None:
    daily_counts = [[0] * 71 for _ in range(10)]
    day, base_sp, mem_sp, ok = advance_fatigue(1, 65, 0, 70, 10, 8, 20, daily_counts, 10)
    assert ok and day == 1 and base_sp == 70 and mem_sp == 3
    day, base_sp, mem_sp, ok = advance_fatigue(day, base_sp, mem_sp, 70, 10, 8, 21, daily_counts, 10)
    assert ok and day == 2 and base_sp == 8 and mem_sp == 0
    assert daily_counts[1][21] == 2
    _, _, _, ok_deadlock = advance_fatigue(1, 0, 0, 70, 0, 75, 1, daily_counts, 10)
    assert not ok_deadlock


def test_cross_worker_exact_determinism() -> None:
    rep1 = run_simulation(REPO_ROOT, profile="ci", careers=2000, seed=93375703, workers=1)
    rep2 = run_simulation(REPO_ROOT, profile="ci", careers=2000, seed=93375703, workers=2)
    rep4 = run_simulation(REPO_ROOT, profile="ci", careers=2000, seed=93375703, workers=4)
    for key in ("meanInflow", "meanSink", "netShare", "meanRemainingStones", "capDays"):
        assert rep1["summary"][key] == rep2["summary"][key] == rep4["summary"][key]
    assert rep1["summary"]["dailyLevelCurve"] == rep4["summary"]["dailyLevelCurve"]


def test_benchmark_parity_within_one_percent_and_zero_failures() -> None:
    rep = run_simulation(REPO_ROOT, profile="ci", careers=50000, seed=93375703, workers=4)
    assert rep["allParityPassed"] is True
    assert rep["parity"]["meanInflowRelativeError"] <= 0.01
    assert rep["parity"]["meanSinkRelativeError"] <= 0.01
    assert rep["parity"]["capDaysP50RelativeError"] <= 0.01
    assert rep["parity"]["capDaysP95RelativeError"] <= 0.01
    assert rep["summary"]["insolvencies"] == 0
    assert rep["summary"]["fatigueDeadlocks"] == 0
    assert rep["summary"]["levelStalls"] == 0
    assert rep["summary"]["combatPowerStalls"] == 0
    assert rep["peakRssMb"] <= 256.0
    assert rep["elapsedSeconds"] < 5.0


def test_all_16_classes_independent_reports() -> None:
    rep = run_simulation(
        REPO_ROOT, profile="ci", careers=3200, seed=93375703, workers=4, classes_spec="all"
    )
    assert rep["classesCount"] == 16
    assert rep["allParityPassed"] is True
    assert set(rep["classes"].keys()) == set(EXPECTED_16_CLASSES)
    for cls_name in EXPECTED_16_CLASSES:
        cls_rep = rep["classes"][cls_name]
        assert cls_rep["careers"] == 200
        assert cls_rep["completed"] == 200
        assert len(cls_rep["dailyLevelCurve"]) >= 2
        assert cls_rep["dailyLevelCurve"][-1]["p50"] == 70
        assert len(cls_rep["bands"]) == 4
        assert cls_rep["capDays"]["p50"] == rep["fatigueConfig"]["referenceCapDays"]


def test_negative_mutations_detect_deadlock_and_combat_power_stall() -> None:
    rep_deadlock = run_simulation(
        REPO_ROOT, profile="ci", careers=200, seed=93375703, workers=1,
        fatigue_base_max=2, band_costs=[10, 10, 10, 10],
    )
    assert rep_deadlock["summary"]["fatigueDeadlocks"] == 200
    assert rep_deadlock["allParityPassed"] is False

    rep_cp = run_simulation(
        REPO_ROOT, profile="ci", careers=200, seed=93375703, workers=1,
        power_thresholds=[99999.0, 99999.0, 99999.0, 99999.0],
    )
    assert rep_cp["summary"]["combatPowerStalls"] == 200
    assert rep_cp["summary"]["completed"] == 0


def test_cli_entrypoint_exit_codes_and_json_export(tmp_path: Path) -> None:
    out_file = tmp_path / "ci_report.json"
    exit_code = sim_main([
        "--profile", "ci", "--careers", "2000", "--seed", "93375703",
        "--workers", "2", "--output", str(out_file),
    ])
    assert exit_code == 0
    payload = json.loads(out_file.read_text(encoding="utf-8"))
    assert payload["allParityPassed"] is True
    assert payload["totalCareers"] == 2000

    fail_code = sim_main([
        "--profile", "ci", "--careers", "200", "--seed", "93375703",
        "--workers", "1", "--fatigue-base-max", "1", "--output", str(tmp_path / "fail.json"),
    ])
    assert fail_code != 0


def test_helper_invariants_and_subprocess_cli() -> None:
    assert sum(split_even_counts(50000, 16)) == 50000
    scenario = load_scenario(REPO_ROOT)
    ref_days = compute_reference_cap_days(scenario.band_clears, 70, 0, [4, 5, 6, 8])
    assert ref_days == 8
    cp_warrior = compute_class_combat_power(
        scenario.classes["WARRIOR"], 70, 15, scenario.config["combatPower"]
    )
    cp_mistress = compute_class_combat_power(
        scenario.classes["MISTRESSOFFENRIR"], 70, 15, scenario.config["combatPower"]
    )
    assert cp_mistress > cp_warrior
    proc = subprocess.run(
        [sys.executable, str(SIM_DIR / "l112_career_sim.py"),
         "--profile", "ci", "--careers", "400", "--seed", "93375703", "--workers", "2"],
        capture_output=True, text=True, check=False,
    )
    assert proc.returncode == 0
    parsed = json.loads(proc.stdout)
    assert parsed["allParityPassed"] is True
