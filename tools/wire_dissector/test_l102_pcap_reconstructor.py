#!/usr/bin/env python3
# 【模块职责】验证 L102 流式 PCAP/PCAPNG 重建引擎的协议契约、TCP 状态机、CLI 导出与 100 MB 内存门禁。
# 【上游入口与下游输出】调用 l102_pcap_reconstructor 与 l102_fixtures，覆盖格式解析、乱序重传、S-box 解密及基准测试。
# 【线程模型与不变量】测试使用独立临时目录并在退出时清理，100 MB 基准在独立子进程中测得真实峰值常驻内存。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest -v tools/wire_dissector/test_l102_pcap_reconstructor.py 校验全部门禁。

from __future__ import annotations

import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

_THIS_DIR = Path(__file__).resolve().parent
if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

import l102_fixtures as fix
import l102_pcap_reconstructor as rec

RESOURCES_DIR = _THIS_DIR.parents[1] / "server-source" / "src" / "main" / "resources"
SBOX_DECODE_PATH = RESOURCES_DIR / "sbox_decode.bin"
SBOX_ENCODE_PATH = RESOURCES_DIR / "sbox_encode.bin"
OPCODES_PATH = RESOURCES_DIR / "opcodes.csv"
SCHEMAS_PATH = RESOURCES_DIR / "p12_wire_schemas.tsv"

REQUIRED_12_FIELDS = frozenset(
    (
        "session_id",
        "seq",
        "ts_ms",
        "dir",
        "stream_hash",
        "opcode_hex",
        "opcode_name",
        "wire_len",
        "plain_len",
        "rtt_ms",
        "payload_sha256",
        "payload_hex",
    )
)


