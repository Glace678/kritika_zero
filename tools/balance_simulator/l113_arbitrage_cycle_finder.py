# 【模块职责】基于有理数堆叠单价与离散小额手续费舍入审计层，通过负权环求解检出套利环。
# 【上游入口与下游输出】消费 l113_formula_extractor 双轨定价与商店/交易边，输出最短套利环及受影响配置主键。
# 【线程模型与不变量】纯内存无状态图求解；所有单价与净收益率使用 Fraction 精确算术，避免整数除法截断偏差。
# 【安全修改指南（供人类与轻量 AI 阅读）】变更边展开或负权环逻辑后须运行 test_l113_arbitrage_cycle_finder.py 全量验证。

from __future__ import annotations

from dataclasses import dataclass
from fractions import Fraction
import math
from pathlib import Path
import sys
from typing import Any, Literal, Sequence

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from l113_formula_extractor import DualTrackFormulaEvaluator, PricingMode

FeeRounding = Literal["floor", "floor_min_1", "ceil", "none"]
FeeBasis = Literal["output", "input"]
AuditCategory = Literal["fee_rounding_to_zero", "price_spread_arbitrage"]


@dataclass(frozen=True)
class ShopOffer:
    """NPC 商店商品报价条目（对应 SellItem 或 p12_content_shop_item）。"""

    config_key: str
    item_id: str
    buy_gold: int
    stack_count: int = 1
    explicit_sell_price: int | None = None
    can_sell: bool = True
    level: int = 1
    grade: str = "LOW"
    category: str = "COMMON"


@dataclass(frozen=True)
class DiscreteTradeSpec:
    """带百分比或按件取整手续费的交易/兑换边定义。"""

    from_asset: str
    to_asset: str
    gross_rate: Fraction
    fee_rate: Fraction
    config_key: str
    min_batch: int = 1
    max_probe_batch: int = 10
    fee_rounding: FeeRounding = "floor"
    fee_basis: FeeBasis = "output"
    flat_fee: Fraction = Fraction(0)


@dataclass(frozen=True)
class ExchangeEdge:
    """有向资产兑换边（采用精确有理数汇率）。"""

    from_asset: str
    to_asset: str
    rate: Fraction
    config_key: str
    edge_kind: str = "exchange"
    batch_size: int = 1
    zero_fee_triggered: bool = False
    fee_rate: Fraction = Fraction(0)


@dataclass(frozen=True)
class ArbitrageCycle:
    """检测到的套利简单环及精确收益率信息。"""

    nodes: tuple[str, ...]
    edges: tuple[ExchangeEdge, ...]
    hop_count: int
    gross_multiplier: Fraction
    net_return: Fraction
    net_return_float: float
    affected_config_keys: tuple[str, ...]
    uses_zero_fee_rounding: bool
    audit_category: AuditCategory


def exact_unit_buy_price(buy_gold: int, stack_count: int) -> Fraction:
    """使用有理数计算堆叠商品精确单价，避免整数除法截断偏差。"""
    if buy_gold <= 0 or stack_count <= 0:
        raise ValueError("buy_gold 与 stack_count 必须为正整数")
    return Fraction(buy_gold, stack_count)


def legacy_truncated_unit_buy_price(buy_gold: int, stack_count: int) -> int:
    """复刻 P12ContentCatalogDao/P12MarketAudit 的整数除法截断单价用于对照审计。"""
    if buy_gold <= 0 or stack_count <= 0:
        raise ValueError("buy_gold 与 stack_count 必须为正整数")
    return buy_gold // stack_count


def _compute_rounded_fee(raw_fee: Fraction, rounding: FeeRounding) -> Fraction:
    if rounding == "none":
        return raw_fee
    if rounding == "floor":
        return Fraction(math.floor(raw_fee), 1)
    if rounding == "floor_min_1":
        if raw_fee <= 0:
            return Fraction(0, 1)
        return Fraction(max(1, math.floor(raw_fee)), 1)
    if rounding == "ceil":
        return Fraction(math.ceil(raw_fee), 1)
    raise ValueError(f"不支持的手续费取整模式: {rounding}")


