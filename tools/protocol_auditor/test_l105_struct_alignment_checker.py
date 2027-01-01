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
        p12_path = REPO_ROOT / "server-source" / "src" / "main" / "resources" / "p12_s2c_catalog.tsv"
        proto_dir = REPO_ROOT / "server-source" / "src" / "main" / "java" / "org" / "jfzr" / "protocol"
        actual_java_count = len(list(proto_dir.rglob("*.java")))

        self.assertEqual(summary["xml_protocol_count"], 117)
        self.assertEqual(summary["nested_object_count"], 52)
        self.assertEqual(summary["scalar_protocol_count"], 47)
        self.assertEqual(summary["scalar_field_row_count"], 116)
        self.assertEqual(summary["p12_s2c_catalog_count"], len(checker.parse_p12_catalog(p12_path)))
        self.assertGreaterEqual(summary["p12_s2c_catalog_count"], 900)
        self.assertEqual(summary["scalar_xml_overlap_count"], 47)
        self.assertEqual(summary["xml_msvc_x86_padded_protocol_count"], 22)
        self.assertEqual(summary["xml_msvc_x86_total_padding_bytes"], 109)
        self.assertEqual(summary["xray_coverage_ratio"], 1.0)
        self.assertEqual(summary["schema_finding_count"], 0)
        self.assertEqual(summary["java_codecs_scanned"], actual_java_count)
        self.assertEqual(summary["java_codecs_scanned"], 161)
        self.assertGreater(summary["java_finding_count"], 0)
        self.assertGreater(summary["total_finding_count"], 0)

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

    def test_unified_report_converges_all_four_sub_engines_and_preserves_zero_fp_files(self) -> None:
        summary = self.report["summary"]
        self.assertEqual(summary["java_codecs_scanned"], 161)
        self.assertGreater(summary["total_finding_count"], 0)
        self.assertEqual(summary["typetag_drift_warning_count"], 2)
        self.assertEqual(summary["opaque_unproven_slot_count"], 41)
        self.assertEqual(summary["readonly_warning_count"], 2)
        self.assertEqual(summary["blocking_finding_count"], summary["total_finding_count"])

        # Sub-engine 1: typetag & opaque
        typetag_sec = self.report["typetag_and_opaque"]
        self.assertEqual(len(typetag_sec["typetag_drift"]), 2)
        self.assertEqual(typetag_sec["opaque_unproven_slots"]["unsupported_count"], 41)

        # Sub-engine 2: float hazards
        float_sec = self.report["float_hazards"]
        self.assertGreater(float_sec["unprotected_float_count"], 0)
        self.assertEqual(float_sec["write_before_validate_count"], 3)

        # Sub-engine 3: primitive contract matrix
        prim_sec = self.report["primitive_contract_matrix"]
        self.assertEqual(prim_sec["status"], "divergent")
        self.assertEqual(prim_sec["divergence_count"], 3)

        # Sub-engine 4: endian, magic skips, signed shifts
        ess_sec = self.report["endian_skip_shift"]
        self.assertEqual(ess_sec["files_scanned"], 161)
        self.assertEqual(ess_sec["bb_numeric_be_count"], 0)
        self.assertEqual(ess_sec["magic_skips_count"], 13)
        self.assertEqual(ess_sec["signed_shift_byte_extract_count"], 3)

        # Layout contract findings wired into main pipeline
        self.assertEqual(summary["schema_layout_contract_finding_count"], 0)
        self.assertEqual(len(self.report["layout_contract_findings"]), 13)

        # Zero-FP baseline files preserved across all static Java rules
        for safe_name in ("LobbyPreferenceData.java", "NativeWireCodec.java"):
            java_hits = [
                f for f in self.report["java_static_audit"]["findings"]
                if f["location"].startswith(safe_name)
            ]
            float_hits = [
                f for f in float_sec["findings"]
                if pathlib.Path(f["file"]).name == safe_name
            ]
            ess_hits = [
                f for f in (
                    ess_sec["bb_numeric_be"]
                    + ess_sec["magic_skips"]
                    + ess_sec["signed_shift_byte_extract"]
                )
                if f["file"] == safe_name
            ]
            self.assertEqual(java_hits, [], msg=f"Unexpected java_static_audit FP on {safe_name}")
            self.assertEqual(float_hits, [], msg=f"Unexpected float_hazards FP on {safe_name}")
            self.assertEqual(ess_hits, [], msg=f"Unexpected endian_skip_shift FP on {safe_name}")

    def test_run_repository_audit_detects_mutated_schema_via_audit_layout_contract(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            tmp_root = pathlib.Path(tmpdir)
            res_dir = tmp_root / "server-source" / "src" / "main" / "resources"
            proto_dir = tmp_root / "server-source" / "src" / "main" / "java" / "org" / "jfzr" / "protocol"
            res_dir.mkdir(parents=True)
            proto_dir.mkdir(parents=True)

            # Mutated DateTime typeTag (30424 != 30425) + mutated wireOffset (+1 drift)
            mutated_xml = (
                "<protocols>"
                '<protocol opcode="62132" nativeClass="Apple::Synthetic::MutatedDate" writer="0001">'
                '<field name="IsNewbie" kind="scalar" type="bool8" wireOffset="0" wireBytes="1"></field>'
                '<field name="Code" kind="scalar" type="u16" wireOffset="3" wireBytes="2"></field>'
                '<field name="NewbieExpiration" kind="date" typeTag="30424" wireOffset="5" wireBytes="12"></field>'
                "</protocol>"
                "</protocols>"
            )
            (res_dir / "native_structured_schema.xml").write_text(mutated_xml, encoding="utf-8")
            (res_dir / "native_scalar_schema.tsv").write_text("# empty\n", encoding="utf-8")
            (res_dir / "p12_s2c_catalog.tsv").write_text("# empty\n", encoding="utf-8")

            report = checker.run_repository_audit(tmp_root)
            layout_findings = report["layout_contract_findings"]
            found_rules = {f["rule_id"] for f in layout_findings}
            self.assertIn("L105-OFFSET-PLUS", found_rules)
            self.assertIn("L105-DATE-001", found_rules)
            self.assertGreaterEqual(report["summary"]["schema_layout_contract_finding_count"], 2)
            self.assertGreaterEqual(report["summary"]["total_finding_count"], 2)

    def test_cli_end_to_end_json_output_xray_fail_gate_and_latency(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            out_path = pathlib.Path(tmpdir) / "l105_report.json"
            xray_path = pathlib.Path(tmpdir) / "l105_xray.md"
            t0 = time.perf_counter()
            rc = checker.main(
                [
                    "--repo",
                    str(REPO_ROOT),
                    "--json-out",
                    str(out_path),
                    "--xray-out",
                    str(xray_path),
                    "--fail-on-finding",
                ]
            )
            elapsed = time.perf_counter() - t0
            self.assertEqual(rc, 1)
            self.assertLessEqual(elapsed, 8.0)
            self.assertTrue(out_path.exists())
            self.assertTrue(xray_path.exists())

            loaded = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertLessEqual(loaded["elapsed_ms"], 8000.0)
            self.assertEqual(loaded["summary"]["java_codecs_scanned"], 161)
            self.assertGreater(loaded["summary"]["total_finding_count"], 0)
            self.assertEqual(len(loaded["xray_cards"]["xml_protocols"]), 117)
            self.assertEqual(len(loaded["xray_cards"]["nested_objects"]), 52)
            self.assertEqual(len(loaded["xray_cards"]["scalar_protocols"]), 47)

            xray_md = xray_path.read_text(encoding="utf-8")
            self.assertIn("typetag_drift", xray_md)
            self.assertIn("OPAQUE_UNPROVEN", xray_md)


if __name__ == "__main__":
    unittest.main()
