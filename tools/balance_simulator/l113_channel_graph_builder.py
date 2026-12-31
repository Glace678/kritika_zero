# 【模块职责】将 7 大游戏经济通道统一映射为对数汇率有向图与多输入/多输出超图矩阵，保留配置主键。
# 【上游入口与下游输出】接收 EconomySnapshot，调用 l113_enhance_markov，输出 ChannelGraph 供套利求解器消费。
# 【线程模型与不变量】无共享可变状态，每次构建返回不可变 ChannelGraph；单机分解必叠加 1 个 Event_Bind_EnhanceStone。
# 【安全修改指南】所有转换率必须忠实还原原版 Java/Lua 公式；新增通道后同步更新 test_l113_arbitrage_cycle_finder_pr1508。
"""Unified 7-channel directed graph and hypergraph builder for offline arbitrage auditing."""

from __future__ import annotations

from pathlib import Path
import sys
from typing import Any

_HERE = str(Path(__file__).resolve().parent)
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

from l113_channel_models import (
    CHANNEL_BUYBACK,
    CHANNEL_CRAFTING,
    CHANNEL_DIRECT_EXCHANGE,
    CHANNEL_DISASSEMBLE,
    CHANNEL_ENCHANT_REFORGE,
    CHANNEL_ENHANCE,
    CHANNEL_NPC_TRADE,
    NODE_GOLD,
    SOLO_DISASSEMBLE_BONUS_ITEM,
    BuyBackRule,
    CashExchangeTier,
    ChannelGraph,
    CraftRecipe,
    DirectPurchaseOffer,
    DisassembleRule,
    EconomySnapshot,
    EnchantReforgeRule,
    EnhancePlan,
    HyperEdge,
    NpcShopOffer,
    RateEdge,
    TableKeyRef,
    item_node,
)
from l113_enhance_markov import step_expectation


class _GraphAccumulator:
    """Internal mutable collector converted into an immutable ChannelGraph."""

    def __init__(self) -> None:
        self.nodes: set[str] = {NODE_GOLD}
        self.rate_edges: list[RateEdge] = []
        self.hyper_edges: list[HyperEdge] = []
        self.channels: set[str] = set()

    def add_rate(self, edge: RateEdge) -> None:
        if edge.rate <= 0.0:
            raise ValueError(f"Rate must be strictly positive on edge {edge.edge_id}")
        self.nodes.add(edge.from_node)
        self.nodes.add(edge.to_node)
        self.channels.add(edge.channel)
        self.rate_edges.append(edge)

    def add_hyper(self, edge: HyperEdge) -> None:
        self.nodes.update(edge.inputs.keys())
        self.nodes.update(edge.outputs.keys())
        self.channels.add(edge.channel)
        self.hyper_edges.append(edge)

    def add_paired(
        self,
        edge_id: str,
        src: str,
        dst: str,
        in_qty: float,
        out_qty: float,
        channel: str,
        action: str,
        table_key: TableKeyRef,
        metadata: dict[str, Any],
    ) -> None:
        """Emit matching single-in/single-out RateEdge and HyperEdge."""
        self.add_rate(
            RateEdge(
                edge_id=edge_id,
                from_node=src,
                to_node=dst,
                rate=out_qty / in_qty,
                channel=channel,
                action=action,
                table_key=table_key,
                metadata=metadata,
            )
        )
        self.add_hyper(
            HyperEdge(
                edge_id=edge_id,
                inputs={src: in_qty},
                outputs={dst: out_qty},
                channel=channel,
                action=action,
                table_key=table_key,
                metadata=metadata,
            )
        )

    def freeze(self) -> ChannelGraph:
        return ChannelGraph(
            nodes=tuple(sorted(self.nodes)),
            rate_edges=tuple(self.rate_edges),
            hyper_edges=tuple(self.hyper_edges),
            covered_channels=tuple(sorted(self.channels)),
        )


