# 【模块职责】静态审计协议状态机进图锁黑洞（V8）与城镇态 0x3BBF 清图回包（V3）。
# 【上游入口与下游输出】只读扫描 server-source Java 源码，输出结构化审计报告及 DOT/Mermaid 图谱。
# 【线程模型与不变量】纯只读静态分析，不持有共享写锁，零改动源码；修复对应路径后告警自动消除。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改解析规则后须运行 tools/protocol_auditor/test_l106_fsm_graph_audit_pr1450.py。
from __future__ import annotations

import argparse
from collections import deque
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re

LOCK_FIELD = "ENTRY_IN_PROGRESS"
CLEAR_ACK_RE = re.compile(r"sendPacket\s*\([^;]*\b(?:F_STAGE_CLEAR|0x2245|8773)\b", re.DOTALL)
SEND_CALL_RE = re.compile(r"\b(?:sendPacket|sendRaw|publishFirstClaim)\s*\(")
METHOD_HEAD_RE = re.compile(
    r"(?:^|\n)[ \t]*(?:(?:public|private|protected|static|final|synchronized)\s+)+"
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
class FsmEdge:
    src: str
    dst: str
    label: str
    opcode: str
    severity: str
    finding_id: str = ""


def strip_comments(source: str) -> str:
    """移除 Java 单行与多行注释，同时保留换行以维持精确行号。"""
    pattern = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/')

    def replace(match: re.Match[str]) -> str:
        text = match.group(0)
        if text.startswith("//"):
            return " " * len(text)
        if text.startswith("/*"):
            return re.sub(r"[^\n]", " ", text)
        return text

    return pattern.sub(replace, source)


def match_delim_end(text: str, open_pos: int, open_ch: str, close_ch: str) -> int:
    depth = 0
    for idx in range(open_pos, len(text)):
        depth += int(text[idx] == open_ch) - int(text[idx] == close_ch)
        if depth == 0:
            return idx
    return len(text) - 1


def line_number(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def extract_methods(clean_source: str, rel_file: str) -> list[MethodBlock]:
    blocks: list[MethodBlock] = []
    for match in METHOD_HEAD_RE.finditer(clean_source):
        open_pos = match.end() - 1
        close_pos = match_delim_end(clean_source, open_pos, "{", "}")
        blocks.append(
            MethodBlock(
                name=match.group("name"),
                file=rel_file,
                start_line=line_number(clean_source, match.start("name")),
                end_line=line_number(clean_source, close_pos),
                body=clean_source[open_pos + 1 : close_pos],
                body_start=open_pos + 1,
            )
        )
    return blocks


def enclosing_method(blocks: list[MethodBlock], offset: int) -> MethodBlock | None:
    best: MethodBlock | None = None
    for block in blocks:
        if block.body_start <= offset <= block.body_start + len(block.body):
            if best is None or len(block.body) < len(best.body):
                best = block
    return best


def is_rollback_only_remove(block: MethodBlock | None, rel_offset: int) -> bool:
    """区分 onStageEnterMid 的 finally (!entered) 异常回滚释放与跨路径释放。"""
    if block is None:
        return False
    prefix = block.body[:rel_offset]
    finally_idx = prefix.rfind("finally")
    if finally_idx < 0:
        return False
    return bool(re.search(r"if\s*\(\s*!\s*entered\b|if\s*\(\s*authorized\s*==\s*null", prefix[finally_idx:]))


def scan_lock_sites(java_files: dict[str, str]) -> tuple[list[LockSite], set[str]]:
    sites: list[LockSite] = []
    helper_methods: set[str] = set()
    add_re = re.compile(rf"\b{LOCK_FIELD}\s*\.\s*add\s*\(")
    rem_re = re.compile(rf"\b{LOCK_FIELD}\s*\.\s*remove\s*\(")
    for rel_path, clean in sorted(java_files.items()):
        blocks = extract_methods(clean, rel_path)
        for match in add_re.finditer(clean):
            method = enclosing_method(blocks, match.start())
            name = method.name if method else "<top>"
            sites.append(LockSite(rel_path, name, line_number(clean, match.start()), "add", "acquire"))
        for match in rem_re.finditer(clean):
            method = enclosing_method(blocks, match.start())
            name = method.name if method else "<top>"
            rollback = is_rollback_only_remove(method, match.start() - method.body_start) if method else False
            kind = "rollback_only" if rollback else "cross_path_release"
            sites.append(LockSite(rel_path, name, line_number(clean, match.start()), "remove", kind))
            if not rollback and method is not None:
                helper_methods.add(method.name)
    return sites, helper_methods


def scan_release_callers(java_files: dict[str, str], helper_methods: set[str]) -> list[LockSite]:
    if not helper_methods:
        return []
    names = "|".join(re.escape(name) for name in sorted(helper_methods))
    call_re = re.compile(rf"\b(?:[A-Za-z_]\w*\.)?(?:{names})\s*\(")
    callers: list[LockSite] = []
    for rel_path, clean in sorted(java_files.items()):
        blocks = extract_methods(clean, rel_path)
        for match in call_re.finditer(clean):
            method = enclosing_method(blocks, match.start())
            if method is None or method.name in helper_methods:
                continue
            callers.append(
                LockSite(
                    rel_path,
                    method.name,
                    line_number(clean, match.start()),
                    "helper_release",
                    "cross_path_release",
                )
            )
    return callers


def method_releases_lock(clean_source: str, method_name: str, helper_methods: set[str], rel_file: str) -> bool:
    methods = [m for m in extract_methods(clean_source, rel_file) if m.name == method_name]
    names = "|".join(re.escape(name) for name in sorted(helper_methods))
    direct_re = re.compile(rf"\b{LOCK_FIELD}\s*\.\s*remove\s*\(")
    helper_re = re.compile(rf"\b(?:[A-Za-z_]\w*\.)?(?:{names})\s*\(") if names else None
    for block in methods:
        if direct_re.search(block.body) or (helper_re is not None and helper_re.search(block.body)):
            return True
    return False


def find_file_by_name(java_files: dict[str, str], filename: str) -> tuple[str, str]:
    for rel_path, content in sorted(java_files.items()):
        if Path(rel_path).name == filename:
            return rel_path, content
    return "", ""


def audit_loading_out_edges(
    java_files: dict[str, str], helper_methods: set[str]
) -> tuple[list[dict[str, object]], list[dict[str, object]]]:
    load_path, load_src = find_file_by_name(java_files, "StageLoadRouter.java")
    life_path, life_src = find_file_by_name(java_files, "StageLifecycleRouter.java")
    gw_path, gw_src = find_file_by_name(java_files, "SessionGatewayRouter.java")
    role_path, role_src = find_file_by_name(java_files, "RoleSelection.java")
    gate_path, gate_src = find_file_by_name(java_files, "LoadingGate.java")

    load_ok = (
        method_releases_lock(load_src, "onStageLoadRequest", helper_methods, load_path)
        and method_releases_lock(load_src, "onStageLoaded", helper_methods, load_path)
    )
    return_ok = method_releases_lock(life_src, "onReturnVillage", helper_methods, life_path)
    unbind_ok = (
        method_releases_lock(gw_src, "unbindActiveCharacter", helper_methods, gw_path)
        or method_releases_lock(gw_src, "detachCharacterRuntime", helper_methods, gw_path)
        or method_releases_lock(role_src, "onSelectPlayer", helper_methods, role_path)
    )
    timeout_ok = (
        method_releases_lock(gate_src, "isOpen", helper_methods, gate_path)
        or method_releases_lock(gate_src, "discard", helper_methods, gate_path)
    )
    edges = [
        {"edge": "STAGE_LOADING -> DUNGEON_COMBAT", "opcode": "0xFE97/0x9033", "clears_lock": load_ok},
        {"edge": "STAGE_LOADING -> TOWN", "opcode": "0x943F", "clears_lock": return_ok},
        {"edge": "STAGE_LOADING -> LOBBY", "opcode": "0x8CAF/unbindActiveCharacter", "clears_lock": unbind_ok},
        {"edge": "STAGE_LOADING -> TIMEOUT_STALE", "opcode": "LoadingGate.timeout", "clears_lock": timeout_ok},
    ]
    findings: list[dict[str, object]] = []
    if not unbind_ok:
        findings.append({
            "id": "V8",
            "severity": "BLACKHOLE",
            "title": "unbindActiveCharacter 未清理 ENTRY_IN_PROGRESS 导致切角后永久锁死",
            "edge": "STAGE_LOADING -> LOBBY -> BLACKHOLE",
            "opcode": "0xD20F -> 0x8CAF(unbindActiveCharacter) -> 0xD20F",
            "evidence": [gw_path or "SessionGatewayRouter.java", role_path or "RoleSelection.java"],
        })
    if not timeout_ok:
        findings.append({
            "id": "V8_TIMEOUT",
            "severity": "BLACKHOLE",
            "title": "LoadingGate 超时自动关闭窗口未清理 ENTRY_IN_PROGRESS",
            "edge": "STAGE_LOADING -> BLACKHOLE",
            "opcode": "0xD20F -> LoadingGate.isOpen(timeout) -> 0xD20F",
            "evidence": [gate_path or "LoadingGate.java", life_path or "StageLifecycleRouter.java"],
        })
    return edges, findings


def skip_whitespace(text: str, pos: int) -> int:
    while pos < len(text) and text[pos].isspace():
        pos += 1
    return pos


def extract_else_body(body: str, pos: int) -> str:
    pos = skip_whitespace(body, pos)
    if not body.startswith("else", pos):
        return ""
    pos = skip_whitespace(body, pos + 4)
    if pos < len(body) and body[pos] == "{":
        return body[pos + 1 : match_delim_end(body, pos, "{", "}")]
    return ""


def parse_if_blocks(body: str) -> list[tuple[str, int, int, str, str]]:
    """提取方法体中所有 if (cond) { then_body } [else { else_body }] 区间。"""
    results: list[tuple[str, int, int, str, str]] = []
    for match in re.finditer(r"\bif\s*\(", body):
        cond_start = match.end()
        cond_end = match_delim_end(body, cond_start - 1, "(", ")")
        brace_pos = skip_whitespace(body, cond_end + 1)
        if brace_pos >= len(body) or body[brace_pos] != "{":
            continue
        then_end = match_delim_end(body, brace_pos, "{", "}")
        else_body = extract_else_body(body, then_end + 1)
        then_body = body[brace_pos + 1 : then_end]
        results.append((body[cond_start:cond_end], brace_pos + 1, then_end, then_body, else_body))
    return results


def blocks_town_before_send(body: str, send_pos: int, scene_checks_village: bool) -> bool:
    """判断 villageEntry() == true 路径是否在到达 send_pos 前被 return 阻断或隔离。"""
    neg_village = re.compile(r"!\s*[\w.]*villageEntry\s*\(\s*\)")
    pos_village = re.compile(r"(?<![!\w])[\w.]*villageEntry\s*\(\s*\)")
    neg_scene = re.compile(r"!\s*scene\s*\(")
    ret_re = re.compile(r"\breturn\b")
    for cond, then_start, then_end, then_body, else_body in parse_if_blocks(body):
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


def audit_town_clear_and_controls(
    java_files: dict[str, str],
) -> tuple[list[dict[str, object]], list[dict[str, object]]]:
    findings: list[dict[str, object]] = []
    controls: list[dict[str, object]] = []
    clear_path, clear_src = find_file_by_name(java_files, "StageClearRewards.java")
    clear_methods = [m for m in extract_methods(clear_src, clear_path) if m.name == "handle"]
    if clear_methods:
        handle = clear_methods[0]
        send_match = CLEAR_ACK_RE.search(handle.body)
        if send_match is not None and not blocks_town_before_send(handle.body, send_match.start(), False):
            ack_line = line_number(clear_src, handle.body_start + send_match.start())
            findings.append({
                "id": "V3",
                "severity": "ILLEGAL",
                "title": "StageClearRewards.handle 在城镇态跳过 DB 写入但仍回发 0x2245 ACK",
                "edge": "TOWN -> SETTLING (ILLEGAL: 0x3BBF echoes 0x2245 ACK)",
                "opcode": "0x3BBF -> 0x2245",
                "evidence": [f"{clear_path}:L{ack_line}"],
            })
    sync_path, sync_src = find_file_by_name(java_files, "StageSettlementSync.java")
    sync_methods = {m.name: m for m in extract_methods(sync_src, sync_path)}
    scene_block, claim_block = sync_methods.get("scene"), sync_methods.get("claim")
    scene_guards = bool(scene_block and re.search(r"!\s*[\w.]*villageEntry\s*\(\s*\)", scene_block.body))
    if claim_block is not None:
        send_match = SEND_CALL_RE.search(claim_block.body)
        send_pos = send_match.start() if send_match else len(claim_block.body)
        claim_safe = blocks_town_before_send(claim_block.body, send_pos, scene_guards)
        controls.append({
            "id": "CTRL_0x1B1D",
            "handler": "StageSettlementSync.claim",
            "opcode": "0x1B1D",
            "status": "SAFE" if claim_safe else "VIOLATION",
            "evidence": f"{sync_path}:L{claim_block.start_line}",
        })
        if not claim_safe:
            findings.append({
                "id": "CTRL_0x1B1D_REGRESSION",
                "severity": "ILLEGAL",
                "title": "StageSettlementSync.claim 缺少城镇态 !villageEntry() 阻断",
                "edge": "TOWN -> SETTLING (ILLEGAL: 0x1B1D missing !villageEntry guard)",
                "opcode": "0x1B1D",
                "evidence": [f"{sync_path}:L{claim_block.start_line}"],
            })
    return findings, controls


def build_fsm_edges(findings: list[dict[str, object]]) -> list[FsmEdge]:
    finding_ids = {str(item["id"]) for item in findings}
    edges = [
        FsmEdge("LOBBY", "TOWN", "0x8CAF SelectPlayer -> village", "0x8CAF", "NORMAL"),
        FsmEdge("TOWN", "STAGE_LOADING", "0xD20F onStageEnterMid / ENTRY_IN_PROGRESS.add", "0xD20F", "NORMAL"),
        FsmEdge(
            "STAGE_LOADING", "DUNGEON_COMBAT", "0xFE97/0x9033 clearEntryInProgress", "0xFE97/0x9033", "NORMAL"
        ),
        FsmEdge("STAGE_LOADING", "TOWN", "0x943F onReturnVillage / clearEntryInProgress", "0x943F", "NORMAL"),
        FsmEdge("DUNGEON_COMBAT", "SETTLING", "0x3BBF StageClear / 0x1B1D StageReward", "0x3BBF/0x1B1D", "NORMAL"),
        FsmEdge("SETTLING", "TOWN", "0x943F ReturnVillage", "0x943F", "NORMAL"),
        FsmEdge("TOWN", "LOBBY", "0x8CAF unbindActiveCharacter", "0x8CAF", "NORMAL"),
    ]
    if "V3" in finding_ids:
        edges.append(FsmEdge("TOWN", "SETTLING", "ILLEGAL: 0x3BBF echoes 0x2245 ACK", "0x3BBF", "ILLEGAL", "V3"))
    if "V8" in finding_ids:
        edges.append(FsmEdge(
            "STAGE_LOADING", "LOBBY", "BLACKHOLE: 0x8CAF unbindActiveCharacter leaks ENTRY_IN_PROGRESS",
            "0x8CAF", "BLACKHOLE", "V8",
        ))
        edges.append(FsmEdge(
            "LOBBY", "BLACKHOLE", "BLACKHOLE: 0xD20F rejected (stage entry already in progress)",
            "0xD20F", "BLACKHOLE", "V8",
        ))
    else:
        edges.append(FsmEdge(
            "STAGE_LOADING", "LOBBY", "0x8CAF unbindActiveCharacter / clearEntryInProgress", "0x8CAF", "NORMAL"
        ))
    if "V8_TIMEOUT" in finding_ids:
        edges.append(FsmEdge(
            "STAGE_LOADING", "BLACKHOLE", "BLACKHOLE: LoadingGate timeout leaks ENTRY_IN_PROGRESS",
            "LoadingGate.timeout", "BLACKHOLE", "V8_TIMEOUT",
        ))
    return edges


def bfs_normal_path(adjacency: dict[str, list[FsmEdge]], start: str, goal: str) -> list[FsmEdge] | None:
    if start == goal:
        return []
    queue: deque[tuple[str, list[FsmEdge]]] = deque([(start, [])])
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


def shortest_trigger_path(edges: list[FsmEdge], start: str, target_finding: str) -> list[dict[str, str]]:
    """使用 BFS 计算从初始态触发指定异常边的最短跃迁链。"""
    normal_adj: dict[str, list[FsmEdge]] = {}
    target_edges: list[FsmEdge] = []
    for edge in edges:
        if edge.finding_id == target_finding:
            target_edges.append(edge)
        elif edge.severity == "NORMAL":
            normal_adj.setdefault(edge.src, []).append(edge)
    if not target_edges:
        return []
    prefix = bfs_normal_path(normal_adj, start, target_edges[0].src)
    if prefix is None:
        return []
    chain = list(prefix) + list(target_edges)
    return [
        {"src": e.src, "dst": e.dst, "opcode": e.opcode, "label": e.label, "severity": e.severity}
        for e in chain
    ]


def render_dot(edges: list[FsmEdge], shortest_paths: dict[str, list[dict[str, str]]]) -> str:
    lines = [
        "digraph L106_FSM_Audit {",
        "  rankdir=LR;",
        '  node [shape=box, style="rounded,filled", fillcolor="#F5F7FA", color="#455A64"];',
    ]
    if any(edge.dst == "BLACKHOLE" for edge in edges):
        lines.append(
            '  BLACKHOLE [shape=doubleoctagon, fillcolor="#FFEBEE", color="#D32F2F", fontcolor="#B71C1C"];'
        )
    for edge in edges:
        escaped = edge.label.replace('"', '\\"')
        if edge.severity != "NORMAL":
            attrs = f'label="{escaped}", color="#D32F2F", fontcolor="#B71C1C", penwidth=2.5, style=bold'
        else:
            attrs = f'label="{escaped}", color="#546E7A", fontcolor="#37474F"'
        lines.append(f"  {edge.src} -> {edge.dst} [{attrs}];")
    for fid, chain in sorted(shortest_paths.items()):
        summary = " -> ".join([chain[0]["src"]] + [step["dst"] for step in chain]) if chain else ""
        lines.append(f"  // SHORTEST_PATH[{fid}]: {summary}")
    lines.append("}")
    return "\n".join(lines) + "\n"


def render_mermaid(edges: list[FsmEdge], shortest_paths: dict[str, list[dict[str, str]]]) -> str:
    lines = ["flowchart LR"]
    red_indices: list[int] = []
    for idx, edge in enumerate(edges):
        clean_label = edge.label.replace('"', "'")
        lines.append(f'  {edge.src} -->|"{clean_label}"| {edge.dst}')
        if edge.severity != "NORMAL":
            red_indices.append(idx)
    if any(edge.dst == "BLACKHOLE" for edge in edges):
        lines.append("  classDef blackhole fill:#FFEBEE,stroke:#D32F2F,stroke-width:2px,color:#B71C1C;")
        lines.append("  class BLACKHOLE blackhole;")
    for idx in red_indices:
        lines.append(f"  linkStyle {idx} stroke:#D32F2F,stroke-width:3px,color:#B71C1C;")
    for fid, chain in sorted(shortest_paths.items()):
        summary = " -> ".join([chain[0]["src"]] + [step["dst"] for step in chain]) if chain else ""
        lines.append(f"  %% SHORTEST_PATH[{fid}]: {summary}")
    return "\n".join(lines) + "\n"


def load_java_sources(java_root: Path) -> dict[str, str]:
    sources: dict[str, str] = {}
    for path in sorted(java_root.rglob("*.java")):
        sources[path.relative_to(java_root).as_posix()] = strip_comments(path.read_text(encoding="utf-8"))
    return sources


def audit_repository(java_root: Path) -> dict[str, object]:
    java_files = load_java_sources(java_root)
    direct_sites, helper_methods = scan_lock_sites(java_files)
    caller_sites = scan_release_callers(java_files, helper_methods)
    out_edges, v8_findings = audit_loading_out_edges(java_files, helper_methods)
    v3_findings, controls = audit_town_clear_and_controls(java_files)
    findings = v3_findings + v8_findings
    fsm_edges = build_fsm_edges(findings)
    shortest_paths: dict[str, list[dict[str, str]]] = {}
    for item in findings:
        fid = str(item["id"])
        chain = shortest_trigger_path(fsm_edges, "LOBBY", fid)
        if chain:
            shortest_paths[fid] = chain
    return {
        "java_root": str(java_root),
        "lock_field": LOCK_FIELD,
        "helper_methods": sorted(helper_methods),
        "lock_sites": [asdict(s) for s in direct_sites + caller_sites],
        "stage_loading_out_edges": out_edges,
        "findings": findings,
        "positive_controls": controls,
        "shortest_paths": shortest_paths,
        "fsm_edges": [asdict(e) for e in fsm_edges],
        "dot": render_dot(fsm_edges, shortest_paths),
        "mermaid": render_mermaid(fsm_edges, shortest_paths),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L106 FSM 进图锁黑洞与城镇 0x3BBF ACK 静态审计器")
    default_root = Path(__file__).resolve().parents[2] / "server-source/src/main/java/org/jfzr"
    parser.add_argument("--java-root", type=Path, default=default_root)
    parser.add_argument("--format", choices=("json", "dot", "mermaid", "all"), default="json")
    parser.add_argument("--dot-out", type=Path, default=None)
    parser.add_argument("--mermaid-out", type=Path, default=None)
    parser.add_argument("--json-out", type=Path, default=None)
    parser.add_argument("--fail-on-findings", action="store_true")
    args = parser.parse_args(argv)
    report = audit_repository(args.java_root)
    if args.dot_out is not None:
        args.dot_out.write_text(str(report["dot"]), encoding="utf-8")
    if args.mermaid_out is not None:
        args.mermaid_out.write_text(str(report["mermaid"]), encoding="utf-8")
    if args.json_out is not None:
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    if args.format == "dot":
        print(report["dot"], end="")
    elif args.format == "mermaid":
        print(report["mermaid"], end="")
    elif args.format == "all":
        summary = {k: v for k, v in report.items() if k not in {"dot", "mermaid"}}
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        print("\n--- GRAPHVIZ DOT ---\n" + str(report["dot"]), end="")
        print("\n--- MERMAID ---\n" + str(report["mermaid"]), end="")
    else:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    return 1 if args.fail_on_findings and report["findings"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