def _evaluate_batch_edge(spec: DiscreteTradeSpec, batch_q: int) -> ExchangeEdge | None:
    gross_output = spec.gross_rate * batch_q
    fee_base = gross_output if spec.fee_basis == "output" else Fraction(batch_q, 1)
    raw_fee = spec.fee_rate * fee_base
    rounded_fee = _compute_rounded_fee(raw_fee, spec.fee_rounding)
    if spec.fee_basis == "output":
        net_output = gross_output - rounded_fee - spec.flat_fee
        effective_input = Fraction(batch_q, 1)
    else:
        net_output = gross_output
        effective_input = Fraction(batch_q, 1) + rounded_fee + spec.flat_fee
    if net_output <= 0 or effective_input <= 0:
        return None
    zero_triggered = spec.fee_rate > 0 and rounded_fee == 0
    kind = "zero_fee_rounding" if zero_triggered else "discrete_fee_exchange"
    return ExchangeEdge(
        from_asset=spec.from_asset,
        to_asset=spec.to_asset,
        rate=net_output / effective_input,
        config_key=spec.config_key,
        edge_kind=kind,
        batch_size=batch_q,
        zero_fee_triggered=zero_triggered,
        fee_rate=spec.fee_rate,
    )


def expand_discrete_fee_edges(spec: DiscreteTradeSpec) -> list[ExchangeEdge]:
    """在最小交易批量 q=min_batch..max_probe_batch 上展开离散边并捕捉零手续费边。"""
    if spec.gross_rate <= 0:
        raise ValueError("gross_rate 必须为正数")
    if spec.fee_rate < 0:
        raise ValueError("fee_rate 不能为负数")
    if spec.min_batch <= 0 or spec.max_probe_batch < spec.min_batch:
        raise ValueError("批量探测区间非法")
    edges: list[ExchangeEdge] = []
    seen_keys: set[tuple[Fraction, bool]] = set()
    for batch_q in range(spec.min_batch, spec.max_probe_batch + 1):
        edge = _evaluate_batch_edge(spec, batch_q)
        if edge is None:
            continue
        dedup_key = (edge.rate, edge.zero_fee_triggered)
        if dedup_key not in seen_keys:
            seen_keys.add(dedup_key)
            edges.append(edge)
    return edges


def build_continuous_fee_edge(spec: DiscreteTradeSpec) -> ExchangeEdge | None:
    """构建连续大额平均费率边（用于与离散小额边对照，验证大额近似是否漏检）。"""
    if spec.fee_basis == "output":
        net_rate = spec.gross_rate * (Fraction(1, 1) - spec.fee_rate)
    else:
        net_rate = spec.gross_rate / (Fraction(1, 1) + spec.fee_rate)
    if net_rate <= 0:
        return None
    return ExchangeEdge(
        from_asset=spec.from_asset,
        to_asset=spec.to_asset,
        rate=net_rate,
        config_key=spec.config_key,
        edge_kind="continuous_exchange",
        batch_size=spec.max_probe_batch,
        zero_fee_triggered=False,
        fee_rate=spec.fee_rate,
    )


def _resolve_offer_sell_price(
    offer: ShopOffer,
    evaluator: DualTrackFormulaEvaluator,
    mode: PricingMode,
) -> int | None:
    if not offer.can_sell:
        return None
    if offer.explicit_sell_price is not None and offer.explicit_sell_price > 0:
        return offer.explicit_sell_price
    if mode == "solo" and (offer.explicit_sell_price is None or offer.explicit_sell_price < 0):
        fallback = evaluator.get_sell_price(offer.level, offer.grade, offer.category, mode="solo")
        return fallback if fallback > 0 else None
    return None


def build_shop_edges(
    offers: Sequence[ShopOffer],
    evaluator: DualTrackFormulaEvaluator,
    mode: PricingMode = "vanilla",
) -> list[ExchangeEdge]:
    """根据双轨定价与有理数堆叠单价构建商店买卖边。"""
    edges: list[ExchangeEdge] = []
    for offer in offers:
        if offer.buy_gold <= 0 or offer.stack_count <= 0:
            continue
        unit_buy = exact_unit_buy_price(offer.buy_gold, offer.stack_count)
        asset_node = f"ITEM:{offer.item_id}"
        edges.append(
            ExchangeEdge(
                from_asset="GOLD",
                to_asset=asset_node,
                rate=Fraction(1, 1) / unit_buy,
                config_key=offer.config_key,
                edge_kind="shop_buy",
                batch_size=offer.stack_count,
            )
        )
        sell_price = _resolve_offer_sell_price(offer, evaluator, mode)
        if sell_price is not None:
            edges.append(
                ExchangeEdge(
                    from_asset=asset_node,
                    to_asset="GOLD",
                    rate=Fraction(sell_price, 1),
                    config_key=offer.config_key,
                    edge_kind=f"shop_sell_{mode}",
                    batch_size=1,
                )
            )
    return edges


