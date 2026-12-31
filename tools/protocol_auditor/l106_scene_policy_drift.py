#!/usr/bin/env python3
# 【模块职责】解析 SceneOwnership 与 OpcodeCatalog 双表策略并探查 GameHandler.dispatchTarget 门禁接线与活体守卫。
# 【上游入口与下游输出】由 l106_fsm_graph_audit.py 调用，读取 Java 源码路由与策略表，输出策略漂移清单与对齐 JSON。
# 【线程模型与不变量】纯只读静态分析，严禁修改任何 Java 源码；去注释保行号，确保零漏报与零误报。
# 【安全修改指南】调整路由绑定或策略解析规则后，运行 python3 -m unittest tools/protocol_auditor/test_l106_fsm_graph_audit.py -v。

from __future__ import annotations

from collections import Counter
from dataclasses import asdict, dataclass
from pathlib import Path
import re
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

SCENE_OWNERSHIP_REL = Path("server-source/src/main/java/org/jfzr/gateway/SceneOwnership.java")
OPCODE_CATALOG_REL = Path("server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java")
GAME_HANDLER_REL = Path("server-source/src/main/java/org/jfzr/handler/GameHandler.java")
PHASE9_WIRE_REL = Path("server-source/src/main/java/org/jfzr/protocol/Phase9Wire.java")

ROUTER_BINDING_FILES: Tuple[Path, ...] = (
    Path("server-source/src/main/java/org/jfzr/handler/GameHandler.java"),
    Path("server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java"),
    Path("server-source/src/main/java/org/jfzr/handler/StageLifecycleRouter.java"),
    Path("server-source/src/main/java/org/jfzr/handler/TownServiceRouter.java"),
    Path("server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java"),
    Path("server-source/src/main/java/org/jfzr/handler/SessionGatewayRouter.java"),
    Path("server-source/src/main/java/org/jfzr/economy/EconomyPacketRouter.java"),
    Path("server-source/src/main/java/org/jfzr/feature/P4FeatureRouter.java"),
)

INT_CONST_DECL_RE = re.compile(r"\bstatic\s+final\s+int\s+([^;]+);")
CONST_ASSIGN_RE = re.compile(r"(\w+)\s*=\s*(0x[0-9A-Fa-f]+|\d+)")
CASE_CLAUSE_RE = re.compile(r"\bcase\s+([^;]+?)\s*->\s*([^;]+);", re.DOTALL)
DEFAULT_CLAUSE_RE = re.compile(r"\bdefault\s*->\s*([^;]+);")
STRING_LIT_RE = re.compile(r'"([^"]+)"')
INT_LIT_RE = re.compile(r"\b(0x[0-9A-Fa-f]+|\d+)\b")
IDENT_RE = re.compile(r"\b([A-Z][A-Z0-9_]+)\b")
PHASE9_ADD_RE = re.compile(
    r'\badd\s*\(\s*(0x[0-9A-Fa-f]+|\d+)\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"'
)
BIND_CALL_RE = re.compile(
    r'\b(?:index\.(?:game|positioned)|target\.bind)\s*\(\s*"([^"]+)"\s*,'
)
SCENE_OWNERSHIP_CALL_RE = re.compile(
    r"\b(?:org\.jfzr\.gateway\.)?SceneOwnership\.(allows|evaluate)\s*\("
)
ALIVE_HP_GUARD_RE = re.compile(
    r"(?:\bcombatPlayerHp\s*\(\s*\)\s*(?:<=|<|>|>=|==|!=)\s*0(?:\.0+)?\b"
    r"|\b0(?:\.0+)?\s*(?:<|<=|>|>=|==|!=)\s*[\w.]+\.combatPlayerHp\s*\(\s*\))"
)
METHOD_CALL_RE = re.compile(r"\b([a-z][A-Za-z0-9_]*)\s*\(")


@dataclass(frozen=True)
class PolicyEntry:
    route_name: str
    policy: str
    source_file: str
    line: int
    match_kind: str = "exact"


