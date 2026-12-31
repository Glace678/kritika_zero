#!/usr/bin/env python3
# 【模块职责】解析 P12 线协议路由表并扫描 P12 分发层与服务层双层守卫矩阵，构建 8 态 FSM 有向图与跨态捷径攻击路径。
# 【上游入口与下游输出】读取 p12_wire_schemas.tsv、P12WaveRouter.java、OpcodeCatalog.java 与 P12*.java，输出 JSON 报告、DOT 与 Mermaid 图。
# 【线程模型与不变量】纯只读静态分析，严禁修改任何服务端源码或数据库；动态读取 TSV 路由数，严禁硬编码路由总数。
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
POSITIVE_REFERENCE_SERVICES: Tuple[str, ...] = (
    "P12TownBankTeleportService.java",
    "P12InventoryTransformService.java",
)

TIER_FULL_DUAL_GUARD = "FULL_DUAL_GUARD"
TIER_SCENE_ONLY_MISSING_ALIVE = "SCENE_ONLY_MISSING_ALIVE"
TIER_MISSING_BOTH = "MISSING_BOTH_SCENE_AND_ALIVE"
TIER_DUNGEON_SCENE_ONLY = "DUNGEON_SCENE_ONLY"
TIER_UNGUARDED_NON_HIGH_RISK = "UNGUARDED_NON_HIGH_RISK"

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
INT_LITERAL_RE = re.compile(r"0x[0-9A-Fa-f]+|\b\d+\b")
QUOTED_SYSTEM_RE = re.compile(r'"([A-Za-z0-9_()]+)"')
OP_CONST_RE = re.compile(r"static\s+final\s+int\s+(OP_\w+)\s*=\s*(0x[0-9A-Fa-f]+|\d+)\s*;")
METHOD_DEF_RE = re.compile(r"(?:private|public)\s+static\s+[\w<>\[\], ?]+\s+(\w+)\s*\([^)]*\)\s*\{")
OPCODE_IF_RE = re.compile(r"if\s*\(\s*opcode\s*==\s*(OP_\w+)\s*\)\s*\{")


@dataclass(frozen=True)
class P12DispatcherPolicy:
    redline_opcodes: Tuple[int, ...] = ()
    direct_owned_overlap_opcodes: Tuple[int, ...] = ()
    router_town_only_wave2_systems: Tuple[str, ...] = ()
    catalog_town_only_wave2_systems: Tuple[str, ...] = ()
    effective_town_only_wave2_systems: Tuple[str, ...] = ()
    wave1_dungeon_only_guarded: bool = False
    router_has_alive_hp_guard: bool = False


@dataclass(frozen=True)
class RouteGuardStatus:
    c2s_op: int
    c2s_hex: str
    wave: int
    system: str
    c2s_msg: str
    route_mode: str
    owner_service: str
    is_high_risk: bool
    dispatcher_scene_policy: str
    handler_scene_guard: bool
    effective_scene_guard: bool
    alive_hp_guard: bool
    guard_tier: str
    missing_guards: Tuple[str, ...]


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
    dispatcher_scene_policy: str = "ANY"
    handler_scene_guard: bool = False
    alive_hp_guard: bool = False
    guard_tier: str = TIER_MISSING_BOTH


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


def _extract_balanced_block(text: str, open_idx: int, open_ch: str = "{", close_ch: str = "}") -> str:
    if open_idx < 0 or open_idx >= len(text) or text[open_idx] != open_ch:
        return ""
    depth = 0
    for idx in range(open_idx, len(text)):
        ch = text[idx]
        if ch == open_ch:
            depth += 1
        elif ch == close_ch:
            depth -= 1
            if depth == 0:
                return text[open_idx + 1 : idx]
    return ""


def _extract_method_body(text: str, method_name: str) -> str:
    pattern = re.compile(rf"\b{re.escape(method_name)}\s*\([^)]*\)\s*\{{")
    match = pattern.search(text)
    if match is None:
        return ""
    return _extract_balanced_block(text, match.end() - 1)


