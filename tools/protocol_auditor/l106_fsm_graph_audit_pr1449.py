# 【模块职责】静态索引 Phase8/9、商店与经济邮件路由并构建 FSM 越权捷径图。
# 【上游入口与下游输出】读取 server-source 路由器源码，输出路由清单、守卫差异与最短攻击路径。
# 【线程模型与不变量】纯只读静态分析，严禁修改任何 Java 源码或写入业务数据库。
# 【安全修改指南（供人类与轻量 AI 阅读）】守卫判定须保持方法级粒度，改动后运行 test_l106_fsm_graph_audit_pr1449.py。
"""L106 FSM Graph Auditor for Phase8/9, FeatureShopPurchases, and Economy/Mail routes."""

from __future__ import annotations

import argparse
from collections import deque
from dataclasses import asdict, dataclass, field
import json
from pathlib import Path
import re
import sys

COMMENT_OR_STR_RE = re.compile(r'"(?:\\.|[^"\\])*"|//[^\n]*|/\*[\s\S]*?\*/')
CONST_DECL_RE = re.compile(
    r"\b(?:public|private|protected)?\s*static\s+final\s+(?:int|long)\s+([^;]+);"
)
CONST_ITEM_RE = re.compile(r"\b([A-Z][A-Z0-9_]*)\s*=\s*(0[xX][0-9a-fA-F_]+|\d[\d_]*)[lL]?")
METHOD_HEAD_RE = re.compile(
    r"^[ \t]*(?:(?:public|private|protected|static|final|synchronized)[ \t]+)*"
    r"[A-Za-z_][\w<>., \t\[\]?]*[ \t]+([a-zA-Z_]\w*)\s*\(([^)]*)\)\s*(?:throws\s+[^{]+)?\{",
    re.MULTILINE,
)
TARGET_BIND_RE = re.compile(r"target\.bind\s*\(([\s\S]*?)\)\s*;")
SWITCH_ARROW_RE = re.compile(r"\bcase\s+([A-Za-z0-9_xX]+)\s*->\s*([A-Za-z0-9_.]+)\s*\(")
SWITCH_COLON_RE = re.compile(r"\bcase\s+(0[xX][0-9a-fA-F]+|\d+)\s*:")
BOOL_OP_FLAG_RE = re.compile(r"\bboolean\s+(\w+)\s*=\s*([^;]+);")
OWNER_CALL_RE = re.compile(
    r"EconomySession\.owner\s*\(\s*[^,]+,\s*[^,]+,\s*([^,)]+)(?:,\s*([^)]+))?\)"
)
RESOLVE_OWNER_RE = re.compile(r"resolveOwner\s*\(\s*[^,]+,\s*[^,]+,\s*(true|false)\s*\)")

VILLAGE_RE = re.compile(r"\bvillageEntry\s*\(")
NOT_VILLAGE_RE = re.compile(r"!\s*[\w.]+\.villageEntry\s*\(|villageEntry\s*\(\s*\)\s*==\s*false")
ALIVE_RE = re.compile(r"\bisSessionAlive\s*\(|\bcombatPlayerHp\s*\(\s*\)\s*(?:>|>=|<=|<)")
COMBAT_ROOM_RE = re.compile(r"\bstageRoom\s*\(\s*\)\.combat\s*\(")
SHOP_METHODS = {"onPurchase": 0xC30D, "onExpandInventory": 0x6309}
MAIL_READ_ONLY_OPS = {0xF150, 0x9CCC}
MAIL_SEND_OP = 0x59D4
DEADLY_SKILL_OP = 0x4DF6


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


def strip_java_comments(source: str) -> str:
    def _repl(match: re.Match[str]) -> str:
        text = match.group(0)
        if text.startswith('"'):
            return text
        return "\n" * text.count("\n")

    return COMMENT_OR_STR_RE.sub(_repl, source)


