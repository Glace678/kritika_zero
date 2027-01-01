# 【模块职责】构建 L110 跨方法多表写序有向图，检测 2-节点写序倒置与长度 >= 3 有向环并执行基线棘轮。
# 【上游入口与下游输出】扫描 server-source/src/main/java（或指定目录），输出 JSON/Markdown 风险报告与棘轮退出码。
# 【线程模型与不变量】纯静态只读源码分析，不执行任何 Java 代码或数据库写入；过滤注释与非 SQL 提示词避免误报。
# 【安全修改指南】调整 DML 正则或跳数逻辑后须运行 test_l110_tx_atomicity_audit_pr1464.py 与全仓基线棘轮校验。

#!/usr/bin/env python3
"""L110 cross-method multi-table write-order graph, cycle detector, and baseline ratchet."""

from __future__ import annotations

import argparse
import bisect
from collections import defaultdict
import json
from pathlib import Path
import re
import sys

MITIGATION_NOTE = "当前 SQLite 单库 `BEGIN IMMEDIATE` 串行化缓解，但存在锁序不一致/分库死锁风险"
REDLINE_POLICY_NOTE = "Astra 红线文件（Database.java / MailService.java / ContractStore.java）仅作只读图边采集，不生成源码修改建议"
BASELINE_COMMIT_DEFAULT = "c76e293b7"
CORE_PACKAGES = ("economy", "feature", "data", "admin")
REDLINE_FILENAMES = frozenset({"Database.java", "MailService.java", "ContractStore.java"})
ECONOMY_RISK_DOMAINS = frozenset({"economy", "auction", "cash_shop", "escrow"})
RISK_RANK = {"CRITICAL": 0, "HIGH": 1, "MEDIUM": 2, "LOW": 3}

SQL_KEYWORDS = frozenset(
    "set values select from where into table if not exists or replace ignore abort fail rollback "
    "and in is null true false as on join left right inner outer by order group having limit offset "
    "union all distinct case when then else end begin commit transaction immediate deferred "
    "exclusive create drop alter index trigger view temp temporary with recursive returning "
    "conflict do nothing update insert delete did the a an to for of cache list map state".split()
)

JAVA_NON_CALLS = frozenset(
    "if for while switch catch try return throw new assert synchronized super this require exec "
    "execute prepareStatement createStatement executeUpdate executeQuery tableExists ensureSchema "
    "ensureTable ensureTables".split()
)

CRITICAL_TABLES = frozenset(
    "account character_cash_storage cash_product cash_purchase_log auction_bids auction_listings "
    "auction_fee_ledger economy_cash_escrow economy_escrow_enchants character_item_enchants "
    "p12_cash_exchange_order p12_cash_exchange_meta p12_betting_ticket trade_escrow_items "
    "p12_cashshop_point_ledger cash_point_reset".split()
)

HIGH_TABLES = frozenset(
    "game_character character_inventory character_equipment equipment_instance_status "
    "solo_enhance_blessing p14_salvage_recovery track2_merchant_sale track2_merchant_status "
    "character_progression p3_worn".split()
)

DOMAIN_RULES = (
    (("migration", "gameplay_import_state"), "migration"),
    (("auction", "auction_"), "auction"),
    (("cashshop", "cash_storage", "cash_product"), "cash_shop"),
    (("escrow",), "escrow"),
    (("economy", "exchange", "betting"), "economy"),
    (("pvp", "pvp_"), "pvp"),
    (("raid", "raid_"), "raid"),
    (("guild", "guild_"), "guild"),
    (("quest", "quest_"), "quest"),
    (("minigame", "minigame_"), "minigame"),
    (("loot", "monster_"), "loot"),
)

TOKEN_RE = re.compile(
    r'(?P<block_comment>/\*[\s\S]*?\*/)|(?P<line_comment>//[^\n]*)'
    r'|(?P<text_block>"""[\s\S]*?""")|(?P<string>"(?:\\.|[^"\\])*")'
    r"|(?P<char>'(?:\\.|[^'\\])*')|(?P<plus>\+)|(?P<ws>\s+)|(?P<other>[^/\"'+\s]+|.)"
)
BRACE_RE = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|(?P<brace>[{}])')

