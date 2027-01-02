# 【模块职责】验证 l113 全通道图与超图套利审计器的 7 大通道检出率、公平零误报、精度与性能门禁。
# 【上游入口与下游输出】直接调用 l113_arbitrage_cycle_finder_pr1508、l113_enhance_markov 与数据模型执行单元测试。
# 【线程模型与不变量】所有测试用例均使用内存隔离快照，不读写数据库或修改任何存量服务端文件。
# 【安全修改指南】新增通道或修复策略时，必须成对补充注入套利与公平对照用例并验证净收益率误差 < 1e-6。
"""Unit tests for the l113 offline full-channel graph and hypergraph arbitrage auditor."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import unittest

_HERE = str(Path(__file__).resolve().parent)
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

from l113_arbitrage_cycle_finder_pr1508 import audit_economy, format_report_json
from l113_channel_models import (
    ALL_CHANNELS,
    CHANNEL_BUYBACK,
    CHANNEL_CRAFTING,
    CHANNEL_DIRECT_EXCHANGE,
    CHANNEL_DISASSEMBLE,
    CHANNEL_ENCHANT_REFORGE,
    CHANNEL_ENHANCE,
    CHANNEL_NPC_TRADE,
    NODE_DIA,
    NODE_GOLD,
    SOLO_DISASSEMBLE_BONUS_ITEM,
    BuyBackRule,
    CashExchangeTier,
    CraftRecipe,
    DirectPurchaseOffer,
    DisassembleOutputEntry,
    DisassembleRule,
    EconomySnapshot,
    EnchantReforgeRule,
    EnhancePlan,
    NpcShopOffer,
    item_node,
)
from l113_enhance_markov import (
    cumulative_chain_expectation,
    solo_enhance_chance_bps,
    solo_enhance_fee,
    solo_level_expected_attempts,
)


class TestEnhanceMarkovFormulas(unittest.TestCase):
    """Verify faithful parity with SoloEconomy.java and EnhancementChain.java."""

    def test_solo_fee_chance_and_absorbing_attempts(self) -> None:
        self.assertEqual(solo_enhance_fee(50, 0), 110)
        self.assertEqual(solo_enhance_fee(50, 2), 130)
        self.assertEqual(solo_enhance_chance_bps(0, 0), 10000)
        self.assertEqual(solo_enhance_chance_bps(1, 0), 9580)
        self.assertAlmostEqual(solo_level_expected_attempts(0), 1.0, places=12)
        self.assertAlmostEqual(solo_level_expected_attempts(1), 1.042, places=12)
        attempts, gold, stones = cumulative_chain_expectation(
            item_level=20, target_level=2, pity=11, solo_mode=True
        )
        expected_attempts = 1.0 + 1.042
        expected_gold = 1.0 * solo_enhance_fee(20, 0) + 1.042 * solo_enhance_fee(20, 1)
        self.assertAlmostEqual(attempts, expected_attempts, places=10)
        self.assertAlmostEqual(gold, expected_gold, places=10)
        self.assertAlmostEqual(stones, expected_attempts, places=10)


class TestSevenChannelsIndividual(unittest.TestCase):
    """Test injected arbitrage detection and fair control zero-false-positive on all 7 channels."""

    def test_channel_1_npc_trade_arbitrage_and_fair(self) -> None:
        arb_snap = EconomySnapshot(
            npc_offers=(
                NpcShopOffer("O_1", "Potion_HP", buy_gold=800.0, stack_count=10, unit_sell_price=100.0),
            )
        )
        report = audit_economy(arb_snap)
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_NPC_TRADE, report.covered_channels)
        cycle = report.cycles[0]
        self.assertAlmostEqual(cycle.net_roi, 0.25, places=6)
        self.assertTrue(any(k.table == "SellItem" for k in cycle.affected_table_keys))
        self.assertTrue(cycle.repair_suggestions)
        buy_fix = next(s for s in cycle.repair_suggestions if s.field == "buy_gold")
        self.assertAlmostEqual(buy_fix.suggested_value, 1000.0, places=6)

        fair_snap = EconomySnapshot(
            npc_offers=(
                NpcShopOffer("O_1", "Potion_HP", buy_gold=buy_fix.suggested_value, stack_count=10, unit_sell_price=100.0),
            )
        )
        self.assertFalse(audit_economy(fair_snap).has_arbitrage)

    def test_channel_2_buyback_spread_arbitrage_and_fair(self) -> None:
        arb_snap = EconomySnapshot(
            buyback_rules=(
                BuyBackRule("T_1", "Sword_A", count=2, unit_sell_price=500.0, buyback_total_gold=750.0),
            )
        )
        report = audit_economy(arb_snap)
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_BUYBACK, report.covered_channels)
        cycle = report.cycles[0]
        self.assertAlmostEqual(cycle.net_roi, 250.0 / 750.0, places=6)
        self.assertEqual(cycle.affected_table_keys[0].table, "track2_merchant_sale")

        fair_snap = EconomySnapshot(
            buyback_rules=(
                BuyBackRule("T_1", "Sword_A", count=2, unit_sell_price=500.0, buyback_total_gold=1000.0),
            )
        )
        self.assertFalse(audit_economy(fair_snap).has_arbitrage)

    def test_channel_3_crafting_multi_ingredient_arbitrage_and_fair(self) -> None:
        offers = (
            NpcShopOffer("M_A", "Mat_A", buy_gold=100.0, unit_sell_price=50.0),
            NpcShopOffer("M_B", "Mat_B", buy_gold=50.0, unit_sell_price=25.0),
            NpcShopOffer("SW", "Crafted_Sword", buy_gold=0.0, unit_sell_price=500.0),
        )
        recipe = CraftRecipe("BLACKSMITH", 101, "Crafted_Sword", 1, {"Mat_A": 2, "Mat_B": 3}, required_gold=50.0)
        report = audit_economy(EconomySnapshot(npc_offers=offers, craft_recipes=(recipe,)))
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_CRAFTING, report.covered_channels)
        cycle = report.cycles[0]
        self.assertAlmostEqual(cycle.net_roi, 100.0 / 400.0, places=6)
        self.assertTrue(any(k.primary_key == "BLACKSMITH:101" for k in cycle.affected_table_keys))
        fee_fix = next(s for s in cycle.repair_suggestions if s.field == "required_gold")
        self.assertAlmostEqual(fee_fix.suggested_value, 150.0, places=6)

        fixed_recipe = CraftRecipe(
            "BLACKSMITH", 101, "Crafted_Sword", 1, {"Mat_A": 2, "Mat_B": 3}, required_gold=fee_fix.suggested_value
        )
        self.assertFalse(audit_economy(EconomySnapshot(npc_offers=offers, craft_recipes=(fixed_recipe,))).has_arbitrage)

    def test_channel_4_disassemble_solo_bonus_stone_arbitrage_and_fair(self) -> None:
        offers = (
            NpcShopOffer("W_1", "White_Blade", buy_gold=100.0, unit_sell_price=40.0),
            NpcShopOffer("S_1", "Shard_Low", buy_gold=0.0, unit_sell_price=20.0),
            NpcShopOffer("E_1", SOLO_DISASSEMBLE_BONUS_ITEM, buy_gold=0.0, unit_sell_price=80.0),
        )
        rule = DisassembleRule(
            "Dis_White_Blade",
            "White_Blade",
            fee_gold=10.0,
            outputs=(DisassembleOutputEntry("Shard_Low", 2, 4, probability=1.0),),
        )
        solo_report = audit_economy(EconomySnapshot(solo_mode=True, npc_offers=offers, disassemble_rules=(rule,)))
        self.assertTrue(solo_report.has_arbitrage)
        self.assertIn(CHANNEL_DISASSEMBLE, solo_report.covered_channels)
        self.assertAlmostEqual(solo_report.cycles[0].net_roi, 30.0 / 110.0, places=6)

        vanilla_report = audit_economy(EconomySnapshot(solo_mode=False, npc_offers=offers, disassemble_rules=(rule,)))
        self.assertFalse(vanilla_report.has_arbitrage)

    def test_channel_5_enhance_absorbing_chain_arbitrage_and_fair(self) -> None:
        _, exp_gold, exp_stones = cumulative_chain_expectation(item_level=20, target_level=3, pity=11, solo_mode=True)
        total_cost = 100.0 + exp_gold + exp_stones * 10.0
        offers = (
            NpcShopOffer("G_1", "Gear_L20", buy_gold=100.0, unit_sell_price=50.0),
            NpcShopOffer("ST", SOLO_DISASSEMBLE_BONUS_ITEM, buy_gold=10.0, unit_sell_price=5.0),
        )
        arb_plan = EnhancePlan(
            "Gear_L20", item_level=20, max_level=3, pity=11, solo_mode=True,
            enhanced_sell_prices={3: total_cost * 1.2},
        )
        report = audit_economy(EconomySnapshot(solo_mode=True, npc_offers=offers, enhance_plans=(arb_plan,)))
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_ENHANCE, report.covered_channels)
        self.assertAlmostEqual(report.cycles[0].net_roi, 0.2, places=6)

        fair_plan = EnhancePlan(
            "Gear_L20", item_level=20, max_level=3, pity=11, solo_mode=True,
            enhanced_sell_prices={3: total_cost * 0.9},
        )
        self.assertFalse(audit_economy(EconomySnapshot(solo_mode=True, npc_offers=offers, enhance_plans=(fair_plan,))).has_arbitrage)

    def test_channel_6_enchant_reforge_arbitrage_and_fair(self) -> None:
        offers = (
            NpcShopOffer("A_1", "Armor_Base", buy_gold=200.0, unit_sell_price=100.0),
            NpcShopOffer("SC", "Enchant_Scroll", buy_gold=50.0, unit_sell_price=20.0),
        )
        arb_rule = EnchantReforgeRule(
            "ENC_01", "Armor_Base", "enc_atk", gold_fee=30.0,
            consumed_items={"Enchant_Scroll": 1.0}, success_probability=0.5, result_sell_price=450.0,
        )
        report = audit_economy(EconomySnapshot(npc_offers=offers, enchant_reforge_rules=(arb_rule,)))
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_ENCHANT_REFORGE, report.covered_channels)
        self.assertAlmostEqual(report.cycles[0].net_roi, 90.0 / 360.0, places=6)

        fair_rule = EnchantReforgeRule(
            "ENC_01", "Armor_Base", "enc_atk", gold_fee=30.0,
            consumed_items={"Enchant_Scroll": 1.0}, success_probability=0.5, result_sell_price=350.0,
        )
        self.assertFalse(audit_economy(EconomySnapshot(npc_offers=offers, enchant_reforge_rules=(fair_rule,))).has_arbitrage)

    def test_channel_7_direct_purchase_and_cash_exchange_arbitrage_and_fair(self) -> None:
        tiers = (CashExchangeTier("EX_G2D", NODE_GOLD, NODE_DIA, rate=0.01, fee_rate=0.05),)
        dp = (DirectPurchaseOffer(oid_product=7001, product_id="Cash_Box", currency_node=NODE_DIA, price=10.0),)
        arb_offers = (NpcShopOffer("CB", "Cash_Box", buy_gold=0.0, unit_sell_price=1500.0),)
        report = audit_economy(
            EconomySnapshot(npc_offers=arb_offers, direct_purchases=dp, cash_exchange_tiers=tiers)
        )
        self.assertTrue(report.has_arbitrage)
        self.assertIn(CHANNEL_DIRECT_EXCHANGE, report.covered_channels)
        self.assertAlmostEqual(report.cycles[0].net_roi, 0.425, places=6)
        self.assertTrue(any(k.table == "direct_purchase_product" for k in report.cycles[0].affected_table_keys))

        fair_offers = (NpcShopOffer("CB", "Cash_Box", buy_gold=0.0, unit_sell_price=1000.0),)
        self.assertFalse(
            audit_economy(
                EconomySnapshot(npc_offers=fair_offers, direct_purchases=dp, cash_exchange_tiers=tiers)
            ).has_arbitrage
        )


class TestCrossChannelAndScale(unittest.TestCase):
    """Test multi-channel arbitrage chains, linear combination printing, and 2000+ node performance."""

    def test_cross_channel_buy_enhance3_disassemble_craft_sell(self) -> None:
        _, exp_gold, exp_stones = cumulative_chain_expectation(item_level=10, target_level=3, pity=11, solo_mode=True)
        net_bought_stones = exp_stones - 1.0
        total_gold_cost = 50.0 + exp_gold + 20.0 + 30.0 + net_bought_stones * 10.0
        expected_roi = (600.0 - total_gold_cost) / total_gold_cost
        snapshot = EconomySnapshot(
            solo_mode=True,
            npc_offers=(
                NpcShopOffer("WG", "White_Gear", buy_gold=50.0, unit_sell_price=20.0),
                NpcShopOffer("ES", SOLO_DISASSEMBLE_BONUS_ITEM, buy_gold=10.0, unit_sell_price=5.0),
                NpcShopOffer("FG", "Forged_Relic", buy_gold=0.0, unit_sell_price=600.0),
            ),
            enhance_plans=(EnhancePlan("White_Gear", item_level=10, max_level=3, pity=11, solo_mode=True),),
            disassemble_rules=(
                DisassembleRule(
                    "Dis_White_Plus3", "White_Gear", fee_gold=20.0, enhance_level=3,
                    outputs=(DisassembleOutputEntry("Relic_Shard", 4, 4, probability=1.0),),
                ),
            ),
            craft_recipes=(
                CraftRecipe("ALCHEMY", 202, "Forged_Relic", 1, {"Relic_Shard": 4}, required_gold=30.0),
            ),
        )
        report = audit_economy(snapshot)
        self.assertTrue(report.has_arbitrage)
        cycle = report.cycles[0]
        self.assertAlmostEqual(cycle.net_roi, expected_roi, places=6)
        self.assertTrue({CHANNEL_NPC_TRADE, CHANNEL_ENHANCE, CHANNEL_DISASSEMBLE, CHANNEL_CRAFTING}.issubset(set(cycle.channels)))
        parsed = json.loads(format_report_json(report))
        self.assertEqual(len(parsed["cycles"][0]["steps"]), len(cycle.steps))

    def test_multi_material_linear_combination_money_printing(self) -> None:
        snapshot = EconomySnapshot(
            solo_mode=False,
            npc_offers=(
                NpcShopOffer("B_1", "Raw_Bundle", buy_gold=100.0, unit_sell_price=40.0),
                NpcShopOffer("Z_1", "Ingot_Z", buy_gold=0.0, unit_sell_price=160.0),
            ),
            disassemble_rules=(
                DisassembleRule(
                    "Dis_Bundle",
                    "Raw_Bundle",
                    fee_gold=10.0,
                    outputs=(
                        DisassembleOutputEntry("Ore_X", 1, 1, probability=1.0),
                        DisassembleOutputEntry("Ore_Y", 1, 1, probability=1.0),
                    ),
                ),
            ),
            craft_recipes=(
                CraftRecipe("SMELT", 303, "Ingot_Z", 1, {"Ore_X": 1, "Ore_Y": 1}, required_gold=10.0),
            ),
        )
        report = audit_economy(snapshot)
        self.assertTrue(report.has_arbitrage)
        cycle = report.cycles[0]
        self.assertEqual(cycle.detector, "hypergraph_lp")
        self.assertAlmostEqual(cycle.net_roi, 40.0 / 120.0, places=6)

    def test_all_seven_channels_coverage_and_2000_node_performance(self) -> None:
        npc_offers = [
            NpcShopOffer(f"O_{i}", f"Item_{i}", buy_gold=100.0 + (i % 50), unit_sell_price=50.0)
            for i in range(2020)
        ]
        npc_offers.append(NpcShopOffer("O_ARB", "Combo_Target", buy_gold=0.0, unit_sell_price=500.0))
        recipes = [
            CraftRecipe("SHOP_1", i, f"Item_{i + 2}", 1, {f"Item_{i}": 1, f"Item_{i + 1}": 1}, required_gold=20.0)
            for i in range(1, 60, 3)
        ]
        recipes.append(CraftRecipe("SHOP_ARB", 999, "Combo_Target", 1, {"Item_0": 1, "Item_1": 1}, required_gold=10.0))
        fair_snap = EconomySnapshot(
            solo_mode=False,
            npc_offers=tuple(npc_offers[:-1]),
            buyback_rules=(BuyBackRule("BB_1", "Item_10", 1, 50.0, 50.0),),
            craft_recipes=tuple(recipes[:-1]),
            disassemble_rules=(
                DisassembleRule("DIS_1", "Item_12", 15.0, (DisassembleOutputEntry("Item_13", 1, 1),)),
            ),
            enhance_plans=(EnhancePlan("Item_14", item_level=20, max_level=2, solo_mode=True),),
            enchant_reforge_rules=(EnchantReforgeRule("ENC_1", "Item_15", "t1", gold_fee=25.0, result_sell_price=60.0),),
            direct_purchases=(DirectPurchaseOffer(1001, "Item_16", NODE_DIA, price=10.0),),
            cash_exchange_tiers=(CashExchangeTier("EX_1", NODE_GOLD, NODE_DIA, rate=0.01, fee_rate=0.05),),
        )
        fair_report = audit_economy(fair_snap)
        self.assertGreaterEqual(fair_report.node_count, 2000)
        self.assertEqual(set(fair_report.covered_channels), set(ALL_CHANNELS))
        self.assertFalse(fair_report.has_arbitrage)
        self.assertLessEqual(fair_report.elapsed_seconds, 5.0)

        arb_snap = EconomySnapshot(
            solo_mode=False,
            npc_offers=tuple(npc_offers),
            buyback_rules=fair_snap.buyback_rules,
            craft_recipes=tuple(recipes),
            disassemble_rules=fair_snap.disassemble_rules,
            enhance_plans=fair_snap.enhance_plans,
            enchant_reforge_rules=fair_snap.enchant_reforge_rules,
            direct_purchases=fair_snap.direct_purchases,
            cash_exchange_tiers=fair_snap.cash_exchange_tiers,
        )
        arb_report = audit_economy(arb_snap)
        self.assertGreaterEqual(arb_report.node_count, 2000)
        self.assertTrue(arb_report.has_arbitrage)
        self.assertLessEqual(arb_report.elapsed_seconds, 5.0)
        expected_roi = (500.0 - (100.0 + 101.0 + 10.0)) / (100.0 + 101.0 + 10.0)
        self.assertAlmostEqual(arb_report.cycles[0].net_roi, expected_roi, places=6)

    def test_multi_input_pure_material_2x_duplication_and_conservation_control(self) -> None:
        """验证多输入纯材料 2x 复制回路检出与 1:1 守恒对照组零误报。"""
        dup_snap = EconomySnapshot(
            solo_mode=False,
            craft_recipes=(
                CraftRecipe("BIND_FORGE", 501, "Bind_M3", 2, {"Bind_M1": 1, "Bind_M2": 1}, required_gold=0.0),
            ),
            disassemble_rules=(
                DisassembleRule(
                    "Dis_Bind_M3",
                    "Bind_M3",
                    fee_gold=0.0,
                    outputs=(
                        DisassembleOutputEntry("Bind_M1", 1, 1, probability=1.0),
                        DisassembleOutputEntry("Bind_M2", 1, 1, probability=1.0),
                    ),
                ),
            ),
        )
        dup_report = audit_economy(dup_snap)
        self.assertTrue(dup_report.has_arbitrage)
        self.assertEqual(dup_report.cycles[0].detector, "hypergraph_lp")
        self.assertGreater(dup_report.cycles[0].unit_net_profit, 0.0)
        self.assertTrue({CHANNEL_CRAFTING, CHANNEL_DISASSEMBLE}.issubset(set(dup_report.cycles[0].channels)))

        conserved_snap = EconomySnapshot(
            solo_mode=False,
            craft_recipes=(
                CraftRecipe("BIND_FORGE", 502, "Bind_M3", 1, {"Bind_M1": 1, "Bind_M2": 1}, required_gold=0.0),
            ),
            disassemble_rules=(
                DisassembleRule(
                    "Dis_Bind_M3_Fair",
                    "Bind_M3",
                    fee_gold=0.0,
                    outputs=(
                        DisassembleOutputEntry("Bind_M1", 1, 1, probability=1.0),
                        DisassembleOutputEntry("Bind_M2", 1, 1, probability=1.0),
                    ),
                ),
            ),
        )
        conserved_report = audit_economy(conserved_snap)
        self.assertFalse(conserved_report.has_arbitrage)

    def test_dia_multi_output_direct_purchase_package_arbitrage_and_fair(self) -> None:
        """验证 DIA 多产物直购礼包 +20% 回路检出、精确 ROI 与调价修复。"""
        tiers = (
            CashExchangeTier("EX_TA_DIA", item_node("TokenA"), NODE_DIA, rate=60.0),
            CashExchangeTier("EX_TB_DIA", item_node("TokenB"), NODE_DIA, rate=60.0),
        )
        arb_pkg = (
            DirectPurchaseOffer(
                oid_product=9001,
                product_id="PackA",
                currency_node=NODE_DIA,
                price=100.0,
                package_items={"TokenA": 1, "TokenB": 1},
            ),
        )
        arb_report = audit_economy(
            EconomySnapshot(solo_mode=False, direct_purchases=arb_pkg, cash_exchange_tiers=tiers)
        )
        self.assertTrue(arb_report.has_arbitrage)
        cycle = arb_report.cycles[0]
        self.assertEqual(cycle.detector, "hypergraph_lp")
        self.assertLess(abs(cycle.net_roi - 0.20), 1e-6)
        price_fix = next(s for s in cycle.repair_suggestions if s.field == "effective_price")
        self.assertAlmostEqual(price_fix.suggested_value, 120.0, places=6)

        fair_pkg = (
            DirectPurchaseOffer(
                oid_product=9001,
                product_id="PackA",
                currency_node=NODE_DIA,
                price=price_fix.suggested_value,
                package_items={"TokenA": 1, "TokenB": 1},
            ),
        )
        fair_report = audit_economy(
            EconomySnapshot(solo_mode=False, direct_purchases=fair_pkg, cash_exchange_tiers=tiers)
        )
        self.assertFalse(fair_report.has_arbitrage)


if __name__ == "__main__":
    unittest.main()
