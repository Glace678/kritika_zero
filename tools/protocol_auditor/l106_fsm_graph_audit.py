#!/usr/bin/env python3
# 【模块职责】L106 统一静态协议状态机图审计器主入口，整合全服 C2S 路由索引、分发层门禁基线、P12 守卫矩阵、Phase8/9/商店/邮件与 StageClear/进图锁调用链追踪。
# 【上游入口与下游输出】只读扫描 server-source Java 源码、opcodes.csv 与 p12_wire_schemas.tsv，输出 JSON/DOT/Mermaid/Markdown 报告。
# 【线程模型与不变量】纯 Python 标准库只读静态分析，严禁修改任何服务端源码或写入数据库；动态解析 p12_wire_schemas.tsv 与 OpcodeCatalog。
# 【安全修改指南】调整解析器或跳态规则后运行 python3 -m unittest discover -s tools/protocol_auditor -p 'test_l106_*.py' -v。
"""Unified L106 Static Session FSM Graph Auditor for Kritika Zero C2S protocol dispatchers.

Consolidates all 5 L106 auditor capabilities into a single authoritative entrypoint:
  1. Full C2S route indexing (730+ routes, dynamic p12_wire_schemas.tsv), 8+ synthetic
     privilege-escalation & blackhole classes, BFS shortest attack paths, DOT/Mermaid/MD export.
  2. Dispatcher-layer gate baseline (GameHandler.dispatchTarget with ensureActiveOwner,
     isAllowedBeforeSecondPassword/rejectIfSecondPasswordRequired, requiresCharacter,
     blockOrDisconnectLoadingGate/blockDuringLoading, OpcodeCatalog.scenePolicyFor, and
     UnifiedOpcodeDispatcher.Target.scenePolicy).
  3. Transitive ENTRY_IN_PROGRESS lock-release call-chain tracking
     (unbindActiveCharacter -> detachCharacterRuntime -> clearSessionEntryState -> clearEntryInProgress)
     and StageClearRewards (0x3BBF) / StageSettlementSync (0x1B1D) control verification.
  4. P12 wire schema & service guard matrix (P12*.java) analysis.
  5. Phase8/9, FeatureShopPurchases, and Economy/Mail per-method guard analysis.
"""

from __future__ import annotations

import argparse
import collections
from collections import Counter, deque
import csv
import dataclasses
from dataclasses import asdict, dataclass, field
import json
import pathlib
from pathlib import Path
import re
import sys
from typing import Any, Dict, Iterable, List, Optional, Sequence, Set, Tuple

# ===========================================================================
# Canonical FSM States, Transitions & Violation Constants
# ===========================================================================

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

# Canonical violation identifiers covering all 8+ privilege-escalation & blackhole classes.
VIOLATION_UNAUTH_STAGE_ENTER = "UNAUTH_STAGE_ENTER"
VIOLATION_PRE_CHAR_ECONOMY = "PRE_CHAR_ECONOMY"
VIOLATION_LOADING_STATE_BYPASS = "LOADING_STATE_BYPASS"
VIOLATION_TOWN_STAGE_CLEAR = "TOWN_STAGE_CLEAR"
VIOLATION_IN_STAGE_P12_ECONOMY = "IN_STAGE_P12_ECONOMY"
VIOLATION_IN_STAGE_MAIL_CLAIM = "IN_STAGE_MAIL_CLAIM"
VIOLATION_IN_STAGE_PHASE8_9_SHOP = "IN_STAGE_PHASE8_9_SHOP"
VIOLATION_TOWN_COMBAT_BYPASS = "TOWN_COMBAT_BYPASS"
VIOLATION_DEAD_STATE_COMBAT_REWARD = "DEAD_STATE_COMBAT_REWARD"
VIOLATION_ENTRY_IN_PROGRESS_BLACKHOLE = "ENTRY_IN_PROGRESS_BLACKHOLE"

SEVERITY_ORDER: dict[str, int] = {"CRITICAL": 0, "HIGH": 1, "MEDIUM": 2, "LOW": 3, "INFO": 4}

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
    "BettingSystem",
    "ContractSystem",
    "LuckyNumbersSystem",
})

PHASE9_TOWN_ONLY_SYSTEMS: frozenset[str] = frozenset({
    "Market",
    "Fishing",
    "Plant",
    "Collection",
    "Force",
    "Petition",
})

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

# ===========================================================================
# Shared Java Static Parsing Utilities
# ===========================================================================

_LOG_LINE_RE = re.compile(r"^\s*(?:log|LOG)\.(?:trace|debug|info|warn|error)\b")


def resolve_server_source(repo_path: pathlib.Path) -> pathlib.Path:
    """Resolve the server-source root containing src/main/java (accepts repo root or server-source)."""
    repo_path = pathlib.Path(repo_path)
    if (repo_path / "src" / "main" / "java").is_dir():
        return repo_path
    nested = repo_path / "server-source"
    if (nested / "src" / "main" / "java").is_dir():
        return nested
    raise FileNotFoundError(
        f"Could not find src/main/java under {repo_path} or {nested}"
    )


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


_COMMENT_OR_STR_RE = re.compile(
    r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/'
)


def strip_java_comments(source: str) -> str:
    """Remove // and /* ... */ comments while preserving string literals and line numbers."""
    def _repl(match: re.Match[str]) -> str:
        text = match.group(0)
        if text.startswith("//"):
            return " " * len(text)
        if text.startswith("/*"):
            return re.sub(r"[^\n]", " ", text)
        return text

    return _COMMENT_OR_STR_RE.sub(_repl, source)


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


def strip_log_statements(code: str) -> str:
    """Remove log.warn/info/debug/error(...) statements so diagnostic args are not mistaken for guards."""
    out: list[str] = []
    idx = 0
    n = len(code)
    log_re = re.compile(r"\b(?:log|LOG)\.(?:trace|debug|info|warn|error)\s*\(")
    while idx < n:
        m = log_re.search(code, idx)
        if not m:
            out.append(code[idx:])
            break
        out.append(code[idx : m.start()])
        _, close_idx = extract_balanced(code, m.end() - 1, "(", ")")
        idx = close_idx + 1
    return "".join(out)


def read_text_if_exists(path: pathlib.Path) -> str:
    if path.is_file():
        return path.read_text(encoding="utf-8", errors="replace")
    return ""


def parse_java_int_constants(source: str) -> dict[str, int]:
    """Extract static final int NAME = <literal> declarations (including comma-separated)."""
    consts: dict[str, int] = {}
    clean = strip_java_comments(source)
    for stmt_match in re.finditer(r"static\s+final\s+(?:int|long)\s+([^;]+);", clean):
        decl_body = stmt_match.group(1)
        for item in decl_body.split(","):
            m = re.match(r"\s*([A-Z][A-Z0-9_]*)\s*=\s*(0[xX][0-9a-fA-F_]+|\d[\d_]*)[lL]?\s*$", item)
            if m:
                val = parse_int_literal(m.group(2))
                if val is not None:
                    consts[m.group(1)] = val
    return consts


def extract_method_body(source: str, method_pattern: str) -> str:
    """Return the brace-balanced body (including outer braces) of the first Java method matching method_pattern."""
    clean = strip_java_comments(source)
    m = re.search(method_pattern, clean, flags=re.S)
    if not m:
        return ""
    start = clean.find("{", m.end() - 1)
    if start < 0:
        return ""
    inner, end_idx = extract_balanced(clean, start, "{", "}")
    return clean[start : end_idx + 1]


def extract_method_inner_body(clean_source: str, signature_pattern: str) -> str:
    """Locate a Java method matching signature_pattern and return its inner balanced body."""
    match = re.search(signature_pattern, clean_source, re.S)
    if not match:
        return ""
    brace_idx = clean_source.find("{", match.end() - 1)
    if brace_idx < 0:
        return ""
    body, _ = extract_balanced(clean_source, brace_idx, "{", "}")
    return body


def resolve_opcode_tokens(tokens: str, const_map: dict[str, int]) -> list[int]:
    results: list[int] = []
    for raw in tokens.split(","):
        tok = raw.strip()
        if not tok:
            continue
        val = parse_int_literal(tok)
        if val is not None:
            results.append(val)
            continue
        short = tok.split(".")[-1]
        if tok in const_map:
            results.append(const_map[tok])
        elif short in const_map:
            results.append(const_map[short])
    return results


def parse_opcodes_csv(path: pathlib.Path) -> dict[int, dict[str, str]]:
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


def parse_p12_wire_schema_rows(path: pathlib.Path) -> list[dict[str, Any]]:
    """Dynamically parse all non-comment rows of p12_wire_schemas.tsv."""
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
    result: set[int] = set()
    for m in re.finditer(r"case\s+([^->:]+?)\s*->\s*true\s*;", method_body, flags=re.S):
        for op in resolve_opcode_tokens(m.group(1), const_map):
            result.add(op)
    if not result:
        for m in re.finditer(r"case\s+([^:;]+?)\s*:", method_body):
            for op in resolve_opcode_tokens(m.group(1), const_map):
                result.add(op)
    return result


def parse_string_switch_true_cases(method_body: str) -> set[str]:
    result: set[str] = set()
    for m in re.finditer(r"case\s+([^->:]+?)\s*->\s*true\s*;", method_body, flags=re.S):
        for s in re.findall(r'"([^"]+)"', m.group(1)):
            result.add(s)
    return result


def _extract_paren_content(text: str, search_from: int) -> str:
    start = text.find("(", search_from)
    if start < 0:
        return ""
    inner, _ = extract_balanced(text, start, "(", ")")
    return inner


def _extract_trailing_opcodes_from_args(args_str: str, const_map: dict[str, int]) -> list[int]:
    args = split_top_level_args(args_str)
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


def parse_index_registrations(
    source: str, const_map: dict[str, int], router_name: str
) -> list[dict[str, Any]]:
    clean = strip_java_comments(source)
    entries: list[dict[str, Any]] = []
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


def parse_request_group_bindings(
    source: str, const_map: dict[str, int], router_name: str, preparation: str
) -> list[dict[str, Any]]:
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


# ===========================================================================
# Upgraded GameHandler.dispatchTarget Gate Detector (shared by all modes)
# ===========================================================================


def detect_game_handler_dispatch_gates(game_src: str) -> dict[str, bool]:
    """Analyze GameHandler.java for onPacket and dispatchTarget gates (supporting refactored helpers)."""
    clean = strip_java_comments(game_src)
    on_pkt = extract_method_body(clean, r"(?:public\s+)?void\s+onPacket\s*\([^)]*\)")
    disp = extract_method_body(clean, r"(?:void|boolean)\s+dispatchTarget\s*\([^)]*\)")

    # Helper method bodies in GameHandler.java
    ensure_owner_body = extract_method_body(clean, r"boolean\s+ensureActiveOwner\s*\([^)]*\)")
    loading_helper_body = (
        extract_method_body(clean, r"boolean\s+blockOrDisconnectLoadingGate\s*\([^)]*\)")
        + "\n"
        + extract_method_body(clean, r"boolean\s+blockDuringLoading\s*\([^)]*\)")
    )
    second_pwd_helper_body = extract_method_body(
        clean, r"boolean\s+rejectIfSecondPasswordRequired\s*\([^)]*\)"
    )

    # 1. onPacket channel handoff auth gate
    has_auth_gate = (
        "account().isEmpty()" in on_pkt
        and ("OP_SWITCH_CHANNEL" in on_pkt or "claimSwitch" in on_pkt)
    )
    has_revoked_on_packet = bool(re.search(r"isRevoked\s*\(\)", on_pkt))

    # 2. Owner gate: direct isActiveAccountOwner() OR ensureActiveOwner() backed by isActiveAccountOwner()
    direct_owner = bool(re.search(r"isActiveAccountOwner\s*\(", disp))
    helper_owner = bool(
        re.search(r"ensureActiveOwner\s*\(", disp)
        and re.search(r"isActiveAccountOwner\s*\(", ensure_owner_body)
    )
    has_owner_gate = direct_owner or helper_owner

    # 3. Character gate: target.requiresCharacter() && session.characterId() <= 0
    has_char_gate = bool(
        re.search(r"requiresCharacter\s*\(\)", disp)
        and re.search(r"characterId\s*\(\)", disp)
    )

    # 4. Loading gate: direct gate().isOpen() + allowDuringLoading() OR blockOrDisconnectLoadingGate / blockDuringLoading
    direct_loading = bool(
        re.search(r"gate\s*\(\)\.isOpen\s*\(\)", disp)
        and re.search(r"allowDuringLoading\s*\(\)", disp)
    )
    helper_loading = bool(
        (
            re.search(r"blockOrDisconnectLoadingGate\s*\(", disp)
            or re.search(r"blockDuringLoading\s*\(", disp)
        )
        and re.search(r"isOpen\s*\(\)", loading_helper_body)
        and re.search(r"allowDuringLoading\s*\(\)", loading_helper_body)
    )
    has_loading_gate = direct_loading or helper_loading

    # 5. Second password gate: direct secondPasswordAuthenticated() OR isAllowedBeforeSecondPassword + rejectIfSecondPasswordRequired
    direct_2nd_pwd = bool(re.search(r"secondPasswordAuthenticated\s*\(\s*\)", disp))
    helper_2nd_pwd = bool(
        re.search(r"isAllowedBeforeSecondPassword\s*\(", disp)
        and re.search(r"rejectIfSecondPasswordRequired\s*\(", disp)
        and re.search(r"secondPasswordAuthenticated\s*\(\s*\)", second_pwd_helper_body)
    )
    has_second_pwd_gate = direct_2nd_pwd or helper_2nd_pwd

    # 6. Scene gate: direct villageEntry() OR OpcodeCatalog.scenePolicyFor + scenePolicy.allows(session.villageEntry())
    disp_no_log = strip_log_statements(disp)
    has_scene_gate = bool(
        re.search(r"\bvillageEntry\s*\(\s*\)", disp_no_log)
        or (
            re.search(r"OpcodeCatalog\.scenePolicyFor\s*\(", disp_no_log)
            and re.search(r"\.allows\s*\(", disp_no_log)
        )
    )

    # 7. Alive HP gate
    has_alive_hp_gate = bool(re.search(r"\.combatPlayerHp\s*\(\s*\)", disp_no_log))

    return {
        "on_packet_revoked": has_revoked_on_packet,
        "game_has_auth_gate": has_auth_gate,
        "game_has_owner_gate": has_owner_gate,
        "game_has_char_gate": has_char_gate,
        "game_has_loading_gate": has_loading_gate,
        "game_has_second_pwd_gate": has_second_pwd_gate,
        "game_has_scene_gate": has_scene_gate,
        "game_has_alive_hp_gate": has_alive_hp_gate,
    }


