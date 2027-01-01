# 【模块职责】验证 L105 浮点非有限透传与先写后验静态审计规则的基线检出与合成变异覆盖。
# 【上游入口与下游输出】直接调用 l105_struct_alignment_checker_pr1453 与 l105_float_hazard_audit 执行断言。
# 【线程模型与不变量】所有合成样本均在临时目录生成并自动清理，严禁修改仓库内任何存量 Java 文件。
# 【安全修改指南】运行 pytest tools/protocol_auditor/test_l105_struct_alignment_checker_pr1453.py -v 验证全部用例。

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l105_float_hazard_audit import (
    RISK_UNVALIDATED,
    RISK_WRITE_BEFORE_CHECK,
    audit_java_source,
)
from l105_struct_alignment_checker_pr1453 import main, run_l105_audit

EXPECTED_WRITE_BEFORE_SITES = {
    ("server-source/src/main/java/org/jfzr/protocol/NativeWireFloats.java", 24, 27),
    ("server-source/src/main/java/org/jfzr/protocol/NativeWireFloats.java", 49, 52),
    (
        "server-source/src/main/java/org/jfzr/protocol/EncryptedStatusNativeCodec.java",
        91,
        94,
    ),
}

EXPECTED_SAFE_BASELINE_FILES = (
    "NativeScalarCodec.java",
    "NpcSpawnReader.java",
    "PromotionTrialSync.java",
    "LootPositionCodec.java",
    "Phase9Wire.java",
    "InventoryCapacitySync.java",
)


SAFE_FLOAT_CONTROLS_JAVA = '''
package org.jfzr.protocol.synthetic;

final class SafeFloatControls {
  // Float.floatToRawIntBits(fakeCommentValue);
  /* Double.doubleToRawLongBits(fakeBlockCommentValue); */
  private static final String DOC = "Float.intBitsToFloat(0)";
  private static final String BLOCK = """
      Double.longBitsToDouble(0L)
      """;

  static float safeReadF32(int bits) {
    float value = Float.intBitsToFloat(bits);
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException();
    }
    return value;
  }

  static float safeInlineRead(int bits) {
    if (!Float.isFinite(Float.intBitsToFloat(bits))) {
      throw new IllegalArgumentException();
    }
    return 0.0f;
  }

  static int safeWriteBeforeRule(float value) {
    NpcSpawnFieldRules.finite(value);
    return Float.floatToRawIntBits(value);
  }

  static long safeWriteF64(double value) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException();
    }
    return Double.doubleToRawLongBits(value);
  }

  static float safeWrappedReadF32(int bits) {
    return guardF32(Float.intBitsToFloat(bits));
  }

  static double safeWrappedReadF64(long bits) {
    return guardF64(Double.longBitsToDouble(bits));
  }

  private static float guardF32(float value) {
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException();
    }
    return value;
  }

  private static double guardF64(double value) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException();
    }
    return value;
  }
}
'''


class L105FloatHazardBaselineTests(unittest.TestCase):
    """验证真实 org/jfzr/protocol 基线的 100% 检出与 0% 误报。"""

    def test_protocol_baseline_counts_and_zero_false_positives(self) -> None:
        report = run_l105_audit()
        hazards = report["float_hazards"]
        findings = hazards["findings"]

        self.assertEqual(report["checker"], "L105")
        self.assertEqual(
            hazards["protected_float_count"]
            + hazards["unprotected_float_count"]
            + hazards["write_before_validate_count"],
            hazards["total_float_bit_calls"],
        )
        self.assertEqual(report["unprotected_float_count"], hazards["unprotected_float_count"])
        self.assertEqual(
            report["write_before_validate_count"], hazards["write_before_validate_count"]
        )
        self.assertGreater(report["unprotected_float_count"], 0)
        self.assertEqual(report["write_before_validate_count"], 3)
        self.assertGreater(hazards["protected_float_count"], 0)

        write_before = {
            (item["file"], item["line"], item["validation_line"])
            for item in findings
            if item["risk_type"] == RISK_WRITE_BEFORE_CHECK
        }
        self.assertEqual(write_before, EXPECTED_WRITE_BEFORE_SITES)

        unvalidated_files = {
            Path(item["file"]).name
            for item in findings
            if item["risk_type"] == RISK_UNVALIDATED
        }
        self.assertGreater(len(unvalidated_files), 0)
        self.assertIn("PacketWriter.java", unvalidated_files)
        self.assertIn("P12ValueFields.java", unvalidated_files)
        self.assertIn("NpcSpawnWriter.java", unvalidated_files)
        self.assertIn("StatusBundleCodec.java", unvalidated_files)

        flagged_names = {Path(item["file"]).name for item in findings}
        for safe_name in EXPECTED_SAFE_BASELINE_FILES:
            self.assertNotIn(safe_name, flagged_names)


