"""【模块职责】全服经济套利图论与超图 LP 双引擎猎手，支持 SPFA 周期前驱环检测与修复建议输出。
【上游入口与下游输出】提供 CLI 与 scan_economy API；消费 l113_formula_extractor_pr1503 与 l113_lp_simplex，输出报告 JSON。
【线程模型与不变量】离线只读纯标准库运行；对单入单出图用对数权 SPFA，对多输入/输出超图用两阶段单纯形。
【安全修改指南】修改后运行 python3 -m unittest discover -s tools/balance_simulator -p "test_l113_*.py" -v。
"""

from __future__ import annotations

from collections import deque
from dataclasses import asdict, dataclass, field
from pathlib import Path
import argparse
import json
import logging
import math
import re
import sys
import time

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from l113_formula_extractor_pr1503 import (
    ExtractedEconomyRules,
    extract_economy_rules,
    load_optional_sqlite,
    load_optional_xml_dir,
)
from l113_lp_simplex import solve_hypergraph_arbitrage

_LOGGER = logging.getLogger(__name__)


ALL_CHANNELS = (
    "npc_shop_buy_sell",
    "buyback",
    "crafting",
    "disassembly",
    "enhancement",
    "direct_purchase",
    "cash_exchange",
)


@dataclass(frozen=True)
class EconomyEdge:
    src: str
    dst: str
    rate: float
    fee: float = 0.0
    channel: str = "npc_shop_buy_sell"
    table_key: str = ""
    description: str = ""
    base_gold: float = 0.0


@dataclass(frozen=True)
class HyperAction:
    name: str
    inputs: dict[str, float]
    outputs: dict[str, float]
    fee: float = 0.0
    channel: str = "crafting"
    table_key: str = ""
    description: str = ""


@dataclass
class EconomySpec:
    name: str
    edges: list[EconomyEdge] = field(default_factory=list)
    hyper_actions: list[HyperAction] = field(default_factory=list)
    channels_present: list[str] = field(default_factory=lambda: list(ALL_CHANNELS))


@dataclass(frozen=True)
class ArbitrageFinding:
    id: str
    detector: str
    channel: str
    steps: list[dict[str, object]]
    net_roi: float
    unit_cycle_net_gold: float
    affected_table_keys: list[str]
    repair_suggestions: list[dict[str, object]]
    shadow_prices: dict[str, float] = field(default_factory=dict)


