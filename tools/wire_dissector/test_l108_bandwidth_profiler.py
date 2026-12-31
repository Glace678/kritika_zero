#!/usr/bin/env python3
# 【模块职责】验证 L108 带宽画像仪的熵精度、4 类合成异常 100% 检出率、JSONL/PCAP/PCAPNG 解析与 50 万帧流式性能门槛。
# 【上游入口与下游输出】被 python3 -m unittest 直接执行，调用 l108_bandwidth_profiler 并断言 JSON 与 HTML/SVG 产物契约。
# 【线程模型与不变量】所有临时抓包与报告均写入 TemporaryDirectory，零外部依赖，不修改仓库任何存量文件。
# 【安全修改指南】新增异常规则或协议容器时同步补充正例与负例回归用例，保持零漏报、零误报。

from __future__ import annotations

import contextlib
import io
import json
import math
from pathlib import Path
import random
import struct
import sys
import tempfile
import time
import unittest

THIS_DIR = Path(__file__).resolve().parent
if str(THIS_DIR) not in sys.path:
    sys.path.insert(0, str(THIS_DIR))

import l102_pcap_reconstructor as l102_mod
import l108_bandwidth_profiler as profiler_mod

RESOURCES_DIR = THIS_DIR.parents[1] / "server-source" / "src" / "main" / "resources"
SBOX_ENCODE_PATH = RESOURCES_DIR / "sbox_encode.bin"
SBOX_DECODE_PATH = RESOURCES_DIR / "sbox_decode.bin"


def _make_eth_ipv4_tcp(
    src_port: int, dst_port: int, payload: bytes, src_ip: bytes = b"\x0a\x00\x00\x02", dst_ip: bytes = b"\x0a\x00\x00\x01"
) -> bytes:
    """Build a minimal Ethernet + IPv4 + TCP frame carrying wire payload."""
    eth = b"\x00\x11\x22\x33\x44\x55\x66\x77\x88\x99\xaa\xbb\x08\x00"
    tcp_hdr = struct.pack("!HHIIBBHHH", src_port, dst_port, 1, 1, 0x50, 0x18, 65535, 0, 0)
    ip_total = 20 + len(tcp_hdr) + len(payload)
    ip_hdr = struct.pack("!BBHHHBBH4s4s", 0x45, 0, ip_total, 1, 0, 64, 6, 0, src_ip, dst_ip)
    return eth + ip_hdr + tcp_hdr + payload


def _make_wire_frame(stream_hash: int, opcode: int, body: bytes) -> bytes:
    total_len = 6 + len(body)
    return struct.pack("<HHH", total_len, stream_hash, opcode) + body


