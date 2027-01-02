#!/usr/bin/env python3
# 【模块职责】验证 L108 带宽画像仪的熵精度、4 类合成异常 100% 检出率、JSONL/PCAP/PCAPNG 解析与 50 万帧流式性能门槛。
# 【上游入口与下游输出】被 python3 -m unittest 直接执行，调用 l108_bandwidth_profiler 并断言 JSON 与 HTML/SVG 产物契约。
# 【线程模型与不变量】所有临时抓包与报告均写入 TemporaryDirectory，零外部依赖，不修改仓库任何存量文件。
# 【安全修改指南】新增异常规则或协议容器时同步补充正例与负例回归用例，保持零漏报、零误报。

from __future__ import annotations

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

import l108_bandwidth_profiler as profiler_mod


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

    def _run_s2c_pattern_stream(
        self, pattern: list[bytes], total_frames: int, opcode: int = 0xA8B2
    ) -> tuple[dict[str, object], float]:
        """按周期模式回放 S2C 帧流并返回画像条目与全量精确相邻相似度。"""
        profiler = profiler_mod.StreamingBandwidthProfiler()
        pat_len = len(pattern)
        exact_sim_sum = 0.0
        prev_payload: bytes | None = None
        for i in range(total_frames):
            payload = pattern[i % pat_len]
            profiler.ingest(i * 100.0, "S2C", profiler_mod.HASH_NETSTREAM, opcode, payload)
            if prev_payload is not None:
                exact_sim_sum += profiler_mod.byte_diff_similarity(prev_payload, payload)
            prev_payload = payload
        report = profiler.finalize()
        entry = report["dimensions"]["by_direction_opcode"][0]
        true_adj_sim = exact_sim_sum / (total_frames - 1) if total_frames > 1 else 0.0
        return entry, true_adj_sim

    def test_long_stream_adjacent_similarity_unbiased_and_no_false_positive(self) -> None:
        """验证 10,000 帧长流下分层加权 adjacent_similarity 无偏且消除 66.7%/70.0% 误报。"""
        payload_a = b"\x11" * 64
        payload_b = b"\x22" * 64
        payload_c = b"\x33" * 64
        payload_p = b"\x11" * 32 + b"\x44" * 32  # 与 payload_a 存在 50% 字节位置一致

        cases = [
            ("40.0% 重复流 [A,A,A,B,C]", [payload_a, payload_a, payload_a, payload_b, payload_c], False),
            ("66.7% 重复流 [A*7,B,C]", [payload_a] * 7 + [payload_b, payload_c], False),
            ("70.0% 重复流 [A*8,B,C]", [payload_a] * 8 + [payload_b, payload_c], False),
            ("50.0% 部分相似混合流 [A,A,A,P,B]", [payload_a, payload_a, payload_a, payload_p, payload_b], False),
            ("98.0% 真实连续重复流 [A*99,B]", [payload_a] * 99 + [payload_b], True),
        ]

        for label, pattern, expect_dup_anomaly in cases:
            with self.subTest(case=label):
                entry, true_adj_sim = self._run_s2c_pattern_stream(pattern, total_frames=10_000)
                reported = entry["adjacent_similarity"]
                self.assertLess(
                    abs(reported - true_adj_sim),
                    0.01,
                    f"{label}: reported={reported:.6f}, true={true_adj_sim:.6f}",
                )
                has_dup_anomaly = "consecutive_duplicate_s2c" in entry["anomalies"]
                self.assertEqual(
                    has_dup_anomaly,
                    expect_dup_anomaly,
                    f"{label}: expected consecutive_duplicate_s2c={expect_dup_anomaly}, anomalies={entry['anomalies']}",
                )

    def test_adjacent_similarity_edge_cases(self) -> None:
        """验证单帧、全重复、全不重复长流下的边界行为。"""
        payload_a = b"\xaa" * 64
        payload_p = b"\xaa" * 32 + b"\x55" * 32

        # 单帧流：total_transitions == 0 -> 0.0
        single_entry, _ = self._run_s2c_pattern_stream([payload_a], total_frames=1)
        self.assertEqual(single_entry["adjacent_similarity"], 0.0)
        self.assertNotIn("consecutive_duplicate_s2c", single_entry["anomalies"])

        # 全重复流：non_dup_transitions == 0 -> 精确 1.0 且触发告警
        all_dup_entry, _ = self._run_s2c_pattern_stream([payload_a], total_frames=1_000)
        self.assertEqual(all_dup_entry["adjacent_similarity"], 1.0)
        self.assertIn("consecutive_duplicate_s2c", all_dup_entry["anomalies"])

        # 全不重复流：dup_transitions == 0，相邻恒定 50% 相似 -> 无偏返回 0.5
        all_diff_entry, true_diff_sim = self._run_s2c_pattern_stream([payload_a, payload_p], total_frames=2_000)
        self.assertLess(abs(all_diff_entry["adjacent_similarity"] - true_diff_sim), 0.01)
        self.assertNotIn("consecutive_duplicate_s2c", all_diff_entry["anomalies"])


if __name__ == "__main__":
    unittest.main()
