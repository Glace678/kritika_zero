# 【模块职责】验证 L105 校验器的 hash16 复算、基线 2 处漂移与 41 处盲区检出，以及合成变异用例。
# 【上游入口与下游输出】通过 unittest 驱动 l105_struct_alignment_checker_pr1452 与 l105_xray_layout，校验 JSON 与 X 光卡契约。
# 【线程模型与不变量】所有变异用例均在临时目录或内存副本执行，绝不修改仓库存量 XML 或 Java 文件。
# 【安全修改指南】运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v。

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

_AUDITOR_DIR = Path(__file__).resolve().parent
if str(_AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(_AUDITOR_DIR))

from l105_struct_alignment_checker_pr1452 import (  # noqa: E402
    DEFAULT_ROLE_CODEC_PATH,
    DEFAULT_SCHEMA_PATH,
    OPAQUE_UNPROVEN,
    apple_hash16,
    audit_schema,
    main,
    render_xray_markdown,
)
from l105_xray_layout import build_protocol_xray  # noqa: E402


class TestL105StructAlignmentChecker(unittest.TestCase):
    """覆盖 hash16 复算、基线扫描、合成 typeTag 篡改与 unsupported 节点变异。"""

    def test_apple_hash16_matches_native_wire_codec_vectors(self) -> None:
        vectors = {
            "": 0,
            "Apple::DailyTodoAchievement": 11627,
            "Apple::CustomHudOffset": 24703,
            "array": 14652,
            "associative_array": 52878,
            "Apple::DateTime": 30425,
            "Apple::CashProduct": 39297,
            "Apple::PlayerInfo": 19341,
            "Apple::ActiveCondition": 26106,
        }
        for name, expected in vectors.items():
            with self.subTest(name=name):
                self.assertEqual(apple_hash16(name), expected)

    def test_baseline_schema_reports_exact_drifts_and_41_opaque_slots(self) -> None:
        report = audit_schema(DEFAULT_SCHEMA_PATH, DEFAULT_ROLE_CODEC_PATH)
        summary = report["summary"]
        self.assertEqual(summary["total_protocols"], 117)
        self.assertEqual(summary["total_object_nodes"], 52)
        self.assertEqual(summary["matched_object_nodes"], 50)
        self.assertEqual(summary["typetag_drift_count"], 2)
        self.assertEqual(summary["unsupported_slot_count"], 41)
        self.assertEqual(summary["unsupported_protocol_count"], 30)
        self.assertTrue(summary["custom_hud_offsets_passthrough_detected"])

        drifts = report["typetag_drift"]
        self.assertEqual([item["opcode"] for item in drifts], [105, 16947])
        for item in drifts:
            self.assertEqual(item["native_type"], "Apple::DailyTodoAchievement")
            self.assertEqual(item["xml_type_tag"], 30598)
            self.assertEqual(item["expected_hash16"], 11627)
            self.assertEqual(item["writer"], "00819720")
            self.assertEqual(item["severity"], "WARNING_READONLY")
            self.assertEqual(item["action"], "RETAIN_LIVE_TAG_PENDING_CAPTURE")

        opaque = report["opaque_unproven_slots"]
        self.assertEqual(opaque["unsupported_count"], 41)
        self.assertEqual(opaque["unsupported_protocol_count"], 30)
        self.assertEqual(
            opaque["reason_categories"],
            {
                "missing_or_recursive_native_writer": 3,
                "native_writer_not_exported": 36,
                "unresolved_native_field": 1,
                "unsupported_native_slot": 1,
            },
        )
        self.assertEqual(sum(opaque["reason_categories"].values()), 41)
        for slot in opaque["slots"]:
            self.assertEqual(slot["status"], OPAQUE_UNPROVEN)
            self.assertTrue(slot["offset_accumulation_halted"])
            self.assertTrue(bool(slot["reason"]))

        hud = opaque["custom_hud_offsets_passthrough"]
        self.assertIsNotNone(hud)
        self.assertEqual(hud["status"], OPAQUE_UNPROVEN)
        self.assertEqual(hud["opcodes"], [1230, 8568])
        self.assertEqual(hud["value_native_type"], "Apple::CustomHudOffset")
        self.assertEqual(hud["value_type_tag"], 24703)
        self.assertEqual(hud["passthrough_input_field"], "RawValue")
        self.assertEqual(hud["writer"], "007e43c0")
        self.assertTrue(hud["offset_accumulation_halted"])
        self.assertIn("proven element size", hud["reason"])

    def test_synthetic_typetag_plus_minus_one_mutation_detects_all_50_objects(self) -> None:
        base_xml = DEFAULT_SCHEMA_PATH.read_text(encoding="utf-8")
        tree = ET.ElementTree(ET.fromstring(base_xml))
        normal_indices = [
            idx
            for idx, elem in enumerate(tree.getroot().iter())
            if elem.attrib.get("kind") == "object"
            and int(elem.attrib["typeTag"]) == apple_hash16(elem.attrib["nativeType"])
        ]
        self.assertEqual(len(normal_indices), 50)
        with tempfile.TemporaryDirectory() as tmpdir:
            mutated_path = Path(tmpdir) / "mutated_schema.xml"
            for target_idx in normal_indices:
                for delta in (-1, 1):
                    self._assert_single_object_mutation(base_xml, target_idx, delta, mutated_path)

    def _assert_single_object_mutation(
        self,
        base_xml: str,
        target_idx: int,
        delta: int,
        mutated_path: Path,
    ) -> None:
        root = ET.fromstring(base_xml)
        nodes = list(root.iter())
        target = nodes[target_idx]
        original_tag = int(target.attrib["typeTag"])
        mutated_tag = (original_tag + delta) & 0xFFFF
        target.attrib["typeTag"] = str(mutated_tag)
        mutated_path.write_text(ET.tostring(root, encoding="unicode"), encoding="utf-8")

        report = audit_schema(mutated_path, role_codec_path=None)
        self.assertEqual(report["summary"]["typetag_drift_count"], 3)
        matched = [
            item
            for item in report["typetag_drift"]
            if item["native_type"] == target.attrib["nativeType"]
            and item["xml_type_tag"] == mutated_tag
            and item["expected_hash16"] == original_tag
        ]
        self.assertTrue(matched, f"Missed mutation on {target.attrib['nativeType']} delta={delta}")

    def test_synthetic_unsupported_node_halts_branch_fixed_offset(self) -> None:
        xml_text = (
            '<protocol opcode="99901" nativeClass="Apple::Synthetic::BranchHalt" writer="dead0001">'
            '<field name="HeaderId" kind="scalar" type="i32"></field>'
            '<field name="Flags" kind="scalar" type="u16"></field>'
            '<field name="OpaqueBlob" kind="unsupported" nativeType="Apple::OpaqueBlob" '
            'writer="0xdeadbeef" reason="Synthetic unproven writer: 0xdeadbeef"></field>'
            '<field name="TailValue" kind="scalar" type="i32"></field>'
            "</protocol>"
        )
        card = build_protocol_xray(ET.fromstring(xml_text))
        slots = card["slots"]
        self.assertEqual(slots[0]["fixed_offset"], 0)
        self.assertEqual(slots[1]["fixed_offset"], 4)
        self.assertEqual(slots[2]["status"], OPAQUE_UNPROVEN)
        self.assertEqual(slots[2]["fixed_offset"], 6)
        self.assertTrue(slots[2]["offset_accumulation_halted"])
        self.assertEqual(slots[2]["writer"], "0xdeadbeef")
        self.assertEqual(slots[2]["reason"], "Synthetic unproven writer: 0xdeadbeef")
        self.assertIsNone(slots[3]["fixed_offset"])
        self.assertTrue(slots[3]["blocked_by_opaque"])
        self.assertTrue(card["branch_offset_halted"])
        self.assertIsNone(card["final_fixed_offset"])

    def test_synthetic_nested_object_unsupported_halts_parent_branch(self) -> None:
        tag = apple_hash16("Apple::Synthetic::Inner")
        xml_text = (
            '<protocol opcode="99902" nativeClass="Apple::Synthetic::NestedHalt" writer="dead0002">'
            '<field name="Prefix" kind="scalar" type="u32"></field>'
            f'<field name="Inner" kind="object" typeTag="{tag}" '
            'nativeType="Apple::Synthetic::Inner" writer="00112233">'
            '<field name="InnerHead" kind="scalar" type="u16"></field>'
            '<field name="InnerOpaque" kind="unsupported" nativeType="Apple::UnknownInner" '
            'writer="00445566" reason="Native writer not exported: 00445566"></field>'
            '<field name="InnerAfter" kind="scalar" type="u32"></field>'
            "</field>"
            '<field name="AfterInner" kind="scalar" type="u64"></field>'
            "</protocol>"
        )
        card = build_protocol_xray(ET.fromstring(xml_text))
        self.assertEqual(card["typetag_drift"], [])
        inner = card["slots"][1]
        self.assertEqual(inner["fixed_offset"], 4)
        self.assertTrue(inner["branch_offset_halted"])
        self.assertEqual(inner["fields"][0]["fixed_offset"], 8)
        self.assertEqual(inner["fields"][1]["status"], OPAQUE_UNPROVEN)
        self.assertEqual(inner["fields"][1]["fixed_offset"], 10)
        self.assertIsNone(inner["fields"][2]["fixed_offset"])
        self.assertTrue(inner["fields"][2]["blocked_by_opaque"])
        self.assertIsNone(card["slots"][2]["fixed_offset"])
        self.assertTrue(card["slots"][2]["blocked_by_opaque"])

    def test_synthetic_extra_unsupported_node_mutation_increments_count_to_42(self) -> None:
        root = ET.fromstring(DEFAULT_SCHEMA_PATH.read_text(encoding="utf-8"))
        extra_proto = ET.SubElement(
            root,
            "protocol",
            {
                "opcode": "65500",
                "nativeClass": "Apple::Synthetic::ExtraOpaque",
                "writer": "00ff00ff",
            },
        )
        ET.SubElement(
            extra_proto,
            "field",
            {
                "name": "MutatedSlot",
                "kind": "unsupported",
                "nativeType": "Apple::MutatedOpaque",
                "writer": "00abcdef",
                "reason": "Native writer not exported: 00abcdef",
            },
        )
        with tempfile.TemporaryDirectory() as tmpdir:
            mutated_path = Path(tmpdir) / "extra_opaque.xml"
            mutated_path.write_text(ET.tostring(root, encoding="unicode"), encoding="utf-8")
            report = audit_schema(mutated_path, DEFAULT_ROLE_CODEC_PATH)
        self.assertEqual(report["summary"]["unsupported_slot_count"], 42)
        self.assertEqual(report["summary"]["unsupported_protocol_count"], 31)

    def test_cli_outputs_json_and_xray_markdown_and_strict_mode(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            json_out = Path(tmpdir) / "report.json"
            xray_out = Path(tmpdir) / "xray.md"
            rc_default = main(
                [
                    "--schema",
                    str(DEFAULT_SCHEMA_PATH),
                    "--role-codec",
                    str(DEFAULT_ROLE_CODEC_PATH),
                    "--json-out",
                    str(json_out),
                    "--xray-out",
                    str(xray_out),
                ]
            )
            self.assertEqual(rc_default, 0)
            payload = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(payload["summary"]["typetag_drift_count"], 2)
            self.assertEqual(payload["summary"]["unsupported_slot_count"], 41)

            xray_md = xray_out.read_text(encoding="utf-8")
            self.assertIn("typetag_drift", xray_md)
            self.assertIn("opaque_unproven_slots", xray_md)
            self.assertIn("30598", xray_md)
            self.assertIn("11627", xray_md)
            self.assertIn("CustomHudOffsets", xray_md)
            self.assertIn(OPAQUE_UNPROVEN, xray_md)

            rc_strict = main(
                [
                    "--schema",
                    str(DEFAULT_SCHEMA_PATH),
                    "--role-codec",
                    str(DEFAULT_ROLE_CODEC_PATH),
                    "--json-out",
                    str(json_out),
                    "--strict",
                ]
            )
            self.assertEqual(rc_strict, 1)


if __name__ == "__main__":
    unittest.main()
