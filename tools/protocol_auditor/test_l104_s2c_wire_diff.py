# 【模块职责】验证 S2C 审计器的 u16 截断静态扫描、905 条帧长预算与二进制变异检出率。
# 【上游入口与下游输出】直接调用 l104_s2c_wire_diff 对真实源码目录、目录表与变异帧样本执行断言。
# 【线程模型与不变量】纯内存与只读文件测试；不修改 server-source 或任何现网协议文件。
# 【安全修改指南】扩展审计规则或新增变异样本后运行 python3 -m unittest discover -s tools/protocol_auditor -v。

"""Regression and mutation tests for l104_s2c_wire_diff."""

from __future__ import annotations

from pathlib import Path
import json
import struct
import sys
import tempfile
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import l104_s2c_wire_diff as auditor


def _encode_wstring(text: str, prefix_override: int | None = None) -> bytes:
    payload = (text + "\u0000").encode("utf-16-le")
    code_units = len(payload) // 2 if prefix_override is None else prefix_override
    return struct.pack("<H", code_units & 0xFFFF) + payload


def _encode_narrow(text: str, prefix_override: int | None = None) -> bytes:
    payload = text.encode("latin-1") + b"\x00"
    byte_len = len(payload) if prefix_override is None else prefix_override
    return struct.pack("<H", byte_len & 0xFFFF) + payload


def _method_span(protocol_dir: Path, file_name: str, method_name: str) -> tuple[int, int]:
    source = (protocol_dir / file_name).read_text(encoding="utf-8")
    for name, _, start_line, end_line, _ in auditor._extract_java_methods(source):
        if name == method_name:
            return start_line, end_line
    raise AssertionError(f"Method {method_name} not found in {file_name}")


def _count_unique_catalog_opcodes(catalog_path: Path) -> int:
    opcodes: set[int] = set()
    for raw_line in catalog_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        opcodes.add(int(line.split("\t")[0]))
    return len(opcodes)


