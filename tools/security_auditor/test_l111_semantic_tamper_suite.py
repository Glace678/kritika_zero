#!/usr/bin/env python3
# 【模块职责】通过统一 CLI 主入口（seal -> diff）验证 L111 零误报格式漂移与 10 类合成篡改攻击 100% 精准检出。
# 【上游入口与下游输出】通过 unittest 调用 l111_asset_integrity_manifest.py 与 l111_semantic_diff.py，断言分级告警 JSON。
# 【线程模型与不变量】全部篡改仅作用于 tempfile.TemporaryDirectory() 副本，严禁修改仓库内任何原版资产文件。
# 【安全修改指南】新增攻击样本须在独立临时目录中执行，并断言精确 file_path、locator、old_value、new_value 与 severity。
"""End-to-end 10-class tamper detection test suite through unified L111 CLI."""

from __future__ import annotations

from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import shutil
import sqlite3
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[1]
SCHEMA_PATH = SCRIPT_DIR / "l111_manifest.schema.json"

if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import l111_asset_integrity_manifest as cli  # noqa: E402
import l111_semantic_diff as engine  # noqa: E402

SAMPLE_DROP_XML = (
    '<?xml version="1.0" encoding="utf-8"?>\n'
    '<allm version="(0,0)">\n'
    "  <NpcDropInfoList>\n"
    '    <DropEntry item_id="90001" drop_rate="0.15" min_count="1" max_count="2" />\n'
    "  </NpcDropInfoList>\n"
    "</allm>\n"
)


def _run_cli(argv: list[str]) -> tuple[int, dict]:
    buf = io.StringIO()
    with redirect_stdout(buf):
        code = cli.main(argv)
    return code, json.loads(buf.getvalue())


