#!/usr/bin/env python3
"""L106 Static Session FSM Graph Auditor for Kritika Zero C2S protocol dispatchers.

Pure Python 3 standard library static analyzer that parses Java dispatcher/router
sources together with opcodes.csv and p12_wire_schemas.tsv, constructs the 8-state
session FSM directed graph, runs BFS reachability and privilege-jump analysis, and
exports JSON, Graphviz DOT, Mermaid stateDiagram-v2, and Markdown audit reports.
"""

from __future__ import annotations

import argparse
import collections
import csv
import dataclasses
import json
import pathlib
import re
import sys
from typing import Any

STATES: tuple[str, ...] = (
    "CONNECTED",
    "AUTHED",
    "LOBBY",
    "TOWN",
    "STAGE_LOADING",
    "IN_STAGE",
    "SETTLING",
    "DISCONNECTED",
)

ACTIVE_STATES: tuple[str, ...] = (
    "CONNECTED",
    "AUTHED",
    "LOBBY",
    "TOWN",
    "STAGE_LOADING",
    "IN_STAGE",
    "SETTLING",
)

LEGAL_TRANSITIONS: tuple[tuple[str, str, str], ...] = (
    ("CONNECTED", "AUTHED", "0x712B LogOn / 0xB685 SwitchChannel"),
    ("AUTHED", "LOBBY", "0xE3BC ListPlayers"),
    ("LOBBY", "TOWN", "0x8CAF SelectPlayer + 0x67EE StageEnter(village)"),
    ("LOBBY", "STAGE_LOADING", "0x8CAF SelectPlayer + 0x67EE StageEnter(stage)"),
    ("TOWN", "STAGE_LOADING", "0xD20F StageEnterMid"),
    ("STAGE_LOADING", "TOWN", "0xFE97/0x9033 VillageLoadEnd / 0x943F ReturnVillage"),
    ("STAGE_LOADING", "IN_STAGE", "0xFE97 StageLoadRequest + 0x9033 ActorsLoaded"),
    ("IN_STAGE", "SETTLING", "0xA6B8/0x8C56 BossClear -> settlementDone"),
    ("IN_STAGE", "TOWN", "0x943F ReturnVillage"),
    ("IN_STAGE", "STAGE_LOADING", "0xD20F StageEnterMid(next/restart)"),
    ("SETTLING", "TOWN", "0x943F ReturnVillage"),
    ("SETTLING", "STAGE_LOADING", "0xD20F StageEnterMid(restart)"),
    ("CONNECTED", "DISCONNECTED", "ChannelClose / AuthReject"),
    ("AUTHED", "DISCONNECTED", "0x7B9C LogOff / ChannelClose"),
    ("LOBBY", "DISCONNECTED", "0x7B9C LogOff / ChannelClose"),
    ("TOWN", "DISCONNECTED", "0x7B9C LogOff / ChannelClose"),
    ("STAGE_LOADING", "DISCONNECTED", "0x7B9C LogOff / ChannelClose"),
    ("IN_STAGE", "DISCONNECTED", "0x7B9C LogOff / ChannelClose"),
    ("SETTLING", "DISCONNECTED", "0x7B9C LogOff / ChannelClose"),
)

# High-risk P12 systems that should be restricted to TOWN (village) and alive state.
P12_TOWN_ONLY_SYSTEMS: frozenset[str] = frozenset({
    "TradeSystem",
    "CashShopSystem",
    "CashExchangeSystem",
    "ShopSystem",
    "EventSystem",
    "BankSystem",
    "MarketSystem",
    "MailSystem",
    "AuctionSystem",
    "ItemTransformSystem",
    "EnchantSystem",
    "CraftSystem",
})

# High-risk Phase 9 systems that should be restricted to TOWN (village) and alive state.
PHASE9_TOWN_ONLY_SYSTEMS: frozenset[str] = frozenset({
    "Market",
    "Fishing",
    "Plant",
    "Collection",
    "Force",
    "Petition",
})

# Violation category identifiers (matching the 8 canonical classes).
VIOLATION_UNAUTH_STAGE_ENTER = "UNAUTH_STAGE_ENTER"
VIOLATION_PRE_CHAR_ECONOMY = "PRE_CHAR_ECONOMY"
VIOLATION_TOWN_STAGE_CLEAR = "TOWN_STAGE_CLEAR"
VIOLATION_IN_STAGE_P12_ECONOMY = "IN_STAGE_P12_ECONOMY"
VIOLATION_IN_STAGE_MAIL_CLAIM = "IN_STAGE_MAIL_CLAIM"
VIOLATION_IN_STAGE_PHASE8_9_SHOP = "IN_STAGE_PHASE8_9_SHOP"
VIOLATION_DEAD_STATE_COMBAT_REWARD = "DEAD_STATE_COMBAT_REWARD"
VIOLATION_ENTRY_IN_PROGRESS_BLACKHOLE = "ENTRY_IN_PROGRESS_BLACKHOLE"

SEVERITY_ORDER: dict[str, int] = {"CRITICAL": 0, "HIGH": 1, "MEDIUM": 2, "LOW": 3, "INFO": 4}

# Target source files relative to repo root (server-source).
TARGET_JAVA_RELPATHS: dict[str, str] = {
    "UnifiedOpcodeDispatcher": "src/main/java/org/jfzr/gateway/UnifiedOpcodeDispatcher.java",
    "RequestGroup": "src/main/java/org/jfzr/gateway/RequestGroup.java",
    "SceneOwnership": "src/main/java/org/jfzr/gateway/SceneOwnership.java",
    "OpcodeCatalog": "src/main/java/org/jfzr/handler/OpcodeCatalog.java",
    "GatewayHandler": "src/main/java/org/jfzr/handler/GatewayHandler.java",
    "GatewayBusinessRequests": "src/main/java/org/jfzr/handler/GatewayBusinessRequests.java",
    "GameHandler": "src/main/java/org/jfzr/handler/GameHandler.java",
    "StageHandler": "src/main/java/org/jfzr/handler/StageHandler.java",
    "SessionGatewayRouter": "src/main/java/org/jfzr/handler/SessionGatewayRouter.java",
    "StageLifecycleRouter": "src/main/java/org/jfzr/handler/StageLifecycleRouter.java",
    "StageLoadRouter": "src/main/java/org/jfzr/handler/StageLoadRouter.java",
    "StageClearRewards": "src/main/java/org/jfzr/handler/StageClearRewards.java",
    "TownServiceRouter": "src/main/java/org/jfzr/handler/TownServiceRouter.java",
    "CombatActionRouter": "src/main/java/org/jfzr/handler/CombatActionRouter.java",
    "FeatureCommandRouter": "src/main/java/org/jfzr/handler/FeatureCommandRouter.java",
    "EconomyPacketRouter": "src/main/java/org/jfzr/economy/EconomyPacketRouter.java",
    "EconomySession": "src/main/java/org/jfzr/economy/EconomySession.java",
    "P4FeatureRouter": "src/main/java/org/jfzr/feature/P4FeatureRouter.java",
    "P4ReadOnlyQueries": "src/main/java/org/jfzr/feature/P4ReadOnlyQueries.java",
    "Phase8GameplayRouter": "src/main/java/org/jfzr/feature/Phase8GameplayRouter.java",
    "Phase9GameplayRouter": "src/main/java/org/jfzr/feature/Phase9GameplayRouter.java",
    "Phase9Wire": "src/main/java/org/jfzr/protocol/Phase9Wire.java",
    "P12WaveRouter": "src/main/java/org/jfzr/feature/P12WaveRouter.java",
    "P12WaveHandlers": "src/main/java/org/jfzr/feature/P12WaveHandlers.java",
    "FeatureShopPurchases": "src/main/java/org/jfzr/feature/FeatureShopPurchases.java",
    "FeatureHandler": "src/main/java/org/jfzr/feature/FeatureHandler.java",
    "GuildCodec": "src/main/java/org/jfzr/protocol/GuildCodec.java",
    "PartyModels": "src/main/java/org/jfzr/party/PartyModels.java",
    "EndlessRiftSessionService": "src/main/java/org/jfzr/feature/zenith/EndlessRiftSessionService.java",
    "ChatSync": "src/main/java/org/jfzr/economy/ChatSync.java",
    "WorldBossQueries": "src/main/java/org/jfzr/world/zenithboss/WorldBossQueries.java",
    "EnhanceSync": "src/main/java/org/jfzr/game/EnhanceSync.java",
    "TownShopSync": "src/main/java/org/jfzr/game/TownShopSync.java",
    "StageSettlementSync": "src/main/java/org/jfzr/game/StageSettlementSync.java",
}


@dataclasses.dataclass
class GuardProfile:
    auth: bool = True
    character: bool = True
    loading_gate: bool = True
    scene_town: bool = False
    scene_stage: bool = False
    scene_ownership: bool = False
    alive_hp: bool = False
    second_password: bool = False

    def has_scene_guard(self) -> bool:
        return self.scene_town or self.scene_stage

    def to_dict(self) -> dict[str, bool]:
        return dataclasses.asdict(self)


