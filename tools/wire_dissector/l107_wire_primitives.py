# 【模块职责】提供 L107 协议帧头编解码、字段哈希、UTF-16LE 字符串读写与 CRC-16/IBM 尾标计算。
# 【上游入口与下游输出】供 l107_mask_engine 与 l107_session_backfill 调用；严格对齐 FrameCodec、OpcodeHash 与 NativeRequestEnvelope。
# 【线程模型与不变量】纯函数无可变全局状态（CRC 表启动后只读）；帧总长、流哈希与尾标字节序与服务端字节级一致。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改哈希、帧头或 CRC 多项式后，必须复跑 l107_test_suite.py 并与 Java NativeRequestEnvelope 对照。
"""Wire-level primitives matching org.jfzr.protocol.{FrameCodec,OpcodeHash,LoginProtocolCodec,NativeRequestEnvelope}."""

from __future__ import annotations

from datetime import datetime
import hashlib
import struct

FRAME_HEADER_LEN = 6
HASH_NETSTREAM = 0x55E0  # 21984
HASH_COMPRESSED = 0x73DE  # 29662
HASH_ADDITIONAL = 0xFCAA  # 64682
KNOWN_STREAM_HASHES = frozenset((HASH_NETSTREAM, HASH_COMPRESSED, HASH_ADDITIONAL))
DATETIME_TYPE_TAG = 30425  # hash16("Apple::DateTime")
TRAILER_BYTES = 3

APPLE_EPOCH = datetime(1400, 1, 1, 0, 0, 0)
_HASH_MULT = 31
_HASH_MOD = 64000000


def _build_crc16_ibm_table() -> tuple[int, ...]:
    table: list[int] = []
    for i in range(256):
        val = i << 8
        for _ in range(8):
            xor_mask = 0x8005 if (val & 0x8000) else 0
            val = ((val << 1) ^ xor_mask) & 0xFFFF
        table.append(val)
    return tuple(table)


CRC16_IBM_TABLE = _build_crc16_ibm_table()


def hash_name(name: str) -> int:
    """Exact port of org.jfzr.protocol.OpcodeHash.hash(String)."""
    identifier = 0
    for ch in name:
        identifier = (ord(ch) % _HASH_MULT + identifier * _HASH_MULT) % _HASH_MOD
    return identifier


def hash16(name: str) -> int:
    """Exact port of org.jfzr.protocol.OpcodeHash.hash16(String)."""
    return hash_name(name) & 0xFFFF


def opcode_of(full_name: str) -> int:
    """Exact port of org.jfzr.protocol.OpcodeHash.of(String)."""
    digest = hashlib.md5(full_name.encode("utf-8")).hexdigest().lower()
    return hash16(digest)


def apple_microseconds(dt: datetime) -> int:
    """Exact port of LoginProtocolCodec.appleMicroseconds(LocalDateTime)."""
    naive = dt.replace(tzinfo=None)
    delta = naive - APPLE_EPOCH
    return (delta.days * 86400 + delta.seconds) * 1_000_000 + delta.microseconds


def parse_frame(frame: bytes) -> tuple[int, int, int, bytes]:
    """Parse a 6-byte wire frame into (total_len, stream_hash, opcode, body)."""
    if len(frame) < FRAME_HEADER_LEN:
        raise ValueError(f"Frame shorter than 6-byte header: {len(frame)}")
    total_len, stream_hash, opcode = struct.unpack_from("<HHH", frame, 0)
    if total_len != len(frame):
        raise ValueError(f"Frame length mismatch: header={total_len}, actual={len(frame)}")
    if stream_hash not in KNOWN_STREAM_HASHES:
        raise ValueError(f"Unknown stream hash: 0x{stream_hash:04X}")
    return total_len, stream_hash, opcode, frame[FRAME_HEADER_LEN:]


def build_frame(opcode: int, body: bytes, stream_hash: int = HASH_NETSTREAM) -> bytes:
    """Assemble a 6-byte wire frame header + body."""
    if stream_hash not in KNOWN_STREAM_HASHES:
        raise ValueError(f"Unknown stream hash: 0x{stream_hash:04X}")
    if not (0 <= opcode <= 0xFFFF):
        raise ValueError(f"Opcode out of u16 range: {opcode}")
    total_len = FRAME_HEADER_LEN + len(body)
    if total_len > 0xFFFF:
        raise ValueError(f"Frame exceeds u16 max length: {total_len}")
    return struct.pack("<HHH", total_len, stream_hash, opcode) + body


def encode_wstring(text: str) -> bytes:
    """Encode length-prefixed NUL-terminated UTF-16LE string (LoginProtocolCodec.wide)."""
    if "\x00" in text:
        raise ValueError("wstring must not contain embedded NUL")
    count = len(text) + 1
    if count > 0xFFFF:
        raise ValueError(f"wstring exceeds u16 code unit limit: {count}")
    return struct.pack("<H", count) + text.encode("utf-16-le") + b"\x00\x00"


