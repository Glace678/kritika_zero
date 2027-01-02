# 【模块职责】基于标准库 lzma 实现 RawLzmaCodec 无头解压、0x0867 与 5 帧事件配置拆包及 4 MiB/64x 防炸弹拦截。
# 【上游入口与下游输出】对齐 RawLzmaCodec.java、LoginProtocolCodec.java 与 EventConfigurationCodec.java，向红蓝 Diff 管线输出明文。
# 【线程模型与不变量】纯函数无共享状态；分块流式解压严守 4 MiB 与 64x 硬限，任何解压失败或超限均显式抛错，禁止吞错。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整防炸弹阈值或封装头布局后运行 python3 -m unittest discover -s tools/wire_dissector -p "l107_test_*.py" -v。

from __future__ import annotations

import base64
import binascii
from dataclasses import dataclass
import lzma
import struct

MAX_BYTES = 64 * 1024 * 1024
DEFAULT_MAX_DECOMPRESS_BYTES = 4 * 1024 * 1024
DEFAULT_MAX_DICTIONARY_BYTES = 4 * 1024 * 1024
DEFAULT_MAX_EXPANSION_RATIO = 64
MIN_RATIO_CHECK_BYTES = 4096
STREAM_CHUNK_BYTES = 8192

OPCODE_ACCOUNT_OPTION = 0x0867
EVENT_CONFIG_FIELDS: dict[int, str] = {
    0x6C70: "CompressedSetEventInfos",
    0x8F12: "CompressedPeriodEventInfos",
    0xD085: "CompressedEventNoticeInfos",
    0x7EAE: "CompressedSetPopStageInfos",
    0xAF4D: "CompressedNpcRenderInfos",
}
OPCODE_PERIOD_EVENT_INFOS = 0x8F12
EVENT_CONFIG_TYPE_TAG = 39913
EVENT_BUFFER_TYPE_TAG = 14652


class RawLzmaError(ValueError):
    """Raised when a raw LZMA payload or protocol wrapper fails validation or decoding."""


class LzmaBombError(RawLzmaError):
    """Raised when a compressed payload violates the 4 MiB output or 64x expansion limit."""


def opcode_hash16(name: str) -> int:
    acc = 0
    for ch in name:
        acc = (ord(ch) % 31 + acc * 31) % 64000000
    return acc & 0xFFFF


