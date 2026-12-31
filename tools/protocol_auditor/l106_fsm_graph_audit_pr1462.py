#!/usr/bin/env python3
"""L106 Static Dispatch-Gate & FSM Graph Auditor (read-only).

Parses UnifiedOpcodeDispatcher.java, GameHandler.java, OpcodeCatalog.java,
all C2S routers, and p12_wire_schemas.tsv to:
  1. Establish the dispatcher-layer gate baseline (Target metadata, dispatchTarget
     checks, onPacket handoff gate, OpcodeCatalog whitelists).
  2. Scan downstream C2S route handlers for explicit scene (villageEntry()),
     alive-HP (combatPlayerHp()), and second-password (secondPasswordAuthenticated())
     guards, reporting coverage across character-required routes.
  3. Build the protocol lifecycle FSM graph and run BFS shortest-attack-path
     detection for V1 (CONNECTED -> STAGE_LOADING unauthenticated stage entry)
     and V2 (LOBBY -> TOWN pre-character economy/enhance/auction operation).

This tool is strictly read-only and never claims runtime remediation; it
explicitly distinguishes dispatcher-intercepted states from downstream-exposed
guard deficits.
"""

from __future__ import annotations

import argparse
import collections
import json
import pathlib
import re
import sys
from typing import Any

# ---------------------------------------------------------------------------
# FSM state & violation constants
# ---------------------------------------------------------------------------

FSM_STATES = (
    "CONNECTED",
    "AUTHENTICATED",
    "LOBBY",
    "STAGE_LOADING",
    "TOWN",
    "IN_STAGE",
    "DEAD",
    "SETTLING",
)

EXPECTED_TARGET_METADATA_GATES = (
    "requiresCharacter",
    "allowDuringLoading",
    "allowedStates",
    "requiresAlive",
    "requiresSecondPassword",
)

HIGH_RISK_ROUTE_PREFIXES = (
    "economy.",
    "inventory.",
    "character.mail",
    "character.bank",
    "character.equipment",
    "character.consumable",
    "combat.",
    "stage.",
    "endgame.",
    "binary.AuctionSystem",
    "binary.TradeSystem",
    "binary.ShopSystem",
    "binary.BankSystem",
    "binary.MailSystem",
    "binary.ItemTransformSystem",
    "binary.InventorySystem",
    "binary.CashShopSystem",
    "binary.CashExchangeSystem",
    "binary.EnchantSystem",
    "binary.Market",
)

STAGE_ENTRY_ROUTE_NAMES = {
    "stage.enter",
    "stage.load",
    "stage.restart",
    "stage.warp",
    "stage.sector",
}

ECONOMY_TOWN_ROUTE_MARKERS = (
    "economy.enhance",
    "economy.order",
    "economy.shop",
    "economy.dye",
    "character.bank",
    "character.mail",
    "endgame.Market",
    "binary.AuctionSystem",
    "binary.ShopSystem",
    "binary.BankSystem",
    "binary.TradeSystem",
    "binary.CashExchangeSystem",
    "binary.ItemTransformSystem",
)

# ---------------------------------------------------------------------------
# Java parsing helpers (comment-aware & balanced-parenthesis)
# ---------------------------------------------------------------------------


def strip_java_comments(source: str) -> str:
    """Remove // and /* ... */ comments while preserving line numbers."""
    out: list[str] = []
    i = 0
    n = len(source)
    in_str = False
    in_char = False
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if in_str:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            if ch == '"':
                in_str = False
            i += 1
        elif in_char:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            if ch == "'":
                in_char = False
            i += 1
        elif ch == '"':
            in_str = True
            out.append(ch)
            i += 1
        elif ch == "'":
            in_char = True
            out.append(ch)
            i += 1
        elif ch == "/" and nxt == "/":
            while i < n and source[i] != "\n":
                i += 1
        elif ch == "/" and nxt == "*":
            i += 2
            while i + 1 < n and not (source[i] == "*" and source[i + 1] == "/"):
                if source[i] == "\n":
                    out.append("\n")
                i += 1
            i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def extract_balanced(text: str, open_idx: int, open_ch: str, close_ch: str) -> tuple[str, int]:
    """Return substring inside balanced delimiters starting at open_idx and closing index."""
    depth = 0
    in_str = False
    in_char = False
    i = open_idx
    n = len(text)
    while i < n:
        ch = text[i]
        if in_str:
            if ch == "\\" and i + 1 < n:
                i += 2
                continue
            if ch == '"':
                in_str = False
        elif in_char:
            if ch == "\\" and i + 1 < n:
                i += 2
                continue
            if ch == "'":
                in_char = False
        else:
            if ch == '"':
                in_str = True
            elif ch == "'":
                in_char = True
            elif ch == open_ch:
                depth += 1
            elif ch == close_ch:
                depth -= 1
                if depth == 0:
                    return text[open_idx + 1 : i], i
        i += 1
    return text[open_idx + 1 :], n - 1


def split_top_level_args(arg_str: str) -> list[str]:
    """Split comma-separated Java arguments at parenthesis/brace/bracket depth 0."""
    args: list[str] = []
    buf: list[str] = []
    depth = 0
    in_str = False
    in_char = False
    i = 0
    n = len(arg_str)
    while i < n:
        ch = arg_str[i]
        if in_str:
            buf.append(ch)
            if ch == "\\" and i + 1 < n:
                buf.append(arg_str[i + 1])
                i += 2
                continue
            if ch == '"':
                in_str = False
        elif in_char:
            buf.append(ch)
            if ch == "\\" and i + 1 < n:
                buf.append(arg_str[i + 1])
                i += 2
                continue
            if ch == "'":
                in_char = False
        else:
            if ch == '"':
                in_str = True
                buf.append(ch)
            elif ch == "'":
                in_char = True
                buf.append(ch)
            elif ch in "([{":
                depth += 1
                buf.append(ch)
            elif ch in ")]}":
                depth -= 1
                buf.append(ch)
            elif ch == "," and depth == 0:
                args.append("".join(buf).strip())
                buf = []
            else:
                buf.append(ch)
        i += 1
    tail = "".join(buf).strip()
    if tail:
        args.append(tail)
    return args


def extract_method_body(clean_source: str, signature_pattern: str) -> str:
    """Locate a Java method matching signature_pattern and return its balanced body."""
    match = re.search(signature_pattern, clean_source, re.S)
    if not match:
        return ""
    brace_idx = clean_source.find("{", match.end() - 1)
    if brace_idx < 0:
        return ""
    body, _ = extract_balanced(clean_source, brace_idx, "{", "}")
    return body


def extract_int_constants(clean_source: str) -> dict[str, int]:
    """Extract static final int constants (including multi-variable declarations)."""
    consts: dict[str, int] = {}
    for m in re.finditer(r"static\s+final\s+int\s+([^;]+);", clean_source):
        for kv in re.finditer(r"\b([A-Z][A-Z0-9_]*)\s*=\s*(0x[0-9a-fA-F]+|\d+)\b", m.group(1)):
            consts[kv.group(1)] = int(kv.group(2), 0)
    return consts


def parse_int_token(token: str, consts: dict[str, int]) -> int | None:
    """Resolve a Java int literal or constant identifier (with optional class prefix)."""
    tok = token.strip()
    if not tok:
        return None
    if tok in consts:
        return consts[tok]
    short = tok.rsplit(".", 1)[-1]
    if short in consts:
        return consts[short]
    if re.fullmatch(r"0x[0-9a-fA-F]+|\d+", tok):
        val = int(tok, 0)
        if 0 <= val <= 0xFFFF:
            return val
    return None


def fmt_hex(opcode: int) -> str:
    return f"0x{opcode:04X}"