def _add_npc_offer(acc: _GraphAccumulator, offer: NpcShopOffer) -> None:
    node = item_node(offer.item_id)
    if offer.buy_gold > 0.0 and offer.stack_count > 0:
        buy_key = TableKeyRef("SellItem", f"{offer.shop_id}:{offer.offer_id}", CHANNEL_NPC_TRADE, offer.source_file)
        meta = {"buy_gold": float(offer.buy_gold), "stack_count": int(offer.stack_count), "item_id": offer.item_id}
        acc.add_paired(
            f"npc_buy:{offer.shop_id}:{offer.offer_id}",
            NODE_GOLD,
            node,
            float(offer.buy_gold),
            float(offer.stack_count),
            CHANNEL_NPC_TRADE,
            "npc_buy",
            buy_key,
            meta,
        )
    if offer.can_sell and offer.unit_sell_price > 0.0:
        sell_key = TableKeyRef("ItemInfo", offer.item_id, CHANNEL_NPC_TRADE, offer.source_file)
        meta = {"unit_sell_price": float(offer.unit_sell_price), "item_id": offer.item_id}
        acc.add_paired(
            f"npc_sell:{offer.offer_id}:{offer.item_id}",
            node,
            NODE_GOLD,
            1.0,
            float(offer.unit_sell_price),
            CHANNEL_NPC_TRADE,
            "npc_sell",
            sell_key,
            meta,
        )


def _add_buyback_rule(acc: _GraphAccumulator, rule: BuyBackRule) -> None:
    if rule.count <= 0 or rule.unit_sell_price <= 0.0 or rule.buyback_total_gold <= 0.0:
        return
    node = item_node(rule.item_id, rule.enhance_level)
    key = TableKeyRef(rule.table, f"{rule.vendor}:{rule.ticket_id}", CHANNEL_BUYBACK, rule.table)
    sold_total = float(rule.count) * float(rule.unit_sell_price)
    sell_meta = {"unit_sell_price": float(rule.unit_sell_price), "sold_total": sold_total, "count": rule.count}
    rebuy_meta = {"buyback_total_gold": float(rule.buyback_total_gold), "sold_total": sold_total, "count": rule.count}
    acc.add_paired(
        f"buyback_sell:{rule.vendor}:{rule.ticket_id}",
        node,
        NODE_GOLD,
        float(rule.count),
        sold_total,
        CHANNEL_BUYBACK,
        "buyback_sell",
        key,
        sell_meta,
    )
    acc.add_paired(
        f"buyback_restore:{rule.vendor}:{rule.ticket_id}",
        NODE_GOLD,
        node,
        float(rule.buyback_total_gold),
        float(rule.count),
        CHANNEL_BUYBACK,
        "buyback_restore",
        key,
        rebuy_meta,
    )


def _add_craft_recipe(acc: _GraphAccumulator, recipe: CraftRecipe) -> None:
    if recipe.output_count <= 0 or not recipe.required_items:
        return
    key = TableKeyRef("ShopInfo.CraftItems", f"{recipe.shop_id}:{recipe.recipe_id}", CHANNEL_CRAFTING, recipe.source_file)
    inputs: dict[str, float] = {}
    for mat_id, qty in recipe.required_items.items():
        if qty > 0:
            mat_node = item_node(mat_id)
            inputs[mat_node] = inputs.get(mat_node, 0.0) + float(qty)
    if recipe.required_gold > 0.0:
        inputs[NODE_GOLD] = float(recipe.required_gold)
    out_node = item_node(recipe.output_item_id)
    meta = {"required_gold": float(recipe.required_gold), "output_count": int(recipe.output_count)}
    edge_id = f"craft:{recipe.shop_id}:{recipe.recipe_id}"
    acc.add_hyper(
        HyperEdge(
            edge_id=edge_id,
            inputs=inputs,
            outputs={out_node: float(recipe.output_count)},
            channel=CHANNEL_CRAFTING,
            action="craft",
            table_key=key,
            fee_gold=float(recipe.required_gold),
            metadata=meta,
        )
    )
    if len(recipe.required_items) == 1 and recipe.required_gold <= 0.0:
        mat_id, mat_qty = next(iter(recipe.required_items.items()))
        acc.add_rate(
            RateEdge(
                edge_id=edge_id,
                from_node=item_node(mat_id),
                to_node=out_node,
                rate=float(recipe.output_count) / float(mat_qty),
                channel=CHANNEL_CRAFTING,
                action="craft",
                table_key=key,
                metadata=meta,
            )
        )


