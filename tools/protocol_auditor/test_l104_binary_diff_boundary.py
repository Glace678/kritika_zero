# 【模块职责】定向验证 L104 二进制对拍器非空容器边界停步、帧头 opcode 校验与 wrap_frame 溢出保护。
# 【上游入口与下游输出】通过 python3 -m unittest tools/protocol_auditor/test_l104_binary_diff_boundary.py -v 执行。
# 【线程模型与不变量】纯内存与只读目录测试，不修改 server-source 或任何现网协议文件。
# 【安全修改指南】调整容器边界停步策略或帧头校验规则后同步更新本测试套件。

"""Targeted regression tests for L104 binary/wire diff container boundary stop and guards."""

from __future__ import annotations

from pathlib import Path
import struct
import sys
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l104_s2c_binary_diff import (
    diff_s2c_binary,
    parse_frame_header,
    synthesize_s2c_payload,
    wrap_frame,
)
from l104_s2c_catalog import (
    ARRAY_TYPE_TAG,
    DATETIME_TYPE_TAG,
    MAP_TYPE_TAG,
    parse_s2c_catalog,
    resolve_source_roots,
)
import l104_s2c_wire_diff as wire_diff
from l104_s2c_wire_diff_pr1427 import format_heatmap_summary


def _pack_wstring(text: str) -> bytes:
    raw = (text + "\x00").encode("utf-16-le")
    return struct.pack("<H", len(raw) // 2) + raw


class TestL104BinaryDiffBoundaryAndGuards(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        resources_dir, _ = resolve_source_roots(REPO_ROOT)
        catalog_path = resources_dir / "p12_s2c_catalog.tsv"
        cls.catalog = parse_s2c_catalog(catalog_path)
        cls.wire_schemas = wire_diff.load_s2c_catalog(catalog_path)

    def _assert_partial_ok_both(
        self,
        opcode: int,
        body: bytes,
        expected_field: str,
        expected_count: int,
        expected_consumed: int,
    ) -> None:
        schema = self.catalog.schemas[opcode]
        wire_schema = self.wire_schemas[opcode]

        # Unframed diff_s2c_binary
        res = diff_s2c_binary(schema, body, framed=False)
        self.assertTrue(res["ok"], msg=str(res["issues"]))
        self.assertTrue(res["partial_verified"])
        self.assertEqual(res["issues"], [])
        self.assertEqual(res["consumed_bytes"], expected_consumed)
        self.assertEqual(res["unparsed_bytes"], len(body) - expected_consumed)
        self.assertEqual(res["fields"][-1]["name"], expected_field)
        self.assertEqual(res["fields"][-1]["status"], "PARTIAL_BOUNDARY")
        self.assertIsNotNone(res["stop_reason"])
        self.assertEqual(res["notes"], [res["stop_reason"]])
        self.assertIn(expected_field, res["notes"][0])
        self.assertIn(f"count={expected_count}", res["notes"][0])

        # Framed diff_s2c_binary
        framed = wrap_frame(opcode, body)
        res_framed = diff_s2c_binary(schema, framed, framed=True)
        self.assertTrue(res_framed["ok"], msg=str(res_framed["issues"]))
        self.assertTrue(res_framed["partial_verified"])
        self.assertEqual(res_framed["issues"], [])
        self.assertEqual(res_framed["unparsed_bytes"], len(body) - expected_consumed)

        # audit_wire_frame
        wire_res = wire_diff.audit_wire_frame(framed, wire_schema)
        self.assertTrue(wire_res.ok, msg=str(wire_res.issues))
        self.assertTrue(wire_res.partial_verified)
        self.assertEqual(wire_res.issues, ())
        self.assertEqual(wire_res.parsed_body_offset, expected_consumed)
        self.assertEqual(len(wire_res.notes), 1)
        self.assertIn(expected_field, wire_res.notes[0])
        self.assertIn(f"count={expected_count}", wire_res.notes[0])

    def test_non_empty_array_followed_by_datetime_0x050d(self) -> None:
        """0x050D StartStageFailed: non-empty array (1 wstring) + date_time + i32."""
        schema = self.catalog.schemas[0x050D]
        f_arr, f_dt = schema.fields[0], schema.fields[1]
        body = (
            struct.pack("<HHI", f_arr.tag16, ARRAY_TYPE_TAG, 1)
            + _pack_wstring("PlayerA")
            + struct.pack("<HHQ", f_dt.tag16, DATETIME_TYPE_TAG, 123456789)
            + struct.pack("<i", 0)
        )
        self._assert_partial_ok_both(0x050D, body, "PlayerIds", 1, expected_consumed=8)

    def test_non_empty_map_followed_by_bool_0x04b1(self) -> None:
        """0x04B1 ChangeMpResults: non-empty map (1 entry) + bool."""
        schema = self.catalog.schemas[0x04B1]
        f_map = schema.fields[0]
        body = (
            struct.pack("<HHI", f_map.tag16, MAP_TYPE_TAG, 1)
            + struct.pack("<Qi", 1001, -50)
            + struct.pack("<B", 1)
        )
        self._assert_partial_ok_both(0x04B1, body, "ChangeMpTable", 1, expected_consumed=8)

    def test_trailing_non_empty_map_0x6768(self) -> None:
        """0x6768 ReforgeDice: i32 + trailing non-empty map."""
        schema = self.catalog.schemas[0x6768]
        f_map = schema.fields[1]
        body = (
            struct.pack("<i", 0)
            + struct.pack("<HHI", f_map.tag16, MAP_TYPE_TAG, 2)
            + struct.pack("<iiii", 10, 20, 30, 40)
        )
        self._assert_partial_ok_both(0x6768, body, "ChangeEventOptionIds", 2, expected_consumed=12)

    def test_non_empty_container_zero_remaining_bytes_rejected(self) -> None:
        """Non-empty container header at EOF (0 remaining bytes) must fail as truncated."""
        schema = self.catalog.schemas[0x6768]
        wire_schema = self.wire_schemas[0x6768]
        f_map = schema.fields[1]
        truncated_body = struct.pack("<i", 0) + struct.pack("<HHI", f_map.tag16, MAP_TYPE_TAG, 1)

        res = diff_s2c_binary(schema, truncated_body, framed=False)
        self.assertFalse(res["ok"])
        self.assertFalse(res["partial_verified"])
        self.assertEqual(res["first_mismatch"]["reason"], "CONTAINER_TRUNCATED")
        self.assertEqual(res["fields"][-1]["status"], "TRUNCATED")

        framed = wrap_frame(0x6768, truncated_body)
        wire_res = wire_diff.audit_wire_frame(framed, wire_schema)
        self.assertFalse(wire_res.ok)
        self.assertFalse(wire_res.partial_verified)
        self.assertIn("field_truncated", {i.code for i in wire_res.issues})

    def test_framed_opcode_mismatch_detected(self) -> None:
        """0x0BD1 frame header wrapping 0x0B2E payload must fail with FRAME_OPCODE_MISMATCH."""
        schema = self.catalog.schemas[0x0B2E]
        body = synthesize_s2c_payload(schema)
        mismatched_frame = wrap_frame(0x0BD1, body)

        # 1-argument parse_frame_header stays backwards compatible for auto-inference
        hdr, parsed_body, err = parse_frame_header(mismatched_frame)
        self.assertIsNone(err)
        self.assertIsNotNone(hdr)
        self.assertEqual(hdr["opcode"], 0x0BD1)
        self.assertEqual(parsed_body, body)

        # diff_s2c_binary(framed=True) rejects mismatched opcode at offset 4..6
        res = diff_s2c_binary(schema, mismatched_frame, framed=True)
        self.assertFalse(res["ok"])
        self.assertEqual(res["first_mismatch"]["reason"], "FRAME_OPCODE_MISMATCH")
        self.assertEqual(res["first_mismatch"]["offset_start"], 4)
        self.assertEqual(res["first_mismatch"]["offset_end"], 6)
        self.assertEqual(res["first_mismatch"]["expected"], "0x0B2E")
        self.assertEqual(res["first_mismatch"]["actual"], "0x0BD1")

        # wire_diff also rejects opcode_mismatch
        wire_res = wire_diff.audit_wire_frame(mismatched_frame, self.wire_schemas[0x0B2E])
        self.assertFalse(wire_res.ok)
        self.assertIn("opcode_mismatch", {i.code for i in wire_res.issues})

    def test_wrap_frame_overflow_guard_and_opt_in(self) -> None:
        """wrap_frame rejects >65535 total bytes by default and wraps only with allow_overflow=True."""
        # Max valid frame: 6 + 65529 == 65535
        max_frame = wrap_frame(0x0B2E, b"\x00" * 65529)
        self.assertEqual(struct.unpack_from("<H", max_frame, 0)[0], 65535)

        # 6 + 65530 == 65536 > 65535 -> ValueError by default
        with self.assertRaises(ValueError):
            wrap_frame(0x0B2E, b"\x00" * 65530)

        # Explicit allow_overflow=True wraps to low 16 bits
        wrapped_zero = wrap_frame(0x0B2E, b"\x00" * 65530, allow_overflow=True)
        self.assertEqual(struct.unpack_from("<H", wrapped_zero, 0)[0], 0)

        wrapped_six = wrap_frame(0x0B2E, b"\x00" * 65536, allow_overflow=True)
        self.assertEqual(struct.unpack_from("<H", wrapped_six, 0)[0], 6)

    def test_empty_container_and_existing_error_codes_regression(self) -> None:
        """Empty containers still traverse all fields; existing container/trailing errors remain intact."""
        for opcode in (0x050D, 0x04B1, 0x6768):
            schema = self.catalog.schemas[opcode]
            wire_schema = self.wire_schemas[opcode]
            body = synthesize_s2c_payload(schema)

            res = diff_s2c_binary(schema, body, framed=False)
            self.assertTrue(res["ok"], msg=f"0x{opcode:04X}: {res['issues']}")
            self.assertFalse(res["partial_verified"])
            self.assertIsNone(res["stop_reason"])
            self.assertEqual(res["unparsed_bytes"], 0)
            self.assertEqual(res["notes"], [])
            self.assertEqual(len(res["fields"]), len(schema.fields))

            wire_res = wire_diff.audit_wire_frame(wrap_frame(opcode, body), wire_schema)
            self.assertTrue(wire_res.ok, msg=f"0x{opcode:04X}: {wire_res.issues}")
            self.assertFalse(wire_res.partial_verified)
            self.assertEqual(wire_res.notes, ())

        # Trailing bytes on empty-container payload still caught
        schema_6768 = self.catalog.schemas[0x6768]
        trailing_res = diff_s2c_binary(schema_6768, synthesize_s2c_payload(schema_6768) + b"\x99")
        self.assertFalse(trailing_res["ok"])
        self.assertEqual(trailing_res["first_mismatch"]["reason"], "TRAILING_BYTES")

        # container_header_mismatch & container_count_u16_overflow in wire_diff
        f_map = schema_6768.fields[1]
        bad_hdr_body = struct.pack("<i", 0) + struct.pack("<HHI", f_map.tag16, 0x1234, 1) + b"\x00\x00"
        bad_hdr_res = wire_diff.audit_wire_frame(wrap_frame(0x6768, bad_hdr_body), self.wire_schemas[0x6768])
        self.assertFalse(bad_hdr_res.ok)
        self.assertIn("container_header_mismatch", {i.code for i in bad_hdr_res.issues})

        overflow_cnt_body = struct.pack("<i", 0) + struct.pack("<HHI", f_map.tag16, MAP_TYPE_TAG, 70000) + b"\x00"
        overflow_cnt_res = wire_diff.audit_wire_frame(wrap_frame(0x6768, overflow_cnt_body), self.wire_schemas[0x6768])
        self.assertFalse(overflow_cnt_res.ok)
        self.assertIn("container_count_u16_overflow", {i.code for i in overflow_cnt_res.issues})

    def test_format_heatmap_summary_displays_partial_ok(self) -> None:
        """CLI summary shows PARTIAL_OK and unparsed byte count for partial_verified payloads."""
        schema = self.catalog.schemas[0x6768]
        f_map = schema.fields[1]
        body = struct.pack("<i", 0) + struct.pack("<HHI", f_map.tag16, MAP_TYPE_TAG, 1) + struct.pack("<ii", 1, 2)
        bdiff = diff_s2c_binary(schema, body, framed=False)
        report = {
            "summary": {
                "catalog_count": 908,
                "parse_error_count": 0,
                "field_count": 3670,
                "struct_hdr_count": 148,
                "total_findings": 0,
                "elapsed_seconds": 0.1,
            },
            "heatmap": {"by_category": []},
            "binary_diff": bdiff,
        }
        text = format_heatmap_summary(report)
        self.assertIn("PARTIAL_OK", text)
        self.assertIn("8B", text)


if __name__ == "__main__":
    unittest.main()
