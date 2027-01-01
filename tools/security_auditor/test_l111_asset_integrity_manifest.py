#!/usr/bin/env python3
# 【模块职责】验证 L111 统一主入口的 47 资产确定性清单、千级文件性能、跨源 DBList/SQLite 对账与合并模式。
# 【上游入口与下游输出】通过 unittest 调用 l111_asset_integrity_manifest.py，校对真实仓库与临时夹具及统一 JSON Schema。
# 【线程模型与不变量】所有篡改、SQLite 与性能测试仅在 TemporaryDirectory 内执行，严禁写入或修改仓库内任何原版资产。
# 【安全修改指南】运行 python3 -m unittest discover -s tools/security_auditor -p "test_l111_*.py" -v 执行全量回归。
"""Unified regression tests for L111 Merkle manifest, performance, and cross-source verifier."""

from __future__ import annotations

from contextlib import redirect_stdout
import hashlib
import io
import json
from pathlib import Path
import re
import sqlite3
import statistics
import sys
import tempfile
import time
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[1]
SCHEMA_PATH = SCRIPT_DIR / "l111_manifest.schema.json"
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")

if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import l111_asset_integrity_manifest as cli  # noqa: E402
import l111_cross_source_bridge as bridge  # noqa: E402


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def run_cli(argv: list[str]) -> tuple[int, dict]:
    buf = io.StringIO()
    with redirect_stdout(buf):
        code = cli.main(argv)
    return code, json.loads(buf.getvalue())


def validate_manifest_schema(tc: unittest.TestCase, manifest: dict, schema: dict) -> None:
    mdef = schema["$defs"]["manifest"]
    tc.assertEqual(set(manifest.keys()), set(mdef["required"]))
    tc.assertEqual(manifest["schema_version"], mdef["properties"]["schema_version"]["const"])
    tc.assertEqual(manifest["hash_algorithm"], mdef["properties"]["hash_algorithm"]["const"])
    tc.assertRegex(manifest["merkle_root"], SHA256_RE)
    domains = set(schema["$defs"]["domain_name"]["enum"])
    tc.assertEqual(set(manifest["domain_roots"].keys()), domains)
    for digest in manifest["domain_roots"].values():
        tc.assertRegex(digest, SHA256_RE)
    asset_def = schema["$defs"]["asset_entry"]
    asset_req = set(asset_def["required"])
    asset_allowed = set(asset_def["properties"].keys())
    for entry in manifest["assets"]:
        tc.assertTrue(asset_req.issubset(entry.keys()))
        tc.assertTrue(set(entry.keys()).issubset(asset_allowed))
        tc.assertIn(entry["domain"], domains)
        for field in ("raw_sha256", "canonical_sha256", "semantic_sha256", "leaf_hash"):
            tc.assertRegex(entry[field], SHA256_RE)


def validate_audit_report_schema(tc: unittest.TestCase, report: dict, schema: dict) -> None:
    rdef = schema["$defs"]["audit_report"]
    tc.assertTrue(set(rdef["required"]).issubset(report.keys()))
    tc.assertTrue(set(report.keys()).issubset(set(rdef["properties"].keys())))
    tc.assertIn(report["mode"], ("verify", "diff"))
    adef = schema["$defs"]["alert"]
    alert_req = set(adef["required"])
    severities = set(adef["properties"]["severity"]["enum"])
    for alert in report["alerts"]:
        tc.assertEqual(set(alert.keys()), alert_req)
        tc.assertIn(alert["severity"], severities)
    if "cross_source_report" in report:
        validate_cross_source_schema(tc, report["cross_source_report"], schema)


