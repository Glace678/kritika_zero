#!/usr/bin/env python3
"""
【模块职责】L105 结构体对齐校验器 10 类合成漏洞变异自测套件与仓库真值回归测试。
【上游入口与下游输出】加载 l105_alignment_fixtures.json 与 l105_struct_alignment_checker.py，验证 100% 检出率、0% 误报率与全量 117+47 协议 X 光卡覆盖。
【线程模型与不变量】纯标准库离线单测；临时文件仅写入 tempfile.TemporaryDirectory，不污染仓库目录。
【安全修改指南（供人类与轻量 AI 阅读）】执行 `python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v` 验证全部断言。
"""

from __future__ import annotations

import json
import pathlib
import sys
import tempfile
import time
import unittest

AUDITOR_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l105_struct_alignment_checker as checker  # noqa: E402


class TestL105StructAlignmentChecker(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        fixtures_path = AUDITOR_DIR / "l105_alignment_fixtures.json"
        cls.fixtures = json.loads(fixtures_path.read_text(encoding="utf-8"))
        cls.report = checker.run_repository_audit(REPO_ROOT)

    def test_ten_synthetic_vulnerability_classes_100_percent_detected(self) -> None:
        vulnerable_cases = self.fixtures["vulnerable_cases"]
        self.assertEqual(len(vulnerable_cases), 10)
        detected_categories: set[str] = set()
        for case in vulnerable_cases:
            findings = checker.audit_layout_contract(case)
            found_categories = {f.category for f in findings}
            self.assertIn(
                case["expected_category"],
                found_categories,
                msg=f"Missed synthetic vulnerability {case['id']}: got {findings}",
            )
            detected_categories.add(case["expected_category"])
        self.assertEqual(len(detected_categories), 10)

    def test_clean_control_fixtures_zero_false_positives(self) -> None:
        clean_cases = self.fixtures["clean_cases"]
        self.assertEqual(len(clean_cases), 10)
        for case in clean_cases:
            findings = checker.audit_layout_contract(case)
            self.assertEqual(
                findings,
                [],
                msg=f"False positive on clean control {case['id']}: {findings}",
            )

    def test_repository_xray_coverage_and_msvc_x86_padding_baseline(self) -> None:
        summary = self.report["summary"]
        self.assertEqual(summary["xml_protocol_count"], 117)
        self.assertEqual(summary["nested_object_count"], 52)
        self.assertEqual(summary["scalar_protocol_count"], 47)
        self.assertEqual(summary["scalar_field_row_count"], 116)
        self.assertGreaterEqual(summary["p12_s2c_catalog_count"], 905)
        self.assertEqual(
            summary["p12_s2c_catalog_row_count"] - summary["p12_s2c_catalog_count"],
            summary["p12_catalog_finding_count"],
        )
        self.assertEqual(summary["scalar_xml_overlap_count"], 47)
        self.assertEqual(summary["xml_msvc_x86_padded_protocol_count"], 22)
        self.assertEqual(summary["xml_msvc_x86_total_padding_bytes"], 109)
        self.assertEqual(summary["xray_coverage_ratio"], 1.0)
        self.assertEqual(summary["schema_finding_count"], 0)
        self.assertEqual(summary["java_finding_count"], 0)
        self.assertEqual(
            summary["total_finding_count"],
            summary["schema_finding_count"]
            + summary["java_finding_count"]
            + summary["p12_catalog_finding_count"],
        )
        p12_findings = self.report["p12_catalog_findings"]
        self.assertEqual(len(p12_findings), summary["p12_catalog_finding_count"])
        if summary["p12_catalog_finding_count"] > 0:
            self.assertTrue(all(f["rule_id"] == "L105-CATALOG-DUP-001" for f in p12_findings))
            self.assertTrue(any("2038" in f["message"] for f in p12_findings))
        else:
            self.assertEqual(p12_findings, [])

        # Verify every X-ray card contains required dual-view & SHA-256 fields
        for card in (
            self.report["xray_cards"]["xml_protocols"]
            + self.report["xray_cards"]["nested_objects"]
            + self.report["xray_cards"]["scalar_protocols"]
        ):
            self.assertEqual(len(card["wire_layout_sha256"]), 64)
            self.assertIn("padding_slots", card)
            self.assertGreaterEqual(card["msvc_x86_sizeof"], 0)

    def test_p14_pad_catalog_is_explicitly_classified_as_practice_pad_doc(self) -> None:
        clarification = self.report["p14_pad_catalog_clarification"]
        self.assertTrue(clarification["exists"])
        self.assertFalse(clarification["is_binary_padding_catalog"])
        self.assertEqual(clarification["semantic_classification"], "practice_pad_skill_catalog")
        self.assertIn("PracticePadCatalog", clarification["evidence_markers"])

    def test_java_codec_static_scan_covers_required_codec_families(self) -> None:
        scanned = {item["file"] for item in self.report["java_static_audit"]["scanned_files"]}
        required_files = {
            "NativeWireCodec.java",
            "NativeStructuredCodec.java",
            "NativeScalarCodec.java",
            "NativeItemCodec.java",
            "StageLifecycleNativeCodec.java",
            "NpcSpawnCodec.java",
            "NpcSpawnReader.java",
            "NpcSpawnWriter.java",
            "RoleDynamicNativeCodec.java",
            "RoleOtherPlayerNativeCodec.java",
            "RolePartialNativeCodec.java",
            "RolePlayerInfoNativeCodec.java",
            "RoleScenePlayerNativeCodec.java",
        }
        self.assertTrue(
            required_files.issubset(scanned),
            msg=f"Missing required Java codecs from scan: {required_files - scanned}",
        )

    def test_cli_end_to_end_json_output_and_latency(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            out_path = pathlib.Path(tmpdir) / "l105_report.json"
            t0 = time.perf_counter()
            rc = checker.main(["--repo", str(REPO_ROOT), "--json-out", str(out_path)])
            elapsed = time.perf_counter() - t0
            self.assertEqual(rc, 0)
            self.assertLessEqual(elapsed, 8.0)
            self.assertTrue(out_path.exists())
            loaded = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(len(loaded["xray_cards"]["xml_protocols"]), 117)
            self.assertEqual(len(loaded["xray_cards"]["nested_objects"]), 52)
            self.assertEqual(len(loaded["xray_cards"]["scalar_protocols"]), 47)

    def test_parse_p12_catalog_detects_opcode_2038_onpacket_va_conflict(self) -> None:
        header = "# s2c_op\twave\tsystem\ts2c_msg\ttrigger_kind\tserialize_va\tonpacket_va\tfield_spec"
        row_333 = (
            "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t"
            "0x02097140\t0x01b9b7d0\tResult|i32|0|0"
        )
        row_334 = "2148\t3\tFriendSystem\tReceivePresentBestFriend\tc2s_direct_reply\t0x02095810\t0x01b864c0\tResult|i32|0|0"
        row_336 = (
            "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t"
            "0x02097140\tnone\tResult|i32|0|0"
        )
        with tempfile.TemporaryDirectory() as tmpdir:
            tsv_path = pathlib.Path(tmpdir) / "p12_s2c_catalog.tsv"
            tsv_path.write_text(
                "\n".join([header, row_333, "", "# mid-file comment", row_334, row_336]) + "\n",
                encoding="utf-8",
            )
            catalog, row_count, findings = checker.parse_p12_catalog(tsv_path)
            self.assertEqual(row_count, 3)
            self.assertEqual(len(catalog), 2)
            self.assertEqual(catalog[2038]["onpacket_va"], "0x01b9b7d0")
            self.assertEqual(len(findings), 1)
            f = findings[0]
            self.assertEqual(f.rule_id, "L105-CATALOG-DUP-001")
            self.assertEqual(f.category, "p12_catalog_duplicate_opcode")
            self.assertEqual(f.severity, "error")
            self.assertEqual(f.location, "p12_s2c_catalog.tsv:6")
            self.assertIn("2038", f.message)
            self.assertIn("line 2", f.message)
            self.assertIn("line 6", f.message)
            self.assertIn("onpacket_va: 0x01b9b7d0 -> none", f.message)
            self.assertIn("onpacket_va: 0x01b9b7d0 -> none", f.evidence)

    def test_parse_p12_catalog_detects_identical_duplicate_row(self) -> None:
        row = "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\t0x01b9b7d0\tResult|i32|0|0"
        with tempfile.TemporaryDirectory() as tmpdir:
            tsv_path = pathlib.Path(tmpdir) / "p12_s2c_catalog.tsv"
            tsv_path.write_text(f"# header\n{row}\n{row}\n", encoding="utf-8")
            catalog, row_count, findings = checker.parse_p12_catalog(tsv_path)
            self.assertEqual(row_count, 2)
            self.assertEqual(len(catalog), 1)
            self.assertEqual(len(findings), 1)
            self.assertEqual(findings[0].rule_id, "L105-CATALOG-DUP-001")
            self.assertEqual(findings[0].location, "p12_s2c_catalog.tsv:3")
            self.assertIn("identical_row", findings[0].message)
            self.assertIn("identical_row", findings[0].evidence)

    def test_parse_p12_catalog_triple_duplicate_and_short_row(self) -> None:
        row1 = "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\t0x01b9b7d0\tResult|i32|0|0"
        row2 = "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\tnone\tResult|i32|0|0"
        row3_short = "2038\t3\tFriendSystem"
        with tempfile.TemporaryDirectory() as tmpdir:
            tsv_path = pathlib.Path(tmpdir) / "p12_s2c_catalog.tsv"
            tsv_path.write_text(f"# header\n{row1}\n{row2}\n{row3_short}\n", encoding="utf-8")
            catalog, row_count, findings = checker.parse_p12_catalog(tsv_path)
            self.assertEqual(row_count, 3)
            self.assertEqual(len(catalog), 1)
            self.assertEqual(len(findings), 2)
            self.assertEqual([f.location for f in findings], ["p12_s2c_catalog.tsv:3", "p12_s2c_catalog.tsv:4"])
            self.assertTrue(all(f.rule_id == "L105-CATALOG-DUP-001" for f in findings))
            self.assertIn("onpacket_va: 0x01b9b7d0 -> ", findings[1].evidence)

    def test_parse_p12_catalog_clean_catalog_zero_false_positives(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            tsv_path = pathlib.Path(tmpdir) / "p12_s2c_catalog.tsv"
            tsv_path.write_text(
                "# header\n\n"
                "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\t0x01b9b7d0\tResult|i32|0|0\n"
                "# comment\n"
                "2148\t3\tFriendSystem\tReceivePresentBestFriend\tc2s_direct_reply\t0x02095810\t0x01b864c0\tResult|i32|0|0\n",
                encoding="utf-8",
            )
            catalog, row_count, findings = checker.parse_p12_catalog(tsv_path)
            self.assertEqual(row_count, 2)
            self.assertEqual(len(catalog), 2)
            self.assertEqual(findings, [])

    def test_cli_fail_on_finding_gates_duplicate_p12_catalog_opcode(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            repo_dir = pathlib.Path(tmpdir) / "repo"
            res_dir = repo_dir / "server-source" / "src" / "main" / "resources"
            res_dir.mkdir(parents=True)
            (res_dir / "native_structured_schema.xml").write_text("<protocols/>\n", encoding="utf-8")
            (res_dir / "native_scalar_schema.tsv").write_text("# empty\n", encoding="utf-8")
            p12_file = res_dir / "p12_s2c_catalog.tsv"
            p12_file.write_text(
                "# header\n"
                "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\t0x01b9b7d0\tResult|i32|0|0\n"
                "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\tnone\tResult|i32|0|0\n",
                encoding="utf-8",
            )
            out_path = pathlib.Path(tmpdir) / "dup_report.json"
            rc_dup = checker.main(["--repo", str(repo_dir), "--fail-on-finding", "--json-out", str(out_path)])
            self.assertEqual(rc_dup, 1)
            loaded = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(loaded["summary"]["p12_s2c_catalog_row_count"], 2)
            self.assertEqual(loaded["summary"]["p12_s2c_catalog_count"], 1)
            self.assertEqual(loaded["summary"]["p12_catalog_finding_count"], 1)
            self.assertEqual(loaded["summary"]["total_finding_count"], 1)
            self.assertEqual(loaded["p12_catalog_findings"][0]["rule_id"], "L105-CATALOG-DUP-001")

            p12_file.write_text(
                "# header\n"
                "2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\t0x01b9b7d0\tResult|i32|0|0\n",
                encoding="utf-8",
            )
            rc_clean = checker.main(["--repo", str(repo_dir), "--fail-on-finding"])
            self.assertEqual(rc_clean, 0)


if __name__ == "__main__":
    unittest.main()
