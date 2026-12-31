# 【模块职责】只读加载五源协议目录，提供 (direction, opcode) 复合索引、碰撞候选保留与热点源码路径映射。
# 【上游入口与下游输出】由 l108_traffic_profiler 及离线审计脚本调用，输出结构化 OpcodeEntry 与目录元数据。
# 【线程模型与不变量】构建后目录完全只读不可变，严禁写盘修改任何存量资源或 Java 源码；同向碰撞绝不静默丢弃。
# 【安全修改指南】调整优先级或源码映射后运行 python3 -m unittest discover -s tools -p "test_l108_*.py" -v。

from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Iterable

SOURCE_OPCODES_CSV = "opcodes.csv"
SOURCE_FRAME_SCHEDULE = "server_frame_schedule.tsv"
SOURCE_P12_S2C = "p12_s2c_catalog.tsv"
SOURCE_P12_WIRE = "p12_wire_schemas.tsv"
SOURCE_BUILTIN_HOT = "builtin_hardcoded_hot_opcodes"

VILLAGE_STREAM_SRC = "server-source/src/main/java/org/jfzr/net/aoi/VillagePositionStream.java"
MONSTER_OUTBOX_SRC = "server-source/src/main/java/org/jfzr/combat/ai/MonsterAiOutbox.java"
FRAME_CODEC_SRC = "server-source/src/main/java/org/jfzr/protocol/FrameCodec.java"
ROLE_PARTIAL_SRC = "server-source/src/main/java/org/jfzr/protocol/RolePartialNativeCodec.java"
EVENT_CONFIG_SRC = "server-source/src/main/java/org/jfzr/protocol/EventConfigurationCodec.java"

BUILTIN_HOT_OPCODES: tuple[tuple[int, tuple[str, ...], str, str, tuple[str, ...]], ...] = (
    (0x0F20, ("S2C",), "StageSystem", "OP_POSITION_BATCH", (VILLAGE_STREAM_SRC,)),
    (0xA8B2, ("S2C", "C2S"), "ActionSystem", "OP_POSITION_SYNC", (VILLAGE_STREAM_SRC,)),
    (0x66DC, ("S2C", "C2S"), "ActionSystem", "OP_ACTION_SYNC", (VILLAGE_STREAM_SRC, MONSTER_OUTBOX_SRC)),
    (0x1379, ("S2C", "C2S"), "ActionSystem", "OP_DIRECTION_SYNC", (VILLAGE_STREAM_SRC,)),
    (0x0237, ("S2C", "C2S"), "TransportSystem", "OP_HEARTBEAT", (FRAME_CODEC_SRC,)),
)

HOT_OPCODE_SOURCE_MAP: dict[int, tuple[str, ...]] = {
    0x0F20: (VILLAGE_STREAM_SRC,),
    0xA8B2: (VILLAGE_STREAM_SRC,),
    0x1379: (VILLAGE_STREAM_SRC,),
    0x66DC: (VILLAGE_STREAM_SRC, MONSTER_OUTBOX_SRC),
    0x0237: (FRAME_CODEC_SRC,),
    0x6C70: (EVENT_CONFIG_SRC,),
    0xFF7A: (EVENT_CONFIG_SRC,),
    0x8F12: (EVENT_CONFIG_SRC,),
    0x5BC5: (EVENT_CONFIG_SRC,),
    0xD085: (EVENT_CONFIG_SRC,),
    0xF6BC: (EVENT_CONFIG_SRC,),
    0x7EAE: (EVENT_CONFIG_SRC,),
}

PARTIAL_LIST_PREFIXES: tuple[str, ...] = (
    "PartialList",
    "BeginPartialList",
    "EndPartialList",
    "PartialLimited",
)

DIRECTION_ALIASES: dict[str, str] = {
    "S2C": "S2C",
    "FROMSERVER": "S2C",
    "SERVER_TO_CLIENT": "S2C",
    "C2S": "C2S",
    "TOSERVER": "C2S",
    "CLIENT_TO_SERVER": "C2S",
}


@dataclass(frozen=True)
class OpcodeCandidate:
    opcode: int
    direction: str
    system: str
    name: str
    full_name: str
    source: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "opcode": self.opcode,
            "opcode_hex": format_opcode(self.opcode),
            "direction": self.direction,
            "system": self.system,
            "name": self.name,
            "full_name": self.full_name,
            "source": self.source,
        }


