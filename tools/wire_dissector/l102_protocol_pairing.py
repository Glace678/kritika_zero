# 【模块职责】提供方向感知 Opcode 目录索引、三层静态 C2S→S2C 配对表与会话级 FIFO RTT 配对器。
# 【上游入口与下游输出】只读加载 opcodes.csv 与 p12_wire_schemas.tsv，为离线流量时间线与 CLI 输出标注帧。
# 【线程模型与不变量】目录与配对表构建后不可变；SessionFifoPairer 单线程按时间序列消费，单会话队列受深度与超时双界约束。
# 【安全修改指南】仅改动 tools/wire_dissector/l102_protocol_pairing.py，改后运行 test_l102_protocol_pairing.py 全量验证。

"""方向感知 Opcode 索引与三层 C2S→S2C 会话 FIFO 配对器。"""

from __future__ import annotations

import argparse
from collections import deque
from contextlib import ExitStack
from dataclasses import asdict, dataclass, field
import json
from pathlib import Path
import sys
from typing import Iterable, Iterator

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_OPCODES_CSV = REPO_ROOT / "server-source/src/main/resources/opcodes.csv"
DEFAULT_P12_TSV = REPO_ROOT / "server-source/src/main/resources/p12_wire_schemas.tsv"
DEFAULT_TIMEOUT_MS = 30_000
DEFAULT_MAX_PENDING = 1024
_DIR_MAP = {"C2S": "C2S", "TOSERVER": "C2S", "S2C": "S2C", "FROMSERVER": "S2C"}

# 第 2 层核心会话显式映射（均已核对 GatewayHandler / GatewayBusinessRequests / SessionGatewayRouter 源码）
CORE_SESSION_MAPPINGS: dict[int, tuple[tuple[int, ...], str, str, str]] = {
    0x712B: ((0x57B6,), "reply", "SessionSystem", "LogOn"),
    0xF707: ((0x7E0B,), "reply", "SessionSystem", "RequestChannelList"),
    0x1299: ((0xBF8A, 0x706C), "reply", "SessionSystem", "RequestSwitchChannel"),
    0xB685: ((0xBF8A,), "reply", "SessionSystem", "SwitchChannel"),
    0x80EA: ((0x0867,), "reply", "SessionSystem", "GetAccountOption"),
    0x7D77: ((0xEF48,), "reply", "CashShopSystem", "_RequestCashInfo"),
    0x7B9C: ((0xD925,), "reply", "SessionSystem", "LogOff"),
    0xD102: ((0x2556,), "reply", "SessionSystem", "DeselectPlayer"),
    0xAA5B: ((0xEB45,), "reply", "SessionSystem", "RequestServerTime"),
    0xBEDB: ((0xEF98,), "reply", "SessionSystem", "RequestSecondPasswordState"),
    0xE3BC: ((0xDC0F,), "reply", "SessionSystem", "ListPlayers"),
    0xE349: ((), "one_way", "SessionSystem", "ShutDown"),
    0xF969: ((), "one_way", "SessionSystem", "UpdateAccountOption"),
    0x97DB: ((), "one_way", "SessionSystem", "UpdateInputCommandReset"),
    0x0A45: ((), "one_way", "SessionSystem", "Alive"),
}


def normalize_direction(direction: str) -> str:
    key = direction.strip().upper()
    if key not in _DIR_MAP:
        raise ValueError(f"不支持的方向标识: {direction!r}")
    return _DIR_MAP[key]


def parse_opcode(value: int | str) -> int:
    opcode = int(value, 0) if isinstance(value, str) else int(value)
    if opcode < 0 or opcode > 0xFFFF:
        raise ValueError(f"Opcode 超出 16-bit 范围: {value!r}")
    return opcode


def split_protocol_name(full_name: str) -> tuple[str, str]:
    parts = full_name.split("::")
    return (parts[-2], parts[-1]) if len(parts) >= 2 else ("(Root)", parts[0])


@dataclass(frozen=True)
class OpcodeEntry:
    opcode: int
    direction: str
    primary_name: str
    aliases: tuple[str, ...]
    system: str
    short_name: str
    systems: tuple[str, ...]
    status: str

    def matches(self, *, name_query: str | None = None, system_query: str | None = None) -> bool:
        if system_query is not None:
            target_sys = system_query.strip().lower()
            if not any(sys_name.lower() == target_sys for sys_name in self.systems):
                return False
        if name_query is not None:
            target = name_query.strip().lower()
            return any(
                alias.lower() == target or split_protocol_name(alias)[1].lower() == target
                for alias in self.aliases
            )
        return True


