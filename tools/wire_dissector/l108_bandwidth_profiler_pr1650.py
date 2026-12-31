# 【模块职责】提供高吞吐流式线协议带宽画像仪，统计精确熵、分位数、Raw LZMA 压缩比与四类异常。
# 【上游入口与下游输出】接收线帧或 login_batch.json，输出按方向与 Opcode 聚合的 JSON 画像报告。
# 【线程模型与不变量】单线程流式聚合；严格对齐服务端 Raw LZMA 参数与 0x73DE 容器边界校验。
# 【安全修改指南】修改直方图、抽样或解包逻辑后运行 pytest tools/wire_dissector/test_l108_bandwidth_profiler_pr1650.py。

"""High-throughput streaming bandwidth profiler for JFZR wire frames."""

from __future__ import annotations

import argparse
from collections import Counter, deque
from dataclasses import dataclass, field
import hashlib
import json
import lzma
import math
from pathlib import Path
import random
import re
import struct
import sys
from typing import Iterable, NamedTuple

HASH_NETSTREAM = 0x55E0
HASH_COMPRESSED = 0x73DE
HASH_ADDITIONAL = 0xFCAA
OP_HEARTBEAT = 0x0237
NETSTREAM_MAGIC = b"\xe0\x55"
MAX_SIZE_BUCKETS = 672

RAW_LZMA_FILTERS = [{
    "id": lzma.FILTER_LZMA1, "preset": 5, "lc": 3, "lp": 0,
    "pb": 2, "dict_size": 16384, "nice_len": 32,
}]

JAVA_OPCODE_RE = re.compile(r"static\s+final\s+int\s+(\w+)\s*=\s*(0x[0-9a-fA-F]+|\d+)\s*;")


@dataclass(frozen=True)
class ProfilerConfig:
    """Configuration thresholds for streaming profiling and anomaly classification."""

    flush_threshold: int = 65536
    reservoir_k: int = 64
    seed: int = 108
    max_cache_entries: int = 65536
    small_packet_max_bytes: int = 128
    high_entropy_min: float = 7.5
    high_entropy_min_bytes: int = 512
    zero_padding_min_rate: float = 0.50
    zero_padding_min_bytes: int = 32
    pps_window_sec: float = 0.1
    pps_burst_threshold: float = 200.0


class UnwrapResult(NamedTuple):
    """Decoded wire frame with 0x73DE container unwrapping metadata."""

    opcode: int
    payload: bytes
    stream_hash: int
    is_heartbeat: bool
    was_unwrapped: bool
    outer_opcode: int
    skipped_e055: int


def compress_raw_lzma(payload: bytes) -> int:
    """Return Raw LZMA compressed byte length using exact server RawLzmaCodec parameters."""
    if not payload:
        return 0
    return len(lzma.compress(payload, format=lzma.FORMAT_RAW, filters=RAW_LZMA_FILTERS))


def _load_opcodes_csv(csv_path: Path, catalog: dict[int, str]) -> None:
    if not csv_path.is_file():
        return
    for raw_line in csv_path.read_text(encoding="utf-8-sig").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(",", 4)
        code_text = parts[0].strip() if len(parts) >= 2 else ""
        if not code_text or code_text.upper() == "TBD":
            continue
        code = int(code_text, 0)
        if 0 <= code <= 0xFFFF:
            catalog.setdefault(code, parts[1].strip())


def _load_java_opcode_catalog(java_path: Path, catalog: dict[int, str]) -> None:
    if not java_path.is_file():
        return
    for match in JAVA_OPCODE_RE.finditer(java_path.read_text(encoding="utf-8-sig")):
        code = int(match.group(2), 0)
        if 0 <= code <= 0xFFFF:
            catalog.setdefault(code, match.group(1))


def load_opcode_catalog(
    opcodes_csv: Path | None = None, opcode_catalog_java: Path | None = None
) -> dict[int, str]:
    """Load merged opcode catalog from opcodes.csv and OpcodeCatalog.java."""
    repo_root = Path(__file__).resolve().parents[2]
    csv_path = opcodes_csv or (repo_root / "server-source/src/main/resources/opcodes.csv")
    java_path = opcode_catalog_java or (
        repo_root / "server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java"
    )
    catalog: dict[int, str] = {}
    _load_opcodes_csv(csv_path, catalog)
    _load_java_opcode_catalog(java_path, catalog)
    return catalog


