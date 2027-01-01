# 【模块职责】验证 l112_career_sim 统一接入双强化模式、非裁剪账本与分级断崖检测的端到端契约。
# 【上游入口与下游输出】支持 pytest 与纯标准库 python3 -m unittest 运行；只读消费仓库数据源。
# 【线程模型与不变量】固定种子验证跨核位一致、1% 基线对齐、Zenith PRD 赤字暴露及 Lv45 断崖锁定。
# 【安全修改指南】不得放宽 1% 基线误差或 0.1% 断崖阈值；所有临时输出均写入 TemporaryDirectory。

from __future__ import annotations

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SIM_DIR = Path(__file__).resolve().parent
REPO_ROOT = SIM_DIR.parents[1]
if str(SIM_DIR) not in sys.path:
    sys.path.insert(0, str(SIM_DIR))

from l112_career_sim import main as sim_main  # noqa: E402
from l112_career_sim import run_simulation  # noqa: E402
from l112_career_sources import load_scenario  # noqa: E402
from l112_enhance_models import ZENITH_CAP, get_enhance_model  # noqa: E402


class L112UnifiedPipelineTest(unittest.TestCase):
    def test_load_scenario_reuses_enhance_models_for_both_modes(self) -> None:
        leg = load_scenario(REPO_ROOT, enhance_model="legacy_chain")
        zen = load_scenario(REPO_ROOT, enhance_model="zenith_prd")
        self.assertEqual(leg.enhance_model, "legacy_chain")
        self.assertEqual(zen.enhance_model, "zenith_prd")
        self.assertEqual(len(zen.bands[3].enhance_rates[14]), ZENITH_CAP[14])
        self.assertEqual(len(leg.bands[3].enhance_rates[14]), 7)
        self.assertEqual(
            len(zen.bands[2].enhance_rates[8]),
            len(get_enhance_model("zenith_prd").level_chances(8)),
        )
        with self.assertRaises(ValueError):
            load_scenario(REPO_ROOT, enhance_model="invalid_model")

    def test_both_mode_exposes_zenith_deficit_and_preserves_legacy_parity(self) -> None:
        rep = run_simulation(
            REPO_ROOT, profile="ci", careers=4000, seed=93375703,
            workers=4, enhance_model="both",
        )
        self.assertEqual(rep["enhanceModel"], "both")
        self.assertTrue(rep["allParityPassed"])
        self.assertTrue(rep["cliffGatePassed"])
        self.assertEqual(rep["cliffIntervals"], [])

        leg = rep["models"]["legacy_chain"]
        zen = rep["models"]["zenith_prd"]
        self.assertEqual(leg["summary"]["insolvencies"], 0)
        self.assertLessEqual(leg["parity"]["meanInflowRelativeError"], 0.01)
        self.assertLessEqual(leg["parity"]["meanSinkRelativeError"], 0.01)

        zen_uncl = zen["unclippedLedgerSummary"]
        self.assertGreater(zen_uncl["byBand"][3]["electiveGapRate"], 0.99)
        self.assertLess(zen_uncl["minBalance"], 0.0)
        self.assertGreater(zen_uncl["bankruptcyRate"], 0.5)

        div = rep["enhanceDivergence"]
        self.assertLess(div["deltas"]["meanRemainingStonesDelta"], -20.0)
        self.assertLess(div["deltas"]["unclippedMinBalanceDelta"], -20000.0)
        self.assertIn("analytical", rep["enhanceDivergenceSummary"])
        self.assertIn("empirical", rep["enhanceDivergenceSummary"])

    def test_lv45_gold_halving_pinpoints_exact_cliff_and_fails_gate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "lv45_report.json"
            rc = sim_main([
                "--profile", "ci", "--careers", "2000", "--seed", "93375703",
                "--workers", "2", "--gold-mult-level", "45=0.5",
                "--cliff-threshold", "0.001", "--output", str(out_path),
            ])
            self.assertEqual(rc, 2)
            payload = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertFalse(payload["cliffGatePassed"])
            self.assertEqual(payload["goldMultByLevel"], {"45": 0.5})
            cliffs = payload["cliffIntervals"]
            self.assertEqual(len(cliffs), 1)
            self.assertEqual(cliffs[0]["start_level"], 45)
            self.assertEqual(cliffs[0]["end_level"], 45)
            self.assertEqual(cliffs[0]["peak_level"], 45)
            self.assertGreater(cliffs[0]["peak_deadlock_rate"], 0.001)

    def test_cross_worker_bit_exact_determinism_on_all_new_fields(self) -> None:
        rep1 = run_simulation(
            REPO_ROOT, profile="ci", careers=1000, seed=93375703, workers=1,
            enhance_model="both", cliff_threshold=0.001, gold_mult_by_level={45: 0.5},
        )
        rep4 = run_simulation(
            REPO_ROOT, profile="ci", careers=1000, seed=93375703, workers=4,
            enhance_model="both", cliff_threshold=0.001, gold_mult_by_level={45: 0.5},
        )
        for key in (
            "unclippedLedgerSummary",
            "cliffSummary",
            "cliffIntervals",
            "enhanceDivergence",
            "enhanceDivergenceSummary",
        ):
            self.assertEqual(rep1[key], rep4[key], f"Mismatch on key {key}")

    def test_cli_both_mode_subprocess_succeeds_on_baseline(self) -> None:
        proc = subprocess.run(
            [
                sys.executable, str(SIM_DIR / "l112_career_sim.py"),
                "--profile", "ci", "--careers", "1000", "--seed", "93375703",
                "--workers", "2", "--enhance-model", "both",
            ],
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        data = json.loads(proc.stdout)
        self.assertEqual(data["enhanceModel"], "both")
        self.assertTrue(data["allParityPassed"])
        self.assertTrue(data["cliffGatePassed"])
        self.assertGreater(
            data["models"]["zenith_prd"]["unclippedLedgerSummary"]["byBand"][3]["electiveGapRate"],
            0.99,
        )


if __name__ == "__main__":
    unittest.main()