class OpcodeCatalog:
    """只读方向感知 Opcode 目录索引。"""

    def __init__(self, entries: dict[tuple[int, str], OpcodeEntry]) -> None:
        self._entries = dict(entries)
        self._by_opcode: dict[int, list[OpcodeEntry]] = {}
        self._s2c_by_sys_msg: dict[tuple[str, str], list[OpcodeEntry]] = {}
        for entry in self._entries.values():
            self._by_opcode.setdefault(entry.opcode, []).append(entry)
            if entry.direction == "S2C":
                for alias in entry.aliases:
                    self._s2c_by_sys_msg.setdefault(split_protocol_name(alias), []).append(entry)

    @classmethod
    def from_csv(cls, csv_path: Path = DEFAULT_OPCODES_CSV) -> "OpcodeCatalog":
        grouped: dict[tuple[int, str], list[tuple[str, str]]] = {}
        with csv_path.open("r", encoding="utf-8") as handle:
            for raw_line in handle:
                line = raw_line.strip()
                if not line or line.startswith("#"):
                    continue
                fields = [part.strip() for part in line.split(",", 4)]
                if len(fields) >= 3 and fields[0] and fields[0].upper() != "TBD":
                    key = (parse_opcode(fields[0]), normalize_direction(fields[2]))
                    grouped.setdefault(key, []).append((fields[1], fields[3] if len(fields) > 3 else ""))
        entries: dict[tuple[int, str], OpcodeEntry] = {}
        for (opcode, direction), rows in grouped.items():
            aliases = tuple(dict.fromkeys(name for name, _ in rows))
            system, short_name = split_protocol_name(aliases[0])
            systems = tuple(dict.fromkeys(split_protocol_name(alias)[0] for alias in aliases))
            entries[(opcode, direction)] = OpcodeEntry(
                opcode, direction, aliases[0], aliases, system, short_name, systems, rows[0][1],
            )
        return cls(entries)

    @classmethod
    def load_csv(cls, path: Path | str | None = None) -> "OpcodeCatalog":
        csv_path = Path(path) if path is not None else DEFAULT_OPCODES_CSV
        return cls.from_csv(csv_path)

    def lookup(self, opcode: int | str, direction: str) -> OpcodeEntry | None:
        return self._entries.get((parse_opcode(opcode), normalize_direction(direction)))

    def lookup_safe(self, opcode: int | str, direction: str | None) -> OpcodeEntry | None:
        op_int = parse_opcode(opcode)
        if direction is not None:
            key = direction.strip().upper()
            if key in _DIR_MAP:
                return self._entries.get((op_int, _DIR_MAP[key]))
        items = self._by_opcode.get(op_int)
        if items and len(items) == 1:
            return items[0]
        return None

    def contains(self, opcode: int, direction: str | None = None) -> bool:
        if direction is None:
            return opcode in self._by_opcode
        key = direction.strip().upper()
        if key in _DIR_MAP:
            return (opcode, _DIR_MAP[key]) in self._entries
        return opcode in self._by_opcode

    def lookup_s2c_by_name(self, system: str, short_name: str) -> list[OpcodeEntry]:
        return list(self._s2c_by_sys_msg.get((system, short_name), ()))

    def iter_direction(self, direction: str) -> Iterator[OpcodeEntry]:
        norm = normalize_direction(direction)
        return (entry for entry in self._entries.values() if entry.direction == norm)

    def find(
        self,
        *,
        name_query: str | None = None,
        system_query: str | None = None,
        direction: str | None = None,
    ) -> list[OpcodeEntry]:
        norm_dir = normalize_direction(direction) if direction is not None else None
        return [
            entry for entry in self._entries.values()
            if (norm_dir is None or entry.direction == norm_dir)
            and entry.matches(name_query=name_query, system_query=system_query)
        ]

    def cross_direction_collisions(self) -> dict[int, tuple[OpcodeEntry, OpcodeEntry]]:
        result: dict[int, tuple[OpcodeEntry, OpcodeEntry]] = {}
        for opcode, items in self._by_opcode.items():
            c2s = next((item for item in items if item.direction == "C2S"), None)
            s2c = next((item for item in items if item.direction == "S2C"), None)
            if c2s is not None and s2c is not None:
                result[opcode] = (c2s, s2c)
        return result

    def same_direction_collisions(self) -> dict[tuple[int, str], OpcodeEntry]:
        return {key: entry for key, entry in self._entries.items() if len(entry.aliases) > 1}


