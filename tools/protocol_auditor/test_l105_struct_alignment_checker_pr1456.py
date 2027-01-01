# 【模块职责】验证 L105 校验器对窄串字符集、wstring 长度上限与 bool8 值域三类跨编解码器契约分歧的检出能力。
# 【上游入口与下游输出】直接调用 l105_struct_alignment_checker_pr1456；覆盖真实仓库基线、合成一致样本与变异冲突样本。
# 【线程模型与不变量】所有合成样本均在 TemporaryDirectory 中隔离运行，绝不修改存量协议 Java 文件。
# 【安全修改指南】新增契约维度或规则后补充对应正反例，保持整套测试在 8 秒预算内稳定通过。
"""Automated tests for L105 cross-codec primitive contract matrix checks."""

from __future__ import annotations

import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import time
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import l105_struct_alignment_checker_pr1456 as checker

REPO_ROOT = SCRIPT_DIR.parent.parent
PROTOCOL_DIR = REPO_ROOT / "server-source/src/main/java/org/jfzr/protocol"

CONSISTENT_CODEC_A = """package org.jfzr.protocol;
import java.nio.charset.StandardCharsets;
final class CodecA {
  static String narrow(byte[] body, int len) {
    return new String(body, 0, len - 1, StandardCharsets.ISO_8859_1);
  }
  static void writeWide(String text) {
    if (text.length() <= 32766) {
      text.getBytes(StandardCharsets.UTF_16LE);
    }
  }
  static boolean readBool(PacketReader reader) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid bool");
    }
    return raw == 1;
  }
}
"""

CONSISTENT_CODEC_B = """package org.jfzr.protocol;
import java.nio.charset.StandardCharsets;
final class CodecB {
  static byte[] writeNarrowString(String text) {
    return text.getBytes(StandardCharsets.ISO_8859_1);
  }
  static String readWideString(PacketReader reader) {
    int u16 = reader.u16();
    if (u16 >= 1 && u16 <= 32767) {
      return new String(new byte[0], StandardCharsets.UTF_16LE);
    }
    throw new IllegalArgumentException("Invalid wstring");
  }
  static boolean readBool(PacketReader reader) {
    int value = reader.u8();
    if (value > 1) {
      throw new IllegalArgumentException("Invalid bool");
    }
    return value == 1;
  }
}
"""


def _write_fixture(root: Path, files: dict[str, str]) -> Path:
    for filename, content in files.items():
        (root / filename).write_text(content, encoding="utf-8")
    return root


