# 【模块职责】联合 SPFA 最短负权环提取与超图两阶段单纯形解码，输出全通道套利链路、净收益率与修复建议 JSON。
# 【上游入口与下游输出】接收 EconomySnapshot 或 ChannelGraph，输出 AuditReport 及 JSON 诊断报告。
# 【线程模型与不变量】纯离线无状态求解；净收益率误差 < 1e-6，修复建议保证将对应回路净收益压降至 <= 0。
# 【安全修改指南】禁止跳过 SPFA 或超图任一阶段；修改修复建议阈值后须在 test_l113_arbitrage_cycle_finder_pr1508 中回测验证。
"""Full-channel SPFA + Hypergraph LP arbitrage cycle finder and repair advisor."""

from __future__ import annotations

from collections import deque
import json
import math
from pathlib import Path
import sys
import time

_HERE = str(Path(__file__).resolve().parent)
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

from l113_channel_graph_builder import build_full_channel_model
from l113_channel_models import (
    NODE_GOLD,
    ArbitrageCycleReport,
    ArbitrageStep,
    AuditReport,
    ChannelGraph,
    EconomySnapshot,
    HyperEdge,
    RateEdge,
    RepairSuggestion,
    TableKeyRef,
)
from l113_hypergraph_lp import HypergraphSolution, find_hypergraph_arbitrage


SPFA_TOL = 1e-9


def _rotate_cycle_to_gold(edges: list[RateEdge]) -> list[RateEdge]:
    for idx, edge in enumerate(edges):
        if edge.from_node == NODE_GOLD:
            return edges[idx:] + edges[:idx]
    return edges


def _collect_cycle_edges(
    cycle_nodes: list[str],
    pred_edge: dict[str, RateEdge | None],
) -> list[RateEdge] | None:
    edges_rev: list[RateEdge] = []
    for node in cycle_nodes:
        edge = pred_edge.get(node)
        if edge is None:
            return None
        edges_rev.append(edge)
    edges_rev.reverse()
    return _rotate_cycle_to_gold(edges_rev)


def _find_predecessor_cycle(
    nodes: tuple[str, ...],
    pred_node: dict[str, str | None],
    pred_edge: dict[str, RateEdge | None],
) -> list[RateEdge] | None:
    state: dict[str, int] = {}
    for start in nodes:
        if state.get(start, 0) != 0:
            continue
        path: list[str] = []
        cursor: str | None = start
        while cursor is not None and state.get(cursor, 0) == 0:
            state[cursor] = 1
            path.append(cursor)
            cursor = pred_node.get(cursor)
        if cursor is not None and state.get(cursor) == 1:
            cycle = _collect_cycle_edges(path[path.index(cursor) :], pred_edge)
            if cycle is not None and _cycle_weight(cycle) < -SPFA_TOL:
                return cycle
        for node in path:
            state[node] = 2
    return None


def _check_short_cycle(
    u: str,
    v: str,
    edge: RateEdge,
    pred_node: dict[str, str | None],
    pred_edge: dict[str, RateEdge | None],
) -> list[RateEdge] | None:
    if u == v:
        cycle = [edge]
    elif pred_node.get(u) == v:
        back_edge = pred_edge.get(u)
        if back_edge is None:
            return None
        cycle = _rotate_cycle_to_gold([back_edge, edge])
    else:
        return None
    return cycle if _cycle_weight(cycle) < -SPFA_TOL else None


def _relax_spfa_neighbors(
    u: str,
    nodes: tuple[str, ...],
    adj: dict[str, list[tuple[RateEdge, float]]],
    dist: dict[str, float],
    pred_node: dict[str, str | None],
    pred_edge: dict[str, RateEdge | None],
    in_queue: set[str],
    counts: dict[str, int],
    queue: deque[str],
    limit: int,
) -> tuple[list[RateEdge] | None, int]:
    du = dist[u]
    relaxed = 0
    for edge, weight in adj.get(u, ()):
        v = edge.to_node
        cand = du + weight
        if cand >= dist[v] - SPFA_TOL:
            continue
        short_cycle = _check_short_cycle(u, v, edge, pred_node, pred_edge)
        if short_cycle is not None:
            return short_cycle, relaxed + 1
        dist[v] = cand
        pred_node[v] = u
        pred_edge[v] = edge
        relaxed += 1
        counts[v] += 1
        if counts[v] >= limit:
            cycle = _find_predecessor_cycle(nodes, pred_node, pred_edge)
            if cycle is not None:
                return cycle, relaxed
        if v not in in_queue:
            in_queue.add(v)
            queue.append(v)
    return None, relaxed


