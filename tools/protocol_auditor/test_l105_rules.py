# 【模块职责】验证 L105 端序、跳字节常量与右移位运算审计规则的基线指标、反证零误报与合成变异检出率。
# 【上游入口与下游输出】通过 unittest 或 pytest 运行，校验 tools/protocol_auditor/l105_*.py 与 161 个协议文件基线。
# 【线程模型与不变量】只读扫描协议目录并全部使用内存源码片段构造合成测试，不修改任何存量业务文件。
# 【安全修改指南】运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v 验证。

from __future__ import annotations

import io
import json
from pathlib import Path
import sys
import unittest
from contextlib import redirect_stdout

_AUDITOR_DIR = str(Path(__file__).resolve().parent)
if _AUDITOR_DIR not in sys.path:
    sys.path.insert(0, _AUDITOR_DIR)

from l105_auditor import audit_path, audit_source, format_text_report, main
from l105_endian_rules import RULE_BB_ENDIAN
from l105_skip_shift_rules import (
    RULE_MAGIC_SKIP,
    RULE_SIGNED_SHIFT,
    audit_magic_skips,
    check_skip_drift,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
PROTOCOL_DIR = REPO_ROOT / "server-source" / "src" / "main" / "java" / "org" / "jfzr" / "protocol"


class TestL105Baseline(unittest.TestCase):
    """验证全库 161 个协议文件的基线审计指标与精确位置。"""

    def test_baseline_counts_and_locations(self) -> None:
        report = audit_path(PROTOCOL_DIR)
        self.assertEqual(report.files_scanned, 161)
        self.assertEqual(report.bb_numeric_be_count, 0)
        self.assertEqual(report.magic_skips_count, 13)
        self.assertEqual(report.signed_shift_byte_extract_count, 3)
        self.assertEqual(report.unaligned_skips_count, 3)

        skip_locs = {(item.file, item.line, item.skip_bytes) for item in report.magic_skips}
        expected_skips = {
            ("EquipmentCodec.java", 89, 2),
            ("EquipmentCodec.java", 93, 12),
            ("EquipmentCodec.java", 95, 4),
            ("EquipmentCodec.java", 181, 4),
            ("EquipmentCodec.java", 194, 4),
            ("InventoryFieldReader.java", 48, 2),
            ("InventoryItemFields.java", 44, 4),
            ("InventoryItemFields.java", 107, 4),
            ("InventoryItemFields.java", 111, 9),
            ("InventoryItemFields.java", 113, 8),
            ("InventoryItemFields.java", 117, 8),
            ("InventoryItemFields.java", 118, 1),
            ("InventoryItemFields.java", 122, 5),
        }
        self.assertEqual(skip_locs, expected_skips)

        unaligned_bytes = sorted(
            item.skip_bytes for item in report.magic_skips if item.alignment_tier == "unaligned"
        )
        self.assertEqual(unaligned_bytes, [1, 5, 9])

        shift_locs = {(item.file, item.line) for item in report.signed_shift_byte_extract}
        self.assertEqual(
            shift_locs,
            {
                ("EquipmentBuilder.java", 204),
                ("RoleTextFields.java", 22),
                ("RoleTextFields.java", 252),
            },
        )


class TestL105Counterexamples(unittest.TestCase):
    """验证反证用例 0 误报（CharsetDecoder、对称符号扩展、Java 泛型、无符号右移、注释/字符串）。"""

    def test_lobby_preference_charset_decoder_zero_fp(self) -> None:
        source = """
        class LobbyPreferenceData {
          String decode(byte[] json) throws Exception {
            String decoded =
                StandardCharsets.UTF_16LE.newDecoder().decode(java.nio.ByteBuffer.wrap(json)).toString();
            ByteBuffer wrapped = ByteBuffer.wrap(json);
            String second = StandardCharsets.UTF_16LE.newDecoder().decode(wrapped).toString();
            return decoded + second;
          }
        }
        """
        report = audit_source(source, "LobbyPreferenceData.java")
        self.assertEqual(report.bb_numeric_be_count, 0)

    def test_little_endian_bytebuffer_zero_fp(self) -> None:
        source = """
        class SafeCodec {
          void encode(byte[] data, int v) {
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(0, v);
            var buf = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            buf.putLong(0, 123L);
            ByteBuffer deferred = ByteBuffer.wrap(data);
            deferred.order(ByteOrder.LITTLE_ENDIAN);
            deferred.putShort(0, (short) 7);
          }
        }
        """
        report = audit_source(source, "SafeCodec.java")
        self.assertEqual(report.bb_numeric_be_count, 0)

    def test_native_wire_codec_sign_extension_zero_fp(self) -> None:
        source = """
        class NativeWireCodec {
          long signExtend(long identifier, int integerIndex, int bits) {
            identifier = identifier << 64 - integerIndex * 8 >> 64 - integerIndex * 8;
            long a = (identifier << 24) >> 24;
            long b = ((long) identifier << (64 - bits)) >> (64 - bits);
            return identifier + a + b;
          }
        }
        """
        report = audit_source(source, "NativeWireCodec.java")
        self.assertEqual(report.signed_shift_byte_extract_count, 0)

    def test_generics_unsigned_shifts_and_dynamic_skip_zero_fp(self) -> None:
        source = """
        class GenericAndSafe {
          private static final Map<Integer, List<Map<String, Object>>> TABLE = new HashMap<>();
          List<List<String>> pools = new ArrayList<List<String>>();
          void skip(int count) {
            this.skip(count * 2);
          }
          byte[] writeU32(int v) {
            // ByteBuffer.wrap(buf).putInt(0, v); cursor.skip(9); v >> 8 & 0xFF
            String msg = "cursor.skip(5); v >> 8 & 0xFF";
            return new byte[] {
              (byte) (v & 0xFF),
              (byte) (v >>> 8 & 0xFF),
              (byte) (v >>> 16 & 0xFF),
              (byte) (v >>> 24 & 0xFF)
            };
          }
        }
        """
        report = audit_source(source, "GenericAndSafe.java")
        self.assertEqual(report.bb_numeric_be_count, 0)
        self.assertEqual(report.magic_skips_count, 0)
        self.assertEqual(report.signed_shift_byte_extract_count, 0)


class TestL105SyntheticMutations(unittest.TestCase):
    """验证端序反转、skip(N±1) 偏移变异、有符号右移三类合成漏洞 100% 检出。"""

    def test_endianness_reversal_and_default_be_mutations(self) -> None:
        cases = [
            (
                "inline_missing_le",
                "class C { void f(byte[] b) { ByteBuffer.wrap(b).putInt(0, 1); } }",
                "missing_little_endian",
            ),
            (
                "inline_explicit_be",
                "class C { long f() { return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).getLong(); } }",
                "explicit_big_endian",
            ),
            (
                "inline_assign_int_missing_le",
                "class C { int f(byte[] b) { int x = ByteBuffer.wrap(b).getShort(0); return x; } }",
                "missing_little_endian",
            ),
            (
                "var_missing_le",
                "class C { void f(byte[] b) { ByteBuffer buf = ByteBuffer.wrap(b); buf.putFloat(0, 1f); } }",
                "missing_little_endian",
            ),
            (
                "var_explicit_be",
                "class C { double f() { var buf = ByteBuffer.allocateDirect(8).order(ByteOrder.BIG_ENDIAN); return buf.getDouble(); } }",
                "explicit_big_endian",
            ),
            (
                "var_switched_le_to_be",
                "class C { void f(byte[] b) { var buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN); buf.order(ByteOrder.BIG_ENDIAN).putChar('A'); } }",
                "explicit_big_endian",
            ),
        ]
        for label, source, expected_reason in cases:
            with self.subTest(case=label):
                report = audit_source(source, f"{label}.java")
                self.assertEqual(report.bb_numeric_be_count, 1)
                finding = report.bb_numeric_be[0]
                self.assertEqual(finding.rule_id, RULE_BB_ENDIAN)
                self.assertEqual(finding.reason, expected_reason)

    def test_padding_skip_plus_minus_one_mutations(self) -> None:
        expected_layout = {"MutatedCodec.java": [4, 8, 2]}
        mutated_plus = """
        class MutatedCodec {
          void read(Reader cursor) {
            cursor.skip(5);
            cursor.skip(9);
            cursor.skip(2 + 1);
          }
        }
        """
        mutated_minus = """
        class MutatedCodec {
          void read(Reader cursor) {
            cursor.skip(3);
            cursor.skip(7);
            cursor.skip(0x1);
          }
        }
        """
        for label, source, expected_deltas in (
            ("plus_one", mutated_plus, [1, 1, 1]),
            ("minus_one", mutated_minus, [-1, -1, -1]),
        ):
            with self.subTest(case=label):
                skips = audit_magic_skips(source, "MutatedCodec.java")
                self.assertEqual(len(skips), 3)
                for item in skips:
                    self.assertEqual(item.rule_id, RULE_MAGIC_SKIP)
                    self.assertEqual(item.alignment_tier, "unaligned")
                    self.assertFalse(item.aligned_4)
                    self.assertFalse(item.aligned_8)
                    self.assertTrue(item.requires_layout_table_check)
                drifts = check_skip_drift(skips, expected_layout)
                self.assertEqual([d.delta for d in drifts], expected_deltas)

    def test_signed_right_shift_byte_extract_mutations(self) -> None:
        cases = [
            "class C { void f(ByteArrayOutputStream s, int len) { s.write(len >> 8 & 0xFF); } }",
            "class C { void f(byte[] b, int v) { b[1] = (byte) (v >> 16 & 0xFF); } }",
            "class C { void f(byte[] b, int v) { b[2] = (byte) (v >> 24 & 0xFF); } }",
            "class C { void f(byte[] b, char c) { b[1] = (byte) (c >> '\\b' & 0xFF); } }",
            "class C { void f(byte[] b, int v) { b[0] = (byte) (v >> 8); } }",
            "class C { void f(byte[] b, int v, int i) { b[i] = (byte) (v >> 8 * i); } }",
            "class C { boolean f(int a, int b, int v) { return a<b && (v >> 8 & 0xFF) == 1; } }",
        ]
        for idx, source in enumerate(cases):
            with self.subTest(case=idx):
                report = audit_source(source, f"ShiftCase{idx}.java")
                self.assertEqual(report.signed_shift_byte_extract_count, 1)
                self.assertEqual(report.signed_shift_byte_extract[0].rule_id, RULE_SIGNED_SHIFT)


class TestL105CliOutput(unittest.TestCase):
    """验证 CLI 文本与 JSON 输出结构。"""

    def test_cli_json_and_text_output(self) -> None:
        buf = io.StringIO()
        with redirect_stdout(buf):
            rc = main([str(PROTOCOL_DIR), "--format", "json"])
        self.assertEqual(rc, 0)
        payload = json.loads(buf.getvalue())
        self.assertEqual(payload["files_scanned"], 161)
        self.assertEqual(payload["bb_numeric_be_count"], 0)
        self.assertEqual(payload["magic_skips_count"], 13)
        self.assertEqual(payload["signed_shift_byte_extract_count"], 3)

        report = audit_path(PROTOCOL_DIR)
        text = format_text_report(report)
        self.assertIn("L105-MAGIC-SKIP", text)
        self.assertIn("L105-SIGNED-SHIFT", text)
        self.assertIn("aligned_4=", text)
        self.assertIn("aligned_8=", text)


if __name__ == "__main__":
    unittest.main()