def _extract_town_only_systems(method_body: str) -> Tuple[str, ...]:
    if not method_body:
        return ()
    true_branch = method_body.split("-> true")[0] if "-> true" in method_body else method_body
    systems = sorted({s for s in QUOTED_SYSTEM_RE.findall(true_branch) if s.endswith("System")})
    return tuple(systems)


def _extract_int_collection(text: str, pattern: str, open_ch: str, close_ch: str) -> Tuple[int, ...]:
    match = re.search(pattern, text)
    if match is None:
        return ()
    block = _extract_balanced_block(text, match.end() - 1, open_ch, close_ch)
    values = sorted({int(tok, 0) for tok in INT_LITERAL_RE.findall(block)})
    return tuple(values)


def parse_p12_dispatcher_policy(feature_dir: Path, catalog_path: Path) -> P12DispatcherPolicy:
    router_path = feature_dir / "P12WaveRouter.java"
    router_text = router_path.read_text(encoding="utf-8") if router_path.is_file() else ""
    catalog_text = catalog_path.read_text(encoding="utf-8") if catalog_path.is_file() else ""

    redline_ops = _extract_int_collection(router_text, r"REDLINE_LIST\s*=\s*\{", "{", "}")
    direct_ops = _extract_int_collection(router_text, r"DIRECT_OWNED_OVERLAP\s*=\s*Set\.of\s*\(", "(", ")")
    router_w2 = _extract_town_only_systems(_extract_method_body(router_text, "isTownOnlyWave2System"))
    catalog_w2 = _extract_town_only_systems(_extract_method_body(catalog_text, "isTownOnlyP12Wave2System"))
    effective_w2 = tuple(sorted(set(router_w2) | set(catalog_w2)))

    router_scene_body = _extract_method_body(router_text, "isSceneAllowed")
    catalog_scene_body = _extract_method_body(catalog_text, "scenePolicyForP12Binary")
    wave1_guarded = (
        ("wave() == 1" in router_scene_body and "villageEntry()" in router_scene_body)
        or ("wave() == 1" in catalog_scene_body and "DUNGEON_ONLY" in catalog_scene_body)
    )
    return P12DispatcherPolicy(
        redline_opcodes=redline_ops,
        direct_owned_overlap_opcodes=direct_ops,
        router_town_only_wave2_systems=router_w2,
        catalog_town_only_wave2_systems=catalog_w2,
        effective_town_only_wave2_systems=effective_w2,
        wave1_dungeon_only_guarded=wave1_guarded,
        router_has_alive_hp_guard=bool(HP_GUARD_RE.search(router_text)),
    )


def filter_active_p12_routes(
    routes: Sequence[P12Route],
    policy: P12DispatcherPolicy,
) -> Tuple[List[P12Route], List[P12Route]]:
    excluded_ops = set(policy.redline_opcodes) | set(policy.direct_owned_overlap_opcodes)
    active: List[P12Route] = []
    excluded: List[P12Route] = []
    for route in routes:
        if route.c2s_op in excluded_ops:
            excluded.append(route)
        else:
            active.append(route)
    return active, excluded


