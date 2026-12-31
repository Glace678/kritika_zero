#!/usr/bin/env python3
"""Self-test suite for L103 wire signedness, endianness, and UTF-16LE contract auditor.

Covers:
1. Full-repository scan assertions against `kritika_zero`:
   - Hits `P12ValueFields.java:L129-131` (`P1_SIGNEDNESS_MISMATCH`, 298 routes / 425 fields).
   - Hits `P12WireDecoders.java:L28-37` (`P1_WSTRING_CONTRACT_DRIFT`, >= 31 call sites).
   - Zero false positives on `NativeScalarCodec.java:L163-167` and `ByteBuffer` charset/hash sites.
2. Synthetic positive/negative matrix across all 4 defect categories:
   - Missing sign extension (`i8`/`i16`/`i32`)
   - Missing `ByteOrder.LITTLE_ENDIAN` on `ByteBuffer.wrap`/`allocate`
   - Missing UTF-16LE trailing `0x00 0x00` NUL terminator check
   - Silent empty-string `""` swallow on UTF-16LE truncation/invalid length
   Asserts 100% recall and 0% false positives.
3. CLI end-to-end JSON + Markdown report rendering and `--fail-on-findings` exit codes.
"""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[1]
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l103_c2s_wire_diff_pr1370 import main, render_markdown_report, run_wire_audit  # noqa: E402
from l103_wire_audit_rules import audit_java_source  # noqa: E402


SYNTH_SIGNEDNESS_BUG = """\
package org.example;
final class BadSignedDecoder {
  static Object decode(PacketReader reader, String type) {
    return switch (type) {
      case "u8", "i8" -> reader.u8();
      case "i16" -> reader.u16();
      case "u32", "i32" -> reader.u32();
      default -> 0;
    };
  }
}
"""

SYNTH_SIGNEDNESS_CLEAN = """\
package org.example;
final class GoodSignedDecoder {
  static Object decode(PacketReader reader, String type) {
    return switch (type) {
      case "u8" -> reader.u8();
      case "i8" -> Integer.valueOf((byte) reader.u8());
      case "u16" -> reader.u16();
      case "i16" -> Integer.valueOf((short) reader.u16());
      case "u32" -> reader.u32();
      case "i32" -> (int) reader.u32();
      default -> 0;
    };
  }
  static void encode(PacketWriter writer, String type, long val) {
    switch (type) {
      case "u8", "i8" -> writer.u8((int) val);
      case "u16", "i16" -> writer.u16((int) val);
      case "u32", "i32" -> writer.u32(val);
      default -> {}
    }
  }
}
"""

SYNTH_ENDIANNESS_BUG = """\
package org.example;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
final class BadEndianDecoder {
  static int readPacketInt(byte[] body) {
    return ByteBuffer.wrap(body).getInt();
  }
  static short readVarShort(byte[] body) {
    ByteBuffer buf = ByteBuffer.wrap(body);
    return buf.getShort();
  }
  static byte[] writeExplicitBe(long v) {
    return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array();
  }
}
"""

SYNTH_ENDIANNESS_CLEAN = """\
package org.example;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
final class GoodEndianDecoder {
  static int readPacketInt(byte[] body) {
    return ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }
  static double readMultiline(byte[] body) {
    var buf = ByteBuffer.wrap(body)
        .order(ByteOrder.LITTLE_ENDIAN);
    return buf.getDouble();
  }
  static String decodeText(byte[] raw) throws Exception {
    return StandardCharsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
  }
  static void hashLength(MessageDigest digest, int length) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(length).array());
  }
  static Charset detectBom(byte[] raw) {
    int first = ByteBuffer.wrap(raw).getInt();
    if (first == 0xfffe0000) return StandardCharsets.UTF_16LE;
    return StandardCharsets.UTF_8;
  }
}
"""

SYNTH_WSTRING_MISSING_NUL_ONLY = """\
package org.example;
import java.nio.charset.StandardCharsets;
final class MissingNulDecoder {
  static String readWide(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("bad length");
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }
}
"""

SYNTH_WSTRING_SILENT_EMPTY_ONLY = """\
package org.example;
import java.nio.charset.StandardCharsets;
final class SilentEmptyDecoder {
  static String readWide(byte[] body, int offset) {
    if (body == null || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    int end = offset + 2 + codeUnits * 2;
    if (codeUnits < 1 || end > body.length || body[end - 2] != 0 || body[end - 1] != 0) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
"""

SYNTH_WSTRING_BOTH_BUGS = """\
package org.example;
import java.nio.charset.StandardCharsets;
final class BothWstringBugsDecoder {
  static String tryReadWide(byte[] body, int offset) {
    if (body == null || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
"""

SYNTH_WSTRING_CLEAN = """\
package org.example;
import java.nio.charset.StandardCharsets;
final class GoodWstringDecoder {
  static String readWide(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }
}
"""