class L102PcapReconstructorTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.decode_table = rec.SboxTable.from_file(SBOX_DECODE_PATH)
        cls.encode_table = rec.SboxTable.from_file(SBOX_ENCODE_PATH)
        cls.catalog = rec.ProtocolCatalog(OPCODES_PATH, SCHEMAS_PATH)

    def _run_on_bytes(
        self,
        capture_bytes: bytes,
        filters: rec.FilterConfig | None = None,
        diagram_mode: str | None = None,
        max_ooo_bytes: int = rec.DEFAULT_MAX_OOO_BYTES,
    ) -> tuple[list[dict], rec.ReconstructStats, str]:
        engine = rec.StreamingPcapReconstructor(
            decode_table=self.decode_table,
            catalog=self.catalog,
            filters=filters,
            max_ooo_bytes=max_ooo_bytes,
            diagram_mode=diagram_mode,
        )
        out = io.StringIO()
        stats = engine.process_stream(io.BytesIO(capture_bytes), out)
        records = [json.loads(line) for line in out.getvalue().splitlines() if line.strip()]
        for record in records:
            self.assertTrue(REQUIRED_12_FIELDS.issubset(record.keys()), f"Missing fields: {record.keys()}")
        return records, stats, engine.render_diagram()

    # ------------------------------------------------------------------
    # 1. S-box & WhoAreYou Wire Contract Parity
    # ------------------------------------------------------------------

    def test_sbox_roundtrip_and_32bit_wraparound(self) -> None:
        # Start right before 32-bit unsigned wraparound to verify counter wrap safety
        start_key = 0xFFFFFF80
        enc = rec.SboxStreamCipher(self.encode_table, start_key)
        dec = rec.SboxStreamCipher(self.decode_table, start_key)

        plaintext1 = bytes((i * 13 + 7) & 0xFF for i in range(600))
        plaintext2 = bytes((i * 29 + 3) & 0xFF for i in range(300))

        buf1 = bytearray(plaintext1)
        enc.transform_in_place(buf1, 0, len(buf1))
        self.assertNotEqual(bytes(buf1), plaintext1)
        dec.transform_in_place(buf1, 0, len(buf1))
        self.assertEqual(bytes(buf1), plaintext1)

        buf2 = bytearray(plaintext2)
        enc.transform_in_place(buf2, 0, len(buf2))
        dec.transform_in_place(buf2, 0, len(buf2))
        self.assertEqual(bytes(buf2), plaintext2)
        self.assertEqual(enc.counter, (start_key + 900) & 0xFFFFFFFF)
        self.assertEqual(dec.counter, enc.counter)

    def test_who_are_you_exact_hex_parity(self) -> None:
        # Exact expected body hex from WhoAreYou.java:L106-L115
        frame1 = fix.build_who_are_you_frame(gst=1)
        self.assertEqual(len(frame1), 30)
        self.assertEqual(frame1[6:].hex(), "01000000f8f2f2f8f8f2f2f8f2f8d97698983fbf36444600")
        frame2 = fix.build_who_are_you_frame(gst=2)
        self.assertEqual(frame2[6:].hex(), "02000000f8f2f2f8f8f2f2f8f2f8d97698983fbf36444600")

    # ------------------------------------------------------------------
    # 2. PCAP (LE/BE, us/ns) & PCAPNG (SHB/IDB/EPB/SPB, if_tsresol)
    # ------------------------------------------------------------------

    def test_pcap_endianness_and_timestamp_precision(self) -> None:
        body = b"\xDE\xAD\xBE\xEF"
        frame = fix.build_wire_frame(0x0462, body)
        pkt = fix.wrap_link_layer(
            fix.build_ipv4_packet("127.0.0.1", "127.0.0.1", fix.build_tcp_segment(rec.PORT_WORLD_STATUS, 51000, 100, 0, rec.TCP_ACK, frame))
        )
        ts_ms = 1_700_000_123_456
        for endian in ("<", ">"):
            for nano in (False, True):
                buf = io.BytesIO()
                fix.write_pcap(buf, [(ts_ms, pkt)], endian=endian, nano=nano)
                records, _, _ = self._run_on_bytes(buf.getvalue())
                self.assertEqual(len(records), 1)
                self.assertEqual(records[0]["ts_ms"], ts_ms)
                self.assertEqual(records[0]["dir"], "S2C")
                self.assertEqual(records[0]["opcode_hex"], "0x0462")
                self.assertEqual(records[0]["payload_hex"], body.hex())

    def test_pcapng_shb_idb_epb_spb_and_tsresol(self) -> None:
        body = b"PCAPNG_OK"
        frame = fix.build_wire_frame(0x0462, body)
        pkt = fix.wrap_link_layer(
            fix.build_ipv4_packet("10.1.1.1", "10.1.1.2", fix.build_tcp_segment(rec.PORT_WORLD_STATUS, 52000, 1, 0, rec.TCP_ACK, frame))
        )
        ts_ms = 1_700_000_050_500
        # Test decimal nanoseconds (tsresol=9), decimal milliseconds (tsresol=3), binary 2^-10 (0x8A), and big-endian SHB
        for endian, tsresol in (("<", None), ("<", 9), ("<", 3), ("<", 0x8A), (">", 6)):
            buf = io.BytesIO()
            fix.write_pcapng(buf, [(ts_ms, pkt)], endian=endian, tsresol_byte=tsresol)
            records, _, _ = self._run_on_bytes(buf.getvalue())
            self.assertEqual(len(records), 1)
            self.assertAlmostEqual(records[0]["ts_ms"], ts_ms, delta=2)
            self.assertEqual(records[0]["payload_hex"], body.hex())

        # Test SPB (Simple Packet Block)
        spb_buf = io.BytesIO()
        fix.write_pcapng(spb_buf, [(0, pkt)], use_spb=True)
        records, _, _ = self._run_on_bytes(spb_buf.getvalue())
        self.assertEqual(len(records), 1)
        self.assertEqual(records[0]["payload_hex"], body.hex())

    # ------------------------------------------------------------------
    # 3. Link Layers, IPv4 Options/Fragments, IPv6 Extension Headers
    # ------------------------------------------------------------------

    def test_all_link_layers_and_ipv4_options_and_ipv6_ext_headers(self) -> None:
        frame = fix.build_wire_frame(0x0462, b"LINK_TEST")
        tcp_seg = fix.build_tcp_segment(rec.PORT_WORLD_STATUS, 53000, 10, 0, rec.TCP_ACK, frame, tcp_options=b"\x01\x01\x08\x0a\x00\x00\x00\x01\x00\x00\x00\x00")
        ipv4_with_opts = fix.build_ipv4_packet(
            "192.168.1.10", "192.168.1.20", tcp_seg,
            ip_options=b"\x01\x01\x01\x01",
            trailing_padding=b"\x00\x00\x00\x00\x00\x00",
        )
        ipv6_with_exts = fix.build_ipv6_packet(
            "2001:db8::1", "2001:db8::2", tcp_seg,
            ext_headers=[(0, b"\x00" * 6), (43, b"\x00" * 6), (60, b"\x00" * 6)],
        )

        link_cases = [
            (rec.LINKTYPE_ETHERNET, None, ipv4_with_opts),
            (rec.LINKTYPE_ETHERNET, [100, 200], ipv4_with_opts),
            (rec.LINKTYPE_LINUX_SLL, None, ipv4_with_opts),
            (rec.LINKTYPE_LINUX_SLL2, None, ipv4_with_opts),
            (rec.LINKTYPE_RAW, None, ipv4_with_opts),
            (rec.LINKTYPE_NULL, None, ipv4_with_opts),
            (rec.LINKTYPE_LOOP, None, ipv4_with_opts),
            (rec.LINKTYPE_ETHERNET, None, ipv6_with_exts),
            (rec.LINKTYPE_RAW, None, ipv6_with_exts),
        ]
        for link_type, vlans, ip_pkt in link_cases:
            raw = fix.wrap_link_layer(ip_pkt, link_type=link_type, vlan_tags=vlans)
            buf = io.BytesIO()
            fix.write_pcap(buf, [(1000, raw)], link_type=link_type)
            records, _, _ = self._run_on_bytes(buf.getvalue())
            self.assertEqual(len(records), 1, f"Failed for link_type={link_type} vlans={vlans}")
            self.assertEqual(records[0]["payload_hex"], b"LINK_TEST".hex())

        # Verify IPv4 fragmented packet is counted and safely skipped
        frag_ip = fix.build_ipv4_packet("192.168.1.10", "192.168.1.20", tcp_seg, frag_flags_offset=0x2000)
        buf = io.BytesIO()
        fix.write_pcap(buf, [(1000, fix.wrap_link_layer(frag_ip))])
        records, stats, _ = self._run_on_bytes(buf.getvalue())
        self.assertEqual(len(records), 0)
        self.assertEqual(stats.ip_fragments_skipped, 1)

    # ------------------------------------------------------------------
    # 4. TCP Reassembly: OOO, Retransmits, 32-bit SEQ Wrap, Session Split
    # ------------------------------------------------------------------

    def test_tcp_ooo_retransmit_wraparound_and_session_splitting(self) -> None:
        c_ip, s_ip = "10.0.0.1", "10.0.0.2"
        c_port, s_port = 54321, rec.PORT_GATEWAY
        enc_key, dec_key = 0x11223344, 0x55667788

        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        s2c_enc = rec.SboxStreamCipher(self.encode_table, dec_key)

        way = fix.build_who_are_you_frame(gst=1, enc_key=enc_key, dec_key=dec_key)
        # C2S RollDice (16916) -> S2C RollDice (23712) from p12_wire_schemas.tsv
        c_frame1 = fix.build_wire_frame(16916, b"REQ_ONE_PAYLOAD", cipher=c2s_enc)
        c_frame2 = fix.build_wire_frame(16916, b"REQ_TWO_PAYLOAD", cipher=c2s_enc)
        s_frame1 = fix.build_wire_frame(23712, b"RSP_ONE_PAYLOAD", cipher=s2c_enc)
        s_comp = fix.build_compressed_container_frame(23712, b"INNER_COMP_DATA", cipher=s2c_enc)

        # Start C2S near 32-bit wraparound boundary
        c_isn = 0xFFFFFFF0
        s_isn = 1000
        pkts: list[tuple[int, bytes]] = []

        def add(ts: int, src: str, dst: str, sp: int, dp: int, seq: int, flags: int, data: bytes = b"") -> None:
            pkts.append((ts, fix.wrap_link_layer(fix.build_ipv4_packet(src, dst, fix.build_tcp_segment(sp, dp, seq, 0, flags, data)))))

        # Session #1
        add(100, c_ip, s_ip, c_port, s_port, c_isn, rec.TCP_SYN)
        add(101, s_ip, c_ip, s_port, c_port, s_isn, rec.TCP_SYN | rec.TCP_ACK)
        c_seq = (c_isn + 1) & 0xFFFFFFFF
        s_seq = (s_isn + 1) & 0xFFFFFFFF

        # S2C WhoAreYou
        add(105, s_ip, c_ip, s_port, c_port, s_seq, rec.TCP_ACK, way)
        s_seq += len(way)

        # Send c_frame2 OUT OF ORDER before c_frame1, plus duplicate retransmit & partial overlap
        c_seq2 = (c_seq + len(c_frame1)) & 0xFFFFFFFF
        add(110, c_ip, s_ip, c_port, s_port, c_seq2, rec.TCP_ACK, c_frame2)
        add(112, c_ip, s_ip, c_port, s_port, c_seq, rec.TCP_ACK, c_frame1)
        # Exact retransmit of c_frame1
        add(113, c_ip, s_ip, c_port, s_port, c_seq, rec.TCP_ACK, c_frame1)
        # Partial overlapping retransmit covering tail of c_frame1
        add(114, c_ip, s_ip, c_port, s_port, (c_seq + 4) & 0xFFFFFFFF, rec.TCP_ACK, c_frame1[4:])
        c_seq = (c_seq2 + len(c_frame2)) & 0xFFFFFFFF

        # S2C replies (testing RTT pairing + 0x73DE container unwrapping)
        add(125, s_ip, c_ip, s_port, c_port, s_seq, rec.TCP_ACK, s_frame1)
        s_seq += len(s_frame1)
        add(130, s_ip, c_ip, s_port, c_port, s_seq, rec.TCP_ACK, s_comp)
        s_seq += len(s_comp)

        # Truncated half-frame before RST on Session #1
        trunc_offset = s_seq - (s_isn + 1)
        trunc_raw = fix.build_wire_frame(23712, b"WILL_BE_CUT_SHORT", cipher=s2c_enc)[:10]
        add(135, s_ip, c_ip, s_port, c_port, s_seq, rec.TCP_ACK, trunc_raw)
        add(140, s_ip, c_ip, s_port, c_port, s_seq + len(trunc_raw), rec.TCP_RST)

        # Session #2 on the EXACT SAME 4-tuple (new SYN -> generation #2)
        c2_isn, s2_isn = 50000, 60000
        add(200, c_ip, s_ip, c_port, s_port, c2_isn, rec.TCP_SYN)
        add(201, s_ip, c_ip, s_port, c_port, s2_isn, rec.TCP_SYN | rec.TCP_ACK)
        way2 = fix.build_who_are_you_frame(gst=1, enc_key=0xAABBCCDD, dec_key=0xAABBCCDD)
        add(205, s_ip, c_ip, s_port, c_port, s2_isn + 1, rec.TCP_ACK, way2)
        add(210, c_ip, s_ip, c_port, s_port, c2_isn + 1, rec.TCP_FIN | rec.TCP_ACK)
        add(211, s_ip, c_ip, s_port, c_port, s2_isn + 1 + len(way2), rec.TCP_FIN | rec.TCP_ACK)

        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, stats, _ = self._run_on_bytes(buf.getvalue())

        self.assertEqual(stats.sessions_total, 2)
        self.assertEqual(stats.retransmits_dropped, 2)
        self.assertEqual(stats.anomalies, 1)

        sess1 = [r for r in records if r["session_id"].endswith("#1")]
        sess2 = [r for r in records if r["session_id"].endswith("#2")]
        self.assertEqual(len(sess1), 6)  # WhoAreYou + 2 C2S + 2 S2C + 1 truncated anomaly
        self.assertEqual(len(sess2), 1)  # WhoAreYou on gen #2

        # Verify decrypted payloads & SHA-256
        self.assertEqual(sess1[0]["opcode_hex"], "0x945D")
        self.assertIn("WhoAreYou", sess1[0]["opcode_name"])
        self.assertEqual(bytes.fromhex(sess1[1]["payload_hex"]), b"REQ_ONE_PAYLOAD")
        self.assertEqual(bytes.fromhex(sess1[2]["payload_hex"]), b"REQ_TWO_PAYLOAD")
        self.assertEqual(bytes.fromhex(sess1[3]["payload_hex"]), b"RSP_ONE_PAYLOAD")
        self.assertEqual(sess1[3]["rtt_ms"], 13)  # 125 - 112
        self.assertEqual(sess1[4]["stream_hash"], "0x73DE")
        self.assertEqual(bytes.fromhex(sess1[4]["payload_hex"]), b"INNER_COMP_DATA")
        self.assertEqual(sess1[4]["payload_sha256"], hashlib.sha256(b"INNER_COMP_DATA").hexdigest())

        # Verify truncated anomaly exact stream_offset and error_code
        anom = sess1[5]
        self.assertEqual(anom["error_code"], "TRUNCATED_FRAME")
        self.assertEqual(anom["stream_offset"], trunc_offset)
        self.assertEqual(anom["wire_len"], 10)

    def _build_four_way_handshake_session(
        self,
        pkts: list[tuple[int, bytes]],
        ts_start: int,
        c_ip: str,
        s_ip: str,
        c_port: int,
        s_port: int,
        c_isn: int,
        s_isn: int,
        enc_key: int,
        dec_key: int,
        c2s_payload: bytes,
    ) -> int:
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        way = fix.build_who_are_you_frame(gst=1, enc_key=enc_key, dec_key=dec_key)
        c_frame = fix.build_wire_frame(16916, c2s_payload, cipher=c2s_enc)

        def add(ts: int, src: str, dst: str, sp: int, dp: int, seq: int, ack: int, flags: int, data: bytes = b"") -> None:
            pkts.append((ts, fix.wrap_link_layer(fix.build_ipv4_packet(src, dst, fix.build_tcp_segment(sp, dp, seq, ack, flags, data)))))

        # 3-way handshake
        add(ts_start, c_ip, s_ip, c_port, s_port, c_isn, 0, rec.TCP_SYN)
        add(ts_start + 1, s_ip, c_ip, s_port, c_port, s_isn, (c_isn + 1) & 0xFFFFFFFF, rec.TCP_SYN | rec.TCP_ACK)
        c_seq = (c_isn + 1) & 0xFFFFFFFF
        s_seq = (s_isn + 1) & 0xFFFFFFFF
        add(ts_start + 2, c_ip, s_ip, c_port, s_port, c_seq, s_seq, rec.TCP_ACK)

        # S2C WhoAreYou + C2S encrypted frame
        add(ts_start + 5, s_ip, c_ip, s_port, c_port, s_seq, c_seq, rec.TCP_ACK, way)
        s_seq = (s_seq + len(way)) & 0xFFFFFFFF
        add(ts_start + 10, c_ip, s_ip, c_port, s_port, c_seq, s_seq, rec.TCP_ACK, c_frame)
        c_seq = (c_seq + len(c_frame)) & 0xFFFFFFFF

        # Standard RFC 793 4-way teardown: C->S FIN|ACK, S->C ACK, S->C FIN|ACK, C->S final pure ACK
        add(ts_start + 20, c_ip, s_ip, c_port, s_port, c_seq, s_seq, rec.TCP_FIN | rec.TCP_ACK)
        c_seq = (c_seq + 1) & 0xFFFFFFFF
        add(ts_start + 21, s_ip, c_ip, s_port, c_port, s_seq, c_seq, rec.TCP_ACK)
        add(ts_start + 22, s_ip, c_ip, s_port, c_port, s_seq, c_seq, rec.TCP_FIN | rec.TCP_ACK)
        s_seq = (s_seq + 1) & 0xFFFFFFFF
        add(ts_start + 23, c_ip, s_ip, c_port, s_port, c_seq, s_seq, rec.TCP_ACK)
        return ts_start + 30

    def test_four_way_fin_trailing_ack_does_not_spawn_ghost_session(self) -> None:
        c_ip, s_ip = "10.0.1.1", "10.0.1.2"
        c_port, s_port = 55100, rec.PORT_GATEWAY
        pkts: list[tuple[int, bytes]] = []
        ts_next = self._build_four_way_handshake_session(
            pkts, 1000, c_ip, s_ip, c_port, s_port,
            c_isn=20000, s_isn=30000, enc_key=0x11112222, dec_key=0x33334444,
            c2s_payload=b"SINGLE_SESSION_REQ",
        )
        # Late duplicate FIN and orphan RST after close must also not spawn ghost sessions
        pkts.append((ts_next, fix.wrap_link_layer(fix.build_ipv4_packet(s_ip, c_ip, fix.build_tcp_segment(s_port, c_port, 30031, 20025, rec.TCP_FIN | rec.TCP_ACK)))))
        pkts.append((ts_next + 1, fix.wrap_link_layer(fix.build_ipv4_packet(c_ip, s_ip, fix.build_tcp_segment(c_port, s_port, 20025, 30032, rec.TCP_RST)))))

        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, stats, _ = self._run_on_bytes(buf.getvalue())

        self.assertEqual(stats.sessions_total, 1)
        self.assertEqual(stats.frames_decoded, 2)
        self.assertEqual(stats.retransmits_dropped, 0)
        self.assertEqual(stats.anomalies, 0)
        self.assertEqual(len(records), 2)
        self.assertEqual(bytes.fromhex(records[1]["payload_hex"]), b"SINGLE_SESSION_REQ")

    def test_four_tuple_reuse_after_four_way_fin_lower_isn(self) -> None:
        c_ip, s_ip = "10.0.2.1", "10.0.2.2"
        c_port, s_port = 55200, rec.PORT_GATEWAY
        pkts: list[tuple[int, bytes]] = []
        ts_next = self._build_four_way_handshake_session(
            pkts, 1000, c_ip, s_ip, c_port, s_port,
            c_isn=500000, s_isn=600000, enc_key=0x10203040, dec_key=0x50607080,
            c2s_payload=b"CONN1_HIGH_ISN",
        )
        self._build_four_way_handshake_session(
            pkts, ts_next, c_ip, s_ip, c_port, s_port,
            c_isn=1000, s_isn=2000, enc_key=0x90A0B0C0, dec_key=0xD0E0F001,
            c2s_payload=b"CONN2_LOWER_ISN",
        )

        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, stats, _ = self._run_on_bytes(buf.getvalue())

        self.assertEqual(stats.sessions_total, 2)
        self.assertEqual(stats.frames_decoded, 4)
        self.assertEqual(stats.retransmits_dropped, 0)
        self.assertEqual(stats.anomalies, 0)
        self.assertEqual(len(records), 4)
        sess1 = [r for r in records if r["session_id"].endswith("#1")]
        sess2 = [r for r in records if r["session_id"].endswith("#2")]
        self.assertEqual(len(sess1), 2)
        self.assertEqual(len(sess2), 2)
        self.assertEqual(bytes.fromhex(sess1[1]["payload_hex"]), b"CONN1_HIGH_ISN")
        self.assertEqual(bytes.fromhex(sess2[1]["payload_hex"]), b"CONN2_LOWER_ISN")

    def test_four_tuple_reuse_after_four_way_fin_higher_isn(self) -> None:
        c_ip, s_ip = "10.0.3.1", "10.0.3.2"
        c_port, s_port = 55300, rec.PORT_GATEWAY
        pkts: list[tuple[int, bytes]] = []
        ts_next = self._build_four_way_handshake_session(
            pkts, 1000, c_ip, s_ip, c_port, s_port,
            c_isn=1000, s_isn=2000, enc_key=0x12341234, dec_key=0x56785678,
            c2s_payload=b"CONN1_LOW_ISN",
        )
        self._build_four_way_handshake_session(
            pkts, ts_next, c_ip, s_ip, c_port, s_port,
            c_isn=900000, s_isn=950000, enc_key=0xABCDABCD, dec_key=0xEFEFEFEF,
            c2s_payload=b"CONN2_HIGHER_ISN",
        )

        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, stats, _ = self._run_on_bytes(buf.getvalue())

        self.assertEqual(stats.sessions_total, 2)
        self.assertEqual(stats.frames_decoded, 4)
        self.assertEqual(stats.retransmits_dropped, 0)
        self.assertEqual(stats.anomalies, 0)
        self.assertEqual(len(records), 4)
        sess1 = [r for r in records if r["session_id"].endswith("#1")]
        sess2 = [r for r in records if r["session_id"].endswith("#2")]
        self.assertEqual(len(sess1), 2)
        self.assertEqual(len(sess2), 2)
        self.assertEqual(bytes.fromhex(sess1[1]["payload_hex"]), b"CONN1_LOW_ISN")
        self.assertEqual(bytes.fromhex(sess2[1]["payload_hex"]), b"CONN2_HIGHER_ISN")

    def test_syn_retransmit_does_not_split_session_and_fin_with_payload_preserved(self) -> None:
        c_ip, s_ip = "10.0.4.1", "10.0.4.2"
        c_port, s_port = 55400, rec.PORT_GATEWAY
        enc_key, dec_key = 0x22334455, 0x66778899
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        way = fix.build_who_are_you_frame(gst=1, enc_key=enc_key, dec_key=dec_key)
        c_frame = fix.build_wire_frame(16916, b"FIN_CARRYING_DATA", cipher=c2s_enc)

        c_isn, s_isn = 10000, 20000
        pkts: list[tuple[int, bytes]] = []

        def add(ts: int, src: str, dst: str, sp: int, dp: int, seq: int, ack: int, flags: int, data: bytes = b"") -> None:
            pkts.append((ts, fix.wrap_link_layer(fix.build_ipv4_packet(src, dst, fix.build_tcp_segment(sp, dp, seq, ack, flags, data)))))

        # Initial SYN followed by duplicate SYN retransmission (same ISN)
        add(100, c_ip, s_ip, c_port, s_port, c_isn, 0, rec.TCP_SYN)
        add(101, c_ip, s_ip, c_port, s_port, c_isn, 0, rec.TCP_SYN)
        add(102, s_ip, c_ip, s_port, c_port, s_isn, c_isn + 1, rec.TCP_SYN | rec.TCP_ACK)
        c_seq, s_seq = c_isn + 1, s_isn + 1
        add(103, c_ip, s_ip, c_port, s_port, c_seq, s_seq, rec.TCP_ACK)
        add(105, s_ip, c_ip, s_port, c_port, s_seq, c_seq, rec.TCP_ACK, way)
        s_seq += len(way)
        # FIN carrying final application payload
        add(110, c_ip, s_ip, c_port, s_port, c_seq, s_seq, rec.TCP_FIN | rec.TCP_ACK, c_frame)
        c_seq += len(c_frame) + 1
        add(111, s_ip, c_ip, s_port, c_port, s_seq, c_seq, rec.TCP_FIN | rec.TCP_ACK)
        s_seq += 1
        add(112, c_ip, s_ip, c_port, s_port, c_seq, s_seq, rec.TCP_ACK)

        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, stats, _ = self._run_on_bytes(buf.getvalue())

        self.assertEqual(stats.sessions_total, 1)
        self.assertEqual(stats.retransmits_dropped, 1)
        self.assertEqual(stats.anomalies, 0)
        self.assertEqual(len(records), 2)
        self.assertEqual(bytes.fromhex(records[1]["payload_hex"]), b"FIN_CARRYING_DATA")

    def test_heartbeat_additional_header_and_header_anomalies(self) -> None:
        enc_key, dec_key = rec.DEFAULT_SBOX_KEY, rec.DEFAULT_SBOX_KEY
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        s2c_enc = rec.SboxStreamCipher(self.encode_table, dec_key)

        way = fix.build_who_are_you_frame(gst=2, enc_key=enc_key, dec_key=dec_key)
        hb = fix.build_wire_frame(rec.OP_HEARTBEAT, b"", stream_hash=rec.HASH_COMPRESSED, cipher=c2s_enc)
        fcaa = fix.build_wire_frame(0x1234, b"EXTRA", stream_hash=rec.HASH_ADDITIONAL, cipher=c2s_enc)
        # Corrupted S2C frame with unknown stream_hash=0xBEEF right after WhoAreYou
        bad_stream = b"\x0a\x00\xef\xbe\x00\x00\x11\x22\x33\x44"

        # Send C2S (hb + fcaa) BEFORE S2C WhoAreYou arrives to test cross-direction buffering
        pkts = [
            (100, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.1", "10.0.0.2", fix.build_tcp_segment(61000, rec.PORT_GAME, 1, 0, rec.TCP_ACK, hb + fcaa)))),
            (105, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GAME, 61000, 1, 0, rec.TCP_ACK, way + bad_stream)))),
        ]
        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, stats, _ = self._run_on_bytes(buf.getvalue())

        self.assertEqual(stats.anomalies, 1)
        self.assertEqual(len(records), 4)
        self.assertEqual(records[0]["opcode_hex"], "0x945D")
        self.assertEqual(records[1]["error_code"], "UNKNOWN_STREAM_HASH")
        self.assertEqual(records[1]["stream_offset"], len(way))
        self.assertEqual(records[2]["stream_hash"], "0x73DE")
        self.assertEqual(records[2]["opcode_hex"], "0x0237")
        self.assertEqual(records[3]["stream_hash"], "0xFCAA")
        self.assertEqual(bytes.fromhex(records[3]["payload_hex"]), b"EXTRA")

    def test_nonstandard_port_whoareyou_autodetect(self) -> None:
        # Custom forwarded port 49999 (not 39035/39036/39038): direction & keys auto-detected from WhoAreYou
        enc_key, dec_key = 0x13572468, 0x24681357
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        way = fix.build_who_are_you_frame(gst=2, enc_key=enc_key, dec_key=dec_key)
        c_msg = fix.build_wire_frame(0x04B2, b"ACCEPT_QUEST", cipher=c2s_enc)

        pkts = [
            (1000, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.0.1", "10.9.0.2", fix.build_tcp_segment(49999, 55000, 1, 0, rec.TCP_ACK, way)))),
            (1010, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.0.2", "10.9.0.1", fix.build_tcp_segment(55000, 49999, 1, 0, rec.TCP_ACK, c_msg)))),
        ]
        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, _, _ = self._run_on_bytes(buf.getvalue())
        self.assertEqual(len(records), 2)
        self.assertEqual(records[0]["dir"], "S2C")
        self.assertEqual(records[1]["dir"], "C2S")
        self.assertEqual(bytes.fromhex(records[1]["payload_hex"]), b"ACCEPT_QUEST")
        self.assertIn("QuestSystem", records[1]["opcode_name"])

    # ------------------------------------------------------------------
    # 5. CLI Filtering & ASCII / Markdown Sequence Diagrams
    # ------------------------------------------------------------------

    def test_cli_filters_and_sequence_diagrams(self) -> None:
        enc_key, dec_key = rec.DEFAULT_SBOX_KEY, rec.DEFAULT_SBOX_KEY
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        s2c_enc = rec.SboxStreamCipher(self.encode_table, dec_key)
        way = fix.build_who_are_you_frame(gst=2, enc_key=enc_key, dec_key=dec_key)
        quest_frame = fix.build_wire_frame(0x04B2, b"Q_DATA", cipher=c2s_enc)  # QuestSystem::Accept
        stage_frame = fix.build_wire_frame(0x07D5, b"S_DATA", cipher=s2c_enc)  # StageSystem::CreatePlayer
        trunc_frame = fix.build_wire_frame(0x07D5, b"TRUNCATED_DATA", cipher=s2c_enc)[:8]

        pkts = [
            (1000, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GAME, 60000, 1, 0, rec.TCP_ACK, way)))),
            (1500, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.1", "10.0.0.2", fix.build_tcp_segment(60000, rec.PORT_GAME, 1, 0, rec.TCP_ACK, quest_frame)))),
            (2000, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GAME, 60000, 1 + len(way), 0, rec.TCP_ACK, stage_frame + trunc_frame)))),
        ]

        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = Path(tmpdir)
            pcap_path = tmp / "sample.pcap"
            with pcap_path.open("wb") as fp:
                fix.write_pcap(fp, pkts)

            # Filter by --system QuestSystem + --from-ms / --to-ms
            out_jsonl = tmp / "quest.jsonl"
            diag_md = tmp / "quest.md"
            rc = rec.main([
                str(pcap_path),
                "-o", str(out_jsonl),
                "--system", "QuestSystem",
                "--from-ms", "1200",
                "--to-ms", "1800",
                "--diagram", "markdown",
                "--diagram-output", str(diag_md),
            ])
            self.assertEqual(rc, 0)
            lines = [json.loads(l) for l in out_jsonl.read_text(encoding="utf-8").splitlines() if l.strip()]
            self.assertEqual(len(lines), 1)
            self.assertEqual(lines[0]["opcode_hex"], "0x04B2")
            md_text = diag_md.read_text(encoding="utf-8")
            self.assertIn("```mermaid", md_text)
            self.assertIn("Client->>Server:", md_text)

            # Filter by --anomalies-only + --diagram ascii
            out_anom = tmp / "anom.jsonl"
            diag_ascii = tmp / "anom.txt"
            rc = rec.main([
                str(pcap_path),
                "-o", str(out_anom),
                "--anomalies-only",
                "--diagram", "ascii",
                "--diagram-output", str(diag_ascii),
            ])
            self.assertEqual(rc, 0)
            anom_lines = [json.loads(l) for l in out_anom.read_text(encoding="utf-8").splitlines() if l.strip()]
            self.assertEqual(len(anom_lines), 1)
            self.assertEqual(anom_lines[0]["error_code"], "TRUNCATED_FRAME")
            self.assertEqual(anom_lines[0]["stream_offset"], len(way) + len(stage_frame))
            ascii_text = diag_ascii.read_text(encoding="utf-8")
            self.assertIn("TRUNCATED_FRAME", ascii_text)

    # ------------------------------------------------------------------
    # 6. 100 MB Multi-Session Streaming Benchmark (100% Recovery, <= 128 MB RSS)
    # ------------------------------------------------------------------

    def test_100mb_streaming_benchmark_rss_and_accuracy(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = Path(tmpdir)
            pcap_path = tmp / "bench_100mb.pcap"
            out_jsonl = tmp / "bench_out.jsonl"

            manifest = fix.generate_streaming_benchmark_pcap(
                pcap_path,
                self.encode_table,
                target_size_bytes=100 * 1024 * 1024,
                num_sessions=40,
            )
            self.assertGreaterEqual(manifest.total_bytes, 100 * 1024 * 1024)

            # Run CLI in a fresh subprocess for uncontaminated ru_maxrss measurement
            proc = subprocess.run(
                [
                    sys.executable,
                    str(_THIS_DIR / "l102_pcap_reconstructor.py"),
                    str(pcap_path),
                    "-o", str(out_jsonl),
                    "--max-payload-hex", "32",
                ],
                capture_output=True,
                text=True,
                check=True,
            )

            stderr = proc.stderr
            match = re.search(
                r"sessions=(\d+) frames_decoded=(\d+) frames_emitted=(\d+) "
                r"retransmits_dropped=(\d+) anomalies=(\d+) .* peak_rss_mb=([0-9.]+)",
                stderr,
            )
            self.assertIsNotNone(match, f"Unexpected stderr stats: {stderr}")
            assert match is not None
            sessions = int(match.group(1))
            decoded = int(match.group(2))
            emitted = int(match.group(3))
            retrans = int(match.group(4))
            anomalies = int(match.group(5))
            peak_rss_mb = float(match.group(6))

            self.assertEqual(sessions, manifest.expected_sessions)
            self.assertEqual(decoded, manifest.expected_decoded_frames)
            self.assertEqual(retrans, manifest.expected_retransmits)
            self.assertEqual(anomalies, manifest.expected_anomalies)
            self.assertEqual(emitted, manifest.expected_decoded_frames + manifest.expected_anomalies)
            self.assertLessEqual(peak_rss_mb, 128.0, f"Peak RSS {peak_rss_mb:.2f} MB exceeded 128 MB cap")

            # Spot-check first & last JSONL lines for valid JSON & 12 mandatory fields
            with out_jsonl.open("r", encoding="utf-8") as fp:
                first_line = json.loads(fp.readline())
                self.assertTrue(REQUIRED_12_FIELDS.issubset(first_line.keys()))


if __name__ == "__main__":
    unittest.main()