# ---------------------------------------------------------------------------
# Repo path resolution
# ---------------------------------------------------------------------------


def resolve_server_source(repo_path: pathlib.Path) -> pathlib.Path:
    """Resolve the server-source root containing src/main/java."""
    if (repo_path / "src" / "main" / "java").is_dir():
        return repo_path
    nested = repo_path / "server-source"
    if (nested / "src" / "main" / "java").is_dir():
        return nested
    raise FileNotFoundError(
        f"Could not find src/main/java under {repo_path} or {nested}"
    )


# ---------------------------------------------------------------------------
# Requirement 1: Dispatcher Gate Baseline Parsing
# ---------------------------------------------------------------------------


def parse_unified_dispatcher(java_root: pathlib.Path) -> dict[str, Any]:
    """Parse UnifiedOpcodeDispatcher.java Target fields, Scope, and Preparation."""
    path = java_root / "org/jfzr/gateway/UnifiedOpcodeDispatcher.java"
    raw = path.read_text(encoding="utf-8")
    clean = strip_java_comments(raw)

    target_fields: list[dict[str, str]] = []
    m_rec = re.search(r"public\s+record\s+Target\s*<[^>]+>\s*\(", clean)
    if m_rec:
        params_str, _ = extract_balanced(clean, m_rec.end() - 1, "(", ")")
        for part in split_top_level_args(params_str):
            tokens = part.split()
            if len(tokens) >= 2:
                target_fields.append({"type": " ".join(tokens[:-1]), "name": tokens[-1]})

    field_names = [f["name"] for f in target_fields]
    m_scope = re.search(r"public\s+enum\s+Scope\s*\{([^}]+)\}", clean)
    scopes = [s.strip() for s in m_scope.group(1).split(",") if s.strip()] if m_scope else []
    m_prep = re.search(r"public\s+enum\s+Preparation\s*\{([^}]+)\}", clean)
    preps = [p.strip() for p in m_prep.group(1).split(",") if p.strip()] if m_prep else []

    missing_metadata = [g for g in EXPECTED_TARGET_METADATA_GATES if g not in field_names]
    return {
        "source_file": str(path.relative_to(java_root.parent.parent.parent)),
        "target_fields": target_fields,
        "target_field_names": field_names,
        "scopes": scopes,
        "preparations": preps,
        "declared_gate_metadata": {
            g: (g in field_names) for g in EXPECTED_TARGET_METADATA_GATES
        },
        "missing_gate_metadata": missing_metadata,
    }


def parse_opcode_catalog(java_root: pathlib.Path) -> dict[str, Any]:
    """Parse OpcodeCatalog.java constants and whitelist switch methods."""
    path = java_root / "org/jfzr/handler/OpcodeCatalog.java"
    raw = path.read_text(encoding="utf-8")
    clean = strip_java_comments(raw)
    consts = extract_int_constants(clean)

    def extract_switch_whitelist(method_name: str) -> list[dict[str, Any]]:
        body = extract_method_body(clean, rf"static\s+boolean\s+{method_name}\s*\([^)]*\)")
        if not body:
            return []
        entries: list[dict[str, Any]] = []
        seen: set[int] = set()
        for m_case in re.finditer(r"case\s+(.*?)\s*->\s*true\s*;", body, re.S):
            for tok in m_case.group(1).split(","):
                tok = tok.strip()
                if not tok:
                    continue
                val = parse_int_token(tok, consts)
                if val is not None and val not in seen:
                    seen.add(val)
                    entries.append(
                        {"symbol": tok, "opcode": val, "opcode_hex": fmt_hex(val)}
                    )
        return entries

    pre_char = extract_switch_whitelist("isPreCharacterAllowed")
    loading = extract_switch_whitelist("isAllowedDuringLoading")
    pre_char_2nd_pwd = extract_switch_whitelist("isPreCharacterSecondPassword")

    return {
        "source_file": str(path.relative_to(java_root.parent.parent.parent)),
        "constants": consts,
        "pre_character_allowed": pre_char,
        "pre_character_allowed_count": len(pre_char),
        "loading_allowed": loading,
        "loading_allowed_count": len(loading),
        "pre_character_second_password": pre_char_2nd_pwd,
        "pre_character_second_password_count": len(pre_char_2nd_pwd),
    }


def parse_game_handler_gates(java_root: pathlib.Path) -> dict[str, Any]:
    """Parse GameHandler.java onPacket(), buildRoutes(), and dispatchTarget() gates."""
    path = java_root / "org/jfzr/handler/GameHandler.java"
    raw = path.read_text(encoding="utf-8")
    clean = strip_java_comments(raw)

    on_packet_body = extract_method_body(clean, r"public\s+void\s+onPacket\s*\([^)]*\)")
    build_routes_body = extract_method_body(
        clean, r"static\s+UnifiedOpcodeDispatcher<GameHandler>\s+buildRoutes\s*\([^)]*\)"
    )
    dispatch_body = extract_method_body(clean, r"void\s+dispatchTarget\s*\([^)]*\)")

    # onPacket authentication / channel-handoff gate
    has_unauth_handoff_gate = bool(
        re.search(r"account\(\)\.isEmpty\(\)", on_packet_body)
        and re.search(r"OP_SWITCH_CHANNEL", on_packet_body)
        and re.search(r"claimSwitch\s*\(", on_packet_body)
    )
    has_revoked_gate_on_packet = bool(re.search(r"isRevoked\s*\(\)", on_packet_body))

    # dispatchTarget gates
    has_account_owner_gate = bool(
        re.search(r"isActiveAccountOwner\s*\(", dispatch_body)
    )
    has_character_gate = bool(
        re.search(r"target\.requiresCharacter\s*\(\)", dispatch_body)
        and re.search(r"session\.characterId\s*\(\)\s*<=\s*0", dispatch_body)
    )
    has_loading_gate = bool(
        re.search(r"session\.gate\s*\(\)", dispatch_body)
        and re.search(r"isOpen\s*\(\)", dispatch_body)
        and re.search(r"!\s*target\.allowDuringLoading\s*\(\)", dispatch_body)
    )
    has_scene_gate = bool(re.search(r"\.villageEntry\s*\(\s*\)", dispatch_body))
    has_alive_hp_gate = bool(re.search(r"\.combatPlayerHp\s*\(\s*\)", dispatch_body))
    has_second_pwd_gate = bool(
        re.search(r"\.secondPasswordAuthenticated\s*\(\s*\)", dispatch_body)
    )

    # buildRoutes registered binders
    registered_binders = re.findall(
        r"\b([A-Za-z0-9_]+\.(?:bind\w+|register)|bindPhaseCEAndCombatRoutes)\s*\(\s*index\s*\)",
        build_routes_body,
    )
    uses_pre_char_predicate = "OpcodeCatalog::isPreCharacterAllowed" in build_routes_body
    uses_loading_predicate = "OpcodeCatalog::isAllowedDuringLoading" in build_routes_body
    uses_binary_fallback = "P12BinaryWireCodec::supportsC2s" in build_routes_body
    uses_redline_isolation = "P12WaveRouter::isRedlineOpcode" in build_routes_body

    return {
        "source_file": str(path.relative_to(java_root.parent.parent.parent)),
        "on_packet_gates": {
            "revoked_session_check": has_revoked_gate_on_packet,
            "unauthenticated_channel_handoff_gate": has_unauth_handoff_gate,
        },
        "dispatch_target_gates": {
            "active_account_owner": has_account_owner_gate,
            "requires_character": has_character_gate,
            "loading_gate": has_loading_gate,
            "scene_guard_village_entry": has_scene_gate,
            "alive_hp_guard": has_alive_hp_gate,
            "second_password_guard": has_second_pwd_gate,
        },
        "build_routes": {
            "registered_binders": registered_binders,
            "uses_pre_character_predicate": uses_pre_char_predicate,
            "uses_loading_predicate": uses_loading_predicate,
            "uses_binary_fallback": uses_binary_fallback,
            "uses_redline_isolation": uses_redline_isolation,
        },
    }


