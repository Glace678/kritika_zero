# 模块职责：验证 L104 Java 编解码器解析器的递归委托、List.of 循环展开与 struct_hdr 漏写检出能力。
# 上游入口：通过 pytest 或 unittest 运行，仅只读扫描仓库基线或在临时目录副本执行变异测试。
# 线程模型：测试间相互独立，临时目录自动清理，无共享可变状态或源码写入副作用。
# 修改指南：扩展 l104_java_codec_parser.py 语法支持后运行 pytest tools/protocol_auditor/test_l104_java_codec_parser.py -v。

"""Regression, mutation, and cycle-guard tests for l104_java_codec_parser and struct_hdr omissions."""

from pathlib import Path
import shutil
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l104_java_codec_parser import parse_java_codecs
from l104_s2c_sources import ARRAY_TYPE_TAG, MAP_TYPE_TAG, parse_tsv_catalog, parse_xml_schema
from l104_s2c_wire_diff_pr1430 import _check_java_omissions, run_audit

REPO_ROOT = SCRIPT_DIR.parent.parent
REAL_TSV = REPO_ROOT / "server-source/src/main/resources/p12_s2c_catalog.tsv"
REAL_XML = REPO_ROOT / "server-source/src/main/resources/native_structured_schema.xml"
REAL_JAVA_DIR = REPO_ROOT / "server-source/src/main/java/org/jfzr/protocol"


def _copy_java_codecs(dst_dir: Path) -> Path:
    dst_dir.mkdir(parents=True, exist_ok=True)
    for src in REAL_JAVA_DIR.glob("*NativeCodec.java"):
        shutil.copy2(src, dst_dir / src.name)
    helper = REAL_JAVA_DIR / "NativeItemCodec.java"
    if helper.exists():
        shutil.copy2(helper, dst_dir / helper.name)
    return dst_dir


