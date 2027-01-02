# 【模块职责】验证 L103 UTF-16LE 偏移错位专项静态审计门禁的三类规则召回率、零误报、复现载荷与基线增量阻断。
# 【上游入口与下游输出】调用 l103_wstring_offset_desync_gate.py 扫描合成样本与真实仓库，校验 JSON/Markdown 与退出码契约。
# 【线程模型与不变量】纯 Python 标准库 unittest，合成用例全部隔离于 TemporaryDirectory，不触碰任何存量 Java 文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest -v tools/protocol_auditor/test_l103_wstring_offset_desync_gate.py。

from __future__ import annotations

import json
import struct
import sys
import tempfile
import unittest
from pathlib import Path

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_wstring_offset_desync_gate as gate  # noqa: E402


def _write_java(root: Path, rel_path: str, content: str) -> None:
    target = root / "server-source" / "src" / "main" / "java" / "org" / "jfzr" / rel_path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding="utf-8")


def _build_synthetic_repo(root: Path) -> None:
    # --- Positive samples (must all be detected) ---
    _write_java(
        root,
        "protocol/SynthPlayerCodec.java",
        """package org.jfzr.protocol;
import java.nio.charset.StandardCharsets;
public final class SynthPlayerCodec {
  public static String readLeadingBad(byte[] payload) {
    int units = (payload[0] & 255) | ((payload[1] & 255) << 8);
    String value = new String(payload, 2, units * 2, StandardCharsets.UTF_16LE).replace("\\u0000", "");
    return value.isEmpty() ? null : value;
  }
  public static int nameSpan(String name) {
    return 2 + (name == null ? 0 : (name.length() + 1) * 2);
  }
}
""",
    )
    _write_java(
        root,
        "handler/SynthRoleCodec.java",
        """package org.jfzr.handler;
import java.nio.charset.StandardCharsets;
final class SynthRoleCodec {
  static String readFirstBad(byte[] payload) {
    int count = (payload[0] & 255) | ((payload[1] & 255) << 8);
    return new String(payload, 2, count * 2, StandardCharsets.UTF_16LE).replace("\\u0000", "");
  }
  static String decodeVarBad(byte[] raw) {
    String text = new String(raw, StandardCharsets.UTF_16LE);
    return text.replace("\\u0000", "");
  }
}
""",
    )
    _write_java(
        root,
        "handler/SynthGateCodec.java",
        """package org.jfzr.handler;
import java.nio.charset.StandardCharsets;
final class SynthGateCodec {
  static String trimRawBad(byte[] raw) {
    if (raw[raw.length - 1] != 0) {
      return "";
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }
  static String scanGateBad(byte[] payload) {
    for (int offset = 0; offset + 2 <= payload.length; offset++) {
      int units = (payload[offset] & 255) | ((payload[offset + 1] & 255) << 8);
      int start = offset + 2;
      if (units > 1 && units * 2 <= payload.length - start) {
        return new String(payload, start, (units - 1) * 2, StandardCharsets.UTF_16LE);
      }
    }
    return "";
  }
}
""",
    )

    # --- Negative controls (must produce 0 false positives) ---
    _write_java(
        root,
        "protocol/P12ValueFieldsControl.java",
        """package org.jfzr.protocol;
import java.nio.charset.StandardCharsets;
final class P12ValueFieldsControl {
  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    String decoded = new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
    if (decoded.indexOf('\\0') >= 0) {
      throw new IllegalArgumentException("Embedded wide string NUL");
    }
    return decoded;
  }
}
""",
    )
    _write_java(
        root,
        "protocol/NativeWireControl.java",
        """package org.jfzr.protocol;
import java.nio.charset.StandardCharsets;
public final class NativeWireControl {
  static final class Wire {
    byte[] body;
    int pos;
    String string(int currentRaw) {
      int currentPos = this.pos + currentRaw * 2;
      if (this.body[currentPos - 2] != 0 || this.body[currentPos - 1] != 0) {
        throw new IllegalArgumentException("Unterminated wire string");
      }
      return new String(this.body, this.pos, (currentRaw - 1) * 2, StandardCharsets.UTF_16LE);
    }
  }
}
""",
    )
    _write_java(
        root,
        "protocol/SafeControls.java",
        """package org.jfzr.protocol;
import java.nio.charset.StandardCharsets;
final class SafeControls {
  // new String(payload, 2, (units - 1) * 2, StandardCharsets.UTF_16LE).replace("\\u0000", "")
  /* for (int offset = 0; offset + 2 <= payload.length; offset++) {
       int u = (payload[offset] & 255) | ((payload[offset + 1] & 255) << 8);
       new String(payload, offset + 2, u * 2, StandardCharsets.UTF_16LE);
     } */
  static String readByNulPos(byte[] body, int offset, int codeUnits) {
    int nulPos = offset + 2 + codeUnits * 2 - 2;
    if (body[nulPos] != 0 || body[nulPos + 1] != 0) {
      throw new IllegalArgumentException("Unterminated");
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
  static String readByU16Term(byte[] body, int offset, int codeUnits) {
    int termOffset = offset + 2 + (codeUnits - 1) * 2;
    if (readU16(body, termOffset) != 0) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
  static String readUtf16BomFile(byte[] allBytes) {
    return new String(allBytes, 2, allBytes.length - 2, StandardCharsets.UTF_16LE);
  }
  static String escapeForLog(String value) {
    return value.replace("\\u0000", "\\\\0");
  }
  static int sumLoop(int[] frames) {
    int total = 0;
    for (int offset = 0; offset < frames.length; offset++) {
      total += frames[offset];
    }
    return total;
  }
  static int readU16(byte[] b, int o) {
    return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
  }
}
""",
    )