@dataclass(frozen=True)
class OpcodeEntry:
    opcode: int
    direction: str
    system: str
    name: str
    full_name: str
    source: str
    aliases: tuple[str, ...] = ()
    source_locations: tuple[str, ...] = ()
    ambiguous_candidates: tuple[OpcodeCandidate, ...] = ()
    resolved_via: str = "direction_index"

    def display_name(self) -> str:
        base = f"{self.system}::{self.name}"
        if not self.aliases:
            return base
        return f"{base} ({', '.join(self.aliases)})"

    def to_dict(self) -> dict[str, Any]:
        return {
            "opcode": self.opcode,
            "opcode_hex": format_opcode(self.opcode),
            "direction": self.direction,
            "system": self.system,
            "name": self.name,
            "full_name": self.full_name,
            "source": self.source,
            "aliases": list(self.aliases),
            "source_locations": list(self.source_locations),
            "ambiguous_candidates": [c.to_dict() for c in self.ambiguous_candidates],
            "resolved_via": self.resolved_via,
        }


@dataclass
class _EntryBucket:
    candidates: list[OpcodeCandidate] = field(default_factory=list)
    aliases: list[str] = field(default_factory=list)
    extra_sources: list[str] = field(default_factory=list)


def format_opcode(opcode: int) -> str:
    return f"0x{opcode & 0xFFFF:04X}"


def parse_opcode(raw: int | str) -> int:
    if isinstance(raw, int):
        return raw & 0xFFFF
    text = raw.strip()
    if text.lower().startswith("0x"):
        return int(text, 16) & 0xFFFF
    return int(text, 10) & 0xFFFF


def normalize_direction(direction: str | None) -> str | None:
    if direction is None:
        return None
    cleaned = direction.strip().upper()
    if not cleaned or cleaned in ("UNKNOWN", "?"):
        return None
    return DIRECTION_ALIASES.get(cleaned)


def default_resources_dir() -> Path:
    repo_root = Path(__file__).resolve().parent.parent
    return repo_root / "server-source" / "src" / "main" / "resources"


def is_partial_list_name(name: str) -> bool:
    return any(name.startswith(prefix) for prefix in PARTIAL_LIST_PREFIXES)


def extract_system_and_name(fullname: str) -> tuple[str, str]:
    segs = fullname.strip().split("::")
    if len(segs) >= 5 and segs[0] == "Apple" and segs[1] == "Protocol":
        if segs[2] in ("FromServer", "ToServer"):
            return segs[3], "::".join(segs[4:])
    if len(segs) >= 3 and segs[0] == "Apple" and segs[1] == "Protocol":
        msg = "::".join(segs[2:])
        system = "RolePartialSystem" if is_partial_list_name(msg) else "Protocol"
        return system, msg
    if len(segs) >= 2:
        return segs[-2], segs[-1]
    return "Protocol", fullname.strip()


def normalize_system_name(system: str, msg_name: str) -> str:
    cleaned = system.strip()
    if cleaned and cleaned != "(Root)":
        return cleaned
    if is_partial_list_name(msg_name):
        return "RolePartialSystem"
    return "Protocol"


def resolve_source_locations(
    opcode: int,
    name: str,
    extra: Iterable[str] = (),
) -> tuple[str, ...]:
    ordered: list[str] = []
    for path in HOT_OPCODE_SOURCE_MAP.get(opcode, ()):
        if path not in ordered:
            ordered.append(path)
    if is_partial_list_name(name) and ROLE_PARTIAL_SRC not in ordered:
        ordered.append(ROLE_PARTIAL_SRC)
    for path in extra:
        if path and path not in ordered:
            ordered.append(path)
    return tuple(ordered)