class TestL103WireAudit(unittest.TestCase):
    def test_full_repo_scan_hits_targets_without_false_positives(self) -> None:
        report = run_wire_audit(REPO_ROOT)
        findings = report["findings"]

        # 1. Exact hit on P12ValueFields.java:L129-131 with schema blast radius
        p12_signed = [
            f
            for f in findings
            if f["file"].endswith("P12ValueFields.java")
            and f["rule_id"] == "P1_SIGNEDNESS_MISMATCH"
        ]
        self.assertEqual([f["line"] for f in p12_signed], [129, 130, 131])
        self.assertEqual([f["repro_hex"] for f in p12_signed], ["FF", "FF FF", "FF FF FF FF"])
        for item in p12_signed:
            self.assertEqual(item["affected_routes"], 298)
            self.assertEqual(item["affected_fields"], 425)

        # 2. Exact hit on P12WireDecoders.java:L28-37 (both NUL check & silent empty)
        p12_wstring = [
            f
            for f in findings
            if f["file"].endswith("P12WireDecoders.java")
            and f["rule_id"] == "P1_WSTRING_CONTRACT_DRIFT"
        ]
        self.assertEqual(
            {f["sub_rule"] for f in p12_wstring},
            {"MISSING_NUL_TERMINATOR_CHECK", "SILENT_EMPTY_STRING_ON_ERROR"},
        )
        for item in p12_wstring:
            self.assertEqual(item["line"], 28)
            self.assertEqual(item["end_line"], 37)
            self.assertGreaterEqual(item["call_sites"], 31)

        # 3. Zero false positives on NativeScalarCodec.java:L163-167 and readWideString
        native_findings = [f for f in findings if f["file"].endswith("NativeScalarCodec.java")]
        self.assertEqual(native_findings, [])

        p12_wstring_fp = [
            f
            for f in findings
            if f["file"].endswith("P12ValueFields.java")
            and f["rule_id"] == "P1_WSTRING_CONTRACT_DRIFT"
        ]
        self.assertEqual(p12_wstring_fp, [])

        # 4. Zero false positives on ByteBuffer charset decoding and hash calculation
        endian_findings = [f for f in findings if f["rule_id"] == "P1_ENDIANNESS_MISMATCH"]
        self.assertEqual(endian_findings, [])

    def test_synthetic_signedness_100_recall_0_fp(self) -> None:
        pos = audit_java_source("BadSignedDecoder.java", SYNTH_SIGNEDNESS_BUG)
        self.assertEqual(len(pos), 3)
        self.assertTrue(all(f.rule_id == "P1_SIGNEDNESS_MISMATCH" for f in pos))
        self.assertEqual([f.repro_hex for f in pos], ["FF", "FF FF", "FF FF FF FF"])

        neg = audit_java_source("GoodSignedDecoder.java", SYNTH_SIGNEDNESS_CLEAN)
        self.assertEqual(neg, [])

    def test_synthetic_endianness_100_recall_0_fp(self) -> None:
        pos = audit_java_source("BadEndianDecoder.java", SYNTH_ENDIANNESS_BUG)
        self.assertEqual(len(pos), 3)
        self.assertTrue(all(f.rule_id == "P1_ENDIANNESS_MISMATCH" for f in pos))
        self.assertEqual(
            [f.repro_hex for f in pos],
            ["01 00 00 00", "01 00", "01 00 00 00 00 00 00 00"],
        )

        neg = audit_java_source("GoodEndianDecoder.java", SYNTH_ENDIANNESS_CLEAN)
        self.assertEqual(neg, [])

    def test_synthetic_wstring_nul_and_silent_empty_100_recall_0_fp(self) -> None:
        nul_only = audit_java_source("MissingNulDecoder.java", SYNTH_WSTRING_MISSING_NUL_ONLY)
        self.assertEqual([f.sub_rule for f in nul_only], ["MISSING_NUL_TERMINATOR_CHECK"])
        self.assertEqual(nul_only[0].repro_hex, "02 00 41 00 42 00")

        empty_only = audit_java_source("SilentEmptyDecoder.java", SYNTH_WSTRING_SILENT_EMPTY_ONLY)
        self.assertEqual([f.sub_rule for f in empty_only], ["SILENT_EMPTY_STRING_ON_ERROR"])
        self.assertEqual(empty_only[0].repro_hex, "03 00 41 00")

        both = audit_java_source("BothWstringBugsDecoder.java", SYNTH_WSTRING_BOTH_BUGS)
        self.assertEqual(
            {f.sub_rule for f in both},
            {"MISSING_NUL_TERMINATOR_CHECK", "SILENT_EMPTY_STRING_ON_ERROR"},
        )

        clean = audit_java_source("GoodWstringDecoder.java", SYNTH_WSTRING_CLEAN)
        self.assertEqual(clean, [])

    def test_cli_json_markdown_and_ci_exit_codes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            bug_file = tmp_path / "Buggy.java"
            bug_file.write_text(SYNTH_SIGNEDNESS_BUG, encoding="utf-8")
            clean_file = tmp_path / "Clean.java"
            clean_file.write_text(SYNTH_SIGNEDNESS_CLEAN, encoding="utf-8")

            json_out = tmp_path / "report.json"
            md_out = tmp_path / "report.md"

            rc_fail = main(
                [
                    "--repo-root",
                    str(tmp_path),
                    "--java-dir",
                    str(bug_file),
                    "--json-out",
                    str(json_out),
                    "--md-out",
                    str(md_out),
                    "--fail-on-findings",
                ]
            )
            self.assertEqual(rc_fail, 1)
            payload = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(payload["summary"]["total_findings"], 3)
            md_text = md_out.read_text(encoding="utf-8")
            self.assertIn("P1_SIGNEDNESS_MISMATCH", md_text)
            self.assertIn("FF FF FF FF", md_text)

            rc_pass = main(
                [
                    "--repo-root",
                    str(tmp_path),
                    "--java-dir",
                    str(clean_file),
                    "--fail-on-findings",
                ]
            )
            self.assertEqual(rc_pass, 0)
            rendered = render_markdown_report(run_wire_audit(tmp_path, java_dir=clean_file))
            self.assertIn("No wire contract violations detected.", rendered)


if __name__ == "__main__":
    unittest.main()
