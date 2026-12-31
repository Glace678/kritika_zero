# 【模块职责】验证 L108 高吞吐带宽画像仪的 50 万帧性能、熵精度、真实样本负压缩与 0x73DE 容器解包。
# 【上游入口与下游输出】由 pytest 执行，校验 l108_bandwidth_profiler_pr1650 的核心契约与边界条件。
# 【线程模型与不变量】确定性随机种子与真实 login_batch.json 夹具；禁止篡改基线断言。
# 【安全修改指南】增补协议异常类别或容器边界用例时保持测试可在 10 秒内完成。

"""Tests for tools/wire_dissector/l108_bandwidth_profiler_pr1650.py."""

from __future__ import annotations

import math
from pathlib import Path
import random
import struct
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))

import l108_bandwidth_profiler_pr1650 as bp

REPO_ROOT = Path(__file__).resolve().parents[2]
LOGIN_BATCH_PATH = REPO_ROOT / "server-source/src/main/resources/login_batch.json"


def _make_frame(stream_hash: int, opcode: int, payload: bytes) -> bytes:
    total_len = 6 + len(payload)
    return struct.pack("<HHH", total_len, stream_hash, opcode) + payload


def _index_by_opcode(report: dict[str, object]) -> dict[int, dict[str, object]]:
    return {int(row["opcode"]): row for row in report["opcodes"]}


def _build_payload_pool(count: int) -> list[bytes]:
    pool: list[bytes] = []
    for idx in range(count):
        length = 16 + (idx % 4) * 16
        pool.append(bytes((idx * 17 + offset) & 0xFF for offset in range(length)))
    return pool


def test_500k_frames_streaming_throughput_under_6s() -> None:
    cfg = bp.ProfilerConfig(flush_threshold=65536, reservoir_k=64, seed=108)
    profiler = bp.BandwidthProfiler(config=cfg)
    opcodes = [0x1000 + idx for idx in range(20)]
    payloads = _build_payload_pool(200)

    start = time.perf_counter()
    for frame_idx in range(500_000):
        op = opcodes[frame_idx % 20]
        payload = payloads[frame_idx % 200]
        profiler.ingest_frame("S2C", op, payload, timestamp=frame_idx * 0.0005)
    report = profiler.finalize()
    elapsed = time.perf_counter() - start

    summary = report["summary"]
    assert elapsed <= 6.0, f"500k frames took {elapsed:.3f}s (> 6.0s)"
    assert summary["total_frames"] == 500_000
    assert summary["lzma_calls"] <= 2000


def test_bounded_reservoir_sampling_limits_lzma_calls() -> None:
    cfg = bp.ProfilerConfig(reservoir_k=32, seed=108)
    profiler = bp.BandwidthProfiler(config=cfg)
    for idx in range(500):
        payload = struct.pack("<I", idx) + (b"\x00" * 60)
        profiler.ingest_frame("S2C", 0x2001, payload)
    report = profiler.finalize()
    by_op = _index_by_opcode(report)
    assert report["summary"]["lzma_calls"] <= 64
    assert by_op[0x2001]["reservoir_samples"] == 32
    assert 0.0 < float(by_op[0x2001]["lzma_ratio"]) < 1.0


def test_analytical_shannon_entropy_precision() -> None:
    profiler = bp.BandwidthProfiler(config=bp.ProfilerConfig(flush_threshold=16384))
    profiler.ingest_frame("S2C", 0x0001, b"\x00" * 1024)
    uniform_chunk = bytes(range(256)) * 128
    for _ in range(3):
        profiler.ingest_frame("S2C", 0x0002, uniform_chunk)
    profiler.ingest_frame("S2C", 0x0003, b"\x00\xff" * 4096)
    profiler.ingest_frame("S2C", 0x0004, (b"\x00" * 3 + b"\x01") * 8192)
    profiler.ingest_frame("S2C", 0x0005, b"")

    by_op = _index_by_opcode(profiler.finalize())
    expected_skewed = -0.75 * math.log2(0.75) - 0.25 * math.log2(0.25)

    assert by_op[0x0001]["entropy"] == 0.0
    assert abs(float(by_op[0x0002]["entropy"]) - 8.0) < 1e-6
    assert abs(float(by_op[0x0003]["entropy"]) - 1.0) < 1e-6
    assert abs(float(by_op[0x0004]["entropy"]) - expected_skewed) < 1e-6
    assert abs(float(by_op[0x0004]["zero_fill_rate"]) - 0.75) < 1e-6
    assert by_op[0x0005]["entropy"] == 0.0
    assert by_op[0x0005]["zero_fill_rate"] == 0.0
    assert by_op[0x0005]["lzma_ratio"] == 0.0
    assert by_op[0x0005]["is_negative_compression"] is False


