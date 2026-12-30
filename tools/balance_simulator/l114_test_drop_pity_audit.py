# 【模块职责】验证 L114 副本结算 DropCondition 稀释静态契约检测与 Pearson 卡方回归门禁。
# 【上游入口与下游输出】通过 python3 -m unittest 运行，覆盖后过滤稀释、预过滤对照与空池边缘场景。
# 【线程模型与不变量】所有临时源码与报告均写入临时目录，不修改仓库任何存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest tools/balance_simulator/l114_test_drop_pity_audit.py。
from __future__ import annotations

import json
import math
from pathlib import Path
import sys
import tempfile
import unittest

TOOLS_DIR = Path(__file__).resolve().parent
REPO_ROOT = TOOLS_DIR.parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import l114_drop_pity_audit as audit  # noqa: E402


PATCHED_DAO_SNIPPET = """
package org.jfzr.data.dao;
public final class StageSettlementDao {
  StageSettlementDao.Reward sample() {
    List<QuestRulesDao.Value> entries = MonsterCategoryDrops.filterMatchingDropInfos(
        table.child("DropInfos").children(), stageId, stageLevel);
    List<Double> weights = new ArrayList<>();
    int choice = MonsterCategoryDrops.chooseWeighted(this.random, weights);
    return emptyReward(rewardType);
  }
  private void sampleSingleCategory() {
    List<QuestRulesDao.Value> dropInfos = MonsterCategoryDrops.filterMatchingDropInfos(
        category.child("DropInfos").children(), stageId, stageLevel);
    List<Double> weights = new ArrayList<>();
    int pick = MonsterCategoryDrops.chooseWeighted(this.random, weights);
  }
  private StageSettlementDao.Reward resolveCategoryPick() {
    if (!MonsterCategoryDrops.matchesDropCondition(entry, stageId, stageLevel)) {
      return emptyReward(rewardType);
    }
    return emptyReward(rewardType);
  }
}
"""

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