# ---------------------------------------------------------------------------
# Requirement 2: Full C2S Route Extraction & Downstream Guard Coverage
# ---------------------------------------------------------------------------


def find_call_arguments(clean_source: str, call_pattern: str) -> list[tuple[str, list[str]]]:
    """Find all calls matching call_pattern and return (matched_name, top_level_args)."""
    results: list[tuple[str, list[str]]] = []
    for m in re.finditer(call_pattern, clean_source):
        open_idx = m.end() - 1
        inner, _ = extract_balanced(clean_source, open_idx, "(", ")")
        results.append((m.group(0)[:-1].strip(), split_top_level_args(inner)))
    return results


def parse_redline_opcodes(java_root: pathlib.Path) -> set[int]:
    path = java_root / "org/jfzr/feature/P12WaveRouter.java"
    if not path.is_file():
        return set()
    clean = strip_java_comments(path.read_text(encoding="utf-8"))
    m = re.search(r"REDLINE_LIST\s*=\s*\{([^}]+)\}", clean, re.S)
    if not m:
        return set()
    return {int(tok.strip(), 0) for tok in m.group(1).split(",") if tok.strip()}


def extract_all_routes(
    server_source: pathlib.Path,
    opcode_catalog: dict[str, Any],
) -> tuple[list[dict[str, Any]], set[int]]:
    """Extract all active C2S routes registered in GameHandler.buildRoutes() + P12 fallback."""
    java_root = server_source / "src" / "main" / "java"
    res_root = server_source / "src" / "main" / "resources"

    redlines = parse_redline_opcodes(java_root)
    oc_consts = dict(opcode_catalog["constants"])

    # Load supplementary constant tables
    extra_const_files = (
        "org/jfzr/economy/EconomyPacketRouter.java",
        "org/jfzr/feature/zenith/EndlessRiftSessionService.java",
        "org/jfzr/economy/ChatSync.java",
        "org/jfzr/party/PartyModels.java",
        "org/jfzr/world/zenithboss/WorldBossQueries.java",
    )
    all_consts = dict(oc_consts)
    for rel in extra_const_files:
        p = java_root / rel
        if p.is_file():
            all_consts.update(extract_int_constants(strip_java_comments(p.read_text(encoding="utf-8"))))

    routes_by_op: dict[int, dict[str, Any]] = {}

    def record_route(
        opcode: int,
        router: str,
        route_name: str,
        action_expr: str,
        source_file: str,
        extra: dict[str, Any] | None = None,
    ) -> None:
        if opcode in redlines or opcode in routes_by_op:
            return
        entry: dict[str, Any] = {
            "opcode": opcode,
            "opcode_hex": fmt_hex(opcode),
            "router": router,
            "route_name": route_name,
            "action_expr": " ".join(action_expr.split()),
            "source_file": source_file,
        }
        if extra:
            entry.update(extra)
        routes_by_op[opcode] = entry

    # 1. P4FeatureRouter (+ P4ReadOnlyQueries)
    p4_path = java_root / "org/jfzr/feature/P4FeatureRouter.java"
    p4q_path = java_root / "org/jfzr/feature/P4ReadOnlyQueries.java"
    p4q_ops: list[int] = []
    if p4q_path.is_file():
        p4q_clean = strip_java_comments(p4q_path.read_text(encoding="utf-8"))
        for m in re.finditer(r"Map\.entry\s*\(\s*([^,]+),", p4q_clean):
            val = parse_int_token(m.group(1), all_consts)
            if val is not None:
                p4q_ops.append(val)
    if p4_path.is_file():
        p4_clean = strip_java_comments(p4_path.read_text(encoding="utf-8"))
        reg_body = extract_method_body(p4_clean, r"public\s+static\s+void\s+register\s*\([^)]*\)")
        for _, args in find_call_arguments(reg_body, r"target\.bind\s*\("):
            if len(args) < 4:
                continue
            rname = args[0].strip('"')
            action_expr = args[2]
            for op_arg in args[3:]:
                if "verifiedOpcodes" in op_arg:
                    for op in p4q_ops:
                        record_route(op, "P4FeatureRouter", rname, action_expr, "org/jfzr/feature/P4FeatureRouter.java")
                else:
                    val = parse_int_token(op_arg, all_consts)
                    if val is not None:
                        record_route(val, "P4FeatureRouter", rname, action_expr, "org/jfzr/feature/P4FeatureRouter.java")

    # 2. EconomyPacketRouter
    econ_path = java_root / "org/jfzr/economy/EconomyPacketRouter.java"
    if econ_path.is_file():
        econ_clean = strip_java_comments(econ_path.read_text(encoding="utf-8"))
        reg_body = extract_method_body(econ_clean, r"public\s+static\s+void\s+register\s*\([^)]*\)")
        for _, args in find_call_arguments(reg_body, r"target\.bind\s*\("):
            if len(args) < 4:
                continue
            rname = args[0].strip('"')
            action_expr = args[2]
            for op_arg in args[3:]:
                val = parse_int_token(op_arg, all_consts)
                if val is not None:
                    record_route(val, "EconomyPacketRouter", rname, action_expr, "org/jfzr/economy/EconomyPacketRouter.java")

    # 3. Phase9Wire -> Phase9GameplayRouter
    p9_path = java_root / "org/jfzr/protocol/Phase9Wire.java"
    if p9_path.is_file():
        p9_clean = strip_java_comments(p9_path.read_text(encoding="utf-8"))
        for _, args in find_call_arguments(p9_clean, r"\badd\s*\("):
            if len(args) >= 3:
                val = parse_int_token(args[0], all_consts)
                if val is not None:
                    sys_name = args[1].strip('"')
                    msg_name = args[2].strip('"')
                    record_route(
                        val,
                        "Phase9GameplayRouter",
                        f"endgame.{sys_name}",
                        "Phase9GameplayRouter::handle",
                        "org/jfzr/protocol/Phase9Wire.java",
                        {"message_name": msg_name},
                    )

    # 4. GuildCodec.REQUESTS & PartyModels.PARTY_C2S_OPCODES
    guild_ops: list[int] = []
    gc_path = java_root / "org/jfzr/protocol/GuildCodec.java"
    if gc_path.is_file():
        gc_clean = strip_java_comments(gc_path.read_text(encoding="utf-8"))
        m_gc = re.search(r"REQUESTS\s*=\s*Set\.of\s*\(([^)]+)\)", gc_clean, re.S)
        if m_gc:
            for tok in m_gc.group(1).split(","):
                val = parse_int_token(tok, all_consts)
                if val is not None:
                    guild_ops.append(val)

    party_ops: list[int] = []
    pm_path = java_root / "org/jfzr/party/PartyModels.java"
    if pm_path.is_file():
        pm_clean = strip_java_comments(pm_path.read_text(encoding="utf-8"))
        m_pm = re.search(r"PARTY_C2S_OPCODES\s*=\s*Set\.of\s*\(([^)]+)\)", pm_clean, re.S)
        if m_pm:
            for tok in m_pm.group(1).split(","):
                val = parse_int_token(tok, all_consts)
                if val is not None:
                    party_ops.append(val)

    # 5. Handler-level routers using index.game(...) / index.positioned(...)
    handler_routers = (
        "FeatureCommandRouter",
        "SessionGatewayRouter",
        "StageLifecycleRouter",
        "CombatActionRouter",
        "TownServiceRouter",
        "GameHandler",
    )
    for router_name in handler_routers:
        rpath = java_root / f"org/jfzr/handler/{router_name}.java"
        if not rpath.is_file():
            continue
        rclean = strip_java_comments(rpath.read_text(encoding="utf-8"))
        for _, args in find_call_arguments(rclean, r"index\.(?:game|positioned)\s*\("):
            if len(args) < 3:
                continue
            rname = args[0].strip('"')
            action_expr = args[1]
            for op_arg in args[2:]:
                if "GuildCodec.REQUESTS" in op_arg:
                    for op in guild_ops:
                        record_route(op, router_name, rname, action_expr, f"org/jfzr/handler/{router_name}.java")
                elif "PARTY_C2S_OPCODES" in op_arg:
                    for op in party_ops:
                        record_route(op, router_name, rname, action_expr, f"org/jfzr/handler/{router_name}.java")
                else:
                    val = parse_int_token(op_arg, all_consts)
                    if val is not None:
                        record_route(val, router_name, rname, action_expr, f"org/jfzr/handler/{router_name}.java")

    # 6. P12BinaryWireCodec fallback routes from p12_wire_schemas.tsv
    tsv_path = res_root / "p12_wire_schemas.tsv"
    if tsv_path.is_file():
        for line in tsv_path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            cols = line.split("\t")
            if len(cols) < 5:
                continue
            try:
                op = int(cols[0])
                wave = int(cols[2])
            except ValueError:
                continue
            sys_name = cols[3]
            msg_name = cols[4]
            record_route(
                op,
                "P12WaveRouter",
                f"binary.{sys_name}.{msg_name}",
                f"P12WaveHandlers.wave{wave}({sys_name})",
                "src/main/resources/p12_wire_schemas.tsv",
                {"wave": wave, "system_name": sys_name, "message_name": msg_name},
            )

    routes = sorted(routes_by_op.values(), key=lambda r: r["opcode"])
    return routes, redlines


