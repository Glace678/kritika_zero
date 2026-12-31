# 【模块职责】定义离线全通道套利审计器的 7 大通道配置模型、图/超图边结构与审计报告数据契约。
# 【上游入口与下游输出】供 l113_channel_graph_builder、l113_hypergraph_lp 与 l113_arbitrage_cycle_finder_pr1508 共享。
# 【线程模型与不变量】所有配置与边对象均为不可变 dataclass；资产节点统一采用 GOLD/CASH/DIA/ITEM:<id> 规范。
# 【安全修改指南】新增通道或字段时同步更新 to_dict 序列化与 test_l113_arbitrage_cycle_finder_pr1508 覆盖用例。
"""Data contracts for the l113 full-channel graph and hypergraph arbitrage auditor."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any


CHANNEL_NPC_TRADE = "npc_trade"
CHANNEL_BUYBACK = "buyback"
CHANNEL_CRAFTING = "crafting"
CHANNEL_DISASSEMBLE = "disassemble"
CHANNEL_ENHANCE = "enhance"
CHANNEL_ENCHANT_REFORGE = "enchant_reforge"
CHANNEL_DIRECT_EXCHANGE = "direct_exchange"

ALL_CHANNELS = (
    CHANNEL_NPC_TRADE,
    CHANNEL_BUYBACK,
    CHANNEL_CRAFTING,
    CHANNEL_DISASSEMBLE,
    CHANNEL_ENHANCE,
    CHANNEL_ENCHANT_REFORGE,
    CHANNEL_DIRECT_EXCHANGE,
)

NODE_GOLD = "GOLD"
NODE_CASH = "CASH"
NODE_DIA = "DIA"
SOLO_DISASSEMBLE_BONUS_ITEM = "Event_Bind_EnhanceStone"


def item_node(item_id: str, enhance_level: int = 0, tag: str = "") -> str:
    """Return canonical asset node identifier for an item state."""
    base = f"ITEM:{item_id}"
    if enhance_level > 0:
        base = f"{base}@+{enhance_level}"
    if tag:
        return f"{base}#{tag}"
    return base


@dataclass(frozen=True)
class TableKeyRef:
    """Primary-key provenance pointing to the source configuration table row."""

    table: str
    primary_key: str
    channel: str
    source_file: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "table": self.table,
            "primary_key": self.primary_key,
            "channel": self.channel,
            "source_file": self.source_file,
        }


@dataclass(frozen=True)
class NpcShopOffer:
    """NPC shop offer matching P12ContentCatalogDao.ShopOfferPrice."""

    offer_id: str
    item_id: str
    buy_gold: float
    stack_count: int = 1
    unit_sell_price: float = 0.0
    can_sell: bool = True
    shop_id: str = "NPC_SHOP"
    source_file: str = "SellItem"


@dataclass(frozen=True)
class BuyBackRule:
    """Buyback record matching BuyBackService / MerchantRecoveryVault."""

    ticket_id: str
    item_id: str
    count: int
    unit_sell_price: float
    buyback_total_gold: float
    vendor: str = "MERCHANT"
    enhance_level: int = 0
    table: str = "track2_merchant_sale"


@dataclass(frozen=True)
class CraftRecipe:
    """Crafting recipe matching CraftingService.Recipe / RecipeCodex."""

    shop_id: str
    recipe_id: int
    output_item_id: str
    output_count: int
    required_items: dict[str, int]
    required_gold: float = 0.0
    source_file: str = "ShopInfo.CraftItems"


@dataclass(frozen=True)
class DisassembleOutputEntry:
    """Expected disassembly output range and branch probability."""

    item_id: str
    min_qty: int
    max_qty: int
    probability: float = 1.0

    def expected_qty(self) -> float:
        return 0.5 * (self.min_qty + self.max_qty) * self.probability


@dataclass(frozen=True)
class DisassembleRule:
    """Equipment disassembly rule matching DisassembleService / SalvageFormulas."""

    recipe_key: str
    item_id: str
    fee_gold: float
    outputs: tuple[DisassembleOutputEntry, ...]
    enhance_level: int = 0
    is_pet: bool = False
    tag: str = ""
    source_file: str = "ItemDisassemblyInfo"


@dataclass(frozen=True)
class EnhancePlan:
    """Enhancement progression config matching SoloEconomy / EnhancementChain."""

    item_id: str
    item_level: int
    max_level: int
    grade: str = "HIGH"
    pity: int = 11
    solo_mode: bool = True
    stone_item_id: str = SOLO_DISASSEMBLE_BONUS_ITEM
    stones_per_attempt: float = 1.0
    enhanced_sell_prices: dict[int, float] = field(default_factory=dict)
    source_file: str = "EnhanceInfo"


@dataclass(frozen=True)
class EnchantReforgeRule:
    """Enchant or option-reforge rule matching EnchantService / RepairAndOptionService."""

    rule_id: str
    item_id: str
    result_tag: str
    gold_fee: float
    consumed_items: dict[str, float] = field(default_factory=dict)
    success_probability: float = 1.0
    result_sell_price: float = 0.0
    enhance_level: int = 0
    table: str = "EnchantInfo"


@dataclass(frozen=True)
class DirectPurchaseOffer:
    """Direct purchase item or package matching DirectPurchaseDao."""

    oid_product: int
    product_id: str
    currency_node: str
    price: float
    discount_price: float = 0.0
    item_count: int = 1
    package_items: dict[str, int] = field(default_factory=dict)
    enabled: bool = True
    table: str = "direct_purchase_product"

    def effective_price(self) -> float:
        if 0.0 < self.discount_price < self.price:
            return self.discount_price
        return self.price


@dataclass(frozen=True)
class CashExchangeTier:
    """Cross-currency exchange tier matching P12CashExchange."""

    tier_id: str
    from_currency: str
    to_currency: str
    rate: float
    fee_rate: float = 0.0
    table: str = "p12_cash_exchange"

    def effective_rate(self) -> float:
        return self.rate * (1.0 - self.fee_rate)


@dataclass(frozen=True)
class EconomySnapshot:
    """Unified offline snapshot across all 7 economic channels."""

    solo_mode: bool = True
    npc_offers: tuple[NpcShopOffer, ...] = ()
    buyback_rules: tuple[BuyBackRule, ...] = ()
    craft_recipes: tuple[CraftRecipe, ...] = ()
    disassemble_rules: tuple[DisassembleRule, ...] = ()
    enhance_plans: tuple[EnhancePlan, ...] = ()
    enchant_reforge_rules: tuple[EnchantReforgeRule, ...] = ()
    direct_purchases: tuple[DirectPurchaseOffer, ...] = ()
    cash_exchange_tiers: tuple[CashExchangeTier, ...] = ()


@dataclass(frozen=True)
class RateEdge:
    """Single-input single-output directed edge with positive conversion rate."""

    edge_id: str
    from_node: str
    to_node: str
    rate: float
    channel: str
    action: str
    table_key: TableKeyRef
    fee_gold: float = 0.0
    metadata: dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True)
class HyperEdge:
    """Multi-input / multi-output transformation column A[:, j]."""

    edge_id: str
    inputs: dict[str, float]
    outputs: dict[str, float]
    channel: str
    action: str
    table_key: TableKeyRef
    fee_gold: float = 0.0
    metadata: dict[str, Any] = field(default_factory=dict)

    def net_vector(self) -> dict[str, float]:
        """Return net balance delta per asset (outputs - inputs)."""
        delta: dict[str, float] = {}
        for asset, qty in self.outputs.items():
            delta[asset] = delta.get(asset, 0.0) + qty
        for asset, qty in self.inputs.items():
            delta[asset] = delta.get(asset, 0.0) - qty
        return {k: v for k, v in delta.items() if abs(v) > 1e-15}


@dataclass(frozen=True)
class ChannelGraph:
    """Unified directed graph and hypergraph built from all 7 channels."""

    nodes: tuple[str, ...]
    rate_edges: tuple[RateEdge, ...]
    hyper_edges: tuple[HyperEdge, ...]
    covered_channels: tuple[str, ...]


@dataclass(frozen=True)
class ArbitrageStep:
    """Single human-readable step in a reconstructed arbitrage cycle."""

    edge_id: str
    channel: str
    action: str
    inputs: dict[str, float]
    outputs: dict[str, float]
    expected_rate: float
    fee_gold: float
    activity: float
    table_key: TableKeyRef

    def to_dict(self) -> dict[str, Any]:
        return {
            "edge_id": self.edge_id,
            "channel": self.channel,
            "action": self.action,
            "inputs": dict(self.inputs),
            "outputs": dict(self.outputs),
            "expected_rate": self.expected_rate,
            "fee_gold": self.fee_gold,
            "activity": self.activity,
            "table_key": self.table_key.to_dict(),
        }


@dataclass(frozen=True)
class RepairSuggestion:
    """Minimal parameter change required to eliminate an arbitrage cycle."""

    channel: str
    table_key: TableKeyRef
    field: str
    current_value: float
    suggested_value: float
    delta: float
    reason: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "channel": self.channel,
            "table_key": self.table_key.to_dict(),
            "field": self.field,
            "current_value": self.current_value,
            "suggested_value": self.suggested_value,
            "delta": self.delta,
            "reason": self.reason,
        }


@dataclass(frozen=True)
class ArbitrageCycleReport:
    """Detected arbitrage cycle with full path, ROI, provenance, and repairs."""

    cycle_id: str
    detector: str
    channels: tuple[str, ...]
    unit_gold_in: float
    unit_net_profit: float
    net_roi: float
    steps: tuple[ArbitrageStep, ...]
    affected_table_keys: tuple[TableKeyRef, ...]
    repair_suggestions: tuple[RepairSuggestion, ...]

    def to_dict(self) -> dict[str, Any]:
        return {
            "cycle_id": self.cycle_id,
            "detector": self.detector,
            "channels": list(self.channels),
            "unit_gold_in": self.unit_gold_in,
            "unit_net_profit": self.unit_net_profit,
            "net_roi": self.net_roi,
            "steps": [step.to_dict() for step in self.steps],
            "affected_table_keys": [key.to_dict() for key in self.affected_table_keys],
            "repair_suggestions": [item.to_dict() for item in self.repair_suggestions],
        }


@dataclass(frozen=True)
class AuditReport:
    """Complete offline audit result across all channels."""

    has_arbitrage: bool
    node_count: int
    rate_edge_count: int
    hyper_edge_count: int
    covered_channels: tuple[str, ...]
    cycles: tuple[ArbitrageCycleReport, ...]
    elapsed_seconds: float

    def to_dict(self) -> dict[str, Any]:
        return {
            "has_arbitrage": self.has_arbitrage,
            "node_count": self.node_count,
            "rate_edge_count": self.rate_edge_count,
            "hyper_edge_count": self.hyper_edge_count,
            "covered_channels": list(self.covered_channels),
            "cycles": [cycle.to_dict() for cycle in self.cycles],
            "elapsed_seconds": self.elapsed_seconds,
        }
