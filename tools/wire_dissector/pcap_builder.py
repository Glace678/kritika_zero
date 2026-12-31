# 【模块职责】纯 Python struct 构造与回读标准 libpcap(0xA1B2C3D4) Ethernet/IPv4/TCP 合成抓包。
# 【上游入口与下游输出】由 test_kritika_sbox_pr1380.py 调用，输出 fixtures/l101_synthetic_golden.pcap 并校验校验和。
# 【线程模型与不变量】固定时间戳与序列号确保 PCAP 字节级可复现；IPv4 与 TCP 校验和严格符合 RFC 791/793。
# 【安全修改指南】新增场景或分段策略后，运行 test_kritika_sbox_pr1380.py 验证回读与 0 字节偏差。

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import socket
import struct

PCAP_MAGIC_LE = 0xA1B2C3D4
LINKTYPE_ETHERNET = 1
TCP_SYN = 0x02
TCP_ACK = 0x10
TCP_PSH = 0x08

CLIENT_MAC = bytes.fromhex("020000000001")
SERVER_MAC = bytes.fromhex("020000000002")
CLIENT_IP = "10.10.1.10"
SERVER_IP = "10.10.1.1"


def ones_complement_checksum(data: bytes) -> int:
    if len(data) % 2 == 1:
        data = data + b"\x00"
    total = 0
    for i in range(0, len(data), 2):
        total += (data[i] << 8) | data[i + 1]
    while total >> 16:
        total = (total & 0xFFFF) + (total >> 16)
    return (~total) & 0xFFFF


def _pack_tcp_header(
    src_ip_b: bytes, dst_ip_b: bytes, src_port: int, dst_port: int,
    seq: int, ack: int, flags: int, payload: bytes,
) -> bytes:
    base = struct.pack("!HHIIBBHHH", src_port, dst_port, seq & 0xFFFFFFFF, ack & 0xFFFFFFFF, 0x50, flags, 65535, 0, 0)
    pseudo = struct.pack("!4s4sBBH", src_ip_b, dst_ip_b, 0, 6, len(base) + len(payload))
    csum = ones_complement_checksum(pseudo + base + payload)
    return struct.pack("!HHIIBBHHH", src_port, dst_port, seq & 0xFFFFFFFF, ack & 0xFFFFFFFF, 0x50, flags, 65535, csum, 0)


def _pack_ipv4_header(src_ip_b: bytes, dst_ip_b: bytes, total_len: int, ip_id: int) -> bytes:
    base = struct.pack("!BBHHHBBH4s4s", 0x45, 0, total_len, ip_id & 0xFFFF, 0x4000, 64, 6, 0, src_ip_b, dst_ip_b)
    csum = ones_complement_checksum(base)
    return struct.pack("!BBHHHBBH4s4s", 0x45, 0, total_len, ip_id & 0xFFFF, 0x4000, 64, 6, csum, src_ip_b, dst_ip_b)


def build_eth_ipv4_tcp(
    src_mac: bytes, dst_mac: bytes, src_ip: str, dst_ip: str,
    src_port: int, dst_port: int, seq: int, ack: int, flags: int,
    payload: bytes, ip_id: int,
) -> bytes:
    src_ip_b = socket.inet_aton(src_ip)
    dst_ip_b = socket.inet_aton(dst_ip)
    tcp_hdr = _pack_tcp_header(src_ip_b, dst_ip_b, src_port, dst_port, seq, ack, flags, payload)
    ip_hdr = _pack_ipv4_header(src_ip_b, dst_ip_b, 20 + len(tcp_hdr) + len(payload), ip_id)
    eth_hdr = dst_mac + src_mac + struct.pack("!H", 0x0800)
    return eth_hdr + ip_hdr + tcp_hdr + payload


@dataclass
class TcpFlow:
    client_port: int
    server_port: int
    c2s_seq: int = 1000
    s2c_seq: int = 5000


