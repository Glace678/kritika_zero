#!/usr/bin/env python3
# 【模块职责】零外部依赖单文件流式线协议带宽、信息熵、重复推包与 Raw LZMA 压缩收益画像仪。
# 【上游入口与下游输出】流式消费 L102 明文 JSONL 或 PCAP/PCAPNG，输出 bandwidth_profile.json 与自包含离线 HTML/SVG 报告。
# 【线程模型与不变量】单线程流式处理，所有分位数直方图、100ms 滑动窗与 LZMA 抽样均严格有界内存，绝不修改服务端代码。
# 【安全修改指南】修改帧头、熵精度、异常阈值或 LZMA 参数后运行 python3 -m unittest tools/wire_dissector/test_l108_bandwidth_profiler.py。

from __future__ import annotations

import argparse
from collections import Counter
import csv
import html
import json
import lzma
import math
import operator
from pathlib import Path
import struct
import sys
import time
from typing import Any, Iterator

# Wire framing constants aligned with FrameCodec.java
HEADER_LEN = 6
HASH_NETSTREAM = 0x55E0  # 21984
HASH_COMPRESSED = 0x73DE  # 29662
HASH_ADDITIONAL = 0xFCAA  # 64682
OP_HEARTBEAT = 0x0237  # 567
KNOWN_CONTAINERS = (HASH_NETSTREAM, HASH_COMPRESSED, HASH_ADDITIONAL)

CONTAINER_NAMES: dict[int, str] = {
    HASH_NETSTREAM: "0x55E0 (NetStream)",
    HASH_COMPRESSED: "0x73DE (CompressedNetStream)",
    HASH_ADDITIONAL: "0xFCAA (AdditionalHeaderNetStream)",
}

# Raw LZMA parameters aligned with RawLzmaCodec.java (LZMA2Options(5), niceLen=32, lc=3, lp=0, pb=2, dictSize=16384)
RAW_LZMA_FILTERS = [
    {
        "id": lzma.FILTER_LZMA1,
        "preset": 5,
        "lc": 3,
        "lp": 0,
        "pb": 2,
        "dict_size": 16384,
        "nice_len": 32,
    }
]

# Anomaly thresholds
LOW_ENTROPY_THRESHOLD = 4.5
LARGE_PACKET_THRESHOLD = 512
HIGH_FREQ_PPS_THRESHOLD = 30.0
DUP_SIMILARITY_THRESHOLD = 0.95
DUP_STREAK_THRESHOLD = 3

# Bounded-memory limits
EXACT_SIZE_LIMIT = 4096
SIZE_BUCKET_STEP = 64
BYTE_BUF_FLUSH_LIMIT = 131072
MAX_LZMA_SAMPLES = 12
MAX_LZMA_SAMPLE_BYTES = 65536
EXACT_SIM_LIMIT = 256
SIM_STRIDE = 16
MAX_TCP_BUFFER = 2 * 1024 * 1024
DEFAULT_SERVER_PORTS = frozenset({9000, 9100, 9200, 10000, 21000, 25000})

# Built-in server source hotspot map for key opcodes and domains
ROLE_PARTIAL_OPCODES = frozenset(
    {
        48117, 16326, 53959, 58553, 62307, 16947, 53848, 31904, 8002, 58906,
        5473, 32568, 10667, 54275, 42575, 42893, 8568, 10406, 21030, 45706, 39371,
    }
)
VILLAGE_STREAM_OPCODES = frozenset({0x66DC, 0xA8B2, 0x1379, 0xF8A2, 0xD7F6})
CONDITIONAL_S2C_OPCODES = frozenset(
    {
        0xB308, 0x3EEC, 0x927A, 0xBD89, 0x1F93, 0x2571, 0x27A1, 0x84E4,
        0xB257, 0xE45E, 0x4838, 0x0DED, 0x3985, 0x5EEB, 0xAB6C, 0xCC65, 0x7E42,
    }
)

BUILTIN_OPCODE_META: dict[int, tuple[str, str, str]] = {
    0x66DC: (
        "Apple::Protocol::FromServer::StageSystem::ActionSync",
        "StageSystem",
        "server-source/src/main/java/org/jfzr/combat/ai/MonsterAiOutbox.java & VillagePositionStream.java",
    ),
    0xA8B2: (
        "Apple::Protocol::FromServer::StageSystem::PositionSync",
        "StageSystem",
        "server-source/src/main/java/org/jfzr/net/aoi/VillagePositionStream.java",
    ),
    0x1379: (
        "Apple::Protocol::FromServer::StageSystem::DirectionSync",
        "StageSystem",
        "server-source/src/main/java/org/jfzr/net/aoi/VillagePositionStream.java",
    ),
    0xF8A2: (
        "Apple::Protocol::FromServer::StageSystem::VillageActionSync",
        "StageSystem",
        "server-source/src/main/java/org/jfzr/net/aoi/VillagePositionStream.java",
    ),
    0xD7F6: (
        "Apple::Protocol::FromServer::StageSystem::InternalVillageActionSync",
        "StageSystem",
        "server-source/src/main/java/org/jfzr/net/aoi/VillagePositionStream.java",
    ),
    0x0237: (
        "Apple::Protocol::SessionSystem::Heartbeat",
        "SessionSystem",
        "server-source/src/main/java/org/jfzr/protocol/FrameCodec.java",
    ),
}

DOMAIN_SOURCE_MAP: dict[str, str] = {
    "StageSystem": "server-source/src/main/java/org/jfzr/net/aoi/VillagePositionStream.java",
    "ActorSystem": "server-source/src/main/java/org/jfzr/protocol/RolePartialNativeCodec.java",
    "PlayerManagementSystem": "server-source/src/main/java/org/jfzr/protocol/RolePartialNativeCodec.java",
    "InventorySystem": "server-source/src/main/java/org/jfzr/protocol/RolePartialNativeCodec.java",
    "CombatSystem": "server-source/src/main/java/org/jfzr/combat/ai/MonsterAiOutbox.java",
    "SessionSystem": "server-source/src/main/java/org/jfzr/game/GameContext.java:L293-L312",
    "EventSystem": "server-source/src/main/java/org/jfzr/protocol/RawLzmaCodec.java",
}


class OpcodeCatalogIndex:
    """Opcode name, system domain, and server source hotspot resolver."""

    def __init__(self, csv_path: Path | None = None) -> None:
        self._by_dir_op: dict[tuple[str, int], tuple[str, str]] = {}
        self._by_op: dict[int, tuple[str, str]] = {}
        if csv_path is None:
            candidate = (
                Path(__file__).resolve().parents[2]
                / "server-source"
                / "src"
                / "main"
                / "resources"
                / "opcodes.csv"
            )
            if candidate.is_file():
                csv_path = candidate
        if csv_path is not None and csv_path.is_file():
            self._load_csv(csv_path)

    def _load_csv(self, csv_path: Path) -> None:
        with csv_path.open("r", encoding="utf-8", errors="replace") as handle:
            reader = csv.reader(handle)
            for row in reader:
                if not row or row[0].lstrip().startswith("#") or len(row) < 2:
                    continue
                raw_id = row[0].strip()
                if not raw_id or raw_id.upper() == "TBD":
                    continue
                try:
                    op_id = int(raw_id, 0)
                except ValueError:
                    continue
                name = row[1].strip()
                direction = row[2].strip().upper() if len(row) > 2 else ""
                domain = extract_system_domain(name)
                if direction in ("C2S", "S2C"):
                    self._by_dir_op.setdefault((direction, op_id), (name, domain))
                self._by_op.setdefault(op_id, (name, domain))

    def resolve(self, direction: str, opcode: int) -> tuple[str, str, str]:
        """Return (opcode_name, system_domain, source_location)."""
        hit = self._by_dir_op.get((direction, opcode)) or self._by_op.get(opcode)
        if hit is not None:
            name, domain = hit
        elif opcode in BUILTIN_OPCODE_META:
            name, domain, _ = BUILTIN_OPCODE_META[opcode]
        else:
            name = f"Opcode_0x{opcode:04X}"
            domain = "UnknownSystem"
        source = resolve_source_location(opcode, domain, direction)
        return name, domain, source


def extract_system_domain(full_name: str) -> str:
    parts = full_name.split("::")
    for part in parts:
        if part.endswith("System"):
            return part
    if len(parts) >= 2:
        return parts[-2]
    return "UnknownSystem"


def resolve_source_location(opcode: int, domain: str, direction: str) -> str:
    if opcode in BUILTIN_OPCODE_META:
        return BUILTIN_OPCODE_META[opcode][2]
    if opcode in ROLE_PARTIAL_OPCODES:
        return "server-source/src/main/java/org/jfzr/protocol/RolePartialNativeCodec.java"
    if opcode in VILLAGE_STREAM_OPCODES:
        return "server-source/src/main/java/org/jfzr/net/aoi/VillagePositionStream.java"
    if opcode in CONDITIONAL_S2C_OPCODES:
        return "server-source/src/main/java/org/jfzr/protocol/P12ConditionalS2cCodec.java"
    if domain in DOMAIN_SOURCE_MAP:
        return DOMAIN_SOURCE_MAP[domain]
    if direction == "S2C":
        return "server-source/src/main/java/org/jfzr/game/GameContext.java:L293-L312"
    return "server-source/src/main/java/org/jfzr/net/InboundRateLimiter.java:L24-L40"


