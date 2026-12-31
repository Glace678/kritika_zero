# 【模块职责】验证 L114 静态权重不变量审计器、零权重尾项陷阱、高稀有度归零陷阱与边界索引可达性。
# 【上游入口与下游输出】直接调用 l114_drop_pity_audit 接口并对只读源码与注入陷阱夹具断言 PASS/FAIL。
# 【线程模型与不变量】固定随机种子确保 100% 可复现；零修改存量业务源码，不依赖第三方测试库即可运行。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增不变量规则须同时补充正例与反例陷阱测试，保持函数简短可读。
"""Unit and trap-injection tests for L114 drop/pity static weight invariant auditor."""

from __future__ import annotations

import json
import math
from pathlib import Path
import random
import tempfile
import unittest

import l114_drop_pity_audit as audit


REPO_ROOT = Path(__file__).resolve().parents[2]


class StaticWeightInvariantScanTests(unittest.TestCase):
    """Verify static scanning of the 8 rule sources and StageSettlementRules.java."""

    def test_baseline_repo_detects_all_known_hazards(self) -> None:
        report = audit.scan_rule_sources(REPO_ROOT)
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual(len(report["scanned_files"]), 9)
        flags = report["baseline_flags"]
        self.assertTrue(flags["zero_weight_tail_fallback"])
        self.assertTrue(flags["negative_or_nan_weight_passthrough"])
        self.assertTrue(flags["unclamped_drop_nothing_probability"])
        self.assertTrue(flags["int32_weight_sum_overflow_risk"])

        by_code = {(item["code"], Path(item["path"]).name) for item in report["findings"]}
        self.assertIn(("ZERO_WEIGHT_TAIL_FALLBACK", "StageSettlementRules.java"), by_code)
        self.assertIn(("NEGATIVE_OR_NAN_WEIGHT_PASSTHROUGH", "MonsterDropRules.java"), by_code)
        self.assertIn(("UNCLAMPED_DROP_NOTHING_PROBABILITY", "MonsterDropGeneration.java"), by_code)
        self.assertIn(("INT32_WEIGHT_SUM_OVERFLOW_RISK", "SoloLootPolicy.java"), by_code)

    def test_safe_last_positive_sources_do_not_trigger_tail_fallback(self) -> None:
        for rel_path in (
            "server-source/src/main/java/org/jfzr/data/dao/MonsterLootDao.java",
            "server-source/src/main/java/org/jfzr/data/dao/MonsterCategoryDrops.java",
        ):
            text = (REPO_ROOT / rel_path).read_text(encoding="utf-8")
            result = audit.audit_source_text(rel_path, text)
            self.assertEqual(result["status"], "PASS", rel_path)
            self.assertEqual(result["findings"], [])

    def test_legitimate_zero_weight_config_is_distinguished_from_tail_bug(self) -> None:
        rel_path = "server-source/src/main/java/org/jfzr/data/dao/StageRewardCardDraws.java"
        text = (REPO_ROOT / rel_path).read_text(encoding="utf-8")
        result = audit.audit_source_text(rel_path, text)
        self.assertEqual(result["status"], "PASS")
        self.assertEqual(result["findings"], [])
        info_codes = [item["code"] for item in result["info_findings"]]
        self.assertIn("LEGITIMATE_ZERO_WEIGHT_CONFIG", info_codes)

    def test_patched_java_snippets_pass_all_static_checks(self) -> None:
        patched_java = """
        final class PatchedRules {
          static boolean hasPositiveWeight(List<Double> weights) {
            double total = 0.0;
            for (double w : weights) {
              if (!Double.isFinite(w) || w < 0.0) {
                return false;
              }
              total += w;
            }
            return total > 0.0;
          }
          static int choose(List<Double> entries) {
            int lastPositive = -1;
            double total = 0.0;
            for (int i = 0; i < entries.size(); i++) {
              if (entries.get(i) > 0.0) {
                total += entries.get(i);
                lastPositive = i;
              }
            }
            return lastPositive;
          }
          static void load(QuestRulesDao.Value policy, List<Double> weights) {
            double nothingProb = Math.max(0.0, parse(policy.value("DropNothingProbability"), 0.0));
            weights.add(nothingProb);
            long total = parts.values().stream().mapToLong(v -> partWeight(v)).sum();
          }
        }
        """
        result = audit.audit_source_text("PatchedRules.java", patched_java)
        self.assertEqual(result["status"], "PASS")
        self.assertEqual(result["findings"], [])

    def test_cli_writes_json_report_and_strict_exit_code(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            out_path = Path(tmp_dir) / "l114_audit.json"
            exit_code = audit.main(
                ["--repo-root", str(REPO_ROOT), "--json-out", str(out_path), "--strict"]
            )
            self.assertEqual(exit_code, 1)
            payload = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(payload["status"], "FAIL")
            self.assertTrue(payload["baseline_flags"]["zero_weight_tail_fallback"])


class ZeroWeightTailAndRarityTrapTests(unittest.TestCase):
    """Verify 100% detection of zero-weight tail hits, high-rarity zeroing, and invalid weights."""

    def test_zero_weight_tail_bug_hits_zero_entry_and_fails_audit(self) -> None:
        weights = [0.7, 0.3, 0.0]
        self.assertEqual(audit.choose_weighted_tail_bug(weights, 1.0), 2)
        self.assertEqual(audit.choose_weighted_safe(weights, 1.0), 1)

        rng = random.Random(2026)
        counts = [0, 0, 0]
        for _ in range(19999):
            counts[audit.choose_weighted_tail_bug(weights, rng.random())] += 1
        counts[audit.choose_weighted_tail_bug(weights, 1.0)] += 1

        result = audit.audit_distribution_samples(weights, counts)
        self.assertEqual(result["status"], "FAIL")
        self.assertIn("ZERO_WEIGHT_ENTRY_HIT_AT_2", result["reasons"])

    def test_legitimate_zero_weight_placeholder_passes_safe_selector(self) -> None:
        weights = [1.0, 0.0]
        rng = random.Random(114)
        counts = [0, 0]
        for _ in range(5000):
            counts[audit.choose_weighted_safe(weights, rng.random())] += 1
        counts[audit.choose_weighted_safe(weights, 1.0)] += 1

        self.assertEqual(counts[1], 0)
        result = audit.audit_distribution_samples(weights, counts)
        self.assertEqual(result["status"], "PASS")

    def test_high_rarity_zeroing_config_trap_fails_immediately(self) -> None:
        zeroed_weights = [0.85, 0.15, 0.0]
        observed = [17000, 3000, 0]
        result = audit.audit_distribution_samples(
            zeroed_weights, observed, high_rarity_indices=(2,)
        )
        self.assertEqual(result["status"], "FAIL")
        self.assertIn("HIGH_RARITY_ZEROED_AT_2", result["reasons"])

    def test_high_rarity_zeroed_in_sampler_fails_chi_square_and_rarity_gate(self) -> None:
        expected_weights = [0.85, 0.14, 0.01]
        buggy_weights = [0.85, 0.15, 0.0]
        rng = random.Random(42)
        observed = [0, 0, 0]
        for _ in range(20000):
            observed[audit.choose_weighted_safe(buggy_weights, rng.random())] += 1

        result = audit.audit_distribution_samples(
            expected_weights, observed, alpha=0.001, high_rarity_indices=(2,)
        )
        self.assertEqual(result["status"], "FAIL")
        self.assertIn("HIGH_RARITY_UNOBSERVED_AT_2", result["reasons"])
        self.assertIn("CHI_SQUARE_MISMATCH", result["reasons"])
        self.assertLess(result["p_value"], 0.001)

    def test_fair_high_rarity_distribution_passes_chi_square(self) -> None:
        expected_weights = [0.85, 0.14, 0.01]
        rng = random.Random(77)
        observed = [0, 0, 0]
        for _ in range(20000):
            observed[audit.choose_weighted_safe(expected_weights, rng.random())] += 1

        result = audit.audit_distribution_samples(
            expected_weights, observed, alpha=0.001, high_rarity_indices=(2,)
        )
        self.assertEqual(result["status"], "PASS")
        self.assertGreaterEqual(result["p_value"], 0.001)

    def test_negative_nan_inf_weights_and_int32_overflow_are_rejected(self) -> None:
        for bad_weights in (
            [-0.1, 1.0],
            [math.nan, 1.0],
            [math.inf, 1.0],
            [0.0, 0.0],
        ):
            self.assertTrue(audit.validate_weights(bad_weights))
            with self.assertRaises(ValueError):
                audit.choose_weighted_safe(bad_weights, 0.5)
            result = audit.audit_distribution_samples(bad_weights, [50, 50])
            self.assertEqual(result["status"], "FAIL")

        overflow = audit.check_int32_weight_sum([2_000_000_000, 500_000_000])
        self.assertEqual(overflow["status"], "FAIL")
        self.assertEqual(overflow["reason"], "INT32_SUM_OVERFLOW")

        safe_int = audit.check_int32_weight_sum([5, 5, 1, 5])
        self.assertEqual(safe_int["status"], "PASS")


class BoundaryReachabilityTests(unittest.TestCase):
    """Verify boundary indices 0 and N-1 are reachable in positive-weight pools."""

    def test_positive_weight_pool_reaches_zero_and_last_index(self) -> None:
        weights = [0.05, 0.35, 0.45, 0.10, 0.05]
        result = audit.audit_boundary_reachability(
            weights, audit.choose_weighted_safe, samples=20000, seed=114
        )
        self.assertEqual(result["status"], "PASS")
        self.assertEqual(result["first_boundary_pick"], 0)
        self.assertEqual(result["last_boundary_pick"], len(weights) - 1)
        self.assertGreater(result["first_count"], 0)
        self.assertGreater(result["last_count"], 0)

    def test_truncated_selector_fails_boundary_reachability(self) -> None:
        weights = [0.25, 0.25, 0.25, 0.25]

        def broken_selector(pool: list[float], unit_roll: float) -> int:
            idx = audit.choose_weighted_safe(pool, unit_roll)
            return min(idx, len(pool) - 2)

        result = audit.audit_boundary_reachability(
            weights, broken_selector, samples=2000, seed=114
        )
        self.assertEqual(result["status"], "FAIL")


if __name__ == "__main__":
    unittest.main()
