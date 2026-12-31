# 【模块职责】验证 L125 并发 WAL 热备演练器的沙箱边界、表契约、双引擎热备一致性与篡改检出能力。
# 【上游入口与下游输出】通过 python3 -m unittest discover -s tools/ops_dr -p "test_l125_*.py" -v 执行并输出断言结论。
# 【线程模型与不变量】每个用例使用独立 TemporaryDirectory，不触碰任何仓库生产目录或存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增断言时保留正反例覆盖，避免放宽 TPS、外键或账实守恒门禁。
"""L125 并发 WAL 热备演练器单元测试套件。"""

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

import l125_snapshot_dr_drill as drill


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


if __name__ == "__main__":
    unittest.main()
