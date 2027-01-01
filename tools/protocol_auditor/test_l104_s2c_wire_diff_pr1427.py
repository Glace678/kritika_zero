# 【模块职责】独立验证 L104 S2C 线协议审计器的全量解析、三类变异 100% 检出、基线回归与性能门禁。
# 【上游入口与下游输出】通过 python3 -m unittest tools/protocol_auditor/test_l104_s2c_wire_diff_pr1427.py 执行。
# 【线程模型与不变量】所有合成文件与输出报告写入 tempfile.TemporaryDirectory，严禁污染仓库工作树。
# 【安全修改指南】增补审计规则或变异类型时同步扩展本测试并保持退出码为 0。

"""Independent unittest suite for L104 S2C wire protocol auditor."""

from __future__ import annotations

import json
from pathlib import Path
import struct
import sys
import tempfile
import time
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l104_s2c_binary_diff import (
    diff_s2c_binary,
    mutate_omit_field,
    mutate_struct_hdr,
    mutate_type_width_drift,
    synthesize_s2c_payload,
    wrap_frame,
)
from l104_s2c_catalog import (
    XmlFieldSpec,
    XmlProtocolSpec,
    hash16,
    parse_s2c_catalog,
    parse_structured_xml,
    resolve_source_roots,
)
from l104_s2c_static_audit import (
    _audit_java_file,
    audit_xml_against_catalog,
)
from l104_s2c_wire_diff_pr1427 import audit_repository, main as cli_main


