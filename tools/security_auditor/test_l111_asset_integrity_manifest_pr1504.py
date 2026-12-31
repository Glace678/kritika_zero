#!/usr/bin/env python3
"""【模块职责】验证 L111 两级确定性 Merkle 清单与 seal/verify/diff 三模式审计器的全量契约与性能回归。
【上游入口与下游输出】通过 unittest 调用 l111_asset_integrity_manifest.py，校对真实仓库资产、临时篡改夹具与 JSON Schema。
【线程模型与不变量】所有篡改、新增、缺失与千文件性能测试仅在 TemporaryDirectory 内执行，严禁修改仓库原版资产。
【安全修改指南】扩展资产域或告警结构时，同步补充端到端篡改断言与 schema 校验用例。
"""
from __future__ import annotations

import contextlib
import io
import json
from pathlib import Path
import re
import sqlite3
import tempfile
import time
import unittest

import tools.security_auditor.l111_asset_integrity_manifest as auditor

REPO_ROOT = Path(__file__).resolve().parents[2]
SCHEMA_PATH = Path(__file__).resolve().with_name("l111_manifest.schema.json")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")


def validate_manifest_against_schema(manifest: dict, schema: dict) -> None:
    req = set(schema["required"])
    if set(manifest.keys()) != req:
        raise AssertionError(f"Manifest keys mismatch: {set(manifest.keys())} != {req}")
    if manifest["schema_version"] != schema["properties"]["schema_version"]["const"]:
        raise AssertionError("schema_version mismatch")
    if manifest["hash_algorithm"] != schema["properties"]["hash_algorithm"]["const"]:
        raise AssertionError("hash_algorithm mismatch")
    if not SHA256_RE.match(manifest["merkle_root"]):
        raise AssertionError("invalid merkle_root hex")
    domains = set(schema["$defs"]["domain_name"]["enum"])
    if set(manifest["domain_roots"].keys()) != domains:
        raise AssertionError("domain_roots keys mismatch")
    for digest in manifest["domain_roots"].values():
        if not SHA256_RE.match(digest):
            raise AssertionError("invalid domain_root hex")
    asset_req = set(schema["$defs"]["asset_entry"]["required"])
    for entry in manifest["assets"]:
        if set(entry.keys()) != asset_req:
            raise AssertionError(f"asset entry keys mismatch: {entry.get('rel_path')}")
        if entry["domain"] not in domains:
            raise AssertionError(f"unknown domain: {entry['domain']}")
        for field in ("raw_sha256", "canonical_sha256", "semantic_sha256", "leaf_hash"):
            if not SHA256_RE.match(entry[field]):
                raise AssertionError(f"invalid {field} in {entry['rel_path']}")


def validate_report_against_schema(report: dict, schema: dict) -> None:
    report_def = schema["$defs"]["audit_report"]
    if set(report.keys()) != set(report_def["required"]):
        raise AssertionError("audit_report keys mismatch")
    if report["mode"] not in ("verify", "diff"):
        raise AssertionError(f"unexpected mode: {report['mode']}")
    alert_req = set(schema["$defs"]["alert"]["required"])
    severities = set(schema["$defs"]["alert"]["properties"]["severity"]["enum"])
    for alert in report["alerts"]:
        if set(alert.keys()) != alert_req:
            raise AssertionError(f"alert keys mismatch: {alert}")
        if alert["severity"] not in severities:
            raise AssertionError(f"invalid severity: {alert['severity']}")


def run_cli(argv: list[str]) -> tuple[int, dict]:
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        code = auditor.main(argv)
    return code, json.loads(buf.getvalue())