@dataclass(frozen=True)
class PairingRule:
    c2s_opcode: int
    s2c_opcodes: tuple[int, ...]
    layer: int
    route_mode: str
    system: str
    c2s_name: str
    is_stateful_ack: bool = False


def _deterministic_s2c_candidates(msg_name: str) -> list[str]:
    candidates = [msg_name, f"{msg_name}Result", f"Response{msg_name}", f"Answer{msg_name}", f"On{msg_name}"]
    if msg_name.startswith("Request"):
        stem = msg_name[len("Request") :]
        candidates.extend([
            stem, f"{stem}Result", f"Response{stem}", f"Answer{stem}", f"On{stem}", f"Reply{stem}", f"Set{stem}",
        ])
    elif msg_name.startswith("_Request"):
        stem = msg_name[len("_Request") :]
        candidates.extend([f"Request{stem}", stem, f"{stem}Result"])
    elif msg_name.startswith("Get"):
        stem = msg_name[len("Get") :]
        candidates.extend([stem, f"{stem}Result", f"Set{stem}", f"Response{stem}"])
    return candidates


class PairingTable:
    """三层 C2S→S2C 静态配对表（L1: P12 TSV > L2: 核心会话显式 > L3: 同系统域命名推导）。"""

    def __init__(self, rules: dict[int, PairingRule], p12_reply_count: int, p12_ack_count: int) -> None:
        self._rules = dict(rules)
        self.p12_reply_count = p12_reply_count
        self.p12_ack_count = p12_ack_count
        self._s2c_reverse: dict[int, list[PairingRule]] = {}
        for rule in self._rules.values():
            for s2c_op in rule.s2c_opcodes:
                self._s2c_reverse.setdefault(s2c_op, []).append(rule)

    @classmethod
    def build(cls, catalog: OpcodeCatalog, p12_tsv_path: Path = DEFAULT_P12_TSV) -> "PairingTable":
        rules: dict[int, PairingRule] = {}
        ack_ops: set[int] = set()
        reply_count, ack_count = cls._load_layer1(p12_tsv_path, rules, ack_ops)
        cls._load_layer2(rules)
        cls._load_layer3(catalog, rules, ack_ops)
        return cls(rules, reply_count, ack_count)

    @staticmethod
    def _parse_p12_row(raw_line: str) -> PairingRule | None:
        line = raw_line.strip()
        if not line or line.startswith("#"):
            return None
        cols = line.split("\t")
        c2s_op, s2c_op, system, c2s_msg, mode = int(cols[0]), int(cols[1]), cols[3], cols[4], cols[6]
        if mode == "reply" and s2c_op > 0:
            return PairingRule(c2s_op, (s2c_op,), 1, "reply", system, c2s_msg)
        if mode == "stateful_ack":
            return PairingRule(c2s_op, (), 1, "stateful_ack", system, c2s_msg, is_stateful_ack=True)
        return None

    @staticmethod
    def _load_layer1(
        p12_tsv_path: Path, rules: dict[int, PairingRule], ack_ops: set[int],
    ) -> tuple[int, int]:
        reply_count = ack_count = 0
        with p12_tsv_path.open("r", encoding="utf-8") as handle:
            for raw_line in handle:
                rule = PairingTable._parse_p12_row(raw_line)
                if rule is None:
                    continue
                rules[rule.c2s_opcode] = rule
                if rule.route_mode == "reply":
                    reply_count += 1
                else:
                    ack_count += 1
                    ack_ops.add(rule.c2s_opcode)
        return reply_count, ack_count

    @staticmethod
    def _load_layer2(rules: dict[int, PairingRule]) -> None:
        for c2s_op, (s2c_ops, mode, system, c2s_name) in CORE_SESSION_MAPPINGS.items():
            if c2s_op not in rules or not rules[c2s_op].s2c_opcodes:
                rules[c2s_op] = PairingRule(c2s_op, s2c_ops, 2, mode, system, c2s_name)

    @staticmethod
    def _load_layer3(catalog: OpcodeCatalog, rules: dict[int, PairingRule], ack_ops: set[int]) -> None:
        for entry in catalog.iter_direction("C2S"):
            existing = rules.get(entry.opcode)
            if existing is not None and (existing.s2c_opcodes or existing.route_mode == "one_way"):
                continue
            derived = PairingTable._derive_for_entry(catalog, entry, entry.opcode in ack_ops)
            if derived is not None:
                rules[entry.opcode] = derived

    @staticmethod
    def _derive_for_entry(
        catalog: OpcodeCatalog, entry: OpcodeEntry, is_stateful_ack: bool,
    ) -> PairingRule | None:
        for alias in entry.aliases:
            system, msg_name = split_protocol_name(alias)
            for candidate in _deterministic_s2c_candidates(msg_name):
                hits = catalog.lookup_s2c_by_name(system, candidate)
                if hits:
                    return PairingRule(
                        entry.opcode, (hits[0].opcode,), 3, "derived", system, msg_name,
                        is_stateful_ack=is_stateful_ack,
                    )
        return None

    def rule_for_c2s(self, c2s_opcode: int) -> PairingRule | None:
        return self._rules.get(c2s_opcode)

    def c2s_rules_for_s2c(self, s2c_opcode: int) -> list[PairingRule]:
        return list(self._s2c_reverse.get(s2c_opcode, ()))

    def contains(self, opcode: int, direction: str | None = None) -> bool:
        if direction is None:
            return opcode in self._rules or opcode in self._s2c_reverse
        key = direction.strip().upper()
        norm = _DIR_MAP.get(key)
        if norm == "C2S":
            return opcode in self._rules
        if norm == "S2C":
            return opcode in self._s2c_reverse
        return opcode in self._rules or opcode in self._s2c_reverse

    def fallback_info(self, opcode: int, direction: str) -> tuple[str, str] | None:
        key = direction.strip().upper()
        norm = _DIR_MAP.get(key)
        if norm == "C2S":
            rule = self._rules.get(opcode)
            if rule is not None and rule.system:
                return rule.system, f"{rule.system}::{rule.c2s_name}"
        elif norm == "S2C":
            rules = self._s2c_reverse.get(opcode)
            if rules and rules[0].system:
                return rules[0].system, f"{rules[0].system}::{rules[0].c2s_name}"
        return None

    def coverage_stats(self, catalog: OpcodeCatalog) -> dict[str, int | float]:
        c2s_ops = {entry.opcode for entry in catalog.iter_direction("C2S")}
        matched = [self._rules[op] for op in c2s_ops if op in self._rules]
        by_layer = {k: sum(1 for r in matched if r.s2c_opcodes and r.layer == k) for k in (1, 2, 3)}
        paired, total = sum(by_layer.values()), len(c2s_ops)
        return {
            "total_c2s": total,
            "paired_c2s": paired,
            "coverage_ratio": paired / total if total else 0.0,
            "layer1_reply_in_catalog": by_layer[1],
            "layer2_core_in_catalog": by_layer[2],
            "layer3_derived_in_catalog": by_layer[3],
            "p12_reply_total": self.p12_reply_count,
            "p12_stateful_ack_total": self.p12_ack_count,
            "stateful_ack_unpaired_in_catalog": sum(
                1 for r in matched if not r.s2c_opcodes and r.route_mode == "stateful_ack"
            ),
            "one_way_in_catalog": sum(1 for r in matched if not r.s2c_opcodes and r.route_mode == "one_way"),
        }


