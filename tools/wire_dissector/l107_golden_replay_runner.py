# 【模块职责】双模沙箱 TCP 与离线 Mock 回环的黄金协议回放引擎，实现逐字节回归拦截。
# 【上游入口与下游输出】读取 L102 JSONL 或原始 PCAP/PCAPNG，经真实/Mock TCP 回放并输出 PASS/FAIL 差异报告与 SHA-256 锁死摘要。
# 【线程模型与不变量】回放主线程串行驱动端口切换，Mock 服务按连接独立线程维护 SboxCryptor；临时 SQLite 严格隔离于临时目录。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改编解码或校验逻辑后运行 pytest tools/wire_dissector/test_l107_golden_replay_runner.py。
"""Dual-mode (isolated SQLite sandbox TCP + offline Mock TCP loopback) golden protocol replay engine."""

from __future__ import annotations

import argparse
from contextlib import ExitStack, closing
from dataclasses import dataclass, field
import hashlib
import json
import os
from pathlib import Path
import select
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import threading
import time
from typing import Callable, Iterable

REPO_ROOT = Path(__file__).resolve().parents[2]
RESOURCES_DIR = REPO_ROOT / "server-source" / "src" / "main" / "resources"
DEFAULT_FIXTURE = Path(__file__).resolve().parent / "l107_golden_fixtures" / "l107_core_loop_25f.jsonl"
CRYPT_OFFSET = 4
HEADER_LEN = 6
HASH_NETSTREAM = 0x55E0
KNOWN_STREAMS = (0x55E0, 0x73DE, 0xFCAA)
OP_WORLD_INFO = 0xFF6D
OP_WHO_ARE_YOU = 0x945D
OP_ALLOW_SWITCH_CHANNEL = 0x706C
OP_SWITCH_CHANNEL = 0xB685
WHO_ARE_YOU_TIME_TAG = 0xF8F2
WHO_ARE_YOU_TAIL = 0x0046
DEFAULT_CRYPT_KEY = (-118295816) & 0xFFFFFFFF
DEFAULT_SERVER_TIME = 4915326323185448665
DEFAULT_ROLE_PORTS = {
    39038: "worldstatus",
    23333: "worldstatus",
    39036: "gateway",
    23332: "gateway",
    39035: "game",
    23331: "game",
}


def _build_crc16_table() -> tuple[int, ...]:
    table = []
    for index in range(256):
        val = index << 8
        for _ in range(8):
            val = ((val << 1) ^ (0x8005 if val & 0x8000 else 0)) & 0xFFFF
        table.append(val)
    return tuple(table)


CRC16_TABLE = _build_crc16_table()


def crc16_ibm(data: bytes) -> int:
    val = 0
    for byte in data:
        val = ((val << 8) & 0xFFFF) ^ CRC16_TABLE[(val >> 8) ^ byte]
    return val


