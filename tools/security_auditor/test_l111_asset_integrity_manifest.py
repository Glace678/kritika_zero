#!/usr/bin/env python3
# 【模块职责】对 L111 只读跨源桥接核验器执行自动化回归，覆盖精简仓库模式、外部缺表与 4 种 SQLite 导入态场景。
# 【上游入口与下游输出】通过 unittest 运行，使用自包含临时目录与只读 SQLite 夹具验证 CLI 退出码与 JSON Schema 契约。
# 【线程模型与不变量】全部用例仅在 TemporaryDirectory 内读写，不依赖外部绝对路径，也不修改仓库内任何存量文件。
# 【安全修改指南】运行 python3 -m unittest discover -s tools/security_auditor -p "test_l111_*.py" -v 执行全量回归。
"""Automated regression tests for L111 read-only cross-source asset integrity verifier."""

from __future__ import annotations

import hashlib
import io
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[1]
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import l111_asset_integrity_manifest as cli  # noqa: E402
import l111_cross_source_bridge as bridge  # noqa: E402


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _create_sqlite_fixture(db_path: Path, rows: list[tuple[str, str]]) -> None:
    conn = sqlite3.connect(db_path)
    try:
        conn.execute(
            "CREATE TABLE sdb_source_import_state "
            "(source_file TEXT PRIMARY KEY, sha256 TEXT NOT NULL)"
        )
        conn.executemany(
            "INSERT INTO sdb_source_import_state(source_file, sha256) VALUES(?, ?)",
            rows,
        )
        conn.commit()
    finally:
        conn.close()


def _write_synthetic_workspace(base: Path, include_missing: bool = False) -> tuple[Path, Path, dict[str, str]]:
    repo_dir = base / "repo"
    tools_dir = repo_dir / "tools"
    tools_dir.mkdir(parents=True)
    stock_src = (REPO_ROOT / "tools" / "p18_stock_catalog.py").read_bytes()
    (tools_dir / "p18_stock_catalog.py").write_bytes(stock_src)

    repo_db = repo_dir / "resource-minimal" / "Common" / "Database"
    repo_db.mkdir(parents=True)
    ext_root = base / "external_resource"
    ext_db = ext_root / "Common" / "Database"
    ext_db.mkdir(parents=True)

    stock_tables = [
        ("SpecialOfferCashShopInfoPath", "/Database/SpecialOfferCashShopInfo.xml", True),
        ("ArmorGaugeInfoPath", "/Database/ArmorGaugeInfo.xml", False),
        ("ToughnessGaugeInfoPath", "/Database/ToughnessGaugeInfo.xml", False),
        ("StageCorrectSettingInfoPath", "/Database/StageCorrectSettingInfo.xml", False),
        ("RoleCombatInfoPath", "/Database/RoleCombatInfo.xml", False),
        ("ReturneeInfoPath", "/Database/ReturneeInfo.xml", False),
        ("EnhanceFailRewardInfoPath", "/Database/Item/EnhanceFailRewardInfo.xml", False),
        ("InheritEnhanceInfoPath", "/Database/Item/InheritEnhanceInfo.xml", False),
        ("AvatarDyePaletteInfoPath", "/Database/item/AvatarDyePaletteInfo.xml", False),
        ("PracticeStageInfoPath", "/Database/Stage/PracticeStageInfo.xml", False),
    ]

    xml_lines = ['<?xml version="1.0" encoding="utf-8"?>', '<allm version="(0,0)">', '  <DatabaseList type="Apple::Sdb">']
    digests: dict[str, str] = {}
    for tag, reg_path, in_repo in stock_tables:
        xml_lines.append(f'    <{tag} type="resource" value="{reg_path}" />')
        rel = reg_path.removeprefix("/Database/")
        payload = f'<?xml version="1.0" encoding="utf-8"?><root><item id="{tag}" /></root>\n'.encode("utf-8")
        if in_repo:
            target = repo_db / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(payload)
            digests[rel] = _sha256(payload)
            continue
        if include_missing and tag == "PracticeStageInfoPath":
            continue
        target = ext_db / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(payload)
        digests[rel] = _sha256(payload)
    xml_lines.extend(["  </DatabaseList>", "</allm>", ""])
    (repo_db / "DBList.xml").write_text("\n".join(xml_lines), encoding="utf-8")
    return repo_dir, ext_root, digests


