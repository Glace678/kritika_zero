#!/usr/bin/env python3
# 【模块职责】解析 P12 线协议路由表并扫描 P12 服务守卫矩阵，构建 8 态 FSM 有向图与跨态捷径攻击路径。
# 【上游入口与下游输出】读取 p12_wire_schemas.tsv、OpcodeCatalog.java 与 P12*.java，输出 JSON 审计报告与 DOT 图。
# 【线程模型与不变量】纯只读静态分析，严禁修改任何服务端源码或数据库；去重核心重叠操作码时不遗漏 482 条 P12 计数。
# 【安全修改指南】调整高危系统分类或守卫识别规则后，运行 pytest tools/protocol_auditor/test_l106_fsm_graph_audit.py。

from __future__ import annotations

import argparse
from collections import Counter, deque
import csv
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

FSM_STATES: Tuple[str, ...] = (
    "CONNECTED",
    "AUTHED",
    "LOBBY",
    "IN_TOWN",
    "STAGE_LOADING",
    "IN_STAGE",
    "DEAD",
    "TOWN_ASSET_MUTATION",
)

POSITIVE_REFERENCE_SERVICE = "P12TownBankTeleportService.java"

HIGH_RISK_TOWN_SYSTEMS: Set[str] = {
    "CashShopSystem",
    "EventSystem",
    "CashExchangeSystem",
    "TradeSystem",
    "ContractSystem",
    "LuckyNumbersSystem",
    "InventorySystem",
    "ItemTransformSystem",
    "BettingSystem",
    "GuildSystem",
    "GuildExpeditionSystem",
    "FriendSystem",
    "QuestSystem",
    "DailyTodoSystem",
    "PreventLeavingSystem",
    "TitleSystem",
    "ServantSystem",
    "BankSystem",
    "ShopSystem",
}

HIGH_RISK_ACTOR_OPCODES: Set[int] = {
    0x3BAC,  # UpgradeAbility
    0x7AF6,  # RewardAutoHunting
    0xB95D,  # EquipAbilities
    0x3E07,  # SwapSelectSlot
    0xE411,  # SortSelectSlot
}

TOWN_BANK_TELEPORT_OPCODES: Set[int] = {
    0x2D13,  # BankSystem::UnlockBankItemExpired
    0x5C02,  # ShopSystem::TeleportToVillage
    0xD388,  # ItemTransformSystem::ApplyCashOption
}

INVENTORY_GUARDED_SHOP_OPCODES: Set[int] = {
    0xAFE6,  # ShopSystem::AdoptPet
    0xFA1F,  # ShopSystem::SellItems
}

SYSTEM_OWNER_MAP: Dict[str, str] = {
    "BankSystem": "P12TownBankTeleportService.java",
    "ShopSystem": "P12InventoryTransformService.java",
    "InventorySystem": "P12InventoryTransformService.java",
    "ItemTransformSystem": "P12InventoryTransformService.java",
    "CashExchangeSystem": "P12CashExchange.java",
    "CashShopSystem": "P12CashShop.java",
    "BettingSystem": "P12EconomyService.java",
    "ContractSystem": "P12WaveHandlers.java",
    "LuckyNumbersSystem": "P12WaveHandlers.java",
    "TradeSystem": "P12SocialService.java",
    "FriendSystem": "P12SocialService.java",
    "GuildSystem": "P12SocialService.java",
    "GuildExpeditionSystem": "P12SocialService.java",
    "PartySystem": "P12SocialService.java",
    "PartyMiniGameSystem": "P12SocialService.java",
    "PvpSystem": "P12SocialService.java",
    "RaidSystem": "P12SocialService.java",
    "RankSystem": "P12SocialService.java",
    "ActorSystem": "P12ProgressionMiscService.java",
    "AutoBattleSystem": "P12ProgressionMiscService.java",
    "DailyTodoSystem": "P12ProgressionMiscService.java",
    "QuestSystem": "P12ProgressionMiscService.java",
    "ServantSystem": "P12ProgressionMiscService.java",
    "SpecialAttackSystem": "P12ProgressionMiscService.java",
    "TitleSystem": "P12ProgressionMiscService.java",
    "EventSystem": "P12EventSessionService.java",
    "SessionSystem": "P12EventSessionService.java",
    "PreventLeavingSystem": "P12EventSessionService.java",
    "TutorialSystem": "P12EventSessionService.java",
    "(Root)": "P12EventSessionService.java",
    "ActionSystem": "P12CombatStageService.java",
    "BuffSystem": "P12CombatStageService.java",
    "StageSystem": "P12CombatStageService.java",
    "StatusSystem": "P12CombatStageService.java",
}

VILLAGE_GUARD_RE = re.compile(r"\bvillageEntry\s*\(\s*\)")
HP_GUARD_RE = re.compile(r"\bcombatPlayerHp\s*\(\s*\)")
SECOND_PWD_GUARD_RE = re.compile(r"\bsecondPasswordAuthenticated\s*\(\s*\)")
SECOND_PWD_SETTER_RE = re.compile(r"\bsecondPasswordAuthenticated\s*\([^)]+\)")
CATALOG_CONST_RE = re.compile(r"static\s+final\s+int\s+(\w+)\s*=\s*(0x[0-9A-Fa-f]+|\d+)\s*;")


@dataclass(frozen=True)
class P12Route:
    c2s_op: int
    c2s_hex: str
    s2c_op: int
    wave: int
    system: str
    c2s_msg: str
    s2c_msg: str
    route_mode: str
    owner_service: str


@dataclass(frozen=True)
class ServiceGuardEntry:
    service_file: str
    village_entry_checks: int
    combat_player_hp_checks: int
    second_password_guard_checks: int
    second_password_setter_calls: int
    has_village_guard: bool
    has_alive_hp_guard: bool
    has_second_password_guard: bool
    second_password_setter_only: bool
    is_positive_reference: bool


@dataclass(frozen=True)
class FsmEdge:
    source: str
    target: str
    label: str
    alert: bool
    style: str
    color: str
    c2s_op: Optional[int] = None
    system: str = ""
    owner_service: str = ""
    missing_guards: Tuple[str, ...] = ()


@dataclass(frozen=True)
class ShortcutFinding:
    c2s_op: int
    c2s_hex: str
    wave: int
    system: str
    c2s_msg: str
    route_mode: str
    owner_service: str
    missing_guards: Tuple[str, ...]
    shortcut_edges: Tuple[str, ...]


def resolve_owner_service(c2s_op: int, system: str) -> str:
    if c2s_op in TOWN_BANK_TELEPORT_OPCODES:
        return POSITIVE_REFERENCE_SERVICE
    return SYSTEM_OWNER_MAP.get(system, "P12WaveHandlers.java")


