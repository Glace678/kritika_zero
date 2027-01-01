# 【模块职责】L114 统一掉落与保底统计审计自动化测试套件，核验卡方精度、5 类陷阱、静态不变量与耗时上限。
# 【上游入口与下游输出】通过 python3 -m unittest tools/balance_simulator/l114_test_drop_pity_audit.py -v 直接执行。
# 【线程模型与不变量】内置路径自举无需 PYTHONPATH，仅向临时目录写夹具与报告，固定随机种子且全套耗时 <= 8.0s。
# 【安全修改指南】增删陷阱或静态规则须同步维护 l114_drop_pity_fixtures.json 与合成夹具，严禁放宽 alpha。
"""Unified unit tests and 5-trap verification suite for L114 drop & pity auditor."""

from __future__ import annotations

from bisect import bisect_right
import json
import math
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

import l114_drop_pity_audit as audit  # noqa: E402

REPO_ROOT = _THIS_DIR.parents[1]
FIXTURES_PATH = audit.DEFAULT_FIXTURES
SUITE_START = time.perf_counter()

CARD_DRAWS_SNIPPET = """
package org.jfzr.data.dao;
final class StageRewardCardDraws {
  static StageSettlementDao.Reward sampleSpecificSettlementReward() {
    if (!permitsStage(drop.child("DropCondition"), stageId, level)) {
      return StageSettlementDao.emptyReward(rewardType);
    }
    return StageSettlementDao.emptyReward(rewardType);
  }
}
"""


def _build_synthetic_dao(sample_pre_filtered: bool, category_pre_filtered: bool) -> str:
    sample_fetch = (
        'MonsterCategoryDrops.filterMatchingDropInfos(\n'
        '        table.child("DropInfos").children(), stageId, stageLevel);'
        if sample_pre_filtered
        else 'table.child("DropInfos").children();'
    )
    cat_fetch = (
        'MonsterCategoryDrops.filterMatchingDropInfos(\n'
        '        category.child("DropInfos").children(), stageId, stageLevel);'
        if category_pre_filtered
        else 'category.child("DropInfos").children();'
    )
    return (
        "package org.jfzr.data.dao;\n"
        "public final class StageSettlementDao {\n"
        "  StageSettlementDao.Reward sample() {\n"
        f"    List<QuestRulesDao.Value> entries = {sample_fetch}\n"
        "    List<Double> weights = new ArrayList<>();\n"
        "    int choice = MonsterCategoryDrops.chooseWeighted(this.random, weights);\n"
        "    return emptyReward(rewardType);\n"
        "  }\n"
        "  private void sampleSingleCategory() {\n"
        f"    List<QuestRulesDao.Value> dropInfos = {cat_fetch}\n"
        "    List<Double> weights = new ArrayList<>();\n"
        "    int pick = MonsterCategoryDrops.chooseWeighted(this.random, weights);\n"
        "  }\n"
        "  private StageSettlementDao.Reward resolveCategoryPick() {\n"
        "    if (!MonsterCategoryDrops.matchesDropCondition(entry, stageId, stageLevel)) {\n"
        "      return emptyReward(rewardType);\n"
        "    }\n"
        "    return emptyReward(rewardType);\n"
        "  }\n"
        "}\n"
    )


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