class L114DropConditionDilutionAuditTest(unittest.TestCase):
    def test_chi2_survival_math_accuracy(self) -> None:
        self.assertAlmostEqual(audit.chi2_survival(0.0, 3), 1.0, places=12)
        self.assertAlmostEqual(audit.chi2_survival(3.8609, 3), 0.276879, places=5)
        self.assertEqual(audit.chi2_survival(14586.6693, 3), 0.0)
        for chi2 in (0.5, 2.0, 6.6349, 10.8276):
            expected = math.erfc(math.sqrt(chi2 / 2.0))
            self.assertAlmostEqual(audit.chi2_survival(chi2, 1), expected, places=9)

    def test_static_audit_flags_current_repo_settlement_paths(self) -> None:
        report = audit.run_static_audit(REPO_ROOT)
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual(report["defect_count"], 2)

        by_method = {item["method"]: item for item in report["checks"]}
        sample_check = by_method["sample"]
        self.assertEqual(sample_check["status"], "FAIL")
        self.assertFalse(sample_check["pre_filtered"])
        self.assertEqual(sample_check["drop_infos_line"], 112)
        self.assertEqual(sample_check["weights_line"], 113)
        self.assertEqual(sample_check["choose_line"], 120)
        self.assertEqual(sample_check["post_filter_site"]["guard_line"], 95)

        cat_check = by_method["sampleSingleCategory"]
        self.assertEqual(cat_check["status"], "FAIL")
        self.assertFalse(cat_check["pre_filtered"])
        self.assertEqual(cat_check["drop_infos_line"], 164)
        self.assertEqual(cat_check["weights_line"], 167)
        self.assertEqual(cat_check["choose_line"], 175)
        self.assertEqual(cat_check["post_filter_site"]["guard_line"], 194)

    def test_static_audit_passes_when_pre_filter_present(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dao_file = root / audit.SETTLEMENT_DAO_REL
            draws_file = root / audit.CARD_DRAWS_REL
            dao_file.parent.mkdir(parents=True, exist_ok=True)
            dao_file.write_text(PATCHED_DAO_SNIPPET, encoding="utf-8")
            draws_file.write_text(CARD_DRAWS_SNIPPET, encoding="utf-8")

            report = audit.run_static_audit(root)
            self.assertEqual(report["status"], "PASS")
            self.assertEqual(report["defect_count"], 0)
            self.assertTrue(all(c["pre_filtered"] for c in report["checks"]))

    def test_primary_shared_pool_post_filter_fails_and_pre_filter_passes(self) -> None:
        stat = audit.run_statistical_audit(audit.DEFAULT_FIXTURES)
        primary = stat["fixtures"]["shared_settlement_pool"]
        post = primary["post_filter"]
        pre = primary["pre_filter"]

        self.assertEqual(post["pool_scenario"], "PARTIAL_MISMATCH_DENOMINATOR_INFLATION")
        self.assertEqual(post["samples"], 200000)
        self.assertEqual(post["df"], 3)
        self.assertLess(post["p_value"], 0.001)
        self.assertGreater(post["chi2"], 10000.0)
        self.assertGreater(post["empty_rate_delta_pp"], 10.0)
        self.assertEqual(post["status"], "FAIL")

        self.assertEqual(pre["pool_scenario"], "PARTIAL_MISMATCH_DENOMINATOR_INFLATION")
        self.assertEqual(pre["samples"], 200000)
        self.assertEqual(pre["df"], 3)
        self.assertGreaterEqual(pre["p_value"], 0.001)
        self.assertEqual(pre["status"], "PASS")
        self.assertTrue(stat["post_filter_reproduced"])
        self.assertEqual(stat["pre_filter_control_status"], "PASS")

    def test_edge_cases_all_unmatched_base_only_and_empty_pool(self) -> None:
        stat = audit.run_statistical_audit(audit.DEFAULT_FIXTURES)
        base_only = stat["fixtures"]["all_unmatched_base_pool"]
        self.assertEqual(
            base_only["post_filter"]["pool_scenario"],
            "ALL_DROP_INFOS_UNMATCHED_BASE_ONLY",
        )
        self.assertEqual(base_only["post_filter"]["status"], "FAIL")
        self.assertLess(base_only["post_filter"]["p_value"], 0.001)
        self.assertEqual(base_only["pre_filter"]["status"], "PASS")
        self.assertGreaterEqual(base_only["pre_filter"]["p_value"], 0.001)

        empty_pool = stat["fixtures"]["all_unmatched_empty_pool"]
        self.assertEqual(empty_pool["post_filter"]["pool_scenario"], "EMPTY_EFFECTIVE_POOL")
        self.assertEqual(empty_pool["pre_filter"]["pool_scenario"], "EMPTY_EFFECTIVE_POOL")
        self.assertEqual(empty_pool["pre_filter"]["effective_total_weight"], 0.0)
        self.assertEqual(empty_pool["pre_filter"]["status"], "SKIP_EMPTY_POOL")

        cat_pool = stat["fixtures"]["category_partial_mismatch"]
        self.assertEqual(cat_pool["post_filter"]["status"], "FAIL")
        self.assertGreater(cat_pool["post_filter"]["unexpected_empty_count"], 40000)
        self.assertEqual(cat_pool["pre_filter"]["status"], "PASS")
        self.assertEqual(cat_pool["pre_filter"]["unexpected_empty_count"], 0)

    def test_cli_writes_json_report_with_fail_exit_code(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "l114_drop_pity_audit_report.json"
            exit_code = audit.main([
                "--repo-root",
                str(REPO_ROOT),
                "--fixtures",
                str(audit.DEFAULT_FIXTURES),
                "--output",
                str(out_path),
            ])
            self.assertEqual(exit_code, 1)
            self.assertTrue(out_path.is_file())
            data = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(data["overall_status"], "FAIL")
            self.assertEqual(data["static_audit"]["status"], "FAIL")
            self.assertTrue(data["statistical_audit"]["post_filter_reproduced"])
            self.assertEqual(data["statistical_audit"]["pre_filter_control_status"], "PASS")


if __name__ == "__main__":
    unittest.main()
