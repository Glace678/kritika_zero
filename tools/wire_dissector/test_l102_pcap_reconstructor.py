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
import l102_lzma_unpacker as lzma_unpacker
import l102_pcap_reconstructor as rec
from l102_protocol_pairing import (
    OpcodeCatalog,
    PairingTable,
    SessionFifoPairer,
    annotate_jsonl_lines,
)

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
        cls.catalog = OpcodeCatalog.from_csv(OPCODES_PATH)
        cls.pairing_table = PairingTable.build(cls.catalog, SCHEMAS_PATH)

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
            pairing_table=self.pairing_table,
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

            # Spot-check JSONL lines for valid JSON, 12 mandatory fields, LZMA decode & 3-layer pairing
            lzma_ok_count = 0
            layers_seen: set[int] = set()
            with out_jsonl.open("r", encoding="utf-8") as fp:
                first_line = json.loads(fp.readline())
                self.assertTrue(REQUIRED_12_FIELDS.issubset(first_line.keys()))
                for raw_line in fp:
                    if '"lzma_format"' in raw_line:
                        item = json.loads(raw_line)
                        self.assertNotIn("error_code", item)
                        self.assertGreater(item["plain_len"], 0)
                        lzma_ok_count += 1
                    elif '"pairing_layer":2' in raw_line:
                        layers_seen.add(2)
                    elif '"pairing_layer":3' in raw_line:
                        layers_seen.add(3)
                    elif '"pairing_layer":1' in raw_line:
                        layers_seen.add(1)
            self.assertEqual(lzma_ok_count, manifest.expected_lzma_frames)
            self.assertEqual(layers_seen, {1, 2, 3})

    # ------------------------------------------------------------------
    # 7. Unified LZMA Unpacking, 3-Layer Pairing, Direction & Pipeline
    # ------------------------------------------------------------------

    def test_e2e_raw_lzma_base64_lzma_and_corrupt_offset(self) -> None:
        enc_key, dec_key = 0x22334455, 0x66778899
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        s2c_enc = rec.SboxStreamCipher(self.encode_table, dec_key)

        way = fix.build_who_are_you_frame(gst=1, enc_key=enc_key, dec_key=dec_key)
        raw_6c70 = b"EVENT_CONFIG_6C70_PLAINTEXT_" * 15
        raw_8f12 = b"PERIOD_EVENT_8F12_PLAINTEXT_" * 12
        raw_af4d = b"NPC_RENDER_AF4D_DOUBLE_LAYER_" * 10
        raw_pref = '{"bgmVolume":75,"lang":"zh-CN"}'.encode("utf-16le")

        c_pref = fix.build_lobby_pref_lzma_frame(0x80EA, raw_pref, cipher=c2s_enc)
        s_pref = fix.build_lobby_pref_lzma_frame(0x0867, raw_pref, cipher=s2c_enc)
        s_6c70 = fix.build_event_config_lzma_frame(0x6C70, raw_6c70, cipher=s2c_enc)
        s_8f12 = fix.build_event_config_lzma_frame(0x8F12, raw_8f12, trailing=b"\x09\x00\x00\x00", cipher=s2c_enc)
        af4d_body = fix.build_event_config_lzma_body(0xAF4D, raw_af4d)
        s_af4d_73de = fix.build_compressed_container_frame(0xAF4D, af4d_body, cipher=s2c_enc)

        # Corrupt 0x6C70 LZMA frame followed by a normal frame
        corrupt_offset = len(way) + len(s_pref) + len(s_6c70) + len(s_8f12) + len(s_af4d_73de)
        s_corrupt = fix.build_wire_frame(0x6C70, b"\x00\x01\x02\x03", cipher=s2c_enc)
        s_after = fix.build_wire_frame(0x0462, b"STILL_ALIVE", cipher=s2c_enc)

        s_seq = 1
        pkts = [
            (100, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GATEWAY, 51000, s_seq, 0, rec.TCP_ACK, way)))),
            (110, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.1", "10.0.0.2", fix.build_tcp_segment(51000, rec.PORT_GATEWAY, 1, 0, rec.TCP_ACK, c_pref)))),
            (128, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GATEWAY, 51000, s_seq + len(way), 0, rec.TCP_ACK, s_pref + s_6c70 + s_8f12 + s_af4d_73de + s_corrupt + s_after)))),
        ]
        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, stats, _ = self._run_on_bytes(buf.getvalue())

        self.assertEqual(stats.anomalies, 1)
        self.assertEqual(len(records), 8)
        by_op = [(r["opcode_hex"], r) for r in records]
        # 0x80EA C2S Base64-LZMA
        r_80ea = by_op[1][1]
        self.assertEqual(r_80ea["opcode_hex"], "0x80EA")
        self.assertEqual(r_80ea["plain_len"], len(raw_pref))
        self.assertEqual(r_80ea["payload_sha256"], hashlib.sha256(raw_pref).hexdigest())
        self.assertEqual(bytes.fromhex(r_80ea["payload_hex"]), raw_pref)
        # 0x0867 S2C Base64-LZMA + Layer 2 RTT pairing
        r_0867 = by_op[2][1]
        self.assertEqual(r_0867["opcode_hex"], "0x0867")
        self.assertEqual(r_0867["plain_len"], len(raw_pref))
        self.assertEqual(r_0867["payload_sha256"], hashlib.sha256(raw_pref).hexdigest())
        self.assertEqual(r_0867["rtt_ms"], 18)
        self.assertEqual(r_0867["pairing_layer"], 2)
        # 0x6C70, 0x8F12, 0xAF4D (double-layer 0x73DE + LZMA)
        for rec_item, expected_raw in ((by_op[3][1], raw_6c70), (by_op[4][1], raw_8f12), (by_op[5][1], raw_af4d)):
            self.assertEqual(rec_item["plain_len"], len(expected_raw))
            self.assertEqual(rec_item["payload_sha256"], hashlib.sha256(expected_raw).hexdigest())
            self.assertEqual(bytes.fromhex(rec_item["payload_hex"]), expected_raw)
        # Corrupt LZMA error code & exact byte offset, subsequent frame intact
        r_bad = by_op[6][1]
        self.assertEqual(r_bad["error_code"], lzma_unpacker.ERR_LZMA_CORRUPT)
        self.assertEqual(r_bad["stream_offset"], corrupt_offset)
        self.assertEqual(r_bad["plain_len"], 0)
        self.assertEqual(bytes.fromhex(by_op[7][1]["payload_hex"]), b"STILL_ALIVE")

    def test_e2e_three_layer_pairing_and_negative_rtt_clock_rollback(self) -> None:
        enc_key, dec_key = rec.DEFAULT_SBOX_KEY, rec.DEFAULT_SBOX_KEY
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        s2c_enc = rec.SboxStreamCipher(self.encode_table, dec_key)

        way = fix.build_who_are_you_frame(gst=1, enc_key=enc_key, dec_key=dec_key)
        # Layer 2: 0x712B -> 0x57B6 (LogOn)
        c_logon = fix.build_wire_frame(0x712B, b"LOGON", cipher=c2s_enc)
        s_logon = fix.build_wire_frame(0x57B6, b"LOGON_OK", cipher=s2c_enc)
        # Layer 3: 0x321F -> 0xAC10 (CashShopSystem::ListCustomPackage) with clock rollback
        c_l3 = fix.build_wire_frame(0x321F, b"L3_REQ", cipher=c2s_enc)
        s_l3 = fix.build_wire_frame(0xAC10, b"L3_RSP", cipher=s2c_enc)

        pkts = [
            (1000, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GATEWAY, 52000, 1, 0, rec.TCP_ACK, way)))),
            (1010, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.1", "10.0.0.2", fix.build_tcp_segment(52000, rec.PORT_GATEWAY, 1, 0, rec.TCP_ACK, c_logon)))),
            (1042, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GATEWAY, 52000, 1 + len(way), 0, rec.TCP_ACK, s_logon)))),
            (2000, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.1", "10.0.0.2", fix.build_tcp_segment(52000, rec.PORT_GATEWAY, 1 + len(c_logon), 0, rec.TCP_ACK, c_l3)))),
            (1985, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GATEWAY, 52000, 1 + len(way) + len(s_logon), 0, rec.TCP_ACK, s_l3)))),
        ]
        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, _, _ = self._run_on_bytes(buf.getvalue())

        self.assertEqual(len(records), 5)
        self.assertEqual(records[2]["opcode_hex"], "0x57B6")
        self.assertEqual(records[2]["rtt_ms"], 32)
        self.assertEqual(records[2]["pairing_layer"], 2)
        self.assertEqual(records[4]["opcode_hex"], "0xAC10")
        self.assertEqual(records[4]["rtt_ms"], -15)
        self.assertEqual(records[4]["pairing_layer"], 3)
        self.assertTrue(records[4].get("clock_rollback"))

    def test_direction_sensitive_0x021f_and_system_filter(self) -> None:
        enc_key, dec_key = rec.DEFAULT_SBOX_KEY, rec.DEFAULT_SBOX_KEY
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        s2c_enc = rec.SboxStreamCipher(self.encode_table, dec_key)
        way = fix.build_who_are_you_frame(gst=2, enc_key=enc_key, dec_key=dec_key)
        c_021f = fix.build_wire_frame(0x021F, b"GUILD_C2S", cipher=c2s_enc)
        s_021f = fix.build_wire_frame(0x021F, b"STAGE_S2C", cipher=s2c_enc)

        pkts = [
            (1000, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GAME, 53000, 1, 0, rec.TCP_ACK, way)))),
            (1100, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.1", "10.0.0.2", fix.build_tcp_segment(53000, rec.PORT_GAME, 1, 0, rec.TCP_ACK, c_021f)))),
            (1200, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GAME, 53000, 1 + len(way), 0, rec.TCP_ACK, s_021f)))),
        ]
        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        all_records, _, _ = self._run_on_bytes(buf.getvalue())
        self.assertEqual(all_records[1]["dir"], "C2S")
        self.assertEqual(all_records[1]["system"], "GuildSystem")
        self.assertIn("ReceiveSiegeReward", all_records[1]["opcode_name"])
        self.assertEqual(all_records[2]["dir"], "S2C")
        self.assertEqual(all_records[2]["system"], "StageSystem")
        self.assertIn("LicenseSet", all_records[2]["opcode_name"])

        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = Path(tmpdir)
            pcap_path = tmp / "dir_021f.pcap"
            out_jsonl = tmp / "stage_only.jsonl"
            pcap_path.write_bytes(buf.getvalue())
            rc = rec.main([str(pcap_path), "-o", str(out_jsonl), "--system", "StageSystem"])
            self.assertEqual(rc, 0)
            filtered = [json.loads(line) for line in out_jsonl.read_text(encoding="utf-8").splitlines() if line.strip()]
            self.assertEqual(len(filtered), 1)
            self.assertEqual(filtered[0]["dir"], "S2C")
            self.assertEqual(filtered[0]["opcode_hex"], "0x021F")
            self.assertEqual(filtered[0]["system"], "StageSystem")

    def test_pipeline_compat_with_protocol_pairing_annotate_jsonl(self) -> None:
        enc_key, dec_key = rec.DEFAULT_SBOX_KEY, rec.DEFAULT_SBOX_KEY
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        s2c_enc = rec.SboxStreamCipher(self.encode_table, dec_key)
        way = fix.build_who_are_you_frame(gst=1, enc_key=enc_key, dec_key=dec_key)
        c_logon = fix.build_wire_frame(0x712B, b"LOGON", cipher=c2s_enc)
        s_logon = fix.build_wire_frame(0x57B6, b"LOGON_OK", cipher=s2c_enc)
        # Unknown direction plaintext frame on non-standard port (A->B)
        plain_unknown_dir = fix.build_wire_frame(0x0462, b"PING_AB")

        pkts = [
            (1000, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GATEWAY, 54000, 1, 0, rec.TCP_ACK, way)))),
            (1010, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.1", "10.0.0.2", fix.build_tcp_segment(54000, rec.PORT_GATEWAY, 1, 0, rec.TCP_ACK, c_logon)))),
            (1035, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GATEWAY, 54000, 1 + len(way), 0, rec.TCP_ACK, s_logon)))),
            (1050, fix.wrap_link_layer(fix.build_ipv4_packet("10.1.0.1", "10.1.0.2", fix.build_tcp_segment(45000, 46000, 1, 0, rec.TCP_ACK, plain_unknown_dir)))),
        ]
        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        engine = rec.StreamingPcapReconstructor(
            decode_table=self.decode_table,
            catalog=self.catalog,
            pairing_table=self.pairing_table,
        )
        out = io.StringIO()
        engine.process_stream(io.BytesIO(buf.getvalue()), out)
        jsonl_lines = [line for line in out.getvalue().splitlines() if line.strip()]

        pairer = SessionFifoPairer(self.catalog, self.pairing_table)
        annotated = list(annotate_jsonl_lines(jsonl_lines, pairer))
        self.assertEqual(len(annotated), 4)
        self.assertEqual(annotated[2].opcode, 0x57B6)
        self.assertEqual(annotated[2].rtt_ms, 25)
        self.assertEqual(annotated[3].direction, "A->B")
        self.assertEqual(annotated[3].route_mode, "unknown_direction")


if __name__ == "__main__":
    unittest.main()
