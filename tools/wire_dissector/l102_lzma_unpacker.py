# 【模块职责】实现 6 字节帧头校验、0x73DE 容器安全解包与防炸弹无头 Raw LZMA 流式解压。
# 【上游入口与下游输出】离线抓包分析器调用 unpack_stream 或载荷解码函数，输出还原帧与精确偏移错误码。
# 【线程模型与不变量】无全局可变状态；单次解压严格受 4 MiB 与 64x 上限约束，异常帧永不抛未捕获异常中断流。
# 【安全修改指南】修改容器扫描或 LZMA 边界校验后运行 unittest 验证 tools/wire_dissector/test_l102_lzma_unpacker.py。

"""双层 0x73DE 容器校验与防炸弹 Raw LZMA 流式解包器（零外部依赖）。"""

from __future__ import annotations

import base64
import binascii
from dataclasses import dataclass, field
import lzma
from pathlib import Path
import struct

HEADER_LEN = 6
MIN_FRAME_LEN = 6
MAX_FRAME_LEN = 65535
MIN_CONTAINER_LEN = 12

HASH_NETSTREAM = 0x55E0
HASH_COMPRESSED = 0x73DE
HASH_ADDITIONAL = 0xFCAA
KNOWN_STREAM_HASHES = frozenset({HASH_NETSTREAM, HASH_COMPRESSED, HASH_ADDITIONAL})
OP_HEARTBEAT = 0x0237

DEFAULT_MAX_DECOMPRESS_BYTES = 4 * 1024 * 1024
DEFAULT_MAX_EXPANSION_RATIO = 64
MIN_RATIO_CHECK_BYTES = 4096
MIN_LZMA_DICT_SIZE = 4096
MAX_LZMA_DICT_SIZE = 4 * 1024 * 1024
STREAM_CHUNK_BYTES = 8192

EVENT_CONFIG_TYPE_TAG = 39913
EVENT_CONFIG_BUFFER_MAGIC = 14652
EVENT_CONFIG_OPCODES: dict[int, str] = {
    0x6C70: "CompressedSetEventInfos",
    0x8F12: "CompressedPeriodEventInfos",
    0xD085: "CompressedEventNoticeInfos",
    0x7EAE: "CompressedSetPopStageInfos",
    0xAF4D: "CompressedNpcRenderInfos",
}
EVENT_PERIOD_OPCODE = 0x8F12

OP_ACCOUNT_OPTION_S2C = 0x0867
OP_ACCOUNT_OPTION_C2S = 0x80EA
LOBBY_PREF_OPCODES = frozenset({OP_ACCOUNT_OPTION_S2C, OP_ACCOUNT_OPTION_C2S})

ERR_TRUNCATED_FRAME = "ERR_TRUNCATED_FRAME"
ERR_INVALID_FRAME_LEN = "ERR_INVALID_FRAME_LEN"
ERR_UNKNOWN_STREAM_HASH = "ERR_UNKNOWN_STREAM_HASH"
ERR_LZMA_BOMB_LIMIT = "ERR_LZMA_BOMB_LIMIT"
ERR_LZMA_PROPS_INVALID = "ERR_LZMA_PROPS_INVALID"
ERR_LZMA_CORRUPT = "ERR_LZMA_CORRUPT"

DEFAULT_OPCODES_CSV = Path(__file__).resolve().parents[2] / "server-source/src/main/resources/opcodes.csv"


@dataclass(frozen=True)
class FrameError:
    error_code: str
    stream_offset: int
    message: str
    declared_len: int | None = None
    available_len: int | None = None


class LzmaUnpackError(Exception):
    def __init__(self, error_code: str, stream_offset: int, message: str) -> None:
        super().__init__(message)
        self.frame_error = FrameError(error_code, stream_offset, message)


@dataclass(frozen=True)
class LzmaProperties:
    lc: int
    lp: int
    pb: int
    dict_size: int

    def encode(self) -> bytes:
        prop_byte = (self.pb * 5 + self.lp) * 9 + self.lc
        return struct.pack("<BI", prop_byte, self.dict_size)

    def to_filter(self) -> dict[str, int]:
        return {
            "id": lzma.FILTER_LZMA1,
            "lc": self.lc,
            "lp": self.lp,
            "pb": self.pb,
            "dict_size": self.dict_size,
        }


