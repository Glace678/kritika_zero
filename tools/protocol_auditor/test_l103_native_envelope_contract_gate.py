# 【模块职责】验证 l103_native_envelope_contract_gate.py 的合成缺陷召回、阴性对照零误报、现仓基线检出与复现帧正确性。
# 【上游入口与下游输出】通过 Python 标准库 unittest 驱动门禁模块，校验临时合成仓库与真实仓库审计结果及 CLI 退出码。
# 【线程模型与不变量】所有合成测试均在 TemporaryDirectory 隔离目录运行，绝不修改任何仓库存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest -v tools/protocol_auditor/test_l103_native_envelope_contract_gate.py。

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

import l103_native_envelope_contract_gate as gate  # noqa: E402


def _write_file(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


_SYNTH_FIXTURES: dict[str, str] = {
    "protocol/SafeVisibilityCodec.java": """
        package org.jfzr.protocol;
        public final class SafeVisibilityCodec {
          public static java.util.Map<Integer, Boolean> visibility(Packet packet) {
            byte[] clean = NativeRequestEnvelope.payload(packet, 13, 182);
            var wire = new NativeWireCodec.Wire(clean, null);
            wire.finish();
            return java.util.Map.of();
          }
        }
    """,
    "protocol/NativeRequestEnvelope.java": """
        package org.jfzr.protocol;
        import java.util.Arrays;
        public final class NativeRequestEnvelope {
          public static byte[] payload(Packet packet, int min, int max) {
            byte[] body = packet.body();
            return Arrays.copyOf(body, body.length - 3);
          }
        }
    """,
    "protocol/BadMagicStripCodec.java": """
        package org.jfzr.protocol;
        import java.util.Arrays;
        public final class BadMagicStripCodec {
          public static byte[] strip(byte[] body) {
            return body.length >= 3 && body[body.length - 2] == (byte) 0xaa && body[body.length - 1] == 0x55
                ? Arrays.copyOf(body, body.length - 3)
                : body;
          }
          public static void decode(byte[] body) {
            var wire = new NativeWireCodec.Wire(strip(body), null);
            wire.finish();
          }
        }
    """,
    "protocol/BadBlindStripCodec.java": """
        package org.jfzr.protocol;
        import java.util.Arrays;
        public final class BadBlindStripCodec {
          public static void request(int op, byte[] payload) {
            byte[] cut = Arrays.copyOf(payload, Math.max(0, payload.length - 3));
            NativeWireCodec.Wire wire = new NativeWireCodec.Wire(cut, null);
            wire.finish();
          }
        }
    """,
    "expansion/l015/L015SyntheticUnwiredHandler.java": """
        package org.jfzr.expansion.l015;
        import org.jfzr.protocol.NativeRequestEnvelope;
        import org.jfzr.protocol.Packet;
        public final class L015SyntheticUnwiredHandler {
          public static byte[] handle(Packet packet) {
            return NativeRequestEnvelope.payload(packet, 16, 2048);
          }
        }
    """,
    "expansion/l015/L015SyntheticWiredHandler.java": """
        package org.jfzr.expansion.l015;
        import org.jfzr.protocol.NativeRequestEnvelope;
        import org.jfzr.protocol.Packet;
        public final class L015SyntheticWiredHandler {
          public static byte[] handle(Packet packet) {
            return NativeRequestEnvelope.payload(packet, 0, 128);
          }
        }
    """,
    "feature/SyntheticRouter.java": """
        package org.jfzr.feature;
        import org.jfzr.expansion.l015.L015SyntheticWiredHandler;
        import org.jfzr.protocol.Packet;
        public final class SyntheticRouter {
          public static byte[] dispatch(Packet packet) {
            return L015SyntheticWiredHandler.handle(packet);
          }
        }
    """,
}


def _build_synthetic_repo(root: Path) -> None:
    """Create a synthetic repo with positive controls, negative controls, exempt class, and unwired expansion."""
    java_root = root / "server-source/src/main/java/org/jfzr"
    for rel, content in _SYNTH_FIXTURES.items():
        _write_file(java_root / rel, content)


class TestL103NativeEnvelopeContractGate(unittest.TestCase):
    def test_synthetic_100pct_recall_and_0pct_false_positive(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_synthetic_repo(root)
            report = gate.run_audit(root)

            summary = report["summary"]
            self.assertFalse(summary["gate_passed"])
            self.assertEqual(summary["violation_count"], 2)
            self.assertEqual(summary["rule_counts"][gate.RULE_HARDCODED_MAGIC], 1)
            self.assertEqual(summary["rule_counts"][gate.RULE_BLIND_STRIP], 1)
            self.assertEqual(summary["exempt_file_count"], 1)
            self.assertIn("org/jfzr/protocol/NativeRequestEnvelope.java", report["exempt_files"])

            by_method = {(v["class_name"], v["method"]): v["rule_id"] for v in report["violations"]}
            self.assertEqual(by_method, {
                ("BadMagicStripCodec", "strip"): gate.RULE_HARDCODED_MAGIC,
                ("BadBlindStripCodec", "request"): gate.RULE_BLIND_STRIP,
            })

            unwired_names = [u["class_name"] for u in report["unwired_expansion_handlers"]]
            self.assertEqual(unwired_names, ["L015SyntheticUnwiredHandler"])

    def test_negative_control_only_passes_gate_with_exit_zero(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            java_root = root / "server-source/src/main/java/org/jfzr/protocol"
            _write_file(
                java_root / "PlayerEquipInfoBuilder.java",
                """
                package org.jfzr.protocol;
                public final class PlayerEquipInfoBuilder {
                  public static java.util.Map<Integer, Boolean> visibility(Packet packet) {
                    if (packet.opcode() != 0x3f91) {
                      throw new IllegalArgumentException("Wrong wardrobe request");
                    }
                    byte[] body = NativeRequestEnvelope.payload(packet, 13, 182);
                    var wire = new NativeWireCodec.Wire(body, null);
                    wire.finish();
                    return java.util.Map.of();
                  }
                }
                """,
            )
            exit_code = gate.main(["--repo-root", str(root)])
            self.assertEqual(exit_code, gate.EXIT_OK)

    def test_crc16_and_reproduction_frames(self) -> None:
        dye_payload = gate.build_minimal_dye_payload(101, 102)
        dye_frame = gate.wrap_crc16_frame(gate.OP_DYE_AVATAR, dye_payload, seq=0x07)
        body = bytes.fromhex(dye_frame["body_hex"])
        raw_frame = bytes.fromhex(dye_frame["frame_hex"])

        self.assertEqual(len(body), len(dye_payload) + 3)
        self.assertFalse(dye_frame["is_legacy_aa55"])
        self.assertTrue(gate.verify_native_envelope_crc16(gate.OP_DYE_AVATAR, body))
        # Flip one bit in CRC and verify checksum fails.
        tampered = body[:-1] + bytes([body[-1] ^ 0x01])
        self.assertFalse(gate.verify_native_envelope_crc16(gate.OP_DYE_AVATAR, tampered))

        total_len, stream_hash, opcode = struct.unpack("<HHH", raw_frame[:6])
        self.assertEqual(total_len, len(raw_frame))
        self.assertEqual(stream_hash, gate.NETSTREAM_HASH)
        self.assertEqual(opcode, gate.OP_DYE_AVATAR)

        a605 = gate.build_truncated_frame(0xA605, b"\xDE\xAD")
        a605_raw = bytes.fromhex(a605["frame_hex"])
        self.assertEqual(len(a605_raw), 8)
        self.assertEqual(struct.unpack("<HHH", a605_raw[:6]), (8, gate.NETSTREAM_HASH, 0xA605))

    def test_real_repo_detects_player_equip_and_guild_codec_without_false_positives(self) -> None:
        report = gate.run_audit(REPO_ROOT)
        summary = report["summary"]

        self.assertFalse(summary["gate_passed"])
        self.assertEqual(summary["violation_count"], 2)
        self.assertIn("org/jfzr/protocol/NativeRequestEnvelope.java", report["exempt_files"])

        by_method = {(v["class_name"], v["method"]): v for v in report["violations"]}
        self.assertIn(("PlayerEquipInfoBuilder", "payload"), by_method)
        self.assertEqual(
            by_method[("PlayerEquipInfoBuilder", "payload")]["rule_id"],
            gate.RULE_HARDCODED_MAGIC,
        )
        self.assertIn(("GuildCodec", "request"), by_method)
        self.assertEqual(
            by_method[("GuildCodec", "request")]["rule_id"],
            gate.RULE_BLIND_STRIP,
        )
        # Negative control inside the same file: visibility(Packet) must not be flagged.
        self.assertNotIn(("PlayerEquipInfoBuilder", "visibility"), by_method)

        unwired_names = {u["class_name"] for u in report["unwired_expansion_handlers"]}
        self.assertIn("L015DyeAvatarEnvelopeHandler", unwired_names)

        repro = report["reproduction_frames"]
        self.assertEqual(repro["dye_avatar_0xB566"]["opcode"], 0xB566)
        self.assertFalse(repro["dye_avatar_0xB566"]["is_legacy_aa55"])
        self.assertEqual(repro["guild_truncated_0xA605"]["opcode"], 0xA605)
        self.assertEqual(repro["guild_truncated_0xA605"]["body_length"], 2)
        self.assertEqual(len(repro["guild_c2s_21_opcodes"]), 21)

    def test_cli_exit_codes_and_report_outputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            json_out = Path(tmp) / "l103_envelope_report.json"
            md_out = Path(tmp) / "l103_envelope_report.md"

            rc_gate = gate.main([
                "--repo-root", str(REPO_ROOT),
                "--json-out", str(json_out),
                "--md-out", str(md_out),
            ])
            self.assertEqual(rc_gate, gate.EXIT_VIOLATION)
            self.assertTrue(json_out.is_file())
            self.assertTrue(md_out.is_file())

            parsed = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(parsed["summary"]["violation_count"], 2)
            md_text = md_out.read_text(encoding="utf-8")
            self.assertIn("PlayerEquipInfoBuilder.payload", md_text)
            self.assertIn("GuildCodec.request", md_text)
            self.assertIn("L015DyeAvatarEnvelopeHandler", md_text)
            self.assertIn("0xB566", md_text)
            self.assertIn("0xA605", md_text)

            rc_report_only = gate.main(["--repo-root", str(REPO_ROOT), "--report-only"])
            self.assertEqual(rc_report_only, gate.EXIT_OK)


if __name__ == "__main__":
    unittest.main()