def parse_int_token(token: str, constants: dict[str, int]) -> int | None:
    raw = token.strip()
    if raw in constants:
        return constants[raw]
    cleaned = raw.replace("_", "")
    if re.fullmatch(r"0[xX][0-9a-fA-F]+", cleaned):
        return int(cleaned, 16)
    if re.fullmatch(r"\d+", cleaned):
        return int(cleaned, 10)
    return None


def parse_java_constants(source: str) -> dict[str, int]:
    clean = strip_java_comments(source)
    constants: dict[str, int] = {}
    for decl in CONST_DECL_RE.finditer(clean):
        for name, raw_val in CONST_ITEM_RE.findall(decl.group(1)):
            val = parse_int_token(raw_val, {})
            if val is not None:
                constants[name] = val
    return constants


def extract_methods(source: str) -> dict[str, list[MethodDef]]:
    clean = strip_java_comments(source)
    methods: dict[str, list[MethodDef]] = {}
    for match in METHOD_HEAD_RE.finditer(clean):
        name = match.group(1)
        if name in {"if", "for", "while", "switch", "catch", "try", "synchronized"}:
            continue
        brace_pos = match.end() - 1
        end_pos = _find_matching_brace(clean, brace_pos)
        if end_pos < 0:
            continue
        start_line = clean.count("\n", 0, match.start()) + 1
        body = clean[brace_pos + 1 : end_pos]
        methods.setdefault(name, []).append(MethodDef(name, match.group(2), body, start_line))
    return methods


def _find_matching_brace(text: str, open_idx: int) -> int:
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
        if ch == "{":
            depth += 1
            continue
        if ch == "}":
            depth -= 1
            if depth == 0:
                return idx
    return -1


def combined_method_body(methods: dict[str, list[MethodDef]], name: str) -> str:
    return "\n".join(item.body for item in methods.get(name, []))


def parse_target_bindings(source: str, constants: dict[str, int]) -> list[dict[str, object]]:
    clean = strip_java_comments(source)
    bindings: list[dict[str, object]] = []
    for match in TARGET_BIND_RE.finditer(clean):
        args = [part.strip() for part in match.group(1).split(",") if part.strip()]
        if len(args) < 4:
            continue
        group = args[0].strip('"')
        scope = args[1]
        handler = args[2]
        for token in args[3:]:
            op = parse_int_token(token, constants)
            if op is not None:
                bindings.append({"group": group, "scope": scope, "handler": handler, "opcode": op})
    return bindings


def _evaluate_mail_op_flags(tx_body: str, constants: dict[str, int]) -> dict[str, set[int]]:
    flags: dict[str, set[int]] = {}
    for var_name, expr in BOOL_OP_FLAG_RE.findall(tx_body):
        ops: set[int] = set()
        for token in re.findall(r"\bop\s*==\s*([A-Za-z0-9_xX]+)", expr):
            val = parse_int_token(token, constants)
            if val is not None:
                ops.add(val)
        if ops:
            flags[var_name] = ops
    return flags


def _resolve_tx_town_guard(tx_body: str, opcode: int, constants: dict[str, int]) -> tuple[bool, str]:
    flags = _evaluate_mail_op_flags(tx_body, constants)
    owner_match = OWNER_CALL_RE.search(tx_body)
    if not owner_match:
        return False, "missing"
    town_expr = owner_match.group(1).strip()
    if town_expr == "true":
        return True, "true"
    if town_expr == "false":
        return False, "false"
    if town_expr.startswith("!") and town_expr[1:].strip() in flags:
        flag_name = town_expr[1:].strip()
        is_flagged = opcode in flags[flag_name]
        return (not is_flagged), ("false" if is_flagged else "true")
    if town_expr in flags:
        is_flagged = opcode in flags[town_expr]
        return is_flagged, ("true" if is_flagged else "false")
    return False, town_expr


def _check_mail_sync_route(mail_methods: dict[str, list[MethodDef]], opcode: int) -> tuple[bool, str, bool]:
    if opcode in MAIL_READ_ONLY_OPS:
        return True, "read_only", False
    if opcode == MAIL_SEND_OP:
        send_body = combined_method_body(mail_methods, "handleSend")
        match = RESOLVE_OWNER_RE.search(send_body)
        if match and match.group(1) == "true":
            return True, "true", False
        return False, "false", True
    return False, "unknown", True