STRICT_DML_RE = re.compile(
    r'(?:\b(?:INSERT\s+(?:OR\s+(?:REPLACE|IGNORE|ABORT|FAIL|ROLLBACK)\s+)?INTO|REPLACE\s+INTO)'
    r'\s+(?:[a-zA-Z_][a-zA-Z0-9_]*\.)?[`"\[]?([a-zA-Z_][a-zA-Z0-9_]*)[`"\]]?'
    r'\s*(?:\(|VALUES\b|SELECT\b|DEFAULT\b)'
    r'|\bUPDATE\s+(?:OR\s+(?:REPLACE|IGNORE|ABORT|FAIL|ROLLBACK)\s+)?'
    r'(?:[a-zA-Z_][a-zA-Z0-9_]*\.)?[`"\[]?([a-zA-Z_][a-zA-Z0-9_]*)[`"\]]?\s+SET\b'
    r'|\bDELETE\s+FROM\s+(?:[a-zA-Z_][a-zA-Z0-9_]*\.)?'
    r'[`"\[]?([a-zA-Z_][a-zA-Z0-9_]*)[`"\]]?(?:\s+WHERE\b|\s*;|\s*$))',
    re.IGNORECASE,
)

METHOD_HDR_RE = re.compile(
    r'(?:^|\n)[ \t]*(?:(?:public|protected|private|static|final|synchronized|abstract|default|native)\s+)*'
    r'(?:<[^>]+>\s+)?[A-Za-z_][A-Za-z0-9_$.<>, \[\]?]*\s+'
    r'([a-zA-Z_][a-zA-Z0-9_]*)\s*\(([^)]*)\)\s*(?:throws\s+[A-Za-z0-9_.,\s]+)?\{'
)

TX_PATTERNS = (
    ("WriteTxn", re.compile(r"\bWriteTxn\b")),
    ("runAtomic", re.compile(r"\.runAtomic\s*\(")),
    ("runImmediate", re.compile(r"\.runImmediate\s*\(")),
    ("EconomyTransaction.write", re.compile(r"\bEconomyTransaction\.write\s*\(")),
    ("BEGIN IMMEDIATE", re.compile(r"BEGIN\s+(?:IMMEDIATE|EXCLUSIVE|DEFERRED)", re.IGNORECASE)),
    ("setAutoCommit(false)", re.compile(r"\.setAutoCommit\s*\(\s*false\s*\)")),
    ("inTransaction", re.compile(r"\b(?:inTransaction|withTransaction|executeInTransaction)\s*\(")),
)

CALL_RE = re.compile(r"(?:([A-Z][A-Za-z0-9_]*)\.)?([a-z_][A-Za-z0-9_]*)\s*\(")
CONN_PARAM_RE = re.compile(r"\bConnection\b")


def build_line_index(text: str) -> list[int]:
    return [0] + [idx + 1 for idx, ch in enumerate(text) if ch == "\n"]


def strip_comments_preserve_lines(text: str) -> str:
    parts = [
        "\n" * m.group(0).count("\n") if m.lastgroup in ("block_comment", "line_comment") else m.group(0)
        for m in TOKEN_RE.finditer(text)
    ]
    return "".join(parts)


def find_matching_brace(text: str, brace_start: int) -> int:
    depth = 0
    for match in BRACE_RE.finditer(text, brace_start):
        brace = match.group("brace")
        if brace is None:
            continue
        depth += 1 if brace == "{" else -1
        if depth == 0:
            return match.start()
    return -1


def unquote_token(token: re.Match[str]) -> str:
    raw = token.group(0)
    if token.lastgroup == "text_block":
        return raw[3:-3]
    return raw[1:-1].replace('\\"', '"').replace("\\n", "\n")


def merge_adjacent_strings(tokens: list[re.Match[str]], idx: int) -> tuple[str, int]:
    parts = [unquote_token(tokens[idx])]
    next_idx = idx + 1
    total = len(tokens)
    while next_idx < total:
        cursor = next_idx
        while cursor < total and tokens[cursor].lastgroup == "ws":
            cursor += 1
        if cursor >= total or tokens[cursor].lastgroup != "plus":
            break
        cursor += 1
        while cursor < total and tokens[cursor].lastgroup == "ws":
            cursor += 1
        if cursor >= total or tokens[cursor].lastgroup not in ("string", "text_block"):
            break
        parts.append(unquote_token(tokens[cursor]))
        next_idx = cursor + 1
    return "".join(parts), next_idx