def scan_inventory_transform_guarded_opcodes(
    feature_dir: Path,
    guard_matrix: Dict[str, ServiceGuardEntry],
) -> Set[int]:
    inv_entry = guard_matrix.get("P12InventoryTransformService.java")
    if inv_entry is None or not (inv_entry.has_village_guard and inv_entry.has_alive_hp_guard):
        return set()
    inv_path = feature_dir / "P12InventoryTransformService.java"
    if not inv_path.is_file():
        return set(INVENTORY_GUARDED_SHOP_OPCODES)
    text = inv_path.read_text(encoding="utf-8")
    op_consts = {m.group(1): int(m.group(2), 0) for m in OP_CONST_RE.finditer(text)}
    if not op_consts:
        return set(INVENTORY_GUARDED_SHOP_OPCODES)

    pet_entry = guard_matrix.get("P12PetTransformBridge.java")
    pet_guarded = bool(pet_entry and pet_entry.has_village_guard and pet_entry.has_alive_hp_guard)
    guarded_methods: Set[str] = set()
    for match in METHOD_DEF_RE.finditer(text):
        body = _extract_balanced_block(text, match.end() - 1)
        if "isOnlineTownAlive(" in body or (pet_guarded and "P12PetTransformBridge." in body):
            guarded_methods.add(match.group(1))

    guarded_ops: Set[int] = set()
    transform_helper = _extract_method_body(text, "isTownAliveItemTransform")
    item_transform_body = _extract_method_body(text, "handleItemTransform")
    if "isTownAliveItemTransform(" in item_transform_body and "isOnlineTownAlive(" in item_transform_body:
        for name in re.findall(r"\bOP_\w+\b", transform_helper):
            if name in op_consts:
                guarded_ops.add(op_consts[name])

    for match in OPCODE_IF_RE.finditer(text):
        op_name = match.group(1)
        if op_name not in op_consts:
            continue
        block = _extract_balanced_block(text, match.end() - 1)
        direct_guard = "isOnlineTownAlive(" in block or (pet_guarded and "P12PetTransformBridge." in block)
        delegated_guard = any(f"{m}(" in block for m in guarded_methods)
        if direct_guard or delegated_guard:
            guarded_ops.add(op_consts[op_name])
    return guarded_ops


def resolve_dispatcher_scene_policy(route: P12Route, policy: P12DispatcherPolicy) -> str:
    if route.wave == 1 and policy.wave1_dungeon_only_guarded:
        return "DUNGEON_ONLY"
    if route.wave == 2 and route.system in policy.effective_town_only_wave2_systems:
        return "TOWN_ONLY"
    return "ANY"


def is_high_risk_town_route(route: P12Route) -> bool:
    if route.system in HIGH_RISK_TOWN_SYSTEMS:
        return True
    return route.system == "ActorSystem" and route.c2s_op in HIGH_RISK_ACTOR_OPCODES


def _evaluate_route_guards(
    route: P12Route,
    guard_matrix: Dict[str, ServiceGuardEntry],
    inventory_guarded_ops: Optional[Set[int]] = None,
) -> Tuple[bool, bool]:
    entry = guard_matrix.get(route.owner_service)
    if entry is None:
        return False, False
    if route.owner_service == "P12InventoryTransformService.java":
        allowed_ops = INVENTORY_GUARDED_SHOP_OPCODES if inventory_guarded_ops is None else inventory_guarded_ops
        if route.c2s_op in allowed_ops:
            return entry.has_village_guard, entry.has_alive_hp_guard
        return False, False
    return entry.has_village_guard, entry.has_alive_hp_guard


def _classify_guard_tier(
    route: P12Route,
    is_high_risk: bool,
    effective_scene_guard: bool,
    alive_hp_guard: bool,
) -> str:
    if route.wave == 1:
        if effective_scene_guard and alive_hp_guard:
            return TIER_FULL_DUAL_GUARD
        return TIER_DUNGEON_SCENE_ONLY if effective_scene_guard else TIER_UNGUARDED_NON_HIGH_RISK
    if effective_scene_guard and alive_hp_guard:
        return TIER_FULL_DUAL_GUARD
    if effective_scene_guard:
        return TIER_SCENE_ONLY_MISSING_ALIVE
    return TIER_MISSING_BOTH if is_high_risk else TIER_UNGUARDED_NON_HIGH_RISK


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


