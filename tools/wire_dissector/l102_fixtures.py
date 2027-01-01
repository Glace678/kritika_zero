#!/usr/bin/env python3
# 【模块职责】构造离线抓包测试夹具与 100 MB 多会话流式基准 PCAP 生成器。
# 【上游入口与下游输出】供 test_l102_pcap_reconstructor.py 与基准脚本构造真实协议帧、乱序/重传 TCP 与 PCAP/PCAPNG 字节流。
# 【线程模型与不变量】纯函数与流式文件写入，不缓存在线全量数据，严格遵循 FrameCodec/WhoAreYou/SboxCryptor 契约。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整夹具结构后运行 python3 -m unittest tools/wire_dissector/test_l102_pcap_reconstructor.py。

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import socket
import struct
import sys
from typing import BinaryIO

_THIS_DIR = Path(__file__).resolve().parent
if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

import l102_pcap_reconstructor as rec

DEFAULT_SERVER_TIME = 4915326323185448665


# ---------------------------------------------------------------------------
# Protocol Frame Builders
# ---------------------------------------------------------------------------


def build_who_are_you_frame(
    gst: int = 1,
    enc_key: int = rec.DEFAULT_SBOX_KEY,
    dec_key: int = rec.DEFAULT_SBOX_KEY,
    server_time: int = DEFAULT_SERVER_TIME,
) -> bytes:
    """Build a 30-byte plaintext WhoAreYou frame matching WhoAreYou.java."""
    body = struct.pack(
        "<IIIHQH",
        gst & 0xFFFFFFFF,
        enc_key & 0xFFFFFFFF,
        dec_key & 0xFFFFFFFF,
        rec.WHO_ARE_YOU_TIME_TAG,
        server_time & 0xFFFFFFFFFFFFFFFF,
        rec.WHO_ARE_YOU_TAIL,
    )
    assert len(body) == rec.WHO_ARE_YOU_BODY_LEN
    header = struct.pack("<HHH", rec.WHO_ARE_YOU_FRAME_LEN, rec.HASH_NETSTREAM, rec.OP_WHO_ARE_YOU)
    return header + body


def build_wire_frame(
    opcode: int,
    body: bytes = b"",
    stream_hash: int = rec.HASH_NETSTREAM,
    cipher: rec.SboxStreamCipher | None = None,
) -> bytes:
    """Build a Kritika Zero wire frame and optionally encrypt bytes [4..total_len]."""
    total_len = 6 + len(body)
    frame = bytearray(struct.pack("<HHH", total_len, stream_hash, opcode))
    frame.extend(body)
    if cipher is not None:
        cipher.transform_in_place(frame, rec.CRYPT_OFFSET, total_len - rec.CRYPT_OFFSET)
    return bytes(frame)


def build_compressed_container_frame(
    inner_opcode: int,
    inner_body: bytes,
    outer_opcode: int = 0x1111,
    prefix: bytes = b"",
    cipher: rec.SboxStreamCipher | None = None,
) -> bytes:
    """Build a standard 0x73DE container frame wrapping a 6-byte-header 0x55E0 inner frame."""
    inner_frame = build_wire_frame(inner_opcode, inner_body, stream_hash=rec.HASH_NETSTREAM)
    container_body = prefix + inner_frame
    return build_wire_frame(outer_opcode, container_body, stream_hash=rec.HASH_COMPRESSED, cipher=cipher)


# ---------------------------------------------------------------------------
# Link / IP / TCP Packet Builders
# ---------------------------------------------------------------------------


def build_tcp_segment(
    src_port: int,
    dst_port: int,
    seq: int,
    ack: int = 0,
    flags: int = rec.TCP_ACK,
    payload: bytes = b"",
    tcp_options: bytes = b"",
) -> bytes:
    pad_len = (-len(tcp_options)) % 4
    opts = tcp_options + (b"\x00" * pad_len)
    data_offset = (20 + len(opts)) // 4
    hdr = struct.pack(
        "!HHIIBBHHH",
        src_port,
        dst_port,
        seq & 0xFFFFFFFF,
        ack & 0xFFFFFFFF,
        (data_offset << 4) & 0xF0,
        flags & 0xFF,
        65535,
        0,
        0,
    )
    return hdr + opts + payload