def _extract_dml_events(tokens: list[re.Match[str]], line_starts: list[int], base_line: int) -> list[tuple]:
    events: list[tuple] = []
    idx = 0
    while idx < len(tokens):
        tok = tokens[idx]
        if tok.lastgroup not in ("string", "text_block"):
            idx += 1
            continue
        merged, idx = merge_adjacent_strings(tokens, idx)
        line_no = base_line + bisect.bisect_right(line_starts, tok.start()) - 1
        for dml in STRICT_DML_RE.finditer(merged):
            tbl = (dml.group(1) or dml.group(2) or dml.group(3)).lower()
            if tbl not in SQL_KEYWORDS:
                events.append((tok.start(), "dml", tbl, line_no))
    return events


def extract_events(body: str, body_start_line: int) -> list[tuple]:
    line_starts = build_line_index(body)
    tokens = list(TOKEN_RE.finditer(body))
    code_only = "".join(
        " " * len(t.group(0)) if t.lastgroup in ("string", "text_block", "char") else t.group(0)
        for t in tokens
    )
    ordered = _extract_dml_events(tokens, line_starts, body_start_line)
    for call in CALL_RE.finditer(code_only):
        mname = call.group(2)
        if mname not in JAVA_NON_CALLS:
            line_no = body_start_line + bisect.bisect_right(line_starts, call.start()) - 1
            ordered.append((call.start(), "call", call.group(1), mname, line_no))
    ordered.sort(key=lambda item: item[0])
    return ordered


def classify_domain(rel_file: str, tables: tuple[str, ...]) -> str:
    haystack = rel_file.lower() + " " + " ".join(tables)
    for keywords, domain in DOMAIN_RULES:
        if any(kw in haystack for kw in keywords):
            return domain
    return "feature"


def classify_risk(table_a: str, table_b: str, domain: str) -> str:
    if domain == "migration":
        return "LOW"
    if table_a in CRITICAL_TABLES or table_b in CRITICAL_TABLES:
        return "CRITICAL"
    if table_a in HIGH_TABLES or table_b in HIGH_TABLES:
        return "HIGH"
    return "MEDIUM"


def detect_tx_kind(body: str) -> str | None:
    for label, pattern in TX_PATTERNS:
        if pattern.search(body):
            return label
    return None


def parse_java_file(path: Path, display_root: Path) -> list[dict]:
    clean = strip_comments_preserve_lines(path.read_text(encoding="utf-8", errors="ignore"))
    line_starts = build_line_index(clean)
    cls_name = path.stem
    rel_file = path.relative_to(display_root).as_posix() if path.is_relative_to(display_root) else path.as_posix()
    records = []
    for match in METHOD_HDR_RE.finditer(clean):
        name = match.group(1)
        if name in JAVA_NON_CALLS or name == cls_name:
            continue
        brace_start = match.end() - 1
        brace_end = find_matching_brace(clean, brace_start)
        if brace_end < 0:
            continue
        start_line = bisect.bisect_right(line_starts, match.start(1))
        brace_line = bisect.bisect_right(line_starts, brace_start)
        body = clean[brace_start:brace_end + 1]
        events = extract_events(body, brace_line)
        records.append({
            "file": rel_file, "class": cls_name, "method": name, "line": start_line,
            "tx_kind": detect_tx_kind(body), "has_conn": bool(CONN_PARAM_RE.search(match.group(2))),
            "events": events, "direct_tables": list(dict.fromkeys(ev[2] for ev in events if ev[1] == "dml")),
        })
    return records


def resolve_tables(
    rec: dict,
    method_index: dict[tuple[str, str], list[dict]],
    max_depth: int,
    depth: int = 0,
    visited: frozenset[tuple[str, str, int]] = frozenset(),
) -> list[tuple[str, str, str, str, int]]:
    key = (rec["class"], rec["method"], rec["line"])
    if key in visited or depth > max_depth:
        return []
    next_visited = visited | {key}
    out: list[tuple[str, str, str, str, int]] = []
    for ev in rec["events"]:
        if ev[1] == "dml":
            out.append((ev[2], rec["file"], rec["class"], rec["method"], ev[3]))
            continue
        if ev[1] == "call" and depth < max_depth:
            cands = method_index.get((ev[2] or rec["class"], ev[3]), [])
            if len(cands) == 1:
                out.extend(resolve_tables(cands[0], method_index, max_depth, depth + 1, next_visited))
    return out