class OpcodeCatalog:
    """Read-only multi-source opcode catalog with (direction, opcode) indexing."""

    def __init__(
        self,
        resources_dir: Path | str | None = None,
    ) -> None:
        self.resources_dir = Path(resources_dir) if resources_dir is not None else default_resources_dir()
        self.catalog_sources_loaded: list[str] = []
        self.catalog_sources_missing: list[str] = []
        self._by_dir_op: dict[tuple[str, int], OpcodeEntry] = {}
        self._by_op: dict[int, OpcodeEntry] = {}
        self._build()

    @property
    def unique_opcodes(self) -> set[int]:
        return set(self._by_op.keys())

    @property
    def directional_keys(self) -> set[tuple[str, int]]:
        return set(self._by_dir_op.keys())

    def lookup(self, opcode: int | str, direction: str | None = None) -> OpcodeEntry | None:
        op = parse_opcode(opcode)
        norm_dir = normalize_direction(direction)
        if norm_dir is not None:
            return self._by_dir_op.get((norm_dir, op))
        return self._by_op.get(op)

    def metadata(self) -> dict[str, Any]:
        return {
            "resources_dir": str(self.resources_dir),
            "catalog_sources_loaded": list(self.catalog_sources_loaded),
            "catalog_sources_missing": list(self.catalog_sources_missing),
            "unique_opcode_count": len(self._by_op),
            "directional_entry_count": len(self._by_dir_op),
        }

    def _build(self) -> None:
        buckets: dict[tuple[str, int], _EntryBucket] = {}
        self._load_opcodes_csv(buckets)
        self._load_frame_schedule(buckets)
        self._load_p12_s2c_catalog(buckets)
        self._load_p12_wire_schemas(buckets)
        self._load_builtin_hot_opcodes(buckets)
        self._finalize_indexes(buckets)

    def _add_candidate(
        self,
        buckets: dict[tuple[str, int], _EntryBucket],
        candidate: OpcodeCandidate,
    ) -> None:
        bucket = buckets.setdefault((candidate.direction, candidate.opcode), _EntryBucket())
        for existing in bucket.candidates:
            if existing.name == candidate.name:
                return
        bucket.candidates.append(candidate)

    def _load_opcodes_csv(self, buckets: dict[tuple[str, int], _EntryBucket]) -> None:
        path = self.resources_dir / SOURCE_OPCODES_CSV
        if not path.is_file():
            self.catalog_sources_missing.append(SOURCE_OPCODES_CSV)
            return
        with path.open(encoding="utf-8") as handle:
            for line in handle:
                text = line.strip()
                if not text or text.startswith("#"):
                    continue
                parts = text.split(",")
                if len(parts) < 3:
                    continue
                direction = normalize_direction(parts[2])
                if direction is None:
                    continue
                op = parse_opcode(parts[0])
                full_name = parts[1].strip()
                system, name = extract_system_and_name(full_name)
                self._add_candidate(
                    buckets,
                    OpcodeCandidate(op, direction, system, name, full_name, SOURCE_OPCODES_CSV),
                )
        self.catalog_sources_loaded.append(SOURCE_OPCODES_CSV)

    def _load_frame_schedule(self, buckets: dict[tuple[str, int], _EntryBucket]) -> None:
        path = self.resources_dir / SOURCE_FRAME_SCHEDULE
        if not path.is_file():
            self.catalog_sources_missing.append(SOURCE_FRAME_SCHEDULE)
            return
        with path.open(encoding="utf-8") as handle:
            for line in handle:
                text = line.strip()
                if not text or text.startswith("#"):
                    continue
                parts = text.split("\t")
                if len(parts) < 3:
                    continue
                op = parse_opcode(parts[1])
                full_name = parts[2].strip()
                system, name = extract_system_and_name(full_name)
                self._add_candidate(
                    buckets,
                    OpcodeCandidate(op, "S2C", system, name, full_name, SOURCE_FRAME_SCHEDULE),
                )
        self.catalog_sources_loaded.append(SOURCE_FRAME_SCHEDULE)

    def _load_p12_s2c_catalog(self, buckets: dict[tuple[str, int], _EntryBucket]) -> None:
        path = self.resources_dir / SOURCE_P12_S2C
        if not path.is_file():
            self.catalog_sources_missing.append(SOURCE_P12_S2C)
            return
        with path.open(encoding="utf-8") as handle:
            for line in handle:
                text = line.strip()
                if not text or text.startswith("#"):
                    continue
                parts = text.split("\t")
                if len(parts) < 4:
                    continue
                op = parse_opcode(parts[0])
                name = parts[3].strip()
                system = normalize_system_name(parts[2], name)
                full_name = f"Apple::Protocol::FromServer::{system}::{name}"
                self._add_candidate(
                    buckets,
                    OpcodeCandidate(op, "S2C", system, name, full_name, SOURCE_P12_S2C),
                )
        self.catalog_sources_loaded.append(SOURCE_P12_S2C)

    def _load_p12_wire_schemas(self, buckets: dict[tuple[str, int], _EntryBucket]) -> None:
        path = self.resources_dir / SOURCE_P12_WIRE
        if not path.is_file():
            self.catalog_sources_missing.append(SOURCE_P12_WIRE)
            return
        with path.open(encoding="utf-8") as handle:
            for line in handle:
                text = line.strip()
                if not text or text.startswith("#"):
                    continue
                self._ingest_wire_row(buckets, text.split("\t"))
        self.catalog_sources_loaded.append(SOURCE_P12_WIRE)

    def _ingest_wire_row(
        self,
        buckets: dict[tuple[str, int], _EntryBucket],
        parts: list[str],
    ) -> None:
        if len(parts) < 6:
            return
        c2s_op = parse_opcode(parts[0])
        s2c_op = parse_opcode(parts[1])
        raw_system = parts[3]
        c2s_msg = parts[4].strip()
        s2c_msg = parts[5].strip()
        if c2s_op > 0 and c2s_msg and c2s_msg != "NONE":
            system = normalize_system_name(raw_system, c2s_msg)
            full_name = f"Apple::Protocol::ToServer::{system}::{c2s_msg}"
            self._add_candidate(
                buckets,
                OpcodeCandidate(c2s_op, "C2S", system, c2s_msg, full_name, SOURCE_P12_WIRE),
            )
        if s2c_op > 0 and s2c_msg and s2c_msg != "NONE":
            system = normalize_system_name(raw_system, s2c_msg)
            full_name = f"Apple::Protocol::FromServer::{system}::{s2c_msg}"
            self._add_candidate(
                buckets,
                OpcodeCandidate(s2c_op, "S2C", system, s2c_msg, full_name, SOURCE_P12_WIRE),
            )

    def _load_builtin_hot_opcodes(self, buckets: dict[tuple[str, int], _EntryBucket]) -> None:
        for op, directions, system, name, src_paths in BUILTIN_HOT_OPCODES:
            for direction in directions:
                key = (direction, op)
                bucket = buckets.setdefault(key, _EntryBucket())
                bucket.extra_sources.extend(src_paths)
                if not bucket.candidates:
                    full_name = f"BuiltIn::{direction}::{system}::{name}"
                    bucket.candidates.append(
                        OpcodeCandidate(op, direction, system, name, full_name, SOURCE_BUILTIN_HOT)
                    )
                elif name not in bucket.aliases and all(c.name != name for c in bucket.candidates):
                    bucket.aliases.append(name)
        self.catalog_sources_loaded.append(SOURCE_BUILTIN_HOT)

    def _finalize_indexes(self, buckets: dict[tuple[str, int], _EntryBucket]) -> None:
        by_op_buckets: dict[int, list[OpcodeEntry]] = {}
        for (direction, op), bucket in buckets.items():
            if not bucket.candidates:
                continue
            primary = bucket.candidates[0]
            ambiguous = tuple(bucket.candidates) if len(bucket.candidates) > 1 else ()
            entry = OpcodeEntry(
                opcode=op,
                direction=direction,
                system=primary.system,
                name=primary.name,
                full_name=primary.full_name,
                source=primary.source,
                aliases=tuple(bucket.aliases),
                source_locations=resolve_source_locations(op, primary.name, bucket.extra_sources),
                ambiguous_candidates=ambiguous,
                resolved_via="direction_index",
            )
            self._by_dir_op[(direction, op)] = entry
            by_op_buckets.setdefault(op, []).append(entry)
        self._build_directionless_fallback(by_op_buckets)

    def _build_directionless_fallback(self, by_op_buckets: dict[int, list[OpcodeEntry]]) -> None:
        for op, entries in by_op_buckets.items():
            entries_sorted = sorted(entries, key=lambda e: (0 if e.direction == "S2C" else 1, e.name))
            primary = entries_sorted[0]
            all_candidates = _collect_fallback_candidates(entries_sorted)
            ambiguous = tuple(all_candidates) if len(all_candidates) > 1 else ()
            aliases = _merge_unique(e.aliases for e in entries_sorted)
            sources = _merge_unique(e.source_locations for e in entries_sorted)
            self._by_op[op] = OpcodeEntry(
                opcode=op,
                direction=primary.direction if len(entries_sorted) == 1 else "AMBIGUOUS",
                system=primary.system,
                name=primary.name,
                full_name=primary.full_name,
                source=primary.source,
                aliases=aliases,
                source_locations=sources,
                ambiguous_candidates=ambiguous,
                resolved_via="directionless_fallback",
            )


def _collect_fallback_candidates(entries: list[OpcodeEntry]) -> list[OpcodeCandidate]:
    collected: list[OpcodeCandidate] = []
    seen: set[tuple[str, str]] = set()
    for entry in entries:
        items = entry.ambiguous_candidates or (
            OpcodeCandidate(entry.opcode, entry.direction, entry.system, entry.name, entry.full_name, entry.source),
        )
        for cand in items:
            marker = (cand.direction, cand.name)
            if marker not in seen:
                seen.add(marker)
                collected.append(cand)
    return collected


def _merge_unique(groups: Iterable[tuple[str, ...]]) -> tuple[str, ...]:
    merged: list[str] = []
    for group in groups:
        for item in group:
            if item not in merged:
                merged.append(item)
    return tuple(merged)