@dataclasses.dataclass
class RouteRecord:
    opcode: int
    opcode_hex: str
    name: str
    stage: str  # GATEWAY or GAME
    router: str
    domain: str
    system: str
    scope: str
    preparation: str
    guards: GuardProfile
    expected_states: list[str]
    allowed_states: list[str]
    is_isolated: bool = False
    is_high_risk_domain: bool = False
    risk_level: str = "LOW"
    missing_guards: list[str] = dataclasses.field(default_factory=list)
    notes: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "opcode": self.opcode,
            "opcode_hex": self.opcode_hex,
            "name": self.name,
            "stage": self.stage,
            "router": self.router,
            "domain": self.domain,
            "system": self.system,
            "scope": self.scope,
            "preparation": self.preparation,
            "guards": self.guards.to_dict(),
            "expected_states": self.expected_states,
            "allowed_states": self.allowed_states,
            "is_isolated": self.is_isolated,
            "is_high_risk_domain": self.is_high_risk_domain,
            "risk_level": self.risk_level,
            "missing_guards": self.missing_guards,
            "notes": self.notes,
        }


@dataclasses.dataclass
class Finding:
    finding_id: str
    violation_type: str
    severity: str
    router: str
    opcode: int | None
    opcode_hex: str
    route_name: str
    from_state: str
    to_state: str
    summary: str
    missing_guards: list[str]
    shortest_attack_path: list[str]
    evidence: str

    def to_dict(self) -> dict[str, Any]:
        return dataclasses.asdict(self)


def fmt_hex(opcode: int) -> str:
    return f"0x{opcode:04X}"


def parse_int_literal(token: str) -> int | None:
    cleaned = token.strip().replace("_", "")
    if not cleaned:
        return None
    if cleaned.lower().startswith("0x"):
        try:
            return int(cleaned, 16)
        except ValueError:
            return None
    if re.fullmatch(r"\d+", cleaned):
        return int(cleaned, 10)
    return None


def strip_java_comments(source: str) -> str:
    source = re.sub(r"/\*.*?\*/", "", source, flags=re.S)
    source = re.sub(r"//[^\n]*", "", source)
    return source


def read_text_if_exists(path: pathlib.Path) -> str:
    if path.is_file():
        return path.read_text(encoding="utf-8", errors="replace")
    return ""


def parse_java_int_constants(source: str) -> dict[str, int]:
    """Extract static final int NAME = <literal> declarations (including comma-separated)."""
    consts: dict[str, int] = {}
    clean = strip_java_comments(source)
    for stmt_match in re.finditer(r"static\s+final\s+int\s+([^;]+);", clean):
        decl_body = stmt_match.group(1)
        for item in decl_body.split(","):
            m = re.match(r"\s*([A-Z0-9_]+)\s*=\s*(0x[0-9a-fA-F_]+|\d[\d_]*)\s*$", item)
            if m:
                val = parse_int_literal(m.group(2))
                if val is not None:
                    consts[m.group(1)] = val
    return consts


def extract_method_body(source: str, method_pattern: str) -> str:
    """Return the brace-balanced body of the first Java method matching method_pattern."""
    clean = strip_java_comments(source)
    m = re.search(method_pattern, clean, flags=re.S)
    if not m:
        return ""
    start = clean.find("{", m.end() - 1)
    if start < 0:
        return ""
    depth = 0
    for idx in range(start, len(clean)):
        ch = clean[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return clean[start : idx + 1]
    return clean[start:]


def resolve_opcode_tokens(tokens: str, const_map: dict[str, int]) -> list[int]:
    """Resolve a comma-separated list of int literals or constant identifiers."""
    results: list[int] = []
    for raw in tokens.split(","):
        tok = raw.strip()
        if not tok:
            continue
        val = parse_int_literal(tok)
        if val is not None:
            results.append(val)
            continue
        # Handle ClassName.CONST or bare CONST
        short = tok.split(".")[-1]
        if tok in const_map:
            results.append(const_map[tok])
        elif short in const_map:
            results.append(const_map[short])
    return results


def parse_opcodes_csv(path: pathlib.Path) -> dict[int, dict[str, str]]:
    """Parse opcodes.csv, preferring C2S entries on 16-bit hash collisions."""
    catalog: dict[int, dict[str, str]] = {}
    if not path.is_file():
        return catalog
    with path.open("r", encoding="utf-8", errors="replace") as fh:
        lines = [line for line in fh if line.strip() and not line.lstrip().startswith("#")]
    reader = csv.reader(lines)
    for row in reader:
        if len(row) < 3:
            continue
        op = parse_int_literal(row[0])
        if op is None:
            continue
        fullname = row[1].strip()
        direction = row[2].strip().upper()
        parts = fullname.split("::")
        system = parts[-2] if len(parts) >= 2 else "(Root)"
        short_name = parts[-1] if parts else fullname
        entry = {
            "name": fullname,
            "short_name": short_name,
            "system": system,
            "direction": direction,
            "status": row[3].strip() if len(row) > 3 else "",
        }
        if op not in catalog or (direction == "C2S" and catalog[op]["direction"] != "C2S"):
            catalog[op] = entry
    return catalog


def parse_p12_wire_schemas(path: pathlib.Path) -> list[dict[str, Any]]:
    """Parse p12_wire_schemas.tsv C2S schema table."""
    rows: list[dict[str, Any]] = []
    if not path.is_file():
        return rows
    with path.open("r", encoding="utf-8", errors="replace") as fh:
        for raw_line in fh:
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) < 7:
                continue
            c2s_op = parse_int_literal(parts[0])
            s2c_op = parse_int_literal(parts[1])
            wave = parse_int_literal(parts[2]) or 0
            if c2s_op is None:
                continue
            rows.append({
                "c2s_op": c2s_op,
                "s2c_op": s2c_op or 0,
                "wave": wave,
                "system": parts[3].strip(),
                "c2s_msg": parts[4].strip(),
                "s2c_msg": parts[5].strip(),
                "route_mode": parts[6].strip(),
            })
    return rows


def parse_switch_case_opcodes(method_body: str, const_map: dict[str, int]) -> set[int]:
    """Extract all opcodes listed in `case X, Y -> true;` or `case X:` inside a switch."""
    result: set[int] = set()
    # Arrow-style switch cases returning true
    for m in re.finditer(r"case\s+([^->:]+?)\s*->\s*true\s*;", method_body, flags=re.S):
        for op in resolve_opcode_tokens(m.group(1), const_map):
            result.add(op)
    # Traditional colon-style switch cases
    if not result:
        for m in re.finditer(r"case\s+([^:;]+?)\s*:", method_body):
            for op in resolve_opcode_tokens(m.group(1), const_map):
                result.add(op)
    return result


def parse_index_registrations(
    source: str, const_map: dict[str, int], router_name: str
) -> list[dict[str, Any]]:
    """Parse index.game(...), index.positioned(...), index.register(...) calls."""
    clean = strip_java_comments(source)
    entries: list[dict[str, Any]] = []

    # Pattern 1: index.game("domain", handler, ops...) or index.positioned("domain", handler, ops...)
    call_re = re.compile(r'index\.(game|positioned)\s*\(\s*"([^"]+)"\s*,', flags=re.S)
    for m in call_re.finditer(clean):
        kind = m.group(1)
        domain = m.group(2)
        prep = "SESSION" if kind == "game" else "POSITION"
        args_str = _extract_paren_content(clean, m.start() + len(f"index.{kind}"))
        if not args_str:
            continue
        opcodes = _extract_trailing_opcodes_from_args(args_str, const_map)
        entries.append({
            "router": router_name,
            "domain": domain,
            "scope": "ALL",
            "preparation": prep,
            "opcodes": opcodes,
            "raw_args": args_str,
        })
    return entries


def parse_target_bindings(
    source: str, const_map: dict[str, int], router_name: str, preparation: str
) -> list[dict[str, Any]]:
    """Parse target.bind("domain", Scope.X, handler, ops...) in RequestGroup routers."""
    clean = strip_java_comments(source)
    entries: list[dict[str, Any]] = []
    call_re = re.compile(
        r'target\.bind\s*\(\s*"([^"]+)"\s*,\s*(?:UnifiedOpcodeDispatcher\.)?Scope\.(\w+)\s*,',
        flags=re.S,
    )
    for m in call_re.finditer(clean):
        domain = m.group(1)
        scope = m.group(2)
        args_str = _extract_paren_content(clean, m.start() + len("target.bind"))
        if not args_str:
            continue
        opcodes = _extract_trailing_opcodes_from_args(args_str, const_map)
        entries.append({
            "router": router_name,
            "domain": domain,
            "scope": scope,
            "preparation": preparation,
            "opcodes": opcodes,
            "raw_args": args_str,
        })
    return entries


def _extract_paren_content(text: str, search_from: int) -> str:
    start = text.find("(", search_from)
    if start < 0:
        return ""
    depth = 0
    in_str = False
    escape = False
    for idx in range(start, len(text)):
        ch = text[idx]
        if in_str:
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == '"':
                in_str = False
            continue
        if ch == '"':
            in_str = True
        elif ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return text[start + 1 : idx]
    return ""


def _split_top_level_args(args_str: str) -> list[str]:
    parts: list[str] = []
    cur: list[str] = []
    depth_paren = 0
    depth_brace = 0
    in_str = False
    escape = False
    for ch in args_str:
        if in_str:
            cur.append(ch)
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == '"':
                in_str = False
            continue
        if ch == '"':
            in_str = True
            cur.append(ch)
        elif ch == "(":
            depth_paren += 1
            cur.append(ch)
        elif ch == ")":
            depth_paren -= 1
            cur.append(ch)
        elif ch == "{":
            depth_brace += 1
            cur.append(ch)
        elif ch == "}":
            depth_brace -= 1
            cur.append(ch)
        elif ch == "," and depth_paren == 0 and depth_brace == 0:
            parts.append("".join(cur).strip())
            cur = []
        else:
            cur.append(ch)
    if cur:
        parts.append("".join(cur).strip())
    return parts