def _add_disassemble_rule(acc: _GraphAccumulator, rule: DisassembleRule, solo_mode: bool) -> None:
    src_node = item_node(rule.item_id, rule.enhance_level, rule.tag)
    outputs: dict[str, float] = {}
    for entry in rule.outputs:
        qty = entry.expected_qty()
        if qty > 0.0:
            dst = item_node(entry.item_id)
            outputs[dst] = outputs.get(dst, 0.0) + qty
    if solo_mode and not rule.is_pet:
        bonus_node = item_node(SOLO_DISASSEMBLE_BONUS_ITEM)
        outputs[bonus_node] = outputs.get(bonus_node, 0.0) + 1.0
    if not outputs:
        return
    inputs: dict[str, float] = {src_node: 1.0}
    if rule.fee_gold > 0.0:
        inputs[NODE_GOLD] = float(rule.fee_gold)
    key = TableKeyRef("ItemDisassemblyInfo", rule.recipe_key, CHANNEL_DISASSEMBLE, rule.source_file)
    meta = {"fee_gold": float(rule.fee_gold), "solo_bonus_stone": bool(solo_mode and not rule.is_pet)}
    edge_id = f"disassemble:{rule.recipe_key}:{src_node}"
    acc.add_hyper(
        HyperEdge(
            edge_id=edge_id,
            inputs=inputs,
            outputs=outputs,
            channel=CHANNEL_DISASSEMBLE,
            action="disassemble",
            table_key=key,
            fee_gold=float(rule.fee_gold),
            metadata=meta,
        )
    )
    if len(outputs) == 1 and rule.fee_gold <= 0.0:
        out_node, out_qty = next(iter(outputs.items()))
        acc.add_rate(
            RateEdge(
                edge_id=edge_id,
                from_node=src_node,
                to_node=out_node,
                rate=out_qty,
                channel=CHANNEL_DISASSEMBLE,
                action="disassemble",
                table_key=key,
                metadata=meta,
            )
        )


def _add_enhance_plan(acc: _GraphAccumulator, plan: EnhancePlan, snapshot_solo: bool) -> None:
    use_solo = plan.solo_mode and snapshot_solo
    for level in range(plan.max_level):
        exp = step_expectation(
            item_level=plan.item_level,
            from_level=level,
            grade=plan.grade,
            pity=plan.pity,
            solo_mode=use_solo,
            stones_per_attempt=plan.stones_per_attempt,
        )
        src = item_node(plan.item_id, level)
        dst = item_node(plan.item_id, level + 1)
        inputs: dict[str, float] = {src: 1.0, NODE_GOLD: exp.expected_gold}
        if exp.expected_stones > 0.0 and plan.stone_item_id:
            inputs[item_node(plan.stone_item_id)] = exp.expected_stones
        key = TableKeyRef("EnhanceInfo", f"{plan.item_id}@+{level}->+{level + 1}", CHANNEL_ENHANCE, plan.source_file)
        meta = {"expected_attempts": exp.expected_attempts, "expected_gold": exp.expected_gold}
        acc.add_hyper(
            HyperEdge(
                edge_id=f"enhance:{plan.item_id}:{level}->{level + 1}",
                inputs=inputs,
                outputs={dst: 1.0},
                channel=CHANNEL_ENHANCE,
                action="enhance",
                table_key=key,
                fee_gold=exp.expected_gold,
                metadata=meta,
            )
        )
    _add_enhanced_sell_edges(acc, plan)


def _add_enhanced_sell_edges(acc: _GraphAccumulator, plan: EnhancePlan) -> None:
    for enh_lvl, sell_price in sorted(plan.enhanced_sell_prices.items()):
        if sell_price <= 0.0:
            continue
        node = item_node(plan.item_id, enh_lvl)
        sell_key = TableKeyRef("ItemInfo", f"{plan.item_id}@+{enh_lvl}", CHANNEL_ENHANCE, plan.source_file)
        meta = {"unit_sell_price": float(sell_price), "enhance_level": enh_lvl}
        acc.add_paired(
            f"enhance_sell:{plan.item_id}@+{enh_lvl}",
            node,
            NODE_GOLD,
            1.0,
            float(sell_price),
            CHANNEL_ENHANCE,
            "enhance_sell",
            sell_key,
            meta,
        )