def create_fixture_repo(base: Path) -> None:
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
    (base / "server-source" / "src" / "main" / "resources" / "opcodes.csv").write_text(
        "# opcode,name,direction\n0x0002,Apple::Protocol::ChannelListResult,S2C\n0x0040,Apple::Protocol::Buy,C2S\n",
        encoding="utf-8",
    )
    (base / "server-source" / "src" / "main" / "resources" / "equipment_defaults.sql").write_text(
        "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER, panel_attack_power INTEGER);\n"
        "INSERT OR IGNORE INTO weapon_display_config VALUES (71916, 44000);\n",
        encoding="utf-8",
    )
    (base / "server-source" / "src" / "main" / "resources" / "sbox_encode.bin").write_bytes(bytes(range(256)) * 16)
    (base / "server-source" / "src" / "main" / "resources" / "config.properties").write_text(
        "port.game=39035\nframe.mode=framed\n", encoding="utf-8",
    )
    (base / "server-source" / "src" / "main" / "resources" / "admin-console" / "app.js").write_text("console.log(1);\n", encoding="utf-8")
    (base / "server-source" / "src" / "main" / "resources" / "locale_zh.json").write_text('{"k":"v"}\n', encoding="utf-8")


def apply_multi_domain_tampers(repo: Path) -> None:
    xml_file = repo / "resource-minimal" / "Common" / "Database" / "DBList.xml"
    xml_file.write_text(
        '<?xml version="1.0" encoding="UTF-8"?><allm><DatabaseList><Item value="/Database/Hacked.xml"/></DatabaseList></allm>\n',
        encoding="utf-8",
    )
    lua_file = repo / "resource-minimal" / "Common" / "Script" / "Formula" / "GetDamage.lua"
    lua_file.write_text(
        "-- updated comment only\nfunction GetDamage(atk, def)\n  return atk * 1.5 - def\nend\n",
        encoding="utf-8",
    )
    csv_file = repo / "server-source" / "src" / "main" / "resources" / "opcodes.csv"
    csv_file.write_text(
        "# opcode,name,direction\n0x0002,Apple::Protocol::ChannelListResult,C2S\n0x0040,Apple::Protocol::Buy,C2S\n",
        encoding="utf-8",
    )
    sql_file = repo / "server-source" / "src" / "main" / "resources" / "equipment_defaults.sql"
    sql_file.write_text(
        "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER, panel_attack_power INTEGER);\n"
        "INSERT OR IGNORE INTO weapon_display_config VALUES (71916, 999999);\n",
        encoding="utf-8",
    )
    sbox_file = repo / "server-source" / "src" / "main" / "resources" / "sbox_encode.bin"
    sbox_bytes = bytearray(sbox_file.read_bytes())
    sbox_bytes[42] ^= 0xFF
    sbox_file.write_bytes(bytes(sbox_bytes))
    (repo / "server-source" / "src" / "main" / "resources" / "config.properties").unlink()
    (repo / "server-source" / "src" / "main" / "resources" / "extra_defaults.sql").write_text("SELECT 1;\n", encoding="utf-8")