def wstr(text: str) -> bytes:
    raw = text.encode("utf-16le") + b"\x00\x00"
    return struct.pack("<H", len(raw) // 2) + raw


def read_wstr(buf: bytes, offset: int = 0) -> tuple[str, int]:
    count = struct.unpack_from("<H", buf, offset)[0]
    end = offset + 2 + count * 2
    raw = buf[offset + 2 : end]
    if len(raw) != count * 2 or count < 1 or raw[-2:] != b"\x00\x00":
        raise ValueError(f"Invalid UTF-16LE wide string at offset {offset}")
    return raw[:-2].decode("utf-16le"), end


def narrow(text: str) -> bytes:
    raw = text.encode("latin1") + b"\x00"
    return struct.pack("<H", len(raw)) + raw


def load_sboxes(res_dir: Path = RESOURCES_DIR) -> tuple[bytes, bytes]:
    enc = (res_dir / "sbox_encode.bin").read_bytes()
    dec = (res_dir / "sbox_decode.bin").read_bytes()
    if len(enc) != 65536 or len(dec) != 65536:
        raise ValueError(f"Invalid S-box table sizes: encode={len(enc)} decode={len(dec)}")
    return enc, dec


def load_opcode_names(res_dir: Path = RESOURCES_DIR) -> dict[int, str]:
    catalog: dict[int, str] = {}
    csv_path = res_dir / "opcodes.csv"
    if not csv_path.is_file():
        return catalog
    for line in csv_path.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split(",", 4)
        if len(parts) >= 2 and parts[0].startswith("0x"):
            catalog[int(parts[0], 16)] = parts[1].strip()
    return catalog


class SboxCryptor:
    """Exact port of org.jfzr.crypto.SboxCryptor with CRYPT_OFFSET=4."""

    def __init__(self, table: bytes, key_init: int) -> None:
        self.table = table
        self.key_init = key_init & 0xFFFFFFFF
        self.counter = self.key_init

    @staticmethod
    def row_of(counter: int) -> int:
        b1 = (counter >> 8) & 0xFF
        b2 = (counter >> 16) & 0xFF
        b3 = (counter >> 24) & 0xFF
        val = counter + 4 + ((73 * b1) ^ 21) + ((73 * b2) ^ 21) + ((73 * b3) ^ 21)
        return val & 0xFF

    def transform_frame(self, frame: bytes) -> bytes:
        buf = bytearray(frame)
        counter = self.counter
        table = self.table
        for idx in range(CRYPT_OFFSET, len(buf)):
            row = self.row_of(counter)
            buf[idx] = table[(row << 8) | buf[idx]]
            counter = (counter + 1) & 0xFFFFFFFF
        self.counter = counter
        return bytes(buf)


def build_who_are_you(
    gst: int,
    enc_key: int = DEFAULT_CRYPT_KEY,
    dec_key: int = DEFAULT_CRYPT_KEY,
    server_time: int = DEFAULT_SERVER_TIME,
) -> bytes:
    body = struct.pack(
        "<IIIHQI",
        gst & 0xFFFFFFFF,
        enc_key & 0xFFFFFFFF,
        dec_key & 0xFFFFFFFF,
        WHO_ARE_YOU_TIME_TAG,
        server_time & 0xFFFFFFFFFFFFFFFF,
        0,
    )[:22] + struct.pack("<H", WHO_ARE_YOU_TAIL)
    return struct.pack("<HHH", 30, HASH_NETSTREAM, OP_WHO_ARE_YOU) + body


def parse_who_are_you(body: bytes) -> tuple[int, int, int, int]:
    if len(body) != 24:
        raise ValueError(f"WhoAreYou body must be 24 bytes, got {len(body)}")
    gst, enc_key, dec_key, time_tag, server_time, tail = struct.unpack("<IIIHQH", body)
    if time_tag != WHO_ARE_YOU_TIME_TAG or tail != WHO_ARE_YOU_TAIL:
        raise ValueError(f"Invalid WhoAreYou markers: tag=0x{time_tag:04X} tail=0x{tail:04X}")
    return gst, enc_key, dec_key, server_time


def has_valid_trailer(opcode: int, body: bytes, stream_hash: int = HASH_NETSTREAM) -> bool:
    if len(body) < 3:
        return False
    header = struct.pack("<HHH", HEADER_LEN + len(body), stream_hash, opcode)
    expected = crc16_ibm(header + body[:-2])
    received = (body[-2] << 8) | body[-1]
    return expected == received


def attach_trailer(opcode: int, payload: bytes, seq: int, stream_hash: int = HASH_NETSTREAM) -> bytes:
    total = HEADER_LEN + len(payload) + 3
    prefix = struct.pack("<HHH", total, stream_hash, opcode) + payload + bytes([seq & 0xFF])
    return payload + bytes([seq & 0xFF]) + struct.pack(">H", crc16_ibm(prefix))


@dataclass
class SessionFrame:
    index: int
    role: str
    direction: str
    opcode: int
    body: bytes
    stream_hash: int = HASH_NETSTREAM
    opcode_name: str = ""
    has_trailer: bool = False
    encrypted: bool = True
    mask_ranges: list[list[int]] = field(default_factory=list)
    phase: str = ""


def _parse_int(value: int | str) -> int:
    return int(value, 0) if isinstance(value, str) else int(value)


def load_jsonl_fixture(path: Path, opcode_names: dict[int, str]) -> list[SessionFrame]:
    frames: list[SessionFrame] = []
    for line_no, raw_line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        text = raw_line.strip()
        if not text or text.startswith("#"):
            continue
        row = json.loads(text)
        stream_hash = _parse_int(row.get("stream_hash", HASH_NETSTREAM))
        if "raw_hex" in row or "frame_hex" in row:
            raw = bytes.fromhex(row.get("raw_hex") or row["frame_hex"])
            _, stream_hash, opcode = struct.unpack_from("<HHH", raw, 0)
            body = raw[HEADER_LEN:]
        else:
            opcode = _parse_int(row["opcode"])
            body = bytes.fromhex(row.get("body_hex") or row.get("payload_hex", ""))
        direction = str(row["direction"]).upper()
        role = str(row.get("role") or row.get("stage") or _role_from_port(row.get("port"))).lower()
        trailer_flag = row.get("has_trailer")
        if trailer_flag is None:
            trailer_flag = direction == "C2S" and has_valid_trailer(opcode, body, stream_hash)
        frames.append(
            SessionFrame(
                index=int(row.get("index", len(frames) + 1)),
                role=role,
                direction=direction,
                opcode=opcode,
                body=body,
                stream_hash=stream_hash,
                opcode_name=row.get("opcode_name") or opcode_names.get(opcode, f"0x{opcode:04X}"),
                has_trailer=bool(trailer_flag),
                encrypted=bool(row.get("encrypted", opcode not in (OP_WORLD_INFO, OP_WHO_ARE_YOU))),
                mask_ranges=list(row.get("mask_ranges") or row.get("dynamic_masks") or []),
                phase=str(row.get("phase", "")),
            )
        )
    if not frames:
        raise ValueError(f"Empty JSONL fixture: {path}")
    return frames


def _role_from_port(port: int | None, role_ports: dict[int, str] = DEFAULT_ROLE_PORTS) -> str:
    if port is None or int(port) not in role_ports:
        raise ValueError(f"Cannot infer session role from port={port!r}")
    return role_ports[int(port)]


def _iter_pcap_packets(raw: bytes) -> list[tuple[int, bytes]]:
    magic = struct.unpack_from("<I", raw, 0)[0]
    endian = "<" if magic in (0xA1B2C3D4, 0xA1B23C4D) else ">"
    if magic not in (0xA1B2C3D4, 0xD4C3B2A1, 0xA1B23C4D, 0x4D3CB2A1):
        raise ValueError(f"Unsupported PCAP magic: 0x{magic:08X}")
    link_type = struct.unpack_from(endian + "I", raw, 20)[0]
    packets: list[tuple[int, bytes]] = []
    pos = 24
    while pos + 16 <= len(raw):
        _, _, incl_len, _ = struct.unpack_from(endian + "IIII", raw, pos)
        pos += 16
        packets.append((link_type, raw[pos : pos + incl_len]))
        pos += incl_len
    return packets


def _parse_pcapng_block(raw: bytes, pos: int, btype: int, blen: int, endian: str, link_types: list[int]) -> tuple[int, bytes] | None:
    if btype == 0x00000001 and blen >= 16:
        link_types.append(struct.unpack_from(endian + "H", raw, pos + 8)[0])
        return None
    if btype == 0x00000006 and blen >= 32:
        iface_id, _, _, cap_len = struct.unpack_from(endian + "IIII", raw, pos + 8)
        lt = link_types[iface_id] if iface_id < len(link_types) else 1
        return lt, raw[pos + 28 : pos + 28 + cap_len]
    if btype == 0x00000003 and blen >= 16:
        lt = link_types[0] if link_types else 1
        return lt, raw[pos + 12 : pos + 12 + (blen - 16)]
    return None


def _iter_pcapng_packets(raw: bytes) -> list[tuple[int, bytes]]:
    endian = "<" if struct.unpack_from("<I", raw, 8)[0] == 0x1A2B3C4D else ">"
    link_types: list[int] = []
    packets: list[tuple[int, bytes]] = []
    pos = 0
    while pos + 12 <= len(raw):
        btype, blen = struct.unpack_from(endian + "II", raw, pos)
        if blen < 12 or pos + blen > len(raw):
            break
        item = _parse_pcapng_block(raw, pos, btype, blen, endian, link_types)
        if item is not None:
            packets.append(item)
        pos += blen
    return packets


def _strip_link_layer(link_type: int, pkt: bytes) -> tuple[int, bytes] | None:
    if link_type == 1 and len(pkt) >= 14:
        eth = struct.unpack_from("!H", pkt, 12)[0]
        off = 14
        if eth == 0x8100 and len(pkt) >= 18:
            eth = struct.unpack_from("!H", pkt, 16)[0]
            off = 18
        return eth, pkt[off:]
    if link_type in (0, 108) and len(pkt) >= 4:
        fam = struct.unpack_from("<I" if link_type == 0 else "!I", pkt, 0)[0]
        return (0x0800 if fam == 2 else 0x86DD), pkt[4:]
    if link_type == 113 and len(pkt) >= 16:
        return struct.unpack_from("!H", pkt, 14)[0], pkt[16:]
    if link_type == 101 and pkt:
        ver = pkt[0] >> 4
        return (0x0800 if ver == 4 else 0x86DD), pkt
    return None


def _extract_tcp_segment(link_type: int, pkt: bytes) -> tuple[tuple[bytes, int, bytes, int], int, int, bytes] | None:
    l3 = _strip_link_layer(link_type, pkt)
    if l3 is None:
        return None
    eth, data = l3
    if eth == 0x0800 and len(data) >= 20:
        ihl = (data[0] & 0x0F) * 4
        total_len = struct.unpack_from("!H", data, 2)[0]
        if data[9] != 6 or ihl < 20 or total_len < ihl + 20 or total_len > len(data):
            return None
        src_ip, dst_ip = data[12:16], data[16:20]
        tcp = data[ihl:total_len]
    elif eth == 0x86DD and len(data) >= 40 and data[6] == 6:
        payload_len = struct.unpack_from("!H", data, 4)[0]
        if payload_len < 20 or 40 + payload_len > len(data):
            return None
        src_ip, dst_ip = data[8:24], data[24:40]
        tcp = data[40 : 40 + payload_len]
    else:
        return None
    if len(tcp) < 20:
        return None
    src_port, dst_port, seq_num = struct.unpack_from("!HHI", tcp, 0)
    data_off = ((tcp[12] >> 4) & 0x0F) * 4
    if data_off < 20 or data_off > len(tcp):
        return None
    flags = tcp[13]
    payload = tcp[data_off:]
    if not payload and not (flags & 0x02):
        return None
    return (src_ip, src_port, dst_ip, dst_port), seq_num, flags, payload


def _seq_diff(a: int, b: int) -> int:
    diff = (a - b) & 0xFFFFFFFF
    return diff - 0x100000000 if diff >= 0x80000000 else diff


def _min_seq(seqs: Iterable[int]) -> int:
    it = iter(seqs)
    best = next(it)
    for seq in it:
        if _seq_diff(seq, best) < 0:
            best = seq
    return best


def _flush_ordered_with_spans(
    pending: dict[int, tuple[bytes, int]],
    cursor: int | None,
) -> tuple[bytes, list[tuple[int, int, int]], int | None]:
    out = bytearray()
    spans: list[tuple[int, int, int]] = []
    if cursor is None and pending:
        cursor = _min_seq(pending)
    while cursor is not None:
        matched = [seq for seq in pending if _seq_diff(cursor, seq) >= 0]
        if not matched:
            break
        progressed = False
        for seq in sorted(matched, key=lambda s: _seq_diff(s, cursor)):
            payload, pkt_idx = pending.pop(seq)
            overlap = (cursor - seq) & 0xFFFFFFFF
            if overlap < len(payload):
                start_off = len(out)
                out.extend(payload[overlap:])
                spans.append((start_off, len(out), pkt_idx))
                cursor = (cursor + len(payload) - overlap) & 0xFFFFFFFF
                progressed = True
        if not progressed:
            break
    return bytes(out), spans, cursor


def _flush_ordered(pending: dict[int, bytes], cursor: int | None) -> tuple[bytes, int | None]:
    wrapped = {seq: (payload, 0) for seq, payload in pending.items()}
    data, _, new_cursor = _flush_ordered_with_spans(wrapped, cursor)
    pending.clear()
    for seq, (payload, _) in wrapped.items():
        pending[seq] = payload
    return data, new_cursor


def _frame_complete_pkt(spans: list[tuple[int, int, int]], start: int, end: int) -> int:
    best = 0
    for s_lo, s_hi, pkt_idx in spans:
        if s_hi <= start:
            continue
        if s_lo >= end:
            break
        if pkt_idx > best:
            best = pkt_idx
    return best


def _drain_wire_frames(
    buf: bytearray,
    cipher: SboxCryptor | None,
    dec_table: bytes | None,
    is_c2s: bool = False,
) -> tuple[list[tuple[int, int, bytes, bool]], SboxCryptor | None]:
    result: list[tuple[int, int, bytes, bool]] = []
    while len(buf) >= HEADER_LEN:
        size, shash = struct.unpack_from("<HH", buf, 0)
        if size < HEADER_LEN or shash not in KNOWN_STREAMS:
            raise ValueError(f"Malformed wire frame header: size={size}, stream=0x{shash:04X}")
        if len(buf) < size:
            break
        raw = bytes(buf[:size])
        del buf[:size]
        encrypted = cipher is not None
        plain = cipher.transform_frame(raw) if cipher is not None else raw
        opcode = struct.unpack_from("<H", plain, 4)[0]
        body = plain[HEADER_LEN:]
        result.append((shash, opcode, body, encrypted))
        if not is_c2s and opcode == OP_WHO_ARE_YOU and len(body) == 24 and dec_table is not None and cipher is None:
            _, _, dec_key, _ = parse_who_are_you(body)
            cipher = SboxCryptor(dec_table, dec_key)
    return result, cipher


def _append_pcap_frames(
    frames: list[SessionFrame],
    extracted: list[tuple[int, int, bytes, bool]],
    role: str,
    is_c2s: bool,
    conn_id: tuple[bytes, int, bytes, int],
    c2s_keys: dict[tuple[bytes, int, bytes, int], int],
    opcode_names: dict[int, str],
) -> None:
    for shash, opcode, body, encrypted in extracted:
        if not is_c2s and opcode == OP_WHO_ARE_YOU and len(body) == 24:
            _, enc_key, _, _ = parse_who_are_you(body)
            c2s_keys[conn_id] = enc_key
        frames.append(
            SessionFrame(
                index=len(frames) + 1,
                role=role,
                direction="C2S" if is_c2s else "S2C",
                opcode=opcode,
                body=body,
                stream_hash=shash,
                opcode_name=opcode_names.get(opcode, f"0x{opcode:04X}"),
                has_trailer=is_c2s and has_valid_trailer(opcode, body, shash),
                encrypted=encrypted,
                mask_ranges=[[14, 22]] if opcode == OP_WHO_ARE_YOU else [],
            )
        )


def _collect_pcap_flows(
    packets: list[tuple[int, bytes]],
    role_ports: dict[int, str],
) -> tuple[
    dict[tuple[bytes, int, bytes, int], tuple[str, bool, tuple[bytes, int, bytes, int]]],
    dict[tuple[bytes, int, bytes, int], int],
    dict[tuple[bytes, int, bytes, int], dict[int, tuple[bytes, int]]],
]:
    flow_meta: dict[tuple[bytes, int, bytes, int], tuple[str, bool, tuple[bytes, int, bytes, int]]] = {}
    syn_isn: dict[tuple[bytes, int, bytes, int], int] = {}
    flow_segs: dict[tuple[bytes, int, bytes, int], dict[int, tuple[bytes, int]]] = {}
    for pkt_idx, (link_type, pkt) in enumerate(packets):
        seg = _extract_tcp_segment(link_type, pkt)
        if seg is None:
            continue
        flow, seq_num, flags, payload = seg
        src_ip, src_port, dst_ip, dst_port = flow
        if src_port not in role_ports and dst_port not in role_ports:
            continue
        is_c2s = dst_port in role_ports
        role = role_ports[dst_port] if is_c2s else role_ports[src_port]
        conn_id = (src_ip, src_port, dst_ip, dst_port) if is_c2s else (dst_ip, dst_port, src_ip, src_port)
        flow_meta.setdefault(flow, (role, is_c2s, conn_id))
        is_syn = bool(flags & 0x02)
        if is_syn and flow not in syn_isn:
            syn_isn[flow] = (seq_num + 1) & 0xFFFFFFFF
        if not payload:
            continue
        data_seq = (seq_num + 1) & 0xFFFFFFFF if is_syn else seq_num
        segs = flow_segs.setdefault(flow, {})
        existing = segs.get(data_seq)
        if existing is None or len(payload) > len(existing[0]):
            segs[data_seq] = (payload, pkt_idx)
    return flow_meta, syn_isn, flow_segs


def _decode_pcap_flow(
    flow: tuple[bytes, int, bytes, int],
    meta: tuple[str, bool, tuple[bytes, int, bytes, int]],
    segs: dict[int, tuple[bytes, int]],
    start_cursor: int | None,
    dec_table: bytes,
    c2s_keys: dict[tuple[bytes, int, bytes, int], int],
    opcode_names: dict[int, str],
) -> list[tuple[tuple[int, int, int], SessionFrame]]:
    role, is_c2s, conn_id = meta
    ordered, spans, _ = _flush_ordered_with_spans(dict(segs), start_cursor)
    if not ordered:
        return []
    table = None if role == "worldstatus" else dec_table
    cipher = SboxCryptor(table, c2s_keys[conn_id]) if (is_c2s and table is not None and conn_id in c2s_keys) else None
    extracted, _ = _drain_wire_frames(bytearray(ordered), cipher, table, is_c2s=is_c2s)
    local_frames: list[SessionFrame] = []
    _append_pcap_frames(local_frames, extracted, role, is_c2s, conn_id, c2s_keys, opcode_names)
    timed: list[tuple[tuple[int, int, int], SessionFrame]] = []
    offset = 0
    dir_rank = 1 if is_c2s else 0
    for flow_idx, frame in enumerate(local_frames):
        frame_len = HEADER_LEN + len(frame.body)
        complete_pkt = _frame_complete_pkt(spans, offset, offset + frame_len)
        offset += frame_len
        timed.append(((complete_pkt, dir_rank, flow_idx), frame))
    return timed


def load_pcap_fixture(
    path: Path,
    opcode_names: dict[int, str],
    dec_table: bytes,
    role_ports: dict[int, str] = DEFAULT_ROLE_PORTS,
) -> list[SessionFrame]:
    raw = path.read_bytes()
    if len(raw) < 24:
        raise ValueError(f"PCAP file too short: {path}")
    is_ng = struct.unpack_from("<I", raw, 0)[0] == 0x0A0D0D0A
    packets = _iter_pcapng_packets(raw) if is_ng else _iter_pcap_packets(raw)
    flow_meta, syn_isn, flow_segs = _collect_pcap_flows(packets, role_ports)
    c2s_keys: dict[tuple[bytes, int, bytes, int], int] = {}
    timed_frames: list[tuple[tuple[int, int, int], SessionFrame]] = []
    for target_is_c2s in (False, True):
        for flow, meta in flow_meta.items():
            if meta[1] != target_is_c2s or flow not in flow_segs:
                continue
            timed_frames.extend(
                _decode_pcap_flow(flow, meta, flow_segs[flow], syn_isn.get(flow), dec_table, c2s_keys, opcode_names)
            )
    timed_frames.sort(key=lambda item: item[0])
    frames: list[SessionFrame] = []
    for idx, (_, frame) in enumerate(timed_frames, start=1):
        frame.index = idx
        frames.append(frame)
    if not frames:
        raise ValueError(f"PCAP fixture yielded 0 frames (check role_ports={role_ports}): {path}")
    return frames


def load_fixture(
    path: Path,
    opcode_names: dict[int, str],
    dec_table: bytes,
    role_ports: dict[int, str] | None = None,
) -> list[SessionFrame]:
    if path.suffix.lower() in (".pcap", ".pcapng", ".cap"):
        effective_ports = DEFAULT_ROLE_PORTS if role_ports is None else role_ports
        return load_pcap_fixture(path, opcode_names, dec_table, role_ports=effective_ports)
    return load_jsonl_fixture(path, opcode_names)


def mask_body(body: bytes, mask_ranges: list[list[int]]) -> bytes:
    if not mask_ranges:
        return body
    buf = bytearray(body)
    for start, end in mask_ranges:
        lo = max(0, min(len(buf), int(start)))
        if int(end) < 0:
            del buf[lo:]
            continue
        hi = max(lo, min(len(buf), int(end)))
        for idx in range(lo, hi):
            buf[idx] = 0
    return bytes(buf)


def frame_sha256(frame: SessionFrame) -> str:
    masked = mask_body(frame.body, frame.mask_ranges)
    header = struct.pack("<HHH", HEADER_LEN + len(masked), frame.stream_hash, frame.opcode)
    return hashlib.sha256(header + masked).hexdigest()


def build_golden_manifest(fixture_name: str, s2c_frames: list[SessionFrame]) -> dict:
    entries = []
    agg = hashlib.sha256()
    for pos, frame in enumerate(s2c_frames, start=1):
        digest = frame_sha256(frame)
        agg.update(f"{pos}:{frame.role}:0x{frame.opcode:04X}:{digest}\n".encode("ascii"))
        entries.append(
            {
                "s2c_index": pos,
                "frame_index": frame.index,
                "role": frame.role,
                "opcode": f"0x{frame.opcode:04X}",
                "opcode_name": frame.opcode_name,
                "body_len": len(frame.body),
                "mask_ranges": frame.mask_ranges,
                "sha256": digest,
            }
        )
    return {
        "schema": "l107-golden-manifest-v1",
        "fixture": fixture_name,
        "s2c_count": len(entries),
        "session_sha256": agg.hexdigest(),
        "frames": entries,
    }


def _hex_window(data: bytes, offset: int, radius: int = 8) -> str:
    lo = max(0, offset - radius)
    hi = min(len(data), offset + radius)
    return f"[{lo}:{hi}]={data[lo:hi].hex()}"


@dataclass
class FrameMismatch:
    s2c_index: int
    frame_index: int
    role: str
    opcode: int
    opcode_name: str
    byte_offset: int
    reason: str
    expected_ctx: str
    actual_ctx: str


def _compare_single_frame(idx: int, exp: SessionFrame, act: SessionFrame, opcode_names: dict[int, str]) -> FrameMismatch | None:
    if exp.role != act.role or exp.opcode != act.opcode or exp.stream_hash != act.stream_hash:
        return FrameMismatch(
            idx + 1,
            exp.index,
            act.role,
            act.opcode,
            opcode_names.get(act.opcode, f"0x{act.opcode:04X}"),
            0,
            f"frame_order_or_opcode_drift(expected={exp.role}:0x{exp.opcode:04X}, actual={act.role}:0x{act.opcode:04X})",
            f"0x{exp.opcode:04X}",
            f"0x{act.opcode:04X}",
        )
    exp_m = mask_body(exp.body, exp.mask_ranges)
    act_m = mask_body(act.body, exp.mask_ranges)
    if exp_m == act_m:
        return None
    diff_off = next((i for i in range(min(len(exp_m), len(act_m))) if exp_m[i] != act_m[i]), min(len(exp_m), len(act_m)))
    reason = "length_mismatch" if len(exp_m) != len(act_m) else "payload_bit_mismatch"
    return FrameMismatch(
        idx + 1,
        exp.index,
        exp.role,
        exp.opcode,
        exp.opcode_name or opcode_names.get(exp.opcode, f"0x{exp.opcode:04X}"),
        diff_off,
        reason,
        _hex_window(exp_m, diff_off),
        _hex_window(act_m, diff_off),
    )


def compare_s2c_streams(
    expected: list[SessionFrame],
    actual: list[SessionFrame],
    opcode_names: dict[int, str],
) -> list[FrameMismatch]:
    mismatches: list[FrameMismatch] = []
    for idx in range(min(len(expected), len(actual))):
        diff = _compare_single_frame(idx, expected[idx], actual[idx], opcode_names)
        if diff is not None:
            mismatches.append(diff)
    for idx in range(len(actual), len(expected)):
        exp = expected[idx]
        mismatches.append(FrameMismatch(idx + 1, exp.index, exp.role, exp.opcode, exp.opcode_name, 0, "missing_frame", f"0x{exp.opcode:04X}", "<eof>"))
    for idx in range(len(expected), len(actual)):
        act = actual[idx]
        mismatches.append(FrameMismatch(idx + 1, idx + 1, act.role, act.opcode, opcode_names.get(act.opcode, f"0x{act.opcode:04X}"), 0, "extra_frame", "<eof>", f"0x{act.opcode:04X}"))
    return mismatches


class WirePeer:
    """Single-connection JFZR TCP peer with WhoAreYou handshake and SboxCryptor."""

    def __init__(self, host: str, port: int, enc_table: bytes, dec_table: bytes, expected_gst: int | None) -> None:
        self.sock = socket.create_connection((host, port), timeout=5.0)
        self.sock.settimeout(5.0)
        self.enc: SboxCryptor | None = None
        self.dec: SboxCryptor | None = None
        self.seq = 1
        self.handshake_frame: tuple[int, int, bytes] | None = None
        if expected_gst is not None:
            shash, opcode, body = self.recv_frame()
            if opcode != OP_WHO_ARE_YOU or len(body) != 24:
                raise RuntimeError(f"Expected WhoAreYou(0x945D, 24B), got 0x{opcode:04X} ({len(body)}B)")
            gst, enc_key, dec_key, _ = parse_who_are_you(body)
            if gst != expected_gst:
                raise RuntimeError(f"WhoAreYou GST mismatch: expected={expected_gst} actual={gst}")
            self.enc = SboxCryptor(enc_table, enc_key)
            self.dec = SboxCryptor(dec_table, dec_key)
            self.handshake_frame = (shash, opcode, body)

    def _recv_exact(self, size: int) -> bytes:
        buf = bytearray()
        while len(buf) < size:
            chunk = self.sock.recv(size - len(buf))
            if not chunk:
                raise EOFError("Peer closed TCP connection")
            buf.extend(chunk)
        return bytes(buf)

    def recv_frame(self, timeout: float = 5.0) -> tuple[int, int, bytes]:
        self.sock.settimeout(timeout)
        hdr = self._recv_exact(4)
        size, shash = struct.unpack("<HH", hdr)
        if size < HEADER_LEN or shash not in KNOWN_STREAMS:
            raise ValueError(f"Invalid wire header: size={size} stream=0x{shash:04X}")
        raw = hdr + self._recv_exact(size - 4)
        plain = self.dec.transform_frame(raw) if self.dec is not None else raw
        return shash, struct.unpack_from("<H", plain, 4)[0], plain[HEADER_LEN:]

    def send_frame(self, opcode: int, body: bytes, stream_hash: int = HASH_NETSTREAM, recompute_trailer: bool = False) -> None:
        wire_body = body
        if recompute_trailer:
            payload = body[:-3] if has_valid_trailer(opcode, body, stream_hash) else body
            wire_body = attach_trailer(opcode, payload, self.seq, stream_hash)
            self.seq = (self.seq + 1) & 0xFF
        raw = struct.pack("<HHH", HEADER_LEN + len(wire_body), stream_hash, opcode) + wire_body
        self.sock.sendall(self.enc.transform_frame(raw) if self.enc is not None else raw)

    def drain_extra(self, quiet_sec: float = 0.03) -> list[tuple[int, int, bytes]]:
        extras: list[tuple[int, int, bytes]] = []
        while select.select([self.sock], [], [], quiet_sec)[0]:
            try:
                extras.append(self.recv_frame(timeout=0.2))
            except (EOFError, socket.timeout, OSError):
                break
        return extras

    def close(self) -> None:
        self.sock.close()


def _parse_allow_switch_channel(body: bytes) -> tuple[str, str, str]:
    channel, off = read_wstr(body, 4)
    account, off = read_wstr(body, off)
    transfer_key, _ = read_wstr(body, off)
    return channel, account, transfer_key


def _patch_switch_channel_body(frame: SessionFrame, handoff: tuple[str, str, str]) -> bytes:
    payload = frame.body[:-3] if frame.has_trailer and has_valid_trailer(frame.opcode, frame.body, frame.stream_hash) else frame.body
    old_ch, off = read_wstr(payload, 0)
    old_acct, off = read_wstr(payload, off)
    _, tail_off = read_wstr(payload, off)
    channel, account, transfer_key = handoff
    return wstr(channel or old_ch) + wstr(account or old_acct) + wstr(transfer_key) + payload[tail_off:]


def replay_session(
    fixture_frames: list[SessionFrame],
    ports: dict[str, int],
    enc_table: bytes,
    dec_table: bytes,
    opcode_names: dict[int, str],
    host: str = "127.0.0.1",
) -> list[SessionFrame]:
    captured: list[SessionFrame] = []
    peers: dict[str, WirePeer] = {}
    handoff: tuple[str, str, str] | None = None
    try:
        for frame in fixture_frames:
            peer = peers.get(frame.role)
            if peer is None:
                gst = {"gateway": 1, "game": 2}.get(frame.role)
                peer = WirePeer(host, ports[frame.role], enc_table, dec_table, gst)
                peers[frame.role] = peer
            if frame.direction == "C2S":
                body = _patch_switch_channel_body(frame, handoff) if frame.opcode == OP_SWITCH_CHANNEL and handoff else frame.body
                peer.send_frame(frame.opcode, body, frame.stream_hash, recompute_trailer=frame.has_trailer)
                continue
            if frame.opcode == OP_WHO_ARE_YOU and peer.handshake_frame is not None:
                shash, op, body = peer.handshake_frame
                peer.handshake_frame = None
            else:
                shash, op, body = peer.recv_frame(timeout=5.0)
            if op == OP_ALLOW_SWITCH_CHANNEL and len(body) > 10:
                handoff = _parse_allow_switch_channel(body)
            captured.append(
                SessionFrame(
                    index=frame.index,
                    role=frame.role,
                    direction="S2C",
                    opcode=op,
                    body=body,
                    stream_hash=shash,
                    opcode_name=opcode_names.get(op, f"0x{op:04X}"),
                    mask_ranges=frame.mask_ranges,
                )
            )
        for role, peer in peers.items():
            for shash, op, body in peer.drain_extra():
                captured.append(SessionFrame(len(captured) + 1, role, "S2C", op, body, shash, opcode_names.get(op, f"0x{op:04X}")))
    finally:
        for peer in peers.values():
            peer.close()
    return captured


class MockLoopbackServer:
    """Offline Python Mock TCP server speaking real WhoAreYou + SboxCryptor + CRC-16/IBM."""

    def __init__(
        self,
        fixture_frames: list[SessionFrame],
        enc_table: bytes,
        dec_table: bytes,
        s2c_mutator: Callable[[int, str, int, bytes], list[tuple[int, int, bytes]]] | None = None,
        dynamic_session_key: str = "l107-mock-session-key-0001",
    ) -> None:
        self.enc_table = enc_table
        self.dec_table = dec_table
        self.s2c_mutator = s2c_mutator
        self.dynamic_session_key = dynamic_session_key
        self.role_steps: dict[str, list[SessionFrame]] = {"worldstatus": [], "gateway": [], "game": []}
        for frame in fixture_frames:
            self.role_steps.setdefault(frame.role, []).append(frame)
        self.listeners: dict[str, socket.socket] = {}
        self.ports: dict[str, int] = {}
        self.threads: list[threading.Thread] = []
        self.stop_event = threading.Event()
        self.s2c_counter = 0
        self.lock = threading.Lock()
        self.errors: list[str] = []

    def __enter__(self) -> MockLoopbackServer:
        for role in ("worldstatus", "gateway", "game"):
            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind(("127.0.0.1", 0))
            srv.listen(4)
            srv.settimeout(0.2)
            self.listeners[role] = srv
            self.ports[role] = srv.getsockname()[1]
            worker = threading.Thread(target=self._accept_loop, args=(role, srv), daemon=True)
            worker.start()
            self.threads.append(worker)
        return self

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.stop_event.set()
        for srv in self.listeners.values():
            srv.close()
        for worker in self.threads:
            worker.join(timeout=2.0)

    def _accept_loop(self, role: str, srv: socket.socket) -> None:
        while not self.stop_event.is_set():
            try:
                conn, _ = srv.accept()
            except (socket.timeout, OSError):
                continue
            threading.Thread(target=self._serve_conn, args=(role, conn), daemon=True).start()

    def _send_s2c_step(self, role: str, conn: socket.socket, step: SessionFrame, enc: SboxCryptor | None, dec: SboxCryptor | None) -> tuple[SboxCryptor | None, SboxCryptor | None]:
        for shash, op, body in self._prepare_s2c(role, step):
            raw = struct.pack("<HHH", HEADER_LEN + len(body), shash, op) + body
            conn.sendall(enc.transform_frame(raw) if enc is not None else raw)
        if step.opcode == OP_WHO_ARE_YOU and enc is None:
            _, enc_key, dec_key, _ = parse_who_are_you(step.body)
            return SboxCryptor(self.enc_table, dec_key), SboxCryptor(self.dec_table, enc_key)
        return enc, dec

    def _serve_steps(self, role: str, conn: socket.socket) -> None:
        enc: SboxCryptor | None = None
        dec: SboxCryptor | None = None
        for step in self.role_steps.get(role, []):
            if step.direction == "S2C":
                enc, dec = self._send_s2c_step(role, conn, step, enc, dec)
            else:
                self._recv_and_verify_c2s(conn, step, dec)

    def _serve_conn(self, role: str, conn: socket.socket) -> None:
        with closing(conn):
            conn.settimeout(5.0)
            try:
                self._serve_steps(role, conn)
            except (EOFError, OSError):
                return

    def _prepare_s2c(self, role: str, step: SessionFrame) -> list[tuple[int, int, bytes]]:
        body = step.body
        if step.opcode == OP_ALLOW_SWITCH_CHANNEL and len(body) > 10:
            ch, acct, _ = _parse_allow_switch_channel(body)
            body = body[:4] + wstr(ch) + wstr(acct) + wstr(self.dynamic_session_key)
        with self.lock:
            self.s2c_counter += 1
            seq_idx = self.s2c_counter
        if self.s2c_mutator is not None:
            return self.s2c_mutator(seq_idx, role, step.opcode, body)
        return [(step.stream_hash, step.opcode, body)]

    def _recv_and_verify_c2s(self, conn: socket.socket, step: SessionFrame, dec: SboxCryptor | None) -> None:
        hdr = _recv_exact_sock(conn, 4)
        size, shash = struct.unpack("<HH", hdr)
        raw = hdr + _recv_exact_sock(conn, size - 4)
        plain = dec.transform_frame(raw) if dec is not None else raw
        op = struct.unpack_from("<H", plain, 4)[0]
        body = plain[HEADER_LEN:]
        if op != step.opcode:
            self.errors.append(f"C2S opcode mismatch: expected=0x{step.opcode:04X} actual=0x{op:04X}")
        if step.has_trailer and not has_valid_trailer(op, body, shash):
            self.errors.append(f"C2S invalid CRC-16 trailer on opcode 0x{op:04X}")
        if op == OP_SWITCH_CHANNEL:
            payload = body[:-3] if step.has_trailer else body
            _, off = read_wstr(payload, 0)
            _, off = read_wstr(payload, off)
            got_key, _ = read_wstr(payload, off)
            if got_key != self.dynamic_session_key:
                self.errors.append(f"SwitchChannel sessionKey mismatch: expected={self.dynamic_session_key} actual={got_key}")


def _recv_exact_sock(sock: socket.socket, size: int) -> bytes:
    out = bytearray()
    while len(out) < size:
        chunk = sock.recv(size - len(out))
        if not chunk:
            raise EOFError("Client disconnected")
        out.extend(chunk)
    return bytes(out)


class SandboxJvmServer:
    """Isolated temporary-directory SQLite sandbox JVM launcher (zero production DB pollution)."""

    def __init__(self, jar: Path, seed_db: Path, resource_root: Path) -> None:
        self.jar = jar.resolve(strict=True)
        self.seed_db = seed_db.resolve(strict=True)
        self.resource_root = resource_root.resolve(strict=True)
        self.tmp_ctx: tempfile.TemporaryDirectory[str] | None = None
        self.proc: subprocess.Popen[bytes] | None = None
        self.ports: dict[str, int] = {}
        self.ctrl_path: Path | None = None
        self._log_stream = None

    def __enter__(self) -> SandboxJvmServer:
        try:
            self.tmp_ctx = tempfile.TemporaryDirectory(prefix="l107_sandbox_")
            work = Path(self.tmp_ctx.name)
            sandbox_db = work / "sandbox.db"
            with closing(sqlite3.connect(f"file:{self.seed_db.as_posix()}?mode=ro", uri=True)) as src:
                with closing(sqlite3.connect(sandbox_db)) as dst:
                    src.backup(dst)
            self.ports = _allocate_loopback_ports()
            cfg_path = self._write_config(work, sandbox_db)
            logs_dir = work / "logs"
            logs_dir.mkdir()
            self.ctrl_path = work / "run" / "control.json"
            self.ctrl_path.parent.mkdir()
            cp = os.pathsep.join([str(self.jar), *[str(p.resolve()) for p in sorted((REPO_ROOT / "app/lib").glob("*.jar"))]])
            self._log_stream = (logs_dir / "console.log").open("wb")
            self.proc = subprocess.Popen(
                [
                    "java", "-Xms64m", "-Xmx512m", "-Dfile.encoding=UTF-8", "--enable-native-access=ALL-UNNAMED",
                    f"-Djfzr.config={cfg_path}", f"-Djfzr.log.dir={logs_dir}", f"-Djfzr.control.file={self.ctrl_path}",
                    "-cp", cp, "org.jfzr.Bootstrap",
                ],
                cwd=work,
                stdout=self._log_stream,
                stderr=subprocess.STDOUT,
            )
            self._wait_ready()
            return self
        except BaseException:
            self.__exit__(None, None, None)
            raise

    def _write_config(self, work: Path, sandbox_db: Path) -> Path:
        base_cfg = (REPO_ROOT / "config.properties").read_text(encoding="utf-8")
        overrides = (
            f"\nbind.address=127.0.0.1\ngateway.advertise.host=127.0.0.1\n"
            f"port.worldstatus={self.ports['worldstatus']}\nport.gateway={self.ports['gateway']}\n"
            f"port.game={self.ports['game']}\ndb.path={sandbox_db.as_posix()}\n"
            f"resource.root={self.resource_root.as_posix()}\n"
        )
        cfg_path = work / "sandbox.properties"
        cfg_path.write_text(base_cfg + overrides, encoding="utf-8")
        return cfg_path

    def _wait_ready(self, timeout: float = 30.0) -> None:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if self.proc is not None and self.proc.poll() is not None:
                raise RuntimeError(f"Sandbox JVM exited early with code {self.proc.returncode}")
            if self.ctrl_path is not None and _send_control(self.ctrl_path, "PING"):
                return
            time.sleep(0.05)
        raise TimeoutError("Sandbox JVM readiness timed out")

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        try:
            if self.proc is not None and self.proc.poll() is None:
                if self.ctrl_path is not None:
                    _send_control(self.ctrl_path, "STOP")
                try:
                    self.proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    self.proc.terminate()
                    self.proc.wait(timeout=5)
        finally:
            if self._log_stream is not None:
                self._log_stream.close()
            if self.tmp_ctx is not None:
                self.tmp_ctx.cleanup()


def _allocate_loopback_ports() -> dict[str, int]:
    with ExitStack() as stack:
        socks = [stack.enter_context(socket.socket()) for _ in range(3)]
        for sock in socks:
            sock.bind(("127.0.0.1", 0))
        return {
            "worldstatus": socks[0].getsockname()[1],
            "gateway": socks[1].getsockname()[1],
            "game": socks[2].getsockname()[1],
        }


def _send_control(ctrl_path: Path, verb: str) -> bool:
    if not ctrl_path.is_file():
        return False
    info = json.loads(ctrl_path.read_text(encoding="utf-8"))
    try:
        with socket.create_connection(("127.0.0.1", int(info["port"])), timeout=1.5) as sock:
            sock.sendall(f"{verb} {info['token']}\n".encode("ascii"))
            reply = sock.recv(128).decode("ascii", errors="replace").strip()
            return reply == f"OK {info['pid']}"
    except OSError:
        return False


def golden_manifest_path(fixture_path: Path) -> Path:
    return fixture_path.with_suffix(".golden.json")


def verify_or_update_golden(
    fixture_path: Path,
    expected_s2c: list[SessionFrame],
    actual_s2c: list[SessionFrame],
    opcode_names: dict[int, str],
    update_golden: bool,
) -> tuple[bool, dict]:
    if not expected_s2c or not actual_s2c:
        return False, {
            "status": "FAIL",
            "reason": "empty_session",
            "expected_s2c": len(expected_s2c),
            "actual_s2c": len(actual_s2c),
        }
    mismatches = compare_s2c_streams(expected_s2c, actual_s2c, opcode_names)
    manifest_path = golden_manifest_path(fixture_path)
    actual_manifest = build_golden_manifest(fixture_path.name, actual_s2c)
    if update_golden:
        structural_errors = [m for m in mismatches if m.reason not in ("payload_bit_mismatch", "length_mismatch")]
        if structural_errors:
            return False, {"status": "FAIL", "reason": "structural_integrity_failed", "mismatches": [m.__dict__ for m in structural_errors]}
        tmp_file = manifest_path.with_suffix(".golden.json.tmp")
        tmp_file.write_text(json.dumps(actual_manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        os.replace(tmp_file, manifest_path)
        return True, {"status": "UPDATED", "manifest": str(manifest_path), "session_sha256": actual_manifest["session_sha256"]}
    if mismatches:
        return False, {"status": "FAIL", "mismatches": [m.__dict__ for m in mismatches], "session_sha256": actual_manifest["session_sha256"]}
    if manifest_path.is_file():
        locked = json.loads(manifest_path.read_text(encoding="utf-8"))
        if locked.get("session_sha256") != actual_manifest["session_sha256"]:
            return False, {
                "status": "FAIL",
                "reason": "golden_sha256_mismatch",
                "expected_sha256": locked.get("session_sha256"),
                "actual_sha256": actual_manifest["session_sha256"],
            }
    return True, {"status": "PASS", "s2c_frames": len(actual_s2c), "session_sha256": actual_manifest["session_sha256"]}


def _resolve_server_mode(args: argparse.Namespace) -> str:
    if args.mock_server:
        return "mock"
    if args.world_port or args.gateway_port or args.game_port:
        return "connect"
    if args.sandbox_server:
        return "sandbox"
    if args.db and args.resource_root and Path(args.db).is_file():
        return "sandbox"
    return "mock"


def _build_pcap_role_ports(args: argparse.Namespace) -> dict[int, str] | None:
    if not (args.pcap_world_port or args.pcap_gateway_port or args.pcap_game_port):
        return None
    ports = dict(DEFAULT_ROLE_PORTS)
    if args.pcap_world_port:
        ports[args.pcap_world_port] = "worldstatus"
    if args.pcap_gateway_port:
        ports[args.pcap_gateway_port] = "gateway"
    if args.pcap_game_port:
        ports[args.pcap_game_port] = "game"
    return ports


def run_cli(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L107 Dual-Mode Golden Protocol Replay Engine")
    parser.add_argument("--fixture", type=Path, default=DEFAULT_FIXTURE)
    parser.add_argument("--mock-server", action="store_true")
    parser.add_argument("--sandbox-server", action="store_true")
    parser.add_argument("--jar", type=Path, default=REPO_ROOT / "server-source" / "build" / "server.jar")
    parser.add_argument("--db", type=Path, default=None)
    parser.add_argument("--resource-root", type=Path, default=None)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--world-port", type=int, default=0)
    parser.add_argument("--gateway-port", type=int, default=0)
    parser.add_argument("--game-port", type=int, default=0)
    parser.add_argument("--pcap-world-port", type=int, default=0)
    parser.add_argument("--pcap-gateway-port", type=int, default=0)
    parser.add_argument("--pcap-game-port", type=int, default=0)
    parser.add_argument("--update-golden", action="store_true")
    args = parser.parse_args(argv)
    started = time.perf_counter()
    enc_table, dec_table = load_sboxes()
    opcode_names = load_opcode_names()
    frames = load_fixture(args.fixture, opcode_names, dec_table, role_ports=_build_pcap_role_ports(args))
    expected_s2c = [f for f in frames if f.direction == "S2C"]
    mode = _resolve_server_mode(args)
    if mode == "mock":
        with MockLoopbackServer(frames, enc_table, dec_table) as srv:
            actual_s2c = replay_session(frames, srv.ports, enc_table, dec_table, opcode_names)
            mock_errors = list(srv.errors)
    elif mode == "sandbox":
        if not args.db or not args.resource_root:
            raise SystemExit("--sandbox-server requires --db and --resource-root")
        with SandboxJvmServer(args.jar, args.db, args.resource_root) as srv:
            actual_s2c = replay_session(frames, srv.ports, enc_table, dec_table, opcode_names)
            mock_errors = []
    else:
        ports = {"worldstatus": args.world_port, "gateway": args.gateway_port, "game": args.game_port}
        actual_s2c = replay_session(frames, ports, enc_table, dec_table, opcode_names, host=args.host)
        mock_errors = []
    ok, report = verify_or_update_golden(args.fixture, expected_s2c, actual_s2c, opcode_names, args.update_golden)
    if mock_errors:
        ok = False
        report["status"] = "FAIL"
        report["server_errors"] = mock_errors
    report["mode"] = mode
    report["total_frames"] = len(frames)
    report["elapsed_s"] = round(time.perf_counter() - started, 4)
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(run_cli())