def detect_spfa_arbitrage(edges: list[EconomyEdge]) -> list[EconomyEdge] | None:
    """Detect a positive-return cycle via multi-source SPFA + periodic predecessor cycle check."""
    adj, nodes = _build_best_adjacency(edges)
    if not nodes:
        return None
    dist = {node: 0.0 for node in nodes}
    pred: dict[str, str | None] = {node: None for node in nodes}
    pred_edge: dict[str, EconomyEdge | None] = {node: None for node in nodes}
    queue: deque[str] = deque(nodes)
    in_queue = {node: True for node in nodes}
    check_interval = max(32, len(nodes))
    relax_count = 0
    max_relax = max(10_000, len(nodes) * max(16, len(edges) // max(1, len(nodes)) + 4))

    while queue and relax_count < max_relax:
        u = queue.popleft()
        in_queue[u] = False
        du = dist[u]
        for v, weight, edge in adj.get(u, ()):
            if du + weight < dist[v] - 1e-12:
                dist[v] = du + weight
                pred[v] = u
                pred_edge[v] = edge
                relax_count += 1
                if not in_queue[v]:
                    queue.append(v)
                    in_queue[v] = True
                if relax_count % check_interval == 0:
                    cycle = _find_predecessor_cycle(nodes, pred, pred_edge)
                    if cycle is not None:
                        return _refine_shortest_cycle(cycle, adj)
    cycle = _find_predecessor_cycle(nodes, pred, pred_edge)
    return _refine_shortest_cycle(cycle, adj) if cycle is not None else None


def _build_best_adjacency(
    edges: list[EconomyEdge],
) -> tuple[dict[str, list[tuple[str, float, EconomyEdge]]], list[str]]:
    best_pair: dict[tuple[str, str], EconomyEdge] = {}
    node_set: set[str] = set()
    for edge in edges:
        if edge.rate <= 0.0 or not math.isfinite(edge.rate):
            continue
        node_set.add(edge.src)
        node_set.add(edge.dst)
        pair = (edge.src, edge.dst)
        prev = best_pair.get(pair)
        if prev is None or edge.rate > prev.rate:
            best_pair[pair] = edge
    adj: dict[str, list[tuple[str, float, EconomyEdge]]] = {}
    for (src, dst), edge in best_pair.items():
        adj.setdefault(src, []).append((dst, -math.log(edge.rate), edge))
    return adj, sorted(node_set)


def _find_predecessor_cycle(
    nodes: list[str],
    pred: dict[str, str | None],
    pred_edge: dict[str, EconomyEdge | None],
) -> list[EconomyEdge] | None:
    visited: dict[str, int] = {}
    token = 0
    for start in nodes:
        if start in visited:
            continue
        token += 1
        cur: str | None = start
        while cur is not None and cur not in visited:
            visited[cur] = token
            cur = pred[cur]
        if cur is not None and visited.get(cur) == token:
            cycle = _extract_cycle_edges(cur, pred, pred_edge)
            if cycle and _cycle_product(cycle) > 1.0 + 1e-9:
                return cycle
    return None


def _extract_cycle_edges(
    anchor: str,
    pred: dict[str, str | None],
    pred_edge: dict[str, EconomyEdge | None],
) -> list[EconomyEdge]:
    rev_edges: list[EconomyEdge] = []
    cur = anchor
    for _ in range(len(pred) + 1):
        edge = pred_edge[cur]
        parent = pred[cur]
        if edge is None or parent is None:
            return []
        rev_edges.append(edge)
        cur = parent
        if cur == anchor:
            rev_edges.reverse()
            return rev_edges
    return []


def _refine_shortest_cycle(
    raw_cycle: list[EconomyEdge],
    adj: dict[str, list[tuple[str, float, EconomyEdge]]],
) -> list[EconomyEdge]:
    max_len = len(raw_cycle)
    if max_len <= 2:
        return _rotate_cycle(raw_cycle)
    candidates = [e.src for e in raw_cycle]
    if "GOLD" in candidates:
        candidates = ["GOLD"] + [n for n in candidates if n != "GOLD"]
    best_cycle = raw_cycle
    best_prod = _cycle_product(raw_cycle)
    for start in candidates[: min(len(candidates), 12)]:
        found = _shortest_positive_cycle_from(start, adj, len(best_cycle))
        if found is None:
            continue
        prod = _cycle_product(found)
        if len(found) < len(best_cycle) or (len(found) == len(best_cycle) and prod > best_prod + 1e-12):
            best_cycle = found
            best_prod = prod
    return _rotate_cycle(best_cycle)


def _shortest_positive_cycle_from(
    start: str,
    adj: dict[str, list[tuple[str, float, EconomyEdge]]],
    max_depth: int,
) -> list[EconomyEdge] | None:
    frontier: dict[str, tuple[float, list[EconomyEdge]]] = {start: (1.0, [])}
    for _ in range(1, max_depth + 1):
        nxt: dict[str, tuple[float, list[EconomyEdge]]] = {}
        for u, (rate_u, path_u) in frontier.items():
            for v, _, edge in adj.get(u, ()):
                cand_rate = rate_u * edge.rate
                prev = nxt.get(v)
                if prev is None or cand_rate > prev[0]:
                    nxt[v] = (cand_rate, path_u + [edge])
        hit = nxt.get(start)
        if hit is not None and hit[0] > 1.0 + 1e-9:
            return hit[1]
        frontier = nxt
        if not frontier:
            break
    return None


def _rotate_cycle(cycle: list[EconomyEdge]) -> list[EconomyEdge]:
    for idx, edge in enumerate(cycle):
        if edge.src == "GOLD":
            return cycle[idx:] + cycle[:idx]
    for idx, edge in enumerate(cycle):
        if edge.base_gold > 0.0:
            return cycle[idx:] + cycle[:idx]
    min_idx = min(range(len(cycle)), key=lambda i: cycle[i].src)
    return cycle[min_idx:] + cycle[:min_idx]


def _cycle_product(cycle: list[EconomyEdge]) -> float:
    return math.prod(edge.rate for edge in cycle)


def _build_spfa_finding(cycle: list[EconomyEdge]) -> ArbitrageFinding:
    prod = _cycle_product(cycle)
    net_roi = prod - 1.0
    first = cycle[0]
    if first.base_gold > 0.0:
        base_gold = first.base_gold
    elif first.src == "GOLD" and first.rate > 0.0:
        base_gold = 1.0 / first.rate
    else:
        base_gold = 1.0
    unit_net_gold = base_gold * net_roi
    channels = sorted({e.channel for e in cycle})
    primary_channel = channels[0] if len(channels) == 1 else "multi_channel"
    table_keys = sorted({e.table_key for e in cycle if e.table_key})
    steps = [
        {
            "step": i + 1,
            "from": e.src,
            "to": e.dst,
            "rate": e.rate,
            "fee": e.fee,
            "channel": e.channel,
            "table_key": e.table_key,
            "description": e.description or f"{e.src} -> {e.dst} (x{e.rate:.6g})",
        }
        for i, e in enumerate(cycle)
    ]
    repairs = _build_cycle_repairs(cycle, prod, unit_net_gold, primary_channel)
    return ArbitrageFinding(
        id=f"spfa_{primary_channel}_{len(cycle)}hop",
        detector="spfa_cycle",
        channel=primary_channel,
        steps=steps,
        net_roi=net_roi,
        unit_cycle_net_gold=unit_net_gold,
        affected_table_keys=table_keys,
        repair_suggestions=repairs,
    )


def _build_cycle_repairs(
    cycle: list[EconomyEdge], prod: float, unit_net_gold: float, primary_channel: str
) -> list[dict[str, object]]:
    repairs: list[dict[str, object]] = []
    scale_cap = 1.0 / prod
    if primary_channel == "cash_exchange":
        repairs.append(
            {
                "action": "enforce_min_fee_floor",
                "target_key": cycle[0].table_key or "P12CashExchange:GoldDia",
                "min_fee_gold": max(1, math.ceil(unit_net_gold)),
                "reason": "Prevent fee truncation to 0 on small lots; enforce max(1, floor(fee)).",
            }
        )
    elif primary_channel == "buyback":
        repairs.append(
            {
                "action": "raise_buyback_ratio",
                "target_key": cycle[0].table_key or "BuyBackService:PriceRatio",
                "min_buyback_ratio": 1.0,
                "reason": "Buyback price must be >= NPC sell price (ratio >= 1.0).",
            }
        )
    else:
        repairs.append(
            {
                "action": "adjust_price_or_output_multiplier",
                "target_key": cycle[-1].table_key or cycle[0].table_key,
                "max_rate_multiplier": round(scale_cap, 8),
                "min_additional_fee_gold": round(unit_net_gold, 6),
                "reason": f"Cycle product {prod:.6f} > 1; scale payout by <= {scale_cap:.6f} or add >= {unit_net_gold:.4f} gold fee.",
            }
        )
    return repairs


def _detect_hypergraph_finding(actions: list[HyperAction]) -> ArbitrageFinding | None:
    if not actions:
        return None
    asset_set: set[str] = set()
    dict_actions: list[dict[str, object]] = []
    for act in actions:
        asset_set.update(act.inputs)
        asset_set.update(act.outputs)
        dict_actions.append(
            {"name": act.name, "inputs": act.inputs, "outputs": act.outputs, "fee": act.fee, "channel": act.channel, "table_key": act.table_key}
        )
    result = solve_hypergraph_arbitrage(sorted(asset_set), dict_actions, gold_asset="GOLD")
    return _build_lp_finding(actions, result) if result.arbitrage_found else None


def _build_lp_finding(actions: list[HyperAction], result: object) -> ArbitrageFinding:
    steps = []
    table_keys: set[str] = set()
    channels: set[str] = set()
    for step_idx, (act_idx, qty) in enumerate(result.active_actions, 1):
        act = actions[act_idx]
        if act.table_key:
            table_keys.add(act.table_key)
        channels.add(act.channel)
        steps.append(
            {
                "step": step_idx, "action": act.name, "count": round(qty, 8),
                "inputs": act.inputs, "outputs": act.outputs, "fee": act.fee,
                "channel": act.channel, "table_key": act.table_key,
                "description": act.description or act.name,
            }
        )
    primary = "enhancement" if "enhancement" in channels else (sorted(channels)[0] if len(channels) == 1 else "multi_material_lp")
    sorted_keys = sorted(table_keys)
    repairs = [{
        "action": "increase_recipe_or_process_fee",
        "target_key": sorted_keys[0] if sorted_keys else "Hypergraph:Recipe",
        "min_additional_fee_gold": round(result.unit_cycle_net_gold, 6),
        "max_output_value_multiplier": round(1.0 / (1.0 + result.net_roi), 8),
        "reason": f"Hypergraph LP positive net gold +{result.unit_cycle_net_gold:.4f} (ROI {result.net_roi * 100:.4f}%); raise fee or trim output value.",
    }]
    return ArbitrageFinding(
        id=f"lp_{primary}_{len(steps)}act", detector="hypergraph_lp", channel=primary,
        steps=steps, net_roi=result.net_roi, unit_cycle_net_gold=result.unit_cycle_net_gold,
        affected_table_keys=sorted_keys, repair_suggestions=repairs,
        shadow_prices={k: round(v, 8) for k, v in result.shadow_prices.items()},
    )


def scan_economy(spec: EconomySpec) -> dict[str, object]:
    """Run both directed SPFA and hypergraph LP arbitrage detectors on an EconomySpec."""
    t0 = time.perf_counter()
    findings: list[ArbitrageFinding] = []
    spfa_cycle = detect_spfa_arbitrage(spec.edges)
    if spfa_cycle is not None:
        findings.append(_build_spfa_finding(spfa_cycle))
    lp_finding = _detect_hypergraph_finding(spec.hyper_actions)
    if lp_finding is not None:
        findings.append(lp_finding)
    elapsed = time.perf_counter() - t0
    node_set = {e.src for e in spec.edges} | {e.dst for e in spec.edges}
    for act in spec.hyper_actions:
        node_set.update(act.inputs)
        node_set.update(act.outputs)
    return {
        "spec_name": spec.name, "status": "ARBITRAGE_DETECTED" if findings else "CLEAN",
        "elapsed_seconds": round(elapsed, 6), "node_count": len(node_set),
        "edge_count": len(spec.edges), "hyperedge_count": len(spec.hyper_actions),
        "channels_covered": list(spec.channels_present), "arbitrage_count": len(findings),
        "arbitrages": [asdict(f) for f in findings],
    }


def build_repo_economy_spec(
    rules: ExtractedEconomyRules,
    sqlite_data: dict[str, list[dict[str, object]]] | None = None,
    xml_recipes: list[dict[str, object]] | None = None,
) -> EconomySpec:
    """Build a multi-channel EconomySpec from extracted repo Lua/Java rules + optional SDB/XML."""
    edges: list[EconomyEdge] = []
    hyper_actions: list[HyperAction] = []
    for lv in (1, 15, 30, 50, 64, 65, 70, 72, 75):
        for grade in ("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY"):
            item_id = f"Equip_Lv{lv}_{grade}"
            sell = max(1, rules.get_sell_price(lv, grade, "EQUIPMENT"))
            buy = max(sell * 4, rules.solo_sell_price(lv, grade, "EQUIPMENT") * 5)
            edges.append(EconomyEdge("GOLD", item_id, 1.0 / buy, 0.0, "npc_shop_buy_sell", f"ItemInfo:{item_id}", f"Buy {item_id} for {buy}g", float(buy)))
            edges.append(EconomyEdge(item_id, "GOLD", float(sell), 0.0, "npc_shop_buy_sell", f"GetPrice.lua:Lv{lv}:{grade}", f"Sell {item_id} for {sell}g"))
            edges.append(EconomyEdge("GOLD", item_id, 1.0 / max(1, int(sell * rules.buyback_price_ratio)), 0.0, "buyback", f"BuyBackService:{item_id}", f"Buyback {item_id}", float(sell)))
            dis_fee = rules.get_disassemble_fee(item_id, lv, grade)
            outputs = dict(rules.disassemble_output_distribution(item_id, lv, grade, "MAIN_WEAPON"))
            outputs[rules.solo_guaranteed_stone_id] = float(rules.solo_guaranteed_stone_qty)
            hyper_actions.append(HyperAction(f"disassemble_{item_id}", {item_id: 1.0}, outputs, float(dis_fee), "disassembly", f"GetDisassembleOutputId:{item_id}"))
    _append_channel_baselines(edges, hyper_actions, rules)
    _append_optional_data(edges, hyper_actions, sqlite_data, xml_recipes, rules=rules)
    return EconomySpec("repo_baseline_economy", edges, hyper_actions, list(ALL_CHANNELS))


def _append_channel_baselines(
    edges: list[EconomyEdge], hyper_actions: list[HyperAction], rules: ExtractedEconomyRules
) -> None:
    _, enh_gold = rules.solo_enhance_expected_cost(70, 3)
    hyper_actions.append(HyperAction("enhance_solo_lv70_to_p3", {"Equip_Lv70_LEGENDARY": 1.0}, {"Equip_Lv70_LEGENDARY_P3": 1.0}, enh_gold, "enhancement", "EnhancementChain:Lv70:0->3"))
    hyper_actions.append(HyperAction("direct_purchase_starter_pack", {"GOLD": 10000.0}, {"Equip_Lv65_HIGH": 1.0}, 0.0, "direct_purchase", "DirectPurchaseDao:StarterPack"))
    edges.append(EconomyEdge("GOLD", "DIA", 0.0095, 1.0, "cash_exchange", "P12CashExchange:GoldToDia", "Buy DIA with 5% spread", 1000.0))
    edges.append(EconomyEdge("DIA", "GOLD", 100.0, 1.0, "cash_exchange", "P12CashExchange:DiaToGold", "Sell DIA to GOLD", 10.0))


def _safe_float(raw: object) -> float | None:
    if raw is None or isinstance(raw, bool):
        return None
    try:
        val = float(raw)
    except (TypeError, ValueError):
        return None
    return val if math.isfinite(val) else None


def _is_truthy_flag(raw: object) -> bool:
    if isinstance(raw, bool):
        return raw
    if isinstance(raw, (int, float)):
        return raw != 0
    return str(raw or "").strip().lower() in ("1", "true", "yes")


def _parse_qty_range(raw: object) -> float | None:
    if raw is None or isinstance(raw, bool):
        return None
    if isinstance(raw, (int, float)):
        val = float(raw)
        return val if math.isfinite(val) and val > 0.0 else None
    text = str(raw).strip()
    if not text:
        return None
    tuple_m = re.fullmatch(r"\(\s*([0-9]+(?:\.[0-9]+)?)\s*,\s*([0-9]+(?:\.[0-9]+)?)\s*\)", text)
    if tuple_m:
        lo, hi = float(tuple_m.group(1)), float(tuple_m.group(2))
        return (lo + hi) / 2.0 if hi >= lo and (lo + hi) > 0.0 else None
    range_m = re.fullmatch(r"([0-9]+(?:\.[0-9]+)?)\s*[~-]\s*([0-9]+(?:\.[0-9]+)?)", text)
    if range_m:
        lo, hi = float(range_m.group(1)), float(range_m.group(2))
        return (lo + hi) / 2.0 if hi >= lo and (lo + hi) > 0.0 else None
    single_m = re.fullmatch(r"([0-9]+(?:\.[0-9]+)?)", text)
    if single_m:
        val = float(single_m.group(1))
        return val if math.isfinite(val) and val > 0.0 else None
    return None


def _append_sqlite_items(
    edges: list[EconomyEdge],
    hyper_actions: list[HyperAction],
    item_rows: list[dict[str, object]],
) -> dict[str, tuple[int, str]]:
    item_meta: dict[str, tuple[int, str]] = {}
    for row in item_rows:
        item_id = str(row.get("Id") or "").strip()
        if not item_id:
            continue
        lv_val = _safe_float(row.get("ItemLevel"))
        item_lv = max(1, int(lv_val)) if lv_val is not None else 1
        grade = str(row.get("Grade") or "LOW").strip() or "LOW"
        item_meta[item_id] = (item_lv, grade)
        buy = _safe_float(row.get("BuyPrice"))
        sell = _safe_float(row.get("SellPrice"))
        if buy is not None and buy > 0.0:
            edges.append(EconomyEdge("GOLD", item_id, 1.0 / buy, 0.0, "npc_shop_buy_sell", f"ItemInfo:{item_id}", base_gold=buy))
            hyper_actions.append(HyperAction(f"buy_{item_id}", {"GOLD": buy}, {item_id: 1.0}, 0.0, "npc_shop_buy_sell", f"ItemInfo:{item_id}"))
        if sell is not None and sell > 0.0:
            edges.append(EconomyEdge(item_id, "GOLD", sell, 0.0, "npc_shop_buy_sell", f"ItemInfo:{item_id}"))
            hyper_actions.append(HyperAction(f"sell_{item_id}", {item_id: 1.0}, {"GOLD": sell}, 0.0, "npc_shop_buy_sell", f"ItemInfo:{item_id}"))
    return item_meta


def _append_sqlite_disassembly(
    hyper_actions: list[HyperAction],
    disassembly_rows: list[dict[str, object]],
    item_meta: dict[str, tuple[int, str]],
    rules: ExtractedEconomyRules | None,
) -> None:
    grouped: dict[str, dict[str, float]] = {}
    for row in disassembly_rows:
        recipe_key = str(row.get("recipe_key") or "").strip()
        out_item = str(row.get("output_item") or "").strip()
        qty = _parse_qty_range(row.get("qty_range"))
        if not recipe_key or not out_item or qty is None:
            _LOGGER.warning("Skipping invalid SQLite disassembly row: %r", row)
            continue
        outputs = grouped.setdefault(recipe_key, {})
        outputs[out_item] = outputs.get(out_item, 0.0) + qty
    for recipe_key, outputs in grouped.items():
        item_lv, grade = item_meta.get(recipe_key, (1, "LOW"))
        fee = float(rules.get_disassemble_fee(recipe_key, item_lv, grade)) if rules is not None else 1.0
        hyper_actions.append(
            HyperAction(
                f"disassemble_sdb_{recipe_key}",
                {recipe_key: 1.0},
                outputs,
                max(1.0, fee),
                "disassembly",
                f"ItemDisassemblyInfo:{recipe_key}",
            )
        )


def _append_sqlite_direct_purchase(
    edges: list[EconomyEdge],
    hyper_actions: list[HyperAction],
    dp_rows: list[dict[str, object]],
) -> None:
    for row in dp_rows:
        oid = row.get("oid_product")
        product_id = str(row.get("product_id") or "").strip()
        item_count = _safe_float(row.get("item_count"))
        discount = _safe_float(row.get("discount_price"))
        base_price = _safe_float(row.get("price"))
        effective_price = discount if (discount is not None and discount > 0.0) else base_price
        if not product_id or item_count is None or item_count <= 0.0 or effective_price is None or effective_price <= 0.0:
            _LOGGER.warning("Skipping invalid SQLite direct_purchase row: %r", row)
            continue
        unit_price = effective_price / item_count
        rate = item_count / effective_price
        table_key = f"direct_purchase_product:{oid}"
        if _is_truthy_flag(row.get("is_gold_usable")):
            desc = f"Direct purchase {item_count:g}x {product_id} for {effective_price:g} GOLD"
            edges.append(EconomyEdge("GOLD", product_id, rate, 0.0, "direct_purchase", table_key, desc, base_gold=unit_price))
            hyper_actions.append(HyperAction(f"direct_purchase_gold_{oid}", {"GOLD": effective_price}, {product_id: item_count}, 0.0, "direct_purchase", table_key, desc))
        if _is_truthy_flag(row.get("is_cash_usable")):
            desc = f"Direct purchase {item_count:g}x {product_id} for {effective_price:g} DIA"
            edges.append(EconomyEdge("DIA", product_id, rate, 0.0, "direct_purchase", table_key, desc))
            hyper_actions.append(HyperAction(f"direct_purchase_dia_{oid}", {"DIA": effective_price}, {product_id: item_count}, 0.0, "direct_purchase", table_key, desc))


def _append_optional_data(
    edges: list[EconomyEdge],
    hyper_actions: list[HyperAction],
    sqlite_data: dict[str, list[dict[str, object]]] | None,
    xml_recipes: list[dict[str, object]] | None,
    rules: ExtractedEconomyRules | None = None,
) -> None:
    if sqlite_data:
        item_meta = _append_sqlite_items(edges, hyper_actions, sqlite_data.get("items", []))
        _append_sqlite_disassembly(hyper_actions, sqlite_data.get("disassembly", []), item_meta, rules)
        _append_sqlite_direct_purchase(edges, hyper_actions, sqlite_data.get("direct_purchase", []))
    if xml_recipes:
        for rec in xml_recipes:
            mats = {str(k): float(v) for k, v in rec.get("materials", {}).items()}
            out_item = str(rec.get("output_item", ""))
            if mats and out_item:
                hyper_actions.append(HyperAction(f"craft_{rec.get('shop')}_{rec.get('recipe_id')}", mats, {out_item: float(rec.get("output_count", 1))}, float(rec.get("required_gold", 0)), "crafting", f"ShopInfo:{rec.get('shop')}:Recipe_{rec.get('recipe_id')}"))


def audit_server_economy(
    repo_root: str | Path = ".",
    sqlite_db: str | Path | None = None,
    xml_dir: str | Path | None = None,
) -> dict[str, object]:
    """Run an end-to-end economy arbitrage audit against repo rules + optional SQLite/XML data."""
    rules = extract_economy_rules(repo_root)
    sqlite_data = load_optional_sqlite(sqlite_db) if sqlite_db else None
    xml_recipes = load_optional_xml_dir(xml_dir) if xml_dir else None
    return scan_economy(build_repo_economy_spec(rules, sqlite_data, xml_recipes))


def run_cli(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L113 Offline Server-Wide Economy Arbitrage Cycle Finder")
    parser.add_argument("--repo-root", default=".", help="Path to kritika_zero repository root")
    parser.add_argument("--sqlite-db", default=None, help="Optional path to external SDB SQLite database")
    parser.add_argument("--xml-dir", default=None, help="Optional path to Common/Database XML directory")
    parser.add_argument("--json-out", default="/tmp/l113_report.json", help="Output JSON report path")
    parser.add_argument("--quiet", action="store_true", help="Suppress stdout summary")
    args = parser.parse_args(argv)

    t0 = time.perf_counter()
    rules = extract_economy_rules(args.repo_root)
    sqlite_data = load_optional_sqlite(args.sqlite_db) if args.sqlite_db else None
    xml_recipes = load_optional_xml_dir(args.xml_dir) if args.xml_dir else None
    scan_report = scan_economy(build_repo_economy_spec(rules, sqlite_data, xml_recipes))
    extracted_count = sum(1 for s in rules.sources if s.extracted)
    report = {
        "summary": {
            "status": scan_report["status"], "elapsed_seconds": round(time.perf_counter() - t0, 6),
            "node_count": scan_report["node_count"], "edge_count": scan_report["edge_count"],
            "hyperedge_count": scan_report["hyperedge_count"], "arbitrage_count": scan_report["arbitrage_count"],
            "channels_covered": scan_report["channels_covered"],
            "extracted_sources_count": extracted_count, "total_required_sources": len(rules.sources),
        },
        "extracted_sources": [asdict(s) for s in rules.sources],
        "auxiliary_sources": [asdict(s) for s in rules.auxiliary_sources],
        "arbitrages": scan_report["arbitrages"],
    }
    out_path = Path(args.json_out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    if not args.quiet:
        print(f"[l113] status={report['summary']['status']} sources={extracted_count}/{len(rules.sources)} channels={len(scan_report['channels_covered'])}/7 arbitrages={scan_report['arbitrage_count']} elapsed={report['summary']['elapsed_seconds']:.4f}s out={out_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(run_cli())