def validate_cross_source_schema(tc: unittest.TestCase, report: dict, schema: dict) -> None:
    cdef = schema["$defs"]["cross_source_report"]
    for key in cdef["required"]:
        tc.assertIn(key, report)
    for key in cdef["properties"]["summary"]["required"]:
        tc.assertIn(key, report["summary"])
    alert_schema = schema["$defs"]["cross_source_alert"]
    allowed_drift = set(alert_schema["properties"]["drift_type"]["enum"])
    allowed_sev = set(alert_schema["properties"]["severity"]["enum"])
    allowed_reason = set(alert_schema["properties"]["reason"]["enum"])
    for alert in report["alerts"]:
        tc.assertEqual(set(alert.keys()), set(alert_schema["properties"].keys()))
        tc.assertIn(alert["drift_type"], allowed_drift)
        tc.assertIn(alert["severity"], allowed_sev)
        tc.assertIn(alert["reason"], allowed_reason)


def _create_sqlite_fixture(db_path: Path, rows: list[tuple[str, str]]) -> None:
    conn = sqlite3.connect(db_path)
    try:
        conn.execute(
            "CREATE TABLE sdb_source_import_state (source_file TEXT PRIMARY KEY, sha256 TEXT NOT NULL)"
        )
        conn.executemany("INSERT INTO sdb_source_import_state(source_file, sha256) VALUES(?, ?)", rows)
        conn.commit()
    finally:
        conn.close()


def _write_synthetic_workspace(base: Path, include_missing: bool = False) -> tuple[Path, Path, dict[str, str]]:
    repo_dir = base / "repo"
    tools_dir = repo_dir / "tools"
    tools_dir.mkdir(parents=True)
    (tools_dir / "p18_stock_catalog.py").write_bytes((REPO_ROOT / "tools" / "p18_stock_catalog.py").read_bytes())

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


def _create_mini_repo(base: Path) -> None:
    (base / "resource-minimal" / "Common" / "Database").mkdir(parents=True)
    (base / "resource-minimal" / "Common" / "Script" / "Formula").mkdir(parents=True)
    (base / "server-source" / "src" / "main" / "resources" / "admin-console").mkdir(parents=True)
    (base / "resource-minimal" / "Common" / "Database" / "DBList.xml").write_text(
        '<?xml version="1.0" encoding="UTF-8"?><allm><DatabaseList><Item value="/Database/Item.xml"/></DatabaseList></allm>\n',
        encoding="utf-8",
    )
    (base / "resource-minimal" / "Common" / "Script" / "Formula" / "GetDamage.lua").write_text(
        "-- damage formula\nfunction GetDamage(atk, def)\n  return atk * 1.5 - def\nend\n",
        encoding="utf-8",
    )
    (base / "server-source" / "src" / "main" / "resources" / "config.properties").write_text(
        "port.game=39035\nframe.mode=framed\n", encoding="utf-8",
    )
    (base / "server-source" / "src" / "main" / "resources" / "admin-console" / "app.js").write_text(
        "console.log(1);\n", encoding="utf-8",
    )


