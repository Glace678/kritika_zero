#!/usr/bin/env python3
# 【模块职责】单遍流式 PCAP/PCAPNG 解析、TCP 流重组、S-box 双向解密与增量 JSONL 取证重建引擎。
# 【上游入口与下游输出】读取原始 .pcap/.pcapng 与只读协议资源表，流式输出 12 字段 JSONL 及 ASCII/Markdown 时序图。
# 【线程模型与不变量】单线程流式扫描，有限乱序窗口与会话关闭即回收，100 MB 抓包峰值常驻内存不超过 128 MB。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改帧头/密钥流/重组逻辑后运行 python3 -m unittest tools/wire_dissector/test_l102_pcap_reconstructor.py。

from __future__ import annotations

import argparse
from collections import deque
import csv
from dataclasses import dataclass, field
import hashlib
import io
import json
from pathlib import Path
import resource
import socket
import struct
import sys
from typing import BinaryIO, Iterator, TextIO

# Protocol & Wire Constants (aligned with FrameCodec.java, WhoAreYou.java, config.properties)
HASH_NETSTREAM = 0x55E0  # 21984
HASH_COMPRESSED = 0x73DE  # 29662
HASH_ADDITIONAL = 0xFCAA  # 64682
KNOWN_STREAM_HASHES = frozenset((HASH_NETSTREAM, HASH_COMPRESSED, HASH_ADDITIONAL))

OP_WHO_ARE_YOU = 0x945D  # 37981
OP_HEARTBEAT = 0x0237  # 567
WHO_ARE_YOU_FRAME_LEN = 30
WHO_ARE_YOU_BODY_LEN = 24
WHO_ARE_YOU_TIME_TAG = 0xF8F2  # 63730
WHO_ARE_YOU_TAIL = 0x0046  # 70
DEFAULT_SBOX_KEY = 0xF8F2F2F8  # -118295816 & 0xFFFFFFFF
CRYPT_OFFSET = 4
HEADER_LEN = 6

PORT_WORLD_STATUS = 39038
PORT_GATEWAY = 39036
PORT_GAME = 39035
SERVER_PORTS = frozenset((PORT_WORLD_STATUS, PORT_GATEWAY, PORT_GAME))

# Link-layer types
LINKTYPE_NULL = 0
LINKTYPE_ETHERNET = 1
LINKTYPE_RAW = 101
LINKTYPE_LOOP = 108
LINKTYPE_LINUX_SLL = 113
LINKTYPE_LINUX_SLL2 = 276

# TCP flags
TCP_FIN = 0x01
TCP_SYN = 0x02
TCP_RST = 0x04
TCP_ACK = 0x10

# PCAP / PCAPNG magics
PCAP_MAGIC_LE_US = b"\xd4\xc3\xb2\xa1"
PCAP_MAGIC_BE_US = b"\xa1\xb2\xc3\xd4"
PCAP_MAGIC_LE_NS = b"\x4d\x3c\xb2\xa1"
PCAP_MAGIC_BE_NS = b"\xa1\xb2\x3c\x4d"
PCAPNG_SHB_TYPE = 0x0A0D0D0A
PCAPNG_IDB_TYPE = 0x00000001
PCAPNG_SPB_TYPE = 0x00000003
PCAPNG_EPB_TYPE = 0x00000006

DEFAULT_MAX_OOO_BYTES = 256 * 1024
DEFAULT_MAX_OOO_SEGMENTS = 128
DEFAULT_IDLE_TIMEOUT_MS = 300_000
IDLE_SWEEP_INTERVAL = 4096
MAX_PENDING_RTT_PER_OP = 64
MAX_DIAGRAM_EVENTS = 20_000

_DEFAULT_RESOURCES_DIR = (
    Path(__file__).resolve().parents[2] / "server-source" / "src" / "main" / "resources"
)


def seq_diff(a: int, b: int) -> int:
    """Signed 32-bit wraparound-safe TCP sequence difference (a - b)."""
    diff = (a - b) & 0xFFFFFFFF
    return diff - 0x100000000 if diff >= 0x80000000 else diff


def sbox_row_of(k: int) -> int:
    """Exact port of SboxCryptor.rowOf(int) using unsigned 32-bit arithmetic."""
    k &= 0xFFFFFFFF
    b1 = (k >> 8) & 0xFF
    b2 = (k >> 16) & 0xFF
    b3 = (k >> 24) & 0xFF
    n2 = (k + 4) + ((73 * b1) ^ 21) + ((73 * b2) ^ 21) + ((73 * b3) ^ 21)
    return n2 & 0xFF


class SboxTable:
    """Immutable pre-sliced 65536-byte S-box table shared across all sessions."""

    __slots__ = ("rows", "raw")

    def __init__(self, raw: bytes) -> None:
        if len(raw) != 65536:
            raise ValueError(f"S-box table must be 65536 bytes, got {len(raw)}")
        self.raw = raw
        base = tuple(raw[r * 256 : (r + 1) * 256] for r in range(256))
        # Duplicated to 512 entries so row + offset never needs & 255 in inner loop.
        self.rows: tuple[bytes, ...] = base + base

    @classmethod
    def from_file(cls, path: Path) -> "SboxTable":
        return cls(path.read_bytes())


class SboxStreamCipher:
    """Stateful S-box stream cipher matching SboxCryptor.java."""

    __slots__ = ("_rows", "key_init", "counter")

    def __init__(self, table: SboxTable, key_init: int) -> None:
        self._rows = table.rows
        self.key_init = key_init & 0xFFFFFFFF
        self.counter = self.key_init

    def transform_in_place(self, data: bytearray, offset: int, length: int) -> None:
        if length <= 0:
            return
        rows = self._rows
        k = self.counter
        pos = offset
        end = offset + length
        while pos < end:
            span = 256 - (k & 255)
            rem = end - pos
            if span > rem:
                span = rem
            row = sbox_row_of(k)
            stop = pos + span
            while pos < stop:
                data[pos] = rows[row][data[pos]]
                pos += 1
                row += 1
            k = (k + span) & 0xFFFFFFFF
        self.counter = k


