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
        self.assertEqual(summary["p12_s2c_catalog_count"], 905)
        self.assertEqual(summary["scalar_xml_overlap_count"], 47)
        self.assertEqual(summary["xml_msvc_x86_padded_protocol_count"], 22)
        self.assertEqual(summary["xml_msvc_x86_total_padding_bytes"], 109)
        self.assertEqual(summary["xray_coverage_ratio"], 1.0)
        self.assertEqual(summary["schema_finding_count"], 0)
        self.assertEqual(summary["java_finding_count"], 0)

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


if __name__ == "__main__":
    unittest.main()