class L105PrimitiveContractMatrixTests(unittest.TestCase):
    """Verify baseline and synthetic mutation detection for L105 primitive contracts."""

    def test_baseline_detects_primitive_contract_divergences_and_consistent_bool8(self) -> None:
        started = time.perf_counter()
        report = checker.run_audit(PROTOCOL_DIR, REPO_ROOT)
        elapsed = time.perf_counter() - started
        self.assertLessEqual(elapsed, 8.0)

        self.assertEqual(report["status"], "divergent")
        self.assertEqual(report["divergence_count"], 2)
        matrix = report["primitive_contract_matrix"]
        dims = matrix["dimensions"]

        narrow_dim = dims["narrow_string_charset"]
        self.assertEqual(narrow_dim["status"], "divergent")
        self.assertEqual(narrow_dim["distinct_values"], ["ISO_8859_1", "UTF_8"])
        narrow_hits = {(e["codec"], e["line"], e["value"]) for e in narrow_dim["entries"]}
        self.assertIn(("NativeStructuredCodec", 235, "ISO_8859_1"), narrow_hits)
        self.assertIn(("NativeStructuredCodec", 255, "ISO_8859_1"), narrow_hits)
        self.assertIn(("P12ValueFields", 215, "ISO_8859_1"), narrow_hits)
        self.assertIn(("P12ValueFields", 230, "ISO_8859_1"), narrow_hits)
        self.assertIn(("RoleOtherPlayerNativeCodec", 159, "UTF_8"), narrow_hits)
        self.assertIn(("RoleOtherPlayerNativeCodec", 172, "UTF_8"), narrow_hits)
        self.assertIn(("EncryptedStatusNativeCodec", 60, "UTF_8"), narrow_hits)

        wstring_dim = dims["wstring_length_limit"]
        self.assertEqual(wstring_dim["status"], "divergent")
        self.assertIn(32766, wstring_dim["distinct_values"])
        self.assertIn(65534, wstring_dim["distinct_values"])
        wstring_hits = {
            (e["codec"], e["line"], e["value"], e["raw_limit"]) for e in wstring_dim["entries"]
        }
        self.assertIn(("NativeScalarCodec", 68, 32766, 32766), wstring_hits)
        self.assertIn(("NativeScalarCodec", 215, 32766, 32767), wstring_hits)
        self.assertIn(("NativeWireCodec", 295, 65534, 65534), wstring_hits)
        self.assertIn(("NpcSpawnFieldRules", 36, 65534, 65534), wstring_hits)

        bool_dim = dims["bool8_value_range"]
        self.assertEqual(bool_dim["status"], "consistent")
        self.assertEqual(bool_dim["distinct_values"], ["0..1"])
        bool_hits = {(e["codec"], e["line"], e["value"]) for e in bool_dim["entries"]}
        self.assertIn(("NativeScalarCodec", 182, "0..1"), bool_hits)
        self.assertIn(("P12ValueFields", 191, "0..1"), bool_hits)
        self.assertIn(("ItemPrimitiveCollections", 143, "0..1"), bool_hits)
        self.assertIn(("NativeWireCodec", 234, "0..1"), bool_hits)

    def test_consistent_synthetic_codecs_report_zero_divergences(self) -> None:
        with TemporaryDirectory() as tmp:
            proto_dir = _write_fixture(
                Path(tmp),
                {"CodecA.java": CONSISTENT_CODEC_A, "CodecB.java": CONSISTENT_CODEC_B},
            )
            report = checker.run_audit(proto_dir, Path(tmp))
            self.assertEqual(report["status"], "consistent")
            self.assertEqual(report["divergence_count"], 0)
            dims = report["primitive_contract_matrix"]["dimensions"]
            self.assertEqual(dims["narrow_string_charset"]["distinct_values"], ["ISO_8859_1"])
            self.assertEqual(dims["wstring_length_limit"]["distinct_values"], [32766])
            self.assertEqual(dims["bool8_value_range"]["distinct_values"], ["0..1"])

    def test_synthetic_narrow_charset_mutations_detected_at_100_percent(self) -> None:
        mutants = [
            ("UTF_8", "StandardCharsets.UTF_8"),
            ("US_ASCII", "StandardCharsets.US_ASCII"),
            ("UTF_16LE", "StandardCharsets.UTF_16LE"),
        ]
        for expected_charset, java_expr in mutants:
            mutant_src = (
                "package org.jfzr.protocol;\n"
                "import java.nio.charset.StandardCharsets;\n"
                "final class MutantNarrow {\n"
                "  static byte[] narrow(String text) {\n"
                f"    return text.getBytes({java_expr});\n"
                "  }\n"
                "}\n"
            )
            delegate_src = (
                "package org.jfzr.protocol;\n"
                "final class MutantCaller {\n"
                "  static void encode(String text) {\n"
                "    MutantNarrow.narrow(text);\n"
                "  }\n"
                "}\n"
            )
            with TemporaryDirectory() as tmp:
                proto_dir = _write_fixture(
                    Path(tmp),
                    {
                        "CodecA.java": CONSISTENT_CODEC_A,
                        "MutantNarrow.java": mutant_src,
                        "MutantCaller.java": delegate_src,
                    },
                )
                report = checker.run_audit(proto_dir, Path(tmp))
                narrow_dim = report["primitive_contract_matrix"]["dimensions"]["narrow_string_charset"]
                self.assertEqual(narrow_dim["status"], "divergent")
                self.assertEqual(
                    set(narrow_dim["distinct_values"]),
                    {"ISO_8859_1", expected_charset},
                )
                delegated = [
                    e for e in narrow_dim["entries"] if e["codec"] == "MutantCaller"
                ]
                self.assertEqual(len(delegated), 1)
                self.assertEqual(delegated[0]["value"], expected_charset)
                self.assertEqual(delegated[0]["line"], 4)

    def test_synthetic_wstring_length_mutations_detected_at_100_percent(self) -> None:
        mutants = [
            (65534, "if (text.length() > 65534) { throw new IllegalArgumentException(); }"),
            (65535, "if (text.length() > 65535) { throw new IllegalArgumentException(); }"),
            (100000, "if (text.length() <= 100000) { text.getBytes(StandardCharsets.UTF_16LE); }"),
        ]
        for expected_limit, check_stmt in mutants:
            mutant_src = (
                "package org.jfzr.protocol;\n"
                "import java.nio.charset.StandardCharsets;\n"
                "final class MutantWide {\n"
                "  static void validString(String text) {\n"
                f"    {check_stmt}\n"
                "  }\n"
                "}\n"
            )
            with TemporaryDirectory() as tmp:
                proto_dir = _write_fixture(
                    Path(tmp),
                    {"CodecA.java": CONSISTENT_CODEC_A, "MutantWide.java": mutant_src},
                )
                report = checker.run_audit(proto_dir, Path(tmp))
                wstring_dim = report["primitive_contract_matrix"]["dimensions"]["wstring_length_limit"]
                self.assertEqual(wstring_dim["status"], "divergent")
                self.assertEqual(set(wstring_dim["distinct_values"]), {32766, expected_limit})
                mutant_hits = [e for e in wstring_dim["entries"] if e["codec"] == "MutantWide"]
                self.assertEqual(len(mutant_hits), 1)
                self.assertEqual(mutant_hits[0]["line"], 5)

    def test_synthetic_bool8_range_mutations_detected(self) -> None:
        permissive_wire = (
            "package org.jfzr.protocol;\n"
            "final class PermissiveWire {\n"
            "  long bool8(String key) {\n"
            "    return this.integer(key, 1, false);\n"
            "  }\n"
            "}\n"
        )
        permissive_reader = (
            "package org.jfzr.protocol;\n"
            "final class PermissiveReader {\n"
            "  static boolean readBool(PacketReader reader) {\n"
            "    return reader.u8() != 0;\n"
            "  }\n"
            "}\n"
        )
        for name, src in (("PermissiveWire.java", permissive_wire), ("PermissiveReader.java", permissive_reader)):
            with TemporaryDirectory() as tmp:
                proto_dir = _write_fixture(
                    Path(tmp),
                    {"CodecA.java": CONSISTENT_CODEC_A, name: src},
                )
                report = checker.run_audit(proto_dir, Path(tmp))
                bool_dim = report["primitive_contract_matrix"]["dimensions"]["bool8_value_range"]
                self.assertEqual(bool_dim["status"], "divergent")
                self.assertEqual(bool_dim["distinct_values"], ["0..1", "0..255"])

    def test_strict_bool8_long_literals_classified_as_strict(self) -> None:
        strict_checks = [
            "if (currentInteger != 0L && currentInteger != 1L) { throw new IllegalArgumentException(); }",
            "if (currentInteger != 1L && currentInteger != 0L) { throw new IllegalArgumentException(); }",
            "if (currentInteger > 1L) { throw new IllegalArgumentException(); }",
            "if (currentInteger >= 2L) { throw new IllegalArgumentException(); }",
            "if (currentInteger <= 1L) { return currentInteger; }",
        ]
        for idx, check_stmt in enumerate(strict_checks):
            codec_name = f"StrictLongWire{idx}"
            src = (
                "package org.jfzr.protocol;\n"
                f"final class {codec_name} {{\n"
                "  long bool8(String key) {\n"
                "    long currentInteger = this.integer(key, 1, false);\n"
                f"    {check_stmt}\n"
                "    return currentInteger;\n"
                "  }\n"
                "}\n"
            )
            with TemporaryDirectory() as tmp:
                proto_dir = _write_fixture(
                    Path(tmp),
                    {"CodecA.java": CONSISTENT_CODEC_A, f"{codec_name}.java": src},
                )
                report = checker.run_audit(proto_dir, Path(tmp))
                bool_dim = report["primitive_contract_matrix"]["dimensions"]["bool8_value_range"]
                self.assertEqual(bool_dim["status"], "consistent")
                self.assertEqual(bool_dim["distinct_values"], ["0..1"])
                hits = [e for e in bool_dim["entries"] if e["codec"] == codec_name]
                self.assertEqual(len(hits), 1)
                self.assertEqual(hits[0]["line"], 5)
                self.assertEqual(hits[0]["value"], "0..1")

    def test_cross_variable_bool8_long_literals_not_treated_as_strict(self) -> None:
        cross_var_src = (
            "package org.jfzr.protocol;\n"
            "final class CrossVarWire {\n"
            "  long bool8(String key, long other) {\n"
            "    long currentInteger = this.integer(key, 1, false);\n"
            "    if (currentInteger != 0L && other != 1L) { throw new IllegalArgumentException(); }\n"
            "    return currentInteger;\n"
            "  }\n"
            "}\n"
        )
        with TemporaryDirectory() as tmp:
            proto_dir = _write_fixture(
                Path(tmp),
                {"CodecA.java": CONSISTENT_CODEC_A, "CrossVarWire.java": cross_var_src},
            )
            report = checker.run_audit(proto_dir, Path(tmp))
            bool_dim = report["primitive_contract_matrix"]["dimensions"]["bool8_value_range"]
            self.assertEqual(bool_dim["status"], "divergent")
            self.assertEqual(bool_dim["distinct_values"], ["0..1", "0..255"])
            hits = [e for e in bool_dim["entries"] if e["codec"] == "CrossVarWire"]
            self.assertEqual(len(hits), 1)
            self.assertEqual(hits[0]["value"], "0..255")

    def test_non_narrow_utf8_and_comments_do_not_cause_false_positives(self) -> None:
        noise_codec = """package org.jfzr.protocol;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
final class NoiseCodec {
  static void loadSchema(java.io.InputStream in) {
    new InputStreamReader(in, StandardCharsets.UTF_8);
  }
  static void narrow(String text) {
    // text.getBytes(StandardCharsets.UTF_8);
    if (text.length() > 65534) {
      throw new IllegalArgumentException("narrow too long");
    }
    text.getBytes(StandardCharsets.ISO_8859_1);
  }
}
"""
        with TemporaryDirectory() as tmp:
            proto_dir = _write_fixture(
                Path(tmp),
                {"CodecA.java": CONSISTENT_CODEC_A, "NoiseCodec.java": noise_codec},
            )
            report = checker.run_audit(proto_dir, Path(tmp))
            self.assertEqual(report["status"], "consistent")
            self.assertEqual(report["divergence_count"], 0)

    def test_cli_writes_json_report_and_honors_fail_on_divergence(self) -> None:
        with TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "l105_report.json"
            exit_code = checker.main(
                [
                    "--protocol-dir",
                    str(PROTOCOL_DIR),
                    "--repo-root",
                    str(REPO_ROOT),
                    "--output",
                    str(out_path),
                    "--fail-on-divergence",
                ]
            )
            self.assertEqual(exit_code, 1)
            payload = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(payload["divergence_count"], 2)
            self.assertIn("primitive_contract_matrix", payload)


if __name__ == "__main__":
    unittest.main()
