# 【模块职责】L114 卡方审计器自动化测试套件，核验卡方精度、5 类概率陷阱 100% 检出、无偏零误报与耗时上限。
# 【上游入口与下游输出】通过 python3 -m unittest tools/balance_simulator/l114_test_drop_pity_audit.py 执行。
# 【线程模型与不变量】仅使用临时目录写测试输出与夹具日志，不修改仓库任何存量文件，全套耗时 <= 8.0s。
# 【安全修改指南】增删陷阱或参考点须同步维护 l114_drop_pity_fixtures.json，严禁放宽 alpha 或吞错。
"""Unit tests and 5-trap verification suite for L114 drop & pity auditor."""

from __future__ import annotations

from bisect import bisect_right
import json
from pathlib import Path
import random
import sys
import tempfile
import time
import unittest
from typing import Any, Dict, List

_THIS_DIR = Path(__file__).resolve().parent
if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

from l114_drop_pity_audit import (
    audit_empirical_log,
    audit_enhancement_prd_pool,
    audit_gacha_board_pools,
    audit_solo_loot_pools,
    audit_weighted_pool,
    benjamini_hochberg,
    chi2_cdf,
    chi2_sf,
    main,
    run_full_audit,
)

REPO_ROOT = _THIS_DIR.parent.parent
FIXTURES_PATH = _THIS_DIR / "l114_drop_pity_fixtures.json"


def _make_weighted_sampler(weights: List[float], rng: random.Random):
    total = sum(weights)
    cum: List[float] = []
    acc = 0.0
    for w in weights:
        acc += w
        cum.append(acc)
    rng_random = rng.random
    last = len(weights) - 1

    def _draw() -> int:
        idx = bisect_right(cum, rng_random() * total)
        return idx if idx <= last else last

    return _draw


def _make_lcg_lsb_sampler(a: int, c: int, m: int, seed: int):
    state = [seed]

    def _draw() -> int:
        state[0] = (a * state[0] + c) % m
        return state[0] & 1

    return _draw