def _assert_matches_schema(test_case: unittest.TestCase, report: dict) -> None:
    schema_path = SCRIPT_DIR / "l111_manifest.schema.json"
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    for key in schema["required"]:
        test_case.assertIn(key, report)
    summary_required = schema["properties"]["summary"]["required"]
    for key in summary_required:
        test_case.assertIn(key, report["summary"])
    alert_schema = schema["properties"]["alerts"]["items"]
    allowed_drift = set(alert_schema["properties"]["drift_type"]["enum"])
    allowed_sev = set(alert_schema["properties"]["severity"]["enum"])
    allowed_reason = set(alert_schema["properties"]["reason"]["enum"])
    for alert in report["alerts"]:
        for key in alert_schema["required"]:
            test_case.assertIn(key, alert)
        test_case.assertEqual(set(alert.keys()), set(alert_schema["properties"].keys()))
        test_case.assertIn(alert["drift_type"], allowed_drift)
        test_case.assertIn(alert["severity"], allowed_sev)
        test_case.assertIn(alert["reason"], allowed_reason)


class TestL111CrossSourceVerifier(unittest.TestCase):
    """Verify minimal repo mode, external asset checks, and 4 SQLite bridge scenarios."""

    def test_minimal_repo_real_dblist_zero_false_positives(self) -> None:
        buf = io.StringIO()
        with redirect_stdout(buf):
            code = cli.main(["verify", "--repo-root", str(REPO_ROOT), "--with-stock-catalog"])
        self.assertEqual(code, 0)
        report = json.loads(buf.getvalue())
        _assert_matches_schema(self, report)
        summary = report["summary"]
        self.assertEqual(report["mode"], "minimal_repo")
        self.assertEqual(summary["total_registrations"], 299)
        self.assertEqual(summary["in_repo"], 1)
        self.assertEqual(summary["expected_external_snapshot"], 298)
        self.assertEqual(summary["missing_required_asset"], 0)
        self.assertEqual(summary["unexpected_drift"], 0)
        self.assertEqual(summary["status"], "PASS")
        in_repo_files = [
            e["source_file"]
            for e in report["entries"]
            if e["classification"] == bridge.CLASS_IN_REPO
        ]
        self.assertEqual(in_repo_files, ["SpecialOfferCashShopInfo.xml"])
        coverage = report["stock_catalog_coverage"]
        self.assertIsNotNone(coverage)
        self.assertEqual(coverage["target_count"], 9)
        self.assertEqual(coverage["registered_count"], 9)
        self.assertEqual(coverage["missing_from_dblist"], [])

    def test_external_resource_missing_required_asset_reports_critical(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo_dir, ext_root, _ = _write_synthetic_workspace(Path(tmp), include_missing=True)
            buf = io.StringIO()
            with redirect_stdout(buf):
                code = cli.main([
                    "verify",
                    "--repo-root", str(repo_dir),
                    "--external-resource", str(ext_root),
                    "--with-stock-catalog",
                ])
            self.assertEqual(code, 1)
            report = json.loads(buf.getvalue())
            _assert_matches_schema(self, report)
            self.assertEqual(report["summary"]["missing_required_asset"], 1)
            self.assertEqual(report["summary"]["critical_alerts"], 1)
            alert = report["alerts"][0]
            self.assertEqual(alert["source_file"], "Stage/PracticeStageInfo.xml")
            self.assertEqual(alert["drift_type"], "MISSING_REQUIRED_ASSET")
            self.assertEqual(alert["severity"], "CRITICAL")

    def test_sqlite_scenario_1_normal_sync_passes_and_stays_readonly(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            repo_dir, ext_root, digests = _write_synthetic_workspace(base)
            db_path = base / "game.db"
            _create_sqlite_fixture(db_path, sorted(digests.items()))
            before_bytes = db_path.read_bytes()

            buf = io.StringIO()
            with redirect_stdout(buf):
                code = cli.main([
                    "verify",
                    "--repo-root", str(repo_dir),
                    "--external-resource", str(ext_root),
                    "--sdb-sqlite", str(db_path),
                    "--with-stock-catalog",
                ])
            self.assertEqual(code, 0)
            report = json.loads(buf.getvalue())
            _assert_matches_schema(self, report)
            self.assertEqual(report["summary"]["unexpected_drift"], 0)
            self.assertEqual(report["summary"]["status"], "PASS")
            audit = report["sqlite_import_audit"]
            self.assertIn("?mode=ro", audit["read_only_uri"])
            self.assertEqual(audit["verified_matches"], len(digests))
            self.assertEqual(audit["hash_mismatches"], 0)
            self.assertEqual(audit["unregistered_tables"], 0)
            self.assertEqual(audit["missing_imported_tables"], 0)
            self.assertEqual(db_path.read_bytes(), before_bytes)
            for sidecar in ("-wal", "-shm", "-journal"):
                self.assertFalse(Path(str(db_path) + sidecar).exists())

    def test_sqlite_scenario_2_tampered_hash_detected_as_critical(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            repo_dir, ext_root, digests = _write_synthetic_workspace(base)
            tampered_rows = dict(digests)
            tampered_rows["RoleCombatInfo.xml"] = "0" * 64
            db_path = base / "tampered.db"
            _create_sqlite_fixture(db_path, sorted(tampered_rows.items()))

            buf = io.StringIO()
            with redirect_stdout(buf):
                code = cli.main([
                    "verify",
                    "--repo-root", str(repo_dir),
                    "--external-resource", str(ext_root),
                    "--sdb-sqlite", str(db_path),
                    "--with-stock-catalog",
                ])
            self.assertEqual(code, 1)
            report = json.loads(buf.getvalue())
            _assert_matches_schema(self, report)
            self.assertEqual(report["sqlite_import_audit"]["hash_mismatches"], 1)
            self.assertEqual(len(report["alerts"]), 1)
            alert = report["alerts"][0]
            self.assertEqual(alert["source_file"], "RoleCombatInfo.xml")
            self.assertEqual(alert["expected_sha256"], digests["RoleCombatInfo.xml"])
            self.assertEqual(alert["actual_sha256"], "0" * 64)
            self.assertEqual(alert["imported_sha256"], "0" * 64)
            self.assertEqual(alert["drift_type"], "UNEXPECTED_IMPORT_DRIFT")
            self.assertEqual(alert["reason"], "HASH_MISMATCH")
            self.assertEqual(alert["severity"], "CRITICAL")

    def test_sqlite_scenario_3_backdoor_unregistered_table_detected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            repo_dir, ext_root, digests = _write_synthetic_workspace(base)
            rows = list(sorted(digests.items()))
            backdoor_sha = "f" * 64
            rows.append(("HiddenBackdoorReward.xml", backdoor_sha))
            db_path = base / "backdoor.db"
            _create_sqlite_fixture(db_path, rows)

            buf = io.StringIO()
            with redirect_stdout(buf):
                code = cli.main([
                    "verify",
                    "--repo-root", str(repo_dir),
                    "--external-resource", str(ext_root),
                    "--sdb-sqlite", str(db_path),
                    "--with-stock-catalog",
                ])
            self.assertEqual(code, 1)
            report = json.loads(buf.getvalue())
            _assert_matches_schema(self, report)
            self.assertEqual(report["sqlite_import_audit"]["unregistered_tables"], 1)
            alert = report["alerts"][0]
            self.assertEqual(alert["source_file"], "HiddenBackdoorReward.xml")
            self.assertIsNone(alert["expected_sha256"])
            self.assertEqual(alert["actual_sha256"], backdoor_sha)
            self.assertEqual(alert["drift_type"], "UNEXPECTED_IMPORT_DRIFT")
            self.assertEqual(alert["reason"], "UNREGISTERED_IMPORT_TABLE")
            self.assertEqual(alert["severity"], "CRITICAL")

    def test_sqlite_scenario_4_missing_imported_table_detected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            repo_dir, ext_root, digests = _write_synthetic_workspace(base)
            rows = [(k, v) for k, v in sorted(digests.items()) if k != "ReturneeInfo.xml"]
            db_path = base / "missing_table.db"
            _create_sqlite_fixture(db_path, rows)

            buf = io.StringIO()
            with redirect_stdout(buf):
                code = cli.main([
                    "verify",
                    "--repo-root", str(repo_dir),
                    "--external-resource", str(ext_root),
                    "--sdb-sqlite", str(db_path),
                    "--with-stock-catalog",
                ])
            self.assertEqual(code, 1)
            report = json.loads(buf.getvalue())
            _assert_matches_schema(self, report)
            self.assertEqual(report["sqlite_import_audit"]["missing_imported_tables"], 1)
            alert = report["alerts"][0]
            self.assertEqual(alert["source_file"], "ReturneeInfo.xml")
            self.assertEqual(alert["expected_sha256"], digests["ReturneeInfo.xml"])
            self.assertIsNone(alert["actual_sha256"])
            self.assertIsNone(alert["imported_sha256"])
            self.assertEqual(alert["drift_type"], "UNEXPECTED_IMPORT_DRIFT")
            self.assertEqual(alert["reason"], "MISSING_IMPORTED_TABLE")
            self.assertEqual(alert["severity"], "CRITICAL")


if __name__ == "__main__":
    unittest.main()
