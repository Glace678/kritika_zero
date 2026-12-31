"""【模块职责】内置 6 类经典人为注入套利环靶场、无套利干净对照组与 >=2000 节点性能基准图。
【上游入口与下游输出】供 test_l113_arbitrage_cycle_finder_pr1503 与回归验证调用；输出 EconomySpec 与理论真值。
【线程模型与不变量】纯确定性内存构造，无随机波动、无外部数据库依赖；每个靶场附精确解析真值。
【安全修改指南】修改后运行 python3 -m unittest discover -s tools/balance_simulator -p "test_l113_*.py" -v。
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import sys

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from l113_arbitrage_cycle_finder_pr1503 import ALL_CHANNELS, EconomyEdge, EconomySpec, HyperAction
from l113_formula_extractor_pr1503 import ExtractedEconomyRules


@dataclass(frozen=True)
class ArbitrageFixture:
    fixture_id: str
    title: str
    spec: EconomySpec
    expect_arbitrage: bool
    expected_detector: str
    expected_min_steps: int
    expected_net_roi: float
    expected_unit_net_gold: float


def fixture_1_sell_exceeds_buy() -> ArbitrageFixture:
    """Case 1: NPC sell price (125) exceeds NPC buy price (100) -> +25% ROI."""
    edges = [
        EconomyEdge("GOLD", "Item_White_Sword_01", 1.0 / 100.0, 0.0, "npc_shop_buy_sell", "ShopInfo:NPC_Weapon:Sword_01", "Buy Item_White_Sword_01 for 100g", 100.0),
        EconomyEdge("Item_White_Sword_01", "GOLD", 125.0, 0.0, "npc_shop_buy_sell", "GetPrice.lua:Sword_01", "Sell Item_White_Sword_01 for 125g"),
        EconomyEdge("GOLD", "Item_Safe_Potion", 1.0 / 50.0, 0.0, "npc_shop_buy_sell", "ShopInfo:NPC_Alch:Potion", "Buy potion for 50g", 50.0),
        EconomyEdge("Item_Safe_Potion", "GOLD", 10.0, 0.0, "npc_shop_buy_sell", "GetPrice.lua:Potion", "Sell potion for 10g"),
    ]
    return ArbitrageFixture(
        fixture_id="case_1_sell_gt_buy",
        title="卖价>买价倒挂",
        spec=EconomySpec("case_1_sell_gt_buy", edges=edges),
        expect_arbitrage=True,
        expected_detector="spfa_cycle",
        expected_min_steps=2,
        expected_net_roi=0.25,
        expected_unit_net_gold=25.0,
    )


def fixture_2_buyback_spread() -> ArbitrageFixture:
    """Case 2: Misconfigured buyback charges 400g for item that sells to NPC for 500g -> +25% ROI."""
    edges = [
        EconomyEdge("GOLD", "Item_Rare_Ring_65", 1.0 / 400.0, 0.0, "buyback", "BuyBackService:Ring_65", "Buyback Item_Rare_Ring_65 at 400g (0.8x bug)", 400.0),
        EconomyEdge("Item_Rare_Ring_65", "GOLD", 500.0, 0.0, "buyback", "GetPrice.lua:Ring_65", "Sell Item_Rare_Ring_65 to NPC for 500g"),
        EconomyEdge("GOLD", "Item_Normal_Belt", 1.0 / 200.0, 0.0, "buyback", "BuyBackService:Belt", "Buyback belt at 200g", 200.0),
        EconomyEdge("Item_Normal_Belt", "GOLD", 200.0, 0.0, "buyback", "GetPrice.lua:Belt", "Sell belt at 200g"),
    ]
    return ArbitrageFixture(
        fixture_id="case_2_buyback_spread",
        title="回购价差套利",
        spec=EconomySpec("case_2_buyback_spread", edges=edges),
        expect_arbitrage=True,
        expected_detector="spfa_cycle",
        expected_min_steps=2,
        expected_net_roi=0.25,
        expected_unit_net_gold=100.0,
    )


def fixture_3_craft_disassemble_cycle() -> ArbitrageFixture:
    """Case 3: 3-step Craft -> Disassemble -> Re-craft positive loop (1.0 * 2.0 * 0.625 = 1.25 -> +25%)."""
    edges = [
        EconomyEdge("GOLD", "Mat_Iron_Ore", 1.0 / 100.0, 0.0, "npc_shop_buy_sell", "ShopInfo:Blacksmith:Ore", "Buy Mat_Iron_Ore for 100g", 100.0),
        EconomyEdge("Mat_Iron_Ore", "GOLD", 90.0, 0.0, "npc_shop_buy_sell", "GetPrice.lua:Ore", "Sell Mat_Iron_Ore for 90g"),
        EconomyEdge("Mat_Iron_Ore", "Equip_Iron_Blade", 1.0, 0.0, "crafting", "ShopInfo:Blacksmith:Recipe_101", "Craft 1 Equip_Iron_Blade from 1 Mat_Iron_Ore", 100.0),
        EconomyEdge("Equip_Iron_Blade", "GOLD", 80.0, 0.0, "npc_shop_buy_sell", "GetPrice.lua:Blade", "Sell Equip_Iron_Blade for 80g"),
        EconomyEdge("Equip_Iron_Blade", "Mat_Iron_Shard", 2.0, 0.0, "disassembly", "ItemDisassemblyInfo:Blade", "Disassemble Equip_Iron_Blade into 2 Mat_Iron_Shard"),
        EconomyEdge("Mat_Iron_Shard", "GOLD", 40.0, 0.0, "npc_shop_buy_sell", "GetPrice.lua:Shard", "Sell Mat_Iron_Shard for 40g"),
        EconomyEdge("Mat_Iron_Shard", "Mat_Iron_Ore", 0.625, 0.0, "crafting", "ShopInfo:Blacksmith:Recipe_102", "Smelt 1.6 Mat_Iron_Shard into 1 Mat_Iron_Ore"),
    ]
    return ArbitrageFixture(
        fixture_id="case_3_craft_disassemble_3step",
        title="3步合成-分解正循环",
        spec=EconomySpec("case_3_craft_disassemble_3step", edges=edges),
        expect_arbitrage=True,
        expected_detector="spfa_cycle",
        expected_min_steps=3,
        expected_net_roi=0.25,
        expected_unit_net_gold=25.0,
    )


def fixture_4_enhance_salvage_profit() -> ArbitrageFixture:
    """Case 4: Buy white weapon -> Enhance +0->+3 (SoloEconomy exact Markov cost) -> Disassemble profit."""
    _, enh_gold = ExtractedEconomyRules.solo_enhance_expected_cost(item_level=70, target_level=3, pity=11)
    buy_price = 1000.0
    disassemble_fee = 50.0
    total_cost = buy_price + enh_gold + disassemble_fee
    # Expected salvage outputs: 1 guaranteed Event_Bind_EnhanceStone (400g) + 3 Lv70 shards (450g each = 1350g) -> 1750g
    salvage_value = 400.0 + 3.0 * 450.0
    expected_net = salvage_value - total_cost
    expected_roi = expected_net / total_cost

    actions = [
        HyperAction("buy_white_lv70", {"GOLD": buy_price}, {"Equip_Solo_Lv70_P0": 1.0}, 0.0, "npc_shop_buy_sell", "ShopInfo:Solo:Equip_Lv70"),
        HyperAction("sell_white_lv70", {"Equip_Solo_Lv70_P0": 1.0}, {"GOLD": 500.0}, 0.0, "npc_shop_buy_sell", "GetPrice.lua:Equip_Lv70"),
        HyperAction("enhance_lv70_0_to_3", {"Equip_Solo_Lv70_P0": 1.0}, {"Equip_Solo_Lv70_P3": 1.0}, enh_gold, "enhancement", "EnhancementChain:Lv70:0->3"),
        HyperAction(
            "disassemble_lv70_p3",
            {"Equip_Solo_Lv70_P3": 1.0},
            {"Event_Bind_EnhanceStone": 1.0, "Mat_Lv70_Shard": 3.0},
            disassemble_fee,
            "disassembly",
            "ItemDisassemblyInfo:Lv70_P3",
        ),
        HyperAction("sell_bind_stone", {"Event_Bind_EnhanceStone": 1.0}, {"GOLD": 400.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Event_Bind_EnhanceStone"),
        HyperAction("sell_lv70_shard", {"Mat_Lv70_Shard": 1.0}, {"GOLD": 450.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Mat_Lv70_Shard"),
    ]
    return ArbitrageFixture(
        fixture_id="case_4_enhance_salvage",
        title="强化期望分解暴利",
        spec=EconomySpec("case_4_enhance_salvage", hyper_actions=actions),
        expect_arbitrage=True,
        expected_detector="hypergraph_lp",
        expected_min_steps=5,
        expected_net_roi=expected_roi,
        expected_unit_net_gold=expected_net,
    )


def fixture_5_multi_material_lp() -> ArbitrageFixture:
    """Case 5: Multi-input craft + multi-output salvage linear combination printer (+30% ROI, +39g/cycle)."""
    # Cost: 40 (Alpha) + 60 (Beta) + 20 (craft fee) + 10 (disassemble fee) = 130g
    # Revenue: 2 * 55 (Gem_Red) + 1 * 59 (Gem_Blue) = 169g -> +39g, ROI = 39/130 = 0.30
    actions = [
        HyperAction("buy_mat_alpha", {"GOLD": 40.0}, {"Mat_Alpha": 1.0}, 0.0, "npc_shop_buy_sell", "ShopInfo:Mat:Alpha"),
        HyperAction("sell_mat_alpha", {"Mat_Alpha": 1.0}, {"GOLD": 20.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Mat_Alpha"),
        HyperAction("buy_mat_beta", {"GOLD": 60.0}, {"Mat_Beta": 1.0}, 0.0, "npc_shop_buy_sell", "ShopInfo:Mat:Beta"),
        HyperAction("sell_mat_beta", {"Mat_Beta": 1.0}, {"GOLD": 30.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Mat_Beta"),
        HyperAction(
            "craft_box_combo",
            {"Mat_Alpha": 1.0, "Mat_Beta": 1.0},
            {"Box_Combo": 1.0},
            20.0,
            "crafting",
            "ShopInfo:Artisan:Recipe_BoxCombo",
        ),
        HyperAction(
            "disassemble_box_combo",
            {"Box_Combo": 1.0},
            {"Gem_Red": 2.0, "Gem_Blue": 1.0},
            10.0,
            "disassembly",
            "ItemDisassemblyInfo:Box_Combo",
        ),
        HyperAction("sell_gem_red", {"Gem_Red": 1.0}, {"GOLD": 55.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Gem_Red"),
        HyperAction("sell_gem_blue", {"Gem_Blue": 1.0}, {"GOLD": 59.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Gem_Blue"),
    ]
    return ArbitrageFixture(
        fixture_id="case_5_multi_material_lp",
        title="多材料线性组合印钞",
        spec=EconomySpec("case_5_multi_material_lp", hyper_actions=actions),
        expect_arbitrage=True,
        expected_detector="hypergraph_lp",
        expected_min_steps=6,
        expected_net_roi=39.0 / 130.0,
        expected_unit_net_gold=39.0,
    )


def fixture_6_fee_rounding_zero() -> ArbitrageFixture:
    """Case 6: Small-lot fee truncation int(10 * 0.02) == 0 enables +10% cross-currency loop."""
    lot_gold = 10.0
    fee_leg1 = float(int(lot_gold * 0.02))  # 0.0 due to truncation bug
    fee_leg2 = float(int(lot_gold * 0.02))  # 0.0 due to truncation bug
    edges = [
        EconomyEdge("GOLD", "DIA", (lot_gold - fee_leg1) / lot_gold, fee_leg1, "cash_exchange", "P12CashExchange:SmallLotBuy", "Exchange 10 GOLD -> 10 DIA (fee truncated to 0)", lot_gold),
        EconomyEdge("DIA", "GOLD", (11.0 - fee_leg2) / 10.0, fee_leg2, "cash_exchange", "P12CashExchange:SmallLotSell", "Exchange 10 DIA -> 11 GOLD (fee truncated to 0)", 10.0),
    ]
    return ArbitrageFixture(
        fixture_id="case_6_fee_rounding_zero",
        title="手续费舍入归零刷金",
        spec=EconomySpec("case_6_fee_rounding_zero", edges=edges),
        expect_arbitrage=True,
        expected_detector="spfa_cycle",
        expected_min_steps=2,
        expected_net_roi=0.10,
        expected_unit_net_gold=1.0,
    )


def fixture_clean_control() -> ArbitrageFixture:
    """Clean balanced control economy covering all 7 channels with zero arbitrage."""
    edges = [
        EconomyEdge("GOLD", "Item_Sword_70", 1.0 / 2000.0, 0.0, "npc_shop_buy_sell", "ShopInfo:Sword_70", base_gold=2000.0),
        EconomyEdge("Item_Sword_70", "GOLD", 500.0, 0.0, "npc_shop_buy_sell", "GetPrice.lua:Sword_70"),
        EconomyEdge("GOLD", "Item_Sword_70", 1.0 / 500.0, 0.0, "buyback", "BuyBackService:Sword_70", base_gold=500.0),
        EconomyEdge("GOLD", "DIA", 0.009, 1.0, "cash_exchange", "P12CashExchange:GoldToDia", base_gold=1000.0),
        EconomyEdge("DIA", "GOLD", 100.0, 1.0, "cash_exchange", "P12CashExchange:DiaToGold", base_gold=10.0),
    ]
    actions = [
        HyperAction("buy_ore", {"GOLD": 100.0}, {"Mat_Ore": 1.0}, 0.0, "npc_shop_buy_sell", "ShopInfo:Ore"),
        HyperAction("sell_ore", {"Mat_Ore": 1.0}, {"GOLD": 40.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Ore"),
        HyperAction("buy_crystal", {"GOLD": 150.0}, {"Mat_Crystal": 1.0}, 0.0, "npc_shop_buy_sell", "ShopInfo:Crystal"),
        HyperAction("sell_crystal", {"Mat_Crystal": 1.0}, {"GOLD": 60.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Crystal"),
        HyperAction("craft_blade", {"Mat_Ore": 1.0, "Mat_Crystal": 1.0}, {"Equip_Blade": 1.0}, 50.0, "crafting", "ShopInfo:Craft:Blade"),
        HyperAction("enhance_blade", {"Equip_Blade": 1.0}, {"Equip_Blade_P3": 1.0}, 450.0, "enhancement", "EnhancementChain:Blade"),
        HyperAction("disassemble_blade_p3", {"Equip_Blade_P3": 1.0}, {"Mat_Ore": 1.0, "Event_Bind_EnhanceStone": 1.0}, 80.0, "disassembly", "ItemDisassemblyInfo:Blade_P3"),
        HyperAction("sell_stone", {"Event_Bind_EnhanceStone": 1.0}, {"GOLD": 120.0}, 0.0, "npc_shop_buy_sell", "ItemInfo:Stone"),
        HyperAction("direct_pack", {"GOLD": 5000.0}, {"Equip_Blade": 1.0}, 0.0, "direct_purchase", "DirectPurchaseDao:Pack1"),
    ]
    return ArbitrageFixture(
        fixture_id="clean_control",
        title="无套利干净对照组",
        spec=EconomySpec("clean_control", edges=edges, hyper_actions=actions, channels_present=list(ALL_CHANNELS)),
        expect_arbitrage=False,
        expected_detector="none",
        expected_min_steps=0,
        expected_net_roi=0.0,
        expected_unit_net_gold=0.0,
    )


def fixture_large_scale_benchmark(num_nodes: int = 2100, target_edges: int = 6500) -> ArbitrageFixture:
    """Deterministic >=2000-node, >=6000-edge economy graph + multi-material hypergraph with 1 buried 4-hop cycle."""
    edges: list[EconomyEdge] = []
    # Build damped lattice edges (all net lossy: rate <= 0.92)
    for i in range(num_nodes):
        src = f"Node_{i:04d}"
        dst1 = f"Node_{(i + 1) % num_nodes:04d}"
        dst2 = f"Node_{(i + 7) % num_nodes:04d}"
        dst3 = f"Node_{(i + 31) % num_nodes:04d}"
        edges.append(EconomyEdge(src, dst1, 0.90, 0.0, "crafting", f"Bench:E1:{i}"))
        edges.append(EconomyEdge(src, dst2, 0.85, 0.0, "disassembly", f"Bench:E2:{i}"))
        edges.append(EconomyEdge(src, dst3, 0.80, 0.0, "npc_shop_buy_sell", f"Bench:E3:{i}"))
    # Add extra edges if needed to exceed target_edges
    idx = 0
    while len(edges) < target_edges:
        src = f"Node_{idx % num_nodes:04d}"
        dst = f"Node_{(idx + 97) % num_nodes:04d}"
        edges.append(EconomyEdge(src, dst, 0.75, 0.0, "buyback", f"Bench:EX:{idx}"))
        idx += 1
    # Inject a single 4-hop arbitrage cycle with exact product = 1.15 (+15% ROI):
    # GOLD -> Node_0500 (1/200) -> Node_1000 (2.0) -> Node_1500 (0.5) -> GOLD (230.0) => 230/200 = 1.15
    edges.append(EconomyEdge("GOLD", "Node_0500", 1.0 / 200.0, 0.0, "npc_shop_buy_sell", "Bench:Arb:Buy", base_gold=200.0))
    edges.append(EconomyEdge("Node_0500", "Node_1000", 2.0, 0.0, "disassembly", "Bench:Arb:Dis"))
    edges.append(EconomyEdge("Node_1000", "Node_1500", 0.5, 0.0, "crafting", "Bench:Arb:Craft"))
    edges.append(EconomyEdge("Node_1500", "GOLD", 230.0, 0.0, "npc_shop_buy_sell", "Bench:Arb:Sell"))
    # Include a clean multi-material hypergraph alongside the large directed graph
    actions = fixture_clean_control().spec.hyper_actions
    return ArbitrageFixture(
        fixture_id="benchmark_2000_nodes",
        title="2100节点性能基准靶场",
        spec=EconomySpec("benchmark_2000_nodes", edges=edges, hyper_actions=actions, channels_present=list(ALL_CHANNELS)),
        expect_arbitrage=True,
        expected_detector="spfa_cycle",
        expected_min_steps=4,
        expected_net_roi=0.15,
        expected_unit_net_gold=30.0,
    )


def all_six_classic_fixtures() -> list[ArbitrageFixture]:
    return [
        fixture_1_sell_exceeds_buy(),
        fixture_2_buyback_spread(),
        fixture_3_craft_disassemble_cycle(),
        fixture_4_enhance_salvage_profit(),
        fixture_5_multi_material_lp(),
        fixture_6_fee_rounding_zero(),
    ]