def _extract_trailing_opcodes_from_args(args_str: str, const_map: dict[str, int]) -> list[int]:
    args = _split_top_level_args(args_str)
    opcodes: list[int] = []
    for arg in args[2:]:
        val = parse_int_literal(arg)
        if val is not None:
            opcodes.append(val)
            continue
        short = arg.split(".")[-1]
        if arg in const_map:
            opcodes.append(const_map[arg])
        elif short in const_map:
            opcodes.append(const_map[short])
    return opcodes


def parse_set_of_ints(source: str, field_name: str, const_map: dict[str, int]) -> list[int]:
    clean = strip_java_comments(source)
    m = re.search(rf"{re.escape(field_name)}\s*=\s*Set\.of\s*\(", clean)
    if not m:
        return []
    inner = _extract_paren_content(clean, m.end() - 1)
    return resolve_opcode_tokens(inner, const_map)


def parse_int_array_literal(source: str, field_name: str, const_map: dict[str, int]) -> list[int]:
    clean = strip_java_comments(source)
    m = re.search(rf"{re.escape(field_name)}\s*=\s*\{{([^}}]*)\}}", clean, flags=re.S)
    if not m:
        return []
    return resolve_opcode_tokens(m.group(1), const_map)


def parse_phase9_wire(source: str) -> list[dict[str, Any]]:
    clean = strip_java_comments(source)
    shapes: list[dict[str, Any]] = []
    for m in re.finditer(
        r'add\s*\(\s*(0x[0-9a-fA-F]+|\d+)\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]*)"\s*,\s*(0x[0-9a-fA-F]+|\d+)\s*\)',
        clean,
    ):
        op = parse_int_literal(m.group(1))
        resp = parse_int_literal(m.group(5))
        if op is not None:
            shapes.append({
                "opcode": op,
                "system": m.group(2),
                "name": m.group(3),
                "format": m.group(4),
                "response": resp or 0,
            })
    return shapes


def parse_p4_readonly_queries(source: str, const_map: dict[str, int]) -> list[int]:
    clean = strip_java_comments(source)
    opcodes: list[int] = []
    for m in re.finditer(r"Map\.entry\s*\(\s*([^,]+?)\s*,\s*new\s+Shape", clean):
        tok = m.group(1).strip()
        val = parse_int_literal(tok)
        if val is not None:
            opcodes.append(val)
        elif tok in const_map:
            opcodes.append(const_map[tok])
        elif tok.split(".")[-1] in const_map:
            opcodes.append(const_map[tok.split(".")[-1]])
    return opcodes