@dataclass(frozen=True)
class LzmaProperties:
    lc: int
    lp: int
    pb: int
    dict_size: int

    def __post_init__(self) -> None:
        valid_bits = (
            self.lc >= 0
            and self.lp >= 0
            and self.lc + self.lp <= 4
            and 0 <= self.pb <= 4
            and 4096 <= self.dict_size <= DEFAULT_MAX_DICTIONARY_BYTES
        )
        if not valid_bits:
            raise RawLzmaError(
                f"Unsupported LZMA properties: lc={self.lc}, lp={self.lp}, "
                f"pb={self.pb}, dict_size={self.dict_size}"
            )

    def encode(self) -> bytes:
        prop_byte = (self.pb * 5 + self.lp) * 9 + self.lc
        return struct.pack("<BI", prop_byte, self.dict_size)

    @classmethod
    def decode(cls, raw_5b: bytes) -> LzmaProperties:
        if len(raw_5b) != 5:
            raise RawLzmaError(f"LZMA properties require 5 bytes, got {len(raw_5b)}")
        prop_byte, dict_size = struct.unpack("<BI", raw_5b)
        if prop_byte >= 225 or dict_size > DEFAULT_MAX_DICTIONARY_BYTES:
            raise RawLzmaError(
                f"Invalid LZMA property block: prop=0x{prop_byte:02X}, dict={dict_size}"
            )
        return cls(
            lc=prop_byte % 9,
            lp=(prop_byte // 9) % 5,
            pb=prop_byte // 45,
            dict_size=dict_size,
        )

    def to_filter(self) -> list[dict[str, int]]:
        return [
            {
                "id": lzma.FILTER_LZMA1,
                "lc": self.lc,
                "lp": self.lp,
                "pb": self.pb,
                "dict_size": self.dict_size,
            }
        ]


DEFAULT_ACCOUNT_OPTION_PROPS = LzmaProperties(lc=3, lp=0, pb=2, dict_size=16384)


@dataclass(frozen=True)
class DecodedLzmaPayload:
    opcode_id: int
    view: str
    field_name: str
    plaintext: bytes
    compressed_len: int
    raw_len: int
    properties: LzmaProperties
    metadata: dict[str, object]


def is_lzma_opcode(opcode_id: int) -> bool:
    return opcode_id == OPCODE_ACCOUNT_OPTION or opcode_id in EVENT_CONFIG_FIELDS


def compress_raw_lzma(
    plaintext: bytes,
    props: LzmaProperties = DEFAULT_ACCOUNT_OPTION_PROPS,
) -> bytes:
    if len(plaintext) > MAX_BYTES:
        raise RawLzmaError(f"Plaintext size exceeds 64 MiB limit: {len(plaintext)}")
    try:
        return lzma.compress(plaintext, format=lzma.FORMAT_RAW, filters=props.to_filter())
    except lzma.LZMAError as exc:
        raise RawLzmaError(f"Cannot compress raw LZMA payload: {exc}") from exc


def _validate_limits(
    compressed: bytes,
    expected_output_bytes: int | None,
    max_output_bytes: int,
    max_expansion_ratio: int,
) -> None:
    if not 0 <= max_output_bytes <= MAX_BYTES:
        raise RawLzmaError(f"Invalid max_output_bytes: {max_output_bytes}")
    if max_expansion_ratio <= 0:
        raise RawLzmaError(f"Invalid max_expansion_ratio: {max_expansion_ratio}")
    if not compressed or len(compressed) > MAX_BYTES:
        raise RawLzmaError(f"Invalid compressed LZMA payload length: {len(compressed)}")
    if expected_output_bytes is None:
        return
    if expected_output_bytes < 0:
        raise RawLzmaError(f"Negative expected_output_bytes: {expected_output_bytes}")
    if expected_output_bytes > max_output_bytes:
        raise LzmaBombError(
            f"Declared raw size {expected_output_bytes}B exceeds limit {max_output_bytes}B"
        )
    if (
        expected_output_bytes > MIN_RATIO_CHECK_BYTES
        and expected_output_bytes > len(compressed) * max_expansion_ratio
    ):
        ratio = expected_output_bytes / len(compressed)
        raise LzmaBombError(
            f"Declared expansion ratio {ratio:.2f}x exceeds limit {max_expansion_ratio}x "
            f"(comp={len(compressed)}B, raw={expected_output_bytes}B)"
        )


def _check_runtime_bomb(
    total_read: int,
    compressed_len: int,
    max_output_bytes: int,
    max_expansion_ratio: int,
) -> None:
    if total_read > max_output_bytes:
        raise LzmaBombError(
            f"Decompressed output {total_read}B exceeds limit {max_output_bytes}B"
        )
    if total_read > MIN_RATIO_CHECK_BYTES and total_read > compressed_len * max_expansion_ratio:
        ratio = total_read / compressed_len
        raise LzmaBombError(
            f"Runtime expansion ratio {ratio:.2f}x exceeds limit {max_expansion_ratio}x "
            f"(comp={compressed_len}B, out={total_read}B)"
        )


def _read_bounded_stream(
    decompressor: lzma.LZMADecompressor,
    compressed: bytes,
    max_output_bytes: int,
    max_expansion_ratio: int,
) -> bytes:
    output = bytearray()
    pending = compressed
    while not decompressor.eof:
        remaining = max_output_bytes - len(output)
        if remaining <= 0:
            break
        step = min(STREAM_CHUNK_BYTES, remaining)
        chunk = decompressor.decompress(pending, max_length=step)
        pending = b""
        if chunk:
            output.extend(chunk)
            _check_runtime_bomb(
                len(output), len(compressed), max_output_bytes, max_expansion_ratio
            )
        if not chunk and decompressor.needs_input:
            break
    extra = b"" if decompressor.eof else decompressor.decompress(pending, max_length=1)
    if extra:
        raise LzmaBombError(
            f"LZMA stream output exceeds allowed size {max_output_bytes}B (potential zip bomb)"
        )
    return bytes(output)


def _probe_raw_overflow(
    compressed: bytes,
    props: LzmaProperties,
    expected_output_bytes: int,
    max_output_bytes: int,
) -> bool:
    probe_limit = min(expected_output_bytes + 1, max_output_bytes + 1)
    decompressor = lzma.LZMADecompressor(format=lzma.FORMAT_RAW, filters=props.to_filter())
    produced = 0
    pending = compressed
    try:
        while not decompressor.eof and produced < probe_limit:
            step = min(STREAM_CHUNK_BYTES, probe_limit - produced)
            chunk = decompressor.decompress(pending, max_length=step)
            pending = b""
            produced += len(chunk)
            if not chunk and decompressor.needs_input:
                break
    except lzma.LZMAError:
        return False
    return produced > expected_output_bytes


def _read_sized_stream(
    compressed: bytes,
    props: LzmaProperties,
    expected_output_bytes: int,
    max_output_bytes: int,
    max_expansion_ratio: int,
) -> bytes:
    header = props.encode() + struct.pack("<Q", expected_output_bytes)
    decompressor = lzma.LZMADecompressor(format=lzma.FORMAT_ALONE)
    output = bytearray()
    pending = header + compressed
    while not decompressor.eof:
        remaining = expected_output_bytes - len(output)
        step = min(STREAM_CHUNK_BYTES, remaining) if remaining > 0 else 1
        chunk = decompressor.decompress(pending, max_length=step)
        pending = b""
        if chunk:
            output.extend(chunk)
            _check_runtime_bomb(
                len(output), len(compressed), max_output_bytes, max_expansion_ratio
            )
            if len(output) > expected_output_bytes:
                raise LzmaBombError(
                    f"LZMA stream output exceeds allowed size {expected_output_bytes}B (potential zip bomb)"
                )
        if not chunk and decompressor.needs_input:
            break
    if not decompressor.eof or len(output) != expected_output_bytes:
        raise RawLzmaError(
            f"LZMA output length {len(output)}B differs from expected {expected_output_bytes}B"
        )
    if decompressor.unused_data:
        raise RawLzmaError(
            f"Unread compressed suffix: {len(decompressor.unused_data)} trailing bytes"
        )
    return bytes(output)


def decompress_raw_lzma(
    compressed: bytes,
    props: LzmaProperties,
    expected_output_bytes: int | None,
    max_output_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
) -> bytes:
    if props.dict_size > DEFAULT_MAX_DICTIONARY_BYTES:
        raise RawLzmaError(
            f"LZMA dictionary size {props.dict_size}B exceeds limit {DEFAULT_MAX_DICTIONARY_BYTES}B"
        )
    _validate_limits(compressed, expected_output_bytes, max_output_bytes, max_expansion_ratio)
    if expected_output_bytes is not None:
        try:
            return _read_sized_stream(
                compressed, props, expected_output_bytes, max_output_bytes, max_expansion_ratio
            )
        except lzma.LZMAError as exc:
            if _probe_raw_overflow(compressed, props, expected_output_bytes, max_output_bytes):
                raise LzmaBombError(
                    f"LZMA stream output exceeds allowed size {expected_output_bytes}B (potential zip bomb)"
                ) from exc
            raise RawLzmaError(f"Cannot decode raw LZMA stream: {exc}") from exc
    decompressor = lzma.LZMADecompressor(format=lzma.FORMAT_RAW, filters=props.to_filter())
    try:
        plain = _read_bounded_stream(
            decompressor, compressed, max_output_bytes, max_expansion_ratio
        )
    except lzma.LZMAError as exc:
        raise RawLzmaError(f"Cannot decode raw LZMA stream: {exc}") from exc
    if decompressor.unused_data:
        raise RawLzmaError(
            f"Unread compressed suffix: {len(decompressor.unused_data)} trailing bytes"
        )
    return plain


def encode_account_option_0867(
    account_id: int,
    json_text: str,
    reset_flag: bool = False,
    option_index: int = 0,
    props: LzmaProperties = DEFAULT_ACCOUNT_OPTION_PROPS,
) -> bytes:
    plain = json_text.encode("utf-16-le")
    comp = compress_raw_lzma(plain, props)
    token = f"{base64.b64encode(comp).decode('ascii')}|{len(comp)}|{len(plain)}"
    token_bytes = token.encode("utf-8")
    return (
        struct.pack("<QH", account_id, len(token_bytes) + 1)
        + token_bytes
        + b"\x00"
        + struct.pack("<BI", 1 if reset_flag else 0, option_index)
    )


def _parse_0867_wire_fields(body: bytes) -> tuple[int, str, bool, int]:
    if len(body) < 16:
        raise RawLzmaError(f"0x0867 body too short: {len(body)}B")
    account_id, str_len = struct.unpack_from("<QH", body, 0)
    if str_len < 1 or 10 + str_len + 5 != len(body):
        raise RawLzmaError(
            f"0x0867 wire layout mismatch: str_len={str_len}, body_len={len(body)}"
        )
    str_end = 10 + str_len
    if body[str_end - 1] != 0:
        raise RawLzmaError("0x0867 narrow string missing trailing NUL byte")
    try:
        token = body[10 : str_end - 1].decode("utf-8")
    except UnicodeDecodeError as exc:
        raise RawLzmaError(f"0x0867 narrow string is not valid UTF-8: {exc}") from exc
    reset_u8, option_index = struct.unpack_from("<BI", body, str_end)
    return account_id, token, reset_u8 != 0, option_index


def decode_account_option_0867(
    body: bytes,
    max_output_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
    props: LzmaProperties = DEFAULT_ACCOUNT_OPTION_PROPS,
) -> DecodedLzmaPayload:
    account_id, token, reset_flag, option_index = _parse_0867_wire_fields(body)
    parts = token.split("|")
    if len(parts) != 3:
        raise RawLzmaError(f"0x0867 payload must have 3 '|'-delimited fields, got {len(parts)}")
    try:
        comp_bytes = base64.b64decode(parts[0], validate=True)
        declared_comp_len = int(parts[1])
        declared_raw_len = int(parts[2])
    except (binascii.Error, ValueError) as exc:
        raise RawLzmaError(f"0x0867 Base64/length header malformed: {exc}") from exc
    if len(comp_bytes) != declared_comp_len:
        raise RawLzmaError(
            f"0x0867 compLen mismatch: header={declared_comp_len}B, decoded={len(comp_bytes)}B"
        )
    plain = decompress_raw_lzma(
        comp_bytes, props, declared_raw_len, max_output_bytes, max_expansion_ratio
    )
    return DecodedLzmaPayload(
        opcode_id=OPCODE_ACCOUNT_OPTION,
        view="lzma_plain",
        field_name="AccountOptionJsonUtf16Le",
        plaintext=plain,
        compressed_len=len(comp_bytes),
        raw_len=len(plain),
        properties=props,
        metadata={
            "account_id": account_id,
            "reset": reset_flag,
            "option_index": option_index,
        },
    )


def encode_event_config(
    opcode_id: int,
    plaintext: bytes,
    props: LzmaProperties = DEFAULT_ACCOUNT_OPTION_PROPS,
    period_elapsed_days: int | None = None,
) -> bytes:
    field_name = EVENT_CONFIG_FIELDS.get(opcode_id)
    if field_name is None:
        raise RawLzmaError(f"Unsupported event config opcode 0x{opcode_id:04X}")
    comp = compress_raw_lzma(plaintext, props)
    buf = (
        struct.pack(
            "<HHHHI",
            opcode_hash16(field_name),
            EVENT_CONFIG_TYPE_TAG,
            opcode_hash16("Buffer"),
            EVENT_BUFFER_TYPE_TAG,
            len(comp),
        )
        + comp
        + struct.pack("<II", len(comp), len(plaintext))
        + props.encode()
    )
    if opcode_id == OPCODE_PERIOD_EVENT_INFOS and period_elapsed_days is not None:
        buf += struct.pack("<I", period_elapsed_days)
    return buf


def decode_event_config(
    opcode_id: int,
    body: bytes,
    max_output_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
) -> DecodedLzmaPayload:
    field_name = EVENT_CONFIG_FIELDS.get(opcode_id)
    if field_name is None:
        raise RawLzmaError(f"Unsupported event config opcode 0x{opcode_id:04X}")
    if len(body) < 25:
        raise RawLzmaError(f"Event config 0x{opcode_id:04X} body too short: {len(body)}B")
    field_tag, type_tag, buf_tag, buf_type_tag, comp_len = struct.unpack_from("<HHHHI", body, 0)
    if field_tag != opcode_hash16(field_name) or type_tag != EVENT_CONFIG_TYPE_TAG:
        raise RawLzmaError(f"Event config 0x{opcode_id:04X} outer field/type tag mismatch")
    if buf_tag != opcode_hash16("Buffer") or buf_type_tag != EVENT_BUFFER_TYPE_TAG:
        raise RawLzmaError(f"Event config 0x{opcode_id:04X} Buffer field/type tag mismatch")
    tail_offset = 12 + comp_len
    if tail_offset + 13 > len(body):
        raise RawLzmaError(f"Event config 0x{opcode_id:04X} truncated compressed block")
    comp_bytes = body[12:tail_offset]
    comp_len_dup, raw_len = struct.unpack_from("<II", body, tail_offset)
    if comp_len_dup != comp_len:
        raise RawLzmaError(
            f"Event config 0x{opcode_id:04X} compLen mismatch: {comp_len} vs {comp_len_dup}"
        )
    props = LzmaProperties.decode(body[tail_offset + 8 : tail_offset + 13])
    meta: dict[str, object] = {}
    remaining = len(body) - (tail_offset + 13)
    if opcode_id == OPCODE_PERIOD_EVENT_INFOS and remaining == 4:
        meta["period_elapsed_days"] = struct.unpack_from("<I", body, tail_offset + 13)[0]
    elif remaining != 0:
        raise RawLzmaError(
            f"Event config 0x{opcode_id:04X} has {remaining} unexpected trailing bytes"
        )
    plain = decompress_raw_lzma(
        comp_bytes, props, raw_len, max_output_bytes, max_expansion_ratio
    )
    return DecodedLzmaPayload(
        opcode_id=opcode_id,
        view="lzma_plain",
        field_name=field_name,
        plaintext=plain,
        compressed_len=comp_len,
        raw_len=len(plain),
        properties=props,
        metadata=meta,
    )


def extract_lzma_plaintext(
    opcode_id: int,
    body: bytes,
    max_output_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
) -> DecodedLzmaPayload | None:
    if opcode_id == OPCODE_ACCOUNT_OPTION:
        return decode_account_option_0867(body, max_output_bytes, max_expansion_ratio)
    if opcode_id in EVENT_CONFIG_FIELDS:
        return decode_event_config(opcode_id, body, max_output_bytes, max_expansion_ratio)
    return None