def _build_route_status_and_finding(
    route: P12Route,
    guard_matrix: Dict[str, ServiceGuardEntry],
    policy: P12DispatcherPolicy,
    inventory_guarded_ops: Optional[Set[int]],
) -> Tuple[RouteGuardStatus, Optional[ShortcutFinding], List[FsmEdge]]:
    high_risk = is_high_risk_town_route(route)
    disp_policy = resolve_dispatcher_scene_policy(route, policy)
    handler_scene, handler_hp = _evaluate_route_guards(route, guard_matrix, inventory_guarded_ops)
    effective_scene = disp_policy != "ANY" or handler_scene
    alive_hp = policy.router_has_alive_hp_guard or handler_hp
    tier = _classify_guard_tier(route, high_risk, effective_scene, alive_hp)

    missing: List[str] = []
    shortcuts: List[str] = []
    alert_edges: List[FsmEdge] = []
    if high_risk:
        if not effective_scene:
            missing.append("villageEntry()")
            shortcuts.append("IN_STAGE -> TOWN_ASSET_MUTATION")
            alert_edges.append(_make_alert_edge(route, "IN_STAGE", "villageEntry()"))
        if not alive_hp:
            missing.append("combatPlayerHp()")
            shortcuts.append("DEAD -> TOWN_ASSET_MUTATION")
            alert_edges.append(_make_alert_edge(route, "DEAD", "combatPlayerHp()"))

    status = RouteGuardStatus(
        c2s_op=route.c2s_op,
        c2s_hex=route.c2s_hex,
        wave=route.wave,
        system=route.system,
        c2s_msg=route.c2s_msg,
        route_mode=route.route_mode,
        owner_service=route.owner_service,
        is_high_risk=high_risk,
        dispatcher_scene_policy=disp_policy,
        handler_scene_guard=handler_scene,
        effective_scene_guard=effective_scene,
        alive_hp_guard=alive_hp,
        guard_tier=tier,
        missing_guards=tuple(missing),
    )
    if not high_risk or not missing:
        return status, None, alert_edges
    finding = ShortcutFinding(
        c2s_op=route.c2s_op,
        c2s_hex=route.c2s_hex,
        wave=route.wave,
        system=route.system,
        c2s_msg=route.c2s_msg,
        route_mode=route.route_mode,
        owner_service=route.owner_service,
        missing_guards=tuple(missing),
        shortcut_edges=tuple(shortcuts),
        dispatcher_scene_policy=disp_policy,
        handler_scene_guard=handler_scene,
        alive_hp_guard=alive_hp,
        guard_tier=tier,
    )
    return status, finding, alert_edges


def analyze_shortcuts_and_fsm(
    routes: Sequence[P12Route],
    guard_matrix: Dict[str, ServiceGuardEntry],
    dispatcher_policy: Optional[P12DispatcherPolicy] = None,
    inventory_guarded_ops: Optional[Set[int]] = None,
) -> Tuple[List[FsmEdge], List[ShortcutFinding], List[P12Route], List[RouteGuardStatus]]:
    policy = dispatcher_policy or P12DispatcherPolicy()
    edges = _base_legitimate_edges()
    findings: List[ShortcutFinding] = []
    guarded_routes: List[P12Route] = []
    route_statuses: List[RouteGuardStatus] = []
    for route in routes:
        status, finding, alert_edges = _build_route_status_and_finding(
            route, guard_matrix, policy, inventory_guarded_ops
        )
        route_statuses.append(status)
        edges.extend(alert_edges)
        if not status.is_high_risk:
            continue
        if finding is None:
            guarded_routes.append(route)
        else:
            findings.append(finding)
    return edges, findings, guarded_routes, route_statuses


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