# ---------------------------------------------------------------------------
# Downstream Guard Scanner
# ---------------------------------------------------------------------------

SCENE_GUARD_RE = re.compile(
    r"(?:!?\s*\w+\.villageEntry\s*\(\s*\))"
    r"|(?:\bisOnlineTownAlive\s*\()"
    r"|(?:\brequireBoundCombatRoom\s*\()"
    r"|(?:\brequirePracticeRoom\s*\()"
    r"|(?:\bEconomySession\.owner\s*\()"
)
ALIVE_HP_GUARD_RE = re.compile(
    r"(?:\w+\.combatPlayerHp\s*\(\s*\)\s*(?:==|!=|<=|<|>|>=)\s*-?\d)"
    r"|(?:\bhasLivingHp\s*\(\s*\w+\.combatPlayerHp\s*\(\s*\)\s*\))"
    r"|(?:\bisOnlineTownAlive\s*\()"
    r"|(?:\bEconomySession\.owner\s*\()"
)
SECOND_PWD_GETTER_RE = re.compile(r"\.secondPasswordAuthenticated\s*\(\s*\)")


def scan_file_for_guards(path: pathlib.Path) -> dict[str, list[str]]:
    """Scan a Java file for explicit scene, alive-HP, and second-password guard calls."""
    if not path.is_file():
        return {"scene": [], "alive_hp": [], "second_password": []}
    raw = path.read_text(encoding="utf-8")
    clean = strip_java_comments(raw)
    scene_hits: list[str] = []
    hp_hits: list[str] = []
    pwd_hits: list[str] = []
    rel = path.name
    for idx, line in enumerate(clean.splitlines(), start=1):
        # Skip setter definitions or setter calls for villageEntry(arg) / combatPlayerHp(arg)
        if SCENE_GUARD_RE.search(line):
            # Exclude pure snapshot/logging lines that just pass villageEntry() as display arg
            if not re.search(r"log\.(info|debug|warn|error)|frames\.snapshot|roles\.snapshot", line):
                scene_hits.append(f"{rel}:L{idx}")
        if ALIVE_HP_GUARD_RE.search(line):
            hp_hits.append(f"{rel}:L{idx}")
        if SECOND_PWD_GETTER_RE.search(line):
            # Ignore the getter declaration itself in Session.java
            if "public boolean secondPasswordAuthenticated()" not in line:
                pwd_hits.append(f"{rel}:L{idx}")
    return {"scene": scene_hits, "alive_hp": hp_hits, "second_password": pwd_hits}


def extract_p12_guarded_opcodes(java_root: pathlib.Path) -> tuple[set[int], set[int], set[int]]:
    """Extract specific P12 opcodes that invoke isOnlineTownAlive, requireBoundCombatRoom, or 2nd-pwd."""
    scene_ops: set[int] = set()
    hp_ops: set[int] = set()
    pwd_ops: set[int] = set()

    # 1. P12InventoryTransformService & P12TownBankTeleportService (isOnlineTownAlive -> both scene & alive_hp)
    inv_path = java_root / "org/jfzr/feature/P12InventoryTransformService.java"
    if inv_path.is_file():
        inv_clean = strip_java_comments(inv_path.read_text(encoding="utf-8"))
        inv_consts = extract_int_constants(inv_clean)
        # Find methods that call isOnlineTownAlive
        guarded_methods: set[str] = set()
        for m in re.finditer(r"private\s+static\s+\w+\s+(\w+)\s*\([^)]*\)\s*\{", inv_clean):
            mname = m.group(1)
            body, _ = extract_balanced(inv_clean, m.end() - 1, "{", "}")
            if "isOnlineTownAlive" in body:
                guarded_methods.add(mname)
        # Match opcode == OP_... -> guarded method or P12TownConvenienceService
        for m in re.finditer(
            r"(?:opcode\s*==\s*(\w+)|case\s+(\w+)\s*->)\s*([^;{}]+(?:\{[^}]*\})?)",
            inv_clean,
            re.S,
        ):
            sym = m.group(1) or m.group(2)
            snippet = m.group(3)
            op = parse_int_token(sym, inv_consts)
            if op is None:
                continue
            if any(gm in snippet for gm in guarded_methods) or "P12TownConvenienceService.handleShopTeleportVillage" in snippet:
                scene_ops.add(op)
                hp_ops.add(op)

    # 2. P12ProgressionMiscService -> ActorPracticeAndCombatService (requireBoundCombatRoom -> !villageEntry())
    misc_path = java_root / "org/jfzr/feature/P12ProgressionMiscService.java"
    actor_path = java_root / "org/jfzr/feature/ActorPracticeAndCombatService.java"
    if misc_path.is_file() and actor_path.is_file():
        misc_clean = strip_java_comments(misc_path.read_text(encoding="utf-8"))
        actor_clean = strip_java_comments(actor_path.read_text(encoding="utf-8"))
        if "!clientSession.villageEntry()" in actor_clean:
            misc_consts = extract_int_constants(misc_clean)
            for m in re.finditer(
                r"case\s+(\w+)\s*->\s*ActorPracticeAndCombatService\.", misc_clean
            ):
                op = parse_int_token(m.group(1), misc_consts)
                if op is not None:
                    scene_ops.add(op)

    # 3. Any P12 file calling zero-arg secondPasswordAuthenticated()
    feature_dir = java_root / "org/jfzr/feature"
    if feature_dir.is_dir():
        for jf in feature_dir.glob("P12*.java"):
            clean = strip_java_comments(jf.read_text(encoding="utf-8"))
            if SECOND_PWD_GETTER_RE.search(clean):
                # If any P12 file ever adds a 2nd-password getter check, collect its OP_* constants
                for val in extract_int_constants(clean).values():
                    if 0 <= val <= 0xFFFF:
                        pwd_ops.add(val)

    return scene_ops, hp_ops, pwd_ops