class ProtocolCatalog:
    """Read-only lookup tables loaded from opcodes.csv and p12_wire_schemas.tsv."""

    def __init__(
        self,
        opcodes_path: Path | None = None,
        schemas_path: Path | None = None,
    ) -> None:
        self.by_op_dir: dict[tuple[int, str], str] = {}
        self.by_op: dict[int, str] = {}
        self.op_system: dict[int, str] = {}
        self.c2s_to_s2c: dict[int, int] = {}
        self.known_opcodes: set[int] = {OP_WHO_ARE_YOU, OP_HEARTBEAT}

        # Built-in transport/handshake names
        self.by_op_dir[(OP_WHO_ARE_YOU, "S2C")] = "WhoAreYou"
        self.by_op[OP_WHO_ARE_YOU] = "WhoAreYou"
        self.op_system[OP_WHO_ARE_YOU] = "Handshake"
        self.by_op[OP_HEARTBEAT] = "Heartbeat"
        self.op_system[OP_HEARTBEAT] = "SessionSystem"

        if opcodes_path and opcodes_path.is_file():
            self._load_opcodes_csv(opcodes_path)
        if schemas_path and schemas_path.is_file():
            self._load_schemas_tsv(schemas_path)

    def _load_opcodes_csv(self, path: Path) -> None:
        with path.open("r", encoding="utf-8") as fp:
            reader = csv.reader(fp)
            for row in reader:
                if not row or row[0].lstrip().startswith("#") or len(row) < 3:
                    continue
                op = int(row[0].strip(), 0)
                full_name = row[1].strip()
                direction = row[2].strip().upper()
                self.known_opcodes.add(op)
                self.by_op_dir[(op, direction)] = full_name
                self.by_op.setdefault(op, full_name)
                system = _extract_system_from_fullname(full_name)
                if system:
                    self.op_system.setdefault(op, system)

    def _load_schemas_tsv(self, path: Path) -> None:
        with path.open("r", encoding="utf-8") as fp:
            for line in fp:
                if not line or line.startswith("#"):
                    continue
                parts = line.rstrip("\r\n").split("\t")
                if len(parts) < 6:
                    continue
                c2s_op = int(parts[0])
                s2c_op = int(parts[1])
                system = parts[3].strip()
                c2s_msg = parts[4].strip()
                s2c_msg = parts[5].strip()
                if c2s_op:
                    self.known_opcodes.add(c2s_op)
                    if system:
                        self.op_system[c2s_op] = system
                    if c2s_msg and c2s_msg != "NONE":
                        self.by_op_dir.setdefault((c2s_op, "C2S"), f"{system}::{c2s_msg}")
                        self.by_op.setdefault(c2s_op, f"{system}::{c2s_msg}")
                if s2c_op:
                    self.known_opcodes.add(s2c_op)
                    if system:
                        self.op_system[s2c_op] = system
                    if s2c_msg and s2c_msg != "NONE":
                        self.by_op_dir.setdefault((s2c_op, "S2C"), f"{system}::{s2c_msg}")
                        self.by_op.setdefault(s2c_op, f"{system}::{s2c_msg}")
                if c2s_op and s2c_op:
                    self.c2s_to_s2c[c2s_op] = s2c_op

    def opcode_name(self, opcode: int, direction: str) -> str:
        name = self.by_op_dir.get((opcode, direction))
        if name:
            return name
        return self.by_op.get(opcode, "UNKNOWN")

    def system_name(self, opcode: int) -> str:
        return self.op_system.get(opcode, "")


def _extract_system_from_fullname(full_name: str) -> str:
    parts = full_name.split("::")
    if len(parts) >= 4:
        return parts[-2]
    if len(parts) == 2:
        return parts[0]
    return ""


# ---------------------------------------------------------------------------
# Streaming PCAP / PCAPNG Reader
# ---------------------------------------------------------------------------


def _read_exact(fp: BinaryIO, size: int) -> bytes:
    data = fp.read(size)
    if len(data) < size:
        return b""
    return data