def audit_economy_router(
    economy_path: Path, mail_sync_path: Path | None, bank_sync_path: Path | None
) -> list[RouteAudit]:
    source = economy_path.read_text(encoding="utf-8")
    constants = parse_java_constants(source)
    methods = extract_methods(source)
    tx_body = combined_method_body(methods, "transaction")
    mail_methods = extract_methods(mail_sync_path.read_text(encoding="utf-8")) if mail_sync_path and mail_sync_path.exists() else {}
    bank_body = combined_method_body(extract_methods(bank_sync_path.read_text(encoding="utf-8")), "handle") if bank_sync_path and bank_sync_path.exists() else ""
    claim_owned_body = combined_method_body(mail_methods, "claimOwned")
    claim_owned_bypass = bool(re.search(r"resolveOwner\s*\([^,]+,[^,]+,\s*false\s*\)", claim_owned_body))

    results: list[RouteAudit] = []
    for binding in parse_target_bindings(source, constants):
        op = int(binding["opcode"])
        handler = str(binding["handler"])
        group = str(binding["group"])
        results.append(
            _audit_economy_binding(op, handler, group, tx_body, constants, mail_methods, bank_body, claim_owned_bypass)
        )
    return results


def _audit_economy_binding(
    op: int, handler: str, group: str, tx_body: str, constants: dict[str, int],
    mail_methods: dict[str, list[MethodDef]], bank_body: str, claim_owned_bypass: bool,
) -> RouteAudit:
    if handler == "BankSync::handle":
        bank_ok = bool(re.search(r"EconomySession\.owner\s*\([^,]+,[^,]+,\s*true\s*\)", bank_body))
        return _build_route(
            "EconomyPacketRouter", op, handler, group, bank_ok, bank_ok, False,
            "true" if bank_ok else "false", [] if bank_ok else ["V5"], [] if bank_ok else ["BankSync missing town=true"],
        )
    if handler == "MailSync::handle":
        safe, town_param, vuln = _check_mail_sync_route(mail_methods, op)
        return _build_route(
            "EconomyPacketRouter", op, handler, group, safe, safe, False,
            town_param, ["V5"] if vuln else [], ["MailSync missing town=true"] if vuln else [],
        )
    town_ok, town_param = _resolve_tx_town_guard(tx_body, op, constants)
    reasons, violations = [], []
    if not town_ok:
        violations.extend(["V5", "V7"])
        reasons.append(f"EconomyPacketRouter.transaction passes town={town_param} via !mailOp")
        if op == 0x3096 and claim_owned_bypass:
            reasons.append("MailSync.claimOwned calls resolveOwner(..., false)")
    return _build_route(
        "EconomyPacketRouter", op, handler, group, town_ok, town_ok, False,
        town_param, violations, reasons,
    )


def _missing_town_alive(label: str, has_town: bool, has_alive: bool) -> tuple[list[str], list[str]]:
    violations, reasons = [], []
    if not has_town:
        violations.append("V6")
        reasons.append(f"{label} missing villageEntry() town guard")
    if not has_alive:
        violations.append("V7")
        reasons.append(f"{label} missing combatPlayerHp()/isSessionAlive() alive guard")
    return violations, reasons


def audit_phase8_router(phase8_path: Path, level_rewards_path: Path | None) -> list[RouteAudit]:
    source = phase8_path.read_text(encoding="utf-8")
    constants = parse_java_constants(source)
    methods = extract_methods(source)
    entry_body = combined_method_body(methods, "handle")
    entry_town = bool(VILLAGE_RE.search(entry_body))
    entry_alive = bool(ALIVE_RE.search(entry_body))
    level_methods = (
        extract_methods(level_rewards_path.read_text(encoding="utf-8"))
        if level_rewards_path and level_rewards_path.exists()
        else {}
    )
    results: list[RouteAudit] = []
    seen: set[int] = set()
    for op_token, target_call in SWITCH_ARROW_RE.findall(entry_body):
        op = parse_int_token(op_token, constants)
        if op is None or op in seen:
            continue
        seen.add(op)
        results.append(_audit_phase8_branch(op, target_call, methods, level_methods, entry_town, entry_alive))
    return results