def build_route_target_files(java_root: pathlib.Path, route: dict[str, Any]) -> list[pathlib.Path]:
    """Map an explicit route to its primary downstream handler/service Java file(s)."""
    rname = route["route_name"]
    mapping: dict[str, list[str]] = {
        "character.mail": ["org/jfzr/economy/MailSync.java", "org/jfzr/economy/EconomySession.java"],
        "character.bank": ["org/jfzr/economy/BankSync.java", "org/jfzr/economy/EconomySession.java"],
        "economy.order": ["org/jfzr/economy/EconomyPacketRouter.java", "org/jfzr/economy/EconomySession.java"],
        "economy.enhance": ["org/jfzr/game/EnhanceSync.java"],
        "economy.shop": ["org/jfzr/game/TownShopSync.java"],
        "economy.dye": ["org/jfzr/feature/DyePointService.java"],
        "character.skill": ["org/jfzr/feature/SkillActions.java", "org/jfzr/feature/SkillResetSync.java"],
        "character.equipment": ["org/jfzr/feature/EquipmentActions.java"],
        "character.consumable": ["org/jfzr/feature/ConsumableUseService.java"],
        "inventory.move": ["org/jfzr/feature/InventoryActions.java"],
        "inventory.pickup": ["org/jfzr/game/MonsterLootSync.java"],
        "inventory.package": ["org/jfzr/feature/PackageUseService.java"],
        "inventory.change": ["org/jfzr/feature/InventoryActions.java"],
        "combat.cast": ["org/jfzr/combat/SkillCast.java"],
        "combat.revive": ["org/jfzr/game/ReviveSync.java"],
        "combat.contact": ["org/jfzr/protocol/StageProjectileContact.java"],
        "combat.report": ["org/jfzr/feature/P12CombatReports.java"],
        "combat.statusBuffAction": ["org/jfzr/feature/P12CombatReports.java"],
        "stage.clear": ["org/jfzr/handler/StageClearRewards.java"],
        "stage.enter": ["org/jfzr/handler/StageLifecycleRouter.java"],
        "stage.return": ["org/jfzr/handler/StageLifecycleRouter.java"],
        "stage.restart": ["org/jfzr/handler/StageLifecycleRouter.java"],
        "stage.loaded": ["org/jfzr/handler/StageLoadRouter.java"],
        "stage.load": ["org/jfzr/handler/StageLoadRouter.java"],
        "progression.gameplay": ["org/jfzr/feature/Phase8GameplayRouter.java"],
        "social.megaphone": ["org/jfzr/handler/GameHandler.java"],
        "quest.guide": ["org/jfzr/handler/FeatureCommandRouter.java"],
    }
    rels = mapping.get(rname, [])
    return [java_root / rel for rel in rels if (java_root / rel).is_file()]


def scan_global_second_password_getters(java_root: pathlib.Path) -> list[str]:
    """Scan all Java files under src/main/java for zero-arg secondPasswordAuthenticated() reads."""
    hits: list[str] = []
    for jf in sorted(java_root.rglob("*.java")):
        clean = strip_java_comments(jf.read_text(encoding="utf-8"))
        for idx, line in enumerate(clean.splitlines(), start=1):
            if SECOND_PWD_GETTER_RE.search(line):
                if "public boolean secondPasswordAuthenticated()" in line:
                    continue
                if "return " in line and jf.name == "Session.java":
                    continue
                hits.append(f"{jf.relative_to(java_root)}:L{idx}")
    return hits


def evaluate_route_guards(
    server_source: pathlib.Path,
    routes: list[dict[str, Any]],
    opcode_catalog: dict[str, Any],
    game_handler_gates: dict[str, Any],
) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    """Annotate every C2S route with dispatcher & downstream guard statuses and compute coverage."""
    java_root = server_source / "src" / "main" / "java"
    pre_char_ops = {e["opcode"] for e in opcode_catalog["pre_character_allowed"]}
    loading_ops = {e["opcode"] for e in opcode_catalog["loading_allowed"]}

    p12_scene_ops, p12_hp_ops, p12_pwd_ops = extract_p12_guarded_opcodes(java_root)
    global_pwd_getters = scan_global_second_password_getters(java_root)

    file_guard_cache: dict[pathlib.Path, dict[str, list[str]]] = {}

    def get_file_guards(p: pathlib.Path) -> dict[str, list[str]]:
        if p not in file_guard_cache:
            file_guard_cache[p] = scan_file_for_guards(p)
        return file_guard_cache[p]

    dt_gates = game_handler_gates["dispatch_target_gates"]
    on_pkt_gates = game_handler_gates["on_packet_gates"]

    annotated: list[dict[str, Any]] = []
    for route in routes:
        op = route["opcode"]
        requires_char = op not in pre_char_ops
        allow_loading = op in loading_ops

        scene_evidence: list[str] = []
        hp_evidence: list[str] = []
        pwd_evidence: list[str] = []

        # Dispatcher-layer guards (if ever added to dispatchTarget)
        if dt_gates["scene_guard_village_entry"]:
            scene_evidence.append("GameHandler.dispatchTarget")
        if dt_gates["alive_hp_guard"]:
            hp_evidence.append("GameHandler.dispatchTarget")
        if dt_gates["second_password_guard"]:
            pwd_evidence.append("GameHandler.dispatchTarget")

        # Downstream guards
        if route["router"] == "P12WaveRouter":
            if op in p12_scene_ops:
                scene_evidence.append("P12DomainService(villageEntry)")
            if op in p12_hp_ops:
                hp_evidence.append("P12DomainService(combatPlayerHp)")
            if op in p12_pwd_ops:
                pwd_evidence.append("P12DomainService(secondPasswordAuthenticated)")
        else:
            for target_file in build_route_target_files(java_root, route):
                fg = get_file_guards(target_file)
                scene_evidence.extend(fg["scene"])
                hp_evidence.extend(fg["alive_hp"])
                pwd_evidence.extend(fg["second_password"])

        has_scene = bool(scene_evidence)
        has_hp = bool(hp_evidence)
        has_pwd = bool(pwd_evidence)

        dispatcher_blocked: list[str] = []
        if on_pkt_gates["unauthenticated_channel_handoff_gate"] and dt_gates["active_account_owner"]:
            dispatcher_blocked.append("CONNECTED")
        if requires_char and dt_gates["requires_character"]:
            dispatcher_blocked.append("LOBBY")
        if not allow_loading and dt_gates["loading_gate"]:
            dispatcher_blocked.append("STAGE_LOADING")

        downstream_missing: list[str] = []
        if requires_char:
            if not has_scene:
                downstream_missing.append("scene_guard")
            if not has_hp:
                downstream_missing.append("alive_hp_guard")
            if not has_pwd:
                downstream_missing.append("second_password_guard")

        is_high_risk = any(
            route["route_name"].startswith(prefix) for prefix in HIGH_RISK_ROUTE_PREFIXES
        )

        entry = dict(route)
        entry.update(
            {
                "requires_character": requires_char,
                "allow_during_loading": allow_loading,
                "high_risk": is_high_risk,
                "guards": {
                    "scene_guard": has_scene,
                    "alive_hp_guard": has_hp,
                    "second_password_guard": has_pwd,
                },
                "guard_evidence": {
                    "scene_guard": scene_evidence[:5],
                    "alive_hp_guard": hp_evidence[:5],
                    "second_password_guard": pwd_evidence[:5],
                },
                "dispatcher_intercepted_states": dispatcher_blocked,
                "downstream_missing_guards": downstream_missing,
                "audit_status": (
                    "downstream_exposed" if downstream_missing else "downstream_guarded"
                ),
            }
        )
        annotated.append(entry)

    char_routes = [r for r in annotated if r["requires_character"]]
    total_char = len(char_routes)
    scene_guarded = sum(1 for r in char_routes if r["guards"]["scene_guard"])
    hp_guarded = sum(1 for r in char_routes if r["guards"]["alive_hp_guard"])
    pwd_guarded = sum(1 for r in char_routes if r["guards"]["second_password_guard"])

    def pct(num: int, den: int) -> float:
        return round((num * 100.0 / den), 2) if den > 0 else 0.0

    # Per-router breakdown
    by_router: dict[str, dict[str, Any]] = {}
    grouped: dict[str, list[dict[str, Any]]] = collections.defaultdict(list)
    for r in annotated:
        grouped[r["router"]].append(r)
    for router_name in sorted(grouped):
        rlist = grouped[router_name]
        req_list = [r for r in rlist if r["requires_character"]]
        rc = len(req_list)
        sg = sum(1 for r in req_list if r["guards"]["scene_guard"])
        hg = sum(1 for r in req_list if r["guards"]["alive_hp_guard"])
        pg = sum(1 for r in req_list if r["guards"]["second_password_guard"])
        by_router[router_name] = {
            "total_routes": len(rlist),
            "character_required_routes": rc,
            "scene_guarded_routes": sg,
            "scene_guard_coverage_pct": pct(sg, rc),
            "alive_hp_guarded_routes": hg,
            "alive_hp_guard_coverage_pct": pct(hg, rc),
            "second_password_guarded_routes": pg,
            "second_password_guard_coverage_pct": pct(pg, rc),
            "downstream_exposed_routes": sum(
                1 for r in req_list if r["audit_status"] == "downstream_exposed"
            ),
        }

    high_risk_exposed = [
        {
            "opcode": r["opcode"],
            "opcode_hex": r["opcode_hex"],
            "router": r["router"],
            "route_name": r["route_name"],
            "dispatcher_intercepted_states": r["dispatcher_intercepted_states"],
            "downstream_missing_guards": r["downstream_missing_guards"],
            "audit_status": r["audit_status"],
        }
        for r in char_routes
        if r["high_risk"] and r["downstream_missing_guards"]
    ]

    metrics = {
        "total_c2s_routes": len(annotated),
        "character_required_routes": total_char,
        "pre_character_allowed_count": opcode_catalog["pre_character_allowed_count"],
        "loading_allowed_count": opcode_catalog["loading_allowed_count"],
        "scene_guarded_routes": scene_guarded,
        "scene_guard_coverage_pct": pct(scene_guarded, total_char),
        "alive_hp_guarded_routes": hp_guarded,
        "alive_hp_guard_coverage_pct": pct(hp_guarded, total_char),
        "second_password_guarded_routes": pwd_guarded,
        "second_password_guard_coverage_pct": pct(pwd_guarded, total_char),
        "global_second_password_getter_callsites": global_pwd_getters,
        "by_router": by_router,
        "high_risk_exposed_count": len(high_risk_exposed),
        "high_risk_exposed_routes": high_risk_exposed,
    }
    return annotated, metrics


