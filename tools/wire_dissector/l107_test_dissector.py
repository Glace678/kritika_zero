# 【模块职责】验证方向感知 Opcode 消歧、0x73DE 容器解包、RawLzma 防炸弹解压与红蓝 Diff 报告器的全部验收项。
# 【上游入口与下游输出】独立运行 unittest，覆盖 opcodes.csv 18 组碰撞、心跳剥离、0x0867/5 帧事件配置与 1 bit 回归定位。
# 【线程模型与不变量】无外部依赖且只读仓库 opcodes.csv，所有测试夹具在内存中构造，不写盘、不污染仓库状态。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest discover -s tools/wire_dissector -p "l107_test_*.py" -v 执行全量验证。

from __future__ import annotations

import base64
import json
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import unittest

from tools.wire_dissector.l107_container_codec import (
    HASH_COMPRESSED,
    HASH_NETSTREAM,
    OP_HEARTBEAT,
    build_wire_frame,
    unpack_stream,
    unwrap_frame,
)
from tools.wire_dissector.l107_diff_reporter import (
    ANSI_BLUE,
    ANSI_RED,
    FrameInput,
    compare_sessions,
    render_ansi,
    render_json,
    render_text,
)
from tools.wire_dissector.l107_opcode_registry import OpcodeRegistry
from tools.wire_dissector.l107_raw_lzma import (
    DEFAULT_ACCOUNT_OPTION_PROPS,
    DEFAULT_MAX_DICTIONARY_BYTES,
    EVENT_CONFIG_FIELDS,
    EVENT_BUFFER_TYPE_TAG,
    EVENT_CONFIG_TYPE_TAG,
    OPCODE_ACCOUNT_OPTION,
    OPCODE_PERIOD_EVENT_INFOS,
    LzmaBombError,
    LzmaProperties,
    RawLzmaError,
    compress_raw_lzma,
    decode_account_option_0867,
    decode_event_config,
    decompress_raw_lzma,
    encode_account_option_0867,
    encode_event_config,
    opcode_hash16,
)


