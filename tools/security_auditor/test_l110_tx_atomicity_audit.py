# 【模块职责】L110 静态审计器单元测试：验证 P3 合成正样本、安全对照负样本及真实源码证据。
# 【上游入口与下游输出】通过 python3 -m unittest 运行，校验规则精度、分级与零误报边界。
# 【线程模型与不变量】纯只读静态测试，不修改生产源码、不连接数据库。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增 L110 规则时同步补充对应正样本与安全对照用例。
from __future__ import annotations

import contextlib
import io
import json
from pathlib import Path
import shutil
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
FIXTURES_DIR = AUDITOR_DIR / "l110_fixtures"
SERVER_JAVA = REPO_ROOT / "server-source" / "src" / "main" / "java"

if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l110_tx_atomicity_audit as audit  # noqa: E402


class L110SyntheticFixturesTest(unittest.TestCase):
    def test_p3_missing_catch_rollback_fixture(self) -> None:
        fixture = FIXTURES_DIR / "P3MissingCatchRollbackFixture.java"
        findings = audit.audit_paths([fixture])
        by_method = {(f.method_name, f.rule_id): f for f in findings}

        self.assertIn(("readWithoutRollback", audit.RULE_MISSING_ROLLBACK), by_method)
        self.assertEqual(by_method[("readWithoutRollback", audit.RULE_MISSING_ROLLBACK)].severity, "MEDIUM")

        self.assertIn(("bareBeginWithoutRollback", audit.RULE_MISSING_ROLLBACK), by_method)
        self.assertEqual(by_method[("bareBeginWithoutRollback", audit.RULE_MISSING_ROLLBACK)].severity, "MEDIUM")

        self.assertIn(("writeWithoutRollback", audit.RULE_MISSING_ROLLBACK), by_method)
        self.assertEqual(by_method[("writeWithoutRollback", audit.RULE_MISSING_ROLLBACK)].severity, "HIGH")

    def test_p3_early_return_no_rollback_fixture(self) -> None:
        fixture = FIXTURES_DIR / "P3EarlyReturnNoRollbackFixture.java"
        findings = audit.audit_paths([fixture])
        early_returns = [f for f in findings if f.rule_id == audit.RULE_EARLY_RETURN]
        missing_rb = [f for f in findings if f.rule_id == audit.RULE_MISSING_ROLLBACK]

        self.assertEqual(len(early_returns), 2)
        self.assertTrue(all(f.severity == "HIGH" for f in early_returns))
        self.assertTrue(all(f.method_name == "snapshotWithEarlyReturns" for f in early_returns))
        self.assertEqual(len(missing_rb), 1)

    def test_p3_unclosed_connection_fixture_and_factory_exclusion(self) -> None:
        fixture = FIXTURES_DIR / "P3UnclosedConnectionFixture.java"
        findings = audit.audit_paths([fixture])
        leaked_methods = {f.method_name for f in findings if f.rule_id == audit.RULE_CONN_LEAK}

        self.assertEqual(leaked_methods, {"leakedDbOpen", "leakedDriverManager"})
        self.assertNotIn("factoryReturnsConnection", leaked_methods)
        self.assertNotIn("closedInFinally", leaked_methods)
        self.assertTrue(all(f.severity == "HIGH" for f in findings))

    def test_p3_wal_pinning_nested_io_fixture(self) -> None:
        fixture = FIXTURES_DIR / "P3WalPinningNestedIoFixture.java"
        findings = audit.audit_paths([fixture])
        wal_hits = [f for f in findings if f.rule_id == audit.RULE_WAL_PINNING]

        self.assertEqual(len(wal_hits), 1)
        hit = wal_hits[0]
        self.assertEqual(hit.severity, "HIGH")
        self.assertEqual(hit.method_name, "sendAllInsideTx")
        self.assertIn("featureDb.inventory", hit.message)
        self.assertIn("sendPacket", hit.message)
        self.assertIn("DatabaseLease", hit.boundary_note)

    def test_p3_safe_controls_zero_findings(self) -> None:
        fixture = FIXTURES_DIR / "P3SafeControlsFixture.java"
        findings = audit.audit_paths([fixture])
        self.assertEqual(findings, [])


