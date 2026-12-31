# 【模块职责】加载 opcodes.csv 并构建方向与端口感知的 Opcode 消歧索引，完整保留 18 组碰撞映射。
# 【上游入口与下游输出】读取 server-source/src/main/resources/opcodes.csv，为容器解包器与红蓝 Diff 报告器提供精确名称解析。
# 【线程模型与不变量】加载后只读不可变；主键为 (direction, opcode_id) 且以元组保留同方向全部候选，严禁字典覆盖丢项。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改解析或碰撞规则后运行 python3 -m unittest discover -s tools/wire_dissector -p "l107_test_dissector.py" -v。

from __future__ import annotations

import csv
from dataclasses import dataclass
from pathlib import Path

VALID_DIRECTIONS = frozenset({"C2S", "S2C"})

BUILTIN_PROTOCOL_LABELS: dict[int, str] = {
    0x0237: "Protocol::Heartbeat(0x73DE/0x0237)",
    0x6C70: "EventConfig::CompressedSetEventInfos",
    0x8F12: "EventConfig::CompressedPeriodEventInfos",
    0xD085: "EventConfig::CompressedEventNoticeInfos",
    0x7EAE: "EventConfig::CompressedSetPopStageInfos",
}

DEFAULT_OPCODES_CSV = (
    Path(__file__).resolve().parents[2]
    / "server-source"
    / "src"
    / "main"
    / "resources"
    / "opcodes.csv"
)


@dataclass(frozen=True)
class OpcodeEntry:
    opcode_id: int
    name: str
    direction: str
    status: str
    note: str


@dataclass(frozen=True)
class CollisionGroup:
    opcode_id: int
    kind: str
    entries: tuple[OpcodeEntry, ...]


@dataclass(frozen=True)
class OpcodeResolution:
    opcode_id: int
    direction: str
    port: int | None
    primary_name: str
    candidates: tuple[OpcodeEntry, ...]
    ambiguous: bool
    collision_kind: str
    annotation: str

    def display_label(self) -> str:
        hex_id = f"0x{self.opcode_id:04X}"
        base = f"{self.direction}:{hex_id} {self.primary_name}"
        if self.annotation:
            return f"{base} [{self.annotation}]"
        return base


def normalize_direction(direction: str) -> str:
    norm = direction.strip().upper()
    if norm not in VALID_DIRECTIONS:
        raise ValueError(f"Unsupported direction {direction!r}; expected C2S or S2C")
    return norm


def _parse_csv_row(line_no: int, raw_line: str) -> OpcodeEntry:
    parts = next(csv.reader([raw_line]))
    if len(parts) < 4:
        raise ValueError(f"opcodes.csv line {line_no} has fewer than 4 columns")
    opcode_id = int(parts[0].strip(), 16)
    if not 0 <= opcode_id <= 0xFFFF:
        raise ValueError(f"opcodes.csv line {line_no} opcode out of u16 range: {opcode_id}")
    name = parts[1].strip()
    direction = normalize_direction(parts[2])
    status = parts[3].strip()
    note = parts[4].strip() if len(parts) > 4 else ""
    return OpcodeEntry(opcode_id, name, direction, status, note)


def _format_port_tag(port: int | None) -> str:
    return f"port={port}" if port is not None else "port=unspecified"


def _select_by_hint(
    candidates: tuple[OpcodeEntry, ...],
    context_hint: str | None,
) -> OpcodeEntry | None:
    if not context_hint:
        return None
    needle = context_hint.strip().lower()
    matched = [entry for entry in candidates if needle in entry.name.lower()]
    return matched[0] if len(matched) == 1 else None


