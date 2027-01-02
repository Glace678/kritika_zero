#!/usr/bin/env python3
# 【模块职责】只读静态审计 L106 切图纪元闸门生产接线状态与三方加载期白名单漂移。
# 【上游入口与下游输出】读取 OpcodeCatalog、SceneTransitionGate、RequestGroup 与生产 Java 源码，输出 JSON/DOT/Mermaid 报告。
# 【线程模型与不变量】纯只读静态分析，严禁修改任何服务端源码；仅依赖 Python 标准库，输出确定排序结果。
# 【安全修改指南】调整白名单解析或调用点扫描规则后，运行 python3 -m unittest discover -s tools/protocol_auditor -p 'test_l106_loading_gate_drift_audit.py' -v。

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re
import sys
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

OPCODE_CATALOG_REL = Path("org/jfzr/handler/OpcodeCatalog.java")
SCENE_TRANSITION_GATE_REL = Path("org/jfzr/gateway/SceneTransitionGate.java")
REQUEST_GROUP_REL = Path("org/jfzr/gateway/RequestGroup.java")

EPOCH_GATE_EXCLUDED_FILES: Set[str] = {"SceneTransitionGate.java", "SceneOwnership.java"}
EPOCH_HOOK_SYMBOLS: Tuple[str, ...] = (
    "beginTransition",
    "commitTransition",
    "validateInFlight",
    "verifyWithEpoch",
)

