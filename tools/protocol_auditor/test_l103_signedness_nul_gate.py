#!/usr/bin/env python3
# 【模块职责】验证 L103 有符号位宽与 UTF-16LE NUL 契约门禁的零误报、新增违规阻断、行号漂移免疫与现仓精确命中。
# 【上下游入口与输出】调用 l103_signedness_nul_gate.py 与 l103_signedness_nul_baseline.json，输出标准库 unittest 断言结果。
# 【线程模型与不变量】临时目录隔离合成样本，绝不修改仓库存量源码；全仓扫描只读验证 c76e293b7 基线。
# 【修改后验证入口】python3 -m unittest -v tools/protocol_auditor/test_l103_signedness_nul_gate.py
"""Unit tests for L103 signedness & UTF-16LE NUL contract gate."""

from __future__ import annotations

import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_signedness_nul_gate as gate  # noqa: E402

EXPECTED_C76E293B7_KEYS = {
    ("server-source/src/main/java/org/jfzr/protocol/P12ValueFields.java", "readField", gate.DEFECT_SIGNED_EXTENSION_LOSS, "i8"),
    ("server-source/src/main/java/org/jfzr/protocol/P12ValueFields.java", "readField", gate.DEFECT_SIGNED_EXTENSION_LOSS, "i16"),
    ("server-source/src/main/java/org/jfzr/protocol/P12ValueFields.java", "readField", gate.DEFECT_SIGNED_EXTENSION_LOSS, "i32"),
    ("server-source/src/main/java/org/jfzr/pvp/PvpMatchViews.java", "readTypedField", gate.DEFECT_SIGNED_EXTENSION_LOSS, "i8"),
    ("server-source/src/main/java/org/jfzr/pvp/PvpMatchViews.java", "readTypedField", gate.DEFECT_SIGNED_EXTENSION_LOSS, "i16"),
    ("server-source/src/main/java/org/jfzr/pvp/PvpMatchViews.java", "readTypedField", gate.DEFECT_SIGNED_EXTENSION_LOSS, "i32"),
    ("server-source/src/main/java/org/jfzr/expansion/l016/WarpGatePacketParser.java", "readPrefixedUtf16", gate.DEFECT_WIDE_STRING_MISSING_NUL, "utf16le_wstring"),
    ("server-source/src/main/java/org/jfzr/handler/StageSectorRouter.java", "readPrefixedUtf16", gate.DEFECT_WIDE_STRING_MISSING_NUL, "utf16le_wstring"),
    ("server-source/src/main/java/org/jfzr/net/aoi/VillageMotionFields.java", "readWString", gate.DEFECT_WIDE_STRING_MISSING_NUL, "utf16le_wstring"),
    ("server-source/src/main/java/org/jfzr/pvp/PvpMatchViews.java", "readWstr", gate.DEFECT_WIDE_STRING_MISSING_NUL, "utf16le_wstring"),
}


SYNTHETIC_HARDENED_JAVA = """
package org.jfzr.synthetic;

import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.PacketReader;

public final class HardenedCodec {
  private static Object readField(PacketReader reader, String type) {
    return switch (type) {
      case "u8" -> reader.u8();
      case "i8" -> (byte) reader.u8();
      case "u16" -> reader.u16();
      case "i16" -> (short) reader.u16();
      case "u32" -> reader.u32();
      case "i32" -> (int) reader.u32();
      default -> throw new IllegalArgumentException(type);
    };
  }

  private static String readWideStringInline(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 2] != 0 || raw[raw.length - 1] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static String readWideStringOffsetVar(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    int nulOffset = raw.length - 2;
    if (raw[nulOffset] != 0 || raw[nulOffset + 1] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, nulOffset, StandardCharsets.UTF_16LE);
  }

  private static int validatedWideStringEnd(byte[] body, int offset) {
    int endOffset = body.length;
    if (body[endOffset - 2] != 0 || body[endOffset - 1] != 0) {
      return -1;
    }
    return endOffset;
  }

  private static String readWideStringDelegated(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    int end = validatedWideStringEnd(raw, 0);
    if (end < 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, end - 2, StandardCharsets.UTF_16LE);
  }
}
"""

SYNTHETIC_VIOLATION_JAVA = """
package org.jfzr.synthetic;

import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.PacketReader;

public final class RegressionCodec {
  private static Object readBrokenField(PacketReader reader, String type) {
    return switch (type) {
      case "u8", "i8" -> reader.u8();
      case "u16", "i16" -> reader.u16();
      case "u32", "i32" -> reader.u32();
      default -> throw new IllegalArgumentException(type);
    };
  }

  private static String readBrokenWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }
}
"""


