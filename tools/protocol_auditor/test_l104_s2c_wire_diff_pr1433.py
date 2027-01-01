# 【模块职责】固化 PacketWriter 非有限浮点基线告警回归与 S2C 二进制 NaN/Inf 变异检出门禁。
# 【上游入口与下游输出】调用 l104_s2c_wire_diff_pr1433 扫描真实协议源码及合成 S2C 帧，断言零误报与 100% 变异检出。
# 【线程模型与不变量】所有合成用例使用临时目录与内存缓冲，不写入或修改仓库内任何业务代码。
# 【安全修改指南】运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_*.py" -v 验收全部门禁。

from __future__ import annotations

import contextlib
import io
import json
import math
from pathlib import Path
import struct
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import l104_s2c_wire_diff_pr1433 as auditor  # noqa: E402

BASELINE_EXPECTED_PROTOCOL_FILES = {
    "server-source/src/main/java/org/jfzr/protocol/ConditionalActorFields.java",
    "server-source/src/main/java/org/jfzr/protocol/ConditionalEffectMessages.java",
    "server-source/src/main/java/org/jfzr/protocol/GroundLootCodec.java",
    "server-source/src/main/java/org/jfzr/protocol/ItemCoreMessageFields.java",
    "server-source/src/main/java/org/jfzr/protocol/ItemPrimitiveCollections.java",
    "server-source/src/main/java/org/jfzr/protocol/ItemStatusCollections.java",
    "server-source/src/main/java/org/jfzr/protocol/LoginProtocolCodec.java",
    "server-source/src/main/java/org/jfzr/protocol/Phase9Wire.java",
    "server-source/src/main/java/org/jfzr/protocol/QuestAuxiliaryCodec.java",
    "server-source/src/main/java/org/jfzr/protocol/RoleSnapshotProjector.java",
    "server-source/src/main/java/org/jfzr/protocol/StageCombatWire.java",
    "server-source/src/main/java/org/jfzr/protocol/StageSettlementCodec.java",
}

PROTECTED_ZERO_FP_FILES = {
    "NativeWireCodec.java",
    "NativeWireFloats.java",
    "NativeScalarCodec.java",
    "P12ValueFields.java",
    "NpcSpawnWriter.java",
    "ConditionalMovementMessages.java",
    "Phase9MarketPayloads.java",
    "EventConfigSchema.java",
    "PackageUseCodec.java",
    "ReviveCodec.java",
    "InventoryFieldReader.java",
    "InventoryItemFields.java",
    "NativeItemCodec.java",
    "ActorInventoryNativeCodec.java",
    "StageLifecycleNativeCodec.java",
}