def _record_method_edges(
    rec: dict,
    seq: list[tuple[str, str, str, str, int]],
    tx_label: str,
    tables: set[str],
    edges: dict[tuple[str, str], list[dict]],
) -> bool:
    first_seen: dict[str, tuple[str, str, str, int]] = {}
    ordered_tbls: list[str] = []
    for tbl, fpath, cls_name, mname, line_no in seq:
        if tbl not in first_seen:
            first_seen[tbl] = (fpath, cls_name, mname, line_no)
            ordered_tbls.append(tbl)
    if len(ordered_tbls) < 2:
        return False
    tables.update(ordered_tbls)
    for i, tbl_a in enumerate(ordered_tbls):
        for tbl_b in ordered_tbls[i + 1:]:
            edges[(tbl_a, tbl_b)].append({
                "file": rec["file"], "class": rec["class"], "method": rec["method"],
                "line": rec["line"], "tx_kind": tx_label,
                "from_line": first_seen[tbl_a][3], "to_line": first_seen[tbl_b][3],
            })
    return True


def _is_core_package_path(path: Path) -> bool:
    parts = path.as_posix().split("/")
    for idx in range(len(parts) - 3):
        if parts[idx:idx + 2] == ["org", "jfzr"] and parts[idx + 2] in CORE_PACKAGES:
            return True
    return False


def _is_redline_file(rel_file: str) -> bool:
    return Path(rel_file).name in REDLINE_FILENAMES


def _build_core_dirs_summary(java_files: list[Path], all_methods: list[dict]) -> dict | None:
    core_files = [jf for jf in java_files if _is_core_package_path(jf)]
    if not core_files:
        return None
    core_methods = [rec for rec in all_methods if _is_core_package_path(Path(rec["file"]))]
    core_index: dict[tuple[str, str], list[dict]] = defaultdict(list)
    for rec in core_methods:
        core_index[(rec["class"], rec["method"])].append(rec)
    edges: dict[tuple[str, str], list[dict]] = defaultdict(list)
    tables: set[str] = set()
    for rec in core_methods:
        seq = resolve_tables(rec, core_index, 1)
        _record_method_edges(rec, seq, rec["tx_kind"] or "all-methods", tables, edges)
    inversions = detect_inversions(edges)
    cycles_3plus = find_cycles_3plus(edges)
    return {
        "scope": "org/jfzr/{economy,feature,data,admin}",
        "packages": list(CORE_PACKAGES),
        "max_depth": 1,
        "files_scanned": len(core_files),
        "methods_indexed": len(core_methods),
        "table_count": len(tables),
        "directed_edge_count": len(edges),
        "inversion_count": len(inversions),
        "cycles_3plus_count": len(cycles_3plus),
    }


def build_write_order_graph(source_dir: Path, display_root: Path | None = None, max_depth: int = 2) -> dict:
    root = display_root or source_dir
    java_files = sorted(source_dir.rglob("*.java"))
    all_methods: list[dict] = []
    method_index: dict[tuple[str, str], list[dict]] = defaultdict(list)
    for java_file in java_files:
        for rec in parse_java_file(java_file, root):
            method_index[(rec["class"], rec["method"])].append(rec)
            all_methods.append(rec)

    edges: dict[tuple[str, str], list[dict]] = defaultdict(list)
    tables: set[str] = set()
    tx_roots = 0
    for rec in all_methods:
        if rec["tx_kind"] is not None:
            seq, tx_label = resolve_tables(rec, method_index, max_depth), rec["tx_kind"]
        elif rec["has_conn"] and len(rec["direct_tables"]) >= 2:
            seq, tx_label = resolve_tables(rec, method_index, 0), "Connection-in-tx"
        else:
            continue
        if _record_method_edges(rec, seq, tx_label, tables, edges):
            tx_roots += 1
    return {
        "files_scanned": len(java_files), "methods_indexed": len(all_methods),
        "tx_roots_multi_table": tx_roots, "tables": sorted(tables), "edges": edges,
        "core_4dirs_depth1": _build_core_dirs_summary(java_files, all_methods),
    }