def build_ipv4_packet(
    src_ip: str,
    dst_ip: str,
    tcp_segment: bytes,
    ip_options: bytes = b"",
    frag_flags_offset: int = 0,
    trailing_padding: bytes = b"",
) -> bytes:
    pad_len = (-len(ip_options)) % 4
    opts = ip_options + (b"\x00" * pad_len)
    ihl = (20 + len(opts)) // 4
    total_len = 20 + len(opts) + len(tcp_segment)
    hdr = struct.pack(
        "!BBHHHBBH4s4s",
        (4 << 4) | ihl,
        0,
        total_len,
        0,
        frag_flags_offset,
        64,
        6,  # TCP
        0,
        socket.inet_pton(socket.AF_INET, src_ip),
        socket.inet_pton(socket.AF_INET, dst_ip),
    )
    return hdr + opts + tcp_segment + trailing_padding


def build_ipv6_packet(
    src_ip: str,
    dst_ip: str,
    tcp_segment: bytes,
    ext_headers: list[tuple[int, bytes]] | None = None,
) -> bytes:
    """Build IPv6 packet with optional extension headers [(proto_num, body_after_2B_hdr)]."""
    chain = bytearray()
    if ext_headers:
        first_next = ext_headers[0][0]
        for idx, (proto, extra) in enumerate(ext_headers):
            nxt = ext_headers[idx + 1][0] if idx + 1 < len(ext_headers) else 6
            if proto == 44:  # Fragment header (8 bytes total)
                frag_body = extra[:6].ljust(6, b"\x00")
                chain.extend(struct.pack("!BB", nxt, 0) + frag_body)
            else:  # Hop-by-Hop (0), Routing (43), DestOpts (60)
                total_ext = ((2 + len(extra) + 7) // 8) * 8
                hdr_ext_len = (total_ext // 8) - 1
                padded = extra.ljust(total_ext - 2, b"\x00")
                chain.extend(struct.pack("!BB", nxt, hdr_ext_len) + padded)
    else:
        first_next = 6

    payload = bytes(chain) + tcp_segment
    hdr = struct.pack(
        "!IHBB16s16s",
        6 << 28,
        len(payload),
        first_next,
        64,
        socket.inet_pton(socket.AF_INET6, src_ip),
        socket.inet_pton(socket.AF_INET6, dst_ip),
    )
    return hdr + payload


def wrap_link_layer(ip_packet: bytes, link_type: int = rec.LINKTYPE_ETHERNET, vlan_tags: list[int] | None = None) -> bytes:
    is_v6 = (ip_packet[0] >> 4) == 6
    ethertype = 0x86DD if is_v6 else 0x0800

    if link_type == rec.LINKTYPE_ETHERNET:
        dst_mac = b"\xaa\xbb\xcc\xdd\xee\x01"
        src_mac = b"\xaa\xbb\xcc\xdd\xee\x02"
        tags = bytearray()
        for vid in (vlan_tags or []):
            tags.extend(struct.pack("!HH", 0x8100, vid & 0x0FFF))
        return dst_mac + src_mac + bytes(tags) + struct.pack("!H", ethertype) + ip_packet

    if link_type == rec.LINKTYPE_LINUX_SLL:
        return struct.pack("!HHH8sH", 0, 1, 6, b"\x00" * 8, ethertype) + ip_packet

    if link_type == rec.LINKTYPE_LINUX_SLL2:
        return struct.pack("!HHIBBH8s", ethertype, 0, 1, 1, 0, 6, b"\x00" * 8) + ip_packet

    if link_type == rec.LINKTYPE_RAW:
        return ip_packet

    if link_type == rec.LINKTYPE_NULL:
        family = 10 if is_v6 else 2
        return struct.pack("<I", family) + ip_packet

    if link_type == rec.LINKTYPE_LOOP:
        family = 10 if is_v6 else 2
        return struct.pack(">I", family) + ip_packet

    raise ValueError(f"Unsupported link_type: {link_type}")


# ---------------------------------------------------------------------------
# PCAP & PCAPNG Writers
# ---------------------------------------------------------------------------


def write_pcap(
    fp: BinaryIO,
    packets: list[tuple[int, bytes]],
    link_type: int = rec.LINKTYPE_ETHERNET,
    endian: str = "<",
    nano: bool = False,
) -> None:
    if endian == "<" and not nano:
        magic = rec.PCAP_MAGIC_LE_US
    elif endian == ">" and not nano:
        magic = rec.PCAP_MAGIC_BE_US
    elif endian == "<" and nano:
        magic = rec.PCAP_MAGIC_LE_NS
    else:
        magic = rec.PCAP_MAGIC_BE_NS

    fp.write(magic)
    fp.write(struct.pack(endian + "HHiiii", 2, 4, 0, 0, 65535, link_type))
    sub_mul = 1_000_000 if nano else 1_000
    pkt_hdr = struct.Struct(endian + "IIII")
    for ts_ms, raw in packets:
        ts_sec = ts_ms // 1000
        ts_sub = (ts_ms % 1000) * sub_mul
        fp.write(pkt_hdr.pack(ts_sec, ts_sub, len(raw), len(raw)))
        fp.write(raw)


def _pcapng_block(block_type: int, body: bytes, endian: str = "<") -> bytes:
    pad = (-len(body)) % 4
    padded = body + (b"\x00" * pad)
    total_len = 12 + len(padded)
    return (
        struct.pack(endian + "II", block_type, total_len)
        + padded
        + struct.pack(endian + "I", total_len)
    )


def write_pcapng(
    fp: BinaryIO,
    packets: list[tuple[int, bytes]],
    link_type: int = rec.LINKTYPE_ETHERNET,
    endian: str = "<",
    tsresol_byte: int | None = None,
    use_spb: bool = False,
) -> None:
    # SHB
    shb_body = struct.pack(endian + "IHHq", 0x1A2B3C4D, 1, 0, -1)
    fp.write(_pcapng_block(rec.PCAPNG_SHB_TYPE, shb_body, endian))

    # IDB
    opts = bytearray()
    if tsresol_byte is not None:
        opts.extend(struct.pack(endian + "HHB3x", 9, 1, tsresol_byte))
        opts.extend(struct.pack(endian + "HH", 0, 0))
    idb_body = struct.pack(endian + "HHI", link_type, 0, 65535) + bytes(opts)
    fp.write(_pcapng_block(rec.PCAPNG_IDB_TYPE, idb_body, endian))

    is_bin = bool(tsresol_byte & 0x80) if tsresol_byte is not None else False
    exp = (tsresol_byte & 0x7F) if tsresol_byte is not None else 6

    for ts_ms, raw in packets:
        if use_spb:
            spb_body = struct.pack(endian + "I", len(raw)) + raw
            fp.write(_pcapng_block(rec.PCAPNG_SPB_TYPE, spb_body, endian))
            continue
        if not is_bin:
            ts_raw = ts_ms * (10 ** (exp - 3)) if exp >= 3 else ts_ms // (10 ** (3 - exp))
        else:
            ts_raw = (ts_ms << exp) // 1000
        ts_hi = (ts_raw >> 32) & 0xFFFFFFFF
        ts_lo = ts_raw & 0xFFFFFFFF
        epb_body = struct.pack(endian + "IIIII", 0, ts_hi, ts_lo, len(raw), len(raw)) + raw
        fp.write(_pcapng_block(rec.PCAPNG_EPB_TYPE, epb_body, endian))


# ---------------------------------------------------------------------------
# Streaming 100 MB Multi-Session Benchmark Generator
# ---------------------------------------------------------------------------


@dataclass
class BenchmarkManifest:
    pcap_path: Path
    total_bytes: int
    expected_sessions: int
    expected_decoded_frames: int
    expected_anomalies: int
    expected_retransmits: int


def generate_streaming_benchmark_pcap(
    target_path: Path,
    encode_table: rec.SboxTable,
    target_size_bytes: int = 100 * 1024 * 1024,
    num_sessions: int = 40,
) -> BenchmarkManifest:
    """Stream-write a realistic multi-session ~100 MB PCAP directly to disk.

    Includes:
    - Gateway (39036) and Game (39035) encrypted sessions with WhoAreYou handshake
    - Out-of-order TCP segments
    - TCP retransmissions
    - 0x73DE compressed container frames
    - Intentional truncated half-frames on selected sessions
    """
    bytes_per_session = max(64 * 1024, target_size_bytes // num_sessions)
    pkt_hdr_struct = struct.Struct("<IIII")
    payload_chunk_body = bytes((i & 0xFF) for i in range(1380))
    compressed_inner_body = b"Z" * 1320

    total_written = 0
    expected_decoded = 0
    expected_anomalies = 0
    expected_retransmits = 0
    ts_ms = 1_700_000_000_000

    with target_path.open("wb", buffering=1024 * 1024) as fp:
        # Global PCAP header (LE, microseconds, Ethernet)
        global_hdr = rec.PCAP_MAGIC_LE_US + struct.pack("<HHiiii", 2, 4, 0, 0, 65535, rec.LINKTYPE_ETHERNET)
        fp.write(global_hdr)
        total_written += len(global_hdr)

        def emit_pkt(ts: int, raw: bytes) -> None:
            nonlocal total_written
            hdr = pkt_hdr_struct.pack(ts // 1000, (ts % 1000) * 1000, len(raw), len(raw))
            fp.write(hdr)
            fp.write(raw)
            total_written += 16 + len(raw)

        for sess_idx in range(num_sessions):
            client_ip = f"10.0.{sess_idx // 250}.{(sess_idx % 250) + 1}"
            server_ip = "10.0.255.1"
            client_port = 40000 + sess_idx
            server_port = rec.PORT_GAME if (sess_idx % 2 == 0) else rec.PORT_GATEWAY
            gst = 2 if server_port == rec.PORT_GAME else 1
            enc_key = (rec.DEFAULT_SBOX_KEY + sess_idx * 17) & 0xFFFFFFFF
            dec_key = (rec.DEFAULT_SBOX_KEY + sess_idx * 31) & 0xFFFFFFFF

            c2s_enc = rec.SboxStreamCipher(encode_table, enc_key)
            s2c_enc = rec.SboxStreamCipher(encode_table, dec_key)

            c_seq = 1000
            s_seq = 5000

            # TCP 3-way handshake
            emit_pkt(ts_ms, wrap_link_layer(build_ipv4_packet(client_ip, server_ip, build_tcp_segment(client_port, server_port, c_seq, 0, rec.TCP_SYN))))
            c_seq += 1
            ts_ms += 1
            emit_pkt(ts_ms, wrap_link_layer(build_ipv4_packet(server_ip, client_ip, build_tcp_segment(server_port, client_port, s_seq, c_seq, rec.TCP_SYN | rec.TCP_ACK))))
            s_seq += 1
            ts_ms += 1

            # S2C WhoAreYou (plaintext)
            way_frame = build_who_are_you_frame(gst=gst, enc_key=enc_key, dec_key=dec_key)
            emit_pkt(ts_ms, wrap_link_layer(build_ipv4_packet(server_ip, client_ip, build_tcp_segment(server_port, client_port, s_seq, c_seq, rec.TCP_ACK, way_frame))))
            s_seq += len(way_frame)
            expected_decoded += 1
            ts_ms += 2

            sess_start_bytes = total_written
            frame_idx = 0
            while (total_written - sess_start_bytes) < bytes_per_session:
                # 1) C2S normal encrypted 0x55E0 frame (RollDice c2s_op=16916 -> s2c_op=23712)
                c_frame = build_wire_frame(16916, payload_chunk_body, cipher=c2s_enc)
                c_pkt = wrap_link_layer(build_ipv4_packet(client_ip, server_ip, build_tcp_segment(client_port, server_port, c_seq, s_seq, rec.TCP_ACK, c_frame)))
                c_seq = (c_seq + len(c_frame)) & 0xFFFFFFFF

                # 2) S2C frame: every 8th iteration emit a 0x73DE compressed container frame
                if (frame_idx & 7) == 0:
                    s_frame = build_compressed_container_frame(23712, compressed_inner_body, cipher=s2c_enc)
                else:
                    s_frame = build_wire_frame(23712, payload_chunk_body, cipher=s2c_enc)
                s_pkt = wrap_link_layer(build_ipv4_packet(server_ip, client_ip, build_tcp_segment(server_port, client_port, s_seq, c_seq, rec.TCP_ACK, s_frame)))
                s_seq = (s_seq + len(s_frame)) & 0xFFFFFFFF

                # Every 16th iteration: inject an out-of-order pair on C2S (2nd frame before 1st)
                if (frame_idx & 15) == 5:
                    c_frame2 = build_wire_frame(16916, payload_chunk_body, cipher=c2s_enc)
                    c_pkt2 = wrap_link_layer(build_ipv4_packet(client_ip, server_ip, build_tcp_segment(client_port, server_port, c_seq, s_seq, rec.TCP_ACK, c_frame2)))
                    c_seq = (c_seq + len(c_frame2)) & 0xFFFFFFFF
                    emit_pkt(ts_ms, c_pkt2)
                    ts_ms += 1
                    emit_pkt(ts_ms, c_pkt)
                    expected_decoded += 2
                else:
                    emit_pkt(ts_ms, c_pkt)
                    expected_decoded += 1

                # Every 20th iteration: inject an exact TCP retransmission of c_pkt
                if (frame_idx % 20) == 10:
                    emit_pkt(ts_ms, c_pkt)
                    expected_retransmits += 1

                ts_ms += 2
                emit_pkt(ts_ms, s_pkt)
                expected_decoded += 1
                ts_ms += 1
                frame_idx += 1

            # On every 4th session, append an intentional truncated half-frame before RST
            if (sess_idx % 4) == 0:
                full_tail = build_wire_frame(23712, b"TRUNCATED_PAYLOAD_DATA" * 4, cipher=s2c_enc)
                half_tail = full_tail[:24]
                emit_pkt(ts_ms, wrap_link_layer(build_ipv4_packet(server_ip, client_ip, build_tcp_segment(server_port, client_port, s_seq, c_seq, rec.TCP_ACK, half_tail))))
                s_seq = (s_seq + len(half_tail)) & 0xFFFFFFFF
                expected_anomalies += 1
                ts_ms += 1
                emit_pkt(ts_ms, wrap_link_layer(build_ipv4_packet(server_ip, client_ip, build_tcp_segment(server_port, client_port, s_seq, c_seq, rec.TCP_RST))))
            else:
                # Graceful dual-FIN close
                emit_pkt(ts_ms, wrap_link_layer(build_ipv4_packet(client_ip, server_ip, build_tcp_segment(client_port, server_port, c_seq, s_seq, rec.TCP_FIN | rec.TCP_ACK))))
                ts_ms += 1
                emit_pkt(ts_ms, wrap_link_layer(build_ipv4_packet(server_ip, client_ip, build_tcp_segment(server_port, client_port, s_seq, c_seq + 1, rec.TCP_FIN | rec.TCP_ACK))))
            ts_ms += 5

    return BenchmarkManifest(
        pcap_path=target_path,
        total_bytes=total_written,
        expected_sessions=num_sessions,
        expected_decoded_frames=expected_decoded,
        expected_anomalies=expected_anomalies,
        expected_retransmits=expected_retransmits,
    )