class TestL104S2cWireDiff(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.resources_dir, cls.java_dir = resolve_source_roots(REPO_ROOT)
        cls.catalog = parse_s2c_catalog(cls.resources_dir / "p12_s2c_catalog.tsv")
        cls.xml_protocols = parse_structured_xml(cls.resources_dir / "native_structured_schema.xml")

    def test_full_catalog_parse_905_zero_errors(self) -> None:
        """Requirement 1: S2C catalog entries parsed with 0 errors and zero tag mismatches."""
        self.assertGreaterEqual(len(self.catalog.schemas), 905)
        self.assertEqual(len(self.catalog.parse_errors), 0)
        self.assertGreaterEqual(self.catalog.empty_count, 30)
        self.assertGreaterEqual(self.catalog.field_count, 3670)
        self.assertGreaterEqual(self.catalog.struct_hdr_count, 148)
        self.assertGreaterEqual(self.catalog.map_count, 173)
        self.assertGreaterEqual(self.catalog.array_count, 301)
        self.assertGreaterEqual(self.catalog.date_time_count, 205)
        self.assertEqual(self.catalog.tag_mismatch_count, 0)

        empty_schemas = [s for s in self.catalog.schemas.values() if s.is_empty]
        self.assertEqual(len(empty_schemas), self.catalog.empty_count)
        sample_empty = empty_schemas[0]
        self.assertTrue(diff_s2c_binary(sample_empty, b"")["ok"])
        trailing = diff_s2c_binary(sample_empty, b"\x00\x01")
        self.assertFalse(trailing["ok"])
        self.assertEqual(trailing["first_mismatch"]["reason"], "TRAILING_BYTES")

    def test_mutation_class_1_struct_hdr_mismatch_100_percent(self) -> None:
        """Requirement 4: 100% detection of struct_hdr/container/date_time tag mismatches."""
        candidates = [
            (schema, field.index)
            for schema in self.catalog.schemas.values()
            for field in schema.fields
            if field.field_type in ("struct_hdr", "map", "array", "date_time")
        ][:40]
        self.assertGreaterEqual(len(candidates), 40)
        detected = 0
        for schema, field_idx in candidates:
            clean = synthesize_s2c_payload(schema)
            self.assertTrue(diff_s2c_binary(schema, clean)["ok"])
            mutated = mutate_struct_hdr(schema, field_idx)
            result = diff_s2c_binary(schema, mutated)
            if not result["ok"] and result["first_mismatch"]["reason"] == "STRUCT_HDR_MISMATCH":
                if result["first_mismatch"]["field_index"] == field_idx:
                    detected += 1
        self.assertEqual(detected, len(candidates))

        static_proto = self.xml_protocols[15240]
        mutated_fields = tuple(
            XmlFieldSpec(f.name, f.kind, f.scalar_type, f.type_tag ^ 0x00FF, f.depth)
            if f.kind == "object"
            else f
            for f in static_proto.fields
        )
        mutated_xml = {
            15240: XmlProtocolSpec(
                static_proto.opcode, static_proto.native_class, static_proto.writer_va, 15, mutated_fields
            )
        }
        static_findings = audit_xml_against_catalog(self.catalog.schemas, mutated_xml, "synthetic.xml")
        self.assertTrue(any(f.category == "STRUCT_HDR_CONFLICT" for f in static_findings))

    def test_mutation_class_2_field_omission_100_percent(self) -> None:
        """Requirement 4: 100% detection of omitted fields across wire and static XML."""
        candidates = [s for s in self.catalog.schemas.values() if len(s.fields) >= 2][:40]
        self.assertEqual(len(candidates), 40)
        detected = 0
        for schema in candidates:
            mutated = mutate_omit_field(schema, len(schema.fields) - 1)
            result = diff_s2c_binary(schema, mutated)
            if not result["ok"]:
                detected += 1
        self.assertEqual(detected, len(candidates))

        static_proto = self.xml_protocols[15240]
        omitted_xml = {
            15240: XmlProtocolSpec(
                static_proto.opcode,
                static_proto.native_class,
                static_proto.writer_va,
                15,
                static_proto.fields[:-1],
            )
        }
        static_findings = audit_xml_against_catalog(self.catalog.schemas, omitted_xml, "synthetic.xml")
        self.assertTrue(any(f.category == "FIELD_OMISSION_OR_COUNT_DRIFT" for f in static_findings))

    def test_mutation_class_3_type_width_drift_100_percent(self) -> None:
        """Requirement 4: 100% detection of scalar type byte-width drift."""
        scalar_types = {"u32", "i32", "u64", "i64", "f32", "f64", "u16", "i16", "bool", "i8"}
        candidates = []
        for schema in self.catalog.schemas.values():
            for field in schema.fields:
                if field.field_type in scalar_types:
                    candidates.append((schema, field.index))
                    break
            if len(candidates) >= 40:
                break
        self.assertEqual(len(candidates), 40)
        detected = 0
        for schema, field_idx in candidates:
            mutated = mutate_type_width_drift(schema, field_idx)
            result = diff_s2c_binary(schema, mutated)
            if not result["ok"]:
                detected += 1
        self.assertEqual(detected, len(candidates))

        static_proto = self.xml_protocols[15433]
        drifted_fields = tuple(
            XmlFieldSpec(f.name, f.kind, "i16", f.type_tag, f.depth) if idx == 0 else f
            for idx, f in enumerate(static_proto.fields)
        )
        drifted_xml = {
            15433: XmlProtocolSpec(
                static_proto.opcode, static_proto.native_class, static_proto.writer_va, 3, drifted_fields
            )
        }
        static_findings = audit_xml_against_catalog(self.catalog.schemas, drifted_xml, "synthetic.xml")
        self.assertTrue(any(f.category == "TYPE_WIDTH_DRIFT" for f in static_findings))

    def test_baseline_33_defects_and_performance_gate(self) -> None:
        """Acceptance criteria: full org/jfzr scan hits cross-package risks and eliminates 4 FP classes within <= 12s."""
        t0 = time.perf_counter()
        report = audit_repository(REPO_ROOT)
        elapsed = time.perf_counter() - t0
        self.assertLessEqual(elapsed, 12.0)

        summary = report["summary"]
        self.assertGreaterEqual(summary["catalog_count"], 905)
        self.assertEqual(summary["parse_error_count"], 0)
        self.assertGreaterEqual(summary["total_findings"], 33)

        findings = report["findings"]
        self.assertTrue(
            any(
                f["category"] == "STRUCT_HDR_CONFLICT"
                and f["opcode"] == 58553
                and f["field_name"] == "QuickSlots"
                for f in findings
            )
        )
        self.assertTrue(
            any(
                f["category"] == "NON_FINITE_FLOAT_UNSAFE" and f["file"].endswith("PacketWriter.java")
                for f in findings
            )
        )
        self.assertTrue(
            any(
                f["category"] == "U16_LENGTH_TRUNCATION" and f["file"].endswith("PacketWriter.java")
                for f in findings
            )
            or any(
                f["category"] == "U16_LENGTH_TRUNCATION" and f["file"].endswith("CashProductCodec.java")
                for f in findings
            )
        )
        self.assertTrue(
            any(
                f["category"] == "DATETIME_TIMEZONE_DRIFT"
                and f["file"].endswith("FeatureStorageRequests.java")
                and f["line"] == 141
                for f in findings
            )
        )
        self.assertTrue(
            any(
                f["category"] == "FRAME_LEN_OVERFLOW_CONTRACT" and f["file"].endswith("FrameCodec.java")
                for f in findings
            )
        )
        self.assertFalse(
            any(
                f["file"].endswith("P12ValueFields.java") and f["line"] in (201, 216)
                for f in findings
            )
        )
        self.assertFalse(
            any(
                f["file"].endswith("P12ConditionalS2cCodec.java") and f["line"] in (53, 54)
                for f in findings
            )
        )
        self.assertFalse(
            any(
                f["file"].endswith("LobbyAccountViews.java") and f["line"] == 85
                for f in findings
            )
        )
        self.assertFalse(
            any(
                f["file"].endswith("LoginBusinessFrames.java") and f["line"] == 176
                for f in findings
            )
        )
        self.assertGreater(len(report["heatmap"]["by_category"]), 0)
        self.assertGreater(len(report["heatmap"]["by_opcode"]), 0)
        pkg_names = {entry["package"] for entry in report["heatmap"]["by_package"]}
        self.assertTrue({"protocol", "feature", "expansion"}.issubset(pkg_names))

    def test_semantic_u16_named_constant_positive_and_negative(self) -> None:
        """Requirement 3: named static final int <= 65535 guards u16 write; > 65535 still flags."""
        with tempfile.TemporaryDirectory() as tmp:
            safe_java = Path(tmp) / "SafeStringCodec.java"
            safe_java.write_text(
                "\n".join([
                    "class SafeStringCodec {",
                    "  private static final int MAX_WIRE_STRING_LENGTH = 65534;",
                    "  void write(PacketWriter writer, String text) {",
                    "    if (text.length() > MAX_WIRE_STRING_LENGTH) {",
                    "      throw new IllegalArgumentException();",
                    "    }",
                    "    byte[] raw = text.getBytes();",
                    "    writer.u16(raw.length + 1);",
                    "  }",
                    "}",
                ]),
                encoding="utf-8",
            )
            unsafe_java = Path(tmp) / "UnsafeStringCodec.java"
            unsafe_java.write_text(
                "\n".join([
                    "class UnsafeStringCodec {",
                    "  private static final int TOO_LARGE_LIMIT = 70000;",
                    "  void write(PacketWriter writer, String text) {",
                    "    if (text.length() > TOO_LARGE_LIMIT) {",
                    "      throw new IllegalArgumentException();",
                    "    }",
                    "    writer.u16(text.length() + 1);",
                    "  }",
                    "}",
                ]),
                encoding="utf-8",
            )
            safe_hits = _audit_java_file(safe_java, "org/jfzr/protocol/SafeStringCodec.java", self.catalog.schemas)
            unsafe_hits = _audit_java_file(unsafe_java, "org/jfzr/protocol/UnsafeStringCodec.java", self.catalog.schemas)
            self.assertEqual([f for f in safe_hits if f.category == "U16_LENGTH_TRUNCATION"], [])
            self.assertEqual(len([f for f in unsafe_hits if f.category == "U16_LENGTH_TRUNCATION"]), 1)

    def test_semantic_datetime_wire_context_positive_and_negative(self) -> None:
        """Requirement 4: only flag LocalDateTime.now() in microsecond wire encoding context."""
        with tempfile.TemporaryDirectory() as tmp:
            sample = Path(tmp) / "TimeCases.java"
            sample.write_text(
                "\n".join([
                    "class TimeCases {",
                    "  void nonWire(LocalDateTime expire) {",
                    "    String iso = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);",
                    "    boolean active = expire != null && expire.isAfter(LocalDateTime.now());",
                    "  }",
                    "  void wire() {",
                    "    long a = ChronoUnit.MICROS.between(EPOCH, LocalDateTime.now());",
                    "    long b = LoginProtocolCodec.appleMicroseconds(LocalDateTime.now());",
                    "    long c = RoleProtocolDefaults.micros(LocalDateTime.now());",
                    "  }",
                    "}",
                ]),
                encoding="utf-8",
            )
            hits = [
                f for f in _audit_java_file(sample, "org/jfzr/feature/TimeCases.java", self.catalog.schemas)
                if f.category == "DATETIME_TIMEZONE_DRIFT"
            ]
            self.assertEqual([f.line for f in hits], [7, 8, 9])

    def test_conditional_codec_binary_wire_routing_crosscheck(self) -> None:
        """Requirement 4: opcodes routed in P12BinaryWireCodec are exempted; unrouted opcodes still flag."""
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            cond = tmp_dir / "P12ConditionalS2cCodec.java"
            cond.write_text(
                "\n".join([
                    "public final class P12ConditionalS2cCodec {",
                    "  public static final int OP_ROUTED = 0xCC65;",
                    "  public static final int OP_ORPHAN = 0xCAFE;",
                    "  public static final Set<Integer> SUPPORTED_OPCODES = Set.of();",
                    "}",
                ]),
                encoding="utf-8",
            )
            wire = tmp_dir / "P12BinaryWireCodec.java"
            wire.write_text(
                "\n".join([
                    "public final class P12BinaryWireCodec {",
                    "  static void dispatch(int op) {",
                    "    switch (op) {",
                    "      case P12ConditionalS2cCodec.OP_ROUTED -> {}",
                    "      default -> {}",
                    "    }",
                    "  }",
                    "}",
                ]),
                encoding="utf-8",
            )
            hits = _audit_java_file(cond, "org/jfzr/protocol/P12ConditionalS2cCodec.java", self.catalog.schemas)
            self.assertEqual([f.field_name for f in hits], ["OP_ORPHAN"])

    def test_cli_output_alias_and_protocol_dir_override(self) -> None:
        """Requirement 1: CLI supports --output alias and --protocol-dir scoping."""
        with tempfile.TemporaryDirectory() as tmp:
            out_file = Path(tmp) / "pr1427_out.json"
            rc = cli_main(
                [
                    "--repo-root", str(REPO_ROOT),
                    "--protocol-dir", str(REPO_ROOT / "server-source/src/main/java/org/jfzr/feature"),
                    "--output", str(out_file),
                    "--quiet",
                ]
            )
            self.assertEqual(rc, 0)
            data = json.loads(out_file.read_text(encoding="utf-8"))
            self.assertTrue(
                any(
                    f["file"].endswith("FeatureStorageRequests.java") and f["line"] == 141
                    for f in data["findings"]
                )
            )
            self.assertFalse(any("/org/jfzr/protocol/" in f["file"] for f in data["findings"]))

    def _sample_static_info_body(self) -> bytes:
        schema = self.catalog.schemas[15240]
        return synthesize_s2c_payload(
            schema,
            {
                "AccountId": "acc01",
                "PlayerName": "Hero",
                "PlayerSerial": 42,
                "PlayerGender": "M",
                "ClassType": "WARRIOR",
                "IsDeleted": 0,
            },
        )

    def test_cli_binary_dump_hex(self) -> None:
        """Requirement 3: --dump-hex expands [offset_start, offset_end) field offset table."""
        schema = self.catalog.schemas[15240]
        body = self._sample_static_info_body()
        with tempfile.TemporaryDirectory() as tmp:
            report_hex = Path(tmp) / "report_hex.json"
            rc = cli_main(
                [
                    "--repo-root", str(REPO_ROOT),
                    "--report-out", str(report_hex),
                    "--opcode", "0x3B88",
                    "--dump-hex", body.hex(),
                    "--quiet",
                ]
            )
            self.assertEqual(rc, 0)
            bdiff = json.loads(report_hex.read_text(encoding="utf-8"))["binary_diff"]
            self.assertTrue(bdiff["ok"])
            self.assertEqual(len(bdiff["fields"]), len(schema.fields))
            self.assertEqual(bdiff["fields"][0]["offset_start"], 0)
            self.assertEqual(bdiff["fields"][-1]["offset_end"], len(body))

    def test_cli_binary_dump_bin_framed(self) -> None:
        """Requirement 3: --dump-bin --framed validates 6-byte header and u16 frame length."""
        schema = self.catalog.schemas[15240]
        body = self._sample_static_info_body()
        framed_bytes = wrap_frame(15240, body)
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            bin_path = tmp_dir / "sample_15240.bin"
            bin_path.write_bytes(framed_bytes)
            report_bin = tmp_dir / "report_bin.json"
            rc = cli_main(
                [
                    "--repo-root", str(REPO_ROOT),
                    "--report-out", str(report_bin),
                    "--dump-bin", str(bin_path),
                    "--framed",
                    "--quiet",
                ]
            )
            self.assertEqual(rc, 0)
            bdiff = json.loads(report_bin.read_text(encoding="utf-8"))["binary_diff"]
            self.assertTrue(bdiff["ok"])
            self.assertEqual(bdiff["frame_header"]["total_length"], len(framed_bytes))

        bad_frame = struct.pack("<HHH", len(framed_bytes) + 4, 0x55E0, 15240) + body
        bad_diff = diff_s2c_binary(schema, bad_frame, framed=True)
        self.assertFalse(bad_diff["ok"])
        self.assertEqual(bad_diff["first_mismatch"]["reason"], "FRAME_LENGTH_MISMATCH")


if __name__ == "__main__":
    unittest.main()