def _run_single_spfa(
    nodes: tuple[str, ...], edges: list[RateEdge]
) -> list[RateEdge] | None:
    if not edges:
        return None
    adj: dict[str, list[tuple[RateEdge, float]]] = {}
    for edge in edges:
        adj.setdefault(edge.from_node, []).append((edge, -math.log(edge.rate)))
    dist: dict[str, float] = {node: 0.0 for node in nodes}
    pred_node: dict[str, str | None] = {node: None for node in nodes}
    pred_edge: dict[str, RateEdge | None] = {node: None for node in nodes}
    in_queue: set[str] = set(nodes)
    counts: dict[str, int] = {node: 0 for node in nodes}
    queue: deque[str] = deque(nodes)
    limit = len(nodes)
    check_interval = max(limit, 64)
    next_check = check_interval
    relax_ops = 0
    while queue:
        u = queue.popleft()
        in_queue.discard(u)
        cycle, relaxed = _relax_spfa_neighbors(
            u, nodes, adj, dist, pred_node, pred_edge, in_queue, counts, queue, limit
        )
        if cycle is not None:
            return cycle
        relax_ops += relaxed
        if relax_ops >= next_check:
            cycle = _find_predecessor_cycle(nodes, pred_node, pred_edge)
            if cycle is not None:
                return cycle
            next_check = relax_ops + check_interval
    return None


def _cycle_weight(edges: list[RateEdge]) -> float:
    return sum(-math.log(edge.rate) for edge in edges)


def _graph_cycle_to_report(
    cycle_idx: int, edges: list[RateEdge]
) -> ArbitrageCycleReport:
    gross = 1.0
    flow = 1.0
    steps: list[ArbitrageStep] = []
    for edge in edges:
        out_flow = flow * edge.rate
        steps.append(
            ArbitrageStep(
                edge_id=edge.edge_id,
                channel=edge.channel,
                action=edge.action,
                inputs={edge.from_node: flow},
                outputs={edge.to_node: out_flow},
                expected_rate=edge.rate,
                fee_gold=edge.fee_gold,
                activity=_rate_edge_activity(edge, flow),
                table_key=edge.table_key,
            )
        )
        gross *= edge.rate
        flow = out_flow
    net_roi = gross - 1.0
    channels = tuple(sorted({edge.channel for edge in edges}))
    keys = _dedupe_keys([edge.table_key for edge in edges])
    repairs = _build_repairs_for_rate_cycle(edges, steps, net_roi)
    return ArbitrageCycleReport(
        cycle_id=f"spfa_cycle_{cycle_idx}",
        detector="spfa_graph",
        channels=channels,
        unit_gold_in=1.0,
        unit_net_profit=net_roi,
        net_roi=net_roi,
        steps=tuple(steps),
        affected_table_keys=keys,
        repair_suggestions=repairs,
    )


def _rate_edge_activity(edge: RateEdge, in_flow: float) -> float:
    if edge.action == "npc_buy":
        buy_gold = float(edge.metadata.get("buy_gold", 1.0))
        return in_flow / buy_gold if buy_gold > 0.0 else in_flow
    if edge.action == "buyback_restore":
        total = float(edge.metadata.get("buyback_total_gold", 1.0))
        return in_flow / total if total > 0.0 else in_flow
    if edge.action == "direct_purchase":
        price = float(edge.metadata.get("effective_price", 1.0))
        return in_flow / price if price > 0.0 else in_flow
    return in_flow


def _dedupe_keys(keys: list[TableKeyRef]) -> tuple[TableKeyRef, ...]:
    seen: set[tuple[str, str, str]] = set()
    ordered: list[TableKeyRef] = []
    for key in keys:
        sig = (key.table, key.primary_key, key.channel)
        if sig not in seen:
            seen.add(sig)
            ordered.append(key)
    return tuple(ordered)


def _build_repairs_for_rate_cycle(
    edges: list[RateEdge], steps: list[ArbitrageStep], net_roi: float
) -> tuple[RepairSuggestion, ...]:
    gross = 1.0 + net_roi
    repairs: list[RepairSuggestion] = []
    for edge, step in zip(edges, steps):
        suggestion = _suggest_single_edge_repair(
            action=edge.action,
            channel=edge.channel,
            table_key=edge.table_key,
            metadata=edge.metadata,
            activity=step.activity,
            net_profit=net_roi,
            gross_multiplier=gross,
        )
        if suggestion is not None:
            repairs.append(suggestion)
    return tuple(repairs)


