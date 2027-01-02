# 【模块职责】验证 0x73DE 容器安全解包、两套 Raw LZMA 封装还原、半包截断与防炸弹拦截。
# 【上游入口与下游输出】直接导入 l102_lzma_unpacker 与真实 opcodes.csv，通过 unittest 输出回归结论。
# 【线程模型与不变量】所有样本在内存构造，零外部依赖，不修改任何仓库文件或数据库。
# 【安全修改指南】新增协议错误码或边界条件时在此同步补齐正反例测试。

"""L102 双层 0x73DE 容器校验与防炸弹 Raw LZMA 流式解包器单元测试。"""

from __future__ import annotations

import base64
import lzma
import struct
import sys
from pathlib import Path
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import l102_lzma_unpacker as unpacker


def build_frame(stream_hash: int, opcode: int, body: bytes) -> bytes:
    total_len = unpacker.HEADER_LEN + len(body)
    return struct.pack("<HHH", total_len, stream_hash, opcode) + body


def compress_raw_lzma(raw: bytes, props: unpacker.LzmaProperties) -> bytes:
    return lzma.compress(raw, format=lzma.FORMAT_RAW, filters=[props.to_filter()])


def build_event_config_body(
    opcode: int,
    comp_bytes: bytes,
    raw_len: int,
    props_bytes: bytes,
    *,
    comp_len_dup: int | None = None,
    bare: bool = False,
    trailing: bytes = b"",
) -> bytes:
    dup_len = len(comp_bytes) if comp_len_dup is None else comp_len_dup
    buf = (
        struct.pack("<HI", unpacker.EVENT_CONFIG_BUFFER_MAGIC, len(comp_bytes))
        + comp_bytes
        + struct.pack("<II", dup_len, raw_len)
        + props_bytes
        + trailing
    )
    if bare:
        return buf
    field_name = unpacker.EVENT_CONFIG_OPCODES[opcode]
    prefix = struct.pack(
        "<HHH",
        unpacker.opcode_hash16(field_name),
        unpacker.EVENT_CONFIG_TYPE_TAG,
        unpacker.BUFFER_FIELD_TAG,
    )
    return prefix + buf


def build_lobby_pref_body(
    opcode: int,
    envelope_text: str,
    *,
    account_id: int = 10001,
    c2s_trailer: bytes = b"\x01\xAB\xCD",
) -> bytes:
    text_bytes = envelope_text.encode("ascii") + b"\x00"
    if opcode == unpacker.OP_UPDATE_ACCOUNT_OPTION_C2S:
        return struct.pack("<QH", account_id, len(text_bytes)) + text_bytes + c2s_trailer
    return (
        struct.pack("<QH", account_id, len(text_bytes))
        + text_bytes
        + struct.pack("<BI", 1, 7)
    )