class OpcodeRegistry:
    """Direction-aware opcode table preserving all cross-direction and same-direction collisions."""

    def __init__(self, entries: tuple[OpcodeEntry, ...]) -> None:
        self._entries = entries
        by_dir_op: dict[tuple[str, int], list[OpcodeEntry]] = {}
        by_op: dict[int, list[OpcodeEntry]] = {}
        for entry in entries:
            by_dir_op.setdefault((entry.direction, entry.opcode_id), []).append(entry)
            by_op.setdefault(entry.opcode_id, []).append(entry)
        self._by_dir_op: dict[tuple[str, int], tuple[OpcodeEntry, ...]] = {
            key: tuple(val) for key, val in by_dir_op.items()
        }
        self._by_op: dict[int, tuple[OpcodeEntry, ...]] = {
            key: tuple(val) for key, val in by_op.items()
        }

    @classmethod
    def from_csv(cls, csv_path: Path | str = DEFAULT_OPCODES_CSV) -> OpcodeRegistry:
        path = Path(csv_path)
        entries: list[OpcodeEntry] = []
        with path.open("r", encoding="utf-8", newline="") as handle:
            for line_no, raw in enumerate(handle, start=1):
                stripped = raw.strip()
                if not stripped or stripped.startswith("#"):
                    continue
                entries.append(_parse_csv_row(line_no, stripped))
        return cls(tuple(entries))

    @property
    def total_rows(self) -> int:
        return len(self._entries)

    @property
    def unique_opcode_count(self) -> int:
        return len(self._by_op)

    def contains_opcode(self, opcode_id: int) -> bool:
        return opcode_id in self._by_op

    def lookup_exact(self, direction: str, opcode_id: int) -> tuple[OpcodeEntry, ...]:
        norm_dir = normalize_direction(direction)
        return self._by_dir_op.get((norm_dir, opcode_id), ())

    def collision_groups(self) -> tuple[CollisionGroup, ...]:
        groups: list[CollisionGroup] = []
        for opcode_id in sorted(self._by_op):
            items = self._by_op[opcode_id]
            if len(items) < 2:
                continue
            directions = {item.direction for item in items}
            kind = "cross_direction" if len(directions) > 1 else "same_direction"
            groups.append(CollisionGroup(opcode_id=opcode_id, kind=kind, entries=items))
        return tuple(groups)

    def resolve(
        self,
        direction: str,
        opcode_id: int,
        port: int | None = None,
        context_hint: str | None = None,
    ) -> OpcodeResolution:
        norm_dir = normalize_direction(direction)
        candidates = self._by_dir_op.get((norm_dir, opcode_id), ())
        if not candidates:
            return self._resolve_missing(norm_dir, opcode_id, port)
        if len(candidates) == 1:
            return self._resolve_single(norm_dir, opcode_id, port, candidates)
        return self._resolve_same_dir_collision(
            norm_dir, opcode_id, port, candidates, context_hint
        )

    def _resolve_missing(
        self, direction: str, opcode_id: int, port: int | None
    ) -> OpcodeResolution:
        other_dir = "S2C" if direction == "C2S" else "C2S"
        other_entries = self._by_dir_op.get((other_dir, opcode_id), ())
        builtin = BUILTIN_PROTOCOL_LABELS.get(opcode_id)
        if builtin:
            return OpcodeResolution(
                opcode_id, direction, port, builtin, (), False, "builtin", "protocol-builtin"
            )
        note = _format_port_tag(port)
        if other_entries:
            names = ", ".join(entry.name for entry in other_entries)
            note = f"{note}; opposite({other_dir})={names}"
        return OpcodeResolution(
            opcode_id,
            direction,
            port,
            f"UNKNOWN_0x{opcode_id:04X}",
            (),
            False,
            "unknown",
            note,
        )

    def _resolve_single(
        self,
        direction: str,
        opcode_id: int,
        port: int | None,
        candidates: tuple[OpcodeEntry, ...],
    ) -> OpcodeResolution:
        all_for_id = self._by_op.get(opcode_id, ())
        if len(all_for_id) > 1:
            other_dir = "S2C" if direction == "C2S" else "C2S"
            return OpcodeResolution(
                opcode_id,
                direction,
                port,
                candidates[0].name,
                candidates,
                False,
                "cross_direction_resolved",
                f"disambiguated({direction} vs {other_dir})",
            )
        return OpcodeResolution(
            opcode_id, direction, port, candidates[0].name, candidates, False, "unique", ""
        )

    def _resolve_same_dir_collision(
        self,
        direction: str,
        opcode_id: int,
        port: int | None,
        candidates: tuple[OpcodeEntry, ...],
        context_hint: str | None,
    ) -> OpcodeResolution:
        names = " | ".join(entry.name for entry in candidates)
        port_tag = _format_port_tag(port)
        hinted = _select_by_hint(candidates, context_hint)
        if hinted is not None:
            note = f"{port_tag}; hint={context_hint}; candidates={names}"
            return OpcodeResolution(
                opcode_id,
                direction,
                port,
                hinted.name,
                candidates,
                False,
                "same_direction_hinted",
                note,
            )
        note = f"{port_tag}; same-dir-collision({len(candidates)}): {names}"
        return OpcodeResolution(
            opcode_id,
            direction,
            port,
            candidates[0].name,
            candidates,
            True,
            "same_direction_ambiguous",
            note,
        )