def build_system_attack_paths(
    edges: Sequence[FsmEdge],
    findings: Sequence[ShortcutFinding],
) -> Dict[str, Dict[str, object]]:
    base_edges = [edge for edge in edges if not edge.alert]
    by_system: Dict[str, List[ShortcutFinding]] = {}
    for finding in findings:
        by_system.setdefault(finding.system, []).append(finding)

    result: Dict[str, Dict[str, object]] = {}
    for system, sys_findings in sorted(by_system.items()):
        sys_edges = base_edges + [edge for edge in edges if edge.alert and edge.system == system]
        in_stage_path = find_shortest_attack_path(sys_edges, required_alert_source="IN_STAGE")
        dead_path = find_shortest_attack_path(sys_edges, required_alert_source="DEAD")
        missing_both = sum(1 for f in sys_findings if f.guard_tier == TIER_MISSING_BOTH)
        scene_only = sum(1 for f in sys_findings if f.guard_tier == TIER_SCENE_ONLY_MISSING_ALIVE)
        result[system] = {
            "wave": sys_findings[0].wave,
            "dispatcher_scene_policy": sys_findings[0].dispatcher_scene_policy,
            "total_finding_count": len(sys_findings),
            "missing_both_count": missing_both,
            "scene_only_missing_alive_count": scene_only,
            "in_stage_shortcut": in_stage_path,
            "dead_shortcut": dead_path,
            "sample_routes": [f"{f.c2s_hex} {f.system}::{f.c2s_msg}" for f in sys_findings[:3]],
        }
    return result


def _summarize_alert_systems(alert_edges: Sequence[FsmEdge]) -> str:
    top_systems = Counter(edge.system for edge in alert_edges if edge.system).most_common(4)
    if not top_systems:
        return alert_edges[0].label
    return ", ".join(f"{sys_name}:{cnt}" for sys_name, cnt in top_systems)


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
        summary = _summarize_alert_systems(alert_edges)
        label = f"{len(alert_edges)} unguarded P12 routes ({summary})"
        lines.append(
            f'  "{src}" -> "{dst}" '
            f'[label="{label}", color="red", style="dashed"];'
        )
    lines.append("}")
    return "\n".join(lines) + "\n"


def render_mermaid(edges: Sequence[FsmEdge]) -> str:
    lines = ["flowchart LR"]
    grouped_alerts: Dict[Tuple[str, str], List[FsmEdge]] = {}
    link_index = 0
    alert_link_indices: List[int] = []
    for edge in edges:
        if edge.alert:
            grouped_alerts.setdefault((edge.source, edge.target), []).append(edge)
            continue
        lines.append(f"  {edge.source} -->|{edge.label}| {edge.target}")
        link_index += 1
    for (src, dst), alert_edges in sorted(grouped_alerts.items()):
        summary = _summarize_alert_systems(alert_edges)
        label = f"{len(alert_edges)} unguarded P12 routes ({summary})"
        lines.append(f"  {src} -.->|{label}| {dst}")
        alert_link_indices.append(link_index)
        link_index += 1
    for idx in alert_link_indices:
        lines.append(f"  linkStyle {idx} stroke:#d32f2f,stroke-width:2px,stroke-dasharray:5 5")
    return "\n".join(lines) + "\n"