class StaticFsmAuditor:
    """Static FSM graph builder and security auditor for Kritika Zero."""

    def __init__(self, repo_root: pathlib.Path) -> None:
        self.repo_root = repo_root
        self.sources: dict[str, str] = {}
        self.constants: dict[str, int] = {}
        self.opcodes_csv: dict[int, dict[str, str]] = {}
        self.p12_schemas: list[dict[str, Any]] = []

        self.pre_char_allowed: set[int] = set()
        self.pre_char_second_pwd: set[int] = set()
        self.loading_allowed: set[int] = set()
        self.redline_opcodes: set[int] = set()

        # Global runtime gate flags extracted statically from GameHandler & GatewayHandler
        self.gateway_has_auth_gate: bool = True
        self.game_has_auth_gate: bool = True
        self.game_has_owner_gate: bool = True
        self.game_has_char_gate: bool = True
        self.game_has_loading_gate: bool = True
        self.scene_ownership_present: bool = False

        # Specific router guard audit findings from static code inspection
        self.stage_clear_acks_in_town: bool = False
        self.entry_in_progress_blackhole: bool = False
        self.entry_in_progress_evidence: str = ""
        self.economy_mail_bypasses_town_guard: bool = False
        self.feature_shop_has_town_guard: bool = False
        self.feature_shop_has_alive_guard: bool = False
        self.phase8_has_global_town_guard: bool = False
        self.phase8_deadly_has_alive_guard: bool = False
        self.phase9_has_town_guard: bool = False
        self.phase9_has_alive_guard: bool = False
        self.p12_has_town_guard: bool = False
        self.p12_has_alive_guard: bool = False
        self.combat_skill_has_alive_guard: bool = False
        self.combat_reward_has_alive_guard: bool = False
        self.enhance_has_town_guard: bool = False
        self.enhance_has_alive_guard: bool = False
        self.town_shop_has_town_guard: bool = False
        self.town_shop_has_alive_guard: bool = False

        self.routes: dict[tuple[str, int], RouteRecord] = {}
        self.findings: list[Finding] = []
        self.blackholes: list[dict[str, Any]] = []
        self.shortest_paths: dict[str, list[str]] = {}
        self.unreachable_states: list[str] = []

    def run(self) -> dict[str, Any]:
        self._load_sources()
        self._analyze_global_gates()
        self._index_all_routes()
        self._compute_bfs_reachability()
        self._evaluate_routes_and_findings()
        return self._build_report()

    def _load_sources(self) -> None:
        for key, rel in TARGET_JAVA_RELPATHS.items():
            text = read_text_if_exists(self.repo_root / rel)
            self.sources[key] = text
            if text:
                for cname, cval in parse_java_int_constants(text).items():
                    self.constants[cname] = cval
                    self.constants[f"{key}.{cname}"] = cval

        self.opcodes_csv = parse_opcodes_csv(self.repo_root / "src/main/resources/opcodes.csv")
        self.p12_schemas = parse_p12_wire_schemas(
            self.repo_root / "src/main/resources/p12_wire_schemas.tsv"
        )

        # Parse OpcodeCatalog whitelists
        cat_src = self.sources.get("OpcodeCatalog", "")
        if cat_src:
            pre_char_body = extract_method_body(cat_src, r"isPreCharacterAllowed\s*\([^)]*\)")
            self.pre_char_allowed = parse_switch_case_opcodes(pre_char_body, self.constants)
            pre_pwd_body = extract_method_body(cat_src, r"isPreCharacterSecondPassword\s*\([^)]*\)")
            self.pre_char_second_pwd = parse_switch_case_opcodes(pre_pwd_body, self.constants)
            load_body = extract_method_body(cat_src, r"isAllowedDuringLoading\s*\([^)]*\)")
            self.loading_allowed = parse_switch_case_opcodes(load_body, self.constants)

        # Parse P12 REDLINE_LIST
        p12_src = self.sources.get("P12WaveRouter", "")
        if p12_src:
            self.redline_opcodes = set(
                parse_int_array_literal(p12_src, "REDLINE_LIST", self.constants)
            )

    def _analyze_global_gates(self) -> None:
        gw_src = strip_java_comments(self.sources.get("GatewayHandler", ""))
        if gw_src:
            gw_handle = extract_method_body(gw_src, r"void\s+handlePacket\s*\([^)]*\)")
            self.gateway_has_auth_gate = (
                "account().isEmpty()" in gw_handle and "OP_LOGON" in gw_handle
            )

        game_src = strip_java_comments(self.sources.get("GameHandler", ""))
        if game_src:
            on_pkt = extract_method_body(game_src, r"void\s+onPacket\s*\([^)]*\)")
            self.game_has_auth_gate = (
                "account().isEmpty()" in on_pkt
                and ("OP_SWITCH_CHANNEL" in on_pkt or "claimSwitch" in on_pkt)
            )
            disp = extract_method_body(game_src, r"void\s+dispatchTarget\s*\([^)]*\)")
            self.game_has_owner_gate = "isActiveAccountOwner" in disp
            self.game_has_char_gate = (
                "requiresCharacter()" in disp and "characterId()" in disp
            )
            self.game_has_loading_gate = (
                "gate().isOpen()" in disp and "allowDuringLoading()" in disp
            )

        scene_src = strip_java_comments(self.sources.get("SceneOwnership", ""))
        self.scene_ownership_present = "boolean matches(" in scene_src

        # StageClearRewards: check if villageEntry() == true still sends F_STAGE_CLEAR ack
        clear_src = strip_java_comments(self.sources.get("StageClearRewards", ""))
        if clear_src:
            clear_handle = extract_method_body(clear_src, r"void\s+handle\s*\([^)]*\)")
            if clear_handle:
                # Safe pattern: explicitly rejects/returns when villageEntry() is true
                rejects_village = bool(
                    re.search(
                        r"if\s*\(\s*clientSession\.villageEntry\(\)\s*(?:\|\|[^)]*)?\)\s*\{[^}]*return\s*;",
                        clear_handle,
                        flags=re.S,
                    )
                )
                sends_ack = "F_STAGE_CLEAR" in clear_handle or "sendPacket" in clear_handle
                self.stage_clear_acks_in_town = sends_ack and not rejects_village

        # StageLifecycleRouter: check ENTRY_IN_PROGRESS blackhole
        slr_src = strip_java_comments(self.sources.get("StageLifecycleRouter", ""))
        sgr_src = strip_java_comments(self.sources.get("SessionGatewayRouter", ""))
        if slr_src and "ENTRY_IN_PROGRESS" in slr_src:
            on_mid = extract_method_body(slr_src, r"void\s+onStageEnterMid\s*\([^)]*\)")
            adds_lock = "ENTRY_IN_PROGRESS.add(" in on_mid
            conditional_remove = bool(
                re.search(
                    r"finally\s*\{\s*if\s*\(\s*!\s*entered\s*\)\s*\{\s*ENTRY_IN_PROGRESS\.remove",
                    on_mid,
                    flags=re.S,
                )
            )
            disconnect_clears = "clearEntryInProgress" in sgr_src
            if adds_lock and conditional_remove and not disconnect_clears:
                self.entry_in_progress_blackhole = True
                self.entry_in_progress_evidence = (
                    "StageLifecycleRouter.onStageEnterMid adds session to ENTRY_IN_PROGRESS and "
                    "only removes in finally when !entered; SessionGatewayRouter.detachCharacterRuntime/"
                    "onDisconnect never calls clearEntryInProgress(session)."
                )

        # EconomyPacketRouter: check mailOp bypass of EconomySession.owner(..., town, ...)
        eco_src = strip_java_comments(self.sources.get("EconomyPacketRouter", ""))
        if eco_src:
            txn_body = extract_method_body(eco_src, r"boolean\s+transaction\s*\([^)]*\)")
            self.economy_mail_bypasses_town_guard = (
                "EconomySession.owner(" in txn_body
                and ("!mailOp" in txn_body or re.search(r"owner\s*\([^,]+,[^,]+,\s*false", txn_body) is not None)
            )

        # FeatureShopPurchases: check villageEntry() and combatPlayerHp()
        shop_src = strip_java_comments(self.sources.get("FeatureShopPurchases", ""))
        if shop_src:
            self.feature_shop_has_town_guard = "villageEntry()" in shop_src
            self.feature_shop_has_alive_guard = (
                "combatPlayerHp()" in shop_src or "isSessionAlive(" in shop_src
            )

        # Phase8GameplayRouter: check global villageEntry() and deadly skill alive HP
        p8_src = strip_java_comments(self.sources.get("Phase8GameplayRouter", ""))
        if p8_src:
            p8_handle = extract_method_body(p8_src, r"boolean\s+handle\s*\([^)]*\)")
            self.phase8_has_global_town_guard = "villageEntry()" in p8_handle
            deadly_body = extract_method_body(
                p8_src, r"void\s+handleDeadlySkillMode\s*\([^)]*long\s+nowMs\s*\)"
            ) or extract_method_body(p8_src, r"void\s+handleDeadlySkillMode\s*\([^)]*\)")
            self.phase8_deadly_has_alive_guard = (
                "combatPlayerHp()" in deadly_body or "isSessionAlive(" in deadly_body
            )

        # Phase9GameplayRouter: check villageEntry() and combatPlayerHp()
        p9_src = strip_java_comments(self.sources.get("Phase9GameplayRouter", ""))
        if p9_src:
            self.phase9_has_town_guard = "villageEntry()" in p9_src
            self.phase9_has_alive_guard = (
                "combatPlayerHp()" in p9_src or "isSessionAlive(" in p9_src
            )

        # P12WaveRouter & P12WaveHandlers: check villageEntry() and combatPlayerHp()
        p12_router_src = strip_java_comments(self.sources.get("P12WaveRouter", ""))
        p12_handlers_src = strip_java_comments(self.sources.get("P12WaveHandlers", ""))
        if p12_router_src or p12_handlers_src:
            combined_p12 = p12_router_src + "\n" + p12_handlers_src
            self.p12_has_town_guard = "villageEntry()" in combined_p12
            self.p12_has_alive_guard = (
                "combatPlayerHp()" in combined_p12 or "isSessionAlive(" in combined_p12
            )

        # CombatActionRouter: check alive HP check in applySkillAndPublishMana and onStageReward
        combat_src = strip_java_comments(self.sources.get("CombatActionRouter", ""))
        if combat_src:
            skill_body = extract_method_body(
                combat_src, r"void\s+applySkillAndPublishMana\s*\([^)]*\)"
            )
            self.combat_skill_has_alive_guard = bool(
                re.search(
                    r"(?:combatPlayerHp\(\)|hpBefore)\s*<=\s*0|isSessionAlive\(",
                    skill_body,
                )
            )
            reward_body = extract_method_body(combat_src, r"void\s+onStageReward\s*\([^)]*\)")
            settle_src = strip_java_comments(self.sources.get("StageSettlementSync", ""))
            self.combat_reward_has_alive_guard = bool(
                re.search(r"combatPlayerHp\(\)\s*<=\s*0|isSessionAlive\(", reward_body)
                or re.search(r"combatPlayerHp\(\)\s*<=\s*0|isSessionAlive\(", settle_src)
            )

        # EnhanceSync & TownShopSync
        enh_src = strip_java_comments(self.sources.get("EnhanceSync", ""))
        if enh_src:
            self.enhance_has_town_guard = "villageEntry()" in enh_src
            self.enhance_has_alive_guard = "combatPlayerHp()" in enh_src
        tshop_src = strip_java_comments(self.sources.get("TownShopSync", ""))
        if tshop_src:
            self.town_shop_has_town_guard = "villageEntry()" in tshop_src
            self.town_shop_has_alive_guard = "combatPlayerHp()" in tshop_src

    def _lookup_name(self, opcode: int, fallback: str = "") -> tuple[str, str]:
        info = self.opcodes_csv.get(opcode)
        if info:
            return info["short_name"], info["system"]
        if fallback:
            return fallback, ""
        return f"Opcode_{fmt_hex(opcode)}", ""

    def _base_game_guards(self, opcode: int) -> GuardProfile:
        requires_char = self.game_has_char_gate and (opcode not in self.pre_char_allowed)
        loading_gate = self.game_has_loading_gate and (opcode not in self.loading_allowed)
        return GuardProfile(
            auth=self.game_has_auth_gate and self.game_has_owner_gate,
            character=requires_char,
            loading_gate=loading_gate,
            scene_ownership=self.scene_ownership_present,
            second_password=(opcode in self.pre_char_second_pwd),
        )

    def _register_route(self, rec: RouteRecord) -> None:
        key = (rec.stage, rec.opcode)
        if key not in self.routes:
            self.routes[key] = rec

    def _index_all_routes(self) -> None:
        self._index_gateway_routes()
        self._index_session_gateway_router()
        self._index_stage_lifecycle_router()
        self._index_combat_action_router()
        self._index_town_service_router()
        self._index_economy_packet_router()
        self._index_p4_and_phase8_router()
        self._index_phase9_router()
        self._index_feature_command_router()
        self._index_game_handler_phase_ce()
        self._index_p12_routes()

    def _index_gateway_routes(self) -> None:
        gw_src = self.sources.get("GatewayHandler", "")
        gbr_src = self.sources.get("GatewayBusinessRequests", "")
        gw_ops: set[int] = set()
        if gw_src:
            handle_body = extract_method_body(gw_src, r"void\s+handlePacket\s*\([^)]*\)")
            gw_ops.update(parse_switch_case_opcodes(handle_body, self.constants))
        if gbr_src:
            handle_body = extract_method_body(gbr_src, r"void\s+handle\s*\([^)]*\)")
            gw_ops.update(parse_switch_case_opcodes(handle_body, self.constants))
        op_logon = self.constants.get("OP_LOGON", 28971)
        for op in sorted(gw_ops):
            name, sys_name = self._lookup_name(op)
            is_logon = op == op_logon
            guards = GuardProfile(
                auth=False if is_logon else self.gateway_has_auth_gate,
                character=False,
                loading_gate=False,
            )
            expected = ["CONNECTED"] if is_logon else ["AUTHED", "LOBBY"]
            self._register_route(
                RouteRecord(
                    opcode=op,
                    opcode_hex=fmt_hex(op),
                    name=name,
                    stage="GATEWAY",
                    router="GatewayHandler" if is_logon or op == 32119 else "GatewayBusinessRequests",
                    domain="gateway.auth" if is_logon else "gateway.business",
                    system=sys_name or "Gateway",
                    scope="ALL",
                    preparation="IMMEDIATE",
                    guards=guards,
                    expected_states=expected,
                    allowed_states=[],
                )
            )

    def _index_session_gateway_router(self) -> None:
        src = self.sources.get("SessionGatewayRouter", "")
        if not src:
            return
        for entry in parse_index_registrations(src, self.constants, "SessionGatewayRouter"):
            for op in entry["opcodes"]:
                name, sys_name = self._lookup_name(op)
                guards = self._base_game_guards(op)
                domain = entry["domain"]
                if domain == "gateway.enter":
                    expected = ["CONNECTED", "AUTHED"]
                elif domain in ("gateway.list", "gateway.create", "gateway.select", "gateway.restore", "gateway.delete"):
                    expected = ["AUTHED", "LOBBY"]
                elif domain == "gateway.logoff":
                    expected = ["AUTHED", "LOBBY", "TOWN", "STAGE_LOADING", "IN_STAGE", "SETTLING"]
                else:
                    expected = ["AUTHED", "LOBBY", "TOWN", "STAGE_LOADING", "IN_STAGE", "SETTLING"]
                self._register_route(
                    RouteRecord(
                        opcode=op,
                        opcode_hex=fmt_hex(op),
                        name=name,
                        stage="GAME",
                        router="SessionGatewayRouter",
                        domain=domain,
                        system=sys_name or "SessionSystem",
                        scope=entry["scope"],
                        preparation=entry["preparation"],
                        guards=guards,
                        expected_states=expected,
                        allowed_states=[],
                    )
                )

    def _index_stage_lifecycle_router(self) -> None:
        src = self.sources.get("StageLifecycleRouter", "")
        if not src:
            return
        op_clear = self.constants.get("OP_STAGE_CLEAR", 15295)
        op_reward = self.constants.get("OP_STAGE_REWARD", 0x1B1D)
        op_enter = self.constants.get("OP_STAGE_ENTER", 26606)
        op_enter_mid = self.constants.get("OP_STAGE_ENTER_MID", 53775)
        for entry in parse_index_registrations(src, self.constants, "StageLifecycleRouter"):
            for op in entry["opcodes"]:
                name, sys_name = self._lookup_name(op)
                guards = self._base_game_guards(op)
                domain = entry["domain"]
                router = "StageLifecycleRouter"
                high_risk = False
                if op == op_clear:
                    router = "StageClearRewards"
                    guards.scene_stage = not self.stage_clear_acks_in_town
                    expected = ["SETTLING"]
                    high_risk = True
                elif op == op_reward:
                    router = "CombatActionRouter"
                    guards.scene_stage = True
                    guards.alive_hp = self.combat_reward_has_alive_guard
                    expected = ["SETTLING"]
                    high_risk = True
                elif op in (op_enter, op_enter_mid):
                    expected = ["LOBBY", "TOWN", "IN_STAGE", "SETTLING"]
                    high_risk = True
                elif domain in ("stage.load", "stage.loaded"):
                    router = "StageLoadRouter"
                    expected = ["STAGE_LOADING"]
                elif domain == "stage.return":
                    expected = ["STAGE_LOADING", "IN_STAGE", "SETTLING"]
                else:
                    expected = ["IN_STAGE", "SETTLING"]
                self._register_route(
                    RouteRecord(
                        opcode=op,
                        opcode_hex=fmt_hex(op),
                        name=name,
                        stage="GAME",
                        router=router,
                        domain=domain,
                        system=sys_name or "StageSystem",
                        scope=entry["scope"],
                        preparation=entry["preparation"],
                        guards=guards,
                        expected_states=expected,
                        allowed_states=[],
                        is_high_risk_domain=high_risk,
                    )
                )

    def _index_combat_action_router(self) -> None:
        src = self.sources.get("CombatActionRouter", "")
        if not src:
            return
        op_use_skill = self.constants.get("OP_USE_SKILL", 43422)
        for entry in parse_index_registrations(src, self.constants, "CombatActionRouter"):
            for op in entry["opcodes"]:
                name, sys_name = self._lookup_name(op)
                guards = self._base_game_guards(op)
                guards.scene_stage = True
                high_risk = op == op_use_skill
                if op == op_use_skill:
                    guards.alive_hp = self.combat_skill_has_alive_guard
                expected = ["IN_STAGE", "SETTLING"]
                self._register_route(
                    RouteRecord(
                        opcode=op,
                        opcode_hex=fmt_hex(op),
                        name=name,
                        stage="GAME",
                        router="CombatActionRouter",
                        domain=entry["domain"],
                        system=sys_name or "CombatSystem",
                        scope=entry["scope"],
                        preparation=entry["preparation"],
                        guards=guards,
                        expected_states=expected,
                        allowed_states=[],
                        is_high_risk_domain=high_risk,
                    )
                )

    def _index_town_service_router(self) -> None:
        src = self.sources.get("TownServiceRouter", "")
        if not src:
            return
        for entry in parse_index_registrations(src, self.constants, "TownServiceRouter"):
            domain = entry["domain"]
            for op in entry["opcodes"]:
                name, sys_name = self._lookup_name(op)
                guards = self._base_game_guards(op)
                high_risk = False
                if domain == "economy.enhance":
                    guards.scene_town = self.enhance_has_town_guard
                    guards.alive_hp = self.enhance_has_alive_guard
                    expected = ["TOWN"]
                    high_risk = True
                elif domain == "economy.shop":
                    guards.scene_town = self.town_shop_has_town_guard
                    guards.alive_hp = self.town_shop_has_alive_guard
                    expected = ["TOWN"]
                    high_risk = True
                elif domain in ("economy.dye", "inventory.package"):
                    expected = ["TOWN"]
                    high_risk = True
                elif domain == "inventory.pickup":
                    expected = ["IN_STAGE", "SETTLING"]
                else:
                    expected = ["TOWN", "IN_STAGE", "SETTLING"]
                self._register_route(
                    RouteRecord(
                        opcode=op,
                        opcode_hex=fmt_hex(op),
                        name=name,
                        stage="GAME",
                        router="TownServiceRouter",
                        domain=domain,
                        system=sys_name or "TownService",
                        scope=entry["scope"],
                        preparation=entry["preparation"],
                        guards=guards,
                        expected_states=expected,
                        allowed_states=[],
                        is_high_risk_domain=high_risk,
                    )
                )

    def _index_economy_packet_router(self) -> None:
        src = self.sources.get("EconomyPacketRouter", "")
        if not src:
            return
        claim_op = self.constants.get("EconomyPacketRouter.CLAIM", 0x3096)
        delete_op = self.constants.get("EconomyPacketRouter.DELETE", 0x28F6)
        for entry in parse_target_bindings(src, self.constants, "EconomyPacketRouter", "POSITION"):
            domain = entry["domain"]
            for op in entry["opcodes"]:
                name, sys_name = self._lookup_name(op)
                guards = self._base_game_guards(op)
                is_mail_mutation = op in (claim_op, delete_op)
                if is_mail_mutation:
                    guards.scene_town = not self.economy_mail_bypasses_town_guard
                    guards.alive_hp = not self.economy_mail_bypasses_town_guard
                elif domain in ("economy.order", "character.bank"):
                    guards.scene_town = True
                    guards.alive_hp = True
                else:
                    # MailSync read/send ops
                    guards.scene_town = True
                    guards.alive_hp = True
                self._register_route(
                    RouteRecord(
                        opcode=op,
                        opcode_hex=fmt_hex(op),
                        name=name,
                        stage="GAME",
                        router="EconomyPacketRouter",
                        domain=domain,
                        system=sys_name or "EconomySystem",
                        scope=entry["scope"],
                        preparation=entry["preparation"],
                        guards=guards,
                        expected_states=["TOWN"],
                        allowed_states=[],
                        is_high_risk_domain=True,
                    )
                )

    def _index_p4_and_phase8_router(self) -> None:
        p4_src = self.sources.get("P4FeatureRouter", "")
        if not p4_src:
            return
        p4_ro_src = self.sources.get("P4ReadOnlyQueries", "")
        ro_ops = parse_p4_readonly_queries(p4_ro_src, self.constants) if p4_ro_src else []

        op_ride = self.constants.get("Phase8GameplayRouter.OP_RIDE_VEHICLE", 0x1089)
        op_deadly = self.constants.get("Phase8GameplayRouter.OP_DEADLY_SKILL_MODE", 0x4DF6)

        for entry in parse_target_bindings(p4_src, self.constants, "P4FeatureRouter", "IMMEDIATE"):
            domain = entry["domain"]
            opcodes = list(entry["opcodes"])
            if domain == "social.queries" and not opcodes:
                opcodes = ro_ops
            for op in opcodes:
                name, sys_name = self._lookup_name(op)
                guards = self._base_game_guards(op)
                router = "P4FeatureRouter"
                high_risk = False
                expected = ["TOWN", "IN_STAGE", "SETTLING"]
                if domain == "progression.gameplay":
                    router = "Phase8GameplayRouter"
                    if op == op_ride:
                        guards.scene_town = True
                        guards.alive_hp = True
                        expected = ["TOWN"]
                    elif op == op_deadly:
                        guards.scene_stage = True
                        guards.alive_hp = self.phase8_deadly_has_alive_guard
                        expected = ["IN_STAGE"]
                        high_risk = True
                    else:
                        # LevelUpReward (0x1F72, 0x60ED, 0x31BA) & Imprinting (0x2D1E, 0xD823, 0xDE4F, 0x1C9A)
                        guards.scene_town = self.phase8_has_global_town_guard
                        guards.alive_hp = self.phase8_has_global_town_guard
                        expected = ["TOWN"]
                        high_risk = True
                elif domain == "gateway.settings":
                    expected = ["AUTHED", "LOBBY", "TOWN", "IN_STAGE", "SETTLING"]
                self._register_route(
                    RouteRecord(
                        opcode=op,
                        opcode_hex=fmt_hex(op),
                        name=name,
                        stage="GAME",
                        router=router,
                        domain=domain,
                        system=sys_name or "Phase8System",
                        scope=entry["scope"],
                        preparation=entry["preparation"],
                        guards=guards,
                        expected_states=expected,
                        allowed_states=[],
                        is_high_risk_domain=high_risk,
                    )
                )

    def _index_phase9_router(self) -> None:
        p9_wire_src = self.sources.get("Phase9Wire", "")
        if not p9_wire_src:
            return
        for shape in parse_phase9_wire(p9_wire_src):
            op = shape["opcode"]
            sys_name = shape["system"]
            name = shape["name"]
            guards = self._base_game_guards(op)
            guards.scene_town = self.phase9_has_town_guard
            guards.alive_hp = self.phase9_has_alive_guard
            is_town_only = sys_name in PHASE9_TOWN_ONLY_SYSTEMS
            self._register_route(
                RouteRecord(
                    opcode=op,
                    opcode_hex=fmt_hex(op),
                    name=name,
                    stage="GAME",
                    router="Phase9GameplayRouter",
                    domain=f"endgame.{sys_name}",
                    system=sys_name,
                    scope="ENDGAME",
                    preparation="IMMEDIATE",
                    guards=guards,
                    expected_states=["TOWN"] if is_town_only else ["TOWN", "IN_STAGE"],
                    allowed_states=[],
                    is_high_risk_domain=is_town_only,
                )
            )

    def _index_feature_command_router(self) -> None:
        fcr_src = self.sources.get("FeatureCommandRouter", "")
        if not fcr_src:
            return
        guild_src = self.sources.get("GuildCodec", "")
        guild_ops = parse_set_of_ints(guild_src, "REQUESTS", self.constants) if guild_src else []
        shop_purchase_ops = {0xC30D, 0x6309, 0x16C3, 0xB9DC}  # Purchase, ExpandInventory, Membership, StorageClaim

        for entry in parse_index_registrations(fcr_src, self.constants, "FeatureCommandRouter"):
            domain = entry["domain"]
            opcodes = list(entry["opcodes"])
            if domain == "social.guild" and not opcodes:
                opcodes = guild_ops
            for op in opcodes:
                name, sys_name = self._lookup_name(op)
                guards = self._base_game_guards(op)
                router = "FeatureCommandRouter"
                high_risk = False
                expected = ["TOWN", "IN_STAGE", "SETTLING"]
                if op in shop_purchase_ops:
                    router = "FeatureShopPurchases"
                    guards.scene_town = self.feature_shop_has_town_guard
                    guards.alive_hp = self.feature_shop_has_alive_guard
                    expected = ["TOWN"]
                    high_risk = True
                elif domain == "town.travel":
                    expected = ["TOWN"]
                self._register_route(
                    RouteRecord(
                        opcode=op,
                        opcode_hex=fmt_hex(op),
                        name=name,
                        stage="GAME",
                        router=router,
                        domain=domain,
                        system=sys_name or "FeatureSystem",
                        scope=entry["scope"],
                        preparation=entry["preparation"],
                        guards=guards,
                        expected_states=expected,
                        allowed_states=[],
                        is_high_risk_domain=high_risk,
                    )
                )

    def _index_game_handler_phase_ce(self) -> None:
        gh_src = self.sources.get("GameHandler", "")
        if not gh_src:
            return
        party_src = self.sources.get("PartyModels", "")
        party_ops = parse_set_of_ints(party_src, "PARTY_C2S_OPCODES", self.constants) if party_src else []

        for entry in parse_index_registrations(gh_src, self.constants, "GameHandler"):
            domain = entry["domain"]
            opcodes = list(entry["opcodes"])
            if domain == "social.party" and not opcodes:
                opcodes = party_ops
            for op in opcodes:
                name, sys_name = self._lookup_name(op)
                guards = self._base_game_guards(op)
                expected = ["TOWN", "IN_STAGE", "SETTLING"]
                if domain == "combat.statusBuffAction":
                    guards.scene_stage = True
                    expected = ["IN_STAGE", "SETTLING"]
                self._register_route(
                    RouteRecord(
                        opcode=op,
                        opcode_hex=fmt_hex(op),
                        name=name,
                        stage="GAME",
                        router="GameHandler",
                        domain=domain,
                        system=sys_name or domain,
                        scope=entry["scope"],
                        preparation=entry["preparation"],
                        guards=guards,
                        expected_states=expected,
                        allowed_states=[],
                    )
                )

    def _index_p12_routes(self) -> None:
        for row in self.p12_schemas:
            op = row["c2s_op"]
            sys_name = row["system"]
            name = row["c2s_msg"]
            is_isolated = op in self.redline_opcodes
            guards = self._base_game_guards(op)
            is_town_only = sys_name in P12_TOWN_ONLY_SYSTEMS
            if is_town_only:
                guards.scene_town = self.p12_has_town_guard
                guards.alive_hp = self.p12_has_alive_guard
            expected = ["TOWN"] if is_town_only else ["TOWN", "IN_STAGE", "SETTLING"]
            if op in self.pre_char_second_pwd:
                expected = ["AUTHED", "LOBBY", "TOWN"]
            self._register_route(
                RouteRecord(
                    opcode=op,
                    opcode_hex=fmt_hex(op),
                    name=name,
                    stage="GAME",
                    router="P12WaveRouter",
                    domain=f"p12.wave{row['wave']}.{sys_name}",
                    system=sys_name,
                    scope="ALL",
                    preparation="ISOLATED" if is_isolated else "SESSION",
                    guards=guards,
                    expected_states=expected,
                    allowed_states=[],
                    is_isolated=is_isolated,
                    is_high_risk_domain=is_town_only and not is_isolated,
                )
            )

    def _compute_bfs_reachability(self) -> None:
        adj: dict[str, list[str]] = collections.defaultdict(list)
        for src, dst, _ in LEGAL_TRANSITIONS:
            adj[src].append(dst)

        queue: collections.deque[tuple[str, list[str]]] = collections.deque([("CONNECTED", ["CONNECTED"])])
        visited: dict[str, list[str]] = {"CONNECTED": ["CONNECTED"]}
        while queue:
            state, path = queue.popleft()
            for nxt in adj.get(state, []):
                if nxt not in visited:
                    new_path = path + [nxt]
                    visited[nxt] = new_path
                    queue.append((nxt, new_path))

        self.shortest_paths = visited
        self.unreachable_states = [s for s in STATES if s not in visited]

    def _deduce_allowed_states(self, route: RouteRecord) -> list[str]:
        if route.is_isolated:
            return []
        g = route.guards
        if route.stage == "GATEWAY":
            if not g.auth:
                return ["CONNECTED", "AUTHED"]
            return ["AUTHED", "LOBBY"]

        allowed: list[str] = []
        for state in ACTIVE_STATES:
            if state == "CONNECTED" and g.auth:
                continue
            if state in ("AUTHED", "LOBBY") and g.character:
                continue
            if state == "STAGE_LOADING" and g.loading_gate:
                continue
            if state in ("IN_STAGE", "SETTLING") and g.scene_town:
                continue
            if state == "TOWN" and g.scene_stage:
                continue
            allowed.append(state)
        return allowed

    def _attack_path(self, from_state: str, opcode_hex: str, label: str, to_state: str) -> list[str]:
        prefix = list(self.shortest_paths.get(from_state, ["CONNECTED", from_state]))
        return prefix + [f"EXPLOIT({opcode_hex} {label}) -> {to_state}"]

    def _evaluate_routes_and_findings(self) -> None:
        finding_seq = 0

        def add_finding(
            violation_type: str,
            severity: str,
            router: str,
            opcode: int | None,
            opcode_hex: str,
            route_name: str,
            from_state: str,
            to_state: str,
            summary: str,
            missing_guards: list[str],
            evidence: str,
        ) -> None:
            nonlocal finding_seq
            finding_seq += 1
            self.findings.append(
                Finding(
                    finding_id=f"L106-{finding_seq:04d}",
                    violation_type=violation_type,
                    severity=severity,
                    router=router,
                    opcode=opcode,
                    opcode_hex=opcode_hex,
                    route_name=route_name,
                    from_state=from_state,
                    to_state=to_state,
                    summary=summary,
                    missing_guards=missing_guards,
                    shortest_attack_path=self._attack_path(from_state, opcode_hex, route_name, to_state),
                    evidence=evidence,
                )
            )

        op_enter = self.constants.get("OP_STAGE_ENTER", 26606)
        op_enter_mid = self.constants.get("OP_STAGE_ENTER_MID", 53775)
        op_clear = self.constants.get("OP_STAGE_CLEAR", 15295)
        op_reward = self.constants.get("OP_STAGE_REWARD", 0x1B1D)
        op_use_skill = self.constants.get("OP_USE_SKILL", 43422)
        op_deadly = self.constants.get("Phase8GameplayRouter.OP_DEADLY_SKILL_MODE", 0x4DF6)
        op_claim = self.constants.get("EconomyPacketRouter.CLAIM", 0x3096)
        op_delete = self.constants.get("EconomyPacketRouter.DELETE", 0x28F6)
        op_enhance = self.constants.get("OP_ECONOMY_ENHANCE", 0xE61E)

        for route in self.routes.values():
            route.allowed_states = self._deduce_allowed_states(route)
            if route.is_isolated or route.stage == "GATEWAY":
                continue

            # Class 1: Unauthenticated stage entry (CONNECTED -> STAGE_LOADING)
            if route.opcode in (op_enter, op_enter_mid) and "CONNECTED" in route.allowed_states:
                route.risk_level = "CRITICAL"
                route.missing_guards.append("auth_guard")
                add_finding(
                    VIOLATION_UNAUTH_STAGE_ENTER,
                    "CRITICAL",
                    route.router,
                    route.opcode,
                    route.opcode_hex,
                    route.name,
                    "CONNECTED",
                    "STAGE_LOADING",
                    "Unauthenticated session can invoke stage entry without completing LogOn/SwitchChannel.",
                    ["auth_guard"],
                    f"{route.router} allows {route.opcode_hex} ({route.name}) from CONNECTED",
                )

            # Class 2: Pre-character auction / enhance (AUTHED/LOBBY -> TOWN)
            is_pre_char_econ = (
                route.opcode == op_enhance
                or route.system == "Market"
                or route.domain in ("economy.enhance", "economy.order", "endgame.Market")
            )
            if is_pre_char_econ and ("AUTHED" in route.allowed_states or "LOBBY" in route.allowed_states):
                route.risk_level = "CRITICAL"
                if "character_guard" not in route.missing_guards:
                    route.missing_guards.append("character_guard")
                from_st = "AUTHED" if "AUTHED" in route.allowed_states else "LOBBY"
                add_finding(
                    VIOLATION_PRE_CHAR_ECONOMY,
                    "CRITICAL",
                    route.router,
                    route.opcode,
                    route.opcode_hex,
                    route.name,
                    from_st,
                    "TOWN",
                    "Pre-character session can invoke auction/enhance economy mutation before character selection.",
                    ["character_guard"],
                    f"{route.router} allows {route.opcode_hex} ({route.name}) in {from_st} without requiresCharacter",
                )

            # Class 3: Town stage clear settlement (TOWN -> SETTLING)
            if route.opcode == op_clear and "TOWN" in route.allowed_states:
                route.risk_level = "HIGH"
                route.missing_guards.append("scene_stage_guard")
                add_finding(
                    VIOLATION_TOWN_STAGE_CLEAR,
                    "HIGH",
                    "StageClearRewards",
                    route.opcode,
                    route.opcode_hex,
                    route.name,
                    "TOWN",
                    "SETTLING",
                    "StageClear (0x3BBF) does not reject TOWN (villageEntry=true) and still emits 0x2245 clear ack.",
                    ["scene_stage_guard"],
                    "StageClearRewards.handle skips settleDungeonClear in villageEntry() but still sends F_STAGE_CLEAR",
                )

            # Class 4: In-stage P12 trade/cash-shop/event (IN_STAGE -> TOWN)
            if (
                route.router == "P12WaveRouter"
                and route.system in P12_TOWN_ONLY_SYSTEMS
                and "IN_STAGE" in route.allowed_states
            ):
                route.risk_level = "HIGH"
                route.missing_guards.extend(["scene_town_guard", "alive_hp_guard"])
                add_finding(
                    VIOLATION_IN_STAGE_P12_ECONOMY,
                    "HIGH",
                    "P12WaveRouter",
                    route.opcode,
                    route.opcode_hex,
                    route.name,
                    "IN_STAGE",
                    "TOWN",
                    f"P12 {route.system} route {route.opcode_hex} ({route.name}) lacks villageEntry()/alive guard and is callable in IN_STAGE.",
                    ["scene_town_guard", "alive_hp_guard"],
                    f"P12WaveRouter/P12WaveHandlers dispatches {route.system}::{route.name} without villageEntry() check",
                )

            # Class 5: In-stage mail claim/delete (IN_STAGE -> TOWN)
            if (
                route.router == "EconomyPacketRouter"
                and route.opcode in (op_claim, op_delete)
                and "IN_STAGE" in route.allowed_states
            ):
                route.risk_level = "HIGH"
                route.missing_guards.extend(["scene_town_guard", "alive_hp_guard"])
                add_finding(
                    VIOLATION_IN_STAGE_MAIL_CLAIM,
                    "HIGH",
                    "EconomyPacketRouter",
                    route.opcode,
                    route.opcode_hex,
                    route.name,
                    "IN_STAGE",
                    "TOWN",
                    f"Mail mutation {route.opcode_hex} ({route.name}) passes town=false (!mailOp) to EconomySession.owner, allowing execution in IN_STAGE/DEAD.",
                    ["scene_town_guard", "alive_hp_guard"],
                    "EconomyPacketRouter.transaction invokes EconomySession.owner(ctx, clientSession, !mailOp, !mailOp)",
                )

            # Class 6: In-stage Phase8 / Phase9 / FeatureShopPurchases (IN_STAGE -> TOWN)
            if (
                route.router in ("Phase8GameplayRouter", "Phase9GameplayRouter", "FeatureShopPurchases")
                and route.is_high_risk_domain
                and "TOWN" in route.expected_states
                and "IN_STAGE" in route.allowed_states
            ):
                route.risk_level = "HIGH"
                route.missing_guards.extend(["scene_town_guard", "alive_hp_guard"])
                add_finding(
                    VIOLATION_IN_STAGE_PHASE8_9_SHOP,
                    "HIGH",
                    route.router,
                    route.opcode,
                    route.opcode_hex,
                    route.name,
                    "IN_STAGE",
                    "TOWN",
                    f"{route.router} route {route.opcode_hex} ({route.name}) lacks villageEntry()/alive guard and is callable from IN_STAGE.",
                    ["scene_town_guard", "alive_hp_guard"],
                    f"{route.router} accepts {route.opcode_hex} ({route.name}) without villageEntry() check",
                )

            # Class 7: Dead-state deadly skill / combat cast / reward claim (IN_STAGE[HP<=0])
            if (
                route.opcode in (op_deadly, op_use_skill, op_reward)
                and not route.guards.alive_hp
            ):
                route.risk_level = "HIGH"
                if "alive_hp_guard" not in route.missing_guards:
                    route.missing_guards.append("alive_hp_guard")
                target_st = "SETTLING" if route.opcode == op_reward else "IN_STAGE"
                add_finding(
                    VIOLATION_DEAD_STATE_COMBAT_REWARD,
                    "HIGH",
                    route.router,
                    route.opcode,
                    route.opcode_hex,
                    route.name,
                    "IN_STAGE",
                    target_st,
                    f"Dead player (combatPlayerHp <= 0) can invoke {route.opcode_hex} ({route.name}) without alive HP guard.",
                    ["alive_hp_guard"],
                    f"{route.router} handles {route.opcode_hex} ({route.name}) without checking combatPlayerHp() > 0",
                )

        # Class 8: ENTRY_IN_PROGRESS state blackhole (STAGE_LOADING -> STAGE_LOADING)
        if self.entry_in_progress_blackhole:
            attack_path = self._attack_path(
                "STAGE_LOADING",
                "0xD20F",
                "StageLifecycleRouter.ENTRY_IN_PROGRESS",
                "STAGE_LOADING",
            )
            self.blackholes.append({
                "id": "BH-ENTRY-IN-PROGRESS",
                "violation_type": VIOLATION_ENTRY_IN_PROGRESS_BLACKHOLE,
                "severity": "HIGH",
                "state": "STAGE_LOADING",
                "router": "StageLifecycleRouter",
                "symbol": "StageLifecycleRouter.ENTRY_IN_PROGRESS",
                "summary": (
                    "ENTRY_IN_PROGRESS lock is only cleared on !entered or normal load completion, "
                    "not on disconnect/abort, trapping the session in STAGE_LOADING."
                ),
                "evidence": self.entry_in_progress_evidence,
                "shortest_attack_path": attack_path,
            })
            add_finding(
                VIOLATION_ENTRY_IN_PROGRESS_BLACKHOLE,
                "HIGH",
                "StageLifecycleRouter",
                op_enter_mid,
                fmt_hex(op_enter_mid),
                "StageLifecycleRouter.ENTRY_IN_PROGRESS",
                "STAGE_LOADING",
                "STAGE_LOADING",
                "Stage entry lock ENTRY_IN_PROGRESS leaks when load does not complete normally, causing permanent entry lockout.",
                ["disconnect_lock_cleanup", "loading_timeout_cleanup"],
                self.entry_in_progress_evidence,
            )

        self.findings.sort(key=lambda f: (SEVERITY_ORDER.get(f.severity, 9), f.violation_type, f.opcode or 0))

    def _build_report(self) -> dict[str, Any]:
        game_routes = [r for r in self.routes.values() if r.stage == "GAME"]
        total_indexed = len(self.routes)
        p12_count = sum(1 for r in game_routes if r.router == "P12WaveRouter")
        core_count = total_indexed - p12_count
        # Baseline denominator: total unique routes in P12 schemas + discovered core routes
        expected_baseline = max(total_indexed, len(self.p12_schemas))
        index_coverage_pct = round((total_indexed / expected_baseline) * 100.0, 2) if expected_baseline else 100.0

        active_game_routes = [r for r in game_routes if not r.is_isolated]
        scene_guarded = sum(1 for r in active_game_routes if r.guards.has_scene_guard())
        alive_guarded = sum(1 for r in active_game_routes if r.guards.alive_hp)
        scene_cov_pct = (
            round((scene_guarded / len(active_game_routes)) * 100.0, 2) if active_game_routes else 0.0
        )
        alive_cov_pct = (
            round((alive_guarded / len(active_game_routes)) * 100.0, 2) if active_game_routes else 0.0
        )
        high_risk_routes = [r for r in self.routes.values() if r.risk_level in ("CRITICAL", "HIGH")]

        # Deduplicated shortcut edges for graph rendering
        shortcut_edge_map: dict[tuple[str, str, str], dict[str, Any]] = {}
        for f in self.findings:
            key = (f.from_state, f.to_state, f.violation_type)
            if key not in shortcut_edge_map:
                shortcut_edge_map[key] = {
                    "from_state": f.from_state,
                    "to_state": f.to_state,
                    "violation_type": f.violation_type,
                    "severity": f.severity,
                    "routers": [f.router],
                    "sample_opcodes": [f.opcode_hex],
                    "count": 1,
                    "shortest_attack_path": f.shortest_attack_path,
                }
            else:
                edge = shortcut_edge_map[key]
                edge["count"] += 1
                if f.router not in edge["routers"]:
                    edge["routers"].append(f.router)
                if f.opcode_hex not in edge["sample_opcodes"] and len(edge["sample_opcodes"]) < 5:
                    edge["sample_opcodes"].append(f.opcode_hex)

        violation_counts = collections.Counter(f.violation_type for f in self.findings)
        router_finding_counts = collections.Counter(f.router for f in self.findings)

        return {
            "tool": "l106_fsm_graph_audit_pr1454",
            "repo_root": str(self.repo_root),
            "summary": {
                "total_indexed_routes": total_indexed,
                "game_routes_count": len(game_routes),
                "gateway_routes_count": total_indexed - len(game_routes),
                "p12_routes_count": p12_count,
                "core_routes_count": core_count,
                "expected_baseline_routes": expected_baseline,
                "index_coverage_pct": index_coverage_pct,
                "scene_guard_coverage_pct": scene_cov_pct,
                "alive_guard_coverage_pct": alive_cov_pct,
                "high_risk_route_count": len(high_risk_routes),
                "findings_count": len(self.findings),
                "blackholes_count": len(self.blackholes),
                "unreachable_states_count": len(self.unreachable_states),
                "violation_counts": dict(sorted(violation_counts.items())),
                "router_finding_counts": dict(sorted(router_finding_counts.items())),
            },
            "global_gates": {
                "gateway_has_auth_gate": self.gateway_has_auth_gate,
                "game_has_auth_gate": self.game_has_auth_gate,
                "game_has_owner_gate": self.game_has_owner_gate,
                "game_has_char_gate": self.game_has_char_gate,
                "game_has_loading_gate": self.game_has_loading_gate,
                "scene_ownership_present": self.scene_ownership_present,
                "pre_character_allowed_count": len(self.pre_char_allowed),
                "loading_allowed_count": len(self.loading_allowed),
                "redline_isolated_count": len(self.redline_opcodes),
            },
            "states": [
                {
                    "name": s,
                    "reachable": s in self.shortest_paths,
                    "shortest_path": self.shortest_paths.get(s, []),
                }
                for s in STATES
            ],
            "legal_transitions": [
                {"from_state": a, "to_state": b, "label": lbl}
                for a, b, lbl in LEGAL_TRANSITIONS
            ],
            "illegal_shortcuts": list(shortcut_edge_map.values()),
            "blackholes": self.blackholes,
            "findings": [f.to_dict() for f in self.findings],
            "routes": [
                r.to_dict()
                for r in sorted(self.routes.values(), key=lambda x: (x.stage, x.opcode))
            ],
        }