LOBBY_PREF_PROPS = LzmaProperties(lc=3, lp=0, pb=2, dict_size=16384)


@dataclass(frozen=True)
class LzmaDecodeResult:
    ok: bool
    format_kind: str
    raw_payload: bytes
    compressed_len: int
    declared_raw_len: int
    properties: LzmaProperties | None
    trailing_bytes: bytes = b""
    error: FrameError | None = None


@dataclass(frozen=True)
class UnpackedFrame:
    stream_offset: int
    total_length: int
    stream_hash: int
    outer_opcode: int
    opcode: int
    body: bytes
    unwrapped_container: bool = False
    inner_offset: int | None = None
    container_false_positive: bool = False
    lzma_result: LzmaDecodeResult | None = None


@dataclass
class StreamParseResult:
    frames: list[UnpackedFrame] = field(default_factory=list)
    errors: list[FrameError] = field(default_factory=list)
    bytes_consumed: int = 0


def opcode_hash16(name: str) -> int:
    """复刻 OpcodeHash.hash16，用于核验 EventConfiguration 字段标签。"""
    acc = 0
    for ch in name:
        acc = (ord(ch) % 31 + acc * 31) % 64000000
    return acc & 0xFFFF


BUFFER_FIELD_TAG = opcode_hash16("Buffer")


class OpcodeCatalog:
    """按方向索引 opcodes.csv 的只读目录，供 0x73DE 容器解包做合法性校验。"""

    def __init__(
        self,
        c2s: frozenset[int] = frozenset(),
        s2c: frozenset[int] = frozenset(),
        other: frozenset[int] = frozenset(),
    ) -> None:
        self.c2s = c2s
        self.s2c = s2c
        self.all_opcodes = c2s | s2c | other

    @classmethod
    def load_csv(cls, path: Path | str | None = None) -> OpcodeCatalog:
        csv_path = Path(path) if path is not None else DEFAULT_OPCODES_CSV
        buckets: dict[str, set[int]] = {"C2S": set(), "S2C": set(), "OTHER": set()}
        with csv_path.open("r", encoding="utf-8") as handle:
            for raw_line in handle:
                parsed = _parse_opcode_csv_row(raw_line)
                if parsed is not None:
                    opcode, direction = parsed
                    key = direction if direction in ("C2S", "S2C") else "OTHER"
                    buckets[key].add(opcode)
        return cls(frozenset(buckets["C2S"]), frozenset(buckets["S2C"]), frozenset(buckets["OTHER"]))

    def contains(self, opcode: int, direction: str | None = None) -> bool:
        if direction is None:
            return opcode in self.all_opcodes
        norm = direction.upper()
        if norm == "C2S":
            return opcode in self.c2s
        if norm == "S2C":
            return opcode in self.s2c
        return opcode in self.all_opcodes


def _parse_opcode_csv_row(raw_line: str) -> tuple[int, str] | None:
    line = raw_line.strip()
    if not line or line.startswith("#"):
        return None
    fields = line.split(",", 4)
    if len(fields) < 2:
        return None
    code_text = fields[0].strip()
    if not code_text or code_text.upper() == "TBD":
        return None
    opcode = int(code_text, 0)
    if opcode < 0 or opcode > MAX_FRAME_LEN:
        return None
    direction = fields[2].strip().upper() if len(fields) > 2 else ""
    return opcode, direction


