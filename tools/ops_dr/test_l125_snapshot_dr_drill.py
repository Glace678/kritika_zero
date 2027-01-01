# 【模块职责】验证 L125 并发 WAL 热备演练器的沙箱边界、表契约、双引擎热备一致性与篡改检出能力。
# 【上游入口与下游输出】通过 python3 -m unittest discover -s tools/ops_dr -p "test_l125_*.py" -v 执行并输出断言结论。
# 【线程模型与不变量】每个用例使用独立 TemporaryDirectory，不触碰任何仓库生产目录或存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增断言时保留正反例覆盖，避免放宽 TPS、外键或账实守恒门禁。
"""L125 并发 WAL 热备演练器单元测试套件。"""

from __future__ import annotations

import contextlib
import io
import json
import os
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest
from unittest import mock

OPS_DR_DIR = Path(__file__).resolve().parent
if str(OPS_DR_DIR) not in sys.path:
    sys.path.insert(0, str(OPS_DR_DIR))

import l125_snapshot_dr_drill as drill
import l125_snapshot_dr_drill_pr1509 as pr1509


class TestL125SnapshotDrDrill(unittest.TestCase):
    """覆盖边界防护、表契约、双引擎并发热备、篡改检出与 CLI 报告。"""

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
                tables = {
                    row[0]
                    for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
                }
            finally:
                conn.close()
            self.assertEqual(journal_mode, "wal")
            self.assertEqual(foreign_keys, 1)
            self.assertEqual(busy_timeout, drill.BUSY_TIMEOUT_MS)
            required_tables = {
                "account",
                "game_character",
                "character_progress",
                "character_equipment",
                "character_inventory",
                "dr_gold_ledger",
                "track2_mail",
            }
            self.assertTrue(required_tables.issubset(tables))
            self.assertEqual(len(baseline.inventory_ids), 4)
            self.assertEqual(baseline.initial_total_gold, baseline.initial_alice_gold + baseline.initial_bob_gold)

    def test_concurrent_dual_engine_drill_passes(self) -> None:
        """验证 4 线程 >=200 TPS 并发下 VACUUM INTO 与单步 backup(pages=-1) 双引擎全通过。"""
        with tempfile.TemporaryDirectory(prefix="l125_dual_") as tmp_dir:
            work_dir = Path(tmp_dir)
            report = drill.run_drill(
                work_dir=work_dir,
                mode="concurrent",
                engine_mode="dual",
                writers=4,
                checkpoints=2,
                min_tps=200.0,
                checkpoint_interval=0.2,
            )
            self.assertTrue(report["passed"], msg=json.dumps(report, ensure_ascii=False))
            self.assertGreaterEqual(report["observed_tps"], 200.0)
            self.assertEqual(report["writer_errors"], 0)
            self.assertEqual(report["hot_backup_success_rate"], 1.0)
            self.assertEqual(report["integrity_check"], "ok")
            self.assertEqual(report["foreign_key_violations"], 0)
            self.assertEqual(report["torn_transfers"], 0)
            self.assertGreater(report["inventory_updates"], 0)
            engines = [item["engine"] for item in report["checkpoints"]]
            self.assertEqual(engines, ["vacuum_into", "backup_single_step"])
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
            db_path = work_dir / "live.sqlite"
            snap_path = work_dir / "snap.sqlite"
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
            db_path = work_dir / "live.sqlite"
            snap_path = work_dir / "snap_fk.sqlite"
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

    def test_cli_writes_json_report(self) -> None:
        """验证 CLI --mode concurrent --min-tps 200 --report 输出合规 JSON 且返回 0。"""
        with tempfile.TemporaryDirectory(prefix="l125_cli_") as tmp_dir:
            report_path = Path(tmp_dir) / "cli_report.json"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                exit_code = drill.main(
                    [
                        "--mode",
                        "concurrent",
                        "--min-tps",
                        "200",
                        "--checkpoint-interval",
                        "0.15",
                        "--report",
                        str(report_path),
                    ]
                )
            self.assertEqual(exit_code, 0)
            self.assertTrue(report_path.is_file())
            payload = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertTrue(payload["passed"])
            self.assertGreaterEqual(payload["observed_tps"], 200.0)
            self.assertEqual(payload["writer_errors"], 0)
            self.assertEqual(payload["hot_backup_success_rate"], 1.0)
            self.assertEqual(payload["integrity_check"], "ok")
            self.assertEqual(payload["foreign_key_violations"], 0)
            self.assertEqual(payload["torn_transfers"], 0)