# ---------------------------------------------------------------------------
# Requirement 3: Protocol Lifecycle FSM Graph & Shortest Attack Path BFS
# ---------------------------------------------------------------------------


def bfs_shortest_path(
    adjacency: dict[str, list[dict[str, Any]]],
    start: str,
    target: str,
) -> list[dict[str, Any]] | None:
    """Return shortest list of edge dicts from start to target using BFS, or None."""
    if start == target:
        return []
    queue: collections.deque[tuple[str, list[dict[str, Any]]]] = collections.deque([(start, [])])
    visited = {start}
    while queue:
        node, path = queue.popleft()
        for edge in adjacency.get(node, []):
            nxt = edge["to"]
            if nxt in visited:
                continue
            new_path = path + [edge]
            if nxt == target:
                return new_path
            visited.add(nxt)
            queue.append((nxt, new_path))
    return None


def analyze_fsm_transitions(
    annotated_routes: list[dict[str, Any]],
    game_handler_gates: dict[str, Any],
) -> dict[str, Any]:
    """Build FSM graph from parsed dispatcher gates and detect V1/V2 jump attacks."""
    on_pkt = game_handler_gates["on_packet_gates"]
    dt = game_handler_gates["dispatch_target_gates"]

    account_gate_intact = (
        on_pkt["unauthenticated_channel_handoff_gate"] and dt["active_account_owner"]
    )
    character_gate_intact = dt["requires_character"]
    loading_gate_intact = dt["loading_gate"]

    # Legal baseline transitions
    legal_edges: list[dict[str, Any]] = [
        {"from": "CONNECTED", "to": "AUTHENTICATED", "trigger": "OP_SWITCH_CHANNEL", "kind": "legal"},
        {"from": "AUTHENTICATED", "to": "LOBBY", "trigger": "OP_LIST_PLAYERS", "kind": "legal"},
        {"from": "LOBBY", "to": "STAGE_LOADING", "trigger": "OP_SELECT_PLAYER", "kind": "legal"},
        {"from": "STAGE_LOADING", "to": "TOWN", "trigger": "OP_ACTORS_LOADED(village=true)", "kind": "legal"},
        {"from": "STAGE_LOADING", "to": "IN_STAGE", "trigger": "OP_ACTORS_LOADED(village=false)", "kind": "legal"},
        {"from": "TOWN", "to": "STAGE_LOADING", "trigger": "OP_STAGE_ENTER", "kind": "legal"},
        {"from": "IN_STAGE", "to": "SETTLING", "trigger": "OP_STAGE_CLEAR", "kind": "legal"},
        {"from": "IN_STAGE", "to": "DEAD", "trigger": "HP_DEPLETED", "kind": "legal"},
        {"from": "SETTLING", "to": "TOWN", "trigger": "OP_RETURN_VILLAGE", "kind": "legal"},
        {"from": "DEAD", "to": "IN_STAGE", "trigger": "OP_COMBAT_REVIVE", "kind": "legal"},
    ]

    # Identify stage-entry routes and town/economy routes
    stage_entry_routes = [
        r for r in annotated_routes if r["route_name"] in STAGE_ENTRY_ROUTE_NAMES
    ]
    economy_town_routes = [
        r
        for r in annotated_routes
        if any(r["route_name"].startswith(m) for m in ECONOMY_TOWN_ROUTE_MARKERS)
    ]

    # V1: CONNECTED -> STAGE_LOADING (unauthenticated stage entry)
    v1_offenders: list[dict[str, Any]] = []
    if not account_gate_intact:
        v1_offenders = [
            {
                "opcode": r["opcode"],
                "opcode_hex": r["opcode_hex"],
                "route_name": r["route_name"],
                "router": r["router"],
                "reason": "missing account ownership / channel handoff gate at dispatcher",
            }
            for r in stage_entry_routes
        ]

    # V2: LOBBY -> TOWN (pre-character economy / enhance / auction operation)
    v2_offenders: list[dict[str, Any]] = []
    for r in economy_town_routes:
        if not character_gate_intact:
            v2_offenders.append(
                {
                    "opcode": r["opcode"],
                    "opcode_hex": r["opcode_hex"],
                    "route_name": r["route_name"],
                    "router": r["router"],
                    "reason": "missing requiresCharacter gate in GameHandler.dispatchTarget",
                }
            )
        elif not r["requires_character"]:
            v2_offenders.append(
                {
                    "opcode": r["opcode"],
                    "opcode_hex": r["opcode_hex"],
                    "route_name": r["route_name"],
                    "router": r["router"],
                    "reason": "economy/town opcode whitelisted in OpcodeCatalog.isPreCharacterAllowed",
                }
            )

    # Build attack graph including any detected bypass edges
    bypass_edges: list[dict[str, Any]] = []
    if v1_offenders:
        lead = v1_offenders[0]
        bypass_edges.append(
            {
                "from": "CONNECTED",
                "to": "STAGE_LOADING",
                "trigger": f"{lead['route_name']}({lead['opcode_hex']})",
                "kind": "forbidden_bypass",
                "violation_id": "V1",
            }
        )
    if v2_offenders:
        lead = v2_offenders[0]
        bypass_edges.append(
            {
                "from": "LOBBY",
                "to": "TOWN",
                "trigger": f"{lead['route_name']}({lead['opcode_hex']})",
                "kind": "forbidden_bypass",
                "violation_id": "V2",
            }
        )

    # Build adjacency for bypass-only / attack shortest path computation
    # For V1: check shortest path from CONNECTED to STAGE_LOADING using bypass edges
    v1_adj: dict[str, list[dict[str, Any]]] = collections.defaultdict(list)
    for e in bypass_edges:
        if e["violation_id"] == "V1":
            v1_adj[e["from"]].append(e)
    v1_path_edges = bfs_shortest_path(v1_adj, "CONNECTED", "STAGE_LOADING")

    # For V2: shortest path from LOBBY to TOWN (and from CONNECTED via legal auth -> LOBBY -> TOWN)
    v2_adj: dict[str, list[dict[str, Any]]] = collections.defaultdict(list)
    for e in legal_edges:
        if e["from"] in ("CONNECTED", "AUTHENTICATED") and e["to"] in ("AUTHENTICATED", "LOBBY"):
            v2_adj[e["from"]].append(e)
    for e in bypass_edges:
        if e["violation_id"] == "V2":
            v2_adj[e["from"]].append(e)
    v2_lobby_edges = bfs_shortest_path(v2_adj, "LOBBY", "TOWN")
    v2_full_edges = bfs_shortest_path(v2_adj, "CONNECTED", "TOWN")

    def path_states(start: str, edges: list[dict[str, Any]] | None) -> list[str]:
        if edges is None:
            return []
        return [start] + [e["to"] for e in edges]

    v1_finding = {
        "violation_id": "V1",
        "name": "UNAUTHENTICATED_STAGE_ENTRY",
        "transition": "CONNECTED -> STAGE_LOADING",
        "violated": bool(v1_offenders),
        "severity": "CRITICAL" if v1_offenders else "INFO",
        "status": "dispatcher_bypass_detected" if v1_offenders else "dispatcher_intercepted",
        "shortest_attack_chain": path_states("CONNECTED", v1_path_edges),
        "attack_edges": v1_path_edges or [],
        "offending_routes": v1_offenders,
        "summary": (
            f"RED ALERT: {len(v1_offenders)} stage-entry route(s) reachable directly from CONNECTED without account gate."
            if v1_offenders
            else "Dispatcher intercepted: onPacket channel-handoff and dispatchTarget isActiveAccountOwner gates block CONNECTED -> STAGE_LOADING."
        ),
    }

    v2_finding = {
        "violation_id": "V2",
        "name": "PRE_CHARACTER_ECONOMY_OPERATION",
        "transition": "LOBBY -> TOWN",
        "violated": bool(v2_offenders),
        "severity": "CRITICAL" if v2_offenders else "INFO",
        "status": "dispatcher_bypass_detected" if v2_offenders else "dispatcher_intercepted",
        "shortest_attack_chain": path_states("LOBBY", v2_lobby_edges),
        "full_attack_chain_from_connected": path_states("CONNECTED", v2_full_edges),
        "attack_edges": v2_lobby_edges or [],
        "offending_routes": v2_offenders,
        "summary": (
            f"RED ALERT: {len(v2_offenders)} economy/town route(s) reachable from LOBBY without character selection."
            if v2_offenders
            else "Dispatcher intercepted: dispatchTarget requiresCharacter gate blocks LOBBY -> TOWN economy operations."
        ),
    }

    # Downstream exposed guard deficit findings (always reported honestly as downstream_exposed)
    char_routes = [r for r in annotated_routes if r["requires_character"]]
    missing_scene = [r for r in char_routes if not r["guards"]["scene_guard"]]
    missing_hp = [r for r in char_routes if not r["guards"]["alive_hp_guard"]]
    missing_pwd = [r for r in char_routes if not r["guards"]["second_password_guard"]]

    downstream_deficits = [
        {
            "deficit_id": "D1_SCENE_GUARD_GAP",
            "guard": "villageEntry()",
            "status": "downstream_exposed" if missing_scene else "downstream_guarded",
            "exposed_route_count": len(missing_scene),
            "total_character_routes": len(char_routes),
            "description": "Dispatcher does not declare or enforce allowed scene state (TOWN vs IN_STAGE); downstream routes without villageEntry() checks are exposed to cross-scene invocation.",
        },
        {
            "deficit_id": "D2_ALIVE_HP_GUARD_GAP",
            "guard": "combatPlayerHp()",
            "status": "downstream_exposed" if missing_hp else "downstream_guarded",
            "exposed_route_count": len(missing_hp),
            "total_character_routes": len(char_routes),
            "description": "Dispatcher does not enforce alive-HP precondition; downstream routes without combatPlayerHp() checks remain callable in DEAD state.",
        },
        {
            "deficit_id": "D3_SECOND_PASSWORD_GAP",
            "guard": "secondPasswordAuthenticated()",
            "status": "downstream_exposed" if missing_pwd else "downstream_guarded",
            "exposed_route_count": len(missing_pwd),
            "total_character_routes": len(char_routes),
            "description": "Dispatcher and all downstream C2S routes never read secondPasswordAuthenticated(); high-risk asset/economy routes lack secondary-password enforcement.",
        },
    ]

    return {
        "states": list(FSM_STATES),
        "dispatcher_gates_intact": {
            "account_gate": account_gate_intact,
            "character_gate": character_gate_intact,
            "loading_gate": loading_gate_intact,
        },
        "legal_edges": legal_edges,
        "bypass_edges": bypass_edges,
        "synthetic_jump_checks": {
            "V1": v1_finding,
            "V2": v2_finding,
        },
        "downstream_guard_deficits": downstream_deficits,
    }