class TestL103SignednessNulGate(unittest.TestCase):
    def test_synthetic_hardened_codec_has_zero_false_positives(self) -> None:
        findings = gate.scan_java_source(
            "server-source/src/main/java/org/jfzr/synthetic/HardenedCodec.java",
            SYNTHETIC_HARDENED_JAVA,
        )
        self.assertEqual(findings, [])

    def test_p12_wire_decoders_helper_delegation_is_recognized(self) -> None:
        p12_decoders = (
            REPO_ROOT / "server-source/src/main/java/org/jfzr/feature/P12WireDecoders.java"
        )
        clean_lines = gate.strip_comments_preserve_lines(p12_decoders.read_text(encoding="utf-8"))
        methods = gate.extract_methods(clean_lines)
        methods_by_name: dict[str, list[gate.JavaMethod]] = {}
        for method in methods:
            methods_by_name.setdefault(method.name, []).append(method)

        target = methods_by_name["tryReadWideStringAt"][0]
        self.assertTrue(gate.has_nul_terminator_check(target, methods_by_name))

    def test_synthetic_new_violations_block_gate_with_repro_probes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_root = Path(tmp)
            scan_root = tmp_root / "src"
            java_file = scan_root / "org/jfzr/synthetic/RegressionCodec.java"
            java_file.parent.mkdir(parents=True, exist_ok=True)
            java_file.write_text(SYNTHETIC_VIOLATION_JAVA, encoding="utf-8")

            baseline_path = tmp_root / "empty_baseline.json"
            baseline_path.write_text(json.dumps({"entries": []}), encoding="utf-8")

            report = gate.evaluate_gate(scan_root, baseline_path, tmp_root)
            self.assertFalse(report["passed"])
            self.assertEqual(report["signed_extension_loss_count"], 3)
            self.assertEqual(report["wide_string_missing_nul_count"], 1)
            self.assertEqual(report["new_violation_count"], 4)

            repro_by_type = {
                v["target_type"]: v["repro_hex"] for v in report["new_violations"]
            }
            self.assertEqual(
                repro_by_type,
                {
                    "i8": "FF",
                    "i16": "FF FF",
                    "i32": "FF FF FF FF",
                    "utf16le_wstring": "02 00 41 00 42 00",
                },
            )

            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                exit_code = gate.main(
                    [
                        "--repo-root",
                        str(tmp_root),
                        "--scan-root",
                        str(scan_root),
                        "--baseline",
                        str(baseline_path),
                        "--json",
                    ]
                )
            self.assertNotEqual(exit_code, 0)
            cli_report = json.loads(buf.getvalue())
            self.assertFalse(cli_report["passed"])
            self.assertEqual(cli_report["new_violation_count"], 4)

    def test_line_shift_does_not_break_method_level_baseline(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_root = Path(tmp)
            scan_root = tmp_root / "src"
            rel_path = "src/org/jfzr/synthetic/RegressionCodec.java"
            java_file = tmp_root / rel_path
            java_file.parent.mkdir(parents=True, exist_ok=True)
            shifted_source = ("\n" * 25) + SYNTHETIC_VIOLATION_JAVA
            java_file.write_text(shifted_source, encoding="utf-8")

            baseline_path = tmp_root / "baseline.json"
            baseline_payload = {
                "entries": [
                    {
                        "relative_path": rel_path,
                        "method_name": "readBrokenField",
                        "defect_class": gate.DEFECT_SIGNED_EXTENSION_LOSS,
                        "target_type": signed_type,
                    }
                    for signed_type in ("i8", "i16", "i32")
                ]
                + [
                    {
                        "relative_path": rel_path,
                        "method_name": "readBrokenWstr",
                        "defect_class": gate.DEFECT_WIDE_STRING_MISSING_NUL,
                        "target_type": "utf16le_wstring",
                    }
                ]
            }
            baseline_path.write_text(json.dumps(baseline_payload), encoding="utf-8")

            report = gate.evaluate_gate(scan_root, baseline_path, tmp_root)
            self.assertTrue(report["passed"])
            self.assertEqual(report["baseline_hit_count"], 4)
            self.assertEqual(report["new_violation_count"], 0)

    def test_full_repo_scan_matches_exact_c76e293b7_baseline(self) -> None:
        scan_root = REPO_ROOT / "server-source/src/main"
        baseline_path = AUDITOR_DIR / "l103_signedness_nul_baseline.json"
        report = gate.evaluate_gate(scan_root, baseline_path, REPO_ROOT)

        self.assertTrue(report["passed"])
        self.assertEqual(report["signed_extension_loss_count"], 6)
        self.assertEqual(report["wide_string_missing_nul_count"], 4)
        self.assertEqual(report["baseline_hit_count"], 10)
        self.assertEqual(report["new_violation_count"], 0)
        self.assertEqual(report["resolved_baseline_count"], 0)

        hit_keys = {
            (h["relative_path"], h["method_name"], h["defect_class"], h["target_type"])
            for h in report["baseline_hits"]
        }
        self.assertEqual(hit_keys, EXPECTED_C76E293B7_KEYS)
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            self.assertEqual(gate.main(["--json"]), 0)
        cli_report = json.loads(buf.getvalue())
        self.assertTrue(cli_report["passed"])
        self.assertEqual(cli_report["baseline_hit_count"], 10)


if __name__ == "__main__":
    unittest.main()