def _iter_pcap(fp: BinaryIO, magic: bytes) -> Iterator[tuple[int, int, bytes, int]]:
    if magic == PCAP_MAGIC_LE_US:
        endian, subsec_div = "<", 1_000
    elif magic == PCAP_MAGIC_BE_US:
        endian, subsec_div = ">", 1_000
    elif magic == PCAP_MAGIC_LE_NS:
        endian, subsec_div = "<", 1_000_000
    elif magic == PCAP_MAGIC_BE_NS:
        endian, subsec_div = ">", 1_000_000
    else:
        raise ValueError(f"Unsupported PCAP magic: {magic.hex()}")

    rest_hdr = _read_exact(fp, 20)
    if len(rest_hdr) < 20:
        return
    _, _, _, _, _, link_type = struct.unpack(endian + "HHiiii", rest_hdr)
    link_type &= 0xFFFFFFFF
    pkt_hdr_struct = struct.Struct(endian + "IIII")

    while True:
        hdr = fp.read(16)
        if len(hdr) < 16:
            break
        ts_sec, ts_subsec, incl_len, orig_len = pkt_hdr_struct.unpack(hdr)
        raw = fp.read(incl_len)
        if len(raw) < incl_len:
            break
        ts_ms = ts_sec * 1000 + (ts_subsec // subsec_div)
        yield ts_ms, link_type, raw, orig_len


def _parse_idb_tsresol(options: bytes, endian: str) -> tuple[bool, int, int]:
    """Parse PCAPNG IDB options 9 (if_tsresol) and 14 (if_tsoffset).

    Returns (is_binary, exp, ts_offset_sec).
    """
    is_binary = False
    exp = 6  # Default: 10^-6 (microseconds)
    ts_offset_sec = 0
    pos = 0
    total = len(options)
    while pos + 4 <= total:
        opt_code, opt_len = struct.unpack_from(endian + "HH", options, pos)
        pos += 4
        if opt_code == 0:
            break
        if pos + opt_len > total:
            break
        if opt_code == 9 and opt_len >= 1:
            val = options[pos]
            is_binary = (val & 0x80) != 0
            exp = val & 0x7F
        elif opt_code == 14 and opt_len == 8:
            (ts_offset_sec,) = struct.unpack_from(endian + "q", options, pos)
        pos += (opt_len + 3) & ~3
    return is_binary, exp, ts_offset_sec


def _pcapng_ts_to_ms(ts_raw: int, is_binary: bool, exp: int, ts_offset_sec: int = 0) -> int:
    if not is_binary:
        if exp >= 3:
            base_ms = ts_raw // (10 ** (exp - 3))
        else:
            base_ms = ts_raw * (10 ** (3 - exp))
    else:
        base_ms = (ts_raw * 1000) >> exp
    return base_ms + ts_offset_sec * 1000


def _iter_pcapng(fp: BinaryIO, first4: bytes) -> Iterator[tuple[int, int, bytes, int]]:
    endian = "<"
    interfaces: list[tuple[int, int, bool, int, int]] = []  # (link_type, snaplen, is_bin, exp, ts_offset_sec)
    last_ts_ms = 0
    pending_first = first4

    while True:
        hdr4 = pending_first if pending_first else fp.read(4)
        pending_first = b""
        if len(hdr4) < 4:
            break
        len_bytes = fp.read(4)
        if len(len_bytes) < 4:
            break

        # Peek SHB byte-order magic before determining endianness.
        if hdr4 in (b"\x0a\x0d\x0d\x0a",):
            bom = fp.read(4)
            if len(bom) < 4:
                break
            endian = "<" if bom == b"\x4d\x3c\x2b\x1a" else ">"
            block_len = struct.unpack(endian + "I", len_bytes)[0]
            if block_len < 28:
                break
            skip = block_len - 12
            if len(fp.read(skip)) < skip:
                break
            interfaces = []
            continue

        block_type = struct.unpack(endian + "I", hdr4)[0]
        block_len = struct.unpack(endian + "I", len_bytes)[0]
        if block_len < 12:
            break
        body_len = block_len - 12
        body = fp.read(body_len)
        trailer = fp.read(4)
        if len(body) < body_len or len(trailer) < 4:
            break

        if block_type == PCAPNG_IDB_TYPE and body_len >= 8:
            link_type, _, snaplen = struct.unpack_from(endian + "HHI", body, 0)
            is_bin, exp, ts_offset_sec = _parse_idb_tsresol(body[8:], endian)
            interfaces.append((link_type, snaplen, is_bin, exp, ts_offset_sec))
        elif block_type == PCAPNG_EPB_TYPE and body_len >= 20:
            iface_id, ts_hi, ts_lo, cap_len, orig_len = struct.unpack_from(endian + "IIIII", body, 0)
            if iface_id < len(interfaces) and 20 + cap_len <= body_len:
                link_type, _, is_bin, exp, ts_offset_sec = interfaces[iface_id]
                ts_ms = _pcapng_ts_to_ms((ts_hi << 32) | ts_lo, is_bin, exp, ts_offset_sec)
                last_ts_ms = ts_ms
                yield ts_ms, link_type, body[20 : 20 + cap_len], orig_len
        elif block_type == PCAPNG_SPB_TYPE and body_len >= 4 and interfaces:
            (orig_len,) = struct.unpack_from(endian + "I", body, 0)
            link_type, snaplen, _, _, _ = interfaces[0]
            cap_len = min(orig_len, snaplen if snaplen > 0 else orig_len, body_len - 4)
            yield last_ts_ms, link_type, body[4 : 4 + cap_len], orig_len


def _iter_capture_records(fp: BinaryIO) -> Iterator[tuple[int, int, bytes, int]]:
    """Auto-detect PCAP vs PCAPNG and stream (ts_ms, link_type, raw_frame, orig_len)."""
    magic = fp.read(4)
    if len(magic) < 4:
        return
    if magic == b"\x0a\x0d\x0d\x0a":
        yield from _iter_pcapng(fp, magic)
    else:
        yield from _iter_pcap(fp, magic)


def iter_capture_packets(fp: BinaryIO) -> Iterator[tuple[int, int, bytes]]:
    """Auto-detect PCAP vs PCAPNG and stream (ts_ms, link_type, raw_frame)."""
    for ts_ms, link_type, raw, _ in _iter_capture_records(fp):
        yield ts_ms, link_type, raw


# ---------------------------------------------------------------------------
# Link / Network / Transport Parsers
# ---------------------------------------------------------------------------


@dataclass(slots=True)
class TcpSegment:
    ts_ms: int
    src_ip: str
    dst_ip: str
    src_port: int
    dst_port: int
    seq: int
    flags: int
    payload: bytes
    expected_payload_len: int = -1

    def __post_init__(self) -> None:
        if self.expected_payload_len < 0:
            self.expected_payload_len = len(self.payload)


def _strip_link_layer(link_type: int, raw: bytes) -> tuple[int, memoryview] | None:
    """Return (ethertype, ip_payload_view). Ethertype is 0x0800 (IPv4) or 0x86DD (IPv6)."""
    mv = memoryview(raw)
    n = len(mv)
    if link_type == LINKTYPE_ETHERNET:
        if n < 14:
            return None
        ethertype = (mv[12] << 8) | mv[13]
        off = 14
        while ethertype in (0x8100, 0x88A8, 0x9100):
            if off + 4 > n:
                return None
            ethertype = (mv[off + 2] << 8) | mv[off + 3]
            off += 4
        return ethertype, mv[off:]

    if link_type == LINKTYPE_LINUX_SLL:
        if n < 16:
            return None
        return (mv[14] << 8) | mv[15], mv[16:]

    if link_type == LINKTYPE_LINUX_SLL2:
        if n < 20:
            return None
        return (mv[0] << 8) | mv[1], mv[20:]

    if link_type == LINKTYPE_RAW:
        if n < 1:
            return None
        ver = mv[0] >> 4
        if ver == 4:
            return 0x0800, mv
        if ver == 6:
            return 0x86DD, mv
        return None

    if link_type in (LINKTYPE_NULL, LINKTYPE_LOOP):
        if n < 4:
            return None
        family = struct.unpack_from("<I" if link_type == LINKTYPE_NULL else ">I", mv, 0)[0]
        if family == 2:
            return 0x0800, mv[4:]
        if family in (10, 24, 28, 30):
            return 0x86DD, mv[4:]
        # Fallback: inspect IP version nibble directly
        if n >= 5 and (mv[4] >> 4) == 4:
            return 0x0800, mv[4:]
        if n >= 5 and (mv[4] >> 4) == 6:
            return 0x86DD, mv[4:]
        return None

    return None


def _parse_ipv4(buf: memoryview, stats: "ReconstructStats") -> tuple[str, str, memoryview, int] | None:
    if len(buf) < 20 or (buf[0] >> 4) != 4:
        return None
    ihl = (buf[0] & 0x0F) * 4
    total_len = (buf[2] << 8) | buf[3]
    if ihl < 20 or total_len < ihl or len(buf) < ihl:
        return None
    frag_field = (buf[6] << 8) | buf[7]
    if (frag_field & 0x3FFF) != 0:
        stats.ip_fragments_skipped += 1
        return None
    if buf[9] != 6:  # TCP only
        return None
    end = min(len(buf), total_len)
    expected_tcp_len = total_len - ihl
    src_ip = socket.inet_ntop(socket.AF_INET, bytes(buf[12:16]))
    dst_ip = socket.inet_ntop(socket.AF_INET, bytes(buf[16:20]))
    return src_ip, dst_ip, buf[ihl:end], expected_tcp_len


def _parse_ipv6(buf: memoryview, stats: "ReconstructStats") -> tuple[str, str, memoryview, int] | None:
    if len(buf) < 40 or (buf[0] >> 4) != 6:
        return None
    payload_len = (buf[4] << 8) | buf[5]
    next_hdr = buf[6]
    end = min(len(buf), 40 + payload_len)
    off = 40
    # Skip common IPv6 extension headers
    while next_hdr in (0, 43, 44, 51, 60):
        if next_hdr == 44:  # Fragment header (8 bytes)
            if off + 8 > end:
                return None
            frag_off_m = (buf[off + 2] << 8) | buf[off + 3]
            if (frag_off_m & 0xFFF9) != 0:
                stats.ip_fragments_skipped += 1
                return None
            next_hdr = buf[off]
            off += 8
        elif next_hdr == 51:  # Authentication header
            if off + 2 > end:
                return None
            hdr_len = (buf[off + 1] + 2) * 4
            next_hdr = buf[off]
            off += hdr_len
        else:  # Hop-by-Hop (0), Routing (43), Destination Options (60)
            if off + 2 > end:
                return None
            hdr_len = (buf[off + 1] + 1) * 8
            next_hdr = buf[off]
            off += hdr_len
        if off > end:
            return None
    if next_hdr != 6:
        return None
    expected_tcp_len = max(0, 40 + payload_len - off) if payload_len > 0 else (end - off)
    src_ip = socket.inet_ntop(socket.AF_INET6, bytes(buf[8:24]))
    dst_ip = socket.inet_ntop(socket.AF_INET6, bytes(buf[24:40]))
    return src_ip, dst_ip, buf[off:end], expected_tcp_len


def parse_tcp_packet(
    ts_ms: int,
    link_type: int,
    raw: bytes,
    stats: "ReconstructStats",
    orig_len: int | None = None,
) -> TcpSegment | None:
    stripped = _strip_link_layer(link_type, raw)
    if stripped is None:
        return None
    ethertype, ip_buf = stripped
    if ethertype == 0x0800:
        parsed_ip = _parse_ipv4(ip_buf, stats)
    elif ethertype == 0x86DD:
        parsed_ip = _parse_ipv6(ip_buf, stats)
    else:
        return None
    if parsed_ip is None:
        return None

    src_ip, dst_ip, tcp_buf, expected_tcp_len = parsed_ip
    if len(tcp_buf) < 20:
        return None
    src_port, dst_port, seq = struct.unpack_from(">HHI", tcp_buf, 0)
    data_offset = ((tcp_buf[12] >> 4) & 0x0F) * 4
    flags = tcp_buf[13]
    if data_offset < 20 or data_offset > expected_tcp_len:
        return None
    if data_offset > len(tcp_buf):
        expected_payload_len = expected_tcp_len - data_offset
        if expected_payload_len <= 0:
            return None
        return TcpSegment(ts_ms, src_ip, dst_ip, src_port, dst_port, seq, flags, b"", expected_payload_len)
    payload = bytes(tcp_buf[data_offset:])
    expected_payload_len = max(len(payload), expected_tcp_len - data_offset)
    return TcpSegment(ts_ms, src_ip, dst_ip, src_port, dst_port, seq, flags, payload, expected_payload_len)


# ---------------------------------------------------------------------------
# Streaming TCP Reassembler & Protocol Session State Machine
# ---------------------------------------------------------------------------


@dataclass
class ReconstructStats:
    packets_read: int = 0
    tcp_segments: int = 0
    ip_fragments_skipped: int = 0
    sessions_total: int = 0
    frames_decoded: int = 0
    frames_emitted: int = 0
    retransmits_dropped: int = 0
    anomalies: int = 0
    peak_rss_mb: float = 0.0


@dataclass(slots=True)
class FilterConfig:
    opcodes: set[int] = field(default_factory=set)
    opcode_names: set[str] = field(default_factory=set)
    systems: set[str] = field(default_factory=set)
    from_ms: int | None = None
    to_ms: int | None = None
    anomalies_only: bool = False
    max_payload_hex_bytes: int | None = None

    def matches(self, record: dict, system_name: str) -> bool:
        if self.anomalies_only and "error_code" not in record:
            return False
        ts_ms = record["ts_ms"]
        if self.from_ms is not None and ts_ms < self.from_ms:
            return False
        if self.to_ms is not None and ts_ms > self.to_ms:
            return False
        if self.opcodes or self.opcode_names:
            op_int = int(record["opcode_hex"], 16)
            name_low = record["opcode_name"].lower()
            op_match = op_int in self.opcodes or any(n in name_low for n in self.opcode_names)
            if not op_match:
                return False
        if self.systems:
            sys_low = system_name.lower()
            name_low = record["opcode_name"].lower()
            if not any(s in sys_low or s in name_low for s in self.systems):
                return False
        return True


class HalfStream:
    """Single-direction TCP reassembler + incremental Kritika Zero frame buffer."""

    __slots__ = (
        "next_seq",
        "fin_seen",
        "ooo",
        "ooo_bytes",
        "frame_buf",
        "buf_pos",
        "stream_offset",
        "cipher",
        "desynced",
        "last_ts_ms",
    )

    def __init__(self) -> None:
        self.next_seq: int | None = None
        self.fin_seen: bool = False
        self.ooo: list[tuple[int, int, bytes, int, bool]] = []  # (seq, ts_ms, payload, expected_len, is_fin)
        self.ooo_bytes: int = 0
        self.frame_buf = bytearray()
        self.buf_pos: int = 0
        self.stream_offset: int = 0
        self.cipher: SboxStreamCipher | None = None
        self.desynced: bool = False
        self.last_ts_ms: int = 0

    def available_bytes(self) -> int:
        return len(self.frame_buf) - self.buf_pos

    def compact_if_needed(self) -> None:
        if self.buf_pos >= len(self.frame_buf):
            self.frame_buf.clear()
            self.buf_pos = 0
        elif self.buf_pos >= 4096:
            del self.frame_buf[: self.buf_pos]
            self.buf_pos = 0

    def clear_buffers(self) -> None:
        self.ooo.clear()
        self.ooo_bytes = 0
        self.frame_buf.clear()
        self.buf_pos = 0

    def ingest(
        self,
        seq: int,
        flags: int,
        payload: bytes,
        ts_ms: int,
        max_ooo_bytes: int,
        max_ooo_segments: int,
        stats: ReconstructStats,
        expected_payload_len: int | None = None,
    ) -> tuple[bool, bool, tuple[int, bytes, int, int] | None]:
        """Ingest one TCP segment. Returns (appended_data, ooo_overflow, snaplen_trunc)."""
        self.last_ts_ms = ts_ms
        is_syn = (flags & TCP_SYN) != 0
        is_fin = (flags & TCP_FIN) != 0
        if self.desynced:
            if is_fin:
                self.fin_seen = True
            return False, False, None

        wire_len = len(payload)
        if expected_payload_len is not None and expected_payload_len > wire_len:
            wire_len = expected_payload_len

        if is_syn:
            syn_next = (seq + 1) & 0xFFFFFFFF
            if self.next_seq is None:
                self.next_seq = syn_next
            elif seq_diff(syn_next, self.next_seq) <= 0:
                stats.retransmits_dropped += 1
            if wire_len == 0:
                return False, False, None
            seq = syn_next

        if self.next_seq is None:
            self.next_seq = seq

        if wire_len == 0:
            if is_fin and seq_diff(seq, self.next_seq) <= 0:
                self.fin_seen = True
                if seq == self.next_seq:
                    self.next_seq = (self.next_seq + 1) & 0xFFFFFFFF
            return False, False, None

        rel = seq_diff(seq, self.next_seq)
        overflow = False

        if rel <= 0:
            if rel + wire_len <= 0:
                stats.retransmits_dropped += 1
                return False, False, None
            if rel < 0:
                stats.retransmits_dropped += 1
                overlap = -rel
                payload = payload[overlap:]
                wire_len -= overlap
            if wire_len > len(payload):
                self.next_seq = (self.next_seq + wire_len) & 0xFFFFFFFF
                if is_fin:
                    self.fin_seen = True
                    self.next_seq = (self.next_seq + 1) & 0xFFFFFFFF
                return False, False, (ts_ms, payload, wire_len, len(payload))
            self.frame_buf.extend(payload)
            self.next_seq = (self.next_seq + len(payload)) & 0xFFFFFFFF
            if is_fin:
                self.fin_seen = True
                self.next_seq = (self.next_seq + 1) & 0xFFFFFFFF
            snaplen_trunc = self._drain_ooo(stats) if self.ooo else None
            return True, False, snaplen_trunc

        # Out-of-order segment: buffer up to bounded limit
        self._insert_ooo(seq, ts_ms, payload, wire_len, is_fin)
        snaplen_trunc = None
        if self.ooo_bytes > max_ooo_bytes or len(self.ooo) > max_ooo_segments:
            overflow = True
            snaplen_trunc = self._evict_ooo_gap(stats)
        return self.available_bytes() > 0, overflow, snaplen_trunc

    def _insert_ooo(self, seq: int, ts_ms: int, payload: bytes, expected_len: int, is_fin: bool) -> None:
        self.ooo.append((seq, ts_ms, payload, expected_len, is_fin))
        self.ooo_bytes += len(payload)

    def _drain_ooo(self, stats: ReconstructStats) -> tuple[int, bytes, int, int] | None:
        assert self.next_seq is not None
        self.ooo.sort(key=lambda item: seq_diff(item[0], self.next_seq))
        idx = 0
        total = len(self.ooo)
        snaplen_trunc: tuple[int, bytes, int, int] | None = None
        while idx < total:
            seg_seq, seg_ts, seg_data, seg_expected, seg_fin = self.ooo[idx]
            rel = seq_diff(seg_seq, self.next_seq)
            if rel > 0:
                break
            self.ooo_bytes -= len(seg_data)
            idx += 1
            if rel + seg_expected <= 0:
                stats.retransmits_dropped += 1
                continue
            if rel < 0:
                stats.retransmits_dropped += 1
                overlap = -rel
                seg_data = seg_data[overlap:]
                seg_expected -= overlap
            if seg_expected > len(seg_data):
                self.next_seq = (self.next_seq + seg_expected) & 0xFFFFFFFF
                if seg_fin:
                    self.fin_seen = True
                    self.next_seq = (self.next_seq + 1) & 0xFFFFFFFF
                self.last_ts_ms = max(self.last_ts_ms, seg_ts)
                snaplen_trunc = (seg_ts, seg_data, seg_expected, len(seg_data))
                break
            self.frame_buf.extend(seg_data)
            self.next_seq = (self.next_seq + len(seg_data)) & 0xFFFFFFFF
            if seg_fin:
                self.fin_seen = True
                self.next_seq = (self.next_seq + 1) & 0xFFFFFFFF
            self.last_ts_ms = max(self.last_ts_ms, seg_ts)
        if idx > 0:
            del self.ooo[:idx]
        return snaplen_trunc

    def _evict_ooo_gap(self, stats: ReconstructStats) -> tuple[int, bytes, int, int] | None:
        """Advance next_seq to earliest buffered OOO segment when cap is exceeded."""
        assert self.next_seq is not None
        if not self.ooo:
            return None
        self.ooo.sort(key=lambda item: seq_diff(item[0], self.next_seq))
        self.next_seq = self.ooo[0][0]
        return self._drain_ooo(stats)


def _try_parse_who_are_you(frame: bytes | bytearray) -> tuple[int, int, int] | None:
    """If frame is a valid 30-byte plaintext WhoAreYou, return (gst, enc_key, dec_key)."""
    if len(frame) != WHO_ARE_YOU_FRAME_LEN:
        return None
    total_len, stream_hash, opcode = struct.unpack_from("<HHH", frame, 0)
    if total_len != WHO_ARE_YOU_FRAME_LEN or stream_hash != HASH_NETSTREAM or opcode != OP_WHO_ARE_YOU:
        return None
    gst, enc_key, dec_key, time_tag, _, tail = struct.unpack_from("<IIIHQH", frame, 6)
    if time_tag != WHO_ARE_YOU_TIME_TAG or tail != WHO_ARE_YOU_TAIL:
        return None
    return gst, enc_key, dec_key


def _unwrap_compressed_container(frame: bytearray, catalog: ProtocolCatalog) -> tuple[int, bytes] | None:
    """Exact port of FrameCodec.unwrapContainer(byte[]) for 0x73DE container frames."""
    if len(frame) < 12:
        return None
    stream_hash = frame[2] | (frame[3] << 8)
    opcode = frame[4] | (frame[5] << 8)
    if stream_hash != HASH_COMPRESSED or opcode == OP_HEARTBEAT:
        return None
    limit = len(frame) - 4
    for offset in range(6, limit + 1):
        if frame[offset] == 0xE0 and frame[offset + 1] == 0x55:
            if offset + 4 > len(frame):
                return None
            inner_op = frame[offset + 2] | (frame[offset + 3] << 8)
            if inner_op in catalog.known_opcodes:
                return inner_op, bytes(frame[offset + 4 :])
    return None


class TcpSession:
    """Bidirectional Kritika Zero session state machine for one TCP connection generation."""

    __slots__ = (
        "session_id",
        "ep_a",
        "ep_b",
        "server_ep",
        "role",
        "expects_whoareyou",
        "handshake_done",
        "crypt_enabled",
        "stream_a_to_b",
        "stream_b_to_a",
        "frame_seq",
        "last_activity_ms",
        "has_data_or_syn",
        "pending_rtt",
    )

    def __init__(
        self,
        session_id: str,
        ep_a: tuple[str, int],
        ep_b: tuple[str, int],
        ts_ms: int,
    ) -> None:
        self.session_id = session_id
        self.ep_a = ep_a
        self.ep_b = ep_b
        self.server_ep: tuple[str, int] | None = None
        self.role: str = "UNKNOWN"
        self.expects_whoareyou: bool = False
        self.handshake_done: bool = False
        self.crypt_enabled: bool = False
        self.stream_a_to_b = HalfStream()
        self.stream_b_to_a = HalfStream()
        self.frame_seq: int = 0
        self.last_activity_ms: int = ts_ms
        self.has_data_or_syn: bool = False
        self.pending_rtt: dict[int, deque[int]] = {}
        self._detect_role_by_port()

    def _detect_role_by_port(self) -> None:
        for ep in (self.ep_a, self.ep_b):
            port = ep[1]
            if port == PORT_WORLD_STATUS:
                self.server_ep = ep
                self.role = "WORLD_STATUS"
                self.expects_whoareyou = False
                return
            if port == PORT_GATEWAY:
                self.server_ep = ep
                self.role = "GATEWAY"
                self.expects_whoareyou = True
                return
            if port == PORT_GAME:
                self.server_ep = ep
                self.role = "GAME"
                self.expects_whoareyou = True
                return

    def direction_for(self, src_ep: tuple[str, int]) -> str:
        if self.server_ep is None:
            return "A->B" if src_ep == self.ep_a else "B->A"
        return "S2C" if src_ep == self.server_ep else "C2S"

    def half_stream_for(self, src_ep: tuple[str, int]) -> HalfStream:
        return self.stream_a_to_b if src_ep == self.ep_a else self.stream_b_to_a

    def peer_half_stream_for(self, src_ep: tuple[str, int]) -> HalfStream:
        return self.stream_b_to_a if src_ep == self.ep_a else self.stream_a_to_b

    def activate_crypt(self, s2c_src_ep: tuple[str, int], enc_key: int, dec_key: int, decode_table: SboxTable) -> None:
        self.server_ep = s2c_src_ep
        self.handshake_done = True
        self.crypt_enabled = True
        s2c_hs = self.half_stream_for(s2c_src_ep)
        c2s_hs = self.peer_half_stream_for(s2c_src_ep)
        # C2S decrypted with sbox_decode + encKey; S2C decrypted with sbox_decode + decKey
        c2s_hs.cipher = SboxStreamCipher(decode_table, enc_key)
        s2c_hs.cipher = SboxStreamCipher(decode_table, dec_key)

    def clear(self) -> None:
        self.stream_a_to_b.clear_buffers()
        self.stream_b_to_a.clear_buffers()
        self.pending_rtt.clear()


class StreamingPcapReconstructor:
    """Single-pass streaming PCAP/PCAPNG -> JSONL reconstructor."""

    def __init__(
        self,
        decode_table: SboxTable,
        catalog: ProtocolCatalog,
        filters: FilterConfig | None = None,
        max_ooo_bytes: int = DEFAULT_MAX_OOO_BYTES,
        max_ooo_segments: int = DEFAULT_MAX_OOO_SEGMENTS,
        idle_timeout_ms: int = DEFAULT_IDLE_TIMEOUT_MS,
        diagram_mode: str | None = None,
        diagram_session: str | None = None,
    ) -> None:
        self.decode_table = decode_table
        self.catalog = catalog
        self.filters = filters or FilterConfig()
        self.max_ooo_bytes = max_ooo_bytes
        self.max_ooo_segments = max_ooo_segments
        self.idle_timeout_ms = idle_timeout_ms
        self.diagram_mode = diagram_mode
        self.diagram_session = diagram_session

        self.stats = ReconstructStats()
        self._sessions: dict[tuple[tuple[str, int], tuple[str, int]], TcpSession] = {}
        self._generations: dict[tuple[tuple[str, int], tuple[str, int]], int] = {}
        self._diagram_events: list[tuple[str, int, str, str, str, int, int | None, str | None]] = []

    def process_file(self, input_path: Path, output_fp: TextIO) -> ReconstructStats:
        with input_path.open("rb") as fp:
            return self.process_stream(fp, output_fp)

    def process_stream(self, input_fp: BinaryIO, output_fp: TextIO) -> ReconstructStats:
        buffered = io.BufferedReader(input_fp, buffer_size=1024 * 1024) if not isinstance(input_fp, io.BufferedReader) else input_fp
        for ts_ms, link_type, raw, orig_len in _iter_capture_records(buffered):
            self.stats.packets_read += 1
            seg = parse_tcp_packet(ts_ms, link_type, raw, self.stats, orig_len=orig_len)
            if seg is None:
                continue
            self.stats.tcp_segments += 1
            self._handle_tcp_segment(seg, output_fp)
            if (self.stats.tcp_segments & (IDLE_SWEEP_INTERVAL - 1)) == 0:
                self._evict_idle_sessions(ts_ms, output_fp)

        # Flush all remaining active sessions at EOF
        for key in list(self._sessions.keys()):
            self._close_session(key, "TRUNCATED_FRAME", output_fp)

        self.stats.peak_rss_mb = _current_rss_mb()
        return self.stats

    def _canonical_key(
        self, src_ep: tuple[str, int], dst_ep: tuple[str, int]
    ) -> tuple[tuple[str, int], tuple[str, int]]:
        return (src_ep, dst_ep) if src_ep <= dst_ep else (dst_ep, src_ep)

    def _open_session(
        self, key: tuple[tuple[str, int], tuple[str, int]], ts_ms: int
    ) -> TcpSession:
        gen = self._generations.get(key, 0) + 1
        self._generations[key] = gen
        self.stats.sessions_total += 1
        ep_a, ep_b = key
        session_id = f"{ep_a[0]}:{ep_a[1]}-{ep_b[0]}:{ep_b[1]}#{gen}"
        session = TcpSession(session_id, ep_a, ep_b, ts_ms)
        self._sessions[key] = session
        return session

    def _handle_tcp_segment(self, seg: TcpSegment, output_fp: TextIO) -> None:
        src_ep = (seg.src_ip, seg.src_port)
        dst_ep = (seg.dst_ip, seg.dst_port)
        key = self._canonical_key(src_ep, dst_ep)
        is_new_syn = (seg.flags & TCP_SYN) != 0 and (seg.flags & TCP_ACK) == 0
        is_rst = (seg.flags & TCP_RST) != 0

        session = self._sessions.get(key)
        if session is not None and is_new_syn and session.has_data_or_syn:
            # New SYN on existing 4-tuple: split into a new session generation
            hs = session.half_stream_for(src_ep)
            if hs.next_seq is None or seq_diff((seg.seq + 1) & 0xFFFFFFFF, hs.next_seq) != 0:
                self._close_session(key, "TRUNCATED_FRAME", output_fp)
                session = None

        if session is None:
            session = self._open_session(key, seg.ts_ms)

        session.last_activity_ms = seg.ts_ms
        if seg.payload or seg.expected_payload_len > 0 or (seg.flags & TCP_SYN):
            session.has_data_or_syn = True

        hs = session.half_stream_for(src_ep)
        appended, ooo_overflow, snaplen_trunc = hs.ingest(
            seg.seq,
            seg.flags,
            seg.payload,
            seg.ts_ms,
            self.max_ooo_bytes,
            self.max_ooo_segments,
            self.stats,
            expected_payload_len=seg.expected_payload_len,
        )
        if ooo_overflow:
            self._emit_anomaly(
                session,
                seg.ts_ms,
                session.direction_for(src_ep),
                "OOO_BUFFER_OVERFLOW",
                hs.stream_offset,
                b"",
                output_fp,
            )

        if appended:
            self._pump_session(session, src_ep, seg.ts_ms, output_fp)

        if snaplen_trunc is not None:
            trunc_ts, trunc_raw, expected_len, captured_len = snaplen_trunc
            self._emit_anomaly(
                session,
                trunc_ts,
                session.direction_for(src_ep),
                "SNAPLEN_TRUNCATED",
                hs.stream_offset + hs.available_bytes(),
                trunc_raw,
                output_fp,
                extra_fields={
                    "expected_len": expected_len,
                    "captured_len": captured_len,
                },
            )
            hs.desynced = True
            hs.clear_buffers()

        if is_rst:
            self._close_session(key, "TRUNCATED_FRAME", output_fp)
        elif session.stream_a_to_b.fin_seen and session.stream_b_to_a.fin_seen:
            self._close_session(key, "TRUNCATED_FRAME", output_fp)

    def _pump_session(
        self, session: TcpSession, src_ep: tuple[str, int], ts_ms: int, output_fp: TextIO
    ) -> None:
        # If Gateway/Game session hasn't seen WhoAreYou yet and C2S arrives first, wait for S2C handshake.
        if session.expects_whoareyou and not session.handshake_done and session.server_ep is not None:
            if src_ep != session.server_ep:
                return

        handshake_just_done = self._pump_half_stream(session, src_ep, ts_ms, output_fp)
        if handshake_just_done:
            # Immediately drain any C2S frames that arrived before WhoAreYou
            peer_ep = session.ep_b if src_ep == session.ep_a else session.ep_a
            peer_hs = session.half_stream_for(peer_ep)
            if peer_hs.available_bytes() > 0:
                self._pump_half_stream(session, peer_ep, peer_hs.last_ts_ms or ts_ms, output_fp)

    def _pump_half_stream(
        self, session: TcpSession, src_ep: tuple[str, int], ts_ms: int, output_fp: TextIO
    ) -> bool:
        hs = session.half_stream_for(src_ep)
        handshake_just_done = False

        while not hs.desynced and hs.available_bytes() >= HEADER_LEN:
            pos = hs.buf_pos
            buf = hs.frame_buf
            total_len = buf[pos] | (buf[pos + 1] << 8)
            stream_hash = buf[pos + 2] | (buf[pos + 3] << 8)

            if total_len < HEADER_LEN:
                sample = bytes(buf[pos : min(len(buf), pos + HEADER_LEN)])
                self._emit_anomaly(
                    session, ts_ms, session.direction_for(src_ep),
                    "INVALID_FRAME_LEN", hs.stream_offset, sample, output_fp,
                )
                hs.desynced = True
                hs.buf_pos = len(buf)
                hs.compact_if_needed()
                return handshake_just_done

            if stream_hash not in KNOWN_STREAM_HASHES:
                sample = bytes(buf[pos : min(len(buf), pos + HEADER_LEN)])
                self._emit_anomaly(
                    session, ts_ms, session.direction_for(src_ep),
                    "UNKNOWN_STREAM_HASH", hs.stream_offset, sample, output_fp,
                    stream_hash=stream_hash,
                )
                hs.desynced = True
                hs.buf_pos = len(buf)
                hs.compact_if_needed()
                return handshake_just_done

            if hs.available_bytes() < total_len:
                break

            frame = bytearray(buf[pos : pos + total_len])
            hs.buf_pos += total_len
            hs.stream_offset += total_len
            hs.compact_if_needed()

            # Check plaintext WhoAreYou handshake before applying stream cipher
            if not session.handshake_done and total_len == WHO_ARE_YOU_FRAME_LEN:
                parsed_way = _try_parse_who_are_you(frame)
                if parsed_way is not None:
                    gst, enc_key, dec_key = parsed_way
                    if session.role == "UNKNOWN":
                        session.role = "GATEWAY" if gst == 1 else "GAME"
                    session.activate_crypt(src_ep, enc_key, dec_key, self.decode_table)
                    handshake_just_done = True
                    self._emit_decoded_frame(
                        session, ts_ms, "S2C", stream_hash, OP_WHO_ARE_YOU,
                        total_len, bytes(frame[6:]), output_fp,
                    )
                    continue

            if session.crypt_enabled and hs.cipher is not None:
                hs.cipher.transform_in_place(frame, CRYPT_OFFSET, total_len - CRYPT_OFFSET)

            direction = session.direction_for(src_ep)
            opcode = frame[4] | (frame[5] << 8)
            payload = bytes(frame[6:])

            if stream_hash == HASH_COMPRESSED and opcode != OP_HEARTBEAT:
                unwrapped = _unwrap_compressed_container(frame, self.catalog)
                if unwrapped is not None:
                    opcode, payload = unwrapped

            self._emit_decoded_frame(
                session, ts_ms, direction, stream_hash, opcode, total_len, payload, output_fp
            )

        return handshake_just_done

    def _compute_rtt(self, session: TcpSession, direction: str, opcode: int, ts_ms: int) -> int | None:
        if direction == "C2S":
            expected_s2c = self.catalog.c2s_to_s2c.get(opcode)
            if expected_s2c:
                q = session.pending_rtt.get(expected_s2c)
                if q is None:
                    q = deque()
                    session.pending_rtt[expected_s2c] = q
                if len(q) >= MAX_PENDING_RTT_PER_OP:
                    q.popleft()
                q.append(ts_ms)
            return None
        if direction == "S2C":
            q = session.pending_rtt.get(opcode)
            if q:
                req_ts = q.popleft()
                return max(0, ts_ms - req_ts)
        return None

    def _emit_decoded_frame(
        self,
        session: TcpSession,
        ts_ms: int,
        direction: str,
        stream_hash: int,
        opcode: int,
        wire_len: int,
        payload: bytes,
        output_fp: TextIO,
    ) -> None:
        session.frame_seq += 1
        self.stats.frames_decoded += 1
        opcode_name = self.catalog.opcode_name(opcode, direction)
        system_name = self.catalog.system_name(opcode)
        rtt_ms = self._compute_rtt(session, direction, opcode, ts_ms)
        hex_bytes = payload
        if self.filters.max_payload_hex_bytes is not None:
            hex_bytes = payload[: self.filters.max_payload_hex_bytes]

        record = {
            "session_id": session.session_id,
            "seq": session.frame_seq,
            "ts_ms": ts_ms,
            "dir": direction,
            "stream_hash": f"0x{stream_hash:04X}",
            "opcode_hex": f"0x{opcode:04X}",
            "opcode_name": opcode_name,
            "wire_len": wire_len,
            "plain_len": len(payload),
            "rtt_ms": rtt_ms,
            "payload_sha256": hashlib.sha256(payload).hexdigest(),
            "payload_hex": hex_bytes.hex(),
        }
        self._write_if_matched(record, system_name, output_fp)

    def _emit_anomaly(
        self,
        session: TcpSession,
        ts_ms: int,
        direction: str,
        error_code: str,
        stream_offset: int,
        raw_bytes: bytes,
        output_fp: TextIO,
        stream_hash: int = 0,
        extra_fields: dict[str, int] | None = None,
    ) -> None:
        session.frame_seq += 1
        self.stats.anomalies += 1
        hex_bytes = raw_bytes
        if self.filters.max_payload_hex_bytes is not None:
            hex_bytes = raw_bytes[: self.filters.max_payload_hex_bytes]
        record = {
            "session_id": session.session_id,
            "seq": session.frame_seq,
            "ts_ms": ts_ms,
            "dir": direction,
            "stream_hash": f"0x{stream_hash:04X}",
            "opcode_hex": "0x0000",
            "opcode_name": "ANOMALY",
            "wire_len": len(raw_bytes),
            "plain_len": 0,
            "rtt_ms": None,
            "payload_sha256": hashlib.sha256(raw_bytes).hexdigest(),
            "payload_hex": hex_bytes.hex(),
            "error_code": error_code,
            "stream_offset": stream_offset,
        }
        if extra_fields:
            record.update(extra_fields)
        self._write_if_matched(record, "Anomaly", output_fp)

    def _write_if_matched(self, record: dict, system_name: str, output_fp: TextIO) -> None:
        if not self.filters.matches(record, system_name):
            return
        self.stats.frames_emitted += 1
        output_fp.write(json.dumps(record, separators=(",", ":"), ensure_ascii=False) + "\n")
        if self.diagram_mode and len(self._diagram_events) < MAX_DIAGRAM_EVENTS:
            if self.diagram_session is None or record["session_id"] == self.diagram_session:
                self._diagram_events.append(
                    (
                        record["session_id"],
                        record["ts_ms"],
                        record["dir"],
                        record["opcode_hex"],
                        record["opcode_name"],
                        record["wire_len"],
                        record["rtt_ms"],
                        record.get("error_code"),
                    )
                )

    def _close_session(
        self,
        key: tuple[tuple[str, int], tuple[str, int]],
        trunc_error: str,
        output_fp: TextIO,
    ) -> None:
        session = self._sessions.pop(key, None)
        if session is None:
            return
        for ep, hs in ((session.ep_a, session.stream_a_to_b), (session.ep_b, session.stream_b_to_a)):
            if not hs.desynced and hs.available_bytes() > 0:
                rem = bytes(hs.frame_buf[hs.buf_pos :])
                stream_hash = (rem[2] | (rem[3] << 8)) if len(rem) >= 4 else 0
                self._emit_anomaly(
                    session,
                    hs.last_ts_ms or session.last_activity_ms,
                    session.direction_for(ep),
                    trunc_error,
                    hs.stream_offset,
                    rem,
                    output_fp,
                    stream_hash=stream_hash,
                )
        session.clear()

    def _evict_idle_sessions(self, now_ms: int, output_fp: TextIO) -> None:
        if self.idle_timeout_ms <= 0:
            return
        cutoff = now_ms - self.idle_timeout_ms
        expired = [k for k, s in self._sessions.items() if s.last_activity_ms < cutoff]
        for key in expired:
            self._close_session(key, "TRUNCATED_FRAME", output_fp)

    def render_diagram(self) -> str:
        if not self.diagram_mode:
            return ""
        if self.diagram_mode == "markdown":
            return _render_markdown_diagram(self._diagram_events)
        return _render_ascii_diagram(self._diagram_events)


def _render_ascii_diagram(
    events: list[tuple[str, int, str, str, str, int, int | None, str | None]],
) -> str:
    lines = ["Client                                  Server"]
    lines.append("  |                                       |")
    cur_session = None
    for sid, ts_ms, direction, op_hex, op_name, wire_len, rtt_ms, err in events:
        if sid != cur_session:
            lines.append(f"=== Session {sid} ===")
            cur_session = sid
        short_name = op_name.split("::")[-1]
        rtt_str = f" rtt={rtt_ms}ms" if rtt_ms is not None else ""
        err_str = f" [{err}]" if err else ""
        label = f"{op_hex} {short_name} ({wire_len}B{rtt_str}){err_str}"
        if direction in ("C2S", "A->B"):
            lines.append(f"  | --- {ts_ms}ms {label} ---> |")
        else:
            lines.append(f"  | <--- {ts_ms}ms {label} --- |")
    return "\n".join(lines) + "\n"


def _render_markdown_diagram(
    events: list[tuple[str, int, str, str, str, int, int | None, str | None]],
) -> str:
    lines = ["```mermaid", "sequenceDiagram"]
    lines.append("    participant Client")
    lines.append("    participant Server")
    cur_session = None
    for sid, ts_ms, direction, op_hex, op_name, wire_len, rtt_ms, err in events:
        if sid != cur_session:
            lines.append(f"    Note over Client,Server: Session {sid}")
            cur_session = sid
        short_name = op_name.split("::")[-1]
        rtt_str = f" rtt={rtt_ms}ms" if rtt_ms is not None else ""
        err_str = f" [{err}]" if err else ""
        label = f"{ts_ms}ms {op_hex} {short_name} ({wire_len}B{rtt_str}){err_str}"
        if direction in ("C2S", "A->B"):
            lines.append(f"    Client->>Server: {label}")
        else:
            lines.append(f"    Server->>Client: {label}")
    lines.append("```")
    return "\n".join(lines) + "\n"


def _current_rss_mb() -> float:
    rss = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    # On Linux ru_maxrss is in KiB; on macOS it is in bytes.
    if sys.platform == "darwin":
        return rss / (1024.0 * 1024.0)
    return rss / 1024.0


# ---------------------------------------------------------------------------
# CLI Entry Point
# ---------------------------------------------------------------------------


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Kritika Zero single-pass streaming PCAP/PCAPNG -> JSONL forensic reconstructor."
    )
    parser.add_argument("input", type=Path, help="Input .pcap or .pcapng file")
    parser.add_argument("-o", "--output", type=Path, default=None, help="Output JSONL file (default: stdout)")
    parser.add_argument("--opcode", action="append", default=[], help="Filter by opcode hex or name substring")
    parser.add_argument("--system", action="append", default=[], help="Filter by protocol system name")
    parser.add_argument("--from-ms", "--start-ms", dest="from_ms", type=int, default=None, help="Min timestamp (ms)")
    parser.add_argument("--to-ms", "--end-ms", dest="to_ms", type=int, default=None, help="Max timestamp (ms)")
    parser.add_argument("--anomalies-only", action="store_true", help="Emit only anomaly frames")
    parser.add_argument("--diagram", choices=("ascii", "markdown"), default=None, help="Export sequence diagram")
    parser.add_argument("--diagram-output", type=Path, default=None, help="Write diagram to file")
    parser.add_argument("--diagram-session", type=str, default=None, help="Restrict diagram to one session_id")
    parser.add_argument("--max-payload-hex", type=int, default=None, help="Optional cap on payload_hex bytes")
    parser.add_argument("--max-ooo-bytes", type=int, default=DEFAULT_MAX_OOO_BYTES, help="Per-stream OOO buffer cap")
    parser.add_argument("--idle-timeout-ms", type=int, default=DEFAULT_IDLE_TIMEOUT_MS, help="Idle session timeout")
    parser.add_argument(
        "--sbox-decode", type=Path, default=_DEFAULT_RESOURCES_DIR / "sbox_decode.bin",
        help="Path to sbox_decode.bin",
    )
    parser.add_argument(
        "--opcodes", type=Path, default=_DEFAULT_RESOURCES_DIR / "opcodes.csv",
        help="Path to opcodes.csv",
    )
    parser.add_argument(
        "--schemas", type=Path, default=_DEFAULT_RESOURCES_DIR / "p12_wire_schemas.tsv",
        help="Path to p12_wire_schemas.tsv",
    )
    return parser