class TestOpcodeRegistry(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.registry = OpcodeRegistry.from_csv()

    def test_loads_all_rows_and_18_collision_groups_without_loss(self) -> None:
        self.assertEqual(self.registry.total_rows, 1614)
        self.assertEqual(self.registry.unique_opcode_count, 1596)
        groups = self.registry.collision_groups()
        self.assertEqual(len(groups), 18)
        cross = [g for g in groups if g.kind == "cross_direction"]
        same = [g for g in groups if g.kind == "same_direction"]
        self.assertEqual(len(cross), 8)
        self.assertEqual(len(same), 10)

    def test_all_8_cross_direction_collisions_disambiguated_100_percent(self) -> None:
        cross_groups = [
            g for g in self.registry.collision_groups() if g.kind == "cross_direction"
        ]
        for group in cross_groups:
            c2s_expected = [e.name for e in group.entries if e.direction == "C2S"]
            s2c_expected = [e.name for e in group.entries if e.direction == "S2C"]
            self.assertEqual(len(c2s_expected), 1)
            self.assertEqual(len(s2c_expected), 1)
            c2s_res = self.registry.resolve("C2S", group.opcode_id, port=23331)
            s2c_res = self.registry.resolve("S2C", group.opcode_id, port=23331)
            self.assertFalse(c2s_res.ambiguous)
            self.assertFalse(s2c_res.ambiguous)
            self.assertEqual(c2s_res.collision_kind, "cross_direction_resolved")
            self.assertEqual(s2c_res.collision_kind, "cross_direction_resolved")
            self.assertEqual(c2s_res.primary_name, c2s_expected[0])
            self.assertEqual(s2c_res.primary_name, s2c_expected[0])
            self.assertNotEqual(c2s_res.primary_name, s2c_res.primary_name)

    def test_all_10_same_direction_collisions_preserve_candidates_with_annotations(self) -> None:
        same_groups = [
            g for g in self.registry.collision_groups() if g.kind == "same_direction"
        ]
        for group in same_groups:
            direction = group.entries[0].direction
            res = self.registry.resolve(direction, group.opcode_id, port=23331)
            self.assertTrue(res.ambiguous)
            self.assertEqual(res.collision_kind, "same_direction_ambiguous")
            self.assertEqual(len(res.candidates), len(group.entries))
            self.assertIn("port=23331", res.annotation)
            for entry in group.entries:
                self.assertIn(entry.name, res.annotation)
            # Context hint disambiguates to the second candidate without losing full list
            second = group.entries[1]
            hint = second.name.split("::")[-1]
            hinted = self.registry.resolve(
                direction, group.opcode_id, port=23331, context_hint=hint
            )
            self.assertFalse(hinted.ambiguous)
            self.assertEqual(hinted.primary_name, second.name)
            self.assertEqual(len(hinted.candidates), len(group.entries))


class TestContainerCodec(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.registry = OpcodeRegistry.from_csv()

    def test_strips_heartbeats_and_extracts_embedded_55e0_subframes(self) -> None:
        hb = build_wire_frame(HASH_COMPRESSED, OP_HEARTBEAT, b"\x01\x02\x03\x04")
        inner1 = build_wire_frame(HASH_NETSTREAM, 0x021F, b"alpha-payload-0001")
        inner2 = build_wire_frame(HASH_NETSTREAM, 0x07D5, b"beta-payload-0002")
        container = build_wire_frame(HASH_COMPRESSED, 0x0000, hb + inner1 + inner2)
        result = unpack_stream([hb, container], registry=self.registry)
        self.assertEqual(len(result.stripped_heartbeats), 2)
        self.assertEqual(result.stripped_heartbeats[0].path, "frame#0")
        self.assertEqual(result.stripped_heartbeats[1].path, "frame#1 -> inner#0")
        self.assertEqual(len(result.business_frames), 2)
        self.assertEqual(result.business_frames[0].path, "frame#1 -> inner#1")
        self.assertEqual(result.business_frames[0].opcode_id, 0x021F)
        self.assertEqual(result.business_frames[1].path, "frame#1 -> inner#2")
        self.assertEqual(result.business_frames[1].opcode_id, 0x07D5)

    def test_recursive_73de_and_raw_scan_alignment(self) -> None:
        leaf = build_wire_frame(HASH_NETSTREAM, 0x04CE, b"nested-player-create")
        inner_container = build_wire_frame(HASH_COMPRESSED, 0x0000, leaf)
        outer_container = build_wire_frame(HASH_COMPRESSED, 0x0000, inner_container)
        res = unwrap_frame(outer_container, frame_index=3, registry=self.registry)
        self.assertEqual(len(res.business_frames), 1)
        self.assertEqual(res.business_frames[0].path, "frame#3 -> inner#0 -> inner#0")
        self.assertEqual(res.business_frames[0].body, b"nested-player-create")

        # Raw scan format matching FrameCodec.unwrapContainer (prefix + 0xE0 0x55 + opcode + body)
        raw_body = b"\xAA\xBB\xCC\xDD" + struct.pack("<HH", HASH_NETSTREAM, 0x04CE) + b"raw-scan-ok"
        raw_container = build_wire_frame(HASH_COMPRESSED, 0x0001, raw_body)
        scan_res = unwrap_frame(raw_container, frame_index=5, registry=self.registry)
        self.assertEqual(len(scan_res.business_frames), 1)
        self.assertEqual(scan_res.business_frames[0].path, "frame#5 -> inner#0")
        self.assertEqual(scan_res.business_frames[0].opcode_id, 0x04CE)
        self.assertEqual(scan_res.business_frames[0].body, b"raw-scan-ok")

    def test_1bit_tamper_in_embedded_subframe_pinpoints_exact_path_and_offset(self) -> None:
        hb = build_wire_frame(HASH_COMPRESSED, OP_HEARTBEAT, b"\x00\x00")
        sub1 = build_wire_frame(HASH_NETSTREAM, 0x021F, bytes(range(32)))
        orig_payload = bytearray(b"STAGE_PLAYER_PAYLOAD_0123456789ABCDEF_END")
        tampered_payload = bytearray(orig_payload)
        tampered_payload[19] ^= 0x01  # flip exactly 1 bit at offset 0x0013

        exp_container = build_wire_frame(
            HASH_COMPRESSED, 0x0000, hb + sub1 + build_wire_frame(HASH_NETSTREAM, 0x07D5, bytes(orig_payload))
        )
        act_container = build_wire_frame(
            HASH_COMPRESSED, 0x0000, hb + sub1 + build_wire_frame(HASH_NETSTREAM, 0x07D5, bytes(tampered_payload))
        )
        report = compare_sessions(
            [FrameInput("S2C", hb, port=23331), FrameInput("S2C", exp_container, port=23331)],
            [FrameInput("S2C", act_container, port=23331)],
            self.registry,
        )
        self.assertFalse(report.passed)
        self.assertEqual(report.stripped_expected_heartbeats, 2)
        self.assertEqual(report.stripped_actual_heartbeats, 1)
        self.assertEqual(report.matched_count, 1)
        self.assertEqual(report.mismatch_count, 1)
        self.assertEqual(len(report.diffs), 1)
        diff = report.diffs[0]
        self.assertEqual(diff.path, "frame#0 -> inner#2")
        self.assertEqual(diff.opcode_id, 0x07D5)
        self.assertIn("StageSystem::CreatePlayer", diff.opcode_label)
        self.assertIsNotNone(diff.byte_diff)
        assert diff.byte_diff is not None
        self.assertEqual(diff.byte_diff.offset, 19)
        self.assertEqual(diff.byte_diff.expected_byte, orig_payload[19])
        self.assertEqual(diff.byte_diff.actual_byte, tampered_payload[19])
        self.assertEqual(diff.byte_diff.total_diff_bytes, 1)


class TestRawLzmaCodec(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.registry = OpcodeRegistry.from_csv()

    def test_properties_5b_encode_decode(self) -> None:
        raw_5b = DEFAULT_ACCOUNT_OPTION_PROPS.encode()
        self.assertEqual(raw_5b, bytes.fromhex("5d00400000"))
        decoded = LzmaProperties.decode(raw_5b)
        self.assertEqual(decoded, DEFAULT_ACCOUNT_OPTION_PROPS)
        with self.assertRaises(RawLzmaError):
            LzmaProperties.decode(b"\x5d\x00\x40")

    def test_dictionary_limit_4mib_boundary(self) -> None:
        self.assertEqual(DEFAULT_MAX_DICTIONARY_BYTES, 4 * 1024 * 1024)
        max_props = LzmaProperties(3, 0, 2, DEFAULT_MAX_DICTIONARY_BYTES)
        self.assertEqual(max_props.dict_size, 4 * 1024 * 1024)
        self.assertEqual(LzmaProperties.decode(max_props.encode()), max_props)
        with self.assertRaises(RawLzmaError):
            LzmaProperties(3, 0, 2, DEFAULT_MAX_DICTIONARY_BYTES + 1)
        with self.assertRaises(RawLzmaError):
            LzmaProperties.decode(bytes.fromhex("5d00000004"))
        with self.assertRaises(RawLzmaError):
            LzmaProperties.decode(struct.pack("<BI", 0x5D, DEFAULT_MAX_DICTIONARY_BYTES + 1))

    def test_java_no_eos_samples_and_empty_plaintext_and_trailing_garbage(self) -> None:
        # Deterministic Java xz-1.12.jar (useEndMarker=false) sample that previously triggered LzmaBombError
        java_plain = bytes.fromhex(
            "70c34cbf0f057dbad0b1ab8be48b9ecfdbbe62312756febdbda719193b594972"
            "7bedac4f818f7627035c179b615d181b"
        )
        java_comp = bytes.fromhex(
            "003830c58bf07bd662c7a49eb512f7418cd711a17de899576491ca633b55110e"
            "db0233124c48214e2551ddcc44d8134d466032cab2ff432000"
        )
        self.assertEqual(
            decompress_raw_lzma(java_comp, DEFAULT_ACCOUNT_OPTION_PROPS, len(java_plain)),
            java_plain,
        )
        with self.assertRaises(RawLzmaError):
            decompress_raw_lzma(java_comp + b"\x00", DEFAULT_ACCOUNT_OPTION_PROPS, len(java_plain))
        with self.assertRaises(RawLzmaError):
            decompress_raw_lzma(java_comp[:-2], DEFAULT_ACCOUNT_OPTION_PROPS, len(java_plain))

        # Empty plaintext (expected_output_bytes == 0) for both Java no-EOS and Python EOS streams
        for empty_comp in (bytes.fromhex("0000000000"), compress_raw_lzma(b"")):
            self.assertEqual(decompress_raw_lzma(empty_comp, DEFAULT_ACCOUNT_OPTION_PROPS, 0), b"")
            with self.assertRaises(RawLzmaError):
                decompress_raw_lzma(empty_comp + b"\xaa", DEFAULT_ACCOUNT_OPTION_PROPS, 0)

        # Wrap Java no-EOS sample into 0x0867 and 0x6C70 event config frames
        token = f"{base64.b64encode(java_comp).decode('ascii')}|{len(java_comp)}|{len(java_plain)}".encode("utf-8")
        body_0867 = struct.pack("<QH", 42, len(token) + 1) + token + b"\x00" + struct.pack("<BI", 0, 1)
        self.assertEqual(decode_account_option_0867(body_0867).plaintext, java_plain)

        evt_body = (
            struct.pack(
                "<HHHHI",
                opcode_hash16(EVENT_CONFIG_FIELDS[0x6C70]),
                EVENT_CONFIG_TYPE_TAG,
                opcode_hash16("Buffer"),
                EVENT_BUFFER_TYPE_TAG,
                len(java_comp),
            )
            + java_comp
            + struct.pack("<II", len(java_comp), len(java_plain))
            + DEFAULT_ACCOUNT_OPTION_PROPS.encode()
        )
        self.assertEqual(decode_event_config(0x6C70, evt_body).plaintext, java_plain)

    def test_java_xz_100_random_no_eos_streams_and_trailing_garbage(self) -> None:
        xz_jar = Path(__file__).resolve().parents[2] / "app" / "lib" / "xz-1.12.jar"
        if not (xz_jar.is_file() and shutil.which("java") and shutil.which("javac")):
            self.skipTest("Java toolchain or app/lib/xz-1.12.jar unavailable")
        java_src = (
            "import java.io.*; import java.util.*; import org.tukaani.xz.*;\n"
            "public class LzmaInteropCheck {\n"
            "  public static void main(String[] a) throws Exception {\n"
            "    Random r = new Random(20260401L); Base64.Encoder e = Base64.getEncoder();\n"
            "    for (int i = 0; i < 100; i++) {\n"
            "      byte[] d = new byte[1 + r.nextInt(4096)]; r.nextBytes(d);\n"
            "      LZMA2Options o = new LZMA2Options(5); o.setNiceLen(32);\n"
            "      o.setLcLp(3, 0); o.setPb(2); o.setDictSize(16384);\n"
            "      ByteArrayOutputStream out = new ByteArrayOutputStream();\n"
            "      try (LZMAOutputStream z = new LZMAOutputStream(out, o, false)) { z.write(d); }\n"
            "      System.out.println(e.encodeToString(d) + \"|\" + e.encodeToString(out.toByteArray()));\n"
            "    }\n"
            "  }\n"
            "}\n"
        )
        with tempfile.TemporaryDirectory() as tmpdir:
            src_path = Path(tmpdir) / "LzmaInteropCheck.java"
            src_path.write_text(java_src, encoding="utf-8")
            subprocess.run(["javac", "-cp", str(xz_jar), str(src_path)], check=True)
            proc = subprocess.run(
                ["java", "-cp", f"{xz_jar}:{tmpdir}", "LzmaInteropCheck"],
                capture_output=True,
                text=True,
                check=True,
            )
        lines = proc.stdout.strip().splitlines()
        self.assertEqual(len(lines), 100)
        for line in lines:
            raw_b64, comp_b64 = line.split("|")
            raw, comp = base64.b64decode(raw_b64), base64.b64decode(comp_b64)
            self.assertEqual(
                decompress_raw_lzma(comp, DEFAULT_ACCOUNT_OPTION_PROPS, len(raw)),
                raw,
            )
            with self.assertRaises(RawLzmaError):
                decompress_raw_lzma(comp + b"\x5a", DEFAULT_ACCOUNT_OPTION_PROPS, len(raw))

    def test_0867_account_option_roundtrip_and_1bit_tamper(self) -> None:
        json_a = '{"bgmVolume":80,"sfxVolume":75,"cameraShake":true,"uiScale":100,"lang":"zh-CN"}'
        json_b = '{"bgmVolume":80,"sfxVolume":75,"cameraShake":true,"uiScale":101,"lang":"zh-CN"}'
        body_a = encode_account_option_0867(10001, json_a, reset_flag=False, option_index=0)
        body_b = encode_account_option_0867(10001, json_b, reset_flag=False, option_index=0)
        dec_a = decode_account_option_0867(body_a)
        self.assertEqual(dec_a.plaintext, json_a.encode("utf-16-le"))
        self.assertEqual(dec_a.metadata["account_id"], 10001)

        frame_a = build_wire_frame(HASH_NETSTREAM, OPCODE_ACCOUNT_OPTION, body_a)
        frame_b = build_wire_frame(HASH_NETSTREAM, OPCODE_ACCOUNT_OPTION, body_b)
        report = compare_sessions(
            [FrameInput("S2C", frame_a, port=23332)],
            [FrameInput("S2C", frame_b, port=23332)],
            self.registry,
        )
        self.assertFalse(report.passed)
        self.assertEqual(len(report.diffs), 1)
        diff = report.diffs[0]
        self.assertEqual(diff.view, "lzma_plain")
        self.assertIn("SessionSystem::AccountOption", diff.opcode_label)
        assert diff.byte_diff is not None
        expected_offset = json_a.index("100") * 2 + 4  # UTF-16LE offset of the '0' -> '1' byte
        self.assertEqual(diff.byte_diff.offset, expected_offset)
        self.assertEqual(diff.byte_diff.expected_byte, ord("0"))
        self.assertEqual(diff.byte_diff.actual_byte, ord("1"))

    def test_all_5_event_config_frames_and_1bit_tamper_in_lzma_plain(self) -> None:
        self.assertEqual(len(EVENT_CONFIG_FIELDS), 5)
        for opcode_id in EVENT_CONFIG_FIELDS:
            plain = bytearray(bytes((i * 7 + 13) & 0xFF for i in range(256)))
            tampered = bytearray(plain)
            tampered[0x00A4] ^= 0x01
            elapsed = 12 if opcode_id == OPCODE_PERIOD_EVENT_INFOS else None
            body_exp = encode_event_config(opcode_id, bytes(plain), period_elapsed_days=elapsed)
            body_act = encode_event_config(opcode_id, bytes(tampered), period_elapsed_days=elapsed)

            dec = decode_event_config(opcode_id, body_exp)
            self.assertEqual(dec.plaintext, bytes(plain))
            if opcode_id == OPCODE_PERIOD_EVENT_INFOS:
                self.assertEqual(dec.metadata.get("period_elapsed_days"), 12)

            report = compare_sessions(
                [FrameInput("S2C", build_wire_frame(HASH_NETSTREAM, opcode_id, body_exp))],
                [FrameInput("S2C", build_wire_frame(HASH_NETSTREAM, opcode_id, body_act))],
                self.registry,
            )
            self.assertFalse(report.passed)
            diff = report.diffs[0]
            self.assertEqual(diff.view, "lzma_plain")
            assert diff.byte_diff is not None
            self.assertEqual(diff.byte_diff.offset, 0x00A4)
            self.assertEqual(diff.byte_diff.total_diff_bytes, 1)

    def test_anti_bomb_4mib_and_64x_and_explicit_failure_reporting(self) -> None:
        # 1) Expansion ratio bomb (> 64x): 2 MiB zeros compresses to < 1 KiB
        bomb_plain = b"\x00" * (2 * 1024 * 1024)
        bomb_comp = compress_raw_lzma(bomb_plain, DEFAULT_ACCOUNT_OPTION_PROPS)
        self.assertLess(len(bomb_comp), 1024)
        with self.assertRaises(LzmaBombError):
            decompress_raw_lzma(bomb_comp, DEFAULT_ACCOUNT_OPTION_PROPS, len(bomb_plain))

        # 2) Declared raw size > 4 MiB hard limit
        with self.assertRaises(LzmaBombError):
            decompress_raw_lzma(bomb_comp, DEFAULT_ACCOUNT_OPTION_PROPS, 4 * 1024 * 1024 + 1)

        # 3) Unsized mode bomb interception (no OOM)
        with self.assertRaises(LzmaBombError):
            decompress_raw_lzma(bomb_comp, DEFAULT_ACCOUNT_OPTION_PROPS, expected_output_bytes=None)

        # 4) Lied rawLen (declares 64B, stream actually emits 2 MiB)
        with self.assertRaises(LzmaBombError):
            decompress_raw_lzma(bomb_comp, DEFAULT_ACCOUNT_OPTION_PROPS, expected_output_bytes=64)

        # 5) End-to-end compare_sessions MUST explicitly fail the bomb frame (never swallow)
        token = f"{base64.b64encode(bomb_comp).decode('ascii')}|{len(bomb_comp)}|{len(bomb_plain)}"
        token_b = token.encode("utf-8")
        bomb_0867_body = (
            struct.pack("<QH", 999, len(token_b) + 1)
            + token_b
            + b"\x00"
            + struct.pack("<BI", 0, 0)
        )
        ok_0867_body = encode_account_option_0867(999, '{"ok":true}')
        report = compare_sessions(
            [FrameInput("S2C", build_wire_frame(HASH_NETSTREAM, OPCODE_ACCOUNT_OPTION, ok_0867_body))],
            [FrameInput("S2C", build_wire_frame(HASH_NETSTREAM, OPCODE_ACCOUNT_OPTION, bomb_0867_body))],
            self.registry,
        )
        self.assertFalse(report.passed)
        self.assertEqual(report.error_count, 1)
        self.assertEqual(report.diffs[0].status, "error")
        self.assertEqual(report.diffs[0].error_type, "LzmaBombError")
        self.assertIn("exceeds limit", report.diffs[0].error_message)


class TestDiffReporterRendering(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.registry = OpcodeRegistry.from_csv()

    def test_ansi_text_and_json_outputs_include_path_offset_and_context(self) -> None:
        plain_exp = bytearray(b"EVENT_CONFIG_HEADER_" + bytes(range(220)))
        plain_act = bytearray(plain_exp)
        plain_act[0x00A4] ^= 0x80
        exp_frame = build_wire_frame(
            HASH_COMPRESSED,
            0x0000,
            build_wire_frame(HASH_COMPRESSED, OP_HEARTBEAT, b"")
            + build_wire_frame(HASH_NETSTREAM, 0x6C70, encode_event_config(0x6C70, bytes(plain_exp))),
        )
        act_frame = build_wire_frame(
            HASH_COMPRESSED,
            0x0000,
            build_wire_frame(HASH_COMPRESSED, OP_HEARTBEAT, b"")
            + build_wire_frame(HASH_NETSTREAM, 0x6C70, encode_event_config(0x6C70, bytes(plain_act))),
        )
        report = compare_sessions(
            [FrameInput("S2C", exp_frame, port=23332)],
            [FrameInput("S2C", act_frame, port=23332)],
            self.registry,
        )
        ansi_out = render_ansi(report)
        text_out = render_text(report)
        json_out = render_json(report)

        self.assertIn(ANSI_RED, ansi_out)
        self.assertIn(ANSI_BLUE, ansi_out)
        self.assertIn("frame#0 -> inner#1", ansi_out)
        self.assertIn("view=lzma_plain", ansi_out)
        self.assertIn("0x00A4", ansi_out)

        self.assertNotIn("\x1b", text_out)
        self.assertIn("frame#0 -> inner#1", text_out)
        self.assertIn("EXP(RED)", text_out)
        self.assertIn("ACT(BLUE)", text_out)

        parsed = json.loads(json_out)
        self.assertFalse(parsed["passed"])
        self.assertEqual(parsed["diffs"][0]["path"], "frame#0 -> inner#1")
        self.assertEqual(parsed["diffs"][0]["view"], "lzma_plain")
        self.assertEqual(parsed["diffs"][0]["byte_diff"]["offset_hex"], "0x00A4")
        self.assertEqual(opcode_hash16("Buffer"), 0xB0C1)


if __name__ == "__main__":
    unittest.main()