class TestL111ManifestAndPerformance(unittest.TestCase):
    """Verify 47-asset Merkle determinism, SDB read-only, self-tamper, and 1,024-file speed."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))

    def test_repo_47_assets_determinism_and_schema(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            m1_path = Path(tmp) / "m1.json"
            m2_path = Path(tmp) / "m2.json"
            code1, out1 = run_cli(["seal", "--repo-root", str(REPO_ROOT), "--output", str(m1_path)])
            code2, out2 = run_cli(["seal", "--repo-root", str(REPO_ROOT), "--output", str(m2_path)])
            self.assertEqual(code1, 0)
            self.assertEqual(code2, 0)
            self.assertEqual(m1_path.read_bytes(), m2_path.read_bytes())
            self.assertEqual(out1["merkle_root"], out2["merkle_root"])
            self.assertEqual(out1["domain_roots"], out2["domain_roots"])
            manifest = json.loads(m1_path.read_text(encoding="utf-8"))
            validate_manifest_schema(self, manifest, self.schema)
            self.assertEqual(manifest["summary"]["asset_count"], 47)
            self.assertEqual(manifest["summary"]["total_bytes"], 1415429)
            rel_paths = [item["rel_path"] for item in manifest["assets"]]
            self.assertEqual(rel_paths, sorted(rel_paths))
            self.assertFalse(any("admin-console" in p or p.endswith(".json") for p in rel_paths))

            v_code, v_report = run_cli(["verify", "--repo-root", str(REPO_ROOT), "--manifest", str(m1_path)])
            self.assertEqual(v_code, 0)
            self.assertTrue(v_report["ok"])
            validate_audit_report_schema(self, v_report, self.schema)

    def test_combined_verify_manifest_and_stock_catalog(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            m_path = Path(tmp) / "manifest.json"
            self.assertEqual(run_cli(["seal", "--repo-root", str(REPO_ROOT), "--output", str(m_path)])[0], 0)
            code, report = run_cli([
                "verify", "--repo-root", str(REPO_ROOT), "--manifest", str(m_path), "--with-stock-catalog",
            ])
            self.assertEqual(code, 0)
            self.assertTrue(report["ok"])
            validate_audit_report_schema(self, report, self.schema)
            self.assertIn("cross_source_report", report)
            self.assertEqual(report["cross_source_report"]["summary"]["status"], "PASS")
            self.assertEqual(report["cross_source_report"]["stock_catalog_coverage"]["registered_count"], 9)

    def test_external_resource_root_with_sdb_readonly(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            ext_res = root / "Resource"
            _create_mini_repo(repo)
            (ext_res / "Common" / "Database").mkdir(parents=True)
            sdb_path = ext_res / "Common" / "Database" / "static.sdb"
            conn = sqlite3.connect(sdb_path)
            conn.execute("CREATE TABLE items(id INTEGER PRIMARY KEY, price INTEGER)")
            conn.execute("INSERT INTO items VALUES (1001, 500)")
            conn.commit()
            conn.close()
            before_bytes = sdb_path.read_bytes()
            m_path = root / "manifest.json"
            code, _ = run_cli([
                "seal", "--repo-root", str(repo), "--resource-root", str(ext_res), "--output", str(m_path),
            ])
            self.assertEqual(code, 0)
            self.assertEqual(sdb_path.read_bytes(), before_bytes)
            for sidecar in ("-wal", "-shm", "-journal"):
                self.assertFalse(Path(f"{sdb_path}{sidecar}").exists())
            conn = sqlite3.connect(sdb_path)
            conn.execute("UPDATE items SET price = 1 WHERE id = 1001")
            conn.commit()
            conn.close()
            d_code, d_report = run_cli([
                "diff", "--repo-root", str(repo), "--resource-root", str(ext_res), "--manifest", str(m_path),
            ])
            self.assertEqual(d_code, 1)
            validate_audit_report_schema(self, d_report, self.schema)
            self.assertEqual(d_report["alerts"][0]["severity"], "CRITICAL")
            self.assertEqual(d_report["alerts"][0]["locator"], "sdb:table:items")

    def test_manifest_self_tamper_and_missing_added_assets(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            _create_mini_repo(repo)
            m_path = Path(tmp) / "manifest.json"
            run_cli(["seal", "--repo-root", str(repo), "--output", str(m_path)])
            data = json.loads(m_path.read_text(encoding="utf-8"))
            data["merkle_root"] = "0" * 64
            bad_m = Path(tmp) / "bad_manifest.json"
            bad_m.write_text(json.dumps(data), encoding="utf-8")
            code, report = run_cli(["verify", "--repo-root", str(repo), "--manifest", str(bad_m)])
            self.assertEqual(code, 1)
            self.assertTrue(any(a["attack_class"] == "manifest_tamper" for a in report["alerts"]))

            (repo / "server-source" / "src" / "main" / "resources" / "config.properties").unlink()
            (repo / "server-source" / "src" / "main" / "resources" / "extra_defaults.sql").write_text(
                "SELECT 1;\n", encoding="utf-8",
            )
            d_code, d_report = run_cli(["diff", "--repo-root", str(repo), "--manifest", str(m_path)])
            self.assertEqual(d_code, 1)
            by_file = {a["file_path"]: a for a in d_report["alerts"]}
            self.assertEqual(by_file["server-source/src/main/resources/config.properties"]["attack_class"], "asset_missing")
            self.assertEqual(by_file["server-source/src/main/resources/extra_defaults.sql"]["attack_class"], "asset_added")

    def test_thousand_file_verify_median_performance_and_single_byte_tamper(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            xml_dir = repo / "resource-minimal" / "Common" / "Database"
            lua_dir = repo / "resource-minimal" / "Common" / "Script" / "Formula"
            xml_dir.mkdir(parents=True)
            lua_dir.mkdir(parents=True)
            for idx in range(512):
                (xml_dir / f"table_{idx:04d}.xml").write_text(f'<root id="{idx}"><row v="{idx * 10}"/></root>\n', encoding="utf-8")
                (lua_dir / f"formula_{idx:04d}.lua").write_text(f"function F{idx}(x)\n  return x + {idx}\nend\n", encoding="utf-8")
            m_path = Path(tmp) / "manifest_1024.json"
            self.assertEqual(run_cli(["seal", "--repo-root", str(repo), "--output", str(m_path)])[0], 0)
            timings: list[float] = []
            for _ in range(3):
                t0 = time.perf_counter()
                v_code, v_report = run_cli(["verify", "--repo-root", str(repo), "--manifest", str(m_path)])
                timings.append((time.perf_counter() - t0) * 1000.0)
                self.assertEqual(v_code, 0)
                self.assertTrue(v_report["ok"])
                self.assertEqual(v_report["checked_files"], 1024)
            self.assertLessEqual(statistics.median(timings), 3000.0)

            target = xml_dir / "table_0333.xml"
            raw = bytearray(target.read_bytes())
            raw[-2] = ord("9") if raw[-2] != ord("9") else ord("8")
            target.write_bytes(bytes(raw))
            bad_code, bad_report = run_cli(["verify", "--repo-root", str(repo), "--manifest", str(m_path)])
            self.assertEqual(bad_code, 1)
            self.assertFalse(bad_report["ok"])
            self.assertEqual(len(bad_report["alerts"]), 1)
            self.assertEqual(bad_report["alerts"][0]["file_path"], "resource-minimal/Common/Database/table_0333.xml")


class TestL111CrossSourceVerifier(unittest.TestCase):
    """Verify minimal repo mode, external asset checks, and 4 SQLite bridge scenarios."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))

    def test_minimal_repo_real_dblist_zero_false_positives(self) -> None:
        code, report = run_cli(["verify", "--repo-root", str(REPO_ROOT), "--with-stock-catalog"])
        self.assertEqual(code, 0)
        validate_cross_source_schema(self, report, self.schema)
        summary = report["summary"]
        self.assertEqual(report["mode"], "minimal_repo")
        self.assertEqual(summary["total_registrations"], 299)
        self.assertEqual(summary["in_repo"], 1)
        self.assertEqual(summary["expected_external_snapshot"], 298)
        self.assertEqual(summary["missing_required_asset"], 0)
        self.assertEqual(summary["unexpected_drift"], 0)
        self.assertEqual(summary["status"], "PASS")
        in_repo_files = [e["source_file"] for e in report["entries"] if e["classification"] == bridge.CLASS_IN_REPO]
        self.assertEqual(in_repo_files, ["SpecialOfferCashShopInfo.xml"])
        coverage = report["stock_catalog_coverage"]
        self.assertEqual(coverage["target_count"], 9)
        self.assertEqual(coverage["registered_count"], 9)
        self.assertEqual(coverage["missing_from_dblist"], [])

    def test_external_resource_missing_required_asset_reports_critical(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo_dir, ext_root, _ = _write_synthetic_workspace(Path(tmp), include_missing=True)
            code, report = run_cli([
                "verify", "--repo-root", str(repo_dir), "--external-resource", str(ext_root), "--with-stock-catalog",
            ])
            self.assertEqual(code, 1)
            validate_cross_source_schema(self, report, self.schema)
            self.assertEqual(report["summary"]["missing_required_asset"], 1)
            self.assertEqual(report["alerts"][0]["source_file"], "Stage/PracticeStageInfo.xml")
            self.assertEqual(report["alerts"][0]["severity"], "CRITICAL")

    def test_sqlite_scenario_1_normal_sync_passes_and_stays_readonly(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            repo_dir, ext_root, digests = _write_synthetic_workspace(base)
            db_path = base / "game.db"
            _create_sqlite_fixture(db_path, sorted(digests.items()))
            before_bytes = db_path.read_bytes()
            code, report = run_cli([
                "verify", "--repo-root", str(repo_dir), "--external-resource", str(ext_root),
                "--sdb-sqlite", str(db_path), "--with-stock-catalog",
            ])
            self.assertEqual(code, 0)
            validate_cross_source_schema(self, report, self.schema)
            audit = report["sqlite_import_audit"]
            self.assertIn("mode=ro&immutable=1", audit["read_only_uri"])
            self.assertEqual(audit["verified_matches"], len(digests))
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
            code, report = run_cli([
                "verify", "--repo-root", str(repo_dir), "--external-resource", str(ext_root),
                "--sdb-sqlite", str(db_path), "--with-stock-catalog",
            ])
            self.assertEqual(code, 1)
            validate_cross_source_schema(self, report, self.schema)
            alert = report["alerts"][0]
            self.assertEqual(alert["source_file"], "RoleCombatInfo.xml")
            self.assertEqual(alert["reason"], "HASH_MISMATCH")
            self.assertEqual(alert["severity"], "CRITICAL")

    def test_sqlite_scenario_3_backdoor_unregistered_table_detected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            repo_dir, ext_root, digests = _write_synthetic_workspace(base)
            rows = list(sorted(digests.items())) + [("HiddenBackdoorReward.xml", "f" * 64)]
            db_path = base / "backdoor.db"
            _create_sqlite_fixture(db_path, rows)
            code, report = run_cli([
                "verify", "--repo-root", str(repo_dir), "--external-resource", str(ext_root),
                "--sdb-sqlite", str(db_path), "--with-stock-catalog",
            ])
            self.assertEqual(code, 1)
            validate_cross_source_schema(self, report, self.schema)
            alert = report["alerts"][0]
            self.assertEqual(alert["source_file"], "HiddenBackdoorReward.xml")
            self.assertEqual(alert["reason"], "UNREGISTERED_IMPORT_TABLE")
            self.assertEqual(alert["severity"], "CRITICAL")

    def test_sqlite_scenario_4_missing_imported_table_detected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            repo_dir, ext_root, digests = _write_synthetic_workspace(base)
            rows = [(k, v) for k, v in sorted(digests.items()) if k != "ReturneeInfo.xml"]
            db_path = base / "missing_table.db"
            _create_sqlite_fixture(db_path, rows)
            code, report = run_cli([
                "verify", "--repo-root", str(repo_dir), "--external-resource", str(ext_root),
                "--sdb-sqlite", str(db_path), "--with-stock-catalog",
            ])
            self.assertEqual(code, 1)
            validate_cross_source_schema(self, report, self.schema)
            alert = report["alerts"][0]
            self.assertEqual(alert["source_file"], "ReturneeInfo.xml")
            self.assertEqual(alert["reason"], "MISSING_IMPORTED_TABLE")
            self.assertEqual(alert["severity"], "CRITICAL")


if __name__ == "__main__":
    unittest.main()
