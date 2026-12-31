# 【模块职责】验证 L125 四大灾难故障注入场景与多维度恢复健康闸门（含脏快照自动降级）。
# 【上游入口与下游输出】unittest 发现并执行全部单测，覆盖 4 类灾难注入、闸门边界与 CLI 报告。
# 【线程模型与不变量】每个用例使用独立 TemporaryDirectory，串行无状态污染，不触碰任何存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest discover -s tools/ops_dr -p "test_l125_*.py" -v。

import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

from l125_snapshot_dr_drill_pr1471 import (
    create_pitr_snapshot,
    fault_drop_core_table_pitr_rollback,
    fault_main_db_truncate_and_page_corrupt,
    fault_snapshot_1byte_bitflip_fallback,
    fault_wal_corrupt_silent_loss,
    init_drill_db,
    main,
    restore_with_fallback,
    validate_db_health,
    verify_snapshot_gate,
)


class TestL125SnapshotDrDrill(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="test_l125_dr_")
        self.work_dir = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_scenario_1_main_db_truncate_and_page_corrupt(self) -> None:
        result = fault_main_db_truncate_and_page_corrupt(self.work_dir)
        self.assertTrue(result["passed"])
        self.assertFalse(result["post_fault"]["healthy"])
        self.assertEqual(result["restore_evidence"]["selected_snapshot"], "pitr_s1")
        self.assertEqual(result["restore_evidence"]["post_restore_health"]["integrity_check"], "ok")
        self.assertEqual(len(result["post_restore_sha256"]), 64)

    def test_scenario_2_wal_corrupt_silent_loss(self) -> None:
        result = fault_wal_corrupt_silent_loss(self.work_dir)
        self.assertTrue(result["passed"])
        self.assertEqual(result["intercept_reason"], "BASELINE_INVARIANT_MISMATCH")
        self.assertEqual(result["restore_evidence"]["selected_snapshot"], "pitr_s2")
        restored = result["restore_evidence"]["post_restore_health"]["metrics"]
        self.assertEqual(restored["row_counts"]["dr_gold_ledger"], 7)
        self.assertEqual(restored["total_ledger_gold"], 6500)

    def test_scenario_3_drop_core_table_pitr_rollback(self) -> None:
        result = fault_drop_core_table_pitr_rollback(self.work_dir)
        self.assertTrue(result["passed"])
        self.assertEqual(result["post_fault"]["integrity_check"], "ok")
        self.assertEqual(result["intercept_reason"], "MISSING_CORE_TABLES")
        self.assertIn("game_character", result["post_fault"]["missing_tables"])
        self.assertEqual(result["restore_evidence"]["selected_snapshot"], "pitr_t1")
        restored = result["restore_evidence"]["post_restore_health"]["metrics"]
        self.assertEqual(restored["row_counts"]["game_character"], 2)
        self.assertEqual(restored["total_ledger_gold"], 1500)

    def test_scenario_4_snapshot_1byte_bitflip_fallback(self) -> None:
        result = fault_snapshot_1byte_bitflip_fallback(self.work_dir)
        self.assertTrue(result["passed"])
        self.assertEqual(result["intercept_reason"], "REJECTED_SHA256_MISMATCH")
        rejected = result["restore_evidence"]["rejected_snapshots"]
        self.assertEqual(len(rejected), 1)
        self.assertEqual(rejected[0]["pitr_id"], "pitr_latest")
        self.assertEqual(result["restore_evidence"]["selected_snapshot"], "pitr_prev")
        restored = result["restore_evidence"]["post_restore_health"]["metrics"]
        self.assertEqual(restored["total_ledger_gold"], 1500)

    def test_foreign_key_violation_rejected_by_health_gate(self) -> None:
        db_path = self.work_dir / "fk_bad.sqlite"
        init_drill_db(db_path)
        conn = sqlite3.connect(db_path)
        try:
            conn.execute("PRAGMA foreign_keys=OFF")
            conn.execute(
                "INSERT INTO dr_gold_ledger(character_id, delta, tag) VALUES (9999, 10, 'orphan')"
            )
            conn.commit()
        finally:
            conn.close()
        health = validate_db_health(db_path)
        self.assertFalse(health["healthy"])
        self.assertEqual(health["reason"], "FOREIGN_KEY_VIOLATION")
        self.assertTrue(health["foreign_key_violations"])

    def test_all_snapshots_corrupted_raises_runtime_error(self) -> None:
        db_path = self.work_dir / "all_bad.sqlite"
        snap_dir = self.work_dir / "snaps"
        init_drill_db(db_path)
        entry = create_pitr_snapshot(db_path, snap_dir, "pitr_only")
        snap_file = snap_dir / entry["filename"]
        data = bytearray(snap_file.read_bytes())
        data[len(data) // 2] ^= 0x01
        snap_file.write_bytes(data)
        verdict = verify_snapshot_gate(entry, snap_dir)
        self.assertFalse(verdict["passed"])
        self.assertEqual(verdict["reason"], "REJECTED_SHA256_MISMATCH")
        with self.assertRaises(RuntimeError):
            restore_with_fallback(db_path, snap_dir)

    def test_cli_faults_mode_writes_report(self) -> None:
        report_path = self.work_dir / "l125_faults_report.json"
        exit_code = main(["--mode", "faults", "--report", str(report_path)])
        self.assertEqual(exit_code, 0)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["fault_scenarios_passed"], 4)
        self.assertEqual(report["fault_scenarios_total"], 4)
        self.assertTrue(report["all_passed"])
        self.assertEqual(len(report["scenarios"]), 4)


if __name__ == "__main__":
    unittest.main()
