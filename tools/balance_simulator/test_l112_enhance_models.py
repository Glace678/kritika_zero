# 【模块职责】验证 L112 双模式强化模型的解析期望、费用源校验、50k 蒙特卡洛收敛与 CLI 报告。
# 【上游入口与下游输出】由 pytest 或 unittest 执行；覆盖 l112_enhance_models 与 l112_enhance_sim。
# 【线程模型与不变量】固定随机种子且只读仓内基线文件；不修改任何 Java 服务端或 Lua 源码。
# 【安全修改指南】断言阈值受任务验收标准约束（解析 < 0.01%，50k 采样 <= 1.0%），禁止放宽。
"""Unit and Monte Carlo convergence tests for L112 dual-mode enhancement engine."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

_HERE = Path(__file__).resolve().parent
_REPO_ROOT = _HERE.parents[1]
if str(_HERE) not in sys.path:
    sys.path.insert(0, str(_HERE))

from l112_enhance_models import (
    DEFAULT_MILESTONES,
    LEGACY_CHAIN_MODEL,
    ZENITH_PRD_MODEL,
    ZENITH_CAP,
    ZENITH_TARGET,
    LegacyChainEnhanceModel,
    build_divergence_summary,
    compute_level_moments,
    compute_milestone_moments,
    milestone_key,
    solo_enhance_chance_bp,
    solo_enhance_fee,
    validate_enhance_fee_config,
)
from l112_enhance_sim import main as sim_main
from l112_enhance_sim import run_simulation_report, simulate_milestone

BENCHMARK_PATH = _REPO_ROOT / "docs/phase10/economy/economy_benchmark.json"
RESOURCE_MINIMAL_LUA = _REPO_ROOT / "resource-minimal/Common/Script/Formula/Enhance.lua"


def _rel_err(actual: float, expected: float) -> float:
    return abs(actual - expected) / expected


class L112EnhanceModelsTest(unittest.TestCase):
    """Verify exact analytical Markov math, fee guards, MC convergence, and CLI outputs."""

    def test_solo_fee_and_chance_formulas(self) -> None:
        self.assertEqual(solo_enhance_fee(15, 0), 40)
        self.assertEqual(solo_enhance_fee(70, 14), 10 + 2 * 70 + 5 * 14 * 14)
        self.assertEqual(solo_enhance_fee(0, -1), solo_enhance_fee(1, 0))
        self.assertEqual(solo_enhance_fee(200, 25), solo_enhance_fee(150, 20))
        self.assertEqual(solo_enhance_chance_bp(0, 0), 10_000)
        self.assertEqual(solo_enhance_chance_bp(14, 0), 4_120)
        self.assertEqual(solo_enhance_chance_bp(20, 0), 1_800)
        self.assertEqual(solo_enhance_chance_bp(14, 6), 10_000)
        self.assertEqual(LEGACY_CHAIN_MODEL.chance(14, 10), 1.0)
        self.assertEqual(LegacyChainEnhanceModel(pity=5).chance(14, 4), 1.0)

    def test_legacy_chain_matches_java_probe_and_benchmark(self) -> None:
        lv70 = compute_milestone_moments(LEGACY_CHAIN_MODEL, 70, 15)
        self.assertLess(_rel_err(lv70.expected_attempts, 21.2207), 1e-4)
        self.assertLess(_rel_err(lv70.expected_gold, 11_822.12), 1e-4)

        benchmark = json.loads(BENCHMARK_PATH.read_text(encoding="utf-8"))["results"]
        for band, chain in zip(benchmark["BAND"], benchmark["CHAIN"]):
            moments = compute_milestone_moments(
                LEGACY_CHAIN_MODEL, int(band["level"]), int(band["target"])
            )
            self.assertLess(_rel_err(moments.expected_attempts, chain["expectedAttempts"]), 1e-4)
            self.assertLess(_rel_err(moments.expected_gold, chain["expectedGold"]), 1e-4)
            self.assertLess(_rel_err(moments.attempt_variance, chain["attemptVariance"]), 1e-4)
            self.assertLess(_rel_err(moments.gold_variance, chain["goldVariance"]), 1e-4)
            self.assertEqual(moments.worst_attempts, int(chain["worstAttempts"]))
            self.assertEqual(moments.worst_gold, int(chain["worstGold"]))

    def test_zenith_prd_matches_java_probe_and_target_invariants(self) -> None:
        for enh, (target, cap) in enumerate(zip(ZENITH_TARGET, ZENITH_CAP)):
            profile = ZENITH_PRD_MODEL.profile(enh)
            self.assertEqual(profile.cap, cap)
            self.assertAlmostEqual(profile.target, target, places=15)
            lvl = compute_level_moments(ZENITH_PRD_MODEL, 70, enh)
            self.assertLess(_rel_err(lvl.expected_attempts, 1.0 / target), 1e-11)
            self.assertAlmostEqual(sum(lvl.pmf), 1.0, places=12)

        lv70 = compute_milestone_moments(ZENITH_PRD_MODEL, 70, 15)
        self.assertLess(_rel_err(lv70.expected_attempts, 50.7988), 1e-4)
        self.assertLess(_rel_err(lv70.expected_gold, 39_544.78), 1e-4)
        self.assertEqual(
            ZENITH_PRD_MODEL.chance(15, 0),
            solo_enhance_chance_bp(15, 0) / 10_000.0,
        )

    def test_divergence_summary_matches_reported_lv70_gap(self) -> None:
        summary = build_divergence_summary()
        lv70 = summary["milestones"]["lv70_to_15"]
        self.assertAlmostEqual(lv70["attempts_rel_diff_pct"], 139.38, delta=0.05)
        self.assertAlmostEqual(lv70["gold_rel_diff_pct"], 234.50, delta=0.05)
        warning = summary["lv55_to_70_extra_cost_warning"]
        self.assertTrue(warning["triggered"])
        self.assertGreater(warning["extra_gold"], 28_000.0)
        self.assertGreater(warning["extra_binding_stones"], 30.0)

    def test_fee_config_rejects_resource_minimal_and_cubic_lua(self) -> None:
        ok = validate_enhance_fee_config()
        self.assertEqual(ok["fee_formula"], "solo_quadratic")
        with self.assertRaises(ValueError):
            validate_enhance_fee_config(fee_formula="vanilla_cubic")
        self.assertTrue(RESOURCE_MINIMAL_LUA.exists())
        with self.assertRaises(ValueError):
            validate_enhance_fee_config(enhance_lua_path=RESOURCE_MINIMAL_LUA)

        with tempfile.TemporaryDirectory() as tmp:
            cubic_utf8 = Path(tmp) / "cubic.lua"
            cubic_utf8.write_text(
                "function GetEnhanceFee(item)\n"
                "  return GetSellPrice(lv, grade, 'EQUIPMENT') * (e*e*e/5 + 10)\n"
                "end\n",
                encoding="utf-8",
            )
            with self.assertRaises(ValueError):
                validate_enhance_fee_config(enhance_lua_path=cubic_utf8)

            valid_solo = Path(tmp) / "solo.lua"
            valid_solo.write_text(
                "function GetEnhanceFee(item)\n"
                "  return 10 + 2 * lv + 5 * e * e\n"
                "end\n",
                encoding="utf-8",
            )
            checked = validate_enhance_fee_config(enhance_lua_path=valid_solo)
            self.assertEqual(checked["lua_source"], str(valid_solo))

    def test_monte_carlo_50k_converges_for_both_models(self) -> None:
        samples = 50_000
        for model_idx, model in enumerate((LEGACY_CHAIN_MODEL, ZENITH_PRD_MODEL)):
            for band_idx, (item_level, target_enh) in enumerate(DEFAULT_MILESTONES):
                mc = simulate_milestone(
                    model,
                    item_level,
                    target_enh,
                    samples=samples,
                    seed=93_375_703 + model_idx * 100_003 + band_idx * 1009,
                )
                self.assertLessEqual(
                    mc.attempts_rel_error,
                    0.01,
                    f"{model.name} {milestone_key(item_level, target_enh)} attempts error",
                )
                self.assertLessEqual(
                    mc.gold_rel_error,
                    0.01,
                    f"{model.name} {milestone_key(item_level, target_enh)} gold error",
                )

    def test_cli_and_report_modes(self) -> None:
        report = run_simulation_report(
            enhance_model="legacy_chain",
            samples=2_000,
            seed=42,
            benchmark_path=BENCHMARK_PATH,
        )
        self.assertEqual(report["enhance_model"], "legacy_chain")
        self.assertIn("legacy_chain", report["models"])
        self.assertNotIn("zenith_prd", report["models"])
        self.assertIn("enhance_divergence_summary", report)
        bench = report["models"]["legacy_chain"]["lv70_to_15"]["benchmark_comparison"]
        self.assertLess(bench["analytical_gold_rel_error"], 1e-4)

        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "both_report.json"
            exit_code = sim_main(
                [
                    "--enhance-model",
                    "both",
                    "--samples",
                    "2000",
                    "--seed",
                    "42",
                    "--output",
                    str(out_path),
                ]
            )
            self.assertEqual(exit_code, 0)
            loaded = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(loaded["enhance_model"], "both")
            self.assertEqual(sorted(loaded["models"].keys()), ["legacy_chain", "zenith_prd"])
            self.assertIn("enhance_divergence_summary", loaded)


if __name__ == "__main__":
    unittest.main()