def parse_p12_wire_schemas(tsv_path: Path) -> List[P12Route]:
    routes: List[P12Route] = []
    with tsv_path.open("r", encoding="utf-8", newline="") as handle:
        reader = csv.DictReader(handle, delimiter="\t")
        if reader.fieldnames is None:
            return routes
        op_key = reader.fieldnames[0]
        for row in reader:
            raw_op = (row.get(op_key) or "").strip()
            if not raw_op or raw_op.startswith("#"):
                continue
            c2s_op = int(raw_op, 0)
            s2c_op = int((row.get("s2c_op") or "0").strip(), 0)
            wave = int((row.get("wave") or "0").strip(), 0)
            system = (row.get("system") or "").strip()
            routes.append(
                P12Route(
                    c2s_op=c2s_op,
                    c2s_hex=f"0x{c2s_op:04X}",
                    s2c_op=s2c_op,
                    wave=wave,
                    system=system,
                    c2s_msg=(row.get("c2s_msg") or "").strip(),
                    s2c_msg=(row.get("s2c_msg") or "").strip(),
                    route_mode=(row.get("route_mode") or "").strip(),
                    owner_service=resolve_owner_service(c2s_op, system),
                )
            )
    return routes


def parse_core_opcode_catalog(catalog_path: Path) -> Dict[int, str]:
    if not catalog_path.is_file():
        return {}
    content = catalog_path.read_text(encoding="utf-8")
    catalog: Dict[int, str] = {}
    for match in CATALOG_CONST_RE.finditer(content):
        symbol, raw_val = match.group(1), match.group(2)
        catalog[int(raw_val, 0)] = symbol
    return catalog


def build_unified_route_index(
    p12_routes: Sequence[P12Route],
    core_catalog: Dict[int, str],
) -> Tuple[Dict[int, Dict[str, object]], List[Dict[str, object]]]:
    unified: Dict[int, Dict[str, object]] = {}
    overlaps: List[Dict[str, object]] = []
    for op, symbol in sorted(core_catalog.items()):
        unified[op] = {
            "c2s_op": op,
            "c2s_hex": f"0x{op:04X}",
            "source": "core_game_handler",
            "core_symbol": symbol,
            "also_in_p12": False,
        }
    for route in p12_routes:
        if route.c2s_op in unified:
            entry = unified[route.c2s_op]
            entry["also_in_p12"] = True
            entry["p12_wave"] = route.wave
            entry["p12_system"] = route.system
            entry["p12_c2s_msg"] = route.c2s_msg
            overlaps.append(dict(entry))
            continue
        unified[route.c2s_op] = {
            "c2s_op": route.c2s_op,
            "c2s_hex": route.c2s_hex,
            "source": "p12_wire_schema",
            "wave": route.wave,
            "system": route.system,
            "c2s_msg": route.c2s_msg,
            "route_mode": route.route_mode,
            "owner_service": route.owner_service,
        }
    return unified, overlaps


def scan_p12_guard_matrix(feature_dir: Path) -> Dict[str, ServiceGuardEntry]:
    matrix: Dict[str, ServiceGuardEntry] = {}
    for java_file in sorted(feature_dir.glob("P12*.java")):
        text = java_file.read_text(encoding="utf-8")
        ve_count = len(VILLAGE_GUARD_RE.findall(text))
        hp_count = len(HP_GUARD_RE.findall(text))
        sp_guard_count = len(SECOND_PWD_GUARD_RE.findall(text))
        sp_setter_count = len(SECOND_PWD_SETTER_RE.findall(text))
        matrix[java_file.name] = ServiceGuardEntry(
            service_file=java_file.name,
            village_entry_checks=ve_count,
            combat_player_hp_checks=hp_count,
            second_password_guard_checks=sp_guard_count,
            second_password_setter_calls=sp_setter_count,
            has_village_guard=ve_count > 0,
            has_alive_hp_guard=hp_count > 0,
            has_second_password_guard=sp_guard_count > 0,
            second_password_setter_only=(sp_guard_count == 0 and sp_setter_count > 0),
            is_positive_reference=(java_file.name == POSITIVE_REFERENCE_SERVICE),
        )
    return matrix


def is_high_risk_town_route(route: P12Route) -> bool:
    if route.system in HIGH_RISK_TOWN_SYSTEMS:
        return True
    return route.system == "ActorSystem" and route.c2s_op in HIGH_RISK_ACTOR_OPCODES


def _evaluate_route_guards(
    route: P12Route,
    guard_matrix: Dict[str, ServiceGuardEntry],
) -> Tuple[bool, bool]:
    entry = guard_matrix.get(route.owner_service)
    if entry is None:
        return False, False
    if route.owner_service == "P12InventoryTransformService.java":
        if route.c2s_op in INVENTORY_GUARDED_SHOP_OPCODES:
            return entry.has_village_guard, entry.has_alive_hp_guard
        return False, False
    return entry.has_village_guard, entry.has_alive_hp_guard


def _base_legitimate_edges() -> List[FsmEdge]:
    transitions = (
        ("CONNECTED", "AUTHED", "OP_SWITCH_CHANNEL"),
        ("AUTHED", "LOBBY", "EnterLobby"),
        ("LOBBY", "IN_TOWN", "EnterVillage"),
        ("LOBBY", "STAGE_LOADING", "EnterStageFromLobby"),
        ("IN_TOWN", "STAGE_LOADING", "StartStage"),
        ("STAGE_LOADING", "IN_STAGE", "StageLoadComplete"),
        ("IN_STAGE", "DEAD", "PlayerHpZero"),
        ("IN_STAGE", "IN_TOWN", "ReturnToVillage"),
        ("DEAD", "IN_TOWN", "ReviveToVillage"),
        ("IN_TOWN", "TOWN_ASSET_MUTATION", "GuardedTownAssetOp"),
    )
    return [
        FsmEdge(source=src, target=dst, label=lbl, alert=False, style="solid", color="black")
        for src, dst, lbl in transitions
    ]


def _make_alert_edge(route: P12Route, source: str, missing_guard: str) -> FsmEdge:
    return FsmEdge(
        source=source,
        target="TOWN_ASSET_MUTATION",
        label=f"{route.c2s_hex} {route.system}::{route.c2s_msg}",
        alert=True,
        style="dashed",
        color="red",
        c2s_op=route.c2s_op,
        system=route.system,
        owner_service=route.owner_service,
        missing_guards=(missing_guard,),
    )


def analyze_shortcuts_and_fsm(
    routes: Sequence[P12Route],
    guard_matrix: Dict[str, ServiceGuardEntry],
) -> Tuple[List[FsmEdge], List[ShortcutFinding], List[P12Route]]:
    edges = _base_legitimate_edges()
    findings: List[ShortcutFinding] = []
    guarded_routes: List[P12Route] = []
    for route in routes:
        if not is_high_risk_town_route(route):
            continue
        has_village, has_hp = _evaluate_route_guards(route, guard_matrix)
        missing: List[str] = []
        shortcuts: List[str] = []
        if not has_village:
            missing.append("villageEntry()")
            shortcuts.append("IN_STAGE -> TOWN_ASSET_MUTATION")
            edges.append(_make_alert_edge(route, "IN_STAGE", "villageEntry()"))
        if not has_hp:
            missing.append("combatPlayerHp()")
            shortcuts.append("DEAD -> TOWN_ASSET_MUTATION")
            edges.append(_make_alert_edge(route, "DEAD", "combatPlayerHp()"))
        if not missing:
            guarded_routes.append(route)
            continue
        findings.append(
            ShortcutFinding(
                c2s_op=route.c2s_op,
                c2s_hex=route.c2s_hex,
                wave=route.wave,
                system=route.system,
                c2s_msg=route.c2s_msg,
                route_mode=route.route_mode,
                owner_service=route.owner_service,
                missing_guards=tuple(missing),
                shortcut_edges=tuple(shortcuts),
            )
        )
    return edges, findings, guarded_routes