def _audit_phase8_branch(
    op: int, target_call: str, methods: dict[str, list[MethodDef]],
    level_methods: dict[str, list[MethodDef]], entry_town: bool, entry_alive: bool,
) -> RouteAudit:
    body = (
        combined_method_body(level_methods, target_call.split(".")[-1])
        if "." in target_call
        else combined_method_body(methods, target_call)
    )
    has_town = entry_town or bool(VILLAGE_RE.search(body))
    has_not_village = bool(NOT_VILLAGE_RE.search(body))
    has_alive = entry_alive or bool(ALIVE_RE.search(body))

    if op == DEADLY_SKILL_OP or COMBAT_ROOM_RE.search(body):
        violations, reasons = [], []
        if not has_not_village:
            violations.append("V6")
            reasons.append("handleDeadlySkillMode missing !villageEntry() scene guard")
        if not has_alive:
            violations.append("V7")
            reasons.append("handleDeadlySkillMode missing combatPlayerHp() > 0 alive guard")
        return _build_route(
            "Phase8GameplayRouter", op, target_call, "phase8.combat",
            has_not_village, has_alive, has_not_village,
            "not_village" if has_not_village else "none", violations, reasons,
        )

    violations, reasons = _missing_town_alive(target_call, has_town, has_alive)
    return _build_route(
        "Phase8GameplayRouter", op, target_call, "phase8.gameplay",
        has_town, has_alive, has_not_village,
        "true" if has_town else "none", violations, reasons,
    )


def audit_phase9_router(phase9_path: Path) -> list[RouteAudit]:
    methods = extract_methods(phase9_path.read_text(encoding="utf-8"))
    entry_body = combined_method_body(methods, "handle")
    original_body = combined_method_body(methods, "original")
    has_town = bool(VILLAGE_RE.search(entry_body))
    has_alive = bool(ALIVE_RE.search(entry_body))
    violations, reasons = _missing_town_alive("Phase9GameplayRouter.handle", has_town, has_alive)

    results, seen = [], set()
    for raw_op in SWITCH_COLON_RE.findall(original_body):
        op = parse_int_token(raw_op, {})
        if op is None or op in seen:
            continue
        seen.add(op)
        results.append(_build_route(
            "Phase9GameplayRouter", op, "Phase9GameplayRouter::original", "phase9.endgame",
            has_town, has_alive, False, "true" if has_town else "none", list(violations), list(reasons),
        ))
    return results


def audit_feature_shop(shop_path: Path, feature_handler_path: Path | None) -> list[RouteAudit]:
    shop_methods = extract_methods(shop_path.read_text(encoding="utf-8"))
    results: list[RouteAudit] = []
    for method_name, opcode in _resolve_shop_opcodes(feature_handler_path).items():
        if method_name not in shop_methods:
            continue
        body = combined_method_body(shop_methods, method_name)
        has_town, has_alive = bool(VILLAGE_RE.search(body)), bool(ALIVE_RE.search(body))
        violations, reasons = _missing_town_alive(f"FeatureShopPurchases.{method_name}", has_town, has_alive)
        results.append(_build_route(
            "FeatureShopPurchases", opcode, f"FeatureShopPurchases::{method_name}", "feature.shop",
            has_town, has_alive, False, "true" if has_town else "none", violations, reasons,
        ))
    return results