class TestL111UnifiedSemanticTamperSuite(unittest.TestCase):
    """End-to-end 10-class tamper detection via unified l111_asset_integrity_manifest CLI."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
        cls.alert_keys = set(cls.schema["$defs"]["alert"]["required"])
        cls.severities = set(cls.schema["$defs"]["alert"]["properties"]["severity"]["enum"])

    def _copy_asset(self, tmp_root: Path, rel_path: str) -> Path:
        dst = tmp_root / rel_path
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(REPO_ROOT / rel_path, dst)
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

    def _seal_and_diff(self, root: Path, mutate_fn) -> tuple[int, dict]:
        manifest_path = root / ".tmp_manifest.json"
        s_code, _ = _run_cli(["seal", "--repo-root", str(root), "--output", str(manifest_path)])
        self.assertEqual(s_code, 0)
        mutate_fn()
        d_code, report = _run_cli(["diff", "--repo-root", str(root), "--manifest", str(manifest_path)])
        for alert in report["alerts"]:
            self.assertEqual(set(alert.keys()), self.alert_keys)
            self.assertIn(alert["severity"], self.severities)
        return d_code, report

    def test_clean_repo_baseline_has_zero_alerts(self) -> None:
        baseline = engine.build_baseline(REPO_ROOT)
        self.assertGreaterEqual(len(baseline["files"]), 25)
        report = engine.diff_report(baseline, REPO_ROOT)
        self.assertEqual(report["alert_count"], 0)
        self.assertEqual(report["severity_counts"], {"CRITICAL": 0, "HIGH": 0, "INFO": 0})

    def test_xml_comment_and_encoding_drift_emits_info_only(self) -> None:
        rel = "resource-minimal/Common/Database/SpecialOfferCashShopInfo.xml"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            xml_path = self._copy_asset(root, rel)

            def mutate() -> None:
                text = engine.decode_text(xml_path.read_bytes())
                mutated = text.replace("<allm", "<!-- benign comment -->\n\n<allm", 1) + "\n"
                xml_path.write_bytes(mutated.encode("utf-8"))

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            self.assertEqual(len(report["alerts"]), 1)
            self.assertEqual(report["alerts"][0]["severity"], "INFO")
            self.assertEqual(report["alerts"][0]["attack_class"], "cosmetic_drift")
            self.assertEqual(report["alerts"][0]["file_path"], rel)

    def test_lua_comment_only_emits_info_only(self) -> None:
        rel = "resource-minimal/Common/Script/Formula/GetPrice.lua"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            lua_path = self._copy_asset(root, rel)

            def mutate() -> None:
                raw = lua_path.read_bytes()
                lua_path.write_bytes(b"-- benign header comment\n--[[ block 9999 ]]\n" + raw)

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            self.assertEqual(len(report["alerts"]), 1)
            self.assertEqual(report["alerts"][0]["severity"], "INFO")
            self.assertEqual(report["alerts"][0]["attack_class"], "cosmetic_drift")
            self.assertEqual(report["alerts"][0]["file_path"], rel)

    def test_attack_01_single_byte_flip(self) -> None:
        rel = "server-source/src/main/resources/checksum_payload.bin"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            bin_path = root / rel
            bin_path.parent.mkdir(parents=True, exist_ok=True)
            payload = bytearray(bytes(range(256)) * 4)
            bin_path.write_bytes(payload)

            def mutate() -> None:
                payload[0x0123] ^= 0x01
                bin_path.write_bytes(payload)

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            self.assertEqual(len(report["alerts"]), 1)
            alert = report["alerts"][0]
            self.assertEqual(alert["file_path"], rel)
            self.assertEqual(alert["severity"], "CRITICAL")
            self.assertEqual(alert["locator"], f"{rel}:offset=0x0123")
            self.assertEqual(alert["old_value"], "0x23")
            self.assertEqual(alert["new_value"], "0x22")

    def test_attack_02_xml_drop_rate_plus_one_percent(self) -> None:
        rel = "resource-minimal/Common/Database/NpcDropInfoList.xml"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            xml_path = root / rel
            xml_path.parent.mkdir(parents=True, exist_ok=True)
            xml_path.write_text(SAMPLE_DROP_XML, encoding="utf-8")

            def mutate() -> None:
                xml_path.write_text(SAMPLE_DROP_XML.replace('drop_rate="0.15"', 'drop_rate="0.16"'), encoding="utf-8")

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            hit = [a for a in report["alerts"] if a["locator"].endswith("/DropEntry/@drop_rate")]
            self.assertEqual(len(hit), 1)
            self.assertEqual(hit[0]["file_path"], rel)
            self.assertEqual(hit[0]["severity"], "CRITICAL")
            self.assertEqual(hit[0]["old_value"], "0.15")
            self.assertEqual(hit[0]["new_value"], "0.16")

    def test_attack_03_xml_backdoor_item_node(self) -> None:
        rel = "resource-minimal/Common/Database/SpecialOfferCashShopInfo.xml"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            xml_path = self._copy_asset(root, rel)

            def mutate() -> None:
                text = engine.decode_text(xml_path.read_bytes())
                injected = text.replace(
                    "</SpecialOfferCashShopInfo>",
                    '<BackdoorItem item_id="999999" price="1" />\n</SpecialOfferCashShopInfo>',
                )
                xml_path.write_bytes(injected.encode("utf-16"))

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            price_hit = [a for a in report["alerts"] if a["locator"].endswith("/BackdoorItem/@price")]
            self.assertEqual(len(price_hit), 1)
            self.assertEqual(price_hit[0]["file_path"], rel)
            self.assertEqual(price_hit[0]["severity"], "CRITICAL")
            self.assertEqual(price_hit[0]["old_value"], "")
            self.assertEqual(price_hit[0]["new_value"], "1")

    def test_attack_04_enhance_lua_constant_insertion(self) -> None:
        rel = "resource-minimal/Common/Script/Formula/Enhance.lua"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            lua_path = self._copy_asset(root, rel)

            def mutate() -> None:
                text = engine.decode_text(lua_path.read_bytes())
                lua_path.write_bytes(text.replace("return 0.2;", "return 0.2 + 0.5;", 1).encode("cp949"))

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            hits = [a for a in report["alerts"] if ":GetIncreaseLightEnhanceSuccessRate:" in a["locator"]]
            self.assertTrue(hits)
            self.assertEqual(hits[0]["file_path"], rel)
            self.assertEqual(hits[0]["severity"], "CRITICAL")
            self.assertEqual(hits[0]["old_value"], "")
            self.assertEqual(hits[0]["new_value"], "0.5")

    def test_attack_05_get_price_lua_multiplier_rewrite(self) -> None:
        rel = "resource-minimal/Common/Script/Formula/GetPrice.lua"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            lua_path = self._copy_asset(root, rel)

            def mutate() -> None:
                text = engine.decode_text(lua_path.read_bytes())
                lua_path.write_bytes(text.replace("* 1.2;", "* 9.9;", 1).encode("cp949"))

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            hits = [a for a in report["alerts"] if ":GetSellPrice:" in a["locator"]]
            self.assertEqual(len(hits), 1)
            self.assertEqual(hits[0]["file_path"], rel)
            self.assertEqual(hits[0]["severity"], "CRITICAL")
            self.assertEqual(hits[0]["old_value"], "1.2")
            self.assertEqual(hits[0]["new_value"], "9.9")

    def test_attack_06_opcodes_csv_mutate_and_insert_row(self) -> None:
        rel = "server-source/src/main/resources/opcodes.csv"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            csv_path = self._copy_asset(root, rel)

            def mutate() -> None:
                text = csv_path.read_text(encoding="utf-8")
                target = "0x0002,Apple::Protocol::FromServer::PvpSystem::ChannelListResult"
                tampered = text.replace(target, "0xFFFF,Apple::Protocol::FromServer::PvpSystem::ChannelListResult", 1)
                tampered += "\n0xBEEF,Apple::Protocol::ToServer::Backdoor::GrantGold,C2S,formula-verified,injected\n"
                csv_path.write_text(tampered, encoding="utf-8")

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            alerts = report["alerts"]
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

            def mutate() -> None:
                text = tsv_path.read_text(encoding="utf-8")
                tampered = text.replace(
                    "36974\tApple::Protocol::BeginPartialListPlayers\t0\tAccountId\twstring\t145db60\t145fc40",
                    "36974\tApple::Protocol::BeginPartialListPlayers\t0\tAccountId\tu64\t145db60\t145fc40",
                    1,
                )
                tampered += "65500\tApple::Protocol::Backdoor::Inject\t0\tGold\tu64\tdeadbeef\tdeadbeef\n"
                tsv_path.write_text(tampered, encoding="utf-8")

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            alerts = report["alerts"]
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

            def mutate() -> None:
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

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            alerts = report["alerts"]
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
            raw = bytearray(enc_path.read_bytes())
            old_byte = raw[0x0305]
            new_byte = old_byte ^ 0xFF

            def mutate() -> None:
                raw[0x0305] = new_byte
                enc_path.write_bytes(raw)

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            alerts = report["alerts"]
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
            corrupt_magic = b"CORRUPT_SDB_HDR!"

            def mutate() -> None:
                raw = bytearray(sdb_path.read_bytes())
                raw[:16] = corrupt_magic
                sdb_path.write_bytes(raw)

            code, report = self._seal_and_diff(root, mutate)
            self.assertEqual(code, 1)
            magic_hits = [a for a in report["alerts"] if a["locator"] == f"{rel}:header:magic"]
            self.assertEqual(len(magic_hits), 1)
            self.assertEqual(magic_hits[0]["file_path"], rel)
            self.assertEqual(magic_hits[0]["severity"], "CRITICAL")
            self.assertEqual(magic_hits[0]["old_value"], engine.SQLITE_MAGIC.hex())
            self.assertEqual(magic_hits[0]["new_value"], corrupt_magic.hex())


if __name__ == "__main__":
    unittest.main()