def find_shortest_attack_path(
    edges: Sequence[FsmEdge],
    start: str = "CONNECTED",
    target: str = "TOWN_ASSET_MUTATION",
    required_alert_source: Optional[str] = None,
) -> Optional[List[str]]:
    adjacency: Dict[str, List[Tuple[str, bool]]] = {}
    for edge in edges:
        if edge.target == target and not edge.alert:
            continue
        if edge.alert and required_alert_source and edge.source != required_alert_source:
            continue
        adjacency.setdefault(edge.source, []).append((edge.target, edge.alert))

    queue: deque[Tuple[str, bool, List[str]]] = deque([(start, False, [start])])
    visited: Set[Tuple[str, bool]] = {(start, False)}
    while queue:
        node, used_alert, path = queue.popleft()
        if node == target and used_alert:
            return path
        for nxt, is_alert in adjacency.get(node, ()):
            nxt_alert = used_alert or is_alert
            key = (nxt, nxt_alert)
            if key in visited:
                continue
            visited.add(key)
            queue.append((nxt, nxt_alert, path + [nxt]))
    return None


def render_dot(edges: Sequence[FsmEdge]) -> str:
    lines = ["digraph L106_P12_FSM {", '  rankdir="LR";']
    for state in FSM_STATES:
        lines.append(f'  "{state}";')
    grouped_alerts: Dict[Tuple[str, str], List[FsmEdge]] = {}
    for edge in edges:
        if edge.alert:
            grouped_alerts.setdefault((edge.source, edge.target), []).append(edge)
            continue
        lines.append(
            f'  "{edge.source}" -> "{edge.target}" '
            f'[label="{edge.label}", color="{edge.color}", style="{edge.style}"];'
        )
    for (src, dst), alert_edges in sorted(grouped_alerts.items()):
        sample = alert_edges[0].label
        label = f"{len(alert_edges)} unguarded P12 routes (e.g. {sample})"
        lines.append(
            f'  "{src}" -> "{dst}" '
            f'[label="{label}", color="red", style="dashed"];'
        )
    lines.append("}")
    return "\n".join(lines) + "\n"


COMMENT_OR_STR_RE = re.compile(r'"(?:\\.|[^"\\])*"|//[^\n]*|/\*[\s\S]*?\*/')
JAVA_CONST_DECL_RE = re.compile(
    r"\b(?:public|private|protected)?\s*static\s+final\s+(?:int|long)\s+([^;]+);"
)
JAVA_CONST_ITEM_RE = re.compile(r"\b([A-Z][A-Z0-9_]*)\s*=\s*(0[xX][0-9a-fA-F_]+|\d[\d_]*)[lL]?")
JAVA_METHOD_HEAD_RE = re.compile(
    r"^[ \t]*(?:(?:public|private|protected|static|final|synchronized)[ \t]+)*"
    r"[A-Za-z_][\w<>., \t\[\]?]*[ \t]+([a-zA-Z_]\w*)\s*\(([^)]*)\)\s*(?:throws\s+[^{]+)?\{",
    re.MULTILINE,
)
TARGET_BIND_RE = re.compile(r"target\.bind\s*\(([\s\S]*?)\)\s*;")
SWITCH_ARROW_RE = re.compile(r"\bcase\s+([A-Za-z0-9_xX]+)\s*->\s*([A-Za-z0-9_.]+)\s*\(")
BOOL_OP_FLAG_RE = re.compile(r"\bboolean\s+(\w+)\s*=\s*([^;]+);")
OWNER_CALL_RE = re.compile(
    r"EconomySession\.owner\s*\(\s*[^,]+,\s*[^,]+,\s*([^,)]+)(?:,\s*([^)]+))?\)"
)
RESOLVE_OWNER_RE = re.compile(r"resolveOwner\s*\(\s*[^,]+,\s*[^,]+,\s*(true|false)\s*\)")
NOT_VILLAGE_RE = re.compile(
    r"!\s*[\w.]+\.villageEntry\s*\(\s*\)|villageEntry\s*\(\s*\)\s*==\s*false"
)
ALIVE_GUARD_RE = re.compile(
    r"\bisSessionAlive\s*\(|\bcombatPlayerHp\s*\(\s*\)\s*(?:>|>=|<=|<|!=|==)"
)
COMBAT_ROOM_RE = re.compile(r"\bstageRoom\s*\(\s*\)\.combat\s*\(")
PHASE9_WIRE_ADD_RE = re.compile(
    r'\badd\s*\(\s*(0[xX][0-9a-fA-F]+|\d+)\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"'
)
SHOP_METHODS: Dict[str, int] = {"onPurchase": 0xC30D, "onExpandInventory": 0x6309}
MAIL_READ_ONLY_OPS: Set[int] = {0xF150, 0x9CCC}
MAIL_SEND_OP = 0x59D4
DEADLY_SKILL_OP = 0x4DF6
PHASE8_LEVEL_REWARD_OPS: Set[int] = {0x1F72, 0x60ED, 0x31BA}
STAGE_CLEAR_C2S_OP = 0x3BBF
STAGE_CLEAR_ACK_OP = 0x2245


@dataclass(frozen=True)
class JavaMethodDef:
    name: str
    params: str
    body: str
    start_line: int


@dataclass(frozen=True)
class ScenePolicyTable:
    by_opcode: Dict[int, str]
    by_route: Dict[str, str]

    def resolve(self, opcode: int, route_name: str = "") -> str:
        if opcode in self.by_opcode:
            return self.by_opcode[opcode]
        if route_name.startswith("combat."):
            return "DUNGEON_ONLY"
        return self.by_route.get(route_name, "ANY")


@dataclass(frozen=True)
class NonP12RouteAudit:
    router: str
    opcode: int
    opcode_hex: str
    handler: str
    group: str
    dispatch_route: str
    dispatch_scene_policy: str
    has_town_guard: bool
    has_alive_guard: bool
    has_not_village_guard: bool
    town_param: str
    vulnerable: bool
    violation_classes: Tuple[str, ...] = ()
    missing_guards: Tuple[str, ...] = ()
    reasons: Tuple[str, ...] = ()


@dataclass(frozen=True)
class StageClearDepthAudit:
    opcode: int
    opcode_hex: str
    ack_opcode: int
    ack_opcode_hex: str
    dispatch_route: str
    dispatch_scene_policy: str
    dispatch_layer_blocked: bool
    handler_depth_ack_gap: bool
    ack_line: Optional[int]
    status: str
    reason: str


def strip_java_comments(source: str) -> str:
    def _repl(match: re.Match[str]) -> str:
        text = match.group(0)
        if text.startswith('"'):
            return text
        return "\n" * text.count("\n")

    return COMMENT_OR_STR_RE.sub(_repl, source)


def parse_java_int_token(token: str, constants: Dict[str, int]) -> Optional[int]:
    raw = token.strip()
    if raw in constants:
        return constants[raw]
    cleaned = raw.replace("_", "")
    if re.fullmatch(r"0[xX][0-9a-fA-F]+", cleaned):
        return int(cleaned, 16)
    if re.fullmatch(r"\d+", cleaned):
        return int(cleaned, 10)
    return None


