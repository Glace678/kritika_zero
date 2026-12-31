# 【模块职责】L108 协议流量画像仪：基于多源方向感知目录生成 Top-20 带宽榜单、系统域聚合与源码定位优化报告。
# 【上游入口与下游输出】读取 login_batch.json 或抓包 JSON/JSONL，输出 JSON 与 Markdown 报告。
# 【线程模型与不变量】纯只读分析，不修改任何仓库资源或抓包文件；同向碰撞显式暴露 ambiguous_candidates。
# 【安全修改指南】调整报表字段后同步更新 test_l108_opcode_catalog.py 并跑 unittest 验证。

from __future__ import annotations

import argparse
import json
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from l108_opcode_catalog import (
    OpcodeCatalog,
    OpcodeEntry,
    format_opcode,
    normalize_direction,
    parse_opcode,
)


@dataclass(frozen=True)
class FrameRecord:
    opcode: int
    direction: str | None
    byte_length: int
    raw_name: str = ""


@dataclass
class _OpcodeStats:
    opcode: int
    direction: str
    entry: OpcodeEntry | None
    frame_count: int = 0
    total_bytes: int = 0


@dataclass
class _SystemStats:
    system: str
    frame_count: int = 0
    total_bytes: int = 0
    opcodes: set[str] = field(default_factory=set)
    source_locations: list[str] = field(default_factory=list)


def load_frames(input_path: Path | str, default_direction: str | None = "S2C") -> list[FrameRecord]:
    path = Path(input_path)
    text = path.read_text(encoding="utf-8").strip()
    if not text:
        return []
    if text.startswith("["):
        raw_items = json.loads(text)
    elif text.startswith("{"):
        parsed = json.loads(text)
        raw_items = parsed.get("frames", [parsed]) if isinstance(parsed, dict) else []
    else:
        raw_items = [json.loads(line) for line in text.splitlines() if line.strip()]
    return [_parse_frame_item(item, default_direction) for item in raw_items]


def _parse_frame_item(item: dict[str, Any], default_direction: str | None) -> FrameRecord:
    raw_op = item.get("opcode", item.get("op", item.get("opHex", 0)))
    opcode = parse_opcode(raw_op)
    raw_dir = item.get("direction", item.get("dir", default_direction))
    direction = normalize_direction(str(raw_dir)) if raw_dir is not None else None
    raw_len = item.get("bytes", item.get("len", item.get("size", 0)))
    byte_length = int(raw_len)
    raw_name = str(item.get("name", ""))
    return FrameRecord(opcode=opcode, direction=direction, byte_length=byte_length, raw_name=raw_name)


def profile_frames(
    frames: list[FrameRecord],
    catalog: OpcodeCatalog,
    top_n: int = 20,
) -> dict[str, Any]:
    op_buckets: dict[tuple[str, int], _OpcodeStats] = {}
    sys_buckets: dict[str, _SystemStats] = {}
    resolved_frames = 0
    resolved_bytes = 0
    total_bytes = 0

    for frame in frames:
        entry = catalog.lookup(frame.opcode, frame.direction)
        dir_label = frame.direction or (entry.direction if entry is not None else "UNKNOWN")
        key = (dir_label, frame.opcode)
        bucket = op_buckets.get(key)
        if bucket is None:
            bucket = _OpcodeStats(opcode=frame.opcode, direction=dir_label, entry=entry)
            op_buckets[key] = bucket
        bucket.frame_count += 1
        bucket.total_bytes += frame.byte_length
        total_bytes += frame.byte_length
        if entry is not None:
            resolved_frames += 1
            resolved_bytes += frame.byte_length
        _accumulate_system(sys_buckets, frame, entry)

    return _assemble_report(
        frames_count=len(frames),
        total_bytes=total_bytes,
        resolved_frames=resolved_frames,
        resolved_bytes=resolved_bytes,
        op_buckets=op_buckets,
        sys_buckets=sys_buckets,
        catalog=catalog,
        top_n=top_n,
    )


