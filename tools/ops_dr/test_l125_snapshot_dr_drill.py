# 【模块职责】统一验证 L125 并发 WAL 热备、真实 schema.sql 四类灾难故障矩阵、沙箱护栏与 Java 21 DAO 契约闭环。
# 【上游入口与下游输出】通过 python3 -m unittest discover -s tools/ops_dr -p "test_l125*.py" -v 执行并输出断言结论。
# 【线程模型与不变量】每个用例使用独立 TemporaryDirectory，不触碰任何仓库生产目录或存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增断言时保留正反例覆盖，避免放宽 TPS、外键、账实守恒或 Java DAO 契约门禁。
"""L125 统一灾备演练套件单元测试与跨栈契约回归测试。"""

from __future__ import annotations

import contextlib
import io
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest

OPS_DR_DIR = Path(__file__).resolve().parent
if str(OPS_DR_DIR) not in sys.path:
    sys.path.insert(0, str(OPS_DR_DIR))

import l125_dr_faults as faults
import l125_dr_schema as schema
import l125_snapshot_dr_drill as drill
import l125_snapshot_dr_drill_pr1471 as pr1471_compat
import l125_snapshot_dr_drill_pr1509 as pr1509_compat


class TestL125SnapshotDrDrill(unittest.TestCase):
    """覆盖边界防护、真实表契约、双引擎并发热备、四类故障注入与 Java 21 跨栈验真。"""

    def test_rejects_production_work_dirs(self) -> None:
        """拒绝仓库根目录及受保护生产/源码路径作为演练工作目录。"""
        protected_candidates = (
            drill.REPO_ROOT,
            drill.REPO_ROOT / "app",
            drill.REPO_ROOT / "app" / "data",
            drill.REPO_ROOT / "server-source",
            drill.REPO_ROOT / "resource-minimal",
        )
        for candidate in protected_candidates:
            with self.subTest(path=str(candidate)):
                with self.assertRaises(ValueError):
                    drill.validate_sandbox_work_dir(candidate)

    def test_schema_initialization_and_pragmas(self) -> None:
        """验证真实 schema.sql、装备背包表、账本表与现网 PRAGMA 语义一致。"""
        with tempfile.TemporaryDirectory(prefix="l125_schema_") as tmp_dir:
            db_path = Path(tmp_dir) / "schema_check.sqlite"
            baseline = drill.init_drill_database(db_path, writer_count=4)
            conn = drill.open_wal_connection(db_path)
            try:
                journal_mode = conn.execute("PRAGMA journal_mode").fetchone()[0].lower()
                foreign_keys = conn.execute("PRAGMA foreign_keys").fetchone()[0]
                busy_timeout = conn.execute("PRAGMA busy_timeout").fetchone()[0]
                tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
            finally:
                conn.close()
            self.assertEqual(journal_mode, "wal")
            self.assertEqual(foreign_keys, 1)
            self.assertEqual(busy_timeout, drill.BUSY_TIMEOUT_MS)
            required_tables = {
                "account", "game_character", "character_progress",
                "character_equipment", "character_inventory", "dr_gold_ledger", "track2_mail",
            }
            self.assertTrue(required_tables.issubset(tables))
            self.assertEqual(len(baseline.inventory_ids), 4)
            self.assertEqual(baseline.initial_total_gold, baseline.initial_alice_gold + baseline.initial_bob_gold)

    def test_fault_db_uses_real_schema_columns(self) -> None:
        """验证故障矩阵建库使用真实 schema.sql 与装备/背包/账本列，无合成表漂移。"""
        with tempfile.TemporaryDirectory(prefix="l125_real_cols_") as tmp_dir:
            db_path = Path(tmp_dir) / "fault_real.sqlite"
            faults.init_fault_drill_db(db_path)
            conn = sqlite3.connect(str(db_path))
            try:
                acc_cols = {r[1] for r in conn.execute("PRAGMA table_info(account)").fetchall()}
                inv_cols = {r[1] for r in conn.execute("PRAGMA table_info(character_inventory)").fetchall()}
                eq_cols = {r[1] for r in conn.execute("PRAGMA table_info(character_equipment)").fetchall()}
            finally:
                conn.close()
            self.assertTrue({"login", "password_hash", "publisher", "banned", "cash_point"}.issubset(acc_cols))
            self.assertTrue({"slot_key", "slot_index", "item_serial", "item_id", "durability", "stack_count", "equipped"}.issubset(inv_cols))
            self.assertTrue({"character_id", "slot", "equip_id", "instance_id"}.issubset(eq_cols))

    def test_concurrent_dual_engine_drill_passes(self) -> None:
        """验证 4 线程 >=200 TPS 并发下 VACUUM INTO 与单步 backup(pages=-1) 双引擎全通过。"""
        with tempfile.TemporaryDirectory(prefix="l125_dual_") as tmp_dir:
            work_dir = Path(tmp_dir)
            report = drill.run_drill(
                work_dir=work_dir, mode="concurrent", engine_mode="dual",
                writers=4, checkpoints=2, min_tps=200.0, checkpoint_interval=0.2,
            )
            self.assertTrue(report["passed"], msg=json.dumps(report, ensure_ascii=False))
            self.assertGreaterEqual(report["observed_tps"], 200.0)
            self.assertEqual(report["writer_errors"], 0)
            self.assertEqual(report["hot_backup_success_rate"], 1.0)
            self.assertEqual(report["integrity_check"], "ok")
            self.assertEqual(report["foreign_key_violations"], 0)
            self.assertEqual(report["torn_transfers"], 0)
            self.assertGreater(report["inventory_updates"], 0)
            self.assertEqual([item["engine"] for item in report["checkpoints"]], ["vacuum_into", "backup_single_step"])
            manifest = json.loads((work_dir / "manifest.json").read_text(encoding="utf-8"))
            self.assertEqual(len(manifest["checkpoints"]), 2)
            for item in report["checkpoints"]:
                self.assertTrue(item["sha256_verified"])
                self.assertTrue(item["pitr_watermark_ok"])
                self.assertFalse(item["wal_sidecar_exists"])
                self.assertGreaterEqual(item["ledger_rows"], 1)

    def test_detects_torn_transfer_and_sha256_mismatch(self) -> None:
        """篡改快照金币制造账实撕裂后，验真必须检出 torn_transfers 与 SHA-256 失配。"""
        with tempfile.TemporaryDirectory(prefix="l125_tamper_") as tmp_dir:
            work_dir = Path(tmp_dir)
            db_path, snap_path = work_dir / "live.sqlite", work_dir / "snap.sqlite"
            baseline = drill.init_drill_database(db_path, writer_count=2)
            conn = drill.open_wal_connection(db_path)
            try:
                drill._execute_single_write_tx(conn, baseline, worker_id=0, tx_seq=0)
            finally:
                conn.close()
            drill.capture_snapshot(db_path, snap_path, "vacuum_into")
            original_sha = drill.compute_sha256(snap_path)
            tamper = sqlite3.connect(str(snap_path))
            try:
                tamper.execute("UPDATE game_character SET gold = gold - 77 WHERE id = ?", (baseline.alice_id,))
                tamper.commit()
            finally:
                tamper.close()
            result = drill.verify_snapshot(snap_path, original_sha, baseline, expected_ledger_min_rows=1)
            self.assertFalse(result["sha256_verified"])
            self.assertGreater(result["torn_transfers"], 0)
            self.assertFalse(result["gold_conserved"])

    def test_detects_foreign_key_violation(self) -> None:
        """快照中存在悬挂外键记录时，PRAGMA foreign_key_check 必须检出违例。"""
        with tempfile.TemporaryDirectory(prefix="l125_fk_") as tmp_dir:
            work_dir = Path(tmp_dir)
            db_path, snap_path = work_dir / "live.sqlite", work_dir / "snap_fk.sqlite"
            baseline = drill.init_drill_database(db_path, writer_count=2)
            drill.capture_snapshot(db_path, snap_path, "backup_single_step")
            broken = sqlite3.connect(str(snap_path))
            try:
                broken.execute("PRAGMA foreign_keys=OFF")
                broken.execute(
                    "INSERT INTO dr_gold_ledger(from_character_id, to_character_id, amount, worker_id) VALUES (99999, ?, 10, 0)",
                    (baseline.bob_id,),
                )
                broken.commit()
            finally:
                broken.close()
            new_sha = drill.compute_sha256(snap_path)
            result = drill.verify_snapshot(snap_path, new_sha, baseline, expected_ledger_min_rows=1)
            self.assertGreater(result["foreign_key_violations"], 0)

    def test_scenario_1_main_db_truncate_and_page_corrupt(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l125_s1_") as tmp_dir:
            result = faults.fault_main_db_truncate_and_page_corrupt(Path(tmp_dir))
            self.assertTrue(result["passed"])
            self.assertFalse(result["post_fault"]["healthy"])
            self.assertEqual(result["restore_evidence"]["selected_snapshot"], "pitr_s1")
            self.assertEqual(result["restore_evidence"]["post_restore_health"]["integrity_check"], "ok")
            self.assertEqual(len(result["post_restore_sha256"]), 64)

    def test_scenario_2_wal_corrupt_silent_loss(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l125_s2_") as tmp_dir:
            result = faults.fault_wal_corrupt_silent_loss(Path(tmp_dir))
            self.assertTrue(result["passed"])
            self.assertEqual(result["intercept_reason"], "BASELINE_INVARIANT_MISMATCH")
            self.assertEqual(result["restore_evidence"]["selected_snapshot"], "pitr_s2")
            restored = result["restore_evidence"]["post_restore_health"]["metrics"]
            self.assertEqual(restored["row_counts"]["dr_gold_ledger"], 7)
            self.assertEqual(restored["total_ledger_gold"], 6500)

    def test_scenario_3_drop_core_table_pitr_rollback(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l125_s3_") as tmp_dir:
            result = faults.fault_drop_core_table_pitr_rollback(Path(tmp_dir))
            self.assertTrue(result["passed"])
            self.assertEqual(result["post_fault"]["integrity_check"], "ok")
            self.assertEqual(result["intercept_reason"], "MISSING_CORE_TABLES")
            self.assertIn("game_character", result["post_fault"]["missing_tables"])
            self.assertEqual(result["restore_evidence"]["selected_snapshot"], "pitr_t1")
            restored = result["restore_evidence"]["post_restore_health"]["metrics"]
            self.assertEqual(restored["row_counts"]["game_character"], 2)
            self.assertEqual(restored["total_ledger_gold"], 1500)

    def test_scenario_4_snapshot_1byte_bitflip_fallback(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l125_s4_") as tmp_dir:
            result = faults.fault_snapshot_1byte_bitflip_fallback(Path(tmp_dir))
            self.assertTrue(result["passed"])
            self.assertEqual(result["intercept_reason"], "REJECTED_SHA256_MISMATCH")
            rejected = result["restore_evidence"]["rejected_snapshots"]
            self.assertEqual(len(rejected), 1)
            self.assertEqual(rejected[0]["pitr_id"], "pitr_latest")
            self.assertEqual(result["restore_evidence"]["selected_snapshot"], "pitr_prev")
            restored = result["restore_evidence"]["post_restore_health"]["metrics"]
            self.assertEqual(restored["total_ledger_gold"], 1500)

    def test_foreign_key_violation_rejected_by_health_gate(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l125_fk_gate_") as tmp_dir:
            db_path = Path(tmp_dir) / "fk_bad.sqlite"
            faults.init_fault_drill_db(db_path)
            conn = sqlite3.connect(str(db_path))
            try:
                conn.execute("PRAGMA foreign_keys=OFF")
                conn.execute(
                    "INSERT INTO dr_gold_ledger(from_character_id, to_character_id, amount, worker_id, tx_ref) "
                    "VALUES (9999, 1, 10, 0, 'orphan')"
                )
                conn.commit()
            finally:
                conn.close()
            health = faults.validate_db_health(db_path)
            self.assertFalse(health["healthy"])
            self.assertEqual(health["reason"], "FOREIGN_KEY_VIOLATION")
            self.assertTrue(health["foreign_key_violations"])

    def test_all_snapshots_corrupted_raises_runtime_error(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l125_all_bad_") as tmp_dir:
            work_dir = Path(tmp_dir)
            db_path, snap_dir = work_dir / "all_bad.sqlite", work_dir / "snaps"
            faults.init_fault_drill_db(db_path)
            entry = faults.create_pitr_snapshot(db_path, snap_dir, "pitr_only")
            snap_file = snap_dir / entry["filename"]
            data = bytearray(snap_file.read_bytes())
            data[len(data) // 2] ^= 0x01
            snap_file.write_bytes(data)
            verdict = faults.verify_snapshot_gate(entry, snap_dir)
            self.assertFalse(verdict["passed"])
            self.assertEqual(verdict["reason"], "REJECTED_SHA256_MISMATCH")
            with self.assertRaises(RuntimeError):
                faults.restore_with_fallback(db_path, snap_dir)

    def test_fault_recovered_dbs_pass_java_dao_contract_test(self) -> None:
        """场景 3 PITR 回滚与场景 4 脏快照降级恢复库均须 100% 通过 L125ContractDrTest 校验。"""
        server_jar = schema.ensure_java_artifacts(Path("/tmp/l125-build"), Path("/tmp/l125-test-classes"))
        with tempfile.TemporaryDirectory(prefix="l125_java_faults_") as tmp_dir:
            base = Path(tmp_dir)
            for tag, runner in (
                ("s3_pitr", faults.fault_drop_core_table_pitr_rollback),
                ("s4_bitflip", faults.fault_snapshot_1byte_bitflip_fallback),
            ):
                with self.subTest(scenario=tag):
                    res = runner(base / tag)
                    restored_db = Path(res["restored_db_path"])
                    baseline_json = base / f"{tag}_baseline.json"
                    report_json = base / f"{tag}_java_report.json"
                    baseline = schema.extract_pitr_baseline(restored_db, res["post_restore_sha256"])
                    baseline_json.write_text(json.dumps(baseline, indent=2, ensure_ascii=False), encoding="utf-8")
                    schema.invoke_java_contract_test(
                        server_jar, Path("/tmp/l125-test-classes"), restored_db, baseline_json, report_json, 5000
                    )
                    java_report = json.loads(report_json.read_text(encoding="utf-8"))
                    checks = java_report["dao_contract_checks"]
                    self.assertTrue(checks["all_passed"])
                    self.assertEqual(checks["accounts_verified"], 2)
                    self.assertEqual(checks["characters_verified"], 2)
                    self.assertEqual(checks["inventory_items_verified"], 3)
                    self.assertEqual(checks["equipment_entries_verified"], 2)
                    self.assertEqual(checks["ledger_row_count"], 2)
                    self.assertEqual(checks["ledger_total_amount"], 1500)

    def test_cli_modes_and_legacy_wrappers(self) -> None:
        """验证统一 CLI（concurrent/faults/full）及 _pr1471/_pr1509 兼容入口均输出合规 JSON。"""
        with tempfile.TemporaryDirectory(prefix="l125_cli_all_") as tmp_dir:
            base = Path(tmp_dir)
            conc_report = base / "concurrent.json"
            fault_report = base / "faults.json"
            full_report = base / "full.json"
            compat_fault_report = base / "compat_1471.json"
            compat_full_report = base / "compat_1509.json"
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(drill.main(["--mode", "concurrent", "--min-tps", "200", "--checkpoint-interval", "0.15", "--report", str(conc_report)]), 0)
                self.assertEqual(drill.main(["--mode", "faults", "--report", str(fault_report)]), 0)
                self.assertEqual(drill.main(["--mode", "full", "--target-size-mb", "1", "--report", str(full_report)]), 0)
                self.assertEqual(pr1471_compat.main(["--report", str(compat_fault_report)]), 0)
                self.assertEqual(pr1509_compat.main(["--target-size-mb", "1", "--report", str(compat_full_report)]), 0)
            conc_data = json.loads(conc_report.read_text(encoding="utf-8"))
            self.assertTrue(conc_data["passed"])
            self.assertGreaterEqual(conc_data["observed_tps"], 200.0)
            fault_data = json.loads(fault_report.read_text(encoding="utf-8"))
            self.assertEqual(fault_data["fault_scenarios_passed"], 4)
            self.assertTrue(fault_data["all_passed"])
            full_data = json.loads(full_report.read_text(encoding="utf-8"))
            self.assertTrue(full_data["passed"])
            self.assertGreaterEqual(full_data["writer_tps"], 200.0)
            self.assertEqual(full_data["writer_errors"], 0)
            self.assertEqual(full_data["fault_scenarios_passed"], 4)
            self.assertTrue(full_data["dao_contract_checks"]["all_passed"])
            self.assertLessEqual(full_data["total_rto_ms"], 5000.0)
            self.assertTrue(json.loads(compat_fault_report.read_text(encoding="utf-8"))["all_passed"])
            self.assertTrue(json.loads(compat_full_report.read_text(encoding="utf-8"))["dao_contract_checks"]["all_passed"])


if __name__ == "__main__":
    unittest.main()