class L105FloatHazardSyntheticTests(unittest.TestCase):
    """验证 NaN/Inf 透传、非规范化 RawBits 与写前未验三类合成变异 100% 检出及正例 0 误报。"""

    def test_nan_inf_passthrough_mutations_detected(self) -> None:
        java_source = """
package org.jfzr.protocol.synthetic;

final class PassthroughMutations {
  static float readUncheckedF32(int bits) {
    return Float.intBitsToFloat(bits);
  }

  static double readUncheckedF64(long bits) {
    return Double.longBitsToDouble(bits);
  }

  static int writeUncheckedF32(float value) {
    return Float.floatToIntBits(value);
  }

  static long writeUncheckedF64(double value) {
    return Double.doubleToLongBits(value);
  }

  static double wrongPrecisionCheck(long bits, float other) {
    double value = Double.longBitsToDouble(bits);
    if (!Float.isFinite(other)) {
      throw new IllegalArgumentException();
    }
    return value;
  }
}
"""
        result = audit_java_source(java_source, "PassthroughMutations.java")
        findings = result["findings"]
        self.assertEqual(result["total_calls"], 5)
        self.assertEqual(result["protected_count"], 0)
        self.assertEqual(len(findings), 5)
        for item in findings:
            self.assertEqual(item["risk_type"], RISK_UNVALIDATED)

    def test_raw_bits_denormal_mutations_detected(self) -> None:
        java_source = """
package org.jfzr.protocol.synthetic;

final class RawBitsMutations {
  static int rawF32(float value) {
    return Float.floatToRawIntBits(value);
  }

  static long rawF64(double value) {
    return Double.doubleToRawLongBits(value);
  }
}
"""
        result = audit_java_source(java_source, "RawBitsMutations.java")
        findings = result["findings"]
        self.assertEqual(len(findings), 2)
        apis = [item["api"] for item in findings]
        self.assertEqual(apis, ["Float.floatToRawIntBits", "Double.doubleToRawLongBits"])
        for item in findings:
            self.assertEqual(item["risk_type"], RISK_UNVALIDATED)

    def test_write_before_finite_check_mutations_detected(self) -> None:
        java_source = """
package org.jfzr.protocol.synthetic;

final class WriteBeforeCheckMutations {
  static void badF32(byte[] out, float value) {
    int bits = Float.floatToRawIntBits(value);
    out[0] = (byte) bits;
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException("bad f32");
    }
  }

  static void badF64(byte[] out, double value) {
    long bits = Double.doubleToRawLongBits(value);
    out[0] = (byte) bits;
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException("bad f64");
    }
  }

  static void badRuleF32(byte[] out, float value) {
    int bits = Float.floatToIntBits(value);
    out[0] = (byte) bits;
    NpcSpawnFieldRules.finite(value);
  }
}
"""
        result = audit_java_source(java_source, "WriteBeforeCheckMutations.java")
        findings = result["findings"]
        self.assertEqual(len(findings), 3)
        for item in findings:
            self.assertEqual(item["risk_type"], RISK_WRITE_BEFORE_CHECK)
            self.assertGreater(item["validation_line"], item["line"])

    def test_safe_controls_and_comments_have_zero_false_positives(self) -> None:
        result = audit_java_source(SAFE_FLOAT_CONTROLS_JAVA, "SafeFloatControls.java")
        self.assertEqual(result["total_calls"], 6)
        self.assertEqual(result["protected_count"], 6)
        self.assertEqual(result["findings"], [])

    def test_cli_writes_json_report_and_honors_fail_flag(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            tmp_root = Path(tmp_dir)
            bad_file = tmp_root / "BadCodec.java"
            bad_file.write_text(
                "class BadCodec { int f(float v) { return Float.floatToRawIntBits(v); } }\n",
                encoding="utf-8",
            )
            report_path = tmp_root / "report.json"

            code_fail = main(
                [
                    "--root",
                    str(tmp_root),
                    "--output",
                    str(report_path),
                    "--fail-on-hazards",
                ]
            )
            self.assertEqual(code_fail, 1)
            payload = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertEqual(payload["unprotected_float_count"], 1)
            self.assertEqual(payload["write_before_validate_count"], 0)
            self.assertEqual(len(payload["float_hazards"]["findings"]), 1)

            bad_file.write_text(
                "class BadCodec {\n"
                "  int f(float v) {\n"
                "    if (!Float.isFinite(v)) { throw new IllegalArgumentException(); }\n"
                "    return Float.floatToRawIntBits(v);\n"
                "  }\n"
                "}\n",
                encoding="utf-8",
            )
            code_ok = main(
                [
                    "--root",
                    str(tmp_root),
                    "--output",
                    str(report_path),
                    "--fail-on-hazards",
                ]
            )
            self.assertEqual(code_ok, 0)


if __name__ == "__main__":
    unittest.main()