class TestL104JavaCodecParser(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tsv = parse_tsv_catalog(REAL_TSV)
        cls.xml = parse_xml_schema(REAL_XML)
        cls.codecs = parse_java_codecs(REAL_JAVA_DIR, repo_root=REPO_ROOT)
        cls.report = run_audit(REAL_TSV, REAL_XML, REAL_JAVA_DIR, repo_root=REPO_ROOT)

    def test_actor_inventory_all_five_catalog_opcodes_extracted(self) -> None:
        expected = {
            0x1AA5: {"Skills": ARRAY_TYPE_TAG, "RemovedEventOptionSerials": ARRAY_TYPE_TAG},
            0x4BE3: {
                "EquipInfo": MAP_TYPE_TAG,
                "OldSubAvatarSlots": MAP_TYPE_TAG,
                "NewSubAvatarSlots": MAP_TYPE_TAG,
                "AvatarSetVisualEffectInfos": ARRAY_TYPE_TAG,
            },
            0x62B7: {"InventoryTab": MAP_TYPE_TAG, "EquipTab": MAP_TYPE_TAG},
            0x75A0: {"Items": ARRAY_TYPE_TAG},
            0xAB0B: {"Buffs": ARRAY_TYPE_TAG},
        }
        self.assertGreaterEqual(len(self.codecs), 34)
        self.assertNotIn(0x08FC, self.codecs)

        for opcode, expected_fields in expected.items():
            codec = self.codecs.get(opcode)
            self.assertIsNotNone(codec, f"Missing parsed codec for 0x{opcode:04X}")
            assert codec is not None
            self.assertTrue(codec.source_path.endswith("ActorInventoryNativeCodec.java"))
            actual_tags = {f.name: f.type_tag for f in codec.fields}
            self.assertEqual(actual_tags, expected_fields)

            tsv_entry = self.tsv.entries[opcode]
            tsv_tags = {
                f.name: f.type_tag
                for f in tsv_entry.fields
                if f.field_type in ("array", "map")
            }
            self.assertEqual(actual_tags, tsv_tags)

    def test_struct_hdr_protocols_checked_without_false_positives(self) -> None:
        struct_hdr_opcodes = (0x3D6C, 0xD258, 0xF363, 0x4233, 0x9F65)
        for opcode in struct_hdr_opcodes:
            entry = self.tsv.entries[opcode]
            codec = self.codecs[opcode]
            self.assertTrue(any(f.field_type == "struct_hdr" for f in entry.fields))
            omissions = _check_java_omissions(entry, self.xml.entries.get(opcode), codec)
            self.assertEqual(omissions, [], f"Unexpected omission for 0x{opcode:04X}: {omissions}")

        d_names = {f.name for f in self.codecs[0x3D6C].fields}
        tsv_3d6c = {f.name for f in self.tsv.entries[0x3D6C].fields if f.field_type in ("array", "map")}
        self.assertEqual(len(tsv_3d6c), 20)
        self.assertTrue(tsv_3d6c.issubset(d_names))

        f_names = {f.name for f in self.codecs[0xF363].fields}
        tsv_f363 = {f.name for f in self.tsv.entries[0xF363].fields if f.field_type in ("array", "map")}
        self.assertEqual(len(tsv_f363), 4)
        self.assertTrue(tsv_f363.issubset(f_names))

        self.assertIn("List", {f.name for f in self.codecs[0xD258].fields})
        self.assertEqual(self.report["summary"]["struct_hdr_conflict_count"], 1)
        self.assertEqual(self.report["struct_hdr_conflicts"][0]["opcode"], 0xE4B9)

    def test_mutation_actor_inventory_omission_and_tag_tamper(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            java_dir = _copy_java_codecs(Path(tmp) / "protocol")
            actor_file = java_dir / "ActorInventoryNativeCodec.java"
            original = actor_file.read_text(encoding="utf-8")

            # 1. Omit container inside same-class helper method (0x1AA5)
            mutated_helper = original.replace(
                'wire.list("RemovedEventOptionSerials", 14652, 4, localWire -> localWire.u32("Value"));',
                "// removed",
            )
            actor_file.write_text(mutated_helper, encoding="utf-8")
            res = run_audit(REAL_TSV, REAL_XML, java_dir, repo_root=REPO_ROOT)
            hits = [c for c in res["struct_hdr_conflicts"] if c["opcode"] == 0x1AA5]
            self.assertEqual(len(hits), 1)
            self.assertEqual(hits[0]["reason"], "java_field_omitted")
            self.assertIn("RemovedEventOptionSerials", hits[0]["missing_fields"])

            # 2. Omit container inside List.of(...) loop (0x62B7)
            mutated_loop = original.replace(
                'List.of("InventoryTab", "EquipTab")',
                'List.of("InventoryTab")',
            )
            actor_file.write_text(mutated_loop, encoding="utf-8")
            res = run_audit(REAL_TSV, REAL_XML, java_dir, repo_root=REPO_ROOT)
            hits = [c for c in res["struct_hdr_conflicts"] if c["opcode"] == 0x62B7]
            self.assertEqual(len(hits), 1)
            self.assertEqual(hits[0]["reason"], "java_field_omitted")
            self.assertIn("EquipTab", hits[0]["missing_fields"])

            # 3. Tamper type_tag inside delegated helper's List.of(...) loop (0x4BE3)
            mutated_tag = original.replace(
                "text,\n          52878,\n          MIN_SUB_AVATAR_BYTES,",
                "text,\n          14652,\n          MIN_SUB_AVATAR_BYTES,",
            )
            actor_file.write_text(mutated_tag, encoding="utf-8")
            res = run_audit(REAL_TSV, REAL_XML, java_dir, repo_root=REPO_ROOT)
            hits = [c for c in res["struct_hdr_conflicts"] if c["opcode"] == 0x4BE3]
            self.assertEqual({h["field_name"] for h in hits}, {"OldSubAvatarSlots", "NewSubAvatarSlots"})
            for hit in hits:
                self.assertEqual(hit["reason"], "java_codec_type_tag_conflict")
                self.assertIn("ActorInventoryNativeCodec.java:L", hit["sources"]["java"]["ref"])
                self.assertIn("ActorInventoryNativeCodec.java:L", hit["sources"]["java"]["callee_ref"])

    def test_mutation_struct_hdr_protocol_container_omissions(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            java_dir = _copy_java_codecs(Path(tmp) / "protocol")

            # 1. Omit container in 0x3D6C (RoleDynamicNativeCodec List.of + vector helper)
            dyn_file = java_dir / "RoleDynamicNativeCodec.java"
            dyn_orig = dyn_file.read_text(encoding="utf-8")
            dyn_file.write_text(
                dyn_orig.replace(
                    'List.of("GameSps", "AwakeningPoints", "GameOverClockSps")',
                    'List.of("GameSps", "GameOverClockSps")',
                ),
                encoding="utf-8",
            )
            res = run_audit(REAL_TSV, REAL_XML, java_dir, repo_root=REPO_ROOT)
            hits_3d6c = [c for c in res["struct_hdr_conflicts"] if c["opcode"] == 0x3D6C]
            self.assertEqual(len(hits_3d6c), 1)
            self.assertEqual(hits_3d6c[0]["reason"], "java_field_omitted")
            self.assertEqual(hits_3d6c[0]["missing_fields"], ["AwakeningPoints"])
            dyn_file.write_text(dyn_orig, encoding="utf-8")

            # 2. Omit container in 0xF363 (RolePartialNativeCodec List.of loop)
            partial_file = java_dir / "RolePartialNativeCodec.java"
            partial_orig = partial_file.read_text(encoding="utf-8")
            partial_file.write_text(
                partial_orig.replace(
                    'List.of("SentRequests", "ReceivedRequests", "BlockingFriends")',
                    'List.of("SentRequests", "ReceivedRequests")',
                ),
                encoding="utf-8",
            )
            res = run_audit(REAL_TSV, REAL_XML, java_dir, repo_root=REPO_ROOT)
            hits_f363 = [c for c in res["struct_hdr_conflicts"] if c["opcode"] == 0xF363]
            self.assertEqual(len(hits_f363), 1)
            self.assertEqual(hits_f363[0]["reason"], "java_field_omitted")
            self.assertEqual(hits_f363[0]["missing_fields"], ["BlockingFriends"])
            partial_file.write_text(partial_orig, encoding="utf-8")

            # 3. Omit container in 0xD258 (RolePlayerInfoNativeCodec::buffs method ref)
            player_file = java_dir / "RolePlayerInfoNativeCodec.java"
            player_orig = player_file.read_text(encoding="utf-8")
            player_file.write_text(
                player_orig.replace('wire.objects(\n        "List",', 'wire.objects(\n        "Other",'),
                encoding="utf-8",
            )
            res = run_audit(REAL_TSV, REAL_XML, java_dir, repo_root=REPO_ROOT)
            hits_d258 = [c for c in res["struct_hdr_conflicts"] if c["opcode"] == 0xD258]
            self.assertEqual(len(hits_d258), 1)
            self.assertEqual(hits_d258[0]["reason"], "java_field_omitted")
            self.assertEqual(hits_d258[0]["missing_fields"], ["List"])

    def test_cyclic_same_class_delegation_terminates_without_recursion_error(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            java_dir = Path(tmp)
            cyclic_code = (
                "package org.jfzr.protocol;\n"
                "public final class CyclicNativeCodec {\n"
                "  private static void schema(int opcode, NativeWireCodec.Wire wire) {\n"
                "    switch (opcode) {\n"
                "      case 42424:\n"
                "        helperA(wire);\n"
                "        break;\n"
                "      default:\n"
                "        break;\n"
                "    }\n"
                "  }\n"
                "  private static void helperA(NativeWireCodec.Wire wire) {\n"
                '    wire.list("Alpha", 14652, w -> w.u32("Value"));\n'
                "    helperB(wire);\n"
                "  }\n"
                "  private static void helperB(NativeWireCodec.Wire wire) {\n"
                '    wire.list("Beta", 52878, w -> w.u32("Value"));\n'
                "    helperA(wire);\n"
                "  }\n"
                "}\n"
            )
            (java_dir / "CyclicNativeCodec.java").write_text(cyclic_code, encoding="utf-8")
            codecs = parse_java_codecs(java_dir)
            self.assertIn(42424, codecs)
            fields = {f.name: f.type_tag for f in codecs[42424].fields}
            self.assertEqual(fields, {"Alpha": ARRAY_TYPE_TAG, "Beta": MAP_TYPE_TAG})


if __name__ == "__main__":
    unittest.main()