def _parse_filter_config(args: argparse.Namespace) -> FilterConfig:
    opcodes: set[int] = set()
    opcode_names: set[str] = set()
    for raw_item in args.opcode:
        for token in raw_item.split(","):
            tok = token.strip()
            if not tok:
                continue
            if tok.lower().startswith("0x") or tok.isdigit():
                opcodes.add(int(tok, 0))
            else:
                opcode_names.add(tok.lower())
    systems = {t.strip().lower() for raw in args.system for t in raw.split(",") if t.strip()}
    return FilterConfig(
        opcodes=opcodes,
        opcode_names=opcode_names,
        systems=systems,
        from_ms=args.from_ms,
        to_ms=args.to_ms,
        anomalies_only=args.anomalies_only,
        max_payload_hex_bytes=args.max_payload_hex,
    )


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    decode_table = SboxTable.from_file(args.sbox_decode)
    catalog = ProtocolCatalog(args.opcodes, args.schemas)
    filters = _parse_filter_config(args)

    engine = StreamingPcapReconstructor(
        decode_table=decode_table,
        catalog=catalog,
        filters=filters,
        max_ooo_bytes=args.max_ooo_bytes,
        idle_timeout_ms=args.idle_timeout_ms,
        diagram_mode=args.diagram,
        diagram_session=args.diagram_session,
    )

    if args.output is not None:
        with args.output.open("w", encoding="utf-8") as out_fp:
            stats = engine.process_file(args.input, out_fp)
    else:
        stats = engine.process_file(args.input, sys.stdout)

    if args.diagram:
        diagram_text = engine.render_diagram()
        if args.diagram_output is not None:
            args.diagram_output.write_text(diagram_text, encoding="utf-8")
        else:
            sys.stdout.write(diagram_text)

    sys.stderr.write(
        f"[L102] sessions={stats.sessions_total} frames_decoded={stats.frames_decoded} "
        f"frames_emitted={stats.frames_emitted} retransmits_dropped={stats.retransmits_dropped} "
        f"anomalies={stats.anomalies} ip_fragments_skipped={stats.ip_fragments_skipped} "
        f"peak_rss_mb={stats.peak_rss_mb:.2f}\n"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