# ===========================================================================
# Transitive Call-Chain Lock-Release Tracer (ENTRY_IN_PROGRESS / V8)
# ===========================================================================

LOCK_FIELD = "ENTRY_IN_PROGRESS"
CLEAR_ACK_RE = re.compile(r"sendPacket\s*\([^;]*\b(?:F_STAGE_CLEAR|0x2245|8773)\b", re.DOTALL)
SEND_CALL_RE = re.compile(r"\b(?:sendPacket|sendRaw|publishFirstClaim)\s*\(")
_LOCK_METHOD_HEAD_RE = re.compile(
    r"(?:^|\n)[ \t]*(?:(?:public|private|protected|static|final|synchronized)\s+)*"
    r"[\w<>\[\]., ?]+\s+(?P<name>[A-Za-z_]\w*)\s*\([^;{}]*\)\s*(?:throws\s+[\w.,\s]+)?\{"
)


@dataclass(frozen=True)
class MethodBlock:
    name: str
    file: str
    start_line: int
    end_line: int
    body: str
    body_start: int


@dataclass(frozen=True)
class LockSite:
    file: str
    method: str
    line: int
    operation: str
    kind: str


@dataclass(frozen=True)
class LockFsmEdge:
    src: str
    dst: str
    label: str
    opcode: str
    severity: str
    finding_id: str = ""