def _accumulate_system(
    sys_buckets: dict[str, _SystemStats],
    frame: FrameRecord,
    entry: OpcodeEntry | None,
) -> None:
    system = entry.system if entry is not None else "UNKNOWN"
    stat = sys_buckets.get(system)
    if stat is None:
        stat = _SystemStats(system=system)
        sys_buckets[system] = stat
    stat.frame_count += 1
    stat.total_bytes += frame.byte_length
    stat.opcodes.add(format_opcode(frame.opcode))
    if entry is not None:
        for loc in entry.source_locations:
            if loc not in stat.source_locations:
                stat.source_locations.append(loc)


def _assemble_report(
    frames_count: int,
    total_bytes: int,
    resolved_frames: int,
    resolved_bytes: int,
    op_buckets: dict[tuple[str, int], _OpcodeStats],
    sys_buckets: dict[str, _SystemStats],
    catalog: OpcodeCatalog,
    top_n: int,
) -> dict[str, Any]:
    sorted_ops = sorted(
        op_buckets.values(),
        key=lambda b: (-b.total_bytes, -b.frame_count, b.direction, b.opcode),
    )
    top_rows = [_format_opcode_row(b, total_bytes) for b in sorted_ops[:top_n]]
    collision_hits = [
        _format_opcode_row(b, total_bytes)
        for b in sorted_ops
        if b.entry is not None and b.entry.ambiguous_candidates
    ]
    system_rows = _format_system_rows(sys_buckets, total_bytes)
    priorities = _build_optimization_priorities(top_rows)
    frame_cov = round((resolved_frames / frames_count) * 100.0, 2) if frames_count else 100.0
    byte_cov = round((resolved_bytes / total_bytes) * 100.0, 2) if total_bytes else 100.0
    return {
        "catalog_metadata": catalog.metadata(),
        "catalog_sources_loaded": list(catalog.catalog_sources_loaded),
        "catalog_sources_missing": list(catalog.catalog_sources_missing),
        "summary": {
            "total_frames": frames_count,
            "resolved_frames": resolved_frames,
            "unknown_frames": frames_count - resolved_frames,
            "frame_coverage_pct": frame_cov,
            "total_bytes": total_bytes,
            "resolved_bytes": resolved_bytes,
            "unknown_bytes": total_bytes - resolved_bytes,
            "byte_coverage_pct": byte_cov,
        },
        "top_opcodes": top_rows,
        "system_aggregation": system_rows,
        "optimization_priorities": priorities,
        "collision_hits": collision_hits,
    }


def _format_opcode_row(bucket: _OpcodeStats, total_bytes: int) -> dict[str, Any]:
    share = round((bucket.total_bytes / total_bytes) * 100.0, 2) if total_bytes else 0.0
    entry = bucket.entry
    if entry is None:
        return {
            "opcode": bucket.opcode,
            "opcode_hex": format_opcode(bucket.opcode),
            "direction": bucket.direction,
            "name": "UNKNOWN",
            "display_name": "UNKNOWN",
            "system": "UNKNOWN",
            "source": "unresolved",
            "aliases": [],
            "frame_count": bucket.frame_count,
            "total_bytes": bucket.total_bytes,
            "byte_share_pct": share,
            "source_locations": [],
            "ambiguous_candidates": [],
        }
    return {
        "opcode": bucket.opcode,
        "opcode_hex": format_opcode(bucket.opcode),
        "direction": bucket.direction,
        "name": entry.name,
        "display_name": entry.display_name(),
        "system": entry.system,
        "source": entry.source,
        "aliases": list(entry.aliases),
        "frame_count": bucket.frame_count,
        "total_bytes": bucket.total_bytes,
        "byte_share_pct": share,
        "source_locations": list(entry.source_locations),
        "ambiguous_candidates": [c.to_dict() for c in entry.ambiguous_candidates],
    }


def _format_system_rows(
    sys_buckets: dict[str, _SystemStats],
    total_bytes: int,
) -> list[dict[str, Any]]:
    ordered = sorted(sys_buckets.values(), key=lambda s: (-s.total_bytes, -s.frame_count, s.system))
    rows: list[dict[str, Any]] = []
    for stat in ordered:
        share = round((stat.total_bytes / total_bytes) * 100.0, 2) if total_bytes else 0.0
        rows.append(
            {
                "system": stat.system,
                "frame_count": stat.frame_count,
                "total_bytes": stat.total_bytes,
                "byte_share_pct": share,
                "unique_opcodes": sorted(stat.opcodes),
                "source_locations": list(stat.source_locations),
            }
        )
    return rows