def parse_java_constants(source: str) -> Dict[str, int]:
    clean = strip_java_comments(source)
    constants: Dict[str, int] = {}
    for decl in JAVA_CONST_DECL_RE.finditer(clean):
        for name, raw_val in JAVA_CONST_ITEM_RE.findall(decl.group(1)):
            val = parse_java_int_token(raw_val, {})
            if val is not None:
                constants[name] = val
    return constants


def _find_matching_delim(text: str, open_idx: int, open_ch: str, close_ch: str) -> int:
    depth = 0
    in_string = False
    escaped = False
    for idx in range(open_idx, len(text)):
        ch = text[idx]
        if in_string:
            escaped = (not escaped) and (ch == "\\")
            in_string = not (ch == '"' and not escaped)
            continue
        if ch == '"':
            in_string = True
            continue
        if ch == open_ch:
            depth += 1
        elif ch == close_ch:
            depth -= 1
            if depth == 0:
                return idx
    return -1


def _find_matching_brace(text: str, open_idx: int) -> int:
    return _find_matching_delim(text, open_idx, "{", "}")


def _find_matching_paren(text: str, open_idx: int) -> int:
    return _find_matching_delim(text, open_idx, "(", ")")


def extract_java_methods(source: str) -> Dict[str, List[JavaMethodDef]]:
    clean = strip_java_comments(source)
    methods: Dict[str, List[JavaMethodDef]] = {}
    for match in JAVA_METHOD_HEAD_RE.finditer(clean):
        name = match.group(1)
        if name in {"if", "for", "while", "switch", "catch", "try", "synchronized"}:
            continue
        brace_pos = match.end() - 1
        end_pos = _find_matching_brace(clean, brace_pos)
        if end_pos < 0:
            continue
        start_line = clean.count("\n", 0, brace_pos) + 1
        body = clean[brace_pos + 1 : end_pos]
        methods.setdefault(name, []).append(JavaMethodDef(name, match.group(2), body, start_line))
    return methods


def _combined_body(methods: Dict[str, List[JavaMethodDef]], name: str) -> str:
    return "\n".join(item.body for item in methods.get(name, ()))


def parse_opcode_catalog_policies(catalog_path: Path) -> ScenePolicyTable:
    if not catalog_path.is_file():
        return ScenePolicyTable(by_opcode={}, by_route={})
    source = catalog_path.read_text(encoding="utf-8")
    constants = parse_java_constants(source)
    methods = extract_java_methods(source)
    by_opcode: Dict[int, str] = {}
    by_route: Dict[str, str] = {}

    op_body = _combined_body(methods, "scenePolicyByOpcode")
    for match in re.finditer(
        r"\bcase\s+([^->;]+?)\s*->\s*ScenePolicy\.(ANY|TOWN_ONLY|DUNGEON_ONLY)\s*;",
        op_body,
    ):
        policy = match.group(2)
        for token in match.group(1).split(","):
            val = parse_java_int_token(token, constants)
            if val is not None:
                by_opcode[val] = policy

    route_body = _combined_body(methods, "scenePolicyByRoute")
    for match in re.finditer(
        r"\bcase\s+([^->;]+?)\s*->\s*ScenePolicy\.(ANY|TOWN_ONLY|DUNGEON_ONLY)\s*;",
        route_body,
    ):
        policy = match.group(2)
        for route_name in re.findall(r'"([^"]+)"', match.group(1)):
            by_route[route_name] = policy
    return ScenePolicyTable(by_opcode=by_opcode, by_route=by_route)


def _parse_target_bindings(source: str, constants: Dict[str, int]) -> List[Dict[str, object]]:
    clean = strip_java_comments(source)
    bindings: List[Dict[str, object]] = []
    for match in TARGET_BIND_RE.finditer(clean):
        args = [part.strip() for part in match.group(1).split(",") if part.strip()]
        if len(args) < 4:
            continue
        group, scope, handler = args[0].strip('"'), args[1], args[2]
        for token in args[3:]:
            op = parse_java_int_token(token, constants)
            if op is not None:
                bindings.append({"group": group, "scope": scope, "handler": handler, "opcode": op})
    return bindings


def _evaluate_op_flags(tx_body: str, constants: Dict[str, int]) -> Dict[str, Set[int]]:
    flags: Dict[str, Set[int]] = {}
    for var_name, expr in BOOL_OP_FLAG_RE.findall(tx_body):
        ops: Set[int] = set()
        for token in re.findall(r"\bop\s*==\s*([A-Za-z0-9_xX]+)", expr):
            val = parse_java_int_token(token, constants)
            if val is not None:
                ops.add(val)
        if ops:
            flags[var_name] = ops
    return flags


def _resolve_tx_town_guard(
    tx_body: str, opcode: int, constants: Dict[str, int]
) -> Tuple[bool, str, str]:
    flags = _evaluate_op_flags(tx_body, constants)
    owner_match = OWNER_CALL_RE.search(tx_body)
    if not owner_match:
        return False, "missing", ""
    town_expr = owner_match.group(1).strip()
    if town_expr == "true":
        return True, "true", town_expr
    if town_expr == "false":
        return False, "false", town_expr
    if town_expr.startswith("!") and town_expr[1:].strip() in flags:
        flag_name = town_expr[1:].strip()
        is_flagged = opcode in flags[flag_name]
        return (not is_flagged), ("false" if is_flagged else "true"), town_expr
    if town_expr in flags:
        is_flagged = opcode in flags[town_expr]
        return is_flagged, ("true" if is_flagged else "false"), town_expr
    return False, town_expr, town_expr


def audit_economy_router(
    economy_path: Path,
    mail_sync_path: Optional[Path],
    bank_sync_path: Optional[Path],
    policies: ScenePolicyTable,
) -> List[NonP12RouteAudit]:
    source = economy_path.read_text(encoding="utf-8")
    constants = parse_java_constants(source)
    methods = extract_java_methods(source)
    tx_body = _combined_body(methods, "transaction")
    mail_methods = (
        extract_java_methods(mail_sync_path.read_text(encoding="utf-8"))
        if mail_sync_path and mail_sync_path.is_file()
        else {}
    )
    bank_body = (
        _combined_body(extract_java_methods(bank_sync_path.read_text(encoding="utf-8")), "handle")
        if bank_sync_path and bank_sync_path.is_file()
        else ""
    )
    claim_owned_body = _combined_body(mail_methods, "claimOwned")
    claim_owned_bypass = bool(
        re.search(r"resolveOwner\s*\([^,]+,[^,]+,\s*false\s*\)", claim_owned_body)
    )

    results: List[NonP12RouteAudit] = []
    for binding in _parse_target_bindings(source, constants):
        op = int(binding["opcode"])
        handler = str(binding["handler"])
        group = str(binding["group"])
        policy = policies.resolve(op, group)
        results.append(
            _audit_economy_binding(
                op, handler, group, policy, tx_body, constants, mail_methods, bank_body, claim_owned_bypass
            )
        )
    return results