@dataclass
class PendingRequest:
    seq: int
    ts_ms: int
    c2s_opcode: int
    c2s_name: str
    s2c_opcodes: tuple[int, ...]
    consumed: bool = False


@dataclass
class _SessionState:
    by_s2c: dict[int, deque[PendingRequest]] = field(default_factory=dict)
    chronological: deque[PendingRequest] = field(default_factory=deque)
    active_count: int = 0


@dataclass(frozen=True)
class AnnotatedFrame:
    session_id: str
    seq: int
    ts_ms: int
    opcode: int
    direction: str
    opcode_name: str
    aliases: tuple[str, ...]
    system: str
    pairing_layer: int | None
    route_mode: str | None
    rtt_ms: int | None
    paired_c2s_seq: int | None
    paired_c2s_opcode: int | None
    paired_c2s_name: str | None

    def to_dict(self) -> dict[str, object]:
        data = asdict(self)
        data["opcode"] = f"0x{self.opcode:04X}"
        data["aliases"] = list(self.aliases)
        paired = self.paired_c2s_opcode
        data["paired_c2s_opcode"] = f"0x{paired:04X}" if paired is not None else None
        return data


class SessionFifoPairer:
    """按 session_id 隔离的 FIFO 消歧与超时回收配对器。"""

    def __init__(
        self, catalog: OpcodeCatalog, pairing_table: PairingTable, *,
        timeout_ms: int = DEFAULT_TIMEOUT_MS, max_pending_per_session: int = DEFAULT_MAX_PENDING,
    ) -> None:
        if timeout_ms < 0 or max_pending_per_session <= 0:
            raise ValueError("timeout_ms 需非负且 max_pending_per_session 需大于 0")
        self.catalog, self.pairing_table = catalog, pairing_table
        self.timeout_ms, self.max_pending_per_session = timeout_ms, max_pending_per_session
        self._sessions: dict[str, _SessionState] = {}
        self.expired_count = self.evicted_count = 0

    def process_frame(
        self, session_id: str, seq: int, ts_ms: int, opcode: int | str, direction: str,
    ) -> AnnotatedFrame:
        op_int, norm_dir = parse_opcode(opcode), normalize_direction(direction)
        entry = self.catalog.lookup(op_int, norm_dir)
        name = entry.primary_name if entry is not None else f"UNKNOWN_0x{op_int:04X}"
        aliases = entry.aliases if entry is not None else ()
        system = entry.system if entry is not None else "Unknown"
        matched = None if norm_dir == "C2S" else self._pop_matching_request(session_id, op_int, ts_ms)
        if norm_dir == "C2S":
            rule = self._enqueue_c2s(session_id, seq, ts_ms, op_int, name)
            default_mode = None
        else:
            rule = self.pairing_table.rule_for_c2s(matched.c2s_opcode) if matched is not None else None
            default_mode = "server_push"
        return AnnotatedFrame(
            session_id, seq, ts_ms, op_int, norm_dir, name, aliases, system,
            rule.layer if rule is not None else None,
            rule.route_mode if rule is not None else default_mode,
            (ts_ms - matched.ts_ms) if matched is not None else None,
            matched.seq if matched is not None else None,
            matched.c2s_opcode if matched is not None else None,
            matched.c2s_name if matched is not None else None,
        )

    def _enqueue_c2s(
        self, session_id: str, seq: int, ts_ms: int, opcode: int, opcode_name: str,
    ) -> PairingRule | None:
        rule = self.pairing_table.rule_for_c2s(opcode)
        if rule is None or not rule.s2c_opcodes:
            return rule
        state = self._sessions.setdefault(session_id, _SessionState())
        self._expire_session_head(state, ts_ms)
        self._enforce_capacity(state)
        pending = PendingRequest(seq, ts_ms, opcode, opcode_name, rule.s2c_opcodes)
        state.chronological.append(pending)
        for s2c_op in rule.s2c_opcodes:
            state.by_s2c.setdefault(s2c_op, deque()).append(pending)
        state.active_count += 1
        return rule

    def _consume(self, state: _SessionState, req: PendingRequest) -> None:
        req.consumed = True
        state.active_count -= 1

    def _pop_matching_request(self, session_id: str, s2c_opcode: int, ts_ms: int) -> PendingRequest | None:
        state = self._sessions.get(session_id)
        queue = state.by_s2c.get(s2c_opcode) if state is not None else None
        if state is None or not queue:
            return None
        while queue:
            head = queue[0]
            if head.consumed:
                queue.popleft()
                continue
            delta = ts_ms - head.ts_ms
            if delta > self.timeout_ms:
                queue.popleft()
                self._consume(state, head)
                self.expired_count += 1
                continue
            queue.popleft()
            self._consume(state, head)
            return head
        return None

    def _expire_session_head(self, state: _SessionState, now_ms: int) -> None:
        while state.chronological:
            head = state.chronological[0]
            if head.consumed:
                state.chronological.popleft()
                continue
            if now_ms - head.ts_ms <= self.timeout_ms:
                break
            state.chronological.popleft()
            self._consume(state, head)
            self.expired_count += 1

    def _enforce_capacity(self, state: _SessionState) -> None:
        while state.active_count >= self.max_pending_per_session and state.chronological:
            head = state.chronological.popleft()
            if not head.consumed:
                self._consume(state, head)
                self.evicted_count += 1

    def pending_count(self, session_id: str) -> int:
        state = self._sessions.get(session_id)
        return state.active_count if state is not None else 0

    def close_session(self, session_id: str) -> list[dict[str, object]]:
        state = self._sessions.pop(session_id, None)
        if state is None:
            return []
        unpaired: list[dict[str, object]] = []
        for req in state.chronological:
            if not req.consumed:
                req.consumed = True
                unpaired.append({
                    "session_id": session_id, "seq": req.seq, "ts_ms": req.ts_ms,
                    "opcode": f"0x{req.c2s_opcode:04X}", "opcode_name": req.c2s_name, "rtt_ms": None,
                })
        return unpaired