def parse_lzma_properties(raw: bytes, stream_offset: int = 0) -> LzmaProperties:
    """严格校验 5 字节 Raw LZMA 属性块，非法参数在调用 lzma 前立即拦截。"""
    if len(raw) != 5:
        raise LzmaUnpackError(ERR_LZMA_PROPS_INVALID, stream_offset, f"LZMA 属性块必须为 5 字节，实际 {len(raw)}")
    prop_byte, dict_size = struct.unpack("<BI", raw)
    if prop_byte >= 225:
        raise LzmaUnpackError(ERR_LZMA_PROPS_INVALID, stream_offset, f"非法 LZMA propByte={prop_byte}")
    lc = prop_byte % 9
    lp = (prop_byte // 9) % 5
    pb = prop_byte // 45
    if lc + lp > 4 or pb > 4:
        raise LzmaUnpackError(ERR_LZMA_PROPS_INVALID, stream_offset, f"非法 LZMA 参数 lc={lc}, lp={lp}, pb={pb}")
    if dict_size < MIN_LZMA_DICT_SIZE or dict_size > MAX_LZMA_DICT_SIZE:
        raise LzmaUnpackError(ERR_LZMA_PROPS_INVALID, stream_offset, f"非法 LZMA 字典大小 dict_size={dict_size}")
    return LzmaProperties(lc=lc, lp=lp, pb=pb, dict_size=dict_size)


def unwrap_0x73de_container(
    frame: bytes,
    catalog: OpcodeCatalog,
    direction: str | None = None,
    stream_offset: int = 0,
) -> tuple[int | None, bytes | None, int | None, bool, FrameError | None]:
    """严格对齐 c76e293b7 FrameCodec.unwrapContainer 解包固定偏移 6 的 0x73DE 容器。"""
    if len(frame) < HEADER_LEN:
        return None, None, None, False, FrameError(
            ERR_TRUNCATED_FRAME, stream_offset, f"0x73DE 帧头截断，仅 {len(frame)} 字节", None, len(frame)
        )
    outer_len, stream_hash, outer_opcode = struct.unpack_from("<HHH", frame, 0)
    if stream_hash != HASH_COMPRESSED or outer_opcode == OP_HEARTBEAT:
        return None, None, None, False, None
    if outer_len != len(frame):
        code = ERR_TRUNCATED_FRAME if len(frame) < outer_len else ERR_INVALID_FRAME_LEN
        return None, None, None, False, FrameError(
            code, stream_offset, f"0x73DE 外层长度不匹配: declared={outer_len}, actual={len(frame)}", outer_len, len(frame)
        )
    if len(frame) < MIN_CONTAINER_LEN:
        return None, None, None, False, FrameError(
            ERR_INVALID_FRAME_LEN, stream_offset, f"0x73DE 容器长度 {len(frame)} 小于最小长度 {MIN_CONTAINER_LEN}", outer_len, len(frame)
        )
    inner_len, inner_hash, inner_opcode = struct.unpack_from("<HHH", frame, HEADER_LEN)
    inner_offset = stream_offset + HEADER_LEN
    inner_available = len(frame) - HEADER_LEN
    if inner_hash != HASH_NETSTREAM:
        return None, None, HEADER_LEN, False, FrameError(
            ERR_UNKNOWN_STREAM_HASH, inner_offset, f"0x73DE 偏移 6 内层流哈希非法: 0x{inner_hash:04X}", inner_len, inner_available
        )
    if inner_len < MIN_FRAME_LEN or HEADER_LEN + inner_len != len(frame):
        return None, None, HEADER_LEN, False, FrameError(
            ERR_INVALID_FRAME_LEN, inner_offset, f"0x73DE 偏移 6 内层帧长未闭合: inner_len={inner_len}, expected={inner_available}", inner_len, inner_available
        )
    if not catalog.contains(inner_opcode, direction):
        return None, None, HEADER_LEN, True, None
    return inner_opcode, frame[MIN_CONTAINER_LEN:], HEADER_LEN, False, None


def _validate_lzma_limits(
    comp_len: int,
    declared_raw_len: int,
    stream_offset: int,
    max_decompress_bytes: int,
    max_expansion_ratio: int,
) -> None:
    if max_expansion_ratio <= 0:
        raise LzmaUnpackError(ERR_LZMA_BOMB_LIMIT, stream_offset, f"非法膨胀比上限 {max_expansion_ratio}")
    if declared_raw_len < 0:
        raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, f"非法原始长度 {declared_raw_len}")
    if declared_raw_len > max_decompress_bytes:
        raise LzmaUnpackError(ERR_LZMA_BOMB_LIMIT, stream_offset, f"声明解压长度 {declared_raw_len} 超过上限 {max_decompress_bytes}")
    if comp_len <= 0:
        code = ERR_LZMA_BOMB_LIMIT if declared_raw_len > 0 else ERR_LZMA_CORRUPT
        raise LzmaUnpackError(code, stream_offset, f"非法压缩长度 {comp_len}")
    if declared_raw_len > MIN_RATIO_CHECK_BYTES and declared_raw_len > comp_len * max_expansion_ratio:
        raise LzmaUnpackError(
            ERR_LZMA_BOMB_LIMIT,
            stream_offset,
            f"膨胀比超限 raw={declared_raw_len}, comp={comp_len}, max_ratio={max_expansion_ratio}",
        )