def render_dot(report: dict[str, Any]) -> str:
    """Export Graphviz DOT directed graph (green solid legal, red dashed illegal/blackhole)."""
    lines: list[str] = [
        "digraph L106_Session_FSM {",
        '  rankdir=LR;',
        '  node [shape=box, style="rounded,filled", fillcolor="#F5F7FA", fontname="Helvetica"];',
        '  edge [fontname="Helvetica", fontsize=10];',
        "",
        "  // 8 Canonical Session FSM States",
    ]
    blackhole_states = {bh["state"] for bh in report.get("blackholes", [])}
    for st in report["states"]:
        name = st["name"]
        fill = "#FDECEA" if name in blackhole_states else "#EEF6FF"
        color = "#C62828" if name in blackhole_states else "#1E3A8A"
        lines.append(f'  "{name}" [fillcolor="{fill}", color="{color}"];')

    lines.append("")
    lines.append("  // Legal FSM Transitions (Green Solid)")
    for tr in report["legal_transitions"]:
        lbl = tr["label"].replace('"', '\\"')
        lines.append(
            f'  "{tr["from_state"]}" -> "{tr["to_state"]}" '
            f'[label="{lbl}", color="forestgreen", fontcolor="forestgreen", style="solid"];'
        )

    lines.append("")
    lines.append("  // Illegal Shortcut & Blackhole Edges (Red Dashed)")
    for sc in report["illegal_shortcuts"]:
        samples = ",".join(sc["sample_opcodes"][:3])
        lbl = f'{sc["violation_type"]} ({sc["count"]}x: {samples})'.replace('"', '\\"')
        lines.append(
            f'  "{sc["from_state"]}" -> "{sc["to_state"]}" '
            f'[label="{lbl}", color="crimson", fontcolor="crimson", style="dashed", penwidth=2.0];'
        )

    lines.append("}")
    return "\n".join(lines) + "\n"