def read_wstring(buf: bytes, offset: int) -> tuple[str, int, int]:
    """Read wstring at offset; returns (text, utf16_payload_start, next_offset)."""
    if offset + 2 > len(buf):
        raise ValueError(f"Truncated wstring length at offset {offset}")
    code_units = struct.unpack_from("<H", buf, offset)[0]
    if code_units < 1:
        raise ValueError(f"Invalid wstring code_units={code_units} at offset {offset}")
    payload_start = offset + 2
    byte_len = code_units * 2
    end = payload_start + byte_len
    if end > len(buf):
        raise ValueError(f"Truncated wstring body at offset {offset}: need {end}, have {len(buf)}")
    if buf[end - 2 : end] != b"\x00\x00":
        raise ValueError(f"Unterminated wstring at offset {offset}")
    text = buf[payload_start : end - 2].decode("utf-16-le")
    return text, payload_start, end


def encode_narrow_string(text: str) -> bytes:
    """Encode length-prefixed NUL-terminated UTF-8 string (LoginProtocolCodec.narrow)."""
    if "\x00" in text:
        raise ValueError("narrow string must not contain embedded NUL")
    raw = text.encode("utf-8")
    if len(raw) >= 0xFFFF:
        raise ValueError(f"narrow string exceeds u16 limit: {len(raw)}")
    return struct.pack("<H", len(raw) + 1) + raw + b"\x00"


def read_narrow_string(buf: bytes, offset: int) -> tuple[str, int, int]:
    """Read narrow string at offset; returns (text, payload_start, next_offset)."""
    if offset + 2 > len(buf):
        raise ValueError(f"Truncated narrow string length at offset {offset}")
    byte_count = struct.unpack_from("<H", buf, offset)[0]
    if byte_count < 1:
        raise ValueError(f"Invalid narrow string length={byte_count} at offset {offset}")
    payload_start = offset + 2
    end = payload_start + byte_count
    if end > len(buf):
        raise ValueError(f"Truncated narrow string body at offset {offset}")
    if buf[end - 1] != 0:
        raise ValueError(f"Unterminated narrow string at offset {offset}")
    text = buf[payload_start : end - 1].decode("utf-8")
    return text, payload_start, end


def compute_crc16_ibm(data: bytes) -> int:
    """Exact port of NativeRequestEnvelope.validChecksum CRC-16 (poly=0x8005, init=0x0000)."""
    value = 0
    for byte_val in data:
        idx = (value >> 8) ^ (byte_val & 0xFF)
        value = ((value << 8) & 0xFFFF) ^ CRC16_IBM_TABLE[idx]
    return value


def verify_c2s_trailer(opcode: int, body: bytes, stream_hash: int = HASH_NETSTREAM) -> bool:
    """Verify the 3-byte native C2S trailer [seq_byte, crc_hi, crc_lo]."""
    if len(body) < TRAILER_BYTES:
        return False
    total_len = FRAME_HEADER_LEN + len(body)
    header = struct.pack("<HHH", total_len, stream_hash, opcode)
    expected = compute_crc16_ibm(header + body[:-2])
    received = (body[-2] << 8) | body[-1]
    return expected == received


def append_c2s_trailer(
    opcode: int,
    payload: bytes,
    seq_byte: int = 0,
    stream_hash: int = HASH_NETSTREAM,
) -> bytes:
    """Append 3-byte trailer [seq_byte, crc_hi, crc_lo] to a C2S payload and return body."""
    if not (0 <= seq_byte <= 0xFF):
        raise ValueError(f"seq_byte out of u8 range: {seq_byte}")
    total_len = FRAME_HEADER_LEN + len(payload) + TRAILER_BYTES
    header = struct.pack("<HHH", total_len, stream_hash, opcode)
    body_prefix = payload + bytes((seq_byte,))
    crc = compute_crc16_ibm(header + body_prefix)
    return body_prefix + struct.pack(">H", crc)


def recompute_c2s_frame_trailer(frame: bytes) -> bytes:
    """Recompute the 2-byte CRC-16 tail of an already framed C2S packet with 3-byte trailer."""
    total_len, stream_hash, opcode, body = parse_frame(frame)
    if len(body) < TRAILER_BYTES:
        raise ValueError(f"C2S body too short for 3-byte trailer: {len(body)}")
    seq_byte = body[-3]
    new_body = append_c2s_trailer(opcode, body[:-TRAILER_BYTES], seq_byte, stream_hash)
    rebuilt = build_frame(opcode, new_body, stream_hash)
    if len(rebuilt) != total_len:
        raise AssertionError("Rebuilt C2S frame length mismatch")
    return rebuilt