def shannon_entropy_from_counts(counts: Counter[int], total_bytes: int) -> float:
    """Compute exact byte-level Shannon entropy H = -sum(p * log2(p))."""
    if total_bytes <= 0:
        return 0.0
    inv_total = 1.0 / total_bytes
    entropy = 0.0
    log2 = math.log2
    for count in counts.values():
        if count > 0:
            p = count * inv_total
            entropy -= p * log2(p)
    return 0.0 if entropy < 0.0 else entropy


def shannon_entropy_bytes(data: bytes | bytearray | memoryview) -> float:
    """Convenience helper for exact byte-level Shannon entropy."""
    if not data:
        return 0.0
    return shannon_entropy_from_counts(Counter(data), len(data))


def simulate_raw_lzma(payload: bytes) -> int:
    """Compress payload using RawLzmaCodec.java parameters and return byte length."""
    if not payload:
        return 0
    return len(lzma.compress(payload, format=lzma.FORMAT_RAW, filters=RAW_LZMA_FILTERS))


_EQ = operator.eq


def byte_diff_similarity(prev_data: bytes, curr_data: bytes) -> float:
    """Compute byte-position match ratio in [0.0, 1.0] between two adjacent payloads."""
    if prev_data == curr_data:
        return 1.0
    max_len = max(len(prev_data), len(curr_data))
    if max_len == 0:
        return 1.0
    return sum(map(_EQ, prev_data, curr_data)) / max_len


def percentile_from_histogram(size_hist: dict[int, int], total_count: int, q: float) -> int:
    """Compute exact/bucketed percentile from a bounded size histogram."""
    if total_count <= 0 or not size_hist:
        return 0
    target = max(1, math.ceil(total_count * q))
    acc = 0
    for size in sorted(size_hist):
        acc += size_hist[size]
        if acc >= target:
            return size
    return max(size_hist)