def test_login_batch_real_negative_compression_classification() -> None:
    catalog = bp.load_opcode_catalog()
    profiler = bp.BandwidthProfiler(opcode_names=catalog, known_opcodes=set(catalog))
    count = profiler.ingest_login_batch_json(LOGIN_BATCH_PATH)
    report = profiler.finalize()
    by_op = _index_by_opcode(report)

    assert count == 17
    assert report["summary"]["negative_compression_frames"] == 12

    op_3c49 = by_op[0x3C49]
    assert abs(float(op_3c49["lzma_ratio"]) - 3.0) < 1e-6
    kinds_3c49 = {alert["kind"] for alert in op_3c49["anomalies"]}
    assert "negative_compression_small_packet" in kinds_3c49
    assert "negative_compression_high_entropy_large" not in kinds_3c49

    op_6c70 = by_op[0x6C70]
    assert abs(float(op_6c70["entropy"]) - 7.9834) < 1e-3
    assert abs(float(op_6c70["lzma_ratio"]) - 1.0133) < 1e-3
    kinds_6c70 = {alert["kind"] for alert in op_6c70["anomalies"]}
    assert "negative_compression_high_entropy_large" in kinds_6c70
    assert "negative_compression_small_packet" not in kinds_6c70

    op_7363 = by_op[0x7363]
    assert op_7363["total_raw_bytes"] == 0
    assert op_7363["entropy"] == 0.0
    assert op_7363["zero_fill_rate"] == 0.0
    assert op_7363["lzma_ratio"] == 0.0
    assert op_7363["anomalies"] == []


def test_0x73de_container_unwrap_heartbeat_and_decoy_e055() -> None:
    known = {0x3C49, 0x57B6, 0x0462}

    hb = _make_frame(bp.HASH_COMPRESSED, bp.OP_HEARTBEAT, b"")
    hb_res = bp.unwrap_wire_frame(hb, known)
    assert hb_res.is_heartbeat is True
    assert hb_res.was_unwrapped is False
    assert hb_res.opcode == bp.OP_HEARTBEAT

    inner_frame = _make_frame(bp.HASH_NETSTREAM, 0x3C49, b"\x00\x00\x00\x00")
    decoy_prefix = b"\xaa\xbb\xe0\x55\xfe\xfe\xcc"
    container = _make_frame(bp.HASH_COMPRESSED, 0x1111, decoy_prefix + inner_frame)
    res = bp.unwrap_wire_frame(container, known)
    assert res.was_unwrapped is True
    assert res.opcode == 0x3C49
    assert res.payload == b"\x00\x00\x00\x00"
    assert res.skipped_e055 == 1

    # Direct offset-6 E0 55 without preceding 2-byte length (FrameCodec.unwrapContainer:L182)
    direct = _make_frame(bp.HASH_COMPRESSED, 0x1112, b"\xe0\x55\x62\x04\x12\x34")
    direct_res = bp.unwrap_wire_frame(direct, known)
    assert direct_res.was_unwrapped is True
    assert direct_res.opcode == 0x0462
    assert direct_res.payload == b"\x12\x34"

    false_payload = b"\x11\x22\x99\x00\xe0\x55\x49\x3c\xde\xad\xbe\xef"
    non_container = _make_frame(bp.HASH_COMPRESSED, 0x2222, false_payload)
    bad_res = bp.unwrap_wire_frame(non_container, known)
    assert bad_res.was_unwrapped is False
    assert bad_res.opcode == 0x2222
    assert bad_res.skipped_e055 == 1


def test_four_anomaly_classes_and_0x73de_small_packet_detection() -> None:
    known = {0x3C49, 0x6C70, 0x57B6, 0x0462}
    profiler = bp.BandwidthProfiler(
        config=bp.ProfilerConfig(pps_burst_threshold=100.0),
        known_opcodes=known,
    )

    inner_small = _make_frame(bp.HASH_NETSTREAM, 0x3C49, b"\x00\x00\x00\x00")
    wrapped_small = _make_frame(bp.HASH_COMPRESSED, 0x9999, inner_small)
    profiler.ingest_wire_frame("S2C", wrapped_small, timestamp=1.0)

    rng = random.Random(42)
    profiler.ingest_frame("S2C", 0x6C70, rng.randbytes(2048), timestamp=1.1)

    padded_payload = b"\x00" * 100 + b"\x01\x02\x03\x04" * 5
    profiler.ingest_frame("S2C", 0x57B6, padded_payload, timestamp=1.2)

    for idx in range(25):
        profiler.ingest_frame("C2S", 0x0462, b"\x01\x02\x03\x04", timestamp=2.0 + idx * 0.002)

    report = profiler.finalize()
    counts = report["summary"]["anomaly_counts"]
    assert counts["negative_compression_small_packet"] >= 1
    assert counts["negative_compression_high_entropy_large"] >= 1
    assert counts["high_zero_padding"] >= 1
    assert counts["pps_burst"] >= 1

    small_alerts = [
        a for a in report["anomalies"] if a["kind"] == "negative_compression_small_packet"
    ]
    assert any(a["opcode"] == 0x3C49 and a["is_0x73de_wrapped"] is True for a in small_alerts)


def test_pps_window_non_monotonic_and_timestamp_jumps_safe() -> None:
    win = bp.SlidingPpsWindow(window_sec=0.1)
    for idx in range(10):
        win.record(1.0 + idx * 0.005)
    win.record(0.5)
    win.record(1.01)
    assert win.out_of_order_count == 2
    win.record(100.0)
    assert win.jump_reset_count == 1
    assert len(win.timestamps) == 1
    assert abs(win.peak_pps - 100.0) < 1e-6


def test_streaming_quantiles_and_catalog_loading() -> None:
    hist = bp.SizeHistogram()
    for size in range(1, 101):
        hist.add(size)
    assert hist.quantile(0.50) == 50
    assert hist.quantile(0.95) == 95
    assert hist.quantile(0.99) == 99

    catalog = bp.load_opcode_catalog()
    assert len(catalog) > 1500
    assert 0x0462 in catalog