def _drain_decompressor(
    decompressor: lzma.LZMADecompressor,
    chunk: bytes,
    out: bytearray,
    declared_raw_len: int,
    max_expanded_bytes: int,
    chunk_size: int,
    stream_offset: int,
) -> None:
    pending = chunk
    while True:
        remaining = declared_raw_len - len(out)
        step_limit = min(chunk_size, remaining + 1)
        try:
            piece = decompressor.decompress(pending, max_length=step_limit)
        except lzma.LZMAError as exc:
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, f"LZMA 流损坏: {exc}") from exc
        pending = b""
        out.extend(piece)
        if len(out) > declared_raw_len:
            raise LzmaUnpackError(ERR_LZMA_BOMB_LIMIT, stream_offset, f"实际解压输出超过声明上限 {declared_raw_len}")
        if len(out) > MIN_RATIO_CHECK_BYTES and len(out) > max_expanded_bytes:
            raise LzmaUnpackError(
                ERR_LZMA_BOMB_LIMIT, stream_offset, f"流式解压膨胀比超限 out={len(out)}, max={max_expanded_bytes}"
            )
        if decompressor.eof or decompressor.needs_input:
            return


def decompress_raw_lzma_stream(
    compressed: bytes,
    props: LzmaProperties,
    declared_raw_len: int,
    stream_offset: int = 0,
    max_decompress_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
    chunk_size: int = STREAM_CHUNK_BYTES,
) -> bytes:
    """使用 FORMAT_RAW 与 max_length 分块流式解压无头 Raw LZMA，防压缩炸弹。"""
    if props.dict_size < MIN_LZMA_DICT_SIZE or props.dict_size > MAX_LZMA_DICT_SIZE:
        raise LzmaUnpackError(ERR_LZMA_PROPS_INVALID, stream_offset, f"非法 LZMA 字典大小 dict_size={props.dict_size}")
    _validate_lzma_limits(len(compressed), declared_raw_len, stream_offset, max_decompress_bytes, max_expansion_ratio)
    max_expanded_bytes = len(compressed) * max_expansion_ratio
    decompressor = lzma.LZMADecompressor(format=lzma.FORMAT_RAW, filters=[props.to_filter()])
    out = bytearray()
    for pos in range(0, len(compressed), chunk_size):
        end_offset = min(pos + chunk_size, len(compressed))
        chunk = compressed[pos:end_offset]
        _drain_decompressor(
            decompressor, chunk, out, declared_raw_len, max_expanded_bytes, chunk_size, stream_offset
        )
        if decompressor.eof:
            if decompressor.unused_data or end_offset != len(compressed):
                trailing_len = len(decompressor.unused_data) + (len(compressed) - end_offset)
                raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, f"LZMA 末尾存在未消费尾字节 ({trailing_len}B)")
            break
    if len(out) != declared_raw_len:
        raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, f"解压实际长度 {len(out)} 与声明 {declared_raw_len} 不一致")
    if decompressor.unused_data:
        raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, f"LZMA 末尾存在未消费尾字节 ({len(decompressor.unused_data)}B)")
    return bytes(out)


def _lzma_fail(format_kind: str, err: FrameError, props: LzmaProperties | None = None) -> LzmaDecodeResult:
    return LzmaDecodeResult(False, format_kind, b"", 0, 0, props, b"", err)


def _locate_event_buffer_offset(opcode: int, body: bytes, stream_offset: int) -> int:
    if len(body) >= 2 and struct.unpack_from("<H", body, 0)[0] == EVENT_CONFIG_BUFFER_MAGIC:
        return 0
    if len(body) < 8:
        raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "EventConfiguration 载荷长度不足")
    field_tag, type_tag, buf_tag, magic = struct.unpack_from("<HHHH", body, 0)
    expected_field = EVENT_CONFIG_OPCODES.get(opcode)
    expected_tag = opcode_hash16(expected_field) if expected_field is not None else None
    valid = (
        type_tag == EVENT_CONFIG_TYPE_TAG
        and buf_tag == BUFFER_FIELD_TAG
        and magic == EVENT_CONFIG_BUFFER_MAGIC
        and (expected_tag is None or field_tag == expected_tag)
    )
    if not valid:
        raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "EventConfiguration 二进制封装魔数不匹配")
    return 6