def _edge_dominance_key(edge: ExchangeEdge) -> tuple[Fraction, int, int, str]:
    return (edge.rate, 1 if edge.zero_fee_triggered else 0, -edge.batch_size, edge.config_key)


def _select_dominating_edges(edges: Sequence[ExchangeEdge]) -> list[ExchangeEdge]:
    best: dict[tuple[str, str], ExchangeEdge] = {}
    for edge in edges:
        if edge.rate <= 0:
            raise ValueError(f"汇率必须为正数: {edge}")
        pair = (edge.from_asset, edge.to_asset)
        current = best.get(pair)
        if current is None or _edge_dominance_key(edge) > _edge_dominance_key(current):
            best[pair] = edge
    return list(best.values())


def _bellman_ford_negative_nodes(
    edges: Sequence[ExchangeEdge], epsilon: float = 1e-12
) -> set[str]:
    nodes: set[str] = set()
    weighted: list[tuple[str, str, float]] = []
    for edge in edges:
        nodes.add(edge.from_asset)
        nodes.add(edge.to_asset)
        weighted.append((edge.from_asset, edge.to_asset, -math.log(float(edge.rate))))
    dist = {node: 0.0 for node in nodes}
    for _ in range(max(0, len(nodes) - 1)):
        improved = False
        for src, dst, weight in weighted:
            candidate = dist[src] + weight
            if candidate < dist[dst] - epsilon:
                dist[dst] = candidate
                improved = True
        if not improved:
            return set()
    negative_nodes: set[str] = set()
    for src, dst, weight in weighted:
        if dist[src] + weight < dist[dst] - epsilon:
            negative_nodes.add(src)
            negative_nodes.add(dst)
    return negative_nodes


def _canonicalize_cycle(cycle_edges: Sequence[ExchangeEdge]) -> tuple[ExchangeEdge, ...]:
    keys = [(edge.from_asset, edge.to_asset, edge.config_key) for edge in cycle_edges]
    min_idx = min(range(len(keys)), key=keys.__getitem__)
    return tuple(cycle_edges[min_idx:]) + tuple(cycle_edges[:min_idx])


def _build_cycle_record(cycle_edges: tuple[ExchangeEdge, ...]) -> ArbitrageCycle:
    multiplier = Fraction(1, 1)
    for edge in cycle_edges:
        multiplier *= edge.rate
    net_return = multiplier - Fraction(1, 1)
    nodes = tuple(edge.from_asset for edge in cycle_edges) + (cycle_edges[0].from_asset,)
    config_keys = tuple(dict.fromkeys(edge.config_key for edge in cycle_edges if edge.config_key))
    zero_fee = any(edge.zero_fee_triggered for edge in cycle_edges)
    category: AuditCategory = (
        "fee_rounding_to_zero" if zero_fee else "price_spread_arbitrage"
    )
    return ArbitrageCycle(
        nodes=nodes,
        edges=cycle_edges,
        hop_count=len(cycle_edges),
        gross_multiplier=multiplier,
        net_return=net_return,
        net_return_float=float(net_return),
        affected_config_keys=config_keys,
        uses_zero_fee_rounding=zero_fee,
        audit_category=category,
    )