def _add_enchant_reforge_rule(acc: _GraphAccumulator, rule: EnchantReforgeRule) -> None:
    if rule.success_probability <= 0.0 or rule.success_probability > 1.0:
        raise ValueError(f"Invalid success_probability on rule {rule.rule_id}")
    src = item_node(rule.item_id, rule.enhance_level)
    dst = item_node(rule.item_id, rule.enhance_level, rule.result_tag)
    attempts = 1.0 / float(rule.success_probability)
    expected_gold = float(rule.gold_fee) * attempts
    inputs: dict[str, float] = {src: 1.0}
    if expected_gold > 0.0:
        inputs[NODE_GOLD] = expected_gold
    for mat_id, qty in rule.consumed_items.items():
        if qty > 0.0:
            mat_node = item_node(mat_id)
            inputs[mat_node] = inputs.get(mat_node, 0.0) + float(qty) * attempts
    key = TableKeyRef(rule.table, rule.rule_id, CHANNEL_ENCHANT_REFORGE, rule.table)
    meta = {"gold_fee": float(rule.gold_fee), "expected_gold": expected_gold}
    acc.add_hyper(
        HyperEdge(
            edge_id=f"enchant_reforge:{rule.rule_id}",
            inputs=inputs,
            outputs={dst: 1.0},
            channel=CHANNEL_ENCHANT_REFORGE,
            action="enchant_reforge",
            table_key=key,
            fee_gold=expected_gold,
            metadata=meta,
        )
    )
    if rule.result_sell_price > 0.0:
        sell_meta = {"unit_sell_price": float(rule.result_sell_price)}
        acc.add_paired(
            f"enchant_sell:{rule.rule_id}",
            dst,
            NODE_GOLD,
            1.0,
            float(rule.result_sell_price),
            CHANNEL_ENCHANT_REFORGE,
            "enchant_sell",
            key,
            sell_meta,
        )


def _add_direct_purchase(acc: _GraphAccumulator, offer: DirectPurchaseOffer) -> None:
    eff_price = offer.effective_price()
    if not offer.enabled or eff_price <= 0.0:
        return
    key = TableKeyRef(offer.table, f"oid:{offer.oid_product}:{offer.product_id}", CHANNEL_DIRECT_EXCHANGE, offer.table)
    meta = {"effective_price": eff_price, "currency_node": offer.currency_node, "item_count": int(offer.item_count)}
    if offer.package_items:
        outputs = {item_node(i): float(q) for i, q in offer.package_items.items() if q > 0}
        if outputs:
            acc.add_hyper(
                HyperEdge(
                    edge_id=f"direct_pkg:{offer.oid_product}",
                    inputs={offer.currency_node: eff_price},
                    outputs=outputs,
                    channel=CHANNEL_DIRECT_EXCHANGE,
                    action="direct_purchase_package",
                    table_key=key,
                    metadata=meta,
                )
            )
        return
    if offer.item_count <= 0:
        return
    acc.add_paired(
        f"direct_buy:{offer.oid_product}",
        offer.currency_node,
        item_node(offer.product_id),
        eff_price,
        float(offer.item_count),
        CHANNEL_DIRECT_EXCHANGE,
        "direct_purchase",
        key,
        meta,
    )


def _add_cash_exchange(acc: _GraphAccumulator, tier: CashExchangeTier) -> None:
    eff_rate = tier.effective_rate()
    if eff_rate <= 0.0:
        return
    key = TableKeyRef(tier.table, tier.tier_id, CHANNEL_DIRECT_EXCHANGE, tier.table)
    meta = {"rate": float(tier.rate), "fee_rate": float(tier.fee_rate), "effective_rate": eff_rate}
    acc.add_paired(
        f"cash_exchange:{tier.tier_id}",
        tier.from_currency,
        tier.to_currency,
        1.0,
        eff_rate,
        CHANNEL_DIRECT_EXCHANGE,
        "cash_exchange",
        key,
        meta,
    )


def build_full_channel_model(snapshot: EconomySnapshot) -> ChannelGraph:
    """Build unified directed graph + hypergraph covering all 7 economic channels."""
    acc = _GraphAccumulator()
    for offer in snapshot.npc_offers:
        _add_npc_offer(acc, offer)
    for rule in snapshot.buyback_rules:
        _add_buyback_rule(acc, rule)
    for recipe in snapshot.craft_recipes:
        _add_craft_recipe(acc, recipe)
    for rule in snapshot.disassemble_rules:
        _add_disassemble_rule(acc, rule, snapshot.solo_mode)
    for plan in snapshot.enhance_plans:
        _add_enhance_plan(acc, plan, snapshot.solo_mode)
    for rule in snapshot.enchant_reforge_rules:
        _add_enchant_reforge_rule(acc, rule)
    for offer in snapshot.direct_purchases:
        _add_direct_purchase(acc, offer)
    for tier in snapshot.cash_exchange_tiers:
        _add_cash_exchange(acc, tier)
    return acc.freeze()