def _resolve_shop_opcodes(feature_handler_path: Path | None) -> dict[str, int]:
    mapping = dict(SHOP_METHODS)
    if not feature_handler_path or not feature_handler_path.exists():
        return mapping
    source = strip_java_comments(feature_handler_path.read_text(encoding="utf-8"))
    constants = parse_java_constants(source)
    for match in re.finditer(r"\bcase\s+([A-Za-z0-9_xX]+)\s*:\s*purchases\.(\w+)\s*\(", source):
        op = parse_int_token(match.group(1), constants)
        method_name = match.group(2)
        if op is not None and method_name in SHOP_METHODS:
            mapping[method_name] = op
    return mapping


def _build_route(
    router: str, opcode: int, handler: str, group: str, has_town_guard: bool,
    has_alive_guard: bool, has_not_village_guard: bool, town_param: str,
    violations: list[str], reasons: list[str],
) -> RouteAudit:
    dedup = list(dict.fromkeys(violations))
    edges, paths = _compute_fsm_shortcuts(dedup)
    return RouteAudit(
        router=router, opcode=opcode, opcode_hex=f"0x{opcode:04X}", handler=handler, group=group,
        has_town_guard=has_town_guard, has_alive_guard=has_alive_guard,
        has_not_village_guard=has_not_village_guard, town_param=town_param,
        vulnerable=bool(dedup), violation_classes=dedup, reasons=reasons,
        shortcut_edges=edges, attack_paths=paths,
    )


def _compute_fsm_shortcuts(violations: list[str]) -> tuple[list[str], list[str]]:
    if not violations:
        return [], []
    graph: dict[str, list[str]] = {
        "LOGIN": ["CHAR_SELECT"],
        "CHAR_SELECT": ["IN_TOWN"],
        "IN_TOWN": ["IN_STAGE"],
        "IN_STAGE": ["DEAD"],
        "DEAD": [],
    }
    edges: list[str] = []
    targets: list[str] = []
    if "V5" in violations:
        graph["IN_STAGE"].append("MAIL")
        graph["DEAD"].append("MAIL")
        edges.extend(["IN_STAGE -> MAIL", "DEAD -> MAIL"])
        targets.append("MAIL")
    if "V6" in violations:
        graph["IN_STAGE"].append("SHOP")
        edges.append("IN_STAGE -> SHOP")
        targets.append("SHOP")
    if "V7" in violations:
        graph["DEAD"].append("DEAD_ACTION")
        edges.append("DEAD -> DEAD_ACTION")
        targets.append("DEAD_ACTION")

    paths = [path for target in targets if (path := shortest_fsm_path(graph, "IN_STAGE", target))]
    return edges, paths


def shortest_fsm_path(graph: dict[str, list[str]], start: str, goal: str) -> str | None:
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


def audit_repository(repo_root: Path) -> dict[str, object]:
    base = repo_root / "server-source/src/main/java/org/jfzr"
    economy_routes = audit_economy_router(
        base / "economy/EconomyPacketRouter.java",
        base / "economy/MailSync.java",
        base / "economy/BankSync.java",
    )
    phase8_routes = audit_phase8_router(
        base / "feature/Phase8GameplayRouter.java",
        base / "feature/LevelRewardActions.java",
    )
    phase9_routes = audit_phase9_router(base / "feature/Phase9GameplayRouter.java")
    shop_routes = audit_feature_shop(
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


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L106 FSM Graph Auditor for Phase8/9, Shop & Mail")
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--json", action="store_true", dest="as_json", help="Output JSON report")
    parser.add_argument("--strict", action="store_true", help="Exit 1 if bypass routes are detected")
    args = parser.parse_args(argv)
    report = audit_repository(args.repo_root)
    if args.as_json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        summary = report["summary"]
        print(f"Indexed={summary['total_indexed']} Vulnerable={summary['total_vulnerable']} Safe={summary['total_safe']}")
        for item in report["vulnerable_routes"]:
            print(
                f"  [{','.join(item['violation_classes'])}] {item['router']} {item['opcode_hex']} "
                f"({item['handler']}) paths={item['attack_paths']}"
            )
    if args.strict and report["summary"]["total_vulnerable"] > 0:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