class L110RealCodebaseEvidenceTest(unittest.TestCase):
    def test_equipment_loadout_snapshot_hits_early_returns_l50_l55(self) -> None:
        target = SERVER_JAVA / "org/jfzr/data/dao/EquipmentLoadoutSnapshot.java"
        findings = audit.audit_paths([target])
        early_lines = sorted(
            f.line
            for f in findings
            if f.method_name == "snapshot" and f.rule_id == audit.RULE_EARLY_RETURN
        )
        self.assertEqual(early_lines, [50, 55])
        self.assertTrue(
            any(
                f.method_name == "snapshot" and f.rule_id == audit.RULE_MISSING_ROLLBACK and f.line == 48
                for f in findings
            )
        )

    def test_quest_history_snapshot_hits_bare_begin_and_ignores_replace_notice_list(self) -> None:
        target = SERVER_JAVA / "org/jfzr/data/dao/QuestHistorySnapshot.java"
        findings = audit.audit_paths([target])
        self.assertTrue(
            any(
                f.method_name == "snapshot" and f.rule_id == audit.RULE_MISSING_ROLLBACK and f.line == 30
                for f in findings
            )
        )
        self.assertFalse(any(f.method_name == "replaceNoticeList" for f in findings))

    def test_backpack_sender_hits_high_wal_pinning_with_lease_boundary(self) -> None:
        target = SERVER_JAVA / "org/jfzr/feature/BackpackSender.java"
        findings = audit.audit_paths([target])
        wal_hits = [
            f for f in findings if f.method_name == "sendAll" and f.rule_id == audit.RULE_WAL_PINNING
        ]
        self.assertEqual(len(wal_hits), 1)
        self.assertEqual(wal_hits[0].severity, "HIGH")
        self.assertIn("featureDb.inventory", wal_hits[0].message)
        self.assertIn("send(...)", wal_hits[0].message)
        self.assertIn("DatabaseLease", wal_hits[0].boundary_note)
        self.assertTrue(
            any(f.method_name == "sendAll" and f.rule_id == audit.RULE_MISSING_ROLLBACK for f in findings)
        )

    def test_real_negative_controls_have_zero_findings(self) -> None:
        safe_targets = [
            SERVER_JAVA / "org/jfzr/feature/CharacterAppearanceService.java",
            SERVER_JAVA / "org/jfzr/feature/WriteTxn.java",
            SERVER_JAVA / "org/jfzr/economy/EconomyTransaction.java",
            SERVER_JAVA / "org/jfzr/feature/SqliteTx.java",
            SERVER_JAVA / "org/jfzr/data/DatabaseLease.java",
            SERVER_JAVA / "org/jfzr/data/dao/EquipmentPresetPreview.java",
        ]
        findings = audit.audit_paths(safe_targets)
        self.assertEqual(findings, [])


class L110CliReportTest(unittest.TestCase):
    def test_json_output_and_fail_on_exit_code(self) -> None:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = audit.main([str(FIXTURES_DIR / "P3WalPinningNestedIoFixture.java"), "--format", "json", "--fail-on", "high"])
        self.assertEqual(rc, 1)
        payload = json.loads(buf.getvalue())
        self.assertGreaterEqual(payload["by_severity"]["HIGH"], 1)
        self.assertIn(audit.RULE_WAL_PINNING, payload["by_rule"])

        buf_safe = io.StringIO()
        with contextlib.redirect_stdout(buf_safe):
            rc_safe = audit.main([str(FIXTURES_DIR / "P3SafeControlsFixture.java"), "--format", "json", "--fail-on", "low"])
        self.assertEqual(rc_safe, 0)
        self.assertEqual(json.loads(buf_safe.getvalue())["total"], 0)