def _scan_0x73de_inner(
    frame: bytes, known_opcodes: set[int] | None
) -> tuple[int | None, bytes | None, int]:
    """Scan a 0x73DE container from offset 6 for a boundary-valid E0 55 inner frame."""
    frame_len = len(frame)
    limit = frame_len - 4
    pos = 6
    skipped = 0
    offset6_match: tuple[int, bytes] | None = None
    while pos <= limit:
        idx = frame.find(NETSTREAM_MAGIC, pos, frame_len - 2)
        if idx == -1 or idx > limit:
            break
        inner_op = struct.unpack_from("<H", frame, idx + 2)[0]
        valid = known_opcodes is None or inner_op in known_opcodes
        if idx >= 8 and valid:
            if struct.unpack_from("<H", frame, idx - 2)[0] == frame_len - (idx - 2):
                return inner_op, frame[idx + 4 :], skipped
        elif idx == 6 and valid:
            offset6_match = (inner_op, frame[idx + 4 :])
        skipped += 1
        pos = idx + 1
    if offset6_match is not None:
        return offset6_match[0], offset6_match[1], max(0, skipped - 1)
    return None, None, skipped


def unwrap_wire_frame(frame: bytes, known_opcodes: set[int] | None = None) -> UnwrapResult:
    """Decode a 6-byte JFZR frame header and safely unwrap 0x73DE containers."""
    if len(frame) < 6:
        raise ValueError(f"Frame shorter than 6-byte header: {len(frame)}")
    total_len, stream_hash, outer_op = struct.unpack_from("<HHH", frame, 0)
    if total_len < 6 or total_len > len(frame):
        raise ValueError(f"Invalid frame total_len={total_len} for buffer size={len(frame)}")
    bounded = frame[:total_len]
    outer_payload = bounded[6:]
    if stream_hash != HASH_COMPRESSED or total_len < 12 or outer_op == OP_HEARTBEAT:
        is_hb = stream_hash == HASH_COMPRESSED and outer_op == OP_HEARTBEAT
        return UnwrapResult(outer_op, outer_payload, stream_hash, is_hb, False, outer_op, 0)
    inner_op, inner_payload, skipped = _scan_0x73de_inner(bounded, known_opcodes)
    if inner_op is not None and inner_payload is not None:
        return UnwrapResult(inner_op, inner_payload, stream_hash, False, True, outer_op, skipped)
    return UnwrapResult(outer_op, outer_payload, stream_hash, False, False, outer_op, skipped)


def _size_bucket_index(size: int) -> int:
    if size < 256:
        return size
    exp = size.bit_length() - 1
    idx = 256 + (exp - 8) * 32 + ((size - (1 << exp)) >> (exp - 5))
    return idx if idx < MAX_SIZE_BUCKETS else MAX_SIZE_BUCKETS - 1