def _audit_economy_binding(
    op: int,
    handler: str,
    group: str,
    policy: str,
    tx_body: str,
    constants: Dict[str, int],
    mail_methods: Dict[str, List[JavaMethodDef]],
    bank_body: str,
    claim_owned_bypass: bool,
) -> NonP12RouteAudit:
    if handler == "BankSync::handle":
        bank_ok = bool(re.search(r"EconomySession\.owner\s*\([^,]+,[^,]+,\s*true\s*\)", bank_body))
        return NonP12RouteAudit(
            router="EconomyPacketRouter",
            opcode=op,
            opcode_hex=f"0x{op:04X}",
            handler=handler,
            group=group,
            dispatch_route=group,
            dispatch_scene_policy=policy,
            has_town_guard=bank_ok,
            has_alive_guard=bank_ok,
            has_not_village_guard=False,
            town_param="true" if bank_ok else "false",
            vulnerable=not bank_ok,
            violation_classes=() if bank_ok else ("V5",),
            missing_guards=() if bank_ok else ("villageEntry()", "combatPlayerHp()"),
            reasons=() if bank_ok else ("BankSync missing EconomySession.owner(..., true)",),
        )
    if handler == "MailSync::handle":
        if op in MAIL_READ_ONLY_OPS:
            return NonP12RouteAudit(
                router="EconomyPacketRouter",
                opcode=op,
                opcode_hex=f"0x{op:04X}",
                handler=handler,
                group=group,
                dispatch_route=group,
                dispatch_scene_policy=policy,
                has_town_guard=True,
                has_alive_guard=True,
                has_not_village_guard=False,
                town_param="read_only",
                vulnerable=False,
            )
        send_body = _combined_body(mail_methods, "handleSend")
        match = RESOLVE_OWNER_RE.search(send_body)
        safe = bool(match and match.group(1) == "true")
        return NonP12RouteAudit(
            router="EconomyPacketRouter",
            opcode=op,
            opcode_hex=f"0x{op:04X}",
            handler=handler,
            group=group,
            dispatch_route=group,
            dispatch_scene_policy=policy,
            has_town_guard=safe,
            has_alive_guard=safe,
            has_not_village_guard=False,
            town_param="true" if safe else "false",
            vulnerable=not safe,
            violation_classes=() if safe else ("V5", "V7"),
            missing_guards=() if safe else ("villageEntry()", "combatPlayerHp()"),
            reasons=() if safe else ("MailSync.handleSend missing resolveOwner(..., true)",),
        )

    town_ok, town_param, town_expr = _resolve_tx_town_guard(tx_body, op, constants)
    violations: List[str] = []
    missing: List[str] = []
    reasons: List[str] = []
    if not town_ok:
        violations.extend(["V5", "V7"])
        missing.extend(["villageEntry()", "combatPlayerHp()"])
        reasons.append(
            f"EconomyPacketRouter.transaction passes town={town_param} via {town_expr or 'missing'}"
        )
        if policy != "TOWN_ONLY":
            reasons.append(f"OpcodeCatalog.scenePolicyFor({group})={policy}")
        if op == 0x3096 and claim_owned_bypass:
            reasons.append("MailSync.claimOwned calls resolveOwner(..., false)")
    return NonP12RouteAudit(
        router="EconomyPacketRouter",
        opcode=op,
        opcode_hex=f"0x{op:04X}",
        handler=handler,
        group=group,
        dispatch_route=group,
        dispatch_scene_policy=policy,
        has_town_guard=town_ok,
        has_alive_guard=town_ok,
        has_not_village_guard=False,
        town_param=town_param,
        vulnerable=bool(violations),
        violation_classes=tuple(violations),
        missing_guards=tuple(missing),
        reasons=tuple(reasons),
    )


def _resolve_shop_opcodes(feature_handler_path: Optional[Path]) -> Dict[str, int]:
    mapping = dict(SHOP_METHODS)
    if not feature_handler_path or not feature_handler_path.is_file():
        return mapping
    source = strip_java_comments(feature_handler_path.read_text(encoding="utf-8"))
    constants = parse_java_constants(source)
    for match in re.finditer(r"\bcase\s+([A-Za-z0-9_xX]+)\s*:\s*purchases\.(\w+)\s*\(", source):
        op = parse_java_int_token(match.group(1), constants)
        method_name = match.group(2)
        if op is not None and method_name in SHOP_METHODS:
            mapping[method_name] = op
    return mapping


def _resolve_feature_dispatch_routes(
    router_path: Optional[Path], catalog_constants: Dict[str, int]
) -> Dict[int, str]:
    routes: Dict[int, str] = {}
    if not router_path or not router_path.is_file():
        return routes
    clean = strip_java_comments(router_path.read_text(encoding="utf-8"))
    constants = {**catalog_constants, **parse_java_constants(clean)}
    for match in re.finditer(r'index\.(?:game|positioned)\s*\(\s*"([^"]+)"\s*,([\s\S]*?)\)\s*;', clean):
        route_name = match.group(1)
        for token in re.findall(r"\b(?:OP_[A-Z0-9_]+|0[xX][0-9a-fA-F]+)\b", match.group(2)):
            op = parse_java_int_token(token, constants)
            if op is not None:
                routes[op] = route_name
    return routes


def audit_feature_shop(
    shop_path: Path,
    feature_handler_path: Optional[Path],
    feature_command_router_path: Optional[Path],
    catalog_constants: Dict[str, int],
    policies: ScenePolicyTable,
) -> List[NonP12RouteAudit]:
    shop_methods = extract_java_methods(shop_path.read_text(encoding="utf-8"))
    dispatch_routes = _resolve_feature_dispatch_routes(feature_command_router_path, catalog_constants)
    results: List[NonP12RouteAudit] = []
    for method_name, opcode in _resolve_shop_opcodes(feature_handler_path).items():
        if method_name not in shop_methods:
            continue
        body = _combined_body(shop_methods, method_name)
        dispatch_route = dispatch_routes.get(opcode, "feature.request")
        policy = policies.resolve(opcode, dispatch_route)
        body_village = bool(VILLAGE_GUARD_RE.search(body))
        has_town = (policy == "TOWN_ONLY") or body_village
        has_alive = bool(ALIVE_GUARD_RE.search(body))
        violations: List[str] = []
        missing: List[str] = []
        reasons: List[str] = []
        if not has_town:
            violations.append("V6")
            missing.append("villageEntry()")
            reasons.append(
                f"FeatureShopPurchases.{method_name} 归属 {dispatch_route}({policy}) 且缺失 villageEntry()"
            )
        if not has_alive:
            violations.append("V7")
            missing.append("combatPlayerHp()")
            reasons.append(
                f"FeatureShopPurchases.{method_name} 缺失 combatPlayerHp()/isSessionAlive() 活体守卫"
            )
        results.append(
            NonP12RouteAudit(
                router="FeatureShopPurchases",
                opcode=opcode,
                opcode_hex=f"0x{opcode:04X}",
                handler=f"FeatureShopPurchases::{method_name}",
                group="feature.shop",
                dispatch_route=dispatch_route,
                dispatch_scene_policy=policy,
                has_town_guard=has_town,
                has_alive_guard=has_alive,
                has_not_village_guard=False,
                town_param="true" if has_town else "none",
                vulnerable=bool(violations),
                violation_classes=tuple(violations),
                missing_guards=tuple(missing),
                reasons=tuple(reasons),
            )
        )
    return results