def detect_inversions(edges: dict[tuple[str, str], list[dict]]) -> list[dict]:
    inversions = []
    seen_pairs: set[tuple[str, str]] = set()
    for tbl_a, tbl_b in sorted(edges.keys()):
        if (tbl_b, tbl_a) not in edges:
            continue
        pair = (tbl_a, tbl_b) if tbl_a < tbl_b else (tbl_b, tbl_a)
        if pair in seen_pairs:
            continue
        seen_pairs.add(pair)
        fwd = sorted(edges[(pair[0], pair[1])], key=lambda e: (e["file"], e["line"]))
        bwd = sorted(edges[(pair[1], pair[0])], key=lambda e: (e["file"], e["line"]))
        domain = classify_domain(fwd[0]["file"] + " " + bwd[0]["file"], pair)
        redline = any(_is_redline_file(ev["file"]) for ev in fwd[:3] + bwd[:3])
        inversions.append({
            "pair": [pair[0], pair[1]],
            "risk": classify_risk(pair[0], pair[1], domain),
            "domain": domain,
            "redline_involved": redline,
            "forward": fwd[:3],
            "backward": bwd[:3],
        })
    inversions.sort(key=lambda item: (RISK_RANK[item["risk"]], item["pair"][0], item["pair"][1]))
    return inversions


def tarjan_sccs(adj: dict[str, list[str]]) -> list[list[str]]:
    counter = [0]
    indices: dict[str, int] = {}
    lowlink: dict[str, int] = {}
    stack: list[str] = []
    on_stack: set[str] = set()
    sccs: list[list[str]] = []

    def visit(node: str) -> None:
        indices[node] = lowlink[node] = counter[0]
        counter[0] += 1
        stack.append(node)
        on_stack.add(node)
        for nxt in adj.get(node, ()):
            if nxt not in indices:
                visit(nxt)
                lowlink[node] = min(lowlink[node], lowlink[nxt])
            elif nxt in on_stack:
                lowlink[node] = min(lowlink[node], indices[nxt])
        if lowlink[node] != indices[node]:
            return
        comp = []
        while True:
            popped = stack.pop()
            on_stack.remove(popped)
            comp.append(popped)
            if popped == node:
                break
        if len(comp) >= 3:
            sccs.append(sorted(comp))

    for node in sorted(adj.keys()):
        if node not in indices:
            visit(node)
    return sccs


def _expand_cycles_from(
    start: str, comp_set: set[str], adj: dict[str, list[str]],
    max_len: int, limit: int, seen: set[tuple[str, ...]], found: list[list[str]],
) -> None:
    stack: list[tuple[str, list[str]]] = [(start, [start])]
    while stack and len(found) < limit:
        curr, path = stack.pop()
        for nxt in adj.get(curr, ()):
            if nxt == start and len(path) >= 3 and tuple(path) not in seen:
                seen.add(tuple(path))
                found.append(list(path))
                continue
            if nxt in comp_set and nxt > start and nxt not in path and len(path) < max_len:
                stack.append((nxt, path + [nxt]))


def find_cycles_3plus(edges: dict[tuple[str, str], list[dict]], max_len: int = 4, limit: int = 64) -> list[list[str]]:
    adj: dict[str, list[str]] = defaultdict(list)
    for tbl_a, tbl_b in sorted(edges.keys()):
        adj[tbl_a].append(tbl_b)
    found: list[list[str]] = []
    seen: set[tuple[str, ...]] = set()
    for comp in tarjan_sccs(adj):
        comp_set = set(comp)
        for start in comp:
            _expand_cycles_from(start, comp_set, adj, max_len, limit, seen, found)
    found.sort(key=lambda cyc: (len(cyc), cyc))
    return found


def _inversion_brief(inv: dict) -> dict:
    fwd0, bwd0 = inv["forward"][0], inv["backward"][0]
    return {
        "pair": inv["pair"],
        "risk": inv["risk"],
        "domain": inv["domain"],
        "redline_involved": bool(inv.get("redline_involved", False)),
        "forward_symbol": f"{fwd0['class']}.{fwd0['method']}",
        "forward_file": fwd0["file"],
        "backward_symbol": f"{bwd0['class']}.{bwd0['method']}",
        "backward_file": bwd0["file"],
    }


def summarize_high_risk_economy(inversions: list[dict]) -> list[dict]:
    return [
        _inversion_brief(inv)
        for inv in inversions
        if inv["risk"] in ("CRITICAL", "HIGH") and inv["domain"] in ECONOMY_RISK_DOMAINS
    ]