class TestL103WStringOffsetDesyncGate(unittest.TestCase):
    def test_synthetic_100pct_recall_and_zero_false_positives(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_synthetic_repo(root)
            report = gate.run_audit(root)

            expected = {
                ("SynthPlayerCodec", "readLeadingBad", gate.RULE_REPLACE_NUL_DESYNC),
                ("SynthRoleCodec", "readFirstBad", gate.RULE_REPLACE_NUL_DESYNC),
                ("SynthRoleCodec", "decodeVarBad", gate.RULE_REPLACE_NUL_DESYNC),
                ("SynthGateCodec", "trimRawBad", gate.RULE_UNVERIFIED_TAIL_TRIM),
                ("SynthGateCodec", "scanGateBad", gate.RULE_UNVERIFIED_TAIL_TRIM),
                ("SynthGateCodec", "scanGateBad", gate.RULE_HEURISTIC_BRUTE_SCAN),
            }
            detected = {
                (f["class_name"], f["method_name"], f["rule_id"]) for f in report["findings"]
            }

            recall = len(expected & detected) / len(expected)
            false_positives = detected - expected
            self.assertEqual(recall, 1.0)
            self.assertEqual(false_positives, set())

            linked_hits = [
                f for f in report["findings"] if f["method_name"] == "readLeadingBad"
            ]
            self.assertEqual(len(linked_hits), 1)
            self.assertTrue(linked_hits[0]["offset_desync_linked"])
            self.assertEqual(linked_hits[0]["severity"], "CRITICAL")

    def test_real_repo_hits_target_methods_without_line_numbers_and_excludes_compliant(self) -> None:
        report = gate.run_audit(REPO_ROOT)
        hits = {(f["class_name"], f["method_name"], f["rule_id"]) for f in report["findings"]}

        self.assertIn(
            ("PlayerManagement", "readLeadingWString", gate.RULE_REPLACE_NUL_DESYNC), hits
        )
        self.assertIn(("RoleSelection", "firstWString", gate.RULE_REPLACE_NUL_DESYNC), hits)
        self.assertIn(
            ("StageSectorRouter", "readGateName", gate.RULE_UNVERIFIED_TAIL_TRIM), hits
        )
        self.assertIn(
            ("StageSectorRouter", "readGateName", gate.RULE_HEURISTIC_BRUTE_SCAN), hits
        )

        pm_findings = [
            f
            for f in report["findings"]
            if f["class_name"] == "PlayerManagement" and f["method_name"] == "readLeadingWString"
        ]
        self.assertEqual(len(pm_findings), 1)
        self.assertTrue(pm_findings[0]["offset_desync_linked"])
        self.assertEqual(pm_findings[0]["severity"], "CRITICAL")

        reported_classes = {f["class_name"] for f in report["findings"]}
        self.assertNotIn("P12ValueFields", reported_classes)
        self.assertNotIn("NativeWireCodec", reported_classes)
        self.assertNotIn("NativeWireCodec.Wire", reported_classes)

    def test_reproducible_payloads_match_wire_headers_and_bug_mechanics(self) -> None:
        payloads = {p["id"]: p for p in gate.generate_reproducible_payloads()}
        self.assertEqual(
            set(payloads.keys()),
            {
                "PAYLOAD_0xCC17_EMBEDDED_NUL_DESYNC",
                "PAYLOAD_0x8CAF_MISSING_NUL",
                "PAYLOAD_0x65D5_UNVERIFIED_TAIL_TRIM",
                "PAYLOAD_0x65D5_PREFIX_SMUGGLING",
            },
        )

        # Verify wire frame header structure for every payload
        for item in payloads.values():
            wire = item["wire"]
            body = bytes.fromhex(wire["body_hex"])
            frame = bytes.fromhex(wire["frame_hex"])
            self.assertEqual(len(body), wire["body_length"])
            self.assertEqual(len(frame), wire["frame_length"])
            total_len, stream_hash, opcode = struct.unpack_from("<HHH", frame, 0)
            self.assertEqual(total_len, 6 + len(body))
            self.assertEqual(stream_hash, gate.NETSTREAM_HASH)
            self.assertEqual(opcode, wire["opcode"])
            self.assertEqual(frame[6:], body)

        # 0xCC17: embedded NUL produces 2-byte nameSpan shift
        cc17_body = bytes.fromhex(payloads["PAYLOAD_0xCC17_EMBEDDED_NUL_DESYNC"]["wire"]["body_hex"])
        units = struct.unpack_from("<H", cc17_body, 0)[0]
        cleaned = cc17_body[2 : 2 + units * 2].decode("utf-16-le").replace("\u0000", "")
        actual_span = 2 + units * 2
        computed_span = 2 + (len(cleaned) + 1) * 2
        self.assertEqual(cleaned, "ABC")
        self.assertEqual(computed_span - actual_span, -2)

        # 0x8CAF: missing trailing NUL terminator
        caf_body = bytes.fromhex(payloads["PAYLOAD_0x8CAF_MISSING_NUL"]["wire"]["body_hex"])
        caf_units = struct.unpack_from("<H", caf_body, 0)[0]
        caf_raw = caf_body[2 : 2 + caf_units * 2]
        self.assertNotEqual(caf_raw[-2:], b"\x00\x00")
        self.assertEqual(caf_raw.decode("utf-16-le").replace("\u0000", ""), "Hero")

        # 0x65D5 trim: (units - 1) * 2 drops trailing character '1'
        d5_trim_body = bytes.fromhex(
            payloads["PAYLOAD_0x65D5_UNVERIFIED_TAIL_TRIM"]["wire"]["body_hex"]
        )
        d5_units = struct.unpack_from("<H", d5_trim_body, 0)[0]
        trimmed = d5_trim_body[2 : 2 + (d5_units - 1) * 2].decode("utf-16-le")
        self.assertEqual(trimmed, "Warp")

        # 0x65D5 smuggle: brute scan finds "WarpGateA" at offset 6
        d5_smuggle_body = bytes.fromhex(
            payloads["PAYLOAD_0x65D5_PREFIX_SMUGGLING"]["wire"]["body_hex"]
        )
        smuggled_units = struct.unpack_from("<H", d5_smuggle_body, 6)[0]
        decoded_gate = d5_smuggle_body[8 : 8 + (smuggled_units - 1) * 2].decode("utf-16-le")
        self.assertEqual(decoded_gate, "WarpGateA")

    def test_cli_reports_and_fingerprint_baseline_incremental_blocking(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_synthetic_repo(root)
            baseline_path = root / "baseline.json"
            json_out = root / "report.json"
            md_out = root / "report.md"

            # 1. Strict fail without baseline blocks with EXIT_GATE_BLOCKED
            rc_strict = gate.main(
                [
                    "--repo-root",
                    str(root),
                    "--json-out",
                    str(json_out),
                    "--md-out",
                    str(md_out),
                    "--write-baseline",
                    str(baseline_path),
                    "--fail-on-findings",
                ]
            )
            self.assertEqual(rc_strict, gate.EXIT_GATE_BLOCKED)
            self.assertTrue(json_out.exists())
            self.assertTrue(md_out.exists())
            self.assertTrue(baseline_path.exists())

            loaded_json = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(loaded_json["summary"]["total_findings"], 6)
            md_text = md_out.read_text(encoding="utf-8")
            self.assertIn("PAYLOAD_0xCC17_EMBEDDED_NUL_DESYNC", md_text)
            self.assertIn("SynthPlayerCodec.readLeadingBad", md_text)

            # 2. Re-run with baseline passes (0 new regressions)
            rc_base_ok = gate.main(
                ["--repo-root", str(root), "--baseline", str(baseline_path)]
            )
            self.assertEqual(rc_base_ok, gate.EXIT_OK)

            # 3. Inject one new offending method -> incremental baseline blocks
            _write_java(
                root,
                "handler/NewRegressionCodec.java",
                """package org.jfzr.handler;
import java.nio.charset.StandardCharsets;
final class NewRegressionCodec {
  static String decodeNewBad(byte[] raw) {
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }
}
""",
            )
            json_reg = root / "regression.json"
            rc_reg = gate.main(
                [
                    "--repo-root",
                    str(root),
                    "--baseline",
                    str(baseline_path),
                    "--json-out",
                    str(json_reg),
                ]
            )
            self.assertEqual(rc_reg, gate.EXIT_GATE_BLOCKED)
            reg_data = json.loads(json_reg.read_text(encoding="utf-8"))
            self.assertEqual(reg_data["summary"]["new_findings_count"], 1)
            self.assertEqual(
                reg_data["new_findings"][0]["method_name"], "decodeNewBad"
            )


if __name__ == "__main__":
    unittest.main()