def decode_event_config_lzma(
    opcode: int,
    body: bytes,
    stream_offset: int = 0,
    max_decompress_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
) -> LzmaDecodeResult:
    """解析 EventConfigurationCodec（5 个事件配置包）无头 Raw LZMA 封装。"""
    try:
        offset = _locate_event_buffer_offset(opcode, body, stream_offset)
        if offset + 6 > len(body):
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "EventConfiguration 缺少 compLen")
        comp_len = struct.unpack_from("<I", body, offset + 2)[0]
        comp_start = offset + 6
        comp_end = comp_start + comp_len
        if comp_end + 13 > len(body):
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "EventConfiguration 压缩块截断")
        comp_bytes = body[comp_start:comp_end]
        comp_len_dup, raw_len = struct.unpack_from("<II", body, comp_end)
        if comp_len_dup != comp_len:
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, f"compLen 重复字段不一致 ({comp_len} != {comp_len_dup})")
        props_raw = body[comp_end + 8 : comp_end + 13]
        trailing = body[comp_end + 13 :]
        expected_tail = 4 if opcode == EVENT_PERIOD_OPCODE else 0
        if len(trailing) not in (0, expected_tail):
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, f"EventConfiguration 尾部多余字节 ({len(trailing)}B)")
        props = parse_lzma_properties(props_raw, stream_offset)
        raw_payload = decompress_raw_lzma_stream(
            comp_bytes, props, raw_len, stream_offset, max_decompress_bytes, max_expansion_ratio
        )
        return LzmaDecodeResult(True, "event_configuration", raw_payload, comp_len, raw_len, props, trailing)
    except LzmaUnpackError as exc:
        return _lzma_fail("event_configuration", exc.frame_error)


def _extract_lobby_pref_envelope(opcode: int, body: bytes, stream_offset: int) -> tuple[str, bytes]:
    if opcode == OP_ACCOUNT_OPTION_C2S:
        if len(body) < 4:
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "0x80EA 载荷过短")
        text_len = struct.unpack_from("<H", body, 0)[0]
        if text_len < 2 or 2 + text_len != len(body) or body[-1] != 0:
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "0x80EA 长度或 NUL 终止符非法")
        raw_text, trailing = body[2 : 2 + text_len - 1], b""
    else:
        if len(body) < 17:
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "0x0867 载荷过短")
        text_len = struct.unpack_from("<H", body, 8)[0]
        text_end = 10 + text_len
        if text_len < 2 or text_end + 5 != len(body) or body[text_end - 1] != 0:
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "0x0867 长度或 NUL 终止符非法")
        raw_text, trailing = body[10 : text_end - 1], body[text_end:]
    try:
        return raw_text.decode("ascii"), trailing
    except UnicodeDecodeError as exc:
        raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "账号选项封装非 ASCII 文本") from exc


def decode_lobby_preference_lzma(
    opcode: int,
    body: bytes,
    stream_offset: int = 0,
    max_decompress_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
) -> LzmaDecodeResult:
    """解析 LobbyPreferenceData / LoginProtocolCodec（0x0867 / 0x80EA）Base64 Raw LZMA。"""
    try:
        envelope, trailing = _extract_lobby_pref_envelope(opcode, body, stream_offset)
        parts = envelope.split("|")
        if len(parts) != 3:
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, "账号选项封装必须为 b64|compLen|rawLen 三段")
        try:
            comp_bytes = base64.b64decode(parts[0], validate=True)
            comp_len, raw_len = int(parts[1]), int(parts[2])
        except (binascii.Error, ValueError) as exc:
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, f"账号选项 Base64 或长度字段非法: {exc}") from exc
        if comp_len <= 0 or comp_len != len(comp_bytes):
            raise LzmaUnpackError(ERR_LZMA_CORRUPT, stream_offset, f"账号选项 compLen 不匹配 ({comp_len} != {len(comp_bytes)})")
        raw_payload = decompress_raw_lzma_stream(
            comp_bytes, LOBBY_PREF_PROPS, raw_len, stream_offset, max_decompress_bytes, max_expansion_ratio
        )
        return LzmaDecodeResult(True, "lobby_preference", raw_payload, comp_len, raw_len, LOBBY_PREF_PROPS, trailing)
    except LzmaUnpackError as exc:
        return _lzma_fail("lobby_preference", exc.frame_error, LOBBY_PREF_PROPS)


