# 【模块职责】验证 L111 多编码解码、XML 规范化、复合主键注册表、Lua 词法流及全仓 47 资产覆盖。
# 【上游入口与下游输出】通过 unittest 导入 l111_canonicalizer，针对真实仓库资产与变异副本执行断言。
# 【线程模型与不变量】所有测试均在内存或只读字节流上进行，绝不修改任何原版配置文件。
# 【安全修改指南】新增资产类型或主键规则时，同步补充格式漂移不变性与语义篡改精确定位用例。

#!/usr/bin/env python3
"""Unit tests for L111 deterministic multi-encoding canonicalizer."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import l111_canonicalizer as canon
import l111_semantic_diff as semdiff

REPO_ROOT = Path(__file__).resolve().parents[2]
SPECIAL_OFFER_XML = REPO_ROOT / "resource-minimal/Common/Database/SpecialOfferCashShopInfo.xml"
DBLIST_XML = REPO_ROOT / "resource-minimal/Common/Database/DBList.xml"
ENHANCE_LUA = REPO_ROOT / "resource-minimal/Common/Script/Formula/Enhance.lua"
SCALAR_SCHEMA_TSV = REPO_ROOT / "server-source/src/main/resources/native_scalar_schema.tsv"
P12_S2C_CATALOG_TSV = REPO_ROOT / "server-source/src/main/resources/p12_s2c_catalog.tsv"


class TestL111Canonicalizer(unittest.TestCase):
    def test_special_offer_utf16_le_bom_and_format_drift_invariance(self) -> None:
        raw = SPECIAL_OFFER_XML.read_bytes()
        baseline = canon.canonicalize_bytes(raw, "SpecialOfferCashShopInfo.xml")
        self.assertEqual(baseline.detected_encoding, "utf-16-le-bom")
        self.assertEqual(baseline.newline_style, "CRLF")
        self.assertEqual(baseline.asset_kind, "xml")

        # 人工打乱属性顺序、替换 CRLF -> LF 并重编码为 UTF-8（仅副本字节，不改源文件）
        decoded_lf = raw.decode("utf-16").replace("\r\n", "\n")
        reordered = decoded_lf.replace(
            'type="bool" value="true"', 'value="true" type="bool"'
        ).replace(
            'type="wstring" value="2021-05-01 06:00:00"', 'value="2021-05-01 06:00:00" type="wstring"'
        )
        mutated = canon.canonicalize_bytes(reordered.encode("utf-8"), "SpecialOfferCashShopInfo.xml")

        self.assertEqual(mutated.detected_encoding, "utf-8")
        self.assertEqual(mutated.newline_style, "LF")
        self.assertNotEqual(baseline.raw_sha256, mutated.raw_sha256)
        self.assertEqual(baseline.canonical_sha256, mutated.canonical_sha256)

        alerts = canon.diff_canonical_assets(baseline, mutated)
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0].severity, "INFO")
        self.assertEqual(alerts[0].code, "FORMAT_DRIFT")

    def test_decoding_ladder_utf16_be_mixed_newlines_and_binary(self) -> None:
        be_bytes = b"\xfe\xff" + "<root>\r\n<a/>\n</root>".encode("utf-16-be")
        res = canon.canonicalize_bytes(be_bytes, "be.xml")
        self.assertEqual(res.detected_encoding, "utf-16-be-bom")
        self.assertEqual(res.newline_style, "MIXED")

        bin_res = canon.canonicalize_bytes(b"\x80\xff\xfe\x00\x81\xfe", "opaque.bin")
        self.assertEqual(bin_res.detected_encoding, "binary")
        self.assertEqual(bin_res.canonical_sha256, bin_res.raw_sha256)

    def test_dblist_duplicate_tags_zero_collision_and_second_node_locator(self) -> None:
        raw = DBLIST_XML.read_bytes()
        baseline = canon.canonicalize_bytes(raw, "DBList.xml")
        self.assertEqual(baseline.detected_encoding, "utf-8-sig")
        self.assertEqual(baseline.newline_style, "LF")

        child_paths = [k for k in baseline.entries if k.startswith("/allm/DatabaseList[1]/")]
        self.assertEqual(len(child_paths), 299)
        self.assertIn("/allm/DatabaseList[1]/BattleExpTablePath[1]", baseline.entries)
        self.assertIn("/allm/DatabaseList[1]/BattleExpTablePath[2]", baseline.entries)
        self.assertIn("/allm/DatabaseList[1]/PreventLeaveInfoPath[1]", baseline.entries)
        self.assertIn("/allm/DatabaseList[1]/PreventLeaveInfoPath[2]", baseline.entries)

        # 验证验收标准：修改第二个 BattleExpTablePath 节点文本时精准报出 /DBList/BattleExpTablePath[2]
        xml_base = (
            "<DBList>"
            "<BattleExpTablePath>/Database/BattleExpTable.xml</BattleExpTablePath>"
            "<BattleExpTablePath>/Database/BattleExpTable.xml</BattleExpTablePath>"
            "</DBList>"
        ).encode("utf-8")
        xml_mod = (
            "<DBList>"
            "<BattleExpTablePath>/Database/BattleExpTable.xml</BattleExpTablePath>"
            "<BattleExpTablePath>/Database/TamperedExpTable.xml</BattleExpTablePath>"
            "</DBList>"
        ).encode("utf-8")
        diff_alerts = canon.diff_canonical_assets(
            canon.canonicalize_bytes(xml_base, "DBList.xml"),
            canon.canonicalize_bytes(xml_mod, "DBList.xml"),
        )
        self.assertEqual(len(diff_alerts), 1)
        self.assertEqual(diff_alerts[0].severity, "HIGH")
        self.assertEqual(diff_alerts[0].locator, "/DBList/BattleExpTablePath[2]")
        self.assertIn("/Database/BattleExpTable.xml", diff_alerts[0].old_value or "")
        self.assertIn("/Database/TamperedExpTable.xml", diff_alerts[0].new_value or "")

    def test_native_scalar_schema_composite_key_and_field_tamper_detection(self) -> None:
        raw = SCALAR_SCHEMA_TSV.read_bytes()
        baseline = canon.canonicalize_bytes(raw, "native_scalar_schema.tsv")
        self.assertEqual(baseline.detected_encoding, "utf-8")
        self.assertEqual(baseline.key_columns, ("opcode", "class_name", "ordinal"))
        self.assertEqual(len(baseline.entries), 116)
        self.assertEqual(len(baseline.alerts), 0)

        # 篡改第 2 个字段 (opcode=56335, EndPartialListPlayers, ordinal=2) 的 wire_type: u32 -> u64
        original_line = "56335\tApple::Protocol::EndPartialListPlayers\t2\tConnectionSerial\tu32\t145dbc0\t145fff0"
        tampered_line = "56335\tApple::Protocol::EndPartialListPlayers\t2\tConnectionSerial\tu64\t145dbc0\t145fff0"
        text = raw.decode("utf-8")
        self.assertIn(original_line, text)
        tampered = canon.canonicalize_bytes(text.replace(original_line, tampered_line, 1).encode("utf-8"), "native_scalar_schema.tsv")

        alerts = canon.diff_canonical_assets(baseline, tampered)
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0].severity, "HIGH")
        self.assertEqual(
            alerts[0].locator,
            "opcode=56335|class_name=Apple::Protocol::EndPartialListPlayers|ordinal=2",
        )
        old_rec = json.loads(alerts[0].old_value or "{}")
        new_rec = json.loads(alerts[0].new_value or "{}")
        self.assertEqual(old_rec["wire_type"], "u32")
        self.assertEqual(new_rec["wire_type"], "u64")

    def test_p12_s2c_catalog_composite_key_and_field_tamper_detection(self) -> None:
        raw = P12_S2C_CATALOG_TSV.read_bytes()
        baseline = canon.canonicalize_bytes(raw, "p12_s2c_catalog.tsv")
        self.assertEqual(baseline.detected_encoding, "utf-8")
        self.assertEqual(baseline.key_columns, ("s2c_op", "s2c_msg", "onpacket_va"))
        self.assertEqual(len(baseline.entries), 909)
        self.assertEqual(len(baseline.alerts), 0)

        key_va = "s2c_op=2038|s2c_msg=RequestFriendInfos|onpacket_va=0x01b9b7d0"
        key_none = "s2c_op=2038|s2c_msg=RequestFriendInfos|onpacket_va=none"
        self.assertIn(key_va, baseline.entries)
        self.assertIn(key_none, baseline.entries)

        # 篡改第 336 行 (onpacket_va=none) 的 field_spec，确认精确命中对应三元键
        original_line = (
            "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\tnone\t"
            "Result|i32|0|0;Friends|array|7383|14652;MyRankInfo|struct_hdr|61449|30264;"
            "RankValue1|i64|0|0;RankValue2|i64|0|0;LastUpdateDate|date_time|25232|30425"
        )
        tampered_line = original_line.replace("RankValue1|i64|0|0", "RankValue1|u64|0|0", 1)
        text = raw.decode("utf-8")
        self.assertIn(original_line, text)
        tampered = canon.canonicalize_bytes(
            text.replace(original_line, tampered_line, 1).encode("utf-8"),
            "p12_s2c_catalog.tsv",
        )

        alerts = canon.diff_canonical_assets(baseline, tampered)
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0].severity, "HIGH")
        self.assertEqual(alerts[0].locator, key_none)
        old_rec = json.loads(alerts[0].old_value or "{}")
        new_rec = json.loads(alerts[0].new_value or "{}")
        self.assertIn("RankValue1|i64|0|0", old_rec["field_spec"])
        self.assertIn("RankValue1|u64|0|0", new_rec["field_spec"])

        # 验证语义差异引擎同样使用 (0, 3, 6) 三元主键且无 # 行号后缀退化
        extracted = semdiff.extract_tsv("server-source/src/main/resources/p12_s2c_catalog.tsv", raw)
        self.assertEqual(len(extracted["rows"]), 909)
        self.assertIn("2038|RequestFriendInfos|0x01b9b7d0", extracted["rows"])
        self.assertIn("2038|RequestFriendInfos|none", extracted["rows"])
        self.assertFalse(any("#" in pk for pk in extracted["rows"]))

        # 验证列数不足 7 列的自定义夹具不会越界，平滑回退推断逻辑
        short_cols = ["s2c_op", "wave", "system", "s2c_msg"]
        short_rows = [["2038", "3", "FriendSystem", "RequestFriendInfos"]]
        self.assertEqual(semdiff._tsv_pk_indices("p12_s2c_catalog.tsv", short_cols, short_rows), (0,))

    def test_undeclared_duplicate_primary_key_fallback_and_high_alert(self) -> None:
        tsv_data = "# id\tvalue\n100\talpha\n100\tbeta\n200\tgamma\n".encode("utf-8")
        res = canon.canonicalize_bytes(tsv_data, "future_unregistered_table.tsv")
        self.assertEqual(len(res.entries), 3)
        self.assertIn("id=100|row_occurrence_index=1", res.entries)
        self.assertIn("id=100|row_occurrence_index=2", res.entries)
        self.assertIn("id=200", res.entries)
        self.assertEqual(len(res.alerts), 1)
        self.assertEqual(res.alerts[0].severity, "HIGH")
        self.assertEqual(res.alerts[0].code, "DUPLICATE_PRIMARY_KEY_FALLBACK")

    def test_enhance_lua_cp949_and_comment_whitespace_invariance(self) -> None:
        raw = ENHANCE_LUA.read_bytes()
        baseline = canon.canonicalize_bytes(raw, "Enhance.lua")
        self.assertEqual(baseline.detected_encoding, "cp949")
        self.assertEqual(baseline.asset_kind, "lua")

        # 添加注释、块注释并把 LF 改为 CRLF：canonical_sha256 必须 100% 不变
        text = raw.decode("cp949")
        decorated = "-- extra header comment\r\n--[[ block\r\ncomment ]]\r\n" + text.replace("\n", "\r\n")
        mutated = canon.canonicalize_bytes(decorated.encode("cp949"), "Enhance.lua")
        self.assertNotEqual(baseline.raw_sha256, mutated.raw_sha256)
        self.assertEqual(baseline.canonical_sha256, mutated.canonical_sha256)
        drift_alerts = canon.diff_canonical_assets(baseline, mutated)
        self.assertEqual(len(drift_alerts), 1)
        self.assertEqual(drift_alerts[0].severity, "INFO")
        self.assertEqual(drift_alerts[0].code, "FORMAT_DRIFT")

        # 修改实际数值 return 0.2 -> return 0.9：必须触发 HIGH 告警
        tampered_text = text.replace("return 0.2;", "return 0.9;", 1)
        tampered = canon.canonicalize_bytes(tampered_text.encode("cp949"), "Enhance.lua")
        self.assertNotEqual(baseline.canonical_sha256, tampered.canonical_sha256)
        tamper_alerts = canon.diff_canonical_assets(baseline, tampered)
        self.assertEqual(tamper_alerts[0].severity, "HIGH")

    def test_all_47_authoritative_assets_zero_errors_and_deterministic(self) -> None:
        assets = canon.discover_authoritative_assets(REPO_ROOT)
        self.assertEqual(len(assets), 47)
        cp949_lua_count = 0
        for asset_path in assets:
            before_hash = canon.sha256_bytes(asset_path.read_bytes())
            first = canon.canonicalize_file(asset_path, repo_root=REPO_ROOT)
            second = canon.canonicalize_file(asset_path, repo_root=REPO_ROOT)
            self.assertEqual(first.canonical_sha256, second.canonical_sha256)
            self.assertEqual(first.raw_sha256, before_hash)
            self.assertNotEqual(first.detected_encoding, "binary")
            self.assertEqual(len(first.alerts), 0, f"Unexpected alerts on {first.asset_path}: {first.alerts}")
            self.assertEqual(canon.sha256_bytes(asset_path.read_bytes()), before_hash)
            if first.asset_kind == "lua" and first.detected_encoding == "cp949":
                cp949_lua_count += 1
        self.assertEqual(cp949_lua_count, 18)


if __name__ == "__main__":
    unittest.main()