def render_mermaid(report: dict[str, Any]) -> str:
    """Export Mermaid stateDiagram-v2 directed graph."""
    lines: list[str] = [
        "stateDiagram-v2",
        "  direction LR",
        "  [*] --> CONNECTED",
    ]
    for st in report["states"]:
        lines.append(f'  state "{st["name"]}" as {st["name"]}')

    lines.append("")
    lines.append("  %% Legal FSM Transitions")
    for tr in report["legal_transitions"]:
        lbl = tr["label"].replace(":", " -")
        lines.append(f'  {tr["from_state"]} --> {tr["to_state"]} : [LEGAL] {lbl}')

    lines.append("")
    lines.append("  %% Illegal Shortcut & Blackhole Transitions")
    for sc in report["illegal_shortcuts"]:
        samples = ", ".join(sc["sample_opcodes"][:3])
        lines.append(
            f'  {sc["from_state"]} --> {sc["to_state"]} : '
            f'[ALERT/{sc["severity"]}] {sc["violation_type"]} ({sc["count"]}x {samples})'
        )

    lines.append("  DISCONNECTED --> [*]")
    lines.append("")
    lines.append("  classDef blackhole fill:#FDECEA,stroke:#C62828,stroke-width:2px")
    for bh in report.get("blackholes", []):
        lines.append(f'  class {bh["state"]} blackhole')
    return "\n".join(lines) + "\n"