def _parse_phase8_scene_allowed(
    methods: Dict[str, List[JavaMethodDef]], constants: Dict[str, int]
) -> Tuple[Set[int], Set[int]]:
    scene_body = _combined_body(methods, "isSceneAllowed")
    if not scene_body:
        return set(), set()
    town_ops: Set[int] = set()
    not_village_ops: Set[int] = set()

    for match in re.finditer(r"\bif\s*\(", scene_body):
        paren_open = match.end() - 1
        paren_close = _find_matching_paren(scene_body, paren_open)
        if paren_close < 0:
            continue
        cond = scene_body[paren_open + 1 : paren_close]
        rest = scene_body[paren_close + 1 :].lstrip()
        if not rest.startswith("{"):
            continue
        brace_idx = scene_body.find("{", paren_close + 1)
        end_idx = _find_matching_brace(scene_body, brace_idx)
        if end_idx < 0:
            continue
        block = scene_body[brace_idx + 1 : end_idx]
        ops = {
            val
            for token in re.findall(r"\bop\s*==\s*([A-Za-z0-9_xX]+)", cond)
            if (val := parse_java_int_token(token, constants)) is not None
        }
        if not ops:
            continue
        if NOT_VILLAGE_RE.search(block):
            not_village_ops.update(ops)
        elif VILLAGE_GUARD_RE.search(block):
            town_ops.update(ops)

    for match in re.finditer(r"\bcase\s+([^->;]+?)\s*->\s*([^;]+);", scene_body):
        ops = {
            val
            for token in match.group(1).split(",")
            if (val := parse_java_int_token(token, constants)) is not None
        }
        expr = match.group(2)
        if NOT_VILLAGE_RE.search(expr):
            not_village_ops.update(ops)
        elif VILLAGE_GUARD_RE.search(expr):
            town_ops.update(ops)
    return town_ops, not_village_ops


def audit_phase8_router(
    phase8_path: Path,
    level_rewards_path: Optional[Path],
    policies: ScenePolicyTable,
) -> List[NonP12RouteAudit]:
    source = phase8_path.read_text(encoding="utf-8")
    constants = parse_java_constants(source)
    methods = extract_java_methods(source)
    entry_body = _combined_body(methods, "handle")
    uses_scene_allowed = bool(re.search(r"\bisSceneAllowed\s*\(", entry_body))
    scene_town_ops, scene_not_village_ops = (
        _parse_phase8_scene_allowed(methods, constants) if uses_scene_allowed else (set(), set())
    )
    entry_alive = bool(ALIVE_GUARD_RE.search(entry_body))
    level_methods = (
        extract_java_methods(level_rewards_path.read_text(encoding="utf-8"))
        if level_rewards_path and level_rewards_path.is_file()
        else {}
    )
    results: List[NonP12RouteAudit] = []
    seen: Set[int] = set()
    for op_token, target_call in SWITCH_ARROW_RE.findall(entry_body):
        op = parse_java_int_token(op_token, constants)
        if op is None or op in seen:
            continue
        seen.add(op)
        results.append(
            _audit_phase8_branch(
                op,
                target_call,
                methods,
                level_methods,
                scene_town_ops,
                scene_not_village_ops,
                entry_alive,
                policies.resolve(op, ""),
            )
        )
    return results


def _audit_phase8_branch(
    op: int,
    target_call: str,
    methods: Dict[str, List[JavaMethodDef]],
    level_methods: Dict[str, List[JavaMethodDef]],
    scene_town_ops: Set[int],
    scene_not_village_ops: Set[int],
    entry_alive: bool,
    dispatch_policy: str,
) -> NonP12RouteAudit:
    body = (
        _combined_body(level_methods, target_call.split(".")[-1])
        if "." in target_call
        else _combined_body(methods, target_call)
    )
    has_alive = entry_alive or bool(ALIVE_GUARD_RE.search(body))

    if op == DEADLY_SKILL_OP or COMBAT_ROOM_RE.search(body):
        has_not_village = (
            (op in scene_not_village_ops)
            or (dispatch_policy == "DUNGEON_ONLY")
            or bool(NOT_VILLAGE_RE.search(body))
        )
        violations: List[str] = []
        missing: List[str] = []
        reasons: List[str] = []
        if not has_not_village:
            violations.append("V6")
            missing.append("!villageEntry()")
            reasons.append("handleDeadlySkillMode 缺失 !villageEntry() 场景守卫")
        if not has_alive:
            violations.append("V7")
            missing.append("combatPlayerHp()")
            reasons.append("handleDeadlySkillMode 缺失活体守卫 (combatPlayerHp()/isSessionAlive())")
        return NonP12RouteAudit(
            router="Phase8GameplayRouter",
            opcode=op,
            opcode_hex=f"0x{op:04X}",
            handler=target_call,
            group="phase8.combat",
            dispatch_route="phase8.combat",
            dispatch_scene_policy=dispatch_policy,
            has_town_guard=False,
            has_alive_guard=has_alive,
            has_not_village_guard=has_not_village,
            town_param="not_village" if has_not_village else "none",
            vulnerable=bool(violations),
            violation_classes=tuple(violations),
            missing_guards=tuple(missing),
            reasons=tuple(reasons),
        )

    has_town = (
        (op in scene_town_ops)
        or (dispatch_policy == "TOWN_ONLY")
        or bool(VILLAGE_GUARD_RE.search(body))
    )
    violations = []
    missing = []
    reasons = []
    if not has_town:
        violations.append("V6")
        missing.append("villageEntry()")
        reasons.append(f"{target_call} 未受 isSceneAllowed/villageEntry() 覆盖")
        if not has_alive:
            violations.append("V7")
            missing.append("combatPlayerHp()")
            reasons.append(f"{target_call} 缺失 combatPlayerHp()/isSessionAlive() 活体守卫")
    elif op in PHASE8_LEVEL_REWARD_OPS and not has_alive:
        violations.append("V7")
        missing.append("combatPlayerHp()")
        reasons.append(f"{target_call} 缺失 combatPlayerHp()/isSessionAlive() 活体守卫")
    return NonP12RouteAudit(
        router="Phase8GameplayRouter",
        opcode=op,
        opcode_hex=f"0x{op:04X}",
        handler=target_call,
        group="phase8.gameplay",
        dispatch_route="phase8.gameplay",
        dispatch_scene_policy=dispatch_policy,
        has_town_guard=has_town,
        has_alive_guard=has_alive,
        has_not_village_guard=False,
        town_param="true" if has_town else "none",
        vulnerable=bool(violations),
        violation_classes=tuple(violations),
        missing_guards=tuple(missing),
        reasons=tuple(reasons),
    )


def _parse_phase9_wire_shapes(wire_path: Path) -> List[Tuple[int, str, str]]:
    clean = strip_java_comments(wire_path.read_text(encoding="utf-8"))
    shapes: List[Tuple[int, str, str]] = []
    for raw_op, system, name in PHASE9_WIRE_ADD_RE.findall(clean):
        op = parse_java_int_token(raw_op, {})
        if op is not None:
            shapes.append((op, system, name))
    return shapes


