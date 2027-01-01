# 模块职责：验证 L104 S2C 三源结构头与字段名交叉校验门禁的真实回归与变异检出率。
# 上游入口：通过 unittest 或 pytest 运行，仅操作只读基线或临时目录变异副本，不改存量源码。
# 线程模型：测试间相互独立，临时目录自动清理，无全局状态污染。
# 修改指南：新增审计规则后同步补充回归与变异用例，确保检出率 100% 且零误报。

"""Regression and mutation tests for l104_s2c_wire_diff_pr1430."""

import json
from pathlib import Path
import random
import shutil
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l104_s2c_sources import ARRAY_TYPE_TAG, MAP_TYPE_TAG, hash16
from l104_s2c_wire_diff_pr1430 import main as auditor_main
from l104_s2c_wire_diff_pr1430 import run_audit

REPO_ROOT = SCRIPT_DIR.parent.parent
REAL_TSV = REPO_ROOT / "server-source/src/main/resources/p12_s2c_catalog.tsv"
REAL_XML = REPO_ROOT / "server-source/src/main/resources/native_structured_schema.xml"
REAL_JAVA_DIR = REPO_ROOT / "server-source/src/main/java/org/jfzr/protocol"


def _write_clean_fixture(tmp_dir: Path) -> tuple[Path, Path, Path]:
    tsv_path = tmp_dir / "catalog.tsv"
    xml_path = tmp_dir / "schema.xml"
    java_dir = tmp_dir / "java"
    java_dir.mkdir()

    items_hash = hash16("Items")
    meta_hash = hash16("Meta")
    scores_hash = hash16("Scores")
    tsv_lines = [
        "# s2c_op\twave\tsystem\ts2c_msg\ttrigger_kind\tserialize_va\tonpacket_va\tfield_spec",
        f"10001\t1\tTestSys\tSampleMsg\tpush\t0x1000\tnone\t"
        f"AccountId|wstring|0|0;Items|array|{items_hash}|14652;Scores|map|{scores_hash}|52878",
        f"10002\t1\tTestSys\tStructMsg\tpush\t0x2000\tnone\t"
        f"Meta|struct_hdr|{meta_hash}|25276;Level|u32|0|0",
    ]
    tsv_path.write_text("\n".join(tsv_lines) + "\n", encoding="utf-8")

    xml_text = (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        "<protocols>\n"
        '<protocol opcode="10001" nativeClass="Test::SampleMsg" writer="1000">'
        '<field name="AccountId" kind="scalar" type="wstring"/>'
        '<field name="Items" kind="list"><value kind="scalar" type="u32"/></field>'
        '<field name="Scores" kind="map"><key kind="scalar" type="u32"/>'
        '<value kind="scalar" type="i32"/></field>'
        "</protocol>\n"
        '<protocol opcode="10002" nativeClass="Test::StructMsg" writer="2000">'
        '<field name="Meta" kind="object" typeTag="25276">'
        '<field name="Level" kind="scalar" type="u32"/>'
        "</field></protocol>\n"
        "</protocols>\n"
    )
    xml_path.write_text(xml_text, encoding="utf-8")

    java_code = (
        "package org.jfzr.protocol;\n"
        "public final class SampleNativeCodec {\n"
        "  private static void schema(int opcode, NativeWireCodec.Wire wire) {\n"
        "    if (opcode == 10001) {\n"
        '      writeArrayHeader(wire, "Items", 14652);\n'
        '      writeMapHeader(wire, "Scores", 52878);\n'
        "    } else if (opcode == 10002) {\n"
        '      writeStructHeader(wire, "Meta", 25276);\n'
        "    }\n"
        "  }\n"
        "}\n"
    )
    (java_dir / "SampleNativeCodec.java").write_text(java_code, encoding="utf-8")
    return tsv_path, xml_path, java_dir