def _bucket_size(size: int) -> int:
    if size <= EXACT_SIZE_LIMIT:
        return size
    return ((size + SIZE_BUCKET_STEP - 1) // SIZE_BUCKET_STEP) * SIZE_BUCKET_STEP


def _flush_byte_buf(buf: bytearray, hist: Counter[int]) -> None:
    """Flush buffered payload bytes into exact byte-frequency Counter."""
    if len(buf) >= 1024 and len(set(buf[:256])) <= 80 and len(set(buf[-256:])) <= 80:
        uniq = set(buf)
        if len(uniq) <= 96:
            cnt = buf.count
            for b in uniq:
                hist[b] += cnt(b)
            buf.clear()
            return
    hist.update(buf)
    buf.clear()


class OpcodeAccumulator:
    """Bounded-memory streaming accumulator for a single (direction, opcode)."""

    __slots__ = (
        "direction",
        "opcode",
        "frames",
        "wire_bytes",
        "payload_bytes",
        "raw_bytes",
        "compressed_wire_bytes",
        "container_counts",
        "size_hist",
        "byte_hist",
        "_byte_buf",
        "prev_payload",
        "cur_dup_streak",
        "max_dup_streak",
        "dup_transitions",
        "sim_sum",
        "sim_samples",
        "_win_ring",
        "win_total",
        "peak_100ms_count",
        "_win_last_ms",
        "lzma_samples",
        "lzma_sample_bytes",
        "_lzma_samples_len",
        "neg_comp_frames",
        "explicit_raw_frames",
        "explicit_compressed_bytes",
        "explicit_raw_bytes",
    )

    def __init__(self, direction: str, opcode: int) -> None:
        self.direction = direction
        self.opcode = opcode
        self.frames = 0
        self.wire_bytes = 0
        self.payload_bytes = 0
        self.raw_bytes = 0
        self.compressed_wire_bytes = 0
        self.container_counts: dict[int, int] = {}
        self.size_hist: dict[int, int] = {}
        self.byte_hist: Counter[int] = Counter()
        self._byte_buf = bytearray()
        self.prev_payload: bytes | None = None
        self.cur_dup_streak = 0
        self.max_dup_streak = 0
        self.dup_transitions = 0
        self.sim_sum = 0.0
        self.sim_samples = 0
        self._win_ring: list[int] = [0] * 100
        self.win_total = 0
        self.peak_100ms_count = 0
        self._win_last_ms = -(1 << 62)
        self.lzma_samples: list[bytes] = []
        self.lzma_sample_bytes = 0
        self._lzma_samples_len = 0
        self.neg_comp_frames = 0
        self.explicit_raw_frames = 0
        self.explicit_compressed_bytes = 0
        self.explicit_raw_bytes = 0

    def add_frame(
        self,
        ts_ms: float,
        stream_hash: int,
        payload: bytes,
        wire_len: int,
        raw_len: int | None,
    ) -> None:
        plen = len(payload)
        frames = self.frames + 1
        self.frames = frames
        self.wire_bytes += wire_len
        self.payload_bytes += plen
        self.raw_bytes += raw_len if raw_len is not None else plen
        if stream_hash == HASH_COMPRESSED:
            self.compressed_wire_bytes += wire_len
            if raw_len is not None:
                self.explicit_raw_frames += 1
                self.explicit_compressed_bytes += plen
                self.explicit_raw_bytes += raw_len
                if plen > raw_len:
                    self.neg_comp_frames += 1

        cc = self.container_counts
        try:
            cc[stream_hash] += 1
        except KeyError:
            cc[stream_hash] = 1

        bsz = plen if plen <= EXACT_SIZE_LIMIT else _bucket_size(plen)
        sh = self.size_hist
        try:
            sh[bsz] += 1
        except KeyError:
            sh[bsz] = 1

        # Batched byte histogram update (100% exact)
        if plen:
            buf = self._byte_buf
            buf.extend(payload)
            if len(buf) >= BYTE_BUF_FLUSH_LIMIT:
                _flush_byte_buf(buf, self.byte_hist)

        # Adjacent similarity & consecutive duplicate tracking
        prev = self.prev_payload
        if prev is not None:
            if payload == prev:
                self.dup_transitions += 1
                streak = self.cur_dup_streak + 1
                self.cur_dup_streak = streak
                if streak > self.max_dup_streak:
                    self.max_dup_streak = streak
                self.sim_sum += 1.0
                self.sim_samples += 1
            else:
                self.cur_dup_streak = 1
                if self.sim_samples < EXACT_SIM_LIMIT or (frames & (SIM_STRIDE - 1)) == 0:
                    self.sim_sum += byte_diff_similarity(prev, payload)
                    self.sim_samples += 1
        else:
            self.cur_dup_streak = 1
            self.max_dup_streak = 1
        self.prev_payload = payload

        # Bounded 100ms sliding-window peak PPS (100-slot 1ms ring buffer, zero per-ms allocation)
        ms_int = int(ts_ms)
        last_ms = self._win_last_ms
        if ms_int == last_ms:
            self._win_ring[ms_int % 100] += 1
            win_total = self.win_total + 1
            self.win_total = win_total
            if win_total > self.peak_100ms_count:
                self.peak_100ms_count = win_total
        elif ms_int > last_ms:
            ring = self._win_ring
            diff = ms_int - last_ms
            if diff == 1:
                idx = ms_int % 100
                win_total = self.win_total + 1 - ring[idx]
                ring[idx] = 1
            elif diff >= 100:
                ring = [0] * 100
                ring[ms_int % 100] = 1
                self._win_ring = ring
                win_total = 1
            else:
                win_total = self.win_total
                for t in range(last_ms + 1, ms_int):
                    idx = t % 100
                    win_total -= ring[idx]
                    ring[idx] = 0
                idx = ms_int % 100
                win_total += 1 - ring[idx]
                ring[idx] = 1
            self._win_last_ms = ms_int
            self.win_total = win_total
            if win_total > self.peak_100ms_count:
                self.peak_100ms_count = win_total

        # Bounded LZMA sample reservoir (first K samples within byte cap)
        if self._lzma_samples_len < MAX_LZMA_SAMPLES and plen > 0:
            if self.lzma_sample_bytes + plen <= MAX_LZMA_SAMPLE_BYTES:
                self.lzma_samples.append(payload)
                self.lzma_sample_bytes += plen
                self._lzma_samples_len += 1

    def finalize_byte_hist(self) -> None:
        if self._byte_buf:
            _flush_byte_buf(self._byte_buf, self.byte_hist)


class StreamingBandwidthProfiler:
    """Streaming 4D protocol bandwidth, entropy, and anomaly profiler."""

    def __init__(self, catalog: OpcodeCatalogIndex | None = None, top_n: int = 20) -> None:
        self.catalog = catalog or OpcodeCatalogIndex()
        self.top_n = max(1, top_n)
        self.total_frames = 0
        self.total_wire_bytes = 0
        self.total_payload_bytes = 0
        self.min_ts_ms: float | None = None
        self.max_ts_ms: float | None = None

        self.by_dir_op: dict[tuple[str, int], OpcodeAccumulator] = {}
        self._s2c_ops: dict[int, OpcodeAccumulator] = {}
        self._c2s_ops: dict[int, OpcodeAccumulator] = {}
        self._dir_op_fast: dict[str, dict[int, OpcodeAccumulator]] = {
            "S2C": self._s2c_ops,
            "C2S": self._c2s_ops,
        }
        self.by_direction: dict[str, list[int]] = {}
        self.by_container: dict[int, list[int]] = {}
        self._last_cont_hash = -1
        self._last_cont_stat: list[int] | None = None

    def _get_or_create_acc(self, direction: str, opcode: int) -> OpcodeAccumulator:
        dir_map = self._dir_op_fast.get(direction)
        if dir_map is None:
            dir_map = {}
            self._dir_op_fast[direction] = dir_map
        acc = dir_map.get(opcode)
        if acc is None:
            acc = OpcodeAccumulator(direction, opcode)
            dir_map[opcode] = acc
            self.by_dir_op[(direction, opcode)] = acc
        return acc

    def ingest(
        self,
        ts_ms: float,
        direction: str,
        stream_hash: int,
        opcode: int,
        payload: bytes,
        wire_len: int | None = None,
        raw_len: int | None = None,
    ) -> None:
        """Ingest a single decoded wire frame in streaming O(1) bounded memory."""
        plen = len(payload)
        wlen = wire_len if wire_len is not None and wire_len > 0 else plen + HEADER_LEN

        self.total_frames += 1
        self.total_wire_bytes += wlen
        self.total_payload_bytes += plen

        min_ts = self.min_ts_ms
        if min_ts is None or ts_ms < min_ts:
            self.min_ts_ms = ts_ms
        max_ts = self.max_ts_ms
        if max_ts is None or ts_ms > max_ts:
            self.max_ts_ms = ts_ms

        if stream_hash == self._last_cont_hash:
            c_stat = self._last_cont_stat
            c_stat[0] += 1  # type: ignore[index]
            c_stat[1] += wlen  # type: ignore[index]
            c_stat[2] += plen  # type: ignore[index]
        else:
            by_cont = self.by_container
            c_stat = by_cont.get(stream_hash)
            if c_stat is None:
                c_stat = [1, wlen, plen]
                by_cont[stream_hash] = c_stat
            else:
                c_stat[0] += 1
                c_stat[1] += wlen
                c_stat[2] += plen
            self._last_cont_hash = stream_hash
            self._last_cont_stat = c_stat

        if direction == "S2C":
            try:
                acc = self._s2c_ops[opcode]
            except KeyError:
                acc = self._get_or_create_acc(direction, opcode)
        elif direction == "C2S":
            try:
                acc = self._c2s_ops[opcode]
            except KeyError:
                acc = self._get_or_create_acc(direction, opcode)
        else:
            acc = self._get_or_create_acc(direction, opcode)
        acc.add_frame(ts_ms, stream_hash, payload, wlen, raw_len)

    def finalize(self) -> dict[str, Any]:
        """Compute final 4D statistics, entropy, Raw LZMA simulation, anomalies, and savings."""
        duration_ms = 0.0
        if self.min_ts_ms is not None and self.max_ts_ms is not None:
            duration_ms = max(0.0, self.max_ts_ms - self.min_ts_ms)
        duration_sec = duration_ms / 1000.0 if duration_ms >= 1.0 else 1.0
        total_wire = max(1, self.total_wire_bytes)

        opcode_entries: list[dict[str, Any]] = []
        dir_agg: dict[str, list[int]] = {}
        domain_agg: dict[str, list[int]] = {}
        anomalies: list[dict[str, Any]] = []

        for acc in self.by_dir_op.values():
            acc.finalize_byte_hist()
            d_stat = dir_agg.get(acc.direction)
            if d_stat is None:
                dir_agg[acc.direction] = [acc.frames, acc.wire_bytes, acc.payload_bytes]
            else:
                d_stat[0] += acc.frames
                d_stat[1] += acc.wire_bytes
                d_stat[2] += acc.payload_bytes

            entry, entry_anomalies = self._build_opcode_entry(acc, total_wire, duration_sec)
            opcode_entries.append(entry)
            anomalies.extend(entry_anomalies)

            dom = entry["system_domain"]
            d_agg = domain_agg.get(dom)
            if d_agg is None:
                domain_agg[dom] = [acc.frames, acc.wire_bytes, acc.payload_bytes]
            else:
                d_agg[0] += acc.frames
                d_agg[1] += acc.wire_bytes
                d_agg[2] += acc.payload_bytes

        self.by_direction = dir_agg

        opcode_entries.sort(key=lambda item: (-item["wire_bytes"], item["direction"], item["opcode_int"]))
        top_opcodes = opcode_entries[: self.top_n]

        optimization_priorities = sorted(
            [e for e in opcode_entries if e["estimated_savable_kbps"] > 0.0 or e["anomalies"]],
            key=lambda item: (-item["estimated_savable_kbps"], -item["wire_bytes"]),
        )
        total_savable_kbps = sum(e["estimated_savable_kbps"] for e in optimization_priorities)

        return {
            "summary": {
                "total_frames": self.total_frames,
                "total_wire_bytes": self.total_wire_bytes,
                "total_payload_bytes": self.total_payload_bytes,
                "duration_ms": round(duration_ms, 3),
                "duration_sec": round(duration_sec, 6),
                "avg_bandwidth_kbps": round((self.total_wire_bytes / 1024.0) / duration_sec, 4),
                "total_estimated_savable_kbps": round(total_savable_kbps, 4),
                "distinct_direction_opcodes": len(opcode_entries),
                "anomaly_count": len(anomalies),
            },
            "dimensions": {
                "by_direction": self._format_dim_table(self.by_direction, total_wire, duration_sec),
                "by_container": self._format_container_table(self.by_container, total_wire, duration_sec),
                "by_system_domain": self._format_dim_table(domain_agg, total_wire, duration_sec),
                "by_direction_opcode": opcode_entries,
            },
            "top_20_opcodes": top_opcodes,
            "anomalies": anomalies,
            "optimization_priorities": optimization_priorities[: self.top_n],
        }

    def _build_opcode_entry(
        self, acc: OpcodeAccumulator, total_wire: int, duration_sec: float
    ) -> tuple[dict[str, Any], list[dict[str, Any]]]:
        op_name, domain, source_loc = self.catalog.resolve(acc.direction, acc.opcode)
        entropy = shannon_entropy_from_counts(acc.byte_hist, acc.payload_bytes)
        zero_ratio = (acc.byte_hist.get(0, 0) / acc.payload_bytes) if acc.payload_bytes > 0 else 0.0
        adj_sim = (acc.sim_sum / acc.sim_samples) if acc.sim_samples > 0 else 0.0
        dup_ratio = (acc.dup_transitions / (acc.frames - 1)) if acc.frames > 1 else 0.0
        peak_pps = acc.peak_100ms_count * 10.0
        mean_payload = (acc.payload_bytes / acc.frames) if acc.frames > 0 else 0.0

        p50 = percentile_from_histogram(acc.size_hist, acc.frames, 0.50)
        p95 = percentile_from_histogram(acc.size_hist, acc.frames, 0.95)
        p99 = percentile_from_histogram(acc.size_hist, acc.frames, 0.99)

        # Raw LZMA simulation on bounded payload sample
        sample_raw = 0
        sample_comp = 0
        for sample in acc.lzma_samples:
            sample_raw += len(sample)
            sample_comp += simulate_raw_lzma(sample)
        sim_lzma_ratio = (sample_comp / sample_raw) if sample_raw > 0 else 1.0

        # Primary container for this (direction, opcode)
        primary_container = max(acc.container_counts, key=acc.container_counts.get)
        has_uncompressed = any(c != HASH_COMPRESSED for c in acc.container_counts)
        has_0x73de = HASH_COMPRESSED in acc.container_counts

        # Detect 4 anomaly classes
        entry_anomalies: list[dict[str, Any]] = []
        recommendations: list[str] = []

        # Rule 1: Low-entropy uncompressed large packet (< 4.5 bits/byte and > 512B)
        if (
            has_uncompressed
            and acc.payload_bytes > 0
            and entropy < LOW_ENTROPY_THRESHOLD
            and (mean_payload > LARGE_PACKET_THRESHOLD or p95 > LARGE_PACKET_THRESHOLD)
        ):
            entry_anomalies.append(
                self._make_anomaly(
                    "low_entropy_large_packet",
                    "high",
                    acc,
                    op_name,
                    domain,
                    source_loc,
                    f"Uncompressed large packet (mean={mean_payload:.1f}B, p95={p95}B) with low entropy {entropy:.4f} bits/byte (zero_fill={zero_ratio:.1%})",
                )
            )
            recommendations.append("Enable Raw LZMA (0x73DE) or strip zero-padded fields")

        # Rule 2: Consecutive duplicate S2C push packets
        if (
            acc.direction == "S2C"
            and acc.frames >= DUP_STREAK_THRESHOLD
            and adj_sim >= DUP_SIMILARITY_THRESHOLD
            and acc.max_dup_streak >= DUP_STREAK_THRESHOLD
        ):
            entry_anomalies.append(
                self._make_anomaly(
                    "consecutive_duplicate_s2c",
                    "high",
                    acc,
                    op_name,
                    domain,
                    source_loc,
                    f"Consecutive duplicate S2C pushes (max_streak={acc.max_dup_streak}, adj_similarity={adj_sim:.4f}, dup_ratio={dup_ratio:.1%})",
                )
            )
            recommendations.append("Add state-change delta gating before S2C broadcast")

        # Rule 3: High-frequency spam / sync storm (> 30 PPS in 100ms window)
        if peak_pps > HIGH_FREQ_PPS_THRESHOLD:
            entry_anomalies.append(
                self._make_anomaly(
                    "high_frequency_storm",
                    "high",
                    acc,
                    op_name,
                    domain,
                    source_loc,
                    f"High-frequency burst detected: 100ms sliding-window peak {peak_pps:.1f} PPS (> {HIGH_FREQ_PPS_THRESHOLD:.0f} PPS)",
                )
            )
            recommendations.append("Throttle / coalesce updates in 50-100ms outbound window")

        # Rule 4: 0x73DE negative-compression small packet
        neg_comp_ratio = sim_lzma_ratio
        if acc.explicit_raw_frames > 0 and acc.explicit_raw_bytes > 0:
            neg_comp_ratio = acc.explicit_compressed_bytes / acc.explicit_raw_bytes
        if (
            has_0x73de
            and acc.opcode != OP_HEARTBEAT
            and (acc.neg_comp_frames > 0 or neg_comp_ratio > 1.0)
        ):
            entry_anomalies.append(
                self._make_anomaly(
                    "negative_compression_0x73de",
                    "medium",
                    acc,
                    op_name,
                    domain,
                    source_loc,
                    f"0x73DE container expands small payload (ratio={neg_comp_ratio:.3f}, mean={mean_payload:.1f}B)",
                )
            )
            recommendations.append("Bypass 0x73DE compression for small/high-entropy payloads and send via 0x55E0")

        # Estimate savable KB/s
        lzma_saved_bytes = 0.0
        if has_uncompressed and sim_lzma_ratio < 1.0:
            lzma_saved_bytes = acc.payload_bytes * (1.0 - sim_lzma_ratio)
        dedup_saved_bytes = 0.0
        if acc.direction == "S2C" and dup_ratio > 0.0:
            dedup_saved_bytes = acc.wire_bytes * dup_ratio
        neg_comp_saved_bytes = 0.0
        if has_0x73de and acc.opcode != OP_HEARTBEAT and neg_comp_ratio > 1.0:
            if acc.explicit_raw_frames > 0:
                neg_comp_saved_bytes = max(0.0, float(acc.explicit_compressed_bytes - acc.explicit_raw_bytes))
            else:
                neg_comp_saved_bytes = acc.payload_bytes * (neg_comp_ratio - 1.0)
        throttle_saved_bytes = 0.0
        if peak_pps > HIGH_FREQ_PPS_THRESHOLD:
            throttle_saved_bytes = acc.wire_bytes * (1.0 - (HIGH_FREQ_PPS_THRESHOLD / peak_pps))

        best_saved_bytes = max(lzma_saved_bytes, dedup_saved_bytes, neg_comp_saved_bytes, throttle_saved_bytes)
        savable_kbps = (best_saved_bytes / 1024.0) / duration_sec

        entry = {
            "direction": acc.direction,
            "opcode": f"0x{acc.opcode:04X}",
            "opcode_int": acc.opcode,
            "opcode_name": op_name,
            "system_domain": domain,
            "primary_container": f"0x{primary_container:04X}",
            "containers": {f"0x{k:04X}": v for k, v in sorted(acc.container_counts.items())},
            "frames": acc.frames,
            "wire_bytes": acc.wire_bytes,
            "payload_bytes": acc.payload_bytes,
            "bandwidth_share_pct": round((acc.wire_bytes / total_wire) * 100.0, 4),
            "bandwidth_kbps": round((acc.wire_bytes / 1024.0) / duration_sec, 4),
            "size_p50": p50,
            "size_p95": p95,
            "size_p99": p99,
            "mean_payload_bytes": round(mean_payload, 2),
            "peak_100ms_pps": round(peak_pps, 2),
            "shannon_entropy": round(entropy, 8),
            "zero_fill_ratio": round(zero_ratio, 6),
            "adjacent_similarity": round(adj_sim, 6),
            "max_consecutive_duplicates": acc.max_dup_streak,
            "sim_lzma_ratio": round(sim_lzma_ratio, 6),
            "estimated_savable_kbps": round(savable_kbps, 4),
            "anomalies": [a["type"] for a in entry_anomalies],
            "recommendations": recommendations or ["Monitor baseline"],
            "source_location": source_loc,
        }
        return entry, entry_anomalies

    def _make_anomaly(
        self,
        rule_type: str,
        severity: str,
        acc: OpcodeAccumulator,
        op_name: str,
        domain: str,
        source_loc: str,
        detail: str,
    ) -> dict[str, Any]:
        return {
            "type": rule_type,
            "severity": severity,
            "direction": acc.direction,
            "opcode": f"0x{acc.opcode:04X}",
            "opcode_int": acc.opcode,
            "opcode_name": op_name,
            "system_domain": domain,
            "frames": acc.frames,
            "wire_bytes": acc.wire_bytes,
            "detail": detail,
            "source_location": source_loc,
        }

    def _format_dim_table(
        self, agg: dict[str, list[int]], total_wire: int, duration_sec: float
    ) -> list[dict[str, Any]]:
        rows = []
        for name, (frames, wire_b, pay_b) in sorted(agg.items(), key=lambda kv: (-kv[1][1], kv[0])):
            rows.append(
                {
                    "key": name,
                    "frames": frames,
                    "wire_bytes": wire_b,
                    "payload_bytes": pay_b,
                    "bandwidth_share_pct": round((wire_b / total_wire) * 100.0, 4),
                    "bandwidth_kbps": round((wire_b / 1024.0) / duration_sec, 4),
                }
            )
        return rows

    def _format_container_table(
        self, agg: dict[int, list[int]], total_wire: int, duration_sec: float
    ) -> list[dict[str, Any]]:
        rows = []
        for cid, (frames, wire_b, pay_b) in sorted(agg.items(), key=lambda kv: (-kv[1][1], kv[0])):
            rows.append(
                {
                    "key": f"0x{cid:04X}",
                    "label": CONTAINER_NAMES.get(cid, f"0x{cid:04X}"),
                    "frames": frames,
                    "wire_bytes": wire_b,
                    "payload_bytes": pay_b,
                    "bandwidth_share_pct": round((wire_b / total_wire) * 100.0, 4),
                    "bandwidth_kbps": round((wire_b / 1024.0) / duration_sec, 4),
                }
            )
        return rows


def _parse_int_cached(value: Any, cache: dict[Any, int], default: int = 0) -> int:
    if type(value) is int:
        cache[value] = value
        return value
    hit = cache.get(value)
    if hit is not None:
        return hit
    if isinstance(value, bool):
        return int(value)
    if isinstance(value, str):
        text = value.strip()
        if text == "NetStream":
            parsed = HASH_NETSTREAM
        elif text == "CompressedNetStream":
            parsed = HASH_COMPRESSED
        elif text == "AdditionalHeaderNetStream":
            parsed = HASH_ADDITIONAL
        else:
            parsed = int(text, 0) if text else default
    else:
        parsed = default
    cache[value] = parsed
    return parsed


def _normalize_direction(raw_dir: Any) -> str:
    if not isinstance(raw_dir, str):
        return "S2C"
    upper = raw_dir.strip().upper()
    if upper in ("C2S", "CLIENT_TO_SERVER", "OUT", "TX", "UP", "UPLINK"):
        return "C2S"
    if upper in ("S2C", "SERVER_TO_CLIENT", "IN", "RX", "DOWN", "DOWNLINK"):
        return "S2C"
    return upper or "S2C"


def _normalize_ts_ms(rec: dict[str, Any]) -> float:
    if "timestamp_ms" in rec:
        return float(rec["timestamp_ms"])
    if "ts_ms" in rec:
        return float(rec["ts_ms"])
    if "ts" in rec:
        ts = float(rec["ts"])
        # Heuristic: Unix epoch seconds (1e9..1e11) -> convert to ms
        if 1_000_000_000.0 <= ts < 100_000_000_000.0:
            return ts * 1000.0
        return ts
    return 0.0


def _first_present_key(rec: dict[str, Any], candidates: tuple[str, ...]) -> str | None:
    for key in candidates:
        if key in rec:
            return key
    return None


def _detect_jsonl_schema(
    rec: dict[str, Any],
) -> tuple[str, str, str, str, str, str | None, str | None, int, bool] | None:
    """Detect exact homogeneous schema from the first JSONL record, or None to use generic parsing."""
    if not isinstance(rec, dict):
        return None
    ts_key = _first_present_key(rec, ("timestamp_ms", "ts_ms", "ts"))
    dir_key = "direction" if "direction" in rec else None
    cont_key = _first_present_key(rec, ("container", "stream_hash"))
    op_key = "opcode" if "opcode" in rec else None
    pay_key = _first_present_key(rec, ("payload_hex", "payload"))
    if ts_key is None or dir_key is None or cont_key is None or op_key is None or pay_key is None:
        return None

    wire_key = _first_present_key(rec, ("wire_len", "compressed_len"))
    raw_key = _first_present_key(rec, ("raw_len", "uncompressed_len", "decompressed_len"))

    matched = 5
    if wire_key is not None:
        matched += 1
    if raw_key is not None:
        matched += 1
    if len(rec) != matched:
        return None
    return ts_key, dir_key, cont_key, op_key, pay_key, wire_key, raw_key, matched, ts_key == "ts"


def _parse_jsonl_record_generic(
    rec: dict[str, Any],
    cont_cache: dict[Any, int],
    op_cache: dict[Any, int],
    dir_cache: dict[Any, str],
    fromhex: Any,
) -> tuple[float, str, int, int, bytes, int | None, int | None]:
    """General-purpose fallback parser for heterogeneous or partial JSONL records."""
    ts_ms = _normalize_ts_ms(rec)

    raw_dir = rec.get("direction", "S2C")
    direction = dir_cache.get(raw_dir)
    if direction is None:
        direction = _normalize_direction(raw_dir)
        dir_cache[raw_dir] = direction

    if "container" in rec:
        raw_container = rec["container"]
    elif "stream_hash" in rec:
        raw_container = rec["stream_hash"]
    else:
        raw_container = HASH_NETSTREAM
    stream_hash = cont_cache.get(raw_container)
    if stream_hash is None:
        stream_hash = _parse_int_cached(raw_container, cont_cache, HASH_NETSTREAM)

    raw_op = rec.get("opcode", 0)
    opcode = op_cache.get(raw_op)
    if opcode is None:
        opcode = _parse_int_cached(raw_op, op_cache, 0)

    if "payload_hex" in rec:
        phex = rec["payload_hex"]
    elif "payload" in rec:
        phex = rec["payload"]
    else:
        phex = ""
    payload = fromhex(phex) if phex else b""

    if "wire_len" in rec:
        wire_len = rec["wire_len"]
    elif "compressed_len" in rec:
        wire_len = rec["compressed_len"]
    else:
        wire_len = None

    if "raw_len" in rec:
        raw_len = rec["raw_len"]
    elif "uncompressed_len" in rec:
        raw_len = rec["uncompressed_len"]
    elif "decompressed_len" in rec:
        raw_len = rec["decompressed_len"]
    else:
        raw_len = None

    wlen_int = int(wire_len) if wire_len is not None else None
    rlen_int = int(raw_len) if raw_len is not None else None
    return ts_ms, direction, stream_hash, opcode, payload, wlen_int, rlen_int


def _iter_jsonl_dicts(path: Path) -> Iterator[dict[str, Any]]:
    """Fast streaming JSON object reader for JSONL with comment/blank-line skipping."""
    loads = json.loads
    scan_once = getattr(json.JSONDecoder(), "scan_once", None)
    with path.open("r", encoding="utf-8") as handle:
        for line in handle:
            if line[0] == "{" and scan_once is not None:
                try:
                    rec, end = scan_once(line, 0)
                    n = len(line)
                    if end == n or (end + 1 == n and line[end] == "\n"):
                        yield rec
                        continue
                except StopIteration:
                    pass
                yield loads(line)
                continue
            s = line.strip()
            if not s or s[0] == "#":
                continue
            yield loads(s)


def iter_jsonl_frames(path: Path) -> Iterator[tuple[float, str, int, int, bytes, int | None, int | None]]:
    """Stream-parse L102 plaintext JSONL records with first-line schema adaptation."""
    fromhex = bytes.fromhex
    cont_cache: dict[Any, int] = {}
    op_cache: dict[Any, int] = {}
    dir_cache: dict[Any, str] = {}
    cont_get = cont_cache.get
    op_get = op_cache.get
    dir_get = dir_cache.get

    schema_checked = False
    ts_key = dir_key = cont_key = op_key = pay_key = ""
    wire_key: str | None = None
    raw_key: str | None = None
    expected_len = -1
    ts_epoch_check = False

    for rec in _iter_jsonl_dicts(path):
        if not schema_checked:
            schema_checked = True
            detected = _detect_jsonl_schema(rec)
            if detected is not None:
                ts_key, dir_key, cont_key, op_key, pay_key, wire_key, raw_key, expected_len, ts_epoch_check = detected

        if len(rec) == expected_len:
            try:
                raw_ts = rec[ts_key]
                ts_ms = raw_ts if type(raw_ts) is float else float(raw_ts)
                if ts_epoch_check and 1_000_000_000.0 <= ts_ms < 100_000_000_000.0:
                    ts_ms *= 1000.0

                raw_dir = rec[dir_key]
                direction = dir_get(raw_dir)
                if direction is None:
                    direction = _normalize_direction(raw_dir)
                    dir_cache[raw_dir] = direction

                raw_cont = rec[cont_key]
                stream_hash = cont_get(raw_cont)
                if stream_hash is None:
                    stream_hash = _parse_int_cached(raw_cont, cont_cache, HASH_NETSTREAM)

                raw_op = rec[op_key]
                opcode = op_get(raw_op)
                if opcode is None:
                    opcode = _parse_int_cached(raw_op, op_cache, 0)

                phex = rec[pay_key]
                payload = fromhex(phex) if phex else b""

                wlen_int = None
                if wire_key is not None:
                    raw_w = rec[wire_key]
                    if raw_w is not None:
                        wlen_int = int(raw_w)

                rlen_int = None
                if raw_key is not None:
                    raw_r = rec[raw_key]
                    if raw_r is not None:
                        rlen_int = int(raw_r)

                yield ts_ms, direction, stream_hash, opcode, payload, wlen_int, rlen_int
                continue
            except (KeyError, TypeError, ValueError):
                pass

        yield _parse_jsonl_record_generic(rec, cont_cache, op_cache, dir_cache, fromhex)


def _ingest_jsonl_file(path: Path, profiler: StreamingBandwidthProfiler) -> None:
    """Direct JSONL-to-profiler fast path avoiding per-frame generator and ingest call overhead."""
    loads = json.loads
    scan_once = getattr(json.JSONDecoder(), "scan_once", None)
    fromhex = bytes.fromhex
    cont_cache: dict[Any, int] = {}
    op_cache: dict[Any, int] = {}
    dir_cache: dict[Any, str] = {}
    cont_get = cont_cache.get
    op_get = op_cache.get
    dir_get = dir_cache.get
    ingest = profiler.ingest
    s2c_ops = profiler._s2c_ops
    c2s_ops = profiler._c2s_ops
    s2c_raw: dict[Any, Any] = {}
    c2s_raw: dict[Any, Any] = {}
    get_or_create_acc = profiler._get_or_create_acc
    by_cont = profiler.by_container

    total_frames = profiler.total_frames
    total_wire = profiler.total_wire_bytes
    total_pay = profiler.total_payload_bytes
    min_ts = profiler.min_ts_ms
    max_ts = profiler.max_ts_ms
    last_cont_hash = profiler._last_cont_hash
    last_cont_stat = profiler._last_cont_stat
    last_raw_cont: Any = object()

    schema_checked = False
    ts_key = dir_key = cont_key = op_key = pay_key = ""
    wire_key: str | None = None
    raw_key: str | None = None
    expected_len = -1
    ts_epoch_check = False
    has_opt_lens = False

    with path.open("r", encoding="utf-8") as handle:
        for line in handle:
            if line[0] == "{" and scan_once is not None:
                try:
                    rec, end = scan_once(line, 0)
                    try:
                        if line[end] != "\n":
                            rec = loads(line)
                    except IndexError:
                        pass
                except StopIteration:
                    rec = loads(line)
            else:
                s = line.strip()
                if not s or s[0] == "#":
                    continue
                rec = loads(s)

            if not schema_checked:
                schema_checked = True
                detected = _detect_jsonl_schema(rec)
                if detected is not None:
                    (
                        ts_key,
                        dir_key,
                        cont_key,
                        op_key,
                        pay_key,
                        wire_key,
                        raw_key,
                        expected_len,
                        ts_epoch_check,
                    ) = detected
                    has_opt_lens = wire_key is not None or raw_key is not None

            if len(rec) == expected_len and not has_opt_lens:
                try:
                    raw_ts = rec[ts_key]
                    raw_dir = rec[dir_key]
                    raw_cont = rec[cont_key]
                    raw_op = rec[op_key]
                    phex = rec[pay_key]

                    ts_ms = raw_ts if type(raw_ts) is float else float(raw_ts)
                    if ts_epoch_check and 1_000_000_000.0 <= ts_ms < 100_000_000_000.0:
                        ts_ms *= 1000.0

                    payload = fromhex(phex) if phex else b""
                    plen = len(payload)
                    wlen = plen + HEADER_LEN

                    if raw_dir == "S2C":
                        try:
                            acc_add = s2c_raw[raw_op]
                        except KeyError:
                            opcode = op_get(raw_op)
                            if opcode is None:
                                opcode = _parse_int_cached(raw_op, op_cache, 0)
                            acc = s2c_ops.get(opcode) or get_or_create_acc("S2C", opcode)
                            acc_add = acc.add_frame
                            s2c_raw[raw_op] = acc_add
                    elif raw_dir == "C2S":
                        try:
                            acc_add = c2s_raw[raw_op]
                        except KeyError:
                            opcode = op_get(raw_op)
                            if opcode is None:
                                opcode = _parse_int_cached(raw_op, op_cache, 0)
                            acc = c2s_ops.get(opcode) or get_or_create_acc("C2S", opcode)
                            acc_add = acc.add_frame
                            c2s_raw[raw_op] = acc_add
                    else:
                        direction = dir_get(raw_dir)
                        if direction is None:
                            direction = _normalize_direction(raw_dir)
                            dir_cache[raw_dir] = direction
                        opcode = op_get(raw_op)
                        if opcode is None:
                            opcode = _parse_int_cached(raw_op, op_cache, 0)
                        acc_add = get_or_create_acc(direction, opcode).add_frame

                    if raw_cont == last_raw_cont:
                        stream_hash = last_cont_hash
                        last_cont_stat[0] += 1  # type: ignore[index]
                        last_cont_stat[1] += wlen  # type: ignore[index]
                        last_cont_stat[2] += plen  # type: ignore[index]
                    else:
                        stream_hash = cont_get(raw_cont)
                        if stream_hash is None:
                            stream_hash = _parse_int_cached(raw_cont, cont_cache, HASH_NETSTREAM)
                        c_stat = by_cont.get(stream_hash)
                        if c_stat is None:
                            c_stat = [1, wlen, plen]
                            by_cont[stream_hash] = c_stat
                        else:
                            c_stat[0] += 1
                            c_stat[1] += wlen
                            c_stat[2] += plen
                        last_raw_cont = raw_cont
                        last_cont_hash = stream_hash
                        last_cont_stat = c_stat

                    total_frames += 1
                    total_wire += wlen
                    total_pay += plen
                    if min_ts is None or ts_ms < min_ts:
                        min_ts = ts_ms
                    if max_ts is None or ts_ms > max_ts:
                        max_ts = ts_ms

                    acc_add(ts_ms, stream_hash, payload, wlen, None)
                    continue
                except (KeyError, TypeError, ValueError):
                    pass

            profiler.total_frames = total_frames
            profiler.total_wire_bytes = total_wire
            profiler.total_payload_bytes = total_pay
            profiler.min_ts_ms = min_ts
            profiler.max_ts_ms = max_ts
            profiler._last_cont_hash = last_cont_hash
            profiler._last_cont_stat = last_cont_stat

            ts_ms, direction, stream_hash, opcode, payload, wlen_int, rlen_int = _parse_jsonl_record_generic(
                rec, cont_cache, op_cache, dir_cache, fromhex
            )
            ingest(ts_ms, direction, stream_hash, opcode, payload, wlen_int, rlen_int)

            total_frames = profiler.total_frames
            total_wire = profiler.total_wire_bytes
            total_pay = profiler.total_payload_bytes
            min_ts = profiler.min_ts_ms
            max_ts = profiler.max_ts_ms
            last_cont_hash = profiler._last_cont_hash
            last_cont_stat = profiler._last_cont_stat

    profiler.total_frames = total_frames
    profiler.total_wire_bytes = total_wire
    profiler.total_payload_bytes = total_pay
    profiler.min_ts_ms = min_ts
    profiler.max_ts_ms = max_ts
    profiler._last_cont_hash = last_cont_hash
    profiler._last_cont_stat = last_cont_stat


def _extract_tcp_from_link(link_type: int, pkt: bytes) -> tuple[bytes, int, bytes, int, bytes] | None:
    """Extract (src_ip, src_port, dst_ip, dst_port, tcp_payload) from raw capture packet."""
    offset = 0
    ethertype = 0x0800
    if link_type == 1:  # Ethernet
        if len(pkt) < 14:
            return None
        ethertype = struct.unpack_from("!H", pkt, 12)[0]
        offset = 14
        while ethertype in (0x8100, 0x88A8) and offset + 4 <= len(pkt):
            ethertype = struct.unpack_from("!H", pkt, offset + 2)[0]
            offset += 4
    elif link_type in (0, 108):  # Loopback
        if len(pkt) < 4:
            return None
        offset = 4
    elif link_type == 113:  # Linux SLL
        if len(pkt) < 16:
            return None
        ethertype = struct.unpack_from("!H", pkt, 14)[0]
        offset = 16
    elif link_type == 276:  # Linux SLL2
        if len(pkt) < 20:
            return None
        ethertype = struct.unpack_from("!H", pkt, 0)[0]
        offset = 20
    elif link_type in (101, 228):  # Raw IP
        offset = 0
    else:
        return None

    if offset >= len(pkt):
        return None
    version = pkt[offset] >> 4
    if version == 4 and ethertype in (0x0800, 0):
        if offset + 20 > len(pkt):
            return None
        ihl = (pkt[offset] & 0x0F) * 4
        total_len = struct.unpack_from("!H", pkt, offset + 2)[0]
        proto = pkt[offset + 9]
        if proto != 6 or ihl < 20:
            return None
        src_ip = pkt[offset + 12 : offset + 16]
        dst_ip = pkt[offset + 16 : offset + 20]
        ip_end = min(len(pkt), offset + total_len) if total_len >= ihl else len(pkt)
        tcp_off = offset + ihl
    elif version == 6:
        if offset + 40 > len(pkt):
            return None
        proto = pkt[offset + 6]
        if proto != 6:
            return None
        src_ip = pkt[offset + 8 : offset + 24]
        dst_ip = pkt[offset + 24 : offset + 40]
        ip_end = len(pkt)
        tcp_off = offset + 40
    else:
        return None

    if tcp_off + 20 > ip_end:
        return None
    src_port, dst_port = struct.unpack_from("!HH", pkt, tcp_off)
    tcp_hdr_len = ((pkt[tcp_off + 12] >> 4) & 0x0F) * 4
    if tcp_hdr_len < 20 or tcp_off + tcp_hdr_len > ip_end:
        return None
    tcp_payload = pkt[tcp_off + tcp_hdr_len : ip_end]
    if not tcp_payload:
        return None
    return src_ip, src_port, dst_ip, dst_port, tcp_payload


def _unwrap_0x73de_body(opcode: int, body: bytes) -> tuple[int, bytes, int | None]:
    """Unwrap 0x73DE container per FrameCodec.unwrapContainer or Raw LZMA header."""
    if opcode == OP_HEARTBEAT or len(body) < 6:
        return opcode, body, len(body)

    # FrameCodec.unwrapContainer: scan for inner 0x55E0 marker (0xE0, 0x55)
    marker_idx = body.find(b"\xe0\x55")
    if marker_idx != -1 and marker_idx + 4 <= len(body):
        inner_op = struct.unpack_from("<H", body, marker_idx + 2)[0]
        inner_body = body[marker_idx + 4 :]
        return inner_op, inner_body, len(inner_body)

    # Optional Raw LZMA block: [5-byte props][u32 raw_len][lzma_stream]
    if len(body) >= 10:
        prop0 = body[0]
        dict_sz = struct.unpack_from("<I", body, 1)[0]
        raw_sz = struct.unpack_from("<I", body, 5)[0]
        if prop0 < 225 and 4096 <= dict_sz <= 67108864 and 0 < raw_sz <= 1048576:
            try:
                lc = prop0 % 9
                lp = (prop0 // 9) % 5
                pb = prop0 // 45
                filt = [{"id": lzma.FILTER_LZMA1, "lc": lc, "lp": lp, "pb": pb, "dict_size": dict_sz}]
                raw_data = lzma.decompress(body[9:], format=lzma.FORMAT_RAW, filters=filt, memlimit=16 * 1024 * 1024)
                if len(raw_data) == raw_sz:
                    return opcode, body, raw_sz
            except (lzma.LZMAError, ValueError):
                pass
    return opcode, body, None


def _drain_wire_frames(
    ts_ms: float, direction: str, buf: bytearray
) -> Iterator[tuple[float, str, int, int, bytes, int | None, int | None]]:
    """Parse 6-byte LE FrameCodec frames from a reassembled TCP stream buffer."""
    offset = 0
    buf_len = len(buf)
    while buf_len - offset >= HEADER_LEN:
        total_len, stream_hash, opcode = struct.unpack_from("<HHH", buf, offset)
        if total_len < HEADER_LEN or stream_hash not in KNOWN_CONTAINERS:
            # Resync by advancing 1 byte on non-protocol noise
            offset += 1
            continue
        if buf_len - offset < total_len:
            break
        body = bytes(buf[offset + HEADER_LEN : offset + total_len])
        offset += total_len
        if stream_hash == HASH_COMPRESSED:
            eff_op, eff_body, raw_len = _unwrap_0x73de_body(opcode, body)
            yield ts_ms, direction, stream_hash, eff_op, eff_body, total_len, raw_len
        else:
            yield ts_ms, direction, stream_hash, opcode, body, total_len, len(body)
    if offset > 0:
        del buf[:offset]
    if len(buf) > MAX_TCP_BUFFER:
        del buf[: len(buf) - MAX_TCP_BUFFER]


def _iter_pcap_raw_packets(path: Path) -> Iterator[tuple[float, int, bytes]]:
    """Stream raw (ts_ms, link_type, packet_bytes) from classic PCAP."""
    with path.open("rb") as handle:
        ghdr = handle.read(24)
        if len(ghdr) < 24:
            return
        magic = ghdr[:4]
        if magic == b"\xd4\xc3\xb2\xa1":
            endian, ts_div = "<", 1000.0
        elif magic == b"\xa1\xb2\xc3\xd4":
            endian, ts_div = ">", 1000.0
        elif magic == b"\x4d\x3c\xb2\xa1":
            endian, ts_div = "<", 1_000_000.0
        elif magic == b"\xa1\xb2\x3c\x4d":
            endian, ts_div = ">", 1_000_000.0
        else:
            return
        link_type = struct.unpack_from(endian + "I", ghdr, 20)[0]
        rec_struct = struct.Struct(endian + "IIII")
        while True:
            rhdr = handle.read(16)
            if len(rhdr) < 16:
                break
            ts_sec, ts_sub, incl_len, _orig_len = rec_struct.unpack(rhdr)
            pkt = handle.read(incl_len)
            if len(pkt) < incl_len:
                break
            ts_ms = ts_sec * 1000.0 + (ts_sub / ts_div)
            yield ts_ms, link_type, pkt


def _iter_pcapng_raw_packets(path: Path) -> Iterator[tuple[float, int, bytes]]:
    """Stream raw (ts_ms, link_type, packet_bytes) from PCAPNG."""
    interfaces: list[tuple[int, float]] = []
    endian = "<"
    with path.open("rb") as handle:
        while True:
            bhdr = handle.read(8)
            if len(bhdr) < 8:
                break
            btype_le = struct.unpack_from("<I", bhdr, 0)[0]
            if btype_le == 0x0A0D0D0A:  # Section Header Block
                blen_le = struct.unpack_from("<I", bhdr, 4)[0]
                bom = handle.read(4)
                if len(bom) < 4:
                    break
                endian = "<" if bom == b"\x4d\x3c\x2b\x1a" else ">"
                blen = blen_le if endian == "<" else struct.unpack_from(">I", bhdr, 4)[0]
                rest = max(0, blen - 12)
                handle.read(rest)
                interfaces.clear()
                continue

            btype, blen = struct.unpack(endian + "II", bhdr)
            body_len = blen - 12
            if body_len < 0:
                break
            body = handle.read(body_len)
            handle.read(4)  # trailing block total length
            if len(body) < body_len:
                break

            if btype == 0x00000001 and len(body) >= 8:  # IDB
                link_type = struct.unpack_from(endian + "H", body, 0)[0]
                ts_resol = 1e-6
                opt_off = 8
                while opt_off + 4 <= len(body):
                    opt_code, opt_len = struct.unpack_from(endian + "HH", body, opt_off)
                    opt_off += 4
                    if opt_code == 0:
                        break
                    if opt_code == 9 and opt_len >= 1 and opt_off < len(body):
                        val = body[opt_off]
                        ts_resol = (2.0 ** -(val & 0x7F)) if (val & 0x80) else (10.0 ** -val)
                    opt_off += (opt_len + 3) & ~3
                interfaces.append((link_type, ts_resol))
            elif btype == 0x00000006 and len(body) >= 20:  # EPB
                iface_id, ts_hi, ts_lo, cap_len, _orig_len = struct.unpack_from(endian + "IIIII", body, 0)
                link_type, ts_resol = interfaces[iface_id] if iface_id < len(interfaces) else (1, 1e-6)
                ts_ms = ((ts_hi << 32) | ts_lo) * ts_resol * 1000.0
                yield ts_ms, link_type, body[20 : 20 + cap_len]
            elif btype == 0x00000003 and len(body) >= 4:  # SPB
                link_type, _ = interfaces[0] if interfaces else (1, 1e-6)
                yield 0.0, link_type, body[4:]


def iter_pcap_frames(
    path: Path, server_ports: frozenset[int] = DEFAULT_SERVER_PORTS
) -> Iterator[tuple[float, str, int, int, bytes, int | None, int | None]]:
    """Stream-parse PCAP or PCAPNG and reassemble FrameCodec 6-byte wire frames."""
    with path.open("rb") as probe:
        magic = probe.read(4)
    if magic == b"\x0a\x0d\x0d\x0a":
        raw_iter = _iter_pcapng_raw_packets(path)
    else:
        raw_iter = _iter_pcap_raw_packets(path)

    streams: dict[tuple[bytes, int, bytes, int], bytearray] = {}
    for ts_ms, link_type, pkt in raw_iter:
        extracted = _extract_tcp_from_link(link_type, pkt)
        if extracted is None:
            continue
        src_ip, src_port, dst_ip, dst_port, tcp_payload = extracted
        if dst_port in server_ports:
            direction = "C2S"
        elif src_port in server_ports:
            direction = "S2C"
        else:
            direction = "C2S" if dst_port < src_port else "S2C"
        flow_key = (src_ip, src_port, dst_ip, dst_port)
        buf = streams.get(flow_key)
        if buf is None:
            buf = bytearray()
            streams[flow_key] = buf
        buf.extend(tcp_payload)
        yield from _drain_wire_frames(ts_ms, direction, buf)


def detect_input_format(path: Path) -> str:
    """Detect input file format ('pcap', 'pcapng', or 'jsonl') by magic bytes."""
    with path.open("rb") as handle:
        magic = handle.read(4)
    if magic in (b"\xd4\xc3\xb2\xa1", b"\xa1\xb2\xc3\xd4", b"\x4d\x3c\xb2\xa1", b"\xa1\xb2\x3c\x4d"):
        return "pcap"
    if magic == b"\x0a\x0d\x0d\x0a":
        return "pcapng"
    return "jsonl"


def _render_svg_flame_chart(top_opcodes: list[dict[str, Any]]) -> str:
    """Render an inline SVG horizontal flame/bar chart for Top-N opcodes."""
    row_h = 28
    pad_top = 34
    pad_left = 270
    pad_right = 155
    chart_w = 560
    width = pad_left + chart_w + pad_right
    height = pad_top + max(1, len(top_opcodes)) * row_h + 24

    max_bytes = max((item["wire_bytes"] for item in top_opcodes), default=1)
    palette = ["#38bdf8", "#818cf8", "#34d399", "#fbbf24", "#f472b6", "#a78bfa", "#2dd4bf"]
    domain_colors: dict[str, str] = {}

    parts = [
        f'<svg viewBox="0 0 {width} {height}" width="100%" height="{height}" '
        f'xmlns="http://www.w3.org/2000/svg" role="img" aria-label="Top Opcode Bandwidth Flame Chart">',
        f'<rect x="0" y="0" width="{width}" height="{height}" rx="10" fill="#0f172a"/>',
        f'<text x="16" y="22" fill="#e2e8f0" font-size="13" font-weight="700" font-family="ui-monospace,SFMono-Regular,Menlo,monospace">'
        f'Top-{len(top_opcodes)} Opcode Bandwidth Flame Bar Chart (Wire Bytes &amp; Share %)</text>',
    ]

    for idx, item in enumerate(top_opcodes):
        y = pad_top + idx * row_h
        dom = item["system_domain"]
        if item["anomalies"]:
            fill = "#f87171"
        else:
            if dom not in domain_colors:
                domain_colors[dom] = palette[len(domain_colors) % len(palette)]
            fill = domain_colors[dom]

        bar_w = max(3.0, (item["wire_bytes"] / max(1, max_bytes)) * chart_w)
        short_name = item["opcode_name"].split("::")[-1][:22]
        label = html.escape(f"{item['direction']} {item['opcode']} {short_name}")
        kb_val = item["wire_bytes"] / 1024.0
        metric = html.escape(f"{kb_val:.1f} KB ({item['bandwidth_share_pct']:.1f}%) H={item['shannon_entropy']:.2f}")

        parts.append(
            f'<text x="{pad_left - 10}" y="{y + 17}" text-anchor="end" fill="#cbd5e1" '
            f'font-size="11.5" font-family="ui-monospace,SFMono-Regular,Menlo,monospace">{label}</text>'
        )
        parts.append(
            f'<rect x="{pad_left}" y="{y + 4}" width="{bar_w:.1f}" height="18" rx="4" fill="{fill}" opacity="0.92"/>'
        )
        parts.append(
            f'<text x="{pad_left + bar_w + 8:.1f}" y="{y + 17}" fill="#94a3b8" '
            f'font-size="11" font-family="ui-monospace,SFMono-Regular,Menlo,monospace">{metric}</text>'
        )

    parts.append("</svg>")
    return "\n".join(parts)


def render_html_report(report: dict[str, Any], input_label: str) -> str:
    """Render a 100% self-contained offline HTML/SVG diagnostic report."""
    s = report["summary"]
    top_ops = report["top_20_opcodes"]
    anomalies = report["anomalies"]
    priorities = report["optimization_priorities"]
    svg_chart = _render_svg_flame_chart(top_ops)

    def _dim_rows(rows: list[dict[str, Any]], label_key: str = "key") -> str:
        out = []
        for r in rows:
            out.append(
                "<tr>"
                f"<td><code>{html.escape(str(r.get(label_key, r['key'])))}</code></td>"
                f"<td>{r['frames']:,}</td>"
                f"<td>{r['wire_bytes'] / 1024.0:,.2f} KB</td>"
                f"<td>{r['bandwidth_share_pct']:.2f}%</td>"
                f"<td>{r['bandwidth_kbps']:.2f} KB/s</td>"
                "</tr>"
            )
        return "\n".join(out) or "<tr><td colspan='5'>No data</td></tr>"

    op_rows = []
    for item in top_ops:
        badges = " ".join(
            f"<span class='badge badge-alert'>{html.escape(a)}</span>" for a in item["anomalies"]
        ) or "<span class='badge badge-ok'>clean</span>"
        op_rows.append(
            "<tr>"
            f"<td><code>{html.escape(item['direction'])}</code></td>"
            f"<td><code>{html.escape(item['opcode'])}</code></td>"
            f"<td>{html.escape(item['opcode_name'])}</td>"
            f"<td>{html.escape(item['system_domain'])}</td>"
            f"<td><code>{html.escape(item['primary_container'])}</code></td>"
            f"<td>{item['frames']:,}</td>"
            f"<td>{item['wire_bytes'] / 1024.0:,.2f} KB ({item['bandwidth_share_pct']:.2f}%)</td>"
            f"<td>{item['size_p50']}/{item['size_p95']}/{item['size_p99']} B</td>"
            f"<td>{item['peak_100ms_pps']:.1f}</td>"
            f"<td>{item['shannon_entropy']:.3f}</td>"
            f"<td>{item['zero_fill_ratio'] * 100.0:.1f}%</td>"
            f"<td>{item['adjacent_similarity'] * 100.0:.1f}%</td>"
            f"<td>{item['sim_lzma_ratio']:.3f}</td>"
            f"<td>{badges}</td>"
            "</tr>"
        )

    prio_rows = []
    for item in priorities:
        prio_rows.append(
            "<tr>"
            f"<td><strong>{item['estimated_savable_kbps']:.2f} KB/s</strong></td>"
            f"<td><code>{html.escape(item['direction'])} {html.escape(item['opcode'])}</code></td>"
            f"<td>{html.escape(item['opcode_name'].split('::')[-1])}</td>"
            f"<td>{html.escape(', '.join(item['anomalies']) or 'compression_opportunity')}</td>"
            f"<td>{html.escape('; '.join(item['recommendations']))}</td>"
            f"<td><code>{html.escape(item['source_location'])}</code></td>"
            "</tr>"
        )

    anom_rows = []
    for a in anomalies:
        anom_rows.append(
            "<tr>"
            f"<td><span class='badge badge-alert'>{html.escape(a['type'])}</span></td>"
            f"<td><code>{html.escape(a['direction'])} {html.escape(a['opcode'])}</code></td>"
            f"<td>{html.escape(a['detail'])}</td>"
            f"<td><code>{html.escape(a['source_location'])}</code></td>"
            "</tr>"
        )

    return f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width, initial-scale=1"/>
<title>L108 Wire Bandwidth &amp; Entropy Profiler — {html.escape(input_label)}</title>
<style>
  :root {{ --bg:#0b1120; --card:#111827; --border:#1f2937; --text:#e5e7eb; --muted:#9ca3af; --accent:#38bdf8; --danger:#f87171; --ok:#34d399; }}
  * {{ box-sizing:border-box; }}
  body {{ margin:0; padding:24px; background:var(--bg); color:var(--text); font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif; line-height:1.45; }}
  h1,h2 {{ margin:0 0 12px 0; font-weight:700; }}
  h1 {{ font-size:22px; color:#f8fafc; }}
  h2 {{ font-size:16px; color:#bae6fd; margin-top:26px; border-bottom:1px solid var(--border); padding-bottom:6px; }}
  .subtitle {{ color:var(--muted); font-size:13px; margin-bottom:18px; }}
  .grid {{ display:grid; grid-template-columns:repeat(auto-fit,minmax(175px,1fr)); gap:12px; margin-bottom:20px; }}
  .kpi {{ background:var(--card); border:1px solid var(--border); border-radius:10px; padding:14px; }}
  .kpi-label {{ color:var(--muted); font-size:12px; text-transform:uppercase; letter-spacing:.04em; }}
  .kpi-val {{ font-size:22px; font-weight:700; color:#f8fafc; margin-top:4px; }}
  .kpi-accent {{ color:var(--accent); }}
  .kpi-danger {{ color:var(--danger); }}
  .card {{ background:var(--card); border:1px solid var(--border); border-radius:10px; padding:14px; margin-bottom:16px; overflow-x:auto; }}
  .dim-grid {{ display:grid; grid-template-columns:repeat(auto-fit,minmax(420px,1fr)); gap:14px; }}
  table {{ width:100%; border-collapse:collapse; font-size:12.5px; }}
  th,td {{ text-align:left; padding:7px 9px; border-bottom:1px solid var(--border); vertical-align:top; }}
  th {{ color:#93c5fd; font-weight:600; white-space:nowrap; }}
  code {{ font-family:ui-monospace,SFMono-Regular,Menlo,monospace; font-size:12px; color:#cbd5e1; }}
  .badge {{ display:inline-block; padding:2px 7px; border-radius:999px; font-size:11px; font-weight:600; margin:1px; }}
  .badge-alert {{ background:rgba(248,113,113,.16); color:#fca5a5; border:1px solid rgba(248,113,113,.4); }}
  .badge-ok {{ background:rgba(52,211,153,.14); color:#6ee7b7; border:1px solid rgba(52,211,153,.35); }}
</style>
</head>
<body>
  <h1>L108 Wire Protocol Bandwidth &amp; Entropy Profiler</h1>
  <div class="subtitle">Input: <code>{html.escape(input_label)}</code> | Zero-dependency offline report (Raw LZMA aligned with RawLzmaCodec.java)</div>

  <div class="grid">
    <div class="kpi"><div class="kpi-label">Total Frames</div><div class="kpi-val">{s['total_frames']:,}</div></div>
    <div class="kpi"><div class="kpi-label">Total Wire Volume</div><div class="kpi-val">{s['total_wire_bytes'] / 1024.0:,.2f} KB</div></div>
    <div class="kpi"><div class="kpi-label">Session Duration</div><div class="kpi-val">{s['duration_sec']:.2f} s</div></div>
    <div class="kpi"><div class="kpi-label">Avg Bandwidth</div><div class="kpi-val kpi-accent">{s['avg_bandwidth_kbps']:.2f} KB/s</div></div>
    <div class="kpi"><div class="kpi-label">Estimated Savable</div><div class="kpi-val kpi-accent">{s['total_estimated_savable_kbps']:.2f} KB/s</div></div>
    <div class="kpi"><div class="kpi-label">Anomaly Alerts</div><div class="kpi-val kpi-danger">{s['anomaly_count']}</div></div>
  </div>

  <div class="card">{svg_chart}</div>

  <h2>Optimization Priority Table (Sorted by Estimated Savable KB/s)</h2>
  <div class="card">
    <table>
      <thead><tr><th>Savable KB/s</th><th>Dir / Opcode</th><th>Message</th><th>Trigger</th><th>Recommendation</th><th>Server Source Hotspot</th></tr></thead>
      <tbody>{"".join(prio_rows) or "<tr><td colspan='6'>No optimization hotspots detected</td></tr>"}</tbody>
    </table>
  </div>

  <h2>Anomaly Alerts ({len(anomalies)})</h2>
  <div class="card">
    <table>
      <thead><tr><th>Rule</th><th>Dir / Opcode</th><th>Diagnostic Detail</th><th>Server Source Hotspot</th></tr></thead>
      <tbody>{"".join(anom_rows) or "<tr><td colspan='4'>No anomalies detected</td></tr>"}</tbody>
    </table>
  </div>

  <h2>4D Breakdown: Direction, Stream Container &amp; System Domain</h2>
  <div class="dim-grid">
    <div class="card"><h3>By Direction</h3><table><thead><tr><th>Direction</th><th>Frames</th><th>Wire KB</th><th>Share</th><th>KB/s</th></tr></thead><tbody>{_dim_rows(report['dimensions']['by_direction'])}</tbody></table></div>
    <div class="card"><h3>By Stream Container</h3><table><thead><tr><th>Container</th><th>Frames</th><th>Wire KB</th><th>Share</th><th>KB/s</th></tr></thead><tbody>{_dim_rows(report['dimensions']['by_container'], 'label')}</tbody></table></div>
    <div class="card"><h3>By System Domain</h3><table><thead><tr><th>Domain</th><th>Frames</th><th>Wire KB</th><th>Share</th><th>KB/s</th></tr></thead><tbody>{_dim_rows(report['dimensions']['by_system_domain'])}</tbody></table></div>
  </div>

  <h2>Top-{len(top_ops)} Opcode Bandwidth, Entropy &amp; LZMA Leaderboard</h2>
  <div class="card">
    <table>
      <thead><tr><th>Dir</th><th>Opcode</th><th>Name</th><th>Domain</th><th>Container</th><th>Frames</th><th>Wire Bytes (%)</th><th>P50/P95/P99</th><th>Peak PPS</th><th>Entropy</th><th>Zero%</th><th>Adj Sim</th><th>LZMA Ratio</th><th>Status</th></tr></thead>
      <tbody>{"".join(op_rows) or "<tr><td colspan='14'>No frames</td></tr>"}</tbody>
    </table>
  </div>
</body>
</html>
"""


def profile_file(
    input_path: Path,
    out_dir: Path,
    opcodes_csv: Path | None = None,
    server_ports: frozenset[int] = DEFAULT_SERVER_PORTS,
    top_n: int = 20,
) -> dict[str, Any]:
    """Run full streaming profile on a JSONL, PCAP, or PCAPNG file and write JSON + HTML."""
    catalog = OpcodeCatalogIndex(opcodes_csv)
    profiler = StreamingBandwidthProfiler(catalog=catalog, top_n=top_n)
    fmt = detect_input_format(input_path)
    if fmt == "jsonl":
        _ingest_jsonl_file(input_path, profiler)
    else:
        ingest = profiler.ingest
        for ts_ms, direction, stream_hash, opcode, payload, wire_len, raw_len in iter_pcap_frames(
            input_path, server_ports=server_ports
        ):
            ingest(ts_ms, direction, stream_hash, opcode, payload, wire_len, raw_len)

    report = profiler.finalize()
    out_dir.mkdir(parents=True, exist_ok=True)
    json_path = out_dir / "bandwidth_profile.json"
    html_path = out_dir / "bandwidth_profile.html"
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    html_path.write_text(render_html_report(report, str(input_path)), encoding="utf-8")
    return report


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="L108 zero-dependency streaming wire-protocol bandwidth, entropy, and LZMA profiler."
    )
    parser.add_argument("--input", "-i", required=True, type=Path, help="Input L102 JSONL, PCAP, or PCAPNG file.")
    parser.add_argument("--out-dir", "-o", required=True, type=Path, help="Output directory for JSON and HTML reports.")
    parser.add_argument("--opcodes-csv", type=Path, default=None, help="Optional path to opcodes.csv catalog.")
    parser.add_argument(
        "--server-port",
        type=int,
        action="append",
        default=None,
        help="Server TCP port for PCAP direction detection (repeatable).",
    )
    parser.add_argument("--top-n", type=int, default=20, help="Number of top opcodes to include in leaderboard.")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    if not args.input.is_file():
        print(f"error: input file not found: {args.input}", file=sys.stderr)
        return 2
    ports = frozenset(args.server_port) if args.server_port else DEFAULT_SERVER_PORTS
    t0 = time.perf_counter()
    report = profile_file(
        input_path=args.input,
        out_dir=args.out_dir,
        opcodes_csv=args.opcodes_csv,
        server_ports=ports,
        top_n=args.top_n,
    )
    elapsed = time.perf_counter() - t0
    s = report["summary"]
    print(
        f"[L108] frames={s['total_frames']:,} wire={s['total_wire_bytes'] / 1024.0:.2f}KB "
        f"anomalies={s['anomaly_count']} savable={s['total_estimated_savable_kbps']:.2f}KB/s "
        f"elapsed={elapsed:.3f}s -> {args.out_dir}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
