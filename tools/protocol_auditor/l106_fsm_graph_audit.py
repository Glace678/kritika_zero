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
import sys
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

_AUDITOR_DIR = str(Path(__file__).resolve().parent)
if _AUDITOR_DIR not in sys.path:
    sys.path.insert(0, _AUDITOR_DIR)

from l106_scene_policy_drift import evaluate_scene_policy_drift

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
    category: str = "p12_shortcut"
    route_name: str = ""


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


def _make_policy_drift_edges(drifts: Sequence[Dict[str, object]]) -> List[FsmEdge]:
    edges: List[FsmEdge] = []
    for item in drifts:
        declared = str(item["declared_policy"])
        runtime = str(item["runtime_policy"])
        route_name = str(item["route_name"])
        op_hex = str(item["opcode_hex"])
        src, dst = ("IN_STAGE", "TOWN_ASSET_MUTATION") if declared == "TOWN_ONLY" else ("IN_TOWN", "IN_STAGE")
        edges.append(
            FsmEdge(
                source=src,
                target=dst,
                label=f"{op_hex} {route_name} ({declared}->{runtime})",
                alert=True,
                style="dashed",
                color="red",
                c2s_op=int(item["opcode"]),
                system=route_name,
                owner_service=str(item["route_binding_source"]),
                missing_guards=("SceneOwnership.evaluate()",),
                category="scene_policy_drift",
                route_name=route_name,
            )
        )
    return edges


def render_dot(edges: Sequence[FsmEdge]) -> str:
    lines = ["digraph L106_P12_FSM {", '  rankdir="LR";']
    for state in FSM_STATES:
        lines.append(f'  "{state}";')
    grouped_p12: Dict[Tuple[str, str], List[FsmEdge]] = {}
    grouped_drift: Dict[Tuple[str, str, str], List[FsmEdge]] = {}
    for edge in edges:
        if edge.alert:
            if edge.category == "scene_policy_drift":
                grouped_drift.setdefault((edge.source, edge.target, edge.route_name), []).append(edge)
            else:
                grouped_p12.setdefault((edge.source, edge.target), []).append(edge)
            continue
        lines.append(
            f'  "{edge.source}" -> "{edge.target}" '
            f'[label="{edge.label}", color="{edge.color}", style="{edge.style}"];'
        )
    for (src, dst), alert_edges in sorted(grouped_p12.items()):
        sample = alert_edges[0].label
        label = f"{len(alert_edges)} unguarded P12 routes (e.g. {sample})"
        lines.append(
            f'  "{src}" -> "{dst}" '
            f'[label="{label}", color="red", style="dashed"];'
        )
    for (src, dst, route_name), drift_edges in sorted(grouped_drift.items()):
        ops = ", ".join(f"0x{e.c2s_op:04X}" for e in drift_edges if e.c2s_op is not None)
        label = f"POLICY_DRIFT {route_name} ({len(drift_edges)} opcodes: {ops})"
        lines.append(
            f'  "{src}" -> "{dst}" '
            f'[label="{label}", color="red", style="dashed"];'
        )
    lines.append("}")
    return "\n".join(lines) + "\n"


def render_mermaid(edges: Sequence[FsmEdge]) -> str:
    lines = ["flowchart LR"]
    grouped_p12: Dict[Tuple[str, str], List[FsmEdge]] = {}
    grouped_drift: Dict[Tuple[str, str, str], List[FsmEdge]] = {}
    alert_link_indices: List[int] = []
    link_idx = 0
    for edge in edges:
        if edge.alert:
            if edge.category == "scene_policy_drift":
                grouped_drift.setdefault((edge.source, edge.target, edge.route_name), []).append(edge)
            else:
                grouped_p12.setdefault((edge.source, edge.target), []).append(edge)
            continue
        lines.append(f'  {edge.source} -->|"{edge.label}"| {edge.target}')
        link_idx += 1
    for (src, dst), alert_edges in sorted(grouped_p12.items()):
        sample = alert_edges[0].label
        label = f"{len(alert_edges)} unguarded P12 routes (e.g. {sample})"
        lines.append(f'  {src} -.->|"{label}"| {dst}')
        alert_link_indices.append(link_idx)
        link_idx += 1
    for (src, dst, route_name), drift_edges in sorted(grouped_drift.items()):
        ops = ", ".join(f"0x{e.c2s_op:04X}" for e in drift_edges if e.c2s_op is not None)
        label = f"POLICY_DRIFT {route_name} ({len(drift_edges)} opcodes: {ops})"
        lines.append(f'  {src} -.->|"{label}"| {dst}')
        alert_link_indices.append(link_idx)
        link_idx += 1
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
    guard_matrix = scan_p12_guard_matrix(feature_dir)
    fsm_edges, findings, guarded_routes = analyze_shortcuts_and_fsm(p12_routes, guard_matrix)
    policy_drift = evaluate_scene_policy_drift(repo_root)
    fsm_edges.extend(_make_policy_drift_edges(policy_drift["scene_policy_drifts"]))

    shortest_stage = find_shortest_attack_path(fsm_edges, required_alert_source="IN_STAGE")
    shortest_dead = find_shortest_attack_path(fsm_edges, required_alert_source="DEAD")
    shortest_town_to_stage = find_shortest_attack_path(
        fsm_edges, target="IN_STAGE", required_alert_source="IN_TOWN"
    )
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
            "scene_policy_drift_route_count": policy_drift["drift_route_count"],
            "scene_policy_drift_opcode_count": policy_drift["drift_opcode_count"],
            "scene_policy_drifts_by_route": policy_drift["drifts_by_route"],
            "scene_ownership_firewall_wired": policy_drift["scene_ownership_firewall_wired"],
            "dispatcher_alive_hp_guard_present": policy_drift["dispatcher_alive_hp_guard_present"],
        },
        "scene_ownership_firewall_wired": policy_drift["scene_ownership_firewall_wired"],
        "dispatcher_alive_hp_guard_present": policy_drift["dispatcher_alive_hp_guard_present"],
        "scene_policy_drifts": policy_drift["scene_policy_drifts"],
        "policy_drift": policy_drift,
        "fsm_states": list(FSM_STATES),
        "shortest_attack_paths": {
            "in_stage_shortcut": shortest_stage,
            "dead_shortcut": shortest_dead,
            "town_to_stage_drift_shortcut": shortest_town_to_stage,
        },
        "core_overlaps": core_overlaps,
        "guard_matrix": {name: asdict(entry) for name, entry in sorted(guard_matrix.items())},
        "guarded_routes": [asdict(route) for route in guarded_routes],
        "findings": [asdict(finding) for finding in findings],
        "fsm_edges": [asdict(edge) for edge in fsm_edges],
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
    parser.add_argument("--manifest-output", type=Path, default=None)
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
        edges = [FsmEdge(**edge) for edge in report["fsm_edges"]]
        args.mermaid_output.write_text(render_mermaid(edges), encoding="utf-8")
    if args.manifest_output is not None:
        args.manifest_output.parent.mkdir(parents=True, exist_ok=True)
        manifest = report["policy_drift"]["alignment_manifest"]
        args.manifest_output.write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