def decode_lzma_payload(
    opcode: int,
    body: bytes,
    stream_offset: int = 0,
    max_decompress_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
) -> LzmaDecodeResult | None:
    """按 opcode 自动分派两套 Raw LZMA 解码器，非 LZMA 包返回 None。"""
    if opcode in EVENT_CONFIG_OPCODES:
        return decode_event_config_lzma(opcode, body, stream_offset, max_decompress_bytes, max_expansion_ratio)
    if opcode in LOBBY_PREF_OPCODES:
        return decode_lobby_preference_lzma(opcode, body, stream_offset, max_decompress_bytes, max_expansion_ratio)
    return None


def _validate_next_frame(
    view: memoryview,
    pos: int,
    base_offset: int,
) -> tuple[tuple[int, int, int] | None, FrameError | None]:
    available = len(view) - pos
    stream_offset = base_offset + pos
    if available < HEADER_LEN:
        return None, FrameError(ERR_TRUNCATED_FRAME, stream_offset, f"帧头截断，仅剩 {available} 字节", None, available)
    total_len, stream_hash, outer_opcode = struct.unpack_from("<HHH", view, pos)
    if total_len < MIN_FRAME_LEN:
        return None, FrameError(ERR_INVALID_FRAME_LEN, stream_offset, f"非法帧长 {total_len}", total_len, available)
    if stream_hash not in KNOWN_STREAM_HASHES:
        return None, FrameError(ERR_UNKNOWN_STREAM_HASH, stream_offset, f"未知流哈希 0x{stream_hash:04X}", total_len, available)
    if available < total_len:
        return None, FrameError(ERR_TRUNCATED_FRAME, stream_offset, f"半包截断，声明 {total_len} 但仅剩 {available}", total_len, available)
    return (total_len, stream_hash, outer_opcode), None


def _decode_single_frame(
    frame_bytes: bytes,
    stream_offset: int,
    header: tuple[int, int, int],
    catalog: OpcodeCatalog,
    direction: str | None,
    decode_lzma: bool,
    max_decompress_bytes: int,
    max_expansion_ratio: int,
) -> tuple[UnpackedFrame, FrameError | None]:
    total_len, stream_hash, outer_opcode = header
    inner_op, inner_body, inner_off, false_pos, container_err = unwrap_0x73de_container(
        frame_bytes, catalog, direction, stream_offset
    )
    unwrapped = inner_op is not None and inner_body is not None
    eff_opcode = inner_op if unwrapped else outer_opcode
    eff_body = inner_body if unwrapped else frame_bytes[HEADER_LEN:]
    lzma_res = (
        decode_lzma_payload(eff_opcode, eff_body, stream_offset, max_decompress_bytes, max_expansion_ratio)
        if decode_lzma and container_err is None
        else None
    )
    return (
        UnpackedFrame(
            stream_offset, total_len, stream_hash, outer_opcode, eff_opcode,
            eff_body, unwrapped, inner_off, false_pos, lzma_res,
        ),
        container_err,
    )


def unpack_stream(
    data: bytes | bytearray | memoryview,
    catalog: OpcodeCatalog | None = None,
    direction: str | None = None,
    base_offset: int = 0,
    decode_lzma: bool = True,
    max_decompress_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
) -> StreamParseResult:
    """流式解包整个会话字节流，完成帧头校验、0x73DE 解包与 Raw LZMA 防炸弹解压。"""
    active_catalog = catalog if catalog is not None else OpcodeCatalog.load_csv()
    view = memoryview(data)
    result = StreamParseResult()
    pos = 0
    while pos < len(view):
        header, err = _validate_next_frame(view, pos, base_offset)
        if err is not None or header is None:
            if err is not None:
                result.errors.append(err)
            break
        total_len = header[0]
        stream_offset = base_offset + pos
        frame_bytes = bytes(view[pos : pos + total_len])
        pos += total_len
        unpacked, container_err = _decode_single_frame(
            frame_bytes, stream_offset, header, active_catalog, direction, decode_lzma, max_decompress_bytes, max_expansion_ratio
        )
        if container_err is not None:
            result.errors.append(container_err)
        if unpacked.lzma_result is not None and not unpacked.lzma_result.ok and unpacked.lzma_result.error is not None:
            result.errors.append(unpacked.lzma_result.error)
        result.frames.append(unpacked)
    result.bytes_consumed = pos
    return result