def build_remediation_backlog(inversions: list[dict]) -> list[dict]:
    return [
        _inversion_brief(inv)
        for inv in inversions
        if inv["risk"] in ("CRITICAL", "HIGH") and not inv.get("redline_involved", False)
    ]


def build_report(source_dir: Path, display_root: Path | None = None, max_depth: int = 2) -> dict:
    graph = build_write_order_graph(source_dir, display_root=display_root, max_depth=max_depth)
    inversions = detect_inversions(graph["edges"])
    cycles_3plus = find_cycles_3plus(graph["edges"])
    summary = {
        "files_scanned": graph["files_scanned"], "methods_indexed": graph["methods_indexed"],
        "tx_roots_multi_table": graph["tx_roots_multi_table"], "table_count": len(graph["tables"]),
        "directed_edge_count": len(graph["edges"]), "inversion_count": len(inversions),
        "cycles_3plus_count": len(cycles_3plus),
    }
    dual_scope = {
        "core_4dirs_depth1": graph["core_4dirs_depth1"],
        "full_repo_depth2": {
            "scope": "org/jfzr (full repo)", "max_depth": max_depth,
            "files_scanned": summary["files_scanned"], "methods_indexed": summary["methods_indexed"],
            "table_count": summary["table_count"], "directed_edge_count": summary["directed_edge_count"],
            "inversion_count": summary["inversion_count"], "cycles_3plus_count": summary["cycles_3plus_count"],
        },
    }
    return {
        "schema_version": 2, "mitigation_note": MITIGATION_NOTE, "redline_policy": REDLINE_POLICY_NOTE,
        "source_dir": source_dir.as_posix(), "summary": summary, "dual_scope": dual_scope,
        "high_risk_economy_inversions": summarize_high_risk_economy(inversions),
        "remediation_backlog": build_remediation_backlog(inversions),
        "inversions": inversions, "cycles_3plus": cycles_3plus,
    }


def evaluate_baseline(report: dict, baseline_path: Path) -> dict:
    baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
    base_pairs = {tuple(item["pair"]) for item in baseline.get("inversions", [])}
    curr_by_pair = {tuple(item["pair"]): item for item in report["inversions"]}
    curr_pairs = set(curr_by_pair.keys())
    base_cycles = {tuple(cyc) for cyc in baseline.get("cycles_3plus", [])}
    curr_cycles = {tuple(cyc) for cyc in report["cycles_3plus"]}
    new_pairs = sorted(curr_pairs - base_pairs)
    resolved_pairs = sorted(base_pairs - curr_pairs)
    new_cycles = sorted(curr_cycles - base_cycles)
    return {
        "baseline_path": baseline_path.as_posix(),
        "baseline_commit": baseline.get("baseline_commit", BASELINE_COMMIT_DEFAULT),
        "baseline_inversions": len(base_pairs), "current_inversions": len(curr_pairs),
        "new_inversions": [list(p) for p in new_pairs],
        "new_inversion_details": [curr_by_pair[p] for p in new_pairs],
        "resolved_inversions": [list(p) for p in resolved_pairs],
        "new_cycles_3plus": [list(c) for c in new_cycles],
        "baseline_delta": baseline.get("delta_from_previous"),
        "passed": not new_pairs and not new_cycles,
    }


def format_edge_site(ev: dict) -> str:
    return f"`{ev['file']}:{ev['line']}` `{ev['class']}.{ev['method']}` ({ev['tx_kind']}, L{ev['from_line']}->L{ev['to_line']})"


def _render_dual_scope_lines(report: dict) -> list[str]:
    dual = report.get("dual_scope") or {}
    core = dual.get("core_4dirs_depth1")
    full = dual.get("full_repo_depth2")
    if not full:
        return []
    lines = [
        "",
        "## 双口径锁序指标汇总",
        "",
        "| 口径 | 扫描范围 | 跳数 | 文件数 | 2-节点倒置 | 长度 >= 3 有向环 |",
        "| --- | --- | --- | --- | --- | --- |",
    ]
    if core:
        lines.append(
            f"| 4 核心目录 | `{core['scope']}` | `depth={core['max_depth']}` | `{core['files_scanned']}` "
            f"| `{core['inversion_count']}` | `{core['cycles_3plus_count']}` |"
        )
    lines.append(
        f"| 全仓 | `{full['scope']}` | `depth={full['max_depth']}` | `{full['files_scanned']}` "
        f"| `{full['inversion_count']}` | `{full['cycles_3plus_count']}` |"
    )
    return lines