class L114DropPityAuditTests(unittest.TestCase):
    fixtures: Dict[str, Any] = {}
    suite_start: float = 0.0

    @classmethod
    def setUpClass(cls) -> None:
        cls.suite_start = time.perf_counter()
        cls.fixtures = json.loads(FIXTURES_PATH.read_text(encoding="utf-8"))

    def test_01_chi2_sf_reference_precision(self) -> None:
        max_abs_err = 0.0
        for pt in self.fixtures["chi2_reference_points"]:
            df = int(pt["df"])
            x = float(pt["x"])
            expected = float(pt["expected_sf"])
            actual = chi2_sf(x, df)
            err = abs(actual - expected)
            max_abs_err = max(max_abs_err, err)
            self.assertLess(err, 1e-5, f"df={df}, x={x}: actual={actual}, expected={expected}")
            self.assertAlmostEqual(actual + chi2_cdf(x, df), 1.0, places=12)
        self.assertLess(max_abs_err, 1e-5)
        q_vals = benjamini_hochberg([0.001, 0.04, 0.03, 0.20])
        self.assertEqual(len(q_vals), 4)
        self.assertAlmostEqual(q_vals[0], 0.004, places=12)

    def test_02_five_probability_traps_100pct_detected(self) -> None:
        rng = random.Random(20260402)
        traps = {t["trap_id"]: t for t in self.fixtures["trap_definitions"]}
        samples = 50_000
        alpha = 0.001

        t1 = traps["trap1_tail_off_by_one_unreachable"]
        w1_trunc = list(t1["expected_weights"][:-1]) + [0.0]
        r1 = audit_weighted_pool(
            t1["trap_id"], "trap_test", t1["categories"], t1["expected_weights"],
            samples, rng, alpha, custom_sampler=_make_weighted_sampler(w1_trunc, rng)
        )
        self.assertEqual(r1["verdict"], "FAIL")
        self.assertEqual(r1["observed_counts"][-1], 0)

        t2 = traps["trap2_int_division_truncation_2pct"]
        r2 = audit_weighted_pool(
            t2["trap_id"], "trap_test", t2["categories"], t2["expected_weights"],
            samples, rng, alpha, custom_sampler=_make_weighted_sampler(t2["biased_weights"], rng)
        )
        self.assertEqual(r2["verdict"], "FAIL")

        t3 = traps["trap3_pity_counter_leak_no_reset"]
        r3 = audit_enhancement_prd_pool(
            t3["target"], t3["cap"], t3["trap_id"], samples, rng, alpha, leak_pity=True
        )
        self.assertEqual(r3["verdict"], "FAIL")

        t4 = traps["trap4_lcg_low_bit_periodic_bias"]
        r4 = audit_weighted_pool(
            t4["trap_id"], "trap_test", t4["categories"], t4["expected_weights"],
            samples, rng, alpha,
            custom_sampler=_make_lcg_lsb_sampler(t4["lcg_a"], t4["lcg_c"], t4["lcg_m"], t4["lcg_seed"]),
        )
        self.assertEqual(r4["verdict"], "FAIL")
        self.assertTrue(any(tag.startswith(("RUNS_REJECT", "LAG1_AUTOCORR_REJECT")) for tag in r4["reasons"]))

        t5 = traps["trap5_high_rarity_weight_zeroed"]
        r5 = audit_weighted_pool(
            t5["trap_id"], "trap_test", t5["categories"], t5["expected_weights"],
            samples, rng, alpha, custom_sampler=_make_weighted_sampler(t5["biased_weights"], rng)
        )
        self.assertEqual(r5["verdict"], "FAIL")
        self.assertEqual(r5["observed_counts"][0], 0)

    def test_03_unbiased_pools_zero_false_positives(self) -> None:
        rng = random.Random(20260403)
        alpha = 0.001
        samples = 60_000
        for pool in self.fixtures["unbiased_pools"]:
            res = audit_weighted_pool(
                pool["pool_id"], "unbiased_test", pool["categories"], pool["weights"], samples, rng, alpha
            )
            self.assertEqual(res["verdict"], "PASS", f"False positive on {pool['pool_id']}: {res['reasons']}")
        prd_res = audit_enhancement_prd_pool(0.08, 18, "unbiased_prd_15", samples, rng, alpha)
        self.assertEqual(prd_res["verdict"], "PASS", f"False positive on PRD: {prd_res['reasons']}")
        self.assertTrue(prd_res["pity_cap_check"]["within_cap"])
        solo_res = audit_solo_loot_pools(12, samples, rng, alpha)
        for item in solo_res:
            self.assertEqual(item["verdict"], "PASS", f"False positive on {item['pool_id']}: {item['reasons']}")
        tiers = [
            {"reward_level": 1, "item_id": "Grand", "cell_count": 1},
            {"reward_level": 2, "item_id": "Rare", "cell_count": 3},
            {"reward_level": 3, "item_id": "Scroll", "cell_count": 5},
            {"reward_level": 4, "item_id": "Gold", "cell_count": 7},
        ]
        for item in audit_gacha_board_pools(tiers, samples, rng, alpha):
            self.assertEqual(item["verdict"], "PASS", f"False positive on {item['pool_id']}: {item['reasons']}")

    def test_04_offline_empirical_jsonl_log_verification(self) -> None:
        rng = random.Random(20260404)
        unbiased_seq = [rng.choices([0, 1, 2], weights=[0.5, 0.3, 0.2])[0] for _ in range(10_000)]
        biased_seq = [rng.choices([0, 1, 2], weights=[0.6, 0.25, 0.15])[0] for _ in range(10_000)]
        with tempfile.TemporaryDirectory() as tmp:
            log_path = Path(tmp) / "empirical.jsonl"
            lines = [
                json.dumps({
                    "pool_id": "empirical_ok",
                    "categories": ["A", "B", "C"],
                    "expected_probs": [0.5, 0.3, 0.2],
                    "outcomes": unbiased_seq,
                }),
                json.dumps({
                    "pool_id": "empirical_biased",
                    "categories": ["A", "B", "C"],
                    "expected_probs": [0.5, 0.3, 0.2],
                    "outcomes": biased_seq,
                }),
            ]
            log_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
            results = {r["pool_id"]: r for r in audit_empirical_log(log_path, alpha=0.001)}
            self.assertEqual(results["empirical_ok"]["verdict"], "PASS")
            self.assertEqual(results["empirical_biased"]["verdict"], "FAIL")

    def test_05_full_repo_audit_cli_and_runtime_budget(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "l114_report.json"
            exit_code = main([
                "--repo-root", str(REPO_ROOT),
                "--samples", "200000",
                "--output", str(out_path),
            ])
            self.assertEqual(exit_code, 0)
            report = json.loads(out_path.read_text(encoding="utf-8"))

        summary = report["summary"]
        self.assertEqual(summary["total_sources"], 8)
        self.assertEqual(summary["covered_sources"], 8)
        self.assertEqual(summary["coverage_ratio"], 1.0)
        self.assertEqual(summary["fail_count"], 0)

        src_map = {s["source_id"]: s for s in report["rule_sources"]}
        dao_codes = [w["code"] for w in src_map["stage_settlement_dao"]["warnings"]]
        rules_codes = [w["code"] for w in src_map["stage_settlement_rules"]["warnings"]]
        self.assertIn("POST_FILTER_DILUTION", dao_codes)
        self.assertIn("ZERO_WEIGHT_TAIL_FALLBACK", rules_codes)

        cmp_data = report["legacy_simulator_comparison"]
        self.assertAlmostEqual(cmp_data["prd_expected_attempts_0_to_15"], 50.7988, places=3)
        self.assertAlmostEqual(cmp_data["legacy_linear_expected_attempts_0_to_15"], 21.2207, places=3)
        self.assertGreater(cmp_data["drift_ratio"], 2.39)

        self.assertGreaterEqual(report["sql_defaults_audit"]["files_scanned"], 1)
        det = report["deterministic_checks"][0]
        self.assertEqual(det["verdict"], "PASS")
        self.assertEqual(det["first_cycle_order"], [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 0])

        for pool in report["pool_audits"]:
            self.assertEqual(
                pool["verdict"], "PASS",
                f"Unexpected failure in {pool['pool_id']}: {pool['reasons']}",
            )
            required_keys = (
                "expected_probs", "observed_freqs", "chi2", "df",
                "p_value", "bh_fdr_q_value", "runs_z_score",
            )
            for key in required_keys:
                self.assertIn(key, pool)

        total_elapsed = time.perf_counter() - self.suite_start
        self.assertLessEqual(total_elapsed, 8.0, f"Full test suite took {total_elapsed:.2f}s > 8.0s")


if __name__ == "__main__":
    unittest.main()