def _bucket_lower_bound(idx: int) -> int:
    if idx < 256:
        return idx
    offset = idx - 256
    exp = 8 + (offset // 32)
    return (1 << exp) + (offset % 32) * (1 << (exp - 5))


@dataclass(slots=True)
class SizeHistogram:
    """O(1) streaming log-linear payload size histogram for P50/P95/P99 queries."""

    buckets: list[int] = field(default_factory=lambda: [0] * MAX_SIZE_BUCKETS)
    total: int = 0

    def add(self, size: int) -> None:
        self.buckets[_size_bucket_index(size)] += 1
        self.total += 1

    def quantile(self, q: float) -> int:
        if self.total == 0:
            return 0
        target = max(1, math.ceil(q * self.total))
        cumulative = 0
        for idx, count in enumerate(self.buckets):
            if count == 0:
                continue
            cumulative += count
            if cumulative >= target:
                return _bucket_lower_bound(idx)
        return _bucket_lower_bound(MAX_SIZE_BUCKETS - 1)


@dataclass(slots=True)
class SlidingPpsWindow:
    """Bounded 100ms sliding window PPS tracker safe against non-monotonic timestamps."""

    window_sec: float = 0.1
    timestamps: deque[float] = field(default_factory=deque)
    last_ts: float | None = None
    peak_in_window: int = 0
    out_of_order_count: int = 0
    jump_reset_count: int = 0

    def record(self, ts: float | None) -> None:
        if ts is None:
            return
        if self.last_ts is not None and ts < self.last_ts:
            self.out_of_order_count += 1
            return
        if self.last_ts is not None and ts - self.last_ts > self.window_sec:
            self.timestamps.clear()
            self.jump_reset_count += 1
        self.last_ts = ts
        self.timestamps.append(ts)
        cutoff = ts - self.window_sec
        while self.timestamps and self.timestamps[0] < cutoff:
            self.timestamps.popleft()
        if len(self.timestamps) > self.peak_in_window:
            self.peak_in_window = len(self.timestamps)

    @property
    def peak_pps(self) -> float:
        return self.peak_in_window / self.window_sec if self.window_sec > 0 else 0.0


@dataclass(slots=True)
class OpcodeStats:
    """Per-(direction, opcode) streaming byte histogram, quantiles, and LZMA state."""

    direction: str
    opcode: int
    rng: random.Random
    pps: SlidingPpsWindow
    frame_count: int = 0
    total_raw_bytes: int = 0
    total_wire_bytes: int = 0
    container_0x73de_count: int = 0
    buf: bytearray = field(default_factory=bytearray)
    hist: list[int] = field(default_factory=lambda: [0] * 256)
    sizes: SizeHistogram = field(default_factory=SizeHistogram)
    exact_raw_bytes: int = 0
    exact_lzma_bytes: int = 0
    dedup_hits: int = 0
    miss_seen: int = 0
    reservoir: list[tuple[tuple[int, int, bytes], int, int | None, bytes | None]] = field(
        default_factory=list
    )

    def flush_chunk(self, chunk: bytes | bytearray) -> None:
        if not chunk:
            return
        hist = self.hist
        for byte_val, count in Counter(chunk).items():
            hist[byte_val] += count

    def flush_buffer(self) -> None:
        if self.buf:
            self.flush_chunk(self.buf)
            self.buf.clear()

    def shannon_entropy(self) -> float:
        total = self.total_raw_bytes
        if total == 0:
            return 0.0
        entropy = 0.0
        for count in self.hist:
            if count > 0:
                prob = count / total
                entropy -= prob * math.log2(prob)
        return 0.0 if entropy == 0.0 else entropy

    def zero_fill_rate(self) -> float:
        return self.hist[0] / self.total_raw_bytes if self.total_raw_bytes > 0 else 0.0


def _make_alert(
    kind: str, entry: OpcodeStats, recommendation: str, **extra: object
) -> dict[str, object]:
    return {
        "kind": kind, "direction": entry.direction, "opcode": entry.opcode,
        "opcode_hex": f"0x{entry.opcode:04X}", "recommendation": recommendation, **extra,
    }


class BandwidthProfiler:
    """Streaming wire bandwidth profiler with dedup+reservoir Raw LZMA simulation."""

    def __init__(
        self, config: ProfilerConfig | None = None,
        opcode_names: dict[int, str] | None = None, known_opcodes: set[int] | None = None,
    ) -> None:
        self.config = config or ProfilerConfig()
        self.opcode_names = dict(opcode_names) if opcode_names is not None else {}
        self.known_opcodes = known_opcodes
        self.dedup_cache: dict[tuple[int, int, bytes], int] = {}
        self.stats: dict[tuple[str, int], OpcodeStats] = {}
        self.global_pps = SlidingPpsWindow(self.config.pps_window_sec)
        self.heartbeat_count = self.unwrapped_0x73de_count = 0
        self.skipped_e055_count = self.lzma_calls = 0

    def _get_stats(self, direction: str, opcode: int) -> OpcodeStats:
        key = (direction, opcode)
        entry = self.stats.get(key)
        if entry is None:
            rng = random.Random(self.config.seed ^ (opcode * 2654435761))
            entry = OpcodeStats(direction, opcode, rng, SlidingPpsWindow(self.config.pps_window_sec))
            self.stats[key] = entry
        return entry

    def _cache_put(self, key: tuple[int, int, bytes], lzma_len: int) -> None:
        if len(self.dedup_cache) < self.config.max_cache_entries:
            self.dedup_cache[key] = lzma_len

    def _record_lzma_sample(
        self, entry: OpcodeStats, opcode: int, payload: bytes, payload_len: int
    ) -> None:
        cache_key = (opcode, payload_len, hashlib.blake2b(payload, digest_size=8).digest())
        cached = self.dedup_cache.get(cache_key)
        if cached is not None:
            entry.dedup_hits += 1
            entry.exact_raw_bytes += payload_len
            entry.exact_lzma_bytes += cached
            return
        entry.miss_seen += 1
        k = self.config.reservoir_k
        if len(entry.reservoir) < k:
            lz_len = compress_raw_lzma(payload)
            self.lzma_calls += 1
            self._cache_put(cache_key, lz_len)
            entry.reservoir.append((cache_key, payload_len, lz_len, None))
            return
        slot = entry.rng.randrange(entry.miss_seen)
        if slot < k:
            entry.reservoir[slot] = (cache_key, payload_len, None, payload)

    def ingest_frame(
        self, direction: str, opcode: int, payload: bytes,
        timestamp: float | None = None, wire_len: int | None = None, from_0x73de: bool = False,
    ) -> None:
        """Ingest one decoded payload frame into streaming accumulators."""
        entry = self._get_stats(direction, opcode)
        payload_len = len(payload)
        entry.frame_count += 1
        entry.total_raw_bytes += payload_len
        entry.total_wire_bytes += wire_len if wire_len is not None else payload_len + 6
        if from_0x73de:
            entry.container_0x73de_count += 1
        entry.sizes.add(payload_len)
        entry.pps.record(timestamp)
        self.global_pps.record(timestamp)
        if payload_len == 0:
            return
        threshold = self.config.flush_threshold
        if payload_len >= threshold:
            entry.flush_buffer()
            entry.flush_chunk(payload)
        else:
            entry.buf.extend(payload)
            if len(entry.buf) >= threshold:
                entry.flush_buffer()
        self._record_lzma_sample(entry, opcode, payload, payload_len)

    def ingest_wire_frame(
        self, direction: str, frame: bytes, timestamp: float | None = None
    ) -> UnwrapResult:
        """Decode raw wire bytes, unwrap 0x73DE containers safely, and ingest."""
        result = unwrap_wire_frame(frame, self.known_opcodes)
        self.skipped_e055_count += result.skipped_e055
        self.heartbeat_count += int(result.is_heartbeat)
        self.unwrapped_0x73de_count += int(result.was_unwrapped)
        self.ingest_frame(
            direction, result.opcode, result.payload, timestamp,
            len(frame), result.stream_hash == HASH_COMPRESSED,
        )
        return result

    def ingest_login_batch_json(
        self, path: Path, direction: str = "S2C", step_sec: float = 0.005
    ) -> int:
        """Ingest frames from a login_batch.json fixture."""
        records = json.loads(path.read_text(encoding="utf-8"))
        for idx, rec in enumerate(records):
            opcode = int(rec["op"])
            name = rec.get("name")
            if name and name != "?":
                self.opcode_names.setdefault(opcode, name)
            self.ingest_frame(direction, opcode, bytes.fromhex(rec.get("hex", "")), idx * step_sec)
        return len(records)

    def _estimate_lzma(self, entry: OpcodeStats) -> tuple[float, float]:
        if entry.total_raw_bytes == 0:
            return 0.0, 0.0
        sample_raw = sample_lzma = 0
        for idx, (cache_key, raw_len, lz_len, pending) in enumerate(entry.reservoir):
            if lz_len is None and pending is not None:
                lz_len = self.dedup_cache.get(cache_key)
                if lz_len is None:
                    lz_len = compress_raw_lzma(pending)
                    self.lzma_calls += 1
                    self._cache_put(cache_key, lz_len)
                entry.reservoir[idx] = (cache_key, raw_len, lz_len, None)
            sample_raw += raw_len
            sample_lzma += lz_len or 0
        miss_raw = entry.total_raw_bytes - entry.exact_raw_bytes
        est_total = entry.exact_lzma_bytes + (
            miss_raw * (sample_lzma / sample_raw) if sample_raw > 0 else 0.0
        )
        return est_total, est_total / entry.total_raw_bytes

    def _classify_anomalies(
        self, entry: OpcodeStats, entropy: float, zero_rate: float, lzma_ratio: float
    ) -> list[dict[str, object]]:
        alerts: list[dict[str, object]] = []
        cfg = self.config
        avg_bytes = entry.total_raw_bytes / entry.frame_count if entry.frame_count else 0.0
        if entry.total_raw_bytes > 0 and lzma_ratio > 1.0:
            if avg_bytes <= cfg.small_packet_max_bytes:
                alerts.append(_make_alert(
                    "negative_compression_small_packet", entry,
                    "Bypass Raw LZMA for small frames (<=128B)",
                    is_0x73de_wrapped=entry.container_0x73de_count > 0,
                    lzma_ratio=round(lzma_ratio, 6), avg_payload_bytes=round(avg_bytes, 2),
                ))
            elif entropy >= cfg.high_entropy_min and avg_bytes > cfg.high_entropy_min_bytes:
                alerts.append(_make_alert(
                    "negative_compression_high_entropy_large", entry,
                    "Already compressed upstream; do not double-compress",
                    entropy=round(entropy, 6), lzma_ratio=round(lzma_ratio, 6),
                    avg_payload_bytes=round(avg_bytes, 2),
                ))
        if (
            entry.total_raw_bytes > 0
            and zero_rate >= cfg.zero_padding_min_rate
            and avg_bytes >= cfg.zero_padding_min_bytes
        ):
            alerts.append(_make_alert(
                "high_zero_padding", entry,
                "Compact zero-padded fields or enable compression",
                zero_fill_rate=round(zero_rate, 6), avg_payload_bytes=round(avg_bytes, 2),
            ))
        if entry.pps.peak_pps >= cfg.pps_burst_threshold:
            alerts.append(_make_alert(
                "pps_burst", entry, "Batch or rate-limit bursty frames",
                peak_pps_100ms=round(entry.pps.peak_pps, 2),
            ))
        return alerts

    def _build_entry_report(
        self, entry: OpcodeStats
    ) -> tuple[dict[str, object], list[dict[str, object]]]:
        entry.flush_buffer()
        entropy = entry.shannon_entropy()
        zero_rate = entry.zero_fill_rate()
        est_lzma, lzma_ratio = self._estimate_lzma(entry)
        alerts = self._classify_anomalies(entry, entropy, zero_rate, lzma_ratio)
        avg_bytes = entry.total_raw_bytes / entry.frame_count if entry.frame_count else 0.0
        record: dict[str, object] = {
            "direction": entry.direction, "opcode": entry.opcode,
            "opcode_hex": f"0x{entry.opcode:04X}",
            "name": self.opcode_names.get(entry.opcode, "?"),
            "frame_count": entry.frame_count, "total_raw_bytes": entry.total_raw_bytes,
            "total_wire_bytes": entry.total_wire_bytes, "avg_payload_bytes": round(avg_bytes, 2),
            "p50_bytes": entry.sizes.quantile(0.50), "p95_bytes": entry.sizes.quantile(0.95),
            "p99_bytes": entry.sizes.quantile(0.99), "entropy": entropy,
            "zero_fill_rate": zero_rate, "estimated_lzma_bytes": round(est_lzma, 2),
            "lzma_ratio": lzma_ratio,
            "is_negative_compression": entry.total_raw_bytes > 0 and lzma_ratio > 1.0,
            "dedup_hits": entry.dedup_hits, "reservoir_samples": len(entry.reservoir),
            "peak_pps_100ms": round(entry.pps.peak_pps, 2),
            "out_of_order_timestamps": entry.pps.out_of_order_count,
            "container_0x73de_count": entry.container_0x73de_count, "anomalies": alerts,
        }
        return record, alerts

    def finalize(self) -> dict[str, object]:
        """Flush buffers, finish reservoir LZMA sampling, and return full report."""
        opcodes_out: list[dict[str, object]] = []
        all_alerts: list[dict[str, object]] = []
        anomaly_counts: Counter[str] = Counter()
        total_frames = total_raw = neg_frames = 0
        for key in sorted(self.stats):
            entry = self.stats[key]
            record, alerts = self._build_entry_report(entry)
            opcodes_out.append(record)
            all_alerts.extend(alerts)
            anomaly_counts.update(str(a["kind"]) for a in alerts)
            total_frames += entry.frame_count
            total_raw += entry.total_raw_bytes
            neg_frames += entry.frame_count if record["is_negative_compression"] else 0
        return {
            "summary": {
                "total_frames": total_frames, "total_raw_bytes": total_raw,
                "negative_compression_frames": neg_frames,
                "heartbeat_count": self.heartbeat_count,
                "unwrapped_0x73de_count": self.unwrapped_0x73de_count,
                "skipped_e055_count": self.skipped_e055_count,
                "lzma_calls": self.lzma_calls, "dedup_cache_size": len(self.dedup_cache),
                "global_peak_pps_100ms": round(self.global_pps.peak_pps, 2),
                "global_out_of_order_timestamps": self.global_pps.out_of_order_count,
                "anomaly_counts": dict(anomaly_counts),
            },
            "opcodes": opcodes_out, "anomalies": all_alerts,
        }


def main(argv: Iterable[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L108 JFZR wire bandwidth profiler")
    parser.add_argument("--login-batch", type=Path, required=True, help="login_batch.json path")
    parser.add_argument("--json-out", type=Path, default=None, help="Optional JSON output path")
    args = parser.parse_args(list(argv) if argv is not None else None)
    catalog = load_opcode_catalog()
    profiler = BandwidthProfiler(opcode_names=catalog, known_opcodes=set(catalog))
    profiler.ingest_login_batch_json(args.login_batch)
    rendered = json.dumps(profiler.finalize(), indent=2, ensure_ascii=False)
    if args.json_out is not None:
        args.json_out.write_text(rendered + "\n", encoding="utf-8")
    else:
        sys.stdout.write(rendered + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