class L114StatisticalAuditTests(unittest.TestCase):
    fixtures: Dict[str, Any] = {}

    @classmethod
    def setUpClass(cls) -> None:
        cls.fixtures = json.loads(FIXTURES_PATH.read_text(encoding="utf-8"))

    def test_01_chi2_sf_reference_precision(self) -> None:
        max_abs_err = 0.0
        for pt in self.fixtures["chi2_reference_points"]:
            df = int(pt["df"])
            x = float(pt["x"])
            expected = float(pt["expected_sf"])
            actual = audit.chi2_sf(x, df)
            err = abs(actual - expected)
            max_abs_err = max(max_abs_err, err)
            self.assertLess(err, 1e-5, f"df={df}, x={x}: actual={actual}, expected={expected}")
            self.assertAlmostEqual(actual + audit.chi2_cdf(x, df), 1.0, places=12)
        self.assertLess(max_abs_err, 1e-5)
        for chi2_val in (0.5, 2.0, 6.6349, 10.8276):
            expected = math.erfc(math.sqrt(chi2_val / 2.0))
            self.assertAlmostEqual(audit.chi2_survival(chi2_val, 1), expected, places=9)
        q_vals = audit.benjamini_hochberg([0.001, 0.04, 0.03, 0.20])
        self.assertEqual(len(q_vals), 4)
        self.assertAlmostEqual(q_vals[0], 0.004, places=12)

    def test_02_five_probability_traps_100pct_detected(self) -> None:
        rng = random.Random(20260402)
        traps = {t["trap_id"]: t for t in self.fixtures["trap_definitions"]}
        samples, alpha = 50_000, 0.001

        t1 = traps["trap1_tail_off_by_one_unreachable"]
        w1_trunc = list(t1["expected_weights"][:-1]) + [0.0]
        r1 = audit.audit_weighted_pool(
            t1["trap_id"], "trap_test", t1["categories"], t1["expected_weights"],
            samples, rng, alpha, custom_sampler=_make_weighted_sampler(w1_trunc, rng),
        )
        self.assertEqual(r1["verdict"], "FAIL")
        self.assertEqual(r1["observed_counts"][-1], 0)

        t2 = traps["trap2_int_division_truncation_2pct"]
        r2 = audit.audit_weighted_pool(
            t2["trap_id"], "trap_test", t2["categories"], t2["expected_weights"],
            samples, rng, alpha, custom_sampler=_make_weighted_sampler(t2["biased_weights"], rng),
        )
        self.assertEqual(r2["verdict"], "FAIL")

        t3 = traps["trap3_pity_counter_leak_no_reset"]
        r3 = audit.audit_enhancement_prd_pool(
            t3["target"], t3["cap"], t3["trap_id"], samples, rng, alpha, leak_pity=True,
        )
        self.assertEqual(r3["verdict"], "FAIL")

        t4 = traps["trap4_lcg_low_bit_periodic_bias"]
        r4 = audit.audit_weighted_pool(
            t4["trap_id"], "trap_test", t4["categories"], t4["expected_weights"],
            samples, rng, alpha,
            custom_sampler=_make_lcg_lsb_sampler(t4["lcg_a"], t4["lcg_c"], t4["lcg_m"], t4["lcg_seed"]),
        )
        self.assertEqual(r4["verdict"], "FAIL")
        self.assertTrue(any(tag.startswith(("RUNS_REJECT", "LAG1_AUTOCORR_REJECT")) for tag in r4["reasons"]))

        t5 = traps["trap5_high_rarity_weight_zeroed"]
        r5 = audit.audit_weighted_pool(
            t5["trap_id"], "trap_test", t5["categories"], t5["expected_weights"],
            samples, rng, alpha, custom_sampler=_make_weighted_sampler(t5["biased_weights"], rng),
        )
        self.assertEqual(r5["verdict"], "FAIL")
        self.assertEqual(r5["observed_counts"][0], 0)

    def test_03_unbiased_pools_zero_false_positives(self) -> None:
        rng = random.Random(20260403)
        alpha, samples = 0.001, 60_000
        for pool in self.fixtures["unbiased_pools"]:
            res = audit.audit_weighted_pool(
                pool["pool_id"], "unbiased_test", pool["categories"], pool["weights"], samples, rng, alpha
            )
            self.assertEqual(res["verdict"], "PASS", f"False positive on {pool['pool_id']}: {res['reasons']}")
        prd_res = audit.audit_enhancement_prd_pool(0.08, 18, "unbiased_prd_15", samples, rng, alpha)
        self.assertEqual(prd_res["verdict"], "PASS", f"False positive on PRD: {prd_res['reasons']}")
        self.assertTrue(prd_res["pity_cap_check"]["within_cap"])
        for item in audit.audit_solo_loot_pools(12, samples, rng, alpha):
            self.assertEqual(item["verdict"], "PASS", f"False positive on {item['pool_id']}: {item['reasons']}")
        tiers = [
            {"reward_level": 1, "item_id": "Grand", "cell_count": 1},
            {"reward_level": 2, "item_id": "Rare", "cell_count": 3},
            {"reward_level": 3, "item_id": "Scroll", "cell_count": 5},
            {"reward_level": 4, "item_id": "Gold", "cell_count": 7},
        ]
        for item in audit.audit_gacha_board_pools(tiers, samples, rng, alpha):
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
            results = {r["pool_id"]: r for r in audit.audit_empirical_log(log_path, alpha=0.001)}
            self.assertEqual(results["empirical_ok"]["verdict"], "PASS")
            self.assertEqual(results["empirical_biased"]["verdict"], "FAIL")

    def test_05_full_repo_audit_cli_and_schema(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "drop_pity_audit_report.json"
            exit_code = audit.main([
                "--repo-root", str(REPO_ROOT),
                "--samples", "200000",
                "--output", str(out_path),
            ])
            self.assertEqual(exit_code, 0)
            report = json.loads(out_path.read_text(encoding="utf-8"))
            strict_code = audit.main([
                "--repo-root", str(REPO_ROOT),
                "--samples", "5000",
                "--output", str(out_path),
                "--strict",
            ])
            self.assertEqual(strict_code, 1)

        summary = report["summary"]
        self.assertEqual(summary["total_sources"], 8)
        self.assertEqual(summary["covered_sources"], 8)
        self.assertEqual(summary["coverage_ratio"], 1.0)
        self.assertEqual(summary["fail_count"], 0)
        self.assertIn("settlement_condition_audit", report)
        self.assertIn("weight_invariant_audit", report)
        self.assertGreaterEqual(report["sql_defaults_audit"]["files_scanned"], 1)
        self.assertEqual(report["deterministic_checks"][0]["verdict"], "PASS")
        for pool in report["pool_audits"]:
            self.assertEqual(pool["verdict"], "PASS", f"Unexpected failure in {pool['pool_id']}: {pool['reasons']}")
            for key in ("expected_probs", "observed_freqs", "chi2", "df", "p_value", "bh_fdr_q_value"):
                self.assertIn(key, pool)

    def test_zz_total_runtime_budget(self) -> None:
        total_elapsed = time.perf_counter() - SUITE_START
        self.assertLessEqual(total_elapsed, 8.0, f"Full test suite took {total_elapsed:.2f}s > 8.0s")


class L114SettlementConditionAuditTests(unittest.TestCase):
    """Verify StageSettlementDao pre-filter static checks and DropCondition dilution fixtures."""

    def test_current_repo_settlement_condition_baseline(self) -> None:
        report = audit.run_static_audit(REPO_ROOT)
        by_method = {item["method"]: item for item in report["checks"]}
        sample_check = by_method["sample"]
        cat_check = by_method["sampleSingleCategory"]

        self.assertEqual(sample_check["status"], "FAIL")
        self.assertFalse(sample_check["pre_filtered"])
        self.assertTrue(sample_check["post_filter_site"]["present"])

        self.assertEqual(cat_check["status"], "PASS")
        self.assertTrue(cat_check["pre_filtered"])
        self.assertTrue(cat_check["post_filter_site"]["present"])

    def test_synthetic_settlement_audit_zero_one_two_defects(self) -> None:
        cases = [
            (True, True, "PASS", 0, "PASS", "PASS"),
            (False, True, "FAIL", 1, "FAIL", "PASS"),
            (False, False, "FAIL", 2, "FAIL", "FAIL"),
        ]
        for sample_ok, cat_ok, exp_status, exp_cnt, exp_s, exp_c in cases:
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                dao_file = root / audit.SETTLEMENT_DAO_REL
                draws_file = root / audit.CARD_DRAWS_REL
                dao_file.parent.mkdir(parents=True, exist_ok=True)
                dao_file.write_text(_build_synthetic_dao(sample_ok, cat_ok), encoding="utf-8")
                draws_file.write_text(CARD_DRAWS_SNIPPET, encoding="utf-8")
                report = audit.run_static_audit(root)
                by_method = {item["method"]: item for item in report["checks"]}
                self.assertEqual(report["status"], exp_status)
                self.assertEqual(report["defect_count"], exp_cnt)
                self.assertEqual(by_method["sample"]["status"], exp_s)
                self.assertEqual(by_method["sampleSingleCategory"]["status"], exp_c)

    def test_dilution_fixtures_post_filter_vs_pre_filter_and_edges(self) -> None:
        stat = audit.run_dilution_audit(FIXTURES_PATH)
        primary = stat["fixtures"]["shared_settlement_pool"]
        self.assertEqual(primary["post_filter"]["pool_scenario"], "PARTIAL_MISMATCH_DENOMINATOR_INFLATION")
        self.assertEqual(primary["post_filter"]["status"], "FAIL")
        self.assertLess(primary["post_filter"]["p_value"], 0.001)
        self.assertEqual(primary["pre_filter"]["status"], "PASS")
        self.assertGreaterEqual(primary["pre_filter"]["p_value"], 0.001)
        self.assertTrue(stat["post_filter_reproduced"])
        self.assertEqual(stat["pre_filter_control_status"], "PASS")

        base_only = stat["fixtures"]["all_unmatched_base_pool"]
        self.assertEqual(base_only["post_filter"]["pool_scenario"], "ALL_DROP_INFOS_UNMATCHED_BASE_ONLY")
        self.assertEqual(base_only["post_filter"]["status"], "FAIL")
        self.assertEqual(base_only["pre_filter"]["status"], "PASS")

        empty_pool = stat["fixtures"]["all_unmatched_empty_pool"]
        self.assertEqual(empty_pool["pre_filter"]["pool_scenario"], "EMPTY_EFFECTIVE_POOL")
        self.assertEqual(empty_pool["pre_filter"]["status"], "SKIP_EMPTY_POOL")

        cat_pool = stat["fixtures"]["category_partial_mismatch"]
        self.assertEqual(cat_pool["post_filter"]["status"], "FAIL")
        self.assertGreater(cat_pool["post_filter"]["unexpected_empty_count"], 40000)
        self.assertEqual(cat_pool["pre_filter"]["status"], "PASS")
        self.assertEqual(cat_pool["pre_filter"]["unexpected_empty_count"], 0)


class L114StaticWeightInvariantTests(unittest.TestCase):
    """Verify static weight invariant scanning, zero-weight tail traps, and reachability."""

    def test_baseline_repo_detects_known_weight_hazards(self) -> None:
        report = audit.scan_rule_sources(REPO_ROOT)
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual(len(report["scanned_files"]), 9)
        flags = report["baseline_flags"]
        self.assertTrue(flags["zero_weight_tail_fallback"])
        self.assertTrue(flags["negative_or_nan_weight_passthrough"])
        self.assertTrue(flags["unclamped_drop_nothing_probability"])
        self.assertTrue(flags["int32_weight_sum_overflow_risk"])

    def test_safe_sources_and_legitimate_zero_config_distinguished(self) -> None:
        for rel_path in (
            "server-source/src/main/java/org/jfzr/data/dao/MonsterLootDao.java",
            "server-source/src/main/java/org/jfzr/data/dao/MonsterCategoryDrops.java",
        ):
            res = audit.audit_source_text(rel_path, (REPO_ROOT / rel_path).read_text(encoding="utf-8"))
            self.assertEqual(res["status"], "PASS", rel_path)
            self.assertEqual(res["findings"], [])

        card_rel = "server-source/src/main/java/org/jfzr/data/dao/StageRewardCardDraws.java"
        card_res = audit.audit_source_text(card_rel, (REPO_ROOT / card_rel).read_text(encoding="utf-8"))
        self.assertEqual(card_res["status"], "PASS")
        self.assertIn("LEGITIMATE_ZERO_WEIGHT_CONFIG", [i["code"] for i in card_res["info_findings"]])

    def test_zero_weight_tail_and_high_rarity_traps(self) -> None:
        weights = [0.7, 0.3, 0.0]
        self.assertEqual(audit.choose_weighted_tail_bug(weights, 1.0), 2)
        self.assertEqual(audit.choose_weighted_safe(weights, 1.0), 1)
        tail_res = audit.audit_distribution_samples(weights, [13999, 6000, 1])
        self.assertEqual(tail_res["status"], "FAIL")
        self.assertIn("ZERO_WEIGHT_ENTRY_HIT_AT_2", tail_res["reasons"])

        safe_zero = audit.audit_distribution_samples([1.0, 0.0], [5001, 0])
        self.assertEqual(safe_zero["status"], "PASS")

        zeroed = audit.audit_distribution_samples([0.85, 0.15, 0.0], [17000, 3000, 0], high_rarity_indices=(2,))
        self.assertEqual(zeroed["status"], "FAIL")
        self.assertIn("HIGH_RARITY_ZEROED_AT_2", zeroed["reasons"])

        rng = random.Random(77)
        fair_obs = [0, 0, 0]
        for _ in range(20000):
            fair_obs[audit.choose_weighted_safe([0.85, 0.14, 0.01], rng.random())] += 1
        fair_res = audit.audit_distribution_samples([0.85, 0.14, 0.01], fair_obs, high_rarity_indices=(2,))
        self.assertEqual(fair_res["status"], "PASS")

    def test_invalid_weights_int32_overflow_and_boundary_reachability(self) -> None:
        for bad in ([-0.1, 1.0], [math.nan, 1.0], [math.inf, 1.0], [0.0, 0.0]):
            self.assertTrue(audit.validate_weights(bad))
            with self.assertRaises(ValueError):
                audit.choose_weighted_safe(bad, 0.5)
            self.assertEqual(audit.audit_distribution_samples(bad, [50, 50])["status"], "FAIL")

        self.assertEqual(audit.check_int32_weight_sum([2_000_000_000, 500_000_000])["reason"], "INT32_SUM_OVERFLOW")
        self.assertEqual(audit.check_int32_weight_sum([5, 5, 1, 5])["status"], "PASS")

        reach = audit.audit_boundary_reachability(
            [0.05, 0.35, 0.45, 0.10, 0.05], audit.choose_weighted_safe, samples=10000, seed=114
        )
        self.assertEqual(reach["status"], "PASS")
        self.assertEqual(reach["first_boundary_pick"], 0)
        self.assertEqual(reach["last_boundary_pick"], 4)

        def broken_selector(pool: list[float], unit_roll: float) -> int:
            return min(audit.choose_weighted_safe(pool, unit_roll), len(pool) - 2)

        self.assertEqual(
            audit.audit_boundary_reachability([0.25, 0.25, 0.25, 0.25], broken_selector, samples=2000)["status"],
            "FAIL",
        )


if __name__ == "__main__":
    unittest.main()