def _make_repair(
    channel: str,
    table_key: TableKeyRef,
    field: str,
    cur: float,
    suggested: float,
    reason: str,
) -> RepairSuggestion:
    return RepairSuggestion(
        channel=channel,
        table_key=table_key,
        field=field,
        current_value=cur,
        suggested_value=suggested,
        delta=suggested - cur,
        reason=reason,
    )


def _suggest_single_edge_repair(
    action: str,
    channel: str,
    table_key: TableKeyRef,
    metadata: dict[str, object],
    activity: float,
    net_profit: float,
    gross_multiplier: float,
) -> RepairSuggestion | None:
    if activity <= 1e-12 or not math.isfinite(net_profit):
        return None
    per_unit = net_profit / activity
    if action == "npc_buy":
        cur = float(metadata.get("buy_gold", 0.0))
        return _make_repair(channel, table_key, "buy_gold", cur, cur + per_unit, "上调 NPC 购买价至环权回归 >= 0")
    if action in {"npc_sell", "enhance_sell", "enchant_sell"}:
        cur = float(metadata.get("unit_sell_price", 0.0))
        return _make_repair(channel, table_key, "unit_sell_price", cur, max(0.0, cur - per_unit), "下调 NPC 回收卖价至环权回归 >= 0")
    if action == "buyback_restore":
        cur = float(metadata.get("buyback_total_gold", 0.0))
        return _make_repair(channel, table_key, "buyback_total_gold", cur, cur + per_unit, "上调回购总价使其不低于原出售价")
    if action in {"craft", "disassemble", "enhance", "enchant_reforge"}:
        return _suggest_fee_repair(action, channel, table_key, metadata, per_unit)
    return _suggest_exchange_repair(action, channel, table_key, metadata, gross_multiplier)


def _suggest_exchange_repair(
    action: str,
    channel: str,
    table_key: TableKeyRef,
    metadata: dict[str, object],
    gross_multiplier: float,
) -> RepairSuggestion | None:
    if action in {"direct_purchase", "direct_purchase_package"}:
        cur = float(metadata.get("effective_price", 0.0))
        return _make_repair(channel, table_key, "effective_price", cur, cur * gross_multiplier, "上调直购价格以消除跨币套利空间")
    if action == "cash_exchange":
        cur = float(metadata.get("effective_rate", 0.0))
        suggested = cur / gross_multiplier if gross_multiplier > 0.0 else cur
        return _make_repair(channel, table_key, "effective_rate", cur, suggested, "下调点券兑换有效汇率或提高手续费率")
    return None


def _suggest_fee_repair(
    action: str,
    channel: str,
    table_key: TableKeyRef,
    metadata: dict[str, object],
    per_unit: float,
) -> RepairSuggestion:
    field_map = {
        "craft": ("required_gold", "上调合成金币手续费至环权回归 >= 0"),
        "disassemble": ("fee_gold", "上调分解手续费以抵消期望产物套利"),
        "enhance": ("expected_gold", "上调强化单步期望金币成本"),
        "enchant_reforge": ("expected_gold", "上调附魔/重铸期望金币手续费"),
    }
    field_name, reason = field_map[action]
    cur = float(metadata.get(field_name, 0.0))
    suggested = cur + per_unit
    return RepairSuggestion(
        channel=channel,
        table_key=table_key,
        field=field_name,
        current_value=cur,
        suggested_value=suggested,
        delta=suggested - cur,
        reason=reason,
    )


