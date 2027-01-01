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

from l114_drop_pity_audit_pr1446 import (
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
from l114_drop_rule_checks import (
    parse_monster_drop_generation,
    parse_monster_drop_rules,
    parse_stage_reward_card_draws,
    parse_stage_settlement_dao,
)
from l114_rule_parser import RULE_SOURCES, _check_weight_invariants, parse_all_rule_sources

REPO_ROOT = _THIS_DIR.parent.parent
FIXTURES_PATH = _THIS_DIR / "l114_drop_pity_fixtures_pr1446.json"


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
        self.assertEqual(summary["total_sources"], 11)
        self.assertEqual(summary["covered_sources"], 11)
        self.assertEqual(summary["coverage_ratio"], 1.0)
        self.assertEqual(summary["fail_count"], 0)

        src_map = {s["source_id"]: s for s in report["rule_sources"]}
        dao_warnings = src_map["stage_settlement_dao"]["warnings"]
        self.assertEqual([w["method"] for w in dao_warnings], ["sample"])
        self.assertIn("POST_FILTER_DILUTION", [w["code"] for w in dao_warnings])
        self.assertIn("ZERO_WEIGHT_TAIL_FALLBACK", [w["code"] for w in src_map["stage_settlement_rules"]["warnings"]])
        self.assertIn("NEGATIVE_OR_NAN_WEIGHT_PASSTHROUGH", [w["code"] for w in src_map["monster_drop_rules"]["warnings"]])
        self.assertIn("UNCLAMPED_DROP_NOTHING_PROBABILITY", [w["code"] for w in src_map["monster_drop_generation"]["warnings"]])
        self.assertEqual(src_map["stage_reward_card_draws"]["verdict"], "PASS")

        cmp_data = report["legacy_simulator_comparison"]
        self.assertAlmostEqual(cmp_data["prd_expected_attempts_0_to_15"], 50.7988, places=3)
        self.assertAlmostEqual(cmp_data["legacy_linear_expected_attempts_0_to_15"], 21.2207, places=3)
        self.assertGreater(cmp_data["drift_ratio"], 2.39)

        self.assertGreaterEqual(report["sql_defaults_audit"]["files_scanned"], 1)
        det = report["deterministic_checks"][0]
        self.assertEqual(det["verdict"], "PASS")
        self.assertEqual(det["first_cycle_order"], [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 0])

        req_keys = ("expected_probs", "observed_freqs", "chi2", "df", "p_value", "bh_fdr_q_value", "runs_z_score")
        for pool in report["pool_audits"]:
            self.assertEqual(pool["verdict"], "PASS", f"Unexpected failure in {pool['pool_id']}: {pool['reasons']}")
            for key in req_keys:
                self.assertIn(key, pool)

        total_elapsed = time.perf_counter() - self.suite_start
        self.assertLessEqual(total_elapsed, 8.0, f"Full test suite took {total_elapsed:.2f}s > 8.0s")

    def test_06_all_eight_required_sources_and_drop_defects(self) -> None:
        required_files = {
            "EnhancementPrd.java",
            "SoloLootPolicy.java",
            "P12GachaBoardService.java",
            "P12AttendanceRouletteService.java",
            "ReforgeDiceService.java",
            "MonsterDropRules.java",
            "MonsterDropGeneration.java",
            "StageRewardCardDraws.java",
        }
        configured_files = {Path(rel).name for _, rel, _ in RULE_SOURCES}
        self.assertTrue(required_files.issubset(configured_files))

        parsed = parse_all_rule_sources(REPO_ROOT)
        src_map = {item["source_id"]: item for item in parsed["rule_sources"]}
        self.assertTrue(all(item["exists"] for item in parsed["rule_sources"]))

        drop_rules = src_map["monster_drop_rules"]
        self.assertEqual(drop_rules["verdict"], "WARN")
        self.assertFalse(drop_rules["invariants"]["has_positive_weight_rejects_invalid"])
        self.assertEqual([w["code"] for w in drop_rules["warnings"]], ["NEGATIVE_OR_NAN_WEIGHT_PASSTHROUGH"])

        drop_gen = src_map["monster_drop_generation"]
        self.assertEqual(drop_gen["verdict"], "WARN")
        self.assertFalse(drop_gen["invariants"]["drop_nothing_clamped_non_negative"])
        self.assertEqual([w["code"] for w in drop_gen["warnings"]], ["UNCLAMPED_DROP_NOTHING_PROBABILITY"])

        card_draws = src_map["stage_reward_card_draws"]
        self.assertEqual(card_draws["verdict"], "PASS")
        self.assertTrue(card_draws["invariants"]["slot_routing_complete"])

    def test_06b_patched_drop_and_card_snippets(self) -> None:
        patched_drop_rules = """
        final class MonsterDropRules {
          private static boolean hasPositiveWeight(List<Double> weights) {
            double total = 0.0;
            for (double weight : weights) {
              if (!Double.isFinite(weight) || weight < 0.0) { return false; }
              total += weight;
            }
            return total > 0.0;
          }
        }
        """
        self.assertEqual(parse_monster_drop_rules(patched_drop_rules, _check_weight_invariants)["verdict"], "PASS")

        patched_drop_gen = """
        final class MonsterDropGeneration {
          private static void rollNpcItemListSafe() {
            double nothingProb = Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(
                policy.value("DropNothingProbability"), 0.0));
            weights.add(nothingProb);
            weights.add(Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(row.value("Probability"), 0.0)));
            int pick = MonsterCategoryDrops.chooseWeighted(owner.random, weights);
          }
        }
        """
        self.assertEqual(parse_monster_drop_generation(patched_drop_gen, _check_weight_invariants)["verdict"], "PASS")

        broken_cards = "final class StageRewardCardDraws { static void drawSettlementCards() {} }"
        broken_res = parse_stage_reward_card_draws(broken_cards, _check_weight_invariants)
        self.assertEqual(broken_res["verdict"], "WARN")
        self.assertEqual([w["code"] for w in broken_res["warnings"]], ["INCOMPLETE_CARD_SLOT_ROUTING"])

    def test_07_stage_settlement_dao_method_level_prefilter(self) -> None:
        dao_text = (
            REPO_ROOT / "server-source/src/main/java/org/jfzr/data/dao/StageSettlementDao.java"
        ).read_text(encoding="utf-8")
        baseline = parse_stage_settlement_dao(dao_text, _check_weight_invariants)
        self.assertEqual(baseline["verdict"], "WARN")
        self.assertFalse(baseline["invariants"]["sample_pre_filtered"])
        self.assertTrue(baseline["invariants"]["sample_single_category_pre_filtered"])
        self.assertEqual([w["method"] for w in baseline["warnings"]], ["sample"])

        both_prefiltered = """
        public final class StageSettlementDao {
          StageSettlementDao.Reward sample() {
            var entries = MonsterCategoryDrops.filterMatchingDropInfos(table.child("DropInfos").children(), s, l);
            int choice = MonsterCategoryDrops.chooseWeighted(this.random, weights);
            return emptyReward(0);
          }
          private void sampleSingleCategory() {
            var dropInfos = MonsterCategoryDrops.filterMatchingDropInfos(category.child("DropInfos").children(), s, l);
            int pick = MonsterCategoryDrops.chooseWeighted(this.random, weights);
          }
        }
        """
        clean_res = parse_stage_settlement_dao(both_prefiltered, _check_weight_invariants)
        self.assertEqual(clean_res["verdict"], "PASS")
        self.assertEqual(clean_res["warnings"], [])

        cat_unfiltered = """
        public final class StageSettlementDao {
          StageSettlementDao.Reward sample() {
            var entries = MonsterCategoryDrops.filterMatchingDropInfos(table.child("DropInfos").children(), s, l);
            int choice = MonsterCategoryDrops.chooseWeighted(this.random, weights);
            return emptyReward(0);
          }
          private void sampleSingleCategory() {
            var dropInfos = category.child("DropInfos").children();
            int pick = MonsterCategoryDrops.chooseWeighted(this.random, weights);
          }
        }
        """
        cat_res = parse_stage_settlement_dao(cat_unfiltered, _check_weight_invariants)
        self.assertEqual(cat_res["verdict"], "WARN")
        self.assertEqual([w["method"] for w in cat_res["warnings"]], ["sampleSingleCategory"])

    def test_08_pity_runs_and_autocorr_alternating_trap_vs_mt19937(self) -> None:
        rng = random.Random(20260408)
        alt_prd_seq = [1, 18] * 5_000
        prd_trap = audit_enhancement_prd_pool(
            0.08, 18, "prd_alternating_trap", 10_000, rng, alpha=0.001, custom_intervals=alt_prd_seq
        )
        self.assertEqual(prd_trap["verdict"], "FAIL")
        self.assertLess(prd_trap["runs_p_value"], 0.001)
        self.assertLess(prd_trap["lag1_p_value"], 0.001)
        self.assertGreater(prd_trap["runs_z_score"], 90.0)
        self.assertLess(prd_trap["lag1_autocorr"], -0.99)
        self.assertTrue(any(r.startswith("RUNS_REJECT") for r in prd_trap["reasons"]))
        self.assertTrue(any(r.startswith("LAG1_AUTOCORR_REJECT") for r in prd_trap["reasons"]))

        alt_boss_seq = [1, 12] * 5_000
        _, boss_trap = audit_solo_loot_pools(
            12, 10_000, rng, alpha=0.001, custom_boss_intervals=alt_boss_seq
        )
        self.assertEqual(boss_trap["verdict"], "FAIL")
        self.assertLess(boss_trap["runs_p_value"], 0.001)
        self.assertLess(boss_trap["lag1_p_value"], 0.001)

        prd_ok = audit_enhancement_prd_pool(0.08, 18, "prd_mt19937_ok", 100_000, rng, alpha=0.001)
        self.assertEqual(prd_ok["verdict"], "PASS", f"False positive on PRD: {prd_ok['reasons']}")
        self.assertNotEqual(prd_ok["runs_z_score"], 0.0)
        self.assertLess(prd_ok["runs_p_value"], 1.0)
        self.assertNotEqual(prd_ok["lag1_autocorr"], 0.0)

        _, boss_ok = audit_solo_loot_pools(12, 100_000, rng, alpha=0.001)
        self.assertEqual(boss_ok["verdict"], "PASS", f"False positive on boss pity: {boss_ok['reasons']}")
        self.assertNotEqual(boss_ok["runs_z_score"], 0.0)
        self.assertLess(boss_ok["runs_p_value"], 1.0)
        self.assertNotEqual(boss_ok["lag1_autocorr"], 0.0)


if __name__ == "__main__":
    unittest.main()