def _write_pcap(path: Path, packets: list[tuple[float, bytes]]) -> None:
    """Write a standard little-endian microsecond PCAP file (DLT_EN10MB)."""
    with path.open("wb") as handle:
        handle.write(struct.pack("<IHHiIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, 1))
        for ts_ms, pkt in packets:
            ts_sec = int(ts_ms // 1000)
            ts_usec = int(round((ts_ms % 1000.0) * 1000.0))
            handle.write(struct.pack("<IIII", ts_sec, ts_usec, len(pkt), len(pkt)))
            handle.write(pkt)


def _write_pcapng(path: Path, packets: list[tuple[float, bytes]]) -> None:
    """Write a standard little-endian PCAPNG file (SHB + IDB + EPB)."""
    with path.open("wb") as handle:
        # SHB (28 bytes)
        handle.write(struct.pack("<II I HH q I", 0x0A0D0D0A, 28, 0x1A2B3C4D, 1, 0, -1, 28))
        # IDB (20 bytes, Ethernet DLT=1, default 1us resolution)
        handle.write(struct.pack("<II HHI I", 0x00000001, 20, 1, 0, 65535, 20))
        for ts_ms, pkt in packets:
            ts_us = int(round(ts_ms * 1000.0))
            ts_hi = (ts_us >> 32) & 0xFFFFFFFF
            ts_lo = ts_us & 0xFFFFFFFF
            pad_len = (-len(pkt)) & 3
            block_len = 32 + len(pkt) + pad_len
            handle.write(struct.pack("<II IIIII", 0x00000006, block_len, 0, ts_hi, ts_lo, len(pkt), len(pkt)))
            handle.write(pkt)
            if pad_len:
                handle.write(b"\x00" * pad_len)
            handle.write(struct.pack("<I", block_len))


def _make_who_are_you_frame(enc_key: int, dec_key: int, gst: int = 1) -> bytes:
    body = struct.pack(
        "<IIIHQH",
        gst,
        enc_key & 0xFFFFFFFF,
        dec_key & 0xFFFFFFFF,
        l102_mod.WHO_ARE_YOU_TIME_TAG,
        0x123456789ABCDEF0,
        l102_mod.WHO_ARE_YOU_TAIL,
    )
    return _make_wire_frame(profiler_mod.HASH_NETSTREAM, profiler_mod.OP_WHO_ARE_YOU, body)


def _encrypt_wire_frame(cipher: l102_mod.SboxStreamCipher, stream_hash: int, opcode: int, body: bytes) -> bytes:
    raw = bytearray(_make_wire_frame(stream_hash, opcode, body))
    cipher.transform_in_place(raw, profiler_mod.CRYPT_OFFSET, len(raw) - profiler_mod.CRYPT_OFFSET)
    return bytes(raw)


def _high_entropy_bytes(rng: random.Random, length: int) -> bytes:
    return bytes(rng.getrandbits(8) for _ in range(length))


class TestL108BandwidthProfiler(unittest.TestCase):
    def test_shannon_entropy_accuracy_under_1e_6(self) -> None:
        # 1. All-zero payload -> H = 0.0
        zero_h = profiler_mod.shannon_entropy_bytes(b"\x00" * 4096)
        self.assertLess(abs(zero_h - 0.0), 1e-6)

        # 2. Uniform 0..255 distribution -> H = 8.0
        uniform_data = bytes(range(256)) * 16
        uniform_h = profiler_mod.shannon_entropy_bytes(uniform_data)
        self.assertLess(abs(uniform_h - 8.0), 1e-6)

        # 3. Known Bernoulli (2-symbol) distribution p=0.25, 1-p=0.75
        bernoulli_data = b"\x00" * 1000 + b"\xff" * 3000
        expected_bern = -(0.25 * math.log2(0.25) + 0.75 * math.log2(0.75))
        bern_h = profiler_mod.shannon_entropy_bytes(bernoulli_data)
        self.assertLess(abs(bern_h - expected_bern), 1e-6)

        # 4. Known Binomial(n=8, p=0.5) symbol distribution across 0..8
        counts = [math.comb(8, k) for k in range(9)]
        total = sum(counts)  # 256
        binom_data = bytearray()
        for k, c in enumerate(counts):
            binom_data.extend(bytes([k]) * (c * 16))
        expected_binom = -sum((c / total) * math.log2(c / total) for c in counts)
        binom_h = profiler_mod.shannon_entropy_bytes(binom_data)
        self.assertLess(abs(binom_h - expected_binom), 1e-6)

    def test_four_synthetic_anomalies_100pct_accuracy_zero_fp_fn(self) -> None:
        rng = random.Random(1082026)
        records: list[dict[str, object]] = []

        # Anomaly 1: Low-entropy uncompressed large packet (all-zero 1024B, 0x55E0, RolePartialNativeCodec 48117=0xBBF5)
        # Spaced 200ms apart (5 PPS, distinct bytes via 2-byte seq suffix so not duplicate S2C)
        for i in range(4):
            payload = b"\x00" * 1022 + struct.pack("<H", i)
            records.append(
                {
                    "timestamp_ms": 1000 + i * 200,
                    "direction": "S2C",
                    "container": "0x55E0",
                    "opcode": "0xBBF5",
                    "payload_hex": payload.hex(),
                }
            )

        # Anomaly 2: Consecutive duplicate S2C push (0xA8B2 PositionSync, 64B high-entropy identical x 6, 100ms apart = 10 PPS)
        dup_payload = _high_entropy_bytes(rng, 64)
        for i in range(6):
            records.append(
                {
                    "ts": 2000 + i * 100,
                    "direction": "S2C",
                    "stream_hash": 0x55E0,
                    "opcode": 0xA8B2,
                    "payload_hex": dup_payload.hex(),
                }
            )

        # Anomaly 3: 60 PPS high-frequency storm (0x66DC ActionSync, 60 distinct high-entropy 48B packets in 1000ms)
        for i in range(60):
            records.append(
                {
                    "timestamp_ms": 4000.0 + i * (1000.0 / 60.0),
                    "direction": "S2C",
                    "container": "0x55E0",
                    "opcode": "0x66DC",
                    "payload_hex": _high_entropy_bytes(rng, 48).hex(),
                }
            )

        # Anomaly 4: 0x73DE negative-compression small packet (0x1F93, 24B incompressible random payload)
        for i in range(4):
            records.append(
                {
                    "timestamp_ms": 6000 + i * 250,
                    "direction": "S2C",
                    "container": "0x73DE",
                    "opcode": "0x1F93",
                    "payload_hex": _high_entropy_bytes(rng, 24).hex(),
                }
            )

        # Negative Control A: Clean C2S normal traffic (128B high-entropy, distinct, 10 PPS)
        for i in range(5):
            records.append(
                {
                    "timestamp_ms": 7000 + i * 100,
                    "direction": "C2S",
                    "container": "0x55E0",
                    "opcode": "0x2878",
                    "payload_hex": _high_entropy_bytes(rng, 128).hex(),
                }
            )

        # Negative Control B: Clean S2C normal traffic (200B high-entropy, distinct, 10 PPS)
        for i in range(5):
            records.append(
                {
                    "timestamp_ms": 8000 + i * 100,
                    "direction": "S2C",
                    "container": "0x55E0",
                    "opcode": "0x07D5",
                    "payload_hex": _high_entropy_bytes(rng, 200).hex(),
                }
            )

        # Negative Control C: Clean 0x73DE well-compressed large packet (1024B zeros -> LZMA shrinks dramatically)
        for i in range(3):
            payload = b"\x00" * 1020 + struct.pack("<I", i)
            records.append(
                {
                    "timestamp_ms": 9000 + i * 200,
                    "direction": "S2C",
                    "container": "0x73DE",
                    "opcode": "0x063B",
                    "payload_hex": payload.hex(),
                }
            )

        # Negative Control D: Clean 0x73DE heartbeat (0x0237) + 0xFCAA additional header
        records.append(
            {
                "timestamp_ms": 9600,
                "direction": "C2S",
                "container": "0x73DE",
                "opcode": "0x0237",
                "payload_hex": "01020304",
            }
        )
        records.append(
            {
                "timestamp_ms": 9800,
                "direction": "C2S",
                "container": "0xFCAA",
                "opcode": "0x1234",
                "payload_hex": _high_entropy_bytes(rng, 32).hex(),
            }
        )

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            jsonl_path = tmp_dir / "synthetic.jsonl"
            out_dir = tmp_dir / "out"
            jsonl_path.write_text("\n".join(json.dumps(r) for r in records) + "\n", encoding="utf-8")

            report = profiler_mod.profile_file(jsonl_path, out_dir)
            detected = {(a["type"], a["direction"], a["opcode"]) for a in report["anomalies"]}
            expected = {
                ("low_entropy_large_packet", "S2C", "0xBBF5"),
                ("consecutive_duplicate_s2c", "S2C", "0xA8B2"),
                ("high_frequency_storm", "S2C", "0x66DC"),
                ("negative_compression_0x73de", "S2C", "0x1F93"),
            }
            self.assertEqual(detected, expected, f"Expected exact 4 anomalies, got: {detected}")

            # Verify 4D dimensions exist and sum to total_frames
            total_frames = report["summary"]["total_frames"]
            self.assertEqual(total_frames, len(records))
            for dim_key in ("by_direction", "by_container", "by_system_domain", "by_direction_opcode"):
                self.assertEqual(sum(row["frames"] for row in report["dimensions"][dim_key]), total_frames)

            # Verify HTML report is self-contained with inline SVG, KB/s, and server source hotspots
            html_text = (out_dir / "bandwidth_profile.html").read_text(encoding="utf-8")
            self.assertIn("<svg", html_text)
            self.assertIn("KB/s", html_text)
            self.assertIn("VillagePositionStream.java", html_text)
            self.assertIn("MonsterAiOutbox.java", html_text)
            self.assertIn("RolePartialNativeCodec.java", html_text)
            self.assertNotIn("<script", html_text.lower())
            self.assertNotIn("<link", html_text.lower())
            self.assertNotIn("https://", html_text)

    def test_pcap_and_pcapng_parsing_with_tcp_reassembly(self) -> None:
        rng = random.Random(42)
        f1 = _make_wire_frame(profiler_mod.HASH_NETSTREAM, 0x66DC, _high_entropy_bytes(rng, 40))
        # Split f1 across two TCP segments to test stream reassembly
        f2_inner = b"\x00\x00\xe0\x55" + struct.pack("<H", 0xA8B2) + _high_entropy_bytes(rng, 20)
        f2 = _make_wire_frame(profiler_mod.HASH_COMPRESSED, 0x9999, f2_inner)
        f3 = _make_wire_frame(profiler_mod.HASH_ADDITIONAL, 0x0462, b"\xaa\xbb\xcc\xdd")

        packets = [
            (100.0, _make_eth_ipv4_tcp(9000, 51234, f1[:15])),
            (110.0, _make_eth_ipv4_tcp(9000, 51234, f1[15:] + f2)),
            (120.0, _make_eth_ipv4_tcp(51234, 9000, f3)),
        ]

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            pcap_path = tmp_dir / "capture.pcap"
            pcapng_path = tmp_dir / "capture.pcapng"
            _write_pcap(pcap_path, packets)
            _write_pcapng(pcapng_path, packets)

            for cap_path, label in ((pcap_path, "pcap"), (pcapng_path, "pcapng")):
                self.assertEqual(profiler_mod.detect_input_format(cap_path), label)
                report = profiler_mod.profile_file(cap_path, tmp_dir / f"out_{label}")
                self.assertEqual(report["summary"]["total_frames"], 3)
                containers = {row["key"]: row["frames"] for row in report["dimensions"]["by_container"]}
                self.assertEqual(containers, {"0x55E0": 1, "0x73DE": 1, "0xFCAA": 1})
                dirs = {row["key"]: row["frames"] for row in report["dimensions"]["by_direction"]}
                self.assertEqual(dirs, {"S2C": 2, "C2S": 1})
                ops = {(r["direction"], r["opcode"]) for r in report["dimensions"]["by_direction_opcode"]}
                self.assertEqual(ops, {("S2C", "0x66DC"), ("S2C", "0xA8B2"), ("C2S", "0x0462")})

    def test_streaming_500k_frames_under_6_seconds(self) -> None:
        """Benchmark 500,000-frame end-to-end streaming analysis <= 6.0s with JSON & HTML/SVG output."""
        total_target = 500_000
        payload_a = bytes(range(32))
        payload_b = b"\x00" * 64
        payload_c = bytes((i * 17 + 3) & 0xFF for i in range(48))
        payloads = (payload_a, payload_b, payload_c)
        opcodes = (0x66DC, 0xA8B2, 0xBBF5, 0x07D5)

        t0 = time.perf_counter()
        profiler = profiler_mod.StreamingBandwidthProfiler()
        ingest = profiler.ingest
        for i in range(total_target):
            ingest(
                i * 0.5,
                "S2C" if (i & 3) != 3 else "C2S",
                profiler_mod.HASH_NETSTREAM,
                opcodes[i & 3],
                payloads[i % 3],
            )
        report = profiler.finalize()
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp)
            (out_dir / "bandwidth_profile.json").write_text(json.dumps(report), encoding="utf-8")
            html_out = profiler_mod.render_html_report(report, "500k_benchmark")
            (out_dir / "bandwidth_profile.html").write_text(html_out, encoding="utf-8")
            elapsed = time.perf_counter() - t0

            self.assertEqual(report["summary"]["total_frames"], total_target)
            self.assertIn("<svg", html_out)
            self.assertIn("KB/s", html_out)
            self.assertIn("VillagePositionStream.java", html_out)
            self.assertLessEqual(
                elapsed,
                6.0,
                f"500k-frame streaming benchmark took {elapsed:.3f}s (> 6.0s budget)",
            )

    def test_l102_jsonl_field_contract_and_anomaly_filtering(self) -> None:
        """L102 real JSONL fields (dir/opcode_hex/plain_len/stream_hash) & ANOMALY/error_code filtering."""
        records = [
            {
                "session_id": "10.0.0.1:39035-10.0.0.2:50001#1",
                "seq": 1,
                "ts_ms": 1700000000100,
                "dir": "S2C",
                "stream_hash": "0x55E0",
                "opcode_hex": "0x945D",
                "opcode_name": "Apple::Protocol::FromServer::SessionSystem::WhoAreYou",
                "wire_len": 30,
                "plain_len": 24,
                "rtt_ms": None,
                "payload_hex": "01" * 24,
            },
            {
                "session_id": "10.0.0.1:39035-10.0.0.2:50001#1",
                "seq": 2,
                "ts_ms": 1700000000120,
                "dir": "C2S",
                "stream_hash": "0x55E0",
                "opcode_hex": "0x008D",
                "opcode_name": "Apple::Protocol::ToServer::QuestSystem::GiveUp",
                "wire_len": 18,
                "plain_len": 12,
                "rtt_ms": None,
                "payload_hex": "aa" * 12,
            },
            {
                "session_id": "10.0.0.1:39035-10.0.0.2:50001#1",
                "seq": 3,
                "ts_ms": 1700000000130,
                "dir": "C2S",
                "stream_hash": "0x73DE",
                "opcode_hex": "0x0237",
                "opcode_name": "Heartbeat",
                "wire_len": 6,
                "plain_len": 0,
                "rtt_ms": None,
                "error_code": None,
                "payload_hex": "",
            },
            {
                "session_id": "10.0.0.1:39035-10.0.0.2:50001#1",
                "seq": 4,
                "ts_ms": 1700000000140,
                "dir": "S2C",
                "stream_hash": "0x55E0",
                "opcode_hex": "0x66DC",
                "opcode_name": "Apple::Protocol::FromServer::StageSystem::ActionSync",
                "wire_len": 46,
                "plain_len": 40,
                "rtt_ms": 15,
                "payload_hex": "bb" * 40,
            },
            # L102 ANOMALY row (opcode_name == "ANOMALY" + error_code) must be skipped
            {
                "session_id": "10.0.0.1:39035-10.0.0.2:50001#1",
                "seq": 5,
                "ts_ms": 1700000000150,
                "dir": "S2C",
                "stream_hash": "0x0000",
                "opcode_hex": "0x0000",
                "opcode_name": "ANOMALY",
                "wire_len": 6,
                "plain_len": 0,
                "rtt_ms": None,
                "payload_hex": "deadbeef0000",
                "error_code": "UNKNOWN_STREAM_HASH",
                "stream_offset": 100,
            },
            # Non-empty error_code row without opcode_name=="ANOMALY" must also be skipped
            {
                "session_id": "10.0.0.1:39035-10.0.0.2:50001#1",
                "seq": 6,
                "ts_ms": 1700000000160,
                "dir": "C2S",
                "stream_hash": "0x55E0",
                "opcode_hex": "0x0000",
                "opcode_name": "UNKNOWN",
                "wire_len": 4,
                "plain_len": 0,
                "payload_hex": "01020304",
                "error_code": "TRUNCATED_FRAME",
            },
        ]

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            jsonl_path = tmp_dir / "l102_real.jsonl"
            jsonl_path.write_text("\n".join(json.dumps(r) for r in records) + "\n", encoding="utf-8")

            report = profiler_mod.profile_file(jsonl_path, tmp_dir / "out")
            self.assertEqual(report["summary"]["total_frames"], 4)
            self.assertEqual(report["summary"]["skipped_anomaly_records"], 2)

            dirs = {row["key"]: row["frames"] for row in report["dimensions"]["by_direction"]}
            self.assertEqual(dirs, {"C2S": 2, "S2C": 2})

            ops = {(r["direction"], r["opcode"]) for r in report["dimensions"]["by_direction_opcode"]}
            self.assertEqual(
                ops,
                {
                    ("S2C", "0x945D"),
                    ("C2S", "0x008D"),
                    ("C2S", "0x0237"),
                    ("S2C", "0x66DC"),
                },
            )
            self.assertNotIn(("S2C", "0x0000"), ops)
            self.assertNotIn(("C2S", "0x0000"), ops)

    def test_encrypted_pcap_sbox_decryption_end_to_end(self) -> None:
        """Encrypt frames with sbox_encode.bin and verify L108 restores exact opcodes/counts via sbox_decode.bin."""
        self.assertTrue(SBOX_ENCODE_PATH.is_file(), f"Missing {SBOX_ENCODE_PATH}")
        self.assertTrue(SBOX_DECODE_PATH.is_file(), f"Missing {SBOX_DECODE_PATH}")

        enc_table = l102_mod.SboxTable.from_file(SBOX_ENCODE_PATH)
        enc_key = 0x13572468
        dec_key = 0x86427531
        c2s_enc = l102_mod.SboxStreamCipher(enc_table, enc_key)
        s2c_enc = l102_mod.SboxStreamCipher(enc_table, dec_key)

        way_frame = _make_who_are_you_frame(enc_key, dec_key)
        c2s_f1 = _encrypt_wire_frame(c2s_enc, profiler_mod.HASH_NETSTREAM, 0x008D, b"C2S-QUEST-GIVEUP")
        s2c_f1 = _encrypt_wire_frame(s2c_enc, profiler_mod.HASH_NETSTREAM, 0x66DC, b"S2C-ACTION-SYNC-BODY")
        s2c_f2_inner = b"\x00\x00\xe0\x55" + struct.pack("<H", 0xA8B2) + b"S2C-POS-UNWRAPPED"
        s2c_f2 = _encrypt_wire_frame(s2c_enc, profiler_mod.HASH_COMPRESSED, 0x9999, s2c_f2_inner)
        c2s_f2 = _encrypt_wire_frame(c2s_enc, profiler_mod.HASH_ADDITIONAL, 0x0462, b"\x11\x22\x33\x44")

        srv_ip, cli_ip = b"\x0a\x00\x00\x01", b"\x0a\x00\x00\x02"
        packets = [
            (1000.0, _make_eth_ipv4_tcp(39035, 52000, way_frame, srv_ip, cli_ip)),
            (1010.0, _make_eth_ipv4_tcp(52000, 39035, c2s_f1[:10], cli_ip, srv_ip)),
            (1012.0, _make_eth_ipv4_tcp(52000, 39035, c2s_f1[10:] + c2s_f2, cli_ip, srv_ip)),
            (1020.0, _make_eth_ipv4_tcp(39035, 52000, s2c_f1 + s2c_f2, srv_ip, cli_ip)),
        ]

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            pcap_path = tmp_dir / "encrypted.pcap"
            _write_pcap(pcap_path, packets)

            # Both auto-detected sbox_decode.bin and explicit --sbox-decode must produce identical truth
            for label, sbox_arg in (("auto", None), ("explicit", SBOX_DECODE_PATH)):
                report = profiler_mod.profile_file(pcap_path, tmp_dir / f"out_{label}", sbox_decode=sbox_arg)
                self.assertEqual(report["summary"]["total_frames"], 5)
                self.assertEqual(report["summary"]["warnings"], [])
                dirs = {row["key"]: row["frames"] for row in report["dimensions"]["by_direction"]}
                self.assertEqual(dirs, {"S2C": 3, "C2S": 2})
                ops = {(r["direction"], r["opcode"]) for r in report["dimensions"]["by_direction_opcode"]}
                self.assertEqual(
                    ops,
                    {
                        ("S2C", "0x945D"),
                        ("C2S", "0x008D"),
                        ("C2S", "0x0462"),
                        ("S2C", "0x66DC"),
                        ("S2C", "0xA8B2"),
                    },
                )

            # Parity check on repository golden encrypted PCAP vs L102 reconstruction
            golden_pcap = THIS_DIR / "fixtures" / "l101_synthetic_golden.pcap"
            if golden_pcap.is_file():
                l102_jsonl = tmp_dir / "golden_l102.jsonl"
                cat = l102_mod.ProtocolCatalog(RESOURCES_DIR / "opcodes.csv", RESOURCES_DIR / "p12_wire_schemas.tsv")
                with l102_jsonl.open("w", encoding="utf-8") as out_fp:
                    l102_mod.StreamingPcapReconstructor(
                        l102_mod.SboxTable.from_file(SBOX_DECODE_PATH), cat
                    ).process_file(golden_pcap, out_fp)
                rep_jsonl = profiler_mod.profile_file(l102_jsonl, tmp_dir / "golden_jsonl_out")
                rep_pcap = profiler_mod.profile_file(golden_pcap, tmp_dir / "golden_pcap_out")
                self.assertEqual(rep_pcap["summary"]["total_frames"], rep_jsonl["summary"]["total_frames"])
                ops_jsonl = {(r["direction"], r["opcode"], r["frames"]) for r in rep_jsonl["dimensions"]["by_direction_opcode"]}
                ops_pcap = {(r["direction"], r["opcode"], r["frames"]) for r in rep_pcap["dimensions"]["by_direction_opcode"]}
                self.assertEqual(ops_pcap, ops_jsonl)

    def test_encrypted_pcap_missing_sbox_emits_diagnostic_warning(self) -> None:
        """Missing sbox_decode.bin on encrypted PCAP or low-match stream emits clear diagnostic warnings."""
        enc_table = l102_mod.SboxTable.from_file(SBOX_ENCODE_PATH)
        enc_key, dec_key = 0xAABBCCDD, 0x11223344
        s2c_enc = l102_mod.SboxStreamCipher(enc_table, dec_key)
        way_frame = _make_who_are_you_frame(enc_key, dec_key)
        s2c_enc_frame = _encrypt_wire_frame(s2c_enc, profiler_mod.HASH_NETSTREAM, 0x66DC, b"SECRET-PAYLOAD-DATA")

        rng = random.Random(999)
        garbage_payload = _high_entropy_bytes(rng, 256)

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            missing_sbox = tmp_dir / "does_not_exist_sbox_decode.bin"

            # Case A: WhoAreYou handshake without usable sbox_decode.bin
            enc_pcap = tmp_dir / "enc_no_sbox.pcap"
            _write_pcap(
                enc_pcap,
                [
                    (1000.0, _make_eth_ipv4_tcp(39035, 53000, way_frame)),
                    (1010.0, _make_eth_ipv4_tcp(39035, 53000, s2c_enc_frame)),
                ],
            )
            stderr_a = io.StringIO()
            with contextlib.redirect_stderr(stderr_a):
                rep_a = profiler_mod.profile_file(enc_pcap, tmp_dir / "out_a", sbox_decode=missing_sbox)
            self.assertEqual(rep_a["summary"]["total_frames"], 1)  # Only plaintext WhoAreYou, no fake encrypted opcode
            self.assertTrue(any("WhoAreYou" in w for w in rep_a["summary"]["warnings"]))
            self.assertIn("WARNING", stderr_a.getvalue())

            # Case B: Raw non-matching encrypted bytes -> low valid container match ratio warning
            raw_pcap = tmp_dir / "raw_encrypted.pcap"
            _write_pcap(raw_pcap, [(2000.0, _make_eth_ipv4_tcp(39035, 53001, garbage_payload))])
            stderr_b = io.StringIO()
            with contextlib.redirect_stderr(stderr_b):
                rep_b = profiler_mod.profile_file(raw_pcap, tmp_dir / "out_b", sbox_decode=missing_sbox)
            self.assertTrue(any("match ratio" in w for w in rep_b["summary"]["warnings"]))
            self.assertIn("match ratio", stderr_b.getvalue())

            # Case C: CLI --plaintext-pcap disables S-box decryption without warnings on plaintext PCAP
            plain_pcap = tmp_dir / "plain.pcap"
            f_plain = _make_wire_frame(profiler_mod.HASH_NETSTREAM, 0x66DC, b"PLAIN-BODY-1234")
            _write_pcap(plain_pcap, [(3000.0, _make_eth_ipv4_tcp(9000, 54000, f_plain))])
            out_c = tmp_dir / "out_c"
            rc = profiler_mod.main(["--input", str(plain_pcap), "--out-dir", str(out_c), "--plaintext-pcap"])
            self.assertEqual(rc, 0)
            rep_c = json.loads((out_c / "bandwidth_profile.json").read_text(encoding="utf-8"))
            self.assertEqual(rep_c["summary"]["total_frames"], 1)
            self.assertEqual(rep_c["summary"]["warnings"], [])


if __name__ == "__main__":
    unittest.main()