class TestL102LzmaUnpacker(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.catalog = unpacker.OpcodeCatalog.load_csv()

    def test_0x73de_unwrap_valid_subframe_by_direction(self) -> None:
        inner_body = b"\x01\x02\x03\x04test"
        # 0x04CE 是 opcodes.csv 中的 S2C (CreatePlayer)
        container_payload = b"\xAA\xBB" + struct.pack("<HH", 0x55E0, 0x04CE) + inner_body
        frame = build_frame(unpacker.HASH_COMPRESSED, 0x9999, container_payload)

        parsed = unpacker.unpack_stream(frame, catalog=self.catalog, direction="S2C")
        self.assertEqual(parsed.errors, [])
        self.assertEqual(len(parsed.frames), 1)
        f = parsed.frames[0]
        self.assertTrue(f.unwrapped_container)
        self.assertFalse(f.container_false_positive)
        self.assertEqual(f.outer_opcode, 0x9999)
        self.assertEqual(f.opcode, 0x04CE)
        self.assertEqual(f.inner_offset, 8)
        self.assertEqual(f.body, inner_body)

    def test_0x73de_heartbeat_exempt_even_with_e055(self) -> None:
        # 心跳 0x0237 即使载荷内含 E0 55 + 合法 opcode 也必须豁免
        hb_payload = b"\x00\x00" + struct.pack("<HH", 0x55E0, 0x04CE) + b"\x11\x22"
        frame = build_frame(unpacker.HASH_COMPRESSED, unpacker.OP_HEARTBEAT, hb_payload)

        parsed = unpacker.unpack_stream(frame, catalog=self.catalog, direction="S2C")
        self.assertEqual(parsed.errors, [])
        self.assertEqual(len(parsed.frames), 1)
        f = parsed.frames[0]
        self.assertFalse(f.unwrapped_container)
        self.assertEqual(f.opcode, unpacker.OP_HEARTBEAT)
        self.assertEqual(f.body, hb_payload)

    def test_0x73de_accidental_e055_false_positive_preserved(self) -> None:
        # 未知 opcode 0xBEEF 与错方向 opcode（0x0040 仅 C2S，在 S2C 下不可解包）
        unknown_payload = b"\x10\x20" + struct.pack("<HH", 0x55E0, 0xBEEF) + b"\x33\x44"
        wrong_dir_payload = b"\x10\x20" + struct.pack("<HH", 0x55E0, 0x0040) + b"\x55\x66"
        stream = (
            build_frame(unpacker.HASH_COMPRESSED, 0x1234, unknown_payload)
            + build_frame(unpacker.HASH_COMPRESSED, 0x5678, wrong_dir_payload)
        )

        parsed = unpacker.unpack_stream(stream, catalog=self.catalog, direction="S2C")
        self.assertEqual(parsed.errors, [])
        self.assertEqual(len(parsed.frames), 2)
        for frame_obj, expected_op, expected_body in (
            (parsed.frames[0], 0x1234, unknown_payload),
            (parsed.frames[1], 0x5678, wrong_dir_payload),
        ):
            self.assertFalse(frame_obj.unwrapped_container)
            self.assertTrue(frame_obj.container_false_positive)
            self.assertEqual(frame_obj.opcode, expected_op)
            self.assertEqual(frame_obj.body, expected_body)

    def test_event_configuration_all_five_opcodes_roundtrip(self) -> None:
        props = unpacker.LzmaProperties(lc=3, lp=0, pb=2, dict_size=16384)
        frames_bytes = bytearray()
        expected_payloads: list[bytes] = []
        for idx, opcode in enumerate(unpacker.EVENT_CONFIG_OPCODES):
            raw = f"event-config-payload-{opcode:#06x}-{idx}".encode("utf-8") * 12
            expected_payloads.append(raw)
            comp = compress_raw_lzma(raw, props)
            trailing = struct.pack("<I", 42) if opcode == unpacker.EVENT_PERIOD_OPCODE else b""
            body = build_event_config_body(
                opcode, comp, len(raw), props.encode(), bare=(idx == 4), trailing=trailing
            )
            frames_bytes.extend(build_frame(unpacker.HASH_NETSTREAM, opcode, body))

        parsed = unpacker.unpack_stream(bytes(frames_bytes), catalog=self.catalog, direction="S2C")
        self.assertEqual(parsed.errors, [])
        self.assertEqual(len(parsed.frames), 5)
        for idx, frame_obj in enumerate(parsed.frames):
            res = frame_obj.lzma_result
            self.assertIsNotNone(res)
            assert res is not None
            self.assertTrue(res.ok)
            self.assertEqual(res.format_kind, "event_configuration")
            self.assertEqual(res.raw_payload, expected_payloads[idx])
            if frame_obj.opcode == unpacker.EVENT_PERIOD_OPCODE:
                self.assertEqual(res.trailing_bytes, struct.pack("<I", 42))

    def test_lobby_preference_0x0867_and_0xf969_roundtrip(self) -> None:
        json_text = '{"cameraShake":true,"bgmVolume":80,"lang":"zh-CN"}'
        raw_utf16 = json_text.encode("utf-16le")
        comp = compress_raw_lzma(raw_utf16, unpacker.LOBBY_PREF_PROPS)
        envelope = f"{base64.b64encode(comp).decode('ascii')}|{len(comp)}|{len(raw_utf16)}"

        s2c_trailer = struct.pack("<BI", 1, 7)
        c2s_trailer = b"\x05\x34\x12"
        s2c_frame = build_frame(
            unpacker.HASH_NETSTREAM,
            unpacker.OP_ACCOUNT_OPTION_S2C,
            build_lobby_pref_body(unpacker.OP_ACCOUNT_OPTION_S2C, envelope),
        )
        c2s_frame = build_frame(
            unpacker.HASH_NETSTREAM,
            unpacker.OP_UPDATE_ACCOUNT_OPTION_C2S,
            build_lobby_pref_body(
                unpacker.OP_UPDATE_ACCOUNT_OPTION_C2S,
                envelope,
                account_id=424242,
                c2s_trailer=c2s_trailer,
            ),
        )

        for raw_stream, direction, expected_trailer in (
            (s2c_frame, "S2C", s2c_trailer),
            (c2s_frame, "C2S", c2s_trailer),
        ):
            parsed = unpacker.unpack_stream(raw_stream, catalog=self.catalog, direction=direction)
            self.assertEqual(parsed.errors, [])
            self.assertEqual(len(parsed.frames), 1)
            res = parsed.frames[0].lzma_result
            self.assertIsNotNone(res)
            assert res is not None
            self.assertTrue(res.ok)
            self.assertEqual(res.format_kind, "lobby_preference")
            self.assertEqual(res.raw_payload.decode("utf-16le"), json_text)
            self.assertEqual(res.trailing_bytes, expected_trailer)

    def test_0x80ea_get_account_option_query_is_not_lzma(self) -> None:
        # 0x80EA 为非压缩查询包：0 字节账号 + 3 字节尾 (3B)，或 8 字节账号 + 3 字节尾 (11B)
        query_3b = b"\x01\x12\x34"
        query_11b = struct.pack("<Q", 10001) + b"\x02\x56\x78"
        for body in (query_3b, query_11b):
            self.assertIsNone(unpacker.decode_lzma_payload(0x80EA, body, stream_offset=24))
            frame = build_frame(unpacker.HASH_NETSTREAM, 0x80EA, body)
            parsed = unpacker.unpack_stream(frame, catalog=self.catalog, direction="C2S")
            self.assertEqual(parsed.errors, [])
            self.assertEqual(len(parsed.frames), 1)
            self.assertEqual(parsed.frames[0].opcode, 0x80EA)
            self.assertIsNone(parsed.frames[0].lzma_result)

    def test_0xf969_truncated_and_invalid_trailer_rejected(self) -> None:
        raw_utf16 = '{"bgmVolume":50}'.encode("utf-16le")
        comp = compress_raw_lzma(raw_utf16, unpacker.LOBBY_PREF_PROPS)
        envelope = f"{base64.b64encode(comp).decode('ascii')}|{len(comp)}|{len(raw_utf16)}"
        text_bytes = envelope.encode("ascii") + b"\x00"
        valid_body = build_lobby_pref_body(unpacker.OP_UPDATE_ACCOUNT_OPTION_C2S, envelope)

        bad_bodies = [
            b"\x00" * 13,  # 不足 14 字节 (8+2+1+3)
            struct.pack("<QH", 10001, 1) + b"\x00" + b"\x01\x02\x03",  # 14 字节但 text_len < 2
            valid_body[:-3],  # 缺失 3 字节 NativeRequestEnvelope 尾部
            valid_body[:-1],  # 尾部截断为 2 字节
            valid_body + b"\x99",  # 尾部多余为 4 字节
            struct.pack("<QH", 10001, len(text_bytes)) + envelope.encode("ascii") + b"X" + b"\x01\x02\x03",  # 缺少 NUL
        ]
        for idx, body in enumerate(bad_bodies):
            offset = 100 + idx * 16
            res = unpacker.decode_lzma_payload(
                unpacker.OP_UPDATE_ACCOUNT_OPTION_C2S, body, stream_offset=offset
            )
            self.assertIsNotNone(res)
            assert res is not None
            self.assertFalse(res.ok)
            self.assertIsNotNone(res.error)
            assert res.error is not None
            self.assertEqual(res.error.error_code, unpacker.ERR_LZMA_CORRUPT)
            self.assertEqual(res.error.stream_offset, offset)

    def test_double_layer_0x73de_wrapping_lzma_payload(self) -> None:
        raw = b"npc-render-info-blob" * 20
        props = unpacker.LOBBY_PREF_PROPS
        comp = compress_raw_lzma(raw, props)
        inner_body = build_event_config_body(0xAF4D, comp, len(raw), props.encode())
        container_body = b"\x00\x00" + struct.pack("<HH", 0x55E0, 0xAF4D) + inner_body
        frame = build_frame(unpacker.HASH_COMPRESSED, 0x1111, container_body)

        parsed = unpacker.unpack_stream(frame, catalog=self.catalog, direction="S2C")
        self.assertEqual(parsed.errors, [])
        self.assertEqual(len(parsed.frames), 1)
        f = parsed.frames[0]
        self.assertTrue(f.unwrapped_container)
        self.assertEqual(f.opcode, 0xAF4D)
        assert f.lzma_result is not None
        self.assertTrue(f.lzma_result.ok)
        self.assertEqual(f.lzma_result.raw_payload, raw)

    def test_truncated_header_and_half_packet_exact_offset(self) -> None:
        valid = build_frame(unpacker.HASH_NETSTREAM, 0x04CE, b"\x01\x02\x03\x04")  # 10B
        # 情况 1: 末尾仅剩 3 字节头
        res_hdr = unpacker.unpack_stream(valid + b"\x10\x00\xE0", catalog=self.catalog, base_offset=100)
        self.assertEqual(len(res_hdr.frames), 1)
        self.assertEqual(len(res_hdr.errors), 1)
        err_hdr = res_hdr.errors[0]
        self.assertEqual(err_hdr.error_code, unpacker.ERR_TRUNCATED_FRAME)
        self.assertEqual(err_hdr.stream_offset, 110)
        self.assertIsNone(err_hdr.declared_len)
        self.assertEqual(err_hdr.available_len, 3)

        # 情况 2: 声明 120 字节但仅剩 80 字节
        half_frame = struct.pack("<HHH", 120, unpacker.HASH_NETSTREAM, 0x04CE) + (b"\xAB" * 74)
        res_half = unpacker.unpack_stream(valid + half_frame, catalog=self.catalog, base_offset=200)
        self.assertEqual(len(res_half.frames), 1)
        self.assertEqual(len(res_half.errors), 1)
        err_half = res_half.errors[0]
        self.assertEqual(err_half.error_code, unpacker.ERR_TRUNCATED_FRAME)
        self.assertEqual(err_half.stream_offset, 210)
        self.assertEqual(err_half.declared_len, 120)
        self.assertEqual(err_half.available_len, 80)

    def test_invalid_frame_len_below_six(self) -> None:
        valid = build_frame(unpacker.HASH_NETSTREAM, 0x04CE, b"\x01\x02")  # 8B
        bad = struct.pack("<HHH", 5, unpacker.HASH_NETSTREAM, 0x04CE)
        parsed = unpacker.unpack_stream(valid + bad, catalog=self.catalog, base_offset=50)
        self.assertEqual(len(parsed.frames), 1)
        self.assertEqual(len(parsed.errors), 1)
        self.assertEqual(parsed.errors[0].error_code, unpacker.ERR_INVALID_FRAME_LEN)
        self.assertEqual(parsed.errors[0].stream_offset, 58)
        self.assertEqual(parsed.errors[0].declared_len, 5)

    def test_lzma_bomb_4mib_and_64x_and_streaming_lie(self) -> None:
        props = unpacker.LOBBY_PREF_PROPS
        # 1) 声明超过 4 MiB
        comp_small = compress_raw_lzma(b"A" * 64, props)
        body_4m = build_event_config_body(
            0x6C70, comp_small, unpacker.DEFAULT_MAX_DECOMPRESS_BYTES + 1, props.encode()
        )
        res_4m = unpacker.unpack_stream(
            build_frame(unpacker.HASH_NETSTREAM, 0x6C70, body_4m),
            catalog=self.catalog,
            base_offset=16,
        )
        self.assertEqual(len(res_4m.errors), 1)
        self.assertEqual(res_4m.errors[0].error_code, unpacker.ERR_LZMA_BOMB_LIMIT)
        self.assertEqual(res_4m.errors[0].stream_offset, 16)

        # 2) 超过 64x 膨胀比（100 KiB 全零压缩后仅约数十字节）
        zeros_100k = b"\x00" * (100 * 1024)
        comp_bomb = compress_raw_lzma(zeros_100k, props)
        self.assertGreater(len(zeros_100k), len(comp_bomb) * 64)
        body_ratio = build_event_config_body(0x6C70, comp_bomb, len(zeros_100k), props.encode())
        res_ratio = unpacker.unpack_stream(
            build_frame(unpacker.HASH_NETSTREAM, 0x6C70, body_ratio),
            catalog=self.catalog,
            base_offset=32,
        )
        self.assertEqual(len(res_ratio.errors), 1)
        self.assertEqual(res_ratio.errors[0].error_code, unpacker.ERR_LZMA_BOMB_LIMIT)
        self.assertEqual(res_ratio.errors[0].stream_offset, 32)

        # 3) 虚报小 rawLen（绕过前检），靠流式 max_length 实时熔断
        body_lie = build_event_config_body(0x6C70, comp_bomb, 512, props.encode())
        res_lie = unpacker.unpack_stream(
            build_frame(unpacker.HASH_NETSTREAM, 0x6C70, body_lie),
            catalog=self.catalog,
            base_offset=64,
        )
        self.assertEqual(len(res_lie.errors), 1)
        self.assertEqual(res_lie.errors[0].error_code, unpacker.ERR_LZMA_BOMB_LIMIT)
        self.assertEqual(res_lie.errors[0].stream_offset, 64)

    def test_invalid_lzma_properties_blocked_before_decoder(self) -> None:
        comp = compress_raw_lzma(b"ok-data", unpacker.LOBBY_PREF_PROPS)
        bad_props_cases = [
            struct.pack("<BI", 225, 16384),  # propByte >= 225
            struct.pack("<BI", 255, 16384),  # propByte == 255
            struct.pack("<BI", 5, 16384),    # lc=5, lp=0 -> lc+lp > 4
            struct.pack("<BI", 93, 0),       # dictSize == 0
            struct.pack("<BI", 93, unpacker.MAX_LZMA_DICT_SIZE + 1),  # 超大字典
        ]
        for idx, bad_props in enumerate(bad_props_cases):
            body = build_event_config_body(0xD085, comp, 7, bad_props)
            parsed = unpacker.unpack_stream(
                build_frame(unpacker.HASH_NETSTREAM, 0xD085, body),
                catalog=self.catalog,
                base_offset=idx * 10,
            )
            self.assertEqual(len(parsed.errors), 1)
            self.assertEqual(parsed.errors[0].error_code, unpacker.ERR_LZMA_PROPS_INVALID)
            self.assertEqual(parsed.errors[0].stream_offset, idx * 10)

    def test_corrupt_lzma_does_not_abort_subsequent_frames(self) -> None:
        props = unpacker.LOBBY_PREF_PROPS
        bad_comp = b"\xFF\x00\xAA\x55\x11\x22\x33\x44"
        bad_body = build_event_config_body(0x7EAE, bad_comp, 16, props.encode())
        bad_frame = build_frame(unpacker.HASH_NETSTREAM, 0x7EAE, bad_body)
        good_frame = build_frame(unpacker.HASH_NETSTREAM, 0x04CE, b"\xDE\xAD")

        parsed = unpacker.unpack_stream(bad_frame + good_frame, catalog=self.catalog, base_offset=12)
        self.assertEqual(len(parsed.frames), 2)
        self.assertEqual(len(parsed.errors), 1)
        self.assertEqual(parsed.errors[0].error_code, unpacker.ERR_LZMA_CORRUPT)
        self.assertEqual(parsed.errors[0].stream_offset, 12)
        self.assertEqual(parsed.frames[1].opcode, 0x04CE)
        self.assertEqual(parsed.frames[1].body, b"\xDE\xAD")


if __name__ == "__main__":
    unittest.main()