class L110UnifiedEngineTest(unittest.TestCase):
    def test_canonical_cli_fixtures_15_pos_and_20_neg(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l110_unified_") as tmp:
            json_out = Path(tmp) / "fixtures_report.json"
            md_out = Path(tmp) / "fixtures_report.md"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = audit.main([
                    "--repo",
                    str(REPO_ROOT),
                    "--scan-dir",
                    str(FIXTURES_DIR),
                    "--json-out",
                    str(json_out),
                    "--md-out",
                    str(md_out),
                    "--fail-on",
                    "NONE",
                ])
            self.assertEqual(rc, 0)
            payload = json.loads(json_out.read_text(encoding="utf-8"))
            pos_hits = {
                Path(f["file"]).name
                for f in payload["findings"]
                if Path(f["file"]).name.startswith("L110Pos")
            }
            neg_hits = {
                Path(f["file"]).name
                for f in payload["findings"]
                if Path(f["file"]).name.startswith("L110Neg")
            }
            self.assertEqual(len(pos_hits), 15, f"期望 15/15 正样本检出，实际 {sorted(pos_hits)}")
            self.assertLessEqual(len(neg_hits), 1, f"期望 20 个负样本误报 <= 1，实际 {sorted(neg_hits)}")
            self.assertFalse(
                any(Path(f["file"]).name == "P3SafeControlsFixture.java" for f in payload["findings"]),
                "P3SafeControlsFixture 不应产生误报",
            )
            md_text = md_out.read_text(encoding="utf-8")
            self.assertIn("五类反模式分布", md_text)
            self.assertIn("资产域风险等级表", md_text)

    def test_canonical_wal_pinning_and_lease_boundary_note(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l110_wal_") as tmp:
            tmp_dir = Path(tmp)
            shutil.copy2(FIXTURES_DIR / "P3WalPinningNestedIoFixture.java", tmp_dir / "P3WalPinningNestedIoFixture.java")
            report = audit.run_audit(tmp_dir, scan_dir=tmp_dir)
            manual_hits = [f for f in report["findings"] if f["rule_id"] == audit.RULE_MANUAL_LEAK]
            self.assertEqual(len(manual_hits), 1)
            self.assertIn("DatabaseLease", manual_hits[0].get("boundary_note", ""))
            self.assertIn("sendPacket", manual_hits[0]["message"])

    def test_canonical_lock_order_ratchet_blocks_new_inversion(self) -> None:
        baseline_path = AUDITOR_DIR / "l110_lock_order_baseline.json"
        self.assertTrue(baseline_path.is_file())
        with tempfile.TemporaryDirectory(prefix="l110_ratchet_") as tmp:
            tmp_dir = Path(tmp)
            shutil.copy2(FIXTURES_DIR / "P5DirectReversePairFixture.java", tmp_dir / "P5DirectReversePairFixture.java")
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = audit.main([
                    "--repo",
                    str(tmp_dir),
                    "--scan-dir",
                    str(tmp_dir),
                    "--lock-order-baseline",
                    str(baseline_path),
                    "--fail-on",
                    "NONE",
                ])
            self.assertEqual(rc, 1)

    def test_canonical_redline_observation_only_no_recommendation(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l110_redline_") as tmp:
            tmp_dir = Path(tmp)
            data_dir = tmp_dir / "server-source" / "src" / "main" / "java" / "org" / "jfzr" / "data"
            data_dir.mkdir(parents=True)
            (data_dir / "SampleMigration.java").write_text(
                "package org.jfzr.data;\n"
                "public class SampleMigration {\n"
                "  public static void apply(Database db) throws Exception {\n"
                "    try (var conn = db.open()) {\n"
                "      conn.setAutoCommit(false);\n"
                "      try (var st = conn.createStatement()) {\n"
                "        st.executeUpdate(\"INSERT INTO meta(k) VALUES('1')\");\n"
                "      }\n"
                "      conn.commit();\n"
                "    }\n"
                "  }\n"
                "}\n",
                encoding="utf-8",
            )
            report = audit.run_audit(tmp_dir, scan_dir=data_dir)
            redline_hits = [f for f in report["findings"] if f["redline"]]
            self.assertGreater(len(redline_hits), 0)
            for item in redline_hits:
                self.assertIsNone(item["recommendation"])


if __name__ == "__main__":
    unittest.main()