def render_markdown(report: dict[str, Any]) -> str:
    """Export human-readable Markdown summary of high-risk routes and attack chains."""
    s = report["summary"]
    lines: list[str] = [
        "# L106 Session FSM Static Security Audit Report",
        "",
        "## Summary Metrics",
        "",
        f"- **Total Indexed C2S Routes**: {s['total_indexed_routes']} "
        f"(Game: {s['game_routes_count']}, Gateway: {s['gateway_routes_count']}, "
        f"P12: {s['p12_routes_count']}, Core/Eco/P8/P9: {s['core_routes_count']})",
        f"- **Route Index Coverage**: {s['index_coverage_pct']}%",
        f"- **Scene Guard Coverage**: {s['scene_guard_coverage_pct']}%",
        f"- **Alive HP Guard Coverage**: {s['alive_guard_coverage_pct']}%",
        f"- **High-Risk Exposed Routes**: {s['high_risk_route_count']}",
        f"- **Total Findings**: {s['findings_count']} | **State Blackholes**: {s['blackholes_count']}",
        "",
        "## Detected Illegal Shortcut & Blackhole Categories",
        "",
        "| Violation Type | Severity | From -> To | Count | Sample Opcodes | Shortest Attack Path |",
        "| --- | --- | --- | ---: | --- | --- |",
    ]
    for sc in report["illegal_shortcuts"]:
        chain = " -> ".join(sc["shortest_attack_path"])
        samples = ", ".join(sc["sample_opcodes"])
        lines.append(
            f"| `{sc['violation_type']}` | **{sc['severity']}** | "
            f"`{sc['from_state']} -> {sc['to_state']}` | {sc['count']} | `{samples}` | `{chain}` |"
        )

    if report["blackholes"]:
        lines.extend(["", "## State Blackholes", ""])
        for bh in report["blackholes"]:
            lines.append(f"- **{bh['symbol']}** (`{bh['state']}`): {bh['summary']}")
            lines.append(f"  - Shortest Attack Path: `{' -> '.join(bh['shortest_attack_path'])}`")

    lines.extend(["", "## Top High-Risk Findings (First 50)", ""])
    lines.append("| ID | Severity | Violation | Router | Opcode | Route | Missing Guards |")
    lines.append("| --- | --- | --- | --- | --- | --- | --- |")
    for f in report["findings"][:50]:
        mg = ", ".join(f["missing_guards"])
        lines.append(
            f"| {f['finding_id']} | {f['severity']} | `{f['violation_type']}` | "
            f"`{f['router']}` | `{f['opcode_hex']}` | `{f['route_name']}` | `{mg}` |"
        )
    return "\n".join(lines) + "\n"