class TestL125SnapshotDrDrillPr1509(unittest.TestCase):
    """覆盖 PR1509 演练脚本的受保护目录护栏、全链路恢复计时与真实 WAL/位翻转故障注入。"""

    def _prepare_small_snapshot(self, work_dir: Path) -> tuple[Path, str]:
        live_db = work_dir / "live.db"
        snapshot_db = work_dir / "hot_snapshot.db"
        pr1509.init_live_database(live_db, target_size_bytes=0)
        pr1509.perform_online_hot_backup(live_db, snapshot_db)
        return snapshot_db, pr1509.sha256_file(snapshot_db)

    def test_pr1509_rejects_protected_work_dirs(self) -> None:
        """PR1509 CLI --work-dir 指向仓库根目录或受保护路径时必须抛出 ValueError。"""
        with tempfile.TemporaryDirectory(prefix="l125_pr1509_guard_") as tmp_dir:
            report_path = Path(tmp_dir) / "report.json"
            protected_candidates = (
                pr1509.REPO_ROOT,
                pr1509.REPO_ROOT / "app",
                pr1509.REPO_ROOT / "app" / "data",
                pr1509.REPO_ROOT / "server-source",
                pr1509.REPO_ROOT / "resource-minimal",
                pr1509.REPO_ROOT / "docs",
            )
            for candidate in protected_candidates:
                with self.subTest(path=str(candidate)):
                    with self.assertRaises(ValueError):
                        pr1509.main(["--work-dir", str(candidate), "--report", str(report_path)])

    def test_pr1509_restore_snapshot_timings_fsync_and_cleanup(self) -> None:
        """验证 restore_snapshot 全链路计时包含 SHA-256 验真、fsync 落盘与完整性校验，失败时清理临时文件。"""
        with tempfile.TemporaryDirectory(prefix="l125_pr1509_restore_") as tmp_dir:
            work_dir = Path(tmp_dir)
            snapshot_db, snap_sha = self._prepare_small_snapshot(work_dir)
            target_db = work_dir / "restored.db"

            with mock.patch.object(pr1509.os, "fsync", wraps=os.fsync) as mock_fsync:
                timings = pr1509.restore_snapshot(snapshot_db, target_db, expected_sha256=snap_sha)

            self.assertEqual(mock_fsync.call_count, 1)
            for key in ("sha256_verify_ms", "copy_fsync_ms", "integrity_check_ms", "python_restore_ms"):
                self.assertIn(key, timings)
                self.assertGreaterEqual(timings[key], 0.0)
            self.assertGreaterEqual(
                timings["python_restore_ms"] + 0.05,
                timings["sha256_verify_ms"] + timings["copy_fsync_ms"] + timings["integrity_check_ms"],
            )
            self.assertEqual(pr1509.sha256_file(target_db), snap_sha)
            self.assertFalse((work_dir / "restored.db.restore_tmp").exists())

            with self.assertRaises(ValueError):
                pr1509.restore_snapshot(snapshot_db, target_db, expected_sha256="0" * 64)

            with mock.patch.object(pr1509.os, "fsync", side_effect=OSError("simulated fsync error")):
                with self.assertRaises(OSError):
                    pr1509.restore_snapshot(snapshot_db, target_db, expected_sha256=snap_sha)
            self.assertFalse((work_dir / "restored.db.restore_tmp").exists())

    def test_pr1509_wal_corrupted_and_bitflip_fallback(self) -> None:
        """验证 WAL 损坏前断言必检出未检查点丢数，且 1 字节位翻转脏快照被拒并降级至上一健康快照。"""
        with tempfile.TemporaryDirectory(prefix="l125_pr1509_faults_") as tmp_dir:
            work_dir = Path(tmp_dir)
            snapshot_db, snap_sha = self._prepare_small_snapshot(work_dir)
            restored_db, final_timings, chain = pr1509.run_fault_scenarios(snapshot_db, snap_sha, work_dir)

            scenarios = {item["scenario"]: item for item in chain}
            self.assertEqual(
                list(scenarios.keys()),
                ["db_deleted", "header_corrupted", "wal_corrupted", "snapshot_bitflip_fallback", "logical_wipe"],
            )
            self.assertTrue(scenarios["wal_corrupted"]["fault_detected"])
            self.assertEqual(
                scenarios["snapshot_bitflip_fallback"]["rejected_snapshots"],
                ["hot_snapshot_bitflip.db"],
            )
            self.assertEqual(scenarios["snapshot_bitflip_fallback"]["selected_snapshot"], snapshot_db.name)
            self.assertEqual(pr1509.sha256_file(restored_db), snap_sha)
            self.assertGreaterEqual(final_timings["python_restore_ms"], 0.0)

            dirty_only = work_dir / "dirty_only.db"
            dirty_only.write_bytes(snapshot_db.read_bytes())
            with dirty_only.open("r+b") as handle:
                handle.seek(dirty_only.stat().st_size // 2)
                orig = handle.read(1)
                handle.seek(dirty_only.stat().st_size // 2)
                handle.write(bytes([orig[0] ^ 0x01]))
            with self.assertRaises(RuntimeError):
                pr1509.restore_with_fallback([(dirty_only, snap_sha)], restored_db)


if __name__ == "__main__":
    unittest.main()
