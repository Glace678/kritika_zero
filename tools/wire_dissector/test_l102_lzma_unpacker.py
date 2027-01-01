# 【模块职责】验证 0x73DE 容器安全解包、两套 Raw LZMA 封装还原、半包截断与防炸弹拦截。
# 【上游入口与下游输出】直接导入 l102_lzma_unpacker 与真实 opcodes.csv，通过 unittest 输出回归结论。
# 【线程模型与不变量】所有样本在内存构造，零外部依赖，不修改任何仓库文件或数据库。
# 【安全修改指南】新增协议错误码或边界条件时在此同步补齐正反例测试。

"""L102 双层 0x73DE 容器校验与防炸弹 Raw LZMA 流式解包器单元测试。"""

from __future__ import annotations

import base64
import hashlib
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


def build_lobby_pref_body(opcode: int, envelope_text: str) -> bytes:
    text_bytes = envelope_text.encode("ascii") + b"\x00"
    if opcode == unpacker.OP_ACCOUNT_OPTION_C2S:
        return struct.pack("<H", len(text_bytes)) + text_bytes
    return (
        struct.pack("<QH", 10001, len(text_bytes))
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
        inner_frame = build_frame(unpacker.HASH_NETSTREAM, 0x04CE, inner_body)
        frame = build_frame(unpacker.HASH_COMPRESSED, 0x9999, inner_frame)

        parsed = unpacker.unpack_stream(frame, catalog=self.catalog, direction="S2C")
        self.assertEqual(parsed.errors, [])
        self.assertEqual(len(parsed.frames), 1)
        f = parsed.frames[0]
        self.assertTrue(f.unwrapped_container)
        self.assertFalse(f.container_false_positive)
        self.assertEqual(f.outer_opcode, 0x9999)
        self.assertEqual(f.opcode, 0x04CE)
        self.assertEqual(f.inner_offset, unpacker.HEADER_LEN)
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
        unknown_payload = build_frame(unpacker.HASH_NETSTREAM, 0xBEEF, b"\x33\x44")
        wrong_dir_payload = build_frame(unpacker.HASH_NETSTREAM, 0x0040, b"\x55\x66")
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

    def test_0x73de_rejects_prefixed_unclosed_and_short_containers(self) -> None:
        inner_valid = build_frame(unpacker.HASH_NETSTREAM, 0x04CE, b"\x01\x02\x03\x04")
        # 1) 偏移 6 处携带 4 字节旧式伪前缀 -> 内层流哈希非法
        prefixed_4b = build_frame(unpacker.HASH_COMPRESSED, 0x1111, b"\x01\x02\x03\x04" + inner_valid)
        res_p4 = unpacker.unpack_stream(prefixed_4b, catalog=self.catalog, direction="S2C", base_offset=40)
        self.assertEqual(len(res_p4.errors), 1)
        self.assertEqual(res_p4.errors[0].error_code, unpacker.ERR_UNKNOWN_STREAM_HASH)
        self.assertEqual(res_p4.errors[0].stream_offset, 46)
        self.assertFalse(res_p4.frames[0].unwrapped_container)

        # 2) 偏移 6 处内层长度未闭合（如旧式 2 字节伪前缀 b"\xAA\xBB" 或尾部多字节）
        unclosed = build_frame(unpacker.HASH_COMPRESSED, 0x1111, inner_valid + b"\xFF")
        res_unc = unpacker.unpack_stream(unclosed, catalog=self.catalog, direction="S2C", base_offset=100)
        self.assertEqual(len(res_unc.errors), 1)
        self.assertEqual(res_unc.errors[0].error_code, unpacker.ERR_INVALID_FRAME_LEN)
        self.assertEqual(res_unc.errors[0].stream_offset, 106)
        self.assertFalse(res_unc.frames[0].unwrapped_container)

        # 3) 0x73DE 容器总长不足 12 字节（外层 6 + 载荷 4 = 10）
        too_short = build_frame(unpacker.HASH_COMPRESSED, 0x1111, b"\x01\x02\x03\x04")
        good_next = build_frame(unpacker.HASH_NETSTREAM, 0x04CE, b"\xDE\xAD")
        res_short = unpacker.unpack_stream(too_short + good_next, catalog=self.catalog, direction="S2C", base_offset=20)
        self.assertEqual(len(res_short.errors), 1)
        self.assertEqual(res_short.errors[0].error_code, unpacker.ERR_INVALID_FRAME_LEN)
        self.assertEqual(res_short.errors[0].stream_offset, 20)
        self.assertEqual(len(res_short.frames), 2)
        self.assertEqual(res_short.frames[1].opcode, 0x04CE)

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

    def test_lobby_preference_0x0867_and_0x80ea_roundtrip(self) -> None:
        json_text = '{"cameraShake":true,"bgmVolume":80,"lang":"zh-CN"}'
        raw_utf16 = json_text.encode("utf-16le")
        comp = compress_raw_lzma(raw_utf16, unpacker.LOBBY_PREF_PROPS)
        envelope = f"{base64.b64encode(comp).decode('ascii')}|{len(comp)}|{len(raw_utf16)}"

        s2c_frame = build_frame(
            unpacker.HASH_NETSTREAM,
            unpacker.OP_ACCOUNT_OPTION_S2C,
            build_lobby_pref_body(unpacker.OP_ACCOUNT_OPTION_S2C, envelope),
        )
        c2s_frame = build_frame(
            unpacker.HASH_NETSTREAM,
            unpacker.OP_ACCOUNT_OPTION_C2S,
            build_lobby_pref_body(unpacker.OP_ACCOUNT_OPTION_C2S, envelope),
        )

        for raw_stream, direction in ((s2c_frame, "S2C"), (c2s_frame, "C2S")):
            parsed = unpacker.unpack_stream(raw_stream, catalog=self.catalog, direction=direction)
            self.assertEqual(parsed.errors, [])
            self.assertEqual(len(parsed.frames), 1)
            res = parsed.frames[0].lzma_result
            self.assertIsNotNone(res)
            assert res is not None
            self.assertTrue(res.ok)
            self.assertEqual(res.format_kind, "lobby_preference")
            self.assertEqual(res.raw_payload.decode("utf-16le"), json_text)

    def test_double_layer_0x73de_wrapping_lzma_payload(self) -> None:
        raw = b"npc-render-info-blob" * 20
        props = unpacker.LOBBY_PREF_PROPS
        comp = compress_raw_lzma(raw, props)
        inner_body = build_event_config_body(0xAF4D, comp, len(raw), props.encode())
        inner_frame = build_frame(unpacker.HASH_NETSTREAM, 0xAF4D, inner_body)
        frame = build_frame(unpacker.HASH_COMPRESSED, 0x1111, inner_frame)

        parsed = unpacker.unpack_stream(frame, catalog=self.catalog, direction="S2C")
        self.assertEqual(parsed.errors, [])
        self.assertEqual(len(parsed.frames), 1)
        f = parsed.frames[0]
        self.assertTrue(f.unwrapped_container)
        self.assertEqual(f.inner_offset, unpacker.HEADER_LEN)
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

    def test_lzma_dict_cap_4mib_rejects_8mib_and_64mib(self) -> None:
        self.assertEqual(unpacker.MAX_LZMA_DICT_SIZE, 4 * 1024 * 1024)
        props_4m = unpacker.LzmaProperties(lc=3, lp=0, pb=2, dict_size=4 * 1024 * 1024)
        raw = b"valid-4mib-dict-payload"
        comp_4m = compress_raw_lzma(raw, props_4m)
        decoded = unpacker.decompress_raw_lzma_stream(comp_4m, props_4m, len(raw))
        self.assertEqual(decoded, raw)

        for bad_dict in (4 * 1024 * 1024 + 1, 8 * 1024 * 1024, 64 * 1024 * 1024):
            bad_props_bytes = struct.pack("<BI", 93, bad_dict)
            body = build_event_config_body(0x6C70, comp_4m, len(raw), bad_props_bytes)
            parsed = unpacker.unpack_stream(
                build_frame(unpacker.HASH_NETSTREAM, 0x6C70, body),
                catalog=self.catalog,
                base_offset=88,
            )
            self.assertEqual(len(parsed.errors), 1)
            self.assertEqual(parsed.errors[0].error_code, unpacker.ERR_LZMA_PROPS_INVALID)
            self.assertEqual(parsed.errors[0].stream_offset, 88)

            bad_props = unpacker.LzmaProperties(lc=3, lp=0, pb=2, dict_size=bad_dict)
            with self.assertRaises(unpacker.LzmaUnpackError) as ctx:
                unpacker.decompress_raw_lzma_stream(comp_4m, bad_props, len(raw), stream_offset=99)
            self.assertEqual(ctx.exception.frame_error.error_code, unpacker.ERR_LZMA_PROPS_INVALID)
            self.assertEqual(ctx.exception.frame_error.stream_offset, 99)

    def test_small_high_ratio_payload_below_4096_allowed_and_zero_len_safe(self) -> None:
        self.assertEqual(unpacker.MIN_RATIO_CHECK_BYTES, 4096)
        props = unpacker.LOBBY_PREF_PROPS
        # 2048B 与 4096B 全零包膨胀比远超 64x，但 <= MIN_RATIO_CHECK_BYTES 必须放行
        for size in (2048, 4096):
            raw_zeros = b"\x00" * size
            comp_zeros = compress_raw_lzma(raw_zeros, props)
            self.assertGreater(size, len(comp_zeros) * unpacker.DEFAULT_MAX_EXPANSION_RATIO)
            body = build_event_config_body(0x6C70, comp_zeros, size, props.encode())
            parsed = unpacker.unpack_stream(build_frame(unpacker.HASH_NETSTREAM, 0x6C70, body), catalog=self.catalog)
            self.assertEqual(parsed.errors, [])
            assert parsed.frames[0].lzma_result is not None
            self.assertTrue(parsed.frames[0].lzma_result.ok)
            self.assertEqual(parsed.frames[0].lzma_result.raw_payload, raw_zeros)

        # 4097B 全零包超过 4096B 门槛且 > 64x 膨胀比，必须拦截
        raw_over = b"\x00" * 4097
        comp_over = compress_raw_lzma(raw_over, props)
        body_over = build_event_config_body(0x6C70, comp_over, len(raw_over), props.encode())
        parsed_over = unpacker.unpack_stream(build_frame(unpacker.HASH_NETSTREAM, 0x6C70, body_over), catalog=self.catalog)
        self.assertEqual(len(parsed_over.errors), 1)
        self.assertEqual(parsed_over.errors[0].error_code, unpacker.ERR_LZMA_BOMB_LIMIT)

        # declared_raw_len == 0 与 comp_len == 0 边界不触发除零
        with self.assertRaises(unpacker.LzmaUnpackError) as ctx:
            unpacker.decompress_raw_lzma_stream(b"", props, 0, stream_offset=12)
        self.assertEqual(ctx.exception.frame_error.error_code, unpacker.ERR_LZMA_CORRUPT)
        comp_empty = compress_raw_lzma(b"", props)
        self.assertEqual(unpacker.decompress_raw_lzma_stream(comp_empty, props, 0), b"")

    def test_trailing_garbage_across_chunk_boundary_rejected(self) -> None:
        props = unpacker.LOBBY_PREF_PROPS
        raw = b"chunk-boundary-lzma-payload-" * 60
        comp = compress_raw_lzma(raw, props)
        with_40b_garbage = comp + (b"\xAB" * 40)

        # 情况 1: chunk_size 正好等于 comp 长度，第一块读完即 EOF，40B 尾垃圾全在后续未读分块中
        with self.assertRaises(unpacker.LzmaUnpackError) as ctx_exact:
            unpacker.decompress_raw_lzma_stream(
                with_40b_garbage, props, len(raw), stream_offset=77, chunk_size=len(comp)
            )
        self.assertEqual(ctx_exact.exception.frame_error.error_code, unpacker.ERR_LZMA_CORRUPT)
        self.assertEqual(ctx_exact.exception.frame_error.stream_offset, 77)

        # 情况 2: 较小分块下 EOF 落在中间分块，后续仍有多个未读尾分块
        with self.assertRaises(unpacker.LzmaUnpackError) as ctx_multi:
            unpacker.decompress_raw_lzma_stream(
                with_40b_garbage, props, len(raw), stream_offset=123, chunk_size=16
            )
        self.assertEqual(ctx_multi.exception.frame_error.error_code, unpacker.ERR_LZMA_CORRUPT)
        self.assertEqual(ctx_multi.exception.frame_error.stream_offset, 123)

        # 情况 3: 默认 8192B 分块下，压缩流超过 8192B 且尾部追加 40B 垃圾，通过 unpack_stream 端到端拦截
        incompressible = b"".join(hashlib.sha256(i.to_bytes(4, "little")).digest() for i in range(300))
        comp_large = compress_raw_lzma(incompressible, props)
        self.assertGreater(len(comp_large), unpacker.STREAM_CHUNK_BYTES)
        body_tail = build_event_config_body(
            0x6C70, comp_large + (b"\xCD" * 40), len(incompressible), props.encode()
        )
        parsed = unpacker.unpack_stream(
            build_frame(unpacker.HASH_NETSTREAM, 0x6C70, body_tail),
            catalog=self.catalog,
            base_offset=256,
        )
        self.assertEqual(len(parsed.errors), 1)
        self.assertEqual(parsed.errors[0].error_code, unpacker.ERR_LZMA_CORRUPT)
        self.assertEqual(parsed.errors[0].stream_offset, 256)


if __name__ == "__main__":
    unittest.main()
