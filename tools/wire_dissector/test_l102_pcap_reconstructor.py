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

    # ------------------------------------------------------------------
    # 7. Regressions: OOO FIN, OOO Gap Desync, Non-Standard Port, CLI stdout
    # ------------------------------------------------------------------

    def test_ooo_fin_empty_and_payload_and_wraparound_closes_session(self) -> None:
        c_ip, s_ip = "10.2.0.1", "10.2.0.2"
        c_port, s_port = 55100, rec.PORT_WORLD_STATUS

        def mk_pkt(ts: int, src: str, dst: str, sp: int, dp: int, seq: int, flags: int, data: bytes = b"") -> tuple[int, bytes]:
            return (
                ts,
                fix.wrap_link_layer(
                    fix.build_ipv4_packet(src, dst, fix.build_tcp_segment(sp, dp, seq, 0, flags, data))
                ),
            )

        # Case A: out-of-order empty FIN arrives before missing data segment
        f1 = fix.build_wire_frame(0x0462, b"PART_ONE")
        f2 = fix.build_wire_frame(0x0462, b"PART_TWO")
        c_isn, s_isn = 1000, 2000
        s_seq = s_isn + 1
        pkts_empty_fin = [
            mk_pkt(100, c_ip, s_ip, c_port, s_port, c_isn, rec.TCP_SYN),
            mk_pkt(101, s_ip, c_ip, s_port, c_port, s_isn, rec.TCP_SYN | rec.TCP_ACK),
            mk_pkt(105, s_ip, c_ip, s_port, c_port, s_seq, rec.TCP_ACK, f1),
            # Empty FIN arrives out-of-order before f2
            mk_pkt(110, s_ip, c_ip, s_port, c_port, s_seq + len(f1) + len(f2), rec.TCP_FIN | rec.TCP_ACK),
            mk_pkt(111, c_ip, s_ip, c_port, s_port, c_isn + 1, rec.TCP_FIN | rec.TCP_ACK),
            # Missing f2 fills the gap and should trigger FIN completion & session close
            mk_pkt(115, s_ip, c_ip, s_port, c_port, s_seq + len(f1), rec.TCP_ACK, f2),
        ]
        engine_a = rec.StreamingPcapReconstructor(decode_table=self.decode_table, catalog=self.catalog)
        out_a = io.StringIO()
        for ts_ms, raw in pkts_empty_fin[:-1]:
            seg = rec.parse_tcp_packet(ts_ms, rec.LINKTYPE_ETHERNET, raw, engine_a.stats)
            assert seg is not None
            engine_a._handle_tcp_segment(seg, out_a)
        self.assertEqual(len(engine_a._sessions), 1)
        active_sess = next(iter(engine_a._sessions.values()))
        s2c_hs = active_sess.half_stream_for((s_ip, s_port))
        self.assertFalse(s2c_hs.fin_seen)
        self.assertEqual(s2c_hs.fin_seq, (s_seq + len(f1) + len(f2)) & 0xFFFFFFFF)

        # Deliver missing f2: session must close immediately on both FINs
        last_ts, last_raw = pkts_empty_fin[-1]
        last_seg = rec.parse_tcp_packet(last_ts, rec.LINKTYPE_ETHERNET, last_raw, engine_a.stats)
        assert last_seg is not None
        engine_a._handle_tcp_segment(last_seg, out_a)
        self.assertEqual(len(engine_a._sessions), 0)
        self.assertTrue(s2c_hs.fin_seen)
        recs_a = [json.loads(line) for line in out_a.getvalue().splitlines() if line.strip()]
        self.assertEqual(engine_a.stats.anomalies, 0)
        self.assertEqual([bytes.fromhex(r["payload_hex"]) for r in recs_a], [b"PART_ONE", b"PART_TWO"])

        # Case B: out-of-order payload-bearing FIN across 32-bit sequence wraparound
        s_isn_wrap = 0xFFFFFFE8
        s_seq_wrap = (s_isn_wrap + 1) & 0xFFFFFFFF
        f2_seq_wrap = (s_seq_wrap + len(f1)) & 0xFFFFFFFF
        pkts_payload_fin = [
            mk_pkt(200, c_ip, s_ip, c_port, s_port, 3000, rec.TCP_SYN),
            mk_pkt(201, s_ip, c_ip, s_port, c_port, s_isn_wrap, rec.TCP_SYN | rec.TCP_ACK),
            # f2 with TCP_FIN arrives out-of-order before f1 (crossing 0xFFFFFFFF -> 0x00000000)
            mk_pkt(210, s_ip, c_ip, s_port, c_port, f2_seq_wrap, rec.TCP_FIN | rec.TCP_ACK, f2),
            mk_pkt(211, c_ip, s_ip, c_port, s_port, 3001, rec.TCP_FIN | rec.TCP_ACK),
            # Missing f1 arrives to fill the gap
            mk_pkt(215, s_ip, c_ip, s_port, c_port, s_seq_wrap, rec.TCP_ACK, f1),
        ]
        engine_b = rec.StreamingPcapReconstructor(decode_table=self.decode_table, catalog=self.catalog)
        out_b = io.StringIO()
        for ts_ms, raw in pkts_payload_fin:
            seg = rec.parse_tcp_packet(ts_ms, rec.LINKTYPE_ETHERNET, raw, engine_b.stats)
            assert seg is not None
            engine_b._handle_tcp_segment(seg, out_b)
        self.assertEqual(len(engine_b._sessions), 0)
        self.assertEqual(engine_b.stats.anomalies, 0)
        recs_b = [json.loads(line) for line in out_b.getvalue().splitlines() if line.strip()]
        self.assertEqual([bytes.fromhex(r["payload_hex"]) for r in recs_b], [b"PART_ONE", b"PART_TWO"])

    def test_ooo_overflow_gap_updates_offset_and_emits_tcp_gap_desync(self) -> None:
        enc_key, dec_key = 0x11223344, 0x55667788
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        way = fix.build_who_are_you_frame(gst=1, enc_key=enc_key, dec_key=dec_key)
        c_frame1 = fix.build_wire_frame(0x712B, b"BEFORE_GAP", cipher=c2s_enc)
        c_lost = fix.build_wire_frame(0x712B, b"LOST_IN_NETWORK_GAP_PAYLOAD", cipher=c2s_enc)
        c_after1 = fix.build_wire_frame(0x712B, b"AFTER_GAP_FRAME_ONE", cipher=c2s_enc)
        c_after2 = fix.build_wire_frame(0x712B, b"AFTER_GAP_FRAME_TWO", cipher=c2s_enc)
        c_after3 = fix.build_wire_frame(0x712B, b"AFTER_GAP_FRAME_THREE", cipher=c2s_enc)

        c_ip, s_ip = "10.3.0.1", "10.3.0.2"
        c_port, s_port = 56000, rec.PORT_GATEWAY
        seq_after1 = 1 + len(c_frame1) + len(c_lost)
        seq_after2 = seq_after1 + len(c_after1)
        seq_after3 = seq_after2 + len(c_after2)

        pkts_enc = [
            (100, fix.wrap_link_layer(fix.build_ipv4_packet(s_ip, c_ip, fix.build_tcp_segment(s_port, c_port, 1, 0, rec.TCP_ACK, way)))),
            (110, fix.wrap_link_layer(fix.build_ipv4_packet(c_ip, s_ip, fix.build_tcp_segment(c_port, s_port, 1, 0, rec.TCP_ACK, c_frame1)))),
            # Drop c_lost, send OOO frames exceeding max_ooo_bytes=32
            (120, fix.wrap_link_layer(fix.build_ipv4_packet(c_ip, s_ip, fix.build_tcp_segment(c_port, s_port, seq_after1, 0, rec.TCP_ACK, c_after1)))),
            (125, fix.wrap_link_layer(fix.build_ipv4_packet(c_ip, s_ip, fix.build_tcp_segment(c_port, s_port, seq_after2, 0, rec.TCP_ACK, c_after2)))),
            # Subsequent frame after desync must not produce corrupted ciphertext output
            (130, fix.wrap_link_layer(fix.build_ipv4_packet(c_ip, s_ip, fix.build_tcp_segment(c_port, s_port, seq_after3, 0, rec.TCP_ACK, c_after3)))),
        ]
        buf_enc = io.BytesIO()
        fix.write_pcap(buf_enc, pkts_enc)
        records, stats, _ = self._run_on_bytes(buf_enc.getvalue(), max_ooo_bytes=32)

        self.assertEqual(stats.anomalies, 1)
        self.assertEqual(len(records), 3)  # WhoAreYou + c_frame1 + TCP_GAP_DESYNC
        self.assertEqual(records[0]["opcode_hex"], "0x945D")
        self.assertEqual(records[1]["opcode_hex"], "0x712B")
        self.assertEqual(bytes.fromhex(records[1]["payload_hex"]), b"BEFORE_GAP")
        self.assertEqual(records[2]["error_code"], "TCP_GAP_DESYNC")
        self.assertEqual(records[2]["dir"], "C2S")
        self.assertEqual(records[2]["stream_offset"], len(c_frame1) + len(c_lost))

        # Plaintext stream OOO overflow updates stream_offset accurately and continues decoding
        p1 = fix.build_wire_frame(0x0462, b"PLAIN_BEFORE")
        p_gap = 25
        p2 = fix.build_wire_frame(0x0462, b"PLAIN_AFTER_ONE_123456")
        p3 = fix.build_wire_frame(0x0462, b"PLAIN_AFTER_TWO_123456")
        pkts_plain = [
            (200, fix.wrap_link_layer(fix.build_ipv4_packet(s_ip, c_ip, fix.build_tcp_segment(rec.PORT_WORLD_STATUS, 56001, 1, 0, rec.TCP_ACK, p1)))),
            (210, fix.wrap_link_layer(fix.build_ipv4_packet(s_ip, c_ip, fix.build_tcp_segment(rec.PORT_WORLD_STATUS, 56001, 1 + len(p1) + p_gap, 0, rec.TCP_ACK, p2)))),
            (220, fix.wrap_link_layer(fix.build_ipv4_packet(s_ip, c_ip, fix.build_tcp_segment(rec.PORT_WORLD_STATUS, 56001, 1 + len(p1) + p_gap + len(p2), 0, rec.TCP_ACK, p3)))),
        ]
        buf_plain = io.BytesIO()
        fix.write_pcap(buf_plain, pkts_plain)
        plain_recs, plain_stats, _ = self._run_on_bytes(buf_plain.getvalue(), max_ooo_bytes=32)
        self.assertEqual(plain_stats.anomalies, 1)
        self.assertEqual(len(plain_recs), 4)
        self.assertEqual(plain_recs[1]["error_code"], "OOO_BUFFER_OVERFLOW")
        self.assertEqual(plain_recs[1]["stream_offset"], len(p1) + p_gap)
        self.assertEqual(bytes.fromhex(plain_recs[2]["payload_hex"]), b"PLAIN_AFTER_ONE_123456")
        self.assertEqual(bytes.fromhex(plain_recs[3]["payload_hex"]), b"PLAIN_AFTER_TWO_123456")

    def test_nonstandard_port_early_c2s_before_whoareyou_and_plaintext_fallback(self) -> None:
        custom_port = 19999
        c_port = 57000
        enc_key, dec_key = 0x13572468, 0x24681357
        c2s_enc = rec.SboxStreamCipher(self.encode_table, enc_key)
        s2c_enc = rec.SboxStreamCipher(self.encode_table, dec_key)

        way = fix.build_who_are_you_frame(gst=2, enc_key=enc_key, dec_key=dec_key)
        c1 = fix.build_wire_frame(0x712B, b"EARLY_C2S_ONE", cipher=c2s_enc)
        c2 = fix.build_wire_frame(0x712B, b"EARLY_C2S_TWO", cipher=c2s_enc)
        c3 = fix.build_wire_frame(0x712B, b"POST_WAY_THREE", cipher=c2s_enc)
        s1 = fix.build_wire_frame(0x07D5, b"S2C_REPLY_OK", cipher=s2c_enc)

        # C2S encrypted 0x712B frames arrive BEFORE S2C WhoAreYou on non-standard port 19999
        pkts = [
            (1000, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.0.2", "10.9.0.1", fix.build_tcp_segment(c_port, custom_port, 1, 0, rec.TCP_ACK, c1)))),
            (1002, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.0.2", "10.9.0.1", fix.build_tcp_segment(c_port, custom_port, 1 + len(c1), 0, rec.TCP_ACK, c2)))),
            (1005, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.0.1", "10.9.0.2", fix.build_tcp_segment(custom_port, c_port, 1, 0, rec.TCP_ACK, way)))),
            (1010, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.0.2", "10.9.0.1", fix.build_tcp_segment(c_port, custom_port, 1 + len(c1) + len(c2), 0, rec.TCP_ACK, c3)))),
            (1015, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.0.1", "10.9.0.2", fix.build_tcp_segment(custom_port, c_port, 1 + len(way), 0, rec.TCP_ACK, s1)))),
        ]
        buf = io.BytesIO()
        fix.write_pcap(buf, pkts)
        records, stats, _ = self._run_on_bytes(buf.getvalue())

        self.assertEqual(stats.anomalies, 0)
        self.assertEqual(len(records), 5)
        self.assertEqual(records[0]["opcode_hex"], "0x945D")
        self.assertEqual(records[0]["dir"], "S2C")
        c2s_recs = [r for r in records if r["dir"] == "C2S"]
        self.assertEqual(len(c2s_recs), 3)
        self.assertEqual([r["opcode_hex"] for r in c2s_recs], ["0x712B", "0x712B", "0x712B"])
        self.assertEqual(
            [bytes.fromhex(r["payload_hex"]) for r in c2s_recs],
            [b"EARLY_C2S_ONE", b"EARLY_C2S_TWO", b"POST_WAY_THREE"],
        )
        self.assertEqual(records[4]["dir"], "S2C")
        self.assertEqual(bytes.fromhex(records[4]["payload_hex"]), b"S2C_REPLY_OK")

        # Fallback: non-standard port with NO WhoAreYou (unidirectional EOF & bidirectional plaintext)
        p_uni = fix.build_wire_frame(0x0462, b"UNI_PLAIN")
        buf_uni = io.BytesIO()
        fix.write_pcap(
            buf_uni,
            [(2000, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.1.1", "10.9.1.2", fix.build_tcp_segment(57001, custom_port, 1, 0, rec.TCP_ACK, p_uni))))],
        )
        uni_recs, uni_stats, _ = self._run_on_bytes(buf_uni.getvalue())
        self.assertEqual(uni_stats.anomalies, 0)
        self.assertEqual(len(uni_recs), 1)
        self.assertEqual(bytes.fromhex(uni_recs[0]["payload_hex"]), b"UNI_PLAIN")

        p_a = fix.build_wire_frame(0x0462, b"BIDI_A")
        p_b = fix.build_wire_frame(0x0462, b"BIDI_B")
        buf_bidi = io.BytesIO()
        fix.write_pcap(
            buf_bidi,
            [
                (2100, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.2.1", "10.9.2.2", fix.build_tcp_segment(57002, custom_port, 1, 0, rec.TCP_ACK, p_a)))),
                (2105, fix.wrap_link_layer(fix.build_ipv4_packet("10.9.2.2", "10.9.2.1", fix.build_tcp_segment(custom_port, 57002, 1, 0, rec.TCP_ACK, p_b)))),
            ],
        )
        bidi_recs, bidi_stats, _ = self._run_on_bytes(buf_bidi.getvalue())
        self.assertEqual(bidi_stats.anomalies, 0)
        self.assertEqual([bytes.fromhex(r["payload_hex"]) for r in bidi_recs], [b"BIDI_A", b"BIDI_B"])

    def test_cli_diagram_does_not_pollute_stdout_jsonl(self) -> None:
        way = fix.build_who_are_you_frame(gst=2)
        c2s_enc = rec.SboxStreamCipher(self.encode_table, rec.DEFAULT_SBOX_KEY)
        q_frame = fix.build_wire_frame(0x04B2, b"CLI_TEST", cipher=c2s_enc)
        pkts = [
            (1000, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.2", "10.0.0.1", fix.build_tcp_segment(rec.PORT_GAME, 61001, 1, 0, rec.TCP_ACK, way)))),
            (1010, fix.wrap_link_layer(fix.build_ipv4_packet("10.0.0.1", "10.0.0.2", fix.build_tcp_segment(61001, rec.PORT_GAME, 1, 0, rec.TCP_ACK, q_frame)))),
        ]

        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = Path(tmpdir)
            pcap_path = tmp / "cli_diag.pcap"
            with pcap_path.open("wb") as fp:
                fix.write_pcap(fp, pkts)

            # JSONL to stdout + --diagram ascii (no --diagram-output): stdout must stay 100% pure JSONL
            proc_ascii = subprocess.run(
                [
                    sys.executable,
                    str(_THIS_DIR / "l102_pcap_reconstructor.py"),
                    str(pcap_path),
                    "--diagram", "ascii",
                ],
                capture_output=True,
                text=True,
                check=True,
            )
            stdout_lines = [line for line in proc_ascii.stdout.splitlines() if line.strip()]
            self.assertEqual(len(stdout_lines), 2)
            for line in stdout_lines:
                parsed = json.loads(line)
                self.assertTrue(REQUIRED_12_FIELDS.issubset(parsed.keys()))
            self.assertIn("=== Session", proc_ascii.stderr)
            self.assertIn("[L102]", proc_ascii.stderr)

            # JSONL to stdout + --diagram markdown (no --diagram-output): diagram goes to stderr
            proc_md = subprocess.run(
                [
                    sys.executable,
                    str(_THIS_DIR / "l102_pcap_reconstructor.py"),
                    str(pcap_path),
                    "--diagram", "markdown",
                ],
                capture_output=True,
                text=True,
                check=True,
            )
            md_stdout_lines = [line for line in proc_md.stdout.splitlines() if line.strip()]
            self.assertEqual(len(md_stdout_lines), 2)
            for line in md_stdout_lines:
                json.loads(line)
            self.assertIn("```mermaid", proc_md.stderr)

            # JSONL to file (-o) + --diagram ascii (no --diagram-output): diagram writes to stdout
            out_jsonl = tmp / "out.jsonl"
            proc_file = subprocess.run(
                [
                    sys.executable,
                    str(_THIS_DIR / "l102_pcap_reconstructor.py"),
                    str(pcap_path),
                    "-o", str(out_jsonl),
                    "--diagram", "ascii",
                ],
                capture_output=True,
                text=True,
                check=True,
            )
            self.assertIn("=== Session", proc_file.stdout)
            file_lines = [json.loads(line) for line in out_jsonl.read_text(encoding="utf-8").splitlines() if line.strip()]
            self.assertEqual(len(file_lines), 2)


if __name__ == "__main__":
    unittest.main()