def _render_high_risk_economy_lines(report: dict) -> list[str]:
    econ = report.get("high_risk_economy_inversions") or []
    if not econ:
        return []
    lines = [
        "",
        "## 经济域高危锁序倒置（CRITICAL / HIGH）",
        "",
        "| 风险等级 | 倒置表对 | 业务域 | 正向符号 | 反向符号 | 红线只读 |",
        "| --- | --- | --- | --- | --- | --- |",
    ]
    for item in econ:
        pair = f"`{item['pair'][0]} <-> {item['pair'][1]}`"
        rl = "是（只读）" if item["redline_involved"] else "否"
        lines.append(
            f"| {item['risk']} | {pair} | {item['domain']} | `{item['forward_symbol']}` | `{item['backward_symbol']}` | {rl} |"
        )
    return lines


def render_markdown(report: dict, ratchet: dict | None = None) -> str:
    s = report["summary"]
    lines = [
        "# L110 跨方法多表写序有向图与锁序倒置审计报告",
        "",
        f"> **风险说明**：{report['mitigation_note']}。",
        f"> **红线约束**：{report.get('redline_policy', REDLINE_POLICY_NOTE)}。",
        "",
        f"- 扫描文件数：`{s['files_scanned']}` | 索引方法数：`{s['methods_indexed']}` | 多表事务根：`{s['tx_roots_multi_table']}`",
        f"- 写序图节点（表）：`{s['table_count']}` | 有向边：`{s['directed_edge_count']}` | 2-节点倒置：`{s['inversion_count']}` | 长度 >= 3 有向环：`{s['cycles_3plus_count']}`",
    ]
    lines.extend(_render_dual_scope_lines(report))
    lines.extend(_render_high_risk_economy_lines(report))
    lines.extend([
        "",
        "## 2-节点多表写序倒置风险分级表",
        "",
        "| 风险等级 | 倒置表对 | 业务域 | 正向写入路径 (`A -> B`) | 反向写入路径 (`B -> A`) |",
        "| --- | --- | --- | --- | --- |",
    ])
    for inv in report["inversions"]:
        pair = f"`{inv['pair'][0]} <-> {inv['pair'][1]}`"
        lines.append(f"| {inv['risk']} | {pair} | {inv['domain']} | {format_edge_site(inv['forward'][0])} | {format_edge_site(inv['backward'][0])} |")
    if report["cycles_3plus"]:
        lines.extend(["", "## 长度 >= 3 有向环", ""])
        lines.extend(f"- `{' -> '.join(cyc)} -> {cyc[0]}`" for cyc in report["cycles_3plus"])
    if ratchet is not None:
        status = "PASS" if ratchet["passed"] else "FAIL"
        lines.extend([
            "",
            f"## 基线棘轮比对结果：{status}",
            "",
            f"- 基线提交：`{ratchet['baseline_commit']}` | 基线倒置：`{ratchet['baseline_inversions']}` | 当前倒置：`{ratchet['current_inversions']}`",
            f"- 新增倒置：`{len(ratchet['new_inversions'])}` | 已消除倒置：`{len(ratchet['resolved_inversions'])}` | 新增 3+ 环：`{len(ratchet['new_cycles_3plus'])}`",
        ])
        for inv in ratchet.get("new_inversion_details", []):
            pair = f"`{inv['pair'][0]} <-> {inv['pair'][1]}`"
            lines.append(f"- **[NEW][{inv['risk']}]** {pair}: {format_edge_site(inv['forward'][0])} vs {format_edge_site(inv['backward'][0])}")
    return "\n".join(lines) + "\n"