def _parse_phase9_town_systems(methods: Dict[str, List[JavaMethodDef]]) -> Set[str]:
    body = _combined_body(methods, "isTownOnlySystem")
    systems: Set[str] = set()
    for match in re.finditer(r"\bcase\s+([^->;]+?)\s*->\s*true\s*;", body):
        systems.update(re.findall(r'"([^"]+)"', match.group(1)))
    if not systems:
        for match in re.finditer(r'"([^"]+)"', body):
            systems.add(match.group(1))
    return systems


def audit_phase9_router(
    phase9_path: Path,
    phase9_wire_path: Optional[Path],
    policies: ScenePolicyTable,
) -> Tuple[List[NonP12RouteAudit], Dict[str, object]]:
    methods = extract_java_methods(phase9_path.read_text(encoding="utf-8"))
    handle_body = _combined_body(methods, "handle")
    handle_checks_town = bool(VILLAGE_GUARD_RE.search(handle_body)) and bool(
        re.search(r"\bisTownOnlyOpcode\s*\(", handle_body)
    )
    global_alive_guard = bool(ALIVE_GUARD_RE.search(handle_body))
    town_only_systems = _parse_phase9_town_systems(methods)

    shapes = (
        _parse_phase9_wire_shapes(phase9_wire_path)
        if phase9_wire_path and phase9_wire_path.is_file()
        else []
    )
    results: List[NonP12RouteAudit] = []
    omitted_systems: Set[str] = set()
    for op, system, name in shapes:
        dispatch_route = f"endgame.{system}"
        policy = policies.resolve(op, dispatch_route)
        router_town_ok = handle_checks_town and (system in town_only_systems)
        has_town = router_town_ok or (policy == "TOWN_ONLY")
        violations: List[str] = []
        missing: List[str] = []
        reasons: List[str] = []
        if not has_town:
            omitted_systems.add(system)
            violations.append("V6")
            missing.append("villageEntry()")
            reasons.append(
                f"Phase9GameplayRouter.isTownOnlySystem 遗漏 {dispatch_route} ({name})"
            )
            if not global_alive_guard:
                violations.append("V7")
                missing.append("combatPlayerHp()")
                reasons.append("Phase9GameplayRouter.handle 缺失全局活体守卫")
        results.append(
            NonP12RouteAudit(
                router="Phase9GameplayRouter",
                opcode=op,
                opcode_hex=f"0x{op:04X}",
                handler=f"Phase9GameplayRouter::{system}.{name}",
                group=dispatch_route,
                dispatch_route=dispatch_route,
                dispatch_scene_policy=policy,
                has_town_guard=has_town,
                has_alive_guard=global_alive_guard,
                has_not_village_guard=False,
                town_param="true" if has_town else "none",
                vulnerable=bool(violations),
                violation_classes=tuple(violations),
                missing_guards=tuple(missing),
                reasons=tuple(reasons),
            )
        )
    meta: Dict[str, object] = {
        "town_only_systems": sorted(town_only_systems),
        "omitted_systems": sorted(omitted_systems),
        "has_global_alive_guard": global_alive_guard,
        "global_alive_gap": not global_alive_guard,
    }
    return results, meta


def _has_positive_village_check(cond: str) -> bool:
    for match in VILLAGE_GUARD_RE.finditer(cond):
        prefix = cond[: match.start()]
        if re.search(r"!\s*[\w.]*$", prefix):
            continue
        suffix = cond[match.end() :].lstrip()
        if re.match(r"==\s*false\b", suffix):
            continue
        return True
    return False


def audit_stage_clear_rewards(
    stage_clear_path: Path,
    policies: ScenePolicyTable,
) -> StageClearDepthAudit:
    source = stage_clear_path.read_text(encoding="utf-8")
    methods = extract_java_methods(source)
    handle_defs = methods.get("handle", [])
    policy = policies.resolve(STAGE_CLEAR_C2S_OP, "stage.clear")
    dispatch_blocked = policy == "DUNGEON_ONLY"

    if not handle_defs:
        return StageClearDepthAudit(
            opcode=STAGE_CLEAR_C2S_OP,
            opcode_hex=f"0x{STAGE_CLEAR_C2S_OP:04X}",
            ack_opcode=STAGE_CLEAR_ACK_OP,
            ack_opcode_hex=f"0x{STAGE_CLEAR_ACK_OP:04X}",
            dispatch_route="stage.clear",
            dispatch_scene_policy=policy,
            dispatch_layer_blocked=dispatch_blocked,
            handler_depth_ack_gap=False,
            ack_line=None,
            status="missing_handler",
            reason="StageClearRewards.handle not found",
        )

    handle_def = handle_defs[0]
    body = handle_def.body
    ack_pattern = re.compile(
        r"sendPacket\s*\([^;]*(?:F_STAGE_CLEAR|0x2245|8773)[^;]*\)"
    )

    depth = 0
    in_string = False
    escaped = False
    top_level_ack_line: Optional[int] = None
    has_town_early_return = False

    idx = 0
    while idx < len(body):
        ch = body[idx]
        if in_string:
            escaped = (not escaped) and (ch == "\\")
            in_string = not (ch == '"' and not escaped)
            idx += 1
            continue
        if ch == '"':
            in_string = True
            idx += 1
            continue
        if ch == "{":
            depth += 1
            idx += 1
            continue
        if ch == "}":
            depth = max(0, depth - 1)
            idx += 1
            continue
        if depth == 0:
            if_head = re.match(r"if\s*\(", body[idx:])
            if if_head and top_level_ack_line is None:
                paren_open = idx + if_head.end() - 1
                paren_close = _find_matching_paren(body, paren_open)
                if paren_close > paren_open:
                    cond = body[paren_open + 1 : paren_close]
                    after = paren_close + 1
                    while after < len(body) and body[after].isspace():
                        after += 1
                    if after < len(body) and body[after] == "{":
                        block_close = _find_matching_brace(body, after)
                        if block_close > after:
                            block_text = body[after + 1 : block_close]
                            if _has_positive_village_check(cond) and re.search(
                                r"\breturn\s*;", block_text
                            ):
                                has_town_early_return = True
                            idx = block_close + 1
                            continue
                    else:
                        inline_ret = re.match(r"return\s*;", body[after:])
                        if inline_ret:
                            if _has_positive_village_check(cond):
                                has_town_early_return = True
                            idx = after + inline_ret.end()
                            continue
            ack_match = ack_pattern.match(body[idx:])
            if ack_match and top_level_ack_line is None:
                top_level_ack_line = handle_def.start_line + body.count("\n", 0, idx)
        idx += 1

    depth_gap = (top_level_ack_line is not None) and (not has_town_early_return)
    if depth_gap and dispatch_blocked:
        status = "dispatch_blocked_handler_depth_ack_gap"
        reason = f"分发层已拦截、处理器纵深回包缺口（L{top_level_ack_line} 仍发 0x2245）"
    elif depth_gap:
        status = "unguarded_stage_clear_ack"
        reason = f"分发层未拦截且处理器 L{top_level_ack_line} 城镇态仍发 0x2245"
    else:
        status = "safe"
        reason = "StageClearRewards.handle 已在城镇态阻断 0x2245 ACK"

    return StageClearDepthAudit(
        opcode=STAGE_CLEAR_C2S_OP,
        opcode_hex=f"0x{STAGE_CLEAR_C2S_OP:04X}",
        ack_opcode=STAGE_CLEAR_ACK_OP,
        ack_opcode_hex=f"0x{STAGE_CLEAR_ACK_OP:04X}",
        dispatch_route="stage.clear",
        dispatch_scene_policy=policy,
        dispatch_layer_blocked=dispatch_blocked,
        handler_depth_ack_gap=depth_gap,
        ack_line=top_level_ack_line,
        status=status,
        reason=reason,
    )