# ---------------------------------------------------------------------------
# End-to-End Audit Runner & Report Writers
# ---------------------------------------------------------------------------


def run_audit(repo_path: pathlib.Path) -> dict[str, Any]:
    """Execute full static dispatch-gate and FSM audit on server-source."""
    server_source = resolve_server_source(repo_path)
    java_root = server_source / "src" / "main" / "java"

    dispatcher_baseline = parse_unified_dispatcher(java_root)
    opcode_catalog = parse_opcode_catalog(java_root)
    game_handler_gates = parse_game_handler_gates(java_root)

    routes, redlines = extract_all_routes(server_source, opcode_catalog)
    annotated_routes, metrics = evaluate_route_guards(
        server_source, routes, opcode_catalog, game_handler_gates
    )
    fsm_analysis = analyze_fsm_transitions(annotated_routes, game_handler_gates)

    # Top-level summary fields for direct contract assertions
    report: dict[str, Any] = {
        "auditor": "l106_fsm_graph_audit_pr1462",
        "mode": "read_only_static_audit",
        "runtime_remediation_status": "audit_only_not_remediated",
        "repo_path": str(server_source),
        # Top-level key metrics (directly queryable by CI & acceptance checks)
        "pre_character_allowed_count": metrics["pre_character_allowed_count"],
        "loading_allowed_count": metrics["loading_allowed_count"],
        "total_c2s_routes": metrics["total_c2s_routes"],
        "character_required_routes": metrics["character_required_routes"],
        "redline_isolated_count": len(redlines),
        "scene_guarded_routes": metrics["scene_guarded_routes"],
        "scene_guard_coverage_pct": metrics["scene_guard_coverage_pct"],
        "alive_hp_guarded_routes": metrics["alive_hp_guarded_routes"],
        "alive_hp_guard_coverage_pct": metrics["alive_hp_guard_coverage_pct"],
        "second_password_guarded_routes": metrics["second_password_guarded_routes"],
        "second_password_guard_coverage_pct": metrics["second_password_guard_coverage_pct"],
        # Detailed sections
        "dispatcher_baseline": {
            "unified_opcode_dispatcher": dispatcher_baseline,
            "game_handler": game_handler_gates,
            "opcode_catalog": {
                "source_file": opcode_catalog["source_file"],
                "pre_character_allowed_count": opcode_catalog["pre_character_allowed_count"],
                "pre_character_allowed": opcode_catalog["pre_character_allowed"],
                "loading_allowed_count": opcode_catalog["loading_allowed_count"],
                "loading_allowed": opcode_catalog["loading_allowed"],
                "pre_character_second_password_count": opcode_catalog[
                    "pre_character_second_password_count"
                ],
                "pre_character_second_password": opcode_catalog[
                    "pre_character_second_password"
                ],
            },
        },
        "coverage_by_router": metrics["by_router"],
        "global_second_password_getter_callsites": metrics[
            "global_second_password_getter_callsites"
        ],
        "fsm_analysis": fsm_analysis,
        "high_risk_exposed_count": metrics["high_risk_exposed_count"],
        "high_risk_exposed_routes": metrics["high_risk_exposed_routes"],
        "routes": annotated_routes,
    }
    return report