def _compute_baseline_delta(report: dict, out_path: Path, commit_sha: str) -> dict | None:
    if not out_path.is_file():
        return None
    prev = json.loads(out_path.read_text(encoding="utf-8"))
    if prev.get("baseline_commit") == commit_sha:
        return prev.get("delta_from_previous")
    prev_pairs = {tuple(item["pair"]) for item in prev.get("inversions", [])}
    curr_by_pair = {tuple(item["pair"]): item for item in report["inversions"]}
    curr_pairs = set(curr_by_pair.keys())
    added_pairs = sorted(curr_pairs - prev_pairs)
    resolved_pairs = sorted(prev_pairs - curr_pairs)
    added_details = [_inversion_brief(curr_by_pair[p]) for p in added_pairs]
    added_high_risk_econ = [
        item for item in added_details
        if item["risk"] in ("CRITICAL", "HIGH") and item["domain"] in ECONOMY_RISK_DOMAINS
    ]
    return {
        "previous_commit": prev.get("baseline_commit", "unknown"),
        "previous_inversion_count": len(prev_pairs),
        "added_count": len(added_pairs),
        "resolved_count": len(resolved_pairs),
        "added_high_risk_economy_inversions": added_high_risk_econ,
        "added_inversions": added_details,
        "resolved_inversions": [list(p) for p in resolved_pairs],
    }


def write_baseline_file(report: dict, out_path: Path, commit_sha: str) -> None:
    delta = _compute_baseline_delta(report, out_path, commit_sha)
    payload = {
        "schema_version": 2,
        "baseline_commit": commit_sha,
        "mitigation_note": MITIGATION_NOTE,
        "redline_policy": REDLINE_POLICY_NOTE,
        "inversion_count": len(report["inversions"]),
        "cycles_3plus_count": len(report["cycles_3plus"]),
        "dual_scope_summary": report.get("dual_scope"),
        "delta_from_previous": delta,
        "high_risk_economy_inversions": report.get("high_risk_economy_inversions", []),
        "remediation_backlog": report.get("remediation_backlog", []),
        "inversions": report["inversions"],
        "cycles_3plus": report["cycles_3plus"],
    }
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="L110 cross-method multi-table write-order auditor.")
    parser.add_argument("--source-dir", type=Path, default=repo_root / "server-source/src/main/java")
    parser.add_argument("--display-root", type=Path, default=repo_root)
    parser.add_argument("--max-depth", type=int, default=2)
    parser.add_argument("--lock-order-baseline", type=Path, default=None)
    parser.add_argument("--write-baseline", type=Path, default=None)
    parser.add_argument("--baseline-commit", default=BASELINE_COMMIT_DEFAULT)
    parser.add_argument("--markdown-out", type=Path, default=None)
    parser.add_argument("--json-out", type=Path, default=None)
    args = parser.parse_args(argv)

    report = build_report(args.source_dir, display_root=args.display_root, max_depth=args.max_depth)
    if args.write_baseline is not None:
        write_baseline_file(report, args.write_baseline, args.baseline_commit)

    ratchet = evaluate_baseline(report, args.lock_order_baseline) if args.lock_order_baseline else None
    if args.markdown_out is not None:
        args.markdown_out.parent.mkdir(parents=True, exist_ok=True)
        args.markdown_out.write_text(render_markdown(report, ratchet), encoding="utf-8")
    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    s = report["summary"]
    core = (report.get("dual_scope") or {}).get("core_4dirs_depth1")
    core_msg = f" core_4dirs_d1={core['inversion_count']}" if core else ""
    print(f"[L110] tables={s['table_count']} edges={s['directed_edge_count']} inversions={s['inversion_count']}{core_msg} cycles_3plus={s['cycles_3plus_count']}")
    if ratchet is not None and not ratchet["passed"]:
        print(f"[L110] RATCHET FAILED: new_inversions={ratchet['new_inversions']} new_cycles={ratchet['new_cycles_3plus']}")
        for inv in ratchet.get("new_inversion_details", []):
            fwd0, bwd0 = inv["forward"][0], inv["backward"][0]
            print(
                f"  - [{inv['risk']}] {inv['pair'][0]} <-> {inv['pair'][1]}: "
                f"FWD {fwd0['class']}.{fwd0['method']} ({fwd0['file']}:L{fwd0['from_line']}->L{fwd0['to_line']}) vs "
                f"BWD {bwd0['class']}.{bwd0['method']} ({bwd0['file']}:L{bwd0['from_line']}->L{bwd0['to_line']})"
            )
        return 1
    if ratchet is not None:
        print(f"[L110] RATCHET PASSED (baseline={ratchet['baseline_inversions']}, current={ratchet['current_inversions']})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
