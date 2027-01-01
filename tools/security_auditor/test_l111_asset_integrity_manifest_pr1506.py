# 【模块职责】验证 L111 领域语义指纹引擎在基线零漂移、无害注释零误报与 10 类合成篡改攻击下的 100% 检出率。
# 【上游入口与下游输出】通过 python3 -m unittest 执行；在临时拷贝副本中注入篡改并校验分级告警 JSON。
# 【线程模型与不变量】所有篡改仅作用于 tempfile.TemporaryDirectory() 副本，严禁修改仓库内真实资产文件。
# 【安全修改指南】新增攻击样本须保持独立临时目录隔离，并断言精确 locator、old_value、new_value 与 severity。
from __future__ import annotations

import json
import shutil
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
AUDITOR_DIR = Path(__file__).resolve().parent
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l111_semantic_diff as engine

SAMPLE_DROP_XML = (
    '<?xml version="1.0" encoding="utf-8"?>\n'
    "<allm version=\"(0,0)\">\n"
    "  <NpcDropInfoList>\n"
    "    <DropEntry item_id=\"90001\" drop_rate=\"0.15\" min_count=\"1\" max_count=\"2\" />\n"
    "  </NpcDropInfoList>\n"
    "</allm>\n"
)


class L111SemanticDiffTamperSuiteTest(unittest.TestCase):
    """L111 领域语义指纹与 10 类篡改攻击回归靶场。"""

    def _copy_asset(self, tmp_root: Path, rel_path: str) -> Path:
        src = REPO_ROOT / rel_path
        dst = tmp_root / rel_path
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        return dst

    def _create_sdb_fixture(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        conn = sqlite3.connect(str(path))
        try:
            conn.execute("CREATE TABLE drop_table (id INTEGER PRIMARY KEY, drop_rate REAL)")
            conn.execute("INSERT INTO drop_table VALUES (1, 0.15)")
            conn.commit()
        finally:
            conn.close()

    def _assert_alert_schema(self, alerts: list[dict[str, object]]) -> None:
        for alert in alerts:
            for field in ("locator", "old_value", "new_value", "severity", "category", "file"):
                self.assertIn(field, alert)
            self.assertIn(alert["severity"], engine.SEVERITIES)

    def test_clean_repo_baseline_has_zero_alerts(self) -> None:
        baseline = engine.build_baseline(REPO_ROOT)
        self.assertGreaterEqual(len(baseline["files"]), 25)
        report = engine.diff_report(baseline, REPO_ROOT)
        self.assertEqual(report["alert_count"], 0, msg=json.dumps(report, ensure_ascii=False))
        self.assertEqual(report["severity_counts"], {"CRITICAL": 0, "HIGH": 0, "INFO": 0})

    def test_xml_comment_and_newline_only_emits_info(self) -> None:
        rel = "resource-minimal/Common/Database/SpecialOfferCashShopInfo.xml"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            xml_path = self._copy_asset(root, rel)
            baseline = engine.build_baseline(root, [rel])
            text = engine.decode_text(xml_path.read_bytes())
            mutated = text.replace("<allm", "<!-- benign comment -->\n\n<allm", 1) + "\n"
            xml_path.write_bytes(mutated.encode("utf-16"))
            report = engine.diff_report(baseline, root)
            self._assert_alert_schema(report["alerts"])
            self.assertEqual(report["severity_counts"]["CRITICAL"], 0)
            self.assertEqual(report["severity_counts"]["HIGH"], 0)
            self.assertEqual(report["severity_counts"]["INFO"], 1)
            self.assertEqual(report["alerts"][0]["locator"], f"{rel}:formatting")

    def test_lua_comment_only_emits_info(self) -> None:
        rel = "resource-minimal/Common/Script/Formula/GetPrice.lua"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            lua_path = self._copy_asset(root, rel)
            baseline = engine.build_baseline(root, [rel])
            raw = lua_path.read_bytes()
            lua_path.write_bytes(b"-- benign header comment\n--[[ block 9999 ]]\n" + raw)
            report = engine.diff_report(baseline, root)
            self._assert_alert_schema(report["alerts"])
            self.assertEqual(report["severity_counts"]["CRITICAL"], 0)
            self.assertEqual(report["severity_counts"]["HIGH"], 0)
            self.assertEqual(report["severity_counts"]["INFO"], 1)

    def test_attack_01_single_byte_flip(self) -> None:
        rel = "assets/checksum_payload.bin"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            bin_path = root / rel
            bin_path.parent.mkdir(parents=True, exist_ok=True)
            payload = bytearray(bytes(range(256)) * 4)
            bin_path.write_bytes(payload)
            baseline = engine.build_baseline(root, [rel])
            payload[0x0123] ^= 0x01
            bin_path.write_bytes(payload)
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            self.assertEqual(len(alerts), 1)
            self.assertEqual(alerts[0]["severity"], "CRITICAL")
            self.assertEqual(alerts[0]["locator"], f"{rel}:offset=0x0123")
            self.assertEqual(alerts[0]["old_value"], "0x23")
            self.assertEqual(alerts[0]["new_value"], "0x22")

    def test_attack_02_xml_drop_rate_plus_one_percent(self) -> None:
        rel = "resource-minimal/Common/Database/NpcDropInfoList.xml"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            xml_path = root / rel
            xml_path.parent.mkdir(parents=True, exist_ok=True)
            xml_path.write_text(SAMPLE_DROP_XML, encoding="utf-8")
            baseline = engine.build_baseline(root, [rel])
            xml_path.write_text(SAMPLE_DROP_XML.replace('drop_rate="0.15"', 'drop_rate="0.16"'), encoding="utf-8")
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            hit = [a for a in alerts if a["locator"].endswith("/DropEntry/@drop_rate")]
            self.assertEqual(len(hit), 1)
            self.assertEqual(hit[0]["severity"], "CRITICAL")
            self.assertEqual(hit[0]["old_value"], "0.15")
            self.assertEqual(hit[0]["new_value"], "0.16")

    def test_attack_03_xml_backdoor_item_node(self) -> None:
        rel = "resource-minimal/Common/Database/SpecialOfferCashShopInfo.xml"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            xml_path = self._copy_asset(root, rel)
            baseline = engine.build_baseline(root, [rel])
            text = engine.decode_text(xml_path.read_bytes())
            injected = text.replace(
                "</SpecialOfferCashShopInfo>",
                '<BackdoorItem item_id="999999" price="1" />\n</SpecialOfferCashShopInfo>',
            )
            xml_path.write_bytes(injected.encode("utf-16"))
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            hits = [a for a in alerts if "BackdoorItem" in a["locator"] and a["severity"] == "CRITICAL"]
            self.assertTrue(hits)
            price_hit = [a for a in hits if a["locator"].endswith("/BackdoorItem/@price")]
            self.assertEqual(len(price_hit), 1)
            self.assertEqual(price_hit[0]["old_value"], "")
            self.assertEqual(price_hit[0]["new_value"], "1")

    def test_attack_04_enhance_lua_constant_insertion(self) -> None:
        rel = "resource-minimal/Common/Script/Formula/Enhance.lua"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            lua_path = self._copy_asset(root, rel)
            baseline = engine.build_baseline(root, [rel])
            text = engine.decode_text(lua_path.read_bytes())
            tampered = text.replace("return 0.2;", "return 0.2 + 0.5;", 1)
            lua_path.write_bytes(tampered.encode("cp949"))
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            hits = [a for a in alerts if ":GetIncreaseLightEnhanceSuccessRate:" in a["locator"]]
            self.assertTrue(hits)
            self.assertEqual(hits[0]["severity"], "CRITICAL")
            self.assertEqual(hits[0]["old_value"], "")
            self.assertEqual(hits[0]["new_value"], "0.5")

    def test_attack_05_get_price_lua_multiplier_rewrite(self) -> None:
        rel = "resource-minimal/Common/Script/Formula/GetPrice.lua"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            lua_path = self._copy_asset(root, rel)
            baseline = engine.build_baseline(root, [rel])
            text = engine.decode_text(lua_path.read_bytes())
            tampered = text.replace("* 1.2;", "* 9.9;", 1)
            lua_path.write_bytes(tampered.encode("cp949"))
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            hits = [a for a in alerts if ":GetSellPrice:" in a["locator"]]
            self.assertEqual(len(hits), 1)
            self.assertEqual(hits[0]["severity"], "CRITICAL")
            self.assertEqual(hits[0]["old_value"], "1.2")
            self.assertEqual(hits[0]["new_value"], "9.9")

    def test_attack_06_opcodes_csv_mutate_and_insert_row(self) -> None:
        rel = "server-source/src/main/resources/opcodes.csv"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            csv_path = self._copy_asset(root, rel)
            baseline = engine.build_baseline(root, [rel])
            text = csv_path.read_text(encoding="utf-8")
            target = "0x0002,Apple::Protocol::FromServer::PvpSystem::ChannelListResult"
            tampered = text.replace(target, "0xFFFF,Apple::Protocol::FromServer::PvpSystem::ChannelListResult", 1)
            tampered += "\n0xBEEF,Apple::Protocol::ToServer::Backdoor::GrantGold,C2S,formula-verified,injected\n"
            csv_path.write_text(tampered, encoding="utf-8")
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            hash_hits = [a for a in alerts if ":opcode:Apple::Protocol::FromServer::PvpSystem::ChannelListResult:" in a["locator"]]
            diff_hits = [a for a in alerts if a["locator"].endswith(":pk=Apple::Protocol::FromServer::PvpSystem::ChannelListResult:col=opcode")]
            add_hits = [a for a in alerts if a["locator"].endswith(":pk=Apple::Protocol::ToServer::Backdoor::GrantGold")]
            self.assertEqual(len(hash_hits), 1)
            self.assertEqual(hash_hits[0]["old_value"], "0x0002")
            self.assertEqual(hash_hits[0]["new_value"], "0xFFFF")
            self.assertEqual(len(diff_hits), 1)
            self.assertEqual(diff_hits[0]["severity"], "CRITICAL")
            self.assertEqual(len(add_hits), 1)
            self.assertEqual(add_hits[0]["new_value"], "0xBEEF")

    def test_attack_07_tsv_catalog_column_and_row_tamper(self) -> None:
        rel = "server-source/src/main/resources/native_scalar_schema.tsv"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            tsv_path = self._copy_asset(root, rel)
            baseline = engine.build_baseline(root, [rel])
            text = tsv_path.read_text(encoding="utf-8")
            tampered = text.replace(
                "36974\tApple::Protocol::BeginPartialListPlayers\t0\tAccountId\twstring\t145db60\t145fc40",
                "36974\tApple::Protocol::BeginPartialListPlayers\t0\tAccountId\tu64\t145db60\t145fc40",
                1,
            )
            tampered += "65500\tApple::Protocol::Backdoor::Inject\t0\tGold\tu64\tdeadbeef\tdeadbeef\n"
            tsv_path.write_text(tampered, encoding="utf-8")
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            col_hits = [a for a in alerts if a["locator"] == f"{rel}:pk=36974|Apple::Protocol::BeginPartialListPlayers|0:col=wire_type"]
            row_hits = [a for a in alerts if a["locator"] == f"{rel}:pk=65500|Apple::Protocol::Backdoor::Inject|0"]
            self.assertEqual(len(col_hits), 1)
            self.assertEqual(col_hits[0]["severity"], "CRITICAL")
            self.assertEqual(col_hits[0]["old_value"], "wstring")
            self.assertEqual(col_hits[0]["new_value"], "u64")
            self.assertEqual(len(row_hits), 1)
            self.assertEqual(row_hits[0]["severity"], "CRITICAL")

    def test_attack_08_sql_defaults_price_and_backdoor_row(self) -> None:
        rel = "server-source/src/main/resources/direct_purchase_business_defaults.sql"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            sql_path = self._copy_asset(root, rel)
            baseline = engine.build_baseline(root, [rel])
            text = sql_path.read_text(encoding="utf-8")
            tampered = text.replace(
                "VALUES(101101011,'CN_Contract_SkillLvUp_05Up_01_Bind','超导技能仪（3天）',1,0,198,198,",
                "VALUES(101101011,'CN_Contract_SkillLvUp_05Up_01_Bind','超导技能仪（3天）',1,0,1,1,",
                1,
            )
            tampered += (
                "\nINSERT OR IGNORE INTO direct_purchase_product(oid_product,product_id,product_name,price,discount_price) "
                "VALUES(999999999,'BACKDOOR_GOD_SWORD','后门神装',0,0);\n"
            )
            sql_path.write_text(tampered, encoding="utf-8")
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            price_hits = [a for a in alerts if a["locator"] == f"{rel}:direct_purchase_product:pk=101101011:col=price"]
            add_hits = [a for a in alerts if a["locator"] == f"{rel}:direct_purchase_product:pk=999999999"]
            self.assertEqual(len(price_hits), 1)
            self.assertEqual(price_hits[0]["severity"], "CRITICAL")
            self.assertEqual(price_hits[0]["old_value"], "198")
            self.assertEqual(price_hits[0]["new_value"], "1")
            self.assertEqual(len(add_hits), 1)
            self.assertEqual(add_hits[0]["severity"], "CRITICAL")

    def test_attack_09_sbox_encode_byte_substitution(self) -> None:
        enc_rel = "server-source/src/main/resources/sbox_encode.bin"
        dec_rel = "server-source/src/main/resources/sbox_decode.bin"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            enc_path = self._copy_asset(root, enc_rel)
            self._copy_asset(root, dec_rel)
            baseline = engine.build_baseline(root, [enc_rel, dec_rel])
            raw = bytearray(enc_path.read_bytes())
            old_byte = raw[0x0305]
            new_byte = old_byte ^ 0xFF
            raw[0x0305] = new_byte
            enc_path.write_bytes(raw)
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            offset_hits = [a for a in alerts if a["locator"] == f"{enc_rel}:offset=0x0305(row=3,col=5)"]
            bijection_hits = [a for a in alerts if ":bijection:row=3" in a["locator"]]
            inverse_hits = [a for a in alerts if ":inverse:row=3,col=5" in a["locator"]]
            self.assertEqual(len(offset_hits), 1)
            self.assertEqual(offset_hits[0]["severity"], "CRITICAL")
            self.assertEqual(offset_hits[0]["old_value"], f"0x{old_byte:02x}")
            self.assertEqual(offset_hits[0]["new_value"], f"0x{new_byte:02x}")
            self.assertEqual(len(bijection_hits), 1)
            self.assertEqual(len(inverse_hits), 1)

    def test_attack_10_sdb_header_magic_substitution(self) -> None:
        rel = "resource-minimal/Common/Database/jfzr_static.sdb"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            sdb_path = root / rel
            self._create_sdb_fixture(sdb_path)
            baseline = engine.build_baseline(root, [rel])
            raw = bytearray(sdb_path.read_bytes())
            corrupt_magic = b"CORRUPT_SDB_HDR!"
            raw[:16] = corrupt_magic
            sdb_path.write_bytes(raw)
            alerts = engine.diff_workspace(baseline, root)
            self._assert_alert_schema(alerts)
            magic_hits = [a for a in alerts if a["locator"] == f"{rel}:header:magic"]
            self.assertEqual(len(magic_hits), 1)
            self.assertEqual(magic_hits[0]["severity"], "CRITICAL")
            self.assertEqual(magic_hits[0]["old_value"], engine.SQLITE_MAGIC.hex())
            self.assertEqual(magic_hits[0]["new_value"], corrupt_magic.hex())

    def test_discover_assets_covers_all_47_authoritative_files(self) -> None:
        assets = engine.discover_assets(REPO_ROOT)
        self.assertEqual(len(assets), 47)
        for required in (
            "server-source/src/main/resources/config.properties",
            "server-source/src/main/resources/schema.sql",
            "server-source/src/main/resources/p12_content_schema.sql",
        ):
            self.assertIn(required, assets)
        self.assertFalse(any("admin-console" in rel for rel in assets))
        baseline = engine.build_baseline(REPO_ROOT)
        self.assertEqual(baseline.get("scope"), "full")
        self.assertEqual(len(baseline["files"]), 47)
        report = engine.diff_report(baseline, REPO_ROOT)
        self.assertEqual(report["alert_count"], 0, msg=json.dumps(report, ensure_ascii=False))

    def test_silent_added_backdoor_files_and_config_schema_tamper_detected(self) -> None:
        cfg_rel = "server-source/src/main/resources/config.properties"
        schema_rel = "server-source/src/main/resources/schema.sql"
        p12_schema_rel = "server-source/src/main/resources/p12_content_schema.sql"
        xml_rel = "resource-minimal/Common/Database/SpecialOfferCashShopInfo.xml"
        lua_rel = "resource-minimal/Common/Script/Formula/GetPrice.lua"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            cfg_path = self._copy_asset(root, cfg_rel)
            schema_path = self._copy_asset(root, schema_rel)
            p12_schema_path = self._copy_asset(root, p12_schema_rel)
            self._copy_asset(root, xml_rel)
            self._copy_asset(root, lua_rel)

            full_baseline = engine.build_baseline(root)
            explicit_baseline = engine.build_baseline(root, [cfg_rel])

            added_xml_rel = "resource-minimal/Common/Database/BackdoorItem.xml"
            added_lua_rel = "resource-minimal/Common/Script/Formula/Backdoor.lua"
            added_tsv_rel = "resource-minimal/Common/Database/sub/NestedBackdoor.tsv"
            added_sql_rel = "server-source/src/main/resources/backdoor_extra.sql"
            ignored_admin_rel = "server-source/src/main/resources/admin-console/ignored.xml"

            added_xml_bytes = b"<allm><Backdoor item_id='999999' /></allm>\n"
            added_lua_bytes = b"function BackdoorGrant() return 999999 end\n"
            (root / added_xml_rel).write_bytes(added_xml_bytes)
            (root / added_lua_rel).write_bytes(added_lua_bytes)
            (root / added_tsv_rel).parent.mkdir(parents=True, exist_ok=True)
            (root / added_tsv_rel).write_text("id\tval\n1\t999\n", encoding="utf-8")
            (root / added_sql_rel).write_text("CREATE TABLE backdoor_x (id INTEGER);\n", encoding="utf-8")
            (root / ignored_admin_rel).parent.mkdir(parents=True, exist_ok=True)
            (root / ignored_admin_rel).write_text("<ignored />\n", encoding="utf-8")

            cfg_text = cfg_path.read_text(encoding="utf-8")
            cfg_text = cfg_text.replace("singleplayer.rebalance.clear.gold=12", "singleplayer.rebalance.clear.gold=9999", 1)
            cfg_text = cfg_text.replace("world.status.text=COMFORTABLE", "world.status.text=BACKDOOR", 1)
            cfg_path.write_text(cfg_text, encoding="utf-8")

            schema_text = schema_path.read_text(encoding="utf-8")
            schema_text = schema_text.replace(
                "cash_point     INTEGER NOT NULL DEFAULT 0,",
                "cash_point     INTEGER NOT NULL DEFAULT 999999,",
                1,
            )
            schema_text += "\nCREATE TABLE IF NOT EXISTS backdoor_grant (id INTEGER PRIMARY KEY, gold INTEGER);\n"
            schema_path.write_text(schema_text, encoding="utf-8")

            p12_text = p12_schema_path.read_text(encoding="utf-8")
            p12_text = p12_text.replace("probability REAL NOT NULL DEFAULT 0.0,", "probability REAL NOT NULL DEFAULT 1.0,", 1)
            p12_schema_path.write_text(p12_text, encoding="utf-8")

            report = engine.diff_report(full_baseline, root)
            alerts = report["alerts"]
            self._assert_alert_schema(alerts)
            by_loc = {a["locator"]: a for a in alerts}

            self.assertIn(f"{added_xml_rel}:added", by_loc)
            self.assertEqual(by_loc[f"{added_xml_rel}:added"]["severity"], "CRITICAL")
            self.assertEqual(by_loc[f"{added_xml_rel}:added"]["new_value"], engine.sha256_hex(added_xml_bytes)[:16])

            self.assertIn(f"{added_lua_rel}:added", by_loc)
            self.assertEqual(by_loc[f"{added_lua_rel}:added"]["severity"], "CRITICAL")
            self.assertEqual(by_loc[f"{added_lua_rel}:added"]["new_value"], engine.sha256_hex(added_lua_bytes)[:16])

            self.assertIn(f"{added_tsv_rel}:added", by_loc)
            self.assertEqual(by_loc[f"{added_tsv_rel}:added"]["severity"], "CRITICAL")

            self.assertIn(f"{added_sql_rel}:added", by_loc)
            self.assertEqual(by_loc[f"{added_sql_rel}:added"]["severity"], "HIGH")

            self.assertNotIn(f"{ignored_admin_rel}:added", by_loc)

            self.assertIn(f"{cfg_rel}:key=singleplayer.rebalance.clear.gold", by_loc)
            self.assertEqual(by_loc[f"{cfg_rel}:key=singleplayer.rebalance.clear.gold"]["severity"], "CRITICAL")
            self.assertEqual(by_loc[f"{cfg_rel}:key=singleplayer.rebalance.clear.gold"]["old_value"], "12")
            self.assertEqual(by_loc[f"{cfg_rel}:key=singleplayer.rebalance.clear.gold"]["new_value"], "9999")

            self.assertIn(f"{cfg_rel}:key=world.status.text", by_loc)
            self.assertEqual(by_loc[f"{cfg_rel}:key=world.status.text"]["severity"], "HIGH")

            self.assertIn(f"{schema_rel}:ddl:table=account:col=cash_point", by_loc)
            self.assertEqual(by_loc[f"{schema_rel}:ddl:table=account:col=cash_point"]["severity"], "CRITICAL")
            self.assertIn(f"{schema_rel}:ddl:table=backdoor_grant", by_loc)
            self.assertEqual(by_loc[f"{schema_rel}:ddl:table=backdoor_grant"]["severity"], "CRITICAL")

            self.assertIn(f"{p12_schema_rel}:ddl:table=p12_content_drop_table:col=probability", by_loc)
            self.assertEqual(by_loc[f"{p12_schema_rel}:ddl:table=p12_content_drop_table:col=probability"]["severity"], "CRITICAL")

            explicit_alerts = engine.diff_workspace(explicit_baseline, root)
            self.assertFalse(any(a["locator"].endswith(":added") for a in explicit_alerts))


if __name__ == "__main__":
    unittest.main()