class TestStaticU16AndBudgetScan(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.protocol_dir, cls.catalog_path = auditor.default_repo_paths()
        cls.findings = auditor.run_static_audit(cls.protocol_dir)

    def test_extracts_frame_codec_65529_limit(self) -> None:
        self.assertEqual(auditor.extract_frame_body_limit(self.protocol_dir), 65529)

    def test_hits_all_four_u16_unbounded_write_sites(self) -> None:
        by_file_method = {(f.file, f.method): f for f in self.findings}
        # PacketWriter.lenPrefixedUtf8 now has an explicit 0xFFFF bounds check and must not false-positive.
        self.assertNotIn(("PacketWriter.java", "lenPrefixedUtf8"), by_file_method)

        expected_unfixed = [
            ("PacketWriter.java", "u16"),
            ("RoleTextFields.java", "wstr"),
            ("QuickSlotBuilder.java", "writeWStr"),
            ("P12ValueFields.java", "writeNarrowString"),
        ]
        for file_name, method_name in expected_unfixed:
            self.assertIn((file_name, method_name), by_file_method)
            start_line, end_line = _method_span(self.protocol_dir, file_name, method_name)
            hit_line = by_file_method[(file_name, method_name)].line
            self.assertTrue(
                start_line <= hit_line <= end_line,
                msg=f"{file_name}:{method_name} hit line {hit_line} outside [{start_line}, {end_line}]",
            )

    def test_hits_encode_fields_missing_budget_precheck(self) -> None:
        budget_alerts = [
            f for f in self.findings
            if f.kind == "missing_frame_budget_precheck"
            and f.file == "P12ValueFields.java"
            and f.method == "encodeFields"
        ]
        self.assertEqual(len(budget_alerts), 1)
        expected_start, expected_end = _method_span(self.protocol_dir, "P12ValueFields.java", "encodeFields")
        self.assertEqual(budget_alerts[0].line, expected_start)
        self.assertGreaterEqual(budget_alerts[0].end_line, expected_end)
        self.assertIn("65529", budget_alerts[0].detail)

    def test_static_scanner_distinguishes_guarded_vs_unguarded_short_writes(self) -> None:
        sample = """
        class SyntheticCodec {
          void unsafeWrite(java.io.DataOutputStream out, java.nio.ByteBuffer bb, java.util.List<String> items) throws Exception {
            out.writeShort(items.size());
            bb.putShort((short) items.size());
          }
          void safeWrite(java.io.DataOutputStream out, java.util.List<String> items) throws Exception {
            if (items.size() > 0xFFFF) {
              throw new IllegalArgumentException("too large");
            }
            out.writeShort(items.size());
          }
        }
        """
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "SyntheticCodec.java"
            path.write_text(sample, encoding="utf-8")
            hits = auditor.scan_u16_truncation(Path(tmp))
        self.assertEqual([h.method for h in hits], ["unsafeWrite", "unsafeWrite"])


class TestCatalogFrameBudget(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        _, cls.catalog_path = auditor.default_repo_paths()
        cls.schemas = auditor.load_s2c_catalog(cls.catalog_path)
        cls.budgets = {b.opcode: b for b in auditor.evaluate_catalog_budgets(cls.schemas)}

    def test_evaluates_all_905_s2c_messages(self) -> None:
        expected_opcodes = _count_unique_catalog_opcodes(self.catalog_path)
        self.assertGreaterEqual(expected_opcodes, 905)
        self.assertEqual(len(self.schemas), expected_opcodes)
        self.assertEqual(len(self.budgets), expected_opcodes)
        high_risk = [b for b in self.budgets.values() if b.high_risk]
        self.assertGreater(len(high_risk), 200)
        for report in self.budgets.values():
            self.assertEqual(report.min_frame_bytes, 6 + report.min_body_bytes)
            self.assertEqual(report.remaining_budget_bytes, 65529 - report.min_body_bytes)

    def test_budget_metrics_for_fixed_string_and_container_opcodes(self) -> None:
        fixed = self.budgets[2408]
        self.assertEqual(fixed.min_body_bytes, 28)
        self.assertFalse(fixed.high_risk)
        self.assertEqual(fixed.risk_level, "LOW")

        strings_only = self.budgets[44294]
        self.assertEqual(strings_only.min_body_bytes, 12)
        self.assertEqual(strings_only.string_count, 3)
        self.assertFalse(strings_only.unbounded_container)
        self.assertEqual(strings_only.risk_level, "MEDIUM")

        containers = self.budgets[2862]
        self.assertTrue(containers.unbounded_container)
        self.assertTrue(containers.high_risk)
        self.assertGreaterEqual(containers.container_count, 5)
        self.assertEqual(containers.risk_level, "HIGH")


class TestWireDiffAndMutations(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        _, catalog_path = auditor.default_repo_paths()
        cls.schemas = auditor.load_s2c_catalog(catalog_path)

    def test_valid_frames_pass_audit(self) -> None:
        general = self.schemas[44294]
        body = _encode_wstring("OK") + _encode_wstring("SUCCESS") + _encode_wstring("")
        result = auditor.audit_wire_frame(auditor.build_wire_frame(general.opcode, body), general)
        self.assertTrue(result.ok, msg=str(result.issues))
        self.assertEqual(result.parsed_body_offset, len(body))

        option = self.schemas[2151]
        opt_body = struct.pack("<q", 42) + _encode_narrow("preset=1") + struct.pack("<Bi", 1, 0)
        opt_result = auditor.audit_wire_frame(auditor.build_wire_frame(option.opcode, opt_body), option)
        self.assertTrue(opt_result.ok, msg=str(opt_result.issues))

    def test_utf16_dual_bounds_code_units_and_65529_byte_limit(self) -> None:
        self.assertEqual(auditor.validate_utf16_wstring_bounds(32763), [])

        byte_overflow = auditor.validate_utf16_wstring_bounds(32764)
        self.assertEqual([i.code for i in byte_overflow], ["wstring_byte_budget_overflow"])

        both_overflow = auditor.validate_utf16_wstring_bounds(65536)
        self.assertEqual(
            {i.code for i in both_overflow},
            {"wstring_code_units_u16_overflow", "wstring_byte_budget_overflow"},
        )

    def test_mutation_u16_length_wraparound_100_percent_detected(self) -> None:
        general = self.schemas[44294]
        wrapped_wstr = _encode_wstring("ABCDEF", prefix_override=2)
        body_small = wrapped_wstr + _encode_wstring("OK") + _encode_wstring("")
        res_small = auditor.audit_wire_frame(auditor.build_wire_frame(general.opcode, body_small), general)
        codes_small = {i.code for i in res_small.issues}
        self.assertFalse(res_small.ok)
        self.assertIn("u16_length_wraparound_or_unterminated", codes_small)

        option = self.schemas[2151]
        huge_ascii = "A" * 65538
        wrapped_narrow = struct.pack("<H", (len(huge_ascii) + 1) & 0xFFFF) + huge_ascii.encode("latin-1") + b"\x00"
        body_huge = struct.pack("<q", 7) + wrapped_narrow + struct.pack("<Bi", 0, 0)
        res_huge = auditor.audit_wire_frame(auditor.build_wire_frame(option.opcode, body_huge), option)
        codes_huge = {i.code for i in res_huge.issues}
        self.assertFalse(res_huge.ok)
        self.assertIn("frame_body_overflow", codes_huge)
        self.assertIn("frame_header_u16_wraparound", codes_huge)
        self.assertIn("u16_length_wraparound_or_unterminated", codes_huge)

    def test_mutation_string_width_drift_100_percent_detected(self) -> None:
        general = self.schemas[44294]
        # Write UTF-16LE byte count (12) instead of code-unit count (6) into wstring prefix.
        drifted_wstr = _encode_wstring("HELLO", prefix_override=12)
        body_w = _encode_wstring("A") + _encode_wstring("B") + drifted_wstr
        res_w = auditor.audit_wire_frame(auditor.build_wire_frame(general.opcode, body_w), general)
        self.assertFalse(res_w.ok)
        self.assertIn("string_width_drift", {i.code for i in res_w.issues})

        # Write UTF-16LE bytes into a narrow ISO-8859-1 string field.
        option = self.schemas[2151]
        utf16_payload = ("ABCD\u0000").encode("utf-16-le")
        drifted_narrow = struct.pack("<H", len(utf16_payload)) + utf16_payload
        body_n = struct.pack("<q", 1) + drifted_narrow + struct.pack("<Bi", 1, 0)
        res_n = auditor.audit_wire_frame(auditor.build_wire_frame(option.opcode, body_n), option)
        self.assertFalse(res_n.ok)
        self.assertIn("string_width_drift", {i.code for i in res_n.issues})

    def test_mutation_frame_exceeding_65529_bytes_and_truncation_detected(self) -> None:
        general = self.schemas[44294]
        # 32764 code units = 65528 bytes + 2 len = 65530 bytes > 65529 limit.
        oversized_wstr = _encode_wstring("X" * 32763)
        oversized_body = oversized_wstr + _encode_wstring("") + _encode_wstring("")
        self.assertGreater(len(oversized_body), 65529)
        oversized_frame = auditor.build_wire_frame(general.opcode, oversized_body)
        res_over = auditor.audit_wire_frame(oversized_frame, general)
        codes_over = {i.code for i in res_over.issues}
        self.assertFalse(res_over.ok)
        self.assertIn("frame_body_overflow", codes_over)
        self.assertIn("frame_header_u16_wraparound", codes_over)
        self.assertIn("wstring_byte_budget_overflow", codes_over)

        # Truncated frame: claim 20 bytes in header, provide only 10 bytes.
        valid_body = _encode_wstring("OK") + _encode_wstring("Y") + _encode_wstring("")
        truncated_frame = auditor.build_wire_frame(general.opcode, valid_body)[:-4]
        res_trunc = auditor.audit_wire_frame(truncated_frame, general)
        codes_trunc = {i.code for i in res_trunc.issues}
        self.assertFalse(res_trunc.ok)
        self.assertIn("frame_truncated", codes_trunc)
        self.assertIn("end_offset_mismatch", codes_trunc)


class TestUnifiedFacadeOrchestration(unittest.TestCase):
    def test_full_audit_cli_covers_all_five_dimensions_within_budget(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_file = Path(tmp) / "l104_unified_report.json"
            t0 = time.perf_counter()
            rc = auditor.main(["--full-audit", "--output", str(out_file), "--quiet"])
            elapsed = time.perf_counter() - t0
            self.assertEqual(rc, 0)
            self.assertLessEqual(elapsed, 12.0)

            report = json.loads(out_file.read_text(encoding="utf-8"))
            self.assertEqual(report["report_version"], "l104_s2c_unified_v1")
            expected_dims = {
                "u16_frame_budget",
                "catalog_cross_audit",
                "struct_hdr_cross_check",
                "datetime_timezone_audit",
                "nonfinite_float_audit",
            }
            self.assertEqual(set(report["dimensions"].keys()), expected_dims)
            summary = report["summary"]
            self.assertGreaterEqual(summary["catalog_opcode_count"], 905)
            self.assertEqual(summary["catalog_parse_error_count"], 0)
            self.assertEqual(summary["max_body_bytes"], 65529)
            self.assertEqual(summary["struct_hdr_conflict_count"], 1)
            self.assertEqual(summary["datetime_timezone_drift_count"], 4)
            self.assertGreaterEqual(summary["nonfinite_float_call_count"], 41)

    def test_u16_mode_backward_compatibility(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_file = Path(tmp) / "u16_report.json"
            rc = auditor.main(["--mode", "u16", "--output", str(out_file), "--quiet"])
            self.assertEqual(rc, 0)
            report = json.loads(out_file.read_text(encoding="utf-8"))
            self.assertEqual(report["max_body_bytes"], 65529)
            self.assertGreaterEqual(report["catalog_opcode_count"], 905)

    def test_dump_mode_validates_framed_s2c_packet(self) -> None:
        body = _encode_wstring("OK") + _encode_wstring("SUCCESS") + _encode_wstring("")
        frame = auditor.build_wire_frame(44294, body)
        with tempfile.TemporaryDirectory() as tmp:
            out_file = Path(tmp) / "dump_report.json"
            rc = auditor.main([
                "--mode", "dump",
                "--dump-hex", frame.hex(),
                "--framed",
                "--output", str(out_file),
                "--quiet",
            ])
            self.assertEqual(rc, 0)
            report = json.loads(out_file.read_text(encoding="utf-8"))
            self.assertTrue(report["ok"])
            self.assertEqual(report["opcode"], 44294)


if __name__ == "__main__":
    unittest.main()