def _build_optimization_priorities(top_rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    priorities: list[dict[str, Any]] = []
    for rank, row in enumerate(top_rows, start=1):
        if not row["source_locations"] and not row["ambiguous_candidates"]:
            continue
        priorities.append(
            {
                "rank": rank,
                "opcode_hex": row["opcode_hex"],
                "direction": row["direction"],
                "display_name": row["display_name"],
                "system": row["system"],
                "byte_share_pct": row["byte_share_pct"],
                "source_locations": row["source_locations"],
                "requires_collision_review": bool(row["ambiguous_candidates"]),
                "ambiguous_candidates": row["ambiguous_candidates"],
            }
        )
    return priorities


def render_markdown_report(report: dict[str, Any]) -> str:
    summary = report["summary"]
    lines = [
        "# L108 协议带宽画像与优化优先级报告",
        "",
        f"- 目录来源 (`catalog_sources_loaded`): {', '.join(report['catalog_sources_loaded'])}",
        f"- 缺失可选来源 (`catalog_sources_missing`): {', '.join(report['catalog_sources_missing']) or '无'}",
        f"- 帧归因覆盖率: {summary['resolved_frames']}/{summary['total_frames']} ({summary['frame_coverage_pct']}%)",
        f"- 字节归因覆盖率: {summary['resolved_bytes']}/{summary['total_bytes']} ({summary['byte_coverage_pct']}%)",
        "",
        "## Top 带宽榜单",
        "",
        "| 排名 | 方向 | Opcode | 消息名 | 系统域 | 帧数 | 字节 | 占比 | 源码路径 | 同向碰撞候选 |",
        "| --- | --- | --- | --- | --- | ---: | ---: | ---: | --- | --- |",
    ]
    for idx, row in enumerate(report["top_opcodes"], start=1):
        srcs = ", ".join(row["source_locations"]) or "-"
        amb = "; ".join(f"{c['system']}::{c['name']}" for c in row["ambiguous_candidates"]) or "-"
        lines.append(
            f"| {idx} | {row['direction']} | `{row['opcode_hex']}` | {row['display_name']} "
            f"| {row['system']} | {row['frame_count']} | {row['total_bytes']} "
            f"| {row['byte_share_pct']}% | {srcs} | {amb} |"
        )
    lines.extend(_render_system_section(report["system_aggregation"]))
    return "\n".join(lines) + "\n"


def _render_system_section(systems: list[dict[str, Any]]) -> list[str]:
    lines = [
        "",
        "## 系统域聚合",
        "",
        "| 系统域 | 帧数 | 字节 | 占比 | 源码路径 |",
        "| --- | ---: | ---: | ---: | --- |",
    ]
    for row in systems:
        srcs = ", ".join(row["source_locations"]) or "-"
        lines.append(
            f"| {row['system']} | {row['frame_count']} | {row['total_bytes']} "
            f"| {row['byte_share_pct']}% | {srcs} |"
        )
    return lines


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L108 multi-source direction-aware traffic profiler")
    parser.add_argument("--input", required=True, help="Input JSON or JSONL frame capture path")
    parser.add_argument("--resources-dir", default=None, help="Override server-source/src/main/resources path")
    parser.add_argument("--default-direction", default="S2C", help="Default direction when frame omits it")
    parser.add_argument("--top-n", type=int, default=20, help="Number of top opcodes to report")
    parser.add_argument("--json-out", default=None, help="Optional path to write JSON report")
    parser.add_argument("--md-out", default=None, help="Optional path to write Markdown report")
    args = parser.parse_args(argv)

    catalog = OpcodeCatalog(resources_dir=args.resources_dir)
    frames = load_frames(args.input, default_direction=normalize_direction(args.default_direction))
    report = profile_frames(frames, catalog=catalog, top_n=args.top_n)
    md_text = render_markdown_report(report)

    if args.json_out:
        Path(args.json_out).write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    if args.md_out:
        Path(args.md_out).write_text(md_text, encoding="utf-8")
    if not args.json_out and not args.md_out:
        print(md_text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