def _passthrough_unknown_direction(
    rec: dict[str, object],
    raw_opcode: int | str,
    raw_dir: str,
    catalog: OpcodeCatalog,
) -> AnnotatedFrame:
    op_int = parse_opcode(raw_opcode)
    entry = catalog.lookup_safe(op_int, raw_dir)
    name = entry.primary_name if entry is not None else str(rec.get("opcode_name") or f"UNKNOWN_0x{op_int:04X}")
    aliases = entry.aliases if entry is not None else ()
    system = entry.system if entry is not None else str(rec.get("system") or "Unknown")
    return AnnotatedFrame(
        str(rec["session_id"]),
        int(rec["seq"]),
        int(rec["ts_ms"]),
        op_int,
        raw_dir.strip(),
        name,
        aliases,
        system,
        None,
        "unknown_direction",
        None,
        None,
        None,
        None,
    )


def annotate_jsonl_lines(
    lines: Iterable[str],
    pairer: SessionFifoPairer,
    *,
    name_filter: str | None = None,
    system_filter: str | None = None,
) -> Iterator[AnnotatedFrame]:
    for raw_line in lines:
        if not raw_line.strip():
            continue
        rec = json.loads(raw_line)
        raw_opcode = rec["opcode"] if "opcode" in rec else rec["opcode_hex"]
        raw_dir = str(rec["direction"] if "direction" in rec else rec["dir"])
        if raw_dir.strip().upper() in _DIR_MAP:
            frame = pairer.process_frame(
                str(rec["session_id"]), int(rec["seq"]), int(rec["ts_ms"]), raw_opcode, raw_dir,
            )
            entry = pairer.catalog.lookup(frame.opcode, frame.direction)
        else:
            frame = _passthrough_unknown_direction(rec, raw_opcode, raw_dir, pairer.catalog)
            entry = pairer.catalog.lookup_safe(frame.opcode, frame.direction)
        if name_filter is None and system_filter is None:
            yield frame
            continue
        if entry is not None and entry.matches(name_query=name_filter, system_query=system_filter):
            yield frame


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="方向感知 Opcode 索引与三层 C2S→S2C 会话 FIFO 配对器")
    parser.add_argument("--opcodes-csv", type=Path, default=DEFAULT_OPCODES_CSV)
    parser.add_argument("--p12-tsv", type=Path, default=DEFAULT_P12_TSV)
    parser.add_argument("--input", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--filter-name")
    parser.add_argument("--filter-system")
    parser.add_argument("--timeout-ms", type=int, default=DEFAULT_TIMEOUT_MS)
    parser.add_argument("--max-pending", type=int, default=DEFAULT_MAX_PENDING)
    parser.add_argument("--stats", action="store_true")
    args = parser.parse_args(argv)
    catalog = OpcodeCatalog.from_csv(args.opcodes_csv)
    table = PairingTable.build(catalog, args.p12_tsv)
    if args.stats:
        print(json.dumps(table.coverage_stats(catalog), ensure_ascii=False, indent=2))
        return 0
    pairer = SessionFifoPairer(
        catalog, table, timeout_ms=args.timeout_ms, max_pending_per_session=args.max_pending,
    )
    with ExitStack() as stack:
        in_io = stack.enter_context(args.input.open("r", encoding="utf-8")) if args.input else sys.stdin
        out_io = stack.enter_context(args.output.open("w", encoding="utf-8")) if args.output else sys.stdout
        for frame in annotate_jsonl_lines(
            in_io, pairer, name_filter=args.filter_name, system_filter=args.filter_system,
        ):
            out_io.write(json.dumps(frame.to_dict(), ensure_ascii=False) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