def _advance_frontier_state(
    start: str,
    node: str,
    visited: frozenset[str],
    mult: Fraction,
    path: tuple[ExchangeEdge, ...],
    adjacency: dict[str, list[ExchangeEdge]],
    found: list[tuple[ExchangeEdge, ...]],
    next_frontier: dict[tuple[str, frozenset[str]], tuple[Fraction, tuple[ExchangeEdge, ...]]],
) -> None:
    for edge in adjacency.get(node, ()):
        new_mult = mult * edge.rate
        if edge.to_asset == start:
            if new_mult > Fraction(1, 1):
                found.append(path + (edge,))
            continue
        if edge.to_asset in visited or edge.to_asset < start:
            continue
        state = (edge.to_asset, visited | {edge.to_asset})
        prev = next_frontier.get(state)
        if prev is None or new_mult > prev[0]:
            next_frontier[state] = (new_mult, path + (edge,))


def _shortest_cycles_from_start(
    start: str,
    adjacency: dict[str, list[ExchangeEdge]],
    max_hops: int,
) -> list[tuple[ExchangeEdge, ...]]:
    frontier: dict[tuple[str, frozenset[str]], tuple[Fraction, tuple[ExchangeEdge, ...]]] = {
        (start, frozenset({start})): (Fraction(1, 1), ())
    }
    found: list[tuple[ExchangeEdge, ...]] = []
    for _ in range(max_hops):
        next_frontier: dict[
            tuple[str, frozenset[str]], tuple[Fraction, tuple[ExchangeEdge, ...]]
        ] = {}
        for (node, visited), (mult, path) in frontier.items():
            _advance_frontier_state(
                start, node, visited, mult, path, adjacency, found, next_frontier
            )
        if found:
            return found
        frontier = next_frontier
    return found


def find_arbitrage_cycles(
    edges: Sequence[ExchangeEdge], max_cycle_hops: int = 8
) -> list[ArbitrageCycle]:
    """执行 Bellman-Ford 负权环检测并提取按最短路径排序的精确套利环。"""
    if not edges:
        return []
    dominating = _select_dominating_edges(edges)
    if not _bellman_ford_negative_nodes(dominating):
        return []
    adjacency: dict[str, list[ExchangeEdge]] = {}
    nodes: set[str] = set()
    for edge in dominating:
        adjacency.setdefault(edge.from_asset, []).append(edge)
        nodes.add(edge.from_asset)
        nodes.add(edge.to_asset)
    hop_limit = max(2, min(max_cycle_hops, len(nodes)))
    unique_cycles: dict[tuple[ExchangeEdge, ...], ArbitrageCycle] = {}
    for start in sorted(nodes):
        for raw_cycle in _shortest_cycles_from_start(start, adjacency, hop_limit):
            canonical = _canonicalize_cycle(raw_cycle)
            if canonical not in unique_cycles:
                unique_cycles[canonical] = _build_cycle_record(canonical)
    return sorted(
        unique_cycles.values(),
        key=lambda item: (item.hop_count, -item.net_return, item.affected_config_keys),
    )


UNIFIED_CHANNELS = (
    "npc_trade",
    "buyback",
    "crafting",
    "disassemble",
    "enhance",
    "enchant_reforge",
    "direct_exchange",
)


def run_unified_audit(
    repo_root: str | Path = ".",
    sqlite_db: str | Path | None = None,
    xml_dir: str | Path | None = None,
    *,
    economy_spec: Any = None,
    economy_snapshot: Any = None,
    shop_offers: Sequence[ShopOffer] | None = None,
    discrete_specs: Sequence[DiscreteTradeSpec] | None = None,
    rational_edges: Sequence[ExchangeEdge] | None = None,
    pricing_mode: PricingMode = "vanilla",
) -> dict[str, Any]:
    """统一门面入口：同时编排 PR #1503、PR #1508 与 PR #1491 三引擎并去重汇总。"""
    from l113_unified_facade import run_unified_audit as _run_unified_audit

    return _run_unified_audit(
        repo_root=repo_root,
        sqlite_db=sqlite_db,
        xml_dir=xml_dir,
        economy_spec=economy_spec,
        economy_snapshot=economy_snapshot,
        shop_offers=shop_offers,
        discrete_specs=discrete_specs,
        rational_edges=rational_edges,
        pricing_mode=pricing_mode,
    )


def run_cli(argv: list[str] | None = None) -> int:
    """统一 L113 CLI 主入口，支持脚本直跑与 python3 -m 模块调用。"""
    from l113_unified_facade import run_cli as _run_cli

    return _run_cli(argv)


if __name__ == "__main__":
    raise SystemExit(run_cli())