@dataclass(frozen=True)
class RouteOpcodeBinding:
    route_name: str
    opcode: int
    opcode_hex: str
    source_file: str
    line: int
    symbol: str = ""


@dataclass(frozen=True)
class ScenePolicyDrift:
    route_name: str
    opcode: int
    opcode_hex: str
    declared_policy: str
    runtime_policy: str
    scene_ownership_source: str
    scene_ownership_line: int
    opcode_catalog_line: int
    route_binding_source: str
    route_binding_line: int
    illegal_fsm_edge: str
    shortest_attack_path: Tuple[str, ...]
    symbol: str = ""


def strip_java_comments_preserve_lines(text: str) -> str:
    """Remove // and /* */ comments while preserving exact line numbers."""
    out: List[str] = []
    i = 0
    n = len(text)
    in_str = False
    in_chr = False
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if in_str:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            if ch == '"':
                in_str = False
            i += 1
            continue
        if in_chr:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            if ch == "'":
                in_chr = False
            i += 1
            continue
        if ch == '"':
            in_str = True
            out.append(ch)
            i += 1
        elif ch == "'":
            in_chr = True
            out.append(ch)
            i += 1
        elif ch == "/" and nxt == "/":
            out.append("  ")
            i += 2
            while i < n and text[i] != "\n":
                out.append(" ")
                i += 1
        elif ch == "/" and nxt == "*":
            out.append("  ")
            i += 2
            while i + 1 < n and not (text[i] == "*" and text[i + 1] == "/"):
                out.append("\n" if text[i] == "\n" else " ")
                i += 1
            if i + 1 < n:
                out.append("  ")
                i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def _line_of_offset(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def extract_method_body(clean_text: str, method_name: str) -> Optional[Tuple[str, int, int]]:
    """Return (body_text, start_line, end_line) for the first matching Java method."""
    pattern = re.compile(
        rf"(?:^|\n)[ \t]*(?:(?:public|private|protected|static|final|synchronized)\s+)*"
        rf"[\w<>\[\], ?]+\s+{re.escape(method_name)}\s*\([^)]*\)\s*(?:throws\s+[^{{]+)?\{{",
        re.DOTALL,
    )
    match = pattern.search(clean_text)
    if not match:
        return None
    open_idx = match.end() - 1
    depth = 0
    i = open_idx
    n = len(clean_text)
    while i < n:
        ch = clean_text[i]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                body_start_line = _line_of_offset(clean_text, open_idx)
                end_line = _line_of_offset(clean_text, i)
                return clean_text[open_idx : i + 1], body_start_line, end_line
        i += 1
    return None


def parse_java_int_constants(clean_text: str) -> Dict[str, int]:
    consts: Dict[str, int] = {}
    for decl in INT_CONST_DECL_RE.finditer(clean_text):
        for name, raw_val in CONST_ASSIGN_RE.findall(decl.group(1)):
            consts[name] = int(raw_val, 0)
    return consts


def _extract_policy_token(expr: str) -> str:
    policies = re.findall(r"ScenePolicy\.([A-Z_]+)", expr)
    if not policies:
        return "UNKNOWN"
    if len(policies) == 1:
        return policies[0]
    return "/".join(dict.fromkeys(policies))


def parse_scene_ownership(scene_ownership_path: Path, repo_root: Path) -> Dict[str, object]:
    if not scene_ownership_path.is_file():
        return {"present": False, "exact_routes": {}, "prefix_rules": {}}
    raw = scene_ownership_path.read_text(encoding="utf-8")
    clean = strip_java_comments_preserve_lines(raw)
    rel_str = scene_ownership_path.relative_to(repo_root).as_posix()

    exact_routes: Dict[str, PolicyEntry] = {}
    prefix_rules: Dict[str, PolicyEntry] = {}

    default_body = extract_method_body(clean, "defaultPolicyForDomain")
    if default_body:
        body_text, start_line, _ = default_body
        prefix_re = re.compile(
            r'routeName\.startsWith\s*\(\s*"([^"]+)"\s*\)\s*\)\s*\{\s*return\s+ScenePolicy\.([A-Z_]+)\s*;',
            re.DOTALL,
        )
        for m in prefix_re.finditer(body_text):
            prefix, policy = m.group(1), m.group(2)
            line = start_line + body_text.count("\n", 0, m.start())
            prefix_rules[prefix] = PolicyEntry(
                route_name=prefix, policy=policy, source_file=rel_str, line=line, match_kind="prefix"
            )

    for helper in ("stagePolicy", "domainPolicy", "gatewayPolicy", "inGameSharedPolicy"):
        helper_body = extract_method_body(clean, helper)
        if not helper_body:
            continue
        body_text, start_line, _ = helper_body
        for clause in CASE_CLAUSE_RE.finditer(body_text):
            policy = _extract_policy_token(clause.group(2))
            case_block = clause.group(1)
            case_base = clause.start(1)
            for lit in STRING_LIT_RE.finditer(case_block):
                route = lit.group(1)
                line = start_line + body_text.count("\n", 0, case_base + lit.start())
                exact_routes[route] = PolicyEntry(
                    route_name=route, policy=policy, source_file=rel_str, line=line, match_kind="exact"
                )

    return {
        "present": True,
        "source_file": rel_str,
        "exact_routes": exact_routes,
        "prefix_rules": prefix_rules,
    }


def resolve_declared_policy(
    route_name: str, scene_ownership_data: Dict[str, object]
) -> Optional[PolicyEntry]:
    prefix_rules: Dict[str, PolicyEntry] = scene_ownership_data.get("prefix_rules", {})  # type: ignore[assignment]
    for prefix, entry in prefix_rules.items():
        if route_name.startswith(prefix):
            return entry
    exact_routes: Dict[str, PolicyEntry] = scene_ownership_data.get("exact_routes", {})  # type: ignore[assignment]
    return exact_routes.get(route_name)


def parse_opcode_catalog_policies(catalog_path: Path, repo_root: Path) -> Dict[str, object]:
    if not catalog_path.is_file():
        return {
            "present": False,
            "constants": {},
            "explicit_any_opcodes": set(),
            "combat_prefix_dungeon_only": False,
            "by_opcode": {},
            "by_route": {},
            "by_route_default_line": 0,
            "p12_wave1_dungeon_only": False,
            "p12_wave2_town_systems": set(),
        }
    raw = catalog_path.read_text(encoding="utf-8")
    clean = strip_java_comments_preserve_lines(raw)
    rel_str = catalog_path.relative_to(repo_root).as_posix()
    consts = parse_java_int_constants(clean)

    explicit_any: Set[int] = set()
    combat_prefix_dungeon = False
    spf = extract_method_body(clean, "scenePolicyFor")
    if spf:
        spf_body, _, _ = spf
        any_if = re.search(r"if\s*\(([^)]+)\)\s*\{\s*return\s+ScenePolicy\.ANY\s*;", spf_body, re.DOTALL)
        if any_if:
            cond = any_if.group(1)
            for sym in IDENT_RE.findall(cond):
                if sym in consts:
                    explicit_any.add(consts[sym])
            for raw_num in INT_LIT_RE.findall(cond):
                explicit_any.add(int(raw_num, 0))
        combat_prefix_dungeon = bool(
            re.search(
                r'routeName\.startsWith\s*\(\s*"combat\."\s*\)\s*\)\s*\{\s*return\s+ScenePolicy\.DUNGEON_ONLY',
                spf_body,
                re.DOTALL,
            )
        )

    by_opcode: Dict[int, PolicyEntry] = {}
    sbo = extract_method_body(clean, "scenePolicyByOpcode")
    if sbo:
        body_text, start_line, _ = sbo
        for clause in CASE_CLAUSE_RE.finditer(body_text):
            policy = _extract_policy_token(clause.group(2))
            if policy == "UNKNOWN":
                continue
            for num_match in INT_LIT_RE.finditer(clause.group(1)):
                op = int(num_match.group(1), 0)
                line = start_line + body_text.count("\n", 0, clause.start(1) + num_match.start())
                by_opcode[op] = PolicyEntry(
                    route_name=f"0x{op:04X}", policy=policy, source_file=rel_str, line=line, match_kind="opcode"
                )

    by_route: Dict[str, PolicyEntry] = {}
    default_line = 0
    sbr = extract_method_body(clean, "scenePolicyByRoute")
    if sbr:
        body_text, start_line, _ = sbr
        for clause in CASE_CLAUSE_RE.finditer(body_text):
            policy = _extract_policy_token(clause.group(2))
            for lit in STRING_LIT_RE.finditer(clause.group(1)):
                route = lit.group(1)
                line = start_line + body_text.count("\n", 0, clause.start(1) + lit.start())
                by_route[route] = PolicyEntry(
                    route_name=route, policy=policy, source_file=rel_str, line=line, match_kind="route"
                )
        def_match = DEFAULT_CLAUSE_RE.search(body_text)
        if def_match:
            default_line = start_line + body_text.count("\n", 0, def_match.start())

    p12_wave1_dungeon = False
    p12_body = extract_method_body(clean, "scenePolicyForP12Binary")
    if p12_body:
        p12_wave1_dungeon = bool(
            re.search(
                r"schema\.wave\s*\(\s*\)\s*==\s*1\s*\)\s*\{\s*return\s+ScenePolicy\.DUNGEON_ONLY",
                p12_body[0],
                re.DOTALL,
            )
        )

    p12_wave2_systems: Set[str] = set()
    w2_body = extract_method_body(clean, "isTownOnlyP12Wave2System")
    if w2_body:
        for clause in CASE_CLAUSE_RE.finditer(w2_body[0]):
            if "true" in clause.group(2):
                p12_wave2_systems.update(STRING_LIT_RE.findall(clause.group(1)))

    return {
        "present": True,
        "source_file": rel_str,
        "constants": consts,
        "explicit_any_opcodes": explicit_any,
        "combat_prefix_dungeon_only": combat_prefix_dungeon,
        "by_opcode": by_opcode,
        "by_route": by_route,
        "by_route_default_line": default_line,
        "p12_wave1_dungeon_only": p12_wave1_dungeon,
        "p12_wave2_town_systems": p12_wave2_systems,
    }


def _extract_balanced_call_args(text: str, open_paren_idx: int) -> str:
    depth = 0
    i = open_paren_idx
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return text[open_paren_idx + 1 : i]
        i += 1
    return ""


def _split_top_level_args(args_text: str) -> List[str]:
    parts: List[str] = []
    depth_paren = 0
    depth_brace = 0
    start = 0
    for idx, ch in enumerate(args_text):
        if ch == "(":
            depth_paren += 1
        elif ch == ")":
            depth_paren -= 1
        elif ch == "{":
            depth_brace += 1
        elif ch == "}":
            depth_brace -= 1
        elif ch == "," and depth_paren == 0 and depth_brace == 0:
            parts.append(args_text[start:idx].strip())
            start = idx + 1
    tail = args_text[start:].strip()
    if tail:
        parts.append(tail)
    return parts


def _resolve_opcode_arg(token: str, local_consts: Dict[str, int], catalog_consts: Dict[str, int]) -> Optional[Tuple[int, str]]:
    cleaned = token.strip()
    if re.fullmatch(r"0x[0-9A-Fa-f]+|\d+", cleaned):
        return int(cleaned, 0), cleaned
    if cleaned in local_consts:
        return local_consts[cleaned], cleaned
    if cleaned in catalog_consts:
        return catalog_consts[cleaned], cleaned
    return None


def parse_route_opcode_bindings(
    repo_root: Path, catalog_consts: Dict[str, int]
) -> List[RouteOpcodeBinding]:
    bindings: List[RouteOpcodeBinding] = []
    seen: Set[Tuple[str, int]] = set()

    for rel_path in ROUTER_BINDING_FILES:
        full_path = repo_root / rel_path
        if not full_path.is_file():
            continue
        clean = strip_java_comments_preserve_lines(full_path.read_text(encoding="utf-8"))
        local_consts = parse_java_int_constants(clean)
        rel_str = rel_path.as_posix()
        for match in BIND_CALL_RE.finditer(clean):
            route_name = match.group(1)
            open_paren = clean.find("(", match.start())
            if open_paren < 0:
                continue
            args_str = _extract_balanced_call_args(clean, open_paren)
            args = _split_top_level_args(args_str)
            skip = 3 if match.group(0).lstrip().startswith("target.bind") else 2
            line = _line_of_offset(clean, match.start())
            for arg in args[skip:]:
                resolved = _resolve_opcode_arg(arg, local_consts, catalog_consts)
                if resolved is None:
                    continue
                op, sym = resolved
                if (route_name, op) in seen:
                    continue
                seen.add((route_name, op))
                bindings.append(
                    RouteOpcodeBinding(
                        route_name=route_name,
                        opcode=op,
                        opcode_hex=f"0x{op:04X}",
                        source_file=rel_str,
                        line=line,
                        symbol=sym,
                    )
                )

    phase9_path = repo_root / PHASE9_WIRE_REL
    if phase9_path.is_file():
        clean = strip_java_comments_preserve_lines(phase9_path.read_text(encoding="utf-8"))
        rel_str = PHASE9_WIRE_REL.as_posix()
        for match in PHASE9_ADD_RE.finditer(clean):
            op = int(match.group(1), 0)
            route_name = f"endgame.{match.group(2)}"
            msg_name = match.group(3)
            if (route_name, op) in seen:
                continue
            seen.add((route_name, op))
            bindings.append(
                RouteOpcodeBinding(
                    route_name=route_name,
                    opcode=op,
                    opcode_hex=f"0x{op:04X}",
                    source_file=rel_str,
                    line=_line_of_offset(clean, match.start()),
                    symbol=msg_name,
                )
            )

    return bindings


def probe_game_handler_dispatch_target(game_handler_path: Path, repo_root: Path) -> Dict[str, object]:
    if not game_handler_path.is_file():
        return {
            "present": False,
            "scene_ownership_firewall_wired": False,
            "dispatcher_alive_hp_guard_present": False,
            "uses_opcode_catalog_scene_policy": False,
            "uses_target_scene_policy": False,
            "scene_ownership_calls": [],
            "alive_hp_guard_lines": [],
            "dispatch_target_start_line": 0,
            "dispatch_target_end_line": 0,
        }
    clean = strip_java_comments_preserve_lines(game_handler_path.read_text(encoding="utf-8"))
    rel_str = game_handler_path.relative_to(repo_root).as_posix()
    dt = extract_method_body(clean, "dispatchTarget")
    if not dt:
        return {
            "present": True,
            "source_file": rel_str,
            "scene_ownership_firewall_wired": False,
            "dispatcher_alive_hp_guard_present": False,
            "uses_opcode_catalog_scene_policy": False,
            "uses_target_scene_policy": False,
            "scene_ownership_calls": [],
            "alive_hp_guard_lines": [],
            "dispatch_target_start_line": 0,
            "dispatch_target_end_line": 0,
        }

    body, start_line, end_line = dt
    scanned_scopes: List[Tuple[str, int, str]] = [("dispatchTarget", start_line, body)]
    visited_helpers: Set[str] = {"dispatchTarget"}
    for called in METHOD_CALL_RE.findall(body):
        if called in visited_helpers:
            continue
        helper = extract_method_body(clean, called)
        if helper is not None:
            visited_helpers.add(called)
            scanned_scopes.append((called, helper[1], helper[0]))

    so_calls: List[Dict[str, object]] = []
    hp_lines: List[Dict[str, object]] = []
    for scope_name, scope_start, scope_body in scanned_scopes:
        for m in SCENE_OWNERSHIP_CALL_RE.finditer(scope_body):
            so_calls.append(
                {
                    "method": f"SceneOwnership.{m.group(1)}",
                    "scope": scope_name,
                    "line": scope_start + scope_body.count("\n", 0, m.start()),
                }
            )
        for m in ALIVE_HP_GUARD_RE.finditer(scope_body):
            hp_lines.append(
                {
                    "expression": m.group(0),
                    "scope": scope_name,
                    "line": scope_start + scope_body.count("\n", 0, m.start()),
                }
            )

    uses_catalog = bool(re.search(r"\bOpcodeCatalog\.scenePolicyFor\s*\(", body))
    uses_target_policy = bool(re.search(r"\btarget\.scenePolicy\s*\(\s*\)", body))

    return {
        "present": True,
        "source_file": rel_str,
        "dispatch_target_start_line": start_line,
        "dispatch_target_end_line": end_line,
        "scene_ownership_firewall_wired": len(so_calls) > 0,
        "dispatcher_alive_hp_guard_present": len(hp_lines) > 0,
        "uses_opcode_catalog_scene_policy": uses_catalog,
        "uses_target_scene_policy": uses_target_policy,
        "scene_ownership_calls": so_calls,
        "alive_hp_guard_lines": hp_lines,
    }


def _eval_runtime_catalog_policy(
    opcode: int,
    route_name: str,
    catalog_data: Dict[str, object],
) -> Tuple[str, int, bool]:
    explicit_any: Set[int] = catalog_data["explicit_any_opcodes"]  # type: ignore[assignment]
    if opcode in explicit_any:
        return "ANY", 0, True
    by_opcode: Dict[int, PolicyEntry] = catalog_data["by_opcode"]  # type: ignore[assignment]
    if opcode in by_opcode:
        return by_opcode[opcode].policy, by_opcode[opcode].line, False
    if route_name.startswith("combat.") and catalog_data["combat_prefix_dungeon_only"]:
        return "DUNGEON_ONLY", 0, False
    by_route: Dict[str, PolicyEntry] = catalog_data["by_route"]  # type: ignore[assignment]
    if route_name in by_route:
        return by_route[route_name].policy, by_route[route_name].line, False
    return "ANY", int(catalog_data["by_route_default_line"]), False


def _drift_attack_info(declared_policy: str) -> Tuple[str, Tuple[str, ...]]:
    if declared_policy == "TOWN_ONLY":
        return (
            "IN_STAGE -> TOWN_ASSET_MUTATION",
            ("CONNECTED", "AUTHED", "LOBBY", "STAGE_LOADING", "IN_STAGE", "TOWN_ASSET_MUTATION"),
        )
    return (
        "IN_TOWN -> IN_STAGE",
        ("CONNECTED", "AUTHED", "LOBBY", "IN_TOWN", "IN_STAGE"),
    )


def evaluate_scene_policy_drift(repo_root: Path) -> Dict[str, object]:
    so_path = repo_root / SCENE_OWNERSHIP_REL
    oc_path = repo_root / OPCODE_CATALOG_REL
    gh_path = repo_root / GAME_HANDLER_REL

    so_data = parse_scene_ownership(so_path, repo_root)
    oc_data = parse_opcode_catalog_policies(oc_path, repo_root)
    dt_probe = probe_game_handler_dispatch_target(gh_path, repo_root)

    drifts: List[ScenePolicyDrift] = []
    explicit_exemptions: List[Dict[str, object]] = []
    bindings: List[RouteOpcodeBinding] = []

    if so_data["present"] and oc_data["present"]:
        bindings = parse_route_opcode_bindings(repo_root, oc_data["constants"])  # type: ignore[arg-type]
        for binding in sorted(bindings, key=lambda b: (b.route_name, b.opcode)):
            declared = resolve_declared_policy(binding.route_name, so_data)
            if declared is None or declared.policy not in ("TOWN_ONLY", "DUNGEON_ONLY"):
                continue
            runtime_policy, oc_line, is_explicit_any = _eval_runtime_catalog_policy(
                binding.opcode, binding.route_name, oc_data
            )
            if is_explicit_any:
                explicit_exemptions.append(
                    {
                        "route_name": binding.route_name,
                        "opcode": binding.opcode,
                        "opcode_hex": binding.opcode_hex,
                        "declared_policy": declared.policy,
                        "runtime_policy": runtime_policy,
                        "reason": "explicit_any_exemption_in_OpcodeCatalog.scenePolicyFor",
                    }
                )
                continue
            if runtime_policy != declared.policy:
                illegal_edge, attack_path = _drift_attack_info(declared.policy)
                drifts.append(
                    ScenePolicyDrift(
                        route_name=binding.route_name,
                        opcode=binding.opcode,
                        opcode_hex=binding.opcode_hex,
                        declared_policy=declared.policy,
                        runtime_policy=runtime_policy,
                        scene_ownership_source=f"{declared.source_file}:{declared.line}",
                        scene_ownership_line=declared.line,
                        opcode_catalog_line=oc_line,
                        route_binding_source=f"{binding.source_file}:{binding.line}",
                        route_binding_line=binding.line,
                        illegal_fsm_edge=illegal_edge,
                        shortest_attack_path=attack_path,
                        symbol=binding.symbol,
                    )
                )

    drifts_by_route = dict(sorted(Counter(d.route_name for d in drifts).items()))
    grouped_manifest_routes: List[Dict[str, object]] = []
    for route_name in sorted(drifts_by_route):
        route_items = [d for d in drifts if d.route_name == route_name]
        first = route_items[0]
        grouped_manifest_routes.append(
            {
                "route_name": route_name,
                "declared_policy": first.declared_policy,
                "runtime_policy": first.runtime_policy,
                "scene_ownership_source": first.scene_ownership_source,
                "opcode_catalog_fallback_line": first.opcode_catalog_line,
                "illegal_fsm_edge": first.illegal_fsm_edge,
                "shortest_attack_path": list(first.shortest_attack_path),
                "opcode_count": len(route_items),
                "opcodes": [
                    {
                        "opcode": item.opcode,
                        "opcode_hex": item.opcode_hex,
                        "symbol": item.symbol,
                        "binding_source": item.route_binding_source,
                    }
                    for item in route_items
                ],
            }
        )

    alignment_manifest = {
        "schema_version": "l106-scene-policy-drift-v1",
        "readonly_audit_only": True,
        "scene_ownership_firewall_wired": bool(dt_probe["scene_ownership_firewall_wired"]),
        "dispatcher_alive_hp_guard_present": bool(dt_probe["dispatcher_alive_hp_guard_present"]),
        "drift_route_count": len(drifts_by_route),
        "drift_opcode_count": len(drifts),
        "drifts_by_route": drifts_by_route,
        "dispatcher_probe": dt_probe,
        "drifted_routes": grouped_manifest_routes,
        "scene_policy_drifts": [asdict(d) for d in drifts],
        "explicit_any_exemptions": explicit_exemptions,
    }

    return {
        "scene_ownership_firewall_wired": bool(dt_probe["scene_ownership_firewall_wired"]),
        "dispatcher_alive_hp_guard_present": bool(dt_probe["dispatcher_alive_hp_guard_present"]),
        "drift_route_count": len(drifts_by_route),
        "drift_opcode_count": len(drifts),
        "drifts_by_route": drifts_by_route,
        "indexed_route_binding_count": len(bindings),
        "dispatcher_probe": dt_probe,
        "scene_policy_drifts": [asdict(d) for d in drifts],
        "explicit_any_exemptions": explicit_exemptions,
        "runtime_policy_table": {
            "by_route": {k: v.policy for k, v in sorted(oc_data["by_route"].items())},  # type: ignore[union-attr]
            "by_opcode": {f"0x{k:04X}": v.policy for k, v in sorted(oc_data["by_opcode"].items())},  # type: ignore[union-attr]
            "p12_wave1_dungeon_only": bool(oc_data["p12_wave1_dungeon_only"]),
            "p12_wave2_town_systems": sorted(oc_data["p12_wave2_town_systems"]),  # type: ignore[arg-type]
        },
        "alignment_manifest": alignment_manifest,
    }
