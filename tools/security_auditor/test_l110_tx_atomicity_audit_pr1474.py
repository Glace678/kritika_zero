# 【模块职责】L110 事务原子性审计器回归测试套件，覆盖合成正负样本与真实服务端高危/守卫样本。
# 【上游入口与下游输出】验证 l110_tx_atomicity_audit_pr1474.py 对 3 类正样本 100% 检出率及负样本 0% 误报率。
# 【线程模型与不变量】纯只读静态测试，不修改 server-source 或任何数据库文件；临时输出写入系统临时目录。
# 【安全修改指南】运行方式：pytest -v tools/security_auditor/test_l110_tx_atomicity_audit_pr1474.py。

"""Regression tests for L110 transaction atomicity static auditor."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
FIXTURES_DIR = AUDITOR_DIR / "l110_fixtures"
SERVER_JAVA = REPO_ROOT / "server-source" / "src" / "main" / "java"

if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l110_tx_atomicity_audit_pr1474 as l110


def _audit_single(path: Path) -> l110.AuditReport:
    report = l110.AuditReport()
    l110.audit_file(path, report, base_dir=path.parent)
    return report


class TestL110SyntheticFixtures(unittest.TestCase):
    """Verify 100% detection on 3 P1 positive fixtures and 0% false positives on negative fixtures."""

    def test_positive_cross_conn_gold_toctou(self) -> None:
        report = _audit_single(FIXTURES_DIR / "PositiveCrossConnGoldToctou.java")
        hits = report.high_or_critical()
        self.assertEqual(len(hits), 1)
        self.assertEqual(hits[0].method_name, "spendGoldCrossConn")
        self.assertEqual(hits[0].rule_id, "CROSS_CONNECTION_TOCTOU")
        self.assertEqual(hits[0].severity, "CRITICAL")
        self.assertTrue(hits[0].is_asset_table)
        self.assertIn("game_character", hits[0].tables)
        self.assertTrue(hits[0].remediation)

    def test_positive_autocommit_delete_insert(self) -> None:
        report = _audit_single(FIXTURES_DIR / "PositiveAutocommitDeleteInsert.java")
        hits = report.high_or_critical()
        self.assertEqual(len(hits), 1)
        self.assertEqual(hits[0].method_name, "replaceInventorySlot")
        self.assertEqual(hits[0].rule_id, "AUTOCOMMIT_MULTI_DML")
        self.assertEqual(hits[0].severity, "CRITICAL")
        self.assertTrue(hits[0].is_asset_table)
        self.assertIn("character_inventory", hits[0].tables)
        self.assertTrue(hits[0].remediation)

    def test_positive_no_txn_balance_deduct(self) -> None:
        report = _audit_single(FIXTURES_DIR / "PositiveNoTxnBalanceDeduct.java")
        hits = report.high_or_critical()
        self.assertEqual(len(hits), 1)
        self.assertEqual(hits[0].method_name, "deductWithoutTxn")
        self.assertEqual(hits[0].rule_id, "AUTOCOMMIT_READ_CHECK_WRITE")
        self.assertEqual(hits[0].severity, "CRITICAL")
        self.assertTrue(hits[0].is_asset_table)
        self.assertIn("account", hits[0].tables)

    def test_negative_single_stmt_guards_zero_false_positives(self) -> None:
        report = _audit_single(FIXTURES_DIR / "NegativeSingleStmtGuard.java")
        self.assertEqual(report.high_or_critical(), [])
        guard_methods = {g.method_name for g in report.filtered_guards}
        self.assertEqual(
            guard_methods,
            {"atomicDeductCash", "atomicMarkClaimed", "atomicRecordRewardOnce"},
        )

    def test_negative_write_txn_recheck_and_fqn_constructor(self) -> None:
        report = _audit_single(FIXTURES_DIR / "NegativeWriteTxnRecheck.java")
        self.assertEqual(report.high_or_critical(), [])
        downgraded = {
            f.method_name for f in report.findings if f.rule_id == "TWO_PHASE_TXN_RECHECK_DOWNGRADED"
        }
        self.assertEqual(
            downgraded,
            {"spendGoldWithFqnWriteTxnRecheck", "attendWithInsertIgnoreExistsGuard"},
        )


class TestL110RealServerSources(unittest.TestCase):
    """Verify precision on real server-source positive and negative evidence points."""

    def test_inventory_dao_put_detected_critical(self) -> None:
        report = _audit_single(SERVER_JAVA / "org/jfzr/data/dao/InventoryDao.java")
        hits = [f for f in report.high_or_critical() if f.method_name == "put"]
        self.assertEqual(len(hits), 1)
        self.assertEqual(hits[0].rule_id, "AUTOCOMMIT_MULTI_DML")
        self.assertEqual(hits[0].severity, "CRITICAL")
        self.assertIn("character_inventory", hits[0].tables)

    def test_character_appearance_save_preset_detected_high(self) -> None:
        report = _audit_single(SERVER_JAVA / "org/jfzr/feature/CharacterAppearanceService.java")
        hits = [f for f in report.high_or_critical() if f.method_name == "savePreset"]
        # R4 已将 savePreset 迁移至单连接 WriteTxn，验证不再误报高危 TOCTOU
        self.assertEqual(hits, [])

    def test_stage_settlement_history_save_receipt_detected_high(self) -> None:
        report = _audit_single(SERVER_JAVA / "org/jfzr/data/dao/StageSettlementHistory.java")
        hits = [f for f in report.high_or_critical() if f.method_name == "saveReceipt"]
        self.assertEqual(len(hits), 1)
        self.assertEqual(hits[0].rule_id, "CROSS_CONNECTION_TOCTOU")
        self.assertIn(hits[0].severity, {"CRITICAL", "HIGH"})
        self.assertIn("stage_settlement_receipt", hits[0].tables)

    def test_character_wallet_store_deduct_cash_filtered(self) -> None:
        report = _audit_single(SERVER_JAVA / "org/jfzr/feature/CharacterWalletStore.java")
        self.assertEqual(report.high_or_critical(), [])
        guards = [g for g in report.filtered_guards if g.method_name == "deductCash"]
        self.assertEqual(len(guards), 1)
        self.assertEqual(guards[0].guard_reason, "single_stmt_where_predicate_guard")

    def test_inventory_storage_store_mark_claimed_filtered(self) -> None:
        report = _audit_single(SERVER_JAVA / "org/jfzr/feature/InventoryStorageStore.java")
        self.assertEqual(report.high_or_critical(), [])
        guards = [g for g in report.filtered_guards if g.method_name == "markClaimed"]
        self.assertEqual(len(guards), 1)
        self.assertEqual(guards[0].guard_reason, "single_stmt_where_predicate_guard")

    def test_progression_reward_store_record_reward_if_new_filtered(self) -> None:
        report = _audit_single(SERVER_JAVA / "org/jfzr/feature/ProgressionRewardStore.java")
        self.assertEqual(report.high_or_critical(), [])
        guards = [g for g in report.filtered_guards if g.method_name == "recordRewardIfNew"]
        self.assertEqual(len(guards), 1)
        self.assertEqual(guards[0].guard_reason, "single_stmt_conflict_or_ignore_guard")

    def test_solo_guild_progress_attend_downgraded(self) -> None:
        report = _audit_single(SERVER_JAVA / "org/jfzr/feature/SoloGuildProgress.java")
        self.assertEqual(report.high_or_critical(), [])
        info = [
            f for f in report.findings
            if f.method_name == "attend" and f.rule_id == "TWO_PHASE_TXN_RECHECK_DOWNGRADED"
        ]
        self.assertEqual(len(info), 1)
        self.assertEqual(info[0].severity, "INFO")

    def test_stage_clear_rewards_fqn_write_txn_no_false_positive(self) -> None:
        report = _audit_single(SERVER_JAVA / "org/jfzr/handler/StageClearRewards.java")
        self.assertEqual(report.high_or_critical(), [])


class TestL110AssetTablesAndCli(unittest.TestCase):
    """Verify asset table classification and CLI JSON report generation."""

    def test_asset_table_classification(self) -> None:
        for tbl in (
            "character_inventory",
            "game_character",
            "account",
            "p8_bank_account",
            "p8_bank_item",
            "track2_mail",
            "auction_listings",
            "auction_bids",
        ):
            self.assertTrue(l110.is_asset_table(tbl), f"Expected asset table: {tbl}")
        for tbl in ("p5_appearance_preset", "stage_settlement_receipt", "ui_tutorial_notice_policy"):
            self.assertFalse(l110.is_asset_table(tbl), f"Unexpected asset table: {tbl}")

    def test_cli_json_report_and_exit_code(self) -> None:
        pr1474_fixtures = (
            "PositiveCrossConnGoldToctou.java",
            "PositiveAutocommitDeleteInsert.java",
            "PositiveNoTxnBalanceDeduct.java",
            "NegativeSingleStmtGuard.java",
            "NegativeWriteTxnRecheck.java",
        )
        with tempfile.TemporaryDirectory() as tmpdir:
            iso_dir = Path(tmpdir) / "fixtures"
            iso_dir.mkdir()
            for fname in pr1474_fixtures:
                (iso_dir / fname).write_text(
                    (FIXTURES_DIR / fname).read_text(encoding="utf-8"), encoding="utf-8"
                )
            out_json = Path(tmpdir) / "l110_report.json"
            exit_code = l110.main(["--root", str(iso_dir), "--json", str(out_json), "--fail-on-high"])
            self.assertEqual(exit_code, 1)
            payload = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(payload["scanned_files"], 5)
            self.assertEqual(payload["high_or_critical_count"], 3)
            self.assertEqual(payload["filtered_guard_count"], 3)


if __name__ == "__main__":
    unittest.main()