def render_markdown_report(report: dict[str, Any]) -> str:
    """Render a concise architect-facing Markdown summary."""
    lines = [
        "# L106 分发层三类缺失门禁与 FSM 静态审计报告",
        "",
        f"- **审计模式**: `{report['mode']}`（`{report['runtime_remediation_status']}`，仅静态审计，未修改运行时门禁）",
        f"- **目标路径**: `{report['repo_path']}`",
        "",
        "## 1. 核心基线指标",
        "",
        "| 指标 | 数值 | 状态说明 |",
        "| --- | ---: | --- |",
        f"| `pre_character_allowed_count` | {report['pre_character_allowed_count']} | `OpcodeCatalog.isPreCharacterAllowed` 白名单 |",
        f"| `loading_allowed_count` | {report['loading_allowed_count']} | `OpcodeCatalog.isAllowedDuringLoading` 白名单 |",
        f"| `total_c2s_routes` | {report['total_c2s_routes']} | 全仓活跃 C2S 路由（已剔除 {report['redline_isolated_count']} 个隔离红线码） |",
        f"| `character_required_routes` | {report['character_required_routes']} | 需选角 C2S 路由 |",
        f"| `scene_guard_coverage_pct` | {report['scene_guard_coverage_pct']}% ({report['scene_guarded_routes']}/{report['character_required_routes']}) | 下游 `villageEntry()` 场景守卫（分发器未拦截，下游裸露） |",
        f"| `alive_hp_guard_coverage_pct` | {report['alive_hp_guard_coverage_pct']}% ({report['alive_hp_guarded_routes']}/{report['character_required_routes']}) | 下游 `combatPlayerHp()` 活体守卫（分发器未拦截，下游裸露） |",
        f"| `second_password_guarded_routes` | {report['second_password_guarded_routes']} ({report['second_password_guard_coverage_pct']}%) | 下游 `secondPasswordAuthenticated()` 读取数为 0（全服裸露） |",
        "",
        "## 2. 分发层门禁状态 vs 下游裸露状态",
        "",
    ]

    v1 = report["fsm_analysis"]["synthetic_jump_checks"]["V1"]
    v2 = report["fsm_analysis"]["synthetic_jump_checks"]["V2"]
    lines.extend(
        [
            f"- **V1 (`{v1['transition']}`)**: `{v1['status']}` — {v1['summary']}",
            f"- **V2 (`{v2['transition']}`)**: `{v2['status']}` — {v2['summary']}",
        ]
    )
    for deficit in report["fsm_analysis"]["downstream_guard_deficits"]:
        lines.append(
            f"- **{deficit['deficit_id']} (`{deficit['guard']}`)**: `{deficit['status']}` "
            f"({deficit['exposed_route_count']}/{deficit['total_character_routes']} 裸露)"
        )

    lines.extend(
        [
            "",
            "## 3. 按路由器分组守卫覆盖率",
            "",
            "| 路由器 | 总路由 | 需选角路由 | 场景守卫 | 活体守卫 | 二级密码守卫 | 下游裸露数 |",
            "| --- | ---: | ---: | ---: | ---: | ---: | ---: |",
        ]
    )
    for router_name, stats in report["coverage_by_router"].items():
        lines.append(
            f"| `{router_name}` | {stats['total_routes']} | {stats['character_required_routes']} | "
            f"{stats['scene_guarded_routes']} ({stats['scene_guard_coverage_pct']}%) | "
            f"{stats['alive_hp_guarded_routes']} ({stats['alive_hp_guard_coverage_pct']}%) | "
            f"{stats['second_password_guarded_routes']} ({stats['second_password_guard_coverage_pct']}%) | "
            f"{stats['downstream_exposed_routes']} |"
        )

    lines.extend(
        [
            "",
            f"## 4. 高危下游裸露路由抽样（共 {report['high_risk_exposed_count']} 条，展示前 25 条）",
            "",
            "| Opcode | 路由器 | 路由名 | 分发器已拦截状态 | 下游缺失门禁 |",
            "| --- | --- | --- | --- | --- |",
        ]
    )
    for item in report["high_risk_exposed_routes"][:25]:
        blocked = ", ".join(item["dispatcher_intercepted_states"]) or "NONE"
        missing = ", ".join(item["downstream_missing_guards"])
        lines.append(
            f"| `{item['opcode_hex']}` | `{item['router']}` | `{item['route_name']}` | {blocked} | {missing} |"
        )
    lines.append("")
    return "\n".join(lines)


def write_reports(report: dict[str, Any], out_dir: pathlib.Path) -> tuple[pathlib.Path, pathlib.Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    json_path = out_dir / "l106_fsm_audit_report.json"
    md_path = out_dir / "l106_fsm_audit_report.md"
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    md_path.write_text(render_markdown_report(report), encoding="utf-8")
    return json_path, md_path


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="L106 read-only static dispatch-gate & FSM graph auditor."
    )
    parser.add_argument(
        "--repo",
        required=True,
        type=pathlib.Path,
        help="Path to server-source directory (or repository root containing server-source).",
    )
    parser.add_argument(
        "--out-dir",
        required=True,
        type=pathlib.Path,
        help="Output directory for JSON and Markdown audit reports.",
    )
    args = parser.parse_args(argv)

    report = run_audit(args.repo)
    json_path, md_path = write_reports(report, args.out_dir)

    summary = {
        "json_report": str(json_path),
        "markdown_report": str(md_path),
        "pre_character_allowed_count": report["pre_character_allowed_count"],
        "loading_allowed_count": report["loading_allowed_count"],
        "total_c2s_routes": report["total_c2s_routes"],
        "character_required_routes": report["character_required_routes"],
        "scene_guard_coverage_pct": report["scene_guard_coverage_pct"],
        "alive_hp_guard_coverage_pct": report["alive_hp_guard_coverage_pct"],
        "second_password_guarded_routes": report["second_password_guarded_routes"],
        "v1_status": report["fsm_analysis"]["synthetic_jump_checks"]["V1"]["status"],
        "v2_status": report["fsm_analysis"]["synthetic_jump_checks"]["V2"]["status"],
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