def write_outputs(report: dict[str, Any], out_dir: pathlib.Path) -> dict[str, pathlib.Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    json_path = out_dir / "l106_fsm_audit_report.json"
    dot_path = out_dir / "l106_fsm_graph.dot"
    mmd_path = out_dir / "l106_fsm_graph.mmd"
    md_path = out_dir / "l106_high_risk_routes.md"

    json_path.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    dot_path.write_text(render_dot(report), encoding="utf-8")
    mmd_path.write_text(render_mermaid(report), encoding="utf-8")
    md_path.write_text(render_markdown(report), encoding="utf-8")
    return {
        "json": json_path,
        "dot": dot_path,
        "mmd": mmd_path,
        "md": md_path,
    }


def audit_repository(repo_root: pathlib.Path, out_dir: pathlib.Path | None = None) -> dict[str, Any]:
    auditor = StaticFsmAuditor(repo_root)
    report = auditor.run()
    if out_dir is not None:
        write_outputs(report, out_dir)
    return report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="L106 Static Session FSM Graph Auditor for Kritika Zero"
    )
    parser.add_argument(
        "--repo",
        default="server-source",
        help="Path to server-source directory (default: server-source)",
    )
    parser.add_argument(
        "--out-dir",
        default="/tmp/l106_out",
        help="Output directory for JSON/DOT/Mermaid/Markdown reports (default: /tmp/l106_out)",
    )
    args = parser.parse_args(argv)

    repo_root = pathlib.Path(args.repo).resolve()
    if not repo_root.is_dir():
        print(f"[l106] ERROR: repo directory not found: {repo_root}", file=sys.stderr)
        return 2

    out_dir = pathlib.Path(args.out_dir).resolve()
    report = audit_repository(repo_root, out_dir)
    s = report["summary"]
    print(
        f"[l106] Indexed {s['total_indexed_routes']} C2S routes "
        f"(coverage={s['index_coverage_pct']}%, scene_guard={s['scene_guard_coverage_pct']}%, "
        f"high_risk={s['high_risk_route_count']}, findings={s['findings_count']}, "
        f"blackholes={s['blackholes_count']}) -> {out_dir}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