class PcapWriter:
    """Deterministic libpcap writer with Ethernet/IPv4/TCP framing."""

    def __init__(self) -> None:
        self._records: list[bytes] = []
        self._ts_sec = 1700000000
        self._ts_usec = 0
        self._ip_id = 1

    def _append_packet(self, frame: bytes) -> None:
        self._ts_usec += 1000
        if self._ts_usec >= 1_000_000:
            self._ts_sec += 1
            self._ts_usec -= 1_000_000
        hdr = struct.pack("<IIII", self._ts_sec, self._ts_usec, len(frame), len(frame))
        self._records.append(hdr + frame)
        self._ip_id += 1

    def add_handshake(self, flow: TcpFlow) -> None:
        self._append_packet(
            build_eth_ipv4_tcp(
                CLIENT_MAC, SERVER_MAC, CLIENT_IP, SERVER_IP,
                flow.client_port, flow.server_port, flow.c2s_seq, 0, TCP_SYN, b"", self._ip_id,
            )
        )
        flow.c2s_seq += 1
        self._append_packet(
            build_eth_ipv4_tcp(
                SERVER_MAC, CLIENT_MAC, SERVER_IP, CLIENT_IP,
                flow.server_port, flow.client_port, flow.s2c_seq, flow.c2s_seq, TCP_SYN | TCP_ACK, b"", self._ip_id,
            )
        )
        flow.s2c_seq += 1
        self._append_packet(
            build_eth_ipv4_tcp(
                CLIENT_MAC, SERVER_MAC, CLIENT_IP, SERVER_IP,
                flow.client_port, flow.server_port, flow.c2s_seq, flow.s2c_seq, TCP_ACK, b"", self._ip_id,
            )
        )

    def send(self, flow: TcpFlow, direction: str, payload: bytes) -> None:
        if direction == "C2S":
            pkt = build_eth_ipv4_tcp(
                CLIENT_MAC, SERVER_MAC, CLIENT_IP, SERVER_IP,
                flow.client_port, flow.server_port, flow.c2s_seq, flow.s2c_seq, TCP_PSH | TCP_ACK, payload, self._ip_id,
            )
            flow.c2s_seq = (flow.c2s_seq + len(payload)) & 0xFFFFFFFF
        else:
            pkt = build_eth_ipv4_tcp(
                SERVER_MAC, CLIENT_MAC, SERVER_IP, CLIENT_IP,
                flow.server_port, flow.client_port, flow.s2c_seq, flow.c2s_seq, TCP_PSH | TCP_ACK, payload, self._ip_id,
            )
            flow.s2c_seq = (flow.s2c_seq + len(payload)) & 0xFFFFFFFF
        self._append_packet(pkt)

    def write(self, path: Path) -> int:
        path.parent.mkdir(parents=True, exist_ok=True)
        global_hdr = struct.pack("<IHHiIII", PCAP_MAGIC_LE, 2, 4, 0, 0, 65535, LINKTYPE_ETHERNET)
        with path.open("wb") as fh:
            fh.write(global_hdr)
            for rec in self._records:
                fh.write(rec)
        return len(self._records)


def parse_and_verify_pcap(path: Path) -> list[dict]:
    """Read libpcap from disk, verify Ethernet/IPv4/TCP checksums, return TCP payload segments."""
    raw = path.read_bytes()
    magic, v_maj, v_min, _tz, _sig, _snap, linktype = struct.unpack_from("<IHHiIII", raw, 0)
    if magic != PCAP_MAGIC_LE or linktype != LINKTYPE_ETHERNET:
        raise AssertionError(f"Invalid libpcap header: magic=0x{magic:08X} linktype={linktype}")
    if (v_maj, v_min) != (2, 4):
        raise AssertionError(f"Unexpected libpcap version: {v_maj}.{v_min}")

    segments: list[dict] = []
    pos = 24
    pkt_count = 0
    while pos < len(raw):
        _sec, _usec, incl_len, orig_len = struct.unpack_from("<IIII", raw, pos)
        if incl_len != orig_len:
            raise AssertionError("Truncated packet in synthetic PCAP")
        pkt = raw[pos + 16 : pos + 16 + incl_len]
        pos += 16 + incl_len
        pkt_count += 1
        eth_type = struct.unpack_from("!H", pkt, 12)[0]
        if eth_type != 0x0800:
            raise AssertionError(f"Expected IPv4 ethertype, got 0x{eth_type:04X}")
        ihl = (pkt[14] & 0x0F) * 4
        ip_hdr = pkt[14 : 14 + ihl]
        if ones_complement_checksum(ip_hdr) != 0:
            raise AssertionError(f"IPv4 checksum failed on packet {pkt_count}")
        ip_total = struct.unpack_from("!H", pkt, 16)[0]
        src_ip = socket.inet_ntoa(pkt[26:30])
        dst_ip = socket.inet_ntoa(pkt[30:34])
        tcp_off = 14 + ihl
        tcp_seg = pkt[tcp_off : 14 + ip_total]
        pseudo = struct.pack("!4s4sBBH", pkt[26:30], pkt[30:34], 0, 6, len(tcp_seg))
        if ones_complement_checksum(pseudo + tcp_seg) != 0:
            raise AssertionError(f"TCP checksum failed on packet {pkt_count}")
        src_port, dst_port = struct.unpack_from("!HH", tcp_seg, 0)
        tcp_hdr_len = ((tcp_seg[12] >> 4) & 0x0F) * 4
        payload = tcp_seg[tcp_hdr_len:]
        if payload:
            segments.append({
                "src": src_ip,
                "dst": dst_ip,
                "src_port": src_port,
                "dst_port": dst_port,
                "payload": payload,
            })
    return segments