def audit_non_p12_routes(repo_root: Path) -> Dict[str, object]:
    java_root = repo_root / "server-source/src/main/java/org/jfzr"
    catalog_path = java_root / "handler/OpcodeCatalog.java"
    policies = parse_opcode_catalog_policies(catalog_path)
    catalog_constants = (
        parse_java_constants(catalog_path.read_text(encoding="utf-8"))
        if catalog_path.is_file()
        else {}
    )

    economy_routes: List[NonP12RouteAudit] = []
    economy_path = java_root / "economy/EconomyPacketRouter.java"
    if economy_path.is_file():
        economy_routes = audit_economy_router(
            economy_path,
            java_root / "economy/MailSync.java",
            java_root / "economy/BankSync.java",
            policies,
        )

    shop_routes: List[NonP12RouteAudit] = []
    shop_path = java_root / "feature/FeatureShopPurchases.java"
    if shop_path.is_file():
        shop_routes = audit_feature_shop(
            shop_path,
            java_root / "feature/FeatureHandler.java",
            java_root / "handler/FeatureCommandRouter.java",
            catalog_constants,
            policies,
        )

    phase8_routes: List[NonP12RouteAudit] = []
    phase8_path = java_root / "feature/Phase8GameplayRouter.java"
    if phase8_path.is_file():
        phase8_routes = audit_phase8_router(
            phase8_path,
            java_root / "feature/LevelRewardActions.java",
            policies,
        )

    phase9_routes: List[NonP12RouteAudit] = []
    phase9_meta: Dict[str, object] = {
        "town_only_systems": [],
        "omitted_systems": [],
        "has_global_alive_guard": False,
        "global_alive_gap": False,
    }
    phase9_path = java_root / "feature/Phase9GameplayRouter.java"
    if phase9_path.is_file():
        phase9_routes, phase9_meta = audit_phase9_router(
            phase9_path,
            java_root / "protocol/Phase9Wire.java",
            policies,
        )

    stage_clear_audit: Optional[StageClearDepthAudit] = None
    stage_clear_path = java_root / "handler/StageClearRewards.java"
    if stage_clear_path.is_file():
        stage_clear_audit = audit_stage_clear_rewards(stage_clear_path, policies)

    all_routes = [*economy_routes, *shop_routes, *phase8_routes, *phase9_routes]
    vulnerable_routes = [route for route in all_routes if route.vulnerable]
    stage_clear_gap_count = 1 if (stage_clear_audit and stage_clear_audit.handler_depth_ack_gap) else 0

    return {
        "summary": {
            "total_indexed": len(all_routes),
            "high_risk_gap_count": len(vulnerable_routes),
            "safe_route_count": len(all_routes) - len(vulnerable_routes),
            "stage_clear_depth_gap_count": stage_clear_gap_count,
            "phase9_global_alive_gap": bool(phase9_meta["global_alive_gap"]),
            "vulnerable_by_router": {
                "EconomyPacketRouter": sum(r.vulnerable for r in economy_routes),
                "FeatureShopPurchases": sum(r.vulnerable for r in shop_routes),
                "Phase8GameplayRouter": sum(r.vulnerable for r in phase8_routes),
                "Phase9GameplayRouter": sum(r.vulnerable for r in phase9_routes),
            },
        },
        "phase9_meta": phase9_meta,
        "stage_clear_depth_audit": asdict(stage_clear_audit) if stage_clear_audit else None,
        "routes": [asdict(route) for route in all_routes],
        "vulnerable_routes": [asdict(route) for route in vulnerable_routes],
    }


def run_audit(repo_root: Path) -> Dict[str, object]:
    tsv_path = repo_root / "server-source/src/main/resources/p12_wire_schemas.tsv"
    feature_dir = repo_root / "server-source/src/main/java/org/jfzr/feature"
    catalog_path = repo_root / "server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java"

    p12_routes = parse_p12_wire_schemas(tsv_path)
    core_catalog = parse_core_opcode_catalog(catalog_path)
    unified_index, core_overlaps = build_unified_route_index(p12_routes, core_catalog)
    guard_matrix = scan_p12_guard_matrix(feature_dir)
    fsm_edges, findings, guarded_routes = analyze_shortcuts_and_fsm(p12_routes, guard_matrix)
    non_p12 = audit_non_p12_routes(repo_root)
    non_p12_summary = non_p12["summary"]

    shortest_stage = find_shortest_attack_path(fsm_edges, required_alert_source="IN_STAGE")
    shortest_dead = find_shortest_attack_path(fsm_edges, required_alert_source="DEAD")
    by_system = Counter(f.system for f in findings)
    by_service = Counter(f.owner_service for f in findings)

    return {
        "summary": {
            "p12_route_count": len(p12_routes),
            "core_catalog_count": len(core_catalog),
            "core_overlap_count": len(core_overlaps),
            "unified_route_count": len(unified_index),
            "p12_service_file_count": len(guard_matrix),
            "positive_reference_service": POSITIVE_REFERENCE_SERVICE,
            "guarded_town_route_count": len(guarded_routes),
            "high_risk_shortcut_count": len(findings),
            "alert_edge_count": sum(1 for edge in fsm_edges if edge.alert),
            "findings_by_system": dict(sorted(by_system.items())),
            "findings_by_service": dict(sorted(by_service.items())),
            "non_p12_high_risk_gap_count": non_p12_summary["high_risk_gap_count"],
            "stage_clear_depth_gap_count": non_p12_summary["stage_clear_depth_gap_count"],
            "phase9_global_alive_gap": non_p12_summary["phase9_global_alive_gap"],
        },
        "fsm_states": list(FSM_STATES),
        "shortest_attack_paths": {
            "in_stage_shortcut": shortest_stage,
            "dead_shortcut": shortest_dead,
        },
        "core_overlaps": core_overlaps,
        "guard_matrix": {name: asdict(entry) for name, entry in sorted(guard_matrix.items())},
        "guarded_routes": [asdict(route) for route in guarded_routes],
        "findings": [asdict(finding) for finding in findings],
        "fsm_edges": [asdict(edge) for edge in fsm_edges],
        "non_p12_audit": non_p12,
    }


def _parse_args(argv: Optional[Iterable[str]] = None) -> argparse.Namespace:
    default_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(
        description="L106 P12 guard matrix & FSM cross-state shortcut auditor"
    )
    parser.add_argument("--repo-root", type=Path, default=default_root)
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--dot-output", type=Path, default=None)
    return parser.parse_args(list(argv) if argv is not None else None)


def main(argv: Optional[Iterable[str]] = None) -> int:
    args = _parse_args(argv)
    report = run_audit(args.repo_root)
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    else:
        print(json.dumps(report["summary"], ensure_ascii=False, indent=2))
    if args.dot_output is not None:
        args.dot_output.parent.mkdir(parents=True, exist_ok=True)
        edges = [FsmEdge(**edge) for edge in report["fsm_edges"]]
        args.dot_output.write_text(render_dot(edges), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