JAVA_NOISE_RE = re.compile(r'//[^\n]*|/\*[\s\S]*?\*/|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'')
INT_CONST_RE = re.compile(r"\bstatic\s+final\s+int\s+([A-Z0-9_]+)\s*=\s*(0[xX][0-9A-Fa-f]+|\d+)\s*;")
SWITCH_ARROW_TRUE_RE = re.compile(r"\bcase\s+([^:;-]+?)\s*->\s*true\s*;", re.S)
CLASSIC_CASE_RE = re.compile(r"\bcase\s+(0[xX][0-9A-Fa-f]+|\d+|[A-Z0-9_]+)\s*:")
EQ_OPCODE_RE = re.compile(r"\bopcode\s*==\s*(0[xX][0-9A-Fa-f]+|\d+|[A-Z0-9_]+)")
TOKEN_RE = re.compile(r"0[xX][0-9A-Fa-f]+|\d+|[A-Z][A-Z0-9_]*")
EPOCH_CALL_RE = re.compile(
    r"\b(beginTransition|commitTransition|validateInFlight|verifyWithEpoch)\s*\(",
)
METHOD_DECL_RE = re.compile(
    r"^\s*(?:(?:public|private|protected|static|final)\s+)+[\w.<>]+\s+"
    r"(?:beginTransition|commitTransition|validateInFlight|verifyWithEpoch)\s*\(",
)
COMPAT_NEW_RE = re.compile(r"\bnew\s+(?:RequestGroup\.)?Compatibility\s*\(")


@dataclass(frozen=True)
class OpcodeEntry:
    opcode: int
    hex: str
    symbol: str
    line: int


@dataclass(frozen=True)
class WhitelistSnapshot:
    name: str
    source: str
    method: str
    line: int
    entries: Tuple[OpcodeEntry, ...]

    def opcode_set(self) -> Set[int]:
        return {entry.opcode for entry in self.entries}

    def to_dict(self) -> Dict[str, object]:
        ops = sorted(self.opcode_set())
        return {
            "name": self.name,
            "source": self.source,
            "method": self.method,
            "line": self.line,
            "count": len(self.entries),
            "opcodes": ops,
            "opcodes_hex": [format_hex(op) for op in ops],
            "entries": [asdict(entry) for entry in self.entries],
        }


@dataclass(frozen=True)
class CodeReference:
    file: str
    line: int
    symbol: str
    snippet: str


def format_hex(opcode: int) -> str:
    return f"0x{opcode:04X}"


def strip_java_comments_and_strings(source: str) -> str:
    """保行号剥离 Java 注释与字面量，避免注释触发误报。"""
    return JAVA_NOISE_RE.sub(lambda m: re.sub(r"[^\n]", " ", m.group(0)), source)


def resolve_java_root(repo_path: Path) -> Path:
    """兼容仓库根目录、server-source 目录或 src/main/java 目录。"""
    base = repo_path.resolve()
    for candidate in (base / "src/main/java", base / "server-source/src/main/java", base):
        if (candidate / OPCODE_CATALOG_REL).is_file():
            return candidate
    raise FileNotFoundError(f"未能在 {base} 下定位到 {OPCODE_CATALOG_REL}")


def parse_int_literal(token: str) -> Optional[int]:
    if token.lower().startswith("0x"):
        return int(token, 16)
    if token.isdigit():
        return int(token, 10)
    return None


def parse_int_constants(cleaned_source: str) -> Dict[str, int]:
    constants: Dict[str, int] = {}
    for match in INT_CONST_RE.finditer(cleaned_source):
        value = parse_int_literal(match.group(2))
        if value is not None:
            constants[match.group(1)] = value
    return constants


def extract_method_body(cleaned_source: str, method_name: str) -> Tuple[int, str]:
    """按花括号配对提取目标方法体及其起始行号。"""
    match = re.search(rf"\b{re.escape(method_name)}\s*\([^)]*\)\s*\{{", cleaned_source)
    if not match:
        raise ValueError(f"未找到方法定义: {method_name}")
    start_line = cleaned_source.count("\n", 0, match.start()) + 1
    brace_start = match.end() - 1
    depth = 0
    for idx in range(brace_start, len(cleaned_source)):
        ch = cleaned_source[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
        if depth == 0:
            return start_line, cleaned_source[brace_start : idx + 1]
    raise ValueError(f"方法花括号未闭合: {method_name}")


def _extract_raw_tokens(method_body: str) -> List[Tuple[str, int]]:
    tokens: List[Tuple[str, int]] = []
    for match in SWITCH_ARROW_TRUE_RE.finditer(method_body):
        block_offset = match.start(1)
        for tok in TOKEN_RE.finditer(match.group(1)):
            rel_line = method_body.count("\n", 0, block_offset + tok.start())
            tokens.append((tok.group(0), rel_line))
    if tokens:
        return tokens
    for pattern in (CLASSIC_CASE_RE, EQ_OPCODE_RE):
        for match in pattern.finditer(method_body):
            tokens.append((match.group(1), method_body.count("\n", 0, match.start(1))))
    return tokens


def extract_whitelist_snapshot(
    java_root: Path,
    rel_path: Path,
    name: str,
    method_name: str,
    fallback_symbols: Optional[Dict[int, str]] = None,
) -> WhitelistSnapshot:
    cleaned = strip_java_comments_and_strings((java_root / rel_path).read_text(encoding="utf-8"))
    constants = parse_int_constants(cleaned)
    start_line, body = extract_method_body(cleaned, method_name)
    entries: Dict[int, OpcodeEntry] = {}
    for token, rel_line in _extract_raw_tokens(body):
        literal = parse_int_literal(token)
        if literal is not None:
            opcode = literal
            symbol = (fallback_symbols or {}).get(opcode, format_hex(opcode))
        elif token in constants:
            opcode, symbol = constants[token], token
        else:
            continue
        entries.setdefault(
            opcode, OpcodeEntry(opcode, format_hex(opcode), symbol, start_line + rel_line),
        )
    ordered = tuple(entries[op] for op in sorted(entries))
    return WhitelistSnapshot(name, rel_path.as_posix(), method_name, start_line, ordered)


def scan_epoch_gate_callers(java_root: Path) -> Tuple[List[CodeReference], List[CodeReference]]:
    """扫描生产业务调用点与 SceneOwnership 内部包装引用。"""
    business_callers: List[CodeReference] = []
    internal_wrappers: List[CodeReference] = []
    for java_file in sorted(java_root.rglob("*.java")):
        raw_text = java_file.read_text(encoding="utf-8")
        if not EPOCH_CALL_RE.search(raw_text):
            continue
        rel = java_file.relative_to(java_root).as_posix()
        refs = _scan_file_epoch_calls(
            rel, raw_text.splitlines(), strip_java_comments_and_strings(raw_text).splitlines(),
        )
        if java_file.name == "SceneOwnership.java":
            internal_wrappers.extend(refs)
        elif java_file.name not in EPOCH_GATE_EXCLUDED_FILES:
            business_callers.extend(refs)
    return business_callers, internal_wrappers


def _scan_file_epoch_calls(
    rel_path: str, raw_lines: Sequence[str], clean_lines: Sequence[str],
) -> List[CodeReference]:
    refs: List[CodeReference] = []
    for idx, clean_line in enumerate(clean_lines):
        if METHOD_DECL_RE.match(clean_line):
            continue
        for match in EPOCH_CALL_RE.finditer(clean_line):
            snippet = raw_lines[idx].strip() if idx < len(raw_lines) else clean_line.strip()
            refs.append(CodeReference(rel_path, idx + 1, match.group(1), snippet))
    return refs


def scan_request_group_compat_instantiations(java_root: Path) -> List[CodeReference]:
    """扫描生产代码中 RequestGroup.Compatibility 的实例化点。"""
    refs: List[CodeReference] = []
    for java_file in sorted(java_root.rglob("*.java")):
        if java_file.name == "RequestGroup.java":
            continue
        raw_text = java_file.read_text(encoding="utf-8")
        if "RequestGroup" not in raw_text or not COMPAT_NEW_RE.search(raw_text):
            continue
        raw_lines = raw_text.splitlines()
        clean_lines = strip_java_comments_and_strings(raw_text).splitlines()
        rel = java_file.relative_to(java_root).as_posix()
        for idx, clean_line in enumerate(clean_lines):
            if COMPAT_NEW_RE.search(clean_line):
                refs.append(
                    CodeReference(rel, idx + 1, "RequestGroup.Compatibility", raw_lines[idx].strip()),
                )
    return refs


def _build_symbol_lookup(
    snapshots: Sequence[WhitelistSnapshot], catalog_constants: Dict[str, int],
) -> Dict[int, str]:
    lookup: Dict[int, str] = {}
    for name, value in catalog_constants.items():
        lookup.setdefault(value, name)
    for snap in snapshots:
        for entry in snap.entries:
            if not entry.symbol.startswith("0x"):
                lookup.setdefault(entry.opcode, entry.symbol)
    return lookup


def _format_opcode_items(opcodes: Iterable[int], symbols: Dict[int, str]) -> List[Dict[str, object]]:
    return [
        {"opcode": op, "hex": format_hex(op), "symbol": symbols.get(op, format_hex(op))}
        for op in sorted(set(opcodes))
    ]


def _build_extra_opcodes_detail(
    extra_opcodes: Sequence[int],
    gate_snap: WhitelistSnapshot,
    compat_snap: WhitelistSnapshot,
    symbols: Dict[int, str],
) -> List[Dict[str, object]]:
    gate_by_op = {e.opcode: e for e in gate_snap.entries}
    compat_by_op = {e.opcode: e for e in compat_snap.entries}
    details: List[Dict[str, object]] = []
    for op in extra_opcodes:
        sources: List[str] = []
        locations: List[str] = []
        if op in gate_by_op:
            sources.append(gate_snap.name)
            locations.append(f"{gate_snap.source}:L{gate_by_op[op].line}")
        if op in compat_by_op:
            sources.append(compat_snap.name)
            locations.append(f"{compat_snap.source}:L{compat_by_op[op].line}")
        details.append(
            {
                "opcode": op,
                "hex": format_hex(op),
                "symbol": symbols.get(op, format_hex(op)),
                "sources": sources,
                "locations": locations,
            },
        )
    return details


def _collect_missing_hooks(caller_counts: Dict[str, int]) -> List[str]:
    missing = [hook for hook in ("beginTransition", "commitTransition") if caller_counts[hook] == 0]
    if caller_counts["validateInFlight"] == 0 and caller_counts["verifyWithEpoch"] == 0:
        missing.append("validateInFlight|verifyWithEpoch")
    return missing


def _build_alerts(
    extra_opcodes: Sequence[int],
    missing_from_secondary: Sequence[int],
    three_way_drift: Sequence[int],
    caller_counts: Dict[str, int],
    symbols: Dict[int, str],
) -> Tuple[List[Dict[str, object]], List[str]]:
    alerts: List[Dict[str, object]] = []
    if three_way_drift:
        sample = extra_opcodes[0] if extra_opcodes else three_way_drift[0]
        label = f"{symbols.get(sample, format_hex(sample))}({format_hex(sample)})"
        alerts.append(
            {
                "code": "LOADING_WHITELIST_DRIFT",
                "severity": "HIGH",
                "message": (
                    f"三方加载期白名单存在 {len(three_way_drift)} 个漂移 Opcode"
                    f"（相对 OpcodeCatalog 额外放行 {len(extra_opcodes)} 个，缺失 {len(missing_from_secondary)} 个）"
                ),
                "shortest_drift_path": ["CONNECTED", "AUTHED", "LOBBY", "STAGE_LOADING", f"LOADING_DRIFT:{label}"],
            },
        )
    missing_hooks = _collect_missing_hooks(caller_counts)
    if sum(caller_counts.values()) == 0:
        alerts.append(
            {
                "code": "EPOCH_GATE_DISCONNECTED",
                "severity": "HIGH",
                "message": "SceneTransitionGate 与 SceneOwnership.verifyWithEpoch 在生产业务代码中为 0 调用点",
                "shortest_drift_path": ["CONNECTED", "AUTHED", "LOBBY", "STAGE_LOADING", "IN_STAGE(UNVERIFIED_EPOCH)"],
            },
        )
    elif missing_hooks:
        alerts.append(
            {
                "code": "EPOCH_LIFECYCLE_INCOMPLETE",
                "severity": "HIGH",
                "message": f"切图纪元生命周期接线不完整，缺失钩子: {', '.join(missing_hooks)}",
                "shortest_drift_path": ["STAGE_LOADING", f"MISSING_HOOK:{missing_hooks[0]}"],
            },
        )
    return alerts, missing_hooks


def _build_fsm_drift_edges(
    extra_details: Sequence[Dict[str, object]], missing_hooks: Sequence[str],
) -> List[Dict[str, object]]:
    edges: List[Dict[str, object]] = [
        {
            "from_state": "STAGE_LOADING",
            "to_state": "LOADING_DRIFT_BYPASS",
            "kind": "whitelist_drift",
            "opcode": item["opcode"],
            "opcode_hex": item["hex"],
            "symbol": item["symbol"],
            "sources": item["sources"],
            "label": f"{item['symbol']} ({item['hex']})",
        }
        for item in extra_details
    ]
    for hook in missing_hooks:
        edges.append(
            {
                "from_state": "STAGE_LOADING",
                "to_state": "IN_STAGE_UNVERIFIED_EPOCH",
                "kind": "missing_epoch_hook",
                "opcode": None,
                "opcode_hex": None,
                "symbol": hook,
                "sources": ["SceneTransitionGate"],
                "label": f"MISSING {hook}",
            },
        )
    return edges


def render_dot(report: Dict[str, object]) -> str:
    """将 STAGE_LOADING 漂移边渲染为可并入 L106 有向图的 Graphviz DOT 片段。"""
    lines = [
        "digraph L106LoadingGateDrift {",
        "  rankdir=LR;",
        '  STAGE_LOADING [shape=box, style=filled, fillcolor="#FFF3CD"];',
    ]
    edges: Sequence[Dict[str, object]] = report["fsm_drift_edges"]  # type: ignore[assignment]
    if not edges:
        lines.append('  STAGE_LOADING -> IN_STAGE [label="EPOCH_VERIFIED", color="#198754"];')
    for edge in edges:
        label = str(edge["label"]).replace('"', '\\"')
        style = "dashed" if edge["kind"] == "missing_epoch_hook" else "bold"
        lines.append(
            f'  STAGE_LOADING -> {edge["to_state"]} [label="{label}", color="#DC3545", style={style}];',
        )
    lines.append("}")
    return "\n".join(lines) + "\n"


def render_mermaid(report: Dict[str, object]) -> str:
    """将 STAGE_LOADING 漂移边渲染为 Mermaid flowchart 片段。"""
    lines = ["flowchart LR"]
    edges: Sequence[Dict[str, object]] = report["fsm_drift_edges"]  # type: ignore[assignment]
    if not edges:
        lines.append('  STAGE_LOADING -->|"EPOCH_VERIFIED"| IN_STAGE')
    for edge in edges:
        label = str(edge["label"]).replace('"', "'")
        arrow = "-.->" if edge["kind"] == "missing_epoch_hook" else "-->"
        lines.append(f'  STAGE_LOADING {arrow}|"{label}"| {edge["to_state"]}')
    return "\n".join(lines) + "\n"


def _load_three_whitelists(
    java_root: Path,
) -> Tuple[WhitelistSnapshot, WhitelistSnapshot, WhitelistSnapshot, Dict[int, str]]:
    catalog_clean = strip_java_comments_and_strings(
        (java_root / OPCODE_CATALOG_REL).read_text(encoding="utf-8"),
    )
    catalog_snap = extract_whitelist_snapshot(
        java_root, OPCODE_CATALOG_REL, "OpcodeCatalog", "isAllowedDuringLoading",
    )
    gate_snap = extract_whitelist_snapshot(
        java_root, SCENE_TRANSITION_GATE_REL, "SceneTransitionGate", "isLoadingAllowedOpcode",
    )
    symbols = _build_symbol_lookup((catalog_snap, gate_snap), parse_int_constants(catalog_clean))
    compat_snap = extract_whitelist_snapshot(
        java_root, REQUEST_GROUP_REL, "RequestGroup.Compatibility", "isAllowedDuringLoading", symbols,
    )
    return catalog_snap, gate_snap, compat_snap, symbols


def _count_caller_symbols(callers: Sequence[CodeReference]) -> Dict[str, int]:
    counts = {sym: 0 for sym in EPOCH_HOOK_SYMBOLS}
    for ref in callers:
        counts[ref.symbol] = counts.get(ref.symbol, 0) + 1
    return counts


def _build_symmetric_diff(
    cat_ops: Set[int], gate_ops: Set[int], compat_ops: Set[int], symbols: Dict[int, str],
) -> Tuple[List[int], Dict[str, object]]:
    three_way = sorted((cat_ops | gate_ops | compat_ops) - (cat_ops & gate_ops & compat_ops))
    diff_map: Dict[str, object] = {
        "catalog_vs_scene_transition_gate": _format_opcode_items(cat_ops ^ gate_ops, symbols),
        "catalog_vs_request_group": _format_opcode_items(cat_ops ^ compat_ops, symbols),
        "scene_transition_gate_vs_request_group": _format_opcode_items(gate_ops ^ compat_ops, symbols),
        "all_three_union_minus_intersection": three_way,
    }
    return three_way, diff_map


def run_audit(repo_path: Path) -> Dict[str, object]:
    """执行只读 L106 切图纪元闸门与三方加载期白名单漂移审计。"""
    java_root = resolve_java_root(repo_path)
    catalog_snap, gate_snap, compat_snap, symbols = _load_three_whitelists(java_root)
    cat_ops, gate_ops, compat_ops = (
        catalog_snap.opcode_set(), gate_snap.opcode_set(), compat_snap.opcode_set(),
    )
    extra_opcodes = sorted((gate_ops | compat_ops) - cat_ops)
    missing_secondary = sorted(cat_ops - (gate_ops & compat_ops))
    three_way_drift, sym_diff = _build_symmetric_diff(cat_ops, gate_ops, compat_ops, symbols)

    business_callers, internal_wrappers = scan_epoch_gate_callers(java_root)
    compat_instantiations = scan_request_group_compat_instantiations(java_root)
    caller_counts = _count_caller_symbols(business_callers)
    extra_details = _build_extra_opcodes_detail(extra_opcodes, gate_snap, compat_snap, symbols)
    alerts, missing_hooks = _build_alerts(
        extra_opcodes, missing_secondary, three_way_drift, caller_counts, symbols,
    )
    report: Dict[str, object] = {
        "java_root": str(java_root),
        "opcode_catalog_loading_allowed_count": len(cat_ops),
        "scene_transition_gate_loading_allowed_count": len(gate_ops),
        "request_group_loading_allowed_count": len(compat_ops),
        "extra_opcodes": extra_opcodes,
        "extra_opcodes_hex": [format_hex(op) for op in extra_opcodes],
        "extra_opcodes_detail": extra_details,
        "missing_from_secondary_opcodes": missing_secondary,
        "symmetric_difference": sym_diff,
        "whitelists": {
            "opcode_catalog": catalog_snap.to_dict(),
            "scene_transition_gate": gate_snap.to_dict(),
            "request_group_compatibility": compat_snap.to_dict(),
        },
        "production_business_callers": [asdict(ref) for ref in business_callers],
        "caller_symbol_counts": caller_counts,
        "missing_lifecycle_hooks": missing_hooks,
        "internal_wrapper_references": [asdict(ref) for ref in internal_wrappers],
        "request_group_compatibility_instantiations": [asdict(ref) for ref in compat_instantiations],
        "alert_count": len(alerts),
        "alerts": alerts,
        "fsm_drift_edges": _build_fsm_drift_edges(extra_details, missing_hooks),
    }
    report["graph_fragments"] = {"dot": render_dot(report), "mermaid": render_mermaid(report)}
    return report


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="L106 切图纪元闸门与三方 LoadingGate 白名单漂移只读静态审计器",
    )
    parser.add_argument("--repo", type=Path, default=Path("server-source"), help="仓库根目录或 server-source 路径")
    parser.add_argument("--format", choices=("json", "dot", "mermaid"), default="json", help="输出格式")
    parser.add_argument("--fail-on-drift", action="store_true", help="存在告警时返回非零退出码")
    args = parser.parse_args(argv)
    report = run_audit(args.repo)
    if args.format == "dot":
        sys.stdout.write(str(report["graph_fragments"]["dot"]))  # type: ignore[index]
    elif args.format == "mermaid":
        sys.stdout.write(str(report["graph_fragments"]["mermaid"]))  # type: ignore[index]
    else:
        sys.stdout.write(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    if args.fail_on_drift and int(report["alert_count"]) > 0:  # type: ignore[arg-type]
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