class StaticNonFiniteFloatScanTest(unittest.TestCase):
    def test_repository_baseline_findings_and_zero_protected_false_positives(self) -> None:
        report = auditor.scan_protocol_directory()
        flagged_files = {item.file for item in report.findings}
        self.assertTrue(BASELINE_EXPECTED_PROTOCOL_FILES.issubset(flagged_files))
        self.assertEqual(report.by_package["expansion"]["lines"], 15)
        self.assertGreaterEqual(report.by_package["feature"]["lines"], 7)
        self.assertEqual(report.by_package["net"]["lines"], 3)
        self.assertEqual(report.by_package["party"]["lines"], 1)
        self.assertEqual(report.by_package["protocol"]["lines"], 27)
        self.assertGreaterEqual(report.pseudo_guard_count, 3)

        flagged_basenames = {Path(f).name for f in flagged_files}
        self.assertTrue(flagged_basenames.isdisjoint(PROTECTED_ZERO_FP_FILES))

    def test_conditional_effect_messages_math_max_pseudo_guard(self) -> None:
        report = auditor.scan_protocol_directory()
        effect_hits = [
            f for f in report.findings if f.file.endswith("ConditionalEffectMessages.java")
        ]
        self.assertEqual([(f.line, f.call_count) for f in effect_hits], [(111, 1), (112, 1)])
        for hit in effect_hits:
            self.assertEqual(hit.calls[0].kind, "pseudo_guard_nan_passthrough")
            self.assertIn("Float.isFinite", hit.calls[0].suggestion)

    def test_chained_calls_and_literal_edge_cases(self) -> None:
        java_code = """
        package org.jfzr.protocol;
        class SampleCodec {
          void write(PacketWriter writer, float x, float y, float z, double d, boolean flag) {
            writer.u16(1).f32(x).f32(y).f32(z);
            writer.f32(0.0F).f32(-1.0F).f64(+2.5D).f32(1e-4f);
            writer.f32(flag ? 1.0F : 0.0F);
            writer.f32(flag ? -1.0F : 2.0F);
            writer.f32(flag ? x : 0.0F);
            writer.f32(Float.isFinite(x) ? x : 0.0F);
            writer.f64(Double.isFinite(d) ? d : 0.0);
            writer.f32(Math.min(100.0F, x));
            // writer.f32(x);
            /* writer.f64(d); */
            float readBack = reader.f32();
          }
        }
        """
        findings = auditor.scan_java_source(java_code, "SampleCodec.java")
        self.assertEqual([(f.line, f.call_count) for f in findings], [(5, 3), (9, 1), (12, 1)])
        self.assertEqual(findings[0].calls[0].kind, "unguarded_nonfinite_write")
        self.assertEqual(findings[1].calls[0].kind, "unguarded_nonfinite_write")
        self.assertEqual(findings[2].calls[0].kind, "pseudo_guard_nan_passthrough")

    def test_preceding_is_finite_block_guard_is_excluded(self) -> None:
        java_code = """
        package org.jfzr.protocol;
        class GuardedCodec {
          void write(PacketWriter writer, float val, double dmg) {
            if (!Float.isFinite(val)) {
              throw new IllegalArgumentException("bad");
            }
            writer.f32(val);
            if (Double.isFinite(dmg)) {
              writer.f64(dmg);
            }
          }
        }
        """
        findings = auditor.scan_java_source(java_code, "GuardedCodec.java")
        self.assertEqual(findings, [])

    def test_verified_finite_wrapper_exempted_and_fake_wrapper_flagged(self) -> None:
        java_code = """
        package org.jfzr.protocol;
        class WrapperCodec {
          private static float requireFiniteCoord(float v, String name) {
            if (!Float.isFinite(v)) {
              throw new IllegalArgumentException(name);
            }
            return v;
          }
          private static float clampFinite(double raw) {
            float v = (float) raw;
            return Float.isFinite(v) && v > 0f ? v : 0f;
          }
          private static float fakeClamp(float v) {
            return Math.max(0.0f, v);
          }
          private static float noopCheck(float v) {
            Float.isFinite(v);
            return v;
          }
          void write(PacketWriter writer, float x, float y, double d) {
            writer.f32(requireFiniteCoord(x, "x"));
            writer.f32(clampFinite(d));
            writer.f32(fakeClamp(x));
            writer.f32(noopCheck(x));
            writer.f32(requireFiniteCoord(x, "x") + y);
            writer.f32(Math.max(0.0F, x));
          }
        }
        """
        findings = auditor.scan_java_source(java_code, "WrapperCodec.java")
        self.assertEqual([(f.line, f.calls[0].kind) for f in findings], [
            (24, "unguarded_nonfinite_write"),
            (25, "unguarded_nonfinite_write"),
            (26, "unguarded_nonfinite_write"),
            (27, "pseudo_guard_nan_passthrough"),
        ])

    def test_cli_static_out_and_custom_protocol_dir(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "pr1433_out.json"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = auditor.main([
                    "--static",
                    "--protocol-dir", str(auditor.REPO_ROOT / "server-source/src/main/java/org/jfzr/party"),
                    "--out", str(out_path),
                ])
            self.assertEqual(rc, 0)
            payload = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(payload["static"]["by_package"]["party"]["lines"], 1)
            self.assertNotIn("protocol", payload["static"]["by_package"])


class BinaryS2cWireAuditMutationGateTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.catalog = auditor.load_s2c_catalog()

    def test_clean_finite_s2c_payloads_have_zero_violations(self) -> None:
        air_payload = auditor.encode_s2c_payload(
            26505,
            {
                "Serial": 1001,
                "Height": 12.5,
                "PeakHeight": 24.0,
                "BeginOffset": 0.25,
                "Gravities": [0.0, -9.8, 0.0],
            },
            self.catalog,
        )
        result = auditor.audit_s2c_payload(26505, air_payload, self.catalog)
        self.assertEqual(result.message, "StartAirSyncPacket")
        self.assertEqual(result.bytes_parsed, len(air_payload))
        self.assertEqual(result.violations, ())

    def test_f32_nan_and_inf_mutations_detected_with_exact_offsets(self) -> None:
        # StartAirSyncPacket (26505): Serial(4) + Height(4) + PeakHeight(4) + BeginOffset(4) + Gravities(12)
        nan_val = struct.unpack("<f", struct.pack("<I", 0x7FC00000))[0]
        pos_inf = struct.unpack("<f", struct.pack("<I", 0x7F800000))[0]
        neg_inf = struct.unpack("<f", struct.pack("<I", 0xFF800000))[0]
        mutated = auditor.encode_s2c_payload(
            26505,
            {
                "Serial": 7,
                "Height": nan_val,
                "PeakHeight": pos_inf,
                "BeginOffset": 1.0,
                "Gravities": [0.0, neg_inf, 0.0],
            },
            self.catalog,
        )
        result = auditor.audit_s2c_payload(26505, mutated, self.catalog)
        self.assertEqual(len(result.violations), 3)

        v0, v1, v2 = result.violations
        self.assertEqual((v0.field_name, v0.byte_offset, v0.raw_bits_hex, v0.classification),
                         ("Height", 4, "0x7FC00000", "NaN"))
        self.assertEqual((v1.field_name, v1.byte_offset, v1.raw_bits_hex, v1.classification),
                         ("PeakHeight", 8, "0x7F800000", "+Inf"))
        self.assertEqual((v2.field_name, v2.byte_offset, v2.raw_bits_hex, v2.classification),
                         ("Gravities[1]", 20, "0xFF800000", "-Inf"))

    def test_wstring_preceding_f32_offset_accuracy(self) -> None:
        # DurabilityChange (2300): EquipTab(wstring) + EquipSlot(i32) + Durability(f32)
        # wstring "EQ" => 2B len(3) + 6B utf16le + null = 8B; EquipSlot => 4B; Durability at offset 12
        payload = auditor.encode_s2c_payload(
            2300,
            {"EquipTab": "EQ", "EquipSlot": 3, "Durability": float("nan")},
            self.catalog,
        )
        result = auditor.audit_s2c_payload(2300, payload, self.catalog)
        self.assertEqual(len(result.violations), 1)
        v = result.violations[0]
        self.assertEqual(v.field_name, "Durability")
        self.assertEqual(v.byte_offset, 12)
        self.assertEqual(v.classification, "NaN")

    def test_f64_nan_and_neg_inf_mutations_detected_with_exact_offsets(self) -> None:
        # StartStatusDelta (29041) contains Delta|f64|0|0
        schema = self.catalog[29041]
        clean = auditor.encode_s2c_payload(29041, {"Delta": 1.5}, self.catalog)
        clean_res = auditor.audit_s2c_payload(29041, clean, self.catalog)
        self.assertEqual(clean_res.violations, ())

        for val, expected_class in ((math.nan, "NaN"), (-math.inf, "-Inf"), (math.inf, "+Inf")):
            mutated = auditor.encode_s2c_payload(29041, {"Delta": val}, self.catalog)
            res = auditor.audit_s2c_payload(29041, mutated, self.catalog)
            self.assertEqual(len(res.violations), 1)
            v = res.violations[0]
            self.assertEqual(v.message, schema.message)
            self.assertEqual(v.field_name, "Delta")
            self.assertEqual(v.field_type, "f64")
            self.assertEqual(v.classification, expected_class)
            self.assertGreaterEqual(v.byte_offset, 0)

    def test_diff_s2c_wire_and_cli_gate_exit_codes(self) -> None:
        clean = auditor.encode_s2c_payload(
            2408, {"Serial": 9, "Position": [1.0, 2.0, 3.0], "Direction": [0.0, 1.0, 0.0]}, self.catalog
        )
        mutated = auditor.encode_s2c_payload(
            2408, {"Serial": 9, "Position": [1.0, float("-inf"), 3.0], "Direction": [0.0, 1.0, 0.0]}, self.catalog
        )
        diff = auditor.diff_s2c_wire(2408, clean, mutated, self.catalog)
        self.assertFalse(diff["byte_equal"])
        # Position[1] starts at offset 8; 2.0f (00 00 00 40) vs -Inf (00 00 80 FF) first differs at byte 10.
        self.assertEqual(diff["first_diff_offset"], 10)
        self.assertEqual(diff["expected_violations"], [])
        self.assertEqual(len(diff["actual_violations"]), 1)
        self.assertEqual(diff["actual_violations"][0]["field_name"], "Position[1]")
        self.assertEqual(diff["actual_violations"][0]["byte_offset"], 8)
        self.assertEqual(diff["actual_violations"][0]["raw_bits_hex"], "0xFF800000")

        with tempfile.TemporaryDirectory() as tmp:
            dump_file = Path(tmp) / "dump.json"
            dump_file.write_text(
                json.dumps([{"opcode": 2408, "payload_hex": mutated.hex()}]),
                encoding="utf-8",
            )
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                exit_code = auditor.main(["--dump", str(dump_file), "--fail-on-findings", "--json"])
            self.assertEqual(exit_code, 1)
            parsed = json.loads(buf.getvalue())
            self.assertEqual(parsed["wire"][0]["violations"][0]["raw_bits_hex"], "0xFF800000")


if __name__ == "__main__":
    unittest.main()