def run_audit(repo_root: Path) -> Dict[str, object]:
    tsv_path = repo_root / "server-source/src/main/resources/p12_wire_schemas.tsv"
    feature_dir = repo_root / "server-source/src/main/java/org/jfzr/feature"
    catalog_path = repo_root / "server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java"

    p12_routes = parse_p12_wire_schemas(tsv_path)
    core_catalog = parse_core_opcode_catalog(catalog_path)
    unified_index, core_overlaps = build_unified_route_index(p12_routes, core_catalog)
    dispatcher_policy = parse_p12_dispatcher_policy(feature_dir, catalog_path)
    active_p12_routes, excluded_p12_routes = filter_active_p12_routes(p12_routes, dispatcher_policy)
    guard_matrix = scan_p12_guard_matrix(feature_dir)
    inventory_guarded_ops = scan_inventory_transform_guarded_opcodes(feature_dir, guard_matrix)
    fsm_edges, findings, guarded_routes, route_statuses = analyze_shortcuts_and_fsm(
        active_p12_routes, guard_matrix, dispatcher_policy, inventory_guarded_ops
    )

    shortest_stage = find_shortest_attack_path(fsm_edges, required_alert_source="IN_STAGE")
    shortest_dead = find_shortest_attack_path(fsm_edges, required_alert_source="DEAD")
    system_attack_paths = build_system_attack_paths(fsm_edges, findings)
    by_system = Counter(f.system for f in findings)
    by_service = Counter(f.owner_service for f in findings)
    by_tier = Counter(f.guard_tier for f in findings)
    by_disp_policy = Counter(r.dispatcher_scene_policy for r in route_statuses)
    scene_only_by_sys = Counter(f.system for f in findings if f.guard_tier == TIER_SCENE_ONLY_MISSING_ALIVE)
    missing_both_by_sys = Counter(f.system for f in findings if f.guard_tier == TIER_MISSING_BOTH)

    return {
        "summary": {
            "p12_route_count": len(p12_routes),
            "active_p12_route_count": len(active_p12_routes),
            "excluded_p12_route_count": len(excluded_p12_routes),
            "redline_opcode_count": len(dispatcher_policy.redline_opcodes),
            "direct_owned_overlap_count": len(dispatcher_policy.direct_owned_overlap_opcodes),
            "core_catalog_count": len(core_catalog),
            "core_overlap_count": len(core_overlaps),
            "unified_route_count": len(unified_index),
            "p12_service_file_count": len(guard_matrix),
            "positive_reference_service": POSITIVE_REFERENCE_SERVICE,
            "positive_reference_services": list(POSITIVE_REFERENCE_SERVICES),
            "dispatcher_dungeon_only_count": by_disp_policy.get("DUNGEON_ONLY", 0),
            "dispatcher_town_only_count": by_disp_policy.get("TOWN_ONLY", 0),
            "dispatcher_scene_any_count": by_disp_policy.get("ANY", 0),
            "guarded_town_route_count": len(guarded_routes),
            "high_risk_shortcut_count": len(findings),
            "scene_only_missing_alive_count": by_tier.get(TIER_SCENE_ONLY_MISSING_ALIVE, 0),
            "missing_both_high_risk_count": by_tier.get(TIER_MISSING_BOTH, 0),
            "alert_edge_count": sum(1 for edge in fsm_edges if edge.alert),
            "findings_by_tier": dict(sorted(by_tier.items())),
            "findings_by_system": dict(sorted(by_system.items())),
            "scene_only_by_system": dict(sorted(scene_only_by_sys.items())),
            "missing_both_by_system": dict(sorted(missing_both_by_sys.items())),
            "findings_by_service": dict(sorted(by_service.items())),
        },
        "fsm_states": list(FSM_STATES),
        "dispatcher_policy": asdict(dispatcher_policy),
        "shortest_attack_paths": {
            "in_stage_shortcut": shortest_stage,
            "dead_shortcut": shortest_dead,
        },
        "system_attack_paths": system_attack_paths,
        "core_overlaps": core_overlaps,
        "guard_matrix": {name: asdict(entry) for name, entry in sorted(guard_matrix.items())},
        "route_guard_matrix": [asdict(status) for status in route_statuses],
        "guarded_routes": [asdict(route) for route in guarded_routes],
        "findings": [asdict(finding) for finding in findings],
        "fsm_edges": [asdict(edge) for edge in fsm_edges],
        "mermaid_graph": render_mermaid(fsm_edges),
    }


def _parse_args(argv: Optional[Iterable[str]] = None) -> argparse.Namespace:
    default_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(
        description="L106 P12 guard matrix & FSM cross-state shortcut auditor"
    )
    parser.add_argument("--repo-root", type=Path, default=default_root)
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--dot-output", type=Path, default=None)
    parser.add_argument("--mermaid-output", type=Path, default=None)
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
    if args.mermaid_output is not None:
        args.mermaid_output.parent.mkdir(parents=True, exist_ok=True)
        args.mermaid_output.write_text(str(report["mermaid_graph"]), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