def _hyper_solution_to_report(
    cycle_idx: int, solution: HypergraphSolution
) -> ArbitrageCycleReport:
    ordered = sorted(
        solution.activities,
        key=lambda pair: (_step_sort_order(pair[0]), pair[0].edge_id),
    )
    steps: list[ArbitrageStep] = []
    repairs: list[RepairSuggestion] = []
    gross = 1.0 + solution.net_roi if math.isfinite(solution.net_roi) else 1.0
    for edge, act in ordered:
        scaled_in = {k: v * act for k, v in edge.inputs.items()}
        scaled_out = {k: v * act for k, v in edge.outputs.items()}
        rate = _hyper_step_rate(edge)
        steps.append(
            ArbitrageStep(
                edge_id=edge.edge_id,
                channel=edge.channel,
                action=edge.action,
                inputs=scaled_in,
                outputs=scaled_out,
                expected_rate=rate,
                fee_gold=edge.fee_gold * act,
                activity=act,
                table_key=edge.table_key,
            )
        )
        suggestion = _suggest_single_edge_repair(
            action=edge.action,
            channel=edge.channel,
            table_key=edge.table_key,
            metadata=edge.metadata,
            activity=act,
            net_profit=solution.unit_net_profit,
            gross_multiplier=gross,
        )
        if suggestion is not None:
            repairs.append(suggestion)
    channels = tuple(sorted({edge.channel for edge, _ in ordered}))
    keys = _dedupe_keys([edge.table_key for edge, _ in ordered])
    return ArbitrageCycleReport(
        cycle_id=f"hypergraph_lp_{cycle_idx}",
        detector="hypergraph_lp",
        channels=channels,
        unit_gold_in=solution.unit_gold_in,
        unit_net_profit=solution.unit_net_profit,
        net_roi=solution.net_roi,
        steps=tuple(steps),
        affected_table_keys=keys,
        repair_suggestions=tuple(repairs),
    )


def _step_sort_order(edge: HyperEdge) -> int:
    order = {
        "cash_exchange": 1,
        "direct_purchase": 2,
        "direct_purchase_package": 2,
        "npc_buy": 3,
        "buyback_restore": 3,
        "enhance": 4,
        "enchant_reforge": 5,
        "disassemble": 6,
        "craft": 7,
        "buyback_sell": 8,
        "enhance_sell": 9,
        "enchant_sell": 9,
        "npc_sell": 10,
    }
    return order.get(edge.action, 50)


def _hyper_step_rate(edge: HyperEdge) -> float:
    total_in = sum(edge.inputs.values())
    total_out = sum(edge.outputs.values())
    return total_out / total_in if total_in > 0.0 else 0.0


def find_graph_negative_cycles(
    graph: ChannelGraph, max_cycles: int = 8
) -> tuple[ArbitrageCycleReport, ...]:
    """Extract shortest simple negative cycles on directed rate edges via SPFA."""
    excluded: set[str] = set()
    reports: list[ArbitrageCycleReport] = []
    for idx in range(1, max_cycles + 1):
        active_edges = [e for e in graph.rate_edges if e.edge_id not in excluded]
        cycle = _run_single_spfa(graph.nodes, active_edges)
        if cycle is None:
            break
        reports.append(_graph_cycle_to_report(idx, cycle))
        preferred = [e for e in cycle if e.action not in {"npc_buy", "npc_sell"}]
        victim = preferred[0] if preferred else cycle[0]
        excluded.add(victim.edge_id)
    return tuple(reports)


def audit_channel_graph(
    graph: ChannelGraph, max_cycles: int = 8
) -> AuditReport:
    """Run joint SPFA graph audit + Two-Phase Simplex hypergraph LP audit."""
    started = time.perf_counter()
    graph_reports = find_graph_negative_cycles(graph, max_cycles=max_cycles)
    lp_solutions = find_hypergraph_arbitrage(graph.hyper_edges, max_circuits=max_cycles)
    lp_reports = tuple(
        _hyper_solution_to_report(idx, sol)
        for idx, sol in enumerate(lp_solutions, start=1)
    )
    merged: list[ArbitrageCycleReport] = []
    seen_sigs: set[tuple[str, ...]] = set()
    for report in (*graph_reports, *lp_reports):
        sig = tuple(sorted(step.edge_id for step in report.steps))
        if sig not in seen_sigs:
            seen_sigs.add(sig)
            merged.append(report)
    elapsed = time.perf_counter() - started
    return AuditReport(
        has_arbitrage=bool(merged),
        node_count=len(graph.nodes),
        rate_edge_count=len(graph.rate_edges),
        hyper_edge_count=len(graph.hyper_edges),
        covered_channels=graph.covered_channels,
        cycles=tuple(merged),
        elapsed_seconds=elapsed,
    )


def audit_economy(snapshot: EconomySnapshot, max_cycles: int = 8) -> AuditReport:
    """Build full 7-channel graph/hypergraph from snapshot and execute full audit."""
    graph = build_full_channel_model(snapshot)
    return audit_channel_graph(graph, max_cycles=max_cycles)


def format_report_json(report: AuditReport) -> str:
    """Serialize AuditReport to UTF-8 JSON with repair suggestions."""
    return json.dumps(report.to_dict(), ensure_ascii=False, indent=2)