class TestL111AssetIntegrityManifest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))

    def test_repo_coverage_determinism_and_schema(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            m1_path = Path(tmp) / "m1.json"
            m2_path = Path(tmp) / "m2.json"
            code1, out1 = run_cli(["seal", "--repo-root", str(REPO_ROOT), "--output", str(m1_path)])
            code2, out2 = run_cli(["seal", "--repo-root", str(REPO_ROOT), "--output", str(m2_path)])
            self.assertEqual(code1, 0)
            self.assertEqual(code2, 0)
            raw1 = m1_path.read_bytes()
            raw2 = m2_path.read_bytes()
            self.assertEqual(raw1, raw2)
            self.assertEqual(out1["merkle_root"], out2["merkle_root"])
            self.assertEqual(out1["domain_roots"], out2["domain_roots"])
            manifest = json.loads(raw1.decode("utf-8"))
            validate_manifest_against_schema(manifest, self.schema)
            self.assertEqual(manifest["summary"]["asset_count"], 47)
            self.assertEqual(manifest["summary"]["total_bytes"], 1413398)
            rel_paths = [item["rel_path"] for item in manifest["assets"]]
            self.assertEqual(rel_paths, sorted(rel_paths))
            self.assertFalse(any("admin-console" in p or p.endswith(".json") for p in rel_paths))
            v_code, v_report = run_cli(["verify", "--repo-root", str(REPO_ROOT), "--manifest", str(m1_path)])
            self.assertEqual(v_code, 0)
            self.assertTrue(v_report["ok"])
            validate_report_against_schema(v_report, self.schema)

    def test_external_resource_root_with_sdb_readonly(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            ext_res = root / "Resource"
            create_fixture_repo(repo)
            (ext_res / "Common" / "Database").mkdir(parents=True)
            sdb_path = ext_res / "Common" / "Database" / "static.sdb"
            conn = sqlite3.connect(sdb_path)
            conn.execute("CREATE TABLE items(id INTEGER PRIMARY KEY, price INTEGER)")
            conn.execute("INSERT INTO items VALUES (1001, 500)")
            conn.commit()
            conn.close()
            before_bytes = sdb_path.read_bytes()
            manifest_path = root / "manifest.json"
            code, _ = run_cli([
                "seal", "--repo-root", str(repo), "--resource-root", str(ext_res), "--output", str(manifest_path),
            ])
            self.assertEqual(code, 0)
            self.assertEqual(sdb_path.read_bytes(), before_bytes)
            self.assertFalse(Path(f"{sdb_path}-wal").exists())
            conn = sqlite3.connect(sdb_path)
            conn.execute("UPDATE items SET price = 1 WHERE id = 1001")
            conn.commit()
            conn.close()
            d_code, d_report = run_cli([
                "diff", "--repo-root", str(repo), "--resource-root", str(ext_res), "--manifest", str(manifest_path),
            ])
            self.assertEqual(d_code, 1)
            validate_report_against_schema(d_report, self.schema)
            self.assertEqual(d_report["alerts"][0]["severity"], "CRITICAL")
            self.assertEqual(d_report["alerts"][0]["locator"], "sdb:table:items")

    def test_tamper_detection_across_domains_and_cosmetic_drift(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            create_fixture_repo(repo)
            manifest_path = Path(tmp) / "manifest.json"
            self.assertEqual(run_cli(["seal", "--repo-root", str(repo), "--output", str(manifest_path)])[0], 0)
            apply_multi_domain_tampers(repo)
            v_code, v_report = run_cli([
                "verify", "--repo-root", str(repo), "--manifest", str(manifest_path), "--with-diff",
            ])
            self.assertEqual(v_code, 1)
            self.assertFalse(v_report["ok"])
            validate_report_against_schema(v_report, self.schema)
            by_file = {a["file_path"]: a for a in v_report["alerts"]}
            self.assertEqual(by_file["resource-minimal/Common/Database/DBList.xml"]["severity"], "CRITICAL")
            self.assertIn("/allm[1]/DatabaseList[1]/Item[1]", by_file["resource-minimal/Common/Database/DBList.xml"]["locator"])
            self.assertEqual(by_file["resource-minimal/Common/Script/Formula/GetDamage.lua"]["severity"], "INFO")
            self.assertEqual(by_file["resource-minimal/Common/Script/Formula/GetDamage.lua"]["attack_class"], "cosmetic_drift")
            self.assertEqual(by_file["server-source/src/main/resources/opcodes.csv"]["severity"], "CRITICAL")
            self.assertTrue(by_file["server-source/src/main/resources/opcodes.csv"]["locator"].startswith("key:0x0002"))
            self.assertEqual(by_file["server-source/src/main/resources/equipment_defaults.sql"]["severity"], "HIGH")
            self.assertIn("weapon_display_config", by_file["server-source/src/main/resources/equipment_defaults.sql"]["locator"])
            self.assertEqual(by_file["server-source/src/main/resources/sbox_encode.bin"]["severity"], "CRITICAL")
            self.assertEqual(by_file["server-source/src/main/resources/sbox_encode.bin"]["locator"], "offset:0x0000..0x03ff")
            self.assertEqual(by_file["server-source/src/main/resources/config.properties"]["attack_class"], "asset_missing")
            self.assertEqual(by_file["server-source/src/main/resources/extra_defaults.sql"]["attack_class"], "asset_added")

    def test_lua_formula_semantic_tamper_locator(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            create_fixture_repo(repo)
            manifest_path = Path(tmp) / "manifest.json"
            self.assertEqual(run_cli(["seal", "--repo-root", str(repo), "--output", str(manifest_path)])[0], 0)
            lua_file = repo / "resource-minimal" / "Common" / "Script" / "Formula" / "GetDamage.lua"
            lua_file.write_text(
                "-- damage formula\nfunction GetDamage(atk, def)\n  return atk * 9.9 - def\nend\n",
                encoding="utf-8",
            )
            d_code, d_report = run_cli(["diff", "--repo-root", str(repo), "--manifest", str(manifest_path)])
            self.assertEqual(d_code, 1)
            validate_report_against_schema(d_report, self.schema)
            self.assertEqual(d_report["alerts"][0]["severity"], "CRITICAL")
            self.assertEqual(d_report["alerts"][0]["attack_class"], "lua_formula_tamper")
            self.assertEqual(d_report["alerts"][0]["locator"], "function:GetDamage@L2")

    def test_manifest_self_tamper_detected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            create_fixture_repo(repo)
            manifest_path = Path(tmp) / "manifest.json"
            run_cli(["seal", "--repo-root", str(repo), "--output", str(manifest_path)])
            data = json.loads(manifest_path.read_text(encoding="utf-8"))
            data["merkle_root"] = "0" * 64
            manifest_path.write_text(json.dumps(data), encoding="utf-8")
            code, report = run_cli(["verify", "--repo-root", str(repo), "--manifest", str(manifest_path)])
            self.assertEqual(code, 1)
            self.assertTrue(any(a["attack_class"] == "manifest_tamper" for a in report["alerts"]))

    def test_thousand_file_verify_performance_and_single_byte_tamper(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            xml_dir = repo / "resource-minimal" / "Common" / "Database"
            lua_dir = repo / "resource-minimal" / "Common" / "Script" / "Formula"
            xml_dir.mkdir(parents=True)
            lua_dir.mkdir(parents=True)
            for idx in range(512):
                (xml_dir / f"table_{idx:04d}.xml").write_text(f'<root id="{idx}"><row v="{idx * 10}"/></root>\n', encoding="utf-8")
                (lua_dir / f"formula_{idx:04d}.lua").write_text(f"function F{idx}(x)\n  return x + {idx}\nend\n", encoding="utf-8")
            manifest_path = Path(tmp) / "manifest_1024.json"
            self.assertEqual(run_cli(["seal", "--repo-root", str(repo), "--output", str(manifest_path)])[0], 0)
            t0 = time.perf_counter()
            v_code, v_report = run_cli(["verify", "--repo-root", str(repo), "--manifest", str(manifest_path)])
            elapsed_ms = (time.perf_counter() - t0) * 1000.0
            self.assertEqual(v_code, 0)
            self.assertTrue(v_report["ok"])
            self.assertEqual(v_report["checked_files"], 1024)
            self.assertLessEqual(elapsed_ms, 3000.0)
            # Single-byte tamper on 1 of 1024 files must return non-zero
            target = xml_dir / "table_0333.xml"
            raw = bytearray(target.read_bytes())
            raw[-2] = ord("9") if raw[-2] != ord("9") else ord("8")
            target.write_bytes(bytes(raw))
            bad_code, bad_report = run_cli(["verify", "--repo-root", str(repo), "--manifest", str(manifest_path)])
            self.assertNotEqual(bad_code, 0)
            self.assertFalse(bad_report["ok"])
            self.assertEqual(len(bad_report["alerts"]), 1)
            self.assertEqual(bad_report["alerts"][0]["file_path"], "resource-minimal/Common/Database/table_0333.xml")


if __name__ == "__main__":
    unittest.main()