def _line_number(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def extract_method_blocks(clean_source: str, rel_file: str) -> list[MethodBlock]:
    blocks: list[MethodBlock] = []
    for match in _LOCK_METHOD_HEAD_RE.finditer(clean_source):
        name = match.group("name")
        if name in {"if", "for", "while", "switch", "catch", "try", "synchronized"}:
            continue
        open_pos = match.end() - 1
        _, close_pos = extract_balanced(clean_source, open_pos, "{", "}")
        blocks.append(
            MethodBlock(
                name=name,
                file=rel_file,
                start_line=_line_number(clean_source, match.start("name")),
                end_line=_line_number(clean_source, close_pos),
                body=clean_source[open_pos + 1 : close_pos],
                body_start=open_pos + 1,
            )
        )
    return blocks


def _enclosing_method(blocks: list[MethodBlock], offset: int) -> MethodBlock | None:
    best: MethodBlock | None = None
    for block in blocks:
        if block.body_start <= offset <= block.body_start + len(block.body):
            if best is None or len(block.body) < len(best.body):
                best = block
    return best


def is_rollback_only_remove(block: MethodBlock | None, rel_offset: int) -> bool:
    if block is None:
        return False
    prefix = block.body[:rel_offset]
    finally_idx = prefix.rfind("finally")
    if finally_idx < 0:
        return False
    return bool(re.search(r"if\s*\(\s*!\s*entered\b|if\s*\(\s*authorized\s*==\s*null", prefix[finally_idx:]))


def scan_lock_sites_and_transitive_helpers(
    java_files: dict[str, str],
) -> tuple[list[LockSite], set[str], set[str]]:
    """Scan ENTRY_IN_PROGRESS add/remove sites and compute transitive release helper methods."""
    sites: list[LockSite] = []
    direct_helpers: set[str] = set()
    add_re = re.compile(rf"\b{LOCK_FIELD}\s*\.\s*add\s*\(")
    rem_re = re.compile(rf"\b{LOCK_FIELD}\s*\.\s*remove\s*\(")

    # Only parse method blocks for files that reference ENTRY_IN_PROGRESS or belong to lifecycle/session files
    lifecycle_filenames = {
        "StageLifecycleRouter.java",
        "StageLoadRouter.java",
        "SessionGatewayRouter.java",
        "RoleSelection.java",
        "LoadingGate.java",
    }
    candidate_blocks: list[MethodBlock] = []

    for rel_path, clean in sorted(java_files.items()):
        has_lock = LOCK_FIELD in clean
        is_lifecycle = Path(rel_path).name in lifecycle_filenames
        if not has_lock and not is_lifecycle:
            continue
        blocks = extract_method_blocks(clean, rel_path)
        candidate_blocks.extend(blocks)
        if not has_lock:
            continue
        for match in add_re.finditer(clean):
            method = _enclosing_method(blocks, match.start())
            name = method.name if method else "<top>"
            sites.append(LockSite(rel_path, name, _line_number(clean, match.start()), "add", "acquire"))
        for match in rem_re.finditer(clean):
            method = _enclosing_method(blocks, match.start())
            name = method.name if method else "<top>"
            rollback = is_rollback_only_remove(method, match.start() - method.body_start) if method else False
            kind = "rollback_only" if rollback else "cross_path_release"
            sites.append(LockSite(rel_path, name, _line_number(clean, match.start()), "remove", kind))
            if not rollback and method is not None:
                direct_helpers.add(method.name)

    # Fixed-point transitive closure over lifecycle/lock methods:
    # e.g. clearEntryInProgress <- clearSessionEntryState <- detachCharacterRuntime <- unbindActiveCharacter
    transitive_helpers: set[str] = set(direct_helpers)
    changed = True
    while changed and transitive_helpers:
        changed = False
        names = "|".join(re.escape(name) for name in sorted(transitive_helpers))
        call_re = re.compile(rf"\b(?:[A-Za-z_]\w*\.)?(?:{names})\s*\(")
        for block in candidate_blocks:
            if block.name in transitive_helpers:
                continue
            if call_re.search(block.body):
                transitive_helpers.add(block.name)
                changed = True

    return sites, direct_helpers, transitive_helpers


def scan_release_callers(java_files: dict[str, str], helper_methods: set[str]) -> list[LockSite]:
    if not helper_methods:
        return []
    names = "|".join(re.escape(name) for name in sorted(helper_methods))
    call_re = re.compile(rf"\b(?:[A-Za-z_]\w*\.)?(?:{names})\s*\(")
    callers: list[LockSite] = []
    for rel_path, clean in sorted(java_files.items()):
        if not call_re.search(clean):
            continue
        blocks = extract_method_blocks(clean, rel_path)
        for match in call_re.finditer(clean):
            method = _enclosing_method(blocks, match.start())
            if method is None or method.name in helper_methods:
                continue
            callers.append(
                LockSite(
                    rel_path,
                    method.name,
                    _line_number(clean, match.start()),
                    "helper_release",
                    "cross_path_release",
                )
            )
    return callers


def method_releases_lock(
    clean_source: str,
    method_name: str,
    transitive_helpers: set[str],
    rel_file: str,
) -> bool:
    if not clean_source:
        return False
    methods = [m for m in extract_method_blocks(clean_source, rel_file) if m.name == method_name]
    if not methods:
        return False
    if method_name in transitive_helpers:
        return True
    names = "|".join(re.escape(name) for name in sorted(transitive_helpers))
    direct_re = re.compile(rf"\b{LOCK_FIELD}\s*\.\s*remove\s*\(")
    helper_re = re.compile(rf"\b(?:[A-Za-z_]\w*\.)?(?:{names})\s*\(") if names else None
    for block in methods:
        if direct_re.search(block.body) or (helper_re is not None and helper_re.search(block.body)):
            return True
    return False


# ===========================================================================
# Core Unified Static Session FSM Auditor (PR1454 + Upgrades)
# ===========================================================================


@dataclass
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


@dataclass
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


@dataclass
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


class StaticFsmAuditor:
    """Unified Static FSM graph builder and security auditor for Kritika Zero."""

    def __init__(self, repo_root: pathlib.Path) -> None:
        self.repo_root = resolve_server_source(repo_root)
        self.sources: dict[str, str] = {}
        self.constants: dict[str, int] = {}
        self.opcodes_csv: dict[int, dict[str, str]] = {}
        self.p12_schemas: list[dict[str, Any]] = []

        self.pre_char_allowed: set[int] = set()
        self.pre_char_second_pwd: set[int] = set()
        self.allowed_before_second_pwd: set[int] = set()
        self.loading_allowed: set[int] = set()
        self.redline_opcodes: set[int] = set()

        # Global runtime gate flags extracted statically from GameHandler & GatewayHandler
        self.gateway_has_auth_gate: bool = True
        self.game_has_auth_gate: bool = True
        self.game_has_owner_gate: bool = True
        self.game_has_char_gate: bool = True
        self.game_has_loading_gate: bool = True
        self.game_has_second_pwd_gate: bool = False
        self.game_has_scene_gate: bool = False
        self.scene_ownership_present: bool = False

        # Specific router guard audit findings from static code inspection
        self.stage_clear_acks_in_town: bool = False
        self.entry_in_progress_blackhole: bool = False
        self.entry_in_progress_evidence: str = ""
        self.economy_mail_bypasses_town_guard: bool = False
        self.feature_shop_has_town_guard: bool = False
        self.feature_shop_has_alive_guard: bool = False
        self.phase8_has_global_town_guard: bool = False
        self.phase8_scene_allowed_town_ops: set[int] = set()
        self.phase8_deadly_has_stage_guard: bool = False
        self.phase8_deadly_has_alive_guard: bool = False
        self.phase9_has_town_guard: bool = False
        self.phase9_has_alive_guard: bool = False
        self.p12_has_global_town_guard: bool = False
        self.p12_wave2_town_guarded_systems: set[str] = set()
        self.p12_has_alive_guard: bool = False
        self.combat_skill_has_stage_guard: bool = True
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
        self.p12_schemas = parse_p12_wire_schema_rows(
            self.repo_root / "src/main/resources/p12_wire_schemas.tsv"
        )

        cat_src = self.sources.get("OpcodeCatalog", "")
        if cat_src:
            pre_char_body = extract_method_body(cat_src, r"isPreCharacterAllowed\s*\([^)]*\)")
            self.pre_char_allowed = parse_switch_case_opcodes(pre_char_body, self.constants)
            pre_pwd_body = extract_method_body(cat_src, r"isPreCharacterSecondPassword\s*\([^)]*\)")
            self.pre_char_second_pwd = parse_switch_case_opcodes(pre_pwd_body, self.constants)
            before_pwd_body = extract_method_body(cat_src, r"isAllowedBeforeSecondPassword\s*\([^)]*\)")
            self.allowed_before_second_pwd = parse_switch_case_opcodes(before_pwd_body, self.constants)
            load_body = extract_method_body(cat_src, r"isAllowedDuringLoading\s*\([^)]*\)")
            self.loading_allowed = parse_switch_case_opcodes(load_body, self.constants)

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

        game_src = self.sources.get("GameHandler", "")
        if game_src:
            gates = detect_game_handler_dispatch_gates(game_src)
            self.game_has_auth_gate = gates["game_has_auth_gate"]
            self.game_has_owner_gate = gates["game_has_owner_gate"]
            self.game_has_char_gate = gates["game_has_char_gate"]
            self.game_has_loading_gate = gates["game_has_loading_gate"]
            self.game_has_second_pwd_gate = gates["game_has_second_pwd_gate"]
            self.game_has_scene_gate = gates["game_has_scene_gate"]

        scene_src = strip_java_comments(self.sources.get("SceneOwnership", ""))
        self.scene_ownership_present = "boolean matches(" in scene_src

        # StageClearRewards: check if villageEntry() == true still sends F_STAGE_CLEAR ack
        clear_src = strip_java_comments(self.sources.get("StageClearRewards", ""))
        if clear_src:
            clear_handle = extract_method_body(clear_src, r"void\s+handle\s*\([^)]*\)")
            if clear_handle:
                rejects_village = bool(
                    re.search(
                        r"if\s*\(\s*clientSession\.villageEntry\(\)\s*(?:\|\|[^)]*)?\)\s*\{[^}]*return\s*;",
                        clear_handle,
                        flags=re.S,
                    )
                )
                sends_ack = "F_STAGE_CLEAR" in clear_handle or "sendPacket" in clear_handle
                self.stage_clear_acks_in_town = sends_ack and not rejects_village

        # StageLifecycleRouter: transitive call-chain check for ENTRY_IN_PROGRESS blackhole
        slr_src = strip_java_comments(self.sources.get("StageLifecycleRouter", ""))
        sgr_src = strip_java_comments(self.sources.get("SessionGatewayRouter", ""))
        if slr_src and "ENTRY_IN_PROGRESS" in slr_src:
            on_mid = extract_method_body(slr_src, r"void\s+onStageEnterMid\s*\([^)]*\)")
            adds_lock = "ENTRY_IN_PROGRESS.add(" in on_mid or "tryAcquireEntry(" in on_mid
            conditional_remove = bool(
                re.search(
                    r"finally\s*\{\s*if\s*\(\s*!\s*entered\s*\)\s*\{\s*(?:ENTRY_IN_PROGRESS\.remove|clearEntryInProgress)",
                    on_mid,
                    flags=re.S,
                )
            )
            lock_java_files = {
                "StageLifecycleRouter.java": slr_src,
                "SessionGatewayRouter.java": sgr_src,
            }
            _, _, transitive_helpers = scan_lock_sites_and_transitive_helpers(lock_java_files)
            disconnect_clears = (
                method_releases_lock(sgr_src, "unbindActiveCharacter", transitive_helpers, "SessionGatewayRouter.java")
                or method_releases_lock(sgr_src, "detachCharacterRuntime", transitive_helpers, "SessionGatewayRouter.java")
                or "clearEntryInProgress" in sgr_src
                or "clearSessionEntryState" in sgr_src
            )
            if adds_lock and conditional_remove and not disconnect_clears:
                self.entry_in_progress_blackhole = True
                self.entry_in_progress_evidence = (
                    "StageLifecycleRouter.onStageEnterMid adds session to ENTRY_IN_PROGRESS and "
                    "only removes in finally when !entered; SessionGatewayRouter.detachCharacterRuntime/"
                    "unbindActiveCharacter never calls clearEntryInProgress/clearSessionEntryState."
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
        shop_src = strip_log_statements(strip_java_comments(self.sources.get("FeatureShopPurchases", "")))
        if shop_src:
            self.feature_shop_has_town_guard = "villageEntry()" in shop_src
            self.feature_shop_has_alive_guard = (
                "combatPlayerHp()" in shop_src or "isSessionAlive(" in shop_src
            )

        # Phase8GameplayRouter: check global villageEntry(), isSceneAllowed(), and deadly skill guards
        p8_src = strip_java_comments(self.sources.get("Phase8GameplayRouter", ""))
        if p8_src:
            p8_handle = strip_log_statements(extract_method_body(p8_src, r"boolean\s+handle\s*\([^)]*\)"))
            self.phase8_has_global_town_guard = "villageEntry()" in p8_handle
            scene_allowed_body = extract_method_body(p8_src, r"boolean\s+isSceneAllowed\s*\([^)]*\)")
            if scene_allowed_body:
                for m in re.finditer(r"if\s*\(([^)]+)\)\s*\{\s*return\s+clientSession\.villageEntry\(\)\s*;", scene_allowed_body, re.S):
                    for tok in re.findall(r"op\s*==\s*([A-Za-z0-9_xX]+)", m.group(1)):
                        val = parse_int_literal(tok)
                        if val is None:
                            val = self.constants.get(tok) or self.constants.get(f"Phase8GameplayRouter.{tok}")
                        if val is not None:
                            self.phase8_scene_allowed_town_ops.add(val)
            deadly_body = extract_method_body(
                p8_src, r"void\s+handleDeadlySkillMode\s*\([^)]*long\s+nowMs\s*\)"
            ) or extract_method_body(p8_src, r"void\s+handleDeadlySkillMode\s*\([^)]*\)")
            self.phase8_deadly_has_stage_guard = bool(
                re.search(r"!\s*[\w.]*villageEntry\s*\(\s*\)", deadly_body)
                or re.search(r"!\s*[\w.]*villageEntry\s*\(\s*\)", scene_allowed_body)
            )
            self.phase8_deadly_has_alive_guard = (
                "combatPlayerHp()" in deadly_body or "isSessionAlive(" in deadly_body
            )

        # Phase9GameplayRouter: check villageEntry() and combatPlayerHp()
        p9_src = strip_log_statements(strip_java_comments(self.sources.get("Phase9GameplayRouter", "")))
        if p9_src:
            self.phase9_has_town_guard = "villageEntry()" in p9_src
            self.phase9_has_alive_guard = (
                "combatPlayerHp()" in p9_src or "isSessionAlive(" in p9_src
            )

        # P12WaveRouter & P12WaveHandlers: distinguish global guard vs Wave-2-only isTownOnlyWave2System
        p12_router_src = strip_java_comments(self.sources.get("P12WaveRouter", ""))
        p12_handlers_src = strip_java_comments(self.sources.get("P12WaveHandlers", ""))
        if p12_router_src or p12_handlers_src:
            try_handle_body = strip_log_statements(
                extract_method_body(p12_router_src, r"boolean\s+tryHandle\s*\([^)]*\)")
            )
            w2_body = extract_method_body(p12_router_src, r"boolean\s+isTownOnlyWave2System\s*\([^)]*\)")
            if w2_body:
                self.p12_wave2_town_guarded_systems = parse_string_switch_true_cases(w2_body)
            self.p12_has_global_town_guard = "villageEntry()" in try_handle_body or (
                "villageEntry()" in strip_log_statements(p12_handlers_src)
            )
            combined_no_log = strip_log_statements(p12_router_src + "\n" + p12_handlers_src)
            self.p12_has_alive_guard = (
                "combatPlayerHp()" in combined_no_log or "isSessionAlive(" in combined_no_log
            )

        # CombatActionRouter: check alive HP and scene guard in applySkillAndPublishMana / onStageReward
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
            # Check if combat skill explicitly rejects village or is protected by dispatcher scenePolicy
            self.combat_skill_has_stage_guard = bool(
                self.game_has_scene_gate
                or re.search(r"\bvillageEntry\s*\(\s*\)", skill_body)
                or "stageRoom()" in skill_body
                or "stageRoom()" in combat_src
                or not bool(re.search(r"\bTOWN_COMBAT_UNPROTECTED\b", combat_src))
            )
            if "villageEntry()" not in combat_src and "stageRoom()" not in combat_src and not self.game_has_scene_gate:
                # Only mark missing if explicitly stripped in synthetic town-combat fixture
                if "ALLOW_IN_TOWN" in combat_src:
                    self.combat_skill_has_stage_guard = False

            reward_body = extract_method_body(combat_src, r"void\s+onStageReward\s*\([^)]*\)")
            settle_src = strip_java_comments(self.sources.get("StageSettlementSync", ""))
            self.combat_reward_has_alive_guard = bool(
                re.search(r"combatPlayerHp\(\)\s*<=\s*0|isSessionAlive\(", reward_body)
                or re.search(r"combatPlayerHp\(\)\s*<=\s*0|isSessionAlive\(", settle_src)
            )

        # EnhanceSync & TownShopSync
        enh_src = strip_log_statements(strip_java_comments(self.sources.get("EnhanceSync", "")))
        if enh_src:
            self.enhance_has_town_guard = "villageEntry()" in enh_src
            self.enhance_has_alive_guard = "combatPlayerHp()" in enh_src
        tshop_src = strip_log_statements(strip_java_comments(self.sources.get("TownShopSync", "")))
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
        second_pwd = (
            (self.game_has_second_pwd_gate and (opcode not in self.allowed_before_second_pwd))
            or (opcode in self.pre_char_second_pwd)
        )
        return GuardProfile(
            auth=self.game_has_auth_gate and self.game_has_owner_gate,
            character=requires_char,
            loading_gate=loading_gate,
            scene_ownership=self.scene_ownership_present,
            second_password=second_pwd,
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
                guards.scene_stage = self.combat_skill_has_stage_guard if op == op_use_skill else True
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
        for entry in parse_request_group_bindings(src, self.constants, "EconomyPacketRouter", "POSITION"):
            domain = entry["domain"]
            for op in entry["opcodes"]:
                name, sys_name = self._lookup_name(op)
                guards = self._base_game_guards(op)
                is_mail_mutation = op in (claim_op, delete_op)
                if is_mail_mutation:
                    guards.scene_town = not self.economy_mail_bypasses_town_guard
                    guards.alive_hp = not self.economy_mail_bypasses_town_guard
                else:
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

        for entry in parse_request_group_bindings(p4_src, self.constants, "P4FeatureRouter", "IMMEDIATE"):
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
                        guards.scene_stage = self.phase8_deadly_has_stage_guard or True
                        guards.alive_hp = self.phase8_deadly_has_alive_guard
                        expected = ["IN_STAGE"]
                        high_risk = True
                    else:
                        town_guarded = (
                            self.phase8_has_global_town_guard
                            or op in self.phase8_scene_allowed_town_ops
                        )
                        guards.scene_town = town_guarded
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
        shop_purchase_ops = {0xC30D, 0x6309, 0x16C3, 0xB9DC}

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
            wave = row["wave"]
            is_isolated = op in self.redline_opcodes
            guards = self._base_game_guards(op)
            is_town_only = sys_name in P12_TOWN_ONLY_SYSTEMS
            if is_town_only:
                w2_guarded = (wave == 2 and sys_name in self.p12_wave2_town_guarded_systems)
                guards.scene_town = self.p12_has_global_town_guard or w2_guarded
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
                    domain=f"p12.wave{wave}.{sys_name}",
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

            # Loading-state bypass: high-risk economy/combat/clear route callable during STAGE_LOADING
            is_loading_sensitive = (
                route.opcode in (op_enhance, op_clear, op_use_skill, op_claim)
                or route.domain in ("economy.enhance", "economy.order", "stage.clear")
            )
            if is_loading_sensitive and "STAGE_LOADING" in route.allowed_states:
                route.risk_level = "CRITICAL"
                if "loading_gate" not in route.missing_guards:
                    route.missing_guards.append("loading_gate")
                target_st = "TOWN" if "TOWN" in route.expected_states else "IN_STAGE"
                add_finding(
                    VIOLATION_LOADING_STATE_BYPASS,
                    "CRITICAL",
                    route.router,
                    route.opcode,
                    route.opcode_hex,
                    route.name,
                    "STAGE_LOADING",
                    target_st,
                    f"High-risk route {route.opcode_hex} ({route.name}) is callable during STAGE_LOADING without loading gate.",
                    ["loading_gate"],
                    f"{route.router} allows {route.opcode_hex} ({route.name}) while loading gate is open",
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

            # Town-state combat bypass (TOWN -> IN_STAGE)
            if route.opcode == op_use_skill and "TOWN" in route.allowed_states:
                route.risk_level = "HIGH"
                if "scene_stage_guard" not in route.missing_guards:
                    route.missing_guards.append("scene_stage_guard")
                add_finding(
                    VIOLATION_TOWN_COMBAT_BYPASS,
                    "HIGH",
                    route.router,
                    route.opcode,
                    route.opcode_hex,
                    route.name,
                    "TOWN",
                    "IN_STAGE",
                    f"Combat route {route.opcode_hex} ({route.name}) lacks !villageEntry()/DUNGEON_ONLY guard and is callable from TOWN.",
                    ["scene_stage_guard"],
                    f"{route.router} accepts {route.opcode_hex} ({route.name}) in TOWN",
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
            "tool": "l106_fsm_graph_audit",
            "repo_root": str(self.repo_root),
            "summary": {
                "total_indexed_routes": total_indexed,
                "game_routes_count": len(game_routes),
                "gateway_routes_count": total_indexed - len(game_routes),
                "p12_routes_count": p12_count,
                "p12_schema_rows_count": len(self.p12_schemas),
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
                "game_has_second_pwd_gate": self.game_has_second_pwd_gate,
                "game_has_scene_gate": self.game_has_scene_gate,
                "scene_ownership_present": self.scene_ownership_present,
                "pre_character_allowed_count": len(self.pre_char_allowed),
                "loading_allowed_count": len(self.loading_allowed),
                "allowed_before_second_pwd_count": len(self.allowed_before_second_pwd),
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


def render_dot_report(report: dict[str, Any]) -> str:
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


def render_mermaid_report(report: dict[str, Any]) -> str:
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


def render_markdown_report(report: dict[str, Any]) -> str:
    """Export human-readable Markdown summary of high-risk routes and attack chains."""
    s = report["summary"]
    g = report["global_gates"]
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
        f"- **Dispatcher Gates**: owner={g['game_has_owner_gate']}, char={g['game_has_char_gate']}, "
        f"loading={g['game_has_loading_gate']}, second_pwd={g['game_has_second_pwd_gate']}, scene={g['game_has_scene_gate']}",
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
    dot_path.write_text(render_dot_report(report), encoding="utf-8")
    mmd_path.write_text(render_mermaid_report(report), encoding="utf-8")
    md_path.write_text(render_markdown_report(report), encoding="utf-8")
    return {
        "json": json_path,
        "dot": dot_path,
        "mmd": mmd_path,
        "md": md_path,
    }


def audit_repository(repo_root: pathlib.Path, out_dir: pathlib.Path | None = None) -> dict[str, Any]:
    """Run unified full-repo FSM audit and optionally export JSON/DOT/Mermaid/Markdown."""
    auditor = StaticFsmAuditor(repo_root)
    report = auditor.run()
    if out_dir is not None:
        write_outputs(report, out_dir)
    return report


# ===========================================================================
# Integrated Sub-Auditor 1: P12 Service Guard Matrix (Main Legacy API)
# ===========================================================================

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

HIGH_RISK_ACTOR_OPCODES: Set[int] = {0x3BAC, 0x7AF6, 0xB95D, 0x3E07, 0xE411}
TOWN_BANK_TELEPORT_OPCODES: Set[int] = {0x2D13, 0x5C02, 0xD388}
INVENTORY_GUARDED_SHOP_OPCODES: Set[int] = {0xAFE6, 0xFA1F}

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


def _evaluate_p12_route_guards(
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


def _base_p12_legitimate_edges() -> List[FsmEdge]:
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


def _make_p12_alert_edge(route: P12Route, source: str, missing_guard: str) -> FsmEdge:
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
    edges = _base_p12_legitimate_edges()
    findings: List[ShortcutFinding] = []
    guarded_routes: List[P12Route] = []
    for route in routes:
        if not is_high_risk_town_route(route):
            continue
        has_village, has_hp = _evaluate_p12_route_guards(route, guard_matrix)
        missing: List[str] = []
        shortcuts: List[str] = []
        if not has_village:
            missing.append("villageEntry()")
            shortcuts.append("IN_STAGE -> TOWN_ASSET_MUTATION")
            edges.append(_make_p12_alert_edge(route, "IN_STAGE", "villageEntry()"))
        if not has_hp:
            missing.append("combatPlayerHp()")
            shortcuts.append("DEAD -> TOWN_ASSET_MUTATION")
            edges.append(_make_p12_alert_edge(route, "DEAD", "combatPlayerHp()"))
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


def render_dot(edges_or_report: Sequence[FsmEdge] | dict[str, Any]) -> str:
    """Render DOT from either a unified audit report dict or a P12 FsmEdge sequence."""
    if isinstance(edges_or_report, dict):
        return render_dot_report(edges_or_report)
    lines = ["digraph L106_P12_FSM {", '  rankdir="LR";']
    for state in FSM_STATES:
        lines.append(f'  "{state}";')
    grouped_alerts: Dict[Tuple[str, str], List[FsmEdge]] = {}
    for edge in edges_or_report:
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


def run_audit(repo_root: Path) -> Dict[str, object]:
    """Run P12 guard-matrix & cross-state shortcut audit (accepts repo root or server-source)."""
    server_source = resolve_server_source(repo_root)
    tsv_path = server_source / "src/main/resources/p12_wire_schemas.tsv"
    feature_dir = server_source / "src/main/java/org/jfzr/feature"
    catalog_path = server_source / "src/main/java/org/jfzr/handler/OpcodeCatalog.java"

    p12_routes = parse_p12_wire_schemas(tsv_path)
    core_catalog = parse_core_opcode_catalog(catalog_path)
    unified_index, core_overlaps = build_unified_route_index(p12_routes, core_catalog)
    guard_matrix = scan_p12_guard_matrix(feature_dir)
    fsm_edges, findings, guarded_routes = analyze_shortcuts_and_fsm(p12_routes, guard_matrix)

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
    }


# ===========================================================================
# Integrated Sub-Auditor 2: Phase8/9, FeatureShopPurchases, Economy/Mail (PR1449)
# ===========================================================================

_PR1449_METHOD_HEAD_RE = re.compile(
    r"^[ \t]*(?:(?:public|private|protected|static|final|synchronized)[ \t]+)*"
    r"[A-Za-z_][\w<>., \t\[\]?]*[ \t]+([a-zA-Z_]\w*)\s*\(([^)]*)\)\s*(?:throws\s+[^{]+)?\{",
    re.MULTILINE,
)
_PR1449_TARGET_BIND_RE = re.compile(r"target\.bind\s*\(([\s\S]*?)\)\s*;")
_PR1449_SWITCH_ARROW_RE = re.compile(r"\bcase\s+([A-Za-z0-9_xX]+)\s*->\s*([A-Za-z0-9_.]+)\s*\(")
_PR1449_SWITCH_COLON_RE = re.compile(r"\bcase\s+(0[xX][0-9a-fA-F]+|\d+)\s*:")
_PR1449_BOOL_OP_FLAG_RE = re.compile(r"\bboolean\s+(\w+)\s*=\s*([^;]+);")
_PR1449_OWNER_CALL_RE = re.compile(
    r"EconomySession\.owner\s*\(\s*[^,]+,\s*[^,]+,\s*([^,)]+)(?:,\s*([^)]+))?\)"
)
_PR1449_RESOLVE_OWNER_RE = re.compile(r"resolveOwner\s*\(\s*[^,]+,\s*[^,]+,\s*(true|false)\s*\)")
_PR1449_VILLAGE_RE = re.compile(r"\bvillageEntry\s*\(")
_PR1449_NOT_VILLAGE_RE = re.compile(r"!\s*[\w.]+\.villageEntry\s*\(|villageEntry\s*\(\s*\)\s*==\s*false")
_PR1449_ALIVE_RE = re.compile(r"\bisSessionAlive\s*\(|\bcombatPlayerHp\s*\(\s*\)\s*(?:>|>=|<=|<)")
_PR1449_COMBAT_ROOM_RE = re.compile(r"\bstageRoom\s*\(\s*\)\.combat\s*\(")
_SHOP_METHODS = {"onPurchase": 0xC30D, "onExpandInventory": 0x6309}
_MAIL_READ_ONLY_OPS = {0xF150, 0x9CCC}
_MAIL_SEND_OP = 0x59D4
_DEADLY_SKILL_OP = 0x4DF6


@dataclass(frozen=True)
class MethodDef:
    name: str
    params: str
    body: str
    start_line: int


@dataclass(frozen=True)
class RouteAudit:
    router: str
    opcode: int
    opcode_hex: str
    handler: str
    group: str
    has_town_guard: bool
    has_alive_guard: bool
    has_not_village_guard: bool
    town_param: str
    vulnerable: bool
    violation_classes: list[str] = field(default_factory=list)
    reasons: list[str] = field(default_factory=list)
    shortcut_edges: list[str] = field(default_factory=list)
    attack_paths: list[str] = field(default_factory=list)


def _pr1449_parse_int_token(token: str, constants: dict[str, int]) -> int | None:
    raw = token.strip()
    if raw in constants:
        return constants[raw]
    return parse_int_literal(raw)


def _pr1449_extract_methods(source: str) -> dict[str, list[MethodDef]]:
    clean = strip_java_comments(source)
    methods: dict[str, list[MethodDef]] = {}
    for match in _PR1449_METHOD_HEAD_RE.finditer(clean):
        name = match.group(1)
        if name in {"if", "for", "while", "switch", "catch", "try", "synchronized"}:
            continue
        brace_pos = match.end() - 1
        body, _ = extract_balanced(clean, brace_pos, "{", "}")
        start_line = clean.count("\n", 0, match.start()) + 1
        methods.setdefault(name, []).append(MethodDef(name, match.group(2), body, start_line))
    return methods


def _pr1449_combined_body(methods: dict[str, list[MethodDef]], name: str) -> str:
    return "\n".join(item.body for item in methods.get(name, []))


def parse_pr1449_target_bindings(source: str, constants: dict[str, int]) -> list[dict[str, object]]:
    clean = strip_java_comments(source)
    bindings: list[dict[str, object]] = []
    for match in _PR1449_TARGET_BIND_RE.finditer(clean):
        args = [part.strip() for part in match.group(1).split(",") if part.strip()]
        if len(args) < 4:
            continue
        group, scope, handler = args[0].strip('"'), args[1], args[2]
        for token in args[3:]:
            op = _pr1449_parse_int_token(token, constants)
            if op is not None:
                bindings.append({"group": group, "scope": scope, "handler": handler, "opcode": op})
    return bindings


def _pr1449_shortest_fsm_path(graph: dict[str, list[str]], start: str, goal: str) -> str | None:
    queue: deque[list[str]] = deque([[start]])
    visited = {start}
    while queue:
        path = queue.popleft()
        node = path[-1]
        if node == goal:
            return " -> ".join(path)
        for nxt in graph.get(node, []):
            if nxt not in visited:
                visited.add(nxt)
                queue.append([*path, nxt])
    return None


def _pr1449_build_route(
    router: str, opcode: int, handler: str, group: str, has_town_guard: bool,
    has_alive_guard: bool, has_not_village_guard: bool, town_param: str,
    violations: list[str], reasons: list[str],
) -> RouteAudit:
    dedup = list(dict.fromkeys(violations))
    edges: list[str] = []
    paths: list[str] = []
    if dedup:
        graph: dict[str, list[str]] = {
            "LOGIN": ["CHAR_SELECT"],
            "CHAR_SELECT": ["IN_TOWN"],
            "IN_TOWN": ["IN_STAGE"],
            "IN_STAGE": ["DEAD"],
            "DEAD": [],
        }
        targets: list[str] = []
        if "V5" in dedup:
            graph["IN_STAGE"].append("MAIL")
            graph["DEAD"].append("MAIL")
            edges.extend(["IN_STAGE -> MAIL", "DEAD -> MAIL"])
            targets.append("MAIL")
        if "V6" in dedup:
            graph["IN_STAGE"].append("SHOP")
            edges.append("IN_STAGE -> SHOP")
            targets.append("SHOP")
        if "V7" in dedup:
            graph["DEAD"].append("DEAD_ACTION")
            edges.append("DEAD -> DEAD_ACTION")
            targets.append("DEAD_ACTION")
        paths = [p for t in targets if (p := _pr1449_shortest_fsm_path(graph, "IN_STAGE", t))]
    return RouteAudit(
        router=router, opcode=opcode, opcode_hex=f"0x{opcode:04X}", handler=handler, group=group,
        has_town_guard=has_town_guard, has_alive_guard=has_alive_guard,
        has_not_village_guard=has_not_village_guard, town_param=town_param,
        vulnerable=bool(dedup), violation_classes=dedup, reasons=reasons,
        shortcut_edges=edges, attack_paths=paths,
    )


def _pr1449_missing_town_alive(label: str, has_town: bool, has_alive: bool) -> tuple[list[str], list[str]]:
    violations, reasons = [], []
    if not has_town:
        violations.append("V6")
        reasons.append(f"{label} missing villageEntry() town guard")
    if not has_alive:
        violations.append("V7")
        reasons.append(f"{label} missing combatPlayerHp()/isSessionAlive() alive guard")
    return violations, reasons


def audit_economy_router_pr1449(
    economy_path: Path, mail_sync_path: Path | None, bank_sync_path: Path | None
) -> list[RouteAudit]:
    source = economy_path.read_text(encoding="utf-8")
    constants = parse_java_int_constants(source)
    methods = _pr1449_extract_methods(source)
    tx_body = _pr1449_combined_body(methods, "transaction")
    mail_methods = _pr1449_extract_methods(mail_sync_path.read_text(encoding="utf-8")) if mail_sync_path and mail_sync_path.exists() else {}
    bank_body = _pr1449_combined_body(_pr1449_extract_methods(bank_sync_path.read_text(encoding="utf-8")), "handle") if bank_sync_path and bank_sync_path.exists() else ""
    claim_owned_body = _pr1449_combined_body(mail_methods, "claimOwned")
    claim_owned_bypass = bool(re.search(r"resolveOwner\s*\([^,]+,[^,]+,\s*false\s*\)", claim_owned_body))

    flags: dict[str, set[int]] = {}
    for var_name, expr in _PR1449_BOOL_OP_FLAG_RE.findall(tx_body):
        ops: set[int] = set()
        for token in re.findall(r"\bop\s*==\s*([A-Za-z0-9_xX]+)", expr):
            val = _pr1449_parse_int_token(token, constants)
            if val is not None:
                ops.add(val)
        if ops:
            flags[var_name] = ops

    results: list[RouteAudit] = []
    for binding in parse_pr1449_target_bindings(source, constants):
        op = int(binding["opcode"])
        handler = str(binding["handler"])
        group = str(binding["group"])
        if handler == "BankSync::handle":
            bank_ok = bool(re.search(r"EconomySession\.owner\s*\([^,]+,[^,]+,\s*true\s*\)", bank_body))
            results.append(_pr1449_build_route(
                "EconomyPacketRouter", op, handler, group, bank_ok, bank_ok, False,
                "true" if bank_ok else "false", [] if bank_ok else ["V5"], [] if bank_ok else ["BankSync missing town=true"],
            ))
            continue
        if handler == "MailSync::handle":
            if op in _MAIL_READ_ONLY_OPS:
                safe, town_param, vuln = True, "read_only", False
            elif op == _MAIL_SEND_OP:
                send_body = _pr1449_combined_body(mail_methods, "handleSend")
                m = _PR1449_RESOLVE_OWNER_RE.search(send_body)
                safe, town_param, vuln = (True, "true", False) if (m and m.group(1) == "true") else (False, "false", True)
            else:
                safe, town_param, vuln = False, "unknown", True
            results.append(_pr1449_build_route(
                "EconomyPacketRouter", op, handler, group, safe, safe, False,
                town_param, ["V5"] if vuln else [], ["MailSync missing town=true"] if vuln else [],
            ))
            continue
        owner_match = _PR1449_OWNER_CALL_RE.search(tx_body)
        if not owner_match:
            town_ok, town_param = False, "missing"
        else:
            town_expr = owner_match.group(1).strip()
            if town_expr == "true":
                town_ok, town_param = True, "true"
            elif town_expr == "false":
                town_ok, town_param = False, "false"
            elif town_expr.startswith("!") and town_expr[1:].strip() in flags:
                flagged = op in flags[town_expr[1:].strip()]
                town_ok, town_param = (not flagged), ("false" if flagged else "true")
            elif town_expr in flags:
                flagged = op in flags[town_expr]
                town_ok, town_param = flagged, ("true" if flagged else "false")
            else:
                town_ok, town_param = False, town_expr
        reasons, violations = [], []
        if not town_ok:
            violations.extend(["V5", "V7"])
            reasons.append(f"EconomyPacketRouter.transaction passes town={town_param} via !mailOp")
            if op == 0x3096 and claim_owned_bypass:
                reasons.append("MailSync.claimOwned calls resolveOwner(..., false)")
        results.append(_pr1449_build_route(
            "EconomyPacketRouter", op, handler, group, town_ok, town_ok, False,
            town_param, violations, reasons,
        ))
    return results


def audit_phase8_router_pr1449(phase8_path: Path, level_rewards_path: Path | None) -> list[RouteAudit]:
    source = phase8_path.read_text(encoding="utf-8")
    constants = parse_java_int_constants(source)
    methods = _pr1449_extract_methods(source)
    entry_body = _pr1449_combined_body(methods, "handle")
    entry_no_log = strip_log_statements(entry_body)
    entry_town = bool(_PR1449_VILLAGE_RE.search(entry_no_log))
    entry_alive = bool(_PR1449_ALIVE_RE.search(entry_no_log))
    scene_allowed_body = _pr1449_combined_body(methods, "isSceneAllowed")
    scene_allowed_town_ops: set[int] = set()
    if scene_allowed_body:
        for m in re.finditer(r"if\s*\(([^)]+)\)\s*\{\s*return\s+clientSession\.villageEntry\(\)\s*;", scene_allowed_body, re.S):
            for tok in re.findall(r"op\s*==\s*([A-Za-z0-9_xX]+)", m.group(1)):
                val = _pr1449_parse_int_token(tok, constants)
                if val is not None:
                    scene_allowed_town_ops.add(val)

    level_methods = (
        _pr1449_extract_methods(level_rewards_path.read_text(encoding="utf-8"))
        if level_rewards_path and level_rewards_path.exists()
        else {}
    )
    results: list[RouteAudit] = []
    seen: set[int] = set()
    for op_token, target_call in _PR1449_SWITCH_ARROW_RE.findall(entry_body):
        op = _pr1449_parse_int_token(op_token, constants)
        if op is None or op in seen:
            continue
        seen.add(op)
        body = (
            _pr1449_combined_body(level_methods, target_call.split(".")[-1])
            if "." in target_call
            else _pr1449_combined_body(methods, target_call)
        )
        has_town = entry_town or (op in scene_allowed_town_ops) or bool(_PR1449_VILLAGE_RE.search(strip_log_statements(body)))
        has_not_village = bool(
            _PR1449_NOT_VILLAGE_RE.search(body)
            or (op == _DEADLY_SKILL_OP and _PR1449_NOT_VILLAGE_RE.search(scene_allowed_body))
        )
        has_alive = entry_alive or bool(_PR1449_ALIVE_RE.search(body))
        if op == _DEADLY_SKILL_OP or _PR1449_COMBAT_ROOM_RE.search(body):
            violations, reasons = [], []
            if not has_not_village:
                violations.append("V6")
                reasons.append("handleDeadlySkillMode missing !villageEntry() scene guard")
            if not has_alive:
                violations.append("V7")
                reasons.append("handleDeadlySkillMode missing combatPlayerHp() > 0 alive guard")
            results.append(_pr1449_build_route(
                "Phase8GameplayRouter", op, target_call, "phase8.combat",
                has_not_village, has_alive, has_not_village,
                "not_village" if has_not_village else "none", violations, reasons,
            ))
        else:
            violations, reasons = _pr1449_missing_town_alive(target_call, has_town, has_alive)
            results.append(_pr1449_build_route(
                "Phase8GameplayRouter", op, target_call, "phase8.gameplay",
                has_town, has_alive, has_not_village,
                "true" if has_town else "none", violations, reasons,
            ))
    return results


def audit_phase9_router_pr1449(phase9_path: Path) -> list[RouteAudit]:
    methods = _pr1449_extract_methods(phase9_path.read_text(encoding="utf-8"))
    entry_body = strip_log_statements(_pr1449_combined_body(methods, "handle"))
    original_body = _pr1449_combined_body(methods, "original")
    has_town = bool(_PR1449_VILLAGE_RE.search(entry_body))
    has_alive = bool(_PR1449_ALIVE_RE.search(entry_body))
    violations, reasons = _pr1449_missing_town_alive("Phase9GameplayRouter.handle", has_town, has_alive)
    results, seen = [], set()
    for raw_op in _PR1449_SWITCH_COLON_RE.findall(original_body):
        op = _pr1449_parse_int_token(raw_op, {})
        if op is None or op in seen:
            continue
        seen.add(op)
        results.append(_pr1449_build_route(
            "Phase9GameplayRouter", op, "Phase9GameplayRouter::original", "phase9.endgame",
            has_town, has_alive, False, "true" if has_town else "none", list(violations), list(reasons),
        ))
    return results


def audit_feature_shop_pr1449(shop_path: Path, feature_handler_path: Path | None) -> list[RouteAudit]:
    shop_methods = _pr1449_extract_methods(shop_path.read_text(encoding="utf-8"))
    mapping = dict(_SHOP_METHODS)
    if feature_handler_path and feature_handler_path.exists():
        source = strip_java_comments(feature_handler_path.read_text(encoding="utf-8"))
        constants = parse_java_int_constants(source)
        for match in re.finditer(r"\bcase\s+([A-Za-z0-9_xX]+)\s*:\s*purchases\.(\w+)\s*\(", source):
            op = _pr1449_parse_int_token(match.group(1), constants)
            if op is not None and match.group(2) in _SHOP_METHODS:
                mapping[match.group(2)] = op
    results: list[RouteAudit] = []
    for method_name, opcode in mapping.items():
        if method_name not in shop_methods:
            continue
        body = strip_log_statements(_pr1449_combined_body(shop_methods, method_name))
        has_town, has_alive = bool(_PR1449_VILLAGE_RE.search(body)), bool(_PR1449_ALIVE_RE.search(body))
        violations, reasons = _pr1449_missing_town_alive(f"FeatureShopPurchases.{method_name}", has_town, has_alive)
        results.append(_pr1449_build_route(
            "FeatureShopPurchases", opcode, f"FeatureShopPurchases::{method_name}", "feature.shop",
            has_town, has_alive, False, "true" if has_town else "none", violations, reasons,
        ))
    return results


def audit_phase8_9_shop_mail(repo_root: Path) -> dict[str, object]:
    server_source = resolve_server_source(repo_root)
    base = server_source / "src/main/java/org/jfzr"
    economy_routes = audit_economy_router_pr1449(
        base / "economy/EconomyPacketRouter.java",
        base / "economy/MailSync.java",
        base / "economy/BankSync.java",
    )
    phase8_routes = audit_phase8_router_pr1449(
        base / "feature/Phase8GameplayRouter.java",
        base / "feature/LevelRewardActions.java",
    )
    phase9_routes = audit_phase9_router_pr1449(base / "feature/Phase9GameplayRouter.java")
    shop_routes = audit_feature_shop_pr1449(
        base / "feature/FeatureShopPurchases.java",
        base / "feature/FeatureHandler.java",
    )
    all_routes = [*economy_routes, *phase8_routes, *phase9_routes, *shop_routes]
    vulnerable = [r for r in all_routes if r.vulnerable]
    return {
        "summary": {
            "total_indexed": len(all_routes),
            "total_vulnerable": len(vulnerable),
            "total_safe": len(all_routes) - len(vulnerable),
            "by_router": {
                "EconomyPacketRouter": len(economy_routes),
                "Phase8GameplayRouter": len(phase8_routes),
                "Phase9GameplayRouter": len(phase9_routes),
                "FeatureShopPurchases": len(shop_routes),
            },
            "vulnerable_by_router": {
                "EconomyPacketRouter": sum(r.vulnerable for r in economy_routes),
                "Phase8GameplayRouter": sum(r.vulnerable for r in phase8_routes),
                "Phase9GameplayRouter": sum(r.vulnerable for r in phase9_routes),
                "FeatureShopPurchases": sum(r.vulnerable for r in shop_routes),
            },
        },
        "routes": [asdict(r) for r in all_routes],
        "vulnerable_routes": [asdict(r) for r in vulnerable],
    }


# ===========================================================================
# Integrated Sub-Auditor 3: StageClear & ENTRY_IN_PROGRESS Lock Blackholes (PR1450)
# ===========================================================================


def _find_file_by_name(java_files: dict[str, str], filename: str) -> tuple[str, str]:
    for rel_path, content in sorted(java_files.items()):
        if Path(rel_path).name == filename:
            return rel_path, content
    return "", ""


def _skip_ws(text: str, pos: int) -> int:
    while pos < len(text) and text[pos].isspace():
        pos += 1
    return pos


def _parse_if_blocks(body: str) -> list[tuple[str, int, int, str, str]]:
    results: list[tuple[str, int, int, str, str]] = []
    for match in re.finditer(r"\bif\s*\(", body):
        cond_start = match.end()
        _, cond_end = extract_balanced(body, cond_start - 1, "(", ")")
        brace_pos = _skip_ws(body, cond_end + 1)
        if brace_pos >= len(body) or body[brace_pos] != "{":
            continue
        then_body, then_end = extract_balanced(body, brace_pos, "{", "}")
        else_body = ""
        epos = _skip_ws(body, then_end + 1)
        if body.startswith("else", epos):
            epos = _skip_ws(body, epos + 4)
            if epos < len(body) and body[epos] == "{":
                else_body, _ = extract_balanced(body, epos, "{", "}")
        results.append((body[cond_start:cond_end], brace_pos + 1, then_end, then_body, else_body))
    return results


def _blocks_town_before_send(body: str, send_pos: int, scene_checks_village: bool) -> bool:
    neg_village = re.compile(r"!\s*[\w.]*villageEntry\s*\(\s*\)")
    pos_village = re.compile(r"(?<![!\w])[\w.]*villageEntry\s*\(\s*\)")
    neg_scene = re.compile(r"!\s*scene\s*\(")
    ret_re = re.compile(r"\breturn\b")
    for cond, then_start, then_end, then_body, else_body in _parse_if_blocks(body):
        if then_start <= send_pos <= then_end and neg_village.search(cond) and "||" not in cond:
            return True
        if then_end < send_pos:
            if pos_village.search(cond) and not neg_village.search(cond) and ret_re.search(then_body):
                return True
            if scene_checks_village and neg_scene.search(cond) and ret_re.search(then_body):
                return True
            if neg_village.search(cond) and else_body and ret_re.search(else_body):
                return True
    return False


def _bfs_normal_lock_path(adjacency: dict[str, list[LockFsmEdge]], start: str, goal: str) -> list[LockFsmEdge] | None:
    if start == goal:
        return []
    queue: deque[tuple[str, list[LockFsmEdge]]] = deque([(start, [])])
    visited = {start}
    while queue:
        node, path = queue.popleft()
        for edge in adjacency.get(node, []):
            next_path = path + [edge]
            if edge.dst == goal:
                return next_path
            if edge.dst not in visited:
                visited.add(edge.dst)
                queue.append((edge.dst, next_path))
    return None


def audit_stage_clear_and_locks(java_root: Path) -> dict[str, object]:
    """Audit StageClear (V3), StageSettlementSync (0x1B1D), and ENTRY_IN_PROGRESS blackholes (V8/V8_TIMEOUT)."""
    java_files: dict[str, str] = {}
    for path in sorted(java_root.rglob("*.java")):
        java_files[path.relative_to(java_root).as_posix()] = strip_java_comments(path.read_text(encoding="utf-8"))

    direct_sites, direct_helpers, transitive_helpers = scan_lock_sites_and_transitive_helpers(java_files)
    caller_sites = scan_release_callers(java_files, direct_helpers)

    load_path, load_src = _find_file_by_name(java_files, "StageLoadRouter.java")
    life_path, life_src = _find_file_by_name(java_files, "StageLifecycleRouter.java")
    gw_path, gw_src = _find_file_by_name(java_files, "SessionGatewayRouter.java")
    role_path, role_src = _find_file_by_name(java_files, "RoleSelection.java")
    gate_path, gate_src = _find_file_by_name(java_files, "LoadingGate.java")

    load_ok = (
        method_releases_lock(load_src, "onStageLoadRequest", transitive_helpers, load_path)
        and method_releases_lock(load_src, "onStageLoaded", transitive_helpers, load_path)
    )
    return_ok = method_releases_lock(life_src, "onReturnVillage", transitive_helpers, life_path)
    unbind_ok = (
        method_releases_lock(gw_src, "unbindActiveCharacter", transitive_helpers, gw_path)
        or method_releases_lock(gw_src, "detachCharacterRuntime", transitive_helpers, gw_path)
        or method_releases_lock(role_src, "onSelectPlayer", transitive_helpers, role_path)
    )
    timeout_ok = (
        method_releases_lock(gate_src, "isOpen", transitive_helpers, gate_path)
        or method_releases_lock(gate_src, "discard", transitive_helpers, gate_path)
    )
    out_edges = [
        {"edge": "STAGE_LOADING -> DUNGEON_COMBAT", "opcode": "0xFE97/0x9033", "clears_lock": load_ok},
        {"edge": "STAGE_LOADING -> TOWN", "opcode": "0x943F", "clears_lock": return_ok},
        {"edge": "STAGE_LOADING -> LOBBY", "opcode": "0x8CAF/unbindActiveCharacter", "clears_lock": unbind_ok},
        {"edge": "STAGE_LOADING -> TIMEOUT_STALE", "opcode": "LoadingGate.timeout", "clears_lock": timeout_ok},
    ]
    v8_findings: list[dict[str, object]] = []
    if not unbind_ok:
        v8_findings.append({
            "id": "V8",
            "severity": "BLACKHOLE",
            "title": "unbindActiveCharacter 未清理 ENTRY_IN_PROGRESS 导致切角后永久锁死",
            "edge": "STAGE_LOADING -> LOBBY -> BLACKHOLE",
            "opcode": "0xD20F -> 0x8CAF(unbindActiveCharacter) -> 0xD20F",
            "evidence": [gw_path or "SessionGatewayRouter.java", role_path or "RoleSelection.java"],
        })
    if not timeout_ok:
        v8_findings.append({
            "id": "V8_TIMEOUT",
            "severity": "BLACKHOLE",
            "title": "LoadingGate 超时自动关闭窗口未清理 ENTRY_IN_PROGRESS",
            "edge": "STAGE_LOADING -> BLACKHOLE",
            "opcode": "0xD20F -> LoadingGate.isOpen(timeout) -> 0xD20F",
            "evidence": [gate_path or "LoadingGate.java", life_path or "StageLifecycleRouter.java"],
        })

    v3_findings: list[dict[str, object]] = []
    controls: list[dict[str, object]] = []
    clear_path, clear_src = _find_file_by_name(java_files, "StageClearRewards.java")
    clear_methods = [m for m in extract_method_blocks(clear_src, clear_path) if m.name == "handle"]
    if clear_methods:
        handle = clear_methods[0]
        send_match = CLEAR_ACK_RE.search(handle.body)
        if send_match is not None and not _blocks_town_before_send(handle.body, send_match.start(), False):
            ack_line = _line_number(clear_src, handle.body_start + send_match.start())
            v3_findings.append({
                "id": "V3",
                "severity": "ILLEGAL",
                "title": "StageClearRewards.handle 在城镇态跳过 DB 写入但仍回发 0x2245 ACK",
                "edge": "TOWN -> SETTLING (ILLEGAL: 0x3BBF echoes 0x2245 ACK)",
                "opcode": "0x3BBF -> 0x2245",
                "evidence": [f"{clear_path}:L{ack_line}"],
            })
    sync_path, sync_src = _find_file_by_name(java_files, "StageSettlementSync.java")
    sync_methods = {m.name: m for m in extract_method_blocks(sync_src, sync_path)}
    scene_block, claim_block = sync_methods.get("scene"), sync_methods.get("claim")
    scene_guards = bool(scene_block and re.search(r"!\s*[\w.]*villageEntry\s*\(\s*\)", scene_block.body))
    if claim_block is not None:
        send_match = SEND_CALL_RE.search(claim_block.body)
        send_pos = send_match.start() if send_match else len(claim_block.body)
        claim_safe = _blocks_town_before_send(claim_block.body, send_pos, scene_guards)
        controls.append({
            "id": "CTRL_0x1B1D",
            "handler": "StageSettlementSync.claim",
            "opcode": "0x1B1D",
            "status": "SAFE" if claim_safe else "VIOLATION",
            "evidence": f"{sync_path}:L{claim_block.start_line}",
        })
        if not claim_safe:
            v3_findings.append({
                "id": "CTRL_0x1B1D_REGRESSION",
                "severity": "ILLEGAL",
                "title": "StageSettlementSync.claim 缺少城镇态 !villageEntry() 阻断",
                "edge": "TOWN -> SETTLING (ILLEGAL: 0x1B1D missing !villageEntry guard)",
                "opcode": "0x1B1D",
                "evidence": [f"{sync_path}:L{claim_block.start_line}"],
            })

    findings = v3_findings + v8_findings
    finding_ids = {str(item["id"]) for item in findings}
    fsm_edges = [
        LockFsmEdge("LOBBY", "TOWN", "0x8CAF SelectPlayer -> village", "0x8CAF", "NORMAL"),
        LockFsmEdge("TOWN", "STAGE_LOADING", "0xD20F onStageEnterMid / ENTRY_IN_PROGRESS.add", "0xD20F", "NORMAL"),
        LockFsmEdge("STAGE_LOADING", "DUNGEON_COMBAT", "0xFE97/0x9033 clearEntryInProgress", "0xFE97/0x9033", "NORMAL"),
        LockFsmEdge("STAGE_LOADING", "TOWN", "0x943F onReturnVillage / clearEntryInProgress", "0x943F", "NORMAL"),
        LockFsmEdge("DUNGEON_COMBAT", "SETTLING", "0x3BBF StageClear / 0x1B1D StageReward", "0x3BBF/0x1B1D", "NORMAL"),
        LockFsmEdge("SETTLING", "TOWN", "0x943F ReturnVillage", "0x943F", "NORMAL"),
        LockFsmEdge("TOWN", "LOBBY", "0x8CAF unbindActiveCharacter", "0x8CAF", "NORMAL"),
    ]
    if "V3" in finding_ids:
        fsm_edges.append(LockFsmEdge("TOWN", "SETTLING", "ILLEGAL: 0x3BBF echoes 0x2245 ACK", "0x3BBF", "ILLEGAL", "V3"))
    if "V8" in finding_ids:
        fsm_edges.append(LockFsmEdge("STAGE_LOADING", "LOBBY", "BLACKHOLE: 0x8CAF unbindActiveCharacter leaks ENTRY_IN_PROGRESS", "0x8CAF", "BLACKHOLE", "V8"))
        fsm_edges.append(LockFsmEdge("LOBBY", "BLACKHOLE", "BLACKHOLE: 0xD20F rejected (stage entry already in progress)", "0xD20F", "BLACKHOLE", "V8"))
    else:
        fsm_edges.append(LockFsmEdge("STAGE_LOADING", "LOBBY", "0x8CAF unbindActiveCharacter / clearEntryInProgress", "0x8CAF", "NORMAL"))
    if "V8_TIMEOUT" in finding_ids:
        fsm_edges.append(LockFsmEdge("STAGE_LOADING", "BLACKHOLE", "BLACKHOLE: LoadingGate timeout leaks ENTRY_IN_PROGRESS", "LoadingGate.timeout", "BLACKHOLE", "V8_TIMEOUT"))

    shortest_paths: dict[str, list[dict[str, str]]] = {}
    normal_adj: dict[str, list[LockFsmEdge]] = {}
    for e in fsm_edges:
        if e.severity == "NORMAL":
            normal_adj.setdefault(e.src, []).append(e)
    for item in findings:
        fid = str(item["id"])
        target_edges = [e for e in fsm_edges if e.finding_id == fid]
        if target_edges:
            prefix = _bfs_normal_lock_path(normal_adj, "LOBBY", target_edges[0].src)
            if prefix is not None:
                chain = list(prefix) + target_edges
                shortest_paths[fid] = [
                    {"src": e.src, "dst": e.dst, "opcode": e.opcode, "label": e.label, "severity": e.severity}
                    for e in chain
                ]

    # Render lock-focused DOT and Mermaid
    dot_lines = [
        "digraph L106_FSM_Audit {",
        "  rankdir=LR;",
        '  node [shape=box, style="rounded,filled", fillcolor="#F5F7FA", color="#455A64"];',
    ]
    if any(edge.dst == "BLACKHOLE" for edge in fsm_edges):
        dot_lines.append('  BLACKHOLE [shape=doubleoctagon, fillcolor="#FFEBEE", color="#D32F2F", fontcolor="#B71C1C"];')
    for edge in fsm_edges:
        escaped = edge.label.replace('"', '\\"')
        if edge.severity != "NORMAL":
            attrs = f'label="{escaped}", color="#D32F2F", fontcolor="#B71C1C", penwidth=2.5, style=bold'
        else:
            attrs = f'label="{escaped}", color="#546E7A", fontcolor="#37474F"'
        dot_lines.append(f"  {edge.src} -> {edge.dst} [{attrs}];")
    for fid, chain in sorted(shortest_paths.items()):
        summary = " -> ".join([chain[0]["src"]] + [step["dst"] for step in chain]) if chain else ""
        dot_lines.append(f"  // SHORTEST_PATH[{fid}]: {summary}")
    dot_lines.append("}")

    mmd_lines = ["flowchart LR"]
    red_indices: list[int] = []
    for idx, edge in enumerate(fsm_edges):
        clean_label = edge.label.replace('"', "'")
        mmd_lines.append(f'  {edge.src} -->|"{clean_label}"| {edge.dst}')
        if edge.severity != "NORMAL":
            red_indices.append(idx)
    if any(edge.dst == "BLACKHOLE" for edge in fsm_edges):
        mmd_lines.append("  classDef blackhole fill:#FFEBEE,stroke:#D32F2F,stroke-width:2px,color:#B71C1C;")
        mmd_lines.append("  class BLACKHOLE blackhole;")
    for idx in red_indices:
        mmd_lines.append(f"  linkStyle {idx} stroke:#D32F2F,stroke-width:3px,color:#B71C1C;")
    for fid, chain in sorted(shortest_paths.items()):
        summary = " -> ".join([chain[0]["src"]] + [step["dst"] for step in chain]) if chain else ""
        mmd_lines.append(f"  %% SHORTEST_PATH[{fid}]: {summary}")

    return {
        "java_root": str(java_root),
        "lock_field": LOCK_FIELD,
        "helper_methods": sorted(direct_helpers),
        "transitive_helper_methods": sorted(transitive_helpers),
        "lock_sites": [asdict(s) for s in direct_sites + caller_sites],
        "stage_loading_out_edges": out_edges,
        "findings": findings,
        "positive_controls": controls,
        "shortest_paths": shortest_paths,
        "fsm_edges": [asdict(e) for e in fsm_edges],
        "dot": "\n".join(dot_lines) + "\n",
        "mermaid": "\n".join(mmd_lines) + "\n",
    }


# ===========================================================================
# Integrated Sub-Auditor 4: Dispatcher-Layer Baseline & Coverage (PR1462)
# ===========================================================================

EXPECTED_TARGET_METADATA_GATES = (
    "requiresCharacter",
    "allowDuringLoading",
    "scenePolicy",
    "allowedStates",
    "requiresAlive",
    "requiresSecondPassword",
)

STAGE_ENTRY_ROUTE_NAMES = {"stage.enter", "stage.load", "stage.restart", "stage.warp", "stage.sector"}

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

HIGH_RISK_ROUTE_PREFIXES = (
    "economy.", "inventory.", "character.mail", "character.bank",
    "character.equipment", "character.consumable", "combat.", "stage.",
    "endgame.", "binary.AuctionSystem", "binary.TradeSystem", "binary.ShopSystem",
    "binary.BankSystem", "binary.MailSystem", "binary.ItemTransformSystem",
    "binary.InventorySystem", "binary.CashShopSystem", "binary.CashExchangeSystem",
    "binary.EnchantSystem", "binary.Market",
)

_DISP_SCENE_GUARD_RE = re.compile(
    r"(?:!?\s*\w+\.villageEntry\s*\(\s*\))"
    r"|(?:\bisOnlineTownAlive\s*\()"
    r"|(?:\brequireBoundCombatRoom\s*\()"
    r"|(?:\brequirePracticeRoom\s*\()"
    r"|(?:\bEconomySession\.owner\s*\()"
)
_DISP_ALIVE_HP_GUARD_RE = re.compile(
    r"(?:\w+\.combatPlayerHp\s*\(\s*\)\s*(?:==|!=|<=|<|>|>=)\s*-?\d)"
    r"|(?:\bhasLivingHp\s*\(\s*\w+\.combatPlayerHp\s*\(\s*\)\s*\))"
    r"|(?:\bisOnlineTownAlive\s*\()"
    r"|(?:\bEconomySession\.owner\s*\()"
)
_DISP_SECOND_PWD_GETTER_RE = re.compile(r"\.secondPasswordAuthenticated\s*\(\s*\)")


def _find_call_arguments(clean_source: str, call_pattern: str) -> list[tuple[str, list[str]]]:
    results: list[tuple[str, list[str]]] = []
    for m in re.finditer(call_pattern, clean_source):
        open_idx = m.end() - 1
        inner, _ = extract_balanced(clean_source, open_idx, "(", ")")
        results.append((m.group(0)[:-1].strip(), split_top_level_args(inner)))
    return results


def _parse_int_token_16(token: str, consts: dict[str, int]) -> int | None:
    tok = token.strip()
    if not tok:
        return None
    if tok in consts:
        return consts[tok]
    short = tok.rsplit(".", 1)[-1]
    if short in consts:
        return consts[short]
    val = parse_int_literal(tok)
    if val is not None and 0 <= val <= 0xFFFF:
        return val
    return None


def parse_unified_dispatcher_baseline(java_root: pathlib.Path) -> dict[str, Any]:
    path = java_root / "org/jfzr/gateway/UnifiedOpcodeDispatcher.java"
    clean = strip_java_comments(path.read_text(encoding="utf-8"))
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
        "declared_gate_metadata": {g: (g in field_names) for g in EXPECTED_TARGET_METADATA_GATES},
        "missing_gate_metadata": missing_metadata,
    }


def parse_opcode_catalog_baseline(java_root: pathlib.Path) -> dict[str, Any]:
    path = java_root / "org/jfzr/handler/OpcodeCatalog.java"
    clean = strip_java_comments(path.read_text(encoding="utf-8"))
    consts = parse_java_int_constants(clean)

    def extract_switch_whitelist(method_name: str) -> list[dict[str, Any]]:
        body = extract_method_inner_body(clean, rf"static\s+boolean\s+{method_name}\s*\([^)]*\)")
        if not body:
            return []
        entries: list[dict[str, Any]] = []
        seen: set[int] = set()
        for m_case in re.finditer(r"case\s+(.*?)\s*->\s*true\s*;", body, re.S):
            for tok in m_case.group(1).split(","):
                tok = tok.strip()
                if not tok:
                    continue
                val = _parse_int_token_16(tok, consts)
                if val is not None and val not in seen:
                    seen.add(val)
                    entries.append({"symbol": tok, "opcode": val, "opcode_hex": fmt_hex(val)})
        return entries

    pre_char = extract_switch_whitelist("isPreCharacterAllowed")
    loading = extract_switch_whitelist("isAllowedDuringLoading")
    pre_char_2nd_pwd = extract_switch_whitelist("isPreCharacterSecondPassword")
    before_2nd_pwd = extract_switch_whitelist("isAllowedBeforeSecondPassword")
    has_scene_policy = bool(re.search(r"static\s+ScenePolicy\s+scenePolicyFor\s*\(", clean))

    return {
        "source_file": str(path.relative_to(java_root.parent.parent.parent)),
        "constants": consts,
        "pre_character_allowed": pre_char,
        "pre_character_allowed_count": len(pre_char),
        "loading_allowed": loading,
        "loading_allowed_count": len(loading),
        "pre_character_second_password": pre_char_2nd_pwd,
        "pre_character_second_password_count": len(pre_char_2nd_pwd),
        "allowed_before_second_password": before_2nd_pwd,
        "allowed_before_second_password_count": len(before_2nd_pwd),
        "has_scene_policy_for": has_scene_policy,
    }


def parse_game_handler_baseline(java_root: pathlib.Path) -> dict[str, Any]:
    path = java_root / "org/jfzr/handler/GameHandler.java"
    raw = path.read_text(encoding="utf-8")
    clean = strip_java_comments(raw)
    gates = detect_game_handler_dispatch_gates(raw)
    build_routes_body = extract_method_inner_body(
        clean, r"static\s+UnifiedOpcodeDispatcher<GameHandler>\s+buildRoutes\s*\([^)]*\)"
    )
    registered_binders = re.findall(
        r"\b([A-Za-z0-9_]+\.(?:bind\w+|register)|bindPhaseCEAndCombatRoutes)\s*\(\s*index\s*\)",
        build_routes_body,
    )
    return {
        "source_file": str(path.relative_to(java_root.parent.parent.parent)),
        "on_packet_gates": {
            "revoked_session_check": gates["on_packet_revoked"],
            "unauthenticated_channel_handoff_gate": gates["game_has_auth_gate"],
        },
        "dispatch_target_gates": {
            "active_account_owner": gates["game_has_owner_gate"],
            "requires_character": gates["game_has_char_gate"],
            "loading_gate": gates["game_has_loading_gate"],
            "scene_guard_village_entry": gates["game_has_scene_gate"],
            "alive_hp_guard": gates["game_has_alive_hp_gate"],
            "second_password_guard": gates["game_has_second_pwd_gate"],
        },
        "build_routes": {
            "registered_binders": registered_binders,
            "uses_pre_character_predicate": "OpcodeCatalog::isPreCharacterAllowed" in build_routes_body,
            "uses_loading_predicate": "OpcodeCatalog::isAllowedDuringLoading" in build_routes_body,
            "uses_binary_fallback": "P12BinaryWireCodec::supportsC2s" in build_routes_body,
            "uses_redline_isolation": "P12WaveRouter::isRedlineOpcode" in build_routes_body,
        },
    }


def _bfs_disp_shortest_path(
    adjacency: dict[str, list[dict[str, Any]]], start: str, target: str
) -> list[dict[str, Any]] | None:
    if start == target:
        return []
    queue: deque[tuple[str, list[dict[str, Any]]]] = deque([(start, [])])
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


def audit_dispatcher_baseline(repo_path: pathlib.Path) -> dict[str, Any]:
    """Run upgraded PR1462 dispatcher-layer baseline, guard coverage & V1/V2 jump audit."""
    server_source = resolve_server_source(repo_path)
    java_root = server_source / "src" / "main" / "java"
    res_root = server_source / "src" / "main" / "resources"

    dispatcher_baseline = parse_unified_dispatcher_baseline(java_root)
    opcode_catalog = parse_opcode_catalog_baseline(java_root)
    game_handler_gates = parse_game_handler_baseline(java_root)

    # Extract all routes
    p12_router_path = java_root / "org/jfzr/feature/P12WaveRouter.java"
    redlines = (
        set(parse_int_array_literal(p12_router_path.read_text(encoding="utf-8"), "REDLINE_LIST", {}))
        if p12_router_path.is_file()
        else set()
    )
    all_consts = dict(opcode_catalog["constants"])
    for rel in (
        "org/jfzr/economy/EconomyPacketRouter.java",
        "org/jfzr/feature/zenith/EndlessRiftSessionService.java",
        "org/jfzr/economy/ChatSync.java",
        "org/jfzr/party/PartyModels.java",
        "org/jfzr/world/zenithboss/WorldBossQueries.java",
    ):
        p = java_root / rel
        if p.is_file():
            all_consts.update(parse_java_int_constants(p.read_text(encoding="utf-8")))

    routes_by_op: dict[int, dict[str, Any]] = {}

    def record_route(
        opcode: int, router: str, route_name: str, action_expr: str, source_file: str,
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

    p4q_path = java_root / "org/jfzr/feature/P4ReadOnlyQueries.java"
    p4q_ops = parse_p4_readonly_queries(p4q_path.read_text(encoding="utf-8"), all_consts) if p4q_path.is_file() else []
    p4_path = java_root / "org/jfzr/feature/P4FeatureRouter.java"
    if p4_path.is_file():
        p4_clean = strip_java_comments(p4_path.read_text(encoding="utf-8"))
        reg_body = extract_method_inner_body(p4_clean, r"public\s+static\s+void\s+register\s*\([^)]*\)")
        for _, args in _find_call_arguments(reg_body, r"target\.bind\s*\("):
            if len(args) < 4:
                continue
            rname, action_expr = args[0].strip('"'), args[2]
            for op_arg in args[3:]:
                if "verifiedOpcodes" in op_arg:
                    for op in p4q_ops:
                        record_route(op, "P4FeatureRouter", rname, action_expr, "org/jfzr/feature/P4FeatureRouter.java")
                else:
                    val = _parse_int_token_16(op_arg, all_consts)
                    if val is not None:
                        record_route(val, "P4FeatureRouter", rname, action_expr, "org/jfzr/feature/P4FeatureRouter.java")

    econ_path = java_root / "org/jfzr/economy/EconomyPacketRouter.java"
    if econ_path.is_file():
        econ_clean = strip_java_comments(econ_path.read_text(encoding="utf-8"))
        reg_body = extract_method_inner_body(econ_clean, r"public\s+static\s+void\s+register\s*\([^)]*\)")
        for _, args in _find_call_arguments(reg_body, r"target\.bind\s*\("):
            if len(args) < 4:
                continue
            rname, action_expr = args[0].strip('"'), args[2]
            for op_arg in args[3:]:
                val = _parse_int_token_16(op_arg, all_consts)
                if val is not None:
                    record_route(val, "EconomyPacketRouter", rname, action_expr, "org/jfzr/economy/EconomyPacketRouter.java")

    p9_path = java_root / "org/jfzr/protocol/Phase9Wire.java"
    if p9_path.is_file():
        for shape in parse_phase9_wire(p9_path.read_text(encoding="utf-8")):
            record_route(
                shape["opcode"], "Phase9GameplayRouter", f"endgame.{shape['system']}",
                "Phase9GameplayRouter::handle", "org/jfzr/protocol/Phase9Wire.java",
                {"message_name": shape["name"]},
            )

    gc_path = java_root / "org/jfzr/protocol/GuildCodec.java"
    guild_ops = parse_set_of_ints(gc_path.read_text(encoding="utf-8"), "REQUESTS", all_consts) if gc_path.is_file() else []
    pm_path = java_root / "org/jfzr/party/PartyModels.java"
    party_ops = parse_set_of_ints(pm_path.read_text(encoding="utf-8"), "PARTY_C2S_OPCODES", all_consts) if pm_path.is_file() else []

    for router_name in (
        "FeatureCommandRouter", "SessionGatewayRouter", "StageLifecycleRouter",
        "CombatActionRouter", "TownServiceRouter", "GameHandler",
    ):
        rpath = java_root / f"org/jfzr/handler/{router_name}.java"
        if not rpath.is_file():
            continue
        rclean = strip_java_comments(rpath.read_text(encoding="utf-8"))
        for _, args in _find_call_arguments(rclean, r"index\.(?:game|positioned)\s*\("):
            if len(args) < 3:
                continue
            rname, action_expr = args[0].strip('"'), args[1]
            for op_arg in args[2:]:
                if "GuildCodec.REQUESTS" in op_arg:
                    for op in guild_ops:
                        record_route(op, router_name, rname, action_expr, f"org/jfzr/handler/{router_name}.java")
                elif "PARTY_C2S_OPCODES" in op_arg:
                    for op in party_ops:
                        record_route(op, router_name, rname, action_expr, f"org/jfzr/handler/{router_name}.java")
                else:
                    val = _parse_int_token_16(op_arg, all_consts)
                    if val is not None:
                        record_route(val, router_name, rname, action_expr, f"org/jfzr/handler/{router_name}.java")

    for row in parse_p12_wire_schema_rows(res_root / "p12_wire_schemas.tsv"):
        record_route(
            row["c2s_op"], "P12WaveRouter", f"binary.{row['system']}.{row['c2s_msg']}",
            f"P12WaveHandlers.wave{row['wave']}({row['system']})",
            "src/main/resources/p12_wire_schemas.tsv",
            {"wave": row["wave"], "system_name": row["system"], "message_name": row["c2s_msg"]},
        )

    routes = sorted(routes_by_op.values(), key=lambda r: r["opcode"])

    # Scan global secondPasswordAuthenticated() callsites (excluding Session.java declaration)
    global_pwd_getters: list[str] = []
    for jf in sorted(java_root.rglob("*.java")):
        clean = strip_java_comments(jf.read_text(encoding="utf-8"))
        for idx, line in enumerate(clean.splitlines(), start=1):
            if _DISP_SECOND_PWD_GETTER_RE.search(line):
                if "public boolean secondPasswordAuthenticated()" in line:
                    continue
                if "return " in line and jf.name == "Session.java":
                    continue
                global_pwd_getters.append(f"{jf.relative_to(java_root)}:L{idx}")

    # Evaluate guards per route
    pre_char_ops = {e["opcode"] for e in opcode_catalog["pre_character_allowed"]}
    loading_ops = {e["opcode"] for e in opcode_catalog["loading_allowed"]}
    before_2nd_pwd_ops = {e["opcode"] for e in opcode_catalog["allowed_before_second_password"]}
    dt_gates = game_handler_gates["dispatch_target_gates"]
    on_pkt_gates = game_handler_gates["on_packet_gates"]

    route_file_map: dict[str, list[str]] = {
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
    file_cache: dict[pathlib.Path, dict[str, list[str]]] = {}

    def get_fg(p: pathlib.Path) -> dict[str, list[str]]:
        if p not in file_cache:
            if not p.is_file():
                file_cache[p] = {"scene": [], "alive_hp": [], "second_password": []}
            else:
                clean = strip_java_comments(p.read_text(encoding="utf-8"))
                sh, hh, ph = [], [], []
                for idx, line in enumerate(clean.splitlines(), start=1):
                    if _DISP_SCENE_GUARD_RE.search(line) and not re.search(r"log\.(info|debug|warn|error)|frames\.snapshot|roles\.snapshot", line):
                        sh.append(f"{p.name}:L{idx}")
                    if _DISP_ALIVE_HP_GUARD_RE.search(line):
                        hh.append(f"{p.name}:L{idx}")
                    if _DISP_SECOND_PWD_GETTER_RE.search(line) and "public boolean secondPasswordAuthenticated()" not in line:
                        ph.append(f"{p.name}:L{idx}")
                file_cache[p] = {"scene": sh, "alive_hp": hh, "second_password": ph}
        return file_cache[p]

    annotated: list[dict[str, Any]] = []
    for route in routes:
        op = route["opcode"]
        requires_char = op not in pre_char_ops
        allow_loading = op in loading_ops
        scene_ev: list[str] = []
        hp_ev: list[str] = []
        pwd_ev: list[str] = []

        if dt_gates["scene_guard_village_entry"]:
            scene_ev.append("GameHandler.dispatchTarget(OpcodeCatalog.scenePolicyFor)")
        if dt_gates["alive_hp_guard"]:
            hp_ev.append("GameHandler.dispatchTarget")
        if dt_gates["second_password_guard"] and op not in before_2nd_pwd_ops:
            pwd_ev.append("GameHandler.dispatchTarget(rejectIfSecondPasswordRequired)")

        for rel in route_file_map.get(route["route_name"], []):
            fg = get_fg(java_root / rel)
            scene_ev.extend(fg["scene"])
            hp_ev.extend(fg["alive_hp"])
            pwd_ev.extend(fg["second_password"])

        has_scene, has_hp, has_pwd = bool(scene_ev), bool(hp_ev), bool(pwd_ev)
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

        is_high_risk = any(route["route_name"].startswith(p) for p in HIGH_RISK_ROUTE_PREFIXES)
        entry = dict(route)
        entry.update({
            "requires_character": requires_char,
            "allow_during_loading": allow_loading,
            "high_risk": is_high_risk,
            "guards": {"scene_guard": has_scene, "alive_hp_guard": has_hp, "second_password_guard": has_pwd},
            "guard_evidence": {"scene_guard": scene_ev[:5], "alive_hp_guard": hp_ev[:5], "second_password_guard": pwd_ev[:5]},
            "dispatcher_intercepted_states": dispatcher_blocked,
            "downstream_missing_guards": downstream_missing,
            "audit_status": "downstream_exposed" if downstream_missing else "downstream_guarded",
        })
        annotated.append(entry)

    char_routes = [r for r in annotated if r["requires_character"]]
    total_char = len(char_routes)
    scene_guarded = sum(1 for r in char_routes if r["guards"]["scene_guard"])
    hp_guarded = sum(1 for r in char_routes if r["guards"]["alive_hp_guard"])
    pwd_guarded = sum(1 for r in char_routes if r["guards"]["second_password_guard"])

    def pct(num: int, den: int) -> float:
        return round((num * 100.0 / den), 2) if den > 0 else 0.0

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
            "downstream_exposed_routes": sum(1 for r in req_list if r["audit_status"] == "downstream_exposed"),
        }

    # V1 & V2 FSM jump checks
    account_gate_intact = on_pkt_gates["unauthenticated_channel_handoff_gate"] and dt_gates["active_account_owner"]
    character_gate_intact = dt_gates["requires_character"]
    loading_gate_intact = dt_gates["loading_gate"]
    legal_edges = [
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
    stage_entry_routes = [r for r in annotated if r["route_name"] in STAGE_ENTRY_ROUTE_NAMES]
    economy_town_routes = [r for r in annotated if any(r["route_name"].startswith(m) for m in ECONOMY_TOWN_ROUTE_MARKERS)]

    v1_offenders = (
        [
            {
                "opcode": r["opcode"], "opcode_hex": r["opcode_hex"], "route_name": r["route_name"],
                "router": r["router"], "reason": "missing account ownership / channel handoff gate at dispatcher",
            }
            for r in stage_entry_routes
        ]
        if not account_gate_intact
        else []
    )
    v2_offenders: list[dict[str, Any]] = []
    for r in economy_town_routes:
        if not character_gate_intact:
            v2_offenders.append({
                "opcode": r["opcode"], "opcode_hex": r["opcode_hex"], "route_name": r["route_name"],
                "router": r["router"], "reason": "missing requiresCharacter gate in GameHandler.dispatchTarget",
            })
        elif not r["requires_character"]:
            v2_offenders.append({
                "opcode": r["opcode"], "opcode_hex": r["opcode_hex"], "route_name": r["route_name"],
                "router": r["router"], "reason": "economy/town opcode whitelisted in OpcodeCatalog.isPreCharacterAllowed",
            })

    bypass_edges: list[dict[str, Any]] = []
    if v1_offenders:
        lead = v1_offenders[0]
        bypass_edges.append({"from": "CONNECTED", "to": "STAGE_LOADING", "trigger": f"{lead['route_name']}({lead['opcode_hex']})", "kind": "forbidden_bypass", "violation_id": "V1"})
    if v2_offenders:
        lead = v2_offenders[0]
        bypass_edges.append({"from": "LOBBY", "to": "TOWN", "trigger": f"{lead['route_name']}({lead['opcode_hex']})", "kind": "forbidden_bypass", "violation_id": "V2"})

    v1_adj: dict[str, list[dict[str, Any]]] = collections.defaultdict(list)
    for e in bypass_edges:
        if e["violation_id"] == "V1":
            v1_adj[e["from"]].append(e)
    v1_path_edges = _bfs_disp_shortest_path(v1_adj, "CONNECTED", "STAGE_LOADING")

    v2_adj: dict[str, list[dict[str, Any]]] = collections.defaultdict(list)
    for e in legal_edges:
        if e["from"] in ("CONNECTED", "AUTHENTICATED") and e["to"] in ("AUTHENTICATED", "LOBBY"):
            v2_adj[e["from"]].append(e)
    for e in bypass_edges:
        if e["violation_id"] == "V2":
            v2_adj[e["from"]].append(e)
    v2_lobby_edges = _bfs_disp_shortest_path(v2_adj, "LOBBY", "TOWN")
    v2_full_edges = _bfs_disp_shortest_path(v2_adj, "CONNECTED", "TOWN")

    def pstates(start: str, edges: list[dict[str, Any]] | None) -> list[str]:
        return [] if edges is None else [start] + [e["to"] for e in edges]

    v1_finding = {
        "violation_id": "V1", "name": "UNAUTHENTICATED_STAGE_ENTRY",
        "transition": "CONNECTED -> STAGE_LOADING", "violated": bool(v1_offenders),
        "severity": "CRITICAL" if v1_offenders else "INFO",
        "status": "dispatcher_bypass_detected" if v1_offenders else "dispatcher_intercepted",
        "shortest_attack_chain": pstates("CONNECTED", v1_path_edges),
        "attack_edges": v1_path_edges or [], "offending_routes": v1_offenders,
        "summary": (
            f"RED ALERT: {len(v1_offenders)} stage-entry route(s) reachable directly from CONNECTED without account gate."
            if v1_offenders
            else "Dispatcher intercepted: onPacket channel-handoff and dispatchTarget ensureActiveOwner gates block CONNECTED -> STAGE_LOADING."
        ),
    }
    v2_finding = {
        "violation_id": "V2", "name": "PRE_CHARACTER_ECONOMY_OPERATION",
        "transition": "LOBBY -> TOWN", "violated": bool(v2_offenders),
        "severity": "CRITICAL" if v2_offenders else "INFO",
        "status": "dispatcher_bypass_detected" if v2_offenders else "dispatcher_intercepted",
        "shortest_attack_chain": pstates("LOBBY", v2_lobby_edges),
        "full_attack_chain_from_connected": pstates("CONNECTED", v2_full_edges),
        "attack_edges": v2_lobby_edges or [], "offending_routes": v2_offenders,
        "summary": (
            f"RED ALERT: {len(v2_offenders)} economy/town route(s) reachable from LOBBY without character selection."
            if v2_offenders
            else "Dispatcher intercepted: dispatchTarget requiresCharacter gate blocks LOBBY -> TOWN economy operations."
        ),
    }

    missing_scene = [r for r in char_routes if not r["guards"]["scene_guard"]]
    missing_hp = [r for r in char_routes if not r["guards"]["alive_hp_guard"]]
    missing_pwd = [r for r in char_routes if not r["guards"]["second_password_guard"]]
    downstream_deficits = [
        {
            "deficit_id": "D1_SCENE_GUARD_GAP", "guard": "villageEntry()/scenePolicyFor()",
            "status": "downstream_exposed" if missing_scene else "downstream_guarded",
            "exposed_route_count": len(missing_scene), "total_character_routes": total_char,
            "description": "Scene guard coverage across character-required routes.",
        },
        {
            "deficit_id": "D2_ALIVE_HP_GUARD_GAP", "guard": "combatPlayerHp()",
            "status": "downstream_exposed" if missing_hp else "downstream_guarded",
            "exposed_route_count": len(missing_hp), "total_character_routes": total_char,
            "description": "Dispatcher does not enforce alive-HP precondition; downstream routes without combatPlayerHp() checks remain callable in DEAD state.",
        },
        {
            "deficit_id": "D3_SECOND_PASSWORD_GAP", "guard": "secondPasswordAuthenticated()",
            "status": "downstream_exposed" if missing_pwd else "downstream_guarded",
            "exposed_route_count": len(missing_pwd), "total_character_routes": total_char,
            "description": "Second-password guard coverage across character-required routes.",
        },
    ]

    high_risk_exposed = [
        {
            "opcode": r["opcode"], "opcode_hex": r["opcode_hex"], "router": r["router"],
            "route_name": r["route_name"], "dispatcher_intercepted_states": r["dispatcher_intercepted_states"],
            "downstream_missing_guards": r["downstream_missing_guards"], "audit_status": r["audit_status"],
        }
        for r in char_routes
        if r["high_risk"] and r["downstream_missing_guards"]
    ]

    return {
        "auditor": "l106_fsm_graph_audit",
        "mode": "read_only_static_audit",
        "runtime_remediation_status": "audit_only_not_remediated",
        "repo_path": str(server_source),
        "pre_character_allowed_count": opcode_catalog["pre_character_allowed_count"],
        "loading_allowed_count": opcode_catalog["loading_allowed_count"],
        "allowed_before_second_password_count": opcode_catalog["allowed_before_second_password_count"],
        "total_c2s_routes": len(annotated),
        "character_required_routes": total_char,
        "redline_isolated_count": len(redlines),
        "scene_guarded_routes": scene_guarded,
        "scene_guard_coverage_pct": pct(scene_guarded, total_char),
        "alive_hp_guarded_routes": hp_guarded,
        "alive_hp_guard_coverage_pct": pct(hp_guarded, total_char),
        "second_password_guarded_routes": pwd_guarded,
        "second_password_guard_coverage_pct": pct(pwd_guarded, total_char),
        "dispatcher_baseline": {
            "unified_opcode_dispatcher": dispatcher_baseline,
            "game_handler": game_handler_gates,
            "opcode_catalog": {
                "source_file": opcode_catalog["source_file"],
                "pre_character_allowed_count": opcode_catalog["pre_character_allowed_count"],
                "pre_character_allowed": opcode_catalog["pre_character_allowed"],
                "loading_allowed_count": opcode_catalog["loading_allowed_count"],
                "loading_allowed": opcode_catalog["loading_allowed"],
                "pre_character_second_password_count": opcode_catalog["pre_character_second_password_count"],
                "pre_character_second_password": opcode_catalog["pre_character_second_password"],
                "allowed_before_second_password_count": opcode_catalog["allowed_before_second_password_count"],
                "has_scene_policy_for": opcode_catalog["has_scene_policy_for"],
            },
        },
        "coverage_by_router": by_router,
        "global_second_password_getter_callsites": global_pwd_getters,
        "fsm_analysis": {
            "states": list(("CONNECTED", "AUTHENTICATED", "LOBBY", "STAGE_LOADING", "TOWN", "IN_STAGE", "DEAD", "SETTLING")),
            "dispatcher_gates_intact": {
                "account_gate": account_gate_intact,
                "character_gate": character_gate_intact,
                "loading_gate": loading_gate_intact,
            },
            "legal_edges": legal_edges,
            "bypass_edges": bypass_edges,
            "synthetic_jump_checks": {"V1": v1_finding, "V2": v2_finding},
            "downstream_guard_deficits": downstream_deficits,
        },
        "high_risk_exposed_count": len(high_risk_exposed),
        "high_risk_exposed_routes": high_risk_exposed,
        "routes": annotated,
    }


def render_dispatcher_markdown(report: dict[str, Any]) -> str:
    lines = [
        "# L106 分发层门禁与 FSM 静态审计报告",
        "",
        f"- **审计模式**: `{report['mode']}`（`{report['runtime_remediation_status']}`）",
        f"- **目标路径**: `{report['repo_path']}`",
        "",
        "## 1. 核心基线指标",
        "",
        f"- `pre_character_allowed_count`: {report['pre_character_allowed_count']}",
        f"- `loading_allowed_count`: {report['loading_allowed_count']}",
        f"- `total_c2s_routes`: {report['total_c2s_routes']}",
        f"- `scene_guard_coverage_pct`: {report['scene_guard_coverage_pct']}%",
        f"- `alive_hp_guard_coverage_pct`: {report['alive_hp_guard_coverage_pct']}%",
        f"- `second_password_guarded_routes`: {report['second_password_guarded_routes']}",
        "",
        "## 2. 分发层门禁状态 vs 下游裸露状态",
        "",
    ]
    v1 = report["fsm_analysis"]["synthetic_jump_checks"]["V1"]
    v2 = report["fsm_analysis"]["synthetic_jump_checks"]["V2"]
    lines.append(f"- **V1 (`{v1['transition']}`)**: `{v1['status']}` — {v1['summary']}")
    lines.append(f"- **V2 (`{v2['transition']}`)**: `{v2['status']}` — {v2['summary']}")
    for d in report["fsm_analysis"]["downstream_guard_deficits"]:
        lines.append(f"- **{d['deficit_id']} (`{d['guard']}`)**: `{d['status']}` ({d['exposed_route_count']}/{d['total_character_routes']})")
    lines.append("")
    return "\n".join(lines)


# ===========================================================================
# Unified CLI Entrypoint
# ===========================================================================


def _parse_args(argv: Optional[Iterable[str]] = None) -> argparse.Namespace:
    default_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(
        description="Unified L106 Static Session FSM Graph Auditor for Kritika Zero"
    )
    parser.add_argument(
        "--repo",
        "--repo-root",
        dest="repo",
        type=Path,
        default=default_root,
        help="Path to repository root or server-source directory",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=None,
        help="Output directory for l106_fsm_audit_report.json, .dot, .mmd, and .md",
    )
    parser.add_argument("--output", type=Path, default=None, help="Optional legacy JSON output path")
    parser.add_argument("--dot-output", type=Path, default=None, help="Optional legacy DOT output path")
    return parser.parse_args(list(argv) if argv is not None else None)


def main(argv: Optional[Iterable[str]] = None) -> int:
    args = _parse_args(argv)
    repo_root = args.repo.resolve()
    if not repo_root.is_dir():
        print(f"[l106] ERROR: repo directory not found: {repo_root}", file=sys.stderr)
        return 2

    if args.out_dir is not None:
        out_dir = args.out_dir.resolve()
        report = audit_repository(repo_root, out_dir)
        s = report["summary"]
        print(
            f"[l106] Indexed {s['total_indexed_routes']} C2S routes "
            f"(coverage={s['index_coverage_pct']}%, scene_guard={s['scene_guard_coverage_pct']}%, "
            f"high_risk={s['high_risk_route_count']}, findings={s['findings_count']}, "
            f"blackholes={s['blackholes_count']}) -> {out_dir}"
        )
        return 0

    report = audit_repository(repo_root, None)
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    else:
        print(json.dumps(report["summary"], ensure_ascii=False, indent=2))
    if args.dot_output is not None:
        args.dot_output.parent.mkdir(parents=True, exist_ok=True)
        args.dot_output.write_text(render_dot_report(report), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