class TestL104S2cWireDiff(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.report = run_audit(REAL_TSV, REAL_XML, REAL_JAVA_DIR, repo_root=REPO_ROOT)

    def test_baseline_catalog_counts_and_zero_false_positives(self) -> None:
        summary = self.report["summary"]
        expected_struct_hdr = 0
        expected_map_52878 = 0
        expected_array_14652 = 0
        for raw_line in REAL_TSV.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            spec = line.split("\t")[7]
            if not spec or spec in ("EMPTY", "NONE"):
                continue
            for token in spec.split(";"):
                _, ftype, _, tag_raw = token.split("|")
                tag = int(tag_raw)
                if ftype == "struct_hdr":
                    expected_struct_hdr += 1
                elif ftype == "map" and tag == MAP_TYPE_TAG:
                    expected_map_52878 += 1
                elif ftype == "array" and tag == ARRAY_TYPE_TAG:
                    expected_array_14652 += 1

        self.assertEqual(summary["tsv_struct_hdr_count"], expected_struct_hdr)
        self.assertGreaterEqual(summary["tsv_struct_hdr_count"], 148)
        self.assertEqual(summary["tsv_map_52878_count"], expected_map_52878)
        self.assertGreaterEqual(summary["tsv_map_52878_count"], 173)
        self.assertEqual(summary["tsv_array_14652_count"], expected_array_14652)
        self.assertGreaterEqual(summary["tsv_array_14652_count"], 301)
        self.assertEqual(summary["struct_hdr_conflict_count"], 1)
        self.assertEqual(summary["schema_field_drift_count"], 4)
        self.assertFalse(summary["gate_passed"])

    def test_e4b9_three_source_line_numbers_and_dual_path_offsets(self) -> None:
        conflicts = self.report["struct_hdr_conflicts"]
        self.assertEqual(len(conflicts), 1)
        item = conflicts[0]
        self.assertEqual(item["code"], "STRUCT_HDR_CONFLICT")
        self.assertEqual(item["severity"], "P1")
        self.assertEqual(item["opcode"], 0xE4B9)
        self.assertEqual(item["opcode_hex"], "0xE4B9")
        self.assertEqual(item["field_name"], "QuickSlots")
        self.assertEqual(item["expected"]["name_hash"], 6568)
        self.assertEqual(item["expected"]["type_tag"], MAP_TYPE_TAG)
        self.assertEqual(item["actual"]["type_tag"], ARRAY_TYPE_TAG)
        self.assertEqual(item["actual"]["nesting_depth"], 2)
        self.assertEqual(item["actual"]["inner_type_tags"], [MAP_TYPE_TAG])

        sources = item["sources"]
        self.assertTrue(sources["tsv"]["ref"].endswith("p12_s2c_catalog.tsv:L33"))
        self.assertTrue(sources["xml"]["ref"].endswith("native_structured_schema.xml:L39"))
        self.assertTrue(sources["java"]["ref"].endswith("RolePartialNativeCodec.java:L78-L81"))
        self.assertTrue(sources["java"]["callee_ref"].endswith("RolePlayerInfoNativeCodec.java:L89-L109"))

        offsets = item["offset_comparison"]
        self.assertEqual(offsets["conflict_field_offset"], 8)
        self.assertEqual(offsets["catalog_path_type_tag"], MAP_TYPE_TAG)
        self.assertEqual(offsets["runtime_path_type_tag"], ARRAY_TYPE_TAG)
        self.assertEqual(len(offsets["catalog_path_fields"]), 5)
        self.assertEqual(len(offsets["runtime_path_fields"]), 5)

    def test_four_xml_field_name_drifts(self) -> None:
        drifts = self.report["schema_field_drifts"]
        self.assertEqual(len(drifts), 4)
        observed = {
            (d["opcode"], d["tsv_field_name"], d["xml_field_name"]): d
            for d in drifts
        }
        expected_keys = {
            (15240, "PlayerGender", "playerGender"),
            (15240, "ClassType", "classType"),
            (55338, "ClassType", "classType"),
            (22454, "CurrentVipStep", "VipStep"),
        }
        self.assertEqual(set(observed.keys()), expected_keys)
        for drift in drifts:
            self.assertEqual(drift["code"], "SCHEMA_FIELD_NAME_DRIFT")
            self.assertEqual(drift["severity"], "P2")
            self.assertGreaterEqual(drift["estimated_byte_offset"], 0)
            self.assertIn(":L", drift["sources"]["tsv"]["ref"])
            self.assertIn(":L", drift["sources"]["xml"]["ref"])

    def test_mutation_tsv_type_tag_and_name_hash_tampering(self) -> None:
        rng = random.Random(104)
        mutations = [
            ("|map|52878", "|map|14652"),
            ("|array|14652", "|array|52878"),
            ("|map|52878", "|map|0"),
            ("|struct_hdr|", "|struct_hdr_bad|"),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            tsv_path, xml_path, java_dir = _write_clean_fixture(tmp_dir)
            base_report = run_audit(tsv_path, xml_path, java_dir, repo_root=tmp_dir)
            self.assertEqual(base_report["summary"]["struct_hdr_conflict_count"], 0)

            base_tsv = tsv_path.read_text(encoding="utf-8")
            # 1. Flip 52878 -> 14652, 14652 -> 52878, and -> 0
            for old_tag, new_tag in [("52878", "14652"), ("14652", "52878"), ("52878", "0"), ("25276", "0")]:
                mutated = base_tsv.replace(f"|{old_tag}", f"|{new_tag}", 1)
                tsv_path.write_text(mutated, encoding="utf-8")
                res = run_audit(tsv_path, xml_path, java_dir, repo_root=tmp_dir)
                self.assertGreater(res["summary"]["struct_hdr_conflict_count"], 0, (old_tag, new_tag))

            # 2. Tamper dual 16-bit name_hash with random values
            meta_hash = str(hash16("Meta"))
            for _ in range(5):
                fake_hash = str(rng.randint(1, 60000))
                if fake_hash == meta_hash:
                    fake_hash = str((int(meta_hash) + 7) % 65535)
                mutated = base_tsv.replace(f"Meta|struct_hdr|{meta_hash}|25276", f"Meta|struct_hdr|{fake_hash}|25276")
                tsv_path.write_text(mutated, encoding="utf-8")
                res = run_audit(tsv_path, xml_path, java_dir, repo_root=tmp_dir)
                self.assertGreater(res["summary"]["struct_hdr_conflict_count"], 0)

            # 3. Tamper struct_hdr type_tag to another non-zero value
            mutated = base_tsv.replace("|25276", "|25277", 1)
            tsv_path.write_text(mutated, encoding="utf-8")
            res = run_audit(tsv_path, xml_path, java_dir, repo_root=tmp_dir)
            self.assertGreater(res["summary"]["struct_hdr_conflict_count"], 0)
            self.assertEqual(len(mutations), 4)

    def test_mutation_xml_omission_and_container_flip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            tsv_path, xml_path, java_dir = _write_clean_fixture(tmp_dir)
            base_xml = xml_path.read_text(encoding="utf-8")

            # Omit a field from XML
            scores_tag = (
                '<field name="Scores" kind="map"><key kind="scalar" type="u32"/>'
                '<value kind="scalar" type="i32"/></field>'
            )
            omitted = base_xml.replace(scores_tag, "")
            xml_path.write_text(omitted, encoding="utf-8")
            res_omit = run_audit(tsv_path, xml_path, java_dir, repo_root=tmp_dir)
            self.assertEqual(res_omit["summary"]["struct_hdr_conflict_count"], 1)
            self.assertEqual(res_omit["struct_hdr_conflicts"][0]["reason"], "xml_field_omitted")

            # Flip list -> map in XML
            flipped = base_xml.replace('name="Items" kind="list"', 'name="Items" kind="map"')
            xml_path.write_text(flipped, encoding="utf-8")
            res_flip = run_audit(tsv_path, xml_path, java_dir, repo_root=tmp_dir)
            self.assertEqual(res_flip["summary"]["struct_hdr_conflict_count"], 1)
            self.assertEqual(res_flip["struct_hdr_conflicts"][0]["field_name"], "Items")

    def test_mutation_java_write_header_tamper_and_omission(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            tsv_path, xml_path, java_dir = _write_clean_fixture(tmp_dir)
            java_file = java_dir / "SampleNativeCodec.java"
            base_java = java_file.read_text(encoding="utf-8")

            # Tamper writeMapHeader type_tag 52878 -> 14652
            java_file.write_text(base_java.replace("52878", "14652"), encoding="utf-8")
            res_map = run_audit(tsv_path, xml_path, java_dir, repo_root=tmp_dir)
            self.assertEqual(res_map["summary"]["struct_hdr_conflict_count"], 1)
            self.assertEqual(res_map["struct_hdr_conflicts"][0]["field_name"], "Scores")

            # Tamper writeStructHeader type_tag 25276 -> 9999
            java_file.write_text(base_java.replace("25276", "9999"), encoding="utf-8")
            res_struct = run_audit(tsv_path, xml_path, java_dir, repo_root=tmp_dir)
            self.assertEqual(res_struct["summary"]["struct_hdr_conflict_count"], 1)
            self.assertEqual(res_struct["struct_hdr_conflicts"][0]["field_name"], "Meta")

            # Omit container write in Java
            java_file.write_text(base_java.replace('writeMapHeader(wire, "Scores", 52878);\n', ""), encoding="utf-8")
            res_omit = run_audit(tsv_path, xml_path, java_dir, repo_root=tmp_dir)
            self.assertEqual(res_omit["summary"]["struct_hdr_conflict_count"], 1)
            self.assertEqual(res_omit["struct_hdr_conflicts"][0]["reason"], "java_field_omitted")

    def test_cli_writes_json_report_and_strict_gate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            out_file = tmp_dir / "s2c_wire_diff_report.json"
            exit_strict = auditor_main(
                [
                    "--tsv",
                    str(REAL_TSV),
                    "--xml",
                    str(REAL_XML),
                    "--java-dir",
                    str(REAL_JAVA_DIR),
                    "--output",
                    str(out_file),
                    "--strict",
                ]
            )
            self.assertEqual(exit_strict, 1)
            payload = json.loads(out_file.read_text(encoding="utf-8"))
            self.assertEqual(payload["summary"]["struct_hdr_conflict_count"], 1)
            self.assertEqual(payload["summary"]["schema_field_drift_count"], 4)

            tsv_clean, xml_clean, java_clean = _write_clean_fixture(tmp_dir)
            clean_out = tmp_dir / "clean_report.json"
            exit_clean = auditor_main(
                [
                    "--tsv",
                    str(tsv_clean),
                    "--xml",
                    str(xml_clean),
                    "--java-dir",
                    str(java_clean),
                    "--output",
                    str(clean_out),
                    "--strict",
                ]
            )
            self.assertEqual(exit_clean, 0)
            shutil.rmtree(java_clean)


if __name__ == "__main__":
    unittest.main()
